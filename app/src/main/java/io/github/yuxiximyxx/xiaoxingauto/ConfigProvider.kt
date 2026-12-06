package io.github.yuxiximyxx.xiaoxingauto

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle

/**
 * 配置 Provider（荣耀工具箱 v1.6.5 起的已验范式）：hook 所在
 * 进程（微信/支付宝）跨进程办事的通道。数据都落在模块进程
 * 自己的存储里（设置页写的镜像偏好、[DedupStore] 的去重表、
 * [LogStore] 的日志文件），Provider 在本应用进程内执行。
 *
 * 对外开的 call 方法：
 * - call("get")：读配置（序列化后供出）；
 * - call("log")：hook 侧把诊断日志行（arg）送回来落盘；
 * - call("dedup_check") / call("dedup_mark")（v1.0.8）：确认
 *   窗改在宿主进程 Dialog 直弹后，落盘去重的预检与标记回
 *   这里执行——去重表只有这一份权威，两个出窗形态共用；
 * - call("merchant")（v1.0.8）：商户→分类记忆回写（记忆存
 *   在配置镜像里，宿主进程拿自己的 context 写会写进宿主
 *   的偏好文件，必须回这里）；
 * - call("booked")（v1.0.8）：入账通知回这里发——通知的
 *   权限与开关都是模块自己的，在宿主进程发会挂在宿主名下。
 * 只收结构化字段，不提供任意读写。
 */
class ConfigProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        return when (method) {
            ConfigStore.PROVIDER_METHOD_GET -> Bundle().apply {
                putString(
                    ConfigStore.PROVIDER_EXTRA_CONFIG,
                    ConfigStore.toJson(ConfigStore.read(ctx)),
                )
            }
            ConfigStore.PROVIDER_METHOD_LOG -> {
                if (!arg.isNullOrBlank()) LogStore.append(ctx, arg)
                null
            }
            ConfigStore.PROVIDER_METHOD_DEDUP_CHECK -> {
                val b = extras ?: return null
                val type = b.getString(ConfigStore.KEY_TYPE) ?: return null
                val reason = DedupStore.suppressReason(
                    ctx,
                    type,
                    b.getDouble(ConfigStore.KEY_AMOUNT),
                    b.getString(ConfigStore.KEY_MERCHANT) ?: "",
                    b.getLong(ConfigStore.KEY_BILL_TIME),
                    pageChannel = b.getBoolean(ConfigStore.KEY_PAGE_CHANNEL),
                )
                Bundle().apply {
                    if (reason != null) putString(ConfigStore.PROVIDER_EXTRA_SUPPRESS, reason)
                }
            }
            ConfigStore.PROVIDER_METHOD_DEDUP_MARK -> {
                val b = extras
                val type = b?.getString(ConfigStore.KEY_TYPE)
                if (b != null && type != null) {
                    val amount = b.getDouble(ConfigStore.KEY_AMOUNT)
                    val merchant = b.getString(ConfigStore.KEY_MERCHANT) ?: ""
                    val billTime = b.getLong(ConfigStore.KEY_BILL_TIME)
                    when (arg) {
                        "shown" -> DedupStore.markShown(ctx, type, amount, merchant, billTime)
                        "booked" -> DedupStore.markBooked(ctx, type, amount, merchant, billTime)
                        "cancelled" -> DedupStore.markCancelled(ctx, type, amount, merchant, billTime)
                    }
                }
                null
            }
            ConfigStore.PROVIDER_METHOD_MERCHANT -> {
                val merchant = extras?.getString(ConfigStore.KEY_MERCHANT)
                val idx = extras?.getInt(ConfigStore.KEY_INDEX, -1) ?: -1
                if (!merchant.isNullOrBlank() && idx >= 0) {
                    val c = ConfigStore.read(ctx)
                    ConfigStore.save(
                        ctx,
                        c.copy(merchantMemory = c.merchantMemory + (merchant to idx)),
                    )
                }
                null
            }
            ConfigStore.PROVIDER_METHOD_BOOKED -> {
                val parent = extras?.getString(ConfigStore.KEY_PARENT)
                val child = extras?.getString(ConfigStore.KEY_CHILD)
                val category = if (!parent.isNullOrBlank() && !child.isNullOrBlank()) {
                    CategoryPair(parent, child)
                } else {
                    null
                }
                BookNotifier.show(
                    ctx,
                    extras?.getString(ConfigStore.KEY_TYPE) ?: "支出",
                    extras?.getString(ConfigStore.KEY_AMOUNT_TEXT) ?: "",
                    category,
                    extras?.getString(ConfigStore.KEY_ACCOUNT) ?: "",
                    extras?.getString(ConfigStore.KEY_MERCHANT) ?: "",
                )
                null
            }
            else -> null
        }
    }

    override fun query(
        uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int = 0
}
