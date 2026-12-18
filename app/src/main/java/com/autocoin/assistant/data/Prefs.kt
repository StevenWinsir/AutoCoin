package com.autocoin.assistant.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.edit
import com.autocoin.assistant.ai.Prompts
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 单个目标 App 的任务配置。prompt 为空表示使用内置预设/通用模板。 */
@Serializable
data class AppTask(
    val pkg: String,
    val enabled: Boolean = true,
    val prompt: String = "",
    val maxMinutes: Int = 40,
    val maxSteps: Int = 300,
    /** 额外允许停留的包名（广告 SDK 以独立包名展示时），逗号分隔。 */
    val extraPkgs: String = "",
    /** 本次最多领取次数，达到后切到下一个 App；0 = 不限（第 3 轮）。 */
    val maxRewards: Int = 0,
    /** 每次领取大约多少金币，用于收益对账；0 = 未填（第 4 轮）。 */
    val coinsPerReward: Int = 0,
    // ---- v1.1：项目开关（在配置里选，不靠提示词）----
    /** 看广告任务（AI）。 */
    val doAds: Boolean = true,
    /** 开宝箱（AI，和看广告在同一页）。 */
    val doBox: Boolean = true,
    /** 冷却结束后再回来（模型做完时报告倒计时，程序本地计时，到点再来）。 */
    val revisit: Boolean = true,
    /** 固定冷却分钟；0 = 按模型从屏幕上读到的倒计时。 */
    val cooldownMin: Int = 0,
    /** 刷视频领金币（本地上滑，不调模型；只在金币不涨时问一次）。 */
    val doSwipe: Boolean = false,
    /** 每天刷视频多少分钟。 */
    val swipeMinutes: Int = 30,
    /** 每个视频最少 / 最多看几秒（随机）。 */
    val swipeMinSec: Int = 8,
    val swipeMaxSec: Int = 20,
    /** 刷视频每分钟大约多少金币（对账用，0 = 不统计）。 */
    val swipeCoinsPerMin: Int = 0,
    /** 怎么进入刷视频的页面；空 = 通用说明。 */
    val swipePrompt: String = "",
    // ---- v1.2：单次奖励金币下限（0 = 不限）----
    /** 看广告每次至少多少金币；低于它的不看，连续 2 次到账都低于它就今天不再看广告。 */
    val minAdCoins: Int = 0,
    /** 开宝箱每次至少多少金币（规则同上）。 */
    val minBoxCoins: Int = 0,
    /** 刷视频每分钟至少多少金币（读挂件上的金币数测出来；低于它今天不再刷）。 */
    val minSwipeCoinsPerMin: Int = 0,
    // ---- v1.3：任务顺序（优先级）、各任务在 App 里的真实名字、自定义任务 ----
    /** 空 = 老配置，按默认顺序（宝箱 → 看广告 → 刷视频）。用 [taskList] 读取。 */
    val items: List<TaskItem> = emptyList(),
) {
    /** 看广告、开宝箱、自定义任务至少开了一个，需要跑 AI。 */
    val hasAi: Boolean get() = doAds || doBox || customTasks().isNotEmpty()

    /** 今天还有没做完的 AI 项目（低于金币下限停掉的不算；自定义任务没有下限，一直算）。 */
    fun aiLeft(day: AppDay): Boolean =
        (doAds && day.adsEnd.isEmpty()) || (doBox && day.boxEnd.isEmpty()) || customTasks().isNotEmpty()
}

