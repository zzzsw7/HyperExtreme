package com.frederic22.hyperextreme.hook

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import com.frederic22.hyperextreme.data.LogoFlag
import com.frederic22.hyperextreme.data.LogoStore
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method

/**
 * 「LOGO 调整」的两条 hook（2026-12-02）。
 *
 * ## 两个页面、两套做法（不是偷懒，是结构就不一样）
 *
 * | 页面 | 消费方式 | 我们要做的 |
 * | --- | --- | --- |
 * | `com.android.updater` | `ImageView.setImageResource(R.drawable.v15_xiaomi_logo)`（`P0` / `R0` 三处） | 只换图，**不动任何尺寸**（那边是 `wrap_content`） |
 * | `com.android.settings` | `MiuiVersionCard#setLogoBlur()` 里 `setBackgroundResource(xiaomi_os_logo*)` | 换图 **+ 改 4 个 LayoutParams**（那边是写死 dp + `FIT_CENTER`） |
 *
 * ## 为什么设置页必须改尺寸
 *
 * `miui_version_card.xml` 里那个 `ImageView` 是 `layout_width=280dp / layout_height=40dp /
 * scaleType=FIT_CENTER`。只换图不改尺寸 ⇒ 图被塞进 7:1 的扁框，按高度缩成 40dp，几乎看不见。
 * 这也是 RRO 方案（`QYaoyu.Settings.overlay`）要同时覆盖 5 个 dimen 的原因。
 *
 * ⚠️ dimen 在 layout 里是 `@dimen` 引用，**在 native `AssetManager.applyStyle` 阶段就被解析成
 * `TYPE_DIMENSION`**，`TypedArray.getDimensionPixelSize` 直接拿裸值 ⇒ hook `Resources.getDimension`
 * 那条路对 layout 无效。只能 inflate 之后改 `layoutParams`。
 *
 * ## 图片怎么来
 *
 * 两个进程都读不到模块私有目录，统一走 [com.frederic22.hyperextreme.data.MaskProvider]
 * 的 `content://…/logo/<which>` 拿 fd。
 */
internal object LogoHook {

    private const val UPDATER_PACKAGE = "com.android.updater"
    private const val SETTINGS_PACKAGE = "com.android.settings"

    /** 更新页里那个 logo 的资源名（`P0.java` / `R0.java` 三处都用它）。 */
    private const val UPDATER_LOGO_NAME = "v15_xiaomi_logo"

    /** 设置页 `MiuiVersionCard` 里那个 ImageView 的字段名（反编译确认未被 R8 改名）。 */
    private const val FIELD_ICON = "mIconImageView"
    private const val FIELD_ROOT = "mRootView"
    private const val FIELD_BUTTON = "mUpdateText"

    private fun log(msg: String) = HookRuntime.log("LOGO $msg")

    // ───────────────────────────── 系统更新页 ─────────────────────────────

