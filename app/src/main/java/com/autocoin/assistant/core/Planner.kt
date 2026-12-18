package com.autocoin.assistant.core

/**
 * 轮转调度（v1.1）：决定下一步做什么。纯函数，方便单元测试。
 *
 * 每个 App 有两类项目：
 * - AI 项目（看广告 / 开宝箱）：调模型。做完后模型报告“下一次能看的倒计时”，到点再回来（冷却后再轮转）。
 * - 刷视频：本地上滑，不调模型（只在异常时问一次）。每天有分钟预算，用来填 AI 项目的冷却空档。
 *
 * 优先级：到点的 AI 项目 > 刷视频（填空档，到下一个 AI 项目到点为止）> 空闲等待（0 token）> 结束。
 *
 * v1.3：App 的任务清单里“刷视频”排在所有 AI 任务前面（[App.swipeFirst]）时，这个 App 先把今天刷视频的时间刷完，
 * 再做它的 AI 项目：刷视频和到点的 AI 项目一起按（到点时间, App 顺序）排队；刷视频在歇（第三方 App）时不挡 AI 项目。
 */
object Planner {
    /** 与 AppDay 的状态文字一致（core 不依赖 data 包）。 */
    const val DONE = "完成"
    const val COOLDOWN = "冷却中"
    const val LIMIT = "到上限"

    /**
     * 单 App 每天最多跑几次 AI 项目（防止异常情况下反复进出、空耗调用）。
     * v1.3.1：20 → 60。冷却短（几分钟一次）的 App 一天要回来几十次，20 次常常下午就用完，App 被悄悄跳过、
     * 轮转提前“结束”。空耗由 [Revisit] 的“连续空跑”限制兜底。
     */
    const val MAX_AI_RUNS = 60

    /** 刷视频一段至少多长才值得开始（秒）。 */
    const val MIN_SWIPE_CHUNK_SEC = 90

    /** 刷视频一段最长多久，到点重新调度一次（秒）。 */
    const val MAX_SWIPE_CHUNK_SEC = 20 * 60

    data class App(
        val pkg: String,
        /** 看广告或开宝箱至少开了一个。 */
        val ai: Boolean,
        val swipe: Boolean,
        /** 这个 App 允许冷却后再回来。 */
        val revisit: Boolean,
        /** 今天刷视频预算（秒，按实际经过的时间算）。 */
        val swipeBudgetSec: Int,
        // ---- 今日状态 ----
        val status: String,
        val nextAt: Long,
        val endedAt: Long,
        val aiRuns: Int,
        val swipeWallSec: Int,
        /** 非空 = 今天不再刷视频（金币不涨 / 达上限 / 找不到视频流）。 */
        val swipeEnd: String,
        /** v1.2：刷视频歇到这个时间（遇到要体验第三方 App）。 */
        val swipeNextAt: Long = 0,
        /** v1.3：刷视频排在这个 App 所有 AI 任务前面：先刷完再做 AI 项目。 */
        val swipeFirst: Boolean = false,
    ) {
        val swipeLeftSec: Int get() = if (swipe && swipeEnd.isEmpty()) (swipeBudgetSec - swipeWallSec).coerceAtLeast(0) else 0

        /** 现在能开始刷一段视频（预算够一段、没在歇）。 */
        fun swipeReady(now: Long): Boolean = swipeLeftSec >= MIN_SWIPE_CHUNK_SEC && swipeNextAt <= now
    }

    sealed interface Decision {
        data class RunAi(val pkg: String) : Decision
        data class Swipe(val pkg: String, val seconds: Int) : Decision
        data class Idle(val until: Long, val pkg: String) : Decision
        data class Finish(val reason: String) : Decision
    }

