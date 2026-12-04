package com.frederic22.hyperextreme.data

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * 把 `vid_<ts>.depth.mp4` 里的 **alpha 轨**转成灰度 h264（`vid_<ts>.alpha.mp4`）。
 *
 * ## 为什么能脱离 native（2026-11-28 逆出来的）
 *
 * `depth.mp4` 有两条轨：`hvc1`（主视频，HEVC）+ `gpmd`（handler=meta，alpha 数据）。
 * 系统侧的解码链是：
 *
 * ```
 * DepthFrameGetter::getDepthFrame → AiProcesser::compressDecode2 → convertA2ARGB
 * ```
 *
 * 其中 `convertA2ARGB` 只是把 1 字节灰度复制成 4 字节 ARGB（**不是解压**），
 * 真正的解压在 `compressDecode2`（`libfastplayer.so:0x27e2c`）—— **RLE + 0x80 转义**，
 * 全文 30 行，见 [rleDecode]。所以这里纯 Kotlin 就能解，不需要任何 so。
 *
 * ## 格式要点（实测）
 *
 * - **尺寸从主视频轨拿**：gpmd 轨的 `tkhd` 宽高恒为 0×0；
 * - `stco` 的 chunk 数 == sample 数 ⇒ 每个 sample 一个 chunk，`MediaExtractor` 按序读即可；
 * - 每帧解压后必须正好 `w*h` 字节（系统侧就是 `cmp w0, w*h` 校验的）。
 *
 * ## 产物
 *
 * **原分辨率**的灰度 h264（Y = alpha，U/V = 128），渲染时当第二路纹理：
 * `color.a = texture(alphaTex, uv).r`。
 */
internal object DepthVideoTranscoder {

    /** 帧数上限保护（防止读错轨导致死循环）。 */
    private const val GUARD_FRAMES = 2000

    data class Result(
        val ok: Boolean,
        val frames: Int,
        val elapsedMs: Long,
        val bytes: Long,
        val msg: String,
    )

    /**
     * 转码。**阻塞**，调用方必须在 IO 线程。
     *
     * @param depth 系统的 `depth.mp4`
     * @param out 目标 `alpha.mp4`（先写 `.tmp`，成功后改名）
     */
    fun transcode(depth: File, out: File, allKeyframes: Boolean = false): Result {
        val t0 = System.currentTimeMillis()
        if (!depth.isFile) return fail("景深文件不存在", t0)
        val tmp = File(out.parentFile, out.name + ".tmp")
        runCatching { tmp.delete() }

        var exRef: MediaExtractor? = null
        var codecRef: MediaCodec? = null
        var muxRef: MediaMuxer? = null
        var frames = 0
        try {
            val ex = MediaExtractor()
            exRef = ex
            ex.setDataSource(depth.absolutePath)

            var videoTrack = -1
            var alphaTrack = -1
            var w = 0
            var h = 0
            for (i in 0 until ex.trackCount) {
                val f = runCatching { ex.getTrackFormat(i) }.getOrNull() ?: continue
                val mime = runCatching { f.getString(MediaFormat.KEY_MIME) }.getOrNull() ?: ""
                if (mime.startsWith("video/")) {
                    videoTrack = i
                    w = runCatching { f.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(0)
                    h = runCatching { f.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(0)
                } else if (!mime.startsWith("audio/")) {
                    // gpmd 轨的 mime 未必能识别，先把"不是音视频"的那条记下。
                    alphaTrack = i
                }
            }
            // 兜底：两条轨时，非主视频的那条就是 alpha（不受 mime 识别影响）。
            if (alphaTrack < 0 && ex.trackCount >= 2) {
                alphaTrack = (0 until ex.trackCount).firstOrNull { it != videoTrack } ?: -1
            }
            if (w <= 0 || h <= 0) return fail("读不到主视频尺寸", t0)
            if (alphaTrack < 0) return fail("找不到 alpha 轨（trackCount=${ex.trackCount}）", t0)

            val pixels = w * h
            val gray = ByteArray(pixels)
            val fmt = MediaFormat.createVideoFormat("video/avc", w, h).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
                )
                // 灰度 + 大片平坦：每像素 4 bit 足够，留一点余量防边缘糊。
                setInteger(MediaFormat.KEY_BIT_RATE, (pixels * 4).coerceIn(1 shl 20, 24 shl 20))
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                // `0` = 每帧关键帧（2026-11-29）：alpha 也要能逐帧后退，
                // 否则倒放时 alpha 一路仍要解 30 帧，会把主视频那边省下的全吃掉。
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, if (allKeyframes) 0 else 1)
            }
            val codec = MediaCodec.createEncoderByType("video/avc")
            codecRef = codec
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val muxer = MediaMuxer(tmp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxRef = muxer

            ex.selectTrack(alphaTrack)
            val info = MediaCodec.BufferInfo()
            val sampleBuf = ByteBuffer.allocateDirect(1 shl 20)
            var muxTrack = -1
            var inputEos = false
            var outputEos = false

            while (!outputEos) {
                // ── 喂一帧 ──
                if (!inputEos) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val size = ex.readSampleData(sampleBuf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(
                                inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputEos = true
                        } else {
                            val packet = ByteArray(size)
                            sampleBuf.position(0)
                            sampleBuf.get(packet)
                            val n = rleDecode(packet, gray)
                            if (n != pixels) {
                                return fail("第 $frames 帧解压长度 $n != $pixels（$w×$h）", t0, frames)
                            }
                            val img = codec.getInputImage(inIdx)
                                ?: return fail("编码器不给 InputImage（不支持 YUV420Flexible）", t0, frames)
                            fillYuv(img, gray, w, h)
                            codec.queueInputBuffer(inIdx, 0, pixels * 3 / 2, ex.sampleTime, 0)
                            frames++
                            if (frames > GUARD_FRAMES) {
                                return fail("帧数异常（>$GUARD_FRAMES）", t0, frames)
                            }
                            ex.advance()
                        }
                    }
                }
                // ── 取输出 ──
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    muxTrack = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                } else if (outIdx >= 0) {
                    val buf = codec.getOutputBuffer(outIdx)
                    if (buf != null && info.size > 0 && muxTrack >= 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        muxer.writeSampleData(muxTrack, buf, info)
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        outputEos = true
                    }
                }
            }

