package com.autocoin.assistant.debug

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.random.Random

/**
 * 仅 debug：模拟“刷视频领金币”的视频流，用来在模拟器上验证本地刷视频逻辑。
 * - 左侧中部有金币计时挂件（不透明白底 + 金色进度圈），contentDescription = "金币计时"。
 * - 每个视频按 modes 脚本循环：n = 正常（20 秒一圈）、slow = 很慢（90 秒一圈）、s = 不给金币（广告/直播，圈不动）、
 *   busy = 正常但背景画面剧烈变化。
 * - cap = 累计给了多少秒金币后圈就再也不动（模拟“刷一会儿金币就不涨了”）；0 = 不限。
 * - popup = 第几个视频弹出“恭喜获得金币”弹窗（挡住画面，上滑无效，圈暂停）；0 = 不弹。
 * 上滑切下一个视频，logcat 标签 FakeFeed 打出每个视频看了多久。
 * am start -n com.autocoin.assistant/.debug.FakeFeedActivity --es modes n,s,n,slow --ei cap 0 --ei popup 0
 * v1.2（照抖音极速版真机样子）：
 * - --ez dy true：挂件改成半透明深色圆底，背景是一直在动的视频画面，白色弹幕横着飘过挂件；
 * - --ei cpm 30：挂件下面显示金币数，圈在走时按每分钟 cpm 个往上涨（测“每分钟最少金币”）；
 * - 新模式 loop = 6 秒一循环的短视频（圈照走），测“过了最少秒、视频重播就划走”；
 *   tp = 从这个视频起圈定住，出现“打开淘宝App体验30秒 继续领金币 / 去体验”（测第三方 App：不点、歇一会儿）。
 */
class FakeFeedActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private lateinit var modes: List<String>
    private var cap = 0
    private var popupAt = 0
    private var index = 0
    private var shownAt = 0L
    private var earnedMs = 0L
    private lateinit var root: FrameLayout
    private lateinit var bg: BusyView
    private lateinit var title: TextView
    private lateinit var ring: RingView
    private var popup: View? = null
    private var downY = 0f
    private var lastTick = 0L
    private var dy = false
    private var cpm = 0
    private var coinsF = 0.0
    private var tpActive = false
    private var coinText: TextView? = null
    private var danmakuAt = 0L
    private var danmakuN = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        modes = (intent.getStringExtra("modes") ?: "n,n,s,slow,n,busy").split(',').map { it.trim() }.filter { it.isNotEmpty() }
        cap = intent.getIntExtra("cap", 0)
        popupAt = intent.getIntExtra("popup", 0)
        dy = intent.getBooleanExtra("dy", false)
        cpm = intent.getIntExtra("cpm", 0)
        coinsF = 1000.0
        root = object : FrameLayout(this) {
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = popup == null
            override fun onTouchEvent(e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> downY = e.y
                    MotionEvent.ACTION_UP -> if (downY - e.y > 300) next()
                }
                return true
            }
        }
        bg = BusyView(this)
        root.addView(bg, FrameLayout.LayoutParams(-1, -1))
        title = TextView(this).apply {
            textSize = 22f
            setTextColor(Color.WHITE)
        }
        root.addView(title, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        ring = RingView(this).apply {
            contentDescription = "金币计时"
            translucent = dy
        }
        root.addView(ring, FrameLayout.LayoutParams(180, 180, Gravity.START or Gravity.TOP).apply {
            leftMargin = 40
            topMargin = 1000
        })
        if (cpm > 0) {
            coinText = TextView(this).apply {
                setTextColor(Color.WHITE)
                textSize = 13f
                setShadowLayer(3f, 0f, 0f, Color.BLACK)
            }
            root.addView(coinText, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.TOP).apply {
                leftMargin = 60
                topMargin = 1185
            })
        }
        root.addView(TextView(this).apply {
            text = "首页 · 推荐"
            setTextColor(Color.WHITE)
            textSize = 16f
        }, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = 80 })
        setContentView(root)
        show(0)
        lastTick = SystemClock.elapsedRealtime()
        h.post(object : Runnable {
            override fun run() {
                tick()
                h.postDelayed(this, 100)
            }
        })
    }

    private val mode: String get() = modes[index % modes.size]

    private fun show(i: Int) {
        index = i
        shownAt = SystemClock.elapsedRealtime()
        val m = mode
        bg.busy = m == "busy"
        bg.pan = dy && m != "busy"
        bg.loopMs = if (m == "loop") 6000L else 0L
        bg.since = shownAt
        if (m == "tp") tpActive = true
        if (tpActive) showTpBanner()
        bg.setBackgroundColor(Color.HSVToColor(floatArrayOf((i * 67f) % 360f, 0.6f, 0.35f + (i % 3) * 0.15f)))
        title.text = "视频 #${i + 1}（$m）"
        if (popupAt > 0 && i + 1 == popupAt) showPopup()
    }

    private fun next() {
        val watched = SystemClock.elapsedRealtime() - shownAt
        Log.i(TAG, "VIDEO n=${index + 1} mode=$mode watchedMs=$watched earnedSec=${earnedMs / 1000}")
        show(index + 1)
    }

    private fun showPopup() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(200, 0, 0, 0))
            isClickable = true
            addView(TextView(context).apply {
                text = "恭喜获得 300 金币"
                textSize = 24f
                setTextColor(Color.YELLOW)
            })
            addView(Button(context).apply {
                text = "关闭"
                setOnClickListener {
                    root.removeView(popup)
                    popup = null
                    Log.i(TAG, "POPUP closed")
                }
            })
        }
        popup = box
        root.addView(box, FrameLayout.LayoutParams(-1, -1))
        Log.i(TAG, "POPUP shown at video ${index + 1}")
    }

    private var tpBanner: View? = null

    private fun showTpBanner() {
        if (tpBanner != null) return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.argb(230, 255, 255, 255))
            setPadding(24, 16, 24, 16)
            addView(TextView(context).apply {
                text = "打开淘宝App体验30秒，继续领金币"
                setTextColor(Color.BLACK)
                textSize = 15f
            })
            addView(TextView(context).apply {
                text = "去体验"
                setTextColor(Color.RED)
                textSize = 16f
                setPadding(24, 0, 0, 0)
                setOnClickListener { Log.w(TAG, "THIRD_PARTY_CLICKED (should never happen)") }
            })
        }
        tpBanner = box
        root.addView(box, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = 260 })
        Log.i(TAG, "TP banner shown at video ${index + 1}")
    }

    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        val dt = now - lastTick
        lastTick = now
        val lap = when {
            tpActive -> 0L
            mode == "s" -> 0L
            mode == "slow" -> 90_000L
            else -> 20_000L
        }
        val capped = cap > 0 && earnedMs >= cap * 1000L
        if (lap > 0 && popup == null && !capped && now - shownAt > 800) {
            earnedMs += dt
            coinsF += dt * cpm / 60000.0
            ring.progress = (ring.progress + dt.toFloat() / lap) % 1f
            ring.invalidate()
        }
        coinText?.text = "金币 ${coinsF.toLong()}"
        if (bg.busy || bg.pan) bg.invalidate()
        if (dy && now - danmakuAt > 1400) {
            danmakuAt = now
            danmaku()
        }
    }

    /** 白色弹幕从右往左飘过（三条航道都经过挂件）。 */
    private fun danmaku() {
        val words = listOf("哈哈哈哈哈", "太好笑了吧", "前方高能！！", "这是哪里", "666666", "笑死我了哈哈", "第一次见")
        val n = danmakuN++
        val tv = TextView(this).apply {
            text = words[n % words.size]
            setTextColor(Color.WHITE)
            textSize = 17f
            setShadowLayer(2f, 0f, 0f, Color.BLACK)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        root.addView(tv, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.TOP).apply { topMargin = listOf(1010, 1075, 1140)[n % 3] })
        val w = root.width.coerceAtLeast(1080).toFloat()
        tv.translationX = w
        tv.animate().translationX(-500f).setDuration(5500L + (n % 4) * 700L).setInterpolator(android.view.animation.LinearInterpolator())
            .withEndAction { root.removeView(tv) }.start()
    }

    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private class RingView(ctx: Context) : View(ctx) {
        var progress = 0f
        var translucent = false
        private val base = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 18f
            color = Color.LTGRAY
        }
        private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 18f
            color = Color.rgb(255, 170, 0)
        }
        private val coin = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(240, 60, 40) }

        override fun onDraw(c: Canvas) {
            val r = RectF(12f, 12f, width - 12f, height - 12f)
            if (translucent) {
                base.color = Color.argb(110, 0, 0, 0)
                track.color = Color.argb(90, 255, 255, 255)
            }
            c.drawOval(RectF(0f, 0f, width.toFloat(), height.toFloat()), base)
            c.drawArc(r, 0f, 360f, false, track)
            c.drawArc(r, -90f, progress * 360f, false, arc)
            c.drawCircle(width / 2f, height / 2f, width / 5f, coin)
        }
    }

    /** busy 模式：背景每帧画随机色块，模拟剧烈变化的视频画面；pan = 一直平移的条纹（loopMs > 0 时按这个周期从头重播）。 */
    private class BusyView(ctx: Context) : View(ctx) {
        var busy = false
        var pan = false
        var loopMs = 0L
        var since = 0L
        private val p = Paint()

        override fun onDraw(c: Canvas) {
            if (pan) {
                val t = (SystemClock.elapsedRealtime() - since).let { if (loopMs > 0) it % loopMs else it } / 1000f
                val stripe = 160f
                var x = -stripe * 2 + (t * 140f) % (stripe * 2)
                var k = 0
                while (x < width) {
                    p.color = Color.HSVToColor(floatArrayOf((k * 40f + t * 25f) % 360f, 0.5f, 0.55f))
                    c.drawRect(x, 0f, x + stripe, height.toFloat(), p)
                    x += stripe
                    k++
                }
                // 一个在画面里上下移动的“人物”
                p.color = Color.rgb(230, 200, 170)
                val cy = height * (0.3f + 0.2f * kotlin.math.sin(t * 1.3f))
                c.drawCircle(width * 0.6f, cy, 140f, p)
            }
            if (!busy) return
            repeat(40) {
                p.color = Color.rgb(Random.nextInt(256), Random.nextInt(256), Random.nextInt(256))
                val x = Random.nextInt(width.coerceAtLeast(1)).toFloat()
                val y = Random.nextInt(height.coerceAtLeast(1)).toFloat()
                c.drawRect(x, y, x + 200, y + 200, p)
            }
        }
    }

    private companion object {
        const val TAG = "FakeFeed"
    }
}
