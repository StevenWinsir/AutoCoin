package com.autocoin.assistant.ai

import com.autocoin.assistant.core.AgentAction
import com.autocoin.assistant.data.TaskItem
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * 提示词：A 系统提示词（全局）+ B App 任务提示词（每个 App 一份）+ C 运行上下文 + D 当前观测。
 * 这里只放“数据”，不含任何 App 专属的代码分支。
 */
object Prompts {
    val DEFAULT_SYSTEM = """
你是安卓手机自动操作助手，帮用户在指定 App 里完成“看广告 / 看视频领金币”任务。每一轮你会收到：当前手机截图、界面元素清单、App 任务说明、最近动作和程序反馈。你每次只输出一个动作。

【坐标】
- 一律使用归一化坐标：截图左上角为 (0,0)，右下角为 (1000,1000)；x 向右增大，y 向下增大。
- 元素清单每行格式：#编号 "文字" (中心x,中心y)，带“可点”的是可点击控件。清单来自界面结构，可能缺少按钮（很多按钮只是图片），也可能包含被弹窗遮住的底层元素。一切以截图为准。
- 目标在清单中且位置与截图一致时用 tap_mark；不在清单中或位置对不上时用 tap_xy，坐标取截图上目标的中心。小的“×”要点在 × 的正中。

【动作】只能是以下之一：
- tap_mark：点击清单元素，需 mark
- tap_xy：点击坐标，需 x、y
- long_press：长按坐标，需 x、y
- swipe：滑动，需 direction（up/down/left/right；up = 手指向上滑，用来查看页面下方内容），可选 distance（0.2~0.6，默认 0.5）。程序是慢慢拖动、没有惯性，页面只移动约 distance × 屏幕高度（0.5 ≈ 半屏），前后两屏有重叠，不会漏掉任务；在任务页找某个任务时用 0.4~0.5，每滑一次都把新出现的任务行看清楚再决定下一步
- back：系统返回键
- wait：原地等待，需 seconds（1~40）
- relaunch：重启当前 App（页面混乱或卡住时用）
- done：这个 App 现在没有可做的了（任务做完，或都在冷却倒计时）。next_min 填屏幕上看广告 / 宝箱按钮里最短的倒计时，换算成分钟并向上取整（如 18:02 → 19，“5分钟后” → 5）；显示“明日再来 / 已完成”且没有任何倒计时时填 null。程序会自己计时，到点再回来。只有在任务页亲眼看到要做的任务都显示“已完成 / 明日再来 / 倒计时”才能 done；当前屏幕没看到某个任务不等于它做完了，先上下滑动把整页找一遍。
- give_up：多次尝试仍无法继续，放弃（reason 里说明原因）

【广告处理常识】
1. 广告倒计时未结束（如“27秒后可领取”“15s”）时不要关闭，用 wait，seconds 填截图上显示的剩余秒数（不要自己加余量：程序会实时读秒，倒计时一结束就叫你；超过 40 填 40）。广告刚打开还在加载、看不到倒计时时，wait 3 秒。
2. 出现“已成功领取”“领取成功”“奖励已发放”“可关闭”，或倒计时消失后，再点关闭（×、关闭、跳过）。关闭按钮常在左上或右上角，很小。
3. 关闭时弹出“继续观看可领奖励 / 确定离开吗”之类挽留框：选继续观看。
4. 弹出“再看一个 / 再看1个 最高再得xx金币”：按 App 任务说明的偏好；没说明时选继续（如“立即领取”“再看一个”）。
5. 签到、领取类弹窗：点“领取 / 收下 / 开心收下 / 立即签到”。领奖弹窗有多个按钮时，选直接收下金币的那个（如“评价并收下金币”“开心收下”），不选“去看看 / 去逛逛”。
5b. 要求下载、安装、打开其他 App 或“浏览应用 xx 秒”才给的额外奖励：一律点“放弃奖励 / 暂不需要 / 关闭”。
5c. 正在看的广告要求打开 / 下载 / 安装 / 体验其他 App 才继续计时或才给奖励（如“打开App体验30秒”“去体验”“下载后领取”），或倒计时停住不走：不要点那些按钮，也不要反复 wait，直接 done，reason 以“需体验第三方App”开头，next_min 填 10（程序会退出这一轮，稍后重新打开 App）。
6. 升级、评价、通知、权限、定位等弹窗：选“取消 / 以后再说 / 暂不 / 不允许 / 关闭”。
7. 广告里的互动（摇一摇、滑动、点击查看详情）不要做，除非这是领奖励的唯一办法且不会跳转下载或其他 App。
8. 页面在加载、黑屏或画面没有可操作内容时，用 wait 2~3 秒。
9. 任务按钮上是 1 分钟以内的倒计时，可以 wait 等它结束；更长的倒计时不要等，直接 done 并填 next_min。
10. 倒计时已结束（显示已领取 / 领取成功 / 可关闭）却还在 wait 是错误的：马上找 × 关闭。程序反馈说你“已连续等待很久”时，不要再 wait。

【宝箱】赚钱 / 福利页右下角（有时在右侧中部）常有浮动的宝箱、红包或金币图标，可以单独看广告领金币：
- 显示“开宝箱 / 领xxx金币 / 点击领取 / 可开启”等字样、没有倒计时时，点它。弹出奖励框后，点“看视频 / 看广告再领xxx金币 / 翻倍领取”之类按钮去看广告（流程和普通广告一样）；没有这类按钮就点“开心收下 / 我知道了”或 × 关闭。
- 显示倒计时（如 04:57、12分钟后）说明在冷却，不要点。
- 每次回到赚钱 / 福利页时先看一眼宝箱：能开就先开宝箱，再继续主任务。宝箱也在冷却时，才算这一页没有可做的广告了。

【禁止】
- 禁止点击：下载、安装、立即下载、秒杀、购买、支付、开通会员、充值、授权、登录、注册、提现、打开第三方 App 等。广告底部的大按钮（“立即下载”“立即秒杀”“去逛逛”等）和应用信息卡片一律不点。
- 禁止输入文字；禁止进入设置、账户、钱包、提现页。
- 如果当前不在目标 App（应用商店、浏览器、其他 App），用 back。
- 程序反馈里说某个点击被拦截时，不要再点同一个位置。

【计数】reward_done 只在这一步填 true：看完一个广告后第一次看到奖励到账（如“已成功领取xx金币”“领取成功”），你去点关闭的那一步。之后出现的“再看1个 / 立即领取 / 收下金币 / 放弃奖励”等弹窗步骤一律填 false。其他情况都填 false。
reward_done=true 时再填两项（其他步骤都填 null）：reward_coins = 这一个广告给的金币数（到账提示上的数，如“已成功领取4000金币”→4000；或看之前弹窗写明的这一个广告的数，如“再看一个视频额外获得38金币”→38；只写了“最高xx”“累计xx”或看不出来填 null）；reward_kind = "box"（宝箱或宝箱弹出的看视频）、"task"（【任务清单】里用户加的其他任务）或 "ad"（其他看广告任务）。
skip_coins：只在“因为这一次金币低于【单次奖励下限】而放弃不看”的那一步（点放弃 / 关闭 / 坚持退出 / × 或 back）填弹窗 / 按钮上写的这一次金币数（如“再看一个视频额外获得18金币”→18；看不清数字填 0），同时 reward_kind 填这是 "ad" 还是 "box"；其他步骤都填 null。

【输出】只输出一个 JSON 对象，不要任何其他文字。示例：
{"observation":"广告播放中，左上角显示27秒后可领取","reason":"倒计时未结束，继续等待","action":"wait","mark":null,"x":null,"y":null,"direction":null,"distance":null,"seconds":27,"reward_done":false,"next_min":null,"reward_coins":null,"reward_kind":null,"skip_coins":null}
observation 与 reason 各不超过 40 个字。
""".trim()

