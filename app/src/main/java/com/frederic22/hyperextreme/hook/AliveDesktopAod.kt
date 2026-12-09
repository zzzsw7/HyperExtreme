package com.frederic22.hyperextreme.hook

import android.os.Handler
import android.os.Looper
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * **打通桌面直进 Alive AOD 联动通道 + 灭屏竞态保护**。
 *
 * ## 问题
 *
 * 在不支持系统全屏息屏（`SUPPORT_FULL_AOD == false` / `full_screen_aod_on == 0`）的设备上：
 * 1. `DozeServiceHostInjector#updateScreenOffNeedLinkageAnimStateInternal()` 只有在
 *    「已处于锁屏（`mKeyguardShowing == true`）」或「超级壁纸 AOD / 全屏息屏」时才把
 *    `mScreenOffNeedLinkageAnim` 置 `true`；
 * 2. 在桌面按电源键时 `mKeyguardShowing == false` ⇒ `mScreenOffNeedLinkageAnim = false` ⇒
 *    `mPowerManager.setDozeAfterScreenOff(true)`；
 * 3. `KeyguardPanelViewController$wakeObserver$1#onStartedGoingToSleep()` 随之置
 *    `linkageWithoutOffAnim = true`，跳过 `linkageViewAnim`，走 `DisplayStateShaderController`
 *    先做 ~720ms 纯黑渐隐熄屏，黑完才在 `onFinishedGoingToSleep()` 里以 `anim=false` 补调
 *    `doWallpaperBlackAnim` ⇒ 桌面按电源键肉眼只看到黑屏，没有 Alive 动画。
 *
 * ## 做法
 *
 * 1. 同时 hook `DozeServiceHostInjector#updateDozeAfterScreenOff(boolean)` 与
 *    `updateScreenOffNeedLinkageAnimStateInternal()`（后者在 ART AOT 下可能被内联进前者，
 *    两处都挂才能既覆盖外部调用，也覆盖 `updateDozeAfterScreenOff` 自身）：
 *    仅在 [AliveRenderer.isRunning] 且处于竖屏桌面/非遮挡态（沿用系统对通知栏/控制中心/横屏/
 *    合盖/编辑态等的全部护栏）时，将 `mScreenOffNeedLinkageAnim` 置 `true` 并同步
 *    `mShouldDozeAfterScreenOff = false` + `mPowerManager.setDozeAfterScreenOff(false)`，
 *    使桌面按电源键立刻走 `linkageViewAnim` → `doWallpaperBlackAnim`。
 * 2. hook `DozeServiceHostInjector#updateMayNeedScreenFade()`：横竖屏切换时主动刷新
 *    `dozeAfterScreenOff`，横屏仍走系统原版黑屏淡出。
 * 3. hook `KeyguardPanelViewController` 的 `wakeObserver`（`onStartedGoingToSleep` /
 *    `onStartedWakingUp`）：在灭屏起点第一时间通知 [AliveRenderer.onGoingToSleep]，
 *    挡住桌面熄屏瞬间抢跑的 `scrim=KEYGUARD ⇒ forceBackToLock()`。
 * 4. Alive 启停时由 [refresh] 主动刷新 `DozeServiceHostInjector#updateDozeAfterScreenOffWhenInteractive()`，
 *    Alive 关闭后立刻恢复系统原版行为。
 */
internal object AliveDesktopAod {

    private const val TAG = "ALIVE DESK_AOD"

    /**
     * 开关（上游 1102024）：界面「Alive 壁纸锁屏景深」下方的「非全屏AOD连续过渡」。
     * 系统属性 `debug.hyperextreme.alive_desk_aod`：空 / 非 `0` = 开（默认开），`0` = 关。
     */
    private const val PROP_ENABLED = "debug.hyperextreme.alive_desk_aod"

    private const val CLS_DOZE_HOST = "com.android.keyguard.injector.DozeServiceHostInjector"
    private const val CLS_DOZE_IFACE = "com.miui.sysuiinterfaces.IDozeServiceHost"
    private const val CLS_IMPL_MGR = "com.miui.systemui.interfacesmanager.InterfacesImplManager"

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var hostLoader: ClassLoader? = null
    @Volatile private var hostRef: WeakReference<Any>? = null

