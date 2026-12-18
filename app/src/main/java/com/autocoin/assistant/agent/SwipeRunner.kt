package com.autocoin.assistant.agent

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Base64
import com.autocoin.assistant.ai.LlmClient
import com.autocoin.assistant.ai.Prompts
import com.autocoin.assistant.core.ActionParser
import com.autocoin.assistant.core.Box
import com.autocoin.assistant.core.ImageMath
import com.autocoin.assistant.core.NetBackoff
import com.autocoin.assistant.core.SwipeMath
import com.autocoin.assistant.data.AppCatalog
import com.autocoin.assistant.data.AppDay
import com.autocoin.assistant.data.Prefs
import com.autocoin.assistant.model.RunRecord
import com.autocoin.assistant.model.StepRecord
import com.autocoin.assistant.perception.Observation
import com.autocoin.assistant.service.AgentView
import com.autocoin.assistant.service.AutoAccessibilityService
import com.autocoin.assistant.service.RunState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * 刷视频领金币：本地上滑，基本不调模型。
 *
 * 1. 开始：先用上次记下的挂件模板本地确认是不是在视频流（v1.2，对上了就不问模型）；对不上再问模型一次
 *    （是不是在视频流、金币挂件在哪；不在视频流就让 AI 走几步回去）。
 * 2. 之后每秒截一次屏，只看挂件那一小块（[SwipeMath.StepWatcher] 台阶检测）：
 *    - 每个视频看随机的“最少~最多”秒，**最多秒是硬上限**（v1.2）；
 *    - 还没到最少秒：圈连续 6 秒不动（广告、直播、图文）就提前划走；
 *    - 过了最少秒：圈连续 3 秒不动、或视频从头重播了，就划走；
 *    - 连续 4 个视频圈都不动、或上滑后画面没变：再问模型一次（弹窗？跑出去了？到上限了？要体验第三方 App？）；
 *    - 模型两次确认“确实在视频流里但金币不涨”：今天这个 App 不再刷。
 * 3. 要求打开 / 下载 / 体验第三方 App 才继续给金币（圈定住不走）：不点，直接结束这一段，歇 30 分钟（v1.2）。
 * 4. 设了“每分钟最少金币”时：开始和约 3 分钟后各读一次挂件上的金币数，算出每分钟金币，低于下限今天不再刷（v1.2）。
 */
