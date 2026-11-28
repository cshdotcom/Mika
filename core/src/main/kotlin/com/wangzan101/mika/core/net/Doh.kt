package com.wangzan101.mika.core.net

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import java.io.IOException
import java.net.InetAddress

/**
 * 把 [DohConfig] 变成可用的 DNS 解析([Dns]):
 * - DoH 关着时退回系统解析([Dns.SYSTEM]),前置解析照常单独生效;
 * - DoH 开着时用 [DnsOverHttps](okhttp-dnsoverhttps):DNS 查询经 HTTPS 发出,本机运营商 DNS 看不到;
 *   DoH 服务器自己的地址用系统解析(预设服务器带 bootstrap IP,不经系统解析、不怕污染);
 *   DoH 查询本身走用户设的网络代理([NetProxy.shared.client]),和其余连接一致;
 * - DoH 查询失败(服务器连不上、返回坏)时退回系统解析,App 不至于断网——代价是那一刻防不了污染;
 * - IP 字面量、本机/局域网名字([LocalHosts.isLocal])不走 DoH,系统照常。
 */
object Doh {
    /** 解析名按配置处理:前置域名替换只在这层做,调用方(OkHttp/本机代理)拿到的仍是原主机名。 */
    private class EffectiveDns(private val provider: () -> DohConfig?) : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val config = provider() ?: return Dns.SYSTEM.lookup(hostname)
            if (DohConfig.isIpLiteral(hostname) || LocalHosts.isLocal(hostname)) return Dns.SYSTEM.lookup(hostname)
            val query = config.queryName(hostname)
            if (!config.active) return system(query)
            return try {
                resolver(config).lookup(query)
            } catch (e: IOException) {
                system(query)
            } catch (e: RuntimeException) {
                system(query)
            }
        }

        private fun system(host: String): List<InetAddress> = Dns.SYSTEM.lookup(host)
    }

    /** 一份按需读取当前配置的 [Dns];配置改了不必换实例,下一次查询自动用新配置。 */
    fun dynamic(provider: () -> DohConfig?): Dns = EffectiveDns(provider)

    // DnsOverHttps 比较重(自己的 OkHttp 连接池),按配置缓存;配置变了(data class 相等比较)重建。
    @Volatile private var cached: Pair<DohConfig, Dns>? = null

    /** 当前配置对应的 DoH 解析器;内部缓存,配置变化时自动重建。 */
    @Synchronized
    fun resolver(config: DohConfig): Dns = cached?.takeIf { it.first == config }?.second ?: build(config).also { cached = config to it }

    private fun build(config: DohConfig): Dns {
        val url = config.server.trim().toHttpUrl()
        // 预设服务器带 bootstrap IP(字面量解析,不发 DNS 查询);给自定义地址留空时用系统解析
        val bootstrapHosts = mutableListOf<InetAddress>()
        config.bootstrapIps().forEach { ip ->
            runCatching { InetAddress.getByName(ip) }.getOrNull()?.let { bootstrapHosts += it }
        }
        return DnsOverHttps.Builder()
            // DoH 查询的传输层:走用户的网络代理,和 App 其余连接一致;它自己的 DNS 是 bootstrap(系统或预设 IP)
            .client(NetProxy.shared.client(OkHttpClient.Builder()))
            .url(url)
            .includeIPv6(true)
            .apply { if (bootstrapHosts.isNotEmpty()) bootstrapDnsHosts(bootstrapHosts) }
            .build()
    }
}
