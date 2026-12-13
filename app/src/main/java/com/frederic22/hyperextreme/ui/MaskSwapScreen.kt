package com.frederic22.hyperextreme.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Dp
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.frederic22.hyperextreme.data.MaskPrefs
import com.frederic22.hyperextreme.ui.icons.CheckCircleOutlineIcon
import com.frederic22.hyperextreme.ui.icons.ErrorOutlineIcon
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.rememberTopAppBarState
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassNavigationBarDefaults
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.glass.RealtimeGlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults
import top.yukonga.miuix.kmp.glass.GlassMotion
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import com.frederic22.hyperextreme.ui.icons.ChevronBackwardIcon
import com.frederic22.hyperextreme.ui.icons.HomeIcon
import com.frederic22.hyperextreme.ui.icons.InfoIcon
import com.frederic22.hyperextreme.ui.icons.RefreshIcon
import com.frederic22.hyperextreme.ui.icons.SettingsIcon
import com.frederic22.hyperextreme.ui.icons.TuneIcon
import top.yukonga.miuix.kmp.theme.LocalDismissState
import top.yukonga.miuix.kmp.material.GlassColorBlendMode
import top.yukonga.miuix.kmp.material.GlassColorLayer
import top.yukonga.miuix.kmp.material.GlassEdgeStrokes
import top.yukonga.miuix.kmp.material.GlassMaterial
import top.yukonga.miuix.kmp.material.GlassMaterials
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import kotlin.math.abs
import top.yukonga.miuix.kmp.utils.PagerGestureNestedScrollConnection
import top.yukonga.miuix.kmp.utils.PagerNavigationSpringSpec
import top.yukonga.miuix.kmp.utils.pagerGestureOverride

/** 目标应用（= 模块的作用域），定义在 data 层，这里只做别名。 */

/**
 * 启动后多久做一次激活体检。
 *
 * 3 秒是给两条异步链路留的余量：LSPosed 送服务 binder（跨进程），以及首次静默的 root 探测（走 su）。
 * 问得太早容易误报"未激活"。
 */
private const val ActivationAlertDelayMs = 3000L

/**
 * 页面底部的"渐隐纱"（2026-10-04 用户要求；2026-11-25 改为**渐变模糊**）：
 * 从屏幕底向上 **[BottomFadeHeight]（75dp，固定值）**，模糊强度线性递减 —— 底部满、顶端为 0
 *（`ProgressiveBlur.Bottom`）。高度曾短暂改成「与顶栏那条带等长」（顶栏镜像），2026-11-25 用户回退。
 *
 * 位置（2026-11-25 搬进 [TabHost] 后）：内容录制层（`layerBackdrop`）**外面**、顶栏与底栏之间 ——
 * 采样 `blurBackdrop`（只含内容）才不会被自己录进去；底栏玻璃那层 `backdrop` 仍包含它，观感不变。
 *
 * ⚠️ **半径 80dp、curve 0.25 —— 与顶栏那条带完全同档**（2026-11-25 定）。
 * 之前试过 80 / 64 / 50 一路往下调都没止住闪烁，说明问题不在半径本身（`computeProgressiveEdgePadding`
 * 的 padding 是确定性的）—— 见 [TabHost] 里 `bottomFade` 分支的说明：整套参数与结构（graphicsLayer /
 * curve / colors / scrim）已按 `GlassTopAppBar` 搬过来。
 */
private val BottomFadeHeight = 75.dp

/** 纯色遮罩降级路径（不支持着色器）里底部那一端的透明度。 */
private const val BottomFadeAlpha = 0.85f

/**
 * 一级功能页各张卡片通向的**二级页**。
 *
 * 二级页是**盖住底栏**的全屏页（用户指定），所以它们不占 [Tab] 的位置。
 * 见 [FunctionHome] / [MaskReplaceDetail] / [SystemUiDetail]。
 */
internal enum class DetailPage {
    MaskReplace, ParallaxBg, SpatialWallpaper, RasterWallpaper, AliveWallpaper, SystemUi,

    /** 「LOGO 调整」二级页（2026-12-02）：我的设置页 / 系统更新页 两个 logo 与五个 dimen。 */
    LogoAdjust,

    /** 第三方许可证列表（2026-11-24：从关于页拆出来的二级页，每条许可一个 Card）。 */
    Licenses,
}

// 二级页（[DetailPage]）的转场**不归本文件管**：它现在是独立 Activity（[MaskDetailActivity]），
// 转场由**系统的 Activity 动画**负责 —— 为什么必须如此、以及为什么不在这里复刻，见那个类的注释。
// （本文件里曾经有两版自绘复刻：先照 HyperChanger、再照 AOSP 的四个 anim，都被否掉，已删干净。）

/** 底部导航的四个页签 —— 以后加功能就往这里加。 */
private enum class Tab(val label: String, val icon: ImageVector) {
    Home("主页", HomeIcon),
    // 下面三个图标已经从 miuix-icons 提取到 `ui/icons/`（原样、Regular 字重），
    // 想改形状（比如换成实心）直接编辑那三个文件里的 pathData 即可，不用动依赖。
    Function("功能", TuneIcon),
    Settings("设置", SettingsIcon),
    About("关于", InfoIcon),
}

@Composable
fun MaskSwapApp(onDarkModeChange: (Boolean, Boolean) -> Unit = { _, _ -> }) {
    val context = LocalContext.current
    val prefs = remember { MaskPrefs(context) }
    var themeMode by remember { mutableStateOf(ThemeMode.of(prefs.themeMode)) }
    // 「Monet颜色」（2026-11-07）：状态提到这一层，因为换配色必须**换 ThemeController 实例**
    //（它的 lightColors / darkColors 都是 val）。真正的换实例逻辑在 [rememberThemeController]。
    var monetColor by remember { mutableStateOf(prefs.monetColor) }
    val controller = rememberThemeController(themeMode, monetColor)

    // 玻璃背景录制层（miuix 0.9.5）：对象在这里持有、由 Shell 挂到页面内容上录制，
    // 并向下 provide —— 弹窗（写在 Shell 函数体里）就能读到同一份。详见 [LocalPageBackdrop]。
    val pageBackdrop = rememberLayerBackdrop()

    // textStyles 用 [HyperTextStyles]：miuix 默认的正文是 400，HyperOS 系统界面是 MiSans Medium，
    // 不补这一档字重就会"比系统显示的细一档"（详见该文件里的说明）。
    MiuixTheme(controller = controller, textStyles = HyperTextStyles) {
        CompositionLocalProvider(LocalPageBackdrop provides pageBackdrop) {
            MaskSwapShell(
                backdrop = pageBackdrop,
                onThemeModeChange = { mode ->
                    themeMode = mode
                    prefs.setThemeMode(mode.id)
                },
                onMonetChange = { monetColor = it },
                onDarkModeChange = onDarkModeChange,
            )
        }
    }
}

