package com.frederic22.hyperextreme.data

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import java.io.FileNotFoundException

/**
 * 把替换图和配置以 ContentProvider 的形式暴露给被 hook 的进程。
 *
 * com.miui.aod 与模块 app 不是同一个 uid，`/data/data/com.frederic22.hyperextreme/files` 它读不到，
 * 所以 hook 侧一律走 `ContentResolver.openInputStream` / `openFileDescriptor`。
 */
class MaskProvider : ContentProvider() {

    override fun onCreate(): Boolean {
        // 灭亮屏兜底：若保护还残留（收尾没跑到），灭亮屏走完一轮时结束它（见 [ScreenDisarm]）。
        // provider 的 onCreate 早于 Application.onCreate，而进程只要是"被 hook 叫起来的"也会走到这里，
        // 所以在这儿注册覆盖面最广。模块 app 和 hook 进程各注册一次，各自幂等。
        context?.let { appContext ->
            ScreenDisarm.start(appContext) {
                // 灭亮屏走完一轮（若保护还在）就结束 —— **固定行为，没有开关**
                //（「灭屏后结束保护」那个开关 2026-09-25 就从界面撤了，
                // 2026-09-29 用户要求"逻辑固定在代码里、不留开关"，于是连 prefs 键一起删了）。
                MaskPrefs(appContext).protecting
            }
        }
        return true
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val appContext = requireNotNull(context)
        // 「LOGO 调整」（2026-12-02）：`content://…/logo/settings` 或 `logo/updater`。
        // `com.android.settings` / `com.android.updater` 里的 hook 读不到模块私有目录，
        // 与空间壁纸 / 光栅同一条路 —— 只能走 provider 拿 fd。
        // ⚠️ provider 是导出的，`which` 必须严格白名单（只有两个固定值）。
        if (uri.pathSegments.firstOrNull() == LOGO_SEGMENT) {
            val name = uri.pathSegments.getOrNull(1).orEmpty()
            // 白名单：四个固定值（页面 × 模式），不接受其它任何拼法。
            if (name !in LOGO_NAMES) throw FileNotFoundException("非法的 LOGO 路径: $uri")
            val f = java.io.File(LogoStore.dir(appContext), "$name.png")
            if (!f.isFile) throw FileNotFoundException("LOGO 不存在: $uri")
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        // 「空间壁纸」的层图：`content://…/spatial/<16位哈希>/layer3.webp`。
        // SystemUI 侧的 GL 渲染器读不到模块私有目录，只能走 provider 流式拿。
        // ⚠️ provider 是导出的，路径必须严格白名单（哈希 16 位 hex + 8 个固定文件名），
        //    否则能被拼成 `../../shared_prefs/…` 之类读走别的文件。
        if (uri.pathSegments.firstOrNull() == SPATIAL_SEGMENT) {            val key = uri.pathSegments.getOrNull(1).orEmpty()
            val name = uri.pathSegments.getOrNull(2).orEmpty()
            if (!key.matches(SPATIAL_KEY_RE) || !name.matches(SPATIAL_LAYER_RE)) {
                throw FileNotFoundException("非法的空间壁纸路径: $uri")
            }
            val file = java.io.File(java.io.File(appContext.filesDir, "spatial/$key/layers"), name)
            if (!file.isFile) throw FileNotFoundException("层图不存在: $uri")
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        // 「光栅壁纸」的图与 meta（2026-11-04）：`content://…/raster/<组id>/meta`、
        // `content://…/raster/<组id>/<序号>`、`content://…/raster/<组id>/subject/<序号>`。
        // 渲染器在 SystemUI 进程里读不到模块私有目录，只能走 provider 流式拿（与空间壁纸同一套路）。
        // ⚠️ provider 是导出的，路径必须严格白名单（组 id 是纯数字时间戳、序号是 **1~2 位**的小整数），
        //    否则能被拼成 `../../shared_prefs/…` 读走别的文件。
        if (uri.pathSegments.firstOrNull() == RASTER_SEGMENT) {
            val id = uri.pathSegments.getOrNull(1).orEmpty()
            val what = uri.pathSegments.getOrNull(2).orEmpty()
            if (!id.matches(RASTER_ID_RE)) throw FileNotFoundException("非法的光栅壁纸路径: $uri")
            val dir = java.io.File(java.io.File(appContext.filesDir, "raster"), id)
            if (what == "meta") {
                val f = java.io.File(dir, "meta.json")
                if (!f.isFile) throw FileNotFoundException("meta 不存在: $uri")
                return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            // 视频模式的两种二进制（2026-11-28）：
            //   `raster/<组id>/video` —— 视频本体（喂主解码器）
            //   `raster/<组id>/alpha` —— 灰度 alpha（喂第二路解码器）
            // 文件名从 meta 的 `video` 字段推导（不信任路径里的名字），再过 [RASTER_VIDEO_RE]。
            // 渲染器在 SystemUI 进程里只拿得到 fd，所以这里是 `ParcelFileDescriptor.open`
            // 而不是读字节 —— MediaExtractor 需要可 seek 的 fd。
            if (what == "video" || what == "alpha" || what == "kf" || what == "kfidx" || what == "alphaidx") {
                val o = runCatching { org.json.JSONObject(java.io.File(dir, "meta.json").readText()) }
                    .getOrNull() ?: throw FileNotFoundException("meta 读不出来: $uri")
                val v = o.optString("video")
                if (v.isEmpty() || !v.matches(RASTER_VIDEO_RE)) {
                    throw FileNotFoundException("没有视频: $uri")
                }
                val f = when (what) {
                    "alpha" -> java.io.File(dir, v.substringBeforeLast('.') + ALPHA_SUFFIX)
                    // 全关键帧版本（2026-11-29）：**直出全 I 帧后没有 `.kf.mp4` 副本**，
                    // 主视频本身就是播放源（口径同 `RasterGroup.keyframeFileOf` / `kfOrMain`）。
                    // 旧数据仍优先副本。⚠️ 这里不能对直出文件回 404 —— 渲染器只有拿到 `kf` 的 fd
                    // 才会去请求 `kfidx`（见 `RasterRenderer.startVideo`），回 404 会连带丢掉索引直读。
                    "kf" -> kfOrMain(dir, v)
                    // 全关键帧的**样本索引**：渲染器靠它跳过 MediaExtractor 直读样本
                    "kfidx" -> java.io.File(dir, v.substringBeforeLast('.') + KF_IDX_SUFFIX)
                    "alphaidx" -> java.io.File(dir, v.substringBeforeLast('.') + ALPHA_IDX_SUFFIX)
                    else -> java.io.File(dir, v)
                }
                if (!f.isFile) throw FileNotFoundException("文件不存在: $uri")
                // 索引只服务 **v2**（带 csd-0/csd-1）：v1 没有参数集，直读会让解码器一帧都不吐（全黑）。
                // 这里回 404，渲染器就会自动回落到 `VideoFrameSource`（seek 路径，慢但不黑）。
                if ((what == "kfidx" || what == "alphaidx") && !isIndexV2(f)) {
                    throw FileNotFoundException("索引不是 v2（缺 csd），请重新应用以生成播放版本: $uri")
                }
                return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            // `subject/<序号>` = 该图的**主体抠像**（`<图名>.subject.png`）。
            // 光栅景深层（RasterOverlay）读它；没算过主体的图直接 404，上层按"透明"处理
            //（用户 2026-11-04：没算景深的图主体透明 = 等于没开）。
            val isSubject = what == "subject"
            val indexStr = if (isSubject) uri.pathSegments.getOrNull(3).orEmpty() else what
            if (!indexStr.matches(RASTER_INDEX_RE)) throw FileNotFoundException("非法的光栅序号: $uri")
            val names = runCatching {
                val text = java.io.File(dir, "meta.json").readText()
                val arr = org.json.JSONObject(text).optJSONArray("items")
                    ?: throw FileNotFoundException("meta 里没有 items: $uri")
                (0 until arr.length()).map { arr.getString(it) }
            }.getOrElse { throw FileNotFoundException("meta 读不出来: $uri") }
            val name = names.getOrNull(indexStr.toInt()) ?: throw FileNotFoundException("序号越界: $uri")
            // 文件名校验：只允许 `RasterStore` 生成的那种名字，防止 meta 被改写后读走别的文件。
            if (!name.matches(RASTER_FILE_RE)) throw FileNotFoundException("非法的图片名: $uri")
            val f = if (isSubject) {
                java.io.File(dir, "$name.subject.png")
            } else {
                java.io.File(dir, name)
            }
            if (!f.isFile) throw FileNotFoundException("文件不存在: $uri")
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        // 「Alive 壁纸」的两张画面（2026-11-07 立项，2026-11-08 扩成三槽）：
        //   content://…/alive/<卡id>/lock  —— 锁屏图（也是 AOD 层的源）
        //   content://…/alive/<卡id>/desk  —— 桌面图
        // 与光栅同一条理由 —— 渲染器在 SystemUI 进程里看不到模块的私有目录。
        // 文件名从 meta.json 里取，同样过白名单正则（provider 是导出的）。
        if (uri.pathSegments.firstOrNull() == ALIVE_SEGMENT) {
            val id = uri.pathSegments.getOrNull(1).orEmpty()
            if (!id.matches(RASTER_ID_RE)) throw FileNotFoundException("非法的 Alive 壁纸路径: $uri")
            val dir = java.io.File(java.io.File(appContext.filesDir, "alive"), id)
            val meta = java.io.File(dir, "meta.json")
            if (!meta.isFile) throw FileNotFoundException("meta 不存在: $uri")
            val o = runCatching { org.json.JSONObject(meta.readText()) }.getOrNull()
            val slot = uri.pathSegments.getOrNull(2).orEmpty()
            // depth = 锁屏景深主体：优先 AICR 抠像，没有就用用户导入的遮罩/主体
            val name = when (slot) {
                "desk" -> if (o?.optBoolean("followLock", false) == true) {
                    o.optString("lock")
                } else {
                    o?.optString("desktop").orEmpty()
                }
                "depth" -> o?.optString("lockSubject").orEmpty()
                    .ifEmpty { o?.optString("lockMask").orEmpty() }
                // aod = 用户自选的 AOD 图（2026-11-09）。**「AOD 与锁屏一致」开着时返回空**：
                // 渲染器读到 null 就不加载、零额外显存，直接用锁屏图（= 一致语义）。
                // 空串过不了下面的白名单正则 ⇒ 直接 404，正好是我们要的「没有」。
                "aod" -> if (o?.optBoolean("aodFollowLock", true) == true) {
                    ""
                } else {
                    o?.optString("aodSrc").orEmpty()
                }
                // 旧路径 `/photo` 与显式 `/lock` 都读锁屏（`photo` 是 2026-11-07 的兼容入口）
                else -> o?.optString("lock").orEmpty()
            }
            if (!name.matches(ALIVE_FILE_RE)) throw FileNotFoundException("非法的图片名: $uri")
            val f = java.io.File(dir, name)
            if (!f.isFile) throw FileNotFoundException("文件不存在: $uri")
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        // 「视差壁纸效果」的背景图 —— SystemUI 侧（hook/ParallaxBg）显示时从这儿读流。
        if (uri.pathSegments.lastOrNull() == PARALLAX_SEGMENT) {
            val bg = MaskStore.parallaxFile(appContext)
            if (!bg.isFile) throw FileNotFoundException("还没有选择背景图")
            return ParcelFileDescriptor.open(bg, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        val role = roleOf(uri) ?: throw FileNotFoundException("未支持的 uri: $uri")
        // 保护期（= 上次替换还没落地）里，hook 要的**永远是注入快照那份**。
        //
        // 2026-09-30 修：这里原来是"候选优先、快照兜底"，于是保护期内用户新选的候选
        // （还没点「立即替换」）会被 hook 当成替换源拿去用/写 —— 锁屏会提前变样，
        // 系统模板文件也可能被写进这张没生效的图。快照才是"上次真正替换的那份"，
        // 保护期内一切读写都该以它为准。
        // 保护期外没有快照（`METHOD_RELEASE` / `METHOD_CLEAR` 会清掉），候选优先即等价于原来的行为。
        val protecting = MaskPrefs(appContext).protecting
        val candidates = if (protecting) {
            listOf(MaskStore.injectedFile(appContext, role), MaskStore.file(appContext, role))
        } else {
            listOf(MaskStore.file(appContext, role), MaskStore.injectedFile(appContext, role))
        }
        candidates.firstOrNull { it.isFile }?.let {
            return ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        throw FileNotFoundException("尚未设置图片: ${role.id}")
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val appContext = requireNotNull(context)
        val prefs = MaskPrefs(appContext)
        return when (method) {
            // 只读「解除景深遮挡限制」—— 与 METHOD_CONFIG 的区别是**零副作用**：
            // 不跑 syncFiles、不跑换壁纸检测、不上报。hook 侧拿不到 Context 的场景
            // （比如 DepthAvoidEvaluator$Threshold 的构造函数）也能安全调用。
            METHOD_DEPTH -> Bundle().apply {
                putBoolean(KEY_DEPTH_OCCLUSION, prefs.depthOcclusionRemoved)
            }

            // 只读「视差效果覆盖桌面」（2026-10-21）—— 同样是零副作用轻量方法。
            // miwallpaper 进程里 `getRemotePreferences` 与 `openRemoteFile` 都不可用
            // （实测：原文 -1 字符、读值 null），只能走 provider；每 500ms 调一次，
            // 绝不能走 METHOD_CONFIG（那会跑 syncFiles）。
            METHOD_PARALLAX_COVER -> Bundle().apply {
                putBoolean(KEY_PARALLAX_COVER_DESKTOP, prefs.parallaxCoverDesktop)
            }

            METHOD_CONFIG -> Bundle().apply {
                putLong(KEY_REVISION, prefs.revision)
                putBoolean(KEY_VERBOSE, prefs.verboseLog)
                // 「解除景深遮挡限制」。hook 侧走 `HookRuntime.depthOcclusionRemoved` 读，
                // **刻意不复用 `HookRuntime.config`** —— 那条会顺手跑文件替换链。
                putBoolean(KEY_DEPTH_OCCLUSION, prefs.depthOcclusionRemoved)
                putBoolean(KEY_PROTECTING, prefs.protecting)
                // 给 com.android.systemui 侧读的开关（它只在锁屏长按菜单出现时才读一次）。
                putBoolean(KEY_LOCKSCREEN_BUTTON_TOP, prefs.lockScreenButtonOnTop)
                // 「视差壁纸效果」开启状态 —— 消费方：SystemUI 侧的 ParallaxBg（自愈时按它决定插不插背景层）。
                putBoolean(KEY_PARALLAX_ACTIVE, prefs.parallaxBgActive)
                // 「视差壁纸效果 → 参数调整」（2026-10-13）：5 个参数 —— 消费方同样是 ParallaxBg
                //（TTL 3s + 传感器帧轮询 → 参数最迟 ~4s 生效，无需重启、无需重开替换）。
                putBoolean(KEY_PARALLAX_REVERSE, prefs.parallaxReverse)
                putFloat(KEY_PARALLAX_SUBJECT_SCALE, prefs.parallaxSubjectScale)
                putFloat(KEY_PARALLAX_BG_SCALE, prefs.parallaxBgScale)
                putFloat(KEY_PARALLAX_SUBJECT_AMP, prefs.parallaxSubjectAmp)
                putFloat(KEY_PARALLAX_BG_AMP, prefs.parallaxBgAmp)
                // 第 6 个参数（2026-10-13）：「恢复原位等待时长」（秒；静止判定窗口）。
                putFloat(KEY_PARALLAX_HOME_WAIT, prefs.parallaxHomeWait)
                // 第 7 个参数（2026-10-13）：「最大幅度角度」（度；转动的满量程角）。
                putFloat(KEY_PARALLAX_GYRO_DEG, prefs.parallaxGyroDeg)
                // 「壁纸改变后自动关闭替换」（2026-10-15）的开关与「视差基准」——
                // 消费方：aod 侧 hook 的换壁纸检测（视差分支）。
                putBoolean(KEY_PARALLAX_AUTO_OFF, prefs.parallaxAutoOff)
                putString(KEY_PARALLAX_FP, prefs.parallaxWallpaperFp)
                // 「空间壁纸」的开启状态与**壁纸基准**（2026-10-29）—— 消费方：aod 侧的换壁纸检测
                //（`HookRuntime` 的 spatial 分支）。**没有开关**：检测到变化就无条件关。
                putBoolean(KEY_SPATIAL_ACTIVE, prefs.spatialActive)
                putString(KEY_SPATIAL_FP, prefs.spatialWallpaperFp)
                // 「光栅壁纸」的开启状态与**壁纸基准**（2026-11-05）—— 消费方同样是 aod 侧的
                // 换壁纸检测（`HookRuntime` 的 raster 分支）。同样**没有开关**。
                //
                // 2026-11-07：服务模式**不写 `rasterActiveId`**，且换壁纸由系统自己处理
                //（服务模式不需要我们检测关闭），所以只有 LSPosed 链才算「生效中」。
                // 以前直接看 id 非空 ⇒ 只点过「跳转系统页」也会被误判为生效。
                putBoolean(
                    KEY_RASTER_ACTIVE,
                    prefs.rasterMountMode == MaskPrefs.RASTER_MOUNT_LSPOSED &&
                        prefs.rasterActiveId.isNotEmpty(),
                )
                putString(KEY_RASTER_FP, prefs.rasterWallpaperFp)
                // 「Alive 壁纸」的开启状态与**壁纸基准**（2026-11-07）—— 消费方同样是 aod 侧的
                // 换壁纸检测。只有 LSPosed 一条链，判据就是 id 非空；没有开关。
                putBoolean(KEY_ALIVE_ACTIVE, prefs.aliveActiveId.isNotEmpty())
                putString(KEY_ALIVE_FP, prefs.aliveWallpaperFp)
                putLongArray(KEY_HOOK_WALLPAPER_GENERATIONS,
                    HookWallpaperControl.Chain.entries.map(prefs::hookWallpaperGeneration).toLongArray())
                // 「视差效果覆盖桌面」（2026-10-21）—— 消费方：miwallpaper / SystemUI 的解锁动画抑制。
                putBoolean(KEY_PARALLAX_COVER_DESKTOP, prefs.parallaxCoverDesktop)
                // 「强制锁屏元素深浅模式」—— 主开关 + 6 个元素的档位（消费方：SystemUI 侧的深浅注入）。
                putBoolean(KEY_FORCE_TONE_MODE, prefs.forceToneMode)
                putInt(KEY_FORCE_TONE_STATUS_BAR, prefs.forceToneStatusBar)
                putInt(KEY_FORCE_TONE_CLOCK, prefs.forceToneClock)
                putInt(KEY_FORCE_TONE_SHORTCUT, prefs.forceToneShortcut)
                putInt(KEY_FORCE_TONE_FINGERPRINT, prefs.forceToneFingerprint)
                putInt(KEY_FORCE_TONE_BOTTOM_HINT, prefs.forceToneBottomHint)
                putInt(KEY_FORCE_TONE_SIGNATURE, prefs.forceToneSignature)
                putString(KEY_INJECTED_WALLPAPER, prefs.injectedWallpaperMd5)
                MaskRole.entries.forEach { role ->
                    // `present_*` = **注入快照存在**（2026-09-30 改）。
                    //
                    // 原来算的是"候选或快照任一存在"（`MaskStore.available`），于是用户**只是选了一张图**
                    // （候选就位、还没点「立即替换」）时 hook 也认为"这份图该顶替"——
                    // 配合 [openFile] 的候选优先，灭亮屏时它就被写进了系统文件。
                    // hook 只该关心"我上次替换落地的那份还在不在"，所以这里认快照。
                    putBoolean(KEY_PRESENT_PREFIX + role.id, MaskStore.hasInjected(appContext, role))
                }
            }

            // hook 侧回写"我已经把文件替换好了"，界面据此显示真实注入状态。
            METHOD_REPORT -> {
                val done = extras?.getBoolean(KEY_DONE, false) == true
                if (done) {
                    // 指纹只进不退：hook 算不出来（返回空）时不要把一个好指纹覆盖成 weak。
                    val incoming = extras?.getString(KEY_WALLPAPER_MD5).orEmpty()
                    when {
                        incoming.isNotEmpty() -> prefs.setInjectedWallpaper(incoming)
                        prefs.injectedWallpaperMd5.isEmpty() ->
                            prefs.setInjectedWallpaper(MaskPrefs.FINGERPRINT_WEAK)
                    }
                    // 注入完成时重申一次保护（正常流程里 App 收尾会立刻结束它；若收尾没跑到，
                    // 灭亮屏 / 换壁纸检测会兜底收掉）。
                    prefs.setProtecting(true)
                    // 注入完成 = 收尾：把候选转成注入快照，然后清空候选项。
                    // 只有真的清掉了才自增 revision —— 否则会和 syncFiles 互相触发。
                    val cleared = MaskRole.selectable.count { role ->
                        MaskStore.snapshotToInjected(appContext, role) && run {
                            MaskStore.clear(appContext, role)
                            true
                        }
                    } > 0
                    if (cleared) prefs.bumpRevision()
                }
                Bundle.EMPTY
            }

            // 解除保护：连注入快照一起清掉（系统里的文件本身不会被改动）。
            // arg 是原因描述，会记进"上次操作"，界面才能说清是为什么解除的。
            METHOD_CLEAR -> {
                MaskRole.selectable.forEach { MaskStore.clear(appContext, it) }
                MaskStore.clearInjected(appContext)
                prefs.setInjectedWallpaper("")
                prefs.setProtecting(false)
                prefs.bumpRevision()
                Bundle.EMPTY
            }

            // 只结束"保护"这个动作：**保留**注入快照和指纹。
            //
            // 为什么不能直接用 METHOD_CLEAR：快照没了，界面就显示不出"已注入"了。
            // 所以这里只把 protecting 置 false —— hook 会立刻停止替换，系统文件保持替换后的内容。
            METHOD_RELEASE -> {
                // 灭亮屏走完一轮就结束保护 —— 固定行为，没有开关（原 `releaseOnScreenOn` 已删）。
                if (prefs.protecting) {
                    prefs.setProtecting(false)
                    // 保护结束 = 替换已经落地（景深层重新解码过了），候选和注入快照都没有必要再留着 ——
                    // 顺手做掉原来那个「清除替换记录」按钮的事，用户不用额外点一次。
                    // 注意只清我们自己的文件，**不动系统里那份已经替换好的内容**。
                    MaskRole.entries.forEach { role ->
                        MaskStore.clear(appContext, role)
                        MaskStore.clearInjected(appContext, role)
                    }
                    prefs.setInjectedWallpaper("")
                    prefs.bumpRevision()
                }
                Bundle.EMPTY
            }

            // 只更新"当前壁纸指纹"，不碰文件、不改 revision。
            //
            // 用在两种不该解除保护、但指纹得换掉的场合：
            // 1. 判据种类变了（之前只能算文件摘要，现在读得到模板配置）；
            // 2. 之前是 weak 占位，现在能算出真指纹了。
            METHOD_FINGERPRINT -> {
                val value = extras?.getString(KEY_WALLPAPER_MD5).orEmpty()
                if (value.isNotEmpty()) prefs.setInjectedWallpaper(value)
                Bundle.EMPTY
            }

            // 回写"抓到的壁纸尺寸"。arg 带空间前缀：
            //   `src:宽x高`       = 原图空间（`templates/current/wallpaper`）→ 只有它能当对齐锚点；
            //   `src:宽x高@请求号` = 同上，但这是 hook 对 App 那次「探测请求」的回答：
            //                        `0x0@请求号` 表示"探测失败"（App 收到就不用再等）；
            //   `display:宽x高`   = 显示空间（裁切矩形那份）→ 只记下来做对照，绝不进锚点。
            // 为什么要分：显示空间那份的尺寸 = screenWidth / scale，会随壁纸缩放/移动变化，
            // 拿它当锚点就会「提示的分辨率跟着锁屏显示区域变」（用户实测踩过）。
            METHOD_WALLPAPER_SIZE -> {
                val value = arg.orEmpty()
                when {
                    value.startsWith(SIZE_PREFIX_SOURCE) -> {
                        val payload = value.removePrefix(SIZE_PREFIX_SOURCE)
                        val token = payload.substringAfterLast('@', "").toLongOrNull() ?: 0L
                        val size = payload.substringBefore('@')
                        if (token > 0L) {
                            prefs.setProbeAck(token)
                            if (size != "0x0") prefs.setWallpaperSize(size, token)
                        } else if (size != "0x0") {
                            prefs.setWallpaperSize(size)
                        }
                    }

                    value.startsWith(SIZE_PREFIX_DISPLAY) ->
                        prefs.setDisplayWallpaperSize(value.removePrefix(SIZE_PREFIX_DISPLAY))
                }
                Bundle.EMPTY
            }

            // 当前锁屏壁纸的**缩略图**（2026-11-07，锁屏遮罩页「当前壁纸」卡用）。
            // arg = base64(JPEG)。hook 在 com.miui.aod 进程里读得到 `templates/current/wallpaper`，
            // 模块 app 进程读不到 —— 而 `WallpaperManager` 的读接口在 Android 14 起对第三方
            // 应用一律抛 SecurityException，所以只能借这条自家通道。
            // 只落一张 cacheDir 里的小图，写失败不影响任何功能（卡片退化成纯底色）。
            METHOD_LOCK_WALLPAPER -> {
                if (!arg.isNullOrEmpty()) {
                    // 失败就静默（卡片退化成纯底色，不影响任何功能）。
                    // ⚠️ 先写临时文件再 rename：界面那边按 mtime 轮询、随即 decodeFile，
                    //    直接 writeBytes 会有"读到半个 JPEG"的窗口（解出来是 null ⇒ 卡片空着）。
                    //    rename 是原子的 ⇒ 读到的永远是完整文件。
                    runCatching {
                        val bytes = android.util.Base64.decode(arg, android.util.Base64.DEFAULT)
                        val target = java.io.File(appContext.cacheDir, LOCK_THUMB_NAME)
                        val tmp = java.io.File(appContext.cacheDir, "$LOCK_THUMB_NAME.tmp")
                        tmp.writeBytes(bytes)
                        if (!tmp.renameTo(target)) {
                            target.writeBytes(bytes)
                            tmp.delete()
                        }
                    }
                }
                Bundle.EMPTY
            }

            // hook 完成一次「立即替换」的落盘后回执（arg = 请求号）。
            METHOD_APPLY_ACK -> {
                arg?.trim()?.toLongOrNull()?.let { prefs.setApplyAck(it) }
                Bundle.EMPTY
            }

            // SystemUI 侧的灭亮屏 hook 回执（arg = 请求号）。
            METHOD_FLASH_ACK -> {
                arg?.trim()?.toLongOrNull()?.let { prefs.setFlashAck(it) }
                Bundle.EMPTY
            }

            // SystemUI 侧「视差壁纸效果」开 / 关执行完成的回执（arg = 请求号）。
            METHOD_PARALLAX_ACK -> {
                arg?.trim()?.toLongOrNull()?.let { prefs.setParallaxAck(it) }
                Bundle.EMPTY
            }

            // 只更新「视差基准」（hook 侧惰性补记 / 判据升级时用）。不碰开关与指令号。
            METHOD_PARALLAX_FP -> {
                val value = extras?.getString(KEY_PARALLAX_FP).orEmpty()
                if (value.isNotEmpty()) prefs.setParallaxWallpaperFp(value)
                Bundle.EMPTY
            }

            // 只更新「空间壁纸基准」（同上；2026-10-29）。
            METHOD_SPATIAL_FP -> {
                val value = extras?.getString(KEY_SPATIAL_FP).orEmpty()
                synchronized(HookWallpaperControl) {
                    val expected = extras?.getLong(KEY_HOOK_WALLPAPER_GENERATION)
                    if (value.isNotEmpty() && (expected == null ||
                            expected == prefs.hookWallpaperGeneration(HookWallpaperControl.Chain.SPATIAL)
                        )
                    ) prefs.setSpatialWallpaperFp(value)
                }
                Bundle.EMPTY
            }

            // **换壁纸 → 无条件关闭空间壁纸**（2026-10-29，用户定：不做开关）。
            //
            // 收尾与手动「关闭替换」**共用同一套**（`SpatialControl.disable`）：
            // 改 prefs（active/key + 清基准）→ 推系统属性 → toast。
            // 区别只有文案。`disable` 内部会兜底切主线程（`call` 跑在 binder 线程）。
            METHOD_SPATIAL_AUTO_OFF -> {
                SpatialControl.disable(appContext, "检测到壁纸变化，空间壁纸已自动关闭", expectedGeneration = extras?.getLong(KEY_HOOK_WALLPAPER_GENERATION))
                Bundle.EMPTY
            }

            // **换壁纸 → 无条件关闭光栅壁纸**（2026-11-05，与空间同语义）。
            //
            // 收尾与手动「取消应用」共用同一套（`RasterControl.disable`）：
            // 清 active/key + 清基准 → 推系统属性（SystemUI 轮询到 active=0 自己拆层）。
            // 服务模式不额外 `WallpaperManager.clear()` —— 系统已经把壁纸换掉了。
            METHOD_RASTER_AUTO_OFF -> {
                RasterControl.disable(appContext, "检测到壁纸变化，光栅壁纸已自动关闭", expectedGeneration = extras?.getLong(KEY_HOOK_WALLPAPER_GENERATION))
                Bundle.EMPTY
            }

            // 只更新「光栅壁纸基准」（hook 侧惰性补记 / 判据升级用）。不碰开关与指令号。
            METHOD_RASTER_FP -> {
                val value = extras?.getString(KEY_RASTER_FP).orEmpty()
                synchronized(HookWallpaperControl) {
                    val expected = extras?.getLong(KEY_HOOK_WALLPAPER_GENERATION)
                    if (value.isNotEmpty() && (expected == null ||
                            expected == prefs.hookWallpaperGeneration(HookWallpaperControl.Chain.RASTER)
                        )
                    ) prefs.setRasterWallpaperFp(value)
                }
                Bundle.EMPTY
            }

            METHOD_ALIVE_CROP -> Bundle().apply {
                val id = arg?.takeIf { it.matches(RASTER_ID_RE) } ?: return@apply
                val dir = java.io.File(AliveStore.root(appContext), id)
                val meta = runCatching { org.json.JSONObject(java.io.File(dir, "meta.json").readText()) }
                    .getOrNull() ?: return@apply
                putFloatArray("lockCrop", AliveCrop.encode(AliveCrop.read(meta, "lockCrop")))
                putFloatArray("desktopCrop", AliveCrop.encode(AliveStore.readDesktopCrop(meta)))
                putBoolean("followLock", meta.optBoolean("followLock", false))
                putBoolean("desktopBlur", meta.optBoolean("desktopBlur", false))
            }

            // **换壁纸 → 无条件关闭 Alive 壁纸**（与光栅同语义）。
            METHOD_ALIVE_AUTO_OFF -> {
                AliveControl.disable(appContext, "检测到壁纸变化，Alive壁纸已自动关闭", expectedGeneration = extras?.getLong(KEY_HOOK_WALLPAPER_GENERATION))
                Bundle.EMPTY
            }

            // 只更新「Alive 壁纸基准」（惰性补记 / 判据升级用）。
            METHOD_ALIVE_FP -> {
                val value = extras?.getString(KEY_ALIVE_FP).orEmpty()
                synchronized(HookWallpaperControl) {
                    val expected = extras?.getLong(KEY_HOOK_WALLPAPER_GENERATION)
                    if (value.isNotEmpty() && (expected == null ||
                            expected == prefs.hookWallpaperGeneration(HookWallpaperControl.Chain.ALIVE)
                        )
                    ) prefs.setAliveWallpaperFp(value)
                }
                Bundle.EMPTY
            }

            METHOD_DESKTOP_WALLPAPER_CHECK -> {
                if (android.os.Binder.getCallingUid() != android.os.Process.SYSTEM_UID) return Bundle.EMPTY
                val wallpaperId = arg?.toIntOrNull()?.takeIf { it > 0 } ?: return Bundle.EMPTY
                val generations = extras?.getLongArray(KEY_HOOK_WALLPAPER_GENERATIONS) ?: return Bundle.EMPTY
                for (chain in HookWallpaperControl.Chain.entries) {
                    val generation = generations.getOrNull(chain.ordinal)?.takeIf { it >= 0 } ?: continue
                    HookWallpaperControl.checkDesktopWallpaper(appContext, chain, wallpaperId, generation)
                }
                Bundle.EMPTY
            }

            // 父层已换代，只回收那一轮模块状态。
            METHOD_WALLPAPER_RESTART -> {
                val expected = extras?.getLongArray(KEY_HOOK_WALLPAPER_GENERATIONS)
                if (expected != null) {
                    expected.getOrNull(HookWallpaperControl.Chain.SPATIAL.ordinal)
                        ?.let { SpatialControl.disable(appContext, "因壁纸进程重启，空间壁纸已自动关闭", it) }
                    expected.getOrNull(HookWallpaperControl.Chain.RASTER.ordinal)
                        ?.let { RasterControl.disable(appContext, "因壁纸进程重启，光栅壁纸已自动关闭", it) }
                    expected.getOrNull(HookWallpaperControl.Chain.ALIVE.ordinal)
                        ?.let { AliveControl.disable(appContext, "因壁纸进程重启，Alive壁纸已自动关闭", it) }
                }
                Bundle.EMPTY
            }

            METHOD_ALIVE_AOD_OFF -> {
                if (!AodState.enabled(appContext)) {
                    AliveControl.disable(
                        appContext, "息屏显示已关闭，Alive壁纸已自动关闭",
                        extras?.getLong(KEY_HOOK_WALLPAPER_GENERATION),
                    )
                }
                Bundle.EMPTY
            }

            // 「壁纸改变后自动关闭替换」：hook 侧检测到换壁纸后来这儿收尾 ——
            // 双重检查（开关还开着、视差还在生效）后置状态 + 清基准 + 生成指令号；
            // **广播由 hook 侧拿到 token 后自行发出**（写状态在前、发广播在后，与 App 的
            // 「关闭替换」同一顺序；接收侧以 config 为准，广播只是触发）。
            METHOD_PARALLAX_AUTO_OFF -> {
                if (prefs.parallaxBgActive && prefs.parallaxAutoOff) {
                    prefs.setParallaxBgActive(false)
                    prefs.setParallaxWallpaperFp("")
                    val token = prefs.requestParallax()
                    Bundle().apply { putLong(KEY_PARALLAX_TOKEN, token) }
                } else {
                    Bundle.EMPTY
                }
            }

            // aod 侧 hook 对「点选图前的景深检查」的回应（arg = `<wallpaper_effect_type_2>@<请求号>`，
            // 读取失败是 `-1@<请求号>`）。值与回执号在 prefs 里**原子写**，见 `MaskPrefs.setDepthProbeResult`。
            METHOD_DEPTH_STATE -> {
                val value = arg.orEmpty()
                val token = value.substringAfterLast('@', "").toLongOrNull() ?: 0L
                val type = value.substringBefore('@').trim().toIntOrNull()
                if (token > 0L && type != null) prefs.setDepthProbeResult(type, token)
                Bundle.EMPTY
            }

            else -> Bundle.EMPTY
        }
    }

    override fun getType(uri: Uri): String = "image/png"

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("read-only provider")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("read-only provider")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException("read-only provider")

    private fun roleOf(uri: Uri): MaskRole? {
        val segments = uri.pathSegments
        val id = segments.lastOrNull() ?: return null
        return MaskRole.entries.firstOrNull { it.id == id }
    }

    companion object {
        const val METHOD_ALIVE_CROP = "alive_crop"
        const val AUTHORITY = "com.frederic22.hyperextreme.provider"
        const val METHOD_CONFIG = "config"
        /** 只读「解除景深遮挡限制」开关（零副作用，见 [call]）。 */
        const val METHOD_DEPTH = "depth"

        /** 「视差效果覆盖桌面」的只读查询（2026-10-21，miwallpaper 侧专用）。 */
        const val METHOD_PARALLAX_COVER = "parallax_cover"
        const val METHOD_REPORT = "report"
        const val METHOD_CLEAR = "clear"
        const val METHOD_RELEASE = "release"
        const val METHOD_FINGERPRINT = "fingerprint"
        const val METHOD_WALLPAPER_SIZE = "wallpaper_size"

        /**
         * 当前锁屏壁纸的**缩略图**（arg = base64 编码的 JPEG，2026-11-07）。
         *
         * 消费方：锁屏遮罩页的「当前壁纸」卡。发送方：hook（com.miui.aod 进程），
         * 因为它读得到 `templates/current/wallpaper` 而模块 app 读不到。
         */
        const val METHOD_LOCK_WALLPAPER = "lock_wallpaper"

        /** 缩略图落在 `cacheDir` 里的文件名（[METHOD_LOCK_WALLPAPER] 写入，界面读）。 */
        const val LOCK_THUMB_NAME = "lock_wallpaper_thumb.jpg"

        /** hook 完成「立即替换」落盘后的回执（arg = 请求号）。 */
        const val METHOD_APPLY_ACK = "apply_ack"

        /** SystemUI 侧「替后自动灭亮屏」的回执（arg = 请求号）。 */
        const val METHOD_FLASH_ACK = "flash_ack"

        /** SystemUI 侧「视差壁纸效果」开 / 关执行完成的回执（arg = 请求号）。 */
        const val METHOD_PARALLAX_ACK = "parallax_ack"

        /** hook 侧：更新「视差基准」/ 「换壁纸自动关闭视差」的收尾（2026-10-15 加）。 */
        const val METHOD_PARALLAX_FP = "parallax_fp"
        const val METHOD_PARALLAX_AUTO_OFF = "parallax_auto_off"

        /** 只更新「空间壁纸基准」（2026-10-29；惰性补记 / 判据升级用）。 */
        const val METHOD_SPATIAL_FP = "spatial_fp"

        /** **换壁纸 → 无条件关闭空间壁纸**（2026-10-29）。 */
        const val METHOD_SPATIAL_AUTO_OFF = "spatial_auto_off"

        /** 只更新「光栅壁纸基准」（2026-11-05；惰性补记 / 判据升级用）。 */
        const val METHOD_RASTER_FP = "raster_fp"

        /** **换壁纸 → 无条件关闭光栅壁纸**（2026-11-05）。 */
        const val METHOD_RASTER_AUTO_OFF = "raster_auto_off"

        /** Alive 壁纸：换壁纸自动关闭 + 更新基准（2026-11-07）。 */
        const val METHOD_ALIVE_AUTO_OFF = "alive_auto_off"
        const val METHOD_ALIVE_FP = "alive_fp"

        /**
         * **壁纸进程重启 → 无条件关闭当前在用的那条链**（2026-11-15）。
         *
         * 发起方 = SystemUI 的 `WallpaperProcWatch`（它读 miwallpaper 进程写的
         * `debug.hyperextreme.wp_pid`，一变就调这里）。arg = 新 pid，只用于日志。
         */
        const val METHOD_WALLPAPER_RESTART = "wallpaper_restart"
        const val METHOD_DESKTOP_WALLPAPER_CHECK = "desktop_wallpaper_check"

        /** [METHOD_PARALLAX_AUTO_OFF] 回执 bundle 里的指令号键（与广播 extra 同名，hook 拿到后发广播用）。 */
        const val KEY_PARALLAX_TOKEN = "token"

        /** aod 侧 hook 对「点选图前的景深检查」的回应（arg = `<值>@<请求号>`，值 -1 = 读取失败）。 */
        const val METHOD_DEPTH_STATE = "depth_state"


        /** [METHOD_WALLPAPER_SIZE] 的 arg 前缀：原图空间（可当锚点）。 */
        const val SIZE_PREFIX_SOURCE = "src:"

        /** [METHOD_WALLPAPER_SIZE] 的 arg 前缀：显示空间（只能当诊断参照）。 */
        const val SIZE_PREFIX_DISPLAY = "display:"
        const val KEY_REVISION = "revision"
        const val KEY_PROTECTING = "protecting"
        const val KEY_VERBOSE = "verbose"
        /** 「解除景深遮挡限制」——消费方是编辑器进程里的 `HierarchyImageAvoidController`。 */
        const val KEY_DEPTH_OCCLUSION = "depth_occlusion_removed"
        const val KEY_PRESENT_PREFIX = "present_"
        /** 「使自定义锁屏按钮显示在上层」—— 消费方是 SystemUI 进程里的 `LockScreenButton`。 */
        const val KEY_LOCKSCREEN_BUTTON_TOP = "lockscreen_button_on_top"

        /** 「视差壁纸效果」开启状态 —— 消费方是 SystemUI 进程里的 `ParallaxBg`（自愈时读它）。 */
        const val KEY_PARALLAX_ACTIVE = "parallax_bg_active"

        /** 「视差壁纸效果 → 参数调整」（2026-10-13 加）：5 个参数键 —— 消费方同样是 `ParallaxBg`。 */
        const val KEY_PARALLAX_REVERSE = "parallax_reverse"
        const val KEY_PARALLAX_SUBJECT_SCALE = "parallax_subject_scale"
        const val KEY_PARALLAX_BG_SCALE = "parallax_bg_scale"
        const val KEY_PARALLAX_SUBJECT_AMP = "parallax_subject_amp"
        const val KEY_PARALLAX_BG_AMP = "parallax_bg_amp"

        /** 第 6 个参数（2026-10-13）：「恢复原位等待时长」（秒）。 */
        const val KEY_PARALLAX_HOME_WAIT = "parallax_home_wait"

        /** 第 7 个参数（2026-10-13）：「最大幅度角度」（度）。 */
        const val KEY_PARALLAX_GYRO_DEG = "parallax_gyro_deg"

        /** 「壁纸改变后自动关闭替换」开关 + 「视差基准」壁纸判据（2026-10-15 加）。 */
        const val KEY_PARALLAX_AUTO_OFF = "parallax_auto_off_on_wallpaper_change"
        const val KEY_PARALLAX_FP = "parallax_wallpaper_fp"

        /** 「空间壁纸」的开启状态与壁纸基准（消费方：aod 侧的换壁纸检测；2026-10-29）。 */
        const val KEY_SPATIAL_ACTIVE = "spatial_active"
        const val KEY_SPATIAL_FP = "spatial_wallpaper_fp"

        /** 「光栅壁纸」的开启状态与壁纸基准（消费方：aod 侧的换壁纸检测；2026-11-05）。 */
        const val KEY_RASTER_ACTIVE = "raster_active"
        const val KEY_RASTER_FP = "raster_wallpaper_fp"

        /** Alive 壁纸：是否生效 + 壁纸基准（2026-11-07）。 */
        const val KEY_ALIVE_ACTIVE = "alive_active"
        const val KEY_ALIVE_FP = "alive_wallpaper_fp"
        const val KEY_HOOK_WALLPAPER_GENERATIONS = "hook_wallpaper_generations"
        const val KEY_HOOK_WALLPAPER_GENERATION = "hook_wallpaper_generation"
        const val METHOD_ALIVE_AOD_OFF = "alive_aod_off"

        /** 「视差效果覆盖桌面」（2026-10-21 加，默认关）。 */
        const val KEY_PARALLAX_COVER_DESKTOP = "parallax_cover_desktop"

        /** 「强制锁屏元素深浅模式」—— 主开关 + 7 个元素档位（0=保持系统判定/1=浅色/2=深色）。 */
        const val KEY_FORCE_TONE_MODE = "force_tone_mode"
        const val KEY_FORCE_TONE_STATUS_BAR = "force_tone_status_bar"
        const val KEY_FORCE_TONE_CLOCK = "force_tone_clock"
        const val KEY_FORCE_TONE_SHORTCUT = "force_tone_shortcut"
        const val KEY_FORCE_TONE_FINGERPRINT = "force_tone_fingerprint"
        const val KEY_FORCE_TONE_BOTTOM_HINT = "force_tone_bottom_hint"
        const val KEY_FORCE_TONE_SIGNATURE = "force_tone_signature"
        const val KEY_DETAIL = "detail"
        const val KEY_DONE = "done"
        const val KEY_WALLPAPER_MD5 = "wallpaper_md5"
        const val KEY_INJECTED_WALLPAPER = "injected_wallpaper_md5"

        /** `content://authority/parallax`：「视差壁纸效果」的背景图（SystemUI 侧读流显示）。 */
        const val PARALLAX_SEGMENT = "parallax"

        /** 空间壁纸层图：`content://<authority>/spatial/<16位哈希>/layerN.webp`。 */
        const val SPATIAL_SEGMENT = "spatial"
        /** 「LOGO 调整」（2026-12-02）：`logo/<settings|updater>_<light|dark>`。 */
        const val LOGO_SEGMENT = "logo"

        /** `logo/` 下允许的四个文件名（页面 × 模式），别的拼法一律 404。 */
        private val LOGO_NAMES = setOf(
            "settings_light", "settings_dark", "updater_light", "updater_dark",
        )
        /** 「光栅壁纸」：`raster/<组id>/meta`、`raster/<组id>/<序号>`、`raster/<组id>/subject/<序号>`。 */
        const val RASTER_SEGMENT = "raster"

        /** 「Alive 壁纸」：`alive/<卡id>/photo`（2026-11-07）。 */
        const val ALIVE_SEGMENT = "alive"
        private val RASTER_ID_RE = Regex("^[0-9]{6,20}$")
        /**
         * 光栅序号白名单：**1~2 位数字**（0~99）。
         *
         * ⚠️ 2026-11-13（v1.22.83）：原来是 `^[0-9]$`（只放行 0~9），单组上限升到 16 后
         * 第 11 张起全部 404 → 渲染器 `loadBitmap` 拿到 null → 绑纹理 0 = 黑屏。
         * 放宽到两位仍白名单；越界由下面 `names.getOrNull` 继续拦。
         */
        private val RASTER_INDEX_RE = Regex("^[0-9]{1,2}$")

        /**
         * 图片文件名白名单。
         *
         * 指纹有两种长度（2026-11-04）：
         * * **16 hex** = 新格式，SHA-256 前 8 字节（当前写入口径）；
         * * **32 hex** = 旧格式，双路 dHash。只为了**老组还能显示**，判重已不认它
         *   （`RasterStore.hashOf` 只认 16），用户清掉旧缓存后就没了。
         */
        private val RASTER_FILE_RE =
            Regex("^img_[0-9]+_([0-9a-f]{16}|[0-9a-f]{32})\\.[a-z0-9]{2,5}$")

        /**
         * 视频产物的文件名白名单（2026-11-28）。
         *
         * 光栅视频模式要读三种文件（`RasterStore` 生成）：
         * ```
         * vid_<ts>.mp4          视频本体
         * vid_<ts>.alpha.mp4    灰度 alpha（渲染时解 Y 当主体遮罩）
         * vid_<ts>.depth.mp4    景深原始数据（渲染不用，留着回溯；一起放行省得以后再改）
         * ```
         * `cover.jpg` 只有 App 侧用，渲染器不读，不放行。
         *
         * ⚠️ 不能合并进 [RASTER_FILE_RE]：那个只认 `img_` 前缀 + 16/32 hex 指纹，
         * 视频名是 `vid_<13 位时间戳>`，格式完全不同（2026-11-28 真机「视频读不出来」的坑）。
         */
        /** 索引头前 8 字节：`HXKI` + version(Int) ≥ 2 才算可用。 */
        private fun isIndexV2(f: java.io.File): Boolean = runCatching {
            if (f.length() < 8) return false
            java.io.DataInputStream(java.io.BufferedInputStream(f.inputStream())).use { ins ->
                val magic = ByteArray(4).also { ins.readFully(it) }
                magic.decodeToString() == "HXKI" && ins.readInt() >= 2
            }
        }.getOrDefault(false)

        private val RASTER_VIDEO_RE =
            Regex("^vid_[0-9]{6,20}(\\.(alpha|depth))?\\.(mp4|jpg)$")

        /**
         * Alive 的文件名白名单（**不能复用 [RASTER_FILE_RE]** —— 那个只认 `img_` 前缀，
         * 而 Alive 三槽用的是 `lock_` / `desk_` 前缀，2026-11-08 真机「点应用不生效」
         * 就是踩了这个：provider 直接抛 `FileNotFoundException`，渲染器报「锁屏图读不出来」）。
         *
         * 合法名：
         * * `lock_<时间戳>_<16hex>.<ext>` / `desk_<时间戳>_<16hex>.<ext>`（三槽原图）
         * * 上面两个再拼 `.subject.png` / `.mask.png`（景深主体 / 用户遮罩）
         * * `aod.png`（生成的预览）
         */
        /**
         * Alive 三槽的图片名白名单。
         *
         * ⚠️ 最后一段必须是 `{2,8}` 而不是 `{2,5}`（2026-11-08「景深开了没生效」）：
         * 景深主体/遮罩是**双扩展名** —— `lock_….png.subject.png` / `lock_….png.mask.png`，
         * 中间那段 `subject` 有 7 个字符。原来卡在 `{2,5}` ⇒ 正则不匹配 ⇒ provider 抛
         * `FileNotFoundException("非法的图片名")` ⇒ `AliveOverlay` 读不到图、静默什么都不做，
         * 界面上完全看不出原因（开关是开的、属性是 1、日志只说"景深开"）。
         */
        private val ALIVE_FILE_RE =
            Regex("^(aod\\.png|(lock|desk|aod)_[0-9]+_[0-9a-f]{16}(\\.[a-z0-9]{2,8}){1,3})$")
        private val SPATIAL_KEY_RE = Regex("^[0-9a-f]{16}$")
        private val SPATIAL_LAYER_RE = Regex("^(layer[0-9]\\.png|depth\\.png|meta\\.json)$")

        /** [METHOD_CLEAR] 的 arg 缺省值 —— 当前调用方（hook 换壁纸检测）恒传原因串，此为兜底。 */

        /** [METHOD_CLEAR] 的 arg：hook 检测到用户换了壁纸。 */
        const val DISARM_BY_WALLPAPER_CHANGE = "hook（换壁纸）"

        /** [METHOD_RELEASE] 的 arg：灭亮屏走完一轮，替换落地，保护到期自然结束。 */
        const val RELEASE_BY_SCREEN_ON = "自动（灭亮屏完成）"

        /** 解除保护后系统里的文件不会被改动（哪里用到就在文案里说清楚）。 */

        fun configUri(): Uri = Uri.parse("content://$AUTHORITY")

        fun imageUri(role: MaskRole): Uri = Uri.parse("content://$AUTHORITY/role/${role.id}")
    }
}
