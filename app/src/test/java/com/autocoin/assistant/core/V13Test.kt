package com.autocoin.assistant.core

import com.autocoin.assistant.ai.Prompts
import com.autocoin.assistant.data.AppDay
import com.autocoin.assistant.data.AppTask
import com.autocoin.assistant.data.ConfigIO
import com.autocoin.assistant.data.ExportedConfig
import com.autocoin.assistant.data.TaskItem
import com.autocoin.assistant.data.customTasks
import com.autocoin.assistant.data.swipeBeforeAi
import com.autocoin.assistant.data.swipeFirst
import com.autocoin.assistant.data.taskList
import com.autocoin.assistant.data.withTaskList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.3：每个 App 的任务顺序（优先级）、任务真实名字 / 按钮、其他任务。 */
class V13Test {
    private fun ids(t: AppTask) = t.taskList().map { it.id }

    // ---------------- 数据：老配置迁移、规范化 ----------------

    @Test
    fun oldConfigGetsDefaultOrderAndFlags() {
        val t = AppTask("p", doAds = true, doBox = false, doSwipe = true)
        assertEquals(listOf("box", "ads", "swipe"), ids(t))
        val l = t.taskList()
        assertFalse(l[0].enabled)
        assertTrue(l[1].enabled && l[2].enabled)
        assertFalse(t.swipeFirst())
        assertTrue(t.customTasks().isEmpty())
    }

    @Test
    fun missingBuiltInsAreInsertedAndDuplicatesDropped() {
        // 只存了 swipe、c1（例如手工改过的导入文件）：box、ads 按默认顺序插在 swipe 前面
        val t = AppTask("p", items = listOf(TaskItem("swipe"), TaskItem("c1", name = "签到"), TaskItem("c1", name = "重复")))
        assertEquals(listOf("box", "ads", "swipe", "c1"), ids(t))
        assertEquals("签到", t.taskList().last().name)
        // ads 在前、box 缺：box 插在 ads 前（默认顺序里 box 在 ads 前面）
        assertEquals(listOf("box", "ads", "swipe"), ids(AppTask("p", items = listOf(TaskItem("ads")))))
        assertEquals(listOf("ads", "box", "swipe"), ids(AppTask("p", items = listOf(TaskItem("ads"), TaskItem("box")))))
    }

    @Test
    fun builtInSwitchesFollowFlagsAndSyncBack() {
        // 内置项开关以 doAds / doBox / doSwipe 为准（导入、调试命令都改这几个字段）
        val t = AppTask("p", doAds = false, items = listOf(TaskItem("ads", enabled = true)))
        assertFalse(t.taskList().first { it.id == "ads" }.enabled)
        // 编辑后写回：开关同步、没名字的其他任务丢掉、文字去空格
        val edited = t.taskList().map { if (it.id == "ads") it.copy(enabled = true, name = " 看广告赚金币 ") else if (it.id == "box") it.copy(enabled = false) else it } +
            TaskItem("c1", name = "") + TaskItem("c2", name = "看短剧领金币", button = "去完成")
        val s = t.withTaskList(edited)
        assertTrue(s.doAds)
        assertFalse(s.doBox)
        assertFalse(s.doSwipe)
        assertEquals("看广告赚金币", s.taskList().first { it.id == "ads" }.name)
        assertEquals(listOf("box", "ads", "swipe", "c2"), ids(s))
        assertEquals(listOf("c2"), s.customTasks().map { it.id })
    }

    @Test
    fun customTasksCountAsAi() {
        val t = AppTask("p", doAds = false, doBox = false, items = listOf(TaskItem("c1", name = "看短剧领金币")))
        assertTrue(t.hasAi)
        // 看广告 / 宝箱都因金币下限停了，其他任务照做
        assertTrue(AppTask("p", items = listOf(TaskItem("c1", name = "签到"))).aiLeft(AppDay(adsEnd = "低", boxEnd = "低")))
        // 关掉的、没名字的其他任务不算
        assertFalse(AppTask("p", doAds = false, doBox = false, items = listOf(TaskItem("c1", enabled = false, name = "签到"))).hasAi)
        assertFalse(AppTask("p", doAds = false, doBox = false, items = listOf(TaskItem("c1"))).hasAi)
    }

    @Test
    fun namesSplitOnSlashButNotComma() {
        assertEquals(listOf("看广告赚金币", "看视频赚金币"), TaskItem("ads", name = "看广告赚金币 / 看视频赚金币").names())
        assertEquals(listOf("看广告赚1,000金币"), TaskItem("ads", name = "看广告赚1,000金币").names())
        assertEquals("c3", TaskItem.newCustomId(listOf(TaskItem("c1"), TaskItem("c2"), TaskItem("ads"))))
    }

