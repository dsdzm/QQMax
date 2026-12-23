package momoi.mod.qqpro.bot

import com.tencent.qqnt.kernel.nativeinterface.MsgElement
import com.tencent.qqnt.kernel.nativeinterface.MsgRecord
import com.tencent.qqnt.msg.api.impl.MsgUtilApiImpl
import momoi.mod.qqpro.enums.ChatType
import momoi.mod.qqpro.util.Utils
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * 手表本地 AI 机器人。
 *
 * ```
 * QQ 内核 ──onRecvMsg──▶ BotEngine ──写入会话上下文──▶ 模型（自己决定回不回/发几条/发表情）
 *                                                        │
 *                     ┌──────[已读]：不回 ────────────────┤
 *                     └────── 文字 / 系统表情 / 表情包 ◀──┘ ──▶ KernelBridge ──▶ QQ 内核
 * ```
 *
 * 三条主线：
 *  1. **AI 自己决定回不回**：群聊不再要求 @，每条消息都交给模型判断，它只输出 `[已读]` 就不发；
 *     私聊同样允许已读不回。回复可按行拆成多条气泡连发。
 *  2. **长期记忆**：每个会话的上下文持久化在本地；攒够门槛后由 [MemoryCompressor] 整理成
 *     一条条「事件」写进记忆文档（幂律衰减、提起加深、情绪固化），下次对话自动带上。
 *  3. **表情包**：模型可以在气泡里写 `[表情:微笑]` 发 QQ 系统表情，或 `[表情:包名]` /
 *     `[表情:随机]` 发表情包里已同步的商城表情。
 *
 * 模型调用都在单线程 worker 上串行执行；记忆整理在单独的 memoryWorker 上，互不阻塞。
 */
