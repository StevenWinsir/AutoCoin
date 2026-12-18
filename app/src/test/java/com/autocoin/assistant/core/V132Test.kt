package com.autocoin.assistant.core

import com.autocoin.assistant.ai.Prompts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.3.2：弹窗金币低于下限、放弃不看也计数，连续 2 次就停掉这一项（不再无休止循环）。 */
class V132Test {

    @Test
    fun twoDeclinesInARowStopTheProject() {
        // 真机：点任务 → 弹窗“额外获得18金币” → 放弃 → 又点同一个任务 → 还是 18 → 以前无休止循环
        val f = RewardFloor(minAd = 50, minBox = 0)
        assertEquals(RewardFloor.Decline.Counted(1, 50), f.onDecline("ad", 18))
        val stop = f.onDecline("ad", 18)
        assertTrue(stop is RewardFloor.Decline.Stop)
        assertTrue((stop as RewardFloor.Decline.Stop).why.contains("看广告"))
    }

    @Test
    fun realRewardBetweenDeclinesResetsTheCount() {
        // 看完一个够数的广告 → “再看一个 18 金币”放弃 → 再点任务又看了够数的：每轮都真的赚到了，不应该停
        val f = RewardFloor(50, 0)
        repeat(5) {
            assertNull(f.onReward("ad", 300))
            assertTrue(f.onDecline("ad", 18) is RewardFloor.Decline.Counted)
        }
        // 到账金币数读不出来也算真的领到了，放弃次数清零
        assertNull(f.onReward("ad", null))
        assertEquals(RewardFloor.Decline.Counted(1, 50), f.onDecline("ad", 18))
    }

    @Test
    fun lowRewardAndDeclineCountTogether() {
        val f = RewardFloor(50, 0)
        assertNull(f.onReward("ad", 20)) // 到账低于下限 1 次
        assertTrue(f.onDecline("ad", 18) is RewardFloor.Decline.Stop) // 再放弃 1 次 = 连续 2 次
        val g = RewardFloor(50, 0)
        assertTrue(g.onDecline("ad", 18) is RewardFloor.Decline.Counted)
        assertNotNull(g.onReward("ad", 20))
    }

    @Test
    fun declineIgnoredWithoutFloorAndNotLowWhenEnough() {
        val f = RewardFloor(minAd = 0, minBox = 100)
        repeat(4) { assertEquals(RewardFloor.Decline.Ignored, f.onDecline("ad", 1)) }
        assertEquals(RewardFloor.Decline.Ignored, f.onDecline(null, 1))
        assertEquals(RewardFloor.Decline.Ignored, f.onDecline("task", 1))
        assertEquals(RewardFloor.Decline.NotLow(100), f.onDecline("box", 150))
        // 金币数看不清也按低于下限算
        assertTrue(f.onDecline("box", null) is RewardFloor.Decline.Counted)
        assertTrue(f.onDecline("box", null) is RewardFloor.Decline.Stop)
        // 宝箱停了不影响看广告
        assertEquals(RewardFloor.Decline.Ignored, f.onDecline("ad", 1))
    }

    @Test
    fun countsSurviveAcrossRuns() {
        // 第一次来放弃 1 次就退出了；冷却回来再遇到 → 接着算，第 2 次就停
        val f = RewardFloor(50, 80)
        f.onDecline("ad", 18)
        f.onReward("box", 30)
        val snap = f.snapshot()
        assertEquals(mapOf("box" to 1, "skip:ad" to 1), snap)
        val g = RewardFloor(50, 80, initial = snap)
        assertTrue(g.onDecline("ad", 18) is RewardFloor.Decline.Stop)
        assertNotNull(g.onReward("box", 30))
        assertEquals(emptyMap<String, Int>(), RewardFloor(50, 80, initial = mapOf("ad" to 0, "skip:box" to 0)).snapshot())
    }

    @Test
    fun parserKeepsSkipCoinsOnlyForDeclineSteps() {
        val ok = ActionParser.parse("""{"action":"tap_mark","mark":3,"reward_done":false,"skip_coins":18,"reward_kind":"广告"}""") as ParseResult.Ok
        val a = (ActionParser.validate(ok.action, setOf(3), 40) as ParseResult.Ok).action
        assertEquals(18, a.skipCoins)
        assertEquals("ad", a.rewardKind)
        assertNull(a.rewardCoins)
        // 看不清数字填 0：仍是放弃，金币数不明
        val z = ActionParser.parse("""{"action":"back","skip_coins":0,"reward_kind":"box"}""") as ParseResult.Ok
        val b = (ActionParser.validate(z.action, emptySet(), 40) as ParseResult.Ok).action
        assertEquals(0, b.skipCoins)
        assertEquals("box", b.rewardKind)
        // 等待 / 领取那一步不会是放弃
        val w = ActionParser.parse("""{"action":"wait","seconds":3,"skip_coins":18,"reward_kind":"ad"}""") as ParseResult.Ok
        val c = (ActionParser.validate(w.action, emptySet(), 40) as ParseResult.Ok).action
        assertNull(c.skipCoins)
        assertNull(c.rewardKind)
        val r = ActionParser.parse("""{"action":"tap_mark","mark":3,"reward_done":true,"reward_coins":300,"reward_kind":"ad","skip_coins":18}""") as ParseResult.Ok
        val d = (ActionParser.validate(r.action, setOf(3), 40) as ParseResult.Ok).action
        assertNull(d.skipCoins)
        assertEquals(300, d.rewardCoins)
    }

    @Test
    fun inferDeclineFromReasonWhenFieldMissing() {
        assertEquals("ad" to 18, RewardFloor.inferDecline("弹窗：额外获得18金币", "18金币低于下限50，放弃不看", null))
        assertEquals("box" to 30, RewardFloor.inferDecline("宝箱弹窗 看视频再领30金币", "金币太少，关闭", null))
        assertEquals("ad" to null, RewardFloor.inferDecline("弹窗", "奖励低于下限，点放弃", null))
        // 普通的关闭广告 / 跟金币无关的理由：不算
        assertNull(RewardFloor.inferDecline("已成功领取4000金币", "关闭广告", null))
        assertNull(RewardFloor.inferDecline("升级弹窗", "点以后再说", null))
    }

    @Test
    fun promptsDescribeSkipCoins() {
        assertTrue(Prompts.DEFAULT_SYSTEM.contains("skip_coins"))
        assertTrue(Prompts.DEFAULT_SYSTEM.contains("\"skip_coins\":null"))
        val n = Prompts.floorNote(50, 0, true, true)
        assertTrue(n.contains("skip_coins") && n.contains("连续 2 次"))
        val schema = Prompts.ACTION_SCHEMA.toString()
        assertTrue(schema.contains("skip_coins"))
    }
}
