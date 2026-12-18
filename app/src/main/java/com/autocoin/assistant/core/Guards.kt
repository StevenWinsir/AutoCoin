package com.autocoin.assistant.core

/**
 * 第 3 轮护栏里的纯逻辑（不依赖 Android，便于单元测试）。
 */

/**
 * 领取计数去重：R2 真机日志里，模型在“关闭广告”和紧接着的“再看1个→立即领取”两步都标了 reward_done，
 * 导致 21 次实际领取被记成 31 次。规则：两次计数之间必须出现过“等待”（看广告必然要等倒计时）。
 */
class RewardCounter {
    private var waitedSinceLast = true

    fun onWait() {
        waitedSinceLast = true
    }

    /** 模型标记了 reward_done 时调用；返回 true 表示计入。 */
    fun claim(): Boolean {
        if (!waitedSinceLast) return false
        waitedSinceLast = false
        return true
    }
}

/**
 * 动作循环检测（规划书 7.3）：最近 [window] 个非等待动作按两种动作交替出现，
 * 且其中一边的画面每次都一样（例如 点A → 返回 → 点A → 返回），判定为循环。
 * 出现等待就清空（广告流程里总有等待，不会被误判）。
 *
 * v1.2：真机日志里抖音在「赚钱页 点“去看视频”」→「首页视频流 点“赚钱”」之间来回点了 40 多次没被发现：
 * 首页视频每次都不一样，旧规则要求两边画面都一样；坐标 829 和 853 落在不同的 50 格里也被当成两个动作。
 * 现在：只要一边画面一样就算；点击按“同一个文字，或位置相差不到 60”算同一个动作（tap_mark 和 tap_xy 也能对上）。
 */
class LoopDetector(private val window: Int = 8, private val sameBits: Int = 2) {
    private val sigs = ArrayDeque<String>()
    private val hashes = ArrayDeque<Long?>()

    /** 最近一次检测到的循环里交替的两个动作（给模型的提示用）。 */
    var lastLoop: Pair<String, String>? = null
        private set

    fun reset() {
        sigs.clear()
        hashes.clear()
    }

    /** 记录一个已执行的非等待动作；返回 true 表示检测到循环（检测到后自动清空）。 */
    fun add(signature: String, hashBefore: Long?): Boolean {
        sigs.addLast(signature)
        hashes.addLast(hashBefore)
        while (sigs.size > window) {
            sigs.removeFirst()
            hashes.removeFirst()
        }
        if (sigs.size < window) return false
        for (i in 2 until window) if (!sameSig(sigs[i], sigs[i - 2])) return false
        if (sameSig(sigs[0], sigs[1])) return false // 同一个动作原地重复，交给“画面不变”检测
        val evenSame = (2 until window step 2).all { similar(hashes[it], hashes[it - 2]) }
        val oddSame = (3 until window step 2).all { similar(hashes[it], hashes[it - 2]) }
        if (!evenSame && !oddSame) return false
        lastLoop = sigs[window - 2] to sigs[window - 1]
        reset()
        return true
    }

    private fun similar(a: Long?, b: Long?): Boolean = a != null && b != null && ImageMath.hamming(a, b) <= sameBits

    companion object {
        private const val NEAR = 60

        /**
         * 动作签名："种类|文字|x|y"。tap_mark 和 tap_xy 都算 "tap"（模型有时点编号、有时点坐标点同一个按钮）。
         * markX/markY：tap_mark 的元素中心（0–1000）。
         */
        fun signature(a: AgentAction, markLabel: String?, markX: Int? = null, markY: Int? = null): String = when (a.action) {
            AgentAction.TAP_MARK -> "tap|${markLabel?.take(16) ?: "#${a.mark}"}|${markX ?: ""}|${markY ?: ""}"
            AgentAction.TAP_XY -> "tap||${a.x ?: 0}|${a.y ?: 0}"
            AgentAction.LONG_PRESS -> "long||${a.x ?: 0}|${a.y ?: 0}"
            AgentAction.SWIPE -> "swipe|${a.direction}||"
            else -> "${a.action}|||"
        }

        /** 同一个动作：种类相同，且（文字相同，或位置相差都不到 60）。 */
        fun sameSig(a: String, b: String): Boolean {
            if (a == b) return true
            val pa = a.split('|')
            val pb = b.split('|')
            if (pa.size < 4 || pb.size < 4 || pa[0] != pb[0]) return false
            if (pa[1].isNotEmpty() && pa[1] == pb[1]) return true
            val ax = pa[2].toIntOrNull()
            val ay = pa[3].toIntOrNull()
            val bx = pb[2].toIntOrNull()
            val by = pb[3].toIntOrNull()
            if (ax == null || ay == null || bx == null || by == null) return false
            return kotlin.math.abs(ax - bx) <= NEAR && kotlin.math.abs(ay - by) <= NEAR
        }

        /** 给人看的动作描述（提示模型“哪两个动作在来回”）。 */
        fun describe(sig: String): String {
            val p = sig.split('|')
            if (p.size < 4) return sig
            return when (p[0]) {
                "tap" -> if (p[1].isNotEmpty()) "点「${p[1]}」" else "点坐标(${p[2]},${p[3]})"
                "long" -> "长按(${p[2]},${p[3]})"
                "swipe" -> "滑动 ${p[1]}"
                else -> p[0]
            }
        }
    }
}

