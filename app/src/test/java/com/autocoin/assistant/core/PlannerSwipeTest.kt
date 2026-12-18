package com.autocoin.assistant.core

import com.autocoin.assistant.ai.Prompts
import com.autocoin.assistant.data.ConfigIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlannerTest {
    private val now = 1_000_000_000L
    private val until = now + 10 * 3600_000L
    private fun min(m: Int) = m * 60_000L

    private fun app(
        pkg: String,
        status: String = "未开始",
        ai: Boolean = true,
        swipe: Boolean = false,
        revisit: Boolean = true,
        nextAt: Long = 0,
        endedAt: Long = 0,
        runs: Int = 0,
        budgetMin: Int = 30,
        swipeWall: Int = 0,
        swipeEnd: String = "",
    ) = Planner.App(pkg, ai, swipe, revisit, budgetMin * 60, status, nextAt, endedAt, runs, swipeWall, swipeEnd)

    @Test
    fun firstPassInConfigOrder() {
        val d = Planner.decide(now, listOf(app("a"), app("b")), emptySet(), true, until, null)
        assertEquals(Planner.Decision.RunAi("a"), d)
        val d2 = Planner.decide(now, listOf(app("a", status = Planner.DONE), app("b")), setOf("a"), true, until, null)
        assertEquals(Planner.Decision.RunAi("b"), d2)
    }

    @Test
    fun cooldownIdlesThenRevisits() {
        val apps = listOf(app("douyin", status = Planner.COOLDOWN, nextAt = now + min(20), runs = 1), app("xifan", status = Planner.DONE, runs = 1))
        val d = Planner.decide(now, apps, setOf("douyin", "xifan"), true, until, null)
        assertEquals(Planner.Decision.Idle(now + min(20), "douyin"), d)
        val later = Planner.decide(now + min(21), apps, setOf("douyin", "xifan"), true, until, null)
        assertEquals(Planner.Decision.RunAi("douyin"), later)
    }

    @Test
    fun freshPressRespectsCooldown() {
        // 冷却还没到时再点 ▶：不立刻重跑（省 token），先跑别的
        val apps = listOf(app("douyin", status = Planner.COOLDOWN, nextAt = now + min(5)), app("kuaishou"))
        assertEquals(Planner.Decision.RunAi("kuaishou"), Planner.decide(now, apps, emptySet(), true, until, null))
    }

    @Test
    fun noRevisitWhenDisabledOrPastUntil() {
        val cool = listOf(app("douyin", status = Planner.COOLDOWN, nextAt = now + min(20), runs = 1))
        assertTrue(Planner.decide(now, cool, setOf("douyin"), false, until, null) is Planner.Decision.Finish)
        assertTrue(Planner.decide(now, cool, setOf("douyin"), true, now + min(10), null) is Planner.Decision.Finish)
        val perApp = listOf(app("douyin", status = Planner.COOLDOWN, nextAt = now + min(20), revisit = false, runs = 1))
        assertTrue(Planner.decide(now, perApp, setOf("douyin"), true, until, null) is Planner.Decision.Finish)
        val many = listOf(app("douyin", status = Planner.COOLDOWN, nextAt = now + min(20), runs = Planner.MAX_AI_RUNS))
        assertTrue(Planner.decide(now, many, setOf("douyin"), true, until, null) is Planner.Decision.Finish)
    }

    @Test
    fun limitRequeuesAfterOthers() {
        // 喜番领满“每次最多领取”→ 到上限，等别的 App 跑完再接着来
        val apps = listOf(app("xifan", status = Planner.LIMIT, endedAt = now - 1000, runs = 1), app("douyin"))
        assertEquals(Planner.Decision.RunAi("douyin"), Planner.decide(now, apps, setOf("xifan"), true, until, null))
        val apps2 = listOf(app("xifan", status = Planner.LIMIT, endedAt = now - 1000, runs = 1), app("douyin", status = Planner.DONE, runs = 1))
        assertEquals(Planner.Decision.RunAi("xifan"), Planner.decide(now, apps2, setOf("xifan", "douyin"), true, until, null))
    }

    @Test
    fun swipeFillsCooldownGap() {
        val apps = listOf(
            app("douyin", status = Planner.COOLDOWN, nextAt = now + min(18), runs = 1, swipe = true, budgetMin = 60),
            app("xifan", status = Planner.DONE, runs = 1),
        )
        val d = Planner.decide(now, apps, setOf("douyin", "xifan"), true, until, "douyin")
        assertEquals(Planner.Decision.Swipe("douyin", 18 * 60), d)
        // 预算只剩 5 分钟
        val small = apps.map { if (it.pkg == "douyin") it.copy(swipeWallSec = 55 * 60) else it }
        assertEquals(Planner.Decision.Swipe("douyin", 5 * 60), Planner.decide(now, small, setOf("douyin", "xifan"), true, until, null))
        // 下一个任务 1 分钟后就到：不值得开始刷，直接等
        val soon = apps.map { if (it.pkg == "douyin") it.copy(nextAt = now + min(1)) else it }
        assertTrue(Planner.decide(now, soon, setOf("douyin", "xifan"), true, until, null) is Planner.Decision.Idle)
    }

    @Test
    fun swipeOnlyAppAndStopReasons() {
        val apps = listOf(app("kuaishou", ai = false, swipe = true, budgetMin = 30))
        assertEquals(Planner.Decision.Swipe("kuaishou", Planner.MAX_SWIPE_CHUNK_SEC), Planner.decide(now, apps, emptySet(), true, until, null))
        val ended = listOf(app("kuaishou", ai = false, swipe = true, swipeEnd = "金币不再增加"))
        assertTrue(Planner.decide(now, ended, emptySet(), true, until, null) is Planner.Decision.Finish)
        val used = listOf(app("kuaishou", ai = false, swipe = true, budgetMin = 30, swipeWall = 30 * 60))
        assertTrue(Planner.decide(now, used, emptySet(), true, until, null) is Planner.Decision.Finish)
    }

    @Test
    fun dueAiBeatsSwipe() {
        val apps = listOf(
            app("kuaishou", ai = false, swipe = true),
            app("douyin", status = Planner.COOLDOWN, nextAt = now - 1, runs = 1),
        )
        assertEquals(Planner.Decision.RunAi("douyin"), Planner.decide(now, apps, setOf("douyin"), true, until, "kuaishou"))
    }
}