@Composable
private fun MaskSwapShell(
    backdrop: LayerBackdrop,
    onThemeModeChange: (ThemeMode) -> Unit,
    onMonetChange: (Boolean) -> Unit,
    onDarkModeChange: (Boolean, Boolean) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { MaskPrefs(context) }
    val state = remember { MaskUiState(context, prefs, scope) }

    // 用 HorizontalPager 承载四个页签：翻页动画走 miuix 的 PagerGestureUtils
    //（PagerNavigationSpringSpec + springAnimateToPage + pagerGestureOverride），对齐 HyperOS 系统手感。
    val pagerState = rememberPagerState(pageCount = { Tab.entries.size })
    // 跳页与"松手吸附"共用同一个 spring（miuix 官方 example 的配置）。
    val pagerFlingBehavior = PagerDefaults.flingBehavior(
        state = pagerState,
        snapAnimationSpec = PagerNavigationSpringSpec,
    )
    // 悬浮底栏的玻璃效果需要一份"背景录制"：只录页面内容（连底栏一起录会和 RenderNode 形成环）。
    // 2026-11-18 起对象由 [MaskSwapApp] 创建并作为参数传进来 —— 弹窗也要读它（见 [LocalPageBackdrop]）。
    // 选中页与 pager 的联动交给 [AppPagerState]（miuix 官方 example 的 `MainPagerState` 同款）：
    // `currentPage` 在滚动途中会逐页经过中间页，不能直接拿来驱动底栏的选中块。
    val appPagerState = rememberAppPagerState(pagerState, scope)
    LaunchedEffect(pagerState.currentPage) { appPagerState.syncPage() }
    val isDark = when (state.themeMode) {
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val homeTheme = if (state.keepHomeDark && !isDark) {
        rememberThemeController(ThemeMode.DARK, state.monetColor)
    } else {
        null
    }
    // 顶栏右上角的重启按钮：一级四个页签 + 二级页共用一个弹窗（`RestartDialog`）。
    var askRestartAod by remember { mutableStateOf(false) }

    // 二级页**不在这里**：它现在是独立 Activity（[MaskDetailActivity]），
    // 连"选图 + 三个弹窗"那套都搬过去了 —— 一级页只剩自己的东西。
    // 之前那版在同一棵树里叠一层 AnimatedVisibility、再用 graphicsLayer 推一级页面，
    // 2026-09-29 全删（转场交给系统，见 [MaskDetailActivity] 的注释）。

    // 系统栏/导航条的图标明暗跟着【应用】主题走：SDK 默认判定读的是系统配置，
    // 应用强制浅色而系统是深色时，状态栏图标会看不见。
    val statusBarDark = isDark || (state.keepHomeDark && pagerState.currentPage == Tab.Home.ordinal)
    LaunchedEffect(isDark, statusBarDark) { onDarkModeChange(isDark, statusBarDark) }

    LaunchedEffect(state.revision) {
        state.reloadPreviews()
    }

    // 回到前台时对齐一次状态：hook 在编辑器进程里可能已经自动解除了保护（用户换了壁纸），
    // 那时只有 SharedPreferences 变了；界面不重新读一次就会永远停在"保护中"。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) state.onResume()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 「选图」那条链（picker + pickRole + 尺寸不一致弹窗）2026-09-29 整体搬去
    // `MaskDetailActivity` 的 `MaskDetailScreen` —— 二级页成了独立 Activity，它得自己走完这条链。

    // 检查更新（2026-11-16）：**每天（北京时间）首次**进模块自动查一次。
    // 这里是冷启动那条路；回前台 / 跨零点走 [MaskUiState.onResume]。
    // 两处都受同一个日期闸门约束，重复调用直接返回（开关关着也直接返回）。
    LaunchedEffect(Unit) { state.autoCheckUpdateOnce() }

    // 「屏幕灭亮提醒」也搬去 `MaskDetailActivity` 了：它只可能被二级页的「立即替换」触发
    //（`MaskUiState.requestReplace()`），一级页面没有那条路。

    // 启动体检：3 秒后状态还不是「模块已激活」，就把缺什么一次说清楚。
    // 三种文案对应三种残缺：两样都缺 / 只缺 LSPosed / 只缺 Root。
    //
    // ⚠️ summary 后面那句「无 Root 下用空间壁纸」是给**只有 LSPosed 或只有 Root** 的人看的：
    // 2026-10-30 起空间壁纸有了「系统壁纸服务（免Root）」这档降级方案，没激活模块也能用。
    var activationAlert by remember { mutableStateOf(false) }
    var activationNoMore by remember { mutableStateOf(false) }
    val activationCtx = LocalContext.current
    val activationPrefs = remember { MaskPrefs(activationCtx) }
    LaunchedEffect(Unit) {
        delay(ActivationAlertDelayMs)
        if (!state.fullyActivated && !activationPrefs.activationWarnDismissed) {
            activationAlert = true
        }
    }

    // 底栏在 Scaffold 内、`layerBackdrop` 外（位置见下面调用处的说明）。
    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            // 顶栏搬到每一页里面了（见 [TabHost]），所以这里不再消费任何 inset ——
            // 否则状态栏会被扣两次。顶栏自己按 systemBars.top 留白并把底色铺到状态栏区域。
            contentWindowInsets = WindowInsets(0),
        ) { padding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
            ) {
                // 底栏的玻璃只录这一层（页面内容，含每页自己的顶栏）。
                //
                // background 挂在 layerBackdrop 的**内层**：这样页面底色也会被录进背景副本。
                // 否则滚到底时胶囊后面是一片透明（那里只有 Scaffold 画的底色、不在录制范围内），
                // 玻璃就只剩自己的深色底 —— 看起来就是"底栏发黑"。
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .layerBackdrop(backdrop)
                        .background(MiuixTheme.colorScheme.surface),
                ) {
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier
                            .fillMaxSize()
                            // miuix 0.9.5 的 CrossAxis 手势（PagerSwipeNode）：跟手拖动 +
                            // 松手走 PagerNavigationSpringSpec，纵向拖动会退出、交给页面自己滚。
                            // ⚠️ 0.9.5 起 `flingBehavior` 是**必填**参数（0.9.4 时可省），
                            // 且枚举 `CrossAxisInterceptor` 改名 `CrossAxis`、`TapToHalt` 被删 ——
                            // 我们只用默认模式，所以补一个 flingBehavior 即可。
                            .pagerGestureOverride(
                                pagerState = pagerState,
                                flingBehavior = pagerFlingBehavior,
                                enabled = true,
                            ),
                        // miuix 的 CrossAxis 手势接管：pager 自己的触摸滚动关掉，
                        // 由 pagerGestureOverride 的识别器仲裁（横滑翻页 / 竖滑交给页面内容）。
                        userScrollEnabled = false,
                        pageNestedScrollConnection = PagerGestureNestedScrollConnection,
                        flingBehavior = pagerFlingBehavior,
                        beyondViewportPageCount = 1,
                    ) { page ->
                        val tab = Tab.entries[page]
                        PageTheme(if (tab == Tab.Home) homeTheme else null) {
                            TabHost(
                                title = tab.label,
                                onRestartAod = { askRestartAod = true },
                                // 关于页照 miuix demo：顶栏不展开大标题（body 用 logo 当大标题），
                                // 顶栏小标题在 logo 区滚过 35% 之后才浮现。
                                expandable = tab != Tab.About,
                                titleFadeDistance = if (tab == Tab.About) 220.dp else null,
                                // 主页：无滚动 ⇒ 顶栏三项全钉死（无标题 / 玻璃钮常驻 / 模糊带常驻）。
                                chromeAlwaysOn = tab == Tab.Home,
                                // 主页不画底部渐隐纱（它自己那条整片模糊已覆盖底部），其余三页保留。
                                //
                                // 2026-11-25 归因实验结论（用户实测）：功能页 ↔ 设置页的切页掉帧
                                // **确实来自这条** `progressiveTextureBlur`（1070039 给所有非主页
                                // 新增的唯一一项每帧成本）。用户决定保留视觉，改为跟进 miuix 0.9.5-rc01
                                // 的模糊管线优化（1D 着色器特化 / 只在最终 pass 反预乘 / 跳过零模糊层
                                // / 避免渐进模糊自失效循环）来抵这笔开销。
                                bottomFade = tab != Tab.Home,
                            ) {
                                when (tab) {
                                    // 主页（2026-10-29：状态卡搬回最上面、「去选图替换」按钮已删；
                                    // 2026-11-08：「当前运行」卡可直点进二级页 ⇒ 走同一个 onOpen）
                                    Tab.Home -> HomeTab(
                                        state = state,
                                        onOpen = { page -> MaskDetailActivity.start(context, page) },
                                        // 空态点卡片 → 切到「功能」页签（用户 2026-11-24 指定）。
                                        //
                                        // 2026-11-25：改走底栏同一个入口 —— `AppPagerState.animateToPage`
                                        // 先钉住 `selectedPage`，再用 `springAnimateToPage`（miuix 的
                                        // `PagerNavigationSpringSpec`，与手指松手同一个 spec）。原来直接调
                                        // `pagerState.animateScrollToPage`：曲线不同，而且绕过了 AppPagerState，
                                        // 底栏选中块要等 `LaunchedEffect(currentPage) → syncPage()` 才追过去
                                        // ⇒ 观感是「页面先滑、块后到」，与底栏点击不一致（用户报）。
                                        onGoFunction = { appPagerState.animateToPage(Tab.Function.ordinal) },
                                    )

                                    // 一级功能页现在只有两张入口卡片，真正的内容在二级页（独立 Activity）里。
                                    Tab.Function -> FunctionHome(onOpen = { page ->
                                        MaskDetailActivity.start(context, page)
                                    })

                                    Tab.Settings -> SettingsTab(state, onThemeModeChange = { mode ->
                                        state.applyThemeMode(mode)
                                        onThemeModeChange(mode)
                                    }, onMonetChange = onMonetChange)

                                    // 关于页：只有**停在它上面**时才让动态背景跑（2026-11-25）。
                                    // `selectedPage` 在底栏导航时立刻变、手滑时过半变，够用；
                                    // 这个读取只发生在 About 这一页的组合作用域里，不会拖累其它页重组。
                                    Tab.About -> AboutTab(
                                        state = state,
                                        visible = appPagerState.selectedPage == Tab.About.ordinal,
                                    )
                                }
                            }
                        }
                    }

                    // 底部渐隐纱已搬进 [TabHost]（2026-11-25）：改成渐变模糊后需要采样「内容层」
                    // （`blurBackdrop`），留在这里会把自己录进去。主页不画，见 `TabHost(bottomFade = …)`。
                }

                // 沉浸式：底栏浮在内容之上（内容能从它下面滚过去）。不能用 Scaffold 的 bottomBar 槽位，
                // 否则内容会被裁在底栏上沿，也没有"压在上面"的层次。
                //
                // ⚠️ 必须在 Scaffold **里面**（2026-09-30）：miuix 的弹层**连同变暗遮罩**
                // 渲染在 `Scaffold` 的 `popupHost` 槽位里（javap 核过 Scaffold 的参数表；
                // `MiuixPopupUtils.PopupLayout` 是同层级绘制 + `zIndex`，不是独立窗口）。
                // 底栏以前放在 Scaffold **外面**，于是它盖在遮罩之上 —— 弹出下拉时**不跟着变暗**。
                //
                // 但仍要留在 `layerBackdrop` 那层**外面**：进了那层就会被当成背景录进玻璃的副本里
                //（玻璃会把自己录进去）。所以位置是"Scaffold 内、layerBackdrop 外"。
                // 底栏：miuix 官方的玻璃悬浮导航条（2026-11-19 替换掉从 HyperChanger 移植的那套）。
                //
                // 位置由组件自己的 `defaultWindowInsetsPadding` 决定（系统导航条 inset + 官方
                // 浮动边距）；两侧各留 24dp 等价于原来"0.88 屏宽"。
                AppNavigationBar(
                    pager = appPagerState,
                    homeTheme = homeTheme,
                    backdrop = backdrop,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 24.dp),
                )

                // ===== 弹窗（必须留在 Scaffold 子树内：miuix 的 overlay 靠 MiuixPopupHost 消费）=====
                // 顶栏右上角重启按钮的弹窗 —— 与二级页共用一份（`RestartDialog`）。
                RestartDialog(
                    show = askRestartAod,
                    onDismissRequest = { askRestartAod = false },
                    onConfirm = { state.restartTargets(it) },
                )

                // 更新相关三个弹窗 —— 与其它弹窗一样**常驻组合树、用 show 控制**
                //（条件包裹会让 miuix 的退出动画播不出来）。
                UpdateFoundDialog(
                    show = state.updateFound != null,
                    versionName = state.updateFound?.versionName.orEmpty(),
                    versionCode = state.updateFound?.versionCode ?: 0,
                    onDismissRequest = { state.updateFound = null },
                    onConfirm = {
                        state.updateFound = null
                        // 不直接跳转：再弹「选择平台」（大陆用户多半要走网盘）
                        state.showReleaseDialog = true
                    },
                )
                UpdateFailedDialog(
                    show = state.updateFailed,
                    onDismissRequest = { state.updateFailed = false },
                )
                PlatformDialog(
                    show = state.showReleaseDialog,
                    onDismissRequest = { state.showReleaseDialog = false },
                    onPick = { url ->
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                            .onFailure { AppToast.show(context, "无法打开链接") }
                    },
                    entries = ReleaseEntries,
                )

                AppGlassDialog(
                    title = "本模块未激活",
                    summary = (when {
                        !state.activated && state.rootAvailable == false -> "请检查LSPosed与Root"
                        !state.activated -> "请检查LSPosed"
                        else -> "请检查Root"
                    // 2026-10-31：末尾这句里给档位名加引号 + 补「（免Root）」，与页面下拉里的文案逐字一致。
                    // 2026-11-05：两处「空间壁纸」补上「与光栅壁纸」—— 光栅壁纸同样有免 Root 的服务模式。
                    }) + "，如果需要在无Root下使用空间壁纸与光栅壁纸，请点击忽略，并在空间壁纸与光栅壁纸的挂载模式中选择" +
                        "“系统壁纸服务（免Root）”。",
                    show = activationAlert,
                    onDismissRequest = { activationAlert = false },
                ) {
                    val dismissState = LocalDismissState.current
                    // 整行点击的统一振动（2026-11-18）：Checkbox 自己由 miuix 内部振，文字区域补上。
                    val haptic = rememberClickHaptic()
                    Column(modifier = Modifier.fillMaxWidth()) {
                        // 「以后不再弹出该弹窗」：默认不勾；**勾了并点下面的按钮才写入**。
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    haptic()
                                    activationNoMore = !activationNoMore
                                }
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "以后不再弹出该弹窗",
                                style = MiuixTheme.textStyles.main,
                                modifier = Modifier.weight(1f),
                            )
                            Checkbox(
                                state = ToggleableState(activationNoMore),
                                onClick = { activationNoMore = !activationNoMore },
                                // 玻璃弹窗专用配色（与 Normal 按钮同源），见 appCheckboxColors。
                                colors = appCheckboxColors(),
                            )
                        }
                        Spacer(Modifier.height(16.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            TextButtonLike(
                                text = "忽略",
                                onClick = {
                                    if (activationNoMore) activationPrefs.setActivationWarnDismissed(true)
                                    activationAlert = false
                                    dismissState?.invoke()
                                },
                            )
                            Spacer(Modifier.width(20.dp))
                            TextButtonLike(
                                text = "退出",
                                primary = true,
                                onClick = {
                                    if (activationNoMore) activationPrefs.setActivationWarnDismissed(true)
                                    activationAlert = false
                                    dismissState?.invoke()
                                    // "退出" = 关掉模块界面回到桌面，不动任何系统状态。
                                    context.findActivity()?.finish()
                                },
                            )
                        }
                    }
                }

            }
        }

        // 二级页**不在这里叠**：2026-09-29 起它是独立 Activity（[MaskDetailActivity]），
        // 转场交给系统。原来那层 `AnimatedVisibility` + 两处 graphicsLayer 已整块删除。
    }
}

