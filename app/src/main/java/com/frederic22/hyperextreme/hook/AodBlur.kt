package com.frederic22.hyperextreme.hook

import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.SurfaceControl
import android.view.View
import com.frederic22.hyperextreme.data.AliveFlag
import com.frederic22.hyperextreme.data.AliveDesktopBlur
import com.frederic22.hyperextreme.data.AodEffectFlag
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.util.concurrent.Executor

/**
 * **「AOD 壁纸模糊」**（2026-12-06 用户要求，跑在 **`com.android.systemui`** 进程）。
 *
 * ## 为什么从 miwallpaper 换到这里
 *
 * 之前试过在 aod / miwallpaper 侧换 `magicType`（换壁纸效果）：miwallpaper 的
 * `AnimatorProgram` 只在 `onSurfaceCreated` 时构建，系统没有「运行时换效果」的入口 ——
 * AOD→锁屏 的恢复需要我们自己重建 program，而 GL 上下文与异步纹理加载的时机不可控，
 * 实测**无法做到每次都对**。改用 **SystemUI 窗口级背后模糊**：由系统合成器完成，
 * 稳定且不依赖任何渲染时序。
 *
 * ## 机制
 *
 * `com.android.systemui.statusbar.BlurUtils`：
 *
 * ```java
 * void applyBlur(ViewRootImpl viewRootImpl, int radius)   // 窗口级背后模糊
 * float blurRadiusOfRatio(float ratio)                    // ratio → px
 * boolean supportsBlursOnWindows()                        // 跨窗口模糊是否可用
 * ```
 *
 * AOD 时给 `NotificationShadeWindowView` 的 `ViewRootImpl` 下 `applyBlur(max)`
 * （`AodView` 就在这个窗口里 —— `CentralSurfacesImpl:2336`
 * `rootView.findViewById(R.id.aod_root_view)`），退出时 `applyBlur(0)`。
 *
 * **为什么「模块壁纸层也能参与」**：窗口模糊糊的是该窗口**下面已经合成好的全部内容**，
 * 不区分是系统壁纸还是我们的空间 / 光栅 / Alive 层；而 `AliveAodHost` 做的是把
 * `AODView` 背景置透明（不额外挂层）⇒ 我们的壁纸就在窗口下方，会被一起糊。
 *
 * ## 前提（2026-12-07 更正）
 *
 * **不需要任何前提**：早期以为 `supportsBlursOnWindows()` 依赖开发者选项
 * 「允许窗口级模糊」（`Settings.Global.ALLOW_WINDOW_BLUR`），实测**关掉照样生效**
 * ⇒ 代码里不再调用它、也不据此早退，直接下发 `applyBlur`。
 * 窗口级背后模糊由系统合成器完成，糊的是该窗口**下面已合成好的全部内容**
 * （含空间 / 光栅 / Alive 的 `he-*` 层）。
 *
 * ## 状态与开关
 *
 * * AOD 启停：`MiuiDozeService#onDreamingStarted` / `onDreamingStopped`；
 * * 开关：属性 [AodEffectFlag.PROP]（`"1"` = 开），每次启停现读。
 */
internal object AodBlur {

    private const val CLS_BLUR = "com.android.systemui.statusbar.BlurUtils"
    private const val CLS_WINDOW = "com.android.systemui.shade.NotificationShadeWindowView"
    private const val CLS_DOZE = "com.android.keyguard.doze.MiuiDozeService"
    private const val CLS_VIEW_ROOT = "android.view.ViewRootImpl"

    @Volatile
    private var blurUtils: Any? = null

    @Volatile
    private var windowView: WeakReference<View>? = null

    /** 上次下发的半径，避免重复事务。 */
    @Volatile
    private var lastRadius = -1

    // 覆盖 160ms 的壁纸模糊渐变及其后的合成帧。
    private const val PASS_BLUR_REFRESH_MS = 280
    private class PassBlurRefresh(val surface: SurfaceControl) {
        var queued = false
    }

    private val applyingRefresh = ThreadLocal<PassBlurRefresh>()
    @Volatile private var activeRefresh: PassBlurRefresh? = null
    private var passBlurRefreshInstalled = false

