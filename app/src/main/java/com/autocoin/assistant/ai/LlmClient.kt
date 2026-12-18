package com.autocoin.assistant.ai

import android.os.SystemClock
import com.autocoin.assistant.data.LlmCompat
import com.autocoin.assistant.data.Prefs
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * OpenAI 兼容 Chat Completions 客户端（直接调 REST，不引入 SDK）。
 * - 400 报错提到 response_format / max_tokens / temperature 时自动降级重试，并把结果记到 Prefs。
 * - 网络错误、429、5xx 最多重试 2 次（指数退避）。
 * - 请求可被协程取消（点 ■ 立即生效）。
 * - 日志里不出现 Key 和请求头。
 */
class LlmClient(private val prefs: Prefs) {

    data class Result(
        val ok: Boolean,
        val content: String = "",
        val error: String? = null,
        val httpCode: Int = 0,
        val tokensIn: Long = 0,
        val tokensOut: Long = 0,
        val latencyMs: Long = 0,
        val finishReason: String? = null,
        val attempts: Int = 1,
        val note: String? = null,
        /** v1.2：输入里命中服务商提示词缓存的 token（服务商返回了才有）。 */
        val tokensCached: Long = 0,
    )

    private class Http(val code: Int, val body: String)

    private val json = Json { ignoreUnknownKeys = true }

    /** 发送一轮对话。imageJpegBase64 为空时只发文字。useSchema=false 时不带 response_format（测试连接用）。 */
    suspend fun chat(system: String, userText: String, imageJpegBase64: String?, useSchema: Boolean = true, schema: JsonObject = Prompts.ACTION_SCHEMA): Result {
        val key = prefs.apiKey
        val url = endpoint(prefs.baseUrl) ?: return Result(false, error = "Base URL 格式不对：${prefs.baseUrl}", httpCode = -1)
        if (prefs.model.isBlank()) return Result(false, error = "未填写模型名", httpCode = -1)

        var compat = prefs.compat
        val notes = ArrayList<String>()
        var attempts = 0
        var transientRetries = 0
        val start = SystemClock.elapsedRealtime()

        while (true) {
            attempts++
            val body = buildBody(system, userText, imageJpegBase64, compat, useSchema, schema)
            val http = try {
                post(url, key, body)
            } catch (e: IOException) {
                if (transientRetries < 2) {
                    transientRetries++
                    delay(2000L shl (transientRetries - 1))
                    continue
                }
                return Result(false, error = networkError(e), latencyMs = elapsed(start), attempts = attempts)
            }

            if (http.code in 200..299) {
                return parseSuccess(http.body, elapsed(start), attempts, notes.joinToString("；").ifEmpty { null })
            }

            val msg = errorMessage(http.body)
            if (http.code == 400 || http.code == 422) {
                val lower = msg.lowercase()
                val next = downgrade(compat, lower, useSchema)
                if (next != null && attempts <= 5) {
                    notes += describe(compat, next)
                    compat = next
                    prefs.compat = next
                    continue
                }
            }
            if ((http.code == 429 || http.code >= 500) && transientRetries < 2) {
                transientRetries++
                delay(if (http.code == 429) 5000L * transientRetries else 2000L shl (transientRetries - 1))
                continue
            }
            return Result(false, error = httpError(http.code, msg), httpCode = http.code, latencyMs = elapsed(start), attempts = attempts)
        }
    }

    /** 根据 400 报错内容决定降级方式；无法判断时返回 null。 */
    private fun downgrade(c: LlmCompat, lower: String, useSchema: Boolean): LlmCompat? = when {
        useSchema && c.responseFormat < LlmCompat.RF_NONE &&
            (lower.contains("response_format") || lower.contains("json_schema") || lower.contains("json_object") ||
                lower.contains("structured") || lower.contains("schema")) ->
            c.copy(responseFormat = c.responseFormat + 1)
        !c.useCompletionTokens && lower.contains("max_tokens") -> c.copy(useCompletionTokens = true)
        c.sendTemperature && lower.contains("temperature") -> c.copy(sendTemperature = false)
        else -> null
    }

    private fun describe(old: LlmCompat, new: LlmCompat): String = when {
        new.responseFormat != old.responseFormat ->
            "服务商不支持${if (old.responseFormat == LlmCompat.RF_SCHEMA) " JSON Schema" else " JSON 模式"}，已自动降级"
        new.useCompletionTokens != old.useCompletionTokens -> "已改用 max_completion_tokens"
        else -> "该模型不支持 temperature，已去掉"
    }

