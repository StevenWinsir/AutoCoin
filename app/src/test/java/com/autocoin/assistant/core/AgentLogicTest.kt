package com.autocoin.assistant.core

import com.autocoin.assistant.ai.LlmClient
import com.autocoin.assistant.ai.Prompts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionParserTest {
    private fun ok(raw: String): AgentAction {
        val r = ActionParser.parse(raw)
        assertTrue("应解析成功：$r", r is ParseResult.Ok)
        return (r as ParseResult.Ok).action
    }

    @Test
    fun parsesPlainJson() {
        val a = ok("""{"observation":"广告","reason":"等","action":"wait","mark":null,"x":null,"y":null,"direction":null,"distance":null,"seconds":29,"reward_done":false}""")
        assertEquals(AgentAction.WAIT, a.action)
        assertEquals(29, a.seconds)
    }

    @Test
    fun stripsFencesAndProse() {
        val a = ok("好的，下一步：\n```json\n{\"action\":\"tap_xy\",\"x\":\"520\",\"y\":73.4,\"reason\":\"点 {×}\",\"reward_done\":\"true\"}\n```\n以上")
        assertEquals(AgentAction.TAP_XY, a.action)
        assertEquals(520, a.x)
        assertEquals(73, a.y)
        assertTrue(a.rewardDone)
        assertEquals("点 {×}", a.reason)
    }

    @Test
    fun aliasesAndPointArray() {
        assertEquals(AgentAction.TAP_MARK, ok("""{"action":"click","mark":3}""").action)
        val p = ok("""{"action":"tap","point":[100,200]}""")
        assertEquals(AgentAction.TAP_XY, p.action)
        assertEquals(100, p.x)
        assertEquals(AgentAction.DONE, ok("""{"action":"Finish"}""").action)
        assertEquals(12, ok("""{"action":"wait","seconds":"12s"}""").seconds)
    }

    @Test
    fun rejectsGarbage() {
        assertTrue(ActionParser.parse("") is ParseResult.Err)
        assertTrue(ActionParser.parse("我不知道") is ParseResult.Err)
        assertTrue(ActionParser.parse("""{"action":"fly"}""") is ParseResult.Err)
        assertTrue(ActionParser.parse("""{"reason":"x"}""") is ParseResult.Err)
    }

    @Test
    fun validateRules() {
        val ids = setOf(1, 2, 3)
        // 编号不存在但有坐标 → 转为坐标点击
        val v1 = ActionParser.validate(AgentAction(AgentAction.TAP_MARK, mark = 9, x = 10, y = 20), ids, 40)
        assertEquals(AgentAction.TAP_XY, (v1 as ParseResult.Ok).action.action)
        assertTrue(ActionParser.validate(AgentAction(AgentAction.TAP_MARK, mark = 9), ids, 40) is ParseResult.Err)
        assertTrue(ActionParser.validate(AgentAction(AgentAction.TAP_XY, x = 1200, y = 5), ids, 40) is ParseResult.Err)
        val w = ActionParser.validate(AgentAction(AgentAction.WAIT, seconds = 300), ids, 40) as ParseResult.Ok
        assertEquals(40, w.action.seconds)
        val s = ActionParser.validate(AgentAction(AgentAction.SWIPE), ids, 40) as ParseResult.Ok
        assertEquals("up", s.action.direction)
        assertEquals(0.5, s.action.distance!!, 1e-9)
        assertTrue(ActionParser.validate(AgentAction(AgentAction.SWIPE, direction = "north"), ids, 40) is ParseResult.Err)
    }
}

class DenyRulesTest {
    private val deny = DenyRules.split("下载,安装,秒杀,允许,打开App")
    private val allow = DenyRules.split("不允许,无需下载")

    @Test
    fun hitsAndAllows() {
        assertEquals("下载", DenyRules.hit("立即下载", deny, allow))
        assertEquals("秒杀", DenyRules.hit("立即 秒杀", deny, allow))
        assertEquals("打开App", DenyRules.hit("打开app领取", deny, allow))
        assertNull(DenyRules.hit("不允许", deny, allow))
        assertNull(DenyRules.hit("立即领取", deny, allow))
        assertNull(DenyRules.hit("", deny, allow))
    }

    @Test
    fun elementAtPicksSmallestLabeled() {
        data class E(val b: Box, val l: String)
        val items = listOf(
            E(Box(0, 790, 720, 1568), "adClicked"), // 大卡片（> 30% 屏幕面积会被忽略）
            E(Box(72, 1355, 648, 1447), "立即秒杀"),
            E(Box(100, 1360, 200, 1400), ""),
        )
        val hit = DenyRules.elementAt(items, 300, 1400, 720L * 1600, { it.b }, { it.l })
        assertEquals("立即秒杀", hit?.l)
        assertNull(DenyRules.elementAt(items, 300, 900, 720L * 1600, { it.b }, { it.l }))
    }
}

