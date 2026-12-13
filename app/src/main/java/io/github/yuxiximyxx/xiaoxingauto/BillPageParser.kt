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
    /**
     * 借贷方向建议（v1.11.35）：页面出现「还款成功」时 type
     * 给「借贷」、这里给方向小类（如「还款」），确认窗按它
     * 预选——只是默认落点建议，用户在窗里随时能改类型。
     */
    val loanChild: String? = null,
    /**
     * 付款方式线索（v1.0.15）：页面「付款方式/支付方式」栏
     * 的值（如「零钱通」「建设银行储蓄卡（1234）」），供确认
     * 窗按 [RouteHint] 预选出账账户；没有为 null。
     */
    val payMethod: String? = null,
    /**
     * 收款方式线索（v1.0.15）：页面「收款方式/到账方式」栏
     * 的值，转账类账单上与 [payMethod] 凑齐两端时给确认窗
     * 预选入账账户；没有为 null。
     */
    val payMethodIn: String? = null,
)

/**
 * 账单页/支付成功页文本解析（v1.0.1 新增通道，v1.0.7 按真机
 * 原文定案重修金额与门控）：
 *
 * 输入是进程内遍历 View 树收集的全部 TextView 文本（含字号），
 * 或 H5 页 JS 取回的正文（按行拆成 TextItem、字号 0）。
 * 判定为账单页要同时满足：有金额 + 有账单语义关键词。提取：
 * - 金额（v1.0.7 卫生规则）：候选必须带两位小数、或带货币
 *   标记（¥/￥/元/美元等）、或带 +/- 符号，裸整数不算；落在
 *   日期时间表达式或汇率表达式（「1美元=6.706876人民币」）
 *   范围内的数字一律剔除——v1.0.6 真机实证：一笔 Steam 账单
 *   页里日期与汇率被抠出 11 个假候选、把真账单误杀成列表页。
 *   主金额优先取带符号候选（账单主金额必带 +/-），其次强
 *   候选，同池内取字号最大者；
 * - 金额（v1.11.35，支付宝花呗还款页真机实证：弹窗把金额
 *   识成 2027.00、真实金额是独立成行的 31.56）：主金额挑选
 *   改为分级——独立成行（整行只有金额本身）的候选最优先；
 *   年份样候选（四位整数落在 1990–2099 且无小数、或带千分
 *   位逗号，多半是日期/账期碎片或次级总额）降级；然后才轮
 *   到带符号 > 强候选 > 普通候选与总额标签（应还/账单金额
 *   等）降级。日期时间覆盖再加固：融合形态（日期与时刻无
 *   空格）、只有时刻、年月片段（2026-12 / 2026.12）一律圈
 *   进排除范围；连字符号守卫——「-」前面紧贴数字/字母/-/.
 *   时不是负号（那是日期或编号里的连字符），数字碎片不作
 *   候选。页面出现「还款成功」时按借贷-还款给默认落点
 *   建议（type=借贷、loanChild=还款），不写死、可改；
 * - 商户：主金额同一控件里金额前方的标题 → 金额上方相邻
 *   控件 → 标签找值 → 「商户全称」（整行标签与句中标签都
 *   认，值取到下一个栏目名之前）→ 金额下方相邻控件 →
 *   句式兜底。商品名（如 Steampowered.com）不当商户；
 * - 时间：先按「支付时间/交易时间…」标签邻近找，再全文找
 *   第一个完整日期时间，解析成毫秒传给 Scheme；提不到
 *   返回 null（确认窗用当前时间）。
 *
 * 退款账单明确排除。账单列表页门控（v1.0.7 重做）：只数
 * 强候选（带符号或货币标记）——强候选 ≥4 个判列表页；
 * 有列表标记（筛选/本月支出等）且强候选 ≥3 个也判；页面
 * 只有一个带符号金额且有交易单号/订单号语义时强制按详情
 * 页处理，列表门控不得拦下。
 */
object BillPageParser {

    /**
     * 解析结果。[detail] 是失败诊断细节（v1.0.5 加）：找到的
     * 金额候选列表（值+原文片段）、账单语义关键词命中情况、
     * 被哪条门控拦下——未命中时随 [page-miss] 日志打出。
     */
    data class Outcome(val bill: ParsedBill?, val reason: String, val detail: String = "")

