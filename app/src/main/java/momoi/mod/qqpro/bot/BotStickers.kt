package momoi.mod.qqpro.bot

import com.tencent.mobileqq.qroute.QRoute
import com.tencent.qqnt.emotion.adapter.api.IMarketFaceApi
import com.tencent.qqnt.kernel.nativeinterface.Contact
import com.tencent.qqnt.kernel.nativeinterface.CustomEmotionData
import com.tencent.qqnt.kernel.nativeinterface.IOperateCallback
import com.tencent.qqnt.kernel.nativeinterface.MsgElement
import com.tencent.qqnt.msg.KernelServiceUtil
import com.tencent.qqnt.watch.emotion.util.EmosmUtils
import momoi.mod.qqpro.MsgUtil
import momoi.mod.qqpro.enums.ElementType
import momoi.mod.qqpro.hook.sticker.StickerStore
import download
import momoi.mod.qqpro.util.Utils
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * 表情能力：QQ 系统小黄脸（FaceElement）与手表本机的商城表情包（MarketFaceElement）。
 *
 * 表情包直接复用 [StickerStore] 读到的「用户已拥有的表情包」——也就是手机上添加同步到手表
 * 的那批，名字来自表情包 JSON，模型可以用 `[表情:名字]` 点名，或用 `[表情:随机]` 抽一张。
 * 发送时照搬 [StickerStore.send] 已验证的链路（取表情 JSON → 加密钥 → createMarketFaceElement
 * → sendMsg），只是把目标会话从「当前聊天」换成机器人要回复的会话。
 */
object BotStickers {

    /** 常用 QQ 系统表情：名字 → 本地 faceIndex。模型用 `[表情:微笑]` 这种写法。 */
    private val FACES: Map<String, Int> = linkedMapOf(
        "惊讶" to 0, "撇嘴" to 1, "色" to 2, "发呆" to 3, "得意" to 4, "流泪" to 5,
        "害羞" to 6, "闭嘴" to 7, "睡" to 8, "大哭" to 9, "尴尬" to 10, "发怒" to 11,
        "调皮" to 12, "呲牙" to 13, "微笑" to 14, "难过" to 15, "酷" to 16, "冷汗" to 17,
        "抓狂" to 18, "吐" to 19, "偷笑" to 20, "可爱" to 21, "白眼" to 22, "傲慢" to 23,
        "饥饿" to 24, "困" to 25, "惊恐" to 26, "流汗" to 27, "憨笑" to 28, "悠闲" to 29,
        "奋斗" to 30, "咒骂" to 31, "疑问" to 32, "嘘" to 33, "晕" to 34, "折磨" to 35,
        "衰" to 36, "骷髅" to 37, "敲打" to 38, "再见" to 39, "擦汗" to 40, "抠鼻" to 41,
        "鼓掌" to 42, "糗大了" to 43, "坏笑" to 44, "哈欠" to 47, "鄙视" to 48, "委屈" to 49,
        "快哭了" to 50, "阴险" to 51, "亲亲" to 52, "吓" to 53, "可怜" to 54, "菜刀" to 55,
        "西瓜" to 56, "啤酒" to 57, "咖啡" to 60, "饭" to 61, "猪头" to 62, "玫瑰" to 63,
        "凋谢" to 64, "嘴唇" to 65, "爱心" to 66, "心碎" to 67, "蛋糕" to 68, "闪电" to 69,
        "炸弹" to 70, "足球" to 72, "便便" to 74, "月亮" to 75, "太阳" to 76, "礼物" to 77,
        "拥抱" to 78, "强" to 79, "弱" to 80, "握手" to 81, "胜利" to 82, "抱拳" to 83,
        "勾引" to 84, "拳头" to 85, "差劲" to 86, "爱你" to 87, "NO" to 88, "OK" to 89,
        "爱情" to 90, "飞吻" to 91, "发抖" to 93, "怄火" to 94, "转圈" to 95, "磕头" to 96,
        "回头" to 97, "投降" to 99, "激动" to 100, "左太极" to 103, "右太极" to 104,
    )

    /** 给提示词列的常用表情名（选最常用的那批，避免提示词太长）。 */
    private val PROMPT_FACES = listOf(
        "微笑", "偷笑", "呲牙", "可爱", "憨笑", "得意", "调皮", "坏笑", "害羞", "亲亲", "飞吻",
        "爱心", "玫瑰", "拥抱", "鼓掌", "强", "抱拳", "胜利", "OK", "疑问", "冷汗", "擦汗",
        "流泪", "大哭", "委屈", "快哭了", "难过", "惊恐", "发怒", "白眼", "酷", "困", "睡",
        "叹气", "衰", "骷髅", "便便", "咖啡", "蛋糕", "礼物",
    )

    /** 本机 QQ 收藏夹里的一张收藏表情；[markFace] 为 true 时按商城表情发送，否则按图片文件发送。 */
    data class Fav(
        val name: String,
        val path: String,
        val url: String,
        val md5: String,
        val markFace: Boolean,
        val epId: Int,
        val eId: String,
    )

    private const val MAX_SAVED = 80
    private const val MAX_SAVE_BYTES = 3L * 1024 * 1024

    private val lock = Any()
    private var all: List<StickerStore.Sticker> = emptyList()
    private var byName: Map<String, List<StickerStore.Sticker>> = emptyMap()
    private var loaded = false
    private var lastError: String = ""

    /** QQ 收藏夹里的表情。 */
    private var qqFavs: List<Fav> = emptyList()
    /** 机器人自己存下来的表情（别人发来的商城表情 / 图片自动保存或 [存表情] 保存）。 */
    private var savedFavs: List<Fav> = emptyList()
    /** qqFavs + savedFavs 的合并列表，模型看到的 f1..fN 就是它。 */
    private var favs: List<Fav> = emptyList()
    private var favByName: Map<String, List<Fav>> = emptyMap()
    private var favsLoaded = false
    private var savedLoaded = false
    private var favError: String = ""

    // ── semantic captions ──────────────────────────────────────────────────────
    // QQ 表情包 JSON 里的名字经常是空的或者「表情1」，收藏表情也大多没有文字描述，模型根本
    // 不知道该挑哪张。这里让配置的看图模型给每张表情写一句「画面 + 含义」的概括，缓存到
    // sticker_notes.json；提示词里按编号列出概括，模型用 [表情:m3] / [表情:f2] 点名发送。
    // key: 商城表情 "m:epId:eId"，收藏表情 "f:md5 或 hash"。

