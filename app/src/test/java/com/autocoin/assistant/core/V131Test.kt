package com.autocoin.assistant.core

import com.autocoin.assistant.action.Actuator
import com.autocoin.assistant.ai.Prompts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.3.1：轮转提前结束（Revisit 重试 / 复查）、任务页慢速拖动。 */
class V131Test {
    private val now = 1_000_000_000L
    private val until = now + 10 * 3600_000L
    private fun min(m: Int) = m * 60_000L

    private fun input(
        status: String,
        rewards: Int = 0,
        nextMin: Int? = null,
        thirdParty: Boolean = false,
        empty: Int = 0,
        nullDones: Int = 0,
        reason: String = "",
        fixed: Int = 0,
        t: Long = now,
    ) = Revisit.Input(status, reason, rewards, nextMin, thirdParty, fixed, empty, nullDones, t, until)

    // ---------------- 根因复现：以前这些情况 App 今天就再也不来了 ----------------

    @Test
    fun gaveUpIsRetriedInsteadOfDroppedForTheDay() {
        val p = Revisit.plan(input(Revisit.GAVE_UP, rewards = 3, reason = "多次恢复后仍卡住"))
        assertEquals(now + min(Revisit.ERROR_RETRY_MIN) + Revisit.COOLDOWN_MARGIN_MS, p.nextAt)
        assertNull(p.final)
        assertTrue(p.restart)
        assertEquals(0, p.emptyRuns)
        val f = Revisit.plan(input(Revisit.FAILED, reason = "启动失败"))
        assertNotNull(f.nextAt)
        assertEquals(1, f.emptyRuns)
    }

    @Test
    fun repeatedEmptyFailuresStopForTheDay() {
        // 第 2 次连续空跑：歇得更久；第 3 次：今天放弃
        val second = Revisit.plan(input(Revisit.GAVE_UP, empty = 1))
        assertEquals(now + min(2 * Revisit.ERROR_RETRY_MIN) + Revisit.COOLDOWN_MARGIN_MS, second.nextAt)
        val third = Revisit.plan(input(Revisit.FAILED, empty = 2))
        assertNull(third.nextAt)
        assertNotNull(third.final)
        // 领到过金币就清零，继续重试
        val productive = Revisit.plan(input(Revisit.GAVE_UP, rewards = 1, empty = 2))
        assertNotNull(productive.nextAt)
        assertEquals(0, productive.emptyRuns)
    }

    @Test
    fun doneWithoutCountdownIsRecheckedOnce() {
        // 模型说今天做完了（没倒计时）：先回来复查一次
        val first = Revisit.plan(input(Planner.DONE, rewards = 5))
        assertEquals(now + min(Revisit.RECHECK_MIN) + Revisit.COOLDOWN_MARGIN_MS, first.nextAt)
        assertEquals(1, first.nullDones)
        // 复查：一个没领到，模型又说做完了 → 真的完成
        val confirm = Revisit.plan(input(Planner.DONE, nullDones = first.nullDones, empty = first.emptyRuns))
        assertNull(confirm.nextAt)
        assertNotNull(confirm.final)
        // 复查时又领到了（上次是误判）→ 再复查
        val again = Revisit.plan(input(Planner.DONE, rewards = 2, nullDones = 1))
        assertNotNull(again.nextAt)
        // 第一次就空跑（多半是没找到任务）也要复查一次
        val emptyFirst = Revisit.plan(input(Planner.DONE))
        assertNotNull(emptyFirst.nextAt)
    }

    @Test
    fun cooldownStillWorksAndResetsNullDones() {
        val p = Revisit.plan(input(Planner.DONE, rewards = 3, nextMin = 19, nullDones = 1))
        assertEquals(now + min(19) + Revisit.COOLDOWN_MARGIN_MS, p.nextAt)
        assertEquals(0, p.nullDones)
        assertEquals(now + min(7) + Revisit.COOLDOWN_MARGIN_MS, Revisit.plan(input(Planner.DONE, nextMin = 19, fixed = 7)).nextAt)
        // 冷却回来连续 5 次都空跑：今天不再来
        assertNotNull(Revisit.plan(input(Planner.DONE, nextMin = 5, empty = Revisit.MAX_EMPTY_RUNS - 1)).final)
    }

