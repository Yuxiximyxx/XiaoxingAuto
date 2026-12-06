package io.github.yuxiximyxx.xiaoxingauto

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.Locale

/**
 * 确认卡片的 UI 本体（模块进程的 [ConfirmActivity] 与宿主进程
 * 的 [ConfirmDialog] 共用同一份，保证两个入口长得一模一样）：
 * 底部卡片，金额可改、类型可切、分类两级选择、账户、备注。
 *
 * 类型四种（v1.11.35 补齐小星的四种账目类型），字段随类型变：
 * - 支出/收入：分类两级选择 + 单账户；
 * - 转账：小类（账户互转/信用还款）+ 转出/转入双账户；
 * - 借贷：方向（借入/借出/还款/收款）+ 内部账户 + 对方
 *   （借贷对象，默认用识别到的商户名预填、可改）。
 * 解析器对还款类账单会给 type0=借贷 + [loanChild0] 方向
 * 建议，这里只作预选，用户随时能改类型与全部字段。
 *
 * 分类选择器（v1.0.8 按小乐反馈仿小星本体）：点「分类」行
 * 展开——顶部搜索框按小类名模糊搜（也匹配大类名），点结果
 * 直接选中；无搜索词时是左列大类、右列小类的两级列表，点
 * 小类即选中收起。清单按当前收支方向切换（支出用
 * [Config.categories]、收入用 [Config.incomeCategories]），
 * 两边的选择各自记住，切换方向不互相覆盖。商户记忆只作用
 * 于支出（记忆的下标本就记在支出清单里）。
 *
 * 账户选择器（v1.11.39 分组版、v1.0.15 改手风琴）：账户是
 * 「分组 → 具体账户」两级，选择器默认只显示已选账户一行，
 * 点开后点分组逐层展开、点账户即选中收起（见
 * [AccountGroupList]）。来源去向识别命中账户时经
 * [accountHint]/[account2Hint] 预选（v1.0.15）。
 *
 * 还款预选一致性（v1.11.39）：解析器给了方向建议
 * （[loanChild0] 非空）时，初始类型强制落「借贷」，不采信
 * 上游传来的 type0——文案与选中态从构造上不可能不一致；
 * 提示行本身也改为按当前选中态派生：用户把类型/方向改走
 * 后提示自动消失，不再挂着一句过时的「已预选」。
 *
 * [frosted]（v1.11.39）：宿主窗口已开系统跨窗口模糊时为
 * true，卡片改半透明磨砂填充 + 高光描边（规范 §9.6）；
 * 系统不给模糊时调用方传 false，保持原来的实色卡（回退
 * 形态，布局与字段一律不动）。
 */
