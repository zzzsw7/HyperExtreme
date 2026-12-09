package com.frederic22.hyperextreme.hook

import android.os.Handler
import android.os.Looper
import android.view.View
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Method

/**
 * **AOD 壁纸模糊**（2026-12-06 / 上游 1102014~1102016，改写自 miwallpaper `magicType` 那条失败路线）。
 *
 * ## 为什么不用 miwallpaper 侧换 magicType（1102008~1102013）
 *
 * 那条路把 `SystemSettingUtils#i(scene=2)` 的返回值换掉、再往 GL 线程 post
 * `onSurfaceCreated()` 触发 program 重建。真机反复证明**做不到每次稳定**：
 * `getAnimatorProgram` 只在 `onSurfaceCreated` 里构建，运行时重建的 GL 上下文 / 纹理
 * 时机完全不可控（锁屏残留模糊、AOD 不模糊、双向切换各修好一头又坏另一头）。
 *
 * ## 现在的做法（1102014 定案）
 *
 * 走 **SystemUI 窗口级背后模糊**：hook `MiuiDozeService#onDreamingStarted / onStopped`，
 * 在 AOD 进出时给 `NotificationShadeWindowView`（AodView 的宿主窗口）下
 * `BlurUtils#applyBlur(ViewRootImpl, radius)`。模糊由系统合成器完成，**不依赖 GL 时序** ⇒ 稳定。
 *
 * 过渡：1102015 三档（33% / 66% / 100%，每档 80ms）→ 1102016 改成
 * `STEP_COUNT = 5`、`STEP_MS = 40`（总跨度仍是 160ms = 4×40，只是更细）。
 *
 * ⚠️ **Alive 壁纸激活时让路**（`debug.hyperextreme.alive_active == 1`）：Alive 自己就是
 * 壁纸层，再叠一层窗口模糊会糊成一片（1102015 追加）。退出时仍清零，防残留。
 *
 * ⚠️ 依赖开发者选项「允许窗口级模糊」（`supportsBlursOnWindows()`）。上游在 1102015
 * 已去掉这个早退（用户实测「关掉开发者选项也能用」），这里照做：不再判它。
 */
internal object AodBlur {

    private const val TAG = "AOD_BLUR"

    /** 开关（界面「系统界面」页「进入AOD时开启效果」，默认关）。 */
    const val PROP_ENABLED = "debug.hyperextreme.aod_blur"

    private const val CLS_DOZE_SERVICE = "com.android.keyguard.doze.MiuiDozeService"
    private const val CLS_BLUR_UTILS = "com.android.systemui.statusbar.BlurUtils"
    private const val CLS_DEPENDENCY = "com.android.systemui.Dependency"
    private const val CLS_SHADE_VIEW = "com.android.systemui.shade.NotificationShadeWindowView"

    /** 阶梯参数（1102016：5 档 × 40ms，总 160ms）。 */
    private const val STEP_COUNT = 5
    private const val STEP_MS = 40L

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var shadeView: WeakReference<View>? = null
    @Volatile private var blurUtils: Any? = null
    private var mApplyBlur: Method? = null
    private var mApplyBlurLong: Method? = null
    private var mBlurRadius: Int = 0
    private var stepSeq = 0

    fun isEnabled(): Boolean =
        runCatching { HookRuntime.systemProperty(PROP_ENABLED).trim() == "1" }.getOrDefault(false)

    /** 由 [HookEntry] 的通用 `View#onAttachedToWindow` 喂进来（按类名认人，不依赖 id / 布局）。 */
    fun noteView(view: View) {
        if (!view.javaClass.name.endsWith("NotificationShadeWindowView")) return
        shadeView = WeakReference(view)
        if (blurUtils == null) mainHandler.post { runCatching { resolveBlurUtils(view) } }
    }

    fun install(module: XposedModule, loader: ClassLoader): Boolean {
        val cls = runCatching { Class.forName(CLS_DOZE_SERVICE, false, loader) }.getOrNull()
        if (cls == null) {
            HookRuntime.log("$TAG 未找到 $CLS_DOZE_SERVICE（跳过）")
            return false
        }
        var count = 0
        listOf("onDreamingStarted" to true, "onStopped" to false).forEach { (name, enter) ->
            cls.declaredMethods
                .filter { it.name == name && it.parameterCount <= 1 }
                .forEach { m ->
                    runCatching {
                        m.isAccessible = true
                        module.hook(m).intercept(object : XposedInterface.Hooker {
                            override fun intercept(chain: XposedInterface.Chain): Any? {
                                val r = chain.proceed()
                                runCatching { onDreaming(enter) }
                                return r
                            }
                        })
                        count++
                    }.onFailure {
                        HookRuntime.log("$TAG 挂 $name 失败：${it.javaClass.simpleName}: ${it.message}")
                    }
                }
        }
        if (count > 0) HookRuntime.log("$TAG 已挂 $count 个 doze hook（$CLS_DOZE_SERVICE）")
        return count > 0
    }

