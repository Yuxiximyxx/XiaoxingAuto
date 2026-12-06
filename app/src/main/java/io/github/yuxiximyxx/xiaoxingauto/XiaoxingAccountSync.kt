package io.github.yuxiximyxx.xiaoxingauto

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 小星账户同步（v1.11.39 新增，只读）：在小星记账进程内读它
 * 自己的真实账户清单，同步回模块配置，省得用户对着小星的
 * 账户页在设置里一个个手敲名字对齐。
 *
 * 为什么现在能读、当初定案不 hook 小星：入账有官方 Scheme、
 * 没必要碰加固——那条定案不变，本类只做只读读取，绝不往
 * 小星写任何东西（不调 put/事务/事件，只走查询）。加固
 * （百度 sagittarius）在运行时会自解密，类在内存里可反射：
 * 实体类名静态分析已确认（com.cxincx.xxjz.entity.
 * AccountEntity，类名未混淆），数据层调用形态在小星明文
 * 代码里有实证——c3.h.n(Class) 拿 Box 包装、.l() 建
 * QueryBuilder、.d() 建 Query、.r() 取 List，全程反射照
 * 这个形态走。账户分组（小星的「账户类型」）有三种可能
 * 的存法，本类按顺序试：ToOne 关系指向类型实体、类型
 * 实体 id 外键、内置类型下标（资源数组 account_type_name
 * 的 8 项顺序）；都对不上就落「未分组」，并把前几个账户
 * 的全字段转储进诊断日志，真机一看便知卡在哪一环。
 *
 * 安全口径：全程 try 全包、分环节记 stage（class/box/
 * query/fields），任何一环失败只是同步不成、静默回退手动
 * 清单，绝不让小星进程崩溃或卡顿——读取在后台线程、每次
 * 进程启动最多试三轮（3s/8s/20s），成功即停。
 */
object XiaoxingAccountSync {

    private const val PKG = "com.cxincx.xxjz"
    private const val ENTITY_CLASS = "com.cxincx.xxjz.entity.AccountEntity"
    private const val HELPER_CLASS = "c3.h"

    /** 小星内置账户类型名（资源数组 account_type_name 的顺序，下标型分组按它映射）。 */
    private val BUILTIN_TYPE_NAMES = listOf(
        "现金", "储蓄卡", "信用账户", "网络账户", "投资账户", "储值卡", "虚拟账户", "借贷",
    )

    /** 可能的类型实体类（静态分析未定名：entity 包里的 h0/j0 与 AccountBookEntity 是候选）。 */
    private val TYPE_ENTITY_CANDIDATES = listOf(
        "com.cxincx.xxjz.entity.h0",
        "com.cxincx.xxjz.entity.j0",
        "com.cxincx.xxjz.entity.AccountBookEntity",
        "com.cxincx.xxjz.entity.AccountTypeEntity",
        "com.cxincx.xxjz.entity.AccountGroupEntity",
    )

    private val scheduled = AtomicBoolean(false)
    private val done = AtomicBoolean(false)

    /** Activity 存活探针只报一次到（v1.0.10）。 */
    private val activityProbeFired = AtomicBoolean(false)

    @Volatile
    private var lpClassLoader: ClassLoader? = null

