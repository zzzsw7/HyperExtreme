package com.frederic22.hyperextreme.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.util.Log
import android.view.WindowManager
import com.frederic22.hyperextreme.spatial.SpatialCrop
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 视频文件名前缀；实际名形如 `vid_<时间戳>.mp4`（带戳是为了换视频时旧的一套还能留着回滚）。 */
private const val VIDEO_PREFIX = "vid_"

/** 景深数据后缀，拼在视频主名之后：`vid_<ts>.depth.mp4`。 */
internal const val DEPTH_SUFFIX = ".depth.mp4"

/** 视频封面后缀：`vid_<ts>.cover.jpg`（卡片用，短边 540）。 */
internal const val COVER_SUFFIX = ".cover.jpg"

/**
 * 视频封面的**大图版**：`vid_<ts>.cover_hi.jpg`（2026-11-30）。
 *
 * 卡片那份只有 540 短边，而主页「背景同步应用状态」要铺满 1200×2670 —— 540 放大 2.2 倍
 * 会明显发糊。视频组只有一张封面（不像图片组有十几张），另存一份原尺寸的 JPEG 代价很小。
 * 图片组不需要它：那种组的 [RasterGroup.coverFile] 直接就是原图。
 */
internal const val COVER_HI_SUFFIX = ".cover_hi.jpg"

/**
 * 灰度 alpha 视频后缀：`vid_<ts>.alpha.mp4`（2026-11-28）。
 *
 * 由 `DepthVideoTranscoder` 从 `<video>.depth.mp4` 的 `gpmd` 轨转出来：
 * 原分辨率、h264 灰度，渲染时当第二路纹理直接喂 shader。
 */
internal const val ALPHA_SUFFIX = ".alpha.mp4"

/**
 * 播放用的「全关键帧视频」文件，**App 进程与 Provider 共用一个口径**。
 *
 * 2026-11-29 起裁剪直出全 I 帧（不再另存 kf 副本）⇒ 没有 `.kf.mp4` 时主视频本身就是
 * 播放源；旧数据（先普通 GOP、后转 kf）仍然优先用副本。
 *
 * ⚠️ `MaskProvider` 的 `kf` 端点必须跟这里一致：渲染器只有在 `kf` 拿到 fd 之后才会去
 * 请求 `kfidx`（见 `RasterRenderer.startVideo`）。若 Provider 对直出文件回 404，
 * 渲染器会连带跳过索引、退到 seek 路径 —— 白白丢掉「全 I 帧直读」的全部收益。
 */
internal fun kfOrMain(dir: File, video: String): File {
    val kf = File(dir, video.substringBeforeLast('.') + KF_SUFFIX)
    return if (kf.isFile) kf else File(dir, video)
}

/**
 * **全关键帧**播放用副本的 suffix：`vid_<ts>.kf.mp4`（2026-11-29）。
 *
 * ⚠️ 2026-11-29 起裁剪**直出全 I 帧**（`VideoCropTranscoder` 把 `I_FRAME_INTERVAL` 设为 0）
 * ⇒ 新导入的视频**没有这份副本**，主视频就是播放源（见 [RasterGroup.keyframeFileOf]）。
 * 这个副本只剩两条用途：① 兼容旧数据；② 主视频是普通 GOP 且还没有副本时，由
 * `KeyframeTranscoder` 转一份出来（HEVC、每帧都是关键帧）。
 * 渲染器优先打开它 —— 倒放要逐帧后退，GOP=30 时每步要解 15 帧（约 75ms），
 * 只有全关键帧才能让正放倒放同一个手感。
 */
internal const val KF_SUFFIX = ".kf.mp4"

/** 全关键帧版本的**样本索引**：`vid_<ts>.kf.idx`（见 `KeyframeTranscoder.writeIndex`）。 */
internal const val KF_IDX_SUFFIX = ".kf.idx"

/** alpha 的样本索引：`vid_<ts>.alpha.idx`。 */
internal const val ALPHA_IDX_SUFFIX = ".alpha.idx"

/**
 * 视频时长硬顶：**6 秒**。
 *
 * 三方一致 —— vivo `AIGCConstants.NUMBER_6000`、小米 `duration > 6000 → DurationCrop`、
 * 我们这里同一个数。超出部分直接截掉（容器级截取，不重编码）。
 */
internal const val MAX_VIDEO_MS = 6_000L

/** 视频时长下限：**1 秒**（vivo 选择器 `setMinDuration(1000)`，小于 1s 不收）。 */
internal const val MIN_VIDEO_MS = 1_000L

/**
 * 一个「光栅组」= 一组按顺序排列的图。**封面 = 归位点那张**（2026-11-13 改）。
 *
 * `items` 里存的是**文件名**（不是绝对路径），顺序 = 排序结果的顺序。
 * 用文件名而不是完整路径，是为了整个 `files/raster` 目录可以被整体挪走 / 备份而不失效。
 *
 * [mirror] = 「左右镜像展示」（2026-11-13 用户定）：默认开 = 归位点第 1 张、两侧沿同一序列；
 * 关 = 归位点取中点（奇数取中、偶数**索引 n/2**，即 4 张取第 3 张），两侧各走半边。
 */
