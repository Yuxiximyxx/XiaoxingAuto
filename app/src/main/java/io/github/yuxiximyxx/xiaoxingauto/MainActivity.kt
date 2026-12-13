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
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonColors
import top.yukonga.miuix.kmp.basic.ButtonDefaults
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
 * 设置页（Miuix-KMP 真组件）：总开关/分开关、账户分组清单与
 * 默认账户、常用分类清单、商户分类记忆、Scheme 自检、通知
 * 状态、诊断日志、使用说明。配置存本应用镜像偏好，hook 侧
 * 经 [ConfigProvider] 读取。
 *
 * v1.0.9：功能口径追平魔方 v1.11.39（分组账户、小星只读
 * 同步、控制中心磁贴、磨砂确认窗），并按软件标准布局规范
 * 过了一遍——沉浸（enableEdgeToEdge + 内容按 insets 让位、
 * 底部留白 = 导航 inset + 24dp）、卡片间隙 12dp、长清单
 * （分类/商户记忆）默认折叠；账户区是高频查看项（同步状态
 * 与默认账户）保留一级平铺。
 *
 * v1.0.10 真机反馈再修沉浸与杂乱：①背景改全屏满铺——
 * 根 Box 与窗口背景都刷成 miuix surface、顶栏透明，系统
 * 栏之下不再露出异色实色带（§1 红线）；②自检反馈改卡内
 * 行内文字，不再用长 Toast 浮在页面上压住下一节标题；
 * ③说明文字瘦身：页首简介只留两句、使用说明整卡默认
 * 折叠、磁贴说明压成一行，分组节奏按 §3 收紧。
 *
 * v1.0.12 设置页视觉三修（真机截图实证）：①导航条仍读作
 * 实色带——真因不是背景两色（窗口/页面背景同为 surface），
 * 是 miuix Scaffold 的 PaddingValues 默认含 systemBars 底
 * inset，旧代码把它整包 padding 到 LazyColumn 上，列表视口
 * 底边被顶在手势条之上、永远画不到其下，且 contentPadding
 * 又叠了一份导航 inset（双重让位）。改：Scaffold 的 padding
 * 只取顶边给列表边界，底 inset 只由 contentPadding 让位一
 * 次，列表本体延伸到窗口底边、内容可滚到手势条之下。
 * ②账户分组改默认折叠（§5，推翻 v1.0.9 的平铺旧决定）：
 * 组头 = 组名 + 账户数 + 箭头，点开才见账户行与编辑钮；
 * 同步状态/心跳行仍在折叠区外常驻。③编辑钮统一规格
 * （§11）：改名/删组/删除走同一 EditTextButton（64×40dp、
 * 圆角 16dp 写死、间距 8dp），输入框旁的主按钮与输入框
 * 同高对齐。
 *
 * v1.0.14 真机投诉再修账户区按钮：v1.0.12 的 64dp 写死宽
 * 是个坑——miuix 按钮默认 insideMargin 横向 16dp×2，写死
 * 64dp 后只剩 32dp 给文字，两字按钮被挤成竖排巨块（改名/
 * 删组/删除全中招，截图实证）；输入行主按钮 fillMaxHeight
 * 又被两行高的输入框撑成大块。本版统一改内容定宽：高
 * 40dp、横 padding 16dp、minWidth 0、文字单行不换行
 * （maxLines=1、softWrap=false），组头按钮行/账户行/添加
 * 输入行三处同规格，间距 8dp。同步状态区另补一行「上次
 * 同步来源：经由 X · 时刻」（配合 v1.0.14 同步第三通道
 * 活动桥，见 XiaoxingAccountSync）。
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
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

    // 沉浸满铺（规范 §1）：页面底色先铺满整个窗口（含状态
    // 栏/导航条之下），窗口背景也刷成同一底色——滚动回弹或
    // 组合未画到的边缘都不会露出异色实色带；顶栏透明，标
    // 题区与页面是同一面。
    //
    // v1.0.12 纠正列表边界的让位方式：miuix Scaffold 给的
    // PaddingValues 默认含 systemBars 的底 inset，旧代码把
    // 它整包 .padding(padding) 到 LazyColumn 上——列表的布
    // 局边界底边被顶在手势条之上，内容永远画不到手势条之
    // 下，那片区域只剩静止的平背景，真机上读作一条实色带；
    // 且 contentPadding 里又叠了一份导航 inset，等于让位两
    // 次。本版：Scaffold 的 padding 只取顶边（顶栏让位口径
    // 不变），列表本体 fillMaxSize 延伸到窗口底边，底 inset
    // 只由 contentPadding 让位一次——卡片能滚到手势条之下，
    // 滚到底时最后一项仍完整露出（§1 + §3）。
    val surface = MiuixTheme.colorScheme.surface
    val view = LocalView.current
    SideEffect {
        runCatching {
            val act = view.context as? Activity ?: return@runCatching
            act.window.setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(surface.toArgb()),
            )
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(surface),
    ) {
    Scaffold(
        containerColor = surface,
        topBar = { SmallTopAppBar(title = "小星自动记账", color = Color.Transparent) },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding()),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = 16.dp,
                // 规范 §3：无悬浮底栏的子页底部留白 = 导航 inset + 24dp
                bottom = 24.dp + WindowInsets.navigationBars.asPaddingValues()
                    .calculateBottomPadding(),
            ),
        ) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "识别微信/支付宝的付款通知与账单详情页，弹确认窗选好分类账户后，经小星记账官方 URL Scheme 入账（不往小星里写任何数据）。",
                        fontSize = 14.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(16.dp),
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
            }

            item {
                SmallTitle(text = "识别开关")
                Card(modifier = Modifier.fillMaxWidth()) {
                    SuperSwitch(
                        title = "自动记账总开关",
                        summary = "关掉后微信/支付宝的支付通知与账单页都不再识别",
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
                    Text(
                        text = "主动触发：账单页下拉控制中心点「账单识别」磁贴（先在控制中心编辑里添加），点一次扫一次、不防重复。",
                        fontSize = 13.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
            }

            item {
                SmallTitle(text = "账户清单")
                Card(modifier = Modifier.fillMaxWidth()) {
                    AccountSection(config) { persist(it) }
                }
                Spacer(modifier = Modifier.height(12.dp))
            }

            item {
                CollapsibleCard(
                    title = "分类清单",
                    summary = "支出 ${config.categories.size} 条 · 收入 ${config.incomeCategories.size} 条",
                ) {
                    CategorySection(config) { persist(it) }
                }
                Spacer(modifier = Modifier.height(12.dp))
            }

            item {
                CollapsibleCard(
                    title = "商户分类记忆",
                    summary = if (config.merchantMemory.isEmpty()) {
                        "还没有记忆"
                    } else {
                        "共 ${config.merchantMemory.size} 条"
                    },
                ) {
                    MerchantMemorySection(config) { persist(it) }
                }
                Spacer(modifier = Modifier.height(12.dp))
            }

            item {
                SmallTitle(text = "Scheme 自检")
                Card(modifier = Modifier.fillMaxWidth()) {
                    SelfCheckSection(config)
                }
                Spacer(modifier = Modifier.height(12.dp))
            }

            item {
                SmallTitle(text = "通知权限")
                Card(modifier = Modifier.fillMaxWidth()) {
                    NotificationPermissionSection()
                }
                Spacer(modifier = Modifier.height(12.dp))
            }

            item {
                SmallTitle(text = "诊断日志")
                Card(modifier = Modifier.fillMaxWidth()) {
                    DiagLogSection()
                }
                Spacer(modifier = Modifier.height(12.dp))
            }

            item {
                // 使用说明整卡默认折叠（规范 §5）：长文案不占
                // 版面，标题行带摘要，想看再展开。
                CollapsibleCard(
                    title = "使用说明",
                    summary = "作用域 / Scheme 开关 / 流程 / 防重复",
                ) {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Text(
                            text = "1. 在 LSPosed 里启用本模块，作用域勾「微信」「支付宝」「小星记账」（小星只做只读账户同步与落账回查、绝不写它），然后强停一次这三个应用；\n" +
                                "2. 在小星记账「设置 → 扩展功能」里开启 URL Scheme（入账走小星官方接口，不开记不进去）；\n" +
                                "3. 账户优先用打开小星后自动同步回来的清单（状态看「账户清单」顶部一行）；同步不到时靠手动清单对齐——账户名和分类名要与小星里一模一样，小类和账户名必须在小星里已存在，对不上小星落不了账；\n" +
                                "4. 付款后弹确认窗，选好分类账户点「记账」：模块把预填编辑页拉到小星，**还要在小星里点保存才真正落账**；提醒通知只表示「已打开小星、待保存」。落账与否由小星下次打开时的回查核对，结果记在诊断日志的 [verify] 行；\n" +
                                "5. 打开账单详情页也会弹记账窗（账单页识别），可补记以前漏掉的账，入账时间用账单上的交易时间；下拉控制中心点「账单识别」磁贴可立即扫当前页一次，手动触发不做防重复；\n" +
                                "6. 防重复（只管自动识别）：通知里同一笔 2 分钟内只弹一次；同一笔账单记过后 24 小时内不再弹，弹窗取消后 1 小时内不再弹；退款和红包不自动记；\n" +
                                "7. 小星线的新功能先在独立版验通、再合进魔方；装了独立版就停用魔方里的小星自动记账，避免双重 hook。",
                            fontSize = 14.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(bottom = 12.dp),
                        )
                    }
                }
            }
        }
    }
    }
}

