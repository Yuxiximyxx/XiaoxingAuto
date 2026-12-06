package io.github.yuxiximyxx.xiaoxingauto

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast

/**
 * 控制中心「账单识别」磁贴（v1.11.36，小乐点名）：用户在
 * 微信/支付宝账单页下拉控制中心点它，主动触发对当前前台
 * 页面的账单识别，补自动扫描只在页面打开时跑一轮的盲区
 * （页面停久了、或自动那轮没赶上渲染）。
 *
 * 链路：磁贴在模块进程里，只能发信号——向两个宿主包各发
 * 一条显式广播（[ConfigStore.ACTION_MANUAL_SCAN]），hook 侧
 * 在宿主进程内注册的接收器（签名权限守门）收到后判断自己
 * 是不是前台应用：是前台才应答（经 Provider 的
 * call("manual_ack") 回到本进程的 [ManualScanBridge]）并跑
 * 捕获；不在前台的宿主保持沉默。磁贴延迟 [ACK_WAIT_MS] 后
 * 查应答：有应答就什么都不做（前台宿主会弹确认窗，或用
 * Toast 说明没命中/未开启）；没应答说明两个宿主都不在
 * 前台，磁贴自己 Toast 一条「未检测到账单页」，保证点了
 * 必有反应。
 *
 * 注意：第三方磁贴要用户自己在控制中心编辑界面把「账单
 * 识别」加进去才看得见（系统规矩，代码替不了），小星子页
 * 里有一行说明指引。
 */
class BillScanTileService : TileService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onStartListening() {
        super.onStartListening()
        // 动作型磁贴（不是开关）：恒为未激活态，标签固定。
        qsTile?.let { tile ->
            tile.label = "账单识别"
            tile.state = Tile.STATE_INACTIVE
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                tile.subtitle = "识别当前账单页"
            }
            tile.updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val appCtx = applicationContext
        ManualScanBridge.beginRequest()
        var sent = 0
        for (pkg in HOST_PACKAGES) {
            try {
                val intent = Intent(ConfigStore.ACTION_MANUAL_SCAN).setPackage(pkg)
                appCtx.sendBroadcast(intent)
                sent++
            } catch (t: Throwable) {
                // 单个宿主发不出去不影响另一个，兜底 Toast 会兜住
            }
        }
        if (sent == 0) {
            toast(appCtx, "未检测到账单页：先打开微信/支付宝的账单页，再点磁贴")
            return
        }
        mainHandler.postDelayed({
            if (!ManualScanBridge.hasForegroundAckSinceRequest()) {
                toast(appCtx, "未检测到账单页：先打开微信/支付宝的账单页，再点磁贴")
            }
        }, ACK_WAIT_MS)
    }

    private fun toast(ctx: android.content.Context, msg: String) {
        try {
            Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
        } catch (t: Throwable) {
            // Toast 也发不出去时只能作罢，不崩磁贴
        }
    }

    companion object {
        private const val ACK_WAIT_MS = 1800L
        private val HOST_PACKAGES = listOf("com.tencent.mm", "com.eg.android.AlipayGphone")
    }
}
