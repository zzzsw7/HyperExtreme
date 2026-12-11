package com.frederic22.hyperextreme.hook

import android.annotation.SuppressLint
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.SurfaceControl
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.util.Optional
import java.util.function.Consumer

/** 在两条壁纸父层同时隐藏时，从独立显示区域层透出原壁纸缓冲。 */
internal object AliveAodWallpaperBridge {
    private const val TAG = "ALIVE_AOD_BRIDGE"
    private const val POWER_BUTTON_SLEEP = 4
    // 父层的实际显隐由窗口管理提交。SystemUI 侧以短时窗口覆盖交接。
    private const val HOLD_MS = 160L
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val mirrorSurface by lazy { findMirrorSurface() }

    // 只从已注入的 SystemUI 调用，ROM 不提供该接口时接力层保持关闭。
    @SuppressLint("BlockedPrivateApi")
    private fun findMirrorSurface() =
        SurfaceControl::class.java.getDeclaredMethod("mirrorSurface", SurfaceControl::class.java)

    private var container: SurfaceControl? = null
    private var mountingContainer = false
    private var lockSource: SurfaceControl? = null
    private var deskSource: SurfaceControl? = null
    private var lockMirror: SurfaceControl? = null
    private var deskMirror: SurfaceControl? = null
    private var shown: SurfaceControl? = null
    private var hideTask: Runnable? = null

