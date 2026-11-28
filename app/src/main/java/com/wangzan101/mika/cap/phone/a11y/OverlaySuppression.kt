package com.wangzan101.mika.cap.phone.a11y

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 录屏画面里的浮层避让:主屏正被录屏看走(AI 的主屏镜像通道跑着任务、VNC 客户端连着)时,
 * 胶囊、卡片、说话面板和口袋守护整块屏的黑盖都会出现在画面里,挡住 AI/远程端本来要看的界面——
 * 画面里反复出现同一块挡住的 UI,正是 AI 陷入死循环的根子。
 *
 * 计数式登记:谁在录屏谁 [claim](带自己的理由键,例如每块镜像屏一个键,互不覆盖),
 * 全部 [release] 之后浮层才回来。谁要跟着避让,收 [suppressed] 这条流([CapsuleController] 的三个窗口、
 * [com.wangzan101.mika.pocket.PocketGuardManager] 的黑盖),避让期间照常显示逻辑等退场结束再恢复。
 */
object OverlaySuppression {
    private val reasons = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val _suppressed = MutableStateFlow(false)

    /** 此刻有录屏画面在走:浮层应当退场。 */
    val suppressed: StateFlow<Boolean> = _suppressed.asStateFlow()

    fun active(): Boolean = _suppressed.value

    fun claim(reason: String) {
        if (reasons.add(reason)) _suppressed.value = true
    }

    fun release(reason: String) {
        if (reasons.remove(reason) && reasons.isEmpty()) _suppressed.value = false
    }
}
