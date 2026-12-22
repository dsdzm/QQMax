package momoi.mod.qqpro.bot

import momoi.mod.qqpro.hook.sticker.StickerStore

/** 一条待发送消息气泡里的一部分：文字 / 系统表情 / 商城表情包。 */
sealed class OutPart {
    data class Text(val text: String) : OutPart()
    data class Face(val name: String, val index: Int) : OutPart()
    data class Sticker(val name: String, val sticker: StickerStore.Sticker) : OutPart()
    data class Fav(val name: String, val fav: BotStickers.Fav) : OutPart()
    data class At(val name: String) : OutPart()
}

data class Bubble(val parts: List<OutPart>, val replyTo: Long = 0L) {
    fun plainText(): String = parts.joinToString("") { p ->
        when (p) {
            is OutPart.Text -> p.text
            is OutPart.Face -> "[表情:${p.name}]"
            is OutPart.Sticker -> "[表情:${p.name}]"
            is OutPart.Fav -> "[表情:${p.name}]"
            is OutPart.At -> "@${p.name}"
        }
    }

    fun isEmpty(): Boolean = parts.all { it is OutPart.Text && it.text.isBlank() }
}

/**
 * 解析模型的回复：拆气泡、识别沉默（`[已读]`）、解析 `[表情:名字]` 标记。
 *
 * 气泡规则借鉴养鱼（DSH-Watch 的 FishBubbles）：
 *  - 模型按行输出，一行一个气泡（连发几条短消息更像真人）；
 *  - 长消息不切碎：一行可以是一整段长文本，交给发送端分片发出；
 *  - 超过 [maxBubbles] 条时多余的合并到最后一条（不截断内容）；
 *  - 去掉 Markdown 星号/列表符号，剥掉混进正文的思考标签。
 *
 * 沉默规则也来自养鱼：不想接话时整次只输出 `[已读]`，这时一个气泡都不发。
 */
object BotReply {

    private val SILENT_WORDS = setOf("已读", "沉默", "不回", "已读不回")
    private val READ_TAG = Regex("""^\s*[\[（(]\s*已读\s*[\]）)]\s*""")
    private val LIST_PREFIX = Regex("""^\s*(?:[-•*·]|\d{1,2}\s*[.、)])\s*""")
    private val MARKDOWN = Regex("""[*_`]{1,3}""")
    private val THINK_BLOCK = Regex(
        "(?is)<\\s*(?:thought|thinking|reasoning|analysis|scratchpad|思考)\\s*>.*?<\\s*/\\s*(?:thought|thinking|reasoning|analysis|scratchpad|思考)\\s*>"
    )
    private val THINK_OPEN = Regex(
        "(?is)<\\s*(?:thought|thinking|reasoning|analysis|scratchpad|思考)\\s*>.*$"
    )
    private val THINK_LINE = Regex("""(?im)^[ \t]*(?:思考|心里想|内心|心理活动)\s*[:：].*$""")

    /** `[回复:#123]` / `[reply:123]`：引用某条编号消息 */
    private val REPLY_TAG = Regex("""\[\s*(?:回复|reply)\s*[:：]?\s*#?\s*(\d{1,19})\s*]""", RegexOption.IGNORE_CASE)

    /** `[@名字]`、`[表情:微笑]`、`[表情包:猫猫]`、`【表情：m3】`、`[face:微笑]` */
    private val TOKEN = Regex(
        """[\[【［]\s*(?:@\s*([^\]】］\n]{1,40})|(?:收藏表情包|收藏表情|表情包|表情|face|emoji|sticker)\s*(?:[:：]\s*|\s+)([^\]】］\n]{1,60}))[\]】］]""",
        RegexOption.IGNORE_CASE,
    )

    fun stripThinking(text: String): String =
        text.replace(THINK_BLOCK, "")
            .replace(THINK_OPEN, "")
            .replace(THINK_LINE, "")
            .trim()

    /** 模型选择不回话：整次只输出了 [已读] / （已读）/ 沉默 之类。 */
    fun isSilent(raw: String): Boolean {
        val body = stripThinking(raw).trim()
        if (body.isEmpty()) return true
        val first = body.lines().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        val rest = body.lines().drop(1).joinToString("").trim()
        if (rest.isNotEmpty()) return false
        val clean = first.trim('（', '）', '(', ')', '[', ']', '【', '】', '［', '］', ' ', '。', '.', '，', ',')
        if (clean in SILENT_WORDS) return true
        // 「[已读]」「【已读】」之类
        return first.startsWith("[已读]") && first.removePrefix("[已读]").isBlank()
    }

    /**
     * 把一次模型回复解析成若干条气泡。
     *
     * @param maxBubbles 最多发几条（防止刷屏），超出部分合并到最后一条
     * @param maxChars 全部回复总字数上限
     */
    fun parse(raw: String, maxBubbles: Int, maxChars: Int): List<Bubble> {
        val body = stripThinking(raw)
        if (body.isBlank() || isSilent(body)) return emptyList()

        val lines = ArrayList<String>()
        body.replace("\r\n", "\n").replace('\r', '\n').split('\n').forEach { rawLine ->
            val line = cleanLine(rawLine)
            if (line.isNotEmpty()) lines += line
        }
        if (lines.isEmpty()) return emptyList()

        val bubbles = ArrayList<Bubble>()
        lines.forEach { line ->
            val bubble = parseLine(line)
            if (!bubble.isEmpty()) bubbles.add(bubble)
        }
        if (bubbles.isEmpty()) return emptyList()

        val limit = maxBubbles.coerceIn(1, 8)
        val merged = if (bubbles.size <= limit) bubbles else mergeTail(bubbles, limit)

        // 总字数上限：只作为防刷屏的安全阀，默认足够发长消息
        var remaining = maxChars.coerceIn(50, 20_000)
        val capped = ArrayList<Bubble>()
        for (b in merged) {
            if (remaining <= 0) break
            val textLen = b.parts.sumOf { if (it is OutPart.Text) it.text.length else 0 }
            if (textLen <= remaining) {
                capped.add(b)
                remaining -= textLen
            } else {
                val parts = ArrayList<OutPart>()
                var left = remaining
                for (p in b.parts) {
                    if (left <= 0) break
                    if (p is OutPart.Text) {
                        val t = if (p.text.length <= left) p.text else p.text.take(left) + "…"
                        parts.add(OutPart.Text(t))
                        left -= p.text.length.coerceAtMost(left)
                    } else {
                        parts.add(p)
                    }
                }
                val cut = Bubble(parts, b.replyTo)
                if (!cut.isEmpty()) capped.add(cut)
                remaining = 0
            }
        }
        return capped
    }

