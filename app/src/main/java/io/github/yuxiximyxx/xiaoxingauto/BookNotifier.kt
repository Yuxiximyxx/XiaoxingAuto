package io.github.yuxiximyxx.xiaoxingauto

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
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
 *
 * 本类只许在模块进程里调（ConfirmActivity 直调、ConfirmDialog
 * 经 ConfigProvider 的 call("booked") 回路调）：通知权限与
 * 开关都是模块自己的，拿宿主 context 发会挂在宿主名下。
 *
 * v1.0.8 加发前自检（小乐反馈「实况通知没有」，日志证明入账
 * 路径跑了、通知按设计发了但没看到——大概率是权限没开而旧
 * 实现静默吞掉）：POST_NOTIFICATIONS 运行时权限与应用通知
 * 总开关逐项查，哪项没开就往诊断日志写明是哪项，设置页的
 * 通知状态也能对上。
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
        val desc = "$type ¥$amountText $merchant"
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                LogStore.append(
                    context,
                    "[notify] 已记账通知未发出：POST_NOTIFICATIONS 运行时权限未授予（$desc）" +
                        "——去模块设置页「通知权限」开启",
                )
                return
            }
            if (!nm.areNotificationsEnabled()) {
                LogStore.append(
                    context,
                    "[notify] 已记账通知未发出：模块的应用通知总开关未开启（$desc）" +
                        "——去系统设置给小星自动记账开通知",
                )
                return
            }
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
            LogStore.append(context, "[notify] 已记账通知已发出：$desc")
        } catch (t: Throwable) {
            // 入账请求已经发出，提醒失败不打扰用户；但要留痕，
            // 别再像旧版一样静默到查无此事
            try {
                LogStore.append(context, "[notify] 已记账通知发出异常（$desc）：$t")
            } catch (ignored: Throwable) {
                // 日志也写不进去时只能算了
            }
        }
    }
}
