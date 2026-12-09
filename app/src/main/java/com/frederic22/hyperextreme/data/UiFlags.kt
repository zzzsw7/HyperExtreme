package com.frederic22.hyperextreme.data

import android.util.Log

/**
 * 两个「系统界面」开关的跨进程传递（2026-12-06 / 上游 1102008、1102024）。
 *
 * 与 [SpatialFlag] / [AliveFlag] 同一套路：SystemUI 里读模块 prefs 不可靠
 * （`getRemotePreferences` 是陈旧快照），所以只认**系统属性**。`debug.` 前缀不持久化，
 * 重启后靠 `App` 启动时补推。
 */
object UiFlags {

    /** 「进入AOD时开启效果」（AOD 窗口级背后模糊）：1 = 开，0 = 关。 */
    const val PROP_AOD_BLUR = "debug.hyperextreme.aod_blur"

    /** 「非全屏AOD连续过渡」：空 / 非 0 = 开（默认开），0 = 关。 */
    const val PROP_DESK_AOD = "debug.hyperextreme.alive_desk_aod"

    fun push(aodBlur: Boolean, deskAod: Boolean) {
        Thread {
            val r = runCatching {
                RootShell.run(
                    "setprop $PROP_AOD_BLUR ${if (aodBlur) 1 else 0}; " +
                        "setprop $PROP_DESK_AOD ${if (deskAod) 1 else 0}",
                )
            }.getOrNull()
            if (r == null || !r.ok) {
                Log.w("HyperExtreme", "UiFlags: setprop 失败（${r?.output?.take(160) ?: "异常"}）")
            }
        }.start()
    }
}