    fun install(module: XposedModule, loader: ClassLoader): Boolean = try {
        val blurCls = Class.forName(CLS_BLUR, false, loader)
        val rootCls = Class.forName(CLS_VIEW_ROOT, false, loader)
        passBlurRefreshInstalled = installPassBlurRefresh(module)

        // 1) BlurUtils 实例（SystemUI 的 @Singleton，构造时抓一次）
        blurCls.declaredConstructors.firstOrNull()?.let { ctor ->
            module.hook(ctor).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    blurUtils = chain.getThisObject()
                    return result
                }
            })
        }

        // 2) NotificationShadeWindowView（AodView 的宿主窗口）
        val winCls = Class.forName(CLS_WINDOW, false, loader)
        winCls.declaredConstructors.firstOrNull { it.parameterCount >= 1 }?.let { ctor ->
            module.hook(ctor).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    windowView = WeakReference(chain.getThisObject() as View)
                    return result
                }
            })
        }

        // 3) AOD 启停
        val dozeCls = Class.forName(CLS_DOZE, false, loader)
        val started = dozeCls.declaredMethods.firstOrNull { it.name == "onDreamingStarted" }
        val stopped = dozeCls.declaredMethods.firstOrNull { it.name == "onDreamingStopped" }
        val aodStarted = runCatching {
            dozeCls.getDeclaredField("mAodStarted").apply { isAccessible = true }
        }.getOrNull()

        started?.let { m ->
            module.hook(m).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val service = chain.getThisObject()
                    val wasStarted = runCatching { aodStarted?.getBoolean(service) }.getOrNull()
                    val result = chain.proceed()
                    val entered = wasStarted == false &&
                        runCatching { aodStarted?.getBoolean(service) }.getOrNull() == true
                    apply(true, "onDreamingStarted", entered)
                    return result
                }
            })
        }
        stopped?.let { m ->
            module.hook(m).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    activeRefresh = null
                    val result = chain.proceed()
                    apply(false, "onDreamingStopped")
                    return result
                }
            })
        }

        HookRuntime.log(
            "AOD_BLUR 已挂 SystemUI：$CLS_DOZE#onDreamingStarted/Stopped → " +
                "$CLS_BLUR#applyBlur($CLS_WINDOW)" +
                "（started=${started != null}，stopped=${stopped != null}）",
        )
        started != null || stopped != null
    } catch (t: Throwable) {
        HookRuntime.log("AOD_BLUR 安装失败：$t")
        false
    }

    /**
     * BlurUtils 在调用内构造 RenderThread 事务，之后才随绘制帧合并提交。
     * 将刷新请求加入本轮第一个实际写入非零模糊半径的事务。
     */
    private fun installPassBlurRefresh(module: XposedModule): Boolean = runCatching {
        val txClass = SurfaceControl.Transaction::class.java
        val force = txClass.getMethod("setForceRefresh", SurfaceControl::class.java, Int::class.javaPrimitiveType)
        val radiusSetter = txClass.getMethod(
            "setBackgroundBlurRadius", SurfaceControl::class.java, Int::class.javaPrimitiveType,
        )
        module.hook(radiusSetter).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                val request = applyingRefresh.get()?.takeIf { it === activeRefresh && !it.queued } ?: return result
                val target = chain.getArg(0) as? SurfaceControl ?: return result
                val radius = chain.getArg(1) as? Int ?: return result
                if (target !== request.surface || radius <= 0 || !target.isValid) return result
                runCatching {
                    val tx = chain.getThisObject() as SurfaceControl.Transaction
                    force.invoke(tx, target, PASS_BLUR_REFRESH_MS)
                    request.queued = true
                    tx.addTransactionCommittedListener(Executor { mainHandler.post(it) }) {
                        HookRuntime.log("AOD_BLUR 柔光刷新事务已提交 target=$target radius=$radius ${PASS_BLUR_REFRESH_MS}ms")
                    }
                }.onFailure { HookRuntime.log("AOD_BLUR 柔光刷新请求失败：$it") }
                return result
            }
        })
        HookRuntime.log("AOD_BLUR 已挂全屏 AOD 柔光强制刷新")
        true
    }.onFailure { HookRuntime.log("AOD_BLUR 柔光刷新接口不可用：$it") }.getOrDefault(false)

    /**
     * 过渡档数与每档间隔（2026-12-06 用户要求：**5 档、总时长保持 160ms 不变**）。
     *
     * 总跨度 = (STEP_COUNT - 1) × STEP_MS = 4 × 40 = 160ms（原 3 档 × 80ms 也是 160ms）。
     */
    private const val STEP_COUNT = 5
    private const val STEP_MS = 40L

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    fun maxRadiusPx(): Int = runCatching {
        val blur = blurUtils ?: return AliveDesktopBlur.DEFAULT_RADIUS_PX
        (blur.javaClass.getField("maxBlurRadius").get(blur) as Number).toInt()
            .takeIf { it > 0 } ?: AliveDesktopBlur.DEFAULT_RADIUS_PX
    }.getOrDefault(AliveDesktopBlur.DEFAULT_RADIUS_PX)

    /**
     * AOD 进出时下发窗口模糊，**分 [STEP_COUNT] 档过渡**（进入 20/40/60/80/100%，退出反向）。
     *
     * * 开关关闭 ⇒ 不进入；
     * * **Alive 壁纸激活 ⇒ 不模糊**（用户 2026-12-06 要求：Alive 的层在窗口之下也会被糊，
     *   但 Alive 本身已有 AOD 表现，这里主动让路；退出时仍然清零，避免残留）。
     */
    private fun apply(on: Boolean, where: String, entered: Boolean = false) {
        val enabled = HookRuntime.systemProperty(AodEffectFlag.PROP).trim() == "1"
        if (on && !enabled) return
        if (on && isAliveActive()) {
            HookRuntime.log("AOD_BLUR $where：Alive 壁纸激活，跳过模糊")
            return
        }

        val bu = blurUtils ?: run {
            HookRuntime.log("AOD_BLUR $where：BlurUtils 尚未就绪")
            return
        }
        val view = windowView?.get() ?: run {
            HookRuntime.log("AOD_BLUR $where：窗口尚未就绪")
            return
        }
        val root = runCatching {
            View::class.java.getMethod("getViewRootImpl").invoke(view)
        }.getOrNull() ?: run {
            HookRuntime.log("AOD_BLUR $where：ViewRootImpl 为空")
            return
        }

        if (on && entered && passBlurRefreshInstalled) {
            activeRefresh = runCatching {
                if (Settings.Secure.getInt(view.context.contentResolver, "full_screen_aod_on", 0) != 1) {
                    return@runCatching null
                }
                val target = root.javaClass.getMethod("getSurfaceControl").invoke(root) as? SurfaceControl
                target?.takeIf { it.isValid }?.let(::PassBlurRefresh)
            }.getOrNull()
        }
        val refresh = if (on) activeRefresh else null
        val max = maxRadiusPx()

        // 进入：20% → 40% → 60% → 80% → 100%；退出反向到 0
        val sequence = if (on) {
            (1..STEP_COUNT).map { max * it / STEP_COUNT }
        } else {
            (STEP_COUNT - 1 downTo 0).map { max * it / STEP_COUNT }
        }

        sequence.forEachIndexed { index, radius ->
            mainHandler.postDelayed({
                runCatching {
                    val request = refresh?.takeIf { it === activeRefresh && !it.queued && radius > 0 }
                    if (radius == lastRadius && request == null) return@postDelayed
                    val rootCls = Class.forName(CLS_VIEW_ROOT)
                    val applyBlur = bu.javaClass.getMethod("applyBlur", rootCls, Int::class.javaPrimitiveType)
                    if (request != null) applyingRefresh.set(request)
                    try {
                        applyBlur.invoke(bu, root, radius)
                    } finally {
                        if (request != null) applyingRefresh.remove()
                    }
                    lastRadius = radius
                    HookRuntime.log("AOD_BLUR $where：applyBlur($radius)（第 ${index + 1}/${STEP_COUNT} 档）")
                }.onFailure { HookRuntime.log("AOD_BLUR $where：applyBlur 失败 $it") }
            }, index * STEP_MS)
        }
    }

    /** Alive 壁纸是否激活（`debug.hyperextreme.alive_active == 1`）。 */
    private fun isAliveActive(): Boolean =
        HookRuntime.systemProperty(AliveFlag.PROP_ACTIVE).trim() == "1"
}
