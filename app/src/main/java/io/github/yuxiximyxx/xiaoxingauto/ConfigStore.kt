package io.github.yuxiximyxx.xiaoxingauto

import android.content.Context
import android.net.Uri
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject

/** 一对分类：[parent] 大类、[child] 小类（小类必须在小星记账里已存在）。 */
data class CategoryPair(val parent: String, val child: String)

/**
 * 账户分组（v1.11.39）：小星记账的账户是「类型分组 → 具体
 * 账户」两级（信用账户/储蓄卡/网络账户…，组内才是建设银行
 * 储蓄卡这种具体卡），模块账户模型对齐成同一结构，确认窗
 * 才能选到具体哪张卡。[synced]=true 的分组来自小星账户
 * 同步（只读 hook 读回，见 [XiaoxingAccountSync]），内容以
 * 小星为准、设置页里不可改；手动分组 synced=false，用户
 * 自由增删改。
 */
data class AccountGroup(
    val name: String,
    val accounts: List<String> = emptyList(),
    val synced: Boolean = false,
)

/** 把「大类 → 小类列表」摊平成 CategoryPair 清单，顺序即树序。 */
private fun categoryTree(vararg groups: Pair<String, List<String>>): List<CategoryPair> =
    groups.flatMap { (parent, children) -> children.map { CategoryPair(parent, it) } }

/**
 * 模块配置：总开关、微信/支付宝分开关、账户清单与两边默认账户、
 * 常用分类（支出 [categories] 与收入 [incomeCategories] 两棵
 * 大类-小类树，v1.0.8 起分开）、商户→分类记忆。
 *
 * 存储与跨进程通道（荣耀工具箱 v1.6.5 起的已验范式）：
 * - 设置 App 侧：配置存本应用 SharedPreferences（镜像），设置页与
 *   确认窗（同进程）直接读写这一份；
 * - [XiaoxingConfigProvider] 在本应用进程内读同一份镜像，序列化成 JSON
 *   后经 call("get") 供出；
 * - hook 侧（微信/支付宝进程）：[fetchCached] 只读进程内缓存，
 *   缓存由 [refreshAsync] 在后台线程异步刷新——通知回调里绝不
 *   同步敲 binder，避免卡支付 App 主线程。
 */