/**
 * 分级恢复（规划书 7.3）：返回 1 次 → 返回 3 次 → 重启 App → 再触发就放弃该 App。
 * 恢复后连续 [calmSteps] 步正常（或计入一次领取）就回到第 0 级。
 */
class RecoveryLadder(private val calmSteps: Int = 20) {
    var level = 0
        private set
    private var calm = 0

    enum class Step { BACK_1, BACK_3, RELAUNCH, GIVE_UP }

    fun next(): Step {
        level++
        calm = 0
        return when (level) {
            1 -> Step.BACK_1
            2 -> Step.BACK_3
            3 -> Step.RELAUNCH
            else -> Step.GIVE_UP
        }
    }

    fun onNormalStep() {
        if (level > 0 && ++calm >= calmSteps) level = 0
    }

    fun onProgress() {
        level = 0
        calm = 0
    }
}

/**
 * 网络 / 服务端临时故障的退避（规划书 7.4）：10 → 20 → 40 → 60 秒，连续 [pauseAfter] 次失败进入暂停。
 */
class NetBackoff(private val pauseAfter: Int = 5) {
    var fails = 0
        private set

    /** 记一次失败；返回本次应等待的秒数，返回 null 表示该进入暂停。 */
    fun onFail(): Int? {
        fails++
        if (fails >= pauseAfter) return null
        return DELAYS[(fails - 1).coerceAtMost(DELAYS.lastIndex)]
    }

    fun reset() {
        fails = 0
    }

    companion object {
        private val DELAYS = intArrayOf(10, 20, 40, 60)

        /** 只把“等一等可能就好”的错误当作临时故障：断网/超时（0）、408、429、5xx。 */
        fun isTransient(httpCode: Int): Boolean = httpCode == 0 || httpCode == 408 || httpCode == 429 || httpCode in 500..599

        /** 配置错误（-1 = 本地配置不完整）：继续跑也没用，整个轮转停止。 */
        fun isFatal(httpCode: Int): Boolean = httpCode == -1 || httpCode == 401 || httpCode == 403 || httpCode == 404
    }
}

/**
 * 界面倒计时读取（第 4 轮修计时）：R2 日志里喜番广告页的提示条“30秒后可领取4000金币”→“已成功领取4000金币”
 * 就在界面结构里，抖音极速版的“xx秒后可领奖励，关闭”→“领取成功，关闭”也是。
 * 等待时本地每 0.5 秒读一次，不再依赖模型估算的秒数（模型调用本身要 2~4 秒，R2 每次都多等 5~8 秒）。
 */
object Countdown {
    sealed interface Reading
    data class Left(val sec: Int, val text: String) : Reading
    data class Finished(val text: String) : Reading

    private val LEFT = listOf(
        Regex("(\\d{1,3})\\s*(?:秒|s|S)\\s*(?:后|后可|后即可|后领|后获得|后关闭|可领|即可)"),
        Regex("(?:倒计时|还需|还剩|再看|剩余)\\s*(\\d{1,3})\\s*(?:秒|s|S)"),
        Regex("(?:奖励|金币).{0,6}?(\\d{1,3})\\s*(?:秒|s|S)$"),
    )
    private val DONE = Regex("已成功领取|领取成功|已领取奖励|奖励已到账|奖励已发放|已获得奖励|已获得\\d+|可领取奖励，关闭|已完成观看|观看完成")

    /** texts：当前界面所有文字节点。返回 null 表示界面上没有倒计时相关文字。 */
    fun read(texts: List<String>): Reading? {
        var best: Left? = null
        var done: Finished? = null
        for (t in texts) {
            if (t.length > 40) continue
            for (r in LEFT) {
                val m = r.find(t) ?: continue
                val n = m.groupValues[1].toIntOrNull() ?: continue
                if (n in 1..300 && (best == null || n < best.sec)) best = Left(n, t)
                break
            }
            if (done == null && DONE.containsMatchIn(t)) done = Finished(t)
        }
        return best ?: done
    }
}

/**
 * 等待循环护栏：R3 真机出现过一直“等待”出不来的情况。现有的“画面不变”与“来回循环”检测都会被等待清零，
 * 所以单独统计“自上次非等待动作以来累计等了多久”（含本地等待）。
 */
class WaitStreak(private val hintSec: Int = 75, private val recoverSec: Int = 150) {
    var seconds = 0
        private set
    private var hinted = false

    enum class Verdict { OK, HINT, RECOVER }

    fun add(sec: Int): Verdict {
        seconds += sec
        return when {
            seconds >= recoverSec -> Verdict.RECOVER.also { reset() }
            seconds >= hintSec && !hinted -> Verdict.HINT.also { hinted = true }
            else -> Verdict.OK
        }
    }

    fun reset() {
        seconds = 0
        hinted = false
    }
}
