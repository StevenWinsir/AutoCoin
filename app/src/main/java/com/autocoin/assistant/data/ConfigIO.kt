package com.autocoin.assistant.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 整份配置导出为 JSON 文本，可复制、分享、粘贴导入（规划书 8.1 / R4 第 4 项）。
 * - API Key 默认不导出（规划书 13.5）；勾选“包含 API Key”才带。
 * - 所有字段可省略：导入时只覆盖文件里有的项，所以也可以只分享 "apps" 一段给别人。
 * - 提示词为空表示“用内置默认 / 预设”，导出时保持为空，换版本后自动用新预设。
 */
@Serializable
data class ExportedConfig(
    val format: String = FORMAT,
    val version: Int = 1,
    val exportedAt: String? = null,
    val appVersion: String? = null,
    // 模型
    val baseUrl: String? = null,
    val model: String? = null,
    val apiKey: String? = null,
    val temperature: Float? = null,
    val maxOutputTokens: Int? = null,
    // 运行参数
    val longEdge: Int? = null,
    val drawMarksForAi: Boolean? = null,
    val dailyCallLimit: Int? = null,
    val dailyTokenLimit: Long? = null,
    val actionWaitMs: Long? = null,
    val launchWaitMs: Long? = null,
    val maxWaitSec: Int? = null,
    val countdownWatch: Boolean? = null,
    val systemPrompt: String? = null,
    val denyWords: String? = null,
    val allowPhrases: String? = null,
    // 对账 / 定时
    val priceInPerM: Double? = null,
    val priceOutPerM: Double? = null,
    val coinsPerYuan: Int? = null,
    val scheduleEnabled: Boolean? = null,
    val scheduleTime: String? = null,
    // v1.1 多轮
    val revisitEnabled: Boolean? = null,
    val revisitUntil: String? = null,
    val keepScreenOn: Boolean? = null,
    // App 列表（顺序 = 轮转顺序）
    val apps: List<AppTask>? = null,
) {
    companion object {
        const val FORMAT = "autocoin-config"
    }
}

object ConfigIO {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    fun encode(c: ExportedConfig): String = json.encodeToString(ExportedConfig.serializer(), c)

    /** 解析粘贴的文本：容忍前后多余文字（例如聊天软件里复制时带了说明），取第一个 { 到最后一个 }。 */
    fun parse(text: String): ExportedConfig {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        require(start >= 0 && end > start) { "没有找到 JSON（应以 { 开头、} 结尾）" }
        val c = try {
            json.decodeFromString(ExportedConfig.serializer(), text.substring(start, end + 1))
        } catch (e: Exception) {
            throw IllegalArgumentException("JSON 格式不对：${e.message?.take(120)}")
        }
        require(c.format == ExportedConfig.FORMAT) { "不是金币助手的配置（format=${c.format}）" }
        c.apps?.forEach { require(it.pkg.isNotBlank()) { "apps 里有空包名" } }
        c.scheduleTime?.let { require(parseTime(it) != null) { "scheduleTime 应为 HH:mm，例如 08:30" } }
        c.revisitUntil?.let { require(parseTime(it) != null) { "revisitUntil 应为 HH:mm，例如 22:30" } }
        return c
    }

