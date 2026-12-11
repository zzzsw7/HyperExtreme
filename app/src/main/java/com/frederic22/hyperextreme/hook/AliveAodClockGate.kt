package com.frederic22.hyperextreme.hook

import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Choreographer
import android.view.View
import android.view.ViewTreeObserver
import com.frederic22.hyperextreme.data.AliveFlag
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule

/** 桌面灭屏时，锁屏时钟在插件接管之前先进入了绘制。这里仅遮蔽两个系统时钟容器。 */
internal object AliveAodClockGate {
    private const val POWER_BUTTON_SLEEP = 4
    private const val MAX_HOLD_MS = 120L
    private const val PRE_DRAW_FRAMES = 3

    private val main by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var active: Transition? = null

    private class Clock(val view: View) {
        private var restoreAlpha = view.transitionAlpha

        fun suppress() {
            val requested = view.transitionAlpha
            if (requested == 0f) return
            restoreAlpha = requested
            view.transitionAlpha = 0f
        }

        fun restore() {
            // 避免覆盖系统在最后一次预绘制后已经写入的新值。
            if (view.transitionAlpha == 0f) view.transitionAlpha = restoreAlpha
        }
    }

    private class Transition(val panel: View, views: List<View>) : ViewTreeObserver.OnPreDrawListener,
        View.OnAttachStateChangeListener {
        val clocks = views.map(::Clock)
        val observer: ViewTreeObserver = panel.viewTreeObserver
        val timeout = Runnable { if (active === this) finish() }
        val choreographer = Choreographer.getInstance()
        private var tracking = false
        private var frameTime = Long.MIN_VALUE
        private var lastPreDraw = Long.MIN_VALUE
        private var frames = 0
        val frameCallback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (active !== this@Transition) return
                if (frames >= PRE_DRAW_FRAMES) {
                    finish()
                    return
                }
                frameTime = frameTimeNanos
                choreographer.postFrameCallback(this)
            }
        }

        fun startTracking() {
            if (tracking) return
            tracking = true
            choreographer.postFrameCallback(frameCallback)
        }

        override fun onPreDraw(): Boolean {
            if (active !== this) return true
            clocks.forEach { it.suppress() }
            if (frameTime != lastPreDraw) {
                lastPreDraw = frameTime
                frames++
            }
            return true
        }

        override fun onViewAttachedToWindow(v: View) = Unit

        override fun onViewDetachedFromWindow(v: View) {
            if (active === this) finish()
        }
    }

    fun install(module: XposedModule, loader: ClassLoader) {
        val clock = Class.forName("com.android.keyguard.clock.KeyguardClockContainer", false, loader)
        val animation = clock.declaredMethods.first { it.name == "doAnimationToAod" }
        module.hook(animation).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val view = chain.getThisObject() as? View
                if (chain.getArg(0) == true && view != null) onClockAnimationStarted(view)
                return chain.proceed()
            }
        })
        val doze = Class.forName("com.android.keyguard.doze.MiuiDozeService", false, loader)
        val stop = doze.declaredMethods.first { it.name == "onDreamingStopped" }
        module.hook(stop).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                finish()
                return chain.proceed()
            }
        })
    }

    fun onSleepStarted(observer: Any?) {
        val started = SystemClock.elapsedRealtime()
        finish()
        if (!AliveRenderer.isRunning() || ForegroundGate.zone != ForegroundGate.HOME ||
            HookRuntime.systemProperty(AliveFlag.PROP_DESK_AOD).trim() == "0"
        ) return
        val controller = field(observer, "this\$0") ?: return
        val reason = field(field(controller, "wakefulnessLifecycle"), "mLastSleepReason") as? Int
        if (reason != POWER_BUTTON_SLEEP) return
        val panel = field(controller, "keyguardPanelView") as? View ?: return
        val settings = panel.context.contentResolver
        if (Settings.Secure.getInt(settings, "doze_always_on", 0) != 1 ||
            Settings.Secure.getInt(settings, "full_screen_aod_on", 0) != 0 ||
            panel.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        ) return

        val keyguardShowing = field(controller, "keyguardShowing") as? Boolean
        if (!AliveRenderer.isDesktopAodOrigin() && keyguardShowing != false) return
        val injector = field(controller, "keyguardClockInjector")
        val normal = field(injector, "keyguardClockView") as? View ?: panel.namedView("miui_keyguard_clock_container")
        val foreground = panel.namedView("miui_keyguard_foreground_clock_container")
        start(panel, normal, foreground, started)
    }

    private fun start(panel: View, normal: View?, foreground: View?, sleepStarted: Long) {
        if (!panel.isAttachedToWindow || normal == null || foreground == null) return
        val transition = Transition(panel, listOf(normal, foreground).distinct())
        active = transition
        panel.addOnAttachStateChangeListener(transition)
        transition.observer.addOnPreDrawListener(transition)
        transition.clocks.forEach { it.suppress() }
        val remaining = (MAX_HOLD_MS - (SystemClock.elapsedRealtime() - sleepStarted)).coerceAtLeast(0L)
        main.postDelayed(transition.timeout, remaining)
    }

    private fun onClockAnimationStarted(clock: View) {
        val transition = active ?: return
        if (transition.clocks.any { it.view === clock }) transition.startTracking()
    }

    fun finish() {
        val transition = active ?: return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { if (active === transition) finish() }
            return
        }
        active = null
        main.removeCallbacks(transition.timeout)
        transition.choreographer.removeFrameCallback(transition.frameCallback)
        transition.panel.removeOnAttachStateChangeListener(transition)
        val observer = transition.observer.takeIf { it.isAlive } ?: transition.panel.viewTreeObserver
        if (observer.isAlive) observer.removeOnPreDrawListener(transition)
        transition.clocks.forEach { it.restore() }
    }

    private fun View.namedView(name: String): View? =
        findViewById(resources.getIdentifier(name, "id", "com.android.systemui"))

    private fun field(target: Any?, name: String): Any? {
        if (target == null) return null
        var type: Class<*>? = target.javaClass
        while (type != null) {
            val candidate = type
            val member = runCatching { candidate.getDeclaredField(name) }.getOrNull()
            if (member != null) return runCatching {
                member.isAccessible = true
                member.get(target)
            }.getOrNull()
            type = candidate.superclass
        }
        return null
    }
}
