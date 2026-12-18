package com.autocoin.assistant.core

import com.autocoin.assistant.ai.Prompts
import com.autocoin.assistant.data.AppDay
import com.autocoin.assistant.data.AppTask
import com.autocoin.assistant.data.ConfigIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.2 真机问题修复：金币下限、第三方 App、省 token、刷视频歇一会儿。 */
class V12Test {

    // ---------------- 1. 单次奖励金币下限 ----------------

    @Test
    fun floorStopsAfterTwoLowRewardsInARow() {
        val f = RewardFloor(minAd = 50, minBox = 0)
        assertNull(f.onReward("ad", 18))
        assertEquals(1, f.lowCount("ad"))
        assertNotNull(f.onReward("ad", 20))
        // 中间来一次够数的就重新计
        val g = RewardFloor(50, 0)
        assertNull(g.onReward("ad", 18))
        assertNull(g.onReward("ad", 1129))
        assertNull(g.onReward("ad", 18))
        assertEquals(1, g.lowCount("ad"))
    }

    @Test
    fun floorIgnoresUnknownAndUnsetItems() {
        val f = RewardFloor(minAd = 0, minBox = 100)
        // 看广告没设下限：再低也不停
        repeat(5) { assertNull(f.onReward("ad", 1)) }
        // 读不到金币数 / 不知道是哪一项：不判断
        repeat(5) { assertNull(f.onReward("box", null)) }
        repeat(5) { assertNull(f.onReward(null, 1)) }
        assertNull(f.onReward("box", 30))
        assertTrue(f.onReward("box", 30)!!.contains("开宝箱"))
    }

    @Test
    fun rewardFieldsParsedAndNormalizedForTapToo() {
        val r = ActionParser.parse("""{"action":"tap_mark","mark":3,"reward_done":true,"reward_coins":18,"reward_kind":"广告"}""") as ParseResult.Ok
        val v = ActionParser.validate(r.action, setOf(3), 40) as ParseResult.Ok
        assertEquals(18, v.action.rewardCoins)
        assertEquals("ad", v.action.rewardKind)
        // 没领取时不保留
        val n = ActionParser.parse("""{"action":"tap_mark","mark":3,"reward_done":false,"reward_coins":18,"reward_kind":"ad"}""") as ParseResult.Ok
        val nv = ActionParser.validate(n.action, setOf(3), 40) as ParseResult.Ok
        assertNull(nv.action.rewardCoins)
        assertNull(nv.action.rewardKind)
        // 不合理的数当作没读出来
        val z = ActionParser.parse("""{"action":"back","reward_done":true,"reward_coins":0,"reward_kind":"box"}""") as ParseResult.Ok
        val zv = ActionParser.validate(z.action, emptySet(), 40) as ParseResult.Ok
        assertNull(zv.action.rewardCoins)
        assertEquals("box", zv.action.rewardKind)
    }

    @Test
    fun floorNoteOnlyForEnabledItemsWithFloor() {
        assertEquals("", Prompts.floorNote(0, 0, true, true))
        assertEquals("", Prompts.floorNote(50, 0, false, true))
        val n = Prompts.floorNote(50, 80, true, true)
        assertTrue(n.contains("看广告每次至少 50") && n.contains("开宝箱每次至少 80") && n.contains("最高"))
    }

    @Test
    fun aiLeftHonoursStoppedItems() {
        val t = AppTask(pkg = "p", doAds = true, doBox = true)
        assertTrue(t.aiLeft(AppDay()))
        assertTrue(t.aiLeft(AppDay(adsEnd = "低")))
        assertFalse(t.aiLeft(AppDay(adsEnd = "低", boxEnd = "低")))
        assertFalse(t.copy(doBox = false).aiLeft(AppDay(adsEnd = "低")))
    }

    @Test
    fun swipeRatePerMinute() {
        assertNull(SwipeMath.coinsPerMin(100, 0, 130, 60_000)) // 间隔太短
        assertEquals(10.0, SwipeMath.coinsPerMin(100, 0, 130, 180_000)!!, 0.01)
        assertNull(SwipeMath.coinsPerMin(100, 0, 90, 180_000)) // 读错了（变少）
        assertNull(SwipeMath.coinsPerMin(null, 0, 90, 180_000))
    }

