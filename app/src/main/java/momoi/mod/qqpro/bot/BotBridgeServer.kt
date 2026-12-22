package momoi.mod.qqpro.bot

import momoi.mod.qqpro.enums.ChatType
import momoi.mod.qqpro.util.Utils
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 本机回环 HTTP 桥（默认 127.0.0.1:18811），让 DSH 连接 QQ Max。
 *
 *  - `GET  /ping`                         状态与登录账号
 *  - `GET  /messages?type=&peer=&after=`  增量拉取 QQ 消息（DSH 轮询）
 *  - `POST /send`                         以 QQ Max 身份发消息（DSH 回复）
 *  - `GET  /image?ref=...`                把消息里的图片引用提供给 DSH 下载
 *  - `GET  /meme?q=...`                   查梗库
 *
 * 只监听 127.0.0.1，不对外网开放。
 */
object BotBridgeServer {

    private var server: ServerSocket? = null
    private var thread: Thread? = null
    @Volatile
    private var running = false

    private fun port(): Int = BotConfig.bridgePort.value.coerceIn(1024, 65535)

    @Synchronized
    fun start() {
        if (running) return
        val p = port()
        runCatching {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), p), 32)
            server = ss
            running = true
            thread = Thread {
                while (running) {
                    val socket = runCatching { ss.accept() }.getOrNull() ?: continue
                    Thread { handle(socket) }.apply {
                        isDaemon = true
                        name = "bot-bridge-conn"
                    }.start()
                }
            }.apply {
                isDaemon = true
                name = "bot-bridge-server"
            }.also { it.start() }
            Utils.log("bot: bridge server on 127.0.0.1:$p")
        }.onFailure {
            running = false
            Utils.log("bot: bridge server start failed: $it")
        }
    }

    @Synchronized
    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
        thread = null
    }

    fun isRunning(): Boolean = running

    // ── connection handling ───────────────────────────────────────────────────

    private fun handle(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.soTimeout = 15_000
                val input = BufferedInputStream(s.getInputStream())
                val out = s.getOutputStream()
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    respond(out, 400, "{\"ok\":false,\"error\":\"bad request\"}", "application/json")
                    return
                }
                val method = parts[0].uppercase()
                val rawTarget = parts[1]
                val path = rawTarget.substringBefore('?')
                val query = parseQuery(rawTarget.substringAfter('?', ""))
                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
                val len = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 2_000_000) ?: 0
                val body = if (len > 0) {
                    val buf = ByteArray(len)
                    var read = 0
                    while (read < len) {
                        val n = input.read(buf, read, len - read)
                        if (n <= 0) break
                        read += n
                    }
                    String(buf, 0, read, Charsets.UTF_8)
                } else ""

                when {
                    path == "/ping" && method == "GET" -> respond(
                        out, 200,
                        JSONObject().apply {
                            put("ok", true)
                            put("app", "qqmax")
                            put("uin", KernelBridge.selfUin())
                            put("uid", KernelBridge.selfUid())
                            put("port", port())
                        }.toString(),
                        "application/json",
                    )
                    path == "/messages" && method == "GET" -> handleMessages(out, query)
                    path == "/send" && method == "POST" -> handleSend(out, body)
                    path == "/image" && method == "GET" -> handleImage(out, query)
                    path == "/meme" && method == "GET" -> {
                        val q = query["q"].orEmpty()
                        respond(
                            out, 200,
                            JSONObject().apply {
                                put("ok", true)
                                put("result", BotMemes.search(q, 5))
                            }.toString(),
                            "application/json",
                        )
                    }
                    else -> respond(out, 404, "{\"ok\":false,\"error\":\"not found\"}", "application/json")
                }
            }.onFailure {
                Utils.log("bot: bridge conn error: $it")
            }
        }
    }

    private fun handleMessages(out: OutputStream, query: Map<String, String>) {
        val type = query["type"].orEmpty().ifBlank { "private" }
        val peer = query["peer"].orEmpty()
        val after = query["after"]?.toLongOrNull() ?: 0L
        val limit = query["limit"]?.toIntOrNull() ?: 20
        val list = BotBridgeStore.messages(type, peer, after, limit)
        val arr = JSONArray()
        list.forEach { m ->
            arr.put(
                JSONObject().apply {
                    put("id", m.id)
                    put("type", m.type)
                    put("peer", m.peer)
                    put("senderId", m.senderId)
                    put("senderName", m.senderName)
                    put("text", m.text)
                    val imgs = JSONArray()
                    m.pics.forEach { ref ->
                        val enc = URLEncoder.encode(ref, "UTF-8")
                        imgs.put("http://127.0.0.1:${port()}/image?ref=$enc")
                    }
                    put("images", imgs)
                    put("time", m.time)
                }
            )
        }
        val res = JSONObject().apply {
            put("ok", true)
            put("messages", arr)
            put("latest", BotBridgeStore.latestId(type, peer))
        }
        respond(out, 200, res.toString(), "application/json")
    }

    private fun handleSend(out: OutputStream, body: String) {
        val obj = runCatching { JSONObject(body) }.getOrNull()
        if (obj == null) {
            respond(out, 400, "{\"ok\":false,\"error\":\"bad json\"}", "application/json")
            return
        }
        val type = obj.optString("type", "private")
        val peer = obj.optString("peer").trim()
        val text = obj.optString("text")
        if (peer.isEmpty() || text.isBlank()) {
            respond(out, 400, "{\"ok\":false,\"error\":\"peer/text required\"}", "application/json")
            return
        }
        val isGroup = type == "group"
        val chatType = if (isGroup) ChatType.GROUP else ChatType.PRIVATE
        val peerUin = peer.toLongOrNull() ?: 0L
        val peerUid = resolvePeerUid(isGroup, peer, peerUin)
        if (peerUid.isBlank()) {
            respond(out, 200, JSONObject().apply {
                put("ok", false)
                put("error", "找不到会话目标：$peer")
            }.toString(), "application/json")
            return
        }
        val api = com.tencent.qqnt.msg.api.impl.MsgUtilApiImpl.instance
        val elements = ArrayList<com.tencent.qqnt.kernel.nativeinterface.MsgElement>()
        elements.add(api.createTextElement(text))
        val latch = CountDownLatch(1)
        var code = -1
        var err = ""
        KernelBridge.sendElements(chatType, peerUid, elements) { c, e ->
            code = c
            err = e
            latch.countDown()
        }
        val done = runCatching { latch.await(20, TimeUnit.SECONDS) }.getOrDefault(false)
        val ok = done && code == 0
        if (ok) {
            runCatching {
                val key = (if (isGroup) "g:" else "p:") + peerUid
                val session = BotSessionStore.get(
                    key = key,
                    isGroup = isGroup,
                    peerUid = peerUid,
                    peerUin = peerUin,
                    title = if (isGroup) "群 $peer" else "QQ $peer",
                )
                BotSessionStore.append(session, "assistant", text, System.currentTimeMillis())
            }
        }
        val res = JSONObject().apply {
            put("ok", ok)
            if (!ok) put("error", when {
                !done -> "发送超时"
                else -> "发送失败($code)${if (err.isNotBlank()) "：${err.take(80)}" else ""}"
            })
        }
        respond(out, 200, res.toString(), "application/json")
    }

    private fun resolvePeerUid(isGroup: Boolean, peer: String, peerUin: Long): String {
        if (!isGroup) {
            val uid = KernelBridge.uidOf(peerUin)
            if (uid.isNotBlank()) return uid
        } else {
            // 群里通常记录了 peerUid ↔ 群号 的对应关系
            BotSessionStore.peerUidFor(true, peerUin)?.let { if (it.isNotBlank()) return it }
        }
        BotSessionStore.peerUidFor(isGroup, peerUin)?.let { if (it.isNotBlank()) return it }
        return peer
    }

    private fun handleImage(out: OutputStream, query: Map<String, String>) {
        val ref = query["ref"].orEmpty()
        val file: File? = when {
            ref.startsWith("path:") || ref.startsWith("url:") || ref.startsWith("/") -> BotImage.resolve(ref)
            else -> null
        }
        if (file == null) {
            respond(out, 404, "{\"ok\":false,\"error\":\"image not found\"}", "application/json")
            return
        }
        val bytes = file.readBytes()
        val mime = sniffMime(bytes)
        val head = "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nContent-Length: ${bytes.size}\r\n" +
            "Connection: close\r\nCache-Control: max-age=60\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun sniffMime(b: ByteArray): String = when {
        b.size >= 3 && b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() -> "image/gif"
        b.size >= 4 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() -> "image/png"
        b.size >= 12 && String(b, 0, 4, Charsets.US_ASCII) == "RIFF" -> "image/webp"
        else -> "image/jpeg"
    }

    private fun respond(out: OutputStream, code: Int, body: String, contentType: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val status = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            else -> "Error"
        }
        val head = "HTTP/1.1 $code $status\r\nContent-Type: $contentType; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        var any = false
        while (true) {
            val c = input.read()
            if (c < 0) return if (any) sb.toString() else null
            any = true
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 16_384) return sb.toString()
            sb.append(c.toChar())
        }
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val map = HashMap<String, String>()
        raw.split('&').forEach { pair ->
            if (pair.isEmpty()) return@forEach
            val k = pair.substringBefore('=')
            val v = pair.substringAfter('=', "")
            map[runCatching { URLDecoder.decode(k, "UTF-8") }.getOrDefault(k)] =
                runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
        }
        return map
    }
}
