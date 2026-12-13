package com.frederic22.hyperextreme.ui

import android.graphics.Bitmap
import android.graphics.RectF
import android.util.Size
import android.view.RoundedCorner
import android.view.View
import android.view.WindowManager
import com.frederic22.hyperextreme.data.CoverBitmap
import com.frederic22.hyperextreme.spatial.SpatialCrop
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size as GeomSize
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.frederic22.hyperextreme.ui.icons.AddIcon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.BlendColorEntry
import top.yukonga.miuix.kmp.blur.BlurDefaults
import top.yukonga.miuix.kmp.blur.textureBlur
import top.yukonga.miuix.kmp.glass.glassPanel
import top.yukonga.miuix.kmp.material.GlassDefaults
import top.yukonga.miuix.kmp.material.GlassEdgeStrokes
import top.yukonga.miuix.kmp.material.GlassMaterials
import top.yukonga.miuix.kmp.material.GlassShape
import top.yukonga.miuix.kmp.squircle.SquircleDefaults
import top.yukonga.miuix.kmp.squircle.addSquircleRect
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File

/**
 * 光栅壁纸**两处**共用的卡片零件（2026-11-04 抽出来）：
 * 一级页的卡片流（`RasterWallpaperPage`）和二级页的组合编辑浮页（`RasterGroupSheet`）
 * 用的是同一套"竖屏卡片"视觉，抽出来免得两边各写一份、改一处漏一处。
 *
 * 这里只放**纯视觉**的东西：尺寸比例、加号卡、描边、删除钮、封面解码。
 * 任何跟卡片流滚动 / 浮页状态有关的逻辑都留在各自的文件里。
 */

// ------------------------------------------------------------------ 比例

/** 卡宽 ÷ 屏宽（用户 2026-11-03 拍板：37% 与 55.5% 之间取 45%）。 */
internal const val CARD_WIDTH_RATIO = 0.45f

/** 卡片圆角 ÷ 卡宽（浮页槽位沿用同一比例：144dp 宽 ⇒ 19.6dp）。 */
internal const val CARD_RADIUS_RATIO = 0.136f

/** 「新建」卡的加号圆直径 ÷ 卡宽。 */
internal const val ADD_CIRCLE_RATIO = 0.27f

/** 「新建」卡的加号图标 ÷ 卡宽。 */
internal const val ADD_ICON_RATIO = 0.14f

/** 删除钮圆直径 ÷ 卡宽（范例图约 0.16 卡宽；540px 卡宽下 ≈ 29dp）。 */
internal const val DELETE_CIRCLE_RATIO = 0.16f

/** 删除钮圆心相对卡角的**内收**比例（0.5 = 数学角点，会看着跑到卡片外）。 */
internal const val CARD_BADGE_CENTER_RATIO = 0.25f

/** 删除钮里横杠的长度 ÷ 圆直径。 */
internal const val DELETE_BAR_WIDTH_RATIO = 0.44f

internal val CARD_STROKE_WIDTH = 1.dp

/** 卡片常态内描边。浅色用纯黑，深色用纯白。 */
@Composable
internal fun cardStrokeColor(): Color = cardStrokeBaseColor().copy(alpha = 0.1f)

/** 玻璃浮页「新建」卡使用更淡的描边。 */
@Composable
internal fun newCardStrokeColor(): Color = cardStrokeBaseColor().copy(alpha = 0.05f)

@Composable
private fun cardStrokeBaseColor(): Color =
    if (MiuixTheme.colorScheme.surface.luminance() < 0.5f) Color.White else Color.Black

@Composable
internal fun Modifier.cardStroke(radius: Dp): Modifier {
    val color = cardStrokeColor()
    return squircleStroke({ CARD_STROKE_WIDTH }, { color }, radius)
}

/** 删除钮出现/消失时长（一级页与浮页槽位共用，用户 2026-11-03 定 0.15s）。 */
internal const val BADGE_FADE_MS = 150

/** 删除钮显现的起始缩放（75% → 100%）。 */
internal const val BADGE_FROM_SCALE = 0.75f

