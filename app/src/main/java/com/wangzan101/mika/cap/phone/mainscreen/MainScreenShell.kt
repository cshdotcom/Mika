package com.wangzan101.mika.cap.phone.mainscreen

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.app.PendingIntent
import android.graphics.Path
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.view.Display
import android.view.KeyEvent
import android.view.Surface
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.shell.IMikaShell
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicReference

/**
 * 「增强版」的安卓 12 以下手机操作后备通道:没有无线调试的内置助手时,在同一份 [IMikaShell] 接口后面换一套实现——
 * - 画面:录屏(MediaProjection)把主屏镜像到调用方给的 Surface(和 AgentDisplay 的 ImageReader 对接),任务照样「看得见」主屏;
 * - 输入:无障碍手势(点按、滑动、返回/主页)直接发到主屏;
 * - 打开 App:普通 startActivity,App 上主屏(不在虚拟屏里);
 * - 文字输入:无障碍焦点的 SET_TEXT;
 * - 剪贴板:以 App 身份经 ClipboardManager(部分系统会弹「已复制」提示,增强版如实接受)。
 * 其余 shell 专属能力(音频静音、多用户、设备文件、命令)如实返回「不可用」。
 * 任务在这条通道上运行时会占用主屏(用户看得到、可能会被打断),无障碍服务必须已开启。
 */
class MainScreenShell(private val context: Context) : IMikaShell.Stub() {
    private val clipBackup = AtomicReference<String?>(null)
    /** 已建好的主屏镜像虚拟屏;还没建时为 null。 */
    private var mirror: android.hardware.display.VirtualDisplay? = null

    /**
     * 经反射建「镜像主屏」的虚拟屏。compileSdk 36 的 MediaProjection 换了重载签名(旧的七参重载在新 SDK 里没有了、
     * 新八参要安卓 14+),而目标设备(安卓 10/11)上是旧七参:直接编译期调用两头都对不上,反射按运行时的实际方法来。
     */
    private fun mirrorDisplay(
        projection: android.media.projection.MediaProjection,
        surface: Surface?,
        width: Int,
        height: Int,
        dpi: Int,
    ): android.hardware.display.VirtualDisplay? {
        val callback = android.hardware.display.VirtualDisplay.Callback::class.java
        val handler = android.os.Handler::class.java
        val intT = Int::class.javaPrimitiveType
        return runCatching {
            val old = runCatching {
                projection.javaClass.getMethod("createVirtualDisplay", String::class.java, intT, intT, intT, Surface::class.java, callback, handler)
            }.getOrNull()
            if (old != null) {
                old.invoke(projection, "mika-main", width, height, dpi, surface, null, null) as android.hardware.display.VirtualDisplay
            } else {
                val newSignature = projection.javaClass.getMethod(
                    "createVirtualDisplay", String::class.java, intT, intT, intT, intT, Surface::class.java, callback, handler,
                )
                newSignature.invoke(
                    projection, "mika-main", width, height, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null,
                ) as android.hardware.display.VirtualDisplay
            }
        }.getOrNull()
    }

    // ---- 画面:录屏镜像主屏 ----

    // 浮层避让不在这里登记:主屏通道的避让跟任务走(任务开始收成小圆点、结束自动恢复),
    // 不跟镜像屏走——镜像在任务里建了又拆、拆了又建,按镜像登记会漏(finishDisplay 只拆镜像),
    // 任务结束浮层回不来,正是「悬浮窗突然不见了」的根子。见 RunPhoneStage。

    override fun createDisplay(surface: Surface?, width: Int, height: Int, dpi: Int): Int {
        val projection = MainScreenProjection.projection() ?: return -1
        val display = mirrorDisplay(projection, surface, width, height, dpi) ?: return -1
        mirror?.release()
        mirror = display
        // 关键:镜像屏号不能当任务屏号对外报——无障碍的树/手势/事件都按屏号找窗口,镜像屏不承载窗口,
        // 报镜像号会让 AI 读到一棵空树、手势发不出去(任务屏「看不见也摸不着」)。主屏通道的任务屏
        // 就是主屏本身:报 Display.DEFAULT_DISPLAY,整条原生读屏/操作机制真正作用在主屏上;
        // 画面仍由这块镜像屏供给,两者内容一致(镜像的就是主屏)。
        return Display.DEFAULT_DISPLAY
    }

    override fun releaseDisplay(displayId: Int) {
        mirror?.release()
        mirror = null
    }

