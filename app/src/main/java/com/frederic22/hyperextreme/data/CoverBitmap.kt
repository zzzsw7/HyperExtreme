package com.frederic22.hyperextreme.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.Size
import com.frederic22.hyperextreme.spatial.SpatialCrop
import java.io.File
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

/** 按封面实际可见区域采样，焦点和缩放仍沿用各壁纸的取景规则。 */
internal object CoverBitmap {
    fun decode(file: File, output: Size, source: RectF? = null, aliveCrop: SpatialCrop.Crop? = null): Bitmap? =
        runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val width = bounds.outWidth
            val height = bounds.outHeight
            if (width <= 0 || height <= 0 || output.width <= 0 || output.height <= 0) return null

            val outW = output.width.toFloat()
            val outH = output.height.toFloat()
            val visible = if (aliveCrop != null) {
                val dst = AliveCrop.placement(aliveCrop, width.toFloat(), height.toFloat(), outW, outH)
                val x = width / dst.width()
                val y = height / dst.height()
                RectF(-dst.left * x, -dst.top * y, (outW - dst.left) * x, (outH - dst.top) * y)
            } else {
                val src = source ?: RectF(0f, 0f, 1f, 1f)
                val area = RectF(
                    src.left.coerceIn(0f, 1f) * width,
                    src.top.coerceIn(0f, 1f) * height,
                    src.right.coerceIn(0f, 1f) * width,
                    src.bottom.coerceIn(0f, 1f) * height,
                )
                if (area.isEmpty) area.set(0f, 0f, width.toFloat(), height.toFloat())
                val scale = max(outW / area.width(), outH / area.height())
                val halfW = outW / (2f * scale)
                val halfH = outH / (2f * scale)
                RectF(area.centerX() - halfW, area.centerY() - halfH, area.centerX() + halfW, area.centerY() + halfH)
            }

            var sample = 1
            // 浮点取景矩形贴近采样边界时允许 0.01 源像素误差。
            while ((visible.width() + 0.01f) / (sample * 2) >= outW &&
                (visible.height() + 0.01f) / (sample * 2) >= outH
            ) sample *= 2
            val region = Rect(
                ((floor(visible.left / sample).toInt() - 1) * sample).coerceAtLeast(0),
                ((floor(visible.top / sample).toInt() - 1) * sample).coerceAtLeast(0),
                ((ceil(visible.right / sample).toInt() + 1) * sample).coerceAtMost(width),
                ((ceil(visible.bottom / sample).toInt() + 1) * sample).coerceAtMost(height),
            )
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val cropped = runCatching {
                val decoder = BitmapRegionDecoder.newInstance(file.absolutePath)
                try {
                    decoder?.decodeRegion(region, options)
                } finally {
                    decoder?.recycle()
                }
            }.getOrNull()
            val raw = cropped ?: BitmapFactory.decodeFile(file.absolutePath, options) ?: return null
            if (cropped == null) region.set(0, 0, width, height)
            try {
                val sx = outW / visible.width()
                val sy = outH / visible.height()
                val target = RectF(
                    (region.left - visible.left) * sx,
                    (region.top - visible.top) * sy,
                    (region.right - visible.left) * sx,
                    (region.bottom - visible.top) * sy,
                )
                Bitmap.createBitmap(output.width, output.height, Bitmap.Config.ARGB_8888).also {
                    Canvas(it).drawBitmap(raw, null, target, Paint(Paint.FILTER_BITMAP_FLAG))
                }
            } finally {
                raw.recycle()
            }
        }.getOrNull()
}

