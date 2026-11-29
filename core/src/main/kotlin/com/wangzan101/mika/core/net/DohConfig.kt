package com.wangzan101.mika.core.net

/**
 * 安全 DNS(DoH)与「ECH 前置域名」的设置(参照 fluxdo 的做法):
 * - [enabled]/[server]:DNS 查询经 HTTPS 发给 DoH 服务器(可自定义),本机运营商 DNS 看不到也改不了;
 *   [bootstrap] 是给 DoH 服务器自己 bootstrap 的 IP(可选,预设服务器自动带)。
 * - [ech]:前置域名解析——把列表里域名的 DNS 查询换成 [EchFronting.frontDomain](Cloudflare 的公共 ECH 入口),
 *   再以真实主机名连接。Cloudflare 边缘的站点照常可达,DNS 污染对其失效;与 fluxdo 的 EchDnsPolicy 同款。
 *   安卓九的内核做不了 TLS 层 ECH(需要新版 Chromium/安卓 17+ 的 API),这是应用层可用的同效方案。
 *
 * 安卓九版:应用自己的连接(OkHttp)与内置浏览器(本机安全 DNS 代理,见 app 层 WebDohProxy)共用这一份配置。
 */
data class DohConfig(
    val enabled: Boolean = false,
    /** DoH 服务器的完整 https:// 地址;空串表示只用前置解析。 */
    val server: String = "",
    /** DoH 服务器自己的 bootstrap IP,逗号分隔;预设服务器自动填。 */
    val bootstrap: String = "",
    val ech: EchFronting = EchFronting(),
    /** IPv6 优先(与 fluxdo 的 preferIPv6 同款):同一个名字 IPv4/IPv6 都解析到时,IPv6 排在前面先连。 */
    val preferIpv6: Boolean = false,
) {
    /** DoH 配置是否实际生效(开了且有合法服务器地址)。 */
    val active: Boolean get() = enabled && validServer(server)

    /** 生效的 bootstrap IP 列表(用户填的;预设服务器也可直接带在 server 里查表)。 */
    fun bootstrapIps(): List<String> = bootstrap.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * [host] 的 DNS 查询名:前置解析开着、且 [host] 在列表里(或其子域)时换成前置域名,其余原样。
     * 与 fluxdo 一致:只换 DNS 查询名,连接仍带真实主机名(SNI/Host)。
     */
    fun queryName(host: String): String =
        if (ech.enabled && ech.covers(host)) ech.frontDomain else host

    override fun toString(): String = "Doh(enabled=$enabled, server=$server, ech=${ech.enabled},${ech.domains.size} domains)"

    companion object {
        /** Cloudflare 的公共 ECH 入口,与 fluxdo 用的同一个。 */
        const val CLOUDFLARE_ECH_ENTRY = "cloudflare-ech.com"

        /**
         * DoH 服务器地址是否合法:完整 https:// 地址、带主机名(实际可用的 DoH 端点都是域名,
         * 不认 IPv6 字面量写法)。
         */
        fun validServer(url: String): Boolean {
            val u = url.trim()
            if (!u.startsWith("https://", ignoreCase = true) || u.length <= 8) return false
            val hostPart = u.substringAfter("://").substringBefore('/')
            if (hostPart.isBlank() || hostPart.contains(' ')) return false
            val host = hostPart.substringBefore(':').removeSurrounding("[", "]")
            return host.isNotBlank() && '.' in host
        }

        /** [host] 是不是 IP 字面量(不走 DNS)。 */
        fun isIpLiteral(host: String): Boolean {
            if (host.isEmpty()) return false
            if (':' in host) return true
            val parts = host.split('.')
            if (parts.size != 4) return false
            return parts.all { p -> p.isNotEmpty() && (p.toIntOrNull() ?: -1) in 0..255 }
        }

        /** 域名写法是否合法(前置域名列表用):完整主机名,不是 IP/URL/通配符。 */
        fun validDomain(value: String): Boolean {
            val host = value.trim().trimEnd('.').lowercase()
            if (host.length !in 4..253 || '.' !in host || isIpLiteral(host)) return false
            return host.split('.').all { label ->
                label.isNotEmpty() && label.length <= 63 &&
                    label.first().isLetterOrDigit() && label.last().isLetterOrDigit() &&
                    label.all { it == '-' || it.isLetterOrDigit() }
            }
        }
    }
}

/** 「ECH 前置域名」开关与域名列表;[frontDomain] 固定为 Cloudflare 公共入口(与 fluxdo 同款)。 */
data class EchFronting(
    val enabled: Boolean = false,
    val domains: List<String> = emptyList(),
    val frontDomain: String = DohConfig.CLOUDFLARE_ECH_ENTRY,
) {
    /** [host] 是否被列表覆盖:精确匹配或子域。 */
    fun covers(host: String): Boolean {
        val h = host.trim().trimEnd('.').lowercase()
        val normalized = domains.map { it.trim().trimEnd('.').lowercase() }
        return normalized.any { h == it || h.endsWith(".$it") }
    }
}

/** 常用 DoH 预设(名字、地址、bootstrap IP);自定义地址直接填。 */
data class DohPreset(val name: String, val url: String, val bootstrap: String)

/** 内置的几个 DoH 服务器;国内可用的排在前面。 */
val DOH_PRESETS: List<DohPreset> = listOf(
    DohPreset("AliDNS", "https://dns.alidns.com/dns-query", "223.5.5.5, 223.6.6.6"),
    DohPreset("DNSPod", "https://doh.pub/dns-query", "119.29.29.29"),
    DohPreset("Cloudflare", "https://cloudflare-dns.com/dns-query", "1.1.1.1, 1.0.0.1"),
    DohPreset("Google", "https://dns.google/dns-query", "8.8.8.8, 8.8.4.4"),
    DohPreset("Quad9", "https://dns.quad9.net/dns-query", "9.9.9.9"),
)