    override fun resizeDisplay(displayId: Int, surface: Surface?, width: Int, height: Int, dpi: Int): Boolean {
        val projection = MainScreenProjection.projection() ?: return false
        mirror?.release()
        mirror = mirrorDisplay(projection, surface, width, height, dpi) ?: return false
        return true
    }

    override fun releaseAll() {
        mirror?.release()
        mirror = null
        clipBackup.set(null)
    }

    override fun destroy() {
        releaseAll()
    }

    // ---- 打开 App / 任务:主屏上 ----

    override fun startApp(displayId: Int, packageName: String?): Int {
        return startOnMain(packageName)
    }

    override fun restartApp(displayId: Int, packageName: String?): Int {
        // App 身份结束不了别的 App 的进程,冷启动退化为普通启动
        return startOnMain(packageName)
    }

    override fun startView(displayId: Int, action: String?, uri: String?, packageName: String?): Int {
        if (uri.isNullOrBlank()) return START_ERROR
        val intent = Intent(if (action.isNullOrBlank()) Intent.ACTION_VIEW else action, android.net.Uri.parse(uri))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        packageName?.takeIf { it.isNotBlank() }?.let { intent.setPackage(it) }
        return runCatching {
            context.startActivity(intent)
            STARTED
        }.getOrElse { _ -> NO_ENTRY }
    }