    /**
     * @param ran 本次轮转里已经跑过 AI 项目的 App（第一次跑不受冷却 / 上限状态影响，和以前“再点 ▶ 重跑未完成的”一致）
     * @param revisitAllowed 全局开关且是轮转（单独“保存并运行”不做多轮）
     * @param untilMs 冷却后再来的最晚时间；超过就不再回来
     * @param current 当前前台的目标 App（刷视频优先选它，少切一次）
     */
    fun decide(now: Long, apps: List<App>, ran: Set<String>, revisitAllowed: Boolean, untilMs: Long, current: String?): Decision {
        fun readyAt(a: App): Long? {
            if (!a.ai || a.status == DONE) return null
            // 刷视频排在前面且现在能刷：AI 项目等刷完再说
            if (a.swipeFirst && a.swipeReady(now)) return null
            val revisitOk = revisitAllowed && a.revisit && a.aiRuns < MAX_AI_RUNS
            return when {
                a.status == COOLDOWN && a.nextAt > now -> if (revisitOk && a.nextAt < untilMs) a.nextAt else null
                a.pkg !in ran -> 0L
                a.status == COOLDOWN -> if (revisitOk && now < untilMs) a.nextAt else null
                a.status == LIMIT -> if (revisitOk && now < untilMs) a.endedAt else null
                else -> null
            }
        }

        val ready = apps.mapIndexedNotNull { i, a -> readyAt(a)?.let { Triple(a, it, i) } }
        // 先刷视频的 App 和到点的 AI 项目一起排队：按（到点时间, App 顺序），先刷视频的算“现在就到点”
        val firstSwipes = apps.mapIndexedNotNull { i, a -> if (a.swipeFirst && a.ai && a.status != DONE && a.swipeReady(now)) Triple(a, 0L, i) else null }
        val due = ready.filter { it.second <= now }.map { it to false } + firstSwipes.map { it to true }
        due.minWithOrNull(compareBy({ it.first.second }, { it.first.third }))?.let { (t, isSwipe) ->
            if (!isSwipe) return Decision.RunAi(t.first.pkg)
            // 刷到下一个还没到点的 AI 项目到点为止（已经到点、排在后面的等这一段刷完），至少刷一段
            val future = ready.filter { it.second > now }.minOfOrNull { (it.second - now) / 1000 } ?: Long.MAX_VALUE
            val sec = minOf(t.first.swipeLeftSec.toLong(), MAX_SWIPE_CHUNK_SEC.toLong(), future).coerceAtLeast(MIN_SWIPE_CHUNK_SEC.toLong())
            return Decision.Swipe(t.first.pkg, minOf(sec, t.first.swipeLeftSec.toLong()).toInt())
        }

        val nextDue = ready.minByOrNull { it.second }
        val window = nextDue?.let { (it.second - now) / 1000 } ?: Long.MAX_VALUE
        val swipers = apps.filter { it.swipeLeftSec >= MIN_SWIPE_CHUNK_SEC && it.swipeNextAt <= now }
        val pick = swipers.firstOrNull { it.pkg == current } ?: swipers.firstOrNull()
        if (pick != null) {
            val sec = minOf(pick.swipeLeftSec.toLong(), window, MAX_SWIPE_CHUNK_SEC.toLong())
            if (sec >= MIN_SWIPE_CHUNK_SEC) return Decision.Swipe(pick.pkg, sec.toInt())
        }
        // 刷视频在歇（遇到要体验第三方 App）：多轮时也算一个“到点再来”
        val resting = if (!revisitAllowed) null else apps.filter { it.swipeLeftSec >= MIN_SWIPE_CHUNK_SEC && it.swipeNextAt in (now + 1) until untilMs }.minByOrNull { it.swipeNextAt }
        val idle = listOfNotNull(nextDue?.let { it.second to it.first.pkg }, resting?.let { it.swipeNextAt to it.pkg }).minByOrNull { it.first }
        if (idle != null) return Decision.Idle(idle.first, idle.second)
        return Decision.Finish("今天所有项目都做完了")
    }
}