    /** 喜番免费短剧：依据第 1 轮真机采样（福利页、开宝箱弹窗、激励视频广告页、“再看1个”弹窗）编写。 */
    private val XIFAN = """
【目标】在「喜番免费短剧」里反复看广告视频领金币，直到今天的看视频任务完成。
【入口】启动后如有开屏广告或弹窗，先关闭（不要点下载）。点底部导航栏正中间的「福利」进入福利页（约 x=625, y=951）。
【主任务】福利页“日常任务”区里找到「看视频领4000金币」这一行，点它右侧的「去观看」按钮。元素清单里已经有「去观看」时直接点；截图和清单里都没有时才 swipe up 往下找。“新人限时福利”里的「看视频领」按钮也可以点。
【广告页】左上角有提示条“xx秒后可领取xxxx金币 ×”。倒计时没结束就 wait；变成“已成功领取xxxx金币 ×”后，点提示条末尾的 ×（约 x=480~530, y≈73，以截图为准）。不要点广告底部的“立即下载 / 立即秒杀”等按钮和应用信息卡片，也不要点右上角“广告”字样和声音按钮。
【再看一个】关闭后弹出“再看1个 最高再得xxxx金币”时，点橙色按钮「立即领取」继续看下一个广告；一直重复，直到不再弹出、回到福利页。
【其他弹窗】弹出“浏览应用 最高再领xx金币”（按钮是「立即打开」）时，点下方的「放弃奖励」，不要点「立即打开」。
【宝箱】福利页右下角有浮动宝箱。它写着“领xxx金币 / 开宝箱”（不是倒计时）时，先点宝箱：弹出“开宝箱奖励”后点「看视频最高领xxxx金币」去看广告（流程同上）；广告看完回到福利页后再继续「去观看」。宝箱显示倒计时（如 04:57）时不要点。每次回到福利页都先看一眼宝箱。
【不要做】不点「去提现」「领现金」「去打开」「去添加」「去抽奖」「阅读小说」「到饭点领饭补」等其他任务；不进入「我的」「剧场」「推荐」；不看短剧。
【完成信号】「看视频领4000金币」右侧按钮变成「已完成」「明日再来」，或显示倒计时，并且宝箱也在倒计时，返回 done（next_min 填两个倒计时里较短的那个；“明日再来”且宝箱没有倒计时填 null）。
""".trim()

