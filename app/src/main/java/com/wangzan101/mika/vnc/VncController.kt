package com.wangzan101.mika.vnc

import android.content.Context
import android.content.Intent

/**
 * VNC 的启停编排:界面、录屏授权回调、开机自启都找它,不直接碰 [VncService]。
 *
 * 关键的一条:**用户同意录屏的那一刻,开着的 VNC 立刻拉起来**——授权给 AI 和 VNC 用的是同一份,
 * 不用再点第二次;反过来授权被撤(用户在设置里关掉、或系统收回)时整个 VNC 停下。
 */
object VncController {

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

    /** 启动(若未在跑);从前台界面或开机广播发起,都走前台服务的合法入口。 */
    fun start(context: Context) {
        runCatching {
            context.applicationContext.startForegroundService(Intent(context.applicationContext, VncService::class.java))
        }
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
