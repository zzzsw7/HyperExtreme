package com.frederic22.hyperextreme.data

/**
 * 用 root 把 `com.miui.aod` 主进程**叫醒**（2026-11-29）。
 *
 * ## 为什么需要
 *
 * 视频景深只能借 aod 的身份算（包名白名单 + `libSEGModel.so`），而我们从 App 发起时它
 * 多半是 cached（adj 900+，实测广播拉起后是 **905**），很容易在 9 秒的计算里被回收。
 *
 * ## 为什么是「发广播」而不是 bind / provider
 *
 * 实测两条更"直接"的路都被堵死：
 * * `bind .doze.DozeServicePluginImpl` —— manifest 里 `exported=true`、无 process 属性，
 *   但那个类**不在 MIUIAod.apk 的 dex 里**（它是 SystemUI plugin 框架的占位声明，真实现在
 *   plugin 独立 classloader）⇒ 系统按 manifest 实例化 → `ClassNotFoundException` → **aod 崩**；
 * * `SettingsSearchProvider` / `settings` provider query —— 返回空 cursor，`ps` 里始终没进程。
 *
 * `com.miui.aod/.theme.ThemeReceiver` 要 `miui.permission.USE_INTERNAL_GENERAL_API`，
 * 普通 app 发不进去；但 **uid 0 拥有全部权限** ⇒ `su -c am broadcast` 能正常投递，
 * 且**完全无 UI**（实测拉起后 `pid=… uid=system`，进程稳定）。
 *
 * ## 边界
 *
 * ⚠️ **叫醒 ≠ 按住**：`/proc/<pid>/oom_score_adj` 属于 AMS 管理，即使 root（本机 `u:r:ksu:s0`）
 * 写也是 `Permission denied`，`setenforce 0` 也放不开 ⇒ **压不了 adj**。
 * 所以调用方必须配合「多轮重试」：进程被杀就再叫一次、重发请求。
 */
internal object AodKeepAlive {

    private const val PKG = "com.miui.aod"
    private const val RECEIVER = "com.miui.aod/com.miui.aod.theme.ThemeReceiver"
    private const val ACTION = "com.android.thememanager.AOD_CHANGED"

    /** 主进程是否在跑。 */
    fun isRunning(): Boolean = runCatching {
        RootShell.run("pidof $PKG", 5).output.trim().isNotEmpty()
    }.getOrDefault(false)

    /** root 发广播把主进程拉起（无 UI）。 */
    fun wake(): Boolean = runCatching {
        RootShell.run("am broadcast -a $ACTION -n $RECEIVER", 8).ok
    }.getOrDefault(false)

    /**
     * 确保主进程就位：已经在跑就直接返回，否则广播拉起并等它就绪。
     *
     * @param timeoutMs 拉起后等进程出现的上限（实测 200~600ms 就够）。
     */
    fun ensure(timeoutMs: Long = 1_500L): Boolean {
        if (isRunning()) return true
        if (!wake()) return false
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (isRunning()) return true
            Thread.sleep(120)
        }
        return isRunning()
    }
}