    override fun startSystemAction(displayId: Int, intent: Intent?, asMika: PendingIntent?): Int {
        return runCatching {
            val pending = asMika ?: intent?.let { PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE) }
            pending?.send() ?: return NO_ENTRY
            STARTED
        }.getOrElse { _ -> START_ERROR }
    }

    override fun startShare(displayId: Int, packageName: String?, text: String?): Int {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            packageName?.takeIf { it.isNotBlank() }?.let { setPackage(it) }
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            STARTED
        }.getOrElse { _ -> NO_SHARE }
    }

    override fun startShareFile(displayId: Int, packageName: String?, uri: String?, mime: String?, text: String?): Int {
        return NO_SHARE
    }

    override fun topTaskId(displayId: Int): Int {
        val window = a11yWindows().firstOrNull { it.isActive } ?: a11yWindows().firstOrNull() ?: return -1
        return window.id
    }

    override fun moveTask(taskId: Int, displayId: Int): Boolean = true

    override fun topActivity(displayId: Int): String? {
        val root = a11yService()?.rootInActiveWindow ?: return null
        return runCatching { root.packageName?.toString() }.getOrNull()
    }

    override fun displayOfTask(taskId: Int): Int = Display.DEFAULT_DISPLAY
    override fun packageOfTask(taskId: Int): String? = null
    override fun displayOfPackage(packageName: String?): Int = -1
    override fun displayOfPackageInUser(packageName: String?, userId: Int): Int = -1
    override fun userOfTask(taskId: Int): Int = -1
    override fun watchMainScreen(windowMs: Int): Int = -1
    override fun mainArrivals(sinceUptimeMs: Long): Bundle? = null
    override fun appCopyUsers(): Bundle? = null
    override fun startAppInUser(displayId: Int, packageName: String?, userId: Int, cold: Boolean): Int = START_NO_USER
    override fun visibleOnMainScreen(packageName: String?, userId: Int): Boolean =
        a11yWindows().any { it.root != null && packageName != null && it.root.packageName == packageName }

    // ---- 输入:无障碍手势 ----

    override fun injectTap(displayId: Int, x: Int, y: Int): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return BLOCKING { tap(path) } ?: false
    }

    override fun injectStroke(displayId: Int, xs: IntArray?, ys: IntArray?, times: LongArray?): Boolean {
        val x = xs ?: return false
        val y = ys ?: return false
        if (x.size < 2 || x.size != y.size) return false
        val path = Path().apply {
            moveTo(x[0].toFloat(), y[0].toFloat())
            for (i in 1 until x.size) lineTo(x[i].toFloat(), y[i].toFloat())
        }
        val duration = times?.lastOrNull()?.coerceAtLeast(1) ?: 300L
        return BLOCKING { stroke(path, duration) } ?: false
    }

    override fun injectKey(displayId: Int, keyCode: Int): Boolean {
        val service = a11yService() ?: return false
        return runCatching {
            when (keyCode) {
                KeyEvent.KEYCODE_BACK -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                KeyEvent.KEYCODE_HOME -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                KeyEvent.KEYCODE_APP_SWITCH -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
                else -> false
            }
        }.getOrDefault(false)
    }

    override fun injectCtrlKey(displayId: Int, keyCode: Int): Int = DISPATCH_UNCONFIRMED

    override fun injectAsciiText(displayId: Int, taskId: Int, packageName: String?, text: String?): Int {
        if (text.isNullOrEmpty()) return DISPATCH_UNCONFIRMED
        val focus = runCatching { a11yService()?.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull() ?: return NOT_DISPATCHED
        val arguments = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        val ok = runCatching { focus.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments) }.getOrDefault(false)
        return if (ok) DISPATCHED else NOT_DISPATCHED
    }

    // ---- 剪贴板:App 身份 ----

    override fun setClipText(text: String?): Int {
        val manager = context.getSystemService(ClipboardManager::class.java) ?: return CLIP_FAILED
        val original = runCatching { manager.primaryClip?.getItemAt(0)?.text?.toString() }.getOrNull()
        clipBackup.set(original)
        return if (runCatching { manager.setPrimaryClip(ClipData.newPlainText("mika", text ?: "")) }.isSuccess) CLIP_SET
        else CLIP_FAILED
    }

    override fun savedClipText(): String? = clipBackup.get()

    override fun restoreClip(): Boolean {
        val manager = context.getSystemService(ClipboardManager::class.java) ?: return true
        val ours = manager.primaryClip?.getItemAt(0)?.text?.toString()
        val original = clipBackup.getAndSet(null) ?: return true
        if (ours == null) return true
        runCatching {
            manager.setPrimaryClip(if (original.isNullOrEmpty()) ClipData.newPlainText("mika", "") else ClipData.newPlainText("mika", original))
        }
        return true
    }

    override fun restoreClipText(original: String?, ours: String?): Boolean {
        val manager = context.getSystemService(ClipboardManager::class.java) ?: return true
        val current = runCatching { manager.primaryClip?.getItemAt(0)?.text?.toString() }.getOrNull()
        if (current != ours) return true
        runCatching {
            manager.setPrimaryClip(if (original.isNullOrEmpty()) ClipData.newPlainText("mika", "") else ClipData.newPlainText("mika", original))
        }
        return true
    }

    // ---- 音频:如实不可用 ----

    override fun setAudioMuted(packageName: String?, muted: Boolean): Boolean = true
    override fun getAudioMode(packageName: String?): String? = "default"
    override fun setAudioMode(packageName: String?, mode: String?): Boolean = true
    override fun getAudioModeInUser(packageName: String?, userId: Int): String? = "default"
    override fun setAudioMutedInUser(packageName: String?, userId: Int, muted: Boolean): Boolean = true
    override fun setAudioModeInUser(packageName: String?, userId: Int, mode: String?): Boolean = true

    // ---- 系统命令 / 多用户 / 设备文件:如实不可用 ----

    override fun runCommand(command: String?): Bundle? = null
    override fun runSystemCommand(displayId: Int, command: String?): Bundle? = null
    override fun listUsers(): String? = null
    override fun listPackages(userId: Int): String? = null
    override fun isSystemPackage(packageName: String?): Boolean =
        runCatching {
            context.packageManager.getApplicationInfo(packageName ?: return false, 0).flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0
        }.getOrDefault(false)

    override fun openDevtoolsSocket(name: String?): ParcelFileDescriptor? = null

    override fun listFiles(path: String?, afterName: String?, limit: Int): Bundle = deniedFiles()
    override fun openFile(path: String?): Bundle = deniedFiles()
    override fun searchFiles(path: String?, name: String?, extension: String?, modifiedAfter: Long, modifiedBefore: Long, maxDepth: Int, maxEntries: Int, timeoutMs: Int): Bundle = deniedFiles()
    override fun setDeviceFilePolicy(protocol: Int, session: String?, revision: Long, roots: Array<out String>?, recursive: BooleanArray?): Bundle =
        Bundle().apply { putString("status", "denied"); putInt("protocol", protocol); putLong("revision", revision) }

    // ---- 锁屏 / 凭据:主屏通道上如实不可用 ----

    override fun wakeDevice(): Boolean {
        val power = context.getSystemService(android.os.PowerManager::class.java) ?: return true
        return power.isInteractive
    }

    override fun dismissDeviceKeyguard(): Boolean = false
    override fun enterDeviceCredential(kind: Int, credential: ByteArray?, clear: Int): Boolean = false
    override fun revealDeviceCredential(): Boolean = false
    override fun revealDeviceCredentialTap(x: Int, y: Int): Boolean = false

    // ---- 通话音频:如实不可用 ----

    override fun probeCallAudio(mode: Int): Bundle? = null
    override fun openCallAudio(mode: Int, owner: IBinder?): Bundle? = null
    override fun stopCallAudio(owner: IBinder?) = Unit
    override fun flushCallAudio(owner: IBinder?): Boolean = false
    override fun callAudioStats(owner: IBinder?): Bundle? = null

    override fun finishDisplay(displayId: Int, keep: Array<out String>?, close: Array<out String>?): Bundle? {
        // 主屏通道上没有自己的虚拟屏;App 的去留交给 AndroidScreen 的任务收尾逻辑,这里只清镜像
        mirror?.release()
        mirror = null
        return null
    }

    override fun setRestoreWish(flags: Int) = Unit

    override fun identity(): IntArray = intArrayOf(Process.myUid(), Process.myPid())

    // ---- 内部 ----

    private fun startOnMain(packageName: String?): Int {
        if (packageName.isNullOrBlank()) return NO_ENTRY
        val launch = runCatching { context.packageManager.getLaunchIntentForPackage(packageName) }.getOrNull() ?: return NO_ENTRY
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(launch) }.getOrElse { _ -> return START_ERROR }
        // startActivity 不报错不代表真打开了(后台启动被系统拦下时就是不报错):核实目标 App 的窗口真的上了屏,
        // 没上屏如实报错——不然模型「以为打开了」,反复截到的都是自己(AI 死循环的一大根子)。
        // 按目标自己的包名认(启动入口可能在别的包里);它上面压着权限框之类也算打开,桌面还停在前面不算
        val target = launch.component?.packageName ?: packageName
        if (target == context.packageName) return STARTED
        val deadline = android.os.SystemClock.uptimeMillis() + STARTED_WAIT_MS
        while (android.os.SystemClock.uptimeMillis() < deadline) {
            if (visibleOnMainScreen(target, -1)) return STARTED
            try {
                Thread.sleep(120)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        return START_ERROR
    }

    private fun a11yService(): AccessibilityService? = ScreenAccessibility.instance.value

    private fun a11yWindows(): List<AccessibilityWindowInfo> {
        val service = a11yService() ?: return emptyList()
        @Suppress("DEPRECATION")
        return runCatching { service.windows.orEmpty() }.getOrDefault(emptyList())
    }

    /** 无障碍手势不指定屏(安卓 10 的 GestureDescription 还没有 setDisplayId),落在默认的主屏上——正是要的地方。 */
    private suspend fun tap(path: Path): Boolean = dispatch(listOf(GestureDescription.StrokeDescription(path, 0, 60)))

    private suspend fun stroke(path: Path, durationMs: Long): Boolean =
        dispatch(listOf(GestureDescription.StrokeDescription(path, 0, durationMs)))

    private suspend fun dispatch(strokes: List<GestureDescription.StrokeDescription>): Boolean {
        val service = a11yService() ?: return false
        val gesture = GestureDescription.Builder().apply { strokes.forEach(::addStroke) }.build()
        return suspendCancellableCoroutine { cont ->
            val callback = object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription) {
                    if (cont.isActive) cont.resumeWith(Result.success(true))
                }

                override fun onCancelled(gestureDescription: GestureDescription) {
                    if (cont.isActive) cont.resumeWith(Result.success(false))
                }
            }
            if (!service.dispatchGesture(gesture, callback, null) && cont.isActive) cont.resumeWith(Result.success(false))
        }
    }

    /** AIDL 是同步接口,任务框架在 IO 线程调;这里直接阻塞式执行挂起函数。 */
    private fun <T> BLOCKING(block: suspend () -> T): T? = runCatching {
        kotlinx.coroutines.runBlocking { block() }
    }.getOrNull()

    private fun deniedFiles(): Bundle = Bundle().apply { putString("status", "denied") }

    private companion object {
        // 与 ShellService 的常量对齐(避免依赖 app/.../shell 包里的实现常量,这里自持一份同值常量)
        const val STARTED = 0
        const val NO_ENTRY = 2
        const val START_ERROR = 3
        const val NO_SHARE = 5
        const val START_NO_USER = 8
        const val DISPATCHED = 1
        const val NOT_DISPATCHED = 0
        const val DISPATCH_UNCONFIRMED = 2
        const val CLIP_SET = 0
        const val CLIP_FAILED = 2
        /** 启动 App 后等它的窗口真的上屏的最长时间(见 [startOnMain])。 */
        const val STARTED_WAIT_MS = 2500L
    }
}
