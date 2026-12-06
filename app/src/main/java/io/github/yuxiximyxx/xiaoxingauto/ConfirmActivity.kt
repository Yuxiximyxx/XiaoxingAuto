package io.github.yuxiximyxx.xiaoxingauto

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 识别确认窗的 Activity 形态（形态对齐小星自带自动记账：识别
 * 后弹窗、人工选好才入账，不静默记账）。v1.0.8 起它退为兜底
 * 路径：宿主（微信/支付宝）有前台 Activity 时优先走
 * [ConfirmDialog] 在宿主进程内直弹（不切任务）；宿主在后台、
 * 拿不到前台 Activity 时才由 [ConfirmLauncher] 拉起本
 * Activity，或经全屏 Intent 通知兜底进来。UI 本体与 Dialog
 * 共用同一份 [ConfirmSheet]。
 *
 * 本类跑在模块进程里：落盘去重直调 [DedupStore]、商户记忆
 * 直写 [ConfigStore] 镜像、入账通知直调 [BookNotifier]，
 * 与 Dialog 路径经 [RemoteConfirmStore] 回路执行是同一套
 * 口径的两个落点。
 *
 * 落盘去重（通知/账单页两通道共用）：同一笔已记账 24 小时
 * 内不再弹、取消后 1 小时内不再弹、窗口展示中 120 秒内不
 * 重复拉起。
 */
class ConfirmActivity : ComponentActivity() {

    // 本次展示对应的去重条目（onDestroy 时未提交则记 cancelled）
    private var dedupType: String = ""
    private var dedupAmount: Double = 0.0
    private var dedupMerchant: String = ""
    private var dedupBillTime: Long = 0L
    private var countedAsShown = false
    private var submitted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val source = intent.getStringExtra(EXTRA_SOURCE) ?: Config.SOURCE_WECHAT
        val type0 = intent.getStringExtra(EXTRA_TYPE) ?: "支出"
        val amount0 = intent.getDoubleExtra(EXTRA_AMOUNT, 0.0)
        val merchant = intent.getStringExtra(EXTRA_MERCHANT) ?: ""
        val channel = intent.getStringExtra(EXTRA_CHANNEL) ?: CHANNEL_NOTIFY
        val timeExtra = intent.getLongExtra(EXTRA_TIME, 0L)
        val billTime = if (timeExtra > 0L) timeExtra else System.currentTimeMillis()
        if (amount0 <= 0.0) {
            finish()
            return
        }

        // 落盘去重（hook 进程内去重之外的权威一层）
        val suppress = DedupStore.suppressReason(
            this, type0, amount0, merchant, billTime,
            pageChannel = channel == CHANNEL_PAGE,
        )
        if (suppress != null) {
            LogStore.append(
                this,
                "[confirm] 抑制弹窗：$suppress（$type0 ¥$amount0 $merchant，通道 $channel）",
            )
            finish()
            return
        }
        DedupStore.markShown(this, type0, amount0, merchant, billTime)
        dedupType = type0
        dedupAmount = amount0
        dedupMerchant = merchant
        dedupBillTime = billTime
        countedAsShown = true

        val config = ConfigStore.read(this)
        setContent {
            val dark = isSystemInDarkTheme()
            val view = LocalView.current
            SideEffect {
                runCatching {
                    val act = view.context as? Activity ?: return@runCatching
                    val ctl = WindowCompat.getInsetsController(act.window, view)
                    ctl.isAppearanceLightStatusBars = !dark
                    ctl.isAppearanceLightNavigationBars = !dark
                }
            }
            val controller = remember(dark) {
                ThemeController(if (dark) ColorSchemeMode.Dark else ColorSchemeMode.Light)
            }
            MiuixTheme(controller = controller) {
                ConfirmSheet(
                    config = config,
                    source = source,
                    type0 = type0,
                    amount0 = amount0,
                    merchant = merchant,
                    timeLabel = if (channel == CHANNEL_PAGE) {
                        "时间：${
                            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                                .format(Date(billTime))
                        }（账单时间）"
                    } else {
                        "时间：现在（点记账的时刻）"
                    },
                    onCancel = { finish() },
                    onSubmit = { type, amount, category, account, remark ->
                        submit(config, type, amount, category, account, remark, merchant, billTime)
                    },
                )
            }
        }
    }

    override fun onDestroy() {
        // 没点记账就退出（取消/点空白/返回）→ 记 cancelled，
        // 同一笔 1 小时内不再弹，防骚扰
        if (countedAsShown && !submitted) {
            DedupStore.markCancelled(this, dedupType, dedupAmount, dedupMerchant, dedupBillTime)
            LogStore.append(
                this,
                "[confirm] 已取消：$dedupType ¥$dedupAmount $dedupMerchant",
            )
        }
        super.onDestroy()
    }

    private fun submit(
        config: Config,
        type: String,
        amount: Double,
        category: CategoryPair?,
        account: String,
        remark: String,
        merchant: String,
        billTime: Long,
    ) {
        val amountText = ConfirmFlow.formatAmount(amount)
        val uri = ConfirmFlow.buildSchemeUri(
            type, amount, category, account, remark, merchant, billTime,
        )
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (t: Throwable) {
            Toast.makeText(this, ConfirmFlow.SCHEME_FAIL_HINT, Toast.LENGTH_LONG).show()
            return
        }
        submitted = true
        // 去重条目按原始识别值记 booked（用户改了金额也按识别
        // 值防重复弹——同一笔的身份是识别出的那笔）
        DedupStore.markBooked(this, dedupType, dedupAmount, dedupMerchant, dedupBillTime)
        LogStore.append(this, "[confirm] 已记账：$type ¥$amountText $merchant（$account）")
        // 记住这个商户这次选的分类，下次自动预选。记忆的下标
        // 记在支出清单里，所以只记支出（v1.0.8 起收支两棵树
        // 分开，收入的下标存进来会串位）。
        if (type == "支出" && category != null &&
            merchant.isNotBlank() && merchant != "未知商户"
        ) {
            val idx = config.categories.indexOf(category)
            if (idx >= 0) {
                ConfigStore.save(
                    this,
                    config.copy(merchantMemory = config.merchantMemory + (merchant to idx)),
                )
            }
        }
        BookNotifier.show(this, type, amountText, category, account, merchant)
        finish()
    }

    companion object {
        const val EXTRA_SOURCE = "xa_source"
        const val EXTRA_TYPE = "xa_type"
        const val EXTRA_AMOUNT = "xa_amount"
        const val EXTRA_MERCHANT = "xa_merchant"
        /** 账单时间（毫秒）：通知通道是触发时刻，账单页通道是交易时间。 */
        const val EXTRA_TIME = "xa_time"
        /** 触发通道：[CHANNEL_NOTIFY] / [CHANNEL_PAGE]。 */
        const val EXTRA_CHANNEL = "xa_channel"

        const val CHANNEL_NOTIFY = "notify"
        const val CHANNEL_PAGE = "page"
    }
}
