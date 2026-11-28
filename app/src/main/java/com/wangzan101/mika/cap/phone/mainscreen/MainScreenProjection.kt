package com.wangzan101.mika.cap.phone.mainscreen

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 主屏通道用的录屏授权(MediaProjection)单例:安卓 12 以下的设备没有无线调试时,
 * 手机 App 操作改在主屏进行——画面经录屏镜像读回来、输入经无障碍手势下发(见 [MainScreenShell]);
 * VNC 远程桌面也共用这一份授权,不再弹第二次框。
 *
 * 授权是用户在设置 › 后台能力 / 设置 › 高级 › VNC 里同意一次、由系统弹出的录屏对话框给的;拿到后常驻保持
 * (MediaProjection 的授权不落盘,重启后要再授一次,授权页会说明)。
 */
object MainScreenProjection {
    private const val TAG = "MikaMainScreen"

    @Volatile private var projection: MediaProjection? = null
    private val _active = MutableStateFlow(false)

    /** 授权状态的现值与变化流:设置页和系统状态汇总跟着它刷新。 */
    val activeChanges: StateFlow<Boolean> = _active.asStateFlow()

    private fun manager(context: Context): MediaProjectionManager =
        context.getSystemService(MediaProjectionManager::class.java)

    /** 录屏是否已授权、还活着。 */
    fun active(): Boolean = projection != null

    /** 系统的录屏授权对话框 intent;从界面里的 Activity Result Launcher 发出去。 */
    fun consentIntent(context: Context): Intent = manager(context).createScreenCaptureIntent()

    /** 用户同意了录屏:接住投影并常驻;重复调用不叠加。 */
    fun start(context: Context, resultCode: Int, data: Intent) {
        if (projection != null) return
        val p = runCatching { manager(context.applicationContext).getMediaProjection(resultCode, data) }.getOrNull()
        if (p == null) {
            Log.w(TAG, "media projection denied or unavailable")
            return
        }
        projection = p
        _active.value = true
        Log.i(TAG, "media projection active")
    }

    /** 撤掉授权(设置页里主动关)。 */
    fun stop() {
        projection?.let { runCatching { it.stop() } }
        projection = null
        _active.value = false
        Log.i(TAG, "media projection stopped")
    }

    /** 给 [MainScreenShell] 建镜像主屏的虚拟显示用;必须在 [active] 时调用。 */
    internal fun projection(): MediaProjection? = projection
}
