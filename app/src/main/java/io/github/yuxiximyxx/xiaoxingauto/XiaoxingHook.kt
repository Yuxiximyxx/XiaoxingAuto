package io.github.yuxiximyxx.xiaoxingauto

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * 抓账侧 hook（传统 Xposed API）：只进微信与支付宝的主进程，
 * 两条识别通道：
 * - 通知通道（v1.0.0）：hook NotificationManager.notify /
 *   notifyAsUser，过滤支付类通知，解析金额/商户；
 * - 账单页通道（v1.0.1）：[PageCapture] 在进程内看 Activity
 *   页面，打开支付成功页/账单详情页时遍历 View 树识别
 *   （看账单页不发通知，通知通道抓不到）。
 *
 * 两条通道命中后都经 [ConfirmLauncher] 拉起确认窗，去重
 * 共用同一套。不 hook 小星记账（它有百度加固，且官方
 * Scheme 已够用）。配置走 [ConfigStore] 的进程内缓存 +
 * 后台异步刷新，回调里不做同步跨进程调用。
 */
class XiaoxingHook : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val source = when (lpparam.packageName) {
            "com.tencent.mm" -> Config.SOURCE_WECHAT
            "com.eg.android.AlipayGphone" -> Config.SOURCE_ALIPAY
            else -> return
        }
        // 只在主进程装：微信/支付宝的支付通知与账单页都在主
        // 进程，子进程（:push 等）装了只会徒增开销与重复触发。
        if (lpparam.processName != lpparam.packageName) return
        install(lpparam, source)
    }

    private fun install(lpparam: XC_LoadPackage.LoadPackageParam, source: String) {
        // 进程起来先异步把配置缓存热上，并装账单页识别
        try {
            XposedHelpers.findAndHookMethod(
                Application::class.java, "attach", Context::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val ctx = param.args[0] as? Context ?: return
                        ConfigStore.refreshAsync(ctx)
                        (param.thisObject as? Application)?.let { app ->
                            HostForeground.install(app)
                            PageCapture.install(app, source)
                        }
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
        if (tag != null && tag.startsWith(ConfirmLauncher.FALLBACK_TAG)) return
        val extras = notification.extras ?: return
        if (extras.getBoolean(ConfirmLauncher.EXTRA_MARKER, false)) return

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

        DiagLog.log(
            ctx, "notify-hit",
            "${parsed.type} ¥${parsed.amount} 商户=${parsed.merchant}（$title / $text）",
        )
        ConfirmLauncher.launch(
            ctx = ctx,
            source = source,
            type = parsed.type,
            amount = parsed.amount,
            merchant = parsed.merchant,
            timeMillis = System.currentTimeMillis(),
            channel = ConfirmActivity.CHANNEL_NOTIFY,
            activity = HostForeground.current(),
        )
    }

    private fun managerContext(nm: NotificationManager): Context? {
        return try {
            XposedHelpers.getObjectField(nm, "mContext") as? Context
        } catch (t: Throwable) {
            null
        }
    }

    private fun log(msg: String) {
        XposedBridge.log("XiaoxingAuto: $msg")
    }
}
