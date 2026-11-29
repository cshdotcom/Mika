package com.wangzan101.mika.vnc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * VNC 12 语言字符串的完备性守护:新增的来源/等待/失败原因字符串哪门语言漏了一条,
 * 那门语言上就回落成英文甚至抛资源缺失——构建期发现比用户界面上发现便宜得多。
 */
class VncStringsTest {

    private val locales = listOf(
        "values", "values-zh", "values-b+zh+Hant", "values-ar", "values-es", "values-fa",
        "values-in", "values-ja", "values-ko", "values-pt", "values-ru", "values-tr",
    )

    private fun namesOf(folder: String): Set<String> {
        val file = File("src/main/res/$folder/strings_vnc.xml")
        assertTrue("strings_vnc.xml missing for $folder from ${File(".").absolutePath}", file.exists())
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        return doc.getElementsByTagName("string").let { nodes ->
            (0 until nodes.length).map { (nodes.item(it) as org.w3c.dom.Element).getAttribute("name") }.toSet()
        }
    }

    @Test
    fun everyLocaleCarriesEveryVncString() {
        val reference = namesOf("values")
        assertTrue("reference locale unexpectedly small (${reference.size})", reference.size >= 50)
        for (folder in locales.drop(1)) {
            assertEquals("VNC strings differ in $folder", reference, namesOf(folder))
        }
    }

    @Test
    fun newSourceStringsArePresent() {
        val reference = namesOf("values")
        val required = listOf(
            "vnc_source", "vnc_source_sub", "vnc_source_auto", "vnc_source_shell", "vnc_source_projection",
            "vnc_waiting_shell", "vnc_waiting_auto", "vnc_projection_failed", "vnc_notif_waiting_reason",
        )
        for (name in required) {
            assertTrue("missing $name in reference locale", name in reference)
        }
    }
}