class SelectorDedupeTest {
    @Test
    fun dropsTextRepeatedByClickableParent() {
        val cands = listOf(
            Candidate(Box(0, 1476, 180, 1568), "推荐", "FrameLayout", true, 0),
            Candidate(Box(60, 1500, 120, 1540), "推荐", "TextView", false, 1),
            Candidate(Box(560, 520, 700, 590), "去观看", "TextView", false, 2),
        )
        val out = MarkSelector.select(cands, 720, 1600, 80)
        assertEquals(listOf("去观看", "推荐"), out.map { it.label })
        assertTrue(out.first { it.label == "推荐" }.interactive)
    }
}

class LlmMiscTest {
    @Test
    fun endpointNormalization() {
        assertEquals("https://api.x.com/v1/chat/completions", LlmClient.endpoint("https://api.x.com/v1/")!!.toString())
        assertEquals("http://10.0.2.2:8765/v1/chat/completions", LlmClient.endpoint("http://10.0.2.2:8765/v1/chat/completions")!!.toString())
        assertNull(LlmClient.endpoint("api.x.com/v1"))
    }

    @Test
    fun promptsContainKeyParts() {
        assertNotNull(Prompts.presetFor("com.kwai.theater"))
        val t = Prompts.userText("喜番", "任务", 3, 125, 1, listOf("#2 wait 5s"), listOf("反馈"), "#1 \"福利\" (625,951) 可点")
        assertTrue(t.contains("第 3 步") && t.contains("2 分 5 秒") && t.contains("#1 \"福利\"") && t.contains("- 反馈"))
        assertTrue(Prompts.ACTION_SCHEMA.toString().contains("\"strict\":true"))
    }
}

class GuardsTest {
    @Test
    fun rewardCounterDedupesR2Pattern() {
        // R2 真机日志的真实序列：wait → 关闭(rd) → 再看1个·立即领取(rd) → wait → 关闭(rd) → 放弃奖励(rd)
        val c = RewardCounter()
        c.onWait()
        assertTrue(c.claim())
        assertTrue(!c.claim())
        c.onWait()
        assertTrue(c.claim())
        assertTrue(!c.claim())
        // 第一次（启动后还没等待过）也计入
        assertTrue(RewardCounter().claim())
    }

    @Test
    fun loopDetectorFindsTwoStateAlternation() {
        val d = LoopDetector(window = 8, sameBits = 2)
        val a = 0x0F0F0F0FL
        val b = 0x7777_0000_FFFFL
        var hit = false
        repeat(4) {
            hit = d.add("tap|去观看||", a) || hit
            hit = d.add("back|||", b) || hit
        }
        assertTrue(hit)
    }

    @Test
    fun loopDetectorIgnoresNormalAdFlow() {
        // 去观看(福利页) → 关闭(广告A) → 立即领取(弹窗) → 关闭(广告B) …：画面每次不同，不算循环
        val d = LoopDetector()
        var hit = false
        for (i in 0 until 12) {
            val sig = if (i % 2 == 0) "tap||481|73" else "tap|立即领取|360|955"
            hit = d.add(sig, i.toLong() * 0x1111_1111L) || hit
        }
        assertTrue(!hit)
        // 同一个动作原地重复不算“交替循环”（由画面不变检测处理）
        val d2 = LoopDetector()
        var hit2 = false
        repeat(10) { hit2 = d2.add("tap|x||", 5L) || hit2 }
        assertTrue(!hit2)
    }

    @Test
    fun signatureBucketsCoordinates() {
        val s1 = LoopDetector.signature(AgentAction(AgentAction.TAP_XY, x = 481, y = 73), null)
        val s2 = LoopDetector.signature(AgentAction(AgentAction.TAP_XY, x = 483, y = 74), null)
        assertTrue(LoopDetector.sameSig(s1, s2))
        // v1.2：829 和 853 以前落在不同的 50 格里
        assertTrue(LoopDetector.sameSig(LoopDetector.signature(AgentAction(AgentAction.TAP_XY, x = 829, y = 285), null), LoopDetector.signature(AgentAction(AgentAction.TAP_XY, x = 853, y = 300), null)))
        // 点编号和点坐标点的是同一个按钮
        val mark = LoopDetector.signature(AgentAction(AgentAction.TAP_MARK, mark = 37), "[id:kjm]", 500, 943)
        assertTrue(LoopDetector.sameSig(mark, LoopDetector.signature(AgentAction(AgentAction.TAP_XY, x = 500, y = 910), null)))
        assertTrue(!LoopDetector.sameSig(mark, LoopDetector.signature(AgentAction(AgentAction.TAP_XY, x = 826, y = 296), null)))
        assertTrue(LoopDetector.sameSig(LoopDetector.signature(AgentAction(AgentAction.TAP_MARK, mark = 3), "去观看"), LoopDetector.signature(AgentAction(AgentAction.TAP_MARK, mark = 9), "去观看")))
        assertEquals("点「去观看」", LoopDetector.describe(LoopDetector.signature(AgentAction(AgentAction.TAP_MARK, mark = 3), "去观看")))
    }