class SwipeMathTest {
    /** 32×32 挂件：白底圆盘 + 进度弧（angle 度），四个角是背景色 bg。 */
    private fun widget(angle: Double, bg: Int, inner: Int = 0xFFFFFFFF.toInt()): IntArray = IntArray(32 * 32) { i ->
        val x = (i % 32 + 0.5) / 32 - 0.5
        val y = (i / 32 + 0.5) / 32 - 0.5
        val r = Math.sqrt(x * x + y * y)
        val a = (Math.toDegrees(Math.atan2(x, -y)) + 360) % 360
        when {
            r > 0.5 -> bg
            r > 0.38 && a <= angle -> 0xFFFFAA00.toInt()
            r > 0.38 -> 0xFFCCCCCC.toInt()
            else -> inner
        }
    }

    /** 喂一串帧，返回每帧的判断。 */
    private fun feed(frames: List<IntArray>): List<SwipeMath.Tick> {
        val w = SwipeMath.StepWatcher()
        return frames.map { w.tick(it) }
    }

    @Test
    fun ringMovingVsStatic() {
        // 圈每秒走 18°（20 秒一圈）：预热 6 帧后一直是“在走”
        val moving = feed((0..20).map { widget(it * 18.0, 0xFF000000.toInt()) })
        assertTrue(moving.drop(6).all { it == SwipeMath.Tick.MOVING })
        val still = feed((0..20).map { widget(90.0, 0xFF000000.toInt()) })
        assertTrue(still.drop(6).all { it == SwipeMath.Tick.STATIC })
        // 很慢（90 秒一圈：每秒 4°）大部分时间也能看出来
        val slow = feed((0..30).map { widget(100.0 + it * 4.0, 0) })
        assertTrue(slow.drop(6).count { it == SwipeMath.Tick.MOVING } >= 18)
    }

