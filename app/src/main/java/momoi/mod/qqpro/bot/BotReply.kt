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

    /** `[回复:#123]` / `[reply:123]`：引用某条编号消息（容忍模型漏括号、换行、全角等写法）。 */
    private val REPLY_TAG = Regex(
        """[\[【［(（]\s*(?:回\s*复|reply)\s*[:：]?\s*#?\s*(\d{1,20})\s*[\]】］)）]""",
        RegexOption.IGNORE_CASE,
    )
    private val REPLY_LOOSE = Regex(
        """(?m)^[ \t]*(?:回\s*复|reply)\s*[:：]\s*#?\s*(\d{1,20})\s*[\]】］)）]?""",
        RegexOption.IGNORE_CASE,
    )
    private val REPLY_EMPTY = Regex(
        """[\[【［(（]\s*(?:回\s*复|reply)\s*[\]】］)）]""",
        RegexOption.IGNORE_CASE,
    )
    /** 模型偶尔会把「回」和「复」拆成两行发出来。 */
    private val REPLY_BROKEN_LINE = Regex("""回\s*\n\s*复\s*(?=[:：])""")

    /** `[@名字]`、`[表情:微笑]`、`[表情包:猫猫]`、`【表情：m3】`、`[face:微笑]` */
    private val TOKEN = Regex(
        """[\[【［]\s*(?:@\s*([^\]】］\n]{1,40})|(?:收藏表情包|收藏表情|表情包|表情|face|emoji|sticker)\s*(?:[:：]\s*|\s+)([^\]】］\n]{1,60}))[\]】］]""",
        RegexOption.IGNORE_CASE,
    )

    data class ToolCall(val name: String, val arg: String, val raw: String)

    /** `[改人设:新的完整人设]`：AI 自己修改自己的人设，由 BotEngine 保存到 BotConfig.systemPrompt。 */
    private val PERSONA_TAG = Regex(
        """[\[【［]\s*(?:改\s*人\s*设|修改人设|更新人设|设置人设|新?人设|persona)\s*[:：]\s*([^\]】］\n]{1,3000})\s*[\]】］]""",
        RegexOption.IGNORE_CASE,
    )

    data class PersonaUpdate(val persona: String, val rest: String)

    /** 从回复里取出 [改人设:...]（可能和正文混在一起）；返回新人设与去掉标记后的正文。 */
    fun extractPersonaUpdate(raw: String): PersonaUpdate {
        if (!PERSONA_TAG.containsMatchIn(raw)) return PersonaUpdate("", raw)
        val matches = PERSONA_TAG.findAll(raw).toList()
        val persona = matches.lastOrNull()?.groupValues?.get(1)?.trim()
            ?.trim('「', '」', '"', '“', '”', '\'', ' ')
            .orEmpty()
        val rest = PERSONA_TAG.replace(raw, "").trim()
        return PersonaUpdate(persona, rest)
    }

    private val BARE_EMOJI = Regex("""[\[【［]\s*(?:发表情|表情包|表情)\s*[\]】］]""")
    private val TOOL_TAG = Regex(
        """[\[【［]\s*(?:工具|tool|调用)\s*[:：]\s*([A-Za-z_][A-Za-z0-9_]*)\s*([^\]】］]*?)\s*[\]】］]""",
        RegexOption.IGNORE_CASE,
    )
    private val SHORTCUT_TAGS: List<Pair<Regex, String>> = listOf(
        Regex("""[\[【［]\s*(?:查梗|查一下梗|梗)\s*[:：]\s*([^\]】］\n]{1,60})[\]】］]""") to "meme_search",
        Regex("""[\[【［]\s*(?:B站|b站|刷B站|哔哩哔哩)\s*[:：]\s*([^\]】］\n]{1,80})[\]】］]""") to "bili_search",
        Regex("""[\[【［]\s*(?:搜索|搜一下|搜)\s*[:：]\s*([^\]】］\n]{1,120})[\]】］]""") to "web_search",
    )

    /** 从模型输出里提取 [工具:名称 参数] / [搜索:...] / [B站:...] / [查梗:...]。 */
    fun extractToolCalls(raw: String): List<ToolCall> {
        val body = stripThinking(raw)
        val out = ArrayList<ToolCall>()
        TOOL_TAG.findAll(body).forEach { m ->
            val name = m.groupValues[1].trim()
            val arg = m.groupValues[2].trim()
            if (name.isNotEmpty()) out.add(ToolCall(name, arg, m.value))
        }
        SHORTCUT_TAGS.forEach { (regex, name) ->
            regex.findAll(body).forEach { m ->
                val arg = m.groupValues[1].trim()
                if (arg.isNotEmpty()) out.add(ToolCall(name, arg, m.value))
            }
        }
        return out.distinctBy { it.raw }
    }

    /** 去掉所有工具/查梗标记，避免被当普通文字发给对方。 */
    fun stripToolCalls(text: String): String {
        var out = TOOL_TAG.replace(text, "")
        SHORTCUT_TAGS.forEach { (regex, _) -> out = regex.replace(out, "") }
        return out.trim()
    }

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
        var body = REPLY_BROKEN_LINE.replace(stripThinking(raw), "回复")
        if (body.isBlank() || isSilent(body)) return emptyList()

        // 引用回复标记在整段开头/行首解析后从正文里剥掉，绝不能把 [回复:#xxx] 原样发到聊天里。
        var replyTo = 0L
        for (r in listOf(REPLY_TAG, REPLY_LOOSE)) {
            r.find(body)?.let { m ->
                if (replyTo == 0L) replyTo = m.groupValues[1].toLongOrNull() ?: 0L
            }
            body = r.replace(body, "")
        }
        body = REPLY_EMPTY.replace(body, "")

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
        if (replyTo != 0L) {
            val idx = bubbles.indexOfFirst { !it.isEmpty() }
            if (idx >= 0) bubbles[idx] = bubbles[idx].copy(replyTo = replyTo)
        }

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

    /** 常见 Unicode 表情 → QQ 系统表情名（模型即使忘了写标记也能发成 QQ 表情）。 */
    private val UNICODE_FACE = mapOf(
        "😀" to "呲牙", "😁" to "呲牙", "😄" to "呲牙", "😃" to "呲牙", "😆" to "憨笑",
        "😂" to "偷笑", "🤣" to "偷笑", "😊" to "害羞", "😍" to "色", "😘" to "亲亲",
        "😭" to "大哭", "😢" to "流泪", "😡" to "发怒", "😠" to "发怒", "👍" to "强",
        "👎" to "弱", "❤" to "爱心", "💔" to "心碎", "🎉" to "胜利", "🙏" to "抱拳",
        "🤔" to "疑问", "😅" to "擦汗", "😓" to "擦汗", "😴" to "睡", "🥺" to "委屈",
        "😳" to "惊恐", "😏" to "白眼", "😒" to "白眼", "🤗" to "拥抱", "🌹" to "玫瑰",
        "☕" to "咖啡", "🍺" to "啤酒", "🍉" to "西瓜", "💩" to "便便", "🤡" to "坏笑",
        "👌" to "OK", "✌" to "胜利", "🙃" to "微笑", "😋" to "调皮", "😜" to "调皮",
        "😎" to "酷", "😱" to "惊恐", "😰" to "擦汗", "😤" to "得意", "😐" to "发呆",
        "🙄" to "白眼", "🥰" to "害羞", "😚" to "亲亲", "💪" to "奋斗", "👏" to "鼓掌",
        "🎂" to "蛋糕", "🎁" to "礼物", "☀" to "太阳", "🌙" to "月亮", "⚡" to "闪电",
        "💣" to "炸弹", "⚽" to "足球", "💤" to "睡", "❓" to "疑问", "❗" to "激动",
    )

    private fun expandEmoji(text: String, allowEmoji: Boolean): List<OutPart> {
        if (!allowEmoji) return listOf(OutPart.Text(text))
        val out = ArrayList<OutPart>()
        val sb = StringBuilder()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val n = Character.charCount(cp)
            if (cp == 0xFE0F || cp == 0x200D) {
                i += n
                continue
            }
            val ch = String(Character.toChars(cp))
            val face = UNICODE_FACE[ch]
            if (face != null) {
                if (sb.isNotEmpty()) {
                    out.add(OutPart.Text(sb.toString()))
                    sb.setLength(0)
                }
                out.add(OutPart.Face(face, BotStickers.faceIndex(face) ?: 14))
            } else {
                sb.append(ch)
            }
            i += n
        }
        if (sb.isNotEmpty()) out.add(OutPart.Text(sb.toString()))
        return out.ifEmpty { listOf(OutPart.Text(text)) }
    }

    /** 解析一行里混着的文字、@ 与表情标记。 */
    private fun parseLine(rawLine: String): Bubble {
        val allowEmoji = BotConfig.emojiEnabled.value
        val allowSticker = BotConfig.stickerEnabled.value
        val allowFav = BotConfig.favEmojiEnabled.value
        val line = BARE_EMOJI.replace(rawLine, "[表情:随机]")
        val parts = ArrayList<OutPart>()
        var cursor = 0
        val matches = TOKEN.findAll(line).toList()
        if (matches.isEmpty()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return Bubble(emptyList())
            return Bubble(expandEmoji(trimmed, allowEmoji))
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
        // 把正文里的 Unicode 表情转换成 QQ 系统表情，并清掉气泡首尾空格
        val expanded = ArrayList<OutPart>()
        parts.forEach { p ->
            if (p is OutPart.Text) expanded.addAll(expandEmoji(p.text, allowEmoji)) else expanded.add(p)
        }
        val cleaned = ArrayList<OutPart>()
        expanded.forEachIndexed { idx, p ->
            if (p is OutPart.Text) {
                var t = p.text
                if (idx == 0 || (cleaned.isEmpty())) t = t.trimStart()
                if (idx == expanded.lastIndex) t = t.trimEnd()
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