data class Config(
    val enabled: Boolean = true,
    val wechatEnabled: Boolean = true,
    val alipayEnabled: Boolean = true,
    /** 账单页识别通道（v1.0.1）：打开支付成功页/账单详情页时抓页面文本识别。 */
    val billPageEnabled: Boolean = true,
    /** 账户分组清单（v1.11.39 取代扁平 accounts；摊平视图见 [accounts]）。 */
    val accountGroups: List<AccountGroup> = DEFAULT_ACCOUNT_GROUPS,
    val wechatAccount: String = DEFAULT_WECHAT_ACCOUNT,
    val alipayAccount: String = DEFAULT_ALIPAY_ACCOUNT,
    /**
     * 小星账户同步状态（v1.11.39）：[syncMillis] 最近一次
     * 同步成功落盘的时刻、[syncCount] 同步到的账户总数；
     * [syncStage] 最近一次同步失败卡住的环节（class/box/
     * query/fields/send 之一），成功或从未尝试时为空。设置
     * 页账户区的同步状态行读这三个字段。
     */
    val syncMillis: Long = 0,
    val syncCount: Int = 0,
    /**
     * 最近一次分类同步从小星读回的分类对数（收入/支出分开
     * 记，分类同步与账户同步同轮送回）：设置页状态行与诊断
     * 日志完整性行据此对账；分类没读通的那轮不覆盖旧值。
     */
    val syncIncomeCategoryCount: Int = 0,
    val syncExpenseCategoryCount: Int = 0,
    val syncStage: String = "",
    /**
     * 最近一次同步成功是经哪个通道送回的（v1.0.14）：取值是
     * [ConfigStore.CHANNEL_PROVIDER] / [ConfigStore.CHANNEL_BRIDGE] /
     * [ConfigStore.CHANNEL_BROADCAST] 之一，设置页同步状态区
     * 的「上次同步来源」小字读它；从未同步成功时为空。
     */
    val syncChannel: String = "",
    /**
     * 最近一次同步尝试开始的时刻（v1.0.9）：探针在小星进程里
     * 每轮尝试开始时经 Provider 回报，设置页状态行据此区分
     * 「探针根本没跑起来」（=0，八成是作用域没勾小星或小星
     * 没重启过）与「跑了但卡在某个环节」（看 [syncStage]）。
     */
    val syncAttemptMillis: Long = 0,
    /**
     * 账户种子补齐标记（v1.11.35）：false 表示这份存档还是
     * 旧种子（只有微信钱包/支付宝/现金），[ConfigStore.read]
     * 会一次性把缺失的默认账户追加进去并置 true 落盘——只
     * 补缺、不动用户已改的清单，之后用户删掉的账户不再
     * 被塞回来。
     */
    val accountsSeedV2: Boolean = false,
    /** 支出分类（大类-小类对，摊平存储，顺序即两级树的顺序）。 */
    val categories: List<CategoryPair> = DEFAULT_CATEGORIES,
    /** 收入分类（v1.0.8 新增）：与支出分开维护，确认窗按收支方向切换。 */
    val incomeCategories: List<CategoryPair> = DEFAULT_INCOME_CATEGORIES,
    /** 商户名 → 分类的下标（支出 categories 列表内），-1 表示无记忆。 */
    val merchantMemory: Map<String, Int> = emptyMap(),
) {
    /**
     * 全部账户名摊平（分组顺序、组内顺序，同名只留第一个）。
     * 默认账户校验、自检等不关心分组的消费方继续用它；关心
     * 分组的（确认窗选择器、设置页编辑）直接用 [accountGroups]。
     */
    val accounts: List<String>
        get() = accountGroups.flatMap { it.accounts }.distinct()

    fun categoryForMerchant(merchant: String): CategoryPair? {
        val idx = merchantMemory[merchant] ?: return null
        return categories.getOrNull(idx)
    }

    fun accountFor(source: String): String =
        if (source == SOURCE_ALIPAY) alipayAccount else wechatAccount

    /** 按收支方向取分类清单：收入用 [incomeCategories]，其余用支出 [categories]。 */
    fun categoriesFor(type: String): List<CategoryPair> =
        if (type == "收入") incomeCategories else categories

    companion object {
        const val SOURCE_WECHAT = "wechat"
        const val SOURCE_ALIPAY = "alipay"

        /**
         * 默认账户种子（v1.11.35 扩齐，与小星记账内置账户
         * 口径对齐、用小星原名）：现金/储蓄卡/信用卡是小星
         * 帮助文档与账户类型里的原名，支付宝/微信钱包是
         * 「网络账户」的官方举例，余额宝/零钱通是小星官方
         * Scheme 示例里的账户名，花呗是信用账户的官方举例。
         * 顺序按小星账户类型的常见排列；微信/支付宝默认
         * 账户单独用名字常量指认，不再靠下标。
         */
        val DEFAULT_ACCOUNTS = listOf(
            "现金", "储蓄卡", "信用卡", "支付宝", "微信钱包", "余额宝", "零钱通", "花呗",
        )
        const val DEFAULT_WECHAT_ACCOUNT = "微信钱包"
        const val DEFAULT_ALIPAY_ACCOUNT = "支付宝"

        /** 老存档的扁平清单迁入分组模型时落进的分组名。 */
        const val LEGACY_GROUP_NAME = "常用"

        /**
         * 默认账户分组种子（v1.11.39）：分组名与顺序按小星
         * 记账账户页的内置类型（信用账户/现金/储蓄卡/网络
         * 账户/投资账户/储值卡/虚拟账户/借贷，资源数组
         * account_type_name 实证）；组内先放最常见的账户名，
         * 具体卡名（建设银行储蓄卡等）模块无从知道，靠小星
         * 账户同步读回或用户在设置页对齐。储值卡/虚拟账户/
         * 借贷三组默认空组，只占结构位。
         */
        val DEFAULT_ACCOUNT_GROUPS: List<AccountGroup> = listOf(
            AccountGroup("信用账户", listOf("信用卡", "花呗", "京东白条")),
            AccountGroup("现金", listOf("现金")),
            AccountGroup("储蓄卡", listOf("储蓄卡")),
            AccountGroup("网络账户", listOf("微信钱包", "支付宝", "余额宝", "零钱通")),
            AccountGroup("投资账户", listOf("微信理财通", "基金")),
            AccountGroup("储值卡", emptyList()),
            AccountGroup("虚拟账户", emptyList()),
            AccountGroup("借贷", emptyList()),
        )

        /**
         * 支出默认分类树（v1.0.8 换成小星记账的默认分类）：
         * 大类与「娱乐」的小类是小乐真机截图实证的小星默认树
         * （支出大类：餐饮/交通/购物/娱乐/居家/医疗/教育/投资/
         * 人情/生意；娱乐小类：电影/旅游度假/网游电玩/影视
         * 会员/棋牌桌球/洗浴足浴/运动健身/花鸟宠物/聚会玩乐/
         * 茶酒咖啡）；餐饮的早餐/午餐/晚餐/夜宵/饮料/零食、
         * 交通的打车、购物的软件会员/话费由小星编辑页的常用
         * chips 实证存在；其余小类按小星常见默认补齐。
         * 注意：小类必须在小星里已存在，名字对不上小星会
         * 拒绝入账——与用户小星实际分类不符时在设置页改。
         */
        val DEFAULT_CATEGORIES = categoryTree(
            "餐饮" to listOf("早餐", "午餐", "晚餐", "夜宵", "饮料", "零食", "水果", "买菜"),
            "交通" to listOf("打车", "公交地铁", "加油", "停车费", "过路费", "火车", "飞机", "长途汽车"),
            "购物" to listOf("日用品", "网购", "服饰", "数码电器", "软件会员", "话费", "美妆护肤", "家具家电"),
            "娱乐" to listOf(
                "电影", "旅游度假", "网游电玩", "影视会员", "棋牌桌球",
                "洗浴足浴", "运动健身", "花鸟宠物", "聚会玩乐", "茶酒咖啡",
            ),
            "居家" to listOf("水电费", "房租", "物业费", "燃气费", "宽带", "家居用品", "家电维修"),
            "医疗" to listOf("药品", "挂号", "门诊", "住院", "体检", "牙科"),
            "教育" to listOf("书籍", "课程", "培训", "学费", "文具"),
            "投资" to listOf("股票", "基金", "理财", "保险"),
            "人情" to listOf("红包", "礼物", "请客", "孝敬父母", "份子钱"),
            "生意" to listOf("进货", "运费", "推广", "办公用品", "设备"),
        )

        /** 收入默认分类树（v1.0.8）：按小星常见默认给的一棵小树。 */
        val DEFAULT_INCOME_CATEGORIES = categoryTree(
            "工资" to listOf("工资", "奖金", "年终奖", "补贴"),
            "兼职" to listOf("兼职", "外快", "稿费"),
            "投资收益" to listOf("利息", "理财收益", "股息分红"),
            "红包" to listOf("红包", "礼金"),
            "其他收入" to listOf("其他收入", "退款", "报销", "二手出售"),
        )
    }
}