/** 卡片**选中**描边：3dp 提示色（miuix 库内表达选中就是这条 squircle 描边；用户 2026-11-04 加粗）。 */
internal val SELECTED_STROKE_WIDTH = 3.dp

/**
 * 封面 / 缩略图**渐显**时长（用户 2026-11-04：解码完直接贴上会"白一下"，要 0.15s 过渡）。
 *
 * 解码在 IO 线程（`rememberCover` 的 `produceState`），位图到位那一刻才第一次组合出 `Image`；
 * 没有这一步就是从"底色"硬切到"图"，观感上闪一下。
 */
internal const val COVER_FADE_MS = 150

// ------------------------------------------------------------------ 屏幕

/**
 * 卡片上下 / 右侧要留的**余量**：删除钮圆心压在卡角上，圆顶会探出卡片
 * `(0.5 − 内收比例) × 直径`。把卡片放进可滚动容器时必须用 **`contentPadding`**
 * 把它留出来 —— 用 `Modifier.padding` 只是把 viewport 缩小，内容照样被裁。
 */
internal fun cardBadgeOverflow(cardW: Dp): Dp =
    cardW * DELETE_CIRCLE_RATIO * (0.5f - CARD_BADGE_CENTER_RATIO) + 1.dp

/**
 * 屏幕尺寸（px）。用 `maximumWindowMetrics` —— 它是**整块显示区**，
 * 含状态栏与导航栏；`screenHeightDp` 那种去掉系统栏的高度会让卡片比例偏矮。
 */
@Composable
internal fun rememberScreenSizePx(): Size {
    val ctx = LocalContext.current
    val cfg = LocalConfiguration.current
    val density = LocalDensity.current
    return remember(cfg.screenWidthDp, cfg.screenHeightDp, density) {
        runCatching {
            val b = ctx.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
            Size(b.width(), b.height())
        }.getOrElse {
            with(density) {
                Size(cfg.screenWidthDp.dp.roundToPx(), cfg.screenHeightDp.dp.roundToPx())
            }
        }
    }
}

// ------------------------------------------------------------------ 圆角

/**
 * 屏幕物理圆角（px）——**卡片圆角 = 它 × 卡宽比**（2026-11-27）。
 *
 * ## 为什么不是固定比例
 *
 * 之前 `CARD_RADIUS_RATIO = 0.136`（卡宽 × 比例）是个经验值，换台圆角不同的设备就对不上：
 * 卡片是「缩小的一屏」，圆角必须等比跟着屏幕走。小米锁屏编辑也是这么做的
 * （`CombineEditView` 的圆角动画直接用 `deviceUtil.screenRadii()`）。
 *
 * ## API
 *
 * `Display.getRoundedCorner(int)` / `RoundedCorner.getRadius()` 都是 **API 31 公开接口，
 * 不需要任何权限**（minSdk 正好 33），返回物理像素。
 * 取四角里**非 0 的最小值**：折叠屏 / 异形屏四角可能不同，取小的更保守；
 * 全为 0（无圆角设备 / 厂商没上报）⇒ 调用方退回 [CARD_RADIUS_RATIO]。
 *
 * 本机实测：四角都是 134px（44.7dp @3.0），与 `dumpsys display` 的 `roundedCorners` 一致。
 */
internal fun screenCornerRadiusPx(view: View): Float {
    val display = view.display ?: return 0f
    var best = 0f
    for (pos in intArrayOf(
        RoundedCorner.POSITION_TOP_LEFT,
        RoundedCorner.POSITION_TOP_RIGHT,
        RoundedCorner.POSITION_BOTTOM_RIGHT,
        RoundedCorner.POSITION_BOTTOM_LEFT,
    )) {
        val r = runCatching { display.getRoundedCorner(pos)?.radius ?: 0 }.getOrDefault(0)
        if (r > 0 && (best == 0f || r < best)) best = r.toFloat()
    }
    return best
}

