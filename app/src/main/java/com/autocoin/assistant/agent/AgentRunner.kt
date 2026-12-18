package com.autocoin.assistant.agent

import android.graphics.Bitmap
import android.util.Base64
import com.autocoin.assistant.action.Actuator
import com.autocoin.assistant.ai.LlmClient
import com.autocoin.assistant.ai.Prompts
import com.autocoin.assistant.core.AgentAction
import com.autocoin.assistant.core.ActionParser
import com.autocoin.assistant.core.Box
import com.autocoin.assistant.core.Coords
import com.autocoin.assistant.core.Countdown
import com.autocoin.assistant.core.DenyRules
import com.autocoin.assistant.core.ImageMath
import com.autocoin.assistant.core.LoopDetector
import com.autocoin.assistant.core.NetBackoff
import com.autocoin.assistant.core.ParseResult
import com.autocoin.assistant.core.RecoveryLadder
import com.autocoin.assistant.core.RewardCounter
import com.autocoin.assistant.core.RewardFloor
import com.autocoin.assistant.core.ThirdParty
import com.autocoin.assistant.core.WaitStreak
import com.autocoin.assistant.data.AppCatalog
import com.autocoin.assistant.data.AppDay
import com.autocoin.assistant.data.Prefs
import com.autocoin.assistant.data.TaskItem
import com.autocoin.assistant.data.customTasks
import com.autocoin.assistant.data.taskList
import com.autocoin.assistant.model.RunRecord
import com.autocoin.assistant.model.StepRecord
import com.autocoin.assistant.perception.NodeCollector
import com.autocoin.assistant.perception.Observation
import com.autocoin.assistant.perception.StepAnnotator
import com.autocoin.assistant.service.AgentView
import com.autocoin.assistant.service.AutoAccessibilityService
import com.autocoin.assistant.service.RunState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 一个 App 的运行结果。status 取 [AppDay] 里的常量；fatal = 整个轮转都应停止（模型配置错误）。 */
data class AppOutcome(
    val status: String,
    val reason: String,
    val fatal: Boolean = false,
    val rewards: Int = 0,
    val calls: Int = 0,
    /** done 时模型读到的下一次可做的倒计时（分钟）；null = 今天没有了。 */
    val nextMin: Int? = null,
    /** v1.2：广告要求打开 / 体验第三方 App 才继续，已退出这一轮（没点、没装）。 */
    val thirdParty: Boolean = false,
)

/**
 * 单个 App 的 AI 循环（由 [RotationRunner] 按队列逐个调用）。
 * 每一回合：前台检查 → 截图+元素清单 → 判重/卡死/循环检测 → 调模型 → 解析校验 → 禁点拦截 → 执行 → 记录。
 * 安全相关判断（禁点、前台白名单、上限）全部在本地执行，不依赖模型自觉。
 */
