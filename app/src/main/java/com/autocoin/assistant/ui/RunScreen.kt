package com.autocoin.assistant.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.autocoin.assistant.data.AppCatalog
import com.autocoin.assistant.data.Prefs
import com.autocoin.assistant.service.AutoAccessibilityService
import com.autocoin.assistant.service.RunState

@Composable
fun RunScreen(onOpenRange: () -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { Prefs(ctx) }
    val svc by AutoAccessibilityService.instance.collectAsStateWithLifecycle()
    val status by RunState.status.collectAsStateWithLifecycle()
    val task by RunState.task.collectAsStateWithLifecycle()
    val lastProbe by RunState.lastProbe.collectAsStateWithLifecycle()
    val lastResult by RunState.lastResult.collectAsStateWithLifecycle()

    var resumeTick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        resumeTick++
        onPauseOrDispose { }
    }
    val a11yInSettings = remember(resumeTick, svc) { Permissions.isA11yEnabledInSettings(ctx) }
    val batteryIgnored = remember(resumeTick) { Permissions.isIgnoringBattery(ctx) }
    var overlayOn by remember { mutableStateOf(prefs.overlayEnabled) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text("金币助手", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.width(8.dp))
            Text("v${com.autocoin.assistant.BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall)
        }
        QuickStart(
            a11yOk = svc != null,
            batteryOk = batteryIgnored,
            modelOk = remember(resumeTick) { prefs.modelConfigured && prefs.apiKey.isNotBlank() },
            appsOk = remember(resumeTick) { prefs.enabledApps().isNotEmpty() },
        )

        SectionCard("权限与环境") {
            val connected = svc != null
            Text(
                when {
                    connected -> "✅ 无障碍服务：已连接"
                    a11yInSettings -> "⏳ 无障碍服务：已开启但未连接（可尝试关闭再打开）"
                    else -> "❌ 无障碍服务：未开启"
                },
            )
            if (!connected) {
                Text(
                    "Android 13 及以上，自己安装的 APK 需先在【应用信息 → 右上角 ⋮ → 允许受限制的设置】放行，" +
                        "否则无障碍开关是灰色的。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { Permissions.openAppDetails(ctx) }) { Text("① 应用信息") }
                    Button(onClick = { Permissions.openA11ySettings(ctx) }) { Text("② 去开启无障碍") }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (batteryIgnored) "✅ 电池优化：已忽略" else "⚠ 电池优化：未忽略（可能被后台清理）", Modifier.weight(1f))
                if (!batteryIgnored) OutlinedButton(onClick = { Permissions.requestIgnoreBattery(ctx) }) { Text("去设置") }
            }
            Text(
                "国产系统另需：允许自启动、省电策略设为“无限制”、在多任务界面锁定本 App。",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("悬浮控制条（采 / ▶ / ■）", Modifier.weight(1f))
                Switch(
                    checked = overlayOn,
                    enabled = connected,
                    onCheckedChange = { on ->
                        overlayOn = on
                        prefs.overlayEnabled = on
                        svc?.overlay?.let { if (on) it.show() else it.hide() }
                    },
                )
            }
        }

        SectionCard("AI 运行") { AgentCard(svc != null, task) }

        SectionCard("状态") {
            Text("状态：$status")
            Text("任务：${task ?: "无"}")
            if (task != null) {
                Button(onClick = { svc?.stopTask("手动停止") }) { Text("停止当前任务") }
            }
            lastResult?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }

        var showDebug by rememberSaveable { mutableStateOf(false) }
        TextButton(onClick = { showDebug = !showDebug }) { Text(if (showDebug) "收起调试工具" else "调试工具（采样 / 点击靶场 / 手动动作）▾") }
        if (!showDebug) return@Column

        SectionCard("调试面板") { DebugPanel(enabled = svc != null && task == null, onOpenRange = onOpenRange) }

        SectionCard("最近一次采样") {
            val p = lastProbe
            if (p == null) {
                Text("还没有采样。到目标 App 页面上点悬浮条的「采」，或用下方“3 秒后采样”。", style = MaterialTheme.typography.bodySmall)
            } else {
                ProbeSummary(p.record)
                MarksList(p.record.marks)
                ProbeImage(p.marked)
            }
        }
    }
}

