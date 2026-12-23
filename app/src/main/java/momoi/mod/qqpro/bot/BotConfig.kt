package momoi.mod.qqpro.bot

import momoi.mod.qqpro.BooleanPref
import momoi.mod.qqpro.IntPref
import momoi.mod.qqpro.Pref
import momoi.mod.qqpro.StringPref

/**
 * Every AI-bot setting, in the same SharedPreferences ("qqpro") the rest of the mod uses, so the
 * settings export/import and the backup tooling keep working without knowing about the bot.
 *
 * The bot is a watch-local chat assistant: a QQ message comes in through the kernel, the watch
 * calls an OpenAI-compatible model with its own API key, and the reply is sent back through the
 * kernel. Nothing leaves the device except the model request itself.
 */
object BotConfig {

    // ── master switch ───────────────────────────────────────────────────────────
    val enabled = BooleanPref("bot_enabled", false)
    /** Start the engine as soon as the QQ process comes up (MsfService.onCreate). */
    val autoStart = BooleanPref("bot_autostart", true)
    val verbose = BooleanPref("bot_verbose", false)

    // ── model ───────────────────────────────────────────────────────────────────
    /** OpenAI-compatible base URL, e.g. https://api.deepseek.com/v1 */
    val apiBaseUrl = StringPref("bot_api_base_url", "https://api.deepseek.com/v1")
    val apiKey = StringPref("bot_api_key", "")
    val model = StringPref("bot_model", "deepseek-chat")
    val systemPrompt = StringPref(
        "bot_system_prompt",
        "你是一个在 QQ 上跟人聊天的朋友，说话自然、口语化，像真人打字。",
    )
    /** Temperature × 1000 (0..2000). 700 = 0.7. Stored as an Int so the number pad works. */
    val temperaturePermille = IntPref("bot_temperature_permille", 700)
    val maxTokens = IntPref("bot_max_tokens", 1000)
    /** How many previous turns (user+assistant pairs) to send with each request. */
    val historyTurns = IntPref("bot_history_turns", 12)
    val requestTimeoutMs = IntPref("bot_request_timeout_ms", 60_000)

    // ── triggers / reply policy ─────────────────────────────────────────────────
    val privateEnabled = BooleanPref("bot_private_enabled", true)
    val groupEnabled = BooleanPref("bot_group_enabled", true)
    /**
     * 群聊不再强制 @：每条群消息都交给模型自己判断要不要接话，不想回就输出 `[已读]`。
     * 关闭时退回旧的触发方式（[requireAt] / [prefixes]）。
     */
    val groupAutoDecide = BooleanPref("bot_group_auto_decide", true)
    /** Legacy fallback, only used when [groupAutoDecide] is off. */
    val requireAt = BooleanPref("bot_require_at", true)
    /** Comma-separated trigger prefixes, e.g. "小D,ds". */
    val prefixes = StringPref("bot_prefixes", "")
    /** 群聊连续消息合并等待（毫秒）：等一小会儿再让模型看，避免一句话分三条就调用三次。 */
    val groupSettleMs = IntPref("bot_group_settle_ms", 1_500)
    /** 同一会话两次回复之间的最小间隔（秒），0 = 不限制。 */
    val replyCooldownSec = IntPref("bot_reply_cooldown_sec", 5)
    /** 群聊决策时附带最近多少条群消息。 */
    val groupContextTurns = IntPref("bot_group_context_turns", 30)
    val maxInputChars = IntPref("bot_max_input_chars", 2_000)
    /** 单次回复的总字数上限（默认 3000）；超出部分截断，超长文本会由发送端自动分片发出。 */
    val maxReplyChars = IntPref("bot_max_reply_chars_v2", 3_000)

    // ── long-term memory ────────────────────────────────────────────────────────
    val memoryEnabled = BooleanPref("bot_memory_enabled", true)
    /** 未整理消息达到多少条触发一次压缩（参考养鱼：低门槛，否则永远不触发）。 */
    val memoryTriggerCount = IntPref("bot_memory_trigger_count", 12)
    /** 未整理内容达到多少字符触发压缩。 */
    val memoryTriggerChars = IntPref("bot_memory_trigger_chars", 1_200)
    /** 每次对话最多注入多少条记忆。 */
    val memoryMaxInject = IntPref("bot_memory_max_inject", 20)

    // ── emoji / stickers ────────────────────────────────────────────────────────
    val emojiEnabled = BooleanPref("bot_emoji_enabled", true)
    /** 使用本机 QQ 已同步的商城表情包（表情包）——按名称或随机发送。 */
    val stickerEnabled = BooleanPref("bot_sticker_enabled", true)
    /** 使用本机 QQ 收藏夹里的收藏表情（收藏的自定义表情/图片）。 */
    val favEmojiEnabled = BooleanPref("bot_fav_enabled", true)
    /** 单次回复最多拆成几条消息气泡。 */
    val maxBubbles = IntPref("bot_max_bubbles", 4)

    // ── vision ──────────────────────────────────────────────────────────────────
    /** 收到图片消息时把图片下载并交给支持看图的模型（OpenAI 兼容 image_url）。 */
    val visionEnabled = BooleanPref("bot_vision_enabled", true)

