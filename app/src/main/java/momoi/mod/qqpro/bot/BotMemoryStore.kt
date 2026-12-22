package momoi.mod.qqpro.bot

import momoi.mod.qqpro.util.Utils
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 长期记忆文档，按会话存放（每个私聊/群聊一份 markdown 文件）。
 *
 * 格式与养鱼一致：每一条记忆是一个独立事件，元数据放在 HTML 注释里（渲染时不可见，
 * 用户直接看文件或改文件都不会破坏解析）：
 *
 * ```
 * ## 2026-12-22 15:33:10
 * <!-- hits=1 e=0.45 perm=0 hit=1797922000000 -->
 * 用户说他养了只猫叫团子
 * ```
 *
 * 因为就在应用私有目录里，清空/备份可以在机器人设置页完成；不依赖数据库。
 */
object BotMemoryStore {

    private val lock = Any()
    private val STAMP = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    private val META = Regex("""^<!--\s*hits=(\d+)\s+e=([0-9.]+)\s+perm=(\d)\s+hit=(\d+)\s*-->$""")

    private fun dir(): File =
        File(Utils.application.filesDir, "qqmax_bot/memory").apply { mkdirs() }

    private fun file(key: String): File =
        File(dir(), key.replace(Regex("[^A-Za-z0-9_.-]"), "_") + ".md")

    fun entries(key: String): List<MemoryEntry> = synchronized(lock) {
        runCatching { parse(file(key)) }.getOrDefault(emptyList())
    }

    /**
     * 写入一批事件，并把「说的同一件事」合并进旧条目。
     * 合并优先用模型指认的 [merges]（目标条目 → 补充内容），其余走近重复兜底。
     */
    fun appendEvents(key: String, fresh: List<MemoryEntry>, merges: List<Pair<MemoryEntry, MemoryEntry>>) {
        if (fresh.isEmpty() && merges.isEmpty()) return
        synchronized(lock) {
            val f = file(key)
            val existing = runCatching { parse(f) }.getOrDefault(emptyList()).toMutableList()
            val now = System.currentTimeMillis()
            val used = HashSet<Int>()

            merges.forEach { (target, incoming) ->
                val idx = existing.indexOfFirst { it.at == target.at && it.text == target.text }
                if (idx >= 0) {
                    existing[idx] = existing[idx].reinforce(incoming, now)
                    used += idx
                } else {
                    existing.add(incoming.consolidated())
                }
            }

            fresh.forEach { e ->
                var merged = false
                for (i in existing.indices) {
                    if (i in used) continue
                    if (MemorySimilarity.same(existing[i].text, e.text)) {
                        existing[i] = existing[i].reinforce(e.copy(at = existing[i].at), now)
                        used += i
                        merged = true
                        break
                    }
                }
                if (!merged) existing.add(e.consolidated())
            }

            write(f, existing)
        }
    }

    fun append(key: String, text: String, emotion: Float = -1f, at: Long = System.currentTimeMillis()) {
        val body = text.trim().replace('\n', ' ')
        if (body.isEmpty()) return
        val entry = MemoryEntry(
            at = at,
            text = body.take(120),
            emotion = if (emotion >= 0f) emotion else EmotionScore.of(body),
        )
        synchronized(lock) {
            val f = file(key)
            val existing = runCatching { parse(f) }.getOrDefault(emptyList()).toMutableList()
            existing.add(entry.consolidated())
            write(f, existing)
        }
    }

    fun totalCount(): Int = synchronized(lock) {
        runCatching {
            dir().listFiles { f -> f.isFile && f.name.endsWith(".md") }
                ?.sumOf { parse(it).size } ?: 0
        }.getOrDefault(0)
    }

    fun count(key: String): Int = entries(key).size

    fun clearAll(): Int = synchronized(lock) {
        val files = dir().listFiles { f -> f.isFile && f.name.endsWith(".md") } ?: return 0
        val total = files.sumOf { runCatching { parse(it).size }.getOrDefault(0) }
        files.forEach { runCatching { it.delete() } }
        total
    }

    // ── markdown codec ──────────────────────────────────────────────────────────

    private fun parse(f: File): List<MemoryEntry> {
        if (!f.exists()) return emptyList()
        val out = ArrayList<MemoryEntry>()
        var at = 0L
        var hits = 0
        var emotion = 0f
        var perm = false
        var hitAt = 0L
        val body = StringBuilder()

        fun flush() {
            val text = body.toString().trim()
            if (text.isNotEmpty()) {
                val t = at
                out.add(
                    MemoryEntry(
                        at = t,
                        text = text,
                        hits = hits,
                        emotion = emotion,
                        lastHit = if (hitAt > 0L) hitAt else t,
                        permanent = perm,
                    )
                )
            }
            body.setLength(0)
            hits = 0; emotion = 0f; perm = false; hitAt = 0L
        }

        f.readLines().forEach { line ->
            when {
                line.startsWith("## ") -> {
                    flush()
                    at = parseStamp(line.removePrefix("## ").trim())
                }
                line.startsWith("<!--") -> {
                    val m = META.matchEntire(line.trim())
                    if (m != null) {
                        hits = m.groupValues[1].toIntOrNull() ?: 0
                        emotion = m.groupValues[2].toFloatOrNull() ?: 0f
                        perm = m.groupValues[3] == "1"
                        hitAt = m.groupValues[4].toLongOrNull() ?: 0L
                    }
                }
                line.isNotBlank() -> body.append(line).append('\n')
            }
        }
        flush()
        return out
    }

    private fun write(f: File, entries: List<MemoryEntry>) {
        val sb = StringBuilder()
        entries.forEach { e ->
            sb.append("## ").append(STAMP.format(Date(e.at))).append('\n')
            sb.append("<!-- hits=").append(e.hits)
                .append(" e=").append(String.format(Locale.US, "%.2f", e.emotion))
                .append(" perm=").append(if (e.permanent) 1 else 0)
                .append(" hit=").append(e.lastHit)
                .append(" -->\n")
            sb.append(e.text).append("\n\n")
        }
        runCatching {
            f.parentFile?.mkdirs()
            f.writeText(sb.toString())
        }.onFailure { Utils.log("bot: memory write failed: $it") }
    }

    private fun parseStamp(label: String): Long =
        runCatching { STAMP.parse(label)?.time }.getOrNull() ?: System.currentTimeMillis()
}