    private val SEMANTIC_KEYWORDS = listOf(
        "交易单号", "商户单号", "订单号", "支付时间", "交易时间",
        "支付方式", "付款方式", "当前状态", "交易状态", "收款方",
        "账单详情", "交易详情", "交易成功", "支付成功", "付款成功",
        "收款成功", "交易创建", "商品说明", "付款给", "转账给",
        "已收款", "存入零钱", "转账时间", "收款时间", "转账单号",
    )
    private val LIST_MARKERS = listOf(
        "筛选", "本月支出", "本月收入", "全部账单", "账单统计", "收支统计", "账单月份",
    )
    private val REFUND_MARKERS = listOf("退款成功", "已全额退款", "退款完成", "已退款到账")

    // 商户标签：「商户全称」走 extractFullNameMerchant 专用逻辑；
    // 「商品/商品名称」是商品名、不是商户，刻意不进标签表。
    private val EXPENSE_MERCHANT_LABELS = listOf(
        "收款方", "商户名称", "商户", "付款给", "收款人", "转账给",
        "交易对象", "对方", "门店名称", "门店",
    )
    private val INCOME_MERCHANT_LABELS = listOf(
        "付款方", "转账人", "交易对象", "对方", "来源", "收款方",
    )
    private const val FULL_NAME_LABEL = "商户全称"
    /** 「商户」标签后紧跟这些后缀时，命中的其实是更长的标签（如商户全称），跳过。 */
    private val LABEL_SUFFIXES = setOf("全称", "单号", "名称")
    /** 「商户全称」句中取值时，值到下一个栏目名之前为止。 */
    private val FULL_NAME_BOUNDARIES = listOf(
        "收单机构", "支付方式", "付款方式", "交易单号", "商户单号",
        "订单号", "支付时间", "交易时间", "创建时间", "当前状态",
        "账单服务", "商品",
    )
    private val TIME_LABELS = listOf(
        "支付时间", "交易时间", "付款时间", "创建时间", "转账时间",
        "收款时间", "完成时间", "到账时间",
    )

    /** 不是商户名的词：标签、状态、按钮文案、渠道名，商户候选命中即弃。 */
    private val NOT_MERCHANT = setOf(
        "支付成功", "付款成功", "交易成功", "收款成功", "当前状态",
        "交易状态", "支付方式", "付款方式", "交易单号", "商户单号",
        "订单号", "完成", "返回", "申请退款", "开发票", "查看账单",
        "交易详情", "账单详情", "金额", "支出", "收入", "备注",
        "全部", "更多", "详情", "删除账单", "对此账单有疑问",
        "应付", "实付", "合计", "总计", "应付金额", "实付金额",
        "微信支付", "支付宝支付", "财付通", "全称",
        "你已收款", "已收款", "资金已存入零钱", "零钱余额",
    )

