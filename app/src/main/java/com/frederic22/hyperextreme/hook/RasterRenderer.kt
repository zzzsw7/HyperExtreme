package com.frederic22.hyperextreme.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.BitmapFactory
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import com.frederic22.hyperextreme.data.MaskPrefs
import com.frederic22.hyperextreme.data.RasterFlag
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 光栅壁纸的**渲染器**（2026-11-04）。
 *
 * ## 它画什么
 *
 * **归位点**那张是起点：默认（左右镜像展示 = 开）是第 0 张；关掉时是中点（`n / 2`）。
 * 用户左右转手机时，按角度在两两之间做**擦除**过渡（公式见 [RasterGlCore]）。
 * 没有景深、没有位移场，只有两张贴图 + 一条带。
 *
 * ## 与空间壁纸的关系
 *
 * 完全独立的一条链：自己一个 GL 线程、自己一套挂载。**共用的只有思路** ——
 * `WindowManagerGlobal#getWallpaperByShowWhenLocked` 拿 leash、`reparent` 挂上去、
 * 锁屏/桌面/全局三档、AOD 压暗（shader 乘 `uDim`，`Transaction#setColor` 会发白）。
 *
 * ## 姿态：陀螺积分 + 静止门限
 *
 * 不归位 ⇒ 不能用"绝对基准"那套（`GAME_ROTATION_VECTOR` 在这台机器上根本不响应）。
 * 改用陀螺积分，靠 `|rate| < 0.01 rad/s 就不积分` 把漂移死死按住 —— 静止时不累加，
 * 就不会自己往前爬。这条与参考项目 `SUlTlUS/tianyinwallpaper` 一致，
 * 也是本项目空间壁纸链一直在跑的那条路。
 *
 * ## 基点
 *
 * **不做静止归位**（用户 2026-11-04）：转多少停多少，只把"停在半擦"补完。
 * 真正重设基点的时机只有三个，见 [onScreenOff] / [onEnterAod] / [onExitAod]。
 */
internal object RasterRenderer {

    private const val AUTHORITY = "com.frederic22.hyperextreme.provider"

    /**
     * AGSL 主体层的 `ImageReader` 槽数（2026-11-29）。
     *
     * 4 个：1 个给 GL 当渲染目标、1 个刚 swap 待取、1 个正在被 View 采样、1 个余量。
     * 每个槽是全分辨率 RGBA_8888（1200×2670 ≈ 12.8MB）⇒ 4 个约 51MB 显存/图形内存。
     * 少了会在 `dequeueBuffer` 阻塞（GL 线程卡死），多了纯浪费。
     */
    private const val READER_MAX_IMAGES = 4

    // ───────────────────────────── 线程 / 生命周期 ─────────────────────────────

    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    /** 当前渲染的组 id；null = 没在跑。主线程读、GL 线程写。 */
    @Volatile
    private var runningKey: String? = null

    @Volatile
    private var runningScope = -1

    /**
     * 本次运行是否启用「光栅壁纸锁屏景深」（`RasterFlag.PROP_LOCKDEPTH`）。
     *
     * **只在 [startInternal] 开头读一次**（语义同空间壁纸的 `runningLockDepth`）：
     * 生效中改开关不动当前渲染，下一次「应用」才随属性一起下发。
     */
    @Volatile
    private var runningLockDepth = false

    /** 景深层是否**真的**开着（读启动快照，不是属性本身 —— 与 `SpatialRenderer.lockDepthOn` 同义）。 */
    internal fun lockDepthOn(): Boolean = runningKey != null && runningLockDepth

    /**
     * 本次运行的**满量程角**（弧度）—— 2026-11-04 起由 `MaskPrefs.rasterMaxAngle`（15~45°）决定。
     *
     * 启动时按 `RasterFlag.PROP_PAN_DEG` 换算一次（与「生效范围」同语义：生效中改不生效）。
     * 默认 25° = 加这个选项之前的行为。
     */
    private var panMaxRad = RasterGlCore.PAN_MAX_RAD

    /**
     * 本次运行是否「停顿时就近归位」（`RasterFlag.PROP_SETTLE`）—— 2026-11-04。
     *
     * 开（默认）= 静止后补完当前一擦；关 = **停在两张之间不动**。
     * 2026-11-07 起运行中可由 [applyRealtime] 热更新（启动时仍读一次做基线）。
     */
    private var settleOnIdle = true

    /**
     * 本次运行的「左右镜像展示」（`RasterFlag.PROP_MIRROR`，2026-11-13）。
     *
     * 开（默认）= 归位点第 1 张，左右两侧沿同一序列（= 加这个选项之前的行为）；
     * 关 = 归位点取中点（`n / 2`），两侧各走半边。
     *
     * **只读一次**：组级属性，而「正在应用的组合无法编辑」⇒ 运行期不可能变，
     * 不需要实时通道；下一次「应用」重启渲染器时自然读到新值。
     */
    private var mirror = true

    /**
     * 本次运行的归位点下标（0 基）—— 由 [mirror] 与张数算出（`RasterGlCore.baseOf`）。
     *
     * 开镜像 / 不足 3 张 ⇒ 0；关且 ≥3 张 ⇒ `n / 2`。`pan = 0` 就落在它上面
     * （`posOf(0…) = base`），所以所有「归零」的地方都不用改。
     */
    private var baseIndex = 0

    /**
     * 本次运行的「过渡效果」（`RasterFlag.PROP_TRANSITION`）：0 默认 / 1 条纹 / 2 磨砂 / 3 扭曲 ——
     * 2026-11-06 按 vivo 的 `styleId` 扩到四档；2026-11-26 加第 5 档「细线玻璃」。
     *
     * 2026-11-07 起运行中可由 [applyRealtime] 热更新（启动时仍读一次做基线）。
     */
    private var style = 0

    /** 条纹周期（屏幕像素）= `screenW × 19/1200`；启动时按实际屏宽算好。 */
    private var stripePeriodPx = 0f

    /** 磨砂颗粒（屏幕像素）= `screenW × 2/1200`。 */
    private var frostCellPx = 0f

    /** 五档的中文名（日志用）。 */
    private fun styleLabel(): String = when (style) {
        RasterGlCore.STYLE_STRIPE -> "条纹玻璃"
        RasterGlCore.STYLE_FROST -> "磨砂玻璃"
        RasterGlCore.STYLE_TWIST -> "条纹玻璃（扭曲变形）"
        RasterGlCore.STYLE_FINE -> "细线玻璃"
        else -> "默认"
    }

    /** 给 [RasterOverlay] 的 AGSL 用：与 GL **同一个**压暗值（AOD 时两边必须同步）。 */
    internal fun aodDimValue(): Float = dim

    /** 恢复驱动的重试间隔与次数（上游 1102019：300ms × 10，覆盖亮屏后 `screenOn()` 的翻转延迟）。 */
    private const val DRIVE_RETRY_MS = 300L
    private const val DRIVE_RETRIES = 10

    private var appCtx: Context? = null

    fun isRunning(): Boolean = runningKey != null

    internal fun currentKey(): String? = runningKey

    /** 由轮询线程调用；已经在跑同一个组同一档就直接返回。 */
    fun start(ctx: Context, key: String, scope: Int) {
        val h = ensureHandler()
        val app = ctx.applicationContext
        h.post {
            if (runningKey == key && runningScope == scope) return@post
            if (runningKey != null) stopInternal("重建")
            runCatching { startInternal(app, key, scope) }
                .onFailure {
                    HookRuntime.log("RASTER 启动失败：${it.javaClass.simpleName}: ${it.message}")
                    runCatching { stopInternal("启动失败") }
                }
        }
    }

    fun stop() {
        handler?.post { stopInternal("关闭") }
    }

    private fun ensureHandler(): Handler {
        handler?.let { return it }
        val t = HandlerThread("he-raster-gl").also { it.start() }
        thread = t
        return Handler(t.looper).also { handler = it }
    }

    // ───────────────────────────── GL / 挂载 ─────────────────────────────

    private class Mount(
        val locked: Boolean,
        val sc: android.view.SurfaceControl,
        val surface: Surface,
        var eglSurface: EGLSurface? = null,
    )

    private val mounts = ArrayList<Mount>(2)
    private var display: EGLDisplay? = null
    private var context: EGLContext? = null
    private var eglConfig: EGLConfig? = null
    private var screenW = 0
    private var screenH = 0

    private var program = 0
    private var quad: FloatBuffer? = null
    private var aPos = 0
    private var aUv = 0
    private var uFromTex = 0
    private var uToTex = 0
    private var uT = 0
    private var uDir = 0
    private var uBand = 0
    private var uDim = 0
    private var uFromUv = 0
    private var uToUv = 0
    private var uStyle = 0
    private var uTransWidth = 0
    private var uAlphaTransWidth = 0
    private var uMaskTransWidth = 0
    private var uBumpScale = 0
    private var uRefractionScale = 0
    private var uDispersionFactor = 0
    private var uShadowStrength = 0
    private var uStripePeriodPx = 0
    private var uFrostCellPx = 0
    private var uScreenW = 0
    private var uScreenH = 0
    private var uLightDir = 0

    // ───────────────────────── 视频模式（2026-11-28）─────────────────────────
    //
    // 视频组走一条**独立绘制路径**：图片是「from/to 两张 + 擦除过渡」，视频是
    // 「同一帧采样两次 + alpha 遮罩」。两者除了 EGL / 挂载 / alpha 淡出 / AOD / 共存让路
    // 这些外围绕不开之外，中间那层没有任何可复用的东西。
    //
    // 开关只有一条：`meta.video` 非空。为真时 `images` 恒为空列表（视频组没有图片条目），
    // 所以所有依赖 `images.size` 的地方都要能容忍 0 —— `posOf` / `baseOf` 已经自带守卫。

    /** 本组是不是视频组。 */
    private var videoMode = false

    /** 视频帧数（= 帧表长度）。 */
    private var videoFrames = 0

    /** 主视频路（RGB）。 */
    private var videoSrc: VideoSource? = null

    /** alpha 路（灰度 h264）。没有景深 / 文件缺失时为 null。 */
    private var alphaSrc: VideoSource? = null

    private var videoProgram = 0
    private var vAPos = 0
    private var vAUv = 0
    private var uVFrame = 0
    private var uVFrameMat = 0
    private var uVCrop = 0
    private var uVDim = 0

    /** cover 裁剪：`[scaleX, scaleY, offX, offY]`（采样时算，CPU 不裁）。 */
    private var videoCrop = floatArrayOf(1f, 1f, 0f, 0f)

    /** 启动时从 meta 读到的视频信息；[startVideo] 用完即可丢。 */
    private var pendingVideo: VideoInfo? = null

    // ── 视频主体层（TextureView，2026-11-28）──
    //
    // `VideoSubjectOverlay` 在主线程持有一个 TextureView 并插进 `keyguard_foreground_layer`；
    // 它的 `SurfaceTexture` 在这里被包成**同一个 EGLContext** 下的一个 EGLSurface ⇒
    // 主体层采样的是背景那一帧的**同一份 OES 纹理**，不重新解码、不经过 CPU。
    private var subjectProgram = 0
    private var sAPos = 0
    private var sAUv = 0
    private var uSFrame = 0
    private var uSAlpha = 0
    private var uSFrameMat = 0
    private var uSAlphaMat = 0
    private var uSCrop = 0
    private var uSDim = 0

    // ── AGSL 主体层（2026-11-29）：每帧「帧 × alpha」先画进 ImageReader，再 wrap 成 Bitmap ──
    /** `RGBA_8888` 的离屏 reader，同时充当 GL 的渲染目标（window surface）。 */
    private var subjReader: android.media.ImageReader? = null
    private var subjReaderEgl: EGLSurface? = null
    private var subjReaderW = 0
    private var subjReaderH = 0

    /**
     * 上一帧的 `Image`，**延迟一帧才 close**。
     *
     * `wrapHardwareBuffer` 出来的 Bitmap 是否替我们持有 buffer 引用，各版本行为不完全一致；
     * 这里再兜一层：buffer 至少活到下一帧，RenderThread 一定采样完了。
     */
    private var subjPendingImage: android.media.Image? = null
    private var subjReaderFrames = 0
    private var subjReaderDrops = 0

    /** 诊断计数：每 120 次视频绘制打一条 [VideoFrameSource.stats]。 */
    private var videoDrawCount = 0

    private class VideoInfo(
        val video: String,
        val hasAlpha: Boolean,
        /** 视频时长（ms）—— 满量程角按它算（[RasterGlCore.videoEndAngleRad]）。 */
        val durationMs: Long,
    )

    /** 组内图片文件名（顺序 = 浮页格子顺序，第 0 张就是基点图）。 */
    private var images: List<String> = emptyList()

    /** 3 槽纹理环存：够用「上一张 / 当前 / 下一张」，反向擦除不用重传。 */
    private val slotTex = IntArray(3)
    private val slotIdx = IntArray(3) { -1 }

    /**
     * **后台预取**：把"下一张/上一张"的解码 + 裁剪提前做完。
     *
     * 实测（2026-11-04）一张 2000×3555 现解现裁要 **528ms**，而纹理是按需加载的 ——
     * 转到第二张时会卡半秒。这里在 GL 线程之外把它们先备好，`textureFor` 只做 upload。
     * 2026-11-13 起预取 ±2、最多留 [PRELOAD_KEEP] 张（各 12.8MB）—— 单组上限 16 张，
     * 只备 ±1 的时候甩快一点仍会现解。
     */
    private val preloaded = java.util.concurrent.ConcurrentHashMap<Int, Bitmap>()
    private val preloading = java.util.Collections.synchronizedSet(HashSet<Int>())

    /** 每个槽的 cover 参数：`[scaleX, scaleY, offX, offY]`。 */
    private val slotUv = Array(3) { floatArrayOf(1f, 1f, 0f, 0f) }

    // ───────────────────────────── 姿态 / 状态 ─────────────────────────────

    private var sensorManager: SensorManager? = null
    private var sensorListener: SensorEventListener? = null

    /**
     * 前台闸门是否已经把驱动摘掉（2026-12-01）。
     *
     * 为 true 时 `sensorListener == null` 且不排帧；**层一律保留**。
     * 光栅靠「静止不积分」防漂，冻结期间不积分 ⇒ 恢复后还停在原来那一擦上，
     * 与它自己的「停顿时就近归位」规则天然一致。
     */
    private var fgPaused = false

    /** 闸门订阅是否已装（幂等）。 */
    private var gateHooked = false

    /** 上一帧陀螺时间戳（ns）；0 = 还没收到过（或刚重置过）。 */
    private var lastGyroAt = 0L

    /** 低通后的角速度（rad/s，绕屏幕竖直轴；**正 = 向左转**）。 */
    private var gyroRate = 0f

    /** 诊断计数：每 60 次积分打一条日志。 */
    private var gyroFrames = 0

    /** 屏幕旋转缓存（陀螺读数是设备轴的，横屏要换轴）。 */
    private var displayRot = Surface.ROTATION_0
    private var rotAt = 0L

    /** 累计平移角（弧度，正 = 向左转）。**唯一的位置真相**。 */
    private var pan = 0f

    /** 最近一次运动方向（没有运动时保持上一次）。 */
    private var lastMoveDir = 1f

    private var lastMotionAt = 0L

    // 停在半擦时的收尾动画
    private var snapping = false
    private var snapFrom = 0f
    private var snapTo = 0f
    private var snapStartAt = 0L
    private var snapRun: Runnable? = null

    // AOD / 解锁后「擦回归位点」
    private var homeArmed = false
    private var homeRunning = false
    private var homeProg = 0f
    private var homeDir = 1f
    private var homeFrom = 0
    private var homeStartAt = 0L
    private var homeRun: Runnable? = null
    private var homeArmRun: Runnable? = null

    // AOD / 灭屏
    private var aodFrozen = false
    private var fullAod = false
    /**
     * **是否处于 AOD**（v1.20.5，2026-11-07）。
     *
     * 真值只有一个来源：[SpatialAod] 挂的 `doWallpaperBlackAnim(show)` —— `false` = 进 AOD、
     * `true` = 回锁屏。所以只在 [onEnterAod] / [onExitAod] / [fadeOutOnUnlock] 三处翻
     * （AOD 直接解锁不经过 `onExitAod`，必须由解锁那条自己清，否则标志残留 ⇒ 回锁屏
     * 主体永远不显）。
     *
     * 为什么必须独立成状态位：AOD 与锁屏共用同一条 leash、同一个 [lockScs]，但语义相反 ——
     * AOD 要「壁纸可见 + 主体不可见」。复位通道不知道自己在 AOD 里，会把主体一起拉回来
     * （v1.20.5 真机 bug：进 AOD 被复位 ⇒ 主体留在 AOD 上）。
     */
    @Volatile private var aodActive = false
    /** AOD 归位驱动（null = 没有在跑）。只在 GL 线程读写。 */
    private var aodHomeTick: Runnable? = null
    /**
     * AOD 归位的代际号（2026-11-06，照抄 `SpatialRenderer.aodGen` 的教训）。
     *
     * `removeCallbacks` 只能摘掉**还没出队**的那条；tick 已在跑时取消会落空，
     * 它会在结尾把 `aodFrozen` 又写成 true。取消时自增代际，tick 每帧先比对，过期直接退出。
     */
    private var aodHomeGen = 0
    /** AOD 归位时长（毫秒）—— 与空间壁纸 `HOME_DURATION_MS` 同一手感。 */
    private val AOD_HOME_MS = 750L
    /** AOD 压暗系数（1 = 原亮度）。**volatile**：景深层 AGSL 在主线程读同一个值。 */
    @Volatile private var dim = 1f

    // ── 压暗渐变（2026-12-06 / 上游 1102017 + 1102018）──
    //
    // 原来进 AOD 是 `dim = 1 - black` **硬切**、退出是 `dim = 1f` 硬切，再叠加
    // `raiseLockedNow` 抬 alpha ⇒ 抬起来的瞬间还是亮帧，观感是
    // 「硬切压暗 → 亮一下 → 系统过渡压暗」（用户 2026-12-06 反馈，空间那边已经是渐变所以正常）。
    // 改成 300ms / 16ms 一步，与 `SpatialRenderer.animateDimLocked` 同一口径。
    private var dimGen = 0
    private var dimTick: Runnable? = null
    private const val AOD_DIM_MS = 300L
    private const val AOD_DIM_STEP_MS = 16L

    /** 作废正在跑的压暗渐变（亮屏 / 退 AOD 时，防止旧目标值把亮度再拉回去）。 */
    private fun cancelDimAnim() {
        dimGen++
        dimTick?.let { handler?.removeCallbacks(it) }
        dimTick = null
    }

    /** 压暗渐变：同一时刻只允许一条（进/出 AOD 挨得近时两条 tick 会互相覆盖）。 */
    private fun animateDim(h: Handler, target: Float, durationMs: Long = AOD_DIM_MS) {
        cancelDimAnim()
        val from = dim
        val tgt = target.coerceIn(0f, 1f)
        if (kotlin.math.abs(tgt - from) < 0.001f) {
            applyDim(tgt)
            return
        }
        val gen = dimGen
        val t0 = SystemClock.elapsedRealtime()
        val tick = object : Runnable {
            override fun run() {
                if (gen != dimGen) return
                if (runningKey == null) {
                    dimTick = null
                    return
                }
                val t = ((SystemClock.elapsedRealtime() - t0).toFloat() / durationMs)
                    .coerceIn(0f, 1f)
                applyDim(from + (tgt - from) * t)
                if (t < 1f) h.postDelayed(this, AOD_DIM_STEP_MS) else dimTick = null
            }
        }
        dimTick = tick
        h.post(tick)
    }

