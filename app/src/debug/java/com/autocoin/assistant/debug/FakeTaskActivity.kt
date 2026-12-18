package com.autocoin.assistant.debug

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 仅 debug（v1.3.2）：模拟赚钱任务页 + 低金币弹窗，测“弹窗金币低于下限、AI 放弃不看”不再无休止循环。
 * 任务行「看广告赚金币 去观看」→ 点了弹出“看一个视频额外获得 N 金币”，按钮「去观看」「放弃」；放弃回到任务页，可以无限重复。
 * am start -n com.autocoin.assistant/.debug.FakeTaskActivity --ei coins 18
 * logcat 标签 AutoCoinFake：OPEN n（第几次打开弹窗）/ GIVEUP n / WATCH n。
 */
class FakeTaskActivity : Activity() {
    private var opens = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val coins = intent.getIntExtra("coins", 18)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.rgb(250, 245, 235)) }
        fun label(t: String, size: Float, color: Int = Color.BLACK) = TextView(this).apply {
            text = t
            textSize = size
            setTextColor(color)
            setPadding(24, 16, 24, 16)
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 160, 40, 40)
            addView(label("赚钱任务", 24f))
            addView(label("金币余额 12345", 16f, Color.DKGRAY))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 40, 0, 40)
        }
        row.addView(label("看广告赚金币", 18f), LinearLayout.LayoutParams(0, -2, 1f))
        val go = label("去观看", 18f, Color.WHITE).apply { setBackgroundColor(Color.rgb(230, 60, 60)) }
        row.addView(go)
        page.addView(row)
        root.addView(page, FrameLayout.LayoutParams(-1, -1))

        val dialog = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.WHITE)
            setPadding(40, 40, 40, 40)
            visibility = View.GONE
        }
        dialog.addView(label("看一个视频额外获得${coins}金币", 20f))
        val watch = label("去观看", 18f, Color.WHITE).apply { setBackgroundColor(Color.rgb(255, 120, 0)) }
        val giveUp = label("放弃", 18f, Color.GRAY)
        dialog.addView(watch)
        dialog.addView(giveUp)
        val dim = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            visibility = View.GONE
            addView(dialog, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        }
        root.addView(dim, FrameLayout.LayoutParams(-1, -1))

        go.setOnClickListener {
            opens++
            Log.i(TAG, "OPEN $opens")
            dim.visibility = View.VISIBLE
            dialog.visibility = View.VISIBLE
        }
        giveUp.setOnClickListener {
            Log.i(TAG, "GIVEUP $opens")
            dim.visibility = View.GONE
        }
        watch.setOnClickListener {
            Log.i(TAG, "WATCH $opens")
            dim.visibility = View.GONE
        }
        setContentView(root)
    }

    companion object {
        private const val TAG = "AutoCoinFake"
    }
}