@Composable
private fun AgentCard(connected: Boolean, task: String?) {
    val ctx = LocalContext.current
    val prefs = remember { Prefs(ctx) }
    val agent by RunState.agent.collectAsStateWithLifecycle()
    val rotation by RunState.rotation.collectAsStateWithLifecycle()
    val paused by RunState.paused.collectAsStateWithLifecycle()
    val svc = AutoAccessibilityService.instance.collectAsStateWithLifecycle().value
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        tick++
        onPauseOrDispose { }
    }
    val apps = remember(tick, task) { prefs.enabledApps() }
    val modelOk = remember(tick, task) { prefs.modelConfigured }
    val daily = remember(tick, task, agent) { prefs.dailyStats() }
    val days = remember(tick, task, agent, rotation) { prefs.appDays() }
    val small = MaterialTheme.typography.bodySmall

    Text("模型：" + if (modelOk) prefs.model else "未配置（到【配置】页填写并测试连接）", style = small)
    Text(
        "今日：调用 ${daily.calls}/${prefs.dailyCallLimit} 次 · token ${daily.tokensIn + daily.tokensOut}" +
            (if (prefs.dailyTokenLimit > 0) "/${prefs.dailyTokenLimit}" else "") + " · 领取 ${daily.rewards} 次",
        style = small,
    )
    val cp = prefs.costParams
    if (cp.configured || daily.coins > 0) {
        Text("今日估算：费用 ≈ ¥${"%.2f".format(cp.cost(daily))} · 金币 ${daily.coins} ≈ ¥${"%.2f".format(cp.income(daily))}（日志页“对账”看每天明细）", style = small)
    }
    if (prefs.scheduleEnabled) {
        Text("⏰ 每天 ${prefs.scheduleTime} 自动开始" + if (prefs.lastScheduledDay == daily.day) "（今天已开始过）" else "（需亮屏并解锁）", style = small)
    }
    HorizontalDivider()
    if (apps.isEmpty()) {
        Text("还没有启用的目标 App（到【配置】页添加）")
    } else {
        Text("轮转顺序（今日状态）", style = MaterialTheme.typography.titleSmall)
        val live = rotation?.takeIf { !it.finished }?.items?.associateBy { it.pkg }
        apps.forEachIndexed { i, p ->
            val d = days[p]
            val st = live?.get(p)?.status ?: d?.let {
                if (it.status == com.autocoin.assistant.data.AppDay.COOLDOWN && it.nextAt > System.currentTimeMillis()) "冷却中，" + com.autocoin.assistant.agent.RotationRunner.hhmm(it.nextAt) + " 再来" else it.status
            } ?: "未开始"
            Text(
                "${i + 1}. ${AppCatalog.label(ctx, p)} · $st · 领取 ${d?.rewards ?: 0} · 调用 ${d?.calls ?: 0}" +
                    (d?.takeIf { it.swipeWallSec > 0 }?.let { " · 刷视频 ${it.swipeWallSec / 60} 分（有效 ${it.swipeSec / 60}）" } ?: "") +
                    (d?.lastReason?.takeIf { it.isNotEmpty() && live == null }?.let { "\n    ${it.take(50)}" } ?: ""),
                style = small,
            )
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        when {
            paused != null -> {
                Button(onClick = { svc?.resumeTask() }) { Text("▶ 继续") }
                OutlinedButton(onClick = { svc?.stopTask("手动停止") }) { Text("■ 停止") }
            }
            task != null -> Button(onClick = { svc?.stopTask("手动停止") }) { Text("■ 停止") }
            else -> {
                Button(enabled = connected && apps.isNotEmpty() && modelOk, onClick = { svc?.startAgent() }) {
                    Text(if (apps.size > 1) "▶ 开始轮转（${apps.size} 个）" else "▶ 开始运行")
                }
                TextButton(onClick = {
                    prefs.resetAppDays()
                    tick++
                }) { Text("重置今日状态") }
            }
        }
    }
    paused?.let { Text("⏸ 已暂停：$it", color = MaterialTheme.colorScheme.error) }
    Text(
        "也可以用悬浮条：▶ 开始 / ■ 停止；暂停时 ▶ 继续、■ 停止。今日已“完成”的 App 再次开始时会跳过；冷却中的 App 到点才会再做。",
        style = small,
    )
    if (task != null) {
        agent?.let { a ->
            HorizontalDivider()
            Text("${a.appLabel} · 第 ${a.step} 步 · 调用 ${a.calls} 次 · 领取 ${a.rewards} 次 · token ${a.tokens}", style = small)
            Text(a.lastLine, style = small)
        }
    } else {
        rotation?.takeIf { it.finished }?.let { r ->
            HorizontalDivider()
            Text(r.summary, style = small)
        }
    }
}

