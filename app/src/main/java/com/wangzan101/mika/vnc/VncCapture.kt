package com.wangzan101.mika.vnc

import android.content.Context
import java.nio.ByteBuffer
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import com.wangzan101.mika.cap.phone.mainscreen.MainScreenProjection
import com.wangzan101.mika.shell.IMikaShell

/**
 * VNC 的画面来源:按 [source] 选通道,把主屏画面镜像进本进程的 [ImageReader]。
 *
 * 两条通道,同一套出帧接口([snapshot]/[awaitFrame]):
 * - **无线调试助手(内置助手)**:[IMikaShell.createMirrorDisplay]——助手以 shell 身份(uid 2000)建镜像主屏的虚拟屏,
 *   与 `adb shell screenrecord` 同一机制,**完全不需要录屏授权**;AI 任务(自动任务)在无线调试手机上用的就是这条;
 * - **录屏授权(MediaProjection)**:与 AI 主屏通道共用同一份授权,经 [MainScreenProjection.mirrorInto] 建镜像屏。
 *   安卓 14 起一个投影令牌只许建一次虚拟屏,镜像屏由 [MainScreenProjection] 单例持有,这里只 resize/换 Surface。
 *
 * - 尺寸:按设置的「远程画面短边」把整屏等比缩到(短边 = 360/720/1080 或原始),省带宽;
 * - 旋转:系统显示监听发现横竖变了就按新尺寸**原地 resize + 换 Surface**(不重建屏——重建在安卓 14+ 会烧掉令牌),
 *   会话端用 DesktopSize 通知客户端画布变了;
 * - 出帧:镜像屏一有新画面,把最新一帧解成像素数组供会话端取;没有画面之前 [snapshot] 为 null。
 *
 * 通道断了(助手死了/录屏授权被撤)就不再有帧,由服务层负责整个停下或重排。
 */
