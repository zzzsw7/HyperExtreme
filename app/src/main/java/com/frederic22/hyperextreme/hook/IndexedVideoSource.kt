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
import java.io.DataInputStream
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 视频光栅的**帧源**公共接口（2026-11-29）。
 *
 * 两个实现：
 * * [VideoFrameSource]   —— 走 `MediaExtractor`，通用（原片、alpha、没转码的组）；
 * * [IndexedVideoSource] —— 按样本索引**直读**，只用于全关键帧的 `.kf.mp4`。
 *
 * 渲染器只依赖这个接口，所以换实现不用动 `RasterRenderer`。
 */
internal interface VideoSource {
    val texId: Int
    val width: Int
    val height: Int
    val frameCount: Int

    /** `SurfaceTexture.getTransformMatrix` 的结果（处理对齐 padding / 翻转）。 */
    val texMatrix: FloatArray

    /** 纹理里现在躺着的是哪一帧（−1 = 还没有）。 */
    val decodedIdx: Int

    /** 请求显示第 [idx] 帧，**立刻返回**。 */
    fun requestFrame(idx: Int)

    /** 把解码器最新一帧拉进纹理（**GL 线程 + 上下文 current**）。 */
    fun updateTexture()

    fun release()

    fun stats(): String
}

/**
 * 全关键帧视频的**索引直读**帧源（2026-11-29）。
 *
 * ## 为什么不用 MediaExtractor
 *
 * `.kf.mp4` 每帧都是关键帧（GOP=1），也就是说**任意一帧都能独立解码**。而 `MediaExtractor`
 * 只能顺序前进，倒放必须 `seekTo`（实测 4~9ms）+ 走一遍它的内部索引 ⇒ 单步 18ms、
 * 最坏 122ms，60fps 的预算只有 16.7ms，倒放就抖。
 *
 * 这里改成：转码时把「每帧的 (offset, size)」写成 `vid_<ts>.kf.idx`，
 * 运行时直接 `FileChannel.read` 读样本 → `queueInputBuffer`。**没有 seek、没有 extractor**，
 * 单步 ≈ 一次读 + 一次解码（6~8ms），正放倒放一个手感。
 *
 * ## pts 用**自增序号**而不是帧号
 *
 * 倒放时帧号是递减的。虽然全 I 帧不依赖参考链，但给解码器一个倒退的 `presentationTimeUs`
 * 属于未定义行为（部分厂商会重排或丢帧）。所以每个样本喂进去时带一个自增 `seq`，
 * 用 `seqRing` 映射回真实帧号 —— 解码器看到的永远是单调递增的时间戳。
 */