@Composable
private fun PageTheme(controller: ThemeController?, content: @Composable () -> Unit) {
    if (controller == null) content() else MiuixTheme(controller = controller, content = content)
}

@Composable
private fun AppNavigationBar(
    pager: AppPagerState,
    homeTheme: ThemeController?,
    backdrop: LayerBackdrop,
    modifier: Modifier = Modifier,
) {
    val homePage = Tab.Home.ordinal
    val returningHome = homeTheme != null && pager.isNavigating && pager.selectedPage == homePage
    val homeFraction = if (homeTheme == null) {
        0f
    } else {
        // 点底栏回主页时按整段行程过渡；手拖时以一页为基准，跟随主页的可见比例。
        val distance = if (returningHome) {
            abs(pager.navigationStartPosition - homePage).coerceAtLeast(1f)
        } else {
            1f
        }
        (1f - abs(pager.pagePosition - homePage) / distance).coerceIn(0f, 1f)
    }
    val appColors = MiuixTheme.colorScheme
    val homeColors = if (homeFraction > 0f) homeTheme?.currentColors() else null
    val dynamicColor = MiuixTheme.isDynamicColor
    val appSelectedColor = if (dynamicColor) appColors.primary else appColors.onBackground
    val appMaterial = GlassNavigationBarDefaults.material()
    val appStroke = GlassNavigationBarDefaults.stroke()
    val appIndicator = GlassNavigationBarDefaults.indicatorColor()
    val appPressedIndicator = GlassNavigationBarDefaults.indicatorPressedColor()
    val fallbackColors = if (homeColors != null && !isRuntimeShaderSupported()) {
        appColors.copy(surfaceContainer = lerp(appColors.surfaceContainer, homeColors.surfaceContainer, homeFraction))
    } else {
        appColors
    }
    val homeIndicator = if (dynamicColor && homeColors != null) homeColors.primary else Color.White
    val homeMaterial = if (dynamicColor && homeColors != null) {
        GlassMaterials.PuredThinGlassDark.copy(
            third = GlassColorLayer(homeColors.surfaceContainerHigh.copy(alpha = 0.6f), GlassColorBlendMode.SrcOver),
        )
    } else {
        GlassMaterials.PuredThinGlassDark
    }
    val darkStroke = GlassEdgeStrokes.MiddleDark
    val selectedColor = lerp(
        appSelectedColor,
        homeColors?.let { if (dynamicColor) it.primary else it.onBackground } ?: appSelectedColor,
        homeFraction,
    )
    val unselectedColor = lerp(appColors.onBackground, homeColors?.onBackground ?: appColors.onBackground, homeFraction)
    val usePagerTint = homeTheme != null
    val textStyles = MiuixTheme.textStyles
    // 分页进度已经是动画值。图标使用矢量自身的颜色，避免底栏再给每帧颜色加一次补间。
    val items = remember(usePagerTint, selectedColor, unselectedColor, pager.selectedPage) {
        Tab.entries.map { tab ->
            val icon = if (usePagerTint) {
                val tint = if (tab.ordinal == pager.selectedPage) selectedColor else unselectedColor
                tab.icon.withNavigationTint(tint)
            } else {
                tab.icon
            }
            GlassNavigationItem(icon = icon, label = tab.label)
        }
    }
    MiuixTheme(
        colors = fallbackColors,
        textStyles = if (usePagerTint) {
            textStyles.copy(footnote2 = textStyles.footnote2.copy(color = unselectedColor))
        } else {
            textStyles
        },
    ) {
        RealtimeGlassNavigationBar(
            items = items,
            selectedIndex = pager.selectedPage,
            onSelect = pager::animateToPage,
            backdrop = backdrop,
            modifier = modifier,
            material = if (homeColors == null) appMaterial else mixNavigationMaterial(appMaterial, homeMaterial, homeFraction),
            stroke = if (homeColors == null) appStroke else appStroke.copy(
                primary = appStroke.primary.copy(color = lerp(appStroke.primary.color, darkStroke.primary.color, homeFraction)),
                secondary = appStroke.secondary.copy(color = lerp(appStroke.secondary.color, darkStroke.secondary.color, homeFraction)),
            ),
            indicatorColor = lerp(appIndicator, homeIndicator.copy(alpha = 0.12f), homeFraction),
            indicatorPressedColor = lerp(appPressedIndicator, homeIndicator.copy(alpha = 0.26f), homeFraction),
            selectedColor = if (usePagerTint) Color.Unspecified else selectedColor,
            unselectedColor = if (usePagerTint) Color.Unspecified else unselectedColor,
        )
    }
}