/** 某个 App 今天的状态（运行页“今日”展示；“完成”的 App 今天再开始时跳过）。 */
@Serializable
data class AppDay(
    val status: String = AppDay.NOT_STARTED,
    val rewards: Int = 0,
    val calls: Int = 0,
    val runs: Int = 0,
    val lastReason: String = "",
    // ---- v1.1 ----
    /** 冷却结束时间（毫秒）；状态为“冷却中”时有效。 */
    val nextAt: Long = 0,
    /** 上次 AI 项目结束时间（“到上限”的 App 按它排队再来）。 */
    val endedAt: Long = 0,
    /** 今天刷视频：总秒数 / 金币在涨的有效秒数 / 视频个数。 */
    val swipeWallSec: Int = 0,
    val swipeSec: Int = 0,
    val swipeVideos: Int = 0,
    /** 非空 = 今天不再刷视频，值是原因。 */
    val swipeEnd: String = "",
    // ---- v1.2 ----
    /** 非空 = 今天不再看广告 / 开宝箱（单次金币低于下限），值是原因。 */
    val adsEnd: String = "",
    val boxEnd: String = "",
    /** 刷视频歇到这个时间再刷（遇到要体验第三方 App）；次数到 2 次今天不再刷。 */
    val swipeNextAt: Long = 0,
    val swipeRests: Int = 0,
    /** 实测刷视频每分钟金币（0 = 没测）。 */
    val swipeRate: Double = 0.0,
    /** 下次打开这个 App 时清掉页面栈重新启动（上次停在了要体验第三方 App 的广告上）。 */
    val restartNext: Boolean = false,
    // ---- v1.3.1 ----
    /** 连续几次 AI 运行一个金币都没领到（领到就清零）；到一定次数今天不再来。 */
    val emptyRuns: Int = 0,
    /** 连续几次以“done 但没有倒计时”结束（第 1 次先回来复查，复查仍没有才算真的做完）。 */
    val nullDones: Int = 0,
    // ---- v1.3.2 ----
    /** 看广告 / 开宝箱连续“到账低于金币下限”和“弹窗低于下限、放弃不看”的次数，跨运行累计；两者合计到 2 次今天停掉这一项。 */
    val adLows: Int = 0,
    val boxLows: Int = 0,
    val adSkips: Int = 0,
    val boxSkips: Int = 0,
) {
    companion object {
        const val NOT_STARTED = "未开始"
        const val RUNNING = "进行中"
        const val DONE = "完成"
        const val LIMIT = "到上限"
        const val GAVE_UP = "放弃"
        const val FAILED = "失败"
        const val STOPPED = "已停止"
        const val COOLDOWN = "冷却中"
    }
}

/** 某一天的累计统计（跨运行累加）。coins = 领取次数 × 各 App“每次领取约多少金币”，是估算值。 */
@Serializable
data class DailyStats(
    val day: String,
    val calls: Int = 0,
    val tokensIn: Long = 0,
    val tokensOut: Long = 0,
    val rewards: Int = 0,
    val coins: Long = 0,
    /** v1.1：刷视频有效秒数。 */
    val swipeSec: Long = 0,
    /** v1.1：按 App 分开的统计（看哪个 App 性价比高）。 */
    val apps: Map<String, AppStat> = emptyMap(),
    /** v1.2：输入 token 里命中服务商缓存的部分（服务商返回了才有；通常按更低单价计费）。 */
    val tokensCached: Long = 0,
)

/** 某个 App 某一天的统计。 */
@Serializable
data class AppStat(
    val calls: Int = 0,
    val tokensIn: Long = 0,
    val tokensOut: Long = 0,
    val rewards: Int = 0,
    val coins: Long = 0,
    val swipeSec: Long = 0,
)

/** 对账参数：模型单价（元 / 百万 token）与金币兑换比例。 */
data class CostParams(val priceInPerM: Double, val priceOutPerM: Double, val coinsPerYuan: Int) {
    val configured: Boolean get() = priceInPerM > 0 || priceOutPerM > 0

    fun cost(d: DailyStats): Double = d.tokensIn / 1e6 * priceInPerM + d.tokensOut / 1e6 * priceOutPerM

    fun income(d: DailyStats): Double = if (coinsPerYuan > 0) d.coins.toDouble() / coinsPerYuan else 0.0

    fun cost(a: AppStat): Double = a.tokensIn / 1e6 * priceInPerM + a.tokensOut / 1e6 * priceOutPerM

    fun income(a: AppStat): Double = if (coinsPerYuan > 0) a.coins.toDouble() / coinsPerYuan else 0.0
}

/** 模型接口兼容性：首次遇到 400 报错时自动降级并记住，避免每次都失败一遍。 */
data class LlmCompat(val responseFormat: Int, val useCompletionTokens: Boolean, val sendTemperature: Boolean) {
    companion object {
        const val RF_SCHEMA = 0
        const val RF_OBJECT = 1
        const val RF_NONE = 2
    }
}