    /** 落一个压暗值：GL 侧重画，同时让主体层（AGSL）逐帧重录 `uDim`（1102018）。 */
    private fun applyDim(v: Float) {
        val d = v.coerceIn(0f, 1f)
        if (kotlin.math.abs(d - dim) < 1e-4f) return
        dim = d
        requestDraw(force = true)
        subjectRefreshDim()
    }

    /**
     * 主体层重录（1102018）：`uDim` 只在 `onDraw` 里读，渐变期间不逐帧重录就会停在
     * 第一个中间值 —— 退出 AOD 时主体还是暗的（用户 2026-12-06 指出「主体层恢复忘了，空间正常」）。
     */
    private fun subjectRefreshDim() {
        runCatching { if (videoMode) VideoSubjectOverlay.refreshDim() else RasterOverlay.refreshDim() }
    }
    private var screenReceiver: BroadcastReceiver? = null
    private var resetRun: Runnable? = null

    // 绘制簿记
    private var dirty = true
    private var lastDrawnF = -1f
    private var lastDrawnDim = -1f

    // ─────────── 解锁淡出 / 复位（与 SpatialRenderer 同一套状态机，2026-11-04）───────────
    //
    // 光栅与空间壁纸在系统侧是**同一个处境**：我们的 SC 挂在壁纸 leash 上，是 miwallpaper
    // 那两个 Surface 的兄弟层。系统让壁纸退场时只给自己那层降 alpha，不辐射我们 ⇒ 必须
    // 自己补一条淡出。这一段逐条对齐 SpatialRenderer 的同名部分，唯一差别是"画什么"
    // （那边 8 层 + 位移场，这边两张图 + 擦除带）—— 状态机必须一模一样，少抄一条就是一个
    // 真机 bug。

    /** 锁屏组 SC 的当前 alpha（1 = 正常；解锁淡出到 0）。只在 GL 线程读写。 */
    private var currentAlpha = 1f

    private const val FADE_MS = 380f

    /** **仅锁屏档**解锁时的淡出时长（2026-11-26）：260ms，落在「MC 让路 150ms」与「[FADE_MS] 380ms」之间。 */
    private const val UNLOCK_FADE_MS = 260f

    /**
     * **探测窗口**（2026-11-15）：解锁后这段时间先只看「系统壁纸真值」有没有下降，不动 alpha。
     *
     * 这套 ROM 的 `UniversalEngine#h()` 在解锁路径上**不被调用**（`spatial_wp_alpha` 整段恒 1），
     * 于是「跟随真值」退化成「自己按 380ms 时间驱动」，而我们淡到 0 的过程就是把
     * alpha=1 的系统锁屏壁纸**露出来**（用户报「解锁时闪一下锁屏壁纸」）。
     * 真值不动 ⇒ 系统不淡 ⇒ 我们也不淡（保持 1，等系统切 leash，桌面份已是同一张图）。
     */
    private const val PROBE_MS = 120L

    /** 预取缓存最多留几张（2026-11-13：与 ±2 的预取半径配套，4 张 ≈ 51MB）。 */
    private const val PRELOAD_KEEP = 4

    /** 正在跑的淡出（null = 未在淡出）。只在 GL 线程读写。 */
    private var fadeTick: Runnable? = null

    /**
     * 淡出**锁存窗口**：alpha 掉到 0 之后这段时间里，拒绝任何 raise。
     *
     * 为什么必须有（空间壁纸 2026-10-28 真机第二轮）：复位入口在解锁动画期间会被
     * occluded 抖动触发，概率性。系统在解锁流程里还会再调一次「壁纸状态 = true」，
     * 把 alpha 设回 1 ⇒ 闪回。纯时间锁不依赖任何外部信号，800ms 覆盖整段解锁动画
     * （实测 380~460ms）。
     */
    private var fadeDoneAt = 0L
    private const val FADE_LATCH_MS = 800L

    /** 锁存窗口内被挡下的 raise（窗口结束后补上）。只在 GL 线程读写。 */
    private var pendingRaise = false

    /** 已为 [pendingRaise] 排过补发（防重复 post）。只在 GL 线程读写。 */
    private var raiseScheduled = false

    /**
     * **共用 leash**：锁屏与桌面用同一张系统壁纸时，`(0,false)` 返回 null ——
     * 桌面那条 token 根本不存在，系统让桌面复用锁屏那条。
     *
     * 这是光栅最要命的一条（2026-11-04 用户实测「全局下锁屏一次回来桌面就没了」）：
     * 光栅**不换系统壁纸**，所以锁屏 / 桌面几乎永远共用一条 leash。此时把唯一那份
     * 淡到 0 = 把桌面壁纸也一起抹掉；回锁屏时复位又把它拉回 1 ⇒ 表现为「锁屏有、桌面空」。
     *
     * 共用时**不主动淡出**：系统自己会让这条 leash 连续过渡（桌面复用它），天然无缝。
     */
    @Volatile private var sharedLeash = false

    /**
     * **仅桌面档 + 共用 leash**（2026-11-05，问题一）。
     *
     * 同一张壁纸时系统只有锁屏那一条 token，仅桌面档又只有桌面一份 mount ——
     * 它必须挂到那条唯一的 leash 上，否则 `check(mounts.isNotEmpty())` 直接失败，
     * 表现为「点应用什么都不发生」。
     *
     * 代价：这一层在锁屏上也会被系统显示。所以另用 [setDeskOnlyAlpha] 按
     * `showingDesktop` 把它在锁屏时隐掉 —— 这才是"仅桌面"的语义。
     */
    @Volatile private var desktopOnlyShared = false

    /** 仅桌面档在共用 leash 上的当前 alpha（-1 = 还没设过，强制写一次）。 */
    private var deskOnlyAlpha = -1f

    /**
     * **当前该画桌面份吗**（与 `SpatialRenderer.showingDesktop` 同义）。
     *
     * 不能拿 `KeyguardManager.isKeyguardLocked` 每帧轮询反推：
     * * 启动瞬间它可能滞后 ⇒ 桌面份一次都不画（没有 buffer ⇒ 不显示）；
     * * 桌面稳态下若判成锁屏 ⇒ 每帧往**不可见的锁屏 leash** 写 ⇒ `eglSwapBuffers`
     *   阻塞 ⇒ GL 线程停摆 ⇒ 画面永久静止。
     *
     * 只由三个真实事件翻转：启动时读系统锁屏态 / 解锁淡出落地 / 回锁屏复位放行。
     */
    @Volatile private var showingDesktop = false

    /**
     * **解锁镜像：每帧两份都画**（2026-11-15，照 Alive 的 `mirrorToDesk` 抄）。
     *
     * 置 true 期间 [drawAllFrames] 走 [drawEveryMount]（所有挂载目标各画一帧，同一套参数
     * ⇒ 内容逐像素一致），**alpha 一格不动** —— 系统壁纸（buffer 层 alpha 恒 1）没有一帧
     * 能透出来，而系统切 leash 那一帧桌面份就是最新内容。
     */
    @Volatile private var mirrorToDesk = false

    /**
     * 仅锁屏档解锁时的淡出 tick（2026-11-26）。
     *
     * 独立槽位，**不共用** `musicFadeTick`（MC 让路）—— 两边会互相 `removeCallbacks`。
     * 回锁屏 / AOD 抬 alpha 前必须由 [cancelUnlockFade] 掐掉。
     */
    private var unlockFadeTick: Runnable? = null

    /**
     * **应用时因为「当前在桌面」而把锁屏份隐掉了**（2026-11-26）。
     *
     * 只有「仅锁屏档 + 当前桌面」会在挂载后 `applyAlphaTo(lockScs, 0f)`；那一下不是淡出、
     * 不设 `fadeDoneAt`，所以第一次进锁屏时可能被复位闸挡住 ⇒ 背景停在 0、只剩前景主体。
     * 这个标记让那次复位可以绕过闸门。
     */
    @Volatile private var lockHiddenForDesktop = false

    /**
     * **过渡期冻结**（与 `SpatialRenderer.transitionFrozen` 同义）。
     *
     * 解锁退场这 280ms 里不采样、不重绘：任何逐帧更新都在和「切换」抢帧预算，
     * 而且此刻锁屏 leash 正被系统收起（不可见 ⇒ swap 阻塞）。
     * 冻结 ⇒ 零额外开销，切换前后画面完全一致。
     */
    @Volatile private var transitionFrozen = false
    @Volatile private var frozenAt = 0L

    /**
     * 冻结超时：灭屏时所有 surface 都不可见，`eglSwapBuffers` 会阻塞，解冻那行可能永远
     * 执行不到。兜底放在**传感器回调**里 —— 它跑在自己的线程，是唯一不受 GL 线程阻塞影响
     * 的节拍（空间壁纸 2026-10-29 真机实证）。
     */
    private const val FROZEN_TIMEOUT_MS = 2000L

    private fun freezeTransition() {
        frozenAt = SystemClock.elapsedRealtime()
        transitionFrozen = true
    }

    private fun unfreezeTransition() {
        transitionFrozen = false
        frozenAt = 0L
    }

