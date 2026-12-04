// 来源：miuix-icons 0.9.5-rc01 `extended/ChevronForward.kt` 的 **Regular** 字重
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

val ChevronForwardIcon: ImageVector
    get() {
        if (_chevronForwardIcon != null) return _chevronForwardIcon!!
        _chevronForwardIcon = ImageVector.Builder(
            name = "ChevronForwardIcon",
            defaultWidth = 24.0f.dp,
            defaultHeight = 24.0f.dp,
            viewportWidth = 1207.2f,
            viewportHeight = 1207.2f,
        ).apply {
            group(scaleY = -1.0f, translationY = 1207.2f) {
                addPath(
                    pathData = listOf(
                        PathNode.MoveTo(362.6f, 1099.6f),
                        PathNode.LineTo(333.6f, 1071.6f),
                        PathNode.QuadTo(326.6f, 1063.6f, 326.1f, 1052.6f),
                        PathNode.QuadTo(325.6f, 1041.6f, 333.6f, 1033.6f),
                        PathNode.LineTo(764.6f, 602.6f),
                        PathNode.LineTo(333.6f, 170.6f),
                        PathNode.QuadTo(325.6f, 162.6f, 326.6f, 152.6f),
                        PathNode.QuadTo(327.6f, 142.6f, 336.6f, 133.6f),
                        PathNode.LineTo(354.6f, 115.6f),
                        PathNode.QuadTo(368.6f, 101.6f, 379.1f, 101.1f),
                        PathNode.QuadTo(389.6f, 100.6f, 399.6f, 110.6f),
                        PathNode.LineTo(873.6f, 583.6f),
                        PathNode.QuadTo(881.6f, 591.6f, 881.6f, 602.6f),
                        PathNode.QuadTo(881.6f, 613.6f, 874.6f, 620.6f),
                        PathNode.LineTo(397.6f, 1097.6f),
                        PathNode.QuadTo(389.6f, 1105.6f, 379.6f, 1106.1f),
                        PathNode.QuadTo(369.6f, 1106.6f, 362.6f, 1099.6f),
                        PathNode.Close,
                    ),
                    fill = SolidColor(Color.Black),
                    fillAlpha = 1f,
                    pathFillType = PathFillType.NonZero,
                )
            }
        }.build()
        return _chevronForwardIcon!!
    }

private var _chevronForwardIcon: ImageVector? = null
