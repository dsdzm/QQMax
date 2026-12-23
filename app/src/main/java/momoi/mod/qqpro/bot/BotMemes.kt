package momoi.mod.qqpro.bot

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import momoi.mod.qqpro.util.Utils
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * 网络梗库：**JSON 插件，按需导入，不内置任何数据**。
 *
 * 插件文件放在 `filesDir/qqmax_bot/memes_plugins/` 下（支持 `.json` 与 `.json.gz`，可放多个，
 * 导入同名文件会覆盖）。用户可在机器人设置里通过文件选择器或 URL 导入，例如仓库里
 * `plugins/memewiki.meme.json`（由 dsh-memewiki 转成）。
 *
 * 兼容的 JSON 结构：
 *  - `{"name":"网络梗库","version":"1","memes":[{"title":"急了","tags":"...","summary":"...","aliases":"..."}]}`
 *  - 直接一个数组 `[{"title":"...","summary":"..."}]`
 *  - 简单映射 `{"急了":"释义", ...}`
 * 条目字段也接受常见别名：name/word/meme/term，desc/description/meaning/explanation/usage/text，
 * tags/tag，aliases/alias（数组或逗号分隔字符串都行）。
 *
 * 机器人可以写 `[查梗:关键词]` 或 `[工具:meme_search 关键词]` 查询，没导入插件时
 * 相关提示词不会出现，避免模型以为能查。
 */
object BotMemes {

    data class Entry(val title: String, val tags: String, val summary: String, val aliases: String)

    data class PluginInfo(val name: String, val file: String, val count: Int)

    data class ImportResult(
        val ok: Boolean,
        val message: String,
        val plugin: PluginInfo? = null,
        val count: Int = 0,
    )

    /** 仓库里现成的梗库插件地址（写在设置页「从 URL 安装」输入框里，按需下载）。 */
    const val DEFAULT_PLUGIN_URL =
        "https://raw.githubusercontent.com/dsdzm/QQMax/main/plugins/memewiki.meme.json"

    private const val MAX_FILE_BYTES = 32 * 1024 * 1024
    private const val MAX_SUMMARY_CHARS = 1200

    @Volatile
    private var entries: List<Entry> = emptyList()

    @Volatile
    private var plugins: List<PluginInfo> = emptyList()

    @Volatile
    private var signature: String? = null

    private val lock = Any()

    private fun ctx(): Context = Utils.application

    fun pluginDir(): File =
        File(ctx().filesDir, "qqmax_bot/memes_plugins").apply { mkdirs() }

    private fun pluginFiles(): List<File> =
        pluginDir().listFiles { f ->
            f.isFile && (f.name.endsWith(".json", true) || f.name.endsWith(".json.gz", true))
        }?.sortedBy { it.name }.orEmpty()

    private fun currentSignature(): String =
        pluginFiles().joinToString("|") { "${it.name}:${it.length()}:${it.lastModified()}" }

    private fun ensureLoaded() {
        val sig = currentSignature()
        if (sig == signature) return
        synchronized(lock) {
            if (sig == signature) return
            val all = ArrayList<Entry>(8600)
            val infos = ArrayList<PluginInfo>()
            pluginFiles().forEach { f ->
                runCatching {
                    val bytes = f.inputStream().use { readLimited(it, MAX_FILE_BYTES) }
                    val parsed = parseBytes(f.name, bytes)
                    if (parsed.first.isNotEmpty()) {
                        all.addAll(parsed.first)
                        infos.add(PluginInfo(parsed.second, f.name, parsed.first.size))
                    }
                }.onFailure { Utils.log("bot: meme plugin ${f.name} load failed: $it") }
            }
            entries = all
            plugins = infos
            signature = sig
            if (infos.isNotEmpty()) {
                Utils.log("bot: meme plugins loaded: ${infos.joinToString { "${it.name}(${it.count})" }}")
            }
        }
    }

    /** 插件里总共有多少条梗（未导入插件时为 0）。 */
    fun count(): Int {
        ensureLoaded()
        return entries.size
    }

    fun isAvailable(): Boolean = count() > 0

    fun pluginsInfo(): List<PluginInfo> {
        ensureLoaded()
        return plugins
    }

    fun statusText(): String {
        ensureLoaded()
        if (plugins.isEmpty()) return "梗库未导入"
        val total = entries.size
        val names = plugins.joinToString("、") { it.name.take(12) }
        return "梗库 $total 条（$names）"
    }

    fun detailText(): String {
        ensureLoaded()
        if (plugins.isEmpty()) {
            return "还没有导入梗库插件。\n\n点「导入梗库 JSON 插件」选本地文件，" +
                "或用「从 URL 安装」下载 plugins/memewiki.meme.json。"
        }
        val sb = StringBuilder()
        plugins.forEach { p ->
            sb.append("• ${p.name}：${p.count} 条（${p.file}）\n")
        }
        sb.append("共 ${entries.size} 条")
        return sb.toString()
    }

