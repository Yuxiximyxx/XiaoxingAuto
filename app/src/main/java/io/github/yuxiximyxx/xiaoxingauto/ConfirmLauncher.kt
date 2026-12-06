package io.github.yuxiximyxx.xiaoxingauto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import java.util.concurrent.ConcurrentHashMap

/**
 * 拉起确认窗的共享通道（hook 侧，微信/支付宝进程内）：通知
 * 通道（v1.0.0）与账单页通道（v1.0.1）识别成功后都经这里
 * 拉起 [ConfirmActivity]，并共用同一套进程内去重：
 *
 * - 通知通道：键 类型|金额|商户，120 秒内只弹一次（支付 App
 *   常把同一笔通知更新/重发多次）；
 * - 账单页通道：键 类型|金额|商户|账单时间，1 小时内只弹
 *   一次（同一账单页反复进出、多次扫描不叠窗）；已记账的
 *   24 小时抑制与取消后的 1 小时抑制由确认窗侧的
 *   [DedupStore] 落盘权威负责，这里只做进程内的第一道。
 *
 * 宿主在前台时直接 startActivity；不在前台走高优先级全屏
 * Intent 通知兜底（自带标记，hook 自己会跳过这条通知，防
 * 自触发）。
 */
object ConfirmLauncher {

    const val EXTRA_MARKER = "xa_marker"
    const val FALLBACK_TAG = "xa_auto"

    private const val MODULE_PKG = "io.github.yuxiximyxx.xiaoxingauto"
    private const val FALLBACK_CHANNEL = "xa_auto_book"
    private const val FALLBACK_ID = 8801
    private const val NOTIFY_DEDUP_MS = 120_000L
    private const val PAGE_DEDUP_MS = 3600_000L

    /** key → 过期时刻（毫秒）。 */
    private val recent = ConcurrentHashMap<String, Long>()

    /**
     * @return true 表示已处理（拉起或发兜底通知）；false 表示被
     * 进程内去重抑制。
     */
    fun launch(
        ctx: Context,
        source: String,
        type: String,
        amount: Double,
        merchant: String,
        timeMillis: Long,
        channel: String,
    ): Boolean {
        val now = System.currentTimeMillis()
        val window = if (channel == ConfirmActivity.CHANNEL_PAGE) PAGE_DEDUP_MS else NOTIFY_DEDUP_MS
        val key = if (channel == ConfirmActivity.CHANNEL_PAGE) {
            "$type|$amount|$merchant|$timeMillis"
        } else {
            "$type|$amount|$merchant"
        }
        val expiry = recent[key]
        if (expiry != null && now < expiry) return false
        recent[key] = now + window
        if (recent.size > 128) {
            recent.entries.removeAll { now >= it.value }
        }

        val intent = Intent().apply {
            component = ComponentName(MODULE_PKG, "$MODULE_PKG.ConfirmActivity")
            putExtra(ConfirmActivity.EXTRA_SOURCE, source)
            putExtra(ConfirmActivity.EXTRA_TYPE, type)
            putExtra(ConfirmActivity.EXTRA_AMOUNT, amount)
            putExtra(ConfirmActivity.EXTRA_MERCHANT, merchant)
            putExtra(ConfirmActivity.EXTRA_TIME, timeMillis)
            putExtra(ConfirmActivity.EXTRA_CHANNEL, channel)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        if (isHostForeground(ctx)) {
            try {
                ctx.startActivity(intent)
                DiagLog.log(ctx, "launch", "已拉起确认窗：$key（$channel）")
                return true
            } catch (t: Throwable) {
                DiagLog.log(ctx, "launch", "直接拉起确认窗失败，转全屏通知兜底: $t")
            }
        }
        postFallbackNotification(ctx, intent, type, amount, merchant)
        return true
    }

    /** 宿主不在前台时：发一条高优先级通知，全屏 Intent 兜底拉起确认窗，点通知也能进。 */
    private fun postFallbackNotification(
        ctx: Context,
        intent: Intent,
        type: String,
        amount: Double,
        merchant: String,
    ) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager ?: return
            val channel = NotificationChannel(
                FALLBACK_CHANNEL, "自动记账识别", NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "识别到支付后提醒记账"
            }
            nm.createNotificationChannel(channel)
            val pi = PendingIntent.getActivity(
                ctx,
                (amount * 100).toInt() + merchant.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val marker = Bundle().apply { putBoolean(EXTRA_MARKER, true) }
            val n = Notification.Builder(ctx, FALLBACK_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("识别到一笔$type")
                .setContentText("¥${formatAmount(amount)} · $merchant — 点此记账")
                .setContentIntent(pi)
                .setFullScreenIntent(pi, true)
                .setCategory(Notification.CATEGORY_CALL)
                .setAutoCancel(true)
                .setExtras(marker)
                .build()
            nm.notify(FALLBACK_TAG, FALLBACK_ID, n)
            DiagLog.log(ctx, "launch", "已发全屏兜底通知：$amount $merchant")
        } catch (t: Throwable) {
            DiagLog.log(ctx, "launch", "全屏兜底通知失败: $t")
        }
    }

    private fun isHostForeground(ctx: Context): Boolean {
        return try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE)
                as? android.app.ActivityManager ?: return true
            val procs = am.runningAppProcesses ?: return true
            val me = procs.firstOrNull { it.pid == android.os.Process.myPid() } ?: return true
            me.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
        } catch (t: Throwable) {
            true
        }
    }

    private fun formatAmount(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString()
        else String.format(java.util.Locale.US, "%.2f", v)
}
