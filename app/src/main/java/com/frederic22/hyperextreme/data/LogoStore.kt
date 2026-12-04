package com.frederic22.hyperextreme.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * 「LOGO 调整」的图片存储与校验（2026-12-02）。
 *
 * ## 只收**带透明像素**的 PNG
 *
 * 系统设置页那个 logo 是 `MiuiVersionCard#mIconImageView` 的**背景**，外面还压着一层
 * MIUI 高级材质（`View#setMiViewBlurMode(3)` + 三个主题色的背景混合）。透明像素是让
 * 材质从字形缝里透出来的唯一途径 —— 不透明的图会把材质整块盖死（HyperChanger 的
 * 「保留高级材质」那一档就是在绕这个问题）。
 *
 * 判据原样沿用 [RasterStore.probeSubject] 的口径：**短边 512 降采样**，
 * 统计 `alpha < 250` 的像素占比：
 *
 * | 透明占比 | 结论 |
 * | --- | --- |
 * | `<= 0.1%` | 完全不带 alpha ⇒ 拒绝 |
 * | `0.1% ~ 95%` | 可用 |
 * | `> 95%` | 几乎全透明 ⇒ 拒绝（等于没有 logo） |
 *
 * ## 归一化
 *
 * 统一缩到**宽度 900px**、`density = xxhdpi(480)` ⇒ 固有尺寸 ≈ 300×N dp。
 * 这个口径让两个页面看到的一样大：设置页的容器默认就是 300dp 宽，
 * 更新页的 `ImageView` 是 `wrap_content`（按固有尺寸走）。
 *
 * ⚠️ 这里**只管导入**（跑在模块自己的进程里）。渲染侧（`com.android.settings` /
 * `com.android.updater`）读不到模块私有目录，走 [MaskProvider] 的 `logo/<which>` 通道。
 */
object LogoStore {

    private const val TAG = "HX-LOGO"

    const val SETTINGS = "settings"
    const val UPDATER = "updater"

    /** 浅色 / 深色两套图（2026-12-02 第三版）。 */
    const val LIGHT = "light"
    const val DARK = "dark"

    /** 校验用短边（与 `RasterStore.PROBE_SHORT_SIDE` 同一口径）。 */
    private const val PROBE_SHORT_SIDE = 512

    /** 存盘宽度。480dpi 下 900px = 300dp。 */
    private const val OUT_WIDTH = 900

    /** 写入时的 density（xxhdpi）。 */
    private const val OUT_DENSITY = 480

    /** 「有透明像素」的下限（与主体判定一致）。 */
    private const val ALPHA_MIN_RATIO = 0.001f

    /** 「几乎全透明」的上限 —— 超过等于一张空图。 */
    private const val ALPHA_MAX_RATIO = 0.95f

    /** `alpha` 低于这个值才算透明像素（与主体判定一致）。 */
    private const val ALPHA_THRESHOLD = 250

    /**
     * 三个布局参数的默认值：**缩放 / 上边距 / 按钮下边距**（2026-12-02 第三版）。
     *
     * 「区域高度」已砍（2026-12-02 用户实测：改 `mRootView` 与 `icon.parent` 都看不出差别，
     * 那个值本来就是 RRO 里的 4dp 级微调，不值得留一个用户看不懂的开关）。
     *
     * 宽高合并成一个系数 —— 系统的 logo 是 `ImageView` 的 **background**（`setBackgroundResource`），
     * `scaleType` 管不到它，background 默认按 `Gravity.FILL` 铺满 ⇒ 宽高比不对就**直接拉伸**。
     * 所以只让用户填「缩放」，高度由**图片自身比例**算（见 `LogoHook`），物理上不可能拉歪。
     *
     * `1.00 = 原版 280dp 宽`。
     */
    val DEFAULT_DIMEN = floatArrayOf(1.0f, 115f, 30f)

    /** 三个参数的合法区间，顺序与 [DEFAULT_DIMEN] 一致（2026-12-02 用户定）。 */
    val DIMEN_RANGES = listOf(
        0.5f..1.75f,   // 缩放
        50f..200f,     // 上边距
        10f..100f,     // 按钮下边距
    )

    /** 原版 logo 的宽度（`my_device_os_logo_width` 的出厂值）。系数 1.0 就是它。 */
    const val BASE_WIDTH_DP = 280f

    fun dir(ctx: Context): File = File(ctx.filesDir, "logo")

