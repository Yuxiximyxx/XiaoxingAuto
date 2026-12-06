package io.github.yuxiximyxx.xiaoxingauto

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.WindowManager
import android.widget.Toast
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 确认窗的宿主进程内直弹（v1.0.8，按小乐反馈「弹窗先跳模块
 * 页面再弹出，改成直接弹出」）：宿主（微信/支付宝）有前台
 * Activity 时，用那个 Activity 的 context 直接 show 一个
 * 全屏透明 Dialog，里面装与 [ConfirmActivity] 同一份
 * [ConfirmSheet]——不启 Activity、不切任务，卡片直接浮在
 * 账单页/聊天页上。宿主不在前台（没有可用 Activity）时不走
 * 这里，由 [ConfirmLauncher] 回落旧的 Activity/全屏通知
 * 路径。
 *
 * 落地细节：
 * - Compose 在非 ComponentActivity 宿主里跑需要自备
 *   Lifecycle/ViewModelStore/SavedState 三个 Owner 并挂到
 *   ComposeView 的 ViewTree 上（见 [DialogOwners]），手动
 *   驱动生命周期；宿主 Activity 不管是不是 AppCompat 都通用。
 * - UI 不引用模块的 drawable 资源（Miuix 主题是代码驱动的），
 *   ComposeView 直接用宿主 Activity 的 context；模块类本身
 *   由模块 ClassLoader 在宿主进程内加载，这是 Xposed 机制
 *   自带的能力。
 * - 权威去重仍在模块进程：先经 [RemoteConfirmStore] 预检，
 *   被抑制就不弹；shown/booked/cancelled 标记、商户记忆、
 *   入账通知也都经它回模块进程执行，本类只负责 UI 与拉起
 *   Scheme。提交后在宿主内补一个 Toast「已记账 ¥X」作即时
 *   反馈——通知权限没开时也看得见（反馈 3 的兜底）。
 * - 同一进程同时只允许一个确认 Dialog（busy 守卫）：双通道
 *   几乎同时命中时，后到的直接放弃，进程内去重与落盘
 *   shown 窗口本来也会拦下它。
 */
object ConfirmDialog {

    /** 主线程读写：请求中或展示中为 true，防叠窗。 */
    private var busy = false

    /** 占用中的宿主 Activity：它要是被销毁了，Dialog 随窗口一起消失、dismiss 回调可能不触发，守卫靠它自愈。 */
    private var busyHost: WeakReference<Activity>? = null

    /**
     * 请求直弹。去重预检是异步的：放行才真正 show；被抑制
     * 只记日志；show 本身抛异常时调 [fallback] 回落旧路径。
     * 调用方一旦把请求交进来就视为已处理（抑制也是处理）。
     */
    fun requestShow(
        activity: Activity,
        source: String,
        type: String,
        amount: Double,
        merchant: String,
        timeMillis: Long,
        channel: String,
        fallback: () -> Unit,
    ) {
        if (busy) {
            val host = busyHost?.get()
            if (host == null || host.isDestroyed) {
                // 上一个宿主已经没了，它的 Dialog 必然已随窗口
                // 消失，守卫直接解除，别把整个进程卡死
                busy = false
                busyHost = null
            } else {
                DiagLog.log(activity, "confirm", "已有确认 Dialog 在处理，跳过本次：$type ¥$amount $merchant")
                return
            }
        }
        busy = true
        busyHost = WeakReference(activity)
        val pageChannel = channel == ConfirmActivity.CHANNEL_PAGE
        RemoteConfirmStore.checkSuppress(
            activity, type, amount, merchant, timeMillis, pageChannel,
        ) { reason ->
            if (reason != null) {
                busy = false
                busyHost = null
                DiagLog.log(
                    activity, "confirm",
                    "抑制弹窗（Dialog 直弹）：$reason（$type ¥$amount $merchant，通道 $channel）",
                )
                return@checkSuppress
            }
            try {
                showInternal(activity, source, type, amount, merchant, timeMillis, channel)
            } catch (t: Throwable) {
                busy = false
                busyHost = null
                DiagLog.log(activity, "confirm", "Dialog 直弹失败，回落旧路径: $t")
                fallback()
            }
        }
    }