/**
 * 卡片的圆角（px）= 屏幕圆角 × (卡宽 ÷ 屏宽)。
 *
 * 卡片流 / 浮页槽位 / 锁屏遮罩 / 视差页 / 预览卡**全部走这里**，几何口径唯一。
 * 屏幕圆角拿不到时退回旧口径（[CARD_RADIUS_RATIO]），保证任何设备都有圆角。
 */
@Composable
internal fun rememberCardRadiusPx(cardWidthPx: Float, screenWidthPx: Float): Float {
    val view = LocalView.current
    return remember(view, cardWidthPx, screenWidthPx) {
        val corner = screenCornerRadiusPx(view)
        if (corner > 0f && screenWidthPx > 0f) {
            corner * (cardWidthPx / screenWidthPx)
        } else {
            cardWidthPx * CARD_RADIUS_RATIO
        }
    }
}

// ------------------------------------------------------------------ 零件

/** 卡片封面：异步解码、离开组合即释放（懒加载列表会回收不可见的 item）。 */
@Composable
internal fun rememberCover(
    file: File?,
    output: Size,
    src: RectF? = null,
    aliveCrop: SpatialCrop.Crop? = null,
): Bitmap? {
    val bmp by produceState<Bitmap?>(initialValue = null, file, output, src, aliveCrop) {
        value = withContext(Dispatchers.IO) {
            file?.let { CoverBitmap.decode(it, output, src, aliveCrop) }
        }
    }
    return bmp
}

/**
 * 浮页里卡片该用的底色。
 *
 * ⚠️ **不能直接用 `surfaceContainerHigh`**：这套主题下它和浮页底色**完全一样**（#242424），
 * 空槽会整块融进背景（用户 2026-11-04 报的）。相册那个浮页是「底 #242424 / 卡 #434343」，
 * 这里按同样的关系算：底色往白色 lerp 14% ⇒ 本机正好 #434343，换动态取色主题也能自适应。
 *
 * ⚠️ **浅色分支也不能用 `surface`**（2026-11-07 修，用户开启 Monet 后报"卡片与浮页融成一片"）：
 * Monet 浅色下 `surface` 与浮页底 `surfaceContainer` 被压到同一个近白色（实测两侧都是
 * #FBF9FE），卡片整块消失、比它深一档的按钮反而成了视觉主体。改成往黑色 lerp 6%
 * ⇒ 约 #ECEAEE，底 / 卡 / 控件三层都拉得开，且任何配色下都保证至少 6% 的暗度。
 */
@Composable
internal fun rememberCardSurface(): Color {
    val cs = MiuixTheme.colorScheme
    return if (cs.surface.luminance() < 0.5f) {
        lerp(cs.surfaceContainerHigh, Color.White, 0.14f)
    } else {
        lerp(cs.surface, Color.Black, 0.06f)
    }
}

/**
 * 玻璃面上的卡片 / 内容容器底色（2026-11-18，miuix 0.9.5 玻璃浮页）。
 *
 * 官方 `guide/glass.md` 没有"玻璃上的内容卡片"专章，但官方所有玻璃组件内部的**内容层**
 * 都是同一条做法 —— `onBackground` 的低透明度色调：
 *  * `GlassDialogButton` Normal / Destructive 底 = `onBackground @ 15/255(浅) / 36/255(深)`；
 *  * `GlassNavigationBar` 的 indicator 底 = `onBackground @ 6%(浅) / 12%(深)`；
 *  * `GlassMaterials` 的颜色层也全是低 alpha 混合，没有不透明填充。
 *
 * 原来的 [rememberCardSurface] 是不透明实色（浅色往黑 lerp 6%、深色往白 lerp 14%），
 * 铺在玻璃浮页上就是"贴了一块实心板"。**玻璃上用这个函数代替它**。
 * 浮页（[RasterGroupSheet] / [AliveGroupSheet]）用它在玻璃背景上铺半透明底色。
 */
@Composable
internal fun rememberGlassCardSurface(): Color {
    val cs = MiuixTheme.colorScheme
    val isDark = cs.surface.luminance() < 0.5f
    return cs.onBackground.copy(alpha = if (isDark) 36f / 255f else 15f / 255f)
}

