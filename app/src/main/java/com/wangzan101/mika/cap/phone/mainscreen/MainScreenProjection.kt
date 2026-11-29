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
 * 授权是用户在设置 › 后台能力 / 设置 › 高级 › VNC 里同意一次、由系统弹出的录屏对话框给的;拿到后常驻保持,
 * 进程活着期间(持投影的前台服务和无障碍服务一起把进程留在后台,见 [ProjectionHolder])关屏、切后台、任务反复用都不用再授。
 *
 * 授权票据是系统交到进程里的一张 Binder,只能跟着进程活:落盘存不下来,手机重启、进程被杀后系统一律要重新同意
 * (安卓 9/10/13/14 的 MediaProjectionManager.getMediaProjection 源码都是 Intent 里没有票据就返回 null,
 * 早前「落盘还原」在各版本上从未成功过)。所以落盘只记一件事:「用户同意过录屏」([consentedBefore])——
 * 进程重新起来后用户一打开 Mika,[com.wangzan101.mika.vnc.VncController] 据此把系统的录屏框直接弹回来,点一下就恢复。
 */
object MainScreenProjection {
    private const val TAG = "MikaMainScreen"

    @Volatile private var projection: MediaProjection? = null
    private val _active = MutableStateFlow(false)

    /** 授权状态的现值与变化流:设置页和系统状态汇总跟着它刷新。 */
    val activeChanges: StateFlow<Boolean> = _active.asStateFlow()

    private fun manager(context: Context): MediaProjectionManager =
        context.getSystemService(MediaProjectionManager::class.java)

    /** 录屏是否已授权、还活着(票据只跟着进程活,见类说明)。 */
    fun active(): Boolean = projection != null

    /** 系统的录屏授权对话框 intent;从界面里的 Activity Result Launcher 发出去。 */
    fun consentIntent(context: Context): Intent = manager(context).createScreenCaptureIntent()

    /** 用户同意了录屏:接住投影并常驻,记下「同意过」;重复调用不叠加。 */
    fun start(context: Context, resultCode: Int, data: Intent) {
        if (projection != null) return
        val p = runCatching { manager(context.applicationContext).getMediaProjection(resultCode, data) }.getOrNull()
        if (p == null) {
            Log.w(TAG, "media projection denied or unavailable")
            return
        }
        projection = p
        _active.value = true
        watch(p)
        markConsented(context)
        Log.i(TAG, "media projection active")
        // 这一刻 App 必在前台(系统授权框刚关):趁合法把持投影的前台服务拉起来,授权期内一直持着
        ProjectionHolder.held(context)
    }

    /** 撤掉授权(设置页里主动关):投影收掉、前台服务跟着收;「同意过」的记录由调用方决定清不清([clearSaved])。 */
    fun stop() {
        projection?.let { runCatching { it.stop() } }
        projection = null
        _active.value = false
        ProjectionHolder.dropped()
        Log.i(TAG, "media projection stopped")
    }

    /**
     * 用户以前同意过录屏(与此刻授权还在不在无关,那是 [active] 的事):进程重新起来后打开 App 时据此把系统录屏框弹回来。
     * 在设置里主动撤了授权就是 false。系统自己收走投影(停录屏、前台服务被杀)时记录留着,下次打开照常弹回来。
     */
    fun consentedBefore(context: Context): Boolean = runCatching {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getInt(KEY_CONSENTED, 0) != 0 || prefs.getInt(KEY_RESULT, 0) != 0
    }.getOrDefault(false)

    /** 给 [MainScreenShell]/VNC 捕获建镜像屏用;没授权时为 null。 */
    internal fun projection(): MediaProjection? = projection

    /** 用户主动撤了授权:「同意过」的记录一起清掉,打开 App 时不再把录屏框弹回来。 */
    fun clearSaved(context: Context) = clear(context)

    /** 系统收走投影(用户在系统里停了录屏、别的 App 抢了录屏等)时把状态如实改回「没授权」,界面和任务都据此走。 */
    private fun watch(p: MediaProjection) {
        runCatching {
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (projection === p) {
                        projection = null
                        _active.value = false
                        ProjectionHolder.dropped()
                        Log.i(TAG, "media projection stopped by the system")
                    }
                }
            }, null)
        }
    }

    // ---- 「同意过」记录(沿用 VNC 早前的存储;老版本存过的 result_code 非 0 也算同意过,升级后不丢) ----

    private fun markConsented(context: Context) {
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY_CONSENTED, 1)
                .apply()
        }
    }

    private fun clear(context: Context) {
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        }
    }

    private const val PREFS = "vnc_projection"
    private const val KEY_CONSENTED = "consented"
    /** 老版本的「授权数据」记录:只剩判断「同意过」的用处。 */
    private const val KEY_RESULT = "result_code"
}
