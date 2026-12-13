package com.frederic22.hyperextreme.hook

import android.content.Context
import android.os.Bundle
import android.util.Log
import android.view.View
import com.frederic22.hyperextreme.data.MaskPrefs
import com.frederic22.hyperextreme.data.MaskProvider
import com.frederic22.hyperextreme.data.MaskRole
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Method

/**
 * LSPosed 入口，基于 libxposed **API 102**。
 *
 * API 102 规定：目标 102 的模块不能再调用旧的 `de.robv.android.xposed` API，所以这里统一使用
 * 拦截器链：[XposedInterface.Hooker.intercept] 里不调用 `chain.proceed()` 就等于短接原方法。
 * 作用域写在 `META-INF/xposed/scope.list`（`com.miui.aod`，覆盖其 `:keyguardeditor` 子进程）。
 *
 * 工作方式（没有开关，设了图就生效）：
 * * 主路径是**真正替换文件**：`HookRuntime.syncFiles` 把 subject / subject_mask / crop_subject
 *   写进系统实际使用的位置（**只写不删**；"替换前备份 / 还原"整组逻辑 2026-10-15 已按用户要求删除）；
 * * 下面这些 hook 只是兜底：编辑器重新生成这些文件时立刻改写回我们的内容，防止被覆盖回去。
 */
