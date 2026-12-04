package com.frederic22.hyperextreme.ui

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger

/**
 * 视频裁剪条用的**低分辨率缩略图**加载器（2026-11-29）。
 *
 * ## 为什么不用渲染链那套解码
 *
 * 渲染链（`IndexedVideoSource` / `KeyframeTranscoder`）解的是**全分辨率原片**，一帧
 * 1200×2670 要 5~8ms，而且必须自己管 Surface/GL。裁剪条只要 56dp 高的缩略图，
 * `MediaMetadataRetriever.getScaledFrameAtTime` 一步到位（内部就是硬件解码 + 缩放），
 * 单帧 10~30ms、几十 KB。
 *
 * ## 为什么要一个**实例池**（2026-11-29 用户报「缩略图加载有点慢」）
 *
 * `MediaMetadataRetriever` **不是线程安全的**，所以第一版用一把 `Mutex` 把所有请求串起来
 * —— 一屏十几格排队 10~30ms × N = 200~500ms，看着就是「一格一格往外冒」。
 * 小米那边是多实例并发，这里同样：**4 个独立实例 + Channel 限流**，一屏降到 50~130ms。
 *
 * 池子里的实例按需创建（第一次用完归还，不预先建 4 个），`setDataSource` 的
 * 20~30ms 只付一次。
 *
 * ## 为什么还要按**同步帧**对齐（2026-11-29 第二轮）
 *
 * `getScaledFrameAtTime` 每次调用都会「seek 到最近的同步帧 → 解码到目标帧」。
 * GOP = 30 的视频，取一格就要解 30 帧；一屏十几格就是几百帧，怎么并发都慢。
 *
 * 但**视觉上能区分的最小粒度本来就是同步帧**：非同步帧拿到的画面是由前面的
 * 同步帧推出来的，而 `OPTION_CLOSEST_SYNC` 最终也只会给到同步帧。
 *
 * 所以先用 `MediaExtractor` 扫一遍**同步帧时间表**（只读索引、不解码，几十毫秒），
 * 请求时把 `timeMs` 对齐到最近的同步帧：
 *
 * | | 改前 | 改后 |
 * |---|---|---|
 * | 一屏 17 格的解码次数 | 17 次（每次 30 帧） | **≤ 同步帧个数**（6 秒片子一般 6~12） |
 * | 单次解码帧数 | 30 | **1** |
 *
 * ## 选区内优先 + 可取消等待（2026-11-29 第三轮）
 *
 * `LazyRow` 只组合可见格，请求先到先得：滚到后段时，前排**已经滚出屏幕**的请求还占着
 * permit，新格子只能排队干等（用户实测「拖到后面就要等」）。
 *
 * 两个手段：
 *
 * 1. **等待必须可取消**：permit 池用 `Channel<Unit>`（`receive()` 挂起且响应取消），
 *    **不能**用 `Semaphore.tryAcquire` —— 那是真阻塞线程，2026-11-29 的裁剪页 ANR 就是它
 *    （`produceState` 的 block 跑在组合线程 = 主线程）。
 * 2. **选区外让路**：[highPending] 统计「选区内还在排队/跑着」的请求数，`> 0` 时选区外的
 *    请求最多主动让 [LOW_WAIT_MS]，选区内先出图。
 *
 * ## 缓存
 *
 * key = `(同步帧时间, 目标高)` —— 带上高是因为旋转屏幕 / 改格子尺寸后同一时刻要不同尺寸的图。
 * 被挤出的位图**不 recycle**：它可能正被某个格子的 `Canvas` 采样（Compose 绘制是异步的）。
 * 几十张 56dp 缩略图不到 1MB，交给 GC。
 */
internal class VideoThumbs(ctx: Context, private val uri: Uri) {

    private val app = ctx.applicationContext ?: ctx

    /** 并发解码路数。3~4 在「铺得快」与「别和预览播放器抢解码器」之间比较平衡。 */
    private val permits = Channel<Unit>(POOL).apply { repeat(POOL) { trySend(Unit) } }

