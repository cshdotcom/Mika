package com.wangzan101.mika.log

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.Executors

/**
 * 错误类日志的采集入口与设置门面:设置 › 高级 › 开发者选项里「Debug 模式」开了才记新的;
 * 关掉后不再新增,旧日志保留(页面上还能看、能导出、能清空)。
 *
 * 采集范围(开启后):
 * - **业务错误**:任务失败、VNC 会话意外中断、助手连接失败这几处关键路径经 [capture]/[warn] 报进来;
 * - **异常堆栈**:带 Throwable 的捕获;
 * - **未捕获崩溃**:默认未捕获处理器([installCrashHandler])把崩溃同步写盘(fsync)后才交给系统,
 *   保证「进程死前最后一条完整落地」。
 * 普通信息级日志不强制记录(说明文字如实写)。部分底层框架/系统抛出的异常若不经这里的入口,
 * 无法捕获——需要系统 Logcat(设置里的兜底说明)。
 *
 * 写入在单线程 executor 上排队,崩溃走同步直写;任何失败都自己吞掉(采集工具绝不把宿主拖垮)。
 */
object ErrorLog {
    private const val TAG = "MikaLog"
    private const val PREFS = "error_log"
    private const val KEY_DEBUG = "debug"
    private const val KEY_WARN_TOO = "warn_too"
    private const val KEY_RETENTION_DAYS = "retention_days"
    private const val KEY_SEEN_CRASH = "seen_crash"

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "mika-errorlog").apply { isDaemon = true } }

    /** 进程内单例存储(filesDir/logs/error-log.txt);首次用时建目录。 */
    @Volatile private var storeField: ErrorLogStore? = null

    fun store(context: Context): ErrorLogStore =
        storeField ?: synchronized(this) {
            storeField ?: ErrorLogStore(File(File(context.applicationContext.filesDir, "logs"), ErrorLogStore.FILE_NAME)).also { storeField = it }
        }

    // ---- 设置(SharedPreferences,读写都在调用线程,量小) ----

    /** Debug 模式开关:关着的时候任何新日志都不记。 */
    fun debug(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_DEBUG, false)

    fun setDebug(context: Context, on: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_DEBUG, on).apply()
        if (!on) prune(context)
    }

    /** 「错误类日志」按哪个级别算:仅 Error,或 Error+Warn(警告也记、也默认展示)。 */
    fun warnIncluded(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_WARN_TOO, false)

    fun setWarnIncluded(context: Context, include: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_WARN_TOO, include).apply()
    }

    /** 错误日志保留时长(天);0 = 永久保留(仍受容量上限约束)。 */
    fun retentionDays(context: Context): Int =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_RETENTION_DAYS, 7)

    fun setRetentionDays(context: Context, days: Int) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_RETENTION_DAYS, days).apply()
        prune(context)
    }

    // ---- 采集入口(业务侧调用;未开启时静默) ----

    /** 记一条业务错误(带可选异常堆栈)。级别 Error。 */
    fun capture(context: Context, tag: String, message: String, t: Throwable? = null) {
        record(context, ErrorLogLevel.Error, tag, message, t?.let(::stackOf))
    }

    /** 记一条警告:仅当「错误类日志」选了 Error+Warn 才记。 */
    fun warn(context: Context, tag: String, message: String, t: Throwable? = null) {
        if (warnIncluded(context)) record(context, ErrorLogLevel.Warn, tag, message, t?.let(::stackOf))
    }

    private fun record(context: Context, level: ErrorLogLevel, tag: String, message: String, stack: String?) {
        if (!debug(context)) return
        try {
            executor.execute { runCatching { store(context).append(level, System.currentTimeMillis(), tag, message, stack) } }
        } catch (t: Throwable) {
            // executor 都起不来:直接放弃,采集工具不制造新问题
            Log.w(TAG, "could not queue an error log", t)
        }
    }

    // ---- 崩溃:同步落盘 + 记「已看见」 ----

    /**
     * 装上未捕获异常处理器:崩溃写盘(fsync)之后交给原处理器(系统的崩溃对话框照常)。
     * 每个进程只装一次([installed] 防 MikaApp 与入口重复装)。
     */
    @Volatile private var installed = false

    fun installCrashHandler(context: Context) {
        if (installed) return
        synchronized(this) {
            if (installed) return
            val app = context.applicationContext
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                runCatching {
                    store(app).append(
                        ErrorLogLevel.Crash, System.currentTimeMillis(), "crash",
                        "Uncaught ${throwable.javaClass.name}: ${throwable.message ?: "no message"} on ${thread.name}",
                        stackOf(throwable), sync = true,
                    )
                }
                previous?.uncaughtException(thread, throwable)
            }
            installed = true
        }
    }

    /** 上次崩溃(最新一条 Crash)且还没被用户「看过/跳过」的记录;给启动提示用。 */
    fun unseenCrash(context: Context): ErrorLogEntry? {
        if (!debug(context)) return null
        val latest = store(context).latest()?.takeIf { it.level == ErrorLogLevel.Crash } ?: return null
        val seen = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_SEEN_CRASH, 0L)
        return if (latest.id > seen) latest else null
    }

    /** 崩溃已处理(看过或跳过):下次启动不再提示,直到新的崩溃来。 */
    fun markCrashesSeen(context: Context) {
        val id = store(context).latest()?.takeIf { it.level == ErrorLogLevel.Crash }?.id ?: return
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(KEY_SEEN_CRASH, id).apply()
    }

    // ---- 保留策略 ----

    /** 按保留时长与容量清一遍(启动、改设置时各做一次;0 天=永久只按容量裁)。 */
    fun prune(context: Context) {
        val days = retentionDays(context)
        val keepSince = if (days <= 0) 0L else System.currentTimeMillis() - days * 24L * 60L * 60L * 1000
        runCatching { store(context).prune(keepSince) }
    }

    /** 崩溃堆栈的完整文本(cause 链逐层带 suppressed)。 */
    private fun stackOf(t: Throwable): String {
        val out = StringBuilder().apply {
            append(t.javaClass.name)
            t.message?.let { append(": ").append(it) }
            append('\n')
            t.stackTrace.forEach { append("    at ").append(it.toString()).append('\n') }
            var cause = t.cause
            var depth = 0
            while (cause != null && depth < 12) {
                append("Caused by: ").append(cause.javaClass.name)
                cause.message?.let { append(": ").append(it) }
                append('\n')
                cause.stackTrace.forEach { append("    at ").append(it.toString()).append('\n') }
                cause = cause.cause
                depth++
            }
        }
        return out.toString().trimEnd()
    }
}
