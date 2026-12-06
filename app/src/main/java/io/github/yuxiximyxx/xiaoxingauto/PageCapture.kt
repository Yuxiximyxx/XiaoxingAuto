package io.github.yuxiximyxx.xiaoxingauto

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * 账单页识别通道（v1.0.1 新增，v1.0.2 修 H5 取文）：在微信/支付宝
 * 进程内注册 Activity 生命周期回调，当前台 Activity 疑似支付
 * 成功页/账单详情页时，遍历其 View 树（含弹窗窗口）收集文本，
 * 交给 [BillPageParser] 按账单语义提取金额、商户、时间、方向，
 * 命中后走与通知通道相同的确认窗流程。
 *
 * v1.0.1 在微信账单详情上未命中（真机日志实证）：页面是
 * MMWebViewUI 里的 H5，宿主是腾讯 XWeb 内核 WebView（不是
 * android.webkit.WebView），内容画在画布上、原生 View 树里
 * 没有任何 TextView，两条取文通道（遍历 TextView + 对系统
 * WebView 调 evaluateJavascript）双双落空。
 *
 * v1.0.2 的修法：
 * - 取文改为反射式：遍历时凡类名含 webview/xweb 的 View 都记
 *   为候选（覆盖 com.tencent.xweb.*、com.tencent.smtt.sdk.*、
 *   UC 内核、支付宝 H5 容器内层等），反射调用其
 *   evaluateJavascript(String, ValueCallback)（XWeb 的回调
 *   接口签名与 android.webkit.ValueCallback 兼容，用动态
 *   代理接回调）；方法不存在时退而反射 getWebView 等拿内层
 *   再试。回调异步到达后立即解析触发，不等同步扫描时刻。
 * - 扫描窗口拉长：resumed 后 0.6/2/4/7/10 秒多次扫描（H5
 *   常没那么快加载完），每次都可重发 JS 取文（页面内容会
 *   变），任一次命中即停；pause 时取消该 Activity 的待扫
 *   任务。
 * - 诊断补强：疑似页面记录 WebView 类名、反射 getUrl()、
 *   JS 返回长度或失败异常类名、intent extras 的 key 列表；
 *   未命中原因区分「没找到 WebView」「JS 返回空」「JS 报错」
 *   「反射无 evaluateJavascript」。
 *
 * 页面判定双条件不变：类名关键词只是初筛（wallet/bill/
 * cashier/pay/trade/order/h5/webview…），最终以文本里同时
 * 有金额与账单语义为准，不绑死任何混淆类名。
 */
object PageCapture {

    private val CLASS_KEYWORDS = listOf(
        "wallet", "bill", "cashier", "pay", "trade", "order",
        "receipt", "transfer", "h5", "webview", "nebul",
        "money", "balance", "record", "detail",
    )

    /** resumed 后的扫描时刻（毫秒）：H5 加载慢，多点补扫。 */
    private val SCAN_DELAYS_MS = longArrayOf(600, 2_000, 4_000, 7_000, 10_000)

    /** JS 回调迟迟不回时，未命中日志的兜底落点（相对 resumed）。 */
    private const val MISS_FINALIZE_DELAY_MS = 14_000L

    private class ScanState {
        var triggered = false
        var missLogged = false
        var extrasLogged = false
        var jsInfoLogged = false
        var finalScan = false
        var jsPending = 0

        /** 最近一次 JS 取文的结果描述，进未命中日志区分原因。 */
        var lastJsInfo: String = "没找到 WebView"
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
        if (!state.extrasLogged) {
            state.extrasLogged = true
            val keys = try {
                activity.intent?.extras?.keySet()?.joinToString(",") ?: "无"
            } catch (t: Throwable) {
                "读取失败: ${t.javaClass.simpleName}"
            }
            DiagLog.log(activity, "page", "$className intent extras keys: $keys")
        }

        val list = pending.getOrPut(activity) { ArrayList() }
        // 页面内容常异步渲染（H5 尤其慢）：多次补扫，任一次
        // 命中即停；触发与日志都有状态位去重，不会叠窗/刷屏。
        SCAN_DELAYS_MS.forEachIndexed { idx, delay ->
            val last = idx == SCAN_DELAYS_MS.lastIndex
            list.add(Runnable { scan(activity, source, state, last) }.also {
                handler.postDelayed(it, delay)
            })
        }
        // 兜底：最后一次扫描已发出但 JS 回调一直没回，也要把
        // 未命中原因落进日志，别让这一页悄无声息地过去。
        list.add(Runnable {
            if (!state.triggered && !state.missLogged && state.finalScan) {
                state.missLogged = true
                logMiss(activity, "扫描结束仍未命中；JS 取文：${state.lastJsInfo}", emptyList())
            }
        }.also { handler.postDelayed(it, MISS_FINALIZE_DELAY_MS) })
    }

