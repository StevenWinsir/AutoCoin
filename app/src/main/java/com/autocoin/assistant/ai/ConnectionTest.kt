package com.autocoin.assistant.ai

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.util.Base64
import com.autocoin.assistant.data.LlmCompat
import com.autocoin.assistant.data.Prefs
import java.io.ByteArrayOutputStream

/** “测试连接”：发一张纯红色小图 + 一句文字，同时验证连通性、Key、模型名和识图能力。 */
object ConnectionTest {
    suspend fun run(prefs: Prefs): String {
        if (prefs.model.isBlank()) return "❌ 请先填写模型名"
        if (LlmClient.endpoint(prefs.baseUrl) == null) return "❌ Base URL 需以 http:// 或 https:// 开头"
        val res = LlmClient(prefs).chat(
            system = "你是接口连通性测试助手。",
            userText = "这是一张纯色图片。请只输出 JSON：{\"ok\":true,\"color\":\"图片的颜色（中文一个字）\"}",
            imageJpegBase64 = redImage(),
            useSchema = false,
        )
        if (!res.ok) return "❌ ${res.error}"
        val vision = if (res.content.contains("红") || res.content.contains("red", ignoreCase = true)) "✅ 能识图" else "⚠ 没认出红色，模型可能不支持图片"
        val c = prefs.compat
        val fmt = when (c.responseFormat) {
            LlmCompat.RF_SCHEMA -> "JSON Schema（待首次运行确认）"
            LlmCompat.RF_OBJECT -> "JSON 模式"
            else -> "仅提示词约束"
        }
        return buildString {
            appendLine("✅ 连接成功 · 用时 ${"%.1f".format(res.latencyMs / 1000.0)} 秒 · token ${res.tokensIn}+${res.tokensOut}")
            appendLine(vision)
            appendLine("模型回复：${res.content.trim().take(120)}")
            append("输出格式：$fmt")
            if (!c.sendTemperature) append("；不发送 temperature")
            if (c.useCompletionTokens) append("；使用 max_completion_tokens")
            res.note?.let { append("\n$it") }
        }
    }

    private fun redImage(): String {
        val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawColor(Color.rgb(230, 20, 20))
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, bos)
        bmp.recycle()
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }
}
