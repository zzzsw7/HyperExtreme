package com.frederic22.hyperextreme.data

import android.content.Context

/** Spatial 的 LSPosed 壁纸关闭入口。 */
object SpatialControl {
    fun disable(ctx: Context, toastText: String? = "空间壁纸已关闭", expectedGeneration: Long? = null) =
        HookWallpaperControl.disable(ctx, HookWallpaperControl.Chain.SPATIAL, toastText, expectedGeneration)
}
