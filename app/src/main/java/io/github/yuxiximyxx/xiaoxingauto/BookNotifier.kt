package io.github.yuxiximyxx.xiaoxingauto

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

/**
 * 入账后的「实况通知」（小乐点名加）：确认窗里点了记账、模块把
 * xxjz://api/create 发出去之后，立刻发一条高优先级通知——
 * 标题「已记账 ¥X」，内容是分类 + 账户 + 商户，6 秒后自动
 * 消失（setTimeoutAfter），点它打开小星记账核对。
 *
 * 说明：这是通知层的实现（高优先级 + 超时自消），不是荣耀
 * 实况窗的原生胶囊 API；且 Scheme 是单向唤起，小星没有回执，
 * 这条通知表示「已发出入账请求」，不表示小星已确认落账——
 * 若小星的 Scheme 开关没开或分类名对不上，仍需去小星里核对。
 */
object BookNotifier {

    private const val CHANNEL_ID = "booked"
    private const val NOTIFICATION_ID = 8802
    private const val TIMEOUT_MS = 6000L

    fun show(
        context: Context,
        type: String,
        amountText: String,
        category: CategoryPair?,
        account: String,
        merchant: String,
    ) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID, "入账提醒", NotificationManager.IMPORTANCE_HIGH,
            ).apply { description = "经小星 Scheme 发出入账请求后的提醒" }
            nm.createNotificationChannel(channel)

            val parts = ArrayList<String>()
            if (category != null) parts.add("${category.parent}·${category.child}")
            if (account.isNotBlank()) parts.add(account)
            if (merchant.isNotBlank() && merchant != "未知商户") parts.add(merchant)
            val text = parts.joinToString(" · ")

            val openIntent = context.packageManager
                .getLaunchIntentForPackage("com.cxincx.xxjz")
                ?: Intent(context, MainActivity::class.java)
            val pi = PendingIntent.getActivity(
                context, NOTIFICATION_ID, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val n = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_book)
                .setContentTitle("已记账 ¥$amountText")
                .setContentText(text)
                .setSubText(if (type == "收入") "收入 · 已发送到小星记账" else "已发送到小星记账")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setTimeoutAfter(TIMEOUT_MS)
                .build()
            nm.notify(NOTIFICATION_ID, n)
        } catch (t: Throwable) {
            // 通知权限没给时静默：入账请求已经发出，不因提醒失败打扰用户
        }
    }
}