    private var fNeedLinkage: Field? = null
    private var fNeedFullAod: Field? = null
    private var fNeedScreenFade: Field? = null
    private var fShouldDozeAfterOff: Field? = null
    private var fPowerManager: Field? = null
    private var fSupportAod: Field? = null
    private var fIsFlipTiny: Field? = null
    private var fLinkageWithoutTiny: Field? = null
    private var fKeyguardShowing: Field? = null
    private var fKeyguardOccluded: Field? = null
    private var fBouncerShowing: Field? = null
    private var fEditBouncer: Field? = null
    private var fEditorMode: Field? = null
    private var fScreenPinning: Field? = null
    private var fOrientation: Field? = null
    private var fSleepReason: Field? = null
    private var fStatusBarCtrl: Field? = null
    private var fControlCenter: Field? = null
    private var fShortcutCtrl: Field? = null
    private var fStartCameraFlip: Field? = null

    private var mIsAodShow: Method? = null
    private var mUpdateDozeInteractive: Method? = null
    private var mUpdateDozeDirect: Method? = null
    private var mSetDozeAfterScreenOff: Method? = null

    @Volatile private var lastOverridden: Boolean? = null
    @Volatile private var lastRejectReason: String? = null
    @Volatile private var lastLandscape: Boolean? = null

    fun install(module: XposedModule, loader: ClassLoader): Boolean {
        hostLoader = loader
        val dozeOk = installDozeHostHooks(module, loader)
        // 灭屏竞态 hook 已抽成 [AliveSleepGuard]（上游 1102021）：它挡的是
        // 「桌面熄屏瞬间 scrim=KEYGUARD 抢跑 ⇒ 把 tr=3 劫持成 tr=1」，与本功能同一条路径，
        // 所以并在这一处安装。
        val wakeOk = AliveSleepGuard.install(module, loader)
        return dozeOk || wakeOk
    }

    /**
     * Alive 启停后主动刷新一次 `DozeServiceHostInjector` 的 `dozeAfterScreenOff` 状态，
     * 避免应用后不经过锁屏直接回桌面熄屏时仍沿用旧值，也保证关闭 Alive 后立刻还原。
     */
    /** 开关是否打开（`debug.hyperextreme.alive_desk_aod`，默认开）。 */
    fun isEnabled(): Boolean {
        val v = runCatching { HookRuntime.systemProperty(PROP_ENABLED) }.getOrDefault("").trim()
        return v.isEmpty() || v != "0"
    }

    fun refresh() {
        mainHandler.post {
            val host = resolveHost()
            if (host == null) {
                HookRuntime.log("$TAG 刷新跳过：尚未拿到 DozeServiceHostInjector 实例")
                return@post
            }
            val m = mUpdateDozeInteractive ?: mUpdateDozeDirect ?: return@post
            runCatching {
                if (m === mUpdateDozeInteractive) {
                    m.invoke(host)
                } else {
                    m.invoke(host, false)
                }
            }.onFailure {
                HookRuntime.log("$TAG 刷新 DozeAfterScreenOff 失败：${it.javaClass.simpleName}: ${it.message}")
            }
        }
    }

