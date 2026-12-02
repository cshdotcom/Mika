package com.wangzan101.mika.log

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** 错误类日志的级别:警告(用户按设置可算可不算)、业务错误、未捕获崩溃。 */
enum class ErrorLogLevel { Warn, Error, Crash }

/** 一条错误类日志记录。字段对齐日志页的展示:时间、级别标记、Tag、报错内容、完整堆栈(可折叠)。 */
data class ErrorLogEntry(
    val id: Long,
    val atMs: Long,
    val level: ErrorLogLevel,
    val tag: String,
    val message: String,
    val stack: String?,
) {
    /** 导出/复制用的整段文字:时间、级别、Tag、内容,堆栈另起一行。 */
    fun asText(): String {
        val head = "${formatTime(atMs)} ${level.name} $tag: $message"
        return if (stack.isNullOrEmpty()) head else "$head\n$stack"
    }
}

/** 秒级可读时间:日志条目只有毫秒精度需求,时区跟随设备。 */
fun formatTime(ms: Long): String = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT).let {
    it.timeZone = java.util.TimeZone.getDefault()
    it.format(java.util.Date(ms))
}

/**
 * 错误类日志的本地存储:一行一条的追加式文件(`error-log.txt`),崩溃路径上写完还 fsync,
 * 保证「进程死前最后一条崩溃日志完整落地」。
 *
 * - 文件格式:`id\t时间\t级别\tTag\t内容\t堆栈`,制表符分隔;内容/Tag/堆栈里的 `\t`、`\n`、`\n`
 *   用转义写回,读的时候还原——一行一条,崩溃中断不会弄坏别的行,坏行整条丢弃。
 * - 容量上限([MAX_ENTRIES]):超出删最旧的;调用侧的「保留时长」到期的整段剪掉(见 [prune])。
 * - 变更走 [changes](自增版本号):日志页 collect 它再重读一遍,天然就是「实时滚动」。
 *
 * 纯 JVM 实现(不碰 Android API),单测直接建临时目录跑;App 侧经 [ErrorLog] 拿单例。
 */
class ErrorLogStore(private val file: File) {
    private val lock = Any()

    /** 每次写入/清空/修剪后自增;界面拿它当「数据变了」的信号。 */
    private val _changes = MutableStateFlow(0L)
    val changes: StateFlow<Long> get() = _changes

    /** 追加一条。崩溃路径要求「写完才许死」:[sync] 为真时 fsync 落盘再返回。 */
    fun append(level: ErrorLogLevel, atMs: Long, tag: String, message: String, stack: String?, sync: Boolean = false): ErrorLogEntry {
        val entry = ErrorLogEntry(nextId(), atMs, level, tag.trimTo(TAG_MAX), message.trimTo(MESSAGE_MAX), stack?.trimTo(STACK_MAX))
        synchronized(lock) {
            file.parentFile?.mkdirs()
            FileOutputStream(file, true).use { out ->
                out.write(encode(entry).toByteArray(Charsets.UTF_8))
                out.write('\n'.code)
                if (sync) runCatching { out.fd.sync() }
            }
            trimToCapLocked()
            _changes.value++
        }
        return entry
    }

    /** 当前全部条目(旧在前);坏行静默丢弃,不因半条日志打不开整页。 */
    fun entries(): List<ErrorLogEntry> = synchronized(lock) { readAllLocked() }

    /** 全部清空。 */
    fun clear() {
        synchronized(lock) {
            runCatching { if (file.isFile) file.delete() }
            _changes.value++
        }
    }

    /** 剪掉 [olderThanMs] 之前的条目;返回剪了几条。保留策略到期清理在启动和设置变化时各做一次。 */
    fun prune(olderThanMs: Long): Int {
        if (olderThanMs <= 0) return 0
        synchronized(lock) {
            val all = readAllLocked()
            val keep = all.filter { it.atMs >= olderThanMs }
            if (keep.size == all.size) return 0
            rewriteLocked(keep)
            _changes.value++
            return all.size - keep.size
        }
    }

    /** 最新一条(启动时问「上次有没有崩溃」用);没有为 null。 */
    fun latest(): ErrorLogEntry? = synchronized(lock) { readAllLocked().lastOrNull() }

    private fun nextId(): Long = latest()?.let { it.id + 1 } ?: (System.currentTimeMillis() / 1000)

