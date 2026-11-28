package com.wangzan101.mika.media

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * 安卓九(API 28 及以下)的媒体导出。MediaStore 的「下载/音乐/相册」集合与 RELATIVE_PATH 写法都是
 * API 29+,往公共目录写文件还另需存储权限;这里换零权限的路:写进应用外部专属目录(与浏览器下载
 * 同一约定, Android/data/<包名>/files 下的 Download/Mika、Music/Mika、Pictures/Mika),重名加序号,
 * 地址经 WebFilesProvider 以只读 content:// 交出,别的 App 能读能分享。API 29+ 仍走 MediaStore,
 * 行为不变。
 */
object LegacyShareStore {

    /** 应用外部专属目录下按 [relPath] 建好的目录;没有外部存储时退回内部 files 对应目录。 */
    fun dir(context: Context, relPath: String): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return File(base, relPath).apply { mkdirs() }
    }

    /** 重名时仿 MediaStore 自动加序号,拿到不冲突的目标文件。 */
    fun uniqueTarget(dir: File, name: String): File {
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var candidate = File(dir, name)
        var n = 1
        while (candidate.exists()) {
            candidate = File(dir, "$stem ($n)$ext")
            n++
        }
        return candidate
    }

    /** 专属目录里的文件经 WebFilesProvider 交出的只读 content 地址。 */
    fun contentUri(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.webfiles", file)

    /**
     * 写进专属目录:先写 .tmp 再改名,中途被杀不留半个文件;[pump] 负责往流里写(顺便可做哈希/取消检查)。
     * 返回最终的只读 content 地址和实际文件。
     */
    fun saveStream(context: Context, relPath: String, name: String, pump: (OutputStream) -> Unit): Pair<Uri, File> {
        val dir = dir(context, relPath)
        val target = uniqueTarget(dir, name)
        val tmp = File(dir, "$name.tmp")
        try {
            tmp.outputStream().use(pump)
            if (!tmp.renameTo(target)) throw IOException("rename failed")
        } finally {
            if (tmp.exists()) tmp.delete()
        }
        return contentUri(context, target) to target
    }

    /** 字节数组版;[name] 的重名序号由系统换算,返回实际文件名沿用 MediaStore 的习惯。 */
    fun save(context: Context, relPath: String, name: String, bytes: ByteArray): Pair<Uri, File> =
        saveStream(context, relPath, name) { it.write(bytes) }
}