internal class IndexedVideoSource(
    private val pfd: ParcelFileDescriptor,
    idxPfd: ParcelFileDescriptor,
    private val label: String,
) : VideoSource {

    override val texMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    override val texId: Int
    override val width: Int
    override val height: Int
    override val frameCount: Int

    /** 索引头里记的编码类型（0=AVC，1=HEVC）。 */
    private val isHevc: Boolean
    private val offsets: LongArray
    private val sizes: IntArray
    private val channel: FileChannel
    private val codec: MediaCodec
    private val surface: Surface
    private val stex: SurfaceTexture

    private val decodeThread = HandlerThread("he-vidx-${label.hashCode() and 0xffff}")
    private val decodeHandler: Handler

    @Volatile private var requestedIdx = 0
    private var requestedOnce = false

    @Volatile override var decodedIdx = -1
        private set

    // ── 只在解码线程访问 ──
    private val inputPool = ArrayDeque<Int>(4)
    private var lastFedIdx = -1
    private var seqCounter = 0

    /** `seq % RING` → 真实帧号。深度 256 足够覆盖在途样本。 */
    private val seqRing = IntArray(RING)

    private val pumpScheduled = AtomicBoolean(false)

    private val decodeCount = AtomicInteger(0)
    private val feedCount = AtomicInteger(0)

    @Volatile private var seekCount = 0

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(mc: MediaCodec, index: Int) {
            try {
                if (inputCbCount.incrementAndGet() == 1) {
                    HookRuntime.log("$label：首个 input buffer 回调（异步通路已通）")
                }
                inputPool.add(index)
                schedulePump()
            } catch (t: Throwable) {
                HookRuntime.log("$label：输入回调异常 ${t.javaClass.simpleName}: ${t.message}")
            }
        }

        override fun onOutputBufferAvailable(
            mc: MediaCodec,
            index: Int,
            bufferInfo: MediaCodec.BufferInfo,
        ) {
            try {
                if (outCbCount.incrementAndGet() == 1) {
                    HookRuntime.log(
                        "$label：**首个输出帧** pts=${bufferInfo.presentationTimeUs} " +
                            "size=${bufferInfo.size} flags=${bufferInfo.flags}",
                    )
                }
                val seq = (bufferInfo.presentationTimeUs / PTS_STEP_US).toInt()
                val frameIdx = seqRing[seq and (RING - 1)]
                if (frameIdx < 0) {
                    mc.releaseOutputBuffer(index, false)
                    return
                }
                // 倒放：只画目标附近（丢弃值不值得画面）；正放：新帧就画。
                val tgt = requestedIdx
                val backward = tgt < decodedIdx
                val render = if (backward) frameIdx >= tgt - 1 else frameIdx != decodedIdx
                if (render) {
                    mc.releaseOutputBuffer(index, true)
                    decodedIdx = frameIdx
                    decodeCount.incrementAndGet()
                } else {
                    mc.releaseOutputBuffer(index, false)
                }
            } catch (t: Throwable) {
                if (errCount.incrementAndGet() <= 3) {
                    HookRuntime.log("$label：输出回调异常 ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }

        override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) {
            try {
                // 输出格式确定 = 解码器**已成功解析 csd**。它不来 ⇒ 连参数集都没吃进去。
                HookRuntime.log("$label：输出格式已确定 $format")
            } catch (_: Throwable) {
            }
        }

        override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
            HookRuntime.log("$label：解码器错误 ${e.errorCode} ${e.diagnosticInfo}")
        }
    }

    private val errCount = AtomicInteger(0)
    private val inputCbCount = AtomicInteger(0)
    private val outCbCount = AtomicInteger(0)

    init {
        // ── 读索引头：magic / version / w / h / kind / count / csd-0 / csd-1 ──
        var csd0: ByteArray? = null
        var csd1: ByteArray? = null
        DataInputStream(java.io.BufferedInputStream(FileInputStream(idxPfd.fileDescriptor))).use { ins ->
            val magic = ByteArray(4).also { ins.readFully(it) }
            require(String(magic, Charsets.US_ASCII) == "HXKI") { "$label：索引文件损坏" }
            val ver = ins.readInt()
            require(ver >= 1) { "$label：索引版本不支持（v$ver）" }
            width = ins.readInt()
            height = ins.readInt()
            isHevc = ins.readInt() == 1
            frameCount = ins.readInt()
            // v2：解码器参数集。**没它们解码器一帧都不吐**（实测 in 涨到 617、decoded 还是 0）
            if (ver >= 2) {
                val n0 = ins.readInt()
                if (n0 > 0) csd0 = ByteArray(n0).also { ins.readFully(it) }
                val n1 = ins.readInt()
                if (n1 > 0) csd1 = ByteArray(n1).also { ins.readFully(it) }
            }
            require(frameCount > 0 && width > 0 && height > 0) { "$label：索引头非法" }
            offsets = LongArray(frameCount)
            sizes = IntArray(frameCount)
            for (i in 0 until frameCount) {
                offsets[i] = ins.readLong()
                sizes[i] = ins.readInt()
            }
        }
        runCatching { idxPfd.close() }

        // 同一个 fd 上再开一路 channel 做随机读（与 `pfd` 各自独立的位置指针）
        channel = FileInputStream(pfd.fileDescriptor).channel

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

        // 解码器参数**逐字照抄** `VideoFrameSource`（那条链已真机验证能出画面）。
        // 2026-11-29 第四次黑屏的教训：`IndexedVideoSource` 自己发明了
        // `MediaFormat(extractorFmt)` 拷贝 + 额外 `KEY_FRAME_RATE` / 手工
        // `setInteger("low-latency")`，结果 in 涨到 77、decoded 恒 0。
        // 现在改成：format **就地**用 extractor 给的那个对象，参数按 vivo 的顺序
        // `operating-rate → setFeatureEnabled(查) → removeFeature → setInteger`。
        val mime = if (isHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        // ⚠️ format 只能取自**容器**（`kf.mp4` 自己）：手工 `createVideoFormat` 缺 `hvcC`
        // 里的 NAL 长度约定，解码器一帧都不吐。
        val extractorFmt = runCatching {
            // `VideoFrameSource` 就是用原 pfd，属于已验证路径。extractor 会挪 fd 偏移，
            // 但我们的样本读是 `channel.read(buf, pos)` 绝对位置读，不受影响。
            val ex = MediaExtractor()
            try {
                ex.setDataSource(pfd.fileDescriptor)
                var found: MediaFormat? = null
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                        ex.selectTrack(i)
                        found = f
                        break
                    }
                }
                found
            } finally {
                runCatching { ex.release() }
            }
        }.onFailure {
            HookRuntime.log("$label：读容器 format 失败 ${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull()

        val fmt = extractorFmt ?: MediaFormat.createVideoFormat(mime, width, height).apply {
            HookRuntime.log("$label：取不到容器 format，退回索引里的 csd")
            csd0?.takeIf { it.isNotEmpty() }?.let { setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
            csd1?.takeIf { it.isNotEmpty() }?.let { setByteBuffer("csd-1", ByteBuffer.wrap(it)) }
        }

        // ⚠️ **不用 low_latency 组件**（2026-11-29 第六修，直读全黑的真凶）：
        //    `c2.qti.<mime>.decoder.low_latency` 是给**相机预览**那类"实时连续流"用的，
        //    输入 buffer 池极小、且按实时语义**丢弃它认为过期的帧**。本链为了倒放跟手，
        //    喂进去的帧号是乱序跳变的（-1, 7, 40, 3…），在它看来整条流都是"过期帧"
        //    ⇒ 吃下全部输入、一帧都不吐、也不报错。真机表现就是 `in` 一直涨、
        //    `decoded` 恒 0、`cur=-1`、画面全黑。
        //    索引直读已经省掉了 seek 与 extractor，单帧解码 5~8ms，默认解码器足够 60fps。
        val mimeType = fmt.getString(MediaFormat.KEY_MIME) ?: mime
        // 顺手清掉 format 里可能残留的低延迟标志（来自上一版或容器）
        runCatching { fmt.removeFeature("low-latency") }
        runCatching { fmt.removeKey("low-latency") }

        decodeThread.start()
        decodeHandler = Handler(decodeThread.looper)
        codec = MediaCodec.createDecoderByType(mimeType)
        // 顺序照 vivo `KFramePlayer.c()`：**configure 之后**才 setCallback，再 start。
        codec.configure(fmt, surface, null, 0)
        codec.setCallback(callback, decodeHandler)
        codec.start()

        // 诊断（一次性）：**文件直读 vs MediaExtractor 给的样本头**。
        // 若两者不同 ⇒ 小米的 extractor 会转换样本（Annex-B / 重封装），
        // 那"直读原始字节"这条路本身就是错的，必须照它的形式转一遍。
        val fileHead = runCatching {
            val head = ByteBuffer.allocate(minOf(32, sizes[0]))
            channel.read(head, offsets[0])
            head.flip()
            buildString { for (i in 0 until head.limit()) append("%02x".format(head.get(i))) }
        }.getOrElse { "失败:${it.message}" }

        HookRuntime.log(
            "$label：$width×$height，$frameCount 帧（**索引直读**）codec=${codec.name} ｜ " +
                "首帧 $fileHead size=${sizes[0]} off=${offsets[0]}",
        )
    }

    override fun requestFrame(idx: Int) {
        val v = idx.coerceIn(0, frameCount - 1)
        if (requestedOnce && v == requestedIdx) return
        requestedOnce = true
        requestedIdx = v
        schedulePump()
    }

    override fun updateTexture() {
        // 看门狗：目标没到位就再推一次（原子去重，不会堆积）
        if (decodedIdx != requestedIdx) schedulePump()
        runCatching {
            stex.updateTexImage()
            stex.getTransformMatrix(texMatrix)
        }
    }

    override fun release() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { surface.release() }
        runCatching { stex.release() }
        runCatching { GLES20.glDeleteTextures(1, intArrayOf(texId), 0) }
        runCatching { channel.close() }
        runCatching { decodeThread.quitSafely() }
        runCatching { pfd.close() }
    }

    override fun stats(): String =
        "idx decoded=${decodeCount.get()} in=${feedCount.get()} seek=$seekCount " +
            "req=$requestedIdx cur=$decodedIdx fed=$lastFedIdx pool=${inputPool.size}"

    // ── 解码线程 ──

    private fun schedulePump() {
        if (!pumpScheduled.compareAndSet(false, true)) return
        decodeHandler.post {
            pumpScheduled.set(false)
            runCatching { pump() }.onFailure {
                HookRuntime.log("$label：pump 异常 ${it.javaClass.simpleName}: ${it.message}")
            }
        }
    }

    /**
     * 喂**目标帧**（不做任何预读）。
     *
     * 全 I 帧 ⇒ 每次只解一帧就够；`lastFedIdx` 用来避免重复喂同一帧。
     */
    private fun pump() {
        var guard = 0
        while (guard++ < 8) {
            val target = requestedIdx
            if (target == lastFedIdx) return
            val index = inputPool.poll() ?: return
            val buf = codec.getInputBuffer(index) ?: run {
                inputPool.add(index)
                return
            }
            val size = sizes[target]
            if (buf.capacity() < size) {
                if (errCount.incrementAndGet() <= 3) {
                    HookRuntime.log("$label：样本 $size 字节 > 输入缓冲 ${buf.capacity()}")
                }
                inputPool.add(index)
                return
            }
            // ⚠️ **必须把 limit 卡在单帧大小**（2026-11-29 真机黑屏的根因）：
            //    输入缓冲容量是 8.8MB，不设上限的 `channel.read` 会一口气读满整个缓冲，
            //    读到的字节数远超单帧（实测 8,847,360 vs 60,771）⇒ 下面判定"读不满"直接放弃
            //    ⇒ 一帧都没喂进解码器 ⇒ 全黑。
            buf.clear()
            buf.limit(size)
            while (buf.hasRemaining()) {
                val n = channel.read(buf, offsets[target] + buf.position())
                if (n <= 0) break
            }
            val read = buf.position()
            if (read != size) {
                if (errCount.incrementAndGet() <= 3) {
                    HookRuntime.log("$label：帧 $target 读不满（$read/$size）")
                }
                inputPool.add(index)
                return
            }
            // ⚠️ **必须把 4 字节长度前缀改写成 Annex-B 起始码**（2026-11-29 全黑真凶）：
            //    真机实测 `MediaExtractor.readSampleData` 给出的是 `00000001 2601afb0…`，
            //    而 mdat 里存的是 `0000ed5f 2601afb0…` —— extractor 会**把长度前缀替换成
            //    起始码**（长度不变，4 字节换 4 字节）。我们直读原始字节交给解码器，
            //    而 csd-0 也是 Annex-B ⇒ 解码器按起始码找 NAL，一个都找不到 ⇒
            //    吃光所有输入、一帧不解、也不报错（`in` 一直涨 / `decoded` 恒 0）。
            toAnnexB(buf, size)
            val seq = seqCounter++
            if (seq == 0) HookRuntime.log("$label：首帧已转 Annex-B（$size 字节）")
            seqRing[seq and (RING - 1)] = target
            // 提交前把 position 归零：读满后 position == size，归零消除实现差异。
            buf.position(0)
            // pts 用 **1ms 步进**（不是 1µs）：全 I 帧不依赖参考链，但把所有帧的 pts
            // 挤在同一微秒区间会让硬件按「重复帧」处理。
            // ⚠️ flags 必须带 `KEY_FRAME`：全 I 帧本来每帧都独立可解，但部分 C2 组件
            //    在拿到第一个带 sync 标志的样本之前会把输入全部丢弃（不报错）。
            val queued = runCatching {
                codec.queueInputBuffer(
                    index, 0, size, seq * PTS_STEP_US, MediaCodec.BUFFER_FLAG_KEY_FRAME,
                )
            }
            if (queued.isFailure) {
                inputPool.add(index)
                return
            }
            lastFedIdx = target
            feedCount.incrementAndGet()
            seekCount++          // 这里其实是「跳转次数」（直读模式下等于喂帧数）
        }
    }

    /**
     * 把 length-prefixed 样本**原地**改写成 Annex-B（每个 NAL 的 4 字节长度 → `00 00 00 01`）。
     *
     * 长度不变（4 字节换 4 字节），所以 `queueInputBuffer` 的 size 不用动，索引也不用重写。
     * `buf` 的 position 不受影响（全部用绝对下标读写）。
     *
     * @return 转成功的 NAL 个数；0 表示样本不是 length-prefixed（原样保留）。
     */
    private fun toAnnexB(buf: ByteBuffer, size: Int): Int {
        var pos = 0
        var nals = 0
        while (pos + 4 <= size) {
            val len = ((buf.get(pos).toInt() and 0xff) shl 24) or
                ((buf.get(pos + 1).toInt() and 0xff) shl 16) or
                ((buf.get(pos + 2).toInt() and 0xff) shl 8) or
                (buf.get(pos + 3).toInt() and 0xff)
            if (len <= 0 || pos + 4 + len > size) break
            buf.put(pos, 0)
            buf.put(pos + 1, 0)
            buf.put(pos + 2, 0)
            buf.put(pos + 3, 1)
            pos += 4 + len
            nals++
        }
        return nals
    }

    private companion object {
        /** `seqRing` 深度，必须是 2 的幂。 */
        const val RING = 256

        /** 每帧 pts 的步进（µs）。1ms ⇒ 单调、不挤同一时刻。 */
        const val PTS_STEP_US = 1000L
    }
}
