package io.github.yuxiximyxx.xiaoxingauto

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 诊断日志的落盘存储（本应用进程内）：hook 侧（微信/支付宝
 * 进程）经 [XiaoxingConfigProvider] 的 call("log") 把日志行送进来，
 * 由 Provider 调 [append] 写进本应用私有目录的 diag.log；
 * 设置页「复制最近日志」读同一份文件。
 *
 * 只存诊断文本（页面类名、提取到的字段、页面原文摘录），不存
 * 配置与账目数据。文件超过上限时裁掉旧的一半，防无限增长。
 */
object LogStore {

    private const val FILE_NAME = "xiaoxingauto_diag.log"
    private const val MAX_BYTES = 256 * 1024
    private const val KEEP_BYTES = 128 * 1024
    private const val MAX_READ_LINES = 300

    private val lock = Any()
    private val timeFmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    fun append(context: Context, line: String) {
        synchronized(lock) {
            try {
                val f = file(context)
                val stamped = "${timeFmt.format(Date())} $line"
                f.appendText(stamped + "\n")
                if (f.length() > MAX_BYTES) {
                    val text = f.readText()
                    val tail = if (text.length > KEEP_BYTES) {
                        text.substring(text.length - KEEP_BYTES)
                    } else {
                        text
                    }
                    // 从行首对齐，避免半行开头
                    val nl = tail.indexOf('\n')
                    f.writeText(if (nl >= 0) tail.substring(nl + 1) else tail)
                }
            } catch (t: Throwable) {
                // 日志写失败绝不影响记账主流程
            }
        }
    }

    /** 落盘日志全文（导出日志文件用）：与设置页读的是同一份 diag.log，不做行数截断。 */
    fun readAll(context: Context): String {
        synchronized(lock) {
            return try {
                val f = file(context)
                if (f.exists()) f.readText() else ""
            } catch (t: Throwable) {
                ""
            }
        }
    }

    /** 最后 [n] 行（复制用，剪贴板装得下的量）：返回 (总行数 to 文本)。 */
    fun readLastLines(context: Context, n: Int): Pair<Int, String> {
        synchronized(lock) {
            return try {
                val f = file(context)
                if (!f.exists()) return 0 to ""
                val lines = f.readLines()
                lines.size to lines.takeLast(n).joinToString("\n")
            } catch (t: Throwable) {
                0 to ""
            }
        }
    }

    /** 最近 [MAX_READ_LINES] 行（含行数统计），设置页复制/展示用。 */
    fun readRecent(context: Context): Pair<Int, String> {
        synchronized(lock) {
            return try {
                val f = file(context)
                if (!f.exists()) return 0 to ""
                val lines = f.readLines()
                val recent = lines.takeLast(MAX_READ_LINES)
                lines.size to recent.joinToString("\n")
            } catch (t: Throwable) {
                0 to ""
            }
        }
    }

    fun clear(context: Context) {
        synchronized(lock) {
            try {
                file(context).delete()
            } catch (t: Throwable) {
                // 同上，静默
            }
        }
    }
}
