package com.frederic22.hyperextreme.data

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File

/**
 * 视频光栅的**全关键帧转码器**（2026-11-29）。
 *
 * ## 为什么需要它
 *
 * 光栅是「按角度刮擦」的：帧号由 `|pan| / panMaxRad` 直接算出，正放是顺序前进、
 * **倒放是逐帧后退**。而 `MediaCodec` 不支持反向解码 —— 退一帧必须
 * `seekTo(前一个同步帧)` 再从 I 帧顺序解到目标。
 *
 * 我们实测这台机器解码 **5ms/帧**，原片 GOP=30 ⇒ 倒放平均要解 15 帧 = **75ms**，
 * 而 60fps 的预算是 16.7ms ⇒ 倒放掉到 30fps 上下，观感就是「正放顺、倒放一顿一顿」。
 *
 * 解法（参考 `tianyinwallpaper` 的 `KeyframeTranscoder`，vivo 则靠极低码率摊薄）：
 * **每帧都是关键帧（GOP=1）**，seek 落在目标帧本身，只需解 1~2 帧 ≈ 10ms，
 * 正放倒放完全一致。代价是体积，所以：
 *
 * * 用 **HEVC**（同质量下比 AVC 小 30~40%，设备有 `c2.qti.hevc.encoder`）；
 * * 编码器不听话（没做到全关键帧）就**自动退回 AVC 全关键帧**；
 * * 转完用 `MediaExtractor.sampleFlags` 校验「关键帧数 == 总帧数」，不达标算失败。
 *
 * ## 管线
 *
 * ```
 * MediaExtractor → 解码器 → 编码器 InputSurface → MediaMuxer
 * ```
 *
 * GPU 直通，不落 CPU（没有 YUV 拷贝），所以 360 帧只要几秒。
 */
internal object KeyframeTranscoder {

    /** 转码结果。[codec] 是实际用上的编码器类型（`video/hevc` / `video/avc`）。 */
    internal data class Result(
        val ok: Boolean,
        val msg: String,
        val codec: String = "",
        val frames: Int = 0,
        val bytes: Long = 0,
        val costMs: Long = 0,
    )

    /**
     * 采样索引的文件名（和 `kf.mp4` 同目录、同主名）：`vid_<ts>.kf.idx`。
     *
     * 有它才能「按偏移直读样本」：全 I 帧时每帧都能独立解码，**不需要 `seekTo`**，
     * 倒放就是"按递减的帧号读 + 喂"，单步成本从 18ms 降到 6~8ms（见 `IndexedVideoSource`）。
     */
    fun indexFileOf(kfFile: File): File =
        File(kfFile.parentFile, kfFile.name.removeSuffix(".mp4").removeSuffix(".kf") + KF_IDX_SUFFIX)

    /**
     * 解析 [mp4] 的 `stbl`，把「每帧的 (offset, size)」写到 [idxFile]。
     *
     * 格式（小端无所谓，两端都是我们自己）：
     * ```
     * "HXKI" | version:Int | count:Int | count × (offset:Long, size:Int)
     * ```
     *
     * 只在**转码后**调一次（App 进程），渲染器那边只需顺序读这个文件，不做任何 MP4 解析。
     */
    fun writeIndex(mp4: File, idxFile: File): Boolean = runCatching {
        val info = parseSamples(mp4)
        val samples = info.samples
        if (samples.isEmpty()) {
            Log.w(TAG, "索引解析失败：${mp4.name} 里没解析出样本（stbl 结构异常）")
            return false
        }
        Log.w(TAG, "索引解析：${mp4.name} 共 ${samples.size / 2} 帧，${info.width}×${info.height}，hevc=${info.hevc}")
        val tmp = File(idxFile.parentFile, idxFile.name + ".tmp")
        java.io.DataOutputStream(java.io.BufferedOutputStream(tmp.outputStream())).use { out ->
            out.write("HXKI".toByteArray(Charsets.US_ASCII))
            // v2：多了 csd-0 / csd-1。**没有它们解码器不会出一帧** ——
            // 走 MediaExtractor 时这两个参数集是从容器的 hvcC/avcC 里带出来的，
            // 直读路径必须自己带上（2026-11-29 真机 `in=617 / decoded=0` 的根因）。
            out.writeInt(2)
            // 尺寸 + 编码类型都写进索引头：渲染器只读这个文件就能建 SurfaceTexture / 选解码器
            out.writeInt(info.width)
            out.writeInt(info.height)
            out.writeInt(if (info.hevc) 1 else 0)
            out.writeInt(samples.size / 2)
            val csd = readCsd(mp4)
            val c0 = csd.first ?: ByteArray(0)
            val c1 = csd.second ?: ByteArray(0)
            out.writeInt(c0.size)
            out.write(c0)
            out.writeInt(c1.size)
            out.write(c1)
            for (i in samples.indices step 2) {
                out.writeLong(samples[i])
                out.writeInt(samples[i + 1].toInt())
            }
        }
        runCatching { idxFile.delete() }
        tmp.renameTo(idxFile)
    }.getOrDefault(false)