@Composable
private fun newCardSurface(): Color {
    val colors = MiuixTheme.colorScheme
    return if (colors.surface.luminance() < 0.5f) {
        lerp(colors.surfaceContainerHigh, Color.White, 0.05f)
    } else {
        lerp(colors.surface, Color.Black, 0.05f)
    }
}

/** 「新建」卡：深色底 + 蓝色圆形加号（视觉对齐系统锁屏编辑里的那张）。 */
@Composable
internal fun NewCard(
    cardW: Dp,
    cardH: Dp,
    radius: Dp,
    modifier: Modifier,
    /** 页面默认使用统一的新建卡底色，玻璃浮页传 [rememberGlassCardSurface]。 */
    surface: Color = newCardSurface(),
    /**
     * 描边色，`null` = 不画（默认）。
     *
     * 只有玻璃浮页传 [newCardStrokeColor]：那边底色是低透明度 tonal，没有边就分不出卡片边界；
     * 一级页卡片流底色是不透明实色，不需要。
     */
    stroke: Color? = null,
    /**
     * 能不能点。卡片流里只有居中的那张才可点（2026-11-05 用户要求）；
     * 浮页里这张卡不参与居中逻辑，保持默认的恒可点。
     */
    enabled: Boolean = true,
    /**
     * 不可点时把**蓝色加号淡出**（2026-11-09 用户要求）。
     *
     * 只给编辑浮页用：那里「不可点」是**选项造成的**（AOD 与锁屏一致 / 桌面跟着锁屏），
     * 留着加号等于画一个按不动的按钮。一级页卡片流的不可点是「没居中」，
     * 隐藏加号会改变现有视觉，所以那边保持默认 false。
     *
     * 动画与删除钮同一档：150ms、0.75 → 1 缩放 + alpha。
     */
    hideAddWhenDisabled: Boolean = false,
    onClick: () -> Unit,
) {
    val add by animateFloatAsState(
        targetValue = if (enabled || !hideAddWhenDisabled) 1f else 0f,
        animationSpec = tween(durationMillis = BADGE_FADE_MS),
        label = "newCardAdd",
    )
    Box(
        modifier = modifier
            .size(cardW, cardH)
            .squircleClip(radius)
            .background(surface)
            .then(
                if (stroke != null) {
                    Modifier.squircleStroke({ CARD_STROKE_WIDTH }, { stroke }, radius)
                } else {
                    Modifier
                },
            )
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (add > 0.01f) {
            Box(
                modifier = Modifier
                    .size(cardW * ADD_CIRCLE_RATIO)
                    .graphicsLayer {
                        val s = BADGE_FROM_SCALE + (1f - BADGE_FROM_SCALE) * add
                        scaleX = s
                        scaleY = s
                        alpha = add
                    }
                    .clip(CircleShape)
                    .background(MiuixTheme.colorScheme.primary),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = AddIcon,
                    contentDescription = "新建",
                    tint = MiuixTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(cardW * ADD_ICON_RATIO),
                )
            }
        }
    }
}

/**
 * **单槽选图卡**（2026-11-07 抽出）—— 锁屏遮罩页的右卡（「主体或遮罩」）与视差页共用同一份。
 *
 * 空态是加号卡（点它选图）；有图时整张卡也是选图入口，右上角挂红色删除钮。
 *
 * ⚠️ **删除钮不参与排版**：它挂在**尺寸写死**的卡盒里、用 `offset` 探出卡角 ——
 * `offset` 只改绘制位置、不改测量尺寸 ⇒ 调用方按 `cardW` 算居中时**天然不含**那半颗钮。
 * 卡本体的 `squircleClip` 必须留在**内层**，否则钮会被一起裁掉。
 *
 * @param hasImage 有没有候选图。**不能用 [bitmap] 判**：预览是异步解码的，头一两帧还是 null，
 *   用它判会闪一下加号卡（遮罩页 / 视差页都踩过）。
 * @param enabled 选图入口是否可点（处理中、替换生效中都传 false）。
 * @param onClear 删除钮的动作。**恒可点**（与卡片流一致：处理中照样显示，闸门写在回调里），
 *   需要拦的业务条件（如"生效中请先关闭替换"）由调用方自己判。
 */
