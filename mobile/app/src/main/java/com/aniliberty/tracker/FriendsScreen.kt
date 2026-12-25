package com.aniliberty.tracker

import android.app.Activity
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.ExecutorService

/** Full-screen Friends view: search by nickname/email, requests, live watching status, and friend's watching list. */
class FriendsScreen(
    private val activity: Activity,
    private val pool: ExecutorService,
    private val getSession: () -> AuthSession?,
    private val setSession: (AuthSession) -> Unit,
    private val getProfile: () -> UserProfile,
    private val getMyWatched: () -> List<WatchedEntry>,
    private val onOpenAnime: (AnimeRelease, Int?) -> Unit,
    private val onAddPlanned: (FriendWatchingItem) -> Unit,
    private val onPendingCountChanged: (Int) -> Unit,
    private val onClose: () -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    val root: ScrollView
    private val content = LinearLayout(activity)

    private lateinit var searchInput: EditText
    private lateinit var myCodeTv: TextView
    private lateinit var myCodeCopyBtn: TextView
    private lateinit var searchRowView: LinearLayout
    private lateinit var myCodeCardView: LinearLayout
    private lateinit var noticeTv: TextView
    private lateinit var listContainer: LinearLayout
    private lateinit var headerTitleTv: TextView
    private lateinit var backBtn: TextView

    private var friendsList: List<FriendProfile> = emptyList()
    private var searchResults: List<FriendProfile> = emptyList()
    private var selectedFriendUid: String? = null
    private var selectedChatFriendUid: String? = null
    private var chatMessages: List<ChatMessage> = emptyList()
    private var chatBusy = false
    private var chatInputView: EditText? = null
    private var chatRenderedFriendUid: String? = null
    private var chatMessagesBox: LinearLayout? = null
    private var lastRenderedChatSig: String = ""
    private var chatPollRunnable: Runnable? = null
    private var friendDetailTab: Int = 0 // 0 = Смотрю, 1 = Общие аниме
    private var busy = false

    val isShown: Boolean get() = root.visibility == View.VISIBLE

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics
    ).toInt()

    private fun rounded(fill: Int, r: Int, stroke: Int? = null, strokeDp: Int = 1) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(r).toFloat()
        if (stroke != null) setStroke(dp(strokeDp), stroke)
    }

    private fun clipRounded(v: View, radiusDp: Int) {
        v.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(radiusDp).toFloat())
            }
        }
        v.clipToOutline = true
    }

    private fun text(t: String, size: Float, color: String, bold: Boolean = false) = TextView(activity).apply {
        text = I18n.t(t)
        textSize = size
        setTextColor(Color.parseColor(color))
        if (bold) setTypeface(null, Typeface.BOLD)
    }

    private fun lp(top: Int = 0, w: Int = ViewGroup.LayoutParams.MATCH_PARENT) =
        LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }

    private fun toast(msg: String) = Toast.makeText(activity, I18n.t(msg), Toast.LENGTH_SHORT).show()

    init {
        root = ScrollView(activity).apply {
            setBackgroundColor(Color.parseColor("#0B0E17"))
            isFillViewport = true
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = true
            visibility = View.GONE
        }
        content.orientation = LinearLayout.VERTICAL
        val basePadH = dp(14)
        content.setPadding(basePadH, dp(12), basePadH, dp(28))
        root.setOnApplyWindowInsetsListener { _, insets ->
            val sysLeft: Int
            val sysRight: Int
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val b = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout()
                )
                sysLeft = b.left
                sysRight = b.right
            } else {
                @Suppress("DEPRECATION")
                sysLeft = insets.systemWindowInsetLeft
                @Suppress("DEPRECATION")
                sysRight = insets.systemWindowInsetRight
            }
            content.setPadding(basePadH + sysLeft, dp(12), basePadH + sysRight, dp(28))
            insets
        }
        root.addView(
            content,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        build()
    }

    private fun build() {
        content.removeAllViews()

        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        backBtn = text("← Назад", 13f, "#DCE6FA", true).apply {
            background = rounded(Color.parseColor("#141A2B"), 999, Color.parseColor("#263252"))
            setPadding(dp(14), dp(7), dp(14), dp(7))
            setOnClickListener {
                if (selectedChatFriendUid != null) {
                    closeChat()
                } else if (selectedFriendUid != null) {
                    selectedFriendUid = null
                    renderList()
                } else {
                    close()
                }
            }
        }
        topRow.addView(backBtn)
        topRow.addView(View(activity), LinearLayout.LayoutParams(0, 0, 1f))
        val refreshBtn = text("↻", 15f, "#22D3EE", true).apply {
            gravity = Gravity.CENTER
            background = rounded(Color.parseColor("#141A2B"), 999, Color.parseColor("#22D3EE"))
            setOnClickListener {
                val cuid = selectedChatFriendUid
                if (cuid != null) loadChatMessages(cuid, silent = false) else refresh(manual = true)
            }
        }
        topRow.addView(refreshBtn, LinearLayout.LayoutParams(dp(36), dp(36)))
        content.addView(topRow, lp())

        headerTitleTv = text("👥 Друзья и активность", 21f, "#F0F6FF", true)
        content.addView(headerTitleTv, lp(12))

        // Own 8-digit friend code card
        myCodeCardView = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Color.parseColor("#111D30"), 12, Color.parseColor("#22D3EE"))
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        myCodeTv = text("Ваш код друга: —", 13f, "#22D3EE", true).apply {
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            minWidth = 0
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        myCodeCopyBtn = text("📋 Копировать", 11.5f, "#DCE6FA").apply {
            isSingleLine = true
            background = rounded(Color.parseColor("#18253D"), 999, Color.parseColor("#22D3EE"))
            setPadding(dp(10), dp(5), dp(10), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                val code = getProfile().friendCode.trim()
                if (FirebaseClient.isValidFriendCode(code)) {
                    val cm = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("Friend Code", code))
                    toast("Код друга скопирован")
                }
            }
        }
        myCodeCardView.addView(myCodeTv)
        myCodeCardView.addView(myCodeCopyBtn)
        content.addView(myCodeCardView, lp(10))

        // Search row
        searchRowView = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        searchInput = EditText(activity).apply {
            hint = I18n.t("8-значный код друга (например: 48291037)")
            setHintTextColor(Color.parseColor("#7886A0"))
            setTextColor(Color.parseColor("#F0F6FF"))
            textSize = 14f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(android.text.InputFilter.LengthFilter(8))
            background = rounded(Color.parseColor("#141A2B"), 999, Color.parseColor("#263252"))
            setPadding(dp(14), dp(9), dp(14), dp(9))
        }
        searchRowView.addView(searchInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val findBtn = text("Найти", 13f, "#0B0E17", true).apply {
            gravity = Gravity.CENTER
            background = rounded(Color.parseColor("#22D3EE"), 999)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener { runSearch() }
        }
        searchRowView.addView(
            findBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            }
        )
        content.addView(searchRowView, lp(10))

        noticeTv = text("", 12.5f, "#4ADE80").apply { visibility = View.GONE }
        content.addView(noticeTv, lp(8))

        listContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        content.addView(listContainer, lp(10))
    }

    private fun setFriendSearchFocusable(enabled: Boolean) {
        if (!::searchInput.isInitialized) return
        if (!enabled) searchInput.clearFocus()
        searchInput.isFocusable = enabled
        searchInput.isFocusableInTouchMode = enabled
    }

    fun show() {
        selectedFriendUid = null
        selectedChatFriendUid = null
        chatRenderedFriendUid = null
        chatMessagesBox = null
        chatInputView = null
        lastRenderedChatSig = ""
        setFriendSearchFocusable(true)
        stopChatPolling()
        root.visibility = View.VISIBLE
        root.scrollTo(0, 0)
        root.animate().cancel()
        root.alpha = 0f
        root.translationY = dp(12).toFloat()
        root.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(200L)
            .setInterpolator(DecelerateInterpolator())
            .start()
        renderList()
        refresh(manual = false)
    }

    fun close() {
        selectedFriendUid = null
        selectedChatFriendUid = null
        chatRenderedFriendUid = null
        chatMessagesBox = null
        chatInputView = null
        lastRenderedChatSig = ""
        setFriendSearchFocusable(false)
        stopChatPolling()
        root.visibility = View.GONE
        onClose()
    }

    private fun openChat(friendUid: String) {
        selectedFriendUid = null
        selectedChatFriendUid = friendUid
        chatRenderedFriendUid = null
        chatMessagesBox = null
        chatInputView = null
        lastRenderedChatSig = ""
        setFriendSearchFocusable(false)
        chatMessages = emptyList()
        noticeTv.visibility = View.GONE
        renderList()
        loadChatMessages(friendUid, silent = false)
        startChatPolling(friendUid)
    }

    private fun closeChat() {
        stopChatPolling()
        selectedChatFriendUid = null
        chatRenderedFriendUid = null
        chatMessagesBox = null
        chatMessages = emptyList()
        chatInputView = null
        lastRenderedChatSig = ""
        setFriendSearchFocusable(true)
        renderList()
    }

    private fun startChatPolling(friendUid: String) {
        stopChatPolling()
        val r = object : Runnable {
            override fun run() {
                if (isShown && selectedChatFriendUid == friendUid) {
                    if (!chatBusy) loadChatMessages(friendUid, silent = true)
                    handler.postDelayed(this, 4_000L)
                }
            }
        }
        chatPollRunnable = r
        handler.postDelayed(r, 4_000L)
    }

    private fun stopChatPolling() {
        chatPollRunnable?.let { handler.removeCallbacks(it) }
        chatPollRunnable = null
    }

    private fun loadChatMessages(friendUid: String, silent: Boolean) {
        val s = getSession() ?: return
        chatBusy = true
        pool.execute {
            val res = FirebaseClient.fetchChatMessages(s, friendUid)
            handler.post {
                chatBusy = false
                if (selectedChatFriendUid != friendUid) return@post
                when (res) {
                    is ApiResult.Ok -> {
                        setSession(res.value.first)
                        chatMessages = res.value.second
                        if (!silent) noticeTv.visibility = View.GONE
                        val draft = chatInputView?.text?.toString().orEmpty()
                        renderChatView(friendUid, draft)
                    }
                    is ApiResult.Err -> {
                        if (!silent) setNotice(res.message, true)
                    }
                }
            }
        }
    }

    private fun sendChatMsg(friendUid: String, rawText: String) {
        val s = getSession() ?: return
        val txt = rawText.trim()
        if (txt.isEmpty()) return
        val pr = getProfile()
        val senderName = pr.nickname.trim().ifEmpty {
            if (FirebaseClient.isValidFriendCode(pr.friendCode)) "ID ${pr.friendCode.trim()}" else "Пользователь"
        }
        chatBusy = true
        chatInputView?.setText("")
        pool.execute {
            val res = FirebaseClient.sendChatMessage(s, friendUid, senderName, txt)
            handler.post {
                chatBusy = false
                if (selectedChatFriendUid != friendUid) return@post
                when (res) {
                    is ApiResult.Ok -> {
                        setSession(res.value.first)
                        chatMessages = chatMessages + res.value.second
                        noticeTv.visibility = View.GONE
                        renderChatView(friendUid, "")
                    }
                    is ApiResult.Err -> {
                        setNotice(res.message, true)
                    }
                }
            }
        }
    }

    private fun populateChatMessages(msgBox: LinearLayout) {
        msgBox.removeAllViews()
        val myUid = getSession()?.userId.orEmpty()
        if (chatMessages.isEmpty()) {
            msgBox.addView(
                text(
                    if (chatBusy) I18n.t("Загрузка сообщений...") else I18n.t("Сообщений пока нет. Напишите первым!"),
                    12.5f,
                    "#8A98B4"
                )
            )
        } else {
            val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
            for (m in chatMessages) {
                val isMine = myUid.isNotEmpty() && m.senderUid == myUid
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = if (isMine) Gravity.END else Gravity.START
                }
                val bubble = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(
                        Color.parseColor(if (isMine) "#103E54" else "#161E32"),
                        12,
                        Color.parseColor(if (isMine) "#22D3EE" else "#303E5C")
                    )
                    setPadding(dp(10), dp(7), dp(10), dp(7))
                }
                bubble.addView(text(m.text, 13.5f, "#F0F6FF"))
                if (m.createdAt > 0L) {
                    bubble.addView(text(fmt.format(java.util.Date(normalizeTimestampMs(m.createdAt))), 10f, "#94A3B8"))
                }
                val maxW = (activity.resources.displayMetrics.widthPixels * 0.72f).toInt()
                bubble.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                (bubble.getChildAt(0) as? TextView)?.maxWidth = maxW
                row.addView(bubble)
                msgBox.addView(row, lp(6))
            }
        }
        I18n.applyToViewTree(msgBox)
    }

    private fun renderChatView(friendUid: String, draft: String) {
        val friend = friendsList.firstOrNull { it.uid == friendUid }
        backBtn.text = I18n.t("← К друзьям")
        headerTitleTv.text = "💬 ${friend?.displayName() ?: "Чат"}"
        myCodeCardView.visibility = View.GONE
        searchRowView.visibility = View.GONE
        setFriendSearchFocusable(false)

        val sig = "$chatBusy|${chatMessages.size}|${chatMessages.lastOrNull()?.id.orEmpty()}|${chatMessages.lastOrNull()?.createdAt ?: 0L}"
        val existingBox = chatMessagesBox
        val existingInput = chatInputView
        if (chatRenderedFriendUid == friendUid
            && existingBox != null
            && existingInput != null
            && existingBox.parent != null
            && existingInput.parent != null
        ) {
            if (sig != lastRenderedChatSig) {
                populateChatMessages(existingBox)
                lastRenderedChatSig = sig
            }
            return
        }

        listContainer.removeAllViews()

        val msgBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.parseColor("#0F1524"), 14, Color.parseColor("#263252"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        chatMessagesBox = msgBox
        populateChatMessages(msgBox)
        lastRenderedChatSig = sig
        listContainer.addView(msgBox, lp(4))

        val inputRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val input = EditText(activity).apply {
            hint = I18n.t("Напишите сообщение...")
            setHintTextColor(Color.parseColor("#7886A0"))
            setTextColor(Color.parseColor("#F0F6FF"))
            textSize = 14f
            maxLines = 3
            background = rounded(Color.parseColor("#141A2B"), 16, Color.parseColor("#263252"))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setText(draft)
            setSelection(draft.length)
        }
        chatInputView = input
        inputRow.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val sendBtn = text("Отправить", 12.5f, "#0B0E17", true).apply {
            gravity = Gravity.CENTER
            background = rounded(Color.parseColor("#22D3EE"), 999)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setOnClickListener { sendChatMsg(friendUid, input.text.toString()) }
        }
        inputRow.addView(
            sendBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            }
        )
        listContainer.addView(inputRow, lp(10))
        chatRenderedFriendUid = friendUid
        I18n.applyToViewTree(content)
    }

    fun refreshSilentBackground() {
        val s = getSession() ?: return
        pool.execute {
            val res = FirebaseClient.fetchFriendsList(s)
            handler.post {
                if (res is ApiResult.Ok) {
                    setSession(res.value.first)
                    friendsList = res.value.second
                    onPendingCountChanged(friendsList.count { it.status == "pending_in" })
                    if (isShown) renderList()
                }
            }
        }
    }

    fun refresh(manual: Boolean) {
        val s = getSession() ?: run {
            if (manual) toast("Войдите в аккаунт")
            return
        }
        if (busy) return
        busy = true
        if (manual) setNotice(I18n.t("Обновление списка друзей..."), false)
        pool.execute {
            val res = FirebaseClient.fetchFriendsList(s)
            handler.post {
                busy = false
                when (res) {
                    is ApiResult.Ok -> {
                        setSession(res.value.first)
                        friendsList = res.value.second
                        onPendingCountChanged(friendsList.count { it.status == "pending_in" })
                        if (manual) setNotice(I18n.t("Список друзей обновлён"), false) else noticeTv.visibility = View.GONE
                        renderList()
                    }
                    is ApiResult.Err -> {
                        if (manual) setNotice(res.message, true)
                    }
                }
            }
        }
    }

    private fun runSearch() {
        val s = getSession() ?: run { toast("Войдите в аккаунт"); return }
        val q = searchInput.text.toString().trim()
        if (q.isEmpty()) {
            searchResults = emptyList()
            noticeTv.visibility = View.GONE
            renderList()
            return
        }
        busy = true
        setNotice(I18n.t("Поиск пользователей..."), false)
        pool.execute {
            val res = FirebaseClient.searchUsersForFriends(s, q)
            handler.post {
                busy = false
                when (res) {
                    is ApiResult.Ok -> {
                        setSession(res.value.first)
                        searchResults = res.value.second
                        if (searchResults.isEmpty()) {
                            setNotice(I18n.t("Пользователи не найдены"), true)
                        } else {
                            noticeTv.visibility = View.GONE
                        }
                        renderList()
                    }
                    is ApiResult.Err -> setNotice(res.message, true)
                }
            }
        }
    }

    private fun runAction(targetUid: String, action: String) {
        val s = getSession() ?: return
        busy = true
        pool.execute {
            val res = when (action) {
                "send" -> FirebaseClient.sendFriendRequest(s, targetUid)
                "accept" -> FirebaseClient.acceptFriendRequest(s, targetUid)
                else -> FirebaseClient.removeFriendOrRequest(s, targetUid)
            }
            handler.post {
                busy = false
                when (res) {
                    is ApiResult.Ok -> {
                        setSession(res.value)
                        val msg = when (action) {
                            "send" -> I18n.t("Заявка в друзья отправлена!")
                            "accept" -> I18n.t("Заявка принята!")
                            else -> I18n.t("Удалено из списка друзей")
                        }
                        setNotice(msg, false)
                        refresh(manual = false)
                    }
                    is ApiResult.Err -> setNotice(res.message, true)
                }
            }
        }
    }

    private fun setNotice(msg: String, isErr: Boolean) {
        noticeTv.text = I18n.t(msg)
        noticeTv.setTextColor(Color.parseColor(if (isErr) "#F87171" else "#4ADE80"))
        noticeTv.visibility = View.VISIBLE
    }

    private fun renderList() {
        val chatUid = selectedChatFriendUid
        if (chatUid != null) {
            renderChatView(chatUid, chatInputView?.text?.toString().orEmpty())
            return
        }
        chatRenderedFriendUid = null
        chatMessagesBox = null
        chatInputView = null
        lastRenderedChatSig = ""
        setFriendSearchFocusable(true)
        myCodeCardView.visibility = View.VISIBLE
        searchRowView.visibility = View.VISIBLE
        val myFc = getProfile().friendCode.trim()
        if (FirebaseClient.isValidFriendCode(myFc)) {
            myCodeTv.text = I18n.t("Ваш код друга: $myFc")
            myCodeCopyBtn.visibility = View.VISIBLE
        } else {
            myCodeTv.text = I18n.t("Ваш код друга: генерируется...")
            myCodeCopyBtn.visibility = View.GONE
        }

        listContainer.removeAllViews()
        val selUid = selectedFriendUid
        if (selUid != null) {
            val friend = friendsList.firstOrNull { it.uid == selUid }
            if (friend != null) {
                backBtn.text = I18n.t("← К друзьям")
                val crown = if (friend.isPremium) " 👑" else ""
                headerTitleTv.text = if (I18n.isEn()) "List: ${friend.displayName()}$crown" else "Список: ${friend.displayName()}$crown"
                renderFriendWatchingList(friend)
                return
            } else {
                selectedFriendUid = null
            }
        }

        backBtn.text = I18n.t("← Назад")
        headerTitleTv.text = I18n.t("👥 Друзья и активность")

        // 1. Search Results
        if (searchResults.isNotEmpty()) {
            listContainer.addView(text("🔎 Результаты поиска", 13.5f, "#22D3EE", true), lp(4))
            for (u in searchResults) {
                listContainer.addView(buildSearchRow(u), lp(8))
            }
        }

        // 2. Incoming Requests
        val incoming = friendsList.filter { it.status == "pending_in" }
        if (incoming.isNotEmpty()) {
            listContainer.addView(text("📩 Входящие заявки (${incoming.size})", 13.5f, "#4ADE80", true), lp(12))
            for (f in incoming) {
                listContainer.addView(buildIncomingRow(f), lp(8))
            }
        }

        // 3. Accepted Friends
        val accepted = friendsList.filter { it.status == "accepted" }
        listContainer.addView(text("✦ Мои друзья (${accepted.size})", 14f, "#F0F6FF", true), lp(14))
        if (accepted.isEmpty()) {
            listContainer.addView(
                text("У вас пока нет друзей. Введите 8-значный код друга выше!", 13f, "#8A98B4"),
                lp(8)
            )
        } else {
            for ((idx, f) in accepted.withIndex()) {
                val card = buildAcceptedCard(f)
                listContainer.addView(card, lp(10))
                animateCardIn(card, idx)
            }
        }

        // 4. Outgoing Requests
        val outgoing = friendsList.filter { it.status == "pending_out" }
        if (outgoing.isNotEmpty()) {
            listContainer.addView(text("⏳ Исходящие заявки (${outgoing.size})", 13f, "#8A98B4", true), lp(14))
            for (f in outgoing) {
                listContainer.addView(buildOutgoingRow(f), lp(6))
            }
        }
        I18n.applyToViewTree(content)
    }

    private fun animateCardIn(v: View, idx: Int) {
        v.alpha = 0f
        v.translationY = dp(8).toFloat()
        v.animate()
            .alpha(1f)
            .translationY(0f)
            .setStartDelay((idx.coerceAtMost(6) * 28).toLong())
            .setDuration(200L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun buildAvatar(f: FriendProfile, sizeDp: Int, borderHex: String): View {
        val box = AnimatedFrameContainer(activity, 15).apply {
            setFrameStyle(f.avatarFrame, f.isPremium, Color.parseColor(borderHex))
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp + 4), dp(sizeDp + 4)).apply { marginEnd = dp(10) }
        }
        val iv = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(Color.parseColor("#1D2640"), 12)
            clipRounded(this, 12)
            val bmp = ProfileStore.decodeAvatar(f.avatarB64)
            if (bmp != null) setImageBitmap(bmp) else setImageResource(R.drawable.ic_header_logo)
        }
        box.addView(
            iv,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        return box
    }

    private fun buildSearchRow(u: FriendProfile): LinearLayout {
        val existing = friendsList.firstOrNull { it.uid == u.uid }?.status
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Color.parseColor("#141A2B"), 14, Color.parseColor("#263252"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            addView(buildAvatar(u, 40, if (u.isPremium) "#9B51E0" else "#22D3EE"))
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val crown = if (u.isPremium) " 👑" else ""
            col.addView(text("${u.displayName()}$crown", 14f, "#F0F6FF", true).apply {
                isSingleLine = true; ellipsize = TextUtils.TruncateAt.END
            })
            if (FirebaseClient.isValidFriendCode(u.friendCode)) {
                col.addView(text("ID: ${u.friendCode}", 11.5f, "#8A98B4").apply {
                    isSingleLine = true; ellipsize = TextUtils.TruncateAt.END
                })
            }
            addView(col)
            when (existing) {
                "accepted" -> addView(text("✓ Друг", 12f, "#4ADE80", true))
                "pending_out" -> addView(text("⏳ Отправлено", 11.5f, "#8A98B4"))
                "pending_in" -> addView(text("Принять", 12f, "#0B0E17", true).apply {
                    background = rounded(Color.parseColor("#4ADE80"), 999)
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    setOnClickListener { runAction(u.uid, "accept") }
                })
                else -> addView(text("+ Добавить", 12f, "#0B0E17", true).apply {
                    background = rounded(Color.parseColor("#22D3EE"), 999)
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    setOnClickListener { runAction(u.uid, "send") }
                })
            }
        }
    }

    private fun buildIncomingRow(f: FriendProfile): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.parseColor("#141A2B"), 14, Color.parseColor("#4ADE80"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            val top = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(buildAvatar(f, 40, "#4ADE80"))
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val crown = if (f.isPremium) " 👑" else ""
            col.addView(text("${f.displayName()}$crown", 14.5f, "#F0F6FF", true))
            if (FirebaseClient.isValidFriendCode(f.friendCode)) col.addView(text("ID: ${f.friendCode}", 11.5f, "#8A98B4"))
            top.addView(col)
            addView(top)

            val btns = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = lp(8)
            }
            btns.addView(text("Принять", 12.5f, "#0B0E17", true).apply {
                gravity = Gravity.CENTER
                background = rounded(Color.parseColor("#4ADE80"), 999)
                setPadding(dp(12), dp(7), dp(12), dp(7))
                setOnClickListener { runAction(f.uid, "accept") }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
            btns.addView(text("Отклонить", 12.5f, "#F87171", true).apply {
                gravity = Gravity.CENTER
                background = rounded(Color.parseColor("#2D1824"), 999, Color.parseColor("#5C2D3A"))
                setPadding(dp(12), dp(7), dp(12), dp(7))
                setOnClickListener { runAction(f.uid, "remove") }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
            addView(btns)
        }
    }

    private fun buildOutgoingRow(f: FriendProfile): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Color.parseColor("#141A2B"), 12, Color.parseColor("#263252"))
            setPadding(dp(12), dp(9), dp(12), dp(9))
            addView(text(f.displayName(), 13.5f, "#DCE6FA").apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(text("Отменить", 11.5f, "#F87171").apply {
                background = rounded(Color.parseColor("#2D1824"), 999)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                setOnClickListener { runAction(f.uid, "remove") }
            })
        }
    }

    private fun buildAcceptedCard(f: FriendProfile): LinearLayout {
        val online = f.isOnlineRecently()
        val borderHex = when {
            f.isPremium -> "#9B51E0"
            else -> "#263252"
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.parseColor("#141A2B"), 16, Color.parseColor(borderHex))
            setPadding(dp(12), dp(12), dp(12), dp(12))

            // Top profile row
            val top = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(buildAvatar(f, 46, borderHex))
            val infoCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val crown = if (f.isPremium) " 👑" else ""
            infoCol.addView(text("${f.displayName()}$crown", 15f, "#F0F6FF", true).apply {
                isSingleLine = true; ellipsize = TextUtils.TruncateAt.END
            })
            val statusTxt = if (online) I18n.t("● В сети") else I18n.t("● Не в сети")
            infoCol.addView(text(statusTxt, 11.5f, if (online) "#4ADE80" else "#7E8DA8"))
            top.addView(infoCol)
            addView(top)

            // Current watching sub-card temporarily hidden.

            // Action buttons row
            val actions = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val chatBtn = text("💬 Чат", 12f, "#4ADE80", true).apply {
                gravity = Gravity.CENTER
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                minWidth = 0
                background = rounded(Color.parseColor("#102422"), 999, Color.parseColor("#4ADE80"))
                setPadding(dp(10), dp(7), dp(10), dp(7))
                setOnClickListener { openChat(f.uid) }
            }
            val listBtn = text("📋 Список (${f.watchingList.size})", 12f, "#22D3EE", true).apply {
                gravity = Gravity.CENTER
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                minWidth = 0
                background = rounded(Color.parseColor("#102436"), 999, Color.parseColor("#22D3EE"))
                setPadding(dp(10), dp(7), dp(10), dp(7))
                setOnClickListener {
                    selectedFriendUid = f.uid
                    friendDetailTab = 0
                    renderList()
                }
            }
            val removeBtn = text("Удалить", 11.5f, "#F87171").apply {
                gravity = Gravity.CENTER
                isSingleLine = true
                background = rounded(Color.parseColor("#2D1824"), 999, Color.parseColor("#5C2D3A"))
                setPadding(dp(10), dp(7), dp(10), dp(7))
                setOnClickListener { runAction(f.uid, "remove") }
            }
            actions.addView(chatBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
            actions.addView(listBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
            actions.addView(removeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(actions, lp(10))
        }
    }

    private fun renderFriendWatchingList(friend: FriendProfile) {
        val myWatched = getMyWatched()
        val common = ArrayList<Pair<WatchedEntry, WatchedEntry>>()
        for (fe in friend.allEntries) {
            val fKey = Storage.normalizeTitleKey(fe.title)
            val fSh = fe.shikimoriId?.takeIf { it > 0L }
            val match = myWatched.firstOrNull { me ->
                (fSh != null && me.shikimoriId == fSh) ||
                    (fKey.isNotEmpty() && Storage.normalizeTitleKey(me.title) == fKey)
            }
            if (match != null) common.add(match to fe)
        }
        val unionCount = (myWatched.size + friend.allEntries.size - common.size).coerceAtLeast(0)
        val compatPct = if (unionCount > 0) ((common.size * 100.0) / unionCount).toInt() else 0

        // Tab switcher: Смотрю / Общие аниме
        val tabRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tab0 = text("▶ Смотрю (${friend.watchingList.size})", 12.5f, if (friendDetailTab == 0) "#0B0E17" else "#DCE6FA", true).apply {
            gravity = Gravity.CENTER
            background = rounded(
                Color.parseColor(if (friendDetailTab == 0) "#22D3EE" else "#141A2B"),
                999,
                if (friendDetailTab == 0) null else Color.parseColor("#263252")
            )
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener {
                friendDetailTab = 0
                renderList()
            }
        }
        val tab1 = text("✦ Общие аниме (${common.size})", 12.5f, if (friendDetailTab == 1) "#0B0E17" else "#E9D5FF", true).apply {
            gravity = Gravity.CENTER
            background = rounded(
                Color.parseColor(if (friendDetailTab == 1) "#A855F7" else "#141A2B"),
                999,
                if (friendDetailTab == 1) null else Color.parseColor("#263252")
            )
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener {
                friendDetailTab = 1
                renderList()
            }
        }
        tabRow.addView(tab0, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        tabRow.addView(tab1, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
        listContainer.addView(tabRow, lp(4))

        if (friendDetailTab == 1) {
            val summaryCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(Color.parseColor("#18122C"), 14, Color.parseColor("#A855F7"))
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            summaryCard.addView(text("✦ Совпадение вкусов: $compatPct% • Общих тайтлов: ${common.size}", 13.5f, "#E8BEFF", true))
            summaryCard.addView(text("В вашем списке: ${myWatched.size} • У друга: ${friend.allEntries.size}", 11.5f, "#9CAAC4"), lp(3))
            listContainer.addView(summaryCard, lp(10))

            if (common.isEmpty()) {
                listContainer.addView(text("Общих аниме пока не найдено.", 13.5f, "#8A98B4"), lp(10))
                return
            }
            for ((idx, pair) in common.withIndex()) {
                val (me, fe) = pair
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = rounded(Color.parseColor("#141A2B"), 14, Color.parseColor("#263252"))
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                }
                val poster = ImageView(activity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = rounded(Color.parseColor("#1C2438"), 8)
                    clipRounded(this, 8)
                    layoutParams = LinearLayout.LayoutParams(dp(40), dp(56)).apply { marginEnd = dp(10) }
                }
                ImageLoader.loadInto(
                    context = activity,
                    url = me.thumbUrl ?: me.posterUrl,
                    imageView = poster,
                    maxWidthPx = 160,
                    shikimoriId = me.shikimoriId,
                    isThumb = true,
                    title = me.title
                )
                card.addView(poster)

                val col = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    }
                }
                col.addView(text(me.localizedTitle(), 13.5f, "#F0F6FF", true).apply {
                    maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                })
                val myR = if (me.rating in 1..10) "★ ${me.rating}" else "—"
                val frR = if (fe.rating in 1..10) "★ ${fe.rating}" else "—"
                col.addView(text("Вы: $myR  •  ${friend.displayName()}: $frR", 11.5f, "#FACC15"), lp(4))
                card.addView(col)

                val openBtn = text("Открыть", 11.5f, "#0B0E17", true).apply {
                    background = rounded(Color.parseColor("#22D3EE"), 999)
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    setOnClickListener { onOpenAnime(me.toAnimeRelease(), null) }
                }
                card.addView(openBtn)
                listContainer.addView(card, lp(8))
                animateCardIn(card, idx)
            }
            return
        }

        if (friend.watchingList.isEmpty()) {
            listContainer.addView(text("У друга пока нет тайтлов во вкладке «Смотрю».", 13.5f, "#8A98B4"), lp(10))
            return
        }
        for ((idx, item) in friend.watchingList.withIndex()) {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(Color.parseColor("#141A2B"), 14, Color.parseColor("#263252"))
                setPadding(dp(10), dp(10), dp(10), dp(10))
            }
            val poster = ImageView(activity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = rounded(Color.parseColor("#1C2438"), 8)
                clipRounded(this, 8)
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(62)).apply { marginEnd = dp(10) }
            }
            ImageLoader.loadInto(
                context = activity,
                url = item.posterUrl.ifBlank { null },
                imageView = poster,
                maxWidthPx = 180,
                shikimoriId = item.shikimoriId.takeIf { it > 0L },
                isThumb = true,
                title = item.title
            )
            card.addView(poster)

            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            }
            col.addView(text(item.title, 14f, "#F0F6FF", true).apply {
                maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            })
            val epTxt = if (item.episodesTotal > 0) (if (I18n.isEn()) "Ep ${item.currentEpisode} / ${item.episodesTotal}" else "Серия ${item.currentEpisode} / ${item.episodesTotal}") else (if (I18n.isEn()) "Ep ${item.currentEpisode}" else "Серия ${item.currentEpisode}")
            col.addView(text(epTxt, 12f, "#22D3EE"), lp(3))
            card.addView(col)

            val addBtn = text("+ В планах", 12f, "#0B0E17", true).apply {
                background = rounded(Color.parseColor("#22D3EE"), 999)
                setPadding(dp(11), dp(7), dp(11), dp(7))
                setOnClickListener { onAddPlanned(item) }
            }
            card.addView(addBtn)
            listContainer.addView(card, lp(8))
            animateCardIn(card, idx)
        }
    }
}
