package com.frederic22.hyperextreme.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.frederic22.hyperextreme.R
import com.frederic22.hyperextreme.applyAppSystemBars
import com.frederic22.hyperextreme.data.AliveCrop
import com.frederic22.hyperextreme.data.AliveDesktopBlur
import com.frederic22.hyperextreme.data.AliveStore
import com.frederic22.hyperextreme.data.HomeBg
import com.frederic22.hyperextreme.data.MaskPrefs
import com.frederic22.hyperextreme.requestHighRefreshRate
import com.frederic22.hyperextreme.resolveAppDark
import com.frederic22.hyperextreme.spatial.SpatialCrop
import com.frederic22.hyperextreme.spatial.SpatialDepth
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.LocalDismissState
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 主页自定义背景与 Alive 共用的平面「显示区域」—— 独立 Activity（2026-11-27）。
 *
 * ## 与 `SpatialCropActivity` 的关系
 *
 * 共用同一个骨架 [PreviewCardScaffold]（背景 / 顶栏 / 卡片尺寸与圆角 / 标题 / 底部按钮），
 * 但**预览公式完全不同**：
 *
 * | | 空间壁纸 | 主页背景 |
 * |---|---|---|
 * | 几何 | 球面映射 + `SPHERE_SAFE` 放大 | 平面 `ContentScale.Crop` |
 * | 边界 | `SpatialCrop.clampWith`（要几何信息） | `SpatialCrop.clampFlat`（`0.5/zoom`） |
 * | 渲染 | AGSL 仿射 | `graphicsLayer` 的 scale + translation |
 *
 * 所以不复用那个 Activity 的 shader 链 —— 两条口径混在一起，出问题很难定位。
 *
 * ## 参数
 *
 * 存 `SpatialCrop` 同一套 JSON，key = [HomeBg.CROP_KEY]（`"home_bg"`）。
 * 选新图 / 恢复默认时 [HomeBg] 会把这份参数一起清掉。
 */
internal class HomeBgCropActivity : ComponentActivity() {

