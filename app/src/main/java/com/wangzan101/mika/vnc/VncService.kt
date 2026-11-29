package com.wangzan101.mika.vnc

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.wangzan101.mika.R
import com.wangzan101.mika.cap.phone.a11y.OverlaySuppression
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.task.TaskService
import java.net.NetworkInterface

/**
 * VNC 的前台服务:用户打开 VNC 后常驻,常驻通知上写着连接地址、能一键关。
 *
 * 生命周期:设置里打开 → [VncController.start];录屏授权到位时自动起;配置改动时重启一遍;
 * 开机广播按设置拉起:录屏票据跟不了重启(系统规则,各版本皆然),开机后停在「等授权」,
 * 用户一打开 App 系统录屏框就弹回来(VncController.promptConsentOnOpen),同意后立刻开始共享。
 * 被系统回收会重建(START_STICKY),重建走同一套启动逻辑。
 */
class VncService : Service() {
    private var capture: VncCapture? = null
    private var input: VncInput? = null
    private var server: VncServer? = null
    /** 上次真正重建时的清晰度与开关;密码/只看不操作这类现读项不参与比对。 */
    private var appliedScale = -1
    private var appliedEnabled = false

    override fun onCreate() {
        super.onCreate()
        stateAlive = true
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        TaskService.ensureChannels(this)
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        // 电脑经 adb、或经 Shizuku 的 shell 直接点亮/关停:--ez enable true|false(可选 --ei port 端口);
        // 不带参数就是按手机上存的开关(重新)拉起
        intent?.let { i ->
            val stored = VncSettings.get(this).config()
            val enable = if (i.hasExtra(EXTRA_ENABLE)) i.getBooleanExtra(EXTRA_ENABLE, true) else null
            val port = if (i.hasExtra(EXTRA_PORT)) i.getIntExtra(EXTRA_PORT, stored.port) else null
            if (enable != null || port != null) {
                VncSettings.get(this).save(stored.copy(enabled = enable ?: stored.enabled, port = port ?: stored.port))
            }
        }
        val config = VncSettings.get(this).config()
        // 安卓 10 起带 mediaProjection 类型的前台服务必须先拿到投影,顺序不能反:没授权先按 specialUse 进前台等着
        // startForegroundService 之后必须尽快进前台,哪怕马上要退出;系统不让进前台时也如实退出
        runCatching {
            enterForeground(VncProjection.active())
        }.onFailure {
            Log.w(TAG, "vnc service could not enter the foreground", it)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!config.enabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        rebuild(config)
        return START_STICKY
    }

    /** 按当前配置重排:先清旧的,再(授权到位时)建捕获、输入和服务器;通知随状态更新。
     *  密码、只看不动这些握手时现读的项不触发重排;端口、清晰度、开关变了才真正重建。 */
    private fun rebuild(config: VncConfig) {
        if (server != null && server?.port() == config.port && appliedScale == config.scaleShort && appliedEnabled == config.enabled) {
            return
        }
        appliedScale = config.scaleShort
        appliedEnabled = config.enabled
        teardown()
        if (!VncProjection.active()) {
            Log.i(TAG, "vnc waiting for projection consent")
            notifyWaiting(config)
            return
        }
        // 安卓 14 起:建镜像屏前必须以 mediaProjection 类型的前台服务持住投影;先换类型再建屏
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { startForeground(NOTIFICATION_ID, runningOrWaitingNotification(config), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) }
        }
        val capture = VncCapture(this, VncProjection::projection, { VncSettings.get(this).config().scaleShort })
        val input = VncInput(this, { capture.snapshot() }, { VncSettings.get(this).config().viewOnly })
        val server = VncServer(this, capture, input, { VncSettings.get(this).config() }, serverListener)
        val bound = server.start(config.port)
        this.capture = capture
        this.input = input
        this.server = server
        if (!bound) {
            Log.w(TAG, "vnc port ${config.port} busy")
            notifyPortBusy(config)
            return
        }
        stateListening = true
        statePort = config.port
        stateWaiting = false
        stateBusyPort = false
        notifyRunning(config)
        Log.i(TAG, "vnc ready on ${localAddress()}:${config.port}")
    }

    private fun teardown() {
        server?.stop()
        server = null
        capture?.release()
        capture = null
        input?.release()
        input = null
        stateListening = false
        stateWaiting = false
        stateBusyPort = false
        stateVerified = false
        OverlaySuppression.release(CLIENTS_REASON)
    }

    /** 服务端的事:端口真实可连核实过了(自检读回了握手横幅)、客户端数变了(有客户端在,胶囊等浮层躲出录屏画面)。 */
    private val serverListener = object : VncServer.Listener {
        override fun onListenVerified(port: Int, verified: Boolean) {
            stateVerified = verified
            if (verified) Log.i(TAG, "vnc port $port verified reachable") else Log.w(TAG, "vnc port $port NOT reachable")
        }

        override fun onClients(count: Int) {
            // 有远程客户端连着 = 正在录屏共享:胶囊/口袋守护从画面里退场,免得挡住要看的界面(死循环的根子)
            if (count > 0) OverlaySuppression.claim(CLIENTS_REASON) else OverlaySuppression.release(CLIENTS_REASON)
        }
    }

    // ---- 通知 ----

