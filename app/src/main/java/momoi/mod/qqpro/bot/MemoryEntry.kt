package momoi.mod.qqpro.bot

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 长期记忆的衰减参数——移植自养鱼（DSH-Watch）的记忆实现。
 *
 * 不用艾宾浩斯指数曲线而用**幂律** `R = (1 + t/τ)^(-k)`：尾巴长，很久以前的事会变成
 * "只记得个大概"但仍然在，更像真人的记忆。被提起会加深印象（时间常数变大），
 * 情绪强的事更容易被固化。
 */
object MemoryDecay {
    const val TAU_DAYS = 3.0
    const val HIT_GROWTH = 0.9
    const val EMOTION_GROWTH = 2.0
    const val EXPONENT = 0.65

    /** 低于这个保留度只记得个大概（注入时截短） */
    const val BLUR_AT = 0.45f
    /** 低于这个保留度不再进提示词，但文件里还留着 */
    const val FADE_AT = 0.18f
    /** 低于这个保留度且不是永久记忆，整理时可以清掉 */
    const val DROP_AT = 0.05f

    const val PERM_EMOTION = 0.85f
    const val PERM_EMOTION_HITS = 1
    const val PERM_HITS = 4
    const val PERM_SOFT_EMOTION = 0.60f
    const val PERM_SOFT_HITS = 3

    const val DAY_MS = 86_400_000.0
}

/**
 * 一条记忆——粒度为**一件事**（30~60 字，第三人称），而不是一段时间。
 *
 * 拆成事件后才能各自衰减：昨天吃了什么和上周的约定不该同生共死。
 */
data class MemoryEntry(
    val at: Long,
    val text: String,
    val hits: Int = 0,
    val emotion: Float = 0f,
    val lastHit: Long = at,
    val permanent: Boolean = false,
) {
    fun retention(now: Long): Float {
        if (permanent) return 1f
        val days = ((now - lastHit).coerceAtLeast(0L)) / MemoryDecay.DAY_MS
        val tau = MemoryDecay.TAU_DAYS *
            (1.0 + hits * MemoryDecay.HIT_GROWTH) *
            (1.0 + emotion * MemoryDecay.EMOTION_GROWTH)
        return (1.0 + days / tau).pow(-MemoryDecay.EXPONENT).toFloat()
    }

    fun isFaded(now: Long): Boolean = !permanent && retention(now) < MemoryDecay.FADE_AT
    fun isBlurred(now: Long): Boolean = !permanent && retention(now) < MemoryDecay.BLUR_AT

    fun reinforce(by: MemoryEntry, now: Long): MemoryEntry = copy(
        text = if (by.text.length > text.length) by.text else text,
        at = min(at, by.at),
        hits = hits + 1,
        emotion = max(emotion, by.emotion),
        lastHit = now,
        permanent = permanent || isConsolidated(hits + 1, max(emotion, by.emotion)),
    )

    private fun isConsolidated(hits: Int, emotion: Float): Boolean =
        (emotion >= MemoryDecay.PERM_EMOTION && hits >= MemoryDecay.PERM_EMOTION_HITS) ||
            hits >= MemoryDecay.PERM_HITS ||
            (emotion >= MemoryDecay.PERM_SOFT_EMOTION && hits >= MemoryDecay.PERM_SOFT_HITS)

    fun consolidated(): MemoryEntry =
        if (permanent || !isConsolidated(hits, emotion)) this
        else copy(permanent = true)

    /** 模糊后的注入形态：留前半句 + 一句"记不太清了"。 */
    fun blurredText(): String {
        val clean = text.trim()
        if (clean.length <= 24) return "$clean（记不太清了）"
        val cut = clean.take(24)
        val stop = cut.lastIndexOfAny(charArrayOf('。', '，', '、', '；', ' '))
        val head = if (stop >= 8) cut.substring(0, stop) else cut
        return "$head……（记不太清了）"
    }
}

