package io.github.yuxiximyxx.xiaoxingauto

import android.content.Context
import android.net.Uri
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject

/** 一对分类：[parent] 大类、[child] 小类（小类必须在小星记账里已存在）。 */
data class CategoryPair(val parent: String, val child: String)

/**
 * 模块配置：总开关、微信/支付宝分开关、账户清单与两边默认账户、
 * 常用分类（大类-小类对）清单、商户→分类记忆。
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
    val categories: List<CategoryPair> = DEFAULT_CATEGORIES,
    /** 商户名 → 分类的下标（categories 列表内），-1 表示无记忆。 */
    val merchantMemory: Map<String, Int> = emptyMap(),
) {
    fun categoryForMerchant(merchant: String): CategoryPair? {
        val idx = merchantMemory[merchant] ?: return null
        return categories.getOrNull(idx)
    }

    fun accountFor(source: String): String =
        if (source == SOURCE_ALIPAY) alipayAccount else wechatAccount

    companion object {
        const val SOURCE_WECHAT = "wechat"
        const val SOURCE_ALIPAY = "alipay"

        val DEFAULT_ACCOUNTS = listOf("微信钱包", "支付宝", "现金")
        val DEFAULT_CATEGORIES = listOf(
            CategoryPair("餐饮", "正餐"),
            CategoryPair("餐饮", "饮料"),
            CategoryPair("交通", "打车"),
            CategoryPair("交通", "公交地铁"),
            CategoryPair("购物", "日用品"),
            CategoryPair("购物", "网购"),
            CategoryPair("娱乐", "游戏"),
            CategoryPair("居家", "水电费"),
            CategoryPair("医疗", "药品"),
            CategoryPair("其他", "其他"),
        )
    }
}

object ConfigStore {

    const val PREFS_NAME = "xiaoxingauto_settings"
    private const val KEY_CONFIG = "config_json"

    const val PROVIDER_AUTHORITY = "io.github.yuxiximyxx.xiaoxingauto.config"
    const val PROVIDER_METHOD_GET = "get"
    const val PROVIDER_METHOD_LOG = "log"
    const val PROVIDER_EXTRA_CONFIG = "config"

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
        val cats = JSONArray()
        for (p in c.categories) {
            cats.put(JSONArray().put(p.parent).put(p.child))
        }
        o.put("categories", cats)
        val mm = JSONObject()
        for ((k, v) in c.merchantMemory) mm.put(k, v)
        o.put("merchant", mm)
        return o.toString()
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
            val cats = ArrayList<CategoryPair>()
            val catArr = o.optJSONArray("categories")
            if (catArr != null) {
                for (i in 0 until catArr.length()) {
                    val pair = catArr.optJSONArray(i) ?: continue
                    val parent = pair.optString(0)
                    val child = pair.optString(1)
                    if (parent.isNotBlank() && child.isNotBlank()) {
                        cats.add(CategoryPair(parent, child))
                    }
                }
            }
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
