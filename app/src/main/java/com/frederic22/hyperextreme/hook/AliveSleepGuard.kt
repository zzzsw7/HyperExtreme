package com.frederic22.hyperextreme.hook

import android.os.SystemClock
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method

/**
 * **灭屏竞态保护**（2026-12-07 / 上游 1102021，移植自 CikeSeven fork `1f90ffd`）。
 *
 * ## 为什么需要
 *
 * 桌面按电源键那一瞬，`scrim` 常会先报 `KEYGUARD`，比 `doWallpaperBlackAnim` 早几毫秒。
 * [AliveRenderer.onScrimState] 原来只用 `!screenOn()` 挡它，而那一刻屏幕还没真正灭 ⇒
 * 判据不成立 ⇒ 走 `forceBackToLock()`，把「桌面进 AOD（tr=3）」劫持成「锁屏进 AOD（tr=1）」
 * （真机：桌面熄屏进 AOD 时先闪一下锁屏份）。
 *
 * ## 做法
 *
 * 挂 `KeyguardPanelViewController` 的 `wakeObserver`（`onStartedGoingToSleep` /
 * `onStartedWakingUp`），在灭屏**第一时刻**打时间戳；[isGoingToSleep] 在 [GUARD_MS]
 * 窗口内返回 true，让 `onScrimState` 认出「正在灭屏」。
 *
 * ⚠️ 「AOD 前闪一下锁屏大时钟」那一路的时钟压制（1102025~1102033 的方案 A / B / D / D2）
 * 已在上游 1102034 **整段撤回**，本类只保留竞态保护。
 */
internal object AliveSleepGuard {

    private const val TAG = "ALIVE_SLEEP"

    private const val CLS_PANEL = "com.android.keyguard.panel.KeyguardPanelViewController"
    private const val CLS_WAKE_OBS_FALLBACK =
        "com.android.keyguard.panel.KeyguardPanelViewController\$wakeObserver\$1"

    /** 灭屏窗口 2.5s：覆盖 ~720ms 黑渐隐 + 联动动画，足够长到 `doWallpaperBlackAnim` 落地。 */
    private const val GUARD_MS = 2500L

    @Volatile private var goingToSleepAt = 0L

    fun onStartedGoingToSleep() {
        goingToSleepAt = SystemClock.elapsedRealtime()
    }

    fun onStartedWakingUp() {
        goingToSleepAt = 0L
    }

    /** 是否处于「刚开始灭屏」的 2.5s 窗口内。 */
    fun isGoingToSleep(): Boolean {
        val at = goingToSleepAt
        return at > 0L && SystemClock.elapsedRealtime() - at < GUARD_MS
    }

    fun install(module: XposedModule, loader: ClassLoader): Boolean {
        val obsCls = runCatching {
            val panelCls = Class.forName(CLS_PANEL, false, loader)
            panelCls.declaredFields.firstOrNull { it.name == "wakeObserver" }?.type
        }.getOrNull() ?: runCatching {
            Class.forName(CLS_WAKE_OBS_FALLBACK, false, loader)
        }.getOrNull()

        if (obsCls == null) {
            HookRuntime.log("$TAG 未找到 KeyguardPanelViewController wakeObserver（跳过灭屏竞态 hook）")
            return false
        }

        var count = 0
        method(obsCls, "onStartedGoingToSleep")?.let { mSleep ->
            runCatching {
                module.hook(mSleep).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        runCatching { onStartedGoingToSleep() }
                        return chain.proceed()
                    }
                })
                count++
            }.onFailure {
                HookRuntime.log("$TAG 挂 onStartedGoingToSleep 失败：${it.message}")
            }
        }
        method(obsCls, "onStartedWakingUp")?.let { mWake ->
            runCatching {
                module.hook(mWake).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        runCatching { onStartedWakingUp() }
                        return chain.proceed()
                    }
                })
                count++
            }.onFailure {
                HookRuntime.log("$TAG 挂 onStartedWakingUp 失败：${it.message}")
            }
        }

        if (count > 0) {
            HookRuntime.log("$TAG 已挂 $count 个 wakeObserver hook（${obsCls.name}）")
        }
        return count > 0
    }

    private fun method(cls: Class<*>, name: String, vararg params: Class<*>?): Method? = runCatching {
        cls.getDeclaredMethod(name, *params).apply { isAccessible = true }
    }.getOrNull()
}
