package com.frederic22.hyperextreme.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.theme.LocalDismissState

/** 在浮页本地坐标系内先于手柄消费整次手势，入场动画期间也无需等待窗口坐标回传。 */
internal fun groupSheetHandleBlocker(): Modifier = Modifier.pointerInput(Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val height = 24.dp.roundToPx().toFloat()
        // rc06 的手柄有最小触摸目标扩展。两侧保留标题按钮的触摸范围。
        val edge = 80.dp.toPx()
        val center = down.position.x in edge..(size.width - edge)
        val extension = if (center) {
            ((viewConfiguration.minimumTouchTargetSize.height.toPx() - height) / 2f).coerceAtLeast(0f)
        } else 0f
        if (down.position.y >= height + extension) return@awaitEachGesture
        down.consume()
        do {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            event.changes.forEach { it.consume() }
        } while (event.changes.any { it.pressed })
    }
}

@Composable
internal fun GroupDiscardDialog(show: Boolean, onCancel: () -> Unit, onDiscard: () -> Unit) {
    AppGlassDialog(
        title = "放弃更改？",
        summary = null,
        show = show,
        onDismissRequest = onCancel,
    ) {
        val dismissState = LocalDismissState.current
        Column(Modifier.fillMaxWidth()) {
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButtonLike(text = "取消", onClick = {
                    onCancel()
                    dismissState?.invoke()
                })
                Spacer(Modifier.width(20.dp))
                TextButtonLike(text = "放弃", danger = true, onClick = onDiscard)
            }
        }
    }
}