    private fun installDozeHostHooks(module: XposedModule, loader: ClassLoader): Boolean {
        val cls = runCatching { Class.forName(CLS_DOZE_HOST, false, loader) }.getOrNull()
        if (cls == null) {
            HookRuntime.log("$TAG 未找到 $CLS_DOZE_HOST")
            return false
        }

        // 必要字段/方法：缺任何一个就不覆写，防止 ROM 改名导致误行为
        fNeedLinkage = field(cls, "mScreenOffNeedLinkageAnim")
        fNeedFullAod = field(cls, "mScreenOffNeedFullAodAnim")
        fNeedScreenFade = field(cls, "mNeedScreenFade")
        fShouldDozeAfterOff = field(cls, "mShouldDozeAfterScreenOff")
        fPowerManager = field(cls, "mPowerManager")
        fSupportAod = field(cls, "mSupportAod")
        fLinkageWithoutTiny = field(cls, "mIsLinkageStateWithoutTiny")
        fKeyguardShowing = field(cls, "mKeyguardShowing")
        mIsAodShow = method(cls, "isAodShow")
        mUpdateDozeInteractive = method(cls, "updateDozeAfterScreenOffWhenInteractive")
        mUpdateDozeDirect = method(cls, "updateDozeAfterScreenOff", Boolean::class.javaPrimitiveType)
        mSetDozeAfterScreenOff = runCatching {
            android.os.PowerManager::class.java.getMethod(
                "setDozeAfterScreenOff",
                Boolean::class.javaPrimitiveType,
            )
        }.getOrNull()

        // ⚠️ 上游 1102024：本 ROM **没有** `DozeServiceHostInjector#isAodShow` ——
        // fork 里它是必需项，首装时就被这一条挡下（日志「关键字段/方法缺失」）。
        // 这里降为**可选护栏**：拿不到就跳过那条判断，其余护栏仍严格校验。
        if (fNeedLinkage == null || fSupportAod == null || fLinkageWithoutTiny == null ||
            fKeyguardShowing == null
        ) {
            HookRuntime.log("$TAG $CLS_DOZE_HOST 关键字段/方法缺失，跳过安装")
            return false
        }

        // 可选护栏字段（读到就严格校验）
        fIsFlipTiny = field(cls, "mIsFlipTinyScreen")
        fKeyguardOccluded = field(cls, "mKeyguardOccluded")
        fBouncerShowing = field(cls, "mKeyguardBouncerShowing")
        fEditBouncer = field(cls, "mKeyguardEditBouncer")
        fEditorMode = field(cls, "isInEnteringEditorMode")
        fScreenPinning = field(cls, "mScreenPinningActive")
        fOrientation = field(cls, "mOrientation")
        fSleepReason = field(cls, "mSleepReason")
        fStatusBarCtrl = field(cls, "mStatusBarStateController")
        fControlCenter = field(cls, "mControlCenter")
        fShortcutCtrl = field(cls, "miuiShortcutController")
        fStartCameraFlip = field(cls, "startCameraFromFlipTinyScreen")

        var count = 0

        // 主挂点：updateDozeAfterScreenOff(boolean) —— 避免 updateScreenOffNeedLinkageAnimStateInternal
        // 在 ART AOT 中被内联导致拦截不到；并且在此直接同步 mShouldDozeAfterScreenOff / PowerManager。
        mUpdateDozeDirect?.let { mDoze ->
            runCatching {
                module.hook(mDoze).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val host = chain.getThisObject()
                        if (host != null) hostRef = WeakReference(host)
                        val r = chain.proceed()
                        if (host != null) maybeEnableDesktopLinkage(host, syncPowerManager = true)
                        return r
                    }
                })
                count++
            }.onFailure {
                HookRuntime.log("$TAG 挂 updateDozeAfterScreenOff 失败：${it.message}")
            }
        }

        // 辅挂点：直接调用 updateScreenOffNeedLinkageAnimStateInternal 的路径（如 MiuiDozeService#onAodRequest）
        method(cls, "updateScreenOffNeedLinkageAnimStateInternal")?.let { mInternal ->
            runCatching {
                module.hook(mInternal).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val host = chain.getThisObject()
                        if (host != null) hostRef = WeakReference(host)
                        val r = chain.proceed()
                        if (host != null) maybeEnableDesktopLinkage(host, syncPowerManager = false)
                        return r
                    }
                })
                count++
            }.onFailure {
                HookRuntime.log("$TAG 挂 updateScreenOffNeedLinkageAnimStateInternal 失败：${it.message}")
            }
        }

        // 横竖屏切换会走 updateMayNeedScreenFade()；非全屏息屏下原方法会早退，
        // 这里在方向变化时补刷一次 dozeAfterScreenOff，保证横屏依然走原版淡出。
        method(cls, "updateMayNeedScreenFade")?.let { mFade ->
            runCatching {
                module.hook(mFade).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val host = chain.getThisObject()
                        if (host != null) hostRef = WeakReference(host)
                        val r = chain.proceed()
                        if (host != null && AliveRenderer.isRunning()) {
                            val land = isLandscapeNow()
                            if (land != lastLandscape) {
                                lastLandscape = land
                                runCatching { mUpdateDozeInteractive?.invoke(host) }
                            }
                        }
                        return r
                    }
                })
                count++
            }.onFailure {
                HookRuntime.log("$TAG 挂 updateMayNeedScreenFade 失败：${it.message}")
            }
        }

        if (count > 0) {
            HookRuntime.log("$TAG 已挂 $count 个 DozeServiceHostInjector hook（桌面直进 Alive AOD）")
        }
        return count > 0
    }


    private fun maybeEnableDesktopLinkage(host: Any, syncPowerManager: Boolean) {
        // 开关关闭 ⇒ 完全不干预，让系统走原来的 ~720ms 黑渐隐（上游 1102024，默认开）。
        if (!isEnabled()) {
            if (lastOverridden == true) {
                lastOverridden = false
                HookRuntime.log("$TAG 开关已关闭 ⇒ 恢复系统原版桌面熄屏路径")
            }
            return
        }
        val active = AliveRenderer.isRunning()
        if (!active) {
            if (lastOverridden == true) {
                lastOverridden = false
                lastRejectReason = null
                HookRuntime.log("$TAG Alive 已停 ⇒ 恢复系统原版桌面熄屏路径")
            }
            return
        }
        val current = readBool(fNeedLinkage, host, false)
        if (current) {
            // 若已在 updateScreenOffNeedLinkageAnimStateInternal 置过 true，
            // 在 updateDozeAfterScreenOff 尾声仍需确保 PowerManager 同步成 false。
            if (syncPowerManager) syncPowerManagerDoze(host)
            return
        }

        val reject = rejectReasonForDesktopLinkage(host)
        if (reject != null) {
            if (lastOverridden == true) lastOverridden = false
            // 锁屏态（keyguardShowing）属于正常放行，不刷诊断日志；其它桌面态拦截记一条方便排查
            if (reject != "keyguardShowing" && reject != lastRejectReason) {
                lastRejectReason = reject
                HookRuntime.log("$TAG 桌面熄屏保持原版淡出（原因=$reject）")
            }
            return
        }
        lastRejectReason = null

        runCatching {
            fNeedLinkage?.setBoolean(host, true)
            if (syncPowerManager) syncPowerManagerDoze(host)
            if (lastOverridden != true) {
                lastOverridden = true
                HookRuntime.log(
                    "$TAG 桌面熄屏开启联动通道（mScreenOffNeedLinkageAnim -> true，" +
                        "dozeAfterScreenOff -> false，fieldOri=${readInt(fOrientation, host, 1)}）",
                )
            }
        }.onFailure {
            HookRuntime.log("$TAG 写 mScreenOffNeedLinkageAnim 失败：${it.message}")
        }
    }

    private fun syncPowerManagerDoze(host: Any) {
        val needLinkage = readBool(fNeedLinkage, host, false)
        val needFull = readBool(fNeedFullAod, host, false)
        val needFade = readBool(fNeedScreenFade, host, false)
        val wantDozeAfterOff = !needLinkage || (needFull && needFade)
        if (wantDozeAfterOff) return
        val cur = readBool(fShouldDozeAfterOff, host, true)
        if (!cur) return
        runCatching {
            fShouldDozeAfterOff?.setBoolean(host, false)
            val pm = fPowerManager?.get(host) ?: return
            mSetDozeAfterScreenOff?.invoke(pm, false)
        }.onFailure {
            HookRuntime.log("$TAG setDozeAfterScreenOff(false) 失败：${it.message}")
        }
    }

    private fun rejectReasonForDesktopLinkage(host: Any): String? {
        // 只对桌面（非锁屏）补开；锁屏态由系统原逻辑全权处理
        if (readBool(fKeyguardShowing, host, true)) return "keyguardShowing"
        if (!readBool(fSupportAod, host, false)) return "!supportAod"
        val aodShow = runCatching { mIsAodShow?.invoke(host) as? Boolean }.getOrNull() == true
        if (!aodShow) return "!isAodShow"
        if (readBool(fIsFlipTiny, host, false)) return "flipTiny"
        // KeyguardPanelViewController.onStartedGoingToSleep 走 linkageViewAnim 的必要前提
        if (!readBool(fLinkageWithoutTiny, host, false)) return "!linkageWithoutTiny"
        // 系统自身护栏：遮挡 / 密码页 / 编辑态 / 固定屏幕 / 横屏 / 合盖
        if (readBool(fKeyguardOccluded, host, false)) return "keyguardOccluded"
        if (readBool(fBouncerShowing, host, false)) return "bouncerShowing"
        if (readBool(fEditBouncer, host, false)) return "editBouncer"
        if (readBool(fEditorMode, host, false)) return "editorMode"
        if (readBool(fScreenPinning, host, false)) return "screenPinning"
        // 用实时显示宽高判横屏：`DozeServiceHostInjector.mOrientation` 在非全屏息屏机型上
        // 从横屏应用切回竖屏后可能滞留在 2，不能直接信它。
        if (isLandscapeNow()) return "landscape"
        val reason = readInt(fSleepReason, host, 0)
        if (reason == 13 || reason == 3) return "sleepReason=$reason"
        // 通知栏 / 控制中心展开时不抢联动动画
        if (callBoolField(fStatusBarCtrl, host, "isExpanded")) return "statusBarExpanded"
        if (callBoolField(fControlCenter, host, "getExpanded")) return "controlCenterExpanded"
        if (callBoolField(fShortcutCtrl, host, "isOccludedAnimationPlaying")) return "occludedAnim"
        val startCam = runCatching {
            (fStartCameraFlip?.get(host) as? AtomicBoolean)?.get() == true
        }.getOrDefault(false)
        if (startCam) return "startCameraFlip"
        return null
    }

    private fun isLandscapeNow(): Boolean = runCatching {
        val dm = android.content.res.Resources.getSystem().displayMetrics
        dm.widthPixels > dm.heightPixels
    }.getOrDefault(false)

    private fun resolveHost(): Any? {
        hostRef?.get()?.let { return it }
        val loader = hostLoader ?: return null
        val impl = runCatching {
            val mgr = Class.forName(CLS_IMPL_MGR, false, loader)
            val iface = Class.forName(CLS_DOZE_IFACE, false, loader)
            val getImpl = mgr.getMethod("getImpl", Class::class.java)
            val obj = getImpl.invoke(null, iface)
            if (obj != null && obj.javaClass.name == CLS_DOZE_HOST) obj else null
        }.getOrNull()
        if (impl != null) hostRef = WeakReference(impl)
        return impl
    }

    private fun field(cls: Class<*>, name: String): Field? = runCatching {
        cls.getDeclaredField(name).apply { isAccessible = true }
    }.getOrNull()

    private fun method(cls: Class<*>, name: String, vararg params: Class<*>?): Method? = runCatching {
        cls.getDeclaredMethod(name, *params).apply { isAccessible = true }
    }.getOrNull()

    private fun readBool(f: Field?, obj: Any, def: Boolean): Boolean {
        if (f == null) return def
        return runCatching { f.getBoolean(obj) }.getOrDefault(def)
    }

    private fun readInt(f: Field?, obj: Any, def: Int): Int {
        if (f == null) return def
        return runCatching { f.getInt(obj) }.getOrDefault(def)
    }

    private fun callBoolField(f: Field?, host: Any, methodName: String): Boolean {
        if (f == null) return false
        return runCatching {
            val target = f.get(host) ?: return false
            val m = target.javaClass.getMethod(methodName)
            (m.invoke(target) as? Boolean) == true
        }.getOrDefault(false)
    }
}