/**
 * 可折叠区块（规范 §5，长清单默认折叠）：标题行 = 名称 +
 * 条数摘要 + 展开箭头，整行可点切换；默认收起，状态只在
 * 内存里、不落盘。
 */
@Composable
private fun CollapsibleCard(
    title: String,
    summary: String,
    content: @Composable () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title,
                    fontSize = 15.sp,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = summary,
                    fontSize = 13.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (expanded) "▲" else "▼",
                    fontSize = 13.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            if (expanded) content()
        }
    }
}

@Composable
private fun AccountSection(config: Config, persist: (Config) -> Unit) {
    val context = LocalContext.current
    var pickFor by remember { mutableStateOf<String?>(null) }
    var newGroupName by remember { mutableStateOf("") }

    // 分组清单整体替换的统一出口：默认账户被删掉时自动改指
    // 摊平清单的第一个（与旧扁平版同口径）。
    fun replaceGroups(groups: List<AccountGroup>) {
        var c = config.copy(accountGroups = groups)
        val flat = c.accounts
        if (flat.isNotEmpty()) {
            if (c.wechatAccount !in flat) c = c.copy(wechatAccount = flat[0])
            if (c.alipayAccount !in flat) c = c.copy(alipayAccount = flat[0])
        }
        persist(c)
    }

    Column(modifier = Modifier.padding(vertical = 4.dp)) {
        // 同步状态行（v1.0.9）：读 Config 的同步四字段——成功/
        // 卡在哪一环/探针跑没跑起来，三种状态必须分得清。
        Text(
            text = when {
                config.syncCount > 0 && config.syncMillis > 0 ->
                    "账户同步：已同步 ${config.syncCount} 个账户" +
                        if (config.syncIncomeCategoryCount > 0 ||
                            config.syncExpenseCategoryCount > 0
                        ) {
                            "、收入分类 ${config.syncIncomeCategoryCount} 对、" +
                                "支出分类 ${config.syncExpenseCategoryCount} 对"
                        } else {
                            "（分类还没同步到）"
                        } +
                        " · " +
                        SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(config.syncMillis)) +
                        "。打开小星记账后自动刷新；标「小星同步」的分组以小星为准、不可改，" +
                        "同步回来的分类与现有分类取并集、不会删手改的。"
                config.syncStage.isNotEmpty() ->
                    "账户同步：未成功（卡在「${config.syncStage}」环节" +
                        if (config.syncAttemptMillis > 0) {
                            "，最近尝试 " +
                                SimpleDateFormat("MM-dd HH:mm", Locale.US)
                                    .format(Date(config.syncAttemptMillis))
                        } else {
                            ""
                        } +
                        "），先用下面的手动清单；卡点详情看诊断日志的 [sync] 行。"
                config.syncAttemptMillis > 0 ->
                    "账户同步：探针已在小星进程里运行（最近尝试 " +
                        SimpleDateFormat("MM-dd HH:mm", Locale.US)
                            .format(Date(config.syncAttemptMillis)) +
                        "），还没读到清单；进展看诊断日志的 [sync] 行。"
                else ->
                    "账户同步：还没收到小星进程探针的任何记录——先在 LSPosed 作用域里勾上「小星记账」，" +
                        "强停小星再打开一次；打开后仍没有，就导出诊断日志看 [sync] 行。"
            },
            fontSize = 13.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        // 探针心跳原始事实（v1.0.10）：不看上面的状态文案，
        // 这一行只报「最近一次收到小星进程探针心跳」的原始
        // 记录——有就是探针在小星里跑过，无就是从未收到，
        // 不许再出现「日志里什么都看不到」。
        Text(
            text = if (config.syncAttemptMillis > 0) {
                "探针心跳：有 · 最近 " +
                    SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
                        .format(Date(config.syncAttemptMillis))
            } else {
                "探针心跳：无（从未收到）"
            },
            fontSize = 12.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
        )
        // 上次同步来源（v1.0.14）：同步成功后补一行小字——
        // 经由哪个通道（Provider 直连/活动桥/广播兜底）送
        // 回的 + 时刻，真机对账一眼看清走通的是哪条路；旧
        // 存档没有通道记录时只报时刻。
        if (config.syncMillis > 0) {
            Text(
                text = "上次同步来源：" +
                    (if (config.syncChannel.isNotBlank()) {
                        "经由${config.syncChannel} · "
                    } else {
                        ""
                    }) +
                    SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(config.syncMillis)),
                fontSize = 12.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
            )
        }
        Text(
            text = "说明：账户名必须与小星里一模一样，分组名（如「储蓄卡」）不是账户、要选组里的具体卡；对不上小星落不了账。",
            fontSize = 12.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
        )

        config.accountGroups.forEachIndexed { gi, group ->
            AccountGroupEditor(
                group = group,
                config = config,
                onReplaceGroup = { next ->
                    replaceGroups(
                        config.accountGroups.toMutableList().also { it[gi] = next },
                    )
                },
                onRemoveGroup = {
                    if (config.accounts.size - group.accounts.size < 1) {
                        Toast.makeText(context, "至少保留一个账户", Toast.LENGTH_SHORT).show()
                    } else {
                        replaceGroups(
                            config.accountGroups.toMutableList().also { it.removeAt(gi) },
                        )
                    }
                },
            )
        }

        // 新增分组（手动组）。按钮走统一规格（v1.0.14）在
        // 行内垂直居中，不再 fillMaxHeight 随输入框撑大。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextField(
                value = newGroupName,
                onValueChange = { newGroupName = it },
                label = "新分组名",
                modifier = Modifier.weight(1f),
                singleLine = true,
            )
            Spacer(modifier = Modifier.width(8.dp))
            InputRowButton(text = "加分组") {
                val name = newGroupName.trim()
                if (name.isNotEmpty() &&
                    config.accountGroups.none { it.name == name }
                ) {
                    replaceGroups(config.accountGroups + AccountGroup(name, emptyList()))
                    newGroupName = ""
                }
            }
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

