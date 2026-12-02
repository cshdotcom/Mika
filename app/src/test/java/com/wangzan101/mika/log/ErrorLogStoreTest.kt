package com.wangzan101.mika.log

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 错误日志存储与查询的纯 JVM 单测:追加/读取/清空/保留策略/容量上限/转义还原。 */
class ErrorLogStoreTest {
    @get:Rule
    val dir = TemporaryFolder()

    /** 生产布局同构:存储文件在 logs/ 目录下、名字与 [ErrorLogStore.FILE_NAME] 一致。 */
    private fun store(): ErrorLogStore = ErrorLogStore(File(File(dir.root, "logs"), ErrorLogStore.FILE_NAME))

    @Test
    fun appendsAndReadsBackInOrder() {
        val s = store()
        s.append(ErrorLogLevel.Error, 1000L, "vnc", "boom", null)
        s.append(ErrorLogLevel.Crash, 2000L, "crash", "uncaught", "at a.b.c")
        val all = s.entries()
        assertEquals(2, all.size)
        assertEquals(ErrorLogLevel.Error, all[0].level)
        assertEquals(ErrorLogLevel.Crash, all[1].level)
        assertEquals("boom", all[0].message)
        assertEquals("at a.b.c", all[1].stack)
        assertTrue(all[1].id > all[0].id)
    }

    @Test
    fun tabsAndNewlinesSurviveTheRoundTrip() {
        val s = store()
        val tricky = "line1\n\tline2\\slash\ttab"
        s.append(ErrorLogLevel.Error, 1L, "ta\tg", tricky, "stack\nwith\ttabs")
        assertEquals(1, s.entries().size)
        val e = s.entries().first()
        assertEquals("ta\tg", e.tag)
        assertEquals(tricky, e.message)
        assertEquals("stack\nwith\ttabs", e.stack)
        // 一条记录永远一行:写入的行数与条数一致
        assertEquals(1, File(File(dir.root, "logs"), ErrorLogStore.FILE_NAME).readLines().size)
    }

    @Test
    fun corruptedLinesAreDroppedNotFatal() {
        val s = store()
        s.append(ErrorLogLevel.Error, 1L, "a", "one", null)
        File(File(dir.root, "logs"), ErrorLogStore.FILE_NAME).appendText("this is not a valid line\n")
        s.append(ErrorLogLevel.Error, 2L, "b", "two", null)
        val all = s.entries()
        assertEquals(listOf("one", "two"), all.map { it.message })
    }

    @Test
    fun clearRemovesEverything() {
        val s = store()
        s.append(ErrorLogLevel.Error, 1L, "a", "x", null)
        s.clear()
        assertEquals(0, s.entries().size)
        assertNull(s.latest())
    }

    @Test
    fun pruneDropsEntriesOlderThanTheCutoff() {
        val s = store()
        s.append(ErrorLogLevel.Error, 100L, "a", "old", null)
        s.append(ErrorLogLevel.Error, 10_000L, "b", "new", null)
        assertEquals(1, s.prune(5_000L))
        assertEquals(listOf("new"), s.entries().map { it.message })
        assertEquals(0, s.prune(5_000L))
    }

    @Test
    fun capacityCapDropsTheOldestFirst() {
        val s = store()
        for (i in 1..(ErrorLogStore.MAX_ENTRIES + 50)) {
            s.append(ErrorLogLevel.Error, i.toLong(), "t", "m$i", null)
        }
        assertEquals(ErrorLogStore.MAX_ENTRIES, s.entries().size)
        // 最早的 50 条被删:留下的是 m51 起
        assertEquals("m${51}", s.entries().first().message)
    }

    @Test
    fun queryFiltersByLevelCrashAndSearch() {
        val entries = listOf(
            ErrorLogEntry(1, 1L, ErrorLogLevel.Warn, "net", "retry later", null),
            ErrorLogEntry(2, 2L, ErrorLogLevel.Error, "vnc", "port busy", "java.net.BindException"),
            ErrorLogEntry(3, 3L, ErrorLogLevel.Crash, "crash", "Uncaught IllegalStateException: boom", "at Main.kt:9"),
        )
        // 默认只错误类:Warn 除外
        assertEquals(listOf(2L, 3L), ErrorLogQuery().apply(entries).map { it.id })
        // 全部日志
        assertEquals(listOf(1L, 2L, 3L), ErrorLogQuery(all = true).apply(entries).map { it.id })
        // 仅崩溃
        assertEquals(listOf(3L), ErrorLogQuery(crashOnly = true).apply(entries).map { it.id })
        // 搜索:报错文字
        assertEquals(listOf(2L), ErrorLogQuery(search = "port").apply(entries).map { it.id })
        // 搜索:堆栈里的异常类名
        assertEquals(listOf(2L), ErrorLogQuery(search = "BindException").apply(entries).map { it.id })
        // 搜索:Tag,大小写无关
        assertEquals(listOf(3L), ErrorLogQuery(search = "CRASH").apply(entries).map { it.id })
        // 搜索与级别叠加
        assertEquals(listOf(3L), ErrorLogQuery(crashOnly = true, search = "boom").apply(entries).map { it.id })
    }

    @Test
    fun entryTextIncludesTimeLevelTagAndStack() {
        val e = ErrorLogEntry(1, 0L, ErrorLogLevel.Crash, "crash", "boom", "at A")
        assertTrue(e.asText().contains("Crash"))
        assertTrue(e.asText().contains("crash"))
        assertTrue(e.asText().contains("boom"))
        assertTrue(e.asText().contains("at A"))
    }
}
