package io.github.yuxiximyxx.xiaoxingauto

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.concurrent.ConcurrentHashMap

/**
 * 抓账侧 hook（传统 Xposed API）：只进微信与支付宝的主进程，
 * hook NotificationManager.notify / notifyAsUser，过滤出支付类
 * 通知，解析金额/商户后拉起模块的确认窗。
 *
 * 不 hook 小星记账（它有百度加固，且官方 Scheme 已够用）。
 * 配置走 [ConfigStore] 的进程内缓存 + 后台异步刷新，通知回调
 * 里不做同步跨进程调用。
 */
class XiaoxingHook : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val source = when (lpparam.packageName) {
            "com.tencent.mm" -> Config.SOURCE_WECHAT
            "com.eg.android.AlipayGphone" -> Config.SOURCE_ALIPAY
            else -> return
        }
        // 只在主进程装：微信/支付宝的支付通知都从主进程发出，
        // 子进程（:push 等）装了只会徒增开销与重复触发风险。
        if (lpparam.processName != lpparam.packageName) return
        install(lpparam, source)
    }

    private fun install(lpparam: XC_LoadPackage.LoadPackageParam, source: String) {
        // 进程起来先异步把配置缓存热上
        try {
            XposedHelpers.findAndHookMethod(
                Application::class.java, "attach", Context::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val ctx = param.args[0] as? Context ?: return
                        ConfigStore.refreshAsync(ctx)
                    }
                },
            )
        } catch (t: Throwable) {
            log("attach hook 失败: $t")
        }

        val hook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    handleNotify(param, source)
                } catch (t: Throwable) {
                    log("notify 处理异常: $t")
                }
            }
        }
        var hooked = 0
        for (name in listOf("notify", "notifyAsUser")) {
            try {
                val methods = XposedBridge.hookAllMethods(NotificationManager::class.java, name, hook)
                hooked += methods.size
            } catch (t: Throwable) {
                log("hook $name 失败: $t")
            }
        }
        log("已装载（$source），notify 变体命中 $hooked 个")
    }

    private fun handleNotify(param: XC_MethodHook.MethodHookParam, source: String) {
        val args = param.args ?: return
        val notification = args.firstOrNull { it is Notification } as? Notification ?: return
        val tag = args.firstOrNull { it is String } as? String
        if (tag != null && tag.startsWith(FALLBACK_TAG)) return
        val extras = notification.extras ?: return
        if (extras.getBoolean(EXTRA_MARKER, false)) return

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
        val parsed = PayParser.parse(title, text, listOf(bigText, subText).joinToString(" ")) ?: return

        val nm = param.thisObject as? NotificationManager ?: return
        val ctx = managerContext(nm) ?: return
        val config = ConfigStore.fetchCached(ctx)
        if (!config.enabled) return
        if (source == Config.SOURCE_WECHAT && !config.wechatEnabled) return
        if (source == Config.SOURCE_ALIPAY && !config.alipayEnabled) return

        // 进程内去重：同类型+金额+商户，2 分钟内只弹一次
        // （支付 App 常把同一笔通知更新/重发多次）。确认窗侧
        // 还有一份落盘去重兜底进程重启的情形。
        val key = "${parsed.type}|${parsed.amount}|${parsed.merchant}"
        val now = System.currentTimeMillis()
        val last = recent[key]
        if (last != null && now - last < DEDUP_WINDOW_MS) return
        recent[key] = now
        if (recent.size > 64) {
            recent.entries.removeAll { now - it.value >= DEDUP_WINDOW_MS }
        }

        val intent = Intent().apply {
            component = ComponentName(MODULE_PKG, "$MODULE_PKG.ConfirmActivity")
            putExtra(ConfirmActivity.EXTRA_SOURCE, source)
            putExtra(ConfirmActivity.EXTRA_TYPE, parsed.type)
            putExtra(ConfirmActivity.EXTRA_AMOUNT, parsed.amount)
            putExtra(ConfirmActivity.EXTRA_MERCHANT, parsed.merchant)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        if (isHostForeground(ctx)) {
            try {
                ctx.startActivity(intent)
                log("已拉起确认窗：$key")
                return
            } catch (t: Throwable) {
                log("直接拉起确认窗失败，转全屏通知兜底: $t")
            }
        }
        postFallbackNotification(nm, ctx, intent, parsed)
    }

    /** 宿主不在前台时：发一条高优先级通知，全屏 Intent 兜底拉起确认窗，点通知也能进。 */
    private fun postFallbackNotification(
        nm: NotificationManager,
        ctx: Context,
        intent: Intent,
        parsed: ParsedPayment,
    ) {
        try {
            val channel = NotificationChannel(
                FALLBACK_CHANNEL, "自动记账识别", NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "识别到支付后提醒记账"
            }
            nm.createNotificationChannel(channel)
            val pi = PendingIntent.getActivity(
                ctx,
                (parsed.amount * 100).toInt() + parsed.merchant.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val marker = Bundle().apply { putBoolean(EXTRA_MARKER, true) }
            val n = Notification.Builder(ctx, FALLBACK_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("识别到一笔${parsed.type}")
                .setContentText("¥${formatAmount(parsed.amount)} · ${parsed.merchant} — 点此记账")
                .setContentIntent(pi)
                .setFullScreenIntent(pi, true)
                .setCategory(Notification.CATEGORY_CALL)
                .setAutoCancel(true)
                .setExtras(marker)
                .build()
            nm.notify(FALLBACK_TAG, FALLBACK_ID, n)
            log("已发全屏兜底通知：${parsed.amount} ${parsed.merchant}")
        } catch (t: Throwable) {
            log("全屏兜底通知失败: $t")
        }
    }

    private fun managerContext(nm: NotificationManager): Context? {
        return try {
            XposedHelpers.getObjectField(nm, "mContext") as? Context
        } catch (t: Throwable) {
            null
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

    private fun log(msg: String) {
        XposedBridge.log("XiaoxingAuto: $msg")
    }

    companion object {
        private const val MODULE_PKG = "io.github.yuxiximyxx.xiaoxingauto"
        private const val EXTRA_MARKER = "xa_marker"
        private const val FALLBACK_TAG = "xa_auto"
        private const val FALLBACK_CHANNEL = "xa_auto_book"
        private const val FALLBACK_ID = 8801
        private const val DEDUP_WINDOW_MS = 120_000L
        private val recent = ConcurrentHashMap<String, Long>()
    }
}