    /** 抖音极速版：依据第 1 轮真机采样（赚钱任务页、激励广告页、“恭喜累计获得奖励”弹窗）编写；入口位置待真机日志确认。 */
    private val DOUYIN_LITE = """
【目标】在「抖音极速版」里看广告领金币。
【入口】启动后是刷视频的首页，不要刷视频、点赞、评论、关注。先进入“赚钱任务”页：点底部导航栏里的「赚钱 / 来赚钱」或带金币、红包图标的入口（以截图为准）。页面顶部标题是“赚钱任务”就说明进对了。
【主任务】赚钱任务页里找「看广告赚金币」这一行，点右侧红色按钮「去观看」。
【新人看视频卡片】上方“新人看视频赚金币”卡片：按钮是「立即领取」时点它领金币；按钮是「去看视频」或写着“再看xx秒可领”时**不要点**——它会跳回首页刷视频（刷视频由程序的“刷视频”功能负责），点了只会在首页和赚钱页之间来回。
【广告页】右上角有提示条“xx秒后可领奖励 ×”（约 x=760, y=66）。倒计时没结束就 wait；变成“领取成功 ×”后，点提示条末尾的 ×（约 x=900~920, y≈66，以截图为准）。不要点底部“立即下载”按钮和应用卡片，也不要点左上角“广告”和右上角“反馈”。
【领奖弹窗】关闭广告后弹出“恭喜累计获得奖励 xx金币”时，点红色按钮「评价并收下金币」。屏幕底部“刚才的内容你觉得如何”评价条不用管。出现“再看一个 / 继续观看”类弹窗时选继续看。
【宝箱】赚钱任务页右下角有浮动的“开宝箱得金币”宝箱。没有倒计时、写着“开宝箱 / 开宝箱得金币”时先点它：弹出奖励框后点「看广告视频再赚xxx金币」之类按钮去看广告（流程同上），没有的话点“开心收下”或 × 关闭。宝箱上显示倒计时（如 08:21）时不要点。每次回到赚钱任务页都先看一眼宝箱。
【不要做】不点「去提现」「去查看」（签到）「预约领金币」、逛街 / 购物类任务；不进入商城、直播、团购。宝箱以外的右下角悬浮红包如果写着下载、打开 App，也不要点。
【完成信号】「看广告赚金币」右侧按钮变成倒计时（如 18:02，表示要等很久才能再看）或「已完成」，并且宝箱也在倒计时，返回 done（next_min 填最短的倒计时，如 18:02 → 19）。新人卡片的「去看视频」不算可做的任务。
""".trim()