internal data class RasterGroup(
    val id: String,
    val dir: File,
    val items: List<String>,
    val createdAt: Long,
    val mirror: Boolean = true,
    /**
     * 视频本体文件名（组目录内，形如 `vid_<ts>.mp4`）；`null` = 纯图片组。
     *
     * **总是一组三件套**，名字从它派生（见 [depthFileOf] / [coverFileOf]）：
     *
     * ```
     * vid_1753…​.mp4          视频本体（容器级截到 6s）
     * vid_1753….depth.mp4    景深数据（video_segment 产物）
     * vid_1753….cover.jpg    首帧封面（视频卡显示用）
     * ```
     *
     * 为什么带时间戳而不是固定名：换视频时**不能立刻删旧的一套** —— 用户可能点 ✕ 取消，
     * 那就得回到原视频。旧文件留到 ✔ 保存时才清理（见 `RasterGroupSheet.finish`）。
     */
    val video: String? = null,
    /** 景深数据是否存在（= 渲染走景深 shader）。以文件实际存在为准，见 [load]。 */
    val videoDepth: Boolean = false,
    /**
     * 视频**实际时长**（毫秒，已按 [MAX_VIDEO_MS] 截过）。
     *
     * 二级页状态胶囊用它算「视频 6s」（向上取整）。0 = 旧组没记过 —— 那时界面只显示「视频」。
     */
    val videoDurationMs: Long = 0L,
) {
    /**
     * 归位点在 `items` 里的下标 —— 与 `RasterGlCore.midOf` / `baseOf` **同一口径**。
     *
     * 不足 3 张时中点没有意义（也关不掉开关），一律按第 0 张。
     */
    val baseIndex: Int
        get() = if (!mirror && items.size >= 3) items.size / 2 else 0

    /** 封面 = 归位点那张（关镜像时是中点）；空组返回 null。 */
    /**
     * 这组的**卡片封面**。
     *
     * 图片组取当前那张图；**视频组的 `items` 是空的**（视频单独存在 [video] 里），
     * 这时取导入时抽的首帧 `vid_*.cover.jpg`（2026-11-30 补）。
     *
     * ⚠️ 补这条之前，主页「背景同步应用状态」拿视频光栅永远拿到 null ⇒ 回落 `home_sample`：
     * 图片光栅应用后主页能显示壁纸，视频光栅应用后却显示示例图（用户 2026-11-30 报的缺口）。
     */
    val coverFile: File?
        get() {
            items.getOrNull(baseIndex)?.let { return File(dir, it) }
            return coverFileOf(video)?.takeIf { it.isFile }
        }

    /**
     * **主页背景**用的封面（2026-11-30）。
     *
     * 图片组 = 原图（本来就远超 2400 短边）；视频组 = `.cover_hi.jpg`（原尺寸 JPEG），
     * 退回卡片那份。`HomeCover` 必须用这个 —— 用 [coverFile] 会让视频组的主页背景
     * 从 540 放大 2.2 倍，明显发糊。
     */
    val homeCoverFile: File?
        get() {
            items.getOrNull(baseIndex)?.let { return File(dir, it) }
            return coverHiFileOf(video)?.takeIf { it.isFile }
                ?: coverFileOf(video)?.takeIf { it.isFile }
        }

    fun fileOf(name: String): File = File(dir, name)

    /**
     * 这张图算过的**主体抠像**（RGBA PNG，alpha 就是轮廓）。没算过时文件不存在。
     *
     * ⚠️ 存的是**抠好的主体**，不是灰度遮罩（2026-11-04 改）：渲染链最后要拿它直接当主体层
     * 贴上去，存灰度等于每次渲染都要再合成一遍。
     */
    fun subjectFileOf(name: String): File = File(dir, "$name.subject.png")

    /** 视频本体；没视频或文件被别人删了都返回 null。 */
    val videoFile: File?
        get() = video?.let { File(dir, it) }?.takeIf { it.isFile }

    /** 有视频（且文件还在）。 */
    val hasVideo: Boolean get() = videoFile != null

    /** 景深数据文件（`<video>.depth.mp4`）；没有视频时返回 null。 */
    fun depthFileOf(video: String? = this.video): File? =
        video?.let { File(dir, it.substringBeforeLast('.') + DEPTH_SUFFIX) }

    /** 视频首帧封面（`<video>.cover.jpg`，卡片用）。 */
    fun coverFileOf(video: String? = this.video): File? =
        video?.let { File(dir, it.substringBeforeLast('.') + COVER_SUFFIX) }

    /** 视频封面的**大图版**（`<video>.cover_hi.jpg`，主页背景用）。 */
    fun coverHiFileOf(video: String? = this.video): File? =
        video?.let { File(dir, it.substringBeforeLast('.') + COVER_HI_SUFFIX) }

    /** 灰度 alpha 视频（`<video>.alpha.mp4`）；不存在 = 还没转码。 */
    fun alphaFileOf(video: String? = this.video): File? =
        video?.let { File(dir, it.substringBeforeLast('.') + ALPHA_SUFFIX) }

    /** alpha 的样本索引（`<video>.alpha.idx`）。 */
    fun alphaIndexFileOf(video: String? = this.video): File? =
        video?.let { File(dir, it.substringBeforeLast('.') + ALPHA_IDX_SUFFIX) }

    /**
     * 播放用的「全关键帧视频」。
     *
     * 2026-11-29 起裁剪**直出全 I 帧**（不再另存一份 kf 副本）⇒ 没有 `.kf.mp4` 时
     * **主视频本身就是播放源**。旧数据（先出普通 GOP、再由 `KeyframeTranscoder` 转 kf）
     * 仍然优先用 `.kf.mp4`，两条路并存，已导入的视频不用重新导。
     * 口径与 Provider 的 `kf` 端点统一在 [kfOrMain]。
     */
    fun keyframeFileOf(video: String? = this.video): File? =
        video?.let { kfOrMain(dir, it) }

    /** 转码好的 alpha 是否已就绪（渲染链用这个判断，不信任何内存布尔）。 */
    val hasAlphaVideo: Boolean
        get() = alphaFileOf()?.isFile == true

    /**
     * 景深是否**可用**。
     *
     * 2026-11-30 起判据是 **alpha.mp4**（而不是 `depth.mp4`）：alpha 一产出就把 depth 删掉
     * （一份 1200×2670/6s 的 depth 约 62MB，而渲染链只用 alpha），所以"有没有景深"
     * 等价于"有没有转好的 alpha"。
     */
    val hasVideoDepth: Boolean
        get() = videoDepth && alphaFileOf()?.isFile == true
}

/**
 * 光栅壁纸的磁盘存储（2026-11-03）。
 *
 * ## 目录即真相
 *
 * 不把组列表写进 `MaskPrefs`：`files/raster/` 下**一个子目录 = 一个组**，
 * 目录里的 `meta.json` 说明顺序。页面每次进前台重扫一遍（几毫秒），
 * 不会出现「prefs 说有、磁盘上没有」的对不上的状态。
 *
 * ```
 * files/raster/<groupId>/
 *   meta.json      {"version":2,"id":"…","createdAt":…,"items":["img_…jpg",…],"mirror":true}
 *   img_….jpg      原图副本（**未压缩**，导入时按字节原样拷进来）
 *   img_….subject.png   可选，算过的**主体抠像**（RGBA，alpha = 轮廓）
 * ```
 *
 * ## 为什么一定要复制
 *
 * 系统相册选图（`PickVisualMedia`）给的是**临时授权**的 `content://` ——
 * 进程重启后授权失效，直接存 URI 重进页面就是一堆打不开的图。
 * 所以导入时立刻把字节读出来、写进私有目录，之后只认自己的文件。
 *
 * **原图字节原样保存，不解码、不缩放、不重编码**（2026-11-04 改）：景深主体要把它送给
 * AICR 抠图，任何一次 JPEG 重编码都会让主体边缘变糊。显示侧一律走 `inSampleSize` 采样，
 * 存多大都不影响内存和帧率。
 *
 * ## 为什么只压长边 1600
 *
 * 卡片封面显示宽度不到 600px（物理像素），浮页行更小；真正渲染壁纸时
 * 屏幕短边也只有 1200。1600 已经覆盖所有显示场景，再大只是白占内存。
 */
internal object RasterStore {

    private const val TAG = "HX-RASTER"

    /** 私有根目录名。 */
    private const val ROOT = "raster"

    /** 组元数据文件名。 */
    private const val META = "meta.json"

    /**
     * 元数据格式版本（以后改结构时用来判新旧）。
     *
     * 2（2026-11-13）：加 `mirror` 字段。旧文件缺这个字段 ⇒ 读成 true（= 加开关之前的行为），
     * **零迁移**。
     * 3（2026-11-28）：加 `video` / `videoDepth`。旧文件缺 ⇒ null / false，仍然是纯图片组，
     * **零迁移**。
     */
    private const val META_VERSION = 3

    /** 卡片封面解码时的**短边**目标（卡片宽 45% × 屏宽 ≈ 540px，短边给 540 足够）。 */
    const val CARD_SHORT_SIDE = 540

    /**
     * 视频封面**大图**的短边（2026-11-30）。
     *
     * 主页背景要铺满 1200×2670，540 的那份放大 2.2 倍会糊。1200 与屏幕短边相同，
     * 视频源本身就是 1200×2670 ⇒ 实际等于「按原尺寸存」，没有上采样。
     */
    const val HOME_COVER_SHORT_SIDE = 1200

    /** 浮页排序行的小缩略图**短边**（显示只有 32×56dp）。 */

    /**
     * 图片文件名前缀；**内容指纹**编在名字里，格式 `img_<时间戳>_<16位hex>.<ext>`。
     *
     * 2026-11-04 改：指纹从「双路 dHash（32 hex）」换成「SHA-256 前 16 位（16 hex）」。
     * 判重语义随之从"看起来像"变成"**字节完全相同**"—— 见 [import] 的说明。
     */
    private const val PREFIX = "img_"

    /** 指纹长度（hex 字符数）= SHA-256 的前 8 字节（64 bit）。与空间壁纸的 `sha16` 同长。 */
    private const val HASH_HEX = 16

    /** 探测「遮罩 / 主体」时解码的短边（只做分类，不落盘）。 */
    private const val PROBE_SHORT_SIDE = 512

    /** 导入遮罩时的**工作短边**：≥ 屏幕短边（1200）够 1:1 渲染，又不会把原图整幅解进内存。 */
    private const val WORK_SHORT_SIDE = 1600

    fun root(ctx: Context): File = File(ctx.filesDir, ROOT)