private fun ImageVector.withNavigationTint(color: Color): ImageVector {
    val builder = ImageVector.Builder(
        name = name,
        defaultWidth = defaultWidth,
        defaultHeight = defaultHeight,
        viewportWidth = viewportWidth,
        viewportHeight = viewportHeight,
        tintColor = color,
        autoMirror = autoMirror,
    )
    // 底栏的四个本地图标都由根级路径组成。
    for (node in root) {
        val path = node as VectorPath
        builder.addPath(
            pathData = path.pathData,
            pathFillType = path.pathFillType,
            name = path.name,
            fill = path.fill,
            fillAlpha = path.fillAlpha,
            stroke = path.stroke,
            strokeAlpha = path.strokeAlpha,
            strokeLineWidth = path.strokeLineWidth,
            strokeLineCap = path.strokeLineCap,
            strokeLineJoin = path.strokeLineJoin,
            strokeLineMiter = path.strokeLineMiter,
            trimPathStart = path.trimPathStart,
            trimPathEnd = path.trimPathEnd,
            trimPathOffset = path.trimPathOffset,
        )
    }
    return builder.build()
}

private fun mixNavigationMaterial(light: GlassMaterial, dark: GlassMaterial, fraction: Float): GlassMaterial =
    light.copy(
        first = mixGlassLayer(light.first, dark.first, fraction, 0.5f),
        // 两层错开切换混合模式，切换点的透明度为零。
        second = mixGlassLayer(checkNotNull(light.second), checkNotNull(dark.second), fraction, 0.4f),
        third = mixGlassLayer(checkNotNull(light.third), checkNotNull(dark.third), fraction, 0.6f),
    )

private fun mixGlassLayer(light: GlassColorLayer, dark: GlassColorLayer, fraction: Float, switchAt: Float): GlassColorLayer =
    when {
        light.mode == dark.mode -> light.copy(color = lerp(light.color, dark.color, fraction))
        fraction < switchAt -> light.copy(color = light.color.copy(alpha = light.color.alpha * (1f - fraction / switchAt)))
        else -> dark.copy(color = dark.color.copy(alpha = dark.color.alpha * ((fraction - switchAt) / (1f - switchAt))))
    }

/**
 * 当前页顶栏的**展开态高度**（含状态栏留白）。
 *
 * 由 [TabHost] / [DetailTabHost] 实测后提供；内容容器（[TabColumn] 与三个二级页的列）用它
 * 在内容头部留白 —— 等价于"内容从顶栏下面开始"（`Column` 布局时代的旧视觉），
 * 同时内容本身仍在**全屏**滚动，滚起来之后才能从顶栏玻璃下穿过去。
 *
 * 首帧为 0（还没测到）——会有一帧"内容顶到最上"，发生在页面转场期间，肉眼不可见。
 */
internal val LocalTopBarHeight = compositionLocalOf { 0.dp }

/**
 * 当前页的「玻璃背景录制层」（miuix 0.9.5 的玻璃组件用）。
 *
 * ## 为什么需要它
 *
 * 0.9.5 的 `GlassDropdownPreference` / `GlassDialog` 都要求一个 `Backdrop` 做背景采样，
 * 而 backdrop 原本是各页 `rememberLayerBackdrop()` 建的**局部变量**：
 *  * 一级页：`MaskSwapShell` 里那份整页录制（底栏玻璃也用它，2026-11-18 提到 `MaskSwapApp`）；
 *  * 二级页：`DetailTabHost` 里那份（顶栏模糊也用它）。
 *
 * 弹窗 / 下拉的**组合位置**在这些 Host 的局部作用域之外（`WindowDialog(...)` 直接写在
 * `MaskSwapShell` / `MaskDetailActivity` 的函数体里，下拉行在各页组件深处），读不到局部变量；
 * 包成 CompositionLocal 也必须有地方 provide —— 所以统一在**调用方的最外层** provide，
 * 下游用 `LocalPageBackdrop.current` 取。
 *
 * ## 采样范围（官方规范 `guide/glass.md#background-sampling`）
 *
 * 只包含页面内容与页面底色，**不包含**底栏与弹窗自身 —— 底栏在 `Scaffold` 内、`layerBackdrop`
 * 外，弹窗在 `popupHost` 里，两者天然不在录制范围，不会自采样。
 *
 * ⚠️ 与 `LocalTopBarHeight` / `LocalPageScroll` 不同，这里用 `staticCompositionLocalOf`：
 * backdrop 的**身份**在一次会话里不变（同一个 `LayerBackdrop` 对象反复录制），换页也不换对象，
 * 没必要为它触发重组。真的拿不到（裸 Activity、首帧还没上报）就是 null，玻璃组件自动退回
 * 不透明底色 —— 官方就是这么设计的，不会崩。
 */