    @Test
    fun busyBackgroundBehindRoundWidgetIsIgnored() {
        // 圈停了，但四个角露出的背景每秒都在剧烈变化：不能当成“在涨”
        val colors = listOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt(), 0xFFFFFF00.toInt(), 0xFF00FFFF.toInt(), 0xFFFF00FF.toInt())
        val ticks = feed((0..20).map { widget(90.0, colors[it % colors.size]) })
        assertTrue(ticks.drop(6).all { it == SwipeMath.Tick.STATIC })
    }

    @Test
    fun translucentWidgetIsUncertainNotStatic() {
        // 挂件全透明、整块每秒乱变：看不准（不会误判为不动而提前停刷，也不会当成在涨）
        val frames = (0..12).map { k -> IntArray(32 * 32) { i -> if ((i * 7 + k * 13) % 3 == 0) 0xFF202020.toInt() else 0xFFE0E0E0.toInt() } }
        assertTrue(feed(frames).drop(6).all { it == SwipeMath.Tick.UNCERTAIN })
    }

    @Test
    fun leaveRulesHonourMaxAndMin() {
        val earning = SwipeMath.Video(6).apply { repeat(5) { add(SwipeMath.Tick.MOVING) } }
        // 最多秒是硬上限：金币一直在涨也到点就走
        assertNotNull(SwipeMath.leaveReason(20, 8, 20, earning, looped = false))
        assertNull(SwipeMath.leaveReason(12, 8, 20, earning, looped = false))
        // 没到最少秒：连续 6 秒不动才提前走
        val quiet = SwipeMath.Video(6).apply { repeat(3) { add(SwipeMath.Tick.MOVING) }; repeat(3) { add(SwipeMath.Tick.STATIC) } }
        assertNull(SwipeMath.leaveReason(6, 8, 20, quiet, looped = false))
        // 过了最少秒：连续 3 秒不动就走
        assertNotNull(SwipeMath.leaveReason(9, 8, 20, quiet, looped = false))
        // 过了最少秒且重播了：走
        assertNotNull(SwipeMath.leaveReason(9, 8, 20, earning, looped = true))
        assertNull(SwipeMath.leaveReason(5, 8, 20, earning, looped = true))
    }

    @Test
    fun templateMatchesSameWidgetOnly() {
        val red = 0xFFE03228.toInt()
        val a = widget(40.0, 0xFF000000.toInt(), red)
        val b = widget(300.0, 0xFF336699.toInt(), red) // 进度和背景都变了，中心图标不变
        assertTrue(SwipeMath.Template.matches(a, b))
        val page = IntArray(32 * 32) { 0xFFF5F5F5.toInt() } // 赚钱页白底
        assertTrue(!SwipeMath.Template.matches(a, page))
        val back = SwipeMath.Template.decode(SwipeMath.Template.encode(a))!!
        assertTrue(SwipeMath.Template.similarity(a, back) > 0.99)
    }

    @Test
    fun videoStallsAfterSixStaticSeconds() {
        val v = SwipeMath.Video(6)
        repeat(5) { v.add(SwipeMath.Tick.STATIC) }
        assertTrue(!v.stalled)
        v.add(SwipeMath.Tick.UNCERTAIN) // 看不准不打断也不累加
        assertTrue(!v.stalled)
        v.add(SwipeMath.Tick.STATIC)
        assertTrue(v.stalled)
        assertTrue(!v.earning)
        val ok = SwipeMath.Video(6)
        repeat(3) { ok.add(SwipeMath.Tick.MOVING) }
        ok.add(SwipeMath.Tick.UNCERTAIN)
        assertTrue(ok.earning)
        assertEquals(3.5, ok.effective, 1e-9)
    }

    @Test
    fun sessionAsksModelWhenCoinsStop() {
        val s = SwipeMath.Session(stallVideos = 4)
        fun video(moving: Int, static: Int) = SwipeMath.Video(6).apply {
            repeat(moving) { add(SwipeMath.Tick.MOVING) }
            repeat(static) { add(SwipeMath.Tick.STATIC) }
        }
        repeat(3) { s.add(video(10, 0)) }
        assertNull(s.needCheck())
        repeat(3) { s.add(video(0, 6)) }
        assertNull(s.needCheck())
        s.add(video(0, 6))
        assertNotNull(s.needCheck())
        s.resetCheck()
        assertNull(s.needCheck())
        // 背景剧烈变化、挂件半透明：大部分“看不准”的视频不计入连续不动
        val busy = SwipeMath.Session(stallVideos = 2)
        repeat(5) { busy.add(SwipeMath.Video(6).apply { repeat(8) { add(SwipeMath.Tick.UNCERTAIN) }; add(SwipeMath.Tick.STATIC) }) }
        assertEquals(0, busy.deadInRow)
        // 走得很慢 / 时有时无：单个不算“不动”，但整体有效率太低也要问
        val slow = SwipeMath.Session(stallVideos = 4, window = 8, minEfficiency = 0.15)
        repeat(8) { slow.add(video(2, 18)) }
        assertNotNull(slow.needCheck())
    }

    @Test
    fun widgetBoxSanity() {
        assertNull(SwipeMath.sanitizeWidget(0, 0, 900, 900))
        val b = SwipeMath.sanitizeWidget(60, 400, 70, 405)!!
        assertTrue(b.width >= 40 && b.height >= 20)
    }
}

