package momoi.mod.qqpro.bot.ui

import android.app.Activity
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import momoi.mod.qqpro.StringPref
import momoi.mod.qqpro.bot.BotConfig
import momoi.mod.qqpro.bot.BotContacts
import momoi.mod.qqpro.lib.FILL
import momoi.mod.qqpro.lib.SwipeBackLayout
import momoi.mod.qqpro.lib.WRAP
import momoi.mod.qqpro.lib.dp
import momoi.mod.qqpro.lib.material.M3
import momoi.mod.qqpro.lib.material.M3ListItem
import momoi.mod.qqpro.lib.material.M3Switch
import momoi.mod.qqpro.lib.material.expressive.Expressive
import momoi.mod.qqpro.lib.material.expressive.ExpressiveButtonGroup

/**
 * 白/黑名单选择页，数据来自当前登录 QQ 的通讯录与群聊列表。
 *
 * 先选「白名单 / 黑名单」，再选「好友 / 群聊」，每一行一个开关：打开即把该 QQ 号/群号写进对应名单，
 * 关闭即移除。名单本身还是存回 BotConfig 里那四个逗号分隔的字符串，所以手填与列表选择完全互通。
 */
class BotListActivity : Activity() {

    private data class Row(val id: Long, val name: String, val sub: String)

    private var mode = 0      // 0 = 白名单, 1 = 黑名单
    private var type = 0      // 0 = 好友, 1 = 群聊

    private var friends: List<BotContacts.Friend> = emptyList()
    private var groups: List<BotContacts.Group> = emptyList()
    private var friendsLoaded = false
    private var groupsLoaded = false
    private var friendsLoading = false
    private var groupsLoading = false