internal val LocalPageBackdrop = staticCompositionLocalOf<Backdrop?> { null }

/**
 * 本页的滚动状态（[TabHost] / [DetailTabHost] 各持有一份，向下提供）。
 *
 * 顶栏的收起量按**内容滚动位置** 1:1 推导（见两个 Host 里的 `snapshotFlow`），所以 Host
 * 必须拿到页面唯一的滚动状态；滚动容器（[TabColumn] 与三个二级页的列）也直接用它 ——
 * "滚动的人"和"联动的人"天然是同一个，不会出现两个滚动状态、顶栏跟错人。
 */
internal val LocalPageScroll = staticCompositionLocalOf<ScrollState?> { null }

/** 取当前页面的滚动状态：Host 提供过就用它；没提供（正常不会发生）才自建一份兜底。 */
@Composable
internal fun rememberPageScroll(): ScrollState {
    val provided = LocalPageScroll.current
    val fallback = rememberScrollState()
    return provided ?: fallback
}

/**
 * 页面级模糊背景（2026-10-15）。
 *
 * 与底栏玻璃用的 [backdrop]（整页录制、**含顶栏**）刻意分开：顶栏要采样的源里不能有它自己
 * （否则玻璃把自己录进去、递归成鬼影）。所以这里每页各建一份、只录**内容层**，
 * 交给 [GlassTopAppBar] 的 `backdrop` —— 2026-11-18 起顶栏换成 miuix 的 `GlassTopAppBar`，
 * `progressiveBlur = true` 时它会在内部再录一层、画出「顶部实、向下渐隐」的渐变模糊带。
 *
 * `drawRect(surface)` 先铺不透明底色：录制内容若有透明区域，模糊会把颜色扩散到透明像素、
 * 出现色块（官方指南原文）。
 */
@Composable
private fun rememberPageBlurBackdrop(): LayerBackdrop? {
    if (!isRuntimeShaderSupported()) return null
    val surface = MiuixTheme.colorScheme.surface
    return rememberLayerBackdrop(onDrawUnderlay = { drawRect(surface) })
}

/**
 * 一页 = 自己的顶栏 + 可滚动内容。
 *
 * 顶栏刻意放在**页内**而不是 Scaffold 的 topBar 槽位：这样翻页时整页（含大标题）一起横向滑走，
 * 而不是"页面滑完了标题才突然换字"。折叠仍然是 miuix 的 [GlassTopAppBar] + ScrollBehavior 那套
 * （展开时大字号居左 → 上滑收成小标题居中），只是每一页各有一套 state，互不影响 ——
 * 也就不再需要在翻页时手动把 heightOffset 归零了。
 *
 * ## 顶栏收起怎么驱动（2026-10-15 修正）
 *
 * **不用** `scrollBehavior.nestedScrollConnection`：miuix 默认的 ExitUntilCollapsed 会把
 * 上滑手势整个吃去收大标题 —— 大标题收完内容才开始滚（用户实测"内容不跟着动"，否决）。
 *
 * 现在内容**自由滚动**（没有任何消费者），页面的滚动状态（[LocalPageScroll]）由本组件持有并
 * 下发，再用 [snapshotFlow] 把滚动位置 1:1 写成 `heightOffset`：内容滚多少、大标题收多少。
 * （顶栏玻璃也天然对上：收起完成那一刻，内容恰好滑到顶栏底下。）
 */


@Composable
private fun TabHost(
    title: String,
    onRestartAod: () -> Unit,
    /** false = 不展开大标题（关于页照 miuix demo：大标题在 body 里，顶栏只有小标题）。 */
    expandable: Boolean = true,
    /**
     * 非 null = 顶栏标题的透明度跟内容滚动绑定（demo 时序）：
     * 前 35% 滚动距离内保持 0（body 大标题还在），之后线性升到 1。
     * 距离按 dp 给（= body 大标题区的高度）。
     */
    titleFadeDistance: Dp? = null,
    /**
     * true = 「无滚动页」的顶栏形态（2026-11-24，主页用）。
     *
     * 主页三张卡定住、内容不滚动 ⇒ `pageScroll.value` 恒 0，靠它推导的三项全失效：
     * 大标题不会收起、玻璃圆钮没有底色、标题透明度永远 1。这里一次性钉死：
     * **标题彻底不显示**（大标题也不展开）、**玻璃钮底常驻**，渐进模糊带本来就常驻绘制。
     */
    chromeAlwaysOn: Boolean = false,
    /**
     * 底部「渐隐纱」是否显示（2026-11-25）。
     *
     * true = 渐变模糊（`ProgressiveBlur.Bottom`，高 75dp / 半径 80dp、底部满 → 顶部 0）；false = 主页
     * （它自己那条整片模糊已经把底部盖住了）。不支持着色器时退回原来的纯色遮罩。
     */
    bottomFade: Boolean = true,
    content: @Composable () -> Unit,
) {
    // 只借 `MiuixScrollBehavior` 携带 state（顶栏读它的 `heightOffset`）；**不挂**它的
    // `nestedScrollConnection`（原因见上面的函数说明）。收起量由内容滚动位置驱动（见下方）。
    val appBarState = rememberTopAppBarState()
    val scrollBehavior = MiuixScrollBehavior(appBarState)
    // 顶栏右上角的重启按钮：四个页签各有一个，都从这个 [TabHost] 出
    //（振动在 [GlassIconButtonWithFeedback] 里，这里不再持有 haptic）。
    // 2026-10-15 顶栏均匀模糊：结构从「Column（顶栏占位 + 内容在下方）」改成
    // 「Box 叠层（内容全屏 + 顶栏浮层盖在上面）」—— miuix 官方的顶栏玻璃就是这个结构
    // （Scaffold 把 topBar 和 content 都放 (0,0)、content 先画）：只有内容能滚进顶栏区域，
    // 顶栏玻璃才有采样的东西。顶栏原来的"占位"改由内容自己用 [LocalTopBarHeight] 留白
    // （见 [TabColumn]）。
    val blurBackdrop = rememberPageBlurBackdrop()
    // 顶栏展开态高度（含状态栏留白）：记"最大值"（折叠只会变矮），内容头部留白用它。
    var barHeightPx by remember { mutableIntStateOf(0) }
    val barHeight = with(LocalDensity.current) { barHeightPx.toDp() }
    // 内容滚动位置 → 顶栏收起量（1:1）。直接写 `heightOffset`：state 的 setter 自带
    // [heightOffsetLimit, 0] 钳制 —— 滚过收起上限自动停在收起态，回滚时按位置精确展开
    // （纯位置推导，没有累积误差）。
    val pageScroll = rememberScrollState()
    LaunchedEffect(pageScroll, appBarState) {
        snapshotFlow { pageScroll.value }
            .collect { value -> appBarState.heightOffset = -value.toFloat() }
    }
    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(if (blurBackdrop != null) Modifier.layerBackdrop(blurBackdrop) else Modifier),
        ) {
            CompositionLocalProvider(
                LocalTopBarHeight provides barHeight,
                LocalPageScroll provides pageScroll,
            ) {
                content()
            }
        }
        // 底部渐隐纱（2026-10-04；2026-11-25 由「纯色遮罩」改成**渐变模糊**）：
        // 贴屏幕底、高 [BottomFadeHeight]（75dp 固定）、强度趋势「底部满 → 顶部 0」，
        // 把原来的「叠一层白/黑」换成「把下面的内容糊掉」——
        // 采样 [blurBackdrop]（只含内容层，不含自己 ⇒ 不会自引用叠影）。
        if (bottomFade) {
            val darkSurface = MiuixTheme.colorScheme.surface.luminance() < 0.5f
            // 参数已收口到 [GlassFadeBand]（2026-11-30 跟 miuix rc03：32f / curve 0.6 /
            // 不再传 colors / scrim 0.56→0）。历史：2026-11-25 曾逐项照抄 rc01 的顶栏带
            // （80f / curve 0.25 / surface 20% 调色 / scrim 0.50→0），因为当时顶栏不闪、这里闪。
            // 高度仍是 [BottomFadeHeight]，位置仍是贴底 —— 用户明确"除了高度"。
            if (blurBackdrop != null) {
                GlassFadeBand(
                    backdrop = blurBackdrop,
                    height = BottomFadeHeight,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth(),
                )
            } else {
                // 降级（运行时不吃 shader / 没有采样源）：退回原来的纯色遮罩。
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(BottomFadeHeight)
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    (if (darkSurface) Color.Black else Color.White)
                                        .copy(alpha = 0f),
                                    (if (darkSurface) Color.Black else Color.White)
                                        .copy(alpha = BottomFadeAlpha),
                                ),
                            ),
                        ),
                )
            }
        }
        // 顶栏标题透明度：demo 时序 —— body 大标题（foreground blur）彻底淡出后，顶栏小标题才浮现。
        // 在 lambda 里读 `pageScroll.value`（绘制阶段取值），滚动时不会整页 recompose。
        val fadePx = with(LocalDensity.current) { (titleFadeDistance ?: 0.dp).toPx() }
        val titleAlpha: () -> Float = if (titleFadeDistance != null && fadePx > 0f) {
            {
                val p = (pageScroll.value / fadePx).coerceIn(0f, 1f)
                ((p - 0.35f) / 0.65f).coerceIn(0f, 1f)
            }
        } else {
            { 1f }
        }
        // 玻璃顶栏（miuix 0.9.5）：渐变模糊带 + 大标题收起 + 小标题模糊过渡。
        // `progressiveBlur` 内部会再录一层 backdrop（= 页面内容），画出「顶部实、向下渐隐」的模糊带；
        // 高度 = (状态栏 + 折叠高度 + bottomContent + 20dp) × 1.2，不占布局。
        GlassTopAppBar(
            title = title,
            // ⚠️ 必须显式传，不能让它从 scrollBehavior 推导（2026-11-25 升级 rc01）：新版默认
            // 重载在 `scrollBehavior == null` 时**直接返回 true**，而我们有 scrollBehavior 时
            // 它读的是 `contentOffset` —— 我们不挂 nestedScrollConnection（见上面 LaunchedEffect
            // 的说明），contentOffset 恒 0 ⇒ 判"没滚" ⇒ 玻璃圆钮的背景层 alpha 恒 0
            //（按钮只剩图标、没有玻璃底）。
            isContentScrolled = if (chromeAlwaysOn) true else pageScroll.value > 0,
            largeTitle = title,
            // 关于页：不展开大标题（body 里用 logo 当大标题），且顶栏标题随滚动浮现。
            expandable = expandable && !chromeAlwaysOn,
            titleAlpha = if (chromeAlwaysOn) ({ 0f }) else titleAlpha,
            backdrop = blurBackdrop,
            // `chromeAlwaysOn`（主页）传 null：新版渐进模糊带改由 `maskProgress`（`isContentScrolled`
            // 驱动）和 `collapsedFraction` 驱动，不再需要旧的 `visualContentOffset` ——
            // rc01 已删除该参数（2026-11-25 升级时移除）。
            scrollBehavior = if (chromeAlwaysOn) null else scrollBehavior,
            progressiveBlur = true,
            modifier = Modifier.align(Alignment.TopCenter),
            // 测**前景**高度（不含背景带向外延伸的 bandOverhang）；内容头部留白靠它。
            contentModifier = Modifier.onSizeChanged { size ->
                if (size.height > barHeightPx) barHeightPx = size.height
            },
            actions = {
                GlassIconButtonWithFeedback(onClick = onRestartAod) {
                    Icon(
                        imageVector = RefreshIcon,
                        contentDescription = "重启锁屏编辑器",
                    )
                }
            },
        )
    }
}