    private val AMOUNT_TOKEN = Regex("""([+-])?\s*[¥￥]?\s*(\d[\d,]*\.\d{2}|\d[\d,]*)\s*元?""")
    private val CURRENCY_WORDS = listOf("美元", "人民币", "欧元", "英镑", "日元", "港币", "韩元")
    private val DATETIME_PATTERNS = listOf(
        // 日期与时刻之间的空白可有可无：H5 的 textContent 把
        // 两个文本节点直接拼起来时就没有空格（融合形态）
        Regex("""(\d{4})[-/](\d{1,2})[-/](\d{1,2})\s*(\d{1,2}):(\d{2})(?::(\d{2}))?"""),
        Regex("""(\d{4})年(\d{1,2})月(\d{1,2})日\s*(\d{1,2}):(\d{2})(?::(\d{2}))?"""),
    )
    private val DATETIME_NO_YEAR = Regex("""(\d{1,2})月(\d{1,2})日\s*(\d{1,2}):(\d{2})""")
    /** 只有日期、没有时刻的表达式：只用来圈定金额排除范围，不参与时间提取。 */
    private val DATE_ONLY_PATTERNS = listOf(
        Regex("""\d{4}年\d{1,2}月\d{1,2}日"""),
        Regex("""\d{4}[-/]\d{1,2}[-/]\d{1,2}"""),
    )
    /** 只有时刻的表达式（01:27:58）：只用来圈定金额排除范围。 */
    private val TIME_ONLY_PATTERN = Regex("""\d{1,2}:\d{2}(?::\d{2})?""")
    /**
     * 年月片段（2026-12 / 2026.12）：只用来圈定金额排除范围。
     * 「2026-12」的连字符曾被金额正则当成负号、把 12.00 认成
     * 主金额；点分形态前面带 ¥ 时是真金额，不排除。
     * 点分形态只认真年月（19/20 开头、月份 01–12）且前面
     * 无 +/-/¥：旧版 \d{4}\.\d{1,2} 把转账收款「+1000.00」
     * 误杀成年月（2026-12-13 真机日志定案，inner 源无金额）。
     */
    private val YEAR_MONTH_PATTERNS = listOf(
        Regex("""\d{4}[-/]\d{1,2}"""),
        Regex("""(?<![¥￥+\-])(?:19|20)\d{2}\.(?:0[1-9]|1[0-2])(?!\d)"""),
    )
    /** 总额类标签：候选所在行带这些词时多半是应还总额/额度类次级金额，主金额挑选时降级。 */
    private val TOTAL_LABELS = listOf(
        "应还", "待还", "账单金额", "总金额", "应付总额", "可用额度", "剩余额度", "总额度",
    )
    /** 汇率等式，如「1美元=6.706876人民币」：整段圈为金额排除范围。 */
    private val RATE_EQ_PATTERN = Regex(
        """\d+(?:\.\d+)?\s*(?:美元|欧元|英镑|日元|港币|韩元|人民币|元)?\s*=\s*\d+(?:\.\d+)?\s*(?:美元|欧元|英镑|日元|港币|韩元|人民币|元)?""",
    )

    private data class AmountCandidate(
        val value: Double,
        val sign: String?,
        val currency: Boolean,
        val sizePx: Float,
        val itemIndex: Int,
        val matchStart: Int,
        /** 独立成行：所在文本行trim 后只剩金额本身——详情页主金额的典型形态。 */
        val standalone: Boolean,
        /** 年份样：四位整数落在 1990–2099 且无小数、或带千分位逗号——多半是日期/账期碎片。 */
        val yearLike: Boolean,
        /** 所在行带总额类标签（应还/账单金额等）——多半是次级金额。 */
        val labeledTotal: Boolean,
    ) {
        /** 强候选：带符号或货币标记——列表页门控只数它。 */
        val strong: Boolean get() = sign != null || currency

        /** 挑选分级：带符号 0、强候选 1、普通候选 2，数字小者优先。 */
        val classRank: Int get() = when {
            sign != null -> 0
            strong -> 1
            else -> 2
        }
    }

    /** 数字落在这些范围内不算金额：日期时间表达式、汇率表达式、「汇率」之后的说明段。 */
    private fun exclusionRanges(t: String): List<IntRange> {
        val ranges = ArrayList<IntRange>()
        for (p in DATETIME_PATTERNS) for (m in p.findAll(t)) ranges.add(m.range)
        for (m in DATETIME_NO_YEAR.findAll(t)) ranges.add(m.range)
        for (p in DATE_ONLY_PATTERNS) for (m in p.findAll(t)) ranges.add(m.range)
        for (m in TIME_ONLY_PATTERN.findAll(t)) ranges.add(m.range)
        for (p in YEAR_MONTH_PATTERNS) for (m in p.findAll(t)) ranges.add(m.range)
        for (m in RATE_EQ_PATTERN.findAll(t)) ranges.add(m.range)
        var idx = t.indexOf("汇率")
        while (idx >= 0) {
            ranges.add(idx until minOf(t.length, idx + 48))
            idx = t.indexOf("汇率", idx + 2)
        }
        return ranges
    }

