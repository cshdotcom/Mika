package com.wangzan101.mika.cap.phone.mainscreen

import android.content.Context
import android.content.Intent
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.util.Log
import android.view.Surface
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
 *
 * 安卓 14 起 MediaProjection 令牌**只允许建一次虚拟屏**:同一令牌第二次 createVirtualDisplay 直接
 * SecurityException(官方文档明文)。所以镜像屏在这里做成单例——第一次建,之后转屏/换消费者只
 * [VirtualDisplay.resize] + 换 Surface,绝不重建;[MainScreenShell] 和 VNC 的捕获层都经 [mirrorInto] 走同一块。
 * 各步的真实失败原因记在 [lastGrantFailure]/[lastMirrorFailure] 里给界面如实展示,不再让用户对着「等待授权」猜。
 */
object MainScreenProjection {
    private const val TAG = "MikaMainScreen"

    @Volatile private var projection: MediaProjection? = null
    private val _active = MutableStateFlow(false)

    /** 授权状态的现值与变化流:设置页和系统状态汇总跟着它刷新。 */
    val activeChanges: StateFlow<Boolean> = _active.asStateFlow()

    /** 最近一次「同意了录屏却拿不到投影」的真实原因(异常类名+消息);拿到过投影后为 null。给界面/诊断用。 */
    @Volatile private var grantFailure: String? = null

    /** 最近一次建/改镜像屏失败的真实原因;成功后为 null。给界面/诊断用。 */
    @Volatile private var mirrorFailure: String? = null

    // 镜像屏单例:整个进程同一时刻只有这一块,见类说明(安卓 14+ 令牌单次)。
    private val mirrorLock = Any()
    private var mirror: VirtualDisplay? = null

    private fun manager(context: Context): MediaProjectionManager =
        context.getSystemService(MediaProjectionManager::class.java)

    /** 录屏是否已授权、还活着(票据只跟着进程活,见类说明)。 */
    fun active(): Boolean = projection != null

    /** 系统的录屏授权对话框 intent;从界面里的 Activity Result Launcher 发出去。 */
    fun consentIntent(context: Context): Intent = manager(context).createScreenCaptureIntent()

