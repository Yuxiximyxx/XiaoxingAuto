package io.github.yuxiximyxx.xiaoxingauto

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * 账户同步「前台活动桥」的落点（v1.0.14）：小星进程探针送回
 * 账户清单的第三通道，也是这台 MagicOS 上唯一带真回执的
 * 通道。
 *
 * 为什么需要它：v1.0.11–v1.0.13 真机实证——模块 App 不在
 * 前台/未运行时，系统层把两条「叫醒模块」的路都挡了：
 * ContentProvider 解析抛 Unknown authority（微信/支付宝/
 * 小星/Twitter 每个进程都复现，模块侧 aapt 验过声明全对）；
 * FLAG_INCLUDE_STOPPED_PACKAGES 广播显示「已投递」却石沉
 * 大海、且没有回执无从分辨。前台调用方显式 startActivity
 * 是系统最难挡的通道：探针运行在正处前台的小星进程里，
 * 同步轮次又正好在 StartupActivity 起来前后，拉起本页时
 * 小星就是前台应用。
 *
 * 形态：透明主题 + 无动画 + noHistory/excludeFromRecents，
 * onCreate 里落盘完立刻 finish，用户至多看到一闪而过的
 * 透明层，不留任何可见页面与最近任务痕迹。
 *
 * 回执：落盘成功后向小星包回发显式广播
 * [ConfigStore.ACTION_SYNC_ACK]（extra 带探针给的
 * [ConfigStore.KEY_SYNC_TOKEN] 暗号），探针侧动态注册的
 * 接收器在小星进程活着时必达、收到才记「已送回」；清单
 * 为空/解析不出时不落盘也不回执，探针超时后走下一通道。
 * 落盘走与 Provider 主通道完全相同的
 * [ConfigStore.applySyncedAccounts]，来源通道记为「活动桥」。
 */
class SyncBridgeActivity : Activity() {

    @Suppress("DEPRECATION") // overridePendingTransition 在新 API 已被 overrideActivityTransition 取代，桥页只求无动画、用旧 API 最省事
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val payload = ConfigStore.syncedPayloadFromJson(
                intent?.getStringExtra(ConfigStore.KEY_SYNC_JSON),
            )
            val groups = payload.groups
            if (groups.isNotEmpty()) {
                val merged = ConfigStore.applySyncedAccounts(
                    this, groups, ConfigStore.CHANNEL_BRIDGE,
                    payload.expenseCategories, payload.incomeCategories,
                )
                // 探针心跳一并补记：清单能经桥送回来就说明
                // 探针活着，与另两个通道的落点口径一致。
                ConfigStore.applySyncAttempt(this)
                LogStore.append(
                    this,
                    "[sync] 小星同步完成（活动桥通道）：${merged.syncCount} 个账户，" +
                        "${groups.size} 个分组（${groups.joinToString("/") { it.name }}）；" +
                        "分类送回收入 ${payload.incomeCategories.size} 对/支出 " +
                        "${payload.expenseCategories.size} 对，合并后收入分类 " +
                        "${merged.incomeCategories.size} 对/支出分类 ${merged.categories.size} 对",
                )
                sendAck(intent?.getStringExtra(ConfigStore.KEY_SYNC_TOKEN))
            } else {
                LogStore.append(this, "[sync] 活动桥收到空的同步清单，已忽略（不回执）")
            }
        } catch (t: Throwable) {
            // 桥页出任何岔子都不许留屏，落盘失败就不回执，
            // 探针超时后会走下一通道/下一轮重试
            runCatching {
                LogStore.append(this@SyncBridgeActivity, "[sync] 活动桥落盘异常（不回执）: $t")
            }
        }
        finish()
        overridePendingTransition(0, 0)
    }

    /** 落盘成功回执：显式广播只发给小星包，探针在小星进程里动态注册接收。 */
    private fun sendAck(token: String?) {
        if (token.isNullOrBlank()) return
        try {
            val ack = Intent(ConfigStore.ACTION_SYNC_ACK).apply {
                setPackage("com.cxincx.xxjz")
                putExtra(ConfigStore.KEY_SYNC_TOKEN, token)
            }
            sendBroadcast(ack)
        } catch (t: Throwable) {
            // 回执发不出去也无妨：探针超时会重试，落盘本身已完成且幂等
        }
    }
}
