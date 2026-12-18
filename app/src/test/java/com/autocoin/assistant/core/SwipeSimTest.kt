package com.autocoin.assistant.core

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * v1.2：用“仿真挂件”验证台阶检测。按 v1.1 真机截图的样子画：
 * 半透明深色圆底 + 外圈进度条（底圈半透明、进度不透明）+ 中间不透明红包图标；
 * 背后是视频（静止 / 平移 / 剧烈变化 / 隔几秒换镜头），上面还有白色弹幕横着飘过。
 * 每秒截一帧，面积平均缩到 32×32 喂给 [SwipeMath.StepWatcher]。
 */
private const val W = 160

class SwipeSimTest {

    private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
    private fun blend(c: Int, r: Int, g: Int, b: Int, a: Double): Int = rgb(
        (((c shr 16) and 0xFF) * (1 - a) + r * a).toInt(),
        (((c shr 8) and 0xFF) * (1 - a) + g * a).toInt(),
        ((c and 0xFF) * (1 - a) + b * a).toInt(),
    )

    enum class Bg { STATIC, PAN, BUSY, CUTS }

    /** 一条弹幕：随机字形（6×6 笔画格，每格 4 像素），从右往左飘。 */
    private class Danmaku(seed: Int, val lane: Int, val speed: Double, val start: Double) {
        val glyphs = Array(8) { g -> BooleanArray(36) { Random(seed * 100 + g * 7 + it).nextDouble() < 0.42 } }
        fun covers(x: Int, y: Int, t: Double): Boolean {
            val left = W + 40 - (t - start) * speed
            val dx = x - left
            val dy = y - lane
            if (dy < 0 || dy >= 24 || dx < 0 || dx >= 8 * 24) return false
            val g = (dx / 24).toInt()
            val cx = ((dx % 24) / 4).toInt()
            val cy = dy / 4
            return glyphs[g][cy * 6 + cx]
        }
    }

