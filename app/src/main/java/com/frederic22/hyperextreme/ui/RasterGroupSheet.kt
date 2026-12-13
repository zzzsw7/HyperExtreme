package com.frederic22.hyperextreme.ui

import android.net.Uri
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.theme.LocalDismissState
import top.yukonga.miuix.kmp.basic.Text
import com.frederic22.hyperextreme.aicr.AicrVision
import com.frederic22.hyperextreme.data.MAX_VIDEO_MS
import com.frederic22.hyperextreme.data.KeyframeOptimizer
import com.frederic22.hyperextreme.data.MaskPrefs
import com.frederic22.hyperextreme.data.RasterGroup
import com.frederic22.hyperextreme.data.RasterDepthDraft
import androidx.activity.compose.BackHandler
import com.frederic22.hyperextreme.data.RasterStore
import com.frederic22.hyperextreme.spatial.SpatialCrop
import com.frederic22.hyperextreme.data.RunLog
import com.frederic22.hyperextreme.hook.RasterGlCore
import com.frederic22.hyperextreme.ui.nav.NavBarBottomGap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.utils.PagerNavigationSpringSpec
import top.yukonga.miuix.kmp.utils.pagerGestureOverride
import top.yukonga.miuix.kmp.utils.springAnimateToPage

/**
 * 一个光栅组最多几张。
 *
 * 2026-11-13 用户定：4 → **16**（下限仍是 2，导入阶段允许 1 张）。
 * 渲染链本来就按 `n` 算（`fValue` / 纹理环 / 预取都是通用的），这里只是产品上限。
 */
private const val MAX_ITEMS = 16

/** 提交下限：不到 2 张不许点 ✓（新建、编辑同一套判定）。 */
private const val MIN_ITEMS = 2

/**
 * **封面分批出图**（2026-11-13 用户要求）。
 *
 * 浮页的 content 只在 `visible=true` 时才组合（miuix `BottomSheetContentLayout` 的
 * `popupHost(visible)` 里才建 Dialog），所以每次打开都是**冷启动**：16 张
 * `rememberCover` 会同时发起解码（单张 1000×1777 ≈ 7MB），把 CPU 打满，
 * 与弹出动画（spring 380ms）抢帧预算 ⇒ 图一多就看得出卡。
 *
 * 对策：先只解**一屏可见的量**（槽宽 0.36 屏宽 ⇒ 一屏 3 张，留 1 张余量），
 * 之后每 [COVER_BATCH_MS] 补 [COVER_BATCH] 张 —— 约 0.4s 补齐，
 * 动画期间最多 7 张在解。没轮到的卡只画底色（`CardImage` 空态本来就不画东西，
 * 就绪后自带 0.15s 渐显，观感是"陆续浮现"）。
 */
private const val COVER_FIRST_BATCH = 4
private const val COVER_BATCH = 3
private const val COVER_BATCH_MS = 70L

/**
 * 「左右镜像展示」可以关闭的最少张数（2026-11-13 用户定）。
 *
 * 不足 3 张时「中点」没有意义（2 张时中点就是端点），开关置灰并强制按「开」渲染。
 */
private const val MIN_MIRROR_ITEMS = 3

/**
 * 槽位尺寸 = 卡片流**中间态卡片**的 80%（用户 2026-11-04 定）。
 * 卡宽 = 屏宽 × 0.45 ⇒ 槽宽 = 屏宽 × 0.45 × 0.8；槽高按屏幕比例算（竖屏预览）。
 */
private const val SLOT_SCALE = 0.8f

/** 槽位之间的间距（同卡片流）。 */
private val SLOT_GAP = 12.dp

/** 景深四个按钮各自代表的任务（用来显示「处理中…」）。 */
private enum class DepthTask { ComputeSelected, DeleteSelected, ComputeAll, DeleteAll }

/**
 * 单张「景深主体」的处理结果（2026-11-05）。
 *
 * `code` 只用来计数：0 = 失败、1 = 已有缓存、2 = 本次新算出来。
 * `detail` 直接来自 `AicrVision.Result.detail`，带具体失败原因 —— 以前它被折成 0/2 丢掉了，
 * 用户只能看到一句「景深主体计算失败」，没法判断是绑不上、首次下载还是返回空。
 */
private data class DepthStep(
    val code: Int,
    val detail: String,
    val waitedMs: Long = 0,
)

/** 卡片"让位"的时长（换位后 `vig` 动到新槽位的补间）。 */
private const val SLOT_MOVE_MS = 150

/** 拖拽自动滚动的触发带（离行的左右边缘多近开始滚）。 */
private val DRAG_EDGE = 40.dp

/** 自动滚动的速度：刚进边缘 1.5dp/帧 → 贴死边缘 5dp/帧。 */
private val DRAG_SLOW = 1.5.dp
private val DRAG_FAST = 5.dp

/** 选中描边的叠化时长（用户 2026-11-04：150ms）。 */
private const val SLOT_STROKE_MS = 150

/** 槽位上删除钮圆心相对卡角的内收比例（同卡片流的 `DELETE_CENTER_RATIO`）。 */
private const val SHEET_BADGE_INSET = 0.25f

/**
 * 光栅组的编辑浮页（2026-11-03）。
 *
 * 新建和编辑**走同一个浮页**：`group == null` 就是新建。列表为空时只是没有行，
 * 其余完全一样 —— 这样「导入 → 排序 → 完成」只有一条路径，不用维护两套状态机。
 *
 * ## 排序是自研的
 *
 * miuix 0.9.4 **没有**排序 / Reorderable 组件（全部 4890 个 class + 官方 54 个组件清单都没有），
 * 所以这里是 `LazyColumn` + `detectDragGesturesAfterLongPress` + `Modifier.animateItem()`
 * 手写的一套：长按任意位置起拖，越过半行就换位，其余行由 `animateItem` 自动让位。
 *
 * 视觉照系统相册的「自定义排序」：灰底 + 白色圆角卡，左侧三横线抓手，右侧按钮。
 * 相册那个右侧是蓝色勾（显示/隐藏），我们没有隐藏概念，按用户要求换成**红色圆 + 白叉**（移除）。
 *
 * ## 状态与落盘
 *
 * 组和顺序都只维护在浮页内部（`working` + [names]），每次会改动列表的操作
 * （导入 / 删除 / 拖完松手 / 关闭）都立刻写回 `meta.json`。浮页关掉之后
 * 页面那边只要重扫一遍目录就行，不需要来回传状态。
 */
