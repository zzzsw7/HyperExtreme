package com.frederic22.hyperextreme.data

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.frederic22.hyperextreme.spatial.SpatialCrop
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 视频**画幅**裁剪 + 缩放转码（2026-11-29）。
 *
 * ```
 * MediaExtractor（seek trimIn，只取视频轨）
 *      ↓
 * MediaCodec 解码器 ──► SurfaceTexture(OES 纹理)
 *                            ↓  旋转(KEY_ROTATION) × 裁剪/缩放矩阵
 *                         GL（EGLSurface = 编码器 InputSurface）
 *                            ↓
 * MediaCodec 编码器（HEVC 优先，AVC 兜底）
 *      ↓
 * MediaMuxer（无音轨；方向已烘焙 ⇒ 不再写 orientation hint）
 * ```
 *
 * ## 为什么必须重编码
 *
 * 原来的 `RasterStore.cutToMp4` 是 `MediaExtractor → MediaMuxer` 纯 remux（毫秒级），
 * 但它只能改**时长**。要改**画幅**（裁剪 + 缩放）就必须过一遍解码/编码。
 *
 * 换来的是后面每一步都变小：`kf.mp4` / `depth.mp4` / `alpha.mp4` 全按新尺寸走，
 * 景深与光栅转码的计算量跟着降。
 *
 * ## 裁剪模型（与显示区域页同源）
 *
 * [SpatialCrop.Crop] 的 `cx/cy/zoom` 直接复用，只是基准从「整图」变成「cover」：
 * * `zoom = 1` ⇒ 画面刚好铺满输出框（不露边）；
 * * `zoom ∈ [1, 2]` ⇒ 额外放大，可移动范围随之变大。
 *
 * `visibleHalfX/Y` 由 [coverHalf] 算：它是「cover 后可见区域占源 uv 的一半」。
 *
 * ## 时间戳
 *
 * 解码器输出的是**源时间**；这里统一减去 `trimInUs` 归零，并保证严格单调递增
 * （`eglPresentationTimeANDROID` 不接受倒退）。
 *
 * ⚠️ 阻塞调用，调用方必须在 IO 线程。
 */
internal object VideoCropTranscoder {

    private const val TAG = "HX-RASTER"

    /** 单次转码的总超时（6 秒片子正常 2~4 秒，给足余量）。 */
    private const val TIMEOUT_MS = 90_000L

    /** `EGL_RECORDABLE_ANDROID`（编码器 InputSurface 必须能用这个 flag 建 context）。 */
    private const val EGL_RECORDABLE_ANDROID = 0x3142

    /**
     * 视频元信息。
     *
     * ⚠️ **尺寸一律取自 `MediaExtractor` 的 `MediaFormat`，不用
     * `MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH/HEIGHT`**（2026-11-29）：
     * 后者在部分机型/容器上返回的是**已旋转**的展示尺寸，再按 `KEY_ROTATION` 换一次
     * 就会得到反的宽高比 —— 这正是「有些视频预览铺不满、有些被拉伸」的根因。
     *
     * `MediaExtractor` 的 `KEY_WIDTH/KEY_HEIGHT` 语义固定是**编码尺寸**，配合
     * `KEY_ROTATION` 自己换，才是唯一自洽的口径。
     */
    data class Meta(
        /** 原片总时长（ms）。 */
        val durationMs: Long,
        /** 编码尺寸（未旋转）。 */
        val encW: Int,
        val encH: Int,
        /** 显示时需要顺时针旋转的角度（0/90/180/270）。 */
        val rotation: Int,
        val fps: Int,
        /**
         * 源码率（bps）。0 = 容器里没写、读不到。
         *
         * 目前**不参与码率决策**（全 I 帧的 bpp 需求与普通 GOP 不可比，见 [bitrateFor]），
         * 仅作诊断信息保留 —— 排查"为什么这支片子特别糊/特别大"时能对上账。
         */
        val srcBitrate: Int = 0,
    ) {
        /** 展示尺寸（旋转归正后，= 用户看到的方向）。 */
        val dispW: Int get() = if (rotation == 90 || rotation == 270) encH else encW
        val dispH: Int get() = if (rotation == 90 || rotation == 270) encW else encH

        /** 比例是否「原始方向就是竖的」（调试用）。 */
        val valid: Boolean get() = encW > 0 && encH > 0
    }

