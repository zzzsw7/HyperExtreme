package com.frederic22.hyperextreme.data

/**
 * 「AOD 壁纸模糊」的跨进程开关（2026-12-06，方案改为 **SystemUI 窗口模糊**）。
 *
 * ## 为什么是属性
 *
 * 消费方在 `com.android.systemui`（`hook/AodBlur`），读不到模块私有 prefs；
 * `debug.*` 属性所有进程都能读，与 [SpatialFlag] / [LogoFlag] 同一条通道。
 *
 * ## 值的语义
 *
 * `"1"` = 开，`"0"` / 空 = 关。**不再携带 magicType** —— 方案已从
 * 「miwallpaper 侧换壁纸效果」改成「SystemUI 窗口级背后模糊」，只有"模糊"一档，
 * 那七档（透镜/条纹/棱镜…）全部不做（2026-12-06 用户决定）。
 *
 * ## 写入时机
 *
 * 1. 界面切开关时（`MaskUiState.applyAodEffectOn`）；
 * 2. App 每次进程启动补推（`App.kt`）—— `debug.*` 不持久化。
 */
object AodEffectFlag {

    /** `1` = 开，`0` / 空 = 关。 */
    const val PROP = "debug.hyperextreme.aod_effect"

    /** 异步写属性；root 不可用时静默失败（界面状态仍然正确，只是不生效）。 */
    fun push(enabled: Boolean) {
        Thread {
            runCatching { RootShell.run("setprop $PROP ${if (enabled) 1 else 0}") }
        }.start()
    }
}
