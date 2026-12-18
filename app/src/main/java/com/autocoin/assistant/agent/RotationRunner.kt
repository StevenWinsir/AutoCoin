package com.autocoin.assistant.agent

import android.app.KeyguardManager
import android.os.PowerManager
import com.autocoin.assistant.core.Planner
import com.autocoin.assistant.core.Revisit
import com.autocoin.assistant.data.AppCatalog
import com.autocoin.assistant.data.AppDay
import com.autocoin.assistant.data.ConfigIO
import com.autocoin.assistant.data.Prefs
import com.autocoin.assistant.data.swipeFirst
import com.autocoin.assistant.service.AutoAccessibilityService
import com.autocoin.assistant.service.QueueItem
import com.autocoin.assistant.service.RotationView
import com.autocoin.assistant.service.RunState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 多 App 轮转（v1.1：多轮）。每一步问 [Planner] 下一步做什么：
 * - 到点的 AI 项目（看广告 / 开宝箱）→ [AgentRunner]。模型 done 时报告倒计时，记下“几点再来”；
 * - 没有到点的 AI 项目 → 有刷视频预算的 App 用 [SwipeRunner] 刷视频填空档（到下一个 AI 项目到点为止）；
 * - 都没有 → 本地空闲计时，不截图、不调模型（0 token），到点再开 App；
 * - 全部做完，或过了“最晚时间” → 结束。
 * v1.2：不再在切换时去系统设置里强行停止 App（真机上几乎关不掉，还会把 MIUI 安全中心留在前台导致下一个 App 启动失败）。
 */
class RotationRunner(private val svc: AutoAccessibilityService, private val pkgs: List<String>, private val skipDone: Boolean) {
    private val prefs = Prefs(svc)
    private val logger = svc.logger
    private val batchId = "b_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    private val launcher = AppCatalog.launcherPackage(svc)

    /** 只有“▶ 轮转”才做多轮；配置页单独“保存并运行”只跑一遍，方便调提示词。 */
    private val revisitAllowed = skipDone && prefs.revisitEnabled
    private val untilMs = untilToday(prefs.revisitUntil)

    private val ran = HashSet<String>()
    private val labels = pkgs.associateWith { svc.appLabel(it) }

    // 单独运行时不看今天的刷视频进度，只按本次运行计
    private val swipeUsed = HashMap<String, Int>()
    private val swipeEnded = HashMap<String, String>()
    private val swipeFails = HashMap<String, Int>()
    private val swipeRestUntil = HashMap<String, Long>()