    private val notes = java.util.concurrent.ConcurrentHashMap<String, String>()
    private var notesLoaded = false
    private val describing = AtomicBoolean(false)
    private val describePending = AtomicBoolean(false)
    private val noteIoLock = Any()
    @Volatile
    private var captionProgress: String = ""
    @Volatile
    private var captionError: String = ""

    private fun noteKey(s: StickerStore.Sticker): String = "m:${s.epId}:${s.eId}"

    private fun noteKey(f: Fav): String {
        val id = f.md5.trim().ifBlank {
            f.url.trim().ifBlank { f.path.trim() }.let { Integer.toHexString(it.hashCode()) }
        }
        return "f:$id"
    }

    private fun ensureNotesLoaded() {
        if (notesLoaded) return
        synchronized(lock) {
            if (notesLoaded) return
            notesLoaded = true
            runCatching { readNotes() }.getOrDefault(emptyMap()).forEach { (k, v) -> notes[k] = v }
        }
    }

    fun labelOf(s: StickerStore.Sticker): String =
        notes[noteKey(s)]?.takeIf { it.isNotBlank() } ?: s.name.trim().ifEmpty { "表情包" }

    fun labelOf(f: Fav): String =
        notes[noteKey(f)]?.takeIf { it.isNotBlank() } ?: f.name.trim().ifEmpty { "收藏表情" }

    fun faceIndex(name: String): Int? {
        val n = name.trim()
        FACES[n]?.let { return it }
        // 容忍 "微笑表情" / "大笑" 这类写法：包含匹配
        return FACES.entries.firstOrNull { n.contains(it.key) || it.key.contains(n) }?.value
    }

    fun faceNameOf(index: Int): String? = FACES.entries.firstOrNull { it.value == index }?.key

    fun randomFace(): Pair<String, Int> {
        val e = FACES.entries.elementAt(Random.nextInt(FACES.size))
        return e.key to e.value
    }

    fun promptFaceNames(): String = PROMPT_FACES.joinToString("、")

    /** 可用表情包名字（给模型看的短列表）。 */
    fun promptStickerNames(max: Int = 30): String {
        ensureLoadedFromDisk()
        val names = synchronized(lock) { all.map { labelOf(it) }.filter { it.isNotEmpty() }.distinct() }
        if (names.isEmpty()) return ""
        return names.take(max).joinToString("、")
    }

    fun count(): Int = synchronized(lock) { all.size }

    fun favCount(): Int = synchronized(lock) { favs.size }

    /** 收藏表情名字（给模型看的短列表）。 */
    fun promptFavNames(max: Int = 20): String {
        ensureLoadedFromDisk()
        val names = synchronized(lock) { favs.map { labelOf(it) }.filter { it.isNotEmpty() }.distinct() }
        if (names.isEmpty()) return ""
        return names.take(max).joinToString("、")
    }

    private val lastFavRefresh = AtomicLong(0L)

    /** 收藏表情还没加载到时按 2 分钟一次节流后台刷新（提示词构建/收到消息时调用）。 */
    fun ensureFavsLoadedAsync() {
        if (!BotConfig.favEmojiEnabled.value) return
        ensureLoadedFromDisk()
        if (synchronized(lock) { favs.isNotEmpty() }) return
        val now = System.currentTimeMillis()
        val last = lastFavRefresh.get()
        if (now - last < 120_000L) return
        if (!lastFavRefresh.compareAndSet(last, now)) return
        refreshAsync()
    }

    /**
     * 收藏表情清单（模型优先用的个人表情）：`f1=猫猫一脸痴呆；f2=……`。
     * 编号与 [findFavByRef] 的 f1..fN 顺序一致；[focusText] 非空时把和当前消息相关的排前面，
     * 方便模型挑贴切的收藏表情；[maxItems]/[maxChars] 控制长度，避免把后面表情都挤掉。
     */
    fun favCatalogFor(focusText: String = "", maxChars: Int = 900, maxItems: Int = 36): String {
        ensureLoadedFromDisk()
        if (!BotConfig.favEmojiEnabled.value) return ""
        val focus = focusText.trim().lowercase()
        val indexed = synchronized(lock) {
            favs.mapIndexed { i, f -> Triple(i + 1, f, scoreFav(f, focus)) }
        }
        if (indexed.isEmpty()) return ""
        // 相关的排前面，其余保持原顺序；编号用原本的 fN 不变
        val ordered = indexed.sortedWith(
            compareByDescending<Triple<Int, Fav, Int>> { it.third }.thenBy { it.first }
        )
        val sb = StringBuilder()
        var shown = 0
        for ((idx, f, _) in ordered) {
            if (shown >= maxItems) break
            val line = "f$idx=${labelOf(f).replace('\n', ' ').take(26)}"
            if (sb.isNotEmpty() && sb.length + line.length + 1 > maxChars) break
            if (sb.isNotEmpty()) sb.append('；')
            sb.append(line)
            shown++
        }
        if (shown < indexed.size) sb.append("；……（还有 ${indexed.size - shown} 个未列出，可写 [表情:随机]）")
        return sb.toString()
    }

    private fun scoreFav(f: Fav, focusLower: String): Int {
        if (focusLower.isEmpty()) return 0
        val label = (labelOf(f) + " " + f.name).lowercase()
        var score = 0
        label.split(Regex("""[\s、,，/|:：]+""")).forEach { w ->
            if (w.length >= 2 && focusLower.contains(w)) score += 10
        }
        // 中文二元组重合：消息里出现「笑」「开心」等字眼能带出相关表情
        val cjk = label.filter { it.code > 0x2E80 }
        for (i in 0 until focusLower.length - 1) {
            val a = focusLower[i]
            val b = focusLower[i + 1]
            if (a.code > 0x2E80 || b.code > 0x2E80) {
                val bg = "$a$b"
                if (cjk.contains(bg)) score += 1
            }
        }
        return score
    }

    /** 商城表情包清单：`m1=猫猫一脸痴呆；m2=……`（独立预算，不会挤掉收藏表情）。 */
    fun stickerCatalog(maxChars: Int = 700, maxItems: Int = 28): String {
        ensureLoadedFromDisk()
        if (!BotConfig.stickerEnabled.value) return ""
        val lines = synchronized(lock) {
            all.mapIndexed { i, s -> "m${i + 1}=${labelOf(s).replace('\n', ' ').take(24)}" }
        }
        if (lines.isEmpty()) return ""
        val sb = StringBuilder()
        var shown = 0
        for (line in lines) {
            if (shown >= maxItems) break
            if (sb.isNotEmpty() && sb.length + line.length + 1 > maxChars) break
            if (sb.isNotEmpty()) sb.append('；')
            sb.append(line)
            shown++
        }
        if (shown < lines.size) sb.append("；……（还有 ${lines.size - shown} 个未列出）")
        return sb.toString()
    }