    private fun frame(t: Double, bg: Bg, progress: Double, danmaku: List<Danmaku>, video: Int): IntArray {
        val out = IntArray(W * W)
        val rnd = Random((t * 10).toInt() * 31 + video)
        val blocks = if (bg == Bg.BUSY) List(30) { Triple(rnd.nextInt(W), rnd.nextInt(W), rgb(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256))) } else emptyList()
        val shot = if (bg == Bg.CUTS) (t / 4).toInt() else 0
        for (y in 0 until W) for (x in 0 until W) {
            // 背后的视频
            var c = when (bg) {
                Bg.STATIC -> rgb(60 + video * 37 % 120 + x / 4, 90 + y / 3, 120)
                Bg.PAN -> {
                    val v = (127 + 120 * sin((x + 25 * t) / 11.0) * sin((y - 8 * t) / 17.0)).toInt()
                    rgb(v, (v + 60) % 256, 200 - v / 2)
                }
                Bg.BUSY -> rgb(40, 40, 40)
                Bg.CUTS -> rgb((shot * 83 + x) % 256, (shot * 47 + y) % 256, (shot * 151) % 256)
            }
            if (bg == Bg.BUSY) for ((bx, by, bc) in blocks) if (x in bx until bx + 40 && y in by until by + 40) c = bc
            // 挂件
            val dx = x - 80.0
            val dy = y - 80.0
            val r = sqrt(dx * dx + dy * dy)
            if (r <= 76) c = blend(c, 0, 0, 0, 0.5)
            if (r in 63.0..71.0) {
                val ang = (atan2(dx, -dy) + 2 * PI) % (2 * PI) / (2 * PI)
                c = if (ang <= progress) rgb(255, 190, 40) else blend(c, 255, 255, 255, 0.35)
            }
            if (r <= 30) c = if (kotlin.math.abs(dx) < 9 && kotlin.math.abs(dy) < 9) rgb(250, 210, 60) else rgb(230, 50, 40)
            // 弹幕（画在最上面，最坏情况）
            if (danmaku.any { it.covers(x, y, t) }) c = rgb(250, 250, 250)
            out[y * W + x] = c
        }
        return SwipeMath.boxDownscale(out, W, W, 32)
    }

    private data class Stats(val moving: Int, val static: Int, val uncertain: Int) {
        val total get() = moving + static + uncertain
        fun movingFrac() = moving.toDouble() / total
    }

    /** lapSec = 0 表示圈不动。 */
    private fun simulate(bg: Bg, lapSec: Double, withDanmaku: Boolean, seconds: Int = 70, seed: Int = 1): Stats {
        val dm = if (!withDanmaku) emptyList() else List(14) { i -> Danmaku(seed * 50 + i, lane = listOf(4, 30, 56, 96)[i % 4], speed = 110.0 + (i * 37) % 90, start = i * 4.5) }
        val w = SwipeMath.StepWatcher()
        var m = 0
        var s = 0
        var u = 0
        for (k in 0 until seconds) {
            val t = k + 0.13 * (k % 3)
            val p = if (lapSec <= 0) 0.37 else (t % lapSec) / lapSec
            val tick = w.tick(frame(t, bg, p, dm, seed))
            if (k < 7) continue
            when (tick) {
                SwipeMath.Tick.MOVING -> m++
                SwipeMath.Tick.STATIC -> s++
                SwipeMath.Tick.UNCERTAIN -> u++
            }
        }
        return Stats(m, s, u).also { println("bg=$bg lap=$lapSec danmaku=$withDanmaku -> $it moving=${"%.2f".format(it.movingFrac())}") }
    }

    @Test
    fun runningRingIsMovingEvenWithDanmakuAndMovingVideo() {
        for (bg in Bg.values()) {
            for (lap in listOf(20.0, 45.0, 90.0)) {
                for (dm in listOf(false, true)) {
                    val st = simulate(bg, lap, dm)
                    // 每 4 秒硬切一次静止镜头（最坏情况）：换镜头那几秒看不准，在走的比例低一些，但不会判成“不动”
                    val want = if (bg == Bg.CUTS) 0.3 else if (lap >= 90) 0.6 else 0.75
                    assertTrue("bg=$bg lap=$lap dm=$dm $st", st.movingFrac() >= want)
                    if (bg == Bg.CUTS) assertTrue("cuts: static should be rare $st", st.static.toDouble() / st.total <= 0.25)
                }
            }
        }
    }

    @Test
    fun stoppedRingIsNotMovingDespiteDanmakuAndVideo() {
        for (bg in Bg.values()) {
            for (dm in listOf(false, true)) {
                for (seed in 1..3) {
                    val st = simulate(bg, 0.0, dm, seed = seed)
                    // 纯随机噪声背景偶尔有孤立的一帧误判（不影响“连续不动”很快再攒起来）
                    assertTrue("bg=$bg dm=$dm seed=$seed $st", st.movingFrac() <= when (bg) { Bg.BUSY -> 0.08; Bg.CUTS -> 0.1; else -> 0.05 })
                }
            }
        }
    }

    @Test
    fun stoppedRingStallsWithinAboutTenSeconds() {
        // 圈先走 20 秒再停（金币到账后不再给 / 需要做别的才继续）：停了以后应在 ~10 秒内判“连续 6 秒不动”
        for (bg in listOf(Bg.STATIC, Bg.PAN, Bg.CUTS)) {
            val dm = List(14) { i -> Danmaku(70 + i, lane = listOf(4, 30, 56, 96)[i % 4], speed = 120.0 + i * 5, start = i * 4.5) }
            val w = SwipeMath.StepWatcher()
            var stoppedVideo: SwipeMath.Video? = null
            var stallAt = -1
            for (k in 0 until 60) {
                val t = k.toDouble()
                val p = if (t < 20) t / 30 else 20.0 / 30
                val tick = w.tick(frame(t, bg, p, dm, 3))
                if (k == 20) stoppedVideo = SwipeMath.Video(6)
                stoppedVideo?.add(tick)
                if (stoppedVideo?.stalled == true) {
                    stallAt = k
                    break
                }
            }
            println("bg=$bg stall detected at t=$stallAt")
            assertTrue("bg=$bg stallAt=$stallAt", stallAt in 20..if (bg == Bg.CUTS) 46 else 34)
        }
    }

    @Test
    fun loopSpotterFindsReplay() {
        // 8 秒一循环的视频：第 8 秒回到开头
        fun thumb(t: Int) = IntArray(256) { i -> rgb((i * 7 + (t % 8) * 40) % 256, (i * 3) % 256, ((t % 8) * 30) % 256) }
        val l = SwipeMath.LoopSpotter()
        val hits = (0 until 20).filter { l.add(it, thumb(it)) }
        assertTrue("$hits", hits.isNotEmpty() && hits.first() in 8..10)
        // 几乎不变的画面（口播 / 静态图）不算重播
        val still = SwipeMath.LoopSpotter()
        assertTrue((0 until 20).none { still.add(it, thumb(0)) })
    }
}
