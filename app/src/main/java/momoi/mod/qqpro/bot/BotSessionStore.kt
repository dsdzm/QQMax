package momoi.mod.qqpro.bot

import momoi.mod.qqpro.util.Utils
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/** 一条会话记录（短期上下文与长期记忆之间未压缩的那部分）。 */
data class StoredTurn(
    val id: Long,
    val role: String, // "user" | "assistant"
    val text: String,
    val at: Long,
    /** QQ 消息 id（user 消息才有），模型引用回复 [#id] 时用。 */
    val msgId: Long = 0L,
    /** 发送者 uid，回复时填 ReplyElement.senderUid。 */
    val senderUid: String = "",
    /** 图片引用（path:... / url:...），仅看图时使用，不写进 prompt 文本。 */
    val pics: List<String> = emptyList(),
)

/** 一个私聊 / 群聊的会话状态，持久化到私有目录，重启后仍然保有上下文。 */
class BotSession(
    val key: String,
    val isGroup: Boolean,
    @Volatile var peerUid: String,
    @Volatile var peerUin: Long,
    @Volatile var title: String,
) {
    val turns = ArrayList<StoredTurn>()

    /** 上次成功发出一条回复的时间；用来做会话冷却。 */
    @Volatile var lastReplyAt: Long = 0L

    /** 上次做出决定（含 [已读]）的时间。 */
    @Volatile var lastDecisionAt: Long = 0L

    /** 单调递增的 turn id。 */
    @Volatile var nextId: Long = 1L

    /** 已经交给模型判断过（回复或已读）的最大 turn id；之后的新 user 消息才会再次触发决策。 */
    @Volatile var handledUpToId: Long = 0L
}

/**
 * 会话上下文的持久化存储。
 *
 * 以前上下文只是内存里的 `HashMap`，进程被杀/重启就什么都不记得了。
 * 现在每个会话一份 JSON 文件（`qqmax_bot/sessions/`），并且长期记忆也是从这个
 * 文件里的旧消息压缩出来的——所以「上下文 + 记忆」共同构成完整记忆。
 */
object BotSessionStore {

    private val lock = Any()
    private val cache = ConcurrentHashMap<String, BotSession>()

    private fun dir(): File =
        File(Utils.application.filesDir, "qqmax_bot/sessions").apply { mkdirs() }

    private fun file(key: String): File {
        val name = runCatching { URLEncoder.encode(key, "UTF-8") }.getOrDefault(key.replace(Regex("[^A-Za-z0-9_.-]"), "_"))
        return File(dir(), name + ".json")
    }

    fun get(key: String, isGroup: Boolean, peerUid: String, peerUin: Long, title: String): BotSession {
        cache[key]?.let { s ->
            if (peerUid.isNotEmpty()) s.peerUid = peerUid
            if (peerUin != 0L) s.peerUin = peerUin
            if (title.isNotEmpty()) s.title = title
            return s
        }
        synchronized(lock) {
            cache[key]?.let { return it }
            val s = load(key) ?: BotSession(key, isGroup, peerUid, peerUin, title)
            if (peerUid.isNotEmpty()) s.peerUid = peerUid
            if (peerUin != 0L) s.peerUin = peerUin
            if (title.isNotEmpty()) s.title = title
            cache[key] = s
            return s
        }
    }

    fun append(
        session: BotSession,
        role: String,
        text: String,
        at: Long = System.currentTimeMillis(),
        msgId: Long = 0L,
        senderUid: String = "",
        pics: List<String> = emptyList(),
    ) {
        val body = text.trim()
        if (body.isEmpty()) return
        synchronized(lock) {
            session.turns.add(
                StoredTurn(
                    id = session.nextId++,
                    role = role,
                    text = body,
                    at = at,
                    msgId = msgId,
                    senderUid = senderUid,
                    pics = pics.take(4),
                )
            )
            // 兜底：极端情况下长期记忆整理失败也不能让文件无限膨胀
            while (session.turns.size > 400) session.turns.removeAt(0)
            save(session)
        }
    }