    private fun readAllLocked(): List<ErrorLogEntry> {
        if (!file.isFile) return emptyList()
        return try {
            file.readLines(Charsets.UTF_8).mapNotNull(::decode)
        } catch (e: IOException) {
            emptyList()
        }
    }

    /** 容量上限:超出的连着最旧的一起删,写一条删一次的量级很小。 */
    private fun trimToCapLocked() {
        val all = readAllLocked()
        if (all.size <= MAX_ENTRIES) return
        rewriteLocked(all.takeLast(MAX_ENTRIES))
    }

    private fun rewriteLocked(keep: List<ErrorLogEntry>) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        runCatching {
            FileOutputStream(tmp, false).use { out ->
                for (e in keep) {
                    out.write(encode(e).toByteArray(Charsets.UTF_8))
                    out.write('\n'.code)
                }
            }
            if (tmp.isFile) {
                if (file.isFile) file.delete()
                if (!tmp.renameTo(file)) {
                    // 换名不成(个别系统上重写被占):退回内容覆盖,记录不丢
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
            }
        }.onFailure { runCatching { tmp.delete() } }
    }

    companion object {
        /** 容量上限:条数优先(页面上限可控),字节数再兜一道;附在设置里的「容量上限提示」。 */
        const val MAX_ENTRIES = 2000
        const val MAX_BYTES = 4 * 1024 * 1024
        private const val TAG_MAX = 64
        private const val MESSAGE_MAX = 2000
        private const val STACK_MAX = 16_000

        /** 条目文件的存放名(由 [ErrorLog.store] 挂到 filesDir/logs 下)。 */
        const val FILE_NAME = "error-log.txt"

        /** 单字段的长度上限:超长截断(保留开头——开头有类名和关键信息)。 */
        internal fun String.trimTo(max: Int): String = if (length <= max) this else take(max)

        /** 行编码:字段里的 `\t`、换行、反斜杠转成 `\\t` 这类序列,保证一条记录永远一行。 */
        internal fun encode(e: ErrorLogEntry): String = listOf(
            e.id.toString(), e.atMs.toString(), e.level.name, escape(e.tag), escape(e.message), escape(e.stack ?: ""),
        ).joinToString("\t")

        internal fun decode(line: String): ErrorLogEntry? = runCatching {
            val parts = line.split('\t')
            if (parts.size != 6) return@runCatching null
            val level = ErrorLogLevel.valueOf(parts[2])
            ErrorLogEntry(
                parts[0].toLong(), parts[1].toLong(), level,
                unescape(parts[3]), unescape(parts[4]),
                unescape(parts[5]).takeIf { it.isNotEmpty() },
            )
        }.getOrNull()

        private fun escape(s: String): String = s
            .replace("\\", "\\\\")
            .replace("\t", "\\t")
            .replace("\n", "\\n")
            .replace("\r", "\\r")

        private fun unescape(s: String): String {
            val out = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    when (s[i + 1]) {
                        't' -> { out.append('\t'); i += 2 }
                        'n' -> { out.append('\n'); i += 2 }
                        'r' -> { out.append('\r'); i += 2 }
                        '\\' -> { out.append('\\'); i += 2 }
                        else -> { out.append(c); i += 1 }
                    }
                } else {
                    out.append(c)
                    i += 1
                }
            }
            return out.toString()
        }
    }
}

/** 日志页的查询条件:级别(默认只错误类)、是否仅崩溃、搜索词(匹配内容、异常类名、Tag)。 */
data class ErrorLogQuery(
    /** 全部日志还是只错误类(默认只错误类:Warn 按设置算进来);设为真即「全部日志」。 */
    val all: Boolean = false,
    /** 只展示崩溃类未捕获异常。 */
    val crashOnly: Boolean = false,
    val search: String = "",
) {
    /** 按当前条件过滤。搜索词大小写无关,命中报错文字、堆栈里的异常类名或 Tag。 */
    fun apply(entries: List<ErrorLogEntry>): List<ErrorLogEntry> {
        var out = entries.asSequence()
        if (crashOnly) out = out.filter { it.level == ErrorLogLevel.Crash }
        if (!all) out = out.filter { it.level != ErrorLogLevel.Warn }
        val q = search.trim()
        if (q.isNotEmpty()) {
            val needle = q.lowercase()
            out = out.filter { it.message.lowercase().contains(needle) || it.tag.lowercase().contains(needle) || (it.stack ?: "").lowercase().contains(needle) }
        }
        return out.toList()
    }
}
