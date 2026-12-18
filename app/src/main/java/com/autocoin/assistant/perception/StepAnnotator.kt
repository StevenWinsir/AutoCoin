package com.autocoin.assistant.perception

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import com.autocoin.assistant.core.AgentAction
import kotlin.math.max

/** 在日志截图上画出本步动作：点击画红圈 + 十字，滑动画箭头，其他动作在顶部写字。只用于日志，不发给模型。 */
object StepAnnotator {
    fun annotate(base: Bitmap, a: AgentAction?, obs: Observation, step: Int, note: String? = null): Bitmap {
        val out = base.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(out)
        val unit = max(out.width, out.height) / 1280f
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f * unit
            color = Color.RED
        }
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 30f * unit
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(4f * unit, 0f, 0f, Color.BLACK)
        }

        fun point(nx: Int, ny: Int) = (nx / 1000f * out.width) to (ny / 1000f * out.height)

        val target: Pair<Float, Float>? = when (a?.action) {
            AgentAction.TAP_XY, AgentAction.LONG_PRESS -> point(a.x ?: 0, a.y ?: 0)
            AgentAction.TAP_MARK -> obs.marks.firstOrNull { it.id == a.mark }?.let { m ->
                (m.centerX * obs.scale) to (m.centerY * obs.scale)
            }
            else -> null
        }
        target?.let { (x, y) ->
            c.drawCircle(x, y, 26f * unit, ring)
            c.drawLine(x - 40f * unit, y, x + 40f * unit, y, ring)
            c.drawLine(x, y - 40f * unit, x, y + 40f * unit, ring)
        }
        if (a?.action == AgentAction.SWIPE) {
            val d = (a.distance ?: 0.5).toFloat()
            val (cx, cy) = out.width / 2f to out.height * 0.55f
            val (dx, dy) = when (a.direction) {
                "down" -> 0f to d * out.height / 2
                "left" -> -d * out.width / 2 to 0f
                "right" -> d * out.width / 2 to 0f
                else -> 0f to -d * out.height / 2
            }
            c.drawLine(cx, cy, cx + dx, cy + dy, ring)
            c.drawCircle(cx + dx, cy + dy, 10f * unit, ring)
        }
        val label = ("#$step " + (a?.brief() ?: "") + (note?.let { " $it" } ?: "")).take(40)
        val bg = Paint().apply { color = 0xB0000000.toInt() }
        val baseY = out.height - 24f * unit
        c.drawRect(0f, baseY - 36f * unit, text.measureText(label) + 24f * unit, baseY + 12f * unit, bg)
        c.drawText(label, 12f * unit, baseY, text)
        return out
    }
}
