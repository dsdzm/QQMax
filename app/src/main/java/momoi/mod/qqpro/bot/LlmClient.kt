package momoi.mod.qqpro.bot

import momoi.mod.qqpro.util.Utils
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * OpenAI-compatible chat client, running on the watch itself.
 *
 * Same shape as DSH-Watch's direct-API backend, trimmed for a QQ reply bot:
 *  - `POST {base}/chat/completions`, `Authorization: Bearer <api key>`;
 *  - non-streaming on purpose — a QQ message is one complete reply, and SSE parsing on a
 *    battery-constrained watch buys nothing when nobody sees the tokens arrive;
 *  - if the base URL returns an HTML page (the classic "forgot /v1" mistake), retry once with
 *    `/v1` spliced in, as long as the URL has no version segment yet.
 */
object LlmClient {

    /** One chat message. [images] are data URLs (data:image/jpeg;base64,...) for vision models. */
    data class Turn(val role: String, val content: String, val images: List<String> = emptyList())

    class LlmException(message: String) : Exception(message)

    private val JSON_TYPE: MediaType = MediaType.parse("application/json; charset=utf-8")!!

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    /** Ask the configured model. Blocks the calling thread; call from the engine's worker. */
    fun chat(messages: List<Turn>): String = chat(messages, null, null)

    /**
     * Same request with optional sampling overrides — the memory compressor asks for a low
     * temperature and a small token budget so summarising never gets creative.
     */
    fun chat(messages: List<Turn>, temperatureOverride: Double?, maxTokensOverride: Int?): String {
        val base = BotConfig.apiBaseUrl.value.trim().trimEnd('/')
        val key = BotConfig.apiKey.value.trim()
        val model = BotConfig.model.value.trim()
        if (base.isEmpty()) throw LlmException("API 地址为空")
        if (key.isEmpty()) throw LlmException("API Key 为空")
        if (model.isEmpty()) throw LlmException("模型名为空")

        val timeoutMs = BotConfig.requestTimeoutMs.value.coerceIn(5_000, 180_000).toLong()
        val endpoint = endpointOf(base)
        val body = buildBody(model, messages, temperatureOverride, maxTokensOverride)

        try {
            return post(endpoint, key, body, timeoutMs)
        } catch (e: NotApiException) {
            val alt = altWithV1(base, endpoint) ?: throw LlmException(e.message ?: "地址不是接口")
            Utils.log("bot: ${e.message}, retry $alt")
            return try {
                post(alt, key, body, timeoutMs)
            } catch (e2: NotApiException) {
                throw LlmException(e2.message ?: e.message ?: "地址不是接口")
            }
        }
    }

    private class NotApiException(message: String) : Exception(message)

    private fun endpointOf(base: String): String =
        if (base.endsWith("/chat/completions")) base else "$base/chat/completions"

    private fun rootOf(base: String): String = base.removeSuffix("/chat/completions").trimEnd('/')

    private fun modelsEndpointOf(base: String): String = "${rootOf(base)}/models"

    private fun altModelsWithV1(base: String): String? {
        val root = rootOf(base)
        val afterScheme = root.substringAfter("://").split('/').drop(1)
        if (afterScheme.any { Regex("^v\\d+$", RegexOption.IGNORE_CASE).matches(it) }) return null
        return "$root/v1/models"
    }

