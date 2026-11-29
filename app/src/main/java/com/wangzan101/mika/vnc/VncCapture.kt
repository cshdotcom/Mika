package com.wangzan101.mika.vnc

import android.content.Context
import java.nio.ByteBuffer
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface

/**
 * VNC 的画面来源:用(与 AI 主屏通道同一份)录屏授权把主屏镜像进本进程的 [ImageReader]。
 *
 * - 尺寸:按设置的「远程画面短边」把整屏等比缩到(短边 = 360/720/1080 或原始),省带宽;
 * - 旋转:系统显示监听发现横竖变了就重建镜像屏(尺寸会换,会话端用 DesktopSize 通知客户端);
 * - 出帧:镜像屏一有新画面,把最新一帧解成像素数组供会话端取;没有画面之前 [snapshot] 为 null。
 *
 * 授权断了(用户在系统里停录屏)就不再有帧,由服务层负责整个停下。
 */
class VncCapture(
    private val context: Context,
    private val projectionProvider: () -> MediaProjection?,
    private val scaleShort: () -> Int,
) {
    /** 一次完整画面:像素(ARGB)、镜像尺寸、真机屏幕尺寸(供输入换算)。 */
    class Frame(val pixels: IntArray, val w: Int, val h: Int, val realW: Int, val realH: Int)

    private val thread = HandlerThread("vnc-capture").apply { start() }
    private val handler = Handler(thread.looper)
    private val displayManager = context.getSystemService(DisplayManager::class.java)

    private val lock = Any()
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var pixels: IntArray? = null
    private var frameW = 0
    private var frameH = 0
    private var realW = 0
    private var realH = 0
    private var rotation = Surface.ROTATION_0
    @Volatile private var released = false

    /** 开屏前先按真机屏幕与缩放算出来的尺寸;给握手阶段还没有帧时占位。 */
    val expectedWidth: Int
    val expectedHeight: Int
    /** 此刻镜像屏该有的尺寸(转屏后跟着变);看门狗重建时照它来。 */
    private var targetW = 0
    private var targetH = 0
    /** 灭屏时镜像屏本来就不出帧,看门狗不拿它当故障白重建。 */
    private val power = context.getSystemService(PowerManager::class.java)

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || released) return
            handler.post { recreateIfRotated() }
        }
    }

    /** 看门狗:投影在手、镜像屏却一帧没出(没建出来/静默死掉)就隔几秒重建一次,直到出画面——不然服务挂着「监听中」,客户端连上一片黑。 */
    private val watchdog: Runnable = object : Runnable {
        override fun run() {
            if (released) return
            val idle = projectionProvider() != null && targetW > 0 && power?.isInteractive != false && synchronized(lock) { pixels == null }
            if (idle) {
                Log.w(TAG, "mirror display gave no frame; rebuilding ${targetW}x${targetH}")
                startCapture(targetW, targetH)
            }
            handler.postDelayed(this, WATCHDOG_MS)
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
        handler.postDelayed(watchdog, WATCHDOG_MS)
    }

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
        handler.removeCallbacksAndMessages(null)
        synchronized(lock) { closeSurfaceLocked() }
        thread.quitSafely()
    }

    // ---- 内部 ----

    private fun startCapture(width: Int, height: Int) {
        targetW = width
        targetH = height
        val projection = projectionProvider() ?: run {
            Log.w(TAG, "no media projection; capture idle")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // 安卓 14 起虚拟显示前必须挂回调,否则 createVirtualDisplay 直接拒
            runCatching { projection.registerCallback(object : MediaProjection.Callback() {}, handler) }
        }
        val newReader = runCatching {
            ImageReader.newInstance(width, height, android.graphics.PixelFormat.RGBA_8888, 3)
        }.getOrNull() ?: run {
            Log.w(TAG, "cannot create image reader ${width}x$height")
            return
        }
        val newDisplay = mirrorDisplay(projection, newReader.surface, width, height) ?: run {
            runCatching { newReader.close() }
            Log.w(TAG, "cannot create mirror display")
            return
        }
        synchronized(lock) {
            closeSurfaceLocked()
            reader = newReader
            display = newDisplay
            frameW = width
            frameH = height
            pixels = null
        }
        newReader.setOnImageAvailableListener({ drain() }, handler)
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
        Log.i(TAG, "rotation ${rotation} -> $newRotation; rebuild ${scaled.first}x${scaled.second}")
        startCapture(scaled.first, scaled.second)
    }

    private fun closeSurfaceLocked() {
        runCatching { display?.release() }
        display = null
        runCatching { reader?.close() }
        reader = null
        pixels = null
    }

    /** 经反射建镜像主屏的虚拟屏:compileSdk 36 挪走了旧的七参重载、新的八参要安卓 14+,按运行时实际方法来。 */
    private fun mirrorDisplay(
        projection: MediaProjection,
        surface: Surface,
        width: Int,
        height: Int,
    ): VirtualDisplay? {
        val callback = VirtualDisplay.Callback::class.java
        val handlerClass = Handler::class.java
        val intT = Int::class.javaPrimitiveType
        return runCatching {
            val old = runCatching {
                projection.javaClass.getMethod(
                    "createVirtualDisplay", String::class.java, intT, intT, intT, Surface::class.java, callback, handlerClass,
                )
            }.getOrNull()
            if (old != null) {
                old.invoke(projection, "mika-vnc", width, height, 160, surface, null, null) as VirtualDisplay
            } else {
                val newSignature = projection.javaClass.getMethod(
                    "createVirtualDisplay", String::class.java, intT, intT, intT, intT, Surface::class.java, callback, handlerClass,
                )
                newSignature.invoke(
                    projection, "mika-vnc", width, height, 160, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null,
                ) as VirtualDisplay
            }
        }.getOrNull()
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
    }
}