    companion object {
        private const val EXTRA_ALIVE_SOURCE = "alive_source"
        private const val EXTRA_ALIVE_SLOT = "alive_slot"
        private const val EXTRA_ALIVE_CROP = "alive_crop"
        private const val EXTRA_DESKTOP_BLUR = "desktop_blur"

        fun intent(ctx: Context): Intent = Intent(ctx, HomeBgCropActivity::class.java)

        fun aliveIntent(
            ctx: Context,
            file: File,
            slot: AliveStore.Slot,
            crop: SpatialCrop.Crop,
            desktopBlur: Boolean = false,
        ): Intent =
            intent(ctx)
                .putExtra(EXTRA_ALIVE_SOURCE, file.absolutePath)
                .putExtra(EXTRA_ALIVE_SLOT, slot.name)
                .putExtra(EXTRA_ALIVE_CROP, AliveCrop.encode(crop))
                .putExtra(EXTRA_DESKTOP_BLUR, desktopBlur)

        data class AliveSelection(
            val file: File,
            val slot: AliveStore.Slot,
            val crop: SpatialCrop.Crop,
            val desktopBlur: Boolean,
        )

        fun aliveSelection(data: Intent?): AliveSelection? {
            val source = data?.getStringExtra(EXTRA_ALIVE_SOURCE) ?: return null
            val slot = when (data.getStringExtra(EXTRA_ALIVE_SLOT)) {
                AliveStore.Slot.LOCK.name -> AliveStore.Slot.LOCK
                AliveStore.Slot.DESKTOP.name -> AliveStore.Slot.DESKTOP
                else -> return null
            }
            val crop = data.getFloatArrayExtra(EXTRA_ALIVE_CROP) ?: return null
            return AliveSelection(
                File(source), slot, AliveCrop.decode(crop),
                slot == AliveStore.Slot.DESKTOP && data.getBooleanExtra(EXTRA_DESKTOP_BLUR, false),
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyAppSystemBars(resolveAppDark(this, MaskPrefs(this).themeMode))
        super.onCreate(savedInstanceState)
        requestHighRefreshRate()
        val alive = aliveSelection(intent)
        setContent {
            val prefs = remember { MaskPrefs(this) }
            val themeMode = remember { ThemeMode.of(prefs.themeMode) }
            val controller = rememberThemeController(themeMode, remember { prefs.monetColor })
            MiuixTheme(controller = controller, textStyles = HyperTextStyles) {
                HomeBgCropScreen(
                    alive = alive,
                    onClose = {
                        if (alive == null) setResult(RESULT_OK)
                        finish()
                    },
                    onAliveConfirm = { crop, blur ->
                        if (alive != null) {
                            setResult(RESULT_OK, aliveIntent(this, alive.file, alive.slot, crop, blur))
                            finish()
                        }
                    },
                )
            }
        }
    }

    override fun onDestroy() {
        // 骨架在 onDispose 里已经 show 回来了，这里双保险。
        runCatching {
            WindowCompat.getInsetsController(window, window.decorView)
                .show(WindowInsetsCompat.Type.systemBars())
        }
        super.onDestroy()
    }
}

/** 「恢复默认」按钮宽度 —— 与 `SpatialCropActivity` 同一个值，两页视觉一致。 */
private val RESET_BUTTON_WIDTH = 150.dp

@Composable
private fun HomeBgCropScreen(
    alive: HomeBgCropActivity.Companion.AliveSelection?,
    onClose: () -> Unit,
    onAliveConfirm: (SpatialCrop.Crop, Boolean) -> Unit,
) {
    val ctx = LocalContext.current
    val haptic = rememberClickHaptic()
    val scope = rememberCoroutineScope()

    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var crop by remember { mutableStateOf(alive?.crop ?: SpatialCrop.DEFAULT) }
    // 进入时的那一份 —— 只用来判断「动过没有」（小米 `BaseTemplateView.onCancel` 的 `isEdited()`）。
    var cropAtEntry by remember { mutableStateOf(alive?.crop ?: SpatialCrop.DEFAULT) }
    var showDiscard by remember { mutableStateOf(false) }
    val desktop = alive?.slot == AliveStore.Slot.DESKTOP
    val blurAtEntry = alive?.desktopBlur == true
    var blurEnabled by remember { mutableStateOf(blurAtEntry) }
    val edited = crop != cropAtEntry || blurEnabled != blurAtEntry
    val aliveScreen = remember(ctx, alive) { alive?.let { AliveCrop.screenSize(ctx) } }

    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) {
            if (alive != null) {
                return@withContext AliveStore.decode(alive.file, 2000) to alive.crop
            }
            val f = HomeBg.customFile(ctx)
            val bmp = if (f.isFile) SpatialDepth.decodePreview(f, 2000) else null
            bmp to SpatialCrop.read(ctx, HomeBg.CROP_KEY)
        }
        bitmap = loaded.first
        crop = loaded.second
        cropAtEntry = loaded.second
        if (alive == null) android.util.Log.i(
            "HyperExtreme",
            "HOMEBG CROP 加载 bitmap=${loaded.first?.width}x${loaded.first?.height} crop=$loaded.second",
        )
    }

    var blurredFrame by remember(bitmap) { mutableStateOf<Pair<SpatialCrop.Crop, Bitmap>?>(null) }
    val blurRadius = remember(ctx, desktop) { if (desktop) AliveDesktopBlur.maxRadiusPx(ctx) else 0 }
    LaunchedEffect(bitmap, aliveScreen, blurEnabled) {
        val src = bitmap ?: return@LaunchedEffect
        val screen = aliveScreen ?: return@LaunchedEffect
        if (!desktop) return@LaunchedEffect

        suspend fun bake(region: SpatialCrop.Crop) {
            if (blurredFrame?.first == region) return
            val preview = withContext(Dispatchers.Default) {
                AliveDesktopBlur.render(src, region, screen, minOf(256, screen.width), blurRadius)
            }
            blurredFrame = region to preview
        }

        if (blurEnabled) {
            // 处理到的帧可以跟上手势，积压时只保留最新的取景请求。
            snapshotFlow { crop }.conflate().collect { bake(it) }
        } else if (blurredFrame == null) {
            bake(crop)
        }
    }
    var showBlur by remember { mutableStateOf(blurAtEntry) }
    val blurReady = blurredFrame?.first == crop
    LaunchedEffect(blurEnabled, blurReady) {
        if (!blurEnabled) showBlur = false
        else if (blurReady) showBlur = true
    }
    val blurAlpha by animateFloatAsState(
        targetValue = if (showBlur) 1f else 0f,
        animationSpec = tween(durationMillis = AliveDesktopBlur.FADE_MS),
        label = "aliveDesktopBlur",
    )
    val cardBackdrop = if (desktop && isRuntimeShaderSupported()) {
        rememberLayerBackdrop { drawContent() }
    } else {
        null
    }

