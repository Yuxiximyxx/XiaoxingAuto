package io.github.yuxiximyxx.xiaoxingauto

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 识别确认窗（形态对齐小星自带自动记账：识别后弹窗、人工选好
 * 才入账，不静默记账）。由微信/支付宝进程侧拉起，跑在本模块
 * 进程里。
 *
 * 字段：金额（可改）、类型（支出/收入）、大类/小类（设置里的
 * 常用分类清单单选，商户记忆命中时预选上次分类）、账户（按
 * 来源预选，可改选）、备注（预填商户名）、时间（通知通道是
 * 触发时刻，账单页通道是账单上的交易时间，入账时原样传给
 * 小星）。点「记账」组装 xxjz://api/create 拉起小星入账，
 * 并记住这个商户这次选的分类；点取消不记。
 *
 * 落盘去重走 [DedupStore]（通知/账单页两通道共用）：同一笔
 * 已记账 24 小时内不再弹、取消后 1 小时内不再弹、窗口展示
 * 中 120 秒内不重复拉起。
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
        val amountText = String.format(Locale.US, "%.2f", amount)
        // 账单页通道传账单上的交易时间；通知通道传的是触发
        // 时刻（≈现在），口径一致：extra 给什么时间就用什么
        val timeText = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            .format(Date(billTime))
        val uriBuilder = Uri.Builder()
            .scheme("xxjz")
            .authority("api")
            .appendPath("create")
            .appendQueryParameter("type", type)
            .appendQueryParameter("amount", amountText)
            .appendQueryParameter("account", account)
            .appendQueryParameter("time", timeText)
        if (category != null) {
            uriBuilder.appendQueryParameter("parent", category.parent)
            uriBuilder.appendQueryParameter("child", category.child)
        }
        if (remark.isNotBlank()) uriBuilder.appendQueryParameter("remark", remark)
        if (merchant.isNotBlank() && merchant != "未知商户") {
            uriBuilder.appendQueryParameter("shop", merchant)
        }
        val intent = Intent(Intent.ACTION_VIEW, uriBuilder.build())
        try {
            startActivity(intent)
        } catch (t: Throwable) {
            Toast.makeText(
                this,
                "拉起小星记账失败：请确认已安装小星记账，并在小星「设置 → 扩展功能」里开启 URL Scheme",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        submitted = true
        // 去重条目按原始识别值记 booked（用户改了金额也按识别
        // 值防重复弹——同一笔的身份是识别出的那笔）
        DedupStore.markBooked(this, dedupType, dedupAmount, dedupMerchant, dedupBillTime)
        LogStore.append(this, "[confirm] 已记账：$type ¥$amountText $merchant（$account）")
        // 记住这个商户这次选的分类，下次自动预选
        if (category != null && merchant.isNotBlank() && merchant != "未知商户") {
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

@Composable
private fun ConfirmSheet(
    config: Config,
    source: String,
    type0: String,
    amount0: Double,
    merchant: String,
    timeLabel: String,
    onCancel: () -> Unit,
    onSubmit: (type: String, amount: Double, category: CategoryPair?, account: String, remark: String) -> Unit,
) {
    var type by remember { mutableStateOf(type0) }
    var amountText by remember {
        mutableStateOf(String.format(Locale.US, "%.2f", amount0))
    }
    val remembered = remember { config.categoryForMerchant(merchant) }
    var categoryIndex by remember {
        mutableIntStateOf(
            when {
                remembered != null -> config.categories.indexOf(remembered)
                config.categories.isNotEmpty() -> 0
                else -> -1
            },
        )
    }
    var account by remember { mutableStateOf(config.accountFor(source)) }
    var remark by remember { mutableStateOf(if (merchant == "未知商户") "" else merchant) }
    var expanded by remember { mutableStateOf<String?>(null) }

    val sourceLabel = if (source == Config.SOURCE_ALIPAY) "支付宝" else "微信支付"
    val selectedCategory = config.categories.getOrNull(categoryIndex)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.35f))
            .clickable { onCancel() },
        contentAlignment = Alignment.BottomCenter,
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp)
                .clickable(enabled = false) {},
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "记一笔 · $sourceLabel",
                    fontSize = 18.sp,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                if (merchant.isNotBlank()) {
                    Text(
                        text = "商户：$merchant",
                        fontSize = 13.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = "¥", fontSize = 22.sp, color = MiuixTheme.colorScheme.onSurface)
                    Spacer(modifier = Modifier.width(6.dp))
                    TextField(
                        value = amountText,
                        onValueChange = { amountText = it },
                        label = "金额",
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))

                Row {
                    TypeChip("支出", type == "支出") { type = "支出" }
                    Spacer(modifier = Modifier.width(8.dp))
                    TypeChip("收入", type == "收入") { type = "收入" }
                }
                Spacer(modifier = Modifier.height(6.dp))

                SelectRow(
                    label = "分类",
                    value = selectedCategory?.let { "${it.parent} · ${it.child}" } ?: "未设置（去设置页添加）",
                    hint = if (remembered != null && selectedCategory == remembered) "按上次记忆" else null,
                ) { expanded = if (expanded == "cat") null else "cat" }
                if (expanded == "cat") {
                    LazyColumn(modifier = Modifier.heightIn(max = 180.dp)) {
                        itemsIndexed(config.categories) { idx, pair ->
                            OptionRow(
                                text = "${pair.parent} · ${pair.child}",
                                selected = idx == categoryIndex,
                            ) {
                                categoryIndex = idx
                                expanded = null
                            }
                        }
                    }
                }

                SelectRow(
                    label = "账户",
                    value = account,
                    hint = null,
                ) { expanded = if (expanded == "acc") null else "acc" }
                if (expanded == "acc") {
                    LazyColumn(modifier = Modifier.heightIn(max = 180.dp)) {
                        itemsIndexed(config.accounts) { _, acc ->
                            OptionRow(text = acc, selected = acc == account) {
                                account = acc
                                expanded = null
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))
                TextField(
                    value = remark,
                    onValueChange = { remark = it },
                    label = "备注",
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Text(
                    text = timeLabel,
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(top = 8.dp),
                )
                Spacer(modifier = Modifier.height(14.dp))

                Row {
                    TextButton(
                        text = "取消",
                        onClick = onCancel,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Button(
                        onClick = {
                            val amount = amountText.toDoubleOrNull()
                            if (amount != null && amount > 0) {
                                onSubmit(type, amount, selectedCategory, account, remark.trim())
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(text = "记账")
                    }
                }
            }
        }
    }
}

@Composable
private fun TypeChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val bg = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.surfaceVariant
    val fg = if (selected) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurface
    Box(
        modifier = Modifier
            .background(bg, shape = androidx.compose.foundation.shape.RoundedCornerShape(50))
            .clickable { onClick() }
            .padding(horizontal = 18.dp, vertical = 7.dp),
    ) {
        Text(text = label, fontSize = 14.sp, color = fg)
    }
}

@Composable
private fun SelectRow(label: String, value: String, hint: String?, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, fontSize = 15.sp, color = MiuixTheme.colorScheme.onSurface)
        Spacer(modifier = Modifier.width(14.dp))
        Text(
            text = value,
            fontSize = 15.sp,
            color = MiuixTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
        )
        if (hint != null) {
            Text(
                text = hint,
                fontSize = 12.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

@Composable
private fun OptionRow(text: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            fontSize = 14.sp,
            color = if (selected) MiuixTheme.colorScheme.primary
            else MiuixTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        if (selected) {
            Text(text = "✓", fontSize = 14.sp, color = MiuixTheme.colorScheme.primary)
        }
    }
}