@Composable
internal fun PickCard(
    cardW: Dp,
    cardH: Dp,
    radius: Dp,
    surface: Color,
    hasImage: Boolean,
    bitmap: Bitmap?,
    enabled: Boolean,
    onPick: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // 出现 / 消失动画：缩放 75% → 100%、透明度 0 → 1，0.15s（与卡片流同一档）。
    val deleteAnim by animateFloatAsState(
        targetValue = if (hasImage) 1f else 0f,
        animationSpec = tween(durationMillis = BADGE_FADE_MS),
    )
    Box(modifier = modifier.size(cardW, cardH)) {
        if (!hasImage) {
            NewCard(
                cardW = cardW,
                cardH = cardH,
                radius = radius,
                modifier = Modifier,
                enabled = enabled,
                onClick = onPick,
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .squircleClip(radius)
                    .background(surface)
                    .cardStroke(radius)
                    .clickable(enabled = enabled, onClick = onPick),
            ) {
                CardImage(bitmap, Modifier.fillMaxSize())
            }
        }
        // `> 0f` 这一段就是"消失动画还在播"的窗口 —— 图已经没了，钮还要把它播完。
        if (deleteAnim > 0f) {
            val d = cardW * DELETE_CIRCLE_RATIO
            RemoveBadge(
                diameter = d,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    // 卡片本体带 `squircleClip`（离屏 layer），不抬 z 会被压到下面。
                    .zIndex(1f)
                    .offset(
                        x = d * CARD_BADGE_CENTER_RATIO,
                        y = -d * CARD_BADGE_CENTER_RATIO,
                    )
                    .graphicsLayer {
                        val s = BADGE_FROM_SCALE + (1f - BADGE_FROM_SCALE) * deleteAnim
                        scaleX = s
                        scaleY = s
                        alpha = deleteAnim
                    },
                onClick = onClear,
            )
        }
    }
}

/**
 * 红色圆 + 白色横杠的删除钮（横杠自绘 —— 图标库的 `Remove` 不是这个形状）。
 *
 * 位置、缩放、透明度动画全由调用方决定：`modifier` 里自己写 `align` / `offset` /
 * `graphicsLayer`，这里只管长相。
 */
@Composable
internal fun RemoveBadge(
    diameter: Dp,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .size(diameter)
            .clip(CircleShape)
            .background(MiuixTheme.colorScheme.error)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(diameter)) {
            val w = size.width * DELETE_BAR_WIDTH_RATIO
            val h = 1.8.dp.toPx()
            drawRoundRect(
                color = Color.White,
                topLeft = Offset((size.width - w) / 2f, (size.height - h) / 2f),
                size = GeomSize(w, h),
                cornerRadius = CornerRadius(h / 2f, h / 2f),
            )
        }
    }
}

/**
 * 沿着 squircle 轮廓画一圈描边，**画在内容之上**。
 *
 * ⚠️ 不能直接用 miuix 的 `Modifier.squircleBorder`：它是 `onDrawBehind`，画在子内容**下面**，
 *    卡片里图片一铺满就整条盖掉了（v1.6.18 踩过）。这里复用它的 `Path.addSquircleRect`
 *    （几何完全同源），只把绘制时机换成 `onDrawWithContent`。
 *
 * `width` / `color` 是**函数**：调用方可以直接传 `animateDpAsState` / `animateColorAsState`
 * 的值，读取发生在绘制阶段 ⇒ 颜色/线宽变化只重绘、不重组整张卡。
 * （miuix 的 `TabRow` 选中指示用的也是这个"延迟读取"思路。）
 */
