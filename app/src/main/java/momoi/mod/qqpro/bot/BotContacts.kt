package momoi.mod.qqpro.bot

import com.tencent.qqnt.kernel.nativeinterface.BuddyListCategory
import com.tencent.qqnt.kernel.nativeinterface.BuddyListReqType
import com.tencent.qqnt.kernel.nativeinterface.GroupMemberListResult
import com.tencent.qqnt.kernel.nativeinterface.GroupSimpleInfo
import com.tencent.qqnt.kernel.nativeinterface.IBuddyListCallback
import com.tencent.qqnt.kernel.nativeinterface.IGroupMemberListCallback
import com.tencent.qqnt.kernel.nativeinterface.IKernelGroupListener
import com.tencent.qqnt.kernel.nativeinterface.IOperateCallback
import com.tencent.qqnt.kernel.nativeinterface.MemberInfo
import com.tencent.qqnt.msg.KernelServiceUtil
import momoi.mod.qqpro.util.Utils
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Contacts and groups from the signed-in QQ account.
 *
 * Two consumers:
 *  - the whitelist / blacklist page, which lists friends and groups so they can be toggled on/off;
 *  - the sender, which resolves `[@昵称]` to a real member uid/uin in a group.
 *
 * Everything here is read-only; nothing modifies the QQ account's contact list.
 */
object BotContacts {

    data class Friend(val uin: Long, val uid: String, val name: String)
    data class Group(val code: Long, val name: String)
    data class Member(val uid: String, val uin: Long, val name: String, val card: String)
    data class AtTarget(val uid: String, val content: String, val atType: Int)

    // ── friends (通讯录) ─────────────────────────────────────────────────────────

    /**
     * Load the current account's friend list. The result callback runs on a background thread.
     * `getBuddyListV2` categories only carry uids; nicknames/uin come from the profile service.
     */
    fun loadFriends(callback: (List<Friend>) -> Unit) {
        val svc = runCatching { KernelServiceUtil.a() }.getOrNull()
        if (svc == null) {
            callback(emptyList())
            return
        }
        runCatching {
            svc.getBuddyListV2(true, BuddyListReqType.KNOMAL, object : IBuddyListCallback {
                override fun onResult(code: Int, msg: String?, data: ArrayList<BuddyListCategory>?) {
                    val list = runCatching { buildFriends(data) }.getOrDefault(emptyList())
                    if (code != 0) Utils.log("bot: getBuddyListV2 code=$code msg=$msg")
                    callback(list)
                }
            })
        }.onFailure {
            Utils.log("bot: loadFriends failed: $it")
            callback(emptyList())
        }
    }

    private fun buildFriends(data: ArrayList<BuddyListCategory>?): List<Friend> {
        val uids = ArrayList<String>()
        val seen = HashSet<String>()
        data?.forEach { cat ->
            cat.buddyUids?.forEach { uid -> if (seen.add(uid)) uids.add(uid) }
        }
        if (uids.isEmpty()) return emptyList()
        val info = runCatching {
            KernelServiceUtil.d()?.getCoreAndBaseInfo("bot_list", uids)
        }.getOrNull()
        val out = ArrayList<Friend>(uids.size)
        uids.forEach { uid ->
            val u = info?.get(uid)
            val ci = runCatching { u?.coreInfo }.getOrNull()
            val uin = runCatching { u?.uin ?: 0L }.getOrDefault(0L).let {
                if (it != 0L) it else KernelBridge.uinOf(uid)
            }
            val nick = runCatching { ci?.nick }.getOrNull().orEmpty().trim()
            val remark = runCatching { ci?.remark }.getOrNull().orEmpty().trim()
            val name = remark.ifEmpty { nick }.ifEmpty { uin.toString() }
            out.add(Friend(uin, uid, name))
        }
        return out.sortedBy { it.name }
    }

    // ── groups (群聊列表) ───────────────────────────────────────────────────────

