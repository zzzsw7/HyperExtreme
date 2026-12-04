package com.frederic22.hyperextreme.hook

import android.content.Context
import android.os.ParcelFileDescriptor
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 视频景深生成（`video_segment`）—— **跑在 `com.miui.aod` 进程里**（2026-11-28）。
 *
 * ## 为什么必须是 aod（这是最终确认的原因）
 *
 * `com.xiaomi.aiservice` 有一份**包名白名单**（`/data/user/0/com.xiaomi.aiservice/shared_prefs/
 * authorize.xml`，每项是包名的加密串）：
 *
 * ```
 * com.miui.voiceassist / com.miui.contentextension / com.miui.aod /
 * com.xiaomi.aiservice / com.xiaomi.aicr / com.miui.gallery / com.android.soundrecorder
 * ```
 *
 * **`com.miui.aod` 在册**，我们的 app 不在。不在册的调用方：
 * `VideoSegmentAbility.isSupport()` 返回 false；即使绕过它硬调 `segmentByFd()`，
 * `execute()` 也会返回 specCode=0（"已提交"）然后**静默不处理、不回调**。
 *
 * ⚠️ 别再试"App 直连"：`AI_ABILITY` 虽然是 normal 权限、bind 得通，但那只是进门，
 * 真正的准入在白名单层。也不要试内部目录交换 —— `/data/user/0/<pkg>` 是 `drwx------`，
 * uid 1000 的 system_app 在 DAC 层就进不去。
 *
 * ## 交换目录为什么用外部
 *
 * `com.miui.aod` 有 `MANAGE_EXTERNAL_STORAGE: granted=true` ⇒ 能读写
 * `/storage/emulated/0/Android/data/<pkg>/files/vseg/`；App 自己也能写（外部专属目录）。
 * 这是双方**唯一**都能访问的位置。
 *
 * ## 协议
 *
 * ```
 * vseg/<token>.json           App 写 {"token","in","out"}（两个都是文件名）
 * vseg/<token>.ack            aod 用 `createNewFile()` 抢占（`O_CREAT|O_EXCL`，跨进程原子）
 * vseg/<token>_result.json    aod 写 {"token","ok","msg"}
 * vseg/<token>_in.mp4         App 复制过来的源视频
 * vseg/<token>_depth.mp4      aod 的产物（App 取走后删）
 * ```
 *
 * ## 回调语义（`FastPlayerListener.playerModeChange(mode, code, extra)`）
 *
 * 从 `BaseTemplateView.handleProduceVideoCallback` 的协程里逆出来：
 * mode 11 = 进度；**mode 12 + code 1 = 成功**；mode 12 + code 0 = 失败（`extra` 是错误码）。
 */
internal object VideoSegmentWorker {

    /**
     * 交换目录（App 与 aod 都必须能读写）。
     *
     * ⚠️ 2026-12-02 系统升级后从 `Android/data/<pkg>` 换到 **`Android/media/<pkg>`**：
     * `Android/data` 对其它应用彻底不可达（aod 即便有 `MANAGE_EXTERNAL_STORAGE` 也进不去，
     * `listFiles` 返回 null ⇒ worker 静默空转，表征是「请求写进目录但没人处理」）。
     * `Android/media` 是 Android 11+ 保留的公开区，双方都能访问。
     */
    private const val EXT_DIR =
        "/storage/emulated/0/Android/media/com.frederic22.hyperextreme/vseg"

    /** 轮询间隔。0.4s —— 比人眼感知快，又不会把待机功耗拉起来。 */
    private const val POLL_MS = 400L

    /** `.ack` 残留多久算崩溃遗留（token 唯一，正常流程几秒内就删掉）。 */
    private const val ACK_STALE_MS = 120_000L

    /** 生成超时：6 秒素材实测约 9 秒。 */
    private const val TIMEOUT_SEC = 60L

    private val started = AtomicBoolean(false)

    /** 「目录不可读」只打一次日志（400ms 一轮，全量打会刷爆）。 */
    private val noDirOnce = AtomicBoolean(false)

