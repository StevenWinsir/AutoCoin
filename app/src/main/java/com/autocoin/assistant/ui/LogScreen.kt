package com.autocoin.assistant.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.autocoin.assistant.log.RunLogger
import com.autocoin.assistant.model.EventRecord
import com.autocoin.assistant.model.PageTags
import com.autocoin.assistant.model.ProbeRecord
import com.autocoin.assistant.model.RunRecord
import com.autocoin.assistant.model.StepRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun LogScreen() {
    val ctx = LocalContext.current
    val logger = remember { RunLogger.get(ctx) }
    val version by logger.version.collectAsStateWithLifecycle()
    val probes by produceState(emptyList<ProbeRecord>(), version) {
        value = withContext(Dispatchers.IO) { logger.listProbes() }
    }
    // 0 = AI 运行，1 = 采样，2 = 事件，3 = 对账
    var mode by rememberSaveable { mutableIntStateOf(0) }
    val showEvents = mode == 2
    val events by produceState(emptyList<EventRecord>(), version, showEvents) {
        if (showEvents) value = withContext(Dispatchers.IO) { logger.recentEvents() }
    }
    val runs by produceState(emptyList<RunRecord>(), version, mode) {
        if (mode == 0) value = withContext(Dispatchers.IO) { logger.listRuns() }
    }
    val sizeMb by produceState(0.0, version / 20) {
        value = withContext(Dispatchers.IO) { logger.sizeBytes() / 1048576.0 }
    }
    var openRun by rememberSaveable { mutableStateOf<String?>(null) }
    var detail by remember { mutableStateOf<ProbeRecord?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    openRun?.let { id ->
        RunDetail(id, logger, onClose = { openRun = null })
        return
    }

    val current = detail
    if (current != null) {
        ProbeEditor(
            record = current,
            logger = logger,
            onClose = { detail = null },
            onSave = { r ->
                scope.launch(Dispatchers.IO) { logger.updateProbe(r) }
                detail = null
            },
        )
        return
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(onClick = {
                scope.launch {
                    val f = withContext(Dispatchers.IO) { logger.export(todayOnly = true) }
                    share(ctx, f)
                }
            }) { Text("导出今天") }
            OutlinedButton(onClick = {
                scope.launch {
                    val f = withContext(Dispatchers.IO) { logger.export() }
                    share(ctx, f)
                }
            }) { Text("导出全部") }
            // 显示顺序与 mode 编号不同：对账放在运行后面，第 1 轮的采样放最后
            listOf(0 to "运行", 3 to "对账", 2 to "事件", 1 to "采样").forEach { (i, t) ->
                FilterChip(selected = mode == i, onClick = { mode = i }, label = { Text(t) })
            }
            TextButton(onClick = { confirmClear = true }) { Text("清空") }
        }
        Text(
            when (mode) {
                0 -> "AI 运行 ${runs.size} 次 · 日志占用 ${"%.1f".format(sizeMb)} MB（截图保留 7 天，记录保留 30 天；点开看每一步）"
                1 -> "采样 ${probes.size} 条（点开可补填页面类型与关闭按钮覆盖情况）"
                3 -> "每日对账（估算值；单价、兑换比例在【配置】页“对账参数”，每次领取的金币在各 App 的「任务」里填）"
                else -> "最近事件（新→旧）"
            },
            style = MaterialTheme.typography.bodySmall,
        )
        if (mode == 3) {
            DailyReport(version)
        } else if (mode == 0) {
            LazyColumn(contentPadding = PaddingValues(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(runs, key = { it.id }) { r -> RunRow(r) { openRun = r.id } }
            }
        } else if (showEvents) {
            LazyColumn(contentPadding = PaddingValues(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(events) { e ->
                    Text("${formatTime(e.time)} [${e.type}] ${e.message}", style = MaterialTheme.typography.bodySmall)
                }
            }
        } else {
            LazyColumn(contentPadding = PaddingValues(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(probes, key = { it.id }) { r -> ProbeRow(r, logger) { detail = r } }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空全部日志？") },
            text = { Text("会删除本机保存的所有采样截图和事件记录，无法恢复。建议先导出。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    scope.launch(Dispatchers.IO) { logger.clearAll() }
                }) { Text("清空") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun ProbeRow(r: ProbeRecord, logger: RunLogger, onClick: () -> Unit) {
    val thumb by produceState<Bitmap?>(null, r.id) {
        value = withContext(Dispatchers.IO) { logger.loadBitmap(r.id, marked = true, sample = 6) }
    }
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            val t = thumb
            if (t != null) {
                Image(t.asImageBitmap(), null, Modifier.size(64.dp, 120.dp), contentScale = ContentScale.Fit)
            } else {
                Spacer(Modifier.size(64.dp, 120.dp))
            }
            Column(Modifier.padding(start = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("${r.appLabel ?: "?"} · ${r.pageTag ?: "未标注"}", style = MaterialTheme.typography.titleSmall)
                Text("${formatTime(r.time)} · ${r.source}", style = MaterialTheme.typography.bodySmall)
                Text(
                    (if (r.screenshotOk) "截图✓" else "截图✗") + (if (r.black) " 黑屏" else "") +
                        " · 节点 ${r.stats.total} · 编号 ${r.marksCount}" + if (r.stats.hasWebView) " · WebView" else "",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "关闭按钮覆盖：" + when (r.closeCovered) {
                        true -> "有编号"
                        false -> "无编号"
                        null -> "未填"
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun ProbeEditor(record: ProbeRecord, logger: RunLogger, onClose: () -> Unit, onSave: (ProbeRecord) -> Unit) {
    BackHandler(onBack = onClose)
    var tag by remember(record.id) { mutableStateOf(record.pageTag) }
    var covered by remember(record.id) { mutableStateOf(record.closeCovered) }
    var note by remember(record.id) { mutableStateOf(record.note) }
    val image by produceState<Bitmap?>(null, record.id) {
        value = withContext(Dispatchers.IO) { logger.loadBitmap(record.id, marked = true) }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onClose) { Text("返回") }
            Button(onClick = { onSave(record.copy(pageTag = tag, closeCovered = covered, note = note.trim())) }) { Text("保存标注") }
        }
        ProbeSummary(record)
        Text("页面类型", style = MaterialTheme.typography.titleSmall)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PageTags.ALL.forEach { t -> FilterChip(selected = tag == t, onClick = { tag = if (tag == t) null else t }, label = { Text(t) }) }
        }
        Text("广告关闭按钮（×/跳过）是否有编号框覆盖？", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected = covered == true, onClick = { covered = true }, label = { Text("有编号") })
            FilterChip(selected = covered == false, onClick = { covered = false }, label = { Text("无编号") })
            FilterChip(selected = covered == null, onClick = { covered = null }, label = { Text("不适用") })
        }
        OutlinedTextField(value = note, onValueChange = { note = it }, label = { Text("备注") }, modifier = Modifier.fillMaxWidth())
        MarksList(record.marks)
        ProbeImage(image)
    }
}

@Composable
private fun RunRow(r: RunRecord, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                "${r.appLabel} · ${formatTime(r.startTime)}" + if (r.batchPos.isNotEmpty()) " · 轮转 ${r.batchPos}" else "",
                style = MaterialTheme.typography.titleSmall,
            )
            val dur = ((r.endTime ?: System.currentTimeMillis()) - r.startTime) / 1000
            Text(
                "时长 ${dur / 60}分${dur % 60}秒 · 步数 ${r.steps} · 调用 ${r.calls} · 领取 ${r.rewards}" +
                    (if (r.rewards > 0) " · 每次领取 %.1f 次调用".format(r.calls.toDouble() / r.rewards) else ""),
                style = MaterialTheme.typography.bodySmall,
            )
            Text("token ${r.tokensIn}+${r.tokensOut} · 解析失败 ${r.parseFails} · 拦截 ${r.blocked} · ${r.model}", style = MaterialTheme.typography.bodySmall)
            Text("结束：${r.endReason ?: "运行中/被中断"}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun RunDetail(runId: String, logger: RunLogger, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val version by logger.version.collectAsStateWithLifecycle()
    val steps by produceState(emptyList<StepRecord>(), runId, version) {
        value = withContext(Dispatchers.IO) { logger.listSteps(runId) }
    }
    var open by remember { mutableStateOf<StepRecord?>(null) }
    open?.let { st ->
        StepDetail(runId, st, logger) { open = null }
        return
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = onClose) { Text("返回") }
            Text("  ${steps.size} 步（新→旧）", style = MaterialTheme.typography.bodySmall)
        }
        LazyColumn(contentPadding = PaddingValues(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(steps.asReversed(), key = { "${it.n}_${it.time}" }) { st ->
                val thumb by produceState<Bitmap?>(null, st.image) {
                    value = withContext(Dispatchers.IO) { logger.loadStepImage(runId, st.image, sample = 4) }
                }
                Card(Modifier.fillMaxWidth().clickable { open = st }) {
                    Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        val t = thumb
                        if (t != null) Image(t.asImageBitmap(), null, Modifier.size(54.dp, 110.dp), contentScale = ContentScale.Fit)
                        else Spacer(Modifier.size(54.dp, 110.dp))
                        Column(Modifier.padding(start = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                "#${st.n} " + (if (st.brief.isNotEmpty()) st.brief else kindLabel(st.kind)) +
                                    (if (st.rewardDone) " 💰" else "") + (if (!st.ok) " ✗" else ""),
                                style = MaterialTheme.typography.titleSmall,
                            )
                            if (st.observation.isNotEmpty()) Text("看到：${st.observation}", style = MaterialTheme.typography.bodySmall)
                            if (st.reason.isNotEmpty()) Text("理由：${st.reason}", style = MaterialTheme.typography.bodySmall)
                            Text("结果：${st.result}", style = MaterialTheme.typography.bodySmall, maxLines = 2)
                            Text("${formatTime(st.time)}" + (if (st.latencyMs > 0) " · ${st.latencyMs}ms · token ${st.tokensIn}+${st.tokensOut}" else ""), style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
    }
}

private fun kindLabel(kind: String) = when (kind) {
    "local" -> "本地处理"
    "error" -> "请求失败"
    "invalid" -> "输出无效"
    "blocked" -> "已拦截"
    else -> kind
}

@Composable
private fun StepDetail(runId: String, st: StepRecord, logger: RunLogger, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val image by produceState<Bitmap?>(null, st.image) {
        value = withContext(Dispatchers.IO) { logger.loadStepImage(runId, st.image) }
    }
    var showElements by remember { mutableStateOf(false) }
    val small = MaterialTheme.typography.bodySmall
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        OutlinedButton(onClick = onClose) { Text("返回") }
        Text("第 ${st.n} 步 · ${formatTime(st.time)} · ${kindLabel(st.kind)}", style = MaterialTheme.typography.titleSmall)
        Text("前台：${st.pkg ?: "未知"}", style = small)
        if (st.brief.isNotEmpty()) Text("动作：${st.brief}" + if (st.rewardDone) "（记一次领取）" else "", style = small)
        if (st.observation.isNotEmpty()) Text("AI 看到：${st.observation}", style = small)
        if (st.reason.isNotEmpty()) Text("AI 理由：${st.reason}", style = small)
        Text("结果：${st.result}", style = small)
        if (st.feedback.isNotEmpty()) Text("本回合带给 AI 的程序反馈：\n" + st.feedback.joinToString("\n") { "- $it" }, style = small)
        if (st.latencyMs > 0) Text("耗时 ${st.latencyMs}ms · token ${st.tokensIn}+${st.tokensOut}", style = small)
        if (st.raw.isNotEmpty()) Text("模型原始输出：\n${st.raw}", style = small)
        if (st.elements.isNotEmpty()) {
            TextButton(onClick = { showElements = !showElements }) { Text(if (showElements) "收起元素清单" else "展开发给 AI 的元素清单") }
            if (showElements) Text(st.elements, style = small)
        }
        Text("截图（红圈 = 本步点击位置）", style = small)
        ProbeImage(image)
    }
}

private fun share(ctx: Context, file: File) {
    runCatching {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("application/zip")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(Intent.createChooser(send, "导出日志 ${file.name}"))
    }.onFailure {
        Toast.makeText(ctx, "分享失败：${it.message}", Toast.LENGTH_LONG).show()
    }
}

@Composable
private fun DailyReport(version: Int) {
    val ctx = LocalContext.current
    val prefs = remember { com.autocoin.assistant.data.Prefs(ctx) }
    val days = remember(version) { prefs.dailyHistory().reversed() }
    val c = prefs.costParams
    val crashes = remember(version) { RunLogger.get(ctx).crashCount() }
    LazyColumn(contentPadding = PaddingValues(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!c.configured) {
            item { Text("⚠ 还没填模型单价，费用显示为 0。到【配置】→ 对账参数填写。", style = MaterialTheme.typography.bodySmall) }
        }
        if (crashes > 0) {
            item { Text("⚠ 有 $crashes 条崩溃记录，导出日志时会一起带上，请发给开发者。", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
        if (days.isEmpty()) item { Text("还没有数据。", style = MaterialTheme.typography.bodySmall) }
        items(days, key = { it.day }) { d ->
            val cost = c.cost(d)
            val inc = c.income(d)
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(d.day, style = MaterialTheme.typography.titleSmall)
                    Text("调用 ${d.calls} 次 · token ${d.tokensIn + d.tokensOut}（输入 ${d.tokensIn} / 输出 ${d.tokensOut}" + (if (d.tokensCached > 0) " / 其中缓存命中 ${d.tokensCached}" else "") + "）", style = MaterialTheme.typography.bodySmall)
                    Text("领取 ${d.rewards} 次 · 约 ${d.coins} 金币" + if (d.rewards > 0) " · 每次领取 ${"%.1f".format(d.calls.toDouble() / d.rewards)} 次调用" else "", style = MaterialTheme.typography.bodySmall)
                    Text(
                        "费用 ≈ ¥${"%.2f".format(cost)} · 收益 ≈ ¥${"%.2f".format(inc)} · 差额 ${if (inc - cost >= 0) "+" else ""}${"%.2f".format(inc - cost)}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (inc - cost < 0 && c.configured) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    )
                    if (d.swipeSec > 0) Text("刷视频有效观看 ${d.swipeSec / 60} 分 ${d.swipeSec % 60} 秒", style = MaterialTheme.typography.bodySmall)
                    // v1.1：按 App 分开，看哪个 App / 项目性价比低
                    d.apps.entries.sortedByDescending { c.income(it.value) - c.cost(it.value) }.forEach { (pkg, a) ->
                        val ac = c.cost(a)
                        val ai = c.income(a)
                        Text(
                            "· ${com.autocoin.assistant.data.AppCatalog.label(ctx, pkg)}：调用 ${a.calls} · 领取 ${a.rewards}" +
                                (if (a.swipeSec > 0) " · 刷视频 ${a.swipeSec / 60} 分" else "") +
                                " · ¥${"%.2f".format(ac)} → ¥${"%.2f".format(ai)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (c.configured && ai < ac) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
