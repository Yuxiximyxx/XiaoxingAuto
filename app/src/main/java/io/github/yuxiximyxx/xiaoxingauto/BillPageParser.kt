package io.github.yuxiximyxx.xiaoxingauto

import java.util.Calendar
import kotlin.math.abs

/** 页面里一个文本控件的文本与字号（px，相对大小用于认主金额）。 */
data class TextItem(val text: String, val sizePx: Float)

/** 账单页解析出的一笔账：[timeMillis] 是账单上的交易时间，提不到为 null。 */
data class ParsedBill(
    val type: String,
    val amount: Double,
    val merchant: String,
    val timeMillis: Long?,
)

/**
 * 账单页/支付成功页文本解析（v1.0.1 新增通道）：
 *
 * 输入是进程内遍历 View 树收集的全部 TextView 文本（含字号）。
 * 判定为账单页要同时满足：有金额 + 有账单语义关键词。提取：
 * - 金额：带符号（+/-）或 ¥ 的候选里取字号最大的那个——账单页
 *   的主金额总是最大的字；方向优先看金额符号，其次看
 *   付款/收款类关键词，都没有默认支出；
 * - 商户：先按「收款方/商户/付款给…」等标签找同行或下一行
 *   文本，再看金额控件前后相邻的标题文本，最后用通知识别的
 *   句式正则兜底；
 * - 时间：先按「支付时间/交易时间…」标签邻近找，再全文找第
 *   一个完整日期时间（yyyy-MM-dd HH:mm:ss 等格式），解析成
 *   毫秒传给 Scheme；提不到返回 null（确认窗用当前时间）。
 *
 * 退款账单与账单列表页明确排除（与通知通道的既定口径一致：
 * 退款不自动记；列表页不是单笔账）。
 */
object BillPageParser {

    /**
     * 解析结果。[detail] 是失败诊断细节（v1.0.5 加）：找到的
     * 金额候选列表（值+原文片段）、账单语义关键词命中情况、
     * 被哪条门控拦下——未命中时随 [page-miss] 日志打出，是
     * 下一轮定案的关键证据。
     */
    data class Outcome(val bill: ParsedBill?, val reason: String, val detail: String = "")

    private val SEMANTIC_KEYWORDS = listOf(
        "交易单号", "商户单号", "订单号", "支付时间", "交易时间",
        "支付方式", "付款方式", "当前状态", "交易状态", "收款方",
        "账单详情", "交易详情", "交易成功", "支付成功", "付款成功",
        "收款成功", "交易创建", "商品说明", "付款给", "转账给",
    )
    private val LIST_MARKERS = listOf("筛选", "本月支出", "本月收入", "全部账单", "账单统计", "收支统计")
    private val REFUND_MARKERS = listOf("退款成功", "已全额退款", "退款完成", "已退款到账")

    private val EXPENSE_MERCHANT_LABELS = listOf(
        "收款方", "商户名称", "商户", "付款给", "收款人", "转账给",
        "交易对象", "对方", "门店名称", "门店", "商品名称", "商品",
    )
    private val INCOME_MERCHANT_LABELS = listOf(
        "付款方", "转账人", "交易对象", "对方", "来源", "收款方",
    )
    private val TIME_LABELS = listOf(
        "支付时间", "交易时间", "付款时间", "创建时间", "转账时间",
        "收款时间", "完成时间", "到账时间",
    )

    /** 不是商户名的词：标签、状态、按钮文案，商户候选命中即弃。 */
    private val NOT_MERCHANT = setOf(
        "支付成功", "付款成功", "交易成功", "收款成功", "当前状态",
        "交易状态", "支付方式", "付款方式", "交易单号", "商户单号",
        "订单号", "完成", "返回", "申请退款", "开发票", "查看账单",
        "交易详情", "账单详情", "金额", "支出", "收入", "备注",
        "全部", "更多", "详情", "删除账单", "对此账单有疑问",
    )

    private val AMOUNT_TOKEN = Regex("""([+-])?\s*[¥￥]?\s*(\d[\d,]*\.\d{2}|\d[\d,]*)\s*元?""")
    private val DATETIME_PATTERNS = listOf(
        Regex("""(\d{4})[-/](\d{1,2})[-/](\d{1,2})\s+(\d{1,2}):(\d{2})(?::(\d{2}))?"""),
        Regex("""(\d{4})年(\d{1,2})月(\d{1,2})日\s*(\d{1,2}):(\d{2})(?::(\d{2}))?"""),
    )
    private val DATETIME_NO_YEAR = Regex("""(\d{1,2})月(\d{1,2})日\s*(\d{1,2}):(\d{2})""")