object BotEngine : KernelBridge.Sink {

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable).apply { isDaemon = true; name = "bot-ai" }
    }
    private val memoryWorker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable).apply { isDaemon = true; name = "bot-memory" }
    }
    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable).apply { isDaemon = true; name = "bot-scheduler" }
    }

    @Volatile
    private var running = false

    @Volatile
    private var lastIncoming: String = ""
    @Volatile
    private var lastReply: String = ""
    @Volatile
    private var lastError: String = ""
    @Volatile
    private var lastDecision: String = ""

    private val handled = AtomicInteger(0)
    private val readAway = AtomicInteger(0)

    private val attaching = AtomicBoolean(false)
    private val startedAt = AtomicLong(0L)
    private var healthFuture: ScheduledFuture<*>? = null
    private var pollFuture: ScheduledFuture<*>? = null
    /** 候选群（peerUid）：来自白名单、历史会话与群列表；轮询拉取最新消息兜底同步。 */
    private val groupPeers = ConcurrentHashMap<String, Boolean>()
    private val groupPolled = ConcurrentHashMap<String, Boolean>()
    private val pollCursor = AtomicInteger(0)
    private var proactiveFuture: ScheduledFuture<*>? = null
    @Volatile
    private var lastProactiveAt = 0L
    @Volatile
    private var lastSummaryDate = ""
    private val proactiveBusy = AtomicBoolean(false)
    private val summaryBusy = AtomicBoolean(false)

    private val SAVE_TAG = Regex("""[\[【［]\s*(?:存|保存|收藏)\s*表情\s*[\]】］]""")

    /** 最近见过的消息 id，防内核重复投递触发两次。 */
    private val seen = object : LinkedHashMap<Long, Long>(256, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Long>?): Boolean = size > 2000
    }

    /** 自己发出去的消息 id（旧版「回复我的消息」触发规则用）。 */
    private val sentIds = HashMap<String, ArrayDeque<Long>>()

    /** 已经给这会话排过决策的任务：连续多条消息只排一次，worker 执行时自然看到全部。 */
    private val pending = ConcurrentHashMap<String, Boolean>()

    // ── lifecycle ───────────────────────────────────────────────────────────────

    fun startIfEnabled() {
        if (BotConfig.enabled.value && BotConfig.autoStart.value) start()
    }

    fun start() {
        if (running) return
        running = true
        lastError = ""
        startedAt.set(System.currentTimeMillis())
        loadProactiveState()
        attachKernel()
        startTickers()
        refreshGroupCandidates()
        if (BotConfig.bridgeEnabled.value) runCatching { BotBridgeServer.start() }
        if (BotConfig.memesEnabled.value) BotMemes.warmUpAsync()
        if (BotConfig.stickerEnabled.value || BotConfig.favEmojiEnabled.value) {
            BotStickers.refreshAsync()
            BotStickers.ensureDescribedAsync()
        }
        Utils.log("bot: started (${BotConfig.describe()})")
    }

    fun stop() {
        if (!running) return
        running = false
        pending.clear()
        stopTickers()
        runCatching { BotBridgeServer.stop() }
        runCatching { KernelBridge.stopListening() }
        Utils.log("bot: stopped")
    }

    fun restart() {
        stop()
        start()
    }

    /** 网络回来了：确保内核仍挂载；HTTP 请求本身就是按次的，不需要重建。 */
    fun reconnect() {
        if (!running) return
        if (!KernelBridge.isHealthy()) {
            runCatching { KernelBridge.stopListening() }
            attachKernel()
        }
        Utils.log("bot: reconnected")
    }

    fun isRunning(): Boolean = running

    /** 清空全部长期记忆与会话上下文（设置页按钮）。 */
    fun clearAllMemory() {
        memoryWorker.execute {
            runCatching {
                BotMemoryStore.clearAll()
                BotSessionStore.clearAll()
            }.onFailure { Utils.log("bot: clear memory failed: $it") }
        }
    }

    private fun attachKernel() {
        if (!running) return
        if (!attaching.compareAndSet(false, true)) return
        Thread {
            try {
                var attempts = 0
                while (running && !KernelBridge.isHealthy() && attempts < 300) {
                    if (KernelBridge.ready()) {
                        runCatching { KernelBridge.stopListening() }
                        val ok = runCatching { KernelBridge.startListening(this) }
                            .onFailure { Utils.log("bot: kernel attach failed: $it") }
                            .isSuccess
                        if (ok && KernelBridge.isHealthy()) break
                    }
                    attempts++
                    try {
                        Thread.sleep(2_000)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                }
                if (attempts >= 300) Utils.log("bot: kernel never became ready; waiting for health tick")
            } finally {
                attaching.set(false)
            }
        }.apply {
            isDaemon = true
            name = "bot-attach"
        }.start()
    }

    // ── tickers (health / group sync) ──────────────────────────────────────────

    private fun startTickers() {
        stopTickers()
        // 监听器健康检查：内核重登 / session 变化 / 监听被回收时重新挂载。
        healthFuture = scheduler.scheduleWithFixedDelay({
            if (running) {
                runCatching {
                    if (!KernelBridge.isHealthy()) {
                        Utils.log("bot: kernel unhealthy, re-attaching")
                        attachKernel()
                    }
                }.onFailure { Utils.log("bot: health tick failed: $it") }
            }
        }, 15, 20, TimeUnit.SECONDS)
        // 群聊消息兜底同步：轮询本地库里最新消息，补上推送漏掉的群消息。
        pollFuture = scheduler.scheduleWithFixedDelay({
            if (running && BotConfig.groupEnabled.value) {
                runCatching { pollNextGroup() }.onFailure { Utils.log("bot: group poll failed: $it") }
            }
        }, 4, 2, TimeUnit.SECONDS)
        // 主动给主人发消息 + 每日动态总结：每 30 秒检查一次到点没有。
        proactiveFuture = scheduler.scheduleWithFixedDelay({
            if (running) runCatching { proactiveTick() }.onFailure { Utils.log("bot: proactive tick failed: $it") }
        }, 20, 30, TimeUnit.SECONDS)
    }

    private fun stopTickers() {
        runCatching { healthFuture?.cancel(false) }
        runCatching { pollFuture?.cancel(false) }
        runCatching { proactiveFuture?.cancel(false) }
        healthFuture = null
        pollFuture = null
        proactiveFuture = null
    }

    private fun refreshGroupCandidates() {
        BotConfig.ids(BotConfig.allowGroups.value).forEach { groupPeers[it.toString()] = true }
        BotSessionStore.knownGroupPeers().forEach { groupPeers[it] = true }
        if (!BotConfig.groupEnabled.value) return
        runCatching {
            BotContacts.loadGroups { list ->
                if (list.isNotEmpty()) {
                    list.forEach { groupPeers[it.code.toString()] = true }
                    Utils.log("bot: group candidates=${groupPeers.size}")
                }
            }
        }.onFailure { Utils.log("bot: refreshGroupCandidates failed: $it") }
    }

    private fun pollNextGroup() {
        if (!KernelBridge.isHealthy()) return
        val keys = groupPeers.keys.toList()
        if (keys.isEmpty()) return
        val idx = (pollCursor.getAndIncrement() and 0x7fffffff) % keys.size
        val peer = keys[idx]
        val first = groupPolled.putIfAbsent(peer, true) == null
        // 第一次轮询只把较新的消息当新消息，更早的历史消息只回填上下文、不触发回复。
        val cutoff = if (first) System.currentTimeMillis() - 20_000L else 0L
        KernelBridge.latestGroupMessages(peer, 12) { raw ->
            if (raw.isEmpty() || !running) return@latestGroupMessages
            val list = raw.sortedWith(compareBy({ it.msgTime }, { it.msgSeq }))
            list.forEach { r ->
                if (isSeen(r.msgId)) return@forEach
                val old = first && r.msgTime > 0 && r.msgTime < cutoff
                if (old) {
                    markSeen(r.msgId)
                    worker.execute {
                        if (running) runCatching { backfillGroup(r) }.onFailure { Utils.log("bot: backfill failed: $it") }
                    }
                } else {
                    onMessage(r, false)
                }
            }
        }
    }

    /** 把旧群消息写进上下文（已标记 handled），让模型有聊到一半的背景，但不会回复陈年旧消息。 */
    private fun backfillGroup(record: MsgRecord) {
        val msg = KernelBridge.parse(record)
        val selfUid = KernelBridge.selfUid()
        val selfUin = KernelBridge.selfUin()
        if ((selfUid.isNotEmpty() && msg.senderUid == selfUid) || (msg.senderUin != 0L && msg.senderUin == selfUin)) return
        val body = msg.text.trim().ifEmpty { if (msg.pics.isNotEmpty()) "[图片]" else return }
        val clipped = clip(body, BotConfig.maxInputChars.value.coerceIn(100, 20_000))
        val session = BotSessionStore.get(
            key = msg.key,
            isGroup = msg.isGroup,
            peerUid = msg.peerUid,
            peerUin = msg.peerUin,
            title = if (msg.isGroup) "群 ${msg.peerUin}" else msg.senderName,
        )
        if (BotSessionStore.hasMsgId(session, msg.msgId)) return
        val at = if (msg.msgTime > 0) msg.msgTime else System.currentTimeMillis()
        BotSessionStore.append(session, "user", turnTextFor(msg, clipped), at, msg.msgId, msg.senderUid, msg.pics)
        session.handledUpToId = maxOf(session.handledUpToId, BotSessionStore.lastId(session))
        BotSessionStore.save(session)
    }

    private fun isSeen(msgId: Long): Boolean = synchronized(seen) { seen.containsKey(msgId) }

    private fun markSeen(msgId: Long) {
        synchronized(seen) { seen[msgId] = System.currentTimeMillis() }
    }

    // ── kernel sink ─────────────────────────────────────────────────────────────

    override fun onMessage(record: MsgRecord, sentByUs: Boolean) {
        synchronized(seen) {
            if (seen.containsKey(record.msgId)) return
            seen[record.msgId] = System.currentTimeMillis()
        }
        val msg = runCatching { KernelBridge.parse(record) }.getOrNull() ?: return
        val selfUid = KernelBridge.selfUid()
        val isSelf = sentByUs || (selfUid.isNotEmpty() && msg.senderUid == selfUid) || msg.senderUin == KernelBridge.selfUin()
        if (isSelf) {
            if (msg.msgId != 0L) rememberSent(msg.key, msg.msgId)
            return
        }
        // 给 DSH 的消息流水总是记下（即使机器人过滤/开关关闭，DSH 仍可按需读取）
        runCatching { BotBridgeStore.record(msg) }
        if (!running || !BotConfig.enabled.value) return
        if (!BotConfig.allowed(msg.groupId, msg.senderUin)) return
        if (msg.isGroup) {
            if (!BotConfig.groupEnabled.value) return
            if (msg.peerUid.isNotBlank()) groupPeers[msg.peerUid] = true
        } else {
            if (!BotConfig.privateEnabled.value) return
        }
        // 别人发来的商城表情自动存进机器人的收藏表情库，之后概括完就能主动发出来。
        msg.stickerRef?.let { BotStickers.saveIncomingAsync(it, msg.stickerName) }

        val text = msg.text.trim()
        if (text.isEmpty() && msg.pics.isEmpty()) return
        val body = text.ifEmpty { "[图片]" }
        val clipped = clip(body, BotConfig.maxInputChars.value.coerceIn(100, 20_000))
        lastIncoming = "${msg.senderName}: ${clipped.take(40)}"

        val session = BotSessionStore.get(
            key = msg.key,
            isGroup = msg.isGroup,
            peerUid = msg.peerUid,
            peerUin = msg.peerUin,
            title = if (msg.isGroup) "群 ${msg.peerUin}" else msg.senderName,
        )
        val turnText = turnTextFor(msg, clipped)
        val at = if (msg.msgTime > 0) msg.msgTime else System.currentTimeMillis()
        BotSessionStore.append(session, "user", turnText, at, msg.msgId, msg.senderUid, msg.pics)

        // Legacy mode: group messages only trigger a reply when @ / prefix / reply-to-bot.
        if (msg.isGroup && !BotConfig.groupAutoDecide.value && !legacyTrigger(msg, clipped)) {
            return
        }

        val settle = if (msg.isGroup) BotConfig.groupSettleMs.value.coerceIn(0, 10_000).toLong() else 0L
        scheduleDecision(session, settle)
    }

    /** 给模型看的单条消息文本：带被回复消息摘要，群聊带发言人。 */
    private fun turnTextFor(msg: KernelBridge.Incoming, body: String): String {
        val sb = StringBuilder()
        if (msg.replyMsgId != 0L || msg.replyText.isNotEmpty()) {
            val preview = msg.replyText.replace('\n', ' ').trim().take(100)
            sb.append("（回复").append(if (preview.isEmpty()) "消息" else "「$preview」").append("）")
        }
        sb.append(body)
        return if (msg.isGroup) "${msg.senderName}: $sb" else sb.toString()
    }

    override fun onKicked() {
        lastError = "QQ 已掉线，等待重新登录"
        Utils.log("bot: kicked off line")
    }

    private fun legacyTrigger(msg: KernelBridge.Incoming, text: String): Boolean {
        if (!BotConfig.requireAt.value) return true
        if (msg.mentionedSelf) return true
        if (msg.replyMsgId != 0L && sentIds[msg.key]?.contains(msg.replyMsgId) == true) return true
        return BotConfig.prefixList().any { p -> text.startsWith(p, ignoreCase = true) }
    }

    private fun clip(text: String, max: Int): String =
        if (text.length <= max) text else text.substring(0, max) + "…"

    private fun rememberSent(key: String, id: Long) {
        val q = sentIds.getOrPut(key) { ArrayDeque() }
        q.addLast(id)
        while (q.size > 32) q.removeFirst()
    }

    // ── scheduling ──────────────────────────────────────────────────────────────

    /** 安排一次决策；同一会话已有排队则跳过（那次执行会看到所有新消息）。 */
    private fun scheduleDecision(session: BotSession, delayMs: Long) {
        val key = session.key
        if (pending.putIfAbsent(key, true) != null) return
        val delay = delayMs.coerceAtLeast(0L)
        try {
            scheduler.schedule({
                pending.remove(key)
                worker.execute {
                    if (running && BotConfig.enabled.value) decide(session)
                }
            }, delay, TimeUnit.MILLISECONDS)
        } catch (t: Throwable) {
            pending.remove(key)
            Utils.log("bot: schedule failed: $t")
        }
    }

    // ── one decision ────────────────────────────────────────────────────────────

    private fun decide(session: BotSession) {
        if (!running || !BotConfig.enabled.value) return
        if (!BotSessionStore.hasPendingUser(session)) return
        val decideStart = System.currentTimeMillis()

        val isGroup = session.isGroup
        val now = System.currentTimeMillis()

        // 群聊冷却：避免模型在群里连续刷屏，也省请求；到点再看新消息
        val cooldownMs = if (isGroup) BotConfig.replyCooldownSec.value.coerceIn(0, 120) * 1000L else 0L
        if (cooldownMs > 0 && session.lastReplyAt > 0 && now - session.lastReplyAt < cooldownMs) {
            scheduleDecision(session, cooldownMs - (now - session.lastReplyAt) + 200)
            return
        }

        val snapshotEndId = BotSessionStore.lastId(session)
        val handledBefore = session.handledUpToId
        val contextLimit = if (isGroup) {
            BotConfig.groupContextTurns.value.coerceIn(4, 100)
        } else {
            (BotConfig.historyTurns.value.coerceIn(0, 40) * 2).coerceAtLeast(2)
        }
        val history = BotSessionStore.snapshot(session, contextLimit)
        if (history.isEmpty()) return

        // 本次新收到的消息文本：用来给梗库做自动匹配、给收藏表情做相关排序
        val newText = history.asSequence()
            .filter { it.role == "user" && it.id > handledBefore }
            .joinToString(" ") { it.text }
            .take(800)
        val memeHint = if (BotConfig.memesEnabled.value && newText.isNotBlank()) {
            runCatching { BotMemes.hintsFor(newText) }.getOrDefault("")
        } else ""

        val messages = ArrayList<LlmClient.Turn>()
        messages += LlmClient.Turn("system", buildSystemPrompt(session, now, newText))
        var imageBudget = if (BotConfig.visionEnabled.value) 2 else 0
        var newHeaderInserted = false
        history.forEach { t ->
            val isNew = t.role == "user" && t.id > handledBefore
            if (isNew && !newHeaderInserted) {
                messages += LlmClient.Turn("user", NEW_MESSAGES_MARKER)
                newHeaderInserted = true
            }
            val role = if (t.role == "assistant") "assistant" else "user"
            val content = if (role == "user" && t.msgId != 0L) "[#${t.msgId}] ${t.text}" else t.text
            val images = ArrayList<String>()
            if (isNew && imageBudget > 0 && t.pics.isNotEmpty()) {
                for (ref in t.pics) {
                    if (imageBudget <= 0) break
                    val url = BotImage.dataUrl(ref)
                    if (url != null) {
                        images += url
                        imageBudget--
                    }
                }
            }
            messages += LlmClient.Turn(role, content, images)
        }
        // 最后一句话是给模型的「此刻提示」，不属于聊天记录，不写回会话
        messages += LlmClient.Turn("user", finalHint(session, now, memeHint))

        val promptMs = System.currentTimeMillis() - decideStart
        val promptChars = messages.sumOf { it.content.length }
        var llmStart = System.currentTimeMillis()
        var reply = try {
            LlmClient.chat(messages)
        } catch (e: LlmClient.LlmException) {
            lastError = e.message ?: "模型调用失败"
            Utils.log("bot: chat failed: ${e.message}")
            // 这批消息已经交给过模型（哪怕失败了），标记为已处理，避免下次新消息到来时
            // 把旧消息（尤其是旧消息里的关键词/@）当成新消息反复触发回复。
            abandonPending(session, snapshotEndId)
            return
        } catch (t: Throwable) {
            lastError = "模型调用异常：${t.message ?: t.javaClass.simpleName}"
            Utils.log("bot: chat crashed: $t")
            abandonPending(session, snapshotEndId)
            return
        }

        var llmMs = System.currentTimeMillis() - llmStart

        // 工具循环：模型写 [工具:web_search ...] / [查梗:...] 时先取结果，再让它基于结果回复。
        // 同一个调用只执行一次，模型重复输出同样标记时直接停止循环，避免白白多等几轮。
        val seenCalls = HashSet<String>()
        var toolRound = 0
        while (toolRound < 3 && running && BotConfig.enabled.value) {
            val calls = BotReply.extractToolCalls(reply).filter { call ->
                seenCalls.add(call.name.lowercase() + "|" + call.arg.trim().lowercase())
            }
            if (calls.isEmpty()) break
            val results = StringBuilder()
            calls.take(3).forEach { call ->
                val res = runToolCall(call.name, call.arg)
                results.append("\n[").append(call.name).append("] ").append(res.take(2500)).append("\n")
            }
            messages += LlmClient.Turn("assistant", reply)
            messages += LlmClient.Turn(
                "user",
                "【工具结果】" + results + "\n请根据以上结果正常回复对方；不要再输出工具标记（除非确实还需要再查一项）。",
            )
            llmStart = System.currentTimeMillis()
            reply = try {
                LlmClient.chat(messages)
            } catch (e: LlmClient.LlmException) {
                lastError = e.message ?: "模型调用失败"
                Utils.log("bot: chat(tool) failed: ${e.message}")
                abandonPending(session, snapshotEndId)
                return
            } catch (t: Throwable) {
                lastError = "模型调用异常：${t.message ?: t.javaClass.simpleName}"
                Utils.log("bot: chat(tool) crashed: $t")
                abandonPending(session, snapshotEndId)
                return
            }
            llmMs += System.currentTimeMillis() - llmStart
            toolRound++
        }
        val prepareMs = promptMs
        val restMs = (System.currentTimeMillis() - decideStart - prepareMs - llmMs).coerceAtLeast(0L)
        Utils.log(
            "bot: timing prompt=${prepareMs}ms llm=${llmMs}ms other=${restMs}ms " +
                "chars=$promptChars turns=${history.size} hints=${memeHint.length} toolRounds=$toolRound"
        )

        // [存表情]：把最近消息里的图片/表情存进收藏库，标记本身不发给对方
        var body = BotReply.stripToolCalls(reply)
        if (SAVE_TAG.containsMatchIn(body)) {
            val refs = BotSessionStore.recentPics(session, 6)
            refs.take(3).forEach { BotStickers.saveIncomingAsync(it) }
            body = SAVE_TAG.replace(body, "").trim()
            if (body.isEmpty()) body = if (refs.isEmpty()) "没找到可以存的表情" else "存好了"
            lastDecision = if (refs.isEmpty()) "没有可存的表情" else "已存表情"
        }

        // [改人设:...]：AI 自己修改自己的人设，保存到系统提示词（标记不发给对方）
        val personaUpdate = BotReply.extractPersonaUpdate(body)
        if (personaUpdate.persona.isNotEmpty()) {
            val oldPersona = BotConfig.systemPrompt.value.trim()
            if (personaUpdate.persona != oldPersona) {
                BotConfig.systemPrompt.value = personaUpdate.persona
                Utils.log("bot: persona updated by AI: ${personaUpdate.persona.take(80)}")
            }
            lastDecision = "已更新人设"
            body = personaUpdate.rest
            if (body.isBlank() || BotReply.isSilent(body)) {
                // 只改了人设、不需要发消息：按已读处理
                lastError = ""
                readAway.incrementAndGet()
                session.lastDecisionAt = System.currentTimeMillis()
                session.handledUpToId = maxOf(session.handledUpToId, snapshotEndId)
                BotSessionStore.save(session)
                scheduleMemory(session)
                return
            }
        }

        // 模型决定不回
        if (BotReply.isSilent(body)) {
            lastDecision = "已读不回"
            lastError = ""
            readAway.incrementAndGet()
            session.lastDecisionAt = System.currentTimeMillis()
            session.handledUpToId = maxOf(session.handledUpToId, snapshotEndId)
            BotSessionStore.save(session)
            scheduleMemory(session)
            return
        }

        val maxReply = BotConfig.maxReplyChars.value.coerceIn(50, 5_000)
        val bubbles = BotReply.parse(body, BotConfig.maxBubbles.value, maxReply)
        if (bubbles.isEmpty()) {
            lastDecision = "已读不回"
            lastError = ""
            readAway.incrementAndGet()
            session.lastDecisionAt = System.currentTimeMillis()
            session.handledUpToId = maxOf(session.handledUpToId, snapshotEndId)
            BotSessionStore.save(session)
            scheduleMemory(session)
            return
        }

        var sentAny = false
        var fail = ""
        for ((i, bubble) in bubbles.withIndex()) {
            if (i > 0) {
                // 连发气泡之间留一点停顿，像真人一条条按出来
                try {
                    Thread.sleep(320L + Random.nextLong(480L))
                } catch (_: InterruptedException) {
                    break
                }
            }
            if (!running || !BotConfig.enabled.value) break
            val ok = sendBubble(session, bubble)
            if (ok) {
                sentAny = true
            } else {
                fail = "发送失败"
                break
            }
        }

        if (!sentAny) {
            lastError = fail.ifBlank { "发送失败" }
            return
        }

        val outText = BotReply.historyText(bubbles)
        BotSessionStore.append(session, "assistant", outText, System.currentTimeMillis())
        session.lastReplyAt = System.currentTimeMillis()
        session.lastDecisionAt = System.currentTimeMillis()
        session.handledUpToId = maxOf(session.handledUpToId, snapshotEndId)
        BotSessionStore.save(session)
        handled.incrementAndGet()
        lastReply = outText.replace('\n', ' ').take(60)
        lastDecision = ""
        lastError = ""
        scheduleMemory(session)
    }

    /** 执行模型要求的工具调用：梗库在本地查，其余转发给 DSH 的本机工具服务。 */
    private fun runToolCall(name: String, arg: String): String {
        val n = name.lowercase()
        if (n == "meme_search" || n == "meme" || n == "chageng") {
            if (!BotConfig.memesEnabled.value) return "梗库未启用"
            if (!BotMemes.isAvailable()) return "梗库插件未导入"
            val q = arg.trim()
            if (q == "随机" || q == "随便" || q == "来一个" || q.equals("random", true)) {
                return BotMemes.randomSnippet(280) ?: "梗库为空"
            }
            return BotMemes.search(arg, 4)
        }
        if (!BotConfig.toolsEnabled.value) return "外部工具未启用"
        return DshBridge.callTool(name, arg)
    }

    // ── proactive messages / daily summary ────────────────────────────────────

    private fun proactiveStateFile(): File =
        File(Utils.application.filesDir, "qqmax_bot/proactive_state.json").apply { parentFile?.mkdirs() }

    private fun loadProactiveState() {
        runCatching {
            val f = proactiveStateFile()
            if (!f.isFile) return@runCatching
            val o = JSONObject(f.readText())
            lastProactiveAt = o.optLong("lastProactiveAt", 0L)
            lastSummaryDate = o.optString("lastSummaryDate", "")
        }.onFailure { Utils.log("bot: proactive state load failed: $it") }
    }

    private fun saveProactiveState() {
        runCatching {
            JSONObject().apply {
                put("lastProactiveAt", lastProactiveAt)
                put("lastSummaryDate", lastSummaryDate)
            }.toString().let { proactiveStateFile().writeText(it) }
        }.onFailure { Utils.log("bot: proactive state save failed: $it") }
    }

    private fun ownerSession(ownerUin: Long): BotSession? {
        if (ownerUin <= 0L) return null
        var uid = KernelBridge.uidOf(ownerUin)
        if (uid.isBlank()) uid = BotSessionStore.peerUidFor(false, ownerUin).orEmpty()
        if (uid.isBlank()) return null
        return BotSessionStore.get(
            key = "p:$uid",
            isGroup = false,
            peerUid = uid,
            peerUin = ownerUin,
            title = "主人",
        )
    }

    private fun proactiveTick() {
        if (!running || !BotConfig.enabled.value) return
        val owner = BotConfig.ownerUin.value.trim().toLongOrNull() ?: return
        if (owner <= 0L) return
        val now = System.currentTimeMillis()
        val cal = Calendar.getInstance().apply { timeInMillis = now }
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date(now))

        if (BotConfig.dailySummaryEnabled.value) {
            val targetHour = BotConfig.dailySummaryHour.value.coerceIn(0, 23)
            if (hour >= targetHour && lastSummaryDate != today && summaryBusy.compareAndSet(false, true)) {
                worker.execute {
                    try {
                        if (running && BotConfig.enabled.value) {
                            sendDailySummary(owner, now)
                        } else {
                            return@execute
                        }
                    } catch (t: Throwable) {
                        Utils.log("bot: daily summary failed: $t")
                    } finally {
                        lastSummaryDate = today
                        saveProactiveState()
                        summaryBusy.set(false)
                    }
                }
                return
            }
        }

        if (!BotConfig.proactiveEnabled.value) return
        val intervalMs = BotConfig.proactiveIntervalMin.value.coerceIn(30, 1440) * 60_000L
        val last = if (lastProactiveAt == 0L) startedAt.get() else lastProactiveAt
        if (hour !in 7..23 || now - last < intervalMs) return
        if (!proactiveBusy.compareAndSet(false, true)) return
        worker.execute {
            try {
                if (running && BotConfig.enabled.value) sendProactive(owner, now)
            } catch (t: Throwable) {
                Utils.log("bot: proactive failed: $t")
            } finally {
                lastProactiveAt = System.currentTimeMillis()
                saveProactiveState()
                proactiveBusy.set(false)
            }
        }
    }

    private fun startOfToday(now: Long): Long {
        val cal = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return cal.timeInMillis
    }

    private fun sendDailySummary(ownerUin: Long, now: Long) {
        val session = ownerSession(ownerUin) ?: run {
            lastError = "每日总结失败：解析不到主人($ownerUin)的账号"
            return
        }
        val digest = BotSessionStore.dailyDigest(startOfToday(now), now, 5_000)
        val sys = "你是一个帮主人整理今天聊天动态的 QQ 助手。请根据聊天记录写一份简短的今日动态总结：" +
            "列出今天聊过的主要话题、群里的趣事、需要记住的事或情绪要点，180~350 字，" +
            "用自然口语分行写，不要 Markdown 标题、星号、编号列表。"
        val userMsg = if (digest.isBlank()) {
            "今天没有任何聊天记录。写一句简短温和的今日总结，告诉主人今天很安静。"
        } else {
            "今天的聊天记录：\n$digest"
        }
        val reply = try {
            LlmClient.chat(listOf(LlmClient.Turn("system", sys), LlmClient.Turn("user", userMsg)))
        } catch (t: Throwable) {
            Utils.log("bot: summary model failed: $t")
            // 模型失败时退回本地摘要，至少把今天的事发给主人
            if (digest.isBlank()) return
            "今天聊到的内容：\n" + digest.lines().take(8).joinToString("\n") { it.take(70) }
        }
        val body = "【今日动态总结】\n" + BotReply.stripToolCalls(BotReply.stripThinking(reply)).trim()
        if (body.length <= 8) return
        val ok = sendOutBubbles(session, body, maxBubbles = 4, maxChars = 2500)
        if (!ok) lastError = "每日总结发送失败"
    }

    private fun sendProactive(ownerUin: Long, now: Long) {
        val session = ownerSession(ownerUin) ?: run {
            lastError = "主动消息失败：解析不到主人($ownerUin)的账号"
            return
        }
        // 刚聊过就别插话，下一次间隔再说
        if (session.lastReplyAt > 0 && now - session.lastReplyAt < 10 * 60_000L) return

        val messages = ArrayList<LlmClient.Turn>()
        messages += LlmClient.Turn("system", buildSystemPrompt(session, now))
        val history = BotSessionStore.snapshot(session, 10)
        history.forEach { t ->
            val role = if (t.role == "assistant") "assistant" else "user"
            val content = if (role == "user" && t.msgId != 0L) "[#${t.msgId}] ${t.text}" else t.text
            messages += LlmClient.Turn(role, content)
        }
        val hint = buildString {
            append("（系统提示，主人看不到这条）现在是 ${timeText(now)}。你想主动给主人发一条 QQ 消息：")
            append("可以关心主人现在在做什么、分享你刚想到的一件事或刚刷到的梗，或接上次的话题。")
            append("自然、口语、1~3 句，不要发「在吗」这种空话；可以配 [表情:随机] 或合适的收藏表情。直接输出要发的内容。")
            if (BotConfig.memesEnabled.value && BotMemes.isAvailable()) {
                val sample = runCatching { BotMemes.randomSnippet(100) }.getOrNull()
                if (!sample.isNullOrBlank()) {
                    append("\n如果想用梗，可以参考梗库里的这条（合适才用，不要生搬硬套）：").append(sample)
                }
            }
        }
        messages += LlmClient.Turn("user", hint)

        val reply = try {
            LlmClient.chat(messages)
        } catch (t: Throwable) {
            lastError = "主动消息模型失败：${t.message ?: t.javaClass.simpleName}"
            Utils.log("bot: proactive chat failed: $t")
            return
        }
        var body = BotReply.stripToolCalls(BotReply.stripThinking(reply)).trim()
        val proactivePersona = BotReply.extractPersonaUpdate(body)
        if (proactivePersona.persona.isNotEmpty()) {
            if (proactivePersona.persona != BotConfig.systemPrompt.value.trim()) {
                BotConfig.systemPrompt.value = proactivePersona.persona
                Utils.log("bot: persona updated by AI (proactive): ${proactivePersona.persona.take(80)}")
            }
            body = proactivePersona.rest
        }
        if (body.isEmpty() || BotReply.isSilent(body)) return
        if (!sendOutBubbles(session, body, maxBubbles = 3, maxChars = 1500)) {
            lastError = "主动消息发送失败"
        } else {
            lastDecision = "主动给主人发了消息"
        }
    }

    private fun sendOutBubbles(
        session: BotSession,
        body: String,
        maxBubbles: Int,
        maxChars: Int,
    ): Boolean {
        val bubbles = BotReply.parse(body, maxBubbles, maxChars)
        if (bubbles.isEmpty()) return false
        var sentAny = false
        for ((i, bubble) in bubbles.withIndex()) {
            if (i > 0) sleepQuietly(320L + Random.nextLong(480L))
            if (!running || !BotConfig.enabled.value) break
            if (sendBubble(session, bubble)) sentAny = true else break
        }
        if (sentAny) {
            val outText = BotReply.historyText(bubbles)
            BotSessionStore.append(session, "assistant", outText, System.currentTimeMillis())
            session.lastReplyAt = System.currentTimeMillis()
            session.lastDecisionAt = System.currentTimeMillis()
            BotSessionStore.save(session)
            val out0 = outText.replace('\n', ' ').take(60)
            lastReply = out0
        }
        return sentAny
    }

    private fun abandonPending(session: BotSession, upToId: Long) {
        session.handledUpToId = maxOf(session.handledUpToId, upToId)
        session.lastDecisionAt = System.currentTimeMillis()
        BotSessionStore.save(session)
    }

    // ── prompt ──────────────────────────────────────────────────────────────────

    private fun buildSystemPrompt(session: BotSession, now: Long, focusText: String = ""): String = buildString {
        val persona = BotConfig.systemPrompt.value.trim()
        if (persona.isNotEmpty()) append(persona).append("\n\n")
        append(PERSONA_RULES).append("\n\n")

        append(CHAT_RULES).append("\n\n")
        append(if (session.isGroup) GROUP_RULES else PRIVATE_RULES).append("\n\n")
        append(INTERACTION_RULES).append("\n\n")
        if (BotConfig.visionEnabled.value) {
            append("【图片】对方发来的图片如果随消息一起给你看，直接结合图片内容回应即可；看不到时不要假装看到了。\n\n")
        }

        val emoji = emojiRules(focusText)
        if (emoji.isNotEmpty()) append(emoji).append("\n\n")

        val tools = toolRules()
        if (tools.isNotEmpty()) append(tools).append("\n\n")

        if (BotConfig.memoryEnabled.value) {
            val entries = BotMemoryStore.entries(session.key)
            val rendered = MemoryRender.render(entries, now, BotConfig.memoryMaxInject.value.coerceIn(0, 50))
            if (rendered.isNotBlank()) {
                append("【你记得的事】（自然地在聊天里用，不要背给对方听，也不要说“我记得”）\n")
                append(rendered).append("\n\n")
            }
        }

        append("【现在】").append(timeText(now))
        if (session.isGroup) {
            append("，你在群聊「").append(session.title.ifBlank { session.peerUin.toString() }).append("」里")
        } else if (session.title.isNotBlank()) {
            append("，正在和「").append(session.title).append("」私聊")
        }
        append("。\n")
    }

    private fun emojiRules(focusText: String = ""): String = buildString {
        val allowEmoji = BotConfig.emojiEnabled.value
        val allowSticker = BotConfig.stickerEnabled.value
        val allowFav = BotConfig.favEmojiEnabled.value
        if (!allowEmoji && !allowSticker && !allowFav) return ""
        append("【表情】\n")
        append("表情是聊天的一部分，必须主动用：气氛合适、想表达情绪/开玩笑/回应表情/损人/装傻时，就在回复里加一个标记，不用等对方要求；也可以单独发一行 [表情:编号]。每次回复尽量带至少一个表情或表情包，别只发纯文字。\n")
        append("写法：[表情:f3] 收藏表情（按编号）、[表情:m2] 商城表情包（按编号）、[表情:微笑] QQ 系统小黄脸、[表情:随机] 随机发一张、[发表情] 也可以；直接写 Unicode 表情（😂👍😭）会自动变成系统表情。\n")
        if (allowFav) {
            val favCount = BotStickers.favCount()
            if (favCount > 0) {
                append("【你的收藏表情】共 ${favCount} 个——这些是你的个人收藏，最像真人聊天，优先用它们！按下面的编号挑和当前语境最贴切的一个写 [表情:f编号]（如 [表情:f2]），相关或贴切的排在最前面：\n")
                append(BotStickers.favCatalogFor(focusText, 900, 36)).append("\n")
            } else {
                BotStickers.ensureFavsLoadedAsync()
                append("【你的收藏表情】暂时还没加载到（可稍后在设置里点刷新表情）；先别写 f 编号，用系统表情或 [表情:随机]。\n")
            }
        }
        if (allowEmoji) {
            append("【QQ 系统表情】可用：").append(BotStickers.promptFaceNames()).append("（用来辅助语气/标点，别从头到尾只会用小黄脸）。\n")
        }
        if (allowSticker) {
            val sc = BotStickers.stickerCatalog(700, 28)
            if (sc.isNotEmpty()) {
                append("【商城表情包】可用（偶尔用）：").append(sc).append("\n")
                append("也可以写 [表情:随机] 随机发一张表情或表情包。\n")
            } else {
                append("也可以写 [表情:随机] 随机发一张表情或表情包。\n")
            }
        }
        append("别人发来的表情包会自动存进你的收藏表情库，等概括出现后也能用 [表情:f编号] 发出来；对方让你「存表情」时，在回复里写 [存表情]，系统会保存最近聊天里的图片/表情且不会把这个标记发出去。\n")
    }

    private fun toolRules(): String = buildString {
        val memes = BotConfig.memesEnabled.value && BotMemes.isAvailable()
        val tools = BotConfig.toolsEnabled.value
        if (!memes && !tools) return ""
        if (memes) {
            append("【梗库与玩梗】\n")
            append("你的梗库已导入 ${BotMemes.count()} 条网络梗/流行语。聊天要像经常上网冲浪的人：语境合适就自然接梗、用梗、顺着对方的梗回一句（大概每两三条回复可以自然地用一次），但别每句都硬塞、别解释梗、别背百科。\n")
            append("系统会在消息末尾附上跟当前消息相关的梗（【梗库参考】），有合适的就自然用上，不用再查；只有确实想知道某个梗/网络词的准确含义、且参考里没给出来时才单独写 [查梗:关键词]；想随口抛个梗/找灵感时可以写 [查梗:随机]。\n")
            append("例如：对方说「绷不住了」，你可以回「这下真绷不住了」而不是解释词语；对方问「XX 是什么梗」，参考里没有才查梗，再用自己的话简短回答或吐槽。\n")
            append("注意：查梗/查工具都会多等一轮回复，非必要不要调用；能直接接话就直接回复。\n")
        }
        if (tools) {
            if (memes) append("\n")
            append("【外部工具】\n")
            append("需要实时信息、联网搜索、刷 B 站看视频/评论/动态时，单独输出一行 [工具:名称 参数]，系统会调用 DSH 并把结果交给你，拿到结果后你再正常回复；这行标记不会发给对方。可用工具：\n")
            append("- [工具:web_search 关键词] 联网搜索（也可简写 [搜索:关键词]）\n")
            append("- [工具:bili_search 关键词] 搜 B 站视频；[工具:bili_video BV号] 看视频信息；[工具:bili_subtitle BV号] 取字幕正文；[工具:bili_comments BV号] 看评论；[工具:bili_inbox] 看消息（也可简写 [B站:关键词]）\n")
            append("- [工具:http_fetch URL] 抓网页正文\n")
            append("只在确实需要实时信息/联网查询时才调用；能直接回答就别调用，每次调用都会多等一轮。\n")
            append("如果调用失败或 DSH 没连上，就如实说查不到，别编造结果。\n")
        }
    }

    private fun finalHint(session: BotSession, now: Long, memeHint: String = ""): String {
        val clock = hourMinute(now)
        val base = if (session.isGroup) {
            "（系统提示，群里的人看不到这条消息）现在是 $clock。只看上面【本次新收到的消息】决定要不要在这个群里说话：" +
                "新消息跟你有关或接得上才接；上面的旧聊天记录只是背景，旧消息里出现过你的名字、@ 或关键词不代表现在在叫你，不要因此回复。" +
                "想接话就直接按格式发；不想接就只输出 [已读]，不要解释。"
        } else {
            "（系统提示，对方看不到这条消息）现在是 $clock。请回复上面【本次新收到的消息】；" +
                "不想回或没什么可说的，就只输出 [已读]，不要解释。"
        }
        if (memeHint.isBlank()) return base
        return base + "\n【梗库参考】这些梗可能和当前消息有关（来自你的梗库）：\n" + memeHint +
            "\n如果和语境契合就自然接梗/用梗，不契合就忽略，不要生硬地提梗或背释义。"
    }

    private fun timeText(now: Long): String {
        val cal = Calendar.getInstance().apply { timeInMillis = now }
        val date = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(now))
        val part = when (cal.get(Calendar.HOUR_OF_DAY)) {
            in 5..8 -> "清早"
            in 9..10 -> "上午"
            in 11..12 -> "中午"
            in 13..16 -> "下午"
            in 17..18 -> "傍晚"
            in 19..21 -> "晚上"
            else -> "夜里"
        }
        return "$date（$part）"
    }

    private fun hourMinute(now: Long): String =
        runCatching {
            val cal = Calendar.getInstance().apply { timeInMillis = now }
            "%02d:%02d".format(cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
        }.getOrDefault("")

    // ── sending ─────────────────────────────────────────────────────────────────

    private fun sendBubble(session: BotSession, bubble: Bubble): Boolean {
        val chatType = if (session.isGroup) ChatType.GROUP else ChatType.PRIVATE
        val textParts = ArrayList<OutPart>()
        val media = ArrayList<OutPart>()
        bubble.parts.forEach {
            if (it is OutPart.Sticker || it is OutPart.Fav) media.add(it) else textParts.add(it)
        }
        // 校验引用目标确实在当前会话里，避免模型幻觉出编号导致整条引用异常。
        val replyTurn = if (bubble.replyTo != 0L) BotSessionStore.findTurn(session, bubble.replyTo) else null
        val replyTo = replyTurn?.msgId ?: 0L
        val replySenderUid = replyTurn?.senderUid.orEmpty()
        val replySourceText = replyTurn?.text.orEmpty()
        if (textParts.isNotEmpty()) {
            if (!sendTextAndFaces(chatType, session, textParts, replyTo, replySenderUid, replySourceText)) return false
            if (media.isNotEmpty()) sleepQuietly(300L)
        }
        media.forEachIndexed { idx, m ->
            if (idx > 0) sleepQuietly(350L)
            val ok = when (m) {
                is OutPart.Sticker -> sendSticker(chatType, session.peerUid, m)
                is OutPart.Fav -> sendFav(chatType, session.peerUid, m)
                else -> true
            }
            if (!ok) return false
        }
        return true
    }

    /**
     * 一条消息里混合文字、系统表情、@ 与引用回复。长文本按 [TEXT_CHUNK] 字分片，逐片发出——
     * QQ 单条消息有长度上限，不切片会被内核拒绝或截断；引用只挂在第一片上。
     */
    private fun sendTextAndFaces(
        chatType: Int,
        session: BotSession,
        parts: List<OutPart>,
        replyTo: Long = 0L,
        replySenderUid: String = "",
        replySourceText: String = "",
    ): Boolean {
        val chunks = chunkParts(parts)
        if (chunks.isEmpty()) return true
        for ((i, chunk) in chunks.withIndex()) {
            if (i > 0) sleepQuietly(250L)
            if (!sendPartsOnce(
                    chatType, session, chunk,
                    if (i == 0) replyTo else 0L,
                    replySenderUid,
                    if (i == 0) replySourceText else "",
                )
            ) return false
        }
        return true
    }

    /** 把文字按 [TEXT_CHUNK] 切段，系统表情/@ 按原顺序保留在所在的段里。 */
    private fun chunkParts(parts: List<OutPart>): List<List<OutPart>> {
        val chunks = ArrayList<List<OutPart>>()
        var cur = ArrayList<OutPart>()
        var len = 0
        fun flush() {
            if (cur.isNotEmpty()) {
                chunks.add(cur)
                cur = ArrayList()
                len = 0
            }
        }
        parts.forEach { p ->
            when (p) {
                is OutPart.Text -> {
                    var text = p.text
                    while (text.isNotEmpty()) {
                        val room = TEXT_CHUNK - len
                        if (room <= 0) {
                            flush()
                            continue
                        }
                        if (text.length <= room) {
                            cur.add(OutPart.Text(text))
                            len += text.length
                            text = ""
                        } else {
                            var cut = room
                            // 尽量在换行或句末断开，不把一个句子拦腰截断
                            val window = text.substring(0, room)
                            for (mark in charArrayOf('\n', '。', '！', '？', '!', '?', '；', ';')) {
                                val idx = window.lastIndexOf(mark)
                                if (idx >= room / 2) {
                                    cut = idx + 1
                                    break
                                }
                            }
                            cur.add(OutPart.Text(text.substring(0, cut)))
                            len += cut
                            text = text.substring(cut)
                            flush()
                        }
                    }
                }
                else -> {
                    cur.add(p)
                    len += 8
                }
            }
        }
        flush()
        return chunks
    }

    /** 把一个分片内的文字/系统表情/@/引用拼成同一个 MsgElements 一次发出。 */
    private fun sendPartsOnce(
        chatType: Int,
        session: BotSession,
        parts: List<OutPart>,
        replyTo: Long,
        replySenderUid: String,
        replySourceText: String = "",
    ): Boolean {
        val api = MsgUtilApiImpl.instance
        val elements = ArrayList<MsgElement>()
        if (replyTo != 0L) {
            KernelBridge.replyElement(replyTo, replySenderUid, replySourceText)?.let { elements.add(it) }
        }
        val sb = StringBuilder()
        fun flushText() {
            if (sb.isNotEmpty()) {
                elements.add(api.createTextElement(sb.toString()))
                sb.setLength(0)
            }
        }
        parts.forEach { p ->
            when (p) {
                is OutPart.Text -> sb.append(p.text)
                is OutPart.Face -> {
                    flushText()
                    val el = KernelBridge.faceElement(p.index, p.name)
                    if (el != null) {
                        elements.add(el)
                    } else {
                        sb.append("[表情]")
                    }
                }
                is OutPart.At -> {
                    if (sb.isNotEmpty()) {
                        if (!sb.last().isWhitespace()) sb.append(' ')
                        flushText()
                    } else if (elements.isNotEmpty()) {
                        elements.add(api.createTextElement(" "))
                    }
                    val target = if (session.isGroup) BotContacts.atTarget(session.peerUin, p.name) else null
                    if (target != null) {
                        val atEl = KernelBridge.atElement(target.content, target.uid, target.atType)
                        if (atEl != null) {
                            elements.add(atEl)
                            elements.add(api.createTextElement(" "))
                        } else {
                            sb.append(target.content)
                        }
                    } else {
                        // 私聊或找不到该成员：退回普通文字，不要吞掉
                        sb.append('@').append(p.name).append(' ')
                    }
                }
                else -> {}
            }
        }
        flushText()
        if (elements.isEmpty()) return true

        val latch = CountDownLatch(1)
        var code = -1
        var err = ""
        KernelBridge.sendElements(chatType, session.peerUid, elements) { c, m ->
            code = c
            err = m
            latch.countDown()
        }
        val done = try {
            latch.await(20, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            false
        }
        if (!done || code != 0) {
            lastError = if (!done) "发送超时" else "发送失败($code)：${err.take(60)}"
            Utils.log("bot: send failed done=$done code=$code err=$err")
            return false
        }
        return true
    }

    private fun sendFav(chatType: Int, peerUid: String, part: OutPart.Fav): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        var err = ""
        BotStickers.sendFavTo(chatType, peerUid, part.fav) { success, msg ->
            ok = success
            err = msg
            latch.countDown()
        }
        val done = try {
            latch.await(45, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            false
        }
        if (!done || !ok) {
            lastError = if (!done) "收藏表情发送超时" else "收藏表情发送失败：${err.take(60)}"
            Utils.log("bot: fav send failed done=$done ok=$ok err=$err")
            return false
        }
        return true
    }

    private fun sendSticker(chatType: Int, peerUid: String, part: OutPart.Sticker): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        var err = ""
        BotStickers.sendTo(chatType, peerUid, part.sticker) { success, msg ->
            ok = success
            err = msg
            latch.countDown()
        }
        val done = try {
            latch.await(45, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            false
        }
        if (!done || !ok) {
            lastError = if (!done) "表情包发送超时" else "表情包发送失败：${err.take(60)}"
            Utils.log("bot: sticker send failed done=$done ok=$ok err=$err")
            return false
        }
        return true
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    // ── memory ──────────────────────────────────────────────────────────────────

    private fun scheduleMemory(session: BotSession) {
        if (!BotConfig.memoryEnabled.value) return
        if (!MemoryCompressor.shouldCompress(session)) return
        memoryWorker.execute {
            if (!running || !BotConfig.enabled.value) return@execute
            if (!MemoryCompressor.shouldCompress(session)) return@execute
            MemoryCompressor.compress(session)
        }
    }

    // ── status ──────────────────────────────────────────────────────────────────

    fun statusText(): String {
        if (!running) return if (BotConfig.enabled.value) "已启用，等待启动" else "未启用"
        val parts = ArrayList<String>()
        parts += BotConfig.model.value.ifBlank { "未填模型" }
        parts += if (KernelBridge.isListening()) "内核已挂载" else "等待登录"
        parts += "已回复 ${handled.get()}"
        if (readAway.get() > 0) parts += "已读不回 ${readAway.get()}"
        if (BotConfig.memoryEnabled.value) {
            val mem = BotMemoryStore.totalCount()
            parts += if (mem > 0) "记忆 $mem 条" else "记忆待整理"
        }
        if (BotConfig.stickerEnabled.value || BotConfig.favEmojiEnabled.value) parts += BotStickers.statusText()
        if (BotConfig.memesEnabled.value) parts += BotMemes.statusText()
        if (BotConfig.keepShizuku.value) {
            val sh = momoi.mod.qqpro.bot.keepalive.ShizukuKeepAlive.briefStatus()
            if (sh.isNotEmpty()) parts += sh
        }
        if (lastError.isNotEmpty()) {
            parts += lastError.take(80)
        } else if (lastDecision.isNotEmpty()) {
            parts += "最近：$lastDecision"
        } else if (lastReply.isNotEmpty()) {
            parts += "最近回复：${lastReply.take(30)}"
        } else if (lastIncoming.isNotEmpty()) {
            parts += "最近输入：${lastIncoming.take(30)}"
        }
        val memInfo = MemoryCompressor.lastInfo
        if (memInfo.isNotEmpty()) parts += memInfo.take(40)
        return parts.joinToString(" · ")
    }

    // ── prompt constants ────────────────────────────────────────────────────────

    private const val CHAT_RULES = """【聊天方式】
你在用 QQ 跟人聊天。每行会单独变成一条消息气泡：
1. 平时可以一次发 1~3 条消息，每条单独一行；
2. 平时聊天尽量简短，一条通常几个字到两三句，别动不动写一大段；只有对方明确要你详细解释/写长内容时才发长消息（写成一整行，系统会自动分条）；
3. 不要空行、编号、标题、Markdown，不要写 *动作* 或（旁白），不要以「- 」开头；
4. 不要写思考过程，不要写「发了」「就这」「压到两条」这类自言自语，只写要发出去的话；
5. 说人话：句子可以不完整，可以有「啊、吧、吗、嗯、唉」，可以不打句号。"""

    private const val PERSONA_RULES =
        "【你自己的人设】上面是你的当前人设。你可以自己调整它：当主人要求你改人设、换性格/称呼/说话风格，" +
            "或者你觉得应该微调自己的设定时，在回复最后另起一行写 [改人设:新的完整人设文本]。" +
            "这行标记不会发给对方，系统会把它保存成你以后的人设（新文本里请把仍想保留的设定写全）。" +
            "没有明确理由不要频繁改人设。"

    private const val NEW_MESSAGES_MARKER =
        "【下面是本次新收到的消息】请只根据这些新消息判断是否要接话；上面的历史消息只作背景参考，" +
            "即使旧消息里出现过你的名字、@、关键词或点名，也不代表现在在叫你，不要因为旧消息而回复。"

    private const val INTERACTION_RULES = """【引用回复与 @】
- 别人的消息前面有 [#编号]（如 [#123] 张三: 在吗）。想专门回应某一条消息时，在该行开头写 [回复:#编号]，例如：[回复:#123] 在的；不引用就不要写。
- 在群里想 @ 某个人时写 [@名字]（名字要和聊天里出现的群名片或昵称一致），系统会变成真正的 @；也可以用 [@全体成员]，但少用。找不到的人不要 @。
- 不要在正文里手打 @名字，私聊也不要 @ 人。"""

    private const val GROUP_RULES = """【要不要回复】
这是群聊，不是每句话都在跟你说话。由你自己判断要不要接：
- 有人 @ 你、叫你、问你问题、聊到你关心的话题，可以接；
- 别人之间正常的闲聊、已经说完的话题、你插不上嘴的，可以不回；
- 不要每句都接，不要每句都反问「你呢」。
不想说话的时候，整次只输出 [已读]（只输出这三个字，不要解释）。"""

    /** 单条 QQ 消息允许的最大字数（发送端按此分片；QQ 对单条文本长度有限制）。 */
    private const val TEXT_CHUNK = 1_200

    private const val PRIVATE_RULES = """【要不要回复】
对方私聊发来消息，通常要回。如果对方只是发个表情、「嗯」「哦」或者没什么可接的，
可以只回一两个字、一个表情，或者干脆不回。真的不想回时，整次只输出 [已读]，不要解释。"""
}
