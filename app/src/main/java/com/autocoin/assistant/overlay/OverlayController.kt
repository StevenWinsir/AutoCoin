package com.autocoin.assistant.overlay

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.autocoin.assistant.service.AutoAccessibilityService
import com.autocoin.assistant.service.RunState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * 悬浮控制条：使用无障碍悬浮层窗口类型，不需要“悬浮窗”权限。
 * 按钮：采（采样当前画面）、▶/■（开始 AI 轮转 / 停止当前任务）。悬浮层可见期间屏幕保持常亮。
 * 暂停时：▶ = 继续，采 变成 ■ = 停止。
 */
class OverlayController(private val svc: AutoAccessibilityService) {
    private val wm: WindowManager = svc.getSystemService(WindowManager::class.java)
    private var root: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var stateJob: Job? = null

    val isShown: Boolean get() = root != null

    private fun dp(v: Int): Int = (v * svc.resources.displayMetrics.density).roundToInt()

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        if (root != null) return
        val layout = LinearLayout(svc).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0xCC202124.toInt())
            }
        }
        val handle = TextView(svc).apply {
            text = "⠿"
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
        }
        val probeBtn = roundButton("采", 0xFF1E88E5.toInt()) { onProbe() }
        val runBtn = roundButton("▶", 0xFF43A047.toInt()) { onRun() }
        val status = TextView(svc).apply {
            textSize = 9f
            setTextColor(0xFFE0E0E0.toInt())
            gravity = Gravity.CENTER
            maxWidth = dp(56)
            maxLines = 3
        }
        layout.addView(handle)
        layout.addView(probeBtn)
        layout.addView(runBtn)
        layout.addView(status)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = (svc.displaySize().second * 0.4).roundToInt()
        }
        handle.setOnTouchListener(DragListener(lp))
        wm.addView(layout, lp)
        root = layout
        params = lp

        stateJob = svc.scope.launch {
            combine(RunState.status, RunState.task, RunState.paused) { s, t, p -> Triple(s, t, p) }.collect { (s, t, p) ->
                status.text = s.take(30)
                val running = t != null && p == null
                runBtn.text = if (running) "■" else "▶"
                (runBtn.background as? GradientDrawable)?.setColor(if (running) 0xFFE53935.toInt() else 0xFF43A047.toInt())
                probeBtn.text = if (p != null) "■" else "采"
                (probeBtn.background as? GradientDrawable)?.setColor(if (p != null) 0xFFE53935.toInt() else 0xFF1E88E5.toInt())
            }
        }
    }

    fun hide() {
        stateJob?.cancel()
        stateJob = null
        root?.let { runCatching { wm.removeView(it) } }
        root = null
        params = null
    }

    /** 屏幕像素 (x, y) 是否落在悬浮条上（含 4dp 余量）。需在主线程调用。 */
    fun covers(x: Int, y: Int): Boolean {
        val v = root ?: return false
        if (v.visibility != View.VISIBLE) return false
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        val m = dp(4)
        return x >= loc[0] - m && x < loc[0] + v.width + m && y >= loc[1] - m && y < loc[1] + v.height + m
    }

    /** 执行 block 期间隐藏悬浮条（截图、或手势落在悬浮条上时使用）。 */
    suspend fun <T> whileHidden(enabled: Boolean = true, block: suspend () -> T): T {
        val v = root
        if (!enabled || v == null) return block()
        withContext(Dispatchers.Main) { v.visibility = View.INVISIBLE }
        delay(150)
        try {
            return block()
        } finally {
            withContext(NonCancellable + Dispatchers.Main) { v.visibility = View.VISIBLE }
        }
    }

    private fun onProbe() {
        if (RunState.paused.value != null) {
            svc.stopTask("手动停止")
            return
        }
        if (svc.isBusy) {
            svc.toast("任务运行中，先点 ■ 停止")
            return
        }
        svc.runTask("采样") {
            val r = svc.probe("overlay")
            svc.toast("已采样：${r.marksCount} 个编号" + (if (r.black) "，黑屏！" else "") + (if (!r.screenshotOk) "，截图失败" else ""))
        }
    }

    private fun onRun() {
        if (RunState.paused.value != null) {
            svc.resumeTask()
            return
        }
        if (svc.isBusy) {
            svc.stopTask("手动停止")
            return
        }
        svc.startAgent()
    }

    private fun roundButton(label: String, color: Int, onClick: () -> Unit): TextView =
        TextView(svc).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
            }
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { topMargin = dp(6) }
            setOnClickListener { onClick() }
        }

    private inner class DragListener(private val lp: WindowManager.LayoutParams) : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startX = lp.x
                    startY = lp.y
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = startX + (e.rawX - downX).roundToInt()
                    lp.y = startY + (e.rawY - downY).roundToInt()
                    root?.let { runCatching { wm.updateViewLayout(it, lp) } }
                }
            }
            return true
        }
    }
}
