package com.frederic22.hyperextreme.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.frederic22.hyperextreme.data.MAX_VIDEO_MS
import com.frederic22.hyperextreme.data.MIN_VIDEO_MS
import kotlinx.coroutines.flow.drop
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 视频裁剪条（2026-11-29）—— 结构照抄小米
 * `com.android.thememanager.videoedit.widget.ClipFrameView` + `VideoClipDragView`。
 *
 * ## 数值来源（全部从小米 APK 的资源表读出来的实值）
 *
 * | 项 | 值 |
 * |---|---|
 * | 条高 `video_edit_clip_frame_height` | 56dp |
 * | 选区框描边 | 2dp、**直角**（用户 2026-11-29 要求取消圆角），色 `#FFFFB700` |
 * | 把手 | 16dp 宽、外缘圆角 12.8dp、2×16dp 胶囊竖杠（相册编辑口径） |
 * | 左右外边距 | 82px ≈ 27dp |
 * | 两侧遮罩 | black 60% |
 * | 缩略图格子宽 | **条高 × 视频宽高比**（`VideoBar.t8r`，确保不变形） |
 *
 * **把手与框线的位置关系**（2026-11-29 用户要求「把手不动、框线内移」）：
 *
 * ```
 * [遮罩][把手][框线 ──── 选区 ──── 框线][把手][遮罩]
 * ```
 *
 * 和相册编辑 `VideoTrimBox.onDraw` 一致 —— 把手在框线**外侧**、两者不重叠。
 *
 * ## 交互模型（和小米完全一致）
 *
 * * **横滑缩略图** = 平移"6 秒窗口"（`scrollStart` 变，把手位置不动，所以 trim 跟着变）
 * * **拖左右把手** = 在窗口内收窄/放宽选区（1~[MAX_VIDEO_MS] 秒）
 *
 * 两种状态分开存：[leftInset] / [rightInset] 是"把手相对最小位置的内缩量"，与滚动无关；
 * `trimIn/trimOut` 由「滚动起点 + 内缩量」实时算出。这样滚动时把手不会跟着漂。
 */
private val BAR_H = 56.dp

/** 左右外边距（小米 82px @3x ≈ 27dp）。 */
private val EDGE_MARGIN = 27.dp

/**
 * 把手宽 **16dp**、外缘圆角 **8dp**、中间 **2×16dp 胶囊竖杠**
 * —— 造型取自相册编辑（`com.miui.mediaeditor`）的 `video_left/right_drag_bar_enable`：
 * 那个 vector 是 `viewport 16×56`，主体 path 的外缘圆角 12.8、内侧直角，
 * 抓握件是 `x∈[7,9] y∈[20,36]` 的圆头竖杠（黑 alpha 0.9）。
 *
 * 圆角从相册编辑的 12.8dp **收到 8dp**（用户 2026-11-29：太大了，小一点）。
 */
private val HANDLE_W = 16.dp

/** 外缘圆角（相册编辑原值 12.8dp，用户要求小一点 ⇒ 8dp = 宽的一半）。 */
private val HANDLE_CORNER = 8.dp

/** 缩略图格子宽（小米 `video_edit_clip_item_height` = **46dp**，条高 56dp ⇒ 0.82 ≈ 3:4）。 */
private val ITEM_W = 46.dp

/** 抓握竖杠：宽 2dp、高 16dp（相册编辑 viewport 里 2×16）。 */
private val GRIP_W = 2.dp
private val GRIP_H = 16.dp

/** 选区描边框（小米 `video_edit_clip_frame_focus_stroke_width` = 2dp）。 */
private val FRAME_STROKE = 2.dp

/** 主色 = 相册编辑的 `@color/primary` **#FFFFB700**（把手与选区框线同一色）。 */
private val HIGHLIGHT = Color(0xFFFFB700)

/** 两侧不可用区遮罩（小米 `black_60_transparent`）。 */
private val MASK = Color(0x99000000)

/** 抓握竖杠：黑 alpha 0.9（相册编辑 vector 里的 `fillAlpha=0.9`）。 */
private val GRIP = Color(0xE6000000)