    @Test
    fun schemasCarryNewFields() {
        val a = Prompts.ACTION_SCHEMA.toString()
        assertTrue(a.contains("reward_coins") && a.contains("reward_kind"))
        val s = Prompts.SWIPE_CHECK_SCHEMA.toString()
        assertTrue(s.contains("third_party") && s.contains("coins"))
        assertTrue(Prompts.DEFAULT_SYSTEM.contains("reward_coins"))
    }

    @Test
    fun configCarriesFloors() {
        val c = ConfigIO.parse("""{"format":"autocoin-config","apps":[{"pkg":"a.b","minAdCoins":50,"minBoxCoins":30,"minSwipeCoinsPerMin":20}],"closeAfterApp":true}""")
        val t = c.apps!!.first()
        assertEquals(50, t.minAdCoins)
        assertEquals(30, t.minBoxCoins)
        assertEquals(20, t.minSwipeCoinsPerMin)
    }

    // ---------------- 4. 第三方 App ----------------

    @Test
    fun thirdPartyTextIsRecognised() {
        assertNotNull(ThirdParty.hit(listOf("12秒后可领取", "打开淘宝App体验30秒，继续领取金币")))
        assertNotNull(ThirdParty.hit(listOf("去体验")))
        assertNotNull(ThirdParty.hit(listOf("下载应用领取奖励")))
        assertNotNull(ThirdParty.hit(listOf("体验 15 秒")))
        assertNull(ThirdParty.hit(listOf("12秒后可领取4000金币", "关闭", "已成功领取")))
        assertNull(ThirdParty.hit(listOf("看视频领金币", "开宝箱得金币", "立即领取")))
        assertTrue("去体验" in ThirdParty.DENY && "立即打开" in ThirdParty.DENY)
    }

    // ---------------- 5. 省 token（不丢信息） ----------------

    @Test
    fun compactElementsDropsOnlyExactNearDuplicates() {
        val raw = """
            #1 "看广告赚金币" (500,400) 可点
            #2 "看广告赚金币" (505,402) 可点
            #3 "看广告赚金币" (500,700) 可点
            #4 "去领取" (850,400) 可点
            #5 "去领取" (850,400)
        """.trimIndent()
        val out = Prompts.compactElements(raw)
        assertTrue(out.contains("#1 ") && !out.contains("#2 ") && out.contains("#3 ") && out.contains("#4 ") && out.contains("#5 "))
        val long = "#7 \"" + "很".repeat(80) + "\" (10,10)"
        assertTrue(Prompts.compactElements(long).contains("很".repeat(50) + "…"))
        // 非元素行原样保留
        assertTrue(Prompts.compactElements("（没有读到元素）").contains("没有读到元素"))
    }

    @Test
    fun trimElementsCapsLines() {
        val raw = (1..100).joinToString("\n") { "#$it \"元素$it\" (${it * 9},${it * 9})" }
        val out = Prompts.trimElements(raw, 40)
        assertEquals(41, out.lines().size)
        assertTrue(out.lines().last().contains("还有 60 行"))
    }

    @Test
    fun userTextCarriesNotes() {
        val t = Prompts.userText("抖音", "任务", 3, 300, 0, emptyList(), emptyList(), "#1 \"赚钱\" (500,950) 可点", notes = listOf("不要再在 A 和 B 之间来回"))
        assertTrue(t.contains("【本次已发现") && t.contains("不要再在 A 和 B 之间来回"))
        val t2 = Prompts.userText("抖音", "任务", 3, 300, 0, emptyList(), emptyList(), "#1 \"赚钱\" (500,950) 可点")
        assertFalse(t2.contains("【本次已发现"))
    }

    // ---------------- 刷视频歇一会儿（第三方 App） ----------------

    private val now = 1_000_000_000L
    private val until = now + 10 * 3600_000L

    @Test
    fun restingSwipeIsSkippedThenIdlesUntilRestEnds() {
        val a = Planner.App("dy", ai = false, swipe = true, revisit = true, swipeBudgetSec = 1800, status = "未开始", nextAt = 0, endedAt = 0, aiRuns = 0, swipeWallSec = 0, swipeEnd = "", swipeNextAt = now + 30 * 60_000L)
        assertEquals(Planner.Decision.Idle(now + 30 * 60_000L, "dy"), Planner.decide(now, listOf(a), emptySet(), true, until, null))
        assertTrue(Planner.decide(now + 31 * 60_000L, listOf(a), emptySet(), true, until, null) is Planner.Decision.Swipe)
        // 单独运行（不做多轮）：不等
        assertTrue(Planner.decide(now, listOf(a), emptySet(), false, until, null) is Planner.Decision.Finish)
    }
}