    /**
     * 给模型看的可用表情清单：`m1=猫猫一脸痴呆；f2=……`。编号由当前列表顺序决定，
     * 解析 [表情:编号] 时用同一顺序，所以模型每次看到的都是最新概括。
     */
    fun catalog(maxChars: Int = 1800): String {
        val fav = favCatalogFor("", maxChars / 2, 24)
        val stk = stickerCatalog(maxChars / 2, 24)
        return listOf(fav, stk).filter { it.isNotBlank() }.joinToString("；")
    }

    fun statusText(): String {
        ensureLoadedFromDisk()
        val n = count()
        val fav = synchronized(lock) { favs.size }
        val descSticker = synchronized(lock) { all.count { notes.containsKey(noteKey(it)) } }
        val descFav = synchronized(lock) { favs.count { notes.containsKey(noteKey(it)) } }
        val parts = ArrayList<String>()
        if (BotConfig.stickerEnabled.value) {
            parts += when {
                n > 0 -> "表情包 $n 个（已概括 $descSticker）"
                lastError.isNotEmpty() -> "表情包未加载：$lastError"
                else -> "表情包未加载"
            }
        } else {
            parts += "表情包未启用"
        }
        if (BotConfig.favEmojiEnabled.value) {
            parts += when {
                fav > 0 -> {
                    val saved = synchronized(lock) { savedFavs.size }
                    if (saved > 0) "收藏表情 $fav 个（已概括 $descFav，含保存 $saved）"
                    else "收藏表情 $fav 个（已概括 $descFav）"
                }
                favError.isNotEmpty() -> "收藏表情未加载：$favError"
                else -> "收藏表情未加载"
            }
        }
        if (captionProgress.isNotEmpty()) parts += "正在概括表情 $captionProgress"
        if (captionError.isNotEmpty()) parts += "表情概括失败：${captionError.take(40)}"
        return parts.joinToString(" · ")
    }

    /** 按名字找一张商城表情包：先精确，再包含匹配；找不到返回 null。 */
    fun find(name: String): StickerStore.Sticker? = findStickerByRef(name)

    /**
     * 解析模型写的表情引用：`m3`（清单编号）、概括文字（如「猫猫痴呆」）或原始包名。
     */
    fun findStickerByRef(ref: String): StickerStore.Sticker? {
        ensureLoadedFromDisk()
        val n = ref.trim()
        if (n.isEmpty()) return null
        synchronized(lock) {
            val id = Regex("""^[mM]\s*#?\s*(\d{1,3})$""").matchEntire(n)
            if (id != null) {
                val idx = (id.groupValues[1].toIntOrNull() ?: 0) - 1
                if (idx in all.indices) return all[idx]
            }
            if (n.length >= 2) {
                all.firstOrNull { s ->
                    val note = notes[noteKey(s)]
                    note != null && (note == n || note.contains(n) || (note.length >= 2 && n.contains(note)))
                }?.let { return it }
            }
            byName[n]?.firstOrNull()?.let { return it }
            byName.entries.firstOrNull { n.contains(it.key) || it.key.contains(n) }?.value?.firstOrNull()
                ?.let { return it }
            return null
        }
    }

    fun random(): StickerStore.Sticker? {
        ensureLoadedFromDisk()
        synchronized(lock) {
            if (all.isEmpty()) return null
            return all[Random.nextInt(all.size)]
        }
    }

    private fun ensureLoadedFromDisk() {
        if (loaded && favsLoaded && savedLoaded && notesLoaded) return
        synchronized(lock) {
            var favsChanged = false
            if (!loaded) {
                val cached = runCatching { readCache() }.getOrDefault(emptyList())
                if (cached.isNotEmpty()) apply(cached)
                loaded = true
            }
            if (!favsLoaded) {
                val cachedFavs = runCatching { readFavCache() }.getOrDefault(emptyList())
                qqFavs = cachedFavs
                favsLoaded = true
                favsChanged = true
            }
            if (!savedLoaded) {
                val cachedSaved = runCatching { readSavedCache() }.getOrDefault(emptyList())
                savedFavs = cachedSaved
                savedLoaded = true
                favsChanged = true
            }
            if (favsChanged) rebuildFavs()
            if (!notesLoaded) {
                notesLoaded = true
                runCatching { readNotes() }.getOrDefault(emptyMap()).forEach { (k, v) -> notes[k] = v }
            }
        }
    }

    /**
     * 从 QQ 表情系统拉取本机拥有的表情包并缓存。
     * 回调在后台线程，[onDone] 收到刷新后的数量。
     */
    fun refreshAsync(onDone: ((Int) -> Unit)? = null) {
        val wantStickers = BotConfig.stickerEnabled.value
        val wantFavs = BotConfig.favEmojiEnabled.value
        if (!wantStickers && !wantFavs) {
            onDone?.invoke(0)
            return
        }
        Thread {
            var count = 0
            if (wantStickers) {
                try {
                    val packs = fetchPacks()
                    if (packs.isNotEmpty()) {
                        val stickers = fetchStickers(packs)
                        if (stickers.isNotEmpty()) {
                            synchronized(lock) {
                                apply(stickers)
                                loaded = true
                                lastError = ""
                            }
                            writeCache(stickers)
                            count = stickers.size
                        } else {
                            lastError = "没有找到表情包"
                        }
                    } else {
                        lastError = "没有找到表情包"
                    }
                    Utils.log("bot: stickers refreshed count=$count")
                } catch (t: Throwable) {
                    lastError = t.message ?: t.javaClass.simpleName
                    Utils.log("bot: stickers refresh failed: $t")
                }
            }
            if (wantFavs) {
                try {
                    val list = fetchFavs()
                    synchronized(lock) {
                        applyFavs(list)
                        favsLoaded = true
                        favError = if (list.isEmpty()) "未读取到收藏表情" else ""
                    }
                    if (list.isNotEmpty()) writeFavCache(list)
                    Utils.log("bot: fav emojis refreshed count=${list.size}")
                } catch (t: Throwable) {
                    synchronized(lock) { favError = t.message ?: t.javaClass.simpleName }
                    Utils.log("bot: fav emoji refresh failed: $t")
                }
            }
            runCatching { onDone?.invoke(count) }
            ensureDescribedAsync()
        }.apply {
            isDaemon = true
            name = "bot-stickers"
        }.start()
    }