    private data class AmountCandidate(
        val value: Double,
        val sign: String?,
        val hasSymbol: Boolean,
        val sizePx: Float,
        val itemIndex: Int,
    )

    fun parse(items: List<TextItem>): Outcome {
        val lines = items.map { it.text.trim() }.filter { it.isNotBlank() }
        if (lines.isEmpty()) return Outcome(null, "页面无文本", "文本行 0 条")
        val joined = lines.joinToString(" ")

        // 金额候选（带下标与字号，供主金额挑选与商户邻近定位）
        val candidates = ArrayList<AmountCandidate>()
        items.forEachIndexed { idx, item ->
            val t = item.text.trim()
            if (t.isBlank()) return@forEachIndexed
            for (m in AMOUNT_TOKEN.findAll(t)) {
                val v = m.groupValues[2].replace(",", "").toDoubleOrNull() ?: continue
                if (v <= 0.0 || v > 1_000_000.0) continue
                candidates.add(
                    AmountCandidate(
                        value = v,
                        sign = m.groupValues[1].ifBlank { null },
                        hasSymbol = t.contains('¥') || t.contains('￥') || m.groupValues[1].isNotBlank(),
                        sizePx = item.sizePx,
                        itemIndex = idx,
                    ),
                )
            }
        }

        // 失败诊断细节（v1.0.5）：金额候选长什么样、语义关键词
        // 命中了哪些——未命中时随日志打出，下一轮照此定案。
        val semHits = SEMANTIC_KEYWORDS.filter { joined.contains(it) }
        val semDesc = if (semHits.isEmpty()) {
            "语义关键词命中：无"
        } else {
            "语义关键词命中：${semHits.joinToString("/")}"
        }
        val candDesc = if (candidates.isEmpty()) {
            "金额候选：无"
        } else {
            val shown = candidates.take(8).joinToString("、") { c ->
                val snippet = items.getOrNull(c.itemIndex)?.text?.trim()?.take(24).orEmpty()
                "${c.value}←「$snippet」"
            }
            val more = if (candidates.size > 8) "…共 ${candidates.size} 个" else ""
            "金额候选 ${candidates.size} 个：$shown$more"
        }
        val detail = "$semDesc；$candDesc"

        if (REFUND_MARKERS.any { joined.contains(it) }) {
            return Outcome(null, "退款账单，按既定口径不自动记", "被门控[退款页]拦下；$detail")
        }
        if (candidates.size >= 6 && LIST_MARKERS.any { joined.contains(it) }) {
            return Outcome(null, "疑似账单列表页（金额候选 ${candidates.size} 个），跳过", "被门控[列表页]拦下；$detail")
        }
        if (semHits.isEmpty()) {
            return Outcome(null, "缺账单语义关键词", "被门控[无语义]拦下；$detail")
        }
        if (candidates.isEmpty()) return Outcome(null, "没找到金额", "被门控[无金额]拦下；$detail")

        // 主金额：带符号/¥ 的候选里取字号最大者；都没有才看全部候选
        val signed = candidates.filter { it.hasSymbol }
        val pool = if (signed.isNotEmpty()) signed else candidates
        val main = pool.maxWithOrNull(
            compareBy<AmountCandidate> { it.sizePx }.thenBy { -it.itemIndex },
        ) ?: return Outcome(null, "没找到金额")

        val income = when (main.sign) {
            "+" -> true
            "-" -> false
            else -> {
                val incomeHit = listOf("收款成功", "已收款", "收款金额", "转入", "到账")
                    .any { joined.contains(it) }
                val expenseHit = listOf("付款成功", "支付成功", "付款金额", "消费", "转出", "支出")
                    .any { joined.contains(it) }
                incomeHit && !expenseHit
            }
        }

        val merchant = extractMerchant(lines, items, main.itemIndex, income)
        val time = extractTime(lines, joined)
        return Outcome(
            ParsedBill(
                type = if (income) "收入" else "支出",
                amount = main.value,
                merchant = merchant,
                timeMillis = time,
            ),
            "命中",
            detail,
        )
    }