            // 收尾必须在 stop 之前，否则 muxer 可能缺 moov 尾部。
            runCatching { muxer.stop() }
            runCatching { muxer.release() }
            muxRef = null
            runCatching { codec.stop() }
            runCatching { codec.release() }
            codecRef = null
            runCatching { ex.release() }
            exRef = null

            if (frames == 0) return fail("一帧都没读出来", t0)
            if (!tmp.isFile || tmp.length() <= 0L) return fail("产物为空", t0)
            runCatching { out.delete() }
            if (!tmp.renameTo(out)) return fail("产物改名失败", t0)
            return Result(
                ok = true,
                frames = frames,
                elapsedMs = System.currentTimeMillis() - t0,
                bytes = out.length(),
                msg = "",
            )
        } catch (t: Throwable) {
            return fail("转码异常：${t.javaClass.simpleName} ${t.message}", t0, frames)
        } finally {
            runCatching { codecRef?.stop() }
            runCatching { codecRef?.release() }
            runCatching { muxRef?.stop() }
            runCatching { muxRef?.release() }
            runCatching { exRef?.release() }
            if (!tmp.isFile || tmp.length() == 0L) runCatching { tmp.delete() }
        }
    }

    private fun fail(msg: String, t0: Long, frames: Int = 0) =
        Result(false, frames, System.currentTimeMillis() - t0, 0, msg)

    /**
     * 系统 `AiProcesser::compressDecode2` 的等价实现（`libfastplayer.so:0x27e2c`）。
     *
     * ```
     * 普通字节            → 原样输出
     * 80 00               → 输出一个 0x80
     * 80 <c> [len bytes]  → 重复 <value> 共 len 次
     *                        k   = c >> 6      （后续长度字节数 0..3）
     *                        len = c & 0x3F，再 len = (len << 8) | byte（**大端**）
     *                        value 在 i + 2 + k
     * ```
     *
     * @return 写出的字节数；语义错误返回 -1。
     */
    internal fun rleDecode(src: ByteArray, dst: ByteArray): Int {
        var i = 0
        var o = 0
        val n = src.size
        while (i < n) {
            val b = src[i].toInt() and 0xFF
            if (b != 0x80) {
                if (o >= dst.size) return -1
                dst[o++] = src[i]
                i++
                continue
            }
            if (i + 1 >= n) return -1
            val c = src[i + 1].toInt() and 0xFF
            if (c == 0) {
                if (o >= dst.size) return -1
                dst[o++] = 0x80.toByte()
                i += 2
                continue
            }
            val k = c ushr 6
            var len = c and 0x3F
            if (i + 2 + k >= n) return -1
            for (j in 0 until k) {
                len = (len shl 8) or (src[i + 2 + j].toInt() and 0xFF)
            }
            if (len < 0 || o + len > dst.size) return -1
            java.util.Arrays.fill(dst, o, o + len, src[i + 2 + k])
            o += len
            i += k + 3
        }
        return o
    }

    /**
     * 灰度 → YUV420：Y 平面逐行填，U/V 全 128（灰度落在中性色度上）。
     *
     * `rowStride` 可能大于宽（编码器对齐），所以 Y 必须按行拷，不能整块 `put`。
     */
    private fun fillYuv(img: Image, gray: ByteArray, w: Int, h: Int) {
        val yPlane = img.planes[0]
        val yBuf = yPlane.buffer
        for (row in 0 until h) {
            yBuf.position(row * yPlane.rowStride)
            yBuf.put(gray, row * w, w)
        }
        for (pi in 1..2) {
            val b = img.planes[pi].buffer
            b.rewind()
            val fill = ByteArray(b.remaining()) { 128.toByte() }
            b.put(fill)
        }
    }
}