    // ── AI captioning ───────────────────────────────────────────────────────────

    /**
     * 后台让看图模型给还没概括过的表情各写一句「画面 + 含义」，结果缓存到磁盘。
     * 4 张一批发送节省请求数；批量返回条数对不上时退回逐张请求。连续失败 3 次就停，
     * 错误显示在设置页状态里，不会无限刷请求。
     */
    fun ensureDescribedAsync() {
        if (!BotConfig.visionEnabled.value) return
        if (BotConfig.apiKey.value.isBlank() || BotConfig.model.value.isBlank()) return
        if (!BotConfig.stickerEnabled.value && !BotConfig.favEmojiEnabled.value) return
        if (!describing.compareAndSet(false, true)) {
            // 正在概括时又来了新表情：让当前这一轮结束后再补一轮
            describePending.set(true)
            return
        }
        Thread {
            try {
                var rounds = 0
                do {
                    describePending.set(false)
                    describeMissing()
                    rounds++
                } while (describePending.get() && rounds < 3)
            } catch (t: Throwable) {
                captionError = t.message ?: t.javaClass.simpleName
                Utils.log("bot: sticker describe crashed: $t")
            } finally {
                captionProgress = ""
                describing.set(false)
                if (describePending.getAndSet(false)) ensureDescribedAsync()
            }
        }.apply {
            isDaemon = true
            name = "bot-sticker-notes"
        }.start()
    }

    private data class CaptionJob(val key: String, val file: File?)

