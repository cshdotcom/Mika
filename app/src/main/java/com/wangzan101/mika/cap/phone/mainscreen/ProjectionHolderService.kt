package com.wangzan101.mika.cap.phone.mainscreen

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.wangzan101.mika.R
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.task.TaskService
import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 持住录屏投影的前台服务:安卓 10 起,App 没有 mediaProjection 类型的前台服务在跑时,
 * MediaProjection.createVirtualDisplay 会直接被系统拒(SecurityException)——主屏通道以前正是
 * 只拿投影就建镜像,在安卓 10/11/12/13 的机器上「AI 打不开应用、看不到屏幕、每次都报错」的根子就在这。
 *
 * 用户一同意录屏它就起来、授权期内一直在(见 [ProjectionHolder]):趁 App 还在前台起,安卓 12+ 才让起;
 * 一直在,任务里拿用零等待,整个进程也跟着留在后台——无 Shizuku 时凭录屏+无障碍授权保活的一环。
 * 先拿到投影再进前台(34+ 按类型进前台也要投影在先),顺序与 VncService 一致。安卓 9 没有这个硬要求,不起它。
 */
class ProjectionHolderService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        TaskService.ensureChannels(this)
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val notification = Notification.Builder(this, TaskService.CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(tr(R.string.projection_holder_notif))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(TaskService.openApp(this))
            .build()
        var entered = false
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // 投影在先才进得去这个类型;投影已经没了的兜底走 specialUse,随后 [ProjectionHolder] 会把服务收掉
                val type = if (MainScreenProjection.active()) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                }
                startForeground(NOTIFICATION_ID, notification, type)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            entered = true
        }.onFailure {
            Log.w(TAG, "projection holder could not enter the foreground", it)
        }
        if (entered) {
            ProjectionHolder.onForeground()
        } else {
            // 没进成前台就不算数:如实收掉,等着的任务照实报错(见 ProjectionHolder.acquire)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        ProjectionHolder.onGone()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "MikaMainScreen"
        private const val ACTION_STOP = "stop"
        const val NOTIFICATION_ID = 31_002
    }
}

/**
 * 持投影前台服务的开关,两头用:
 * - **授权这一头**(长驻):录屏授权到手 [held] 就把服务拉起来,直到授权撤了 [dropped];
 * - **任务这一头**:AI 任务要用主屏通道前 [acquire](服务等它在跑、没在跑就拉;挂起等它真正进前台),
 *   任务结束 [release]。
 *
 * 为什么授权期常驻、而不是任务里才起:安卓 12+ 不许后台起前台服务,而这条限制只在服务记录第一次评估、
 * 之后沿用——用户刚在界面上同意录屏时 App 必在前台,这时起就一定合法;之后任务再拿用零等待。
 * 键按任务各持一份,几个任务并行互不干扰。
 */
object ProjectionHolder {
    private const val TAG = "MikaMainScreen"
    /** 等服务真正进前台:超了就当作起不来,照实抛给任务侧。 */
    private const val FOREGROUND_WAIT_MS = 8_000L

    private val lock = Any()
    /** 正在用主屏通道的任务(各持一把键)。 */
    private val tasks = mutableSetOf<String>()
    /** 录屏授权活着:服务该一直持着。 */
    private var projectionHeld = false
    private var appContext: Context? = null
    private var foreground = CompletableFuture<Unit>()
    /** 服务没进成前台就被收掉时,作废等着的票用的异常。 */
    private val died = IllegalStateException("projection holder left before entering the foreground")

    /** 安卓 10 起才需要这服务(安卓 9 没有这个硬要求,不白挂一条通知)。 */
    private fun needed(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    /** 录屏授权到手(用户刚在界面上同意了录屏):把服务拉起来并一直持着,直到授权撤了。 */
    fun held(context: Context) {
        if (!needed()) return
        synchronized(lock) {
            projectionHeld = true
            appContext = context.applicationContext
        }
        startService(context)
    }

    /** 录屏授权撤了:没有任务在用就把服务收掉。 */
    fun dropped() {
        val context = synchronized(lock) {
            projectionHeld = false
            appContext
        }
        if (context != null) stopIfIdle(context)
    }

    /** 任务要用主屏通道:登记一把键,确保服务在跑并等它真正进到前台;等不到如实抛错。
     *  任务在等的中途被取消、或服务起不来,这把键当场放掉(不然授权撤了服务也收不下)。 */
    suspend fun acquire(reason: String, context: Context) {
        if (!needed()) return
        val future = synchronized(lock) {
            tasks.add(reason)
            appContext = context.applicationContext
            foreground
        }
        if (future.isDone && !future.isCompletedExceptionally) return
        startService(context)
        var confirmed = false
        try {
            // 服务进前台了票就完成;没进成就被收掉票作废(异常完成),不用干等满时限
            withTimeoutOrNull(FOREGROUND_WAIT_MS) {
                suspendCancellableCoroutine<Unit> { cont ->
                    future.whenComplete { _, failed ->
                        if (cont.isActive) cont.resumeWith(if (failed == null) Result.success(Unit) else Result.failure<Unit>(died))
                    }
                }
            }?.let { confirmed = true }
        } finally {
            if (!confirmed) release(reason)
        }
        // 服务没进前台:如实抛错,不让任务带着「以为前台服务在」的错觉去建镜像屏
        if (!confirmed) throw IllegalStateException("projection holder foreground not confirmed")
    }

    /** 任务结束(或没起成)时调用:授权已撤、又没别的任务在用,才收服务。 */
    fun release(reason: String) {
        val context = synchronized(lock) {
            tasks.remove(reason)
            appContext
        }
        if (context != null) stopIfIdle(context)
    }

    private fun startService(context: Context) {
        val ctx = context.applicationContext
        runCatching { ctx.startForegroundService(Intent(ctx, ProjectionHolderService::class.java)) }
            .onFailure { Log.w(TAG, "projection holder start rejected: ${it.javaClass.simpleName}") }
    }

    private fun stopIfIdle(context: Context) {
        val idle = synchronized(lock) { tasks.isEmpty() && !projectionHeld }
        if (idle) runCatching { context.applicationContext.stopService(Intent(context.applicationContext, ProjectionHolderService::class.java)) }
    }

    /** 服务侧:进前台了,放行等着的任务。 */
    fun onForeground() {
        synchronized(lock) { foreground.complete(Unit) }
    }

    /** 服务侧:服务没了。之后要用的任务等的是一张新的、没完成的票,拉起来才放行;正在等的服务是没进成前台就
     *  被收掉的,手里的票当场作废(照实失败,不干等);进过前台又被收掉的而授权还在/任务还在用,补拉一次,
     *  拉不拉得动都由系统定(安卓 12+ 后台起不了,起不了就不再试,不会来回打转)。 */
    fun onGone() {
        val again = synchronized(lock) {
            val had = foreground.isDone
            if (!had) foreground.completeExceptionally(died)
            foreground = CompletableFuture()
            had && (projectionHeld || tasks.isNotEmpty())
        }
        if (again) appContext?.let { startService(it) }
    }
}
