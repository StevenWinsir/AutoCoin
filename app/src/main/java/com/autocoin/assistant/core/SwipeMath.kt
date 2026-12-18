package com.autocoin.assistant.core

import kotlin.math.abs
import kotlin.math.max

/**
 * 刷视频时判断“金币在不在涨”（v1.2 重写）。纯算法，输入是缩小后的像素（ARGB）。
 *
 * v1.1 真机问题：抖音极速版的金币挂件在弹幕区、底色半透明，“和 3 秒前比有没有像素变”会把飘过的弹幕、
 * 背后视频的变化都当成“圈在走”，结果金币早停了还一直看（单个视频看了 160 秒）。
 *
 * v1.2 改成“台阶检测”：进度圈走过一个像素，这个像素从“底圈颜色”变成“进度颜色”，**之前稳定、之后也稳定**，
 * 像一级台阶；弹幕、背后视频的像素要么一直在变（不稳定），要么变一下又变回去（不是台阶），都不算。
 */
object SwipeMath {
    enum class Tick { MOVING, STATIC, UNCERTAIN }

    data class Diff(val changed: Int, val total: Int) {
        val frac: Double get() = if (total == 0) 0.0 else changed.toDouble() / total
    }

    /** 两个像素 RGB 三个通道里最大的差。 */
    fun chan(x: Int, y: Int): Int = max(
        abs(((x shr 16) and 0xFF) - ((y shr 16) and 0xFF)),
        max(abs(((x shr 8) and 0xFF) - ((y shr 8) and 0xFF)), abs((x and 0xFF) - (y and 0xFF))),
    )

    /** 单个通道差超过 [channelThreshold] 的像素数。 */
    fun diff(a: IntArray, b: IntArray, channelThreshold: Int = 40): Diff {
        val n = minOf(a.size, b.size)
        var changed = 0
        for (i in 0 until n) if (chan(a[i], b[i]) > channelThreshold) changed++
        return Diff(changed, n)
    }

    /**
     * 面积平均缩小（每个输出像素 = 对应方块里所有像素的平均）。
     * 比系统的双线性缩放稳：细的进度圈不会时有时无，弹幕笔画也不会忽闪。
     */
    fun boxDownscale(src: IntArray, w: Int, h: Int, n: Int): IntArray {
        val out = IntArray(n * n)
        for (oy in 0 until n) {
            val y0 = oy * h / n
            val y1 = maxOf(y0 + 1, (oy + 1) * h / n)
            for (ox in 0 until n) {
                val x0 = ox * w / n
                val x1 = maxOf(x0 + 1, (ox + 1) * w / n)
                var r = 0L
                var g = 0L
                var b = 0L
                var c = 0L
                for (y in y0 until minOf(y1, h)) {
                    val row = y * w
                    for (x in x0 until minOf(x1, w)) {
                        val p = src[row + x]
                        r += (p shr 16) and 0xFF
                        g += (p shr 8) and 0xFF
                        b += p and 0xFF
                        c++
                    }
                }
                if (c == 0L) c = 1
                out[oy * n + ox] = (0xFF shl 24) or ((r / c).toInt() shl 16) or ((g / c).toInt() shl 8) or (b / c).toInt()
            }
        }
        return out
    }

    /** 挂件框的内切椭圆（挂件多是圆的，框的四个角露出背后的视频）。 */
    fun ellipseMask(side: Int, scale: Double = 0.95): BooleanArray = BooleanArray(side * side) { i ->
        val x = (i % side + 0.5) / side - 0.5
        val y = (i / side + 0.5) / side - 0.5
        x * x + y * y <= 0.25 * scale * scale
    }