    @Test
    fun thirdPartyAndLimitAndPastUntil() {
        val tp = Revisit.plan(input(Planner.DONE, nextMin = 10, thirdParty = true))
        assertEquals(now + min(10) + Revisit.COOLDOWN_MARGIN_MS, tp.nextAt)
        assertTrue(tp.restart)
        // 时长上限：歇 30 分钟
        assertEquals(now + min(Revisit.LIMIT_REST_MIN) + Revisit.COOLDOWN_MARGIN_MS, Revisit.plan(input(Planner.LIMIT, rewards = 4, reason = "达到单 App 时长上限 40 分钟")).nextAt)
        // 每次最多领取：保持原样，由调度器按结束时间排队
        val cap = Revisit.plan(input(Planner.LIMIT, rewards = 5, reason = "已领取 5 次，达到本 App 设定的 5 次"))
        assertNull(cap.nextAt)
        assertNull(cap.final)
        // 超过最晚时间：今天不再来
        val late = Revisit.plan(input(Revisit.GAVE_UP, t = until - min(5)))
        assertNull(late.nextAt)
        assertNotNull(late.final)
        // 手动停止：不动
        val stop = Revisit.plan(input(Revisit.STOPPED, empty = 2, nullDones = 1))
        assertEquals(2, stop.emptyRuns)
        assertNull(stop.nextAt)
        assertNull(stop.final)
    }

    /** 用调度器把一天串起来：单个 App 中途放弃，以前直接“轮转结束”，现在歇一会儿再来。 */
    @Test
    fun singleAppRotationNoLongerEndsAfterGiveUp() {
        fun app(status: String, nextAt: Long = 0, runs: Int = 1) =
            Planner.App("douyin", ai = true, swipe = false, revisit = true, swipeBudgetSec = 0, status = status, nextAt = nextAt, endedAt = 0, aiRuns = runs, swipeWallSec = 0, swipeEnd = "")
        val ran = setOf("douyin")
        // 旧行为：放弃 → 结束
        assertTrue(Planner.decide(now, listOf(app(Revisit.GAVE_UP)), ran, true, until, null) is Planner.Decision.Finish)
        // 新行为：RotationRunner 按 Revisit 把状态改成冷却中
        val p = Revisit.plan(input(Revisit.GAVE_UP, rewards = 2))
        val cooled = listOf(app(Planner.COOLDOWN, nextAt = p.nextAt!!))
        assertEquals(Planner.Decision.Idle(p.nextAt!!, "douyin"), Planner.decide(now, cooled, ran, true, until, null))
        assertEquals(Planner.Decision.RunAi("douyin"), Planner.decide(p.nextAt!! + 1, cooled, ran, true, until, null))
        // 一天回来 20 次以后也还能再来（以前 20 次就被悄悄跳过）
        assertEquals(Planner.Decision.RunAi("douyin"), Planner.decide(p.nextAt!! + 1, listOf(app(Planner.COOLDOWN, nextAt = p.nextAt!!, runs = 25)), ran, true, until, null))
    }

    // ---------------- 任务页慢速拖动 ----------------

    @Test
    fun dragIsSlowEnoughToAvoidFling() {
        val h = 2400
        // 半屏（AI 默认 distance 0.5）约 0.8 秒，以前是 0.4 秒
        assertEquals(800L, Actuator.dragMoveMs(1200.0, h))
        assertEquals(600L, Actuator.dragMoveMs(100.0, h))
        assertEquals(1400L, Actuator.dragMoveMs(5000.0, h))
        assertTrue(Actuator.DRAG_HOLD_MS >= 300)
        assertTrue(Prompts.DEFAULT_SYSTEM.contains("没有惯性"))
        assertTrue(Prompts.DEFAULT_SYSTEM.contains("不等于它做完了"))
    }
}