class Prefs(ctx: Context) {
    private val sp = ctx.applicationContext.getSharedPreferences("config", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    // ---------------- 第 1 轮 ----------------

    /** 目标 App 包名，按顺序（第 2 轮只运行第一个已启用的）。 */
    var selectedApps: List<String>
        get() = sp.getString(KEY_APPS, "").orEmpty().split(',').filter { it.isNotBlank() }
        set(v) = sp.edit { putString(KEY_APPS, v.joinToString(",")) }

    var overlayEnabled: Boolean
        get() = sp.getBoolean(KEY_OVERLAY, true)
        set(v) = sp.edit { putBoolean(KEY_OVERLAY, v) }

    /** 截图缩放后的长边像素。 */
    var longEdge: Int
        get() = sp.getInt(KEY_LONG_EDGE, 1280)
        set(v) = sp.edit { putInt(KEY_LONG_EDGE, v) }

    // ---------------- 模型 ----------------

    var baseUrl: String
        get() = sp.getString("base_url", null) ?: DEFAULT_BASE_URL
        set(v) = sp.edit { putString("base_url", v.trim()) }

    /** 只存本机；不导出、不写日志。 */
    var apiKey: String
        get() = sp.getString("api_key", "").orEmpty()
        set(v) = sp.edit { putString("api_key", v.trim()) }

    var model: String
        get() = sp.getString("model", "").orEmpty()
        set(v) = sp.edit { putString("model", v.trim()) }

    var temperature: Float
        get() = sp.getFloat("temperature", 0.2f)
        set(v) = sp.edit { putFloat("temperature", v) }

    var maxOutputTokens: Int
        get() = sp.getInt("max_output_tokens", 1024)
        set(v) = sp.edit { putInt("max_output_tokens", v) }

    var compat: LlmCompat
        get() = LlmCompat(
            sp.getInt("compat_rf", LlmCompat.RF_SCHEMA),
            sp.getBoolean("compat_mct", false),
            sp.getBoolean("compat_temp", true),
        )
        set(v) = sp.edit {
            putInt("compat_rf", v.responseFormat)
            putBoolean("compat_mct", v.useCompletionTokens)
            putBoolean("compat_temp", v.sendTemperature)
        }

    /** 换了地址或模型后，兼容性需要重新探测。 */
    fun resetCompat() {
        compat = LlmCompat(LlmCompat.RF_SCHEMA, useCompletionTokens = false, sendTemperature = true)
    }

    val modelConfigured: Boolean get() = baseUrl.isNotBlank() && model.isNotBlank()

    // ---------------- 运行参数 ----------------

    /** 截图上是否画编号框发给模型（默认不画：真机调研显示编号框会遮挡、且可能框到弹窗下面的元素）。 */
    var drawMarksForAi: Boolean
        get() = sp.getBoolean("draw_marks_ai", false)
        set(v) = sp.edit { putBoolean("draw_marks_ai", v) }

    var dailyCallLimit: Int
        get() = sp.getInt("daily_call_limit", 500)
        set(v) = sp.edit { putInt("daily_call_limit", v) }

    var actionWaitMs: Long
        get() = sp.getLong("action_wait_ms", 2000L)
        set(v) = sp.edit { putLong("action_wait_ms", v) }

    var launchWaitMs: Long
        get() = sp.getLong("launch_wait_ms", 6000L)
        set(v) = sp.edit { putLong("launch_wait_ms", v) }

    /** 每日 token 上限（输入+输出）；0 = 不限。 */
    var dailyTokenLimit: Long
        get() = sp.getLong("daily_token_limit", 0L)
        set(v) = sp.edit { putLong("daily_token_limit", v) }

    /** 达到每日调用 / token 上限时的说明；未达到返回 null。 */
    fun dailyLimitHit(): String? {
        val d = dailyStats()
        return when {
            d.calls >= dailyCallLimit -> "今日模型调用已达上限 $dailyCallLimit 次"
            dailyTokenLimit > 0 && d.tokensIn + d.tokensOut >= dailyTokenLimit -> "今日 token 已达上限 $dailyTokenLimit"
            else -> null
        }
    }

    /** 等待时按界面上的倒计时文字精确结束（读不到时按模型给的秒数，从截图时刻起算）。 */
    var countdownWatch: Boolean
        get() = sp.getBoolean("countdown_watch", true)
        set(v) = sp.edit { putBoolean("countdown_watch", v) }

    // ---------------- 第 4 轮：对账 / 定时 ----------------

    var priceInPerM: Double
        get() = sp.getFloat("price_in", 0f).toDouble()
        set(v) = sp.edit { putFloat("price_in", v.toFloat()) }

    var priceOutPerM: Double
        get() = sp.getFloat("price_out", 0f).toDouble()
        set(v) = sp.edit { putFloat("price_out", v.toFloat()) }

    /** 多少金币 = 1 元（常见 10000）。 */
    var coinsPerYuan: Int
        get() = sp.getInt("coins_per_yuan", 10000)
        set(v) = sp.edit { putInt("coins_per_yuan", v) }

    val costParams: CostParams get() = CostParams(priceInPerM, priceOutPerM, coinsPerYuan)

    /** 每日定时开始（需要屏幕亮着且已解锁；到点时锁着屏就等解锁后再开始，最多顺延 6 小时）。 */
    var scheduleEnabled: Boolean
        get() = sp.getBoolean("schedule_on", false)
        set(v) = sp.edit { putBoolean("schedule_on", v) }

    /** "HH:mm" */
    var scheduleTime: String
        get() = sp.getString("schedule_time", "08:00") ?: "08:00"
        set(v) = sp.edit { putString("schedule_time", v) }

    var lastScheduledDay: String
        get() = sp.getString("schedule_last", "").orEmpty()
        set(v) = sp.edit { putString("schedule_last", v) }

    // ---------------- v1.1：多轮 / 常亮 ----------------

    /** 冷却结束后再轮转（抖音这类 20 分钟冷却的任务，到点再回来）。 */
    var revisitEnabled: Boolean
        get() = sp.getBoolean("revisit_on", true)
        set(v) = sp.edit { putBoolean("revisit_on", v) }

    /** 冷却后再来的最晚时间 "HH:mm"；之后不再回来。 */
    var revisitUntil: String
        get() = sp.getString("revisit_until", "22:30") ?: "22:30"
        set(v) = sp.edit { putString("revisit_until", v) }

    /** 运行期间保持屏幕常亮（冷却空闲时变暗但不锁屏，否则到点后没法继续）。 */
    var keepScreenOn: Boolean
        get() = sp.getBoolean("keep_screen_on", true)
        set(v) = sp.edit { putBoolean("keep_screen_on", v) }

    var maxWaitSec: Int
        get() = sp.getInt("max_wait_sec", 40)
        set(v) = sp.edit { putInt("max_wait_sec", v) }

    /** 系统提示词；空 = 使用内置默认。 */
    var systemPrompt: String
        get() = sp.getString("system_prompt", "").orEmpty()
        set(v) = sp.edit { putString("system_prompt", v) }

    val effectiveSystemPrompt: String get() = systemPrompt.ifBlank { Prompts.DEFAULT_SYSTEM }

    var denyWords: String
        get() = sp.getString("deny_words", null) ?: DEFAULT_DENY
        set(v) = sp.edit { putString("deny_words", v) }

    var allowPhrases: String
        get() = sp.getString("allow_phrases", null) ?: DEFAULT_ALLOW
        set(v) = sp.edit { putString("allow_phrases", v) }

    // ---------------- App 任务 ----------------

    private val taskMapSer = MapSerializer(String.serializer(), AppTask.serializer())

    private var taskMap: Map<String, AppTask>
        get() = runCatching { json.decodeFromString(taskMapSer, sp.getString("app_tasks", "{}")!!) }.getOrDefault(emptyMap())
        set(v) = sp.edit { putString("app_tasks", json.encodeToString(taskMapSer, v)) }

    fun task(pkg: String): AppTask = taskMap[pkg] ?: AppTask(pkg)

    fun saveTask(t: AppTask) {
        taskMap = taskMap + (t.pkg to t)
    }

    /** 实际发给模型的任务提示词：用户写的 > 内置预设 > 通用模板。 */
    fun effectiveTaskPrompt(pkg: String, label: String): String =
        task(pkg).prompt.ifBlank { Prompts.presetFor(pkg) ?: Prompts.genericTask(label) }

    /** 列表里第一个启用的 App。 */
    fun primaryApp(): String? = selectedApps.firstOrNull { task(it).enabled }

    /** 轮转队列：按列表顺序的全部已启用 App。 */
    fun enabledApps(): List<String> = selectedApps.filter { task(it).enabled }

    fun moveToTop(pkg: String) {
        selectedApps = listOf(pkg) + (selectedApps - pkg)
    }

    fun moveUp(pkg: String) {
        val l = selectedApps.toMutableList()
        val i = l.indexOf(pkg)
        if (i > 0) {
            l[i] = l[i - 1]
            l[i - 1] = pkg
            selectedApps = l
        }
    }

    // ---------------- 各 App 今日状态 ----------------

    private val dayMapSer = MapSerializer(String.serializer(), AppDay.serializer())

    fun appDays(): Map<String, AppDay> {
        if (sp.getString("ad_day", "") != today()) return emptyMap()
        return runCatching { json.decodeFromString(dayMapSer, sp.getString("app_days", "{}")!!) }.getOrDefault(emptyMap())
    }

    fun appDay(pkg: String): AppDay = appDays()[pkg] ?: AppDay()

    fun updateAppDay(pkg: String, f: (AppDay) -> AppDay) {
        val m = appDays()
        sp.edit {
            putString("ad_day", today())
            putString("app_days", json.encodeToString(dayMapSer, m + (pkg to f(m[pkg] ?: AppDay()))))
        }
    }

    fun resetAppDays() = sp.edit { remove("app_days") }

    // ---------------- 刷视频挂件模板（v1.2） ----------------

    /** 上次模型确认过的挂件位置 + 中心图标缩略图；没有返回 null。 */
    fun swipeWidget(pkg: String): Pair<com.autocoin.assistant.core.Box, IntArray>? {
        val raw = sp.getString("swipe_widget_$pkg", null) ?: return null
        val parts = raw.split(';')
        if (parts.size != 2) return null
        val n = parts[0].split(',').mapNotNull { it.toIntOrNull() }
        if (n.size != 4) return null
        val px = com.autocoin.assistant.core.SwipeMath.Template.decode(parts[1]) ?: return null
        return com.autocoin.assistant.core.Box(n[0], n[1], n[2], n[3]) to px
    }

    fun saveSwipeWidget(pkg: String, box: com.autocoin.assistant.core.Box, px: IntArray) = sp.edit {
        putString("swipe_widget_$pkg", "${box.left},${box.top},${box.right},${box.bottom};" + com.autocoin.assistant.core.SwipeMath.Template.encode(px))
    }

    fun forgetSwipeWidget(pkg: String) = sp.edit { remove("swipe_widget_$pkg") }

    // ---------------- 每日统计 ----------------

    private val historySer = MapSerializer(String.serializer(), DailyStats.serializer())

    /** 最近 [KEEP_HISTORY_DAYS] 天的每日统计，按日期升序（第 4 轮对账用）。 */
    fun dailyHistory(): List<DailyStats> = historyMap().values.sortedBy { it.day }

    private fun historyMap(): Map<String, DailyStats> {
        val m = runCatching { json.decodeFromString(historySer, sp.getString("daily_history", "{}")!!) }.getOrDefault(emptyMap())
        // 第 3 轮及以前只存当天（ds_*）：并入历史
        val legacyDay = sp.getString("ds_day", "").orEmpty()
        if (legacyDay.isNotEmpty() && legacyDay !in m) {
            return m + (legacyDay to DailyStats(legacyDay, sp.getInt("ds_calls", 0), sp.getLong("ds_in", 0), sp.getLong("ds_out", 0), sp.getInt("ds_rewards", 0)))
        }
        return m
    }

    /** 最近 [days] 天按 App 汇总（配置页看各 App 性价比）。 */
    fun appWeekStats(days: Int = 7): Map<String, AppStat> {
        val all = dailyHistory().takeLast(days).flatMap { it.apps.entries }
        return all.groupBy({ it.key }, { it.value }).mapValues { (_, l) ->
            l.fold(AppStat()) { a, b ->
                AppStat(a.calls + b.calls, a.tokensIn + b.tokensIn, a.tokensOut + b.tokensOut, a.rewards + b.rewards, a.coins + b.coins, a.swipeSec + b.swipeSec)
            }
        }
    }

    fun dailyStats(): DailyStats = today().let { historyMap()[it] ?: DailyStats(it) }

    @Synchronized
    fun addDaily(pkg: String? = null, calls: Int = 0, tokensIn: Long = 0, tokensOut: Long = 0, rewards: Int = 0, coins: Long = 0, swipeSec: Long = 0, tokensCached: Long = 0) {
        val today = today()
        val m = historyMap()
        val d = m[today] ?: DailyStats(today)
        val apps = if (pkg == null) d.apps else {
            val a = d.apps[pkg] ?: AppStat()
            d.apps + (pkg to a.copy(calls = a.calls + calls, tokensIn = a.tokensIn + tokensIn, tokensOut = a.tokensOut + tokensOut, rewards = a.rewards + rewards, coins = a.coins + coins, swipeSec = a.swipeSec + swipeSec))
        }
        val nd = d.copy(
            calls = d.calls + calls, tokensIn = d.tokensIn + tokensIn, tokensOut = d.tokensOut + tokensOut,
            rewards = d.rewards + rewards, coins = d.coins + coins, swipeSec = d.swipeSec + swipeSec, apps = apps,
            tokensCached = d.tokensCached + tokensCached,
        )
        val keep = (m + (today to nd)).entries.sortedByDescending { it.key }.take(KEEP_HISTORY_DAYS).associate { it.key to it.value }
        sp.edit {
            putString("daily_history", json.encodeToString(historySer, keep))
            remove("ds_day")
        }
    }

    fun today() = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    companion object {
        private const val KEY_APPS = "selected_apps"
        private const val KEY_OVERLAY = "overlay_enabled"
        private const val KEY_LONG_EDGE = "long_edge"
        private const val KEEP_HISTORY_DAYS = 60
        const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
        const val DEFAULT_DENY = "下载,安装,购买,秒杀,抢购,支付,付款,开通,充值,授权,允许,登录,注册,提现,打开App,打开APP,去打开,去逛逛,去看看商品,去体验,立即体验,立即打开"
        const val DEFAULT_ALLOW = "不允许,暂不,以后再说,取消,无需下载,放弃奖励,坚持退出"
    }
}

data class AppEntry(val pkg: String, val label: String)

object AppCatalog {
    /** 常见目标 App，列表中置顶显示（以手机实际安装为准）。 */
    val KNOWN = mapOf(
        "com.kwai.theater" to "喜番免费短剧",
        "com.ss.android.ugc.aweme.lite" to "抖音极速版",
        "com.kuaishou.nebula" to "快手极速版",
        "com.ss.android.article.lite" to "今日头条极速版",
        "com.dragon.read" to "番茄免费小说",
        "com.phoenix.read" to "红果免费短剧",
        "com.xs.fm" to "番茄畅听",
        "com.baidu.searchbox.lite" to "百度极速版",
    )

    @Suppress("DEPRECATION")
    fun launchableApps(ctx: Context): List<AppEntry> {
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, 0)
            .map { AppEntry(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
            .distinctBy { it.pkg }
            .filter { it.pkg != ctx.packageName }
            .sortedWith(compareBy<AppEntry>({ it.pkg !in KNOWN }, { it.label }))
    }

    fun label(ctx: Context, pkg: String?): String {
        if (pkg == null) return "未知"
        val pm = ctx.packageManager
        return try {
            pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
        } catch (e: PackageManager.NameNotFoundException) {
            KNOWN[pkg] ?: pkg
        }
    }

    /** 当前默认桌面（启动器）包名；跑到桌面时直接重启目标 App，而不是按返回。 */
    @Suppress("DEPRECATION")
    fun launcherPackage(ctx: Context): String? =
        ctx.packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.MATCH_DEFAULT_ONLY,
        )?.activityInfo?.packageName
}
