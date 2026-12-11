package com.frederic22.hyperextreme.data

import android.content.Context

/** Raster 的 LSPosed 壁纸关闭入口。 */
object RasterControl {
    fun disable(ctx: Context, toastText: String? = "光栅壁纸已关闭", expectedGeneration: Long? = null) =
        HookWallpaperControl.disable(ctx, HookWallpaperControl.Chain.RASTER, toastText, expectedGeneration)
}
