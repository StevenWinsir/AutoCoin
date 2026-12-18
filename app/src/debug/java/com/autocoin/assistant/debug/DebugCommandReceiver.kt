package com.autocoin.assistant.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.autocoin.assistant.data.taskList
import com.autocoin.assistant.data.withTaskList
import com.autocoin.assistant.service.AutoAccessibilityService
import com.autocoin.assistant.service.RunState
import kotlinx.coroutines.launch

/**
 * 仅 debug 包。电脑端调试用，结果打印到 logcat（标签 AutoCoinDbg）：
 *   adb shell am broadcast -n com.autocoin.assistant/.debug.DebugCommandReceiver --es cmd probe
 * 支持：status | probe [--es tag 页面] | tap_xy --ei x 500 --ei y 500 | tap_mark --ei id 3 [--ez node false]
 *      swipe_up | drag [--es dir up|down --ef d 0.5] | old_swipe | back | home | launch --es pkg 包名 | selftest | range | stop
 *      ai_config --es base http://10.0.2.2:8765/v1 --es model m [--es key k] [--es apps 包名,包名]（模拟器联调用）
 *      run [--es pkg 包名]（不带 pkg = 轮转全部启用的 App）| agent | rotation | resume | reset_days
 *      task --es app 包名 [--ez ads/box/swipe] [--ei lo 8 --ei hi 20] [--ei min_ad 50 --ei min_box 50 --ei min_rate 30] [--ez forget_widget true]
 *           v1.3：[--es order swipe,ads,box,c1] [--es ad_name 看广告赚金币 --es ad_btn 去观看 --es box_name 开宝箱] [--es custom "看短剧领金币|去完成|说明"] [--ez clear_custom true]
 *      limits --ei calls 500 [--el tokens 0] [--es app 包名 --ei max_rewards 2 --ei max_min 40 --ei max_steps 300 --ez enabled true]
 */
class DebugCommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val cmd = intent.getStringExtra("cmd") ?: "status"
        val svc = AutoAccessibilityService.instance.value
        if (svc == null) {
            Log.w(TAG, "RESULT cmd=$cmd error=service_not_connected")
            return
        }
        val pending = goAsync()
        svc.scope.launch {
            val out = try {
                when (cmd) {
                    "status" -> "fg=${svc.foregroundPackage()} busy=${svc.isBusy} task=${RunState.task.value} status=${RunState.status.value}"
                    "probe" -> svc.logger.summary(svc.probe("adb", intent.getStringExtra("tag"))) +
                        " marks=" + RunState.lastObservation?.marks?.joinToString(" | ") { "#${it.id}:${it.label}@${it.nx},${it.ny}" }
                    "tap_xy" -> svc.actuator.tapNorm(intent.getIntExtra("x", 500), intent.getIntExtra("y", 500)).toString()
                    "tap_mark" -> svc.actuator.tapMark(intent.getIntExtra("id", 1), intent.getBooleanExtra("node", true)).toString()
                    "swipe_up" -> svc.actuator.swipeNorm(500, 750, 500, 300).toString()
                    // v1.3.1：AI 在任务页用的慢速拖动（--es dir up|down --ef d 0.5）
                    "drag" -> {
                        val half = (intent.getFloatExtra("d", 0.5f).coerceIn(0.15f, 0.6f) * 500).toInt()
                        if (intent.getStringExtra("dir") == "down") svc.actuator.dragNorm(500, 500 - half, 500, 500 + half).toString()
                        else svc.actuator.dragNorm(500, 500 + half, 500, 500 - half).toString()
                    }
                    // 旧版 AI 滑动（400ms 半屏）做对比
                    "old_swipe" -> svc.actuator.swipeNorm(500, 750, 500, 250).toString()
                    "back" -> svc.actuator.back().toString()
                    "home" -> svc.actuator.home().toString()
                    "launch" -> svc.actuator.launchApp(intent.getStringExtra("pkg").orEmpty()).toString()
                    "selftest" -> {
                        val pkgs = intent.getStringExtra("pkgs")?.split(',')?.filter { it.isNotBlank() }
                            ?: com.autocoin.assistant.data.Prefs(svc).selectedApps
                        "started=" + svc.runTask("启动自检") { svc.launchSelfTest(pkgs) }
                    }
                    "range" -> "started=" + svc.startTapRangeTest(intent.getIntExtra("n", 20))
                    "stop" -> {
                        svc.stopTask("adb 停止")
                        "stopped"
                    }
                    "result" -> RunState.lastResult.value?.replace('\n', ' ').toString()
                    "ai_config" -> {
                        val p = com.autocoin.assistant.data.Prefs(svc)
                        intent.getStringExtra("base")?.let { p.baseUrl = it }
                        intent.getStringExtra("model")?.let { p.model = it }
                        intent.getStringExtra("key")?.let { p.apiKey = it }
                        intent.getStringExtra("deny")?.let { p.denyWords = it }
                        intent.getStringExtra("apps")?.let { a -> p.selectedApps = a.split(',').filter { it.isNotBlank() } }
                        if (intent.getBooleanExtra("reset_compat", true)) p.resetCompat()
                        "base=${p.baseUrl} model=${p.model} key_set=${p.apiKey.isNotEmpty()} apps=${p.selectedApps} compat=${p.compat}"
                    }
                    "run" -> "started=" + svc.startAgent(intent.getStringExtra("pkg"))
                    "agent" -> RunState.agent.value.toString() + " paused=" + RunState.paused.value
                    "rotation" -> RunState.rotation.value.toString()
                    "resume" -> {
                        svc.resumeTask()
                        "resumed"
                    }
                    "reset_days" -> {
                        com.autocoin.assistant.data.Prefs(svc).resetAppDays()
                        "ok"
                    }
                    "limits" -> {
                        val p = com.autocoin.assistant.data.Prefs(svc)
                        if (intent.hasExtra("calls")) p.dailyCallLimit = intent.getIntExtra("calls", 500)
                        if (intent.hasExtra("tokens")) p.dailyTokenLimit = intent.getLongExtra("tokens", 0)
                        intent.getStringExtra("app")?.let { pkg ->
                            var t = p.task(pkg)
                            if (intent.hasExtra("max_rewards")) t = t.copy(maxRewards = intent.getIntExtra("max_rewards", 0))
                            if (intent.hasExtra("max_min")) t = t.copy(maxMinutes = intent.getIntExtra("max_min", 40))
                            if (intent.hasExtra("max_steps")) t = t.copy(maxSteps = intent.getIntExtra("max_steps", 300))
                            if (intent.hasExtra("enabled")) t = t.copy(enabled = intent.getBooleanExtra("enabled", true))
                            p.saveTask(t)
                        }
                        "calls=${p.dailyCallLimit} tokens=${p.dailyTokenLimit} daily=${p.dailyStats()} tasks=" +
                            p.selectedApps.joinToString { p.task(it).toString() }
                    }
                    "countdown" -> com.autocoin.assistant.core.Countdown.read(com.autocoin.assistant.perception.NodeCollector.texts(svc)).toString()
                    "flags" -> {
                        val p = com.autocoin.assistant.data.Prefs(svc)
                        if (intent.hasExtra("watch")) p.countdownWatch = intent.getBooleanExtra("watch", true)
                        "watch=${p.countdownWatch}"
                    }
                    "config_export" -> com.autocoin.assistant.data.ConfigIO.export(com.autocoin.assistant.data.Prefs(svc), false, "debug").also {
                        java.io.File(svc.cacheDir, "config_export.json").writeText(it)
                    }.length.toString() + " chars -> cache/config_export.json"
                    "config_import" -> {
                        val p = com.autocoin.assistant.data.Prefs(svc)
                        val text = intent.getStringExtra("text") ?: java.io.File(svc.cacheDir, intent.getStringExtra("file") ?: "config_import.json").readText()
                        com.autocoin.assistant.data.ConfigIO.apply(p, com.autocoin.assistant.data.ConfigIO.parse(text))
                    }
                    "schedule" -> {
                        val p = com.autocoin.assistant.data.Prefs(svc)
                        intent.getStringExtra("time")?.let { p.scheduleTime = it }
                        if (intent.hasExtra("on")) p.scheduleEnabled = intent.getBooleanExtra("on", false)
                        if (intent.getBooleanExtra("reset", false)) p.lastScheduledDay = ""
                        "on=${p.scheduleEnabled} time=${p.scheduleTime} last=${p.lastScheduledDay}"
                    }
                    "daily" -> com.autocoin.assistant.data.Prefs(svc).dailyHistory().joinToString(" | ")
                    // v1.1：在当前前台 App 上刷视频 sec 秒（配合 FakeFeedActivity）
                    "swipe_test" -> {
                        val pkg = intent.getStringExtra("pkg") ?: svc.foregroundPackage().orEmpty()
                        val sec = intent.getIntExtra("sec", 120)
                        "started=" + svc.runTask("刷视频测试") {
                            val r = com.autocoin.assistant.agent.SwipeRunner(svc, pkg).run(sec)
                            RunState.lastResult.value = r.toString()
                            Log.i(TAG, "SWIPE_RESULT $r")
                        }
                    }
                    "task" -> {
                        val p = com.autocoin.assistant.data.Prefs(svc)
                        val pkg = intent.getStringExtra("app").orEmpty()
                        var t = p.task(pkg)
                        if (intent.hasExtra("ads")) t = t.copy(doAds = intent.getBooleanExtra("ads", true))
                        if (intent.hasExtra("box")) t = t.copy(doBox = intent.getBooleanExtra("box", true))
                        if (intent.hasExtra("swipe")) t = t.copy(doSwipe = intent.getBooleanExtra("swipe", false))
                        if (intent.hasExtra("revisit")) t = t.copy(revisit = intent.getBooleanExtra("revisit", true))
                        if (intent.hasExtra("swipe_min")) t = t.copy(swipeMinutes = intent.getIntExtra("swipe_min", 30))
                        if (intent.hasExtra("lo")) t = t.copy(swipeMinSec = intent.getIntExtra("lo", 8))
                        if (intent.hasExtra("hi")) t = t.copy(swipeMaxSec = intent.getIntExtra("hi", 20))
                        if (intent.hasExtra("cpm")) t = t.copy(swipeCoinsPerMin = intent.getIntExtra("cpm", 0))
                        if (intent.hasExtra("cooldown")) t = t.copy(cooldownMin = intent.getIntExtra("cooldown", 0))
                        // v1.2：单次奖励金币下限
                        if (intent.hasExtra("min_ad")) t = t.copy(minAdCoins = intent.getIntExtra("min_ad", 0))
                        if (intent.hasExtra("min_box")) t = t.copy(minBoxCoins = intent.getIntExtra("min_box", 0))
                        if (intent.hasExtra("min_rate")) t = t.copy(minSwipeCoinsPerMin = intent.getIntExtra("min_rate", 0))
                        if (intent.getBooleanExtra("forget_widget", false)) p.forgetSwipeWidget(pkg)
                        // v1.3：任务顺序 order=swipe,ads,box,c1；真实名字 / 按钮；其他任务 custom="名字|按钮|说明"（clear_custom 清空）
                        run {
                            var l = t.taskList()
                            fun named(id: String, nameKey: String, btnKey: String) {
                                intent.getStringExtra(nameKey)?.let { v -> l = l.map { if (it.id == id) it.copy(name = v) else it } }
                                intent.getStringExtra(btnKey)?.let { v -> l = l.map { if (it.id == id) it.copy(button = v) else it } }
                            }
                            named(com.autocoin.assistant.data.TaskItem.ADS, "ad_name", "ad_btn")
                            named(com.autocoin.assistant.data.TaskItem.BOX, "box_name", "box_btn")
                            if (intent.getBooleanExtra("clear_custom", false)) l = l.filter { it.isBuiltIn }
                            intent.getStringExtra("custom")?.let { c ->
                                val f = c.split('|')
                                l = l + com.autocoin.assistant.data.TaskItem(com.autocoin.assistant.data.TaskItem.newCustomId(l), name = f[0], button = f.getOrElse(1) { "" }, note = f.getOrElse(2) { "" })
                            }
                            intent.getStringExtra("order")?.let { o ->
                                val ids = o.split(',').map { it.trim() }
                                l = ids.mapNotNull { id -> l.firstOrNull { it.id == id } } + l.filter { it.id !in ids }
                            }
                            t = t.withTaskList(l)
                        }
                        p.saveTask(t)
                        if (intent.hasExtra("until")) p.revisitUntil = intent.getStringExtra("until")!!
                        if (intent.hasExtra("revisit_on")) p.revisitEnabled = intent.getBooleanExtra("revisit_on", true)
                        "task=$t until=${p.revisitUntil} revisit=${p.revisitEnabled}"
                    }
                    "days" -> com.autocoin.assistant.data.Prefs(svc).appDays().toString()
                    else -> "unknown_cmd"
                }
            } catch (e: Exception) {
                "error=${e.javaClass.simpleName}:${e.message}"
            }
            Log.i(TAG, "RESULT cmd=$cmd $out")
            pending.finish()
        }
    }

    private companion object {
        const val TAG = "AutoCoinDbg"
    }
}
