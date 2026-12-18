package com.autocoin.assistant.perception

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import com.autocoin.assistant.core.Coords
import com.autocoin.assistant.core.ImageMath
import com.autocoin.assistant.core.MarkSelector
import com.autocoin.assistant.model.MarkInfo
import com.autocoin.assistant.model.NodeStats
import com.autocoin.assistant.service.AutoAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 一次“观测”：截图 + 编号 + 节点统计。marked/scaled 为缩略图，marks 坐标为真实屏幕像素。 */
class Observation(
    val time: Long,
    val pkg: String?,
    val screenW: Int,
    val screenH: Int,
    val scaled: Bitmap?,
    val marked: Bitmap?,
    val scale: Float,
    val marks: List<MarkInfo>,
    val markNodes: Map<Int, AccessibilityNodeInfo>,
    val stats: NodeStats,
    val hash: Long?,
    val darkRatio: Double?,
    val shotError: String?,
    val shotMs: Long,
    val nodeMs: Long,
) {
    val isBlack: Boolean get() = (darkRatio ?: 0.0) > 0.98

    /** 发给模型的元素清单：#编号 "文字" (中心x,中心y) [可点]。 */
    fun elementLines(): String = marks.joinToString("\n") { m ->
        val text = m.label.ifBlank { "（无文字·${m.cls}）" }.replace('"', '\'')
        "#${m.id} \"$text\" (${m.nx},${m.ny})" + if (m.interactive) " 可点" else ""
    }
}

class Perceiver(private val svc: AutoAccessibilityService) {
    private class Shot(val bitmap: Bitmap?, val error: String?, val code: Int = 0)

    private val shotMutex = Mutex()
    private var lastShotAt = 0L

    suspend fun observe(longEdge: Int, maxMarks: Int = 80): Observation {
        val time = System.currentTimeMillis()
        val pkg = svc.foregroundPackage()

        val t0 = SystemClock.elapsedRealtime()
        val scan = withContext(Dispatchers.Default) { NodeCollector.collect(svc) }
        val nodeMs = SystemClock.elapsedRealtime() - t0

        val t1 = SystemClock.elapsedRealtime()
        val shot = svc.overlay.whileHidden { capture() }
        val shotMs = SystemClock.elapsedRealtime() - t1

        return withContext(Dispatchers.Default) {
            val full = shot.bitmap
            val (w, h) = if (full != null) full.width to full.height else svc.displaySize()
            val selected = MarkSelector.select(scan.candidates, w, h, maxMarks)
            val marks = selected.mapIndexed { i, c ->
                MarkInfo(
                    id = i + 1,
                    label = c.label,
                    cls = c.cls,
                    left = c.box.left,
                    top = c.box.top,
                    right = c.box.right,
                    bottom = c.box.bottom,
                    nx = Coords.toNorm(c.box.centerX, w),
                    ny = Coords.toNorm(c.box.centerY, h),
                    interactive = c.interactive,
                )
            }
            val markNodes = selected.mapIndexed { i, c -> (i + 1) to scan.nodes[c.ref] }.toMap()

            var scaled: Bitmap? = null
            var scale = 1f
            if (full != null) {
                scale = min(1f, longEdge.toFloat() / max(full.width, full.height))
                scaled = if (scale < 1f) {
                    Bitmap.createScaledBitmap(
                        full,
                        (full.width * scale).roundToInt().coerceAtLeast(1),
                        (full.height * scale).roundToInt().coerceAtLeast(1),
                        true,
                    ).also { if (it !== full) full.recycle() }
                } else {
                    full
                }
            }
            val marked = scaled?.let { MarkRenderer.render(it, marks, scale) }
            Observation(
                time = time,
                pkg = pkg,
                screenW = w,
                screenH = h,
                scaled = scaled,
                marked = marked,
                scale = scale,
                marks = marks,
                markNodes = markNodes,
                stats = scan.stats,
                hash = scaled?.let(::hashOf),
                darkRatio = scaled?.let(::darkRatioOf),
                shotError = shot.error,
                shotMs = shotMs,
                nodeMs = nodeMs,
            )
        }
    }

    /** 刷视频用的轻量采样：只取几小块区域（0–1000 归一化框），各缩成 side×side 像素，外加整屏差异哈希。 */
    class RegionSample(val time: Long, val regions: List<IntArray>, val hash: Long)