    /** 进前台:安卓 34+ 才能按类型进(授权到位时 mediaProjection、没到位 specialUse);
     *  更早的系统走两参(系统按清单里的类型算,与 App 里其它服务同一套,实测过的安全路径)。 */
    private fun enterForeground(projectionActive: Boolean) {
        val notification = baseNotification(R.string.vnc_notif_waiting, R.string.vnc_notif_waiting_body)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val type = if (projectionActive) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            startForeground(NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    /** 换类型时用的通知:还没建监听前先用占位文本,下一拍 rebuild 会换成真实状态。 */
    private fun runningOrWaitingNotification(config: VncConfig): Notification =
        baseNotification(R.string.vnc_notif_title, R.string.vnc_notif_waiting_body)

    private fun notifyWaiting(config: VncConfig) {
        stateWaiting = true
        stateBusyPort = false
        stateListening = false
        statePort = config.port
        notify(baseNotification(R.string.vnc_notif_waiting, R.string.vnc_notif_waiting_body))
    }

    private fun notifyPortBusy(config: VncConfig) {
        stateBusyPort = true
        statePort = config.port
        notify(baseNotification(R.string.vnc_notif_title, R.string.vnc_notif_port_busy, config.port.toString()))
    }

    private fun notifyRunning(config: VncConfig) {
        val address = localAddress() ?: "127.0.0.1"
        notify(baseNotification(R.string.vnc_notif_title, R.string.vnc_notif_body, "$address:${config.port}"))
    }

    private fun baseNotification(title: Int, body: Int, arg: String? = null): Notification {
        val open = TaskService.openApp(this)
        val off = PendingIntent.getService(
            this, 1, Intent(this, VncService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = if (arg == null) tr(body) else tr(body, arg)
        return Notification.Builder(this, TaskService.CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(tr(title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, tr(R.string.vnc_turn_off), off).build())
            .build()
    }

    private fun notify(notification: Notification) {
        runCatching {
            getSystemService(android.app.NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
        }
    }

    override fun onDestroy() {
        teardown()
        runCatching { getSystemService(android.app.NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
        stateAlive = false
        super.onDestroy()
    }

    companion object {
        private const val TAG = "MikaVnc"
        private const val ACTION_STOP = "stop"
        /** adb/shell 直接点亮用的两个 intent 扩展(见 onStartCommand)。 */
        const val EXTRA_ENABLE = "enable"
        const val EXTRA_PORT = "port"
        const val NOTIFICATION_ID = 31_001
        /** 悬浮窗避让录屏的理由键:有 VNC 客户端连着。 */
        private const val CLIENTS_REASON = "vnc-clients"

        @Volatile private var stateAlive = false
        @Volatile private var stateListening = false
        @Volatile private var stateWaiting = false
        @Volatile private var stateBusyPort = false
        @Volatile private var stateVerified = false
        @Volatile private var statePort = VncSettings.DEFAULT_PORT

        /** 服务进程活着(不代表监听中)。 */
        fun isRunning(): Boolean = stateAlive

        /** 端口自检通过:127.0.0.1 真连上并读回了握手横幅,不是只挂在「监听中」。 */
        fun verifiedListening(): Boolean = stateVerified

        /**
         * 本机能用来连接的全部 IPv4,按「照着连得上的把握」排:Wi-Fi(wlan)最前,其余局域网接口(以太网/USB/热点)随后,
         * 蜂窝(rmnet 等)与隧道(VPN)最后——蜂窝的 10.x 也是「局域网地址」,以前常抢在 Wi-Fi 前面,照着连不上。一台都没有时为空。
         */
        fun localAddresses(): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces().asSequence()
                .filter { runCatching { it.isUp }.getOrDefault(true) }
                .flatMap { nic ->
                    val rank = addressRank(nic)
                    nic.inetAddresses.asSequence()
                        .filter { !it.isLoopbackAddress && it is java.net.Inet4Address }
                        .map { rank to it.hostAddress!! }
                }
                .sortedBy { it.first }
                .map { it.second }
                .distinct()
                .toList()
        }.getOrDefault(emptyList())

        /** 接口优先级:0 = Wi-Fi,1 = 其余局域网接口,2 = 蜂窝,3 = 隧道/VPN。 */
        private fun addressRank(nic: NetworkInterface): Int {
            val name = nic.name.lowercase()
            return when {
                name.startsWith("wlan") -> 0
                name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("pdp") || name.startsWith("seth") -> 2
                name.startsWith("tun") || name.startsWith("tap") || name.startsWith("ppp") || name.startsWith("vpn") || name.startsWith("ipsec") -> 3
                else -> 1
            }
        }

        /** 给界面显示/复制用:首选地址加端口。 */
        fun addressSummary(port: Int): String = localAddresses().firstOrNull()?.let { "$it:$port" } ?: "127.0.0.1:$port"

        private fun localAddress(): String? = localAddresses().firstOrNull()

        /** 给设置界面的一行摘要。 */
        fun summary(): String? {
            if (!stateAlive) return null
            return when {
                stateBusyPort -> tr(R.string.vnc_port_busy)
                stateWaiting -> tr(R.string.vnc_status_waiting)
                stateListening -> tr(R.string.vnc_status_listening, statePort)
                else -> null
            }
        }
    }
}
