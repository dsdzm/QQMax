package momoi.mod.qqpro.bot

import android.content.Intent
import android.os.Build
import momoi.mod.qqpro.util.Utils
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * 调 DSH（手表上的另一个 AI 助手 App）的工具服务。
 *
 * DSH 在本机 127.0.0.1:18812 上开了只暴露只读/联网工具的 HTTP 接口
 * （web_search / bili_* / meme_search / http_fetch ...）。QQ Max 的机器人
 * 想查实时信息、刷 B 站时输出 `[工具:名称 参数]`，这里代调并把结果喂回模型。
 * DSH 没装或没启动时返回一句明确的错误，不阻塞聊天。
 */
object DshBridge {

    private const val HOST = "127.0.0.1"
    private const val PORT = 18812
    private const val PKG = "com.dshwatch"
    private const val SERVICE = "com.dshwatch.service.ToolBridgeService"

    @Volatile
    private var lastStartAttempt = 0L

    @Volatile
    var lastError: String = ""
        private set

    fun isAvailable(): Boolean {
        val r = request("GET", "/ping", null, 1500, 3000)
        return r.first && r.second.contains("\"ok\"")
    }

    fun toolNames(): List<String> {
        val (ok, body) = request("GET", "/tools", null, 2000, 4000)
        if (!ok) return emptyList()
        return runCatching {
            val arr = JSONObject(body).optJSONArray("tools") ?: return emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                o.optString("name").takeIf { it.isNotBlank() }
            }
        }.getOrDefault(emptyList())
    }

    /**
     * 调一个工具。[arg] 是模型给的裸参数，DSH 端会按工具 schema 自动填到
     * 必填字段（例如 web_search 的 query、bili_search 的 keyword、bili_video 的 bvid）。
     */
    fun callTool(name: String, arg: String, args: JSONObject? = null): String {
        if (!isAvailable() && !tryStartDsh()) {
            lastError = "DSH 工具服务未运行"
            return "DSH 未连接或未安装：调用 $name 失败（$lastError）"
        }
        val payload = JSONObject().apply {
            put("name", name)
            put("arg", arg)
            if (args != null) put("args", args)
        }.toString()
        val (ok, body) = request("POST", "/tool", payload, 8000, 75_000)
        if (!ok) {
            lastError = body.take(120)
            return "调用 DSH 工具 $name 失败：${body.take(200)}"
        }
        val obj = runCatching { JSONObject(body) }.getOrNull()
        if (obj == null) return body.take(6000)
        val content = obj.optString("content").ifBlank { obj.optString("error") }
        val success = obj.optBoolean("ok", true)
        return if (success) content.take(8000) else "工具 $name 返回失败：${content.take(300)}"
    }

    private fun tryStartDsh(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastStartAttempt < 15_000L) return false
        lastStartAttempt = now
        val ctx = Utils.application
        val intent = Intent().setClassName(PKG, SERVICE).setAction("com.dshwatch.TOOL_BRIDGE_START")
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(intent)
            else ctx.startService(intent)
            true
        }.getOrElse { e ->
            lastError = e.message ?: "无法启动 DSH"
            Utils.log("bot: start dsh tool service failed: $e")
            false
        }
        if (!started) return false
        // 给 DSH 服务一点起来的时间
        runCatching { Thread.sleep(1200) }
        return isAvailable()
    }

    private fun request(
        method: String,
        path: String,
        body: String?,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): Pair<Boolean, String> = runCatching {
        val conn = (URL("http://$HOST:$PORT$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("Accept", "application/json")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.let { s ->
            BufferedReader(InputStreamReader(s, Charsets.UTF_8)).use { it.readText() }
        }.orEmpty()
        conn.disconnect()
        (code in 200..299) to text
    }.getOrElse {
        lastError = it.message ?: it.javaClass.simpleName
        false to lastError
    }
}