    /** aod 侧只装一次；主进程与 `:keyguardeditor` 各装一份，靠文件 rename 去重。 */
    fun install(loader: ClassLoader) {
        if (!started.compareAndSet(false, true)) return
        HookRuntime.log("视频景深 worker：启动轮询（${EXT_DIR}）")
        Thread({
            while (true) {
                runCatching { scan(loader) }
                    .onFailure { HookRuntime.log("视频景深 worker 异常：${it.message}") }
                runCatching { Thread.sleep(POLL_MS) }
            }
        }, "HX-VideoSegment").apply { isDaemon = true }.start()
    }

    private fun scan(loader: ClassLoader) {
        val dir = File(EXT_DIR)
        // 目录不可读时 `listFiles` 返回 null（不抛异常）—— 曾经因为这里静默空转，
        // 整整排查了一轮才知道「aod 根本看不到交换目录」。打一次日志把这件事钉死。
        if (dir.listFiles() == null) {
            if (noDirOnce.compareAndSet(false, true)) {
                HookRuntime.log("视频景深 worker：交换目录不可读 $EXT_DIR（listFiles=null）")
            }
            return
        }
        val now = System.currentTimeMillis()
        // 清残留锁：token 唯一 ⇒ 同名请求不会再来一次，超过 2 分钟的 `.ack` 只能是崩溃遗留。
        dir.listFiles { f -> f.isFile && f.name.endsWith(".ack") }?.forEach { ack ->
            if (now - ack.lastModified() > ACK_STALE_MS) runCatching { ack.delete() }
        }
        val reqs = dir.listFiles { f ->
            f.isFile && f.name.endsWith(".json") && !f.name.endsWith("_result.json")
        } ?: return
        for (req in reqs) {
            val fileToken = req.name.removeSuffix(".json")
            val ack = File(dir, "$fileToken.ack")
            // 抢占：`createNewFile()` 是 `O_CREAT|O_EXCL`，跨进程原子。
            //
            // ⚠️ **不能用 `renameTo`**（2026-12-02 系统升级后实测失效）：
            // 交换目录在 `/storage/emulated/0/Android/data/...`，走 FUSE；aod（uid 1000）和
            // 我们的 app（u0_a379）看到的是**两个视图**，rename 返回 true 但目标文件在对方
            // 视图里不存在 ⇒ `readText()` 直接 ENOENT、token 为空、请求被吞，
            // 表征就是「aod 就绪但永远超时」。
            val claimed = runCatching { ack.createNewFile() }.getOrDefault(false)
            if (!claimed) continue
            var token = ""
            val result = runCatching {
                val o = JSONObject(req.readText())
                token = o.optString("token")
                val inName = o.optString("in")
                val outName = o.optString("out")
                HookRuntime.log("视频景深：收到请求 $token（$inName）")
                require(token.isNotEmpty() && inName.isNotEmpty() && outName.isNotEmpty()) {
                    "请求字段不全"
                }
                generate(loader, File(dir, inName), File(dir, outName))
            }
            runCatching { ack.delete() }
            // 请求文件由 aod 收尾（App 侧还会再删一次，幂等）。
            runCatching { req.delete() }
            HookRuntime.log(
                "视频景深：请求 $token 结束 → " +
                    (if (result.isSuccess) "成功" else "失败：${result.exceptionOrNull()?.message}"),
            )
            writeResult(dir, token, result)
        }
    }

    private fun writeResult(dir: File, token: String, r: Result<Unit>) {
        if (token.isEmpty()) return
        val o = JSONObject()
            .put("token", token)
            .put("ok", r.isSuccess)
            .put("msg", r.exceptionOrNull()?.message ?: "")
        // ⚠️ **不能 tmp + renameTo**（2026-12-02 实测）：交换目录在 `Android/media` 上走 FUSE，
        // aod（uid 1000）与 app（u0_a257）是两个视图 —— rename 返回 true 但结果文件在 App
        // 视图里不存在，表征就是「aod 日志明明成功、App 却一直超时」。
        // 直接写目标文件；App 侧用 runCatching 解析，读到半截就 250ms 后再读一次。
        // 同样用 0666 创建：结果文件也要给 App 读（默认 0660 会 EACCES）。
        runCatching {
            val f = File(dir, "${token}_result.json")
            f.writeText(o.toString())
            runCatching { android.system.Os.chmod(f.absolutePath, 438) }
            HookRuntime.log(
                "视频景深：写结果 ${f.name} 存在=${f.isFile} 长度=${f.length()} 可读=${f.canRead()}",
            )
        }
    }