class HookEntry : XposedModule() {

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        HookRuntime.installLogger(param.processName) { message -> log(Log.INFO, TAG, message) }
        HookRuntime.log(
            "模块加载：framework=${getFrameworkName()} ${getFrameworkVersion()}," +
                " api=${getApiVersion()}," +
                " systemServer=${param.isSystemServer()}",
        )
        // 版本自证：排查"到底装的是哪一版"用。每次改动都更新 [BUILD_TAG]。
        HookRuntime.log("模块构建：$BUILD_TAG（进程=${param.processName}）")
        // ⚠️⚠️ **这里不要装 SystemUI 的 hook** —— 2026-09-28 真机日志实测的结论：
        //
        // `ModuleLoadedParam` **不提供宿主的 classLoader**，而 `javaClass.classLoader` 是
        // LSPosed 给模块自己用的**独立 classLoader**（parent 是 BootClassLoader，日志里显示为 `n1`）。
        // 用它去 `Class.forName("com.android.systemui.…")` 四处都是"未找到 xxx"，
        // 一个 hook 都装不上 —— 而且它会把幂等位占掉，等 `onPackageReady` 带着**正确的**
        // `param.classLoader` 进来时被挡回，于是永远装不上。
        //
        // 宿主的 classLoader 只有 `PackageReadyParam.classLoader` 这一个正规来源，所以主路在
        // [onPackageReady]。这里只做两件事：记一条日志（它是"模块确实进了 SystemUI"的第一手证据），
        // 以及起一个兜底线程（万一 onPackageReady 不来）。
        if (param.processName == SYSTEM_UI_PACKAGE) {
            HookRuntime.log("SystemUI 进程已加载模块，等 onPackageReady 提供宿主 classLoader")
            startSystemUiLoaderFallback()
        }
    }

    /**
     * `onPackageReady` 万一不触发时的兜底：等 Application 起来，用它的 classLoader 再试。
     *
     * 只在**主路还没成功**时才动手（[systemUiHooksInstalled] 是"成功才置位"，
     * 见 [installSystemUiHooks]），一旦主路装上了这个线程立刻退出。
     */
    private fun startSystemUiLoaderFallback() {
        Thread {
            repeat(SYSUI_LOADER_FALLBACK_ATTEMPTS) {
                Thread.sleep(SYSUI_LOADER_FALLBACK_INTERVAL_MS)
                if (systemUiHooksInstalled.get()) return@Thread
                val loader = HookRuntime.appContext()?.classLoader
                if (loader != null) {
                    HookRuntime.log("SystemUI 兜底：@onPackageReady 未到，用 Application 的 classLoader 重试")
                    installSystemUiHooks(loader)
                    return@Thread
                }
            }
        }.start()
    }

    /**
     * app classloader 就绪、Application 还没创建。这里只挂 hook；
     * 真正的文件替换在第一次读配置时做（那时 Application 已经可用）。
     */
    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        // **在这里读模块偏好**（不是 onModuleLoaded）—— HyperChanger 就是这么做的：
        // 那时框架已经完全就绪，`getRemotePreferences` 一定拿得到；而我们原先放在 onModuleLoaded，
        // 一旦那次拿到 null，SystemUI 里又没有可靠的 Context，整个「景深」功能就会**静默失效**。
        bindPreferences()
        if (param.packageName == MODULE_PACKAGE) {
            // LSPosed 会把模块加载进它自己的进程：勾选即"已激活"，不必等目标应用先跑。
            HookRuntime.markSelfInjected()
            return
        }
        if (param.packageName == SYSTEM_UI_PACKAGE) {
            // 这是**唯一**能拿到宿主 classLoader 的地方，SystemUI 那条链的主路就在这。
            HookRuntime.log(
                "SystemUI 包就绪（onPackageReady）：loader=${param.classLoader.javaClass.simpleName}",
            )
            installSystemUiHooks(param.classLoader)
            return
        }
        if (param.packageName == WALLPAPER_PACKAGE) {
            // **进程代际标记**（2026-11-15）：放在所有 hook 之前 —— 即使下面的探针一个都没装上，
            // 「壁纸进程重启」这件事也必须能被 SystemUI 侧的 [WallpaperProcWatch] 看见
            // （它靠 pid 变化触发"当前链自动关闭"）。
            //
            // ⚠️ **必须先认进程名**（2026-12-05 修，用户拍板）：`param.packageName` 的语义是
            // 「哪个包的代码就绪了」，**不是**「当前进程属于哪个包」。`com.android.settings:search`
            // 会加载 miwallpaper 的类（壁纸缩略图 / 预览那条链），LSPosed 于是在那个进程里也回调
            // 一次 `packageName = "com.miui.miwallpaper"` ⇒ 把**设置进程的 pid** 写进 `wp_pid`
            // ⇒ SystemUI 判成「壁纸进程重启」并误关当前链。
            // 真机日志三次全是它：12-04 18:32（19091）/ 12-04 22:01（32097）/ 12-05 19:52（27903），
            // 而壁纸主进程（pid 4802）从开机第 14.9 秒起一直没死。
            // 只有真正的壁纸主进程才有资格改这一代标记；拿不到进程名就**不写**（宁可漏报，不可误关）。
            if (isWallpaperProcess()) {
                runCatching { markWallpaperProcess() }
            } else {
                HookRuntime.log(
                    "WALLPAPER_PROC 跳过写代际标记：本进程=" +
                        runCatching { android.app.Application.getProcessName() }.getOrNull() +
                        "，不是壁纸主进程",
                )
            }
            // 【只读探针】miwallpaper「是否同一张壁纸」判定（2026-10-21）。
            // 只打印、不修改任何返回值；用途见 WallpaperProbe 类注释。
            HookRuntime.log("miwallpaper 包就绪：安装探针 + 视差覆盖桌面（动画抑制）")
            guard("壁纸探针") { WallpaperProbe.install(this, param.classLoader) }
            guard("视差覆盖桌面-壁纸侧") { ParallaxDesktopGuard.installWallpaper(this, param.classLoader) }
            // 空间壁纸：把系统壁纸的**真实 alpha** 桥给 SystemUI（解锁淡出不猜时长）。
            // 真值来源 = `UniversalWallpaper$UniversalEngine#h(float, SurfaceControl)` 里的 setAlpha。
            guard("空间壁纸-壁纸alpha") { SpatialWallpaperAlpha.install(this, param.classLoader) }
            // **关掉系统对壁纸 leash 的 zoom-out**（2026-11-15）：它只缩放我们这些 leash 子层，
            // 系统壁纸自己有 `Wallpaper Transform wrapper` 补偿 ⇒ 真机「进桌面时有轻微摆动缩放」。
            guard("壁纸 zoom-off") { WallpaperZoomOff.install(this, param.classLoader) }
            return
        }
        if (param.packageName == AICR_PACKAGE) {
            // AICR 服务端兜底（2026-11-05）：部分设备直连 getPluginBinder 返回空 + Status=-1。
            // 这里只挂服务端方法，诊断 + 插件管理器兜底；拿不到类就静默跳过。
            HookRuntime.log("AICR 包就绪：安装插件兜底 hook")
            guard("AICR 插件兜底") { AicrHook.install(this, param.classLoader) }
            return
        }
        // 「LOGO 调整」（2026-12-02）：两个包各装一条链。**开关不在这里判断** ——
        // hook 常驻、每次调用读系统属性，用户开开关时只要重启一次目标进程即可，
        // 不需要重装模块。
        if (param.packageName == SETTINGS_PACKAGE) {
            HookRuntime.log("Settings 包就绪：安装 LOGO 调整 hook")
            guard("LOGO调整-设置页") { LogoHook.installSettings(this, param.classLoader) }
            return
        }
        if (param.packageName == UPDATER_PACKAGE) {
            HookRuntime.log("Updater 包就绪：安装 LOGO 调整 hook")
            guard("LOGO调整-更新页") { LogoHook.installUpdater(this, param.classLoader) }
            return
        }
        if (param.packageName != TARGET_PACKAGE) return
        val loader = param.classLoader
        HookRuntime.log("目标包就绪：${param.packageName}，开始安装 hook")
        guard("WallpaperInfo#getSubjectBitmap") { hookSubjectBitmapCache(loader) }
        guard("BitmapUtil 读") { hookBitmapReaders(loader) }
        guard("BitmapUtil 写") { hookBitmapWriters(loader) }
        guard("模板文件复制") { hookFileCopies(loader) }
        guard("模板配置写入") { hookTemplateInfoWriter(loader) }
        guard("TemplateFileProvider") { hookTemplateProvider(loader) }
        // 编辑器（aod）侧的景深整套 —— **与 HyperChanger 的 AOD 分支一一对应**，
        // 见 [installDepthEffectHook] / [installAodThirdPartyWallpaperDepthHook]。
        // 与"替换文件"那条链**完全无关**：只看开关、只改编辑器状态，不改任何文件，
        // 所以都不过 [mayReplace]（那个闸门要求 `protecting`），也不参与保护期。
        guard("编辑器景深-阈值与避让") { installDepthEffectHook(loader) }
        guard("编辑器景深-壁纸能力位") { installAodThirdPartyWallpaperDepthHook(loader) }
        // 只读诊断：把编辑器算出来的景深按钮状态打出来（0=系统判不支持 / 4=遮挡被打回）。
        guard("编辑器景深-按钮状态诊断") { hookHierarchyStatusDiagnostic(loader) }
        // 视频景深生成（2026-11-28）：`com.xiaomi.aiservice` 有一份包名白名单
        //（`shared_prefs/authorize.xml`），**只有 `com.miui.aod` 这些系统应用在册**。
        // 我们的 app 直接调会被静默拒绝（`isSupport=false` / `segmentByFd` 返回 0 但不回调），
        // 所以只能借 aod 的身份跑。**主进程和 `:keyguardeditor` 都要装** ——
        // 主进程只在息屏期间存在，平时留下的是编辑器子进程，靠文件 rename 去重。
        guard("视频景深生成") { VideoSegmentWorker.install(loader) }
        guard("灭亮屏结束保护") { HookRuntime.installScreenDisarmAsync() }
        // 「点选图 → hook 探测壁纸原图」：App 在模块界面点「选择图片」时会写一个请求号并唤醒本进程，
        // 这里在启动点先试一次（provider 那条路见 [hookTemplateProvider]）。
        guard("壁纸探测（启动即响应）") { HookRuntime.probeWallpaperOnStart() }
        // 「强制锁屏元素深浅 → 时间与锁屏内容」的编辑器扩展（2026-10-11 用户拍板）：
        // 只在锁屏编辑进程（:keyguardeditor）装 —— 编辑界面里的时钟预览跟随强制档；
        // 主进程（AOD 息屏）与 :tinykeyguardeditor（轻量版）都不装（保住"息屏不受影响"既定边界）。
        val isEditorProcess = isKeyguardEditorProcess()
        HookRuntime.log(
            "锁屏编辑扩展：本进程=${runCatching { android.app.Application.getProcessName() }.getOrNull()}，" +
                (if (isEditorProcess) "安装「时间与锁屏内容」时钟深浅 hook" else "跳过（非锁屏编辑进程）"),
        )
        if (isEditorProcess) {
            guard("锁屏编辑-时钟深浅") { LockScreenTone.installEditor(this, loader) }
        }
    }

    /** 当前是否在 `com.miui.aod:keyguardeditor`（锁屏编辑）进程 —— 判定方式与编辑器自身一致。 */
    private fun isKeyguardEditorProcess(): Boolean =
        runCatching { android.app.Application.getProcessName() }
            .getOrNull() == KEYGUARD_EDITOR_PROCESS

    /**
     * 当前进程是否就是 `com.miui.miwallpaper` **主进程**（子进程不算）—— 2026-12-05 新增。
     *
     * 只用于给 [markWallpaperProcess] 把关：`onPackageReady` 的 `param.packageName` 只表示
     * "哪个包的代码就绪"，`com.android.settings:search` 也会为 miwallpaper 回调一次，
     * 无条件写 `wp_pid` 会让 SystemUI 把设置进程的 pid 当成"壁纸进程重启"（详见调用点注释）。
     *
     * 拿不到进程名（返回 null）时判 `false` —— 漏报一次重启只是自愈晚一点，
     * 误报却会直接把用户正在用的链关掉，两边代价不对称。
     */
    private fun isWallpaperProcess(): Boolean =
        runCatching { android.app.Application.getProcessName() }
            .getOrNull() == WALLPAPER_PACKAGE

    /**
     * `com.android.systemui` 侧的链之一：让锁屏长按浮出的「自定义锁屏」按钮压在下沉的通知之上（本进程另有 `LockScreenTone` / `ParallaxBg` 两条独立链，互不依赖）。
     *
     * 跟"替换模板文件"那条链完全无关（作用域 2026-09-28 扩到 SystemUI 就是为了它），
     * 具体怎么做见 [LockScreenButton]。六处 hook 各司其职：
     *
     * | hook | 作用 |
     * | --- | --- |
     * | `View#onAttachedToWindow` | **认人**：按 id 名 / 文本认出按钮并记下来（这一步不搬动） |
     * | `View#onVisibilityChanged` | 按钮**变可见 → 搬动**（菜单弹出、布局参数齐了）；**变不可见 → 复原** |
     * | `View#onDetachedFromWindow` | 按钮被移出窗口 → 复原（有些实现用 `removeView` 而不是改 visibility） |
     * | `KeyguardSettingsViewBinder#bind` | 兼容路：参数里若有 View 就用它（真机上第一个参数是 ViewModel，取不到） |
     * | `KeyguardTouchHandlingInteractor#onLongPress` | 菜单出现 → 再抬一次（真机上这个回调**不会被触发**，只作兜底） |
     * | `KeyguardTouchHandlingInteractor#hideMenu` | 菜单收起 → 复原（同样可能不触发，所以上面两条复原才是主路） |
     */
    @Synchronized
    private fun installSystemUiHooks(loader: ClassLoader) {
        if (systemUiHooksInstalled.get()) return
        HookRuntime.log("SystemUI 就绪：安装锁屏按钮层级 hook（loader=${loader.javaClass.simpleName}）")
        // **宿主 loader 必须先记下来**（2026-11-14 真机）：`HookRuntime.appContext()` 原来用
        // `Class.forName("android.app.ActivityThread")`，那条走的是模块自己的 classLoader，
        // 看不见 framework 类 ⇒ SystemUI 一重启就恒返回 null ⇒ 三条链的渲染器再也起不来
        // （真机症状：属性=1、日志 tick 里 active=true，但永远没有「启动渲染器」）。
        HookRuntime.noteHostLoader(loader)
        HookRuntime.log(
            "ALIVE 宿主 loader=${loader.javaClass.name} " +
                "能看到 Instrumentation=" +
                runCatching {
                    Class.forName("android.app.Instrumentation", false, loader) != null
                }.getOrDefault(false),
        )
        // 一手来源：Application 建好的一刻就把它缓存下来（`currentApplication` 那时可能还是 null）。
        runCatching {
            hookAll(
                "android.app.Instrumentation",
                loader,
                "callApplicationOnCreate",
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val r = chain.proceed()
                        runCatching {
                            HookRuntime.noteApplication(
                                chain.getArg(0) as? android.app.Application,
                            )
                        }
                        return r
                    }
                },
            )
        }
        runCatching { HookRuntime.appContext() }
        // 「AOD 透出壁纸」（v1.22.80）：AOD 的 `AODView`/`DozeHost` 由 `com.miui.aod` 的
        // **插件 classloader 加载在本进程**（logcat：`27090 D AODView : ...`，27090 就是 SystemUI），
        // 所以 hook 必须装这里，且只能按类名认人。见 [AliveAodHost]。
        runCatching { AliveAodHost.install(this, loader) }
        // Alive 灭屏竞态保护（2026-12-07，移植自 CikeSeven fork `1f90ffd`）：桌面按电源键时
        // `scrim=KEYGUARD` 常早于 `doWallpaperBlackAnim` 几毫秒到达，仅靠 `!screenOn()` 挡不住，
        // 会把「桌面进 AOD」劫持成「锁屏进 AOD」。只写时间戳，不改系统 doze 流程。
        guard("Alive 灭屏竞态保护") { AliveSleepGuard.install(this, loader) }
        guard("Alive AOD 时钟遮蔽") { AliveAodClockGate.install(this, loader) }
        guard("Alive AOD 壁纸交接") { AliveAodWallpaperBridge.install(this, loader) }
        // 「非全屏 AOD 连续过渡」（2026-12-07，移植自 CikeSeven fork `1f90ffd`）：桌面按电源键时
        // 把系统的 `mScreenOffNeedLinkageAnim` 置 true、`dozeAfterScreenOff` 置 false，
        // 跳过 ~720ms 纯黑渐隐直接走 linkage 动画。开关 `debug.hyperextreme.alive_desk_aod`。
        guard("Alive 桌面直进AOD") { AliveDesktopAod.install(this, loader) }
        // **HyperMusicCover 共存**（2026-11-14，判据重做见 [Coexist]）。
        //
        // MC 的封面**就是锁屏壁纸纹理**（它 hook 壁纸进程的 `ImageEngineImpl` 换掉要上传的
        // bitmap），而我们的 `he-*` 是壁纸 leash 的子层 ⇒ 必然盖住它，只能让开。
        // 让开的判据要读 MC 的源头状态（`Main.sCoverMode` + `keepsWallpaper()`），
        // 而它的类只能从下面这两个 hook 里拿到 —— 不猜类名，见 [Coexist.noteReceiver]。
        runCatching {
            // 绑定模块：`Coexist` 拿到 MC 的类之后要装 `enter/exitCoverMode` 的 hook
            // （0 延迟信号，见 `Coexist.installModeHooks`）
            Coexist.bindModule(this)
            Coexist.start()
        }
        // ① 认 classloader：MC 的 ProbeReceiver 自己已被 R8 混淆，所以不看名字，
        //    只拿注册时那个实例的 classLoader 去加载 `com.os4.musiccover.Main`，成功即认到人。
        runCatching {
            hookAll(
                "android.app.ContextImpl",
                loader,
                "registerReceiver",
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val r = chain.proceed()
                        runCatching { Coexist.noteReceiver(chain.getArg(0)) }
                        return r
                    }
                },
            )
        }
        // ② 兜底：MC 推 / 收封面的唯一开关是 `op=art` 的 `off` 位
        //    （`CoverPush#pushArtToWallpaper`）。主判据读不到时才用它。
        runCatching {
            hookAll(
                "android.app.ContextImpl",
                loader,
                "sendBroadcast",
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val intent = chain.getArg(0) as? android.content.Intent
                        if (intent != null && intent.action == Coexist.ACTION) {
                            runCatching {
                                Coexist.noteBroadcast(
                                    intent.action,
                                    intent.getStringExtra("op"),
                                    intent.getBooleanExtra("off", false),
                                )
                            }
                        }
                        return chain.proceed()
                    }
                },
            )
        }
        // **壁纸进程重启监视**（2026-11-15）：miwallpaper 每次进程启动都会把 pid 写进
        // `debug.hyperextreme.wp_pid`（见 [markWallpaperProcess]）。这里比对 pid ——
        // 变了就说明我们的层全成了孤儿（父 leash 被销毁），经 provider 通知 App 自动关闭当前链。
        // 只在某条链生效时判断，空闲期不打扰。见 [WallpaperProcWatch]。
        runCatching { WallpaperProcWatch.start() }
        // 「AOD 壁纸模糊」（2026-12-06 用户要求）：方案从「miwallpaper 换壁纸效果」改成
        // **SystemUI 窗口级背后模糊** —— AOD 进出时给 `NotificationShadeWindowView` 的
        // ViewRootImpl 下 `BlurUtils.applyBlur(...)`，壁纸（含空间/光栅/Alive 层）一起被糊。
        // 系统合成器完成，不依赖 GL 时序（详见 `AodBlur` 类注释）。
        guard("AOD 壁纸模糊") { AodBlur.install(this, loader) }
        // AOD 时钟探针（2026-11-08 加，日志前缀 AODCLOCK）：挂在下面通用的
        // `View#onAttachedToWindow` 里，按「类名 com.miui.aod.* + 有 mAodClock 字段」认人 ——
        // 实测 `Class.forName("com.miui.aod.AODView", 宿主loader)` 找不到
        // （AOD 的类由它自己的 classloader 加载，宿主 loader 看不见）。
        // 只打日志、不改行为；验证完连同 AodClockProbe.kt 一起删。
        // 「空间壁纸 / 光栅 / Alive」三条渲染器开关轮询（2026-11-14 合并）：
        // 原来是三个常驻线程、每秒各唤醒一次；现在一条线程轮完三条链（见 [RendererPollers]）。
        // 上游 v1.1 在空间那条线程里接了 [Coexist] 的封面让路；本 fork 从 2026-11-29 起
        // 也统一用它（原来的 YieldGate 已删除），所以保留合并版轮询。
        RendererPollers.start()
        // 说明（2026-12-11 合并上游 v1.1）：上游在 HookEntry 里保留三条独立的
        // `while (true)` 轮询线程（各自处理 `*_stop` 属性）。本 fork 从 2026-11-14 起
        // 把三条合并成一条线程（[RendererPollers]），省两个常驻线程；上游 1109004 新增的
        // 「关闭时不再重启 miwallpaper / 桌面壁纸变化自动关闭」语义已在 [RendererPollers]
        // 里对齐（见 `HookWallpaperControl.Chain.*.stopProperty` 的处理）。
        // 「视差效果覆盖桌面」第二步：桌面主体层（TYPE_WALLPAPER 窗口）。
        // 拿 Context 的时机不稳定（SystemUI 里 currentApplication 有时还没就绪），
        // 所以后台重试几次；ParallaxBg 每帧也会兜底再试一次。
        Thread {
            repeat(20) {
                Thread.sleep(1000)
                val ctx = HookRuntime.appContext() ?: return@repeat
                if (ParallaxWallpaperWindow.ensure(ctx)) return@Thread
            }
        }.apply { isDaemon = true }.start()
        // 逐处记下"挂上没有"，交给 LockScreenButton 连同第一次拿到视图时的诊断一起回写 ——
        // 用户一眼就能看到卡在哪一处（清单见 §3.10）。
        val results = linkedMapOf<String, Boolean>()
        // **路 0（真正管用的那条）**：按 id 名认人。
        //
        // `addViews` / `bind` 都是"窗口构建时只调用一次"的方法，而那一刻 hook 还没装上
        // （真机日志：四处 hook 全 `已挂`，却连一条 `已拿到…` 都没有）。所以主路改成
        // 监听 **View 进窗口** —— 不管按钮是谁建的、什么时候建的，只要它进了窗口就能认出来。
        // `View#onAttachedToWindow` 在 SystemUI 里非常高频，所以里面第一件事是
        // `ready()` 快速返回（拿到按钮之后立即短路）。
        results["视图入窗认人"] = attempt("View#onAttachedToWindow 按 id 认人") {
            hookAll(
                VIEW_CLASS,
                loader,
                "onAttachedToWindow",
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val view = chain.getThisObject() as? View
                        // 「替换后自动灭亮屏」的接收器：借高频的视图入窗顺手装一次（幂等）。
                        view?.let { runCatching { ScreenFlash.install(it.context) } }
                        // 探针：AOD 的宿主 View（类名 com.miui.aod.* 且带 mAodClock 字段）。
                        // 必须在下面 ready() 短路**之前**判，否则按钮一拿到就再也不进来了。
                        if (view != null && AodClockProbe.isCandidate(view)) {
                            val r = chain.proceed()
                            AodClockProbe.onAodViewAttached(view)
                            // 「AOD 透出壁纸」（v1.22.80）：AOD 的类由**插件 classloader** 加载在
                            // 本进程（SystemUI）里，所以 hook 装这儿、按类名认人，见 [AliveAodHost]。
                            runCatching { AliveAodHost.onAodViewAttached(view) }
                            return r
                        }
                        if (LockScreenButton.ready()) return chain.proceed()
                        val result = chain.proceed()
                        LockScreenButton.attachIfTarget(view)
                        return result
                    }
                },
            )
        }
        // 路 1：锁屏根视图 —— `addViews(ConstraintLayout)` 的参数就是 `keyguard_root_view`，
        // 按钮也正是在这个方法里被 addView 进去的（所以要在 proceed 之后再去搜）。
        // 它是"拿不到按钮"时的兜底起点，比只靠 bind 稳。
        results["根视图addViews"] = attempt("锁屏根视图 addViews") {
            hookAll(
                KEYGUARD_SETTINGS_SECTION,
                loader,
                "addViews",
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed()
                        LockScreenButton.attachKeyguardRoot(chain.getArgs().getOrNull(0) as? View)
                        return result
                    }
                },
            )
        }
        // 路 2：按钮本体。
        //
        // ⚠️ 真机日志写明这个 `bind` 的**第一个参数不是 View**（是 `KeyguardSettingsViewModel`），
        // 所以不能按位置取 —— 在参数里找第一个 View 类型，找不到就算了（主路是 onAttachedToWindow）。
        results["按钮bind"] = attempt("锁屏设置按钮 bind") {
            hookAll(
                SETTINGS_VIEW_BINDER,
                loader,
                "bind",
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed()
                        val view = chain.getArgs().firstOrNull { it is View } as? View
                        LockScreenButton.attach(view, "KeyguardSettingsViewBinder#bind")
                        return result
                    }
                },
            )
        }
        // 路 3：按钮可见性变化 —— 按钮真正变可见时视图树才齐全，这时重算 Z 最准（见 LockScreenButton）。
        // 高频方法，但 `onVisibilityChanged` 里第一步就是引用比对、不命中立即返回。
        results["按钮显隐"] = attempt("按钮可见性变化") {
            hookAll(
                VIEW_CLASS,
                loader,
                "onVisibilityChanged",
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed()
                        // 按钮还没拿到时直接返回 —— 免得为了一个必然命不中的比对去取参数。
                        if (LockScreenButton.hasButton()) {
                            val args = chain.getArgs()
                            LockScreenButton.onVisibilityChanged(
                                args.getOrNull(0) as? View,
                                args.getOrNull(1) as? Int ?: -1,
                            )
                        }
                        return result
                    }
                },
            )
        }
        // 路 4：按钮被移出窗口 —— 有些实现用 `removeView` 而不是改 visibility，那样只会走这里。
        // 同样是「菜单收起就复原」的保险（不复原会让抬起来的那一支压住解锁密码层）。
        results["按钮移除"] = attempt("按钮移除复原") {
            hookAll(
                VIEW_CLASS,
                loader,
                "onDetachedFromWindow",
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed()
                        if (LockScreenButton.hasButton()) {
                            LockScreenButton.onButtonDetached(chain.getThisObject() as? View)
                        }
                        return result
                    }
                },
            )
        }
        results["菜单显隐"] = attempt("锁屏长按菜单显隐") {
            val longPress = hookAll(
                TOUCH_INTERACTOR,
                loader,
                "onLongPress",
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed()
                        LockScreenButton.onMenuShown()
                        return result
                    }
                },
            )
            val hideMenu = hookAll(
                TOUCH_INTERACTOR,
                loader,
                "hideMenu",
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed()
                        LockScreenButton.onMenuHidden()
                        return result
                    }
                },
            )
            longPress && hideMenu
        }
        // 锁屏侧的景深：编辑器和锁屏是**两套**判定/状态，这里补的是锁屏那套（见 [hookDepthLockScreen]）。
        guard("锁屏景深图像阈值") { hookDepthImageThreshold(loader) }
        guard("锁屏景深整套") { hookDepthLockScreen(loader) }
        results["景深阈值"] = runCatching {
            Class.forName(DEPTH_THRESHOLD_CLASS, false, loader)
            true
        }.getOrDefault(false)
        // 「强制锁屏元素深浅模式」（2026-10-11，需求一）：7 个元素 × 9 个消费端覆盖点，全部在
        // SystemUI 进程。与「锁屏按钮置顶」「景深」两条链完全无关（不改文件、不看保护期、
        // 不动判定源字段），装不上也不影响它们；实现与全部注释见 [LockScreenTone]。
        results["强制深浅"] = attempt("强制锁屏元素深浅") { LockScreenTone.install(this, loader) }
        // 「锁屏内容闸门」（2026-11-19）：`StatusBarStateControllerImpl#setState` 的**唯一** hook 点。
        // 三条景深主体链（空间 / 光栅 / Alive）要靠它判断"主体该不该存在" —— 解锁后下拉通知中心时，
        // 背景走的是"包含下方"的捕获管线（不尊重可见性/alpha），主体会被连同背景一起取走。
        // 视差链也改为订阅它（同一方法被同一模块 hook 两次会互相覆盖）。
        results["锁屏内容闸门"] = attempt("锁屏内容闸门") { KeyguardContentGate.install(this, loader) }
        // 「前台三态闸门」（2026-12-01）：锁屏 / 桌面 / 别的 app。三条带传感器的链（视差 / 空间 /
        // 光栅）靠它在"不该驱动"时把传感器摘掉 —— 各链原本只在灭屏和销毁时注销，仅锁屏档解锁后、
        // 全局档进别人 app 后都还在每秒 50~120 次回调（用户在 Scene 上看到的 SystemUI 占用抬升）。
        // **必须排在「锁屏内容闸门」之后**：它订阅 `KeyguardContentGate` 的状态。
        results["前台闸门"] = attempt("前台三态闸门") { ForegroundGate.install(this, loader) }
        // 「视差壁纸效果」（2026-10-12，需求三）：在锁屏树最底插背景层（只盖系统壁纸）+
        // 主体/背景的相对位移。同样**自成一条链**：不改文件、不看保护期、不碰前三条链的覆盖点；
        // 开启状态与图片都从 provider 读（App 是权威）。实现与全部设计见 [ParallaxBg]。
        results["视差壁纸"] = attempt("视差壁纸效果") { ParallaxBg.install(this, loader) }
        // 「空间壁纸 · 锁屏前景层」（2026-10-28）：空间壁纸的 GL 层挂在**锁屏壁纸 leash** 上，
        // 全屏不透明 ⇒ 系统锁屏壁纸已被盖住；只剩 SystemUI 窗口里的 `keyguard_foreground_layer`
        // （景深主体 + 色带 + 装饰）还压在上面。这一条负责在锁屏/全局档把它撤掉。
        // 与视差**完全独立**：不读写任何 parallax 字段、不碰 ParallaxBg 的 View 树。
        results["空间壁纸前景层"] = attempt("空间壁纸-锁屏前景层") {
            SpatialForegroundHider.install(this, loader)
        }
        // 「封面让位」的**直接驱动**（2026-11-13 立，2026-11-29 改用上游 [Coexist]）：
        // Coexist hook 了 MC 的 `enterCoverMode/exitCoverMode`（0 延迟），状态一变就当场
        // 淡掉/淡回锁屏份，不必等三条轮询（轮询里那几处判断保留作兜底，两者都幂等）。
        // 本 fork 原来的 YieldGate（读 Enhanced 写的 `hyperextreme_yield_cover`）已删除。
        runCatching {
            val lastYield = java.util.concurrent.atomic.AtomicBoolean(false)
            Coexist.addListener {
                val on = Coexist.musicCoverOn
                if (lastYield.getAndSet(on) == on) return@addListener
                if (on) SpatialRenderer.fadeOutAndStop() else SpatialRenderer.resumeFromMusic()
                // 视差那条链也走同一个边沿，不再需要自己的轮询线程。
                runCatching { ParallaxBg.onCoverChanged(on) }
            }
        }
        // 「空间壁纸 · 解锁淡出」（2026-10-28）：系统原生过渡里模糊/放大我们能跟上
        // （前者是窗口后处理、后者是 leash 的 setMatrix），唯独 alpha 跟不上 ——
        // 真正的淡出由 miwallpaper 对自己那两个 Surface 做，我们是 leash 的兄弟层。
        // 这一条在「壁纸开始退场」时给我们的 SC 补一条 alpha 渐隐。
        results["空间壁纸解锁淡出"] = attempt("空间壁纸-解锁淡出") {
            SpatialUnlockFade.install(this, loader)
        }
        // 「空间壁纸 · AOD 适配」（2026-10-30）：系统的压暗/全黑走壁纸专有通道
        // （`setWallPaperAnimProcess`），不辐射我们的子层 ⇒ 自己补压暗；
        // 前景主体在 AOD 里要"同步缩小 + 淡出"；进 AOD 先归位再冻结传感器。
        results["空间壁纸AOD"] = attempt("空间壁纸-AOD") {
            SpatialAod.install(this, loader)
        }
        // 「Alive 三态状态源」（2026-11-08）：`ScrimController#updateScrims` 的 `mState`
        // 是 AOD / 锁屏 / 解锁的**唯一权威**。`doWallpaperBlackAnim` 太早（keyguard 还锁着），
        // 靠它分不出「回锁屏」和「直接进桌面」⇒ AOD→桌面的 tr=2 永远跑不到。
        // 只推状态给 `AliveRenderer.onScrimState`，不接管任何系统行为。
        results["Alive三态状态源"] = attempt("Alive-scrim 状态") {
            AliveScrim.install(this, loader)
        }
        // **一处都没挂上就不占幂等位** —— 关键：上一版是"进函数就置位"，结果用错的 loader
        // 试一次（四处全"未找到"）之后，`onPackageReady` 带着正确 loader 再来就被挡回了。
        // 现在改成"成功才置位"，错的 loader 试过还能等对的。
        val anyOk = results.values.any { it }
        if (anyOk) systemUiHooksInstalled.set(true)
        val summary = "loader=${loader.javaClass.simpleName}｜" +
            results.entries.joinToString("，") { (name, ok) -> "$name=${if (ok) "ok" else "失败"}" }
        // 安装结果先存着：等第一次真的拿到视图（那时才**一定**有 Context）再随诊断一起回写。
        LockScreenButton.recordInstall(summary)
        HookRuntime.log("锁屏按钮 hook 安装结果：$summary（本轮${if (anyOk) "已生效" else "全部失败，等下一个 loader"}）")
    }

    /**
     * 替换型 hook 的统一闸门。
     *
     * 保护结束时（主路 = 替换完成时 App 直接结束；灭亮屏 / 换壁纸检测兜底）就该放行 —— 那时
     * 系统文件已经是替换后的内容、景深层也重新解码过了，继续替换没有意义：让编辑器自己写，
     * 用户在编辑器里再点应用就该听编辑器的。
     * 所有替换点都必须过这一关，否则"结束保护"只写在设置里、实际还在改文件。
     */
    private fun mayReplace(chain: XposedInterface.Chain): Pair<Context, HookRuntime.HookConfig>? {
        val context = HookRuntime.appContext() ?: return null
        val config = HookRuntime.config(context) ?: return null
        if (!config.protecting) return null
        return context to config
    }

    /**
     * `crop_subject` 是**派生文件**，一律放行。
     *
     * 编辑器每次应用都会用"当下的壁纸裁切矩形"把 subject 裁一刀来生成它
     * （`TemplateApiImpl.applyEditPageTemplate` → `cropBitmap(bitmap, positionInfo, false)`，
     * 而 SystemUI 侧是不带任何变换直接全屏画的）。我们要是也去改写它，就等于拿没裁过的图
     * 顶掉了系统自己算对的那份 —— 壁纸一旦被缩放/移动，抠像层就跟不上，实测就是这个问题。
     *
     * 主体（`subject`）仍然由 hook 换成我们的图，编辑器拿它当输入、自己裁，结果天然正确。
     * root 那条路没有编辑器可用，所以 [MaskComposer.cropToDisplay] 在模块里复刻了同一步裁切。
     */
    private fun isDerived(role: MaskRole): Boolean = role == MaskRole.CROP_SUBJECT

    /**
     * 绑定"读模块偏好"的通道，并把读到的开关值打一条日志（**自证用的，排查看这一行**）。
     *
     * 为什么需要：`DepthAvoidEvaluator$Threshold` 的构造函数 hook、`getSupportSubject()` 这些地方
     * **拿不到 Context**，而 `HookRuntime.appContext()` 的反射 hidden API 在 SystemUI 里并不可靠
     * （2026-09-28 踩过）。所以开关值只能走框架提供的通道 —— 这也是 HyperChanger 的做法。
     *
     * **只有一条**：`getRemotePreferences("mask_swap")`（和 HyperChanger 一样）。
     *
     * ⚠ 2026-11-28 删掉了原来的第二条 `openRemoteFile("shared_prefs/mask_swap.xml")`：
     * libxposed 的 `openRemoteFile(name)` 只接受**共享数据目录下的纯文件名**（不得含路径分隔符），
     * 带 `shared_prefs/` 前缀每次都被框架判 `Invalid path` 抛 RemoteException，从未读到过内容，
     * 反而在 SystemUI 里把 `JavaBinder` 的 E 日志刷满（实测 `listRemoteFiles()` 一直是空）。
     *
     * **只在 `onPackageReady` 里绑**（HyperChanger 也是在这一步现取 `getRemotePreferences` 的）：
     * 那时框架已经完全就绪。曾经放在 `onModuleLoaded`，拿到的可能是 null。
     */
    private var preferencesBound = false

    private fun bindPreferences() {
        if (preferencesBound) return
        preferencesBound = true
        val prefs = runCatching { getRemotePreferences(MaskPrefs.NAME) }.getOrNull()
        HookRuntime.bindRemotePreferences(prefs)
        // A saved setting invalidates the cached config by broadcast, so the provider is asked once
        // per change instead of on every lock screen evaluation (2026-11-18).
        HookRuntime.appContext()?.let { HookRuntime.watchConfigChanges(it) }
        HookRuntime.log(
            "景深开关通道：getRemotePreferences=${if (prefs != null) "ok" else "null"}；" +
                "「解除景深遮挡限制」当前=${HookRuntime.occlusionRemovedRemote()}",
        )
    }

    /** 「解除景深遮挡限制」每一步"只打一次"的 INFO 日志 —— 用户看 LSPosed 日志就能确认哪几步真的跑了。 */
    private val depthLogged = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private fun depthLogOnce(key: String, message: String) {
        if (depthLogged.putIfAbsent(key, true) == null) {
            HookRuntime.log("解除景深遮挡限制：$message")
        }
    }

    /** [hookHierarchyStatusDiagnostic] 用：已经打过日志的 `status` 值（同一个值只记一次）。 */
    private val buttonStatusLogged = java.util.concurrent.ConcurrentHashMap<Int, Boolean>()

    private fun guard(name: String, block: () -> Unit) {
        try {
            block()
        } catch (error: Throwable) {
            HookRuntime.log("hook[$name] 安装失败: $error")
        }
    }

    /**
     * 在 **miwallpaper 进程**里写下"我是第几代进程"（2026-11-15）。
     *
     * `onPackageReady` 每个进程启动都会走一次，所以 pid 变化 = 进程重启。
     * SystemUI 侧的 [WallpaperProcWatch] 读这两个值来判断要不要自动关闭当前生效的链。
     *
     * 用 `SystemProperties.set`（反射、共享内存、不 fork）：进程里没有 Context 也能写，
     * 与 `SpatialWallpaperAlpha.publish()` 同一条通道。
     *
     * 写完**回读校验**并打日志：万一被 hidden API / SELinux 拦下，日志里一眼能看到，
     * 不必再猜"为什么自动关闭不触发"。
     */
    private fun markWallpaperProcess() {
        val pid = android.os.Process.myPid().toString()
        val at = android.os.SystemClock.elapsedRealtime().toString()
        val cls = Class.forName("android.os.SystemProperties")
        val set = cls.getMethod("set", String::class.java, String::class.java)
        set.invoke(null, WallpaperProcWatch.PROP_PID, pid)
        set.invoke(null, WallpaperProcWatch.PROP_AT, at)
        val back = HookRuntime.systemProperty(WallpaperProcWatch.PROP_PID).trim()
        if (back == pid) {
            HookRuntime.log("WALLPAPER_PROC 进程代际标记：pid=$pid at=$at")
        } else {
            HookRuntime.log(
                "WALLPAPER_PROC 写 ${WallpaperProcWatch.PROP_PID} 失败：期望 $pid 实际 [$back]" +
                    "（hidden API / SELinux 拦截？自动关闭将失效）",
            )
        }
    }

    /**
     * 按类名 + 方法名挂上所有同名重载，找不到就记一条日志。
     *
     * 返回"至少挂上一个"—— SystemUI 那条链要靠它判断哪一处没挂上（见 [installSystemUiHooks]）。
     */
    private fun hookAll(
        className: String,
        loader: ClassLoader,
        methodName: String,
        hooker: XposedInterface.Hooker,
    ): Boolean {
        // ⚠️ 只认传进来的 loader。曾经在这里"兜底"试过 `javaClass.classLoader` ——
        // 那是 LSPosed 给模块自己的独立 loader（parent 是 BootClassLoader），
        // 看不见 `com.android.systemui.*`，真机日志里四处"未找到 xxx"就是这么来的。
        // 调用方给 loader 的地方只有 `PackageReadyParam.classLoader`（宿主 loader）。
        val clazz = runCatching { Class.forName(className, false, loader) }.getOrNull()
        if (clazz == null) {
            HookRuntime.log("未找到 $className，跳过 $methodName")
            return false
        }

        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            val declared = current.declaredMethods.filter { it.name == methodName }
            if (declared.isNotEmpty()) {
                var any = false
                declared.forEach { method ->
                    runCatching { hook(method).intercept(hooker) }
                        .onSuccess {
                            HookRuntime.log("已挂 ${describe(method)}")
                            any = true
                        }
                        .onFailure { HookRuntime.log("挂 ${describe(method)} 失败: $it") }
                }
                return any
            }
            current = current.superclass
        }
        HookRuntime.log("$className 里没有 $methodName")
        return false
    }

    /** 与 [guard] 同类，但把结果返回给调用方（SystemUI 的安装报告要它）。 */
    private fun attempt(name: String, block: () -> Boolean): Boolean =
        try {
            block()
        } catch (error: Throwable) {
            HookRuntime.log("hook[$name] 安装失败: $error")
            false
        }

    private fun describe(method: Method): String =
        "${method.declaringClass.simpleName}#${method.name}(" +
            method.parameterTypes.joinToString(",") { it.simpleName } + ")"

    /**
     * `WallpaperInfo#getSubjectBitmap()` —— **只读放行，不补位、不顶替**。
     *
     * 这个 getter 决定"要不要再多画一层抠像"。谁来设、设的是哪份图，各处差别很大：
     *
     * | 场景 | 谁设的 | 设的是什么 |
     * | --- | --- | --- |
     * | 一级「我的搭配」当前模板卡 | 谁也不设（图片景深除外） | 卡片背景是**锁屏截图**，主体已经烘焙在图里了 |
     * | 一级历史卡 / 编辑页 | `TemplateApplyController#setTemplateConfigForHistoryBean` | `subject` 文件（原图空间），并且按采样比缩放过 `matrixArr` |
     * | 视频景深 | `CurrentTemplateApi#requireCurrentTemplate` | `WallpaperSource#getVideoDeepSubject()` |
     *
     * 之前我们无条件返回模块的图（原图空间），一级当前模板卡就多出一层"未裁切的主体"叠在已经正确的
     * 截图上面 —— 用户实测的错位就是这个；进编辑页点一次应用后卡片改走历史分支（两份图配套），所以又好了。
     *
     * 所以现在的规则很简单：**调用方设了就用它的**，没设就老实返回 null，让编辑器/预览自己决定
     * （编辑器会用自己的 AI 抠图或 `composeSubjectImage` 重新合成，而它读到的 `subject_mask`/
     * `subject` 文件都已经是我们的图了）。磁盘那一侧另有保障：`BitmapUtil` 读/写、`copyFile`、
     * provider 四条路都返回模块的图，内存里的旧图没有机会把文件写回去。
     */
    private fun hookSubjectBitmapCache(loader: ClassLoader) {
        hookAll(
            WALLPAPER_INFO,
            loader,
            "getSubjectBitmap",
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val current = chain.proceed()
                    if (current != null) {
                        HookRuntime.vlog("getSubjectBitmap -> 放行调用方设好的图")
                    }
                    return current
                }
            },
        )
    }

    /** composeSubjectImage / loadCurrentTemplateSubjectCompat 读模板图都经过这两个方法。 */
    private fun hookBitmapReaders(loader: ClassLoader) {
        val reader = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val (context, config) = mayReplace(chain) ?: return chain.proceed()
                val path = chain.getArgs().getOrNull(0) as? String ?: return chain.proceed()
                val role = HookRuntime.roleOfPath(path) ?: return chain.proceed()
                if (isDerived(role)) return chain.proceed()

                val bitmap = HookRuntime.desiredBitmap(context, config, role)
                    ?: return chain.proceed()
                HookRuntime.vlog("读取 ${role.id} <- 替换后的图")
                return bitmap
            }
        }
        hookAll(BITMAP_UTIL, loader, "fromFile", reader)
        hookAll(BITMAP_UTIL, loader, "fromFile2", reader)
    }

    /** subject / subject_mask / crop_subject 的落盘最终都会走到 BitmapUtil#toFile。 */
    private fun hookBitmapWriters(loader: ClassLoader) {
        val writer = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val path = chain.getArgs().getOrNull(1) as? String ?: return chain.proceed()
                // 历史搭配目录不归我们管：直接放行，避免把"当前这套"顶进别的搭配里。
                if (HookRuntime.isHistoryPath(path)) return chain.proceed()
                val (context, config) = mayReplace(chain) ?: return chain.proceed()
                val role = HookRuntime.roleOfPath(path) ?: return chain.proceed()
                if (isDerived(role)) return chain.proceed()

                val bitmap = HookRuntime.desiredBitmap(context, config, role)
                    ?: return chain.proceed()
                if (HookRuntime.writeBitmap(path, bitmap)) {
                    HookRuntime.vlog("落盘 ${role.id} -> 替换后的图")
                    return true
                }
                return chain.proceed()
            }
        }
        listOf("toFile", "toWebp", "toPNG", "toJPEG").forEach {
            hookAll(BITMAP_UTIL, loader, it, writer)
        }
    }

    /** subject_mask 是字节级复制出来的（预设 mask -> templates/current/subject_mask），不会经过编码器。 */
    private fun hookFileCopies(loader: ClassLoader) {
        val copier = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                val path = chain.getArgs().getOrNull(1) as? String ?: return result
                // 历史搭配目录不归我们管：放行系统写的内容（不替换、不回写）。
                if (HookRuntime.isHistoryPath(path)) return result
                val (context, config) = mayReplace(chain) ?: return result
                val role = HookRuntime.roleOfPath(path) ?: return result
                if (isDerived(role)) return result

                val bitmap = HookRuntime.desiredBitmap(context, config, role) ?: return result
                HookRuntime.writeBitmap(path, bitmap)
                return result
            }
        }
        hookAll(FILE_UTIL, loader, "copyFile", copier)
        hookAll(FILE_UTIL, loader, "fastCopy", copier)
        hookAll(TEMPLATE_API_IMPL, loader, "copyFile", copier)
    }

    /**
     * 编辑器每次「应用」都会把整份模板配置写进 `Settings.Secure.constant_template_editor_info`
     * （`TemplateApiImpl.writeTemplateInfo`）。这是"用户动了壁纸"的唯一咽喉：
     *
     * * 换一张图 → 配置里的 source / imagePath / sha1 必变 → [HookRuntime.onTemplateInfoWritten]
     *   立刻解除保护，不用等下一次读图的 hook 点；
     * * 只是重新应用同一张 → 判据不变，保护继续（这正是要的：保护就要扛住编辑器的重写）。
     */
    private fun hookTemplateInfoWriter(loader: ClassLoader) {
        hookAll(
            TEMPLATE_API_IMPL,
            loader,
            "writeTemplateInfo",
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    val json = chain.getArgs().getOrNull(0) as? String
                    runCatching { HookRuntime.onTemplateInfoWritten(json) }
                        .onFailure { HookRuntime.log("壁纸判据检查失败: $it") }
                    return result
                }
            },
        )
    }

    /** 模板文件是通过 provider 发给另一个进程的，这里把句柄换成替换后的图。 */
    private fun hookTemplateProvider(loader: ClassLoader) {
        hookAll(
            TEMPLATE_FILE_PROVIDER,
            loader,
            "call",
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    // 模块 App 可能正点着「选择图片」在等一次探测：借这次 provider 调用顺手做掉
                    // （只读，不受 protecting 闸门限制，也不改任何文件）。
                    // 优先用调用方带的 `arg`（App 用 `--arg <请求号>` 直接点名，最可靠）；
                    // 没有再看 prefs 里的请求号（启动那条兜底路）。
                    runCatching {
                        // ⚠️ 不能假定参数下标：`call(method, arg, extras)` 在部分框架实现里
                        // `getArgs()` 会把接收者/别的参数也算进来。这里直接**扫所有 String 参数**：
                        // `apply=<号>` 是注入请求；`depth=<号>` 是"景深检查"请求；
                        // `thumb=...` 是"只刷新当前壁纸缩略图"请求；纯数字是"壁纸探测"请求号。
                        // 其余（方法名等）不匹配。
                        val arg = chain.getArgs()
                            .filterIsInstance<String>()
                            .map { it.trim() }
                            .firstOrNull {
                                it.startsWith(APPLY_ARG_PREFIX) ||
                                    it.startsWith(DEPTH_ARG_PREFIX) ||
                                    it.startsWith(THUMB_ARG_PREFIX) ||
                                    it.toLongOrNull() != null
                            }
                            .orEmpty()
                        val applyToken = arg
                            .takeIf { it.startsWith(APPLY_ARG_PREFIX) }
                            ?.removePrefix(APPLY_ARG_PREFIX)
                            ?.toLongOrNull()
                        val depthToken = arg
                            .takeIf { it.startsWith(DEPTH_ARG_PREFIX) }
                            ?.removePrefix(DEPTH_ARG_PREFIX)
                            ?.toLongOrNull()
                        // context 允许为 null：景深检查要能在"进程刚被这条 call 拉起"时也进得来
                        //（probeDepthState 自己会轮询等 Application 就绪，再读设置回写）。
                        val context = HookRuntime.appContext()
                        when {
                            // 「立即替换」：App 点名让 hook 当场落盘（不再走 root 脚本）。
                            applyToken != null && context != null ->
                                HookRuntime.applyInjection(context, applyToken)
                            // 「点『选择图片』前的景深检查」：读 wallpaper_effect_type_2 回写。
                            depthToken != null -> HookRuntime.probeDepthState(context, depthToken)
                            context != null -> {
                                // 顺带推一次「当前壁纸」缩略图（锁屏遮罩页左卡）。
                                // 2026-11-07 第二轮：`thumb=force` = App 缓存丢了，无条件重推；
                                // 其余（`thumb=1` / 探测请求 / 启动兜底）都按文件指纹去重 ——
                                // 重推会让卡片重新渐显闪一下，换了壁纸才该推。
                                HookRuntime.requestLockWallpaperThumb(
                                    context,
                                    force = arg == THUMB_ARG_FORCE,
                                )
                                val probeToken = arg.toLongOrNull()
                                if (probeToken != null) {
                                    HookRuntime.probeWallpaperForToken(context, probeToken)
                                } else {
                                    HookRuntime.probeWallpaperIfRequested(context)
                                }
                            }
                        }
                    }
                    val (context, config) = mayReplace(chain) ?: return result
                    val method = chain.getArgs().getOrNull(0) as? String ?: return result
                    val argument = chain.getArgs().getOrNull(1) as? String ?: return result
                    val role = when (method) {
                        METHOD_BY_NAME -> MaskRole.entries.firstOrNull { it.id == argument }
                        METHOD_BY_PATH -> HookRuntime.roleOfPath(argument)
                        else -> null
                    } ?: return result
                    if (isDerived(role)) return result

                    val bitmap = HookRuntime.desiredBitmap(context, config, role) ?: return result
                    val bundle = result as? Bundle ?: return result

                    runCatching {
                        val cache = java.io.File(context.cacheDir, "hook_${role.id}.png")
                        java.io.FileOutputStream(cache).use { out ->
                            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                        }
                        android.os.ParcelFileDescriptor
                            .open(cache, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
                            ?.let { descriptor ->
                                bundle.putParcelable(KEY_PARCEL_FILE_DESCRIPTOR, descriptor)
                                HookRuntime.vlog("provider 句柄 ${role.id} -> 替换后的图")
                            }
                    }.onFailure { HookRuntime.log("替换句柄失败: $it") }
                    return bundle
                }
            },
        )
    }

    /**
     * 编辑器（`com.miui.aod`）侧的**阈值 + 避让** —— 照抄 HyperChanger 的 AOD 分支
     * （`HyperSystemUiModule.kt` 的 `installDepthEffectHook`），不加自己的东西。
     *
     * 对应关系（一一对应，方便以后回去比对）：
     *
     * | # | HyperChanger | 我们 |
     * | --- | --- | --- |
     * | 1 | hook `DepthAvoidEvaluator$Threshold(double)`，`0.2 → 1.0` | [hookDepthImageThreshold] |
     * | 2 | `hookClassInitializer` 之后再反射确认一次 `IMAGE_THRESHOLD.rate` | [ensureDepthThresholdRaised] |
     * | 3 | `HierarchyImageAvoidController#isHierarchyEnable()` | [hookDepthAvoidanceBypass] |
     * | 4 | `HierarchyImageAvoidController#onHierarchyEnableChange(boolean, boolean)` | 同上 |
     */
    private fun installDepthEffectHook(loader: ClassLoader) {
        val ok = mutableListOf<String>()
        if (hookDepthImageThreshold(loader)) ok += "阈值ctor"
        if (hookDepthAvoidanceBypass(loader)) ok += "避让"
        HookRuntime.log("编辑器景深：阈值+避让 装上了 ${ok.size}/2（${ok.joinToString("、")}）")
    }

    /**
     * 编辑器侧的**壁纸能力位** —— 与 `installAodThirdPartyWallpaperDepthHook` 一一对应。
     *
     * 我们本来就是给**系统判定"不支持景深"的图**注入遮罩的：元数据不翻过来，后面的渲染根本不启动。
     *
     * | # | 对应 | 我们 |
     * | --- | --- | --- |
     * | 5 | `editor.data.bean.WallpaperInfo#getSupportSubject()` → `true` | [hookWallpaperDepthCapability] |
     * | 6 | 同上 `#getLargeScreenHierarchyEnable()` → 无参构造的实例 | 同上 |
     * | 7 | `WallpaperController$Companion#getPickWallpaperColorInfo(String, Integer, Integer)` | [hookPickWallpaperColorInfo] |
     * | 8 | `WallpaperController#needResetMagicType()` → `false` | [hookAodDepthExtras] |
     */
    private fun installAodThirdPartyWallpaperDepthHook(loader: ClassLoader) {
        val ok = mutableListOf<String>()
        if (hookWallpaperDepthCapability(loader, aod = true)) ok += "能力位"
        if (hookPickWallpaperColorInfo(loader)) ok += "配色/时钟样式"
        if (hookAodDepthExtras(loader)) ok += "needResetMagicType"
        HookRuntime.log("编辑器景深：壁纸能力位 装上了 ${ok.size}/3（${ok.joinToString("、")}）")
    }

    /**
     * 编辑器侧的避让判定 bypass —— 照抄 HyperChanger 的 `installDepthAvoidanceBypass`。
     *
     * 两个 hook 都要求 `isUserOpenHierarchy == true`（**用户自己已经把景深开关打开**），
     * 我们只是不让"遮挡时间过多"那条判定把他打回去：
     *
     * * `isHierarchyEnable()` —— 它是"要不要跑避让判定"的总闸，有些路径直接读它；
     * * `onHierarchyEnableChange(boolean, boolean)` —— 判定结果的唯一出口，
     *   一次覆盖 `CalculateWorker` 的像素校验、**双时钟**那条硬闸门、以及初始化阶段那一次判定。
     *
     * ⚠️ 与 HyperChanger 的唯一差别：**视频景深一个字节都不碰**（用户明确要求过）——
     * 第二个参数就是 `isDepthVideo`，为 true 时直接放行。HyperChanger 是把 `(true, arg1)`
     * 原样透传（等于也改了视频那一路），这里多一道短路。
     */
    private fun hookDepthAvoidanceBypass(loader: ClassLoader): Boolean {
        val controllerClass = runCatching {
            Class.forName(HIERARCHY_AVOID_CONTROLLER, false, loader)
        }.getOrNull()
        if (controllerClass == null) {
            HookRuntime.log("未找到 $HIERARCHY_AVOID_CONTROLLER，跳过编辑器避让 bypass")
            return false
        }
        val userOpenField = runCatching {
            controllerClass.getDeclaredField(USER_OPEN_HIERARCHY_FIELD).apply { isAccessible = true }
        }.getOrNull()
        if (userOpenField == null) {
            HookRuntime.log("$HIERARCHY_AVOID_CONTROLLER 里没有 $USER_OPEN_HIERARCHY_FIELD")
        }
        val userOpened = { instance: Any? ->
            userOpenField != null &&
                runCatching { userOpenField.getBoolean(instance) }.getOrDefault(false)
        }

        val hookedA = hookAll(
            HIERARCHY_AVOID_CONTROLLER,
            loader,
            "isHierarchyEnable",
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    // 首次调用无条件留痕（判据一起打出来）—— 否则"日志里什么都没有"无法区分
                    // "根本没被调用"和"调用了但条件不过"。
                    depthLogOnce(
                        "enter-isHierarchyEnable",
                        "编辑器避让：isHierarchyEnable() 第 1 次被调用（开关=" +
                            "${HookRuntime.depthUnlockEnabled()}，isUserOpen=${userOpened(chain.thisObject)}，" +
                            "原值=$result）",
                    )
                    if (!HookRuntime.depthUnlockEnabled()) return result
                    if (!userOpened(chain.thisObject)) return result
                    depthLogOnce("editor-enable", "编辑器：isHierarchyEnable() 已强制 true")
                    return true
                }
            },
        )
        val hookedB = hookAll(
            HIERARCHY_AVOID_CONTROLLER,
            loader,
            "onHierarchyEnableChange",
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val args = chain.getArgs()
                    depthLogOnce(
                        "enter-onHierarchyEnableChange",
                        "编辑器避让：onHierarchyEnableChange(${args.getOrNull(0)}, " +
                            "${args.getOrNull(1)}) 第 1 次被调用（开关=" +
                            "${HookRuntime.depthUnlockEnabled()}，isUserOpen=" +
                            "${userOpened(chain.thisObject)}）",
                    )
                    if (!HookRuntime.depthUnlockEnabled()) return chain.proceed()
                    if (!userOpened(chain.thisObject)) return chain.proceed()
                    // **视频景深一个字节都不碰**：第二个参数就是 `isDepthVideo`。
                    if (args.getOrNull(1) as? Boolean == true) return chain.proceed()

                    // 顺带把"根上那刀"补上：用户是在**进程起来之后**才打开这个开关的话，
                    // `DepthAvoidEvaluator` 的 `<clinit>` 早就跑完了（那时阈值还是 0.2）。
                    ensureDepthThresholdRaised(loader)

                    val replaced = args.toTypedArray()
                    replaced[0] = true
                    depthLogOnce("editor-enable-change", "编辑器：避让回调 false -> true 已生效")
                    return chain.proceed(replaced)
                }
            },
        )
        return hookedA || hookedB
    }

    /**
     * ★ HyperChanger `installAodThirdPartyWallpaperDepthHook` 里的**第三件 —— 我们此前一直漏掉的那一处**。
     *
     * `WallpaperController$Companion#getPickWallpaperColorInfo(String, Integer, Integer)`
     * 是编辑器取"壁纸配色 / 时钟样式"的地方，反编译产物原样长这样：
     *
     * ```java
     * PickWallpaperColorInfo info = new PickWallpaperColorInfo(style == null ? "classic" : style, null, null, 6, null);
     * if (APPLY_WITH_CLOCK_STYLE_TEMPLATE.contains(style)) {      // ← 只有这几个模板才带上
     *     info.setClockInfoStyle(num);  info.setSignatureAlignment(num2);  return info;
     * }
     * info.setClockInfoStyle(null);  info.setSignatureAlignment(null);  return info;  // ← 其它一律清空
     * ```
     *
     * `clockInfoStyle` / `signatureAlignment` 就是**时钟的样式与对齐**，景深那套避让矩形正是按它算的。
     * 我们注入遮罩的图走的不是那几个模板 ⇒ 原实现会把这两项**清成 null** ⇒ 时钟信息丢了、
     * 避让矩形对不上 ⇒ 编辑器里判"遮挡"或者干脆不画景深层。
     *
     * HyperChanger 的做法：`proceed()` 之后**无条件**把调用方自己的两个入参写回去。**原样照抄。**
     */
    private fun hookPickWallpaperColorInfo(loader: ClassLoader): Boolean =
        hookAll(
            WALLPAPER_CONTROLLER_COMPANION,
            loader,
            "getPickWallpaperColorInfo",
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    val args = chain.getArgs()
                    depthLogOnce(
                        "enter-pick-color",
                        "编辑器配色：getPickWallpaperColorInfo(style=${args.getOrNull(0)}, " +
                            "clockStyle=${args.getOrNull(1)}, align=${args.getOrNull(2)}) " +
                            "第 1 次被调用（开关=${HookRuntime.depthUnlockEnabled()}）",
                    )
                    if (!HookRuntime.depthUnlockEnabled()) return result
                    runCatching {
                        val type = result?.javaClass ?: return@runCatching
                        type.getMethod("setClockInfoStyle", Integer::class.java)
                            .invoke(result, args.getOrNull(1))
                        type.getMethod("setSignatureAlignment", Integer::class.java)
                            .invoke(result, args.getOrNull(2))
                        depthLogOnce(
                            "clock-info-style",
                            "编辑器配色：已写回时钟样式 / 签名对齐",
                        )
                    }.onFailure { HookRuntime.log("编辑器景深：写回时钟样式失败 $it") }
                    return result
                }
            },
        )

    /**
     * **只读**诊断：编辑器每次把景深按钮画出来时，记一下它的 `status`。
     *
     * 状态语义（`EffectsTemplateView#updateHierarchyButton`）：
     *
     * | status | 含义 | 按钮 |
     * | --- | --- | --- |
     * | **0** | `DISABLE` = **系统判"不支持景深"** | `disable()` + 未勾选（点不动） |
     * | 2 | 可点、未开 | `enable()` + 未勾选 |
     * | 1 / 3 / 5 | 已开 | `enable()` + 勾选 |
     * | 4 | `AVOID_CLOSE` = 判遮挡被打回 | `disable()` + 未勾选 |
     *
     * **只读**：不改参数、不改返回值、不碰任何文件 —— 存在的意义是下次日志能一句话告诉我们
     * "编辑界面不行"到底是 0（元数据问题，避让那套 hook 帮不上）还是 4（避让问题）。
     * 同一个 status 只记一次。
     */
    private fun hookHierarchyStatusDiagnostic(loader: ClassLoader) {
        hookAll(
            EFFECTS_TEMPLATE_VIEW,
            loader,
            "updateHierarchyButton",
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val status = chain.getArg(0) as? Int
                    if (status != null && buttonStatusLogged.putIfAbsent(status, true) == null) {
                        val meaning = when (status) {
                            0 -> "DISABLE=系统判不支持景深（点不动）"
                            1, 3, 5 -> "已开启"
                            2, 6 -> "可点、未开"
                            4 -> "AVOID_CLOSE=被避让判定打回（遮挡时间过多）"
                            else -> "未知"
                        }
                        HookRuntime.log("编辑器景深按钮：status=$status（$meaning）")
                    }
                    return chain.proceed()
                }
            },
        )
    }

    /**
     * 「解除景深遮挡限制」的**根上那一刀**：把 `com.miui.clock.utils.avoid.DepthAvoidEvaluator` 的
     * **图像**阈值 `0.2 → 1.0`。
     *
     * ## 为什么非改这里不可（2026-10-01 用户报"编辑页正常、应用后锁屏把景深关了"）
     *
     * 编辑器和**锁屏**各有一套避让判定，我们原先只覆盖了编辑器那一套：
     *
     * | 在哪 | 判定 | 出口 |
     * | --- | --- | --- |
     * | 编辑器（`com.miui.aod:keyguardeditor`） | `CalculateWorker.calculateUnAlphaPercent`（率 0.2） | `HierarchyImageAvoidController#onHierarchyEnableChange` ← **[hookDepthAvoidanceBypass] 挂的就是它** |
     * | **锁屏（`com.android.systemui`）** | `KeyguardDepthInteractor` → `DepthBitmapAvoidConcurrent` → **`DepthAvoidEvaluator.IMAGE_THRESHOLD = Threshold(0.2)`** | 判为遮挡就 `setDepthTransitionAlpha(0f)` —— **把景深整层淡出** |
     *
     * 用户看到的"编辑页好好的、一应用锁屏就没景深"就是后者：**阈值本身还是 0.2**。
     * 两个 APK 里都有这个类（`深度 → 锁屏` 共用同一份 `com.miui.clock.utils.avoid`），
     * 所以**抬阈值这一处，两边一起解决**，这也是 HyperChanger「去除景深限制」的做法。
     *
     * ## 两条腿，缺一不可
     *
     * 1. **hook `Threshold(double)` 构造函数** —— 类的静态字段 `IMAGE_THRESHOLD` 是在 `<clinit>` 里
     *    `new Threshold(0.2d)` 出来的，钩住构造函数才能"出生就是 1.0"（应对类还没被加载的情况）。
     * 2. **反射把已经建好的那个对象的 `rate` 字段改成 1.0** —— 我们的 hook 通常**晚于** `<clinit>`
     *    （类很早就被加载了），这时构造函数那条腿根本不会触发，只能直接改对象。
     *    注意改的是 `Threshold` 的**实例**字段 `rate`（`setAccessible(true)` 后对非静态 final 是允许的），
     *    **不是**去替换 `public static final IMAGE_THRESHOLD` 那个静态字段（静态 final 反射改不了）。
     *
     * ## 只碰图像那一档
     *
     * 判定 `0.2`：`VIDEO_THRESHOLD = Threshold(0.5)` 是**另一个实例**，值不是 0.2 ⇒ 不会被我们改写。
     * **视频景深一行不动**（用户明确要求过）。
     */
    private fun hookDepthImageThreshold(loader: ClassLoader): Boolean {
        val thresholdClass = runCatching {
            Class.forName(DEPTH_THRESHOLD_CLASS, false, loader)
        }.getOrNull()
        if (thresholdClass == null) {
            HookRuntime.log("未找到 $DEPTH_THRESHOLD_CLASS，跳过景深图像阈值")
            return false
        }
        val constructor = runCatching {
            thresholdClass.getDeclaredConstructor(Double::class.javaPrimitiveType)
        }.getOrNull()
        if (constructor == null) {
            HookRuntime.log("$DEPTH_THRESHOLD_CLASS 里没有 (double) 构造函数，跳过")
            return false
        }
        hook(constructor).intercept(
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val original = chain.getArg(0) as? Double
                    depthLogOnce(
                        "enter-threshold-ctor",
                        "编辑器阈值：Threshold($original) 第 1 次被构造（开关=" +
                            "${HookRuntime.depthUnlockEnabled()}）",
                    )
                    if (original != DEFAULT_DEPTH_IMAGE_THRESHOLD) return chain.proceed()
                    if (!HookRuntime.depthUnlockEnabled()) return chain.proceed()
                    HookRuntime.vlog(
                        "解除景深遮挡限制：图像阈值 $DEFAULT_DEPTH_IMAGE_THRESHOLD -> $UNLIMITED_DEPTH_IMAGE_THRESHOLD",
                    )
                    return chain.proceed(arrayOf<Any?>(UNLIMITED_DEPTH_IMAGE_THRESHOLD))
                }
            },
        )
        HookRuntime.log("已挂 $DEPTH_THRESHOLD_CLASS(double)")
        // 第二条腿：类多半早就加载完了，直接把现成的那个对象的 rate 改掉。
        ensureDepthThresholdRaised(loader)
        return true
    }

    /** 只打一次日志用（这条是"到底抬上去没有"的唯一证据，所以用 `log` 而不是 `vlog`）。 */
    private var depthThresholdLogged = false

    /** 把 `DepthAvoidEvaluator.IMAGE_THRESHOLD.rate` 抬到 1.0（幂等：已经是 1.0 就直接返回）。 */
    private fun ensureDepthThresholdRaised(loader: ClassLoader) {
        if (!HookRuntime.depthUnlockEnabled()) return
        runCatching {
            val evaluator = Class.forName(DEPTH_EVALUATOR_CLASS, false, loader)
            // 注意 `get(null)` 读静态字段会**触发 `<clinit>`** ——
            // 也就是说"类还没初始化"的情况下，`<clinit>` 里的 `new Threshold(0.2)` 会走到我们挂的
            // 构造函数 hook 上，出生就是 1.0；下面这段只是**兜住"类早就初始化过了"**的情况。
            val threshold = evaluator.getDeclaredField(IMAGE_THRESHOLD_FIELD).get(null) ?: return
            val rate = threshold.javaClass.getDeclaredField(THRESHOLD_RATE_FIELD)
                .apply { isAccessible = true }
            if (rate.getDouble(threshold) == UNLIMITED_DEPTH_IMAGE_THRESHOLD) {
                if (!depthThresholdLogged) {
                    depthThresholdLogged = true
                    HookRuntime.log("解除景深遮挡限制：图像遮挡阈值 = $UNLIMITED_DEPTH_IMAGE_THRESHOLD（已生效）")
                }
                return
            }
            rate.setDouble(threshold, UNLIMITED_DEPTH_IMAGE_THRESHOLD)
            depthThresholdLogged = true
            HookRuntime.log(
                "解除景深遮挡限制：图像遮挡阈值 $DEFAULT_DEPTH_IMAGE_THRESHOLD -> " +
                    "$UNLIMITED_DEPTH_IMAGE_THRESHOLD（视频阈值 $DEFAULT_DEPTH_VIDEO_THRESHOLD 不动）",
            )
        }.onFailure { HookRuntime.log("解除景深遮挡限制：抬阈值失败 $it") }
    }

    /**
     * **锁屏（SystemUI）侧的整套**「解除景深遮挡限制」—— 照抄 HyperChanger「去除景深限制」的确定做法。
     *
     * ## 为什么光抬阈值不够（2026-10-01 第二次踩）
     *
     * 只把 `DepthAvoidEvaluator.IMAGE_THRESHOLD` 抬到 1.0 **不会**让"编辑页正常、锁屏没景深"变好，
     * 因为锁屏要不要画景深层**不是只由避让判定决定的**。HyperChanger 那份实现里一共动了四处，
     * 后三处才是我们缺的：
     *
     * | # | 挂在哪 | 干什么 | 解决什么 |
     * | --- | --- | --- | --- |
     * | 1 | `DepthAvoidEvaluator$Threshold(double)` + 反射改 `rate` | 图像阈值 0.2 → 1.0 | 避让判定永远"不遮挡" |
     * | 2 | `KeyguardDepthInteractor#updateAvoidStatus()` | 开关开就 `_avoidState = false` 并**整段跳过** | 判定里还有别的早退分支（屏幕尺寸/矩形非法直接判遮挡），光抬阈值盖不住 |
     * | 3 | `KeyguardDepthInteractor#setDepthTransitionAlpha(...)` | 调之前先把 `_avoidState` 清成 false | `_avoidState` 一旦是 true 会**一直把景深淡出**，阈值改了也不会自己复位 |
     * | 4 | `KeyguardPanelViewController#updateShowDepthState()` | 强制 `depthEffectEnable = true`、`depthEffectEnableInner = true`；proceed 之后若 `isActualDisplayDepth` 还是 false 就置 true 并 `updateKeyguardElementsVisibility()` | **"锁屏把景深关了"最直接的那两个状态位** |
     * | 5 | `WallpaperInfo#getSupportSubject()` → `true`、`getLargeScreenHierarchyEnable()` → 全 true 的实例 | 壁纸模型自报"支持主体/支持景深" | 我们本来就是给**系统判定"不支持景深"的图**注入遮罩的 —— 元数据不翻过来，后面的渲染根本不启动 |
     *
     * **视频景深一行不动**：这些点全是图像景深那条链（`depthVideoEnable` / `VIDEO_THRESHOLD` 一概没碰）。
     */
    private fun hookDepthLockScreen(loader: ClassLoader) {
        val interactor = runCatching {
            Class.forName(KEYGUARD_DEPTH_INTERACTOR, false, loader)
        }.getOrNull()
        if (interactor == null) {
            HookRuntime.log("未找到 $KEYGUARD_DEPTH_INTERACTOR，跳过锁屏景深 hook")
        } else {
            val clearAvoid = buildAvoidStateClearer(interactor)
            // #2 判定入口：跳过 + 清状态（照抄 HyperChanger：return null 表示不执行原实现）
            hookAll(
                KEYGUARD_DEPTH_INTERACTOR,
                loader,
                "updateAvoidStatus",
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        if (!HookRuntime.depthUnlockEnabled()) return chain.proceed()
                        runCatching { ensureDepthThresholdRaised(loader) }
                        runCatching { clearAvoid?.invoke(chain.thisObject) }
                        depthLogOnce("avoid-skip", "锁屏：已跳过遮挡判定（updateAvoidStatus）")
                        return null
                    }
                },
            )
            // #3 淡出动画：调之前先清状态，免得 _avoidState 还是 true 又把景深淡出去
            hookAll(
                KEYGUARD_DEPTH_INTERACTOR,
                loader,
                "setDepthTransitionAlpha",
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        if (HookRuntime.depthUnlockEnabled()) {
                            runCatching { clearAvoid?.invoke(chain.thisObject) }
                        }
                        return chain.proceed()
                    }
                },
            )
        }
        hookPanelDepthState(loader)
        hookWallpaperDepthCapability(loader)
    }

    /**
     * 构造"把 `KeyguardDepthInteractor._avoidState` 置回 false"的反射调用器。
     *
     * `_avoidState` 是 `StateFlowImpl`，写它要走编译器生成的 `updateState$1(Object, Object)`。
     * 名字是合成的（带 `$1` 后缀），所以按"参数两个、名字匹配"去找；找不到就返回 null（各 hook 自行跳过）。
     */
    private fun buildAvoidStateClearer(interactor: Class<*>): ((Any?) -> Unit)? = runCatching {
        val field = interactor.getDeclaredField(AVOID_STATE_FIELD).apply { isAccessible = true }
        val stateClass = field.type
        val update = stateClass.methods.firstOrNull {
            it.name == AVOID_STATE_UPDATE_METHOD && it.parameterCount == 2
        } ?: error("找不到 ${stateClass.name}.$AVOID_STATE_UPDATE_METHOD")
        val read = stateClass.methods.firstOrNull { it.name == "getValue" && it.parameterCount == 0 }
            ?: error("找不到 ${stateClass.name}.getValue")
        val clearer: (Any?) -> Unit = { instance ->
            val state = field.get(instance)
            // ① 先**原样照抄 HyperChanger** 来一次（CAS 令牌传 null）；
            runCatching { update.invoke(state, null, false) }
            // ② 再兜一层：`updateState$1(旧值, 新值)` 是 **CAS**，状态早就被写过一次时 ① 不成立，
            //    所以读回当前值当令牌重写（读回还不是 false 就再来）。
            var attempts = 0
            while (attempts++ < 4) {
                val current = read.invoke(state)
                if (current == false) break
                update.invoke(state, current, false)
            }
        }
        clearer
    }.onFailure {
        HookRuntime.log("解除景深遮挡限制：拿不到 _avoidState 写入器（$it）")
    }.getOrNull()

    /** #4：`KeyguardPanelViewController#updateShowDepthState()` —— "锁屏把景深关了"最直接的那两个状态位。 */
    private fun hookPanelDepthState(loader: ClassLoader) {
        val panel = runCatching {
            Class.forName(KEYGUARD_PANEL_VIEW_CONTROLLER, false, loader)
        }.getOrNull()
        if (panel == null) {
            HookRuntime.log("未找到 $KEYGUARD_PANEL_VIEW_CONTROLLER，跳过锁屏景深显示状态 hook")
            return
        }
        val depthEnabled = runCatching { panel.getDeclaredField("depthEffectEnable").apply { isAccessible = true } }.getOrNull()
        val interactorField = runCatching { panel.getDeclaredField("keyguardDepthInteractor").apply { isAccessible = true } }.getOrNull()
        val innerEnabled = runCatching {
            interactorField?.type?.getDeclaredField("depthEffectEnableInner")?.apply { isAccessible = true }
        }.getOrNull()
        val actualDisplay = runCatching {
            interactorField?.type?.getDeclaredField("isActualDisplayDepth")?.apply { isAccessible = true }
        }.getOrNull()
        val updateElements = runCatching { panel.getMethod("updateKeyguardElementsVisibility") }.getOrNull()
        if (depthEnabled == null || interactorField == null || innerEnabled == null || actualDisplay == null) {
            HookRuntime.log("解除景深遮挡限制：锁屏景深状态字段不全，跳过该 hook")
            return
        }
        hookAll(
            KEYGUARD_PANEL_VIEW_CONTROLLER,
            loader,
            "updateShowDepthState",
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val self = chain.thisObject
                    if (HookRuntime.depthUnlockEnabled()) {
                        runCatching {
                            depthEnabled.setBoolean(self, true)
                            innerEnabled.setBoolean(interactorField.get(self), true)
                            depthLogOnce("display-state", "锁屏：已强制 depthEffectEnable=true（updateShowDepthState）")
                        }.onFailure { HookRuntime.log("解除景深遮挡限制：写 depthEffectEnable 失败（$it）") }
                    }
                    val result = chain.proceed()
                    if (HookRuntime.depthUnlockEnabled()) {
                        runCatching {
                            val depth = interactorField.get(self)
                            // `isActualDisplayDepth` 才是"这一帧到底画不画景深"，它若为 false 就硬翻过来，
                            // 然后让面板自己重算一次可见性（照抄 HyperChanger）。
                            if (!actualDisplay.getBoolean(depth)) {
                                actualDisplay.setBoolean(depth, true)
                                updateElements?.invoke(self)
                                depthLogOnce("actual-display", "锁屏：isActualDisplayDepth 已翻成 true")
                            }
                        }.onFailure { HookRuntime.log("解除景深遮挡限制：写 isActualDisplayDepth 失败（$it）") }
                    }
                    return result
                }
            },
        )
    }

    /**
     * #5：让**壁纸模型**自报"支持主体 / 支持景深"。
     *
     * 两套模型各挂一次：SystemUI 的 `com.android.keyguard.wallpaper.entity.WallpaperInfo`
     * 和编辑器（aod）的 `com.miui.keyguard.editor.data.bean.WallpaperInfo` ——
     * 两个类的**方法名一样**，所以用同一个函数分别调。
     *
     * `getLargeScreenHierarchyEnable()` 返回的是一个 Kotlin data class，构造一次后**复用同一个实例**
     * （每次 new 一个没必要，而且它的字段全是 val）。
     */
    private fun hookWallpaperDepthCapability(loader: ClassLoader, aod: Boolean = false): Boolean {
        val className = if (aod) AOD_WALLPAPER_INFO_CLASS else SYSUI_WALLPAPER_INFO_CLASS
        val info = runCatching { Class.forName(className, false, loader) }.getOrNull()
        if (info == null) {
            HookRuntime.log("未找到 $className，跳过壁纸景深能力 hook")
            return false
        }
        val hierarchy = runCatching { forcedHierarchyEnable(loader, aod) }.getOrNull()
        if (hierarchy == null) {
            HookRuntime.log("解除景深遮挡限制：构造 ${if (aod) AOD_HIERARCHY_CLASS else SYSUI_HIERARCHY_CLASS} 失败")
        }
        val hookedSubject = hookAll(
            className,
            loader,
            "getSupportSubject",
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    depthLogOnce(
                        "enter-support-subject",
                        "壁纸能力位：getSupportSubject() 第 1 次被调用（开关=" +
                            "${HookRuntime.depthUnlockEnabled()}，原值=$result）",
                    )
                    if (!HookRuntime.depthUnlockEnabled()) return result
                    depthLogOnce("support-subject", "壁纸能力位：getSupportSubject() 已强制 true")
                    return true
                }
            },
        )
        val hookedHierarchy = if (hierarchy == null) {
            false
        } else {
            hookAll(
                className,
                loader,
                "getLargeScreenHierarchyEnable",
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed()
                        depthLogOnce(
                            "enter-hierarchy-enable",
                            "壁纸能力位：getLargeScreenHierarchyEnable() 第 1 次被调用（开关=" +
                                "${HookRuntime.depthUnlockEnabled()}，原值=${result?.javaClass?.simpleName}）",
                        )
                        if (!HookRuntime.depthUnlockEnabled()) return result
                        depthLogOnce("hierarchy-enable", "壁纸能力位：getLargeScreenHierarchyEnable() 已强制")
                        return hierarchy
                    }
                },
            )
        }
        return hookedSubject || hookedHierarchy
    }

    /** aod 侧的第三件：`WallpaperController#needResetMagicType()` → false（别把 `magicType` 重置掉）。 */
    private fun hookAodDepthExtras(loader: ClassLoader): Boolean =
        hookAll(
            WALLPAPER_CONTROLLER,
            loader,
            "needResetMagicType",
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    depthLogOnce(
                        "enter-need-reset",
                        "编辑器：needResetMagicType() 第 1 次被调用（开关=" +
                            "${HookRuntime.depthUnlockEnabled()}，原值=$result）",
                    )
                    if (!HookRuntime.depthUnlockEnabled()) return result
                    depthLogOnce("no-reset-magic", "编辑器：needResetMagicType() 已强制 false")
                    return false
                }
            },
        )

    /**
     * 造一个"全 true"的 `LargeScreenHierarchyEnable`。
     *
     * 两个类形状不同（都是 Kotlin data class，编译器生成的构造器不一样）：
     * * SystemUI 版：`(boolean × 9)`；
     * * aod 版：**无参**构造器，默认值本身就是 true/false 混合（等价于"都支持"）。
     */
    private fun forcedHierarchyEnable(loader: ClassLoader, aod: Boolean): Any? {
        val clazz = Class.forName(if (aod) AOD_HIERARCHY_CLASS else SYSUI_HIERARCHY_CLASS, false, loader)
        return if (aod) {
            clazz.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        } else {
            val nine = Array(9) { Boolean::class.javaPrimitiveType }
            clazz.getDeclaredConstructor(*nine).apply { isAccessible = true }
                .newInstance(*Array(9) { true })
        }
    }

    private companion object {
        const val TAG = "HyperExtreme"
        const val TARGET_PACKAGE = "com.miui.aod"
        const val MODULE_PACKAGE = "com.frederic22.hyperextreme"

        /**
         * 手工维护的构建标记 —— 只为了在日志里一眼看出"装的到底是哪一版"。
         *
         * 起因：排查时连续几轮都只能看到旧的「已挂」日志，无法区分"没装新包"和"新逻辑没跑到"。
         * **每次改动都更新它。**
         */
const val BUILD_TAG = "2026-12-13 / 1.1.1 (1119001)（修正隐藏指纹提示容器的 PassBlur 可见性，移除手动刷新）。上一版：2026-12-12 / 1.1.1 (1119000)（Alive 主页封面与光栅共用高清解码，保留组合取景）。上一版：2026-12-11 / 1.1 (1109004)（修复 HyperMusicCover 非全屏 AOD 封面压黑）。上一版：2026-12-09 / 1.1 (1109003)（浅色页面恢复 Miuix 默认背景）。上一版：2026-12-09 / 1.1 (1109002)（Miuix 升级至 0.9.5-rc05）。上一版：2026-12-09 / 1.1 (1109001)（Alive 锁屏解锁同步首帧和桌面交接）。上一版：2026-12-09 / 1.1 (1109000)（检测桌面壁纸变化并统一停用 LSPosed 壁纸链）。上一版：2026-12-09 / 1.1 Beta2 (1102047)（三条 LSPosed 壁纸统一停用并定向撤层，去掉 Alive 景深选项空格。上一版：2026-12-09 / 1.1 Beta2 (1102046)（全屏AOD壁纸模糊首档事务增加柔光强制刷新，更新选项名称。上一版：2026-12-09 / 1.1 Beta2 (1102045)（组合封面按可见取景采样，撤下临时 AOD 转场探针。上一版：2026-12-09 / 1.1 Beta2 (1102044)（SystemUI 独立低层复用 Alive 壁纸缓冲，覆盖 AOD 换层空档。上一版：2026-12-09 / 1.1 Beta2 (1102043)（桌面进 AOD 短时遮蔽系统大时钟，锁屏进 AOD 记录黑层与 Alive 首帧。上一版：2026-12-09 / 1.1 Beta2 (1102042)（时钟遮蔽与 Alive 进 AOD 共用桌面起点判据，覆盖快速连按电源键。上一版：2026-12-09 / 1.1 Beta2 (1102041)（AOD 确认启动后取消大时钟遮蔽的失败超时，正常亮屏恢复。上一版：2026-12-09 / 1.1 Beta2 (1102040)（桌面进入非全屏 AOD 时在首帧前遮蔽系统锁屏时钟两层，亮屏或退出恢复。上一版：2026-12-09 / 1.1 Beta2 (1102039)（修正时钟探针绑定的插件根视图，优先采样时间字形。上一版：2026-12-09 / 1.1 Beta2 (1102038)（临时诊断桌面进非全屏 AOD 的系统与插件时钟交接。上一版：2026-12-09 / 1.1 Beta2 (1102037)（Alive 桌面启动时预热锁屏份，覆盖首次进入全屏 AOD 的换层间隔。上一版：2026-12-09 / 1.1 Beta2 (1102036)（空间壁纸主页封面跟随取景，Alive 共图独立取景与桌面模糊。上一版：2026-12-09 / 1.1 Beta2 (1102035)（Alive 显示区域：锁屏、桌面、AOD、组合封面和主页同步封面取景对齐。上一版：2026-12-07.17-20 / 1.1 Beta2 (1102034)（**撤掉「AOD 前闪一下锁屏大时钟」的全部尝试 + 文案**（用户 2026-12-07 决定先不改）：A / B / D 三方案均实测无效 —— A `ClockBaseAnimation.needAnim=false`、B `ClockTranslationAnimator` 预设 `translationY`、D 16ms 压制（先 `KeyguardClockContainer`、后 `AodView`）。根因结论已写进《999-当前进度.md》：自定义 AOD（`full_screen_aod_on=0`）的时钟由 `com.miui.aod` 插件渲染、**不属 SystemUI 时钟体系**（`ClockTranslationAnimator` / `ClockBaseAnimation` 的 hook 一次都没被调过）；而 `桌面熄屏开启联动通道`(41.396) → `AOD 进入`(42.682) 之间那 **1.3s** 窗口里 `ALIVE AOD诊断[首帧] locked=true` 说明系统处于锁屏布局 —— 闪的就是它，且壁纸（Alive 桌面份）全程可见。代码已全部撤回：`AliveSleepGuard` 只保留 `onGoingToSleep`/`onWakingUp` 的竞态保护，`AliveDesktopAod` 只保留 doze host 三个 hook。文案两处：「非全屏AOD连续过渡」summary →「如果该选项造成系统行为异常，请关闭」；「AOD 壁纸模糊」summary →「Alive壁纸应用时不生效」。上一版：2026-12-07.17-05 / 1.1 Beta2 (1102033)（**D2 修反射**（1102032 无压制日志）：`panel.dozeServiceHost` 在本 ROM 拿不到实例，改走 `InterfacesImplManager.getImpl(IDozeServiceHost.class)`（与 `AliveDesktopAod.resolveHost()` 同一条路），并补一行「拿不到 mAodView」诊断。上一版：2026-12-07.17-00 / 1.1 Beta2 (1102032)（**时钟闪现：D2 — 压制 AodView**（1102031 的 16ms 压制 KeyguardClockContainer 仍无效 ⇒ 闪的是 `AodView` 里的插件时钟，`com.miui.aod` 渲染、不在 SystemUI 时钟体系）：压制目标换成 `KeyguardPanelViewController.dozeServiceHost.mAodView`（`aod_root_view`）。`AodView` 背景已被 `AliveAodHost` 置透明，压它只让时钟消失、壁纸（Alive 桌面份）仍在 ⇒ **不会黑帧**（用户 2026-12-07 明确要求 Alive 动画优先、不能出黑帧）。恢复点不变：`SpatialAod` 报告 AOD 进入 / 亮屏兜底。上一版：2026-12-07.16-50 / 1.1 Beta2 (1102031)（**时钟闪现：方案 D — 持续压制锁屏时钟**（2026-12-07 日志结论：`ClockTranslationAnimator` 的 hook **一次都没被调** ⇒ 自定义 AOD 的时钟由 `com.miui.aod` 插件渲染，不属 SystemUI 时钟体系，方案 A/B 全部无效）：真机时间线 `桌面熄屏开启联动通道`(41.396) → `AOD 进入`(42.682) 之间有 **1.3s**，`ALIVE AOD诊断[首帧] locked=true` 证明这段窗口系统处于锁屏布局、锁屏时钟可见 —— 这就是「闪一下大时钟」。做法：`AliveSleepGuard` 在 `onStartedGoingToSleep` 的 before（桌面 + Alive + 开关）开始**每 16ms 压制** `keyguardClockInjector.keyguardClockView` 为 INVISIBLE（一次性隐藏会被系统设回），直到 `SpatialAod` 报告 AOD 已进入（`AliveRenderer.onEnterAod` 前）或亮屏时恢复 VISIBLE。**撤掉** `AliveDesktopAod` 里已证实无效的 `ClockTranslationAnimator` hook 与诊断日志。上一版：2026-12-07.16-35 / 1.1 Beta2 (1102030)（**时钟闪现：加诊断**（1102029 连 `时钟位移已预设` 日志都没有 ⇒ hook 未被调或条件不成立）：`doContainerAnimationToAod` 的 intercept 里无条件打一行 `containerAnim toAod=… desktopSleep=…`（2s 限流），用于区分三种情况：hook 没触发 / `toAod` 不是 true / `isDesktopSleeping()` 为 false。上一版：2026-12-07.16-30 / 1.1 Beta2 (1102029)（**时钟闪现：方案 B — 预设 translationY 终态**（2026-12-07 实测 needAnim=false 无效）：`ClockTranslationAnimator#doContainerAnimationToAod` 里 AOD 终态是 `getContainerDefaultState()`（只含 `TRANSLATION_Y = 0`），`Folme.to()` 从**当前值**（上次锁屏的大时钟偏移）插值到 0 ⇒ 第一帧大时钟。改为在动画前直接把 `controller.mClockView.getIClockView(ALL_VIEW).translationY`（含 `secondClockContainer`）写 0，让 `Folme.to(0)` 变成 0→0 空动画。只对 `toAod==true` + `isDesktopSleeping()` 生效。替换掉 1102028 的 `ClockBaseAnimation` needAnim hook。上一版：2026-12-07.16-20 / 1.1 Beta2 (1102028)（**时钟闪现：改 skip needAnim，撤隐藏**（用户 2026-12-07 定位：非全屏 AOD 下锁屏时钟与 AOD 时钟是**同一个视图的连续插值**，闪的不是残留而是 AOD 时钟的**起始状态**）：`ClockBaseAnimation#doAnimationToAod` 在 `fullAodEnable()` 为 false 时走 else 分支 —— ① `ClockTranslationAnimator` 插值容器位置/缩放（大→小）、② 子类插值字重/材质。桌面按电源时容器状态还停在上次锁屏的「大时钟」布局，第一帧就是大时钟。修法 A：hook `ClockBaseAnimation#doAnimationToAod`，`toAod==true` 且 `AliveSleepGuard.isDesktopSleeping()` 时把第 4 个参数 `needAnim` 改成 false（`Chain.proceed(Object[])` 改参数），直接落终态、不做起始过渡；锁屏进 AOD 不受影响。**撤掉** 1102025~1102027 的 `KeyguardClockContainer` 隐藏/恢复逻辑（实测无效，动画会重新置可见）。`AliveSleepGuard` 改为只记录「桌面灭屏时间戳」。上一版：2026-12-07.16-10 / 1.1 Beta2 (1102027)（**锁屏时钟闪现：判据提前到灭屏第一时刻**（2026-12-07 实测 1102026 无效，日志无「已隐藏」= hook 没进 if）：`onStartedGoingToSleep` 内部会把 `KeyguardClockContainer.mToAod` 立刻置 true，时钟先按 AOD 布局渲染一帧；而 `doAnimationToAod` 执行时 `mKeyguardShowing` 已被推到锁屏侧 ⇒ 原来那版判据永远 false。改到 `AliveSleepGuard.onStartedGoingToSleep` 的 **before**：读 `this$0.keyguardShowing`（灭屏前值）+ `AliveRenderer.isRunning()` + 开关，直接 `keyguardClockInjector.keyguardClockView.visibility = INVISIBLE`；`onStartedWakingUp` 恢复。`AliveDesktopAod` 原有的 `arg==true` 恢复保留作双保险。上一版：2026-12-07.16-05 / 1.1 Beta2 (1102026)（**AOD 时钟起始帧：alpha 改 visibility**（2026-12-07 实测 `alpha=0` 无效 —— `ClockBaseAnimation` 起始帧会把 alpha 写回 1）：`KeyguardClockContainer#doAnimationToAod` 的 before，参数 `false`（进 AOD）且桌面态时置 `View.INVISIBLE`，并在 100ms / 300ms 各补一次压制（动画可能自己再置 VISIBLE）；参数 `true`（退出 AOD）时恢复 VISIBLE。上一版：2026-12-07.16-00 / 1.1 Beta2 (1102025)（**AOD 时钟起始帧**（用户 2026-12-07 报「桌面直进 AOD 会闪一下锁屏大时钟」，壁纸层正常）：链路是 `linkageViewAnim` → `KeyguardClockContainer#doAnimationToAod` → `AnimationHelper`（进 AOD 时把 AodView 设 INVISIBLE）→ `ClockBaseAnimation` 从锁屏样式起步；桌面本来没锁屏时钟，动画却先显示它 ⇒ 亮屏上一闪。修法：`AliveDesktopAod` 新增 `installClockHooks`，在 `doAnimationToAod` 的 **before** 判 `mKeyguardShowing == false`（桌面态）时把容器 `alpha = 0`，让 AOD 时钟自己淡入；锁屏进 AOD 完全不干预。上一版：2026-12-07.15-50 / 1.1 Beta2 (1102024)（**移植 AliveDesktopAod：非全屏 AOD 连续过渡**（用户 2026-12-07 要求，照 CikeSeven fork `1f90ffd` 移植并加开关）：新增 `AliveDesktopAod`（383 行，裁掉 wakeObserver —— 那部分已由 `AliveSleepGuard` 单独实现）—— hook `DozeServiceHostInjector#updateDozeAfterScreenOff` / `updateScreenOffNeedLinkageAnimStateInternal` / `updateMayNeedScreenFade`，在「Alive 运行 + 竖屏桌面 + 非遮挡/非编辑/非分屏/非合盖 + 非 keyguardShowing」等 18 个护栏字段全过时，把 `mScreenOffNeedLinkageAnim` 置 true、`mShouldDozeAfterScreenOff`/PowerManager 置 false，让桌面按电源键跳过 ~720ms 纯黑渐隐、直接走 linkageViewAnim。开关：界面「Alive 壁纸锁屏景深」下方新增「非全屏AOD连续过渡」（summary「如果该选项造成效果异常，请关闭」，**默认开**），走 `debug.hyperextreme.alive_desk_aod`；关掉即退回系统原版。`AliveRenderer.startInternal`/`stopInternal` 各刷一次 `refresh()`。⚠️ 本 ROM 没有 `DozeServiceHostInjector#isAodShow`（fork 的必需项之一）⇒ 降为可选护栏：拿不到就跳过那条，其余 17 个字段仍严格校验（1102022 首装时就是被它挡下，日志「关键字段/方法缺失」）。上一版：2026-12-07.15-20 / 1.1 Beta2 (1102021)（**移植 fork 的两处修复**（CikeSeven/HyperExtreme `1f90ffd`，用户 2026-12-07 指定先做这两条）：① `AliveSleepGuard`（新文件）挂 `KeyguardPanelViewController` 的 `wakeObserver.onStartedGoingToSleep/onStartedWakingUp`，给 `AliveRenderer` 写 2.5s 灭屏时间戳；`onScrimState(KEYGUARD)` 的物理判据从 `!screenOn()` 扩成 `!screenOn() || isGoingToSleep()` —— 桌面按电源瞬间 `scrim=KEYGUARD` 常早于 `doWallpaperBlackAnim` 几毫秒，光看屏幕亮灭挡不住，会把 tr=3 劫持成 tr=1。② `AliveRenderer.startInternal` 的屏幕尺寸优先取 `Display.Mode.physicalWidth/Height`，修 SystemUI 重启残留横屏 metrics 导致按横屏建 buffer。`mirrorToDesk` 条件优化按用户要求**不做**。上一版：2026-12-07.14-55 / 1.1 Beta2 (1102020)（**修「关闭AOD + 黑屏>10s + 直接进桌面后传感器冻结」**（用户 2026-12-07 报）：1102019 的 resumeDrive 兜底只加在 onExitAod；关闭全屏 AOD 时压根不走 onExitAod，只剩亮屏广播，而广播里的 reregisterSensor 被 fgPaused 挡住（灭屏前在应用 ⇒ 闸门已暂停）；「直接进桌面」路径 setState 不产生变化 ⇒ 闸门也不会补 resumeDrive ⇒ 传感器再也不注册。黑屏 <10s 时不复现是因为系统 suspend 前的陀螺仪会话还活着，>10s 后彻底失效。修法：SpatialRenderer / RasterRenderer 的 ACTION_SCREEN_ON 分支在 reregisterSensor 之后补 resumeDrive(亮屏)（幂等，自己判 fgPaused/screenOn/重试）。上一版：2026-12-06.18-00 / 1.1 Beta2 (1102019)（**修「应用前台→AOD→锁屏后传感器仍冻结」**（用户 2026-12-06 报，`raster_active` 复现）：从应用灭屏时 `fgPaused=true`（闸门已摘传感器），`onExitAod` 的 `reregisterSensor` 被 `fgPaused` 跳过；唯一补救是 `ForegroundGate` 的 APP→KEYGUARD 转换 → `resumeDrive`，而它 `screenOn()` 为 false 时**一次性放弃**，`publish` 又因 `zone==z` 不再发 ⇒ `fgPaused` 永远 true。修法 A+C：① `resumeDrive(why, retries)` 的 `screenOn()` 早退改成 **300ms×10 次重试**；② `onExitAod` 末尾主动 `resumeDrive(退出AOD)` 兜底（幂等，非 fgPaused 直接早退）。光栅 / 空间两套同时改。从桌面进本来 `fgPaused=false`，不受影响。上一版：2026-12-06.17-45 / 1.1 Beta2 (1102018)（**光栅主体层跟着压暗渐变走**（用户 2026-12-06 指出「主体层恢复忘了，空间正常」）：主体层的 `uDim` 只在 `onDraw` 里从 `aodDimValue()` 读，以前 `dim` 是硬切、`onEnter/ExitAod` 各 invalidate 一次就够；改成 300ms 渐变后不逐帧重录就会停在第一个中间值（退出 AOD 时主体还是暗的）。新增 `RasterOverlay.refreshDim()` / `VideoSubjectOverlay.refreshDim()`（主线程 invalidate），`animateDim` 的每个 tick 都调 `subjectRefreshDim()`。上一版：2026-12-06.17-40 / 1.1 Beta2 (1102017)（**光栅 AOD 压暗改渐变**（用户 2026-12-06 反馈：空间观感 OK、光栅有「硬切压暗 → 亮一下 → 系统过渡压暗」的跳变）：`RasterRenderer` 原来进 AOD 是 `dim = 1 - black` **硬切**、退出是 `dim = 1f` 硬切，再叠加 `raiseLockedNow` 抬 alpha ⇒ 抬起来的瞬间还是亮帧。新增 `animateDim(h, target)`：300ms、16ms 步进（与 `SpatialRenderer.animateDimLocked` 同一口径），进/出 AOD 都走渐变；带代际号防过期 tick 落地。上一版：2026-12-06.17-35 / 1.1 Beta2 (1102016)（**AOD 壁纸模糊：过渡改 5 档**（用户 2026-12-06）：`STEP_COUNT=5`、`STEP_MS=40` —— 总跨度仍是 160ms（4×40，与原 3 档 ×80 一致），只是过渡更细。上一版：2026-12-06.17-30 / 1.1 Beta2 (1102015)（**AOD 壁纸模糊：三档过渡 + Alive 排除**（2026-12-06 用户实测「很完美」后追加）：① **三档阶梯过渡** —— 进 AOD 时 `33% → 66% → 100%`、退出反向，每档 80ms（`applyBlur` 每档一次事务，共 3 次）；② **Alive 壁纸激活时不模糊**（`debug.hyperextreme.alive_active == 1` 即让路，退出仍清零防残留），界面 summary 改为「Alive壁纸不生效」；③ 用户实测「模糊与开发者选项无关，关掉也能用」⇒ 去掉 `supportsBlursOnWindows()` 的早退（原来 false 就跳过），改为直接下发。上一版：2026-12-06.17-20 / 1.1 Beta2 (1102014)（**AOD 壁纸模糊：改用 SystemUI 窗口级背后模糊**（2026-12-06 用户拍板 B 方案）：miwallpaper 侧换 magicType 的路（1102008~1102013）实测**无法做到每次稳定** —— program 只在 `onSurfaceCreated` 构建，运行时重建的 GL 上下文/纹理时机不可控。改为 `com.android.systemui.statusbar.BlurUtils#applyBlur(ViewRootImpl, radius)`：hook `MiuiDozeService#onDreamingStarted/Stopped`，在 AOD 进出时给 `NotificationShadeWindowView`（AodView 的宿主窗口，`CentralSurfacesImpl:2336`）下 `applyBlur(maxBlurRadius)` / `applyBlur(0)`。窗口级背后模糊由系统合成器完成，**不依赖 GL 时序** ⇒ 稳定。`supportsBlursOnWindows()` 依赖开发者选项「允许窗口级模糊」（用户已开）。**只保留模糊一档**，七档下拉与旧 summary 全部删除（详见《99》与 `AodBlur` 类注释）。上一版：2026-12-06.17-10 / 1.1 Beta2 (1102013)（**AOD 效果：两侧各用有效路径**（2026-12-06 实测）：1102012 把重建全交给 `onDrawFrame` 帧前，但**灭屏后壁纸几乎不重绘** ⇒ AOD 不模糊；1102011 的 post 方式在灭屏时有效、亮屏时失效（上下文切换）。改成：**灭屏 `b()` 用 post 主动重建**（同时置 `pendingRebuild` 兜底）、**亮屏 `a()` / `hideKeyguardWallpaper` 以帧前重建为主**（post 仅快速路径）。至此锁屏清晰 + AOD 模糊双向都过。上一版：2026-12-06.17-05 / 1.1 Beta2 (1102012)（**AOD→锁屏：重建改到帧前**（2026-12-06 实测）：上一版在 `Handler.post` 里调 `onSurfaceCreated` / `onDrawFrame`，**EGL 上下文在那里不一定绑定** ⇒ GL 调用静默失效（program 状态对了、画面没变）。改为：`b()`/`a()`/`hideKeyguardWallpaper` **只置 `aodActive` + `pendingRebuild`**，真正的重建放到 `onDrawFrame` 的帧前（那里一定是 GL 线程且上下文就绪），重绘走 `onSurfaceChanged`(按 `mSurfaceSize`) + `onDrawFrame`。上一版：2026-12-06.17-00 / 1.1 Beta2 (1102011)（**AOD→锁屏：补 onSurfaceChanged + 延迟重绘**（2026-12-06 实测）：program 已重建回 `effectType=0`，锁屏画面却仍是模糊帧 —— `onSurfaceCreated` 里的 `mTexture.use(...)` 异步加载纹理，立即 `onDrawFrame` 画的是旧内容。改为 `rebuildNow()`：`onSurfaceCreated` → 按 `mSurfaceSize` 补一次 `onSurfaceChanged`（校准 viewport/矩阵）→ `onDrawFrame`，并在 120ms 后再补一次重绘（等纹理就绪）。`pendingRebuild` 分支也走同一套。上一版：2026-12-06.16-55 / 1.1 Beta2 (1102010)（**AOD→锁屏恢复**（2026-12-06 实测：锁屏→AOD 已通，反向不行）：`a()`（亮屏）不可靠 —— 从 AOD 直接到锁屏/桌面时经常不调，program 停在模糊。改为 **`onDrawFrame` 每帧校验 program 一致性**：读 `mAnimator.getEffectType()` 与期望值（`aodActive ? PROBE/10000 : 0`）比对，不一致就下一帧重建。纯字段读、开销可忽略；锁屏画面一旦重绘就必然纠正，不再依赖任何回调。`aodActive` 仍由 `b()` 直接置位 / `a()`+`hideKeyguardWallpaper` 清除 / 每 15 帧 `isInteractive()` 兜底校正。上一版：2026-12-06.16-50 / 1.1 Beta2 (1102009)（**AOD 效果：判据换 PowerManager.isInteractive**（2026-12-06 实测）：`Display.getState()` 在 miwallpaper 进程里**刷新不及时** —— 灭屏后仍读到 `STATE_ON(2)`，导致 `b()` 里现算永远 false、锁屏偶尔残留模糊。改为 `PowerManager.isInteractive()`（binder 实时）：灭屏 → `false` → AOD；亮屏 → `true` → 原图。`b()` 直接置 `aodActive = FullscreenAodUtil.b()`（b 本身就是灭屏），`a()` / `hideKeyguardWallpaper` 直接置 false；`onDrawFrame` 每 15 帧 + `DisplayListener` 用 `isInteractive()` 兜底校正。⚠️ 本轮还发现 **versionCode 不变时 LSPosed 会复用缓存的旧 dex**（装的新 APK md5 正确、但进程仍跑旧代码，日志里的旧文案是铁证）⇒ 每次换 hook 实现都要 **versionCode +1**。上一版：2026-12-06.16-45 / 1.1 Beta2 (1102008)（**AOD 效果：状态判据换成显示状态**（2026-12-06 实测）：用户反馈上一版「AOD↔锁屏双向切换有概率不成功」—— `KeyguardImageEngineImpl#b()`（灭屏）/`a()`（亮屏）这对回调会漏、也会乱序。改为三层：① **主判据 `DisplayManager.DisplayListener`** —— AOD 进出时系统必然回调 `onDisplayChanged`，`Display.getState()` 为 `STATE_DOZE`/`STATE_DOZE_SUSPEND` 且 `FullscreenAodUtil.b()` 为 true 即算 AOD，变化时立即 post 重建；② **`onDrawFrame` 每 15 帧兜底校正**（壁纸静止时可能不重绘，所以只作兜底）；③ `b()`/`a()`/`hideKeyguardWallpaper` 只做快速路径，状态一律用 `Display.getState()` 现算，不再维护「配对置位」的假设。另加 `display state=` 变化日志，便于确认 DOZE 判据。上一版：2026-12-06.16-40 / 1.1 Beta2 (1102008)（**AOD 效果：修锁屏残留模糊**（2026-12-06 实测）：用户确认 AOD 模糊已生效，但**锁屏也变模糊** —— 日志显示 program 已重建回 `effectType=0`，画面却停在模糊帧：`onSurfaceCreated()` 里 `mTexture.use(...)` 是**异步**加载，纹理已缓存时不会回调绘制 ⇒ 不重绘。修法：重建后显式调一次 `onDrawFrame()` 强制刷新。另把 `a()`（亮屏）/`hideKeyguardWallpaper` 的 `aodActive=false` 提到 **before**（让 `a()` 内部与随后绘制的锁屏都按原图参数走），`b()`（灭屏）的置位也在 before。上一版：2026-12-06.16-35 / 1.1 Beta2 (1102008)（**AOD 效果：字段名与判据修正**（2026-12-06 实测）：① 反射字段 `f2668f` **实际名为 `f`**（jadx 重命名，`ImageEngineImpl` 里的 `renamed from: f`）—— 上一版 `getField(\"f2668f\")` 抛 `NoSuchFieldException`，整条安装失败（`i(2)` 的 hook 已装但重建没装上）。改为在父类 `ImageEngineImpl` 上取 `f`。② **`FullscreenAodUtil.b()` 不是「当前在 AOD」**，它读的是 `full_screen_aod_on==1 && doze_always_on==1`（开关状态，锁屏时也为 true）—— 直接当判据会让锁屏也变模糊。改为自有状态 `aodActive`：灭屏 `b()` 的 after 按 `FullscreenAodUtil.b()` 置位、亮屏 `a()` 的 after 清除，`hideKeyguardWallpaper` 也清一次。③ 重建时机改为灭屏/亮屏/隐藏锁屏壁纸三处，均往 GL 线程（`ImageEngineImpl.f`）post `onSurfaceCreated()`。上一版：2026-12-06.16-30 / 1.1 Beta2 (1102008)（**「进入AOD时开启效果」第三版 hook 点：miwallpaper 侧**（2026-12-06 实测再修正）：第二版挂 aod 的 `BaseTemplateView#createWallpaperLayer` 同样无效 —— 灭屏采样证明全屏 AOD 时 `com.miui.aod` / `:keyguardeditor` **进程根本不启动**，而 `dumpsys SurfaceFlinger` 里 `com.miui.miwallpaper.wallpaperservice.MiuiKeyguardPictorialWallpaper#54` 可见（a:1）⇒ AOD 画面就是 miwallpaper 的锁屏壁纸层，SystemUI 的 `AodView` 只叠时钟/通知。效果参数：`KeyguardAnimImageWallpaperRenderer#getAnimatorProgram` 里 `SystemSettingUtils.i(2)` 读 Secure `wallpaper_effect_type_2` 当 effectType、`MiuiWallpaperManagerService.p().x(2)` 当 glassId。实测本机 `wallpaper_effect_type_2=0`、`constant_template_editor_info.lockscreenInfo.wallpaperInfo.magicType=0`（锁屏其实是原图，第一版日志里的 60000 是样式列表预览数据）。方案：hook `SystemSettingUtils#i(scene=2)`，`FullscreenAodUtil.b()` 为 true 时返回目标 effectType；再在 `KeyguardImageEngineImpl#b()`（灭屏）/`hideKeyguardWallpaper` 之后往 GL 线程（`f2668f`）post 一次 `onSurfaceCreated()` 触发 program 重建（`getAnimatorProgram` 只在这里被调，AOD 进入时系统只走 `startGlassFSAodAnim` 不重建）。**最小验证阶段：目标写死 30000 模糊（effectType=3/glassId=0），不读界面属性**。上一版：2026-12-06.16-15 / 1.1 Beta2 (1102008)（**「进入AOD时开启效果」改 hook 点**（2026-12-06 实测修正）：第一版挂的 `com.miui.aod.template.FullAodTemplateView#initWallpaperImageView()` **画面无效** —— 日志有「生效：magicType 60000 → 30000」但 AOD 一点没变，因为该类全工程只有 `StyleListAdapter:423` 一个创建点，只用于「息屏样式」列表预览。全屏 AOD 的锁屏画面实际由 `com.miui.aod:keyguardeditor` 的 `EditorActivity` 渲染（SystemUI 经 intent 的 `fullaod_extra` 调起，`callingFromSystemUI()`=true；`adapterWallpaperLayerSizeForFullAod()` 的入口条件就是 `fullAodEnable && callingFromSystemUI`，之后按 scale 1.05 / pivot 0.5,0.4 放大成 AOD 背景），壁纸层走 `BaseTemplateView#createWallpaperLayer(Context, WallpaperInfo, boolean, EditFragment, String)`（内部 `createWallpaperView` → `IWallpaperLayer.createWallpaperLayer` 同步读 `getMagicType()` 传值给 `new GlassRenderer(context, bitmap, i)`）。改为挂它，判据 `isOriginWallpaperForFullAod == true` —— 该字段全工程只在 `LockScreenTransformerLayer:2823` 的 `createTemplateView(config, z=true, z2=false, z3=true)` 里被置 true，同一次调用还会把壁纸以上的层全部 `setVisibility(8)`（只留壁纸），正是全屏 AOD 形态；锁屏那份是默认 false ⇒ 不会误伤。before 换 magicType、`finally` 还原（方法体可能 `deepCopy()`，副本会带上改后的值）。另加两行诊断日志：非 AOD 实例首次命中打「跳过」，AOD 实例首次命中打 `callingFromSystemUI` / `hasFullAodExtra`。上一版：2026-12-06.16-05 / 1.1 Beta2 (1102008)（**「进入AOD时开启效果」**（用户 2026-12-06 要求）：系统界面二级页在「强制锁屏元素深浅模式」之后新增一张**无标题卡** —— 开关「进入AOD时开启效果」（summary「锁屏应用模块壁纸时该选项效果不可见」，默认关）+ 子下拉「效果」七档（模糊 / 透镜 / 细条纹 / 粗条纹 / 棱镜 / 细线 / 波纹，索引对应 `AodEffectFlag.IDS`）。hook 挂 `com.miui.aod` 的 `FullAodTemplateView#initWallpaperImageView()`（主进程 + `:keyguardeditor` 都装）：构建壁纸层**之前**把 `wallpaperInfo.magicType` 换成属性 `debug.hyperextreme.aod_effect` 里的值、`chain.proceed()` 返回后**还原** ⇒ 只有 AOD 有滤镜、锁屏保持用户选的「原图」。依据：锁屏与 AOD 各自独立构建、magicType 只在构建那一刻读一次；AOD 每次进都会 `removeAllViews + initData + initView` 重建，**不用重启 aod / SystemUI**。只认白名单八值（0 / 10000~10004 / 30000 / 60000）—— 聚焦 / 前后景 / 水波 / 结晶三包 manifest 都没声明，且结晶在 miwallpaper 里是空壳（`RainAnimGLProgram` 无 shader、`R_raw.rain` 零引用）、水波那套 shader 从未被 `WaveAnimatorProgram` 组合。上一版：2026-12-06.15-52 / 1.1 Beta2 (1102008)（**三件**：① **`wp_pid` 误判修复**（用户实测：进「设置 → 我的设置页」有概率误弹「因壁纸进程重启 xx 已自动关闭」）。真凶是 `onPackageReady` 的 `param.packageName` 语义 —— 它表示「哪个包的代码就绪」，不是「当前进程属于哪个包」；`com.android.settings:search` 会加载 miwallpaper 的类（壁纸缩略图/预览那条链），LSPosed 于是在那个进程里也回调一次 `packageName = \"com.miui.miwallpaper\"`，把**设置进程的 pid** 写进 `wp_pid`。真机日志三次全是它（12-04 18:32 / 19091、12-04 22:01 / 32097、12-05 19:52 / 27903），而壁纸主进程 pid 4802 从开机第 14.9 秒起一直没死。修法：写代际标记前先用 `Application.getProcessName()` 认身份，**恰好等于** `com.miui.miwallpaper` 才写；拿不到进程名判 false（宁可漏报，不可误关）。跳过时也打一行日志。② **关于页头像改平滑圆角**：`RoundedCornerShape(14.dp)` → miuix `squircleClip(12.dp)`（`extension` 走默认 1.1 ⇒ 有效角半径 13.2dp，与封面卡 / 胶囊同口径）。③ 清掉 `MaskTabs.kt` 里重复的 `squircleClip` import；`SquircleShape` 的 KDoc 修正 —— rc04 的 `sanitizeExtension()` 会把 `extension = 0f` 夹到 `ExtensionMin = 1f`，原注释「与 miuix 内部调用一致」与实际不符（代码里的 `0f` 未动）。上一版：2026-12-04.19-05 / 1.1 Beta2 (1102008)（**文案修正**：「打开Github」→「打开GitHub」、「打开Github Release」→「打开GitHub Releases」（`PlatformDialog` / `UpdateDialogs`）。⚠️ `PlatformDialog` 原注释明确写着「照抄 Github、不要纠正成 GitHub」，本次按用户新要求作废并改写 —— 别再照旧注释改回去。上一版：2026-12-04.19-00 / 1.1 Beta2 (1102007)（**两件**：① **TabRow 动画跑两次的绕开（临时补丁，miuix 修好后删）** —— `GlassSegmentedTabRow` 内部是 `LaunchedEffect(index, settleGeneration, …)` **双 key**：抬手时它的 `finally` 会 `settleGeneration++`（一次重启），pager 滚过中点后 `index` 变又重启一次，第二次打断第一次的 `Animatable.animateTo` ⇒ 指示器「滑一下、顿一下、再滑」（用户 2026-12-04 观察）。`selected` 改用点击时立即跟随的本地状态，让两个 key 同帧变。② **miuix 0.9.5-rc03 → rc04**：核心库 13 个文件（blur 采样边界 ×5 / glass shader 坐标对齐 ×2 / 按主题区分按压强度 / easings），⚠️ **只升 miuix，Kotlin 2.4.20 / AGP 9.4.1 / Gradle 9.6.1 都没动** —— 实测 2.4.20 能直接消费 2.5.0 编的 metadata（同大版本向前兼容），compileReleaseKotlin 通过；TabRow 那个 bug rc04 **没修**（`GlassTabRow.kt` 与 rc03 逐字节相同）。上一版：2026-12-02.15-50 / 1.1 Beta2 (1102003)（**免 root 视频层换成 hook 链那套**：① 第一版自己写 `MediaCodec` 循环播放是错的 —— 视频自顾自地放、跟传感器完全脱节，而且自写 shader 没走 `texMatrix`，画面上下颠倒。改成复用已验证的 `VideoFrameSource` + `RasterGlCore.VIDEO_FRAG`：`pan` → 帧号 → `requestFrame` 异步 seek/解码 → `updateTexture` 取最新帧，与图片组同一套驱动（静止时不出帧，转传感器才翻帧）。② **实际应用黑屏**：`Surface` 重建后旧纹理全失效，而 `loadGroup` 因 key 未变会早退 ⇒ 不会重新起播。拆出 `releaseVideoSource()`（只放资源、保留 `currentVideoFile`），`eglInit` 末尾按当前文件重起。上一版：2026-12-02.14-35 / 1.1 Beta2 (1102002)（**免 root 服务版：视频光栅真播放**：上一版只给了封面帧（用户：光有图不能动不算视频光栅）。服务链没有 View 层挂不了 TextureView，所以走 `MediaExtractor → MediaCodec → Surface(SurfaceTexture) → 外部纹理 → 全屏 quad`：`onFrameAvailable` 触发 `requestDraw(force=true)`，`drawVideoScene` 里 `updateTexImage` 后用独立的 `samplerExternalOES` 程序画（**不动** `RasterGlCore.FRAG` —— 它是共享的，两张 sampler2D + 一整套栅格计算，外接纹理喂不进去）。EOS 后 `seekTo(0)+flush()` 循环播放；不做 pts 同步，靠 SurfaceTexture 帧队列反压限速。只做**背景层**（免 root 本来就不支持景深）。`onSurfaceDestroyed` 里停解码线程。上一版：2026-12-02.14-02 / 1.1 Beta2 (1102001)（**免 root 服务版：视频光栅不再黑屏**：`RasterWallpaperService` 只处理 `group.items`，而视频组的素材在 `video` 字段、items 是空的 ⇒ `items.isEmpty()` 直接 return，系统壁纸页预览纯黑（图片组正常）。这个服务只有 GL 静态图链、**没有解码器**，所以用 `homeCoverFile`（视频组 = `.cover_hi.jpg`，1200 短边）兜底显示封面帧。要真正播放视频得在服务里加 MediaCodec→SurfaceTexture→GL 一整条链，本轮不做。上一版：2026-12-02.13-32 / 1.1 Beta2 (1102000)（**收尾三件**：① 交换目录的产物改用 `mv` 而不是 `cp` —— cp 会让 62MB 的 depth 在 `Android/media` 里残留到 10 分钟清理窗口，mv 直接搬走（跨文件系统会退化成 copy+unlink，效果一致）；权限仍原样 `chmod 666`（否则 App 的 MediaExtractor 打不开）。② 成功 toast 精简成「视频景深已生成」，去掉帧数与大小。③ 版本升 1.1 Beta2 / 1102000。**链路已跑通**：aod 生成成功 → 产物搬到私有目录 → alpha 转码成功。上一版：2026-12-02.13-20 / 1.1 Beta1 (1101123)（**视频景深：产物用 root 复制**：`Android/media/<pkg>` 的 FUSE **按 uid 判权限** —— 产物属主是 `com.xiaomi.aiservice`（u0_a257），我们 App（u0_a379）读它直接 `EACCES`；试过 `File.setReadable` 与 `Os.chmod(0666)` **都无效**（FUSE 忽略 chmod，属主也不是 aod）。改成 App 侧 `RootShell.run 的 cp 命令`，反正 aod 叫醒本来就依赖 root。run_log 里之前的「请求失败」全部是这个 EACCES，不是 AI 失败。上一版：2026-12-02.13-15 / 1.1 Beta1 (1101120)（**视频景深：结果与产物的写入也去 rename**：换到 `Android/media` 之后 aod 侧已经全绿（`isSupport=true` / `specCode=0` / `回调 code=1` / 产物 60MB），但 App 仍然超时 —— `writeResult` 还在 tmp + `renameTo(_result.json)`，FUSE 上跨进程 rename 假成功（aod 视图有、App 视图没有）⇒ 结果文件永远读不到。改成直接写目标文件（App 用 runCatching 解析，读到半截就 250ms 后再读）。产物同样不再 tmp + rename，直接写 `<token>_depth.mp4`。另加交换目录残留清理：超过 10 分钟的 `_in.mp4` / `_depth.mp4` 一律删（用户实测「只生成一次却有两个 depth」= 两轮 token 各写一份、aod 在 App 超时后才写完）。上一版：2026-12-02.13-02 / 1.1 Beta1 (1101118)（**视频景深换抢占协议**：系统升级后 `video_segment` 一直超时，但 `isSupport` / `specCode` / 回调三条日志一条都没有 ⇒ 根本没走到 AI 调用。真凶是 `VideoSegmentWorker.scan()` 用 `req.renameTo(busy)` 做抢占：交换目录在 `/storage/emulated/0/Android/data/...` 走 FUSE，aod（uid 1000）与 app（u0_a379）是**两个视图**，rename **返回 true 但目标文件在对方视图里不存在** ⇒ `busy.readText()` 直接 ENOENT、token 为空、请求被吞，表征就是「aod 就绪但永远超时」。改用 `File.createNewFile()`（`O_CREAT|O_EXCL`）建 `<token>.ack` 抢占，跨进程语义明确；顺带清超过 2 分钟的残留 ack，aod 收尾时删掉请求文件（App 的 finally 还会再删一次，幂等）。上一版：2026-12-02.12-36 / 1.1 Beta1 (1101117)（**补卡间距**：拆卡时只写了 `padding(horizontal = 12.dp)`、漏了垂直间距，两张卡贴在一起（用户指出）。照 `LicensesDetail` 的写法给拆出来的第二张卡补 `padding(top = 12.dp)`，三处：LOGO 调整的「系统更新页」、系统界面的「强制锁屏元素深浅模式」、主页的「自定义背景」。上一版：2026-12-02.12-30 / 1.1 Beta1 (1101116)（**UI 拆卡**：所有「父项 + 子选项」独立成一张卡（用户 2026-12-02 要求：混在一起看不出谁是谁的子项）。① LOGO 调整页：「我的设置页」「系统更新页」各一张，子项跟着各自的父项；② 系统界面页：「强制锁屏元素深浅模式」+ 6 个下拉单独一张，只剩「使自定义锁屏按钮显示在上层」留在原卡；③ 主页：「自定义背景」+ 它选图后的那组子项单独一张，「隐藏激活卡片」「背景同步应用状态」留在原卡。纯 UI 改动，不涉 hook，装完重开模块即可。上一版：2026-12-02.12-25 / 1.1 Beta1 (1101115)（**三件**：① **砍掉「LOGO区域高度」** —— 两版都改不出效果（先改 `mRootView`，发现那是 `inflate(layout, this, true)` 返回的 root 本身即外层 FrameLayout；再改 `icon.parent` 也没观感差异），那个值本来就是 RRO 里 389→385 的 **4dp 级微调**，不值得留一个用户看不懂又调不动的开关。参数变 3 个：`缩放 / 上边距 / 按钮下边距`。② **加区间**：缩放 0.5~1.75（默认 1.00）、上边距 50~200（默认 115）、按钮下边距 10~100（默认 30）；缩放的单位从 `dp` 改成 **`x`**，显示与弹窗都是 `1.00x`；弹窗 `label` 直接写合法区间，确定时**静默 clamp** 到边界。③ **修键盘顶页面**：`MaskDetailActivity` 加 `windowSoftInputMode=adjustNothing`（原来默认 `adjustPan`，键盘弹起会把整个二级页往上推，用户实测），代价是 `GlassDialog` 底层是 **Popup 不是独立 Dialog 窗口**、不会自己避让 IME ⇒ `AppGlassDialog` 的 content 包一层 `imePadding()`，只抬内容不抬页面。上一版：2026-12-02.12-10 / 1.1 Beta1 (1101114)（**三件**：① `LOGO区域高度` 一直没作用（用户实测填 0 / 10000 都没区别）—— 原来改的是 `mRootView`，而 `initView` 里 `inflate(layout, (ViewGroup) this, true)` 在 `attachToRoot = true` 时返回的是 **root 参数本身**（即 `MiuiVersionCard` 这层 FrameLayout），不是 inflate 出来的 RelativeLayout；内部那个根布局的高度在 inflate 那一瞬就按同一个 dimen 定死，改外层只动「卡片在父容器里占的高度」⇒ 卡片本体纹丝不动。改成 `icon.parent`。② **深浅色两套图**：`settings_light/dark.png`、`updater_light/dark.png`，`decodeForTheme` 按 `uiMode` 选主档、读不到回落另一档（只传一张也能用），两档都没有 → 不生效；UI 每个页面由 1 行变 2 行，summary 分别是「已选择」/「跟随浅色·深色模式」/ `null`。③ **关掉开关即清空**：删两张 png + 状态打回未选择（dimen 不重置 —— 那是布局参数不是图）。上一版：2026-12-02.11-50 / 1.1 Beta1 (1101113)（**找到更新页真正的调用点**：`dumpsys activity top` 的 View 树显示那个 logo 是 `#7f0a01a4 app:id/head_title_iv`，实测 859×122px —— 正好是 `v15_xiaomi_logo` 的 viewport。它是 **layout 里直接 `android:src`** 的，inflate 时由 native `AssetManager` 解析 ⇒ **`Resources#getDrawable` 和 `ImageView#setImageResource` 都不会被调用**，前四层 hook 全部落空（日志里 `getDrawable 首次调用 id=0x7f0800f9` 就是证据：hook 在跑，但目标 id 一次都没进来）。新增第五层：hook `View#onAttachedToWindow`，按 `head_title_iv` 的 id 认人替换 —— 不依赖资源加载路径，RRO 能做的它同样能做。id 走 `getIdentifier` + V816 兜底 `0x7f0a01a4`。上一版：2026-12-02.11-45 / 1.1 Beta1 (1101112)（**更新页补两层兜底**：真机日志 `getDrawable 首次调用 id=0x7f0800f9`、目标 `0x7f0804d7` —— hook 确实被触发，但**目标 id 一次都没进来**，说明那个 logo 不是从 `Resources` 走的。① 补 `getDrawableForDensity` 两个重载（`ResourcesCompat` 在部分版本直接调它，只挂 `getDrawable` 会漏）；② 补 `ImageView#setImageResource` —— 命中目标 id 就直接 `setImageDrawable(替换物)` 并跳过原方法，在 View 层兜底。三层共用同一个拦截体（取参用「第一个 Int」，不依赖下标）。上一版：2026-12-02.11-32 / 1.1 Beta1 (1101111)（**两个修**：① `LogoFlag.push` 里还写着 `dimen.size == 5`，而第二版已经把参数改成 **4 个**（缩放/上边距/区域高/按钮下边距）⇒ 永远走 DEFAULT、界面上改什么属性都不动（用户实测「四个选项都一样」）。改成 `when(size)`：4 直接用、5 按旧格式折算、其余回默认。② 更新页加 **「getDrawable 首次调用」** 日志（打印实际 id / 目标 id / appContext 是否有值）+ **V816 兜底 id 0x7f0804d7** —— 上一版日志里连「解析到」都没有，说明要么 hook 压根没被调用、要么 id 没对上，这行能把两者分开；兜底只在 `getIdentifier` 失败且版本确实是 `V816` 时启用，其它版本返回 0（宁可不动也不误替换）。上一版：2026-12-02.11-25 / 1.1 Beta1 (1101110)（**LOGO调整第二版**：① **宽高合并成「LOGO缩放」系数**（1.00 = 原版 280dp），高度按**图片自身比例**算 —— 系统的 logo 是 `ImageView` 的 **background**（`setBackgroundResource`），`scaleType` 只管 `src`，background 按 `FILL` 铺满 ⇒ 分开填宽高必然拉伸（用户实测）。参数从 5 个变 4 个：`缩放 / 上边距 / 区域高 / 按钮下边距`，旧的 5 值（宽,高,上边距,区域高,按钮底）自动按 `宽/280` 折算迁移。② 文案分层：功能页卡片与二级页标题都叫「设置」，「LOGO调整」降级成卡片上的 `SmallTitle`（用户 2026-12-02 定）。③ `RestartTargets` 补「设置」「系统更新」两项 —— 这两个包的**界面跑在子进程**（settings 是 `:remote`），`pidof` 按主名只匹配主进程 ⇒ 重启改走 `am force-stop` 结束整组，否则「重启了但界面还是旧的」。④ 更新页加**一次性诊断日志**（属性未开 / appContext 为空 / 读图失败三档各打一次），用来定位首测无效的原因。）① `LogoFlag.push` 里还写着 `dimen.size == 5`，而第二版已经把参数改成 **4 个**（缩放/上边距/区域高/按钮下边距）⇒ 永远走 DEFAULT、界面上改什么属性都不动（用户实测「四个选项都一样」）。改成 `when(size)`：4 直接用、5 按旧格式折算、其余回默认。② 更新页加 **「getDrawable 首次调用」** 日志（打印实际 id / 目标 id / appContext 是否有值）+ **V816 兜底 id 0x7f0804d7** —— 上一版日志里连「解析到」都没有，说明要么 hook 压根没被调用、要么 id 没对上，这行能把两者分开；兜底只在 `getIdentifier` 失败且版本确实是 `V816` 时启用，其它版本返回 0（宁可不动也不误替换）。上一版：2026-12-02.11-25 / 1.1 Beta1 (1101110)（**LOGO调整第二版**：① **宽高合并成「LOGO缩放」系数**（1.00 = 原版 280dp），高度按**图片自身比例**算 —— 系统的 logo 是 `ImageView` 的 **background**（`setBackgroundResource`），`scaleType` 只管 `src`，background 按 `FILL` 铺满 ⇒ 分开填宽高必然拉伸（用户实测）。参数从 5 个变 4 个：`缩放 / 上边距 / 区域高 / 按钮下边距`，旧的 5 值（宽,高,上边距,区域高,按钮底）自动按 `宽/280` 折算迁移。② 文案分层：功能页卡片与二级页标题都叫「设置」，「LOGO调整」降级成卡片上的 `SmallTitle`（用户 2026-12-02 定）。③ `RestartTargets` 补「设置」「系统更新」两项 —— 这两个包的**界面跑在子进程**（settings 是 `:remote`），`pidof` 按主名只匹配主进程 ⇒ 重启改走 `am force-stop` 结束整组，否则「重启了但界面还是旧的」。④ 更新页加**一次性诊断日志**（属性未开 / appContext 为空 / 读图失败三档各打一次），用来定位首测无效的原因。上一版：2026-12-02.01-50 / 1.1 Beta1 (1101109)（**LOGO调整**：功能页「系统界面」下新增二级页 —— 两个独立开关「我的设置页」「系统更新页」，开启后折叠出子项（选择图片 / 设置页另有五个 dimen），右侧一律带箭头且数值带 `dp` + 两位小数；dimen 走 `AppGlassDialog` + `GlassTextField`，初始 300/170/60/385/30，**不设上下限**（用户定）。选图**只收带透明像素的 PNG**（复用 `RasterStore` 的短边 512 降采样判据：`alpha<250` 占比 >0.1%，另加 ≤95% 上限），统一缩到 900px 宽 @480dpi ⇒ 固有尺寸 300dp。作用域新增 `com.android.settings` / `com.android.updater` 两个包（`scope.list` 六条）；settings 侧 hook `MiuiVersionCard#setLogoBlur`，after 里换 `mIconImageView` 的 background + 改宽/高/上边距/根高/按钮下边距四个 LayoutParams —— **layout 里的 `@dimen` 在 native `AssetManager.applyStyle` 阶段就被解析成 `TYPE_DIMENSION`，`Resources.getDimension` 那条路对它无效**，只能 inflate 后改 lp；updater 侧 hook `Resources#getDrawable`（两个重载）按 `v15_xiaomi_logo` 命中换图，那边是 `wrap_content` 不动尺寸。跨进程：开关与 dimen 走系统属性（`LogoFlag`，App 启动补推），图片走 `MaskProvider` 的 `logo/<which>` fd。不碰祖先 View 的 background（那是 MIUI 高级材质，动了会搞坏卡片动效）。上一版：2026-12-01.14-54 / 1.1 Beta1 (1101108)（**前台三态闸门（省电）**：新增 `hook/ForegroundGate.kt` —— 锁屏判据订阅 `StatusBarStateControllerImpl#setState`，桌面判据反射 `ActivityManagerWrapper#getRunningTask` 读 `WindowConfiguration#getActivityType == 2`（**不认包名**，第三方桌面也认），输出 KEYGUARD / HOME / APP 三态；解锁后 **800ms** 才判 APP（避开退场动画），`setState` 连发做 **120ms** 延迟确认（实测解锁退场里 1/0 相差 4ms 连发，不防抖会把传感器反复注册注销），**只在解锁态** 500ms 轮询，灭屏不轮询也不发信号。空间 / 光栅按 scope 映射（仅锁屏 = 锁屏才跑、仅桌面 = 桌面才跑、全局 = 非 APP 跑），视差 = 非 APP 跑。不该驱动时 `unregisterListener` + 不排帧，**层一律保留**；恢复不重置姿态基准（光栅只清 `lastGyroAt`/`gyroRate`，视差走 `ensureSensor(reset=false)`，`stopSensor` 那套归零语义不复用）。灭亮屏 / AOD 退出的重注册加了 `fgPaused` 早退，闸门不会被绕过。**Alive 不动**（无传感器、桌面静止本来就停笔）。起因：仅锁屏档解锁后、全局档进别人 app 后传感器仍在每秒 50~120 次回调，用户在 Scene 上看到 SystemUI 占用抬升。）"
        /** 第二个作用域（2026-09-28 起）：只为了锁屏那个「自定义锁屏」按钮的层级。 */
        const val SYSTEM_UI_PACKAGE = "com.android.systemui"

        /** 第三个作用域（2026-10-21 起）：壁纸进程，只装「同一张壁纸」只读探针（WPROBE）。 */
        const val WALLPAPER_PACKAGE = "com.miui.miwallpaper"

        /**
         * 第四个作用域（2026-11-05 起）：小米澎湃 AI 引擎。
         *
         * 只装 [AicrHook]（服务端 `getPluginBinder` 诊断 + 插件管理器兜底），
         * 不碰它的任何业务逻辑；拿不到类就直接跳过。
         */
        const val AICR_PACKAGE = "com.xiaomi.aicr"

        /**
         * 第五 / 第六个作用域（2026-12-02 起）：**只服务于「LOGO 调整」**。
         *
         * 两个包各自装 [LogoHook] 的一条链：settings 换 `MiuiVersionCard` 的背景 + 改 4 个尺寸，
         * updater 换 `v15_xiaomi_logo` 的 drawable。开关关着时 hook 装但每次直接放行
         * （属性读一次，代价可忽略），这样用户开开关**不需要重新装模块**。
         */
        const val SETTINGS_PACKAGE = "com.android.settings"
        const val UPDATER_PACKAGE = "com.android.updater"

        /** 锁屏编辑子进程（`com.miui.aod:keyguardeditor`）—— 编辑器扩展（时钟深浅）只装这里，见 [isKeyguardEditorProcess]。 */
        const val KEYGUARD_EDITOR_PROCESS = "com.miui.aod:keyguardeditor"

        /**
         * SystemUI 那条链的"装好了"标记。
         *
         * **只有真的挂上至少一处 hook 才会置位**（见 [installSystemUiHooks]）——
         * 曾经是"进函数就置位"，结果一个用错 loader 的调用把机会用掉了，后面拿对 loader 的
         * 那次反而被挡回，四处 hook 全都没装上。
         */
        private val systemUiHooksInstalled = java.util.concurrent.atomic.AtomicBoolean(false)

        /** 等 `onPackageReady` 的兜底时长：500ms × 24 ≈ 12 秒。 */
        const val SYSUI_LOADER_FALLBACK_ATTEMPTS = 24
        const val SYSUI_LOADER_FALLBACK_INTERVAL_MS = 500L
        /** `View` 本身 —— hook 它声明的 `onAttachedToWindow`，用来"按 id 名认人"。 */
        const val VIEW_CLASS = "android.view.View"
        const val SETTINGS_VIEW_BINDER =
            "com.android.systemui.keyguard.ui.binder.KeyguardSettingsViewBinder"
        const val KEYGUARD_SETTINGS_SECTION =
            "com.android.systemui.keyguard.ui.view.layout.sections.DefaultSettingsPopupMenuSection"
        const val TOUCH_INTERACTOR =
            "com.android.systemui.keyguard.domain.interactor.KeyguardTouchHandlingInteractor"
        const val WALLPAPER_INFO = "com.miui.keyguard.editor.data.bean.WallpaperInfo"
        const val BITMAP_UTIL = "com.miui.keyguard.editor.utils.BitmapUtil"
        const val FILE_UTIL = "com.miui.keyguard.editor.utils.FileUtil"
        const val TEMPLATE_API_IMPL = "com.miui.keyguard.editor.data.template.TemplateApiImpl"
        const val TEMPLATE_FILE_PROVIDER =
            "com.miui.keyguard.editor.data.template.TemplateFileProvider"
        const val METHOD_BY_NAME = "callGetFileDescriptorByFileName"
        const val METHOD_BY_PATH = "callGetFileDescriptor"

        /** provider 调用的 `--arg` 前缀：「立即替换」的落盘请求（`apply=<请求号>`）。 */
        const val APPLY_ARG_PREFIX = "apply="

        /** provider 调用的 `--arg` 前缀：「点选图前的景深检查」请求（`depth=<请求号>`）。 */
        const val DEPTH_ARG_PREFIX = "depth="

        /**
         * provider 调用的 `--arg` 前缀：「只刷新当前壁纸缩略图」（`thumb=1` / `thumb=force`）。
         *
         * 与模块 App 侧 `MaskUiState.THUMB_ARG_PREFIX` 必须一致 —— 两侧各自持一份字面量，
         * 因为 hook 不引用 UI 类（会被 R8 连带拖进宿主进程的类加载范围）。
         */
        const val THUMB_ARG_PREFIX = "thumb="

        /** `thumb=force`：App 侧的缩略图缓存不存在，必须无条件重推（不去重）。 */
        const val THUMB_ARG_FORCE = "thumb=force"
        const val KEY_PARCEL_FILE_DESCRIPTOR = "parcelFileDescriptor"

        /** 「解除景深遮挡限制」的挂载点：**编辑器侧**避让判定的唯一出口。 */
        const val HIERARCHY_AVOID_CONTROLLER =
            "com.miui.keyguard.editor.utils.HierarchyImageAvoidController"

        // ---------------------------------------------------------------- 景深避让阈值（两边共用同一个类）

        /**
         * 避让评估器。`com.miui.aod` 与 `com.android.systemui` **两个 APK 里都有这个类** ——
         * 编辑器和锁屏各跑自己进程里的那一份，所以阈值要在两个进程里各抬一次。
         */
        const val DEPTH_EVALUATOR_CLASS = "com.miui.clock.utils.avoid.DepthAvoidEvaluator"

        /** 阈值载体：`DepthAvoidEvaluator$Threshold`，静态字段 `IMAGE_THRESHOLD` 是 `Threshold(0.2)`。 */
        const val DEPTH_THRESHOLD_CLASS = "com.miui.clock.utils.avoid.DepthAvoidEvaluator\$Threshold"

        /** 锁屏侧的运行时避让判定（补刀用，见 [hookDepthLockScreen]）。 */
        const val KEYGUARD_DEPTH_INTERACTOR = "com.android.keyguard.depth.KeyguardDepthInteractor"

        /** 锁屏面板控制器：`depthEffectEnable` / `keyguardDepthInteractor` / `updateShowDepthState()`。 */
        const val KEYGUARD_PANEL_VIEW_CONTROLLER = "com.android.keyguard.panel.KeyguardPanelViewController"

        /** SystemUI 侧的壁纸模型与"大屏景深支持位"。 */
        const val SYSUI_WALLPAPER_INFO_CLASS = "com.android.keyguard.wallpaper.entity.WallpaperInfo"
        const val SYSUI_HIERARCHY_CLASS = "com.android.keyguard.wallpaper.entity.LargeScreenHierarchyEnable"

        /** 编辑器（aod）侧的同名两件套 —— 类名不同、方法名一样。 */
        const val AOD_WALLPAPER_INFO_CLASS = "com.miui.keyguard.editor.data.bean.WallpaperInfo"
        const val AOD_HIERARCHY_CLASS = "com.miui.keyguard.editor.data.bean.LargeScreenHierarchyEnable"

        /** 编辑器侧的壁纸控制器：`needResetMagicType()`（返回 true 会把 `magicType` 重置掉 = 景深没了）。 */
        const val WALLPAPER_CONTROLLER = "com.miui.keyguard.editor.edit.wallpaper.WallpaperController"

        /** 编辑器页 —— 只读诊断 [hookHierarchyStatusDiagnostic] 的挂载点（`updateHierarchyButton`）。 */
        const val EFFECTS_TEMPLATE_VIEW =
            "com.miui.keyguard.editor.edit.base.EffectsTemplateView"

        /**
         * `WallpaperController` 的伴生对象 —— `getPickWallpaperColorInfo(String, Integer, Integer)`
         * 在这里面（HyperChanger `installAodThirdPartyWallpaperDepthHook` 的第三件）。
         *
         * 原实现只对 `APPLY_WITH_CLOCK_STYLE_TEMPLATE` 里的模板保留 `clockInfoStyle` /
         * `signatureAlignment`，其它一律清成 null ⇒ 时钟样式丢了、景深避让矩形对不上。
         */
        const val WALLPAPER_CONTROLLER_COMPANION =
            "com.miui.keyguard.editor.edit.wallpaper.WallpaperController\$Companion"

        /** `HierarchyImageAvoidController` 里"用户是否自己开着景深"那个字段。 */
        const val USER_OPEN_HIERARCHY_FIELD = "isUserOpenHierarchy"

        /** `KeyguardDepthInteractor._avoidState`（`StateFlowImpl`）与它的写入方法（合成名，按形状找）。 */
        const val AVOID_STATE_FIELD = "_avoidState"
        const val AVOID_STATE_UPDATE_METHOD = "updateState\u00241"

        const val IMAGE_THRESHOLD_FIELD = "IMAGE_THRESHOLD"
        const val THRESHOLD_RATE_FIELD = "rate"

        /** 系统原值：时间区域里"非透明像素占比 < 20%"才算不遮挡。改成 [UNLIMITED_DEPTH_IMAGE_THRESHOLD] 等于永不遮挡。 */
        const val DEFAULT_DEPTH_IMAGE_THRESHOLD = 0.2

        /**
         * **视频**那一档的原值，只用于日志里说明"没动它"。
         *
         * `VIDEO_THRESHOLD` 是**另一个** `Threshold` 实例，值不是 0.2 ⇒ 构造函数 hook 的判据
         * （`original == 0.2`）天然不会碰它，视频景深一个字节不动。
         */
        const val DEFAULT_DEPTH_VIDEO_THRESHOLD = 0.5

        /** 抬到 1.0 = 允许 100% 被主体遮挡 ⇒ 评估器永远判"不遮挡"。 */
        const val UNLIMITED_DEPTH_IMAGE_THRESHOLD = 1.0
    }
}