/**
 * 账户区按钮的统一规格（v1.0.14，规范 §11）：内容定宽——
 * 高 40dp、横 padding 16dp、minWidth 0、圆角 16dp，文字
 * 单行不换行（maxLines=1、softWrap=false）。组头按钮行、
 * 账户行、添加输入行三处共用，只差填充与否（编辑类低强
 * 调走 [EditTextButton]、输入行主按钮走 [InputRowButton]）。
 *
 * 为什么不用 miuix TextButton 本体、也不写死宽度：v1.0.12
 * 给 TextButton 写死 64dp 宽，miuix 默认 insideMargin 横向
 * 16dp×2 吃掉 32dp，剩 32dp 装不下两个汉字（按钮字号约
 * 17sp），文字被挤成竖排、按钮随之膨胀成巨块（小乐真机
 * 截图实证）。本版改用 miuix Button 本体自带 Text：颜色
 * 映射与 TextButton 内部实现完全一致（textButtonColors
 * 的四色原样搬进 ButtonColors），只把宽度交还给内容、
 * 并给文字钉死单行。
 */
@Composable
private fun AccountSpecButton(
    text: String,
    filled: Boolean,
    onClick: () -> Unit,
) {
    val colors = if (filled) {
        ButtonDefaults.buttonColors()
    } else {
        val tc = ButtonDefaults.textButtonColors()
        ButtonColors(
            color = tc.color,
            disabledColor = tc.disabledColor,
            contentColor = tc.textColor,
            disabledContentColor = tc.disabledTextColor,
        )
    }
    Button(
        onClick = onClick,
        cornerRadius = 16.dp,
        minWidth = 0.dp,
        minHeight = 40.dp,
        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
        colors = colors,
    ) {
        Text(
            text = text,
            maxLines = 1,
            softWrap = false,
            style = MiuixTheme.textStyles.button,
        )
    }
}

