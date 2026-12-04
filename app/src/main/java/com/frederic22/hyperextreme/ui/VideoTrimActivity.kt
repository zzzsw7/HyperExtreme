package com.frederic22.hyperextreme.ui

import android.content.Context
import android.content.Intent
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.view.Surface
import android.view.TextureView
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.frederic22.hyperextreme.applyAppSystemBars
import com.frederic22.hyperextreme.data.MAX_VIDEO_MS
import com.frederic22.hyperextreme.data.MIN_VIDEO_MS
import com.frederic22.hyperextreme.data.MaskPrefs
import com.frederic22.hyperextreme.data.RunLog
import com.frederic22.hyperextreme.data.VideoCropTranscoder
import com.frederic22.hyperextreme.requestHighRefreshRate
import com.frederic22.hyperextreme.resolveAppDark
import com.frederic22.hyperextreme.spatial.SpatialCrop
import com.frederic22.hyperextreme.ui.icons.PauseIcon
import com.frederic22.hyperextreme.ui.icons.PlayIcon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 视频裁剪页（2026-11-29）—— 骨架直接复用 [PreviewCardScaffold]（就是「显示区域」那套）。
 *
 * ## 这一页做两件事
 *
 * 1. **时长**：底部 [VideoTrimBar] 选 1~6 秒；
 * 2. **画幅**：预览卡内拖动 / 双指缩放，框永远是屏幕画幅（卡片本身），框内画面可平移放大。
 *    最终输出 = 框内内容 ⇒ **必然铺满屏幕**，同时把超过屏幕的分辨率压掉
 *    （见 [VideoCropTranscoder.outputSize]）。
 *
 * ## 铺满是怎么保证的（2026-11-29 第四版）
 *
 * **`TextureView` 的尺寸 = `baseW × baseH`（视频按 cover 放大，宽高比 == 视频比例），
 * 画幅只用 `graphicsLayer` 做 scale / translation。**
 *
 * 三条 AOSP 事实决定了这个结构：
 *
 * 1. `TextureView.onSizeChanged` 里会 `mSurface.setDefaultBufferSize(getWidth(), getHeight())`
 *    ⇒ **view 比例必须等于视频比例**，否则 buffer 就被按错比例分配，怎么调都是变形。
 *    （所以不用 `setTransform` 去「修比例」，直接从尺寸上保证。）
 * 2. `draw()` 里才是 `applyTransformMatrix()` —— matrix 要等重绘才生效，而 Compose 的
 *    AndroidViewHolder 只做 damage 重绘、不重录 RenderNode ⇒ 拖动时画面不动、播放才跳。
 * 3. 尺寸变化会把 buffer 撑到三四千像素（黑屏）⇒ 在 `onSurfaceTextureSizeChanged`
 *    里把 buffer 尺寸改回视频尺寸，让 GPU 去放大。
 *
 * 尺寸用 `Modifier.layout` 居中放进框（不撑大父容器、不建离屏层）；
 * 画幅用 `graphicsLayer`（RenderThread 直接改 RenderNode 属性，实时生效）。
 *
 * ## 播放钮与状态胶囊的玻璃（2026-11-29 第五版）
 *
 * 两者都接 `cardBackdrop`，采样源是**只包视频画面的那一层**（[BACKDROP_REFRESH_MS]）。
 * 关键在「主动踢重录」：`layerBackdrop` 是把该层录进离屏 RenderNode 再采样，
 * 而 TextureView 的帧更新不会让父层重录 ⇒ 不踢的话玻璃磨的永远是第一帧。
 * 播放中每 120ms 让画面层重绘一次（`drawWithContent` 里读一次 tick），
 * 8Hz 的重录换来玻璃跟得上视频。
 *
 * ## 手势
 *
 * 复用 `SpatialCrop` 的 `Crop(cx, cy, zoom)` 模型（显示区域页同源）：
 * `zoom = 1` 恰好 cover，`clampWith(visibleHalf, 0, 0)` 保证**永远不露边**。
 * **按下即暂停、松手不续播** —— 画面静止时微调才看得准，调完接着点 ✓。
 *
 * ## 播放策略
 *
 * 只在 `[trimIn, trimOut]` 里循环：每 50ms 查一次 `currentPosition`，越过 `trimOut` 就回跳；
 * 拖完把手停 160ms 再 seek（去抖，避免拖动过程中每帧 seek 卡住解码器）。
 *
 * 静音由设置项「视频预览时静音」控制（默认开）。**壁纸本身永远是无声的** ——
 * 转码出来的 MP4 只有视频轨。
 */
