package com.frederic22.hyperextreme.data

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.util.Size
import com.frederic22.hyperextreme.hook.AliveMaskMotion
import com.frederic22.hyperextreme.hook.AliveLiuguang
import com.frederic22.hyperextreme.hook.AliveMaskFrames
import com.frederic22.hyperextreme.spatial.SpatialCrop
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * AOD 预览图生成（2026-11-08）。
 *
 * 把锁屏图渲染成「AOD 小球」的**静态预览**，给浮页里的 AOD 卡显示。
 * 公式与 [com.frederic22.hyperextreme.hook.AliveGlCore.LENS_FRAG] 同源，
 * 但这里是 CPU 侧一次性出图，不需要 GL。
 *
 * 参数取 AOD 三态那一档：
 * * 模糊半径 22、`scale` 0.22（半径 = 0.22 屏宽）、`distortion` 9（内部再除以 scale）；
 * * 球心**固定屏幕高度 0.5**（用户 2026-11-08 指定），不跟时钟；
 * * 圆外纯黑；装饰按 5 阶多项式压暗（左下最暗、右上有微光）。
 *
 * 尺寸策略：输出宽度默认 [OUT_W]（600），高度按屏幕比例 —— 预览图只用于卡片展示，
 * 全分辨率既慢又没必要。
 */
internal object AlivePreview {

    /** 输出宽度（屏幕宽的一半，够卡片放大看）。 */
    const val OUT_W = 600

    // AOD 三态参数（与 AliveGlCore.AOD_* 保持一致）
    private const val BLUR = 22f
    private const val SCALE = 0.22f
    private const val DISTORTION = 9f

    /** AOD 的装饰透明度（`AliveGlCore.AOD_DECOR_ALPHA`，提饱和用它的 0.5 倍）。 */
    private const val AOD_DECOR = 1f

    /**
     * 预览图的模糊再放大倍数（2026-11-08 用户反馈「看得出原图很诡异」）。
     *
     * 真机 AOD 的球是**一直在自转**的，运动本身掩盖了细节；预览是静止图、还能放大看，
     * 按实渲染的半径（等效 12px）就显得太清楚。这里单独加糊，只影响预览、不影响渲染。
     */
    private const val PREVIEW_BLUR_SCALE = 1.8f

    /** 球心：屏幕高度 35%（用户 2026-11-08 定，与实渲染的 `AOD_Y = 0.15` 同一个位置）。 */
    private const val CENTER_Y = 0.35f

