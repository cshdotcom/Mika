package com.wangzan101.mika.core.net

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit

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
            if (!config.active) return preferIpv6(config, system(query))
            return try {
                preferIpv6(config, resolver(config).lookup(query))
            } catch (e: IOException) {
                preferIpv6(config, system(query))
            } catch (e: RuntimeException) {
                preferIpv6(config, system(query))
            }
        }

        /** IPv6 优先:解析结果里 IPv6 排到 IPv4 前面(OkHttp 按顺序试连,排前面就是先连);没开或只有一种地址时原样。 */
        private fun preferIpv6(config: DohConfig, addresses: List<InetAddress>): List<InetAddress> {
            if (!config.preferIpv6) return addresses
            return addresses.filter { it is java.net.Inet6Address } + addresses.filter { it !is java.net.Inet6Address }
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

    /** 测速用的探针名与单步超时。 */
    private const val PROBE_HOST = "example.com"
    private const val PROBE_TIMEOUT_MS = 3500L

    /**
     * 给一个预设服务器实测一次真实解析(含建连和 TLS 握手)的延迟,毫秒;连不上、超时、解析不出都返回 null。
     * 设置页「服务器测速」用;阻塞调用,放到 IO 线程上跑。不走 [resolver] 的缓存,也不影响正在用的解析器。
     */
    fun probe(preset: DohPreset, host: String = PROBE_HOST): Long? = runCatching {
        val quick = NetProxy.shared.client(OkHttpClient.Builder()).newBuilder()
            .connectTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(PROBE_TIMEOUT_MS * 2, TimeUnit.MILLISECONDS)
            .build()
        val config = DohConfig(enabled = true, server = preset.url, bootstrap = preset.bootstrap)
        val started = System.nanoTime()
        build(config, quick).lookup(host)
        (System.nanoTime() - started) / 1_000_000
    }.getOrNull()

    private fun build(config: DohConfig, client: OkHttpClient? = null): Dns {
        val url = config.server.trim().toHttpUrl()
        // 预设服务器带 bootstrap IP(字面量解析,不发 DNS 查询);给自定义地址留空时用系统解析
        val bootstrapHosts = mutableListOf<InetAddress>()
        config.bootstrapIps().forEach { ip ->
            runCatching { InetAddress.getByName(ip) }.getOrNull()?.let { bootstrapHosts += it }
        }
        return DnsOverHttps.Builder()
            // DoH 查询的传输层:走用户的网络代理,和 App 其余连接一致;它自己的 DNS 是 bootstrap(系统或预设 IP)
            .client(client ?: NetProxy.shared.client(OkHttpClient.Builder()))
            .url(url)
            .includeIPv6(true)
            .apply { if (bootstrapHosts.isNotEmpty()) bootstrapDnsHosts(bootstrapHosts) }
            .build()
    }
}
