package com.autocoin.assistant.log

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.autocoin.assistant.core.ImageMath
import com.autocoin.assistant.model.EventRecord
import com.autocoin.assistant.model.ProbeRecord
import com.autocoin.assistant.model.RunRecord
import com.autocoin.assistant.model.StepRecord
import com.autocoin.assistant.perception.Observation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.autocoin.assistant.BuildConfig
import com.autocoin.assistant.data.Prefs
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 本地日志：
 *  files/logs/probes/<id>/{raw.jpg, marked.jpg, meta.json}  每次采样
 *  files/logs/events/<yyyy-MM-dd>.jsonl                       事件流水
 *  files/logs/runs/<runId>/{run.json, steps.jsonl, s_0001.jpg…} AI 运行（第 2 轮）
 * 清理（第 3 轮）：截图保留 [KEEP_IMAGE_DAYS] 天，运行记录与事件保留 [KEEP_DAYS] 天。
 */
class RunLogger private constructor(private val ctx: Context) {
    private val root = File(ctx.filesDir, "logs")
    private val probesDir = File(root, "probes")
    private val eventsDir = File(root, "events")
    private val runsDir = File(root, "runs")
    private val crashDir = File(root, "crash")
    private val lock = Any()

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** 每次写入后递增，界面据此刷新。 */
    val version = MutableStateFlow(0)

    fun event(type: String, message: String) {
        Log.i(TAG, "[$type] $message")
        val line = json.encodeToString(EventRecord.serializer(), EventRecord(System.currentTimeMillis(), type, message))
        synchronized(lock) {
            eventsDir.mkdirs()
            File(eventsDir, "${day(System.currentTimeMillis())}.jsonl").appendText(line + "\n")
        }
        version.value++
    }