@Composable
internal fun RasterGroupSheet(
    show: Boolean,
    group: RasterGroup?,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptic = rememberClickHaptic()

    val names = remember { mutableStateListOf<String>() }
    // 打开时的快照 —— 取消（✕）时靠它把本次改动作废（用户 2026-11-03：编辑点叉不存任何更改）。
    val original = remember { mutableStateListOf<String>() }
    /**
     * 本次会话里**导入过的全部文件**（包含后来又被移除的）。
     *
     * 为什么单独记（2026-11-04 真机发现的缓存重复）：`finish()` 原来只有两条清理路径 ——
     * 取消时删 `names - original`、保存时删 `original - names`。**「本次导入 → 保存前又移除」
     * 两边都不覆盖** ⇒ 文件留在磁盘上、却不进 `meta.items` ⇒ 成为孤儿；而 `import(keep = names)`
     * 又刻意让孤儿不参与判重 ⇒ 同一张图能再导入一份，用户看到「一张图缓存两次」。
     *
     * 有了这个集合，保存时删 `addedEver - names`、取消时删 `addedEver`，孤儿不再产生。
     */
    val addedEver = remember { mutableStateListOf<String>() }
    var working by remember { mutableStateOf<RasterGroup?>(null) }
    var importing by remember { mutableStateOf(false) }
    // 选中的图片（**按文件名存**，不按下标 —— 移除一张后下标会整体前移）。
    // **同时只能选一张**（用户 2026-11-04 改回单选）：点别的就替换，点自己取消。
    var selectedName by remember { mutableStateOf<String?>(null) }
    // 缓存状态版本号：计算 / 删除主体之后 +1，用来重算"哪些张有主体缓存"。
    var cacheVersion by remember { mutableIntStateOf(0) }
    // 正在跑的景深动作（null = 空闲）。按钮文案靠它显示「处理中…」，四个按钮也靠它禁用。
    var runningTask by remember { mutableStateOf<DepthTask?>(null) }
    /**
     * 本次打开是「新建」还是「编辑」，**打开时的快照**（2026-11-18）。
     *
     * ⚠️ 不能用实时的 `group == null` 判断：`finish()` 末尾会调 `onDismiss()`，
     * 页面那边立刻把 `editing` 置 null ⇒ 若 `finish` 被第二次调用（遮罩 tap 与下滑拖拽
     * 两套手势都可能触发 `onDismissRequest`），`group` 已经是 null，就会误判成「新建取消」
     * 走 `deleteGroup`，把**正在编辑的整组**删掉。
     *
     * 这与 [AliveGroupSheet] 的 `isNew` 参数同一个思路（那边由页面传入）。
     */
    var isNewGroup by remember { mutableStateOf(false) }
    /** `finish()` 的幂等守卫：同一次打开里只允许收尾一次（原因见 [isNewGroup]）。 */
    var finished by remember { mutableStateOf(false) }

    // ───────────────────────── 视频模式（2026-11-28）─────────────────────────
    /**
     * pager 的**重建令牌**：只在「打开」（`show` false→true）时自增，关闭时保持不动。
     *
     * 为什么需要它：`modePager` 原来只在页面首次组合时 `remember`，而浮页是**常驻组合树**的
     * （`RasterWallpaperPage` 用 `show` 控制），所以打开视频组时首帧仍以旧页（图片页）渲染，
     * 要等 `LaunchedEffect` 里的 `scrollToPage` 才拨过去 ⇒ 看得见「从图片滑过去」。
     * 让 pager 在打开那一刻以正确的 `initialPage` 重建，就没有过渡了。
     *
     * ⚠️ **关闭时绝不能让它变**（2026-11-29 真机）：一旦关闭也重建，pager 会退回
     * `initialPage`（图片页），`AdaptiveModeHeight` 立刻切成图片高度 ⇒ 退出动画开始前
     * 先闪一下图片高度。所以令牌用「只在 show=true 时自增」的单调计数，而不是绑定组 id。
     *
     * 用普通 `IntArray` 而不是 State：这里的写入发生在 `remember(show)` 的 calculation 里，
     * 只需在**同一次重组**内算出新的 key，不需要额外通知（`show` 变化本身已经触发重组）。
     */
    val pagerSeq = remember { intArrayOf(0) }
    val pagerToken = remember(show) {
        if (show) pagerSeq[0]++
        pagerSeq[0]
    }

    /** 图片 / 视频两个页；真相源是它，`RasterMode.entries[currentPage]` 就是当前模式。 */
    val depthDraft = remember(pagerToken) { RasterDepthDraft() }
    var showDiscard by remember(pagerToken) { mutableStateOf(false) }
    var checking by remember(pagerToken) { mutableStateOf(false) }
    var initialMirror by remember { mutableStateOf(true) }
    var maskBusy by remember { mutableStateOf(false) }
    var pendingMask by remember { mutableStateOf<PendingMask?>(null) }

    val modePager = key(pagerToken) {
        rememberPagerState(
            initialPage = if (group?.hasVideo == true) {
                RasterMode.Video.ordinal
            } else {
                RasterMode.Image.ordinal
            },
        ) { RasterMode.entries.size }
    }

    // ⚠️ **补丁（2026-12-04，miuix 修好后删除，改回 `selected = modePager.currentPage`）**
    //
    // `GlassSegmentedTabRow` 内部是 `LaunchedEffect(index, settleGeneration, tabs.size, gap)`
    // —— **双 key**：抬手时它的 `finally` 会 `settleGeneration++`（触发一次重启），而 pager
    // 滚过页面中点后 `index` 变又触发一次。第二次重启会打断第一次的 `Animatable.animateTo`
    // ⇒ 指示器表现为「滑一下、顿一下、再滑」（用户 2026-12-04 观察到，间隔极快）。
    // rc04 的 `GlassTabRow.kt` 与 rc03 逐字节相同，**上游未修**。
    //
    // 绕法：`selected` 用一个**点击时立即跟随**的本地状态 ⇒ `index` 与 `settleGeneration`
    // 同帧变化 ⇒ effect 只重启一次。用户自己滑动 pager 时仍由 `currentPage` 回灌。
    val pagerPage = modePager.currentPage
    var tabSelected by remember { mutableIntStateOf(pagerPage) }
    LaunchedEffect(pagerPage) { tabSelected = pagerPage }
    /** 当前视频文件名（组目录内）；null = 没有视频。 */
    var videoName by remember { mutableStateOf<String?>(null) }
    /** 打开时的视频快照 —— 取消（✕）时靠它判断本次导入的视频要不要删。 */
    var originalVideo by remember { mutableStateOf<String?>(null) }
    /** 正在导入（截取 + 抽帧）视频。 */
    var importingVideo by remember { mutableStateOf(false) }
    /** 正在跑视频景深生成。 */
    var runningVideoDepth by remember { mutableStateOf(false) }

    /**
     * 本组是否正在「视频性能优化」（转全关键帧 + 索引）。
     *
     * 状态源在 [KeyframeOptimizer] 而不是这里：优化是**导入成功就自动跑**的，
     * 也可能由另一页的应用闸门触发，页面局部布尔管不住它。
     */
    val optimizingGroupIds by KeyframeOptimizer.running.collectAsState()
    val optimizing = working?.id?.let { it in optimizingGroupIds } == true
    /**
     * 本次会话里**导入过的全部视频**（包含后来点了删除角标、`videoName` 已经归 null 的）。
     *
     * 为什么不能只看 `videoName`：用户删掉视频后 `videoName = null`，文件却还在盘上；
     * `finish` 若按 `videoName` 算孤儿，这个文件就永远留着。与图片的 `addedEver` 同一个思路。
     */
    val importedVideos = remember { mutableStateListOf<String>() }
    /** 两页的自然高度（px），给 `AdaptiveModeHeight` 算插值用；0 = 还没测到。 */
    var hImage by remember { mutableIntStateOf(0) }
    var hVideo by remember { mutableIntStateOf(0) }

    // 每次打开都重建一次工作副本：内容随 Dialog 关闭而销毁，不重建会拿到上上次的列表。
    LaunchedEffect(show, group?.id) {
        if (!show) return@LaunchedEffect
        val g = group ?: RasterStore.create(ctx)
        working = g
        names.clear()
        names.addAll(g.items)
        original.clear()
        original.addAll(g.items)
        addedEver.clear()
        selectedName = null
        cacheVersion++
        isNewGroup = group == null
        finished = false
        videoName = g.video
        originalVideo = g.video
        initialMirror = g.mirror
        importedVideos.clear()
        hImage = 0
        hVideo = 0
        // 打开视频组直接停在视频页；新建/图片组从图片页开始。
        modePager.scrollToPage(if (g.hasVideo) RasterMode.Video.ordinal else RasterMode.Image.ordinal)
    }

    /**
     * 写 `meta.json`。
     *
     * @param video 本次要记的视频文件名；null = 纯图片组（会把 meta 里的视频清掉）。
     *   `videoDepth` 不信内存里的布尔，**以景深文件实际存在为准**。
     */
    val busy = importing || importingVideo || runningTask != null || runningVideoDepth || maskBusy || checking

    fun persist(video: String? = videoName) {
        val g = working ?: return
        RasterStore.writeMeta(
            g.copy(
                items = names.toList(),
                video = video,
                // 2026-11-30：判据从 depth 改成 **alpha**（alpha 产出后 depth 立即删除）。
                // 渲染器读的也是 meta 的 `videoDepth` 字段，语义仍是"这组有景深"。
                videoDepth = video?.let { g.alphaFileOf(it)?.isFile == true } ?: false,
            ),
        )
    }

    /**
     * 收尾。[save]=false = **取消，什么都不存**（用户 2026-11-03）。
     *
     * | 场景 | ✕ 取消 | ✓ 保存 |
     * |---|---|---|
     * | 新建 | 整组目录删掉（连已导入的图） | 写 meta；空组则删目录 |
     * | 编辑 | 删掉本次**新导入的全部**文件（含已被移除的）；`meta.json` 原样不动 | 写 meta + 删「原有但被移除」+ 删「本次新增但被移除」 |
     *
     * ⚠️ 因此浮页里**不能即时写盘**：导入 / 删除行 / 拖拽排序都只改内存里的 [names]，
     * 真正的落盘与物理删除全部推迟到这一函数。
     */
    fun finish(save: Boolean = true) {
        // 多个关闭入口共用同一份草稿，收尾只执行一次。
        if (finished || busy) return
        finished = true
        val g = working
        if (g != null) {
            // 本次提交要保留的视频：只有「保存 + 停在视频页」才算。
            // 图片页点 ✔ ⇒ 视频一律丢弃（互斥在提交这一刻落地，2026-11-28 用户定）。
            val keepVideo = if (
                save && RasterMode.entries[modePager.currentPage] == RasterMode.Video
            ) {
                videoName
            } else {
                null
            }
            // 本次新导入、但最终没留下（含被删除角标清掉的）⇒ 收尾时删。
            // 原视频永远不在此列 —— 回滚要用。
            if (save && !depthDraft.commit(g, names, keepVideo)) {
                finished = false
                AppToast.show(ctx, "景深保存失败")
                return
            }
            depthDraft.clear(g)
            val dropVideos = importedVideos.filter { it != keepVideo }

            when {
                // ⚠️ 用**打开时的快照**，不是实时 `group` —— 第一次收尾后页面已把 editing 置 null。
                !save && isNewGroup -> RasterStore.deleteGroup(g)
                // 取消：本次导入的一个都不留。用 [addedEver] 而不是 `names - original` ——
                // 后者漏掉了"导入后又移除"的那些（它们既不在 names 也不在 original）。
                !save -> {
                    addedEver.forEach { RasterStore.deleteItem(g, it) }
                    dropVideos.forEach { RasterStore.deleteVideoFiles(g, it) }
                }
                // 视频组：`items` 为空是正常的，不能落到下面的「空组删目录」分支。
                keepVideo != null -> {
                    persist(keepVideo)
                    if (isNewGroup) {
                        val p = MaskPrefs(ctx)
                        p.setRasterGroupOrder(listOf(g.id) + p.rasterGroupOrder.filterNot { it == g.id })
                    }
                    // 互斥：图片一侧全部丢弃（本次导入的 + 原组里已有的）。
                    addedEver.forEach { RasterStore.deleteItem(g, it) }
                    original.forEach { RasterStore.deleteItem(g, it) }
                    // 本次导入的其它视频（换过好几个）全删。
                    dropVideos.forEach { RasterStore.deleteVideoFiles(g, it) }
                    // 换了视频 ⇒ 旧的三件套（本体 / 景深 / 封面）一起清掉。
                    originalVideo?.takeIf { it != keepVideo }?.let {
                        RasterStore.deleteVideoFiles(g, it)
                    }
                }
                names.isEmpty() -> RasterStore.deleteGroup(g)
                else -> {
                    persist(null)
                    // 新建的组排到第一个（2026-11-05）：顺序持久化在 `rasterGroupOrder` 里，
                    // 页面 onDismiss 的 reload 会按它重排。编辑已有组不动顺序。
                    // 用快照 isNewGroup（同 finish 开头的说明）。
                    if (isNewGroup) {
                        val p = MaskPrefs(ctx)
                        p.setRasterGroupOrder(listOf(g.id) + p.rasterGroupOrder.filterNot { it == g.id })
                    }
                    // 原有、且现在不在列表里 ⇒ 被移除
                    original.filterNot { it in names }.forEach { RasterStore.deleteItem(g, it) }
                    // 本次导入、但保存前又被移除 ⇒ 也不该留在磁盘上（2026-11-04 修）
                    addedEver.filterNot { it in names }.forEach { RasterStore.deleteItem(g, it) }
                    // 从视频组切回图片：原视频整套删掉（互斥），本次导入的也全删。
                    originalVideo?.let { RasterStore.deleteVideoFiles(g, it) }
                    dropVideos.forEach { RasterStore.deleteVideoFiles(g, it) }
                }
            }
        }
        onDismiss()
    }

    // 仅比较内容和设置。切换图片/视频标签、选中不同卡片不算修改。
    fun requestClose() {
        if (!show || finished || busy || showDiscard || pendingMask != null) return
        val g = working ?: return
        val current = names.toList()
        val before = original.toList()
        val video = videoName
        val previous = originalVideo
        checking = true
        scope.launch {
            val changed = g.mirror != initialMirror || withContext(Dispatchers.IO) {
                depthDraft.hasChanges(g, current, before, video, previous)
            }
            checking = false
            if (changed) showDiscard = true else finish(save = false)
        }
    }

    fun handlePicked(uris: List<Uri>) {
        // 选择器被关掉、一张都没选：什么都没发生，浮页保持打开。
        if (uris.isEmpty()) return
        val g = working ?: return
        // 兜底再截一刀：系统选择器那边已经按剩余空位限过张数了。
        val room = (MAX_ITEMS - names.size).coerceAtLeast(0)
        if (room == 0) return
        // ⚠️ 文件管理组件（DocumentsUI）**没有「最大张数」的 extra**（`EXTRA_ALLOW_MULTIPLE` 只是
        //    布尔开关）⇒ 用户能选 100 张，下面 `take(room)` 会静默丢掉多余的。相册组件走
        //    `EXTRA_PICK_IMAGES_MAX`，由 photopicker 卡死、不会超 —— 所以显式判模式，
        //    别让「文件管理组件」这句文案在相册路径上撒谎（2026-11-26 用户要求，只提示大概）。
        //    ⚠️ 已知不处理：`take(room)` 在判重之前截断 ⇒ 重复图会占配额（用户再点一次空槽即可补齐）。
        if (uris.size > room && ImagePick.isFileMode(ctx)) {
            AppToast.show(ctx, "文件管理组件返回图片数大于限制，部分图片未导入")
        }
        importing = true
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                // `keep = 当前列表` —— 已从列表移除、但文件还没删的那张**不参与判重**
                //（用户 2026-11-04：删掉后哈希没释放，同一张再也导不进来）。
                RasterStore.import(ctx, g, uris.take(room), keep = names.toList())
            }
            // SnapshotStateList 只能在主线程改。**这里不写盘** —— 等用户点 ✓ 才落盘，
            // 点 ✕ 时这些新导入的文件会被删掉（用户 2026-11-03：取消不存任何更改）。
            names.addAll(r.added)
            // 记一笔「本次导入过的」，收尾时用它清理"导入后又移除"的孤儿（见 [addedEver]）。
            addedEver.addAll(r.added)
            importing = false
            when {
                // 只有一张重复时说"这张"（用户 2026-11-04），多张才报数量。
                r.skipped == 1 -> AppToast.show(ctx, "这张图片已经在里面了")
                r.skipped > 1 -> AppToast.show(ctx, "已跳过 ${r.skipped} 张重复图片")
            }
        }
    }

    /**
     * 计算若干张图的「景深主体」并落缓存（2026-11-04；2026-11-05 补失败原因与首次下载等待）。
     *
     * 走 `AicrVision.segmentFile()` —— 直连小米澎湃 AI 引擎（`com.xiaomi.aicr`）做抠图，
     * 返回的 RGBA 抠像直接存成 `<图片名>.subject.png`。单张要跑几秒，
     * 所以**已有缓存的直接跳过**，只补还没算过的。
     *
     * 失败原因（`AicrVision.Result.detail`）会：
     * 1. 取第一条拼进 toast —— 系统 Toast 约两行，只放一句；
     * 2. 全部写进 `run_log.txt`（`RunLog`），用户可以直接把文件发回来。
     */
    fun compute(targets: List<String>, task: DepthTask) {
        val g = working ?: return
        if (runningTask != null || targets.isEmpty()) return
        haptic()
        runningTask = task
        scope.launch {
            var fresh = 0
            var cached = 0
            var waited = 0L
            /** 图名 → 结果（保持顺序，写 run_log 用）。 */
            val notes = LinkedHashMap<String, String>()
            for (name in targets) {
                val step = withContext(Dispatchers.IO) {
                    if (depthDraft.resolve(g.subjectFileOf(name)) != null) {
                        DepthStep(1, "已有缓存")
                    } else {
                        val file = g.fileOf(name)
                        // **直接把原图文件丢给 AICR**（不解码 / 不缩放 / 不重编码）。
                        // 兜底：万一服务不认这个格式或尺寸，再解一份位图走 PNG 中转。
                        val direct = AicrVision.segmentFile(ctx, file)
                        val directOk = direct.bitmap != null || direct.mask != null
                        var detail = direct.detail
                        var fallbackWait = 0L
                        val m = if (directOk) {
                            direct.bitmap ?: direct.mask
                        } else {
                            val src = RasterStore.decodeForMask(file)
                            if (src == null) {
                                detail = "${direct.detail}；原图也解不开（格式不支持或文件损坏）"
                                null
                            } else {
                                val fb = AicrVision.segment(ctx, src)
                                src.recycle()
                                fallbackWait = fb.waitedMs
                                val ok = fb.bitmap != null || fb.mask != null
                                detail = if (ok) {
                                    "直送失败（${direct.detail}），PNG 中转成功"
                                } else {
                                    "${direct.detail}；兜底也失败：${fb.detail}"
                                }
                                fb.bitmap ?: fb.mask
                            }
                        }
                        val wait = direct.waitedMs + fallbackWait
                        if (m == null) {
                            DepthStep(0, detail, wait)
                        } else if (depthDraft.writeSubject(g, name) { out ->
                                runCatching {
                                    out.outputStream().use { m.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                                }.getOrDefault(false)
                            }) {
                            DepthStep(2, direct.detail, wait)
                        } else {
                            DepthStep(0, "抠图成功但存盘失败（磁盘空间不足？）", wait)
                        }
                    }
                }
                when (step.code) {
                    1 -> {
                        cached++
                        notes[name] = "已有缓存"
                    }
                    2 -> {
                        fresh++
                        notes[name] = step.detail
                    }
                    else -> notes[name] = "失败：${step.detail}"
                }
                waited += step.waitedMs
            }
            runningTask = null
            cacheVersion++
            val failed = targets.size - fresh - cached
            val firstFail = notes.values
                .firstOrNull { it.startsWith("失败：") }
                ?.removePrefix("失败：")
            val msg = when {
                fresh == 0 && cached == 0 ->
                    "景深主体计算失败：${firstFail ?: "未知原因"}" +
                        if (failed > 1) "（共 $failed 张失败）" else ""
                fresh == 0 -> "$cached 张已有缓存"
                cached == 0 ->
                    "已计算 $fresh 张景深主体" +
                        if (waited >= 3000) "（首次下载等待 ${waited / 1000} 秒）" else ""
                else -> "已计算 $fresh 张，$cached 张已有缓存"
            }
            AppToast.show(ctx, msg, long = failed > 0)
            RunLog.append(
                ctx,
                "光栅壁纸 · 景深主体",
                buildList {
                    add("组 ${g.id}，目标 ${targets.size} 张（新算 $fresh / 缓存 $cached / 失败 $failed）")
                    notes.forEach { (n, v) -> add("$n → $v") }
                    if (waited > 0) add("等待 AI 模型合计 ${waited / 1000} 秒")
                },
                ok = failed == 0,
            )
        }
    }

    /** 删掉若干张的主体缓存（连旧格式的灰度遮罩）。用户 2026-11-04：不弹确认，点了就删。 */
    fun deleteSubjects(targets: List<String>, task: DepthTask) {
        val g = working ?: return
        if (targets.isEmpty() || runningTask != null) return
        haptic()
        runningTask = task
        scope.launch {
            val n = withContext(Dispatchers.IO) {
                targets.count { depthDraft.deleteSubject(g, it) }
            }
            runningTask = null
            cacheVersion++
            AppToast.show(ctx, if (n == 0) "没有可删除的景深主体" else "已删除 $n 张景深主体")
        }
    }

    // ───────────── 导入「遮罩 / 主体」（2026-11-04）─────────────
    //
    // 用户 2026-11-04：编辑 / 新建浮页里的「导入图片」改成「导入选中图片的遮罩或主体」，
    // 批量的「导入图片」完全交给**空槽（= 新建卡）**负责 —— 有几个空位选几张，满 16 张没有空槽。
    /** 点「导入遮罩或主体」时选中的那张（回调里要用，不能依赖那一刻的 `selectedName`）。 */
    var maskTarget by remember { mutableStateOf<String?>(null) }
    /** 尺寸不一致、等用户确认的那一次导入。 */

    /** 真正写盘（尺寸本来就一致，或用户点了「确定」）。 */
    fun applyMask(name: String, uri: Uri, kind: RasterStore.SubjectKind) {
        val g = working ?: return
        maskBusy = true
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                depthDraft.writeSubject(g, name) { out ->
                    RasterStore.applySubjectOf(ctx, g.fileOf(name), uri, kind, out)
                }
            }
            maskBusy = false
            cacheVersion++
            AppToast.show(
                ctx,
                when {
                    !ok -> "导入失败"
                    kind == RasterStore.SubjectKind.MASK -> "已导入遮罩"
                    else -> "已导入主体"
                },
            )
        }
    }

    /** 选完图：探测 → 判定 →（尺寸不一致就弹窗，否则直接写）。 */
    fun importMask(name: String, uri: Uri) {
        val g = working ?: return
        if (maskBusy) return
        maskBusy = true
        scope.launch {
            val probe = withContext(Dispatchers.IO) { RasterStore.probeSubject(ctx, g, name, uri) }
            maskBusy = false
            if (probe == null || probe.kind == RasterStore.SubjectKind.INVALID) {
                // 用户 2026-11-04 定死的文案（彩色 + 无 alpha = 判定不出来）。
                AppToast.show(ctx, "无法检测出该图片为遮罩或主体")
                return@launch
            }
            if (probe.sizeMatch) applyMask(name, uri, probe.kind)
            else pendingMask = PendingMask(name, uri, probe)
        }
    }

    val maskPicker = rememberLauncherForActivityResult(ImagePick.One()) { r ->
        val uri = ImagePick.consume(ctx, r).firstOrNull()
        val name = maskTarget
        maskTarget = null
        if (uri != null && name != null) importMask(name, uri)
    }

    // 系统控件里能选几张 = 剩余空位（用户 2026-11-03 要求）。
    // `PickMultipleVisualMedia` 的 maxItems 在构造时校验必须 > 1，只剩 1 个空位时退回单选。
    val room = (MAX_ITEMS - names.size).coerceAtLeast(0)
    val multiContract = remember(room) { ImagePick.Many(room.coerceAtLeast(2)) }
    val multiPicker = rememberLauncherForActivityResult(multiContract) { r ->
        handlePicked(ImagePick.consume(ctx, r))
    }
    val singlePicker = rememberLauncherForActivityResult(ImagePick.One()) { r ->
        handlePicked(ImagePick.consume(ctx, r))
    }

    // 新建流程：浮页与系统选图**同时**弹出（用户 2026-11-03）。
    //
    // ⚠️ **不能复用 `multiPicker`**（2026-11-04 的 bug：关掉浮页后第一次点新建，最多只能选 2 张）。
    //    原因：`room` 是由 `names.size` 现算的，而 `names` 要到下面的 `LaunchedEffect` 里才被清空；
    //    浮页刚打开的那一帧 `names` 还是**上一次残留**的（比如 2 张）⇒ 这一帧的 `multiContract`
    //    是 `maxItems = 2`。自动拉起就发生在这一帧：`rememberLauncherForActivityResult` 内部是
    //    `rememberUpdatedState(contract)`，还没重组过，拿到的仍是旧 contract。
    //    新建一定是**空组**（room 恒 = MAX_ITEMS），所以这条路径单独用一个固定的 contract。
    val freshContract = remember { ImagePick.Many(MAX_ITEMS) }
    val freshPicker = rememberLauncherForActivityResult(freshContract) { r ->
        handlePicked(ImagePick.consume(ctx, r))
    }

    // ───────────────────────── 视频导入（2026-11-28）─────────────────────────
    //
    // 选完 → **裁剪页**（`VideoTrimActivity`，2026-11-29 补）→ 拿回 `[trimIn, trimOut]`
    // → 容器级截取 + 抽首帧封面。截取和抽帧都在 IO 线程。
    fun importVideo(
        uri: Uri,
        trimInMs: Long,
        trimOutMs: Long,
        crop: SpatialCrop.Crop = SpatialCrop.DEFAULT,
    ) {
        val g = working ?: return
        if (importingVideo) return
        importingVideo = true
        scope.launch {
            // ⚠️ 这一步现在是**重编码**（不是 remux）：要按 `crop` 裁画幅并压到屏幕尺寸，
            //    6 秒片子约 2~4 秒。所以 `importingVideo` 会真的挂一会儿。
            val r = withContext(Dispatchers.IO) {
                RasterStore.importVideo(ctx, g, uri, trimInMs, trimOutMs, crop)
            }
            val cover = r.cover
            if (r.error != null || cover == null) {
                importingVideo = false
                cover?.recycle()
                AppToast.show(ctx, r.error ?: "视频导入失败", long = true)
                return@launch
            }
            val ok = withContext(Dispatchers.IO) {
                RasterStore.saveVideoCover(g, r.name, cover)
            }
            runCatching { cover.recycle() }
            if (!ok) {
                withContext(Dispatchers.IO) { RasterStore.deleteVideoFiles(g, r.name) }
                importingVideo = false
                AppToast.show(ctx, "封面写入失败", long = true)
                return@launch
            }
            // 记进"本次导入过"的名单：换视频 / 点删除 / 点 ✕ 都靠它清孤儿文件。
            // ⚠️ 不能在这里顺手删上一个 —— 收尾时统一按名单删，逻辑只有一处。
            importedVideos.add(r.name)
            // 时长写进 working：`persist()` 是基于 working 做的 copy，
            // 不更新这里 meta 就记不到 `videoDurationMs`，二级页胶囊会退化成只有「视频」。
            val saved = g.copy(
                video = r.name,
                videoDurationMs = minOf(r.durationMs, MAX_VIDEO_MS),
            )
            working = saved
            videoName = r.name
            importingVideo = false
            // `r.durationMs` 现在是**截出来那一段**的长度（不是原片），见 `RasterStore.importVideo`
            AppToast.show(
                ctx,
                "已选择视频（${String.format(java.util.Locale.US, "%.1f", r.durationMs / 1000f)} 秒）",
            )
            // **导入成功就静默优化**（2026-11-29 用户定）：转码+索引几秒的事，用户一般感知不到。
            // 失败也**不打扰**（只写 RunLog）—— 真正的闸门在「应用」那一步，那时才提示。
            // 任务不挂本页面的 scope（`KeyframeOptimizer` 自带），用户此刻点 ✔ 退出也会跑完。
            KeyframeOptimizer.ensure(ctx, saved, r.name) { ok2, why ->
                if (!ok2) Log.w("HX-RASTER", "自动优化未完成：$why")
            }
        }
    }

    // 选完先让用户裁一段（1~6 秒），拿到区间再导入。
    // 待裁剪的 uri 暂存这里 —— `StartActivityForResult` 的回调拿不到原始 intent。
    var pendingVideoUri by remember { mutableStateOf<Uri?>(null) }
    val trimLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { res ->
        val uri = pendingVideoUri
        pendingVideoUri = null
        if (res.resultCode == android.app.Activity.RESULT_OK && uri != null) {
            val data = res.data
            val inMs = data?.getLongExtra(VideoTrimActivity.RESULT_IN, 0L) ?: 0L
            val outMs = data?.getLongExtra(VideoTrimActivity.RESULT_OUT, MAX_VIDEO_MS)
                ?: MAX_VIDEO_MS
            // 画幅：裁剪页给出的 uv 中心 + 额外放大（`SpatialCrop` 同一个模型）
            val crop = SpatialCrop.clamp(
                SpatialCrop.Crop(
                    cx = data?.getFloatExtra(VideoTrimActivity.RESULT_CX, 0.5f) ?: 0.5f,
                    cy = data?.getFloatExtra(VideoTrimActivity.RESULT_CY, 0.5f) ?: 0.5f,
                    zoom = data?.getFloatExtra(VideoTrimActivity.RESULT_ZOOM, 1f) ?: 1f,
                ),
            )
            importVideo(uri, inMs, outMs, crop)
        }
    }

    val videoPicker = rememberLauncherForActivityResult(ImagePick.Video()) { r ->
        val uri = ImagePick.consume(ctx, r).firstOrNull()
        if (uri != null) {
            pendingVideoUri = uri
            runCatching { trimLauncher.launch(VideoTrimActivity.intent(ctx, uri)) }
                .onFailure {
                    // 拉不起来（极少数 ROM 拦隐式 Activity）⇒ 退回"整段前 6 秒"，别让用户无从下手
                    pendingVideoUri = null
                    importVideo(uri, 0L, MAX_VIDEO_MS)
                }
        }
    }

    /**
     * 视频景深生成（2026-11-28），两步：
     *
     * 1. **aod 侧**跑 `video_segment` 出 `depth.mp4`（包名白名单，只能借它的身份）；
     * 2. **本进程**把 `depth.mp4` 的 gpmd 轨解成灰度 h264 `alpha.mp4`
     *    （纯 Kotlin RLE + MediaCodec，见 `DepthVideoTranscoder`）。
     *
     * 第 2 步不依赖任何 native 库，也不需要 aod —— 算法是从 `libfastplayer.so` 逆出来的。
     */
    fun computeVideoDepth() {
        val g = working ?: return
        val v = videoName ?: return
        if (runningVideoDepth) return
        haptic()
        runningVideoDepth = true
        scope.launch {
            // 2026-11-30：判据从 **depth** 改成 **alpha**。
            // alpha 一产出就把 depth 删掉（一份 1200×2670/6s 的 depth 约 62MB，渲染只用 alpha），
            // 所以「有没有景深」= 「有没有 alpha」。depth 只剩一种合法来源：上一轮 alpha 转码
            // 失败留下的（成功即删）—— 那种情况跳过 aod，直接补转码。
            if (g.alphaFileOf(v)?.let(depthDraft::resolve) != null) {
                runningVideoDepth = false
                AppToast.show(ctx, "视频景深已就绪（要重算请先「删除视频景深」）")
                return@launch
            }
            val output = depthDraft.videoOutput(g)
            val depth = g.depthFileOf(v)?.let(depthDraft::resolve)
            if (depth == null) {
                val err = withContext(Dispatchers.IO) { RasterStore.requestVideoDepth(ctx, g, v, output) }
                if (err != null) {
                    runningVideoDepth = false
                    AppToast.show(ctx, err, long = true)
                    RunLog.append(
                        ctx,
                        "光栅壁纸 · 视频景深",
                        listOf("组 ${g.id}，视频 $v", "aod 生成失败：$err"),
                        ok = false,
                    )
                    return@launch
                }
            }
            // depth.mp4 已就绪 → 本进程转码灰度 alpha（几秒）
            // ⚠️ **必须 `allKeyframes = true`**（2026-11-29）：倒放是逐帧后退，alpha 轨若还是
            //    GOP30，每步都要从前一个同步帧解起（~75ms），会把主视频全关键帧省下的全吃掉。
            //    以前靠用户手动点「优化播放」补转，按钮删了就没人补了。
            val tr = withContext(Dispatchers.IO) {
                RasterStore.buildAlphaVideo(output, v, allKeyframes = true, source = depth ?: output.depthFileOf(v))
            }
            runningVideoDepth = false
            cacheVersion++
            if (tr.ok) {
                // **alpha 确定产出 ⇒ depth 立刻删**（2026-11-30 用户定）。
                // depth 是 `video_segment` 的原始产物（62MB 量级），渲染链一个字节都不读它，
                // 留着纯占空间；真删失败也无所谓（下次算之前会被 alpha 判据挡住）。
                runCatching { output.depthFileOf(v)?.delete() }
                depthDraft.recordVideo(g, v, output)
                AppToast.show(
                    ctx,
                    "视频景深已生成",
                )
            } else {
                // alpha 没成 ⇒ **depth 必须留着**：下次点只补转码，不用再让 aod 算一遍
                AppToast.show(ctx, "景深已生成，但 alpha 转码失败：${tr.msg}", long = true)
            }
            RunLog.append(
                ctx,
                "光栅壁纸 · 视频景深",
                buildList {
                    add("组 ${g.id}，视频 $v")
                    add("aod 生成：成功")
                    add(
                        if (tr.ok) {
                            "alpha 转码：${tr.frames} 帧 / ${tr.bytes / 1024} KB / ${tr.elapsedMs} ms"
                        } else {
                            "alpha 转码失败：${tr.msg}"
                        },
                    )
                },
                ok = tr.ok,
            )
        }
    }

    // ⚠️ 新建时**不再自动拉起系统选择器**（2026-11-28 用户定）：
    // 以前只有图片一种形态，自动弹是对的；现在多了视频，一上来就弹「图片」等于替用户做了选择。
    // 现在停在图片页，用户自己点空槽（选图）或切到视频页点空卡（选视频）。

    // 玻璃浮页（miuix 0.9.5）：窗口级 WindowBottomSheet → 同层级 GlassBottomSheet。
    // ⚠️ 它是 overlay（`renderInRootScaffold = true`），靠 Scaffold 的 popupHost 渲染，
    // 所以调用点必须在 Scaffold 子树内（本函数由 RasterWallpaperPage 在页面 content 里调）。
    // 采样层用 [LocalPageBackdrop]：popupHost 不在 `layerBackdrop` 子树里，浮页不会被录进去。
    GlassBottomSheet(
        onDismissRequest = { requestClose() },
        modifier = groupSheetHandleBlocker(),
        allowDismiss = !busy && !showDiscard,
        enableNestedScroll = false,
        show = show,
        backdrop = LocalPageBackdrop.current,
        // **必须显式 true**（2026-11-30 rc03 升级后）：rc03 的 `progressiveBlur = false` 分支在
        // provider 之前就 `return`，**不 provide `LocalGlassHeaderContext`** ⇒ `headerBottomContent`
        // 里的 `GlassSegmentedTabRow` 取值退化成 `headerContext?.backdrop ?: backdrop`，
        // 采样源会跳过浮页、只剩页面 ⇒ 看起来像贴在二级页上的独立控件（真机已复现）。
        // 同页的 Alive 浮页没有 header 内玻璃控件，仍跟默认 false。
        progressiveBlur = true,
        title = if (group == null) "新建光栅壁纸组合" else "编辑光栅壁纸组合",
        // **横向 12dp**（2026-11-28 用户定）：这是 rc01 的默认值。
        // 之前恢复成 24dp 是为了拿回 beta01 的观感，现在改成「12 + 各处自补 12」：
        //
        // - pager 两页各 `padding(horizontal = 12.dp)` ⇒ 卡片/视频卡距屏边仍是 24
        // - TabRow、标题栏两颗按钮同样各补 12 ⇒ 视觉位置一个像素都没动
        // - 唯一的变化：**两页之间多出 24dp**（图片页右 12 + 视频页左 12）
        //
        // 为什么不用 `pageSpacing`：它是单边的（停靠时一侧空 24、另一侧贴边），
        // 而这样补出来的是对称间距，停在哪一页两边都是 24。
        insideMargin = DpSize(12.dp, 0.dp),
        // 两颗按钮各补 12：`insideMargin` 从 24 降到 12 后，靠这里把圆心推回原位
        // （标题是居中的，不受影响；见 `TitleAndActionsRow` 的 CenterStart/CenterEnd/Center）。
        startAction = {
            Box(Modifier.padding(start = 12.dp)) {
                IconButton(onClick = { haptic(); requestClose() }) {
                    SheetActionIcon(SheetIconKind.Close, "关闭")
                }
            }
        },
        endAction = {
            Box(Modifier.padding(end = 12.dp)) {
                IconButton(onClick = {
                haptic()
                if (RasterMode.entries[modePager.currentPage] == RasterMode.Video) {
                    // 视频模式：没选视频不许提交（2026-11-28 用户指定文案）。
                    if (videoName == null) {
                        AppToast.show(ctx, "还没有选择视频")
                    } else {
                        finish()
                    }
                } else {
                    // 下限 2 张（2026-11-03 定；上限 2026-11-13 升到 16）：不到两张不许提交。
                    // **新建和编辑走同一条判定** —— 编辑时删到只剩 1 张（或删空）也一样拦住，
                    // 不会顺手把整组删掉（用户 2026-11-04 要求）。
                    if (names.size < MIN_ITEMS) {
                        AppToast.show(ctx, "至少选择两张壁纸")
                    } else {
                        finish()
                    }
                }
            }) {
                SheetActionIcon(SheetIconKind.Check, "完成")
            }
            }
        },
        // 「图片 / 视频」切换条（2026-11-28）。
        //
        // ⚠️ 必须放在 `headerBottomContent` 里，**不是 content 里** —— 这是层级正确的前提：
        //    header 的组件由 `GlassBottomSheet` 通过 `LocalGlassHeaderContext` 提供 backdrop
        //    （= 浮页场景：页面 + 浮页），而 content 里我们自己传页面 backdrop 时，
        //    采样会**跳过浮页**这一层 ⇒ 看起来像贴在二级页上的独立控件。
        //    放进 header 后它和标题栏同层同源，观感一致。
        //    另外 header 的 Column 自带 `insideMargin` 横向内边距，和卡片流左右天然对齐。
        headerBottomContent = {
            RasterModeTabRow(
                // 补丁：本地状态（见 `modePager` 下方的注释），miuix 修好后改回 `modePager.currentPage`。
                selected = tabSelected,
                // ⚠️ 用 miuix 的 `springAnimateToPage`（`PagerNavigationSpringSpec`），
                //    不能用 `animateScrollToPage` —— 后者是 Foundation 默认弹簧，比主界面快一截。
                onSelect = {
                    // 补丁配套：先改本地状态（与抬手同帧），再驱动 pager。
                    tabSelected = it
                    scope.launch { modePager.springAnimateToPage(it) }
                },
                backdrop = LocalPageBackdrop.current,
                // 横向 12：`insideMargin` 从 24 改成 12 后，靠这里补回原位（2026-11-28）。
                // 纵向的 12 是卡片流到 tabrow 的间距（用户 2026-11-28 定）。
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 0.dp)
                    .padding(bottom = 12.dp),
            )
        },
    ) { innerPadding ->
    // 本页**显式** `progressiveBlur = true`（原因见上面调用点）⇒ 标题栏是覆盖式
    // （`overlayHeader = true`），`PaddingValues.top` = 实测 header 高度，内容必须自己吃，
    // 否则卡片流会顶到标题栏下面（rc01 起的老坑）。
    // 封面分批出图（2026-11-13）：打开瞬间只解前几张，其余按批次补（见 COVER_* 常量）。
    // 状态放 content 内部 ⇒ Dialog 销毁即丢，下次打开重新从第一批开始（这正是要的）。
    BackHandler(enabled = show && !showDiscard && pendingMask == null) { requestClose() }
    GroupDiscardDialog(showDiscard, onCancel = { showDiscard = false }) {
        showDiscard = false
        finish(save = false)
    }
    var readyCount by remember { mutableIntStateOf(COVER_FIRST_BATCH) }
    LaunchedEffect(Unit) {
        var n = COVER_FIRST_BATCH
        while (n < MAX_ITEMS) {
            delay(COVER_BATCH_MS)
            n = (n + COVER_BATCH).coerceAtMost(MAX_ITEMS)
            readyCount = n
        }
    }
    // 槽位尺寸 = 卡片流**中间态卡片**的 80%（用户 2026-11-04 定）。
    // 卡宽 = 屏宽 × 0.45，所以槽宽 = 屏宽 × 0.45 × 0.8；高度按屏幕比例 = 竖屏预览。
    val screen = rememberScreenSizePx()
    val density = LocalDensity.current
    val slotWPx = screen.width * CARD_WIDTH_RATIO * SLOT_SCALE
    val slotW: Dp = with(density) { slotWPx.toDp() }
    val slotH: Dp = with(density) {
        (slotWPx * screen.height / screen.width).toDp()
    }
    // 圆角 = 系统屏幕圆角 × 卡宽比（2026-11-27）。
    val radius: Dp = with(density) { rememberCardRadiusPx(slotWPx, screen.width.toFloat()).toDp() }
    // 卡片底色（暗色下比浮页底亮一档，见 rememberCardSurface 的注释）。
    val surfaceColor = rememberGlassCardSurface()

    // 翻页手感与主界面同一套（miuix `PagerNavigationSpringSpec` + `pagerGestureOverride`）。
    // ⚠️ `PagerDefaults.flingBehavior` 是 @Composable（内部自带 remember），不能再包一层 remember。
    val modeFling = PagerDefaults.flingBehavior(
        state = modePager,
        snapAnimationSpec = PagerNavigationSpringSpec,
    )

    /**
     * 视频景深是否已生成。
     *
     * 以**文件实际存在**为准（不信任何内存布尔）；`cacheVersion` 是刷新键 ——
     * 生成 / 删除完成后 +1，这里会重算，按钮的可用状态跟着变。
     *
     * ⚠️ 2026-11-30 起看的是 **alpha**：alpha 一产出就把 `depth.mp4` 删掉（渲染只用 alpha）。
     */
    val hasVideoDepth = remember(cacheVersion, videoName, working) {
        videoName?.let { working?.alphaFileOf(it) }?.let(depthDraft::resolve) != null
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            // 覆盖式标题栏留出的 top（本页显式 progressiveBlur = true，必须吃）。
            .padding(innerPadding)
            // 底部留白与悬浮底栏一致（NavBarBottomGap = 26dp）。
            .padding(bottom = NavBarBottomGap),
    ) {
        // 两页并铺滚动 + 高度**跟手**插值（用户 2026-11-28 定：图片 1、视频 0.5，滚一半就 0.75）。
        //
        // ⚠️ `wrapContentHeight(unbounded = true)` 是必须的：pager 要按子页**自然高度**测量，
        //    否则动态高度会把图片页压扁 —— 完整理由见 `AdaptiveModeHeight` 的注释。
        // ⚠️ `beyondViewportPageCount = 1` 也是必须的：两页都得参与测量，否则视频页的高度测不到。
        AdaptiveModeHeight(pager = modePager, hImage = hImage, hVideo = hVideo) {
            HorizontalPager(
                state = modePager,
                modifier = Modifier
                    .fillMaxWidth()
                    .wrapContentHeight(unbounded = true)
                    .pagerGestureOverride(pagerState = modePager, flingBehavior = modeFling),
                beyondViewportPageCount = 1,
                verticalAlignment = Alignment.Top,
            ) { page ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        // 每页左右各 12：配合 `insideMargin = 12`，内容距屏边仍是 24，
                        // 而相邻两页之间空出 12 + 12 = 24（2026-11-28 用户定）。
                        // 顺序要在 `onSizeChanged` 之前 —— 测到的是缩进后的尺寸，高度不受影响。
                        .padding(horizontal = 12.dp)
                        .onSizeChanged {
                            if (page == 0) hImage = it.height else hVideo = it.height
                        },
                ) {
                    if (page == 0) {
                        // ⚠️ 下面这一整段是**原图片页原样搬进来**的（缩进没重排，
                        //    为的是把 diff 风险压到最小 —— 逻辑一个字没动）。
                        Column(Modifier.fillMaxWidth()) {
        // ── 槽位行 ──（2026-11-04）
        // `Row + horizontalScroll`，**不用 LazyRow**：它的 scroll anchoring 和 `animateItem`
        // 会跟"拖拽里自己 scrollBy"互相修正 —— 表现为「拖到第一时列表跳到最后」
        // 「端点自动滚时首/末卡闪烁」。Row 的布局顺序在拖拽期间完全不动，没有二次修正。
        //
        // ## 位置模型（整套拖拽的地基）
        // 每张图有一个**浮点槽位** `vig`，它的可视位置恒等于 `vig × step`：
        //
        //     translationX = (vig − index) × step
        //
        // 注意 `index` 只出现在**补偿项**里 ⇒ **重排 `names` 在视觉上是空操作**
        // （index 变了，translation 同步补回来）。所以「让位动画」只剩一件事：
        // 把受影响卡的 `vig` 动到它的新 index。也不会再出现「换位后先闪回旧位置」。
        val scroll = rememberScrollState()
        // 每张图一个浮点槽位（按**文件名**存）。普通 HashMap + MutableFloatState：
        // 只在绘制阶段读 ⇒ 写它只触发重绘，不触发重组。
        val vigs = remember { HashMap<String, MutableFloatState>() }
        var dragName by remember { mutableStateOf<String?>(null) }
        // 被拖卡左边缘在**整条带子**里的 x（px，内容坐标）。
        var dragX by remember { mutableFloatStateOf(0f) }
        // 手指在**视口**里的 x —— 自动滚动按它判边缘（按卡片判会让"仅长按"就把列表弹走）。
        var pointerX by remember { mutableFloatStateOf(0f) }
        // 手指真的动过之后才允许自动滚动。
        var dragMoved by remember { mutableStateOf(false) }
        val stepPx = with(density) { (slotW + SLOT_GAP).toPx() }
        val edgePx = with(density) { DRAG_EDGE.toPx() }
        val slowPx = with(density) { DRAG_SLOW.toPx() }
        val fastPx = with(density) { DRAG_FAST.toPx() }
        // 删除钮圆顶会探出卡片 ⇒ 行要比卡片高一点（**不能靠 Modifier.padding 缩 viewport**）。
        val badgePad = cardBadgeOverflow(slotW)

        fun vigOf(name: String, index: Int): MutableFloatState =
            vigs.getOrPut(name) { mutableFloatStateOf(index.toFloat()) }

        /** 跨过半格就重排 —— 视觉上是空操作，只是让"洞"跟着走、其余卡开始让位。 */
        fun reorderLive(name: String) {
            val at = names.indexOf(name)
            if (at < 0) return
            val to = (dragX / stepPx).roundToInt().coerceIn(0, names.lastIndex)
            if (to != at) names.add(to, names.removeAt(at))
        }

        /** 松手：`vig` 停在手指处，`dragName = null` 之后由 LaunchedEffect 动到最近的槽位。 */
        fun release() {
            dragMoved = false
            dragName = null
        }

        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val viewportPx = constraints.maxWidth.toFloat()

            // 拖到边缘**自动横向滚动**：手指进左右 40dp 才滚，越深越快。
            // 滚多少就把 `dragX` 补回多少，卡片才会一直贴着手指。
            LaunchedEffect(dragName) {
                val n = dragName ?: return@LaunchedEffect
                while (dragName == n) {
                    withFrameNanos { }
                    if (!dragMoved) continue
                    val depth = when {
                        pointerX < edgePx -> edgePx - pointerX
                        viewportPx - pointerX < edgePx -> edgePx - (viewportPx - pointerX)
                        else -> 0f
                    }
                    if (depth <= 0f) continue
                    val dir = if (pointerX < edgePx) -1f else 1f
                    val t = (depth / edgePx).coerceIn(0f, 1f)
                    val before = scroll.value
                    scroll.scrollBy(dir * (slowPx + (fastPx - slowPx) * t))
                    // `ScrollState.value` 是整像素 ⇒ 差值也是 Int，补回时转 Float。
                    val moved = (scroll.value - before).toFloat()
                    if (moved != 0f) {
                        dragX = (dragX + moved).coerceIn(0f, names.lastIndex * stepPx)
                        vigOf(n, names.indexOf(n)).floatValue = dragX / stepPx
                        reorderLive(n)
                    }
                }
            }

            // 滚动视口是这层 Box；Row 才是内容。
            // ⚠️ 末尾留白写在 **Row 自己的 `padding(end)`** 上 —— 此时它计入**内容宽度**，
            //    滚动到底时末卡右边缘离内容右边界只剩徽标探出的那一点（≈6.8dp，看起来就是贴边）；
            //    写在 `horizontalScroll` 外面只会把**视口**缩小，内容照样贴死、徽标照样被切。
            //    之前用 `Spacer(badgePad)` + `spacedBy` 会白多出 12dp（用户 2026-11-04 指出右端没贴边）。
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(slotH + badgePad * 2)
                    .horizontalScroll(scroll),
                contentAlignment = Alignment.CenterStart,
            ) {
                // 卡内序号胶囊的「封面」标记（2026-11-13 用户要求）：
                // 序号 = 槽位下标 + 1；**归位点那张**额外带「封面」二字（15 张 + 关镜像 ⇒ `8 封面`）。
                // 归位点口径与渲染链**同一个函数**（`RasterGlCore.baseOf`）：镜像开 / 不足 3 张 ⇒ 第 1 张，
                // 镜像关 + ≥3 张 ⇒ 中点。拖动换位时 `i` 变 ⇒ 胶囊随 `names` 顺序实时更新。
                val baseIdx = RasterGlCore.baseOf(names.size, working?.mirror ?: true)
                Row(
                    modifier = Modifier.padding(end = badgePad),
                    horizontalArrangement = Arrangement.spacedBy(SLOT_GAP),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for (i in 0 until MAX_ITEMS) {
                        val name = names.getOrNull(i)
                        val dragging = name != null && name == dragName
                        val vig = name?.let { vigOf(it, i) }
                        // ⚠️ `key(name)` 必须要有：不加的话换位后"第 i 个组合槽"会直接换一份内容，
                        //    状态（封面解码 / 徽标动画 / 手势节点）全串到别的图上 —— 这就是抽搐。
                        key(name ?: "empty@$i") {
                            // 它的 index 变了 ⇒ 把 `vig` 动到新位置，**这就是让位动画**。
                            // 被拖的那张跳过：它的 `vig` 由手指直接写，不能同时被动画抢。
                            LaunchedEffect(i, dragging) {
                                if (vig == null || dragging) return@LaunchedEffect
                                animate(
                                    initialValue = vig.floatValue,
                                    targetValue = i.toFloat(),
                                    animationSpec = tween(durationMillis = SLOT_MOVE_MS),
                                ) { v, _ -> vig.floatValue = v }
                            }
                            SlotCard(
                                file = name?.let { working?.fileOf(it) },
                                slotW = slotW,
                                slotH = slotH,
                                radius = radius,
                                selected = name != null && name == selectedName,
                                surface = surfaceColor,
                                // 分批出图：还没轮到这一张就先只画底色（见 COVER_* 常量）。
                                loadCover = i < readyCount,
                                // 序号胶囊：空槽（新建卡）**不显示**（用户明确「新建卡不用加」）。
                                badgeText = if (name == null) {
                                    null
                                } else if (i == baseIdx) {
                                    "${i + 1} 封面"
                                } else {
                                    "${i + 1}"
                                },
                                modifier = Modifier
                                    .zIndex(if (dragging) 1f else 0f)
                                    .graphicsLayer {
                                        // 绘制阶段读 `vig` ⇒ 拖拽/让位期间只重绘、不重组、不重排布局。
                                        translationX =
                                            if (vig == null) 0f else (vig.floatValue - i) * stepPx
                                    }
                                    .then(
                                        if (name == null) {
                                            Modifier
                                        } else {
                                            Modifier.pointerInput(name) {
                                                detectDragGesturesAfterLongPress(
                                                    onDragStart = { at0 ->
                                                        haptic()
                                                        val at = names.indexOf(name)
                                                        if (at < 0) {
                                                            return@detectDragGesturesAfterLongPress
                                                        }
                                                        // 长按即选中（用户 2026-11-04）。
                                                        selectedName = name
                                                        dragName = name
                                                        dragMoved = false
                                                        dragX = at * stepPx
                                                        vigOf(name, at).floatValue = at.toFloat()
                                                        // 手指在视口里的 x = 该槽位左边 + 手指在卡内的 x。
                                                        pointerX = at * stepPx - scroll.value + at0.x
                                                    },
                                                    onDrag = { change, drag ->
                                                        change.consume()
                                                        dragMoved = true
                                                        pointerX += drag.x
                                                        // 左右都是墙：0 = 行首；lastIndex = 最后一张有图的卡。
                                                        dragX = (dragX + drag.x)
                                                            .coerceIn(0f, names.lastIndex * stepPx)
                                                        vigOf(name, names.indexOf(name)).floatValue =
                                                            dragX / stepPx
                                                        reorderLive(name)
                                                    },
                                                    onDragEnd = { release() },
                                                    onDragCancel = { release() },
                                                )
                                            }
                                        },
                                    ),
                                onClick = {
                                    if (name == null) {
                                        // 空槽 = **唯一的批量导入入口**（用户 2026-11-04）：
                                        // 有几个空位选几张；只剩 1 个空位时退回单选
                                        //（`PickMultipleVisualMedia` 构造要求 maxItems > 1）。
                                        haptic()
                                        val req = PickVisualMediaRequest(
                                            ActivityResultContracts.PickVisualMedia.ImageOnly,
                                        )
                                        if (room <= 1) singlePicker.launch(req) else multiPicker.launch(req)
                                    } else {
                                        // 有图 = 切换选中（**单选**）：点别的替换，点自己取消。
                                        haptic()
                                        selectedName = if (selectedName == name) null else name
                                    }
                                },
                                onRemove = {
                                    haptic()
                                    val at = names.indexOf(name)
                                    if (at >= 0) names.removeAt(at)
                                    if (selectedName == name) selectedName = null
                                    cacheVersion++
                                },
                            )
                        }
                    }
                }
            }
        }

        // ── 左右镜像展示 ──（2026-11-13 用户要求）
        //
        // 位置：槽位行下方、景深按钮上方（与 Alive 编辑浮页「桌面与锁屏一致」同一套排版）。
        // 语义：开 = 归位点第 1 张、左右两侧沿同一序列往后翻（= 加这个选项之前的行为）；
        //       关 = 归位点取中点、两侧各走半边。详见 `RasterGlCore.baseOf`。
        // 「至少三张才可关」：不足 3 张时中点没有意义 ⇒ 置灰、强制显示为开；
        // 用户原来存的「关」不动，加回第 3 张自动恢复。
        //
        // 容器照 `AliveGroupSheet` 那三行：**看不见的卡片** —— `squircleClip(16dp)` 把 ripple
        // 裁成卡片形，底色 = miuix `Button` 的默认容器色 `secondaryVariant`（= 下面「计算选中景深」
        // 那些按钮的灰）。2026-11-13 用户指正：第一版只写了 Row，没有这层卡片。
        val mirrorEnabled = names.size >= MIN_MIRROR_ITEMS
        val mirrorChecked = if (mirrorEnabled) (working?.mirror ?: true) else true
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp)
                .squircleClip(16.dp)
                .background(rememberGlassCardSurface())
                .clickable(enabled = mirrorEnabled) {
                    haptic()
                    val g = working ?: return@clickable
                    working = g.copy(mirror = !g.mirror)
                },
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "左右镜像展示",
                        style = MiuixTheme.textStyles.headline1,
                        // 不可点时标题一起变淡（照 Alive 浮页：只灰开关会显得文字还能点）。
                        color = if (mirrorEnabled) {
                            Color.Unspecified
                        } else {
                            MiuixTheme.colorScheme.onSurfaceVariantSummary
                        },
                    )
                    Text(
                        text = "至少选三张图片才可关闭",
                        style = MiuixTheme.textStyles.body2,
                        // ⚠️ 不要 `copy(alpha = 1f)`：`onSurfaceVariantSummary` 自带约 60% 的黑。
                        color = if (mirrorEnabled) {
                            MiuixTheme.colorScheme.onSurfaceVariantSummary
                        } else {
                            MiuixTheme.colorScheme.disabledOnSurface
                        },
                    )
                }
                Switch(
                    checked = mirrorChecked,
                    onCheckedChange = { on ->
                        haptic()
                        val g = working ?: return@Switch
                        working = g.copy(mirror = on)
                    },
                    enabled = mirrorEnabled,
                )
            }
        }

        // ── 景深主体 ──（2026-11-04）
        // 两行两列：上排「选中」的计算 + 删除，下排「所有」的计算 + 删除。
        // 行距 = 列距 = 12dp；样式 = 常规按钮底 + 彩色字（计算 primary / 删除 error）。
        val cachedNames = remember(cacheVersion, names.toList()) {
            working?.let { g -> names.filter { depthDraft.resolve(g.subjectFileOf(it)) != null } } ?: emptyList()
        }
        val sel = selectedName
        val selCached = sel != null && sel in cachedNames
        val selUncached = sel != null && sel !in cachedNames && sel in names
        val anyUncached = names.any { it !in cachedNames }
        val anyCached = cachedNames.isNotEmpty()
        val idle = !busy && !showDiscard

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            DepthButton(
                text = "计算选中景深",
                tint = MiuixTheme.colorScheme.primary,
                enabled = idle && selUncached,
                running = runningTask == DepthTask.ComputeSelected,
                modifier = Modifier.weight(1f),
                onClick = { sel?.let { compute(listOf(it), DepthTask.ComputeSelected) } },
            )
            DepthButton(
                text = "删除选中景深",
                tint = MiuixTheme.colorScheme.error,
                enabled = idle && selCached,
                running = runningTask == DepthTask.DeleteSelected,
                modifier = Modifier.weight(1f),
                onClick = { sel?.let { deleteSubjects(listOf(it), DepthTask.DeleteSelected) } },
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            DepthButton(
                text = "计算所有景深",
                tint = MiuixTheme.colorScheme.primary,
                enabled = idle && anyUncached,
                running = runningTask == DepthTask.ComputeAll,
                modifier = Modifier.weight(1f),
                onClick = { compute(names.toList(), DepthTask.ComputeAll) },
            )
            DepthButton(
                text = "删除所有景深",
                tint = MiuixTheme.colorScheme.error,
                enabled = idle && anyCached,
                running = runningTask == DepthTask.DeleteAll,
                modifier = Modifier.weight(1f),
                onClick = { deleteSubjects(names.toList(), DepthTask.DeleteAll) },
            )
        }

        // 用户 2026-11-04：批量的「导入图片」**整块删掉** —— 入口只留空槽（新建卡），
        // 满 16 张时没有空槽，也就不需要「已到上限」的提示。
        // 这里换成本次需求的主角：给**选中的那一张**导入 / 更换遮罩或主体。
        val selHasSubject = sel != null && sel in cachedNames
        GlassDialogButton(
            onClick = {
                haptic()
                maskTarget = selectedName
                maskPicker.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                )
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp),
            enabled = idle && selectedName != null,
            role = GlassDialogButtonRole.Primary,
        ) {
            Text(
                text = when {
                    maskBusy -> "处理中…"
                    selHasSubject -> "更换选中图片的遮罩或主体"
                    else -> "导入选中图片的遮罩或主体"
                },
                style = MiuixTheme.textStyles.button,
            )
        }

        // 「尺寸与壁纸不一致」（照搬 `MaskDetailActivity` 那条，用户 2026-11-04 要求）。
        // 正文按探测结果区分「遮罩 / 主体」；「确定」= 继续（遮罩天然缩放到原图、主体显式缩放）。
        val pm = pendingMask
        AppGlassDialog(
            title = "尺寸与壁纸不一致",
            summary = if (pm == null) "" else {
                val what = if (pm.probe.kind == RasterStore.SubjectKind.MASK) "遮罩" else "主体"
                "所选$what ${pm.probe.srcW}×${pm.probe.srcH}，" +
                    "原图 ${pm.probe.dstW}×${pm.probe.dstH}。\n" +
                    "尺寸不一致时${what}可能错位。仍要继续吗？"
            },
            show = pm != null,
            onDismissRequest = { pendingMask = null },
        ) {
            val dismissState = LocalDismissState.current
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButtonLike(
                    text = "取消",
                    onClick = {
                        pendingMask = null
                        dismissState?.invoke()
                    },
                )
                Spacer(Modifier.width(20.dp))
                TextButtonLike(
                    text = "确定",
                    primary = true,
                    onClick = {
                        val p = pm
                        pendingMask = null
                        dismissState?.invoke()
                        if (p != null) applyMask(p.name, p.uri, p.probe.kind)
                    },
                )
            }
        }
                        }   // ← 图片页 Column 到此
                    } else {
                        // 视频页：单卡 + 一行按钮，靠 pager 的高度插值自然贴底。
                        VideoModePage(
                            cover = videoName?.let { working?.coverFileOf(it) },
                            slotW = slotW,
                            slotH = slotH,
                            radius = radius,
                            surface = surfaceColor,
                            importing = importingVideo,
                            computing = runningVideoDepth,
                            optimizing = optimizing,
                            hasVideo = videoName != null,
                            hasDepth = hasVideoDepth,
                            onPick = {
                                haptic()
                                videoPicker.launch(
                                    PickVisualMediaRequest(
                                        ActivityResultContracts.PickVisualMedia.VideoOnly,
                                    ),
                                )
                            },
                            onClear = {
                                haptic()
                                videoName = null
                            },
                            onCompute = { computeVideoDepth() },
                            onDelete = {
                                haptic()
                                val g = working
                                val v = videoName
                                if (g != null && v != null) {
                                    runningVideoDepth = true
                                    scope.launch {
                                        val ok = withContext(Dispatchers.IO) {
                                            depthDraft.deleteVideo(g, v)
                                        }
                                        runningVideoDepth = false
                                        if (ok) cacheVersion++
                                        AppToast.show(
                                            ctx,
                                            if (ok) "已删除视频景深" else "没有可删除的视频景深",
                                        )
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
    }
}

/** 尺寸不一致、等用户确认的那一次「导入遮罩 / 主体」。 */
private data class PendingMask(
    val name: String,
    val uri: Uri,
    val probe: RasterStore.SubjectProbe,
)

/**
 * 景深相关按钮：玻璃浮页淡底与彩色文字。
 *
 * 用户 2026-11-04 定的样式：计算 = 主题色字、删除 = 警示色字；不可点时由 miuix 的禁用色接管。
 */
@Composable
private fun DepthButton(
    text: String,
    tint: Color,
    enabled: Boolean,
    /** 这一次是不是它在跑 —— 是的话文案直接换成「处理中…」（不再在按钮下面加小字）。 */
    running: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    GlassDialogButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        // 玻璃浮页：容器色换成与卡片 / 对话框按钮同源的 tonal（onBackground 6%/14%），
        // 内容色保留调用方给的 tint（primary / error）—— 彩色字在淡底上反而更清楚。
        colors = ButtonDefaults.buttonColors(
            color = rememberGlassCardSurface(),
            contentColor = tint,
        ),
    ) {
        Text(
            text = if (running) "处理中…" else text,
            style = MiuixTheme.textStyles.button,
            maxLines = 1,
        )
    }
}

/**
 * 一个槽位：空 ⇒ 「新建」卡（复用卡片流那套）；有图 ⇒ 封面 + 描边，选中时加删除钮。
 *
 * 视觉规范照 miuix：库内**没有**"可选卡片"组件，但它表达选中用的是 squircle 描边
 * （`TabRow` 的选中指示就是 `squircleBorder` 的延迟读取重载）。这里用同源的
 * [squircleStroke]（画在**内容之上**，否则会被图片盖住），颜色/线宽都走 `animate*AsState`，
 * 读取发生在绘制阶段 ⇒ 动画只重绘、不重组。
 */
@Composable
private fun SlotCard(
    file: java.io.File?,
    slotW: Dp,
    slotH: Dp,
    radius: Dp,
    selected: Boolean,
    surface: Color,
    /** 卡内底部的序号胶囊文案（null = 不显示；空槽恒 null）。 */
    badgeText: String?,
    /** 这一张的封面**现在要不要解码**（分批出图，见 `COVER_*` 常量）。false = 先只画底色。 */
    loadCover: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onRemove: () -> Unit,
    /**
     * 删除角标的显隐。
     *
     * 默认 = [selected]：图片卡是「点选某张才出现删除钮」（多图流的老行为）。
     * 视频卡显式传 `file != null`：单卡没有"选中"这个动作，但必须删得掉（2026-11-28 用户定）。
     */
    removeVisible: Boolean = selected,
) {
    // 分批出图：还没轮到就传 null 进 `rememberCover` —— 里面是 `produceState(key)`，
    // key 从空串变文件路径时会重启解码；所以从"底色"到"出图"不需要额外状态。
    val output = with(LocalDensity.current) { android.util.Size(slotW.roundToPx(), slotH.roundToPx()) }
    val cover = rememberCover(if (loadCover) file else null, output)
    // 序号胶囊的玻璃（2026-11-13）：与一级页卡片流**同一套** —— 每张卡一个 backdrop，
    // 磨的是这张卡自己的封面，胶囊画在层外（否则会把自己也画进 backdrop = 自模糊）。
    val canBlur = remember { isRuntimeShaderSupported() }
    val backdrop = if (canBlur) rememberLayerBackdrop() else null
    val stroke by animateColorAsState(
        targetValue = if (selected) MiuixTheme.colorScheme.primary else cardStrokeColor(),
        animationSpec = tween(SLOT_STROKE_MS),
    )
    val strokeW by animateDpAsState(
        targetValue = if (selected) SELECTED_STROKE_WIDTH else CARD_STROKE_WIDTH,
        animationSpec = tween(SLOT_STROKE_MS),
    )
    // 删除钮的显现/消失动画：和一级页卡片流完全一致（150ms、75%→100%、以圆心为中心）。
    val badge by animateFloatAsState(
        targetValue = if (removeVisible) 1f else 0f,
        animationSpec = tween(durationMillis = BADGE_FADE_MS),
    )
    // 外层不裁切：删除钮圆心压在卡角上，探出去的那一点不能被裁掉。
    Box(modifier = modifier.size(slotW, slotH)) {
        // 有图 ↔ 新建卡 之间走 [COVER_FADE_MS] **叠化**（照 `AliveGroupSheet` 的 Crossfade）：
        // 删除时预览图是"渐变消失"、导入时是"渐变出现"，不是硬切（用户 2026-11-28 要求）。
        // ⚠️ 这里必须用 `Crossfade` 而不是 `CardImage` 自带的渐显 —— 后者在 bitmap 变 null 时
        //    只是"不画了"（旧图当帧消失），没有交叉过渡。
        Crossfade(
            targetState = cover,
            animationSpec = tween(COVER_FADE_MS),
            label = "slotCover",
        ) { bmp ->
            if (bmp == null) {
                NewCard(
                    cardW = slotW,
                    cardH = slotH,
                    radius = radius,
                    modifier = Modifier,
                    surface = surface,
                    // 只有浮页里的新建卡需要描边（底色是 tonal，没有边就分不出边界）。
                    stroke = newCardStrokeColor(),
                    onClick = onClick,
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .squircleClip(radius)
                        // 玻璃背景取卡片本体（封面 + 底色 + 描边），胶囊在外层、不进这个层。
                        .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
                        .background(surface)
                        .squircleStroke({ strokeW }, { stroke }, radius)
                        .clickable(onClick = onClick),
                ) {
                    CardImage(bmp, Modifier.fillMaxSize())
                }
            }
        }
        badgeText?.let { text ->
            CoverBadge(
                text = text,
                backdrop = backdrop,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    // 小卡比一级页那张矮，8dp 比 12dp 的视觉留白比例更接近。
                    .padding(bottom = 8.dp)
                    // 卡片本体带 `squircleClip`（离屏 layer），不加会被盖在下面。
                    .zIndex(1f),
            )
        }
        if (badge > 0f) {
            val d = slotW * DELETE_CIRCLE_RATIO
            RemoveBadge(
                diameter = d,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    // 和卡片流同一个位置：圆心落在卡角的角弧上。
                    .zIndex(1f)
                    .offset(x = d * SHEET_BADGE_INSET, y = -d * SHEET_BADGE_INSET)
                    .graphicsLayer {
                        val sc = BADGE_FROM_SCALE + (1f - BADGE_FROM_SCALE) * badge
                        scaleX = sc
                        scaleY = sc
                        alpha = badge
                    },
                onClick = onRemove,
            )
        }
    }
}

// ------------------------------------------------------------------ 顶栏图标

/** 浮页顶栏两个动作图标。 */
private enum class SheetIconKind { Close, Check }

/**
 * 浮页顶栏的关闭 / 完成图标（2026-11-03）。
 *
 * **自绘**，不用图标库：miuix 图标库里那对 ✕ / ✓ 的笔画粗细差一截
 * （用户一眼看出"叉和勾线条粗细不一样"），统一成 2dp 圆头线最省事。
 */
@Composable
private fun SheetActionIcon(kind: SheetIconKind, contentDescription: String) {
    val tint = MiuixTheme.colorScheme.onSurface
    Canvas(
        modifier = Modifier
            .size(24.dp)
            .semantics { this.contentDescription = contentDescription },
    ) {
        val stroke = 2.dp.toPx()
        when (kind) {
            SheetIconKind.Close -> {
                drawLine(
                    color = tint,
                    start = Offset(size.width * 0.22f, size.height * 0.22f),
                    end = Offset(size.width * 0.78f, size.height * 0.78f),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = tint,
                    start = Offset(size.width * 0.78f, size.height * 0.22f),
                    end = Offset(size.width * 0.22f, size.height * 0.78f),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            }
            SheetIconKind.Check -> {
                // 图形占 60% 画布（原来只有 40%，比顶栏图标小一圈，用户 2026-11-03 指出）。
                val path = Path().apply {
                    moveTo(size.width * 0.20f, size.height * 0.54f)
                    lineTo(size.width * 0.40f, size.height * 0.74f)
                    lineTo(size.width * 0.80f, size.height * 0.28f)
                }
                drawPath(
                    path = path,
                    color = tint,
                    style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
        }
    }
}

/**
 * 视频页（2026-11-28）：**一张卡 + 一行按钮**。
 *
 * 卡片直接复用 `SlotCard`（尺寸 / 圆角 / 封面裁切全部与图片卡同一套），差别只有：
 *
 * | 项 | 图片卡 | 视频卡 |
 * | --- | --- | --- |
 * | 数量 | 2~16 张可拖拽 | 1 张，不参与拖拽 |
 * | 排列 | `Row + horizontalScroll` | 本页 `Box` 居中 |
 * | 序号胶囊 | `8 封面` 之类 | 不显示 |
 * | 删除角标 | 点选某张才出现 | **有视频就常显**（单卡没有"选中"这个动作） |
 *
 * 未选视频时 `file == null` ⇒ 走 `SlotCard` 的 `NewCard` 分支，也就是卡片流里那个"新建卡"，
 * 不新做任何样式。
 *
 * 按钮**不带"选中"** —— 那是多图流的概念（用户 2026-11-28 明确）。
 */
@Composable
private fun VideoModePage(
    cover: java.io.File?,
    slotW: Dp,
    slotH: Dp,
    radius: Dp,
    surface: Color,
    /** 正在截取 / 抽帧。 */
    importing: Boolean,
    /** 正在跑 `video_segment` 生成景深。 */
    computing: Boolean,
    /** 正在转「全关键帧播放版本」（导入后自动跑，也可能由应用闸门触发）。 */
    optimizing: Boolean,
    hasVideo: Boolean,
    hasDepth: Boolean,
    onPick: () -> Unit,
    onClear: () -> Unit,
    onCompute: () -> Unit,
    onDelete: () -> Unit,
) {
    // 与卡片流**完全同高**：卡片流那一行是 `slotH + badgePad * 2`（上下各留删除角标探出的空间），
    // 卡片在中间 ⇒ 卡片底到这一行底部 = badgePad。视频页照抄这个高度，
    // 「卡片 → 按钮」的视觉间距才和「卡片流 → 镜像开关卡」一致（用户 2026-11-28 指出）。
    val badgePad = cardBadgeOverflow(slotW)

    Column(Modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(slotH + badgePad * 2),
            contentAlignment = Alignment.Center,
        ) {
            if (importing) {
                // 纯色占位块，和卡片同尺寸 ⇒ 处理期间浮页高度不跳。
                // **不写文案**（用户 2026-11-28：导入视频不需要「处理中…」）。
                Box(
                    modifier = Modifier
                        .size(slotW, slotH)
                        .squircleClip(radius)
                        .background(surface),
                )
            } else {
                SlotCard(
                    file = cover,
                    slotW = slotW,
                    slotH = slotH,
                    radius = radius,
                    // 单卡没有"选中"状态：不描边（用户 2026-11-28）。
                    selected = false,
                    surface = surface,
                    badgeText = null,
                    loadCover = true,
                    // **有视频时点卡片无响应** —— 换视频只能先删再选（用户 2026-11-28）。
                    onClick = { if (!hasVideo) onPick() },
                    onRemove = onClear,
                    // 选了即出现删除角标；未选（NewCard 分支）本来就不画。
                    removeVisible = hasVideo && cover != null,
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            DepthButton(
                // 优化期间换文案并禁用它（2026-11-29 用户定）：两条链都要抢硬件编码器，
                // 同时跑会互相拖慢甚至失败。禁用是 UI 提示，底层仍由 `KeyframeOptimizer` 去重。
                text = if (optimizing) "优化视频性能中" else "计算视频景深",
                tint = MiuixTheme.colorScheme.primary,
                enabled = !importing && !computing && !optimizing && hasVideo && !hasDepth,
                running = computing,
                modifier = Modifier.weight(1f),
                onClick = onCompute,
            )
            DepthButton(
                text = "删除视频景深",
                tint = MiuixTheme.colorScheme.error,
                enabled = !importing && !computing && hasDepth,
                running = false,
                modifier = Modifier.weight(1f),
                onClick = onDelete,
            )
        }
    }
}