    private lateinit var modeGroup: ExpressiveButtonGroup
    private lateinit var typeGroup: ExpressiveButtonGroup
    private lateinit var infoText: TextView
    private lateinit var statusText: TextView
    private lateinit var adapter: RowAdapter
    private var query: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(M3.surface))

        val scroll = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(M3.surface)
            setPadding(18.dp, 16.dp, 18.dp, 24.dp)
        }

        scroll.addView(TextView(this).apply {
            text = "黑白名单"
            Expressive.centered(this, Expressive.headlineSmall)
        })
        scroll.addView(TextView(this).apply {
            text = "从 QQ 通讯录与群聊列表直接开关添加"
            Expressive.centered(this, Expressive.bodyMedium, M3.onSurfaceVariant)
        })

        modeGroup = ExpressiveButtonGroup(this)
            .add("白名单", selected = mode == 0) { mode = 0; modeGroup.setSelected(0); refresh() }
            .add("黑名单", selected = mode == 1) { mode = 1; modeGroup.setSelected(1); refresh() }
        scroll.addView(modeGroup, params(top = 12.dp))

        typeGroup = ExpressiveButtonGroup(this)
            .add("好友", selected = type == 0) { type = 0; typeGroup.setSelected(0); refresh() }
            .add("群聊", selected = type == 1) { type = 1; typeGroup.setSelected(1); refresh() }
        scroll.addView(typeGroup, params(top = 8.dp))

        infoText = TextView(this).apply {
            Expressive.text(this, Expressive.labelMedium, M3.onSurfaceVariant)
            setPadding(2.dp, 10.dp, 2.dp, 0)
        }
        scroll.addView(infoText, params())

        scroll.addView(EditText(this).apply {
            hint = "搜索名字或号码"
            setHintTextColor(M3.hint)
            setTextColor(M3.onSurface)
            textSize = 13f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            setBackgroundColor(M3.surfaceContainerHigh)
            setPadding(10.dp, 8.dp, 10.dp, 8.dp)
            doAfterTextChanged { editable ->
                query = editable?.toString().orEmpty()
                render()
            }
        }, params(top = 8.dp))

        statusText = TextView(this).apply {
            Expressive.text(this, Expressive.bodyMedium, M3.onSurfaceVariant)
            setPadding(2.dp, 12.dp, 2.dp, 6.dp)
            text = "选择上方类别后加载列表"
        }
        scroll.addView(statusText, params())

        adapter = RowAdapter()
        val rv = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@BotListActivity)
            adapter = this@BotListActivity.adapter
            setBackgroundColor(M3.surface)
            layoutParams = LinearLayout.LayoutParams(FILL, WRAP)
        }
        scroll.addView(rv, params())

        val holder = android.widget.ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(M3.surface)
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(scroll, android.widget.FrameLayout.LayoutParams(FILL, WRAP))
        }
        val swipe = SwipeBackLayout(this).apply {
            setBackgroundColor(M3.surface)
            addView(holder, LinearLayout.LayoutParams(FILL, FILL))
            ignoreDisableSetting = true
            onSwipeBack = { finish() }
        }
        setContentView(swipe)

        updateInfo()
        refresh()
    }

    private fun params(top: Int = 0) = LinearLayout.LayoutParams(FILL, WRAP).apply { topMargin = top }

    private fun prefForCurrent(): StringPref = when {
        type == 0 && mode == 0 -> BotConfig.allowUsers
        type == 0 -> BotConfig.blockUsers
        mode == 0 -> BotConfig.allowGroups
        else -> BotConfig.blockGroups
    }

    private fun updateInfo() {
        val allowU = BotConfig.ids(BotConfig.allowUsers.value).size
        val allowG = BotConfig.ids(BotConfig.allowGroups.value).size
        val blockU = BotConfig.ids(BotConfig.blockUsers.value).size
        val blockG = BotConfig.ids(BotConfig.blockGroups.value).size
        infoText.text = "白名单：好友 $allowU · 群 $allowG    黑名单：好友 $blockU · 群 $blockG"
        val what = if (mode == 0) "白名单" else "黑名单"
        val kind = if (type == 0) "好友" else "群聊"
        statusText.text = if (mode == 0) {
            "打开开关把${kind}加入$what（白名单名单都为空时表示全部放行）"
        } else {
            "打开开关把${kind}加入$what（黑名单优先于白名单）"
        }
    }

    private fun refresh() {
        updateInfo()
        if (type == 0) {
            if (friendsLoaded) {
                render()
            } else if (!friendsLoading) {
                friendsLoading = true
                statusText.text = "正在读取通讯录…"
                BotContacts.loadFriends { list ->
                    runOnUiThread {
                        friends = list
                        friendsLoaded = true
                        friendsLoading = false
                        if (type == 0) render()
                    }
                }
            }
        } else {
            if (groupsLoaded) {
                render()
            } else if (!groupsLoading) {
                groupsLoading = true
                statusText.text = "正在读取群聊列表…"
                BotContacts.loadGroups { list ->
                    runOnUiThread {
                        groups = list
                        groupsLoaded = true
                        groupsLoading = false
                        if (type == 1) render()
                    }
                }
            }
        }
    }

    private fun render() {
        val q = query.trim()
        val rows = ArrayList<Row>()
        if (type == 0) {
            friends.forEach { f ->
                if (f.uin == 0L) return@forEach
                if (q.isEmpty() || f.name.contains(q, ignoreCase = true) || f.uin.toString().contains(q)) {
                    rows.add(Row(f.uin, f.name, "QQ ${f.uin}"))
                }
            }
        } else {
            groups.forEach { g ->
                if (q.isEmpty() || g.name.contains(q, ignoreCase = true) || g.code.toString().contains(q)) {
                    rows.add(Row(g.code, g.name, "群号 ${g.code}"))
                }
            }
        }
        adapter.items = rows
        adapter.notifyDataSetChanged()
        if (rows.isEmpty()) {
            val loaded = if (type == 0) friendsLoaded else groupsLoaded
            val raw = if (type == 0) friends else groups
            statusText.text = when {
                !loaded -> statusText.text
                raw.isEmpty() -> if (type == 0) "没有读取到好友（可能需要先在 QQ 里同步通讯录）" else "没有读取到群聊"
                else -> "没有匹配的条目"
            }
        } else {
            updateInfo()
        }
    }

    private inner class RowAdapter : RecyclerView.Adapter<RowAdapter.Holder>() {

        var items: List<Row> = emptyList()

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val item = M3ListItem(this@BotListActivity)
            val sw = M3Switch(this@BotListActivity)
            item.trailing(sw)
            item.layoutParams = RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                RecyclerView.LayoutParams.WRAP_CONTENT,
            )
            return Holder(item, sw)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val row = items[position]
            holder.item.title(row.name).subtitle(row.sub)
            val pref = prefForCurrent()
            holder.sw.setChecked(BotConfig.ids(pref.value).contains(row.id), notify = false)
            holder.sw.onChange = { on ->
                BotConfig.setId(pref, row.id, on)
                updateInfo()
            }
        }

        inner class Holder(val item: M3ListItem, val sw: M3Switch) : RecyclerView.ViewHolder(item)
    }
}
