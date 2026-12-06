package io.github.yuxiximyxx.xiaoxingauto

/** 解析出的一笔支付：[type] 是小星的账目类型（支出/收入）。 */
data class ParsedPayment(
    val type: String,
    val amount: Double,
    val merchant: String,
    /**
     * 付款/收款方式线索（v1.0.15）：通知正文里带「付款方式/
     * 支付方式/收款方式」标签时抠出的值（如「零钱」「花呗」），
     * 供确认窗按 [RouteHint] 预选账户；没有为 null。
     */
    val payMethod: String? = null,
)

/**
 * 支付通知识别（v1.0.0 的规则基线，真机待验后按实际通知文案修）：
 *
 * 命中条件 = 命中强触发词 + 能抠出金额，且不命中排除词。
 * - 支出强触发：支付成功 / 付款成功 / 已支付 / 支付完成 / 成功付款 /
 *   已付款 / 付款完成 / 消费成功 / 交易成功
 * - 收入强触发：收款成功 / 已收款 / 收款到账 / 成功收款 / 入账
 * - 排除：验证码 / 登录 / 退款 / 红包 / 待付款 / 未付款 / 付款失败 /
 *   支付失败（退款与红包刻意不自动记，避免和正账重复或记错方向）
 *
 * 金额按 ¥/￥ 前缀、元 后缀、「金额/实付/付款/支付 + 数字」三组
 * 正则依次尝试；商户按「向X付款」「在X消费/付款」「收款方：X」
 * 等句式提取，提不到就用通知标题（标题是通用词时记未知商户）。
 */
object PayParser {

    private val EXPENSE_TRIGGERS = listOf(
        "支付成功", "付款成功", "已支付", "支付完成", "成功付款",
        "已付款", "付款完成", "消费成功", "交易成功",
    )
    private val INCOME_TRIGGERS = listOf(
        "收款成功", "已收款", "收款到账", "成功收款", "入账",
    )
    private val EXCLUDES = listOf(
        "验证码", "登录", "退款", "红包",
        "待付款", "未付款", "付款失败", "支付失败",
    )
    private val GENERIC_TITLES = setOf(
        "微信支付", "微信", "支付宝", "支付宝通知", "支付成功",
        "付款成功", "交易提醒", "支付提醒", "账户变动", "通知",
    )

    private val AMOUNT_PATTERNS = listOf(
        Regex("""[¥￥]\s*(\d[\d,]*\.?\d*)"""),
        Regex("""(\d[\d,]*\.?\d*)\s*元"""),
        Regex("""(?:金额|实付|付款|支付)[^0-9]{0,6}(\d[\d,]*\.?\d*)"""),
    )

    private val MERCHANT_PATTERNS = listOf(
        Regex("""向(.{1,32}?)(?:付款|支付|转账)"""),
        Regex("""已在(.{1,32}?)(?:成功付款|付款|消费)"""),
        Regex("""在(.{1,32}?)(?:消费|成功付款|付款成功|支付成功)"""),
        Regex("""(?:收款方|商户|付款给|支付给|卖家)[:：\s]*(.{1,32})"""),
    )
    private val INCOME_MERCHANT_PATTERNS = listOf(
        Regex("""(.{1,32}?)向你付款"""),
        Regex("""(.{1,32}?)(?:转账|付款)"""),
        Regex("""(?:付款方|来自)[:：\s]*(.{1,32})"""),
    )

    fun parse(title: String, text: String, bigText: String): ParsedPayment? {
        val titleT = title.trim()
        val body = listOf(text, bigText).filter { it.isNotBlank() }
            .joinToString(" ").trim()
        val hay = "$titleT $body"
        if (hay.isBlank()) return null
        if (EXCLUDES.any { hay.contains(it) }) return null

        val income = INCOME_TRIGGERS.any { hay.contains(it) } &&
            !EXPENSE_TRIGGERS.any { hay.contains(it) }
        val expense = EXPENSE_TRIGGERS.any { hay.contains(it) }
        if (!income && !expense) return null

        val amount = extractAmount(hay) ?: return null
        val merchant = extractMerchant(if (income) INCOME_MERCHANT_PATTERNS else MERCHANT_PATTERNS, body)
            ?: extractMerchant(if (income) INCOME_MERCHANT_PATTERNS else MERCHANT_PATTERNS, hay)
            ?: if (titleT.isNotBlank() && titleT !in GENERIC_TITLES) titleT else "未知商户"
        // 来源去向线索（v1.0.15）：通知正文里偶带方式标签，
        // 抠到就随单带走，确认窗据此预选账户（见 RouteHint）
        val payMethod = RouteHint.clueIn(hay, RouteHint.OUT_LABELS)
            ?: RouteHint.clueIn(hay, RouteHint.IN_LABELS)
        return ParsedPayment(
            type = if (income) "收入" else "支出",
            amount = amount,
            merchant = merchant,
            payMethod = payMethod,
        )
    }

    /** 供账单页解析器复用：在任意文本里按通知同一套正则抠金额。 */
    fun amountIn(text: String): Double? = extractAmount(text)

    /** 供账单页解析器复用：在任意文本里按句式正则抠商户/对方。 */
    fun merchantIn(text: String, income: Boolean): String? {
        val patterns = if (income) INCOME_MERCHANT_PATTERNS else MERCHANT_PATTERNS
        return extractMerchant(patterns, text)
    }

    private fun extractAmount(hay: String): Double? {
        for (p in AMOUNT_PATTERNS) {
            val m = p.find(hay) ?: continue
            val v = m.groupValues[1].replace(",", "").toDoubleOrNull() ?: continue
            if (v > 0.0 && v <= 1_000_000.0) return v
        }
        return null
    }

    private fun extractMerchant(patterns: List<Regex>, text: String): String? {
        if (text.isBlank()) return null
        for (p in patterns) {
            val m = p.find(text) ?: continue
            val cleaned = cleanMerchant(m.groupValues[1])
            if (cleaned.isNotBlank() && cleaned !in GENERIC_TITLES) return cleaned
        }
        return null
    }

    private fun cleanMerchant(raw: String): String {
        var s = raw.trim()
        // 句式正则可能把标点和后半句带进来，在第一个分隔符处截断
        val cut = s.indexOfAny(charArrayOf('，', ',', '。', '；', ';', '：', ':', '（', '(', '\n'))
        if (cut > 0) s = s.substring(0, cut)
        s = s.trim().trim('"', '\'', '“', '”', ' ')
        if (s.length > 24) s = s.substring(0, 24)
        return s
    }
}
