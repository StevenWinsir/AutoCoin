package com.autocoin.assistant.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import com.autocoin.assistant.action.Actuator
import com.autocoin.assistant.agent.RotationRunner
import com.autocoin.assistant.data.AppCatalog
import com.autocoin.assistant.data.ConfigIO
import com.autocoin.assistant.data.Prefs
import com.autocoin.assistant.log.RunLogger
import com.autocoin.assistant.model.ProbeRecord
import com.autocoin.assistant.overlay.OverlayController
import com.autocoin.assistant.perception.Perceiver
import com.autocoin.assistant.ui.TapRangeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * 系统入口：截图、节点、手势、启动 App、悬浮条、日志、紧急停止（第 1 轮），AI 单 App 运行（第 2 轮）。
 * 所有任务都跑在 [scope] 里，同一时间只允许一个任务（[runTask]）。
 */
class AutoAccessibilityService : AccessibilityService() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    lateinit var overlay: OverlayController
        private set
    lateinit var perceiver: Perceiver
        private set
    lateinit var actuator: Actuator
        private set
    val logger: RunLogger by lazy { RunLogger.get(this) }

    private var currentJob: Job? = null

    @Volatile
    private var lastEventPackage: String? = null
    private var volumeStopFired = false

    val isBusy: Boolean get() = currentJob?.isActive == true

    override fun onServiceConnected() {
        super.onServiceConnected()
        perceiver = Perceiver(this)
        actuator = Actuator(this)
        overlay = OverlayController(this)
        _instance.value = this
        if (Prefs(this).overlayEnabled) overlay.show()
        RunState.setStatus("就绪")
        scope.launch { scheduleLoop() }
        logger.event("service", "无障碍服务已连接 flags=0x${Integer.toHexString(serviceInfo.flags)} caps=${serviceInfo.capabilities}")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            event.packageName?.let { lastEventPackage = it.toString() }
        }
    }

    override fun onInterrupt() = Unit

    /**
     * 长按音量减约 1 秒 → 紧急停止。按键本身照常传给系统（不拦截音量调节）。
     * 注意：Android 16 模拟器上实测收不到按键事件，需在真机上验证；悬浮条 ■ 是主要停止方式。
     */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        android.util.Log.d(RunLogger.TAG, "volume-down action=${event.action} held=${event.eventTime - event.downTime}ms")
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    volumeStopFired = false
                } else if (!volumeStopFired && event.eventTime - event.downTime >= LONG_PRESS_MS) {
                    volumeStopFired = true
                    stopTask("音量键紧急停止")
                }
            }
            KeyEvent.ACTION_UP -> {
                if (!volumeStopFired && event.eventTime - event.downTime >= LONG_PRESS_MS) {
                    volumeStopFired = true
                    stopTask("音量键紧急停止")
                }
            }
        }
        return false
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cleanup()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }

    private fun cleanup() {
        if (_instance.value !== this) return
        currentJob?.cancel()
        if (::overlay.isInitialized) overlay.hide()
        _instance.value = null
        RunState.task.value = null
        RunState.setStatus("无障碍服务未连接")
        logger.event("service", "无障碍服务已断开")
        scope.cancel()
    }

    // ---------------- 第 4 轮：每日定时开始 ----------------

    /**
     * 每 30 秒看一次是否到了定时开始的时间。放在无障碍服务里，不需要闹钟权限；
     * 只在屏幕亮着、已解锁、没有任务在跑时开始（无障碍不能解锁屏幕）。
     */
    private suspend fun scheduleLoop() {
        while (true) {
            delay(30_000)
            runCatching { checkSchedule() }.onFailure { logger.event("error", "定时检查出错：${it.message}") }
        }
    }

    private fun checkSchedule() {
        val prefs = Prefs(this)
        if (!prefs.scheduleEnabled) return
        val cal = java.util.Calendar.getInstance()
        val now = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(cal.time)
        if (!ConfigIO.scheduleDue(now, today, prefs.scheduleTime, prefs.lastScheduledDay)) return
        val power = getSystemService(android.os.PowerManager::class.java)
        val keyguard = getSystemService(android.app.KeyguardManager::class.java)
        if (!power.isInteractive || keyguard.isKeyguardLocked) {
            RunState.setStatus("定时 ${prefs.scheduleTime} 已到，解锁屏幕后自动开始")
            return
        }
        if (isBusy) return
        prefs.lastScheduledDay = today
        logger.event("schedule", "定时 ${prefs.scheduleTime} 自动开始轮转")
        if (!startAgent()) logger.event("schedule", "定时开始失败（模型或目标 App 未配置）")
    }

    // ---------------- 基础能力 ----------------

    fun foregroundPackage(): String? =
        runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull() ?: lastEventPackage

    @Suppress("DEPRECATION")
    fun displaySize(): Pair<Int, Int> {
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val p = Point()
        display.getRealSize(p)
        return p.x to p.y
    }

    fun toast(msg: String) {
        scope.launch { Toast.makeText(this@AutoAccessibilityService, msg, Toast.LENGTH_SHORT).show() }
    }

    fun appLabel(pkg: String?): String = AppCatalog.label(this, pkg)

    // ---------------- 任务管理 ----------------

    fun runTask(name: String, block: suspend CoroutineScope.() -> Unit): Boolean {
        if (isBusy) {
            toast("已有任务在运行：${RunState.task.value}")
            return false
        }
        RunState.task.value = name
        currentJob = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = "任务「$name」出错：${e.javaClass.simpleName} ${e.message}"
                RunState.setStatus(msg)
                logger.event("error", msg)
            } finally {
                RunState.task.value = null
            }
        }
        return true
    }

    fun stopTask(reason: String) {
        if (currentJob?.isActive == true) {
            currentJob?.cancel()
            RunState.setStatus(reason)
            logger.event("stop", reason)
            toast(reason)
        }
    }

    // ---------------- 第 2/3 轮：AI 运行 ----------------

    /**
     * 开始 AI 运行。pkg 为空：按配置顺序轮转全部已启用 App（今日已“完成”的跳过）；
     * pkg 非空：只跑这一个 App（配置页“保存并运行”）。
     */
    fun startAgent(pkg: String? = null): Boolean {
        val prefs = Prefs(this)
        val targets = if (pkg != null) listOf(pkg) else prefs.enabledApps()
        if (targets.isEmpty()) {
            toast("请先在【配置】页添加并启用目标 App")
            return false
        }
        if (!prefs.modelConfigured) {
            toast("请先在【配置】页填写模型 Base URL 和模型名")
            return false
        }
        val name = if (targets.size == 1) "AI 运行：${appLabel(targets[0])}" else "AI 轮转：${targets.size} 个 App"
        return runTask(name) {
            val summary = RotationRunner(this@AutoAccessibilityService, targets, skipDone = pkg == null).run()
            RunState.setStatus(summary.lineSequence().first())
            RunState.lastResult.value = summary
            toast(summary.lineSequence().first())
        }
    }

    /** 暂停中点 ▶：继续。 */
    fun resumeTask() {
        if (RunState.paused.value != null) {
            logger.event("pause", "用户点继续")
            RunState.resume()
        }
    }

    // ---------------- 第 1 轮功能 ----------------

    suspend fun probe(source: String, tag: String? = null): ProbeRecord {
        RunState.setStatus("采样中…")
        val obs = perceiver.observe(Prefs(this).longEdge)
        RunState.lastObservation = obs
        val rec = logger.saveProbe(obs, source, tag, appLabel(obs.pkg))
        RunState.lastProbe.value = ProbeView(rec, obs.marked)
        RunState.setStatus("采样完成：${rec.marksCount} 个编号" + if (rec.black) " 黑屏" else "")
        return rec
    }

    fun startDelayedProbe(seconds: Int) = runTask("延时采样") {
        for (i in seconds downTo 1) {
            RunState.setStatus("$i 秒后采样")
            delay(1000)
        }
        probe("panel")
    }

    /** 调试面板的“延时手动动作”：倒计时期间用户切到目标 App。 */
    fun startManualAction(mode: String, markId: Int?, xy: Pair<Int, Int>?, delaySec: Int) = runTask("手动动作") {
        for (i in delaySec downTo 1) {
            RunState.setStatus("${i}s 后执行：$mode")
            delay(1000)
        }
        val out = when (mode) {
            "编号" -> actuator.tapMark(markId ?: -1)
            "坐标" -> xy?.let { actuator.tapNorm(it.first, it.second) } ?: Actuator.Outcome(false, "坐标格式应为 x,y（0-1000）")
            "上滑" -> actuator.swipeNorm(500, 750, 500, 300)
            "返回" -> actuator.back()
            else -> actuator.home()
        }
        report("手动动作", out)
    }

    /** 启动自检：依次 回桌面 → 启动目标 App → 等开屏 → 采样，验证“后台启动 App”能力。 */
    suspend fun launchSelfTest(pkgs: List<String>) {
        val results = ArrayList<String>()
        for ((i, pkg) in pkgs.withIndex()) {
            val label = appLabel(pkg)
            RunState.setStatus("[${i + 1}/${pkgs.size}] 启动 $label")
            actuator.home()
            delay(1500)
            val r = actuator.launchApp(pkg)
            logger.event("launch", "$label($pkg) ${if (r.ok) "成功" else "失败"}：${r.detail}")
            results += "$label：${if (r.ok) "✓" else "✗ ${r.detail}"}"
            if (r.ok) {
                RunState.setStatus("[${i + 1}/${pkgs.size}] 等待开屏 6s")
                delay(6000)
                probe("selftest", "启动后")
            }
        }
        actuator.home()
        val summary = "启动自检完成\n" + results.joinToString("\n")
        RunState.lastResult.value = summary
        RunState.setStatus("启动自检完成")
        logger.event("selftest", summary.replace('\n', ' '))
    }

    fun startTapRangeTest(perMode: Int) = runTask("点击靶场测试") {
        RunState.lastResult.value = tapRangeTest(perMode)
    }

    /**
     * 点击靶场：在本 App 的靶场页上，用三种方式各点 perMode 次随机按钮，
     * 通过按钮计数器核对是否命中。用于验证“编号点击”和“坐标点击”的准确率。
     */
    suspend fun tapRangeTest(perMode: Int): String {
        delay(800)
        probe("range", "点击靶场")
        val obs = RunState.lastObservation ?: return "采样失败"
        val targets = (1..TapRangeState.SIZE).associateWith { k -> obs.marks.firstOrNull { it.label.trim() == "B$k" } }
        val missing = targets.filterValues { it == null }.keys
        if (missing.isNotEmpty()) {
            val msg = "靶场按钮未全部识别，缺少：${missing.joinToString { "B$it" }}（共识别 ${obs.marks.size} 个编号）"
            logger.event("range", msg)
            return msg
        }
        val modes = listOf("编号-节点点击", "编号-手势点击", "坐标-归一化点击")
        val lines = ArrayList<String>()
        for ((mi, mode) in modes.withIndex()) {
            var hits = 0
            repeat(perMode) { n ->
                RunState.setStatus("$mode ${n + 1}/$perMode")
                val k = Random.nextInt(1, TapRangeState.SIZE + 1)
                val mark = targets.getValue(k)!!
                val before = TapRangeState.snapshot()
                when (mi) {
                    0 -> actuator.tapMark(mark.id, preferNode = true)
                    1 -> actuator.tapMark(mark.id, preferNode = false)
                    else -> actuator.tapNorm(mark.nx, mark.ny)
                }
                delay(350)
                val after = TapRangeState.snapshot()
                if (after[k - 1] == before[k - 1] + 1 && after.sum() - before.sum() == 1) hits++
            }
            lines += "$mode：$hits/$perMode"
        }
        val summary = "点击靶场结果\n" + lines.joinToString("\n")
        RunState.setStatus("靶场测试完成")
        logger.event("range", summary.replace('\n', ' '))
        return summary
    }

    fun report(what: String, out: Actuator.Outcome) {
        val msg = "$what：${if (out.ok) "成功" else "失败"} · ${out.detail}"
        RunState.lastResult.value = msg
        RunState.setStatus(msg)
        logger.event("action", msg)
    }

    companion object {
        private const val LONG_PRESS_MS = 1000L
        private val _instance = MutableStateFlow<AutoAccessibilityService?>(null)
        val instance: StateFlow<AutoAccessibilityService?> = _instance
    }
}
