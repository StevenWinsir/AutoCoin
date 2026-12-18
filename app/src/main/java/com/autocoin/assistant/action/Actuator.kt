package com.autocoin.assistant.action

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import com.autocoin.assistant.core.Coords
import com.autocoin.assistant.perception.Observation
import com.autocoin.assistant.service.AutoAccessibilityService
import com.autocoin.assistant.service.RunState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/** 把动作翻译成手势 / 全局操作 / 启动 Intent。所有坐标入口最终都落到真实屏幕像素。 */
class Actuator(private val svc: AutoAccessibilityService) {
    data class Outcome(val ok: Boolean, val detail: String)

    suspend fun tapPx(x: Int, y: Int, durationMs: Long = 80L): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        return dispatch(g, listOf(x to y))
    }

    suspend fun tapNorm(nx: Int, ny: Int, durationMs: Long = 80L): Outcome {
        val (w, h) = svc.displaySize()
        val x = Coords.toPx(nx, w)
        val y = Coords.toPx(ny, h)
        val ok = tapPx(x, y, durationMs)
        return Outcome(ok, "坐标($nx,$ny)→像素($x,$y)")
    }

    suspend fun longPressNorm(nx: Int, ny: Int): Outcome = tapNorm(nx, ny, 800L)

    /** 滑动起止点限制在 30..950 之间，避开顶部下拉通知栏与底部系统手势区。 */
    suspend fun swipeNorm(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 400L): Outcome {
        val (w, h) = svc.displaySize()
        val sx = Coords.toPx(x1.coerceIn(0, 1000), w)
        val sy = Coords.toPx(y1.coerceIn(30, 950), h)
        val ex = Coords.toPx(x2.coerceIn(0, 1000), w)
        val ey = Coords.toPx(y2.coerceIn(30, 950), h)
        val path = Path().apply {
            moveTo(sx.toFloat(), sy.toFloat())
            lineTo(ex.toFloat(), ey.toFloat())
        }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        val ok = dispatch(g, listOf(sx to sy, ex to ey))
        return Outcome(ok, "滑动($sx,$sy)→($ex,$ey)")
    }

    /**
     * v1.3.1：慢速拖动（任务页里上下找任务用），松手前在终点停一下，不产生惯性滚动。
     *
     * 以前 AI 的 swipe 和刷视频一样用 400ms 划过半屏（约 3000 像素/秒），手指离开时速度很快，
     * 页面会按惯性（fling）继续滚很远，任务行常常被整段滑过去。现在：
     * 1. 匀速移动 [moveMs]（默认按距离算，约 0.7~1.2 秒）；
     * 2. 手指不抬起，在终点再按住 [holdMs]（continueStroke），系统算出的松手速度≈0 → 没有惯性，页面只移动手指走过的距离；
     * 3. 设备不支持续接手势时退回一次慢速滑动。
     * 刷视频的上滑不走这里（仍用 [swipeNorm]）。
     */
    suspend fun dragNorm(x1: Int, y1: Int, x2: Int, y2: Int, moveMs: Long? = null, holdMs: Long = DRAG_HOLD_MS): Outcome {
        val (w, h) = svc.displaySize()
        val sx = Coords.toPx(x1.coerceIn(0, 1000), w).toFloat()
        val sy = Coords.toPx(y1.coerceIn(30, 950), h).toFloat()
        val ex = Coords.toPx(x2.coerceIn(0, 1000), w).toFloat()
        val ey = Coords.toPx(y2.coerceIn(30, 950), h).toFloat()
        val dist = kotlin.math.hypot((ex - sx).toDouble(), (ey - sy).toDouble())
        val move = moveMs ?: dragMoveMs(dist, h)
        val pts = listOf(sx.toInt() to sy.toInt(), ex.toInt() to ey.toInt())
        val desc = "慢速拖动(${sx.toInt()},${sy.toInt()})→(${ex.toInt()},${ey.toInt()}) ${move}ms+停${holdMs}ms"
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val first = runCatching { GestureDescription.StrokeDescription(path, 0L, move, true) }.getOrNull()
        if (first != null && dispatch(GestureDescription.Builder().addStroke(first).build(), pts)) {
            val hold = runCatching {
                first.continueStroke(Path().apply { moveTo(ex, ey) }, 0L, holdMs, false)
            }.getOrNull()
            if (hold != null && dispatch(GestureDescription.Builder().addStroke(hold).build(), pts)) return Outcome(true, desc)
        }
        // 退回：一次慢速滑动（惯性比以前小得多）
        val ok = dispatch(
            GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0L, move + holdMs)).build(),
            pts,
        )
        return Outcome(ok, "慢速滑动(${sx.toInt()},${sy.toInt()})→(${ex.toInt()},${ey.toInt()}) ${move + holdMs}ms")
    }

    /** 点编号（使用最近一次采样）。 */
    suspend fun tapMark(id: Int, preferNode: Boolean = true): Outcome {
        val obs = RunState.lastObservation ?: return Outcome(false, "还没有采样，先采一张")
        return tapMarkIn(obs, id, preferNode)
    }

    /** 点编号：节点本身可点击时优先调用节点点击动作；否则（或 preferNode=false）对框中心发手势。 */
    suspend fun tapMarkIn(obs: Observation, id: Int, preferNode: Boolean = true): Outcome {
        val mark = obs.marks.firstOrNull { it.id == id }
            ?: return Outcome(false, "编号 #$id 不存在（共 ${obs.marks.size} 个）")
        if (preferNode && mark.interactive) {
            val node = obs.markNodes[id]
            val clicked = withContext(Dispatchers.Default) {
                node != null && runCatching {
                    node.refresh() && node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }.getOrDefault(false)
            }
            if (clicked) return Outcome(true, "#$id 节点点击「${mark.label}」")
        }
        val ok = tapPx(mark.centerX, mark.centerY)
        return Outcome(ok, "#$id 手势点击(${mark.centerX},${mark.centerY})「${mark.label}」")
    }

    fun back(): Outcome = Outcome(svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK), "返回")

    fun home(): Outcome = Outcome(svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME), "回桌面")

    /** 用包名启动 App，并轮询直到它出现在前台。 */
    suspend fun launchApp(pkg: String, clearTask: Boolean = false, timeoutMs: Long = 10_000L): Outcome {
        val intent = svc.packageManager.getLaunchIntentForPackage(pkg)
            ?: return Outcome(false, "$pkg 没有启动入口（未安装？）")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        if (clearTask) intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val start = SystemClock.elapsedRealtime()
        try {
            withContext(Dispatchers.Main) { svc.startActivity(intent) }
        } catch (e: Exception) {
            return Outcome(false, "启动异常：${e.javaClass.simpleName} ${e.message}")
        }
        while (SystemClock.elapsedRealtime() - start < timeoutMs) {
            if (svc.foregroundPackage() == pkg) {
                return Outcome(true, "已到前台，用时 ${SystemClock.elapsedRealtime() - start}ms")
            }
            delay(300)
        }
        return Outcome(false, "等待 ${timeoutMs}ms 超时，当前前台=${svc.foregroundPackage()}")
    }

    /** 手势落点与悬浮条重叠时，先临时隐藏悬浮条，避免点到自己。 */
    private suspend fun dispatch(g: GestureDescription, points: List<Pair<Int, Int>>): Boolean =
        withContext(Dispatchers.Main) {
            val cover = points.any { (x, y) -> svc.overlay.covers(x, y) }
            svc.overlay.whileHidden(cover) {
                suspendCancellableCoroutine { cont ->
                    val accepted = svc.dispatchGesture(
                        g,
                        object : AccessibilityService.GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(true)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(false)
                            }
                        },
                        null,
                    )
                    if (!accepted && cont.isActive) cont.resume(false)
                }
            }
        }

    companion object {
        const val DRAG_HOLD_MS = 350L

        /** 拖动用时：约 1 屏高 / 1.6 秒（半屏约 0.8 秒），限制在 600~1400ms。 */
        fun dragMoveMs(distPx: Double, screenH: Int): Long =
            (distPx / screenH.coerceAtLeast(1) * 1600).toLong().coerceIn(600L, 1400L)
    }
}
