package com.autocoin.assistant.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 屏幕像素矩形（左上闭、右下开），纯 Kotlin，便于单元测试。 */
data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val area: Long get() = if (width <= 0 || height <= 0) 0L else width.toLong() * height.toLong()
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2

    fun intersect(other: Box): Box? {
        val l = max(left, other.left)
        val t = max(top, other.top)
        val r = min(right, other.right)
        val b = min(bottom, other.bottom)
        return if (r <= l || b <= t) null else Box(l, t, r, b)
    }

    fun contains(x: Int, y: Int): Boolean = x >= left && x < right && y >= top && y < bottom

    fun contains(o: Box): Boolean = o.left >= left && o.top >= top && o.right <= right && o.bottom <= bottom
}

/** 交并比，用于控件去重。 */
fun iou(a: Box, b: Box): Double {
    val inter = a.intersect(b)?.area ?: return 0.0
    val union = a.area + b.area - inter
    return if (union <= 0L) 0.0 else inter.toDouble() / union.toDouble()
}

/** 归一化坐标（0–1000）与真实像素之间的换算。 */
object Coords {
    const val GRID = 1000

    fun toNorm(px: Int, size: Int): Int {
        if (size <= 0) return 0
        return (px.toDouble() * GRID / size).roundToInt().coerceIn(0, GRID)
    }

    fun toPx(norm: Int, size: Int): Int {
        if (size <= 0) return 0
        return (norm.toDouble() * size / GRID).roundToInt().coerceIn(0, size - 1)
    }
}
