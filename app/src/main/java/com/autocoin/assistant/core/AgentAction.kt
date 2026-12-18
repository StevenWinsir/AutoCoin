package com.autocoin.assistant.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.roundToInt

/** 模型输出的一条动作（已规范化）。坐标为 0–1000 归一化。 */
@Serializable
data class AgentAction(
    val action: String,
    val observation: String = "",
    val reason: String = "",
    val mark: Int? = null,
    val x: Int? = null,
    val y: Int? = null,
    val direction: String? = null,
    val distance: Double? = null,
    val seconds: Int? = null,
    val rewardDone: Boolean = false,
    /** done 时：屏幕上看广告 / 宝箱的最短倒计时（分钟，向上取整）；没有倒计时（明日再来）为 null。 */
    val nextMin: Int? = null,
    /** v1.2：reward_done 时这一个广告给的金币数（读不出来为 null）。 */
    val rewardCoins: Int? = null,
    /** v1.2：reward_done 时是哪一项："ad" 看广告 / "box" 开宝箱 / "task" 自定义任务（v1.3）。 */
    val rewardKind: String? = null,
    /**
     * v1.3.2：这一步是因为单次奖励低于用户设的下限而放弃不看（点放弃 / 关闭 / × / 返回），
     * 填弹窗写明的这一次金币数（看不清数字为 0）；配合 [rewardKind] 说明是哪一项。不是放弃为 null。
     */
    val skipCoins: Int? = null,
) {
    /** 日志/历史里的一行简写。 */
    fun brief(): String = when (action) {
        TAP_MARK -> "tap_mark #$mark"
        TAP_XY -> "tap_xy($x,$y)"
        LONG_PRESS -> "long_press($x,$y)"
        SWIPE -> "swipe ${direction ?: "up"} ${distance ?: 0.5}"
        WAIT -> "wait ${seconds}s"
        DONE -> if (nextMin != null) "done（${nextMin} 分钟后再来）" else "done"
        else -> action
    }

    companion object {
        const val TAP_MARK = "tap_mark"
        const val TAP_XY = "tap_xy"
        const val LONG_PRESS = "long_press"
        const val SWIPE = "swipe"
        const val BACK = "back"
        const val WAIT = "wait"
        const val RELAUNCH = "relaunch"
        const val DONE = "done"
        const val GIVE_UP = "give_up"
        val ALL = listOf(TAP_MARK, TAP_XY, LONG_PRESS, SWIPE, BACK, WAIT, RELAUNCH, DONE, GIVE_UP)
        val DIRECTIONS = listOf("up", "down", "left", "right")
    }
}

/** 解析结果：成功给出动作，失败给出可读原因（会作为“程序反馈”交给下一回合）。 */
sealed class ParseResult {
    data class Ok(val action: AgentAction) : ParseResult()
    data class Err(val message: String) : ParseResult()
}

/**
 * 把模型原始输出解析成动作：去掉 Markdown 围栏 → 截取第一个完整 JSON 对象 → 宽松读取字段 → 规范化与校验。
 */
object ActionParser {
    private val lenient = Json { isLenient = true; ignoreUnknownKeys = true }

    private val ALIASES = mapOf(
        "tap" to "_tap", "click" to "_tap", "press" to "_tap",
        "tapmark" to AgentAction.TAP_MARK, "click_mark" to AgentAction.TAP_MARK, "tap_id" to AgentAction.TAP_MARK,
        "tapxy" to AgentAction.TAP_XY, "click_xy" to AgentAction.TAP_XY, "tap_point" to AgentAction.TAP_XY,
        "longpress" to AgentAction.LONG_PRESS, "long_click" to AgentAction.LONG_PRESS,
        "scroll" to AgentAction.SWIPE, "slide" to AgentAction.SWIPE,
        "go_back" to AgentAction.BACK, "press_back" to AgentAction.BACK,
        "sleep" to AgentAction.WAIT, "restart" to AgentAction.RELAUNCH,
        "finish" to AgentAction.DONE, "finished" to AgentAction.DONE, "complete" to AgentAction.DONE,
        "giveup" to AgentAction.GIVE_UP, "abort" to AgentAction.GIVE_UP,
    )

