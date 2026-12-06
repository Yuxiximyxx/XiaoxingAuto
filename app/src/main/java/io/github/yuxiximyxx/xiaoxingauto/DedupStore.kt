package io.github.yuxiximyxx.xiaoxingauto

import android.content.Context
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

/**
 * 确认窗的落盘去重（本应用进程，通知通道与账单页通道共用同一
 * 套）：所有触发最终都 funnel 到 ConfirmActivity，这里是唯一
 * 权威。键 = 类型|金额|商户，每键存一条 {账单时间, 状态, 时刻}：
 *
 * - 同一笔的判定：键相同且账单时间相差 ≤10 分钟（通知通道的
 *   时间是触发时刻、账单页通道是交易时间，两者差几秒到几分
 *   钟，靠这个容差对齐成同一笔）；
 * - booked（已点记账）：24 小时内不再弹——同一笔只让记一次；
 * - cancelled（弹窗被取消/划掉）：1 小时内不再弹，防骚扰；
 * - shown（窗口正在展示）：通知通道 120 秒内不再重复拉起
 *   （防双通道几乎同时触发时叠窗）；账单页通道放长到 1
 *   小时（同一账单页反复进出不重弹）。
 *
 * 条目 24 小时后自动清理。已知取舍：同商户同金额、间隔不到
 * 10 分钟的两笔真实账单会被当成同一笔（与 v1.0.0 的进程内
 * 去重口径一致）。
 */
object DedupStore {

    private const val PREFS_NAME = "xiaoxingauto_dedup_store"
    private const val KEY_ENTRIES = "entries"

    private const val STATE_SHOWN = "shown"
    private const val STATE_BOOKED = "booked"
    private const val STATE_CANCELLED = "cancelled"

    private const val SAME_BILL_TOLERANCE_MS = 10 * 60_000L
    private const val BOOKED_WINDOW_MS = 24 * 3600_000L
    private const val CANCELLED_WINDOW_MS = 3600_000L
    private const val SHOWN_WINDOW_MS = 120_000L
    private const val PRUNE_AGE_MS = 24 * 3600_000L

    private data class Entry(val billTime: Long, val state: String, val at: Long)

    fun keyOf(type: String, amount: Double, merchant: String): String =
        "$type|${String.format(Locale.US, "%.2f", amount)}|$merchant"

    /**
     * 返回非 null = 应抑制（值是原因，供日志）；null = 放行。
     * [pageChannel] 时 shown 的抑制窗口放长到 1 小时：账单页
     * 反复进出靠它兜底（hook 进程内还有一层 1 小时去重，宿主
     * 进程重启后靠这里）；通知通道维持 120 秒（防叠窗即可，
     * 支付 App 重发通知的间隔远小于这个数）。
     */
    fun suppressReason(
        context: Context,
        type: String,
        amount: Double,
        merchant: String,
        billTime: Long,
        pageChannel: Boolean = false,
    ): String? {
        val now = System.currentTimeMillis()
        val entries = load(context)
        val e = entries[keyOf(type, amount, merchant)] ?: return null
        if (abs(e.billTime - billTime) > SAME_BILL_TOLERANCE_MS) return null
        val shownWindow = if (pageChannel) CANCELLED_WINDOW_MS else SHOWN_WINDOW_MS
        return when (e.state) {
            STATE_BOOKED -> if (now - e.at < BOOKED_WINDOW_MS) "这笔已记过账" else null
            STATE_CANCELLED -> if (now - e.at < CANCELLED_WINDOW_MS) "这笔刚被取消" else null
            STATE_SHOWN -> if (now - e.at < shownWindow) "确认窗已在展示" else null
            else -> null
        }
    }

    fun markShown(context: Context, type: String, amount: Double, merchant: String, billTime: Long) =
        mark(context, type, amount, merchant, billTime, STATE_SHOWN)

    fun markBooked(context: Context, type: String, amount: Double, merchant: String, billTime: Long) =
        mark(context, type, amount, merchant, billTime, STATE_BOOKED)

    fun markCancelled(context: Context, type: String, amount: Double, merchant: String, billTime: Long) =
        mark(context, type, amount, merchant, billTime, STATE_CANCELLED)

    private fun mark(
        context: Context,
        type: String,
        amount: Double,
        merchant: String,
        billTime: Long,
        state: String,
    ) {
        val entries = load(context)
        entries[keyOf(type, amount, merchant)] =
            Entry(billTime, state, System.currentTimeMillis())
        save(context, entries)
    }

    private fun load(context: Context): MutableMap<String, Entry> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ENTRIES, null)
        val out = HashMap<String, Entry>()
        if (raw.isNullOrBlank()) return out
        try {
            val o = JSONObject(raw)
            val now = System.currentTimeMillis()
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = o.optJSONObject(k) ?: continue
                val at = v.optLong("at", 0L)
                if (now - at >= PRUNE_AGE_MS) continue // 顺带清理过期条目
                out[k] = Entry(v.optLong("bill", 0L), v.optString("state", STATE_SHOWN), at)
            }
        } catch (t: Throwable) {
            // 存量损坏就当空表，去重失效一轮也比崩溃强
        }
        return out
    }

    private fun save(context: Context, entries: Map<String, Entry>) {
        try {
            val o = JSONObject()
            for ((k, e) in entries) {
                o.put(
                    k,
                    JSONObject()
                        .put("bill", e.billTime)
                        .put("state", e.state)
                        .put("at", e.at),
                )
            }
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putString(KEY_ENTRIES, o.toString()).apply()
        } catch (t: Throwable) {
            // 同上，静默
        }
    }
}
