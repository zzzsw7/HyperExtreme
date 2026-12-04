package com.frederic22.hyperextreme.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 「视频性能优化」的唯一入口（2026-11-29）。
 *
 * ## 优化什么
 *
 * 2026-11-29 起 `VideoCropTranscoder` **直出全 I 帧** ⇒ 这里通常只做一件事：
 * 给主视频写样本索引 `vid_<ts>.kf.idx`（几十毫秒）。旧数据（主视频是普通 GOP）仍会
 * 转一份 `vid_<ts>.kf.mp4` 再建索引，两条路并存，已导入的视频不用重导。
 * 有景深时 alpha 一并弄成全关键帧（否则倒放时 alpha 那条还要 seek 30 帧，把主视频省下的全吃掉）。
 * 为什么必须是全关键帧：`MediaCodec` 不支持反向解码，倒放每退一帧都要从前一个同步帧解起，
 * GOP=30 时每步约 75ms，60fps 的预算只有 16.7ms。
 *
 * ## 为什么不再有「优化播放」按钮
 *
 * 转码+索引只要几秒、用户一般感知不到，所以改成**导入成功就静默跑**，
 * 应用前再当闸门用（见 `RasterWallpaperPage.applyGroup`）。
 *
 * ## 三条硬约束
 *
 * 1. **不挂页面生命周期**：导入后用户立刻点 ✔ 退出，转码也要跑完 ⇒ 自带
 *    `CoroutineScope(SupervisorJob() + Dispatchers.IO)`。
 * 2. **同组去重**：同一组同一时刻只允许一个任务；发现正在跑的是别的视频（刚换过）
 *    就取消旧的再起新的。应用闸门撞上正在跑的任务时**复用它**（`await`），不重复转。
 * 3. **可应用判据要能自证**：只看盘上有没有 `kf.mp4` + **v2 索引**，不信任何内存标记 ——
 *    转码与索引写入都是「先写 `.tmp` 再 rename」，进程被杀只会留 `.tmp`，不会留半成品。
 */
internal object KeyframeOptimizer {

    private const val TAG = "HX-RASTER"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 正在优化的组 id 集合（二级页据此禁用「计算视频景深」并改文案）。 */
    private val _running = MutableStateFlow<Set<String>>(emptySet())
    val running: StateFlow<Set<String>> = _running.asStateFlow()

    private class Outcome(val ok: Boolean, val msg: String)

    /** groupId → (video, 在跑的任务)。只在 [obtain] 里读写，用 `@Synchronized` 兜住。 */
    private val inflight = HashMap<String, Pair<String, Deferred<Outcome>>>()

    /**
     * **可应用判据**：全关键帧版本与 v2 索引都在盘上。
     *
     * 没有视频（纯图片组）恒为 true —— 这条链只管视频光栅。
     * alpha 暂不纳入判据（2026-11-29 用户定：景深相关后续再谈）。
     */
    fun isPlayable(group: RasterGroup, video: String? = group.video): Boolean {
        val v = video ?: return true
        val kf = group.keyframeFileOf(v) ?: return false
        if (!kf.isFile) return false
        return KeyframeTranscoder.isIndexV2(KeyframeTranscoder.indexFileOf(kf))
    }

    fun isOptimizing(groupId: String): Boolean = groupId in _running.value

    /**
     * 确保 [group] 的 [video] 可播放；不可播放就（在后台）转一遍。
     *
     * ⚠️ **必须在主线程调用** —— 已可播放时 [onDone] 是同步回调的（应用操作要"点了就生效"）。
     * 需要转码时 [onDone] 在**转码完成后回主线程**调。
     *
     * @param onDone `(成功?, 失败原因)`。已经可播放时是 `(true, "")`。
     */
    fun ensure(
        ctx: Context,
        group: RasterGroup,
        video: String,
        onDone: (Boolean, String) -> Unit,
    ) {
        if (isPlayable(group, video)) {
            onDone(true, "")
            return
        }
        val task = obtain(ctx, group, video)
        scope.launch {
            val o = try {
                task.await()
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                Outcome(false, t.message ?: t.javaClass.simpleName)
            }
            withContext(Dispatchers.Main) { onDone(o.ok, o.msg) }
        }
    }