    private fun showInternal(
        activity: Activity,
        source: String,
        type: String,
        amount: Double,
        merchant: String,
        timeMillis: Long,
        channel: String,
    ) {
        val pageChannel = channel == ConfirmActivity.CHANNEL_PAGE
        val config = ConfigStore.fetchCached(activity)
        val timeLabel = if (pageChannel) {
            "时间：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(timeMillis))}（账单时间）"
        } else {
            "时间：现在（点记账的时刻）"
        }

        val owners = DialogOwners()
        owners.savedStateController.performRestore(null)
        owners.registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)

        var submitted = false
        var dialog: Dialog? = null

        val composeView = ComposeView(activity)
        composeView.setViewTreeLifecycleOwner(owners)
        composeView.setViewTreeViewModelStoreOwner(owners)
        composeView.setViewTreeSavedStateRegistryOwner(owners)
        composeView.setContent {
            val dark = isSystemInDarkTheme()
            val controller = remember(dark) {
                ThemeController(if (dark) ColorSchemeMode.Dark else ColorSchemeMode.Light)
            }
            MiuixTheme(controller = controller) {
                ConfirmSheet(
                    config = config,
                    source = source,
                    type0 = type,
                    amount0 = amount,
                    merchant = merchant,
                    timeLabel = timeLabel,
                    onCancel = { dialog?.dismiss() },
                    onSubmit = { t, amt, category, account, remark ->
                        val uri = ConfirmFlow.buildSchemeUri(
                            t, amt, category, account, remark, merchant, timeMillis,
                        )
                        try {
                            activity.startActivity(Intent(Intent.ACTION_VIEW, uri))
                        } catch (e: Throwable) {
                            Toast.makeText(activity, ConfirmFlow.SCHEME_FAIL_HINT, Toast.LENGTH_LONG)
                                .show()
                            return@ConfirmSheet
                        }
                        submitted = true
                        // 去重按原始识别值记 booked（与 ConfirmActivity 同口径）
                        RemoteConfirmStore.mark(
                            activity, "booked", type, amount, merchant, timeMillis, pageChannel,
                        )
                        // 商户记忆只记支出（下标是支出清单的，见 Config 注释）
                        if (t == "支出" && category != null &&
                            merchant.isNotBlank() && merchant != "未知商户"
                        ) {
                            val idx = config.categories.indexOf(category)
                            if (idx >= 0) RemoteConfirmStore.saveMerchant(activity, merchant, idx)
                        }
                        val amountText = ConfirmFlow.formatAmount(amt)
                        RemoteConfirmStore.notifyBooked(
                            activity, t, amountText, category, account, merchant,
                        )
                        DiagLog.log(
                            activity, "confirm",
                            "已记账（Dialog）：$t ¥$amountText $merchant（$account）",
                        )
                        // 即时反馈兜底：不依赖通知权限，宿主内直接可见
                        Toast.makeText(activity, "已记账 ¥$amountText", Toast.LENGTH_SHORT).show()
                        dialog?.dismiss()
                    },
                )
            }
        }

        val d = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar)
        dialog = d
        d.setContentView(composeView)
        d.window?.apply {
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
            )
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        d.setOnDismissListener {
            runCatching { owners.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE) }
            runCatching { owners.registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP) }
            runCatching { owners.registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY) }
            runCatching { owners.viewModelStore.clear() }
            if (!submitted) {
                RemoteConfirmStore.mark(
                    activity, "cancelled", type, amount, merchant, timeMillis, pageChannel,
                )
                DiagLog.log(activity, "confirm", "已取消（Dialog）：$type ¥$amount $merchant")
            }
            busy = false
            busyHost = null
        }
        d.show()
        owners.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        owners.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        RemoteConfirmStore.mark(activity, "shown", type, amount, merchant, timeMillis, pageChannel)
        DiagLog.log(activity, "confirm", "Dialog 直弹已展示：$type ¥$amount $merchant（通道 $channel）")
    }

    /**
     * Compose 在普通 Activity（非 ComponentActivity）里跑所需
     * 的三个 Owner：微信/支付宝的页面基类五花八门，不能指望
     * 宿主自己提供。生命周期由 [showInternal] 与 Dialog 的
     * dismiss 回调手动推进。
     */
    private class DialogOwners : LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
        override val viewModelStore = ViewModelStore()
        val savedStateController: SavedStateRegistryController =
            SavedStateRegistryController.create(this)
        override val savedStateRegistry: SavedStateRegistry
            get() = savedStateController.savedStateRegistry
    }
}

