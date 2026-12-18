package com.autocoin.assistant.model

import kotlinx.serialization.Serializable

/** 截图上的一个编号框。left..bottom 是真实屏幕像素，nx/ny 是中心点的 0–1000 归一化坐标。 */
@Serializable
data class MarkInfo(
    val id: Int,
    val label: String,
    val cls: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val nx: Int,
    val ny: Int,
    val interactive: Boolean,
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

/** 节点树统计，用于《页面感知调研表》。 */
@Serializable
data class NodeStats(
    val total: Int = 0,
    val text: Int = 0,
    val interactive: Int = 0,
    val hasWebView: Boolean = false,
    val windows: Int = 0,
    val truncated: Boolean = false,
)

/** 一次采样的落盘记录；pageTag / closeCovered / note 由用户在日志页补填。 */
@Serializable
data class ProbeRecord(
    val id: String,
    val time: Long,
    val source: String,
    val pkg: String? = null,
    val appLabel: String? = null,
    val screenW: Int,
    val screenH: Int,
    val screenshotOk: Boolean,
    val screenshotError: String? = null,
    val black: Boolean = false,
    val darkRatio: Double? = null,
    val hash: String? = null,
    val stats: NodeStats = NodeStats(),
    val marksCount: Int = 0,
    val marks: List<MarkInfo> = emptyList(),
    val shotMs: Long = 0,
    val nodeMs: Long = 0,
    val pageTag: String? = null,
    val closeCovered: Boolean? = null,
    val note: String = "",
)

@Serializable
data class EventRecord(val time: Long, val type: String, val message: String)

object PageTags {
    val ALL = listOf("首页", "赚钱页", "广告播放", "广告结束", "弹窗", "其他")
}

/** 一次 AI 运行（单个 App）。endReason 为空表示仍在运行或被强制中断。 */
@Serializable
data class RunRecord(
    val id: String,
    val pkg: String,
    val appLabel: String,
    val model: String,
    val startTime: Long,
    val endTime: Long? = null,
    val endReason: String? = null,
    val steps: Int = 0,
    val calls: Int = 0,
    val tokensIn: Long = 0,
    val tokensOut: Long = 0,
    val rewards: Int = 0,
    val parseFails: Int = 0,
    val blocked: Int = 0,
    val systemPrompt: String = "",
    val taskPrompt: String = "",
    /** 第 3 轮：所属轮转批次与位置（如 "2/3"）；单独运行时为空。 */
    val batchId: String = "",
    val batchPos: String = "",
)

/** 运行中的一步。image 为发给模型的截图（已叠加本步动作的落点标记）。 */
@Serializable
data class StepRecord(
    val n: Int,
    val time: Long,
    val pkg: String? = null,
    val kind: String = "ai",
    val action: String? = null,
    val brief: String = "",
    val observation: String = "",
    val reason: String = "",
    val result: String = "",
    val ok: Boolean = true,
    val rewardDone: Boolean = false,
    val feedback: List<String> = emptyList(),
    val elements: String = "",
    val raw: String = "",
    val latencyMs: Long = 0,
    val tokensIn: Long = 0,
    val tokensOut: Long = 0,
    val hash: String? = null,
    val image: String? = null,
)
