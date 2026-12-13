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
                // 分类与账户同轮读、同 payload 送回；分类读
                // 不通不拖累账户（payload 里分类为空、模块侧
                // 不动现有分类），但不置 done——下一轮再试
                // 分类（加固解密/ObjectBox 初始化可能还没
                // 完成），最后一轮仍不通就带着探针转储收尾，
                // 靠导出日志定实体类名。
                val cats = readCategories(app)
                val completeness =
                    "同步完整性：账户 ${r.pairs.size} 个（原始 ${r.rawCount} 条，" +
                        "删除过滤 ${r.deletedCount}，无名跳过 ${r.namelessCount}，" +
                        "异常跳过 ${r.errorCount}）；分类共 " +
                        "${cats.expense.size + cats.income.size} 对" +
                        "（收入 ${cats.income.size} 对/支出 ${cats.expense.size} 对，" +
                        "实体 ${cats.entityClass}，原始 ${cats.rawCount} 条，" +
                        "删除过滤 ${cats.deletedCount}）" +
                        if (cats.note.isNotBlank()) "；${cats.note}" else ""
                DiagLog.log(app, "sync", completeness)
                trace("第 $round 轮结果：读取成功，$completeness，准备送回模块")
                val categoriesOk = cats.expense.isNotEmpty() || cats.income.isNotEmpty()
                if (sendSyncPayload(app, r.pairs, cats)) {
                    if (categoriesOk || last) {
                        done.set(true)
                    } else {
                        trace("第 $round 轮结果：账户已送回但分类未读通，下一轮重试分类")
                    }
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
        /** [pairs] 是送回的（分组, 账户名）；其余计数供完整性行对账（原始=送回+删除+无名+异常）。 */
        data class Ok(
            val pairs: List<Pair<String, String>>,
            val rawCount: Int,
            val deletedCount: Int,
            val namelessCount: Int,
            val errorCount: Int,
        ) : ReadResult()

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
        var deleted = 0
        var nameless = 0
        var errors = 0
        for (entity in raw) {
            if (entity == null) {
                errors++
                continue
            }
            try {
                if (extractor.isDeleted(entity)) {
                    deleted++
                    continue
                }
                val name = extractor.accountName(entity)
                if (name.isNullOrBlank()) {
                    nameless++
                    continue
                }
                rows.add(Triple(extractor.orderOf(entity), extractor.groupOf(entity), name))
            } catch (t: Throwable) {
                // 单条坏数据只跳过这一条并计数，不再整轮报废
                // （旧口径一条抛异常全清单陪葬，也是「账户不
                // 全」的一个嫌疑）；计数进完整性行对账。
                errors++
                DiagLog.log(app, "sync", "账户字段提取单条异常（已跳过）: $t")
            }
        }
        if (rows.isEmpty()) {
            return ReadResult.Fail("fields", "读到 ${raw.size} 条但没提取出任何账户名（见字段转储）")
        }
        val sorted = rows.sortedBy { it.first }
        val groupCounts = sorted.groupingBy { it.second }.eachCount()
        DiagLog.log(
            app, "sync",
            "读到 ${sorted.size} 个账户（原始 ${raw.size} 条，删除过滤 $deleted，" +
                "无名跳过 $nameless，异常跳过 $errors），各组计数=$groupCounts",
        )
        return ReadResult.Ok(
            sorted.map { it.second to it.third },
            raw.size, deleted, nameless, errors,
        )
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
            for (n in listOf("isDelete", "isDeleted", "deleted", "deleteFlag")) {
                val f = fields[n] ?: continue
                val v = runCatching { f.get(entity) }.getOrNull()
                // 布尔与数值型（0/1）都认：只认 Boolean 时数
                // 值型删除标记会漏过滤、把已删条目同步回来。
                if (v == true) return true
                if (v is Number && v.toInt() != 0) return true
            }
            return false
        }

        fun idOf(entity: Any): Long {
            val f = fieldsOf(entity.javaClass)["id"] ?: return 0L
            return (runCatching { f.get(entity) }.getOrNull() as? Number)?.toLong() ?: 0L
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

    // ---------- 分类同步（只读，与账户同轮同 payload） ----------

    /**
     * 分类实体候选（类名未知，按合理命名逐个试）：账户/账目
     * 实体类名未混淆（AccountEntity/DetailEntity 实证），分
     * 类大概率同风格。全部读不通时走 [probeDetailRelations]
     * 从账目的关系字段反推真实类名，并把转储留在诊断日志
     * 里定案——不猜、不宣称已修。
     */
    private val CATEGORY_ENTITY_CANDIDATES = listOf(
        "com.cxincx.xxjz.entity.CategoryEntity",
        "com.cxincx.xxjz.entity.ClassifyEntity",
        "com.cxincx.xxjz.entity.CategoryTypeEntity",
        "com.cxincx.xxjz.entity.IncomeCategoryEntity",
        "com.cxincx.xxjz.entity.ExpenseCategoryEntity",
        "com.cxincx.xxjz.entity.BillCategoryEntity",
        "com.cxincx.xxjz.entity.DetailCategoryEntity",
        "com.cxincx.xxjz.entity.Category",
        "com.cxincx.xxjz.entity.TypeEntity",
        "com.cxincx.xxjz.entity.BillTypeEntity",
        "com.cxincx.xxjz.entity.DetailTypeEntity",
        "com.cxincx.xxjz.entity.Classify",
    )

    /** 一轮分类读取结果：收入/支出分类对 + 对账计数；读不通时两表为空、[note] 说明卡点。 */
    private class CategoryResult(
        val expense: List<Pair<String, String>>,
        val income: List<Pair<String, String>>,
        val entityClass: String,
        val rawCount: Int,
        val deletedCount: Int,
        val note: String,
    )

    private fun emptyCategories(note: String) =
        CategoryResult(emptyList(), emptyList(), "未定位", 0, 0, note)

    /**
     * 读小星真实分类树（只读）：候选实体逐个试，第一个读
     * 通且提取出名字的胜出并转储前 3 条全字段；候选全灭
     * 再从 DetailEntity 的 ToOne 关系反推（账目必然关联分
     * 类，关系目标类就是分类实体或其近亲）。任何异常只让
     * 本轮分类为空，绝不波及账户同步与小星进程。
     */
    private fun readCategories(app: Application): CategoryResult {
        return try {
            val extractor = FieldExtractor(app)
            for (candidate in CATEGORY_ENTITY_CANDIDATES) {
                val clazz = loadClass(app, candidate)
                if (clazz == null) {
                    DiagLog.log(app, "sync", "分类候选 $candidate：类未找到")
                    continue
                }
                extractCategories(app, clazz, extractor)?.let { return it }
            }
            for (clazz in probeDetailRelations(app)) {
                extractCategories(app, clazz, extractor)?.let { return it }
            }
            val note = "分类实体所有候选都读不通（逐候选结果与 DetailEntity 转储见上方日志）"
            DiagLog.log(app, "sync", note)
            trace(note)
            emptyCategories(note)
        } catch (t: Throwable) {
            DiagLog.log(app, "sync", "分类读取异常（已放行，账户同步不受影响）: $t")
            emptyCategories("分类读取异常: $t")
        }
    }

    /**
     * 探针：转储 DetailEntity 首条全字段，并逐个打开它的
     * ToOne 关系看目标类（分类/账户/账本都在其中）。返回
     * 值得当分类实体再试的目标类（排除账户与账本本身）；
     * 转储本身就是定类名的证据，候选全灭时靠它。
     */
    private fun probeDetailRelations(app: Application): List<Class<*>> {
        val discovered = ArrayList<Class<*>>()
        try {
            val detailClass = loadClass(app, DETAIL_ENTITY_CLASS)
            if (detailClass == null) {
                DiagLog.log(app, "sync", "分类探针：$DETAIL_ENTITY_CLASS 未找到，无从反推")
                return discovered
            }
            val raw = queryAll(app, detailClass)
            val first = raw?.firstOrNull { it != null }
            if (first == null) {
                DiagLog.log(app, "sync", "分类探针：DetailEntity 无账目行可转储（新账本可能为空）")
                return discovered
            }
            DiagLog.log(app, "sync", "分类探针 DetailEntity 字段转储：${dumpFields(first)}")
            for ((fieldName, f) in fieldsOf(first.javaClass)) {
                if (!f.type.name.endsWith("ToOne")) continue
                val rel = runCatching { f.get(first) }.getOrNull() ?: continue
                val target = runCatching { invokeNoArg(rel, listOf("getTarget")) }.getOrNull()
                val targetId = (runCatching { invokeNoArg(rel, listOf("getTargetId")) }
                    .getOrNull() as? Number)?.toLong()
                if (target == null) {
                    DiagLog.log(
                        app, "sync",
                        "分类探针关系字段 $fieldName：目标为空（targetId=$targetId）",
                    )
                    continue
                }
                DiagLog.log(
                    app, "sync",
                    "分类探针关系字段 $fieldName -> ${target.javaClass.name}：" +
                        dumpFields(target),
                )
                val simple = target.javaClass.simpleName
                val skip = target.javaClass.name == ENTITY_CLASS ||
                    target.javaClass.name == DETAIL_ENTITY_CLASS ||
                    simple.contains("account", ignoreCase = true) ||
                    simple.contains("book", ignoreCase = true)
                if (!skip && target.javaClass !in discovered) {
                    discovered.add(target.javaClass)
                }
            }
        } catch (t: Throwable) {
            DiagLog.log(app, "sync", "分类探针异常（已放行）: $t")
        }
        return discovered
    }

    /** 单个分类行提取结果：名字、父级（未知为 null）、方向原始值与来源字段、排序。 */
    private class CatRow(
        val name: String,
        val parent: String?,
        val directionField: String?,
        val directionRaw: String?,
        val order: Long,
        val index: Int,
    )

    /**
     * 从一个候选实体类提取分类：查询、转储前 3 条、逐行提
     * 取名字/父级/方向。读不通（Box 空、0 条、提不出名字）
     * 返回 null 并记日志，调用方试下一个候选。
     */
    private fun extractCategories(
        app: Application,
        entityClass: Class<*>,
        extractor: FieldExtractor,
    ): CategoryResult? {
        val raw = try {
            queryAll(app, entityClass)
        } catch (t: Throwable) {
            DiagLog.log(app, "sync", "分类候选 ${entityClass.name}：查询抛异常 $t")
            return null
        }
        if (raw == null) {
            DiagLog.log(app, "sync", "分类候选 ${entityClass.name}：Box/Query 任一环返回空")
            return null
        }
        if (raw.isEmpty()) {
            DiagLog.log(app, "sync", "分类候选 ${entityClass.name}：读到 0 条")
            return null
        }
        raw.take(3).forEachIndexed { i, entity ->
            if (entity != null) {
                DiagLog.log(app, "sync", "分类字段转储[$i]：${dumpFields(entity)}")
            }
        }
        // id -> 名字全表（含已删行）：父级外键靠它解析
        val idNames = HashMap<Long, String>()
        for (entity in raw) {
            if (entity == null) continue
            val id = extractor.idOf(entity)
            val name = extractor.extractName(entity)
            if (id > 0 && !name.isNullOrBlank()) idNames[id] = name
        }
        val rows = ArrayList<CatRow>()
        var deleted = 0
        var nameless = 0
        for ((index, entity) in raw.withIndex()) {
            if (entity == null) continue
            try {
                if (extractor.isDeleted(entity)) {
                    deleted++
                    continue
                }
                val name = extractor.extractName(entity)
                if (name.isNullOrBlank()) {
                    nameless++
                    continue
                }
                val (dirField, dirRaw) = directionOf(entity)
                rows.add(
                    CatRow(
                        name = name,
                        parent = parentOf(entity, entityClass, extractor, idNames),
                        directionField = dirField,
                        directionRaw = dirRaw,
                        order = extractor.orderOf(entity),
                        index = index,
                    ),
                )
            } catch (t: Throwable) {
                DiagLog.log(app, "sync", "分类字段提取单条异常（已跳过）: $t")
            }
        }
        if (rows.isEmpty()) {
            DiagLog.log(
                app, "sync",
                "分类候选 ${entityClass.name}：${raw.size} 条提不出任何分类名" +
                    "（删除过滤 $deleted，无名 $nameless，见字段转储）",
            )
            return null
        }
        val sorted = rows.sortedWith(compareBy({ it.order }, { it.index }))
        val assignment = directionAssignment(app, sorted)
        val expense = ArrayList<Pair<String, String>>()
        val income = ArrayList<Pair<String, String>>()
        for (row in sorted) {
            // 父级未知时大类小类同名兜底（小星自建分类实证
            // 形态，如「生活费」大类小类同名，Scheme 按此入账）
            val pair = (row.parent ?: row.name) to row.name
            when (assignment[row.directionRaw]) {
                true -> if (pair !in income) income.add(pair)
                false -> if (pair !in expense) expense.add(pair)
                else -> {
                    if (pair !in income) income.add(pair)
                    if (pair !in expense) expense.add(pair)
                }
            }
        }
        val bothWays = assignment.values.any { it == null }
        val note = if (bothWays) {
            "收支方向映射不确定，相关分类双向都收（原始值见方向日志）"
        } else {
            ""
        }
        DiagLog.log(
            app, "sync",
            "分类读通：实体 ${entityClass.name}，原始 ${raw.size} 条，删除过滤 $deleted，" +
                "无名跳过 $nameless，收入 ${income.size} 对/支出 ${expense.size} 对" +
                if (note.isNotBlank()) "；$note" else "",
        )
        return CategoryResult(expense, income, entityClass.name, raw.size, deleted, note)
    }

    /**
     * 父级解析，依次试：自引用 ToOne（目标同为分类实体）、
     * 名字带 parent/category/classify/type 的 ToOne（排除
     * 账本类目标）、父级 id 外键查 id->名字表、父级名字符
     * 串字段。都对不上返回 null，调用方以大类小类同名兜底。
     */
    private fun parentOf(
        entity: Any,
        entityClass: Class<*>,
        extractor: FieldExtractor,
        idNames: Map<Long, String>,
    ): String? {
        val fields = fieldsOf(entity.javaClass)
        for ((fieldName, f) in fields) {
            if (!f.type.name.endsWith("ToOne")) continue
            val rel = runCatching { f.get(entity) }.getOrNull() ?: continue
            val target = runCatching { invokeNoArg(rel, listOf("getTarget")) }.getOrNull()
            if (target != null) {
                val selfRef = target.javaClass == entityClass
                val hinted = listOf("parent", "category", "classify", "type")
                    .any { fieldName.contains(it, ignoreCase = true) } &&
                    !target.javaClass.simpleName.contains("book", ignoreCase = true) &&
                    !target.javaClass.simpleName.contains("account", ignoreCase = true)
                if (selfRef || hinted) {
                    extractor.extractName(target)?.let { return it }
                }
            } else {
                val targetId = (runCatching { invokeNoArg(rel, listOf("getTargetId")) }
                    .getOrNull() as? Number)?.toLong()
                if (targetId != null && targetId > 0 && targetId != extractor.idOf(entity)) {
                    val hinted = listOf("parent", "category", "classify")
                        .any { fieldName.contains(it, ignoreCase = true) }
                    if (hinted) idNames[targetId]?.let { return it }
                }
            }
        }
        for (n in listOf(
            "parentId", "pid", "pId", "parentCategoryId", "superiorId", "upperId",
        )) {
            val f = fields[n] ?: continue
            val id = (runCatching { f.get(entity) }.getOrNull() as? Number)?.toLong()
                ?: continue
            if (id > 0 && id != extractor.idOf(entity)) idNames[id]?.let { return it }
        }
        for (n in listOf("parentName", "categoryName", "classifyName", "typeName", "groupName")) {
            val f = fields[n] ?: continue
            val v = runCatching { f.get(entity) }.getOrNull() as? String
            if (!v.isNullOrBlank()) return v.trim()
        }
        return null
    }

    /** 方向原始值提取：按候选字段顺序取第一个有值的，返回（字段名， 规范化原始值）。 */
    private fun directionOf(entity: Any): Pair<String?, String?> {
        val fields = fieldsOf(entity.javaClass)
        for (n in listOf(
            "isIncome", "income", "isIn", "inOut", "direction",
            "type", "categoryType", "classifyType", "billType", "detailType", "kind",
        )) {
            val f = fields[n] ?: continue
            val v = runCatching { f.get(entity) }.getOrNull() ?: continue
            val raw = when (v) {
                is Boolean -> "bool:$v"
                is Number -> "num:${v.toLong()}"
                is String -> if (v.isBlank()) continue else "str:${v.trim()}"
                else -> continue
            }
            return n to raw
        }
        return null to null
    }

    /**
     * 方向原始值 -> 是否收入（null=双向都收）。判定顺序：
     * 字符串含「收/支」直接认；isIncome 类布尔字段 true=收
     * 入；其余（数值型 type 等）用默认分类名重合度推断——
     * 哪组原始值的分类名更像默认收入树就判收入、更像支出
     * 树判支出；证据不足一律双向都收并在日志标注原始值，
     * 宁可确认窗里多几项，不可把用户自建分类藏掉。
     */
    private fun directionAssignment(
        app: Application,
        rows: List<CatRow>,
    ): Map<String?, Boolean?> {
        val byRaw = rows.groupBy { it.directionRaw }
        val expenseNames = Config.DEFAULT_CATEGORIES
            .flatMap { listOf(it.parent, it.child) }.toSet()
        val incomeNames = Config.DEFAULT_INCOME_CATEGORIES
            .flatMap { listOf(it.parent, it.child) }.toSet()
        val out = HashMap<String?, Boolean?>()
        val describe = ArrayList<String>()
        for ((raw, group) in byRaw) {
            val field = group.firstOrNull()?.directionField
            val names = group.flatMap { listOfNotNull(it.name, it.parent) }.toSet()
            val assigned: Boolean? = when {
                raw == null -> null
                raw.startsWith("str:") && raw.contains("收") -> true
                raw.startsWith("str:") && raw.contains("支") -> false
                (field == "isIncome" || field == "income" || field == "isIn") &&
                    raw == "bool:true" -> true
                (field == "isIncome" || field == "income" || field == "isIn") &&
                    raw == "bool:false" -> false
                else -> {
                    val incomeScore = names.count { it in incomeNames }
                    val expenseScore = names.count { it in expenseNames }
                    when {
                        incomeScore > expenseScore && incomeScore > 0 -> true
                        expenseScore > incomeScore && expenseScore > 0 -> false
                        else -> null
                    }
                }
            }
            out[raw] = assigned
            describe.add(
                "字段=$field 原始值=$raw 共 ${group.size} 条" +
                    "（样例 ${group.take(3).joinToString("/") { it.name }}）-> " +
                    when (assigned) {
                        true -> "收入"
                        false -> "支出"
                        null -> "双向都收"
                    },
            )
        }
        DiagLog.log(app, "sync", "分类方向判定：${describe.joinToString("；")}")
        return out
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
    private fun sendSyncPayload(
        app: Application,
        pairs: List<Pair<String, String>>,
        cats: CategoryResult,
    ): Boolean {
        // payload 格式：{accounts:[{group,name}], categories:
        // [{parent,child,income}]}，三通道共用同一字符串；
        // 模块侧解析兼容老纯数组格式。
        val accountsArr = JSONArray()
        for ((group, name) in pairs) {
            accountsArr.put(JSONObject().put("group", group).put("name", name))
        }
        val categoriesArr = JSONArray()
        for ((parent, child) in cats.expense) {
            categoriesArr.put(
                JSONObject().put("parent", parent).put("child", child).put("income", false),
            )
        }
        for ((parent, child) in cats.income) {
            categoriesArr.put(
                JSONObject().put("parent", parent).put("child", child).put("income", true),
            )
        }
        val json = JSONObject()
            .put("accounts", accountsArr)
            .put("categories", categoriesArr)
            .toString()
        val describe = "${pairs.size} 个账户、收入分类 ${cats.income.size} 对、" +
            "支出分类 ${cats.expense.size} 对"
        // 通道一：Provider 直连
        try {
            val extras = Bundle().apply {
                putString(ConfigStore.KEY_SYNC_JSON, json)
            }
            val uri = Uri.parse("content://${ConfigStore.PROVIDER_AUTHORITY}")
            app.contentResolver.call(uri, ConfigStore.PROVIDER_METHOD_SYNC_ACCOUNTS, null, extras)
            DiagLog.log(app, "sync", "同步已送回模块（Provider 直连）：$describe")
            trace("同步结果：已送回模块（主通道 Provider），$describe")
            return true
        } catch (t: Throwable) {
            DiagLog.log(app, "sync", "同步主通道送回失败（send 环节）: $t")
            trace("同步结果：主通道送回失败 stage=send：$t，改走活动桥通道")
        }
        // 通道二：前台活动桥（带 ACK 真回执）
        if (sendViaBridge(app, json)) {
            DiagLog.log(app, "sync", "同步已送回模块（活动桥通道，ACK 已确认）：$describe")
            trace("同步结果：已送回模块（活动桥，ACK 已确认），$describe")
            return true
        }
        trace("同步结果：活动桥未确认落盘，改走广播兜底通道")
        // 通道三：广播兜底（v1.0.13 通道，发后不管、垫底）
        val extras = Bundle().apply {
            putString(ConfigStore.KEY_SYNC_JSON, json)
        }
        if (sendFallbackBroadcast(
                app, ConfigStore.ACTION_SYNC_ACCOUNTS, extras, "同步清单 $describe",
            )
        ) {
            DiagLog.log(app, "sync", "同步已改走广播兜底通道送回：$describe（无回执）")
            trace("同步结果：已投递（兜底通道广播，无回执），$describe")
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
     * [sendSyncPayload] 走下一通道。全程在本类的后台同步线程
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