    // ---------- 商户 ----------

    private fun extractMerchant(
        lines: List<String>,
        items: List<TextItem>,
        amountIndex: Int,
        income: Boolean,
    ): String {
        val labels = if (income) INCOME_MERCHANT_LABELS else EXPENSE_MERCHANT_LABELS
        labelSearch@ for (label in labels) {
            for (i in lines.indices) {
                val line = lines[i]
                if (line == label || line == "$label：" || line == "$label:") {
                    val next = lines.getOrNull(i + 1)
                    if (next != null && isPlausibleMerchant(next)) return cleanMerchant(next)
                    continue
                }
                if (line.startsWith(label)) {
                    val rest = line.substring(label.length)
                        .trim().trimStart('：', ':', ' ').trim()
                    if (rest.isNotBlank() && isPlausibleMerchant(rest)) return cleanMerchant(rest)
                    continue@labelSearch
                }
            }
        }
        // 金额控件相邻的标题文本（支付成功页常把商户名大字放在金额上方）
        for (idx in listOf(amountIndex - 1, amountIndex - 2, amountIndex + 1)) {
            val t = items.getOrNull(idx)?.text?.trim().orEmpty()
            if (t.isNotBlank() && isPlausibleMerchant(t)) return cleanMerchant(t)
        }
        // 句式兜底（与通知识别同一套）
        PayParser.merchantIn(lines.joinToString(" "), income)?.let { return it }
        return "未知商户"
    }

    private fun isPlausibleMerchant(s: String): Boolean {
        val t = s.trim()
        if (t.isBlank() || t.length > 32) return false
        if (t in NOT_MERCHANT) return false
        if (t.contains("单号") || t.contains("时间") || t.contains("状态") || t.contains("方式")) {
            return false
        }
        // 纯金额/日期样文本不是商户名
        if (AMOUNT_TOKEN.matches(t) || DATETIME_PATTERNS.any { it.containsMatchIn(t) }) return false
        if (t.all { it.isDigit() || it in ".-/: " }) return false
        return true
    }

    private fun cleanMerchant(raw: String): String {
        var s = raw.trim()
        val cut = s.indexOfAny(charArrayOf('，', ',', '。', '；', ';', '（', '(', '\n'))
        if (cut > 0) s = s.substring(0, cut)
        s = s.trim().trim('"', '\'', '“', '”', ' ')
        if (s.length > 24) s = s.substring(0, 24)
        return s.ifBlank { "未知商户" }
    }

    // ---------- 时间 ----------

    private fun extractTime(lines: List<String>, joined: String): Long? {
        for (label in TIME_LABELS) {
            for (i in lines.indices) {
                val line = lines[i]
                if (line.startsWith(label)) {
                    parseDateTime(line)?.let { return it }
                    lines.getOrNull(i + 1)?.let { next -> parseDateTime(next)?.let { return it } }
                }
            }
        }
        return parseDateTime(joined)
    }

    private fun parseDateTime(text: String): Long? {
        for (p in DATETIME_PATTERNS) {
            val m = p.find(text) ?: continue
            val g = m.groupValues
            return buildTime(
                g[1].toInt(), g[2].toInt(), g[3].toInt(),
                g[4].toInt(), g[5].toInt(), g.getOrNull(6)?.toIntOrNull() ?: 0,
            )
        }
        val m = DATETIME_NO_YEAR.find(text)
        if (m != null) {
            val g = m.groupValues
            val year = Calendar.getInstance().get(Calendar.YEAR)
            return buildTime(year, g[1].toInt(), g[2].toInt(), g[3].toInt(), g[4].toInt(), 0)
        }
        return null
    }

    private fun buildTime(y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int): Long? {
        return try {
            val cal = Calendar.getInstance()
            cal.set(y, mo - 1, d, h, mi, s)
            cal.set(Calendar.MILLISECOND, 0)
            val t = cal.timeInMillis
            val now = System.currentTimeMillis()
            // 合理性：不在未来一天之后、不早于三年前，否则多半是误抠
            if (t > now + 24 * 3600_000L) return null
            if (abs(now - t) > 3L * 365 * 24 * 3600_000L) return null
            t
        } catch (t: Throwable) {
            null
        }
    }
}
