package io.github.yuxiximyxx.xiaoxingauto

import android.net.Uri
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 确认窗提交环节的纯逻辑（模块进程的 [ConfirmActivity] 与宿主
 * 进程的 [ConfirmDialog] 共用）：把选好的字段组装成小星官方
 * xxjz://api/create 的 URI。账单页通道传账单上的交易时间，
 * 通知通道传触发时刻——调用方给什么时间就用什么，口径一致。
 *
 * 真正的落账副作用（去重标记、商户记忆、入账通知）按进程
 * 分开：ConfirmActivity 在本进程直调 DedupStore/ConfigStore/
 * BookNotifier；ConfirmDialog 在宿主进程，经
 * [RemoteConfirmStore] 回模块进程执行，不在这里。
 */
object ConfirmFlow {

    fun formatAmount(v: Double): String = String.format(Locale.US, "%.2f", v)

    /**
     * 组 Scheme URI。四种类型的参数形态（小星官方文档口径）：
     * - 支出/收入：parent 大类 + child 小类（[category]）；
     * - 转账：只有 child 小类（如「账户互转」「信用还款」），
     *   [account] 是转出账户、[account2] 是转入账户；
     * - 借贷：只有 child 方向小类（借入/借出/还款/收款），
     *   账户语义随方向——借入/收款是 account=借贷对象、
     *   account2=我的账户；借出/还款反之。方向到账户的映射
     *   由确认窗在提交时算好，这里只负责拼参数。
     * shop（商户名）只对支出/收入传：转账/借贷里对方已经
     * 落在账户参数里，再传 shop 会在小星那边记错位置。
     */
    fun buildSchemeUri(
        type: String,
        amount: Double,
        category: CategoryPair?,
        child: String?,
        account: String,
        account2: String?,
        remark: String,
        merchant: String,
        billTime: Long,
    ): Uri {
        val builder = Uri.Builder()
            .scheme("xxjz")
            .authority("api")
            .appendPath("create")
            .appendQueryParameter("type", type)
            .appendQueryParameter("amount", formatAmount(amount))
            .appendQueryParameter("account", account)
            .appendQueryParameter(
                "time",
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(billTime)),
            )
        if (category != null) {
            builder.appendQueryParameter("parent", category.parent)
            builder.appendQueryParameter("child", category.child)
        } else if (!child.isNullOrBlank()) {
            builder.appendQueryParameter("child", child)
        }
        if (!account2.isNullOrBlank()) {
            builder.appendQueryParameter("account2", account2)
        }
        if (remark.isNotBlank()) builder.appendQueryParameter("remark", remark)
        if (category != null && merchant.isNotBlank() && merchant != "未知商户") {
            builder.appendQueryParameter("shop", merchant)
        }
        return builder.build()
    }

    /** 拉起小星失败时给用户的统一提示（两个宿主共用）。 */
    const val SCHEME_FAIL_HINT =
        "拉起小星记账失败：请确认已安装小星记账，并在小星「设置 → 扩展功能」里开启 URL Scheme"
}
