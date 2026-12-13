package com.frederic22.hyperextreme.data

import android.content.Context
import android.content.SharedPreferences

/**
 * 模块设置的唯一来源。hook 侧不直接读这个类，而是通过 [MaskProvider] 的 `call("config")`
 * 拿到同一份数据的快照（跨进程读不了对方的 SharedPreferences）。
 *
 * 所有写入都用 `commit()`：必须保证用户点完开关、紧接着打开编辑器时数据已经落盘。
 */
class MaskPrefs(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /**
     * 任何设置一保存就发一条广播（2026-11-18）：hook 侧收到后只**这一次**去读 provider，
     * 其余时间用缓存 —— 否则锁屏/解锁路径上的每次求值都会 `call("config")`，
     * App 被系统回收后就会被重新拉起（真机实测：App 只处于 `prev`、provider 无连接）。
     */
    private val configWatcher = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null) return@OnSharedPreferenceChangeListener
        runCatching { appContext.sendBroadcast(android.content.Intent(ACTION_CONFIG_CHANGED)) }
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(configWatcher)
    }

    val revision: Long
        get() = prefs.getLong(KEY_REVISION, 0L)

    val verboseLog: Boolean
        get() = prefs.getBoolean(KEY_VERBOSE, false)

    /**
     * 解除「主体遮挡时间过多」判定（默认关）。
     *
     * **编辑器和锁屏是两套判定，都要覆盖**（2026-10-01 定案）：
     *
     * | 在哪 | 判定 | 我们怎么处理 |
     * | --- | --- | --- |
     * | 编辑器 `com.miui.aod:keyguardeditor` | `CalculateWorker`（率 0.2）+ 双时钟硬闸门 | hook `HierarchyImageAvoidController#onHierarchyEnableChange` 强制通过 |
     * | **锁屏 `com.android.systemui`** | `DepthAvoidEvaluator.IMAGE_THRESHOLD = Threshold(0.2)` | 把阈值本身抬到 **1.0**（构造函数 hook + 反射改现成对象），顺带在 `KeyguardDepthInteractor` 上补刀 |
     *
     * 只作用于**图像**景深：视频那一档是另一个 `Threshold` 实例（0.5），一概不动。
     */
    val depthOcclusionRemoved: Boolean
        get() = prefs.getBoolean(KEY_DEPTH_OCCLUSION, false)

    /**
     * 空间壁纸「缓存推理分辨率」（推理短边，像素），默认 [SPATIAL_SHORT_DEFAULT]。
     *
     * **只影响 `files/spatial/` 的深度图生成**，与视差链没有任何关系。
     * 合法档位见 `spatial/SpatialDepth.SHORT_SIDES`（768 / 896 / 1024）——
     * 数值越大深度图越细，但推理越慢（768 ≈ 5.3s，1024 ≈ 9.3s，10 秒是硬上限）。
     * 读到的值不在合法档位里时按默认值处理，避免旧数据把界面搞崩。
     */
    val spatialShortSide: Int
        get() = prefs.getInt(KEY_SPATIAL_SHORT_SIDE, SPATIAL_SHORT_DEFAULT)
            .takeIf { it in SPATIAL_SHORT_CHOICES } ?: SPATIAL_SHORT_DEFAULT

    fun setSpatialShortSide(value: Int) {
        prefs.edit().putInt(KEY_SPATIAL_SHORT_SIDE, value).commit()
    }

    /**
     * 空间壁纸「生效范围」，默认 [SPATIAL_SCOPE_LOCK]（锁屏）。
     *
     * | 值 | 含义 |
     * |---|---|
     * | 0 [SPATIAL_SCOPE_LOCK] | 锁屏 —— 挂 `getWallpaperByShowWhenLocked(0, true)` |
     * | 1 [SPATIAL_SCOPE_DESKTOP] | 桌面 —— 挂 `(0, false)`（2026-10-28 之前的唯一行为） |
     * | 2 [SPATIAL_SCOPE_GLOBAL] | 全局 —— 两条 leash 各挂一份，并启用无缝衔接 |
     *
     * **两条壁纸 leash 完全独立**（2026-10-28 真机探针：挂锁屏那条时锁屏可见、桌面不可见）。
     * 与视差的 `KEY_PARALLAX_COVER_DESKTOP` **完全独立**：两套开关各读各的。
     */
    val spatialScope: Int
        get() = prefs.getInt(KEY_SPATIAL_SCOPE, SPATIAL_SCOPE_LOCK)
            .takeIf { it in SPATIAL_SCOPE_CHOICES } ?: SPATIAL_SCOPE_LOCK

    fun setSpatialScope(value: Int) {
        prefs.edit().putInt(KEY_SPATIAL_SCOPE, value).commit()
    }

    /**
     * 光栅壁纸**当前使用中的组 id**；空串 = 还没应用任何一套。
     *
     * 组的内容不在这里（`files/raster/` 目录即真相），这里只留一个指针。
     * 渲染链接进来后，hook 侧透过 [MaskProvider] 的 `config` 快照也读它。
     */
    val rasterActiveId: String
        get() = prefs.getString(KEY_RASTER_ACTIVE, "").orEmpty()

    /** 写入当前使用的光栅组 id；传 null = 取消应用。 */
    fun setRasterActiveId(id: String?) = synchronized(HookWallpaperControl) {
        prefs.edit().apply {
            putString(KEY_RASTER_ACTIVE, id.orEmpty())
            advanceHookWallpaperGeneration(HookWallpaperControl.Chain.RASTER)
            recordDesktopWallpaperId(HookWallpaperControl.Chain.RASTER, id != null)
        }.commit()
    }

    internal fun hookWallpaperGeneration(chain: HookWallpaperControl.Chain): Long =
        prefs.getLong("hook_wallpaper_generation_${chain.name}", 0L)

    internal fun desktopWallpaperId(chain: HookWallpaperControl.Chain): Int =
        prefs.getInt("hook_desktop_wallpaper_id_${chain.name}", 0)

    internal fun setDesktopWallpaperId(chain: HookWallpaperControl.Chain, id: Int) {
        prefs.edit().putInt("hook_desktop_wallpaper_id_${chain.name}", id).commit()
    }

    private fun SharedPreferences.Editor.recordDesktopWallpaperId(chain: HookWallpaperControl.Chain, active: Boolean) {
        if (active) {
            putInt("hook_desktop_wallpaper_id_${chain.name}", WallpaperVersion.desktopWallpaperId(appContext))
        } else {
            remove("hook_desktop_wallpaper_id_${chain.name}")
        }
    }

    private fun android.content.SharedPreferences.Editor.advanceHookWallpaperGeneration(
        chain: HookWallpaperControl.Chain,
    ) {
        val next = maxOf(System.currentTimeMillis(), hookWallpaperGeneration(chain) + 1)
        putLong("hook_wallpaper_generation_${chain.name}", next)
    }

    /**
     * 光栅壁纸的**挂载模式**（0 = LSPosed / 1 = 系统壁纸服务）。
     *
     * 两种模式互斥：LSPosed 走 hook 链（属性 → SystemUI 里挂 leash），服务模式走
     * 自己的 [com.frederic22.hyperextreme.wallpaper.RasterWallpaperService]（免 root，
     * 由系统壁纸页决定生效范围）。运行中不允许切换。
     */
    val rasterMountMode: Int
        get() = prefs.getInt(KEY_RASTER_MOUNT_MODE, 0).coerceIn(0, 1)

    fun setRasterMountMode(value: Int) {
        prefs.edit().putInt(KEY_RASTER_MOUNT_MODE, value).commit()
    }

    /** 光栅壁纸生效范围（0 锁屏 / 1 桌面 / 2 全局）；**只对 LSPosed 模式有效**。 */
    val rasterScope: Int
        get() = prefs.getInt(KEY_RASTER_SCOPE, 0).takeIf { it in 0..2 } ?: 0

    fun setRasterScope(value: Int) {
        prefs.edit().putInt(KEY_RASTER_SCOPE, value).commit()
    }

    /** 光栅壁纸锁屏景深（默认关）；**只对 LSPosed 模式有效**。 */
    val rasterLockDepth: Boolean
        get() = prefs.getBoolean(KEY_RASTER_LOCK_DEPTH, false)

    fun setRasterLockDepth(value: Boolean) {
        prefs.edit().putBoolean(KEY_RASTER_LOCK_DEPTH, value).commit()
    }

    /**
     * **Alive 壁纸**锁屏景深（默认关）—— 照光栅同一语义（2026-11-08）。
     *
     * 开 = SystemUI 保留 `keyguard_foreground_layer`，把我们抠好的主体换上去；
     * 关 = 整层压掉（旧壁纸的人像不能浮在新图上）。
     * Alive 只有 LSPosed 一条链，所以没有"挂载模式"限制。
     */
    val aliveLockDepth: Boolean
        get() = prefs.getBoolean(KEY_ALIVE_LOCK_DEPTH, false)

    fun setAliveLockDepth(value: Boolean) {
        prefs.edit().putBoolean(KEY_ALIVE_LOCK_DEPTH, value).commit()
    }

    /**
     * 「非全屏 AOD 连续过渡」（2026-12-07，**默认开**）。
     *
     * 开 = 桌面按电源键时让系统直接走 AOD 联动动画（跳过 ~720ms 纯黑渐隐）；
     * 关 = 系统原版行为。消费方在 SystemUI 的 `AliveDesktopAod`（属性 [AliveFlag.PROP_DESK_AOD]）。
     */
    val aliveDeskAodOn: Boolean
        get() = prefs.getBoolean(KEY_ALIVE_DESK_AOD, true)

    fun setAliveDeskAodOn(value: Boolean) {
        prefs.edit().putBoolean(KEY_ALIVE_DESK_AOD, value).commit()
    }

    /**
     * 光栅壁纸的**最大幅度角度**（度，15..60，默认 25）—— 2026-11-04 用户要求。
     *
     * 语义：从第一张擦到最后一张需要的**横向转角**。值越大越"钝"（要转更多才换一张）。
     * 2026-11-13 上限 45 → 60：单组上限升到 16 张，整段口径下每张 60/15 = 4°，
     * 与原来 4 张（25/3 ≈ 8.3°）同一量级的手感。
     *
     * 默认 25 就是 `RasterGlCore.PAN_MAX_RAD` 的值 —— 加这个选项之前的唯一行为。
     * 与视差页的「最大幅度角度」（`PARALLAX_GYRO_DEG_*`）**默认值 / 步进相同、量程不同**
     * （视差仍是 15~45）：两条链存的是两个独立的值，耦合在一起会互相改。
     *
     * 生效时机与「生效范围」一致：生效中改只写 prefs，下一次「应用 / 跳转系统页」才下发。
     */
    val rasterMaxAngle: Int
        get() = prefs.getInt(KEY_RASTER_MAX_ANGLE, RASTER_ANGLE_DEFAULT)
            .coerceIn(RASTER_ANGLE_MIN, RASTER_ANGLE_MAX)

    fun setRasterMaxAngle(value: Int) {
        prefs.edit().putInt(KEY_RASTER_MAX_ANGLE, value.coerceIn(RASTER_ANGLE_MIN, RASTER_ANGLE_MAX))
            .commit()
    }

    /**
     * 光栅壁纸「过渡效果」：擦除带里要不要叠一层玻璃。
     *
     * | 值 | 含义 |
     * |---|---|
     * | 0 [RASTER_TRANSITION_DEFAULT] | 默认：纯擦除（对应 vivo 的 d2） |
     * | 1 [RASTER_TRANSITION_STRIPE] | 条纹玻璃：一维余弦法线 + 折射 + 色散 + 弱阴影（d1） |
     * | 2 [RASTER_TRANSITION_FROST] | 磨砂玻璃：二维噪声法线 + 折射，无阴影（d3） |
     * | 3 [RASTER_TRANSITION_TWIST] | 条纹玻璃（扭曲变形）：强法线 + 强折射 + 强阴影 + 漫反射 |
     * | 4 [RASTER_TRANSITION_FINE] | **细线玻璃**：d4 的真实贴图波形 —— 一个周期里只有一对紧挨的细纹，其余是长平缓区 |
     *
     * ⚠️ 3 和 4 **参数完全相同**（vivo `Draw4Configure` 那一组：bump 10 / refract 0.25 / shadow 0.5），
     * 区别只在高度场：3 是等宽余弦，4 是 d4 贴图实测的「两段抛物线 + 谷底尖峰」。
     * 所以视觉上 3 是「均匀条纹被强折射掰弯」，4 是「长短短长交替」。
     *
     * 只在**擦除带内**生效（vivo 口径），不是 MIUI moru 那种全屏条纹玻璃（见《99》§99.11）。
     * 2026-11-07 起是**纯渲染参数**：生效中改立即热更新并硬切归位一次，不再等下一次应用。
     */
    val rasterTransition: Int
        get() = prefs.getInt(KEY_RASTER_TRANSITION, RASTER_TRANSITION_DEFAULT)
            .coerceIn(0, RASTER_TRANSITION_MAX)

    fun setRasterTransition(value: Int) {
        prefs.edit().putInt(KEY_RASTER_TRANSITION, value.coerceIn(0, RASTER_TRANSITION_MAX)).commit()
    }

    /**
     * 「停顿时就近归位」（默认**开**）—— 2026-11-04 用户要求。
     *
     * 开 = 现有行为：静止 `SNAP_DELAY_MS` 后，若停在两张之间（擦了一半），就近补完这一擦
     * （过半擦到下一张，不到一半退回上一张）。
     *
     * 关 = **停在一半不动**：两张图的过渡态就保持在那儿，用户可以自己决定停在哪。
     * 两种挂载模式都有效（服务版从 `RasterServiceTarget` 的 `settle` 读）。
     */
    val rasterSettle: Boolean
        get() = prefs.getBoolean(KEY_RASTER_SETTLE, true)

    fun setRasterSettle(value: Boolean) {
        prefs.edit().putBoolean(KEY_RASTER_SETTLE, value).commit()
    }

    /**
     * **光栅壁纸的「壁纸基准」**（2026-11-05 加）。
     *
     * 用途与 [spatialWallpaperFp] 完全同构：aod 侧的换壁纸检测拿它当基准，
     * 判据一变就自动关闭光栅壁纸（**没有开关，无条件关**）。
     *
     * * 写入时机：点「应用」成功时记一次；
     * * 清空时机：手动 / 自动关闭时；
     * * 空 / `FINGERPRINT_WEAK` ⇒ hook 侧**惰性补记、不动作**（老版本升上来的升级保护）。
     */
    val rasterWallpaperFp: String
        get() = prefs.getString(KEY_RASTER_FP, "").orEmpty()

    fun setRasterWallpaperFp(value: String) {
        if (value == rasterWallpaperFp) return
        prefs.edit().putString(KEY_RASTER_FP, value).commit()
    }

    /**
     * 「切到系统壁纸服务模式」的功能提醒**是否已被用户勾掉**（默认 false）。
     *
     * ⚠️ 与 [spatialMountWarned] **完全独立**：两套壁纸各有各的提示。用户在空间壁纸那边
     * 勾了"以后不再弹"，不代表他看过光栅这边的说明 —— 共用一个值会让后者静默错过。
     */
    val rasterMountWarned: Boolean
        get() = prefs.getBoolean(KEY_RASTER_MOUNT_WARNED, false)

    fun setRasterMountWarned(value: Boolean) {
        prefs.edit().putBoolean(KEY_RASTER_MOUNT_WARNED, value).commit()
    }

    /**
     * 空间壁纸「**空间壁纸锁屏景深**」（默认关，2026-10-29 用户要求）。
     *
     * 开 = 主体层额外画进 SystemUI 窗口的 `keyguard_foreground_layer`，压在锁屏时钟**之上**
     * ⇒ 时钟被主体遮挡，出现"主体在时钟之前"的景深感。
     *
     * **关 = 渲染逻辑与加这个开关之前逐字一致**（单 SC 画背景 + 主体，
     * `SpatialForegroundHider` 照旧把整层压 INVISIBLE）—— 这条是用户明确定下的，
     * 也是所有后续改动的回退闸。
     *
     * 生效时机与 [spatialScope] **完全一致**：生效中改只写 prefs，下一次「立即替换 /
     * 关闭替换」时随 `SpatialFlag.push` 一起下发 —— 不在渲染中途拆挂载点。
     */
    val spatialLockDepth: Boolean
        get() = prefs.getBoolean(KEY_SPATIAL_LOCK_DEPTH, false)

    fun setSpatialLockDepth(value: Boolean) {
        prefs.edit().putBoolean(KEY_SPATIAL_LOCK_DEPTH, value).commit()
    }

    /**
     * 「本模块未激活」弹窗的「以后不再弹出该弹窗」。
     *
     * `true` = 用户勾选并点过「忽略」⇒ 之后启动体检不再弹这个窗。
     * 没有恢复入口（用户明确定过：他自己勾的）。
     */
    val activationWarnDismissed: Boolean
        get() = prefs.getBoolean(KEY_ACTIVATION_WARN_DISMISSED, false)

    fun setActivationWarnDismissed(value: Boolean) {
        prefs.edit().putBoolean(KEY_ACTIVATION_WARN_DISMISSED, value).commit()
    }

    /**
     * 空间壁纸的**挂载模式**（2026-10-30）：0 = LSPosed（默认），1 = 系统壁纸服务（免 root）。
     *
     * 两种模式**互斥**：同一个时刻只有一条链能渲染。切换由 UI 把关 —— 当前模式还在运行
     * （LSPosed 的 `active=1`，或系统壁纸就是我们）时，下拉不可选，必须先关掉。
     *
     * ⚠️ [spatialScope] / [spatialLockDepth] **与本字段完全独立**：切模式不回写、不重置，
     * 切回 LSPosed 时原来的值还在（用户 2026-10-30 明确要求"值我们仍然保留"）。
     */
    val spatialMountMode: Int
        get() = prefs.getInt(KEY_SPATIAL_MOUNT_MODE, SPATIAL_MOUNT_LSPOSED)
            .takeIf { it in SPATIAL_MOUNT_CHOICES } ?: SPATIAL_MOUNT_LSPOSED

    fun setSpatialMountMode(value: Int) {
        prefs.edit().putInt(KEY_SPATIAL_MOUNT_MODE, value).commit()
    }

    /**
     * 「功能提醒」弹窗的「以后不再弹出该弹窗」。
     *
     * `true` = 用户勾选并确认过 ⇒ 之后再切"系统壁纸服务"直接生效、不再弹窗。
     * 没有"恢复弹窗"的入口（用户 2026-10-30 明确：他自己勾的，就这样）。
     */
    val spatialMountWarned: Boolean
        get() = prefs.getBoolean(KEY_SPATIAL_MOUNT_WARNED, false)

    fun setSpatialMountWarned(value: Boolean) {
        prefs.edit().putBoolean(KEY_SPATIAL_MOUNT_WARNED, value).commit()
    }

    /**
     * 空间壁纸是否生效（SystemUI 侧轮询这个开关来起/停 GL 渲染器）。
     *
     * 与视差的 `parallax_enabled` **完全独立**：两条链各读各的键、各跑各的渲染。
     */
    val spatialActive: Boolean
        get() = prefs.getBoolean(KEY_SPATIAL_ACTIVE, false)

    /** 当前生效的图层缓存键（= 图片 sha256 前 16 位，SystemUI 用它拼 provider uri）。 */
    val spatialKey: String
        get() = prefs.getString(KEY_SPATIAL_KEY, "").orEmpty()

    /** 生效 / 关闭。传 [key] 为 null 表示关闭。 */
    fun setSpatialActive(key: String?) = synchronized(HookWallpaperControl) {
        prefs.edit().apply {
            putBoolean(KEY_SPATIAL_ACTIVE, key != null)
            putString(KEY_SPATIAL_KEY, key.orEmpty())
            advanceHookWallpaperGeneration(HookWallpaperControl.Chain.SPATIAL)
            recordDesktopWallpaperId(HookWallpaperControl.Chain.SPATIAL, key != null)
        }.commit()
    }

    /**
     * 上一次「应用」时记下的 **key 与 crop.json 的 mtime**（2026-11-05）。
     *
     * 用途：判断「同一张图、但显示区域被改过」—— 这种情况必须让 SystemUI 重建渲染器
     * （crop 是启动时读一次的，同 key 的推送会被轮询层直接跳过）。
     * 两个值要一起看：换了 key 的场景本来就会重建，不需要这条兜底。
     */
    val spatialAppliedCropKey: String
        get() = prefs.getString(KEY_SPATIAL_APPLIED_CROP_KEY, "").orEmpty()

    val spatialAppliedCropStamp: Long
        get() = prefs.getLong(KEY_SPATIAL_APPLIED_CROP_STAMP, 0L)

    fun setSpatialAppliedCrop(key: String, stamp: Long) {
        prefs.edit().apply {
            putString(KEY_SPATIAL_APPLIED_CROP_KEY, key)
            putLong(KEY_SPATIAL_APPLIED_CROP_STAMP, stamp)
        }.commit()
    }

    /**
     * 候选图的**排列顺序**（2026-11-04，二级页改卡片式后引入）。
     *
     * 候选本身来自 `files/spatial/<key>/` 的目录扫描，顺序不能靠文件系统（不稳定）。
     * 这里只存 key 的先后（逗号分隔的 16 位 hex）；不在列表里的目录按 mtime 追加到末尾。
     * 新导入的图**追加到最前**（用户 2026-11-04：新建卡点出来的图直接是最新那张）。
     */
    val spatialCandidateOrder: List<String>
        get() = prefs.getString(KEY_SPATIAL_CANDIDATE_ORDER, "").orEmpty()
            .split(',')
            .filter { it.length == 16 }

    fun setSpatialCandidateOrder(keys: List<String>) {
        prefs.edit()
            .putString(KEY_SPATIAL_CANDIDATE_ORDER, keys.filter { it.length == 16 }.joinToString(","))
            .commit()
    }

    /**
     * 光栅壁纸组的**显示顺序**（2026-11-05）。
     *
     * 以前「正在应用的组置顶」只是加载时的内存排序（`sortedByDescending { id == active }`）
     * ⇒ 一关应用顺序就跳回创建时间序，卡片"跑回原位"。
     * 改成持久化：应用 / 新建时把 id 写到最前，**关闭不动它**。
     * 不在列表里的组（老数据 / 手动拷进来的目录）按创建时间倒序追加到末尾。
     */
    val rasterGroupOrder: List<String>
        get() = prefs.getString(KEY_RASTER_GROUP_ORDER, "").orEmpty()
            .split(',')
            .filter { it.isNotEmpty() }

    fun setRasterGroupOrder(ids: List<String>) {
        prefs.edit()
            .putString(KEY_RASTER_GROUP_ORDER, ids.filter { it.isNotEmpty() }.joinToString(","))
            .commit()
    }

    // ───────────────────────────── Alive 壁纸（2026-11-07）─────────────────────────────

    /**
     * Alive 壁纸**当前使用中的卡 id**；空串 = 还没应用。
     *
     * 卡的内容不在这里（`files/alive/<id>/` 目录即真相，见 [AliveStore]），这里只留指针。
     * Alive **只有 LSPosed 一种挂载方式**（要 AOD 动画，系统壁纸服务那条路做不了），
     * 所以没有挂载模式 / 生效范围两项。
     */
    val aliveActiveId: String
        get() = prefs.getString(KEY_ALIVE_ACTIVE, "").orEmpty()

    fun setAliveActiveId(id: String?) = synchronized(HookWallpaperControl) {
        prefs.edit().apply {
            putString(KEY_ALIVE_ACTIVE, id.orEmpty())
            advanceHookWallpaperGeneration(HookWallpaperControl.Chain.ALIVE)
            recordDesktopWallpaperId(HookWallpaperControl.Chain.ALIVE, id != null)
        }.commit()
    }

    /** Alive 卡的显示顺序（逗号分隔的 id）；应用 / 新建置顶后持久化。 */
    val aliveGroupOrder: List<String>
        get() = prefs.getString(KEY_ALIVE_GROUP_ORDER, "").orEmpty()
            .split(',')
            .filter { it.isNotEmpty() }

    fun setAliveGroupOrder(ids: List<String>) {
        prefs.edit()
            .putString(KEY_ALIVE_GROUP_ORDER, ids.filter { it.isNotEmpty() }.joinToString(","))
            .commit()
    }

    /**
     * Alive 壁纸的**壁纸基准**（换壁纸自动关闭用）。
     *
     * 与光栅 [KEY_RASTER_FP] 同构：aod 侧的换壁纸检测拿它当比对值，判据一变就自动关闭。
     */
    val aliveWallpaperFp: String
        get() = prefs.getString(KEY_ALIVE_FP, "").orEmpty()

    fun setAliveWallpaperFp(value: String) {
        if (value == aliveWallpaperFp) return
        prefs.edit().putString(KEY_ALIVE_FP, value).commit()
    }

    /**
     * hook 现在是否还在保护这份注入。
     *
     * 和"有没有注入过"是两件事：注入完成后保护会在一段时间/某个事件后**结束**，
     * 但系统里的文件仍然是替换后的内容，界面还要能显示"已注入"。
     *
     * 老版本升上来时没有这个键 —— 那时"有指纹就等于在保护"，所以按指纹推断，行为不变。
     */
    val protecting: Boolean
        get() = if (prefs.contains(KEY_PROTECTING)) {
            prefs.getBoolean(KEY_PROTECTING, false)
        } else {
            injectedWallpaperMd5.isNotEmpty()
        }

    /**
     * 「替换后自动灭亮屏一次」（替换行为里的开关，**默认关**）。
     *
     * 2026-10-04：注入改成 hook 之后不再依赖灭亮屏（刷新由切 `wallpaper_effect_type_2` 完成），
     * 所以灭亮屏从"固定行为"变成**可选**，配套的「屏幕灭亮提醒」确认弹窗也一并删了。
     */
    val autoScreenFlash: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SCREEN_FLASH, false)

    /**
     * 长按锁屏浮出的「自定义锁屏」按钮，是否要抬到通知 / 播放类控件**之上**（默认开）。
     *
     * 打开后 `com.android.systemui` 侧会在长按菜单出现期间把按钮所在的视图链抬高
     * （见 `hook/LockScreenButton`）；关掉就完全不动 SystemUI。
     * 2026-10-11 起**不再是唯一**作用到 SystemUI 的开关：「强制锁屏元素深浅模式」一族也在
     * SystemUI 侧消费（见 [forceToneMode]）。这个开关本身仍 **默认关**（用户要求）。
     */
    val lockScreenButtonOnTop: Boolean
        get() = prefs.getBoolean(KEY_LOCKSCREEN_BUTTON_TOP, false)

    fun setLockScreenButtonOnTop(value: Boolean) {
        prefs.edit().putBoolean(KEY_LOCKSCREEN_BUTTON_TOP, value).commit()
    }

    // ─────────────────────── AOD 壁纸模糊（2026-12-06） ───────────────────────

    /**
     * 「AOD 壁纸模糊」主开关，**默认关**。
     *
     * 打开后由 `com.android.systemui` 侧（`hook/AodBlur`）消费：AOD 进出时给
     * `NotificationShadeWindowView` 的 `ViewRootImpl` 下 `BlurUtils.applyBlur(...)`
     * —— 窗口级背后模糊，AOD 时壁纸（含模块空间/光栅/Alive 的层）一起被糊，锁屏时恢复正常。
     *
     * 跨进程走 [AodEffectFlag]（只传开关，不含效果档位）。
     */
    val aodEffectOn: Boolean
        get() = prefs.getBoolean(KEY_AOD_EFFECT_ON, false)

    fun setAodEffectOn(value: Boolean) {
        prefs.edit().putBoolean(KEY_AOD_EFFECT_ON, value).commit()
    }

    // ─────────────────────── LOGO 调整（2026-12-02） ───────────────────────

    /**
     * 「我的设置页」logo 替换开关，**默认关**。
     *
     * 开启后由 `com.android.settings` 进程里的 `LogoHook` 消费：换掉
     * `MiuiVersionCard#mIconImageView` 的背景，并按 [logoDimen] 改四个 LayoutParams。
     */
    val logoSettingsOn: Boolean
        get() = prefs.getBoolean(KEY_LOGO_SETTINGS_ON, false)

    fun setLogoSettingsOn(value: Boolean) {
        prefs.edit().putBoolean(KEY_LOGO_SETTINGS_ON, value).commit()
    }

    /** 「系统更新页」logo 替换开关，**默认关**（只在 `com.android.updater` 生效）。 */
    val logoUpdaterOn: Boolean
        get() = prefs.getBoolean(KEY_LOGO_UPDATER_ON, false)

    fun setLogoUpdaterOn(value: Boolean) {
        prefs.edit().putBoolean(KEY_LOGO_UPDATER_ON, value).commit()
    }

    /**
     * 三个布局参数：**缩放 / 上边距 / 按钮下边距**（2026-12-02 第三版，区域高度已砍）。
     *
     * 兼容前两版：
     * * 4 个（缩放,上边距,区域高,按钮底）⇒ 丢掉区域高；
     * * 5 个（宽,高,上边距,区域高,按钮底）⇒ 宽 ÷ 280 折成系数。
     *
     * 存成一个字符串而不是多个键：渲染侧读的是**系统属性**（`LogoFlag`），
     * 一次 setprop 推一组，多个键会拆成多次写入、出现半新半旧。
     */
    val logoDimen: FloatArray
        get() {
            val raw = prefs.getString(KEY_LOGO_DIMEN, null) ?: return LogoStore.DEFAULT_DIMEN
            val parts = raw.split(',')
            val nums = FloatArray(parts.size)
            for (i in parts.indices) {
                nums[i] = parts[i].trim().toFloatOrNull() ?: return LogoStore.DEFAULT_DIMEN
            }
            return when (parts.size) {
                3 -> nums
                4 -> floatArrayOf(nums[0], nums[1], nums[3])
                5 -> floatArrayOf(nums[0] / LogoStore.BASE_WIDTH_DP, nums[2], nums[4])
                else -> LogoStore.DEFAULT_DIMEN
            }
        }

    fun setLogoDimen(values: FloatArray) {
        if (values.size != 3) return
        prefs.edit().putString(KEY_LOGO_DIMEN, values.joinToString(",") { fmt(it) }).commit()
    }

    /** 显示 / 存盘统一两位小数（去掉浮点尾巴）。 */
    private fun fmt(v: Float): String = String.format(java.util.Locale.US, "%.2f", v)

    /**
     * 「强制锁屏元素深浅模式」主开关（2026-10-11 加，**默认关**）。
     *
     * 打开后，下面 6 个锁屏元素的「深浅档」不再看系统判定，而是由各自的 `forceTone*` 值决定：
     * 0 = 保持系统判定、1 = 强制浅色、2 = 强制深色（`FORCE_TONE_*`）。
     * 消费方是 `com.android.systemui` 进程里的深浅注入（hook），读取走 `MaskProvider.call("config")`。
     */
    val forceToneMode: Boolean
        get() = prefs.getBoolean(KEY_FORCE_TONE_MODE, false)

    fun setForceToneMode(value: Boolean) {
        prefs.edit().putBoolean(KEY_FORCE_TONE_MODE, value).commit()
    }

    private fun forceToneOf(key: String) = prefs.getInt(key, FORCE_TONE_FOLLOW)

    private fun setForceToneOf(key: String, value: Int) {
        prefs.edit().putInt(key, value).commit()
    }

    /** 「状态栏」。 */
    val forceToneStatusBar: Int
        get() = forceToneOf(KEY_FORCE_TONE_STATUS_BAR)

    fun setForceToneStatusBar(value: Int) = setForceToneOf(KEY_FORCE_TONE_STATUS_BAR, value)

    /** 「时间与锁屏内容」—— 两者在系统里共享同一个时钟级判定，故合成一项（2026-10-11 用户定）。 */
    val forceToneClock: Int
        get() = forceToneOf(KEY_FORCE_TONE_CLOCK)

    fun setForceToneClock(value: Int) = setForceToneOf(KEY_FORCE_TONE_CLOCK, value)

    /** 「快捷方式图标」。 */
    val forceToneShortcut: Int
        get() = forceToneOf(KEY_FORCE_TONE_SHORTCUT)

    fun setForceToneShortcut(value: Int) = setForceToneOf(KEY_FORCE_TONE_SHORTCUT, value)

    /** 「指纹图标」。 */
    val forceToneFingerprint: Int
        get() = forceToneOf(KEY_FORCE_TONE_FINGERPRINT)

    fun setForceToneFingerprint(value: Int) = setForceToneOf(KEY_FORCE_TONE_FINGERPRINT, value)

    /** 「底部提示文字」。 */
    val forceToneBottomHint: Int
        get() = forceToneOf(KEY_FORCE_TONE_BOTTOM_HINT)

    fun setForceToneBottomHint(value: Int) = setForceToneOf(KEY_FORCE_TONE_BOTTOM_HINT, value)

    /** 「锁屏签名/杂志文字」。 */
    val forceToneSignature: Int
        get() = forceToneOf(KEY_FORCE_TONE_SIGNATURE)

    fun setForceToneSignature(value: Int) = setForceToneOf(KEY_FORCE_TONE_SIGNATURE, value)

    /**
     * 记录下来的 root 可用性：null = 还没测过。
     *
     * 只在两个时机更新：用户点主页的「刷新 Root」，或者「立即替换」跑完发现 su 用不了。
     * 不主动定时探测 —— 主页提示和按钮都只看这个记录值。
     */
    val rootAvailable: Boolean?
        get() = if (prefs.contains(KEY_ROOT_AVAILABLE)) {
            prefs.getBoolean(KEY_ROOT_AVAILABLE, false)
        } else {
            null
        }

    fun setRootAvailable(value: Boolean) {
        prefs.edit().putBoolean(KEY_ROOT_AVAILABLE, value).commit()
    }

    val themeMode: String
        get() = prefs.getString(KEY_THEME_MODE, THEME_SYSTEM) ?: THEME_SYSTEM

    /**
     * 「设置 → 外观 → Monet颜色」开关（2026-11-07 加，默认关）。
     *
     * 打开后主题配色改成**系统的 Monet 动态色**（miuix 的 `platformDynamicColors`，
     * 读 `android.R.color.system_accent*` / `system_neutral*` 再按 miuix 的调色板重算），
     * 随壁纸取色变化；关掉回 miuix 自带配色。**纯界面选项**，不碰任何 hook / 渲染逻辑。
     */
    val monetColor: Boolean
        get() = prefs.getBoolean(KEY_MONET_COLOR, false)

    /**
     * 「隐藏主页激活卡片」（2026-11-25 用户要求，**默认关**）。
     *
     * 只在**模块已激活**时生效（未激活时那张卡是"为什么没生效"的唯一提示，不能藏）。
     * 打开后主页不画状态卡，下方那条渐变模糊的满强度终点也随之下移
     * 「激活卡高 + 一个卡片间距」（见 `HomeTab` 的 `HomeStatusCardBlockHeight`）。纯界面选项。
     */
    val hideHomeStatusCard: Boolean
        get() = prefs.getBoolean(KEY_HIDE_HOME_STATUS_CARD, false)

    val keepHomeDark: Boolean
        get() = prefs.getBoolean(KEY_KEEP_HOME_DARK, false)

    /**
     * 「主页背景同步应用状态」（2026-11-25 用户要求，**默认开**）。
     *
     * 开着时主页壁纸换成**正在应用**那条链的卡片封面（空间 / 光栅 / Alive，见 [HomeCover]）；
     * 没在跑、视差、封面读不出来都回退内置的 `home_sample`。纯界面选项，不碰渲染。
     */
    val homeBgFollowApp: Boolean
        get() = prefs.getBoolean(KEY_HOME_BG_FOLLOW_APP, true)

    /**
     * 「图片选择调用方式」（2026-11-26）：0 = 系统相册组件（默认）/ 1 = 系统文件管理组件。
     *
     * 背景见 [com.frederic22.hyperextreme.ui.ImagePick]：HyperOS 4 的部分机器上
     * `ACTION_PICK_IMAGES` 不回结果，[com.frederic22.hyperextreme.ui.ImagePick.consume] 会自动
     * 把它改成 1（= 等效用户手动改）。
     */
    val imagePickMode: Int
        get() = prefs.getInt(KEY_IMAGE_PICK_MODE, IMAGE_PICK_PHOTO).coerceIn(0, 1)

    /**
     * 「视频预览时静音」（2026-11-29，**默认开**）。
     *
     * 只作用于视频裁剪页（`VideoTrimActivity`）的预览 `MediaPlayer` —— 光栅壁纸本身
     * 永远是无声的（`RasterStore.cutToMp4` 只留视频轨，音频在导入时就丢掉了）。
     * 默认开是因为突然从手机里冒出一段声音会吓到人（用户 2026-11-29 原话）。
     */
    val videoPreviewMuted: Boolean
        get() = prefs.getBoolean(KEY_VIDEO_PREVIEW_MUTED, true)

    /**
     * 「自定义主页背景」的版本戳（2026-11-25，**0 = 没选**）。
     *
     * 图本身在 [HomeBg.customFile]；这里只存「选/没选 + 什么时候选的」，
     * 用来驱动设置页那两行的显隐、以及主页重新解码。
     */
    val homeBgCustom: Long
        get() = prefs.getLong(KEY_HOME_BG_CUSTOM, 0L)

    /**
     * 「自动检测更新」（2026-11-16，**默认关**）。
     *
     * 开着时：**每天（北京时间）首次进入模块**会去 Gitee 拉一次 `config.json`，
     * 一天最多一次请求（日期闸门见 [updateLastAutoDate]，逻辑在 `MaskUiState.autoCheckUpdateOnce`）。
     * 关着时「立即检测更新」仍然可用 —— 那是一次性动作，不受本开关影响。
     */
    val autoUpdateCheck: Boolean
        get() = prefs.getBoolean(KEY_AUTO_UPDATE_CHECK, false)

    /**
     * 「自动检测」最后执行那天的日期（北京时间 `yyyy-MM-dd`，空 = 从没查过）。
     *
     * ⚠️ 必须落 prefs：v1040005 用的是进程内布尔，进程一重启就归零 ⇒ 一天开 10 次查 10 次。
     */
    val updateLastAutoDate: String
        get() = prefs.getString(KEY_UPDATE_LAST_AUTO, "") ?: ""

    /**
     * 上次已处理「模块更新」的 versionCode（**0 = 从未处理过**）。
     *
     * 用途：App 启动时与 `PackageManager.longVersionCode` 比对，不同就停用正在生效的壁纸
     * （见 `MaskUiState.resetWallpapersIfUpdated`）。0 也视为「需要处理一次」——
     * 全新安装没有 active 壁纸，`*Control.disable` 内部会早退，不会误弹。
     */
    val lastInstalledCode: Long
        get() = prefs.getLong(KEY_LAST_INSTALLED_CODE, 0L)

    fun setLastInstalledCode(value: Long) {
        prefs.edit().putLong(KEY_LAST_INSTALLED_CODE, value).commit()
    }

    // ---------------------------------------------------------------- 视差壁纸效果（2026-10-12 加）

    /**
     * 「视差壁纸效果」是否开启（= 自定义背景层在锁屏上生效中，**默认关**）。
     *
     * 这是**权威状态**：App 侧决定按钮显示「立即替换」还是「关闭替换」，
     * SystemUI 侧（`hook/ParallaxBg`）自愈时按它决定"插不插背景层"。
     * 所以任何一侧改状态都必须先写它、再发信号（广播只是触发，内容以它为准）。
     *
     * 与"候选图还在不在"是两件事：关闭替换后图作为普通候选留到下次启动清理（见 `App`）。
     */
    val parallaxBgActive: Boolean
        get() = prefs.getBoolean(KEY_PARALLAX_ACTIVE, false)

    fun setParallaxBgActive(value: Boolean) {
        prefs.edit().putBoolean(KEY_PARALLAX_ACTIVE, value).commit()
    }

    fun requestParallax(): Long {
        val token = System.currentTimeMillis()
        prefs.edit().putLong(KEY_PARALLAX_TOKEN, token).commit()
        return token
    }

    val parallaxAck: Long
        get() = prefs.getLong(KEY_PARALLAX_ACK, 0L)

    fun setParallaxAck(token: Long) {
        if (token > parallaxAck) prefs.edit().putLong(KEY_PARALLAX_ACK, token).commit()
    }

    // ---------------------------------------------------------------- 视差「参数调整」（2026-10-13 加）
    //
    // 数值参数：开头 5 个（开关 1 + 倍率 2 + 幅度 2），后有「恢复原位等待时长」「最大幅度角度」。
    // App 是唯一写入方、SystemUI 侧（ParallaxBg）经 provider config 快照读取
    //（TTL 3s + 传感器帧轮询 → 参数最迟 ~4s 落到锁屏画面）。

    /** 「参数调整」→ 使主体与背景移动方向相同（v22.5 语义翻转：默认关 = 反方向移动；反向语义 = 只翻背景）。 */
    val parallaxReverse: Boolean
        get() = prefs.getBoolean(KEY_PARALLAX_REVERSE, false)

    fun setParallaxReverse(value: Boolean) {
        prefs.edit().putBoolean(KEY_PARALLAX_REVERSE, value).commit()
    }

    /** 「参数调整」→ 主体放大倍率（1~1.25；默认 1.15 = 2026-10-12 实机调参值）。 */
    val parallaxSubjectScale: Float
        get() = prefs.getFloat(KEY_PARALLAX_SUBJECT_SCALE, PARALLAX_SUBJECT_SCALE_DEFAULT)

    fun setParallaxSubjectScale(value: Float) {
        prefs.edit().putFloat(KEY_PARALLAX_SUBJECT_SCALE, value).commit()
    }

    /** 「参数调整」→ 背景放大倍率（1~1.25；默认 1.10）。 */
    val parallaxBgScale: Float
        get() = prefs.getFloat(KEY_PARALLAX_BG_SCALE, PARALLAX_BG_SCALE_DEFAULT)

    fun setParallaxBgScale(value: Float) {
        prefs.edit().putFloat(KEY_PARALLAX_BG_SCALE, value).commit()
    }

    /** 「参数调整」→ 主体移动最大幅度（px；默认 45）。 */
    val parallaxSubjectAmp: Float
        get() = prefs.getFloat(KEY_PARALLAX_SUBJECT_AMP, PARALLAX_SUBJECT_AMP_DEFAULT)

    fun setParallaxSubjectAmp(value: Float) {
        prefs.edit().putFloat(KEY_PARALLAX_SUBJECT_AMP, value).commit()
    }

    /** 「参数调整」→ 背景移动最大幅度（px；默认 25）。 */
    val parallaxBgAmp: Float
        get() = prefs.getFloat(KEY_PARALLAX_BG_AMP, PARALLAX_BG_AMP_DEFAULT)

    fun setParallaxBgAmp(value: Float) {
        prefs.edit().putFloat(KEY_PARALLAX_BG_AMP, value).commit()
    }

    /**
     * 「参数调整」→ 恢复原位等待时长（**秒**；默认 0.5）。
     *
     * 语义 = 静止判定窗口：传感器读数停下来后，**等待多久**（窗口内变化持续小于阈值）开始归位动画；
     * 对应 SystemUI 侧原先的编译期常量 `STILL_WINDOW_MS`（2026-10-13 起运行时可调）。
     */
    val parallaxHomeWait: Float
        get() = prefs.getFloat(KEY_PARALLAX_HOME_WAIT, PARALLAX_HOME_WAIT_DEFAULT)

    fun setParallaxHomeWait(value: Float) {
        prefs.edit().putFloat(KEY_PARALLAX_HOME_WAIT, value).commit()
    }

    /**
     * 「参数调整」→ 最大幅度角度（**度**；默认 25）—— 2026-10-13 用户加。
     *
     * 语义 = 转动的"满量程角"：绕重力轴转多少度达到满幅（对应 SystemUI 侧原编译期常量
     * `GYRO_FULL_SCALE_DEG`，现运行时可调）。角度单位下与倾斜链的 30° 满程同量级。
     */
    val parallaxGyroDeg: Float
        get() = prefs.getFloat(KEY_PARALLAX_GYRO_DEG, PARALLAX_GYRO_DEG_DEFAULT)

    fun setParallaxGyroDeg(value: Float) {
        prefs.edit().putFloat(KEY_PARALLAX_GYRO_DEG, value).commit()
    }

    /**
     * 空间壁纸「位移幅度」满量程角（度，[SPATIAL_PAN_DEG_MIN]..[SPATIAL_PAN_DEG_MAX]，默认 10）。
     *
     * 与视差的 `parallaxGyroDeg` 是**两条独立的键**：视差是整层平移，空间是逐像素
     * 深度位移，同一个角度在两边观感完全不同，不该共用一个值。
     */
    val spatialPanDeg: Float
        get() = prefs.getFloat(KEY_SPATIAL_PAN_DEG, SPATIAL_PAN_DEG_DEFAULT)
            .coerceIn(SPATIAL_PAN_DEG_MIN, SPATIAL_PAN_DEG_MAX)

    fun setSpatialPanDeg(value: Float) {
        prefs.edit().putFloat(KEY_SPATIAL_PAN_DEG, value).commit()
    }

    /**
     * 「iOS 立体感」（2026-11-14，默认关）。
     *
     * 开 = 主体层刚性平移（内部不形变）+ 背景 0.35 倍跟随 + 主体在背景上投一层影，
     * 观感接近 iOS 26 的空间壁纸；关 = 原来的两层逐像素位移。
     */
    val spatialIosMode: Boolean
        get() = prefs.getBoolean(KEY_SPATIAL_IOS, SPATIAL_IOS_DEFAULT)

    fun setSpatialIosMode(value: Boolean) {
        prefs.edit().putBoolean(KEY_SPATIAL_IOS, value).commit()
    }

    /**
     * 空间壁纸「边缘融合」阈值（[SPATIAL_DK_MIN]..[SPATIAL_DK_MAX]，默认 0.08）。
     *
     * 对应 shader 的 `uDkTh`：调大 ⇒ 主体/背景之间的过渡带更宽，轮廓撕裂感下降。
     */
    val spatialEdgeFusion: Float
        get() = prefs.getFloat(KEY_SPATIAL_EDGE_FUSION, SPATIAL_EDGE_FUSION_DEFAULT)

    fun setSpatialEdgeFusion(value: Float) {
        prefs.edit().putFloat(KEY_SPATIAL_EDGE_FUSION, value).commit()
    }

    /**
     * 「壁纸改变后自动关闭替换」（2026-10-15 加，**默认开**）—— 视差二级页开关。
     *
     * 打开时：视差生效中检测到"换壁纸"（判据见 hook 侧 `HookRuntime` 的视差分支）→ 自动关闭视差替换。
     * 关闭时完全不做这套检测。
     */
    val parallaxAutoOff: Boolean
        get() = prefs.getBoolean(KEY_PARALLAX_AUTO_OFF, true)

    fun setParallaxAutoOff(value: Boolean) {
        prefs.edit().putBoolean(KEY_PARALLAX_AUTO_OFF, value).commit()
    }

    /**
     * 「视差效果覆盖桌面」（2026-10-21 加，**默认关**）—— 视差二级页开关，无 summary。
     *
     * 当前阶段只实现「解锁动画抑制」：开关打开时，miwallpaper / SystemUI 侧的
     * 解锁壁纸缩放、模糊、zoom 一律跳过，从锁屏到桌面看起来像同一张壁纸原地不动；
     * 视差层真正覆盖桌面的逻辑后续再接。
     */
    val parallaxCoverDesktop: Boolean
        get() = prefs.getBoolean(KEY_PARALLAX_COVER_DESKTOP, false)

    fun setParallaxCoverDesktop(value: Boolean) {
        prefs.edit().putBoolean(KEY_PARALLAX_COVER_DESKTOP, value).commit()
    }

    /**
     * 「视差基准」壁纸判据 —— 供「壁纸改变后自动关闭替换」比对用。
     *
     * 与替换链的 [injectedWallpaperMd5] **分开存**：那个绑定保护期、会被立收清空；
     * 视差基准独立于保护生命周期（视差开启时记录、关闭时清掉；空 = 尚未记录，hook 侧惰性补记）。
     */
    val parallaxWallpaperFp: String
        get() = prefs.getString(KEY_PARALLAX_FP, "").orEmpty()

    fun setParallaxWallpaperFp(value: String) {
        if (value == parallaxWallpaperFp) return
        prefs.edit().putString(KEY_PARALLAX_FP, value).commit()
    }

    /**
     * **空间壁纸的「壁纸基准」**（2026-10-29 加）。
     *
     * 用途与 [parallaxWallpaperFp] 完全同构：aod 侧的换壁纸检测拿它当基准，
     * 判据一变就自动关闭空间壁纸（**没有开关，无条件关**，用户 2026-10-29 定）。
     *
     * * 写入时机：点「立即替换」成功时记一次；
     * * 清空时机：手动 / 自动关闭时；
     * * 空 / `FINGERPRINT_WEAK` ⇒ hook 侧**惰性补记、不动作**（老版本升上来的升级保护）。
     */
    val spatialWallpaperFp: String
        get() = prefs.getString(KEY_SPATIAL_FP, "").orEmpty()

    fun setSpatialWallpaperFp(value: String) {
        if (value == spatialWallpaperFp) return
        prefs.edit().putString(KEY_SPATIAL_FP, value).commit()
    }

    fun requestDepthProbe(): Long {
        val token = System.currentTimeMillis()
        prefs.edit().putLong(KEY_DEPTH_PROBE_TOKEN, token).commit()
        return token
    }

    /** hook 已回应到哪个「景深检查」请求号。 */
    val depthProbeAck: Long
        get() = prefs.getLong(KEY_DEPTH_PROBE_ACK, 0L)

    /**
     * 回写给 App 的 `wallpaper_effect_type_2` 原值：**2 = 景深开着**（系统自己的判定就是 `2 == value`）；
     * `-1` = hook 读取失败（App 视为"未知"，放行不拦）。
     */
    val depthProbeValue: Int
        get() = prefs.getInt(KEY_DEPTH_PROBE_VALUE, -1)

    /** 值 + 回执号**一次 commit 原子写**：App 轮询到 ack 时值一定已经落盘。 */
    fun setDepthProbeResult(value: Int, token: Long) {
        if (token <= depthProbeAck) return
        prefs.edit()
            .putInt(KEY_DEPTH_PROBE_VALUE, value)
            .putLong(KEY_DEPTH_PROBE_ACK, token)
            .commit()
    }

    /**
     * 抓到的「壁纸**原图**」尺寸（`宽x高`）—— 也就是 `templates/current/wallpaper` 那一份。
     *
     * 这是选图时的对齐锚点：`subject` / `subject_mask` 和编辑器的裁切矩形都在这个坐标系里。
     * **绝不能**塞显示空间那份的尺寸进来（它会随壁纸缩放/移动变化），所以 provider 只接受
     * 带 `src:` 前缀的回写，见 [MaskProvider.METHOD_WALLPAPER_SIZE]。
     */
    val wallpaperSize: String
        get() = prefs.getString(KEY_WALLPAPER_SIZE, "").orEmpty()

    /** 这份尺寸是哪一个「探测请求号」回写的（`0` = 旧数据 / root 脚本写的）。 */
    val wallpaperSizeToken: Long
        get() = prefs.getLong(KEY_WALLPAPER_SIZE_TOKEN, 0L)

    /**
     * 「hook 探测壁纸原图」的请求号：App 点「选择图片」时写，hook 在宿主进程（com.miui.aod）里读，
     * 读完把结果带同一个号回写（[wallpaperSizeToken] / [probeAck]），App 侧据此判断"这是我刚才那次的答案"。
     */
    val probeToken: Long
        get() = prefs.getLong(KEY_PROBE_TOKEN, 0L)

    fun requestWallpaperProbe(): Long {
        val token = System.currentTimeMillis()
        prefs.edit().putLong(KEY_PROBE_TOKEN, token).commit()
        return token
    }

    /** hook 已回应到哪个请求号（成功、失败都会推进它）。 */
    val probeAck: Long
        get() = prefs.getLong(KEY_PROBE_ACK, 0L)

    fun setProbeAck(token: Long) {
        if (token > probeAck) prefs.edit().putLong(KEY_PROBE_ACK, token).commit()
    }

    /**
     * 「hook 落盘注入」的请求号：App 点「立即替换」时写，hook 在 aod 进程里收到 provider 调用
     * （`--arg apply=<请求号>`）后当场写 subject / subject_mask / crop_subject 并回执。
     */
    val applyToken: Long
        get() = prefs.getLong(KEY_APPLY_TOKEN, 0L)

    fun requestApply(): Long {
        val token = System.currentTimeMillis()
        prefs.edit().putLong(KEY_APPLY_TOKEN, token).commit()
        return token
    }

    val applyAck: Long
        get() = prefs.getLong(KEY_APPLY_ACK, 0L)

    fun setApplyAck(token: Long) {
        if (token > applyAck) prefs.edit().putLong(KEY_APPLY_ACK, token).commit()
    }

    /** 「替换后自动灭亮屏」的回执号（App 发广播，SystemUI 侧 hook 回执）。 */
    fun requestFlash(): Long {
        val token = System.currentTimeMillis()
        prefs.edit().putLong(KEY_FLASH_TOKEN, token).commit()
        return token
    }

    val flashAck: Long
        get() = prefs.getLong(KEY_FLASH_ACK, 0L)

    fun setFlashAck(token: Long) {
        if (token > flashAck) prefs.edit().putLong(KEY_FLASH_ACK, token).commit()
    }

    /** 顺手记下的「显示空间」尺寸（裁切矩形那份）。只用于诊断对照，不参与任何判断。 */
    val displayWallpaperSize: String
        get() = prefs.getString(KEY_DISPLAY_WALLPAPER_SIZE, "").orEmpty()

    fun setDisplayWallpaperSize(value: String) {
        if (value.isEmpty() || value == displayWallpaperSize) return
        prefs.edit().putString(KEY_DISPLAY_WALLPAPER_SIZE, value).commit()
    }

    /**
     * 注入完成时记录的"当时壁纸内容指纹"—— 换壁纸检测的比对基准。
     *
     * 保护期内换壁纸 → hook 解除保护（兜底；保护主路收尾在替换完成时，由 App 直接结束）。
     * 这样"注入完不长期占着"和"注入结果不被编辑器覆盖"两个诉求能同时满足。
     *
     * 空值会让 hook 侧的换壁纸检测直接失效（而 hook 其实还在守文件 —— 实测踩过），
     * 所以拿不到指纹时也要写 [FINGERPRINT_WEAK]，不能留空。
     */
    val injectedWallpaperMd5: String
        get() = prefs.getString(KEY_INJECTED_WALLPAPER, "").orEmpty()

    fun setVerboseLog(value: Boolean) {
        prefs.edit().putBoolean(KEY_VERBOSE, value).commit()
    }

    fun setDepthOcclusionRemoved(value: Boolean) {
        prefs.edit().putBoolean(KEY_DEPTH_OCCLUSION, value).commit()
    }

    fun setProtecting(value: Boolean) {
        prefs.edit().putBoolean(KEY_PROTECTING, value).commit()
    }

    fun setAutoScreenFlash(value: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_SCREEN_FLASH, value).commit()
    }

    fun setThemeMode(id: String) {
        prefs.edit().putString(KEY_THEME_MODE, id).commit()
    }

    fun setMonetColor(value: Boolean) {
        prefs.edit().putBoolean(KEY_MONET_COLOR, value).commit()
    }

    fun setHideHomeStatusCard(value: Boolean) {
        prefs.edit().putBoolean(KEY_HIDE_HOME_STATUS_CARD, value).commit()
    }

    fun setKeepHomeDark(value: Boolean) {
        prefs.edit().putBoolean(KEY_KEEP_HOME_DARK, value).commit()
    }

    fun setHomeBgFollowApp(value: Boolean) {
        prefs.edit().putBoolean(KEY_HOME_BG_FOLLOW_APP, value).commit()
    }

    fun setImagePickMode(value: Int) {
        prefs.edit().putInt(KEY_IMAGE_PICK_MODE, value.coerceIn(0, 1)).commit()
    }

    /** 「视频预览时静音」（2026-11-29）：只给裁剪页的预览播放器用。 */
    fun setVideoPreviewMuted(on: Boolean) {
        prefs.edit().putBoolean(KEY_VIDEO_PREVIEW_MUTED, on).commit()
    }

    fun setHomeBgCustom(stamp: Long) {
        prefs.edit().putLong(KEY_HOME_BG_CUSTOM, stamp).commit()
    }

    fun setAutoUpdateCheck(value: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_UPDATE_CHECK, value).commit()
    }

    fun setUpdateLastAutoDate(value: String) {
        prefs.edit().putString(KEY_UPDATE_LAST_AUTO, value).commit()
    }

    /** 图片内容变化后调用，hook 侧靠它判断缓存是否过期。 */
    fun bumpRevision() {
        prefs.edit().putLong(KEY_REVISION, revision + 1L).commit()
    }

    fun setInjectedWallpaper(md5: String) {
        prefs.edit().putString(KEY_INJECTED_WALLPAPER, md5).commit()
    }

    /**
     * 值没变就**不**写（免得每次 hook 解码壁纸都触发界面刷新）；但带 [token] 的回写一定要落盘，
     * 否则 App 侧等不到"这次请求的答案"。
     */
    fun setWallpaperSize(value: String, token: Long = 0L) {
        if (value.isEmpty()) return
        if (value == wallpaperSize && token <= wallpaperSizeToken) return
        prefs.edit().apply {
            putString(KEY_WALLPAPER_SIZE, value)
            if (token > 0L) {
                putLong(KEY_WALLPAPER_SIZE_TOKEN, token)
            }
        }.commit()
    }

    /**
     * 监听本进程内的写入，给界面用来"自动对齐状态"。
     *
     * 为什么需要：hook 在别的进程改状态是走 provider 的，而 provider 就在本进程 —— 所以这些写入
     * 在本进程里也一定能收到通知。界面因此不用等一次生命周期变化（用户从锁屏回来时不一定会有
     * ON_RESUME）就能把"保护已结束"显示出来。
     *
     * 注意 [SharedPreferences] 只持弱引用，调用方必须自己留住 listener。
     */
    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    /**
     * 注销 [registerListener] 注册的监听（2026-11-15）。
     *
     * [SharedPreferences] 内部只持弱引用，不注销也不会泄漏实例；但二级页进出频繁，
     * 显式注销能让"关了页还收到回调"这件事在代码层面不可见 —— 免得以后有人误以为
     * 回调还活着而在里面写状态。
     */
    fun unregisterListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    companion object {
        /** Same string as HookRuntime.ACTION_CONFIG_CHANGED; kept here so this class need not import the hook package. */
        const val ACTION_CONFIG_CHANGED = "com.frederic22.hyperextreme.CONFIG_CHANGED"

        const val NAME = "mask_swap"

        /**
         * 拿不到壁纸内容指纹时的占位值。
         *
         * 注入后**必须**有个非空值：界面靠 `injectedWallpaperMd5.isNotEmpty()` 判断"保护状态"，
         * 空值会让 hook 侧的换壁纸检测直接失效，而 hook 其实还在守文件 —— 实测踩过。
         * 带这个占位值时不自动解除（换壁纸检测不可靠）。
         */
        const val FINGERPRINT_WEAK = "weak"
        const val KEY_REVISION = "revision"
        const val KEY_VERBOSE = "verbose_log"
        /** 「解除景深遮挡限制」——让避让判定恒通过（仅图像景深）。 */
        const val KEY_DEPTH_OCCLUSION = "depth_occlusion_removed"
        /** 空间壁纸的推理短边（像素档位）。 */
        const val KEY_SPATIAL_SHORT_SIDE = "spatial_short_side"
        /** 空间壁纸是否生效（SystemUI 侧轮询）。 */
        const val KEY_SPATIAL_ACTIVE = "spatial_active"

        /** 「应用」时记下的 crop 指纹（见 `spatialAppliedCropKey`）。 */
        const val KEY_SPATIAL_APPLIED_CROP_KEY = "spatial_applied_crop_key"
        const val KEY_SPATIAL_APPLIED_CROP_STAMP = "spatial_applied_crop_stamp"
        /** 当前生效的图层缓存键（图片 sha256 前 16 位）。 */
        const val KEY_SPATIAL_KEY = "spatial_key"

        /** 候选图的排列顺序（逗号分隔的 16 位 hex key）。 */
        const val KEY_SPATIAL_CANDIDATE_ORDER = "spatial_candidate_order"
        /** 空间壁纸生效范围（0 锁屏 / 1 桌面 / 2 全局）。 */
        const val KEY_SPATIAL_SCOPE = "spatial_scope"
        /** 「空间壁纸锁屏景深」（默认关；关时渲染逻辑与加它之前完全一致）。 */
        const val KEY_SPATIAL_LOCK_DEPTH = "spatial_lock_depth"

        /**
         * 光栅壁纸**当前使用中的组 id**（空 = 没有应用任何一套）。
         *
         * 组本身的数据只存在 `files/raster/<id>/`（目录即真相，见 `RasterStore`），
         * 这里只记一个 id —— 它不参与渲染判定（渲染链还没做），
         * 但界面靠它区分「正在使用 / 应用」，将来渲染链也直接读这一份。
         */
        const val KEY_RASTER_ACTIVE = "raster_active_id"

        /** 光栅壁纸的挂载模式 / 生效范围 / 锁屏景深 / 最大幅度角度 / 过渡效果 / 停顿时就近归位。 */
        const val KEY_RASTER_MOUNT_MODE = "raster_mount_mode"
        const val KEY_RASTER_SCOPE = "raster_scope"
        const val KEY_RASTER_LOCK_DEPTH = "raster_lock_depth"
        const val KEY_ALIVE_LOCK_DEPTH = "alive_lock_depth"
        /** 「非全屏 AOD 连续过渡」（2026-12-07，默认开）。 */
        const val KEY_ALIVE_DESK_AOD = "alive_desk_aod"
        const val KEY_RASTER_MAX_ANGLE = "raster_max_angle"
        const val KEY_RASTER_TRANSITION = "raster_transition"
        const val KEY_RASTER_SETTLE = "raster_settle"

        /** 「过渡效果」五档：0 默认 / 1 条纹玻璃 / 2 磨砂玻璃 / 3 条纹玻璃（扭曲变形）/ 4 细线玻璃。 */
        const val RASTER_TRANSITION_DEFAULT = 0

        /** 第 5 档：细线玻璃（2026-11-26，vivo d4 的真实波形）。 */
        const val RASTER_TRANSITION_FINE = 4

        /** 档位上限（读 / 写 prefs 都夹到它）。 */
        const val RASTER_TRANSITION_MAX = RASTER_TRANSITION_FINE

        /** 光栅组的显示顺序（逗号分隔的组 id）—— 应用 / 新建置顶后持久化，2026-11-05。 */
        const val KEY_RASTER_GROUP_ORDER = "raster_group_order"

        /**
         * 光栅壁纸的**壁纸基准**（2026-11-05 加）。
         *
         * 与空间的 [KEY_SPATIAL_FP] 完全同构：aod 侧的换壁纸检测拿它当比对值，
         * 判据一变就自动关闭光栅壁纸（**没有开关，无条件关** —— 与空间同语义）。
         */
        const val KEY_RASTER_FP = "raster_wallpaper_fp"

        /**
         * 光栅「最大幅度角度」量程与默认值：15~60°、步进 1°、默认 25°。
         *
         * 上限 2026-11-13 从 45 抬到 60（用户定）：单组上限升到 16 张后，
         * 保持「整段 = 这个角度」的语义下每张只有 60/15 = 4°，接近原来 4 张的手感。
         * ⚠️ 视差页的同名滑块仍是 15~45，两条链的量程**故意不共享**。
         */
        const val RASTER_ANGLE_MIN = 15
        const val RASTER_ANGLE_MAX = 60
        const val RASTER_ANGLE_DEFAULT = 25

        /**
         * 光栅壁纸「功能提醒」弹窗的「以后不再弹出」。
         *
         * ⚠️ 与 [KEY_SPATIAL_MOUNT_WARNED] **必须是两个独立的值**（用户 2026-11-04 明确）：
         * 两套壁纸的提示内容不同，勾掉一套不该让另一套静默消失。
         */
        const val KEY_RASTER_MOUNT_WARNED = "raster_mount_warned"

        /** Alive 壁纸：当前使用的卡 id / 卡片顺序 / 壁纸基准（2026-11-07）。 */
        const val KEY_ALIVE_ACTIVE = "alive_active_id"
        const val KEY_ALIVE_GROUP_ORDER = "alive_group_order"
        const val KEY_ALIVE_FP = "alive_wallpaper_fp"

        /**
         * **挂载模式**（2026-10-30）：空间壁纸怎么加载。
         *
         * | 值 | 含义 |
         * |---|---|
         * | 0 [SPATIAL_MOUNT_LSPOSED] | LSPosed —— 原有的 hook 链（覆盖系统壁纸 leash），默认 |
         * | 1 [SPATIAL_MOUNT_SERVICE] | 系统壁纸服务 —— 自己的 `WallpaperService`，**免 root**，但没有锁屏景深 |
         *
         * 两种模式**互斥**：运行中不允许切换（UI 把下拉禁用，直到当前模式关掉）。
         */
        const val KEY_SPATIAL_MOUNT_MODE = "spatial_mount_mode"

        /** 「功能提醒」弹窗的「以后不再弹出」（勾选并确认后置 true）。 */
        const val KEY_SPATIAL_MOUNT_WARNED = "spatial_mount_warned"

        /** 「本模块未激活」弹窗的「以后不再弹出」（勾选并点「忽略」后置 true）。 */
        const val KEY_ACTIVATION_WARN_DISMISSED = "activation_warn_dismissed"

        /**
         * 空间壁纸的「壁纸基准」（2026-10-29）：换壁纸检测的比对值。
         * **没有配套开关** —— 用户定的是"检测到就无条件关"。
         */
        const val KEY_SPATIAL_FP = "spatial_wallpaper_fp"
        const val SPATIAL_SCOPE_LOCK = 0
        const val SPATIAL_SCOPE_DESKTOP = 1
        const val SPATIAL_SCOPE_GLOBAL = 2
        /** 合法档位白名单 —— 读到意外的值就回默认（锁屏），避免下拉栏 index 越界。 */
        private val SPATIAL_SCOPE_CHOICES = intArrayOf(SPATIAL_SCOPE_LOCK, SPATIAL_SCOPE_DESKTOP, SPATIAL_SCOPE_GLOBAL)

        /** 挂载模式：LSPosed（hook 链，默认）。 */
        const val SPATIAL_MOUNT_LSPOSED = 0
        /** 挂载模式：系统壁纸服务（免 root，无锁屏景深）。 */
        const val SPATIAL_MOUNT_SERVICE = 1
        /** 合法档位白名单 —— 读到意外的值就回默认（LSPosed）。 */
        private val SPATIAL_MOUNT_CHOICES = intArrayOf(SPATIAL_MOUNT_LSPOSED, SPATIAL_MOUNT_SERVICE)

        /** 光栅挂载模式：LSPosed（hook 链，默认）。 */
        const val RASTER_MOUNT_LSPOSED = 0
        /** 光栅挂载模式：系统壁纸服务（免 root，由系统壁纸页决定生效范围）。 */
        const val RASTER_MOUNT_SERVICE = 1
        /** 空间壁纸推理短边默认值（合法档位与 `SpatialDepth.SHORT_SIDES` 保持一致）。 */
        const val SPATIAL_SHORT_DEFAULT = 768
        /** 合法档位白名单 —— 读到意外的值就回默认，避免下拉栏 index 越界。 */
        private val SPATIAL_SHORT_CHOICES = intArrayOf(768, 896, 1024)
        /** 用户是否确认过「替换时屏幕会自动灭亮一次」（确认过就不再提示）。 */
        /** 「替换后自动灭亮屏一次」（替换行为里的开关，默认关）。 */
        const val KEY_AUTO_SCREEN_FLASH = "auto_screen_flash"
        /** 「使自定义锁屏按钮显示在上层」—— 作用到 `com.android.systemui` 的开关之一。 */
        const val KEY_LOCKSCREEN_BUTTON_TOP = "lockscreen_button_on_top"
        /** 「AOD 壁纸模糊」主开关（2026-12-06，默认关）。 */
        const val KEY_AOD_EFFECT_ON = "aod_effect_on"
        /** 「LOGO 调整」：我的设置页开关（2026-12-02，默认关）。 */
        const val KEY_LOGO_SETTINGS_ON = "logo_settings_on"
        /** 「LOGO 调整」：系统更新页开关（2026-12-02，默认关）。 */
        const val KEY_LOGO_UPDATER_ON = "logo_updater_on"
        /** 「LOGO 调整」：五个 dimen，逗号分隔（宽,高,上边距,区域高,按钮下边距）。 */
        const val KEY_LOGO_DIMEN = "logo_dimen"        /** 「强制锁屏元素深浅模式」—— 主开关 + 7 个元素各自的档位（0=保持系统判定/1=浅色/2=深色）。 */
        const val KEY_FORCE_TONE_MODE = "force_tone_mode"
        const val KEY_FORCE_TONE_STATUS_BAR = "force_tone_status_bar"
        const val KEY_FORCE_TONE_CLOCK = "force_tone_clock"
        const val KEY_FORCE_TONE_SHORTCUT = "force_tone_shortcut"
        const val KEY_FORCE_TONE_FINGERPRINT = "force_tone_fingerprint"
        const val KEY_FORCE_TONE_BOTTOM_HINT = "force_tone_bottom_hint"
        const val KEY_FORCE_TONE_SIGNATURE = "force_tone_signature"
        /** [KEY_FORCE_TONE_*] 的取值。 */
        const val FORCE_TONE_FOLLOW = 0
        const val FORCE_TONE_LIGHT = 1
        const val FORCE_TONE_DARK = 2

        /**
         * 「快捷方式图标」专用（2026-10-11 加）：
         * 系统给图标 tint 的白/黑是 **80% 不透明**（`#CCFFFFFF` / `#CC000000`），
         * 这两档把不透明度拉满为 `#FFFFFFFF` / `#FF000000`（其余档位保持系统原样）。
         */
        const val FORCE_TONE_LIGHT_OPAQUE = 3
        const val FORCE_TONE_DARK_OPAQUE = 4

        const val KEY_PROTECTING = "protecting"
        const val KEY_ROOT_AVAILABLE = "root_available"
        const val KEY_THEME_MODE = "theme_mode"
        const val THEME_SYSTEM = "system"
        /** 「Monet颜色」（2026-11-07）：关 = miuix 自带配色，开 = 系统动态色。 */
        const val KEY_MONET_COLOR = "monet_color"
        /** 「隐藏主页激活卡片」（2026-11-25）：仅模块已激活时生效，默认关。 */
        const val KEY_HIDE_HOME_STATUS_CARD = "hide_home_status_card"
        private const val KEY_KEEP_HOME_DARK = "keep_home_dark"
        /** 「主页背景同步应用状态」（2026-11-25）：默认开，壁纸跟正在应用的那条链走。 */
        const val KEY_HOME_BG_FOLLOW_APP = "home_bg_follow_app"

        /** 「图片选择调用方式」：0 = 相册组件（默认）/ 1 = 文件管理组件。 */
        const val KEY_IMAGE_PICK_MODE = "image_pick_mode"
        const val IMAGE_PICK_PHOTO = 0

        /** 「视频预览时静音」（2026-11-29）：裁剪页预览播放器不发声，默认开。 */
        const val KEY_VIDEO_PREVIEW_MUTED = "video_preview_muted"
        const val IMAGE_PICK_FILE = 1
        /** 「自定义主页背景」的版本戳（2026-11-25）：0 = 没选，否则是选图时刻。 */
        const val KEY_HOME_BG_CUSTOM = "home_bg_custom"
        /** 「自动检测更新」（2026-11-16）：每天（北京时间）首次进模块查一次 Gitee，默认关。 */
        const val KEY_AUTO_UPDATE_CHECK = "auto_update_check"
        /** 自动检测最后执行那天的北京时间日期（`yyyy-MM-dd`），一天最多一次请求的闸门。 */
        const val KEY_UPDATE_LAST_AUTO = "update_last_auto_date"

        /** 上次已处理过「模块更新」的 versionCode（App 启动时检测，见 `MaskUiState.resetWallpapersIfUpdated`）。 */
        const val KEY_LAST_INSTALLED_CODE = "last_installed_code"
        const val KEY_INJECTED_WALLPAPER = "injected_wallpaper_md5"
        const val KEY_WALLPAPER_SIZE = "wallpaper_size"
        const val KEY_DISPLAY_WALLPAPER_SIZE = "display_wallpaper_size"
        /** hook 探测协议：[KEY_PROBE_TOKEN] 请求号 / [KEY_PROBE_ACK] 回执号 / 尺寸属于哪个请求号。 */
        const val KEY_PROBE_TOKEN = "probe_token"
        const val KEY_PROBE_ACK = "probe_ack"
        const val KEY_APPLY_TOKEN = "apply_token"
        const val KEY_APPLY_ACK = "apply_ack"
        const val KEY_FLASH_TOKEN = "flash_token"
        const val KEY_FLASH_ACK = "flash_ack"
        const val KEY_WALLPAPER_SIZE_TOKEN = "wallpaper_size_token"

        /** 「视差壁纸效果」：开启状态 + 指令号 / 回执号（SystemUI 侧 ParallaxBg 消费）。 */
        const val KEY_PARALLAX_ACTIVE = "parallax_bg_active"
        const val KEY_PARALLAX_TOKEN = "parallax_token"
        const val KEY_PARALLAX_ACK = "parallax_ack"

        /** 「视差壁纸效果 → 参数调整」（2026-10-13 加）：5 个参数（SystemUI 侧经 config 快照读取）。 */
        const val KEY_PARALLAX_REVERSE = "parallax_reverse"
        const val KEY_PARALLAX_SUBJECT_SCALE = "parallax_subject_scale"
        const val KEY_PARALLAX_BG_SCALE = "parallax_bg_scale"
        const val KEY_PARALLAX_SUBJECT_AMP = "parallax_subject_amp"
        const val KEY_PARALLAX_BG_AMP = "parallax_bg_amp"

        /** 第 6 个参数（2026-10-13 用户加）：「恢复原位等待时长」（秒）——静止判定窗口。 */
        const val KEY_PARALLAX_HOME_WAIT = "parallax_home_wait"

        /** 第 7 个参数（2026-10-13 用户加）：「最大幅度角度」（度）——转动的满量程角。 */
        const val KEY_PARALLAX_GYRO_DEG = "parallax_gyro_deg"
    const val KEY_SPATIAL_PAN_DEG = "spatial_pan_deg"
    const val KEY_SPATIAL_EDGE_FUSION = "spatial_edge_fusion"
    /** 「iOS 立体感」（2026-11-14）：true = 主体刚性 + 背景慢跟随 + 主体投影。 */
    const val KEY_SPATIAL_IOS = "spatial_ios"

        /** 「壁纸改变后自动关闭替换」（视差页开关，默认开）+ 「视差基准」壁纸判据（2026-10-15 加）。 */
        const val KEY_PARALLAX_AUTO_OFF = "parallax_auto_off_on_wallpaper_change"
        const val KEY_PARALLAX_FP = "parallax_wallpaper_fp"

        /** 「视差效果覆盖桌面」（视差页开关，默认关，2026-10-21 加）。 */
        const val KEY_PARALLAX_COVER_DESKTOP = "parallax_cover_desktop"

        /**
         * 参数默认值（= 2026-10-12 第四轮实机调参值）。
         *
         * 两处共用：① prefs 读取的兜底（老版本升级上来还没写过这 5 个键）；
         * ② `ParallaxBg` 侧"config 还没读到过一次"时的运行兜底 —— 两边必须一致，别各写各的。
         */
        const val PARALLAX_SUBJECT_SCALE_DEFAULT = 1.15f
        const val PARALLAX_BG_SCALE_DEFAULT = 1.10f
        const val PARALLAX_SUBJECT_AMP_DEFAULT = 45f
        const val PARALLAX_BG_AMP_DEFAULT = 25f

        /** 倍率滑块量程（用户定的 1~1.25；步进 0.05）。 */
        const val PARALLAX_SCALE_MIN = 1.0f
        const val PARALLAX_SCALE_MAX = 1.25f

        /** 幅度滑块的下限比例（相对"上限"）：主体 50%、背景 35%（背景 25px 不落界外，用户定）。 */
        const val PARALLAX_SUBJECT_AMP_MIN_RATIO = 0.5f
        const val PARALLAX_BG_AMP_MIN_RATIO = 0.35f

        /** 「恢复原位等待时长」量程（用户定的 0.2s~1s；步进 0.1s）与默认值（= v6 实机值 0.5s）。 */
        const val PARALLAX_HOME_WAIT_MIN = 0.2f
        const val PARALLAX_HOME_WAIT_MAX = 1.0f
        const val PARALLAX_HOME_WAIT_DEFAULT = 0.5f

        /**
         * 「最大幅度角度」量程（**15°~45°**；步进 1°）与默认值（用户定的 **25°**）。
         *
         * 单位 = 度；语义 = 转动的满量程角（绕长边转多少度达到满幅）。
         * v22.6（用户 2026-10-14 定）：上限 30° → **45°**。
         */
        const val PARALLAX_GYRO_DEG_MIN = 15f
        const val PARALLAX_GYRO_DEG_MAX = 45f
        const val PARALLAX_GYRO_DEG_DEFAULT = 25f
    /**
     * 空间壁纸位移幅度：度。默认 1.4 = 渲染侧老的编译期常量 `PAN_RAD`（1.394°）。
     *
     * 量程 0.1–10°、步进 0.1°（2026-11-14 用户定）。大角度**不再有硬限**：
     * `SpatialGlCore.geometry()` 会按实际幅度把安全边距抬到 `1 + panRad·K_MAX/span0`
     * （10° 时约 1.38，画面随之略微放大），保证满倾角不会采到图外。
     */
    const val SPATIAL_PAN_DEG_MIN = 0.1f
    const val SPATIAL_PAN_DEG_MAX = 10f
    const val SPATIAL_PAN_DEG_DEFAULT = 1.4f
    const val SPATIAL_DK_MIN = 0.02f
    const val SPATIAL_DK_MAX = 0.30f
    const val SPATIAL_EDGE_FUSION_DEFAULT = 0.08f
    /** 「iOS 立体感」默认**关**：打开才换成「主体刚性 + 背景慢跟随 + 主体投影」。 */
    const val SPATIAL_IOS_DEFAULT = false

        /** 幅度上限公式里的安全边距（px）——「最大余量 − 5px」，用户定。 */
        const val PARALLAX_AMP_MARGIN_PX = 5f

        /**
         * 幅度上限公式（用户 2026-10-13 定）：`半屏宽 ×（倍率 − 1） − 5px`。
         *
         * "最大余量" = 放大后画面在**水平（最紧）方向每侧多出的像素**：半屏宽 ×（倍率−1）。
         * 背景/主体平移超过这个数就会露边，所以幅度上限取它再减 5px 安全边距。
         * 倍率 = 1.0 时上限为 0 → 滑块锁 0（UI 置禁用态）。
         */
        fun parallaxAmpUpperBound(scale: Float, halfScreenWidth: Float): Float =
            (halfScreenWidth * (scale - 1f) - PARALLAX_AMP_MARGIN_PX).coerceAtLeast(0f)

        /** 「点选图前的景深检查」：请求号 / 回执号 / 探测值（`wallpaper_effect_type_2` 原值，-1=读取失败）。 */
        const val KEY_DEPTH_PROBE_TOKEN = "depth_probe_token"
        const val KEY_DEPTH_PROBE_ACK = "depth_probe_ack"
        const val KEY_DEPTH_PROBE_VALUE = "depth_probe_value"
    }
}
