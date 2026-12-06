package io.github.yuxiximyxx.xiaoxingauto

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 诊断日志导出（v1.0.6）：日志全文太长，输入法剪贴板装不下，
 * 改走文件——[LogStore.readAll] 的全文写成带时间戳的 .txt，
 * 一份进 cacheDir/exports 供 FileProvider 拉起系统分享面板，
 * 一份尽力存进公共「下载」目录（MediaStore Downloads 集合，
 * minSdk 34 免存储权限）。存下载失败不报错、不影响分享。
 */
object LogExport {

    private val fileStampFmt = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US)

    fun newFileName(): String =
        "xiaoxingauto-log-${fileStampFmt.format(Date())}.txt"

    /** 写进 cacheDir/exports/ 供 FileProvider 分享；失败返回 null。 */
    fun writeShareCopy(context: Context, fileName: String, content: String): File? {
        return try {
            val dir = File(context.cacheDir, "exports").apply { mkdirs() }
            File(dir, fileName).apply { writeText(content) }
        } catch (t: Throwable) {
            null
        }
    }

    /** 尽力存一份到公共「下载」目录；成败只作提示用，失败不抛。 */
    fun saveToDownloads(context: Context, fileName: String, content: String): Boolean {
        return try {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return false
            val ok = resolver.openOutputStream(uri)?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                true
            } ?: false
            val done = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(uri, done, null, null)
            ok
        } catch (t: Throwable) {
            false
        }
    }
}