    fun save(session: BotSession) {
        synchronized(lock) {
            runCatching {
                val arr = JSONArray()
                session.turns.forEach { t ->
                    arr.put(
                        JSONObject().apply {
                            put("id", t.id)
                            put("r", t.role)
                            put("t", t.text)
                            put("at", t.at)
                            if (t.msgId != 0L) put("mid", t.msgId)
                            if (t.senderUid.isNotEmpty()) put("su", t.senderUid)
                            if (t.pics.isNotEmpty()) put("pics", JSONArray(t.pics))
                        }
                    )
                }
                val obj = JSONObject().apply {
                    put("key", session.key)
                    put("isGroup", session.isGroup)
                    put("peerUid", session.peerUid)
                    put("peerUin", session.peerUin)
                    put("title", session.title)
                    put("lastReplyAt", session.lastReplyAt)
                    put("lastDecisionAt", session.lastDecisionAt)
                    put("nextId", session.nextId)
                    put("handledUpToId", session.handledUpToId)
                    put("turns", arr)
                }
                file(session.key).writeText(obj.toString())
            }.onFailure { Utils.log("bot: session save failed: $it") }
        }
    }

    /** 供模型使用的上下文快照（最近 [limit] 条）。 */
    fun snapshot(session: BotSession, limit: Int): List<StoredTurn> = synchronized(lock) {
        if (limit <= 0) return@synchronized emptyList<StoredTurn>()
        val from = (session.turns.size - limit).coerceAtLeast(0)
        ArrayList(session.turns.subList(from, session.turns.size))
    }

    /** 取出最前面的 [count] 条（压缩快照用），并附带当前总长度。 */
    fun head(session: BotSession, count: Int): List<StoredTurn> = synchronized(lock) {
        val n = count.coerceIn(0, session.turns.size)
        ArrayList(session.turns.subList(0, n))
    }

    fun size(session: BotSession): Int = synchronized(lock) { session.turns.size }

    /** 当前最大 turn id（给一次决策做快照边界）。 */
    fun lastId(session: BotSession): Long = synchronized(lock) {
        session.turns.lastOrNull()?.id ?: 0L
    }

    /** 是否有尚未交给模型判断的新 user 消息。 */
    fun hasPendingUser(session: BotSession): Boolean = synchronized(lock) {
        session.turns.any { it.role == "user" && it.id > session.handledUpToId }
    }

    /** 会话里是否已经有这条 QQ 消息（历史回填去重用）。 */
    fun hasMsgId(session: BotSession, msgId: Long): Boolean = synchronized(lock) {
        if (msgId == 0L) return@synchronized false
        session.turns.any { it.msgId == msgId }
    }

    /** 最近几条带图片/表情引用的消息，供 [存表情] 保存。 */
    fun recentPics(session: BotSession, limit: Int = 6): List<String> = synchronized(lock) {
        val out = ArrayList<String>()
        session.turns.asReversed().forEach { t ->
            if (out.size >= limit) return@synchronized out
            if (t.role == "user" && t.pics.isNotEmpty()) {
                out.addAll(t.pics)
            }
        }
        return@synchronized out.distinct().take(limit)
    }

    /** 已持久化过的群聊会话 peerUid，启动时作为群消息轮询的候选。 */
    fun knownGroupPeers(): List<String> = runCatching {
        val out = LinkedHashSet<String>()
        cache.keys.filter { it.startsWith("g:") }.forEach { out.add(it.removePrefix("g:")) }
        dir().listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach { f ->
            runCatching { JSONObject(f.readText()).optString("key") }
                .getOrNull()
                ?.takeIf { it.startsWith("g:") }
                ?.let { out.add(it.removePrefix("g:")) }
        }
        out.toList()
    }.getOrDefault(emptyList())

    /** 在会话里查某条消息的发送者 uid（回复时用）。 */
    fun senderUidOf(session: BotSession, msgId: Long): String =
        findTurn(session, msgId)?.senderUid.orEmpty()

    /** 按 QQ 消息 id 找会话里对应的记录（引用回复时校验目标并取原文/发送者）。 */
    fun findTurn(session: BotSession, msgId: Long): StoredTurn? = synchronized(lock) {
        if (msgId == 0L) return@synchronized null
        session.turns.lastOrNull { it.msgId == msgId }
    }