    private fun buildBody(system: String, userText: String, image: String?, c: LlmCompat, useSchema: Boolean, schema: JsonObject): String {
        val obj = buildJsonObject {
            put("model", prefs.model)
            put(
                "messages",
                buildJsonArray {
                    add(buildJsonObject { put("role", "system"); put("content", system) })
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put(
                                "content",
                                buildJsonArray {
                                    add(buildJsonObject { put("type", "text"); put("text", userText) })
                                    if (image != null) {
                                        add(
                                            buildJsonObject {
                                                put("type", "image_url")
                                                putJsonObject("image_url") {
                                                    put("url", "data:image/jpeg;base64,$image")
                                                    put("detail", "high")
                                                }
                                            },
                                        )
                                    }
                                },
                            )
                        },
                    )
                },
            )
            if (c.sendTemperature) put("temperature", prefs.temperature)
            put(if (c.useCompletionTokens) "max_completion_tokens" else "max_tokens", prefs.maxOutputTokens)
            if (useSchema) {
                when (c.responseFormat) {
                    LlmCompat.RF_SCHEMA -> put("response_format", schema)
                    LlmCompat.RF_OBJECT -> put("response_format", buildJsonObject { put("type", "json_object") })
                }
            }
        }
        return obj.toString()
    }

    private fun parseSuccess(body: String, latency: Long, attempts: Int, note: String?): Result {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: return Result(false, error = "返回不是 JSON：${body.take(120)}", httpCode = 200, latencyMs = latency, attempts = attempts)
        val choice = (root["choices"] as? JsonArray)?.firstOrNull()?.jsonObject
            ?: return Result(false, error = "返回里没有 choices：${body.take(160)}", httpCode = 200, latencyMs = latency, attempts = attempts)
        val message = choice["message"]?.jsonObject
        val content = when (val c = message?.get("content")) {
            is JsonPrimitive -> c.contentOrNull.orEmpty()
            is JsonArray -> c.joinToString("") { part ->
                (part as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
            }
            else -> ""
        }
        val refusal = (message?.get("refusal") as? JsonPrimitive)?.contentOrNull
        val finish = (choice["finish_reason"] as? JsonPrimitive)?.contentOrNull
        val usage = root["usage"] as? JsonObject
        val tin = (usage?.get("prompt_tokens") as? JsonPrimitive)?.longOrNull ?: 0
        val tout = (usage?.get("completion_tokens") as? JsonPrimitive)?.longOrNull ?: 0
        // OpenAI：prompt_tokens_details.cached_tokens；DeepSeek：prompt_cache_hit_tokens；部分代理：cache_read_input_tokens
        val cached = ((usage?.get("prompt_tokens_details") as? JsonObject)?.get("cached_tokens") as? JsonPrimitive)?.longOrNull
            ?: (usage?.get("prompt_cache_hit_tokens") as? JsonPrimitive)?.longOrNull
            ?: (usage?.get("cache_read_input_tokens") as? JsonPrimitive)?.longOrNull
            ?: 0
        if (content.isBlank()) {
            val why = when {
                refusal != null -> "模型拒绝：$refusal"
                finish == "length" -> "输出被截断（finish_reason=length），可在高级设置调大“输出上限”或换非推理模型"
                else -> "模型返回内容为空（finish_reason=$finish）"
            }
            return Result(false, error = why, httpCode = 200, tokensIn = tin, tokensOut = tout, latencyMs = latency, finishReason = finish, attempts = attempts)
        }
        return Result(true, content, null, 200, tin, tout, latency, finish, attempts, note, cached.coerceIn(0, tin))
    }

    private suspend fun post(url: URL, key: String, body: String): Http {
        val conn = url.openConnection() as HttpURLConnection
        return suspendCancellableCoroutine { cont ->
            val future = io.submit {
                val r = runCatching {
                    conn.requestMethod = "POST"
                    conn.connectTimeout = 10_000
                    conn.readTimeout = 60_000
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    conn.setRequestProperty("Accept", "application/json")
                    if (key.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer $key")
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                    Http(code, text)
                }
                conn.disconnect()
                if (cont.isActive) {
                    r.fold({ cont.resume(it) }, { e -> cont.resumeWith(kotlin.Result.failure(e as? IOException ?: IOException(e))) })
                }
            }
            cont.invokeOnCancellation {
                runCatching { conn.disconnect() }
                future.cancel(true)
            }
        }
    }

    private fun errorMessage(body: String): String {
        val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
        val err = obj?.get("error")
        val msg = when (err) {
            is JsonObject -> (err["message"] as? JsonPrimitive)?.contentOrNull
            is JsonPrimitive -> err.contentOrNull
            else -> null
        } ?: (obj?.get("message") as? JsonPrimitive)?.contentOrNull
        return (msg ?: body).replace(Regex("\\s+"), " ").take(300)
    }

    private fun httpError(code: Int, msg: String): String = when (code) {
        401 -> "API Key 无效或已过期（401）：$msg"
        403 -> "没有权限访问该模型（403）：$msg"
        404 -> "地址或模型名不存在（404），检查 Base URL 是否以 /v1 结尾、模型名是否正确：$msg"
        429 -> "请求太频繁或额度用完（429）：$msg"
        in 500..599 -> "服务端错误（$code）：$msg"
        else -> "请求失败（$code）：$msg"
    }

    private fun networkError(e: IOException): String = when (e) {
        is UnknownHostException -> "无法解析域名，检查网络或 Base URL（${e.message}）"
        is SocketTimeoutException -> "请求超时（连接 10 秒 / 读取 60 秒）"
        else -> "网络错误：${e.javaClass.simpleName} ${e.message.orEmpty()}"
    }

    private fun elapsed(start: Long) = SystemClock.elapsedRealtime() - start

    companion object {
        private val io = Executors.newCachedThreadPool()

        /** 允许填 “https://host/v1” 或完整的 “…/chat/completions”。 */
        fun endpoint(base: String): URL? {
            val b = base.trim().trimEnd('/')
            if (!b.startsWith("http://") && !b.startsWith("https://")) return null
            val full = if (b.endsWith("/chat/completions")) b else "$b/chat/completions"
            return runCatching { URL(full) }.getOrNull()
        }
    }
}