/** 从一句话里估情绪强度（本地启发式，和模型给的标记取较大值）。 */
object EmotionScore {
    private val STRONG = listOf(
        "爱你", "我爱你", "恨你", "我恨", "想你", "别走", "不要走", "离开我",
        "对不起", "原谅", "分手", "绝交", "再也不", "最后一次", "第一次",
        "发誓", "答应我", "保证", "秘密", "只有你", "永远", "一辈子",
        "崩溃", "哭了", "哭得", "心疼", "难受", "害怕", "恐惧", "绝望",
        "想你", "舍不得", "离不开", "撑不住", "扛不住", "最怕", "孤独",
        "惊喜", "感动", "谢谢你", "救了我", "生病", "住院", "手术", "葬礼",
    )
    private val MEDIUM = listOf(
        "喜欢", "讨厌", "生气", "难过", "开心", "高兴", "委屈", "孤单",
        "寂寞", "想念", "思念", "担心", "后悔", "抱歉", "温暖",
        "重要", "珍惜", "在乎", "烦", "累", "压力",
    )
    private val DETAIL = Regex("""\d|[A-Za-z]{2,}|「[^」]+」|"[^"]+"""")

    fun of(text: String): Float {
        if (text.isBlank()) return 0f
        var score = 0f
        if (STRONG.any { text.contains(it) }) score += 0.55f
        val mediumHits = MEDIUM.count { text.contains(it) }
        score += min(0.35f, mediumHits * 0.15f)
        val bangs = Regex("""[!！]{1,}""").findAll(text).sumOf { it.value.length }
        val asks = Regex("""[?？]{2,}""").findAll(text).count()
        score += min(0.20f, bangs * 0.08f + asks * 0.10f)
        if (DETAIL.containsMatchIn(text)) score += 0.10f
        if (text.length >= 30) score += 0.05f
        return score.coerceIn(0f, 1f)
    }

    fun fromMarker(marker: Char): Float = when (marker) {
        '*' -> 0.90f
        '!' -> 0.72f
        '~' -> 0.45f
        else -> 0.10f
    }
}

/** 本地近重复判断（模型没给合并编号时的兜底，阈值很高，只合并几乎一字不差的）。 */
object MemorySimilarity {
    const val THRESHOLD = 0.92f

    fun same(a: String, b: String): Boolean {
        val x = clean(a)
        val y = clean(b)
        if (x.isEmpty() || y.isEmpty()) return false
        return longestCommonRun(x, y).toFloat() / min(x.length, y.length) >= THRESHOLD
    }

    private fun clean(s: String): String = s.filter { it.isLetterOrDigit() }

    private fun longestCommonRun(x: String, y: String): Int {
        if (x.isEmpty() || y.isEmpty()) return 0
        var best = 0
        var prev = IntArray(y.length + 1)
        var cur = IntArray(y.length + 1)
        for (i in 1..x.length) {
            for (j in 1..y.length) {
                cur[j] = if (x[i - 1] == y[j - 1]) prev[j - 1] + 1 else 0
                if (cur[j] > best) best = cur[j]
            }
            val swap = prev
            prev = cur
            cur = swap
            cur.fill(0)
        }
        return best
    }
}

/** 渲染记忆条目为提示词里的几行。 */
object MemoryRender {

    fun render(entries: List<MemoryEntry>, now: Long, max: Int): String {
        if (entries.isEmpty() || max <= 0) return ""
        val alive = entries.filter { !it.isFaded(now) }
        if (alive.isEmpty()) return ""
        // 不是只取最新的几条：永久记忆 / 印象最深的（保留度高）优先，最近的在同档内优先。
        // 否则聊久了早期的重要约定会被新记忆挤出提示词。
        val selected = alive.sortedWith(
            compareByDescending<MemoryEntry> { it.permanent }
                .thenByDescending { it.retention(now) }
                .thenByDescending { it.at }
        ).take(max).sortedBy { it.at }
        return selected.joinToString("\n") { e ->
            val body = if (e.isBlurred(now)) e.blurredText() else e.text
            "- (${whenText(e.at, now)}) $body"
        }
    }

    private fun whenText(at: Long, now: Long): String {
        val diff = (now - at).coerceAtLeast(0L)
        val day = 86_400_000L
        return when {
            diff < 3_600_000L -> "刚刚"
            diff < day -> "${diff / 3_600_000L} 小时前"
            diff < day * 2 -> "昨天"
            diff < day * 7 -> "${diff / day} 天前"
            diff < day * 30 -> "${diff / (day * 7)} 周前"
            else -> "${diff / day} 天前"
        }
    }
}
