package com.frederic22.hyperextreme.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.util.Size
import android.view.Display
import com.frederic22.hyperextreme.spatial.SpatialCrop
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.roundToInt

/** 平面取景以铺满屏幕为基准，中心坐标始终相对于整张原图。 */
internal object AliveCrop {
    fun screenSize(ctx: Context): Size {
        val dm = ctx.resources.displayMetrics
        val mode = ctx.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)?.mode
        return Size(mode?.physicalWidth ?: dm.widthPixels, mode?.physicalHeight ?: dm.heightPixels)
    }

    fun encode(crop: SpatialCrop.Crop): FloatArray =
        floatArrayOf(crop.cx, crop.cy, crop.zoom)

    fun decode(values: FloatArray?): SpatialCrop.Crop {
        if (values == null || values.size != 3 || values.any { !it.isFinite() }) return SpatialCrop.DEFAULT
        return SpatialCrop.clamp(SpatialCrop.Crop(values[0], values[1], values[2]))
    }

    fun read(meta: JSONObject?, key: String): SpatialCrop.Crop {
        val values = meta?.optJSONArray(key) ?: return SpatialCrop.DEFAULT
        return decode(FloatArray(3) { values.optDouble(it).toFloat() })
    }

    fun clamp(crop: SpatialCrop.Crop, srcW: Float, srcH: Float, outW: Float, outH: Float): SpatialCrop.Crop {
        val scale = max(outW / srcW, outH / srcH) * crop.zoom
        return SpatialCrop.clampHalf(crop, outW / (2f * srcW * scale), outH / (2f * srcH * scale))
    }

    fun placement(crop: SpatialCrop.Crop, srcW: Float, srcH: Float, outW: Float, outH: Float): RectF {
        val c = clamp(crop, srcW, srcH, outW, outH)
        val scale = max(outW / srcW, outH / srcH) * c.zoom
        val w = srcW * scale
        val h = srcH * scale
        val left = outW / 2f - c.cx * w
        val top = outH / 2f - c.cy * h
        return RectF(left, top, left + w, top + h)
    }

    /** 保留 alpha。返回值可能就是原图，回收由调用方负责。 */
    fun render(src: Bitmap, crop: SpatialCrop.Crop, w: Int, h: Int): Bitmap {
        if (crop == SpatialCrop.DEFAULT && src.width == w && src.height == h) return src
        val dst = placement(crop, src.width.toFloat(), src.height.toFloat(), w.toFloat(), h.toFloat())
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { out ->
            Canvas(out).drawBitmap(src, null, dst, Paint(Paint.FILTER_BITMAP_FLAG))
        }
    }

    fun preview(src: Bitmap, crop: SpatialCrop.Crop, screen: Size, width: Int): Bitmap =
        render(src, crop, width, (width * screen.height.toFloat() / screen.width).roundToInt())

    data class Applied(
        val lock: SpatialCrop.Crop,
        val desktop: SpatialCrop.Crop,
        val followLock: Boolean,
        val desktopBlur: Boolean,
    )

    fun readApplied(ctx: Context, id: String): Applied {
        val result = runCatching {
            ctx.contentResolver.call(MaskProvider.configUri(), MaskProvider.METHOD_ALIVE_CROP, id, null)
        }.getOrNull()
        return Applied(
            lock = decode(result?.getFloatArray("lockCrop")),
            desktop = decode(result?.getFloatArray("desktopCrop")),
            followLock = result?.getBoolean("followLock") == true,
            desktopBlur = result?.getBoolean("desktopBlur") == true,
        )
    }
}
