package com.frederic22.hyperextreme.hook

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator

/**
 * 视频光栅的**主体层** —— 把主体画在 `keyguard_foreground_layer` 上，**压住时钟**。
 *
 * ## 和 `RasterOverlay`（图片链）的关系
 *
 * 两者的**层级/生命周期**要求完全一样（插同一层、摘掉系统主体、解锁淡出、AOD 隐藏、leash 缩放），
 * 所以骨架是照抄的；区别只在**数据来源**：
 *
 * | | 图片（[RasterOverlay]） | 视频（本类） |
 * |---|---|---|
 * | 载体 | `SubjectView.onDraw` + AGSL | **`SubjectView.onDraw` + AGSL**（同构） |
 * | 数据 | 每张图一张抠像 Bitmap（静态） | 每帧一张 hardware Bitmap（[RasterRenderer] 送进来） |
 *
 * 图片链已经稳定，**一个字都不动**。本类只复制骨架里真正需要的部分，注释里标了出处。
 *
 * ## 为什么是 AGSL（2026-11-29 定案）
 *
 * 「景深」在本项目的定义是**主体压住时钟**（《02》§3.14.5）⇒ 必须进 `keyguard_foreground_layer`
 * 这个 View 树。AGSL 的 `uniform shader` 只吃 `Bitmap`，而解码器给的是 YUV 私有纹理
 * （`wrapHardwareBuffer` 不认）—— **但中间加一跳就成立**：
 *
 * ```
 * OES 纹理 ──GL 全屏 blit──▶ ImageReader(RGBA_8888) ──wrapHardwareBuffer──▶ hardware Bitmap
 * ```
 *
 * 全程 GPU，不需要 CPU 转 YUV。2026-11-28 那版曾因此改用 `TextureView` 直采样，
 * 当时的理由是「CPU 转 Bitmap 10~20ms / 上限 30fps」—— 那条结论是错的，已整段删除。
 * 真机实测：`已出帧 400+ / drop=0`，仅首帧有一次 94~181ms（buffer 分配 + EGLSurface + shader 编译），
 * 稳态零慢帧。
 *
 * ## 线程
 *
 * 所有 View 操作在**主线程**（和 [RasterOverlay] 同一条纪律）；`ImageReader` 的创建/销毁
 * 通过 [onReaderReady] / [onReaderLost] 交给 `RasterRenderer` 的 GL 线程，
 * 每帧 Bitmap 由该线程调 [submitFrame] 送回来（内部切主线程）。
 */
internal object VideoSubjectOverlay {

    private const val ID_DEDUCTED = "deducted_image_view"
    private const val SYSTEMUI_PKG = "com.android.systemui"

    /** 与 `RasterOverlay` 的私有常量**同值**（那边的没暴露，改值要两边一起改）。 */
    private const val UNLOCK_FADE_MS = 40L
    private const val AOD_FADE_MS = 300L

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** 当前主体 View（只当"挂没挂上 / 可见不可见"用）。 */
    private var view: View? = null

    /** AGSL 载体。 */
    private var agsView: SubjectView? = null

    private var installedKey = ""
    private var leashScale = 1f

    /** 解锁淡出 / AOD 淡出已经起过（互斥：别让两条动画抢同一个 alpha）。 */
    private var fadeStarted = false

    /** 系统那个主体 ImageView（摘掉后留着，关闭时按原 index 插回）。 */
    private var systemSubject: View? = null
    private var systemSubjectParent: ViewGroup? = null
    private var systemSubjectIndex = 0
    private var systemSubjectVisibility = View.VISIBLE

    private var deductedId = 0

    /**
     * 本组要不要主体层（视频组 + 有 alpha 轨 + 「锁屏景深」开关开着）。
     *
     * 由 `RasterRenderer.startInternal` 写、`SpatialForegroundHider` 读。
     * 与 [RasterOverlay.active] **互斥** —— 视频组里 `runningLockDepth` 恒 false。
     */
    @Volatile private var enabled = false

    /**
     * View 尺寸就绪：`(viewW, viewH)`。
     *
     * 渲染器据此建 `ImageReader` + 它的 EGLSurface（**每帧先把「帧 × alpha」画进 reader，
     * 再 wrap 成 hardware Bitmap 交给 [submitFrame]**）。
     * 用尺寸而不是 Surface 回调，是因为 `ImageReader` 由渲染器建、生命周期跟着 EGL 走。
     */
    @Volatile var onReaderReady: ((Int, Int) -> Unit)? = null