    private fun describeMissing() {
        ensureLoadedFromDisk()
        val stickerJobs = ArrayList<Pair<String, StickerStore.Sticker>>()
        val favJobs = ArrayList<Pair<String, Fav>>()
        synchronized(lock) {
            if (BotConfig.stickerEnabled.value) {
                all.forEach { s ->
                    val key = noteKey(s)
                    if (!notes.containsKey(key)) stickerJobs.add(key to s)
                }
            }
            if (BotConfig.favEmojiEnabled.value) {
                favs.forEach { f ->
                    val key = noteKey(f)
                    if (!notes.containsKey(key)) favJobs.add(key to f)
                }
            }
        }
        // 收藏表情优先概括：提示词里优先让模型用收藏表情，别让商城表情包把额度/时间占完
        val jobs = ArrayList<CaptionJob>()
        favJobs.forEach { (key, f) -> jobs.add(CaptionJob(key, runCatching { resolveFavFile(f) }.getOrNull())) }
        stickerJobs.forEach { (key, s) -> jobs.add(CaptionJob(key, stickerImageFile(s))) }
        val pending = jobs.filter { it.file != null && it.file.isFile }
        Utils.log("bot: sticker describe pending=${pending.size} (no image=${jobs.size - pending.size})")
        if (pending.isEmpty()) return

        var done = 0
        var fails = 0
        var idx = 0
        while (idx < pending.size) {
            if (fails >= 3) break
            val end = minOf(idx + 3, pending.size)
            val chunk = pending.subList(idx, end)
            captionProgress = "${done + 1}-${done + chunk.size}/${pending.size}"
            val urls = chunk.map { j -> j.file?.let { BotImage.dataUrl(it, 384, 75) } }
            if (urls.any { it == null }) {
                idx = end
                continue
            }
            var text: String? = null
            var lastErr: String = ""
            var attempt = 0
            while (attempt < 2 && text == null) {
                try {
                    text = LlmClient.chat(
                        listOf(
                            LlmClient.Turn("system", "你在帮一个聊天机器人整理表情包，只输出简洁的概括。"),
                            LlmClient.Turn("user", CAPTION_PROMPT, urls.filterNotNull()),
                        ),
                        temperatureOverride = 0.2,
                        maxTokensOverride = 3_000,
                    )
                } catch (e: LlmClient.LlmException) {
                    lastErr = e.message ?: "模型调用失败"
                    attempt++
                    if (attempt < 2) {
                        try {
                            Thread.sleep(1_500)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
            }
            if (text == null) {
                captionError = lastErr
                Utils.log("bot: sticker describe failed: $lastErr")
                fails++
                idx = end
                continue
            }
            captionError = ""
            val lines = parseCaptionLines(text)
            if (lines.size == chunk.size) {
                chunk.forEachIndexed { i, j -> setNote(j.key, lines[i]) }
                done += chunk.size
                fails = 0
            } else {
                // 批量条数对不上：逐张请求兜底
                chunk.forEach { j ->
                    val one = captionOne(j) ?: return@forEach
                    setNote(j.key, one)
                    done++
                    fails = 0
                }
            }
            idx = end
            try {
                Thread.sleep(500)
            } catch (_: InterruptedException) {
                break
            }
        }
        Utils.log("bot: sticker describe done=$done/${pending.size} error=$captionError")
    }

    private fun captionOne(j: CaptionJob): String? {
        val url = j.file?.let { BotImage.dataUrl(it, 384, 75) } ?: return null
        return try {
            val reply = LlmClient.chat(
                listOf(
                    LlmClient.Turn("system", "你在帮一个聊天机器人整理表情包，只输出简洁的概括。"),
                    LlmClient.Turn("user", "$CAPTION_PROMPT\n这次只有一张图，只输出一行。", listOf(url)),
                ),
                temperatureOverride = 0.2,
                maxTokensOverride = 1_500,
            )
            parseCaptionLines(reply).firstOrNull()
        } catch (e: LlmClient.LlmException) {
            captionError = e.message ?: "模型调用失败"
            null
        }
    }

    private fun parseCaptionLines(text: String): List<String> {
        val out = ArrayList<String>()
        text.replace("\r\n", "\n").split('\n').forEach { raw ->
            var line = raw.trim()
            if (line.isEmpty()) return@forEach
            line = line.replace(Regex("""^\s*(?:[-•*·]|\d{1,2}\s*[.、:：)）])\s*"""), "")
            line = line.replace(Regex("""^\s*[mfMF]\d{1,3}\s*[=:：]\s*"""), "")
            line = line.trim().trim('"', '“', '”', '「', '」')
            if (line.isNotEmpty()) out.add(sanitizeNote(line))
        }
        return out
    }

    private fun sanitizeNote(raw: String): String =
        raw.replace('\n', ' ').replace('\r', ' ')
            .replace('[', ' ').replace(']', ' ')
            .trim().trim('，', '。', '；', ',', '.', ';')
            .take(24)

    private fun setNote(key: String, raw: String) {
        val note = sanitizeNote(raw)
        if (note.isEmpty()) return
        notes[key] = note
        synchronized(noteIoLock) {
            runCatching {
                val obj = JSONObject()
                notes.forEach { (k, v) -> obj.put(k, v) }
                notesFile().writeText(obj.toString())
            }.onFailure { Utils.log("bot: sticker notes write failed: $it") }
        }
    }

    private fun notesFile(): File =
        File(Utils.application.filesDir, "qqmax_bot/sticker_notes.json").apply { parentFile?.mkdirs() }

    private fun readNotes(): Map<String, String> {
        val f = notesFile()
        if (!f.exists()) return emptyMap()
        val obj = JSONObject(f.readText())
        val out = HashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k).trim()
            if (v.isNotEmpty()) out[k] = v
        }
        return out
    }

    /** 商城表情的图片文件：优先静态 PNG，其次把打乱了头部的 GIF 还原成可解码文件。 */
    private fun stickerImageFile(s: StickerStore.Sticker): File? {
        StickerStore.aioPng(s)?.let { return it }
        val raw = StickerStore.rawFile(s) ?: return null
        return runCatching { descrambleGif(raw, s) }.getOrNull()
    }

    /**
     * 收到的商城表情消息：返回（含义, 可交给看图模型的本地图片引用）。
     * 如果库里正好有同一张表情就用它的概括；并把表情图片文件一并交给看图模型。
     */
    fun incomingSticker(m: com.tencent.qqnt.kernel.nativeinterface.MarketFaceElement): Pair<String, String?> {
        ensureLoadedFromDisk()
        val epId = m.emojiPackageId
        val eId = m.emojiId.orEmpty()
        val key = "m:$epId:$eId"
        val rawName = m.faceName.orEmpty().trim()
        val label = notes[key]?.takeIf { it.isNotBlank() } ?: rawName.ifEmpty { "表情包" }
        var file: File? = null
        m.staticFacePath?.takeIf { it.isNotBlank() }?.let { p ->
            val f = File(p)
            if (f.isFile && f.length() > 0) file = f
        }
        if (file == null) {
            val dyn = m.dynamicFacePath?.takeIf { it.isNotBlank() }?.let { File(it) }
            if (dyn != null && dyn.isFile && dyn.length() > 0) {
                val s = StickerStore.Sticker(epId, eId, rawName, 200, 200)
                file = runCatching { descrambleGif(dyn, s) }.getOrNull()
            }
        }
        if (file == null && epId != 0 && eId.isNotEmpty()) {
            val local = synchronized(lock) {
                all.firstOrNull { it.epId == epId && it.eId == eId }
            }
            if (local != null) file = stickerImageFile(local)
        }
        return label to file?.let { "path:" + it.path }
    }

    /**
     * 收到的商城表情里可用于「存表情」的本地文件引用（`path:`）：
     * 动态图优先（还原头部后可直接作为图片发出），其次静态图，再其次本机库里同款表情。
     */
    fun incomingStickerSaveRef(m: com.tencent.qqnt.kernel.nativeinterface.MarketFaceElement): String? {
        ensureLoadedFromDisk()
        val rawName = m.faceName.orEmpty().trim()
        val dyn = m.dynamicFacePath?.takeIf { it.isNotBlank() }?.let { File(it) }
        if (dyn != null && dyn.isFile && dyn.length() in 1..MAX_SAVE_BYTES) {
            val s = StickerStore.Sticker(m.emojiPackageId, m.emojiId.orEmpty(), rawName, 200, 200)
            runCatching { descrambleGif(dyn, s) }.getOrNull()?.let { return "path:" + it.path }
        }
        m.staticFacePath?.takeIf { it.isNotBlank() }?.let { p ->
            val f = File(p)
            if (f.isFile && f.length() in 1..MAX_SAVE_BYTES) return "path:" + p
        }
        val epId = m.emojiPackageId
        val eId = m.emojiId.orEmpty()
        if (epId != 0 && eId.isNotEmpty()) {
            val local = synchronized(lock) { all.firstOrNull { it.epId == epId && it.eId == eId } }
            if (local != null) stickerImageFile(local)?.let { return "path:" + it.path }
        }
        return null
    }

    /** 后台把一条图片/表情引用存进机器人的收藏表情库（去重、限量）。 */
    fun saveIncomingAsync(ref: String?, nameHint: String? = null, md5Hint: String? = null) {
        if (ref.isNullOrBlank()) return
        if (!BotConfig.favEmojiEnabled.value && !BotConfig.stickerEnabled.value) return
        Thread {
            runCatching { saveIncoming(ref, nameHint, md5Hint) }
                .onFailure { Utils.log("bot: save sticker failed: $it") }
        }.apply {
            isDaemon = true
            name = "bot-save-sticker"
        }.start()
    }

    private fun saveIncoming(ref: String, nameHint: String?, md5Hint: String?) {
        val file = BotImage.resolve(ref) ?: return
        if (!file.isFile) return
        val len = file.length()
        if (len !in 1..MAX_SAVE_BYTES) return
        val bytes = file.readBytes()
        val md5 = md5Hex(bytes)
        ensureLoadedFromDisk()
        synchronized(lock) {
            if (savedFavs.any { it.md5.equals(md5, true) }) return
            if (qqFavs.any { it.md5.isNotBlank() && it.md5.equals(md5, true) }) return
        }
        val ext = sniffBytesExt(bytes)
        val dir = File(Utils.application.filesDir, "qqmax_bot/saved_stickers").apply { mkdirs() }
        val out = File(dir, "$md5.$ext")
        if (!out.isFile || out.length() != len) out.writeBytes(bytes)
        val rawName = nameHint?.trim().orEmpty()
        val name = if (rawName.isNotEmpty() && rawName != "表情包" && rawName != "收藏表情") rawName else ""
        val fav = Fav(name, out.path, "", md5, false, 0, "")
        var added = false
        synchronized(lock) {
            if (!savedLoaded) {
                savedFavs = runCatching { readSavedCache() }.getOrDefault(emptyList())
                savedLoaded = true
            }
            if (savedFavs.any { it.md5.equals(md5, true) }) return
            val list = ArrayList(savedFavs)
            list.add(0, fav)
            while (list.size > MAX_SAVED) {
                val old = list.removeAt(list.size - 1)
                if (old.path.isNotBlank() && old.path != out.path) runCatching { File(old.path).delete() }
            }
            savedFavs = list
            rebuildFavs()
            writeSavedCacheLocked()
            added = true
        }
        if (added) {
            Utils.log("bot: saved sticker $md5 (${bytes.size}B) total=${savedCount()}")
            ensureDescribedAsync()
        }
    }

    fun savedCount(): Int = synchronized(lock) { savedFavs.size }

    private fun md5Hex(bytes: ByteArray): String {
        val d = MessageDigest.getInstance("MD5").digest(bytes)
        val sb = StringBuilder(d.size * 2)
        d.forEach { sb.append(String.format("%02x", it)) }
        return sb.toString()
    }

    private fun sniffBytesExt(b: ByteArray): String {
        if (b.size >= 4 && b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte()) return "gif"
        if (b.size >= 4 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte()) return "png"
        if (b.size >= 12 && String(b, 0, 4, Charsets.US_ASCII) == "RIFF" && String(b, 8, 4, Charsets.US_ASCII) == "WEBP") return "webp"
        return "jpg"
    }

    private fun savedCacheFile(): File =
        File(Utils.application.filesDir, "qqmax_bot/saved_stickers.json").apply { parentFile?.mkdirs() }

    private fun writeSavedCacheLocked() {
        runCatching {
            val arr = JSONArray()
            savedFavs.forEach { f ->
                arr.put(
                    JSONObject().apply {
                        put("name", f.name)
                        put("path", f.path)
                        put("md5", f.md5)
                    }
                )
            }
            savedCacheFile().writeText(arr.toString())
        }.onFailure { Utils.log("bot: saved sticker cache write failed: $it") }
    }

    private fun readSavedCache(): List<Fav> {
        val f = savedCacheFile()
        if (!f.exists()) return emptyList()
        val arr = JSONArray(f.readText())
        val out = ArrayList<Fav>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val path = o.optString("path")
            if (path.isBlank() || !File(path).isFile) continue
            out.add(Fav(o.optString("name"), path, "", o.optString("md5"), false, 0, ""))
        }
        return out
    }

