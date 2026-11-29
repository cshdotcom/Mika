package com.wangzan101.mika.cap.phone.a11y

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 录屏画面里的浮层避让,两档:
 * - [suppressed](整场退避):主屏正被 VNC 客户端看走时,胶囊、卡片、说话面板和口袋守护整块屏的黑盖全部退场——
 *   远程画面里不能有自己家的浮层(画面里反复出现同一块挡住的 UI,正是 AI/远程端陷入死循环的根子);
 * - [minimized](收成小圆点):AI 用主屏通道操控(没有副屏,任务就跑在用户眼前的主屏上)时,浮层不再整场消失,
 *   收成一颗小圆点挂在右上角——看得见、点得着,点了随时把悬浮窗强制展开;助手通道(有副屏)照常不收。
 *   主屏通道的任务一结束就自动恢复原样,不再有「任务收了浮层没回来」的错觉。
 *
 * 计数式登记:谁在录屏谁 [claim]/[claimMinimize](带自己的理由键,例如每个任务一个键,互不覆盖),
 * 全部 [release]/[releaseMinimize] 之后才恢复。谁要跟着避让,收这两条流([com.wangzan101.mika.capsule.CapsuleController]
 * 的三个窗口和小圆点、[com.wangzan101.mika.pocket.PocketGuardManager] 的黑盖)。
 */
object OverlaySuppression {
    private val reasons = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val minimizeReasons = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val _suppressed = MutableStateFlow(false)
    private val _minimized = MutableStateFlow(false)

    /** 此刻有录屏画面在走(VNC 客户端连着):浮层整场退场。 */
    val suppressed: StateFlow<Boolean> = _suppressed.asStateFlow()

    /** 此刻 AI 在主屏上操控:浮层收成小圆点(整场退避时它不算数)。 */
    val minimized: StateFlow<Boolean> = _minimized.asStateFlow()

    fun active(): Boolean = _suppressed.value

    fun claim(reason: String) {
        if (reasons.add(reason)) _suppressed.value = true
    }

    fun release(reason: String) {
        if (reasons.remove(reason) && reasons.isEmpty()) _suppressed.value = false
    }

    fun claimMinimize(reason: String) {
        if (minimizeReasons.add(reason)) _minimized.value = true
    }

    fun releaseMinimize(reason: String) {
        if (minimizeReasons.remove(reason) && minimizeReasons.isEmpty()) _minimized.value = false
    }
}