    /**
     * 某个页面在某个模式下的图片文件：`settings_light.png` / `updater_dark.png`。
     *
     * 两套图是系统的原生口径（`v15_xiaomi_logo` 本身就是 `-night` 别名，
     * `xiaomi_os_logo` 也有 night 变体）；只给一张的话深色主题下必然糊。
     */
    fun file(ctx: Context, which: String, mode: String): File =
        File(dir(ctx), "${which}_$mode.png")

    fun exists(ctx: Context, which: String, mode: String): Boolean = file(ctx, which, mode).isFile

    /** 两张都没选才算「未配置」。 */
    fun existsAny(ctx: Context, which: String): Boolean =
        exists(ctx, which, LIGHT) || exists(ctx, which, DARK)

    /** 导入结果。 */
    sealed interface ImportResult {
        data class Ok(val width: Int, val height: Int) : ImportResult

        /** 不是 PNG。 */
        data object NotPng : ImportResult

        /** 解码失败。 */
        data object DecodeFailed : ImportResult

        /** 没有可观比例的透明像素。 */
        data object NoAlpha : ImportResult

        /** 几乎全透明。 */
        data object AllAlpha : ImportResult

        /** 落盘失败。 */
        data class SaveFailed(val message: String?) : ImportResult
    }

    /**
     * 校验并保存（IO 线程调用）。
     *
     * @param which [SETTINGS] / [UPDATER]
     */
    fun import(ctx: Context, which: String, mode: String, uri: Uri): ImportResult = runCatching {
        val resolver = ctx.contentResolver
        val mime = resolver.getType(uri)
        // mime 可能为 null（部分文件管理器），所以主要靠文件头兜底判断，见下面 decode。
        if (mime != null && mime != "image/png") return ImportResult.NotPng

        val sample = decodeSampled(resolver, uri, PROBE_SHORT_SIDE) ?: return ImportResult.DecodeFailed
        val ratio = transparentRatio(sample)
        sample.recycle()
        if (ratio <= ALPHA_MIN_RATIO) return ImportResult.NoAlpha
        if (ratio > ALPHA_MAX_RATIO) return ImportResult.AllAlpha

        val full = decodeSampled(resolver, uri, OUT_WIDTH) ?: return ImportResult.DecodeFailed
        val scaled = scaleToWidth(full, OUT_WIDTH)
        if (scaled !== full) full.recycle()
        scaled.setDensity(OUT_DENSITY)

        val out = file(ctx, which, mode)
        out.parentFile?.mkdirs()
        val ok = runCatching {
            FileOutputStream(out).use { scaled.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }.getOrDefault(false)
        val w = scaled.width
        val h = scaled.height
        scaled.recycle()
        if (!ok) return ImportResult.SaveFailed("写入失败")
        Log.i(TAG, "导入成功 which=$which ${w}×$h")
        ImportResult.Ok(w, h)
    }.getOrElse { ImportResult.SaveFailed(it.message) }

    /** 关掉开关时清空：浅色、深色两张一起删（2026-12-02 用户要求）。 */
    fun delete(ctx: Context, which: String) {
        runCatching { file(ctx, which, LIGHT).delete() }
        runCatching { file(ctx, which, DARK).delete() }
        // 第一版留下的单张文件，顺手清掉。
        runCatching { File(dir(ctx), "$which.png").delete() }
    }

    // ───────────────────────────── 内部 ─────────────────────────────

    /** 降采样解码到「短边不超过 [shortSide]」，用于校验 / 缩放。 */
    private fun decodeSampled(
        resolver: android.content.ContentResolver,
        uri: Uri,
        shortSide: Int,
    ): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(w, h, shortSide)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    private fun sampleSizeFor(w: Int, h: Int, shortSide: Int): Int {
        var sample = 1
        while (minOf(w, h) / sample > shortSide * 2) sample *= 2
        return sample
    }

    /** `alpha < 250` 的像素占比。 */
    private fun transparentRatio(bmp: Bitmap): Float {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return 0f
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        var transparent = 0
        for (p in pixels) {
            if ((p ushr 24) < ALPHA_THRESHOLD) transparent++
        }
        return transparent.toFloat() / pixels.size
    }

    private fun scaleToWidth(src: Bitmap, targetW: Int): Bitmap {
        if (src.width <= targetW) return src
        val targetH = (src.height.toLong() * targetW / src.width).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, targetW, targetH, true)
    }
}