object ConfigStore {

    const val PREFS_NAME = "xiaoxingauto_settings"
    private const val KEY_CONFIG = "config_json"

    const val PROVIDER_AUTHORITY = "io.github.yuxiximyxx.xiaoxingauto.config"
    const val PROVIDER_METHOD_GET = "get"
    const val PROVIDER_METHOD_LOG = "log"

    // v1.0.8：确认窗改在宿主进程内 Dialog 直弹后，落盘去重、
    // 商户记忆、入账通知都必须回模块进程执行（DedupStore /
    // ConfigStore 镜像 / BookNotifier 都是模块进程内的东西，
    // 拿宿主 context 直调会读写到宿主自己的偏好文件）。经
    // XiaoxingConfigProvider 的 call 完成，hook 侧客户端见
    // RemoteConfirmStore。
    const val PROVIDER_METHOD_DEDUP_CHECK = "dedup_check"
    const val PROVIDER_METHOD_DEDUP_MARK = "dedup_mark"
    const val PROVIDER_METHOD_MERCHANT = "merchant"
    const val PROVIDER_METHOD_BOOKED = "booked"

    // v1.11.36：控制中心「账单识别」磁贴主动触发。磁贴（模块
    // 进程）点下后向微信/支付宝发显式广播，hook 侧在宿主进程
    // 内注册的接收器收到后对当前前台页跑一次账单页捕获；
    // 接收器带签名权限守门（只有同签名的模块能发），前台宿主
    // 收到后先经 call("manual_ack") 回模块进程应答，磁贴据此
    // 决定要不要自己补「未检测到账单页」的兜底提示。
    const val PROVIDER_METHOD_MANUAL_ACK = "manual_ack"