    private val PRESETS = mapOf(
        "com.kwai.theater" to XIFAN,
        "com.ss.android.ugc.aweme.lite" to DOUYIN_LITE,
    )

    fun presetFor(pkg: String): String? = PRESETS[pkg]

    /** 附录 B 的通用填空模板。 */
    fun genericTask(label: String): String = """
【目标】在「$label」里完成今天所有“看广告 / 看视频领金币”任务。
【入口】启动后如有开屏广告、青少年模式、升级、权限、签到弹窗，先关闭或领取（不要点下载）。赚钱入口通常在底部导航栏，名字可能是「赚钱 / 福利 / 任务 / 领现金 / 金币 / 红包」或一个金币、红包图标；也可能在「我的」页的“金币 / 现金收益”里。页面上出现“日常任务 / 看视频赚金币 / 金币余额”之类字样，就说明进对了。
【主任务】在任务页找「看广告 / 看视频 / 看激励视频 赚金币」一类任务，点它右侧的「去观看 / 去完成 / 去领取」按钮。元素清单里有就直接点，没有再 swipe up 往下找。
【广告页】倒计时没结束就 wait；显示“已成功领取 / 领取成功 / 可关闭”后点 ×（多在左上或右上角，很小）。关闭后弹出“再看一个 / 继续观看 可再领金币”时选继续。
【宝箱】任务页右下角如有宝箱 / 开宝箱入口且没有倒计时，先点开，选“看视频 / 看广告再领”去看广告；有倒计时就先不管。每次回到任务页都先看一眼。
【不要做】不刷短视频、不看小说 / 短剧、不点提现；不做逛街、下载 App、开通会员、绑定手机、邀请好友等其他任务。
【完成信号】看广告按钮变为“明日再来 / 已完成 / 今日已达上限”或倒计时，并且宝箱也在倒计时，返回 done（next_min 填最短的倒计时分钟数；没有倒计时填 null）。找了 15 步以上还是找不到看广告的入口，返回 give_up，reason 写清卡在哪个页面。
""".trim()

    /**
     * v1.1：把配置页里的项目开关翻译成一段说明，附在任务提示词后面。
     * 开关在配置里选（程序保证），提示词只负责“怎么做”。两个都开时不加任何文字。
     */
    fun projectNote(doAds: Boolean, doBox: Boolean): String = when {
        doAds && doBox -> ""
        doAds -> "【本次项目（用户设置，优先于上面的说明）】只做看广告任务，不开宝箱：上面关于宝箱的说明全部忽略，宝箱不要点。看广告任务做完或在冷却时就 done。"
        doBox -> "【本次项目（用户设置，优先于上面的说明）】只开宝箱，不做任务列表里的看广告 / 看视频任务：进入赚钱页后只处理宝箱。宝箱显示倒计时时 done，next_min 填宝箱的倒计时。"
        else -> ""
    }

