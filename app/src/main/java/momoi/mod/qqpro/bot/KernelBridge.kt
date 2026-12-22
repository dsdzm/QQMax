package momoi.mod.qqpro.bot

import com.tencent.qqnt.kernel.nativeinterface.Contact
import com.tencent.qqnt.kernel.nativeinterface.IKernelMsgListener
import com.tencent.qqnt.kernel.nativeinterface.IMsgOperateCallback
import com.tencent.qqnt.kernel.nativeinterface.IOperateCallback
import com.tencent.qqnt.kernel.nativeinterface.MsgElement
import com.tencent.qqnt.kernel.nativeinterface.MsgRecord
import com.tencent.qqnt.msg.KernelServiceUtil
import com.tencent.qqnt.msg.api.impl.MsgUtilApiImpl
import momoi.mod.qqpro.MsgUtil
import momoi.mod.qqpro.enums.ChatType
import momoi.mod.qqpro.msg.getImageUrl
import momoi.mod.qqpro.util.Utils
import mqq.app.MobileQQ
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/**
 * The only place that talks to the QQ NT kernel.
 *
 * The bot lives inside QQ itself, so unlike DSH-Watch (which polls a OneBot backend) it can listen
 * for messages and send replies directly through the kernel the app already uses:
 * [IKernelMsgListener.onRecvMsg] for incoming messages, `IKernelMsgService.sendMsg` for replies.
 * The listener is registered through [Proxy] because the interface has 68 methods and implementing
 * them by hand would be 68 ways to get a no-op wrong.
 */
object KernelBridge {

    /** What the engine wants to hear about. All callbacks arrive on kernel threads. */
    interface Sink {
        fun onMessage(record: MsgRecord, sentByUs: Boolean)
        fun onKicked()
    }

    /** A received message flattened into plain text plus the few flags the trigger rules need. */
    data class Incoming(
        val chatType: Int,
        val peerUid: String,
        val peerUin: Long,
        val senderUid: String,
        val senderUin: Long,
        val senderName: String,
        val msgId: Long,
        val msgTime: Long,
        val text: String,
        val mentionedSelf: Boolean,
        val replyMsgId: Long,
        /** 被回复消息的文本摘要（ReplyElement.sourceMsgText，解析不到时为空）。 */
        val replyText: String = "",
        /** 被回复消息的发送者 uid。 */
        val replySenderUid: String = "",
        /** 图片引用（path:/url:），供看图模型解析，也用于 [存表情]。 */
        val pics: List<String> = emptyList(),
        /** 收到的商城表情可保存到本地的文件引用。 */
        val stickerRef: String? = null,
        val stickerName: String? = null,
    ) {
        val isGroup: Boolean get() = chatType == ChatType.GROUP
        val key: String get() = (if (isGroup) "g:" else "p:") + peerUid
        val groupId: Long get() = if (isGroup) peerUin else 0L
    }

    // ── session / identity ──────────────────────────────────────────────────────

    private val session get() = runCatching { KernelServiceUtil.g() }.getOrNull()
    private val msgService get() = runCatching { session?.msgService }.getOrNull()
    private val profileService get() = runCatching { session?.profileService }.getOrNull()

    private val runtime get() = runCatching { MobileQQ.getMobileQQ().peekAppRuntime() }.getOrNull()

    fun selfUid(): String = runCatching { runtime?.currentUid }.getOrNull().orEmpty()
    fun selfUin(): Long = runCatching { runtime?.currentUin?.toLong() }.getOrNull() ?: 0L

    /** The kernel session exists and an account is signed in. */
    fun ready(): Boolean = session != null && selfUid().isNotEmpty()

    // ── uid ⇄ uin ───────────────────────────────────────────────────────────────

    private val uinByUid = ConcurrentHashMap<String, Long>()
    private val uidByUin = ConcurrentHashMap<Long, String>()

    fun uinOf(uid: String?): Long {
        if (uid.isNullOrBlank()) return 0L
        uinByUid[uid]?.let { return it }
        val map = runCatching { profileService?.getUinByUid("", arrayListOf(uid)) }.getOrNull()
        val uin = map?.get(uid) ?: 0L
        if (uin != 0L) {
            uinByUid[uid] = uin
            uidByUin[uin] = uid
        }
        return uin
    }