    @Test
    fun swipeFirstOnlyWhenAboveEveryEnabledAiTask() {
        val first = AppTask("p", doSwipe = true, items = listOf(TaskItem("swipe"), TaskItem("box"), TaskItem("ads")))
        assertTrue(first.swipeFirst())
        // 刷视频夹在中间：不算先刷（AI 任务在一次运行里一起做）
        assertFalse(AppTask("p", doSwipe = true, items = listOf(TaskItem("box"), TaskItem("swipe"), TaskItem("ads"))).swipeFirst())
        // 排在前面的 AI 任务关掉了：刷视频就是第一
        assertTrue(AppTask("p", doSwipe = true, doBox = false, items = listOf(TaskItem("box"), TaskItem("swipe"), TaskItem("ads"))).swipeFirst())
        // 没开刷视频 / 没有 AI 任务：不算
        assertFalse(first.copy(doSwipe = false).swipeFirst())
        assertFalse(first.copy(doAds = false, doBox = false).swipeFirst())
        // 排在刷视频前面的其他任务算 AI 任务
        assertFalse(swipeBeforeAi(listOf(TaskItem("c1", name = "签到"), TaskItem("swipe"), TaskItem("ads"))))
    }

    // ---------------- 提示词 ----------------

    private fun plan(t: AppTask) = Prompts.taskPlan(t.taskList())

    @Test
    fun untouchedConfigKeepsV12Prompt() {
        // 什么都没改：和 v1.2 一字不差（不多花 token）
        assertEquals("", plan(AppTask("p")))
        assertEquals(Prompts.projectNote(true, false), plan(AppTask("p", doBox = false)))
        assertEquals(Prompts.projectNote(false, true), plan(AppTask("p", doAds = false)))
        // 只是把刷视频挪了位置，AI 部分没变
        assertEquals("", plan(AppTask("p", doSwipe = true, items = listOf(TaskItem("swipe"), TaskItem("box"), TaskItem("ads")))))
    }

    @Test
    fun orderAndNamesGoIntoPrompt() {
        val t = AppTask(
            "p",
            items = listOf(
                TaskItem("ads", name = "看广告赚金币 / 看视频赚金币", button = "去观看"),
                TaskItem("c1", name = "看短剧领金币", button = "去完成", note = "在日常任务里"),
                TaskItem("box", name = "开宝箱得金币"),
                TaskItem("swipe"),
            ),
        )
        val p = plan(t)
        assertTrue(p, p.startsWith("【任务清单"))
        val i1 = p.indexOf("1. 看广告任务")
        val i2 = p.indexOf("2. 其他任务")
        val i3 = p.indexOf("3. 开宝箱")
        assertTrue(p, i1 in 0 until i2 && i2 < i3)
        assertTrue(p.contains("「看广告赚金币」或「看视频赚金币」"))
        assertTrue(p.contains("点它右侧的「去观看」"))
        assertTrue(p.contains("补充：在日常任务里"))
        assertTrue(p.contains("reward_kind 填 \"task\""))
        assertTrue(p.contains("swipe up"))
        assertFalse(p.contains("刷视频"))
        assertFalse(p.contains("不做："))
    }

    @Test
    fun reorderAloneIsEnoughToEmitPlan() {
        // 只改了顺序（看广告排在宝箱前）：要告诉模型
        val p = plan(AppTask("p", items = listOf(TaskItem("ads"), TaskItem("box"))))
        assertTrue(p.contains("1. 看广告任务：按上面的说明找"))
        assertTrue(p.contains("2. 开宝箱"))
    }

    @Test
    fun disabledItemsAreExcludedExplicitly() {
        val p = plan(AppTask("p", doBox = false, items = listOf(TaskItem("ads", name = "看广告赚金币"))))
        assertTrue(p.contains("1. 看广告任务"))
        assertTrue(p.contains("只做这一项"))
        assertTrue(p.contains("不做：开宝箱"))
        // 看广告关了、只剩其他任务
        val q = plan(AppTask("p", doAds = false, doBox = false, items = listOf(TaskItem("c1", name = "签到", button = "立即签到"))))
        assertTrue(q.contains("1. 其他任务：App 里叫「签到」，点它右侧的「立即签到」"))
        assertTrue(q.contains("不做：开宝箱") && q.contains("不做：任务列表里的看广告"))
    }

    @Test
    fun schemaAndSystemPromptKnowTaskKind() {
        assertTrue(Prompts.ACTION_SCHEMA.toString().contains("\"task\""))
        assertTrue(Prompts.DEFAULT_SYSTEM.contains("\"task\""))
        val r = ActionParser.parse("""{"action":"tap_xy","x":900,"y":60,"reward_done":true,"reward_coins":300,"reward_kind":"任务"}""") as ParseResult.Ok
        val v = ActionParser.validate(r.action, emptySet(), 40) as ParseResult.Ok
        assertEquals("task", v.action.rewardKind)
        // 其他任务没有金币下限，不会停掉看广告
        val f = RewardFloor(minAd = 500, minBox = 500)
        assertNull(f.onReward("task", 1))
        assertNull(f.onReward("task", 1))
        assertEquals("其他任务", RewardFloor.nameOf("task"))
    }