    /** 从若干气泡里提取纯文本（给短期上下文/日志用）。 */
    fun historyText(bubbles: List<Bubble>): String =
        bubbles.joinToString("\n") { it.plainText() }.trim()

    private fun cleanLine(raw: String): String =
        raw.replace(READ_TAG, "")
            .replace(LIST_PREFIX, "")
            .replace(MARKDOWN, "")
            .trim()

    private fun mergeTail(bubbles: ArrayList<Bubble>, limit: Int): ArrayList<Bubble> {
        val head = ArrayList<Bubble>(bubbles.take(limit - 1))
        val tailParts = ArrayList<OutPart>()
        bubbles.drop(limit - 1).forEachIndexed { i, b ->
            if (i > 0) tailParts.add(OutPart.Text(" "))
            tailParts.addAll(b.parts)
        }
        val tailText = StringBuilder()
        val cleanTail = ArrayList<OutPart>()
        tailParts.forEach { p ->
            if (p is OutPart.Text) {
                tailText.append(p.text)
            } else {
                cleanTail.add(p)
            }
        }
        val text = tailText.toString().trim()
        val finalParts = ArrayList<OutPart>()
        if (text.isNotEmpty()) finalParts.add(OutPart.Text(text))
        finalParts.addAll(cleanTail)
        head.add(Bubble(finalParts))
        return head
    }

    /** 解析一行里混着的文字、@ 与表情标记。 */
    private fun parseLine(line: String): Bubble {
        val allowEmoji = BotConfig.emojiEnabled.value
        val allowSticker = BotConfig.stickerEnabled.value
        val allowFav = BotConfig.favEmojiEnabled.value
        val parts = ArrayList<OutPart>()
        var cursor = 0
        val matches = TOKEN.findAll(line).toList()
        if (matches.isEmpty()) {
            return Bubble(listOf(OutPart.Text(line.trim())))
        }
        for (m in matches) {
            if (m.range.first > cursor) {
                val t = line.substring(cursor, m.range.first)
                if (t.isNotBlank()) parts.add(OutPart.Text(t))
            }
            cursor = m.range.last + 1
            val atName = m.groups[1]?.value
            val part: OutPart? = if (atName != null) {
                val name = atName.trim().trimStart('@').trim()
                if (name.isNotEmpty()) OutPart.At(name) else null
            } else {
                val token = m.groupValues[2].trim()
                resolveToken(token, allowEmoji, allowSticker, allowFav)
            }
            if (part != null) parts.add(part)
        }
        if (cursor < line.length) {
            val t = line.substring(cursor)
            if (t.isNotBlank()) parts.add(OutPart.Text(t))
        }
        if (parts.isEmpty()) return Bubble(emptyList())
        // 气泡首尾的空格没意义，顺手清掉
        val cleaned = ArrayList<OutPart>()
        parts.forEachIndexed { idx, p ->
            if (p is OutPart.Text) {
                var t = p.text
                if (idx == 0) t = t.trimStart()
                if (idx == parts.lastIndex) t = t.trimEnd()
                if (t.isNotEmpty()) cleaned.add(OutPart.Text(t))
            } else {
                cleaned.add(p)
            }
        }
        return Bubble(cleaned)
    }

    private fun resolveToken(token: String, allowEmoji: Boolean, allowSticker: Boolean, allowFav: Boolean): OutPart? {
        if (token == "随机" || token.equals("random", true)) {
            val pools = ArrayList<() -> OutPart?>()
            if (allowSticker) {
                pools += {
                    BotStickers.random()?.let { OutPart.Sticker(if (it.name.isBlank()) "随机" else it.name, it) }
                }
            }
            if (allowFav) {
                pools += {
                    BotStickers.randomFav()?.let { OutPart.Fav(if (it.name.isBlank()) "随机" else it.name, it) }
                }
            }
            if (allowEmoji) {
                pools += {
                    val (name, idx) = BotStickers.randomFace()
                    OutPart.Face(name, idx)
                }
            }
            if (pools.isEmpty()) return null
            val pick = pools[kotlin.random.Random.nextInt(pools.size)].invoke()
            if (pick != null) return pick
            return null
        }
        if (allowSticker) {
            BotStickers.findStickerByRef(token)?.let {
                return OutPart.Sticker(BotStickers.labelOf(it), it)
            }
        }
        if (allowFav) {
            BotStickers.findFavByRef(token)?.let {
                return OutPart.Fav(BotStickers.labelOf(it), it)
            }
        }
        if (allowEmoji) {
            BotStickers.faceIndex(token)?.let {
                val name = BotStickers.faceNameOf(it) ?: token
                return OutPart.Face(name, it)
            }
        }
        return null
    }
}
