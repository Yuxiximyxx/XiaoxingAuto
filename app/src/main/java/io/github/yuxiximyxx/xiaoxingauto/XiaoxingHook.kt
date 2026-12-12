package io.github.yuxiximyxx.xiaoxingauto

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * 抓账侧 hook（传统 Xposed API）：由模块入口 [HookEntry]
 * 按宿主包名分发，只进微信与支付宝的主进程，两条识别通道：
 * - 通知通道：hook NotificationManager.notify /
 *   notifyAsUser，过滤支付类通知，解析金额/商户；
 * - 账单页通道：[PageCapture] 在进程内看 Activity 页面，
 *   打开支付成功页/账单详情页时遍历 View 树识别（看账单
 *   页不发通知，通知通道抓不到）。
 *
 * 两条通道命中后都经 [ConfirmLauncher] 拉起确认窗，去重
 * 共用同一套。抓账不 hook 小星记账（入账走官方 Scheme 已
 * 够用）；v1.11.39 起小星进程另有只读账户同步
 * [XiaoxingAccountSync]，只读它的账户清单、不写入，与本
 * 类的抓账通道互不相干。配置走 [ConfigStore] 的进程内
 * 缓存 + 后台异步刷新（数据源是魔方镜像偏好、经
 * [XiaoxingConfigProvider] 直供），回调里不做同步跨进程
 * 调用。
 *
 * v1.11.36 加第三条触发路径：控制中心「账单识别」磁贴的
 * 主动触发广播（[registerManualScanReceiver]）——用户在账单
 * 页点磁贴，信号经广播进到正处在前台的那个宿主进程，对
 * 当前页立刻跑一次账单页捕获（走 [PageCapture] 的手动入口，
 * 去重与自动识别共用）。
 */
object XiaoxingHook {

    fun install(lpparam: XC_LoadPackage.LoadPackageParam) {
        val source = when (lpparam.packageName) {
            "com.tencent.mm" -> Config.SOURCE_WECHAT
            "com.eg.android.AlipayGphone" -> Config.SOURCE_ALIPAY
            else -> return
        }
        // 主进程全装；微信 appbrand 子进程只装账单页识别
        // （v1.0.18，小乐拍板走第二条路）：扫码付给商户后
        // 的交易详情页是商户小程序，跑在 :appbrand* 进程，
        // 主进程的扫描与磁贴都够不着。其余子进程（:push
        // 等）仍不装，徒增开销与重复触发。
        val appbrand = source == Config.SOURCE_WECHAT &&
            lpparam.processName.startsWith("com.tencent.mm:appbrand")
        if (lpparam.processName != lpparam.packageName && !appbrand) return
        installInternal(source, appbrand)
    }

    private fun installInternal(source: String, appbrand: Boolean = false) {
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
                            PageCapture.install(app, source, appbrand)
                            registerManualScanReceiver(app, source)
                        }
                    }
                },
            )
        } catch (t: Throwable) {
            log("attach hook 失败: $t")
        }

        // appbrand 子进程不发支付通知，只做账单页识别。
        if (appbrand) {
            log("已装载（$source·appbrand），仅账单页识别")
            return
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
            payMethod = parsed.payMethod,
        )
    }

    // ---------- 控制中心磁贴主动触发（v1.11.36） ----------

    @Volatile
    private var manualReceiverRegistered = false

    /**
     * 注册磁贴主动触发的广播接收器（进程内只注册一次）。
     * 守门：接收器带模块的签名权限（[ConfigStore.PERMISSION_CONFIG]），
     * 只有同签名的模块进程（磁贴）发的广播才投得进来，别的
     * 应用伪造不了。回调固定在主线程跑（捕获与弹 Toast 都要
     * 主线程）。
     *
     * 收到后的分工：本宿主不是前台（[HostForeground] 没有
     * resumed 的 Activity）就保持沉默——另一个宿主会处理，
     * 两个都不在前台时磁贴自己补兜底提示。是前台才先经
     * Provider 回一声应答（[sendManualAck]，异步发后不管），
     * 再查开关：没开就用 Toast 把原因说清；都开了才对当前
     * 页跑一次手动捕获。
     */
    private fun registerManualScanReceiver(app: Application, source: String) {
        if (manualReceiverRegistered) return
        manualReceiverRegistered = true
        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    try {
                        handleManualScan(app, source)
                    } catch (t: Throwable) {
                        log("手动识别处理异常: $t")
                    }
                }
            }
            val filter = IntentFilter(ConfigStore.ACTION_MANUAL_SCAN)
            app.registerReceiver(
                receiver,
                filter,
                ConfigStore.PERMISSION_CONFIG,
                Handler(Looper.getMainLooper()),
                Context.RECEIVER_EXPORTED,
            )
            log("手动识别接收器已注册（$source）")
        } catch (t: Throwable) {
            // 注册不上只是磁贴触发用不了，自动识别不受影响
            log("手动识别接收器注册失败（$source）: $t")
        }
    }

    private fun handleManualScan(app: Application, source: String) {
        val activity = HostForeground.current() ?: return
        sendManualAck(app, source)
        val config = ConfigStore.fetchCached(app)
        when {
            !config.enabled -> toast(activity, "小星自动记账未开启")
            source == Config.SOURCE_WECHAT && !config.wechatEnabled ->
                toast(activity, "微信识别未开启")
            source == Config.SOURCE_ALIPAY && !config.alipayEnabled ->
                toast(activity, "支付宝识别未开启")
            !config.billPageEnabled -> toast(activity, "账单页识别未开启")
            else -> PageCapture.triggerManualScan(activity, source)
        }
    }

    /** 应答回模块进程（异步、发后不管）：磁贴据此不补兜底提示。 */
    private fun sendManualAck(app: Application, source: String) {
        Thread {
            try {
                val uri = android.net.Uri.parse("content://${ConfigStore.PROVIDER_AUTHORITY}")
                app.contentResolver.call(uri, ConfigStore.PROVIDER_METHOD_MANUAL_ACK, source, null)
            } catch (t: Throwable) {
                // 应答发不出去最多让磁贴多补一条兜底 Toast，不影响识别本身
            }
        }.apply { isDaemon = true; name = "xa-manual-ack" }.start()
    }

    private fun toast(activity: android.app.Activity, msg: String) {
        try {
            Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            // 宿主窗口状态异常时 Toast 可能发不出去，静默
        }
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

/**
 * 模块入口（assets/xposed_init 指向本类）：按包名分发——
 * 微信/支付宝走抓账（[XiaoxingHook]），小星记账走只读账户
 * 同步与落账回查（[XiaoxingAccountSync]，v1.0.9 起独立版
 * 作用域含小星；只读不写）。其余包一概不装。
 */
class HookEntry : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        when (lpparam.packageName) {
            "com.tencent.mm", "com.eg.android.AlipayGphone" -> XiaoxingHook.install(lpparam)
            "com.cxincx.xxjz" -> XiaoxingAccountSync.install(lpparam)
        }
    }
}
