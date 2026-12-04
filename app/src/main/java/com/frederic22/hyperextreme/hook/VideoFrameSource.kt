package com.frederic22.hyperextreme.hook

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Surface
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger

/**
 * 视频光栅的**单路帧源**（2026-11-28，第二版：vivo `KFramePlayer` 同构的异步流水线）。
 *
 * ## 第一版为什么卡
 *
 * 第一版把「seek + 从 I 帧解到目标帧」放在 **GL 线程同步执行**。实测一次 **120~157ms**
 * （GOP=30 帧，最坏要从 I 帧顺序解 30 帧），而传感器 50Hz 每 20ms 触发一次 ⇒ 消息队列雪崩，
 * 桌面份的 `drawMount` 也被拖住 ⇒ 日志里 `RASTER 绘制慢 134ms`。
 *
 * 视频本身的解码压力并不大 —— 是**架构把一次解码放大了 30 倍，还堵在渲染线程上**。
 *
 * ## 现在的结构（照 vivo `p123u5/e.java` + `O4/b.java`）
 *
 * ```
 * requestFrame(idx)            ← GL 线程只写一个 volatile，不等待
 *   ▼
 * HandlerThread("he-video-dec-*")
 *   · pump()：需要跳转才 seekTo + flush；否则顺序 advance
 *   · queueInputBuffer(pts = 帧号)        ← 照 vivo：pts 携带任务标记
 *   ▼
 * MediaCodec 异步 Callback
 *   · onOutputBufferAvailable → releaseOutputBuffer(idx, true) 直接渲染进 SurfaceTexture
 *   ▼
 * GL 线程 updateTexture()
 *   · updateTexImage() 是**非阻塞**的：有新帧就换、没有就保持上一帧
 * ```
 *
 * 关键差别：**GL 线程永远不等解码**。解码慢只是让画面跳帧，不会拖住转动。
 *
 * ## 三个仍然要守住的点
 *
 * 1. `updateTexImage()` 必须在 EGL 上下文 current 的线程（GL 线程）。
 * 2. `codec.flush()` **不能在 MediaCodec 的回调调用栈里**调（会死锁）—— 所以
 *    `onInputBufferAvailable` 只入队 + `post` 一个 `pump`，真正的 seek/flush 在队列任务里做。
 * 3. 非目标帧一律 `releaseOutputBuffer(idx, false)`：SurfaceTexture 的 buffer 队列只有两三槽。
 */