class RoundOneOneTest {
    @Test
    fun doneCarriesNextMin() {
        val r = ActionParser.parse("""{"action":"done","reason":"按钮显示18:02","next_min":19}""") as ParseResult.Ok
        val v = ActionParser.validate(r.action, emptySet(), 40) as ParseResult.Ok
        assertEquals(19, v.action.nextMin)
        val n = ActionParser.validate((ActionParser.parse("""{"action":"done","next_min":null}""") as ParseResult.Ok).action, emptySet(), 40) as ParseResult.Ok
        assertNull(n.action.nextMin)
        val z = ActionParser.validate((ActionParser.parse("""{"action":"done","next_min":0}""") as ParseResult.Ok).action, emptySet(), 40) as ParseResult.Ok
        assertNull(z.action.nextMin)
    }

    @Test
    fun schemaAndPromptMentionNextMin() {
        assertTrue(Prompts.ACTION_SCHEMA.toString().contains("next_min"))
        assertTrue(Prompts.DEFAULT_SYSTEM.contains("next_min"))
        assertTrue(Prompts.SWIPE_CHECK_SCHEMA.toString().contains("widget"))
        assertEquals("", Prompts.projectNote(true, true))
        assertTrue(Prompts.projectNote(true, false).contains("不开宝箱"))
        assertTrue(Prompts.projectNote(false, true).contains("只开宝箱"))
    }

    @Test
    fun configCarriesNewFields() {
        val c = ConfigIO.parse(
            """{"format":"autocoin-config","revisitEnabled":false,"revisitUntil":"21:00",
               "apps":[{"pkg":"com.kuaishou.nebula","doAds":false,"doSwipe":true,"swipeMinutes":45}]}""",
        )
        assertEquals(false, c.revisitEnabled)
        assertEquals("21:00", c.revisitUntil)
        val a = c.apps!!.single()
        assertTrue(!a.doAds && a.doBox && a.doSwipe && a.swipeMinutes == 45 && a.hasAi)
        // 老版本导出的配置没有新字段：默认看广告 + 宝箱、冷却后再来、不刷视频
        val old = ConfigIO.parse("""{"format":"autocoin-config","apps":[{"pkg":"com.kwai.theater","maxRewards":20}]}""").apps!!.single()
        assertTrue(old.doAds && old.doBox && old.revisit && !old.doSwipe)
    }
}
