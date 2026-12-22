package momoi.mod.qqpro.bot

import momoi.mod.qqpro.util.Utils
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 给 DSH（外部 AI 助手）看的 QQ 消息流水。
 *
 * QQ Max 收到消息时写一条；DSH 通过本机 [BotBridgeServer] 的 `/messages`
 * 按游标增量拉取，再用 `/send` 让 QQ Max 代发。所有数据都在 QQ 私有目录，
 * 只经 127.0.0.1 回环暴露。
 */
object BotBridgeStore {

    data class Msg(
        val id: Long,
        val type: String,       // "private" | "group"
        val peer: String,       // 私聊=对方 QQ 号，群聊=群号
        val peerUid: String,
        val senderId: String,   // 发送者 QQ 号
        val senderName: String,
        val text: String,
        val pics: List<String>,
        val time: Long,
    )

    private const val MAX = 600
    private val lock = Any()
    private val list = ArrayList<Msg>()
    private var loaded = false

    private fun file(): File =
        File(Utils.application.filesDir, "qqmax_bot/bridge_messages.json").apply { parentFile?.mkdirs() }

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            loaded = true
            runCatching {
                val f = file()
                if (!f.isFile) return@runCatching
                val arr = JSONArray(f.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val pics = o.optJSONArray("pics")?.let { pa ->
                        (0 until pa.length()).mapNotNull { j -> pa.optString(j).takeIf { it.isNotBlank() } }
                    } ?: emptyList()
                    list.add(
                        Msg(
                            id = o.optLong("id"),
                            type = o.optString("type", "private"),
                            peer = o.optString("peer"),
                            peerUid = o.optString("peerUid"),
                            senderId = o.optString("senderId"),
                            senderName = o.optString("senderName"),
                            text = o.optString("text"),
                            pics = pics,
                            time = o.optLong("time"),
                        )
                    )
                }
            }.onFailure { Utils.log("bot: bridge messages load failed: $it") }
        }
    }

    fun record(msg: KernelBridge.Incoming) {
        if (msg.msgId == 0L) return
        ensureLoaded()
        val item = Msg(
            id = msg.msgId,
            type = if (msg.isGroup) "group" else "private",
            peer = (if (msg.peerUin != 0L) msg.peerUin.toString() else msg.peerUid),
            peerUid = msg.peerUid,
            senderId = if (msg.senderUin != 0L) msg.senderUin.toString() else msg.senderUid,
            senderName = msg.senderName,
            text = msg.text,
            pics = msg.pics,
            time = if (msg.msgTime > 0) msg.msgTime else System.currentTimeMillis(),
        )
        synchronized(lock) {
            if (list.any { it.id == item.id }) return
            list.add(item)
            while (list.size > MAX) list.removeAt(0)
            runCatching {
                val arr = JSONArray()
                list.forEach { m ->
                    arr.put(
                        JSONObject().apply {
                            put("id", m.id)
                            put("type", m.type)
                            put("peer", m.peer)
                            put("peerUid", m.peerUid)
                            put("senderId", m.senderId)
                            put("senderName", m.senderName)
                            put("text", m.text)
                            if (m.pics.isNotEmpty()) put("pics", JSONArray(m.pics))
                            put("time", m.time)
                        }
                    )
                }
                file().writeText(arr.toString())
            }.onFailure { Utils.log("bot: bridge messages save failed: $it") }
        }
    }

    /** 按会话过滤并返回 id 大于 [afterId] 的消息（按时间/ID 升序）。 */
    fun messages(type: String, peer: String, afterId: Long, limit: Int): List<Msg> {
        ensureLoaded()
        synchronized(lock) {
            return list.asSequence()
                .filter { it.type == type && (peer.isEmpty() || it.peer == peer || it.peerUid == peer) }
                .filter { it.id > afterId }
                .sortedWith(compareBy({ it.time }, { it.id }))
                .take(limit.coerceIn(1, 100))
                .toList()
        }
    }

    /** 某会话当前最新一条消息 id（DSH 首次连接时用来定位游标，不回放历史）。 */
    fun latestId(type: String, peer: String): Long {
        ensureLoaded()
        synchronized(lock) {
            return list.asSequence()
                .filter { it.type == type && (peer.isEmpty() || it.peer == peer || it.peerUid == peer) }
                .maxOfOrNull { it.id } ?: 0L
        }
    }

    /** 最近消息（DSH 回复时作为上下文用，可选）。 */
    fun recent(limit: Int): List<Msg> {
        ensureLoaded()
        synchronized(lock) {
            return list.takeLast(limit.coerceIn(1, 100))
        }
    }
}
