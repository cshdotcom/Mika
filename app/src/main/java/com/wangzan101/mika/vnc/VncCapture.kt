package com.wangzan101.mika.vnc

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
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
    private var bitmap: Bitmap? = null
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

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || released) return
            handler.post { recreateIfRotated() }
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
            bitmap = null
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
            val strideWidth = plane.rowStride / plane.pixelStride
            synchronized(lock) {
                var bmp = bitmap
                if (bmp == null || bmp.width != strideWidth || bmp.height != image.height) {
                    bmp?.recycle()
                    bmp = Bitmap.createBitmap(strideWidth, image.height, Bitmap.Config.ARGB_8888)
                    bitmap = bmp
                    pixels = IntArray(strideWidth * image.height)
                }
                bmp!!.copyPixelsFromBuffer(plane.buffer.rewind())
                pixels!!.let { current ->
                    bmp.getPixels(current, 0, strideWidth, 0, 0, strideWidth, image.height)
                }
                frameW = strideWidth
                frameH = image.height
            }
        } catch (t: Throwable) {
            Log.w(TAG, "frame drain failed: ${t.javaClass.simpleName}")
        } finally {
            image.close()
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
        runCatching { bitmap?.recycle() }
        bitmap = null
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
    }
}
