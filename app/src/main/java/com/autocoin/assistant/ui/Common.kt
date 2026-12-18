package com.autocoin.assistant.ui

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.autocoin.assistant.model.MarkInfo
import com.autocoin.assistant.model.ProbeRecord
import com.autocoin.assistant.service.AutoAccessibilityService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Permissions {
    fun isA11yEnabledInSettings(ctx: Context): Boolean {
        val s = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val me = ComponentName(ctx, AutoAccessibilityService::class.java)
        return s.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    fun isIgnoringBattery(ctx: Context): Boolean =
        ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)

    fun openA11ySettings(ctx: Context) = start(ctx, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))

    fun openAppDetails(ctx: Context) =
        start(ctx, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))

    @SuppressLint("BatteryLife")
    fun requestIgnoreBattery(ctx: Context) {
        val ok = start(ctx, Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")))
        if (!ok) start(ctx, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }

    private fun start(ctx: Context, intent: Intent): Boolean = runCatching {
        ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.isSuccess
}

private val TIME_FMT = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

fun formatTime(t: Long): String = TIME_FMT.format(Date(t))

@Composable
fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
fun ProbeSummary(r: ProbeRecord) {
    val small = MaterialTheme.typography.bodySmall
    Text("${formatTime(r.time)} · ${r.appLabel ?: "?"} · 来源 ${r.source}" + (r.pageTag?.let { " · $it" } ?: ""), style = small)
    Text("包名：${r.pkg ?: "未知"}", style = small)
    Text(
        if (r.screenshotOk) "截图：成功 ${r.screenW}×${r.screenH}，耗时 ${r.shotMs}ms" + (if (r.black) "，⚠黑屏" else "")
        else "截图：失败（${r.screenshotError}）",
        style = small,
    )
    Text(
        "节点：共 ${r.stats.total}，文字 ${r.stats.text}，可交互 ${r.stats.interactive}，窗口 ${r.stats.windows}" +
            (if (r.stats.hasWebView) "，含 WebView" else "") + (if (r.stats.truncated) "，已截断" else "") +
            "，耗时 ${r.nodeMs}ms",
        style = small,
    )
    Text("编号：${r.marksCount} 个", style = small)
}

@Composable
fun MarksList(marks: List<MarkInfo>) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) {
        Text(if (expanded) "收起编号清单" else "展开编号清单（${marks.size}）")
    }
    if (expanded) {
        marks.forEach { m ->
            Text(
                "#${m.id}  ${m.label.ifEmpty { "（无文字）" }}  [${m.cls}]  (${m.nx},${m.ny})" + if (!m.interactive) " 非可点击" else "",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
fun ProbeImage(bitmap: Bitmap?) {
    if (bitmap == null) {
        Text("（无截图）", style = MaterialTheme.typography.bodySmall)
        return
    }
    Image(
        bitmap = bitmap.asImageBitmap(),
        contentDescription = "带编号的截图",
        modifier = Modifier.fillMaxWidth(),
        contentScale = ContentScale.FillWidth,
    )
}
