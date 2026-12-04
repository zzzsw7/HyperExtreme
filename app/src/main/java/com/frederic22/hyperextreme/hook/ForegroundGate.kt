package com.frederic22.hyperextreme.hook

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import com.frederic22.hyperextreme.data.MaskPrefs
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 「现在该系统让不让我们驱动」的闸门（2026-12-01）。
 *
 * ## 为什么要有
 *
 * 三条带传感器的链（视差 / 空间 / 光栅）的 `unregisterListener` **只在灭屏和销毁时**调用，
 * 解锁、切 scope、进别人的 app 一次都不会停。于是：
 *
 * * 空间 / 光栅选「仅锁屏」时，解锁后传感器仍在跑 —— 一点用都没有；
 * * 全局 / 仅桌面档在别的 app 里，桌面壁纸被完全遮挡，传感器仍在推。
 *
 * 视差是 60Hz×2（重力＋陀螺），空间 / 光栅是 50Hz。2026-12-01 用户在 Scene 上
 * 看到 SystemUI 占用抬升，就是这个（`SpatialRenderer` 的 `requestDraw` 只解决了
 * "不重绘"，回调本身照样每秒几十次）。
 *
 * ## 判据
 *
 * | 态 | 判据 |
 * | --- | --- |
 * | [KEYGUARD] | `KeyguardContentGate.state != SHADE`（含未知）—— 锁屏在场 |
 * | [HOME] | 已解锁 **且** top task 的 `activityType == 2`（`ACTIVITY_TYPE_HOME`） |
 * | [APP] | 已解锁 **且** top task 不是桌面 |
 *
 * 桌面判据**不用包名**：`WindowConfiguration#getActivityType()` 是系统口径，
 * 第三方桌面也认（SystemUI 自己的 `ActivityManagerWrapper#isHomeTask` 就是这一条）。
 *
 * 通知中心下拉、多任务不改变 top task ⇒ 仍是 [HOME]（用户 2026-12-01 定：
 * 这两种界面壁纸仍可见，不许冻结）。
 *
 * ## 时序
 *
 * * 解锁瞬间 top task 可能还是锁屏那个 activity ⇒ 先放行 [HOME]，
 *   `UNLOCK_SETTLE_MS` 之后才开始判 APP（与 `SpatialRenderer` 的 `FADE_MS + 600` 同量级）。
 * * 轮询**只在解锁态**跑；锁屏 / 灭屏不轮询。
 * * 灭屏时**不发**放行信号 —— 各链自己的 `onScreenOff` 才是灭屏的权威，
 *   闸门插一脚会把刚摘掉的传感器重新注册上（各链 resume 里另有 `screenOn()` 兜底）。
 *
 * ## 退化
 *
 * 反射不到 `ActivityManagerWrapper` 时 [installed] 为 `false`、[zone] 恒为 [KEYGUARD]
 * （= 全部放行），不误伤任何一条链。
 */
internal object ForegroundGate {

    /** 锁屏在场（含 AOD / 锁屏上拉 / 状态未知）。 */
    const val KEYGUARD = 0

    /** 已解锁，前台是桌面。 */
    const val HOME = 1

    /** 已解锁，前台是别的应用。 */
    const val APP = 2

    private const val CLS_WRAPPER = "com.android.systemui.shared.system.ActivityManagerWrapper"

    /** `ActivityInfo.WINDOWING_MODE_*` 之外的 `activityType`：`ACTIVITY_TYPE_HOME = 2`。 */
    private const val ACTIVITY_TYPE_HOME = 2

    /** 解锁后多久才开始判 APP（避开解锁退场动画）。 */
    private const val UNLOCK_SETTLE_MS = 800L

    /**
     * `setState` 的防抖窗口。
     *
     * 2026-12-01 真机实测：解锁退场里 `setState(1)` 与 `setState(0)` 会在 **4ms 内**连发
     * （日志 `1 → 0（锁屏 state=1）` 紧接 `0 → 1`）。不防抖的话闸门会跟着抖，
     * 传感器被反复注册 / 注销 —— 比常驻还费。延迟这么久再认，对摘传感器完全无感。
     */
    private const val STATE_SETTLE_MS = 120L

    /** 解锁态轮询间隔。`getTasks` 是轻量 binder，500ms 足够跟手。 */
    private const val POLL_MS = 500L

    /** 当前三态（初值 = 放行）。 */
    @Volatile
    var zone: Int = KEYGUARD
        private set

    /** 判据是否可用；false 时 [zone] 永远停在 [KEYGUARD]。 */
    @Volatile
    var installed: Boolean = false
        private set

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val listeners = CopyOnWriteArrayList<(Int) -> Unit>()

    private var wrapper: Any? = null
    private var getRunningTask: Method? = null

    private var pollFuture: ScheduledFuture<*>? = null
    private var settleRun: Runnable? = null
    private var pendingStateRun: Runnable? = null

    /** 轮询是否在跑；`pollOnce` 回来时用它挡掉 cancel 之后仍排进主线程的那一拍。 */
    @Volatile
    private var polling = false

