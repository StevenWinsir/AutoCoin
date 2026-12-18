package com.autocoin.assistant.core

import kotlin.math.hypot

/** 一个候选可点击控件；ref 指向采集时的节点下标。 */
data class Candidate(
    val box: Box,
    val label: String,
    val cls: String,
    val interactive: Boolean,
    val ref: Int,
)

/**
 * 从节点树候选中挑出要标号的控件：裁剪到屏幕 → 过滤过小/近全屏 → 去重 → 超量时按优先级截断 → 按阅读顺序编号。
 */
object MarkSelector {
    val CLOSE_HINT = Regex("关闭|跳过|×|✕|✖|╳|close|skip", RegexOption.IGNORE_CASE)
    const val MIN_SIDE = 8
    const val MAX_SCREEN_FRACTION = 0.9
    const val DUP_IOU = 0.85

    fun select(cands: List<Candidate>, screenW: Int, screenH: Int, max: Int): List<Candidate> {
        if (screenW <= 0 || screenH <= 0 || max <= 0) return emptyList()
        val screen = Box(0, 0, screenW, screenH)
        val limitArea = screen.area * MAX_SCREEN_FRACTION
        val valid = cands.mapNotNull { c ->
            val clipped = c.box.intersect(screen) ?: return@mapNotNull null
            when {
                clipped.width < MIN_SIDE || clipped.height < MIN_SIDE -> null
                clipped.area.toDouble() > limitArea -> null
                else -> c.copy(box = clipped)
            }
        }

        // 小的优先保留（更具体），重叠的大框被合并掉，但它的文字/可点击属性会传给保留下来的框
        val kept = ArrayList<Candidate>()
        for (c in valid.sortedBy { it.box.area }) {
            val idx = kept.indexOfFirst { iou(it.box, c.box) > DUP_IOU }
            if (idx < 0) {
                kept += c
            } else {
                val k = kept[idx]
                kept[idx] = k.copy(
                    label = k.label.ifBlank { c.label },
                    interactive = k.interactive || c.interactive,
                )
            }
        }

        // 纯文字节点若被一个可点击控件包住、且文字已出现在该控件标签里（标签最长 40 字会被截断，只比前 12 字），就是重复信息，去掉
        val useful = kept.filter { c ->
            c.interactive || c.label.isBlank() || kept.none { k ->
                k !== c && k.interactive && k.box.contains(c.box) && k.label.contains(c.label.take(12))
            }
        }

        val chosen = if (useful.size <= max) useful else useful.sortedByDescending { priority(it, screenW, screenH) }.take(max)
        return chosen.sortedWith(compareBy<Candidate>({ it.box.top }, { it.box.left }))
    }

    /** 有文字、像关闭按钮、可交互、靠近四角、面积小的控件优先（广告关闭按钮常在角落且很小）。 */
    fun priority(c: Candidate, w: Int, h: Int): Double {
        var p = 0.0
        if (c.label.isNotBlank()) p += 2.0
        if (CLOSE_HINT.containsMatchIn(c.label)) p += 3.0
        if (c.interactive) p += 1.0
        val diag = hypot(w.toDouble(), h.toDouble())
        val cx = c.box.centerX.toDouble()
        val cy = c.box.centerY.toDouble()
        val corner = minOf(
            hypot(cx, cy),
            hypot(w - cx, cy),
            hypot(cx, h - cy),
            hypot(w - cx, h - cy),
        ) / diag
        if (corner < 0.2) p += 1.0
        if (c.box.area.toDouble() / (w.toLong() * h.toLong()).toDouble() < 0.02) p += 0.5
        return p
    }
}