    /**
     * 盯着挂件判断“圈在不在走”（台阶检测）。每秒喂一帧 [tick]，保留最近 9 帧（编号 0 最旧 … 8 最新）。
     * 一个像素算“台阶”（进度条刚走过它），满足其一：
     * - 严格台阶：第 2~4 帧稳定、第 6~8 帧稳定、两段差得多（第 5 帧允许是过渡）；
     * - 长稳台阶：第 4~8 帧（5 秒）都稳定在新颜色，第 0~2 帧每一帧都和新颜色差得多。
     *   给“底圈半透明、透出来的视频在动”的挂件用：之前不稳定，但进度条走过后会一直稳定。
     *   视频里偶尔静止 1~2 秒的地方撑不过 5 秒，弹幕更撑不过。
     * 判断：
     * - 一帧台阶 ≥ [MIN_STEPS]，或最近 3 帧合计 ≥ [MIN_STEPS_3] → 在走；
     * - 台阶多到占挂件一大片（背后换镜头、上滑换视频，透过半透明挂件整片一起变）→ 看不准；
     * - 最近 3 帧稳定的像素太少（挂件全透明、背后画面一直在动）→ 看不准；
     * - 否则 → 不动。
     * 挂件框不变时历史跨视频保留（换视频那一下只会产生几帧“看不准”），新视频不用重新预热。
     */
    class StepWatcher(
        private val side: Int = 32,
        private val stable: Int = STABLE_CHANNEL,
        private val step: Int = STEP_CHANNEL,
    ) {
        private val mask = ellipseMask(side)
        private val maskCount = mask.count { it }
        private val frames = ArrayDeque<IntArray>()
        private val recent = ArrayDeque<Int>()

        /** 最近一帧的台阶数 / 稳定像素数（日志和测试用）。 */
        var lastSteps = 0
            private set
        var lastObserved = 0
            private set

        val warm: Boolean get() = frames.size >= STRICT_FRAMES

        fun reset() {
            frames.clear()
            recent.clear()
        }

        fun tick(cur: IntArray): Tick {
            frames.addLast(cur)
            while (frames.size > LONG_FRAMES) frames.removeFirst()
            if (!warm) return Tick.UNCERTAIN
            // 帧不够 9 帧时只做严格台阶（o = 严格那 7 帧在 frames 里的起点）
            val long = frames.size >= LONG_FRAMES
            val o = frames.size - STRICT_FRAMES
            val n = minOf(mask.size, frames.minOf { it.size })
            var steps = 0
            var observed = 0
            for (i in 0 until n) {
                if (!mask[i]) continue
                if (!stableRun(i, o + 4, o + 7)) continue
                observed++
                val after = frames[o + 4][i]
                val strict = stableRun(i, o, o + 3) && chan(frames[o + 2][i], after) > step && chan(frames[o][i], frames[o + 6][i]) > step
                val longStep = !strict && long && stableRun(i, 4, 9) && (0..2).all { chan(frames[it][i], after) > step }
                if (strict || longStep) steps++
            }
            lastSteps = steps
            lastObserved = observed
            val scene = steps * 100 > maskCount * SCENE_PCT
            recent.addLast(if (scene) 0 else steps)
            while (recent.size > 3) recent.removeFirst()
            return when {
                scene -> Tick.UNCERTAIN
                steps >= MIN_STEPS || recent.sum() >= MIN_STEPS_3 -> Tick.MOVING
                observed * 100 < maskCount * MIN_OBSERVED_PCT -> Tick.UNCERTAIN
                else -> Tick.STATIC
            }
        }

        /** frames[from until to] 里这个像素一直稳定。 */
        private fun stableRun(i: Int, from: Int, to: Int): Boolean {
            val first = frames[from][i]
            for (k in from + 1 until to) {
                if (chan(frames[k][i], frames[k - 1][i]) > stable) return false
                if (chan(frames[k][i], first) > stable) return false
            }
            return true
        }

        private companion object {
            const val STRICT_FRAMES = 7
            const val LONG_FRAMES = 9
        }
    }