/**
 * 二级页的承载 —— 与一级的 [TabHost] 相比**多一个返回按钮**（`navigationIcon`）、
 * 并且**自带一个 [Scaffold]**（见下）。
 *
 * 大标题、右上角重启按钮都跟一级保持一致（用户明确要求：「所有二级界面仍有大标题……
 * 所有二级界面右上角仍有重启按钮」）。
 *
 * 2026-09-29 由 `private` 改为 `internal`：二级页现在是独立 Activity（[MaskDetailActivity]），
 * 它在另一个文件里用这个承载。
 *
 * ## ⚠️ Scaffold 不能省（2026-10-11：「下拉栏点不开」的根因）
 *
 * miuix 的页内弹层（`OverlayListPopup` 的下拉列表，连同那层变暗遮罩）是**同层级绘制**，
 * 必须由 **`Scaffold` 的 `popupHost` 槽位**（默认就是 `MiuixPopupHost`）来渲染 ——
 * 机制与 [MaskSwapScreen] 里那段"底栏要在 Scaffold 里面"的说明是同一件事。
 *
 * 一级页的 Scaffold 在 `MaskSwapScreen`；二级页是**独立 Activity**，没有那一层（它只是
 * `Column` + 顶栏）。少了它，`OverlayListPopup` 把状态塞进的是**无人渲染的默认空表**
 * （`LocalPopupStates` 的 static 默认值，`Scaffold` 没 provide 时就是它），
 * 于是二级页里的下拉「点了没反应」。所以二级页在这里**自带一个 Scaffold**。
 *
 * `contentWindowInsets = WindowInsets(0)` 与一级页一致：顶栏自己按 `systemBars.top`
 * 留白并把底色铺到状态栏区域，这里若再消费一次 inset 会扣两次。
 */
@Composable
internal fun DetailTabHost(
    title: String,
    onBack: () -> Unit,
    onRestartAod: () -> Unit,
    /**
     * 把本页的玻璃录制层上报给调用方（2026-11-18）。
     *
     * 二级页的弹窗写在 `DetailTabHost` **外面**（`MaskDetailActivity` 的 Box 里），
     * 读不到这里的局部变量；上报之后由调用方在更外层 provide [LocalPageBackdrop]，
     * 弹窗与页面内深处的下拉行就都能拿到。传 null 表示运行时不支持着色器（玻璃退化）。
     */
    onPageBackdrop: (Backdrop?) -> Unit = {},
    /**
     * 浮层槽位（2026-11-18）：弹窗必须挂在这里，不能挂在 Host 外面。
     *
     * miuix 的 `GlassDialog` 是**同层级 overlay**（`OverlayDialog` → `DialogContentLayout`
     * → `LocalDialogStates` → `Scaffold` 的 `MiuixPopupHost` 消费），调用点不在 Scaffold
     * 子树里时，状态塞进的是**没人消费的默认空表**，表现为"弹窗点了没反应、也不报错"。
     * 旧的 `WindowDialog` 是独立窗口、不受此限，换玻璃弹窗后才有了这条硬约束。
     */
    overlay: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    // 收起驱动与一级页 [TabHost] 同一套（2026-10-15 修正）：只借 `MiuixScrollBehavior`
    // 携带 state，**不挂**它的 `nestedScrollConnection`（ExitUntilCollapsed 会先吃光上滑
    // 手势收大标题、内容不滚 —— 用户实测否决）；收起量由内容滚动位置 1:1 驱动，见下方。
    val appBarState = rememberTopAppBarState()
    val scrollBehavior = MiuixScrollBehavior(appBarState)
    // 振动在两个 [GlassIconButtonWithFeedback] 里，这里不再持有 haptic。
    // 系统返回键：先关掉二级页，而不是把应用整个退掉。
    BackHandler { onBack() }
    // 与一级页 [TabHost] 同款（2026-11-18 换成玻璃顶栏）：内容全屏 + 顶栏浮层。
    val blurBackdrop = rememberPageBlurBackdrop()
    // 上报给 [MaskDetailActivity]，让写在 Host 外面的弹窗也能拿到同一份录制层。
    SideEffect { onPageBackdrop(blurBackdrop) }
    var barHeightPx by remember { mutableIntStateOf(0) }
    val barHeight = with(LocalDensity.current) { barHeightPx.toDp() }
    // 内容滚动位置 → 顶栏收起量（1:1），与一级页 [TabHost] 同一套（原理见那里的说明）。
    val pageScroll = rememberScrollState()
    LaunchedEffect(pageScroll, appBarState) {
        snapshotFlow { pageScroll.value }
            .collect { value -> appBarState.heightOffset = -value.toFloat() }
    }
    Scaffold(contentWindowInsets = WindowInsets(0)) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (blurBackdrop != null) Modifier.layerBackdrop(blurBackdrop) else Modifier),
            ) {
                CompositionLocalProvider(
                    LocalTopBarHeight provides barHeight,
                    LocalPageScroll provides pageScroll,
                ) {
                    content()
                }
            }
            // 与一级页同款玻璃顶栏（见 [TabHost] 里的说明），多一个返回按钮。
            GlassTopAppBar(
                title = title,
                // 同 [TabHost]：必须显式传，从 scrollBehavior 推导只会拿到恒 0 的 contentOffset。
                isContentScrolled = pageScroll.value > 0,
                largeTitle = title,
                backdrop = blurBackdrop,
                scrollBehavior = scrollBehavior,
                // rc01 删除了 `visualContentOffset`：渐进模糊带现在由 `maskProgress` /
                // `collapsedFraction` 驱动（2026-11-25 升级时移除）。
                progressiveBlur = true,
                modifier = Modifier.align(Alignment.TopCenter),
                contentModifier = Modifier.onSizeChanged { size ->
                    if (size.height > barHeightPx) barHeightPx = size.height
                },
                navigationIcon = {
                    GlassIconButtonWithFeedback(onClick = onBack) {
                        Icon(
                            imageVector = ChevronBackwardIcon,
                            contentDescription = "返回",
                            // **光学居中**（用户 2026-11-29）：箭头是三角形结构，数学居中时
                            // 视觉重心偏右、看着"往右坠"⇒ 往左挪一点才同心。固定 1dp
                            //（按图标宽度的 1/6 会随图标尺寸漂）。
                            modifier = Modifier.graphicsLayer {
                                translationX = -1.dp.toPx()
                            },
                        )
                    }
                },
                actions = {
                    GlassIconButtonWithFeedback(onClick = onRestartAod) {
                        Icon(
                            imageVector = RefreshIcon,
                            contentDescription = "重启锁屏编辑器",
                        )
                    }
                },
            )
            // 弹窗等浮层：必须在 Scaffold 子树内（本函数自带 Scaffold，见上方 KDoc）。
            overlay()
        }
    }
}