    /**
     * 调能力：`segmentByFd(源 fd, 目标 fd, listener)`。
     *
     * `segmentByFd` 是**提交即返回**，结果只从 `playerModeChange` 回调回来 ⇒ 必须 latch 等。
     */
    private fun generate(loader: ClassLoader, src: File, out: File) {
        require(src.isFile) { "源视频不存在：${src.name}" }
        // 直接写最终路径（2026-12-02）：不再 tmp + renameTo —— FUSE 上跨进程 rename 是
        // 假成功（aod 视图里有、App 视图里没有），日志显示「完成」但 App 判「产物为空」。
        runCatching { out.delete() }

        val ctx: Context = HookRuntime.appContext()
            ?: error("拿不到 aod 的 Context（反射被挡）")

        val cls = Class.forName(
            "com.xiaomi.taiyi.api.videosegment.VideoSegmentAbility", false, loader,
        )
        val ability = cls.getConstructor(Context::class.java).newInstance(ctx)
        try {
            val support = cls.getMethod("isSupport").invoke(ability) as? Boolean ?: false
            HookRuntime.log("视频景深：isSupport=$support")
            if (!support) error("aod 侧 video_segment 也不可用（isSupport=false）")

            val listenerCls = Class.forName(
                "com.xiaomi.taiyi.api.videosegment.FastPlayerListener", false, loader,
            )
            val latch = CountDownLatch(1)
            val ok = AtomicBoolean(false)
            val err = AtomicLong(0L)
            val listener = Proxy.newProxyInstance(loader, arrayOf(listenerCls)) { _, m, args ->
                if (m.name == "playerModeChange") {
                    val mode = (args?.getOrNull(0) as? Int) ?: 0
                    val code = (args?.getOrNull(1) as? Int) ?: 0
                    if (mode == 12) {
                        val extra = (args?.getOrNull(2) as? Long) ?: 0L
                        HookRuntime.log("视频景深：回调 mode=$mode code=$code extra=$extra")
                        ok.set(code == 1)
                        if (code != 1) err.set(extra)
                        latch.countDown()
                    }
                }
                // 接口返回值是 int，代理必须回一个 Int（回 null 会 NPE）。
                0
            }

            val pfdIn = ParcelFileDescriptor.open(src, ParcelFileDescriptor.MODE_READ_ONLY)
            // ⚠️ 产物必须**创建时就是 0666**（2026-12-02 实测 EACCES）：aod 与 App 在
            // `Android/media` 的 FUSE 上是两个 uid，`ParcelFileDescriptor.open` 建出来默认 0660，
            // App 读产物直接 `Permission denied`（现象：depth.mp4 明明在，报「请求失败」）。
            val pfdOut = ParcelFileDescriptor.open(
                out,
                ParcelFileDescriptor.MODE_WRITE_ONLY or
                    ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE,
            )
            // 建完立刻 0666：PFD 只能按默认 0660 建，靠 chmod 补（aod 是创建者，改得动）。
            runCatching { android.system.Os.chmod(out.absolutePath, 438) }
            try {
                val spec = cls.getMethod(
                    "segmentByFd",
                    ParcelFileDescriptor::class.java,
                    ParcelFileDescriptor::class.java,
                    listenerCls,
                ).invoke(ability, pfdIn, pfdOut, listener) as? Int ?: -1
                HookRuntime.log("视频景深：specCode=$spec，等待回调…")
                if (spec != 0) error("提交失败（specCode=$spec）")
                if (!latch.await(TIMEOUT_SEC, TimeUnit.SECONDS)) {
                    error("超时：${TIMEOUT_SEC}s 内没有回调（产物 ${out.length()} 字节）")
                }
                if (!ok.get()) error("生成失败（错误码 ${err.get()}）")
            } finally {
                runCatching { pfdIn.close() }
                runCatching { pfdOut.close() }
            }
        } finally {
            runCatching { cls.getMethod("destroy").invoke(ability) }
        }

        if (!out.isFile || out.length() <= 0L) error("产物为空")

        HookRuntime.log("视频景深：完成 ${out.name}（${out.length() / 1024} KB）")
    }
}
