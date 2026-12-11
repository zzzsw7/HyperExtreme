package com.frederic22.hyperextreme

import android.app.Application
import android.database.ContentObserver
import android.os.SystemClock
import com.frederic22.hyperextreme.data.AliveControl
import com.frederic22.hyperextreme.data.AliveFlag
import com.frederic22.hyperextreme.data.AodEffectFlag
import com.frederic22.hyperextreme.data.AodState
import com.frederic22.hyperextreme.data.MaskPrefs
import com.frederic22.hyperextreme.data.MaskStore
import com.frederic22.hyperextreme.data.ParallaxCoverFlag
import com.frederic22.hyperextreme.data.ParallaxFeed
import com.frederic22.hyperextreme.data.LogoFlag
import com.frederic22.hyperextreme.data.RasterFlag
import com.frederic22.hyperextreme.data.SpatialFlag
import com.frederic22.hyperextreme.wallpaper.SpatialServiceMode
import java.io.File

/**
 * 进程启动时做一次**残留候选清理**。
 *
 * ## 为什么放在 `Application`（= 每次进程启动）
 *
 * 用户的要求（2026-10-01）：「我们候选了一张图，把软件关掉重进就自动清空候选 ——
 * 每次软件重启如果有残留的候选自动清空候选」。
 *
 * "软件重启"在 Android 上就是**本进程重新起来**，而 `Application#onCreate` 正好是那个时刻的
 * 唯一入口（比任何 Activity 都早、且一个进程只跑一次）——
 * 所以放在这里既不会漏，也不会像放在 Activity / 界面状态里那样**每次界面重建都清一次**
 * （那会把用户刚在二级页选好的图当场抹掉：`MaskDetailActivity` 和主页各自 `remember` 一份状态）。
 *
 * ## 只清候选，不动注入快照
 *
 * 候选 = "用户刚选、还没点替换"的临时状态；注入快照 = "系统里现在就是这份"。
 * 后者跨重启必须留着（界面靠它显示「已注入」、hook 靠它继续守着文件），所以 [MaskStore.clearCandidates]
 * 只删候选。
 *
 * 只清候选，不影响任何 hook 行为 —— 这一步在界面起来之前就跑完了。
 */
class App : Application() {

    /**
     * 「息屏显示」总开关的观察者（2026-11-10）。
     *
     * 必须由 App 保活 —— 被 GC 掉 observer 就静默失效（不会再收到关闭事件）。
     */
    private var aodObserver: ContentObserver? = null