    fun uidOf(uin: Long): String {
        if (uin == 0L) return ""
        uidByUin[uin]?.let { return it }
        val map = runCatching { profileService?.getUidByUin("", arrayListOf(uin)) }.getOrNull()
        val uid = map?.get(uin).orEmpty()
        if (uid.isNotEmpty()) {
            uidByUin[uin] = uid
            uinByUid[uid] = uin
        }
        return uid
    }

    // ── listeners ───────────────────────────────────────────────────────────────

    private var msgListenerHandle = 0L
    @Volatile
    private var listening = false
    private var msgListenerProxy: Any? = null
    private var attachedSession: Any? = null
    private var attachedUid: String = ""
    @Volatile
    private var stale = false

    fun startListening(sink: Sink) {
        if (listening) return
        val session = session ?: throw IllegalStateException("未登录")
        val now = System.currentTimeMillis()
        val msgProxy = proxy(IKernelMsgListener::class.java) { name, args ->
            when (name) {
                "onRecvMsg" -> (args.getOrNull(0) as? List<*>)
                    ?.forEach { (it as? MsgRecord)?.let { r -> sink.onMessage(r, false) } }
                // 新消息在部分内核版本只通过这两个列表回调推送（尤其是群聊/同步下来的消息）。
                "onMsgInfoListAdd", "onMsgInfoListUpdate" -> (args.getOrNull(0) as? List<*>)
                    ?.forEach { (it as? MsgRecord)?.let { r ->
                        // 打开聊天时内核可能整段重放旧消息，只处理最近 10 分钟内的，避免回复陈年旧消息。
                        if (r.msgTime <= 0 || now - r.msgTime <= 10 * 60_000L) sink.onMessage(r, false)
                    } }
                "onAddSendMsg" -> (args.getOrNull(0) as? MsgRecord)?.let { sink.onMessage(it, true) }
                "onKickedOffLine" -> {
                    stale = true
                    sink.onKicked()
                }
            }
        }
        // Keep a strong reference: if the kernel only holds a weak Java reference the listener would
        // silently stop delivering after a GC, which looks exactly like "background stopped syncing".
        msgListenerProxy = msgProxy
        attachedSession = session
        attachedUid = selfUid()
        stale = false
        msgListenerHandle = session.msgService.addKernelMsgListener(msgProxy as IKernelMsgListener)
        listening = true
        Utils.log("bot: kernel listener attached (handle=$msgListenerHandle)")
    }

    fun stopListening() {
        if (!listening) return
        runCatching { if (msgListenerHandle != 0L) msgService?.removeKernelMsgListener(msgListenerHandle) }
        msgListenerHandle = 0L
        msgListenerProxy = null
        attachedSession = null
        attachedUid = ""
        listening = false
        stale = false
    }

    fun isListening(): Boolean = listening

    /** Listener still registered against the same signed-in session; health tick re-attaches if not. */
    fun isHealthy(): Boolean {
        if (!listening || stale) return false
        val cur = session ?: return false
        if (attachedSession !== cur) return false
        if (selfUid() != attachedUid) return false
        return msgService != null
    }

    private fun proxy(iface: Class<*>, handler: (String, Array<out Any?>) -> Unit): Any =
        Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { _, method, args ->
            try {
                if (method.declaringClass != Any::class.java) handler(method.name, args ?: emptyArray())
            } catch (t: Throwable) {
                Utils.log("bot: listener ${method.name} failed: $t")
            }
            defaultReturn(method.returnType)
        }

    private fun defaultReturn(type: Class<*>): Any? = when (type) {
        Void.TYPE -> null
        Boolean::class.javaPrimitiveType -> false
        Byte::class.javaPrimitiveType -> 0.toByte()
        Short::class.javaPrimitiveType -> 0.toShort()
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Float::class.javaPrimitiveType -> 0f
        Double::class.javaPrimitiveType -> 0.0
        Char::class.javaPrimitiveType -> ' '
        else -> null
    }

