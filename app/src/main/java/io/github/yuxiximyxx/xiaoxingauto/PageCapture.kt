package io.github.yuxiximyxx.xiaoxingauto

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * 账单页识别通道（v1.0.1 新增，v1.0.2 修 H5 取文，v1.0.3 修
 * 取文选错控件，v1.0.4 加固 JS 取文）：在微信/支付宝进程内
 * 注册 Activity 生命周期
 * 回调，当前台 Activity 疑似支付成功页/账单详情页时，遍历其
 * View 树（含弹窗窗口）收集文本，交给 [BillPageParser] 按
 * 账单语义提取金额、商户、时间、方向，命中后走与通知通道
 * 相同的确认窗流程。
 *
 * v1.0.1 在微信账单详情上未命中（真机日志实证）：页面是
 * MMWebViewUI 里的 H5，宿主是腾讯 XWeb 内核 WebView（不是
 * android.webkit.WebView），内容画在画布上、原生 View 树里
 * 没有任何 TextView，两条取文通道双双落空。
 *
 * v1.0.2 的修法：取文改反射式（类名含 webview/xweb 的 View
 * 都记为候选，反射调 evaluateJavascript，方法不存在时退而
 * 反射 getWebView 等拿内层再试，回调到达即解析）；扫描窗口
 * 拉长为 resumed 后 0.6/2/4/7/10 秒多次补扫。
 *
 * v1.0.3 的修法（强停微信后真机日志实证：v1.0.2 按「类名含
 * webview + 面积最大」选中的是 WebViewKeyboardLinearLayout
 * ——那只是防键盘遮挡的布局容器，名字里带 WebView 而已，
 * 没有 evaluateJavascript/getUrl，JS 报错
 * NoSuchMethodException；真正的 XWeb WebView 是它里面的子
 * 控件，从没被收集、更没被试过）：
 * - 收集时对类名含 webview/xweb 的 ViewGroup 继续往下遍历，
 *   把容器里的子 WebView 也收进候选；
 * - 候选逐个试：按优先级排序后逐个反射取文，任一成功（回调
 *   返回）即用它并停止尝试其余；每次尝试的类名与结果都记
 *   诊断日志；单个候选回调超时（3 秒）自动试下一个；
 * - 候选排序：① 反射确认有 evaluateJavascript 的在前，其中
 *   类名含 xweb/smtt 或以 WebView 结尾的真 WebView 更靠前；
 *   ② 类名像真 WebView 但反射没找到方法的次之；③ 纯布局
 *   容器（含 Layout/ViewGroup 字样且无 evaluateJavascript）
 *   垫底；
 * - 诊断再补强：疑似页面首次扫描转储一份窗口 View 树的去重
 *   类名清单（含 WebView 字样的标星）；intent extras 里
 *   rawUrl/shortUrl/webpageTitle 三个键记具体值，其余仍只
 *   记 key。
 *
 * v1.0.4 的修法（真机日志实证：v1.0.3 已选中真 WebView
 * com.tencent.mm.ui.widget.MMWebView、evaluateJavascript 也
 * 调用成功，但旧脚本只取 document.body.innerText，在 tenpay
 * 账单详情页——从微信支付模板消息点进的 SPA——三次扫描全
 * 返回空，无弹窗）：
 * - 取文脚本升级为一次返回 JSON：页面状态（readyState、
 *   href、title）、三路正文（body.innerText、body.textContent、
 *   同源子 frame 的 textContent 拼接，跨源 frame 跳过并计数）、
 *   frame 总数与 documentElement.outerHTML 长度；正文按
 *   inner → text → frames 取第一个非空的；
 * - 空结果不再算「该候选可用」：回调返回全空时继续试下一个
 *   候选，本候选靠后续扫描重试；扫描窗口延长到 15 秒
 *   （0.6/2/4/7/10/15），readyState 未 complete 或正文为空
 *   都不算最终未命中；
 * - 诊断：每次 JS 返回记一行摘要（readyState、正文来源、
 *   各字段长度、frame 数、htmlLen），未命中原因据此写清，
 *   下一轮能区分是时机问题还是结构问题。
 *
 * v1.0.5 的修法（真机日志实证：v1.0.4 在 tenpay 账单详情页
 * 已取到正文——16:22:43 inner 只有 3 字、text 有 20000 字
 * （被脚本内上限截断）、htmlLen 94897；16:22:46 inner 191
 * 字、text 仍 20000 字、htmlLen 102432——但仍未弹窗）：
 * 定案是正文喂错了源：旧选取顺序 inner → text → frames 取
 * 第一个非空，inner 几个字就被选去喂解析器，账单主体数据
 * 其实在 text 里。本版改为：
 * - 三个源**逐个**喂解析器（按长度从大到小试），任一源命中
 *   即停，不再「第一个非空就定稿」；
 * - text 的脚本内截断从 20000 提到 100000（inner/frames
 *   维持 20000，控制回调体积）；
 * - 三个源都未命中时，[page-miss] 必打**最长源前 600 字**
 *   的原文摘录 + 解析器失败细节（金额候选、语义命中、被哪
 *   条门控拦下），下一轮直接照原文定案。
 *
 * 页面判定双条件不变：类名关键词只是初筛（wallet/bill/
 * cashier/pay/trade/order/h5/webview…），最终以文本里同时
 * 有金额与账单语义为准，不绑死任何混淆类名。
 *
 * v1.0.16 的修法（小乐真机日志实证：2026-12-07 12:23 一笔
 * 淘宝微信支付 ¥14.30，支付时段日志里零条微信侧 [page]
 * 记录——微信钱包的原生支付成功页从没进过识别管线）：旧
 * 扫描是「Activity resumed 后固定时刻补扫几次」的模型，
 * 钱包支付页（com.tencent.mm.plugin.wallet 树）有两个先天
 * 漏法：① 输密码/指纹页与成功页常是同一个 Activity 的
 * 前后两个状态，成功状态在 resumed 之后才换上，固定补扫
 * 容易全落在成功出现之前；② 用户在钱包页里停留久了才付
 * 款，补扫窗口（15 秒）早过完。本版给微信钱包页加两道：
 * - 扫描时刻拉长到 60 秒（0.6/2/4/7/10/15/25/40/60）；
 * - 内容变化监视：给钱包页窗口挂 OnGlobalLayoutListener
 *   （节流 2.5 秒、监视窗 90 秒），View 树一变就补扫一次
 *   ——成功状态换上的那一刻必被扫到。命中/页面暂停/销毁
 *   即摘监视。成功页的文本判定仍走 [BillPageParser] 对原
 *   生文本的同一套门控（「支付成功/付款成功」语义 + ¥ 金
 *   额 + 商户），命中后经 [PageCapture.onHit] 走与账单详
 *   情页完全相同的确认窗全链与去重（进程内 1 小时页去重
 *   + 落盘权威），同页同笔只弹一次；命中的钱包页类名写
 *   [page] 日志备查。
 */
