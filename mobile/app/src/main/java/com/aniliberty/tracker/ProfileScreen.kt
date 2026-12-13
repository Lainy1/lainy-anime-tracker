package com.aniliberty.tracker

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService

/** Local cache of the user profile (nickname / avatar / subscription) so the UI works offline. */
object ProfileStore {
    private const val PREFS = "lainy_profile"

    fun load(ctx: Context): UserProfile {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return UserProfile(
            nickname = p.getString("nickname", "") ?: "",
            avatarB64 = p.getString("avatar", "") ?: "",
            tier = p.getString("tier", "free") ?: "free",
            expiresAt = p.getLong("expires", 0L),
            permanent = p.getBoolean("permanent", false),
            grantedBy = p.getString("granted_by", "") ?: ""
        )
    }

    fun save(ctx: Context, pr: UserProfile) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("nickname", pr.nickname)
            .putString("avatar", pr.avatarB64)
            .putString("tier", pr.effectiveTier())
            .putLong("expires", pr.expiresAt)
            .putBoolean("permanent", pr.permanent)
            .putString("granted_by", pr.grantedBy)
            .apply()
    }

    fun clear(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }

    fun decodeAvatar(b64: String): Bitmap? {
        if (b64.isBlank()) return null
        return try {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Exception) {
            null
        }
    }

    /** Reads image, center-crops and scales to 256x256, returns JPEG base64 (< ~100KB). */
    fun encodeAvatarFromUri(ctx: Context, uri: Uri): String? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (bounds.outWidth / sample > 1024 && bounds.outHeight / sample > 1024) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val src = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                ?: return null
            val side = minOf(src.width, src.height)
            val cropped = Bitmap.createBitmap(src, (src.width - side) / 2, (src.height - side) / 2, side, side)
            val scaled = Bitmap.createScaledBitmap(cropped, 256, 256, true)
            var quality = 88
            var bytes: ByteArray
            do {
                val bos = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, bos)
                bytes = bos.toByteArray()
                quality -= 12
            } while (bytes.size > 90_000 && quality > 20)
            try { File(ctx.filesDir, "avatar.jpg").writeBytes(bytes) } catch (_: Exception) {}
            Base64.encodeToString(bytes, Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }
}

fun circleOutline(view: View) {
    view.outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(v: View, outline: Outline) {
            outline.setOval(0, 0, v.width, v.height)
        }
    }
    view.clipToOutline = true
}