    fun install(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != PKG) return
        // 只在小星主进程读：账户数据是全进程一份，子进程重复读只会多同步几次
        if (lpparam.processName != lpparam.packageName) return
        trace("探针 install 已被调起（小星主进程），开始装载存活探针与同步")
        lpClassLoader = lpparam.classLoader
        try {
            XposedHelpers.findAndHookMethod(
                Application::class.java, "attach", Context::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val app = param.thisObject as? Application ?: return
                        // v1.0.9：挂载本身也要进可导出诊断（旧版只
                        // 写 XposedBridge，设置页导出的日志里看不到，
                        // 探针跑没跑起来无从判断）。
                        DiagLog.log(app, "sync", "小星进程探针已挂载，账户同步与落账回查排队中")
                        trace("探针存活确认：Application.attach 已触发，账户同步与落账回查排队中")
                        scheduleAttempts(app)
                    }
                },
            )
            log("账户同步 hook 已装载（只读）")
        } catch (t: Throwable) {
            log("账户同步 hook 装载失败: $t")
        }
        // v1.0.10 冗余存活探针（真机实证：v1.0.9 整份导出日志
        // 里没有任何 [sync] 痕迹——分发与 authority 经审计都
        // 没错，薄弱点是存活证据只有 Application.attach 一条
        // 入口：加固壳应用存在壳 Application 与真实 Application
        // 替换时序，单入口一旦错过就全程无痕）。再 hook 全部
        // Activity 的 onCreate 作第二入口：用户打开小星必然
        // 经过页面首帧，首个页面起来即报到并排队同步，与
        // attach 入口共用 scheduled 防重复，谁先到谁生效。
        try {
            XposedBridge.hookAllMethods(
                Activity::class.java, "onCreate",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            if (!activityProbeFired.compareAndSet(false, true)) return
                            val activity = param.thisObject as? Activity ?: return
                            val app = activity.application as? Application ?: return
                            DiagLog.log(
                                app, "sync",
                                "探针存活确认：小星进程首个页面 ${activity.javaClass.name} 已起来",
                            )
                            trace("探针存活确认：小星进程首个页面 ${activity.javaClass.name} 已起来")
                            scheduleAttempts(app)
                        } catch (t: Throwable) {
                            // 存活探针出岔子绝不波及小星页面本身
                        }
                    }
                },
            )
            log("Activity 存活探针已装载（只读）")
        } catch (t: Throwable) {
            log("Activity 存活探针装载失败: $t")
        }
    }

    /** attach / 首个 Activity 后在后台线程分轮尝试：首轮立即跑先留痕，加固解密与 ObjectBox 初始化都需要时间，后几轮拉开补读。 */
    private fun scheduleAttempts(app: Application) {
        if (!scheduled.compareAndSet(false, true)) return
        Thread {
            // v1.0.10：首轮立即跑（0s）——先把心跳与尝试痕迹
            // 落出去再等解密/初始化，后几轮拉开补读；哪怕进程
            // 被很快切走回收，第一轮的痕迹也已经在日志里。
            val delays = longArrayOf(0, 3_000, 8_000, 20_000)
            for ((round, delay) in delays.withIndex()) {
                if (done.get()) break
                try {
                    Thread.sleep(delay)
                } catch (t: InterruptedException) {
                    return@Thread
                }
                if (done.get()) break
                val last = round == delays.lastIndex
                try {
                    attempt(app, round + 1, last)
                } catch (t: Throwable) {
                    // 兜底：尝试本身出任何岔子都不许波及小星进程
                    DiagLog.log(app, "sync", "第 ${round + 1} 轮尝试异常（已放行）: $t")
                    trace("第 ${round + 1} 轮尝试异常（已放行）: $t")
                }
            }
            // 同步轮次之外再补两轮纯回查：用户点完记账才打开
            // 小星核对时，待回查多半刚登记，拉长窗口多等两轮。
            for (delay in longArrayOf(40_000, 120_000)) {
                try {
                    Thread.sleep(delay)
                } catch (t: InterruptedException) {
                    return@Thread
                }
                try {
                    verifyCheck(app)
                } catch (t: Throwable) {
                    DiagLog.log(app, "verify", "回查异常（已放行）: $t")
                }
            }
        }.apply { isDaemon = true; name = "xa-account-sync" }.start()
    }

    private fun attempt(app: Application, round: Int, last: Boolean) {
        // v1.0.9 心跳：每轮开始先经 Provider 报一次到（模块侧
        // 落 syncAttemptMillis + [sync] 日志），设置页状态行与
        // 导出日志据此能区分「探针没跑起来」与「跑了卡在哪」。
        sendAttemptHeartbeat(app)
        DiagLog.log(app, "sync", "第 $round 轮同步尝试开始")
        trace("第 $round 轮同步尝试开始")
        // 总开关门控（同步敲 Provider 读真配置：本线程是自己的
        // 后台线程，不在任何回调里，允许同步等）
        val config = fetchConfigBlocking(app)
        if (config != null && !config.enabled) {
            done.set(true)
            DiagLog.log(app, "sync", "总开关关闭，跳过账户同步")
            trace("第 $round 轮结果：总开关关闭，跳过账户同步")
            return
        }
        when (val r = readAccounts(app)) {
            is ReadResult.Ok -> {
                trace("第 $round 轮结果：读取成功，${r.pairs.size} 个账户，准备送回模块")
                if (sendAccounts(app, r.pairs)) {
                    done.set(true)
                } else if (last) {
                    // 最后一轮三通道仍全灭：把 send 环节报回去记状态
                    sendFailure(app, "send")
                } else {
                    // 本轮没送达就不置 done：下一轮连读带送
                    // 一起重试（落盘幂等，重复读送无害）
                    trace("第 $round 轮结果：读到清单但三通道都没送达，下一轮重试")
                }
            }
            is ReadResult.Fail -> {
                DiagLog.log(app, "sync", "读取失败 stage=${r.stage}：${r.detail}")
                trace("第 $round 轮结果：读取失败 stage=${r.stage}：${r.detail}")
                if (last) sendFailure(app, r.stage)
            }
        }
        // 落账回查与同步共用轮次：有待回查就顺手核对一次
        try {
            verifyCheck(app)
        } catch (t: Throwable) {
            DiagLog.log(app, "verify", "回查异常（已放行）: $t")
        }
    }

    private fun sendAttemptHeartbeat(app: Application) {
        try {
            val uri = Uri.parse("content://${ConfigStore.PROVIDER_AUTHORITY}")
            app.contentResolver.call(uri, ConfigStore.PROVIDER_METHOD_SYNC_ATTEMPT, null, null)
        } catch (t: Throwable) {
            // 心跳发不出去不影响同步本身；但不许再全静默——
            // 至少在 LSPosed 日志里留下异常原文，下次对账有据；
            // v1.0.13 起主通道不通立刻改走广播兜底通道补投。
            log("探针心跳主通道投递失败: $t")
            trace("探针心跳主通道失败：$t，改走广播兜底通道")
            sendFallbackBroadcast(app, ConfigStore.ACTION_SYNC_ATTEMPT, null, "心跳")
        }
    }

    /**
     * 广播兜底通道（v1.0.13 引入，v1.0.14 起降为第三通道
     * 垫底）：模块 App 更新后处于 stopped 状态、还没被打开
     * 过时，系统解析不到它的 ContentProvider——ContentResolver
     * .call 直接抛 Unknown authority（v1.0.11 真机铁证实证：
     * 25 个账户已读到，stage=send 死在这里）。显式广播 +
     * [Intent.FLAG_INCLUDE_STOPPED_PACKAGES] 组件名写死模块
     * 的 SyncReceiver，不依赖 Provider 解析，接收器落盘路径
     * 与 Provider 通道完全一致。但 v1.0.13 真机实证它在这台
     * MagicOS 上「已投递」却石沉大海、且广播发后不管、没有
     * 回执无从分辨——故 v1.0.14 起只垫底：排在 Provider 与
     * 活动桥之后，投出去不抛异常仍算送达（落盘幂等，后续
     * 轮次还会再送），真回执只认活动桥的 ACK。
     */
    private fun sendFallbackBroadcast(
        app: Application,
        action: String,
        extras: Bundle?,
        describe: String,
    ): Boolean {
        return try {
            val intent = Intent(action).apply {
                component = ComponentName(
                    "io.github.yuxiximyxx.xiaoxingauto",
                    "io.github.yuxiximyxx.xiaoxingauto.SyncReceiver",
                )
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                if (extras != null) putExtras(extras)
            }
            app.sendBroadcast(intent)
            trace("兜底通道已投递（$describe，广播发后不管、无回执）")
            true
        } catch (t: Throwable) {
            trace("兜底通道投递失败（$describe）: $t")
            false
        }
    }

    // ---------- 落账回查（v1.0.9，只读） ----------

    private const val DETAIL_ENTITY_CLASS = "com.cxincx.xxjz.entity.DetailEntity"

    /**
     * 落账回查：经 Provider 取走模块侧登记的待回查（金额/类型/
     * 提交时刻，2 小时内有效），在小星账本 DetailEntity 里只读
     * 找同金额、时间落在 [提交前 15 分钟, 提交后 2 小时] 的一条
     * （账单时间可能早于提交时刻，故窗口向前留 15 分钟）。
     * 找到/找不到（查询成功才报）经 Provider 报回，模块侧落
     * [verify] 日志并销账；实体类/Box 拿不到时只记 stage，
     * 不报 notfound——查不了不等于没落账。
     */
    private fun verifyCheck(app: Application) {
        val pending = fetchPendingVerify(app) ?: return
        val (amount, submitTime) = pending
        if (System.currentTimeMillis() - submitTime > 2 * 3600_000L) return
        val entityClass = loadClass(app, DETAIL_ENTITY_CLASS)
        if (entityClass == null) {
            DiagLog.log(app, "verify", "回查卡在 class：$DETAIL_ENTITY_CLASS 未找到")
            return
        }
        val raw = try {
            queryAll(app, entityClass)
        } catch (t: Throwable) {
            DiagLog.log(app, "verify", "回查卡在 query：$t")
            return
        }
        if (raw == null) {
            DiagLog.log(app, "verify", "回查卡在 query：DetailEntity 的 Box/Query 任一环返回空")
            return
        }
        var scanned = 0
        var found = false
        for (entity in raw) {
            if (entity == null) continue
            scanned++
            try {
                if (detailMatches(entity, amount, submitTime)) {
                    found = true
                    break
                }
            } catch (t: Throwable) {
                // 单条字段形态对不上就跳过，不因一条坏数据中断整轮
            }
        }
        DiagLog.log(
            app, "verify",
            "回查完成：扫描 $scanned 条账目，金额 ¥$amount ${if (found) "已在小星账本中找到" else "未在小星账本中找到"}",
        )
        sendVerifyResult(app, if (found) "found" else "notfound", amount)
    }

    private fun detailMatches(entity: Any, amount: Double, submitTime: Long): Boolean {
        val fields = fieldsOf(entity.javaClass)
        val deletedF = fields["isDelete"] ?: fields["isDeleted"]
        if (deletedF != null && runCatching { deletedF.get(entity) }.getOrNull() == true) {
            return false
        }
        val amountF = fields["amount"] ?: return false
        val rowAmount = (runCatching { amountF.get(entity) }.getOrNull() as? Number)
            ?.toDouble() ?: return false
        if (kotlin.math.abs(rowAmount - amount) >= 0.005) return false
        val timeF = fields["time"] ?: return true // 没有时间字段时只按金额认（已扫全量、金额精确匹配）
        val rowTime = when (val v = runCatching { timeF.get(entity) }.getOrNull()) {
            is java.util.Date -> v.time
            is Number -> v.toLong()
            else -> return true
        }
        return rowTime in (submitTime - 15 * 60_000L)..(submitTime + 2 * 3600_000L)
    }

    private fun fetchPendingVerify(app: Application): Pair<Double, Long>? = try {
        val uri = Uri.parse("content://${ConfigStore.PROVIDER_AUTHORITY}")
        val bundle = app.contentResolver.call(uri, ConfigStore.PROVIDER_METHOD_VERIFY_GET, null, null)
        val time = bundle?.getLong(ConfigStore.KEY_VERIFY_TIME, 0L) ?: 0L
        if (bundle == null || time <= 0L) {
            null
        } else {
            bundle.getDouble(ConfigStore.KEY_AMOUNT) to time
        }
    } catch (t: Throwable) {
        null
    }

    private fun sendVerifyResult(app: Application, result: String, amount: Double) {
        try {
            val extras = Bundle().apply { putDouble(ConfigStore.KEY_AMOUNT, amount) }
            val uri = Uri.parse("content://${ConfigStore.PROVIDER_AUTHORITY}")
            app.contentResolver.call(uri, ConfigStore.PROVIDER_METHOD_VERIFY_RESULT, result, extras)
        } catch (t: Throwable) {
            // 结果没报回去也无妨，[verify] 日志里有结论
        }
    }

    private fun fetchConfigBlocking(app: Application): Config? = try {
        val uri = Uri.parse("content://${ConfigStore.PROVIDER_AUTHORITY}")
        val bundle = app.contentResolver.call(uri, ConfigStore.PROVIDER_METHOD_GET, null, null)
        bundle?.getString(ConfigStore.PROVIDER_EXTRA_CONFIG)?.let { ConfigStore.fromJson(it) }
    } catch (t: Throwable) {
        null
    }

    // ---------- 读取（全反射，每步都是一个 stage） ----------

    private sealed class ReadResult {
        data class Ok(val pairs: List<Pair<String, String>>) : ReadResult()
        data class Fail(val stage: String, val detail: String) : ReadResult()
    }

    private fun loaders(app: Application): List<ClassLoader> {
        val out = ArrayList<ClassLoader>()
        app.classLoader?.let { out.add(it) }
        lpClassLoader?.let { if (it !in out) out.add(it) }
        app.baseContext?.classLoader?.let { if (it !in out) out.add(it) }
        return out
    }

    private fun loadClass(app: Application, name: String): Class<*>? {
        for (cl in loaders(app)) {
            try {
                return Class.forName(name, false, cl)
            } catch (t: Throwable) {
                // 换下一个 loader 继续试
            }
        }
        return null
    }

    /** 反射拿 Box 包装：c3.h.n(Class)（小星明文代码实证的调用形态），方法名混淆以本版 APK 为准、带标准名兜底。 */
    private fun boxFor(app: Application, entityClass: Class<*>): Any? {
        val helper = loadClass(app, HELPER_CLASS) ?: return null
        val m = findMethod(helper, listOf("n"), static = true, paramCount = 1) ?: return null
        return try {
            m.invoke(null, entityClass)
        } catch (t: Throwable) {
            null
        }
    }

    /** Box 包装 → QueryBuilder.l() → Query.d() → List.r()（明文调用形态），每步带标准 ObjectBox 名兜底。 */
    private fun queryAll(app: Application, entityClass: Class<*>): List<*>? {
        val box = boxFor(app, entityClass) ?: return null
        val qb = invokeNoArg(box, listOf("l", "query")) ?: return null
        val query = invokeNoArg(qb, listOf("d", "build")) ?: return null
        val list = try {
            invokeNoArg(query, listOf("r", "find")) as? List<*>
        } finally {
            runCatching { invokeNoArg(query, listOf("close")) }
        }
        return list
    }

    private fun readAccounts(app: Application): ReadResult {
        val entityClass = loadClass(app, ENTITY_CLASS)
            ?: return ReadResult.Fail("class", "$ENTITY_CLASS 未找到（加固未解密完或类名已变）")
        val helper = loadClass(app, HELPER_CLASS)
            ?: return ReadResult.Fail("box", "$HELPER_CLASS 未找到（数据层辅助类定位失败）")
        if (findMethod(helper, listOf("n"), static = true, paramCount = 1) == null) {
            return ReadResult.Fail("box", "c3.h 上没有 n(Class) 静态方法")
        }
        val raw = try {
            queryAll(app, entityClass)
        } catch (t: Throwable) {
            return ReadResult.Fail("query", "查询链抛异常: $t")
        } ?: return ReadResult.Fail("query", "Box/QueryBuilder/Query 任一环返回空")
        if (raw.isEmpty()) {
            return ReadResult.Fail("query", "账户 Box 读到 0 条")
        }

        // 前 3 个账户的全字段转储：真机定位字段名只靠它
        raw.take(3).forEachIndexed { i, entity ->
            if (entity != null) DiagLog.log(app, "sync", "账户字段转储[$i]：${dumpFields(entity)}")
        }

        val extractor = FieldExtractor(app)
        val rows = ArrayList<Triple<Long, String, String>>()
        for (entity in raw) {
            if (entity == null) continue
            try {
                if (extractor.isDeleted(entity)) continue
                val name = extractor.accountName(entity)
                if (name.isNullOrBlank()) continue
                rows.add(Triple(extractor.orderOf(entity), extractor.groupOf(entity), name))
            } catch (t: Throwable) {
                return ReadResult.Fail("fields", "字段提取抛异常: $t")
            }
        }
        if (rows.isEmpty()) {
            return ReadResult.Fail("fields", "读到 ${raw.size} 条但没提取出任何账户名（见字段转储）")
        }
        val sorted = rows.sortedBy { it.first }
        DiagLog.log(app, "sync", "读到 ${sorted.size} 个账户，分组=${sorted.map { it.second }.distinct()}")
        return ReadResult.Ok(sorted.map { it.second to it.third })
    }

    private fun dumpFields(entity: Any): String {
        val sb = StringBuilder(entity.javaClass.name).append('{')
        var first = true
        for ((name, field) in fieldsOf(entity.javaClass)) {
            if (!first) sb.append(", ")
            first = false
            val v = try {
                field.get(entity)
            } catch (t: Throwable) {
                "<读失败>"
            }
            val text = when (v) {
                null -> "null"
                is String -> "\"${v.take(24)}\""
                else -> v.toString().take(40)
            }
            sb.append(name).append(':').append(field.type.simpleName).append('=').append(text)
        }
        return sb.append('}').toString()
    }

    /** 类（含父类）的全部声明字段，按名索引（子类同名字段优先）。 */
    private fun fieldsOf(clazz: Class<*>): LinkedHashMap<String, Field> {
        val out = LinkedHashMap<String, Field>()
        var c: Class<*>? = clazz
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (f.isSynthetic) continue
                if (!out.containsKey(f.name)) {
                    runCatching { f.isAccessible = true }
                    out[f.name] = f
                }
            }
            c = c.superclass
        }
        return out
    }

    private fun findMethod(
        clazz: Class<*>,
        names: List<String>,
        static: Boolean,
        paramCount: Int,
    ): Method? {
        var c: Class<*>? = clazz
        while (c != null && c != Any::class.java) {
            for (m in c.declaredMethods) {
                if (m.name in names && m.parameterTypes.size == paramCount &&
                    Modifier.isStatic(m.modifiers) == static
                ) {
                    runCatching { m.isAccessible = true }
                    return m
                }
            }
            c = c.superclass
        }
        return null
    }

    private fun invokeNoArg(target: Any, names: List<String>): Any? {
        val m = findMethod(target.javaClass, names, static = false, paramCount = 0) ?: return null
        return m.invoke(target)
    }

    // ---------- 字段提取（名字/分组的自适应定位） ----------

    private class FieldExtractor(private val app: Application) {

        private val nameCandidates = listOf("name", "accountName", "title", "label", "account")
        private val nonNameHints = listOf("icon", "color", "remark", "note", "pinyin", "url", "desc", "memo", "symbol", "img")
        private val idFieldNames = listOf("typeId", "groupId", "accountTypeId", "bookId", "categoryId")
        private val indexFieldNames = listOf("type", "accountType", "category", "groupType", "kind", "accountKind")
        private val stringGroupNames = listOf("group", "groupName", "typeName", "categoryName", "accountTypeName")

        /** 类型实体 id→名 映射（懒加载，任一候选类读通就用）。 */
        private var typeIdNames: Map<Long, String>? = null

        fun isDeleted(entity: Any): Boolean {
            val fields = fieldsOf(entity.javaClass)
            for (n in listOf("isDelete", "isDeleted", "deleted")) {
                val f = fields[n] ?: continue
                val v = runCatching { f.get(entity) }.getOrNull()
                if (v == true) return true
            }
            return false
        }

        fun orderOf(entity: Any): Long {
            val fields = fieldsOf(entity.javaClass)
            val f = fields["order"] ?: return 0L
            return (runCatching { f.get(entity) }.getOrNull() as? Number)?.toLong() ?: 0L
        }

        fun accountName(entity: Any): String? = extractName(entity)

        /** 从任意对象上按候选名提取「名字」字符串（账户本体与类型实体共用）。 */
        fun extractName(obj: Any): String? {
            val fields = fieldsOf(obj.javaClass)
            for (n in nameCandidates) {
                val f = fields[n] ?: continue
                val v = runCatching { f.get(obj) }.getOrNull() as? String
                if (!v.isNullOrBlank()) return v.trim()
            }
            // 兜底：第一个不像图标/备注类字段的非空 String
            for ((name, f) in fields) {
                if (f.type != String::class.java) continue
                if (nonNameHints.any { name.contains(it, ignoreCase = true) }) continue
                val v = runCatching { f.get(obj) }.getOrNull() as? String
                if (!v.isNullOrBlank()) return v.trim()
            }
            return null
        }

        fun groupOf(entity: Any): String {
            val fields = fieldsOf(entity.javaClass)
            // (a) ToOne 关系 → 目标实体的名字（小星「账户类型」是可自定义实体，最可能走关系）
            for ((_, f) in fields) {
                if (!f.type.name.endsWith("ToOne")) continue
                val rel = runCatching { f.get(entity) }.getOrNull() ?: continue
                val target = runCatching { invokeNoArg(rel, listOf("getTarget")) }.getOrNull()
                if (target != null) {
                    extractName(target)?.let { return it }
                }
                val targetId = (runCatching { invokeNoArg(rel, listOf("getTargetId")) }
                    .getOrNull() as? Number)?.toLong()
                if (targetId != null && targetId > 0) {
                    typeIdNames()[targetId]?.let { return it }
                }
            }
            // (b) 类型 id 外键 → 类型实体映射
            for (n in idFieldNames) {
                val f = fields[n] ?: continue
                val id = (runCatching { f.get(entity) }.getOrNull() as? Number)?.toLong() ?: continue
                if (id > 0) typeIdNames()[id]?.let { return it }
            }
            // (b2) 已确认存在的 q() 方法：语义未知，只在能命中类型实体映射时采用
            val q = findMethod(entity.javaClass, listOf("q"), static = false, paramCount = 0)
            if (q != null) {
                val id = (runCatching { q.invoke(entity) }.getOrNull() as? Number)?.toLong()
                if (id != null && id > 0) typeIdNames()[id]?.let { return it }
            }
            // (c) 内置类型下标
            for (n in indexFieldNames) {
                val f = fields[n] ?: continue
                val v = (runCatching { f.get(entity) }.getOrNull() as? Number)?.toInt() ?: continue
                if (v in BUILTIN_TYPE_NAMES.indices) return BUILTIN_TYPE_NAMES[v]
            }
            // (d) 字符串分组字段
            for (n in stringGroupNames) {
                val f = fields[n] ?: continue
                val v = runCatching { f.get(entity) }.getOrNull() as? String
                if (!v.isNullOrBlank()) return v.trim()
            }
            return "未分组"
        }

        private fun typeIdNames(): Map<Long, String> {
            typeIdNames?.let { return it }
            val out = HashMap<Long, String>()
            for (candidate in TYPE_ENTITY_CANDIDATES) {
                val clazz = loadClass(app, candidate) ?: continue
                val list = try {
                    queryAll(app, clazz)
                } catch (t: Throwable) {
                    null
                } ?: continue
                for (e in list) {
                    if (e == null) continue
                    val idF = fieldsOf(e.javaClass)["id"] ?: continue
                    val id = (runCatching { idF.get(e) }.getOrNull() as? Number)?.toLong() ?: continue
                    val name = extractName(e) ?: continue
                    out[id] = name
                }
                if (out.isNotEmpty()) {
                    DiagLog.log(app, "sync", "类型实体映射来自 $candidate：$out")
                    break
                }
            }
            typeIdNames = out
            return out
        }
    }

    // ---------- 回送模块进程 ----------

    /**
     * 送回三通道（v1.0.14 定版顺序）：Provider 直连 → 前台
     * 活动桥 → 广播兜底，任一送达即止、返回 true；三通道
     * 全灭返回 false，由 [attempt] 决定下一轮重试还是在最
     * 后一轮报 send 失败。
     *
     * 为什么是这个顺序：Provider 直连最轻、模块在前台/已
     * 运行时一次 binder 就到；这台 MagicOS 上模块不在前台
     * 时 Provider 解析被系统挡（Unknown authority 全进程
     * 复现）、广播唤醒又石沉大海且无回执——活动桥补在中间：
     * 探针在正处前台的小星进程里显式拉起模块的透明桥页
     * 落盘，落盘后回发 ACK 广播，收到回执才算真送达（见
     * [sendViaBridge]）；广播兜底只剩垫底价值（发后不管、
     * 无回执，投出去不抛异常就算它送达，与 v1.0.13 同口径）。
     */
    private fun sendAccounts(app: Application, pairs: List<Pair<String, String>>): Boolean {
        val arr = JSONArray()
        for ((group, name) in pairs) {
            arr.put(JSONObject().put("group", group).put("name", name))
        }
        val json = arr.toString()
        // 通道一：Provider 直连
        try {
            val extras = Bundle().apply {
                putString(ConfigStore.KEY_SYNC_JSON, json)
            }
            val uri = Uri.parse("content://${ConfigStore.PROVIDER_AUTHORITY}")
            app.contentResolver.call(uri, ConfigStore.PROVIDER_METHOD_SYNC_ACCOUNTS, null, extras)
            DiagLog.log(app, "sync", "账户同步已送回模块（Provider 直连）：${pairs.size} 个账户")
            trace("同步结果：已送回模块（主通道 Provider），${pairs.size} 个账户")
            return true
        } catch (t: Throwable) {
            DiagLog.log(app, "sync", "账户同步主通道送回失败（send 环节）: $t")
            trace("同步结果：主通道送回失败 stage=send：$t，改走活动桥通道")
        }
        // 通道二：前台活动桥（带 ACK 真回执）
        if (sendViaBridge(app, json)) {
            DiagLog.log(app, "sync", "账户同步已送回模块（活动桥通道，ACK 已确认）：${pairs.size} 个账户")
            trace("同步结果：已送回模块（活动桥，ACK 已确认），${pairs.size} 个账户")
            return true
        }
        trace("同步结果：活动桥未确认落盘，改走广播兜底通道")
        // 通道三：广播兜底（v1.0.13 通道，发后不管、垫底）
        val extras = Bundle().apply {
            putString(ConfigStore.KEY_SYNC_JSON, json)
        }
        if (sendFallbackBroadcast(
                app, ConfigStore.ACTION_SYNC_ACCOUNTS, extras, "账户清单 ${pairs.size} 个",
            )
        ) {
            DiagLog.log(app, "sync", "账户同步已改走广播兜底通道送回：${pairs.size} 个账户（无回执）")
            trace("同步结果：已投递（兜底通道广播，无回执），${pairs.size} 个账户")
            return true
        }
        trace("同步结果：三个通道都送不回去 stage=send")
        return false
    }

    // ---------- 前台活动桥（v1.0.14，带 ACK 回执） ----------

    /** 等桥页落盘回执的最长秒数：桥页 onCreate 同步落盘，正常亚秒级返回，6s 是给系统调度留的宽限。 */
    private const val BRIDGE_ACK_TIMEOUT_MS = 6_000L

    private val ackSeq = AtomicLong(0)

    @Volatile
    private var ackLatch: CountDownLatch? = null

    @Volatile
    private var ackToken: String? = null

    /**
     * ACK 动态接收器：注册在小星主进程里，进程活着时模块
     * 回发的显式广播必达；暗号（token）对上才敲钟，防别处
     * 的同名广播误触。每次走桥前注册、等完即注销，不在小星
     * 进程里留常驻接收器。
     */
    private val ackReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val token = intent?.getStringExtra(ConfigStore.KEY_SYNC_TOKEN)
            if (token != null && token == ackToken) {
                ackLatch?.countDown()
            }
        }
    }

    /**
     * 通道二本体：先挂好 ACK 接收器，再以小星进程（正处
     * 前台）显式 startActivity 拉起模块的透明
     * SyncBridgeActivity（payload 与暗号放 extra），等回执：
     * 收到 = 模块已落盘、真送达；超时 = 未确认，交回
     * [sendAccounts] 走下一通道。全程在本类的后台同步线程
     * 上等，不占小星主线程。
     */
    private fun sendViaBridge(app: Application, json: String): Boolean {
        val token = "${System.currentTimeMillis()}-${ackSeq.incrementAndGet()}"
        val latch = CountDownLatch(1)
        ackToken = token
        ackLatch = latch
        var registered = false
        try {
            app.registerReceiver(
                ackReceiver,
                IntentFilter(ConfigStore.ACTION_SYNC_ACK),
                Context.RECEIVER_EXPORTED,
            )
            registered = true
            val intent = Intent().apply {
                component = ComponentName(
                    "io.github.yuxiximyxx.xiaoxingauto",
                    "io.github.yuxiximyxx.xiaoxingauto.SyncBridgeActivity",
                )
                putExtra(ConfigStore.KEY_SYNC_JSON, json)
                putExtra(ConfigStore.KEY_SYNC_TOKEN, token)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
                )
            }
            app.startActivity(intent)
            trace("活动桥已拉起，等落盘回执 ACK（最长 ${BRIDGE_ACK_TIMEOUT_MS / 1000}s）")
            val ok = latch.await(BRIDGE_ACK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            trace(
                if (ok) {
                    "活动桥回执：ACK 已收到，模块确认已落盘"
                } else {
                    "活动桥回执：ACK 超时未达，本通道算失败"
                },
            )
            return ok
        } catch (t: Throwable) {
            trace("活动桥通道异常: $t")
            return false
        } finally {
            if (registered) {
                runCatching { app.unregisterReceiver(ackReceiver) }
            }
            ackLatch = null
            ackToken = null
        }
    }

    private fun sendFailure(app: Application, stage: String) {
        try {
            val uri = Uri.parse("content://${ConfigStore.PROVIDER_AUTHORITY}")
            app.contentResolver.call(uri, ConfigStore.PROVIDER_METHOD_SYNC_FAIL, stage, null)
            return
        } catch (t: Throwable) {
            // 主通道不通就走广播兜底把失败环节也报回去；
            // 再不行也无妨，诊断日志里有 stage
        }
        val extras = Bundle().apply {
            putString(ConfigStore.KEY_SYNC_STAGE, stage)
        }
        sendFallbackBroadcast(app, ConfigStore.ACTION_SYNC_FAIL, extras, "失败环节 $stage")
    }

    private fun log(msg: String) {
        XposedBridge.log("XiaoxingAuto: $msg")
    }

    /**
     * v1.0.11 探针铁证通道：存活确认与每一轮同步的 stage
     * 结果**无条件直写 LSPosed 日志**（XposedBridge.log），
     * 不经 DiagLog 的 Provider 投递链。背景：v1.0.9/v1.0.10
     * 两轮真机导出日志里都没有任何 [sync] 行——DiagLog 本身
     * 虽然也双写 XposedBridge，但为把证据链做死，本类在自家
     * 代码路径上再直写一份：下次导一次 LSPosed 模块日志，
     * 有这些行 = hook 确实在小星进程里跑了、且跑到了哪一
     * 环；一行都没有 = hook 根本没在这个进程里执行（作用域
     * 之外/进程没重启/入口没被调起），与同步逻辑本身无关。
     * 本通道只加取证，不改任何同步行为。
     */
    private fun trace(msg: String) {
        try {
            XposedBridge.log("XiaoxingAuto[探针铁证]: $msg")
        } catch (t: Throwable) {
            // 非 hook 进程里写不了就算了，取证通道绝不反噬宿主
        }
    }
}