    /** 稳定像素的通道容差（缩图、压缩带来的小抖动）。 */
    const val STABLE_CHANNEL = 22
    /** 台阶：前后通道差至少这么大。 */
    const val STEP_CHANNEL = 40
    /** 一帧至少几个台阶算“在走”。 */
    const val MIN_STEPS = 2
    /** 最近 3 帧合计至少几个台阶算“在走”（很慢的圈每秒只走 1 个像素）。 */
    const val MIN_STEPS_3 = 4
    /** 台阶占挂件面积超过这个百分比 = 整片一起变（换镜头 / 换视频），看不准。 */
    const val SCENE_PCT = 12
    /** 稳定像素低于挂件面积这个百分比 = 看不准。 */
    const val MIN_OBSERVED_PCT = 12

    /** 单个视频的观看统计。每秒 [add] 一次。 */
    class Video(private val stallTicks: Int) {
        var moving = 0
            private set
        var static = 0
            private set
        var uncertain = 0
            private set
        var staticRun = 0
            private set
        val ticks: Int get() = moving + static + uncertain

        fun add(t: Tick) {
            when (t) {
                Tick.MOVING -> {
                    moving++
                    staticRun = 0
                }
                Tick.STATIC -> {
                    static++
                    staticRun++
                }
                Tick.UNCERTAIN -> uncertain++ // 看不准：不算涨也不打断“连续不动”
            }
        }

        /** 金币圈连续 [stallTicks] 秒不动：这个视频不给金币（广告、直播、图文），提前划走。 */
        val stalled: Boolean get() = staticRun >= stallTicks

        /** 有效观看秒数（看不准的按一半算）。 */
        val effective: Double get() = moving + uncertain * 0.5

        /** 这个视频金币在涨（至少 2 秒确认在动）。 */
        val earning: Boolean get() = moving >= 2
    }

    /**
     * 什么时候划走（v1.2：最多秒是硬上限，绝不超过）。返回 null = 继续看，非空 = 划走的原因。
     * - 看满随机目标秒数（在“最少~最多”之间）；
     * - 还没到最少秒：圈连续 [stallTicks] 秒不动（这个视频不给金币）就提前走；
     * - 过了最少秒：圈连续 [quietTicks] 秒不动就走（金币停了没必要再等到目标秒数）；
     * - 过了最少秒且检测到视频已经从头重播：走（重播多半不再给金币）。
     */
    fun leaveReason(elapsedSec: Int, minSec: Int, targetSec: Int, v: Video, looped: Boolean, stallTicks: Int = 6, quietTicks: Int = 3): String? = when {
        elapsedSec >= targetSec -> "看满 ${targetSec}s"
        v.staticRun >= stallTicks -> if (v.earning) "金币停了" else "金币不动"
        elapsedSec >= minSec && v.staticRun >= quietTicks -> "金币停了"
        elapsedSec >= minSec && looped -> "视频重播了"
        else -> null
    }

    /**
     * 看视频是否从头重播：记住刚开始的整屏缩略图；中途画面变得很不一样之后又回到几乎一模一样 = 重播。
     * 一直不怎么变的画面（静态图、口播）不会触发。
     */
    class LoopSpotter(private val channel: Int = 12, private val sameFrac: Double = 0.04, private val diffFrac: Double = 0.2) {
        private var ref: IntArray? = null
        private var diverged = false

        fun reset() {
            ref = null
            diverged = false
        }

        /** 每秒喂一次整屏缩略图；tick 从 0 开始。返回 true = 刚刚重播。 */
        fun add(tick: Int, thumb: IntArray): Boolean {
            val r = ref
            if (r == null) {
                if (tick >= 1) ref = thumb // 跳过上滑后第一帧（可能还在过渡动画）
                return false
            }
            val f = diff(r, thumb, channel).frac
            if (f > diffFrac) diverged = true
            return diverged && f < sameFrac
        }
    }