    /** 返回给用户看的汇总。被 ■ 取消时抛出 CancellationException（已完成部分仍会汇总）。 */
    suspend fun run(): String {
        val items = pkgs.map { QueueItem(it, labels.getValue(it), statusText(prefs.appDay(it))) }.toMutableList()
        val first = decide(null)
        if (first is Planner.Decision.Finish) {
            val msg = "今日所有项目都已完成（运行页可“重置今日状态”）"
            RunState.rotation.value = RotationView(batchId, items, -1, finished = true, summary = msg)
            return msg
        }
        logger.event(
            "rotation",
            "开始轮转 $batchId：" + pkgs.joinToString(" → ") { labels.getValue(it) } +
                if (revisitAllowed) "（冷却后再来，最晚 ${prefs.revisitUntil}）" else "（只跑一遍）",
        )
        publish(items, -1)

        val wake = acquireWakeLock()
        var stoppedBy: String? = null
        var current: String? = null
        var finishWhy: String? = null
        try {
            var d: Planner.Decision = first
            while (true) {
                val target = when (d) {
                    is Planner.Decision.RunAi -> d.pkg
                    is Planner.Decision.Swipe -> d.pkg
                    else -> null
                }
                if (current != null && current != target) current = null
                when (d) {
                    is Planner.Decision.RunAi -> {
                        val i = pkgs.indexOf(d.pkg)
                        items[i] = items[i].copy(status = "进行中")
                        publish(items, i)
                        // v1.3.1：单个 App 出了意外异常只算这个 App 这一次失败，不再把整个轮转带停
                        val out = try {
                            AgentRunner(svc, d.pkg, batchId, "第${items[i].runs + 1}次").run()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            val a = RunState.agent.value
                            logger.event("error", "${labels[d.pkg]}：运行出错 ${e.javaClass.simpleName} ${e.message}，稍后重试")
                            AppOutcome(AppDay.FAILED, "异常：${e.javaClass.simpleName} ${e.message?.take(60)}", rewards = a?.rewards ?: 0, calls = a?.calls ?: 0)
                        }
                        ran += d.pkg
                        val status = afterAi(d.pkg, out)
                        items[i] = items[i].copy(status = status, rewards = items[i].rewards + out.rewards, calls = items[i].calls + out.calls, reason = out.reason, runs = items[i].runs + 1)
                        publish(items, i)
                        if (out.fatal) {
                            stoppedBy = out.reason
                            break
                        }
                        current = d.pkg
                    }
                    is Planner.Decision.Swipe -> {
                        val i = pkgs.indexOf(d.pkg)
                        items[i] = items[i].copy(status = "刷视频中")
                        publish(items, i)
                        val r = try {
                            SwipeRunner(svc, d.pkg, batchId, "刷视频").run(d.seconds)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logger.event("error", "${labels[d.pkg]}：刷视频出错 ${e.javaClass.simpleName} ${e.message}")
                            SwipeRunner.Result(0, 0, 0, 0, "异常：${e.javaClass.simpleName} ${e.message?.take(60)}")
                        }
                        swipeUsed[d.pkg] = (swipeUsed[d.pkg] ?: 0) + r.wallSec
                        r.endToday?.let { swipeEnded[d.pkg] = it }
                        if (r.rest) swipeRest(d.pkg, r.reason)
                        // 刚开始就失败（启动失败、网络错误等）：连续 2 次就今天不再刷，免得原地打转
                        if (r.endToday == null && r.wallSec < 60 && !r.fatal && !r.rest) {
                            val n = (swipeFails[d.pkg] ?: 0) + 1
                            swipeFails[d.pkg] = n
                            if (n >= 2) {
                                val why = "连续 $n 次刚开始就中断：${r.reason}"
                                swipeEnded[d.pkg] = why
                                prefs.updateAppDay(d.pkg) { it.copy(swipeEnd = why) }
                            }
                        } else {
                            swipeFails[d.pkg] = 0
                        }
                        items[i] = items[i].copy(
                            status = statusText(prefs.appDay(d.pkg)),
                            calls = items[i].calls + r.calls,
                            swipeSec = items[i].swipeSec + r.wallSec,
                            reason = "刷视频：${r.reason}",
                        )
                        publish(items, i)
                        if (r.fatal) {
                            stoppedBy = r.reason
                            break
                        }
                        current = d.pkg
                    }
                    is Planner.Decision.Idle -> {
                        refreshStatuses(items)
                        publish(items, -1)
                        idleUntil(d.until, d.pkg)
                    }
                    is Planner.Decision.Finish -> {
                        finishWhy = finishReason()
                        break
                    }
                }
                delay(800)
                d = decide(current)
            }
        } catch (e: CancellationException) {
            val i = items.indexOfFirst { it.status == "进行中" || it.status == "刷视频中" }
            val a = RunState.agent.value
            if (i >= 0) items[i] = items[i].copy(status = AppDay.STOPPED, reason = "手动停止", rewards = items[i].rewards + (a?.rewards ?: 0), calls = items[i].calls + (a?.calls ?: 0))
            withContext(NonCancellable) { RunState.lastResult.value = finish(items, "已手动停止") }
            throw e
        } finally {
            runCatching { if (wake?.isHeld == true) wake.release() }
        }
        if (stoppedBy == null) svc.actuator.home()
        refreshStatuses(items)
        return finish(items, stoppedBy?.let { "轮转中止：$it" } ?: finishWhy?.let { "轮转结束（$it）" })
    }

    // ---------------- 调度 ----------------

    private fun decide(current: String?): Planner.Decision {
        val days = prefs.appDays()
        val apps = pkgs.map { p ->
            val t = prefs.task(p)
            val d = days[p] ?: AppDay()
            val fresh = !skipDone && p !in ran
            Planner.App(
                pkg = p,
                // v1.2：低于金币下限、今天停掉的项目不算
                ai = t.aiLeft(d),
                swipe = t.doSwipe,
                revisit = t.revisit,
                swipeBudgetSec = t.swipeMinutes * 60,
                status = if (fresh) AppDay.NOT_STARTED else d.status,
                nextAt = d.nextAt,
                endedAt = d.endedAt,
                aiRuns = d.runs,
                swipeWallSec = if (skipDone) d.swipeWallSec else swipeUsed[p] ?: 0,
                swipeEnd = if (skipDone) d.swipeEnd else swipeEnded[p].orEmpty(),
                swipeNextAt = if (skipDone) d.swipeNextAt else swipeRestUntil[p] ?: 0L,
                // v1.3：任务清单里刷视频排在 AI 任务前面
                swipeFirst = t.swipeFirst(),
            )
        }
        return Planner.decide(System.currentTimeMillis(), apps, ran, revisitAllowed, untilMs, current)
    }