    // ── message parsing ─────────────────────────────────────────────────────────

    /** Flatten a kernel record into text + trigger flags. */
    fun parse(record: MsgRecord): Incoming {
        val group = record.chatType == ChatType.GROUP
        val selfUid = selfUid()
        val selfUin = selfUin()
        val senderUid = record.senderUid.orEmpty()
        val senderUin = if (record.senderUin != 0L) record.senderUin else uinOf(senderUid)
        val peerUid = record.peerUid.orEmpty()
        val peerUin = when {
            record.peerUin != 0L -> record.peerUin
            group -> peerUid.toLongOrNull() ?: 0L
            else -> uinOf(peerUid)
        }
        val sb = StringBuilder()
        var mentioned = false
        var replyId = 0L
        var replyText = ""
        var replySenderUid = ""
        var stickerRef: String? = null
        var stickerName: String? = null
        val pics = ArrayList<String>()
        record.elements?.forEach { e ->
            e.textElement?.let { t ->
                if (t.atType != 0) {
                    val isAll = t.atType == 1
                    val uid = t.atNtUid.orEmpty()
                    val hit = !isAll && (
                        uid == selfUid || (t.atUid != 0L && t.atUid == selfUin)
                        )
                    if (hit) mentioned = true
                    val name = t.content.orEmpty().removePrefix("@").trim()
                    if (name.isNotEmpty()) sb.append('@').append(name).append(' ')
                } else {
                    sb.append(t.content.orEmpty())
                }
            }
            e.faceElement?.let { f ->
                val name = f.faceText.orEmpty().removePrefix("/").trim()
                sb.append(if (name.isNotEmpty()) "[表情:$name]" else "[表情]")
            }
            e.marketFaceElement?.let { m ->
                val label: String
                val picRef: String?
                val info = runCatching { BotStickers.incomingSticker(m) }.getOrNull()
                if (info != null) {
                    label = info.first
                    picRef = info.second
                } else {
                    label = m.faceName.orEmpty().trim()
                    picRef = null
                }
                if (label.isNotEmpty()) {
                    sb.append("[表情包:").append(label).append(']')
                } else {
                    sb.append("[表情包]")
                }
                if (!picRef.isNullOrBlank()) pics.add(picRef)
                val saveRef = runCatching { BotStickers.incomingStickerSaveRef(m) }.getOrNull()
                if (!saveRef.isNullOrBlank()) {
                    stickerRef = saveRef
                    stickerName = label.takeIf { it.isNotBlank() && it != "表情包" }
                }
            }
            e.picElement?.let { p ->
                sb.append("[图片]")
                val local = p.sourcePath?.takeIf { it.isNotBlank() }
                    ?: p.thumbPath?.values?.firstOrNull { it.isNotBlank() }
                if (!local.isNullOrBlank()) {
                    pics.add("path:" + local)
                } else {
                    val url = runCatching { p.getImageUrl() }.getOrNull().orEmpty()
                    if (url.isNotBlank()) pics.add("url:" + url)
                }
            }
            e.pttElement?.let { p ->
                val speech = p.text.orEmpty()
                if (speech.isNotBlank()) sb.append(speech) else sb.append("[语音]")
            }
            e.videoElement?.let { sb.append("[视频]") }
            e.fileElement?.let { f -> sb.append("[文件 ").append(f.fileName.orEmpty()).append(']') }
            e.replyElement?.let { r ->
                replyId = r.replayMsgId
                val src = r.sourceMsgText.orEmpty().trim()
                if (src.isNotEmpty()) {
                    replyText = src
                } else {
                    // 部分版本只给结构化摘要（文字/图片/表情）
                    val tmp = StringBuilder()
                    r.sourceMsgTextElems?.forEach { abs ->
                        abs.textElemContent?.let { tmp.append(it) }
                        if (abs.picElem != null) tmp.append("[图片]")
                        if (abs.faceElem != null) tmp.append("[表情]")
                    }
                    replyText = tmp.toString().trim()
                }
                val su = r.senderUidStr.orEmpty()
                replySenderUid = if (su.isNotEmpty()) su else (r.senderUid?.takeIf { it != 0L }?.toString() ?: "")
            }
            e.markdownElement?.let { m -> sb.append(m.content.orEmpty()) }
        }
        val senderName = (record.sendMemberName ?: "").ifBlank {
            (record.sendNickName ?: "").ifBlank { senderUin.toString() }
        }
        return Incoming(
            chatType = record.chatType,
            peerUid = peerUid,
            peerUin = peerUin,
            senderUid = senderUid,
            senderUin = senderUin,
            senderName = senderName,
            msgId = record.msgId,
            msgTime = record.msgTime,
            text = sb.toString().trim(),
            mentionedSelf = mentioned,
            replyMsgId = replyId,
            replyText = replyText,
            replySenderUid = replySenderUid,
            pics = pics,
            stickerRef = stickerRef,
            stickerName = stickerName,
        )
    }