object PageCapture {

    private val CLASS_KEYWORDS = listOf(
        "wallet", "bill", "cashier", "pay", "trade", "order",
        "receipt", "transfer", "h5", "webview", "nebul",
        "money", "balance", "record", "detail",
    )

    /** resumed 后的扫描时刻（毫秒）：H5 加载慢，多点补扫；v1.0.4 延长到 15 秒。 */
    private val SCAN_DELAYS_MS = longArrayOf(600, 2_000, 4_000, 7_000, 10_000, 15_000)

    /**
     * 微信钱包页的扫描时刻（v1.0.16）：拉长到 60 秒——钱包
     * 页里输密码、验指纹、等结果都慢，成功状态常在 resumed
     * 十几秒后才换上，普通页的 15 秒窗太短。
     */
    private val WALLET_SCAN_DELAYS_MS =
        longArrayOf(600, 2_000, 4_000, 7_000, 10_000, 15_000, 25_000, 40_000, 60_000)

    /** JS 回调迟迟不回时，未命中日志的兜底落点（相对 resumed，须晚于最后一次扫描+一轮尝试链）。 */
    private const val MISS_FINALIZE_DELAY_MS = 19_000L

    /** 钱包页的未命中兜底落点：须晚于钱包页最后一次扫描（60 秒）+一轮尝试链。 */
    private const val WALLET_MISS_FINALIZE_DELAY_MS = 75_000L

    /** 钱包页内容变化监视的节流间隔：布局变化再密，两次补扫至少隔这么久。 */
    private const val WALLET_WATCH_THROTTLE_MS = 2_500L

    /** 钱包页内容变化监视的总时长：resumed 后超过这个时长还没命中就摘监视，防长驻页面白耗。 */
    private const val WALLET_WATCH_WINDOW_MS = 90_000L

    /** 微信钱包/支付 Activity 的类名前缀（v1.0.16）：命中即按钱包页待遇（长扫描窗+内容监视）。 */
    private const val WECHAT_WALLET_PREFIX = "com.tencent.mm.plugin.wallet"

    /**
     * 微信通用 fragment 宿主（v1.0.17）：扫码付款的成功状态
     * 落在这个类里（2026-12-12 真机日志：BaseScanUI →
     * RemittanceAdapterUI → RemittanceBusiUI →
     * UIPageFragmentActivity → 商户小程序，成功页类名不含
     * 任何初筛关键词、也不在 wallet 树下，从没进过识别管
     * 线）。它是通用宿主、别的业务也用，放行后靠解析器的
     * 金额 + 账单语义 + 列表页门控防误弹。
     */
    private const val WECHAT_FRAGMENT_HOST = "com.tencent.mm.framework.app.UIPageFragmentActivity"

    /** 账单文本标记（v1.0.18）：appbrand 未命中日志/类名转储的落盘门槛。 */
    private val BILL_MARKERS = listOf(
        "交易", "支付", "付款", "账单", "收款", "退款", "金额", "¥", "￥",
    )

    /** 手动识别的结果收尾（相对点磁贴时刻）：须盖住一轮 JS 候选尝试链（单候选超时 3 秒）。 */
    private const val MANUAL_FINALIZE_DELAY_MS = 8_000L

