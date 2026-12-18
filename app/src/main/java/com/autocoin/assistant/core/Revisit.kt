package com.autocoin.assistant.core

/**
 * v1.3.1：一个 App 的 AI 项目这一次结束后，要不要、几点再回来（纯函数，方便单元测试）。
 *
 * 修复真机“做着做着提示‘轮转结束’，实际还有任务没做”：以前除了模型报告了倒计时（done + next_min）的情况，
 * 其余结束方式都会让这个 App 今天不再回来：
 * - 模型 done 但 next_min 为空（常见误判：任务页滑过头没看到任务、倒计时不在当前屏幕里）→ 直接“完成”；
 * - 模型 give_up / 恢复多次仍卡住 / 多次跑出 App / 启动失败 / 模型连续失败 →“放弃 / 失败”，调度器永不重试；
 * 只剩一个 App 时，轮转就这样结束了。
 *
 * 现在的规则（只在“冷却后再来”打开、且是 ▶ 轮转时生效）：
 * - done + next_min：和以前一样，冷却到点再来；
 * - done 但没有 next_min：[RECHECK_MIN] 分钟后回来复查一次；复查也没领到、模型又说今天做完了，才算真的完成；
 * - 放弃 / 失败 / 时长步数到上限：歇一会儿（[ERROR_RETRY_MIN] × 连续空跑次数，到上限的歇 [LIMIT_REST_MIN]）再来，
 *   并清掉页面栈重启 App；连续 [MAX_EMPTY_ERRORS] 次一个金币都没领到才今天放弃；
 * - 冷却 / 第三方 App 退出后再来，连续 [MAX_EMPTY_RUNS] 次一个都没领到，今天不再来（防止空耗调用）。
 * 领到过金币的一次运行会把“连续空跑”清零。
 */
object Revisit {
    const val GAVE_UP = "放弃"
    const val FAILED = "失败"
    const val STOPPED = "已停止"

    /** 模型读的是“几分钟后”，向上取整后再多等 30 秒，避免到点时按钮还没刷新。 */
    const val COOLDOWN_MARGIN_MS = 30_000L
    const val RECHECK_MIN = 30
    const val ERROR_RETRY_MIN = 10
    const val LIMIT_REST_MIN = 30
    const val MAX_EMPTY_ERRORS = 3
    const val MAX_EMPTY_RUNS = 5

    data class Input(
        /** AgentRunner 的结束状态（与 AppDay 常量一致）。 */
        val status: String,
        val reason: String,
        /** 这一次领到几次。 */
        val rewards: Int,
        val nextMin: Int?,
        val thirdParty: Boolean,
        /** 用户设的固定冷却分钟（0 = 按模型读的）。 */
        val fixedCooldownMin: Int,
        /** 之前连续几次一个都没领到。 */
        val emptyRuns: Int,
        /** 之前连续几次以“done 且没有倒计时”结束。 */
        val nullDones: Int,
        val now: Long,
        val untilMs: Long,
    )

    /**
     * @param nextAt 非空 = 改成“冷却中”，到这个时间再来
     * @param final 非空 = 今天不再来（值是原因，写日志 / 显示）
     * 两个都空 = 保持原状态（和以前一样，例如“每次最多领取”到了，或手动停止）
     */
    data class Plan(
        val nextAt: Long?,
        val final: String?,
        val emptyRuns: Int,
        val nullDones: Int,
        val restart: Boolean = false,
        val note: String = "",
    )

    fun plan(i: Input): Plan {
        val productive = i.rewards > 0
        val empty = if (productive) 0 else i.emptyRuns + 1

        fun again(min: Int, why: String, nullDones: Int = 0, restart: Boolean = false): Plan {
            val at = i.now + min * 60_000L + COOLDOWN_MARGIN_MS
            return if (at < i.untilMs) {
                Plan(at, null, empty, nullDones, restart, "$why，$min 分钟后再来")
            } else {
                Plan(null, "$why，但 $min 分钟后已超过最晚时间，今天不再回来", empty, nullDones)
            }
        }

        fun stop(why: String) = Plan(null, why, empty, 0)

        return when (i.status) {
            Planner.DONE -> when {
                i.thirdParty ->
                    if (empty >= MAX_EMPTY_RUNS) stop("连续 $empty 次一个金币都没领到（广告要体验第三方 App），今天不再来")
                    else again(i.nextMin ?: 10, "广告要体验第三方 App", restart = true)
                i.nextMin != null ->
                    if (empty >= MAX_EMPTY_RUNS) stop("连续 $empty 次回来都没领到金币，今天不再来")
                    else again(i.fixedCooldownMin.takeIf { it > 0 } ?: i.nextMin, "冷却中")
                // 模型说今天做完了：上一次也是这么说、而且这一次一个都没领到，才算真的做完
                !productive && i.nullDones >= 1 -> stop("复查确认今天没有可做的了")
                else -> again(RECHECK_MIN, "模型判断今天做完了（没有倒计时），稍后回来复查一次", nullDones = i.nullDones + 1)
            }
            Planner.LIMIT ->
                // “已领取 x 次，达到本 App 设定的 x 次”：等其他 App 跑完就接着来（调度器按结束时间排队），不在这里处理
                if (i.reason.startsWith("已领取")) Plan(null, null, 0, 0)
                else if (empty >= MAX_EMPTY_ERRORS) stop("连续 $empty 次到上限都没领到金币，今天不再来")
                else again(LIMIT_REST_MIN, "到时长 / 步数上限", restart = true)
            GAVE_UP, FAILED ->
                if (empty >= MAX_EMPTY_ERRORS) stop("连续 $empty 次中途放弃 / 失败且没领到金币，今天不再来")
                else again(ERROR_RETRY_MIN * empty.coerceAtLeast(1), "中途${i.status}", restart = true)
            else -> Plan(null, null, i.emptyRuns, i.nullDones)
        }
    }
}