    data class Result(
        val ok: Boolean,
        val width: Int = 0,
        val height: Int = 0,
        val msg: String = "",
        val costMs: Long = 0L,
    )

    // ───────────────────────────── 探测 ─────────────────────────────

    /** 读元信息；失败返回 `null`。**同步阻塞**。 */
    fun probe(ctx: Context, uri: Uri): Meta? = runCatching {
        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            val ex = MediaExtractor()
            try {
                ex.setDataSource(pfd.fileDescriptor)
                for (i in 0 until ex.trackCount) {
                    val f = runCatching { ex.getTrackFormat(i) }.getOrNull() ?: continue
                    if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") != true) continue
                    val w = runCatching { f.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(0)
                    val h = runCatching { f.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(0)
                    val rot = runCatching { f.getInteger(MediaFormat.KEY_ROTATION) }
                        .getOrDefault(0)
                    val fps = runCatching { f.getInteger(MediaFormat.KEY_FRAME_RATE) }
                        .getOrDefault(30).coerceIn(1, 120)
                    // 源码率：读不到给 0（后面按 `w*h*10` 降级）。有些封装会写 -1。
                    val srcBr = runCatching { f.getInteger(MediaFormat.KEY_BIT_RATE) }
                        .getOrDefault(0).coerceAtLeast(0)
                    // KEY_DURATION 单位是**微秒**
                    val durUs = runCatching { f.getLong(MediaFormat.KEY_DURATION) }
                        .getOrDefault(0L)
                    return@use Meta(
                        durationMs = (durUs / 1000L).coerceAtLeast(0L),
                        encW = w,
                        encH = h,
                        rotation = ((rot % 360) + 360) % 360,
                        fps = fps,
                        srcBitrate = srcBr,
                    )
                }
                null
            } finally {
                runCatching { ex.release() }
            }
        }
    }.getOrNull()

    /**
     * 「cover 后可见区域占源 uv 的一半」—— 给 [SpatialCrop.clampWith] 用。
     *
     * 源比例比框宽 ⇒ 横向被裁（`halfX < 0.5`）；否则纵向被裁。
     */
    fun coverHalf(srcW: Int, srcH: Int, boxW: Int, boxH: Int): Pair<Float, Float> {
        if (srcW <= 0 || srcH <= 0 || boxW <= 0 || boxH <= 0) return 0.5f to 0.5f
        val srcRatio = srcW.toFloat() / srcH
        val boxRatio = boxW.toFloat() / boxH
        return if (srcRatio > boxRatio) {
            // 源更宽 ⇒ 左右裁掉，可见宽度 = boxRatio / srcRatio
            (boxRatio / srcRatio / 2f) to 0.5f
        } else {
            0.5f to (srcRatio / boxRatio / 2f)
        }
    }

    /**
     * 输出尺寸：保持裁剪窗口的比例（= 框的比例），**只缩不放**，宽高取偶。
     *
     * 例：4K 竖屏裁出 2160×4806 的区域、上限 1200×2670 ⇒ `1200×2670`；
     * 1080P 竖屏裁出 1080×2403 ⇒ 原样（不放大）。
     */
    fun outputSize(cropW: Int, cropH: Int, maxW: Int, maxH: Int): Pair<Int, Int> {
        if (cropW <= 0 || cropH <= 0) return 2 to 2
        val s = min(1f, min(maxW.toFloat() / cropW, maxH.toFloat() / cropH))
        val w = ((cropW * s).roundToInt() and 0x7FFFFFFE).coerceAtLeast(2)
        val h = ((cropH * s).roundToInt() and 0x7FFFFFFE).coerceAtLeast(2)
        return w to h
    }

    /**
     * 目标码率（bps）—— **全 I 帧口径**。
     *
     * `w*h*24` ≈ 0.8 bit/px @30fps（652×1450 ⇒ 22.7Mbps，6 秒约 17MB）。
     *
     * 为什么不再「跟随源码率」：源片是**普通 GOP**，它的 bpp 里含大量 P/B 帧的分摊；
     * 全 I 帧每帧都要独立承载整幅画面，同 bpp 根本不够（原来 `w*h*11` 那版就是
     * 0.37 bit/px，用户实测"细微噪点、色彩丰富处更明显"）。两者量纲不可比 ⇒
     * 与其按源码率乘一个玄学倍数，不如给一个能锁死质量的固定 bpp。
     *
     * 下限 2 Mbps 兜小尺寸；不设上限（`outputSize` 保证输出像素 ≤ 屏幕）。
     */
    private fun bitrateFor(outW: Int, outH: Int): Int {
        val target = (outW.toLong() * outH * 24).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return maxOf(2_000_000, target)
    }

    // ───────────────────────────── 转码 ─────────────────────────────

    /**
     * 把 `[inMs, outMs]` 区间按 [crop] 裁剪缩放到 [outW]×[outH]，写到 [out]。
     *
     * 先试 HEVC，失败退回 AVC（和 `KeyframeTranscoder` 同一条降级口径）。
     * 全程先写 `.tmp` 再改名，进程被杀不会留下「看着像但其实是半截」的正式文件。
     */
    fun transcode(
        ctx: Context,
        uri: Uri,
        out: File,
        inMs: Long,
        outMs: Long,
        meta: Meta,
        crop: SpatialCrop.Crop,
        outW: Int,
        outH: Int,
    ): Result {
        val t0 = System.currentTimeMillis()
        val tmp = File(out.parentFile, out.name + ".tmp")
        runCatching { tmp.delete() }

        val hevc = runOnce(ctx, uri, tmp, out, MediaFormat.MIMETYPE_VIDEO_HEVC, inMs, outMs, meta, crop, outW, outH)
        if (hevc.ok) return hevc.copy(costMs = System.currentTimeMillis() - t0)
        Log.w(TAG, "视频裁剪 HEVC 失败（${hevc.msg}），退回 AVC")
        runCatching { tmp.delete() }
        val avc = runOnce(ctx, uri, tmp, out, MediaFormat.MIMETYPE_VIDEO_AVC, inMs, outMs, meta, crop, outW, outH)
        if (avc.ok) return avc.copy(costMs = System.currentTimeMillis() - t0)
        runCatching { tmp.delete() }
        // 两条都失败 ⇒ 把两条原因一起落盘（toast 只显示拼接串，长起来会被系统截断）。
        RunLog.append(
            ctx,
            "光栅壁纸 · 视频裁剪（HEVC/AVC 都失败）",
            listOf(
                "区间=$inMs~$outMs  输出=${outW}x$outH",
                "源尺寸=${meta.dispW}x${meta.dispH}（编码 ${meta.encW}x${meta.encH}，rot=${meta.rotation}）",
                "HEVC：${hevc.msg}",
                "AVC：${avc.msg}",
            ),
            ok = false,
        )
        return Result(false, 0, 0, "HEVC：${hevc.msg}；AVC：${avc.msg}", System.currentTimeMillis() - t0)
    }

    private fun runOnce(
        ctx: Context,
        uri: Uri,
        tmp: File,
        out: File,
        mime: String,
        inMs: Long,
        outMs: Long,
        meta: Meta,
        crop: SpatialCrop.Crop,
        outW: Int,
        outH: Int,
    ): Result {
        val inUs = inMs * 1000L
        val spanUs = ((outMs - inMs).coerceAtLeast(1L)) * 1000L

        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var inputSurface: Surface? = null
        var stThread: HandlerThread? = null
        var egl: EglCore? = null
        var program: OesProgram? = null

        try {
            ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                extractor = MediaExtractor().apply { setDataSource(pfd.fileDescriptor) }
                var track = -1
                var inFmt: MediaFormat? = null
                for (i in 0 until extractor!!.trackCount) {
                    val f = runCatching { extractor!!.getTrackFormat(i) }.getOrNull() ?: continue
                    if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                        track = i
                        inFmt = f
                        break
                    }
                }
                if (track < 0 || inFmt == null) return Result(false, msg = "没有视频轨")
                extractor!!.selectTrack(track)
                extractor!!.seekTo(inUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

                // ── 编码器 ──
                val encFmt = MediaFormat.createVideoFormat(mime, outW, outH).apply {
                    setInteger(MediaFormat.KEY_FRAME_RATE, meta.fps.coerceIn(1, 120))
                    // ★ **直出全关键帧**（2026-11-29 用户定）：产物就是最终播放源，
                    //   `KeyframeOptimizer` 只补索引、不再转一遍 —— 省掉一次编码、
                    //   一次 generation loss（上一版"全 I 帧再编码"的细微噪点就是它）。
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 0)
                    setInteger(
                        MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrateFor(outW, outH))
                }
                encoder = MediaCodec.createEncoderByType(mime)
                encoder!!.configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                inputSurface = encoder!!.createInputSurface()
                encoder!!.start()

                // ── EGL + GL ──
                egl = EglCore().apply { init() }
                val eglSurface = egl!!.createWindowSurface(inputSurface!!)
                egl!!.makeCurrent(eglSurface)
                program = OesProgram().apply { init() }

                // ── 解码到 SurfaceTexture ──
                val oesTex = program!!.createOesTexture()
                val st = SurfaceTexture(oesTex)
                st.setDefaultBufferSize(meta.encW, meta.encH)
                val sem = Semaphore(0)
                stThread = HandlerThread("vcrop-st").apply { start() }
                st.setOnFrameAvailableListener({ sem.release() }, Handler(stThread!!.looper))
                val decoderSurface = Surface(st)

                decoder = MediaCodec.createDecoderByType(
                    inFmt.getString(MediaFormat.KEY_MIME)!!,
                )
                decoder!!.configure(inFmt, decoderSurface, null, 0)
                decoder!!.start()

                // ── muxer ──
                muxer = MediaMuxer(tmp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                // 方向已在 GL 里烘焙 ⇒ 不再写 orientation hint（写了会转两次）

                val cropM = cropMatrix(meta, crop)
                val stMatrix = FloatArray(16)
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var decoderDone = false
                var outputDone = false
                var muxTrack = -1
                var muxStarted = false
                var frames = 0
                var lastPts = -1L
                // 诊断用（2026-11-29）：编码器到底有没有产出、dequeue 失败了多少次。
                var encGot = 0
                var encIdle = 0
                val deadline = System.currentTimeMillis() + TIMEOUT_MS

                while (!outputDone) {
                    if (System.currentTimeMillis() > deadline) {
                        return Result(false, msg = "超时（${TIMEOUT_MS}ms）")
                    }

                    // ── 喂解码器（到 outMs 就发 EOS） ──
                    if (!inputDone) {
                        val inIdx = decoder!!.dequeueInputBuffer(1_000)
                        if (inIdx >= 0) {
                            val buf = decoder!!.getInputBuffer(inIdx)!!
                            val size = extractor!!.readSampleData(buf, 0)
                            val sampleUs = if (size >= 0) extractor!!.sampleTime else -1L
                            if (size < 0 || sampleUs - inUs >= spanUs) {
                                decoder!!.queueInputBuffer(
                                    inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputDone = true
                            } else {
                                decoder!!.queueInputBuffer(inIdx, 0, size, sampleUs, 0)
                                extractor!!.advance()
                            }
                        }
                    }

                    // ── 解码 ──
                    if (!decoderDone) {
                        val outIdx = decoder!!.dequeueOutputBuffer(info, 1_000)
                        if (outIdx >= 0) {
                            // ⚠️ seek 落在**前一个同步帧**，那之后解码器会先吐出
                            //    `sync .. inUs` 之间的帧。这些必须丢掉，否则输出视频
                            //    前面会多出最多一整个 GOP（起点就不对了）。
                            val keep = info.size > 0 && info.presentationTimeUs >= inUs
                            if (keep) {
                                // ⚠️ **顺序不能反**（2026-11-29 血泪）：`releaseOutputBuffer(true)`
                                // 会立刻把帧交给 SurfaceTexture，`onFrameAvailable` 投递到
                                // `stThread` 后可能在下一行之前就 `sem.release()` 了。
                                // 先 render 再 `drainPermits()` 会把这一帧的许可清掉 ⇒
                                // `tryAcquire` 干等 2 秒、报「等 SurfaceTexture 帧超时」，
                                // 且 100% 复现（handler 线程在另一个核上并行）。
                                // ⇒ 先清陈旧许可，再渲染。
                                sem.drainPermits()
                                decoder!!.releaseOutputBuffer(outIdx, true)
                                if (!sem.tryAcquire(2, TimeUnit.SECONDS)) {
                                    RunLog.append(
                                        ctx,
                                        "光栅壁纸 · 视频裁剪（等帧超时 · ${mime.substringAfterLast('/')}）",
                                        listOf(
                                            "outIdx=$outIdx size=${info.size} pts=${info.presentationTimeUs} " +
                                                "keep=$keep inUs=$inUs frames=$frames",
                                            "输出=${outW}x$outH 源=${meta.encW}x${meta.encH}",
                                        ),
                                        ok = false,
                                    )
                                    return Result(false, msg = "等 SurfaceTexture 帧超时")
                                }
                                st.updateTexImage()
                                st.getTransformMatrix(stMatrix)

                                val pts = framePts(info.presentationTimeUs, inUs, lastPts)
                                lastPts = pts
                                program!!.draw(oesTex, cropM, stMatrix, outW, outH)
                                egl!!.setPresentationTime(eglSurface, pts)
                                egl!!.swapBuffers(eglSurface)
                                frames++
                            } else {
                                // seek 落在前一个同步帧，它到 inUs 之间的帧要丢掉，
                                // 但 buffer **必须**还回去（否则输出队列很快耗尽）。
                                decoder!!.releaseOutputBuffer(outIdx, false)
                            }
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                decoderDone = true
                                runCatching { encoder!!.signalEndOfInputStream() }
                            }
                        }
                    }

                    // ── 排空编码器 ──
                    while (true) {
                        val encIdx = encoder!!.dequeueOutputBuffer(info, 0)
                        if (encIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            if (!muxStarted) {
                                muxTrack = muxer!!.addTrack(encoder!!.outputFormat)
                                muxer!!.start()
                                muxStarted = true
                            }
                        } else if (encIdx >= 0) {
                            encGot++
                            val bb = encoder!!.getOutputBuffer(encIdx)
                            if (bb != null && info.size > 0 && muxStarted &&
                                (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                            ) {
                                bb.position(info.offset)
                                bb.limit(info.offset + info.size)
                                muxer!!.writeSampleData(muxTrack, bb, info)
                            }
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputDone = true
                            }
                            encoder!!.releaseOutputBuffer(encIdx, false)
                        } else {
                            encIdle++          // -1 TRY_AGAIN_LATER（含编码器从未产出）
                        }
                        if (encIdx < 0 || outputDone) break
                    }
                }

                if (frames <= 0 || !muxStarted) {
                    RunLog.append(
                        ctx,
                        "光栅壁纸 · 视频裁剪（转码无输出 · ${mime.substringAfterLast('/')}）",
                        listOf(
                            "frames=$frames encGot=$encGot encIdle=$encIdle",
                            "inputDone=$inputDone decoderDone=$decoderDone outputDone=$outputDone muxStarted=$muxStarted",
                            "输出=${outW}x$outH 区间=$inMs~$outMs 源=${meta.encW}x${meta.encH}",
                        ),
                        ok = false,
                    )
                }
                if (frames <= 0) return Result(false, msg = "一帧都没解出来")
                if (!muxStarted) return Result(false, msg = "编码器没有输出格式")

                if (muxStarted) runCatching { muxer!!.stop() }
                runCatching { muxer!!.release() }
                muxer = null

                runCatching { decoder!!.stop() }
                runCatching { decoder!!.release() }
                decoder = null
                runCatching { decoderSurface.release() }
                runCatching { st.release() }

                if (!tmp.isFile || tmp.length() <= 0L) return Result(false, msg = "产物为空")
                runCatching { out.delete() }
                if (!tmp.renameTo(out)) return Result(false, msg = "改名失败")

                Log.i(TAG, "视频裁剪完成：${outW}×$outH，$frames 帧，${mime.substringAfterLast('/')}")
                return Result(true, outW, outH)
            }
            return Result(false, msg = "打不开视频")
        } catch (t: Throwable) {
            // 落盘：release 包在 HyperOS 上 `Log` 被白名单挡掉，只有文件能事后看。
            RunLog.append(
                ctx,
                "光栅壁纸 · 视频裁剪（runOnce 失败 · ${mime.substringAfterLast('/')}）",
                listOf(
                    "区间=$inMs~$outMs  输出=${outW}x$outH",
                    "源尺寸=${meta.dispW}x${meta.dispH}（编码 ${meta.encW}x${meta.encH}，rot=${meta.rotation}）",
                    t.stackTraceToString(),
                ),
                ok = false,
            )
            return Result(false, msg = "${t.javaClass.simpleName}: ${t.message}")
        } finally {
            // ⚠️ **不能在这里 stop muxer**（2026-11-29 血泪）：
            // `MediaMuxer.stop()` 只在 `start()` 之后合法，否则抛
            // `IllegalStateException("Can't stop due to wrong state(INITIALIZED)")`。
            // 而"提前 return"的路径（一帧没解出来 / 编码器没出格式）muxer 从未 start，
            // 这个异常会从 finally 冒出去、盖掉真正的失败原因（toast 变成
            // 「裁剪失败：Can't stop due to wrong state(INITIALIZED)」，
            // 且**没有类名、没有 HEVC/AVC 前缀**，正是它来自兜底 `getOrElse` 的证据）。
            // 正常路径已在上面 stop 过；这里只兜底 release，未 start 的文件本来就是废的。
            runCatching { muxer?.release() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { inputSurface?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { extractor?.release() }
            runCatching { stThread?.quitSafely() }
            runCatching { program?.release() }
            runCatching { egl?.release() }
        }
    }

    /**
     * 时间戳：减 `trimIn` 归零，并**保证严格单调**。
     *
     * `seekTo(SEEK_TO_PREVIOUS_SYNC)` 之后头几帧的 pts 可能小于 `trimIn`（同步帧在前面），
     * clamp 到 0 会让它们撞在一起；`eglPresentationTimeANDROID` 又不接受倒退
     * ⇒ 这里用「至少比上一帧大 1ms」兜住。
     */
    private fun framePts(srcUs: Long, inUs: Long, lastPts: Long): Long {
        val t = (srcUs - inUs).coerceAtLeast(0L)
        return if (t <= lastPts) lastPts + 1_000L else t
    }

    /**
     * 屏幕 uv（左上原点）→ 纹理坐标（交给 `uTexMatrix` 之前的那个空间）的 3×3 矩阵，
     * 列主序（`glUniformMatrix3fv(transpose = false)` 的格式）。
     *
     * 链：
     * ```
     * 屏幕 uv --crop--> 显示 uv（0..1，y 向下）
     * 显示 uv --rot--> 编码方向 uv
     * ```
     * y 翻转在 shader 里做（`1.0 - c.y`），这样这里的矩阵只含「缩放/平移/轴交换」，
     * 每一项都能对着公式验。
     */
    private fun cropMatrix(meta: Meta, crop: SpatialCrop.Crop): FloatArray {
        val (hx, hy) = coverHalf(meta.dispW, meta.dispH, SCREEN_W, SCREEN_H)
        val zoom = crop.zoom.coerceIn(SpatialCrop.ZOOM_MIN, SpatialCrop.ZOOM_MAX)
        val spanX = (2f * hx / zoom).coerceIn(1f / 8192f, 1f)
        val spanY = (2f * hy / zoom).coerceIn(1f / 8192f, 1f)
        // dc = 显示 uv（左上原点、y 向下）：dc = (a*u + b, c*v + d)
        val a = spanX
        val b = crop.cx.coerceIn(0f, 1f) - 0.5f * spanX
        val c = spanY
        val d = crop.cy.coerceIn(0f, 1f) - 0.5f * spanY
        // rotation 只做「显示 uv → 编码 uv」的轴交换，crop 已经在 dc 空间做完
        return when (meta.rotation) {
            90 -> mat3(0f, c, d, -a, 0f, 1f - b)          // tt = (dc.y, 1-dc.x)
            180 -> mat3(-a, 0f, 1f - b, 0f, -c, 1f - d)   // tt = (1-dc.x, 1-dc.y)
            270 -> mat3(0f, -c, 1f - d, a, 0f, b)         // tt = (1-dc.y, dc.x)
            else -> mat3(a, 0f, b, 0f, c, d)              // tt = dc
        }
    }

    /** 3×3 矩阵按**列主序**打包。参数顺序：m00 m01 m02 m10 m11 m12。 */
    private fun mat3(m00: Float, m01: Float, m02: Float, m10: Float, m11: Float, m12: Float) =
        floatArrayOf(
            m00, m10, 0f, // 第 0 列
            m01, m11, 0f, // 第 1 列
            m02, m12, 1f, // 第 2 列
        )

    /** 输出框的比例基准 = 屏幕（1200×2670）。 */
    private var SCREEN_W = 1200
    private var SCREEN_H = 2670

    /** 由调用方在导入前设置一次（App 侧拿得到真实屏幕）。 */
    fun setScreenSize(w: Int, h: Int) {
        if (w > 0 && h > 0) {
            SCREEN_W = w
            SCREEN_H = h
        }
    }

    // ───────────────────────────── EGL ─────────────────────────────

    /** 精简版 EGL 封装（`EGL_RECORDABLE_ANDROID` + ES2，够这里用）。 */
    private class EglCore {
        private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var context: EGLContext = EGL14.EGL_NO_CONTEXT
        private var config: EGLConfig? = null

        fun init() {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(display != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay 失败" }
            val ver = IntArray(2)
            check(EGL14.eglInitialize(display, ver, 0, ver, 1)) { "eglInitialize 失败" }

            val attribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE,
            )
            val cfgs = arrayOfNulls<EGLConfig>(1)
            val n = IntArray(1)
            check(EGL14.eglChooseConfig(display, attribs, 0, cfgs, 0, 1, n, 0) && n[0] > 0) {
                "eglChooseConfig 失败"
            }
            config = cfgs[0]

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext 失败" }
        }

        fun createWindowSurface(surface: Surface): EGLSurface {
            val attribs = intArrayOf(EGL14.EGL_NONE)
            val s = EGL14.eglCreateWindowSurface(display, config, surface, attribs, 0)
            check(s != null && s != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface 失败" }
            return s
        }

        fun makeCurrent(s: EGLSurface) {
            check(EGL14.eglMakeCurrent(display, s, s, context)) { "eglMakeCurrent 失败" }
        }

        /**
         * 给当前 EGL surface 打时间戳。
         *
         * ⚠️ `eglPresentationTimeANDROID` 的单位是**纳秒**，而我们的 pts 一路都是**微秒**
         * （`MediaCodec.BufferInfo.presentationTimeUs` 的原始量纲）⇒ 这里必须 ×1000。
         * 少乘这一下，编码器收到的全部帧时间戳都挤在 0~6ms 内，产物时长接近 0
         * （2026-11-29 修）。
         */
        fun setPresentationTime(s: EGLSurface, ptsUs: Long) {
            EGLExt.eglPresentationTimeANDROID(display, s, ptsUs * 1_000L)
        }

        fun swapBuffers(s: EGLSurface): Boolean = EGL14.eglSwapBuffers(display, s)

        fun release() {
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT,
                )
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(display)
            }
            display = EGL14.EGL_NO_DISPLAY
            context = EGL14.EGL_NO_CONTEXT
        }
    }

    // ───────────────────────────── GL ─────────────────────────────

    /**
     * OES 纹理采样 + 3×3 裁剪矩阵。
     *
     * 顶点：(0,0)-(1,1) 的 uv 直接当 `aTexCoord`（**屏幕语义**：左上原点、y 向下），
     * 位置单独给 clip space。这样裁剪矩阵可以用「人能看懂的方向」写。
     */
    private class OesProgram {
        private var program = 0
        private var aPos = 0
        private var aTex = 0
        private var uCrop = 0
        private var uSt = 0
        private var quad: FloatBuffer? = null
        private var tex: FloatBuffer? = null

        fun init() {
            val vs = """
                attribute vec2 aPos;
                attribute vec2 aTex;
                uniform mat3 uCrop;
                uniform mat4 uSt;
                varying vec2 vTex;
                void main() {
                    vec3 c = uCrop * vec3(aTex, 1.0);
                    // 裁剪后的「显示 uv」→ GL 纹理坐标（y 翻转）→ SurfaceTexture 的 transform
                    vTex = (uSt * vec4(c.x, 1.0 - c.y, 0.0, 1.0)).xy;
                    gl_Position = vec4(aPos, 0.0, 1.0);
                }
            """.trimIndent()
            val fs = """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                uniform samplerExternalOES uTex;
                varying vec2 vTex;
                void main() { gl_FragColor = texture2D(uTex, vTex); }
            """.trimIndent()

            val v = compile(GLES20.GL_VERTEX_SHADER, vs)
            val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
            program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, v)
            GLES20.glAttachShader(program, f)
            GLES20.glLinkProgram(program)
            val st = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, st, 0)
            check(st[0] == GLES20.GL_TRUE) { "链接 shader 失败：${GLES20.glGetProgramInfoLog(program)}" }
            GLES20.glDeleteShader(v)
            GLES20.glDeleteShader(f)

            aPos = GLES20.glGetAttribLocation(program, "aPos")
            aTex = GLES20.glGetAttribLocation(program, "aTex")
            uCrop = GLES20.glGetUniformLocation(program, "uCrop")
            uSt = GLES20.glGetUniformLocation(program, "uSt")

            // 四个角：(位置, 屏幕 uv)
            quad = floatArrayOf(
                -1f, -1f, 0f, 1f, // 左下 ← 屏幕左上
                1f, -1f, 1f, 1f, // 右下 ← 屏幕右上
                -1f, 1f, 0f, 0f, // 左上 ← 屏幕左下
                1f, 1f, 1f, 0f, // 右上 ← 屏幕右下
            ).toBuffer()
        }