    /**
     * Fetch model ids from `GET {base}/models` (OpenAI-compatible list endpoint).
     * Used by the settings page so the user doesn't have to type the model name by hand.
     */
    fun listModels(): List<String> {
        val base = BotConfig.apiBaseUrl.value.trim().trimEnd('/')
        val key = BotConfig.apiKey.value.trim()
        if (base.isEmpty()) throw LlmException("API 地址为空")
        if (key.isEmpty()) throw LlmException("API Key 为空")
        val candidates = listOfNotNull(modelsEndpointOf(base), altModelsWithV1(base)).distinct()
        var last: String = "没有获取到模型"
        for (url in candidates) {
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $key")
                .header("Accept", "application/json")
                .header("User-Agent", "QQMax-Bot/1.0")
                .get()
                .build()
            val call = client.newCall(req)
            call.timeout().timeout(20_000, TimeUnit.MILLISECONDS)
            try {
                val outcome: List<String>? = call.execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    when {
                        looksLikeHtml(resp.header("Content-Type"), text) -> {
                            last = "地址返回了网页，不是接口"
                            null
                        }
                        !resp.isSuccessful -> {
                            last = "HTTP ${resp.code}：${errorOf(text).take(160)}"
                            null
                        }
                        else -> {
                            val ids = parseModelIds(text)
                            if (ids.isNotEmpty()) ids else {
                                last = "响应里没有模型列表：${text.take(120)}"
                                null
                            }
                        }
                    }
                }
                if (outcome != null) return outcome
            } catch (e: IOException) {
                last = "网络错误：${e.message ?: e.javaClass.simpleName}"
            } catch (e: Throwable) {
                last = "请求失败：${e.message ?: e.javaClass.simpleName}"
            }
        }
        throw LlmException(last)
    }

    private fun parseModelIds(body: String): List<String> {
        val obj = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val arr = obj.optJSONArray("data") ?: obj.optJSONArray("models") ?: return emptyList()
        val ids = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val item = arr.opt(i)
            val id = when (item) {
                is JSONObject -> item.optString("id").ifBlank { item.optString("name") }
                is String -> item
                else -> ""
            }.trim()
            if (id.isNotEmpty() && id !in ids) ids.add(id)
        }
        return ids.sorted()
    }

    private fun altWithV1(base: String, endpoint: String): String? {
        val afterScheme = base.substringAfter("://").split('/').drop(1)
        if (afterScheme.any { Regex("^v\\d+$", RegexOption.IGNORE_CASE).matches(it) }) return null
        return "$base/v1/chat/completions"
    }

    private fun buildBody(
        model: String,
        messages: List<Turn>,
        temperatureOverride: Double?,
        maxTokensOverride: Int?,
    ): String {
        val arr = JSONArray()
        messages.forEach { t ->
            val obj = JSONObject().apply { put("role", t.role) }
            if (t.images.isNotEmpty() && t.role == "user") {
                val parts = JSONArray()
                parts.put(JSONObject().put("type", "text").put("text", t.content))
                t.images.forEach { url ->
                    parts.put(
                        JSONObject()
                            .put("type", "image_url")
                            .put("image_url", JSONObject().put("url", url))
                    )
                }
                obj.put("content", parts)
            } else {
                obj.put("content", t.content)
            }
            arr.put(obj)
        }
        val temp = temperatureOverride
            ?: (BotConfig.temperaturePermille.value.coerceIn(0, 2000)) / 1000.0
        val maxTokens = (maxTokensOverride ?: BotConfig.maxTokens.value).coerceIn(16, 8192)
        return JSONObject().apply {
            put("model", model)
            put("messages", arr)
            put("temperature", temp)
            put("max_tokens", maxTokens)
            put("stream", false)
        }.toString()
    }

    private fun post(url: String, key: String, body: String, timeoutMs: Long): String {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $key")
            .header("Accept", "application/json")
            .header("User-Agent", "QQMax-Bot/1.0")
            .post(RequestBody.create(JSON_TYPE, body))
            .build()
        val call = client.newCall(request)
        // The engine is single-threaded; enforce the configured budget with the call timeout so a
        // stuck socket cannot keep the worker (and every queued message) hostage forever.
        call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
        try {
            call.execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (looksLikeHtml(resp.header("Content-Type"), text)) {
                    throw NotApiException("地址返回了网页，不是接口：$url")
                }
                if (!resp.isSuccessful) {
                    throw LlmException("HTTP ${resp.code}：${errorOf(text).take(200)}")
                }
                return parseContent(text)
            }
        } catch (e: LlmException) {
            throw e
        } catch (e: NotApiException) {
            throw e
        } catch (e: IOException) {
            throw LlmException("网络错误：${e.message ?: e.javaClass.simpleName}")
        } catch (e: Throwable) {
            throw LlmException("请求失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun looksLikeHtml(contentType: String?, body: String): Boolean {
        if (contentType?.contains("html", ignoreCase = true) == true) return true
        val head = body.trimStart().take(64).lowercase()
        return head.startsWith("<!doctype") || head.startsWith("<html")
    }

    private fun errorOf(body: String): String {
        runCatching {
            val obj = JSONObject(body)
            obj.optJSONObject("error")?.let { err ->
                val msg = err.optString("message")
                if (msg.isNotBlank()) return msg
            }
            val msg = obj.optString("message")
            if (msg.isNotBlank()) return msg
            val detail = obj.optString("detail")
            if (detail.isNotBlank()) return detail
        }
        return body.ifBlank { "空响应" }
    }

    private fun parseContent(body: String): String {
        val obj = runCatching { JSONObject(body) }.getOrElse {
            throw LlmException("响应不是 JSON：${body.take(160)}")
        }
        obj.optJSONObject("error")?.let { err ->
            throw LlmException(err.optString("message").ifBlank { "服务端返回错误" })
        }
        val choices = obj.optJSONArray("choices")
            ?: throw LlmException("响应缺少 choices：${body.take(160)}")
        val msg = choices.optJSONObject(0)?.optJSONObject("message")
            ?: throw LlmException("响应缺少 message")
        val content = contentText(msg)
        if (content.isNotEmpty()) return content
        val refusal = msg.optString("refusal").trim()
        if (refusal.isNotEmpty()) return refusal
        val finish = choices.optJSONObject(0)?.optString("finish_reason").orEmpty()
        val reasoning = msg.optString("reasoning_content").trim()
        throw LlmException(
            when {
                finish == "length" -> "模型输出被长度上限截断（finish_reason=length），请调大「最大回复 token」"
                reasoning.isNotEmpty() -> "模型只返回了思考内容，没有最终回答（请换模型或调大 token）"
                else -> "模型返回了空内容"
            }
        )
    }

    /** 部分兼容接口把 content 返回成 [{type:"text",text:"..."}] 数组，这里统一拼成字符串。 */
    private fun contentText(msg: JSONObject): String {
        val raw = msg.opt("content") ?: return ""
        if (raw is String) return raw.trim()
        if (raw is JSONArray) {
            val sb = StringBuilder()
            for (i in 0 until raw.length()) {
                when (val part = raw.opt(i)) {
                    is String -> sb.append(part)
                    is JSONObject -> sb.append(part.optString("text"))
                }
            }
            return sb.toString().trim()
        }
        return raw.toString().trim().takeIf { it.isNotEmpty() && it != "null" }.orEmpty()
    }
}