    @Test
    fun loopDetectorCatchesEarnPageToFeedPingPong() {
        // v1.2 真机：赚钱页（每次一样）点“去看视频” → 首页视频流（每次不同的视频）点“赚钱” → 赚钱页 …
        val d = LoopDetector()
        val earn = 0x1234_5678_9ABCL
        var hit = false
        for (i in 0 until 8) {
            hit = if (i % 2 == 0) {
                d.add(LoopDetector.signature(AgentAction(AgentAction.TAP_XY, x = 820 + i * 2, y = 285 + i), null), earn) || hit
            } else {
                d.add(LoopDetector.signature(AgentAction(AgentAction.TAP_MARK, mark = 37), "[id:kjm]", 500, 943), i * 0x0F0F_0F0F_0F0FL) || hit
            }
        }
        assertTrue(hit)
        assertTrue(d.lastLoop != null)
    }

    @Test
    fun recoveryLadderEscalatesAndCalms() {
        val l = RecoveryLadder(calmSteps = 3)
        assertEquals(RecoveryLadder.Step.BACK_1, l.next())
        assertEquals(RecoveryLadder.Step.BACK_3, l.next())
        repeat(3) { l.onNormalStep() }
        assertEquals(RecoveryLadder.Step.BACK_1, l.next())
        assertEquals(RecoveryLadder.Step.BACK_3, l.next())
        assertEquals(RecoveryLadder.Step.RELAUNCH, l.next())
        assertEquals(RecoveryLadder.Step.GIVE_UP, l.next())
        l.onProgress()
        assertEquals(RecoveryLadder.Step.BACK_1, l.next())
    }

    @Test
    fun netBackoffSequenceAndClassification() {
        val b = NetBackoff(pauseAfter = 5)
        assertEquals(listOf(10, 20, 40, 60, null), (1..5).map { b.onFail() })
        b.reset()
        assertEquals(10, b.onFail())
        assertTrue(NetBackoff.isTransient(0) && NetBackoff.isTransient(429) && NetBackoff.isTransient(503))
        assertTrue(!NetBackoff.isTransient(400) && !NetBackoff.isTransient(401))
        assertTrue(NetBackoff.isFatal(404) && NetBackoff.isFatal(-1) && !NetBackoff.isFatal(500))
    }

    @Test
    fun presetsCoverBothApps() {
        assertNotNull(Prompts.presetFor("com.ss.android.ugc.aweme.lite"))
        assertTrue(Prompts.DEFAULT_SYSTEM.contains("一律填 false"))
    }
}

class CountdownTest {
    @Test
    fun readsXifanAndDouyinPills() {
        // R2 真机元素清单原文
        assertEquals(30, (Countdown.read(listOf("30秒后可领取4000金币", "我用每日快看app刷刷视频")) as Countdown.Left).sec)
        assertEquals(9, (Countdown.read(listOf("9秒后可领取4000金币")) as Countdown.Left).sec)
        assertTrue(Countdown.read(listOf("已成功领取4000金币", "立即领取")) is Countdown.Finished)
        // 抖音极速版（R1 采样）
        assertEquals(15, (Countdown.read(listOf("15秒后可领奖励，关闭")) as Countdown.Left).sec)
        assertTrue(Countdown.read(listOf("领取成功，关闭")) is Countdown.Finished)
        // 常见写法
        assertEquals(12, (Countdown.read(listOf("倒计时 12s")) as Countdown.Left).sec)
        assertEquals(5, (Countdown.read(listOf("5s后可领取奖励")) as Countdown.Left).sec)
    }

    @Test
    fun ignoresWelfarePageText() {
        // R2 喜番福利页上的文字，不能当成倒计时
        val page = listOf("阅读30秒，可领144金币", "30秒", "43:25:40", "已领取", "看剧5分钟后可提现", "后可领午饭补贴", "领176金币")
        assertNull(Countdown.read(page))
    }

