// 来源：miuix-icons 0.9.5-rc01 `extended/Pause.kt` 的 **Regular** 字重
// （Apache-2.0，Copyright 2025/2026 compose-miuix-ui contributors，路径数据原样搬运）。
// 本地提取原因：miuix 0.9.5-rc03 删除了 miuix-icons 模块（改为可变字重 miuix-icons-symbol）。
// 只取 Regular ⇒ 字形 / 视口 / 路径与升级前**逐字节一致**，不受 symbol 默认字重影响。
package com.frederic22.hyperextreme.ui.icons

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.graphics.vector.group
import androidx.compose.ui.unit.dp

val PauseIcon: ImageVector
    get() {
        if (_pauseIcon != null) return _pauseIcon!!
        _pauseIcon = ImageVector.Builder(
            name = "PauseIcon",
            defaultWidth = 24.0f.dp,
            defaultHeight = 24.0f.dp,
            viewportWidth = 1134.0f,
            viewportHeight = 1134.0f,
        ).apply {
            group(scaleY = -1.0f, translationY = 1134.0f) {
                addPath(
                    pathData = listOf(
                        PathNode.MoveTo(892.5f, 124.5f),
                        PathNode.VerticalTo(1009.5f),
                        PathNode.QuadTo(892.5f, 1023.5f, 884.5f, 1031.5f),
                        PathNode.QuadTo(876.5f, 1039.5f, 862.5f, 1039.5f),
                        PathNode.HorizontalTo(832.5f),
                        PathNode.QuadTo(818.5f, 1039.5f, 810.5f, 1031.5f),
                        PathNode.QuadTo(802.5f, 1023.5f, 802.5f, 1009.5f),
                        PathNode.VerticalTo(124.5f),
                        PathNode.QuadTo(802.5f, 110.5f, 810.5f, 102.5f),
                        PathNode.QuadTo(818.5f, 94.5f, 832.5f, 94.5f),
                        PathNode.HorizontalTo(862.5f),
                        PathNode.QuadTo(876.5f, 94.5f, 884.5f, 102.5f),
                        PathNode.QuadTo(892.5f, 110.5f, 892.5f, 124.5f),
                        PathNode.Close,
                        PathNode.MoveTo(331.5f, 124.5f),
                        PathNode.VerticalTo(1009.5f),
                        PathNode.QuadTo(331.5f, 1023.5f, 323.5f, 1031.5f),
                        PathNode.QuadTo(315.5f, 1039.5f, 301.5f, 1039.5f),
                        PathNode.HorizontalTo(271.5f),
                        PathNode.QuadTo(257.5f, 1039.5f, 249.5f, 1031.5f),
                        PathNode.QuadTo(241.5f, 1023.5f, 241.5f, 1009.5f),
                        PathNode.VerticalTo(124.5f),
                        PathNode.QuadTo(241.5f, 110.5f, 249.5f, 102.5f),
                        PathNode.QuadTo(257.5f, 94.5f, 271.5f, 94.5f),
                        PathNode.HorizontalTo(301.5f),
                        PathNode.QuadTo(315.5f, 94.5f, 323.5f, 102.5f),
                        PathNode.QuadTo(331.5f, 110.5f, 331.5f, 124.5f),
                        PathNode.Close,
                    ),
                    fill = SolidColor(Color.Black),
                    fillAlpha = 1f,
                    pathFillType = PathFillType.NonZero,
                )
            }
        }.build()
        return _pauseIcon!!
    }

private var _pauseIcon: ImageVector? = null