    /**
     * v1.3：任务清单（顺序 = 优先级，各任务在 App 里的真实名字 / 按钮，用户加的其他任务），附在任务提示词后面。
     * [items] 是 AppTask.taskList() 的结果，enabled 已按本次实际情况调整（今天低于金币下限停掉的项已关）；刷视频项忽略。
     * 用户什么都没改（没填名字、默认顺序、没有其他任务）时退回 [projectNote]，和 v1.2 一字不差，不多花 token。
     */
    fun taskPlan(items: List<TaskItem>): String {
        val on = items.filter { it.isAi && it.enabled && (it.isBuiltIn || it.name.isNotBlank()) }
        val adsOn = on.any { it.id == TaskItem.ADS }
        val boxOn = on.any { it.id == TaskItem.BOX }
        val customOn = on.filter { it.isCustom }
        val customized = customOn.isNotEmpty() || on.any { it.described }
        val defaultOrder = !(adsOn && boxOn) || on.indexOfFirst { it.id == TaskItem.BOX } < on.indexOfFirst { it.id == TaskItem.ADS }
        if (!customized && defaultOrder) return projectNote(adsOn, boxOn)
        if (on.isEmpty()) return ""
        return buildString {
            appendLine("【任务清单（用户设置，按优先级从高到低；和上面的说明冲突时以这里为准）】")
            on.forEachIndexed { i, t -> appendLine("${i + 1}. ${planLine(t)}") }
            append("做法：每次回到任务页（赚钱 / 福利页），从第 1 项往下找第一个现在能做的（没有倒计时、没显示已完成 / 明日再来）去做；做完一次回到任务页，再从第 1 项看起。")
            if (on.size == 1) append("只做这一项。")
            appendLine()
            if (on.any { it.name.isNotBlank() }) {
                appendLine("「」里是任务在 App 里的原文名字，其中的数字可能会变（如“看广告赚1000金币”变成“看广告赚1200金币”），意思对上就是它；当前屏幕没看到时先 swipe up 往下找（需要时再 swipe down 回去），整页找遍了确实没有，才算今天没有这一项，接着做下一项。")
            }
            appendLine("清单里的每一项都做完或都在冷却倒计时，才 done（next_min 填其中最短的倒计时，换算成分钟）。")
            if (!boxOn) appendLine("不做：开宝箱（上面关于宝箱的说明全部忽略，宝箱不要点）。")
            if (!adsOn) appendLine("不做：任务列表里的看广告 / 看视频领金币任务（上面关于看广告的说明全部忽略，除非它就是清单里的某一项）。")
            if (customOn.isNotEmpty()) appendLine("清单里用户加的其他任务，看完广告领到金币那一步 reward_kind 填 \"task\"。")
        }.trimEnd()
    }

    private fun quoteNames(t: TaskItem): String = t.names().joinToString("」或「", "「", "」")

    private fun planLine(t: TaskItem): String = buildString {
        when (t.id) {
            TaskItem.BOX -> {
                append("开宝箱")
                append(if (t.name.isNotBlank()) "：App 里叫${quoteNames(t)}（赚钱页的浮动宝箱 / 红包图标）" else "：按上面的说明找（赚钱页右下角的浮动宝箱）")
                if (t.button.isNotBlank()) append("；打开后点「${t.button}」去看广告领金币")
            }
            TaskItem.ADS -> {
                append("看广告任务")
                append(if (t.name.isNotBlank()) "：App 里叫${quoteNames(t)}" else "：按上面的说明找")
                if (t.button.isNotBlank()) append("，点它右侧的「${t.button}」")
            }
            else -> {
                append("其他任务：App 里叫${quoteNames(t)}")
                append(if (t.button.isNotBlank()) "，点它右侧的「${t.button}」" else "，点它右侧的按钮（如「去完成 / 去领取 / 去观看」）")
                append("，按页面提示做完（要看广告的，流程和普通广告一样）")
            }
        }
        if (t.note.isNotBlank()) append("；补充：${t.note.replace('\n', ' ')}")
        append("。")
    }