    /**
     * 扫描全部组。
     *
     * @param order 用户排定的顺序（`MaskPrefs.rasterGroupOrder`）。空 = 老行为（按创建时间倒序）。
     *   给了顺序时：order 里的按它排在前，**不在里面的按创建时间倒序追加到末尾**
     *   —— 应用 / 新建置顶都靠这条持久化（2026-11-05：以前是加载时按 activeId 临时排序，
     *   关掉应用顺序会跳回原位）。
     *
     * 空组（`items` 为空）一律忽略 —— 用户可能点开浮页又直接退出，
     * 那种目录不该在卡片流里留一张空卡。真正清理由 [deleteGroup] 负责。
     */
    fun list(ctx: Context, order: List<String> = emptyList()): List<RasterGroup> = runCatching {
        val found = root(ctx).listFiles()
            ?.mapNotNull { if (it.isDirectory) load(it) else null }
            // ⚠️ 视频组天然没有图片条目 ⇒ 只看 `items` 会把视频组整组过滤掉。
            ?.filter { it.items.isNotEmpty() || it.hasVideo }
            ?.sortedByDescending { it.createdAt }
            ?: emptyList()
        if (order.isEmpty()) return@runCatching found
        val byId = found.associateBy { it.id }
        order.mapNotNull { byId[it] } + found.filterNot { it.id in order }
    }.onFailure {
        Log.w(TAG, "扫描失败：${it.message}")
    }.getOrElse { emptyList() }

    /** 读一个组目录；`meta.json` 缺失或损坏返回 null（当作没有这个组）。 */
    fun load(dir: File): RasterGroup? = runCatching {
        val meta = File(dir, META)
        if (!meta.isFile) return null
        val o = JSONObject(meta.readText())
        val arr = o.optJSONArray("items") ?: return null
        // 文件被外部删掉时**跳过**而不是留一个打不开的条目。
        val names = (0 until arr.length())
            .map { arr.optString(it) }
            .filter { it.isNotEmpty() && File(dir, it).isFile }
        // 视频组三件套：主文件必须在，景深以文件实际存在为准（不信 meta 里的布尔）。
        val videoName = o.optString("video").takeIf { it.isNotEmpty() && File(dir, it).isFile }
        val depthName = videoName?.let { it.substringBeforeLast('.') + DEPTH_SUFFIX }
        RasterGroup(
            id = o.optString("id").ifEmpty { dir.name },
            dir = dir,
            items = names,
            createdAt = o.optLong("createdAt", dir.name.toLongOrNull() ?: 0L),
            // 旧 meta 没有这一项 ⇒ 开（2026-11-13：= 加开关之前的行为）。
            mirror = o.optBoolean("mirror", true),
            video = videoName,
            videoDepth = o.optBoolean("videoDepth", false) &&
                depthName != null && File(dir, depthName).isFile,
            // 0 = 旧组没记过（那时只显示「视频」，不显示秒数）。
            videoDurationMs = o.optLong("videoDurationMs", 0L),
        )
    }.onFailure {
        Log.w(TAG, "读 ${dir.name} 失败：${it.message}")
    }.getOrNull()

    /**
     * 新建一个组目录。**这时候还不写 meta** —— 一张图都没导入就退出的组，
     * 不该在磁盘上留下痕迹（[list] 也会把它过滤掉，这里是双保险）。
     */
    fun create(ctx: Context): RasterGroup {
        val root = root(ctx)
        root.mkdirs()
        var stamp = System.currentTimeMillis()
        while (File(root, stamp.toString()).exists()) stamp++
        val dir = File(root, stamp.toString())
        dir.mkdirs()
        return RasterGroup(id = stamp.toString(), dir = dir, items = emptyList(), createdAt = stamp)
    }

    /** 把 [items] 的当前顺序写回 `meta.json`（排序、删除都走它）。 */
    fun writeMeta(group: RasterGroup) {
        runCatching {
            group.dir.mkdirs()
            val arr = group.items.map { it }
            val o = JSONObject()
                .put("version", META_VERSION)
                .put("id", group.id)
                .put("createdAt", group.createdAt)
                .put("items", org.json.JSONArray(arr))
                .put("mirror", group.mirror)
                .put("video", group.video ?: "")
                .put("videoDepth", group.videoDepth)
                .put("videoDurationMs", group.videoDurationMs)
            File(group.dir, META).writeText(o.toString())
        }.onFailure {
            Log.w(TAG, "写 meta 失败：${it.message}")
        }
    }

    /** 一次导入的结果：成功的文件名 + 因重复被跳过的张数。 */
    internal data class ImportResult(val added: List<String>, val skipped: Int)

    /**
     * 导入若干张图。
     *
     * 同步阻塞，调用方放 IO 线程。任何一张失败只跳过那一张，不影响其他。
     *
     * ## 去重（2026-11-04 定案：**SHA-256 前 16 位，字节完全相同才算重复**）
     *
     * 历史：先单路 dHash（横向）⇒ 用户选 4 张不同的图被误判 2 张；改成双路 dHash
     * （横 + 纵，32 hex）⇒ 又出现「同一张图的不同调色版被判成一张」。
     *
     * 用户 2026-11-04 明确：**只有真真正正的重复（同一个文件）才算一张**，
     * 「同一张图的不同调色 / 不同时段」理应作为多张图共存。结构哈希（dHash）只看相对明暗、
     * 对整体调色免疫，所以它**永远做不对**这件事 ⇒ 整套退役。
     *
     * 现在用**内容哈希**：SHA-256 流式读一遍取前 16 位 hex（与空间壁纸
     * `SpatialDepth.cacheKey` 同一口径）。同一个文件选两次 ⇒ 相同；调色版 ⇒ 不同。
     *
     * **已知代价（用户 2026-11-04 明确接受）**：微信转发 / 相册导出后重新保存的同一张图，
     * 字节变了 ⇒ **不再判重**。取舍：槽位只有 2~4 个，「错拦」让用户想放的两张只能留一张
     * （更疼）；「漏拦」只是多一张，手动删一下。
     *
     * 指纹直接**编进文件名**，不额外维护映射表 —— 文件被删掉，指纹自然消失，
     * 不会出现「记录说见过、图却已经被删了」的脏数据。
     * ⚠️ 旧格式（32 hex dHash）长度不同 ⇒ [hashOf] 返回 null ⇒ **不参与判重**；
     * 旧组直接清掉重建（用户 2026-11-04：缓存他会清）。
     *
     * ## `keep`
     *
     * 浮页是**事务式**的：移除一张只是从内存列表里拿掉，文件要到点 ✓ 才真删。不传 `keep` 的话，
     * 被移除那张的指纹还在磁盘上 ⇒ 再导入同一张会被判成重复（用户报的 bug）。
     * 调用方把**当前列表里还留着的文件名**传进来，参与判重的就只有真正还在的那些。
     */
    fun import(
        ctx: Context,
        group: RasterGroup,
        uris: List<Uri>,
        keep: Collection<String>? = null,
    ): ImportResult {
        group.dir.mkdirs()
        val keepSet = keep?.toSet()
        // 参与判重的指纹一律从**文件名**读（新格式才认得出，旧 32 hex 自然被排除）。
        val taken = group.dir.listFiles()
            ?.filter {
                it.isFile && it.name.startsWith(PREFIX) && (keepSet == null || it.name in keepSet)
            }
            ?.mapNotNull { hashOf(it.name) }
            ?.toMutableList()
            ?: mutableListOf()
        val added = ArrayList<String>(uris.size)
        var skipped = 0
        for (uri in uris) {
            // 内容哈希：流式读整份字节，不解码（比 dHash 那条路还快，且判据是确定的）。
            val fp = sha16(ctx, uri)
            if (fp == null) {
                skipped++
                continue
            }
            // **精确相等**，没有容差。同一个文件 ⇒ 相同；调色 / 重编码 ⇒ 不同。
            if (fp in taken) {
                skipped++
                continue
            }
            val ext = extensionOf(ctx, uri)
            val name = "$PREFIX${System.currentTimeMillis()}_$fp.$ext"
            // ⚠️ **原图字节原样落盘**（2026-11-04 用户要求）：不解码、不缩放、不重编码。
            //    景深主体要拿它去喂 AICR 抠图，任何一次 JPEG 重编码都会让主体边缘变糊、
            //    细发丝直接丢掉。显示侧本来就走 `inSampleSize` 采样，存多大都不影响性能。
            val ok = copyTo(ctx, uri, File(group.dir, name))
            if (ok) {
                added += name
                taken += fp
            } else {
                skipped++
            }
        }
        return ImportResult(added, skipped)
    }

