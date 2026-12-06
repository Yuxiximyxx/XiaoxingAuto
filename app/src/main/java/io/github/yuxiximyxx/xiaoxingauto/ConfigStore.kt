package io.github.yuxiximyxx.xiaoxingauto

import android.content.Context
import android.net.Uri
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject

/** 一对分类：[parent] 大类、[child] 小类（小类必须在小星记账里已存在）。 */
data class CategoryPair(val parent: String, val child: String)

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
 * - [ConfigProvider] 在本应用进程内读同一份镜像，序列化成 JSON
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
    val accounts: List<String> = DEFAULT_ACCOUNTS,
    val wechatAccount: String = DEFAULT_ACCOUNTS[0],
    val alipayAccount: String = DEFAULT_ACCOUNTS[1],
    /** 支出分类（大类-小类对，摊平存储，顺序即两级树的顺序）。 */
    val categories: List<CategoryPair> = DEFAULT_CATEGORIES,
    /** 收入分类（v1.0.8 新增）：与支出分开维护，确认窗按收支方向切换。 */
    val incomeCategories: List<CategoryPair> = DEFAULT_INCOME_CATEGORIES,
    /** 商户名 → 分类的下标（支出 categories 列表内），-1 表示无记忆。 */
    val merchantMemory: Map<String, Int> = emptyMap(),
) {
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

        val DEFAULT_ACCOUNTS = listOf("微信钱包", "支付宝", "现金")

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
    // ConfigProvider 的 call 完成，hook 侧客户端见
    // RemoteConfirmStore。
    const val PROVIDER_METHOD_DEDUP_CHECK = "dedup_check"
    const val PROVIDER_METHOD_DEDUP_MARK = "dedup_mark"
    const val PROVIDER_METHOD_MERCHANT = "merchant"
    const val PROVIDER_METHOD_BOOKED = "booked"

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

    // ---------- 序列化 ----------

    fun toJson(c: Config): String {
        val o = JSONObject()
        o.put("enabled", c.enabled)
        o.put("wechat", c.wechatEnabled)
        o.put("alipay", c.alipayEnabled)
        o.put("billPage", c.billPageEnabled)
        o.put("accounts", JSONArray(c.accounts))
        o.put("wxAccount", c.wechatAccount)
        o.put("aliAccount", c.alipayAccount)
        o.put("categories", pairsToJson(c.categories))
        o.put("incomeCategories", pairsToJson(c.incomeCategories))
        val mm = JSONObject()
        for ((k, v) in c.merchantMemory) mm.put(k, v)
        o.put("merchant", mm)
        return o.toString()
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
            Config(
                enabled = o.optBoolean("enabled", true),
                wechatEnabled = o.optBoolean("wechat", true),
                alipayEnabled = o.optBoolean("alipay", true),
                billPageEnabled = o.optBoolean("billPage", true),
                accounts = if (accounts.isEmpty()) Config.DEFAULT_ACCOUNTS else accounts,
                wechatAccount = o.optString("wxAccount", Config.DEFAULT_ACCOUNTS[0]),
                alipayAccount = o.optString("aliAccount", Config.DEFAULT_ACCOUNTS[1]),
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
        return fromJson(raw)
    }

    fun save(context: Context, config: Config) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_CONFIG, toJson(config)).apply()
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
