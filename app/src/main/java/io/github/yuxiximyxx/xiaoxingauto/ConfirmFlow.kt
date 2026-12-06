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

    fun buildSchemeUri(
        type: String,
        amount: Double,
        category: CategoryPair?,
        account: String,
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
        }
        if (remark.isNotBlank()) builder.appendQueryParameter("remark", remark)
        if (merchant.isNotBlank() && merchant != "未知商户") {
            builder.appendQueryParameter("shop", merchant)
        }
        return builder.build()
    }

    /** 拉起小星失败时给用户的统一提示（两个宿主共用）。 */
    const val SCHEME_FAIL_HINT =
        "拉起小星记账失败：请确认已安装小星记账，并在小星「设置 → 扩展功能」里开启 URL Scheme"
}
