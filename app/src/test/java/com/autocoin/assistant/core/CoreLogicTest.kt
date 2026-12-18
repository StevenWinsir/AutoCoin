package com.autocoin.assistant.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeometryTest {
    @Test
    fun intersectAndIou() {
        val a = Box(0, 0, 100, 100)
        val b = Box(50, 50, 150, 150)
        assertEquals(Box(50, 50, 100, 100), a.intersect(b))
        assertNull(a.intersect(Box(100, 100, 200, 200)))
        assertEquals(2500.0 / 17500.0, iou(a, b), 1e-9)
        assertEquals(1.0, iou(a, a), 1e-9)
    }

    @Test
    fun normalizedRoundTripWithinOnePixel() {
        for (size in listOf(720, 1080, 1440, 2400, 3200)) {
            for (px in 0 until size step 7) {
                val back = Coords.toPx(Coords.toNorm(px, size), size)
                assertTrue("size=$size px=$px back=$back", kotlin.math.abs(back - px) <= size / 1000 + 1)
            }
        }
    }

    @Test
    fun normalizedClamps() {
        assertEquals(0, Coords.toNorm(-5, 1080))
        assertEquals(1000, Coords.toNorm(5000, 1080))
        assertEquals(1079, Coords.toPx(1000, 1080))
        assertEquals(0, Coords.toPx(0, 1080))
    }
}

class MarkSelectorTest {
    private fun c(l: Int, t: Int, r: Int, b: Int, label: String = "", ref: Int = 0, interactive: Boolean = true) =
        Candidate(Box(l, t, r, b), label, "View", interactive, ref)

    @Test
    fun dropsTinyFullscreenAndOffscreen() {
        val out = MarkSelector.select(
            listOf(
                c(0, 0, 5, 5, "tiny"),
                c(0, 0, 1080, 2400, "full"),
                c(2000, 3000, 2100, 3100, "off"),
                c(100, 100, 300, 200, "ok"),
            ),
            1080, 2400, 60,
        )
        assertEquals(listOf("ok"), out.map { it.label })
    }

    @Test
    fun dedupeKeepsSmallerAndInheritsLabel() {
        val out = MarkSelector.select(
            listOf(c(100, 100, 300, 300, "领取", ref = 1), c(102, 102, 298, 298, "", ref = 2)),
            1080, 2400, 60,
        )
        assertEquals(1, out.size)
        assertEquals(2, out[0].ref)
        assertEquals("领取", out[0].label)
    }

    @Test
    fun capPrefersCloseButtonsAndSortsByReadingOrder() {
        val many = (0 until 80).map { i -> c(10 + (i % 8) * 120, 400 + (i / 8) * 150, 110 + (i % 8) * 120, 500 + (i / 8) * 150, "", ref = i) }
        val close = c(1000, 60, 1060, 120, "关闭", ref = 999)
        val out = MarkSelector.select(many + close, 1080, 2400, 20)
        assertEquals(20, out.size)
        assertTrue(out.any { it.ref == 999 })
        val sorted = out.sortedWith(compareBy({ it.box.top }, { it.box.left }))
        assertEquals(sorted, out)
    }
}

class ImageMathTest {
    @Test
    fun dHashAndHamming() {
        val gradient = IntArray(72) { i -> val v = 255 - (i % 9) * 28; (0xFF shl 24) or (v shl 16) or (v shl 8) or v }
        val flat = IntArray(72) { 0xFF808080.toInt() }
        assertEquals(-1L, ImageMath.dHash(gradient)) // 每一位都是“左边更亮”
        assertEquals(0L, ImageMath.dHash(flat))
        assertEquals(64, ImageMath.hamming(-1L, 0L))
        assertEquals("ffffffffffffffff", ImageMath.toHex(-1L))
    }

    @Test
    fun darkRatio() {
        val black = IntArray(100) { 0xFF000000.toInt() }
        val half = IntArray(100) { if (it < 50) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
        assertEquals(1.0, ImageMath.darkRatio(black), 1e-9)
        assertEquals(0.5, ImageMath.darkRatio(half), 1e-9)
    }
}