class SwipeRunner(
    private val svc: AutoAccessibilityService,
    private val pkg: String,
    private val batchId: String = "",
    private val batchPos: String = "",
) {
    /** endToday 非空 = 今天这个 App 不再刷视频；rest = 歇一会儿再刷（遇到要体验第三方 App）。 */
    data class Result(
        val wallSec: Int,
        val effectiveSec: Int,
        val videos: Int,
        val calls: Int,
        val reason: String,
        val endToday: String? = null,
        val fatal: Boolean = false,
        val rest: Boolean = false,
    )

    private class End(val reason: String, val today: Boolean = false, val fatal: Boolean = false, val rest: Boolean = false) : Exception(reason)

    private val prefs = Prefs(svc)
    private val client = LlmClient(prefs)
    private val logger = svc.logger
    private val actuator = svc.actuator
    private val label = svc.appLabel(pkg)
    private val task = prefs.task(pkg)
    private val entry = task.swipePrompt.ifBlank { Prompts.DEFAULT_SWIPE_ENTRY }
    private val launcher = AppCatalog.launcherPackage(svc)
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val minSec = task.swipeMinSec.coerceIn(3, 600)
    private val maxSec = task.swipeMaxSec.coerceAtLeast(minSec)
    private val minRate = task.minSwipeCoinsPerMin

    private var run = RunRecord(
        id = "s_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()),
        pkg = pkg,
        appLabel = "$label · 刷视频",
        model = prefs.model,
        startTime = System.currentTimeMillis(),
        systemPrompt = Prompts.SWIPE_CHECK_SYSTEM,
        taskPrompt = "刷视频（本地上滑）。每个视频 $minSec~$maxSec 秒。进入方法：$entry",
        batchId = batchId,
        batchPos = batchPos,
    )
    private val session = SwipeMath.Session(STALL_VIDEOS)
    private var widget: Box? = null
    private val watcher = SwipeMath.StepWatcher()
    private val loops = SwipeMath.LoopSpotter()
    private var step = 0
    private var checks = 0
    private var navs = 0
    private var stallConfirms = 0
    private var noWidget = 0
    private var stuckFeed = 0
    private var foreignTimes = 0
    private var coinCarry = 0.0
    private var startedAt = 0L
    private var budgetMs = 0L

    // 每分钟金币（v1.2）
    private var coins0: Long? = null
    private var coins0At = 0L
    private var rateDone = false

    suspend fun run(maxSec: Int): Result {
        startedAt = System.currentTimeMillis()
        budgetMs = maxSec * 1000L
        logger.startRun(run)
        logger.event("swipe", "开始刷视频：$label 本段最多 ${maxSec / 60} 分 ${maxSec % 60} 秒，每个视频 ${minSec}~${this.maxSec} 秒")
        var end = End("手动停止")
        try {
            ensureInApp(initial = true)
            // 设了每分钟最少金币时要先读一次挂件上的金币数，必须问模型；否则先试本地模板
            if (minRate <= 0) tryLocalStart()
            while (true) {
                currentCoroutineContext().ensureActive()
                if (elapsedMs() >= budgetMs) throw End("本段时间到")
                val w = widget ?: run {
                    check(if (step == 0) "刚开始刷视频，确认是否在视频流、金币挂件在哪" else "需要重新找金币挂件")
                    continue
                }
                if (minRate > 0 && !rateDone && coins0 != null && System.currentTimeMillis() - coins0At >= RATE_AFTER_MS) {
                    check("测一下刷视频每分钟能得多少金币（读挂件上的金币数）", measure = true)
                    continue
                }
                watchOne(w)
            }
        } catch (e: End) {
            end = e
        } catch (e: CancellationException) {
            throw e
        } finally {
            val wall = (elapsedMs() / 1000).toInt()
            val eff = session.effectiveSec.roundToInt()
            run = run.copy(endTime = System.currentTimeMillis(), endReason = end.reason, steps = step)
            logger.updateRun(run)
            prefs.updateAppDay(pkg) {
                it.copy(
                    swipeWallSec = it.swipeWallSec + wall,
                    swipeSec = it.swipeSec + eff,
                    swipeVideos = it.swipeVideos + session.videos,
                    swipeEnd = if (end.today) end.reason else it.swipeEnd,
                    lastReason = "刷视频：${end.reason}",
                )
            }
            logger.event(
                "swipe",
                "结束刷视频：$label · ${end.reason} · ${wall / 60} 分 ${wall % 60} 秒 · 视频 ${session.videos} 个（金币在涨的 ${session.earningVideos} 个）· 有效 $eff 秒 · 调用 ${run.calls}" +
                    if (end.today) " · 今天不再刷" else if (end.rest) " · 歇一会儿再刷" else "",
            )
            publish("结束：${end.reason}")
        }
        val wall = (elapsedMs() / 1000).toInt()
        return Result(wall, session.effectiveSec.roundToInt(), session.videos, run.calls, end.reason, if (end.today) end.reason else null, end.fatal, end.rest)
    }

    private fun elapsedMs() = System.currentTimeMillis() - startedAt

    // ---------------- 本地确认在视频流（v1.2，省掉开头的 2~4 次调用） ----------------

    /**
     * 用上次模型确认过的挂件位置和样子比一比：对上了 = 在视频流里，直接开刷。
     * 对不上按一次返回（从赚钱页回到首页视频流）再比；还对不上就交给模型（和以前一样）。
     */
    private suspend fun tryLocalStart() {
        val (box, tpl) = prefs.swipeWidget(pkg) ?: return
        status("本地确认是否在视频流")
        for (attempt in 0..1) {
            if (attempt == 1) {
                actuator.back()
                delay(1800)
                if (svc.foregroundPackage() != pkg) {
                    ensureInApp(initial = false)
                    return
                }
            }
            repeat(3) {
                val cur = svc.perceiver.sampleRegions(listOf(box))?.regions?.firstOrNull()
                if (cur != null && SwipeMath.Template.matches(tpl, cur)) {
                    widget = box
                    localStep("挂件和上次记下的一致（相似度 ${"%.0f".format(SwipeMath.Template.similarity(tpl, cur) * 100)}%），已在视频流，不问模型" + if (attempt == 1) "（按了一次返回）" else "")
                    return
                }
                delay(900)
            }
        }
        logger.event("swipe", "$label：本地没对上挂件，问模型")
    }

    // ---------------- 看一个视频 ----------------

    private suspend fun watchOne(w: Box) {
        val video = SwipeMath.Video(STALL_TICKS)
        val target = Random.nextInt(minSec, maxSec + 1)
        val t0 = System.currentTimeMillis()
        var lastThumb: IntArray? = null
        var shotFails = 0
        var tick = 0
        var why: String? = null
        // 重播过一次就记住：没到最少秒时重播的，到了最少秒立刻划走
        var replayed = false
        loops.reset()
        val n = session.videos + 1
        while (true) {
            currentCoroutineContext().ensureActive()
            val loopStart = System.currentTimeMillis()
            val s = svc.perceiver.sampleRegions(listOf(w, FULL))
            if (s == null) {
                if (++shotFails >= 5) throw End("截图连续失败")
            } else {
                video.add(watcher.tick(s.regions[0]))
                lastThumb = s.regions[1]
                if (loops.add(tick, s.regions[1])) replayed = true
            }
            val elapsedSec = ((System.currentTimeMillis() - t0) / 1000).toInt()
            status("刷视频 ${elapsedMs() / 60000}/${budgetMs / 60000}分 · 第${n}个 ${elapsedSec}/${target}s · " + when {
                !watcher.warm -> "…"
                video.staticRun > 0 -> "金币不动${video.staticRun}s"
                video.moving > 0 -> "金币在涨"
                else -> "看不准"
            })
            if (++tick % 4 == 0) checkForeground()
            why = SwipeMath.leaveReason(elapsedSec, minSec, target, video, replayed, STALL_TICKS, QUIET_TICKS)
            if (why != null || elapsedMs() >= budgetMs) break
            delay((SAMPLE_MS - (System.currentTimeMillis() - loopStart)).coerceAtLeast(100))
        }

        // 记账
        session.add(video)
        val eff = video.effective
        coinCarry += eff / 60.0 * task.swipeCoinsPerMin
        val coins = coinCarry.toLong()
        coinCarry -= coins
        prefs.addDaily(pkg, coins = coins, swipeSec = eff.roundToInt().toLong())
        val watched = (System.currentTimeMillis() - t0) / 1000
        val verdict = when {
            why == null -> "本段时间到"
            video.earning -> "金币在涨 · $why"
            video.static > video.uncertain -> "金币不动 · $why"
            else -> "看不准 · $why"
        }
        localStep("视频 #$n 看了 ${watched}s（目标 ${target}s）：涨 ${video.moving}s / 不动 ${video.static}s / 看不准 ${video.uncertain}s → $verdict")

        if (elapsedMs() >= budgetMs) return
        // 上滑下一个（位置、速度带点随机，像人手）
        val before = lastThumb
        val x = 500 + Random.nextInt(-40, 41)
        actuator.swipeNorm(x, 760 + Random.nextInt(-30, 31), x + Random.nextInt(-30, 31), 260 + Random.nextInt(-30, 31), Random.nextLong(250, 420))
        delay(SETTLE_MS + Random.nextLong(0, 600))

        // 上滑没反应（弹窗挡住）或金币一直不涨：问模型
        // 整屏缩成 16×16 比颜色：上滑成功画面会整体换掉；有弹窗挡着时几乎不变
        val after = svc.perceiver.sampleRegions(listOf(FULL))?.regions?.firstOrNull()
        val stuck = before != null && after != null && SwipeMath.diff(before, after, STUCK_CHANNEL).frac < STUCK_FRAC
        if (!stuck) stuckFeed = 0
        val stallWhy = session.needCheck()
        when {
            stallWhy != null -> check(stallWhy, stall = true)
            stuck -> check("上滑后画面没有变化，可能有弹窗挡住", stuck = true)
        }
    }

    // ---------------- 问模型 ----------------

    /** 问一次模型当前画面。stall = 因为金币不涨而问；measure = 读挂件上的金币数算每分钟金币。 */
    private suspend fun check(why: String, stall: Boolean = false, stuck: Boolean = false, measure: Boolean = false) {
        if (++checks > MAX_CHECKS) throw End("检查次数超过 $MAX_CHECKS 次，今天不再刷", today = true)
        prefs.dailyLimitHit()?.let { throw End("$it，停止刷视频") }
        ensureInApp(initial = false)
        step++
        status("问模型：$why")
        val obs = svc.perceiver.observe(prefs.longEdge)
        val img = obs.scaled ?: throw End("截图失败：${obs.shotError}")
        val elements = obs.elementLines()
        var res: LlmClient.Result? = null
        for (attempt in 1..3) {
            res = client.chat(Prompts.SWIPE_CHECK_SYSTEM, Prompts.swipeCheckUser(label, why, Prompts.trimElements(elements, SWIPE_ELEMENTS)), toBase64(img), schema = Prompts.SWIPE_CHECK_SCHEMA)
            run = run.copy(calls = run.calls + 1, tokensIn = run.tokensIn + res.tokensIn, tokensOut = run.tokensOut + res.tokensOut)
            prefs.addDaily(pkg, calls = 1, tokensIn = res.tokensIn, tokensOut = res.tokensOut, tokensCached = res.tokensCached)
            prefs.updateAppDay(pkg) { it.copy(calls = it.calls + 1) }
            if (res.ok) break
            if (NetBackoff.isFatal(res.httpCode)) throw End("模型配置错误：${res.error}", fatal = true)
            delay(5000L * attempt)
        }
        val r = res!!
        if (!r.ok) {
            record(obs, img, null, "模型请求失败：${r.error}", r, why)
            throw End("模型请求失败：${r.error}")
        }
        val parsed = parseCheck(r.content)
        record(obs, img, parsed.box, "${parsed.state}：${parsed.reason}" + (parsed.coins?.let { "（挂件金币 $it）" } ?: ""), r, why)
        when (parsed.state) {
            "limit" -> throw End("模型确认：刷视频金币今天到上限了（${parsed.reason}）", today = true)
            "third_party" -> {
                // 要打开 / 下载 / 体验别的 App 才继续给金币：不点，关掉弹窗，结束这一段
                actuator.back()
                delay(1200)
                throw End("要体验第三方 App 才继续给金币（${parsed.reason}），不点，先歇一会儿", rest = true)
            }
            "feed" -> {
                val box = parsed.box
                if (box == null) {
                    if (++noWidget >= 2) throw End("在视频流里但找不到金币计时挂件（${parsed.reason}）", today = true)
                    navigate("模型说在视频流但没找到金币挂件")
                    return
                }
                onCoins(parsed.coins, measure)
                val old = widget
                val moved = old == null || com.autocoin.assistant.core.iou(old, box) < 0.5
                if (stall && !moved) {
                    stallConfirms++
                    logger.event("swipe", "$label：在视频流里，但金币一直不涨（第 $stallConfirms 次确认）")
                    if (stallConfirms >= STALL_CONFIRMS) throw End("金币不再增加（$why，模型 $stallConfirms 次确认画面正常）", today = true)
                }
                if (stuck && !moved && ++stuckFeed >= STUCK_CONFIRMS) {
                    throw End("上滑后画面一直不变（模型 $stuckFeed 次说在视频流），上滑可能无效", today = true)
                }
                if (moved) watcher.reset()
                widget = box
                saveTemplate(box)
                // 只有“因为金币不涨而问”才重新计数；上滑没反应但其实在视频流的，继续累计“不涨”的视频
                if (stall || moved) session.resetCheck()
            }
            else -> navigate(parsed.reason)
        }
    }

    /** 记下挂件样子，下次开始刷视频时本地比对（模型确认过的才记）。 */
    private suspend fun saveTemplate(box: Box) {
        val cur = svc.perceiver.sampleRegions(listOf(box))?.regions?.firstOrNull() ?: return
        prefs.saveSwipeWidget(pkg, box, cur)
    }

    /** 挂件上的金币数：第一次记下，约 3 分钟后再读一次算每分钟金币（设了下限才用）。 */
    private fun onCoins(coins: Long?, measure: Boolean) {
        if (minRate <= 0 || rateDone) return
        val now = System.currentTimeMillis()
        if (coins0 == null) {
            if (coins == null) {
                if (measure || step >= 3) {
                    rateDone = true
                    logger.event("swipe", "$label：读不到挂件上的金币数，没法按“每分钟最少金币”判断，照常刷")
                }
                return
            }
            coins0 = coins
            coins0At = now
            return
        }
        if (!measure) return
        rateDone = true
        val rate = SwipeMath.coinsPerMin(coins0, coins0At, coins, now)
        if (rate == null) {
            logger.event("swipe", "$label：两次读到的金币数（$coins0 → $coins）没法算速度，照常刷")
            return
        }
        prefs.updateAppDay(pkg) { it.copy(swipeRate = rate) }
        val msg = "刷视频实测每分钟约 ${"%.1f".format(rate)} 金币（$coins0 → $coins，${(now - coins0At) / 60000} 分钟）"
        logger.event("swipe", "$label：$msg，下限 $minRate")
        if (rate < minRate) throw End("$msg，低于设定的每分钟 $minRate 金币", today = true)
    }

    private data class Check(val state: String, val box: Box?, val reason: String, val coins: Long?)

    private fun parseCheck(raw: String): Check {
        val body = ActionParser.extractJsonObject(raw) ?: return Check("not_feed", null, "输出不是 JSON", null)
        val o = runCatching { json.parseToJsonElement(body) as JsonObject }.getOrNull() ?: return Check("not_feed", null, "JSON 格式错误", null)
        val state = (o["state"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase() ?: "not_feed"
        val reason = (o["reason"] as? JsonPrimitive)?.contentOrNull.orEmpty().take(60)
        val arr = (o["widget"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull ?: (it as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.roundToInt() }
        val box = if (arr != null && arr.size >= 4) SwipeMath.sanitizeWidget(arr[0], arr[1], arr[2], arr[3]) else null
        val coins = (o["coins"] as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.filter(Char::isDigit)?.toLongOrNull() }?.takeIf { it in 0..100_000_000 }
        return Check(if (state in STATES) state else "not_feed", box, reason, coins)
    }

    /** 不在视频流：交给 AI 循环走几步回去（带全部护栏：禁点、前台、卡死恢复）。 */
    private suspend fun navigate(why: String) {
        if (++navs > MAX_NAVS) throw End("多次回不到视频流（$why）", today = true)
        logger.event("swipe", "$label：不在视频流（$why），让 AI 回到视频流（第 $navs 次）")
        widget = null
        val out = AgentRunner(svc, pkg, batchId, batchPos, goal = Prompts.swipeNavTask(entry), stepCap = NAV_STEPS).run()
        run = run.copy(calls = run.calls + out.calls)
        if (out.fatal) throw End(out.reason, fatal = true)
        if (out.thirdParty) throw End("要体验第三方 App 才继续给金币（${out.reason}），不点，先歇一会儿", rest = true)
        if (out.status != AppDay.DONE) throw End("回不到视频流：${out.reason}", today = out.status == AppDay.GAVE_UP)
        session.resetCheck()
    }

    // ---------------- 前台 ----------------

    private suspend fun ensureInApp(initial: Boolean) {
        val fg = svc.foregroundPackage()
        if (fg == pkg || fg == null) return
        if (!initial && fg !in AgentRunner.SYSTEM_PKGS && fg != launcher && fg != svc.packageName) {
            actuator.back()
            delay(1500)
            if (svc.foregroundPackage() == pkg) return
        }
        status("启动 $label")
        actuator.home()
        delay(1200)
        val r = actuator.launchApp(pkg)
        logger.event("launch", "刷视频：$label ${if (r.ok) "成功" else "失败"}：${r.detail}")
        if (!r.ok) throw End("启动 $label 失败：${r.detail}")
        var left = prefs.launchWaitMs
        while (left > 0) {
            status("等开屏 ${(left + 999) / 1000}s")
            delay(minOf(1000L, left))
            left -= 1000
        }
        widget = null
        watcher.reset()
    }

    private suspend fun checkForeground() {
        val fg = svc.foregroundPackage()
        if (fg == null || fg == pkg || fg in AgentRunner.SYSTEM_PKGS) return
        if (++foreignTimes > MAX_FOREIGN) throw End("多次跑出 $label")
        logger.event("guard", "刷视频时前台变成 ${svc.appLabel(fg)}($fg)，回到 $label（第 $foreignTimes 次）")
        ensureInApp(initial = false)
    }

    // ---------------- 记录 ----------------

    private suspend fun record(obs: Observation, img: Bitmap, box: Box?, result: String, res: LlmClient.Result, why: String) {
        run = run.copy(steps = step)
        val annotated = withContext(Dispatchers.Default) { drawBox(img, box) }
        val rec = StepRecord(
            n = step,
            time = obs.time,
            pkg = obs.pkg,
            kind = "swipe_check",
            action = "check",
            brief = "刷视频检查",
            reason = why,
            result = result,
            ok = res.ok,
            elements = obs.elementLines(),
            raw = res.content.take(1000).ifEmpty { res.error.orEmpty() },
            latencyMs = res.latencyMs,
            tokensIn = res.tokensIn,
            tokensOut = res.tokensOut,
            hash = obs.hash?.let(ImageMath::toHex),
        )
        withContext(Dispatchers.IO) { logger.addStep(run.id, rec, annotated) }
        annotated.recycle()
        logger.updateRun(run)
        publish("检查：$result")
    }

    private suspend fun localStep(msg: String) {
        step++
        run = run.copy(steps = step)
        val rec = StepRecord(n = step, time = System.currentTimeMillis(), pkg = pkg, kind = "swipe", brief = "刷视频", result = msg)
        withContext(Dispatchers.IO) { logger.addStep(run.id, rec, null) }
        if (step % 5 == 0) logger.updateRun(run)
        publish(msg)
    }

    private fun drawBox(img: Bitmap, box: Box?): Bitmap {
        val out = img.copy(Bitmap.Config.ARGB_8888, true)
        if (box != null) {
            val c = Canvas(out)
            val p = Paint().apply {
                style = Paint.Style.STROKE
                strokeWidth = 4f
                color = Color.MAGENTA
            }
            val r = android.graphics.RectF(box.left / 1000f * out.width, box.top / 1000f * out.height, box.right / 1000f * out.width, box.bottom / 1000f * out.height)
            c.drawRect(r, p)
            // 实际比较的区域：框的内切椭圆
            p.color = Color.CYAN
            p.strokeWidth = 2f
            c.drawOval(r, p)
        }
        return out
    }

    private fun publish(line: String) {
        RunState.agent.value = AgentView(
            run.id,
            "$label · 刷视频" + if (batchPos.isEmpty()) "" else " ($batchPos)",
            session.videos,
            run.calls,
            0,
            run.tokensIn + run.tokensOut,
            line,
        )
    }

    private fun status(s: String) = RunState.setStatus("${label.take(2)} $s")

    private suspend fun toBase64(bmp: Bitmap): String = withContext(Dispatchers.Default) {
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 75, bos)
        Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }

    companion object {
        private const val SAMPLE_MS = 1000L
        private const val SETTLE_MS = 1200L
        /** 没到最少秒时，金币圈连续几秒不动就划走。 */
        private const val STALL_TICKS = 6
        /** 过了最少秒后，金币圈连续几秒不动就划走。 */
        private const val QUIET_TICKS = 3
        /** 连续几个视频金币不动就问模型。 */
        private const val STALL_VIDEOS = 4
        /** 模型几次确认“画面正常但金币不涨”就今天不再刷。 */
        private const val STALL_CONFIRMS = 2
        /** 上滑没反应、模型却说“在视频流”连续几次就放弃（上滑手势在这个 App 里无效）。 */
        private const val STUCK_CONFIRMS = 3
        private const val MAX_CHECKS = 12
        private const val MAX_NAVS = 3
        private const val NAV_STEPS = 12
        private const val MAX_FOREIGN = 4
        /** 刷视频检查只带前这么多行元素（主要看截图；元素清单只用来辅助认弹窗）。 */
        private const val SWIPE_ELEMENTS = 40
        /** 第一次读到挂件金币数后，过多久再读一次算每分钟金币。 */
        private const val RATE_AFTER_MS = 3 * 60_000L
        /** 上滑前后整屏缩略图变化的像素比例低于这个值，判定上滑没反应。 */
        private const val STUCK_FRAC = 0.05
        /** 比“画面整体换没换”用更灵敏的通道差（换视频后几乎所有像素都会变）。 */
        private const val STUCK_CHANNEL = 12
        private val FULL = Box(0, 0, 1000, 1000)
        private val STATES = listOf("feed", "not_feed", "limit", "third_party")
    }
}
