package com.frederic22.hyperextreme.data

import android.content.Context
import android.graphics.Bitmap
import android.util.Size
import com.frederic22.hyperextreme.spatial.SpatialCrop
import kotlin.math.roundToInt

internal object AliveDesktopBlur {
    const val DEFAULT_RADIUS_PX = 102
    const val FADE_MS = 100

    /** SystemUI 的 BlurConfig 用这个设备资源初始化最大半径。 */
    fun maxRadiusPx(ctx: Context): Int = runCatching {
        val pkg = "com.android.systemui"
        val res = ctx.packageManager.getResourcesForApplication(pkg)
        val id = res.getIdentifier("max_shade_window_blur_radius", "dimen", pkg)
        res.getDimensionPixelSize(id).takeIf { it > 0 } ?: DEFAULT_RADIUS_PX
    }.getOrDefault(DEFAULT_RADIUS_PX)

    /** 在桌面区域内先取景，再离线模糊。半径按物理屏宽等比换算到采样图。 */
    fun render(
        src: Bitmap,
        crop: SpatialCrop.Crop,
        screen: Size,
        outputWidth: Int,
        radiusPx: Int,
    ): Bitmap {
        val workWidth = minOf(outputWidth, (screen.width / 4).coerceAtLeast(1))
        val frame = AliveCrop.preview(src, crop, screen, workWidth)
        // 三次均值滤波近似高斯，使用屏幕半径换算后的采样半径。
        val radius = (radiusPx * 0.57735f * workWidth / screen.width).roundToInt().coerceAtLeast(1)
        val blurred = boxBlur(frame, radius)
        if (frame !== src && frame !== blurred) frame.recycle()
        if (workWidth == outputWidth) return blurred
        val height = (outputWidth * screen.height.toFloat() / screen.width).roundToInt()
        val resized = Bitmap.createScaledBitmap(blurred, outputWidth, height, true)
        if (resized !== blurred) blurred.recycle()
        return resized
    }

    fun boxBlur(src: Bitmap, radius: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (radius < 1) return src
        val px = IntArray(w * h)
        val work = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        repeat(3) {
            blurH(px, work, w, h, radius)
            blurV(work, px, w, h, radius)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }

    private fun blurH(src: IntArray, out: IntArray, w: Int, h: Int, r: Int) {
        val div = 2 * r + 1
        for (y in 0 until h) {
            var sr = 0; var sg = 0; var sb = 0
            for (i in -r..r) {
                val c = src[y * w + i.coerceIn(0, w - 1)]
                sr += c shr 16 and 0xFF; sg += c shr 8 and 0xFF; sb += c and 0xFF
            }
            for (x in 0 until w) {
                out[y * w + x] = (0xFF shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
                val add = src[y * w + (x + r + 1).coerceIn(0, w - 1)]
                val sub = src[y * w + (x - r).coerceIn(0, w - 1)]
                sr += (add shr 16 and 0xFF) - (sub shr 16 and 0xFF)
                sg += (add shr 8 and 0xFF) - (sub shr 8 and 0xFF)
                sb += (add and 0xFF) - (sub and 0xFF)
            }
        }
    }

    private fun blurV(src: IntArray, out: IntArray, w: Int, h: Int, r: Int) {
        val div = 2 * r + 1
        for (x in 0 until w) {
            var sr = 0; var sg = 0; var sb = 0
            for (i in -r..r) {
                val c = src[i.coerceIn(0, h - 1) * w + x]
                sr += c shr 16 and 0xFF; sg += c shr 8 and 0xFF; sb += c and 0xFF
            }
            for (y in 0 until h) {
                out[y * w + x] = (0xFF shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
                val add = src[(y + r + 1).coerceIn(0, h - 1) * w + x]
                val sub = src[(y - r).coerceIn(0, h - 1) * w + x]
                sr += (add shr 16 and 0xFF) - (sub shr 16 and 0xFF)
                sg += (add shr 8 and 0xFF) - (sub shr 8 and 0xFF)
                sb += (add and 0xFF) - (sub and 0xFF)
            }
        }
    }
}