    /** 屏幕是否亮着（灭屏时不做任何 swap —— 一定阻塞）。拿不到 Context 按"亮"处理。 */
    private fun screenOn(): Boolean = runCatching {
        val ctx = appCtx ?: return true
        (ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive
    }.getOrDefault(true)

    // 诊断（全局档双挂是否真的在更新）
    private var swapLockFrames = 0
    private var swapDeskFrames = 0
    private var swapErrors = 0
    private var slowLogged = 0
    private var eglErrLogged = false

    // ───────────────────────────── 启动 ─────────────────────────────

    private fun startInternal(ctx: Context, key: String, scope: Int) {
        val t0 = SystemClock.elapsedRealtime()
        appCtx = ctx
        val dm = android.content.res.Resources.getSystem().displayMetrics
        screenW = dm.widthPixels
        screenH = dm.heightPixels

        images = readItems(ctx, key)
        // 视频组没有图片条目（`items` 为空是正常的）⇒ 这里不能按"必须有图"判。
        pendingVideo = readVideoInfo(ctx, key)
        videoMode = pendingVideo != null
        check(videoMode || images.isNotEmpty()) { "组内没有内容（key=$key）" }
        HookRuntime.log(
            if (videoMode) {
                "RASTER 内容：$key 视频（${pendingVideo?.video}，alpha=${pendingVideo?.hasAlpha}）"
            } else {
                "RASTER 内容：$key 共 ${images.size} 张"
            },
        )

        // 一、EGL
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        check(EGL14.eglInitialize(display, ver, 0, ver, 1)) { "eglInitialize 失败" }
        val cfgAttrs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        check(
            EGL14.eglChooseConfig(display, cfgAttrs, 0, configs, 0, 1, num, 0) && num[0] > 0,
        ) { "eglChooseConfig 失败" }
        eglConfig = configs[0]
        context = EGL14.eglCreateContext(
            display, eglConfig, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
        )

        // 二、按 scope 建挂载目标（锁屏 / 桌面 / 全局两条）
        val wantLock = scope != MaskPrefs.SPATIAL_SCOPE_DESKTOP
        val wantDesk = scope != MaskPrefs.SPATIAL_SCOPE_LOCK
        for (locked in booleanArrayOf(true, false)) {
            if (locked && !wantLock) continue
            if (!locked && !wantDesk) continue
            val name = if (locked) "he-raster-lock" else "he-raster-desk"
            val sc = android.view.SurfaceControl.Builder()
                .setName(name)
                .setBufferSize(screenW, screenH)
                .build()
            val surface = Surface(sc)
            val es = EGL14.eglCreateWindowSurface(
                display, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0,
            )
            mounts.add(Mount(locked, sc, surface, es))
        }
        check(mounts.isNotEmpty()) { "没有可挂载的目标（scope=$scope）" }
        check(EGL14.eglMakeCurrent(display, mounts[0].eglSurface, mounts[0].eglSurface, context)) {
            "eglMakeCurrent 失败"
        }

        // 三、着色器
        // 视频模式编视频那一套（`samplerExternalOES` 与 `sampler2D` 不能共用一份 shader），
        // 图片模式照旧。两套的 program / uniform 位置各自独立，绘制时按 [videoMode] 分流。
        if (videoMode) {
            videoProgram = buildProgram(RasterGlCore.VERT, RasterGlCore.VIDEO_FRAG)
            check(videoProgram != 0) { "视频 shader 编译失败" }
            vAPos = GLES20.glGetAttribLocation(videoProgram, "aPos")
            vAUv = GLES20.glGetAttribLocation(videoProgram, "aUv")
            uVFrame = GLES20.glGetUniformLocation(videoProgram, "uFrame")
            uVFrameMat = GLES20.glGetUniformLocation(videoProgram, "uFrameMat")
            uVCrop = GLES20.glGetUniformLocation(videoProgram, "uCrop")
            uVDim = GLES20.glGetUniformLocation(videoProgram, "uDim")
            startVideo(ctx, key)
        } else {
        program = buildProgram(RasterGlCore.VERT, RasterGlCore.FRAG)
        check(program != 0) { "shader 编译失败" }
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aUv = GLES20.glGetAttribLocation(program, "aUv")
        uFromTex = GLES20.glGetUniformLocation(program, "uFrom")
        uToTex = GLES20.glGetUniformLocation(program, "uTo")
        uT = GLES20.glGetUniformLocation(program, "uT")
        uDir = GLES20.glGetUniformLocation(program, "uDir")
        uBand = GLES20.glGetUniformLocation(program, "uBand")
        uDim = GLES20.glGetUniformLocation(program, "uDim")
        uFromUv = GLES20.glGetUniformLocation(program, "uFromUv")
        uToUv = GLES20.glGetUniformLocation(program, "uToUv")
        uStyle = GLES20.glGetUniformLocation(program, "uStyle")
        uTransWidth = GLES20.glGetUniformLocation(program, "uTransWidth")
        uAlphaTransWidth = GLES20.glGetUniformLocation(program, "uAlphaTransWidth")
        uMaskTransWidth = GLES20.glGetUniformLocation(program, "uMaskTransWidth")
        uBumpScale = GLES20.glGetUniformLocation(program, "uBumpScale")
        uRefractionScale = GLES20.glGetUniformLocation(program, "uRefractionScale")
        uDispersionFactor = GLES20.glGetUniformLocation(program, "uDispersionFactor")
        uShadowStrength = GLES20.glGetUniformLocation(program, "uShadowStrength")
        uStripePeriodPx = GLES20.glGetUniformLocation(program, "uStripePeriodPx")
        uFrostCellPx = GLES20.glGetUniformLocation(program, "uFrostCellPx")
        uScreenW = GLES20.glGetUniformLocation(program, "uScreenW")
        uScreenH = GLES20.glGetUniformLocation(program, "uScreenH")
        uLightDir = GLES20.glGetUniformLocation(program, "uLightDir")
        }

        // 位置 + UV（Bitmap 第 0 行在顶部，GL 的 (0,0) 在左下 ⇒ v 要反过来）
        val verts = floatArrayOf(
            -1f, -1f, 0f, 1f,
            1f, -1f, 1f, 1f,
            -1f, 1f, 0f, 0f,
            1f, 1f, 1f, 0f,
        )
        quad = ByteBuffer.allocateDirect(verts.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(verts); position(0) }

        // 四、状态归零 + 首帧
        //
        // ⚠️ **必须画「所有」目标**（与 SpatialRenderer v1.5.73 同一条教训）：不能按
        // "当前显示哪一份"筛组。启动瞬间若判错，另一份的 SC 一次都没 swap 过（没有 buffer
        // ⇒ 不显示），真机现象是「点应用回到桌面看不到我们的图，进一次锁屏再回来才有」。
        // 此时 SC 还没 reparent（无父层、队列空），每份 swap 一次不会阻塞。
        pan = 0f
        lastMoveDir = 1f
        lastGyroAt = 0L
        gyroRate = 0f
        dim = 1f
        currentAlpha = 1f
        showingDesktop = readShowingDesktop(ctx)
        sharedLeash = false
        desktopOnlyShared = false
        // 每次重建都从「没隐过」开始（2026-11-26），避免上次应用时的标记残留。
        lockHiddenForDesktop = false
        deskOnlyAlpha = -1f
        unfreezeTransition()
        fadeDoneAt = 0L
        pendingRaise = false
        raiseScheduled = false
        swapLockFrames = 0
        swapDeskFrames = 0
        swapErrors = 0
        slowLogged = 0
        eglErrLogged = false
        // 「光栅壁纸锁屏景深」开关：**整条生命周期只读这一次**（语义同生效范围 ——
        // 生效中改开关不动当前渲染，下一次「应用」才随属性一起下发）。
        //
        // ⚠️ **视频组在这里恒 false**（2026-11-28 第二次修）：`RasterOverlay`（图片的 AGSL
        // 主体层）数据源是"每张图一张静态抠像 PNG"，视频组没有 `items`；它 active 只会
        // 插一个永远透明的 View、顺手把系统主体摘掉。视频的主体层见 `VideoSubjectOverlay`。
        val lockDepthOn = HookRuntime.systemProperty(
            com.frederic22.hyperextreme.data.RasterFlag.PROP_LOCKDEPTH,
        ).trim() == "1"
        runningLockDepth = !videoMode && lockDepthOn
        // 视频组：只要「锁屏景深」开着、且有 alpha 轨，就上主体层（没有 alpha 就是整帧，主体 = 背景）。
        // 2026-11-29 起载体是 AGSL（`VideoSubjectOverlay.USE_AGS`），
        // 想退回 TextureView 只改那一个常量即可。
        VideoSubjectOverlay.setEnabled(videoMode && lockDepthOn && alphaSrc != null)
        HookRuntime.log(
            "RASTER 锁屏景深=${if (runningLockDepth) 1 else 0}" +
                if (videoMode) {
                    "（视频组，主体层=${if (VideoSubjectOverlay.active()) "开" else "关"}，" +
                        "载体=AGSL）"
                } else {
                    ""
                },
        )

        // 「最大幅度角度」：同样**只读一次**（生效中改只写 prefs，下一次「应用」才下发）。
        val panDeg = HookRuntime.systemProperty(
            com.frederic22.hyperextreme.data.RasterFlag.PROP_PAN_DEG,
        ).trim().toIntOrNull()?.coerceIn(
            MaskPrefs.RASTER_ANGLE_MIN,
            MaskPrefs.RASTER_ANGLE_MAX,
        ) ?: MaskPrefs.RASTER_ANGLE_DEFAULT
        // 视频组：满量程**不看这个选项**，走 vivo 同构（秒数 × 17.65° + 3°）。
        // 图片组：照旧用属性值。「最大幅度角度」从此只服务图片（用户 2026-11-28 定）。
        panMaxRad = if (videoMode) {
            val dur = pendingVideo?.durationMs ?: 0L
            val rad = RasterGlCore.videoEndAngleRad(dur)
            HookRuntime.log(
                "RASTER 视频满量程=${"%.2f".format(Math.toDegrees(rad.toDouble()))}°" +
                    "（时长 ${dur}ms，vivo 同构；忽略最大幅度角度 ${panDeg}°）",
            )
            rad
        } else {
            RasterGlCore.radOf(panDeg)
        }
        if (!videoMode) {
            HookRuntime.log(
                "RASTER 最大幅度角度=${panDeg}°（满量程 ${"%.4f".format(panMaxRad)} rad）",
            )
        }

        // 「左右镜像展示」（2026-11-13）：属性没写按**开**（= 加这个选项之前的行为）。
        // 不足 3 张时 baseOf 自己会回落成 0（中点没有意义）。
        mirror = HookRuntime.systemProperty(
            com.frederic22.hyperextreme.data.RasterFlag.PROP_MIRROR,
        ).trim() != "0"
        baseIndex = RasterGlCore.baseOf(images.size, mirror)
        HookRuntime.log(
            "RASTER 左右镜像展示=${if (mirror) 1 else 0}" +
                "（归位点 #$baseIndex / 共 ${images.size} 张，" +
                "每张 ${"%.2f".format(Math.toDegrees(RasterGlCore.stepOf(panMaxRad, images.size).toDouble()))}°）",
        )

        // 「停顿时就近归位」：属性没写也按**开**（= 加这个选项之前的行为）。
        settleOnIdle = HookRuntime.systemProperty(
            com.frederic22.hyperextreme.data.RasterFlag.PROP_SETTLE,
        ).trim() != "0"
        HookRuntime.log("RASTER 停顿时就近归位=${if (settleOnIdle) 1 else 0}")

        // 「过渡效果」：同样只读一次；属性没写 / 非法按 0（= 加这个选项之前的行为）。
        style = HookRuntime.systemProperty(
            com.frederic22.hyperextreme.data.RasterFlag.PROP_TRANSITION,
        ).trim().toIntOrNull()?.coerceIn(0, RasterGlCore.STYLE_FINE) ?: 0
        // 周期 / 颗粒都按**屏宽等比**（19px、2px @1200；细线玻璃 136.8px）。像素口径 ⇒ AOD 的 5% 缩放不会变形。
        stripePeriodPx = RasterGlCore.periodPxOf(style, screenW.toFloat())
        frostCellPx = screenW * (RasterGlCore.FROST_CELL_PX_1200 / RasterGlCore.STRIPE_BASE_W)
        HookRuntime.log(
            "RASTER 过渡效果=${styleLabel()}" +
                "（条纹周期 ${"%.1f".format(stripePeriodPx)}px、" +
                "磨砂颗粒 ${"%.1f".format(frostCellPx)}px @ ${screenW}px 宽）",
        )

        dirty = true
        runningKey = key
        runningScope = scope
        drawEveryMount()
        HookRuntime.log(
            "RASTER 首帧完成：${mounts.size} 个挂载目标（当前视为" +
                "${if (showingDesktop) "桌面" else "锁屏"}态），" +
                "耗时 ${SystemClock.elapsedRealtime() - t0}ms",
        )

        // 五、挂到壁纸 leash
        attachToLeashWithRetry(scope)

        hookForegroundGate()
        fgPaused = false
        if (ForegroundGate.drivesScope(scope)) {
            startSensor(ctx)
        } else {
            fgPaused = true
            HookRuntime.log(
                "RASTER 启动即暂停（前台=${ForegroundGate.zone}，scope=$scope）—— 层挂好但不驱动",
            )
        }
        watchScreen(ctx)
        RasterFlag.pushRendering(true)
        HookRuntime.log(
            "RASTER 渲染器已启动：key=$key scope=$scope 图 ${images.size} 张，" +
                "屏幕 ${screenW}×$screenH",
        )
        // **不再从 0 淡入**（v1.22.100）：挂载时 alpha 就是 1，桌面份与锁屏份都在。
        // MC 让路恢复的过渡由 `fadeAlphaTo(1f)` 在重新挂载后显式调用（见 HookEntry）。
        musicFadeTick?.let { handler?.removeCallbacks(it) }
        musicFadeTick = null
        currentAlpha = 1f
        pendingRaise = false
        // 启动时 MC 已在全屏封面 ⇒ 直接以让路态上屏（v1.22.105）：锁屏份 0，桌面份不动。
        if (Coexist.musicCoverOn) {
            musicYielded = true
            applyAlphaTo(lockScs, 0f)
            HookRuntime.log("RASTER 启动时 MC 封面已在锁屏上 ⇒ 以让路态启动（锁屏份 0）")
        }
        // **景深主体必须在启动后主动重算**（v1.22.101）：MC 让路那一下
        // `Coexist.musicCoverOn` 先翻 false、渲染器还没起来 ⇒ `SpatialForegroundHider.handle()`
        // 走「旧链」把 `keyguard_foreground_layer` 压成 INVISIBLE / 摘掉系统主体；
        // 这里不补一刀，景深就一直不回来（用户：「三者恢复时我们的景深都没恢复」）。
        runCatching { SpatialForegroundHider.refresh() }
    }

    /** 把每个挂载目标 reparent 到系统的壁纸 leash（逐条容错，挂不上的丢弃）。 */
    private fun attachToLeash(scope: Int) {
        val wmgClass = Class.forName("android.view.WindowManagerGlobal", false, javaClass.classLoader)
        val inst = wmgClass.getMethod("getInstance").invoke(null)
        val gw = wmgClass.getMethod(
            "getWallpaperByShowWhenLocked",
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        val txClass = Class.forName(
            "android.view.SurfaceControl\$Transaction", false, javaClass.classLoader,
        )
        val tx = txClass.getConstructor().newInstance()
        val reparent = txClass.getMethod(
            "reparent", android.view.SurfaceControl::class.java, android.view.SurfaceControl::class.java,
        )
        val show = txClass.getMethod("show", android.view.SurfaceControl::class.java)
        // ⚠️ **挂载时不设 alpha**（v1.22.100 回退 v1.22.97 的「先全透再淡入」）：
        // 那套淡入只对 `lockScs` 生效，桌面份（`locked=false`）设成 0 之后再没人抬
        // ⇒ 全局 / 桌面档在桌面上永远是空的。新建 SC 默认 alpha=1，正是 v1.22.95 的行为。

        fun leashOf(locked: Boolean): Any? {
            val token = runCatching { gw.invoke(inst, 0, locked) }.getOrNull() ?: return null
            return runCatching { token.javaClass.getMethod("getLeash").invoke(token) }.getOrNull()
        }

        val leashes = HashMap<Boolean, Any?>()
        leashes[true] = leashOf(true)
        leashes[false] = leashOf(false)
        // 同一张壁纸时系统只有一条 token，桌面那条返回 null ⇒ 复用锁屏那条。
        // ⚠️ 但**不能挂两份**到同一条 leash 上：完全重叠，被遮住的那份 swap 会阻塞。
        // 这个标志必须留给淡出用（`fadeOutOnUnlock` 见到它就整段跳过）——
        // 光栅不换系统壁纸，所以这条分支是**常态**，不是边缘情况。
        val hasLockMount = mounts.any { it.locked }
        val shared = leashes[false] == null && mounts.any { !it.locked } && leashes[true] != null
        sharedLeash = shared
        // ⚠️ 只有「同时还有锁屏份」时才能丢桌面份；**仅桌面档没有第二份**，
        // 丢了就一个不剩 ⇒ check(mounts.isNotEmpty()) 直接失败 = 点应用没反应
        // （2026-11-05 问题一）。
        val dropDesk = shared && hasLockMount
        desktopOnlyShared = shared && !hasLockMount

        val kept = ArrayList<Mount>(mounts.size)
        for (m in mounts) {
            if (dropDesk && !m.locked) {
                HookRuntime.log("RASTER 共用 leash：桌面份丢弃（挂两份会互相遮挡并阻塞 swap）")
                continue
            }
            val leash = leashes[m.locked] ?: leashes[true] ?: continue
            runCatching {
                reparent.invoke(tx, m.sc, leash)
                show.invoke(tx, m.sc)
                kept.add(m)
                HookRuntime.log(
                    "RASTER 挂载：showWhenLocked=${m.locked} leash=@" +
                        Integer.toHexString(System.identityHashCode(leash)),
                )
            }.onFailure {
                HookRuntime.log("RASTER 挂载失败：${it.javaClass.simpleName}: ${it.message}")
            }
        }
        runCatching { txClass.getMethod("apply").invoke(tx) }

        // 仅桌面档挂在共用 leash 上：锁屏时必须自己隐掉，否则「仅桌面」变成「全局」。
        if (desktopOnlyShared) {
            HookRuntime.log(
                "RASTER 共用 leash：仅桌面档 → 保留桌面份挂到唯一 leash，" +
                    "按锁屏态设 alpha（当前=${if (showingDesktop) "桌面 1.0" else "锁屏 0.0"}）",
            )
            setDeskOnlyAlpha(if (showingDesktop) 1f else 0f, force = true)
        }
        // **仅锁屏档 + 当前在桌面**（2026-11-26 用户报）：壁纸相同 + 未开景深时系统只有一条 leash，
        // 桌面复用的是锁屏那条 ⇒ 刚「立即替换」回到桌面就直接看到我们的图。这里按挂载时的显示态先隐掉。
        // ⚠️ 判据用 **scope**（不能用 `mounts` 形态：全局档共用 leash 时会退化）。
        // ⚠️ 背景 SC 与前景主体是两套通道：`RasterOverlay` 是系统前景层的 View，`applyAlphaTo` 管不到
        // ⇒ 必须单独 `fadeOutOnUnlock()`，否则第一次进锁屏只剩主体。
        if (scope == MaskPrefs.SPATIAL_SCOPE_LOCK && showingDesktop) {
            HookRuntime.log("RASTER 仅锁屏档：当前在桌面 → 锁屏份 + 前景主体一起隐（回锁屏再抬）")
            forceSetAlpha(lockScs, 0f)
            subjectFadeOutOnUnlock()
            lockHiddenForDesktop = true
        }
        if (kept.size != mounts.size && kept.isNotEmpty()) {
            val drop = mounts.filter { it !in kept }
            runCatching {
                val tx2 = txClass.getConstructor().newInstance()
                val remove = txClass.getMethod("remove", android.view.SurfaceControl::class.java)
                for (m in drop) {
                    runCatching { remove.invoke(tx2, m.sc) }
                    runCatching { m.surface.release() }
                    display?.let { d ->
                        m.eglSurface?.let { es -> runCatching { EGL14.eglDestroySurface(d, es) } }
                    }
                    m.eglSurface = null
                }
                txClass.getMethod("apply").invoke(tx2)
            }
            mounts.clear()
            mounts.addAll(kept)
        }
        check(kept.isNotEmpty()) { "全部目标挂载失败（scope=$scope）" }
    }

    /**
     * **挂载重试**（2026-11-14）。
     *
     * 壁纸层重建期间（`killall miwallpaper` 之后最长约 5s）`getWallpaperByShowWhenLocked`
     * 拿不到 token，一次性挂载会直接判失败、渲染器停掉 ⇒ 用户看到的就是「点应用没反应，得再点一次」。
     * 这里每 250ms 重试，最多 8 次；失败期间 `mounts` 保留（见上面的 `kept.isNotEmpty()`），
     * 否则下一次从空列表起手永远挂不上。
     */
    private fun attachToLeashWithRetry(scope: Int) {
        var attempt = 0
        while (true) {
            try {
                attachToLeash(scope)
                if (attempt > 0) HookRuntime.log("RASTER 挂载重试成功（第 ${attempt + 1} 次）")
                return
            } catch (e: IllegalStateException) {
                attempt++
                if (attempt >= 8) {
                    HookRuntime.log("RASTER 挂载重试耗尽（8 次），判启动失败：${e.message}")
                    throw e
                }
                if (attempt == 1 || attempt % 2 == 0) {
                    HookRuntime.log("RASTER 壁纸层未就绪（$attempt/8），250ms 后重试：${e.message}")
                }
                try {
                    Thread.sleep(250L)
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw e
                }
            }
        }
    }

    // ───────────────────────────── 停止 ─────────────────────────────

    private fun stopInternal(reason: String) {
        val had = runningKey != null
        runningKey = null
        runningScope = -1
        // 渲染器重建 ⇒ AOD 状态一起归零（否则下次启动会带着上一轮的 true，主体永不复位）。
        aodActive = false
        fgPaused = false
        runCatching { sensorListener?.let { sensorManager?.unregisterListener(it) } }
        runCatching { screenReceiver?.let { appCtx?.unregisterReceiver(it) } }
        sensorListener = null
        sensorManager = null
        screenReceiver = null
        cancelSnap()
        cancelHome()
        resetRun?.let { handler?.removeCallbacks(it) }
        resetRun = null
        musicFadeTick?.let { handler?.removeCallbacks(it) }
        musicFadeTick = null

        runCatching {
            if (mounts.isNotEmpty()) {
                val txClass = Class.forName(
                    "android.view.SurfaceControl\$Transaction", false, javaClass.classLoader,
                )
                val tx = txClass.getConstructor().newInstance()
                val remove = txClass.getMethod("remove", android.view.SurfaceControl::class.java)
                for (m in mounts) remove.invoke(tx, m.sc)
                txClass.getMethod("apply").invoke(tx)
            }
        }
        // GL 资源必须在**上下文还活着**时删；`eglTerminate` 之后 GL 已经没了。
        runCatching {
            for (i in slotTex.indices) {
                if (slotTex[i] != 0) GLES20.glDeleteTextures(1, intArrayOf(slotTex[i]), 0)
                slotTex[i] = 0
                slotIdx[i] = -1
                slotUv[i] = floatArrayOf(1f, 1f, 0f, 0f)
            }
            if (program != 0) GLES20.glDeleteProgram(program)
        }
        program = 0
        // 视频：两路解码器 / SurfaceTexture（纹理删除同样要求上下文 current）+ 视频 program。
        runCatching {
            videoSrc?.release()
            alphaSrc?.release()
            if (videoProgram != 0) GLES20.glDeleteProgram(videoProgram)
            if (subjectProgram != 0) GLES20.glDeleteProgram(subjectProgram)
        }
        videoSrc = null
        alphaSrc = null
        videoProgram = 0
        subjectProgram = 0
        videoFrames = 0
        videoMode = false
        pendingVideo = null
        // 主体层的 View 由 `VideoSubjectOverlay` 自己移除（它持着主线程的引用）。
        VideoSubjectOverlay.onReaderReady = null
        VideoSubjectOverlay.onReaderLost = null
        VideoSubjectOverlay.setEnabled(false)
        runCatching { VideoSubjectOverlay.onDisabled() }
        // 主体层的 reader / EGLSurface：必须在 `eglTerminate` 之前主动拆（此时上下文还有效）。
        // 不能只靠 `onDisabled → onReaderLost` 那条回调 —— handler 这时可能已经 quit。
        runCatching { detachSubjectReader() }
        runCatching {
            display?.let { d ->
                EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                mounts.forEach { m ->
                    m.eglSurface?.let { es ->
                        if (es != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(d, es)
                    }
                    m.eglSurface = null
                }
                context?.let { EGL14.eglDestroyContext(d, it) }
                EGL14.eglTerminate(d)
            }
        }
        clearPreloaded()
        runCatching { mounts.forEach { runCatching { it.surface.release() } } }
        mounts.clear()
        display = null
        context = null
        eglConfig = null
        quad = null
        appCtx = null
        dirty = true
        lastDrawnF = -1f
        lastDrawnDim = -1f
        aodFrozen = false
        fullAod = false
        cancelAodHoming()
        dim = 1f
        currentAlpha = 1f
        cancelFade()
        // 解锁镜像必须一起收（否则下一次启动还在"两份都画"）
        mirrorToDesk = false
        fadeDoneAt = 0L
        pendingRaise = false
        raiseScheduled = false
        musicYielded = false
        sharedLeash = false
        desktopOnlyShared = false
        deskOnlyAlpha = -1f
        unfreezeTransition()
        // 下次 startInternal 会用系统锁屏态重新初始化；这里只保证"停止后不残留旧的显示态"。
        showingDesktop = false
        RasterFlag.pushRendering(false)
        // 景深层（前景主体 View）是渲染器的**伴生状态** ⇒ 停渲染器必须一起收口，
        // 否则「取消应用」后主体会一直留在锁屏上（与空间壁纸同一条教训）。
        runCatching { subjectDisabled() }
        runningLockDepth = false
        settleOnIdle = true
        if (had) HookRuntime.log("RASTER 渲染器已停止（$reason）")
    }

    // ───────────────────────────── 姿态 ─────────────────────────────

    /**
     * 姿态源 = **陀螺仪积分**（2026-11-04 改，参考 `SUlTlUS/tianyinwallpaper`）。
     *
     * ⚠️ 之前用的是 `TYPE_GAME_ROTATION_VECTOR` 求"屏幕法线方位角"，真机上不响应。
     * 现在换成本项目**空间壁纸链已验证**的那条路（`TYPE_GYROSCOPE` + 低通 + 积分），
     * 与参考项目逐字同构：
     *
     * ```
     * ω = 竖屏取 values[1]，横屏按 displayRotation 换轴
     * rate += (ω − rate) · dt/(dt + τ)       // τ = 50ms
     * |rate| < GATE(0.01) ⇒ 不积分            // 静止时一滴都不累加 ⇒ 不漂
     * pan += rate · dt                        // 正 = 向左转（右手定则：+Z 转向 +X）
     * ```
     *
     * 不用绝对姿态的原因见 [RasterGlCore.GYRO_GATE] 的注释：不归位就不能靠"绝对基准"，
     * 而要靠"静止不积分"来防漂。两者只能选后者（绝对姿态那条路在本机不响应）。
     */
    private fun startSensor(ctx: Context) {
        runCatching {
            val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
            val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            if (gyro == null) {
                HookRuntime.log("RASTER 没有陀螺仪，画面静止在基点")
                return
            }
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val v = event.values
                    if (v.size < 2) return
                    // 回调在主线程：这里只投递，积分 / 绘制全部回 GL 线程。
                    val x = v[0]
                    val y = v[1]
                    val ts = event.timestamp
                    handler?.post { onGyro(x, y, ts) }
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            sm.registerListener(listener, gyro, SensorManager.SENSOR_DELAY_GAME)
            sensorManager = sm
            sensorListener = listener
            HookRuntime.log("RASTER 姿态源 = ${gyro.name}（陀螺积分，满量程 25°）")
        }.onFailure { HookRuntime.log("RASTER 传感器注册失败：${it.message}") }
    }

    /** 屏幕旋转（横屏时陀螺要换轴）；500ms 缓存。 */
    private fun currentRotation(): Int {
        val now = SystemClock.elapsedRealtime()
        if (now - rotAt < 500L) return displayRot
        rotAt = now
        displayRot = runCatching {
            val dm = appCtx?.getSystemService(Context.DISPLAY_SERVICE)
                as? android.hardware.display.DisplayManager
            dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.rotation
        }.getOrNull() ?: Surface.ROTATION_0
        return displayRot
    }

    /** GL 线程里处理一帧陀螺。 */
    private fun onGyro(x: Float, y: Float, ts: Long) {
        if (runningKey == null) return
        // 过渡期冻结：不积分、不重绘（见 transitionFrozen）。
        // `lastGyroAt = 0` 让恢复后的第一帧按默认 dt 走，避免拿一个巨大的 dt 积分。
        if (transitionFrozen) {
            // 超时自愈：GL 线程可能卡在 swap 上，这里是唯一能读到时间的外部节拍。
            val since = if (frozenAt > 0L) SystemClock.elapsedRealtime() - frozenAt else 0L
            if (since > FROZEN_TIMEOUT_MS) {
                unfreezeTransition()
                HookRuntime.log("RASTER 冻结超时 ${since}ms ⇒ 强制解冻（淡出被 swap 卡住）")
            } else {
                lastGyroAt = 0L
                return
            }
        }
        // ROTATION_0(竖屏)=Y；90=+X；180=−Y；270=−X（与参考项目同一张表）。
        val w = when (currentRotation()) {
            Surface.ROTATION_90 -> x
            Surface.ROTATION_180 -> -y
            Surface.ROTATION_270 -> -x
            else -> y
        }
        if (lastGyroAt == 0L) {
            lastGyroAt = ts
            return
        }
        val dt = (ts - lastGyroAt) / 1_000_000_000f
        lastGyroAt = ts
        // 时间跳变（休眠 / 首帧）直接丢，不要拿一个巨大的 dt 去积分。
        if (dt <= 0f || dt > 0.5f) return

        val a = dt / (dt + RasterGlCore.GYRO_TAU_S)
        gyroRate += (w - gyroRate) * a
        if (aodFrozen) return
        // 静止门限：低于它不积分 ⇒ 噪声不会累积成漂移。
        if (abs(gyroRate) < RasterGlCore.GYRO_GATE) return

        // 等"恢复后第一个运动方向"：等到了就直接开始擦回归位点。
        if (homeArmed && !homeRunning) {
            startHomeWipe(if (gyroRate > 0f) 1f else -1f)
            return
        }
        if (homeRunning) return

        val before = pan
        val range = RasterGlCore.panRangeOf(images.size, baseIndex, panMaxRad)
        pan = (pan + gyroRate * dt).coerceIn(range.start, range.endInclusive)
        val delta = pan - before
        if (abs(delta) < 1e-9f) return

        // 正在收尾补擦时用户又明显动了 ⇒ 立刻放弃收尾，重新跟手。
        if (snapping && abs(gyroRate) > 0.35f) cancelSnap()
        if (snapping) return

        lastMotionAt = SystemClock.elapsedRealtime()
        lastMoveDir = if (delta > 0f) 1f else -1f
        dirty = true
        renderIfNeeded()
        scheduleIdleCheck()

        if (++gyroFrames % 60 == 0) {
            HookRuntime.vlog(
                "RASTER gyro ω=${"%.2f".format(w)} rate=${"%.2f".format(gyroRate)} " +
                    "pan=${"%.3f".format(pan)}rad f=${"%.2f".format(fValue())} " +
                    "dir=${if (pan >= 0f) "+" else "-"} rot=${currentRotation()}",
            )
        }
    }

    /**
     * 当前连续图号（0 .. N−1）。
     *
     * 开镜像 = `|pan| / step`；关镜像 = `base + pan / step` —— 统一走
     * `RasterGlCore.posOf`，**不要在这里自己算**（两条链口径一漂，两种挂载模式看到的图就不同）。
     */
    private fun fValue(): Float = RasterGlCore.posOf(pan, images.size, baseIndex, panMaxRad)

    // ───────────────────────────── 收尾（补完这一擦） ─────────────────────────────

    private fun scheduleIdleCheck() {
        handler?.removeCallbacks(idleCheck)
        handler?.postDelayed(idleCheck, RasterGlCore.SNAP_DELAY_MS)
    }

    private val idleCheck = Runnable {
        if (runningKey == null || aodFrozen || homeRunning) return@Runnable
        // 用户关掉「停顿时就近归位」⇒ 就停在两张之间，不补这一擦（2026-11-04）。
        if (!settleOnIdle) return@Runnable
        if (SystemClock.elapsedRealtime() - lastMotionAt < RasterGlCore.SNAP_DELAY_MS) return@Runnable
        val f = fValue()
        val idx = f.toInt()
        if (idx >= images.size - 1) return@Runnable
        val frac = f - idx
        if (frac < 0.02f || frac > 0.98f) return@Runnable
        // 就近：过半就擦完，不到一半就退回去。
        val target = if (frac >= 0.5f) {
            (idx + 1).toFloat()
        } else {
            idx.toFloat()
        }
        // 图号 → 累计角：开镜像要带符号（两侧共用同一序列），关镜像由 pos−base 决定方向。
        startSnap(
            RasterGlCore.panOf(
                target, images.size, baseIndex, panMaxRad,
                if (pan >= 0f) 1f else -1f,
            ),
        )
    }

    private fun startSnap(targetPan: Float) {
        snapping = true
        snapFrom = pan
        snapTo = targetPan
        snapStartAt = SystemClock.elapsedRealtime()
        handler?.post(snapTick)
        HookRuntime.log("RASTER 收尾：${"%.3f".format(snapFrom)} → ${"%.3f".format(snapTo)} rad")
    }

    private val snapTick = object : Runnable {
        override fun run() {
            if (!snapping) return
            val t = ((SystemClock.elapsedRealtime() - snapStartAt).toFloat() / RasterGlCore.SNAP_MS)
                .coerceIn(0f, 1f)
            // ease-out cubic：收尾要"停得住"，不能匀速撞线。
            val u = 1f - t
            val e = 1f - u * u * u
            pan = snapFrom + (snapTo - snapFrom) * e
            dirty = true
            renderIfNeeded()
            if (t >= 1f) {
                pan = snapTo
                snapping = false
                dirty = true
                renderIfNeeded(force = true)
            } else {
                handler?.postDelayed(this, 16)
            }
        }
    }

    private fun cancelSnap() {
        if (!snapping) return
        snapping = false
        handler?.removeCallbacks(snapTick)
    }

    // ───────────────────────────── 基点重置 ─────────────────────────────

    /**
     * 「擦回归位点」：AOD 与锁屏一致 / 解锁回锁屏时用（用户 2026-11-04）。
     *
     * 方向取**恢复后第一个运动方向**（`onYaw` 里等），超时用上一次的方向；
     * 跨多张也只擦**一次**（把当前这张整体擦到归位点），否则从第 16 张回第 8 张要擦八遍。
     *
     * 2026-11-13：目标从固定的第 0 张改成 [baseIndex]（开镜像时仍是第 0 张）。
     */
    private fun armHomeWipe() {
        if (images.size < 2) {
            pan = 0f
            dirty = true
            renderIfNeeded(force = true)
            return
        }
        homeArmed = true
        homeArmRun?.let { handler?.removeCallbacks(it) }
        val r = Runnable {
            if (homeArmed && !homeRunning) startHomeWipe(lastMoveDir)
        }
        homeArmRun = r
        handler?.postDelayed(r, RasterGlCore.HOME_WAIT_MS)
        HookRuntime.log("RASTER 已待命：等恢复后的第一个运动方向再擦回归位点")
    }

    private fun startHomeWipe(dir: Float) {
        homeArmed = false
        homeArmRun?.let { handler?.removeCallbacks(it) }
        homeArmRun = null
        val f = fValue()
        homeFrom = f.roundToInt().coerceIn(0, images.size - 1)
        // 已经在归位点上（关镜像时是中点，不是第 0 张）⇒ 不用擦。
        if (homeFrom == baseIndex && abs(f - baseIndex) < 0.5f) {
            pan = 0f
            dirty = true
            renderIfNeeded(force = true)
            return
        }
        homeDir = dir
        homeRunning = true
        homeProg = 0f
        homeStartAt = SystemClock.elapsedRealtime()
        HookRuntime.log(
            "RASTER 擦回归位点：从 #$homeFrom 到 #$baseIndex，" +
                "方向=${if (dir > 0) "右→左" else "左→右"}",
        )
        handler?.post(homeTick)
    }

    private val homeTick = object : Runnable {
        override fun run() {
            if (!homeRunning) return
            val t = ((SystemClock.elapsedRealtime() - homeStartAt).toFloat() / RasterGlCore.HOME_WIPE_MS)
                .coerceIn(0f, 1f)
            val u = 1f - t
            homeProg = 1f - u * u * u
            dirty = true
            renderIfNeeded()
            if (t >= 1f) {
                homeRunning = false
                homeProg = 0f
                pan = 0f
                // 下一帧重新取时间基准，避免拿一个巨大的 dt 去积分。
                lastGyroAt = 0L
                gyroRate = 0f
                dirty = true
                renderIfNeeded(force = true)
                HookRuntime.log("RASTER 已回到归位点（第 ${baseIndex + 1} 张）")
            } else {
                handler?.postDelayed(this, 16)
            }
        }
    }

    private fun cancelHome() {
        homeArmed = false
        homeRunning = false
        homeProg = 0f
        homeArmRun?.let { handler?.removeCallbacks(it) }
        homeArmRun = null
        handler?.removeCallbacks(homeTick)
    }

    /** 立刻重设基点（灭屏 / 进入自定义 AOD）：**无过渡**。 */
    private fun resetNow(reason: String) {
        // 灭屏路径可能在解锁退场途中到达（transitionFrozen 还开着）⇒ 先解冻，
        // 否则下面这帧会被 renderIfNeeded 的冻结闸挡掉，基点重置不生效。
        unfreezeTransition()
        cancelSnap()
        cancelHome()
        pan = 0f
        lastGyroAt = 0L
        gyroRate = 0f
        dirty = true
        renderIfNeeded(force = true)
        HookRuntime.log("RASTER 基点重设（$reason）")
    }

    /**
     * 「过渡效果 / 停顿时就近归位」**运行中热更新**（2026-11-07）。
     *
     * 由 `HookEntry` 的属性轮询在这两项变化时调用。它们都是纯渲染参数：不换图、
     * 不拆渲染器、不重载纹理 ⇒ 只改字段 + 补一帧即可。按用户要求，改完**立刻硬切
     * 归位一次**（此刻画面在模块手里，跳变可接受）。
     *
     * ⚠️ 角度 `PROP_PAN_DEG` 故意不在这里读：分母变了会让 `t = pan/panMaxRad` 跳图，
     * 它维持「下一次替换（重启渲染器）」才生效。
     */
    internal fun applyRealtime(newStyle: Int, newSettle: Boolean) {
        handler?.post {
            if (runningKey == null) return@post
            if (newStyle == style && newSettle == settleOnIdle) return@post
            style = newStyle.coerceIn(0, RasterGlCore.STYLE_FINE)
            settleOnIdle = newSettle
            HookRuntime.log(
                "RASTER 参数热更新：过渡效果=${styleLabel()}" +
                    " 停顿时就近归位=${if (settleOnIdle) 1 else 0}",
            )
            resetNow("过渡效果/停顿归位实时更新")
        }
    }

    // ───────────────────────────── 灭屏 / AOD ─────────────────────────────

    private fun watchScreen(ctx: Context) {
        if (screenReceiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                when (i?.action) {
                    Intent.ACTION_SCREEN_OFF -> onScreenOff()
                    // 灭亮屏后系统会停掉传感器，必须重新注册（空间壁纸踩过同一个坑）。
                    Intent.ACTION_SCREEN_ON -> handler?.post {
                        // 诊断（2026-11-07）：亮屏这一刻的压暗值 / 冻结状态是关键证据。
                        HookRuntime.log(
                            "RASTER 亮屏兜底 dim=${"%.2f".format(dim)} " +
                                "frozen=$aodFrozen transFrozen=$transitionFrozen",
                        )
                        // 灭屏那一帧置的冻结必须在这里解开 —— 没有 AOD 的机型不会走 onExitAod。
                        cancelAodHoming()
                        aodFrozen = false
                        unfreezeTransition()
                        reregisterSensor(c ?: ctx)
                        // 2026-12-06（上游 1102020）：亮屏再补一次「恢复驱动」。
                        // `reregisterSensor` 会被 `fgPaused` 挡掉，闸门自身在「直接进桌面」时
                        // 又不产生状态变化 ⇒ 必须主动兜（幂等，非 fgPaused 直接早退）。
                        resumeDrive("亮屏")
                        // 灭屏期间不 swap，画面停在旧帧 ⇒ 亮屏后强制补一帧。
                        forceDraw()
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        runCatching {
            // 33+ 必须带 flag（与 SpatialRenderer 同一写法），否则部分 ROM 上注册直接抛异常。
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                ctx.registerReceiver(r, filter)
            }
            screenReceiver = r
        }.onFailure { HookRuntime.log("RASTER 注册灭亮屏广播失败：${it.javaClass.simpleName}") }
    }

    private fun reregisterSensor(ctx: Context) {
        if (runningKey == null) return
        runCatching { sensorListener?.let { sensorManager?.unregisterListener(it) } }
        sensorListener = null
        sensorManager = null
        lastGyroAt = 0L
        gyroRate = 0f
        // 前台闸门暂停中：灭亮屏 / AOD 退出这两脚不能把传感器又注册回来。
        if (fgPaused) {
            HookRuntime.log("RASTER 重注册跳过（前台闸门暂停中）")
            return
        }
        startSensor(ctx)
    }

    // ───────────────────────── 前台闸门（2026-12-01） ─────────────────────────

    /** 订阅 [ForegroundGate]（幂等）。 */
    private fun hookForegroundGate() {
        if (gateHooked) return
        gateHooked = true
        ForegroundGate.addListener { zone -> runCatching { onForegroundZone(zone) } }
    }

    private fun onForegroundZone(zone: Int) {
        val scope = runningScope
        if (scope < 0) return
        if (ForegroundGate.drivesScope(scope)) {
            resumeDrive("前台=$zone")
        } else {
            pauseDrive("前台=$zone")
        }
    }

    /** 停驱动：只摘传感器，层与当前那一擦的进度全部保留。 */
    private fun pauseDrive(why: String) {
        val h = handler ?: return
        h.post {
            if (runningKey == null || fgPaused) return@post
            fgPaused = true
            cancelSnap()
            cancelHome()
            lastGyroAt = 0L
            gyroRate = 0f
            if (sensorListener == null) return@post
            runCatching { sensorListener?.let { sensorManager?.unregisterListener(it) } }
            sensorListener = null
            HookRuntime.log("RASTER 暂停驱动（$why，scope=$runningScope）—— 层保留，传感器已摘")
        }
    }

    /** 恢复驱动：重新注册并补一帧（`lastGyroAt = 0` ⇒ 首帧按默认 dt，不会拿巨大 dt 积分）。 */
    private fun resumeDrive(why: String, retries: Int = DRIVE_RETRIES) {
        val h = handler ?: return
        h.post { resumeDriveLocked(h, why, retries, 0) }
    }

    /**
     * 恢复驱动的重试体（2026-12-06 / 上游 1102019 + 1102020）。
     *
     * 原来在 `screenOn()` 为 false 时**一次性放弃**，两个真机 bug 都出在这里：
     * ① 「应用前台 → AOD → 锁屏后传感器仍冻结」：从应用灭屏时 `fgPaused=true`，
     *    `onExitAod` 的 `reregisterSensor` 被 `fgPaused` 跳过，唯一补救是本函数，
     *    而它那一刻 `screenOn()` 还是 false ⇒ `fgPaused` 永远 true。
     * ② 「关闭 AOD + 黑屏 >10s + 直接进桌面」：这条路径不走 `onExitAod`，只剩亮屏广播，
     *    而广播里的 `reregisterSensor` 同样被 `fgPaused` 挡住 ⇒ 传感器再也不注册。
     *
     * 改成 300ms × 10 次重试（幂等：非 `fgPaused` 直接早退）。
     */
    private fun resumeDriveLocked(h: Handler, why: String, retries: Int, attempt: Int) {
        if (runningKey == null || !fgPaused) return
        if (!ForegroundGate.screenOn()) {
            if (attempt < retries) {
                h.postDelayed({ resumeDriveLocked(h, why, retries, attempt + 1) }, DRIVE_RETRY_MS)
            } else {
                HookRuntime.log("RASTER 恢复驱动跳过（灭屏，交给亮屏广播）")
            }
            return
        }
        val ctx = appCtx ?: HookRuntime.appContext() ?: return
        fgPaused = false
        if (sensorListener == null) startSensor(ctx)
        forceDraw()
        HookRuntime.log("RASTER 恢复驱动（$why，scope=$runningScope）")
    }

    /**
     * 灭屏：延 700ms 再决定要不要"立刻重设"。
     *
     * 因为灭屏后可能马上进 AOD —— 全屏 AOD 要**留到退出时带过渡擦回**，不能在这里就归零。
     * 自定义 AOD / 没有 AOD 的情况，700ms 内收不到 AOD 回调 ⇒ 走"立刻重设"。
     */
    private fun onScreenOff() {
        handler?.post {
            if (runningKey == null) return@post
            // **灭屏这一刻就要把锁屏份抬起来**（v1.20.6）：锁屏/AOD 马上就会出现，
            // 而复位入口还被 800ms 淡出锁存挡着 ⇒ 那段时间锁屏露的是系统原壁纸
            // （真机日志实测 387ms）。这里旁路锁存先抬 alpha；**不补帧**（灭屏时
            // 任何 swap 都可能阻塞），内容仍是最后那一帧锁屏画面，AOD 进入时会重画。
            raiseLockedNow("灭屏", draw = false)
            aodFrozen = true
            resetRun?.let { handler?.removeCallbacks(it) }
            val r = Runnable {
                if (!fullAod) resetNow("灭屏")
            }
            resetRun = r
            handler?.postDelayed(r, 700L)
        }
    }

    /**
     * 进入 AOD。`black` 是系统给的目标压暗值：
     * * **1.0** = 自定义 AOD ⇒ 立刻重设基点（无过渡，屏已全黑）；
     * * **0.5** = 与锁屏一致的全屏 AOD ⇒ **先归位（750ms）再冻结**（2026-11-06 用户要求）。
     *
     * 全屏 AOD 的归位**不受「停顿时就近归位」开关影响**：那个开关管的是"停在两张之间"，
     * 这里必须回到**归位点**（开镜像 = 第 1 张，关镜像 = 中点）—— 与退出 AOD 后的基准一致，
     * 否则 AOD 里就停在半擦状态。
     */
    fun onEnterAod(black: Float) {
        handler?.post {
            if (runningKey == null) return@post
            aodActive = true
            // 进 AOD 只画锁屏份（桌面 leash 不可见），把解锁镜像关掉
            mirrorToDesk = false
            val h = handler ?: return@post
            val target = 1f - black.coerceIn(0f, 1f)
            animateDim(h, target)
            // 诊断（2026-11-07）：自定义 AOD 下 black=1.0 ⇒ dim=0（全黑），最容易暴露「不恢复」。
            HookRuntime.log(
                "RASTER AOD 进入 black=${"%.2f".format(black)} dim→${"%.2f".format(target)} " +
                    "frozen=$aodFrozen transFrozen=$transitionFrozen",
            )
            // **AOD 第一帧就要可见**（v1.20.5）：进 AOD 可能紧跟在一次解锁淡出之后
            // （解锁 → 立刻按电源），此时 alpha 还停在 0、800ms 锁存又把复位压到 ~817ms 后
            // ⇒ 那 817ms 里 AOD 露的是系统原壁纸。这里旁路锁存直接抬，窗口归零。
            raiseLockedNow("进入 AOD")
            // 景深主体同步淡出（它在窗口里，AOD 时不该留在屏上）。
            runCatching { subjectEnterAod() }
            if (black >= 0.99f) {
                fullAod = false
                resetRun?.let { handler?.removeCallbacks(it) }
                resetRun = null
                cancelAodHoming()
                aodFrozen = true
                resetNow("进入自定义 AOD")
            } else {
                fullAod = true
                resetRun?.let { handler?.removeCallbacks(it) }
                resetRun = null
                // 归位期间必须能画 ⇒ 先解冻，归位 tick 落地时才置 true。
                aodFrozen = false
                startAodHoming()
            }
            dirty = true
            renderIfNeeded(force = true)
        }
    }

    /**
     * AOD 归位：用 handler 节拍把 `pan` 抹回 0（= 归位点那张），**不依赖陀螺仪**
     * （灭屏时系统会停掉这个非 wake-up 传感器 —— 空间壁纸 2026-10-29 实证）。
     *
     * 曲线与 `SpatialRenderer.startAodHomingLocked` 逐字一致：ease-out quartic / 750ms。
     * 归位**落地后才冻结**，期间保持重绘。
     */
    private fun startAodHoming() {
        // **幂等早退**：AOD 期间系统会反复调 `doWallpaperBlackAnim`（真机日志：0.1~1.8s 一次），
        // 每次重开 750ms 动画会让归位永远走不到终点。已经在跑就不再重启。
        if (aodHomeTick != null) return
        // 已经在归位点：不用动画，直接冻结。
        if (abs(pan) < 1e-4f) {
            pan = 0f
            aodFrozen = true
            HookRuntime.log("RASTER AOD 归位：本来就在归位点 ⇒ 直接冻结")
            return
        }
        // 归位的目标就是归位点 ⇒ 正在跑的收尾 / 擦回都作废，否则会和归位抢 pan。
        cancelSnap()
        cancelHome()
        val from = pan
        val t0 = SystemClock.elapsedRealtime()
        val gen = ++aodHomeGen
        val tick = object : Runnable {
            override fun run() {
                // 已被取消 / 被新一次归位顶掉 ⇒ 立刻退出，**绝不写 aodFrozen**。
                if (gen != aodHomeGen) return
                if (runningKey == null) {
                    aodHomeTick = null
                    return
                }
                val t = ((SystemClock.elapsedRealtime() - t0).toFloat() / AOD_HOME_MS)
                    .coerceIn(0f, 1f)
                val u = 1f - t
                val u2 = u * u
                val eased = 1f - u2 * u2
                pan = from * (1f - eased)
                dirty = true
                renderIfNeeded(force = true)
                if (t >= 1f) {
                    pan = 0f
                    lastGyroAt = 0L
                    gyroRate = 0f
                    aodFrozen = true
                    aodHomeTick = null
                    HookRuntime.log("RASTER AOD 归位完成 → 冻结（不再响应传感器）")
                    return
                }
                handler?.postDelayed(this, 16L)
            }
        }
        aodHomeTick = tick
        handler?.post(tick)
        HookRuntime.log("RASTER AOD 归位：${"%.3f".format(from)} → 0 rad（${AOD_HOME_MS}ms）")
    }

    private fun cancelAodHoming() {
        aodHomeGen++
        aodHomeTick?.let { handler?.removeCallbacks(it) }
        aodHomeTick = null
    }

    /**
     * 退出 AOD（回锁屏）：解冻 + 压暗复位 + **重注册传感器** + 补一帧。
     *
     * **不再「带过渡擦回归位点」**（2026-11-06）：进入 AOD 时已经归位到归位点，
     * 这里再 `armHomeWipe()` 会挂一个"等第一个运动方向"的待命，把退出后的**第一次转头吞掉**。
     */
    fun onExitAod() {
        handler?.post {
            if (runningKey == null) return@post
            aodActive = false
            // 归位没跑完就退出 ⇒ 作废，别让它的 tick 落地又把自己冻回去。
            cancelAodHoming()
            aodFrozen = false
            unfreezeTransition()
            val h = handler ?: return@post
            animateDim(h, 1f)
            // 诊断（2026-11-07）：确认退出回调真的到过、以及当时的冻结状态。
            HookRuntime.log(
                "RASTER AOD 退出 dim→1.00 frozen=$aodFrozen " +
                    "transFrozen=$transitionFrozen",
            )
            // 景深主体淡回 1（幂等兜底，与空间壁纸同一处）。
            runCatching { subjectExitAod() }
            lastGyroAt = 0L
            gyroRate = 0f
            // 灭屏时系统会停掉这个非 wake-up 传感器，不重注册就一直静止（空间壁纸 2026-10-29 实证）。
            appCtx?.let { reregisterSensor(it) }
            // **回锁屏必须可见**（v1.20.5）：自定义 AOD 全程黑屏，进 AOD 时若是停在淡出的 0 上
            // （锁存没落地 / 压根没有 raise 来过）根本看不出来，退出时也没人再抬 ⇒ 锁屏缺图。
            // 放在 forceDraw 之前：写完 alpha 再补帧，一帧到位。
            raiseLockedNow("退出 AOD")
            forceDraw()
            // 2026-12-06（上游 1102019）：退出 AOD 末尾补一次「恢复驱动」兜底 ——
            // 从应用灭屏时 `fgPaused=true`，上面的 `reregisterSensor` 会被跳过。
            resumeDrive("退出AOD")
            fullAod = false
        }
    }

    // ───────────────────────────── 解锁淡出 / 复位 ─────────────────────────────
    //
    // 四个必须同时成立的点（缺一条就是一个真机 bug，空间壁纸逐条踩过）：
    // 1. **共用 leash 不淡**：桌面复用它，淡到 0 = 桌面图消失（光栅 2026-11-04 的根因）；
    // 2. **灭屏触发的 showing→false 不淡**：那时所有 surface 不可见，swap 必阻塞；
    // 3. **淡出中被打断 ⇒ 只登记不复位**：否则 alpha 冻在 0.6，既不再降也不复位；
    // 4. **淡出落地后 800ms 锁存**：解锁动画期间的复位噪声会让图闪回来。

    /**
     * 解锁退场：启动 alpha 渐隐（**幂等**：重复调用不会从 1 重开）。
     *
     * 真值优先：`SpatialWallpaperAlpha` 把 miwallpaper 的 `Transaction#setAlpha` 实参
     * 经 `debug.hyperextreme.spatial_wp_alpha`（×1000）桥过来，读得到就跟随；
     * 读不到退回 380ms 线性。结束真值 = `SpatialUnlockFade.isFadingAway()` 落回 false。
     */
    /**
     * **解锁：两份都画、alpha 全程 1**（2026-11-15，照 Alive 的 `mirrorToDesk` 抄，与空间同一套）。
     *
     * 真机硬数据：系统壁纸 buffer 层 alpha 恒为 1，而 `UniversalEngine#h()` 只是**间歇性**
     * 被调用 ⇒ 任何 alpha 淡出都会把系统锁屏壁纸露出来。Alive 的解锁路径 alpha 全程 1、
     * 桌面份每帧都更新，**实证不闪**；这里照抄同样的两条：
     *
     * 1. **alpha 一格不动**；
     * 2. **每帧两份都画**（[mirrorToDesk]）—— 系统切 leash 那一帧桌面份就是最新内容。
     *
     * 收尾只剩「翻显示态 + 停镜像」，判据三选一（`isFadingAway()` 可能恒 null，见 v1.22.112）。
     */
    fun fadeOutOnUnlock() {
        val h = handler ?: return
        h.post {
            if (runningKey == null) return@post
            // **AOD 直接解锁**（不经过锁屏）时系统只走
            // `startKeyguardExitAnimationByInteractiveOrFullAODUnlockAnimation`，
            // **不会**调 `doWallpaperBlackAnim(show=true)` ⇒ `onExitAod()` 不执行 ⇒
            // `dim` 停在 AOD 的 0.5。必须在这里无条件复位（2026-11-05 真机问题二）。
            // 放在所有分支之前：仅桌面档、共用 leash、镜像都要复位。
            val hadDim = dim < 0.999f
            if (hadDim) {
                dim = 1f
                dirty = true
                HookRuntime.log("RASTER 解锁：压暗复位 1.0（AOD 直接解锁不经过 onExitAod）")
            }
            // 冻结同样要解：AOD 里 aodFrozen=true，这条路径上没有 onExitAod 帮它解。
            // 两个标志都要清：aodFrozen 拦的是绘制，transitionFrozen 拦的是采样/重绘。
            // AOD 归位 tick 也必须作废 —— 否则它落地后会把 aodFrozen 又写成 true。
            cancelAodHoming()
            // **AOD 直接解锁不经过 `onExitAod()`** ⇒ 标志必须在这里清（v1.20.5），
            // 否则残留 true 会让下一次回锁屏的复位只抬 GL 份、主体永远不显。
            aodActive = false
            aodFrozen = false
            unfreezeTransition()
            if (lockScs.isEmpty()) {
                // 仅桌面档（没有锁屏份）：不需要镜像。解锁后这份该显示 ⇒ alpha 1.0。
                setDeskOnlyAlpha(1f)
                if (hadDim && screenOn()) forceDraw()
                return@post
            }
            // 幂等：三个触发点（退场动画起点 / 锁屏状态跳变 / dismiss 动画）都会到，先到者生效。
            if (fadeTick != null) return@post
            cancelFade()
            // 灭屏触发的 showing→false 不是解锁：那时 swap 必阻塞，会把 GL 线程卡死。
            if (!screenOn()) {
                HookRuntime.log("RASTER 解锁 跳过（灭屏触发，非解锁）")
                return@post
            }
            // **景深主体同步退场**（2026-11-04）：它是窗口内的 View，系统那 200ms 的
            // self-blur ramp 照样糊到它 ⇒ 任何时候都要退（必须在 sharedLeash 之前）。
            runCatching { subjectFadeOutOnUnlock() }
            // **仅锁屏档**（没有任何桌面份）：镜像没有意义 —— 没有第二份可画。
            // 系统那套淡出只作用于 miwallpaper 自己的 Surface，我们是 leash 的兄弟 ⇒
            // 会一直不透明到 leash 消失 = 硬切（用户 2026-11-26 报「进桌面没有过渡、
            // 半秒内硬切」；壁纸相同时那条 leash 就是桌面层，桌面一直显示）。
            // 判据用 **scope**，不是 `mounts` 的形态（2026-11-26 修）：全局档在「壁纸相同 + 未开景深」
            // 时会被共用 leash 降级成只剩锁屏份，用形态判断会误伤它的桌面份。
            if (runningScope == MaskPrefs.SPATIAL_SCOPE_LOCK) {
                showingDesktop = true
                mirrorToDesk = false
                // 解锁后不需要「应用时隐过」这条复位了（2026-11-26），避免标记残留。
                lockHiddenForDesktop = false
                HookRuntime.log(
                    "RASTER 解锁：仅锁屏档 → " + UNLOCK_FADE_MS +
                        "ms 淡出锁屏份（无桌面份可镜像）",
                )
                fadeOutLockedForUnlock()
                return@post
            }
            // **共用一条 leash ⇒ 不动任何东西**：它解锁后还要当桌面壁纸用。
            if (sharedLeash) {
                HookRuntime.log("RASTER 解锁 跳过（共用一条 leash，交给系统连续过渡）")
                if (hadDim && screenOn()) forceDraw()
                return@post
            }
            // ── 镜像：两份都画、alpha 一格不动 ────────────────────────────────
            mirrorToDesk = true
            forceDraw()
            val started = SystemClock.elapsedRealtime()
            // 见过 `mMiKeyguardFadingAway == true` 才认后面的 false 是"动画结束"
            // （启动瞬间它可能还是初始的 false，会被误判成"立刻结束"）
            var sawFading = false
            val r = object : Runnable {
                override fun run() {
                    if (runningKey == null) {
                        fadeTick = null
                        mirrorToDesk = false
                        return
                    }
                    val elapsed = SystemClock.elapsedRealtime() - started
                    val fading = SpatialUnlockFade.isFadingAway()
                    if (fading == true) sawFading = true
                    // 主判据 = 系统锁屏态（`isFadingAway()` 的 `stateRef` 重启后可能恒 null）
                    val unlocked = elapsed >= 300L && queryKeyguardLocked(null) == false
                    val switched = (sawFading && fading == false) || unlocked ||
                        elapsed >= FADE_MS + 600L
                    if (switched) {
                        fadeTick = null
                        fadeDoneAt = SystemClock.elapsedRealtime()
                        val locked = queryKeyguardLocked(null)
                        showingDesktop = locked?.let { !it } ?: true
                        mirrorToDesk = false
                        unfreezeTransition()
                        // 切过去补一帧：桌面份立刻换成"桌面成像"。
                        // ⚠️ 这一帧可能出现「位置/缩放小跳」，真机看明显不明显再决定要不要过渡。
                        forceDraw()
                        HookRuntime.log(
                            "RASTER 解锁镜像结束（实测 ${elapsed}ms，alpha 全程 1、两份都画）",
                        )
                    } else {
                        h.postDelayed(this, 16)
                    }
                }
            }
            fadeTick = r
            h.post(r)
        }
    }

    /**
     * 回锁屏 / 重新亮屏：把 alpha 复位到 1。
     *
     * 三道闸（与 `SpatialRenderer.requestRaiseLocked` 逐条一致）：
     * 1. 淡出进行中 ⇒ **挂起，绝不打断**（打断会让 alpha 冻在半路 = 半透明的图闪回来）；
     * 2. 淡出落地后 [FADE_LATCH_MS] 内 ⇒ 挂起（覆盖整段解锁动画）；
     * 3. 放行时用**系统真实锁屏态**校正 [showingDesktop] —— 亮屏兜底入口在桌面态也会被调到。
     */
    fun resetAlpha() {
        val h = handler ?: return
        h.post { requestRaiseLocked(h) }
    }

    private fun requestRaiseLocked(h: Handler) {
        if (runningKey == null) return
        // 回锁屏复位：先掐掉仅锁屏档的解锁淡出（2026-11-26），否则它会继续把 alpha 拉回 0。
        cancelUnlockFade()
        // **应用时隐过锁屏份 ⇒ 这一次绕过所有闸抬回**（2026-11-26）：那一下是 `applyAlphaTo(0f)`
        // 硬设、没有 `fadeDoneAt`，正常路径可能被灭屏闸/幂等挡掉 ⇒ 背景停在 0、只剩主体。
        if (lockHiddenForDesktop) {
            fadeDoneAt = 0L
            pendingRaise = false
            // 强制通道：现场证明 `applyAlphaTo` 会因 `currentAlpha` 脱节而早退（SC 停在 0）。
            forceSetAlpha(lockScs, 1f)
            subjectResetAlpha()
            // ⚠️ **灭屏态不能消耗标记**（2026-11-26 真机）：那时 `forceDraw` 会阻塞，只能抬 alpha；
            // 若这里就清标记，亮屏进锁屏时 `currentAlpha` 已是 1 ⇒ 正常路径不补帧
            // ⇒「alpha 1 + 空 buffer」⇒ 只看得见前景主体。
            if (screenOn()) {
                lockHiddenForDesktop = false
                forceDraw()
                HookRuntime.log(
                    "RASTER 复位：应用时隐过锁屏份 → 抬回 1.0 + 补帧" +
                        "（alpha=%.2f scs=${lockScs.size} frozen=$aodFrozen）"
                            .format(currentAlpha),
                )
            } else {
                HookRuntime.log("RASTER 复位：灭屏态只抬 alpha，标记保留、补帧等亮屏")
            }
            return
        }
        // **AOD 里没有「锁屏界面」**（v1.20.5，2026-11-07）：这里同时是「锁存泵 ~817ms 落地」
        // 和「亮屏兜底」的必经之路。AOD 期间到达的复位只允许抬 GL 份（AOD 显示的就是它），
        // **绝不能碰景深主体** —— 主体由 `RasterOverlay.onEnterAod()` 淡到 0，被这里一拉就
        // 留在 AOD 上了（真机 bug）。主体恢复交给 `onExitAod()` / 解锁那条路。
        if (aodActive) {
            raiseLockedNow("AOD 中收到复位")
            return
        }
        // **灭屏态完全不该受锁存约束**（v1.20.7）：锁存是给「解锁动画期间的复位噪声」用的，
        // 而灭屏 / 进 AOD 时屏幕已经不交互，不可能还在解锁 —— 这时还把复位拖着，屏一亮
        // 就是系统原壁纸（真机：AOD 首帧 1~2 帧的"极快闪一下"）。draw=false：灭屏 swap 会阻塞。
        if (!screenOn()) {
            raiseLockedNow("灭屏态复位", draw = false)
            return
        }
        // 闸 1：淡出还在跑 —— 只登记，让它自己跑完（打断会让 alpha 冻在半路）。
        if (fadeTick != null) {
            pendingRaise = true
            scheduleRaisePump(h, FADE_MS.toLong() + 32)
            return
        }
        val now = SystemClock.elapsedRealtime()
        val sinceFade = if (fadeDoneAt > 0L) now - fadeDoneAt else Long.MAX_VALUE
        // 闸 2：锁存窗口
        if (sinceFade < FADE_LATCH_MS) {
            pendingRaise = true
            scheduleRaisePump(h, FADE_LATCH_MS - sinceFade + 16)
            return
        }
        // 全部通过 ⇒ 放行
        pendingRaise = false
        raiseScheduled = false
        fadeDoneAt = 0L          // 锁存只对"最近一次淡出"有效，复位成功即作废
        // **显示态校正**：不能无条件设成"锁屏" —— `resetAlpha()` 还有一个"亮屏兜底"入口，
        // 它在**桌面态**也可能被调到；无条件切回锁屏会让 activeMountIsLocked() 立刻去写
        // 不可见的锁屏 leash（会阻塞）。
        val lockedNow = queryKeyguardLocked(null)
        showingDesktop = if (lockedNow != null) !lockedNow else false
        // **景深主体复位**（2026-11-04）：必须无条件调 —— GL 那份 alpha 可能本来就是 1，
        // 而主体已被上一次解锁淡到 0（那样回锁屏就永远没有前景主体）。
        runCatching { subjectResetAlpha() }
        // 仅桌面档：回锁屏要把挂在共用 leash 上的桌面份隐掉。
        setDeskOnlyAlpha(if (showingDesktop) 1f else 0f)
        val scs = lockScs
        if (scs.isEmpty()) return
        if (currentAlpha < 0.99f) {
            val ext = readSystemWallpaperAlpha()
            HookRuntime.log(
                "RASTER 复位 alpha 放行（距淡出 ${sinceFade.coerceAtMost(99999)}ms，" +
                    "ext=${ext?.let { (it * 1000).toInt() } ?: -1}‰）",
            )
            applyAlphaTo(scs, 1f)
            // 复位只写了 alpha，内容还是淡出前那一帧 ⇒ 必须重画（否则锁屏静止时永远是旧图）。
            forceDraw()
        } else if (!showingDesktop && screenOn()) {
            // **alpha 本来就是 1 也要补一帧**（2026-11-26）：应用时隐过、灭屏那趟只抬了 alpha，
            // buffer 可能还是空的。只在锁屏态补（桌面态对不可见的锁屏 leash swap 会阻塞）。
            forceDraw()
        }
    }

    /**
     * **立刻把锁屏份抬到 1，旁路淡出锁存**（v1.20.5，2026-11-07）。
     *
     * 锁存（[FADE_LATCH_MS]）是「解锁动画期间别闪回」的时间闸 —— 它只在**解锁**语境里成立。
     * AOD 不是解锁，它要的是**当帧可见**：真机日志实测，解锁淡出落地 540ms 后锁屏出现触发复位，
     * 被闸挡下 ⇒ 泵到 817ms 才放行，而那时早已进了 AOD（`RASTER AOD 进入` 之后 260ms）——
     * 屏上先露系统原壁纸、再"恢复我们的层"，就是这 817ms。
     *
     * **只碰 GL 锁屏份，绝不碰景深主体**（主体在 AOD 里必须保持 0，由 [RasterOverlay] 自己管）。
     *
     * 同时清掉 pending 与锁存：这次抬升已经达成了复位的全部目的，泵不必再补一发。
     */
    private fun raiseLockedNow(reason: String, draw: Boolean = true) {
        // 正在跑淡出就先掐掉：它的 tick 每 16ms 用**自己记的** lastA 覆写 alpha，
        // 不掐的话我们抬到 1 会被下一帧拉回去（AOD 里 = 继续露系统壁纸）。
        cancelFade()
        // 仅锁屏档的解锁淡出是另一条通道，同样要掐（2026-11-26）。
        cancelUnlockFade()
        // 淡出是在 `fadeOutOnUnlock` 里 `freezeTransition()` 开的、跑完才解 —— 半路掐掉就
        // 永远停着，接下来 2s 的所有重绘都被闸掉（屏上停在旧帧）。必须在这里解（v1.20.6）。
        unfreezeTransition()
        fadeDoneAt = 0L
        pendingRaise = false
        raiseScheduled = false
        // 灭屏 / AOD / AOD 中复位，此刻都在**锁屏侧**：桌面份不该再画（也保证下面补帧落到锁屏 SC）。
        showingDesktop = false
        val scs = lockScs
        if (scs.isEmpty()) return
        if (currentAlpha >= 0.99f) return
        // **先补帧、再抬 alpha**：反过来的话 SF 会拿「新 alpha + 上一帧（旧亮度）」合成一帧，
        // 肉眼就是"极快的闪一下"（v1.20.6）。灭屏路径 `draw=false`：那时 swap 可能阻塞。
        if (draw) {
            dirty = true
            renderIfNeeded(force = true)
        }
        HookRuntime.log("RASTER 抬 alpha（$reason：${"%.2f".format(currentAlpha)} → 1.00）")
        applyAlphaTo(scs, 1f)
    }

    /** 排一次补发（**防重复 post**：同一个 pending 只排一次）。 */
    private fun scheduleRaisePump(h: Handler, delayMs: Long) {
        if (raiseScheduled) return
        raiseScheduled = true
        h.postDelayed({ pumpRaiseLocked(h) }, delayMs.coerceAtLeast(16L))
    }

    /** 补发泵：条件还不满足就再排一次，直到 [requestRaiseLocked] 真的放行。 */
    private fun pumpRaiseLocked(h: Handler) {
        raiseScheduled = false
        if (!pendingRaise) return
        requestRaiseLocked(h)
    }

    private fun cancelFade() {
        fadeTick?.let { handler?.removeCallbacks(it) }
        fadeTick = null
    }

    /** 锁屏组的所有 SC（淡出 / 复位只作用于它们；桌面档没有这一份 ⇒ 自动失效）。 */
    private val lockScs: List<android.view.SurfaceControl>
        get() = mounts.filter { it.locked }.map { it.sc }

    /** miwallpaper 的真实壁纸 alpha（0..1）；属性没写 / 非法返回 null。 */
    private fun readSystemWallpaperAlpha(): Float? {
        val raw = HookRuntime.systemProperty(SpatialWallpaperAlpha.PROP_ALPHA).trim()
        if (raw.isEmpty()) return null
        val v = raw.toIntOrNull() ?: return null
        if (v < 0 || v > 1000) return null
        return v / 1000f
    }

    /**
     * **密码页连续模糊**（2026-11-04，与 `SpatialRenderer.onKeyguardBlurArgs` 同一处口径）。
     *
     * 光栅与空间壁纸在系统侧是同一个处境：都挂在壁纸 leash 上、都是 miwallpaper 那两个
     * Surface 的兄弟层。`doBlurAndDim` 里两条路由系统景深开关决定：
     * * **景深开** ⇒ `setWallpaperSyncBlur` 是**窗口级**（糊窗口背后的全部）＋
     *   `applyDepthMiBlurEffect` 糊前景层 ⇒ 我们的图跟着糊，什么都不用做；
     * * **景深关** ⇒ 改走 `updateKeyguardWallpaperRatio` —— miwallpaper 只糊**它自己那个**
     *   BBQ 子层，我们是兄弟层 ⇒ **完全没被糊**（上滑进密码页时图还清清楚楚）。
     *
     * 所以直接复用空间壁纸那份"替系统补调"（两个 `public static`，与画什么无关）。
     * 只在「景深关 + 不在解锁退场」时调 —— 景深开时系统自己会调，重复调用 = 双重模糊。
     */
    fun onKeyguardBlurArgs(
        args: List<Any?>,
        depthEffect: Boolean?,
        fgLayer: android.view.View?,
    ) {
        if (runningKey == null) return
        val ratio = (args.getOrNull(0) as? Float) ?: return
        // 解锁退场那段 ratio 是 dismiss 模糊，不是"密码页连续模糊"；此时我们正在淡出，
        // 再糊一遍纯属浪费（空间壁纸 2026-10-30 的结论）。
        if (SpatialUnlockFade.isFadingAway() == true) return
        if (depthEffect != false || fgLayer == null) return
        SpatialRenderer.applySystemBlur(ratio, fgLayer)
    }

    /** 反射缓存：`SurfaceControl.Transaction#setAlpha` / `apply`。 */
    private val txAlpha by lazy {
        runCatching {
            val c = Class.forName(
                "android.view.SurfaceControl\$Transaction", false, javaClass.classLoader,
            )
            Triple(
                c,
                c.getMethod(
                    "setAlpha", android.view.SurfaceControl::class.java, Float::class.javaPrimitiveType,
                ),
                c.getMethod("apply"),
            )
        }.getOrNull()
    }

    /**
     * 把**一组** SC 的 alpha 一起设成 [target]（桌面份永远不在里面）。
     *
     * 锁存窗口内的 raise 在这里也会被拦 —— 不只 `resetAlpha` 一条路能到这儿。
     * 挡下的请求记 pending 并**自己调度补发**，否则万一这次是唯一的 raise，就永久停在 0。
     */
    private fun applyAlphaTo(scs: List<android.view.SurfaceControl>, target: Float) {
        if (scs.isEmpty()) return
        // **MC 让路统一门**（v1.22.108）：只拦"抬"不拦"降"（同 SpatialRenderer 的口径）
        val target2 = if (musicYielded && target > currentAlpha) currentAlpha else target
        if (target2 > 0.01f && fadeDoneAt > 0L &&
            SystemClock.elapsedRealtime() - fadeDoneAt < FADE_LATCH_MS
        ) {
            pendingRaise = true
            handler?.let { scheduleRaisePump(it, 16L) }
            return
        }
        // 诊断（2026-11-26）：端点值（≈0 / ≈1）必须留痕 —— 现场 SF 里 `he-raster-lock` 的
        // alpha 是 0，而软件 `currentAlpha` 是 1.00，两者脱节。这条日志能区分三种可能：
        // 「没打 ⇒ a == currentAlpha 早退」「打 0→1 但 SF 仍 0 ⇒ sc 是死对象 / 事务没生效」
        // 「打 1→1 ⇒ musicYielded 把目标压回」。只打端点，不刷屏。
        if (target2 == currentAlpha) {
            if ((target2 < 0.01f || target2 > 0.99f) && musicYielded) {
                HookRuntime.log(
                    "RASTER 设 alpha 被 MC 让路压回（目标 %.2f，当前 %.2f）"
                        .format(target2, currentAlpha),
                )
            }
            return
        }
        if (target2 < 0.01f || target2 > 0.99f) {
            HookRuntime.log(
                "RASTER 设 alpha：%.2f → %.2f（scs=${scs.size} musicYielded=$musicYielded）"
                    .format(currentAlpha, target2),
            )
        }
        runCatching {
            // 诊断（2026-11-26）：`txAlpha` 没就绪时原来是**静默 return**，
            // 结果「设 0 没生效 / 抬 1 没生效」都查不出来。必须留痕。
            val t = txAlpha
            if (t == null) {
                HookRuntime.log(
                    "RASTER 设 alpha 跳过：txAlpha 未就绪（目标 " +
                        "%.2f，当前 %.2f）".format(target2, currentAlpha),
                )
                return
            }
            val tx = t.first.getConstructor().newInstance()
            scs.forEach { t.second.invoke(tx, it, target2) }
            t.third.invoke(tx)
            currentAlpha = target2
        }.onFailure {
            HookRuntime.log("RASTER 设 alpha 失败：${it.javaClass.simpleName}: ${it.message}")
        }
    }

    // ─────────────── MC 让路 / 恢复的 0.15s 过渡（2026-11-14 用户定）───────────────

    /** 过渡时长。 */
    private val MUSIC_FADE_MS = 150L

    /**
     * **MC 全屏封面：已让路（锁屏份 alpha=0），但渲染器没停**（v1.22.105 改）。
     *
     * 从前是 `stopInternal`，代价是解锁到桌面那一下没有桌面份 ⇒ 跳系统原壁纸。
     * 现在只淡锁屏组（`applyAlphaTo` 的作用域），桌面组一直是 1.0。
     */
    @Volatile private var musicYielded = false

    /** 正在跑的过渡（中途反向要取消）。 */
    private var musicFadeTick: Runnable? = null

    /**
     * **MC 全屏封面**：150ms 淡出后停渲染器（由 `HookEntry` 的 raster tick 调）。
     *
     * 用户 2026-11-14 定：MC 在锁屏全屏封面时整份关掉我们的层，退出封面再拉起；
     * 关/开都走 150ms 过渡，别硬切。
     */
    fun fadeOutAndStop() {
        ensureHandler().post {
            if (runningKey == null) return@post
            if (musicYielded) return@post
            musicYielded = true
            HookRuntime.log("RASTER MC 全屏封面 → ${MUSIC_FADE_MS}ms 淡掉锁屏份（渲染器不停）")
            fadeAlphaTo(0f, null)
        }
    }

    /** 退出封面：锁屏份淡回（渲染器一直在跑，不用重建）。 */
    fun resumeFromMusic() {
        if (!musicYielded) return
        musicYielded = false
        HookRuntime.log("RASTER MC 封面已撤 → 锁屏份淡回 1.0")
        fadeAlphaTo(1f, null)
    }

    /** 150ms 线性渐变到 [target]，结束后回调。 */
    private fun fadeAlphaTo(target: Float, then: (() -> Unit)?) {
        musicFadeTick?.let { handler?.removeCallbacks(it) }
        musicFadeTick = null
        val from = currentAlpha
        if (abs(from - target) < 0.001f) {
            then?.invoke()
            return
        }
        val t0 = SystemClock.elapsedRealtime()
        val r = object : Runnable {
            override fun run() {
                val p = ((SystemClock.elapsedRealtime() - t0).toFloat() / MUSIC_FADE_MS)
                    .coerceIn(0f, 1f)
                applyAlphaTo(lockScs, from + (target - from) * p)
                if (p < 1f) {
                    handler?.postDelayed(this, 16L)
                } else {
                    musicFadeTick = null
                    then?.invoke()
                }
            }
        }
        musicFadeTick = r
        handler?.post(r)
    }

    /**
     * **仅锁屏档解锁时的淡出**（2026-11-26）。只作用于 [lockScs]，走独立 tick。
     *
     * 镜像双画是给"两份都在"的全局档准备的；只有锁屏份时镜像没有对象，
     * 而系统自己的淡出只作用于 miwallpaper 的 Surface ⇒ 不淡就是硬切。
     */
    private fun fadeOutLockedForUnlock() {
        val h = ensureHandler()
        cancelUnlockFade()
        val from = currentAlpha
        if (from <= 0.001f) return
        val t0 = SystemClock.elapsedRealtime()
        val r = object : Runnable {
            override fun run() {
                val p = ((SystemClock.elapsedRealtime() - t0).toFloat() / UNLOCK_FADE_MS)
                    .coerceIn(0f, 1f)
                applyAlphaTo(lockScs, from * (1f - p))
                if (p < 1f) {
                    h.postDelayed(this, 16L)
                } else {
                    unlockFadeTick = null
                }
            }
        }
        unlockFadeTick = r
        h.post(r)
    }

    /** 掐掉解锁淡出（回锁屏 / AOD 抬 alpha 之前必须调，否则它会把 alpha 又拉回 0）。 */
    private fun cancelUnlockFade() {
        unlockFadeTick?.let { ensureHandler().removeCallbacks(it) }
        unlockFadeTick = null
    }

    /**
     * **强制设 alpha，绕过 [currentAlpha] 幂等**（2026-11-26）。
     *
     * 现场证据：`复位…（alpha=1.00）` 那行出现时**没有**对应的 `设 alpha` 日志，
     * 而 SF 里 `he-raster-lock` 是 `a:0` —— `currentAlpha` 被渲染器重建/多次应用带回 1，
     * SC 实际却停在 0，`applyAlphaTo` 的 `if (target2 == currentAlpha) return` 直接早退，
     * 从此再也抬不回来（「第一次进锁屏只有主体」的根因）。
     *
     * 这条通道不查 `currentAlpha`、也不走 MC 让路门 —— 只给「应用时隐藏 / 进锁屏抬回」
     * 这两个状态切换点用。
     */
    private fun forceSetAlpha(scs: List<android.view.SurfaceControl>, a: Float) {
        if (scs.isEmpty()) return
        runCatching {
            val t = txAlpha ?: return
            val tx = t.first.getConstructor().newInstance()
            scs.forEach { t.second.invoke(tx, it, a) }
            t.third.invoke(tx)
            currentAlpha = a
            HookRuntime.log(
                "RASTER 强制设 alpha：→ %.2f（scs=${scs.size}）".format(a),
            )
        }.onFailure {
            HookRuntime.log("RASTER 强制设 alpha 失败：${it.javaClass.simpleName}: ${it.message}")
        }
    }

    /**
     * **仅桌面档在共用 leash 上的可见性**（2026-11-05，问题一）。
     *
     * 这份层锁屏时也在屏幕上（系统只有一条 leash），所以锁屏必须 alpha 0、桌面 alpha 1。
     *
     * 不复用 [applyAlphaTo]：那是锁屏份的淡出通道，带 `currentAlpha` 与淡出锁存窗口；
     * 这里是一份"不该在锁屏出现"的桌面层，两个状态互斥、没有渐变。
     */
    private fun setDeskOnlyAlpha(target: Float, force: Boolean = false) {
        if (!desktopOnlyShared) return
        val t = target.coerceIn(0f, 1f)
        if (!force && kotlin.math.abs(t - deskOnlyAlpha) < 0.01f) return
        val scs = mounts.filter { !it.locked }.map { it.sc }
        if (scs.isEmpty()) return
        runCatching {
            val tx = txAlpha ?: return
            val obj = tx.first.getConstructor().newInstance()
            scs.forEach { tx.second.invoke(obj, it, t) }
            tx.third.invoke(obj)
            deskOnlyAlpha = t
            HookRuntime.log(
                "RASTER 仅桌面 alpha=${if (t > 0.5f) "1.0（桌面）" else "0.0（锁屏隐藏）"}",
            )
        }.onFailure {
            HookRuntime.log("RASTER 仅桌面 alpha 失败：${it.javaClass.simpleName}: ${it.message}")
        }
    }

    // ───────────────────────────── 绘制 ─────────────────────────────

    private fun requestDraw(force: Boolean = false) {
        dirty = true
        renderIfNeeded(force = force)
    }

    /**
     * 画当前该画的那一组。
     *
     * ⚠️ **不可见的 leash 不消费 buffer ⇒ 对它 `eglSwapBuffers` 会阻塞**（空间壁纸
     * 2026-10-29 实测）。两份都画的话，只要有一条 leash 不在前台，整个 GL 线程就卡死：
     * 用户看到的是「解锁跳过去后画面是静止态，不再跟手」—— 不是内容旧，是**根本不再更新**。
     *
     * 所以：只画当下可见的那一份；切换的那一帧由 [freezeFrameForBoth] / [forceDraw] 补。
     */
    private fun renderIfNeeded(force: Boolean = false) {
        runningKey ?: return
        // 过渡期冻结：任何重绘都会和「切换」抢帧预算（见 transitionFrozen）。
        if (transitionFrozen) {
            if (frozenAt > 0L && SystemClock.elapsedRealtime() - frozenAt > FROZEN_TIMEOUT_MS) {
                unfreezeTransition()
            } else {
                return
            }
        }
        // 死区判据：图片看"图号"，视频看"帧下标"。
        // 视频的 `pan` 是连续的，用帧下标当天平才不会每 0.0001 rad 就重绘一次
        // （重绘 = 每个挂载一次 swapBuffers，代价远高于一次比较）。
        val f = if (videoMode) videoFrameIdx().toFloat() else fValue()
        if (!force && !dirty &&
            abs(f - lastDrawnF) < RasterGlCore.DRAW_EPS &&
            abs(dim - lastDrawnDim) < 1e-4f
        ) {
            return
        }
        dirty = false
        lastDrawnF = f
        lastDrawnDim = dim
        drawAllFrames()
    }

    /**
     * 现在该画哪一份。
     *
     * 只看"有没有桌面份"：共用 leash 时桌面份已被丢弃，只剩锁屏那份（也就是**唯一**那份），
     * 必须永远画它 —— 用 `showingDesktop` 去筛会筛出空组。
     */
    private fun activeMountIsLocked(): Boolean {
        if (mounts.none { !it.locked }) return true
        return !showingDesktop
    }

    /** 画当前组（共用 leash / 单档只有 1 份；全局非共用时也只有 1 份可见）。 */
    private fun drawAllFrames(): Boolean {
        // **解锁镜像**（2026-11-15，照 Alive）：所有挂载目标都画，同一套参数。
        if (mirrorToDesk) {
            val ok = drawEveryMount()
            drawSubjectOnce()
            return ok
        }
        val wantLocked = activeMountIsLocked()
        val group = mounts.filter { it.locked == wantLocked }.ifEmpty { mounts }
        if (group.isEmpty()) return false
        var ok = true
        for (m in group) if (!drawMount(m)) ok = false
        drawSubjectOnce()
        return ok
    }

    /**
     * 视频主体层每帧只画**一次**（不像背景那样"每份挂载各画一遍"）。
     *
     * 它只有一块 SurfaceTexture、只显示在锁屏前景层上；纹理是背景刚解码好的那一份，
     * 所以这里零解码。失败不阻断背景（主体层没了最多是不压时钟）。
     */
    private fun drawSubjectOnce() {
        if (!videoMode) return
        runCatching { drawSubjectToReader() }.onFailure {
            HookRuntime.log("RASTER 视频景深 主体绘制异常：${it.javaClass.simpleName}: ${it.message}")
        }
        restoreMainContext()
    }

    /**
     * **给每一个挂载目标各画一帧**（不做"当前该画哪一份"的筛选）。
     *
     * 两个调用点，理由同一条 —— 要求**所有** SC 的 buffer 里都有内容：
     * * [startInternal] 首帧：否则桌面态启动时桌面份可能一次都不画（没有 buffer ⇒ 不显示）；
     * * [freezeFrameForBoth]（解锁那一刻）：两份必须逐像素一致，切换才不会跳。
     *
     * **逐份容错**：某一份失败不再阻断其余份。
     */
    private fun drawEveryMount(): Boolean {
        var ok = true
        for (m in mounts) if (!drawMount(m)) ok = false
        drawSubjectOnce()
        return ok
    }

    /**
     * **把当前这一帧同时写进所有挂载目标**（淡出开始时调一次）。
     *
     * 两份内容因此**逐像素一致**，切换时 SF 取哪一帧都对 —— 这是「景物不跳」的全部依据。
     * 顺序是「锁屏份 → 桌面份」：万一桌面那份此刻不可见、swap 阻塞，至少锁屏已经写完。
     */
    private fun freezeFrameForBoth(): Long {
        val t0 = SystemClock.elapsedRealtime()
        drawEveryMount()
        val cost = SystemClock.elapsedRealtime() - t0
        if (cost > 60L) {
            HookRuntime.log("RASTER 冻结帧双写耗时 ${cost}ms（桌面份可能被阻塞）")
        }
        return cost
    }

    /**
     * **强制补画一帧**（绕过 `DRAW_EPS` 死区）。
     *
     * 用在四个切换点上，因为切换后要画的是「另一份」，而它停在旧的姿态上：
     * 解锁淡出落地 / 回锁屏复位 / 亮屏 / 退出 AOD。
     */
    private fun forceDraw() {
        if (runningKey == null) return
        val locked = activeMountIsLocked()
        val t0 = SystemClock.elapsedRealtime()
        // **同步**执行：调用方本来就在 handler 线程，再 post 一次只会多一帧延迟。
        drawAllFrames()
        val cost = SystemClock.elapsedRealtime() - t0
        HookRuntime.log(
            "RASTER 切换补帧：画${if (locked) "锁屏" else "桌面"}份 耗时 ${cost}ms" +
                "（锁屏帧 $swapLockFrames / 桌面帧 $swapDeskFrames / 失败 $swapErrors）",
        )
        lastDrawnF = if (videoMode) videoFrameIdx().toFloat() else fValue()
        lastDrawnDim = dim
        dirty = false
    }

    /** 画指定的一份（返回是否成功；失败计入 [swapErrors]）。 */
    private fun drawMount(m: Mount): Boolean {
        // 诊断（2026-11-26）：原来的三个 `?: return false` 是**静默**的，日志里只看到
        // 「切换补帧 耗时 1ms」却不知道为什么。这里留痕（只在缺件时打，不刷屏）。
        val d = display
        val c = context
        val es = m.eglSurface
        if (d == null || c == null || es == null) {
            HookRuntime.log(
                "RASTER 空绘制：display=${d != null} context=${c != null} " +
                    "eglSurface=${es != null}（locked=${m.locked}）",
            )
            return false
        }
        val t0 = SystemClock.elapsedRealtime()
        if (!EGL14.eglMakeCurrent(d, es, es, c)) {
            swapErrors++
            if (!eglErrLogged) {
                eglErrLogged = true
                HookRuntime.log("RASTER eglMakeCurrent 失败（locked=${m.locked}）")
            }
            return false
        }
        drawScene()
        if (EGL14.eglSwapBuffers(d, es)) {
            if (m.locked) swapLockFrames++ else swapDeskFrames++
        } else {
            swapErrors++
        }
        val cost = SystemClock.elapsedRealtime() - t0
        if (cost > 60L && slowLogged < 8) {
            slowLogged++
            HookRuntime.log(
                "RASTER 绘制慢 ${cost}ms（锁屏帧 $swapLockFrames / 桌面帧 $swapDeskFrames / 失败 $swapErrors）",
            )
        }
        return true
    }

    // ───────────────────────────── 视频模式（2026-11-28）─────────────────────────────

    /**
     * 视频进度 0..1。
     *
     * `t = |pan| / panMaxRad` ⇒ **满量程角正好是最后一帧**（用户 2026-11-28：
     * *到达最大幅度角度时一定要放完*）。`panMaxRad` 是可调属性（15~60°），所以这里
     * 必须用运行时值 —— 写死 25° 会让"最大幅度角度"这个选项在视频上失效。
     */
    private fun videoT(): Float = (abs(pan) / panMaxRad).coerceIn(0f, 1f)

    private fun videoFrameIdx(): Int {
        val n = videoFrames
        if (n <= 1) return 0
        return (videoT() * (n - 1)).roundToInt().coerceIn(0, n - 1)
    }

    /**
     * 视频模式初始化：开两路解码器 + 算 cover。
     *
     * ⚠️ 必须在 `eglMakeCurrent` 之后调用 —— [VideoFrameSource] 要建 GL 纹理。
     */
    private fun startVideo(ctx: Context, key: String) {
        val info = pendingVideo ?: error("视频信息丢失（key=$key）")
        val base = "content://$AUTHORITY/raster/$key"
        // **优先全关键帧版本**（2026-11-29）：倒放是逐帧后退，`MediaCodec` 不支持反向解码，
        // 只能 seek 到前一个同步帧再顺序解到目标 —— GOP=30 时平均要解 15 帧（实测 5ms/帧
        // ⇒ 75ms），而 60fps 的预算只有 16.7ms。`.kf.mp4` 每帧都是关键帧，seek 落在目标帧本身，
        // 每步 1~2 帧 ≈ 10ms，正放倒放才一个手感。没转码时（404）自动回落到原视频。
        val kfPfd = runCatching {
            ctx.contentResolver.openFileDescriptor(Uri.parse("$base/kf"), "r")
        }.getOrNull()
        val vpfd = kfPfd
            ?: ctx.contentResolver.openFileDescriptor(Uri.parse("$base/video"), "r")
            ?: error("视频打不开（${info.video}）")
        // 索引文件也在 ⇒ 走**索引直读**（没有 MediaExtractor、没有 seek）：
        // 全 I 帧任意一帧都能独立解码，倒放就是"按递减帧号读 + 喂"，单步 6~8ms。
        // 索引版本由 **provider** 把关：v1（缺 csd，直读会全黑）直接 404 ⇒ 这里拿不到 ⇒ 回落 seek 路径。
        // 放在 provider 是因为它在 App 进程、手里就是 File，读 8 字节判版本最省事。
        val kfIdxPfd = if (kfPfd != null) {
            runCatching {
                ctx.contentResolver.openFileDescriptor(Uri.parse("$base/kfidx"), "r")
            }.getOrNull()
        } else {
            null
        }
        HookRuntime.log(
            "RASTER 视频源=" + when {
                kfIdxPfd != null -> "全关键帧（索引直读）"
                kfPfd != null -> "全关键帧（kf，无索引）"
                else -> "原片（未优化，倒放会掉帧）"
            },
        )
        val src: VideoSource = if (kfPfd != null && kfIdxPfd != null) {
            IndexedVideoSource(kfPfd, kfIdxPfd, "RASTER 视频")
        } else {
            VideoFrameSource(vpfd, "RASTER 视频")
        }
        videoSrc = src
        videoFrames = src.frameCount

        alphaSrc = if (info.hasAlpha) {
            runCatching {
                val apfd = ctx.contentResolver.openFileDescriptor(Uri.parse("$base/alpha"), "r")
                    ?: return@runCatching null
                // alpha 也走索引直读（前提是它被「优化播放」重转成了全 I 帧并写了索引）——
                // 否则倒放时 alpha 那条仍要 seek 18ms，会把主视频省下的全吃掉。
                val aidx = runCatching {
                    ctx.contentResolver.openFileDescriptor(Uri.parse("$base/alphaidx"), "r")
                }.getOrNull()
                if (aidx != null) {
                    IndexedVideoSource(apfd, aidx, "RASTER alpha")
                } else {
                    VideoFrameSource(apfd, "RASTER alpha")
                }
            }.onFailure {
                HookRuntime.log("RASTER alpha 路打开失败：${it.javaClass.simpleName}: ${it.message}")
            }.getOrNull()
        } else {
            null
        }

        // cover：源比例 vs 屏幕比例 → 铺满、居中裁。
        // 图片是 CPU 侧裁到屏幕尺寸（1:1 采样，不糊）；视频每帧裁不起，只能在采样时做。
        val sa = src.width.toFloat() / src.height
        val da = screenW.toFloat() / screenH
        videoCrop = if (sa > da) {
            val sx = da / sa
            floatArrayOf(sx, 1f, (1f - sx) / 2f, 0f)
        } else {
            val sy = sa / da
            floatArrayOf(1f, sy, 0f, (1f - sy) / 2f)
        }
        HookRuntime.log(
            "RASTER 视频就绪：${src.width}×${src.height} ${src.frameCount} 帧，" +
                "alpha=${alphaSrc?.frameCount ?: 0} 帧，" +
                "cover=(${"%.3f".format(videoCrop[0])}, ${"%.3f".format(videoCrop[1])})",
        )

        // 主体层的回调：主线程 → GL 线程。
        // 每次 View 重建都会重新走一遍（解锁 / SystemUI 重启），所以这里要能反复调用。
        VideoSubjectOverlay.onReaderReady = { w, h ->
            handler?.post { runCatching { attachSubjectReader(w, h) } }
        }
        VideoSubjectOverlay.onReaderLost = {
            handler?.post { runCatching { detachSubjectReader() } }
        }
    }

    private fun restoreMainContext() {
        val d = display ?: return
        val c = context ?: return
        val want = activeMountIsLocked()
        val m = mounts.firstOrNull { it.locked == want } ?: mounts.firstOrNull() ?: return
        val es = m.eglSurface ?: return
        runCatching { EGL14.eglMakeCurrent(d, es, es, c) }
    }

    // ─────────────────── AGSL 主体层（2026-11-29）───────────────────
    //
    // 为什么多这一跳：AGSL 的 `uniform shader` 只吃 `Shader`，而 `BitmapShader` 的源必须是
    // `Bitmap`；解码器的 OES 纹理进不去。所以每帧先用**同一个 GL 上下文**把「帧 × alpha」
    // 画进一个 `RGBA_8888` 的 `ImageReader`，再 `wrapHardwareBuffer` 拿 hardware Bitmap。
    // 全程 GPU（不是 CPU 转 YUV），代价是一次全屏 blit + 一次 View 重绘。

    /**
     * 建 `ImageReader` 和它的 EGLSurface（**GL 线程**，由 `SubjectView.onSizeChanged` 触发）。
     *
     * 复用渲染器现有的 `eglConfig` —— 背景层本来就是往 `SurfaceControl` 的 window surface 上画，
     * 这个 config 一定 window-capable。
     */
    private fun attachSubjectReader(w: Int, h: Int) {
        detachSubjectReader()
        val d = display ?: return
        val c = context ?: return
        val cfg = eglConfig ?: return
        if (w <= 0 || h <= 0) return
        val r = runCatching {
            android.media.ImageReader.newInstance(
                w, h, android.graphics.PixelFormat.RGBA_8888, READER_MAX_IMAGES,
                android.hardware.HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or
                    android.hardware.HardwareBuffer.USAGE_GPU_COLOR_OUTPUT,
            )
        }.onFailure {
            HookRuntime.log("RASTER 视频景深 ImageReader 创建失败：${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull() ?: return
        val es = runCatching {
            EGL14.eglCreateWindowSurface(d, cfg, r.surface, intArrayOf(EGL14.EGL_NONE), 0)
        }.getOrNull()
        if (es == null || es == EGL14.EGL_NO_SURFACE) {
            HookRuntime.log("RASTER 视频景深 reader EGLSurface 创建失败（${w}×$h）")
            runCatching { r.close() }
            return
        }
        subjReader = r
        subjReaderEgl = es
        subjReaderW = w
        subjReaderH = h
        subjReaderFrames = 0
        subjReaderDrops = 0
        if (!EGL14.eglMakeCurrent(d, es, es, c)) {
            HookRuntime.log("RASTER 视频景深 reader eglMakeCurrent 失败")
            detachSubjectReader()
            return
        }
        ensureSubjectProgram()
        HookRuntime.log(
            "RASTER 视频景深 AGSL reader 就绪 ${w}×$h（maxImages=$READER_MAX_IMAGES，" +
                "program=$subjectProgram）",
        )
        restoreMainContext()
    }

    /** 拆 reader 及其 EGLSurface（GL 线程）。View 销毁 / 换尺寸 / 卸链都要走这里。 */
    private fun detachSubjectReader() {
        val d = display
        val es = subjReaderEgl
        subjReaderEgl = null
        if (d != null && es != null) runCatching { EGL14.eglDestroySurface(d, es) }
        runCatching { subjPendingImage?.close() }
        subjPendingImage = null
        runCatching { subjReader?.close() }
        subjReader = null
        subjReaderW = 0
        subjReaderH = 0
        // program 不删：它跟着 EGLContext 一起走；
        // 尺寸变化重建 reader 时还能直接复用。
    }

    /** 编「帧 × alpha」那个 program（预乘输出到 reader）。 */
    private fun ensureSubjectProgram() {
        if (subjectProgram != 0) return
        subjectProgram = buildProgram(RasterGlCore.VERT, RasterGlCore.VIDEO_SUBJECT_FRAG)
        if (subjectProgram == 0) {
            HookRuntime.log("RASTER 视频景深 主体 shader 编译失败")
            return
        }
        sAPos = GLES20.glGetAttribLocation(subjectProgram, "aPos")
        sAUv = GLES20.glGetAttribLocation(subjectProgram, "aUv")
        uSFrame = GLES20.glGetUniformLocation(subjectProgram, "uFrame")
        uSAlpha = GLES20.glGetUniformLocation(subjectProgram, "uAlpha")
        uSFrameMat = GLES20.glGetUniformLocation(subjectProgram, "uFrameMat")
        uSAlphaMat = GLES20.glGetUniformLocation(subjectProgram, "uAlphaMat")
        uSCrop = GLES20.glGetUniformLocation(subjectProgram, "uCrop")
        uSDim = GLES20.glGetUniformLocation(subjectProgram, "uDim")
    }

    /**
     * 主体层的一帧：`帧 × alpha` → `ImageReader` → hardware Bitmap → AGSL View。
     *
     * 纹理是背景刚解码好的那两份，所以这里**不做任何解码**；GL 部分只是一次全屏 blit +
     * 预乘混合，然后 `wrapHardwareBuffer` 把 buffer 交给主线程。
     */
    private fun drawSubjectToReader() {
        val d = display ?: return
        val c = context ?: return
        val es = subjReaderEgl ?: return
        val reader = subjReader ?: return
        val vs = videoSrc ?: return
        val a = alphaSrc ?: return
        if (subjectProgram == 0) return
        if (!VideoSubjectOverlay.active()) return
        if (!VideoSubjectOverlay.canDraw()) {
            // 不可见时没人取帧 ⇒ 必须把 buffer 池抽干，否则解除隐藏的瞬间会一次涌出好几帧旧画面
            drainReader(reader)
            return
        }
        if (!EGL14.eglMakeCurrent(d, es, es, c)) return
        GLES20.glViewport(0, 0, subjReaderW, subjReaderH)
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glEnable(GLES20.GL_BLEND)
        // 预乘输出：AGSL 那边直接 `eval` 返回，不做反预乘
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUseProgram(subjectProgram)
        GLES20.glEnableVertexAttribArray(sAPos)
        GLES20.glEnableVertexAttribArray(sAUv)
        quad?.position(0)
        GLES20.glVertexAttribPointer(sAPos, 2, GLES20.GL_FLOAT, false, 16, quad)
        quad?.position(2)
        GLES20.glVertexAttribPointer(sAUv, 2, GLES20.GL_FLOAT, false, 16, quad)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, vs.texId)
        GLES20.glUniform1i(uSFrame, 0)
        GLES20.glUniformMatrix4fv(uSFrameMat, 1, false, vs.texMatrix, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, a.texId)
        GLES20.glUniform1i(uSAlpha, 1)
        GLES20.glUniformMatrix4fv(uSAlphaMat, 1, false, a.texMatrix, 0)
        GLES20.glUniform4f(uSCrop, videoCrop[0], videoCrop[1], videoCrop[2], videoCrop[3])
        GLES20.glUniform1f(uSDim, dim)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(sAPos)
        GLES20.glDisableVertexAttribArray(sAUv)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        if (!EGL14.eglSwapBuffers(d, es)) {
            if (!eglErrLogged) {
                eglErrLogged = true
                HookRuntime.log("RASTER 视频景深 AGSL reader swap 失败")
            }
            return
        }

        val img = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        val hb = runCatching { img.hardwareBuffer }.getOrNull()
        val bmp = if (hb == null) {
            null
        } else {
            runCatching {
                android.graphics.Bitmap.wrapHardwareBuffer(
                    hb, android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB),
                )
            }.getOrNull()
        }
        if (bmp == null) {
            runCatching { img.close() }
            return
        }
        VideoSubjectOverlay.submitFrame(bmp)
        // buffer 至少活到下一帧才 close（RenderThread 这一帧可能还在采样它）
        val stale = subjPendingImage
        subjPendingImage = img
        runCatching { stale?.close() }
        subjReaderFrames++
        if (subjReaderFrames == 1 || subjReaderFrames % 200 == 0) {
            HookRuntime.log(
                "RASTER 视频景深 AGSL 已出帧 ${subjReaderFrames}（drop=$subjReaderDrops）",
            )
        }
    }

    /** 把 reader 队列里的帧全丢掉（不可见时用，防止池满后 `dequeueBuffer` 堵住 GL 线程）。 */
    private fun drainReader(reader: android.media.ImageReader) {
        var n = 0
        while (n++ < READER_MAX_IMAGES) {
            val i = runCatching { reader.acquireLatestImage() }.getOrNull() ?: break
            runCatching { i.close() }
            subjReaderDrops++
        }
    }

    // ── 主体层"哪一套"的分发（视频 = TextureView 或 AGSL，图片 = AGSL）──

    private fun subjectFadeOutOnUnlock() {
        if (videoMode) VideoSubjectOverlay.fadeOutOnUnlock() else RasterOverlay.fadeOutOnUnlock()
    }

    private fun subjectResetAlpha() {
        if (videoMode) VideoSubjectOverlay.resetAlpha() else RasterOverlay.resetAlpha()
    }

    private fun subjectEnterAod() {
        if (videoMode) VideoSubjectOverlay.onEnterAod() else RasterOverlay.onEnterAod()
    }

    private fun subjectExitAod() {
        if (videoMode) VideoSubjectOverlay.onExitAod() else RasterOverlay.onExitAod()
    }

    private fun subjectDisabled() {
        // 视频那条只在自己 active 时才有 View；不 active 时 onDisabled 是空操作。
        if (videoMode) VideoSubjectOverlay.onDisabled() else RasterOverlay.onDisabled()
    }

    private fun subjectScale(scale: Float) {
        if (videoMode) VideoSubjectOverlay.setLeashScale(scale) else RasterOverlay.setLeashScale(scale)
    }

    /**
     * 视频**背景层**的一帧：整帧铺满，**不做任何位移**。
     *
     * 「景深」= 主体压时钟（《02》§3.14.5），由主体层的 TextureView 负责；
     * 「主体/背景分离位移」是系统另一条链（`TYPE_FRONT_BACK_*`），不是这里要的东西 ——
     * 2026-11-28 用户明确要求删掉，别再加回来。
     *
     * 解码也在这里做（`updateTexImage` 要求 GL 上下文 current）。**alpha 路同样解到这一帧**，
     * 因为紧接着画主体层时要采样它；帧下标没变时 `decodeFrame` 直接返回，两份挂载不会重复解。
     */
    private fun drawVideoScene() {
        val vs = videoSrc ?: return
        if (videoProgram == 0) return
        val n = videoFrames
        if (n <= 0) return
        val idx = videoFrameIdx()
        val a = alphaSrc

        // **异步流水线**（2026-11-28 第二版）：这里只写目标帧号 + 取最新一帧，
        // 绝不等待解码。解码在 `VideoFrameSource` 自己的 HandlerThread 上跑，
        // 慢也只是画面跳帧，不会再拖住 `drawMount`（第一版同步解码卡 120ms 的直接原因）。
        vs.requestFrame(idx)
        a?.requestFrame(idx)
        vs.updateTexture()
        a?.updateTexture()
        // 每 120 次绘制打一条诊断：`decoded` 涨得比 `out` 慢就说明解码追不上（画面在跳帧），
        // `cur` 长期落后 `req` 说明 seek 开销大。排查"画面不动/不跟手"先看这一行。
        if (++videoDrawCount % 20 == 0) {
            HookRuntime.log(
                "RASTER 视频 ${vs.stats()}" + (a?.let { "｜alpha ${it.stats()}" } ?: ""),
            )
        }

        GLES20.glViewport(0, 0, screenW, screenH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glUseProgram(videoProgram)
        GLES20.glEnableVertexAttribArray(vAPos)
        GLES20.glEnableVertexAttribArray(vAUv)
        quad?.position(0)
        GLES20.glVertexAttribPointer(vAPos, 2, GLES20.GL_FLOAT, false, 16, quad)
        quad?.position(2)
        GLES20.glVertexAttribPointer(vAUv, 2, GLES20.GL_FLOAT, false, 16, quad)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, vs.texId)
        GLES20.glUniform1i(uVFrame, 0)
        GLES20.glUniformMatrix4fv(uVFrameMat, 1, false, vs.texMatrix, 0)
        GLES20.glUniform4f(uVCrop, videoCrop[0], videoCrop[1], videoCrop[2], videoCrop[3])
        GLES20.glUniform1f(uVDim, dim)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(vAPos)
        GLES20.glDisableVertexAttribArray(vAUv)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    private fun drawScene() {
        if (videoMode) {
            drawVideoScene()
            return
        }
        val key = runningKey ?: return
        val n = images.size
        if (n <= 0 || program == 0) return

        var fromIdx: Int
        var toIdx: Int
        var t: Float
        var dir: Float
        if (homeRunning) {
            fromIdx = homeFrom.coerceIn(0, n - 1)
            toIdx = baseIndex.coerceIn(0, n - 1)
            t = homeProg
            dir = homeDir
        } else {
            val f = fValue()
            var idx = f.toInt()
            if (idx > n - 1) idx = n - 1
            var frac = f - idx
            // **递增 = 图号变大的方向**：开镜像恒递增；关镜像看 pan 符号。
            // 关镜像往回翻时 f 是**递减**的，from/to 必须跟着换，否则会变成
            // "从下一张擦回当前张"（起止图与方向都反 —— 2026-11-13 真机报的"出场不对"）。
            val asc = baseIndex <= 0 || pan >= 0f
            if (asc) {
                if (idx >= n - 1) frac = 0f
                fromIdx = idx
                toIdx = (idx + 1).coerceAtMost(n - 1)
                if (toIdx == fromIdx) frac = 0f
                t = frac
            } else {
                // pos 从 idx+1 走向 idx ⇒ from = idx+1（旧图）、to = idx（新图），t 由 1→0。
                fromIdx = (idx + 1).coerceAtMost(n - 1)
                toIdx = idx
                if (fromIdx == toIdx) frac = 0f
                t = 1f - frac
            }
            // 方向 = **累计角的符号**（参考项目同款），不是瞬时运动方向。
            // 同一侧活动时方向恒定；只有转过基点、到另一侧才翻 —— 而那时 t≈0、
            // 两边显示的是同一张整图 ⇒ 翻转无感知。之前的"段起点锁存 + 中途反向不翻"
            // 会让人往回推时擦除还按原方向跑（用户 2026-11-04 报的"和手反着来"）。
            dir = if (pan >= 0f) 1f else -1f
        }
        // t=0 显示 from、t=1 显示 to（见 `RasterGlCore.FRAG` 的 mixFactor）。
        // 极小时收成一张：两种配对都是"收 from"，所以不用分支。
        if (t <= 0.0005f) {
            toIdx = fromIdx
            t = 0f
        }

        // **景深层同帧同步**（2026-11-04）：把与背景**完全相同**的 (from, to, t, dir, style) 推给
        // [RasterOverlay] —— 两边各算一遍迟早漂移，主体就会和背景错位。
        // 2026-11-06：连「过渡效果」档位一起推（主体也要跟着做同一档玻璃）。
        if (runningLockDepth) {
            runCatching { RasterOverlay.onSceneChanged(fromIdx, toIdx, t, dir, style) }
        }

        GLES20.glViewport(0, 0, screenW, screenH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glUseProgram(program)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glEnableVertexAttribArray(aUv)
        quad?.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
        quad?.position(2)
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 16, quad)

        // ⚠️ 顺序不能反：先确保纹理在位（首次会现传并算出 cover 参数），再读 uv ——
        //    否则第一帧拿到的是恒等 uv，图会以拉伸的样子闪一下。
        // 顺手把邻居备好（已在缓存/在途是空操作）—— 下次转过去就不用现解。
        // 2026-11-13：从 ±1 扩到 ±2（单组上限 16 张，甩快一点就会跨两张；
        // 一张现解现裁 528ms，卡一下很明显）。内存代价见 [putPreloaded]。
        // 中心取 from/to 里**较小**的那个：关镜像往回翻时 from = idx+1、to = idx，
        // 用 from 当中心会漏掉 idx−2 那一侧。
        val near = minOf(fromIdx, toIdx)
        preload(key, near + 1)
        preload(key, near + 2)
        preload(key, near - 1)
        preload(key, near - 2)
        val texF = textureFor(key, fromIdx, toIdx)
        val texT = if (toIdx == fromIdx) texF else textureFor(key, toIdx, fromIdx)
        val uvF = uvOf(fromIdx)
        val uvT = uvOf(toIdx)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texF)
        GLES20.glUniform1i(uFromTex, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texT)
        GLES20.glUniform1i(uToTex, 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)

        GLES20.glUniform1f(uT, t)
        GLES20.glUniform1f(uDir, dir)
        GLES20.glUniform4f(uFromUv, uvF[0], uvF[1], uvF[2], uvF[3])
        GLES20.glUniform4f(uToUv, uvT[0], uvT[1], uvT[2], uvT[3])
        GLES20.glUniform1f(uDim, dim)
        // 「过渡效果」五档：两条链共用同一份 shader ⇒ 参数含义唯一。
        // 周期 / 颗粒 / 屏宽都按像素传，shader 里不用 uv（AOD 的 5% leash 缩放不影响条纹粗细）。
        // ⚠️ 周期按**当前 style** 现算：细线玻璃是 136.8px@1200，其余四档 19px。
        val sp = RasterGlCore.paramsOf(style)
        GLES20.glUniform1f(uStyle, style.toFloat())
        GLES20.glUniform1f(uTransWidth, RasterGlCore.VIVO_TRANS_WIDTH)
        GLES20.glUniform1f(uAlphaTransWidth, RasterGlCore.VIVO_ALPHA_TRANS_WIDTH)
        GLES20.glUniform1f(uMaskTransWidth, RasterGlCore.VIVO_MASK_TRANS_WIDTH)
        GLES20.glUniform1f(uBumpScale, sp.bump)
        GLES20.glUniform1f(uRefractionScale, sp.refract)
        GLES20.glUniform1f(uDispersionFactor, sp.dispersion)
        GLES20.glUniform1f(uShadowStrength, sp.shadow)
        GLES20.glUniform1f(
            uStripePeriodPx,
            RasterGlCore.periodPxOf(style, screenW.toFloat()).coerceAtLeast(1f),
        )
        GLES20.glUniform1f(uFrostCellPx, frostCellPx.coerceAtLeast(0.5f))
        GLES20.glUniform1f(uScreenW, screenW.toFloat().coerceAtLeast(1f))
        GLES20.glUniform1f(uScreenH, screenH.toFloat().coerceAtLeast(1f))
        GLES20.glUniform3f(uLightDir, sp.lightX, RasterGlCore.TWIST_LIGHT_Y, RasterGlCore.TWIST_LIGHT_Z)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aUv)
    }

    // ───────────────────────────── 纹理 ─────────────────────────────

    private fun uvOf(index: Int): FloatArray {
        for (i in slotTex.indices) if (slotIdx[i] == index) return slotUv[i]
        return floatArrayOf(1f, 1f, 0f, 0f)
    }

    /**
     * 拿到某一号的纹理；没有就现传。
     *
     * @param keep 另一个正在用的号 —— 不许把它的槽抢掉，否则同一帧里会来回重传。
     */
    private fun textureFor(key: String, index: Int, keep: Int): Int {
        for (i in slotTex.indices) {
            if (slotIdx[i] == index) return slotTex[i]
        }
        var target = -1
        for (i in slotTex.indices) if (slotIdx[i] < 0) { target = i; break }
        if (target < 0) {
            for (i in slotTex.indices) if (slotIdx[i] != keep) { target = i; break }
        }
        if (target < 0) target = 0
        if (slotTex[target] != 0) {
            runCatching { GLES20.glDeleteTextures(1, intArrayOf(slotTex[target]), 0) }
            slotTex[target] = 0
            slotIdx[target] = -1
        }
        val t0 = SystemClock.elapsedRealtime()
        val bmp = preloaded.remove(index) ?: loadBitmap(key, index) ?: return 0
        val tex = upload(bmp)
        val bw = bmp.width
        val bh = bmp.height
        // 2026-11-26：**不再回收** —— 锁屏景深层（[RasterOverlay]）的色散要拿它当 RGB 源。
        // 纹理已经复制进 GPU，这份 CPU 副本只服务 AGSL；池的淘汰见 [putPreloaded]。
        putPreloaded(index, bmp)
        // cover 已经在 [loadBitmap] 里**按 CPU 裁好**了 ⇒ 纹理就是屏幕尺寸，uv 恒等。
        // （shader 里的 uFromUv/uToUv 留着给将来做缩放动画，现在恒等。）
        slotUv[target] = floatArrayOf(1f, 1f, 0f, 0f)
        slotTex[target] = tex
        slotIdx[target] = index
        HookRuntime.log(
            "RASTER 纹理 #$index 上传完成 ${SystemClock.elapsedRealtime() - t0}ms ${bw}×$bh（已是屏幕尺寸）",
        )
        return tex
    }

    /**
     * 读第 index 张，**在 CPU 侧就按 cover 裁好、缩到屏幕尺寸**再返回。
     *
     * 为什么不在 shader 里裁（2026-11-04，用户「抗锯齿不太行」）：
     * 把 2000×3555 的原图直接传上去、只靠 GL 的 `GL_LINEAR` 缩小，等于**单层双线性 + 无 mipmap**，
     * 缩 1.67× 时采样不足 —— 边缘发毛、转动时闪。
     * 裁到屏幕尺寸后是 **1:1 采样**，天然没有 minification；顺带把显存从 28MB/张降到 12.8MB/张。
     */
    private fun loadBitmap(key: String, index: Int): Bitmap? = runCatching {
        val ctx = appCtx ?: return null
        val uri = Uri.parse("content://$AUTHORITY/raster/$key/$index")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val sw = bounds.outWidth
        val sh = bounds.outHeight
        if (sw <= 0 || sh <= 0) return null

        val tw = screenW
        val th = screenH
        // 先让解码器丢一轮像素：源图比目标大很多时，一次大比例双线性会糊。
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(sw, sh, tw, th)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val src = ctx.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        } ?: return null
        if (src.width == tw && src.height == th) return src

        // cover：在源图里取"比例等于屏幕"的居中矩形，再画满目标位图。
        val sAsp = tw.toFloat() / th
        val dAsp = src.width.toFloat() / src.height
        val cw: Int
        val ch: Int
        if (dAsp > sAsp) {
            ch = src.height
            cw = (src.height * sAsp).roundToInt().coerceIn(1, src.width)
        } else {
            cw = src.width
            ch = (src.width / sAsp).roundToInt().coerceIn(1, src.height)
        }
        val cx = (src.width - cw) / 2
        val cy = (src.height - ch) / 2

        val out = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(
            src,
            Rect(cx, cy, cx + cw, cy + ch),
            Rect(0, 0, tw, th),
            Paint(Paint.FILTER_BITMAP_FLAG),
        )
        src.recycle()
        out
    }.getOrNull()

    /** 长边先降到目标的 1~2 倍之间（`inSampleSize` 只能是 2 的幂）。 */
    private fun sampleSize(w: Int, h: Int, tw: Int, th: Int): Int {
        var s = 1
        while (w / (s * 2) >= tw && h / (s * 2) >= th) s *= 2
        return s
    }

    /** 后台解码第 index 张（已在缓存/在途就跳过）。 */
    private fun preload(key: String, index: Int) {
        if (index < 0 || index >= images.size) return
        if (runningKey == null) return
        if (preloaded.containsKey(index) || !preloading.add(index)) return
        Thread {
            runCatching {
                val bmp = loadBitmap(key, index)
                if (bmp != null && runningKey != null) putPreloaded(index, bmp) else bmp?.recycle()
            }
            preloading.remove(index)
        }.apply { isDaemon = true }.start()
    }

    /**
     * 只保留最近 **4** 张（2026-11-13 从 2 扩上来：预取 ±2），多的回收。
     *
     * 每张 = 屏幕尺寸的 ARGB_8888，本机 1200×2670 ≈ 12.8MB ⇒ 上限约 51MB。
     * 2026-11-26 起**不再「upload 完就回收」**：锁屏景深层的色散要拿同一份 Bitmap 当 RGB 源，
     * 删掉 recycle 等于零重复解码、零重复存储。正在被采样的序号由 [pinBitmap] 保护。
     */
    private fun putPreloaded(index: Int, bmp: Bitmap) {
        preloaded[index] = bmp
        if (preloaded.size > PRELOAD_KEEP) {
            for (k in preloaded.keys.toList()) {
                if (preloaded.size <= PRELOAD_KEEP) break
                // pinned = 景深层正在采样（`BitmapShader` 指着它），recycle 会让当帧空白。
                if (k != index && k !in pinned) preloaded.remove(k)?.recycle()
            }
        }
    }

    /** 景深层正在用的序号（`from` / `to`）—— 淘汰时必须跳过。 */
    private val pinned = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()

    internal fun pinBitmap(index: Int) {
        if (index >= 0) pinned.add(index)
    }

    internal fun unpinBitmap(index: Int) {
        if (index >= 0) pinned.remove(index)
    }

    /**
     * 给锁屏景深层当 **RGB 源**用的位图（与 GL 纹理同一份，屏幕尺寸、cover 已裁好）。
     *
     * 2026-11-26：主体只保留 alpha（`ALPHA_8`），色散的 RGB 全部从这里取 —— 省的是一份
     * 「内容完全相同」的重复解码与 12.8MB/张。返回 null 表示还没加载好，上层应跳过这一帧。
     */
    internal fun sharedBitmap(index: Int): Bitmap? =
        preloaded[index]?.takeIf { !it.isRecycled }

    private fun clearPreloaded() {
        for (b in preloaded.values) runCatching { b.recycle() }
        preloaded.clear()
        preloading.clear()
    }

    private fun upload(bmp: Bitmap): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val t = ids[0]
        if (t == 0) return 0
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        return t
    }

    // ───────────────────────────── 杂项 ─────────────────────────────

    /** 读 `meta.json` 的 items（顺序即格子顺序）。 */
    private fun readItems(ctx: Context, key: String): List<String> = runCatching {
        val uri = Uri.parse("content://$AUTHORITY/raster/$key/meta")
        val text = ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            ?: return emptyList()
        val arr = org.json.JSONObject(text).optJSONArray("items") ?: return emptyList()
        (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotEmpty() } }
    }.getOrElse {
        HookRuntime.log("RASTER meta 读取失败：${it.message}")
        emptyList()
    }

    /**
     * 从 meta 里读视频信息（2026-11-28）。
     *
     * 判据只有 `video` 非空 —— 视频组和图片组是**互斥**的（浮页点 ✔ 时落地），
     * 所以不存在"又有图又有视频"的组。
     */
    private fun readVideoInfo(ctx: Context, key: String): VideoInfo? = runCatching {
        val uri = Uri.parse("content://$AUTHORITY/raster/$key/meta")
        val text = ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        val o = text?.let { org.json.JSONObject(it) } ?: return@runCatching null
        val v = o.optString("video")
        if (v.isEmpty()) {
            null
        } else {
            // `videoDepth` 只是"应该有一条 alpha"的意愿；真打开失败时 [startVideo] 会回落单路。
            VideoInfo(
                video = v,
                hasAlpha = o.optBoolean("videoDepth", false),
                durationMs = o.optLong("videoDurationMs", 0L),
            )
        }
    }.getOrElse {
        HookRuntime.log("RASTER 视频 meta 读取失败：${it.message}")
        null
    }

    /**
     * 启动瞬间「当前是不是桌面态」。
     *
     * 顺序：`KeyguardManager.isKeyguardLocked` → 属性 `debug.hyperextreme.spatial_keyguard`
     * → 保守按锁屏。属性通道的语义见 `SpatialWallpaperAlpha`：空值（刚开机 / SystemUI 重启）
     * **按锁屏**处理 —— 宁可多判一次锁屏，也不要让桌面份空着。
     */
    private fun readShowingDesktop(ctx: Context): Boolean {
        val locked = queryKeyguardLocked(ctx)
            ?: return HookRuntime.systemProperty(
                com.frederic22.hyperextreme.data.SpatialFlag.PROP_KEYGUARD,
            ).trim() == "0"
        return !locked
    }

    /** 系统当前是否锁屏；拿不到返回 null（调用方自己决定兜底）。 */
    private fun queryKeyguardLocked(ctx: Context?): Boolean? {
        val c = ctx ?: appCtx ?: return null
        return runCatching {
            (c.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked
        }.getOrNull()
    }

    private fun buildProgram(vs: String, fs: String): Int {
        val v = compile(GLES20.GL_VERTEX_SHADER, vs) ?: return 0
        val f = compile(GLES20.GL_FRAGMENT_SHADER, fs) ?: return 0
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] != GLES20.GL_TRUE) {
            HookRuntime.log("RASTER link 失败：${GLES20.glGetProgramInfoLog(p)}")
            return 0
        }
        return p
    }

    private fun compile(type: Int, src: String): Int? {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] != GLES20.GL_TRUE) {
            HookRuntime.log("RASTER shader 编译失败：${GLES20.glGetShaderInfoLog(s)}")
            return null
        }
        return s
    }
}