    fun export(p: Prefs, includeKey: Boolean, appVersion: String): String = encode(
        ExportedConfig(
            exportedAt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date()),
            appVersion = appVersion,
            baseUrl = p.baseUrl,
            model = p.model,
            apiKey = if (includeKey) p.apiKey else null,
            temperature = p.temperature,
            maxOutputTokens = p.maxOutputTokens,
            longEdge = p.longEdge,
            drawMarksForAi = p.drawMarksForAi,
            dailyCallLimit = p.dailyCallLimit,
            dailyTokenLimit = p.dailyTokenLimit,
            actionWaitMs = p.actionWaitMs,
            launchWaitMs = p.launchWaitMs,
            maxWaitSec = p.maxWaitSec,
            countdownWatch = p.countdownWatch,
            systemPrompt = p.systemPrompt,
            denyWords = p.denyWords,
            allowPhrases = p.allowPhrases,
            priceInPerM = p.priceInPerM,
            priceOutPerM = p.priceOutPerM,
            coinsPerYuan = p.coinsPerYuan,
            scheduleEnabled = p.scheduleEnabled,
            scheduleTime = p.scheduleTime,
            revisitEnabled = p.revisitEnabled,
            revisitUntil = p.revisitUntil,
            keepScreenOn = p.keepScreenOn,
            apps = p.selectedApps.map { p.task(it) },
        ),
    )

    /** 应用到本机，返回给用户看的摘要。App 列表整体替换（顺序按文件）。 */
    fun apply(p: Prefs, c: ExportedConfig): String {
        val changed = ArrayList<String>()
        fun <T> set(name: String, v: T?, f: (T) -> Unit) {
            if (v != null) {
                f(v)
                changed += name
            }
        }
        val modelChanged = (c.baseUrl != null && c.baseUrl != p.baseUrl) || (c.model != null && c.model != p.model)
        set("Base URL", c.baseUrl) { p.baseUrl = it }
        set("模型名", c.model) { p.model = it }
        set("API Key", c.apiKey?.takeIf { it.isNotBlank() }) { p.apiKey = it }
        if (modelChanged) p.resetCompat()
        set("温度", c.temperature) { p.temperature = it.coerceIn(0f, 1f) }
        set("输出上限", c.maxOutputTokens) { p.maxOutputTokens = it.coerceIn(200, 16_000) }
        set("截图长边", c.longEdge) { p.longEdge = it }
        set("编号框", c.drawMarksForAi) { p.drawMarksForAi = it }
        set("每日调用上限", c.dailyCallLimit) { p.dailyCallLimit = it.coerceAtLeast(1) }
        set("每日 token 上限", c.dailyTokenLimit) { p.dailyTokenLimit = it.coerceAtLeast(0) }
        set("动作后等待", c.actionWaitMs) { p.actionWaitMs = it.coerceIn(500, 10_000) }
        set("启动后等待", c.launchWaitMs) { p.launchWaitMs = it.coerceIn(2000, 30_000) }
        set("单次等待上限", c.maxWaitSec) { p.maxWaitSec = it.coerceIn(5, 90) }
        set("读倒计时", c.countdownWatch) { p.countdownWatch = it }
        set("系统提示词", c.systemPrompt) { p.systemPrompt = it }
        set("禁点词", c.denyWords) { p.denyWords = it }
        set("放行短语", c.allowPhrases) { p.allowPhrases = it }
        set("输入单价", c.priceInPerM) { p.priceInPerM = it.coerceAtLeast(0.0) }
        set("输出单价", c.priceOutPerM) { p.priceOutPerM = it.coerceAtLeast(0.0) }
        set("金币兑换比例", c.coinsPerYuan) { p.coinsPerYuan = it.coerceAtLeast(1) }
        set("定时开关", c.scheduleEnabled) { p.scheduleEnabled = it }
        set("定时时间", c.scheduleTime) { p.scheduleTime = it }
        set("冷却后再轮转", c.revisitEnabled) { p.revisitEnabled = it }
        set("最晚时间", c.revisitUntil) { p.revisitUntil = it.trim().replace('：', ':') }
        set("保持亮屏", c.keepScreenOn) { p.keepScreenOn = it }
        c.apps?.let { apps ->
            val unique = apps.distinctBy { it.pkg }
            unique.forEach { p.saveTask(it) }
            p.selectedApps = unique.map { it.pkg }
            changed += "App 列表（${unique.size} 个）"
        }
        return if (changed.isEmpty()) "文件里没有可导入的项" else "已导入：" + changed.joinToString("、")
    }

    /** "HH:mm" → 当天的分钟数；格式不对返回 null。 */
    fun parseTime(s: String): Int? {
        val m = Regex("^(\\d{1,2})[:：](\\d{2})$").find(s.trim()) ?: return null
        val h = m.groupValues[1].toInt()
        val min = m.groupValues[2].toInt()
        return if (h in 0..23 && min in 0..59) h * 60 + min else null
    }

    /**
     * 每日定时是否到点：今天还没触发过，且现在处于 [设定时间, 设定时间 + windowMin) 内。
     * 到点时屏幕锁着就一直等，解锁后再开始；超过顺延窗口（默认 6 小时）今天就不再自动开始。
     */
    fun scheduleDue(nowMinutes: Int, today: String, time: String, lastDay: String, windowMin: Int = 360): Boolean {
        if (lastDay == today) return false
        val t = parseTime(time) ?: return false
        return nowMinutes >= t && nowMinutes < t + windowMin
    }
}