    // v1.11.39：小星账户同步。小星进程内的只读 hook 每次启动
    // 后读一次它的真实账户清单，经 call("sync_accounts") 送
    // 回（extras 里 KEY_SYNC_JSON 是 [{group,name}] 数组）；
    // 读失败经 call("sync_fail") 报环节（arg=stage），模块侧
    // 只记状态、保留旧清单，绝不因同步失败动用户数据。
    const val PROVIDER_METHOD_SYNC_ACCOUNTS = "sync_accounts"
    const val PROVIDER_METHOD_SYNC_FAIL = "sync_fail"
    const val KEY_SYNC_JSON = "syncJson"

    // v1.0.9：同步尝试心跳与落账回查。探针每轮尝试开始先经
    // call("sync_attempt") 报一次到（设置页状态行与导出日志
    // 据此确认探针到底跑没跑起来）；提交记账后模块侧经
    // call("verify_pending") 记一笔待回查（金额/类型/时刻），
    // 小星进程探针经 call("verify_get") 取走、在小星账本里
    // 只读核对后经 call("verify_result") 报回 found/notfound，
    // 模块侧落 [verify] 日志——「已记账」不再只凭投递成功自称。
    const val PROVIDER_METHOD_SYNC_ATTEMPT = "sync_attempt"
    const val PROVIDER_METHOD_VERIFY_PENDING = "verify_pending"
    const val PROVIDER_METHOD_VERIFY_GET = "verify_get"
    const val PROVIDER_METHOD_VERIFY_RESULT = "verify_result"
    const val KEY_VERIFY_TIME = "verifyTime"

    // v1.0.13：账户同步的广播兜底通道。模块 App 更新后处于
    // stopped 状态、未被打开过时 Provider 对系统不可解析
    // （ContentResolver.call 抛 Unknown authority，v1.0.11
    // 真机铁证 stage=send），探针改用显式广播 +
    // FLAG_INCLUDE_STOPPED_PACKAGES 投递给 SyncReceiver，
    // 落盘路径与 Provider 通道完全一致。
    const val ACTION_SYNC_ACCOUNTS = "io.github.yuxiximyxx.xiaoxingauto.SYNC_ACCOUNTS"
    const val ACTION_SYNC_ATTEMPT = "io.github.yuxiximyxx.xiaoxingauto.SYNC_ATTEMPT"
    const val ACTION_SYNC_FAIL = "io.github.yuxiximyxx.xiaoxingauto.SYNC_FAIL"
    const val KEY_SYNC_STAGE = "syncStage"

    // v1.0.14：账户同步第三通道「前台活动桥」与它的回执。
    // 真机实证：这台 MagicOS 上模块 App 不在前台/未运行时，
    // Provider 解析（Unknown authority）与广播唤醒都被系统
    // 层挡住——v1.0.13 的广播兜底显示「已投递」却石沉大海、
    // 没有回执无从分辨。改走前台活动桥：探针在小星前台时
    // 显式 startActivity 拉起模块的透明 SyncBridgeActivity
    // 落盘，落盘后回发 ACTION_SYNC_ACK 显式广播（extra 里
    // KEY_SYNC_TOKEN 对暗号），探针侧动态注册的接收器收到
    // 才算真送达；超时未达才算失败、下一轮重试。
    const val ACTION_SYNC_ACK = "io.github.yuxiximyxx.xiaoxingauto.SYNC_ACK"
    const val KEY_SYNC_TOKEN = "syncToken"

    /** 同步成功来源通道的显示名（落进 Config.syncChannel，设置页原样展示）。 */
    const val CHANNEL_PROVIDER = "Provider 直连"
    const val CHANNEL_BRIDGE = "活动桥"
    const val CHANNEL_BROADCAST = "广播兜底"

    const val ACTION_MANUAL_SCAN = "io.github.yuxiximyxx.xiaoxingauto.MANUAL_SCAN"
    const val PERMISSION_CONFIG = "io.github.yuxiximyxx.xiaoxingauto.permission.CONFIG"

