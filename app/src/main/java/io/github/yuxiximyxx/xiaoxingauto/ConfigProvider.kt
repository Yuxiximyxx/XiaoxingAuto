package io.github.yuxiximyxx.xiaoxingauto

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle

/**
 * 配置 Provider（荣耀工具箱 v1.6.5 起的已验范式）：hook 所在
 * 进程（微信/支付宝）经 call("get") 拿当前配置的通道。数据
 * 源是设置页写的镜像偏好，本 Provider 在本应用进程内读同一
 * 份、序列化后供出——页面显示什么，hook 就读到什么。
 *
 * 对外只开两个 call 方法：
 * - call("get")：读配置（见上）；
 * - call("log")：hook 侧把诊断日志行（arg）送回来落盘到
 *   [LogStore]，供设置页「复制最近日志」回传。只收文本、
 *   只追加日志文件，不碰配置与账目数据。
 * 商户记忆与去重都发生在确认窗（本应用进程）里，不需要
 * 跨进程写。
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