    /**
     * AI 项目结束后决定几点再来（v1.3.1 起交给 [Revisit]）。返回队列里显示的状态。
     * 以前只有“模型报告了倒计时”才会再来，done 没倒计时、放弃、失败的 App 今天就再也不来了，轮转常常提前“结束”。
     */
    private fun afterAi(pkg: String, out: AppOutcome): String {
        val t = prefs.task(pkg)
        if (out.status == AppDay.STOPPED) return statusText(prefs.appDay(pkg))
        val day = prefs.appDay(pkg)
        if (!(revisitAllowed && t.revisit)) {
            // 只跑一遍（单独运行 / 关了冷却后再来）：和以前一样
            if (out.status == AppDay.LIMIT && !out.reason.startsWith("已领取")) {
                prefs.updateAppDay(pkg) { it.copy(endedAt = System.currentTimeMillis() + Revisit.LIMIT_REST_MIN * 60_000L) }
            }
            return statusText(prefs.appDay(pkg))
        }
        val p = Revisit.plan(
            Revisit.Input(
                status = out.status,
                reason = out.reason,
                rewards = out.rewards,
                nextMin = out.nextMin,
                thirdParty = out.thirdParty,
                fixedCooldownMin = t.cooldownMin,
                emptyRuns = day.emptyRuns,
                nullDones = day.nullDones,
                now = System.currentTimeMillis(),
                untilMs = untilMs,
            ),
        )
        prefs.updateAppDay(pkg) { d ->
            val base = d.copy(emptyRuns = p.emptyRuns, nullDones = p.nullDones, restartNext = d.restartNext || p.restart)
            when {
                p.nextAt != null -> base.copy(status = AppDay.COOLDOWN, nextAt = p.nextAt)
                // 今天不再来：“到上限”改记为“放弃”，免得调度器按结束时间又排回来
                p.final != null -> base.copy(status = if (d.status == AppDay.LIMIT) AppDay.GAVE_UP else d.status, lastReason = p.final)
                else -> base
            }
        }
        when {
            p.nextAt != null -> logger.event("cooldown", "${labels[pkg]}：${p.note}（${hhmm(p.nextAt)}）")
            p.final != null -> logger.event("cooldown", "${labels[pkg]}：${p.final}")
        }
        return statusText(prefs.appDay(pkg))
    }

    /** 调度器说没有可做的了：给用户一个明白的原因。 */
    private fun finishReason(): String {
        val now = System.currentTimeMillis()
        if (revisitAllowed && now >= untilMs) return "已过最晚时间 ${prefs.revisitUntil}"
        val days = prefs.appDays()
        val parts = pkgs.mapNotNull { p ->
            val d = days[p] ?: return@mapNotNull null
            val why = d.lastReason.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            "${labels[p]}：${d.status}，${why.take(60)}"
        }
        return if (parts.isEmpty()) "今天所有项目都做完了" else parts.joinToString("；")
    }

    /** 刷视频遇到要体验第三方 App：歇 30 分钟再刷；一天第 2 次就今天不再刷。 */
    private fun swipeRest(pkg: String, reason: String) {
        val n = prefs.appDay(pkg).swipeRests + 1
        if (n >= SWIPE_REST_LIMIT) {
            val why = "今天第 $n 次遇到要体验第三方 App 才给金币：$reason"
            swipeEnded[pkg] = why
            prefs.updateAppDay(pkg) { it.copy(swipeRests = n, swipeEnd = why) }
            logger.event("swipe", "${labels[pkg]}：$why，今天不再刷视频")
        } else {
            val at = System.currentTimeMillis() + SWIPE_REST_MS
            swipeRestUntil[pkg] = at
            prefs.updateAppDay(pkg) { it.copy(swipeRests = n, swipeNextAt = at) }
            logger.event("swipe", "${labels[pkg]}：刷视频歇到 ${hhmm(at)} 再刷（$reason）")
        }
    }

    // ---------------- 空闲等待（0 token） ----------------