    /** 把 uri 的**原始字节**复制进组目录（不解码、不重编码）。 */
    private fun copyTo(ctx: Context, uri: Uri, out: File): Boolean = runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            out.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
        } != null
    }.onFailure { Log.w(TAG, "复制失败 $uri：${it.message}") }.getOrDefault(false)

    /** 从 mime 推扩展名（HEIC / PNG 原样保留）；拿不到就当 jpg。 */
    private fun extensionOf(ctx: Context, uri: Uri): String {
        val sub = runCatching { ctx.contentResolver.getType(uri) }.getOrNull()
            ?.substringAfterLast('/')
            ?.lowercase()
        return when (sub) {
            "jpeg" -> "jpg"
            "jpg", "png", "webp", "heic", "heif", "avif", "bmp", "gif" -> sub
            else -> "jpg"
        }
    }

    /** 删除一张图（连它的遮罩一起）。 */
    fun deleteItem(group: RasterGroup, name: String) {
        runCatching { File(group.dir, name).delete() }
        runCatching { group.subjectFileOf(name).delete() }
        // 旧格式的灰度遮罩（v1.7.8 之前）顺手清掉，留着也没用。
        runCatching { File(group.dir, "$name.mask.png").delete() }
    }

    /** 删除整个组（目录连同里面的图）。 */
    fun deleteGroup(group: RasterGroup) {
        runCatching { group.dir.deleteRecursively() }
            .onFailure { Log.w(TAG, "删组失败：${it.message}") }
    }

    /** 删除**所有**组（整个 `files/raster/` 连根拔掉，含遮罩缓存），返回删掉的组数。 */
    fun deleteAll(ctx: Context): Int {
        val n = runCatching { root(ctx).listFiles()?.count { it.isDirectory } ?: 0 }.getOrDefault(0)
        runCatching { root(ctx).deleteRecursively() }
            .onFailure { Log.w(TAG, "清空失败：${it.message}") }
        return n
    }

    /**
     * 存一张**主体抠像**（RGBA PNG，覆盖写）。
     *
     * 存 PNG 不存 JPEG：alpha 通道是轮廓本身，JPEG 会把它糊掉。
     */
    /**
     * 用户手动导入的「遮罩 / 主体」是什么类型（2026-11-04）。
     *
     * 渲染侧只认 `<name>.subject.png`（RGBA 主体），所以遮罩要先合成 —— 见 [applySubject]。
     */
    enum class SubjectKind {
        /** RGBA 抠像主体：有透明区域、也有颜色 ⇒ 直接缩放存。 */
        SUBJECT,

        /** 灰度遮罩（无颜色）：合成成主体。可能带 alpha（见 [maskOf]）。 */
        MASK,

        /** 既不是灰度、也没有透明区域 ⇒ 无法判定，拒绝。 */
        INVALID,
    }

    /** 导入前的探测结果：源尺寸 / 原图尺寸 / 判定类型。 */
    data class SubjectProbe(
        val srcW: Int,
        val srcH: Int,
        val dstW: Int,
        val dstH: Int,
        val kind: SubjectKind,
    ) {
        /** 尺寸是否与原图一致（不一致要弹「尺寸与壁纸不一致」）。 */
        val sizeMatch: Boolean get() = srcW == dstW && srcH == dstH
    }

    /**
     * 探测用户选的那张图是**遮罩**还是**主体**（只读，不落盘；IO 线程调用）。
     *
     * 判定规则（2026-11-04 用户定，两条一起用）：
     * * **有透明区域**（`alpha < 250` 的像素 > 0.1%）⇒ 已经是抠好的主体；
     * * **有颜色**（`max(|r−g|,|g−b|,|r−b|) > 8` 的像素 > 1%）⇒ 不是灰度。
     *
     * | 有 alpha | 有颜色 | 结论 |
     * |---|---|---|
     * | ✅ | ✅ | [SubjectKind.SUBJECT]（直接存） |
     * | ✅ | ❌ | [SubjectKind.MASK]（灰度存成了 RGBA，用灰度/alpha 当遮罩） |
     * | ❌ | ❌ | [SubjectKind.MASK]（灰度遮罩） |
     * | ❌ | ✅ | [SubjectKind.INVALID] ⇒ 提示「无法检测出该图片为遮罩或主体」 |
     *
     * 采样短边 [PROBE_SHORT_SIDE]（不读全图）；任一读取失败返回 null。
     */
    fun probeSubject(ctx: Context, group: RasterGroup, name: String, uri: Uri): SubjectProbe? =
        runCatching {
            val orig = File(group.dir, name)
            if (!orig.isFile) return null
            val dstW = boundsOf(orig)?.first ?: return null
            val dstH = boundsOf(orig)?.second ?: return null
            val srcBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, srcBounds)
            }
            val srcW = srcBounds.outWidth
            val srcH = srcBounds.outHeight
            if (dstW <= 0 || dstH <= 0 || srcW <= 0 || srcH <= 0) return null

            val sample = decodeSampled(ctx, uri, PROBE_SHORT_SIDE) ?: return null
            val kind = classify(sample)
            sample.recycle()
            SubjectProbe(srcW, srcH, dstW, dstH, kind)
        }.onFailure { Log.w(TAG, "探测遮罩失败：${it.message}") }.getOrNull()

    /**
     * 把用户选的图**存成主体**（`<name>.subject.png`，IO 线程调用）。
     *
     * * [SubjectKind.SUBJECT]：缩放到与原图同比例的工作尺寸后直接存；
     * * [SubjectKind.MASK]：先定遮罩来源（灰度有层次就用灰度，否则用 alpha），
     *   再走 [MaskComposer.compose] 合成 —— 与**锁屏遮罩替换是同一套**（黑→透明、白→保留）。
     *
     * 工作尺寸 = 短边 [WORK_SHORT_SIDE]（≥ 屏幕短边，够 1:1 渲染；不把 2802×4830 整幅解进内存）。
     * 宽高比与原图一致 ⇒ 渲染侧按同一 cover 参数裁到屏幕，不会错位。
     */
    fun applySubject(
        ctx: Context,
        group: RasterGroup,
        name: String,
        uri: Uri,
        kind: SubjectKind,
    ): Boolean = runCatching {
        if (kind == SubjectKind.INVALID) return false
        val orig = File(group.dir, name)
        if (!orig.isFile) return false
        val wallpaper = decodeSampled(orig, WORK_SHORT_SIDE) ?: return false
        val chosen = decodeSampled(ctx, uri, WORK_SHORT_SIDE) ?: run {
            wallpaper.recycle()
            return false
        }
        val out = when (kind) {
            SubjectKind.SUBJECT -> {
                val scaled = Bitmap.createScaledBitmap(
                    chosen, wallpaper.width, wallpaper.height, true,
                )
                if (scaled !== chosen) chosen.recycle()
                scaled
            }
            else -> {
                val mask = maskOf(chosen)
                val composed = MaskComposer.compose(wallpaper, mask)
                if (mask !== chosen) mask.recycle()
                chosen.recycle()
                composed
            }
        }
        wallpaper.recycle()
        val ok = saveSubject(group, name, out)
        out.recycle()
        ok
    }.onFailure { Log.w(TAG, "导入遮罩失败：${it.message}") }.getOrDefault(false)

    /**
     * **通用版探测**：目标换成任意壁纸文件（Alive 用，2026-11-08）。
     *
     * 判据、采样尺寸、返回结构都与 [probeSubject] 完全一致，只是不依赖 `RasterGroup`。
     */
    fun probeSubjectOf(ctx: Context, target: File, uri: Uri): SubjectProbe? =
        runCatching {
            if (!target.isFile) return null
            val dstW = boundsOf(target)?.first ?: return null
            val dstH = boundsOf(target)?.second ?: return null
            val srcBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, srcBounds)
            }
            val srcW = srcBounds.outWidth
            val srcH = srcBounds.outHeight
            if (dstW <= 0 || dstH <= 0 || srcW <= 0 || srcH <= 0) return null
            val sample = decodeSampled(ctx, uri, PROBE_SHORT_SIDE) ?: return null
            val kind = classify(sample)
            sample.recycle()
            SubjectProbe(srcW, srcH, dstW, dstH, kind)
        }.onFailure { Log.w(TAG, "探测遮罩失败：${it.message}") }.getOrNull()

    /**
     * **通用版导入**：把用户选的图存成**主体**，直接写到 [out]（Alive 用）。
     *
     * * [SubjectKind.SUBJECT]：缩放到与原图同尺寸后存；
     * * [SubjectKind.MASK]：`maskOf` 定遮罩来源 → [MaskComposer.compose] 合成（黑→透明、白→保留）。
     *
     * 与 [applySubject] 同一套算法，只是输出路径由调用方给。
     */
    fun applySubjectOf(
        ctx: Context,
        target: File,
        uri: Uri,
        kind: SubjectKind,
        out: File,
    ): Boolean = runCatching {
        if (kind == SubjectKind.INVALID) return false
        if (!target.isFile) return false
        val wallpaper = decodeSampled(target, WORK_SHORT_SIDE) ?: return false
        val chosen = decodeSampled(ctx, uri, WORK_SHORT_SIDE) ?: run {
            wallpaper.recycle()
            return false
        }
        val result = when (kind) {
            SubjectKind.SUBJECT -> {
                val scaled = Bitmap.createScaledBitmap(
                    chosen, wallpaper.width, wallpaper.height, true,
                )
                if (scaled !== chosen) chosen.recycle()
                scaled
            }
            else -> {
                val mask = maskOf(chosen)
                val composed = MaskComposer.compose(wallpaper, mask)
                if (mask !== chosen) mask.recycle()
                chosen.recycle()
                composed
            }
        }
        wallpaper.recycle()
        val ok = out.outputStream().use {
            result.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        result.recycle()
        ok && out.isFile
    }.onFailure { Log.w(TAG, "导入遮罩失败：${it.message}") }.getOrDefault(false)

    /** 读文件尺寸（只读 bounds）。 */
    private fun boundsOf(f: File): Pair<Int, Int>? = runCatching {
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, b)
        if (b.outWidth <= 0 || b.outHeight <= 0) null else b.outWidth to b.outHeight
    }.getOrNull()

    /**
     * 只判「这张图是主体还是遮罩」—— 锁屏遮罩页选完图后调它（IO 线程）。
     *
     * 判据与光栅的组合编辑**完全同一套**（[classify] 的两条规则），只是不需要和壁纸比尺寸：
     * 锁屏遮罩那条链只要一张图，钩子侧会自己按 alpha 合成白剪影。
     */
    fun probeKind(file: File): SubjectKind = runCatching {
        val sample = decodeSampled(file, PROBE_SHORT_SIDE) ?: return SubjectKind.INVALID
        val kind = classify(sample)
        sample.recycle()
        kind
    }.onFailure { Log.w(TAG, "判定主体/遮罩失败：${it.message}") }.getOrDefault(SubjectKind.INVALID)

    /** 采样分类（见 [probeSubject] 的规则表）。 */
    internal fun classify(bmp: Bitmap): SubjectKind {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return SubjectKind.INVALID
        val stepX = (w / 256).coerceAtLeast(1)
        val stepY = (h / 256).coerceAtLeast(1)
        var total = 0
        var alphaCount = 0
        var colorCount = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val c = bmp.getPixel(x, y)
                val a = (c ushr 24) and 0xFF
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                if (a < 250) alphaCount++
                if (abs(r - g) > 8 || abs(g - b) > 8 || abs(r - b) > 8) colorCount++
                total++
                x += stepX
            }
            y += stepY
        }
        if (total == 0) return SubjectKind.INVALID
        val hasAlpha = alphaCount > total * 0.001f
        val hasColor = colorCount > total * 0.01f
        return when {
            hasAlpha && hasColor -> SubjectKind.SUBJECT
            hasAlpha -> SubjectKind.MASK
            hasColor -> SubjectKind.INVALID
            else -> SubjectKind.MASK
        }
    }

    /**
     * 从一张「灰度/带 alpha」的图里取出遮罩。
     *
     * 优先用**灰度**（有层次时）；灰度几乎是纯白/纯黑、但 alpha 有形状时改用 alpha ——
     * 后者是「主体导出成纯白 RGB + alpha」的常见格式，用灰度会得到全白 ⇒ 主体全覆盖。
     */
    private fun maskOf(bmp: Bitmap): Bitmap {
        val w = bmp.width
        val h = bmp.height
        var minG = 255
        var maxG = 0
        val stepX = (w / 128).coerceAtLeast(1)
        val stepY = (h / 128).coerceAtLeast(1)
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val c = bmp.getPixel(x, y)
                val g = (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
                if (g < minG) minG = g
                if (g > maxG) maxG = g
                x += stepX
            }
            y += stepY
        }
        if (maxG - minG > 8) return bmp

        // 灰度没层次 ⇒ 用 alpha 当遮罩：白 = 不透明（保留），黑 = 透明。
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) {
            val a = (px[i] ushr 24) and 0xFF
            px[i] = (0xFF shl 24) or (a shl 16) or (a shl 8) or a
        }
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }

    /** 从 uri 解码，短边超过 [maxShort] 时按 2 的幂粗降（探测与遮罩导入共用）。 */
    private fun decodeSampled(ctx: Context, uri: Uri, maxShort: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        (ctx.contentResolver.openInputStream(uri) ?: return null).use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        val sw = bounds.outWidth
        val sh = bounds.outHeight
        if (sw <= 0 || sh <= 0) return null
        var sample = 1
        while (min(sw, sh) / (sample * 2) >= maxShort) sample *= 2
        (ctx.contentResolver.openInputStream(uri) ?: return null).use {
            BitmapFactory.decodeStream(
                it,
                null,
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                },
            )
        }
    }.getOrNull()

    fun saveSubject(group: RasterGroup, name: String, subject: Bitmap): Boolean = runCatching {
        group.subjectFileOf(name).outputStream()
            .use { subject.compress(Bitmap.CompressFormat.PNG, 100, it) }
        true
    }.getOrElse {
        Log.w(TAG, "存主体失败：${it.message}")
        false
    }

    /** 读一张主体抠像；没有返回 null。 */
    fun loadSubject(group: RasterGroup, name: String): Bitmap? = runCatching {
        val f = group.subjectFileOf(name)
        if (!f.isFile) null else BitmapFactory.decodeFile(f.absolutePath)
    }.getOrNull()

    /** 删一张主体抠像（连旧格式的灰度遮罩一起）。返回是否真的删掉了东西。 */
    fun deleteSubject(group: RasterGroup, name: String): Boolean {
        val a = runCatching { group.subjectFileOf(name).delete() }.getOrDefault(false)
        val b = runCatching { File(group.dir, "$name.mask.png").delete() }.getOrDefault(false)
        return a || b
    }

    // ───────────────────────── 视频光栅（2026-11-28）─────────────────────────

    /** 视频导入结果。[error] 非空时其余字段无意义。 */
    internal data class VideoImport(
        /** 落盘文件名（组目录内，形如 `vid_<ts>.mp4`）。 */
        val name: String,
        val durationMs: Long,
        val width: Int,
        val height: Int,
        /** 首帧封面（调用方负责写盘 / 回收）。 */
        val cover: Bitmap?,
        val error: String? = null,
    )

    /**
     * 导入一个视频：**按裁剪区间容器级截取 + 抽首帧封面**。
     *
     * 为什么是容器级截取（`MediaExtractor` + `MediaMuxer`，不重编码）：
     * 秒级完成，不需要 `MediaCodec` 那一整套。
     *
     * 区间由裁剪页（`VideoTrimActivity`）给出：`trimOutMs - trimInMs` 夹在
     * [MIN_VIDEO_MS]~[MAX_VIDEO_MS] 之间。缺省 0~[MAX_VIDEO_MS] 等于「取前 6 秒」。
     *
     * ⚠️ 音频轨**一律丢弃**（`MediaMuxer` 只 addTrack 视频）⇒ 壁纸永远无声。
     *
     * 文件名带时间戳（`vid_<ts>.mp4`）而不是固定名：换视频时旧的一套必须留着回滚
     * （用户可能点 ✕ 取消），清理推迟到 ✔ 保存（见 `RasterGroupSheet.finish`）。
     */
    fun importVideo(
        ctx: Context,
        group: RasterGroup,
        uri: Uri,
        trimInMs: Long = 0L,
        trimOutMs: Long = MAX_VIDEO_MS,
        crop: SpatialCrop.Crop = SpatialCrop.DEFAULT,
    ): VideoImport {
        val meta = VideoCropTranscoder.probe(ctx, uri)
            ?: return VideoImport("", 0, 0, 0, null, "读不到视频信息")
        if (!meta.valid) return VideoImport("", meta.durationMs, 0, 0, null, "视频没有画面轨")
        if (meta.durationMs < MIN_VIDEO_MS) {
            return VideoImport("", meta.durationMs, meta.dispW, meta.dispH, null, "视频太短（至少 1 秒）")
        }

        // 区间夹在 [0, 原片时长] 内，且至少 1 秒（裁剪页已经夹过，这里再兜一层 —— 传进来的
        // 可能是旧调用方或异常值）。
        val inMs = trimInMs.coerceIn(0L, (meta.durationMs - MIN_VIDEO_MS).coerceAtLeast(0L))
        val outMs = trimOutMs.coerceIn(
            inMs + MIN_VIDEO_MS,
            minOf(meta.durationMs, inMs + MAX_VIDEO_MS),
        )
        val spanMs = outMs - inMs

        // 输出框 = 屏幕画幅（预览卡与最终壁纸都是这个比例），上限也取屏幕分辨率
        // ⇒ 更大的源分辨率在这里就被压掉，后面 kf / 景深 / alpha 全部按新尺寸走。
        val (scrW, scrH) = screenSizeOf(ctx)
        VideoCropTranscoder.setScreenSize(scrW, scrH)
        val (hx, hy) = VideoCropTranscoder.coverHalf(meta.dispW, meta.dispH, scrW, scrH)
        val zoom = crop.zoom.coerceIn(SpatialCrop.ZOOM_MIN, SpatialCrop.ZOOM_MAX)
        val cropW = (meta.dispW * 2f * hx / zoom).roundToInt().coerceAtLeast(2)
        val cropH = (meta.dispH * 2f * hy / zoom).roundToInt().coerceAtLeast(2)
        val (outW, outH) = VideoCropTranscoder.outputSize(cropW, cropH, scrW, scrH)

        group.dir.mkdirs()
        val name = "$VIDEO_PREFIX${System.currentTimeMillis()}.mp4"
        val dst = File(group.dir, name)
        // 2026-11-29：**不再 remux，改成重编码**（要改画幅就必须过一遍 GL）。
        // 耗时从「毫秒」变成「2~4 秒」，换来后续每一步的输入都变小。
        val r = runCatching {
            VideoCropTranscoder.transcode(ctx, uri, dst, inMs, outMs, meta, crop, outW, outH)
        }.getOrElse { t ->
            // 2026-11-29：`transcode` **不该**抛（内部 `runOnce` 已 catch(Throwable) 并转成
            // `Result.msg`）。真抛了说明是它之外的问题，而用户看到的 toast 只有 message、
            // 没有类名也没有 HEVC/AVC 前缀 —— 光凭 toast 定位不了，这里把栈落到 run_log.txt。
            RunLog.append(
                ctx,
                "光栅壁纸 · 视频裁剪（transcode 抛出）",
                listOf(
                    "源=$uri",
                    "区间=$inMs~$outMs  输出=${outW}x$outH  crop=${crop.cx},${crop.cy},z${crop.zoom}",
                    "源尺寸=${meta.dispW}x${meta.dispH}（编码 ${meta.encW}x${meta.encH}，rot=${meta.rotation}）",
                    t.stackTraceToString(),
                ),
                ok = false,
            )
            VideoCropTranscoder.Result(false, msg = t.message ?: "未知异常")
        }
        if (!r.ok) {
            runCatching { dst.delete() }
            return VideoImport("", meta.durationMs, meta.dispW, meta.dispH, null, "裁剪失败：${r.msg}")
        }
        val cover = runCatching { firstFrame(dst) }.getOrNull()
        if (cover == null) {
            runCatching { dst.delete() }
            return VideoImport(
                name, meta.durationMs, r.width, r.height, null, "视频解不出首帧（编码不支持？）",
            )
        }
        // 时长报**截出来的那段**（不是原片）—— 二级页胶囊「视频 Xs」要显示它
        return VideoImport(name, spanMs, r.width, r.height, cover)
    }

    /** 整块显示区尺寸（含状态栏/导航栏）—— 输出框比例与分辨率上限都按它。 */
    private fun screenSizeOf(ctx: Context): Pair<Int, Int> = runCatching {
        val b = ctx.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        b.width() to b.height()
    }.getOrElse {
        val dm = ctx.resources.displayMetrics
        dm.widthPixels to dm.heightPixels
    }

    /** 取视频第一帧（封面用）。 */
    private fun firstFrame(video: File): Bitmap? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(video.absolutePath)
            mmr.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } finally {
            runCatching { mmr.release() }
        }
    }

    /**
     * 写视频封面：**两份**（2026-11-30）。
     *
     * * `<video>.cover.jpg` —— 短边 [CARD_SHORT_SIDE]（540），卡片流用（32×56dp，够用且省内存）；
     * * `<video>.cover_hi.jpg` —— 短边 [HOME_COVER_SHORT_SIDE]（1200 = 屏幕短边），
     *   主页「背景同步应用状态」铺满 1200×2670 用。
     *
     * 两份都由同一张 [frame] 缩放，不额外解码；任一写失败都算失败（调用方会删整套）。
     */
    fun saveVideoCover(group: RasterGroup, video: String, frame: Bitmap): Boolean {
        val out = group.coverFileOf(video) ?: return false
        val hi = group.coverHiFileOf(video) ?: return false
        val a = writeJpeg(frame, out, CARD_SHORT_SIDE)
        val b = writeJpeg(frame, hi, HOME_COVER_SHORT_SIDE)
        return a && b
    }

    /** 按短边 [shortSide] 缩到不超过原尺寸，再存 JPEG 90。 */
    private fun writeJpeg(frame: Bitmap, out: File, shortSide: Int): Boolean = runCatching {
        val short = min(frame.width, frame.height)
        val scale = shortSide.toFloat() / short
        val bmp = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                frame,
                (frame.width * scale).roundToInt().coerceAtLeast(1),
                (frame.height * scale).roundToInt().coerceAtLeast(1),
                true,
            )
        } else {
            frame
        }
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        if (bmp !== frame) bmp.recycle()
        out.isFile && out.length() > 0
    }.getOrDefault(false)

    /** 把一个视频的**全套**（本体 / 景深 / alpha / 全关键帧 / 索引 / 封面）全删掉。 */
    fun deleteVideoFiles(group: RasterGroup, video: String) {
        runCatching { File(group.dir, video).delete() }
        runCatching { group.depthFileOf(video)?.delete() }
        runCatching { group.alphaFileOf(video)?.delete() }
        runCatching { group.alphaIndexFileOf(video)?.delete() }
        val kf = group.keyframeFileOf(video)
        runCatching { kf?.delete() }
        // ⚠️ 索引必须一起删（2026-11-29）：只删 `kf.mp4` 会留下孤儿 `.kf.idx`，
        //    换视频后如果新视频恰好用了同名 kf（不会）倒无所谓，但目录会越积越脏，
        //    而且 `isIndexV2` 判据读到残留索引会误判"已优化"。
        runCatching { kf?.let { KeyframeTranscoder.indexFileOf(it).delete() } }
        runCatching { group.coverFileOf(video)?.delete() }
        runCatching { group.coverHiFileOf(video)?.delete() }
    }

    /**
     * 删景深数据（`alpha.mp4` **和**可能残留的 `depth.mp4`），视频本体与封面保留。
     *
     * 2026-11-30 起正常流程下 depth 在 alpha 产出后就删了，这里保留删除动作只为兜两种残留：
     * ① alpha 转码失败后 depth 留在盘上；② 旧版本算过、还没清过的组。
     * 两个一起删：只删 depth 的话 `alpha.mp4` 还在，渲染链会继续用旧的 alpha。
     */
    fun deleteVideoDepth(group: RasterGroup): Boolean = runCatching {
        val a = group.depthFileOf()?.delete() == true
        val b = group.alphaFileOf()?.delete() == true
        val c = group.alphaIndexFileOf()?.delete() == true
        a || b || c
    }.getOrDefault(false)

    /**
     * 把 `<video>.depth.mp4` 转成灰度 alpha 视频（`<video>.alpha.mp4`，2026-11-28）。
     *
     * 纯 Kotlin 解码（RLE）+ MediaCodec 编码，不依赖任何 native 库 ——
     * 算法与格式见 [DepthVideoTranscoder]。
     *
     * **阻塞**，调用方必须在 IO 线程。
     */
    fun buildAlphaVideo(
        group: RasterGroup,
        video: String,
        allKeyframes: Boolean = false,
        source: File? = group.depthFileOf(video),
    ): DepthVideoTranscoder.Result {
        val depth = source
            ?: return DepthVideoTranscoder.Result(false, 0, 0, 0, "组路径异常")
        if (!depth.isFile) return DepthVideoTranscoder.Result(false, 0, 0, 0, "景深文件不存在")
        val out = group.alphaFileOf(video)
            ?: return DepthVideoTranscoder.Result(false, 0, 0, 0, "组路径异常")
        val r = DepthVideoTranscoder.transcode(depth, out, allKeyframes)
        // 全关键帧的 alpha 也写一份样本索引 ⇒ 渲染器能直读，倒放才不会被它拖慢
        if (r.ok && allKeyframes) {
            runCatching { KeyframeTranscoder.writeIndex(out, group.alphaIndexFileOf(video)!!) }
        }
        return r
    }

    /**
     * 请求 aod 生成视频景深（2026-11-28）。
     *
     * **为什么必须绕 aod**：`com.xiaomi.aiservice` 有一份包名白名单
     *（`shared_prefs/authorize.xml`），里面只有 `com.miui.aod` 这些系统应用。
     * 我们的 app 直接调会被静默拒绝：`isSupport()` 返回 false，硬调 `segmentByFd()`
     * 也只拿到 specCode=0 然后不处理、不回调。
     *
     * **为什么交换目录必须用外部**：内部私有目录 `/data/user/0/<pkg>` 是 `drwx------`，
     * aod（uid 1000）在 DAC 层就进不去；而 aod 有 `MANAGE_EXTERNAL_STORAGE`，
     * 外部专属目录双方都能读写。
     *
     * ⚠️ 阻塞调用：调用方必须在 IO 线程，最长等 [VIDEO_DEPTH_TIMEOUT_MS]。
     *
     * @return null = 成功；非空 = 给用户看的失败原因。
     */
    fun requestVideoDepth(ctx: Context, group: RasterGroup, video: String, output: RasterGroup = group): String? {
        // 源：**全 I 帧**（2026-11-29 起裁剪直出，`kfOrMain` 对旧数据仍优先 `.kf.mp4`）。
        // 全 I 帧没有 P/B 依赖链、每帧独立解码 ⇒ 喂 `video_segment` 比普通 GOP 快。
        val src = group.keyframeFileOf(video)?.takeIf { it.isFile } ?: File(group.dir, video)
        if (!src.isFile) return "源视频不存在"
        val t0 = System.currentTimeMillis()
        // 交换目录换成 `Android/media/<pkg>`（2026-12-02）：
        // `Android/data/<pkg>` 在系统升级后对其它应用**不可达**（即使 aod 有
        // MANAGE_EXTERNAL_STORAGE）⇒ aod 的 `listFiles` 一直返回 null、worker 静默空转。
        // `Android/media` 是 Android 11+ 特意保留的公开区，双方都能读写。
        val mediaRoot = ctx.getExternalMediaDirs()?.firstOrNull() ?: return "外部存储不可用"
        val dir = File(mediaRoot, "vseg")
        if (!dir.isDirectory && !dir.mkdirs()) return "无法创建交换目录"
        // 清残留（2026-12-02）：aod 可能在 App 超时之后才写完产物，目录里会攒下 60MB+ 的
        // 孤儿 `_in.mp4` / `_depth.mp4`（用户实测「只生成一次却有两个 depth」就是两轮 token
        // 各写了一份）。只清 10 分钟前的，正在处理的绝不碰。
        runCatching {
            val cutoff = System.currentTimeMillis() - RESIDUE_TTL_MS
            dir.listFiles { f ->
                f.isFile && f.lastModified() < cutoff &&
                    (f.name.endsWith("_in.mp4") || f.name.endsWith("_depth.mp4"))
            }?.forEach { it.delete() }
        }

        var lastErr = "超时：aod 侧没有响应"
        // 记录每轮「aod 是否就绪」：root 唤醒这条链到底通不通，失败时也能事后看。
        val notes = ArrayList<String>(MAX_DEPTH_ROUNDS + 1)
        val deadlineAll = System.currentTimeMillis() + VIDEO_DEPTH_TIMEOUT_MS
        for (round in 1..MAX_DEPTH_ROUNDS) {
            if (System.currentTimeMillis() >= deadlineAll) break
            // 每轮换 token：aod 的文件监听只认**新文件名**，同名重写不会重新触发。
            val token = "${System.currentTimeMillis()}_${(0..999).random()}"
            val inFile = File(dir, "${token}_in.mp4")
            val outFile = File(dir, "${token}_depth.mp4")
            val req = File(dir, "$token.json")
            val result = File(dir, "${token}_result.json")
            var settled = false
            try {
                // ① 先把 aod 主进程叫起来。**叫醒 ≠ 按住**（oom_score_adj 写不了，见 AodKeepAlive），
                //    所以整段是「拉起 → 发请求 → 超时再来一轮」。
                val ready = AodKeepAlive.ensure()
                notes.add("第 $round 轮：aod ${if (ready) "就绪" else "未起来"}")
                // ② 源视频复制到外部：aod 进不去我们的私有目录。
                src.copyTo(inFile, overwrite = true)
                val payload = JSONObject()
                    .put("token", token)
                    .put("in", inFile.name)
                    .put("out", outFile.name)
                // 先写 .tmp 再 rename：aod 只认 `.json`，避免读到写了一半的文件。
                val tmp = File(dir, "$token.tmp")
                tmp.writeText(payload.toString())
                if (!tmp.renameTo(req)) return "请求写入失败（磁盘不可写？）"

                val roundDeadline = minOf(deadlineAll, System.currentTimeMillis() + DEPTH_ROUND_MS)
                while (System.currentTimeMillis() < roundDeadline) {
                    if (result.isFile) {
                        val r = runCatching { JSONObject(result.readText()) }.getOrNull()
                        if (r != null && r.optString("token") == token) {
                            if (!r.optBoolean("ok")) {
                                lastErr = r.optString("msg").ifEmpty { "生成失败（aod 未给出原因）" }
                                settled = true
                                break
                            }
                            val dst = output.depthFileOf(video) ?: return "组路径异常"
                            if (!outFile.isFile || outFile.length() == 0L) {
                                lastErr = "产物为空"
                                settled = true
                                break
                            }
                            // ⚠️ 用 **mv** 而不是 cp（2026-12-02 用户要求）：交换目录里的产物
                            // 本来就是一次性的，cp 会让它在 `Android/media` 里残留到 10 分钟清理
                            // 窗口才被删（62MB × N）。mv 直接搬走，源文件当场消失。
                            //
                            // mv 跨文件系统时会退化成 copy+unlink，效果一致；权限原样带过来
                            // （0660，属主 AI 服务），所以仍要 chmod 666 —— 否则 App 侧
                            // `MediaExtractor` 报「Failed to instantiate extractor」。
                            val cp = RootShell.run(
                                "mv -f '${outFile.absolutePath}' '${dst.absolutePath}'" +
                                    " && chmod 666 '${dst.absolutePath}'",
                            )
                            if (!cp.ok || !dst.isFile || dst.length() == 0L) {
                                lastErr = "产物复制失败：${cp.output.take(100)}"
                                settled = true
                                break
                            }
                            RunLog.append(
                                ctx,
                                "光栅壁纸 · 视频景深（第 $round 轮成功）",
                                listOf(
                                    "耗时 ${System.currentTimeMillis() - t0} ms",
                                    "源 ${src.name}（${src.length() / 1024} KB）",
                                ),
                            )
                            return if (dst.isFile) null else "产物写入失败"
                        }
                    }
                    Thread.sleep(250)
                }
                if (!settled) lastErr = "第 $round 轮超时（aod 未给出结果）"
            } catch (t: Throwable) {
                lastErr = "请求失败：${t.message}"
            } finally {
                runCatching { req.delete() }
                runCatching { result.delete() }
                runCatching { inFile.delete() }
                runCatching { outFile.delete() }
            }
        }
        RunLog.append(
            ctx,
            "光栅壁纸 · 视频景深（失败）",
            listOf("源 ${src.name}（${src.length() / 1024} KB）", lastErr) + notes,
            ok = false,
        )
        return lastErr
    }

    /** 景深请求最多尝试几轮（每轮都会重新叫醒 aod）。 */
    private const val MAX_DEPTH_ROUNDS = 2

    /** 交换目录里孤儿产物的存活期：超过这个时间还没被取走的 `_in/_depth.mp4` 一律清掉。 */
    private const val RESIDUE_TTL_MS = 10 * 60_000L

    /**
     * 单轮等结果的上限。
     *
     * 用户实测：**成功那次的真实耗时约 25 秒**（1200×2670、6 秒素材），且随内容复杂度与
     * 设备性能浮动 ⇒ 给到 45 秒。之前的 12 秒比"已知成功耗时"还短，每轮都在算到一半时
     * 被打断、换新 token 重来，永远跑不完（2026-11-30 修）。
     */
    private const val DEPTH_ROUND_MS = 45_000L

    /**
     * 等 aod 生成视频景深的**总**时间上限。
     *
     * 2 轮 × 45 秒 + 叫醒开销。宁可让用户多等，也不要在他看着「处理中…」时把还在算的
     * 任务打断 —— 换 token 重发等于让 aod 从头再来。
     */
    private const val VIDEO_DEPTH_TIMEOUT_MS = 100_000L

    /** 卡片封面（按短边 [CARD_SHORT_SIDE] 采样）。 */
    /**
     * 卡片封面。
     *
     * @param src 归一化源矩形（0..1）。非空时**按它裁一刀**再返回（空间壁纸的「显示区域」，
     *   2026-11-05）；null = 整幅。裁失败就退回整幅，绝不返回 null（否则卡片空白）。
     */
    fun decodeCard(file: File, src: RectF? = null, shortSide: Int = CARD_SHORT_SIDE): Bitmap? {
        val full = decodeSampled(file, shortSide) ?: return null
        if (src == null) return full
        return runCatching {
            val w = full.width
            val h = full.height
            val l = (src.left * w).roundToInt().coerceIn(0, w - 1)
            val t = (src.top * h).roundToInt().coerceIn(0, h - 1)
            val r = (src.right * w).roundToInt().coerceIn(l + 1, w)
            val b = (src.bottom * h).roundToInt().coerceIn(t + 1, h)
            val outW = r - l
            val outH = b - t
            val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            android.graphics.Canvas(out).drawBitmap(
                full,
                android.graphics.Rect(l, t, r, b),
                android.graphics.Rect(0, 0, outW, outH),
                android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG),
            )
            full.recycle()
            out
        }.getOrElse {
            Log.w(TAG, "裁封面失败：${it.message}")
            full
        }
    }

    /**
     * 兜底用：`AicrVision.segmentFile()` 直送原图失败时，解一份够大的位图再走"PNG 中转"。
     * 短边采到 1200（服务自己会缩到长边 1600），内存约 12MB，不会 OOM。
     */
    fun decodeForMask(file: File): Bitmap? = decodeSampled(file, 1200)

    /**
     * 解码并按短边 [maxShort] 做 `inSampleSize` 采样。
     *
     * 只采样、不做精确缩放：`inSampleSize` 只认 2 的幂，解出来的尺寸会在目标附近浮动，
     * 而显示侧是 `ContentScale.Crop`，多几十像素比多一次重采样更划算。
     */
    private fun decodeSampled(file: File, maxShort: Int): Bitmap? = runCatching {
        if (!file.isFile) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val sw = bounds.outWidth
        val sh = bounds.outHeight
        if (sw <= 0 || sh <= 0) return null
        var sample = 1
        while (min(sw, sh) / (sample * 2) >= maxShort) sample *= 2
        BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            },
        )
    }.onFailure {
        Log.w(TAG, "解码失败 ${file.name}：${it.message}")
    }.getOrNull()

    // ------------------------------------------------------------------ 内部

    /**
     * **内容指纹**：SHA-256 流式读整份字节，取前 [HASH_HEX]（16）位 hex（64 bit）。
     *
     * 与空间壁纸 `SpatialDepth.cacheKey` 同一口径（那边取前 16 位做缓存目录名）。
     * 判据是**字节级完全相同**：同一张图换一次调色 / 重新导出，字节就变了 ⇒ 指纹不同
     * ⇒ 允许作为两张图共存（用户 2026-11-04 明确要求）。
     *
     * 读不到 / 打开失败返回 null（调用方按"跳过这一张"处理）。
     */
    private fun sha16(ctx: Context, uri: Uri): String? = runCatching {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        ctx.contentResolver.openInputStream(uri)?.use { ins ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        } ?: return null
        val hex = StringBuilder(64)
        for (b in md.digest()) hex.append("%02x".format(b))
        hex.substring(0, HASH_HEX)
    }.onFailure {
        Log.w(TAG, "算指纹失败：${it.javaClass.simpleName}: ${it.message}")
    }.getOrNull()

    /**
     * 从文件名里取指纹。
     *
     * 新格式（16 hex）才认；**旧 32 hex dHash 返回 null ⇒ 不参与判重**
     * （用户 2026-11-04 明确旧缓存他会自己清掉重建）。
     */
    private fun hashOf(name: String): String? {
        val h = name.removePrefix(PREFIX).substringAfter('_', "").substringBefore('.')
        return h.takeIf { it.length == HASH_HEX && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
    }

}