internal class VideoTrimActivity : ComponentActivity() {

    companion object {
        private const val EXTRA_URI = "uri"

        /** 结果：起点 / 终点（ms） + 画幅（uv 中心 + 额外放大） + 展示尺寸。 */
        const val RESULT_IN = "trim_in"
        const val RESULT_OUT = "trim_out"
        const val RESULT_CX = "crop_cx"
        const val RESULT_CY = "crop_cy"
        const val RESULT_ZOOM = "crop_zoom"
        const val RESULT_W = "disp_w"
        const val RESULT_H = "disp_h"

        fun intent(ctx: Context, uri: Uri): Intent =
            Intent(ctx, VideoTrimActivity::class.java).putExtra(EXTRA_URI, uri.toString())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyAppSystemBars(resolveAppDark(this, MaskPrefs(this).themeMode))
        super.onCreate(savedInstanceState)
        requestHighRefreshRate()
        val uri = intent.getStringExtra(EXTRA_URI)?.let(Uri::parse)
        if (uri == null) {
            finish()
            return
        }
        setContent {
            val prefs = remember { MaskPrefs(this) }
            val themeMode = remember { ThemeMode.of(prefs.themeMode) }
            val controller = rememberThemeController(themeMode, remember { prefs.monetColor })
            MiuixTheme(controller = controller, textStyles = HyperTextStyles) {
                VideoTrimScreen(
                    uri = uri,
                    onCancel = { finish() },
                    onDone = { inMs, outMs, crop, dw, dh ->
                        setResult(
                            RESULT_OK,
                            Intent()
                                .putExtra(RESULT_IN, inMs)
                                .putExtra(RESULT_OUT, outMs)
                                .putExtra(RESULT_CX, crop.cx)
                                .putExtra(RESULT_CY, crop.cy)
                                .putExtra(RESULT_ZOOM, crop.zoom)
                                .putExtra(RESULT_W, dw)
                                .putExtra(RESULT_H, dh),
                        )
                        finish()
                    },
                )
            }
        }
    }

    override fun onDestroy() {
        runCatching {
            WindowCompat.getInsetsController(window, window.decorView)
                .show(WindowInsetsCompat.Type.systemBars())
        }
        super.onDestroy()
    }
}

