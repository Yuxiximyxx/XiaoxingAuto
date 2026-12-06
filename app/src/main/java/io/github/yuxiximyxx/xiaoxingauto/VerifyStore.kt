package io.github.yuxiximyxx.xiaoxingauto

import android.content.Context

/**
 * 落账回查的待办存储（v1.0.9，只在模块进程内用）：确认窗提交、
 * Scheme 投递出去之后，把这笔的金额/类型/提交时刻记一笔
 * 「待回查」；小星进程里的只读探针（[XiaoxingAccountSync]）
 * 之后经 [ConfigProvider] 的 call("verify_get") 取走，在小星
 * 账本（DetailEntity）里只读核对有没有同金额、时间相近的
 * 一条，再经 call("verify_result") 报回。模块侧把结果落
 * [verify] 诊断日志——投递成功不再等于自称「已记账」，
 * 小星里到底有没有这笔账，以回查结果为准。
 *
 * 只留最近一笔：回查是尽力而为的抽查通道，不是账本；旧的
 * 待回查被新的一笔覆盖即可。待回查只在 2 小时内有效（见
 * [XiaoxingAccountSync] 取走时的时效判断在探针侧做）。
 */
object VerifyStore {

    private const val PREFS_NAME = "xiaoxingauto_verify"
    private const val KEY_AMOUNT = "amount"
    private const val KEY_TYPE = "type"
    private const val KEY_TIME = "time"

    data class Pending(val amount: Double, val type: String, val timeMillis: Long)

    fun put(context: Context, amount: Double, type: String, timeMillis: Long) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_AMOUNT, amount.toString())
            .putString(KEY_TYPE, type)
            .putLong(KEY_TIME, timeMillis)
            .apply()
    }

    fun get(context: Context): Pending? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val time = prefs.getLong(KEY_TIME, 0L)
        if (time <= 0L) return null
        val amount = prefs.getString(KEY_AMOUNT, null)?.toDoubleOrNull() ?: return null
        val type = prefs.getString(KEY_TYPE, null) ?: return null
        return Pending(amount, type, time)
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
    }
}