class VncCapture(
    private val context: Context,
    private val source: () -> VncSource,
    private val shellProvider: () -> IMikaShell?,
    private val scaleShort: () -> Int,
    /** 有远程客户端连着(看门狗只为真正在看的人抢回镜像屏,不跟 AI 任务互相拉扯)。 */
    private val clientsOnline: () -> Boolean = { false },
) {
    /** 一次完整画面:像素(ARGB)、镜像尺寸、真机屏幕尺寸(供输入换算)。 */
    class Frame(val pixels: IntArray, val w: Int, val h: Int, val realW: Int, val realH: Int)

    private val thread = HandlerThread("vnc-capture").apply { start() }
    private val handler = Handler(thread.looper)
    private val displayManager = context.getSystemService(DisplayManager::class.java)

    private val lock = Any()
    private var reader: ImageReader? = null
    private var pixels: IntArray? = null
    private var frameW = 0
    private var frameH = 0
    private var realW = 0
    private var realH = 0
    private var rotation = Surface.ROTATION_0
    /** 走助手通道时手里的镜像屏号;没建/助手换人为负。 */
    private var shellDisplayId = -1
    private var shellInstance: IMikaShell? = null
    @Volatile private var released = false
    /** 最近一次接不上画面的真实原因;接上后为 null。给界面/诊断展示。 */
    @Volatile private var attachFailure: String? = null

    /** 开屏前先按真机屏幕与缩放算出来的尺寸;给握手阶段还没有帧时占位。 */
    val expectedWidth: Int
    val expectedHeight: Int
    /** 此刻镜像屏该有的尺寸(转屏后跟着变);看门狗按它来。 */
    private var targetW = 0
    private var targetH = 0
    /** 灭屏时镜像屏本来就不出帧,看门狗不拿它当故障。 */
    private val power = context.getSystemService(PowerManager::class.java)

    /** 当前真正生效的通道;还没有可用来源时为 null(服务层据此停在「等待」并说明原因)。 */
    val activeSource: VncSource?
        get() = VncSource.resolve(source(), shellProvider() != null, MainScreenProjection.active())

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || released) return
            handler.post { recreateIfRotated() }
        }
    }

    /**
     * 看门狗:只在「有客户端在看、却连第一帧都没有」时重试挂接(没建出来/静默死掉/来源还没起来),
     * 建屏只在没有建过时发生(安卓 14+ 令牌单次),平时是 resize 级的轻触。
     * **刻意不把「一段时间没新帧」当故障**:镜像屏对静态画面本来就不出新帧,拿它当断流会在
     * 用户看一页不动的屏幕时反复误重挂(仿真测出的误报根子)。画面中断的恢复走事件:
     * [mirrorWatcher](AI 任务把镜像还回来的那一刻)和服务层的来源重排。
     */
    private val watchdog: Runnable = object : Runnable {
        override fun run() {
            if (released) return
            val noFrame = clientsOnline() && synchronized(lock) { pixels == null }
            // 助手换了人(同源重启:无线调试重连、Shizuku 重启、电脑重新 adb 起了一遍)而镜像还挂在
            // 旧实例上:重挂到新实例。身份比对是纯内存判断、不碰 binder,不会误报;服务层因此不必
            // 整个拆掉重建(重建会停服务器、把所有客户端踢下线——「连接被意外关闭」的另一根子)
            val helperRotated = targetW > 0 &&
                VncSource.resolve(source(), shellProvider() != null, MainScreenProjection.active()) == VncSource.SHELL &&
                shellProvider()?.let { it !== shellInstance } == true
            if (helperRotated) {
                Log.i(TAG, "helper instance rotated; re-attaching mirror")
                startCapture(targetW, targetH)
            } else if (noFrame && targetW > 0 && power?.isInteractive != false && !mirrorHeldByMainScreenTask()) {
                Log.w(TAG, "no first frame for viewers; re-attaching ${targetW}x$targetH")
                startCapture(targetW, targetH)
            }
            // 有客户端在等第一帧:一秒一触;平时五秒巡一遍
            handler.postDelayed(this, if (noFrame) NUDGE_MS else WATCHDOG_MS)
        }
    }

    /** 服务层叫一声「来源环境变了(助手换了实例/授权回来了),重挂镜像」:不动服务器,客户端不断线。 */
    fun refresh() {
        handler.post {
            if (!released && targetW > 0) startCapture(targetW, targetH)
        }
    }

    /** AI 任务正占着共享镜像(录屏通道):VNC 不抢,等任务的 detach 事件。 */
    private fun mirrorHeldByMainScreenTask(): Boolean =
        VncSource.resolve(source(), shellProvider() != null, MainScreenProjection.active()) == VncSource.PROJECTION &&
            MainScreenProjection.mainScreenTaskUsingMirror

    /**
     * 镜像被还回来(AI 任务结束)的那一刻:有客户端在看就走录屏通道的话,立刻把镜像对回自己的读帧面。
     * 事件驱动,不等看门狗的下一轮。
     */
    private val mirrorWatcher: () -> Unit = {
        handler.post {
            if (!released && clientsOnline() &&
                VncSource.resolve(source(), shellProvider() != null, MainScreenProjection.active()) == VncSource.PROJECTION &&
                !MainScreenProjection.mainScreenTaskUsingMirror && targetW > 0
            ) {
                Log.i(TAG, "mirror returned; re-attaching for viewers")
                startCapture(targetW, targetH)
            }
        }
    }

    init {
        val metrics = realMetrics()
        realW = metrics.first
        realH = metrics.second
        rotation = displayRotation()
        val scaled = scaledSize(realW, realH)
        expectedWidth = scaled.first
        expectedHeight = scaled.second
        startCapture(expectedWidth, expectedHeight)
        runCatching { displayManager?.registerDisplayListener(displayListener, handler) }
        runCatching { MainScreenProjection.watchMirror(mirrorWatcher) }
        handler.postDelayed(watchdog, WATCHDOG_MS)
    }

    /** 最近一次接不上画面的真实原因;接上了为 null。 */
    fun failureReason(): String? = attachFailure

    /** 最新一帧;还没有画面时为 null。返回的数组是快照,不会再被后台改写。 */
    fun snapshot(): Frame? {
        if (released) return null
        synchronized(lock) {
            val current = pixels ?: return null
            return Frame(current.copyOf(), frameW, frameH, realW, realH)
        }
    }

    /** 等出第一帧;会话握手后画面还没来时短暂等一下,最多 [timeoutMs],等到返回该帧、超时返回 null。 */
    fun awaitFrame(timeoutMs: Long): Frame? {
        val deadline = android.os.SystemClock.uptimeMillis() + timeoutMs
        while (!released) {
            val frame = snapshot()
            if (frame != null) return frame
            if (android.os.SystemClock.uptimeMillis() >= deadline) return null
            Thread.sleep(40)
        }
        return null
    }

    fun release() {
        if (released) return
        released = true
        runCatching { displayManager?.unregisterDisplayListener(displayListener) }
        runCatching { MainScreenProjection.unwatchMirror(mirrorWatcher) }
        handler.removeCallbacksAndMessages(null)
        detachShellMirror()
        synchronized(lock) { closeSurfaceLocked() }
        thread.quitSafely()
    }

    // ---- 内部 ----

    /** 把镜像对到本进程的读帧面:没建过就建,建过就 resize + 换 Surface(见类说明,绝不重建)。
     *  尺寸没变(看门狗轻触)时复用现有读帧面,不一轮新开一个。 */
    private fun startCapture(width: Int, height: Int) {
        targetW = width
        targetH = height
        val reused = synchronized(lock) { reader?.takeIf { frameW == width && frameH == height } }
        val newReader = reused ?: runCatching {
            ImageReader.newInstance(width, height, android.graphics.PixelFormat.RGBA_8888, 3)
        }.getOrNull() ?: run {
            attachFailure = "cannot create image reader ${width}x$height"
            Log.w(TAG, attachFailure!!)
            return
        }
        attachFailure = when (VncSource.resolve(source(), shellProvider() != null, MainScreenProjection.active())) {
            VncSource.SHELL -> attachShell(newReader, width, height)
            VncSource.PROJECTION -> attachProjection(newReader, width, height)
            VncSource.AUTO -> null // resolve 不会返回 AUTO;类型上兜住
            null -> when (source()) {
                VncSource.SHELL -> "helper not running"
                else -> "no media projection"
            }
        }
        if (attachFailure != null) {
            if (reused == null) runCatching { newReader.close() }
            Log.w(TAG, "capture not ready: $attachFailure")
            return
        }
        if (reused == null) {
            synchronized(lock) {
                closeSurfaceLocked()
                reader = newReader
                frameW = width
                frameH = height
                pixels = null
            }
            newReader.setOnImageAvailableListener({ drain() }, handler)
        }
    }

    /** 录屏通道:经 [MainScreenProjection.mirrorInto] 把共享镜像对到本读帧面(建一次,此后只 resize)。 */
    private fun attachProjection(newReader: ImageReader, width: Int, height: Int): String? =
        MainScreenProjection.mirrorInto(newReader.surface, width, height, MIRROR_DPI)

    /** 助手通道:让助手以 shell 身份建/改主屏镜像屏(同 screenrecord 机制,不要录屏授权)。 */
    private fun attachShell(newReader: ImageReader, width: Int, height: Int): String? {
        val shell = shellProvider() ?: return "helper not running"
        val ok = runCatching {
            val current = shellDisplayId
            // 建过、助手也没换人:原地 resize + 换 Surface;助手重启过/屏没了:放掉重建(助手通道没有令牌单次的限制)
            if (current > 0 && shellInstance === shell) {
                if (shell.resizeDisplay(current, newReader.surface, width, height, MIRROR_DPI)) return@runCatching true
                runCatching { shell.releaseDisplay(current) }
                shellDisplayId = -1
            }
            val id = shell.createMirrorDisplay(newReader.surface, width, height, MIRROR_DPI)
            if (id > 0) {
                shellDisplayId = id
                shellInstance = shell
                true
            } else {
                false
            }
        }.getOrDefault(false)
        return if (ok) null else "helper cannot mirror the screen"
    }

    /** 助手通道的镜像屏放掉(VNC 停止/助手换人时);失败原因如实记录。 */
    private fun detachShellMirror() {
        val shell = shellProvider() ?: run { shellDisplayId = -1; shellInstance = null; return }
        if (shellDisplayId > 0) {
            runCatching { shell.releaseDisplay(shellDisplayId) }
        }
        shellDisplayId = -1
        shellInstance = null
    }

    private fun drain() {
        if (released) return
        val image = try {
            reader?.acquireLatestImage()
        } catch (t: Throwable) {
            null
        } ?: return
        try {
            val plane = image.planes[0]
            val width = image.width
            val height = image.height
            val buffer = plane.buffer
            buffer.rewind()
            synchronized(lock) {
                // 尺寸没变就沿用同一块像素区(取快照时另拷一份,这里在锁里原地改写是安全的),不然每帧白扔十来兆
                val out = if (pixels != null && frameW == width && frameH == height) pixels!! else IntArray(width * height)
                unpack(buffer, out, width, height, plane.pixelStride, plane.rowStride)
                pixels = out
                frameW = width
                frameH = height
            }
        } catch (t: Throwable) {
            Log.w(TAG, "frame drain failed: ${t.javaClass.simpleName}")
        } finally {
            image.close()
        }
    }

    /**
     * 把 RGBA_8888 的一帧逐行解成 ARGB 像素:按行走 [rowStride]、按像素走 [pixelStride],只取每行真实的 [width] 个像素。
     * 行末对齐的填充列(gralloc 常把 1080 像素的行补到 1088)不进画面——不然帧尺寸与握手时宣告的画布不一致,
     * 客户端当「画布变了」处理,不认 DesktopSize 的直接断线,正是「能识别到连接、就是连不上」的根子。
     * 逐行读也绕开「整块拷进位图要求缓冲区满长」的坑:有的机器最后一行只给真实像素那么长。
     */
    private fun unpack(buffer: ByteBuffer, out: IntArray, width: Int, height: Int, pixelStride: Int, rowStride: Int) {
        val row = ByteArray(width * pixelStride)
        if (pixelStride < 4 || rowStride < row.size || out.size < width * height) return
        var offset = 0
        for (y in 0 until height) {
            if (buffer.limit() - y * rowStride < row.size) break
            buffer.position(y * rowStride)
            buffer.get(row)
            var i = 0
            while (i < row.size) {
                out[offset++] = (0xFF shl 24) or ((row[i].toInt() and 0xFF) shl 16) or ((row[i + 1].toInt() and 0xFF) shl 8) or (row[i + 2].toInt() and 0xFF)
                i += pixelStride
            }
        }
    }

    private fun recreateIfRotated() {
        val newRotation = displayRotation()
        if (newRotation == rotation || released) return
        val metrics = realMetrics()
        synchronized(lock) {
            realW = metrics.first
            realH = metrics.second
            rotation = newRotation
        }
        val scaled = scaledSize(metrics.first, metrics.second)
        Log.i(TAG, "rotation ${rotation} -> $newRotation; resize ${scaled.first}x${scaled.second}")
        startCapture(scaled.first, scaled.second)
    }

    private fun closeSurfaceLocked() {
        runCatching { reader?.close() }
        reader = null
        pixels = null
    }

    private fun realMetrics(): Pair<Int, Int> {
        val out = DisplayMetrics()
        val screen = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
            ?: runCatching { (context.getSystemService(android.view.WindowManager::class.java))?.defaultDisplay }?.getOrNull()
        if (screen == null) return 1080 to 1920
        runCatching { screen.getRealMetrics(out) }
        return (if (out.widthPixels > 0) out.widthPixels else 1080) to (if (out.heightPixels > 0) out.heightPixels else 1920)
    }

    private fun displayRotation(): Int =
        runCatching {
            val screen = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
                ?: runCatching { (context.getSystemService(android.view.WindowManager::class.java))?.defaultDisplay }?.getOrNull()
            screen?.rotation ?: Surface.ROTATION_0
        }.getOrDefault(Surface.ROTATION_0)

    private fun scaledSize(width: Int, height: Int): Pair<Int, Int> {
        val target = scaleShort()
        val short = minOf(width, height)
        if (target <= 0 || target >= short) return width to height
        val scale = target.toFloat() / short
        return even(width * scale) to even(height * scale)
    }

    private fun even(value: Float): Int = (value + 0.5f).toInt().let { if (it % 2 == 1) it + 1 else it }

    private companion object {
        const val TAG = "MikaVnc"
        /** 看门狗巡视间隔。 */
        const val WATCHDOG_MS = 5_000L
        /** 有客户端在等画面时的重试间隔:快点出第一帧。 */
        const val NUDGE_MS = 1_000L
        /** 镜像屏密度:只影响系统侧缩放,无实义(与早前一致)。 */
        const val MIRROR_DPI = 160
    }
}
