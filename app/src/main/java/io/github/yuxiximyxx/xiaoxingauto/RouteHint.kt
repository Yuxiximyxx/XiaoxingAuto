package io.github.yuxiximyxx.xiaoxingauto

/**
 * 账单来源去向识别（v1.0.15，小乐点名）：通知与账单页两条
 * 通道解析付款/收款方式线索（如微信账单的「付款方式」、
 * 支付宝账单的付款方式字段：零钱、零钱通、余额、余额宝、
 * 花呗、建设银行储蓄卡（1234）等），归一化后与已同步账户名
 * 匹配，命中就给确认窗预选账户——支出预选出账账户、收入
 * 预选入账账户，转账两端线索齐时两端都预选。无线索或匹配
 * 不上时保持原默认账户行为，本类只出建议、不报错。
 *
 * 归一化：去掉卡号尾号的括号后缀（「建设银行储蓄卡（1234）」
 * →「建设银行储蓄卡」）与「尾号1234」尾巴；别名映射只一条
 * 表：零钱→微信钱包、余额→支付宝（账单上的叫法与小星账户
 * 名对不上的就这两处，其余与账户名直配）。
 *
 * 匹配顺序：别名目标与归一化原文先精确、后包含（账户名包
 * 含线索，或线索包含账户名），命中第一个即止；含糊命中
 * （如线索「工商银行」同时够着储蓄卡与信用卡）取清单顺序
 * 里靠前的一个，[route] 日志会把线索与命中都打出来备核。
 */
object RouteHint {

    /** 付款方式类标签（钱从哪出）：页面与通知文本共用。 */
    val OUT_LABELS = listOf("付款方式", "支付方式")

    /** 收款方式类标签（钱到哪去）：转账/收款账单上偶见。 */
    val IN_LABELS = listOf("收款方式", "到账方式", "入账方式")

    private val ALIASES = mapOf(
        "零钱" to "微信钱包",
        "余额" to "支付宝",
    )

    private val TAIL_PAREN = Regex("""[（(]\s*[^（）()]{0,16}\s*[)）]\s*$""")
    private val TAIL_NUMBER = Regex("""尾号\s*\d{2,6}\s*$""")

    /** 归一化一条线索原文：去尾号括号后缀与尾号字样，前后空白一并清掉。 */
    fun normalize(raw: String?): String {
        var s = raw?.trim().orEmpty()
        s = s.replace(TAIL_PAREN, "").trim()
        s = s.replace(TAIL_NUMBER, "").trim()
        return s
    }

    /**
     * 线索 → 账户名：先精确后包含，都对不上返回 null（调用
     * 方保持默认账户）。[accounts] 是已同步+手动的全部账户
     * 名（Config.accounts 摊平视图）。
     */
    fun matchAccount(clue: String?, accounts: List<String>): String? {
        val norm = normalize(clue)
        if (norm.length < 2) return null
        val candidates = listOfNotNull(ALIASES[norm], norm).distinct()
        for (cand in candidates) {
            accounts.firstOrNull { it == cand }?.let { return it }
        }
        for (cand in candidates) {
            accounts.firstOrNull { it.contains(cand) || cand.contains(it) }?.let { return it }
        }
        return null
    }

    /**
     * 从一段自由文本（通知正文）里按标签抠方式线索：认
     * 「付款方式：零钱」「支付方式 零钱通」这类标签+值同串
     * 的形态，值取到空白或常见标点为止。找不到返回 null。
     */
    fun clueIn(text: String, labels: List<String>): String? {
        if (text.isBlank()) return null
        for (label in labels) {
            val idx = text.indexOf(label)
            if (idx < 0) continue
            var rest = text.substring(idx + label.length)
                .trimStart('：', ':', ' ', '\t')
            // 值到第一个分隔符为止（空格/逗号/句号/分号/括号）
            val cut = rest.indexOfAny(charArrayOf(' ', '，', ',', '。', '；', ';', '（', '(', '\n'))
            if (cut >= 0) rest = rest.substring(0, cut)
            val value = normalize(rest)
            if (value.length >= 2) return value
        }
        return null
    }
}