@Composable
fun ConfirmSheet(
    config: Config,
    source: String,
    type0: String,
    amount0: Double,
    merchant: String,
    timeLabel: String,
    loanChild0: String? = null,
    accountHint: String? = null,
    account2Hint: String? = null,
    frosted: Boolean = false,
    onCancel: () -> Unit,
    onSubmit: (type: String, amount: Double, category: CategoryPair?, child: String?, account: String, account2: String?, remark: String) -> Unit,
) {
    var type by remember { mutableStateOf(if (loanChild0 != null) "借贷" else type0) }
    var amountText by remember {
        mutableStateOf(String.format(Locale.US, "%.2f", amount0))
    }
    val remembered = remember { config.categoryForMerchant(merchant) }
    var expensePair by remember {
        mutableStateOf(remembered ?: config.categories.firstOrNull())
    }
    var incomePair by remember { mutableStateOf(config.incomeCategories.firstOrNull()) }
    // 初始账户：来源去向识别（v1.0.15）命中了就用命中账户
    // 预选（出账侧），没命中/不在清单里回落来源默认账户
    var account by remember {
        mutableStateOf(
            accountHint?.takeIf { it in config.accounts } ?: config.accountFor(source),
        )
    }
    // 转账的转入账户：入账线索命中优先，其次默认选另一个
    // 账户；借贷的内部账户与 account 共用同一个选择（都是
    // 「我的账户」）
    var account2 by remember {
        mutableStateOf(
            account2Hint?.takeIf { it in config.accounts }
                ?: config.accounts.firstOrNull { it != config.accountFor(source) }
                ?: config.accountFor(source),
        )
    }
    var transferChild by remember { mutableStateOf("账户互转") }
    var loanDirection by remember { mutableStateOf(loanChild0 ?: "还款") }
    var counterparty by remember {
        mutableStateOf(if (merchant == "未知商户") "" else merchant)
    }
    var remark by remember { mutableStateOf(if (merchant == "未知商户") "" else merchant) }
    var expanded by remember { mutableStateOf<String?>(null) }
    var catQuery by remember { mutableStateOf("") }
    var catParent by remember { mutableStateOf<String?>(null) }

    val sourceLabel = if (source == Config.SOURCE_ALIPAY) "支付宝" else "微信支付"
    val selectedCategory = if (type == "收入") incomePair else expensePair
    val activeList = config.categoriesFor(type)
    val parents = remember(activeList) { activeList.map { it.parent }.distinct() }

    // 账户名校验状态（v1.0.10）：只有小星同步回来的分组
    // （synced）里的名字才与小星内部对得上；种子/手动名未
    // 经校验——真机实证 account=储蓄卡（分组名）投过去，
    // 小星预选不上、弹「请选择账户」让用户重选。本窗涉及
    // 的账户里有未校验的就在记账按钮上方明示，不许默默
    // 投递一个注定对不上的名字。
    val syncedAccountNames = remember(config) {
        config.accountGroups.filter { it.synced }.flatMap { it.accounts }.toSet()
    }
    val usedAccountsUnverified = when (type) {
        "转账" -> account !in syncedAccountNames || account2 !in syncedAccountNames
        else -> account !in syncedAccountNames
    }

    fun pickCategory(pair: CategoryPair) {
        if (type == "收入") incomePair = pair else expensePair = pair
    }

    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = if (frosted) 0.18f else 0.35f))
            .clickable { onCancel() },
        contentAlignment = Alignment.BottomCenter,
    ) {
        // 外层 Box 承载高光描边覆盖层：border 不能写进 Card
        // 自己的 modifier——BasicCard 的 background 在其后
        // 绘制、会盖住先画的边框，所以描边单独叠在卡片之上
        // （不接点击，命中仍落在卡片与按钮上）。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
        ) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = false) {},
                colors = if (frosted) {
                    CardDefaults.defaultColors(
                        color = MiuixTheme.colorScheme.surfaceContainer
                            .copy(alpha = if (dark) 0.72f else 0.78f),
                        contentColor = MiuixTheme.colorScheme.onSurfaceContainer,
                    )
                } else {
                    CardDefaults.defaultColors()
                },
            ) {
                Column(
                modifier = Modifier
                    .padding(16.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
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
                if (loanChild0 != null && type == "借贷" && loanDirection == loanChild0) {
                    Text(
                        text = "识别为还款类账单，已预选借贷 · $loanChild0（类型可改）",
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
                    TypeChip("支出", type == "支出") { type = "支出"; expanded = null }
                    Spacer(modifier = Modifier.width(8.dp))
                    TypeChip("收入", type == "收入") { type = "收入"; expanded = null }
                    Spacer(modifier = Modifier.width(8.dp))
                    TypeChip("转账", type == "转账") { type = "转账"; expanded = null }
                    Spacer(modifier = Modifier.width(8.dp))
                    TypeChip("借贷", type == "借贷") { type = "借贷"; expanded = null }
                }
                Spacer(modifier = Modifier.height(6.dp))

                if (type == "支出" || type == "收入") {
                    SelectRow(
                        label = "分类",
                        value = selectedCategory?.let { "${it.parent} · ${it.child}" }
                            ?: "未设置（去设置页添加）",
                        hint = if (type == "支出" && remembered != null && expensePair == remembered) {
                            "按上次记忆"
                        } else {
                            null
                        },
                    ) {
                        if (expanded == "cat") {
                            expanded = null
                        } else {
                            catQuery = ""
                            catParent = selectedCategory?.parent ?: parents.firstOrNull()
                            expanded = "cat"
                        }
                    }
                    if (expanded == "cat") {
                        CategoryPicker(
                            activeList = activeList,
                            parents = parents,
                            selected = selectedCategory,
                            query = catQuery,
                            onQueryChange = { catQuery = it },
                            parent = catParent,
                            onParentChange = { catParent = it },
                            onPick = { pair ->
                                pickCategory(pair)
                                expanded = null
                            },
                        )
                    }

                    SelectRow(
                        label = "账户",
                        value = account,
                        hint = null,
                    ) { expanded = if (expanded == "acc") null else "acc" }
                    if (expanded == "acc") {
                        AccountGroupList(
                            groups = config.accountGroups,
                            selected = account,
                        ) {
                            account = it
                            expanded = null
                        }
                    }
                } else if (type == "转账") {
                    Row {
                        TypeChip("账户互转", transferChild == "账户互转") {
                            transferChild = "账户互转"
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        TypeChip("信用还款", transferChild == "信用还款") {
                            transferChild = "信用还款"
                        }
                    }
                    SelectRow(
                        label = "转出账户",
                        value = account,
                        hint = null,
                    ) { expanded = if (expanded == "acc") null else "acc" }
                    if (expanded == "acc") {
                        AccountGroupList(
                            groups = config.accountGroups,
                            selected = account,
                        ) {
                            account = it
                            expanded = null
                        }
                    }
                    SelectRow(
                        label = "转入账户",
                        value = account2,
                        hint = null,
                    ) { expanded = if (expanded == "acc2") null else "acc2" }
                    if (expanded == "acc2") {
                        AccountGroupList(
                            groups = config.accountGroups,
                            selected = account2,
                        ) {
                            account2 = it
                            expanded = null
                        }
                    }
                } else {
                    // 借贷：方向四选 + 内部账户 + 对方（借贷对象）
                    Row {
                        TypeChip("借入", loanDirection == "借入") { loanDirection = "借入" }
                        Spacer(modifier = Modifier.width(8.dp))
                        TypeChip("借出", loanDirection == "借出") { loanDirection = "借出" }
                        Spacer(modifier = Modifier.width(8.dp))
                        TypeChip("还款", loanDirection == "还款") { loanDirection = "还款" }
                        Spacer(modifier = Modifier.width(8.dp))
                        TypeChip("收款", loanDirection == "收款") { loanDirection = "收款" }
                    }
                    SelectRow(
                        label = "内部账户",
                        value = account,
                        hint = null,
                    ) { expanded = if (expanded == "acc") null else "acc" }
                    if (expanded == "acc") {
                        AccountGroupList(
                            groups = config.accountGroups,
                            selected = account,
                        ) {
                            account = it
                            expanded = null
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    TextField(
                        value = counterparty,
                        onValueChange = { counterparty = it },
                        label = "对方（借贷对象）",
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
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
                if (usedAccountsUnverified) {
                    Text(
                        text = "所选账户未经小星同步校验：名字须与小星内一模一样，" +
                            "对不上小星会让你重新选账户（分组名不是账户，要选组里的具体卡）。",
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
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
                                when (type) {
                                    "转账" -> onSubmit(
                                        type, amount, null, transferChild,
                                        account, account2, remark.trim(),
                                    )
                                    "借贷" -> {
                                        // 账户语义随方向（小星官方
                                        // 口径）：借入/收款的钱从
                                        // 对方进来——account=对方、
                                        // account2=内部账户；借出/
                                        // 还款的钱从内部账户出去，
                                        // 正好反过来
                                        val cp = counterparty.trim()
                                            .ifBlank { merchant }
                                        if (loanDirection == "借入" || loanDirection == "收款") {
                                            onSubmit(
                                                type, amount, null, loanDirection,
                                                cp, account, remark.trim(),
                                            )
                                        } else {
                                            onSubmit(
                                                type, amount, null, loanDirection,
                                                account, cp, remark.trim(),
                                            )
                                        }
                                    }
                                    else -> onSubmit(
                                        type, amount, selectedCategory, null,
                                        account, null, remark.trim(),
                                    )
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(text = "记账")
                    }
                }
                }
            }
            if (frosted) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .border(
                            1.dp,
                            Color.White.copy(alpha = if (dark) 0.22f else 0.55f),
                            androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                        ),
                )
            }
        }
    }
}

/**
 * 两级分类选择器：顶部搜索（按小类名模糊搜、也匹配大类名，
 * 点结果直接选中）；无搜索词时左列大类、右列小类，点小类
 * 选中。仿小星本体的分类页形态。
 */
@Composable
private fun CategoryPicker(
    activeList: List<CategoryPair>,
    parents: List<String>,
    selected: CategoryPair?,
    query: String,
    onQueryChange: (String) -> Unit,
    parent: String?,
    onParentChange: (String) -> Unit,
    onPick: (CategoryPair) -> Unit,
) {
    Column {
        TextField(
            value = query,
            onValueChange = onQueryChange,
            label = "搜索分类",
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
        Spacer(modifier = Modifier.height(6.dp))
        if (activeList.isEmpty()) {
            Text(
                text = "这个方向还没有分类，去设置页添加（或恢复小星默认分类）。",
                fontSize = 13.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            )
            return@Column
        }
        if (query.isNotBlank()) {
            val q = query.trim()
            val results = activeList.filter { it.child.contains(q) || it.parent.contains(q) }
            if (results.isEmpty()) {
                Text(
                    text = "没有匹配「$q」的分类",
                    fontSize = 13.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 240.dp)) {
                    itemsIndexed(results) { _, pair ->
                        OptionRow(
                            text = "${pair.parent} · ${pair.child}",
                            selected = pair == selected,
                        ) { onPick(pair) }
                    }
                }
            }
        } else {
            val curParent = parent?.takeIf { it in parents }
                ?: selected?.parent?.takeIf { it in parents }
                ?: parents.firstOrNull()
            Row(modifier = Modifier.heightIn(max = 280.dp)) {
                LazyColumn(modifier = Modifier.width(104.dp)) {
                    itemsIndexed(parents) { _, p ->
                        ParentRow(text = p, selected = p == curParent) { onParentChange(p) }
                    }
                }
                LazyColumn(modifier = Modifier.weight(1f)) {
                    itemsIndexed(activeList.filter { it.parent == curParent }) { _, pair ->
                        OptionRow(text = pair.child, selected = pair == selected) {
                            onPick(pair)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ParentRow(text: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                if (selected) MiuixTheme.colorScheme.surfaceVariant else Color.Transparent,
            )
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 11.dp),
    ) {
        Text(
            text = text,
            fontSize = 14.sp,
            color = if (selected) MiuixTheme.colorScheme.primary
            else MiuixTheme.colorScheme.onSurface,
        )
    }
}

/**
 * 账户选择清单（v1.0.15 改手风琴，小乐点名）：收起时只有
 * 账户行一行（调用方的 SelectRow）；点开先只列分组标题，
 * 点哪个分组展开哪个（同时只开一组，已选账户所在组默认
 * 展开），点账户即选中并由调用方收起整个选择器——逐层
 * 展开，不再一打开就把八组二十多个账户平铺满屏。空组不
 * 显示。选的是具体账户名——与小星里的名字一致才能落对账。
 */
@Composable
private fun AccountGroupList(
    groups: List<AccountGroup>,
    selected: String,
    onPick: (String) -> Unit,
) {
    var openGroup by remember {
        mutableStateOf(groups.firstOrNull { selected in it.accounts }?.name)
    }
    Column {
        for (g in groups) {
            if (g.accounts.isEmpty()) continue
            val open = openGroup == g.name
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { openGroup = if (open) null else g.name }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = g.name,
                    fontSize = 14.sp,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${g.accounts.size} 个账户",
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (open) "▲" else "▼",
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            if (open) {
                for (acc in g.accounts) {
                    OptionRow(text = acc, selected = acc == selected) { onPick(acc) }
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
