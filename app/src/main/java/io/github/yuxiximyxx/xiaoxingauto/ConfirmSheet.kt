package io.github.yuxiximyxx.xiaoxingauto

import androidx.compose.foundation.background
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.Locale

/**
 * 确认卡片的 UI 本体（模块进程的 [ConfirmActivity] 与宿主进程
 * 的 [ConfirmDialog] 共用同一份，保证两个入口长得一模一样）：
 * 底部卡片，金额可改、收支可切、分类两级选择、账户、备注。
 *
 * 分类选择器（v1.0.8 按小乐反馈仿小星本体）：点「分类」行
 * 展开——顶部搜索框按小类名模糊搜（也匹配大类名），点结果
 * 直接选中；无搜索词时是左列大类、右列小类的两级列表，点
 * 小类即选中收起。清单按当前收支方向切换（支出用
 * [Config.categories]、收入用 [Config.incomeCategories]），
 * 两边的选择各自记住，切换方向不互相覆盖。商户记忆只作用
 * 于支出（记忆的下标本就记在支出清单里）。
 */
@Composable
fun ConfirmSheet(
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
    var expensePair by remember {
        mutableStateOf(remembered ?: config.categories.firstOrNull())
    }
    var incomePair by remember { mutableStateOf(config.incomeCategories.firstOrNull()) }
    var account by remember { mutableStateOf(config.accountFor(source)) }
    var remark by remember { mutableStateOf(if (merchant == "未知商户") "" else merchant) }
    var expanded by remember { mutableStateOf<String?>(null) }
    var catQuery by remember { mutableStateOf("") }
    var catParent by remember { mutableStateOf<String?>(null) }

    val sourceLabel = if (source == Config.SOURCE_ALIPAY) "支付宝" else "微信支付"
    val selectedCategory = if (type == "收入") incomePair else expensePair
    val activeList = config.categoriesFor(type)
    val parents = remember(activeList) { activeList.map { it.parent }.distinct() }

    fun pickCategory(pair: CategoryPair) {
        if (type == "收入") incomePair = pair else expensePair = pair
    }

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
