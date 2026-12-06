package io.github.yuxiximyxx.xiaoxingauto

/**
 * 控制中心磁贴「账单识别」与 hook 侧之间的应答桥（v1.11.36，
 * 只在模块进程内用）：磁贴点下时调 [beginRequest] 记下时刻
 * 并向微信/支付宝发广播；哪个宿主正处在前台，它的 hook 侧
 * 接收器会经 [XiaoxingConfigProvider] 的 call("manual_ack")
 * 回来调 [noteForegroundAck]。磁贴延迟一小会儿后看
 * [hasForegroundAckSince]：有应答说明前台宿主已接手（它自己
 * 会弹确认窗或 Toast 说明原因），磁贴保持安静；没应答说明
 * 两个宿主都不在前台（或进程没起来），磁贴自己补一条
 * 「未检测到账单页」的兜底 Toast，不让点击石沉大海。
 *
 * 磁贴与 Provider 都在模块主进程，这份状态用内存变量即可，
 * 不落盘。
 */
object ManualScanBridge {

    @Volatile
    private var requestStartedAt: Long = 0L

    @Volatile
    private var lastAckAt: Long = 0L

    @Volatile
    private var lastAckSource: String = ""

    fun beginRequest() {
        requestStartedAt = System.currentTimeMillis()
    }

    fun noteForegroundAck(source: String) {
        lastAckAt = System.currentTimeMillis()
        lastAckSource = source
    }

    /** 本次请求发出后，是否有前台宿主应答过。 */
    fun hasForegroundAckSinceRequest(): Boolean =
        requestStartedAt > 0L && lastAckAt >= requestStartedAt
}