    // 玻璃弹窗的采样层：整页（**含顶栏**）。圆钮现在走 `fill` 不用 backdrop ⇒
    // 把它录进去也不会「自己采样自己」（2026-11-27 那次 `prepareTreeImpl` 递归的前提
    // 是圆钮**使用**了这个 backdrop，现在不用了）。
    val pageBackdrop: LayerBackdrop? = if (isRuntimeShaderSupported()) {
        rememberLayerBackdrop { drawContent() }
    } else {
        null
    }

    // 返回：动过就弹「放弃更改？」，否则直接退出（小米 `BaseTemplateView.onCancel` 的同一条逻辑）。
    val handleBack: () -> Unit = {
        if (edited) showDiscard = true else onClose()
    }
    // 系统返回键也走这条（左上角返回钮在骨架里，走 `onBack`）。
    BackHandler { handleBack() }

    CompositionLocalProvider(LocalPageBackdrop provides pageBackdrop) {
    // ⚠️ **必须有 `Scaffold`**（2026-11-27 修「弹窗不显示」）：
    // miuix 的 `OverlayDialog` / `GlassDialog` 只是把 `DialogState` 注册进
    // `LocalDialogStates`，真正**渲染**它的是 `Scaffold` 里那个 `MiuixPopupHost`。
    // 裸 Activity 不套 Scaffold ⇒ 状态落进 `staticCompositionLocalOf` 的默认空列表、
    // 没有宿主遍历它 ⇒ 弹窗静默不出现（不报错、不崩）。
    // 透明容器 + `WindowInsets(0)`：不引入底色、也不改我们的布局（状态栏是自己隐的）。
    Scaffold(
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0),
    ) { insetsPadding ->
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(insetsPadding)
            .then(if (pageBackdrop != null) Modifier.layerBackdrop(pageBackdrop) else Modifier),
    ) {
    PreviewCardScaffold(
        title = "显示区域",
        onBack = handleBack,
        screen = aliveScreen,
        onConfirm = {
            if (alive != null) {
                if (bitmap != null) onAliveConfirm(crop, blurEnabled)
            } else scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    SpatialCrop.write(ctx, HomeBg.CROP_KEY, crop)
                }
                android.widget.Toast.makeText(
                    ctx,
                    if (ok) "显示区域已保存" else "保存失败",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
                onClose()
            }
        },
        actions = {
            Button(
                onClick = {
                    haptic()
                    crop = SpatialCrop.DEFAULT
                    blurEnabled = false
                },
                modifier = Modifier.width(RESET_BUTTON_WIDTH),
                colors = ButtonDefaults.buttonColorsPrimary(),
            ) {
                Text(text = "恢复默认", style = MiuixTheme.textStyles.button)
            }
        },
    ) {
        // 卡片内容：平面预览 + 手势。
        // 渲染公式与主页 `MaskTabs` 里那个 `Image` **逐字一致**：
        //   scale = zoom，translation = -(c - 0.5) × 卡片尺寸 × zoom
        // 所以「预览里看到的 = 主页上显示的」。
        val bmp = bitmap
        Box(modifier = Modifier.fillMaxSize()) {
            if (bmp != null) {
                val img = remember(bmp) { bmp.asImageBitmap() }
                // ⚠️ **必须用 Canvas + drawImage，不能用 `Image(ContentScale.None)`**
                //（2026-11-27 用户实测）：`Image` 的可绘制区域就是 modifier 尺寸，
                // 先按原尺寸画、居中、**把超出卡片的部分裁掉**，再交给 graphicsLayer 缩放 ⇒
                // 大图会变成「屏幕比例的一小块再缩小」，四周露卡片底色（图一）。
                // `drawImage` 的 dst 矩形不受布局尺寸限制，画的是完整原图。
                val blurred = blurredFrame?.second
                val blurredImage = remember(blurred) { blurred?.asImageBitmap() }
                Canvas(
                    modifier = Modifier.fillMaxSize()
                        .then(if (cardBackdrop != null) Modifier.layerBackdrop(cardBackdrop) else Modifier),
                ) {
                    val pw = img.width.toFloat()
                    val ph = img.height.toFloat()
                    // zoom 下限 = 1 ⇒ s ≥ base ⇒ **图永远铺满预览框**（用户 2026-11-27 的硬约束）
                    val dst = AliveCrop.placement(crop, pw, ph, size.width, size.height)
                    if (blurAlpha < 1f) drawImage(
                        image = img,
                        // uv 点 c 落在画布中心
                        dstOffset = IntOffset(
                            dst.left.roundToInt(),
                            dst.top.roundToInt(),
                        ),
                        dstSize = IntSize(dst.width().roundToInt(), dst.height().roundToInt()),
                        filterQuality = FilterQuality.High,
                    )
                    if (blurredImage != null && blurAlpha > 0f) {
                        drawImage(
                            image = blurredImage,
                            dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                            alpha = blurAlpha,
                            filterQuality = FilterQuality.High,
                        )
                    }
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(bmp) {
                        if (bmp == null) return@pointerInput
                        val pw = bmp.width.toFloat()
                        val ph = bmp.height.toFloat()
                        detectTransformGestures { centroid, pan, zoomChange, _ ->
                            val w = size.width.toFloat()
                            val h = size.height.toFloat()
                            if (w <= 0f || h <= 0f) return@detectTransformGestures
                            val base = max(w / pw, h / ph)
                            var c = crop
                            // 拖动：图上 1px 位移 = 1/(图宽 × s) 的 uv。
                            val s0 = base * c.zoom
                            c = c.copy(
                                cx = c.cx - pan.x / (pw * s0),
                                cy = c.cy - pan.y / (ph * s0),
                            )
                            if (zoomChange != 1f) {
                                // 以手势中心为锚点：手指下的 uv 点保持不动。
                                // 屏幕点 → uv：u = (px - 0.5) × w / (pw × s) + cx
                                val uvX = (centroid.x / w - 0.5f) * w / (pw * s0) + c.cx
                                val uvY = (centroid.y / h - 0.5f) * h / (ph * s0) + c.cy
                                val nz = (c.zoom * zoomChange)
                                    .coerceIn(SpatialCrop.ZOOM_MIN, SpatialCrop.ZOOM_MAX)
                                val s1 = base * nz
                                c = c.copy(
                                    cx = uvX - (centroid.x / w - 0.5f) * w / (pw * s1),
                                    cy = uvY - (centroid.y / h - 0.5f) * h / (ph * s1),
                                    zoom = nz,
                                )
                            }
                            crop = AliveCrop.clamp(c, pw, ph, w, h)
                        }
                    },
            )
            if (desktop && bmp != null) {
                Box(
                    modifier = Modifier.align(Alignment.BottomCenter)
                        .padding(bottom = 24.dp)
                        .semantics { selected = blurEnabled },
                ) {
                    GlassIconButtonWithFeedback(
                        onClick = { blurEnabled = !blurEnabled },
                        backdrop = cardBackdrop,
                        fill = Color.Black.copy(alpha = 0.35f),
                        forceDark = true,
                    ) {
                        Image(
                            painter = painterResource(R.drawable.ic_alive_desktop_blur),
                            contentDescription = "模糊",
                            colorFilter = ColorFilter.tint(Color.White.copy(alpha = if (blurEnabled) 1f else 0.65f)),
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
        }
    }
    }

    // ── 「放弃更改？」── 常驻组合树、用 `show` 控制（条件包裹会让 miuix 来不及播退出动画）。
    // 结构与配色照「清除所有光栅壁纸组合」那个确认框；`danger = true` 是官方 `Destructive`
    //（淡底 + 红字），不是旧版的红底白字。
    AppGlassDialog(
        title = "放弃更改？",
        summary = null,
        show = showDiscard,
        onDismissRequest = { showDiscard = false },
    ) {
        val dismissState = LocalDismissState.current
        Column(modifier = Modifier.fillMaxWidth()) {
            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButtonLike(
                    text = "取消",
                    onClick = {
                        showDiscard = false
                        dismissState?.invoke()
                    },
                )
                Spacer(Modifier.width(20.dp))
                TextButtonLike(
                    text = "放弃",
                    danger = true,
                    onClick = {
                        showDiscard = false
                        // 不写盘 —— 直接退出，磁盘上还是进来时那份 crop。
                        onClose()
                    },
                )
            }
        }
    }
    }
    }
}