/** 每个页签的滚动容器。滚动状态由 Host 提供（[LocalPageScroll]）—— 顶栏收起跟它 1:1 联动。 */
@Composable
internal fun TabColumn(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberPageScroll())
            // 顶部留白 = 顶栏展开态高度（[TabHost] 实测提供，2026-10-15 顶栏均匀模糊）：
            // 内容初始从顶栏下面开始，滚动时这段留白先滚走、内容从顶栏玻璃下穿过。
            // 功能、设置和关于页共用这段滚动尾部留白，控制最后一张卡与悬浮底栏的距离。
            .padding(top = LocalTopBarHeight.current, bottom = 94.dp),
    ) {
        content()
    }
}

/**
 * 主页的状态卡（2026-10-29 从关于页搬回）—— **样式照 HyperMusicCover 的激活卡搬过来**（2026-09-29 用户指定）。
 *
 * ⚠️ **只搬了样式**：检测逻辑、状态判定、`settled` 语义全是我们自己的（用户明确"我们只是搬样式"）；
 * 卡片**不可点**（HyperMusicCover 那张点一下会重新检测，我们不做那套交互）。
 *
 * ## 布局不是"几行文字排成一列"，而是三个盒子叠着放
 *
 * 照搬它的做法（它自己的注释写明是学 KernelSU 的 HomeMiuix 卡片）：
 * 左上 = 状态 + 版本号，左下 = `HyperExtreme`，右下 = 一个 **110dp 的大图标故意溢出卡片**
 * （`offset(27dp, 31dp)` 把它推出右下角，溢出部分靠卡片裁切）——
 * 左下与右下在对角上互相抵住，中间那片空正是"不显拥挤"的关键；三样排成一列就会挤在顶部。
 *
 * 外层那个 `Row(IntrinsicSize.Min)` 是**必需的**：里面几个盒子都是 `fillMaxSize()`、自己贡献不了高度，
 * 没有这一层卡片会塌成一行文字那么高（这条也是从它那儿学来的）。
 *
 * ## 三态配色（用户指定）
 *
 * **激活 = 绿、有 LSPosed 无 Root = 橙、无 LSPosed = 红**。卡面是固定色值（不跟动态取色），
 * 深浅色各一套；图标用 Material Icons 的 `check_circle_outline` / `error_outline`（见 `ui/icons/StatusIcons.kt`）。
 *
 * 2026-11-25：主页三张卡片改成磨砂玻璃后，传 [glassBackdrop] 时卡面透明，三态色改为
 * **卡面淡染（18%，暗色 22%）+ 图标 tint**，文字走 `onSurface`（用户定「颜色不用太重，能看出来就行」）。
 */
@Composable
internal fun BigStatusCard(
    activated: Boolean,
    hasRoot: Boolean?,
    version: String,
    /** 激活状态是否**已经确认**。[MaskUiState.activationSettled] —— false 时不能急着说"未激活"。 */
    settled: Boolean,
    /**
     * `noRoot` 档（已激活但 su 不可用）点击时执行 —— 重测 root。
     *
     * 2026-11-24：原来这活儿是主页一张独立的「未检测到Root」卡（橙卡 + 箭头）干的，
     * 用户要求删卡、把它并进状态卡：该档整卡可点，行为与其他可点卡一致
     *（`Card(insideMargin = 0)` + 内容 `.clickable { haptic(); … }`，涟漪被卡片圆角裁剪）。
     */
    onNoRootClick: (() -> Unit)? = null,
    /**
     * 磨砂卡面的采样源（2026-11-25，主页用）。
     *
     * 非空时卡面改「透明 + `textureBlur`」，三态色不再铺满卡面，只做**很淡的染色**
     *（用户 2026-11-25 定「颜色不用太重，能看出来就行」）+ 图标 tint 体现；
     * `null` 保持原来的实色卡面。
     */
    glassBackdrop: LayerBackdrop? = null,
) {
    // "已激活但没有 root" = 模块装上也用不了（替换、探壁纸尺寸都要 su），所以单独一档配色（橙）。
    val noRoot = activated && hasRoot == false
    // 还没确认、也没读到激活：LSPosed 的 binder 是跨进程送来的，首帧常常早于它到达。
    // 这会儿就写"未激活"会白闪一下（R8 加快启动后必现），所以先按中性色说"正在检测…"。
    val probing = !settled && !activated
    val active = activated && !noRoot
    // 卡面是固定色值、不跟动态取色，所以深浅色得自己判（和 RoleCard 一个套路）。
    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    val containerColor = when {
        probing -> MiuixTheme.colorScheme.surfaceContainerHigh
        active -> if (dark) StatusCardGreenDark else StatusCardGreenLight
        noRoot -> if (dark) StatusCardAmberDark else StatusCardAmberLight
        else -> if (dark) StatusCardRedDark else StatusCardRedLight
    }
    val glyphTint = when {
        probing -> MiuixTheme.colorScheme.onSurfaceContainerVariant
        active -> StatusCardGreenGlyph
        noRoot -> StatusCardAmberGlyph
        else -> StatusCardRedGlyph
    }
    val statusText = when {
        probing -> "正在检测…"
        !activated -> "模块未激活"
        // 2026-11-24：原来这里写「模块未激活（无 Root）」，用户要求改成这句 —— 同时它也是
        // 「点击以刷新」的提示语（整卡可点，见 [onNoRootClick]）。
        noRoot -> "无Root（点击以刷新）"
        else -> "模块已激活"
    }
    // 只有 `noRoot` 档需要点击（重测 root）；其余档不可点，行为与改造前一致。
    val clickable = noRoot && onNoRootClick != null
    val haptic = rememberClickHaptic()
    // 磨砂分支的淡染颜色：与上面 `containerColor` 同一套三态判据，但用**图标色**（更饱和）
    // 而不是近白的卡面色 —— 近白色叠上去等于没染。
    val statusTint = when {
        probing -> null
        active -> StatusCardGreenGlyph
        noRoot -> StatusCardAmberGlyph
        else -> StatusCardRedGlyph
    }
    val cardDecor = if (glassBackdrop != null) {
        rememberGlassCardModifier(glassBackdrop, statusTint)
    } else {
        Modifier
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .padding(top = 12.dp)
            .height(IntrinsicSize.Min),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Card(
            // 用 miuix 官方的 Card（圆角、内容色、按压反馈都跟系统一致）；`insideMargin` 用官方默认值。
            // 文字颜色**刻意不显式指定**：默认 contentColor 在深浅两套卡面上都读得清
            //（HyperMusicCover 也只传 `color`）。
            //
            // ⚠️ 2026-11-25：磨砂分支的卡面是透明的，`contentColor` 必须显式给 `onSurface`
            // —— 传 `Color.Transparent` 会让上面那套「不指定颜色」的 Text 全变透明。
            modifier = Modifier
                .fillMaxWidth()
                .then(cardDecor),
            colors = if (glassBackdrop != null) {
                CardDefaults.defaultColors(Color.Transparent, MiuixTheme.colorScheme.onSurface)
            } else {
                CardDefaults.defaultColors(color = containerColor)
            },
        ) {
            Box(
                // miuix 的 `CardDefaults.InsideMargin` 就是 `PaddingValues(0.dp)` ⇒ 这层 Box
                // 正好铺满整张卡，clickable 加在这里 = **整卡可点**（含四边），涟漪被 Card 的
                // 圆角裁掉 —— 与 `AppEntryCard` / `RunningWallpaperCard` 的可点写法完全一致。
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = clickable) {
                        haptic()
                        onNoRootClick?.invoke()
                    },
            ) {
                // 右下角的大图标：先铺满，再用 offset 推出右下角，溢出的一角被卡片裁掉。
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .offset(27.dp, 31.dp),
                    contentAlignment = Alignment.BottomEnd,
                ) {
                    Icon(
                        imageVector = if (active) CheckCircleOutlineIcon else ErrorOutlineIcon,
                        contentDescription = null,
                        tint = glyphTint,
                        modifier = Modifier.size(110.dp),
                    )
                }
                // 左下角：应用名（HyperMusicCover 那里放的是模块名）。
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp, 10.dp),
                    contentAlignment = Alignment.BottomStart,
                ) {
                    Text(text = "HyperExtreme", fontSize = 16.sp, fontWeight = FontWeight.Medium)
                }
                // 左上角：状态 + 版本号。
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp, 14.dp),
                    contentAlignment = Alignment.TopStart,
                ) {
                    Column {
                        Text(text = statusText, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(1.dp))
                        // `versionName` 是 "1.0 Beta5"（不带 v），界面统一拼一个 "v" 显示。
                        Text(text = "v$version", fontSize = 15.sp)
                    }
                }
            }
        }
    }
}

