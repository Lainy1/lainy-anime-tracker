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
import android.widget.Switch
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
        return try {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            fun safeStr(key: String, def: String): String = try {
                p.getString(key, def) ?: def
            } catch (_: Throwable) {
                p.edit().remove(key).apply()
                def
            }
            fun safeLong(key: String, def: Long): Long = try {
                p.getLong(key, def)
            } catch (_: Throwable) {
                p.edit().remove(key).apply()
                def
            }
            fun safeInt(key: String, def: Int): Int = try {
                p.getInt(key, def)
            } catch (_: Throwable) {
                p.edit().remove(key).apply()
                def
            }
            fun safeBool(key: String, def: Boolean): Boolean = try {
                p.getBoolean(key, def)
            } catch (_: Throwable) {
                p.edit().remove(key).apply()
                def
            }
            val rawTheme = safeStr("accent_theme", "default").trim()
            val validTheme = when (rawTheme) {
                "cyberpunk_pink", "emerald", "gold", "default" -> rawTheme
                else -> {
                    p.edit().putString("accent_theme", "default").apply()
                    "default"
                }
            }
            val rawFrame = safeStr("avatar_frame", "none").trim()
            val validFrame = when (rawFrame) {
                "neon_cyber", "emerald_pulse", "solar_gold", "aurora", "none" -> rawFrame
                else -> {
                    p.edit().putString("avatar_frame", "none").apply()
                    "none"
                }
            }
            UserProfile(
                nickname = safeStr("nickname", ""),
                avatarB64 = safeStr("avatar", ""),
                tier = safeStr("tier", "free"),
                expiresAt = normalizeTimestampMs(safeLong("expires", 0L)),
                permanent = safeBool("permanent", false),
                isPremium = safeBool("is_premium", false),
                grantedBy = safeStr("granted_by", ""),
                hideWatchingStatus = safeBool("hide_watching_status", false),
                notifyNewEpisodes = safeBool("notify_new_episodes", false),
                telegramId = safeLong("telegram_id", 0L),
                watchStreakDays = safeInt("watch_streak_days", 0).coerceAtLeast(0),
                lastWatchDate = safeStr("last_watch_date", ""),
                accentTheme = validTheme,
                avatarFrame = validFrame,
                friendCode = safeStr("friend_code", "").trim(),
                language = safeStr("language", "").trim()
            )
        } catch (_: Throwable) {
            try { clear(ctx) } catch (_: Throwable) {}
            UserProfile()
        }
    }

    fun save(ctx: Context, pr: UserProfile) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("nickname", pr.nickname)
            .putString("avatar", pr.avatarB64)
            .putString("tier", pr.tier)
            .putLong("expires", pr.expiresAtMs())
            .putBoolean("permanent", pr.permanent)
            .putBoolean("is_premium", pr.isPremium)
            .putString("granted_by", pr.grantedBy)
            .putBoolean("hide_watching_status", pr.hideWatchingStatus)
            .putBoolean("notify_new_episodes", pr.notifyNewEpisodes)
            .putLong("telegram_id", pr.telegramId)
            .putInt("watch_streak_days", pr.watchStreakDays)
            .putString("last_watch_date", pr.lastWatchDate)
            .putString("accent_theme", pr.accentTheme)
            .putString("avatar_frame", pr.avatarFrame)
            .putString("friend_code", pr.friendCode)
            .putString("language", pr.language)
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

data class AccentPalette(
    val primary: Int,
    val secondary: Int,
    val softBg: Int,
    val textAccent: Int
)

fun accentPaletteFor(themeId: String): AccentPalette = when (themeId.trim()) {
    "cyberpunk_pink" -> AccentPalette(
        primary = Color.parseColor("#FF2E93"),
        secondary = Color.parseColor("#D946EF"),
        softBg = Color.parseColor("#3A1332"),
        textAccent = Color.parseColor("#FFC2E2")
    )
    "emerald" -> AccentPalette(
        primary = Color.parseColor("#10B981"),
        secondary = Color.parseColor("#06B6D4"),
        softBg = Color.parseColor("#0E332B"),
        textAccent = Color.parseColor("#A7F3D0")
    )
    "gold" -> AccentPalette(
        primary = Color.parseColor("#F59E0B"),
        secondary = Color.parseColor("#F97316"),
        softBg = Color.parseColor("#38250D"),
        textAccent = Color.parseColor("#FDE68A")
    )
    else -> AccentPalette(
        primary = Color.parseColor("#38BDF8"),
        secondary = Color.parseColor("#A855F7"),
        softBg = Color.parseColor("#10283B"),
        textAccent = Color.parseColor("#A5F3FC")
    )
}

fun avatarFrameGradientColors(frameId: String): IntArray? = when (frameId.trim()) {
    "neon_cyber" -> intArrayOf(
        Color.parseColor("#38BDF8"),
        Color.parseColor("#D946EF"),
        Color.parseColor("#FF2E93"),
        Color.parseColor("#38BDF8")
    )
    "emerald_pulse" -> intArrayOf(
        Color.parseColor("#10B981"),
        Color.parseColor("#34D399"),
        Color.parseColor("#06B6D4"),
        Color.parseColor("#10B981")
    )
    "solar_gold" -> intArrayOf(
        Color.parseColor("#FBBF24"),
        Color.parseColor("#F97316"),
        Color.parseColor("#F43F5E"),
        Color.parseColor("#FBBF24")
    )
    "aurora" -> intArrayOf(
        Color.parseColor("#A855F7"),
        Color.parseColor("#3B82F6"),
        Color.parseColor("#2DD4BF"),
        Color.parseColor("#A855F7")
    )
    else -> null
}

