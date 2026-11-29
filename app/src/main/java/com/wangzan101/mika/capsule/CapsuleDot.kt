package com.wangzan101.mika.capsule

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import android.view.Gravity
import com.wangzan101.mika.R
import com.wangzan101.mika.cap.phone.a11y.OverlayPlacement
import com.wangzan101.mika.cap.phone.a11y.OverlaySuppression
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.ui.theme.MikaTheme

/**
 * 主屏通道操控时收起来的那颗小圆点:AI 在主屏上跑任务(没有副屏)时,胶囊/卡片不再整场消失,
 * 收成这颗挂在右上角的小圆点——看得见、点得着,点了马上把悬浮窗强制展开(任务结束自动恢复原样)。
 * 比「整个藏起来」好操作:藏了就找不回来,小圆点一直有个入口。
 */
@Composable
internal fun CapsuleDotOverlay(onTap: () -> Unit) {
    MikaTheme(reduceMotion = true) {
        Box(
            modifier = Modifier
                .padding(6.dp)
                .size(40.dp)
                .clip(CircleShape)
                .background(Color(0xD9141414))
                .border(1.dp, MaterialTheme.colorScheme.primary, CircleShape)
                .semantics { contentDescription = tr(R.string.capsule_dot_desc) }
                .clickable(onClick = onTap),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
        }
    }
}

/**
 * 点了小圆点:这一轮操控期间强制把悬浮窗放出来(用户要看、要接管都随点随开);
 * 操控结束(避让解除)标记自动清掉,下一轮再收小圆点。
 */
internal fun CapsuleController.restoreFromDot() {
    dotForcedVisible = true
    syncDotWindow(false)
    refresh()
}

/** 此刻该挂小圆点:AI 正在主屏操控、用户没强制展开、没有整场退避。 */
internal fun CapsuleController.dotWanted(): Boolean =
    OverlaySuppression.minimized.value && !dotForcedVisible && !OverlaySuppression.active()

/** 小圆点窗口的开/关;只在主线程调(浮层宿主的要求),加不上时没有圆点、不抛错。 */
internal fun CapsuleController.syncDotWindow(show: Boolean) {
    if (!show) {
        dotWindow?.close()
        dotWindow = null
        return
    }
    if (dotWindow != null) return
    val service = windowOn ?: return
    // 挂在右上角、胶囊平时贴的那一边:上边按可摆范围来(让开状态栏),离右边缘一个胶囊的边距
    val y = area(ime = false)?.top ?: dp(24)
    dotWindow = service.overlays().open(OverlayPlacement(Gravity.TOP or Gravity.RIGHT, dp(CapsuleController.EDGE_MARGIN_DP), y)) {
        CapsuleDotOverlay(onTap = { restoreFromDot() })
    }
}

/** 此刻该把三个窗口整场藏起来:VNC 在录屏,或 AI 在主屏操控而用户没强制展开。 */
internal fun CapsuleController.windowsHiddenBySuppression(): Boolean =
    OverlaySuppression.active() || (OverlaySuppression.minimized.value && !dotForcedVisible)