    fun render(
        src: Bitmap,
        screen: Size,
        crop: SpatialCrop.Crop,
        outW: Int = OUT_W,
    ): Bitmap? = runCatching {
        val aspect = screen.height.toFloat() / screen.width
        val outH = (outW * aspect).roundToInt()
        val k = outW.toFloat() / screen.width

        val base = AliveCrop.render(src, crop, outW, outH)
        // 2. 模糊（半径按缩放系数走；半径 22 在 1200 宽屏上是 22px，这里按比例缩）
        val blurred = AliveDesktopBlur.boxBlur(
            base,
            (BLUR * k * PREVIEW_BLUR_SCALE / 2f).roundToInt().coerceAtLeast(1),
        )
        if (blurred !== base && base !== src) base.recycle()

        // 3. 逐像素：反向畸变 + 缩放到球面 + 装饰 + 圆外黑
        val w = outW
        val h = outH
        val srcPx = IntArray(w * h)
        blurred.getPixels(srcPx, 0, w, 0, 0, w, h)
        val out = IntArray(w * h)

        val zoom = 1f / (min(SCALE, 0.5f) * 4f)          // AOD: 1.136
        val alphaD = DISTORTION / SCALE                   // AOD: 40.9
        val cx = 0.5f
        val cy = CENTER_Y * aspect                        // uv 空间的球心（y 已乘 aspect）
        val radius = SCALE

        for (py in 0 until h) {
            val uy = py.toFloat() / h * aspect
            for (px in 0 until w) {
                val ux = px.toFloat() / w
                val dx = ux - cx
                val dy = uy - cy
                val dist = sqrt(dx * dx + dy * dy)
                val idx = py * w + px
                if (dist > radius) {
                    out[idx] = 0xFF000000.toInt()
                    continue
                }
                // **正向映射**（与 `lens_photo_frag.glsl:57` 逐字一致，不要反解！）：
                //   distortionUV = zoomPoint(uv + lensDistortion(uv − center, α), center, zoom)
                //                = center + r · (2 − α·r²) · zoom
                // 屏幕像素 → 采样坐标是正向的；之前写成「反解 α·s³ − s + t = 0」是错的
                //（那个方程在 AOD 的 α=40.9 下经常无解 / 牛顿发散）。
                val f = 2f - alphaD * (dx * dx + dy * dy)
                val sux = cx + dx * f * zoom
                val suy = cy + dy * f * zoom
                // 双线性：GL 侧是 `GL_LINEAR` + mipmap。原来用 `toInt()`（最近邻），
                // 预览的球内会多出一层硬锯齿，和实渲染对不上（2026-11-09）。
                val fx = (sux * w - 0.5f).coerceIn(0f, w - 1.001f)
                val fy = (suy / aspect * h - 0.5f).coerceIn(0f, h - 1.001f)
                val x0 = fx.toInt()
                val y0 = fy.toInt()
                val tx = fx - x0
                val ty = fy - y0
                val x1 = if (x0 + 1 < w) x0 + 1 else x0
                val y1 = if (y0 + 1 < h) y0 + 1 else y0
                val c00 = srcPx[y0 * w + x0]
                val c10 = srcPx[y0 * w + x1]
                val c01 = srcPx[y1 * w + x0]
                val c11 = srcPx[y1 * w + x1]
                val w00 = (1f - tx) * (1f - ty)
                val w10 = tx * (1f - ty)
                val w01 = (1f - tx) * ty
                val w11 = tx * ty
                var cr = (c00 shr 16 and 0xFF) * w00 + (c10 shr 16 and 0xFF) * w10 +
                    (c01 shr 16 and 0xFF) * w01 + (c11 shr 16 and 0xFF) * w11
                var cg = (c00 shr 8 and 0xFF) * w00 + (c10 shr 8 and 0xFF) * w10 +
                    (c01 shr 8 and 0xFF) * w01 + (c11 shr 8 and 0xFF) * w11
                var cb = (c00 and 0xFF) * w00 + (c10 and 0xFF) * w10 +
                    (c01 and 0xFF) * w01 + (c11 and 0xFF) * w11

                // 装饰：**先提饱和、再压暗**，与 `LENS_FRAG` 同序同参数。
                // ⚠️ p.y 必须取反 —— shader 是 `center.y - uv.y`，原写法用 `dy`（向下为正）
                //    符号相反，球面明暗会上下颠倒（2026-11-09 对齐）。
                val a = decorAlpha(dx / radius, -dy / radius)
                if (a > 0.0001f) {
                    // increaseSaturation(color, uDecorAlpha * 0.5)，AOD 的 uDecorAlpha = 1
                    val sat = AOD_DECOR * 0.5f
                    val lum = 0.2125f * cr + 0.7154f * cg + 0.0721f * cb
                    val k = 1f + sat
                    cr = (cr * k - lum * sat).coerceIn(0f, 255f)
                    cg = (cg * k - lum * sat).coerceIn(0f, 255f)
                    cb = (cb * k - lum * sat).coerceIn(0f, 255f)
                }
                val dim = 1f - a

                // 圆边 smoothstep 混到黑
                val edge = if (dist <= radius - 0.002f) 1f else {
                    val x = ((dist - (radius - 0.002f)) / 0.002f).coerceIn(0f, 1f)
                    x * x * (3f - 2f * x)                    // smoothstep
                }
                val cover = (1f - edge)

                val r = (cr * dim * (1f - cover)).toInt().coerceIn(0, 255)
                val g = (cg * dim * (1f - cover)).toInt().coerceIn(0, 255)
                val b = (cb * dim * (1f - cover)).toInt().coerceIn(0, 255)
                out[idx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(out, 0, w, 0, 0, w, h)
        if (blurred !== src) blurred.recycle()
        result
    }.getOrNull()

    /** 遮罩样式的第 0 帧。按运行时画布取景，使用运行时同一份遮罩。 */
    fun renderMask(
        assets: AssetManager,
        src: Bitmap,
        screen: Size,
        crop: SpatialCrop.Crop,
        style: Int,
        outW: Int = OUT_W,
    ): Bitmap? = runCatching {
        val sequence = AliveMaskFrames.Sequence.forStyle(style)
        val motion = sequence.motion
        val raw = AliveCrop.preview(src, crop, screen, outW)
        val base = if (motion != null) {
            val radius = motion.blurAod * outW / screen.width * PREVIEW_BLUR_SCALE / 2f
            AliveDesktopBlur.boxBlur(raw, radius.roundToInt().coerceAtLeast(1))
        } else raw
        if (raw !== base && raw !== src) raw.recycle()
        val outH = base.height
        val source = IntArray(outW * outH)
        try {
            base.getPixels(source, 0, outW, 0, 0, outW, outH)
        } finally {
            if (base !== src) base.recycle()
        }
        val (mask, rearOff) = AliveMaskFrames.steadyPreview(assets, sequence)
        val maskSize = sequence.size
        val side = outW * (motion?.scaleAod ?: AliveLiuguang.SCALE_AOD)
        val centerY = outH * AliveLiuguang.CENTER_Y_AOD
        val radians = Math.toRadians(if (motion != null) 0.0 else -AliveLiuguang.ROT_AOD.toDouble())
        val cs = cos(radians).toFloat()
        val sn = sin(radians).toFloat()
        val aspect = screen.height.toFloat() / screen.width
        val out = IntArray(source.size) { 0xFF000000.toInt() }
        for (y in 0 until outH) {
            val dy = y + 0.5f - centerY
            if (kotlin.math.abs(dy) > side) continue
            for (x in 0 until outW) {
                val dx = x + 0.5f - outW / 2f
                val u = (cs * dx - sn * dy) / side + 0.5f
                val v = (sn * dx + cs * dy) / side + 0.5f
                if (u !in 0f..1f || v !in 0f..1f) continue
                val m = sampleRgb(mask, maskSize, maskSize, u, v)
                if (m == 0) continue
                val content = if (motion != null) AliveMaskMotion.CONTENT else 1f
                val face = photoRgb(source, outW, outH, aspect,
                    .5f + (u - .5f) / content, .5f + (v - .5f) / content)
                val back = photoRgb(source, outW, outH, aspect, u - rearOff[0], v - rearOff[1])
                val rearAlpha = (m shr 16 and 255) / 255f
                val faceAlpha = (m shr 8 and 255) / 255f
                val borderAlpha = (m and 255) / 255f
                var color = 0xFF000000.toInt()
                for (shift in 0..16 step 8) {
                    val rear = (back shr shift and 255) * 0.94f * rearAlpha
                    val border = rear * (1f - borderAlpha) + 255f * borderAlpha
                    val channel = border * (1f - faceAlpha) + (face shr shift and 255) * faceAlpha
                    color = color or (channel.roundToInt() shl shift)
                }
                out[y * outW + x] = color
            }
        }
        Bitmap.createBitmap(out, outW, outH, Bitmap.Config.ARGB_8888)
    }.getOrNull()

    private fun photoRgb(src: IntArray, w: Int, h: Int, aspect: Float, u: Float, v: Float): Int =
        sampleRgb(src, w, h, (0.5f + (u - 0.5f) * aspect).coerceIn(0.002f, 0.998f),
            v.coerceIn(0.002f, 0.998f))

    private fun sampleRgb(src: IntArray, w: Int, h: Int, u: Float, v: Float): Int {
        val fx = (u * w - 0.5f).coerceIn(0f, w - 1f)
        val fy = (v * h - 0.5f).coerceIn(0f, h - 1f)
        val x0 = fx.toInt()
        val y0 = fy.toInt()
        val x1 = (x0 + 1).coerceAtMost(w - 1)
        val y1 = (y0 + 1).coerceAtMost(h - 1)
        val tx = fx - x0
        val ty = fy - y0
        val c00 = src[y0 * w + x0]
        val c10 = src[y0 * w + x1]
        val c01 = src[y1 * w + x0]
        val c11 = src[y1 * w + x1]
        var color = 0
        for (shift in 0..16 step 8) {
            val top = (c00 shr shift and 255) * (1f - tx) + (c10 shr shift and 255) * tx
            val bottom = (c01 shr shift and 255) * (1f - tx) + (c11 shr shift and 255) * tx
            color = color or ((top * (1f - ty) + bottom * ty).roundToInt() shl shift)
        }
        return color
    }

    /** 与 shader 同一条 5 阶多项式（对官方 lens_decorator.png 的 alpha 拟合）。 */
    private fun decorAlpha(u: Float, v: Float): Float {
        val u2 = u * u; val u3 = u2 * u; val u4 = u3 * u; val u5 = u4 * u
        val v2 = v * v; val v3 = v2 * v; val v4 = v3 * v; val v5 = v4 * v
        val s = 0.17079832f +
            0.38000503f * v + 0.27049240f * v2 - 0.02328848f * v3 -
            0.08169705f * v4 - 0.01471029f * v5 -
            0.37975070f * u - 0.16269897f * u * v + 0.23632210f * u * v2 +
            0.13708094f * u * v3 - 0.07022234f * u * v4 +
            0.27037001f * u2 - 0.23601462f * u2 * v - 0.06374525f * u2 * v2 +
            0.04455454f * u2 * v3 +
            0.02329872f * u3 + 0.13719989f * u3 * v - 0.04486833f * u3 * v2 -
            0.08159617f * u4 + 0.07015046f * u4 * v +
            0.01459191f * u5
        return s.coerceIn(0f, 0.8f)
    }

}