    /** View 要销毁了：渲染器先拆 ImageReader / EGLSurface。 */
    @Volatile var onReaderLost: (() -> Unit)? = null

    fun setEnabled(on: Boolean) {
        enabled = on
    }

    fun active(): Boolean = enabled

    fun attachedView(): View? = view?.takeIf { it.isAttachedToWindow }

    /**
     * 现在能不能往主体层画（**GL 线程调用**）。
     *
     * 两个条件缺一不可：View 还在、且它真的显示着。
     * 后者用 `isShown`（会沿父链查 visibility）—— 锁屏层被 `SpatialForegroundHider` 压成
     * INVISIBLE 的那段时间没人取帧，`ImageReader` 的 4 个槽灌满后 `dequeueBuffer` 会
     * **阻塞整个 GL 线程**（和《02》里壁纸 leash 那条同源）。
     */
    fun canDraw(): Boolean {
        val v = view ?: return false
        if (!v.isShown) return false
        return agsView != null
    }

    // ───────────────────────── 装配 / 拆卸 ─────────────────────────

    /**
     * 幂等装配（照 `RasterOverlay.ensure`）：主线程把 `SubjectView` 挂进 host 的 index 0。
     *
     * 由 `SpatialForegroundHider` 在锁屏元素显隐重算之后调用，所以锁屏视图重建 /
     * SystemUI 重启后能自己补回来。
     */
    fun ensure(host: ViewGroup) {
        if (!active()) return
        val key = RasterRenderer.currentKey() ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) attach(host, key)
        else mainHandler.post { runCatching { attach(host, key) } }
    }

    /**
     * 把系统那个景深主体从父容器**摘掉**（不能设 INVISIBLE —— 系统的 folme 动画每帧翻回来）。
     * 照 `RasterOverlay.detachSystemSubject`。
     */
    fun detachSystemSubject(host: ViewGroup): Boolean {
        systemSubject?.let {
            if (systemSubjectParent === host) return true
            systemSubject = null
            systemSubjectParent = null
        }
        if (deductedId == 0) {
            deductedId = runCatching {
                host.context.resources.getIdentifier(ID_DEDUCTED, "id", SYSTEMUI_PKG)
            }.getOrDefault(0)
        }
        if (deductedId == 0) return false
        val v = host.rootView.findViewById<View>(deductedId) ?: return false
        val parent = v.parent as? ViewGroup ?: return false
        val idx = parent.indexOfChild(v)
        systemSubjectVisibility = v.visibility
        runCatching { parent.removeView(v) }.onFailure {
            HookRuntime.log("RASTER 视频景深 摘系统主体失败：${it.javaClass.simpleName}: ${it.message}")
            return false
        }
        systemSubject = v
        systemSubjectParent = parent
        systemSubjectIndex = idx
        HookRuntime.log("RASTER 视频景深 已摘掉系统主体（index=$idx）")
        return true
    }

    private fun restoreSystemSubject() {
        val v = systemSubject ?: return
        val p = systemSubjectParent
        systemSubject = null
        systemSubjectParent = null
        if (p == null) return
        runCatching {
            if (v.parent == null) {
                p.addView(v, systemSubjectIndex.coerceIn(0, p.childCount))
                v.visibility = systemSubjectVisibility
            }
        }
        HookRuntime.log("RASTER 视频景深 系统主体已插回（index=$systemSubjectIndex）")
    }

    private fun attach(host: ViewGroup, key: String) {
        val cur = view
        if (cur != null && cur.parent === host && installedKey == key) {
            if (cur.visibility != View.VISIBLE) cur.visibility = View.VISIBLE
            return
        }
        detach()

        val v = buildAgsView(host) ?: return
        view = v
        installedKey = key
        fadeStarted = false
        v.alpha = 1f
        v.scaleX = leashScale
        v.scaleY = leashScale
        HookRuntime.log(
            "RASTER 视频景深 主体层已插入（AGSL，key=$key，host=${host.javaClass.simpleName}）",
        )
    }

    /**
     * AGSL 载体。
     *
     * 尺寸就绪后通知渲染器建 `ImageReader`；之后渲染器每帧把「视频帧 × alpha」用 GL 画进它，
     * 再 `wrapHardwareBuffer` 成 hardware Bitmap 交给 [submitFrame] ⇒ 这里只负责把 Bitmap
     * 用 `RuntimeShader` 铺满整个 View。
     */
    private fun buildAgsView(host: ViewGroup): View? {
        val sv = SubjectView(host.context)
        sv.onSizeReady = { w, h -> onReaderReady?.invoke(w, h) }
        runCatching {
            host.addView(
                sv,
                0,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }.onFailure {
            HookRuntime.log(
                "RASTER 视频景深 AGSL 插入前景层失败：${it.javaClass.simpleName}: ${it.message}",
            )
            return null
        }
        agsView = sv
        return sv
    }

    /**
     * 渲染器每产出一帧就调一次（**GL 线程**）。
     *
     * 内部切主线程再换 shader + `invalidate`，并对「已排队」去重 —— GL 一帧可能比 UI 帧快，
     * 不合并的话一次绘制会被反复重绘。
     */
    fun submitFrame(bitmap: Bitmap) {
        val sv = agsView
        if (sv == null) {
            // View 已经没了（卸链瞬间）：没人接这一帧，自己回收，否则 hardware buffer 泄漏
            runCatching { bitmap.recycle() }
            return
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            sv.submit(bitmap)
        } else {
            mainHandler.post { runCatching { sv.submit(bitmap) } }
        }
    }

    private fun detach() {
        val v = view ?: return
        view = null
        installedKey = ""
        // 先摘 View（`isShown` 立刻变 false ⇒ 渲染器下一帧就不再往上画），再让渲染器拆资源。
        runCatching { (v.parent as? ViewGroup)?.removeView(v) }
        agsView = null
        runCatching { onReaderLost?.invoke() }
    }

    /**
     * 移除 View 但**不改 [enabled]**（`SpatialForegroundHider` 的让路 / 换链分支会反复调）。
     *
     * `enabled` 是"这一组该不该有主体层"的唯一真相，只在 `RasterRenderer.startInternal`
     * 里写 —— 如果这里改它，MC 让路一次之后主体层就再也回不来了。
     */
    fun onDisabled() {
        val run = { detach(); restoreSystemSubject() }
        if (Looper.myLooper() == Looper.getMainLooper()) run()
        else mainHandler.post { runCatching { run() } }
    }

    // ───────────────────────── 状态（照 RasterOverlay 逐条同构）─────────────────────────

    /** 解锁退场：主体快速淡出。 */
    fun fadeOutOnUnlock() {
        val v = view ?: return
        if (fadeStarted) return
        fadeStarted = true
        v.animate().cancel()
        v.animate()
            .alpha(0f)
            .setDuration(UNLOCK_FADE_MS)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    /** 回锁屏 / 重新亮屏：alpha 复位到 1（幂等）。 */
    fun resetAlpha() {
        val v = view ?: return
        fadeStarted = false
        v.animate().cancel()
        v.alpha = 1f
        v.scaleX = leashScale
        v.scaleY = leashScale
    }

    /** 压暗渐变期间重录一帧（2026-12-06 / 上游 1102018），与 [RasterOverlay.refreshDim] 同口径。 */
    fun refreshDim() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { view?.invalidate() }
        } else {
            mainHandler.post { runCatching { view?.invalidate() } }
        }
    }

    fun onEnterAod() {
        val v = view ?: return
        fadeStarted = true
        v.animate().cancel()
        v.animate()
            .alpha(0f)
            .setDuration(AOD_FADE_MS)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    fun onExitAod() {
        val v = view ?: return
        fadeStarted = false
        v.animate().cancel()
        v.animate()
            .alpha(1f)
            .scaleX(leashScale)
            .scaleY(leashScale)
            .setDuration(AOD_FADE_MS)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    /** leash 缩放（AOD 的 5% 等），照 `RasterOverlay.setLeashScale`。 */
    fun setLeashScale(scale: Float) {
        if (kotlin.math.abs(scale - leashScale) < 0.001f) return
        leashScale = scale
        val apply = {
            val v = view
            if (v != null && !fadeStarted) {
                v.scaleX = leashScale
                v.scaleY = leashScale
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply()
        else mainHandler.post(apply)
    }

    /**
     * AGSL 载体：把渲染器送来的**整帧 Bitmap**（已含 alpha、预乘）铺满整个 View。
     *
     * 为什么 shader 只有两行：视频主体层没有任何过渡算法（过渡由视频本身承载），
     * 它唯一的职责是"把主体压在时钟上"。用 AGSL 而不是 `Canvas.drawBitmap` 是为了
     * 给将来留接口（要加位移/色散时不用换基础设施），当下的视觉开销等价。
     *
     * ## Bitmap 生命周期（最容易踩的坑）
     *
     * `wrapHardwareBuffer` 出来的 Bitmap 背后是 `ImageReader` 的 buffer。`onDraw` 只是把
     * 采样**记录**进 RenderNode，真正采样发生在 RenderThread 的合成阶段（下一帧）。
     * 所以**不能在 onDraw 返回后立刻 recycle** —— 保留两帧（当前 + 上一帧），
     * 每帧只 recycle 上上帧。
     */
    private class SubjectView(context: android.content.Context) : View(context) {

        /** 尺寸确定时回调一次（`ImageReader` 要按它建）。 */
        var onSizeReady: ((Int, Int) -> Unit)? = null

        private var shader: RuntimeShader? = null
        private var shaderFailed = false
        private val paint = Paint()

        private var cur: Bitmap? = null
        private var curShader: BitmapShader? = null
        private var prev: Bitmap? = null
        private var lastW = 0
        private var lastH = 0

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            // ⚠️ **pivot 必须对齐系统壁纸 leash 的中心（屏高 40%）**，和
            //    `RasterOverlay` / `SpatialOverlay` / `AliveOverlay` 三条链同一口径。
            //
            //    为什么：AOD 全屏样式下 `doWallpaperScaleAnim` 会把 leash 放大 1.05，
            //    `SpatialForegroundHider.syncLeashScale` 据此把 `leashScale` 下发成 1.05，
            //    我们用 `scaleX/Y = leashScale` **补偿**它。补偿的力臂必须是同一个 pivot，
            //    否则补偿完位置会歪。系统主体 View 的 pivotY 实测 1068 ≈ 2670 × 0.4
            //    （`ParallaxBg` 里的标注）。
            //
            //    漏设时的真机表现（2026-11-29）：pivot 差 0.1h ⇒ 偏移 `0.1h × 0.05 ≈ 13px`，
            //    方向朝上；AOD 期间主体 alpha=0 看不见，**退出 AOD 才暴露**成"主体层向上跳一下"。
            if (w > 0 && h > 0) {
                pivotX = w * 0.5f
                pivotY = h * 0.4f
            }
            if (w > 0 && h > 0 && (w != lastW || h != lastH)) {
                lastW = w
                lastH = h
                onSizeReady?.invoke(w, h)
            }
        }

        /** 换帧（主线程）。旧帧延迟两帧回收，见类注释。 */
        fun submit(b: Bitmap) {
            if (!isAttachedToWindow) {
                // 已经卸链（post 追上来的那几帧）：直接还回去，别让 buffer 池被占死
                runCatching { b.recycle() }
                return
            }
            val old = cur
            cur = b
            curShader = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            invalidate()
            val dead = prev
            prev = old
            if (dead != null && dead !== b && !dead.isRecycled) {
                runCatching { dead.recycle() }
            }
        }

        override fun onDraw(canvas: Canvas) {
            // 和 `RasterOverlay.SubjectView` 同一道闸门：解锁后通知中心的"包含下方"捕获
            // 不尊重可见性，主体留在 RenderNode 里就会被一起取走。
            if (!KeyguardContentGate.allowDraw(this)) return
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val bs = curShader ?: return
            val s = shader ?: run {
                if (shaderFailed) return
                runCatching { RuntimeShader(AGS_SHADER) }
                    .onFailure {
                        shaderFailed = true
                        HookRuntime.log(
                            "RASTER 视频景深 AGSL 编译失败：${it.javaClass.simpleName}: ${it.message}",
                        )
                    }
                    .getOrNull()
                    ?.also { shader = it }
                    ?: return
            }
            runCatching {
                s.setInputShader("uContent", bs)
                // Bitmap 与 View 同尺寸（全分辨率方案）⇒ 1:1。
                // 将来上降采样时改成 `bmp.width / w`，其它不用动。
                s.setFloatUniform("uScale", 1f, 1f)
                paint.shader = s
                canvas.drawRect(0f, 0f, w, h, paint)
            }.onFailure {
                HookRuntime.log(
                    "RASTER 视频景深 AGSL 绘制失败：${it.javaClass.simpleName}: ${it.message}",
                )
            }
        }
    }

    /**
     * AGSL 片段着色器：**唯一职责**是把 Bitmap 铺满。
     *
     * `uContent` 是预乘的（渲染器那边 `glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)` 输出），
     * 所以这里直接 `eval` 返回，不做任何反预乘 / alpha 运算。
     */
    private const val AGS_SHADER = """
        uniform shader uContent;
        uniform float2 uScale;
        half4 main(float2 fragCoord) {
            return uContent.eval(fragCoord * uScale);
        }
    """
}
