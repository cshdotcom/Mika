package com.wangzan101.mika.core.net

import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetAddress

/** 0.1.58:DoH「IPv6 优先」只重排地址、不改内容;开关关着原样返回。 */
class DohPreferIpv6Test {
    private val v6a = InetAddress.getByName("2400:3200::1")
    private val v6b = InetAddress.getByName("2400:3200::2")
    private val v4a = InetAddress.getByName("1.1.1.1")
    private val v4b = InetAddress.getByName("1.0.0.1")
    private val on = DohConfig(enabled = true, server = "https://doh.pub/dns-query", preferIpv6 = true)
    private val off = DohConfig(enabled = true, server = "https://doh.pub/dns-query", preferIpv6 = false)

    @Test fun ipv6FirstKeepsOrderInsideEachFamily() {
        assertEquals(listOf(v6a, v6b, v4a, v4b), Doh.preferIpv6(on, listOf(v4a, v6a, v4b, v6b)))
        assertEquals(listOf(v6b, v6a, v4b), Doh.preferIpv6(on, listOf(v4b, v6b, v6a)))
    }

    @Test fun switchOffLeavesTheAnswerUntouched() {
        assertEquals(listOf(v4a, v6a, v4b), Doh.preferIpv6(off, listOf(v4a, v6a, v4b)))
    }

    @Test fun singleFamilyAndEmptyAnswersAreReturnedAsIs() {
        assertEquals(listOf(v4a, v4b), Doh.preferIpv6(on, listOf(v4a, v4b)))
        assertEquals(listOf(v6a), Doh.preferIpv6(on, listOf(v6a)))
        assertEquals(emptyList<InetAddress>(), Doh.preferIpv6(on, emptyList()))
    }
}
