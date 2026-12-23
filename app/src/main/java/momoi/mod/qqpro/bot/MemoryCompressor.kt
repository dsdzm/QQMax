package momoi.mod.qqpro.bot

import momoi.mod.qqpro.util.Utils

/**
 * 长期记忆整理（压缩）——借鉴养鱼（DSH-Watch）的记忆实现。
 *
 * 流程：取会话里最早的一段未整理消息 → 让模型拆成 1~5 条事件（`[*]`/`[!]`/`[-]` 标记，
 * `[=编号]` 表示在旧记忆上加深印象）→ 写入 [BotMemoryStore] → 从短期上下文删掉这段。
 *
 * 触发门槛刻意压低（默认 12 条 / 1200 字）：养鱼的经验是门槛按大模型上下文窗口设成
 * 几千 token 的话，日常聊天一天都攒不到，记忆永远是空的。多花一次摘要请求是值得的。
 */
object MemoryCompressor {

    @Volatile
    var lastInfo: String = ""
        private set

    @Volatile
    var compressing: Boolean = false
        private set

    private const val MIN_MESSAGES = 4
    private const val MAX_EVENTS = 8
    private const val MAX_EVENT_CHARS = 80
    private const val TRANSCRIPT_BUDGET = 3_600
    private const val REMEMBERED_LIMIT = 20

    private val MARKER = Regex("""^\[([*!~-])\]\s*(.+)$""")
    private val MERGE = Regex("""^\[=(\d+)\]\s*(.+)$""")

    /** 会话当前是否够格触发压缩。 */
    fun shouldCompress(session: BotSession): Boolean {
        if (!BotConfig.memoryEnabled.value) return false
        val turns = BotSessionStore.snapshot(session, 200)
        if (turns.size < MIN_MESSAGES) return false
        val triggerCount = BotConfig.memoryTriggerCount.value.coerceIn(MIN_MESSAGES, 100)
        val triggerChars = BotConfig.memoryTriggerChars.value.coerceIn(200, 10_000)
        if (turns.size >= triggerCount) return true
        return turns.sumOf { it.text.length } >= triggerChars
    }

    data class Result(val ok: Boolean, val added: Int, val message: String)

    /** 同步执行一次整理。调用方保证同一时刻只有一个 [compress]（见 BotEngine 的 memoryWorker）。 */
    fun compress(session: BotSession): Result {
        if (compressing) return Result(false, 0, "上一次整理还没结束")
        compressing = true
        try {
            val pending = BotSessionStore.snapshot(session, 200)
            if (pending.size < MIN_MESSAGES) return Result(false, 0, "内容太少")

            val cover = coverCount(pending, TRANSCRIPT_BUDGET)
            if (cover < 2) return Result(false, 0, "待整理的内容太少")
            val covered = pending.subList(0, cover)
            val transcript = renderTranscript(covered)
            if (transcript.isBlank()) return Result(false, 0, "没有可整理的内容")

            val remembered = BotMemoryStore.entries(session.key)
                .sortedByDescending { it.at }
                .take(REMEMBERED_LIMIT)

            val messages = ArrayList<LlmClient.Turn>()
            messages += LlmClient.Turn("system", compressInstruction(remembered.map { it.text.take(30) }))
            messages += LlmClient.Turn("user", transcript)

            val raw = try {
                LlmClient.chat(messages, 0.3, 900)
            } catch (e: LlmClient.LlmException) {
                lastInfo = "整理失败：${e.message}"
                return Result(false, 0, lastInfo)
            } catch (t: Throwable) {
                lastInfo = "整理异常：${t.message ?: t.javaClass.simpleName}"
                return Result(false, 0, lastInfo)
            }

            if (raw.isBlank()) {
                lastInfo = "模型返回空内容，未整理"
                return Result(false, 0, lastInfo)
            }

            // 事件时间取被整理第一条消息的时间，而不是现在——不然三天前的事会被记成今天
            val eventAt = covered.firstOrNull { it.at > 0 }?.at ?: System.currentTimeMillis()
            val parsed = parseEvents(raw, eventAt, remembered)
            val fresh = parsed.first
            val merges = parsed.second

            var written = 0
            if (fresh.isEmpty() && merges.isEmpty()) {
                val fallback = fallbackSplit(raw, eventAt)
                if (fallback.isEmpty()) {
                    lastInfo = "解析不出记忆内容"
                    return Result(false, 0, lastInfo)
                }
                BotMemoryStore.appendEvents(session.key, fallback, emptyList())
                written = fallback.size
            } else {
                BotMemoryStore.appendEvents(session.key, fresh, merges)
                written = fresh.size + merges.size
            }

            // 只有整理成功才真正丢掉这一段；期间新到达的消息都在尾部不受影响
            BotSessionStore.dropHead(session, cover)
            lastInfo = "记住 $written 条（覆盖 ${covered.size} 条消息）"
            Utils.log("bot: memory compressed, ${lastInfo}")
            return Result(true, written, lastInfo)
        } catch (t: Throwable) {
            lastInfo = "整理失败：${t.message ?: t.javaClass.simpleName}"
            Utils.log("bot: memory compress failed: $t")
            return Result(false, 0, lastInfo)
        } finally {
            compressing = false
        }
    }