class AgentRunner(
    private val svc: AutoAccessibilityService,
    private val pkg: String,
    private val batchId: String = "",
    private val batchPos: String = "",
    /** 非空 = 临时目标（例如刷视频前“回到视频流”），代替 App 任务提示词；做完不回桌面、不改今日状态。 */
    private val goal: String? = null,
    private val stepCap: Int? = null,
) {
    private val prefs = Prefs(svc)
    private val client = LlmClient(prefs)
    private val logger = svc.logger
    private val actuator: Actuator = svc.actuator
    private val label = svc.appLabel(pkg)
    private val task = prefs.task(pkg)
    private val trackDay = goal == null
    private val day0 = prefs.appDay(pkg)
    // v1.2：今天低于金币下限停掉的项目不再做
    private var adsOn = task.doAds && (!trackDay || day0.adsEnd.isEmpty())
    private var boxOn = task.doBox && (!trackDay || day0.boxEnd.isEmpty())
    // v1.3：任务清单里用户加的其他任务（没有金币下限）
    private val customOn = task.customTasks().isNotEmpty()
    // v1.3.2：“低于下限”的连续次数跨运行累计（放弃后退出、冷却回来再遇到也接着算）
    private val floor = if (trackDay) {
        RewardFloor(
            task.minAdCoins, task.minBoxCoins,
            initial = mapOf("ad" to day0.adLows, "box" to day0.boxLows, "skip:ad" to day0.adSkips, "skip:box" to day0.boxSkips),
        )
    } else {
        RewardFloor(0, 0)
    }
    private var floorSaved: Map<String, Int> = floor.snapshot()
    private var taskPrompt = buildTaskPrompt()
    private val maxSteps = stepCap ?: task.maxSteps
    private val systemPrompt = prefs.effectiveSystemPrompt
    private val deny = DenyRules.split(prefs.denyWords) + ThirdParty.DENY
    private val allow = DenyRules.split(prefs.allowPhrases)
    private val allowedPkgs = setOf(pkg) + DenyRules.split(task.extraPkgs)
    private val launcher = AppCatalog.launcherPackage(svc)
    private val maxWait = prefs.maxWaitSec
    private val actionWait = prefs.actionWaitMs
    private val launchWait = prefs.launchWaitMs

    private var run = RunRecord(
        id = "r_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()),
        pkg = pkg,
        appLabel = label,
        model = prefs.model,
        startTime = System.currentTimeMillis(),
        systemPrompt = systemPrompt,
        taskPrompt = taskPrompt,
        batchId = batchId,
        batchPos = batchPos,
    )
    private val history = ArrayDeque<String>()
    private val feedback = ArrayList<String>()
    /** 本次运行中一直带给模型的提醒（例如发现的来回循环），最多 3 条。 */
    private val notes = ArrayList<String>()
    /** 同一个广告的倒计时停住了几次（v1.2：2 次就退出这一轮，不再循环等待）。 */
    private var frozenCount = 0
    private var step = 0
    private var lastHash: Long? = null
    private var lastWasWait = false
    /** 上一步是上下滑动（方向）；用来发现“滑不动了 = 到底 / 到顶”。 */
    private var lastSwipeDir: String? = null
    private var lastWaitSec = 0
    private var lastWait = WaitResult(0.0, "", tracked = false, progressed = false)
    private var localWaits = 0
    private var sameScreen = 0
    private var consecutiveFails = 0
    private var foreignCount = 0
    private var foreignRelaunches = 0
    private var pausedMs = 0L
    private val rewardCounter = RewardCounter()
    private val loopDetector = LoopDetector(LOOP_WINDOW, SAME_BITS)
    private val ladder = RecoveryLadder()
    private val net = NetBackoff(NET_PAUSE_AFTER)
    private val waitStreak = WaitStreak(WAIT_HINT_SEC, WAIT_RECOVER_SEC)

    /** 一次等待的结果：actual = 实际等了几秒；tracked = 读到了界面倒计时；progressed = 倒计时走完（有进展）。 */
    private data class WaitResult(
        val actual: Double,
        val how: String,
        val tracked: Boolean,
        val progressed: Boolean,
        val note: String? = null,
        val wasted: Boolean = false,
        /** v1.2：倒计时停住不走。 */
        val frozen: Boolean = false,
        /** v1.2：停住时界面上有“打开 / 下载 / 体验其他 App”之类的文字。 */
        val thirdParty: String? = null,
    )

    private fun buildTaskPrompt(): String = goal ?: listOf(
        prefs.effectiveTaskPrompt(pkg, label),
        // v1.3：任务顺序 / 真实名字 / 其他任务（什么都没改时就是 v1.2 的“本次只做 xx”）
        Prompts.taskPlan(
            task.taskList().map {
                when (it.id) {
                    TaskItem.ADS -> it.copy(enabled = adsOn)
                    TaskItem.BOX -> it.copy(enabled = boxOn)
                    else -> it
                }
            },
        ),
        Prompts.floorNote(task.minAdCoins, task.minBoxCoins, adsOn, boxOn),
    ).filter { it.isNotEmpty() }.joinToString("\n")

    private fun limit(reason: String) = AppOutcome(AppDay.LIMIT, reason)
    private fun gaveUp(reason: String) = AppOutcome(AppDay.GAVE_UP, reason)
    private fun failed(reason: String) = AppOutcome(AppDay.FAILED, reason)

    /** 运行直到结束。被取消（■ / 音量键）时抛出 CancellationException。 */
    suspend fun run(): AppOutcome {
        if (!prefs.modelConfigured) return AppOutcome(AppDay.FAILED, "未配置模型（配置页填写 Base URL 与模型名）", fatal = true)
        logger.startRun(run)
        logger.event("run", "开始 AI 运行：$label($pkg) 模型=${prefs.model}" + (if (batchPos.isNotEmpty()) " 轮转 $batchPos" else "") + (if (goal != null) "（回到视频流）" else ""))
        if (trackDay) prefs.updateAppDay(pkg) { it.copy(status = AppDay.RUNNING, runs = it.runs + 1) }
        publish("开始")
        var outcome = AppOutcome(AppDay.STOPPED, "手动停止")
        try {
            outcome = loop()
            return outcome.copy(rewards = run.rewards, calls = run.calls)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            outcome = failed("异常：${e.javaClass.simpleName} ${e.message}")
            throw e
        } finally {
            run = run.copy(endTime = System.currentTimeMillis(), endReason = outcome.reason)
            logger.updateRun(run)
            if (trackDay) prefs.updateAppDay(pkg) { it.copy(status = outcome.status, lastReason = outcome.reason, endedAt = System.currentTimeMillis()) }
            logger.event("run", "结束：$label · ${outcome.status} · ${outcome.reason} · 步数 ${run.steps} · 调用 ${run.calls} · 领取 ${run.rewards} · token ${run.tokensIn}+${run.tokensOut}")
            publish("结束：${outcome.reason}")
        }
    }

    private suspend fun loop(): AppOutcome {
        launch(initial = true)?.let { return failed(it) }
        while (true) {
            currentCoroutineContext().ensureActive()
            limitReached()?.let { return limit(it) }
            prefs.dailyLimitHit()?.let { why ->
                val t0 = System.currentTimeMillis()
                logger.event("pause", "$why，暂停")
                RunState.pauseUntil("$why。调高上限后点 ▶ 继续", checkEverySec = 60) { prefs.dailyLimitHit() == null }
                pausedMs += System.currentTimeMillis() - t0
                logger.event("pause", "继续运行")
                continue
            }

            // 1. 前台检查：不在目标 App 时不截图、不调模型
            val fg = svc.foregroundPackage()
            if (!foregroundOk(fg)) {
                handleForeign(fg)?.let { return gaveUp(it) }
                continue
            }
            foreignCount = 0

            // 2. 感知
            step++
            status("截图")
            val obs = svc.perceiver.observe(prefs.longEdge)
            RunState.lastObservation = obs
            val img = if (prefs.drawMarksForAi) obs.marked else obs.scaled
            if (img == null && obs.marks.isEmpty()) {
                consecutiveFails++
                localStep(obs, null, "截图失败且读不到界面：${obs.shotError}")
                if (consecutiveFails >= MAX_FAILS) return failed("截图连续失败：${obs.shotError}")
                delay(2000)
                continue
            }
            if (img == null) feedback += "本回合截图失败（${obs.shotError}），只有元素清单"

            // 3. 判重 / 卡死检测
            val same = lastHash != null && obs.hash != null && ImageMath.hamming(lastHash!!, obs.hash) <= SAME_BITS
            // 只在短等待（加载类）后本地再等；倒计时类等待已经按读秒/截图时刻算准了，画面不变多半是静态图广告，直接问模型
            if (lastWasWait && same && lastWaitSec < COUNTDOWN_WAIT_MIN && !lastWait.tracked && !lastWait.progressed && localWaits < MAX_LOCAL_WAITS) {
                localWaits++
                rewardCounter.onWait()
                localStep(obs, img, "画面与等待前相同，本地再等 ${LOCAL_WAIT_SEC} 秒（第 $localWaits 次，不调用模型）")
                waitSeconds(LOCAL_WAIT_SEC)
                waitStreakCheck(LOCAL_WAIT_SEC.toDouble(), obs, img)?.let { return it }
                continue
            }
            localWaits = 0
            // v1.3.1：滑动后页面没动 = 已经到底（或顶）了，告诉模型，免得它以为还没找完一直滑
            lastSwipeDir?.let { dir ->
                if (same) {
                    feedback += "刚才 swipe ${dir} 后页面没有变化，说明已经滑到${if (dir == "down") "顶" else "底"}了：这个方向没有更多内容。要找的任务如果前面也没看到，可以往回滑着再仔细找一遍；整页都确认过才算没有。"
                }
            }
            lastSwipeDir = null
            sameScreen = if (same && !lastWasWait) sameScreen + 1 else 0
            if (sameScreen == STUCK_HINT) {
                feedback += "最近 $STUCK_HINT 次操作后画面都没有变化，上次的点击可能没点中。请换一个目标或调整坐标，或用 back。"
            }
            if (sameScreen >= STUCK_RECOVER) {
                sameScreen = 0
                recover(obs, img, "画面连续 $STUCK_RECOVER 次操作无变化，判定卡住")?.let { return it }
                continue
            }

            // 4. 决策
            status("思考中…")
            val elements = obs.elementLines()
            val userText = Prompts.userText(
                appLabel = label,
                taskPrompt = taskPrompt,
                step = step,
                elapsedSec = (System.currentTimeMillis() - run.startTime) / 1000,
                rewards = run.rewards,
                history = history.toList(),
                feedback = feedback.toList(),
                elements = elements,
                notes = notes.toList(),
            )
            val sentFeedback = feedback.toList()
            feedback.clear()
            val b64 = img?.let { toBase64(it) }
            val res = client.chat(systemPrompt, userText, b64)
            run = run.copy(calls = run.calls + 1, tokensIn = run.tokensIn + res.tokensIn, tokensOut = run.tokensOut + res.tokensOut)
            prefs.addDaily(pkg, calls = 1, tokensIn = res.tokensIn, tokensOut = res.tokensOut, tokensCached = res.tokensCached)
            res.note?.let { logger.event("llm", it) }

            if (!res.ok) {
                record(obs, img, null, "模型请求失败：${res.error}", ok = false, fb = sentFeedback, elements = elements, res = res, kind = "error")
                if (NetBackoff.isFatal(res.httpCode)) return AppOutcome(AppDay.FAILED, "模型配置错误：${res.error}", fatal = true)
                feedback += sentFeedback
                if (NetBackoff.isTransient(res.httpCode)) {
                    val sec = net.onFail()
                    if (sec != null) {
                        logger.event("net", "模型请求失败（第 ${net.fails} 次）：${res.error}，${sec} 秒后重试")
                        waitMs(sec * 1000L, "网络异常，重试")
                    } else {
                        val t0 = System.currentTimeMillis()
                        logger.event("pause", "网络连续失败 ${net.fails} 次，暂停：${res.error}")
                        RunState.pauseUntil("网络异常（${res.error?.take(20)}），恢复后自动继续") { isOnline() }
                        pausedMs += System.currentTimeMillis() - t0
                        logger.event("pause", "网络恢复，继续运行")
                        net.reset()
                    }
                    lastHash = null
                    continue
                }
                consecutiveFails++
                if (consecutiveFails >= MAX_FAILS) return failed("模型连续失败 $MAX_FAILS 次：${res.error}")
                feedback += "上一回合模型请求失败（${res.error?.take(60)}）"
                delay(3000)
                continue
            }
            net.reset()

            // 5. 解析与校验
            val parsed = when (val p = ActionParser.parse(res.content)) {
                is ParseResult.Ok -> ActionParser.validate(p.action, obs.marks.map { it.id }.toSet(), maxWait)
                is ParseResult.Err -> p
            }
            if (parsed is ParseResult.Err) {
                consecutiveFails++
                run = run.copy(parseFails = run.parseFails + 1)
                record(obs, img, null, "输出无法执行：${parsed.message}", ok = false, fb = sentFeedback, elements = elements, res = res, kind = "invalid")
                if (consecutiveFails >= MAX_FAILS) return failed("模型输出连续 $MAX_FAILS 次无法执行：${parsed.message}")
                feedback += "上一回合你的输出无法执行：${parsed.message}。请严格只输出一个 JSON 对象。"
                continue
            }
            val action = (parsed as ParseResult.Ok).action

            // 6. 禁点拦截
            blockedBy(action, obs)?.let { (what, word) ->
                consecutiveFails++
                run = run.copy(blocked = run.blocked + 1)
                val msg = "已拦截：目标「${what.take(30)}」含禁点词「$word」"
                record(obs, img, action, msg, ok = false, fb = sentFeedback, elements = elements, res = res, kind = "blocked")
                pushHistory(action, msg)
                if (consecutiveFails >= MAX_FAILS) return failed("连续 $MAX_FAILS 次无法执行（多次被拦截）")
                feedback += "上一步你要点的「${what.take(30)}」含禁点词「$word」，已被程序拦截。不要再点它，换别的目标；若是广告页，请等待倒计时后点关闭。"
                continue
            }

            // 7. 执行
            status(action.brief())
            val outcome = execute(action, obs)
            val isWait = action.action == AgentAction.WAIT
            if (isWait) rewardCounter.onWait()
            if (isWait) lastWait.note?.let { feedback += it }
            var rewardDone = false
            var detail = outcome.detail
            var floorHit: String? = null
            var floorKind: String? = null
            if (action.rewardDone && outcome.ok) {
                if (rewardCounter.claim()) {
                    rewardDone = true
                    run = run.copy(rewards = run.rewards + 1)
                    // v1.2：模型读到了这次的金币数就按它记账，读不到才用“每次领取约多少金币”
                    prefs.addDaily(pkg, rewards = 1, coins = (action.rewardCoins ?: task.coinsPerReward).toLong())
                    ladder.onProgress()
                    frozenCount = 0
                    action.rewardCoins?.let { detail += "（${action.rewardKind?.let(RewardFloor::nameOf) ?: ""} $it 金币）" }
                    floorHit = floor.onReward(action.rewardKind, action.rewardCoins)
                    if (floorHit == null && action.rewardKind != null && floor.lowCount(action.rewardKind) == 1) {
                        detail += "（低于下限 ${floor.floorOf(action.rewardKind)}，再低一次就停这一项）"
                    }
                } else {
                    detail += "（重复的领取标记，未计数）"
                }
                floorKind = action.rewardKind
            } else if (outcome.ok) {
                // v1.3.2：弹窗金币低于下限、AI 放弃不看，也计数；连续 2 次（含到账低于下限）就今天停掉这一项，
                // 不再“放弃 → 回任务页又点同一个任务 → 又是低金币 → 又放弃”无休止循环
                declineOf(action)?.let { (kind, coins, inferred) ->
                    when (val d = floor.onDecline(kind, coins)) {
                        RewardFloor.Decline.Ignored -> Unit
                        is RewardFloor.Decline.NotLow -> if (!inferred) {
                            feedback += "你放弃的这一次写着 $coins 金币，不低于用户设的下限 ${d.floor}，这种应该照常看。"
                        }
                        is RewardFloor.Decline.Counted -> {
                            detail += "（${RewardFloor.nameOf(kind)}低于下限 ${d.floor}，放弃不看${coins?.let { "：$it 金币" } ?: ""}；再遇到一次就今天停掉这一项）"
                            logger.event("floor", "$label：${RewardFloor.nameOf(kind)}弹窗${coins?.let { "只给 $it 金币" } ?: "金币低于下限"}，AI 放弃不看（第 ${d.n} 次）")
                        }
                        is RewardFloor.Decline.Stop -> {
                            detail += "（${d.why}）"
                            floorHit = d.why
                            floorKind = kind
                        }
                    }
                }
            }
            if (trackDay && floor.snapshot() != floorSaved) {
                val snap = floor.snapshot()
                floorSaved = snap
                prefs.updateAppDay(pkg) {
                    it.copy(adLows = snap["ad"] ?: 0, boxLows = snap["box"] ?: 0, adSkips = snap["skip:ad"] ?: 0, boxSkips = snap["skip:box"] ?: 0)
                }
            }
            record(obs, img, action, detail, ok = outcome.ok, fb = sentFeedback, elements = elements, res = res, rewardDone = rewardDone)
            pushHistory(action, if (outcome.ok) "已执行" else "执行失败：${outcome.detail}")
            val hitKind = floorKind
            if (floorHit != null && hitKind != null) stopProject(hitKind, floorHit)?.let { return it }
            // v1.2：倒计时停住 = 多半要打开 / 体验第三方 App 才继续：不点，退出这一轮（不再循环等待）
            if (isWait && lastWait.frozen) {
                frozenCount++
                val tp = lastWait.thirdParty
                if (tp != null || frozenCount >= FROZEN_EXIT) {
                    return thirdPartyExit(if (tp != null) "界面写着「${tp.take(24)}」" else "倒计时连续 $frozenCount 次停住不走")
                }
            } else if (isWait && lastWait.progressed) {
                frozenCount = 0
            }
            if (!outcome.ok) feedback += "上一步执行失败：${outcome.detail}"
            consecutiveFails = 0
            lastHash = obs.hash
            lastWasWait = isWait
            lastSwipeDir = if (action.action == AgentAction.SWIPE && outcome.ok && action.direction != "left" && action.direction != "right") action.direction ?: "up" else null
            lastWaitSec = if (isWait) action.seconds ?: 0 else 0
            ladder.onNormalStep()

            if (isWait) {
                loopDetector.reset()
                val counted = when {
                    lastWait.wasted -> WASTED_WAIT_SEC.toDouble() // 奖励已到账还在等：每次按 25 秒算，3 次提示、6 次恢复
                    lastWait.progressed -> 0.0
                    else -> lastWait.actual
                }
                waitStreakCheck(counted, null, null)?.let { return it }
            } else {
                waitStreak.reset()
            }
            if (!isWait && action.action in LOOP_ACTIONS) {
                val markLabel = if (action.action == AgentAction.TAP_MARK) obs.marks.firstOrNull { it.id == action.mark }?.label else null
                val mark = if (action.action == AgentAction.TAP_MARK) obs.marks.firstOrNull { it.id == action.mark } else null
                if (loopDetector.add(LoopDetector.signature(action, markLabel, mark?.nx, mark?.ny), obs.hash)) {
                    loopDetector.lastLoop?.let { (a, b) -> addNote("不要再在 ${LoopDetector.describe(a)} 和 ${LoopDetector.describe(b)} 之间来回：已经来回 4 次，说明这么做没用（点了会跳到别的页面又回来）。换别的做法；没有可做的就 done。") }
                    delay(actionWait)
                    recover(null, null, "最近 $LOOP_WINDOW 步在两个画面之间来回操作，判定为循环")?.let { return it }
                    continue
                }
            }

            when (action.action) {
                AgentAction.DONE -> {
                    if (action.reason.contains("第三方")) return thirdPartyExit("模型判断：${action.reason}")
                    if (goal != null) return AppOutcome(AppDay.DONE, "已到达：${action.reason}")
                    actuator.home()
                    val next = action.nextMin
                    val why = if (next != null) "模型判断现在没有可做的，约 $next 分钟后再来：${action.reason}" else "模型判断今日任务已完成：${action.reason}"
                    return AppOutcome(AppDay.DONE, why, nextMin = next)
                }
                AgentAction.GIVE_UP -> return gaveUp("模型放弃：${action.reason}")
                AgentAction.WAIT, AgentAction.RELAUNCH -> Unit
                else -> {
                    status("等待页面")
                    delay(actionWait)
                }
            }
        }
    }

    // ---------------- v1.2：金币下限 / 第三方 App ----------------

    /**
     * v1.3.2：这一步是不是“金币低于下限，放弃不看”。返回 (项目, 金币数, 是否靠理由文字推断)。
     * 优先用模型填的 skip_coins；没填时看理由里有没有“低于下限 / 金币太少”（兜底自定义系统提示词等情况）。
     * 只对今天还在做、并且设了下限的项目算。
     */
    private fun declineOf(a: AgentAction): Triple<String, Int?, Boolean>? {
        if (a.action !in setOf(AgentAction.TAP_MARK, AgentAction.TAP_XY, AgentAction.BACK)) return null
        val hit = if (a.skipCoins != null) {
            val kind = a.rewardKind ?: if ("${a.observation}${a.reason}".contains("宝箱")) RewardFloor.KIND_BOX else RewardFloor.KIND_AD
            Triple(kind, a.skipCoins.takeIf { it > 0 }, false)
        } else {
            RewardFloor.inferDecline(a.observation, a.reason, a.rewardKind)?.let { (k, c) -> Triple(k, c, true) }
        } ?: return null
        val on = when (hit.first) {
            RewardFloor.KIND_AD -> adsOn
            RewardFloor.KIND_BOX -> boxOn
            else -> false
        }
        return if (on) hit else null
    }

    /** 某一项（看广告 / 开宝箱）单次金币低于下限：今天不再做这一项。两项都停了就结束这个 App（今天不再来）。 */
    private suspend fun stopProject(kind: String, why: String): AppOutcome? {
        val name = RewardFloor.nameOf(kind)
        if (kind == RewardFloor.KIND_BOX) boxOn = false else adsOn = false
        if (trackDay) prefs.updateAppDay(pkg) { if (kind == RewardFloor.KIND_BOX) it.copy(boxEnd = why) else it.copy(adsEnd = why) }
        logger.event("floor", "$label：$why，今天不再$name")
        if (!adsOn && !boxOn && !customOn) {
            actuator.home()
            return AppOutcome(AppDay.DONE, "$why，今天不再$name（没有别的项目了）")
        }
        taskPrompt = buildTaskPrompt()
        val rest = if (!adsOn && !boxOn) "只做【任务清单】里剩下的其他任务" else if (adsOn) "做看广告任务" + (if (customOn) "和清单里的其他任务" else "") else "开宝箱" + (if (customOn) "和清单里的其他任务" else "")
        feedback += "$why，用户设置为不值得做：今天不再$name。接下来$rest，按上面【本次项目】/【任务清单】的说明。"
        return null
    }

    /** 广告要打开 / 下载 / 体验第三方 App 才继续：不点、不等，回桌面退出这一轮；下次打开 App 时清掉页面栈重启。 */
    private fun thirdPartyExit(why: String): AppOutcome {
        logger.event("guard", "$label：广告要体验第三方 App 才继续（$why），不点，退出这一轮")
        actuator.home()
        if (trackDay) prefs.updateAppDay(pkg) { it.copy(restartNext = true) }
        return AppOutcome(AppDay.DONE, "广告要体验第三方 App 才继续（$why），没点没装，退出这一轮，约 $THIRD_PARTY_REST_MIN 分钟后再来", nextMin = THIRD_PARTY_REST_MIN, thirdParty = true)
    }

    private fun addNote(n: String) {
        if (n in notes) return
        notes += n
        while (notes.size > 3) notes.removeAt(0)
    }

    // ---------------- 恢复 ----------------

    /** 分级恢复：返回 1 次 → 返回 3 次 → 重启 App → 放弃该 App。返回非空表示该结束这个 App。 */
    private suspend fun recover(obs: Observation?, img: Bitmap?, why: String): AppOutcome? {
        val stepKind = ladder.next()
        val what = when (stepKind) {
            RecoveryLadder.Step.BACK_1 -> "按返回 1 次"
            RecoveryLadder.Step.BACK_3 -> "按返回 3 次"
            RecoveryLadder.Step.RELAUNCH -> "重启 App"
            RecoveryLadder.Step.GIVE_UP -> "放弃该 App"
        }
        val msg = "$why，恢复第 ${ladder.level} 级：$what"
        logger.event("guard", "$label：$msg")
        if (obs != null) localStep(obs, img, msg) else publish(msg)
        loopDetector.reset()
        lastHash = null
        when (stepKind) {
            RecoveryLadder.Step.BACK_1 -> actuator.back()
            RecoveryLadder.Step.BACK_3 -> repeat(3) {
                actuator.back()
                delay(800)
            }
            RecoveryLadder.Step.RELAUNCH -> relaunch()
            RecoveryLadder.Step.GIVE_UP -> return gaveUp("多次恢复后仍卡住（$why）")
        }
        delay(actionWait)
        feedback += "$why，程序已$what。请重新判断当前页面，换一种做法。"
        return null
    }

    private fun isOnline(): Boolean {
        val cm = svc.getSystemService(ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    // ---------------- 执行 ----------------

    private suspend fun execute(a: AgentAction, obs: Observation): Actuator.Outcome = when (a.action) {
        AgentAction.TAP_MARK -> actuator.tapMarkIn(obs, a.mark!!)
        AgentAction.TAP_XY -> actuator.tapNorm(a.x!!, a.y!!)
        AgentAction.LONG_PRESS -> actuator.longPressNorm(a.x!!, a.y!!)
        AgentAction.SWIPE -> {
            // v1.3.1：任务页找任务用慢速拖动 + 终点停顿，没有惯性，页面只移动手指走过的距离（约 distance × 屏高），
            // 不会再一下滑过好几行任务。上下最多 0.6 屏，保证前后两屏有重叠。刷视频的上滑在 SwipeRunner 里，不受影响。
            val d = a.distance ?: 0.5
            val vertical = a.direction == "up" || a.direction == "down" || a.direction == null
            val half = ((if (vertical) d.coerceAtMost(MAX_SCROLL) else d) * 500).toInt()
            when (a.direction) {
                "down" -> actuator.dragNorm(500, 500 - half, 500, 500 + half)
                "left" -> actuator.dragNorm(500 + half, 550, 500 - half, 550)
                "right" -> actuator.dragNorm(500 - half, 550, 500 + half, 550)
                else -> actuator.dragNorm(500, 500 + half, 500, 500 - half)
            }
        }
        AgentAction.BACK -> actuator.back()
        AgentAction.WAIT -> {
            val w = smartWait(a.seconds ?: 3, obs)
            lastWait = w
            Actuator.Outcome(true, "等待：模型给 ${a.seconds} 秒，实际 ${"%.1f".format(w.actual)} 秒，${w.how}")
        }
        AgentAction.RELAUNCH -> relaunch()
        else -> Actuator.Outcome(true, a.action)
    }

    /**
     * 精确等待（第 4 轮）：
     * 1. 倒计时类等待（≥ ${'$'}COUNTDOWN_WAIT_MIN 秒）从截图时刻起算，扣掉模型思考的 2~4 秒；
     * 2. 每 0.5 秒读一次界面文字：读到“xx秒后可领”就按它的读秒重新定截止时间（加载慢、倒计时晚开始也不会早停）；
     *    读到“已成功领取 / 领取成功”或倒计时文字消失，就立刻结束；倒计时 6 秒不动（广告暂停）也结束并提示模型。
     * 读不到倒计时文字的 App 退回第 1 条。
     */
    private suspend fun smartWait(sec: Int, obs: Observation): WaitResult {
        val t0 = System.currentTimeMillis()
        if (!prefs.countdownWatch) {
            waitSeconds(sec)
            return WaitResult((System.currentTimeMillis() - t0) / 1000.0, "固定等待", tracked = false, progressed = false)
        }
        val anchor = if (sec >= COUNTDOWN_WAIT_MIN) obs.time else t0
        var deadline = anchor + sec * 1000L + UNTRACKED_MARGIN_MS
        val hardStop = t0 + HARD_STOP_MS
        var tracked = false
        var lastLeft = -1
        var lastChange = t0
        var how = if (anchor == obs.time) "按模型秒数（从截图时刻起算）" else "按模型秒数"
        var progressed = false
        var note: String? = null
        var wasted = false
        var frozen = false
        var thirdParty: String? = null
        var tick = 0
        while (true) {
            val now = System.currentTimeMillis()
            if (now >= hardStop) {
                how = "达到最长等待 ${HARD_STOP_MS / 1000} 秒"
                break
            }
            val r = withContext(Dispatchers.Default) { runCatching { Countdown.read(NodeCollector.texts(svc)) }.getOrNull() }
            if (r is Countdown.Left) {
                if (r.sec != lastLeft) {
                    lastChange = now
                    lastLeft = r.sec
                    deadline = now + r.sec * 1000L + TRACKED_MARGIN_MS
                }
                tracked = true
                if (now - lastChange > FROZEN_MS) {
                    how = "倒计时停在 ${r.sec} 秒不动"
                    note = "界面倒计时“${r.text.take(20)}”停住了 ${FROZEN_MS / 1000} 秒没有变化（广告可能暂停或要求打开别的 App）。不要再 wait；要打开 / 下载 / 体验其他 App 才继续的，按规则 5c 直接 done。"
                    frozen = true
                    thirdParty = withContext(Dispatchers.Default) { runCatching { ThirdParty.hit(NodeCollector.texts(svc)) }.getOrNull() }
                    break
                }
            } else if (r is Countdown.Finished && !tracked && tick == 0) {
                // 等待前界面就已经显示“已成功领取”：模型还在等，多半就是等待循环的开头
                delay(ALREADY_DONE_WAIT_MS)
                how = "界面已显示「${r.text.take(16)}」，不再空等"
                note = "界面上已经显示「${r.text.take(20)}」，奖励已到账，不需要再等：请点关闭 ×（或处理弹窗）。"
                wasted = true
                break
            } else if (tracked) {
                how = if (r is Countdown.Finished) "界面显示「${r.text.take(16)}」" else "倒计时文字消失"
                progressed = true
                delay(SETTLE_MS)
                break
            } else if (now >= deadline) {
                break
            }
            val left = ((deadline - now).coerceAtLeast(0) + 999) / 1000
            status(if (tracked) "读秒 ${lastLeft}s" else "等待 ${left}s")
            if (++tick % 6 == 0 && !foregroundOk(svc.foregroundPackage())) {
                how = "跳出目标 App，提前结束"
                break
            }
            delay(POLL_MS)
        }
        return WaitResult((System.currentTimeMillis() - t0) / 1000.0, how, tracked, progressed, note, wasted, frozen, thirdParty)
    }

    /** 连续等待护栏：累计等待过长先提示模型，再长就走分级恢复。返回非空表示该结束这个 App。 */
    private suspend fun waitStreakCheck(sec: Double, obs: Observation?, img: Bitmap?): AppOutcome? {
        when (waitStreak.add(sec.toInt())) {
            WaitStreak.Verdict.OK -> Unit
            WaitStreak.Verdict.HINT -> {
                logger.event("guard", "$label：连续等待约 ${waitStreak.seconds} 秒，提示模型")
                feedback += "你已经连续等待约 ${waitStreak.seconds} 秒，中间没有任何其他操作。倒计时通常早已结束：请仔细看截图找关闭 ×、跳过、领取、收下等按钮（常在左上或右上角，很小）并点击；如果是页面加载卡住，用 back。不要再 wait。"
            }
            WaitStreak.Verdict.RECOVER -> {
                lastWasWait = false
                return recover(obs, img, "连续等待超过 $WAIT_RECOVER_SEC 秒没有进展，判定为等待循环")
            }
        }
        return null
    }

    /** 本地等待，每秒更新状态；中途发现跑出目标 App 就提前结束。 */
    private suspend fun waitSeconds(sec: Int) {
        for (i in sec downTo 1) {
            status("等待 ${i}s")
            delay(1000)
            if (i % 3 == 0 && !foregroundOk(svc.foregroundPackage())) return
        }
    }

    // ---------------- 启动 / 恢复 / 前台 ----------------

    /** 首次：目标 App 已在前台就直接开始（方便用户先手动进到某个页面）；否则回桌面再启动。 */
    private suspend fun launch(initial: Boolean): String? {
        // 上次停在了要体验第三方 App 的广告上：清掉页面栈重新启动，不再回到那个广告
        val restart = trackDay && day0.restartNext
        if (initial && !restart && svc.foregroundPackage() == pkg) return null
        status("启动 $label")
        actuator.home()
        delay(1200)
        if (restart) prefs.updateAppDay(pkg) { it.copy(restartNext = false) }
        var r = actuator.launchApp(pkg, clearTask = restart)
        if (!r.ok) {
            delay(2000)
            r = actuator.launchApp(pkg)
        }
        logger.event("launch", "$label ${if (r.ok) "成功" else "失败"}：${r.detail}")
        if (!r.ok) return "启动 $label 失败：${r.detail}"
        waitMs(launchWait, "等开屏")
        return null
    }

    private suspend fun relaunch(): Actuator.Outcome {
        status("重启 $label")
        actuator.home()
        delay(1200)
        val r = actuator.launchApp(pkg, clearTask = true)
        logger.event("launch", "重启 $label ${if (r.ok) "成功" else "失败"}：${r.detail}")
        if (r.ok) waitMs(launchWait, "等开屏")
        lastHash = null
        return r
    }

    private suspend fun waitMs(ms: Long, what: String) {
        var left = ms
        while (left > 0) {
            status("$what ${(left + 999) / 1000}s")
            val d = minOf(1000L, left)
            delay(d)
            left -= d
        }
    }

    private fun foregroundOk(fg: String?): Boolean = fg == null || fg in allowedPkgs || fg in SYSTEM_PKGS

    /** 跑出目标 App：普通情况按返回；在桌面/本 App/连续 3 次返回无效时重启目标 App。 */
    private suspend fun handleForeign(fg: String?): String? {
        foreignCount++
        val fgLabel = svc.appLabel(fg)
        val toLauncher = fg == launcher || fg == svc.packageName
        if (toLauncher || foreignCount > MAX_BACKS) {
            foreignRelaunches++
            logger.event("guard", "前台是 $fgLabel($fg)，重启 $label（第 $foreignRelaunches 次）")
            if (foreignRelaunches > MAX_RECOVERIES) return "多次跑出 $label，放弃"
            foreignCount = 0
            val r = relaunch()
            if (!r.ok) return "重启 $label 失败：${r.detail}"
            feedback += "刚才离开了目标 App（到了「$fgLabel」），程序已重启 $label。"
        } else {
            logger.event("guard", "前台是 $fgLabel($fg)，自动返回（第 $foreignCount 次）")
            status("跳出到 $fgLabel，返回")
            actuator.back()
            delay(1500)
            feedback += "刚才跳到了「$fgLabel」，程序已自动按返回。不要再点会跳转到其他 App 的按钮。"
        }
        return null
    }

    private fun limitReached(): String? {
        val elapsedMin = (System.currentTimeMillis() - run.startTime - pausedMs) / 60_000
        return when {
            step >= maxSteps -> "达到单 App 步数上限 $maxSteps"
            elapsedMin >= task.maxMinutes -> "达到单 App 时长上限 ${task.maxMinutes} 分钟"
            task.maxRewards > 0 && run.rewards >= task.maxRewards -> "已领取 ${run.rewards} 次，达到本 App 设定的 ${task.maxRewards} 次"
            else -> null
        }
    }

    /** 返回 (目标文字, 命中的禁点词)；未命中返回 null。 */
    private fun blockedBy(a: AgentAction, obs: Observation): Pair<String, String>? {
        val labelText = when (a.action) {
            AgentAction.TAP_MARK -> obs.marks.firstOrNull { it.id == a.mark }?.label
            AgentAction.TAP_XY, AgentAction.LONG_PRESS -> {
                val px = Coords.toPx(a.x!!, obs.screenW)
                val py = Coords.toPx(a.y!!, obs.screenH)
                DenyRules.elementAt(
                    obs.marks, px, py, obs.screenW.toLong() * obs.screenH,
                    box = { Box(it.left, it.top, it.right, it.bottom) },
                    label = { it.label },
                )?.label
            }
            else -> null
        } ?: return null
        val word = DenyRules.hit(labelText, deny, allow) ?: return null
        return labelText to word
    }

    // ---------------- 记录 ----------------

    private fun pushHistory(a: AgentAction, result: String) {
        history.addLast("#$step ${a.brief()}｜${a.reason.take(40)}｜$result")
        while (history.size > HISTORY) history.removeFirst()
    }

    private suspend fun record(
        obs: Observation,
        img: Bitmap?,
        a: AgentAction?,
        result: String,
        ok: Boolean,
        fb: List<String>,
        elements: String,
        res: LlmClient.Result?,
        kind: String = "ai",
        rewardDone: Boolean = false,
    ) {
        run = run.copy(steps = step)
        val annotated = img?.let { withContext(Dispatchers.Default) { StepAnnotator.annotate(it, a, obs, step, if (!ok) "✗" else null) } }
        val rec = StepRecord(
            n = step,
            time = obs.time,
            pkg = obs.pkg,
            kind = kind,
            action = a?.action,
            brief = a?.brief().orEmpty(),
            observation = a?.observation.orEmpty(),
            reason = a?.reason.orEmpty(),
            result = result,
            ok = ok,
            rewardDone = rewardDone,
            feedback = fb,
            elements = elements,
            raw = res?.content?.take(2000) ?: res?.error.orEmpty(),
            latencyMs = res?.latencyMs ?: 0,
            tokensIn = res?.tokensIn ?: 0,
            tokensOut = res?.tokensOut ?: 0,
            hash = obs.hash?.let(ImageMath::toHex),
        )
        withContext(Dispatchers.IO) { logger.addStep(run.id, rec, annotated) }
        if (res != null || rewardDone) prefs.updateAppDay(pkg) { it.copy(calls = it.calls + (if (res != null) 1 else 0), rewards = it.rewards + (if (rewardDone) 1 else 0)) }
        annotated?.recycle()
        logger.updateRun(run)
        val line = "#$step " + (a?.let { "${it.brief()} · ${it.reason}" } ?: result)
        publish(line)
    }

    /** 不调用模型的本地步骤（本地等待、卡死恢复等）。 */
    private suspend fun localStep(obs: Observation, img: Bitmap?, msg: String) =
        record(obs, img, null, msg, ok = true, fb = emptyList(), elements = "", res = null, kind = "local")

    private fun publish(line: String) {
        RunState.agent.value = AgentView(run.id, label + batchPos.let { if (it.isEmpty()) "" else " ($it)" }, step, run.calls, run.rewards, run.tokensIn + run.tokensOut, line)
    }

    private fun status(s: String) {
        RunState.setStatus("${label.take(2)}[$step] $s")
    }

    private suspend fun toBase64(bmp: Bitmap): String = withContext(Dispatchers.Default) {
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 75, bos)
        Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }

    companion object {
        private const val HISTORY = 6
        private const val MAX_FAILS = 5
        private const val SAME_BITS = 2
        private const val MAX_LOCAL_WAITS = 4
        private const val LOCAL_WAIT_SEC = 5
        private const val STUCK_HINT = 4
        private const val STUCK_RECOVER = 6
        private const val MAX_RECOVERIES = 3
        private const val MAX_BACKS = 3
        private const val LOOP_WINDOW = 8
        /** AI 上下滑动最多移动多少屏（v1.3.1）。 */
        private const val MAX_SCROLL = 0.6
        private const val NET_PAUSE_AFTER = 5
        private const val COUNTDOWN_WAIT_MIN = 6
        private const val UNTRACKED_MARGIN_MS = 1500L
        private const val TRACKED_MARGIN_MS = 300L
        private const val SETTLE_MS = 500L
        private const val POLL_MS = 500L
        private const val FROZEN_MS = 6000L
        /** 同一个广告倒计时停住几次就退出这一轮。 */
        private const val FROZEN_EXIT = 2
        /** 因为要体验第三方 App 退出后，多久再来（分钟）。 */
        const val THIRD_PARTY_REST_MIN = 10
        private const val ALREADY_DONE_WAIT_MS = 2000L
        private const val WASTED_WAIT_SEC = 25
        private const val HARD_STOP_MS = 120_000L
        private const val WAIT_HINT_SEC = 75
        private const val WAIT_RECOVER_SEC = 150
        private val LOOP_ACTIONS = setOf(AgentAction.TAP_MARK, AgentAction.TAP_XY, AgentAction.LONG_PRESS, AgentAction.SWIPE, AgentAction.BACK)

        /** 系统弹窗类界面：允许截图并交给模型处理（通常是关闭/拒绝）。 */
        val SYSTEM_PKGS = setOf(
            "com.android.systemui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "android",
        )
    }
}
