package com.frederic22.hyperextreme.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 手动重载壁纸进程后，等壁纸窗口回到可用状态再挂层。 */
object WallpaperProc {

    const val PACKAGE = MiuiWallpaperPackageName

    /**
     * kill 落刀之后到"可以重新注入"的沉降时间。
     *
     * 真机实测（2026-11-15 日志）：`disable` → `killall` → 新进程 `onPackageReady` 约 350ms。
     * 再留 ~550ms 给壁纸服务 bind + 首个 leash 建立，合计 900ms。宁可多等半秒，
     * 也别让层挂到一个马上被销毁的 leash 上。
     */
    const val SETTLE_MS = 900L

    private const val TAG = "HyperExtreme"

    /** 上一次 kill 真正执行完的时刻；0 = 本次进程生命周期内没杀过。 */
    @Volatile private var firedAt = 0L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 登记一次「别处已经杀过壁纸进程」（[AppRestarter] 的「重启壁纸」按钮走这条路）。
     *
     * 它不杀进程，只让 [readyNow] / [awaitReady] 知道"刚重启过，先别注入"。
     */
    fun noteKill() {
        firedAt = SystemClock.elapsedRealtime()
    }

    /** 快路只检查是否刚手动重载，不在主线程调用 su。 */
    fun readyNow(): Boolean {
        val fired = firedAt
        return fired == 0L || SystemClock.elapsedRealtime() - fired >= SETTLE_MS
    }

    /** 现在是否处于"重载中 / 刚重载完"的窗口（界面提示用）。 */
    fun reloading(): Boolean = !readyNow()

    /**
     * 包一层「应用」：**能直接注就同步注**（点按零延迟）；要等就提示后等，等完再注。
     *
     * [onReady] 一定在主线程执行（Compose 的状态只能在主线程写）。
     * 等待放在 App 级 [scope] 上，**不受页面销毁影响** —— 用户点完应用立刻退出页面也能注进去。
     */
    fun applyWhenReady(ctx: Context, onReady: () -> Unit) {
        if (readyNow()) {
            onReady()
            return
        }
        val app = ctx.applicationContext ?: ctx
        toast(app, "壁纸正在重载，完成后自动应用")
        Log.i(TAG, "WALLPAPER_PROC 应用受阻：等待壁纸进程重载完成")
        scope.launch {
            val ok = awaitReady()
            Handler(Looper.getMainLooper()).post {
                if (ok) {
                    Log.i(TAG, "WALLPAPER_PROC 重载完成 → 继续注入")
                    onReady()
                } else {
                    Log.w(TAG, "WALLPAPER_PROC 等待重载超时，放弃本次注入")
                    toast(app, "壁纸重载超时，请稍后重试")
                }
            }
        }
    }

    /**
     * 等到可以注入。**suspend**，跑在 IO 线程。
     *
     * 先等手动重载沉降，再确认壁纸进程已启动。
     */
    suspend fun awaitReady(timeoutMs: Long = 12_000L): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val fired = firedAt
        if (fired > 0L) {
            val left = SETTLE_MS - (SystemClock.elapsedRealtime() - fired)
            if (left > 0L) delay(left)
        }
        var tries = 0
        while (SystemClock.elapsedRealtime() < deadline) {
            if (pidOf() != null) return true
            if (++tries >= 8) return false
            delay(400L)
        }
        return false
    }

    /** 现在 miwallpaper 的 pid；不在返回 null。**会 fork 一次 `su`**，别在轮询里高频调。 */
    fun pidOf(): Int? = runCatching {
        RootShell.run("pidof $PACKAGE", timeoutSeconds = 8L).output
            .trim()
            .split(Regex("\\s+"))
            .firstOrNull()
            ?.toIntOrNull()
    }.getOrNull()

    private fun toast(ctx: Context, text: String) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show()
        } else {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show()
            }
        }
    }
}