    const val PROVIDER_EXTRA_CONFIG = "config"
    const val PROVIDER_EXTRA_SUPPRESS = "suppress"

    // Provider call 的 extras 键（dedup/merchant/booked 共用）
    const val KEY_TYPE = "type"
    const val KEY_AMOUNT = "amount"
    const val KEY_AMOUNT_TEXT = "amountText"
    const val KEY_MERCHANT = "merchant"
    const val KEY_BILL_TIME = "billTime"
    const val KEY_PAGE_CHANNEL = "pageChannel"
    const val KEY_INDEX = "index"
    const val KEY_PARENT = "parent"
    const val KEY_CHILD = "child"
    const val KEY_ACCOUNT = "account"
    /** booked 回路的方向小类（v1.0.15）：转账小类/借贷方向，入账通知定金额符号用，与分类 child 分开传。 */
    const val KEY_DIRECTION = "direction"

    // ---------- 序列化 ----------

    fun toJson(c: Config): String {
        val o = JSONObject()
        o.put("enabled", c.enabled)
        o.put("wechat", c.wechatEnabled)
        o.put("alipay", c.alipayEnabled)
        o.put("billPage", c.billPageEnabled)
        // 分组是 v1.11.39 起的权威结构；扁平 accounts 照旧
        // 一并写出，老版本读到也不至于丢账户（降级兼容）。
        o.put("accounts", JSONArray(c.accounts))
        o.put("accountGroups", groupsToJson(c.accountGroups))
        o.put("wxAccount", c.wechatAccount)
        o.put("aliAccount", c.alipayAccount)
        o.put("accountsSeedV2", c.accountsSeedV2)
        o.put("syncMillis", c.syncMillis)
        o.put("syncCount", c.syncCount)
        o.put("syncIncomeCategoryCount", c.syncIncomeCategoryCount)
        o.put("syncExpenseCategoryCount", c.syncExpenseCategoryCount)
        o.put("syncStage", c.syncStage)
        o.put("syncChannel", c.syncChannel)
        o.put("syncAttemptMillis", c.syncAttemptMillis)
        o.put("categories", pairsToJson(c.categories))
        o.put("incomeCategories", pairsToJson(c.incomeCategories))
        val mm = JSONObject()
        for ((k, v) in c.merchantMemory) mm.put(k, v)
        o.put("merchant", mm)
        return o.toString()
    }

    private fun groupsToJson(groups: List<AccountGroup>): JSONArray {
        val arr = JSONArray()
        for (g in groups) {
            arr.put(
                JSONObject()
                    .put("name", g.name)
                    .put("synced", g.synced)
                    .put("accounts", JSONArray(g.accounts)),
            )
        }
        return arr
    }

    private fun groupsFromJson(o: JSONObject): List<AccountGroup>? {
        val arr = o.optJSONArray("accountGroups") ?: return null
        val out = ArrayList<AccountGroup>()
        for (i in 0 until arr.length()) {
            val g = arr.optJSONObject(i) ?: continue
            val name = g.optString("name")
            if (name.isBlank()) continue
            val accs = ArrayList<String>()
            val accArr = g.optJSONArray("accounts")
            if (accArr != null) {
                for (j in 0 until accArr.length()) {
                    accArr.optString(j).takeIf { it.isNotBlank() }?.let { accs.add(it) }
                }
            }
            out.add(AccountGroup(name, accs, g.optBoolean("synced", false)))
        }
        return out
    }

    private fun pairsToJson(pairs: List<CategoryPair>): JSONArray {
        val arr = JSONArray()
        for (p in pairs) arr.put(JSONArray().put(p.parent).put(p.child))
        return arr
    }

    private fun pairsFromJson(o: JSONObject, key: String): ArrayList<CategoryPair> {
        val out = ArrayList<CategoryPair>()
        val arr = o.optJSONArray(key) ?: return out
        for (i in 0 until arr.length()) {
            val pair = arr.optJSONArray(i) ?: continue
            val parent = pair.optString(0)
            val child = pair.optString(1)
            if (parent.isNotBlank() && child.isNotBlank()) {
                out.add(CategoryPair(parent, child))
            }
        }
        return out
    }