/** 行内编辑钮（改名/删组/删除）：低强调文本钮形态，规格见 [AccountSpecButton]。 */
@Composable
private fun EditTextButton(text: String, onClick: () -> Unit) {
    AccountSpecButton(text = text, filled = false, onClick = onClick)
}

/** 输入行主按钮（添加/保存/加分组）：填充形态，与编辑钮同高同规格，在输入行内垂直居中、不再随输入框高度撑大。 */
@Composable
private fun InputRowButton(text: String, onClick: () -> Unit) {
    AccountSpecButton(text = text, filled = true, onClick = onClick)
}

/**
 * 单个账户分组的编辑块（v1.0.12 改默认折叠，规范 §5）：
 * 组头一行 = 组名 + 账户数摘要 +（同步标）+ 展开箭头，
 * 整行可点；默认收起，点开才显示组内账户行与全部编辑钮
 * （推翻 v1.0.9「账户区高频查看、一级平铺」的旧决定——
 * 小乐真机点名：一大串平铺太乱）。展开状态只在内存里、
 * 按组名记，同步整组替换后不串位。
 *
 * 同步组（[AccountGroup.synced]）整组只读——内容以小星
 * 为准，下次同步整组替换；手动组可改组名、删组、组内增
 * 删账户。账户名全局唯一（确认窗与默认账户都按名字指
 * 认），添加时跨组查重。
 */