    private suspend fun idleUntil(until: Long, pkg: String) {
        val label = labels[pkg] ?: pkg
        logger.event("idle", "没有到点的项目，空闲等待到 ${hhmm(until)}（下一个：$label）")
        svc.actuator.home()
        RunState.agent.value = null
        while (true) {
            val now = System.currentTimeMillis()
            if (now >= until) break
            val left = (until - now) / 1000
            RunState.setStatus("冷却中 · ${hhmm(until)} 做 ${label.take(4)}（还有 ${left / 60}:${"%02d".format(left % 60)}，不耗 token）")
            delay(1000)
        }
        // 到点了：屏幕锁着就等解锁；你在用手机就先不打扰
        var notified = false
        while (true) {
            val power = svc.getSystemService(PowerManager::class.java)
            val keyguard = svc.getSystemService(KeyguardManager::class.java)
            val fg = svc.foregroundPackage()
            val busy = fg != null && fg != launcher && fg != svc.packageName && fg !in pkgs && fg !in AgentRunner.SYSTEM_PKGS
            val why = when {
                !power.isInteractive || keyguard.isKeyguardLocked -> "屏幕已锁，解锁后继续做 $label"
                busy -> "你在用「${svc.appLabel(fg)}」，回到桌面后继续做 $label"
                else -> null
            } ?: break
            if (!notified) {
                logger.event("idle", why)
                notified = true
            }
            RunState.setStatus("⏳ $why")
            delay(5000)
        }
    }

    // ---------------- 其他 ----------------

    @Suppress("DEPRECATION")
    private fun acquireWakeLock(): PowerManager.WakeLock? {
        if (!prefs.keepScreenOn) return null
        return runCatching {
            svc.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE, "AutoCoin:rotation")
                .apply { acquire(WAKE_MAX_MS) }
        }.getOrNull()
    }

    private fun refreshStatuses(items: MutableList<QueueItem>) {
        val days = prefs.appDays()
        for (i in items.indices) items[i] = items[i].copy(status = statusText(days[items[i].pkg] ?: AppDay()))
    }

    private fun statusText(d: AppDay): String = when (d.status) {
        AppDay.COOLDOWN -> if (d.nextAt > System.currentTimeMillis()) "冷却中，${hhmm(d.nextAt)} 再来" else "冷却结束，待做"
        AppDay.NOT_STARTED -> "排队"
        else -> d.status
    } + (if (d.adsEnd.isNotEmpty()) " · 今日不再看广告" else "") +
        (if (d.boxEnd.isNotEmpty()) " · 今日不再开宝箱" else "") +
        when {
            d.swipeEnd.isNotEmpty() -> " · 今日不再刷视频"
            d.swipeNextAt > System.currentTimeMillis() -> " · 刷视频 ${hhmm(d.swipeNextAt)} 再刷"
            else -> ""
        }

    private fun finish(items: List<QueueItem>, head: String?): String {
        val total = items.sumOf { it.rewards }
        val swipeMin = items.sumOf { it.swipeSec } / 60
        val summary = buildString {
            append(head ?: "轮转结束")
            append(" · 本次共领取 $total 次" + if (swipeMin > 0) " · 刷视频 $swipeMin 分钟\n" else "\n")
            append(
                items.joinToString("\n") {
                    "${it.label}：${it.status} · 领取 ${it.rewards} · 调用 ${it.calls}" +
                        (if (it.runs > 1) " · 来了 ${it.runs} 次" else "") +
                        (if (it.swipeSec > 0) " · 刷视频 ${it.swipeSec / 60} 分钟" else "") +
                        if (it.reason.isNotEmpty()) "（${it.reason.take(40)}）" else ""
                },
            )
        }
        RunState.rotation.value = RotationView(batchId, items, -1, finished = true, summary = summary)
        logger.event("rotation", summary.replace("\n", " | "))
        return summary
    }

    private fun publish(items: List<QueueItem>, index: Int) {
        RunState.rotation.value = RotationView(batchId, items.toList(), index)
    }

    companion object {
        private const val SWIPE_REST_MS = 30 * 60_000L
        private const val SWIPE_REST_LIMIT = 2
        private const val WAKE_MAX_MS = 16 * 60 * 60 * 1000L

        fun hhmm(t: Long): String = SimpleDateFormat("HH:mm", Locale.US).format(Date(t))

        /** 今天 HH:mm 的时间戳；格式不对按 23:59。 */
        fun untilToday(time: String): Long {
            val m = ConfigIO.parseTime(time) ?: (23 * 60 + 59)
            return Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, m / 60)
                set(Calendar.MINUTE, m % 60)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        }
    }
}
