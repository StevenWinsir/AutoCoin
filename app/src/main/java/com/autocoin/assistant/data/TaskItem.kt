package com.autocoin.assistant.data

import kotlinx.serialization.Serializable

/**
 * v1.3：App 里的一个领金币任务（顺序 = 优先级，从上到下）。
 *
 * - 内置三项：[ADS] 看广告任务、[BOX] 开宝箱、[SWIPE] 刷视频。它们的开关仍存在 [AppTask.doAds] / [AppTask.doBox] / [AppTask.doSwipe]
 *   （老配置、导入导出、调试命令都按这几个字段走），这里的 [enabled] 对内置项不生效，以 [AppTask.taskList] 返回的为准。
 * - 自定义项（id 以 "c" 开头）：用户自己加的其他 AI 任务，例如“看短剧领金币”“签到”“看直播领金币”。
 *
 * [name] 是这个任务在 App 里显示的真实名字（多个叫法用 / 分隔，如“看广告赚金币 / 看视频赚金币”），
 * [button] 是要点的按钮文字（如“去观看”“去领取”），[note] 是补充说明（位置、弹窗、完成标志等）。
 * 三个都可以留空：内置项留空时按任务提示词里的说明找。
 */
@Serializable
data class TaskItem(
    val id: String,
    val enabled: Boolean = true,
    val name: String = "",
    val button: String = "",
    val note: String = "",
) {
    val isBuiltIn: Boolean get() = id in BUILT_IN
    val isCustom: Boolean get() = !isBuiltIn
    /** 由 AI 循环处理（看广告 / 开宝箱 / 自定义）；刷视频是本地上滑。 */
    val isAi: Boolean get() = id != SWIPE

    /** 填了任何“怎么找”的信息。 */
    val described: Boolean get() = name.isNotBlank() || button.isNotBlank() || note.isNotBlank()

    /** 界面上显示的名字。 */
    val title: String
        get() = when (id) {
            ADS -> "看广告任务"
            BOX -> "开宝箱"
            SWIPE -> "刷视频"
            else -> names().firstOrNull() ?: "（未命名任务）"
        }

    /** 拆开的多个叫法（/、|、换行分隔；不按逗号拆，免得“1,000金币”被拆开）。 */
    fun names(): List<String> = splitNames(name)

    companion object {
        const val ADS = "ads"
        const val BOX = "box"
        const val SWIPE = "swipe"
        val BUILT_IN = setOf(ADS, BOX, SWIPE)

        /** 默认顺序与 v1.2 及以前的行为一致：每次回到任务页先看宝箱，再做看广告；刷视频填冷却空档。 */
        val DEFAULT_ORDER = listOf(BOX, ADS, SWIPE)

        fun splitNames(s: String): List<String> =
            s.split('/', '／', '|', '｜', '\n').map { it.trim() }.filter { it.isNotEmpty() }

        /** 新的自定义任务 id（c1、c2…，不和已有的重复）。 */
        fun newCustomId(existing: List<TaskItem>): String {
            var n = 1
            val ids = existing.map { it.id }.toSet()
            while ("c$n" in ids) n++
            return "c$n"
        }
    }
}

/**
 * 规范化后的任务列表：按用户排好的顺序，去重，补齐缺的内置项（按默认顺序插到合适位置），
 * 内置项的开关取 doAds / doBox / doSwipe。
 */
fun AppTask.taskList(): List<TaskItem> {
    val out = ArrayList<TaskItem>()
    val seen = HashSet<String>()
    for (it in items) {
        if (it.id.isBlank() || !seen.add(it.id)) continue
        out += it
    }
    // 缺的内置项：放在默认顺序里它后面那一项的前面（没有就放最后）
    for ((i, id) in TaskItem.DEFAULT_ORDER.withIndex()) {
        if (id in seen) continue
        val after = TaskItem.DEFAULT_ORDER.drop(i + 1)
        val pos = out.indexOfFirst { it.id in after }.let { if (it < 0) out.size else it }
        out.add(pos, TaskItem(id))
        seen += id
    }
    return out.map {
        when (it.id) {
            TaskItem.ADS -> it.copy(enabled = doAds)
            TaskItem.BOX -> it.copy(enabled = doBox)
            TaskItem.SWIPE -> it.copy(enabled = doSwipe)
            else -> it
        }
    }
}

/** 用编辑好的任务列表更新：内置项开关同步回 doAds / doBox / doSwipe；自定义项没填名字的丢掉。 */
fun AppTask.withTaskList(list: List<TaskItem>): AppTask {
    val clean = list.filter { it.isBuiltIn || it.name.isNotBlank() }
        .map { it.copy(name = it.name.trim(), button = it.button.trim(), note = it.note.trim()) }
        .distinctBy { it.id }
    fun on(id: String, old: Boolean) = clean.firstOrNull { it.id == id }?.enabled ?: old
    return copy(
        items = clean,
        doAds = on(TaskItem.ADS, doAds),
        doBox = on(TaskItem.BOX, doBox),
        doSwipe = on(TaskItem.SWIPE, doSwipe),
    )
}

/** 启用且填了名字的自定义任务。 */
fun AppTask.customTasks(): List<TaskItem> = taskList().filter { it.isCustom && it.enabled && it.name.isNotBlank() }

/**
 * 刷视频排在所有启用的 AI 任务前面：先把今天刷视频的时间刷完，再做 AI 任务。
 * 否则（默认）刷视频只用来填 AI 任务冷却的空档。没有启用的 AI 任务时返回 false。
 */
fun AppTask.swipeFirst(): Boolean = doSwipe && swipeBeforeAi(taskList())

/** 列表里刷视频排在所有启用的 AI 任务前面（不看刷视频本身开没开）；没有启用的 AI 任务时返回 false。 */
fun swipeBeforeAi(list: List<TaskItem>): Boolean {
    val s = list.indexOfFirst { it.id == TaskItem.SWIPE }
    val firstAi = list.indexOfFirst { it.isAi && it.enabled && (it.isBuiltIn || it.name.isNotBlank()) }
    // 只有刷视频、没有 AI 任务时无所谓先后（和以前一样，用来填别的 App 的空档）
    return s >= 0 && firstAi >= 0 && s < firstAi
}