    /**
     * 取文脚本（v1.0.4 起）：一次返回一个 JSON 字符串——页面
     * 状态（readyState、href、title）、三路正文
     * （body.innerText、body.textContent、同源子 frame 的
     * textContent 拼接，跨源 frame 跳过并计数）、frame 总数
     * 与 outerHTML 长度。v1.0.3 只取 innerText，在 tenpay
     * 账单详情 SPA 上三次全空（内容未渲染完、或正文在子
     * frame 里）。截断上限：inner/frames 各 20000 字防超长页
     * 撑爆回调通道；text 在 v1.0.5 提到 100000 字——v1.0.4
     * 真机实证账单主体数据在 text 里且被 20000 截断，逐源试
     * 解析需要它尽量完整。
     */
    private val JS_SCRIPT = """
        (function(){
          function cap(s,n){ s = s || ''; return s.length > n ? s.substring(0, n) : s; }
          var out = {readyState:'', href:'', title:'', inner:'', text:'', frames:'', frameCount:0, frameSkipped:0, htmlLen:0};
          try { out.readyState = document.readyState || ''; } catch(e){}
          try { out.href = location.href || ''; } catch(e){}
          try { out.title = document.title || ''; } catch(e){}
          try { out.htmlLen = document.documentElement ? document.documentElement.outerHTML.length : 0; } catch(e){}
          try { out.inner = cap(document.body ? document.body.innerText : '', 20000); } catch(e){}
          try { out.text = cap(document.body ? document.body.textContent : '', 100000); } catch(e){}
          var wins = [];
          try {
            var fs = window.frames;
            for (var i = 0; i < fs.length; i++) { try { wins.push(fs[i]); } catch(e){} }
            var ifs = document.querySelectorAll('iframe');
            for (var j = 0; j < ifs.length; j++) {
              try { var w = ifs[j].contentWindow; if (w && wins.indexOf(w) < 0) wins.push(w); } catch(e){}
            }
          } catch(e){}
          out.frameCount = wins.length;
          var parts = [];
          for (var k = 0; k < wins.length; k++) {
            try {
              var d = wins[k].document;
              var t = d && d.body ? (d.body.textContent || '') : '';
              if (t) parts.push(t);
            } catch(e){ out.frameSkipped++; }
          }
          out.frames = cap(parts.join('\n'), 20000);
          return JSON.stringify(out);
        })()
    """.trimIndent()

    /** 取文脚本的返回体（[JS_SCRIPT] 的 JSON 解出后）。 */
    private class JsPayload(
        val readyState: String,
        val href: String,
        val title: String,
        val inner: String,
        val text: String,
        val frames: String,
        val frameCount: Int,
        val frameSkipped: Int,
        val htmlLen: Int,
    ) {
        /**
         * 非空正文源清单（来源名, 正文），固定按可见优先排：
         * inner → frames → text，逐源试解析、任一命中即停。
         * v1.0.5 曾按长度从大到小排，结果最长的 text 是 JS 包
         * 垃圾（脚本里什么关键词都有、假金额候选几百个），
         * v1.0.7 改回可见优先：inner 才是用户真正看到的那张
         * 账单，text 只作兜底。
         */
        fun sources(): List<Pair<String, String>> =
            listOf("inner" to inner, "frames" to frames, "text" to text)
                .filter { it.second.isNotBlank() }

        /** 诊断摘要一行：readyState、首选正文源、各字段长度、frame 数、htmlLen。 */
        fun summary(): String =
            "readyState=$readyState 正文来源=${sources().firstOrNull()?.first ?: "无"} " +
                "inner=${inner.length} text=${text.length} frames=${frames.length} " +
                "frameCount=$frameCount frameSkipped=$frameSkipped htmlLen=$htmlLen title=$title"
    }

    /**
     * 解 JS 回调：先按 [JS_SCRIPT] 的 JSON 解；解不出（异常
     * WebView 直接回纯文本）就把整段文本当 inner 正文兜底。
     */
    private fun parseJsPayload(raw: String?): JsPayload? {
        val decoded = decodeJsString(raw) ?: return null
        return try {
            val obj = org.json.JSONObject(decoded)
            JsPayload(
                readyState = obj.optString("readyState"),
                href = obj.optString("href"),
                title = obj.optString("title"),
                inner = obj.optString("inner"),
                text = obj.optString("text"),
                frames = obj.optString("frames"),
                frameCount = obj.optInt("frameCount"),
                frameSkipped = obj.optInt("frameSkipped"),
                htmlLen = obj.optInt("htmlLen"),
            )
        } catch (t: Throwable) {
            if (decoded.isBlank()) null
            else JsPayload("", "", "", decoded, "", "", 0, 0, 0)
        }
    }

    /** 单个候选等 JS 回调的上限：超时就试下一个候选。 */
    private const val JS_ATTEMPT_TIMEOUT_MS = 3_000L

    /** 控件树类名转储的深度与条数上限，防日志爆炸。 */
    private const val TREE_DUMP_MAX_DEPTH = 14
    private const val TREE_DUMP_MAX_CLASSES = 120

    /** intent extras 里记具体值的键（认页面类型用），其余只记 key。 */
    private val EXTRA_VALUE_KEYS = listOf("rawUrl", "shortUrl", "webpageTitle")

    private class ScanState {
        var triggered = false
        var missLogged = false
        var extrasLogged = false
        var jsInfoLogged = false
        var treeDumpLogged = false
        var finalScan = false
        var jsPending = 0

        /**
         * 有一次磁贴手动识别正在等结果（v1.11.36）：命中由确认
         * 窗本身反馈，未命中则在未命中落点补一条 Toast
         * 「未检测到账单页」——手动触发点了必须有反应，不能像
         * 自动扫描那样静默记日志就算了。结果落定即清。
         */
        var manualPending = false