    private fun descrambleGif(src: File, s: StickerStore.Sticker): File? {
        val bytes = src.readBytes()
        if (bytes.size < 13) return src
        fun isStdGif(b: ByteArray): Boolean =
            b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte() &&
                b[3] == '8'.code.toByte()
        if (!isStdGif(bytes)) {
            // 与 MarketFaceImage 相同的还原：前 13 字节奇数位异或 0x01
            for (i in 1..11 step 2) bytes[i] = (bytes[i].toInt() xor 1).toByte()
        }
        if (!isStdGif(bytes)) return src
        val dir = File(Utils.application.cacheDir, "qqmax_bot_stk").apply { mkdirs() }
        val out = File(dir, "${s.epId}_${s.eId}.gif")
        if (out.isFile && out.length() == bytes.size.toLong()) return out
        out.writeBytes(bytes)
        return out
    }

    private const val CAPTION_PROMPT =
        "下面按顺序给了几张 QQ 聊天表情图片。请用一句很短的中文概括每张图：画面里是什么、表达什么情绪或含义" +
            "（例如「猫猫瞪大眼睛一脸痴呆」「动漫女孩生气地喊哈」），每条不超过 18 字，方便聊天时按语境挑着发。" +
            "只输出每行一条，按顺序编号 1. 2. 3.，不要输出解释或其他内容。"

    private fun fetchFavs(): List<Fav> {
        val latch = CountDownLatch(1)
        var raw: List<CustomEmotionData> = emptyList()
        StickerStore.loadFav { list ->
            raw = list
            latch.countDown()
        }
        latch.await(20, TimeUnit.SECONDS)
        return raw.mapIndexedNotNull { idx, d -> runCatching { mapFav(d, idx + 1) }.getOrNull() }
    }

    private fun mapFav(d: CustomEmotionData, index: Int): Fav? {
        val path = listOf(d.emoPath, d.emoOriginalPath)
            .filterNotNull()
            .firstOrNull { it.isNotBlank() && File(it).isFile && File(it).length() > 0 }
            .orEmpty()
        val url = listOf(d.url, d.thumbPath)
            .filterNotNull()
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
        val eId = d.eId.orEmpty().trim()
        val epId = d.epId.orEmpty().trim().toIntOrNull() ?: 0
        val mark = d.isMarkFace && epId != 0 && eId.isNotEmpty()
        if (path.isEmpty() && url.isEmpty() && !mark) return null
        val rawName = listOf(d.desc, d.ocrWord, d.modifyWord)
            .filterNotNull()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()
        val name = rawName.ifEmpty { if (mark) "表情$index" else "收藏$index" }
        return Fav(name, path, url, d.md5.orEmpty(), mark, epId, eId)
    }

    private fun applyFavs(list: List<Fav>) {
        qqFavs = list
        savedLoaded = true
        rebuildFavs()
    }

    private fun applySaved(list: List<Fav>) {
        savedFavs = list
        savedLoaded = true
        rebuildFavs()
    }

    /** 合并 QQ 收藏与机器人保存的表情，重建名字索引。调用方需持有 [lock]。 */
    private fun rebuildFavs() {
        val merged = ArrayList<Fav>(qqFavs.size + savedFavs.size)
        val seen = HashSet<String>()
        qqFavs.forEach { if (seen.add(favIdentity(it))) merged.add(it) }
        savedFavs.forEach { if (seen.add(favIdentity(it))) merged.add(it) }
        favs = merged
        val map = HashMap<String, MutableList<Fav>>()
        merged.forEach { f ->
            val key = f.name.trim()
            if (key.isNotEmpty()) map.getOrPut(key) { ArrayList() }.add(f)
        }
        favByName = map
    }

    private fun favIdentity(f: Fav): String = when {
        f.md5.isNotBlank() -> "md5:" + f.md5.lowercase()
        f.markFace && f.eId.isNotBlank() -> "m:" + f.epId + ":" + f.eId
        f.path.isNotBlank() -> "p:" + f.path
        else -> "u:" + f.url
    }

    private fun fetchPacks(): List<StickerStore.Pack> {
        val latch = CountDownLatch(1)
        var result: List<StickerStore.Pack> = emptyList()
        StickerStore.loadPacks { list ->
            result = list
            latch.countDown()
        }
        latch.await(20, TimeUnit.SECONDS)
        return result
    }