    /** 强制重新读取插件目录（导入/删除后调用）。 */
    fun reload() {
        synchronized(lock) {
            signature = null
            entries = emptyList()
            plugins = emptyList()
        }
        ensureLoaded()
    }

    // ── 导入 ────────────────────────────────────────────────────────────────────

    fun importFromUri(uri: Uri): ImportResult {
        val cr = ctx().contentResolver
        val name = displayName(uri) ?: "memes_${System.currentTimeMillis()}.json"
        val bytes = try {
            val input = cr.openInputStream(uri) ?: return ImportResult(false, "打不开所选文件")
            input.use { readLimited(it, MAX_FILE_BYTES) }
        } catch (t: Throwable) {
            return ImportResult(false, "读取文件失败：${t.message ?: t.javaClass.simpleName}")
        }
        return importBytes(name, bytes)
    }

    fun importFromUrl(url: String): ImportResult {
        val raw = url.trim()
        if (raw.isEmpty()) return ImportResult(false, "请填写插件 URL")
        if (!raw.startsWith("http://") && !raw.startsWith("https://")) {
            return ImportResult(false, "URL 需以 http:// 或 https:// 开头")
        }
        return try {
            val conn = (URL(raw).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 45_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "QQMax-MemePlugin")
                setRequestProperty("Accept", "*/*")
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) return ImportResult(false, "下载失败：HTTP $code")
                val bytes = conn.inputStream.use { readLimited(it, MAX_FILE_BYTES) }
                val name = raw.substringBefore('?').substringAfterLast('/').ifBlank { "memes.json" }
                importBytes(name, bytes)
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            ImportResult(false, "下载失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    fun importBytes(rawName: String, bytes: ByteArray): ImportResult {
        if (bytes.isEmpty()) return ImportResult(false, "文件为空")
        if (bytes.size > MAX_FILE_BYTES) return ImportResult(false, "文件太大（上限 32MB）")
        var safe = rawName.substringAfterLast('/').substringAfterLast('\\')
            .filter { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }
            .trimStart('.')
        if (safe.isEmpty()) safe = "memes_${System.currentTimeMillis()}.json"
        if (!safe.endsWith(".json", true) && !safe.endsWith(".json.gz", true)) safe += ".json"

        val parsed = try {
            parseBytes(safe, bytes)
        } catch (t: Throwable) {
            return ImportResult(false, "不是有效的梗库 JSON：${t.message ?: t.javaClass.simpleName}")
        }
        if (parsed.first.isEmpty()) {
            return ImportResult(false, "JSON 里没有找到梗条目（需要 memes 数组，条目含 title 与 summary）")
        }
        val target = File(pluginDir(), safe)
        try {
            target.writeBytes(bytes)
        } catch (t: Throwable) {
            return ImportResult(false, "保存插件失败：${t.message ?: t.javaClass.simpleName}")
        }
        reload()
        val info = plugins.firstOrNull { it.file == safe }
            ?: PluginInfo(parsed.second, safe, parsed.first.size)
        return ImportResult(
            ok = true,
            message = "已导入「${info.name}」：${info.count} 条梗",
            plugin = info,
            count = info.count,
        )
    }

    /** 删除所有已导入的梗库插件。 */
    fun clearPlugins() {
        pluginFiles().forEach { runCatching { it.delete() } }
        reload()
    }

    /** 删除某个插件文件。 */
    fun removePlugin(fileName: String): Boolean {
        val f = File(pluginDir(), fileName)
        val ok = f.isFile && runCatching { f.delete() }.getOrDefault(false)
        reload()
        return ok
    }

    private fun displayName(uri: Uri): String? = runCatching {
        ctx().contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun readLimited(input: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > limit) throw IllegalStateException("文件超过 ${limit / 1024 / 1024}MB")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    // ── JSON 解析 ───────────────────────────────────────────────────────────────

    private fun maybeGunzip(bytes: ByteArray): InputStream {
        val gz = bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()
        val raw = ByteArrayInputStream(bytes)
        return if (gz) GZIPInputStream(BufferedInputStream(raw)) else BufferedInputStream(raw)
    }

    private fun parseBytes(fileName: String, bytes: ByteArray): Pair<List<Entry>, String> {
        val text = maybeGunzip(bytes).bufferedReader(Charsets.UTF_8).use { it.readText() }.trim()
        if (text.isEmpty()) return emptyList<Entry>() to pluginNameFromFile(fileName)
        val out = ArrayList<Entry>()
        var name = pluginNameFromFile(fileName)
        when {
            text.startsWith("[") -> out.addAll(parseArray(JSONArray(text)))
            text.startsWith("{") -> {
                val root = JSONObject(text)
                val declared = root.optString("name").trim()
                if (declared.isNotEmpty()) name = declared
                val arr = root.optJSONArray("memes")
                    ?: root.optJSONArray("entries")
                    ?: root.optJSONArray("items")
                if (arr != null) {
                    out.addAll(parseArray(arr))
                } else {
                    // 兼容 {"梗名":"解释", ...} 这样的简单词表
                    val keys = root.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (k == "name" || k == "version" || k == "source" || k == "description") continue
                        when (val v = root.opt(k)) {
                            is String -> if (k.isNotBlank() && v.isNotBlank()) {
                                out.add(Entry(k.trim(), "", v.trim().take(MAX_SUMMARY_CHARS), ""))
                            }
                            is JSONObject -> entryOf(v, fallbackTitle = k)?.let { out.add(it) }
                        }
                    }
                }
            }
            else -> throw IllegalArgumentException("JSON 需以 { 或 [ 开头")
        }
        // 同名条目去重（保留先出现的）
        val seen = HashSet<String>(out.size * 2)
        val dedup = ArrayList<Entry>(out.size)
        out.forEach { e ->
            val key = e.title.lowercase()
            if (e.title.isNotBlank() && seen.add(key)) dedup.add(e)
        }
        return dedup to name
    }

    private fun pluginNameFromFile(fileName: String): String {
        var n = fileName
        if (n.endsWith(".gz", true)) n = n.dropLast(3)
        if (n.endsWith(".json", true)) n = n.dropLast(5)
        if (n.endsWith(".meme", true)) n = n.dropLast(5)
        return n.ifBlank { "梗库" }
    }

    private fun parseArray(arr: JSONArray): List<Entry> {
        val out = ArrayList<Entry>(arr.length())
        for (i in 0 until arr.length()) {
            when (val el = arr.opt(i)) {
                is JSONObject -> entryOf(el)?.let { out.add(it) }
                is String -> if (el.isNotBlank()) out.add(Entry(el.trim(), "", "", ""))
            }
        }
        return out
    }

    private fun entryOf(o: JSONObject, fallbackTitle: String = ""): Entry? {
        val title = firstNonBlank(o, "title", "name", "word", "meme", "term", "key", "label")
            .ifBlank { fallbackTitle.trim() }
        if (title.isBlank()) return null
        var summary = firstNonBlank(
            o, "summary", "desc", "description", "meaning", "explanation", "text", "content", "definition",
        )
        if (summary.isBlank()) summary = firstNonBlank(o, "usage", "example", "examples")
        if (summary.isBlank()) {
            // 只有 usage 时也保留一点内容，至少别是空条目
            summary = firstNonBlank(o, "origin", "originText")
        }
        val tags = collect(o, "tags", "tag", "category", "categories")
        val aliases = collect(o, "aliases", "alias", "aka", "keywords")
        return Entry(
            title = title.take(80),
            tags = tags.take(200),
            summary = summary.take(MAX_SUMMARY_CHARS),
            aliases = aliases.take(300),
        )
    }

    private fun firstNonBlank(o: JSONObject, vararg keys: String): String {
        keys.forEach { k ->
            val v = o.opt(k)
            val s = when (v) {
                is String -> v
                is JSONArray -> (0 until v.length()).joinToString("、") { v.optString(it) }
                is Number, is Boolean -> v.toString()
                else -> ""
            }.trim()
            if (s.isNotEmpty() && s != "null") return s
        }
        return ""
    }

    private fun collect(o: JSONObject, vararg keys: String): String {
        keys.forEach { k ->
            val v = o.opt(k) ?: return@forEach
            val s = when (v) {
                is JSONArray -> (0 until v.length()).joinToString("、") {
                    v.optString(it).trim()
                }.trim('、', ' ')
                is String -> v.trim()
                else -> ""
            }
            if (s.isNotEmpty() && s != "null") return s
        }
        return ""
    }

    // ── 查询 ────────────────────────────────────────────────────────────────────

    /** 查梗，返回给模型看的几行结果（释义尽量完整，模型才能学会并用出来）。 */
    fun search(query: String, limit: Int = 4): String {
        val q = query.trim()
        if (q.isEmpty()) return "缺少要查的梗"
        ensureLoaded()
        val all = entries
        if (all.isEmpty()) {
            return "还没有导入梗库插件（机器人设置 → 主动·梗库插件·DSH → 导入梗库 JSON 插件）"
        }

        val ql = q.lowercase()
        val tokens = tokenize(ql)
        val scored = ArrayList<Pair<Entry, Int>>()
        all.forEach { e ->
            val title = e.title.lowercase()
            val tags = e.tags.lowercase()
            val aliases = e.aliases.lowercase()
            val summary = e.summary.lowercase()
            var score = 0
            if (title == ql) score += 200
            if (title.contains(ql)) score += 90
            if (ql.contains(title) && title.length >= 2) score += 60
            if (aliases.contains(ql)) score += 70
            if (tags.contains(ql)) score += 35
            if (summary.contains(ql)) score += 20
            if (tokens.isNotEmpty()) {
                var tokenHit = 0
                tokens.forEach { t ->
                    var hit = 0
                    if (title.contains(t)) hit += 12
                    if (aliases.contains(t)) hit += 8
                    if (tags.contains(t)) hit += 5
                    if (summary.contains(t)) hit += 2
                    score += hit
                    if (hit > 0) tokenHit++
                }
                if (tokenHit > 1) score += tokenHit * 4
            }
            if (score > 0) scored.add(e to score)
        }
        if (scored.isEmpty()) return "梗库里没有找到「$q」"
        val top = scored.sortedByDescending { it.second }.take(limit.coerceIn(1, 5))
        return top.joinToString("\n") { (e, _) ->
            val sum = e.summary.replace('\n', ' ').trim().take(320)
            "「${e.title}」${if (e.tags.isNotBlank()) "（标签：${e.tags.take(60)}）" else ""}：$sum"
        }
    }

    /**
     * 自动匹配当前新消息里提到的梗，供提示词注入（让模型「知道」梗库里有什么、能顺手接梗）。
     * 匹配标题 / 别名在消息里出现，或短消息的词命中标题；没有匹配返回空串。
     */
    fun hintsFor(text: String, limit: Int = 3): String {
        val t = text.trim().lowercase()
        if (t.isEmpty()) return ""
        ensureLoaded()
        val all = entries
        if (all.isEmpty()) return ""
        val scored = ArrayList<Pair<Entry, Int>>()
        all.forEach { e ->
            val title = e.title.lowercase()
            val aliases = e.aliases.lowercase()
            var score = 0
            if (title.length >= 2 && t.contains(title)) score += 50 + minOf(title.length, 10) * 4
            if (aliases.isNotBlank()) {
                aliases.split('、', ',', '，', ' ').forEach { a ->
                    val al = a.trim()
                    if (al.length >= 2 && t.contains(al)) score += 30 + minOf(al.length, 8) * 2
                }
            }
            // 短消息（对方只发一句/一个词）再按分词命中标题来补
            if (t.length <= 60 && score == 0) {
                tokensOf(t).forEach { tok ->
                    if (tok.length >= 2 && title.contains(tok)) score += 10
                    else if (tok.length >= 2 && aliases.contains(tok)) score += 5
                }
            }
            if (score > 0) scored.add(e to score)
        }
        if (scored.isEmpty()) return ""
        return scored.sortedByDescending { it.second }.take(limit.coerceIn(1, 5))
            .joinToString("\n") { (e, _) ->
                val sum = e.summary.replace('\n', ' ').trim().take(260)
                "「${e.title}」${if (e.tags.isNotBlank()) "（${e.tags.take(40)}）" else ""}：$sum"
            }
    }

    /** 随机挑一条梗的短释义（主动发消息时给模型一点梗灵感）。 */
    fun randomSnippet(maxChars: Int = 110): String? {
        ensureLoaded()
        val all = entries
        if (all.isEmpty()) return null
        val e = all[kotlin.random.Random.nextInt(all.size)]
        return "「${e.title}」：${e.summary.replace('\n', ' ').trim().take(maxChars)}"
    }

    fun random(): String? {
        ensureLoaded()
        val all = entries
        if (all.isEmpty()) return null
        val e = all[kotlin.random.Random.nextInt(all.size)]
        return "「${e.title}」：${e.summary.replace('\n', ' ').take(140)}"
    }

    /** 把一段短消息分词：完整词（截 12 字）+ 中文二元组，用于在标题/别名里找匹配。 */
    private fun tokensOf(s: String): List<String> {
        val out = LinkedHashSet<String>()
        s.split(Regex("""[^\p{L}\p{N}]+""")).filter { it.isNotBlank() }.forEach { w ->
            if (w.length >= 2) out.add(w.take(12))
            if (w.length in 3..12 && w.any { it.code > 0x2E80 }) {
                for (i in 0 until w.length - 1) out.add(w.substring(i, i + 2))
            }
        }
        return out.toList()
    }

    private fun tokenize(s: String): List<String> {
        val raw = s.split(Regex("""[^\p{L}\p{N}]+""")).filter { it.isNotBlank() }
        val out = LinkedHashSet<String>()
        raw.forEach { t ->
            if (t.length >= 2) out.add(t.take(12))
            // 中文长词补二元组，方便「急了急了」命中「急了」
            if (t.length in 3..8 && t.any { it.code > 0x2E80 }) {
                for (i in 0 until t.length - 1) out.add(t.substring(i, i + 2))
            }
        }
        return out.toList()
    }
}
