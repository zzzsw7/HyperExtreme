package com.frederic22.hyperextreme.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRowDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.roundToInt

/**
 * 光栅浮页的两种内容形态（2026-11-28）。
 *
 * **互斥**：一个组要么是图片光栅（2~16 张），要么是视频光栅（1 段视频）。
 * 但"互斥"只在点 ✔ 时落地 —— 切换 tab 不清空任何一侧，理由见 `RasterGroupSheet` 的收尾判定。
 */
internal enum class RasterMode { Image, Video }

/** TabRow 的两段文案（顺序 = `RasterMode.ordinal`）。 */
private val MODE_TABS = listOf("图片", "视频")

/**
 * 「图片 / 视频」切换条。
 *
 * 造型用 miuix 的 `GlassSegmentedTabRow`（相连轨道 + 滑动指示器），不是 `GlassTabRow`
 * （那两行是独立胶囊，和底栏不是一套几何）。
 *
 * ## 模糊降级
 *
 * `GlassSegmentedTabRow` 的 `backdrop` 参数是**非空** `Backdrop`，而我们的 [LocalPageBackdrop]
 * 是 `Backdrop?`（拿不到录制源时为 null）。但组件**内部本来就支持退化** ——
 * `resolvedBackdrop == null` 时 `targetRamp` 归零、只画 `drawRect(trackColor)`
 * （`restingTrackColor()` 的注释：Opaque, so nothing shows through the control at rest）。
 *
 * 所以这里判一次：有 backdrop 用官方组件，没有就自绘同几何的纯色版（颜色 / 高度 / 间距
 * 全部取 `GlassSegmentedTabRowDefaults` 的公开常量），与底栏
 * （`GlassNavigationBar.kt` 的 `fallback = if (backdrop == null || !isRuntimeShaderSupported())`）
 * 同一套口径。
 *
 * 补充：在 `GlassBottomSheet` 内部时，真正的采样源是**浮页自己的 backdrop** ——
 * sheet 通过 `LocalGlassHeaderContext` 提供了它，而组件取值是
 * `headerContext?.backdrop ?: backdrop`，优先用 sheet 的。传进来的页面 backdrop 只是兜底。
 */
@Composable
internal fun RasterModeTabRow(
    selected: Int,
    onSelect: (Int) -> Unit,
    backdrop: Backdrop?,
    modifier: Modifier = Modifier,
) {
    // 2026-12-04（上游 1102007①）：miuix `GlassSegmentedTabRow` 内部是
    // `LaunchedEffect(index, settleGeneration, …)` **双 key** —— 抬手时它的 `finally` 会
    // `settleGeneration++`（重启一次），pager 滚过中点后 `index` 变又重启一次，
    // 第二次打断第一次的 `Animatable.animateTo` ⇒ 指示器「滑一下、顿一下、再滑」。
    // 绕开：`selected` 改用**点击时立即跟随**的本地状态，让两个 key 同帧变。
    // ⚠️ 临时补丁，miuix 修好后删（上游同样标注）。
    var localSelected by remember { mutableIntStateOf(selected) }
    LaunchedEffect(selected) { localSelected = selected }
    val sel = localSelected
    val select: (Int) -> Unit = { localSelected = it; onSelect(it) }

    if (backdrop != null) {
        GlassSegmentedTabRow(
            tabs = MODE_TABS,
            selectedIndex = sel,
            onSelect = select,
            backdrop = backdrop,
            modifier = modifier,
        )
    } else {
        FlatSegmentedTabRow(
            selected = sel,
            onSelect = select,
            modifier = modifier,
        )
    }
}

/** 无模糊时的退化版：同几何的纯色轨道 + 实心指示器（不做滑动动画，只在切换时换位）。 */
@Composable
private fun FlatSegmentedTabRow(
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val h = GlassSegmentedTabRowDefaults.Height
    val shape = GlassSegmentedTabRowDefaults.shape(h)
    val trackColor = GlassSegmentedTabRowDefaults.restingTrackColor()
    val indicatorColor = GlassSegmentedTabRowDefaults.indicatorColor()
    val pad = GlassSegmentedTabRowDefaults.TrackPadding
    val gap = GlassSegmentedTabRowDefaults.TabGap
    val contentColor = MiuixTheme.colorScheme.onSurface

    Box(
        modifier
            .fillMaxWidth()
            .height(h)
            .clip(shape)
            .background(trackColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            horizontalArrangement = Arrangement.spacedBy(gap),
        ) {
            MODE_TABS.forEachIndexed { i, label ->
                val on = i == selected
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(shape)
                        .background(if (on) indicatorColor else Color.Transparent)
                        .clickable { onSelect(i) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = MiuixTheme.textStyles.subtitle,
                        color = contentColor,
                    )
                }
            }
        }
    }
}

/**
 * 「高度跟手插值」的容器（2026-11-28 用户定：图片 = 1、视频 = 0.5，滚到一半就 0.75）。
 *
 * ## 为什么不能直接给 pager 设高度
 *
 * `HorizontalPager` 的测量是**先量子页、再定自身高度**（取所有页最大值）。
 * 一旦给 pager 一个动态高度，子页就被这个高度约束住 —— 高度一降，图片页会被压扁。
 * 所以这里在 [Modifier.layout] 里**用无界高度测子级**（`maxHeight = Constraints.Infinity`），
 * 再按插值高度报给父级，超出的部分由 [clipToBounds] 裁掉。
 *
 * ## 为什么写在 layout 里而不是组合阶段
 *
 * `currentPageOffsetFraction` 每帧都在变。如果在组合阶段读它，整个浮页会**每帧重组**；
 * 写在测量阶段只会触发 remeasure（pager 本来就要每帧重新布局），子树组合完全不碰。
 *
 * ## 进度口径
 *
 * `currentPageOffsetFraction ∈ [-0.5, 0.5]`，符号随跨越中点翻转
 * ⇒ `currentPage + offsetFraction` 是**单调的 0..1 连续值**，不需要额外校正。
 *
 * ## 已知副作用
 *
 * 高度在降、图片页内容高度不变 ⇒ 图片 → 视频 方向滑到中段时，**正在滑出的图片页底部会被裁**
 * （约 110dp，遮罩按钮那一行）。用户 2026-11-28 已确认接受（"滚动时也没人会点 button"）。
 *
 * @param hImage 图片页的自然高度（px）。0 = 还没测到。
 * @param hVideo 视频页的自然高度（px）。0 = 还没测到。
 */
@Composable
internal fun AdaptiveModeHeight(
    pager: PagerState,
    hImage: Int,
    hVideo: Int,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val ready = hImage > 0 && hVideo > 0
    Box(
        modifier
            .fillMaxWidth()
            // 两页都还没测到时先隐形：浮页本身有滑入动画，这一帧的差异看不见。
            .then(if (ready) Modifier else Modifier.alpha(0f))
            .clipToBounds()
            .layout { measurable, constraints ->
                val placeable = measurable.measure(
                    constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity),
                )
                val h = if (!ready) {
                    placeable.height
                } else {
                    val t = (pager.currentPage + pager.currentPageOffsetFraction).coerceIn(0f, 1f)
                    (hImage + (hVideo - hImage) * t).roundToInt()
                }
                layout(
                    placeable.width.coerceIn(0, constraints.maxWidth),
                    h.coerceIn(0, constraints.maxHeight),
                ) {
                    placeable.placeRelative(0, 0)
                }
            },
    ) {
        content()
    }
}