    /** 从任意文本中取出第一个括号配平的 JSON 对象（会跳过字符串里的括号）。 */
    fun extractJsonObject(text: String): String? {
        val s = text.replace("```json", "```").replace("```", "")
        var start = -1
        var depth = 0
        var inStr = false
        var esc = false
        for (i in s.indices) {
            val c = s[i]
            if (inStr) {
                when {
                    esc -> esc = false
                    c == '\\' -> esc = true
                    c == '"' -> inStr = false
                }
                continue
            }
            when (c) {
                '"' -> if (start >= 0) inStr = true
                '{' -> {
                    if (start < 0) start = i
                    depth++
                }
                '}' -> if (start >= 0) {
                    depth--
                    if (depth == 0) return s.substring(start, i + 1)
                }
            }
        }
        return null
    }

    fun parse(raw: String): ParseResult {
        if (raw.isBlank()) return ParseResult.Err("模型返回为空")
        val body = extractJsonObject(raw) ?: return ParseResult.Err("没有找到 JSON 对象")
        val obj = try {
            lenient.parseToJsonElement(body) as? JsonObject ?: return ParseResult.Err("JSON 不是对象")
        } catch (e: Exception) {
            return ParseResult.Err("JSON 格式错误：${e.message?.take(60)}")
        }
        var action = str(obj["action"])?.lowercase()?.trim()?.replace('-', '_')?.replace(' ', '_')
            ?: return ParseResult.Err("缺少 action 字段")
        action = ALIASES[action] ?: action
        val mark = int(obj["mark"]) ?: int(obj["id"])
        var x = int(obj["x"])
        var y = int(obj["y"])
        // 兼容 "point":[x,y] / "coordinate":[x,y]
        if (x == null || y == null) {
            val arr = (obj["point"] ?: obj["coordinate"] ?: obj["coords"]) as? kotlinx.serialization.json.JsonArray
            if (arr != null && arr.size >= 2) {
                x = int(arr[0])
                y = int(arr[1])
            }
        }
        if (action == "_tap") action = if (mark != null && x == null) AgentAction.TAP_MARK else AgentAction.TAP_XY
        if (action !in AgentAction.ALL) return ParseResult.Err("未知动作「$action」")
        return ParseResult.Ok(
            AgentAction(
                action = action,
                observation = str(obj["observation"]).orEmpty().take(120),
                reason = str(obj["reason"]).orEmpty().take(120),
                mark = mark,
                x = x,
                y = y,
                direction = str(obj["direction"])?.lowercase()?.trim(),
                distance = num(obj["distance"]),
                seconds = int(obj["seconds"]),
                rewardDone = bool(obj["reward_done"]) ?: bool(obj["rewardDone"]) ?: false,
                nextMin = int(obj["next_min"]) ?: int(obj["nextMin"]),
                rewardCoins = int(obj["reward_coins"]) ?: int(obj["rewardCoins"]),
                rewardKind = str(obj["reward_kind"]) ?: str(obj["rewardKind"]),
                skipCoins = int(obj["skip_coins"]) ?: int(obj["skipCoins"]),
            ),
        )
    }

    /**
     * 字段校验与规范化。markIds 为本回合清单里的编号；maxWait 为等待上限秒数。
     * tap_mark 编号不存在但给了坐标时，按坐标点击（模型常见的小失误，不必浪费一回合）。
     */
    fun validate(raw: AgentAction, markIds: Set<Int>, maxWait: Int): ParseResult {
        // 金币数 / 项目对所有动作都要规范化（最常见的是 tap_mark 点 × 领取时一起报）
        val a = normReward(raw)
        fun inRange(v: Int?) = v != null && v in 0..1000
        return when (a.action) {
            AgentAction.TAP_MARK -> when {
                a.mark != null && a.mark in markIds -> ParseResult.Ok(a)
                inRange(a.x) && inRange(a.y) -> ParseResult.Ok(a.copy(action = AgentAction.TAP_XY, mark = null))
                else -> ParseResult.Err("编号 #${a.mark} 不在本回合清单中（共 ${markIds.size} 个）；不在清单里的目标请用 tap_xy")
            }
            AgentAction.TAP_XY, AgentAction.LONG_PRESS ->
                if (inRange(a.x) && inRange(a.y)) ParseResult.Ok(a)
                else ParseResult.Err("${a.action} 需要 0–1000 范围内的 x、y，收到 x=${a.x} y=${a.y}")
            AgentAction.SWIPE -> {
                val dir = a.direction ?: "up"
                if (dir !in AgentAction.DIRECTIONS) ParseResult.Err("swipe 的 direction 只能是 up/down/left/right，收到 $dir")
                else ParseResult.Ok(a.copy(direction = dir, distance = (a.distance ?: 0.5).coerceIn(0.15, 0.8)))
            }
            AgentAction.WAIT -> ParseResult.Ok(a.copy(seconds = (a.seconds ?: 3).coerceIn(1, maxWait.coerceAtLeast(1))))
            AgentAction.DONE -> ParseResult.Ok(a.copy(nextMin = a.nextMin?.takeIf { it > 0 }?.coerceAtMost(24 * 60)))
            else -> ParseResult.Ok(a)
        }
    }