/** Profile screen: avatar, nickname, plans, payment and admin panel. Built programmatically. */
class ProfileScreen(
    private val activity: Activity,
    private val pool: ExecutorService,
    private val getSession: () -> AuthSession?,
    private val setSession: (AuthSession) -> Unit,
    private val getProfile: () -> UserProfile,
    private val onProfileChanged: (UserProfile) -> Unit,
    private val onClose: () -> Unit,
    private val onAccount: () -> Unit,
    private val pickAvatar: () -> Unit,
    private val getAdmin2FAToken: () -> String?,
    private val clearAdmin2FAToken: () -> Unit,
    private val requestAdmin2FA: (onVerified: (String) -> Unit, onCancelled: () -> Unit) -> Unit
) {
    companion object {
        const val MINIAPP_URL = "https://lainy1.github.io/lainy-anime-tracker/miniapp/"
    }

    private data class Plan(val key: String, val title: String, val price: String, val oldPrice: String?, val badge: String?, val days: Int)

    private val plans = listOf(
        Plan("1m", "1 мес", "150 ₽", null, null, 30),
        Plan("3m", "3 мес", "450 ₽", null, null, 90),
        Plan("6m", "6 мес", "900 ₽", null, null, 180),
        Plan("12m", "1 год", "1 620 ₽", "1 800 ₽", "−10%", 365)
    )

    private val handler = Handler(Looper.getMainLooper())
    val root: ScrollView
    private val content = LinearLayout(activity)

    private lateinit var avatarView: ImageView
    private lateinit var nickEdit: EditText
    private lateinit var emailText: TextView
    private lateinit var tierText: TextView
    private lateinit var expiryText: TextView
    private lateinit var payStatus: TextView
    private lateinit var payBtn: TextView
    private lateinit var checkBtn: TextView
    private lateinit var planRow: LinearLayout
    private var adminBox: LinearLayout? = null
    private var selectedPlan = 3
    private val planCardBgs = ArrayList<GradientDrawable>()
    private val planCardViews = ArrayList<LinearLayout>()
    private var polling = false
    private var pollDeadline = 0L
    private var pollBaseExpiry = 0L
    private var pollBaseTier = "free"
    private var adminDaysIdx = 0 // 0..3 -> 30/90/180/365, 4 = permanent
    private var adminChips = ArrayList<TextView>()

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics
    ).toInt()

    private fun rounded(fill: Int, r: Int, stroke: Int? = null, strokeDp: Int = 1) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(r).toFloat()
        if (stroke != null) setStroke(dp(strokeDp), stroke)
    }

    private fun gradient(r: Int) = GradientDrawable(
        GradientDrawable.Orientation.LEFT_RIGHT,
        intArrayOf(Color.parseColor("#22D3EE"), Color.parseColor("#9B51E0"))
    ).apply { cornerRadius = dp(r).toFloat() }

    private fun clipRounded(view: View, radiusDp: Int) {
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, dp(radiusDp).toFloat())
            }
        }
        view.clipToOutline = true
    }

    private fun toast(msg: String) = Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()

    init {
        root = ScrollView(activity).apply {
            setBackgroundColor(Color.parseColor("#0B0E17"))
            isFillViewport = true
            visibility = View.GONE
        }
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(14), dp(12), dp(14), dp(28))
        root.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        build()
    }

    private fun text(t: String, size: Float, color: String, bold: Boolean = false) = TextView(activity).apply {
        text = t
        textSize = size
        setTextColor(Color.parseColor(color))
        if (bold) setTypeface(null, Typeface.BOLD)
    }

    private fun lp(top: Int = 0, w: Int = ViewGroup.LayoutParams.MATCH_PARENT) =
        LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }

    private fun build() {
        content.removeAllViews()

        val topRow = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        topRow.addView(text("← Назад", 13f, "#DCE6FA", true).apply {
            background = rounded(Color.parseColor("#141A2B"), 999, Color.parseColor("#263252"))
            setPadding(dp(14), dp(7), dp(14), dp(7))
            setOnClickListener { close() }
        })
        topRow.addView(View(activity), LinearLayout.LayoutParams(0, 0, 1f))
        topRow.addView(text("Аккаунт / Облако", 12.5f, "#22D3EE", true).apply {
            background = rounded(Color.parseColor("#141A2B"), 999, Color.parseColor("#22D3EE"))
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setOnClickListener { onAccount() }
        })
        content.addView(topRow, lp())

        content.addView(text("👤 Профиль и подписка", 21f, "#F0F6FF", true), lp(12))

        // Desktop-style user header card: fixed 80dp square avatar (16dp radius) + right column
        val userCard = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Color.parseColor("#141A2B"), 16, Color.parseColor("#9B51E0"))
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        avatarView = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(Color.parseColor("#1D2640"), 16, Color.parseColor("#9B51E0"), 1)
            clipRounded(this, 16)
            setOnClickListener { pickAvatar() }
        }
        userCard.addView(avatarView, LinearLayout.LayoutParams(dp(80), dp(80)).apply {
            marginEnd = dp(12)
        })

        val rightCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        emailText = text("", 12f, "#94A3B8").apply {
            isSingleLine = true
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        rightCol.addView(emailText)

        nickEdit = EditText(activity).apply {
            hint = "Ваш никнейм"
            setHintTextColor(Color.parseColor("#7886A0"))
            setTextColor(Color.parseColor("#F0F6FF"))
            textSize = 14f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            filters = arrayOf(android.text.InputFilter.LengthFilter(24))
            background = rounded(Color.parseColor("#0F1422"), 12, Color.parseColor("#263252"))
            setPadding(dp(10), dp(7), dp(10), dp(7))
        }
        val nickRow = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        nickRow.addView(nickEdit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        nickRow.addView(text("Сохранить", 12f, "#0B0E17", true).apply {
            background = rounded(Color.parseColor("#22D3EE"), 999)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { saveNickname() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) })
        rightCol.addView(nickRow, lp(6))

        rightCol.addView(text("📷 Загрузить аватар", 11.5f, "#DCE6FA").apply {
            background = rounded(Color.parseColor("#0F1422"), 999, Color.parseColor("#263252"))
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener { pickAvatar() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })

        userCard.addView(rightCol)
        content.addView(userCard, lp(12))

        // Subscription info card
        val infoCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.parseColor("#141A2B"), 14, Color.parseColor("#263252"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        tierText = text("", 16f, "#F0F6FF", true)
        expiryText = text("", 12.5f, "#B9C4D7")
        infoCard.addView(tierText)
        infoCard.addView(expiryText, lp(4))
        content.addView(infoCard, lp(12))

        // Plans
        content.addView(text("✦ Подписка Premium (без рекламы в плеере)", 15f, "#F0F6FF", true), lp(16))
        planRow = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        content.addView(planRow, lp(8))
        renderPlans()

        payBtn = text("✨ Оформить / Продлить в Telegram", 14.5f, "#0B0E17", true).apply {
            gravity = Gravity.CENTER
            background = gradient(999)
            setPadding(dp(14), dp(13), dp(14), dp(13))
            setOnClickListener { startPayment() }
        }
        content.addView(payBtn, lp(12))

        checkBtn = text("🔄 Проверить статус подписки", 13.5f, "#22D3EE", true).apply {
            gravity = Gravity.CENTER
            background = rounded(Color.parseColor("#141A2B"), 999, Color.parseColor("#22D3EE"))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setOnClickListener { refresh(manual = true) }
        }
        content.addView(checkBtn, lp(8))
        payStatus = text("", 12.5f, "#94A3B8").apply { gravity = Gravity.CENTER_HORIZONTAL }
        content.addView(payStatus, lp(8))

        adminBox = null
        refreshViews()
    }

    private fun renderPlans() {
        planRow.removeAllViews()
        planCardBgs.clear()
        planCardViews.clear()
        var rowLayout: LinearLayout? = null
        val bgOff = Color.parseColor("#141A2B")
        val bgOn = Color.parseColor("#1A2642")
        val strokeOff = Color.parseColor("#263252")
        val strokeOn = Color.parseColor("#22D3EE")

        for ((i, p) in plans.withIndex()) {
            if (i % 2 == 0) {
                rowLayout = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                planRow.addView(rowLayout, lp(if (i == 0) 0 else 8))
            }
            val sel = i == selectedPlan
            val cardBg = rounded(
                if (sel) bgOn else bgOff, 14,
                if (sel) strokeOn else strokeOff, if (sel) 2 else 1
            )
            planCardBgs.add(cardBg)
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = cardBg
                setPadding(dp(10), dp(10), dp(10), dp(10))
                setOnClickListener { animatePlanSelection(i) }
            }
            planCardViews.add(card)
            card.addView(text(p.title, 14f, "#CBD5E1", true).apply { gravity = Gravity.CENTER })
            if (p.oldPrice != null) {
                card.addView(text(p.oldPrice, 11.5f, "#7E8DA8").apply {
                    paintFlags = paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                    gravity = Gravity.CENTER
                }, lp(2))
            }
            card.addView(text(p.price, 18.5f, "#F0F6FF", true).apply { gravity = Gravity.CENTER }, lp(if (p.oldPrice == null) 4 else 1))
            if (p.badge != null) {
                card.addView(text(p.badge, 11f, "#FFFFFF", true).apply {
                    background = GradientDrawable(
                        GradientDrawable.Orientation.LEFT_RIGHT,
                        intArrayOf(Color.parseColor("#9B51E0"), Color.parseColor("#EC4899"))
                    ).apply { cornerRadius = dp(999).toFloat() }
                    setPadding(dp(8), dp(2), dp(8), dp(2))
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
            }
            // Fixed identical height (120 dp) for all 4 tariff cards in 2x2 grid
            val params = LinearLayout.LayoutParams(0, dp(120), 1f).apply {
                if (i % 2 == 0) marginEnd = dp(4) else marginStart = dp(4)
            }
            rowLayout!!.addView(card, params)
        }
    }

    private fun animatePlanSelection(newIdx: Int) {
        if (newIdx == selectedPlan || newIdx !in planCardBgs.indices) return
        val oldIdx = selectedPlan
        selectedPlan = newIdx
        val bgOff = Color.parseColor("#141A2B")
        val bgOn = Color.parseColor("#1A2642")
        val strokeOff = Color.parseColor("#263252")
        val strokeOn = Color.parseColor("#22D3EE")
        val eval = android.animation.ArgbEvaluator()

        val anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180L
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { va ->
                val f = va.animatedValue as Float
                if (oldIdx in planCardBgs.indices) {
                    val cBg = eval.evaluate(f, bgOn, bgOff) as Int
                    val cSt = eval.evaluate(f, strokeOn, strokeOff) as Int
                    planCardBgs[oldIdx].setColor(cBg)
                    planCardBgs[oldIdx].setStroke(dp(if (f < 0.5f) 2 else 1), cSt)
                }
                val nBg = eval.evaluate(f, bgOff, bgOn) as Int
                val nSt = eval.evaluate(f, strokeOff, strokeOn) as Int
                planCardBgs[newIdx].setColor(nBg)
                planCardBgs[newIdx].setStroke(dp(if (f > 0.5f) 2 else 1), nSt)
            }
        }
        anim.start()

        val card = planCardViews[newIdx]
        card.animate().cancel()
        card.scaleX = 0.97f
        card.scaleY = 0.97f
        card.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180L)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .start()
    }

    private fun fmtDate(sec: Long): String =
        SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(sec * 1000L))

    /** Re-reads profile + session into the widgets. */
    fun refreshViews() {
        if (!::tierText.isInitialized) return
        val s = getSession()
        val pr = getProfile()
        val bmp = ProfileStore.decodeAvatar(pr.avatarB64)
        if (bmp != null) avatarView.setImageBitmap(bmp) else avatarView.setImageResource(R.drawable.ic_header_logo)
        if (!nickEdit.hasFocus()) nickEdit.setText(pr.nickname)
        emailText.text = if (s != null) "Почта: ${s.email}" else "Вы не вошли в аккаунт — войдите, чтобы сохранять профиль в облаке"
        tierText.text = "Тариф: ${pr.tierLabel()}"
        val now = nowUnix()
        expiryText.text = when {
            !pr.isActive(now) -> "Подписка не активна. Premium отключает рекламу перед сериями."
            pr.permanent -> "Действует: навсегда"
            else -> "Действует до ${fmtDate(pr.expiresAt)} • осталось дней: ${pr.daysLeft(now)}"
        }
        val isAdmin = s?.email?.trim()?.lowercase() == ADMIN_EMAIL
        if (isAdmin && adminBox == null) {
            adminBox = buildAdminPanel().also { content.addView(it, lp(20)) }
        } else if (!isAdmin && adminBox != null) {
            content.removeView(adminBox)
            adminBox = null
        }
    }

    fun show() {
        root.visibility = View.VISIBLE
        root.scrollTo(0, 0)
        root.animate().cancel()
        root.alpha = 0f
        root.translationY = dp(10).toFloat()
        root.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(200L)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .start()
        refreshViews()
        refresh(manual = false)
    }

    fun close() {
        stopPolling()
        root.visibility = View.GONE
        onClose()
    }

    val isShown: Boolean get() = root.visibility == View.VISIBLE

    fun onResume() {
        if (isShown) refresh(manual = false)
    }

    fun onAvatarPicked(uri: Uri) {
        val s = getSession()
        pool.execute {
            val b64 = ProfileStore.encodeAvatarFromUri(activity, uri)
            handler.post {
                if (b64 == null) {
                    toast("Не удалось прочитать изображение")
                    return@post
                }
                val np = getProfile().copy(avatarB64 = b64)
                onProfileChanged(np)
                refreshViews()
                if (s != null) {
                    pool.execute {
                        val res = FirebaseClient.pushProfileFields(s, mapOf("avatar" to b64, "email" to s.email.lowercase()))
                        handler.post {
                            when (res) {
                                is ApiResult.Ok -> { setSession(res.value); toast("Аватар сохранён") }
                                is ApiResult.Err -> toast("Аватар сохранён локально (${res.message})")
                            }
                        }
                    }
                } else toast("Аватар сохранён локально")
            }
        }
    }

    private fun saveNickname() {
        val nick = nickEdit.text.toString().trim()
        onProfileChanged(getProfile().copy(nickname = nick))
        nickEdit.clearFocus()
        val s = getSession()
        if (s == null) { toast("Никнейм сохранён локально"); refreshViews(); return }
        pool.execute {
            val res = FirebaseClient.pushProfileFields(s, mapOf("nickname" to nick, "email" to s.email.lowercase()))
            handler.post {
                when (res) {
                    is ApiResult.Ok -> { setSession(res.value); toast("Никнейм сохранён") }
                    is ApiResult.Err -> toast("Сохранено локально (${res.message})")
                }
            }
        }
    }

    // ------------------------------------------------------------ payment

    private fun startPayment() {
        val s = getSession()
        if (s == null) {
            toast("Сначала войдите в аккаунт")
            onAccount()
            return
        }
        val plan = plans[selectedPlan].key
        val before = getProfile()
        val url = "${MINIAPP_URL}?startapp=pay_${s.userId}_$plan"
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            payStatus.setTextColor(Color.parseColor("#94A3B8"))
            payStatus.text = "Открыта страница оплаты Mini App. Статус обновится автоматически."
            pollBaseExpiry = if (before.isActive()) before.expiresAt else 0L
            pollBaseTier = before.effectiveTier()
            startPolling()
        } catch (_: Exception) {
            payStatus.setTextColor(Color.parseColor("#F87171"))
            payStatus.text = "Не удалось открыть ссылку оплаты."
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!polling) return
            if (System.currentTimeMillis() > pollDeadline) {
                stopPolling()
                payStatus.text = "Время ожидания истекло. Нажмите «Проверить оплату»."
                return
            }
            refresh(manual = false)
            handler.postDelayed(this, 5000L)
        }
    }

    private fun startPolling() {
        polling = true
        pollDeadline = System.currentTimeMillis() + 10 * 60_000L
        handler.removeCallbacks(pollRunnable)
        handler.postDelayed(pollRunnable, 5000L)
    }

    private fun stopPolling() {
        polling = false
        handler.removeCallbacks(pollRunnable)
    }

    /** Fetch profile from Firestore, update caches and UI; detects completed payment while polling. */
    fun refresh(manual: Boolean) {
        val s = getSession() ?: run {
            if (manual) toast("Войдите в аккаунт")
            return
        }
        pool.execute {
            val res = FirebaseClient.fetchProfile(s)
            handler.post {
                when (res) {
                    is ApiResult.Ok -> {
                        setSession(res.value.first)
                        val remote = res.value.second
                        // keep local avatar/nickname if remote is empty
                        val local = getProfile()
                        val merged = remote.copy(
                            nickname = remote.nickname.ifBlank { local.nickname },
                            avatarB64 = remote.avatarB64.ifBlank { local.avatarB64 }
                        )
                        onProfileChanged(merged)
                        refreshViews()
                        val paid = merged.isActive() && (
                            merged.permanent || merged.expiresAt > pollBaseExpiry + 60 || merged.effectiveTier() != pollBaseTier
                            )
                        if (polling && paid) {
                            stopPolling()
                            payStatus.setTextColor(Color.parseColor("#78E1A5"))
                            payStatus.text = "Оплата получена! Подписка активна."
                        } else if (manual) {
                            payStatus.setTextColor(Color.parseColor("#9AA5B8"))
                            payStatus.text = if (merged.isActive()) "Профиль обновлён." else "Оплата пока не найдена."
                        }
                    }
                    is ApiResult.Err -> if (manual) {
                        payStatus.setTextColor(Color.parseColor("#E17878"))
                        payStatus.text = res.message
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------ admin

    private fun buildAdminPanel(): LinearLayout {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.parseColor("#141A2B"), 14, Color.parseColor("#9B51E0"))
            setPadding(dp(14), dp(12), dp(14), dp(14))
        }
        box.addView(text("👑 Админ-панель: Выдача подписки", 15f, "#F0F6FF", true))
        val emailEdit = EditText(activity).apply {
            hint = "Email пользователя"
            setHintTextColor(Color.parseColor("#7886A0"))
            setTextColor(Color.parseColor("#F0F6FF"))
            textSize = 14f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            background = rounded(Color.parseColor("#0F1422"), 12, Color.parseColor("#263252"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        box.addView(emailEdit, lp(10))

        val labels = listOf("30 дн.", "90 дн.", "180 дн.", "365 дн.", "Навсегда")
        val days = listOf(30, 90, 180, 365, 0)
        adminChips = ArrayList()
        val chipsRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        fun paintChips() {
            for ((i, c) in adminChips.withIndex()) {
                val sel = i == adminDaysIdx
                c.background = rounded(Color.parseColor(if (sel) "#2A1B4D" else "#0F1422"), 999, Color.parseColor(if (sel) "#9B51E0" else "#263252"))
                c.setTextColor(Color.parseColor(if (sel) "#F5E9FF" else "#B9C4D7"))
            }
        }
        for ((i, l) in labels.withIndex()) {
            val c = text(l, 11f, "#B9C4D7", true).apply {
                gravity = Gravity.CENTER
                isSingleLine = true
                setPadding(dp(3), dp(8), dp(3), dp(8))
                setOnClickListener { adminDaysIdx = i; paintChips() }
            }
            adminChips.add(c)
            chipsRow.addView(c, LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                if (i > 0) marginStart = dp(4)
            })
        }
        paintChips()
        box.addView(chipsRow, lp(10))

        val status = text("", 12.5f, "#9AA5B8")

        fun run(grant: Boolean) {
            val s = getSession() ?: return
            if (!FirebaseClient.isAdminEmail(s.email)) {
                status.setTextColor(Color.parseColor("#E17878")); status.text = "Доступ запрещён"; return
            }
            val target = emailEdit.text.toString().trim().lowercase()
            if (target.isEmpty() || !target.contains("@")) {
                status.setTextColor(Color.parseColor("#E17878")); status.text = "Введите корректный email"; return
            }
            val d = days[adminDaysIdx]

            fun executeWithToken(token: String) {
                status.setTextColor(Color.parseColor("#9AA5B8"))
                status.text = "Выполняется..."
                pool.execute {
                    val result = FirebaseClient.adminGrantViaCloud(
                        session2FAToken = token,
                        targetEmail = target,
                        grant = grant,
                        days = d,
                        permanent = (d == 0)
                    )
                    handler.post {
                        when (result) {
                            is AdminGrantResult.Ok -> {
                                status.setTextColor(Color.parseColor("#78E1A5"))
                                status.text = result.message
                            }
                            is AdminGrantResult.TokenExpired -> {
                                clearAdmin2FAToken()
                                status.setTextColor(Color.parseColor("#E17878"))
                                status.text = "${result.message} Запрашиваем новый 2FA-код в Telegram..."
                                requestAdmin2FA(
                                    { freshToken -> executeWithToken(freshToken) },
                                    {
                                        status.setTextColor(Color.parseColor("#E17878"))
                                        status.text = "Подтверждение 2FA отменено."
                                    }
                                )
                            }
                            is AdminGrantResult.Err -> {
                                status.setTextColor(Color.parseColor("#E17878"))
                                status.text = result.message
                            }
                        }
                    }
                }
            }

            val currentToken = getAdmin2FAToken()
            if (currentToken.isNullOrBlank()) {
                status.setTextColor(Color.parseColor("#9AA5B8"))
                status.text = "Требуется 2FA-подтверждение. Отправляем код в Telegram..."
                requestAdmin2FA(
                    { freshToken -> executeWithToken(freshToken) },
                    {
                        status.setTextColor(Color.parseColor("#E17878"))
                        status.text = "Подтверждение 2FA отменено."
                    }
                )
            } else {
                executeWithToken(currentToken)
            }
        }

        val grantBtn = text("Выдать тариф «Специальный»", 13.5f, "#0B0F19", true).apply {
            gravity = Gravity.CENTER
            background = gradient(10)
            setPadding(dp(12), dp(11), dp(12), dp(11))
            setOnClickListener { run(true) }
        }
        val revokeBtn = text("Отозвать подписку", 13.5f, "#F08282").apply {
            gravity = Gravity.CENTER
            background = rounded(Color.parseColor("#2A1620"), 10, Color.parseColor("#5C2D34"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener { run(false) }
        }
        box.addView(grantBtn, lp(12))
        box.addView(revokeBtn, lp(8))
        box.addView(status, lp(8))
        return box
    }
}
