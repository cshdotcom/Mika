package com.wangzan101.mika.vnc

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.util.Log

/**
 * VNC 的录屏授权单例(安卓九版):VNC 自己的授权入口——同意一次,授权对象常驻本进程;
 * 重启前可以把系统的授权数据存起来,开机自启时还原,不再弹一次授权框(安卓 14 起系统不再允许复用,
 * 还原失败就老实等待用户重新同意)。
 *
 * AI 任务在这条安卓九版上不走录屏;VNC 是这份授权的唯一用户。
 */
object VncProjection {
    private const val TAG = "MikaVnc"

    @Volatile private var projection: MediaProjection? = null

    private fun manager(context: Context): MediaProjectionManager =
        context.applicationContext.getSystemService(MediaProjectionManager::class.java)

    /** 录屏是否已授权、还活着。 */
    fun active(): Boolean = projection != null

    /** 系统的录屏授权对话框 intent;从界面里的 Activity Result Launcher 发出去。 */
    fun consentIntent(context: Context): Intent = manager(context).createScreenCaptureIntent()

    /** 用户同意了录屏:接住投影并常驻;把授权数据存起来供开机还原。重复调用不叠加。 */
    fun start(context: Context, resultCode: Int, data: Intent) {
        if (projection != null) return
        val granted = obtain(context, resultCode, data) ?: return
        projection = granted
        persist(context, resultCode, data)
        Log.i(TAG, "vnc media projection active")
    }

    /** 用存着的授权数据把投影还原出来;开机自启与服务启动时试一次,成不成如实返回。 */
    fun restore(context: Context): MediaProjection? {
        if (projection != null) return projection
        val saved = readSaved(context) ?: return null
        val restored = obtain(context, saved.first, saved.second) ?: run {
            clear(context)
            return null
        }
        projection = restored
        Log.i(TAG, "vnc media projection restored")
        return restored
    }

    /** 撤掉授权(设置页里主动关);存着的授权数据一并清掉。 */
    fun stop(context: Context) {
        projection?.let { runCatching { it.stop() } }
        projection = null
        clear(context)
        Log.i(TAG, "vnc media projection stopped")
    }

    /** 给捕获层建镜像屏用;必须在 [active] 时才拿得到。 */
    fun projection(): MediaProjection? = projection

    private fun obtain(context: Context, resultCode: Int, data: Intent): MediaProjection? =
        runCatching { manager(context).getMediaProjection(resultCode, data) }
            .onFailure { Log.w(TAG, "media projection denied or unavailable: ${it.javaClass.simpleName}") }
            .getOrNull()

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
