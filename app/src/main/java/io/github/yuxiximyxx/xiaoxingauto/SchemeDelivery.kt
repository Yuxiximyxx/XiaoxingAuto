package io.github.yuxiximyxx.xiaoxingauto

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper

/**
 * xxjz:// Scheme 投递的分级执行（v1.0.9，修「记了假账」）：
 * 旧实现点完记账就 startActivity 一把、随即自称「已记账」，
 * 对投递结果零校验——小星 Scheme 是拉起预填编辑页、还要
 * 用户在小星里点保存才落账，投递成功顶多算「已打开小星，
 * 待保存」。本类把投递全程摊开记日志并分级回报：
 *
 * - 投递前：日志打出实际拼出的 URI（金额脱敏，其余全量），
 *   并解析一次目标——有没有 App 能处理这个 Scheme；
 * - 投递时：startActivity 成败与异常原文进日志；
 * - 投递后：延迟约 1.5 秒看宿主/确认页窗口是否失焦（小星被
 *   拉到前台时当前窗必然失焦），结果只作日志佐证，不作
 *   落账判据（落账以 [VerifyStore] 的回查为准）。
 *
 * 返回值是投递分级：[Result.DELIVERED] 已发出（小星大概率
 * 被拉起，去小星里点保存才算落账）；[Result.FAILED] 没发
 * 出去（没装小星/Scheme 没人接/被系统拦），调用方据此给
 * 失败提示、且不许再发「已记账」口径的通知。
 */
object SchemeDelivery {

    enum class Result { DELIVERED, FAILED }

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 日志里的 URI 副本：金额脱敏（amount=***），其余参数全量，方便对着小星文档逐项核。 */
    fun maskedForLog(uri: Uri): String =
        uri.toString().replace(Regex("([?&]amount=)[^&]*"), "$1***")

    fun deliver(
        context: Context,
        uri: Uri,
        focusProbe: Activity?,
        desc: String,
        log: (String) -> Unit,
    ): Result {
        log("[scheme] 投递 $desc → ${maskedForLog(uri)}")
        val intent = Intent(Intent.ACTION_VIEW, uri)
        val resolved = try {
            context.packageManager.queryIntentActivities(intent, 0)
        } catch (t: Throwable) {
            emptyList()
        }
        val handlerPkg = resolved.firstOrNull()?.activityInfo?.packageName
        if (handlerPkg == null) {
            log("[scheme] 投递失败：没有任何 App 能处理 xxjz://（小星未装或其 Scheme 未注册）— $desc")
            return Result.FAILED
        }
        log("[scheme] Scheme 处理方：$handlerPkg")
        try {
            context.startActivity(intent)
        } catch (t: Throwable) {
            log("[scheme] 投递失败：startActivity 抛异常 $t — $desc")
            return Result.FAILED
        }
        log("[scheme] 已发出（startActivity 成功）：$desc — 小星是预填编辑页，还需在小星里点保存才落账")
        if (focusProbe != null) {
            mainHandler.postDelayed({
                try {
                    val focused = focusProbe.hasWindowFocus()
                    log(
                        "[scheme] 投递后窗口焦点：${if (focused) "仍在本页（小星可能没被拉到前台）" else "已失焦（小星大概率已到前台）"} — $desc",
                    )
                } catch (t: Throwable) {
                    // 焦点探测只是佐证，失败不记
                }
            }, 1500L)
        }
        return Result.DELIVERED
    }
}
