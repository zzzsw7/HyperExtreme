package com.frederic22.hyperextreme.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.ProgressiveBlur
import top.yukonga.miuix.kmp.blur.progressiveTextureBlur
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 页面底部的「渐隐模糊带」—— 三页底部纱 与 主页卡片区上沿 共用这一份（档 D 参数收口）。
 *
 * 参数逐项跟 miuix `0.9.5-rc03` 的 `GlassTopAppBar`（内部 `ProgressiveTopAppBarBand`）：
 *   `blurRadius = 32f` / `curve = 0.6f` / **不传 colors**（默认 `BlurColors()`，无 surface 调色）/
 *   scrim 0.56 → 0 / `graphicsLayer { alpha = 1f }`。
 * 方向按 **Bottom** 镜像（顶栏是 Top）：底边最实、越往上越透明。
 *
 * ⚠️ 两条铁律（2026-11-30 升级时确认）：
 * 1. `blurRadius` 是**绝对 dp**，不是带高的比例 —— 本组件被两种带高复用：
 *    三页纱 **75dp**（32f 占 43%）与主页 **≈396dp**（32f 只占 8%）。
 *    用户明确「先硬跟、实机哪里不对回退哪里」，所以要调只改这里一处。
 * 2. `startFraction` **不跟**顶栏：它的语义是给 `bottomContent` 留一段均匀最强模糊，
 *    我们这两条带都没有 bottomContent，强行套会在底边留一截死板的全强模糊。
 *
 * 降级（运行时不吃 shader / 没有 backdrop）由调用点自己处理（三页纱走原来的纯色遮罩）。
 *
 * @param backdrop 采样源：三页纱传内容层 `blurBackdrop`，主页传壁纸 `wallpaper`。
 * @param height 带的整体高度（含满强度段 + 衰减段），由调用点按各自版面给。
 */
@Composable
internal fun GlassFadeBand(
    backdrop: Backdrop,
    height: Dp,
    modifier: Modifier = Modifier,
) {
    val surfaceColor = MiuixTheme.colorScheme.surface
    // rc03 顶栏是 0.56 / 0.48 / 0.34 / 0.16 / 0.05 / 0（自上而下），这里镜像成自下而上。
    val scrimBrush = remember(surfaceColor) {
        Brush.verticalGradient(
            0f to Color.Transparent,
            0.10f to surfaceColor.copy(alpha = 0.05f),
            0.25f to surfaceColor.copy(alpha = 0.16f),
            0.5f to surfaceColor.copy(alpha = 0.34f),
            0.75f to surfaceColor.copy(alpha = 0.48f),
            1f to surfaceColor.copy(alpha = 0.56f),
        )
    }
    Box(
        modifier = modifier
            .height(height)
            // 强制成层，RenderEffect 在层内应用（与顶栏同一条理由）。
            .graphicsLayer { alpha = 1f }
            .progressiveTextureBlur(
                backdrop = backdrop,
                shape = RectangleShape,
                gradient = ProgressiveBlur.Bottom.copy(curve = 0.6f),
                blurRadius = 32f,
                enabled = true,
            )
            .drawWithContent {
                drawContent()
                drawRect(brush = scrimBrush)
            },
    )
}
