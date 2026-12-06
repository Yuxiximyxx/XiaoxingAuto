package io.github.yuxiximyxx.xiaoxingauto

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.TextView
import de.robv.android.xposed.XposedHelpers
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * 账单页识别通道（v1.0.1 新增）：在微信/支付宝进程内注册
 * Activity 生命周期回调，当前台 Activity 疑似支付成功页/
 * 账单详情页时，遍历其 View 树（含弹窗窗口）收集全部
 * TextView 文本，交给 [BillPageParser] 按账单语义提取金额、
 * 商户、时间、方向，命中后走与通知通道相同的确认窗流程。
 *
 * 页面判定双条件：类名关键词只是初筛（wallet/bill/cashier/
 * pay/trade/order/h5/webview…），最终以文本里同时有金额与
 * 账单语义为准，不绑死任何混淆类名。页面是 WebView（H5）
 * 时尝试 evaluateJavascript 取 innerText，拿不到就跳过。
 *
 * 诊断：每个 Activity 类名首次出现记一行；疑似页面命中记
 * 字段、未命中记原因 + 页面原文摘录，方便真机回传修规则。
 * 全部经 [DiagLog] 双写（LSPosed 日志 + 模块落盘日志）。
 */
object PageCapture {

    private val CLASS_KEYWORDS = listOf(
        "wallet", "bill", "cashier", "pay", "trade", "order",
        "receipt", "transfer", "h5", "webview", "nebul",
        "money", "balance", "record", "detail",
    )

    private class ScanState {
        var triggered = false
        var missLogged = false
        var jsTried = false
    }

    private val seenClasses = ConcurrentHashMap.newKeySet<String>()
    private val states = WeakHashMap<Activity, ScanState>()
    private val pending = WeakHashMap<Activity, MutableList<Runnable>>()
    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var installed = false

