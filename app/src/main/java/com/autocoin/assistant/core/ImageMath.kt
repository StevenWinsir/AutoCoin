package com.autocoin.assistant.core

/** 与 Android 无关的图像小算法：亮度、差异哈希、暗像素比例。输入均为 ARGB 整数数组。 */
object ImageMath {
    fun luminance(argb: Int): Int {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return (r * 299 + g * 587 + b * 114) / 1000
    }

    /** 差异哈希：输入 9×8 像素，相邻像素比较得到 64 位。 */
    fun dHash(pixels: IntArray, width: Int = 9, height: Int = 8): Long {
        require(width >= 2 && pixels.size >= width * height) { "像素数量不足" }
        var hash = 0L
        var bit = 0
        for (y in 0 until height) {
            for (x in 0 until width - 1) {
                if (luminance(pixels[y * width + x]) > luminance(pixels[y * width + x + 1])) {
                    hash = hash or (1L shl bit)
                }
                bit++
            }
        }
        return hash
    }

    fun hamming(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    /** 亮度不超过阈值的像素占比；接近 1 说明截图是黑屏（安全窗口或截图失败）。 */
    fun darkRatio(pixels: IntArray, threshold: Int = 16): Double {
        if (pixels.isEmpty()) return 1.0
        return pixels.count { luminance(it) <= threshold }.toDouble() / pixels.size
    }

    fun toHex(hash: Long): String = java.lang.Long.toHexString(hash).padStart(16, '0')
}
