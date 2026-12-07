package io.github.yuxiximyxx.xiaoxingauto

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import io.github.yuxiximyxx.xiaoxingauto.R

/**
 * 入账后的提醒通知（小乐点名）：确认窗里点了记账、模块把
 * xxjz://api/create 发出去之后，立刻发一条提醒——标题
 * 「已记账 ¥X」，内容是分类 + 账户 + 商户，点它打开小星
 * 记账核对。
 *
 * v1.11.36 起走实况通道（小乐反馈「有记账通知但没有灵动
 * 胶囊，走的不是实况通知的路子」）：Android 16（API 36）
 * 起平台有正式的 Live Updates——通知声明
 * POST_PROMOTED_NOTIFICATIONS 权限、设 ongoing 并请求
 * promotion（promoted ongoing），系统把它提升到通知栏
 * 顶部/锁屏/状态栏胶囊位呈现；荣耀 MagicOS 的实况窗呈现
 * 也接这条平台通道。代码侧的做法（[showLive]）：
 * - 用框架 Notification.Builder 发：ongoing +
 *   setShortCriticalText（胶囊位短文案）+ 反射调
 *   setRequestPromotedOngoing(true)（该方法 API 36.1 才进
 *   SDK，compileSdk 36 桩里没有，设备是 API 37、运行时
 *   有；反射失败再靠 extras 里的同名请求位兜底）；
 * - 发出前把 canPostPromotedNotifications()（用户有没有
 *   给本应用开实况）与 hasPromotableCharacteristics()
 *   （通知本身够不够格）记进诊断日志，真机一看便知卡在哪；
 * - 实况形态只挂 [LIVE_DEMOTE_DELAY_MS]：到点把同一条通知
 *   以普通形态重发（去掉 ongoing/promotion），收进通知栏，
 *   再 [DEMOTED_TIMEOUT_MS] 后自动消失——短时展示后收进
 *   通知栏，不长期占着实况位。
 *
 * 如实边界：荣耀官方口径灵动胶囊（相机孔胶囊）主要支持
 * 预置功能，第三方应用没有公开的本地胶囊 API；本实现能
 * 做的是把通知按平台实况格式发全，**是否升上灵动胶囊/
 * 实况窗由 MagicOS 决定**，代码侧保证不了。API 36 以下
 * 没有平台实况通道，退回旧的普通高优先级通知（6 秒自消）。
 *
 * 另注意：Scheme 是单向唤起，小星没有回执，这条通知表示
 * 「已发出入账请求」，不表示小星已确认落账——若小星的
 * Scheme 开关没开或分类名对不上，仍需去小星里核对。
 *
 * 本类只许在魔方进程里调（ConfirmActivity 直调、ConfirmDialog
 * 经 XiaoxingConfigProvider 的 call("booked") 回路调）：通知
 * 权限与开关都是魔方自己的（v1.11.28 合入口径，权限自检看
 * 魔方自己的通知状态），拿宿主 context 发会挂在宿主名下。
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

    /**
     * 实况形态保持时长：到点降级为普通通知收进通知栏。
     * v1.0.16 由 6 秒延长到 60 秒（小乐真机实证：记账后实况
     * 通知确实发出了，但 6 秒就被自己降级收走，用户没赶上
     * 看到、以为没显示）：60 秒内保持实况形态，之后照旧降级。
     */
    private const val LIVE_DEMOTE_DELAY_MS = 60_000L

    /** 降级后在通知栏里再停留的时长，之后自动消失（与旧版 6 秒自消的节奏衔接）。 */
    private const val DEMOTED_TIMEOUT_MS = 4000L

    /** promotion 请求的 extras 键（Notification.EXTRA_REQUEST_PROMOTED_ONGOING 的字面量，API 36.1 常量、36 桩里没有）。 */
    private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 当前实况通知的代次：连记两笔时旧的降级计时作废，以最新一笔为准。 */
    @Volatile
    private var liveToken: Long = 0L

    fun show(
        context: Context,
        type: String,
        amountText: String,
        category: CategoryPair?,
        account: String,
        merchant: String,
        child: String? = null,
    ) {
        // 右侧金额口径（v1.0.15 小乐定）：只放带符号金额
        // （+1.01 / -2.09，两位小数、无 ¥、无其他文字）；
        // 符号按钱的方向——收入/借入/收款为 +，支出/借出/
        // 还款为 −，转账按付款侧呈现为 −。
        val signed = signedAmount(type, child, amountText)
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
                    "[notify] 入账提醒未发出：POST_NOTIFICATIONS 运行时权限未授予（$desc）" +
                        "——去模块设置页「通知权限」开启",
                )
                return
            }
            if (!nm.areNotificationsEnabled()) {
                LogStore.append(
                    context,
                    "[notify] 入账提醒未发出：模块的应用通知总开关未开启（$desc）" +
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
            // v1.0.9 分级口径：Scheme 只是把预填编辑页拉起来，
            // 落账要用户在小星里点保存——通知不许自称已记账。
            val subText = "已打开小星记账 · 待保存"

            val openIntent = context.packageManager
                .getLaunchIntentForPackage("com.cxincx.xxjz")
                ?: Intent().setClassName(
                    context, "io.github.yuxiximyxx.xiaoxingauto.MainActivity",
                )
            val pi = PendingIntent.getActivity(
                context, NOTIFICATION_ID, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            if (Build.VERSION.SDK_INT >= 36) {
                showLive(context, nm, type, signed, text, subText, pi, desc)
            } else {
                nm.notify(NOTIFICATION_ID, buildPlain(context, type, signed, text, subText, pi, TIMEOUT_MS))
                // v1.0.10：实际设置的字段值一并入日志——旧版
                // 只打内部标签，真机对不上胶囊构图时无从核对
                // 到底哪个字段设了什么。
                LogStore.append(
                    context,
                    "[notify] 入账提醒已发出（普通形态，系统版本无实况通道）：$desc；" +
                        "实际字段 title=「$type」 contentInfo=「$signed」 " +
                        "contentText=「$text」 subText=「$subText」",
                )
            }
        } catch (t: Throwable) {
            // 入账请求已经发出，提醒失败不打扰用户；但要留痕，
            // 别再像旧版一样静默到查无此事
            try {
                LogStore.append(context, "[notify] 入账提醒发出异常（$desc）：$t")
            } catch (ignored: Throwable) {
                // 日志也写不进去时只能算了
            }
        }
    }

    /**
     * 实况形态发出（API 36+）：promoted ongoing 请求 + 状态栏
     * 胶囊位短文案；[LIVE_DEMOTE_DELAY_MS] 后降级重发收进
     * 通知栏。promotion 给不给是系统说了算，这里只把格式
     * 发全、把系统的两个判定（应用级开关/通知资格）记进
     * 日志备查。
     */
    private fun showLive(
        context: Context,
        nm: NotificationManager,
        type: String,
        signed: String,
        text: String,
        subText: String,
        pi: PendingIntent,
        desc: String,
    ) {
        // 布局口径（v1.0.9 小乐定、v1.0.15 修订）：左边是
        // 类型、右边是金额——标题放类型（支出/收入/转账/
        // 借贷），右侧字段（contentInfo 与胶囊位短文案
        // shortCriticalText）只放带符号金额（+1.01 / -2.09）。
        val builder = Notification.Builder(context, CHANNEL_ID)
            // v1.0.11（小乐点名）：smallIcon 换 ¥ 字形——胶囊
            // 左侧图标位显示的就是这张图，旧的书本图标辨识度
            // 不够，换成人民币符号一眼知道是记账提醒。
            .setSmallIcon(R.drawable.ic_stat_yen)
            .setContentTitle(type)
            .setContentInfo(signed)
            .setContentText(text)
            .setSubText(subText)
            .setContentIntent(pi)
            .setCategory(Notification.CATEGORY_STATUS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShortCriticalText(signed)
        // setRequestPromotedOngoing 是 API 36.1 的方法，
        // compileSdk 36 桩里没有：反射调，调不到再靠下面的
        // extras 请求位（系统读 extras 里同名键等价处理）。
        try {
            Notification.Builder::class.java
                .getMethod("setRequestPromotedOngoing", Boolean::class.javaPrimitiveType)
                .invoke(builder, true)
        } catch (t: Throwable) {
            // 方法不存在（个别厂商裁剪）时静默，extras 兜底
        }
        builder.addExtras(Bundle().apply {
            putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
        })
        val n = builder.build()
        val promotable = try {
            n.hasPromotableCharacteristics()
        } catch (t: Throwable) {
            false
        }
        val canPost = try {
            nm.canPostPromotedNotifications()
        } catch (t: Throwable) {
            false
        }
        nm.notify(NOTIFICATION_ID, n)
        // v1.0.10：实际字段值全量入日志（小乐口径：左=类型、
        // 右=带符号金额——title 放类型、contentInfo 与胶囊
        // 短文案都只放带符号金额；胶囊最终构图由 MagicOS
        // 决定，真机对不上时靠这行日志核对字段没设错）。
        LogStore.append(
            context,
            "[notify] 入账实况提醒已发出：$desc；实际字段 title=「$type」 " +
                "contentInfo=「$signed」 shortCriticalText=「$signed」 " +
                "contentText=「$text」 subText=「$subText」；canPostPromoted=$canPost " +
                "promotable=$promotable（是否升上灵动胶囊/实况窗由 MagicOS 决定）",
        )
        val token = System.nanoTime()
        liveToken = token
        mainHandler.postDelayed({
            if (liveToken != token) return@postDelayed
            try {
                nm.notify(
                    NOTIFICATION_ID,
                    buildPlain(context, type, signed, text, subText, pi, DEMOTED_TIMEOUT_MS),
                )
                LogStore.append(
                    context,
                    "[notify] 实况通知已降级收进通知栏（实况停留 ${LIVE_DEMOTE_DELAY_MS / 1000} 秒）：$desc",
                )
            } catch (t: Throwable) {
                // 降级失败最多让实况多挂一会儿，用户可手动划掉，不打扰
            }
        }, LIVE_DEMOTE_DELAY_MS)
    }

    /** 带符号金额：收入/借入/收款为 +，其余（支出/借出/还款/转账）为 −。[amountText] 已是两位小数格式。 */
    private fun signedAmount(type: String, child: String?, amountText: String): String {
        val positive = when (type) {
            "收入" -> true
            "借贷" -> child == "借入" || child == "收款"
            else -> false
        }
        return (if (positive) "+" else "-") + amountText
    }

    /** 普通形态（旧版口径）：高优先级、[timeoutMs] 后自消，点开小星核对。右侧同样只放带符号金额。 */
    private fun buildPlain(
        context: Context,
        type: String,
        signed: String,
        text: String,
        subText: String,
        pi: PendingIntent,
        timeoutMs: Long,
    ): Notification {
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_yen)
            .setContentTitle(type)
            .setContentInfo(signed)
            .setContentText(text)
            .setSubText(subText)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setTimeoutAfter(timeoutMs)
            .build()
    }

    /**
     * 实况可用状态（设置页自检行用）：API 36+ 且系统允许本
     * 应用发 promoted 通知才算可用。canPostPromotedNotifications
     * 是 API 36 方法，低版本直接判不可用。
     */
    fun liveStatus(context: Context): LiveStatus {
        if (Build.VERSION.SDK_INT < 36) return LiveStatus.UNSUPPORTED
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
            as? NotificationManager ?: return LiveStatus.UNSUPPORTED
        val canPost = try {
            nm.canPostPromotedNotifications()
        } catch (t: Throwable) {
            false
        }
        return if (canPost) LiveStatus.READY else LiveStatus.DISABLED
    }

    enum class LiveStatus { UNSUPPORTED, DISABLED, READY }
}