@Composable
private fun AccountGroupEditor(
    group: AccountGroup,
    config: Config,
    onReplaceGroup: (AccountGroup) -> Unit,
    onRemoveGroup: () -> Unit,
) {
    val context = LocalContext.current
    var expanded by remember(group.name) { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var renameText by remember { mutableStateOf(group.name) }
    var newAccount by remember { mutableStateOf("") }

    // 组头（折叠态只见这一行）
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = group.name,
            fontSize = 14.sp,
            color = MiuixTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        if (group.synced) {
            Text(
                text = "小星同步",
                fontSize = 12.sp,
                color = MiuixTheme.colorScheme.primary,
            )
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(
            text = "${group.accounts.size} 个账户",
            fontSize = 13.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = if (expanded) "▲" else "▼",
            fontSize = 13.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
    if (!expanded) return

    // 组级编辑钮（仅手动组）：改名 / 删组，统一规格、间距 8dp
    if (!group.synced) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(modifier = Modifier.weight(1f))
            EditTextButton(text = if (renaming) "收起" else "改名") {
                renameText = group.name
                renaming = !renaming
            }
            Spacer(modifier = Modifier.width(8.dp))
            EditTextButton(text = "删组", onClick = onRemoveGroup)
        }
    }
    if (renaming && !group.synced) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextField(
                value = renameText,
                onValueChange = { renameText = it },
                label = "分组名",
                modifier = Modifier.weight(1f),
                singleLine = true,
            )
            Spacer(modifier = Modifier.width(8.dp))
            InputRowButton(text = "保存") {
                val name = renameText.trim()
                if (name.isNotEmpty() &&
                    (name == group.name || config.accountGroups.none { it.name == name })
                ) {
                    onReplaceGroup(group.copy(name = name))
                    renaming = false
                }
            }
        }
    }
    if (group.accounts.isEmpty()) {
        Text(
            text = "（空分组）",
            fontSize = 13.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(horizontal = 28.dp, vertical = 4.dp),
        )
    }
    group.accounts.forEach { acc ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 28.dp, vertical = 6.dp),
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
            if (!group.synced) {
                EditTextButton(text = "删除") {
                    if (config.accounts.size <= 1) {
                        Toast.makeText(context, "至少保留一个账户", Toast.LENGTH_SHORT).show()
                    } else {
                        onReplaceGroup(
                            group.copy(accounts = group.accounts - acc),
                        )
                    }
                }
            }
        }
    }
    if (!group.synced) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 28.dp, vertical = 4.dp),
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
            InputRowButton(text = "添加") {
                val name = newAccount.trim()
                if (name.isNotEmpty() && name !in config.accounts) {
                    onReplaceGroup(group.copy(accounts = group.accounts + name))
                    newAccount = ""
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
                "小类必须在小星里已存在，对不上小星落不了账；与你的小星不符的在这里增删改。" +
                "「恢复小星默认分类」只重置这两份清单，商户记忆不动。",
            fontSize = 12.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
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
            EditTextButton(text = "删除") { onDelete(idx) }
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Max)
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
        Button(
            modifier = Modifier.fillMaxHeight(),
            minHeight = 48.dp,
            cornerRadius = 16.dp,
            onClick = {
                val p = newParent.trim()
                val c = newChild.trim()
                if (p.isNotEmpty() && c.isNotEmpty() &&
                    categories.none { it.parent == p && it.child == c }
                ) {
                    onAdd(CategoryPair(p, c))
                    newParent = ""
                    newChild = ""
                }
            },
        ) { Text(text = "添加") }
    }
}

