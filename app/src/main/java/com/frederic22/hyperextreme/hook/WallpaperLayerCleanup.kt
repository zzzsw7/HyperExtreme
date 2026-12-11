package com.frederic22.hyperextreme.hook

import android.os.Handler
import android.os.Looper
import android.view.SurfaceControl
import java.util.concurrent.Executor

/** 管理当前一轮挂层。摘层不依赖 GL 线程能否及时从交换缓冲返回。 */
internal class WallpaperLayerCleanup(private val label: String) {
    private val handles = linkedSetOf<SurfaceControl>()
    private var requested = 0L
    @Volatile var acceptingLayers = false
        private set

    @Synchronized fun requestStart(): Long = ++requested

    @Synchronized fun isLatest(request: Long): Boolean = requested == request

    @Synchronized fun begin(request: Long): Boolean {
        if (requested != request) return false
        acceptingLayers = true
        return true
    }

    @Synchronized fun track(surface: SurfaceControl) {
        if (!acceptingLayers) {
            surface.release()
            error("挂层已取消")
        }
        handles.add(surface)
    }

    @Synchronized fun mount(transaction: SurfaceControl.Transaction) {
        check(acceptingLayers) { "挂层已取消" }
        transaction.apply()
    }

    @Synchronized fun whileActive(block: () -> Unit) {
        if (acceptingLayers) block()
    }

    @Synchronized fun cancel() {
        requested++
        detach()
    }

    @Synchronized fun detach() {
        acceptingLayers = false
        val layers = handles.toList()
        handles.clear()
        retire(layers)
    }

    @Synchronized fun discard(layers: List<SurfaceControl>) {
        retire(layers.filter { handles.remove(it) })
    }

    private fun retire(layers: List<SurfaceControl>, attempt: Int = 1) {
        if (layers.isEmpty()) return
        runCatching {
            SurfaceControl.Transaction().use { tx ->
                for (layer in layers) if (layer.isValid) {
                    tx.setVisibility(layer, false).reparent(layer, null)
                }
                tx.addTransactionCommittedListener(Executor { main.post(it) }) {
                    layers.forEach(SurfaceControl::release)
                    HookRuntime.log("$label 停用撤层已提交（${layers.size} 层）")
                }
                tx.apply()
            }
        }.onFailure {
            HookRuntime.log("$label 撤层事务失败（第 $attempt 次）：$it")
            if (attempt < 3) main.postDelayed({ retire(layers, attempt + 1) }, 40L)
        }
    }

    companion object {
        private val main by lazy { Handler(Looper.getMainLooper()) }
    }
}