    /** 崩溃记录：同步写文件（进程马上就要结束），同时记一条事件。 */
    fun crash(threadName: String, e: Throwable) {
        val now = System.currentTimeMillis()
        val text = buildString {
            appendLine("time=${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(now))} thread=$threadName")
            appendLine("app=${BuildConfig.VERSION_NAME} android=${android.os.Build.VERSION.RELEASE} device=${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
            append(Log.getStackTraceString(e))
        }
        synchronized(lock) {
            crashDir.mkdirs()
            File(crashDir, "crash_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now))}.txt").writeText(text)
        }
        event("crash", "程序崩溃：${e.javaClass.simpleName} ${e.message?.take(120)}（详情在 crash 目录）")
    }

    fun crashCount(): Int = crashDir.listFiles()?.size ?: 0

    suspend fun saveProbe(obs: Observation, source: String, tag: String?, appLabel: String): ProbeRecord =
        withContext(Dispatchers.IO) {
            val id = "p_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(obs.time))
            val dir = File(probesDir, id).apply { mkdirs() }
            obs.scaled?.let { bmp -> File(dir, RAW).outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 70, it) } }
            obs.marked?.let { bmp -> File(dir, MARKED).outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 80, it) } }
            val record = ProbeRecord(
                id = id,
                time = obs.time,
                source = source,
                pkg = obs.pkg,
                appLabel = appLabel,
                screenW = obs.screenW,
                screenH = obs.screenH,
                screenshotOk = obs.scaled != null,
                screenshotError = obs.shotError,
                black = obs.isBlack,
                darkRatio = obs.darkRatio,
                hash = obs.hash?.let(ImageMath::toHex),
                stats = obs.stats,
                marksCount = obs.marks.size,
                marks = obs.marks,
                shotMs = obs.shotMs,
                nodeMs = obs.nodeMs,
                pageTag = tag,
            )
            File(dir, META).writeText(json.encodeToString(ProbeRecord.serializer(), record))
            event("probe", summary(record))
            record
        }

    fun summary(r: ProbeRecord): String = buildString {
        append("${r.appLabel ?: "?"}(${r.pkg}) ")
        append(if (r.screenshotOk) "截图OK ${r.screenW}x${r.screenH}" else "截图失败:${r.screenshotError}")
        if (r.black) append(" 黑屏")
        append(" 节点=${r.stats.total} 文字=${r.stats.text} 可交互=${r.stats.interactive} 编号=${r.marksCount}")
        if (r.stats.hasWebView) append(" 含WebView")
        append(" 耗时 截图${r.shotMs}ms/节点${r.nodeMs}ms")
    }

    fun listProbes(): List<ProbeRecord> =
        probesDir.listFiles()
            ?.filter { it.isDirectory }
            ?.sortedByDescending { it.name }
            ?.mapNotNull { dir -> readMeta(dir) }
            .orEmpty()

    private fun readMeta(dir: File): ProbeRecord? = runCatching {
        json.decodeFromString(ProbeRecord.serializer(), File(dir, META).readText())
    }.getOrNull()

    fun updateProbe(r: ProbeRecord) {
        val dir = File(probesDir, r.id)
        if (!dir.isDirectory) return
        File(dir, META).writeText(json.encodeToString(ProbeRecord.serializer(), r))
        version.value++
    }

    fun loadBitmap(id: String, marked: Boolean, sample: Int = 1): Bitmap? {
        val f = File(File(probesDir, id), if (marked) MARKED else RAW)
        if (!f.isFile) return null
        return BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    fun recentEvents(limit: Int = 300): List<EventRecord> {
        val files = eventsDir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.name }?.take(2).orEmpty()
        val out = ArrayList<EventRecord>()
        for (f in files) {
            val lines = f.readLines().asReversed()
            for (line in lines) {
                runCatching { json.decodeFromString(EventRecord.serializer(), line) }.getOrNull()?.let { out += it }
                if (out.size >= limit) return out
            }
        }
        return out
    }

    // ---------------- AI 运行 ----------------

    /** 新建一次运行；顺带清理过期日志。 */
    fun startRun(r: RunRecord) {
        synchronized(lock) {
            prune(System.currentTimeMillis())
            val dir = File(runsDir, r.id).apply { mkdirs() }
            File(dir, RUN).writeText(json.encodeToString(RunRecord.serializer(), r))
        }
        version.value++
    }

    /** 删除 7 天前的步骤截图、30 天前的运行记录 / 事件 / 采样。按文件修改时间判断。 */
    private fun prune(now: Long) {
        val imgCut = now - KEEP_IMAGE_DAYS * DAY_MS
        val allCut = now - KEEP_DAYS * DAY_MS
        var removed = 0
        runsDir.listFiles()?.filter { it.isDirectory }?.forEach { d ->
            if (d.lastModified() < allCut) {
                d.deleteRecursively()
                removed++
            } else {
                d.listFiles()?.filter { it.name.endsWith(".jpg") && it.lastModified() < imgCut }?.forEach { it.delete() }
            }
        }
        eventsDir.listFiles()?.filter { it.lastModified() < allCut }?.forEach { it.delete() }
        probesDir.listFiles()?.filter { it.isDirectory && it.lastModified() < allCut }?.forEach { it.deleteRecursively() }
        if (removed > 0) Log.i(TAG, "清理过期运行记录 $removed 个")
    }

    /** 日志占用空间（字节）。 */
    fun sizeBytes(): Long = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun updateRun(r: RunRecord) {
        synchronized(lock) {
            val dir = File(runsDir, r.id)
            if (dir.isDirectory) File(dir, RUN).writeText(json.encodeToString(RunRecord.serializer(), r))
        }
        version.value++
    }

    /** 写一步；image 不为空时保存为 s_000n.jpg（质量 60）。 */
    fun addStep(runId: String, step: StepRecord, image: Bitmap?): StepRecord {
        val dir = File(runsDir, runId).apply { mkdirs() }
        var rec = step
        if (image != null) {
            val name = "s_%04d.jpg".format(Locale.US, step.n)
            runCatching { File(dir, name).outputStream().use { image.compress(Bitmap.CompressFormat.JPEG, 60, it) } }
                .onSuccess { rec = step.copy(image = name) }
        }
        synchronized(lock) { File(dir, STEPS).appendText(json.encodeToString(StepRecord.serializer(), rec) + "\n") }
        version.value++
        return rec
    }

    fun listRuns(): List<RunRecord> =
        runsDir.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }?.mapNotNull { d ->
            runCatching { json.decodeFromString(RunRecord.serializer(), File(d, RUN).readText()) }.getOrNull()
        }.orEmpty()

    fun listSteps(runId: String): List<StepRecord> {
        val f = File(File(runsDir, runId), STEPS)
        if (!f.isFile) return emptyList()
        return f.readLines().mapNotNull { line ->
            runCatching { json.decodeFromString(StepRecord.serializer(), line) }.getOrNull()
        }
    }

    fun loadStepImage(runId: String, name: String?, sample: Int = 1): Bitmap? {
        if (name == null) return null
        val f = File(File(runsDir, runId), name)
        if (!f.isFile) return null
        return BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    fun clearAll() {
        synchronized(lock) { root.deleteRecursively() }
        version.value++
    }

    /**
     * 打包日志 + 汇总 CSV，返回 zip 文件（位于 cache/export，可通过 FileProvider 分享）。
     * todayOnly：只带最近 24 小时的运行和今天、昨天的事件（截图多时整包会很大）。
     */
    fun export(todayOnly: Boolean = false): File {
        val outDir = File(ctx.cacheDir, "export").apply {
            mkdirs()
            listFiles()?.forEach { it.delete() }
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
        val out = File(outDir, "AutoCoin_${BuildConfig.VERSION_NAME}_${if (todayOnly) "today_" else ""}$stamp.zip")
        val since = System.currentTimeMillis() - DAY_MS
        val keepEvents = setOf(day(System.currentTimeMillis()), day(since))
        ZipOutputStream(out.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("survey.csv"))
            zip.write(surveyCsv().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("runs.csv"))
            zip.write(runsCsv().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("daily.csv"))
            zip.write(dailyCsv().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            root.walkTopDown().filter { it.isFile }.filter { f ->
                if (!todayOnly) return@filter true
                val rel = f.relativeTo(root).invariantSeparatorsPath
                when {
                    rel.startsWith("runs/") -> f.parentFile?.lastModified()?.let { it >= since } ?: false
                    rel.startsWith("events/") -> f.nameWithoutExtension in keepEvents
                    rel.startsWith("crash/") -> true
                    else -> false // 采样（第 1 轮）不带
                }
            }.forEach { f ->
                zip.putNextEntry(ZipEntry(f.relativeTo(root).path))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        return out
    }

    /** 《页面感知调研表》：带 BOM 的 UTF-8 CSV，Excel 直接打开不乱码。 */
    fun surveyCsv(): String {
        val header = listOf(
            "时间", "App", "包名", "页面类型", "来源", "截图成功", "截图错误", "黑屏", "暗像素比例",
            "节点总数", "文字节点", "可交互节点", "含WebView", "编号数", "关闭按钮有编号覆盖",
            "截图耗时ms", "节点耗时ms", "分辨率", "备注", "采样ID",
        )
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val rows = listProbes().sortedBy { it.time }.map { r ->
            listOf(
                fmt.format(Date(r.time)), r.appLabel.orEmpty(), r.pkg.orEmpty(), r.pageTag.orEmpty(), r.source,
                yn(r.screenshotOk), r.screenshotError.orEmpty(), yn(r.black),
                r.darkRatio?.let { "%.3f".format(Locale.US, it) }.orEmpty(),
                r.stats.total.toString(), r.stats.text.toString(), r.stats.interactive.toString(), yn(r.stats.hasWebView),
                r.marksCount.toString(), r.closeCovered?.let(::yn) ?: "未填",
                r.shotMs.toString(), r.nodeMs.toString(), "${r.screenW}x${r.screenH}", r.note, r.id,
            )
        }
        return "\uFEFF" + (listOf(header) + rows).joinToString("\r\n") { row -> row.joinToString(",") { csvCell(it) } } + "\r\n"
    }

    /** 运行汇总表：每次运行一行，便于统计“每个广告循环的调用次数 / token”。 */
    fun runsCsv(): String {
        val header = listOf("开始时间", "App", "模型", "结束原因", "时长秒", "步数", "模型调用", "输入token", "输出token", "领取次数", "每次领取调用数", "解析失败", "拦截次数", "轮转批次", "批次位置", "运行ID")
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val rows = listRuns().sortedBy { it.startTime }.map { r ->
            val dur = ((r.endTime ?: r.startTime) - r.startTime) / 1000
            listOf(
                fmt.format(Date(r.startTime)), r.appLabel, r.model, r.endReason ?: "未结束", dur.toString(), r.steps.toString(),
                r.calls.toString(), r.tokensIn.toString(), r.tokensOut.toString(), r.rewards.toString(),
                if (r.rewards > 0) "%.1f".format(Locale.US, r.calls.toDouble() / r.rewards) else "",
                r.parseFails.toString(), r.blocked.toString(), r.batchId, r.batchPos, r.id,
            )
        }
        return "\uFEFF" + (listOf(header) + rows).joinToString("\r\n") { row -> row.joinToString(",") { csvCell(it) } } + "\r\n"
    }

    /** 每日对账：调用、token、估算费用、领取、估算金币与收益（第 4 轮）。 */
    fun dailyCsv(): String {
        val p = Prefs(ctx)
        val c = p.costParams
        val header = listOf("日期", "模型调用", "输入token", "输出token", "估算费用(元)", "领取次数", "估算金币", "估算收益(元)", "收益-费用(元)", "每次领取费用(元)", "缓存命中token")
        val rows = p.dailyHistory().map { d ->
            val cost = c.cost(d)
            val inc = c.income(d)
            listOf(
                d.day, d.calls.toString(), d.tokensIn.toString(), d.tokensOut.toString(), "%.3f".format(cost), d.rewards.toString(),
                d.coins.toString(), "%.3f".format(inc), "%.3f".format(inc - cost), if (d.rewards > 0) "%.4f".format(cost / d.rewards) else "",
                d.tokensCached.toString(),
            )
        }
        val note = listOf(listOf("# 单价：输入 ${p.priceInPerM} 元/百万token，输出 ${p.priceOutPerM} 元/百万token；${p.coinsPerYuan} 金币=1元；金币优先用模型读到的实际到账数，读不到时按各 App“每次领取约多少金币”估算"))
        return "\uFEFF" + (listOf(header) + rows + note).joinToString("\r\n") { row -> row.joinToString(",") { csvCell(it) } } + "\r\n"
    }

    private fun yn(b: Boolean) = if (b) "是" else "否"

    private fun csvCell(s: String): String =
        if (s.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + s.replace("\"", "\"\"") + "\"" else s

    private fun day(t: Long) = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(t))

    companion object {
        const val TAG = "AutoCoin"
        private const val RAW = "raw.jpg"
        private const val MARKED = "marked.jpg"
        private const val META = "meta.json"
        private const val RUN = "run.json"
        private const val STEPS = "steps.jsonl"
        private const val KEEP_IMAGE_DAYS = 7L
        private const val KEEP_DAYS = 30L
        private const val DAY_MS = 24L * 3600 * 1000

        @Volatile
        private var instance: RunLogger? = null

        fun get(ctx: Context): RunLogger =
            instance ?: synchronized(this) { instance ?: RunLogger(ctx.applicationContext).also { instance = it } }
    }
}
