package com.wangzan101.mika.vnc

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.util.Log
import com.wangzan101.mika.cap.phone.mainscreen.MainScreenProjection

/**
 * VNC 的录屏授权入口(增强版):**与主屏通道共用同一份 [MainScreenProjection]**——用户在
 * 设置 › 后台能力 里同意的录屏,AI 读画面和 VNC 桌面一起用,不弹第二次授权框;
 * 授权数据顺手存起来,开机自启时还原,重启后远程桌面直接恢复(安卓 14 起系统不再允许复用,如实等待重新同意)。
 *
 * 顺序:优先用主屏通道那份(它是同进程常驻的活投影);开机后主屏通道还没建时,用还原出来的独立投影先撑住 VNC,
 * 之后主屏通道再次授权也不影响(VNC 捕获拿的是当前可用的那份)。
 */
object VncProjection {
    private const val TAG = "MikaVnc"

    @Volatile private var restored: MediaProjection? = null

    private fun manager(context: Context): MediaProjectionManager =
        context.applicationContext.getSystemService(MediaProjectionManager::class.java)

    /** 录屏授权是否还活着(主屏通道那份或还原出来的那份)。 */
    fun active(): Boolean = MainScreenProjection.active() || restored != null

    /** 系统的录屏授权对话框 intent(与主屏通道共用,同一弹框)。 */
    fun consentIntent(context: Context): Intent = MainScreenProjection.consentIntent(context)

    /** 用户同意了录屏:交给主屏通道常驻,顺手把授权数据存下来供开机还原。 */
    fun start(context: Context, resultCode: Int, data: Intent) {
        MainScreenProjection.start(context, resultCode, data)
        persist(context, resultCode, data)
        Log.i(TAG, "vnc shares mainscreen projection")
    }

    /** 开机自启/服务启动时试一次还原;主屏通道已有活投影时不用还原。 */
    fun restore(context: Context): MediaProjection? {
        if (restored != null) return restored
        val saved = readSaved(context) ?: return null
        val granted = runCatching { manager(context).getMediaProjection(saved.first, saved.second) }
            .onFailure { Log.w(TAG, "projection restore failed: ${it.javaClass.simpleName}") }
            .getOrNull() ?: run {
            clear(context)
            return null
        }
        restored = granted
        Log.i(TAG, "vnc projection restored for boot")
        return granted
    }

    /** 撤授权(设置里主动关):主屏通道那份和还原出来的那份都收。 */
    fun stop(context: Context) {
        if (MainScreenProjection.active()) MainScreenProjection.stop()
        restored?.let { runCatching { it.stop() } }
        restored = null
        clear(context)
    }

    /** 给捕获层建镜像屏用;优先主屏通道那份。 */
    fun projection(): MediaProjection? = MainScreenProjection.projection() ?: restored

    private fun persist(context: Context, resultCode: Int, data: Intent) {
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY_RESULT, resultCode)
                .putString(KEY_DATA, data.toUri(Intent.URI_ANDROID_APP_SCHEME))
                .apply()
        }
    }

    private fun readSaved(context: Context): Pair<Int, Intent>? {
        return runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val code = prefs.getInt(KEY_RESULT, 0)
            val uri = prefs.getString(KEY_DATA, null)
            if (code == 0 || uri == null) null else code to Intent.parseUri(uri, Intent.URI_ANDROID_APP_SCHEME)
        }.getOrNull()
    }

    private fun clear(context: Context) {
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        }
    }

    private const val PREFS = "vnc_projection"
    private const val KEY_RESULT = "result_code"
    private const val KEY_DATA = "data_uri"
}