    /** 根据私聊/群号找对应的 peerUid（DSH 通过 QQ 号发消息时用）。 */
    fun peerUidFor(isGroup: Boolean, peerUin: Long): String? {
        if (peerUin == 0L) return null
        val prefix = if (isGroup) "g:" else "p:"
        cache.values.firstOrNull {
            it.isGroup == isGroup && it.peerUin == peerUin && it.peerUid.isNotBlank()
        }?.let { return it.peerUid }
        runCatching {
            dir().listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach { f ->
                val obj = runCatching { JSONObject(f.readText()) }.getOrNull() ?: return@forEach
                val key = obj.optString("key")
                if (!key.startsWith(prefix)) return@forEach
                if (obj.optLong("peerUin") != peerUin) return@forEach
                val uid = obj.optString("peerUid")
                if (uid.isNotBlank()) return uid
            }
        }
        return null
    }

    /**
     * 当天所有会话的聊天流水（每日动态总结用）。
     * 每行格式：`[会话名] 角色：内容`，按时间排序，总长限制在 [maxChars]。
     */
    fun dailyDigest(startMs: Long, endMs: Long, maxChars: Int = 4_000): String {
        val lines = ArrayList<Pair<Long, String>>()
        synchronized(lock) {
            val keys = LinkedHashSet<String>()
            keys.addAll(cache.keys)
            runCatching {
                dir().listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach { f ->
                    runCatching { JSONObject(f.readText()).optString("key") }.getOrNull()
                        ?.takeIf { it.isNotBlank() }?.let { keys.add(it) }
                }
            }
            keys.forEach { key ->
                val s = cache[key] ?: load(key) ?: return@forEach
                val title = s.title.ifBlank { key }
                s.turns.forEach { t ->
                    if (t.at in startMs..endMs) {
                        val who = if (t.role == "assistant") "我" else "对方"
                        val text = t.text.replace('\n', ' ').trim()
                        if (text.isNotEmpty()) lines.add(t.at to "[$title] $who：${text.take(160)}")
                    }
                }
            }
        }
        if (lines.isEmpty()) return ""
        val sb = StringBuilder()
        lines.sortedBy { it.first }.forEach { (_, line) ->
            if (sb.length + line.length + 1 > maxChars) return@forEach
            sb.append(line).append('\n')
        }
        return sb.toString().trim()
    }

    /** 压缩成功后把前三 [count] 条移除。 */
    fun dropHead(session: BotSession, count: Int) {
        synchronized(lock) {
            val n = count.coerceIn(0, session.turns.size)
            if (n == 0) return@synchronized
            session.turns.subList(0, n).clear()
            save(session)
        }
    }

    fun totalTurns(): Int = synchronized(lock) {
        cache.values.sumOf { it.turns.size }
    }

    fun clearAll() {
        synchronized(lock) {
            cache.clear()
            runCatching {
                dir().listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach { it.delete() }
            }
        }
    }

    private fun load(key: String): BotSession? {
        val f = file(key)
        if (!f.exists()) return null
        return runCatching {
            val obj = JSONObject(f.readText())
            val s = BotSession(
                key = key,
                isGroup = obj.optBoolean("isGroup", key.startsWith("g:")),
                peerUid = obj.optString("peerUid"),
                peerUin = obj.optLong("peerUin"),
                title = obj.optString("title"),
            )
            s.lastReplyAt = obj.optLong("lastReplyAt")
            s.lastDecisionAt = obj.optLong("lastDecisionAt")
            s.nextId = obj.optLong("nextId", 1L)
            s.handledUpToId = obj.optLong("handledUpToId", 0L)
            obj.optJSONArray("turns")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optLong("id", 0L)
                    s.turns.add(
                        StoredTurn(
                            id = if (id > 0L) id else s.nextId++,
                            role = o.optString("r", "user"),
                            text = o.optString("t"),
                            at = o.optLong("at"),
                            msgId = o.optLong("mid"),
                            senderUid = o.optString("su"),
                            pics = o.optJSONArray("pics")?.let { pa ->
                                (0 until pa.length()).mapNotNull { pa.optString(it).takeIf { v -> v.isNotEmpty() } }
                            } ?: emptyList(),
                        )
                    )
                    if (s.turns.last().id >= s.nextId) s.nextId = s.turns.last().id + 1
                }
            }
            s
        }.getOrNull()
    }
}
