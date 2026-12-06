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
            try {
                val uri = Uri.parse("content://${ConfigStore.PROVIDER_AUTHORITY}")
                ctx.contentResolver.call(uri, ConfigStore.PROVIDER_METHOD_LOG, line, null)
            } catch (t: Throwable) {
                // Provider 没起来时丢弃这一行，不重试不打扰
            }
        }.apply { isDaemon = true; name = "xa-diag-log" }.start()
    }
}