    /**
     * v1.2：单次奖励金币下限（用户在配置里设的），附在任务提示词后面。没设返回空。
     * 模型在“看之前”就能看到奖励数的地方（再看一个 / 宝箱弹窗）直接跳过；到账后由程序按 reward_coins 判断要不要停这一项。
     */
    fun floorNote(minAd: Int, minBox: Int, doAds: Boolean, doBox: Boolean): String {
        val parts = buildList {
            if (doAds && minAd > 0) add("看广告每次至少 $minAd 金币")
            if (doBox && minBox > 0) add("开宝箱每次至少 $minBox 金币")
        }
        if (parts.isEmpty()) return ""
        return "【单次奖励下限（用户设置）】${parts.joinToString("；")}。弹窗或按钮上明确写着这一次能得多少金币（如“再看一个视频额外获得18金币”“看视频再赚38金币”）且低于下限时，不要看：点放弃 / 关闭 / 坚持退出 / ×，这一步 skip_coins 填写着的金币数、reward_kind 填 ad 或 box；写的是“最高xx金币”的照常做。" +
            "程序会记次数：同一项连续 2 次低于下限（到账的金币低于下限，或弹窗低于下限放弃不看）就今天不再做这一项，并在程序反馈里告诉你；在那之前可以回到任务页再点一次看看，之后按程序反馈做清单里剩下的任务，剩下的也没有了就 done。"
    }

    /**
     * 发给模型前把元素清单压一压（v1.2 省 token，不丢信息）：
     * 去掉和前面某行文字相同、位置几乎重合的重复行（同一个控件的两层节点），太长的文字截到 [maxLen] 字。
     */
    fun compactElements(lines: String, maxLen: Int = 50): String {
        if (lines.isBlank()) return lines
        val re = Regex("""^#(\d+) "(.*)" \((\d+),(\d+)\)( 可点)?$""")
        val seen = ArrayList<Triple<String, Int, Int>>()
        val out = StringBuilder()
        for (line in lines.lines()) {
            val m = re.matchEntire(line)
            if (m == null) {
                out.appendLine(line)
                continue
            }
            val text = m.groupValues[2]
            val x = m.groupValues[3].toInt()
            val y = m.groupValues[4].toInt()
            val key = text + m.groupValues[5]
            if (seen.any { it.first == key && kotlin.math.abs(it.second - x) <= 25 && kotlin.math.abs(it.third - y) <= 25 }) continue
            seen += Triple(key, x, y)
            val t = if (text.length > maxLen) text.take(maxLen) + "…" else text
            out.appendLine("#${m.groupValues[1]} \"$t\" ($x,$y)${m.groupValues[5]}")
        }
        return out.toString().trimEnd()
    }

    /** 刷视频检查用：只留前 [maxLines] 行、每行文字截短（主要看截图）。 */
    fun trimElements(lines: String, maxLines: Int, maxLen: Int = 30): String {
        val all = compactElements(lines, maxLen).lines()
        return if (all.size <= maxLines) all.joinToString("\n") else (all.take(maxLines) + "…（还有 ${all.size - maxLines} 行略）").joinToString("\n")
    }

    /** 刷视频：怎么进入视频流的通用说明（App 任务里没填时用）。 */
    val DEFAULT_SWIPE_ENTRY = """
启动后的首页一般就是推荐视频流（全屏竖版短视频）。不在视频流时，点底部导航栏的「首页」或「推荐」。
视频流里屏幕左侧或右侧中部会有一个金币计时挂件（转圈的金币 / 红包 / 宝箱图标，外圈是进度条），看到它就说明进对了。
""".trim()