@Composable
private fun DebugPanel(enabled: Boolean, onOpenRange: () -> Unit) {
    val svc = AutoAccessibilityService.instance.collectAsStateWithLifecycle().value
    var mode by rememberSaveable { mutableStateOf("编号") }
    var markId by rememberSaveable { mutableStateOf("1") }
    var xy by rememberSaveable { mutableStateOf("500,500") }
    var delaySec by rememberSaveable { mutableStateOf("5") }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(enabled = enabled, onClick = { svc?.startDelayedProbe(3) }) { Text("3 秒后采样") }
        OutlinedButton(onClick = onOpenRange) { Text("点击靶场") }
    }
    Text(
        "延时手动动作：点“延时执行”后切到目标 App，倒计时结束自动执行。编号取自最近一次采样。",
        style = MaterialTheme.typography.bodySmall,
    )
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("编号", "坐标", "上滑", "返回", "桌面").forEach { m ->
            FilterChip(selected = mode == m, onClick = { mode = m }, label = { Text(m) })
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        when (mode) {
            "编号" -> OutlinedTextField(
                value = markId,
                onValueChange = { v -> markId = v.filter(Char::isDigit).take(3) },
                label = { Text("编号 #") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
            )
            "坐标" -> OutlinedTextField(
                value = xy,
                onValueChange = { xy = it },
                label = { Text("x,y（0–1000）") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            else -> Spacer(Modifier.weight(1f))
        }
        Spacer(Modifier.width(8.dp))
        OutlinedTextField(
            value = delaySec,
            onValueChange = { v -> delaySec = v.filter(Char::isDigit).take(2) },
            label = { Text("延迟秒") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.width(96.dp),
        )
    }
    Button(
        enabled = enabled,
        onClick = { svc?.startManualAction(mode, markId.toIntOrNull(), parseXY(xy), delaySec.toIntOrNull() ?: 5) },
    ) { Text("延时执行") }
}

private fun parseXY(s: String): Pair<Int, Int>? {
    val parts = s.split(',', '，', ' ').filter { it.isNotBlank() }.mapNotNull { it.trim().toIntOrNull() }
    if (parts.size != 2) return null
    val (x, y) = parts
    if (x !in 0..1000 || y !in 0..1000) return null
    return x to y
}

/** 首次使用引导：4 步都完成后自动隐藏，只留日常用法一句话。 */
@Composable
private fun QuickStart(a11yOk: Boolean, batteryOk: Boolean, modelOk: Boolean, appsOk: Boolean) {
    val small = MaterialTheme.typography.bodySmall
    if (a11yOk && modelOk && appsOk) {
        Text("日常使用：手机插电、解锁 → 点悬浮条 ▶ → 结束后在这里看汇总。中途要用手机就点 ■。", style = small)
        return
    }
    SectionCard("快速开始") {
        fun mark(ok: Boolean) = if (ok) "✅" else "⬜"
        Text("${mark(a11yOk)} 1. 开启无障碍服务（见下方“权限与环境”）")
        Text("${mark(batteryOk)} 2. 忽略电池优化（建议，防止后台被清理）")
        Text("${mark(modelOk)} 3. 【配置】页填模型 Base URL、API Key、模型名，点「测试连接」")
        Text("${mark(appsOk)} 4. 【配置】页「＋ 添加 App」，勾选要领金币的 App，用「上移」排好顺序")
        Text("完成后：回到桌面，点悬浮条 ▶ 开始。没有内置预设的 App 会用通用提示词，跑一次后按日志截图在「任务」里补充入口和弹窗说明。", style = small)
    }
}
