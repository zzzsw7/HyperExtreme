package com.frederic22.hyperextreme.hook

import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import com.frederic22.hyperextreme.data.AliveFlag
import com.frederic22.hyperextreme.data.AliveDesktopBlur
import com.frederic22.hyperextreme.data.AodEffectFlag
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference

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
    private val blurGeneration = java.util.concurrent.atomic.AtomicLong()

    fun install(module: XposedModule, loader: ClassLoader): Boolean = try {
        val blurCls = Class.forName(CLS_BLUR, false, loader)
        val rootCls = Class.forName(CLS_VIEW_ROOT, false, loader)
        installTipVisibilityFix(module, rootCls)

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
        started?.let { m ->
            module.hook(m).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    apply(true, "onDreamingStarted")
                    return result
                }
            })
        }
        stopped?.let { m ->
            module.hook(m).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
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

    // gxzw_anim 可能早于 onDreamingStarted 挂载。框架在 attach 时无条件传 true，
    // 而提示容器在没有 ViewRoot 的阶段就可能已设为 GONE。
    private fun installTipVisibilityFix(module: XposedModule, root: Class<*>) {
        runCatching {
            val update = root.getDeclaredMethod(
                "updateTextureState", View::class.java, Boolean::class.javaPrimitiveType,
            )
            module.hook(update).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val view = chain.getArg(0) as? View ?: return chain.proceed()
                    if (chain.getArg(1) != true || view.visibility == View.VISIBLE || view.id <= 0) {
                        return chain.proceed()
                    }
                    val correct = runCatching {
                        view.resources.getResourceEntryName(view.id) == "gxzw_tip_container" &&
                            !isAliveActive() && HookRuntime.systemProperty(AodEffectFlag.PROP).trim() == "1" &&
                            Settings.Secure.getInt(view.context.contentResolver, "full_screen_aod_on", 0) == 1
                    }.getOrDefault(false)
                    if (!correct) return chain.proceed()
                    return chain.proceed(arrayOf<Any?>(view, false))
                }
            })
            HookRuntime.log("AOD_BLUR 已挂隐藏 gxzw_tip_container 的 PassBlur 可见性修正")
        }.onFailure { HookRuntime.log("AOD_BLUR 提示容器可见性修正挂载失败 $it") }
    }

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
    private fun apply(on: Boolean, where: String) {
        val enabled = HookRuntime.systemProperty(AodEffectFlag.PROP).trim() == "1"
        val generation = blurGeneration.incrementAndGet()
        val alive = isAliveActive()
        if (on && !enabled) return
        if (on && alive) {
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

        val max = maxRadiusPx()

        // 进入：20% → 40% → 60% → 80% → 100%；退出反向到 0
        // Alive 入场没有加窗口模糊，退出不能从 80% 开始补一轮。
        // 快速唤醒也只从本轮实际下发的半径往下走。
        val sequence = when {
            on -> (1..STEP_COUNT).map { max * it / STEP_COUNT }
            lastRadius <= 0 -> return
            alive -> listOf(0)
            else -> (STEP_COUNT - 1 downTo 0).map { max * it / STEP_COUNT }.filter { it < lastRadius }
        }

        sequence.forEachIndexed { index, radius ->
            mainHandler.postDelayed({
                if (generation != blurGeneration.get()) return@postDelayed
                runCatching {
                    if (radius == lastRadius) return@postDelayed
                    val rootCls = Class.forName(CLS_VIEW_ROOT)
                    val applyBlur = bu.javaClass.getMethod("applyBlur", rootCls, Int::class.javaPrimitiveType)
                    applyBlur.invoke(bu, root, radius)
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