/**
 * 状态卡的三个色值。
 *
 * 绿、红两套是**照 HyperMusicCover 抄的**：`0xFFDFFAE4` / `0xFF1A3825`（图标 `0xFF36D167`）、
 * `0xFFFDE8E8` / `0xFF3D1C1C`（图标 `0xFFDC3545`）。
 * **橙那套是我们自己配的**（它只有"激活/未激活"两种状态，没有"无 Root"这一档），
 * 沿用同一套明度关系。
 *
 * `internal` 而不是 `private`：橙那套只有状态卡的 `noRoot` 档在用；2026-11-24 之前主页还有一张
 * 独立的「未检测到Root」卡共用它（用户要求"同一个橙"），那张卡已删除、职责并进状态卡。
 */
internal val StatusCardGreenLight = Color(0xFFDFFAE4)
internal val StatusCardGreenDark = Color(0xFF1A3825)
internal val StatusCardRedLight = Color(0xFFFDE8E8)
internal val StatusCardRedDark = Color(0xFF3D1C1C)
internal val StatusCardAmberLight = Color(0xFFFDEEDC)
internal val StatusCardAmberDark = Color(0xFF3A2B14)
internal val StatusCardGreenGlyph = Color(0xFF36D167)
internal val StatusCardAmberGlyph = Color(0xFFE08A2B)
internal val StatusCardRedGlyph = Color(0xFFDC3545)

/**
 * 从 `LocalContext.current` 给的 Context 里解出 Activity。
 *
 * 它通常是 Activity 本身，但也可能是包了一层的 ContextWrapper（主题包装之类），所以逐层往上找。
 * 解不出来返回 null —— 调用方自己兜住，不能因为拿不到 Activity 就崩。
 */
private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

internal fun appVersion(context: Context): String = runCatching {
    context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0"
}.getOrDefault("1.0")

/** 关于页版本号：`v1.0 Beta7(1070018)`（与「检查更新」弹窗的写法一致）。 */
internal fun appVersionLabel(context: Context): String = runCatching {
    val pi = context.packageManager.getPackageInfo(context.packageName, 0)
    "v${pi.versionName ?: "1.0"}(${pi.longVersionCode})"
}.getOrDefault("v${appVersion(context)}")

/** 系统属性（MIUI/HyperOS 版本号都在这里）。 */
internal fun systemProperty(key: String): String? = runCatching {
    val clazz = Class.forName("android.os.SystemProperties")
    clazz.getMethod("get", String::class.java).invoke(null, key) as? String
}.getOrNull()?.takeIf { it.isNotBlank() }

internal fun osVersionName(): String =
    systemProperty("ro.mi.os.version.name")
        ?: systemProperty("ro.miui.ui.version.name")
        ?: "未知"

internal fun androidVersionName(): String =
    "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})"

internal fun deviceName(context: Context): String = runCatching {
    android.provider.Settings.Global.getString(context.contentResolver, "device_name")
}.getOrNull()?.takeIf { it.isNotBlank() } ?: Build.MODEL

// `PendingImport` 与 `sameSize` 2026-09-29 一并搬去 `MaskDetailActivity.kt` —— 它们只服务
// 二级页的"选图 → 尺寸校验"那条链，一级页面已经不用了。

/**
 * 对话框里的两个按钮：主按钮用 miuix 的 primary 配色。
 *
 * 2026-09-29 由 `private` 改为 `internal`：二级页（[MaskDetailActivity]）与共用的
 * [RestartDialog] 都在别的文件里用它。
 *
 * 2026-11-03 加 [danger]：**警示档**，给「删除此组合？」这类不可恢复的确认用；
 * 默认 false，原有调用一个字都不用改。
 *
 * ## 2026-11-18：换 `GlassDialogButton`（miuix 0.9.5）
 *
 * 弹窗外壳换成玻璃之后，原来的 `TextButton` + `textButtonColors()`（`secondaryVariant`
 * 底 + `onSecondaryVariant` 字）在玻璃面上对比度不够，用户实测「看不清」。
 * 改成官方的 `GlassDialogButton` —— 它的三档配色就是为 `glassDialogSurface` 调的：
 *
 * | 档 | 底 | 字 |
 * | --- | --- | --- |
 * | `Normal` | `onBackground @ 6%(浅)/14%(深)` | `onBackground @ 0.9` |
 * | `Primary` | `primary` | `onPrimary` |
 * | `Destructive` | 同上淡底 | **`error` 红字** |
 *
 * ⚠️ **`danger` 的视觉变了**（2026-11-18 用户定「以官方为准」）：旧版是 **`error` 红底 +
 * `onError` 白字**，新版是**淡底 + 红字**。这是官方玻璃对话框的写法，视觉更轻。
 *
 * `weight(1f)` 让一组弹窗按钮等宽分配。
 */
@Composable
internal fun RowScope.TextButtonLike(
    text: String,
    primary: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val haptic = rememberClickHaptic()
    GlassDialogButton(
        onClick = {
            haptic()
            onClick()
        },
        modifier = Modifier.weight(1f),
        role = when {
            danger -> GlassDialogButtonRole.Destructive
            primary -> GlassDialogButtonRole.Primary
            else -> GlassDialogButtonRole.Normal
        },
    ) {
        Text(text = text, style = MiuixTheme.textStyles.button)
    }
}
