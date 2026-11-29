package com.wangzan101.mika.settings

import android.content.Context
import android.content.SharedPreferences
import com.wangzan101.mika.cap.web.WebProxy
import com.wangzan101.mika.core.net.DohConfig
import com.wangzan101.mika.core.net.NetProxy

/**
 * 设置 › 安全 DNS(DoH)与「ECH 前置域名」。存普通的偏好设置(没有秘密:服务器地址与域名列表不带凭据)。
 *
 * 谁用它:App 自己的连接(OkHttp,经 [NetProxy.sharedDns])和内置浏览器(本机安全 DNS 代理,经 `WebDohProxy`)
 * 共用这一份;改了之后既有连接清空重连、浏览器代理重设(见 [onChange])。
 *
 * DoH 服务器地址选预设时一并记它的 bootstrap IP;自定义地址的 bootstrap 留空(用系统解析)。
 */
class DohStore(private val prefs: SharedPreferences, private val onChange: () -> Unit = {}) {

    /** 当前的配置;没存过时全关。 */
    fun config(): DohConfig {
        val enabled = prefs.getBoolean(KEY_ENABLED, false)
        val server = prefs.getString(KEY_SERVER, null)?.trim().orEmpty()
        val bootstrap = prefs.getString(KEY_BOOTSTRAP, null)?.trim().orEmpty()
        val echEnabled = prefs.getBoolean(KEY_ECH_ENABLED, false)
        val domains = prefs.getStringSet(KEY_ECH_DOMAINS, null).orEmpty()
            .filter { it.isNotBlank() }.sorted()
        return DohConfig(
            enabled, server, bootstrap, com.wangzan101.mika.core.net.EchFronting(echEnabled, domains),
            preferIpv6 = prefs.getBoolean(KEY_IPV6, false),
        )
    }

    /** 存下配置;非法域名丢弃。 */
    fun save(config: DohConfig) {
        val domains = config.ech.domains.map { it.trim().trimEnd('.').lowercase() }
            .filter { DohConfig.validDomain(it) }.distinct()
        prefs.edit()
            .putBoolean(KEY_ENABLED, config.enabled && DohConfig.validServer(config.server))
            .putString(KEY_SERVER, config.server.trim())
            .putString(KEY_BOOTSTRAP, config.bootstrap.trim())
            .putBoolean(KEY_ECH_ENABLED, config.ech.enabled)
            .putStringSet(KEY_ECH_DOMAINS, domains.toSet())
            .putBoolean(KEY_IPV6, config.preferIpv6)
            .apply()
        onChange()
    }

    companion object {
        private const val PREFS = "doh_settings"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_SERVER = "server"
        private const val KEY_BOOTSTRAP = "bootstrap"
        private const val KEY_ECH_ENABLED = "ech_enabled"
        private const val KEY_ECH_DOMAINS = "ech_domains"
        private const val KEY_IPV6 = "prefer_ipv6"

        @Volatile private var instance: DohStore? = null

        /** 产品里的那一份;第一次取时把 [NetProxy.sharedDnsSource] 接到它上面。 */
        fun get(context: Context): DohStore = instance ?: synchronized(this) {
            instance ?: DohStore(
                context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE),
                onChange = {
                    // 应用自己的连接:清掉空闲连接,重新按新配置解析
                    NetProxy.shared.changed()
                    // 浏览器:重设本机安全 DNS 代理(没开 DoH 时会撤掉)
                    WebProxy.apply(context.applicationContext)
                },
            ).also { store ->
                instance = store
                NetProxy.sharedDnsSource = store::config
            }
        }
    }
}