    @Synchronized
    private fun obtain(ctx: Context, group: RasterGroup, video: String): Deferred<Outcome> {
        val cur = inflight[group.id]
        if (cur != null && cur.second.isActive) {
            // 同视频 ⇒ 复用（别转两遍）；换了视频 ⇒ 旧任务作废
            if (cur.first == video) return cur.second
            cur.second.cancel()
        }
        val app = ctx.applicationContext ?: ctx
        val d = scope.async { runOptimize(app, group, video) }
        inflight[group.id] = video to d
        return d
    }

    /** 真正的转码（IO 线程）。异常一律收成 [Outcome]，不往外抛（除取消）。 */
    private suspend fun runOptimize(ctx: Context, group: RasterGroup, video: String): Outcome {
        _running.update { it + group.id }
        val lines = ArrayList<String>(4).apply { add("组 ${group.id}，视频 $video") }
        var ok = false
        var msg = ""
        try {
            val src = File(group.dir, video)
            val out = group.keyframeFileOf(video) ?: return Outcome(false, "组路径异常")
            // 旧数据里 kf 是单独一份；2026-11-29 起裁剪**直出全 I 帧**，`keyframeFileOf`
            // 返回的就是主视频本身（只有旧数据的 `.kf.mp4` 还在时才会指向它）。
            val kfFile = File(group.dir, video.substringBeforeLast('.') + KF_SUFFIX)
            val r = if (out.isFile && KeyframeTranscoder.isAllKeyframes(out)) {
                // 已经是全 I 帧、只缺索引 ⇒ 只补索引，不重转（一次 10 秒不值）。
                // 直出路径走的就是这里（out == src），索引名仍是 `<video>.kf.idx`。
                val idxOk = KeyframeTranscoder.writeIndex(out, KeyframeTranscoder.indexFileOf(out))
                KeyframeTranscoder.Result(idxOk, if (idxOk) "ok" else "索引写入失败")
            } else {
                // 旧数据（主视频是普通 GOP、也没有 kf 副本）⇒ 仍然转一次
                KeyframeTranscoder.transcode(src, kfFile)
            }
            ok = r.ok
            msg = r.msg
            lines.add(
                when {
                    !r.ok -> "全关键帧失败：${r.msg}"
                    // 直出路径：视频本来就是全 I 帧，只补了索引（frames/codec 都是 0）
                    r.frames > 0 ->
                        "全关键帧：${r.codec} / ${r.frames} 帧 / ${r.bytes / 1024} KB / ${r.costMs} ms"
                    else -> "全关键帧：已是全 I 帧，仅补索引（${src.length() / 1024} KB）"
                },
            )
            // alpha 一并弄成全关键帧 + 索引。
            // 2026-11-30 起 `depth.mp4` 在 alpha 产出后就被删掉，所以判据是「alpha 存在」
            // 或「depth 还在（说明 alpha 上次转码失败，`buildAlphaVideo` 会现转）」。
            val alphaNow = group.alphaFileOf(video)
            if (r.ok && (alphaNow?.isFile == true || group.depthFileOf(video)?.isFile == true)) {
                val af = group.alphaFileOf(video)
                val ai = group.alphaIndexFileOf(video)
                val a = if (af != null && af.isFile && KeyframeTranscoder.isAllKeyframes(af)) {
                    val idxOk = ai != null && KeyframeTranscoder.writeIndex(af, ai)
                    DepthVideoTranscoder.Result(
                        idxOk, 0, 0, 0, if (idxOk) "ok" else "alpha 索引写入失败",
                    )
                } else if (group.depthFileOf(video)?.isFile == true) {
                    RasterStore.buildAlphaVideo(group, video, allKeyframes = true)
                } else {
                    // alpha 存在但不是全 I 帧、depth 又已经被删（2026-11-30 的新常态）⇒
                    // 没有源可转了。旧版本生成的 alpha 会落到这里，让用户重算一次景深即可。
                    DepthVideoTranscoder.Result(
                        false, 0, 0, 0, "alpha 非全关键帧且 depth 已删，需重算景深",
                    )
                }
                lines.add(
                    if (a.ok) {
                        "alpha 转码：${a.frames} 帧 / ${a.bytes / 1024} KB / ${a.elapsedMs} ms"
                    } else {
                        "alpha 转码失败：${a.msg}"
                    },
                )
            }
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            ok = false
            msg = t.message ?: t.javaClass.simpleName
            lines.add("异常：$msg")
            Log.w(TAG, "视频性能优化异常", t)
        } finally {
            _running.update { it - group.id }
            RunLog.append(ctx, "光栅壁纸 · 视频性能优化", lines, ok)
        }
        return Outcome(ok, msg)
    }
}