    private fun scan(activity: Activity, source: String, state: ScanState, last: Boolean) {
        if (state.triggered) return
        if (activity.isFinishing || activity.isDestroyed) return
        if (last) state.finalScan = true
        val items = ArrayList<TextItem>()
        val webCandidates = ArrayList<View>()
        for (root in allWindowRoots(activity)) {
            collect(root, items, webCandidates, intArrayOf(4000))
        }
        val outcome = BillPageParser.parse(items)
        if (outcome.bill != null) {
            onHit(activity, source, state, outcome.bill)
            return
        }
        if (webCandidates.isNotEmpty()) {
            // 每次扫描都重发 JS 取文：H5 内容随加载/交互会变，
            // 上一次取回的可能是空壳页。回调到达后立即解析。
            fireJsEval(activity, source, state, webCandidates, items, outcome.reason)
        } else {
            state.lastJsInfo = "没找到 WebView"
        }
        if (last && state.jsPending == 0 && !state.missLogged) {
            state.missLogged = true
            logMiss(activity, "${outcome.reason}；JS 取文：${state.lastJsInfo}", items)
        }
    }

    private fun onHit(activity: Activity, source: String, state: ScanState, bill: ParsedBill) {
        if (state.triggered) return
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

    // ---------- 反射式 WebView 取文 ----------

    /**
     * 对最大的 WebView 候选反射调 evaluateJavascript 取
     * innerText。回调是异步的：到达后立刻把文本合并进原生
     * 文本再解析一次，命中即触发确认窗，不等下一次扫描。
     */
    private fun fireJsEval(
        activity: Activity,
        source: String,
        state: ScanState,
        candidates: List<View>,
        baseItems: List<TextItem>,
        treeReason: String,
    ) {
        val target = candidates.maxByOrNull { it.width * it.height } ?: return
        val wvClass = target.javaClass.name
        val url = reflectGetUrl(target) ?: "未知"
        state.jsPending++
        evalJsText(target, depth = 0,
            onText = { raw ->
                state.jsPending--
                if (state.triggered || activity.isFinishing || activity.isDestroyed) {
                    return@evalJsText
                }
                val text = decodeJsString(raw)
                if (text.isNullOrBlank()) {
                    state.lastJsInfo = "JS 返回空（webview=$wvClass url=$url）"
                    logJsInfoOnce(activity, state, wvClass, url, "JS 返回空")
                    maybeLogMissFromJs(activity, state, treeReason, baseItems)
                    return@evalJsText
                }
                state.lastJsInfo = "JS 返回 ${text.length} 字（webview=$wvClass url=$url）"
                logJsInfoOnce(activity, state, wvClass, url, "JS 返回 ${text.length} 字")
                val merged = ArrayList(baseItems)
                text.split('\n').map { it.trim() }.filter { it.isNotBlank() }
                    .forEach { merged.add(TextItem(it, 0f)) }
                val outcome = BillPageParser.parse(merged)
                if (outcome.bill != null) {
                    onHit(activity, source, state, outcome.bill)
                } else {
                    state.lastJsInfo += "；解析未命中：${outcome.reason}"
                    maybeLogMissFromJs(activity, state, "${outcome.reason}（WebView 文本）", merged)
                }
            },
            onError = { e ->
                state.jsPending--
                state.lastJsInfo = "JS 报错：${e.javaClass.simpleName}: ${e.message ?: ""}" +
                    "（webview=$wvClass url=$url）"
                logJsInfoOnce(activity, state, wvClass, url, "JS 报错：${e.javaClass.simpleName}")
                if (!activity.isFinishing && !activity.isDestroyed) {
                    maybeLogMissFromJs(activity, state, treeReason, baseItems)
                }
            })
    }

    /** 最后一次扫描之后到达的 JS 结果负责把未命中日志落盘（只落一次）。 */
    private fun maybeLogMissFromJs(
        activity: Activity,
        state: ScanState,
        reason: String,
        items: List<TextItem>,
    ) {
        if (!state.finalScan || state.missLogged || state.triggered) return
        state.missLogged = true
        logMiss(activity, "$reason；JS 取文：${state.lastJsInfo}", items)
    }

    /** 每个疑似页面只记一行 JS 通道概况：WebView 类名 + URL + 结果。 */
    private fun logJsInfoOnce(
        activity: Activity,
        state: ScanState,
        wvClass: String,
        url: String,
        result: String,
    ) {
        if (state.jsInfoLogged) return
        state.jsInfoLogged = true
        DiagLog.log(activity, "page-js", "${activity.javaClass.name} webview=$wvClass url=$url $result")
    }

    /**
     * 反射 evaluateJavascript：在 [target] 的类层级里找
     * evaluateJavascript(String, ValueCallback 兼容接口)，
     * 用动态代理接 onReceiveValue 回调。找不到方法时退而
     * 反射 getWebView/getXWebView 等拿内层对象再试（深度
     * 上限 2）。全程在主线程调用（扫描本身就在主线程）。
     */
    private fun evalJsText(
        target: Any,
        depth: Int,
        onText: (String?) -> Unit,
        onError: (Throwable) -> Unit,
    ) {
        val method = findEvaluateJavascript(target.javaClass)
        if (method == null) {
            if (depth < 2) {
                val inner = findInnerWebView(target)
                if (inner != null) {
                    evalJsText(inner, depth + 1, onText, onError)
                    return
                }
            }
            onError(NoSuchMethodException("反射无 evaluateJavascript（${target.javaClass.name}）"))
            return
        }
        try {
            val callbackType = method.parameterTypes[1]
            val handler = InvocationHandler { _, m, args ->
                if (m.name == "onReceiveValue") {
                    onText(args?.getOrNull(0) as? String)
                }
                null
            }
            val proxy = Proxy.newProxyInstance(
                callbackType.classLoader ?: target.javaClass.classLoader,
                arrayOf(callbackType),
                handler,
            )
            method.invoke(target, "document.body ? document.body.innerText : ''", proxy)
        } catch (t: Throwable) {
            onError(t.cause ?: t)
        }
    }

    private fun findEvaluateJavascript(clazz: Class<*>): Method? {
        var c: Class<*>? = clazz
        while (c != null) {
            for (m in c.declaredMethods) {
                if (m.name == "evaluateJavascript" && m.parameterTypes.size == 2 &&
                    m.parameterTypes[0] == String::class.java
                ) {
                    m.isAccessible = true
                    return m
                }
            }
            c = c.superclass
        }
        // 公开方法（含接口继承）再兜一遍
        for (m in clazz.methods) {
            if (m.name == "evaluateJavascript" && m.parameterTypes.size == 2 &&
                m.parameterTypes[0] == String::class.java
            ) {
                return m
            }
        }
        return null
    }

    /** XWeb/TBS 容器有时把真正的 WebView 包在里面，反射拿内层。 */
    private fun findInnerWebView(target: Any): Any? {
        for (name in listOf("getWebView", "getXWebView", "getInnerWebView", "getCoreWebView", "getWebCoreView")) {
            try {
                var c: Class<*>? = target.javaClass
                var m: Method? = null
                while (c != null && m == null) {
                    m = try {
                        c.getDeclaredMethod(name)
                    } catch (e: NoSuchMethodException) {
                        null
                    }
                    if (m == null) c = c.superclass
                }
                if (m != null) {
                    m.isAccessible = true
                    val inner = m.invoke(target)
                    if (inner != null && inner !== target) return inner
                }
            } catch (t: Throwable) {
                // 换下一个名字继续试
            }
        }
        return null
    }

    private fun reflectGetUrl(target: Any): String? {
        return try {
            var c: Class<*>? = target.javaClass
            var m: Method? = null
            while (c != null && m == null) {
                m = try {
                    c.getDeclaredMethod("getUrl")
                } catch (e: NoSuchMethodException) {
                    null
                }
                if (m == null) c = c.superclass
            }
            val method = m?.apply { isAccessible = true }
                ?: target.javaClass.getMethod("getUrl")
            method.invoke(target) as? String
        } catch (t: Throwable) {
            null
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

    // ---------- View 树收集 ----------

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
        webCandidates: MutableList<View>,
        budget: IntArray,
    ) {
        if (budget[0]-- <= 0) return
        if (!view.isShown) return
        val className = view.javaClass.name.lowercase()
        if (className.contains("webview") || className.contains("xweb")) {
            // 系统 WebView、XWeb、TBS、UC 内核都走反射 JS 通道；
            // 其内部不是原生 TextView 树，不再往下遍历。
            webCandidates.add(view)
            return
        }
        if (view is TextView) {
            val t = view.text?.toString().orEmpty()
            if (t.isNotBlank()) out.add(TextItem(t, view.textSize))
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                collect(view.getChildAt(i), out, webCandidates, budget)
            }
        }
    }
}