    fun installUpdater(module: XposedModule, loader: ClassLoader): Boolean {
        HookRuntime.noteHostLoader(loader)
        // ⚠️ `onPackageReady` 时 Application 还没创建 ⇒ 这里**不能**解析资源 id。
        // 留到第一次 `getDrawable` 时懒解析（那时 Context 一定有）。
        val resourcesCls = android.content.res.Resources::class.java
        val themeCls = android.content.res.Resources.Theme::class.java
        val ok = runCatching {
            var hooked = false
            // 两个重载都挂：`getDrawable(int)` 在部分实现里并不转发到带 Theme 的那个。
            for (method in listOf(
                resourcesCls.getMethod("getDrawable", Int::class.javaPrimitiveType),
                resourcesCls.getMethod("getDrawable", Int::class.javaPrimitiveType, themeCls),
            )) {
                method.isAccessible = true
                module.hook(method).intercept(resourceInterceptor)
                hooked = true
            }
            // 第三层：`getDrawableForDensity` —— `getDrawable` 内部会转发到这里，但有些 caller
            // 直接调它（`ResourcesCompat` 在部分版本上就是），只挂 getDrawable 会漏。
            for (method in listOf(
                resourcesCls.getMethod(
                    "getDrawableForDensity",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                ),
                resourcesCls.getMethod(
                    "getDrawableForDensity",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    themeCls,
                ),
            )) {
                method.isAccessible = true
                module.hook(method).intercept(resourceInterceptor)
                hooked = true
            }
            // 第四层（最后兜底）：`ImageView#setImageResource`。
            // 2026-12-02 真机：前三层都挂上了、`getDrawable` 也确实被调用（首次 id=0x7f0800f9），
            // 但**目标 id 一次都没进来** ⇒ 那个 logo 不是从 Resources 走的。
            // 直接在 View 层兜住：命中就把 drawable 换掉并跳过原方法。
            val setImageResource =
                ImageView::class.java.getMethod("setImageResource", Int::class.javaPrimitiveType)
            module.hook(setImageResource).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val id = chain.getArgs().firstOrNull { it is Int } as? Int
                    if (id != null && id == updaterLogoId()) {
                        if (viewHookedOnce.compareAndSet(false, true)) {
                            log("更新页：setImageResource 命中目标 id=0x${id.toString(16)}")
                        }
                        val d = replaceUpdaterLogo()
                        if (d != null) {
                            (chain.thisObject as? ImageView)?.setImageDrawable(d)
                            return null
                        }
                    }
                    return chain.proceed()
                }
            })
            // 第五层（**真正命中的那层**）：更新页的 logo 是 layout 里直接 `android:src` 的
            // （`head_title_iv`，2026-12-02 从 `dumpsys activity top` 的 View 树实证：
            //  171,122-1030,244 ⇒ 859px 宽，正是 `v15_xiaomi_logo` 的 viewport）。
            // inflate 时由 native `AssetManager` 解析 ⇒ **既不走 `Resources#getDrawable`、
            // 也没有 `setImageResource`**，前面四层全部落空。只能按 View id 认人。
            val onAttached = View::class.java.getDeclaredMethod("onAttachedToWindow").apply {
                isAccessible = true
            }
            module.hook(onAttached).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    runCatching {
                        val view = chain.thisObject as? ImageView ?: return@runCatching
                        if (view.id != updaterHeadId()) return@runCatching
                        if (headHookedOnce.compareAndSet(false, true)) {
                            log("更新页：head_title_iv 命中（onAttachedToWindow）")
                        }
                        replaceUpdaterLogo()?.let { view.setImageDrawable(it) }
                    }
                    return result
                }
            })
            hooked = true
            hooked
        }.getOrElse {
            log("更新页 hook 失败：${it.javaClass.simpleName}: ${it.message}")
            false
        }
        if (ok) {
            log("更新页：已挂 getDrawable / getDrawableForDensity / setImageResource / onAttachedToWindow")
        }
        return ok
    }

    @Volatile
    private var updaterLogoId = 0

    /** 兜底 id：HyperOS 2（`V816`）实测值，只在 `getIdentifier` 拿不到时用（见下）。 */
    private const val UPDATER_LOGO_ID_V816 = 0x7f0804d7

    /** 更新页那个 logo `ImageView` 的 id 名（layout 里直接 `android:src` 设的，见 installUpdater）。 */
    private const val UPDATER_HEAD_ID_NAME = "head_title_iv"

    /** `head_title_iv` 的 V816 兜底 id（`dumpsys activity top` 实测）。 */
    private const val UPDATER_HEAD_ID_V816 = 0x7f0a01a4

    private val headHookedOnce = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile
    private var updaterHeadId = -1

    /**
     * 更新页 logo 视图的 id（懒解析 + V816 兜底）。
     *
     * `-1` = 还没解析过；`0` = 解析不到（不认人，交给 Resources 那几层）。
     */
    private fun updaterHeadId(): Int {
        val cached = updaterHeadId
        if (cached != -1) return cached
        val resolved = runCatching {
            val ctx = HookRuntime.appContext() ?: return@runCatching 0
            ctx.resources.getIdentifier(UPDATER_HEAD_ID_NAME, "id", UPDATER_PACKAGE)
        }.getOrDefault(0)
        val id = if (resolved != 0) {
            resolved
        } else if (HookRuntime.systemProperty("ro.miui.ui.version.name").trim() == "V816") {
            UPDATER_HEAD_ID_V816
        } else {
            0
        }
        updaterHeadId = id
        if (id != 0) {
            log("更新页：目标视图 id=0x${id.toString(16)}（${if (resolved != 0) "getIdentifier" else "V816 兜底"}）")
        }
        return id
    }

    /**
     * 懒解析一次（资源 id 跨版本会变，不能硬编码为主路径）。
     *
     * `getIdentifier` 需要 `appContext()`；`getDrawable` 有可能在 Application 建好之前
     * 就被调用（那时拿不到 Context）⇒ 这条链会永远命中不了。所以再加一层**版本锁定的兜底**：
     * 版本是 `V816` 时用实测 id，其它版本一律返回 0（宁可不动，也不要误替换别的资源）。
     */
    private fun updaterLogoId(): Int {
        val cached = updaterLogoId
        if (cached != 0) return cached
        val resolved = runCatching {
            val ctx = HookRuntime.appContext() ?: return@runCatching 0
            ctx.resources.getIdentifier(UPDATER_LOGO_NAME, "drawable", UPDATER_PACKAGE)
        }.getOrDefault(0)
        val id = when {
            resolved != 0 -> resolved
            HookRuntime.systemProperty("ro.miui.ui.version.name").trim() == "V816" ->
                UPDATER_LOGO_ID_V816
            else -> 0
        }
        if (id != 0) {
            updaterLogoId = id
            log(
                "更新页：目标 id=0x${id.toString(16)}（" +
                    if (resolved != 0) "getIdentifier）" else "V816 兜底常量）",
            )
        }
        return id
    }

    /**
     * 读属性 + 读图，返回替换用的 Drawable；任何一步不满足就返回 null（走原逻辑）。
     *
     * 每一档失败**只打一次日志** —— `getDrawable` 是高频调用，全量打会把 LSPosed 日志刷爆，
     * 但一次也够定位"卡在哪一步"（2026-12-02：更新页首测无效果，就是靠这个分出来的）。
     */
    private fun replaceUpdaterLogo(): Drawable? = runCatching {
        if (HookRuntime.systemProperty(LogoFlag.PROP_UPDATER).trim() != "1") {
            if (updaterMissOnce.compareAndSet(false, true)) log("更新页：属性未开 ⇒ 不替换")
            return@runCatching null
        }
        val ctx = HookRuntime.appContext()
        if (ctx == null) {
            if (updaterMissOnce.compareAndSet(false, true)) log("更新页：appContext 为空 ⇒ 不替换")
            return@runCatching null
        }
        val bmp = decodeForTheme(ctx, LogoStore.UPDATER)
        if (bmp == null) {
            if (updaterMissOnce.compareAndSet(false, true)) {
                log("更新页：读图失败（provider 或文件缺失）⇒ 不替换")
            }
            return@runCatching null
        }
        // 900px @ 480dpi ⇒ 固有尺寸 300dp，与设置页默认宽度对齐。
        bmp.density = 480
        if (updaterHitOnce.compareAndSet(false, true)) {
            log("更新页：已替换 logo（${bmp.width}×${bmp.height}）")
        }
        BitmapDrawable(ctx.resources, bmp).apply { setTargetDensity(480) }
    }.getOrElse {
        if (updaterMissOnce.compareAndSet(false, true)) {
            log("更新页：替换异常 ${it.javaClass.simpleName}: ${it.message}")
        }
        null
    }

    private val updaterMissOnce = java.util.concurrent.atomic.AtomicBoolean(false)
    private val updaterHitOnce = java.util.concurrent.atomic.AtomicBoolean(false)
    private val updaterCallOnce = java.util.concurrent.atomic.AtomicBoolean(false)
    private val viewHookedOnce = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * `Resources` 三个查询入口共用的拦截体（`getDrawable` ×2 + `getDrawableForDensity` ×2）。
     *
     * 取参用「第一个 Int」而不是固定下标：不同重载的第二个参数是 `density` / `Theme`，
     * 但第一个永远是资源 id。
     */
    private val resourceInterceptor = object : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val id = chain.getArgs().firstOrNull { it is Int } as? Int
            if (updaterCallOnce.compareAndSet(false, true)) {
                val target = updaterLogoId()
                log(
                    "更新页：getDrawable 首次调用 id=0x${id?.toString(16)}，" +
                        "目标=0x${target.toString(16)}，" +
                        "appContext=${HookRuntime.appContext() != null}",
                )
            }
            if (id != null && id == updaterLogoId()) {
                replaceUpdaterLogo()?.let { return it }
            }
            return chain.proceed()
        }
    }

    // ───────────────────────────── 我的设置页 ─────────────────────────────

    fun installSettings(module: XposedModule, loader: ClassLoader): Boolean {
        HookRuntime.noteHostLoader(loader)
        val clazz = runCatching {
            Class.forName("com.android.settings.device.MiuiVersionCard", false, loader)
        }.getOrNull()
        if (clazz == null) {
            log("设置页：未找到 MiuiVersionCard —— 不装")
            return false
        }
        // `setLogoBlur()` 是**设置 logo 的唯一入口**（三个分支都在它里面），无参私有方法。
        val target: Method? = clazz.declaredMethods.firstOrNull {
            it.name == "setLogoBlur" && it.parameterTypes.isEmpty()
        }
        if (target == null) {
            log("设置页：未找到 setLogoBlur() —— 不装")
            return false
        }
        val ok = runCatching {
            target.isAccessible = true
            module.hook(target).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    runCatching { afterSetLogoBlur(chain.thisObject, clazz) }
                    return result
                }
            })
            true
        }.getOrElse {
            log("设置页 hook 失败：${it.javaClass.simpleName}: ${it.message}")
            false
        }
        if (ok) log("设置页：已挂 MiuiVersionCard#setLogoBlur")
        return ok
    }

    /**
     * `setLogoBlur()` 之后：换背景 + 改四个尺寸。
     *
     * 只改**这一张卡片**的 `layoutParams`，不碰任何祖先 View 的 background ——
     * 那层是 MIUI 的高级材质，动了会把卡片动效一起搞坏（HyperChanger 为了不透明图
     * 才去清祖先背景，我们只收带透明像素的 PNG，不需要）。
     */
    private fun afterSetLogoBlur(target: Any?, clazz: Class<*>) {
        if (HookRuntime.systemProperty(LogoFlag.PROP_SETTINGS).trim() != "1") return
        val ctx = HookRuntime.appContext() ?: return

        val icon = field(target, clazz, FIELD_ICON) as? ImageView ?: return
        val bmp = decodeForTheme(ctx, LogoStore.SETTINGS) ?: return
        bmp.density = 480
        icon.background = BitmapDrawable(ctx.resources, bmp).apply { setTargetDensity(480) }

        val d = readDimen()
        // 宽 = 280 × 系数；高按**图片自身比例**算 —— logo 是 View 的 background，
        // `scaleType` 管不到它、background 按 FILL 铺满，所以比例写死才不会拉歪。
        val wDp = LogoStore.BASE_WIDTH_DP * d[0]
        val hDp = wDp * bmp.height.toFloat() / bmp.width.toFloat()
        applyIconSize(icon, wDp, hDp, d[1])
        // 「区域高度」已砍（2026-12-02）：改 `mRootView` 与 `icon.parent` 都看不出差别 ——
        // 那个值本来就是 RRO 里 389→385 的 4dp 级微调，不值得留一个用户看不懂的开关。
        // 更新按钮的底边距（logo 变大之后，按钮位置要跟着收）。
        (field(target, clazz, FIELD_BUTTON) as? View)?.let { button ->
            setSize(button, w = null, h = null, bottomMargin = dp(ctx, d[2]))
        }
        log(
            "设置页：已替换 logo，缩放=${"%.2f".format(d[0])} ⇒ ${"%.1f".format(wDp)}×${"%.1f".format(hDp)}dp" +
                "（图 ${bmp.width}×${bmp.height}）",
        )
    }

    /** 改 logo 的宽 / 高 / 上边距（父是 `RelativeLayout`，用 `topMargin`）。 */
    private fun applyIconSize(icon: ImageView, widthDp: Float, heightDp: Float, topDp: Float) {
        val lp = icon.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        lp.width = dp(icon.context, widthDp)
        lp.height = dp(icon.context, heightDp)
        lp.topMargin = dp(icon.context, topDp)
        icon.layoutParams = lp
    }

    private fun setSize(
        view: View,
        w: Int? = null,
        h: Int? = null,
        bottomMargin: Int? = null,
    ) {
        val lp = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        var changed = false
        w?.let { lp.width = it; changed = true }
        h?.let { lp.height = it; changed = true }
        bottomMargin?.let { lp.bottomMargin = it; changed = true }
        if (changed) view.layoutParams = lp
    }

    private fun dp(ctx: Context, value: Float): Int =
        (value * ctx.resources.displayMetrics.density + 0.5f).toInt()

    private fun field(target: Any?, clazz: Class<*>, name: String): Any? = runCatching {
        val f = clazz.getDeclaredField(name)
        f.isAccessible = true
        f.get(target)
    }.getOrNull()

    /**
     * 从系统属性读三个参数（`缩放,上边距,按钮下边距`）。
     *
     * 兼容前两版：4 个（缩放,上边距,区域高,按钮底）丢掉区域高；
     * 5 个（宽,高,上边距,区域高,按钮底）按 `宽 ÷ [LogoStore.BASE_WIDTH_DP]` 折成系数。
     * 解析失败回默认。
     */
    private fun readDimen(): FloatArray {
        val raw = HookRuntime.systemProperty(LogoFlag.PROP_DIMEN).trim()
        val parts = raw.split(',')
        val nums = FloatArray(parts.size)
        for (i in parts.indices) {
            nums[i] = parts[i].toFloatOrNull() ?: return LogoStore.DEFAULT_DIMEN
        }
        return when (parts.size) {
            3 -> nums
            4 -> floatArrayOf(nums[0], nums[1], nums[3])
            5 -> floatArrayOf(
                nums[0] / LogoStore.BASE_WIDTH_DP,
                nums[2],
                nums[4],
            )
            else -> LogoStore.DEFAULT_DIMEN
        }
    }

    /**
     * 读图：按当前深浅色选**主档**，读不到就回落到另一档（用户只传了一张的情况）。
     *
     * 两档都没有返回 null ⇒ 不替换（等于没生效）。系统的原生口径本来就是两套
     * （`v15_xiaomi_logo` 是 `-night` 别名、`xiaomi_os_logo` 也有 night 变体），
     * 单张图在深色主题下必然糊。
     */
    private fun decodeForTheme(ctx: Context, which: String): android.graphics.Bitmap? {
        val night = (ctx.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val primary = if (night) LogoStore.DARK else LogoStore.LIGHT
        val secondary = if (night) LogoStore.LIGHT else LogoStore.DARK
        return decode(ctx, which, primary) ?: decode(ctx, which, secondary)
    }

    private fun decode(ctx: Context, which: String, mode: String): android.graphics.Bitmap? =
        runCatching {
            val uri = Uri.parse(
                "content://com.frederic22.hyperextreme.provider/logo/${which}_$mode",
            )
            ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor)
            }
        }.getOrNull()
}