    /**
     * 挂件外观模板：模型确认过一次挂件位置后，记下挂件中心那块（图标，不透明、基本不变）的缩略图。
     * 下次开始刷视频时先本地比一下：对得上就说明已经在视频流里、挂件还在原处，不用再问模型。
     */
    object Template {
        /** 只比挂件中心半径 [CORE] 的圆（图标），外圈进度和半透明底色会变。 */
        private const val CORE = 0.6

        fun coreMask(side: Int): BooleanArray = ellipseMask(side, CORE)

        /** 对得上的像素比例（0~1）。 */
        fun similarity(saved: IntArray, cur: IntArray, side: Int = 32, tolerance: Int = 48): Double {
            val m = coreMask(side)
            var total = 0
            var ok = 0
            for (i in 0 until minOf(saved.size, cur.size, m.size)) {
                if (!m[i]) continue
                total++
                if (chan(saved[i], cur[i]) <= tolerance) ok++
            }
            return if (total == 0) 0.0 else ok.toDouble() / total
        }

        fun matches(saved: IntArray, cur: IntArray, side: Int = 32): Boolean = similarity(saved, cur, side) >= 0.72

        fun encode(px: IntArray): String = px.joinToString(",") { Integer.toHexString(it and 0xFFFFFF) }

        fun decode(s: String): IntArray? = runCatching {
            s.split(',').map { (0xFF shl 24) or it.toInt(16) }.toIntArray()
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /**
     * 一段刷视频的整体判断：连续 [stallVideos] 个视频金币都不动，或最近 [window] 个视频有效率低于 [minEfficiency]，
     * 就该问一次模型（可能有弹窗挡住、跑出了视频流、或者今天刷视频的金币到上限了）。
     */
    class Session(private val stallVideos: Int = 4, private val window: Int = 8, private val minEfficiency: Double = 0.15) {
        private val recent = ArrayDeque<Pair<Double, Int>>() // (有效秒, 总秒)
        var deadInRow = 0
            private set
        var videos = 0
            private set
        var earningVideos = 0
            private set
        var effectiveSec = 0.0
            private set

        fun add(v: Video) {
            videos++
            effectiveSec += v.effective
            when {
                v.earning -> {
                    earningVideos++
                    deadInRow = 0
                }
                // 大部分时间“看不准”（挂件半透明 + 画面剧烈变化）：不算死视频，也不清零
                v.static >= v.uncertain -> deadInRow++
            }
            recent.addLast(v.effective to v.ticks)
            while (recent.size > window) recent.removeFirst()
        }

        /** 非空 = 需要问模型，值是原因。 */
        fun needCheck(): String? {
            if (deadInRow >= stallVideos) return "连续 $deadInRow 个视频金币圈都不动"
            if (recent.size >= window) {
                val eff = recent.sumOf { it.first } / recent.sumOf { it.second }.coerceAtLeast(1)
                if (eff < minEfficiency) return "最近 $window 个视频有效观看只有 ${(eff * 100).toInt()}%"
            }
            return null
        }

        /** 问过模型、确认还在视频流后，重新开始计数。 */
        fun resetCheck() {
            deadInRow = 0
            recent.clear()
        }
    }

    /** 模型给的挂件框做个校验：太小就扩一点，太大（多半框错了）就拒绝。 */
    fun sanitizeWidget(x1: Int, y1: Int, x2: Int, y2: Int): Box? {
        var l = minOf(x1, x2).coerceIn(0, 1000)
        var r = maxOf(x1, x2).coerceIn(0, 1000)
        var t = minOf(y1, y2).coerceIn(0, 1000)
        var b = maxOf(y1, y2).coerceIn(0, 1000)
        if (r - l > 400 || b - t > 250) return null
        if (r - l < 40) {
            val c = (l + r) / 2
            l = (c - 20).coerceAtLeast(0)
            r = (c + 20).coerceAtMost(1000)
        }
        if (b - t < 20) {
            val c = (t + b) / 2
            t = (c - 10).coerceAtLeast(0)
            b = (c + 10).coerceAtMost(1000)
        }
        return Box(l, t, r, b)
    }

    /**
     * 刷视频每分钟金币（v1.2，用于“每分钟最少金币”）：两次读到的挂件上的金币数之差 / 中间经过的分钟。
     * 读不到、变少了（换了显示内容）、间隔太短都返回 null。
     */
    fun coinsPerMin(c0: Long?, t0: Long, c1: Long?, t1: Long, minGapMs: Long = 120_000): Double? {
        if (c0 == null || c1 == null || c1 < c0 || t1 - t0 < minGapMs) return null
        return (c1 - c0) / ((t1 - t0) / 60_000.0)
    }
}

/**
 * 单次奖励金币下限（v1.2）：看广告 / 开宝箱每次到账的金币低于用户设的下限，连续 [strikes] 次 → 今天不再做这一项。
 * 连续 2 次才停：防止一次读错，或“翻卡”这类分几段发的奖励第一段很少。
 */
class RewardFloor(
    private val minAd: Int,
    private val minBox: Int,
    private val strikes: Int = 2,
    /** v1.3.2：今天之前几次运行里已经记下的次数（[snapshot] 的格式；App 退出、冷却回来再遇到也接着算）。 */
    initial: Map<String, Int> = emptyMap(),
) {
    /** 每一项连续“到账金币低于下限”的次数；到账达到下限清零，金币数读不出来不算。 */
    private val lows = HashMap<String, Int>()

    /** v1.3.2：每一项连续“弹窗金币低于下限、放弃不看”的次数；这一项真的领到金币（达到下限或数目不明）就清零。 */
    private val skips = HashMap<String, Int>()

    init {
        for ((k, v) in initial) {
            if (v <= 0) continue
            if (k.startsWith(SKIP_PREFIX)) skips[k.removePrefix(SKIP_PREFIX)] = v else lows[k] = v
        }
    }

    /** 当前各项的次数（保存到今日状态用）：到账低于下限 = "ad"/"box"，放弃不看 = "skip:ad"/"skip:box"。 */
    fun snapshot(): Map<String, Int> =
        lows.filterValues { it > 0 } + skips.filterValues { it > 0 }.mapKeys { SKIP_PREFIX + it.key }

    fun floorOf(kind: String?): Int = when (kind) {
        KIND_AD -> minAd
        KIND_BOX -> minBox
        else -> 0
    }

    /** 连续“低于下限”的次数：到账低于下限 + 放弃不看 合起来算，到 [strikes] 就停这一项。 */
    private fun total(kind: String) = (lows[kind] ?: 0) + (skips[kind] ?: 0)

    /** 记一次到账。返回非空 = 这一项今天该停了（值是原因）。kind 不明时不判断。 */
    fun onReward(kind: String?, coins: Int?): String? {
        val floor = floorOf(kind)
        if (floor <= 0 || kind == null) return null
        if (coins == null || coins >= floor) {
            // 真的领到了（够下限，或数目不明）：放弃不看的次数清零；够下限时到账低的次数也清零
            skips[kind] = 0
            if (coins != null) lows[kind] = 0
            return null
        }
        lows[kind] = (lows[kind] ?: 0) + 1
        val n = total(kind)
        if (n < strikes) return null
        return "${nameOf(kind)}连续 $n 次低于设定的 $floor 金币（这次到账 $coins）"
    }

    /** v1.3.2：放弃不看的结果。 */
    sealed interface Decline {
        /** 没设下限 / 不知道是哪一项：不计数。 */
        data object Ignored : Decline
        /** 弹窗写的金币其实不低于下限（模型看错了）。 */
        data class NotLow(val floor: Int) : Decline
        /** 记下了，还没到停的程度。 */
        data class Counted(val n: Int, val floor: Int) : Decline
        /** 这一项今天该停了。 */
        data class Stop(val why: String) : Decline
    }

    /**
     * v1.3.2：AI 看到弹窗 / 按钮上写着这一次只给 [coins] 金币、低于下限，放弃不看。
     * 以前放弃不计数，AI 回到任务页又点同一个任务、又是低金币、又放弃……无休止循环。
     * 现在和“到账低于下限”合起来算：连续 [strikes] 次就今天停掉这一项。coins 读不出来（null）时按低于下限算。
     */
    fun onDecline(kind: String?, coins: Int?): Decline {
        val floor = floorOf(kind)
        if (floor <= 0 || kind == null) return Decline.Ignored
        if (coins != null && coins >= floor) return Decline.NotLow(floor)
        skips[kind] = (skips[kind] ?: 0) + 1
        val n = total(kind)
        if (n < strikes) return Decline.Counted(n, floor)
        val amount = coins?.let { "只给 $it 金币" } ?: "金币低于下限"
        return Decline.Stop("${nameOf(kind)}连续 $n 次低于下限 $floor 金币（这次弹窗$amount，AI 放弃不看）")
    }

    /** 连续低于下限的次数（到账 + 放弃不看）；1 = 还差一次就停。 */
    fun lowCount(kind: String): Int = total(kind)

    companion object {
        const val KIND_AD = "ad"
        const val KIND_BOX = "box"
        /** v1.3：任务清单里用户加的其他任务（没有金币下限，不会停掉看广告）。 */
        const val KIND_TASK = "task"
        private const val SKIP_PREFIX = "skip:"

        fun nameOf(kind: String): String = when (kind) {
            KIND_BOX -> "开宝箱"
            KIND_TASK -> "其他任务"
            else -> "看广告"
        }

        private val COINS = Regex("(\\d{1,7})\\s*(?:金币|币)")
        private val FLOOR_WORDS = Regex("下限|太少|太低|不值得|不够|低于")

        /**
         * v1.3.2 兜底：模型没填 skip_coins（自定义系统提示词、或不支持结构化输出的服务商），
         * 但理由里写着“低于下限 / 金币太少”并且点的是放弃 / 关闭 / 返回 → 也算放弃不看。
         * 返回 (项目, 金币数)；不像放弃返回 null。
         */
        fun inferDecline(observation: String, reason: String, kindHint: String?): Pair<String, Int?>? {
            if (!FLOOR_WORDS.containsMatchIn(reason)) return null
            val text = "$observation $reason"
            if (!text.contains("金币") && !text.contains("下限")) return null
            val kind = kindHint?.takeIf { it == KIND_AD || it == KIND_BOX } ?: if (text.contains("宝箱")) KIND_BOX else KIND_AD
            val coins = COINS.findAll(text).mapNotNull { it.groupValues[1].toIntOrNull() }.filter { it in 1..1_000_000 }.minOrNull()
            return kind to coins
        }
    }
}

/**
 * 广告要求打开 / 下载 / 体验第三方 App 才继续计时或给奖励（v1.2）。
 * 只和“倒计时停住”一起用：单看文字容易误判（任务列表里本来就有“下载xx领金币”之类的任务）。
 */
object ThirdParty {
    private val PATTERNS = listOf(
        Regex("(打开|启动|进入).{0,8}(App|APP|app|应用|客户端)"),
        Regex("(下载|安装).{0,8}(App|APP|app|应用|客户端|后|领|可)"),
        Regex("体验.{0,6}\\d+\\s*(秒|s|S|分钟)"),
        Regex("去体验|立即体验|立即试玩|去试玩|试玩\\d|浏览应用|打开看看|去打开"),
    )

    /** 返回命中的文字；没有返回 null。 */
    fun hit(texts: List<String>): String? = texts.firstOrNull { t -> t.length <= 60 && PATTERNS.any { it.containsMatchIn(t) } }

    /** 一律不点的按钮文字（叠加在用户的禁点词之上）。 */
    val DENY = listOf("去体验", "立即体验", "立即试玩", "去试玩", "打开应用", "立即打开", "去打开", "下载应用", "安装应用", "去下载")
}
