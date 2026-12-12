package com.aniliberty.tracker

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val bgPool = Executors.newFixedThreadPool(3)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var watched: MutableList<WatchedEntry> = mutableListOf()
    private val openFolders = HashSet<String>()
    private var session: AuthSession? = null

    private enum class HomeTab { All, Watching, Planned, Watched, Dropped, Stats }
    private var activeTab = HomeTab.All

    private var localUpdatedAt = 0L
    private var isDirty = false
    private var cloudBusy = false
    private var dirtyPushRunnable: Runnable? = null
    private var autoSyncRunnable: Runnable? = null
    private var lastAutoSyncCheckMs = 0L
    private var ongoingCheckStarted = false

    private var latestSearchId = 0L
    private var searchRunnable: Runnable? = null
    private var noteSaveRunnable: Runnable? = null
    private var suppressNoteWatcher = false
    private var currentDetail: AnimeRelease? = null
    private var backCallback: Any? = null

    // UI references
    private lateinit var rootContainer: FrameLayout
    private lateinit var homeView: LinearLayout
    private lateinit var statsView: ScrollView
    private lateinit var detailView: ScrollView

    private lateinit var countBadge: TextView
    private lateinit var updateBtn: TextView
    private lateinit var cloudBtn: TextView
    private lateinit var syncNowBtn: TextView
    private lateinit var cloudStatusText: TextView
    private lateinit var searchInput: EditText
    private lateinit var clearSearchBtn: TextView
    private lateinit var searchPanel: LinearLayout
    private lateinit var searchProgress: ProgressBar
    private lateinit var searchStatusLabel: TextView
    private lateinit var searchListView: ListView
    private lateinit var tabsRow: LinearLayout
    private lateinit var emptyStateView: LinearLayout
    private lateinit var emptyTitleTv: TextView
    private lateinit var watchedListView: ListView

    // Detail UI references
    private lateinit var detailPoster: ImageView
    private lateinit var detailTitle: TextView
    private lateinit var detailEngTitle: TextView
    private lateinit var detailChipsRow: LinearLayout
    private lateinit var detailGenresText: TextView
    private lateinit var detailDesc: TextView
    private lateinit var detailRefreshBtn: TextView
    private lateinit var detailStatusRow: LinearLayout
    private lateinit var detailRatingRow: LinearLayout
    private lateinit var detailNoteInput: EditText
    private lateinit var detailProgressText: TextView

    // Online Player UI references
    private lateinit var playerContainer: FrameLayout
    private lateinit var detailWebView: WebView
    private lateinit var playerStatusText: TextView
    private lateinit var playerFullscreenBtn: TextView
    private lateinit var playerOpenBrowserBtn: TextView
    private lateinit var tabKodikBtn: TextView
    private lateinit var tabAniLibertyBtn: TextView
    private lateinit var alControlsContainer: LinearLayout
    private lateinit var q1080Btn: TextView
    private lateinit var q720Btn: TextView
    private lateinit var q480Btn: TextView
    private lateinit var alEpisodesRow: LinearLayout

    private enum class PlayerTab { Kodik, AniLiberty }

    private var currentDetailToken = 0L
    private var playerTab = PlayerTab.Kodik
    private var isMetaFetching = false
    private var kodikProbing = false
    private var resolvedKodikUrl: String? = null
    private var kodikError: String? = null
    private var alEpisodesLoading = false
    private var alEpisodes: List<AnimeEpisode> = emptyList()
    private var alEpisodesError: String? = null
    private var alSelectedEp = 0
    private var alSelectedQuality = 1080
    private var pendingResumeEpisode: Int? = null
    private var pendingResumeSec: Int = 0
    private var loadedWebContentKey: String? = null
    private var currentBrowserUrl: String? = null
    private var customVideoView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var isNativeFullscreen = false
    private var nativeFullscreenOverlay: FrameLayout? = null

    private val searchResults = ArrayList<AnimeRelease>()
    private val flatRows = ArrayList<WatchedRow>()

    private lateinit var searchAdapter: SearchAdapter
    private lateinit var watchedAdapter: WatchedAdapter

    companion object {
        private const val REQ_EXPORT_TXT = 1001
        private const val REQ_IMPORT_TXT = 1002
        private const val APP_VERSION = "v1.3.0"
        private const val APP_VERSION_NUM = "1.3.0"
        private const val GITHUB_OWNER = "Lainy1"
        private const val GITHUB_REPO = "lainy-anime-tracker"
        private const val AUTO_SYNC_INTERVAL_MS = 300_000L
    }

    sealed class WatchedRow {
        data class Single(val groupIdx: Int, val origIdx: Int, val entry: WatchedEntry) : WatchedRow()
        data class Folder(val groupIdx: Int, val group: WatchedGroup, val isOpen: Boolean) : WatchedRow()
        data class Child(val origIdx: Int, val entry: WatchedEntry) : WatchedRow()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        watched = Storage.loadWatched(this)
        session = FirebaseClient.loadSession(this)
        localUpdatedAt = Storage.loadLocalUpdatedAt(this)

        buildUi()
        refreshWatchedUi()
        updateCloudHeader()

        if (session != null) {
            runAutoSyncCycle(silent = true)
        }
        startOngoingCheck()
        checkGithubUpdates()
    }

    override fun onResume() {
        super.onResume()
        startAutoSyncLoop()
        if (session != null && System.currentTimeMillis() - lastAutoSyncCheckMs >= 15_000L) {
            runAutoSyncCycle(silent = true)
        }
    }

    override fun onPause() {
        super.onPause()
        stopAutoSyncLoop()
        if (isDirty && session != null && !cloudBusy) {
            dirtyPushRunnable?.let { mainHandler.removeCallbacks(it) }
            dirtyPushRunnable = null
            pushCloudSnapshotAsync()
        }
    }

    override fun onBackPressed() {
        handleBackPress()
    }

    private fun handleBackPress() {
        when {
            customVideoView != null -> hideCustomVideoView()
            isNativeFullscreen -> exitNativePlayerFullscreen()
            detailView.visibility == View.VISIBLE -> closeDetail()
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data?.data == null) return
        val uri: Uri = data.data!!

        if (requestCode == REQ_EXPORT_TXT) {
            try {
                val txt = Storage.buildExportTxt(watched)
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(txt.toByteArray(Charsets.UTF_8))
                }
                showToast("Список успешно сохранён в .txt")
            } catch (e: Exception) {
                showToast("Ошибка экспорта: ${e.message}")
            }
        } else if (requestCode == REQ_IMPORT_TXT) {
            try {
                val content = contentResolver.openInputStream(uri)?.use { inp ->
                    inp.bufferedReader(Charsets.UTF_8).readText()
                } ?: ""
                val added = Storage.importWatchedTxt(content, watched)
                if (added > 0) {
                    persistAndSync()
                    refreshWatchedUi()
                    showToast("Импортировано новых тайтлов: $added")
                } else {
                    showToast("Новых тайтлов не найдено")
                }
            } catch (e: Exception) {
                showToast("Ошибка импорта: ${e.message}")
            }
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun roundedBg(fillColor: Int, radiusDp: Int = 8, strokeColor: Int? = null): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != null) {
                setStroke(dp(1), strokeColor)
            }
        }
    }

    private fun buildUi() {
        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0B0D13"))
            descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            setOnApplyWindowInsetsListener { v, insets ->
                if (customVideoView != null || isNativeFullscreen) {
                    v.setPadding(0, 0, 0, 0)
                    return@setOnApplyWindowInsetsListener insets
                }
                val (left, top, right, bottom) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                    intArrayOf(sys.left, sys.top, sys.right, sys.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    intArrayOf(
                        insets.systemWindowInsetLeft,
                        insets.systemWindowInsetTop,
                        insets.systemWindowInsetRight,
                        insets.systemWindowInsetBottom
                    )
                }
                v.setPadding(left, top, right, bottom)
                insets
            }
        }

        // --- HOME VIEW ---
        homeView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            setPadding(dp(12), dp(10), dp(12), dp(8))
        }

        // Top bar: Logo + Title + Counter
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val logoView = ImageView(this).apply {
            setImageResource(R.drawable.ic_header_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(8) }
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val appTitle = TextView(this).apply {
            text = "Lainy Anime Tracker ✦"
            textSize = 18.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F0F6FF"))
        }
        val appVersion = TextView(this).apply {
            text = APP_VERSION
            textSize = 11f
            setTextColor(Color.parseColor("#7E8DA8"))
        }
        titleCol.addView(appTitle)
        titleCol.addView(appVersion)

        countBadge = TextView(this).apply {
            text = "✦ Всего: 0"
            textSize = 12f
            setTextColor(Color.parseColor("#00E5FF"))
            background = roundedBg(Color.parseColor("#161B2A"), 8, Color.parseColor("#00E5FF"))
            setPadding(dp(10), dp(5), dp(10), dp(5))
        }

        topRow.addView(logoView)
        topRow.addView(titleCol)
        topRow.addView(countBadge)
        homeView.addView(topRow)

        // Action buttons row (scrollable horizontally for small screens)
        val actionsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        updateBtn = makeChipButton("⬆ Обновить", "#00E5FF", "#0B0D13") {}
        updateBtn.setTypeface(null, Typeface.BOLD)
        updateBtn.visibility = View.GONE

        cloudBtn = makeChipButton("✨ Войти / Облако", "#2A163E", "#F5C8FF") {
            showAuthDialog()
        }
        syncNowBtn = makeChipButton("↻ Синхр.", "#142C3A", "#00E5FF") {
            runAutoSyncCycle(silent = false)
        }
        syncNowBtn.visibility = View.GONE

        val exportBtn = makeChipButton("Сохранить в .txt", "#161B2A", "#DCE6FA") {
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "text/plain"
                putExtra(Intent.EXTRA_TITLE, "anime_list.txt")
            }
            startActivityForResult(intent, REQ_EXPORT_TXT)
        }
        val importBtn = makeChipButton("Загрузить из .txt", "#161B2A", "#DCE6FA") {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "text/plain"
            }
            startActivityForResult(intent, REQ_IMPORT_TXT)
        }

        actionsRow.addView(updateBtn, marginEndParams(dp(6)))
        actionsRow.addView(cloudBtn, marginEndParams(dp(6)))
        actionsRow.addView(syncNowBtn, marginEndParams(dp(6)))
        actionsRow.addView(exportBtn, marginEndParams(dp(6)))
        actionsRow.addView(importBtn)
        actionsScroll.addView(actionsRow)
        homeView.addView(actionsScroll)

        cloudStatusText = TextView(this).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#78E1A5"))
            visibility = View.GONE
            setPadding(0, dp(4), 0, 0)
        }
        homeView.addView(cloudStatusText)

        // Search Bar (in static header outside dynamic list views)
        val searchBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(Color.parseColor("#1C202A"), 8, Color.parseColor("#384154"))
            setPadding(dp(12), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        searchInput = EditText(this).apply {
            hint = "Поиск аниме, ссылка или ID..."
            setHintTextColor(Color.parseColor("#78808E"))
            setTextColor(Color.parseColor("#F0F4FA"))
            highlightColor = Color.parseColor("#4D00E5FF")
            textSize = 15f
            background = null
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(0, dp(6), dp(6), dp(6))
        }

        clearSearchBtn = TextView(this).apply {
            text = "✕"
            textSize = 16f
            setTextColor(Color.parseColor("#8C96A8"))
            setPadding(dp(8), dp(4), dp(6), dp(4))
            visibility = View.GONE
            setOnClickListener {
                searchInput.setText("")
            }
        }

        searchBox.addView(searchInput)
        searchBox.addView(clearSearchBtn)
        homeView.addView(searchBox)

        // Search Results Panel
        searchPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(Color.parseColor("#181C25"), 8, Color.parseColor("#343E52"))
            setPadding(dp(8), dp(8), dp(8), dp(8))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(250)
            ).apply { topMargin = dp(8) }
        }

        val searchHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        searchProgress = ProgressBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) }
            visibility = View.GONE
        }
        searchStatusLabel = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#AAB4C3"))
        }
        searchHeader.addView(searchProgress)
        searchHeader.addView(searchStatusLabel)
        searchPanel.addView(searchHeader)

        searchAdapter = SearchAdapter()
        searchListView = ListView(this).apply {
            adapter = searchAdapter
            isFocusable = false
            isFocusableInTouchMode = false
            divider = null
            dividerHeight = dp(6)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply { topMargin = dp(4) }
            setOnItemClickListener { _, _, position, _ ->
                if (position in searchResults.indices) {
                    openDetail(searchResults[position])
                }
            }
        }
        searchPanel.addView(searchListView)
        homeView.addView(searchPanel)

        // Status Tabs Row
        val tabsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        tabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tabsScroll.addView(tabsRow)
        homeView.addView(tabsScroll)

        // Divider
        val divider = View(this).apply {
            setBackgroundColor(Color.parseColor("#283042"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(8)
            }
        }
        homeView.addView(divider)

        // Empty State
        emptyStateView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(40), dp(20), dp(40))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        emptyTitleTv = TextView(this).apply {
            text = "Список пока пуст"
            textSize = 17f
            setTextColor(Color.parseColor("#AFB6C4"))
            gravity = Gravity.CENTER
        }
        emptyStateView.addView(emptyTitleTv)
        emptyStateView.addView(TextView(this).apply {
            text = "Введите от 3 символов (или ссылку Shikimori / AniLiberty) в строку поиска сверху."
            textSize = 13.5f
            setTextColor(Color.parseColor("#78808E"))
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        })
        homeView.addView(emptyStateView)

        // Watched ListView
        watchedAdapter = WatchedAdapter()
        watchedListView = ListView(this).apply {
            adapter = watchedAdapter
            isFocusable = false
            isFocusableInTouchMode = false
            setDivider(null)
            dividerHeight = dp(5)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        homeView.addView(watchedListView)

        // Stats View
        statsView = ScrollView(this).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        homeView.addView(statsView)

        setupSearchWatcher()

        // --- DETAIL VIEW ---
        detailView = buildDetailView()
        detailView.visibility = View.GONE

        rootContainer.addView(homeView)
        rootContainer.addView(detailView)
        setContentView(rootContainer)
    }

    private fun buildDetailView(): ScrollView {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#11141B"))
            isFillViewport = true
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(24))
        }

        val topDetailRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val backBtn = makeChipButton("← Назад к списку", "#232936", "#D7E0F0") {
            closeDetail()
        }
        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 0, 1f)
        }
        detailRefreshBtn = makeChipButton("↻ Обновить данные", "#142230", "#00E5FF") {
            forceRefreshCurrentDetail()
        }
        topDetailRow.addView(backBtn)
        topDetailRow.addView(spacer)
        topDetailRow.addView(detailRefreshBtn)
        container.addView(topDetailRow)

        detailPoster = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = roundedBg(Color.parseColor("#1A1E27"), 8)
            layoutParams = LinearLayout.LayoutParams(
                dp(180),
                dp(255)
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(14)
            }
        }
        container.addView(detailPoster)

        detailTitle = TextView(this).apply {
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F0F4FA"))
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        container.addView(detailTitle)

        detailEngTitle = TextView(this).apply {
            textSize = 13.5f
            setTextColor(Color.parseColor("#9AA5B8"))
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(4), 0, 0)
        }
        container.addView(detailEngTitle)

        val chipsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        detailChipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        chipsScroll.addView(detailChipsRow)
        container.addView(chipsScroll)

        // Status selector row
        val statusScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        detailStatusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusScroll.addView(detailStatusRow)
        container.addView(statusScroll)

        // Rating 1..10 ★ row
        val ratingScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        detailRatingRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        ratingScroll.addView(detailRatingRow)
        container.addView(ratingScroll)

        // Personal note
        detailNoteInput = EditText(this).apply {
            hint = "Личная заметка к тайтлу..."
            setHintTextColor(Color.parseColor("#78808E"))
            setTextColor(Color.parseColor("#F0F4FA"))
            highlightColor = Color.parseColor("#4D00E5FF")
            textSize = 13.5f
            isSingleLine = true
            background = roundedBg(Color.parseColor("#181C28"), 8, Color.parseColor("#323B54"))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        detailNoteInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (suppressNoteWatcher) return
                val text = s?.toString() ?: ""
                noteSaveRunnable?.let { mainHandler.removeCallbacks(it) }
                val r = Runnable { saveDetailNote(text) }
                noteSaveRunnable = r
                mainHandler.postDelayed(r, 400L)
            }
        })
        container.addView(detailNoteInput)

        detailProgressText = TextView(this).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor("#00E5FF"))
            setPadding(0, dp(6), 0, 0)
            visibility = View.GONE
        }
        container.addView(detailProgressText)

        detailDesc = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#CDD5E3"))
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(14), 0, 0)
        }
        container.addView(detailDesc)

        detailGenresText = TextView(this).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor("#8CA0C4"))
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }
        container.addView(detailGenresText)

        // --- ONLINE PLAYER SECTION ---
        val playerHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(18) }
        }
        val playerTitle = TextView(this).apply {
            text = "▶ Онлайн-плеер"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F0F4FA"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        playerFullscreenBtn = makeChipButton("На весь экран", "#1B2234", "#00E5FF") {
            if (isNativeFullscreen) exitNativePlayerFullscreen() else enterNativePlayerFullscreen()
        }
        playerOpenBrowserBtn = makeChipButton("В браузере", "#1B2234", "#DCE6FA") {
            val url = currentBrowserUrl ?: return@makeChipButton
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {
                showToast("Не удалось открыть браузер")
            }
        }
        playerHeaderRow.addView(playerTitle)
        playerHeaderRow.addView(playerFullscreenBtn, marginEndParams(dp(6)))
        playerHeaderRow.addView(playerOpenBrowserBtn)
        container.addView(playerHeaderRow)

        // Source switcher: Kodik vs AniLiberty (HLS)
        val sourceScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val sourceRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tabKodikBtn = makeChipButton("Kodik (все озвучки)", "#1B2234", "#DCE6FA") {
            selectPlayerTab(PlayerTab.Kodik)
        }
        tabAniLibertyBtn = makeChipButton("AniLiberty (HLS)", "#1B2234", "#DCE6FA") {
            selectPlayerTab(PlayerTab.AniLiberty)
        }
        sourceRow.addView(tabKodikBtn, marginEndParams(dp(8)))
        sourceRow.addView(tabAniLibertyBtn)
        sourceScroll.addView(sourceRow)
        container.addView(sourceScroll)

        // AniLiberty HLS quality & episode controls
        alControlsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val qualityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        qualityRow.addView(TextView(this).apply {
            text = "Качество:"
            textSize = 12f
            setTextColor(Color.parseColor("#8CA0C4"))
            layoutParams = marginEndParams(dp(8))
        })
        q1080Btn = makeChipButton("1080p", "#1A202E", "#A5B2C8") {
            alSelectedQuality = 1080
            updatePlayerUi()
        }
        q720Btn = makeChipButton("720p", "#1A202E", "#A5B2C8") {
            alSelectedQuality = 720
            updatePlayerUi()
        }
        q480Btn = makeChipButton("480p", "#1A202E", "#A5B2C8") {
            alSelectedQuality = 480
            updatePlayerUi()
        }
        qualityRow.addView(q1080Btn, marginEndParams(dp(6)))
        qualityRow.addView(q720Btn, marginEndParams(dp(6)))
        qualityRow.addView(q480Btn)
        alControlsContainer.addView(qualityRow)

        val episodesScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        alEpisodesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        episodesScroll.addView(alEpisodesRow)
        alControlsContainer.addView(episodesScroll)
        container.addView(alControlsContainer)

        playerStatusText = TextView(this).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor("#8CA0C4"))
            setPadding(0, dp(6), 0, dp(6))
        }
        container.addView(playerStatusText)

        val playerWidthPx = (resources.displayMetrics.widthPixels - dp(28)).coerceAtLeast(dp(240))
        val playerHeightPx = (playerWidthPx * 9 / 16).coerceAtLeast(dp(210))
        playerContainer = FrameLayout(this).apply {
            background = roundedBg(Color.parseColor("#080A0F"), 8, Color.parseColor("#2A3244"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                playerHeightPx
            ).apply { topMargin = dp(6) }
        }

        detailWebView = createPlayerWebView()
        playerContainer.addView(
            detailWebView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        container.addView(playerContainer)

        scroll.addView(container)
        return scroll
    }

    private inner class PlayerJsBridge {
        @JavascriptInterface
        fun onProgress(episode: Int, sec: Int) {
            mainHandler.post {
                handlePlayerProgress(episode, sec, ended = false)
            }
        }

        @JavascriptInterface
        fun onEnded(episode: Int, sec: Int) {
            mainHandler.post {
                handlePlayerProgress(episode, sec, ended = true)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility", "AddJavascriptInterface")
    private fun createPlayerWebView(): WebView {
        return WebView(this).apply {
            setBackgroundColor(Color.parseColor("#080A0F"))
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                loadWithOverviewMode = true
                useWideViewPort = true
                allowContentAccess = true
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
            addJavascriptInterface(PlayerJsBridge(), "LainyPlayer")
            webViewClient = object : WebViewClient() {}
            webChromeClient = object : WebChromeClient() {
                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (view == null) return
                    customVideoView?.let { rootContainer.removeView(it) }
                    customVideoView = view
                    customViewCallback = callback
                    view.setBackgroundColor(Color.BLACK)
                    rootContainer.addView(
                        view,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                    applyFullscreenSystemUi(true)
                }

                override fun onHideCustomView() {
                    hideCustomVideoView()
                }
            }
            setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                    }
                }
                false
            }
        }
    }

    private fun applyFullscreenSystemUi(fullscreen: Boolean) {
        if (fullscreen) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            rootContainer.setPadding(0, 0, 0, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.insetsController?.let { controller ->
                    controller.hide(WindowInsets.Type.systemBars())
                    controller.systemBarsBehavior =
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    )
            }
        } else {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.insetsController?.show(WindowInsets.Type.systemBars())
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
            }
            rootContainer.requestApplyInsets()
        }
    }

    private fun hideCustomVideoView() {
        customVideoView?.let { rootContainer.removeView(it) }
        customVideoView = null
        val cb = customViewCallback
        customViewCallback = null
        cb?.onCustomViewHidden()
        if (!isNativeFullscreen) {
            applyFullscreenSystemUi(false)
        }
    }

    private fun enterNativePlayerFullscreen() {
        if (isNativeFullscreen) return
        (detailWebView.parent as? ViewGroup)?.removeView(detailWebView)

        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        overlay.addView(
            detailWebView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        val exitBtn = TextView(this).apply {
            text = "✕ Свернуть"
            textSize = 12.5f
            setTextColor(Color.parseColor("#00E5FF"))
            background = roundedBg(Color.parseColor("#CC161B2A"), 6, Color.parseColor("#00E5FF"))
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { exitNativePlayerFullscreen() }
        }
        val exitLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply {
            topMargin = dp(12)
            marginEnd = dp(16)
        }
        overlay.addView(exitBtn, exitLp)

        rootContainer.addView(
            overlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        nativeFullscreenOverlay = overlay
        isNativeFullscreen = true
        applyFullscreenSystemUi(true)
    }

    private fun exitNativePlayerFullscreen() {
        if (!isNativeFullscreen) return
        isNativeFullscreen = false
        nativeFullscreenOverlay?.let { overlay ->
            overlay.removeView(detailWebView)
            rootContainer.removeView(overlay)
        }
        nativeFullscreenOverlay = null
        if (detailWebView.parent == null) {
            playerContainer.addView(
                detailWebView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        if (customVideoView == null) {
            applyFullscreenSystemUi(false)
        }
    }

    private fun setupSearchWatcher() {
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString()?.trim() ?: ""
                clearSearchBtn.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
                searchRunnable?.let { mainHandler.removeCallbacks(it) }

                val direct = AnimeApi.parseDirectLookup(q)
                if (direct == null && q.length < 3) {
                    latestSearchId++
                    searchPanel.visibility = View.GONE
                    searchResults.clear()
                    searchAdapter.notifyDataSetChanged()
                    return
                }

                val r = Runnable { triggerSearch(q) }
                searchRunnable = r
                mainHandler.postDelayed(r, 350L)
            }
        })
    }

    private fun triggerSearch(query: String) {
        val reqId = ++latestSearchId
        val direct = AnimeApi.parseDirectLookup(query)
        searchPanel.visibility = View.VISIBLE
        searchProgress.visibility = View.VISIBLE
        searchStatusLabel.text = if (direct != null) {
            "Открытие тайтла по ссылке / ID..."
        } else {
            "Поиск на AniLiberty и Shikimori..."
        }
        searchResults.clear()
        searchAdapter.notifyDataSetChanged()

        bgPool.execute {
            if (direct != null) {
                val res = AnimeApi.fetchReleaseByDirectLookup(direct)
                mainHandler.post {
                    if (reqId != latestSearchId) return@post
                    searchProgress.visibility = View.GONE
                    when (res) {
                        is ApiResult.Ok -> {
                            searchPanel.visibility = View.GONE
                            searchInput.setText("")
                            openDetail(res.value)
                        }
                        is ApiResult.Err -> {
                            searchStatusLabel.text = res.message
                        }
                    }
                }
            } else {
                val res = AnimeApi.searchReleases(query)
                mainHandler.post {
                    if (reqId != latestSearchId) return@post
                    searchProgress.visibility = View.GONE
                    when (res) {
                        is ApiResult.Ok -> {
                            searchResults.clear()
                            searchResults.addAll(res.value)
                            searchAdapter.notifyDataSetChanged()
                            searchStatusLabel.text = if (res.value.isEmpty()) "Ничего не найдено" else "Найдено: ${res.value.size}"
                        }
                        is ApiResult.Err -> {
                            searchStatusLabel.text = res.message
                        }
                    }
                }
            }
        }
    }

    private fun openDetail(release: AnimeRelease) {
        val token = ++currentDetailToken
        currentDetail = release
        homeView.visibility = View.GONE
        detailView.visibility = View.VISIBLE
        detailView.scrollTo(0, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backCallback == null) {
            val cb = OnBackInvokedCallback { handleBackPress() }
            backCallback = cb
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                cb
            )
        }

        pendingResumeEpisode = null
        pendingResumeSec = 0
        val existingIdx = findWatchedIndex(release)
        if (existingIdx >= 0) {
            val existing = watched[existingIdx]
            if (existing.hasNewEpisode) {
                watched[existingIdx] = existing.copy(hasNewEpisode = false)
                persistAndSync()
                refreshWatchedUi()
            }
            if (existing.currentEpisode > 0) {
                pendingResumeEpisode = existing.currentEpisode
                pendingResumeSec = existing.timestampSec
            }
        }

        detailTitle.text = release.displayTitle()
        val eng = release.englishTitle?.takeIf { it.isNotBlank() && it != release.displayTitle() }
        detailEngTitle.text = eng ?: ""
        detailEngTitle.visibility = if (eng != null) View.VISIBLE else View.GONE

        ImageLoader.loadInto(this, release.posterUrl ?: release.thumbUrl, detailPoster, 500)
        renderDetailMeta(release)

        // Reset player state
        playerTab = if (release.source == AnimeSource.AniLiberty && release.id > 0L) {
            PlayerTab.AniLiberty
        } else {
            PlayerTab.Kodik
        }
        kodikProbing = false
        resolvedKodikUrl = null
        kodikError = null
        alEpisodesLoading = false
        alEpisodes = emptyList()
        alEpisodesError = null
        alSelectedEp = 0
        alEpisodesRow.removeAllViews()
        loadedWebContentKey = null
        currentBrowserUrl = null
        detailWebView.loadUrl("about:blank")
        detailWebView.onPause()

        val initialShId = release.effectiveShikimoriId()
        val suspectAlMeta = release.id == 0L &&
            (release.posterUrl?.contains("aniliberty", ignoreCase = true) == true)
        val needsMetaFetch = initialShId == null ||
            release.posterUrl.isNullOrBlank() ||
            release.description.isNullOrBlank() ||
            suspectAlMeta
        isMetaFetching = needsMetaFetch

        val desc = release.description?.takeIf { it.isNotBlank() }
        if (desc != null) {
            detailDesc.text = desc
        } else {
            detailDesc.text = if (needsMetaFetch) "Загрузка описания и постера..." else "Описание отсутствует."
        }

        // Always load AniLiberty HLS episodes in background for switcher & automatic fallback
        startAniLibertyEpisodesFetch(token, release)

        if (initialShId != null) {
            startKodikProbe(token, initialShId)
        } else {
            updatePlayerUi()
        }

        if (needsMetaFetch) {
            fetchAndApplyDetailMetadata(token, release, forceOverwrite = false, checkStaleAl = suspectAlMeta)
        }

        updateDetailControls()
    }

    private fun forceRefreshCurrentDetail() {
        val active = currentDetail ?: return
        val token = currentDetailToken
        detailRefreshBtn.isEnabled = false
        detailRefreshBtn.text = "↻ Обновление..."
        isMetaFetching = true
        fetchAndApplyDetailMetadata(token, active, forceOverwrite = true, checkStaleAl = false)
    }

    private fun fetchAndApplyDetailMetadata(
        token: Long,
        release: AnimeRelease,
        forceOverwrite: Boolean,
        checkStaleAl: Boolean
    ) {
        val targetTitleKey = Storage.normalizeTitleKey(release.displayTitle())
        val targetId = release.id
        val targetSource = release.source
        val initialShId = release.effectiveShikimoriId()

        bgPool.execute {
            val meta = AnimeApi.fetchMetadata(
                title = release.displayTitle(),
                englishTitle = release.englishTitle,
                source = targetSource,
                id = targetId,
                existingShikimoriId = initialShId,
                checkStaleAniLiberty = checkStaleAl
            )
            mainHandler.post {
                if (meta != null) {
                    var cacheUpdated = false
                    val replaceFromShikimori = forceOverwrite || (meta.fromShikimori && meta.replaceExistingMeta)
                    for (i in watched.indices) {
                        val w = watched[i]
                        val match = (targetId > 0L && w.id == targetId && w.source == targetSource) ||
                            Storage.normalizeTitleKey(w.title) == targetTitleKey
                        if (match) {
                            val shouldReplaceEntryAl = forceOverwrite || (
                                replaceFromShikimori &&
                                    w.id == 0L &&
                                    (w.posterUrl?.contains("aniliberty", ignoreCase = true) == true)
                                )
                            val nextPoster = if (shouldReplaceEntryAl) {
                                meta.posterUrl ?: w.posterUrl
                            } else {
                                w.posterUrl?.takeIf { it.isNotBlank() } ?: meta.posterUrl
                            }
                            val nextThumb = if (shouldReplaceEntryAl) {
                                meta.thumbUrl ?: w.thumbUrl
                            } else {
                                w.thumbUrl?.takeIf { it.isNotBlank() } ?: meta.thumbUrl
                            }
                            val nextDesc = if (shouldReplaceEntryAl) {
                                meta.description ?: w.description
                            } else {
                                w.description?.takeIf { it.isNotBlank() } ?: meta.description
                            }
                            val nextShId = if (forceOverwrite) (meta.shikimoriId ?: w.shikimoriId) else (w.shikimoriId?.takeIf { it > 0L } ?: meta.shikimoriId)
                            val nextEp = if (forceOverwrite) (meta.episodesTotal ?: w.episodesTotal) else (w.episodesTotal ?: meta.episodesTotal)
                            val nextTotalEp = maxOf(w.totalEpisodes, nextEp ?: 0)
                            val nextYear = if (forceOverwrite) (meta.year ?: w.year) else (w.year ?: meta.year)
                            val nextType = if (forceOverwrite) (meta.releaseType ?: w.releaseType) else (w.releaseType ?: meta.releaseType)
                            val nextAge = if (forceOverwrite) (meta.ageRating ?: w.ageRating) else (w.ageRating ?: meta.ageRating)
                            val nextGenres = if (forceOverwrite && meta.genres.isNotEmpty()) meta.genres else if (w.genres.isNotEmpty()) w.genres else meta.genres
                            if (nextPoster != w.posterUrl || nextThumb != w.thumbUrl ||
                                nextDesc != w.description || nextShId != w.shikimoriId ||
                                nextEp != w.episodesTotal || nextTotalEp != w.totalEpisodes ||
                                nextYear != w.year || nextType != w.releaseType || nextGenres != w.genres
                            ) {
                                watched[i] = w.copy(
                                    posterUrl = nextPoster,
                                    thumbUrl = nextThumb,
                                    description = nextDesc,
                                    shikimoriId = nextShId,
                                    episodesTotal = nextEp,
                                    totalEpisodes = nextTotalEp,
                                    year = nextYear,
                                    releaseType = nextType,
                                    ageRating = nextAge,
                                    genres = nextGenres
                                )
                                cacheUpdated = true
                            }
                        }
                    }
                    if (cacheUpdated) {
                        persistAndSync()
                        refreshWatchedUi()
                    }
                }

                if (token != currentDetailToken) return@post
                isMetaFetching = false
                detailRefreshBtn.isEnabled = true
                detailRefreshBtn.text = "↻ Обновить данные"

                val active = currentDetail ?: return@post
                if (meta != null) {
                    val replaceAl = forceOverwrite || (meta.fromShikimori && meta.replaceExistingMeta)
                    val updatedRelease = active.copy(
                        posterUrl = if (replaceAl) {
                            meta.posterUrl ?: active.posterUrl
                        } else {
                            active.posterUrl?.takeIf { it.isNotBlank() } ?: meta.posterUrl
                        },
                        thumbUrl = if (replaceAl) {
                            meta.thumbUrl ?: active.thumbUrl
                        } else {
                            active.thumbUrl?.takeIf { it.isNotBlank() } ?: meta.thumbUrl
                        },
                        description = if (replaceAl) {
                            meta.description ?: active.description
                        } else {
                            active.description?.takeIf { it.isNotBlank() } ?: meta.description
                        },
                        shikimoriId = if (forceOverwrite) (meta.shikimoriId ?: active.shikimoriId) else (active.shikimoriId?.takeIf { it > 0L } ?: meta.shikimoriId),
                        episodesTotal = if (forceOverwrite) (meta.episodesTotal ?: active.episodesTotal) else (active.episodesTotal ?: meta.episodesTotal),
                        year = if (forceOverwrite) (meta.year ?: active.year) else (active.year ?: meta.year),
                        releaseType = if (forceOverwrite) (meta.releaseType ?: active.releaseType) else (active.releaseType ?: meta.releaseType),
                        ageRating = if (forceOverwrite) (meta.ageRating ?: active.ageRating) else (active.ageRating ?: meta.ageRating),
                        genres = if (forceOverwrite && meta.genres.isNotEmpty()) meta.genres else if (active.genres.isNotEmpty()) active.genres else meta.genres
                    )
                    currentDetail = updatedRelease
                    if ((forceOverwrite || updatedRelease.posterUrl != active.posterUrl) && !updatedRelease.posterUrl.isNullOrBlank()) {
                        ImageLoader.loadInto(this, updatedRelease.posterUrl, detailPoster, 500)
                    }
                    renderDetailMeta(updatedRelease)
                    detailDesc.text = updatedRelease.description?.takeIf { it.isNotBlank() }
                        ?: "Описание отсутствует."
                    if (forceOverwrite) {
                        showToast("Данные тайтла обновлены")
                    }

                    val shId = updatedRelease.effectiveShikimoriId()
                    if (shId != null) {
                        if (!kodikProbing && resolvedKodikUrl == null && kodikError == null) {
                            startKodikProbe(token, shId)
                        } else {
                            updatePlayerUi()
                        }
                    } else {
                        if (playerTab == PlayerTab.Kodik && alEpisodes.isNotEmpty()) {
                            playerTab = PlayerTab.AniLiberty
                        }
                        updatePlayerUi()
                    }
                } else {
                    if (forceOverwrite) {
                        showToast("Не удалось обновить данные")
                    }
                    if (active.description.isNullOrBlank()) {
                        detailDesc.text = "Описание отсутствует."
                    }
                    if (active.effectiveShikimoriId() == null &&
                        playerTab == PlayerTab.Kodik &&
                        alEpisodes.isNotEmpty()
                    ) {
                        playerTab = PlayerTab.AniLiberty
                    }
                    updatePlayerUi()
                }
            }
        }
    }

    private fun renderDetailMeta(release: AnimeRelease) {
        detailChipsRow.removeAllViews()
        addInfoChip(release.source.badge, isAccent = true)
        release.year?.let { addInfoChip("$it г.") }
        release.releaseType?.let { addInfoChip(it) }
        release.episodesTotal?.let { addInfoChip("$it эп.") }
        release.ageRating?.let { addInfoChip(it) }

        if (release.genres.isNotEmpty()) {
            detailGenresText.visibility = View.VISIBLE
            detailGenresText.text = "Жанры: ${release.genres.joinToString(", ")}"
        } else {
            detailGenresText.visibility = View.GONE
        }
    }

    private fun selectPlayerTab(tab: PlayerTab) {
        if (playerTab == tab) return
        playerTab = tab
        if (tab == PlayerTab.Kodik) {
            val shId = currentDetail?.effectiveShikimoriId()
            if (shId != null && !kodikProbing && resolvedKodikUrl == null) {
                startKodikProbe(currentDetailToken, shId)
                return
            }
        }
        updatePlayerUi()
    }

    private fun startKodikProbe(token: Long, shikimoriId: Long) {
        kodikProbing = true
        kodikError = null
        resolvedKodikUrl = null
        updatePlayerUi()

        bgPool.execute {
            val res = AnimeApi.probeKodikPlayerUrl(shikimoriId)
            mainHandler.post {
                if (token != currentDetailToken) return@post
                kodikProbing = false
                when (res) {
                    is ApiResult.Ok -> {
                        resolvedKodikUrl = res.value
                        kodikError = null
                    }
                    is ApiResult.Err -> {
                        resolvedKodikUrl = null
                        kodikError = res.message
                        if (playerTab == PlayerTab.Kodik && alEpisodes.isNotEmpty()) {
                            playerTab = PlayerTab.AniLiberty
                        }
                    }
                }
                updatePlayerUi()
            }
        }
    }

    private fun startAniLibertyEpisodesFetch(token: Long, release: AnimeRelease) {
        alEpisodesLoading = true
        alEpisodesError = null
        alEpisodes = emptyList()
        alSelectedEp = 0
        updatePlayerUi()

        val title = release.displayTitle()
        val eng = release.englishTitle
        val source = release.source
        val id = release.id
        bgPool.execute {
            val res = AnimeApi.fetchAniLibertyEpisodes(title, eng, source, id)
            mainHandler.post {
                if (token != currentDetailToken) return@post
                alEpisodesLoading = false
                when (res) {
                    is ApiResult.Ok -> {
                        alEpisodes = res.value
                        alEpisodesError = null
                        val targetEp = pendingResumeEpisode
                        pendingResumeEpisode = null
                        alSelectedEp = if (targetEp != null && targetEp > 0) {
                            val byOrd = alEpisodes.indexOfFirst {
                                (it.ordinal?.let { o -> Math.round(o).toInt() } ?: -1) == targetEp
                            }
                            if (byOrd >= 0) byOrd else (targetEp - 1).coerceIn(0, (alEpisodes.size - 1).coerceAtLeast(0))
                        } else {
                            0
                        }
                        if (alEpisodes.isNotEmpty()) {
                            val activeRel = currentDetail
                            if (activeRel != null) {
                                if (activeRel.episodesTotal == null) {
                                    currentDetail = activeRel.copy(episodesTotal = alEpisodes.size)
                                    renderDetailMeta(currentDetail!!)
                                }
                                val wIdx = findWatchedIndex(activeRel)
                                if (wIdx >= 0 && watched[wIdx].effectiveTotalEpisodes() == 0) {
                                    watched[wIdx] = watched[wIdx].copy(
                                        episodesTotal = alEpisodes.size,
                                        totalEpisodes = alEpisodes.size
                                    )
                                    persistAndSync()
                                    refreshWatchedUi()
                                }
                            }
                        }
                        rebuildEpisodeButtons()
                        val noShId = currentDetail?.effectiveShikimoriId() == null && !isMetaFetching
                        if (playerTab == PlayerTab.Kodik && alEpisodes.isNotEmpty() && (kodikError != null || noShId)) {
                            playerTab = PlayerTab.AniLiberty
                        }
                    }
                    is ApiResult.Err -> {
                        alEpisodes = emptyList()
                        alEpisodesError = res.message
                    }
                }
                updatePlayerUi()
            }
        }
    }

    private fun episodeNumberAt(idx: Int): Int {
        val ep = alEpisodes.getOrNull(idx)
        return ep?.ordinal?.let { Math.round(it).toInt().coerceAtLeast(1) } ?: (idx + 1)
    }

    private fun rebuildEpisodeButtons() {
        alEpisodesRow.removeAllViews()
        for ((idx, ep) in alEpisodes.withIndex()) {
            val label = ep.ordinal?.let { o ->
                val rounded = Math.round(o)
                if (Math.abs(o - rounded) < 0.01) rounded.toString() else o.toString()
            } ?: (idx + 1).toString()

            val btn = TextView(this).apply {
                text = label
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                minWidth = dp(34)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setOnClickListener {
                    if (alSelectedEp != idx) {
                        alSelectedEp = idx
                        pendingResumeSec = 0
                        handlePlayerProgress(episodeNumberAt(idx), 0, ended = false)
                        updatePlayerUi()
                    }
                }
            }
            alEpisodesRow.addView(btn, marginEndParams(dp(6)))
        }
        updateEpisodeButtonsSelection()
    }

    private fun updateEpisodeButtonsSelection() {
        for (i in 0 until alEpisodesRow.childCount) {
            val btn = alEpisodesRow.getChildAt(i) as? TextView ?: continue
            val active = i == alSelectedEp
            btn.background = if (active) {
                roundedBg(Color.parseColor("#5C56E0"), 6, Color.parseColor("#00E5FF"))
            } else {
                roundedBg(Color.parseColor("#1A202E"), 6, Color.parseColor("#2E384E"))
            }
            btn.setTextColor(if (active) Color.WHITE else Color.parseColor("#C3CEE2"))
        }
    }

    private fun styleTabAndQualityButtons() {
        val kodikActive = playerTab == PlayerTab.Kodik
        tabKodikBtn.background = if (kodikActive) {
            roundedBg(Color.parseColor("#142C3A"), 6, Color.parseColor("#00E5FF"))
        } else {
            roundedBg(Color.parseColor("#1A202E"), 6, Color.parseColor("#2E384E"))
        }
        tabKodikBtn.setTextColor(if (kodikActive) Color.parseColor("#A0F8FF") else Color.parseColor("#A5B2C8"))

        tabAniLibertyBtn.background = if (!kodikActive) {
            roundedBg(Color.parseColor("#3A1230"), 6, Color.parseColor("#FF6EC7"))
        } else {
            roundedBg(Color.parseColor("#1A202E"), 6, Color.parseColor("#2E384E"))
        }
        tabAniLibertyBtn.setTextColor(if (!kodikActive) Color.parseColor("#FFC7EA") else Color.parseColor("#A5B2C8"))

        val qButtons = listOf(1080 to q1080Btn, 720 to q720Btn, 480 to q480Btn)
        for ((q, btn) in qButtons) {
            val active = alSelectedQuality == q
            btn.background = if (active) {
                roundedBg(Color.parseColor("#4276DA"), 5, Color.parseColor("#6D9DFF"))
            } else {
                roundedBg(Color.parseColor("#1A202E"), 5, Color.parseColor("#2E384E"))
            }
            btn.setTextColor(if (active) Color.WHITE else Color.parseColor("#A5B2C8"))
        }
    }

    private fun updatePlayerUi() {
        styleTabAndQualityButtons()
        updateEpisodeButtonsSelection()

        when (playerTab) {
            PlayerTab.Kodik -> {
                alControlsContainer.visibility = View.GONE
                val shId = currentDetail?.effectiveShikimoriId()
                if (shId == null) {
                    currentBrowserUrl = null
                    playerContainer.visibility = View.GONE
                    playerStatusText.visibility = View.VISIBLE
                    playerStatusText.text = if (isMetaFetching || alEpisodesLoading) {
                        "Поиск плеера (Kodik / Shikimori)..."
                    } else {
                        "Плеер не найден (отсутствует shikimori_id)"
                    }
                } else {
                    currentBrowserUrl = resolvedKodikUrl ?: "https://kodik.info/find-player?shikimoriID=$shId"
                    if (kodikProbing) {
                        playerContainer.visibility = View.GONE
                        playerStatusText.visibility = View.VISIBLE
                        playerStatusText.text = "Подключение к плееру Kodik..."
                    } else if (resolvedKodikUrl != null) {
                        val url = resolvedKodikUrl!!
                        playerStatusText.visibility = View.GONE
                        playerContainer.visibility = View.VISIBLE
                        val key = "kodik:$url"
                        if (loadedWebContentKey != key) {
                            loadedWebContentKey = key
                            detailWebView.onResume()
                            detailWebView.loadUrl(url, mapOf("Referer" to "https://shikimori.one/"))
                        }
                    } else if (kodikError != null) {
                        playerContainer.visibility = View.GONE
                        playerStatusText.visibility = View.VISIBLE
                        playerStatusText.text = if (alEpisodes.isNotEmpty()) {
                            "$kodikError — переключитесь на AniLiberty (HLS) или откройте в браузере"
                        } else {
                            kodikError
                        }
                    } else {
                        playerContainer.visibility = View.GONE
                        playerStatusText.visibility = View.VISIBLE
                        playerStatusText.text = "Подготовка плеера Kodik..."
                    }
                }
            }
            PlayerTab.AniLiberty -> {
                val fallbackKodikUrl = resolvedKodikUrl ?: currentDetail?.effectiveShikimoriId()?.let {
                    "https://kodik.info/find-player?shikimoriID=$it"
                }
                if (alEpisodesLoading) {
                    alControlsContainer.visibility = View.GONE
                    currentBrowserUrl = fallbackKodikUrl
                    playerContainer.visibility = View.GONE
                    playerStatusText.visibility = View.VISIBLE
                    playerStatusText.text = "Загрузка серий AniLiberty..."
                } else if (alEpisodesError != null) {
                    alControlsContainer.visibility = View.GONE
                    currentBrowserUrl = fallbackKodikUrl
                    playerContainer.visibility = View.GONE
                    playerStatusText.visibility = View.VISIBLE
                    playerStatusText.text = alEpisodesError
                } else if (alEpisodes.isNotEmpty()) {
                    alControlsContainer.visibility = View.VISIBLE
                    val idx = alSelectedEp.coerceIn(0, alEpisodes.size - 1)
                    alSelectedEp = idx
                    updateEpisodeButtonsSelection()
                    val ep = alEpisodes[idx]
                    val hlsUrl = when (alSelectedQuality) {
                        1080 -> ep.hls1080 ?: ep.hls720 ?: ep.hls480
                        720 -> ep.hls720 ?: ep.hls1080 ?: ep.hls480
                        else -> ep.hls480 ?: ep.hls720 ?: ep.hls1080
                    }
                    if (!hlsUrl.isNullOrBlank()) {
                        currentBrowserUrl = hlsUrl
                        playerStatusText.visibility = View.GONE
                        playerContainer.visibility = View.VISIBLE
                        val epNum = episodeNumberAt(idx)
                        val key = "hls:$epNum:$hlsUrl"
                        if (loadedWebContentKey != key) {
                            loadedWebContentKey = key
                            val startSec = pendingResumeSec
                            pendingResumeSec = 0
                            detailWebView.onResume()
                            detailWebView.loadDataWithBaseURL(
                                "https://aniliberty.top/",
                                buildHlsPlayerHtml(hlsUrl, epNum, startSec),
                                "text/html",
                                "UTF-8",
                                null
                            )
                        }
                    } else {
                        currentBrowserUrl = fallbackKodikUrl
                        playerContainer.visibility = View.GONE
                        playerStatusText.visibility = View.VISIBLE
                        playerStatusText.text = "Нет HLS-потока для выбранной серии"
                    }
                } else {
                    alControlsContainer.visibility = View.GONE
                    currentBrowserUrl = fallbackKodikUrl
                    playerContainer.visibility = View.GONE
                    playerStatusText.visibility = View.VISIBLE
                    playerStatusText.text = "Серии AniLiberty не найдены"
                }
            }
        }

        playerOpenBrowserBtn.visibility = if (currentBrowserUrl != null) View.VISIBLE else View.GONE
        playerFullscreenBtn.visibility = if (playerContainer.visibility == View.VISIBLE) View.VISIBLE else View.GONE
    }

    private fun buildHlsPlayerHtml(hlsUrl: String, episodeNum: Int, startSec: Int): String {
        val escaped = hlsUrl
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "")
            .replace("\r", "")
        return """<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0" />
<style>
  html, body { margin: 0; padding: 0; width: 100%; height: 100%; background: #080A0F; overflow: hidden; display: flex; align-items: center; justify-content: center; }
  video { width: 100%; height: 100%; outline: none; background: #000; object-fit: contain; }
</style>
<script src="https://cdn.jsdelivr.net/npm/hls.js@latest"></script>
</head>
<body>
<video id="v" controls autoplay playsinline></video>
<script>
  const src = "$escaped";
  const currentEpisode = $episodeNum;
  const resumeSec = $startSec;
  const video = document.getElementById('v');
  let didInitialSeek = false;
  let lastReportMs = 0;

  function applyResumeSeek() {
    if (!didInitialSeek && resumeSec > 2) {
      didInitialSeek = true;
      try {
        if (!Number.isFinite(video.duration) || resumeSec < video.duration - 2) {
          video.currentTime = resumeSec;
        }
      } catch (_) {}
    }
  }

  if (window.Hls && Hls.isSupported()) {
    const hls = new Hls();
    hls.loadSource(src);
    hls.attachMedia(video);
    hls.on(Hls.Events.MANIFEST_PARSED, applyResumeSeek);
  } else {
    video.src = src;
  }
  video.addEventListener('loadedmetadata', applyResumeSeek);

  video.addEventListener('timeupdate', () => {
    const now = Date.now();
    if (now - lastReportMs >= 10000) {
      lastReportMs = now;
      const sec = Math.max(0, Math.floor(video.currentTime || 0));
      try { window.LainyPlayer?.onProgress(currentEpisode, sec); } catch (_) {}
    }
  });
  video.addEventListener('pause', () => {
    if (!video.ended) {
      const sec = Math.max(0, Math.floor(video.currentTime || 0));
      try { window.LainyPlayer?.onProgress(currentEpisode, sec); } catch (_) {}
    }
  });
  video.addEventListener('ended', () => {
    const sec = Math.max(0, Math.floor(video.duration || video.currentTime || 0));
    try { window.LainyPlayer?.onEnded(currentEpisode, sec); } catch (_) {}
  });
  video.addEventListener('dblclick', () => {
    if (document.fullscreenElement || document.webkitFullscreenElement) {
      (document.exitFullscreen || document.webkitExitFullscreen)?.call(document)?.catch?.(() => {});
    } else {
      (video.requestFullscreen || video.webkitRequestFullscreen)?.call(video)?.catch?.(() => {});
    }
  });
</script>
</body>
</html>"""
    }

    private fun handlePlayerProgress(episode: Int, sec: Int, ended: Boolean) {
        val release = currentDetail ?: return
        if (episode <= 0) return
        var idx = findWatchedIndex(release)
        if (idx < 0) {
            watched.add(release.toWatchedEntry(STATUS_WATCHING))
            idx = watched.size - 1
        }
        val prev = watched[idx]
        val epHint = alEpisodes.size
        val nextTotal = maxOf(prev.effectiveTotalEpisodes(), epHint)
        var nextStatus = if (normalizeStatus(prev.status) == STATUS_PLANNED) STATUS_WATCHING else normalizeStatus(prev.status)
        var nextSec = if (ended) 0 else sec.coerceAtLeast(0)
        val completedSeason = ended && nextTotal > 0 && episode >= nextTotal
        if (completedSeason) {
            nextStatus = STATUS_WATCHED
            nextSec = 0
            showToast("Сезон завершён! Перенесено в «Просмотрено»")
        }
        watched[idx] = prev.copy(
            status = nextStatus,
            currentEpisode = episode,
            timestampSec = nextSec,
            totalEpisodes = nextTotal,
            episodesTotal = nextTotal.takeIf { it > 0 } ?: prev.episodesTotal,
            hasNewEpisode = false
        )
        persistAndSync()
        refreshWatchedUi()
        updateDetailControls()
    }

    private fun saveDetailNote(noteText: String) {
        val release = currentDetail ?: return
        var idx = findWatchedIndex(release)
        if (idx < 0) {
            if (noteText.isBlank()) return
            watched.add(release.toWatchedEntry(STATUS_WATCHED))
            idx = watched.size - 1
        }
        if (watched[idx].note != noteText) {
            watched[idx] = watched[idx].copy(note = noteText)
            persistAndSync()
            refreshWatchedUi()
        }
    }

    private fun updateDetailControls() {
        val release = currentDetail ?: return
        val existingIdx = findWatchedIndex(release)
        val entry = if (existingIdx >= 0) watched[existingIdx] else null
        val activeStatus = entry?.let { normalizeStatus(it.status) }

        detailStatusRow.removeAllViews()
        val statuses = listOf(
            Triple(STATUS_WATCHING, "Смотрю", "#00AFD2"),
            Triple(STATUS_PLANNED, "В планах", "#8A56E0"),
            Triple(STATUS_WATCHED, "Просмотрено", "#268054"),
            Triple(STATUS_DROPPED, "Брошено", "#A8424E")
        )
        for ((stKey, stLabel, activeBg) in statuses) {
            val isActive = activeStatus == stKey
            val tv = TextView(this).apply {
                text = stLabel
                textSize = 12.5f
                setTypeface(null, if (isActive) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (isActive) Color.WHITE else Color.parseColor("#BECAE0"))
                background = roundedBg(
                    Color.parseColor(if (isActive) activeBg else "#181E2E"),
                    7,
                    Color.parseColor(if (isActive) "#00E5FF" else "#303A54")
                )
                setPadding(dp(10), dp(7), dp(10), dp(7))
                setOnClickListener {
                    val idx = findWatchedIndex(release)
                    if (idx >= 0) {
                        watched[idx] = watched[idx].copy(status = stKey, hasNewEpisode = false)
                    } else {
                        watched.add((currentDetail ?: release).toWatchedEntry(stKey))
                    }
                    persistAndSync()
                    refreshWatchedUi()
                    updateDetailControls()
                }
            }
            detailStatusRow.addView(tv, marginEndParams(dp(6)))
        }

        if (existingIdx >= 0) {
            val delTv = TextView(this).apply {
                text = "✕ Убрать"
                textSize = 12f
                setTextColor(Color.parseColor("#EB8282"))
                background = roundedBg(Color.parseColor("#301C22"), 7)
                setPadding(dp(10), dp(7), dp(10), dp(7))
                setOnClickListener {
                    val idx = findWatchedIndex(release)
                    if (idx >= 0) {
                        watched.removeAt(idx)
                        persistAndSync()
                        refreshWatchedUi()
                        updateDetailControls()
                        showToast("Удалено из списка")
                    }
                }
            }
            detailStatusRow.addView(delTv)
        }

        detailRatingRow.removeAllViews()
        detailRatingRow.addView(TextView(this).apply {
            text = "Оценка:"
            textSize = 12.5f
            setTextColor(Color.parseColor("#9BA8BE"))
            setPadding(0, 0, dp(8), 0)
        })
        val currentRating = entry?.rating ?: 0
        for (star in 1..10) {
            val filled = currentRating in 1..10 && star <= currentRating
            val exact = currentRating == star
            val starBtn = TextView(this).apply {
                text = "${star}★"
                textSize = 11.5f
                setTextColor(Color.parseColor(if (filled) "#FFD750" else "#7D8AA0"))
                background = roundedBg(
                    Color.parseColor(if (exact) "#383016" else if (filled) "#242218" else "#161B2A"),
                    5,
                    Color.parseColor(if (exact) "#FFD750" else "#2C364C")
                )
                setPadding(dp(7), dp(5), dp(7), dp(5))
                setOnClickListener {
                    val nextRating = if (exact) 0 else star
                    var idx = findWatchedIndex(release)
                    if (idx < 0) {
                        watched.add((currentDetail ?: release).toWatchedEntry(STATUS_WATCHED))
                        idx = watched.size - 1
                    }
                    watched[idx] = watched[idx].copy(rating = nextRating)
                    persistAndSync()
                    refreshWatchedUi()
                    updateDetailControls()
                }
            }
            detailRatingRow.addView(starBtn, marginEndParams(dp(4)))
        }

        val targetNote = entry?.note ?: ""
        if (detailNoteInput.text.toString() != targetNote) {
            suppressNoteWatcher = true
            detailNoteInput.setText(targetNote)
            suppressNoteWatcher = false
        }

        if (entry != null && entry.currentEpisode > 0) {
            val mm = entry.timestampSec / 60
            val ss = entry.timestampSec % 60
            detailProgressText.visibility = View.VISIBLE
            detailProgressText.text = String.format(
                Locale.US,
                "⏱ Остановились: Серия %d • %02d:%02d",
                entry.currentEpisode,
                mm,
                ss
            )
        } else {
            detailProgressText.visibility = View.GONE
        }
    }

    private fun findWatchedIndex(release: AnimeRelease): Int {
        val key = Storage.normalizeTitleKey(release.displayTitle())
        return watched.indexOfFirst {
            (release.id > 0L && it.id == release.id && it.source == release.source) ||
                Storage.normalizeTitleKey(it.title) == key
        }
    }

    private fun closeDetail() {
        currentDetailToken++
        if (customVideoView != null) {
            hideCustomVideoView()
        }
        if (isNativeFullscreen) {
            exitNativePlayerFullscreen()
        }
        applyFullscreenSystemUi(false)
        detailWebView.loadUrl("about:blank")
        detailWebView.onPause()
        loadedWebContentKey = null
        currentBrowserUrl = null
        detailView.visibility = View.GONE
        homeView.visibility = View.VISIBLE
        currentDetail = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            (backCallback as? OnBackInvokedCallback)?.let { cb ->
                onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb)
            }
            backCallback = null
        }
    }

    private fun addInfoChip(text: String, isAccent: Boolean = false) {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 12f
            setTextColor(if (isAccent) Color.parseColor("#A0B9E6") else Color.parseColor("#B9C4D7"))
            background = roundedBg(
                if (isAccent) Color.parseColor("#28354D") else Color.parseColor("#212733"),
                5,
                Color.parseColor("#343E50")
            )
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        detailChipsRow.addView(tv, marginEndParams(dp(6)))
    }

    private fun currentHhMm(): String {
        return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
    }

    private fun refreshWatchedUi() {
        var watchingCount = 0
        var plannedCount = 0
        var watchedCount = 0
        var droppedCount = 0
        for (w in watched) {
            when (normalizeStatus(w.status)) {
                STATUS_WATCHING -> watchingCount++
                STATUS_PLANNED -> plannedCount++
                STATUS_DROPPED -> droppedCount++
                else -> watchedCount++
            }
        }
        countBadge.text = "✦ Всего: ${watched.size}"
        rebuildTabsRow(watched.size, watchingCount, plannedCount, watchedCount, droppedCount)

        if (activeTab == HomeTab.Stats) {
            emptyStateView.visibility = View.GONE
            watchedListView.visibility = View.GONE
            statsView.visibility = View.VISIBLE
            renderStatsView()
            return
        }

        statsView.visibility = View.GONE
        val filtered = watched.mapIndexedNotNull { idx, entry ->
            val st = normalizeStatus(entry.status)
            val matches = when (activeTab) {
                HomeTab.All -> true
                HomeTab.Watching -> st == STATUS_WATCHING
                HomeTab.Planned -> st == STATUS_PLANNED
                HomeTab.Watched -> st == STATUS_WATCHED
                HomeTab.Dropped -> st == STATUS_DROPPED
                HomeTab.Stats -> false
            }
            if (matches) idx to entry else null
        }

        val groups = FranchiseGrouping.groupWatchedIndexed(filtered)

        flatRows.clear()
        for ((gIdx, group) in groups.withIndex()) {
            if (group.items.size == 1) {
                val (origIdx, entry) = group.items[0]
                flatRows.add(WatchedRow.Single(gIdx, origIdx, entry))
            } else {
                val isOpen = openFolders.contains(group.key)
                flatRows.add(WatchedRow.Folder(gIdx, group, isOpen))
                if (isOpen) {
                    for ((origIdx, entry) in group.items) {
                        flatRows.add(WatchedRow.Child(origIdx, entry))
                    }
                }
            }
        }

        if (filtered.isEmpty()) {
            emptyTitleTv.text = if (watched.isEmpty()) "Список пока пуст" else "В этой категории пока нет тайтлов"
            emptyStateView.visibility = View.VISIBLE
            watchedListView.visibility = View.GONE
        } else {
            emptyStateView.visibility = View.GONE
            watchedListView.visibility = View.VISIBLE
        }
        watchedAdapter.notifyDataSetChanged()
    }

    private fun rebuildTabsRow(
        allCount: Int,
        watchingCount: Int,
        plannedCount: Int,
        watchedCount: Int,
        droppedCount: Int
    ) {
        tabsRow.removeAllViews()
        val tabs = listOf(
            HomeTab.All to "Все ($allCount)",
            HomeTab.Watching to "Смотрю ($watchingCount)",
            HomeTab.Planned to "В планах ($plannedCount)",
            HomeTab.Watched to "Просмотрено ($watchedCount)",
            HomeTab.Dropped to "Брошено ($droppedCount)",
            HomeTab.Stats to "📊 Статистика"
        )
        for ((tab, label) in tabs) {
            val active = activeTab == tab
            val bg = if (active) {
                if (tab == HomeTab.Stats) "#2A163E" else "#142C3A"
            } else "#161B2A"
            val stroke = if (active) {
                if (tab == HomeTab.Stats) "#D500F9" else "#00E5FF"
            } else "#303A54"
            val fg = if (active) {
                if (tab == HomeTab.Stats) "#F5CDFF" else "#A0F8FF"
            } else "#AFBCD4"

            val tv = TextView(this).apply {
                text = label
                textSize = 12f
                setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(Color.parseColor(fg))
                background = roundedBg(Color.parseColor(bg), 7, Color.parseColor(stroke))
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setOnClickListener {
                    if (activeTab != tab) {
                        activeTab = tab
                        refreshWatchedUi()
                    }
                }
            }
            tabsRow.addView(tv, marginEndParams(dp(6)))
        }
    }

    private fun renderStatsView() {
        statsView.removeAllViews()
        var watching = 0
        var planned = 0
        var completed = 0
        var dropped = 0
        var totalEpisodes = 0L
        val genreCounts = HashMap<String, Int>()

        for (entry in watched) {
            when (normalizeStatus(entry.status)) {
                STATUS_WATCHING -> {
                    watching++
                    totalEpisodes += entry.currentEpisode
                    for (g in entry.genres) {
                        val t = g.trim()
                        if (t.isNotEmpty()) genreCounts[t] = (genreCounts[t] ?: 0) + 1
                    }
                }
                STATUS_PLANNED -> planned++
                STATUS_DROPPED -> dropped++
                else -> {
                    completed++
                    val ep = entry.effectiveTotalEpisodes()
                    totalEpisodes += if (ep > 0) ep else entry.currentEpisode
                    for (g in entry.genres) {
                        val t = g.trim()
                        if (t.isNotEmpty()) genreCounts[t] = (genreCounts[t] ?: 0) + 1
                    }
                }
            }
        }

        val totalHours = (totalEpisodes * 24.0) / 60.0
        val totalDays = totalHours / 24.0
        val topGenres = genreCounts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(3)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(16))
        }

        fun makeStatCard(borderHex: String, title: String, bigVal: String, valHex: String, sub: String): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg(Color.parseColor("#161B2A"), 12, Color.parseColor(borderHex))
                setPadding(dp(16), dp(14), dp(16), dp(14))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }

                addView(TextView(this@MainActivity).apply {
                    text = title
                    textSize = 13.5f
                    setTextColor(Color.parseColor("#A0B2D0"))
                })
                addView(TextView(this@MainActivity).apply {
                    text = bigVal
                    textSize = 30f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(valHex))
                    setPadding(0, dp(4), 0, dp(4))
                })
                addView(TextView(this@MainActivity).apply {
                    text = sub
                    textSize = 12.5f
                    setTextColor(Color.parseColor("#B9C6DE"))
                })
            }
        }

        container.addView(
            makeStatCard(
                "#00E5FF",
                "✦ Всего тайтлов",
                watched.size.toString(),
                "#00E5FF",
                "Просмотрено: $completed  •  Смотрю: $watching\nВ планах: $planned  •  Брошено: $dropped"
            )
        )
        container.addView(
            makeStatCard(
                "#D500F9",
                "▶ Просмотрено серий и затрачено времени",
                "$totalEpisodes сер.",
                "#EA80FC",
                String.format(Locale.US, "Примерно ~24 мин/серия: %.1f ч. (%.1f дн.)", totalHours, totalDays)
            )
        )

        val genresCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(Color.parseColor("#161B2A"), 12, Color.parseColor("#FF007F"))
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        genresCard.addView(TextView(this).apply {
            text = "★ Топ-3 любимых жанра (Смотрю и Просмотрено)"
            textSize = 14.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F0F6FF"))
            setPadding(0, 0, 0, dp(10))
        })

        if (topGenres.isEmpty()) {
            genresCard.addView(TextView(this).apply {
                text = "Недостаточно данных о жанрах. Откройте карточки тайтлов или нажмите «↻ Обновить данные»."
                textSize = 12.5f
                setTextColor(Color.parseColor("#96A2B8"))
            })
        } else {
            val maxCnt = topGenres[0].value.coerceAtLeast(1)
            val barColors = listOf("#00E5FF", "#D500F9", "#FF007F")
            for ((i, entry) in topGenres.withIndex()) {
                val colorHex = barColors[i % barColors.size]
                val headerRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                headerRow.addView(TextView(this).apply {
                    text = "${i + 1}. ${entry.key}"
                    textSize = 13.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#E6EEFA"))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                headerRow.addView(TextView(this).apply {
                    text = "${entry.value} тайтл."
                    textSize = 12.5f
                    setTextColor(Color.parseColor(colorHex))
                })
                genresCard.addView(headerRow)

                val track = FrameLayout(this).apply {
                    background = roundedBg(Color.parseColor("#0E121C"), 4)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(8)
                    ).apply {
                        topMargin = dp(4)
                        bottomMargin = dp(10)
                    }
                }
                val ratio = (entry.value.toFloat() / maxCnt.toFloat()).coerceIn(0.08f, 1f)
                val barWrap = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    weightSum = 1f
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                val fillView = View(this).apply {
                    background = roundedBg(Color.parseColor(colorHex), 4)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, ratio)
                }
                barWrap.addView(fillView)
                track.addView(barWrap)
                genresCard.addView(track)
            }
        }
        container.addView(genresCard)
        statsView.addView(container)
    }

    private fun persistAndSync() {
        Storage.saveWatched(this, watched)
        val now = nowUnix()
        localUpdatedAt = maxOf(now, localUpdatedAt + 1L)
        isDirty = true
        Storage.saveSyncMeta(this, localUpdatedAt, 0L)
        if (session == null) return

        dirtyPushRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            dirtyPushRunnable = null
            if (isDirty && session != null && !cloudBusy) {
                pushCloudSnapshotAsync()
            }
        }
        dirtyPushRunnable = r
        mainHandler.postDelayed(r, 4000L)
    }

    private fun pushCloudSnapshotAsync() {
        val activeSession = session ?: return
        val snapshot = watched.toList()
        val pushTs = maxOf(localUpdatedAt, nowUnix())
        cloudBusy = true
        cloudStatusText.visibility = View.VISIBLE
        cloudStatusText.setTextColor(Color.parseColor("#A0B9E6"))
        cloudStatusText.text = "Сохранение в облако..."

        bgPool.execute {
            val res = FirebaseClient.pushCloudWatched(activeSession, snapshot, pushTs)
            mainHandler.post {
                cloudBusy = false
                when (res) {
                    is ApiResult.Ok -> {
                        val (newSess, pushedAt) = res.value
                        session = newSess
                        FirebaseClient.saveSession(this, newSess)
                        if (pushedAt >= localUpdatedAt) {
                            isDirty = false
                        }
                        Storage.saveSyncMeta(this, localUpdatedAt, nowUnix())
                        cloudStatusText.setTextColor(Color.parseColor("#00E5FF"))
                        cloudStatusText.text = "Автосинхронизация • ${currentHhMm()}"
                    }
                    is ApiResult.Err -> {
                        cloudStatusText.setTextColor(Color.parseColor("#E17878"))
                        cloudStatusText.text = "Офлайн (${res.message})"
                    }
                }
            }
        }
    }

    private fun startAutoSyncLoop() {
        stopAutoSyncLoop()
        val r = object : Runnable {
            override fun run() {
                if (session != null && !cloudBusy) {
                    runAutoSyncCycle(silent = true)
                }
                mainHandler.postDelayed(this, AUTO_SYNC_INTERVAL_MS)
            }
        }
        autoSyncRunnable = r
        mainHandler.postDelayed(r, AUTO_SYNC_INTERVAL_MS)
    }

    private fun stopAutoSyncLoop() {
        autoSyncRunnable?.let { mainHandler.removeCallbacks(it) }
        autoSyncRunnable = null
    }

    private fun runAutoSyncCycle(silent: Boolean) {
        val activeSession = session ?: return
        if (cloudBusy) return
        lastAutoSyncCheckMs = System.currentTimeMillis()
        cloudBusy = true
        cloudStatusText.visibility = View.VISIBLE
        cloudStatusText.setTextColor(Color.parseColor("#A0B9E6"))
        cloudStatusText.text = "Автосинхронизация..."

        val localSnapshot = watched.toList()
        val localTs = localUpdatedAt
        val dirtyNow = isDirty

        bgPool.execute {
            when (val fetchRes = FirebaseClient.fetchCloudWatched(activeSession)) {
                is ApiResult.Ok -> {
                    val (freshSess, snap) = fetchRes.value
                    val cloudEntries = snap.entries
                    val hasCloud = !cloudEntries.isNullOrEmpty()
                    if (!dirtyNow && hasCloud && (snap.updatedAt > localTs || localSnapshot.isEmpty())) {
                        mainHandler.post {
                            cloudBusy = false
                            session = freshSess
                            FirebaseClient.saveSession(this, freshSess)
                            watched = cloudEntries!!
                            Storage.saveWatched(this, watched)
                            localUpdatedAt = maxOf(snap.updatedAt, nowUnix())
                            isDirty = false
                            Storage.saveSyncMeta(this, localUpdatedAt, nowUnix())
                            refreshWatchedUi()
                            cloudStatusText.setTextColor(Color.parseColor("#78E1A5"))
                            cloudStatusText.text = "Автосинхронизация • ${currentHhMm()}"
                            startOngoingCheck()
                            if (!silent) showToast("Облако синхронизировано")
                        }
                    } else if (dirtyNow || (localSnapshot.isNotEmpty() && (localTs > snap.updatedAt || !hasCloud))) {
                        val pushTs = maxOf(localTs, nowUnix())
                        val pushRes = FirebaseClient.pushCloudWatched(freshSess, localSnapshot, pushTs)
                        mainHandler.post {
                            cloudBusy = false
                            when (pushRes) {
                                is ApiResult.Ok -> {
                                    val (s2, pushedAt) = pushRes.value
                                    session = s2
                                    FirebaseClient.saveSession(this, s2)
                                    if (pushedAt >= localUpdatedAt) {
                                        isDirty = false
                                    }
                                    Storage.saveSyncMeta(this, localUpdatedAt, nowUnix())
                                    cloudStatusText.setTextColor(Color.parseColor("#00E5FF"))
                                    cloudStatusText.text = "Автосинхронизация • ${currentHhMm()}"
                                    if (!silent) showToast("Облако обновлено")
                                }
                                is ApiResult.Err -> {
                                    cloudStatusText.setTextColor(Color.parseColor("#E17878"))
                                    cloudStatusText.text = "Офлайн (${pushRes.message})"
                                    if (!silent) showToast(pushRes.message)
                                }
                            }
                        }
                    } else {
                        mainHandler.post {
                            cloudBusy = false
                            session = freshSess
                            FirebaseClient.saveSession(this, freshSess)
                            cloudStatusText.setTextColor(Color.parseColor("#78E1A5"))
                            cloudStatusText.text = "Автосинхронизация • ${currentHhMm()}"
                            if (!ongoingCheckStarted) startOngoingCheck()
                            if (!silent) showToast("Список актуален")
                        }
                    }
                }
                is ApiResult.Err -> {
                    mainHandler.post {
                        cloudBusy = false
                        cloudStatusText.setTextColor(Color.parseColor("#E17878"))
                        cloudStatusText.text = "Офлайн (${fetchRes.message})"
                        if (!silent) showToast(fetchRes.message)
                    }
                }
            }
        }
    }

    private fun startOngoingCheck() {
        val watchingEntries = watched.filter { normalizeStatus(it.status) == STATUS_WATCHING }
        if (watchingEntries.isEmpty()) return
        ongoingCheckStarted = true

        bgPool.execute {
            for (entry in watchingEntries) {
                val res = AnimeApi.fetchReleasedEpisodesCount(entry)
                if (res != null) {
                    val (releasedCount, optTotal) = res
                    val key = Storage.normalizeTitleKey(entry.title)
                    mainHandler.post {
                        var changed = false
                        for (i in watched.indices) {
                            val w = watched[i]
                            if (Storage.normalizeTitleKey(w.title) == key && normalizeStatus(w.status) == STATUS_WATCHING) {
                                var nextTotal = w.totalEpisodes
                                var nextEpTotal = w.episodesTotal
                                if (optTotal != null && optTotal > 0 && w.effectiveTotalEpisodes() == 0) {
                                    nextTotal = optTotal
                                    nextEpTotal = optTotal
                                    changed = true
                                }
                                var nextKnown = w.knownReleasedEpisodes
                                var nextHasNew = w.hasNewEpisode
                                if (releasedCount > 0) {
                                    if (w.knownReleasedEpisodes == 0) {
                                        if (w.currentEpisode > 0 && releasedCount > w.currentEpisode) {
                                            nextHasNew = true
                                        }
                                        nextKnown = releasedCount
                                        changed = true
                                    } else if (releasedCount > w.knownReleasedEpisodes) {
                                        nextKnown = releasedCount
                                        nextHasNew = true
                                        changed = true
                                    }
                                }
                                if (changed) {
                                    watched[i] = w.copy(
                                        totalEpisodes = nextTotal,
                                        episodesTotal = nextEpTotal,
                                        knownReleasedEpisodes = nextKnown,
                                        hasNewEpisode = nextHasNew
                                    )
                                }
                            }
                        }
                        if (changed) {
                            persistAndSync()
                            refreshWatchedUi()
                        }
                    }
                }
                try {
                    Thread.sleep(250L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun checkGithubUpdates() {
        bgPool.execute {
            val upd = AnimeApi.checkGithubUpdate(GITHUB_OWNER, GITHUB_REPO, APP_VERSION_NUM, ".apk")
            if (upd != null) {
                mainHandler.post {
                    updateBtn.text = "⬆ Обновить до ${upd.tagName}"
                    updateBtn.visibility = View.VISIBLE
                    updateBtn.setOnClickListener {
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(upd.downloadUrl)))
                        } catch (_: Exception) {
                            showToast("Не удалось открыть ссылку обновления")
                        }
                    }
                }
            }
        }
    }

    private fun updateCloudHeader() {
        val s = session
        if (s != null) {
            cloudBtn.text = "✨ ${s.email}"
            cloudBtn.background = roundedBg(Color.parseColor("#142C3A"), 6, Color.parseColor("#00E5FF"))
            cloudBtn.setTextColor(Color.parseColor("#A0F8FF"))
            syncNowBtn.visibility = View.VISIBLE
        } else {
            cloudBtn.text = "✨ Войти / Облако"
            cloudBtn.background = roundedBg(Color.parseColor("#2A163E"), 6, Color.parseColor("#D500F9"))
            cloudBtn.setTextColor(Color.parseColor("#F5C8FF"))
            syncNowBtn.visibility = View.GONE
            cloudStatusText.visibility = View.GONE
        }
    }

    private fun confirmDeleteAccount(currentSess: AuthSession) {
        AlertDialog.Builder(this)
            .setTitle("Удаление аккаунта")
            .setMessage("Вы уверены, что хотите навсегда удалить аккаунт ${currentSess.email} и все облачные данные? Это действие нельзя отменить.")
            .setPositiveButton("Удалить") { _, _ ->
                showToast("Удаление аккаунта...")
                bgPool.execute {
                    val res = FirebaseClient.deleteAccount(currentSess)
                    mainHandler.post {
                        when (res) {
                            is ApiResult.Ok -> {
                                FirebaseClient.clearSession(this)
                                Storage.clearWatchedCache(this)
                                Storage.clearSyncMeta(this)
                                session = null
                                isDirty = false
                                localUpdatedAt = 0L
                                watched.clear()
                                openFolders.clear()
                                refreshWatchedUi()
                                updateCloudHeader()
                                showToast("Аккаунт и облачные данные удалены")
                            }
                            is ApiResult.Err -> {
                                showToast("Ошибка удаления: ${res.message}")
                            }
                        }
                    }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showAuthDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(10))
            background = roundedBg(Color.parseColor("#10131E"), 10, Color.parseColor("#00E5FF"))
        }

        val currentSess = session
        if (currentSess != null) {
            layout.addView(TextView(this).apply {
                text = "Аккаунт: ${currentSess.email}"
                textSize = 15f
                setTextColor(Color.parseColor("#F0F4FA"))
                setPadding(0, 0, 0, dp(12))
            })

            val deleteBtn = TextView(this).apply {
                text = "Удалить аккаунт"
                textSize = 13.5f
                setTextColor(Color.parseColor("#F08282"))
                background = roundedBg(Color.parseColor("#381E22"), 6, Color.parseColor("#5C2D34"))
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(8), dp(12), dp(8))
            }
            layout.addView(deleteBtn)

            val dialog = AlertDialog.Builder(this)
                .setTitle("Облачная синхронизация")
                .setView(layout)
                .setPositiveButton("Синхронизировать") { _, _ ->
                    runAutoSyncCycle(silent = false)
                }
                .setNegativeButton("Выйти") { _, _ ->
                    FirebaseClient.clearSession(this)
                    Storage.clearWatchedCache(this)
                    Storage.clearSyncMeta(this)
                    session = null
                    isDirty = false
                    localUpdatedAt = 0L
                    watched.clear()
                    openFolders.clear()
                    refreshWatchedUi()
                    updateCloudHeader()
                    showToast("Вы вышли из аккаунта")
                }
                .setNeutralButton("Закрыть", null)
                .create()

            deleteBtn.setOnClickListener {
                dialog.dismiss()
                confirmDeleteAccount(currentSess)
            }

            dialog.show()
            return
        }

        val emailEdit = EditText(this).apply {
            hint = "Email"
            inputType = InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setTextColor(Color.parseColor("#F0F4FA"))
            setHintTextColor(Color.parseColor("#78808E"))
            background = roundedBg(Color.parseColor("#11141B"), 6, Color.parseColor("#384154"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val passEdit = EditText(this).apply {
            hint = "Пароль"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(Color.parseColor("#F0F4FA"))
            setHintTextColor(Color.parseColor("#78808E"))
            background = roundedBg(Color.parseColor("#11141B"), 6, Color.parseColor("#384154"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val noticeText = TextView(this).apply {
            textSize = 12.5f
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }
        val forgotBtn = TextView(this).apply {
            text = "Забыли пароль?"
            textSize = 13f
            setTextColor(Color.parseColor("#7FA8F0"))
            setPadding(0, dp(10), 0, dp(4))
        }

        layout.addView(emailEdit)
        layout.addView(passEdit)
        layout.addView(forgotBtn)
        layout.addView(noticeText)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Вход / Регистрация")
            .setView(layout)
            .setPositiveButton("Войти", null)
            .setNeutralButton("Регистрация", null)
            .setNegativeButton("Отмена", null)
            .create()

        dialog.setOnShowListener {
            val btnLogin = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val btnReg = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)

            fun handleAuth(isSignUp: Boolean) {
                val email = emailEdit.text.toString().trim()
                val pass = passEdit.text.toString()
                if (email.isEmpty() || pass.isEmpty()) {
                    noticeText.visibility = View.VISIBLE
                    noticeText.setTextColor(Color.parseColor("#E17878"))
                    noticeText.text = "Введите Email и пароль."
                    return
                }
                btnLogin.isEnabled = false
                btnReg.isEnabled = false
                noticeText.visibility = View.VISIBLE
                noticeText.setTextColor(Color.parseColor("#A0B9E6"))
                noticeText.text = "Выполняется запрос..."

                bgPool.execute {
                    val authRes = if (isSignUp) {
                        FirebaseClient.signUp(email, pass)
                    } else {
                        FirebaseClient.signIn(email, pass)
                    }
                    when (authRes) {
                        is ApiResult.Ok -> {
                            val pullRes = FirebaseClient.fetchCloudWatched(authRes.value)
                            mainHandler.post {
                                btnLogin.isEnabled = true
                                btnReg.isEnabled = true
                                val finalSession = if (pullRes is ApiResult.Ok) pullRes.value.first else authRes.value
                                session = finalSession
                                FirebaseClient.saveSession(this, finalSession)
                                updateCloudHeader()

                                if (pullRes is ApiResult.Ok && !pullRes.value.second.entries.isNullOrEmpty()) {
                                    watched = pullRes.value.second.entries!!
                                    Storage.saveWatched(this, watched)
                                    localUpdatedAt = maxOf(pullRes.value.second.updatedAt, nowUnix())
                                    isDirty = false
                                    Storage.saveSyncMeta(this, localUpdatedAt, nowUnix())
                                    refreshWatchedUi()
                                    cloudStatusText.visibility = View.VISIBLE
                                    cloudStatusText.setTextColor(Color.parseColor("#78E1A5"))
                                    cloudStatusText.text = "Автосинхронизация • ${currentHhMm()}"
                                    startOngoingCheck()
                                } else if (watched.isNotEmpty()) {
                                    persistAndSync()
                                }
                                dialog.dismiss()
                                showToast("Вход выполнен успешно")
                            }
                        }
                        is ApiResult.Err -> {
                            mainHandler.post {
                                btnLogin.isEnabled = true
                                btnReg.isEnabled = true
                                noticeText.setTextColor(Color.parseColor("#E17878"))
                                noticeText.text = authRes.message
                            }
                        }
                    }
                }
            }

            btnLogin.setOnClickListener { handleAuth(false) }
            btnReg.setOnClickListener { handleAuth(true) }

            forgotBtn.setOnClickListener {
                val email = emailEdit.text.toString().trim()
                if (email.isEmpty()) {
                    noticeText.visibility = View.VISIBLE
                    noticeText.setTextColor(Color.parseColor("#E17878"))
                    noticeText.text = "Введите почту в поле Email для сброса пароля."
                    return@setOnClickListener
                }
                noticeText.visibility = View.VISIBLE
                noticeText.setTextColor(Color.parseColor("#A0B9E6"))
                noticeText.text = "Отправка письма..."
                bgPool.execute {
                    val res = FirebaseClient.sendPasswordReset(email)
                    mainHandler.post {
                        when (res) {
                            is ApiResult.Ok -> {
                                noticeText.setTextColor(Color.parseColor("#78E1A5"))
                                noticeText.text = "Письмо для сброса пароля отправлено на указанную почту."
                            }
                            is ApiResult.Err -> {
                                noticeText.setTextColor(Color.parseColor("#E17878"))
                                noticeText.text = res.message
                            }
                        }
                    }
                }
            }
        }

        dialog.show()
    }

    private fun makeChipButton(label: String, bgHex: String, fgHex: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 12.5f
            setTextColor(Color.parseColor(fgHex))
            background = roundedBg(Color.parseColor(bgHex), 6)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { onClick() }
        }
    }

    private fun marginEndParams(endPx: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = endPx }
    }

    private fun showToast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    // --- ADAPTERS ---

    private inner class SearchAdapter : BaseAdapter() {
        override fun getCount(): Int = searchResults.size
        override fun getItem(position: Int): AnimeRelease = searchResults[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row: LinearLayout
            val thumb: ImageView
            val titleTv: TextView
            val subTv: TextView
            val badgeTv: TextView

            if (convertView == null) {
                row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundedBg(Color.parseColor("#1F2430"), 6)
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                }
                thumb = ImageView(this@MainActivity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = roundedBg(Color.parseColor("#141820"), 4)
                    layoutParams = LinearLayout.LayoutParams(dp(40), dp(56)).apply { marginEnd = dp(10) }
                }
                val textCol = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                titleTv = TextView(this@MainActivity).apply {
                    textSize = 14f
                    setTextColor(Color.parseColor("#F0F4FA"))
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }
                subTv = TextView(this@MainActivity).apply {
                    textSize = 11.5f
                    setTextColor(Color.parseColor("#9AA5B8"))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, 0)
                }
                badgeTv = TextView(this@MainActivity).apply {
                    textSize = 10.5f
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(8) }
                }
                textCol.addView(titleTv)
                textCol.addView(subTv)
                row.addView(thumb)
                row.addView(textCol)
                row.addView(badgeTv)
                row.tag = arrayOf(thumb, titleTv, subTv, badgeTv)
            } else {
                row = convertView as LinearLayout
                val h = row.tag as Array<*>
                thumb = h[0] as ImageView
                titleTv = h[1] as TextView
                subTv = h[2] as TextView
                badgeTv = h[3] as TextView
            }

            val item = getItem(position)
            titleTv.text = item.displayTitle()
            val meta = listOfNotNull(
                item.year?.toString(),
                item.releaseType,
                item.episodesTotal?.let { "$it эп." }
            ).joinToString(" • ")
            subTv.text = meta
            subTv.visibility = if (meta.isEmpty()) View.GONE else View.VISIBLE

            badgeTv.text = item.source.badge
            if (item.source == AnimeSource.AniLiberty) {
                badgeTv.background = roundedBg(Color.parseColor("#3A1230"), 4)
                badgeTv.setTextColor(Color.parseColor("#FF6EC7"))
            } else {
                badgeTv.background = roundedBg(Color.parseColor("#0E2C3E"), 4)
                badgeTv.setTextColor(Color.parseColor("#00E5FF"))
            }

            ImageLoader.loadInto(this@MainActivity, item.thumbUrl ?: item.posterUrl, thumb, 160)
            return row
        }
    }

    private inner class WatchedAdapter : BaseAdapter() {
        override fun getCount(): Int = flatRows.size
        override fun getItem(position: Int): WatchedRow = flatRows[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val rowContainer: LinearLayout
            val titleTv: TextView
            val badgesRow: LinearLayout
            val delBtn: TextView

            if (convertView == null) {
                rowContainer = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(9), dp(10), dp(9))
                }
                val leftCol = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    }
                }
                titleTv = TextView(this@MainActivity).apply {
                    maxLines = 1
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                }
                badgesRow = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    visibility = View.GONE
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(4) }
                }
                leftCol.addView(titleTv)
                leftCol.addView(badgesRow)

                delBtn = TextView(this@MainActivity).apply {
                    text = "Удалить"
                    textSize = 12f
                    setTextColor(Color.parseColor("#E17878"))
                    background = roundedBg(Color.parseColor("#301E22"), 5)
                    setPadding(dp(9), dp(5), dp(9), dp(5))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        0f
                    )
                }
                rowContainer.addView(leftCol)
                rowContainer.addView(delBtn)
                rowContainer.tag = arrayOf(titleTv, badgesRow, delBtn)
            } else {
                rowContainer = convertView as LinearLayout
                val h = rowContainer.tag as Array<*>
                titleTv = h[0] as TextView
                badgesRow = h[1] as LinearLayout
                delBtn = h[2] as TextView
            }

            fun bindEntryBadges(entry: WatchedEntry) {
                badgesRow.removeAllViews()
                val normSt = normalizeStatus(entry.status)
                if (entry.hasNewEpisode) {
                    badgesRow.addView(TextView(this@MainActivity).apply {
                        text = "Новая серия!"
                        textSize = 10.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor("#00E5FF"))
                        background = roundedBg(Color.parseColor("#38102E"), 4, Color.parseColor("#00E5FF"))
                        setPadding(dp(6), dp(2), dp(6), dp(2))
                    }, marginEndParams(dp(5)))
                }
                if (normSt == STATUS_WATCHING) {
                    val tot = entry.effectiveTotalEpisodes()
                    if (entry.currentEpisode > 0 || tot > 0) {
                        val epText = if (tot > 0) "Серия ${entry.currentEpisode} / $tot" else "Серия ${entry.currentEpisode}"
                        badgesRow.addView(TextView(this@MainActivity).apply {
                            text = epText
                            textSize = 10.5f
                            setTextColor(Color.parseColor("#AFD7FF"))
                            background = roundedBg(Color.parseColor("#182234"), 4, Color.parseColor("#30486E"))
                            setPadding(dp(6), dp(2), dp(6), dp(2))
                        }, marginEndParams(dp(5)))
                    }
                }
                if (entry.rating in 1..10) {
                    badgesRow.addView(TextView(this@MainActivity).apply {
                        text = "★ ${entry.rating}"
                        textSize = 10.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor("#FFD750"))
                        background = roundedBg(Color.parseColor("#2E2814"), 4)
                        setPadding(dp(6), dp(2), dp(6), dp(2))
                    }, marginEndParams(dp(5)))
                }
                if (activeTab == HomeTab.All) {
                    val (bgHex, fgHex) = when (normSt) {
                        STATUS_WATCHING -> "#102E3A" to "#00E5FF"
                        STATUS_PLANNED -> "#2A1840" to "#DCA0FF"
                        STATUS_DROPPED -> "#381A20" to "#EB8282"
                        else -> "#162E22" to "#78E1A5"
                    }
                    badgesRow.addView(TextView(this@MainActivity).apply {
                        text = statusLabel(normSt)
                        textSize = 10.5f
                        setTextColor(Color.parseColor(fgHex))
                        background = roundedBg(Color.parseColor(bgHex), 4)
                        setPadding(dp(6), dp(2), dp(6), dp(2))
                    }, marginEndParams(dp(5)))
                }
                badgesRow.visibility = if (badgesRow.childCount > 0) View.VISIBLE else View.GONE
            }

            when (val item = getItem(position)) {
                is WatchedRow.Single -> {
                    val bgHex = if (item.groupIdx % 2 == 0) "#1A1E27" else "#161A22"
                    rowContainer.background = roundedBg(Color.parseColor(bgHex), 6)
                    (rowContainer.layoutParams as? ViewGroup.MarginLayoutParams)?.leftMargin = 0
                    rowContainer.setPadding(dp(10), dp(9), dp(10), dp(9))

                    titleTv.text = "${item.groupIdx + 1}. ${item.entry.title}"
                    titleTv.textSize = 14.5f
                    titleTv.setTypeface(null, Typeface.NORMAL)
                    titleTv.setTextColor(Color.parseColor("#E6EBF5"))
                    titleTv.setOnClickListener { openDetail(item.entry.toAnimeRelease()) }
                    bindEntryBadges(item.entry)

                    delBtn.setOnClickListener {
                        watched.removeAt(item.origIdx)
                        persistAndSync()
                        refreshWatchedUi()
                    }
                }
                is WatchedRow.Folder -> {
                    val bgHex = if (item.groupIdx % 2 == 0) "#1A1E27" else "#161A22"
                    rowContainer.background = roundedBg(Color.parseColor(bgHex), 6)
                    rowContainer.setPadding(dp(10), dp(9), dp(10), dp(9))
                    badgesRow.visibility = View.GONE

                    val arrow = if (item.isOpen) "▼" else "▶"
                    titleTv.text = "${item.groupIdx + 1}. $arrow ${item.group.title} (${item.group.items.size})"
                    titleTv.textSize = 14.5f
                    titleTv.setTypeface(null, Typeface.BOLD)
                    titleTv.setTextColor(Color.parseColor("#ECF0FA"))
                    titleTv.setOnClickListener {
                        if (!openFolders.remove(item.group.key)) {
                            openFolders.add(item.group.key)
                        }
                        refreshWatchedUi()
                    }

                    delBtn.setOnClickListener {
                        val toRemove = item.group.items.map { it.first }.sortedDescending()
                        for (idx in toRemove) {
                            if (idx in watched.indices) watched.removeAt(idx)
                        }
                        persistAndSync()
                        refreshWatchedUi()
                    }
                }
                is WatchedRow.Child -> {
                    rowContainer.background = roundedBg(Color.parseColor("#141820"), 6, Color.parseColor("#262D3A"))
                    rowContainer.setPadding(dp(22), dp(8), dp(10), dp(8))

                    titleTv.text = "• ${item.entry.title}"
                    titleTv.textSize = 13.5f
                    titleTv.setTypeface(null, Typeface.NORMAL)
                    titleTv.setTextColor(Color.parseColor("#D2DAE8"))
                    titleTv.setOnClickListener { openDetail(item.entry.toAnimeRelease()) }
                    bindEntryBadges(item.entry)

                    delBtn.setOnClickListener {
                        watched.removeAt(item.origIdx)
                        persistAndSync()
                        refreshWatchedUi()
                    }
                }
            }

            return rowContainer
        }
    }
}