/** Wraps an avatar ImageView and draws a smooth rotating SweepGradient frame for Premium users. */
class AnimatedFrameContainer(
    context: Context,
    private val cornerRadiusDp: Int
) : android.widget.FrameLayout(context) {
    private var frameColors: IntArray? = null
    private var fallbackStrokeColor: Int = Color.parseColor("#38BDF8")
    private var angleDeg: Float = 0f
    private var animator: android.animation.ValueAnimator? = null
    private val ringPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
    }
    private val shaderMatrix = android.graphics.Matrix()
    private val rectF = android.graphics.RectF()
    private var cachedShader: android.graphics.SweepGradient? = null
    private var cachedW = 0
    private var cachedH = 0

    init {
        setWillNotDraw(false)
    }

    private fun dpF(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    fun setFrameStyle(frameId: String, isPremium: Boolean, fallbackColor: Int) {
        fallbackStrokeColor = fallbackColor
        val next = if (isPremium) avatarFrameGradientColors(frameId) else null
        val changed = (frameColors == null) != (next == null) ||
            (frameColors != null && next != null && !frameColors!!.contentEquals(next))
        frameColors = next
        cachedShader = null
        val pad = if (next != null) dpF(3f).toInt() else dpF(1f).toInt()
        setPadding(pad, pad, pad, pad)
        if (changed) {
            if (next != null && isAttachedToWindow) startAnim() else if (next == null) stopAnim()
        } else if (next != null && isAttachedToWindow && animator == null) {
            startAnim()
        }
        invalidate()
    }

    private fun startAnim() {
        if (animator != null) return
        animator = android.animation.ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 3200L
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener {
                angleDeg = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopAnim() {
        animator?.cancel()
        animator = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (frameColors != null) startAnim()
    }

    override fun onDetachedFromWindow() {
        stopAnim()
        super.onDetachedFromWindow()
    }

    override fun dispatchDraw(canvas: android.graphics.Canvas) {
        super.dispatchDraw(canvas)
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val cols = frameColors
        val strokeW = if (cols != null) dpF(2.8f) else dpF(1.1f)
        ringPaint.strokeWidth = strokeW
        val half = strokeW / 2f
        rectF.set(half, half, w - half, h - half)
        val radius = dpF(cornerRadiusDp.toFloat())
        if (cols != null) {
            if (cachedShader == null || cachedW != w || cachedH != h) {
                cachedShader = android.graphics.SweepGradient(w / 2f, h / 2f, cols, null)
                cachedW = w
                cachedH = h
            }
            shaderMatrix.setRotate(angleDeg, w / 2f, h / 2f)
            cachedShader?.setLocalMatrix(shaderMatrix)
            ringPaint.shader = cachedShader
        } else {
            ringPaint.shader = null
            ringPaint.color = fallbackStrokeColor
        }
        canvas.drawRoundRect(rectF, radius, radius, ringPaint)
    }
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
    private val onLogout: () -> Unit,
    private val onDeleteAccount: () -> Unit,
    private val pickAvatar: () -> Unit,
    private val getAdmin2FAToken: () -> String?,
    private val clearAdmin2FAToken: () -> Unit,
    private val requestAdmin2FA: (onVerified: (String) -> Unit, onCancelled: () -> Unit) -> Unit,
    private val onProfileSyncFinished: ((UserProfile, Boolean) -> Unit)? = null,
    private val onSnowChanged: (Boolean) -> Unit = {},
    private val onLanguageChanged: () -> Unit = {},
    private val onDownloadsTestersChanged: (DownloadsTestersConfig) -> Unit = {},
    private val getDownloadsTesters: () -> DownloadsTestersConfig = { DownloadsTestersConfig() },
    private val isDownloadsAllowedForUser: () -> Boolean = { false },
    private val onManualCheckUpdates: () -> Unit = {},
    private val onRequestCleanupWatched: () -> Unit = {}
) {
    companion object {
        const val MINIAPP_URL = "https://lainy1.github.io/lainy-anime-tracker/miniapp/"
        const val PRIVACY_POLICY_URL = "https://lainy1.github.io/lainy-anime-tracker/privacy.html"
    }

    private data class Plan(val key: String, val title: String, val price: String, val oldPrice: String?, val badge: String?, val days: Int)

    private val plans = listOf(
        Plan("1m", I18n.tr("1 мес", "1 mo"), "150 ₽", null, null, 30),
        Plan("3m", I18n.tr("3 мес", "3 mo"), "450 ₽", null, null, 90),
        Plan("6m", I18n.tr("6 мес", "6 mo"), "900 ₽", null, null, 180),
        Plan("12m", I18n.tr("1 год", "1 yr"), "1 620 ₽", "1 800 ₽", "−10%", 365)
    )

    private val handler = Handler(Looper.getMainLooper())
    val root: ScrollView
    private val content = LinearLayout(activity)

    private lateinit var avatarView: ImageView
    private lateinit var avatarFrameBox: AnimatedFrameContainer
    private lateinit var streakBadgeText: TextView
    private lateinit var cosmeticsThemesRow: LinearLayout
    private lateinit var cosmeticsFramesRow: LinearLayout
    private lateinit var cosmeticsLockText: TextView
    private lateinit var nickEdit: EditText
    private lateinit var emailText: TextView
    private lateinit var friendCodeText: TextView
    private lateinit var friendCodeCopyBtn: TextView
    private lateinit var tierText: TextView
    private lateinit var expiryText: TextView
    private lateinit var payStatus: TextView
    private lateinit var payBtn: TextView
    private lateinit var checkBtn: TextView
    private lateinit var planRow: LinearLayout
    private lateinit var hideWatchingSwitch: Switch
    private lateinit var snowSwitch: Switch
    private var updatingSnowSwitch = false
    private lateinit var localNotifySwitch: Switch
    private var updatingLocalNotifySwitch = false
    private lateinit var autoDelWatchedSwitch: Switch
    private var updatingAutoDelWatchedSwitch = false
    private lateinit var autoDelWatchedWrap: LinearLayout
    private lateinit var cleanupWatchedBtn: TextView
    private var testersBox: LinearLayout? = null
    private var testersNoticeText: TextView? = null
    private var testersListCol: LinearLayout? = null
    private var testersBusy = false
    private lateinit var notifyEpisodesSwitch: Switch
    private lateinit var tgIdEdit: EditText
    private lateinit var promoCodeEdit: EditText
    private lateinit var promoNoticeText: TextView
    private var updatingNotifySwitch = false
    private var promoBusy = false
    private lateinit var shikiOAuthCard: LinearLayout
    private lateinit var shikiConnectedBox: LinearLayout
    private lateinit var shikiConnectFormBox: LinearLayout
    private lateinit var shikiStatusText: TextView
    private lateinit var shikiNoticeText: TextView
    private lateinit var shikiClientIdEdit: EditText
    private lateinit var shikiClientSecretEdit: EditText
    private lateinit var shikiCodeEdit: EditText
    private var shikiOAuthBusy = false
    private lateinit var adminContainer: LinearLayout
    private lateinit var logoutBtn: TextView
    private lateinit var deleteAccountBtn: TextView
    private var updatingHideSwitch = false
    private var adminBox: LinearLayout? = null
    private var selectedPlan = 3
    private val planCardBgs = ArrayList<GradientDrawable>()
    private val planCardViews = ArrayList<LinearLayout>()
    private var polling = false
    private val refreshInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var profileSyncedFromCloud = false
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
        intArrayOf(Color.parseColor("#0E7490"), Color.parseColor("#6D28D9"))
    ).apply { cornerRadius = dp(r).toFloat() }

    private fun clipRounded(view: View, radiusDp: Int) {
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, dp(radiusDp).toFloat())
            }
        }
        view.clipToOutline = true
    }

    private fun isActivityAlive(): Boolean = !activity.isFinishing && !activity.isDestroyed

    private inline fun postUiSafe(crossinline block: () -> Unit) {
        handler.post {
            if (!isActivityAlive()) return@post
            block()
        }
    }

    private fun toast(msg: String) {
        if (!isActivityAlive()) return
        Toast.makeText(activity, I18n.t(msg), Toast.LENGTH_SHORT).show()
    }

    init {
        root = ScrollView(activity).apply {
            setBackgroundColor(Color.parseColor("#0B0E17"))
            isFillViewport = true
            visibility = View.GONE
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                isForceDarkAllowed = false
            }
        }
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(14), dp(12), dp(14), dp(28))
        root.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        build()
    }

    private fun text(t: String, size: Float, color: String, bold: Boolean = false) = TextView(activity).apply {
        text = I18n.t(t)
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
        avatarFrameBox = AnimatedFrameContainer(activity, 18).apply {
            setOnClickListener { pickAvatar() }
        }
        avatarView = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(Color.parseColor("#1D2640"), 15)
            clipRounded(this, 15)
            setOnClickListener { pickAvatar() }
        }
        avatarFrameBox.addView(
            avatarView,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        userCard.addView(avatarFrameBox, LinearLayout.LayoutParams(dp(86), dp(86)).apply {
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

        streakBadgeText = text("🔥 Ударный режим: 0 дн.", 11.5f, "#FDBA74", true).apply {
            background = rounded(Color.parseColor("#301A0E"), 999, Color.parseColor("#F97316"))
            setPadding(dp(10), dp(3), dp(10), dp(3))
        }
        rightCol.addView(
            streakBadgeText,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(5)
            }
        )

        nickEdit = EditText(activity).apply {
            hint = I18n.t("Ваш никнейм")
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

        val fcRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        friendCodeText = text("Код друга: —", 12f, "#22D3EE", true)
        friendCodeCopyBtn = text("📋 Копировать", 11f, "#DCE6FA").apply {
            background = rounded(Color.parseColor("#0F1422"), 999, Color.parseColor("#22D3EE"))
            setPadding(dp(9), dp(4), dp(9), dp(4))
            visibility = View.GONE
            setOnClickListener {
                val code = getProfile().friendCode.trim()
                if (FirebaseClient.isValidFriendCode(code)) {
                    val cm = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("Friend Code", code))
                    toast("Код друга скопирован")
                }
            }
        }
        fcRow.addView(friendCodeText)
        fcRow.addView(
            friendCodeCopyBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            }
        )
        rightCol.addView(fcRow, lp(6))

        userCard.addView(rightCol)
        content.addView(userCard, lp(12))

        // Settings card: Language switcher (RU / EN) + Falling snow toggle
        val settingsCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.parseColor("#141A2B"), 14, Color.parseColor("#263252"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        settingsCard.addView(text("⚙ Настройки", 14f, "#F0F6FF", true))
        val langRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        langRow.addView(
            text("🌐 Язык / Language", 13f, "#DCE6FA").apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        val curLang = I18n.lang()
        for ((code, lbl) in listOf("ru" to "🇷🇺 RU", "en" to "🇬🇧 EN")) {
            val active = curLang == code
            langRow.addView(text(lbl, 12f, if (active) "#0B0F19" else "#DCE6FA", true).apply {
                background = rounded(
                    Color.parseColor(if (active) "#22D3EE" else "#0F1422"),
                    999,
                    Color.parseColor(if (active) "#22D3EE" else "#303E5C")
                )
                setPadding(dp(12), dp(6), dp(12), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(6) }
                setOnClickListener {
                    if (I18n.lang() != code) {
                        I18n.setLang(activity, code)
                        I18n.setReopenTarget(activity, "profile")
                        getSession()?.let { s ->
                            pool.execute {
                                FirebaseClient.pushProfileFields(s, mapOf("language" to code))
                            }
                        }
                        onLanguageChanged()
                    }
                }
            })
        }
        settingsCard.addView(langRow, lp(8))

        val snowRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        snowRow.addView(
            text("❄ Падающий снег", 13f, "#DCE6FA").apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        snowSwitch = Switch(activity).apply {
            isChecked = I18n.isSnowEnabled()
            setOnCheckedChangeListener { _, isChecked ->
                if (!updatingSnowSwitch) {
                    I18n.setSnowEnabled(activity, isChecked)
                    onSnowChanged(isChecked)
                }
            }
        }
        snowRow.addView(snowSwitch)
        settingsCard.addView(snowRow, lp(8))
        settingsCard.addView(
            text("Показывать анимацию снега поверх интерфейса.", 11.5f, "#94A3B8"),
            lp(3)
        )

        // v2.3.1: Local new-episode notifications toggle
        val localNotifyRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        localNotifyRow.addView(
            text("🔔 Уведомления о новых сериях", 13f, "#DCE6FA").apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        localNotifySwitch = Switch(activity).apply {
            isChecked = Storage.loadLocalNewEpisodeNotify(activity)
            setOnCheckedChangeListener { _, isChecked ->
                if (!updatingLocalNotifySwitch) {
                    Storage.saveLocalNewEpisodeNotify(activity, isChecked)
                }
            }
        }
        localNotifyRow.addView(localNotifySwitch)
        settingsCard.addView(localNotifyRow, lp(10))

        // v2.3.1: Auto-cleanup watched episodes (visible only when Downloads allowed)
        autoDelWatchedWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (isDownloadsAllowedForUser()) View.VISIBLE else View.GONE
        }
        val autoDelRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        autoDelRow.addView(
            text("Автоудаление просмотренных серий", 13f, "#DCE6FA").apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        autoDelWatchedSwitch = Switch(activity).apply {
            isChecked = Storage.loadAutoDeleteWatchedDownloads(activity)
            setOnCheckedChangeListener { _, isChecked ->
                if (!updatingAutoDelWatchedSwitch) {
                    Storage.saveAutoDeleteWatchedDownloads(activity, isChecked)
                }
            }
        }
        autoDelRow.addView(autoDelWatchedSwitch)
        autoDelWatchedWrap.addView(autoDelRow, lp(8))
        cleanupWatchedBtn = text("🧹 Удалить просмотренное", 12.5f, "#FCA5A5", true).apply {
            gravity = Gravity.CENTER
            background = rounded(Color.parseColor("#30161C"), 8, Color.parseColor("#82303C"))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { onRequestCleanupWatched() }
        }
        autoDelWatchedWrap.addView(cleanupWatchedBtn, lp(6))
        settingsCard.addView(autoDelWatchedWrap, lp(4))

        // v2.3.1: Manual GitHub update check button
        val checkUpdBtn = text("🔄 Проверить обновления", 12.5f, "#A0F8FF", true).apply {
            gravity = Gravity.CENTER
            background = rounded(Color.parseColor("#142C3A"), 8, Color.parseColor("#00B4D8"))
            setPadding(dp(12), dp(9), dp(12), dp(9))
            setOnClickListener { onManualCheckUpdates() }
        }
        settingsCard.addView(checkUpdBtn, lp(10))
        content.addView(settingsCard, lp(12))

        // Privacy setting card ("Watching now" status) temporarily hidden.
        val privacyCard = LinearLayout(activity).apply {
            visibility = View.GONE
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.parseColor("#141A2B"), 14, Color.parseColor("#263252"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val privacyRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val privacyLabel = text("Скрывать статус \"Смотрю сейчас\" (режим невидимки)", 13.5f, "#F0F6FF", true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        hideWatchingSwitch = Switch(activity).apply {
            setOnCheckedChangeListener { _, isChecked ->
                if (!updatingHideSwitch) {
                    saveHideWatchingStatus(isChecked)
                }
            }
        }
        privacyRow.addView(privacyLabel)
        privacyRow.addView(hideWatchingSwitch)
        privacyCard.addView(privacyRow)
        privacyCard.addView(
            text("Друзья будут видеть «Статус просмотра скрыт» вместо текущего аниме и серии.", 12f, "#94A3B8"),
            lp(6)
        )
        content.addView(privacyCard, lp(12))

        // Telegram new-episode notifications card
        val tgNotifyCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.parseColor("#141A2B"), 14, Color.parseColor("#22D3EE"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val tgRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tgRow.addView(
            text("🔔 Уведомлять в Telegram о новых сериях", 13.5f, "#F0F6FF", true).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(10)
                }
            }
        )
        notifyEpisodesSwitch = Switch(activity).apply {
            setOnCheckedChangeListener { _, isChecked ->
                if (!updatingNotifySwitch) {
                    val parsedId = tgIdEdit.text?.toString()?.trim()?.toLongOrNull() ?: getProfile().telegramId
                    saveTelegramNotify(isChecked, parsedId)
                }
            }
        }
        tgRow.addView(notifyEpisodesSwitch)
        tgNotifyCard.addView(tgRow)

        val tgIdRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tgIdEdit = EditText(activity).apply {
            hint = if (I18n.isEn()) "Telegram ID (e.g. 7881379983)" else "Telegram ID (например, 7881379983)"
            setHintTextColor(Color.parseColor("#7886A0"))
            setTextColor(Color.parseColor("#F0F6FF"))
            textSize = 13f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_NUMBER
            background = rounded(Color.parseColor("#0F1422"), 10, Color.parseColor("#263252"))
            setPadding(dp(10), dp(7), dp(10), dp(7))
        }
        tgIdRow.addView(tgIdEdit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tgIdRow.addView(
            text("Сохранить", 12f, "#0B0E17", true).apply {
                background = rounded(Color.parseColor("#22D3EE"), 999)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setOnClickListener {
                    val parsedId = tgIdEdit.text?.toString()?.trim()?.toLongOrNull() ?: 0L
                    saveTelegramNotify(notifyEpisodesSwitch.isChecked, parsedId)
                }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            }
        )
        tgNotifyCard.addView(tgIdRow, lp(8))
        content.addView(tgNotifyCard, lp(12))

        // Promo code redemption card
        val promoCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.parseColor("#141A2B"), 14, Color.parseColor("#A855F7"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        promoCard.addView(text("🎟 Активировать промокод", 14f, "#E8BEFF", true))
        val promoRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        promoCodeEdit = EditText(activity).apply {
            hint = "LAINY-XXXX-XXXX"
            setHintTextColor(Color.parseColor("#7886A0"))
            setTextColor(Color.parseColor("#F0F6FF"))
            textSize = 13.5f
            isSingleLine = true
            background = rounded(Color.parseColor("#0F1422"), 10, Color.parseColor("#263252"))
            setPadding(dp(10), dp(7), dp(10), dp(7))
        }
        promoRow.addView(promoCodeEdit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        promoRow.addView(
            text("Активировать", 12f, "#FFFFFF", true).apply {
                background = rounded(Color.parseColor("#8A3CD7"), 999)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setOnClickListener { redeemPromoCode() }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            }
        )
        promoCard.addView(promoRow, lp(8))
        promoNoticeText = text("", 12f, "#94A3B8").apply { visibility = View.GONE }
        promoCard.addView(promoNoticeText, lp(6))
        content.addView(promoCard, lp(12))

        // Shikimori OAuth2 two-way progress sync card
        shikiOAuthCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.parseColor("#141A2B"), 14, Color.parseColor("#22D3EE"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        shikiOAuthCard.addView(text("🌸 Синхронизация со Shikimori (OAuth2)", 14.5f, "#F0F6FF", true))
        shikiOAuthCard.addView(
            text("При +1 серии, смене статуса или завершении серии прогресс автоматически отправляется в Shikimori (user_rates).", 11.5f, "#94A3B8"),
            lp(4)
        )

        shikiConnectedBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        shikiStatusText = text("", 13f, "#4ADE80", true)
        shikiConnectedBox.addView(shikiStatusText, lp(8))
        val shikiConnectedRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        shikiConnectedRow.addView(
            text("🔄 Обновить токен", 12f, "#DCE6FA", true).apply {
                background = rounded(Color.parseColor("#18223A"), 999, Color.parseColor("#2C466C"))
                setPadding(dp(12), dp(7), dp(12), dp(7))
                setOnClickListener { refreshShikimoriToken() }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            }
        )
        shikiConnectedRow.addView(
            text("Отвязать Shikimori", 12f, "#FFB4B4", true).apply {
                background = rounded(Color.parseColor("#401826"), 999, Color.parseColor("#E16478"))
                setPadding(dp(12), dp(7), dp(12), dp(7))
                setOnClickListener {
                    Storage.clearShikimoriOAuth(activity)
                    shikiNoticeText.text = I18n.t("Аккаунт Shikimori отвязан")
                    shikiNoticeText.setTextColor(Color.parseColor("#94A3B8"))
                    shikiNoticeText.visibility = View.VISIBLE
                    refreshShikimoriViews()
                }
            }
        )
        shikiConnectedBox.addView(shikiConnectedRow, lp(8))
        shikiOAuthCard.addView(shikiConnectedBox)

        shikiConnectFormBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        shikiClientIdEdit = EditText(activity).apply {
            hint = "OAuth Client ID"
            setHintTextColor(Color.parseColor("#7886A0"))
            setTextColor(Color.parseColor("#F0F6FF"))
            textSize = 13f
            isSingleLine = true
            background = rounded(Color.parseColor("#0F1422"), 10, Color.parseColor("#263252"))
            setPadding(dp(10), dp(7), dp(10), dp(7))
        }
        shikiClientSecretEdit = EditText(activity).apply {
            hint = "OAuth Client Secret"
            setHintTextColor(Color.parseColor("#7886A0"))
            setTextColor(Color.parseColor("#F0F6FF"))
            textSize = 13f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            background = rounded(Color.parseColor("#0F1422"), 10, Color.parseColor("#263252"))
            setPadding(dp(10), dp(7), dp(10), dp(7))
        }
        shikiCodeEdit = EditText(activity).apply {
            hint = I18n.t("Код авторизации OAuth")
            setHintTextColor(Color.parseColor("#7886A0"))
            setTextColor(Color.parseColor("#F0F6FF"))
            textSize = 13f
            isSingleLine = true
            background = rounded(Color.parseColor("#0F1422"), 10, Color.parseColor("#263252"))
            setPadding(dp(10), dp(7), dp(10), dp(7))
        }
        shikiConnectFormBox.addView(shikiClientIdEdit, lp(8))
        shikiConnectFormBox.addView(shikiClientSecretEdit, lp(6))
        shikiConnectFormBox.addView(
            text(I18n.tr("1. Открыть авторизацию Shikimori", "1. Open Shikimori authorization"), 13f, "#FFFFFF", true).apply {
                gravity = Gravity.CENTER
                minHeight = dp(40)
                background = rounded(Color.parseColor("#0E7490"), 10, Color.parseColor("#38BDF8"), 1)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setOnClickListener { openShikimoriAuthBrowser() }
            },
            lp(8)
        )
        shikiConnectFormBox.addView(shikiCodeEdit, lp(8))
        shikiConnectFormBox.addView(
            text(I18n.tr("2. Подключить аккаунт Shikimori", "2. Connect Shikimori account"), 13f, "#FFFFFF", true).apply {
                gravity = Gravity.CENTER
                minHeight = dp(40)
                background = rounded(Color.parseColor("#6D28D9"), 10, Color.parseColor("#A855F7"), 1)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setOnClickListener { connectShikimoriOAuth() }
            },
            lp(6)
        )
        shikiOAuthCard.addView(shikiConnectFormBox)

        shikiNoticeText = text("", 12f, "#94A3B8").apply { visibility = View.GONE }
        shikiOAuthCard.addView(shikiNoticeText, lp(6))
        content.addView(shikiOAuthCard, lp(12))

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

        // v2.0.0 Stage 5: Premium Customization Card (Accent Theme + Animated Avatar Frame)
        val cosmeticsCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.parseColor("#141A2B"), 14, Color.parseColor("#38BDF8"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val cosmeticsHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        cosmeticsHeader.addView(text("🎨 Персонализация Premium", 14.5f, "#F0F6FF", true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        cosmeticsLockText = text("🔒 Premium", 11.5f, "#F59E0B", true)
        cosmeticsHeader.addView(cosmeticsLockText)
        cosmeticsCard.addView(cosmeticsHeader)

        cosmeticsCard.addView(text("Акцентный цвет интерфейса:", 12f, "#94A3B8"), lp(8))
        val themesScroll = android.widget.HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
        }
        cosmeticsThemesRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        themesScroll.addView(cosmeticsThemesRow)
        cosmeticsCard.addView(themesScroll, lp(6))

        cosmeticsCard.addView(text("Анимированная рамка аватара (видна друзьям):", 12f, "#94A3B8"), lp(10))
        val framesScroll = android.widget.HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
        }
        cosmeticsFramesRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        framesScroll.addView(cosmeticsFramesRow)
        cosmeticsCard.addView(framesScroll, lp(6))
        content.addView(cosmeticsCard, lp(12))

        // Plans
        content.addView(text("✦ Подписка Premium (без рекламы в плеере)", 15f, "#F0F6FF", true), lp(16))
        planRow = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        content.addView(planRow, lp(8))
        renderPlans()

        payBtn = text(I18n.tr("✨ Оформить / Продлить в Telegram", "✨ Subscribe / Renew in Telegram"), 14.5f, "#FFFFFF", true).apply {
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

        adminContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(adminContainer, lp(0))

        // Unified "Выйти из аккаунта" button matching PC Danger style (#2B161E / #6E2838 / #F87171)
        logoutBtn = text("Выйти из аккаунта", 13.5f, "#F87171", true).apply {
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            isSingleLine = true
            minHeight = dp(44)
            background = rounded(Color.parseColor("#2B161E"), 12, Color.parseColor("#6E2838"), 1)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setOnClickListener { onLogout() }
        }
        content.addView(
            logoutBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(18)
                gravity = Gravity.CENTER_HORIZONTAL
            }
        )

        // Mandatory RuStore "Удалить аккаунт" button directly below logout
        deleteAccountBtn = text("🗑 Удалить аккаунт", 13.5f, "#FCA5A5", true).apply {
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            isSingleLine = true
            minHeight = dp(44)
            background = rounded(Color.parseColor("#1E0F16"), 12, Color.parseColor("#7F1D1D"), 1)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setOnClickListener { onDeleteAccount() }
        }
        content.addView(
            deleteAccountBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
                gravity = Gravity.CENTER_HORIZONTAL
            }
        )

        // Privacy Policy link
        val privacyLinkBtn = text("🔒 Политика конфиденциальности", 12.5f, "#38BDF8", false).apply {
            gravity = Gravity.CENTER
            paintFlags = paintFlags or Paint.UNDERLINE_TEXT_FLAG
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener {
                try {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY_POLICY_URL)))
                } catch (_: Exception) {
                    toast("Не удалось открыть браузер")
                }
            }
        }
        content.addView(privacyLinkBtn, lp(12))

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

    private fun fmtDate(rawTs: Long): String =
        SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(normalizeTimestampMs(rawTs)))

    /** Re-reads profile + session into the widgets. */
    fun refreshViews() {
        if (!::tierText.isInitialized) return
        val s = getSession()
        val pr = getProfile()
        val bmp = ProfileStore.decodeAvatar(pr.avatarB64)
        if (bmp != null) avatarView.setImageBitmap(bmp) else avatarView.setImageResource(R.drawable.ic_header_logo)
        val nowMs = System.currentTimeMillis()
        val isPrem = pr.isActive(nowMs)
        val pal = accentPaletteFor(pr.effectiveAccentTheme(nowMs))
        avatarFrameBox.setFrameStyle(pr.effectiveAvatarFrame(nowMs), isPrem, pal.primary)
        streakBadgeText.text = I18n.t("🔥 Ударный режим: ${pr.watchStreakDays} дн.")
        renderCosmeticsPickers(pr, isPrem)
        if (!nickEdit.hasFocus()) nickEdit.setText(pr.nickname)
        if (::hideWatchingSwitch.isInitialized) {
            updatingHideSwitch = true
            hideWatchingSwitch.isChecked = pr.hideWatchingStatus
            updatingHideSwitch = false
        }
        if (::snowSwitch.isInitialized) {
            updatingSnowSwitch = true
            snowSwitch.isChecked = I18n.isSnowEnabled()
            updatingSnowSwitch = false
        }
        if (::localNotifySwitch.isInitialized) {
            updatingLocalNotifySwitch = true
            localNotifySwitch.isChecked = Storage.loadLocalNewEpisodeNotify(activity)
            updatingLocalNotifySwitch = false
        }
        if (::autoDelWatchedWrap.isInitialized) {
            autoDelWatchedWrap.visibility = if (isDownloadsAllowedForUser()) View.VISIBLE else View.GONE
            updatingAutoDelWatchedSwitch = true
            autoDelWatchedSwitch.isChecked = Storage.loadAutoDeleteWatchedDownloads(activity)
            updatingAutoDelWatchedSwitch = false
        }
        I18n.applyToViewTree(content)
        emailText.text = if (s != null) I18n.t("Почта: ${s.email}") else I18n.t("Вы не вошли в аккаунт — войдите, чтобы сохранять профиль в облаке")
        if (::friendCodeText.isInitialized) {
            val fc = pr.friendCode.trim()
            if (FirebaseClient.isValidFriendCode(fc)) {
                friendCodeText.text = I18n.t("Код друга: $fc")
                friendCodeCopyBtn.visibility = View.VISIBLE
            } else {
                friendCodeText.text = if (s != null) I18n.t("Код друга: генерируется...") else I18n.t("Код друга: войдите в аккаунт")
                friendCodeCopyBtn.visibility = View.GONE
            }
        }
        tierText.text = I18n.t("Тариф: ${pr.tierLabel(nowMs)}")
        val expMs = pr.expiresAtMs()
        expiryText.text = when {
            !isPrem -> I18n.t("Подписка не активна. Premium отключает рекламу перед сериями.")
            pr.permanent -> I18n.t("Действует: навсегда")
            expMs <= 0L -> I18n.t("Подписка активна • реклама отключена")
            else -> if (I18n.isEn()) {
                "Active until ${fmtDate(expMs)} • days left: ${pr.daysLeft(nowMs)}"
            } else {
                "Действует до ${fmtDate(expMs)} • осталось дней: ${pr.daysLeft(nowMs)}"
            }
        }
        val isAdmin = s?.email?.trim()?.lowercase() == ADMIN_EMAIL
        if (isAdmin && adminBox == null) {
            adminBox = buildAdminPanel().also { adminContainer.addView(it, lp(20)) }
            I18n.applyToViewTree(adminBox)
        } else if (!isAdmin && adminBox != null) {
            adminContainer.removeView(adminBox)
            adminBox = null
        }
        if (isAdmin && testersBox == null) {
            testersBox = buildDownloadsTestersPanel().also { adminContainer.addView(it, lp(12)) }
            I18n.applyToViewTree(testersBox)
            refreshDownloadsTestersList()
        } else if (isAdmin && testersBox != null) {
            refreshDownloadsTestersList()
        } else if (!isAdmin && testersBox != null) {
            adminContainer.removeView(testersBox)
            testersBox = null
            testersListCol = null
            testersNoticeText = null
        }
        logoutBtn.visibility = if (s != null) View.VISIBLE else View.GONE
        deleteAccountBtn.visibility = if (s != null) View.VISIBLE else View.GONE
        updatingNotifySwitch = true
        notifyEpisodesSwitch.isChecked = pr.notifyNewEpisodes
        updatingNotifySwitch = false
        if (tgIdEdit.text.isNullOrBlank() && pr.telegramId > 0L) {
            tgIdEdit.setText(pr.telegramId.toString())
        }
        refreshShikimoriViews()
    }

    private fun renderCosmeticsPickers(pr: UserProfile, isPrem: Boolean) {
        if (!::cosmeticsThemesRow.isInitialized) return
        cosmeticsLockText.visibility = if (isPrem) View.GONE else View.VISIBLE
        val activeTheme = pr.effectiveAccentTheme()
        val activeFrame = pr.effectiveAvatarFrame()

        val themes = listOf(
            Triple("default", I18n.tr("Стандартный", "Default"), "#38BDF8"),
            Triple("cyberpunk_pink", I18n.tr("Киберпанк", "Cyberpunk"), "#FF2E93"),
            Triple("emerald", I18n.tr("Изумрудный", "Emerald"), "#10B981"),
            Triple("gold", I18n.tr("Золотой", "Gold"), "#F59E0B")
        )
        cosmeticsThemesRow.removeAllViews()
        for ((id, label, hex) in themes) {
            val selected = activeTheme == id
            val col = Color.parseColor(hex)
            val btn = text("● $label", 12f, if (selected) "#FFFFFF" else hex, true).apply {
                background = rounded(
                    if (selected) Color.argb(65, Color.red(col), Color.green(col), Color.blue(col)) else Color.parseColor("#0F1422"),
                    10,
                    col,
                    if (selected) 2 else 1
                )
                setPadding(dp(11), dp(7), dp(11), dp(7))
                alpha = if (isPrem) 1f else 0.55f
                setOnClickListener {
                    if (!isPrem) {
                        toast("Доступно только с подпиской Premium")
                    } else {
                        savePremiumCosmetics(id, activeFrame)
                    }
                }
            }
            cosmeticsThemesRow.addView(
                btn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(8)
                }
            )
        }

        val frames = listOf(
            Triple("none", I18n.tr("Без рамки", "No frame"), "#94A3B8"),
            Triple("neon_cyber", I18n.tr("Киберпанк", "Cyberpunk"), "#FF2E93"),
            Triple("emerald_pulse", I18n.tr("Изумруд", "Emerald"), "#10B981"),
            Triple("solar_gold", I18n.tr("Золото", "Gold"), "#FBBF24"),
            Triple("aurora", I18n.tr("Аврора", "Aurora"), "#A855F7")
        )
        cosmeticsFramesRow.removeAllViews()
        for ((id, label, hex) in frames) {
            val selected = activeFrame == id
            val col = Color.parseColor(hex)
            val btn = text(label, 12f, if (selected) "#FFFFFF" else hex, true).apply {
                background = rounded(
                    if (selected) Color.argb(65, Color.red(col), Color.green(col), Color.blue(col)) else Color.parseColor("#0F1422"),
                    10,
                    col,
                    if (selected) 2 else 1
                )
                setPadding(dp(11), dp(7), dp(11), dp(7))
                alpha = if (isPrem) 1f else 0.55f
                setOnClickListener {
                    if (!isPrem) {
                        toast("Доступно только с подпиской Premium")
                    } else {
                        savePremiumCosmetics(activeTheme, id)
                    }
                }
            }
            cosmeticsFramesRow.addView(
                btn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(8)
                }
            )
        }
    }

    private fun savePremiumCosmetics(accentTheme: String, avatarFrame: String) {
        val next = getProfile().copy(accentTheme = accentTheme, avatarFrame = avatarFrame)
        ProfileStore.save(activity, next)
        onProfileChanged(next)
        refreshViews()
        val s = getSession() ?: return
        pool.execute {
            when (val r = FirebaseClient.pushPremiumCosmetics(s, accentTheme, avatarFrame)) {
                is ApiResult.Ok -> postUiSafe {
                    setSession(r.value)
                    toast("Оформление сохранено")
                }
                is ApiResult.Err -> postUiSafe { toast(r.message) }
            }
        }
    }

    private fun saveTelegramNotify(notify: Boolean, tgId: Long) {
        val next = getProfile().copy(
            notifyNewEpisodes = notify,
            telegramId = if (tgId > 0L) tgId else getProfile().telegramId
        )
        onProfileChanged(next)
        val s = getSession()
        if (s == null) {
            toast("Сохранено локально")
            return
        }
        notifyEpisodesSwitch.isEnabled = false
        pool.execute {
            val res = FirebaseClient.saveTelegramNotifySettings(s, notify, next.telegramId)
            postUiSafe {
                notifyEpisodesSwitch.isEnabled = true
                when (res) {
                    is ApiResult.Ok -> {
                        setSession(res.value)
                        toast("Настройки Telegram-уведомлений сохранены")
                    }
                    is ApiResult.Err -> toast("Сохранено локально (${res.message})")
                }
            }
        }
    }

    private fun redeemPromoCode() {
        if (promoBusy) return
        val s = getSession()
        if (s == null) {
            toast("Войдите в аккаунт для активации промокода")
            return
        }
        val code = promoCodeEdit.text?.toString()?.trim()?.uppercase().orEmpty()
        if (code.isEmpty()) {
            promoNoticeText.text = "Введите промокод."
            promoNoticeText.setTextColor(Color.parseColor("#F87171"))
            promoNoticeText.visibility = View.VISIBLE
            return
        }
        promoBusy = true
        promoNoticeText.text = "Проверка промокода..."
        promoNoticeText.setTextColor(Color.parseColor("#94A3B8"))
        promoNoticeText.visibility = View.VISIBLE
        pool.execute {
            val res = FirebaseClient.redeemPromoCode(s, code)
            postUiSafe {
                promoBusy = false
                when (res) {
                    is ApiResult.Ok -> {
                        setSession(res.value.first)
                        promoCodeEdit.setText("")
                        promoNoticeText.text = res.value.second
                        promoNoticeText.setTextColor(Color.parseColor("#4ADE80"))
                        promoNoticeText.visibility = View.VISIBLE
                        toast(res.value.second)
                        refresh(manual = false)
                    }
                    is ApiResult.Err -> {
                        promoNoticeText.text = res.message
                        promoNoticeText.setTextColor(Color.parseColor("#F87171"))
                        promoNoticeText.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    private fun refreshShikimoriViews() {
        val tokens = Storage.loadShikimoriOAuth(activity)
        if (tokens.isConnected()) {
            shikiConnectedBox.visibility = View.VISIBLE
            shikiConnectFormBox.visibility = View.GONE
            shikiStatusText.text = "✓ Подключено: ${tokens.nickname} (ID: ${tokens.userId})"
            shikiOAuthCard.background = rounded(Color.parseColor("#141A2B"), 14, Color.parseColor("#4ADE80"))
        } else {
            shikiConnectedBox.visibility = View.GONE
            shikiConnectFormBox.visibility = View.VISIBLE
            shikiOAuthCard.background = rounded(Color.parseColor("#141A2B"), 14, Color.parseColor("#22D3EE"))
            if (shikiClientIdEdit.text.isNullOrBlank() && tokens.clientId.isNotBlank()) {
                shikiClientIdEdit.setText(tokens.clientId)
            }
            if (shikiClientSecretEdit.text.isNullOrBlank() && tokens.clientSecret.isNotBlank()) {
                shikiClientSecretEdit.setText(tokens.clientSecret)
            }
        }
    }

    private fun openShikimoriAuthBrowser() {
        val cid = shikiClientIdEdit.text?.toString()?.trim().orEmpty()
        val csec = shikiClientSecretEdit.text?.toString()?.trim().orEmpty()
        if (cid.isEmpty()) {
            shikiNoticeText.text = "Введите Client ID приложения Shikimori (redirect_uri: urn:ietf:wg:oauth:2.0:oob)."
            shikiNoticeText.setTextColor(Color.parseColor("#F87171"))
            shikiNoticeText.visibility = View.VISIBLE
            return
        }
        val prev = Storage.loadShikimoriOAuth(activity)
        Storage.saveShikimoriOAuth(activity, prev.copy(clientId = cid, clientSecret = csec))
        val url = AnimeApi.buildShikimoriOAuthAuthorizeUrl(cid, prev.effectiveRedirectUri())
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            shikiNoticeText.text = "Скопируйте код со страницы Shikimori и вставьте его в поле ниже."
            shikiNoticeText.setTextColor(Color.parseColor("#4ADE80"))
            shikiNoticeText.visibility = View.VISIBLE
        } catch (_: Exception) {
            toast("Не удалось открыть браузер")
        }
    }

    private fun connectShikimoriOAuth() {
        if (shikiOAuthBusy) return
        val cid = shikiClientIdEdit.text?.toString()?.trim().orEmpty()
        val csec = shikiClientSecretEdit.text?.toString()?.trim().orEmpty()
        val code = shikiCodeEdit.text?.toString()?.trim().orEmpty()
        val ruri = Storage.loadShikimoriOAuth(activity).effectiveRedirectUri()
        shikiOAuthBusy = true
        shikiNoticeText.text = I18n.tr("Подключение Shikimori...", "Connecting Shikimori...")
        shikiNoticeText.setTextColor(Color.parseColor("#94A3B8"))
        shikiNoticeText.visibility = View.VISIBLE
        pool.execute {
            try {
                val tokens = AnimeApi.exchangeShikimoriOAuthCode(cid, csec, ruri, code)
                Storage.saveShikimoriOAuth(activity, tokens)
                postUiSafe {
                    shikiOAuthBusy = false
                    shikiCodeEdit.setText("")
                    shikiNoticeText.text = if (I18n.isEn()) "Shikimori connected: ${tokens.nickname}" else "Shikimori подключён: ${tokens.nickname}"
                    shikiNoticeText.setTextColor(Color.parseColor("#4ADE80"))
                    shikiNoticeText.visibility = View.VISIBLE
                    refreshShikimoriViews()
                    toast("Shikimori подключён (${tokens.nickname})")
                }
            } catch (e: Exception) {
                postUiSafe {
                    shikiOAuthBusy = false
                    shikiNoticeText.text = e.message ?: "Ошибка OAuth Shikimori"
                    shikiNoticeText.setTextColor(Color.parseColor("#F87171"))
                    shikiNoticeText.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun refreshShikimoriToken() {
        if (shikiOAuthBusy) return
        val tokens = Storage.loadShikimoriOAuth(activity)
        if (!tokens.isConnected()) return
        shikiOAuthBusy = true
        shikiNoticeText.text = I18n.tr("Обновление токена...", "Refreshing token...")
        shikiNoticeText.setTextColor(Color.parseColor("#94A3B8"))
        shikiNoticeText.visibility = View.VISIBLE
        pool.execute {
            try {
                val refreshed = AnimeApi.refreshShikimoriOAuthToken(tokens)
                Storage.saveShikimoriOAuth(activity, refreshed)
                postUiSafe {
                    shikiOAuthBusy = false
                    shikiNoticeText.text = I18n.tr("Токен Shikimori обновлён", "Shikimori token refreshed")
                    shikiNoticeText.setTextColor(Color.parseColor("#4ADE80"))
                    shikiNoticeText.visibility = View.VISIBLE
                    refreshShikimoriViews()
                }
            } catch (e: Exception) {
                postUiSafe {
                    shikiOAuthBusy = false
                    shikiNoticeText.text = e.message ?: "Ошибка обновления токена"
                    shikiNoticeText.setTextColor(Color.parseColor("#F87171"))
                    shikiNoticeText.visibility = View.VISIBLE
                }
            }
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
        val wasVisible = isShown
        stopPolling()
        root.animate().cancel()
        if (root.visibility != View.GONE) {
            root.visibility = View.GONE
        }
        if (wasVisible) {
            onClose()
        }
    }

    fun onDestroy() {
        stopPolling()
        root.animate().cancel()
        handler.removeCallbacksAndMessages(null)
    }

    val isShown: Boolean get() = root.visibility == View.VISIBLE

    fun onResume() {
        if (isShown) refresh(manual = false)
    }

    fun onAvatarPicked(uri: Uri) {
        val s = getSession()
        pool.execute {
            val b64 = ProfileStore.encodeAvatarFromUri(activity, uri)
            postUiSafe {
                if (b64 == null) {
                    toast("Не удалось прочитать изображение")
                    return@postUiSafe
                }
                val np = getProfile().copy(avatarB64 = b64)
                onProfileChanged(np)
                refreshViews()
                if (s != null) {
                    pool.execute {
                        val res = FirebaseClient.pushProfileFields(s, mapOf("avatar" to b64, "email" to s.email.lowercase()))
                        val finalRes = if (res is ApiResult.Ok && profileSyncedFromCloud && FirebaseClient.isValidFriendCode(np.friendCode)) {
                            FirebaseClient.syncFriendCodeProfile(res.value, np)
                        } else res
                        postUiSafe {
                            when (finalRes) {
                                is ApiResult.Ok -> { setSession(finalRes.value); toast("Аватар сохранён") }
                                is ApiResult.Err -> toast("Аватар сохранён локально (${finalRes.message})")
                            }
                        }
                    }
                } else toast("Аватар сохранён локально")
            }
        }
    }

    private fun saveHideWatchingStatus(hide: Boolean) {
        onProfileChanged(getProfile().copy(hideWatchingStatus = hide))
        val s = getSession()
        if (s == null) {
            toast(if (hide) "Режим невидимки включён локально" else "Режим невидимки выключен локально")
            return
        }
        if (::hideWatchingSwitch.isInitialized) hideWatchingSwitch.isEnabled = false
        pool.execute {
            val res = FirebaseClient.pushHideWatchingStatus(s, hide)
            postUiSafe {
                if (::hideWatchingSwitch.isInitialized) hideWatchingSwitch.isEnabled = true
                when (res) {
                    is ApiResult.Ok -> {
                        setSession(res.value)
                        toast(if (hide) "Режим невидимки включён" else "Статус просмотра снова виден друзьям")
                    }
                    is ApiResult.Err -> {
                        toast("Сохранено локально (${res.message})")
                    }
                }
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
            val updatedProf = getProfile().copy(nickname = nick)
            val finalRes = if (res is ApiResult.Ok && profileSyncedFromCloud && FirebaseClient.isValidFriendCode(updatedProf.friendCode)) {
                FirebaseClient.syncFriendCodeProfile(res.value, updatedProf)
            } else res
            postUiSafe {
                when (finalRes) {
                    is ApiResult.Ok -> { setSession(finalRes.value); toast("Никнейм сохранён") }
                    is ApiResult.Err -> toast("Сохранено локально (${finalRes.message})")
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
            payStatus.text = I18n.tr("Открыта страница оплаты Mini App. Статус обновится автоматически.", "Mini App payment page opened. Status will update automatically.")
            pollBaseExpiry = if (before.isActive()) before.expiresAtMs() else 0L
            pollBaseTier = before.effectiveTier()
            startPolling()
        } catch (_: Exception) {
            payStatus.setTextColor(Color.parseColor("#F87171"))
            payStatus.text = "Не удалось открыть ссылку оплаты."
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!polling || !isActivityAlive()) {
                stopPolling()
                return
            }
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
            onProfileSyncFinished?.invoke(getProfile(), true)
            return
        }
        val acquiredLock = refreshInFlight.compareAndSet(false, true)
        if (!acquiredLock && !manual) return
        try {
            pool.execute {
                try {
                    val res = FirebaseClient.fetchProfile(s)
                    val enriched = if (res is ApiResult.Ok) {
                        var active = res.value.first
                        var remote = res.value.second
                        val local = getProfile()
                        remote = remote.copy(
                            nickname = remote.nickname.ifBlank { local.nickname },
                            avatarB64 = remote.avatarB64.ifBlank { local.avatarB64 }
                        )
                        if (!FirebaseClient.isValidFriendCode(remote.friendCode)) {
                            val fcRes = FirebaseClient.ensureFriendCode(active, remote)
                            if (fcRes is ApiResult.Ok) {
                                active = fcRes.value.first
                                remote = remote.copy(friendCode = fcRes.value.second)
                            }
                        }
                        ApiResult.Ok(active to remote)
                    } else {
                        res
                    }
                    postUiSafe {
                        if (getSession()?.userId != s.userId) return@postUiSafe
                        when (enriched) {
                            is ApiResult.Ok -> {
                                profileSyncedFromCloud = true
                                setSession(enriched.value.first)
                                val merged = enriched.value.second
                                onProfileChanged(merged)
                                onProfileSyncFinished?.invoke(merged, true)
                                refreshViews()
                                val paid = merged.isActive() && (
                                    merged.permanent || merged.isPremium || merged.expiresAtMs() > pollBaseExpiry + 60_000L || merged.effectiveTier() != pollBaseTier
                                    )
                                if (polling && paid) {
                                    stopPolling()
                                    payStatus.setTextColor(Color.parseColor("#78E1A5"))
                                    payStatus.text = I18n.t("Оплата получена! Подписка активна.")
                                } else if (manual) {
                                    payStatus.setTextColor(Color.parseColor("#9AA5B8"))
                                    payStatus.text = if (merged.isActive()) I18n.t("Профиль обновлён.") else I18n.t("Оплата пока не найдена.")
                                }
                            }
                            is ApiResult.Err -> {
                                onProfileSyncFinished?.invoke(getProfile(), false)
                                if (manual) {
                                    payStatus.setTextColor(Color.parseColor("#E17878"))
                                    payStatus.text = enriched.message
                                }
                            }
                        }
                    }
                } finally {
                    if (acquiredLock) refreshInFlight.set(false)
                }
            }
        } catch (t: Throwable) {
            if (acquiredLock) refreshInFlight.set(false)
            throw t
        }
    }

    // ------------------------------------------------------------ admin

    private fun buildDownloadsTestersPanel(): LinearLayout {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.parseColor("#121A28"), 14, Color.parseColor("#00B4D8"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        box.addView(text("🧪 Тестировщики загрузок", 14f, "#A0F8FF", true))
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val codeEt = EditText(activity).apply {
            hint = I18n.tr("Код друга (8 цифр)", "Friend code (8 digits)")
            isSingleLine = true
            setTextColor(Color.parseColor("#F0F6FF"))
            setHintTextColor(Color.parseColor("#64748B"))
            textSize = 13f
            background = rounded(Color.parseColor("#0B0F19"), 8, Color.parseColor("#334155"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        val addBtn = text(I18n.tr("Добавить", "Add"), 12.5f, "#0B0F19", true).apply {
            background = rounded(Color.parseColor("#00E5FF"), 8)
            setPadding(dp(14), dp(9), dp(14), dp(9))
        }
        row.addView(codeEt)
        row.addView(addBtn)
        box.addView(row, lp(8))

        val noticeTv = text("", 11.5f, "#94A3B8").apply { visibility = View.GONE }
        testersNoticeText = noticeTv
        box.addView(noticeTv, lp(4))

        val listCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        testersListCol = listCol
        box.addView(listCol, lp(6))

        addBtn.setOnClickListener {
            val s = getSession() ?: return@setOnClickListener
            if (testersBusy) return@setOnClickListener
            val code = FirebaseClient.normalizeFriendCode(codeEt.text?.toString().orEmpty())
            if (!FirebaseClient.isValidFriendCode(code)) {
                noticeTv.setTextColor(Color.parseColor("#F87171"))
                noticeTv.text = I18n.tr("Код друга должен состоять из 8 цифр.", "Friend code must be 8 digits.")
                noticeTv.visibility = View.VISIBLE
                return@setOnClickListener
            }
            testersBusy = true
            noticeTv.visibility = View.GONE
            pool.execute {
                when (val lookup = FirebaseClient.lookupTesterByFriendCode(s, code)) {
                    is ApiResult.Err -> activity.runOnUiThread {
                        testersBusy = false
                        noticeTv.setTextColor(Color.parseColor("#F87171"))
                        noticeTv.text = lookup.message
                        noticeTv.visibility = View.VISIBLE
                    }
                    is ApiResult.Ok -> {
                        val (s1, found) = lookup.value
                        if (found == null) {
                            activity.runOnUiThread {
                                setSession(s1)
                                testersBusy = false
                                noticeTv.setTextColor(Color.parseColor("#F87171"))
                                noticeTv.text = I18n.tr(
                                    "Пользователь с таким кодом друга не найден.",
                                    "User with this friend code was not found."
                                )
                                noticeTv.visibility = View.VISIBLE
                            }
                            return@execute
                        }
                        val cur = getDownloadsTesters()
                        val exists = cur.testers.any {
                            (found.uid.isNotEmpty() && it.uid == found.uid) ||
                                (found.code.isNotEmpty() && it.code.equals(found.code, ignoreCase = true))
                        }
                        if (exists) {
                            activity.runOnUiThread {
                                setSession(s1)
                                testersBusy = false
                                noticeTv.setTextColor(Color.parseColor("#F87171"))
                                noticeTv.text = I18n.tr(
                                    "Этот пользователь уже в списке тестеров.",
                                    "This user is already in the testers list."
                                )
                                noticeTv.visibility = View.VISIBLE
                            }
                            return@execute
                        }
                        val nextCfg = cur.copy(testers = cur.testers + found).normalized()
                        when (val save = FirebaseClient.saveDownloadsTesters(s1, nextCfg)) {
                            is ApiResult.Ok -> activity.runOnUiThread {
                                setSession(save.value)
                                testersBusy = false
                                codeEt.setText("")
                                Storage.saveDownloadsTestersCache(activity, nextCfg)
                                onDownloadsTestersChanged(nextCfg)
                                noticeTv.setTextColor(Color.parseColor("#4ADE80"))
                                val lbl = if (found.nickname.isNotBlank()) "${found.nickname} (${found.code})" else found.code
                                noticeTv.text = "${I18n.tr("Добавлен тестер", "Tester added")}: $lbl"
                                noticeTv.visibility = View.VISIBLE
                                refreshDownloadsTestersList()
                            }
                            is ApiResult.Err -> activity.runOnUiThread {
                                setSession(s1)
                                testersBusy = false
                                noticeTv.setTextColor(Color.parseColor("#F87171"))
                                noticeTv.text = save.message
                                noticeTv.visibility = View.VISIBLE
                            }
                        }
                    }
                }
            }
        }
        return box
    }

    private fun refreshDownloadsTestersList() {
        val listCol = testersListCol ?: return
        listCol.removeAllViews()
        val cfg = getDownloadsTesters()
        if (cfg.testers.isEmpty()) {
            listCol.addView(
                text(
                    I18n.tr(
                        "Пока нет добавленных тестеров (владелец всегда имеет доступ).",
                        "No testers added yet (owner always has access)."
                    ),
                    11.5f,
                    "#94A3B8"
                )
            )
            return
        }
        for (t in cfg.testers) {
            val itemRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            val label = if (t.nickname.isNotBlank()) "${t.code} — ${t.nickname}" else t.code
            itemRow.addView(
                text(label, 12.5f, "#E2E8F0").apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
            )
            itemRow.addView(
                text(I18n.tr("Убрать", "Remove"), 11.5f, "#FCA5A5", true).apply {
                    background = rounded(Color.parseColor("#30161C"), 6, Color.parseColor("#82303C"))
                    setPadding(dp(10), dp(5), dp(10), dp(5))
                    setOnClickListener {
                        val s = getSession() ?: return@setOnClickListener
                        if (testersBusy) return@setOnClickListener
                        testersBusy = true
                        val cur = getDownloadsTesters()
                        val nextCfg = cur.copy(
                            testers = cur.testers.filterNot { it.uid == t.uid },
                            uids = cur.uids.filterNot { it == t.uid },
                            codes = emptyList()
                        ).normalized()
                        pool.execute {
                            when (val save = FirebaseClient.saveDownloadsTesters(s, nextCfg)) {
                                is ApiResult.Ok -> activity.runOnUiThread {
                                    setSession(save.value)
                                    testersBusy = false
                                    Storage.saveDownloadsTestersCache(activity, nextCfg)
                                    onDownloadsTestersChanged(nextCfg)
                                    testersNoticeText?.apply {
                                        setTextColor(Color.parseColor("#4ADE80"))
                                        text = I18n.tr("Тестер удалён.", "Tester removed.")
                                        visibility = View.VISIBLE
                                    }
                                    refreshDownloadsTestersList()
                                }
                                is ApiResult.Err -> activity.runOnUiThread {
                                    testersBusy = false
                                    testersNoticeText?.apply {
                                        setTextColor(Color.parseColor("#F87171"))
                                        text = save.message
                                        visibility = View.VISIBLE
                                    }
                                }
                            }
                        }
                    }
                }
            )
            listCol.addView(itemRow)
        }
    }

    private fun buildAdminPanel(): LinearLayout {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.parseColor("#141A2B"), 14, Color.parseColor("#9B51E0"))
            setPadding(dp(14), dp(12), dp(14), dp(14))
        }
        box.addView(text("👑 Админ-панель: Выдача подписки", 15f, "#F0F6FF", true))
        val emailEdit = EditText(activity).apply {
            hint = I18n.tr("Email пользователя", "User email")
            setHintTextColor(Color.parseColor("#7886A0"))
            setTextColor(Color.parseColor("#F0F6FF"))
            textSize = 14f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            background = rounded(Color.parseColor("#0F1422"), 12, Color.parseColor("#263252"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        box.addView(emailEdit, lp(10))

        val labels = if (I18n.isEn()) {
            listOf("30 d.", "90 d.", "180 d.", "365 d.", "Forever")
        } else {
            listOf("30 дн.", "90 дн.", "180 дн.", "365 дн.", "Навсегда")
        }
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
                status.setTextColor(Color.parseColor("#E17878")); status.text = I18n.tr("Доступ запрещён", "Access denied"); return
            }
            val target = emailEdit.text.toString().trim().lowercase()
            if (target.isEmpty() || !target.contains("@")) {
                status.setTextColor(Color.parseColor("#E17878")); status.text = I18n.tr("Введите корректный email", "Enter a valid email"); return
            }
            val d = days[adminDaysIdx]

            fun executeWithToken(token: String) {
                status.setTextColor(Color.parseColor("#9AA5B8"))
                status.text = I18n.tr("Выполняется...", "Processing...")
                pool.execute {
                    val result = FirebaseClient.adminGrantViaCloud(
                        session2FAToken = token,
                        targetEmail = target,
                        grant = grant,
                        days = d,
                        permanent = (d == 0)
                    )
                    postUiSafe {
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
                                        status.text = I18n.tr("Подтверждение 2FA отменено.", "2FA verification cancelled.")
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
                status.text = I18n.tr("Требуется 2FA-подтверждение. Отправляем код на Email / в Telegram...", "2FA verification required. Sending code...")
                requestAdmin2FA(
                    { freshToken -> executeWithToken(freshToken) },
                    {
                        status.setTextColor(Color.parseColor("#E17878"))
                        status.text = I18n.tr("Подтверждение 2FA отменено.", "2FA verification cancelled.")
                    }
                )
            } else {
                executeWithToken(currentToken)
            }
        }

        val grantBtn = text(I18n.tr("Выдать тариф «Специальный»", "Grant \"Special\" plan"), 13.5f, "#FFFFFF", true).apply {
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

        // Admin promo code generator (with max_uses limit) & deletion
        box.addView(text(I18n.tr("🎟 Генератор промокодов", "🎟 Promo Code Generator"), 13.5f, "#E8B4FF", true), lp(14))
        val promoMaxUsesEdit = EditText(activity).apply {
            hint = I18n.tr("Лимит активаций (1 = одноразовый, 0 = ∞)", "Max uses (1 = single-use, 0 = ∞)")
            setText("1")
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setTextColor(Color.parseColor("#E6EEFC"))
            setHintTextColor(Color.parseColor("#6E7B91"))
            textSize = 13f
            background = rounded(Color.parseColor("#111728"), 8, Color.parseColor("#303D58"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        box.addView(promoMaxUsesEdit, lp(6))
        val promoGenOut = text("", 13f, "#4ADE80", true).apply { visibility = View.GONE }
        val promoRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun generatePromo(promoDays: Int) {
            val maxUsesRaw = promoMaxUsesEdit.text?.toString()?.trim().orEmpty()
            val maxUses = if (maxUsesRaw.isEmpty()) 1 else maxUsesRaw.toIntOrNull()
            if (maxUses == null || maxUses < 0 || maxUses > 100_000) {
                status.setTextColor(Color.parseColor("#E17878"))
                status.text = I18n.tr(
                    "Укажите корректный лимит активаций (0 = безлимит, 1 = одноразовый).",
                    "Enter a valid activation limit (0 = unlimited, 1 = single-use)."
                )
                return
            }
            fun execPromo(token: String) {
                status.setTextColor(Color.parseColor("#9AA5B8"))
                val limLabel = if (maxUses == 0) "∞" else maxUses.toString()
                status.text = if (I18n.isEn()) {
                    "Generating promo code ($promoDays d., limit: $limLabel)..."
                } else {
                    "Генерация промокода ($promoDays дн., лимит: $limLabel)..."
                }
                pool.execute {
                    val res = FirebaseClient.createPromoCodeViaCloud(token, promoDays, maxUses)
                    postUiSafe {
                        when (res) {
                            is AdminGrantResult.Ok -> {
                                status.setTextColor(Color.parseColor("#78E1A5"))
                                status.text = if (I18n.isEn()) {
                                    "Promo code for $promoDays d. (limit: $limLabel) created (tap to copy):"
                                } else {
                                    "Промокод на $promoDays дн. (лимит: $limLabel) создан (нажмите, чтобы скопировать):"
                                }
                                promoGenOut.text = res.message
                                promoGenOut.visibility = View.VISIBLE
                                promoGenOut.setOnClickListener {
                                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("PromoCode", res.message))
                                    toast(if (I18n.isEn()) "Promo code copied: ${res.message}" else "Промокод скопирован: ${res.message}")
                                }
                            }
                            is AdminGrantResult.TokenExpired -> {
                                clearAdmin2FAToken()
                                requestAdmin2FA({ fresh -> execPromo(fresh) }, {
                                    status.setTextColor(Color.parseColor("#E17878"))
                                    status.text = I18n.tr("Подтверждение 2FA отменено.", "2FA verification cancelled.")
                                })
                            }
                            is AdminGrantResult.Err -> {
                                status.setTextColor(Color.parseColor("#E17878"))
                                status.text = res.message
                            }
                        }
                    }
                }
            }
            val tok = getAdmin2FAToken()
            if (tok.isNullOrBlank()) {
                requestAdmin2FA({ fresh -> execPromo(fresh) }, {
                    status.setTextColor(Color.parseColor("#E17878"))
                    status.text = I18n.tr("Подтверждение 2FA отменено.", "2FA verification cancelled.")
                })
            } else {
                execPromo(tok)
            }
        }
        for (d in listOf(7, 30, 90)) {
            promoRow.addView(
                text(if (I18n.isEn()) "+ $d d." else "+ $d дн.", 12f, "#DCE6FA", true).apply {
                    gravity = Gravity.CENTER
                    background = rounded(Color.parseColor("#241A40"), 8, Color.parseColor("#A855F7"))
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    setOnClickListener { generatePromo(d) }
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (d != 90) marginEnd = dp(6)
                }
            )
        }
        box.addView(promoRow, lp(8))
        box.addView(promoGenOut, lp(6))

        val promoDelRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val promoDelEdit = EditText(activity).apply {
            hint = I18n.tr("Удалить код (LAINY-XXXX-XXXX)", "Delete code (LAINY-XXXX-XXXX)")
            setTextColor(Color.parseColor("#E6EEFC"))
            setHintTextColor(Color.parseColor("#6E7B91"))
            textSize = 13f
            background = rounded(Color.parseColor("#111728"), 8, Color.parseColor("#303D58"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val promoDelBtn = text("🗑 Удалить", 12f, "#FCA5A5", true).apply {
            gravity = Gravity.CENTER
            background = rounded(Color.parseColor("#30121C"), 8, Color.parseColor("#DC2626"))
            setPadding(dp(12), dp(9), dp(12), dp(9))
            setOnClickListener {
                val sess = getSession()
                if (sess == null) {
                    status.setTextColor(Color.parseColor("#E17878"))
                    status.text = "Войдите в аккаунт для удаления промокода."
                    return@setOnClickListener
                }
                if (!FirebaseClient.isAdminEmail(sess.email)) {
                    status.setTextColor(Color.parseColor("#E17878"))
                    status.text = I18n.tr("Доступ запрещён.", "Access denied.")
                    return@setOnClickListener
                }
                val codeToDel = promoDelEdit.text?.toString()?.trim()?.uppercase().orEmpty()
                if (codeToDel.isEmpty()) {
                    status.setTextColor(Color.parseColor("#E17878"))
                    status.text = "Введите промокод для удаления."
                    return@setOnClickListener
                }
                val optional2FaToken = getAdmin2FAToken()
                status.setTextColor(Color.parseColor("#9AA5B8"))
                status.text = "Удаление промокода $codeToDel..."
                pool.execute {
                    val res = FirebaseClient.deletePromoCodeViaCloud(sess, codeToDel, optional2FaToken)
                    postUiSafe {
                        when (res) {
                            is ApiResult.Ok -> {
                                setSession(res.value.first)
                                promoDelEdit.setText("")
                                status.setTextColor(Color.parseColor("#78E1A5"))
                                status.text = res.value.second
                            }
                            is ApiResult.Err -> {
                                status.setTextColor(Color.parseColor("#E17878"))
                                status.text = res.message
                            }
                        }
                    }
                }
            }
        }
        promoDelRow.addView(promoDelEdit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        promoDelRow.addView(promoDelBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        box.addView(promoDelRow, lp(8))
        return box
    }
}