    override fun onCreate() {
        super.onCreate()
        // 进程诞生时刻（uptimeMillis，含 sleep 不计深睡，正好用于短时长）。
        // 启动遮罩的「最短展示时长」以它为基准 —— 见 MainActivity.holdFirstFrameForLaunchAnimation。
        processStartAt = SystemClock.uptimeMillis()
        // ⚠️⚠️ **只在主进程做启动清理**（2026-10-31 真机 bug，用户报「跳到服务页应用后回来，
        // 预览框不显示图」）。
        //
        // `SpatialWallpaperService` 跑在 `:wallpaper` 独立进程，而**每个进程都会跑一遍
        // `Application#onCreate`**。那个进程被拉起的时刻，恰好是「用户刚在系统页选了我们的壁纸、
        // 但 `getWallpaperInfo()` 还没变成我们」⇒ 下面的清理判据判成"没生效"⇒ 把刚选好的候选
        // （`source` 原图副本 + 缓存目录）连根清掉。
        // 结果就是：壁纸正常渲染，页面上却"没选过图"。
        // 顺带：`SpatialFlag.push` / `ParallaxCoverFlag.push` 也只该由主进程推一次。
        //
        // ⚠️ 判据必须用 [Application.getProcessName]（API 28+，minSdk 33）——
        // `applicationInfo.processName` 是**清单里的声明值**（application 节点没写
        // android:process 时恒为包名），**不反映当前进程**，用它判断会永远放行。
        val procName = Application.getProcessName()
        if (procName != null && procName != packageName) return
        runCatching {
            val prefs = MaskPrefs(this)
            // 桌面层级最终状态的系统属性同步（属性用 debug. 前缀、不持久化，重启后靠这里补回）。
            // **必须传 cover && active**：miwallpaper 侧的 ParallaxDesktopGuard 只读这个属性，
            // 它要的是「桌面层级最终是否生效」，不是单独的覆盖选项。
            ParallaxCoverFlag.push(prefs.parallaxCoverDesktop && prefs.parallaxBgActive)
            // 「空间壁纸」开关的系统属性同步（同上：debug.* 属性不持久化，重启后靠这里补回）。
            // SystemUI 侧读 prefs 不可靠（陈旧快照 + openRemoteFile 读不到），只认这两个属性。
            // 「显示区域」也要一起补推：渲染器在 SystemUI 进程读不到模块的 crop.json，
            // 只认这条属性；`debug.*` 不持久化，重启后不补就是默认（= 不裁剪）。
            val spatialKey = prefs.spatialKey.takeIf { it.isNotEmpty() }
            // ⚠️ 「位移幅度 / 边缘融合」这两个调参值**必须一起补推**（2026-11-14）：
            // `SpatialFlag.push` 的这两个参数有默认值（10° / 0.08），漏传就等于每次 App
            // 冷启动把用户调好的值打回默认 —— 界面显示 5°、渲染按 10° 走。
            SpatialFlag.push(
                prefs.spatialActive,
                spatialKey,
                prefs.spatialScope,
                prefs.spatialLockDepth,
                spatialKey?.let {
                    com.frederic22.hyperextreme.spatial.SpatialCrop.encodeProp(
                        com.frederic22.hyperextreme.spatial.SpatialCrop.read(this, it),
                    )
                }.orEmpty(),
                prefs.spatialPanDeg,
                prefs.spatialEdgeFusion,
                prefs.spatialIosMode,
            )
            // 「光栅壁纸」同理：属性不持久化，重启后靠这里补回。
            //
            // ⚠️ **服务模式必须推 false**（2026-11-04）：那条链由系统壁纸页驱动，
            // 属性一亮 hook 链也会去挂 leash ⇒ 同一张图被画两遍（错位 + 掉帧）。
            // `rasterActiveId` 在服务模式下只是 UI 指针，不能当作"要渲染"的判据。
            val rasterLsposed = prefs.rasterMountMode == MaskPrefs.RASTER_MOUNT_LSPOSED
            val rasterId = prefs.rasterActiveId
            // 「左右镜像展示」是**组级**属性（meta.json）⇒ 补推时必须回读当前这一组，
            // 不能用某个全局默认值，否则重启后归位点从「中点」跳回「第一张」。
            val rasterMirror = rasterId.takeIf { it.isNotEmpty() }
                ?.let { id ->
                    com.frederic22.hyperextreme.data.RasterStore
                        .load(File(com.frederic22.hyperextreme.data.RasterStore.root(this), id))
                        ?.mirror
                } ?: true
            RasterFlag.push(
                rasterLsposed && rasterId.isNotEmpty(),
                rasterId.takeIf { it.isNotEmpty() },
                prefs.rasterScope,
                prefs.rasterLockDepth,
                prefs.rasterMaxAngle,
                prefs.rasterTransition,
                prefs.rasterSettle,
                rasterMirror,
            )
            // 「LOGO 调整」（2026-12-02）：两个开关 + 五个 dimen 一起补推。
            // settings / updater 进程里的 hook 只认属性（读不到模块私有 prefs），
            // `debug.*` 不持久化 ⇒ 每次启动都要补回，否则重开机后换过的 logo 会打回原版。
            LogoFlag.push(prefs.logoSettingsOn, prefs.logoUpdaterOn, prefs.logoDimen)
            // 「AOD 壁纸模糊」（2026-12-06）：同样是 `debug.*` 属性、不持久化，
            // 重启后靠这里补回，否则 SystemUI 侧的 hook 读不到值 ⇒ AOD 不会模糊。
            AodEffectFlag.push(prefs.aodEffectOn)
            // 开关开着但图可能失效（重装/换图）——启动时再推一次给 miwallpaper。
            if (prefs.parallaxCoverDesktop) {
                Thread { runCatching { ParallaxFeed.push(this) } }.apply { isDaemon = true }.start()
            }
            // 「Alive 壁纸」同理：属性不持久化，重启后靠这里补回。
            // Alive 只有 LSPosed 一条链（AOD 动画必须挂在 SystemUI 的 leash 上），
            // 所以判据就是 activeId 非空。
            // `depth` 也要一起补 —— SystemUI 靠它决定 `keyguard_foreground_layer`
            // 是「保留并换系统主体」还是「整层压掉」（2026-11-08）。
            // **AOD 总开关关着 ⇒ Alive 壁纸必须自动关闭**（2026-11-10 用户要求）。
            // 放在补推之前：先清 prefs，下面 `AliveFlag.push` 拿到的就是关闭态，
            // SystemUI 那边不会再被拉起来。
            // 静默（toast = null）：冷启动时不该弹提示，用户点进页面就能看到「未启用」。
            if (prefs.aliveActiveId.isNotEmpty() && !AodState.enabled(this)) {
                runCatching { AliveControl.disable(this, null) }
            }
            val aliveId = prefs.aliveActiveId
            val aliveItem = aliveId.takeIf { it.isNotEmpty() }
                ?.let { com.frederic22.hyperextreme.data.AliveStore.load(File(filesDir, "alive/$it")) }
            AliveFlag.push(
                aliveId.isNotEmpty(),
                aliveId.takeIf { it.isNotEmpty() },
                MaskPrefs.SPATIAL_SCOPE_GLOBAL,
                // 开关关掉时即使有主体也不保留景深层（与页面「应用」同一判据）
                depth = prefs.aliveLockDepth &&
                    (aliveItem?.lockSubject != null || aliveItem?.lockMask != null),
                style = aliveItem?.style ?: com.frederic22.hyperextreme.data.AliveStore.STYLE_QIHANG,
                ver = aliveItem?.imageVer.orEmpty(),
            )
            // 「非全屏 AOD 连续过渡」（2026-12-07）：同样是 debug.* 属性、不持久化，
            // 重启后靠这里补回；SystemUI 侧 AliveDesktopAod 读它决定要不要覆写系统灭屏路径。
            AliveFlag.pushDeskAod(prefs.aliveDeskAodOn)
            // AOD 在「运行中被关掉」：App 进程活着时这里能立刻响应；
            // 进程不在时由 SystemUI 侧的 ALIVE 轮询兜底（先停渲染，下次进 App 由上面的自检收敛）。
            aodObserver = AodState.observe(this) { on ->
                if (!on) {
                    runCatching {
                        if (MaskPrefs(this).aliveActiveId.isNotEmpty()) {
                            AliveControl.disable(this, "息屏显示已关闭，Alive壁纸已自动关闭")
                        }
                    }
                }
            }

            // 「使用自定义背景」（**设置页测试卡**里的旧开关，与 2026-11-25 主页背景无关）
            // 2026-11-07 整链删除 —— 老版本留下的
            // `filesDir/navbg/` 缓存目录顺手清一次（只删这一个固定目录，不做任何递归扫描）。
            runCatching { File(filesDir, "navbg").deleteRecursively() }
            val cleared = MaskStore.clearCandidates(this)
            // 「视差壁纸效果」的背景候选：**开启中（生效中）必须保留** ——
            // SystemUI 重启后要靠它重新显示、二级页的预览也要显示；
            // 未开启时按普通候选语义随启动清空（用户定的"回到软件重启候选清空"）。
            if (!prefs.parallaxBgActive && MaskStore.parallaxExists(this)) MaskStore.clearParallax(this)
            // ⚠️ 「空间壁纸的候选随启动清空」**已于 2026-11-04 移除**：
            // 二级页改成卡片式候选后，每张卡就是 `files/spatial/<key>/` 一个持久目录，
            // 不再是「一次性的选中状态」。旧逻辑在未生效时会删掉 `spatialSourceKey` 指向的
            // `source` 原图副本 —— 那会把一张正常候选变成"没有原图、不能重算"的残卡。
            // `spatialSourceKey` / `spatialLastKey` 两个键一并退役（字段保留，不再读写）。
        }
    }

