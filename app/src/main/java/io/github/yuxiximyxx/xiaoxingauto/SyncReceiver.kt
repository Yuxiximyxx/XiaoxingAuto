package io.github.yuxiximyxx.xiaoxingauto

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 账户同步的广播兜底落点（v1.0.13）：小星进程探针送回账户
 * 清单的第二通道。[ConfigProvider] 是主通道，但模块 App
 * 更新后处于 stopped 状态、还没被打开过时，系统解析不到
 * 它的 Provider——ContentResolver.call 直接抛 Unknown
 * authority（v1.0.11 真机铁证：25 个账户全读到，死在
 * stage=send）。探针侧改走显式广播 +
 * FLAG_INCLUDE_STOPPED_PACKAGES 投递到本接收器（该标志专为
 * 投递给 stopped 应用），不依赖 Provider 解析。
 *
 * 落盘与主通道完全一致：账户清单走同一个
 * [ConfigStore.applySyncedAccounts]、心跳走
 * [ConfigStore.applySyncAttempt]、失败环节走
 * [ConfigStore.applySyncFailure]，设置页看到的状态与
 * Provider 通道成功时没有任何区别。exported 与 Provider
 * 同口径（同步数据只是账户名清单，不含敏感信息）。
 */
class SyncReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ConfigStore.ACTION_SYNC_ACCOUNTS -> {
                val payload = ConfigStore.syncedPayloadFromJson(
                    intent.getStringExtra(ConfigStore.KEY_SYNC_JSON),
                )
                val groups = payload.groups
                if (groups.isEmpty()) {
                    LogStore.append(context, "[sync] 广播兜底通道收到空的同步清单，已忽略")
                    return
                }
                val merged = ConfigStore.applySyncedAccounts(
                    context, groups, ConfigStore.CHANNEL_BROADCAST,
                    payload.expenseCategories, payload.incomeCategories,
                )
                // 探针心跳一并补记：能送回清单就说明探针活着，
                // 设置页的存活判断不该因为主通道不通而误报无心跳
                ConfigStore.applySyncAttempt(context)
                LogStore.append(
                    context,
                    "[sync] 小星同步完成（广播兜底通道）：${merged.syncCount} 个账户，" +
                        "${groups.size} 个分组（${groups.joinToString("/") { it.name }}）；" +
                        "分类送回收入 ${payload.incomeCategories.size} 对/支出 " +
                        "${payload.expenseCategories.size} 对，合并后收入分类 " +
                        "${merged.incomeCategories.size} 对/支出分类 ${merged.categories.size} 对",
                )
            }
            ConfigStore.ACTION_SYNC_ATTEMPT -> {
                ConfigStore.applySyncAttempt(context)
                LogStore.append(context, "[sync] 收到小星进程探针心跳（广播兜底通道）")
            }
            ConfigStore.ACTION_SYNC_FAIL -> {
                val stage = intent.getStringExtra(ConfigStore.KEY_SYNC_STAGE)
                    ?.takeIf { it.isNotBlank() } ?: return
                ConfigStore.applySyncFailure(context, stage)
                LogStore.append(
                    context,
                    "[sync] 小星账户同步未成功，卡在 $stage 环节（广播兜底通道报回）",
                )
            }
        }
    }
}
