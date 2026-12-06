package io.github.yuxiximyxx.xiaoxingauto

import android.content.Context
import android.net.Uri
import de.robv.android.xposed.XposedBridge

/**
 * hook 侧（微信/支付宝进程）的诊断日志：双写——
 * 1. XposedBridge.log，进 LSPosed 日志；
 * 2. 后台线程经 [XiaoxingConfigProvider] 的 call("log") 送回模块进程
 *    落盘（[LogStore]），设置页可一键复制最近日志回传。
 *
 * 跨进程调用一律在守护线程里异步做、失败静默：日志通道坏掉
 * 不能影响支付 App 本身，更不能卡它的主线程。
 */
object DiagLog {

    fun log(context: Context?, tag: String, msg: String) {
        val line = "[$tag] $msg"
        try {
            XposedBridge.log("XiaoxingAuto: $line")
        } catch (t: Throwable) {
            // 非 hook 进程（如模块自身进程误调）时静默
        }
        val ctx = context ?: return
        Thread {
            val uri = Uri.parse("content://${ConfigStore.PROVIDER_AUTHORITY}")
            try {
                ctx.contentResolver.call(uri, ConfigStore.PROVIDER_METHOD_LOG, line, null)
            } catch (t: Throwable) {
                // v1.0.10：投递失败不再全静默——异常原文写进
                // LSPosed 日志（导出日志看不到时至少还有这一
                // 份），并延迟重试一次（模块进程冷启时第一下
                // 够不到是常见情形，重试能救回大半）。
                try {
                    XposedBridge.log("XiaoxingAuto: 诊断日志投递失败，1.5s 后重试一次：$t")
                } catch (ignored: Throwable) {
                }
                try {
                    Thread.sleep(1500)
                } catch (ignored: InterruptedException) {
                    return@Thread
                }
                try {
                    ctx.contentResolver.call(uri, ConfigStore.PROVIDER_METHOD_LOG, line, null)
                } catch (t2: Throwable) {
                    try {
                        XposedBridge.log("XiaoxingAuto: 诊断日志重试仍失败：$t2")
                    } catch (ignored: Throwable) {
                    }
                }
            }
        }.apply { isDaemon = true; name = "xa-diag-log" }.start()
    }
}