    /**
     * Fallback group sync: read the latest messages of a group from the local DB. Used by the
     * engine's round-robin poller so group chats still show up even when a push callback was missed
     * (or the ROM only syncs group messages lazily).
     */
    fun latestGroupMessages(peerUid: String, count: Int, onResult: (List<MsgRecord>) -> Unit) {
        if (peerUid.isBlank()) {
            onResult(emptyList())
            return
        }
        val svc = runCatching { session?.msgService }.getOrNull()
        if (svc == null) {
            onResult(emptyList())
            return
        }
        runCatching {
            svc.getLatestDbMsgs(Contact(ChatType.GROUP, peerUid, ""), count, object : IMsgOperateCallback {
                override fun onResult(code: Int, msg: String?, records: ArrayList<MsgRecord>?) {
                    onResult(if (code == 0 && records != null) records else emptyList())
                }
            })
        }.onFailure {
            Utils.log("bot: latestGroupMessages failed: $it")
            onResult(emptyList())
        }
    }

    // ── sending ─────────────────────────────────────────────────────────────────

    /** Send [text] to the conversation identified by [chatType] + [peerUid]. */
    fun sendText(chatType: Int, peerUid: String, text: String, onResult: (Int, String) -> Unit) {
        val api = MsgUtilApiImpl.instance
        val elements = ArrayList<MsgElement>()
        elements.add(api.createTextElement(text))
        sendElements(chatType, peerUid, elements, onResult)
    }

    /** Send a list of already-built elements (text / face / reply ...) as one message. */
    fun sendElements(
        chatType: Int,
        peerUid: String,
        elements: ArrayList<MsgElement>,
        onResult: (Int, String) -> Unit,
    ) {
        runCatching {
            val contact = Contact(chatType, peerUid, "")
            MsgUtil.msgService.sendMsg(contact, 0L, elements, IOperateCallback { code, msg ->
                onResult(code, msg ?: "")
            })
        }.onFailure { onResult(-1, it.message ?: it.javaClass.simpleName) }
    }

    /** Build a QQ system-face element from a classic face index + its name (e.g. 微笑 → 14). */
    fun faceElement(index: Int, name: String): MsgElement? = runCatching {
        val api = MsgUtilApiImpl.instance
        api.createFaceElement(index, 1, "/$name")
    }.getOrNull()

    /** Build a reply (quote) element for a message id; optionally fill the original sender uid / source text. */
    fun replyElement(msgId: Long, senderUid: String = "", sourceText: String = ""): MsgElement? = runCatching {
        val api = MsgUtilApiImpl.instance
        if (senderUid.isNotBlank() || sourceText.isNotBlank()) {
            // ReplyElement 的 senderUid 是数字 QQ uid，真正给 UI 显示的是 senderUidStr（字符串 uid）。
            api.createReplyElement(msgId, senderUid, sourceText.take(120))
        } else {
            api.createReplyElement(msgId)
        }
    }.getOrNull()

    /** Build an @-mention element (atType 1 = everyone, 2 = member). */
    fun atElement(content: String, targetUid: String, atType: Int = 2): MsgElement? = runCatching {
        MsgUtilApiImpl.instance.createAtTextElement(content, targetUid, atType)
    }.getOrNull()
}