    /** 索引解析结果：逐样本偏移 + 尺寸 + 编码类型（`stsd` 的 fourcc）。 */
    private class Mp4Info(
        val width: Int,
        val height: Int,
        val hevc: Boolean,
        val samples: LongArray,
    )

    /**
     * 从容器里取解码器参数集（`csd-0` / `csd-1`）。
     *
     * 直读路径手工构造 `MediaFormat`，如果不塞这两个，解码器**一帧都不会输出**
     * （它不知道 SPS/PPS/VPS）。这里借 `MediaExtractor` 读一次，省得自己解析
     * `avcC` / `hvcC` 的变长结构。
     */
    private fun readCsd(mp4: File): Pair<ByteArray?, ByteArray?> = runCatching {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(mp4.absolutePath)
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") != true) continue
                return@runCatching csdBytes(f, "csd-0") to csdBytes(f, "csd-1")
            }
            null to null
        } finally {
            runCatching { ex.release() }
        }
    }.getOrDefault(null to null)

    private fun csdBytes(f: MediaFormat, key: String): ByteArray? = runCatching {
        val buf = f.getByteBuffer(key) ?: return null
        val arr = ByteArray(buf.remaining())
        buf.get(arr)
        arr
    }.getOrNull()

    /**
     * 索引是不是 **v2**（带 `csd-0` / `csd-1`）。
     *
     * v1 没有参数集，直读会全黑；所以渲染器遇到 v1 必须回落到 `VideoFrameSource`，
     * UI 也要认为「还没优化」，好让用户再点一次把索引重写。
     */
    fun isIndexV2(f: File): Boolean = runCatching {
        if (!f.isFile || f.length() < 8) return false
        java.io.DataInputStream(java.io.BufferedInputStream(f.inputStream())).use { ins ->
            val magic = ByteArray(4).also { ins.readFully(it) }
            String(magic, Charsets.US_ASCII) == "HXKI" && ins.readInt() >= 2
        }
    }.getOrDefault(false)

    /**
     * 这个文件是不是「每帧都是关键帧」。
     *
     * 给「已有 kf / alpha 只缺索引」的场景用：只有当它确实是全 I 帧时，才允许写索引
     * 走直读路径 —— 否则喂非同步帧给解码器会花屏（直读没有 seek 的重新定位机会）。
     */
    fun isAllKeyframes(f: File): Boolean {
        val (total, sync) = countFrames(f)
        return total > 0 && sync >= total
    }

    /** 返回 [Mp4Info]（samples 是扁平数组 `[offset0, size0, offset1, size1, …]`）。 */
    private fun parseSamples(f: File): Mp4Info = runCatching {
        java.io.RandomAccessFile(f, "r").use { raf ->
            val len = raf.length()
            val moov = findBox(raf, 0L, len, "moov") ?: return Mp4Info(0, 0, false, LongArray(0))
            var result = Mp4Info(0, 0, false, LongArray(0))
            for (trak in boxes(raf, moov[0], moov[1])) {
                if (trak.type != "trak") continue
                val mdia = findBox(raf, trak.start, trak.end, "mdia") ?: continue
                val hdlr = findBox(raf, mdia[0], mdia[1], "hdlr") ?: continue
                raf.seek(hdlr[0] + 8)
                val handler = ByteArray(4).also { raf.readFully(it) }.toString(Charsets.US_ASCII)
                if (handler != "vide") continue
                val minf = findBox(raf, mdia[0], mdia[1], "minf") ?: continue
                val stbl = findBox(raf, minf[0], minf[1], "stbl") ?: continue
                val stsd = findBox(raf, stbl[0], stbl[1], "stsd")
                var w = 0
                var h = 0
                var hevc = false
                if (stsd != null) {
                    // stsd 内容布局：version/flags(4) + entryCount(4) + entry
                    // entry：size(4) + fourcc(4) + … ⇒ fourcc 在 +12，
                    //        VisualSampleEntry 的 width/height 在 entry 起点 +32/+34 ⇒ content +40/+42
                    raf.seek(stsd[0] + 12)
                    val fourcc = ByteArray(4).also { raf.readFully(it) }
                        .toString(Charsets.US_ASCII)
                    hevc = fourcc == "hvc1" || fourcc == "hev1"
                    raf.seek(stsd[0] + 40)
                    w = raf.readShort().toInt() and 0xFFFF
                    h = raf.readShort().toInt() and 0xFFFF
                }
                result = Mp4Info(w, h, hevc, expandStbl(raf, stbl[0], stbl[1]))
                break
            }
            result
        }
    }.getOrDefault(Mp4Info(0, 0, false, LongArray(0)))

    /** 把 `stsz` / `stco|co64` / `stsc` 展开成逐样本偏移。 */
    private fun expandStbl(raf: java.io.RandomAccessFile, start: Long, end: Long): LongArray {
        var sizes = LongArray(0)
        var chunkOffsets = LongArray(0)
        var stsc = ArrayList<IntArray>()   // [firstChunk, samplesPerChunk]

        for (b in boxes(raf, start, end)) {
            when (b.type) {
                "stsz" -> {
                    // content：version/flags(4) + sample_size(4) + sample_count(4) + …
                    raf.seek(b.start + 4)
                    val uniform = raf.readInt()
                    val count = raf.readInt()
                    sizes = LongArray(count)
                    if (uniform != 0) {
                        java.util.Arrays.fill(sizes, uniform.toLong())
                    } else {
                        for (i in 0 until count) sizes[i] = raf.readInt().toLong()
                    }
                }
                "stco" -> {
                    raf.seek(b.start + 4)
                    val n = raf.readInt()
                    chunkOffsets = LongArray(n)
                    for (i in 0 until n) chunkOffsets[i] = raf.readInt().toLong() and 0xFFFFFFFFL
                }
                "co64" -> {
                    raf.seek(b.start + 4)
                    val n = raf.readInt()
                    chunkOffsets = LongArray(n)
                    for (i in 0 until n) chunkOffsets[i] = raf.readLong()
                }
                "stsc" -> {
                    raf.seek(b.start + 4)
                    val n = raf.readInt()
                    for (i in 0 until n) {
                        val first = raf.readInt()
                        val perChunk = raf.readInt()
                        raf.readInt()   // sampleDescriptionIndex
                        stsc.add(intArrayOf(first, perChunk))
                    }
                }
            }
        }
        if (sizes.isEmpty() || chunkOffsets.isEmpty() || stsc.isEmpty()) return LongArray(0)

        val out = LongArray(sizes.size * 2)
        var sample = 0
        var entry = 0
        for (chunk in chunkOffsets.indices) {
            val chunkNo = chunk + 1
            while (entry + 1 < stsc.size && stsc[entry + 1][0] <= chunkNo) entry++
            val perChunk = if (stsc.isEmpty()) 1 else stsc[entry][1]
            var off = chunkOffsets[chunk]
            repeat(perChunk) {
                if (sample >= sizes.size) return out.copyOf(sample * 2)
                out[sample * 2] = off
                out[sample * 2 + 1] = sizes[sample]
                off += sizes[sample]
                sample++
            }
        }
        return out.copyOf(sample * 2)
    }

    private class Box(val type: String, val start: Long, val end: Long)

    /** 读一层子 box（`start`/`end` 是容器**内容**的范围）。 */
    private fun boxes(raf: java.io.RandomAccessFile, start: Long, end: Long): List<Box> {
        val list = ArrayList<Box>()
        var p = start
        val hdr = ByteArray(8)
        while (p + 8 <= end) {
            raf.seek(p)
            raf.readFully(hdr)
            var size = ((hdr[0].toLong() and 0xFF) shl 24) or
                ((hdr[1].toLong() and 0xFF) shl 16) or
                ((hdr[2].toLong() and 0xFF) shl 8) or
                (hdr[3].toLong() and 0xFF)
            val type = String(hdr, 4, 4, Charsets.US_ASCII)
            var headerSize = 8L
            if (size == 1L) {
                val big = ByteArray(8)
                raf.readFully(big)
                size = 0
                for (b in big) size = (size shl 8) or (b.toLong() and 0xFF)
                headerSize = 16L
            } else if (size == 0L) {
                size = end - p
            }
            if (size < headerSize || p + size > end) break
            list.add(Box(type, p + headerSize, p + size))
            p += size
        }
        return list
    }

    /** 找直接子 box，返回 `[内容起点, 内容终点]`。 */
    private fun findBox(raf: java.io.RandomAccessFile, start: Long, end: Long, type: String): LongArray? {
        for (b in boxes(raf, start, end)) {
            if (b.type == type) return longArrayOf(b.start, b.end)
        }
        return null
    }

    /**
     * 把 [src] 转成全关键帧写到 [out]（先写 `.tmp` 再改名，失败不留半成品）。
     *
     * 先试 HEVC，失败或「没做到全关键帧」就退回 AVC 再来一次。
     *
     * ⚠️ 阻塞调用，调用方必须在 IO 线程。
     */
    fun transcode(src: File, out: File): Result {
        val t0 = System.currentTimeMillis()
        if (!src.isFile || src.length() <= 0L) return Result(false, "源视频不存在")
        val tmp = File(out.parentFile, out.name + ".tmp")
        runCatching { tmp.delete() }

        val hevc = runOnce(src, tmp, out, MediaFormat.MIMETYPE_VIDEO_HEVC)
        if (hevc.ok) {
            return hevc.copy(costMs = System.currentTimeMillis() - t0)
        }
        Log.w(TAG, "HEVC 全关键帧失败（${hevc.msg}），退回 AVC")
        runCatching { tmp.delete() }
        val avc = runOnce(src, tmp, out, MediaFormat.MIMETYPE_VIDEO_AVC)
        if (avc.ok) return avc.copy(costMs = System.currentTimeMillis() - t0)
        runCatching { tmp.delete() }
        return Result(false, "HEVC：${hevc.msg}；AVC：${avc.msg}", costMs = System.currentTimeMillis() - t0)
    }

    /** 转码 + 校验。成功时已经把 [tmp] 改名成 [out]。 */
    private fun runOnce(src: File, tmp: File, out: File, mime: String): Result {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var inputSurface: android.view.Surface? = null
        try {
            extractor.setDataSource(src.absolutePath)
            var track = -1
            var inFmt: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    track = i
                    inFmt = f
                    break
                }
            }
            if (track < 0 || inFmt == null) return Result(false, "没有视频轨")
            extractor.selectTrack(track)

            // 尺寸必须偶数（编码器 2×2 对齐）；旋转单独用 muxer 的 orientation hint 保留。
            val w = inFmt.getInteger(MediaFormat.KEY_WIDTH).let { if (it % 2 != 0) it - 1 else it }
            val h = inFmt.getInteger(MediaFormat.KEY_HEIGHT).let { if (it % 2 != 0) it - 1 else it }
            val fps = runCatching { inFmt.getInteger(MediaFormat.KEY_FRAME_RATE) }.getOrDefault(60)
                .coerceIn(1, 240)
            val rotation = runCatching { inFmt.getInteger(MediaFormat.KEY_ROTATION) }.getOrDefault(0)

            val encFmt = MediaFormat.createVideoFormat(mime, w, h).apply {
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                // ★ 全关键帧：这就是整个类的存在理由（见类注释）
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 0)
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                )
                // 全 I 帧的码率需求远高于普通编码：`w*h*24` ≈ 0.8 bit/px @30fps
                //（1200×2670 ⇒ 77Mbps，6 秒约 57MB）。原来是 `w*h*11`（0.37 bpp），
                // 用户实测有细微噪点、色彩丰富处更明显 ⇒ 与 `VideoCropTranscoder`
                // 直出全 I 帧的口径统一（2026-11-29）。
                setInteger(MediaFormat.KEY_BIT_RATE, (w.toLong() * h * 24 / 1000).toInt() * 1000)
            }

            encoder = MediaCodec.createEncoderByType(mime)
            encoder.configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = encoder.createInputSurface()
            encoder.start()

            decoder = MediaCodec.createDecoderByType(
                inFmt.getString(MediaFormat.KEY_MIME)!!,
            )
            decoder.configure(inFmt, inputSurface, null, 0)
            decoder.start()

            muxer = MediaMuxer(tmp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (rotation != 0) runCatching { muxer.setOrientationHint(rotation) }

            var muxTrack = -1
            var muxStarted = false
            var inputDone = false
            var outputDone = false
            var decoderDone = false
            var frames = 0
            val info = MediaCodec.BufferInfo()
            val deadline = System.currentTimeMillis() + TIMEOUT_MS

            while (!outputDone) {
                if (System.currentTimeMillis() > deadline) return Result(false, "超时（${TIMEOUT_MS}ms）")

                // ── 喂解码器 ──
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(1_000)
                    if (inIdx >= 0) {
                        val buf = decoder.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                // ── 解码器 → 编码器 Surface ──
                if (!decoderDone) {
                    val outIdx = decoder.dequeueOutputBuffer(info, 0)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        // 尺寸由解码器决定，编码器那边已经按 w×h 配好，这里不用管
                    } else if (outIdx >= 0) {
                        // release(true)：把这一帧真正渲染进编码器的 InputSurface
                        decoder.releaseOutputBuffer(outIdx, true)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            decoderDone = true
                            runCatching { encoder.signalEndOfInputStream() }
                        }
                    }
                }

                // ── 排空编码器 ──
                while (true) {
                    val encIdx = encoder.dequeueOutputBuffer(info, 0)
                    when {
                        encIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            muxTrack = muxer.addTrack(encoder.outputFormat)
                            muxer.start()
                            muxStarted = true
                        }
                        encIdx >= 0 -> {
                            if (info.size > 0 && muxStarted) muxer.writeSampleData(muxTrack, encoder.getOutputBuffer(encIdx)!!, info)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                            encoder.releaseOutputBuffer(encIdx, false)
                            if (muxStarted) frames++
                        }
                        else -> Unit   // TRY_AGAIN_LATER / 其他
                    }
                    if (encIdx < 0 || outputDone) break
                }
            }

            runCatching { muxer.stop() }
            runCatching { muxer.release() }
            muxer = null
            if (!tmp.isFile || tmp.length() <= 0L) return Result(false, "产物为空")
            if (!tmp.renameTo(out)) {
                runCatching { out.delete() }
                if (!tmp.renameTo(out)) return Result(false, "改名失败")
            }

            // ── 校验：关键帧数必须等于总帧数 ──
            val (total, sync) = countFrames(out)
            if (total <= 0) return Result(false, "产物读不出来")
            if (sync < total) {
                runCatching { out.delete() }
                return Result(
                    false,
                    "没做到全关键帧（$sync/$total，编码器不认 i-frame-interval=0）",
                    codec = mime, frames = total, bytes = out.length(),
                )
            }
            // 顺手写样本索引：渲染器靠它跳过 MediaExtractor 直读样本（倒放才跟手）
            val indexed = writeIndex(out, indexFileOf(out))
            return Result(
                ok = true,
                msg = if (indexed) "ok" else "ok（索引写入失败，倒放会退化为 seek）",
                codec = mime,
                frames = total,
                bytes = out.length(),
            )
        } catch (t: Throwable) {
            Log.w(TAG, "transcode 失败（$mime）", t)
            return Result(false, "${t.javaClass.simpleName}: ${t.message}")
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { inputSurface?.release() }
            runCatching { extractor.release() }
            runCatching { if (tmp.isFile && !tmp.delete()) Log.w(TAG, "临时文件删不掉") }
        }
    }

    /**
     * 数「总帧数 / 关键帧数」。
     *
     * 用 `MediaExtractor.sampleFlags` 而不是自己解析 `stss` —— 平台已经帮我们把 MP4 索引
     * 解好了，同样的判据、零风险。
     */
    private fun countFrames(f: File): Pair<Int, Int> {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(f.absolutePath)
            var track = -1
            for (i in 0 until ex.trackCount) {
                val m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("video/")) { track = i; break }
            }
            if (track < 0) return 0 to 0
            ex.selectTrack(track)
            var total = 0
            var sync = 0
            while (ex.sampleTime >= 0L) {
                total++
                if ((ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) sync++
                if (!ex.advance()) break
            }
            total to sync
        } catch (t: Throwable) {
            Log.w(TAG, "countFrames 失败", t)
            0 to 0
        } finally {
            runCatching { ex.release() }
        }
    }

    private const val TAG = "HX-Keyframe"
    private const val TIMEOUT_MS = 180_000L
}