internal class VideoFrameSource(
    private val pfd: ParcelFileDescriptor,
    private val label: String,
) : VideoSource {
    private val extractor = MediaExtractor()

    /** 纹理坐标变换（`SurfaceTexture.getTransformMatrix`）—— 处理裁剪 / 翻转 / 对齐 padding。 */
    override val texMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

    override val texId: Int
    override val width: Int
    override val height: Int
    override val frameCount: Int

    /** 每帧的 presentationTimeUs（升序）。长度 = [frameCount]。 */
    val timesUs: LongArray

    private val codec: MediaCodec
    private val surface: Surface
    private val stex: SurfaceTexture

    /** 解码线程（pump / seek / flush 全在这里，绝不碰 GL 线程）。 */
    private val decodeThread = HandlerThread("he-video-dec-${label.hashCode() and 0xffff}")
    private val decodeHandler: Handler

    /** GL 线程写、解码线程读。 */
    @Volatile private var requestedIdx = 0

    /** `requestedIdx` 的初值也是 0，所以第一次 `requestFrame(0)` 不能被"值没变"短路掉。 */
    private var requestedOnce = false

    /** 当前纹理里躺着的是哪一帧（−1 = 还没有）。GL 线程读。 */
    @Volatile override var decodedIdx = -1
        private set

    // ── 下面这些**只在解码线程**访问（不用加锁）──
    private val inputPool = ArrayDeque<Int>(4)
    private var nextFeedIdx = 0
    private var eosQueued = false

    /**
     * 已经 seek 到同步帧、正在**顺序追赶**目标 —— 这段时间里不再因为 `ahead` 大而 seek。
     *
     * ⚠️ 没有它就会死循环（2026-11-28）：`SEEK_TO_PREVIOUS_SYNC` 落在 ≤ 目标的同步帧上，
     * GOP 是 30 帧 ⇒ seek 完 `ahead` 仍可能 30 > `MAX_AHEAD` ⇒ 立刻再 seek 到**同一个位置**，
     * 一帧都喂不进去。它必须在**真正喂进一帧之后**才清（`nextFeedIdx > target` 时收尾）。
     */
    private var catchingUp = false

    /** 见 [schedulePump]：跨线程，必须是原子量。 */
    private val pumpScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 诊断：实际渲染进纹理的帧数 / 输出回调 / 喂入帧数 / input 回调次数。 */
    private val decodeCount = AtomicInteger(0)
    private val outputCount = AtomicInteger(0)
    private val feedCount = AtomicInteger(0)
    private val inputCbCount = AtomicInteger(0)

    /** 累计 seek 次数（诊断：跟手时这个数涨得慢才正常）。 */
    @Volatile private var seekCount = 0

    /**
     * 解码器状态跟丢了，下一轮 pump 必须重新 seek。
     *
     * 触发点：`flush()` 之后在途 output 回调抛 `CodecException`（index 已失效）/
     * `getInputBuffer` 或 `queueInputBuffer` 失败 / `onError`。
     */
    private var needsResync = false

    /** 回调异常计数（只用来限流日志，绝不外抛）。 */
    private val callbackErrorCount = AtomicInteger(0)

    /** 最近一次 seek 的起点（算「seek → 目标帧真正上屏」的延迟）。 */
    @Volatile private var seekAtMs = 0L

    /** `extractor.seekTo` 本身的耗时。 */
    @Volatile private var lastSeekCostMs = 0L

    /** 倒放跟手性的直接指标：seek 到目标帧渲染出来的延迟（平均 / 最大）。 */
    private var seekLatSum = 0L
    private var seekLatMax = 0L
    private var seekLatCount = 0

    /** `updateTexImage` 失败次数（只打前 3 条日志，避免每帧刷屏）。 */
    private var updateErrLogged = 0

    /** MediaCodec 异步回调（**必须在 init 之前声明**：init 里会把它交给 codec）。 */
    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(mc: MediaCodec, index: Int) {
            // ⚠️ 这里**不能**直接 seek/flush（MediaCodec 回调栈里 flush 会死锁）——
            //    只把 buffer 收下，真正的动作 post 到队列任务里。
            //
            // ⚠️ 整个回调体必须兜住所有异常（2026-11-28 真机 SystemUI 崩了 9 次）：
            //    `flush()` 会把在途 buffer 作废，但**已经投递出去的回调消息不会消失**，
            //    它们随后照样执行、拿失效 index 调 API ⇒ `CodecException`。
            //    而这个回调跑在 `he-video-dec-*` 线程上，未捕获异常 = **整个进程终止**。
            try {
                inputCbCount.incrementAndGet()
                inputPool.add(index)
                schedulePump()
            } catch (t: Throwable) {
                logMediaError("输入", t)
            }
        }

        override fun onOutputBufferAvailable(
            mc: MediaCodec,
            index: Int,
            bufferInfo: MediaCodec.BufferInfo,
        ) {
            try {
                outputCount.incrementAndGet()
                // pts 被我们写成了**帧号**（照 vivo 的任务标记），所以直接读出来就是帧号。
                val frameIdx = bufferInfo.presentationTimeUs.toInt()
                val tgt = requestedIdx
                // 前进：**只要是新帧就渲染**（目标一直在前移，只认"到目标"会永远画不出东西）。
                // 后退：**只认目标附近的那几帧**（2026-11-28 真机「倒放抽搐」的根因）——
                //       `seekTo(PREVIOUS_SYNC)` 之后解码器从同步帧 S 一路解到 target，
                //       若把这 30 帧都画上去，画面会先猛跳回 S 再冲回 target，看着就是在抽搐。
                //       丢掉 `frameIdx < tgt - 1` 的那些，只留最后一两帧 ⇒ 干净地一步步后退。
                val backward = tgt < decodedIdx
                val render = if (backward) frameIdx >= tgt - 1 else frameIdx != decodedIdx
                if (render) {
                    mc.releaseOutputBuffer(index, true)
                    decodedIdx = frameIdx
                    decodeCount.incrementAndGet()
                    // 量「seek → 目标帧上屏」的延迟：跟手性的唯一硬指标。
                    val at = seekAtMs
                    if (at > 0L) {
                        val lat = SystemClock.elapsedRealtime() - at
                        seekLatSum += lat
                        if (lat > seekLatMax) seekLatMax = lat
                        seekLatCount++
                        seekAtMs = 0L
                    }
                } else {
                    mc.releaseOutputBuffer(index, false)
                }
            } catch (t: Throwable) {
                // `client does not own the buffer #N` 就是这里来的：flush 之后的在途输出。
                // 丢掉即可（codec 那边已经作废了），但要让 pump 重新同步一次。
                needsResync = true
                logMediaError("输出", t)
            }
        }

        override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) = Unit

        override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
            // 回调里的 onError 同样不能逃出去。
            try {
                HookRuntime.log("$label：解码器错误 ${e.errorCode} ${e.diagnosticInfo}")
                needsResync = true
            } catch (_: Throwable) {
            }
        }
    }

    /** 媒体 API 异常只记前 3 条 + 每 200 次一条，绝不刷屏、也绝不外抛。 */
    private fun logMediaError(what: String, t: Throwable) {
        val n = callbackErrorCount.incrementAndGet()
        if (n <= 3 || n % 200 == 0) {
            HookRuntime.log(
                "$label：${what}回调异常 #$n ${t.javaClass.simpleName}: ${t.message}",
            )
        }
    }


    init {
        extractor.setDataSource(pfd.fileDescriptor)
        var track = -1
        var fmt: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/")) {
                track = i
                fmt = f
                break
            }
        }
        require(track >= 0 && fmt != null) { "$label：没有视频轨" }
        extractor.selectTrack(track)
        width = fmt.getInteger(MediaFormat.KEY_WIDTH)
        height = fmt.getInteger(MediaFormat.KEY_HEIGHT)

        // 帧表：把容器里每个 sample 的时间戳抄下来（几百帧只要几毫秒，不碰解码器）。
        val list = ArrayList<Long>(256)
        runCatching {
            extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            while (true) {
                val t = extractor.sampleTime
                if (t < 0L) break
                list.add(t)
                if (!extractor.advance()) break
            }
        }
        timesUs = list.toLongArray().also { it.sort() }
        frameCount = timesUs.size
        require(frameCount > 0) { "$label：容器里没有帧" }

        // ⚠️ **必须复位**（2026-11-28 真机 `cb=9 in=0 seek=0 out=1` 的根因）：
        //    上面那个 while 把整个文件 advance 完了，extractor 停在 **EOS**。
        //    不复位的话第一次 `pump()` 的 `readSampleData` 直接返回 −1 ⇒ 只发一个
        //    EOS buffer ⇒ 解码器吐一个空帧（out=1）、之后 `eosQueued` 已置位就再也不喂
        //    ⇒ 一帧都进不了纹理，画面全黑。
        runCatching { extractor.seekTo(timesUs[0], MediaExtractor.SEEK_TO_PREVIOUS_SYNC) }
        nextFeedIdx = 0
        eosQueued = false

        // 纹理 + SurfaceTexture + Surface
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        texId = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE,
        )
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        stex = SurfaceTexture(texId)
        stex.setDefaultBufferSize(width, height)
        surface = Surface(stex)

        // 解码器参数（照 vivo `KFramePlayer:283~320`，**逐条对齐**）：
        //   ① operating-rate=240 把硬件频率拉到最高档；
        //   ② 先 `setFeatureEnabled(low-latency)` —— 这一句只是**查询用**，
        //      `findDecoderForFormat` 靠它筛出支持低延迟的专用解码器；
        //   ③ 查不到就退回默认解码器（vivo：「no low-latency decoder」）；
        //   ④ configure 之前把 feature **换成 integer**（vivo 的 `removeFeature` + `setInteger`）。
        //
        // ⚠️ 上一版直接对默认解码器 `setFeatureEnabled(low-latency, true)` 就 configure，
        //    真机表现是「解码器只给 1 个 input buffer、解完第一帧后 `releaseOutputBuffer`
        //    阻塞」⇒ `out=1`、画面全黑。这里照 vivo 的写法走。
        runCatching { fmt.setInteger("operating-rate", 240) }
        val mime = fmt.getString(MediaFormat.KEY_MIME)!!
        val lowLatencyName = runCatching {
            fmt.setFeatureEnabled("low-latency", true)
            MediaCodecList(MediaCodecList.ALL_CODECS).findDecoderForFormat(fmt)
        }.getOrNull()
        runCatching { fmt.removeFeature("low-latency") }
        runCatching { fmt.setInteger("low-latency", 1) }

        decodeThread.start()
        decodeHandler = Handler(decodeThread.looper)

        codec = if (!lowLatencyName.isNullOrEmpty()) {
            HookRuntime.log("$label：低延迟解码器 = $lowLatencyName")
            MediaCodec.createByCodecName(lowLatencyName)
        } else {
            HookRuntime.log("$label：没有低延迟解码器，退回默认（${fmt.getString(MediaFormat.KEY_MIME)}）")
            MediaCodec.createDecoderByType(mime)
        }
        // 顺序照 vivo `KFramePlayer.c()`：**configure 之后**才 setCallback，再 start。
        // 上一版是 setCallback → configure，真机表现 `out=1`（输出回调只来一次），
        // 疑似解码器的 buffer 池在 configure 时被重置、异步回调跟着失效。
        codec.configure(fmt, surface, null, 0)
        codec.setCallback(callback, decodeHandler)
        codec.start()
        HookRuntime.log(
            "$label：$width×$height，$frameCount 帧（异步流水线），" +
                "时长 ${"%.2f".format((timesUs[frameCount - 1] - timesUs[0]) / 1e6)}s",
        )
    }

    /**
     * 请求显示第 [idx] 帧。**立刻返回**，不等解码 —— GL 线程每帧都会调它。
     *
     * 真正的 seek / 解码由解码线程按自己的节奏追这个值；追不上就跳帧。
     */
    override fun requestFrame(idx: Int) {
        val v = idx.coerceIn(0, frameCount - 1)
        if (requestedOnce && v == requestedIdx) return
        requestedOnce = true
        requestedIdx = v
        schedulePump()
    }

    /**
     * 把解码器最近一帧拉进纹理（**GL 线程，且 EGL 上下文 current**）。
     *
     * `updateTexImage()` 非阻塞：队列里有新帧就换，没有就保持上一帧。所以每帧无脑调它即可。
     */
    override fun updateTexture() {
        // **看门狗**（2026-11-28）：目标帧还没到位就再推一次 pump。
        // `schedulePump()` 是原子去重的，每帧调用也只会在空闲时投一次，不会淹掉解码队列；
        // 它的作用是保证「触发点丢了一个也不会永久停摆」——画面静止那种静默死法不会再出现。
        if (decodedIdx != requestedIdx) schedulePump()
        runCatching {
            stex.updateTexImage()
            stex.getTransformMatrix(texMatrix)
        }.onFailure {
            // ⚠️ 上一版这里**静默吞异常**，导致"纹理一直不更新、解码器 release 阻塞、
            // out=1 全黑"完全没法排查（Java 异常不打 logcat 就什么都看不见）。
            if (updateErrLogged < 3) {
                updateErrLogged++
                HookRuntime.log(
                    "$label：updateTexImage 失败 ${it.javaClass.simpleName}: ${it.message}",
                )
            }
        }
    }

    override fun release() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { surface.release() }
        runCatching { stex.release() }
        runCatching { GLES20.glDeleteTextures(1, intArrayOf(texId), 0) }
        runCatching { extractor.release() }
        runCatching { decodeThread.quitSafely() }
        runCatching { pfd.close() }
    }

    /** 诊断：解出来的帧数 / 输出回调数 / 请求帧 / 当前帧。 */
    override fun stats(): String = "decoded=${decodeCount.get()} out=${outputCount.get()} " +
        "in=${feedCount.get()} cb=${inputCbCount.get()} seek=$seekCount " +
        "req=$requestedIdx cur=$decodedIdx next=$nextFeedIdx pool=${inputPool.size} " +
        "catch=${if (catchingUp) 1 else 0} seekMs=$lastSeekCostMs " +
        "lat=${if (seekLatCount > 0) seekLatSum / seekLatCount else 0}/$seekLatMax"

    private companion object {
        /**
         * 目标领先"已喂末尾"超过这么多帧才 seek。
         *
         * 顺序解一帧约 4ms，12 帧 = 48ms；而一次 `seekTo + flush + 从 I 帧解到目标`
         * 实测 120ms+。所以宁可多顺序解几帧，也别轻易 seek。
         */
        const val MAX_AHEAD = 12
    }

    // ───────────────────────── 解码线程 ─────────────────────────

    /** 去重投递（每来一个 input buffer 就 post 会把队列灌满，同一时刻只留一个待执行）。 */
    private fun schedulePump() {
        // ⚠️ **必须用原子量**（2026-11-28 真机「画面静止」的真根因）：
        //    `requestFrame()` 在 **GL 线程**调它，`pumpScheduled = false` 在**解码线程**写。
        //    普通 Boolean 跨线程没有内存屏障 ⇒ GL 线程可能永远读到缓存的 `true`
        //    ⇒ 此后一次 pump 都不 post。而 input 回调此时也停了（buffer 全在池子里、
        //    没有新的回调），整条链静默停摆：`decoded` / `seek` 定格、画面静止不动。
        if (!pumpScheduled.compareAndSet(false, true)) return
        decodeHandler.post {
            pumpScheduled.set(false)
            runCatching { pump() }.onFailure {
                HookRuntime.log("$label：pump 异常 ${it.javaClass.simpleName}: ${it.message}")
            }
        }
    }

    /**
     * 定位到 [target] 所在的同步帧并重启解码器（**只在解码线程调**）。
     *
     * ⚠️ **`flush()` 之后必须 `start()`**（2026-11-28 真机「画面静止」的真根因）：
     * `flush()` 把编解码器置入 *Flushed* 子状态，**必须再 `start()`** 才回到 Executing；
     * 异步模式下只有 `start()` 会重新投递 input buffer。不 start 的话：池子被清空 +
     * 解码器不再给 buffer ⇒ `pump()` 永远在 `inputPool.isEmpty()` 处返回 ⇒
     * `in` / `decoded` / `seek` 全部定格，画面停在最后一帧，**而线程栈是空闲的**（看着不像卡住）。
     *
     * ⚠️ `flush()` 还会让**在途的 output buffer 全部作废**，但它们已投递的回调不会消失，
     * 随后会拿失效 index 调 `releaseOutputBuffer` 并抛 `CodecException` ——
     * 那是 `needsResync` 的来源，回调里必须 try/catch（见 [callback]）。
     */
    private fun seekAndRestart(target: Int) {
        val t = target.coerceIn(0, frameCount - 1)
        val t0 = SystemClock.elapsedRealtime()
        // ⚠️ **不 flush**（2026-11-29 照 vivo `p123u5/e.java:392` 改）：
        //    vivo 的 KFramePlayer 里**一次 flush 都没有** —— seek 之后直接 `queueInputBuffer`
        //    把那个 I 帧喂进去。`flush() + start()` 在厂商解码器上是笔大开销
        //    （还要重新投递全部 input buffer），而且正是之前 SystemUI 崩溃的来源
        //    （flush 让在途 output buffer 作废，其回调仍会到达）。
        //    解码器碰到 IDR 会自己重置参考链，所以"seek 到 I 帧再顺序喂"不需要 flush 也正确。
        runCatching {
            extractor.seekTo(timesUs[t], MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        }.onFailure {
            HookRuntime.log("$label：seek 失败 ${it.javaClass.simpleName}: ${it.message}")
            return
        }
        // ⚠️ **不要 `inputPool.clear()`**：没 flush，手里的 input buffer 全部仍然有效。
        // extractor 现在停在同步帧，下一次喂从它开始。
        nextFeedIdx = frameIdxAt(extractor.sampleTime)
        eosQueued = false
        catchingUp = true
        seekCount++
        seekAtMs = t0
        lastSeekCostMs = SystemClock.elapsedRealtime() - t0
    }

    /**
     * 喂一帧（**解码线程**）。
     *
     * 跳转判据 = 目标领先"已喂末尾"多少帧：
     * * `ahead < 0`  → 目标在已喂范围之前（回退），必须 seek；
     * * `ahead > 2`  → 目标太远，顺序喂要喂太多帧，直接 seek；
     * * 否则继续顺序 advance（vivo 同款；转动时绝大多数帧走这条路，**零 seek 开销**）。
     */
    private fun pump() {
        // ⚠️ **必须循环**（2026-11-28 真机 `decoded=1 out=1` 的根因）：一次
        // `onInputBufferAvailable` 只给一个 buffer，但目标可能领先十几帧；只喂一帧
        // 就 return，解码器永远停在第一帧 ⇒ 画面全黑。
        // 状态跟丢（flush 后的 stale 回调 / getInputBuffer 失败 / onError）⇒ 先重定位一次。
        // 必须放在"池子为空就返回"之前：那种情况下池子往往正好是空的。
        if (needsResync) {
            needsResync = false
            catchingUp = false
            seekAndRestart(requestedIdx)
            return
        }
        var guard = 0
        // 每次 pump 最多自愈一次（避免"seek 也读不到样本"时反复 flush 打死解码器）。
        var recovered = false
        while (guard++ < 96) {
            if (inputPool.isEmpty()) {
                // 池子空了但还没喂到目标 ⇒ 等下一个 input buffer 回调（它会再投一次 pump）
                return
            }
            val target = requestedIdx
            val fedLast = nextFeedIdx - 1
            val ahead = target - fedLast

            // 需要重新定位的两种情形：
            //   ① `ahead < 0`：目标在已喂范围之前（回退）⇒ 必须 seek，`catchingUp` 不豁免；
            //   ② `ahead > MAX_AHEAD`：目标太远 ⇒ seek 更划算。
            //      ⚠️ 但**正在追赶**（`catchingUp`）时不 seek —— 否则 seek 落到同步帧后
            //      `ahead` 仍然 > MAX_AHEAD，会立刻再 seek 到同一位置，无限循环。
            if (ahead < 0 || (ahead > MAX_AHEAD && !catchingUp)) {
                // 回退 / 跳太远才 seek。`MAX_AHEAD` 取 12：顺序解 12 帧约 48ms，
                // 比一次 seek（含从 I 帧解到目标，实测 120ms+）便宜一倍多。
                seekAndRestart(target)
                return
            }

            if (nextFeedIdx > target) {
                catchingUp = false                // 追上了，下次再远就正常 seek
                return
            }

            val index = inputPool.poll() ?: return
            // 失效的 input 下标（flush 之后残留）会让这里抛 CodecException ⇒ 兜住并重同步。
            val buf = runCatching { codec.getInputBuffer(index) }.onFailure {
                logMediaError("getInputBuffer", it)
            }.getOrNull()
            if (buf == null) {
                needsResync = true
                return
            }
            val size = extractor.readSampleData(buf, 0)
            if (size < 0) {
                // extractor 拿不到样本 = 它在 EOS（或位置与 `nextFeedIdx` 错位）。
                // ⚠️ 不能无脑发 EOS：目标还在中间时发 EOS 会让解码器提前收尾、之后
                //    再也不出帧（就是"黑屏 + out=1"那种静默死法）。先自愈一次。
                if (nextFeedIdx <= target && !recovered) {
                    // 位置错位 ⇒ 重新定位到目标（`guard` 兜住无限循环）。
                    // 注意这里**不能**把 `index` 放回池子：flush 之后它已经失效。
                    recovered = true
                    HookRuntime.log(
                        "$label：extractor 提前 EOS（next=$nextFeedIdx target=$target），重新定位",
                    )
                    seekAndRestart(target)
                    return
                }
                runCatching {
                    codec.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                }.onFailure { logMediaError("queueEos", it) }
                eosQueued = true
                return
            }
            // ⚠️ pts 写**帧号**（不是源时间戳）：输出侧靠它直接定位，省掉时间戳反查。
            val queued = runCatching { codec.queueInputBuffer(index, 0, size, nextFeedIdx.toLong(), 0) }
            if (queued.isFailure) {
                logMediaError("queueInputBuffer", queued.exceptionOrNull()!!)
                needsResync = true
                return
            }
            extractor.advance()
            nextFeedIdx++
            feedCount.incrementAndGet()
        }
        // 循环到上限还没喂够（buffer 够多但目标太远）⇒ 下一轮继续
        schedulePump()
    }

    /** sampleTime → 帧号（二分）。seek 后用它把 `nextFeedIdx` 对上。 */
    private fun frameIdxAt(us: Long): Int {
        var lo = 0
        var hi = timesUs.size - 1
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (timesUs[mid] < us) lo = mid + 1 else hi = mid
        }
        return lo
    }
}