        /** 是否有一条候选尝试链正在进行（防多次扫描重复发链）。 */
        var evalChainActive = false

        /** 钱包页内容变化监视（v1.0.16）：挂在窗口 decorView 上的布局监听，非空表示监视中。 */
        var watchListener: ViewTreeObserver.OnGlobalLayoutListener? = null

        /** 钱包页监视起点（毫秒）：超时摘监视用。 */
        var watchStartAt: Long = 0L

        /** 钱包页监视最近一次补扫时刻（毫秒）：节流用。 */
        var lastWatchScanAt: Long = 0L

        /** 最近一次 JS 取文的结果描述，进未命中日志区分原因。 */
        var lastJsInfo: String = "没找到 WebView"

        /**
         * 最近一次「取到正文但逐源解析均未命中」时首选源
         * （inner）的原文：未命中日志拿它打前 600 字摘录，
         * 下一轮直接照原文看金额长什么样。
         */
        var lastSourceExcerpt: String = ""
    }

    private val seenClasses = ConcurrentHashMap.newKeySet<String>()

    /** 已记过「钱包页纳入监视」日志的类名（v1.0.16）：每类每进程只记一次，防刷屏。 */
    private val walletLoggedClasses = ConcurrentHashMap.newKeySet<String>()
    private val states = WeakHashMap<Activity, ScanState>()
    private val pending = WeakHashMap<Activity, MutableList<Runnable>>()
    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var installed = false

    /**
     * 本进程是微信 appbrand 子进程（v1.0.18）：商户小程序
     * 的交易详情页在这里，页面 Activity 类名与账单无关、
     * 内容在同一 Activity 内切换，所以不走类名初筛、挂内
     * 容变化监视；但小程序页面五花八门，未命中日志只在
     * 文本带账单标记（或用户点磁贴手动触发）时才落，防
     * 把无关小程序的文本摘录写进日志。
     */
    @Volatile
    private var appbrandMode = false

    fun install(app: Application, source: String, appbrand: Boolean = false) {
        if (installed) return
        installed = true
        appbrandMode = appbrand
        try {
            app.registerActivityLifecycleCallbacks(object :
                Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) {
                    onResumed(activity, source)
                }

                override fun onActivityPaused(activity: Activity) {
                    pending.remove(activity)?.forEach { handler.removeCallbacks(it) }
                    states[activity]?.let { stopWalletWatcher(activity, it) }
                }

                override fun onActivityDestroyed(activity: Activity) {
                    states[activity]?.let { stopWalletWatcher(activity, it) }
                    states.remove(activity)
                    pending.remove(activity)
                }

                override fun onActivityCreated(a: Activity, b: Bundle?) {}
                override fun onActivityStarted(a: Activity) {}
                override fun onActivityStopped(a: Activity) {}
                override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            })
            DiagLog.log(app, "page", "账单页识别已装载（$source${if (appbrand) "·appbrand" else ""}）")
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
        // 微信支付流程页（v1.0.16 钱包树，v1.0.17 扩到扫码
        // 付款链）：wallet 树、remittance 树（扫码/转账的
        // RemittanceAdapterUI、RemittanceBusiUI 等）、以及承
        // 载成功状态的通用 fragment 宿主，都不走普通关键词
        // 初筛待遇——扫描窗拉长 + 挂内容变化监视（理由见类
        // 头注释与 WECHAT_FRAGMENT_HOST），命中的类名单独记
        // 一行备查。商户主页小程序跑在 appbrand 进程、模块
        // 够不着，成功那一刻在主进程内识别是唯一机会。
        val walletPage = appbrandMode || (source == Config.SOURCE_WECHAT && (
            className.startsWith(WECHAT_WALLET_PREFIX, ignoreCase = true) ||
                lower.contains("remittance") ||
                className == WECHAT_FRAGMENT_HOST
            ))
        if (!walletPage && CLASS_KEYWORDS.none { lower.contains(it) }) return
        if (walletPage && walletLoggedClasses.add(className)) {
            DiagLog.log(activity, "page", "${if (appbrandMode) "小程序页" else "支付流程页"}纳入监视：$className")
        }

        val state = states.getOrPut(activity) { ScanState() }
        if (!state.extrasLogged) {
            state.extrasLogged = true
            DiagLog.log(activity, "page", "$className intent extras: ${describeExtras(activity)}")
        }

