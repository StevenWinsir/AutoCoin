package com.autocoin.assistant.service

import android.graphics.Bitmap
import com.autocoin.assistant.model.ProbeRecord
import com.autocoin.assistant.perception.Observation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull

data class ProbeView(val record: ProbeRecord, val marked: Bitmap?)

/** AI 运行的实时概况（运行页展示用）。 */
data class AgentView(
    val runId: String,
    val appLabel: String,
    val step: Int = 0,
    val calls: Int = 0,
    val rewards: Int = 0,
    val tokens: Long = 0,
    val lastLine: String = "",
)

/** 轮转中某个 App 的状态（运行页 / 悬浮条汇总）。 */
data class QueueItem(
    val pkg: String,
    val label: String,
    val status: String,
    val rewards: Int = 0,
    val calls: Int = 0,
    val reason: String = "",
    /** v1.1：本次轮转里跑了几次 AI 项目、刷了多少秒视频。 */
    val runs: Int = 0,
    val swipeSec: Int = 0,
)

/** 一次轮转的实时概况。 */
data class RotationView(val batchId: String, val items: List<QueueItem>, val index: Int, val finished: Boolean = false, val summary: String = "")

/** 服务与界面共享的运行状态。 */
object RunState {
    val status = MutableStateFlow("无障碍服务未连接")
    val task = MutableStateFlow<String?>(null)
    val lastProbe = MutableStateFlow<ProbeView?>(null)
    val lastResult = MutableStateFlow<String?>(null)
    val agent = MutableStateFlow<AgentView?>(null)
    val rotation = MutableStateFlow<RotationView?>(null)

    /** 非空 = 已暂停（值为原因）。暂停期间任务协程仍在，▶ 继续，■ 停止。 */
    val paused = MutableStateFlow<String?>(null)
    private val resumeSignal = Channel<Unit>(Channel.CONFLATED)

    fun resume() {
        resumeSignal.trySend(Unit)
    }

    /**
     * 暂停直到用户点“继续”，或 [autoCheck] 返回 true（每 [checkEverySec] 秒检查一次，例如网络恢复）。
     * 被取消（■）时直接抛出 CancellationException。
     */
    suspend fun pauseUntil(reason: String, checkEverySec: Int = 15, autoCheck: suspend () -> Boolean) {
        resumeSignal.tryReceive() // 丢掉之前残留的信号
        paused.value = reason
        setStatus("⏸ $reason")
        try {
            while (true) {
                val manual = withTimeoutOrNull(checkEverySec * 1000L) { resumeSignal.receive() }
                if (manual != null || autoCheck()) return
            }
        } finally {
            paused.value = null
        }
    }

    /** 最近一次观测（含节点引用），供“点编号”使用。 */
    @Volatile
    var lastObservation: Observation? = null

    fun setStatus(s: String) {
        status.value = s
    }
}