    @Test
    fun waitStreakHintsThenRecovers() {
        val w = WaitStreak(hintSec = 75, recoverSec = 150)
        assertEquals(WaitStreak.Verdict.OK, w.add(30))
        assertEquals(WaitStreak.Verdict.OK, w.add(30))
        assertEquals(WaitStreak.Verdict.HINT, w.add(20))
        assertEquals(WaitStreak.Verdict.OK, w.add(20))
        assertEquals(WaitStreak.Verdict.RECOVER, w.add(60))
        assertEquals(0, w.seconds)
        w.add(70)
        w.reset() // 中间有一次非等待动作
        assertEquals(WaitStreak.Verdict.OK, w.add(70))
    }

    @Test
    fun promptsMentionTreasureBoxAndExactSeconds() {
        assertTrue(Prompts.DEFAULT_SYSTEM.contains("【宝箱】"))
        assertTrue(Prompts.DEFAULT_SYSTEM.contains("不要自己加余量"))
        assertTrue(Prompts.presetFor("com.ss.android.ugc.aweme.lite")!!.contains("开宝箱得金币"))
    }
}

class ConfigIOTest {
    @Test
    fun roundTripKeepsAppsAndSkipsMissingKey() {
        val c = com.autocoin.assistant.data.ExportedConfig(
            baseUrl = "https://api.example.com/v1",
            model = "m",
            apps = listOf(
                com.autocoin.assistant.data.AppTask("com.kwai.theater", maxRewards = 5, coinsPerReward = 4000),
                com.autocoin.assistant.data.AppTask("com.ss.android.ugc.aweme.lite", prompt = "自定义"),
            ),
        )
        val text = com.autocoin.assistant.data.ConfigIO.encode(c)
        assertTrue(!text.contains("apiKey")) // 未导出 Key 时字段不出现
        val back = com.autocoin.assistant.data.ConfigIO.parse("这是我的配置：\n$text\n（完）")
        assertEquals(c.apps, back.apps)
        assertEquals("m", back.model)
        assertNull(back.apiKey)
    }

    @Test
    fun rejectsForeignJsonAndPartialImportWorks() {
        val bad = runCatching { com.autocoin.assistant.data.ConfigIO.parse("""{"format":"other"}""") }
        assertTrue(bad.isFailure)
        val partial = com.autocoin.assistant.data.ConfigIO.parse("""{"format":"autocoin-config","apps":[{"pkg":"com.dragon.read"}]}""")
        assertEquals("com.dragon.read", partial.apps!!.single().pkg)
        assertNull(partial.baseUrl)
    }

    @Test
    fun shippedDefaultConfigParses() {
        val f = listOf(java.io.File("../docs/默认配置.json"), java.io.File("docs/默认配置.json")).first { it.exists() }
        val c = com.autocoin.assistant.data.ConfigIO.parse(f.readText())
        assertEquals(listOf("com.kwai.theater", "com.ss.android.ugc.aweme.lite"), c.apps!!.map { it.pkg })
        assertNull(c.apiKey)
        assertEquals(com.autocoin.assistant.data.Prefs.DEFAULT_DENY, c.denyWords)
    }

    @Test
    fun scheduleWindow() {
        val io = com.autocoin.assistant.data.ConfigIO
        assertEquals(8 * 60 + 30, io.parseTime("08:30"))
        assertEquals(21 * 60, io.parseTime("21：00"))
        assertNull(io.parseTime("25:00"))
        assertTrue(!io.scheduleDue(8 * 60 + 29, "d", "08:30", ""))
        assertTrue(io.scheduleDue(8 * 60 + 30, "d", "08:30", ""))
        assertTrue(io.scheduleDue(14 * 60, "d", "08:30", "")) // 锁屏顺延到解锁
        assertTrue(!io.scheduleDue(14 * 60 + 30, "d", "08:30", "")) // 超过 6 小时不再自动开始
        assertTrue(!io.scheduleDue(9 * 60, "d", "08:30", "d")) // 今天已开始过
    }

    @Test
    fun costAndIncome() {
        val p = com.autocoin.assistant.data.CostParams(priceInPerM = 2.0, priceOutPerM = 8.0, coinsPerYuan = 10000)
        val d = com.autocoin.assistant.data.DailyStats("d", calls = 66, tokensIn = 1_000_000, tokensOut = 100_000, rewards = 21, coins = 84000)
        assertEquals(2.8, p.cost(d), 1e-9)
        assertEquals(8.4, p.income(d), 1e-9)
    }

    @Test
    fun genericTemplateCoversEntryBoxAndGiveUp() {
        val t = Prompts.genericTask("某App")
        assertTrue(t.contains("【宝箱】") && t.contains("give_up") && t.contains("赚钱 / 福利"))
        assertTrue(Prompts.DEFAULT_SYSTEM.contains("放弃奖励"))
    }
}