        val list = pending.getOrPut(activity) { ArrayList() }
        // 页面内容常异步渲染（H5 尤其慢）：多次补扫，任一次
        // 命中即停；触发与日志都有状态位去重，不会叠窗/刷屏。
        val delays = if (walletPage) WALLET_SCAN_DELAYS_MS else SCAN_DELAYS_MS
        delays.forEachIndexed { idx, delay ->
            val last = idx == delays.lastIndex
            list.add(Runnable { scan(activity, source, state, last) }.also {
                handler.postDelayed(it, delay)
            })
        }
        if (walletPage) startWalletWatcher(activity, source, state)
        // 兜底：最后一次扫描已发出但 JS 回调一直没回，也要把
        // 未命中原因落进日志，别让这一页悄无声息地过去。
        val finalizeDelay =
            if (walletPage) WALLET_MISS_FINALIZE_DELAY_MS else MISS_FINALIZE_DELAY_MS
        list.add(Runnable {
            if (!state.triggered && !state.missLogged && state.finalScan) {
                state.missLogged = true
                logMiss(
                    activity,
                    "扫描结束仍未命中；JS 取文：${state.lastJsInfo}",
                    emptyList(),
                    state.lastSourceExcerpt.takeIf { it.isNotBlank() },
                    force = state.manualPending,
                )
                onManualMiss(activity, state)
            }
        }.also { handler.postDelayed(it, finalizeDelay) })
    }

    // ---------- 钱包页内容变化监视（v1.0.16） ----------

    /**
     * 给微信钱包页窗口挂布局变化监视：成功页常是同一
     * Activity 在 resumed 之后换上的新状态（输密码 → 支付
     * 成功），固定时刻补扫会整段错过；View 树一变（节流
     * [WALLET_WATCH_THROTTLE_MS]）就补扫一次，成功状态出现
     * 的那一刻必被扫到。监视窗 [WALLET_WATCH_WINDOW_MS]，
     * 命中/暂停/销毁即摘（摘除在生命周期回调与 [onHit]）。
     */
    private fun startWalletWatcher(activity: Activity, source: String, state: ScanState) {
        if (state.watchListener != null || state.triggered) return
        val decor = try {
            activity.window?.decorView
        } catch (t: Throwable) {
            null
        } ?: return
        val listener = ViewTreeObserver.OnGlobalLayoutListener {
            if (state.triggered || activity.isFinishing || activity.isDestroyed) {
                stopWalletWatcher(activity, state)
                return@OnGlobalLayoutListener
            }
            val now = System.currentTimeMillis()
            if (now - state.watchStartAt > WALLET_WATCH_WINDOW_MS) {
                stopWalletWatcher(activity, state)
                return@OnGlobalLayoutListener
            }
            if (now - state.lastWatchScanAt < WALLET_WATCH_THROTTLE_MS) {
                return@OnGlobalLayoutListener
            }
            state.lastWatchScanAt = now
            scan(activity, source, state, last = false)
        }
        state.watchListener = listener
        state.watchStartAt = System.currentTimeMillis()
        state.lastWatchScanAt = 0L
        try {
            decor.viewTreeObserver.addOnGlobalLayoutListener(listener)
        } catch (t: Throwable) {
            // 挂不上只是少一道监视，长扫描窗还在，不影响主路径
            state.watchListener = null
        }
    }

    /** 摘掉钱包页监视（命中、页面暂停/销毁、监视窗超时都走这里，重复调无害）。 */
    private fun stopWalletWatcher(activity: Activity, state: ScanState) {
        val listener = state.watchListener ?: return
        state.watchListener = null
        try {
            activity.window?.decorView?.viewTreeObserver
                ?.removeOnGlobalLayoutListener(listener)
        } catch (t: Throwable) {
            // 窗口已销毁时移除失败无所谓，监听随窗口一起没了
        }
    }

    /**
     * 磁贴手动识别入口（v1.11.36）：对当前前台页立刻跑一次
     * 捕获（原生文本 + JS 取文，与自动扫描同一套 [scan]），
     * 不等页面打开时的定时补扫，也不看类名关键词初筛——
     * 用户明确点了磁贴，当前页是什么都试一次，最终以解析
     * 结果为准。未命中在未命中落点补 Toast 反馈
     * （见 [ScanState.manualPending]）。手动轮的未命中收尾
     * 不等自动扫描的 19 秒兜底：[MANUAL_FINALIZE_DELAY_MS]
     * 后还没结果就按未命中落日志 + 反馈。
     *
     * v1.11.38 起手动触发**不做去重**（小乐真机反馈：同一
     * 账单页先被自动识别弹过窗，再点磁贴只回一句「这张账
     * 单已弹出过记账窗」，等于手动通道白点）：点磁贴是明
     * 确记账意图，本页就算已出过窗也重新扫、重新弹——本
     * 页的 [ScanState.triggered] 在此清掉重走，命中后经
     * [onHit] 以 manual 标记让 [ConfirmLauncher] 与落盘
     * 权威预检两层去重都绕过（点一次弹一次）；自动识别的
     * 去重口径一律不动。确认窗正开着时再点，[ConfirmDialog]
     * 的 busy 防叠窗守卫仍会拦下（那是防叠窗、不是去重）。
     */
    fun triggerManualScan(activity: Activity, source: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        val state = states.getOrPut(activity) { ScanState() }
        if (state.triggered) {
            // 本页已出过窗：手动点磁贴是明确意图，清掉触发
            // 位重新扫（v1.11.38，手动不做去重）。
            state.triggered = false
            DiagLog.log(activity, "page", "${activity.javaClass.name} 手动识别：本页已出过窗，按手动口径重新扫")
        }
        if (!state.extrasLogged) {
            state.extrasLogged = true
            DiagLog.log(activity, "page", "${activity.javaClass.name} intent extras: ${describeExtras(activity)}")
        }
        state.manualPending = true
        DiagLog.log(activity, "page", "${activity.javaClass.name} 手动识别触发（$source）")
        scan(activity, source, state, last = true)
        handler.postDelayed({
            if (state.manualPending && !state.triggered) {
                state.manualPending = false
                if (!state.missLogged) {
                    state.missLogged = true
                    logMiss(
                        activity,
                        "手动识别扫描结束仍未命中；JS 取文：${state.lastJsInfo}",
                        emptyList(),
                        state.lastSourceExcerpt.takeIf { it.isNotBlank() },
                        force = true,
                    )
                }
                toast(activity, "未检测到账单页")
            }
        }, MANUAL_FINALIZE_DELAY_MS)
    }

    /** 手动识别未命中的用户反馈（只对手动轮，自动扫描保持静默记日志）。 */
    private fun onManualMiss(activity: Activity, state: ScanState) {
        if (!state.manualPending) return
        state.manualPending = false
        toast(activity, "未检测到账单页")
    }

    private fun toast(activity: Activity, msg: String) {
        try {
            android.widget.Toast.makeText(activity, msg, android.widget.Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            // 宿主窗口状态异常时 Toast 可能发不出去，静默
        }
    }

    /** extras 描述：全部 key + rawUrl/shortUrl/webpageTitle 三个键的值。 */
    private fun describeExtras(activity: Activity): String {
        return try {
            val extras = activity.intent?.extras ?: return "无"
            val keys = extras.keySet().joinToString(",")
            val values = EXTRA_VALUE_KEYS.mapNotNull { key ->
                if (!extras.containsKey(key)) return@mapNotNull null
                val v = try {
                    @Suppress("DEPRECATION")
                    extras.get(key)?.toString()
                } catch (t: Throwable) {
                    null
                }
                if (v.isNullOrBlank()) null else "$key=${v.take(300)}"
            }
            if (values.isEmpty()) keys
            else "$keys；值：${values.joinToString(" | ")}"
        } catch (t: Throwable) {
            "读取失败: ${t.javaClass.simpleName}"
        }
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
        // appbrand 里无关小程序页不转储类名：文本带账单标记
        // 或用户手动触发时才转储（诊断价值只在这两种情形）。
        if (!state.treeDumpLogged &&
            (!appbrandMode || state.manualPending || hasBillMarker(items))
        ) {
            state.treeDumpLogged = true
            dumpViewTreeClasses(activity)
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
            val detailSuffix = if (outcome.detail.isNotBlank()) "（${outcome.detail}）" else ""
            logMiss(
                activity,
                "${outcome.reason}$detailSuffix；JS 取文：${state.lastJsInfo}",
                items,
                state.lastSourceExcerpt.takeIf { it.isNotBlank() },
                force = state.manualPending,
            )
            onManualMiss(activity, state)
        }
    }

    private fun onHit(activity: Activity, source: String, state: ScanState, bill: ParsedBill) {
        if (state.triggered) return
        state.triggered = true
        stopWalletWatcher(activity, state)
        val manual = state.manualPending
        state.manualPending = false
        val timeText = bill.timeMillis?.let {
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date(it))
        } ?: "无"
        DiagLog.log(
            activity, "page-hit",
            "${activity.javaClass.name} ${bill.type} ¥${bill.amount} 商户=${bill.merchant} 时间=$timeText" +
                " 付款方式=${bill.payMethod} 收款方式=${bill.payMethodIn}",
        )
        val launched = ConfirmLauncher.launch(
            ctx = activity,
            source = source,
            type = bill.type,
            amount = bill.amount,
            merchant = bill.merchant,
            timeMillis = bill.timeMillis ?: System.currentTimeMillis(),
            channel = ConfirmActivity.CHANNEL_PAGE,
            activity = activity,
            loanChild = bill.loanChild,
            payMethod = bill.payMethod,
            payMethodIn = bill.payMethodIn,
            // 手动轮（磁贴触发）不做去重（v1.11.38）：两层
            // 去重都绕过，点一次弹一次；自动轮照旧去重。
            bypassDedup = manual,
        )
        if (!launched && manual) {
            // 兜底：手动轮已绕过去重，正常不会走到这里；真被
            // 拦下时也不能没反应，给一句说明。
            toast(activity, "这笔账单刚识别过")
        }
    }

    /**
     * 未命中日志。[excerptOverride] 非空时用它打摘录（v1.0.5：
     * JS 逐源解析全败时传最长源原文，打前 600 字）；否则用
     * 原生文本行拼摘录（前 400 字）。
     */
    /** 文本是否带账单标记（appbrand 未命中日志的落盘门槛，v1.0.18）。 */
    private fun hasBillMarker(items: List<TextItem>): Boolean =
        items.any { item -> BILL_MARKERS.any { item.text.contains(it) } }

    private fun logMiss(
        activity: Activity,
        reason: String,
        items: List<TextItem>,
        excerptOverride: String? = null,
        force: Boolean = false,
    ) {
        val excerpt = excerptOverride?.replace('\n', ' ')?.take(600)
            ?: items.joinToString(" | ") { it.text.trim() }.take(400)
        // appbrand 自动轮：无关小程序页的未命中不落日志，
        // 免得把别人的页面文本摘录写进诊断日志；手动触发
        // （用户明确在账单页点磁贴）与带账单标记的照常落。
        if (appbrandMode && !force &&
            BILL_MARKERS.none { excerpt.contains(it) }
        ) return
        DiagLog.log(
            activity, "page-miss",
            "${activity.javaClass.name} 未命中：$reason；原文摘录：$excerpt",
        )
    }

    // ---------- 控件树类名转储（诊断） ----------

    /**
     * 把疑似账单页窗口 View 树的去重类名清单记一条诊断日志
     * （限深 [TREE_DUMP_MAX_DEPTH]、限 [TREE_DUMP_MAX_CLASSES]
     * 条，类名含 webview/xweb 的标星）。下一版若还要钉具体
     * WebView 类名靠它，不用再靠猜。
     */
    private fun dumpViewTreeClasses(activity: Activity) {
        val names = LinkedHashSet<String>()
        var truncated = false
        fun walk(view: View, depth: Int) {
            if (names.size >= TREE_DUMP_MAX_CLASSES) {
                truncated = true
                return
            }
            if (!view.isShown) return
            var name = view.javaClass.name
            val lower = name.lowercase()
            if (lower.contains("webview") || lower.contains("xweb")) name = "*$name"
            names.add(name)
            if (depth >= TREE_DUMP_MAX_DEPTH) return
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    walk(view.getChildAt(i), depth + 1)
                    if (names.size >= TREE_DUMP_MAX_CLASSES) {
                        truncated = true
                        return
                    }
                }
            }
        }
        try {
            for (root in allWindowRoots(activity)) walk(root, 0)
        } catch (t: Throwable) {
            DiagLog.log(activity, "page-tree", "${activity.javaClass.name} 类名转储失败: ${t.javaClass.simpleName}")
            return
        }
        val suffix = if (truncated) " …(已截断)" else ""
        DiagLog.log(
            activity, "page-tree",
            "${activity.javaClass.name} View 树类名（${names.size}）: ${names.joinToString(", ")}$suffix",
        )
    }

    // ---------- 反射式 WebView 取文（候选逐个试） ----------

    /**
     * 候选优先级（数字越小越先试）：
     * 0 = 有 evaluateJavascript 且类名像真 WebView；
     * 1 = 有 evaluateJavascript（其余形态）；
     * 2 = 类名像真 WebView 但反射没找到 evaluateJavascript
     *     （仍可试 getWebView 拿内层）；
     * 3 = 其余类名带 webview/xweb 的控件；
     * 4 = 纯布局容器（含 Layout/ViewGroup 字样且无
     *     evaluateJavascript），垫底。
     * 「像真 WebView」= 类名含 xweb/smtt，或以 WebView 结尾。
     */
    private fun candidateRank(view: View): Int {
        val name = view.javaClass.name
        val lower = name.lowercase()
        val hasEval = findEvaluateJavascript(view.javaClass) != null
        val realWebView = lower.contains("xweb") || lower.contains("smtt") ||
            name.endsWith("WebView")
        val containerLike = lower.contains("layout") || lower.contains("viewgroup")
        return when {
            hasEval && realWebView -> 0
            hasEval -> 1
            realWebView -> 2
            containerLike -> 4
            else -> 3
        }
    }

    private fun sortCandidates(candidates: List<View>): List<View> =
        candidates.distinct().sortedWith(
            compareBy<View> { candidateRank(it) }
                .thenByDescending { it.width * it.height },
        )

    /**
     * 对候选逐个反射调 evaluateJavascript 取文：排序后从第一
     * 个开始试，任一候选返回**非空正文**即用它并停止尝试
     * 其余；同步报错、回调超时、或回调返回全空（v1.0.4 起，
     * SPA 未渲染完时 innerText/textContent/frames 都可能空）
     * 都试下一个，本候选靠后续扫描重试。回调到达后立刻把
     * 文本合并进原生文本再解析一次，命中即触发确认窗，不等
     * 下一次扫描。一条尝试链进行中时，后续扫描不重复发链
     * （链结束后的扫描会再发）。
     */
    private fun fireJsEval(
        activity: Activity,
        source: String,
        state: ScanState,
        candidates: List<View>,
        baseItems: List<TextItem>,
        treeReason: String,
    ) {
        if (state.evalChainActive) return
        val sorted = sortCandidates(candidates)
        if (sorted.isEmpty()) return
        state.evalChainActive = true
        tryCandidate(activity, source, state, sorted, 0, baseItems, treeReason)
    }

    private fun tryCandidate(
        activity: Activity,
        source: String,
        state: ScanState,
        sorted: List<View>,
        index: Int,
        baseItems: List<TextItem>,
        treeReason: String,
    ) {
        if (state.triggered || activity.isFinishing || activity.isDestroyed) {
            state.evalChainActive = false
            return
        }
        if (index >= sorted.size) {
            state.evalChainActive = false
            maybeLogMissFromJs(activity, state, treeReason, baseItems)
            return
        }
        val target = sorted[index]
        val wvClass = target.javaClass.name
        val url = reflectGetUrl(target) ?: "未知"
        state.jsPending++
        var settled = false
        val timeout = Runnable {
            if (settled) return@Runnable
            settled = true
            state.jsPending--
            state.lastJsInfo = "JS 回调超时（webview=$wvClass url=$url）"
            DiagLog.log(
                activity, "page-js",
                "${activity.javaClass.name} 候选[$index/${sorted.size}] $wvClass 回调超时，试下一个",
            )
            tryCandidate(activity, source, state, sorted, index + 1, baseItems, treeReason)
        }
        handler.postDelayed(timeout, JS_ATTEMPT_TIMEOUT_MS)
        evalJsText(target, depth = 0,
            onText = { raw ->
                if (settled) return@evalJsText
                settled = true
                handler.removeCallbacks(timeout)
                state.jsPending--
                if (state.triggered || activity.isFinishing || activity.isDestroyed) {
                    state.evalChainActive = false
                    return@evalJsText
                }
                val payload = parseJsPayload(raw)
                val pageUrl = payload?.href?.takeIf { it.isNotBlank() } ?: url
                val sources = payload?.sources().orEmpty()
                // 每次 JS 返回都记一行摘要：下一轮靠它区分是
                // 时机问题（readyState 未 complete、正文全空）
                // 还是结构问题（htmlLen 很大但三路正文都空）。
                DiagLog.log(
                    activity, "page-js",
                    "${activity.javaClass.name} 候选[$index/${sorted.size}] $wvClass " +
                        (payload?.summary() ?: "JS 返回无法解析（原始长度 ${(raw ?: "").length}）"),
                )
                if (sources.isEmpty()) {
                    // 全空不算这个候选可用：继续试下一个候选，
                    // 本候选靠后续扫描（窗口已延长到 15 秒）重试。
                    state.lastJsInfo = if (payload != null) {
                        "JS 返回全空：readyState=${payload.readyState}, " +
                            "htmlLen=${payload.htmlLen}, frames=${payload.frameCount}" +
                            "（webview=$wvClass url=$pageUrl）"
                    } else {
                        "JS 返回空（webview=$wvClass url=$pageUrl）"
                    }
                    logJsInfoOnce(activity, state, wvClass, pageUrl, state.lastJsInfo)
                    tryCandidate(activity, source, state, sorted, index + 1, baseItems, treeReason)
                    return@evalJsText
                }
                state.evalChainActive = false
                // 逐源试解析——inner/frames/text 按可见优先
                // 逐个喂解析器，任一源命中即停（顺序口径见
                // JsPayload.sources 的注释）。
                val failNotes = ArrayList<String>()
                var hitBill: ParsedBill? = null
                var hitSource = ""
                for ((srcName, srcText) in sources) {
                    val merged = ArrayList(baseItems)
                    srcText.split('\n').map { it.trim() }.filter { it.isNotBlank() }
                        .forEach { merged.add(TextItem(it, 0f)) }
                    val o = BillPageParser.parse(merged)
                    if (o.bill != null) {
                        hitBill = o.bill
                        hitSource = srcName
                        break
                    }
                    failNotes.add(
                        "[$srcName ${srcText.length}字] ${o.reason}" +
                            if (o.detail.isNotBlank()) "（${o.detail}）" else "",
                    )
                }
                val jsDesc = "webview=$wvClass url=$pageUrl" +
                    (payload?.let {
                        "，readyState=${it.readyState}，htmlLen=${it.htmlLen}，frames=${it.frameCount}"
                    } ?: "")
                if (hitBill != null) {
                    state.lastJsInfo = "JS 返回正文，来源=$hitSource 解析命中（$jsDesc）"
                    logJsInfoOnce(
                        activity, state, wvClass, pageUrl,
                        "JS 返回正文（来源=$hitSource）并解析命中",
                    )
                    onHit(activity, source, state, hitBill)
                } else {
                    // 三个源都未命中：首选源（inner）原文存下，
                    // 未命中日志打它的前 600 字摘录 + 逐源失败
                    // 细节（金额候选、语义命中、被哪条门控拦
                    // 下），下一轮直接照原文定案。
                    val detail = failNotes.joinToString("；")
                    state.lastSourceExcerpt = sources.first().second
                    state.lastJsInfo = "JS 取到正文但逐源解析均未命中：$detail（$jsDesc）"
                    logJsInfoOnce(
                        activity, state, wvClass, pageUrl,
                        "JS 取到正文但逐源解析均未命中",
                    )
                    maybeLogMissFromJs(activity, state, "逐源解析均未命中：$detail", baseItems)
                }
            },
            onError = { e ->
                if (settled) return@evalJsText
                settled = true
                handler.removeCallbacks(timeout)
                state.jsPending--
                state.lastJsInfo = "JS 报错：${e.javaClass.simpleName}: ${e.message ?: ""}" +
                    "（webview=$wvClass url=$url）"
                DiagLog.log(
                    activity, "page-js",
                    "${activity.javaClass.name} 候选[$index/${sorted.size}] $wvClass 失败：${e.javaClass.simpleName}，试下一个",
                )
                logJsInfoOnce(activity, state, wvClass, url, "JS 报错：${e.javaClass.simpleName}")
                tryCandidate(activity, source, state, sorted, index + 1, baseItems, treeReason)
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
        logMiss(
            activity,
            "$reason；JS 取文：${state.lastJsInfo}",
            items,
            state.lastSourceExcerpt.takeIf { it.isNotBlank() },
            force = state.manualPending,
        )
        onManualMiss(activity, state)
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
            method.invoke(target, JS_SCRIPT, proxy)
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
            // 系统 WebView、XWeb、TBS、UC 内核都记为候选，走反射
            // JS 通道。但名字带 WebView 的不一定是真 WebView：
            // WebViewKeyboardLinearLayout 只是防键盘遮挡的容器，
            // 真 WebView 是它的子控件——所以是 ViewGroup 就继续
            // 往下遍历，把子候选也收齐，逐个试时再按优先级排。
            webCandidates.add(view)
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    collect(view.getChildAt(i), out, webCandidates, budget)
                }
            }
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
