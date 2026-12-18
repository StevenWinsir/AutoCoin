package com.autocoin.assistant.perception

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import com.autocoin.assistant.model.MarkInfo
import kotlin.math.max

/** 在缩略截图上画彩色编号框（Set-of-Marks）。 */
object MarkRenderer {
    private val COLORS = intArrayOf(
        0xFFE53935.toInt(), 0xFF1E88E5.toInt(), 0xFF43A047.toInt(), 0xFFFB8C00.toInt(),
        0xFF8E24AA.toInt(), 0xFF00ACC1.toInt(), 0xFFD81B60.toInt(), 0xFF6D4C41.toInt(),
    )

    fun render(base: Bitmap, marks: List<MarkInfo>, scale: Float): Bitmap {
        val out = base.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val unit = max(out.width, out.height) / 1280f
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(2f, 3f * unit)
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = max(14f, 24f * unit)
            typeface = Typeface.DEFAULT_BOLD
        }
        val pad = 3f * unit
        val fm = text.fontMetrics
        val textH = fm.descent - fm.ascent

        for (m in marks) {
            val color = COLORS[(m.id - 1) % COLORS.size]
            val r = RectF(m.left * scale, m.top * scale, m.right * scale, m.bottom * scale)
            stroke.color = color
            canvas.drawRect(r, stroke)

            val label = m.id.toString()
            val w = text.measureText(label) + pad * 2
            val h = textH + pad * 2
            // 标签优先放在框外左上角，贴顶时放进框内
            val top = if (r.top - h >= 0f) r.top - h else r.top
            val left = r.left.coerceIn(0f, max(0f, out.width - w))
            fill.color = (color and 0x00FFFFFF) or (0xE0 shl 24)
            canvas.drawRect(left, top, left + w, top + h, fill)
            canvas.drawText(label, left + pad, top + pad - fm.ascent, text)
        }
        return out
    }
}
