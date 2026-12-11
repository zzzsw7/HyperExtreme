package com.frederic22.hyperextreme.data

import android.content.Context

/** Alive 的 LSPosed 壁纸关闭入口。 */
object AliveControl {
    fun disable(ctx: Context, toastText: String? = "Alive壁纸已关闭", expectedGeneration: Long? = null) =
        HookWallpaperControl.disable(ctx, HookWallpaperControl.Chain.ALIVE, toastText, expectedGeneration)
}