    /**
     * Load joined groups via the kernel. Two paths, because the kernel build differs:
     *  - `getGroupList` callback usually carries only a status code; the actual list is pushed to
     *    the group listener as `onGroupListUpdate(REFRESHALL/GETALL, ArrayList<GroupSimpleInfo>)`
     *    (this is exactly how the watch's own ContactRepo loads its 群聊 list);
     *  - some builds put a JSON string in the callback message instead.
     * We register a temporary listener for the push and also parse the callback text, then fall
     * back to the last successful list cached on disk when offline.
     */
    fun loadGroups(callback: (List<Group>) -> Unit) {
        val svc = runCatching { KernelServiceUtil.b() }.getOrNull()
        if (svc == null) {
            callback(cachedGroups())
            return
        }
        Thread {
            try {
                val merged = LinkedHashMap<Long, Group>()
                val pushed = CountDownLatch(1)
            val listener = java.lang.reflect.Proxy.newProxyInstance(
                IKernelGroupListener::class.java.classLoader,
                arrayOf(IKernelGroupListener::class.java),
            ) { _, method, args ->
                if (method.name == "onGroupListUpdate") {
                    runCatching {
                        val type = args?.getOrNull(0)?.toString().orEmpty()
                        @Suppress("UNCHECKED_CAST")
                        val list = args?.getOrNull(1) as? List<GroupSimpleInfo> ?: emptyList()
                        val full = type.contains("GETALL") || type.contains("REFRESHALL")
                        synchronized(merged) {
                            if (full) merged.clear()
                            list.forEach { g ->
                                val code = g.groupCode
                                if (code == 0L) return@forEach
                                if (type.contains("REMOVE")) {
                                    merged.remove(code)
                                } else {
                                    val remark = g.remarkName.orEmpty().trim()
                                    val name = remark.ifEmpty { g.groupName.orEmpty().trim() }
                                    merged[code] = Group(code, name.ifEmpty { code.toString() })
                                }
                            }
                            if (merged.isNotEmpty() || full) pushed.countDown()
                        }
                        Utils.log("bot: onGroupListUpdate type=$type size=${list.size} total=${merged.size}")
                    }.onFailure { Utils.log("bot: onGroupListUpdate failed: $it") }
                }
                null
            } as IKernelGroupListener

            var added = false
            runCatching {
                svc.m(listener)
                added = true
            }.onFailure { Utils.log("bot: add group listener failed: $it") }

            var parsed: List<Group> = emptyList()
            val cbLatch = CountDownLatch(1)
            var code = -1
            var errMsg = ""
            runCatching {
                svc.getGroupList(true, object : IOperateCallback {
                    override fun onResult(c: Int, m: String?) {
                        code = c
                        errMsg = m.orEmpty()
                        merged.let { synchronized(it) { parseGroups(m).forEach { g -> it[g.code] = g } } }
                        cbLatch.countDown()
                    }
                })
            }.onFailure {
                Utils.log("bot: getGroupList failed: $it")
                cbLatch.countDown()
            }
            runCatching { cbLatch.await(10, TimeUnit.SECONDS) }
            val immediate = synchronized(merged) { merged.values.toList() }
            if (immediate.isEmpty()) {
                // callback 里没有 JSON：等内核把全量群列表推给监听器
                runCatching { pushed.await(8, TimeUnit.SECONDS) }
            } else {
                // 已有回调数据也稍等一下推送，合并更完整
                runCatching { pushed.await(1, TimeUnit.SECONDS) }
            }
            val result = synchronized(merged) { merged.values.sortedBy { it.name } }
            if (added) runCatching { svc.u(listener) }
                Utils.log("bot: loadGroups code=$code reply=${errMsg.take(80)} total=${result.size}")
                if (result.isNotEmpty()) writeGroupCache(result)
                callback(result.ifEmpty { cachedGroups() })
            } catch (t: Throwable) {
                Utils.log("bot: loadGroups crashed: $t")
                callback(cachedGroups())
            }
        }.apply {
            isDaemon = true
            name = "bot-groups"
        }.start()
    }

    private fun groupCacheFile(): java.io.File =
        java.io.File(Utils.application.filesDir, "qqmax_bot/groups.json").apply { parentFile?.mkdirs() }

    private fun writeGroupCache(list: List<Group>) {
        runCatching {
            val arr = JSONArray()
            list.forEach { g -> arr.put(JSONObject().put("code", g.code).put("name", g.name)) }
            groupCacheFile().writeText(arr.toString())
        }.onFailure { Utils.log("bot: group cache write failed: $it") }
    }