    /**
     * 正在排队/执行的**选区内**请求数。
     *
     * `> 0` 时选区外的请求主动让路（见 [frame] 里的等待）：用户滚到后段时，
     * 前排已经滚出屏幕的请求还占着 permit，新格子只能干等到它们跑完。
     */
    private val highPending = AtomicInteger(0)

    /** 空闲实例（借出后从这个栈里摘掉）。 */
    private val idle = ArrayDeque<MediaMetadataRetriever>()
    private val lock = Any()

    /**
     * 同步帧时间表（ms）。只读索引不解码，`MediaExtractor` 扫 180 个样本是毫秒级。
     * 空数组 = 扫失败，退回不做对齐（功能不受影响，只是慢）。
     */
    private val syncTimes: LongArray by lazy { loadSyncTimes() }

    private val cache = object : LruCache<Long, Bitmap>(64) {
        override fun sizeOf(key: Long, value: Bitmap): Int = 1
        // ⚠️ 不要在 entryRemoved 里 recycle —— 见类注释。
    }

    /**
     * 取 [timeMs] 附近的帧，缩放到 [w]×[h]。**挂起但不阻塞线程**（内部切 IO）。
     *
     * [priority] = 这一格落在选区内。选区内请求会插到选区外前面（选区内先出图），
     * 缓存命中时不受影响（直接返回）。
     *
     * 缓存命中直接返回同一个 Bitmap 实例 —— 调用方**只读不改**，也不许 recycle。
     */
    suspend fun frame(timeMs: Long, w: Int, h: Int, priority: Boolean = false): Bitmap? {
        if (w <= 0 || h <= 0) return null
        // 在**调用方线程**就登记（同步、无阻塞）：这样选区外的请求一进来就能看见
        // 「有高优先级在排队」，不至于因为进 IO 的时机差而抢到 permit。
        if (priority) highPending.incrementAndGet()
        try {
            // ⚠️ **整段在 IO 上**：对齐要用 `syncTimes`（`by lazy` 首次会扫一遍 extractor），
            //    绝不能留在 `produceState` 的组合线程（那是主线程）。
            return withContext(Dispatchers.IO) {
                // 先对齐到同步帧：同一段 GOP 里的所有格子共用一张图（视觉上也本来就一样），
                // 解码次数从「格数」降到「同步帧数」，单次解码也从 30 帧降到 1 帧。
                val src = alignToSync(timeMs.coerceAtLeast(0L))
                val key = keyOf(src, h)
                cache.get(key)?.let { return@withContext it }
                if (!priority) {
                    // 选区内还有排队/在跑的 ⇒ 先让路。最多让 [LOW_WAIT_MS]，
                    // 避免选区一直滚动时外侧永远排不上（拖到哪儿都能看见缩略图）。
                    var waited = 0L
                    while (highPending.get() > 0 && waited < LOW_WAIT_MS) {
                        delay(GIVE_WAY_STEP_MS)
                        waited += GIVE_WAY_STEP_MS
                    }
                }
                // ⚠️ **必须是 `Channel.receive()`，不能是 `Semaphore.tryAcquire`**：
                //    `receive()` 是协程挂起（响应取消，item 滚出屏幕立刻归还排队位），
                //    JUC 的 `tryAcquire` 是真阻塞线程 —— 2026-11-29 的裁剪页 ANR 就是它。
                permits.receive()
                var r: MediaMetadataRetriever? = null
                try {
                    // 局部非空变量：`r` 是可空的，直接进 lambda 会丢 smart cast
                    val ret = obtain() ?: return@withContext null
                    r = ret
                    val bmp = runCatching {
                        ret.getScaledFrameAtTime(
                            src * 1000L,
                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                            w,
                            h,
                        )
                    }.getOrNull()
                    if (bmp != null) cache.put(key, bmp)
                    bmp
                } finally {
                    if (r != null) giveBack(r) else permits.trySend(Unit)
                }
            }
        } finally {
            if (priority) highPending.decrementAndGet()
        }
    }

