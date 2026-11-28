package com.wangzan101.mika.vnc

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 开机自启:用户在设置里打开 VNC 且勾了「开机自启」时,开机把 VNC 服务拉起来(还原录屏授权由服务自己做,
 * 安卓 14 起还原不了就停在「等授权」状态、界面里重新同意一次即恢复)。
 * 由 [VncController.onBoot] 决定要不要起,这里只做转发。
 */
class VncBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            VncController.onBoot(context.applicationContext)
        }
    }
}