    private fun fetchStickers(packs: List<StickerStore.Pack>): List<StickerStore.Sticker> {
        val latch = CountDownLatch(1)
        var result: List<StickerStore.Sticker> = emptyList()
        StickerStore.loadAllStickers(packs) { list ->
            result = list
            latch.countDown()
        }
        latch.await(40, TimeUnit.SECONDS)
        return result
    }

    private fun apply(list: List<StickerStore.Sticker>) {
        val clean = list.filter { it.name.isNotBlank() || it.eId.isNotBlank() }
        all = clean
        val map = HashMap<String, MutableList<StickerStore.Sticker>>()
        clean.forEach { s ->
            val key = s.name.trim()
            if (key.isNotEmpty()) map.getOrPut(key) { ArrayList() }.add(s)
        }
        byName = map
    }

    // ── cache ───────────────────────────────────────────────────────────────────

    private fun cacheFile(): File =
        File(Utils.application.filesDir, "qqmax_bot/stickers.json").apply { parentFile?.mkdirs() }

    private fun writeCache(list: List<StickerStore.Sticker>) {
        runCatching {
            val arr = JSONArray()
            list.forEach { s ->
                arr.put(
                    JSONObject().apply {
                        put("epId", s.epId)
                        put("eId", s.eId)
                        put("name", s.name)
                        put("w", s.w)
                        put("h", s.h)
                    }
                )
            }
            cacheFile().writeText(arr.toString())
        }.onFailure { Utils.log("bot: sticker cache write failed: $it") }
    }