    /** 用户同意了录屏:接住投影并常驻,记下「同意过」;重复调用不叠加。 */
    fun start(context: Context, resultCode: Int, data: Intent) {
        if (projection != null) return
        val p = try {
            manager(context.applicationContext).getMediaProjection(resultCode, data)
        } catch (t: Throwable) {
            // 死活「授不了」的真实原因就在这:SecurityException(票据被用过/前后台限制)、
            // IllegalStateException(投屏已在别处开始)等,如实记下给界面展示
            grantFailure = failureText(t)
            Log.w(TAG, "media projection grant failed: $grantFailure")
            null
        }
        if (p == null) {
            if (grantFailure == null) grantFailure = "getMediaProjection returned null"
            Log.w(TAG, "media projection denied or unavailable: $grantFailure")
            return
        }
        grantFailure = null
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
        releaseMirror()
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

    /** 最近一次授权拿到手却建不了投影的真实原因;没有失败过为 null。 */
    fun lastGrantFailure(): String? = grantFailure

    /** 最近一次建/改镜像屏失败的真实原因;没有失败过为 null。 */
    fun lastMirrorFailure(): String? = mirrorFailure

    /**
     * 把主屏镜像进调用方的 Surface:**整个进程共用同一块镜像屏**(安卓 14+ 一个投影令牌只许建一次虚拟屏)。
     * 第一次调用建屏;之后(转屏、VNC 与主屏通道先后用)只 resize + 换 Surface,不重建——同一令牌第二次
     * createVirtualDisplay 在安卓 14+ 是 SecurityException,老版本也浪费。
     * 返回 null 表示成功;失败返回真实原因(给界面展示)。还没授权时返回「无录屏授权」。
     */
    internal fun mirrorInto(surface: Surface, width: Int, height: Int, dpi: Int): String? {
        val p = projection ?: return "no media projection"
        synchronized(mirrorLock) {
            val existing = mirror
            if (existing != null) {
                return try {
                    existing.resize(width, height, dpi)
                    existing.surface = surface
                    mirrorFailure = null
                    null
                } catch (t: Throwable) {
                    mirrorFailure = failureText(t)
                    Log.w(TAG, "mirror resize failed: $mirrorFailure")
                    mirrorFailure
                }
            }
            val created = createMirrorDisplay(p, surface, width, height, dpi)
            if (created == null) {
                Log.w(TAG, "cannot create mirror display: $mirrorFailure")
                return mirrorFailure ?: "createVirtualDisplay failed"
            }
            mirror = created
            mirrorFailure = null
            return null
        }
    }

    /** 镜像屏当前的 Surface 还给系统(置 null),镜像屏本身留着——令牌已花掉,安卓 14+ 不能再建第二块。
     *  主屏通道的任务结束时调它;镜像空闲出来的这一刻通知关注者([watchMirror],VNC 的捕获层据此把
     *  镜像对回自己的读帧面——事件驱动,不靠「没新帧」轮询去猜,静态屏幕不会误判成断流)。 */
    internal fun detachMirror() {
        synchronized(mirrorLock) { runCatching { mirror?.surface = null } }
        mainScreenTaskUsingMirror = false
        mirrorWatchers.forEach { runCatching(it) }
    }

    /** 主屏通道(AI 任务)正在用镜像屏:VNC 此时不去抢,等任务结束的 detach 事件再回收。 */
    @Volatile internal var mainScreenTaskUsingMirror = false

    private val mirrorWatchers = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /** 想知道「镜像被还回来」的人(VNC 捕获层):每次 [detachMirror] 后回调一次。 */
    internal fun watchMirror(callback: () -> Unit) {
        mirrorWatchers += callback
    }

    /** 不再关注(捕获释放时),避免手里留着失效回调。 */
    internal fun unwatchMirror(callback: () -> Unit) {
        mirrorWatchers -= callback
    }

    /** 投影收走(用户撤授权/系统收走)时镜像屏一并放掉:令牌作废,下一轮授权从新令牌重新建。 */
    private fun releaseMirror() {
        synchronized(mirrorLock) {
            runCatching { mirror?.release() }
            mirror = null
            mirrorFailure = null
        }
    }

    /** 用户主动撤了授权:「同意过」的记录一起清掉,打开 App 时不再把录屏框弹回来。 */
    fun clearSaved(context: Context) = clear(context)

    /** 系统收走投影(用户在系统里停了录屏、别的 App 抢了录屏等)时把状态如实改回「没授权」,界面和任务都据此走。 */
    private fun watch(p: MediaProjection) {
        // registerCallback 是安卓 14 起才有的方法;更早的系统没有它(反射式调用只会白抛
        // NoSuchMethodError/NoClassDefFoundError)。这里显式分版本,12-13 收走投影由界面
        // 的 active 状态与下一次使用时报出来,不再依赖这段回调。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        runCatching {
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (projection === p) {
                        releaseMirror()
                        projection = null
                        _active.value = false
                        ProjectionHolder.dropped()
                        Log.i(TAG, "media projection stopped by the system")
                    }
                }
            }, null)
        }
    }

    /** 经反射建镜像主屏的虚拟屏:compileSdk 36 挪走了旧的七参重载、新的八参要安卓 14+,按运行时实际方法来。 */
    private fun createMirrorDisplay(
        projection: MediaProjection,
        surface: Surface,
        width: Int,
        height: Int,
        dpi: Int,
    ): VirtualDisplay? = try {
        val callback = VirtualDisplay.Callback::class.java
        val handler = Handler::class.java
        val intT = Int::class.javaPrimitiveType
        val old = runCatching {
            projection.javaClass.getMethod(
                "createVirtualDisplay", String::class.java, intT, intT, intT, Surface::class.java, callback, handler,
            )
        }.getOrNull()
        if (old != null) {
            old.invoke(projection, "mika-mirror", width, height, dpi, surface, null, null) as VirtualDisplay
        } else {
            val newSignature = projection.javaClass.getMethod(
                "createVirtualDisplay", String::class.java, intT, intT, intT, intT, Surface::class.java, callback, handler,
            )
            newSignature.invoke(
                projection, "mika-mirror", width, height, dpi,
                android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null,
            ) as VirtualDisplay
        }
    } catch (t: Throwable) {
        mirrorFailure = failureText(t)
        null
    }

    private fun failureText(t: Throwable): String =
        "${t.javaClass.simpleName}: ${t.message?.take(160) ?: "no message"}"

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