    /** 扫一遍视频轨的同步帧时间（ms）。**必须跑在 IO 线程**（`by lazy` 首次访问时）。 */
    private fun loadSyncTimes(): LongArray = runCatching {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(app, uri, null)
            var track = -1
            for (i in 0 until ex.trackCount) {
                val f = runCatching { ex.getTrackFormat(i) }.getOrNull() ?: continue
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    track = i
                    break
                }
            }
            if (track < 0) return LongArray(0)
            ex.selectTrack(track)
            val out = ArrayList<Long>(64)
            var t = ex.sampleTime
            while (t >= 0) {
                if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) out.add(t / 1000L)
                if (!ex.advance()) break
                t = ex.sampleTime
            }
            out.toLongArray()
        } finally {
            runCatching { ex.release() }
        }
    }.getOrDefault(LongArray(0))

    /** 把 [t] 对齐到最近的同步帧（二分）。表为空就原样返回。 */
    private fun alignToSync(t: Long): Long {
        val arr = syncTimes
        if (arr.isEmpty()) return t
        if (t <= arr[0]) return arr[0]
        if (t >= arr[arr.size - 1]) return arr[arr.size - 1]
        var lo = 0
        var hi = arr.size - 1
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (arr[mid] < t) lo = mid + 1 else hi = mid
        }
        // lo 是第一个 >= t 的；和前一个比谁更近
        return if (lo > 0 && (t - arr[lo - 1]) <= (arr[lo] - t)) arr[lo - 1] else arr[lo]
    }

    private fun obtain(): MediaMetadataRetriever? {
        synchronized(lock) { idle.pollLast() }?.let { return it }
        return runCatching {
            MediaMetadataRetriever().also { it.setDataSource(app, uri) }
        }.getOrNull()
    }

    private fun giveBack(r: MediaMetadataRetriever) {
        val kept = synchronized(lock) {
            if (idle.size < POOL) {
                idle.addLast(r)
                true
            } else {
                false
            }
        }
        if (!kept) runCatching { r.release() }
        permits.trySend(Unit)
    }

    private fun keyOf(timeMs: Long, h: Int): Long =
        (timeMs.coerceAtLeast(0L) shl 12) or (h.toLong() and 0xFFF)

    fun release() {
        val all = synchronized(lock) {
            val list = idle.toList()
            idle.clear()
            list
        }
        all.forEach { runCatching { it.release() } }
        runCatching { cache.evictAll() }
    }

    private companion object {
        /** 并发实例数。 */
        const val POOL = 4

        /** 选区外请求最多让路多久（毫秒）。让太久会让"滚过去一直空白"。 */
        const val LOW_WAIT_MS = 3000L

        /** 让路检查的轮询步长。 */
        const val GIVE_WAY_STEP_MS = 20L
    }
}

/**
 * 一格的缩略图（Composable 版）。[timeMs] 变化才会重新取帧，旧值会一直显示着不闪。
 *
 * [priority] **不进 `produceState` 的 key**：拖把手时 `trimIn/trimOut` 每帧都在变，
 * 进 key 会让每一格反复取消重发。只在"发起那一刻"读一次就够 —— 帧取回来不会因为
 * 后续优先级变化而作废。
 */
@Composable
internal fun rememberVideoFrame(
    thumbs: VideoThumbs,
    timeMs: Long,
    w: Int,
    h: Int,
    priority: Boolean = false,
): ImageBitmap? {
    val prio = rememberUpdatedState(priority)
    val bmp by produceState<ImageBitmap?>(initialValue = null, timeMs, w, h) {
        if (w <= 0 || h <= 0) return@produceState
        value = thumbs.frame(timeMs, w, h, prio.value)?.asImageBitmap()
    }
    return bmp
}