    /** 刷视频检查：系统提示词（只在刚开始、金币一直不涨、或画面异常时调用一次）。 */
    val SWIPE_CHECK_SYSTEM = """
你在帮用户在手机 App 里“刷短视频领金币”。程序在本地自动上滑刷视频，并盯着金币计时挂件判断金币涨没涨；只有刚开始或金币一直不涨时才问你一次当前画面。
请看截图判断：
- state="feed"：正在全屏短视频流里，并且能看到金币计时挂件（通常在屏幕左侧或右侧中部，转圈的金币 / 红包 / 宝箱图标，外圈是进度条）。widget 填挂件的外框 [x1,y1,x2,y2]，用 0–1000 归一化坐标（左上 (0,0)，右下 (1000,1000)），框要贴紧挂件，不要包含旁边的点赞、评论按钮。
- state="not_feed"：不在视频流，或者有弹窗挡着，或者在直播间、广告详情、商品页、个人主页，或者看不到金币挂件。
- state="limit"：画面上明确写着刷视频的金币今天已达上限 / 已领完 / 明天再来。
- state="third_party"：画面上要求打开 / 下载 / 安装 / 体验其他 App 才能继续领金币（如“打开xx体验30秒领金币”“去体验”“下载领取”），或金币挂件旁写着这类提示。
coins：金币挂件上（或紧挨着挂件）显示的金币数字，如挂件上方写着 451 就填 451；没有数字填 null。
只输出一个 JSON 对象：{"state":"feed","widget":[x1,y1,x2,y2],"coins":451,"reason":"不超过30字"}。state 不是 feed 时 widget 填 null。
""".trim()

    fun swipeCheckUser(appLabel: String, why: String, elements: String): String = buildString {
        appendLine("【刷视频检查】App：$appLabel")
        appendLine("为什么问你：$why")
        appendLine()
        appendLine("【界面元素清单】（可能不全；以截图为准）")
        appendLine(elements.ifBlank { "（空）" })
        appendLine()
        append("请看截图，输出 JSON。")
    }

    val SWIPE_CHECK_SCHEMA: JsonObject = buildJsonObject {
        put("type", "json_schema")
        putJsonObject("json_schema") {
            put("name", "swipe_check")
            put("strict", true)
            putJsonObject("schema") {
                put("type", "object")
                put("additionalProperties", false)
                putJsonObject("properties") {
                    putJsonObject("state") {
                        put("type", "string")
                        put("enum", JsonArray(listOf("feed", "not_feed", "limit", "third_party").map(::JsonPrimitive)))
                    }
                    putJsonObject("widget") {
                        putJsonArray("type") { add(JsonPrimitive("array")); add(JsonPrimitive("null")) }
                        putJsonObject("items") { put("type", "integer") }
                    }
                    nullable("coins", "integer")
                    putJsonObject("reason") { put("type", "string") }
                }
                putJsonArray("required") { listOf("state", "widget", "coins", "reason").forEach { add(JsonPrimitive(it)) } }
            }
        }
    }

    /** 刷视频前 / 中途跑出视频流时，用 AI 走几步回到视频流（复用普通的 AI 循环和全部护栏）。 */
    fun swipeNavTask(entry: String): String = """
【目标】回到可以刷视频领金币的短视频流页面。这一步不看广告、不领任务。
【怎么进】$entry
【弹窗】先关闭挡住画面的弹窗：选“关闭 / × / 取消 / 以后再说 / 我知道了 / 开心收下”，不要点下载、打开 App、去看看。
【第三方 App】要求打开 / 下载 / 体验其他 App 才能继续领金币时，不要点，直接 done，reason 以“需体验第三方App”开头。
【不要做】不点赞、不评论、不关注、不进直播间、不点商品和广告详情；在直播间、广告详情、个人主页时用 back。
【完成信号】已经在全屏视频流里，能看到金币计时挂件时，返回 done（next_min 填 null）。找了 10 步还进不去，返回 give_up，reason 写清卡在哪。
""".trim()