    private fun cachedGroups(): List<Group> {
        return runCatching {
            val f = groupCacheFile()
            if (!f.exists()) return emptyList()
            val arr = JSONArray(f.readText())
            val out = ArrayList<Group>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val code = o.optLong("code")
                if (code != 0L) out.add(Group(code, o.optString("name").ifBlank { code.toString() }))
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun parseGroups(raw: String?): List<Group> {
        if (raw.isNullOrBlank()) return emptyList()
        val root = runCatching { JSONTokener(raw).nextValue() }.getOrNull() ?: return emptyList()
        val out = LinkedHashMap<Long, Group>()
        walkGroups(root, out, 0)
        return out.values.sortedBy { it.name }
    }

    private fun walkGroups(node: Any?, out: MutableMap<Long, Group>, depth: Int) {
        if (node == null || depth > 12) return
        when (node) {
            is JSONObject -> {
                val code = firstLong(node, "groupCode", "groupUin", "groupId", "gcode", "groupcode")
                if (code != 0L) {
                    val name = firstString(node, "groupName", "groupname", "name", "groupRemark")
                    out.putIfAbsent(code, Group(code, name.ifBlank { code.toString() }))
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = node.opt(k)
                    if (v is JSONObject || v is JSONArray) {
                        walkGroups(v, out, depth + 1)
                    } else if (v is String && v.length > 1 && v.length < 500_000 &&
                        (v.startsWith("{") || v.startsWith("["))
                    ) {
                        val sub = runCatching { JSONTokener(v).nextValue() }.getOrNull()
                        if (sub != null) walkGroups(sub, out, depth + 1)
                    }
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) walkGroups(node.opt(i), out, depth + 1)
            }
            is String -> {
                val t = node.trim()
                if (t.length > 1 && t.length < 500_000 && (t.startsWith("{") || t.startsWith("["))) {
                    val sub = runCatching { JSONTokener(t).nextValue() }.getOrNull()
                    if (sub != null) walkGroups(sub, out, depth + 1)
                }
            }
        }
    }

    private fun firstLong(o: JSONObject, vararg keys: String): Long {
        for (k in keys) {
            if (!o.has(k)) continue
            val v = o.opt(k)
            when (v) {
                is Number -> return v.toLong()
                is String -> v.trim().toLongOrNull()?.let { return it }
            }
        }
        return 0L
    }

    private fun firstString(o: JSONObject, vararg keys: String): String {
        for (k in keys) {
            val v = o.optString(k)
            if (v.isNotBlank()) return v.trim()
        }
        return ""
    }

    // ── group members (for @mentions) ───────────────────────────────────────────

    private class CacheEntry(val at: Long, val list: List<Member>)

    private val memberCache = ConcurrentHashMap<Long, CacheEntry>()
    private const val MEMBER_TTL_MS = 5 * 60_000L

    /** Group members (cached for a few minutes). Blocking; call from a worker thread. */
    fun members(groupUin: Long, force: Boolean = false): List<Member> {
        if (groupUin == 0L) return emptyList()
        val now = System.currentTimeMillis()
        memberCache[groupUin]?.let { if (!force && now - it.at < MEMBER_TTL_MS) return it.list }
        val svc = runCatching { KernelServiceUtil.b() }.getOrNull() ?: return emptyList()
        val latch = CountDownLatch(1)
        var list: List<Member> = emptyList()
        runCatching {
            svc.getAllMemberList(groupUin, force, object : IGroupMemberListCallback {
                override fun onResult(code: Int, msg: String?, result: GroupMemberListResult?) {
                    runCatching {
                        val infos = result?.infos
                        if (infos != null) {
                            val out = ArrayList<Member>(infos.size)
                            infos.values.forEach { m: MemberInfo ->
                                val uid = m.uid.orEmpty()
                                val uin = m.uin
                                val card = m.cardName.orEmpty().trim()
                                val nick = m.nick.orEmpty().trim()
                                out.add(Member(uid, uin, card.ifEmpty { nick }.ifEmpty { uin.toString() }, card))
                            }
                            list = out
                        }
                    }
                    latch.countDown()
                }
            })
        }.onFailure {
            Utils.log("bot: getAllMemberList failed: $it")
            latch.countDown()
        }
        runCatching { latch.await(8, TimeUnit.SECONDS) }
        if (list.isNotEmpty()) memberCache[groupUin] = CacheEntry(now, list)
        return list
    }

    /** Resolve a display name (@名字) to an @ element target in a group. */
    fun atTarget(groupUin: Long, rawName: String): AtTarget? {
        val name = rawName.trim().trimStart('@').trim()
        if (name.isEmpty()) return null
        if (name == "全体成员" || name == "全体" || name == "所有人" || name.equals("all", true)) {
            return AtTarget("", "@全体成员", 1)
        }
        if (groupUin == 0L) return null
        val list = members(groupUin)
        if (list.isEmpty()) return null
        val exact = list.firstOrNull { m ->
            m.card == name || m.name == name || m.uid == name || (m.uin != 0L && m.uin.toString() == name)
        }
        val hit = exact ?: list.firstOrNull { m ->
            m.card.contains(name) || m.name.contains(name)
        }
        if (hit == null) return null
        val shown = hit.card.ifEmpty { hit.name }
        return AtTarget(hit.uid, "@$shown", 2)
    }
}
