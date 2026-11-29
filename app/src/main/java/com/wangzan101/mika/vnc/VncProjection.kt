package com.wangzan101.mika.vnc

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.util.Log
import com.wangzan101.mika.cap.phone.mainscreen.MainScreenProjection

/**
 * VNC 的录屏授权入口:与主屏通道共用同一份 [MainScreenProjection]——用户在设置 › 后台能力 /
 * 设置 › 高级 › VNC 里同意的录屏,AI 读画面和 VNC 桌面一起用,不弹第二次授权框;
 * 授权票据只能跟着进程活:手机重启、进程被杀后要重新同意一次(各安卓版本皆然),落盘只记「同意过」,
 * 用户重新打开 Mika 时系统录屏框自动弹回来([VncController.promptConsentOnOpen]),点一下远程桌面就恢复。
 */
object VncProjection {
    private const val TAG = "MikaVnc"

    /** 录屏授权是否还活着。 */
    fun active(): Boolean = MainScreenProjection.active()

    /** 系统的录屏授权对话框 intent(与主屏通道共用,同一弹框)。 */
    fun consentIntent(context: Context): Intent = MainScreenProjection.consentIntent(context)

    /** 用户同意了录屏:交给主屏通道常驻,记下「同意过」。 */
    fun start(context: Context, resultCode: Int, data: Intent) {
        MainScreenProjection.start(context, resultCode, data)
        Log.i(TAG, "vnc shares mainscreen projection")
    }

    /** 用户以前同意过录屏(此刻还在不在见 [active]);打开 App 时据此把录屏框弹回来。 */
    fun consentedBefore(context: Context): Boolean = MainScreenProjection.consentedBefore(context)

    /** 撤授权(设置里主动关)。 */
    fun stop(context: Context) {
        MainScreenProjection.stop()
        MainScreenProjection.clearSaved(context)
    }

    /** 给捕获层建镜像屏用。 */
    fun projection(): MediaProjection? = MainScreenProjection.projection()

    /** 最近一次「同意了录屏却拿不到投影」的真实原因(异常类名+消息);没失败过为 null。给界面如实展示。 */
    fun lastGrantFailure(): String? = MainScreenProjection.lastGrantFailure()

    /** 最近一次建/改镜像屏失败的真实原因;没失败过为 null。 */
    fun lastMirrorFailure(): String? = MainScreenProjection.lastMirrorFailure()
}
