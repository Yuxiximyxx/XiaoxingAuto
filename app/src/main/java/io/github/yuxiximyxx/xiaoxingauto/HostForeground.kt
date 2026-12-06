package io.github.yuxiximyxx.xiaoxingauto

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.lang.ref.WeakReference

/**
 * 宿主进程当前前台 Activity 的追踪（v1.0.8）：通知通道命中时
 * 手边只有 NotificationManager 的 context，没有 Activity；
 * 确认窗要在宿主进程内 Dialog 直弹，就得知道现在最前面的
 * 是哪个 Activity。随 [XiaoxingHook] 的 Application.attach
 * 一起装，resumed 时记下、paused/destroyed 时清掉（只清同
 * 一个实例，切页面间隙短暂为空是正常的——那一瞬间命中就
 * 走旧的 Activity/全屏通知路径兜底）。
 */
object HostForeground {

    @Volatile
    private var ref: WeakReference<Activity>? = null

    @Volatile
    private var installed = false

    fun install(app: Application) {
        if (installed) return
        installed = true
        try {
            app.registerActivityLifecycleCallbacks(object :
                Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) {
                    ref = WeakReference(activity)
                }

                override fun onActivityPaused(activity: Activity) {
                    if (ref?.get() === activity) ref = null
                }

                override fun onActivityDestroyed(activity: Activity) {
                    if (ref?.get() === activity) ref = null
                }

                override fun onActivityCreated(a: Activity, b: Bundle?) {}
                override fun onActivityStarted(a: Activity) {}
                override fun onActivityStopped(a: Activity) {}
                override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            })
        } catch (t: Throwable) {
            // 装不上就永远拿不到前台 Activity，确认窗走旧路径，不影响抓账
        }
    }

    /** 当前 resumed 的 Activity；已 finishing/destroyed 的不算。 */
    fun current(): Activity? {
        val a = ref?.get() ?: return null
        return if (a.isFinishing || a.isDestroyed) null else a
    }
}