    private fun readCache(): List<StickerStore.Sticker> {
        val f = cacheFile()
        if (!f.exists()) return emptyList()
        val arr = JSONArray(f.readText())
        val out = ArrayList<StickerStore.Sticker>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                StickerStore.Sticker(
                    epId = o.optInt("epId"),
                    eId = o.optString("eId"),
                    name = o.optString("name"),
                    w = o.optInt("w", 200),
                    h = o.optInt("h", 200),
                )
            )
        }
        return out
    }

    /** 按名字找一张收藏表情。 */
    fun findFav(name: String): Fav? = findFavByRef(name)

    /** 解析收藏表情引用：`f2`（清单编号）、概括文字或原始名字。 */
    fun findFavByRef(ref: String): Fav? {
        ensureLoadedFromDisk()
        val n = ref.trim()
        if (n.isEmpty()) return null
        synchronized(lock) {
            val id = Regex("""^[fF]\s*#?\s*(\d{1,3})$""").matchEntire(n)
            if (id != null) {
                val idx = (id.groupValues[1].toIntOrNull() ?: 0) - 1
                if (idx in favs.indices) return favs[idx]
            }
            if (n.length >= 2) {
                favs.firstOrNull { f ->
                    val note = notes[noteKey(f)]
                    note != null && (note == n || note.contains(n) || (note.length >= 2 && n.contains(note)))
                }?.let { return it }
            }
            favByName[n]?.firstOrNull()?.let { return it }
            favByName.entries.firstOrNull { n.contains(it.key) || it.key.contains(n) }?.value?.firstOrNull()
                ?.let { return it }
            return null
        }
    }

    fun randomFav(): Fav? {
        ensureLoadedFromDisk()
        synchronized(lock) {
            if (favs.isEmpty()) return null
            return favs[Random.nextInt(favs.size)]
        }
    }

    private fun favCacheFile(): File =
        File(Utils.application.filesDir, "qqmax_bot/fav_stickers.json").apply { parentFile?.mkdirs() }

    private fun writeFavCache(list: List<Fav>) {
        runCatching {
            val arr = JSONArray()
            list.forEach { f ->
                arr.put(
                    JSONObject().apply {
                        put("name", f.name)
                        put("path", f.path)
                        put("url", f.url)
                        put("md5", f.md5)
                        put("mark", f.markFace)
                        put("epId", f.epId)
                        put("eId", f.eId)
                    }
                )
            }
            favCacheFile().writeText(arr.toString())
        }.onFailure { Utils.log("bot: fav cache write failed: $it") }
    }

    private fun readFavCache(): List<Fav> {
        val f = favCacheFile()
        if (!f.exists()) return emptyList()
        val arr = JSONArray(f.readText())
        val out = ArrayList<Fav>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                Fav(
                    name = o.optString("name"),
                    path = o.optString("path"),
                    url = o.optString("url"),
                    md5 = o.optString("md5"),
                    markFace = o.optBoolean("mark", false),
                    epId = o.optInt("epId", 0),
                    eId = o.optString("eId"),
                )
            )
        }
        return out
    }

    // ── send ────────────────────────────────────────────────────────────────────

    /**
     * 发送一张收藏表情：商城类型先走商城表情接口，失败再退回本地图片文件；
     * 普通收藏/机器人保存的表情直接按图片文件发（QQ 会按原样显示 GIF/PNG/WebP）。
     */
    fun sendFavTo(
        chatType: Int,
        peerUid: String,
        fav: Fav,
        onResult: (Boolean, String) -> Unit,
    ) {
        if (fav.markFace && fav.epId != 0 && fav.eId.isNotEmpty()) {
            sendTo(chatType, peerUid, StickerStore.Sticker(fav.epId, fav.eId, fav.name, 200, 200)) { ok, msg ->
                if (ok) {
                    onResult(true, msg)
                } else {
                    Thread {
                        val file = runCatching { resolveFavFile(fav) }.getOrNull()
                        if (file != null) {
                            val r = sendImageFileBlocking(chatType, peerUid, file)
                            onResult(r.first, if (r.first) "" else "收藏表情发送失败：${r.second}")
                        } else {
                            onResult(false, msg)
                        }
                    }.apply {
                        isDaemon = true
                        name = "bot-fav-send"
                    }.start()
                }
            }
            return
        }
        Thread {
            val file = runCatching { resolveFavFile(fav) }.getOrNull()
            if (file == null) {
                onResult(false, "收藏表情文件不可用")
                return@Thread
            }
            val r = sendImageFileBlocking(chatType, peerUid, file)
            onResult(r.first, if (r.first) "" else "收藏表情发送失败：${r.second}")
        }.apply {
            isDaemon = true
            name = "bot-fav-send"
        }.start()
    }

    /** 把本地图片文件作为图片消息发给 [chatType]/[peerUid]，阻塞到内核回调或超时。 */
    private fun sendImageFileBlocking(chatType: Int, peerUid: String, file: File): Pair<Boolean, String> {
        if (!file.isFile || file.length() <= 0) return false to "图片文件不存在"
        val el = runCatching { com.tencent.watch.aio_impl.ext.MsgUtil().a(file.path, 0) }.getOrNull()
            ?: return false to "构造图片元素失败"
        val latch = CountDownLatch(1)
        var code = -1
        var err = ""
        KernelBridge.sendElements(chatType, peerUid, arrayListOf(el)) { c, m ->
            code = c
            err = m
            latch.countDown()
        }
        val done = runCatching { latch.await(30, TimeUnit.SECONDS) }.getOrDefault(false)
        return when {
            !done -> false to "发送超时"
            code == 0 -> true to ""
            else -> false to "发送失败($code)${if (err.isNotBlank()) "：${err.take(40)}" else ""}"
        }
    }

    private fun resolveFavFile(fav: Fav): File? {
        fav.path.takeIf { it.isNotBlank() }?.let { p ->
            val f = File(p)
            if (f.isFile && f.length() > 0) return f
        }
        val url = fav.url.trim()
        if (url.isEmpty()) return null
        val dir = File(Utils.application.cacheDir, "qqmax_bot_fav").apply { mkdirs() }
        val key = (fav.md5.ifBlank { url }).let { Integer.toHexString(it.hashCode()) }
        dir.listFiles()?.firstOrNull { it.name.startsWith("f_$key.") && !it.name.endsWith(".tmp") }?.let { return it }
        val tmp = File(dir, "f_$key.tmp")
        if (!tmp.isFile || tmp.length() == 0L) {
            val latch = CountDownLatch(1)
            var ok = false
            download(url, tmp) { success ->
                ok = success
                latch.countDown()
            }
            runCatching { latch.await(15, TimeUnit.SECONDS) }
            if (!ok || !tmp.isFile || tmp.length() == 0L) return null
        }
        val ext = sniffExt(tmp)
        val dest = File(dir, "f_$key.$ext")
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) {
            runCatching { tmp.copyTo(dest, overwrite = true); tmp.delete() }
        }
        return dest.takeIf { it.isFile && it.length() > 0 }
    }

    private fun sniffExt(f: File): String {
        val head = runCatching {
            val buf = ByteArray(12)
            f.inputStream().use { it.read(buf) }
            buf
        }.getOrNull() ?: return "jpg"
        return when {
            head.size >= 3 && head[0] == 'G'.code.toByte() && head[1] == 'I'.code.toByte() && head[2] == 'F'.code.toByte() -> "gif"
            head.size >= 4 && head[0] == 0x89.toByte() && head[1] == 'P'.code.toByte() -> "png"
            head.size >= 12 && String(head, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(head, 8, 4, Charsets.US_ASCII) == "WEBP" -> "webp"
            else -> "jpg"
        }
    }

    /**
     * 把一张商城表情发送到指定会话：优先走 QQ 原生链路（fetchMarketEmotionJsonFile →
     * EmosmUtils 构造 → createMarketFaceElement → sendMsg），任何一步失败就用本地缓存图片兜底，
     * 免得因为服务端取包失败就完全发不出去。
     */
    fun sendTo(
        chatType: Int,
        peerUid: String,
        sticker: StickerStore.Sticker,
        onResult: (Boolean, String) -> Unit,
    ) {
        sendMarketFaceTo(chatType, peerUid, sticker) { ok, msg ->
            if (ok) {
                onResult(true, msg)
            } else {
                Thread {
                    val file = runCatching { stickerImageFile(sticker) }.getOrNull()
                    if (file != null) {
                        val r = sendImageFileBlocking(chatType, peerUid, file)
                        onResult(r.first, if (r.first) "" else "表情包发送失败：${r.second}")
                    } else {
                        onResult(false, msg)
                    }
                }.apply {
                    isDaemon = true
                    name = "bot-sticker-fallback"
                }.start()
            }
        }
    }

    private fun sendMarketFaceTo(
        chatType: Int,
        peerUid: String,
        sticker: StickerStore.Sticker,
        onResult: (Boolean, String) -> Unit,
    ) {
        Thread {
            val done = AtomicBoolean(false)
            fun finish(ok: Boolean, msg: String) {
                if (done.compareAndSet(false, true)) onResult(ok, msg)
            }
            try {
                val ks = KernelServiceUtil.g()?.msgService
                val api = KernelServiceUtil.c()
                if (ks == null || api == null) {
                    finish(false, "内核未就绪")
                    return@Thread
                }
                ks.fetchMarketEmotionJsonFile(sticker.epId, object : IOperateCallback {
                    override fun onResult(code: Int, jsonPath: String?) {
                        if (code != 0 || jsonPath.isNullOrBlank()) {
                            finish(false, "取表情配置失败($code)")
                            return
                        }
                        Thread {
                            try {
                                val mfm = EmosmUtils.a.a(sticker.epId, sticker.eId, jsonPath)
                                if (mfm == null) {
                                    finish(false, "构造表情失败")
                                    return@Thread
                                }
                                EmosmUtils.a.b(
                                    api,
                                    sticker.epId,
                                    sticker.eId,
                                    { keys ->
                                        try {
                                            val key = keys?.values?.firstOrNull()
                                            if (key != null) mfm.h = key.toByteArray(Charsets.UTF_8)
                                            val element = QRoute.api(IMarketFaceApi::class.java)
                                                .createMarketFaceElement(mfm)
                                            val el = MsgElement().apply {
                                                elementType = ElementType.MFACE
                                                marketFaceElement = element
                                            }
                                            val contact = Contact(chatType, peerUid, "")
                                            MsgUtil.msgService.sendMsg(
                                                contact, 0L, arrayListOf(el),
                                                IOperateCallback { c, m ->
                                                    finish(c == 0, if (c == 0) "" else (m ?: "发送失败($c)"))
                                                }
                                            )
                                        } catch (t: Throwable) {
                                            finish(false, t.message ?: "发送异常")
                                        }
                                        kotlin.Unit
                                    },
                                    {
                                        finish(false, "取表情密钥失败")
                                        kotlin.Unit
                                    }
                                )
                            } catch (t: Throwable) {
                                finish(false, t.message ?: "发送异常")
                            }
                        }.apply {
                            isDaemon = true
                            name = "bot-sticker-send"
                        }.start()
                    }
                })
            } catch (t: Throwable) {
                finish(false, t.message ?: "发送异常")
            }
        }.apply {
            isDaemon = true
            name = "bot-sticker-send"
        }.start()
    }

}
