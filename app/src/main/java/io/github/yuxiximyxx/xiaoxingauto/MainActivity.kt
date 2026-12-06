package io.github.yuxiximyxx.xiaoxingauto

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.core.view.WindowCompat
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.extra.SuperSwitch
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 设置页（Miuix-KMP 真组件）：总开关/分开关、账户清单与默认
 * 账户、常用分类清单、商户分类记忆、Scheme 自检、使用说明。
 * 配置存本应用镜像偏好，hook 侧经 [ConfigProvider] 读取。
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        run { window.statusBarColor = 0x00000000 }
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
            MiuixTheme(controller = controller) { SettingsScreen() }
        }
    }
}

@Composable
private fun SettingsScreen() {
    val context = LocalContext.current
    var config by remember { mutableStateOf(ConfigStore.read(context)) }

    fun persist(next: Config) {
        config = next
        ConfigStore.save(context, next)
    }

    Scaffold(
        topBar = { SmallTopAppBar(title = "小星自动记账") },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
        ) {
            item {
                SmallTitle(text = "识别开关")
                Card(modifier = Modifier.fillMaxWidth()) {
                    SuperSwitch(
                        title = "自动记账总开关",
                        summary = "关掉后微信/支付宝的支付通知都不再识别",
                        checked = config.enabled,
                        onCheckedChange = { persist(config.copy(enabled = it)) },
                    )
                    SuperSwitch(
                        title = "微信支付",
                        summary = "识别微信里的付款/收款成功通知",
                        checked = config.wechatEnabled,
                        onCheckedChange = { persist(config.copy(wechatEnabled = it)) },
                    )
                    SuperSwitch(
                        title = "支付宝",
                        summary = "识别支付宝里的付款/收款成功通知",
                        checked = config.alipayEnabled,
                        onCheckedChange = { persist(config.copy(alipayEnabled = it)) },
                    )
                    SuperSwitch(
                        title = "账单页识别",
                        summary = "打开微信/支付宝的账单详情页会自动弹出记账窗（补记旧账单用这个）；与上面的通知识别共用微信/支付宝分开关",
                        checked = config.billPageEnabled,
                        onCheckedChange = { persist(config.copy(billPageEnabled = it)) },
                    )
                }
                Spacer(modifier = Modifier.height(16.dp))
            }

            item {
                AccountSection(config) { persist(it) }
                Spacer(modifier = Modifier.height(16.dp))
            }

            item {
                CategorySection(config) { persist(it) }
                Spacer(modifier = Modifier.height(16.dp))
            }

            item {
                MerchantMemorySection(config) { persist(it) }
                Spacer(modifier = Modifier.height(16.dp))
            }

            item {
                SelfCheckSection(config)
                Spacer(modifier = Modifier.height(16.dp))
            }

            item {
                NotificationPermissionSection()
                Spacer(modifier = Modifier.height(16.dp))
            }

            item {
                DiagLogSection()
                Spacer(modifier = Modifier.height(16.dp))
            }

            item {
                SmallTitle(text = "使用说明")
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "1. 在 LSPosed 里启用本模块，作用域勾「微信」和「支付宝」，然后强停一次微信和支付宝（或重启作用域）；\n" +
                            "2. 在小星记账「设置 → 扩展功能」里开启 URL Scheme（入账走小星官方接口，不开记不进去）；\n" +
                            "3. 分类已按小星默认分类预置；账户名和分类名要与小星里一模一样——小类和账户名必须在小星里已存在，对不上小星会拒绝入账，不符的在本页改；\n" +
                            "4. 付款后会弹确认窗（直接浮在微信/支付宝页面上，宿主在后台时才跳模块页面），选好分类账户点「记账」才入账，不会自动静默记；记完会有一条「已记账」通知，6 秒后自动消失，没看到通知就看本页「通知权限」一栏的状态；\n" +
                            "5. 除了付款当时的通知，打开微信/支付宝的账单详情页也会弹记账窗（账单页识别），可以补记以前漏掉的账，入账时间用账单上的交易时间；\n" +
                            "6. 防重复：通知里同一笔 2 分钟内只弹一次；同一笔账单记过后 24 小时内不再弹，弹窗取消后 1 小时内不再弹；退款和红包不自动记。\n" +
                            "注：模块不 hook 小星记账（它有加固），入账只走它的官方 xxjz://api/create 接口；小星没有回执，「已记账」通知表示入账请求已发出，最终以小星里的账目为准。",
                        fontSize = 14.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(16.dp),
                    )
                }
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun AccountSection(config: Config, persist: (Config) -> Unit) {
    val context = LocalContext.current
    var newAccount by remember { mutableStateOf("") }
    var pickFor by remember { mutableStateOf<String?>(null) }

    SmallTitle(text = "账户清单")
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(vertical = 4.dp)) {
            config.accounts.forEachIndexed { idx, acc ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = acc, fontSize = 15.sp, color = MiuixTheme.colorScheme.onSurface)
                        val tags = ArrayList<String>()
                        if (acc == config.wechatAccount) tags.add("微信默认")
                        if (acc == config.alipayAccount) tags.add("支付宝默认")
                        if (tags.isNotEmpty()) {
                            Text(
                                text = tags.joinToString(" · "),
                                fontSize = 12.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                    TextButton(
                        text = "删除",
                        onClick = {
                            if (config.accounts.size <= 1) {
                                Toast.makeText(context, "至少保留一个账户", Toast.LENGTH_SHORT).show()
                            } else {
                                val next = config.accounts.toMutableList()
                                next.removeAt(idx)
                                var c = config.copy(accounts = next)
                                if (c.wechatAccount !in next) c = c.copy(wechatAccount = next[0])
                                if (c.alipayAccount !in next) c = c.copy(alipayAccount = next[0])
                                persist(c)
                            }
                        },
                    )
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextField(
                    value = newAccount,
                    onValueChange = { newAccount = it },
                    label = "新账户名（与小星里一致）",
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Button(onClick = {
                    val name = newAccount.trim()
                    if (name.isNotEmpty() && name !in config.accounts) {
                        persist(config.copy(accounts = config.accounts + name))
                        newAccount = ""
                    }
                }) { Text(text = "添加") }
            }
            DefaultAccountRow("微信默认账户", config.wechatAccount, pickFor == "wx") {
                pickFor = if (pickFor == "wx") null else "wx"
            }
            if (pickFor == "wx") {
                config.accounts.forEach { acc ->
                    OptionLine(acc, acc == config.wechatAccount) {
                        persist(config.copy(wechatAccount = acc))
                        pickFor = null
                    }
                }
            }
            DefaultAccountRow("支付宝默认账户", config.alipayAccount, pickFor == "ali") {
                pickFor = if (pickFor == "ali") null else "ali"
            }
            if (pickFor == "ali") {
                config.accounts.forEach { acc ->
                    OptionLine(acc, acc == config.alipayAccount) {
                        persist(config.copy(alipayAccount = acc))
                        pickFor = null
                    }
                }
            }
        }
    }
}

@Composable
private fun DefaultAccountRow(label: String, value: String, expanded: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, fontSize = 15.sp, color = MiuixTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
        Text(
            text = if (expanded) "$value ▲" else "$value ▼",
            fontSize = 14.sp,
            color = MiuixTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun OptionLine(text: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 28.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            fontSize = 14.sp,
            color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        if (selected) Text(text = "✓", fontSize = 14.sp, color = MiuixTheme.colorScheme.primary)
    }
}

@Composable
private fun CategorySection(config: Config, persist: (Config) -> Unit) {
    val context = LocalContext.current
    var restoreArmed by remember { mutableStateOf(false) }

    SmallTitle(text = "分类清单（支出 / 收入分开）")
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(vertical = 4.dp)) {
            CategoryListEditor(
                title = "支出分类",
                categories = config.categories,
                onAdd = { pair -> persist(config.copy(categories = config.categories + pair)) },
                onDelete = { idx ->
                    val next = config.categories.toMutableList()
                    next.removeAt(idx)
                    // 商户记忆存的是支出清单下标，删一条后整体重算：清掉失效与错位项
                    val mm = config.merchantMemory.filterValues { it != idx }
                        .mapValues { (_, v) -> if (v > idx) v - 1 else v }
                    persist(config.copy(categories = next, merchantMemory = mm))
                },
            )
            CategoryListEditor(
                title = "收入分类",
                categories = config.incomeCategories,
                onAdd = { pair ->
                    persist(config.copy(incomeCategories = config.incomeCategories + pair))
                },
                onDelete = { idx ->
                    val next = config.incomeCategories.toMutableList()
                    next.removeAt(idx)
                    persist(config.copy(incomeCategories = next))
                },
            )
            TextButton(
                text = if (restoreArmed) {
                    "再点一次：恢复小星默认分类（覆盖当前两份清单）"
                } else {
                    "恢复小星默认分类"
                },
                onClick = {
                    if (restoreArmed) {
                        persist(
                            config.copy(
                                categories = Config.DEFAULT_CATEGORIES,
                                incomeCategories = Config.DEFAULT_INCOME_CATEGORIES,
                            ),
                        )
                        restoreArmed = false
                        Toast.makeText(
                            context, "已恢复小星默认分类（商户记忆未动）", Toast.LENGTH_SHORT,
                        ).show()
                    } else {
                        restoreArmed = true
                    }
                },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            Text(
                text = "默认已按小星记账的默认分类树预置。分类名（尤其小类）必须与小星里一模一样、" +
                    "小类必须在小星里已存在，对不上小星会拒绝入账；与你的小星不符的在这里增删改。" +
                    "「恢复小星默认分类」只重置这两份清单，商户记忆不动。",
                fontSize = 12.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun CategoryListEditor(
    title: String,
    categories: List<CategoryPair>,
    onAdd: (CategoryPair) -> Unit,
    onDelete: (Int) -> Unit,
) {
    var newParent by remember { mutableStateOf("") }
    var newChild by remember { mutableStateOf("") }

    Text(
        text = title,
        fontSize = 13.sp,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
    if (categories.isEmpty()) {
        Text(
            text = "还没有分类。确认窗里这个方向没分类可选，先在下面添加（或恢复小星默认分类）。",
            fontSize = 14.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
    }
    categories.forEachIndexed { idx, pair ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${pair.parent} · ${pair.child}",
                fontSize = 15.sp,
                color = MiuixTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                text = "删除",
                onClick = { onDelete(idx) },
            )
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextField(
            value = newParent,
            onValueChange = { newParent = it },
            label = "大类",
            modifier = Modifier.weight(1f),
            singleLine = true,
        )
        Spacer(modifier = Modifier.width(8.dp))
        TextField(
            value = newChild,
            onValueChange = { newChild = it },
            label = "小类",
            modifier = Modifier.weight(1f),
            singleLine = true,
        )
        Spacer(modifier = Modifier.width(8.dp))
        Button(onClick = {
            val p = newParent.trim()
            val c = newChild.trim()
            if (p.isNotEmpty() && c.isNotEmpty() &&
                categories.none { it.parent == p && it.child == c }
            ) {
                onAdd(CategoryPair(p, c))
                newParent = ""
                newChild = ""
            }
        }) { Text(text = "添加") }
    }
}

@Composable
private fun MerchantMemorySection(config: Config, persist: (Config) -> Unit) {
    SmallTitle(text = "商户分类记忆")
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(vertical = 4.dp)) {
            if (config.merchantMemory.isEmpty()) {
                Text(
                    text = "还没有记忆。在确认窗里给某个商户选过分类并记账后，下次同一商户会自动预选那个分类。",
                    fontSize = 14.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(16.dp),
                )
            } else {
                val entries = config.merchantMemory.entries.sortedBy { it.key }
                entries.forEach { (merchant, idx) ->
                    val pair = config.categories.getOrNull(idx)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = merchant, fontSize = 15.sp, color = MiuixTheme.colorScheme.onSurface)
                            Text(
                                text = pair?.let { "${it.parent} · ${it.child}" } ?: "（分类已删除，记忆失效）",
                                fontSize = 12.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        TextButton(
                            text = "删除",
                            onClick = { persist(config.copy(merchantMemory = config.merchantMemory - merchant)) },
                        )
                    }
                }
                TextButton(
                    text = "清空全部记忆",
                    onClick = { persist(config.copy(merchantMemory = emptyMap())) },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun SelfCheckSection(config: Config) {
    val context = LocalContext.current
    SmallTitle(text = "Scheme 自检")
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "用清单里的第一个分类和第一个账户拉起一笔 0.01 元的测试账。先确认已在小星「设置 → 扩展功能」开启 URL Scheme；自检后去小星里找到这笔备注为【自检】的账，确认无误后删掉它。",
                fontSize = 14.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Spacer(modifier = Modifier.height(10.dp))
            Button(
                onClick = {
                    val pair = config.categories.firstOrNull()
                    val account = config.accounts.firstOrNull()
                    if (pair == null || account == null) {
                        Toast.makeText(context, "先添加至少一个分类和一个账户再自检", Toast.LENGTH_LONG).show()
                        return@Button
                    }
                    val timeText = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                    val uri = Uri.Builder()
                        .scheme("xxjz")
                        .authority("api")
                        .appendPath("create")
                        .appendQueryParameter("type", "支出")
                        .appendQueryParameter("parent", pair.parent)
                        .appendQueryParameter("child", pair.child)
                        .appendQueryParameter("amount", "0.01")
                        .appendQueryParameter("account", account)
                        .appendQueryParameter("time", timeText)
                        .appendQueryParameter("remark", "【自检】XiaoxingAuto 测试账，确认后请删除")
                        .build()
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                        Toast.makeText(context, "已发出自检请求，去小星里确认这笔 0.01 元账是否存在", Toast.LENGTH_LONG).show()
                    } catch (t: Throwable) {
                        Toast.makeText(
                            context,
                            "拉起失败：未装小星记账，或小星的 URL Scheme 开关没开",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(text = "发起 0.01 元自检") }
        }
    }
}

@Composable
private fun NotificationPermissionSection() {
    val context = LocalContext.current
    val activity = context as? ComponentActivity
    // 实时状态：从系统设置页改完开关切回来（ON_RESUME）立即重算，
    // 不用杀进程重进设置页才看得到变化
    var resumeTick by remember { mutableIntStateOf(0) }
    DisposableEffect(activity) {
        val lifecycle = activity?.lifecycle
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer) }
    }
    val status = remember(resumeTick) { notificationStatus(context) }

    SmallTitle(text = "通知权限")
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = when {
                    status.allOn ->
                        "已开启：记完账的「已记账」实况通知会正常弹出，6 秒后自动消失。"
                    !status.runtimeGranted ->
                        "未开启：通知权限还没给，「已记账」通知不会出现。记账本身不受影响，" +
                            "确认窗提交后有 Toast 提示已记账。"
                    else ->
                        "未开启：模块的通知总开关被关掉了，「已记账」通知不会出现。" +
                            "记账本身不受影响，确认窗提交后有 Toast 提示已记账。"
                },
                fontSize = 14.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            if (!status.allOn) {
                Spacer(modifier = Modifier.height(10.dp))
                Button(
                    onClick = {
                        try {
                            context.startActivity(
                                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                            )
                        } catch (t: Throwable) {
                            try {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.parse("package:${context.packageName}"),
                                    ),
                                )
                            } catch (ignored: Throwable) {
                                // 系统设置也拉不起来时算了，不崩
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(text = "去系统设置开启通知") }
            }
        }
    }
}

private data class NotificationStatus(val runtimeGranted: Boolean, val switchOn: Boolean) {
    val allOn: Boolean get() = runtimeGranted && switchOn
}

/** 通知可用状态：运行时权限（Android 13+）与应用通知总开关两项都得过。 */
private fun notificationStatus(context: Context): NotificationStatus {
    val runtime = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
    val switchOn = NotificationManagerCompat.from(context).areNotificationsEnabled()
    return NotificationStatus(runtime, switchOn)
}

@Composable
private fun DiagLogSection() {
    val context = LocalContext.current
    var lineCount by remember { mutableStateOf(LogStore.readRecent(context).first) }

    SmallTitle(text = "诊断日志")
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "记录识别命中/未命中的页面类名与原文摘录（共 $lineCount 行）。" +
                    "哪个页面没弹、或金额商户抠错了，导出日志文件发给开发者对着修规则；" +
                    "日志太长剪贴板装不下，优先用导出文件，别用复制。",
                fontSize = 14.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row {
                Button(
                    onClick = {
                        val full = LogStore.readAll(context)
                        lineCount = LogStore.readRecent(context).first
                        if (full.isBlank()) {
                            Toast.makeText(context, "还没有日志：先去微信/支付宝里付一笔或打开一张账单页", Toast.LENGTH_LONG).show()
                        } else {
                            val name = LogExport.newFileName()
                            val shareFile = LogExport.writeShareCopy(context, name, full)
                            if (shareFile == null) {
                                Toast.makeText(context, "导出失败：日志文件写不出来", Toast.LENGTH_SHORT).show()
                            } else {
                                val alsoInDownloads = LogExport.saveToDownloads(context, name, full)
                                val uri = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    shareFile,
                                )
                                val send = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    putExtra(Intent.EXTRA_SUBJECT, name)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(send, "导出诊断日志"))
                                if (alsoInDownloads) {
                                    Toast.makeText(context, "已另存一份到「下载」目录", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) { Text(text = "导出日志文件") }
                Spacer(modifier = Modifier.width(10.dp))
                TextButton(
                    text = "清空",
                    onClick = {
                        LogStore.clear(context)
                        lineCount = 0
                        Toast.makeText(context, "日志已清空", Toast.LENGTH_SHORT).show()
                    },
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            TextButton(
                text = "复制最后 50 行",
                onClick = {
                    val (count, text) = LogStore.readLastLines(context, 50)
                    lineCount = count
                    if (text.isBlank()) {
                        Toast.makeText(context, "还没有日志：先去微信/支付宝里付一笔或打开一张账单页", Toast.LENGTH_LONG).show()
                    } else {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
                            as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("XiaoxingAuto 日志", text))
                        val copied = text.split('\n').size
                        Toast.makeText(context, "已复制最后 $copied 行（共 $count 行）", Toast.LENGTH_SHORT).show()
                    }
                },
            )
        }
    }
}