    fun parse(items: List<TextItem>): Outcome {
        val lines = items.map { it.text.trim() }.filter { it.isNotBlank() }
        if (lines.isEmpty()) return Outcome(null, "页面无文本", "文本行 0 条")
        val joined = lines.joinToString(" ")

        // 金额候选（带下标、字号与匹配位置，供主金额挑选与
        // 商户邻近定位；先过 v1.0.7 卫生规则再入列）
        val candidates = ArrayList<AmountCandidate>()
        items.forEachIndexed { idx, item ->
            val t = item.text
            if (t.isBlank()) return@forEachIndexed
            val excl = exclusionRanges(t)
            for (m in AMOUNT_TOKEN.findAll(t)) {
                if (excl.any { m.range.first <= it.last && it.first <= m.range.last }) continue
                val numStr = m.groupValues[2]
                val v = numStr.replace(",", "").toDoubleOrNull() ?: continue
                if (v <= 0.0 || v > 1_000_000.0) continue
                var sign = m.groupValues[1].ifBlank { null }
                // 连字符号守卫（v1.11.35）：「-」前面紧贴数字/
                // 字母/-/./ 时，它是日期（2026-12）、编号或
                // 脚本表达式里的连字符，不是负号——符号作废，
                // 剩下的裸数字再按卫生规则决定去留
                if (sign != null && m.range.first > 0) {
                    val before = t[m.range.first - 1]
                    if (before.isDigit() || before.isLetter() ||
                        before == '-' || before == '/' || before == '.'
                    ) {
                        sign = null
                    }
                }
                // 数字碎片守卫：数字部分前面紧贴数字或小数点，
                // 说明匹配起点落在一个更长的数字串中间，跳过；
                // 匹配后面紧跟「-数字」说明是日期/区间的头一段，
                // 同样跳过
                val digitOffset = m.value.indexOfFirst { it.isDigit() }
                if (digitOffset >= 0) {
                    val numStart = m.range.first + digitOffset
                    if (numStart > 0 && (t[numStart - 1].isDigit() || t[numStart - 1] == '.')) {
                        continue
                    }
                }
                val afterIdx = m.range.last + 1
                if (afterIdx + 1 < t.length && t[afterIdx] == '-' && t[afterIdx + 1].isDigit()) {
                    continue
                }
                val decimal2 = numStr.contains('.')
                val tail = if (m.range.last + 1 < t.length) {
                    t.substring(m.range.last + 1, minOf(t.length, m.range.last + 3))
                } else {
                    ""
                }
                val currency = m.value.contains('¥') || m.value.contains('￥') ||
                    m.value.contains('元') || CURRENCY_WORDS.any { tail.startsWith(it) }
                // 卫生规则：带两位小数、带货币标记、带符号，
                // 三者居一才算候选，裸整数不算
                if (!decimal2 && !currency && sign == null) continue
                val intPart = numStr.substringBefore('.').replace(",", "")
                val yearLike = intPart.length == 4 &&
                    (intPart.toIntOrNull() ?: 0) in 1990..2099 &&
                    (!decimal2 || numStr.contains(','))
                candidates.add(
                    AmountCandidate(
                        value = v,
                        sign = sign,
                        currency = currency,
                        sizePx = item.sizePx,
                        itemIndex = idx,
                        matchStart = m.range.first,
                        standalone = t.trim() == m.value.trim(),
                        yearLike = yearLike,
                        labeledTotal = TOTAL_LABELS.any { t.contains(it) },
                    ),
                )
            }
        }

        // 失败诊断细节：金额候选长什么样、语义关键词命中了
        // 哪些——未命中时随日志打出。
        val semHits = SEMANTIC_KEYWORDS.filter { joined.contains(it) }
        val semDesc = if (semHits.isEmpty()) {
            "语义关键词命中：无"
        } else {
            "语义关键词命中：${semHits.joinToString("/")}"
        }
        val strongCount = candidates.count { it.strong }
        val candDesc = if (candidates.isEmpty()) {
            "金额候选：无"
        } else {
            val shown = candidates.take(8).joinToString("、") { c ->
                val snippet = items.getOrNull(c.itemIndex)?.text?.trim()?.take(24).orEmpty()
                "${c.value}←「$snippet」"
            }
            val more = if (candidates.size > 8) "…共 ${candidates.size} 个" else ""
            "金额候选 ${candidates.size} 个（强 $strongCount 个）：$shown$more"
        }
        val detail = "$semDesc；$candDesc"

        if (REFUND_MARKERS.any { joined.contains(it) }) {
            return Outcome(null, "退款账单，按既定口径不自动记", "被门控[退款页]拦下；$detail")
        }
        // 列表页门控（v1.0.7）：只数强候选；只有一个带符号
        // 金额且有交易单号/订单号语义的页面是详情页，强制放行
        val signedCount = candidates.count { it.sign != null }
        val hasOrderSemantic = joined.contains("交易单号") || joined.contains("订单号") ||
            joined.contains("转账单号")
        val forceDetail = signedCount == 1 && hasOrderSemantic
        val listMarkerHit = LIST_MARKERS.any { joined.contains(it) }
        if (!forceDetail && (strongCount >= 4 || (listMarkerHit && strongCount >= 3))) {
            return Outcome(
                null,
                "疑似账单列表页（强金额候选 $strongCount 个），跳过",
                "被门控[列表页]拦下；$detail",
            )
        }
        if (semHits.isEmpty()) {
            return Outcome(null, "缺账单语义关键词", "被门控[无语义]拦下；$detail")
        }
        if (candidates.isEmpty()) return Outcome(null, "没找到金额", "被门控[无金额]拦下；$detail")

        // 主金额分级挑选（v1.11.35 改，原 v1.0.7 的池逻辑在
        // 支付宝页上翻车：带 ¥ 的次级金额/日期碎片会压过独立
        // 成行的真实金额）：独立成行最优先；年份样候选降级；
        // 再按带符号 > 强候选 > 普通候选分级；带总额标签的
        // 降级；同级内取字号最大、位置最靠前者。各级都只是
        // 排序不是剔除——页面上只有一个候选时它仍然当选。
        val main = candidates.minWithOrNull(
            compareBy<AmountCandidate> { if (it.standalone) 0 else 1 }
                .thenBy { if (it.yearLike) 1 else 0 }
                .thenBy { it.classRank }
                .thenBy { if (it.labeledTotal) 1 else 0 }
                .thenByDescending { it.sizePx }
                .thenBy { it.itemIndex }
                .thenBy { it.matchStart },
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

        val merchant = extractMerchant(lines, items, main, income)
        val time = extractTime(lines, joined)
        // 来源去向线索（v1.0.15）：付款/收款方式栏的值随单
        // 带走，确认窗按 RouteHint 归一化匹配账户预选
        val payMethod = extractLabeledValue(lines, RouteHint.OUT_LABELS)
        val payMethodIn = extractLabeledValue(lines, RouteHint.IN_LABELS)
        // 还款类账单的默认落点建议（v1.11.35）：花呗/信用卡
        // 还款在小星里是借贷或转账，不是消费支出——页面出现
        // 「还款成功」时建议按借贷-还款预选，确认窗里可改。
        val loanChild = if (joined.contains("还款成功")) "还款" else null
        return Outcome(
            ParsedBill(
                type = when {
                    loanChild != null -> "借贷"
                    income -> "收入"
                    else -> "支出"
                },
                amount = main.value,
                merchant = merchant,
                timeMillis = time,
                loanChild = loanChild,
                payMethod = payMethod,
                payMethodIn = payMethodIn,
            ),
            "命中",
            detail,
        )
    }

    // ---------- 商户 ----------

    private fun extractMerchant(
        lines: List<String>,
        items: List<TextItem>,
        main: AmountCandidate,
        income: Boolean,
    ): String {
        // 1) 主金额同一控件里、金额前方的标题文本（H5 账单页
        //    常把商户名与金额挤在同一段里，如「Valve  -33.00」）
        val rawAmountText = items.getOrNull(main.itemIndex)?.text.orEmpty()
        if (main.matchStart > 0 && main.matchStart <= rawAmountText.length) {
            var prefix = rawAmountText.substring(0, main.matchStart).trim()
                .trimEnd('-', '+', '¥', '￥', '：', ':', '>', ' ')
            if (prefix.length > 32) {
                prefix = prefix.split(Regex("""\s+""")).lastOrNull().orEmpty()
            }
            if (isPlausibleMerchant(prefix)) return cleanMerchant(prefix)
        }
        // 2) 金额上方相邻控件的标题文本（原生账单页/支付成功页
        //    常把商户名大字放在金额上方）
        for (idx in listOf(main.itemIndex - 1, main.itemIndex - 2)) {
            val t = items.getOrNull(idx)?.text?.trim().orEmpty()
            if (t.isNotBlank() && isPlausibleMerchant(t)) return cleanMerchant(t)
        }
        // 3) 标签找值（同行剩余或下一行）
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
                    // 「商户」后紧跟 全称/单号/名称 时命中的是更
                    // 长的标签本身，不是商户值，跳过这一行
                    if (rest in LABEL_SUFFIXES) continue
                    if (rest.isNotBlank() && isPlausibleMerchant(rest)) return cleanMerchant(rest)
                    continue@labelSearch
                }
            }
        }
        // 4) 商户全称（商户的正式名，如 Valve Corporation）
        if (!income) {
            extractFullNameMerchant(lines, lines.joinToString(" "))?.let { return it }
        }
        // 5) 金额下方相邻控件
        val below = items.getOrNull(main.itemIndex + 1)?.text?.trim().orEmpty()
        if (below.isNotBlank() && isPlausibleMerchant(below)) return cleanMerchant(below)
        // 6) 句式兜底（与通知识别同一套）
        PayParser.merchantIn(lines.joinToString(" "), income)?.let { return it }
        return "未知商户"
    }

    /** 「商户全称」取值：整行标签看下一行、同行标签取剩余、H5 句中标签取到下一个栏目名之前。 */
    private fun extractFullNameMerchant(lines: List<String>, joined: String): String? {
        for (i in lines.indices) {
            val line = lines[i]
            if (line == FULL_NAME_LABEL || line == "$FULL_NAME_LABEL：" || line == "$FULL_NAME_LABEL:") {
                val next = lines.getOrNull(i + 1)
                if (next != null && isPlausibleMerchant(next)) return cleanMerchant(next)
                continue
            }
            if (line.startsWith(FULL_NAME_LABEL)) {
                val rest = line.substring(FULL_NAME_LABEL.length)
                    .trim().trimStart('：', ':', ' ').trim()
                if (rest.isNotBlank() && isPlausibleMerchant(rest)) return cleanMerchant(rest)
            }
        }
        val idx = joined.indexOf(FULL_NAME_LABEL)
        if (idx >= 0) {
            var rest = joined.substring(idx + FULL_NAME_LABEL.length)
                .trimStart('：', ':', ' ')
            var cut = rest.length
            for (b in FULL_NAME_BOUNDARIES) {
                val bi = rest.indexOf(b)
                if (bi in 1 until cut) cut = bi
            }
            rest = rest.substring(0, cut).trim()
            if (rest.isNotBlank() && isPlausibleMerchant(rest)) return cleanMerchant(rest)
        }
        return null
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

    // ---------- 方式线索（v1.0.15） ----------

    /**
     * 按标签找值（与时间提取同构）：整行标签看下一行、同行
     * 标签取冒号后的剩余。值过一遍商户合理性检查（方式值
     * 与商户名同为短文本，标签/状态/金额样一律弃），再经
     * [RouteHint.normalize] 去尾号后缀。
     */
    private fun extractLabeledValue(lines: List<String>, labels: List<String>): String? {
        for (label in labels) {
            for (i in lines.indices) {
                val line = lines[i]
                if (line == label || line == "$label：" || line == "$label:") {
                    val next = lines.getOrNull(i + 1)
                    if (next != null && isPlausibleMerchant(next)) {
                        return RouteHint.normalize(next).ifBlank { null }
                    }
                    continue
                }
                if (line.startsWith(label)) {
                    val rest = line.substring(label.length)
                        .trim().trimStart('：', ':', ' ').trim()
                    if (rest.isNotBlank() && isPlausibleMerchant(rest)) {
                        return RouteHint.normalize(rest).ifBlank { null }
                    }
                }
            }
        }
        return null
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
