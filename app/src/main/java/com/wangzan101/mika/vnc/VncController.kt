package com.wangzan101.mika.vnc

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.wangzan101.mika.cap.phone.mainscreen.MainScreenProjection

/**
 * VNC 的启停编排:界面、录屏授权回调、开机自启都找它,不直接碰 [VncService]。
 *
 * 关键的一条:**用户同意录屏的那一刻,开着的 VNC 立刻拉起来**——授权给 AI 和 VNC 用的是同一份,
 * 不用再点第二次;反过来授权被撤(用户在设置里关掉、或系统收回)时整个 VNC 停下。
 *
 * 录屏票据只能跟着进程活,手机重启、进程被杀后系统一律要重新同意(各安卓版本皆然,落盘还原不了)。
 * 自动化走到头的一步是 [promptConsentOnOpen]:进程重新起来后用户一打开 Mika,VNC 开着、或以前同意过录屏,
 * 系统的录屏框就直接弹回来,点一下「开始」远程桌面和主屏通道同时恢复;这一刻 App 在前台,
 * 持投影的前台服务、VNC 服务都合法地拉起来。
 */
object VncController {
    private const val TAG = "MikaVnc"
    /** 界面画出来再弹:刚进前台那一刻就发起,有的系统还按「从后台发起」拦掉。 */
    private const val PROMPT_DELAY_MS = 800L
    /** 每个进程只主动提一次:用户这次取消了就不再纠缠,下次进程起来(再打开 App)再提。 */
    @Volatile private var prompted = false

    /** 用户在界面里同意了录屏:记下授权并按需自动启动 VNC。 */
    fun onProjectionGranted(context: Context, resultCode: Int, data: Intent) {
        VncProjection.start(context, resultCode, data)
        if (VncSettings.get(context).config().enabled) start(context)
    }

    /** 录屏授权没了(主动关或系统收回):VNC 停下。 */
    fun onProjectionLost(context: Context) {
        VncProjection.stop(context)
        stop(context)
    }

    /** 开机广播到了:按设置决定要不要把 VNC 拉起来(服务里会先试还原录屏授权)。 */
    fun onBoot(context: Context) {
        if (VncSettings.get(context).config().let { it.enabled && it.bootStart }) start(context)
    }

    /**
     * 启动(若未在跑);从前台界面、开机广播或进程启动发起,都走前台服务的合法入口。
     * [enable]/[port] 给「从电脑/脚本直接点亮」用:顺带把开关、端口存下来(等同在设置页改),再按它拉起。
     */
    fun start(context: Context, enable: Boolean? = null, port: Int? = null) {
        val intent = Intent(context.applicationContext, VncService::class.java)
        enable?.let { intent.putExtra(VncService.EXTRA_ENABLE, it) }
        port?.let { intent.putExtra(VncService.EXTRA_PORT, it) }
        runCatching {
            context.applicationContext.startForegroundService(intent)
        }.onFailure {
            // 安卓 12+ 不许后台起前台服务(进程被系统在后台拉回、通知动作里点开都算):留日志,这次不启动;
            // 这种时候电脑上一条 adb 命令照能点亮(见 VncService.onStartCommand 的扩展)
            android.util.Log.w("MikaVnc", "vnc start rejected: ${it.javaClass.simpleName}")
        }
    }

    /** 进程起来了(用户重新打开 App、系统把进程拉回):VNC 开着而服务没在跑就拉起来;关着的不动。 */
    fun onAppStart(context: Context) {
        if (VncSettings.get(context).config().enabled && !VncService.isRunning()) start(context)
    }

    /**
     * 界面回到前台时调:VNC 开着、或用户以前同意过录屏(主屏通道/VNC),而授权此刻没了——手机重启、进程被杀后
     * 系统一律要重新同意——就把系统的录屏框直接弹回来([launch] 由界面用 Activity Result Launcher 发出去,
     * 结果照常走 [onProjectionGranted]),不必再进设置页找。授权还活着、或从没用过录屏的,什么都不发生。
     * 每个进程只主动提一次,用户取消了不再纠缠;发不出去(界面已经关了)就把这次机会留着。
     */
    fun promptConsentOnOpen(activity: Activity, launch: (Intent) -> Unit) {
        if (prompted || VncProjection.active()) return
        if (!VncSettings.get(activity).config().enabled && !MainScreenProjection.consentedBefore(activity)) return
        prompted = true
        Handler(Looper.getMainLooper()).postDelayed({
            val gone = activity.isFinishing || activity.isDestroyed
            if (gone || VncProjection.active()) {
                if (gone) prompted = false
                return@postDelayed
            }
            runCatching { launch(VncProjection.consentIntent(activity)) }
                .onFailure {
                    prompted = false
                    android.util.Log.w(TAG, "consent prompt failed: ${it.javaClass.simpleName}")
                }
        }, PROMPT_DELAY_MS)
    }

    /** 关停。 */
    fun stop(context: Context) {
        runCatching {
            context.applicationContext.stopService(Intent(context.applicationContext, VncService::class.java))
        }
    }

    /** 配置改了:在跑就重启一遍(新端口/密码/清晰度生效),没跑就保持不动。 */
    fun settingsChanged(context: Context) {
        if (VncService.isRunning()) start(context)
    }
}