@Composable
private fun VideoTrimScreen(
    uri: Uri,
    onCancel: () -> Unit,
    onDone: (Long, Long, SpatialCrop.Crop, Int, Int) -> Unit,
) {
    val ctx = LocalContext.current
    var meta by remember { mutableStateOf<VideoCropTranscoder.Meta?>(null) }
    var trimIn by remember { mutableLongStateOf(0L) }
    var trimOut by remember { mutableLongStateOf(0L) }
    var posMs by remember { mutableLongStateOf(0L) }
    // 进入时是**暂停**态（用户 2026-11-29 要求；小米 onResume 里也不自动播）
    var playing by remember { mutableStateOf(false) }
    var surfaceTex by remember { mutableStateOf<SurfaceTexture?>(null) }
    /** 框（= 卡片内容区）的尺寸。 */
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    /** MediaPlayer 自己报的解码尺寸，只用来和 [VideoCropTranscoder.probe] 对账。 */
    var playerW by remember { mutableIntStateOf(0) }
    var playerH by remember { mutableIntStateOf(0) }
    // 画幅：cx/cy 是裁剪窗口在视频里的中心（uv），zoom 是相对 cover 的额外放大
    var crop by remember { mutableStateOf(SpatialCrop.Crop()) }

    val thumbs = remember(uri) { VideoThumbs(ctx, uri) }
    val player = remember { MediaPlayer() }
    // ⚠️ player 的 prepare→start 必须跑在**不随 composition 取消的 scope** 里：
    //    `prepare()` 是阻塞调用，不响应协程取消。如果 `LaunchedEffect` 在 prepare 期间
    //    被取消（surfaceTex / meta 变化、进出后台），`start()` 就不会执行，
    //    player 永久停在 prepared 状态 ⇒ 画面一直黑（"有概率一直黑"就是这条）。
    val playerScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    val prepareLock = remember { Mutex() }
    val firstFrame = remember { booleanArrayOf(false) }
    DisposableEffect(uri) {
        onDispose {
            playerScope.cancel()
            thumbs.release()
            runCatching { player.release() }
        }
    }

    // 元信息：**尺寸一律走 `VideoCropTranscoder.probe`（MediaExtractor）**，
    // 它和重编码那条链用的是同一份口径，预览与最终输出才能严格一致。
    LaunchedEffect(uri) {
        meta = withContext(Dispatchers.IO) { VideoCropTranscoder.probe(ctx, uri) }
        meta?.let { trimOut = minOf(it.durationMs, MAX_VIDEO_MS) }
    }

    val videoW = meta?.dispW ?: 0
    val videoH = meta?.dispH ?: 0
    // SurfaceTexture 回调（非组合路径）也要拿到最新尺寸
    val videoSize = remember { intArrayOf(0, 0) }
    videoSize[0] = videoW
    videoSize[1] = videoH

    // cover 基准下「可见区域占源 uv 的一半」—— 手势 clamp 用
    val half = remember(videoW, videoH, boxSize) {
        VideoCropTranscoder.coverHalf(videoW, videoH, boxSize.width, boxSize.height)
    }

    /**
     * 内容尺寸 = 视频按 cover 放大到刚好铺满框，**宽高比 == 视频宽高比**。
     *
     * 这是「不变形」的唯一保证：`TextureView` 只会把 buffer 拉伸到自己的 view 尺寸，
     * 所以 **view 的比例必须等于视频比例**，否则无论如何都是变形的
     * （`onSizeChanged` 里那句 `setDefaultBufferSize(getWidth(), getHeight())` 直接把
     * buffer 尺寸也设成 view 尺寸，`prepare()` 再 1:1 画 —— 比例错就一路错到底）。
     *
     * 用 `Modifier.layout` 放置（**不用 `requiredSize`**：那会把父容器撑大；
     * 也不用 `graphicsLayer`：那会多一层离屏层，TextureView 的帧更新不重录 ⇒ 黑屏）。
     */
    val baseW = remember(videoW, videoH, boxSize) {
        if (videoW <= 0 || videoH <= 0 || boxSize.width <= 0 || boxSize.height <= 0) {
            0f
        } else {
            videoW * max(
                boxSize.width.toFloat() / videoW,
                boxSize.height.toFloat() / videoH,
            )
        }
    }
    val baseH = if (baseW > 0f && videoW > 0) baseW * videoH / videoW else 0f

    // 播放器就绪（SurfaceTexture + 元信息都有了）    // 播放器就绪（SurfaceTexture + 元信息都有了）
    LaunchedEffect(surfaceTex, meta) {
        val st = surfaceTex ?: return@LaunchedEffect
        val m = meta ?: return@LaunchedEffect
        if (m.durationMs <= 0L) return@LaunchedEffect
        runCatching {
            player.setOnVideoSizeChangedListener { _, w, h ->
                playerW = w
                playerH = h
            }
        }
        val text = st
        playerScope.launch {
            prepareLock.withLock {
                var ok = false
                withContext(Dispatchers.IO) {
                    ok = runCatching {
                        player.reset()
                        player.setDataSource(ctx, uri)
                        player.setSurface(Surface(text))
                        runCatching {
                            player.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT)
                        }
                        val muted = MaskPrefs(ctx).videoPreviewMuted
                        val v = if (muted) 0f else 1f
                        player.setVolume(v, v)
                        player.prepare()
                    }.isSuccess
                }
                if (ok) {
                    // **进入时是暂停态**（小米 `VideoEditActivity` 的 `onResume` 里不自动播）：
                    // 只 seek 到选区起点、停在第一帧，等用户点播放或拖一次预览条。
                    runCatching {
                        player.seekTo(trimIn.toInt())
                        playing = false
                        posMs = trimIn
                    }
                }
            }
        }
    }

    // 对账日志（一次性）
    LaunchedEffect(meta, playerW, playerH, boxSize, baseW, baseH) {
        val m = meta ?: return@LaunchedEffect
        if (boxSize.width <= 0 || playerW <= 0) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            RunLog.append(
                ctx,
                "视频裁剪页尺寸",
                listOf(
                    "probe: enc=${m.encW}×${m.encH} rot=${m.rotation} disp=${m.dispW}×${m.dispH}",
                    "player: ${playerW}×${playerH}",
                    "box: ${boxSize.width}×${boxSize.height}",
                    "base: ${baseW.toInt()}×${baseH.toInt()}",
                ),
            )
        }
    }

    // 进度刷新 + **播到 trimOut 就停**（不是循环）。
    // 小米 `VideoEditActivity.onPlayTimelinePosition`：
    //     if (currentTime >= trimOut) { t = trimOut; pause(); }
    // 它也不 seek 回 trimIn —— 停下时画面就停在最后一帧，胶囊显示 `0:06 | 0:06`。
    val curIn by rememberUpdatedState(trimIn)
    val curOut by rememberUpdatedState(trimOut)
    LaunchedEffect(surfaceTex, meta) {
        if (surfaceTex == null || meta == null) return@LaunchedEffect
        while (true) {
            if (player.isPlaying) {
                val p = runCatching { player.currentPosition.toLong() }.getOrDefault(0L)
                if (curOut > curIn && p >= curOut) {
                    runCatching { player.pause() }
                    playing = false
                    // 只对齐**显示值**，不 seek —— 50ms 轮询最多超出 1~2 帧，
                    // seek 反而会让画面重新解码、卡一下。
                    posMs = curOut
                } else {
                    posMs = p
                }
            }
            delay(50)
        }
    }

    /**
     * 拖拽开始（滚缩略图 / 拖把手）：先停下。对应小米 `ClipFrameListener.toq()`。
     */
    fun pauseForScrub() {
        runCatching { player.pause() }
        playing = false
    }

    /**
     * 拖拽结束：回到新选区起点、**自动播一遍**。对应小米 `ClipFrameListener.k(trimIn, trimOut)`：
     * `seek(trimIn); progressBar = 0f; start()`。
     */
    fun playFromScrubEnd() {
        // 用当前值而不是捕获值：滚动/拖动刚结束，trimIn 已经是最新的。
        // （顺带兜一层：选区太短时 MediaPlayer 可能来不及渲染，直接跳过）
        if (trimOut - trimIn < MIN_VIDEO_MS / 2) return
        runCatching {
            player.seekTo(trimIn.toInt())
            player.start()
            playing = true
            posMs = trimIn
        }
    }

    fun togglePlay() {
        runCatching {
            if (player.isPlaying) {
                player.pause()
                playing = false
            } else {
                // 停在末尾时按播放 ⇒ 先回起点（小米 `play()`：`if (t >= trimOut) t = trimIn;`）
                val p = player.currentPosition.toLong()
                if (trimOut > trimIn && p >= trimOut - 20) {
                    player.seekTo(trimIn.toInt())
                    posMs = trimIn
                }
                player.start()
                playing = true
            }
        }
    }

    // ── 玻璃（2026-11-29 第五版恢复）──
    //
    // 上一版关掉它是因为「`layerBackdrop` + 动态视频 = 首帧不刷新」：miuix 的 backdrop 把
    // 这一层录进离屏 RenderNode 再采样，而 TextureView 的帧更新**不会触发父层重录**
    // ⇒ 一直是黑的，手指拖动（graphicsLayer 变化）才顺带重录一次。
    //
    // 现在改成**主动驱动重录**：播放中每 [BACKDROP_REFRESH_MS] 让画面层重绘一次
    // （见画面层的 `drawWithContent`），backdrop 就能跟上视频。代价是播放期间固定
    // 有 8Hz 左右的层重录，实测不卡就留着。
    val canBlur = remember { isRuntimeShaderSupported() }
    val cardBackdrop = if (canBlur) rememberLayerBackdrop { drawContent() } else null
    // 只在 draw 阶段被读（订阅用），值变化只触发**重绘**、不触发重组。
    val repaintTick = remember { mutableIntStateOf(0) }
    LaunchedEffect(playing, cardBackdrop) {
        if (cardBackdrop == null) return@LaunchedEffect
        while (playing) {
            delay(BACKDROP_REFRESH_MS)
            repaintTick.intValue++
        }
    }

    PreviewCardScaffold(
        title = "选择片段",
        onBack = onCancel,
        onConfirm = {
            if (trimOut - trimIn >= MIN_VIDEO_MS) {
                onDone(trimIn, trimOut, crop, videoW, videoH)
            }
        },
        actionGap = 24.dp,
        actions = {
            VideoTrimBar(
                thumbs = thumbs,
                durationMs = meta?.durationMs ?: 0L,
                videoW = videoW,
                videoH = videoH,
                onTrimChange = { i, o ->
                    trimIn = i
                    trimOut = o
                },
                onScrubStart = { pauseForScrub() },
                onScrubEnd = { playFromScrubEnd() },
            )
        },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .onSizeChanged { boxSize = it },
        ) {
            // ── 画面层（玻璃的采样源）──
            //
            // ⚠️ 只包视频画面：播放钮与胶囊必须留在**这一层之外**，否则它们会采样到
            //    自己（自模糊 ⇒ 看上去像糊了一层旧内容）。
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (cardBackdrop != null) {
                            Modifier
                                .layerBackdrop(cardBackdrop)
                                // 播放中每 [BACKDROP_REFRESH_MS] 踢一次重绘：
                                // TextureView 的帧更新不会让父层重录，必须主动触发。
                                .drawWithContent {
                                    // 只为**订阅** repaintTick（draw 阶段读到它 ⇒
                                    // 值变化只请求重绘，不重组）。
                                    repaintTick.intValue.hashCode()
                                    drawContent()
                                }
                        } else {
                            Modifier
                        },
                    ),
            ) {
                if (baseW > 0f && baseH > 0f) {
                    AndroidView(
                        factory = { c ->
                            TextureView(c).apply {
                                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                    override fun onSurfaceTextureAvailable(
                                        st: SurfaceTexture,
                                        w: Int,
                                        h: Int,
                                    ) {
                                        surfaceTex = st
                                    }

                                    override fun onSurfaceTextureSizeChanged(
                                        st: SurfaceTexture,
                                        w: Int,
                                        h: Int,
                                    ) {
                                        // ⚠️ `TextureView.onSizeChanged` 刚把 buffer 尺寸设成了
                                        //    **view 尺寸**（cover 后能到三四千像素）。那会让生产者
                                        //    按这个尺寸分配 buffer ⇒ 超限 / 黑屏。改回视频尺寸，
                                        //    让 GPU 去放大。
                                        val vw = videoSize[0]
                                        val vh = videoSize[1]
                                        if (vw > 0 && vh > 0) {
                                            runCatching { st.setDefaultBufferSize(vw, vh) }
                                        }
                                    }

                                    override fun onSurfaceTextureDestroyed(
                                        st: SurfaceTexture,
                                    ): Boolean {
                                        runCatching { player.setSurface(null) }
                                        surfaceTex = null
                                        return true
                                    }

                                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                                        // 首帧兜底：内容第一帧不一定能穿透到父层
                                        if (!firstFrame[0]) {
                                            firstFrame[0] = true
                                            (parent as? View)?.invalidate()
                                        }
                                    }
                                }
                            }
                        },
                        // 尺寸 = baseW×baseH（视频比例，可能比框大），居中放进框；
                        // 父容器尺寸**不变**，溢出部分由卡片自己的圆角 clip 裁掉。
                        modifier = Modifier
                            .layout { measurable, constraints ->
                                val w = baseW.roundToInt().coerceAtLeast(1)
                                val h = baseH.roundToInt().coerceAtLeast(1)
                                val placeable = measurable.measure(Constraints.fixed(w, h))
                                layout(constraints.maxWidth, constraints.maxHeight) {
                                    placeable.place(
                                        (constraints.maxWidth - w) / 2,
                                        (constraints.maxHeight - h) / 2,
                                    )
                                }
                            }
                            // ⚠️ 画幅变化走 **`graphicsLayer`**，不走 `TextureView.setTransform`：
                            //    matrix 要等 `TextureView.draw()` 里的 `applyTransformMatrix()` 才生效，
                            //    而 Compose 的 AndroidViewHolder 只做 damage 重绘、不重录 RenderNode
                            //    ⇒ 拖动时画面不动、一点播放才跳（2026-11-29 实测）。
                            //    `graphicsLayer` 的参数是直接改 RenderNode 的属性，RenderThread 立即生效。
                            //    pivot 默认元素中心 ⇒ 平移量是 `(0.5 − c) × base × zoom`（和 matrix 的公式不同）。
                            .graphicsLayer {
                                val z = crop.zoom
                                scaleX = z
                                scaleY = z
                                translationX = (0.5f - crop.cx) * baseW * z
                                translationY = (0.5f - crop.cy) * baseH * z
                            },
                    )
                }
            }

            // ── 手势层：单指平移 / 双指缩放；**按下暂停、松手不续播** ──
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(baseW, baseH, boxSize, half) {
                        if (baseW <= 0f || baseH <= 0f) return@pointerInput
                        val boxW = boxSize.width.toFloat()
                        val boxH = boxSize.height.toFloat()
                        if (boxW <= 0f || boxH <= 0f) return@pointerInput
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            // 画面静止时微调才看得准；松手不自动续播
                            runCatching { player.pause() }
                            playing = false
                            do {
                                val event = awaitPointerEvent()
                                val zoom = event.calculateZoom()
                                val pan = event.calculatePan()
                                val centroid = event.calculateCentroid(useCurrent = false)
                                val centroidOk = !centroid.x.isNaN() && !centroid.y.isNaN()
                                if ((zoom != 1f || pan != Offset.Zero) && centroidOk) {
                                    var c = crop
                                    if (pan != Offset.Zero) {
                                        val dw = baseW * c.zoom
                                        val dh = baseH * c.zoom
                                        c = c.copy(
                                            cx = c.cx - pan.x / dw,
                                            cy = c.cy - pan.y / dh,
                                        )
                                    }
                                    if (zoom != 1f) {
                                        val dw = baseW * c.zoom
                                        val dh = baseH * c.zoom
                                        val dx = centroid.x - boxW / 2f
                                        val dy = centroid.y - boxH / 2f
                                        val uvX = c.cx + dx / dw
                                        val uvY = c.cy + dy / dh
                                        val nz = (c.zoom * zoom)
                                            .coerceIn(SpatialCrop.ZOOM_MIN, SpatialCrop.ZOOM_MAX)
                                        val nw = baseW * nz
                                        val nh = baseH * nz
                                        c = c.copy(
                                            cx = uvX - dx / nw,
                                            cy = uvY - dy / nh,
                                            zoom = nz,
                                        )
                                    }
                                    // 视频没有姿态位移余量 ⇒ shift 传 0，严格不露边
                                    crop = SpatialCrop.clampWith(
                                        c, half.first, half.second, 0f, 0f,
                                    )
                                    event.changes.forEach {
                                        if (it.positionChanged()) it.consume()
                                    }
                                }
                            } while (event.changes.any { it.pressed })
                        }
                    },
            )

            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Bottom,
            ) {
                GlassIconButtonWithFeedback(
                    onClick = { togglePlay() },
                    backdrop = cardBackdrop,
                    fill = Color.Black.copy(alpha = 0.35f),
                    // 固定深色玻璃：背景永远是视频画面，暗底 + 亮边 + 白图标最稳
                    forceDark = true,
                ) {
                    Icon(
                        imageVector = if (playing) PauseIcon else PlayIcon,
                        contentDescription = if (playing) "暂停" else "播放",
                        tint = Color.White,
                        // **光学居中 + 缩 10%**（用户 2026-11-29）：
                        // · 播放三角的视觉重心偏左 ⇒ 往右挪一点才像居中；固定 1dp
                        //   （按图标宽度 1/6 会随尺寸漂）。暂停是两根对称竖线，不位移。
                        // · 24dp 图标塞在 44dp 玻璃钮里偏满，统一缩到 90%。
                        modifier = Modifier.graphicsLayer {
                            scaleX = 0.9f
                            scaleY = 0.9f
                            if (!playing) translationX = 1.dp.toPx()
                        },
                    )
                }
                Spacer(Modifier.height(16.dp))
                CoverBadge(
                    text = "${fmt((posMs - trimIn).coerceAtLeast(0))} | " +
                        fmt((trimOut - trimIn).coerceAtLeast(0)),
                    backdrop = cardBackdrop,
                    // 固定深色 + 等宽数字（逐帧刷新时胶囊宽度不跳）；材质默认已是 glass
                    forceDark = true,
                    tabularDigits = true,
                )
            }
        }
    }
}

/**
 * 播放中驱动「画面层重录」的间隔（ms）。
 *
 * miuix 的 `layerBackdrop` 是把该层录进离屏 RenderNode 再采样，TextureView 的帧更新
 * **不会**让父层自动重录 ⇒ 不主动踢的话，玻璃磨的永远是第一帧（甚至一直是黑）。
 * 120ms ≈ 8Hz：够玻璃跟上视频，又不至于每帧重录整层。
 */
private const val BACKDROP_REFRESH_MS = 120L

/** `m:ss`（小米的 `0:02 | 0:06` 那个格式）。 */
private fun fmt(ms: Long): String {
    val s = (ms / 1000L).coerceAtLeast(0L)
    return "%d:%02d".format(s / 60, s % 60)
}
