package com.wangzan101.mika.vnc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/** VNC 协议的纯逻辑校验:DES 密钥派生(RFB 规范的按位反转)与挑战加密的自洽性。 */
class VncCryptoTest {

    @Test
    fun `bits reverse both ways`() {
        assertEquals(0, reverseBits(0))
        assertEquals(0x80, reverseBits(1))
        assertEquals(1, reverseBits(0x80))
        assertEquals(0xF0, reverseBits(0x0F))
        assertEquals(0x0F, reverseBits(0xF0))
        assertEquals(0xFF, reverseBits(0xFF))
        assertEquals(0x96, reverseBits(0x69))
        // 任意字节反转两次回到自身
        for (b in 0..255) assertEquals(b, reverseBits(reverseBits(b)))
    }

    @Test
    fun `vnc key takes at most eight bytes`() {
        assertEquals(8, vncKey("1234").size)
        assertEquals(8, vncKey("12345678").size)
        assertEquals(8, vncKey("1234567890").size)
        // 短密码右侧补零
        assertArrayEquals(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0), vncKey(""))
        // 每个字节都是输入字节的位反转
        val key = vncKey("\u00ff\u0001")
        assertEquals(0xFF.toByte(), key[0])
        assertEquals(0x80.toByte(), key[1])
    }

    @Test
    fun `des challenge encrypts deterministically and differs from plaintext`() {
        val challenge = ByteArray(16) { (it * 17 + 3).toByte() }
        val cipher = Cipher.getInstance("DES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(vncKey("password"), "DES"))
        val once = cipher.doFinal(challenge)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(vncKey("password"), "DES"))
        val twice = cipher.doFinal(challenge)
        assertArrayEquals(once, twice)
        assertFalse(once.contentEquals(challenge))
        assertEquals(16, once.size)
    }

    @Test
    fun `different passwords encrypt differently`() {
        val challenge = ByteArray(16) { 0x55 }
        fun encrypt(password: String): ByteArray {
            val cipher = Cipher.getInstance("DES/ECB/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(vncKey(password), "DES"))
            return cipher.doFinal(challenge)
        }
        assertFalse(encrypt("alpha").contentEquals(encrypt("beta")))
        assertTrue(encrypt("alpha").contentEquals(encrypt("alpha")))
    }
}
