package com.frederic22.hyperextreme.hook

import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule

/**
 * **Alive 灭屏竞态保护**（2026-12-07，移植自 CikeSeven fork `1f90ffd`）。
 *
 * ## 解决什么
 *
 * 桌面按电源键时，`KCG state=1` 与 `scrim=KEYGUARD` 往往比 `doWallpaperBlackAnim` 早几毫秒
 * 到达；那一刻 `PowerManager.isInteractive` 仍为 true ⇒ `AliveRenderer.onScrimState("KEYGUARD")`
 * 里的物理判据（`!screenOn()`）挡不住 ⇒ 误走 `forceBackToLock()`，把「桌面进 AOD」覆写成
 * 「锁屏进 AOD」（`tr=3` 被劫持成 `tr=1`）。
 *
 * ## 做法
 *
 * 只挂 `KeyguardPanelViewController` 的 `wakeObserver`：
 *
 * * `onStartedGoingToSleep()` → [AliveRenderer.onGoingToSleep] 写时间戳；
 * * `onStartedWakingUp()` → [AliveRenderer.onWakingUp] 清零。
 *
 * 判据留在 `AliveRenderer.isGoingToSleep()`（2.5s 自动过期，防止漏清）。**不改系统 doze 流程**，
 * 与 fork 里的 `AliveDesktopAod`（桌面直进联动动画）是两件独立的事。
 */
internal object AliveSleepGuard {

    private const val CLS_PANEL = "com.android.keyguard.panel.KeyguardPanelViewController"


    private const val CLS_OBS_FALLBACK =
        "com.android.keyguard.panel.KeyguardPanelViewController\$wakeObserver\$1"

    fun install(module: XposedModule, loader: ClassLoader): Boolean = try {
        // 优先按字段类型拿（混淆名变了也能命中），拿不到再用 fallback 类名。
        val obsCls = runCatching {
            val panelCls = Class.forName(CLS_PANEL, false, loader)
            panelCls.declaredFields.firstOrNull { it.name == "wakeObserver" }?.type
        }.getOrNull() ?: runCatching {
            Class.forName(CLS_OBS_FALLBACK, false, loader)
        }.getOrNull() ?: throw IllegalStateException("找不到 KeyguardPanelViewController wakeObserver")

        var count = 0
        obsCls.declaredMethods.firstOrNull { it.name == "onStartedGoingToSleep" }?.let { m ->
            module.hook(m).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    runCatching { AliveAodClockGate.onSleepStarted(chain.getThisObject()) }
                    runCatching { AliveRenderer.onGoingToSleep() }
                    return chain.proceed()
                }
            })
            count++
        }
        obsCls.declaredMethods.firstOrNull { it.name == "onStartedWakingUp" }?.let { m ->
            module.hook(m).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    runCatching { AliveAodClockGate.finish() }
                    runCatching { AliveRenderer.onWakingUp() }
                    return chain.proceed()
                }
            })
            count++
        }

        HookRuntime.log("ALIVE_SLEEP 已挂 $count 个 wakeObserver hook（${obsCls.name}）")
        count > 0
    } catch (t: Throwable) {
        HookRuntime.log("ALIVE_SLEEP 安装失败：$t")
        false
    }

}
