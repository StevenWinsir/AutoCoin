package com.autocoin.assistant.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.autocoin.assistant.service.AutoAccessibilityService
import com.autocoin.assistant.service.RunState

/** 靶场按钮计数（只在主线程读写）。 */
object TapRangeState {
    const val SIZE = 20
    val counts = mutableStateListOf<Int>().apply { repeat(SIZE) { add(0) } }

    fun reset() {
        for (i in counts.indices) counts[i] = 0
    }

    fun snapshot(): List<Int> = counts.toList()
}

/**
 * 点击靶场：20 个按钮 B1–B20，每个按钮下方显示被点中的次数。
 * 自动测试会用“编号-节点点击 / 编号-手势点击 / 坐标点击”三种方式随机点击并核对计数。
 */
@Composable
fun TapRangeScreen(onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val svc by AutoAccessibilityService.instance.collectAsStateWithLifecycle()
    val task by RunState.task.collectAsStateWithLifecycle()
    val result by RunState.lastResult.collectAsStateWithLifecycle()
    val status by RunState.status.collectAsStateWithLifecycle()

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().systemBarsPadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onClose) { Text("返回") }
                Button(
                    enabled = svc != null && task == null,
                    onClick = {
                        TapRangeState.reset()
                        svc?.startTapRangeTest(20)
                    },
                ) { Text("自动测试（3 种方式各 20 次）") }
            }
            Text(
                if (task != null) "进行中：$status" else (result ?: "也可以手动点按钮，验证计数是否正常。"),
                style = MaterialTheme.typography.bodySmall,
            )
            Text("总点击次数：${TapRangeState.counts.sum()}", style = MaterialTheme.typography.bodySmall)
            for (row in 0 until 5) {
                Row(Modifier.fillMaxWidth().weight(1f)) {
                    for (col in 0 until 4) {
                        val k = row * 4 + col
                        Column(
                            Modifier.weight(1f).fillMaxHeight().padding(4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Button(
                                onClick = { TapRangeState.counts[k] = TapRangeState.counts[k] + 1 },
                                modifier = Modifier.fillMaxWidth().weight(1f),
                            ) { Text("B${k + 1}") }
                            Spacer(Modifier.padding(1.dp))
                            Text("次数 ${TapRangeState.counts[k]}", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
    }
}