internal fun Modifier.squircleStroke(
    width: () -> Dp,
    color: () -> Color,
    radius: Dp,
): Modifier = drawWithCache {
    val path = Path()
    onDrawWithContent {
        drawContent()
        val w = width().toPx()
        if (w <= 0f) return@onDrawWithContent
        val innerW = size.width - w
        val innerH = size.height - w
        if (innerW <= 0f || innerH <= 0f) return@onDrawWithContent
        path.rewind()
        path.addSquircleRect(
            width = innerW,
            height = innerH,
            cornerRadius = (radius.toPx() - w / 2f).coerceAtLeast(0f),
            extension = SquircleDefaults.Extension,
            squircleEnabled = true,
        )
        translate(w / 2f, w / 2f) {
            drawPath(path, color(), style = Stroke(width = w))
        }
    }
}

/**
 * 卡片里的图（铺满裁切）；没有图就**只留底色**（不再显示「未选图」，用户 2026-11-04）。
 *
 * 图到位时走 [COVER_FADE_MS] 渐显：解码是异步的，位图回来那一帧直接贴上去会"白一下"。
 * `remember(bitmap)` 保证**换了图**（重新解码得到新对象）才重播一次，普通重组不重放。
 */
@Composable
internal fun CardImage(bitmap: Bitmap?, modifier: Modifier = Modifier) {
    if (bitmap != null) {
        var shown by remember(bitmap) { mutableStateOf(false) }
        LaunchedEffect(bitmap) { shown = true }
        val a by animateFloatAsState(
            targetValue = if (shown) 1f else 0f,
            animationSpec = tween(durationMillis = COVER_FADE_MS),
            label = "coverFade",
        )
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = null,
            // alpha 用 graphicsLayer 施加在**画出来的结果**上，不动布局与裁切。
            modifier = modifier.graphicsLayer { alpha = a },
            contentScale = ContentScale.Crop,
        )
    }
}

/**
 * **平滑圆角（squircle）Shape** —— 给 miuix `textureBlur` / 投影层用（2026-11-13）。
 *
 * 从 `SpatialCropActivity` 的私有 `CropSquircleShape` 提上来：光栅二级页的状态胶囊也要
 * 同一颗玻璃，两处必须**几何完全相同**，否则连圆角口径都会漂。
 *
 * 为什么不能用 `RoundedCornerShape`：miuix 的 `Button` 本体是 `squircleSurface`（SDF 平滑圆角）
 * 画的，而 `textureBlur(shape = …)` 收普通 Compose `Shape` —— 普通圆角会让玻璃在四角
 * **鼓出来一点**（2026-11-04 用户指出）。
 *
 * ⚠️ 下面传的 `extension = 0f` **不是实际生效值**（2026-12-05 修正）：rc04 的
 * `sanitizeExtension()` 会把它夹进 `SquircleDefaults.ExtensionMin(1f)..ExtensionMax(2f)`
 * ⇒ 真正生效的是 `extension = 1f`，即「有效角半径 = 传入的 corner × 1.0」。
 * 这一档**仍然是 squircle**（贝塞尔 handle 取 `1 - SQUIRCLE_CONTROL ≈ 0.357`），只有角尺寸越过
 * `min(宽, 高) / 2 × BLEND_THRESHOLD_RATIO(≈0.785)` 才向标准圆弧混合 —— 别把它理解成「关掉平滑」；
 * 真要普通圆角只能 `squircleEnabled = false`。
 */
internal class SquircleShape(private val corner: Dp) : Shape {
    override fun createOutline(
        size: GeomSize,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val path = Path()
        path.addSquircleRect(
            width = size.width,
            height = size.height,
            cornerRadius = with(density) { corner.toPx() },
            extension = 0f,
            squircleEnabled = true,
        )
        return Outline.Generic(path)
    }
}