    // ---------------- 调度：刷视频排在前面 ----------------

    private val now = 1_000_000_000L
    private val until = now + 10 * 3600_000L

    private fun app(pkg: String, swipeFirst: Boolean, swipe: Boolean = true, status: String = "未开始", nextAt: Long = 0, wall: Int = 0, swipeNextAt: Long = 0, budgetMin: Int = 30, ai: Boolean = true) =
        Planner.App(pkg, ai, swipe, true, budgetMin * 60, status, nextAt, 0, 0, wall, "", swipeNextAt, swipeFirst)

    @Test
    fun swipeFirstSwipesBeforeAi() {
        val d = Planner.decide(now, listOf(app("a", swipeFirst = true)), emptySet(), true, until, null)
        assertEquals(Planner.Decision.Swipe("a", Planner.MAX_SWIPE_CHUNK_SEC), d)
        // 默认（刷视频填空档）：先做 AI
        assertEquals(Planner.Decision.RunAi("a"), Planner.decide(now, listOf(app("a", swipeFirst = false)), emptySet(), true, until, null))
    }

    @Test
    fun swipeFirstThenAiWhenBudgetUsed() {
        // 预算刷完（剩不到一段）：做 AI
        val d = Planner.decide(now, listOf(app("a", swipeFirst = true, wall = 30 * 60 - 30)), emptySet(), true, until, null)
        assertEquals(Planner.Decision.RunAi("a"), d)
        // 最后一段按剩下的时间刷
        val e = Planner.decide(now, listOf(app("a", swipeFirst = true, wall = 30 * 60 - 200)), emptySet(), true, until, null)
        assertEquals(Planner.Decision.Swipe("a", 200), e)
    }

    @Test
    fun swipeFirstRestingDoesNotBlockAi() {
        // 刷视频遇到第三方 App 在歇：AI 项目照做
        val d = Planner.decide(now, listOf(app("a", swipeFirst = true, swipeNextAt = now + 20 * 60_000L)), emptySet(), true, until, null)
        assertEquals(Planner.Decision.RunAi("a"), d)
    }

    @Test
    fun appOrderStillRulesAcrossApps() {
        // a 在前：先做 a 的 AI；b 先刷视频的排在后面
        val apps = listOf(app("a", swipeFirst = false, swipe = false), app("b", swipeFirst = true))
        assertEquals(Planner.Decision.RunAi("a"), Planner.decide(now, apps, emptySet(), true, until, null))
        // a 做完：b 先刷视频
        val apps2 = listOf(app("a", swipeFirst = false, swipe = false, status = Planner.DONE), app("b", swipeFirst = true))
        assertTrue(Planner.decide(now, apps2, setOf("a"), true, until, null) is Planner.Decision.Swipe)
        // b 在前：先刷 b，刷到 a 冷却到点为止
        val apps3 = listOf(app("b", swipeFirst = true), app("a", swipeFirst = false, swipe = false, status = Planner.COOLDOWN, nextAt = now + 5 * 60_000L))
        assertEquals(Planner.Decision.Swipe("b", 300), Planner.decide(now, apps3, setOf("a"), true, until, null))
    }

    @Test
    fun swipeFirstIgnoredWhenAiDone() {
        // AI 项目今天已经完成：刷视频只是普通的填空档，不影响别的 App 先做 AI
        val apps = listOf(app("a", swipeFirst = true, status = Planner.DONE), app("b", swipeFirst = false, swipe = false))
        assertEquals(Planner.Decision.RunAi("b"), Planner.decide(now, apps, setOf("a"), true, until, null))
    }

    // ---------------- 导入导出 ----------------

    @Test
    fun configRoundTripKeepsOrderNamesAndCustomTasks() {
        val t = AppTask("com.kuaishou.nebula").withTaskList(
            listOf(
                TaskItem("swipe", enabled = true),
                TaskItem("ads", name = "看广告得金币", button = "去观看"),
                TaskItem("c1", name = "看短剧领金币", button = "去完成", note = "说明"),
                TaskItem("box", enabled = false),
            ),
        )
        val text = ConfigIO.encode(ExportedConfig(apps = listOf(t)))
        val back = ConfigIO.parse(text).apps!!.single()
        assertEquals(t, back)
        assertEquals(listOf("swipe", "ads", "c1", "box"), ids(back))
        assertTrue(back.doSwipe && back.doAds && !back.doBox && back.swipeFirst())
        // v1.2 导出的配置（没有 items）照常导入
        val old = ConfigIO.parse("""{"format":"autocoin-config","apps":[{"pkg":"x","doBox":false}]}""").apps!!.single()
        assertEquals(listOf("box", "ads", "swipe"), ids(old))
        assertFalse(old.taskList().first().enabled)
    }
}
