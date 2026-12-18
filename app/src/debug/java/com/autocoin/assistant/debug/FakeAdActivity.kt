package com.autocoin.assistant.debug

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView

/**
 * 仅 debug：模拟激励视频广告页，用来在模拟器上量“等待精度”。
 * 先显示“加载中…”load 秒，再显示“N秒后可领取4000金币 ×”（文字照 R2 喜番真机日志），
 * 结束后变“已成功领取4000金币”；点 × 时在 logcat 打出“领取成功之后多久点的关闭”。
 * am start -n com.autocoin.assistant/.debug.FakeAdActivity --ei load 3 --ei sec 20
 * v1.2：--ei coins 18（领取的金币数，测金币下限）--ez again true（关闭后出现“再看一个”，点了重新开始一条广告）
 *       --ei freeze 12（剩 12 秒时倒计时定住，并出现“打开淘宝App体验30秒 继续领取金币 / 去体验”，测第三方 App 退出）
 */
class FakeAdActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private lateinit var pill: TextView
    private var doneAt = 0L
    private lateinit var root: FrameLayout
    private var banner: android.view.View? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val load = intent.getIntExtra("load", 3)
        val sec = intent.getIntExtra("sec", 20)
        val coins = intent.getIntExtra("coins", 4000)
        val freeze = intent.getIntExtra("freeze", 0)
        val again = intent.getBooleanExtra("again", false)
        var round = 0
        root = FrameLayout(this).apply { setBackgroundColor(Color.rgb(30, 30, 40)) }
        pill = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(160, 0, 0, 0))
            setPadding(24, 12, 24, 12)
            text = "加载中…"
        }
        val close = TextView(this).apply {
            text = "×"
            textSize = 22f
            setTextColor(Color.WHITE)
            setPadding(24, 4, 24, 4)
            setOnClickListener {
                val gap = if (doneAt > 0) SystemClock.elapsedRealtime() - doneAt else -1
                Log.i(TAG, "CLOSE tapped, ms_after_done=$gap round=$round")
                pill.text = "广告页已关闭"
                if (again) againBtn.visibility = android.view.View.VISIBLE
            }
        }
        root.addView(pill, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { topMargin = 160; leftMargin = 40 })
        root.addView(close, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { topMargin = 150; rightMargin = 40 })
        root.addView(TextView(this).apply {
            text = "（模拟广告视频）"
            setTextColor(Color.LTGRAY)
            textSize = 20f
        }, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        setContentView(root)
        var start = SystemClock.elapsedRealtime() + load * 1000L
        Log.i(TAG, "START load=$load sec=$sec coins=$coins freeze=$freeze again=$again")
        fun tick() {
            val now = SystemClock.elapsedRealtime()
            if (now < start) {
                h.postDelayed({ tick() }, 200)
                return
            }
            val left = sec - ((now - start) / 1000).toInt()
            if (freeze > 0 && left <= freeze) {
                // 倒计时定住，要求去体验第三方 App（不点它就一直不走）
                pill.text = "${freeze}秒后可领取${coins}金币"
                if (banner == null) showBanner()
                h.postDelayed({ tick() }, 200)
                return
            }
            if (left > 0) {
                pill.text = "${left}秒后可领取${coins}金币"
                h.postDelayed({ tick() }, 200)
            } else {
                doneAt = now
                pill.text = "已成功领取${coins}金币"
                Log.i(TAG, "DONE round=$round")
            }
        }
        againBtn = TextView(this).apply {
            text = "再看一个"
            textSize = 20f
            setTextColor(Color.YELLOW)
            setPadding(30, 16, 30, 16)
            visibility = android.view.View.GONE
            setOnClickListener {
                round++
                Log.i(TAG, "AGAIN round=$round")
                visibility = android.view.View.GONE
                doneAt = 0
                start = SystemClock.elapsedRealtime() + load * 1000L
                pill.text = "加载中…"
                tick()
            }
        }
        root.addView(againBtn, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = 300 })
        tick()
    }

    private lateinit var againBtn: TextView

    private fun showBanner() {
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setBackgroundColor(Color.argb(220, 255, 255, 255))
            setPadding(24, 16, 24, 16)
            addView(TextView(context).apply {
                text = "打开淘宝App体验30秒，继续领取金币"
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
        banner = box
        root.addView(box, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = 520 })
        Log.i(TAG, "FROZEN banner shown")
    }

    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private companion object {
        const val TAG = "FakeAd"
    }
}
