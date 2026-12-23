package momoi.mod.qqpro.bot.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import momoi.mod.qqpro.Pref
import momoi.mod.qqpro.bot.BotConfig
import momoi.mod.qqpro.bot.BotEngine
import momoi.mod.qqpro.bot.BotMemes
import momoi.mod.qqpro.bot.BotMemoryStore
import momoi.mod.qqpro.bot.BotSessionStore
import momoi.mod.qqpro.bot.BotStickers
import momoi.mod.qqpro.bot.LlmClient
import momoi.mod.qqpro.bot.MemoryCompressor
import momoi.mod.qqpro.bot.keepalive.BotKeepAlive
import momoi.mod.qqpro.bot.keepalive.ShizukuKeepAlive
import momoi.mod.qqpro.lib.FILL
import momoi.mod.qqpro.lib.SwipeBackLayout
import momoi.mod.qqpro.lib.WRAP
import momoi.mod.qqpro.lib.dp
import momoi.mod.qqpro.lib.material.M3
import momoi.mod.qqpro.lib.material.M3Card
import momoi.mod.qqpro.lib.material.M3ListItem
import momoi.mod.qqpro.lib.material.M3Switch
import momoi.mod.qqpro.lib.material.MaterialSymbol
import momoi.mod.qqpro.lib.material.MaterialSymbols
import momoi.mod.qqpro.lib.material.expressive.Expressive
import momoi.mod.qqpro.lib.material.expressive.ExpressiveEdgeButton
import momoi.mod.qqpro.lib.material.expressive.ExpressiveLoadingIndicator
import momoi.mod.qqpro.lib.material.expressive.ExpressiveSplitButton
import momoi.mod.qqpro.lib.material.expressive.ExpressiveWavyProgress
import momoi.mod.qqpro.util.Utils

/**
 * The bot's own settings page.
 *
 * It is a standalone [Activity] (registered in `app/mixin/AndroidManifest.xml`) rather than a
 * category inside the big settings hook, so it can be as tall as it needs and is built entirely
 * with the plain view DSL (no anonymous-class or lambda-name restrictions).
 *
 * The page configures the watch-local AI assistant: the model endpoint/API key, the trigger rules
 * (private / group / @ / prefixes), the allow/block lists, and the keep-alive layers.
 */
class BotSettingsActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())

    private lateinit var statusText: TextView
    private lateinit var indicator: ExpressiveLoadingIndicator
    private lateinit var progress: ExpressiveWavyProgress
    private lateinit var toggleButton: ExpressiveEdgeButton

    private val statusTick = object : Runnable {
        override fun run() {
            refreshStatus()
            handler.postDelayed(this, 2_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(M3.surface))

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(M3.surface)
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18.dp, 16.dp, 18.dp, 28.dp)
        }
        scroll.addView(column, LinearLayout.LayoutParams(FILL, WRAP))

        val swipe = SwipeBackLayout(this).apply {
            setBackgroundColor(M3.surface)
            addView(scroll, LinearLayout.LayoutParams(FILL, FILL))
            ignoreDisableSetting = true
            onSwipeBack = { finish() }
        }
        setContentView(swipe)

        build(column)
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        handler.post(statusTick)
    }

    override fun onPause() {
        handler.removeCallbacks(statusTick)
        super.onPause()
    }

    // ── page ────────────────────────────────────────────────────────────────────

    private fun build(column: LinearLayout) {
        column.addView(header())
        column.addView(statusCard(), gap())
        column.addView(toggleButton(), gap())
        column.addView(testButton(), gap())

        column.addView(sectionTitle("模型", "OpenAI 兼容接口：消息由手表直接发给模型，回复再发回 QQ"))
        column.addView(
            textRow("API 地址", "如 https://api.deepseek.com/v1 或 https://api.openai.com/v1", BotConfig.apiBaseUrl),
            gap(),
        )
        column.addView(
            textRow("API Key", "只保存在本机；留空无法调用模型", BotConfig.apiKey, password = true),
            gap(),
        )
        column.addView(textRow("模型", "如 deepseek-chat / gpt-4o-mini；可点下方按钮从服务端获取", BotConfig.model), gap())
        column.addView(modelsButton(), gap())
        column.addView(
            textRow("系统提示词（人设）", "给模型的初始人设与规则，可留空；AI 也能在聊天中输出 [改人设:...] 自己更新它", BotConfig.systemPrompt, multiLine = true),
            gap(),
        )
        column.addView(numberRow("温度 ×1000", "0~2000，默认 700（即 0.7）；越高越随机", BotConfig.temperaturePermille), gap())
        column.addView(numberRow("最大回复 token", "默认 1000（越小回复越快）", BotConfig.maxTokens), gap())
        column.addView(numberRow("上下文轮数", "每条会话保留最近几轮对话作为上下文，默认 12，越大多记得越久", BotConfig.historyTurns), gap())
        column.addView(numberRow("请求超时（毫秒）", "默认 60000", BotConfig.requestTimeoutMs), gap())

        column.addView(sectionTitle("回复策略", "不再需要 @：由 AI 自己决定回不回，不想回就输出 [已读]"))
        column.addView(switchRow("私聊自动回复", "好友私聊发给我的消息都交给模型判断", BotConfig.privateEnabled), gap())
        column.addView(switchRow("群聊自动回复", "开启后才会在群里接话", BotConfig.groupEnabled), gap())
        column.addView(
            switchRow("AI 自主决定是否回复", "群聊每条消息都交给模型判断；不想接话它会只输出 [已读]，不用 @ 它", BotConfig.groupAutoDecide),
            gap(),
        )
        column.addView(switchRow("仅点名时回复(旧规则)", "仅当上面关闭时生效：需 @、前缀或回复它的消息", BotConfig.requireAt), gap())
        column.addView(textRow("点名前缀", "逗号分隔，如：小D,ds；旧规则与提示用", BotConfig.prefixes), gap())
        column.addView(numberRow("群消息合并等待（毫秒）", "默认 1500，连续几句并成一次判断；0 表示不等", BotConfig.groupSettleMs), gap())
        column.addView(numberRow("群聊回复冷却（秒）", "默认 5，同一群两次回复的最小间隔；0 不限", BotConfig.replyCooldownSec), gap())
        column.addView(numberRow("群聊上下文条数", "默认 30，判断前带上最近多少条群消息", BotConfig.groupContextTurns), gap())
        column.addView(numberRow("单条输入最大字数", "默认 2000，超出截断", BotConfig.maxInputChars), gap())
        column.addView(numberRow("回复总字数上限", "默认 3000，超出截断；长消息自动分片发送", BotConfig.maxReplyChars), gap())
        column.addView(numberRow("最多连发几条", "默认 4，模型用换行分条时的气泡数上限", BotConfig.maxBubbles), gap())

        column.addView(sectionTitle("记忆", "参考养鱼：会话定期整理成事件记在本机，按时间慢慢遗忘、被提起会加深"))
        column.addView(
            switchRow("启用长期记忆", "聊过的内容压缩成一条条记忆保存，重启后仍然记得", BotConfig.memoryEnabled),
            gap(),
        )
        column.addView(numberRow("整理阈值（条）", "未整理消息达到多少条触发一次整理，默认 12", BotConfig.memoryTriggerCount), gap())
        column.addView(numberRow("整理阈值（字）", "未整理内容达到多少字触发，默认 1200", BotConfig.memoryTriggerChars), gap())
        column.addView(numberRow("注入记忆条数", "每次聊天最多带多少条记忆，默认 20（永久/重要记忆优先保留）", BotConfig.memoryMaxInject), gap())
        column.addView(memoryInfoButton(), gap())
        column.addView(clearMemoryButton(), gap())

        column.addView(sectionTitle("表情与图片", "模型优先发收藏表情 [表情:f编号]，也会用系统表情/表情包；可看图"))
        column.addView(switchRow("允许系统表情", "如 [表情:微笑] / [表情:偷笑]（QQ 小黄脸）", BotConfig.emojiEnabled), gap())
        column.addView(
            switchRow("允许表情包", "使用本机 QQ 已同步的商城表情包，按名字或 [表情:随机] 发送", BotConfig.stickerEnabled),
            gap(),
        )
        column.addView(
            switchRow("允许收藏表情", "使用本机 QQ 收藏夹里的收藏表情（图片/动图/商城收藏）", BotConfig.favEmojiEnabled),
            gap(),
        )
        column.addView(
            switchRow("允许看图", "收到图片消息时把图片交给支持视觉的模型（OpenAI 兼容 image_url）；不支持的模型可关掉", BotConfig.visionEnabled),
            gap(),
        )
        column.addView(refreshStickersButton(), gap())

        column.addView(sectionTitle("主动 · 梗库插件 · DSH", "主动找主人聊天、每日动态总结、按需导入 JSON 梗库插件，以及通过 DSH 搜索/刷 B 站"))
        column.addView(textRow("主人 QQ 号", "主动消息与每日总结的接收者（必填才能主动发）", BotConfig.ownerUin), gap())
        column.addView(switchRow("主动给主人发消息", "隔一段时间主动关心/分享；聊过天时不会插话", BotConfig.proactiveEnabled), gap())
        column.addView(numberRow("主动间隔（分钟）", "默认 180，最小 30", BotConfig.proactiveIntervalMin), gap())
        column.addView(switchRow("每日动态总结", "每天定时总结今天的聊天动态发给主人", BotConfig.dailySummaryEnabled), gap())
        column.addView(numberRow("每日总结时间（0-23 点）", "默认 22，即晚上 10 点后发", BotConfig.dailySummaryHour), gap())
        column.addView(
            switchRow("网络梗库（JSON 插件）", "不内置；导入梗库 JSON 插件后模型会自动参考相关梗、自己用梗，也可写 [查梗:关键词] 查询", BotConfig.memesEnabled),
            gap(),
        )
        column.addView(memeImportButton(), gap())
        column.addView(memeUrlButton(), gap())
        column.addView(memeStatusButton(), gap())
        column.addView(switchRow("调用 DSH 工具", "联网搜索、刷 B 站等；DSH 需安装并运行（自动尝试拉起）", BotConfig.toolsEnabled), gap())
        column.addView(switchRow("QQMax 本机桥", "在 127.0.0.1 开 HTTP 接口让 DSH 连 QQMax 收发消息", BotConfig.bridgeEnabled), gap())
        column.addView(numberRow("桥接端口", "默认 18811，只监听本机回环", BotConfig.bridgePort), gap())

        column.addView(sectionTitle("安全", "白名单为空表示全部放行；黑名单优先"))
        column.addView(listPickerButton(), gap())
        column.addView(textRow("允许的群号", "逗号分隔；与允许的用户同时存在时任一命中即可", BotConfig.allowGroups), gap())
        column.addView(textRow("允许的 QQ 号", "逗号分隔", BotConfig.allowUsers), gap())
        column.addView(textRow("屏蔽的群号", "逗号分隔", BotConfig.blockGroups), gap())
        column.addView(textRow("屏蔽的 QQ 号", "逗号分隔", BotConfig.blockUsers), gap())

        column.addView(sectionTitle("保活", "从省电到强硬，逐层叠加；每一层都可以单独关掉"))
        column.addView(switchRow("前台服务", "常驻通知 + 进程优先级，最基础的一层", BotConfig.keepForeground), gap())
        column.addView(switchRow("唤醒锁", "开启期间持有 PARTIAL_WAKE_LOCK，息屏不冻结连接", BotConfig.keepWakeLock), gap())
        column.addView(switchRow("看门狗闹钟", "每隔几分钟检查并拉起服务", BotConfig.keepWatchdog), gap())
        column.addView(switchRow("双进程守护", "独立进程互相拉起（:botguard）", BotConfig.keepGuardian), gap())
        column.addView(switchRow("开机自启", "重启或应用更新后自动恢复", BotConfig.keepBoot), gap())
        column.addView(switchRow("网络恢复重连", "网络回来时立即重建连接", BotConfig.keepNetworkWatch), gap())
        column.addView(
            switchRow("Shizuku 保活", "借 Shizuku（ADB/无线调试授权）加电池白名单、设为活跃待机桶，并用 shell 守护循环拉起进程", BotConfig.keepShizuku),
            gap(),
        )
        column.addView(shizukuButton(), gap())
        column.addView(numberRow("看门狗间隔（毫秒）", "默认 300000（5 分钟），最小 60000", BotConfig.watchdogIntervalMs), gap())

        column.addView(sectionTitle("高级", ""))
        column.addView(switchRow("进程启动时自动运行", "QQ 进程起来后自动开始机器人", BotConfig.autoStart), gap())
        column.addView(switchRow("详细日志", "状态变化写入调试日志", BotConfig.verbose), gap())

        column.addView(actions(), gap(12.dp))
    }

    private fun header(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(this@BotSettingsActivity).apply {
            text = "AI 机器人"
            Expressive.centered(this, Expressive.headlineSmall)
        })
        addView(TextView(this@BotSettingsActivity).apply {
            text = "手表本地调用模型 · 自动回复 QQ"
            Expressive.centered(this, Expressive.bodyMedium, M3.onSurfaceVariant)
        })
    }

    private fun statusCard(): View {
        val card = M3Card(this).apply { contentPadding(12.dp) }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        indicator = ExpressiveLoadingIndicator(this).apply {
            indicatorSize = 22.dp
            color = M3.primary
        }
        statusText = TextView(this).apply {
            Expressive.text(this, Expressive.bodyMedium, M3.onSurface)
            setPadding(10.dp, 0, 0, 0)
        }
        row.addView(indicator, LinearLayout.LayoutParams(22.dp, 22.dp))
        row.addView(statusText, LinearLayout.LayoutParams(0, WRAP, 1f))
        progress = ExpressiveWavyProgress(this)
        card.addView(row)
        card.addView(progress, LinearLayout.LayoutParams(FILL, 14.dp).apply { topMargin = 10.dp })
        card.setOnClickListener {
            Utils.copyToClipboard(this, BotEngine.statusText(), "状态已复制")
        }
        return card
    }

    private fun toggleButton(): ExpressiveEdgeButton =
        ExpressiveEdgeButton(this).also { toggleButton = it }.apply {
            icon(MaterialSymbol(MaterialSymbols.play_arrow, M3.onPrimary))
            setOnClickListener {
                if (BotConfig.enabled.value) {
                    BotConfig.enabled.value = false
                    BotEngine.stop()
                    BotKeepAlive.stop(this@BotSettingsActivity)
                } else {
                    BotConfig.enabled.value = true
                    BotKeepAlive.start(this@BotSettingsActivity)
                    BotEngine.start()
                }
                refreshStatus()
            }
        }

    /** One-shot connectivity test against the configured model endpoint. */
    private fun testButton(): ExpressiveEdgeButton =
        ExpressiveEdgeButton(this).apply {
            tonal()
            label("测试模型连接")
            setOnClickListener {
                Utils.toast(this@BotSettingsActivity, "正在测试…")
                Thread {
                    val msg = try {
                        val reply = LlmClient.chat(
                            listOf(LlmClient.Turn("user", "只回复两个字：在的"))
                        )
                        "连接成功：${reply.take(40)}"
                    } catch (e: LlmClient.LlmException) {
                        "连接失败：${e.message}"
                    } catch (t: Throwable) {
                        "连接失败：${t.message ?: t.javaClass.simpleName}"
                    }
                    runOnUiThread {
                        Utils.toast(this@BotSettingsActivity, msg, longDuration = true)
                    }
                }.apply {
                    isDaemon = true
                    name = "bot-test"
                }.start()
            }
        }

    /** Fetch the server's model list (`GET /models`) and let the user pick one. */
    private fun modelsButton(): ExpressiveEdgeButton =
        ExpressiveEdgeButton(this).apply {
            tonal()
            label("从服务端获取模型列表")
            setOnClickListener {
                Utils.toast(this@BotSettingsActivity, "正在获取模型列表…")
                Thread {
                    try {
                        val list = LlmClient.listModels()
                        runOnUiThread {
                            if (list.isEmpty()) {
                                Utils.toast(this@BotSettingsActivity, "服务端没有返回模型", longDuration = true)
                            } else {
                                showModelPicker(list)
                            }
                        }
                    } catch (e: LlmClient.LlmException) {
                        runOnUiThread { Utils.toast(this@BotSettingsActivity, "获取失败：${e.message}", longDuration = true) }
                    } catch (t: Throwable) {
                        runOnUiThread { Utils.toast(this@BotSettingsActivity, "获取失败：${t.message ?: t.javaClass.simpleName}", longDuration = true) }
                    }
                }.apply {
                    isDaemon = true
                    name = "bot-models"
                }.start()
            }
        }

    private fun showModelPicker(models: List<String>) {
        val current = BotConfig.model.value.trim()
        val labels = models.map { if (it == current) "✓ $it" else it }.toTypedArray()
        runCatching {
            AlertDialog.Builder(this)
                .setTitle("选择模型（${models.size}）")
                .setItems(labels) { _, which ->
                    val picked = models.getOrNull(which) ?: return@setItems
                    BotConfig.model.value = picked
                    Utils.toast(this, "已选择 $picked")
                    refreshStatus()
                }
                .setNegativeButton("取消", null)
                .show()
        }.onFailure { Utils.toast(this, "无法弹出列表：${it.message}") }
    }

    /** Open the whitelist/blacklist picker backed by the QQ contact & group lists. */
    private fun listPickerButton(): ExpressiveEdgeButton =
        ExpressiveEdgeButton(this).apply {
            tonal()
            label("从通讯录 / 群聊选择黑白名单")
            setOnClickListener {
                runCatching { startActivity(Intent(this@BotSettingsActivity, BotListActivity::class.java)) }
                    .onFailure { Utils.toast(this@BotSettingsActivity, "无法打开名单：${it.message}") }
            }
        }

    /** Show how many memories are stored and what the compressor last did. */
    private fun memoryInfoButton(): ExpressiveEdgeButton =
        ExpressiveEdgeButton(this).apply {
            tonal()
            label("记忆状态")
            setOnClickListener {
                Thread {
                    val entries = BotMemoryStore.totalCount()
                    val turns = BotSessionStore.totalTurns()
                    val info = MemoryCompressor.lastInfo.ifBlank { "尚未整理过" }
                    val msg = "记忆 ${entries} 条 · 待整理上下文 ${turns} 条 · $info"
                    runOnUiThread { Utils.toast(this@BotSettingsActivity, msg, longDuration = true) }
                }.apply { isDaemon = true }.start()
            }
        }

    private fun clearMemoryButton(): ExpressiveEdgeButton =
        ExpressiveEdgeButton(this).apply {
            tonal()
            label("清空全部记忆")
            setOnClickListener {
                BotEngine.clearAllMemory()
                Utils.toast(this@BotSettingsActivity, "已清空记忆与会话上下文")
                refreshStatus()
            }
        }

    private fun refreshStickersButton(): ExpressiveEdgeButton =
        ExpressiveEdgeButton(this).apply {
            tonal()
            label("刷新本机表情包与收藏表情")
            setOnClickListener {
                Utils.toast(this@BotSettingsActivity, "正在读取本机表情包…")
                BotStickers.refreshAsync { count ->
                    val msg = BotStickers.statusText().let { st ->
                        if (count > 0) "已加载 $count 个表情包 · $st" else "表情：$st"
                    }
                    runOnUiThread { Utils.toast(this@BotSettingsActivity, msg, longDuration = true) }
                }
            }
        }

    private fun shizukuButton(): ExpressiveEdgeButton =
        ExpressiveEdgeButton(this).apply {
            tonal()
            label("Shizuku 授权并立即保活")
            setOnClickListener {
                Utils.toast(this@BotSettingsActivity, "正在检查 Shizuku…")
                ShizukuKeepAlive.requestPermission(this@BotSettingsActivity) { ok ->
                    runOnUiThread {
                        if (ok) {
                            ShizukuKeepAlive.applyAsync(this@BotSettingsActivity, force = true)
                            Utils.toast(this@BotSettingsActivity, "Shizuku 已授权，正在应用保活", longDuration = true)
                        } else {
                            Utils.toast(this@BotSettingsActivity, ShizukuKeepAlive.briefStatus(), longDuration = true)
                        }
                        refreshStatus()
                    }
                }
            }
        }

    private fun memeImportButton(): ExpressiveEdgeButton =
        ExpressiveEdgeButton(this).apply {
            tonal()
            label("导入梗库 JSON 插件")
            setOnClickListener {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(
                        Intent.EXTRA_MIME_TYPES,
                        arrayOf(
                            "application/json", "application/gzip", "application/x-gzip",
                            "text/plain", "application/octet-stream",
                        ),
                    )
                }
                runCatching { startActivityForResult(intent, REQ_IMPORT_MEME) }
                    .onFailure {
                        Utils.toast(
                            this@BotSettingsActivity,
                            "没有可用的文件选择器，可改用「从 URL 安装」：${it.message}",
                            longDuration = true,
                        )
                    }
            }
        }

    private fun memeUrlButton(): ExpressiveEdgeButton =
        ExpressiveEdgeButton(this).apply {
            tonal()
            label("从 URL 安装梗库插件")
            setOnClickListener { showMemeUrlDialog() }
        }

    private fun showMemeUrlDialog() {
        val input = EditText(this).apply {
            setText(BotMemes.DEFAULT_PLUGIN_URL)
            setTextColor(M3.onSurface)
            setHintTextColor(M3.hint)
            textSize = 12f
            setSingleLine(false)
            maxLines = 4
            setSelection(text.length)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22.dp, 8.dp, 22.dp, 0)
            addView(input, LinearLayout.LayoutParams(FILL, WRAP))
        }
        runCatching {
            AlertDialog.Builder(this)
                .setTitle("从 URL 安装梗库插件")
                .setView(box)
                .setPositiveButton("下载并导入") { _, _ ->
                    val url = input.text.toString().trim()
                    Utils.toast(this@BotSettingsActivity, "正在下载梗库插件…")
                    Thread {
                        val res = BotMemes.importFromUrl(url)
                        runOnUiThread {
                            Utils.toast(this@BotSettingsActivity, res.message, longDuration = true)
                            refreshStatus()
                        }
                    }.apply {
                        isDaemon = true
                        name = "bot-meme-url"
                    }.start()
                }
                .setNegativeButton("取消", null)
                .show()
        }.onFailure { Utils.toast(this, "无法弹出输入框：${it.message}") }
    }

    private fun memeStatusButton(): ExpressiveEdgeButton =
        ExpressiveEdgeButton(this).apply {
            tonal()
            label("梗库插件状态 / 清空")
            setOnClickListener {
                val msg = BotMemes.detailText()
                val builder = AlertDialog.Builder(this@BotSettingsActivity)
                    .setTitle("梗库插件")
                    .setMessage(msg)
                    .setNegativeButton("关闭", null)
                if (BotMemes.pluginsInfo().isNotEmpty()) {
                    builder.setPositiveButton("清空插件") { _, _ ->
                        Thread {
                            BotMemes.clearPlugins()
                            runOnUiThread {
                                Utils.toast(this@BotSettingsActivity, "已清空梗库插件")
                                refreshStatus()
                            }
                        }.apply { isDaemon = true }.start()
                    }
                }
                runCatching { builder.show() }
                    .onFailure { Utils.toast(this@BotSettingsActivity, "无法显示状态：${it.message}") }
            }
        }

    private fun actions(): View = ExpressiveSplitButton(this)
        .primary("保存并重启") {
            BotKeepAlive.refresh(this)
            if (BotConfig.enabled.value) BotEngine.restart() else BotEngine.stop()
            Utils.toast(this, "已应用")
            refreshStatus()
        }
        .secondary("⚡") { requestBatteryExemption() }

    // ── rows ────────────────────────────────────────────────────────────────────

    private fun sectionTitle(title: String, subtitle: String): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(4.dp, 16.dp, 4.dp, 6.dp)
            addView(TextView(this@BotSettingsActivity).apply {
                text = title
                Expressive.text(this, Expressive.titleMedium, M3.primary)
            })
            if (subtitle.isNotEmpty()) {
                addView(TextView(this@BotSettingsActivity).apply {
                    text = subtitle
                    Expressive.text(this, Expressive.labelMedium, M3.hint)
                })
            }
        }

    private fun switchRow(title: String, desc: String, pref: Pref<Boolean>): View {
        val item = M3ListItem(this).title(title).subtitle(desc)
        val switch = M3Switch(this).apply {
            setChecked(pref.value, notify = false)
            onChange = { pref.value = it }
        }
        item.trailing(switch)
        return item
    }

    private fun textRow(
        title: String,
        desc: String,
        pref: Pref<String>,
        multiLine: Boolean = false,
        password: Boolean = false,
    ): View {
        val card = M3Card(this).apply { contentPadding(10.dp) }
        card.orientation = LinearLayout.VERTICAL
        card.addView(TextView(this).apply {
            text = title
            Expressive.text(this, Expressive.labelLarge, M3.onSurface)
        })
        card.addView(TextView(this).apply {
            text = desc
            Expressive.text(this, Expressive.labelMedium, M3.hint)
        })
        card.addView(EditText(this).apply {
            setText(pref.value)
            setTextColor(M3.onSurface)
            setHintTextColor(M3.hint)
            textSize = 13f
            when {
                multiLine -> {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    minLines = 2
                    maxLines = 5
                }
                password -> {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    isSingleLine = true
                }
                else -> {
                    inputType = InputType.TYPE_CLASS_TEXT
                    isSingleLine = true
                }
            }
            doAfterTextChanged { pref.value = it?.toString() ?: "" }
        }, LinearLayout.LayoutParams(FILL, WRAP).apply { topMargin = 6.dp })
        return card
    }

    private fun numberRow(title: String, desc: String, pref: Pref<Int>): View {
        val card = M3Card(this).apply { contentPadding(10.dp) }
        card.orientation = LinearLayout.VERTICAL
        card.addView(TextView(this).apply {
            text = title
            Expressive.text(this, Expressive.labelLarge, M3.onSurface)
        })
        card.addView(TextView(this).apply {
            text = desc
            Expressive.text(this, Expressive.labelMedium, M3.hint)
        })
        card.addView(EditText(this).apply {
            setText(pref.value.toString())
            setTextColor(M3.onSurface)
            textSize = 13f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_NUMBER
            doAfterTextChanged { text ->
                text?.toString()?.toIntOrNull()?.let { pref.value = it }
            }
        }, LinearLayout.LayoutParams(FILL, WRAP).apply { topMargin = 6.dp })
        return card
    }

    /** Full-width row with a top gap of [size]; used as the view's LayoutParams when adding rows. */
    private fun gap(size: Int = 8.dp) = LinearLayout.LayoutParams(FILL, WRAP).apply { topMargin = size }

    // ── status ──────────────────────────────────────────────────────────────────

    private fun refreshStatus() {
        statusText.text = BotEngine.statusText()
        val running = BotEngine.isRunning()
        if (running) indicator.start() else indicator.stop()
        toggleButton.label(if (BotConfig.enabled.value) "停止机器人" else "启动机器人")
        progress.progress = if (running) 1f else 0f
        progress.wavy = running
        if (running) progress.start() else progress.stop()
    }

    private fun requestBatteryExemption() {
        val direct = Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.parse("package:$packageName"))
        if (direct.resolveActivity(packageManager) != null) {
            runCatching { startActivity(direct) }.onFailure { openBatteryList() }
        } else {
            openBatteryList()
        }
    }

    private fun openBatteryList() {
        runCatching {
            startActivity(Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }.onFailure { Utils.toast(this, "无法打开电池优化设置") }
    }

    @Deprecated("Activity 原生回调，用于 SAF 文件选择")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_IMPORT_MEME || resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        Utils.toast(this, "正在导入梗库插件…")
        Thread {
            val res = BotMemes.importFromUri(uri)
            runOnUiThread {
                Utils.toast(this@BotSettingsActivity, res.message, longDuration = true)
                refreshStatus()
            }
        }.apply {
            isDaemon = true
            name = "bot-meme-import"
        }.start()
    }

    private companion object {
        const val REQ_IMPORT_MEME = 4311
    }
}