    private fun coverCount(turns: List<StoredTurn>, budget: Int): Int {
        var used = 0
        var count = 0
        for (t in turns) {
            val len = t.text.length + 8
            if (count > 0 && used + len > budget) break
            used += len
            count++
        }
        return count
    }

    private fun renderTranscript(turns: List<StoredTurn>): String = buildString {
        turns.forEach { t ->
            val text = t.text.trim().replace('\n', ' ')
            if (text.isEmpty()) return@forEach
            val who = if (t.role == "assistant") "你" else if (t.text.contains('：')) "" else "对方"
            if (who.isEmpty()) append(text) else append(who).append("：").append(text)
            append('\n')
        }
    }

    private fun compressInstruction(remembered: List<String>): String = buildString {
        append("把下面的聊天记录拆成 1~8 条「你以后会记住的事」，每行一条。\n\n")
        append("格式：标记 + 空格 + 内容。\n")
        if (remembered.isNotEmpty()) {
            append("\n【你已经记得的事】（带编号，供你对照）\n")
            remembered.forEachIndexed { i, t -> append(i + 1).append(". ").append(t).append('\n') }
            append(
                "\n如果下面这段对话是在说上面**同一件事**（补充细节、又提了一次、有了新进展），\n" +
                    "就用 `[=编号]` 开头，后面写合并后的完整一句，例如：\n" +
                    "[=2] 约定每周日一起打游戏，晚上八点上线\n" +
                    "这样你不会把同一件事记成好几条。\n\n如果是新的事，用下面的标记开头：\n"
            )
        }
        append(
            "[*] 很重要、以后会一直记得的：约定、承诺、身份、很在意的事\n" +
                "[!] 情绪波动很大的：吵架、开心、难过、惊喜、离别\n" +
                "[-] 普通的事：聊过什么、做过什么、知道了什么小习惯\n\n" +
                "要求：\n" +
                "- 一条一件事，40 字以内，用「对方」「用户」「你」或群友昵称来写，不要写「用户说、我回答」的流水账。\n" +
                "- 尽量保留名字、地点、数字、日期、昵称、约定、喜好、梗和具体细节。\n" +
                "- 平淡的日常最多留一条，宁可少写也不要凑数；别漏掉重要的事。\n" +
                "- 只输出这些行，不要标题、不要解释、不要空行。"
        )
    }

    /** 解析模型输出：`[标记] 内容` / `[=编号] 内容`。 */
    private fun parseEvents(
        raw: String,
        at: Long,
        remembered: List<MemoryEntry>,
    ): Pair<List<MemoryEntry>, List<Pair<MemoryEntry, MemoryEntry>>> {
        val fresh = ArrayList<MemoryEntry>()
        val merges = ArrayList<Pair<MemoryEntry, MemoryEntry>>()
        raw.lines().forEach { line ->
            val t = line.trim().removePrefix("- ").trim()
            if (t.isEmpty()) return@forEach
            val merge = MERGE.find(t)
            if (merge != null) {
                val body = cleanBody(merge.groupValues[2])
                if (body.length < 4) return@forEach
                val incoming = MemoryEntry(
                    at = at,
                    text = body.take(MAX_EVENT_CHARS),
                    emotion = EmotionScore.of(body),
                )
                val target = merge.groupValues[1].toIntOrNull()?.let { remembered.getOrNull(it - 1) }
                if (target != null) merges += target to incoming else fresh += incoming
                return@forEach
            }
            val m = MARKER.find(t)
            if (m != null) {
                val body = cleanBody(m.groupValues[2])
                if (body.length >= 4) {
                    fresh += MemoryEntry(
                        at = at,
                        text = body.take(MAX_EVENT_CHARS),
                        emotion = EmotionScore.fromMarker(m.groupValues[1][0]),
                    )
                }
            }
        }
        if (fresh.isEmpty() && merges.isEmpty()) {
            return fallbackSplit(raw, at) to emptyList()
        }
        return fresh.take(MAX_EVENTS) to merges.take(MAX_EVENTS)
    }

    private fun cleanBody(s: String): String =
        s.trim().trim('-', '—', '·', ' ', '：', ':', '「', '」', '"').trim()

    private fun fallbackSplit(raw: String, at: Long): List<MemoryEntry> {
        val text = raw
            .replace(Regex("""^#{1,6}\s.*$""", RegexOption.MULTILINE), " ")
            .replace(Regex("""^[-*·]\s""", RegexOption.MULTILINE), "")
            .replace('\n', ' ')
            .trim()
        if (text.isEmpty()) return emptyList()
        val sentences = text.split('。', '！', '？', '.', '!', '?')
            .map { it.trim() }
            .filter { it.length >= 6 }
        if (sentences.isEmpty()) {
            return listOf(
                MemoryEntry(
                    at = at,
                    text = text.take(MAX_EVENT_CHARS),
                    emotion = EmotionScore.of(text),
                )
            )
        }
        return sentences.take(MAX_EVENTS).map {
            MemoryEntry(at = at, text = it.take(MAX_EVENT_CHARS), emotion = EmotionScore.of(it))
        }
    }
}