/**
 * 封面卡内底部的**状态胶囊**（2026-11-13）：光栅 `16张 镜像开`、空间 `已计算缓存`、
 * Alive `启航` / `留光` —— 文案由各页在 `CoverItem.badge` 里算好传进来，这里只管画。
 *
 * 放在**每张卡自己**的底部（不是页面级浮动列）⇒ 随卡片移动、一直显示。
 * 纯展示：没有 `clickable`、没有 ripple（用户明确「不是拿来点的」）。
 *
 * ## 两种材质
 *
 * * **[glass] = true（默认，2026-11-29 起卡片流全量）**：miuix **glass** 材质
 *   （`Modifier.glassPanel` + `puredThinGlass` + `GlassEdgeStrokes`），与顶栏圆钮、底栏玻璃卡
 *   同一条 AGSL 管线。多一圈边缘高光/色调，是「玻璃」而不是「磨砂」。
 *   **配色跟主题深浅走**（用户 2026-11-29）：浅色主题浅玻璃 + 黑字、深色主题深玻璃 + 白字。
 *   [forceDark] 时不跟主题、固定深色玻璃（裁剪页背景永远是视频画面，暗底白字最稳）。
 * * **[glass] = false（旧，仅作回退）**：miuix `textureBlur` 18dp + 单层叠色。
 *   叠色与文字按主题**反色**（用户 2026-11-13 定）：浅色主题黑 **35%** + 白字、
 *   深色主题白 35% + 黑字。
 *
 * 两种材质在 AGSL 不可用 / `backdrop == null` 时都退回同一叠色的半透明底。
 */
@Composable
internal fun CoverBadge(
    text: String,
    backdrop: Backdrop?,
    modifier: Modifier = Modifier,
    /** `true` = miuix glass 材质（默认）；`false` = 老的 `textureBlur`，仅作回退。 */
    glass: Boolean = true,
    /** 只在 [glass] 时生效：固定深色玻璃 + 白字，不跟主题走。 */
    forceDark: Boolean = false,
    /** 时间类文本（`0:02 | 0:06`）用等宽数字，逐帧刷新时胶囊宽度不跳。 */
    tabularDigits: Boolean = false,
) {
    // 判 dark 用 `background`：与 `rememberGlassCardModifier` / 底栏 / 顶栏同一个口径。
    val themeDark = MiuixTheme.colorScheme.background.luminance() < 0.5f
    // glass 的深浅：forceDark 时强制 true，否则跟主题
    val glassDark = forceDark || themeDark
    // ⚠️ 两套**语义不同**的配色，不能混：
    //   glass        → 正常深浅（深色主题 = 深玻璃 + 白字）
    //   textureBlur  → 反色（深色主题 = 白 35% 底 + 黑字），这是 2026-11-13 为封面拉对比定的
    val tint = when {
        glass && glassDark -> Color.Black.copy(alpha = 0.45f)
        glass -> Color.White.copy(alpha = 0.45f)
        themeDark -> Color.White.copy(alpha = 0.35f)
        else -> Color.Black.copy(alpha = 0.35f)
    }
    val content = if (glass) {
        if (glassDark) Color.White else Color.Black
    } else {
        if (themeDark) Color.Black else Color.White
    }

    val squircle = remember { SquircleShape(16.dp) }
    val glassShape = remember { GlassShape(16.dp) }
    val surface = when {
        glass -> modifier.glassPanel(
            backdrop = backdrop,
            shape = glassShape,
            style = GlassDefaults.style(isDark = glassDark),
            material = GlassMaterials.puredThinGlass(glassDark),
            stroke = GlassEdgeStrokes.forTheme(glassDark),
            // 贴着卡片底边，加阴影反而脏（用户 2026-11-29）
            shadow = null,
            // 与顶栏圆钮 / 底栏玻璃卡一致：卡面由 material 提供，不做折射
            shading = false,
            fallback = Modifier.clip(glassShape).background(tint),
        )
        backdrop != null -> {
            val colors = BlurDefaults.blurColors(
                blendColors = listOf(BlendColorEntry(color = tint)),
            )
            modifier.textureBlur(
                backdrop = backdrop,
                shape = squircle,
                blurRadius = 18f,
                colors = colors,
            )
        }
        else -> modifier.background(tint, squircle)
    }
    // `tnum` = 等宽数字字形（字体不支持时就是普通数字，不会报错）
    val textStyle = if (tabularDigits) {
        MiuixTheme.textStyles.body2.copy(fontFeatureSettings = "tnum")
    } else {
        MiuixTheme.textStyles.body2
    }
    Box(modifier = surface, contentAlignment = Alignment.Center) {
        Text(
            text = text,
            style = textStyle,
            color = content,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}