    private fun onDreaming(enter: Boolean) {
        if (!isEnabled()) {
            // 开关关着时也要保证不残留：进 AOD 的清零放在退出那次做（见下）。
            if (!enter) applySteps(false)
            return
        }
        applySteps(enter)
    }

    /** 阶梯过渡：进入 0 → 100%，退出反向；每档一次事务。 */
    private fun applySteps(enter: Boolean) {
        val v = shadeView?.get() ?: return
        val seq = ++stepSeq
        val target = if (enter) blurRadius(v) else 0
        // Alive 自己是壁纸层，叠窗口模糊会糊成一片（1102015）。
        val alive = runCatching {
            HookRuntime.systemProperty("debug.hyperextreme.alive_active").trim() == "1"
        }.getOrDefault(false)
        val realTarget = if (alive) 0 else target

        for (i in 1..STEP_COUNT) {
            val r = if (enter) realTarget * i / STEP_COUNT else realTarget * (STEP_COUNT - i) / STEP_COUNT
            mainHandler.postDelayed({
                if (seq != stepSeq) return@postDelayed
                runCatching { applyBlur(v, r) }
            }, STEP_MS * i)
        }
        HookRuntime.log(
            "$TAG ${if (enter) "进入" else "退出"} AOD：目标半径=$realTarget" +
                (if (alive) "（Alive 激活 ⇒ 让路，只清零）" else "") +
                "，$STEP_COUNT 档 / ${STEP_MS}ms",
        )
    }

    private fun applyBlur(view: View, radius: Int) {
        val utils = blurUtils ?: return
        // `ViewRootImpl` 不在 SDK stub 里（hidden 类，编译期不可见），所以整条链只按类型名匹配、用 Any 传递。
        val root = runCatching {
            View::class.java.getMethod("getViewRootImpl").invoke(view)
        }.getOrNull() ?: return
        val m = mApplyBlur ?: mApplyBlurLong ?: return
        if (m === mApplyBlurLong) {
            m.invoke(utils, root, radius, 0L)
        } else {
            m.invoke(utils, root, radius)
        }
    }

    private fun blurRadius(view: View): Int {
        if (mBlurRadius > 0) return mBlurRadius
        val r = runCatching {
            val res = view.context.resources
            val id = res.getIdentifier("max_blur_radius", "dimen", "com.android.systemui")
            if (id != 0) res.getDimensionPixelSize(id) else 0
        }.getOrDefault(0)
        mBlurRadius = if (r > 0) r else 63
        return mBlurRadius
    }

    /**
     * 拿 `BlurUtils` 实例：它不是单例，SystemUI 里靠 `Dependency.get(...)` 注入。
     * 拿不到就保持 null —— [applyBlur] 直接早退，不会崩、也不会半途改状态。
     */
    private fun resolveBlurUtils(view: View): Boolean {
        if (blurUtils != null) return true
        val loader = view.context.classLoader
        val cls = runCatching { Class.forName(CLS_BLUR_UTILS, false, loader) }.getOrNull() ?: return false
        val inst = runCatching {
            val dep = Class.forName(CLS_DEPENDENCY, false, loader)
            dep.getMethod("get", Class::class.java).invoke(null, cls)
        }.getOrNull() ?: runCatching {
            // 旧一点的写法：Dependency.sDependency.get(Class)
            val dep = Class.forName(CLS_DEPENDENCY, false, loader)
            val f = dep.getDeclaredField("sDependency").apply { isAccessible = true }
            val map = f.get(null) as? Map<*, *>
            map?.get(cls)
        }.getOrNull()

        if (inst == null) {
            HookRuntime.log("$TAG 拿不到 BlurUtils 实例（Dependency.get 失败）—— 开关将不生效")
            return false
        }
        blurUtils = inst
        runCatching {
            cls.declaredMethods.firstOrNull {
                it.name == "applyBlur" && it.parameterCount == 2 &&
                    it.parameterTypes[0].name == "android.view.ViewRootImpl" &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType
            }?.apply { isAccessible = true }?.let { mApplyBlur = it }
            cls.declaredMethods.firstOrNull {
                it.name == "applyBlur" && it.parameterCount == 3 &&
                    it.parameterTypes[0].name == "android.view.ViewRootImpl" &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType
            }?.apply { isAccessible = true }?.let { mApplyBlurLong = it }
        }
        HookRuntime.log(
            "$TAG 拿到 BlurUtils（${inst.javaClass.simpleName}），" +
                "applyBlur2=${mApplyBlur != null} applyBlur3=${mApplyBlurLong != null}",
        )
        return mApplyBlur != null || mApplyBlurLong != null
    }
}