        fun createOesTexture(): Int {
            val t = IntArray(1)
            GLES20.glGenTextures(1, t, 0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, t[0])
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR,
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR,
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE,
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE,
            )
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
            return t[0]
        }

        fun draw(texId: Int, cropM: FloatArray, stM: FloatArray, w: Int, h: Int) {
            GLES20.glViewport(0, 0, w, h)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)

            val q = quad!!
            q.position(0)
            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, q)
            GLES20.glEnableVertexAttribArray(aTex)
            q.position(2)
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, q)

            GLES20.glUniformMatrix3fv(uCrop, 1, false, cropM, 0)
            GLES20.glUniformMatrix4fv(uSt, 1, false, stM, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            GLES20.glDisableVertexAttribArray(aPos)
            GLES20.glDisableVertexAttribArray(aTex)
        }

        fun release() {
            if (program != 0) {
                runCatching { GLES20.glDeleteProgram(program) }
                program = 0
            }
        }

        private fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] == GLES20.GL_TRUE) {
                "编译 shader 失败：${GLES20.glGetShaderInfoLog(s)}\n$src"
            }
            return s
        }

        private fun FloatArray.toBuffer(): FloatBuffer =
            ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder())
                .asFloatBuffer().apply { put(this@toBuffer); position(0) }
    }
}