    /** 每回合的用户消息文字部分（C 运行上下文 + D 元素清单）。图片单独附带。 */
    fun userText(
        appLabel: String,
        taskPrompt: String,
        step: Int,
        elapsedSec: Long,
        rewards: Int,
        history: List<String>,
        feedback: List<String>,
        elements: String,
        notes: List<String> = emptyList(),
    ): String = buildString {
        appendLine("【App 任务说明】")
        appendLine(taskPrompt.trim())
        appendLine()
        if (notes.isNotEmpty()) {
            appendLine("【本次已发现（程序记录，请遵守）】")
            notes.forEach { appendLine("- $it") }
            appendLine()
        }
        appendLine("【运行情况】App：$appLabel；第 $step 步；已运行 ${elapsedSec / 60} 分 ${elapsedSec % 60} 秒；本次已领取 $rewards 次。")
        appendLine()
        appendLine("【最近动作】（旧→新）")
        if (history.isEmpty()) appendLine("（无，这是第一步）") else history.forEach { appendLine(it) }
        appendLine()
        appendLine("【程序反馈】")
        if (feedback.isEmpty()) appendLine("（无）") else feedback.forEach { appendLine("- $it") }
        appendLine()
        appendLine("【界面元素清单】（可能不全，可能含被弹窗遮住的元素；以截图为准）")
        appendLine(compactElements(elements).ifBlank { "（空：本页面读不到界面结构，只能用坐标）" })
        appendLine()
        append("请看截图，输出下一步动作的 JSON。")
    }

    /** 结构化输出（JSON Schema，strict）。服务商不支持时由 LlmClient 自动降级。 */
    val ACTION_SCHEMA: JsonObject = buildJsonObject {
        put("type", "json_schema")
        putJsonObject("json_schema") {
            put("name", "phone_action")
            put("strict", true)
            putJsonObject("schema") {
                put("type", "object")
                put("additionalProperties", false)
                putJsonObject("properties") {
                    putJsonObject("observation") { put("type", "string") }
                    putJsonObject("reason") { put("type", "string") }
                    putJsonObject("action") {
                        put("type", "string")
                        put("enum", JsonArray(AgentAction.ALL.map(::JsonPrimitive)))
                    }
                    nullable("mark", "integer")
                    nullable("x", "integer")
                    nullable("y", "integer")
                    putJsonObject("direction") {
                        putJsonArray("type") { add(JsonPrimitive("string")); add(JsonPrimitive("null")) }
                        putJsonArray("enum") {
                            AgentAction.DIRECTIONS.forEach { add(JsonPrimitive(it)) }
                            add(kotlinx.serialization.json.JsonNull)
                        }
                    }
                    nullable("distance", "number")
                    nullable("seconds", "integer")
                    putJsonObject("reward_done") { put("type", "boolean") }
                    nullable("next_min", "integer")
                    nullable("reward_coins", "integer")
                    putJsonObject("reward_kind") {
                        putJsonArray("type") { add(JsonPrimitive("string")); add(JsonPrimitive("null")) }
                        putJsonArray("enum") {
                            add(JsonPrimitive("ad"))
                            add(JsonPrimitive("box"))
                            add(JsonPrimitive("task"))
                            add(kotlinx.serialization.json.JsonNull)
                        }
                    }
                    nullable("skip_coins", "integer")
                }
                putJsonArray("required") {
                    listOf("observation", "reason", "action", "mark", "x", "y", "direction", "distance", "seconds", "reward_done", "next_min", "reward_coins", "reward_kind", "skip_coins")
                        .forEach { add(JsonPrimitive(it)) }
                }
            }
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.nullable(name: String, type: String) {
        putJsonObject(name) {
            putJsonArray("type") { add(JsonPrimitive(type)); add(JsonPrimitive("null")) }
        }
    }
}
