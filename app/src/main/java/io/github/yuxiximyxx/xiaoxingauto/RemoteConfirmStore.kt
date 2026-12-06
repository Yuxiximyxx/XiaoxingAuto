package io.github.yuxiximyxx.xiaoxingauto

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper

/**
 * hook 侧（微信/支付宝进程）确认窗的跨进程回路：v1.0.8 起确认
 * 窗改在宿主进程内 Dialog 直弹，但落盘去重（[DedupStore]）、
 * 商户记忆（[ConfigStore] 镜像）、入账通知（[BookNotifier]）
 * 都是模块进程内的东西——DedupStore 拿宿主 context 直调会
 * 读写到宿主自己的 SharedPreferences，通知拿宿主 context 发
 * 会挂在宿主名下。所以这三件事一律经 [XiaoxingConfigProvider] 的
 * call 回模块进程执行，本类是客户端。
 *
 * 全部调用都在守护线程里异步做（与 [DiagLog] 同范式）：去重
 * 预检的结果经主线程 Handler 回调；其余都是发后不管。调用
 * 失败一律静默/放行——回路坏掉不能影响支付 App，更不能卡
 * 它的主线程；进程内去重（[ConfirmLauncher]）与账单页状态位
 * 仍在，防叠窗不依赖这条回路。
 */
object RemoteConfirmStore {

    private val mainHandler = Handler(Looper.getMainLooper())

    private fun providerUri(): Uri = Uri.parse("content://${ConfigStore.PROVIDER_AUTHORITY}")

    private fun billExtras(
        type: String,
        amount: Double,
        merchant: String,
        billTime: Long,
        pageChannel: Boolean,
    ): Bundle = Bundle().apply {
        putString(ConfigStore.KEY_TYPE, type)
        putDouble(ConfigStore.KEY_AMOUNT, amount)
        putString(ConfigStore.KEY_MERCHANT, merchant)
        putLong(ConfigStore.KEY_BILL_TIME, billTime)
        putBoolean(ConfigStore.KEY_PAGE_CHANNEL, pageChannel)
    }

    /**
     * 权威去重预检：回调在主线程执行，参数是抑制原因
     * （null = 放行）。Provider 达不到时按放行处理并记一条
     * 诊断——宁可多弹一次，也不能因为模块进程没起来就把
     * 账漏记了。
     */
    fun checkSuppress(
        context: Context,
        type: String,
        amount: Double,
        merchant: String,
        billTime: Long,
        pageChannel: Boolean,
        onResult: (String?) -> Unit,
    ) {
        val appCtx = context.applicationContext ?: context
        Thread {
            var reason: String? = null
            try {
                val out = appCtx.contentResolver.call(
                    providerUri(),
                    ConfigStore.PROVIDER_METHOD_DEDUP_CHECK,
                    null,
                    billExtras(type, amount, merchant, billTime, pageChannel),
                )
                @Suppress("DEPRECATION")
                reason = out?.getString(ConfigStore.PROVIDER_EXTRA_SUPPRESS)
            } catch (t: Throwable) {
                DiagLog.log(appCtx, "confirm", "去重预检回路失败，按放行处理: $t")
            }
            mainHandler.post { onResult(reason) }
        }.apply { isDaemon = true; name = "xa-dedup-check" }.start()
    }

    /** 去重状态标记（shown/booked/cancelled），发后不管。 */
    fun mark(
        context: Context,
        state: String,
        type: String,
        amount: Double,
        merchant: String,
        billTime: Long,
        pageChannel: Boolean = false,
    ) {
        val appCtx = context.applicationContext ?: context
        Thread {
            try {
                appCtx.contentResolver.call(
                    providerUri(),
                    ConfigStore.PROVIDER_METHOD_DEDUP_MARK,
                    state,
                    billExtras(type, amount, merchant, billTime, pageChannel),
                )
            } catch (t: Throwable) {
                // 静默：去重失效一轮也比打扰支付 App 强
            }
        }.apply { isDaemon = true; name = "xa-dedup-mark" }.start()
    }

    /** 商户→分类记忆回写（下标是支出 categories 列表内的），发后不管；写完顺手刷新本进程配置缓存。 */
    fun saveMerchant(context: Context, merchant: String, categoryIndex: Int) {
        val appCtx = context.applicationContext ?: context
        Thread {
            try {
                val extras = Bundle().apply {
                    putString(ConfigStore.KEY_MERCHANT, merchant)
                    putInt(ConfigStore.KEY_INDEX, categoryIndex)
                }
                appCtx.contentResolver.call(
                    providerUri(), ConfigStore.PROVIDER_METHOD_MERCHANT, null, extras,
                )
                ConfigStore.refreshAsync(appCtx)
            } catch (t: Throwable) {
                // 静默
            }
        }.apply { isDaemon = true; name = "xa-merchant-save" }.start()
    }

    /**
     * 待回查登记（v1.0.9）：投递成功后把这笔（金额/类型/时刻）
     * 回模块进程记下，小星进程探针下次运行会去小星账本里
     * 只读核对是否真落库，结果落 [verify] 日志。发后不管。
     */
    fun markVerifyPending(context: Context, amount: Double, type: String, timeMillis: Long) {
        val appCtx = context.applicationContext ?: context
        Thread {
            try {
                val extras = Bundle().apply {
                    putDouble(ConfigStore.KEY_AMOUNT, amount)
                    putString(ConfigStore.KEY_TYPE, type)
                    putLong(ConfigStore.KEY_VERIFY_TIME, timeMillis)
                }
                appCtx.contentResolver.call(
                    providerUri(), ConfigStore.PROVIDER_METHOD_VERIFY_PENDING, null, extras,
                )
            } catch (t: Throwable) {
                // 静默：回查只是抽查通道，坏掉不影响记账本身
            }
        }.apply { isDaemon = true; name = "xa-verify-pending" }.start()
    }

    /** 入账通知回模块进程发（权限与开关都是模块自己的），发后不管。[child] 是转账小类/借贷方向，通知定金额符号用。 */
    fun notifyBooked(
        context: Context,
        type: String,
        amountText: String,
        category: CategoryPair?,
        account: String,
        merchant: String,
        child: String? = null,
    ) {
        val appCtx = context.applicationContext ?: context
        Thread {
            try {
                val extras = Bundle().apply {
                    putString(ConfigStore.KEY_TYPE, type)
                    putString(ConfigStore.KEY_AMOUNT_TEXT, amountText)
                    putString(ConfigStore.KEY_PARENT, category?.parent)
                    putString(ConfigStore.KEY_CHILD, category?.child)
                    putString(ConfigStore.KEY_ACCOUNT, account)
                    putString(ConfigStore.KEY_MERCHANT, merchant)
                    putString(ConfigStore.KEY_DIRECTION, child)
                }
                appCtx.contentResolver.call(
                    providerUri(), ConfigStore.PROVIDER_METHOD_BOOKED, null, extras,
                )
            } catch (t: Throwable) {
                // 静默：宿主内还有 Toast 兜底即时反馈
            }
        }.apply { isDaemon = true; name = "xa-booked-notify" }.start()
    }
}
