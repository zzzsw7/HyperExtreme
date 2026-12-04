package com.frederic22.hyperextreme.data

import android.util.Log
import java.util.Locale

/**
 * 「LOGO 调整」的跨进程通道（2026-12-02）。
 *
 * ## 为什么走系统属性
 *
 * `com.android.settings` / `com.android.updater` 两个进程里的 hook 拿不到模块的
 * `SharedPreferences`（那是模块进程的私有目录），也拿不到我们的 `Context`。
 * 系统属性是唯一零依赖、所有进程都能读的通道 —— 与 `SpatialFlag` / `RasterFlag` 同一套路。
 *
 * ## 图片不走这里
 *
 * 图片是二进制，属性塞不下。它走 [MaskProvider] 的 `logo/<which>` 通道
 * （`ContentResolver.openFileDescriptor` 读 fd）。
 *
 * ## 三个键一起推
 *
 * 与 `SpatialFlag` 的理由相同：渲染器装配时要拿到**一致的一组**，
 * 分成多次 setprop 会出现「开关已开、dimen 还是旧的」这种半新半旧状态。
 */
object LogoFlag {

    /** 「我的设置页」开关：`1` / `0`。 */
    const val PROP_SETTINGS = "debug.hyperextreme.logo_settings"

    /** 「系统更新页」开关：`1` / `0`。 */
    const val PROP_UPDATER = "debug.hyperextreme.logo_updater"

    /** 五个 dimen：`"宽,高,上边距,区域高,按钮下边距"`（两位小数）。 */
    const val PROP_DIMEN = "debug.hyperextreme.logo_dimen"

    /** 一次推全部（异步，root 不可用时静默失败 —— 界面状态仍然正确，只是不生效）。 */
    fun push(settingsOn: Boolean, updaterOn: Boolean, dimen: FloatArray) {
        // ⚠️ 2026-12-02 修：第二版把参数从 5 个改成 **4 个**（缩放/上边距/区域高/按钮下边距），
        // 这里原先还写 `size == 5` ⇒ 永远走 DEFAULT，界面上改什么都推不出去（用户实测"调 dimen 没效果"）。
        // 第三版砍掉区域高，正式格式是 **3 个**。
        val values = when (dimen.size) {
            3 -> dimen
            4 -> floatArrayOf(dimen[0], dimen[1], dimen[3])
            5 -> floatArrayOf(
                dimen[0] / LogoStore.BASE_WIDTH_DP,
                dimen[2],
                dimen[4],
            )
            else -> LogoStore.DEFAULT_DIMEN
        }
        val dimenText = values.joinToString(",") { String.format(Locale.US, "%.2f", it) }
        Thread {
            val r = runCatching {
                RootShell.run(
                    "setprop $PROP_SETTINGS ${if (settingsOn) 1 else 0}; " +
                        "setprop $PROP_UPDATER ${if (updaterOn) 1 else 0}; " +
                        "setprop $PROP_DIMEN $dimenText",
                )
            }.getOrNull()
            if (r == null || !r.ok) {
                Log.w("HyperExtreme", "LogoFlag: setprop 失败（${r?.output?.take(160) ?: "异常"}）")
            }
        }.start()
    }
}
