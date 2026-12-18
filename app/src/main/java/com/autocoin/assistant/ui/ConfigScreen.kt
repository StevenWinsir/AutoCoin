package com.autocoin.assistant.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.autocoin.assistant.ai.ConnectionTest
import com.autocoin.assistant.ai.Prompts
import com.autocoin.assistant.data.AppCatalog
import com.autocoin.assistant.data.AppEntry
import com.autocoin.assistant.data.AppTask
import com.autocoin.assistant.data.ConfigIO
import com.autocoin.assistant.data.Prefs
import com.autocoin.assistant.data.TaskItem
import com.autocoin.assistant.data.swipeBeforeAi
import com.autocoin.assistant.data.swipeFirst
import com.autocoin.assistant.data.taskList
import com.autocoin.assistant.data.withTaskList
import com.autocoin.assistant.service.AutoAccessibilityService
import com.autocoin.assistant.service.RunState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ConfigScreen() {
    val ctx = LocalContext.current
    val prefs = remember { Prefs(ctx) }
    val svc by AutoAccessibilityService.instance.collectAsStateWithLifecycle()
    val task by RunState.task.collectAsStateWithLifecycle()
    var selected by remember { mutableStateOf(prefs.selectedApps) }
    var tasksVersion by remember { mutableIntStateOf(0) }
    // 导入配置后递增，让各分区重新读取（它们只在首次显示时读一次 Prefs）
    var importVersion by remember { mutableIntStateOf(0) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var editingSystem by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var showPicker by rememberSaveable { mutableStateOf(false) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    val apps by produceState(initialValue = emptyList<AppEntry>()) {
        value = withContext(Dispatchers.IO) { AppCatalog.launchableApps(ctx) }
    }
    val labels = remember(apps) { apps.associate { it.pkg to it.label } }
    val filtered = remember(apps, query) {
        if (query.isBlank()) apps else apps.filter { it.label.contains(query, true) || it.pkg.contains(query, true) }
    }

    fun labelOf(pkg: String) = labels[pkg] ?: AppCatalog.label(ctx, pkg)

    fun toggle(pkg: String) {
        selected = if (pkg in selected) selected - pkg else selected + pkg
        prefs.selectedApps = selected
    }

    editing?.let { pkg ->
        AppTaskEditor(
            prefs = prefs,
            pkg = pkg,
            label = labelOf(pkg),
            canRun = svc != null && task == null,
            onClose = {
                editing = null
                tasksVersion++
            },
        )
        return
    }
    if (editingSystem) {
        SystemPromptEditor(prefs) { editingSystem = false }
        return
    }

    val week = remember(tasksVersion) { prefs.appWeekStats() }
    val cp = prefs.costParams
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item { key(importVersion) { ModelSection(prefs) } }
        item { HorizontalDivider() }
        item {
            Text("目标 App（${selected.size}）", style = MaterialTheme.typography.titleMedium)
            Text(
                "▶ 开始后按列表顺序轮转所有已启用的 App。每个 App 要做哪些任务、先做哪个、任务在 App 里叫什么，在「任务」里设置；" +
                    "“近 7 天”是这个 App 的费用和金币估算，性价比低的项目可以直接关掉。",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        val order = selected.filter { prefs.task(it).enabled }
        items(selected, key = { "sel_$it" }) { pkg ->
            val t = remember(pkg, tasksVersion) { prefs.task(pkg) }
            Column(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        val n = order.indexOf(pkg)
                        Text((if (n >= 0) "${n + 1}. " else "（停用）") + labelOf(pkg), style = MaterialTheme.typography.titleSmall)
                        Text(
                            pkg + (if (t.prompt.isBlank()) (if (Prompts.presetFor(pkg) != null) " · 内置预设提示词" else " · 通用模板") else " · 自定义提示词"),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text("项目：" + projectsText(t), style = MaterialTheme.typography.bodySmall)
                        if (t.hasAi) {
                            Text(
                                "每次上限：${t.maxMinutes} 分钟 / ${t.maxSteps} 步 / " + if (t.maxRewards > 0) "领取 ${t.maxRewards} 次" else "领取不限",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        week[pkg]?.let { a -> Text("近 7 天：" + valueText(a, cp), style = MaterialTheme.typography.bodySmall) }
                    }
                    Switch(checked = t.enabled, onCheckedChange = { on ->
                        prefs.saveTask(t.copy(enabled = on))
                        tasksVersion++
                    })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { editing = pkg }) { Text("任务") }
                    TextButton(enabled = selected.firstOrNull() != pkg, onClick = {
                        prefs.moveUp(pkg)
                        selected = prefs.selectedApps
                    }) { Text("上移") }
                    TextButton(
                        enabled = svc != null && task == null,
                        onClick = { svc?.let { s -> s.runTask("启动测试") { s.launchSelfTest(listOf(pkg)) } } },
                    ) { Text("测试启动") }
                    TextButton(onClick = { toggle(pkg) }) { Text("移除") }
                }
            }
        }
        item {
            OutlinedButton(onClick = { showPicker = !showPicker }) { Text(if (showPicker) "收起应用列表" else "＋ 添加 App") }
        }
        if (showPicker) {
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("搜索已安装应用（名称或包名）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (apps.isEmpty()) Text("正在读取应用列表…", style = MaterialTheme.typography.bodySmall)
            }
            items(filtered, key = { it.pkg }) { app ->
                Row(
                    Modifier.fillMaxWidth().clickable { toggle(app.pkg) }.padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = app.pkg in selected, onCheckedChange = { toggle(app.pkg) })
                    Column {
                        Text(app.label + if (app.pkg in AppCatalog.KNOWN) "  ★" else "")
                        Text(app.pkg, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        item { HorizontalDivider() }
        item(key = "revisit") { key(importVersion) { RevisitSection(prefs) } }
        item { HorizontalDivider() }
        item(key = "schedule") { key(importVersion) { ScheduleSection(prefs) } }
        item { HorizontalDivider() }
        item(key = "cost") { key(importVersion) { CostSection(prefs) } }
        item { HorizontalDivider() }
        item(key = "import_export") {
            ImportExportSection(prefs, onImported = {
                selected = prefs.selectedApps
                tasksVersion++
                importVersion++
            })
        }
        item { HorizontalDivider() }
        item {
            TextButton(onClick = { showAdvanced = !showAdvanced }) { Text(if (showAdvanced) "收起高级设置" else "高级设置 ▾") }
        }
        if (showAdvanced) item { key(importVersion) { AdvancedSection(prefs, onEditSystem = { editingSystem = true }) } }
    }
}

@Composable
private fun ModelSection(prefs: Prefs) {
    var base by remember { mutableStateOf(prefs.baseUrl) }
    var key by remember { mutableStateOf(prefs.apiKey) }
    var model by remember { mutableStateOf(prefs.model) }
    var showKey by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("模型（OpenAI 兼容接口）", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = base,
            onValueChange = {
                base = it
                prefs.baseUrl = it
                prefs.resetCompat()
            },
            label = { Text("Base URL（一般以 /v1 结尾）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = key,
            onValueChange = {
                key = it
                prefs.apiKey = it
            },
            label = { Text("API Key（只存本机）") },
            singleLine = true,
            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = { TextButton(onClick = { showKey = !showKey }) { Text(if (showKey) "隐藏" else "显示") } },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = model,
            onValueChange = {
                model = it
                prefs.model = it
                prefs.resetCompat()
            },
            label = { Text("模型名（必须支持图片输入）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (base.trim().startsWith("http://")) {
            Text("⚠ 使用 http:// 时 Key 和截图会明文传输，只建议在局域网内使用。", style = MaterialTheme.typography.bodySmall)
        }
        Button(
            enabled = !testing,
            onClick = {
                testing = true
                result = "测试中…"
                scope.launch {
                    result = runCatching { ConnectionTest.run(prefs) }.getOrElse { "❌ ${it.javaClass.simpleName} ${it.message}" }
                    testing = false
                }
            },
        ) { Text(if (testing) "测试中…" else "测试连接（含识图）") }
        result?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun AdvancedSection(prefs: Prefs, onEditSystem: () -> Unit) {
    var longEdge by remember { mutableIntStateOf(prefs.longEdge) }
    var drawMarks by remember { mutableStateOf(prefs.drawMarksForAi) }
    var deny by remember { mutableStateOf(prefs.denyWords) }
    var allow by remember { mutableStateOf(prefs.allowPhrases) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("截图长边（像素）", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(960, 1280, 1600).forEach { v ->
                FilterChip(selected = longEdge == v, onClick = {
                    longEdge = v
                    prefs.longEdge = v
                }, label = { Text("$v") })
            }
        }
        Text("越大越清晰（小“×”更容易看清），但上传数据和 token 也越多。", style = MaterialTheme.typography.bodySmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("发给 AI 的截图画编号框")
                Text("默认关：编号框会遮挡画面，弹窗下面的元素也会被框到。", style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = drawMarks, onCheckedChange = {
                drawMarks = it
                prefs.drawMarksForAi = it
            })
        }
        SwitchRow("等待时读界面倒计时", "按屏幕上“xx秒后可领”的文字精确等待，显示“已成功领取”立即结束；读不到时按模型秒数从截图时刻起算。", prefs.countdownWatch) { prefs.countdownWatch = it }
        NumberField("每日模型调用上限（次；达到后暂停）", prefs.dailyCallLimit.toString()) { it.toIntOrNull()?.let { v -> prefs.dailyCallLimit = v.coerceAtLeast(1) } }
        NumberField("每日 token 上限（0 = 不限；达到后暂停）", prefs.dailyTokenLimit.toString()) { it.toLongOrNull()?.let { v -> prefs.dailyTokenLimit = v.coerceAtLeast(0) } }
        NumberField("动作后等待（秒）", (prefs.actionWaitMs / 1000.0).toString()) { it.toDoubleOrNull()?.let { v -> prefs.actionWaitMs = (v * 1000).toLong().coerceIn(500, 10_000) } }
        NumberField("启动 App 后等待（秒）", (prefs.launchWaitMs / 1000).toString()) { it.toIntOrNull()?.let { v -> prefs.launchWaitMs = v.coerceIn(2, 30) * 1000L } }
        NumberField("单次等待上限（秒）", prefs.maxWaitSec.toString()) { it.toIntOrNull()?.let { v -> prefs.maxWaitSec = v.coerceIn(5, 90) } }
        NumberField("温度（0–1）", prefs.temperature.toString()) { it.toFloatOrNull()?.let { v -> prefs.temperature = v.coerceIn(0f, 1f) } }
        NumberField("输出上限（token，推理模型需调大）", prefs.maxOutputTokens.toString()) { it.toIntOrNull()?.let { v -> prefs.maxOutputTokens = v.coerceIn(200, 16_000) } }
        OutlinedTextField(
            value = deny,
            onValueChange = {
                deny = it
                prefs.denyWords = it
            },
            label = { Text("禁点词（逗号分隔；目标文字含这些词就拦截）") },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = allow,
            onValueChange = {
                allow = it
                prefs.allowPhrases = it
            },
            label = { Text("放行短语（目标文字含这些短语时不拦截）") },
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onEditSystem) { Text("编辑系统提示词") }
            TextButton(onClick = {
                deny = Prefs.DEFAULT_DENY
                allow = Prefs.DEFAULT_ALLOW
                prefs.denyWords = deny
                prefs.allowPhrases = allow
            }) { Text("禁点词恢复默认") }
        }
    }
}

@Composable
private fun NumberField(label: String, initial: String, onValid: (String) -> Unit) {
    var v by remember { mutableStateOf(initial) }
    OutlinedTextField(
        value = v,
        onValueChange = {
            v = it
            onValid(it.trim())
        },
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun AppTaskEditor(prefs: Prefs, pkg: String, label: String, canRun: Boolean, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val original = remember(pkg) { prefs.task(pkg) }
    val defaultPrompt = remember(pkg) { Prompts.presetFor(pkg) ?: Prompts.genericTask(label) }
    var prompt by remember(pkg) { mutableStateOf(original.prompt.ifBlank { defaultPrompt }) }
    var enabled by remember(pkg) { mutableStateOf(original.enabled) }
    var maxMin by remember(pkg) { mutableStateOf(original.maxMinutes.toString()) }
    var maxSteps by remember(pkg) { mutableStateOf(original.maxSteps.toString()) }
    var extra by remember(pkg) { mutableStateOf(original.extraPkgs) }
    var maxRewards by remember(pkg) { mutableStateOf(original.maxRewards.toString()) }
    var coins by remember(pkg) { mutableStateOf(original.coinsPerReward.toString()) }
    // v1.3：任务清单（顺序 = 优先级；内置三项的开关就是 doAds / doBox / doSwipe）
    var items by remember(pkg) { mutableStateOf(original.taskList()) }
    val doAds = items.any { it.id == TaskItem.ADS && it.enabled }
    val doBox = items.any { it.id == TaskItem.BOX && it.enabled }
    val doSwipe = items.any { it.id == TaskItem.SWIPE && it.enabled }
    val doCustom = items.any { it.isCustom && it.enabled && it.name.isNotBlank() }
    val doAi = doAds || doBox || doCustom
    var revisit by remember(pkg) { mutableStateOf(original.revisit) }
    var cooldown by remember(pkg) { mutableStateOf(original.cooldownMin.toString()) }
    var swipeMin by remember(pkg) { mutableStateOf(original.swipeMinutes.toString()) }
    var swipeLo by remember(pkg) { mutableStateOf(original.swipeMinSec.toString()) }
    var swipeHi by remember(pkg) { mutableStateOf(original.swipeMaxSec.toString()) }
    var swipeCoins by remember(pkg) { mutableStateOf(original.swipeCoinsPerMin.toString()) }
    var swipePrompt by remember(pkg) { mutableStateOf(original.swipePrompt.ifBlank { Prompts.DEFAULT_SWIPE_ENTRY }) }
    var minAd by remember(pkg) { mutableStateOf(original.minAdCoins.toString()) }
    var minBox by remember(pkg) { mutableStateOf(original.minBoxCoins.toString()) }
    var minSwipe by remember(pkg) { mutableStateOf(original.minSwipeCoinsPerMin.toString()) }

    fun save(): AppTask {
        val t = AppTask(
            pkg = pkg,
            enabled = enabled,
            // 与默认相同就存空，这样以后内置预设更新时自动生效
            prompt = if (prompt.trim() == defaultPrompt.trim()) "" else prompt.trim(),
            maxMinutes = maxMin.toIntOrNull()?.coerceIn(1, 240) ?: original.maxMinutes,
            maxSteps = maxSteps.toIntOrNull()?.coerceIn(10, 2000) ?: original.maxSteps,
            extraPkgs = extra.trim(),
            maxRewards = maxRewards.toIntOrNull()?.coerceIn(0, 500) ?: original.maxRewards,
            coinsPerReward = coins.toIntOrNull()?.coerceIn(0, 1_000_000) ?: original.coinsPerReward,
            doAds = doAds,
            doBox = doBox,
            doSwipe = doSwipe,
            revisit = revisit,
            cooldownMin = cooldown.toIntOrNull()?.coerceIn(0, 600) ?: original.cooldownMin,
            swipeMinutes = swipeMin.toIntOrNull()?.coerceIn(1, 600) ?: original.swipeMinutes,
            swipeMinSec = (swipeLo.toIntOrNull() ?: original.swipeMinSec).coerceIn(3, 120),
            swipeMaxSec = maxOf((swipeHi.toIntOrNull() ?: original.swipeMaxSec).coerceIn(3, 180), (swipeLo.toIntOrNull() ?: original.swipeMinSec).coerceIn(3, 120)),
            swipeCoinsPerMin = swipeCoins.toIntOrNull()?.coerceIn(0, 1_000_000) ?: original.swipeCoinsPerMin,
            swipePrompt = if (swipePrompt.trim() == Prompts.DEFAULT_SWIPE_ENTRY) "" else swipePrompt.trim(),
            minAdCoins = minAd.toIntOrNull()?.coerceIn(0, 1_000_000) ?: original.minAdCoins,
            minBoxCoins = minBox.toIntOrNull()?.coerceIn(0, 1_000_000) ?: original.minBoxCoins,
            minSwipeCoinsPerMin = minSwipe.toIntOrNull()?.coerceIn(0, 1_000_000) ?: original.minSwipeCoinsPerMin,
        ).withTaskList(items)
        prefs.saveTask(t)
        return t
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onClose) { Text("返回") }
            Button(onClick = {
                save()
                onClose()
            }) { Text("保存") }
            Button(enabled = canRun, onClick = {
                save()
                AutoAccessibilityService.instance.value?.startAgent(pkg)
                onClose()
            }) { Text("保存并运行") }
        }
        Text("$label 的任务", style = MaterialTheme.typography.titleMedium)
        Text(pkg, style = MaterialTheme.typography.bodySmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("启用", Modifier.weight(1f))
            Switch(checked = enabled, onCheckedChange = { enabled = it })
        }
        HorizontalDivider()
        Text("任务清单（从上到下 = 优先级）", style = MaterialTheme.typography.titleSmall)
        Text(
            "勾选决定做不做，↑↓ 调整先后。每一项可以填它在这个 App 里的真实名字和要点的按钮（点「名称」展开），" +
                "AI 会按名字精准去找，找不到时会往下滑着找，不容易漏。App 里还有别的领金币任务（如“看短剧领金币”“签到”），用「＋ 添加其他任务」加进来。" +
                "提示词只管怎么做，性价比低的任务直接关掉（配置页 App 列表里有近 7 天的费用和金币估算）。",
            style = MaterialTheme.typography.bodySmall,
        )
        TaskListEditor(items, swipeMinutes = swipeMin.toIntOrNull() ?: original.swipeMinutes) { items = it }
        if (!doAi && !doSwipe) Text("⚠ 一个任务都没选，轮转时会跳过这个 App。", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        if (doAds || doBox || doSwipe) {
            Text("单次奖励金币下限（0 = 不限）", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (doAds) {
                    OutlinedTextField(
                        value = minAd,
                        onValueChange = { minAd = it.filter(Char::isDigit).take(6) },
                        label = { Text("看广告每次至少") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }
                if (doBox) {
                    OutlinedTextField(
                        value = minBox,
                        onValueChange = { minBox = it.filter(Char::isDigit).take(6) },
                        label = { Text("开宝箱每次至少") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }
                if (doSwipe) {
                    OutlinedTextField(
                        value = minSwipe,
                        onValueChange = { minSwipe = it.filter(Char::isDigit).take(6) },
                        label = { Text("刷视频每分钟至少") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            Text(
                "看广告 / 开宝箱：弹窗上写明这次只给多少金币（如“再看一个视频额外获得18金币”）且低于下限的，AI 直接放弃不看；" +
                    "到账的金币连续 2 次低于下限，今天就不再做这一项（另一项照做）。写着“最高xx金币”的照常做。\n" +
                    "刷视频：金币是边看边连续发的，所以按“每分钟”算——开始和约 3 分钟后各读一次挂件上的金币数，低于下限今天不再刷（多 1~2 次模型调用）。",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (doAi) {
            CheckRow("冷却后再来", "模型做完时读出屏幕上的倒计时（如 18:02），程序本地计时，到点再回来做；等待期间不耗 token。模型说“明日再来”就今天不再回来", revisit) { revisit = it }
            if (revisit) {
                OutlinedTextField(
                    value = cooldown,
                    onValueChange = { cooldown = it.filter(Char::isDigit).take(3) },
                    label = { Text("固定冷却分钟（0 = 按模型读到的倒计时）") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        if (doSwipe) {
            Text("刷视频", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = swipeMin,
                    onValueChange = { swipeMin = it.filter(Char::isDigit).take(3) },
                    label = { Text("每天刷几分钟") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = swipeLo,
                    onValueChange = { swipeLo = it.filter(Char::isDigit).take(3) },
                    label = { Text("每个最少秒") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = swipeHi,
                    onValueChange = { swipeHi = it.filter(Char::isDigit).take(3) },
                    label = { Text("每个最多秒") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                "每个视频随机看“最少~最多”秒再上滑，最多秒是硬上限（建议 15~30）。金币圈连续 6 秒不动（广告、直播、图文）提前划走；" +
                    "过了最少秒后圈停 3 秒或视频重播了也划走。连续 4 个视频都不动会问一次 AI，两次确认“画面正常但金币不涨”就今天不再刷；" +
                    "要体验第三方 App 才给金币时不点，歇 30 分钟再刷。刷视频优先安排在看广告的冷却空档里。",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedTextField(
                value = swipeCoins,
                onValueChange = { swipeCoins = it.filter(Char::isDigit).take(6) },
                label = { Text("刷视频每分钟约多少金币（对账用，0 = 不统计）") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = swipePrompt,
                onValueChange = { swipePrompt = it },
                label = { Text("怎么进入刷视频的页面（AI 迷路时用）") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        HorizontalDivider()
        Text(
            "任务提示词：告诉 AI 入口在哪、点什么、弹窗怎么处理、什么时候算完成。出问题时先看日志截图，再改这里。",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(
            value = prompt,
            onValueChange = { prompt = it },
            label = { Text("任务提示词") },
            minLines = 10,
            modifier = Modifier.fillMaxWidth(),
        )
        TextButton(onClick = { prompt = defaultPrompt }) {
            Text(if (Prompts.presetFor(pkg) != null) "恢复内置预设" else "恢复通用模板")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = maxMin,
                onValueChange = { maxMin = it.filter(Char::isDigit).take(3) },
                label = { Text("最长分钟") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = maxSteps,
                onValueChange = { maxSteps = it.filter(Char::isDigit).take(4) },
                label = { Text("最多步数") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = maxRewards,
                onValueChange = { maxRewards = it.filter(Char::isDigit).take(3) },
                label = { Text("最多领取") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
            )
        }
        Text(
            "三个上限任一达到，就结束这个 App、轮到下一个。“最多领取”填 0 表示不限（像喜番这种可以一直“再看1个”的 App，建议填 20 左右，留时间给其他 App）。",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(
            value = coins,
            onValueChange = { coins = it.filter(Char::isDigit).take(7) },
            label = { Text("每次领取约多少金币（对账用，0 = 不统计）") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = extra,
            onValueChange = { extra = it },
            label = { Text("额外允许的包名（逗号分隔，一般留空）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            "运行中如果前台变成别的 App（应用商店、浏览器等），程序会自动返回；广告若以独立包名展示且被误判，把日志里看到的包名填到这里。",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/** v1.3：任务清单编辑：勾选、上移 / 下移、展开填真实名字 / 按钮 / 补充说明、添加 / 删除其他任务。 */
@Composable
private fun TaskListEditor(items: List<TaskItem>, swipeMinutes: Int, onChange: (List<TaskItem>) -> Unit) {
    var expanded by remember { mutableStateOf(setOf<String>()) }
    fun update(id: String, f: (TaskItem) -> TaskItem) = onChange(items.map { if (it.id == id) f(it) else it })
    fun move(i: Int, d: Int) {
        val j = i + d
        if (j !in items.indices) return
        val l = items.toMutableList()
        val t = l[i]
        l[i] = l[j]
        l[j] = t
        onChange(l)
    }
    val swipeFirst = swipeBeforeAi(items)
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        items.forEachIndexed { i, t ->
            val open = t.id in expanded
            Column(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().clickable { update(t.id) { it.copy(enabled = !it.enabled) } }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = t.enabled, onCheckedChange = { on -> update(t.id) { it.copy(enabled = on) } })
                    Column(Modifier.weight(1f)) {
                        Text("${i + 1}. ${t.title}" + if (t.isCustom) "（其他任务）" else "")
                        Text(taskItemHint(t, swipeMinutes, swipeFirst), style = MaterialTheme.typography.bodySmall)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(enabled = i > 0, onClick = { move(i, -1) }) { Text("↑ 上移") }
                    TextButton(enabled = i < items.size - 1, onClick = { move(i, 1) }) { Text("↓ 下移") }
                    TextButton(onClick = { expanded = if (open) expanded - t.id else expanded + t.id }) {
                        Text(if (open) "收起" else if (t.id == TaskItem.SWIPE) "说明" else "名称 / 按钮")
                    }
                    if (t.isCustom) TextButton(onClick = { onChange(items.filter { it.id != t.id }) }) { Text("删除") }
                }
                if (open) {
                    if (t.id == TaskItem.SWIPE) {
                        Text(
                            "刷视频由程序本地上滑完成，不需要填名字；怎么进入视频流在下面「刷视频」一节里写。\n" +
                                "排在所有 AI 任务前面 = 先把每天的刷视频时间刷完，再做 AI 任务；排在后面（默认）= 在 AI 任务冷却的空档里刷。",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(start = 12.dp, bottom = 6.dp),
                        )
                    } else {
                        Column(Modifier.padding(start = 12.dp, bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            OutlinedTextField(
                                value = t.name,
                                onValueChange = { v -> update(t.id) { it.copy(name = v) } },
                                label = { Text(if (t.isCustom) "任务在 App 里的名字（必填）" else "任务在 App 里的名字（可空）") },
                                placeholder = { Text(namePlaceholder(t)) },
                                supportingText = { Text("照抄 App 里显示的文字；有几种叫法用 / 分隔") },
                                isError = t.isCustom && t.name.isBlank(),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = t.button,
                                onValueChange = { v -> update(t.id) { it.copy(button = v) } },
                                label = { Text(if (t.id == TaskItem.BOX) "宝箱弹窗里要点的按钮（可空）" else "任务右侧要点的按钮（可空）") },
                                placeholder = { Text(if (t.id == TaskItem.BOX) "例：看视频最高领金币" else "例：去观看") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = t.note,
                                onValueChange = { v -> update(t.id) { it.copy(note = v) } },
                                label = { Text("补充说明（可空）") },
                                placeholder = { Text("例：在页面中部“日常任务”里；做完会显示“明日再来”") },
                                minLines = 2,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
        OutlinedButton(onClick = {
            val id = TaskItem.newCustomId(items)
            onChange(items + TaskItem(id))
            expanded = expanded + id
        }) { Text("＋ 添加其他任务") }
        if (items.any { it.isCustom && it.name.isBlank() }) {
            Text("名字没填的其他任务不会保存。", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun namePlaceholder(t: TaskItem): String = when (t.id) {
    TaskItem.ADS -> "例：看广告赚金币 / 看视频赚金币"
    TaskItem.BOX -> "例：开宝箱得金币"
    else -> "例：看短剧领金币"
}

private fun taskItemHint(t: TaskItem, swipeMinutes: Int, swipeFirst: Boolean): String = when (t.id) {
    TaskItem.SWIPE -> "本地上滑，几乎不调模型 · 每天 $swipeMinutes 分钟 · " + if (swipeFirst) "先刷完再做 AI 任务" else "在 AI 任务冷却空档里刷"
    else -> {
        val base = when (t.id) {
            TaskItem.ADS -> "AI 做“看广告 / 看视频领金币”任务"
            TaskItem.BOX -> "AI 开赚钱页的浮动宝箱"
            else -> "AI 按名字找到并完成"
        }
        val names = t.names()
        when {
            t.isCustom && names.isEmpty() -> "$base · 请先点「名称 / 按钮」填任务名字"
            names.isEmpty() && t.button.isBlank() -> "$base · 按提示词说明找"
            else -> base + " · " + listOfNotNull(
                names.takeIf { it.isNotEmpty() }?.joinToString(" / ") { "「$it」" },
                t.button.takeIf { it.isNotBlank() }?.let { "点「$it」" },
            ).joinToString(" → ")
        }
    }
}

@Composable
private fun SystemPromptEditor(prefs: Prefs, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    var text by remember { mutableStateOf(prefs.effectiveSystemPrompt) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onClose) { Text("返回") }
            Button(onClick = {
                prefs.systemPrompt = if (text.trim() == Prompts.DEFAULT_SYSTEM) "" else text.trim()
                onClose()
            }) { Text("保存") }
            TextButton(onClick = { text = Prompts.DEFAULT_SYSTEM }) { Text("恢复默认") }
        }
        Text("系统提示词（所有 App 通用：坐标约定、动作列表、广告常识、禁止事项、输出格式）", style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(value = text, onValueChange = { text = it }, minLines = 16, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun SwitchRow(title: String, desc: String, initial: Boolean, onChange: (Boolean) -> Unit) {
    var on by remember { mutableStateOf(initial) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title)
            Text(desc, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = on, onCheckedChange = {
            on = it
            onChange(it)
        })
    }
}

@Composable
private fun CheckRow(title: String, desc: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Column(Modifier.weight(1f)) {
            Text(title)
            Text(desc, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** 按任务清单的顺序（优先级）列出启用的任务。 */
private fun projectsText(t: AppTask): String {
    val l = t.taskList().filter { it.enabled && (it.isBuiltIn || it.name.isNotBlank()) }.map {
        when (it.id) {
            TaskItem.ADS -> "看广告" + (if (it.name.isNotBlank()) "「${it.names().first()}」" else "") + if (t.minAdCoins > 0) "≥${t.minAdCoins}" else ""
            TaskItem.BOX -> "宝箱" + if (t.minBoxCoins > 0) "≥${t.minBoxCoins}" else ""
            TaskItem.SWIPE -> "刷视频 ${t.swipeMinutes} 分钟/天" + if (t.minSwipeCoinsPerMin > 0) "（≥${t.minSwipeCoinsPerMin}/分）" else ""
            else -> "「${it.title}」"
        }
    }
    if (l.isEmpty()) return "（都没选，会跳过）"
    return l.joinToString(" → ") + (if (t.swipeFirst()) " · 先刷视频" else "") + if (t.hasAi && t.revisit) " · 冷却后再来" else ""
}

private fun valueText(a: com.autocoin.assistant.data.AppStat, cp: com.autocoin.assistant.data.CostParams): String {
    val base = "调用 ${a.calls} 次 · 金币 ${a.coins}" + if (a.swipeSec > 0) " · 刷视频有效 ${a.swipeSec / 60} 分钟" else ""
    if (!cp.configured) return base
    val cost = cp.cost(a)
    val inc = cp.income(a)
    return "$base · 费用 ¥${"%.2f".format(cost)} / 收益 ¥${"%.2f".format(inc)}" + if (cost > 0.005) "（${"%.1f".format(inc / cost)} 倍）" else ""
}

@Composable
private fun RevisitSection(prefs: Prefs) {
    var until by remember { mutableStateOf(prefs.revisitUntil) }
    val valid = ConfigIO.parseTime(until) != null
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SwitchRow(
            "冷却后再轮转",
            "抖音这类“看完要等 20 分钟”的任务：模型做完时读出倒计时，程序记下几点再来。中间先做别的 App、刷视频，" +
                "都没有就回桌面空闲等待（不截图、不调模型），到点再打开。单个 App 的开关在「任务」里。",
            prefs.revisitEnabled,
        ) { prefs.revisitEnabled = it }
        OutlinedTextField(
            value = until,
            onValueChange = {
                until = it
                if (ConfigIO.parseTime(it) != null) prefs.revisitUntil = it.trim().replace('：', ':')
            },
            label = { Text("每天最晚到（之后不再回来，如 22:30）") },
            isError = !valid,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        SwitchRow(
            "运行期间保持亮屏",
            "冷却等待时屏幕会变暗但不锁屏，否则锁屏后到点没法继续。建议插电。你按电源键锁屏的话，解锁后会接着做。",
            prefs.keepScreenOn,
        ) { prefs.keepScreenOn = it }
    }
}

@Composable
private fun ScheduleSection(prefs: Prefs) {
    var on by remember { mutableStateOf(prefs.scheduleEnabled) }
    var time by remember { mutableStateOf(prefs.scheduleTime) }
    val valid = ConfigIO.parseTime(time) != null
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("每日定时开始", style = MaterialTheme.typography.titleMedium)
                Text(
                    "到点自动开始轮转（今天只自动开始一次）。无障碍不能解锁屏幕：到点时屏幕需亮着并已解锁，" +
                        "否则等你解锁后再开始（最多顺延 6 小时）。建议插电，并在开发者选项打开“充电时保持唤醒”。",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(checked = on, enabled = valid, onCheckedChange = {
                on = it
                prefs.scheduleEnabled = it
            })
        }
        OutlinedTextField(
            value = time,
            onValueChange = {
                time = it
                if (ConfigIO.parseTime(it) != null) prefs.scheduleTime = it.trim().replace('：', ':')
            },
            label = { Text("时间（24 小时制，如 08:30）") },
            isError = !valid,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun CostSection(prefs: Prefs) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("对账参数", style = MaterialTheme.typography.titleMedium)
        Text(
            "填上后，运行页和日志页“对账”会估算每天的模型费用和金币收益。单价看你的模型服务商价格页；" +
                "每个 App 每次领取多少金币，在该 App 的「任务」里填。",
            style = MaterialTheme.typography.bodySmall,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                NumberField("输入单价（元/百万 token）", fmt(prefs.priceInPerM)) { it.toDoubleOrNull()?.let { v -> prefs.priceInPerM = v.coerceAtLeast(0.0) } }
            }
            Column(Modifier.weight(1f)) {
                NumberField("输出单价（元/百万 token）", fmt(prefs.priceOutPerM)) { it.toDoubleOrNull()?.let { v -> prefs.priceOutPerM = v.coerceAtLeast(0.0) } }
            }
        }
        NumberField("多少金币 = 1 元", prefs.coinsPerYuan.toString()) { it.toIntOrNull()?.let { v -> prefs.coinsPerYuan = v.coerceAtLeast(1) } }
    }
}

private fun fmt(v: Double) = if (v == 0.0) "0" else v.toBigDecimal().stripTrailingZeros().toPlainString()

@Composable
private fun ImportExportSection(prefs: Prefs, onImported: () -> Unit) {
    val ctx = LocalContext.current
    var withKey by remember { mutableStateOf(false) }
    var showImport by rememberSaveable { mutableStateOf(false) }
    var input by rememberSaveable { mutableStateOf("") }
    var msg by remember { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("配置导入 / 导出", style = MaterialTheme.typography.titleMedium)
        Text(
            "整份配置（模型地址、App 列表与提示词、上限、对账参数等）导出为一段 JSON 文本。换手机、重装或升级正式版前先导出，装好后粘贴导入。",
            style = MaterialTheme.typography.bodySmall,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = withKey, onCheckedChange = { withKey = it })
            Text("包含 API Key（导出的文字发给别人前务必去掉）", style = MaterialTheme.typography.bodySmall)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                val text = ConfigIO.export(prefs, withKey, com.autocoin.assistant.BuildConfig.VERSION_NAME)
                val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("金币助手配置", text))
                val send = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(android.content.Intent.EXTRA_TEXT, text)
                runCatching { ctx.startActivity(android.content.Intent.createChooser(send, "分享配置").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
                msg = "已复制到剪贴板（${text.length} 字）" + if (withKey) "，含 API Key" else "，不含 API Key"
            }) { Text("导出配置") }
            OutlinedButton(onClick = { showImport = !showImport }) { Text(if (showImport) "收起导入" else "导入配置") }
        }
        if (showImport) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                label = { Text("粘贴导出的 JSON") },
                minLines = 4,
                maxLines = 10,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = {
                    val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                    input = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
                }) { Text("从剪贴板粘贴") }
                Button(enabled = input.isNotBlank(), onClick = {
                    msg = runCatching { ConfigIO.apply(prefs, ConfigIO.parse(input)) }
                        .onSuccess {
                            input = ""
                            showImport = false
                            onImported()
                        }
                        .getOrElse { "❌ 导入失败：${it.message}" }
                }) { Text("导入（覆盖文件里有的项）") }
            }
        }
        msg?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}