    // ── filtering / safety ──────────────────────────────────────────────────────
    /** Comma separated group numbers; empty = every group. */
    val allowGroups = StringPref("bot_allow_groups", "")
    val allowUsers = StringPref("bot_allow_users", "")
    val blockGroups = StringPref("bot_block_groups", "")
    val blockUsers = StringPref("bot_block_users", "")

    // ── keep-alive layers ───────────────────────────────────────────────────────
    val keepForeground = BooleanPref("bot_keep_foreground", true)
    val keepWakeLock = BooleanPref("bot_keep_wakelock", true)
    val keepWatchdog = BooleanPref("bot_keep_watchdog", true)
    val keepGuardian = BooleanPref("bot_keep_guardian", true)
    val keepBoot = BooleanPref("bot_keep_boot", true)
    val keepNetworkWatch = BooleanPref("bot_keep_network", true)
    /** 通过 Shizuku（ADB/root 服务）加白名单、放后台，并用 shell 守护循环在 QQ 被杀后拉起。 */
    val keepShizuku = BooleanPref("bot_keep_shizuku", true)

    // ── proactive / daily / bridge / memes ─────────────────────────────────────
    /** 主人的 QQ 号：主动消息和每日总结都发给这个号（私聊）。 */
    val ownerUin = StringPref("bot_owner_uin", "")
    /** 允许机器人主动给主人发消息（关心 / 分享）。 */
    val proactiveEnabled = BooleanPref("bot_proactive_enabled", true)
    /** 主动消息最小间隔（分钟），默认 180。 */
    val proactiveIntervalMin = IntPref("bot_proactive_interval_min", 180)
    /** 每天定时给主人发一份今日聊天动态总结。 */
    val dailySummaryEnabled = BooleanPref("bot_daily_summary_enabled", true)
    val dailySummaryHour = IntPref("bot_daily_summary_hour", 22)
    /** [查梗] / 梗库能力（dsh-memewiki）。 */
    val memesEnabled = BooleanPref("bot_memes_enabled", true)
    /** 允许机器人调用 DSH 的工具（联网搜索 / 刷 B 站等）。 */
    val toolsEnabled = BooleanPref("bot_tools_enabled", true)
    /** 本机回环 HTTP 桥（给 DSH 连 QQ Max 用）。 */
    val bridgeEnabled = BooleanPref("bot_bridge_enabled", true)
    val bridgePort = IntPref("bot_bridge_port", 18811)
    val watchdogIntervalMs = IntPref("bot_watchdog_ms", 300_000)

    // ── helpers ─────────────────────────────────────────────────────────────────
    /**
     * Every bot pref, for the settings export/import registry ([momoi.mod.qqpro.Settings.all]).
     * Declared last so all the Pref properties above are already initialised.
     */
    val all: List<Pref<*>> = listOf(
        enabled, autoStart, verbose,
        apiBaseUrl, apiKey, model, systemPrompt, temperaturePermille, maxTokens, historyTurns, requestTimeoutMs,
        privateEnabled, groupEnabled, groupAutoDecide, requireAt, prefixes, groupSettleMs, replyCooldownSec,
        groupContextTurns, maxInputChars, maxReplyChars,
        memoryEnabled, memoryTriggerCount, memoryTriggerChars, memoryMaxInject,
        emojiEnabled, stickerEnabled, favEmojiEnabled, maxBubbles, visionEnabled,
        allowGroups, allowUsers, blockGroups, blockUsers,
        keepForeground, keepWakeLock, keepWatchdog, keepGuardian, keepBoot, keepNetworkWatch,
        keepShizuku, watchdogIntervalMs,
        ownerUin, proactiveEnabled, proactiveIntervalMin, dailySummaryEnabled, dailySummaryHour,
        memesEnabled, toolsEnabled, bridgeEnabled, bridgePort,
    )

    /** 把 [id] 加入或移出某个逗号分隔的号码名单，返回是否发生变化。 */
    fun setId(pref: StringPref, id: Long, on: Boolean): Boolean {
        if (id == 0L) return false
        val cur = ids(pref.value).toMutableSet()
        val changed = if (on) cur.add(id) else cur.remove(id)
        if (changed) pref.value = cur.sorted().joinToString(",")
        return changed
    }

    fun ids(raw: String): Set<Long> =
        raw.split(',', ' ', '\n', ';').mapNotNull { it.trim().toLongOrNull() }.toSet()

    fun prefixList(): List<String> = prefixes.value
        .split(',', '，')
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    fun allowed(groupId: Long, userId: Long): Boolean {
        if (userId != 0L && ids(blockUsers.value).contains(userId)) return false
        if (groupId != 0L && ids(blockGroups.value).contains(groupId)) return false
        val groups = ids(allowGroups.value)
        val users = ids(allowUsers.value)
        if (groups.isEmpty() && users.isEmpty()) return true
        if (groupId != 0L && groups.contains(groupId)) return true
        return userId != 0L && users.contains(userId)
    }

    /** A one-line summary for the settings page and the logs. */
    fun describe(): String {
        val parts = mutableListOf<String>()
        parts += model.value.ifBlank { "未填模型" }
        parts += if (privateEnabled.value) "私聊开" else "私聊关"
        parts += if (groupEnabled.value) {
            if (groupAutoDecide.value) "群聊自主" else "群聊按规则"
        } else "群聊关"
        if (memoryEnabled.value) parts += "记忆开"
        if (visionEnabled.value) parts += "看图开"
        return parts.joinToString(" · ")
    }
}