    /**
     * 空间壁纸是否**正在生效** —— 两条链都算（2026-10-31）。
     *
     * * LSPosed 链：`spatialActive`（渲染器由 SystemUI 侧属性驱动）；
     * * 系统壁纸服务链：`WallpaperManager.getWallpaperInfo()` 是不是我们 ——
     *   这条链**不写** `spatialActive`，只写 `SpatialServiceTarget`。
     *
     * 只在「挂载模式 = 服务」时才去查系统（多一次 binder，没必要给 LSPosed 用户加）。
     * 判据与 `SpatialWallpaperPage.locked` 保持一致：**生效中就保留候选**。
     */
    private fun spatialRunning(prefs: MaskPrefs): Boolean =
        prefs.spatialActive ||
            (prefs.spatialMountMode == MaskPrefs.SPATIAL_MOUNT_SERVICE &&
                SpatialServiceMode.isRunning(this))

    companion object {
        /**
         * 进程创建时刻（`SystemClock.uptimeMillis()`）。
         *
         * 启动遮罩的「最短展示时长」以它为基准：`MainActivity` 在首帧前用
         * `processStartAt + LAUNCH_HOLD_MS` 决定还要不要继续压帧。取进程级时间戳而不是
         * Activity 自己的 onCreate，是因为要覆盖从点图标到 MainActivity 起来的那一段
         * （SplashActivity 的 ~100ms）—— 目标口径是「从点击到界面」的总时长。
         */
        @Volatile
        var processStartAt = 0L
            private set
    }
}