    fun install(module: XposedModule, loader: ClassLoader) {
        val shader = Class.forName("com.android.keyguard.screenfade.DisplayStateShaderController", false, loader)
        val helper = shader.getDeclaredField("displayAreaHelper").apply { isAccessible = true }
        val init = shader.getDeclaredMethod("initScreenFadeLayer", Int::class.javaPrimitiveType)
        val service = Class.forName("com.android.systemui.keyguard.KeyguardService", false, loader)
        val binder = service.getDeclaredField("mBinder").type
        val implementation = runCatching {
            binder.getDeclaredMethod("onStartedGoingToSleep", Int::class.javaPrimitiveType)
                .takeUnless { java.lang.reflect.Modifier.isAbstract(it.modifiers) }
        }.getOrNull()?.declaringClass ?: Class.forName("${service.name}\$2", false, loader)
        val sleep = implementation.getDeclaredMethod("onStartedGoingToSleep", Int::class.javaPrimitiveType)
        val wake = implementation.declaredMethods.first { it.name == "onStartedWakingUp" }

        module.hook(init).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                if (chain.getArg(0) == 0) safely {
                    val displayAreaHelper = (helper.get(chain.getThisObject()) as? Optional<*>)?.orElse(null)
                    if (displayAreaHelper != null) mountContainer(displayAreaHelper)
                }
                return result
            }
        })
        module.hook(sleep).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                if (chain.getArg(0) == POWER_BUTTON_SLEEP) safely { onPowerSleep() }
                return chain.proceed()
            }
        })
        module.hook(wake).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                safely { hide() }
                return chain.proceed()
            }
        })
        HookRuntime.log("$TAG 已挂载 Binder 灭亮屏和显示区域入口")
    }

    @Synchronized
    private fun mountContainer(helper: Any) {
        if (container?.isValid == true || mountingContainer) return
        val attach = helper.javaClass.getMethod(
            "attachToRootDisplayArea",
            Int::class.javaPrimitiveType,
            SurfaceControl.Builder::class.java,
            Consumer::class.java,
        ).apply { isAccessible = true }
        val builder = SurfaceControl.Builder().setName("he-alive-aod-bridge")
        builder.javaClass.getMethod("setContainerLayer").invoke(builder)
        mountingContainer = true
        try {
            attach.invoke(helper, 0, builder, Consumer<SurfaceControl.Builder> { attached ->
                onContainerAttached(attached)
            })
        } catch (failure: Exception) {
            mountingContainer = false
            throw failure
        }
    }

    @Synchronized
    private fun onContainerAttached(builder: SurfaceControl.Builder) = safely {
        mountingContainer = false
        val layer = builder.build()
        try {
            SurfaceControl.Transaction().use { tx ->
                tx.setLayer(layer, -1).setVisibility(layer, true).apply()
            }
        } catch (failure: Exception) {
            layer.release()
            throw failure
        }
        container?.release()
        container = layer
        HookRuntime.log("$TAG 独立壁纸下层已挂载")
        prepareMirrors()
    }

    @Synchronized
    fun setSources(lock: SurfaceControl?, desk: SurfaceControl?) = safely {
        if (lock != null && desk != null && lock === lockSource && desk === deskSource &&
            lockMirror?.isValid == true && deskMirror?.isValid == true
        ) return@safely
        dropMirrors()
        lockSource = lock
        deskSource = desk
        prepareMirrors()
    }

    private fun prepareMirrors() {
        val parent = container?.takeIf { it.isValid } ?: return
        val lock = lockSource?.takeIf { it.isValid } ?: return
        val desk = deskSource?.takeIf { it.isValid } ?: return
        try {
            lockMirror = mirrorSurface.invoke(null, lock) as SurfaceControl
            deskMirror = mirrorSurface.invoke(null, desk) as SurfaceControl
            SurfaceControl.Transaction().use { tx ->
                for (mirror in listOfNotNull(lockMirror, deskMirror)) {
                    tx.reparent(mirror, parent).setVisibility(mirror, false)
                }
                tx.apply()
            }
            HookRuntime.log("$TAG 双份壁纸缓冲镜像已预备")
        } catch (failure: Exception) {
            dropMirrors()
            throw failure
        }
    }

    private fun dropMirrors() {
        hide()
        val mirrors = listOfNotNull(lockMirror, deskMirror)
        lockMirror = null
        deskMirror = null
        if (mirrors.isEmpty()) return
        try {
            SurfaceControl.Transaction().use { tx ->
                for (mirror in mirrors) if (mirror.isValid) tx.reparent(mirror, null)
                tx.apply()
            }
        } finally {
            mirrors.forEach { it.release() }
        }
    }

    @Synchronized
    private fun onPowerSleep() {
        if (!AliveRenderer.isRunning() || ForegroundGate.zone == ForegroundGate.APP || Coexist.musicCoverOn) return
        val context = HookRuntime.appContext() ?: return
        val resolver = context.contentResolver
        if (context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ||
            Settings.Secure.getInt(resolver, "doze_always_on", 0) != 1 ||
            Settings.Secure.getInt(resolver, "full_screen_aod_on", 0) != 0
        ) return
        val fromDesktop = AliveRenderer.isDesktopAodOrigin()
        if (fromDesktop && HookRuntime.systemProperty(com.frederic22.hyperextreme.data.AliveFlag.PROP_DESK_AOD).trim() == "0") return
        val mirror = (if (fromDesktop) deskMirror else lockMirror)?.takeIf { it.isValid } ?: return
        SurfaceControl.Transaction().use { tx ->
            shown?.takeIf { it !== mirror && it.isValid }?.let { tx.setVisibility(it, false) }
            tx.setVisibility(mirror, true).apply()
        }
        shown = mirror
        hideTask?.let(main::removeCallbacks)
        val task = object : Runnable {
            override fun run() = synchronized(this@AliveAodWallpaperBridge) {
                if (hideTask === this) safely { hide() }
            }
        }
        hideTask = task
        main.postDelayed(task, HOLD_MS)
    }

    @Synchronized
    private fun hide() {
        hideTask?.let(main::removeCallbacks)
        hideTask = null
        val mirror = shown ?: return
        if (mirror.isValid) SurfaceControl.Transaction().use { tx ->
            tx.setVisibility(mirror, false).apply()
        }
        shown = null
    }

    private inline fun safely(block: () -> Unit) {
        runCatching(block).onFailure { HookRuntime.log("$TAG ${it.javaClass.simpleName}: ${it.message}") }
    }
}
