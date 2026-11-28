package com.wangzan101.mika.vnc

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Path
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * VNC 的输入侧:把远程客户端的鼠标/键盘事件翻译成手机上的操作——
 * - 左键点按/拖动/长按 → 无障碍手势(单指 tap、stroke、长按一笔);
 * - 滚轮 → 在光标处做一次上下滑(模拟手指滚动);
 * - 右键 → 返回;中键 → 最近任务;
 * - 可打印字符 → 无障碍焦点的 SET_TEXT(读出当前文字再追加/退格);
 * - Esc → 返回;回车 → 对焦点控件 ACTION_CLICK。
 *
 * 手势串在单独的一条线程上排着发,会话线程只做轻量的状态机,不阻塞收包。
 * 只看不操作(设置里的 viewOnly)时全部丢弃。
 */
class VncInput(
    private val context: Context,
    private val frameGeometry: () -> VncCapture.Frame?,
    private val viewOnly: () -> Boolean,
) {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "vnc-input")
    }

    // 指针状态机(会话线程与手势线程都碰的几个状态加 volatile)
    private var lastMask = 0
    @Volatile private var down = false
    @Volatile private var startX = 0f
    @Volatile private var startY = 0f
    private var lastX = 0f
    private var lastY = 0f
    @Volatile private var downAt = 0L
    @Volatile private var moved = false
    @Volatile private var longPressSent = false

    /** VNC 客户端按下了鼠标按键(或移动)。坐标是远程画面坐标,先换算回真机屏幕坐标。 */
    fun pointer(mask: Int, x: Int, y: Int) {
        if (viewOnly()) return
        val frame = frameGeometry() ?: return
        if (frame.w <= 0 || frame.h <= 0) return
        val realX = x.toFloat() * frame.realW / frame.w
        val realY = y.toFloat() * frame.realH / frame.h

        val pressed = mask and 7
        val newly = mask and lastMask.inv()
        lastMask = mask
        if (newly and BUTTON_WHEEL_UP != 0) { scroll(realX, realY, up = true); return }
        if (newly and BUTTON_WHEEL_DOWN != 0) { scroll(realX, realY, up = false); return }
        if (newly and BUTTON_RIGHT != 0) { global(AccessibilityService.GLOBAL_ACTION_BACK); return }
        if (newly and BUTTON_MIDDLE != 0) { global(AccessibilityService.GLOBAL_ACTION_RECENTS); return }

        if (pressed and BUTTON_LEFT != 0) {
            if (!down) {
                down = true
                moved = false
                longPressSent = false
                startX = realX
                startY = realY
                lastX = realX
                lastY = realY
                downAt = SystemClock.uptimeMillis()
                scheduleLongPress(realX, realY)
            } else {
                lastX = realX
                lastY = realY
                if (distance(startX, startY, realX, realY) > SLOP) {
                    moved = true
                    longPressSent = true // 一动就不再按长按处理
                }
            }
        } else if (down) {
            // 左键抬起
            down = false
            if (longPressSent) return
            val elapsed = SystemClock.uptimeMillis() - downAt
            if (moved) {
                val path = Path().apply {
                    moveTo(startX, startY)
                    lineTo(lastX, lastY)
                }
                gesture(path, elapsed.coerceIn(120L, 1_500L))
            } else if (elapsed < LONG_PRESS_MS) {
                val path = Path().apply { moveTo(realX, realY) }
                gesture(path, TAP_MS)
            } else {
                val path = Path().apply { moveTo(realX, realY) }
                gesture(path, LONG_PRESS_MS + 150)
            }
        }
    }

    /** VNC 客户端按下了一个键(重复的抬起不计)。 */
    fun key(keysym: Int) {
        if (viewOnly()) return
        when (keysym) {
            in 0xFF08..0xFF0D -> when (keysym) {
                0xFF08 -> executor.execute { edit { it.dropLast(1) } }
                0xFF0D, 0xFF0A -> executor.execute { enterOnFocus() }
                else -> Unit
            }
            0xFF1B -> global(AccessibilityService.GLOBAL_ACTION_BACK)
            in 0xFF50..0xFF57 -> Unit // 方向/翻页键:无对应的可靠注入口,先忽略
            in 0xFFE1..0xFFE7 -> Unit // 修饰键
            in 0x20..0xFFFF -> {
                val ch = keysym.toChar()
                executor.execute { edit { it + ch } }
            }
            else -> Unit
        }
    }

    fun release() {
        executor.shutdownNow()
    }

    // ---- 内部 ----

    private fun scheduleLongPress(x: Float, y: Float) {
        executor.execute {
            Thread.sleep(LONG_PRESS_MS)
            if (!moved && down) {
                longPressSent = true
                val path = Path().apply { moveTo(x, y) }
                gesture(path, LONG_PRESS_MS + 150)
            }
        }
    }

    private fun scroll(x: Float, y: Float, up: Boolean) {
        // 滚轮向上=看更早的内容=手指往下拉;行进 120 像素、250 毫秒
        val length = if (up) 120f else -120f
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x, (y + length).coerceIn(4f, 4096f))
        }
        gesture(path, 250)
    }

    private fun global(action: Int) {
        executor.execute {
            val service = ScreenAccessibility.instance.value ?: return@execute
            runCatching { service.performGlobalAction(action) }
                .onFailure { Log.w(TAG, "global action failed", it) }
        }
    }

    private fun gesture(path: Path, durationMs: Long) {
        executor.execute {
            val service = ScreenAccessibility.instance.value ?: return@execute
            val ok = runCatching {
                kotlinx.coroutines.runBlocking { service.gesture(0, path, durationMs) }
            }.getOrDefault(false)
            if (!ok) Log.i(TAG, "gesture not delivered")
        }
    }

    /** 对无障碍焦点的输入框追加/删字:读当前文字,SET_TEXT 整体写回。 */
    private inline fun edit(transform: (String) -> String) {
        val service = ScreenAccessibility.instance.value ?: return
        val focus = runCatching { service.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull() ?: return
        val current = runCatching { focus.text?.toString() }.getOrNull().orEmpty()
        val next = transform(current)
        val arguments = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next) }
        runCatching { focus.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments) }
            .onFailure { Log.w(TAG, "set text failed", it) }
    }

    /** 回车:对焦点控件点一下(输入法动作/按钮的等效物)。 */
    private fun enterOnFocus() {
        val service = ScreenAccessibility.instance.value ?: return
        val focus = runCatching { service.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull() ?: return
        runCatching { focus.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
    }

    private fun distance(x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val dx = x1 - x2
        val dy = y1 - y2
        return Math.sqrt(dx * dx + dy * dy.toDouble()).toFloat()
    }

    private companion object {
        const val TAG = "MikaVnc"
        const val BUTTON_LEFT = 1
        const val BUTTON_MIDDLE = 2
        const val BUTTON_RIGHT = 4
        const val BUTTON_WHEEL_UP = 8
        const val BUTTON_WHEEL_DOWN = 16
        const val SLOP = 18f
        const val TAP_MS = 60L
        const val LONG_PRESS_MS = 600L
    }
}
