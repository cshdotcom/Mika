package com.wangzan101.mika.browser

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.core.content.FileProvider
import com.wangzan101.mika.cap.web.WebTab
import com.wangzan101.mika.core.net.NetProxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 安卓九(API 28 及以下)的浏览器下载。MediaStore「下载」集合、下载到公共目录的 Scoped Storage
 * 都是 API 29+;要往公共「下载」目录写文件还另需写存储权限。这里换一条零权限的路:
 * 所有下载(匿名与带 Cookie 的)都由应用自己带登录态下载到应用外部专属目录 files/Download,
 * 列表、取消、打开、分享全由应用管理,地址经 [WebFilesProvider] 以只读 content:// 交出。
 * API 29+ 仍走 [AuthenticatedBrowserDownloads] + 系统 DownloadManager,行为不变。
 */
internal class LegacyBrowserDownloads(context: Context) {
    private val app = context.applicationContext
    private val authority = "${app.packageName}.webfiles"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = browserDownloadClient(NetProxy.shared.client()) { url ->
        runBlocking(Dispatchers.Main.immediate) { WebTab.cookieManager().getCookie(url) }
    }

    /** 应用外部专属目录下的 Download;没有外部存储时退回内部 files/Download。 */
    private val dir: File = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        ?: File(app.filesDir, Environment.DIRECTORY_DOWNLOADS)

    private class Transfer(val file: File, val call: Call, initial: BrowserDownload) {
        @Volatile var item = initial
    }

    private val transfers = ConcurrentHashMap<Long, Transfer>()

    /** 进程内自增的负数 id;和已完成的文件用「文件名哈希取负」区分,两者都是负数,和系统下载的正 id 也分开。 */
    private val nextId = AtomicLong(1)

    // 第一次使用时清掉上次进程中断留下的半个文件(写一半的 .tmp)。
    private val cleanInterrupted by lazy {
        runCatching { dir.listFiles()?.filter { it.name.endsWith(TMP_SUFFIX) }?.forEach { it.delete() } }
    }

    fun enqueue(url: String, userAgent: String, name: String, mime: String?): String? = runCatching {
        cleanInterrupted
        dir.mkdirs()
        val call = client.newCall(Request.Builder().url(url).apply {
            if (userAgent.isNotBlank()) header("User-Agent", userAgent)
        }.build())
        val file = File(dir, DownloadNames.unique(name, takenNames()))
        val id = -nextId.getAndIncrement()
        // 负数 id 与 [AuthenticatedBrowserDownloads] 一致:交给系统下载的正 id 区分开。
        val initial = BrowserDownload(id, file.name, DownloadManager.STATUS_RUNNING, 0, -1, mime, 0,
            updatedAt = System.currentTimeMillis())
        val transfer = Transfer(file, call, initial)
        transfers[id] = transfer
        scope.launch { download(transfer) }
        file.name
    }.getOrNull()

    fun list(): List<BrowserDownload> {
        cleanInterrupted
        val active = transfers.values.map { it.item }
        val completed = runCatching {
            dir.listFiles()?.filterNot { it.name.endsWith(TMP_SUFFIX) }?.map { file ->
                val id = fileId(file.name)
                BrowserDownload(id, file.name, DownloadManager.STATUS_SUCCESSFUL,
                    file.length(), file.length(), null, 0, updatedAt = file.lastModified())
            }.orEmpty()
        }.getOrDefault(emptyList())
        return (completed + active).distinctBy { it.id }
    }

    fun remove(id: Long) {
        val transfer = transfers[id]
        if (transfer == null) {
            fileFor(id)?.let { file -> runCatching { file.delete() } }
        } else synchronized(transfer) {
            transfer.call.cancel()
            transfers.remove(id, transfer)
            runCatching { transfer.file.delete() }
            runCatching { File(transfer.file.parentFile, transfer.file.name + TMP_SUFFIX).delete() }
        }
    }

    /** 已完成文件的只读 content:// 地址;没完成时为 null。 */
    fun contentUri(id: Long): Uri? {
        if (transfers.containsKey(id)) return null
        val file = fileFor(id) ?: return null
        return runCatching { FileProvider.getUriForFile(app, authority, file) }.getOrNull()
    }

    private fun download(transfer: Transfer) {
        val id = transfer.item.id
        val tmp = File(transfer.file.parentFile, transfer.file.name + TMP_SUFFIX)
        try {
            transfer.call.execute().use { response ->
                val body = response.body
                if (!response.isSuccessful || body == null) throw IOException("Download HTTP ${response.code}")
                transfer.item = transfer.item.copy(total = body.contentLength())
                tmp.outputStream().use { output ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            transfer.item = transfer.item.copy(soFar = transfer.item.soFar + count)
                        }
                    }
                }
            }
            synchronized(transfer) {
                if (transfer.call.isCanceled()) return
                if (!tmp.renameTo(transfer.file)) throw IOException("Cannot publish download")
                transfer.item = transfer.item.copy(status = DownloadManager.STATUS_SUCCESSFUL)
                transfers.remove(id, transfer)
            }
        } catch (_: Exception) {
            synchronized(transfer) {
                if (transfers[id] !== transfer) return
                runCatching { tmp.delete() }
                transfer.item = transfer.item.copy(status = DownloadManager.STATUS_FAILED,
                    reason = DownloadManager.ERROR_HTTP_DATA_ERROR)
                transfers.values.filter { it.item.failed }.sortedByDescending { it.item.updatedAt }
                    .drop(BrowserDownloads.LIMIT).forEach { transfers.remove(it.item.id, it) }
            }
        }
    }

    private fun takenNames(): Set<String> =
        ((dir.listFiles()?.map { it.name } ?: emptyList()) + transfers.values.map { it.item.title }).toSet()

    /** 已完成文件的稳定 id:文件名哈希取负;重启后列表里的文件仍能对上同一个 id。 */
    private fun fileId(name: String): Long = -(name.hashCode().toLong() and 0x7fffffffL)

    private fun fileFor(id: Long): File? = dir.listFiles()?.firstOrNull { fileId(it.name) == id }

    private companion object {
        const val TMP_SUFFIX = ".mika-tmp"
    }
}