    /**
     * 只在 reward_done 时保留金币数；项目（reward_kind）在 reward_done 或放弃不看（skip_coins，v1.3.2）时保留。
     * 金币数不合理（≤0 或超过 100 万）当作没读出来。领取那一步不会同时是放弃，skip_coins 清掉。
     */
    private fun normReward(a: AgentAction): AgentAction {
        val kind = when (a.rewardKind?.trim()?.lowercase()) {
            "box", "宝箱", "chest" -> "box"
            "ad", "ads", "广告", "video" -> "ad"
            "task", "other", "custom", "任务", "其他" -> "task"
            else -> null
        }
        if (a.rewardDone) return a.copy(rewardCoins = a.rewardCoins?.takeIf { it in 1..1_000_000 }, rewardKind = kind, skipCoins = null)
        // 放弃了但看不清金币数：模型填 0，记为 0（= 放弃，金币数不明）
        val skip = a.skipCoins?.let { if (it in 1..1_000_000) it else 0 }
        val skipping = a.skipCoins != null && a.action in SKIP_ACTIONS
        return a.copy(rewardCoins = null, rewardKind = if (skipping) kind else null, skipCoins = if (skipping) skip else null)
    }

    /** 放弃不看只能是点（放弃 / 关闭 / ×）或返回。 */
    private val SKIP_ACTIONS = setOf(AgentAction.TAP_MARK, AgentAction.TAP_XY, AgentAction.BACK)

    private fun str(e: JsonElement?): String? =
        (e as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.takeIf { it.isNotBlank() && it != "null" }

    private fun num(e: JsonElement?): Double? {
        val p = e as? JsonPrimitive ?: return null
        if (p is JsonNull) return null
        return p.doubleOrNull ?: p.content.trim().trimEnd('s', 'S', '秒').toDoubleOrNull()
    }

    private fun int(e: JsonElement?): Int? = num(e)?.roundToInt()

    private fun bool(e: JsonElement?): Boolean? {
        val p = e as? JsonPrimitive ?: return null
        if (p is JsonNull) return null
        return p.booleanOrNull ?: when (p.content.trim().lowercase()) {
            "1", "yes", "是", "true" -> true
            "0", "no", "否", "false" -> false
            else -> null
        }
    }
}

/** 禁点规则：本地硬规则，优先于模型。命中禁点词且不含放行短语 → 拒绝执行。 */
object DenyRules {
    fun split(csv: String): List<String> =
        csv.split(',', '，', '\n', '、').map { it.trim() }.filter { it.isNotEmpty() }

    /** 返回命中的禁点词；未命中或被放行时返回 null。比较时忽略空格与大小写。 */
    fun hit(label: String, deny: List<String>, allow: List<String>): String? {
        val norm = label.replace(" ", "").lowercase()
        if (norm.isEmpty()) return null
        if (allow.any { it.isNotEmpty() && norm.contains(it.replace(" ", "").lowercase()) }) return null
        return deny.firstOrNull { it.isNotEmpty() && norm.contains(it.replace(" ", "").lowercase()) }
    }

    /**
     * 坐标点击时找“落点处的元素”：包含该点、带文字、面积最小且不超过屏幕 30% 的元素。
     * 大容器（整张广告卡片）不参与判断，避免误拦弹窗上的按钮。
     */
    fun <T> elementAt(items: List<T>, x: Int, y: Int, screenArea: Long, box: (T) -> Box, label: (T) -> String): T? =
        items.filter { box(it).contains(x, y) && label(it).isNotBlank() && box(it).area <= screenArea * 0.3 }
            .minByOrNull { box(it).area }
}