    suspend fun sampleRegions(boxes: List<com.autocoin.assistant.core.Box>, side: Int = 32, fullSide: Int = 16): RegionSample? {
        val (dw, dh) = svc.displaySize()
        val px = boxes.map { b ->
            com.autocoin.assistant.core.Box(Coords.toPx(b.left, dw), Coords.toPx(b.top, dh), Coords.toPx(b.right, dw), Coords.toPx(b.bottom, dh))
        }
        // 悬浮条挡住挂件时才临时隐藏（否则每秒闪一下）
        val cover = px.firstOrNull()?.let { b ->
            listOf(b.left to b.top, b.right to b.top, b.left to b.bottom, b.right to b.bottom, b.centerX to b.centerY).any { (x, y) -> svc.overlay.covers(x, y) }
        } ?: false
        val time = System.currentTimeMillis()
        val shot = svc.overlay.whileHidden(cover) { capture() }
        val full = shot.bitmap ?: return null
        return withContext(Dispatchers.Default) {
            try {
                val sx = full.width.toFloat() / dw
                val sy = full.height.toFloat() / dh
                val regions = px.map { b ->
                    val l = (b.left * sx).roundToInt().coerceIn(0, full.width - 1)
                    val t = (b.top * sy).roundToInt().coerceIn(0, full.height - 1)
                    val w = (b.width * sx).roundToInt().coerceIn(1, full.width - l)
                    val h = (b.height * sy).roundToInt().coerceIn(1, full.height - t)
                    if (w >= full.width && h >= full.height) {
                        // 整屏框（0,0,1000,1000）只用来判断“画面整体换没换”，缩得更小
                        val small = Bitmap.createScaledBitmap(full, fullSide, fullSide, true)
                        val out = IntArray(fullSide * fullSide)
                        small.getPixels(out, 0, fullSide, 0, 0, fullSide, fullSide)
                        if (small !== full) small.recycle()
                        out
                    } else {
                        // 挂件：面积平均缩小（v1.2），细的进度圈不会时有时无
                        val px = IntArray(w * h)
                        full.getPixels(px, 0, w, l, t, w, h)
                        com.autocoin.assistant.core.SwipeMath.boxDownscale(px, w, h, side)
                    }
                }
                RegionSample(time, regions, hashOf(full))
            } finally {
                full.recycle()
            }
        }
    }

    private suspend fun capture(): Shot = shotMutex.withLock {
        var last = Shot(null, "未尝试")
        for (attempt in 0 until 3) {
            val wait = MIN_INTERVAL_MS - (SystemClock.elapsedRealtime() - lastShotAt)
            if (wait > 0) delay(wait)
            lastShotAt = SystemClock.elapsedRealtime()
            last = takeOnce()
            if (last.bitmap != null) return@withLock last
            if (last.code == AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS) return@withLock last
            delay(400)
        }
        last
    }

    private suspend fun takeOnce(): Shot = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            svc.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                svc.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        val bmp = try {
                            Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)?.let { hw ->
                                hw.copy(Bitmap.Config.ARGB_8888, false).also { hw.recycle() }
                            }
                        } catch (e: Exception) {
                            null
                        } finally {
                            buffer.close()
                        }
                        if (cont.isActive) cont.resume(if (bmp != null) Shot(bmp, null) else Shot(null, "位图转换失败"))
                    }

                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(Shot(null, errorName(errorCode), errorCode))
                    }
                },
            )
        }
    }

    private fun hashOf(bmp: Bitmap): Long {
        val small = Bitmap.createScaledBitmap(bmp, 9, 8, true)
        val px = IntArray(72)
        small.getPixels(px, 0, 9, 0, 0, 9, 8)
        if (small !== bmp) small.recycle()
        return ImageMath.dHash(px)
    }

    private fun darkRatioOf(bmp: Bitmap): Double {
        val w = 48
        val h = max(1, (bmp.height * w.toFloat() / bmp.width).roundToInt())
        val small = Bitmap.createScaledBitmap(bmp, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        if (small !== bmp) small.recycle()
        return ImageMath.darkRatio(px)
    }

    companion object {
        /** 系统对无障碍截图有最小间隔限制（约 333ms），这里留余量。 */
        const val MIN_INTERVAL_MS = 350L

        fun errorName(code: Int): String = when (code) {
            AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR -> "系统内部错误($code)"
            AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "无截图权限($code)"
            AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "截图过于频繁($code)"
            AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> "无效显示屏($code)"
            else -> "截图失败($code)"
        }
    }
}