    private val poller = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "he-fg-gate").apply { isDaemon = true }
    }

    fun install(module: XposedModule, loader: ClassLoader): Boolean {
        if (installed) return true
        val clazz = runCatching { Class.forName(CLS_WRAPPER, false, loader) }.getOrNull()
        if (clazz == null) {
            log("未找到 $CLS_WRAPPER —— 不做前台闸门，各链按原样常驻")
            return false
        }
        val inst = runCatching {
            clazz.getDeclaredField("sInstance").apply { isAccessible = true }.get(null)
        }.getOrNull()
        val method = runCatching {
            clazz.getDeclaredMethod("getRunningTask").apply { isAccessible = true }
        }.getOrNull()
        if (inst == null || method == null) {
            log("取 sInstance / getRunningTask 失败 —— 按原样常驻")
            return false
        }
        wrapper = inst
        getRunningTask = method
        installed = true
        // 状态机没装上（installed=false）时 state 恒为 UNKNOWN ⇒ 恒 KEYGUARD，安全退化。
        KeyguardContentGate.addListener { _, now -> onKeyguardState(now) }
        onKeyguardState(KeyguardContentGate.state)
        log("已装（判据 = ActivityManagerWrapper#getRunningTask，轮询 ${POLL_MS}ms）")
        return true
    }

    /**
     * 订阅三态变化（**主线程**回调）。
     *
     * 注册时**不会**补发当前值 —— 调用方应先用 [zone] 自查一次再订阅，
     * 否则启动瞬间会收到一个 "KEYGUARD → KEYGUARD" 的空回调（[publish] 有早退，不会发）。
     */
    fun addListener(listener: (Int) -> Unit) {
        listeners.add(listener)
    }

    /** 屏幕是否亮着（灭屏时各链的 resume 必须拒掉，见类注释）。 */
    fun screenOn(): Boolean = runCatching {
        val ctx = HookRuntime.appContext() ?: return@runCatching true
        (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
    }.getOrDefault(true)

    /**
     * 某一档 scope 在当前三态下要不要驱动。
     *
     * | scope | KEYGUARD | HOME | APP |
     * | --- | --- | --- | --- |
     * | 仅锁屏 | 跑 | — | — |
     * | 仅桌面 | — | 跑 | — |
     * | 全局 | 跑 | 跑 | **停** |
     *
     * @param scope `MaskPrefs.SPATIAL_SCOPE_*`
     */
    fun drivesScope(scope: Int): Boolean = when (scope) {
        MaskPrefs.SPATIAL_SCOPE_LOCK -> zone == KEYGUARD
        MaskPrefs.SPATIAL_SCOPE_DESKTOP -> zone == HOME
        else -> zone != APP
    }

    // ───────────────────────────── 状态机 ─────────────────────────────

    private fun onKeyguardState(now: Int) {
        pendingStateRun?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            pendingStateRun = null
            applyKeyguardState(now)
        }
        pendingStateRun = r
        mainHandler.postDelayed(r, STATE_SETTLE_MS)
    }

    private fun applyKeyguardState(now: Int) {
        if (now != KeyguardContentGate.STATE_SHADE) {
            cancelSettle()
            stopPolling()
            publish(KEYGUARD, "锁屏 state=$now")
            return
        }
        // 解锁：先保守放行桌面，等退出动画跑完再判前台。
        publish(HOME, "解锁 state=$now")
        cancelSettle()
        val r = Runnable {
            settleRun = null
            startPolling()
        }
        settleRun = r
        mainHandler.postDelayed(r, UNLOCK_SETTLE_MS)
    }

    private fun publish(z: Int, why: String = "") {
        if (zone == z) return
        val prev = zone
        zone = z
        log("$prev → $z${if (why.isEmpty()) "" else "（$why）"}")
        listeners.forEach { runCatching { it(z) } }
    }

    private fun startPolling() {
        if (pollFuture != null) return
        polling = true
        pollFuture = poller.scheduleWithFixedDelay(
            { runCatching { pollOnce() } }, 0L, POLL_MS, TimeUnit.MILLISECONDS,
        )
        log("开始轮询前台（${POLL_MS}ms）")
    }

    private fun stopPolling() {
        polling = false
        pollFuture?.cancel(false)
        pollFuture = null
    }

    private fun cancelSettle() {
        settleRun?.let { mainHandler.removeCallbacks(it) }
        settleRun = null
    }

    /** 后台线程：读一次 top task，变了才回主线程广播。 */
    private fun pollOnce() {
        if (!screenOn()) return
        val w = wrapper ?: return
        val m = getRunningTask ?: return
        val info = runCatching { m.invoke(w) }.getOrNull() ?: return
        val type = runCatching {
            val cfg = info.javaClass.getField("configuration").get(info)
            val wc = cfg.javaClass.getField("windowConfiguration").get(cfg)
            wc.javaClass.getMethod("getActivityType").invoke(wc) as Int
        }.getOrNull() ?: return
        val z = if (type == ACTIVITY_TYPE_HOME) HOME else APP
        // `cancel(false)` 不会中断正在执行的那一拍 ⇒ 回来时再确认一次轮询还在跑，
        // 否则锁屏后还会补发一个迟到的 APP（闸门白抖一次）。
        mainHandler.post { if (polling) publish(z) }
    }

    private fun log(msg: String) = HookRuntime.log("FG $msg")
}
