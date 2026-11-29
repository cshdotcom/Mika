package com.wangzan101.mika.vnc

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.wangzan101.mika.R
import com.wangzan101.mika.i18n.tr

/**
 * VNC 的快捷设置磁贴:下拉通知栏一点,不开 App 就能开关远程桌面——和设置页的开关、adb 命令同一条路
 * (点亮时先把开关存下来再拉服务;还没给过录屏授权时服务停在「等待授权」、挂常驻通知,点通知回 App 点一次「开始」即恢复)。
 * 清单里默认停用,在设置 › 高级 › VNC 里挂上(和胶囊磁贴同一做法),不占用户没要过的入口。
 */
class VncTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onClick() {
        super.onClick()
        // 锁屏上点磁贴:先让用户解锁,解锁完接着开关(和胶囊磁贴同一做法)
        if (isLocked) unlockAndRun(::toggle) else toggle()
        refresh()
    }

    private fun toggle() {
        val store = VncSettings.get(this)
        if (VncService.isRunning()) {
            store.save(store.config().copy(enabled = false))
            VncController.stop(this)
        } else {
            store.save(store.config().copy(enabled = true))
            VncController.start(this)
        }
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val running = VncService.isRunning()
        tile.label = tr(R.string.vnc_tile_label)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_notification)
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        // setSubtitle 是 API 29 的;安卓九上磁贴只留主标签
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = tr(if (running) R.string.vnc_tile_listening else R.string.vnc_tile_waiting)
        }
        tile.updateTile()
    }

    companion object {
        private fun component(context: Context) = ComponentName(context, VncTileService::class.java)

        /** 清单里默认停用:用户在 VNC 设置里挂上,系统才把磁贴列出来。 */
        fun isAvailable(context: Context): Boolean =
            context.packageManager.getComponentEnabledSetting(component(context)) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED

        fun setAvailable(context: Context, available: Boolean) {
            context.packageManager.setComponentEnabledSetting(
                component(context),
                if (available) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
            if (available) runCatching { TileService.requestListeningState(context, component(context)) }
        }
    }
}
