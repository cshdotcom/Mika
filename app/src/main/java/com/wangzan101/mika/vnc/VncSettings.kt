package com.wangzan101.mika.vnc

import android.content.Context
import android.content.SharedPreferences

/** VNC 的画面来源。 */
enum class VncSource(val key: String) {
    /** 有内置助手用助手,没有时用录屏(默认)。 */
    AUTO("auto"),
    /** 内置助手(无线调试):shell 身份建主屏镜像屏,同自动任务,不要录屏授权。 */
    SHELL("shell"),
    /** 录屏授权(MediaProjection),与 AI 主屏通道共用。 */
    PROJECTION("projection");

    companion object {
        fun of(key: String?): VncSource = entries.firstOrNull { it.key == key } ?: AUTO

        /**
         * 此刻真正可用的通道:助手没在跑、录屏也没授权时为 null(服务层据此停在「等待」并给出真实原因)。
         * 自动模式优先助手:不弹授权、转屏/重建都不受限,和自动任务走的同一条路。
         */
        fun resolve(preferred: VncSource, shellRunning: Boolean, projectionActive: Boolean): VncSource? = when (preferred) {
            SHELL -> if (shellRunning) SHELL else null
            PROJECTION -> if (projectionActive) PROJECTION else null
            AUTO -> when {
                shellRunning -> SHELL
                projectionActive -> PROJECTION
                else -> null
            }
        }
    }
}

/** VNC 的运行配置。 */
data class VncConfig(
    val enabled: Boolean,
    val port: Int,
    val password: String,
    val viewOnly: Boolean,
    val bootStart: Boolean,
    /** 远程画面短边像素;0=原始分辨率。 */
    val scaleShort: Int,
    /** 画面来源。 */
    val source: VncSource = VncSource.AUTO,
)

/**
 * 设置 › 高级 › VNC 远程查看。存普通的偏好设置;改了之后正在跑的 VNC 由 [onChange] 拉起来按新配置重启。
 *
 * 密码原样存(与常见 VNC 服务端一致,只做质询比对、不参与任何本地加密;局域网自用,强度按 DES 8 字节如实来)。
 */
class VncSettings(private val prefs: SharedPreferences, private val onChange: () -> Unit = {}) {

    fun config(): VncConfig = VncConfig(
        enabled = prefs.getBoolean(KEY_ENABLED, false),
        port = prefs.getInt(KEY_PORT, DEFAULT_PORT),
        password = prefs.getString(KEY_PASSWORD, null).orEmpty(),
        viewOnly = prefs.getBoolean(KEY_VIEW_ONLY, false),
        bootStart = prefs.getBoolean(KEY_BOOT, true),
        scaleShort = prefs.getInt(KEY_SCALE, 720),
        source = VncSource.of(prefs.getString(KEY_SOURCE, null)),
    )

    fun save(config: VncConfig) {
        prefs.edit()
            .putBoolean(KEY_ENABLED, config.enabled)
            .putInt(KEY_PORT, config.port.coerceIn(1024, 65535))
            .putString(KEY_PASSWORD, config.password.take(8))
            .putBoolean(KEY_VIEW_ONLY, config.viewOnly)
            .putBoolean(KEY_BOOT, config.bootStart)
            .putInt(KEY_SCALE, if (config.scaleShort in SCALES) config.scaleShort else 720)
            .putString(KEY_SOURCE, config.source.key)
            .apply()
        onChange()
    }

    companion object {
        const val DEFAULT_PORT = 5900
        /** 可选的远程画面短边。 */
        val SCALES = listOf(360, 720, 1080, 0)

        private const val PREFS = "vnc_settings"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_PORT = "port"
        private const val KEY_PASSWORD = "password"
        private const val KEY_VIEW_ONLY = "view_only"
        private const val KEY_BOOT = "boot_start"
        private const val KEY_SCALE = "scale_short"
        private const val KEY_SOURCE = "source"

        @Volatile private var instance: VncSettings? = null

        /** 产品里的那一份;改了配置后,跑着的 VNC 服务按新配置重排。 */
        fun get(context: Context): VncSettings = instance ?: synchronized(this) {
            instance ?: VncSettings(
                context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE),
                onChange = { VncController.settingsChanged(context.applicationContext) },
            ).also { instance = it }
        }
    }
}