@Composable
private fun MerchantMemorySection(config: Config, persist: (Config) -> Unit) {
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
                    EditTextButton(text = "删除") {
                        persist(config.copy(merchantMemory = config.merchantMemory - merchant))
                    }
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

@Composable
private fun SelfCheckSection(config: Config) {
    val context = LocalContext.current
    // 自检结果走卡内行内文字（v1.0.10）：旧版用 LENGTH_LONG
    // 的 Toast 报结果，真机上那条浮窗会长时间压住下一节
    // 「诊断日志」标题——反馈留在卡里，不浮出页面。
    var resultMsg by remember { mutableStateOf<String?>(null) }
    // v1.0.11 自检改诚实口径：旧版拿清单第一个账户（同步没
    // 成功时就是种子名，如「储蓄卡」——分组名不是账户）发
    // 0.01 投递，名字对不上、小星弹「请选择账户」，自检形同
    // 虚设。本版：只有同步回来的真实账户才能发自检；从未
    // 同步成功（没有任何 synced 分组）时按钮不投递、直接在
    // 卡内说明白。
    val syncedAccount = config.accountGroups.asSequence()
        .filter { it.synced }
        .flatMap { it.accounts.asSequence() }
        .firstOrNull()
    Column(modifier = Modifier.padding(16.dp)) {
        Text(
            text = if (syncedAccount != null) {
                "用同步回来的真实账户「$syncedAccount」拉起一笔 0.01 元的测试账。先确认已在小星「设置 → 扩展功能」开启 URL Scheme；自检后去小星里找到这笔备注为【自检】的账（小星是预填页，要点保存才落账），确认无误后删掉它。"
            } else {
                "自检要用小星同步回来的真实账户发一笔 0.01 元测试账——账户还没同步成功，自检发不了（拿种子名发过去，小星只会弹「请选择账户」）。先打开小星一次让同步跑通，回来看账户区出现小星的分组后再自检。"
            },
            fontSize = 14.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        Spacer(modifier = Modifier.height(10.dp))
        Button(
            onClick = {
                if (syncedAccount == null) {
                    resultMsg = "账户未同步，自检无法进行——先让同步跑通。"
                    return@Button
                }
                val pair = config.categories.firstOrNull()
                if (pair == null) {
                    resultMsg = "先添加至少一个分类再自检。"
                    return@Button
                }
                val account = syncedAccount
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
                resultMsg = try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                    "已用同步账户「$account」发出自检请求，去小星里确认这笔 0.01 元账是否存在（预填页应已预选上这个账户）。"
                } catch (t: Throwable) {
                    "拉起失败：未装小星记账，或小星的 URL Scheme 开关没开。"
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(text = "发起 0.01 元自检") }
        resultMsg?.let { msg ->
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = msg,
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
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

    Column(modifier = Modifier.padding(16.dp)) {
        Text(
            text = when {
                status.allOn ->
                    "已开启：记完账的入账提醒（实况形态）会正常弹出，短时展示后收进通知栏。提醒只表示已打开小星待保存，落账以小星里的账目为准。"
                !status.runtimeGranted ->
                    "未开启：通知权限还没给，入账提醒不会出现。记账本身不受影响，" +
                        "确认窗提交后有 Toast 提示。"
                else ->
                    "未开启：模块的通知总开关被关掉了，入账提醒不会出现。" +
                        "记账本身不受影响，确认窗提交后有 Toast 提示。"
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
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "实况状态：" + when (BookNotifier.liveStatus(context)) {
                BookNotifier.LiveStatus.READY -> "可用（系统允许本应用发实况通知）"
                BookNotifier.LiveStatus.DISABLED -> "未开启（去系统设置给本应用开「实况通知」才升得上去）"
                BookNotifier.LiveStatus.UNSUPPORTED -> "系统版本无实况通道，走普通通知"
            },
            fontSize = 13.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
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

    Column(modifier = Modifier.padding(16.dp)) {
        Text(
            text = "记录识别命中/未命中的页面类名与原文摘录、Scheme 投递全程（[scheme]）、" +
                "小星账户同步走到了哪一环（[sync]）、落账回查结果（[verify]），共 $lineCount 行。" +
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