    fun fromJson(text: String?): Config {
        if (text.isNullOrBlank()) return Config()
        return try {
            val o = JSONObject(text)
            val accounts = ArrayList<String>()
            val accArr = o.optJSONArray("accounts")
            if (accArr != null) {
                for (i in 0 until accArr.length()) {
                    accArr.optString(i).takeIf { it.isNotBlank() }?.let { accounts.add(it) }
                }
            }
            val cats = pairsFromJson(o, "categories")
            // 收入分类是 v1.0.8 新增字段：老存档没有这一项时
            // 用收入种子补上（只是新字段的默认，不动用户已有
            // 的支出清单）。
            val incomeCats = pairsFromJson(o, "incomeCategories")
            val mm = HashMap<String, Int>()
            val mmObj = o.optJSONObject("merchant")
            if (mmObj != null) {
                val keys = mmObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    mm[k] = mmObj.optInt(k, -1)
                }
            }
            // 分组结构优先；没有分组键的老存档（v1.11.38 及
            // 更早、含独立版导入的 JSON）把扁平清单原样迁进
            // 「常用」分组，名字与顺序不动。
            val groups = groupsFromJson(o)
                ?: listOf(
                    AccountGroup(
                        Config.LEGACY_GROUP_NAME,
                        if (accounts.isEmpty()) Config.DEFAULT_ACCOUNTS else accounts,
                    ),
                )
            Config(
                enabled = o.optBoolean("enabled", true),
                wechatEnabled = o.optBoolean("wechat", true),
                alipayEnabled = o.optBoolean("alipay", true),
                billPageEnabled = o.optBoolean("billPage", true),
                accountGroups = groups,
                wechatAccount = o.optString("wxAccount", Config.DEFAULT_WECHAT_ACCOUNT),
                alipayAccount = o.optString("aliAccount", Config.DEFAULT_ALIPAY_ACCOUNT),
                accountsSeedV2 = o.optBoolean("accountsSeedV2", false),
                syncMillis = o.optLong("syncMillis", 0),
                syncCount = o.optInt("syncCount", 0),
                syncIncomeCategoryCount = o.optInt("syncIncomeCategoryCount", 0),
                syncExpenseCategoryCount = o.optInt("syncExpenseCategoryCount", 0),
                syncStage = o.optString("syncStage", ""),
                syncChannel = o.optString("syncChannel", ""),
                syncAttemptMillis = o.optLong("syncAttemptMillis", 0),
                categories = if (cats.isEmpty()) Config.DEFAULT_CATEGORIES else cats,
                incomeCategories =
                    if (incomeCats.isEmpty()) Config.DEFAULT_INCOME_CATEGORIES else incomeCats,
                merchantMemory = mm,
            )
        } catch (t: Throwable) {
            Config()
        }
    }

    // ---------- 设置 App 侧（镜像偏好，同进程直读直写） ----------

    fun read(context: Context): Config {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CONFIG, null)
        var config = fromJson(raw)
        // 账户种子一次性补齐（v1.11.35 口径，v1.11.39 搬到
        // 分组上）：旧存档缺失的默认账户名补进「常用」分组
        // （没有就落到第一个手动分组），用户已有的账户、顺
        // 序与默认账户选择一概不动；补过一次后打标记，用户
        // 之后删掉的账户不会被塞回来。老存档（无分组键）也
        // 借这次落盘顺手写成新格式。
        val legacyArchive = raw != null && !raw.contains("\"accountGroups\"")
        if (!config.accountsSeedV2) {
            val missing = Config.DEFAULT_ACCOUNTS.filter { it !in config.accounts }
            if (missing.isNotEmpty()) {
                config = config.copy(accountGroups = appendToManualGroup(config.accountGroups, missing))
            }
            config = config.copy(accountsSeedV2 = true)
            save(context, config)
        } else if (legacyArchive) {
            save(context, config)
        }
        return config
    }

    /** 把账户名追加进「常用」分组；没有「常用」时用第一个手动分组，再没有就新建「常用」。 */
    private fun appendToManualGroup(
        groups: List<AccountGroup>,
        names: List<String>,
    ): List<AccountGroup> {
        if (names.isEmpty()) return groups
        val target = groups.indexOfFirst { it.name == Config.LEGACY_GROUP_NAME && !it.synced }
            .takeIf { it >= 0 }
            ?: groups.indexOfFirst { !it.synced }
        if (target < 0) return groups + AccountGroup(Config.LEGACY_GROUP_NAME, names)
        return groups.mapIndexed { i, g ->
            if (i == target) g.copy(accounts = g.accounts + names.filter { it !in g.accounts }) else g
        }
    }

    // ---------- 小星账户同步（v1.11.39，Provider 落点） ----------

    /** 同步尝试心跳（v1.0.9）：只记最近一次尝试时刻，设置页据此判断探针有没有跑起来。 */
    fun applySyncAttempt(context: Context) {
        val c = read(context)
        save(context, c.copy(syncAttemptMillis = System.currentTimeMillis()))
    }

    /** 同步失败只记环节：旧的同步数据与手动清单都保留，设置页状态行据此显示未同步原因。 */
    fun applySyncFailure(context: Context, stage: String) {
        val c = read(context)
        if (c.syncStage != stage) save(context, c.copy(syncStage = stage))
    }

    /**
     * 同步成功合并：[synced] 是小星里读回的分组（以小星为
     * 准，整组替换上一次的同步分组）；手动分组保留，但与
     * 同步账户同名的手动条目让位（同一个账户只在一处出
     * 现，它现在归到小星的真实分组里），因此变空的手动分
     * 组随之去掉。默认账户若被合并挪走，按「微信钱包/支付
     * 宝优先、否则第一个账户」重新指认。
     *
     * 分类同轮合并（[syncedExpense]/[syncedIncome]，小星
     * 真实分类树）：与现有分类取并集——只把缺失的对追加
     * 到清单尾部，绝不删用户手改/默认的分类（小星里删掉
     * 的分类在模块里留着无害，确认窗搜得到、选了小星拒
     * 收时用户自己删）；尾部追加同时保住商户记忆的下标
     * 不串位。分类没读通的那轮两参为空，现有分类与计数
     * 一概不动。
     */
    fun applySyncedAccounts(
        context: Context,
        synced: List<AccountGroup>,
        channel: String,
        syncedExpense: List<CategoryPair> = emptyList(),
        syncedIncome: List<CategoryPair> = emptyList(),
    ): Config {
        val c = read(context)
        val syncedNames = synced.flatMap { it.accounts }.toSet()
        val manual = c.accountGroups
            .filter { !it.synced }
            .map { g -> g.copy(accounts = g.accounts.filter { it !in syncedNames }) }
            .filter { it.accounts.isNotEmpty() }
        var merged = c.copy(
            accountGroups = synced + manual,
            categories = unionPairs(c.categories, syncedExpense),
            incomeCategories = unionPairs(c.incomeCategories, syncedIncome),
            syncMillis = System.currentTimeMillis(),
            syncCount = syncedNames.size,
            syncIncomeCategoryCount =
                if (syncedIncome.isNotEmpty()) syncedIncome.size else c.syncIncomeCategoryCount,
            syncExpenseCategoryCount =
                if (syncedExpense.isNotEmpty()) syncedExpense.size else c.syncExpenseCategoryCount,
            syncStage = "",
            syncChannel = channel,
        )
        val flat = merged.accounts
        if (merged.wechatAccount !in flat) {
            merged = merged.copy(
                wechatAccount = flat.firstOrNull { it == Config.DEFAULT_WECHAT_ACCOUNT }
                    ?: flat.firstOrNull() ?: merged.wechatAccount,
            )
        }
        if (merged.alipayAccount !in flat) {
            merged = merged.copy(
                alipayAccount = flat.firstOrNull { it == Config.DEFAULT_ALIPAY_ACCOUNT }
                    ?: flat.firstOrNull() ?: merged.alipayAccount,
            )
        }
        save(context, merged)
        return merged
    }

    /** 分类并集：现有清单原样在前，同步回来的缺失对按小星顺序追加到尾部。 */
    private fun unionPairs(
        existing: List<CategoryPair>,
        synced: List<CategoryPair>,
    ): List<CategoryPair> {
        if (synced.isEmpty()) return existing
        val have = existing.toSet()
        val add = synced.filter { it !in have }.distinct()
        return if (add.isEmpty()) existing else existing + add
    }

    /** hook 侧一轮同步送回的全部内容：账户分组 + 收入/支出分类对。 */
    data class SyncedPayload(
        val groups: List<AccountGroup>,
        val expenseCategories: List<CategoryPair>,
        val incomeCategories: List<CategoryPair>,
    )

    /**
     * 解析 hook 侧送回的同步 payload。现行格式是对象：
     * {"accounts":[{"group":"储蓄卡","name":"建设银行储蓄卡"}],
     *  "categories":[{"parent":"生活费","child":"生活费","income":true}]}
     * 顺序即小星顺序。老格式（纯账户数组）照样认，分类
     * 视为空——降级兼容，探针与落点版本不一致时不丢账户。
     */
    fun syncedPayloadFromJson(text: String?): SyncedPayload {
        val empty = SyncedPayload(emptyList(), emptyList(), emptyList())
        if (text.isNullOrBlank()) return empty
        return try {
            val trimmed = text.trim()
            val accountsArr: JSONArray?
            val categoriesArr: JSONArray?
            if (trimmed.startsWith("[")) {
                accountsArr = JSONArray(trimmed)
                categoriesArr = null
            } else {
                val root = JSONObject(trimmed)
                accountsArr = root.optJSONArray("accounts")
                categoriesArr = root.optJSONArray("categories")
            }
            val order = ArrayList<String>()
            val byGroup = LinkedHashMap<String, ArrayList<String>>()
            if (accountsArr != null) {
                for (i in 0 until accountsArr.length()) {
                    val o = accountsArr.optJSONObject(i) ?: continue
                    val group = o.optString("group").ifBlank { "未分组" }
                    val name = o.optString("name")
                    if (name.isBlank()) continue
                    val list = byGroup.getOrPut(group) {
                        order.add(group)
                        ArrayList()
                    }
                    if (name !in list) list.add(name)
                }
            }
            val expense = ArrayList<CategoryPair>()
            val income = ArrayList<CategoryPair>()
            if (categoriesArr != null) {
                for (i in 0 until categoriesArr.length()) {
                    val o = categoriesArr.optJSONObject(i) ?: continue
                    val child = o.optString("child")
                    if (child.isBlank()) continue
                    val parent = o.optString("parent").ifBlank { child }
                    val pair = CategoryPair(parent, child)
                    val target = if (o.optBoolean("income", false)) income else expense
                    if (pair !in target) target.add(pair)
                }
            }
            SyncedPayload(
                order.map { AccountGroup(it, byGroup[it].orEmpty(), synced = true) },
                expense,
                income,
            )
        } catch (t: Throwable) {
            empty
        }
    }

    fun save(context: Context, config: Config) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_CONFIG, toJson(config)).apply()
    }

    /** 魔方侧是否已有自己的配置数据（迁移判定用：有就不迁、绝不覆盖）。 */
    fun hasOwnData(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .contains(KEY_CONFIG)

    /** 原样落盘一份 config JSON（迁移导入用，调用方已校验可解析）。 */
    fun saveRaw(context: Context, json: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_CONFIG, json).apply()
    }

    // ---------- hook 侧（支付进程）：缓存 + 异步刷新 ----------

    @Volatile
    private var cached: Config? = null

    @Volatile
    private var refreshing = false

    /**
     * 只读缓存，不阻塞。缓存为空时触发一次异步刷新并返回默认
     * 配置——首笔支付可能赶在刷新前，默认配置（全开）保证不漏，
     * 账户/分类在确认窗里还能改。
     */
    fun fetchCached(context: Context): Config {
        val c = cached
        if (c == null) {
            refreshAsync(context)
            return Config()
        }
        return c
    }

    fun refreshAsync(context: Context) {
        if (refreshing) return
        refreshing = true
        val appCtx = context.applicationContext ?: context
        Thread {
            try {
                val uri = Uri.parse("content://$PROVIDER_AUTHORITY")
                val bundle: Bundle? = appCtx.contentResolver.call(uri, PROVIDER_METHOD_GET, null, null)
                val text = bundle?.getString(PROVIDER_EXTRA_CONFIG)
                if (text != null) cached = fromJson(text)
            } catch (t: Throwable) {
                // Provider 还没就绪（模块刚装/宿主刚启动）时静默，
                // 下次进程启动或下一次刷新再试。
            } finally {
                refreshing = false
            }
        }.apply { isDaemon = true; name = "xa-config-refresh" }.start()
    }
}