    fun install(app: Application, source: String) {
        if (installed) return
        installed = true
        try {
            app.registerActivityLifecycleCallbacks(object :
                Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) {
                    onResumed(activity, source)
                }

                override fun onActivityPaused(activity: Activity) {
                    pending.remove(activity)?.forEach { handler.removeCallbacks(it) }
                }

                override fun onActivityDestroyed(activity: Activity) {
                    states.remove(activity)
                    pending.remove(activity)
                }

                override fun onActivityCreated(a: Activity, b: Bundle?) {}
                override fun onActivityStarted(a: Activity) {}
                override fun onActivityStopped(a: Activity) {}
                override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            })
            DiagLog.log(app, "page", "账单页识别已装载（$source）")
        } catch (t: Throwable) {
            DiagLog.log(app, "page", "账单页识别装载失败: $t")
        }
    }

    private fun onResumed(activity: Activity, source: String) {
        val className = activity.javaClass.name
        if (seenClasses.add(className)) {
            DiagLog.log(activity, "page", "activity: $className")
        }
        val config = ConfigStore.fetchCached(activity.applicationContext)
        if (!config.enabled || !config.billPageEnabled) return
        if (source == Config.SOURCE_WECHAT && !config.wechatEnabled) return
        if (source == Config.SOURCE_ALIPAY && !config.alipayEnabled) return
        val lower = className.lowercase()
        if (CLASS_KEYWORDS.none { lower.contains(it) }) return

        val state = states.getOrPut(activity) { ScanState() }
        val list = pending.getOrPut(activity) { ArrayList() }
        // 页面内容常异步渲染：600ms 扫一次、2s 再补扫一次；
        // 触发与日志都有状态位去重，不会叠窗/刷屏。
        list.add(Runnable { scan(activity, source, state, last = false) }.also {
            handler.postDelayed(it, 600)
        })
        list.add(Runnable { scan(activity, source, state, last = true) }.also {
            handler.postDelayed(it, 2000)
        })
    }

    private fun scan(activity: Activity, source: String, state: ScanState, last: Boolean) {
        if (state.triggered) return
        if (activity.isFinishing || activity.isDestroyed) return
        val items = ArrayList<TextItem>()
        val webviews = ArrayList<WebView>()
        for (root in allWindowRoots(activity)) {
            collect(root, items, webviews, intArrayOf(4000))
        }
        val outcome = BillPageParser.parse(items)
        if (outcome.bill != null) {
            onHit(activity, source, state, outcome.bill)
            return
        }
        if (webviews.isNotEmpty() && !state.jsTried) {
            state.jsTried = true
            tryWebViewText(activity, source, state, webviews, items, outcome.reason)
            return
        }
        if (last && !state.missLogged) {
            state.missLogged = true
            logMiss(activity, outcome.reason, items)
        }
    }

    private fun onHit(activity: Activity, source: String, state: ScanState, bill: ParsedBill) {
        state.triggered = true
        val timeText = bill.timeMillis?.let {
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date(it))
        } ?: "无"
        DiagLog.log(
            activity, "page-hit",
            "${activity.javaClass.name} ${bill.type} ¥${bill.amount} 商户=${bill.merchant} 时间=$timeText",
        )
        ConfirmLauncher.launch(
            ctx = activity,
            source = source,
            type = bill.type,
            amount = bill.amount,
            merchant = bill.merchant,
            timeMillis = bill.timeMillis ?: System.currentTimeMillis(),
            channel = ConfirmActivity.CHANNEL_PAGE,
        )
    }

    private fun logMiss(activity: Activity, reason: String, items: List<TextItem>) {
        val excerpt = items.joinToString(" | ") { it.text.trim() }.take(400)
        DiagLog.log(
            activity, "page-miss",
            "${activity.javaClass.name} 未命中：$reason；原文摘录：$excerpt",
        )
    }

    /** H5 页面：取最大的 WebView 的 innerText 再解析一次，拿不到就按未命中记日志。 */
    private fun tryWebViewText(
        activity: Activity,
        source: String,
        state: ScanState,
        webviews: List<WebView>,
        baseItems: List<TextItem>,
        treeReason: String,
    ) {
        val wv = webviews.maxByOrNull { it.width * it.height } ?: return
        try {
            wv.evaluateJavascript("document.body ? document.body.innerText : ''") { result ->
                if (state.triggered || activity.isFinishing || activity.isDestroyed) {
                    return@evaluateJavascript
                }
                val text = decodeJsString(result)
                if (text.isNullOrBlank()) {
                    if (!state.missLogged) {
                        state.missLogged = true
                        logMiss(activity, "$treeReason；WebView 文本为空", baseItems)
                    }
                    return@evaluateJavascript
                }
                val merged = ArrayList(baseItems)
                text.split('\n').map { it.trim() }.filter { it.isNotBlank() }
                    .forEach { merged.add(TextItem(it, 0f)) }
                val outcome = BillPageParser.parse(merged)
                if (outcome.bill != null) {
                    onHit(activity, source, state, outcome.bill)
                } else if (!state.missLogged) {
                    state.missLogged = true
                    logMiss(activity, "WebView：${outcome.reason}", merged)
                }
            }
        } catch (t: Throwable) {
            if (!state.missLogged) {
                state.missLogged = true
                logMiss(activity, "$treeReason；WebView 取文本失败: $t", baseItems)
            }
        }
    }

    private fun decodeJsString(result: String?): String? {
        if (result.isNullOrBlank() || result == "null") return null
        return try {
            org.json.JSONArray("[$result]").optString(0).ifBlank { null }
        } catch (t: Throwable) {
            result.trim().trim('"')
                .replace("\\n", "\n").replace("\\\"", "\"").replace("\\\\", "\\")
                .ifBlank { null }
        }
    }

    /** 活动窗口 + WindowManager 里的全部窗口根（弹窗/浮层在独立窗口里）。 */
    private fun allWindowRoots(activity: Activity): List<View> {
        val roots = ArrayList<View>()
        try {
            activity.window?.decorView?.let { roots.add(it) }
        } catch (t: Throwable) {
            // 忽略，走下面的全局窗口兜底
        }
        try {
            val clazz = Class.forName("android.view.WindowManagerGlobal")
            val instance = clazz.getMethod("getInstance").invoke(null)
            val mViews = XposedHelpers.getObjectField(instance, "mViews")
            val views: List<*> = when (mViews) {
                is List<*> -> mViews
                is Array<*> -> mViews.toList()
                else -> emptyList<Any>()
            }
            for (v in views) {
                if (v is View && v !in roots) roots.add(v)
            }
        } catch (t: Throwable) {
            // 拿不到全局窗口就只用 decorView，不影响主路径
        }
        return roots
    }

    private fun collect(
        view: View,
        out: MutableList<TextItem>,
        webviews: MutableList<WebView>,
        budget: IntArray,
    ) {
        if (budget[0]-- <= 0) return
        if (!view.isShown) return
        if (view is WebView) {
            webviews.add(view)
            return // WebView 内部不是原生 TextView 树，文本走 JS 通道
        }
        if (view is TextView) {
            val t = view.text?.toString().orEmpty()
            if (t.isNotBlank()) out.add(TextItem(t, view.textSize))
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                collect(view.getChildAt(i), out, webviews, budget)
            }
        }
    }
}