/**
 * @param trimIn / [trimOut] 当前选区（ms），由本组件**通过 [onTrimChange] 上报**，
 *   外部只负责持有并回灌（用于显示"0:02 | 0:06"和 seek）。
 */
@Composable
internal fun VideoTrimBar(
    thumbs: VideoThumbs,
    durationMs: Long,
    videoW: Int,
    videoH: Int,
    onTrimChange: (Long, Long) -> Unit,
    /**
     * 拖拽开始（滚缩略图 / 拖把手）。小米 `ClipFrameListener.toq()` 对应：暂停预览。
     */
    onScrubStart: () -> Unit = {},
    /**
     * 拖拽结束。小米 `ClipFrameListener.k(trimIn, trimOut)` 对应：seek 回起点 + **自动播一次**。
     */
    onScrubEnd: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    if (durationMs <= 0L || videoW <= 0 || videoH <= 0) {
        Box(modifier.fillMaxWidth().height(BAR_H).background(MASK))
        return
    }
    val density = LocalDensity.current
    // 窗口最大长度：原片比 6 秒短就是全长（小米 `Math.min(jZy, 6000L)`）
    val maxClip = minOf(durationMs, MAX_VIDEO_MS)

    BoxWithConstraints(modifier.fillMaxWidth().height(BAR_H)) {
        val barHPx = with(density) { BAR_H.toPx() }
        val marginPx = with(density) { EDGE_MARGIN.toPx() }
        val handlePx = with(density) { HANDLE_W.toPx() }
        val strokePx = with(density) { FRAME_STROKE.toPx() }
        val viewportPx = constraints.maxWidth - marginPx * 2
        if (viewportPx <= 0f) return@BoxWithConstraints

        /**
         * 缩略图的**逻辑视口** = 框线内边缘之间 = `viewportPx` 去掉两个把手。
         *
         * 框线是**缩进把手里面**画的（见 Canvas 里 `frameL/frameR` 的推导），不额外占宽度，
         * 所以这里不减 stroke。
         *
         * `pxPerMs` 按它算 ⇒ 选区满量程（6 秒）恰好铺满框内；
         * 缩略图内容本身**不做裁剪**（用 `contentPadding` 而不是 `padding`）——
         * 内容够长时会滑进两侧把手/遮罩下面，让人一眼看出「这条能拖」。
         */
        val innerPx = (viewportPx - handlePx * 2).coerceAtLeast(1f)

        val pxPerMs = innerPx / maxClip.toFloat()
        val minSpanPx = MIN_VIDEO_MS * pxPerMs
        // 内容总宽（可滚范围 = 它 - innerPx）
        val contentPx = durationMs * pxPerMs
        // 格子宽**固定 46dp**（小米 `video_edit_clip_item_height` = 46dp；条高 56dp ⇒ 比例
        // 46:56 = 0.82，接近 3:4），与视频宽高比**无关**。
        // 小米就是固定格子 + center-crop（`ThumbnailView.onSizeChanged` 里按"更宽就按高对齐、
        // 更窄就按宽对齐"算 scale），所以窄视频不会被压成一条、宽视频也不会占半条。
        val itemPx = with(density) { ITEM_W.toPx() }
        // 完整格数 + **尾部零头**：小米 `x9kr` 的做法是「总宽 / 格宽，余数 > 0 就多一格」，
        // 最后那一格**只占余数宽度**（`ThumbnailView.onMeasure` 用传入宽度测量），
        // 图仍是 center-crop ⇒ 边缘那张是**被裁切**的，既不留白也不溢出。
        val fullCount = (contentPx / itemPx).toInt()
        val tailPx = contentPx - fullCount * itemPx
        val hasTail = tailPx > 0.5f
        val itemCount = (if (hasTail) fullCount + 1 else fullCount).coerceIn(1, 400)
        // 取图尺寸 = **center-crop 后要显示的源区域**（不是格子尺寸）：
        // 16:9 视频请求 126×154 只会拿到 126×71 的小图，再拉到 274 裁切就糊了。
        val cellAspect = itemPx / barHPx
        val videoAspect = videoW.toFloat() / videoH
        val reqW: Int
        val reqH: Int
        if (videoAspect > cellAspect) {
            // 视频比格子宽 ⇒ 按高对齐，宽度溢出（裁左右）
            reqW = (barHPx * videoAspect).roundToInt().coerceAtLeast(1)
            reqH = barHPx.roundToInt().coerceAtLeast(1)
        } else {
            // 视频比格子窄 ⇒ 按宽对齐，高度溢出（裁上下）
            reqW = itemPx.roundToInt().coerceAtLeast(1)
            reqH = (itemPx / videoAspect).roundToInt().coerceAtLeast(1)
        }

        // 把手内缩量（相对"窗口满载"的位置）。滚动时不动 ⇒ 滚动的语义就是平移窗口。
        var leftInset by remember { mutableFloatStateOf(0f) }
        var rightInset by remember { mutableFloatStateOf(0f) }
        val maxInset = (innerPx - minSpanPx).coerceAtLeast(0f)

        val listState = rememberLazyListState()
        // 滚缩略图 = 小米的 "拖拽条"：开始暂停、松手自动播一次。
        // `drop(1)` 跳过 `isScrollInProgress` 的初始 false，否则一进页面就当成"拖完了一次"。
        // ⚠️ 两个回调要经 `rememberUpdatedState` 包一层再进 key —— 它们每次重组都是新实例，
        //    直接进 key 会让 effect 重启、`drop(1)` 把"正在滚动"的状态也跳掉。
        val curOnScrubStart by rememberUpdatedState(onScrubStart)
        val curOnScrubEnd by rememberUpdatedState(onScrubEnd)
        LaunchedEffect(listState) {
            snapshotFlow { listState.isScrollInProgress }
                .drop(1)
                .collect { scrolling ->
                    if (scrolling) curOnScrubStart() else curOnScrubEnd()
                }
        }
        // LazyRow 的"已滚动像素"：首个可见 item 的序号 × 格宽 + 格内偏移
        val scrollPx = listState.firstVisibleItemIndex * itemPx +
            listState.firstVisibleItemScrollOffset
        val scrollStartMs = (scrollPx / pxPerMs)
            .coerceIn(0f, (durationMs - maxClip).coerceAtLeast(0).toFloat())
        val trimIn = (scrollStartMs + leftInset / pxPerMs).toLong()
        val trimOut = (scrollStartMs + maxClip - rightInset / pxPerMs).toLong()

        LaunchedEffect(trimIn, trimOut) {
            onTrimChange(
                trimIn.coerceIn(0L, (durationMs - MIN_VIDEO_MS).coerceAtLeast(0L)),
                trimOut.coerceIn(
                    (trimIn + MIN_VIDEO_MS).coerceAtLeast(MIN_VIDEO_MS),
                    durationMs,
                ),
            )
        }

        // ── 缩略图（可横滑 = 平移窗口）──
        //
        // 用 **`contentPadding` 而不是 `padding`**（用户 2026-11-29 明确）：
        // 前者只是内容前后的留白 ⇒ 滚到两端时第一格 / 最后一格正好落在**框线内侧**，
        // 但滚到中间态时内容会滑进两侧把手与遮罩下面（可见）⇒ 一眼看出「这条能拖」；
        // 后者会把整条内容裁进框内，长视频看起来像「已经到头了」。
        //
        // `startPad + endPad = 2×(margin + handle)` ⇒ 视口宽 = `innerPx`，
        // 于是「滚到底」= `contentPx − innerPx`，与 `scrollStartMs` 的 coerce 上限严丝合缝。
        // 关掉 overscroll 的「拉到头/尾」弹簧：这条是**精确定位**用的拖拽条，
        // 拉出去再弹回来会让人以为选区动了。官方写法就是给 `LocalOverscrollFactory` 传 null
        // （`LocalOverscrollConfiguration` 已弃用，MIUI 版 foundation 1.13 里改成了 factory）。
        CompositionLocalProvider(LocalOverscrollFactory provides null) {
            LazyRow(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(BAR_H),
                contentPadding = PaddingValues(
                    start = EDGE_MARGIN + HANDLE_W,
                    end = EDGE_MARGIN + HANDLE_W,
                ),
                userScrollEnabled = contentPx > innerPx + 1f,
            ) {
                items(itemCount) { i ->
                    // 最后一张按余数宽度显示（小米 `f31206p`）；其余都是满格
                    val thisPx = if (hasTail && i == itemCount - 1) tailPx else itemPx
                    val thisW: Dp = with(density) { thisPx.toDp() }
                    val tMs = ((i * itemPx) / pxPerMs).toLong().coerceIn(0L, durationMs - 1)
                    // 选中范围内的格子**优先解码**（用户 2026-11-29 要求）：
                    // 滚到后段时，前排格子的请求还堵在 permit 队列里，新格子只能干等。
                    // 用「格子时间区间与选区有交集」判断，比只看起点准一格。
                    val itemSpanMs = (thisPx / pxPerMs).toLong().coerceAtLeast(1L)
                    val inSelection = tMs + itemSpanMs > trimIn && tMs < trimOut
                    val bmp: ImageBitmap? = rememberVideoFrame(
                        thumbs = thumbs,
                        timeMs = tMs,
                        // 取图尺寸 = **center-crop 后要显示的源区域**（不是格子尺寸）：
                        // 16:9 视频请求 126×154 只会拿到 126×71 的小图，再拉到 274 裁切就糊了。
                        w = reqW,
                        h = reqH,
                        priority = inSelection,
                    )
                    Box(
                        modifier = Modifier
                            .size(thisW, BAR_H)
                            .background(Color(0xFF2A2A2A)),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (bmp != null) {
                            // ⚠️ `Canvas` 默认**不裁剪**：center-crop 的溢出部分会画到
                            // 相邻格子和条外（用户 2026-11-30 报「缩略图溢出预览条」）。
                            Canvas(Modifier.size(thisW, BAR_H).clipToBounds()) {
                                // **center-crop**：按比例铺满格子、超出部分裁掉（不拉伸）。
                                // 与小米 `ThumbnailView.onSizeChanged` 同一套逻辑：
                                // 视频比格子宽就按高度对齐、比格子窄就按宽度对齐。
                                val scale = max(
                                    size.width / bmp.width.toFloat(),
                                    size.height / bmp.height.toFloat(),
                                )
                                val dw = bmp.width * scale
                                val dh = bmp.height * scale
                                drawImage(
                                    image = bmp,
                                    dstOffset = IntOffset(
                                        ((size.width - dw) / 2f).roundToInt(),
                                        ((size.height - dh) / 2f).roundToInt(),
                                    ),
                                    dstSize = IntSize(dw.roundToInt(), dh.roundToInt()),
                                )
                            }
                        }
                    }
                }
            }
        }

        // ── 覆盖层：遮罩 + 两个把手 + 选区描边 ──
        Canvas(Modifier.fillMaxWidth().height(BAR_H)) {
            // 把手位置（**和初始版一致，不内缩**）。
            //
            // 框线**缩进把手里面**（用户 2026-11-29 明确）：「为了不让框线额外多出来，
            // 所以要缩进把手里，框线的内侧与把手内侧重合」。
            // ⇒ 描边的**内侧边缘** = 把手的**内侧边缘**，`Stroke` 再往外半个线宽就是外边缘。
            // 视觉上「把手 + 框线」的总宽仍然是一个把手宽，中间那根 2dp 黑竖杠才居中
            // （画在把手外侧的话整体变 18dp，黑杠相对整体会偏 1dp）。
            val leftX = marginPx + leftInset
            val rightX = marginPx + viewportPx - rightInset - handlePx
            val stroke = strokePx
            val frameL = leftX + handlePx - stroke / 2f   // 内边缘 = leftX + handlePx
            val frameR = rightX + stroke / 2f             // 内边缘 = rightX

            // 两侧不可用区（画到框线外边缘为止；把手压在遮罩之上）
            drawRect(MASK, topLeft = Offset(0f, 0f), size = Size(frameL - stroke / 2f, size.height))
            drawRect(
                MASK,
                topLeft = Offset(frameR + stroke / 2f, 0f),
                size = Size(
                    (size.width - frameR - stroke / 2f).coerceAtLeast(0f),
                    size.height,
                ),
            )

            // ── 把手（照抄相册编辑的 vector：外缘大圆角 + 内侧直角 + 胶囊竖杠）──
            val cr = HANDLE_CORNER.toPx().coerceAtMost(handlePx)
            val leftPath = Path().apply {
                addRoundRect(
                    RoundRect(
                        rect = Rect(leftX, 0f, leftX + handlePx, size.height),
                        topLeft = CornerRadius(cr, cr),
                        topRight = CornerRadius.Zero,
                        bottomRight = CornerRadius.Zero,
                        bottomLeft = CornerRadius(cr, cr),
                    ),
                )
            }
            val rightPath = Path().apply {
                addRoundRect(
                    RoundRect(
                        rect = Rect(rightX, 0f, rightX + handlePx, size.height),
                        topLeft = CornerRadius.Zero,
                        topRight = CornerRadius(cr, cr),
                        bottomRight = CornerRadius(cr, cr),
                        bottomLeft = CornerRadius.Zero,
                    ),
                )
            }
            drawPath(leftPath, HIGHLIGHT)
            drawPath(rightPath, HIGHLIGHT)

            // ── 选区描边：画在把手**之后** ──
            // 它缩进把手内侧（内边缘与把手内边缘重合），所以必须先有把手垫底；
            // 与把手同色 ⇒ 缩进的那 2dp 肉眼看不出来，只是不再额外增加宽度。
            // 直角（用户 2026-11-29 要求取消圆角）。
            drawRect(
                color = HIGHLIGHT,
                topLeft = Offset(frameL, stroke / 2f),
                size = Size(
                    (frameR - frameL).coerceAtLeast(1f),
                    (size.height - stroke).coerceAtLeast(1f),
                ),
                style = Stroke(width = stroke),
            )

            // 抓握竖杠：2×16dp 圆头，居中（最后画，确保不被框线碰到）
            val gw = GRIP_W.toPx()
            val gh = GRIP_H.toPx()
            val gy = (size.height - gh) / 2f
            val gr = CornerRadius(gw / 2f, gw / 2f)
            drawRoundRect(
                color = GRIP,
                topLeft = Offset(leftX + handlePx / 2f - gw / 2f, gy),
                size = Size(gw, gh),
                cornerRadius = gr,
            )
            drawRoundRect(
                color = GRIP,
                topLeft = Offset(rightX + handlePx / 2f - gw / 2f, gy),
                size = Size(gw, gh),
                cornerRadius = gr,
            )
        }

        // ── 手势层：两个把手（放在 Canvas 之后，才能接住触摸）──
        val leftDrag = rememberDraggableState { d ->
            leftInset = (leftInset + d).coerceIn(0f, maxInset - rightInset)
        }
        val rightDrag = rememberDraggableState { d ->
            rightInset = (rightInset - d).coerceIn(0f, maxInset - leftInset)
        }
        Box(
            modifier = Modifier
                .offset { IntOffset((marginPx + leftInset).roundToInt(), 0) }
                .size(HANDLE_W, BAR_H)
                .draggable(
                    state = leftDrag,
                    orientation = Orientation.Horizontal,
                    onDragStarted = { onScrubStart() },
                    onDragStopped = { onScrubEnd() },
                ),
        )
        Box(
            modifier = Modifier
                .offset {
                    IntOffset((marginPx + viewportPx - rightInset - handlePx).roundToInt(), 0)
                }
                .size(HANDLE_W, BAR_H)
                .draggable(
                    state = rightDrag,
                    orientation = Orientation.Horizontal,
                    onDragStarted = { onScrubStart() },
                    onDragStopped = { onScrubEnd() },
                ),
        )
    }
}
