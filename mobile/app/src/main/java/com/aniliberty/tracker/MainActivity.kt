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
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.BaseAdapter
import android.widget.Button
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
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val bgPool = Executors.newFixedThreadPool(3)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var watched: MutableList<WatchedEntry> = mutableListOf()
    private val openFolders = HashSet<String>()
    private var session: AuthSession? = null

    private var latestSearchId = 0L
    private var searchRunnable: Runnable? = null
    private var currentDetail: AnimeRelease? = null
    private var backCallback: Any? = null

    // UI references
    private lateinit var rootContainer: FrameLayout
    private lateinit var homeView: LinearLayout
    private lateinit var detailView: ScrollView

    private lateinit var countBadge: TextView
    private lateinit var cloudBtn: TextView
    private lateinit var cloudStatusText: TextView
    private lateinit var searchInput: EditText
    private lateinit var clearSearchBtn: TextView
    private lateinit var searchPanel: LinearLayout
    private lateinit var searchProgress: ProgressBar
    private lateinit var searchStatusLabel: TextView
    private lateinit var searchListView: ListView
    private lateinit var emptyStateView: LinearLayout
    private lateinit var watchedListView: ListView

    // Detail UI references
    private lateinit var detailPoster: ImageView
    private lateinit var detailTitle: TextView
    private lateinit var detailEngTitle: TextView
    private lateinit var detailChipsRow: LinearLayout
    private lateinit var detailGenresText: TextView
    private lateinit var detailDesc: TextView
    private lateinit var detailActionBtn: Button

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

        buildUi()
        refreshWatchedUi()
        updateCloudHeader()

        if (session != null) {
            pullCloudAsync(silent = true)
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
            text = "v1.2.0"
            textSize = 11f
            setTextColor(Color.parseColor("#7E8DA8"))
        }
        titleCol.addView(appTitle)
        titleCol.addView(appVersion)

        countBadge = TextView(this).apply {
            text = "✦ Просмотрено: 0"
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

        cloudBtn = makeChipButton("✨ Войти / Облако", "#2A163E", "#F5C8FF") {
            showAuthDialog()
        }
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

        actionsRow.addView(cloudBtn, marginEndParams(dp(6)))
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

        // Search Bar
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
            hint = "Поиск аниме (от 3 символов)..."
            setHintTextColor(Color.parseColor("#78808E"))
            setTextColor(Color.parseColor("#F0F4FA"))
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

        // Divider
        val divider = View(this).apply {
            setBackgroundColor(Color.parseColor("#283042"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply {
                topMargin = dp(10)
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
        emptyStateView.addView(TextView(this).apply {
            text = "Список просмотренного пуст"
            textSize = 17f
            setTextColor(Color.parseColor("#AFB6C4"))
            gravity = Gravity.CENTER
        })
        emptyStateView.addView(TextView(this).apply {
            text = "Введите от 3 символов в строку поиска сверху, чтобы найти аниме и добавить его."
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
            setDivider(null)
            dividerHeight = dp(5)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        homeView.addView(watchedListView)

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

        val backBtn = makeChipButton("← Назад к списку", "#232936", "#D7E0F0") {
            closeDetail()
        }
        container.addView(backBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))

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

        detailActionBtn = Button(this).apply {
            textSize = 14.5f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundedBg(Color.parseColor("#4276DA"), 8)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        container.addView(detailActionBtn)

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

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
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

                if (q.length < 3) {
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
        searchPanel.visibility = View.VISIBLE
        searchProgress.visibility = View.VISIBLE
        searchStatusLabel.text = "Поиск на AniLiberty и Shikimori..."
        searchResults.clear()
        searchAdapter.notifyDataSetChanged()

        bgPool.execute {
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
            val targetTitleKey = Storage.normalizeTitleKey(release.displayTitle())
            val targetId = release.id
            val targetSource = release.source
            bgPool.execute {
                val meta = AnimeApi.fetchMetadata(
                    title = release.displayTitle(),
                    englishTitle = release.englishTitle,
                    source = targetSource,
                    id = targetId,
                    existingShikimoriId = initialShId,
                    checkStaleAniLiberty = suspectAlMeta
                )
                mainHandler.post {
                    if (meta != null) {
                        var cacheUpdated = false
                        val replaceFromShikimori = meta.fromShikimori && meta.replaceExistingMeta
                        for (i in watched.indices) {
                            val w = watched[i]
                            val match = (targetId > 0L && w.id == targetId && w.source == targetSource) ||
                                Storage.normalizeTitleKey(w.title) == targetTitleKey
                            if (match) {
                                val shouldReplaceEntryAl = replaceFromShikimori &&
                                    w.id == 0L &&
                                    (w.posterUrl?.contains("aniliberty", ignoreCase = true) == true)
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
                                val nextShId = w.shikimoriId?.takeIf { it > 0L } ?: meta.shikimoriId
                                val nextEp = w.episodesTotal ?: meta.episodesTotal
                                val nextYear = w.year ?: meta.year
                                val nextType = w.releaseType ?: meta.releaseType
                                val nextAge = w.ageRating ?: meta.ageRating
                                val nextGenres = if (w.genres.isNotEmpty()) w.genres else meta.genres
                                if (nextPoster != w.posterUrl || nextThumb != w.thumbUrl ||
                                    nextDesc != w.description || nextShId != w.shikimoriId ||
                                    nextEp != w.episodesTotal || nextYear != w.year ||
                                    nextType != w.releaseType || nextGenres != w.genres
                                ) {
                                    watched[i] = w.copy(
                                        posterUrl = nextPoster,
                                        thumbUrl = nextThumb,
                                        description = nextDesc,
                                        shikimoriId = nextShId,
                                        episodesTotal = nextEp,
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
                        }
                    }

                    if (token != currentDetailToken) return@post
                    isMetaFetching = false

                    val active = currentDetail ?: return@post
                    if (meta != null) {
                        val replaceAl = meta.fromShikimori && meta.replaceExistingMeta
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
                            shikimoriId = active.shikimoriId?.takeIf { it > 0L } ?: meta.shikimoriId,
                            episodesTotal = active.episodesTotal ?: meta.episodesTotal,
                            year = active.year ?: meta.year,
                            releaseType = active.releaseType ?: meta.releaseType,
                            ageRating = active.ageRating ?: meta.ageRating,
                            genres = if (active.genres.isNotEmpty()) active.genres else meta.genres
                        )
                        currentDetail = updatedRelease
                        if (updatedRelease.posterUrl != active.posterUrl && !updatedRelease.posterUrl.isNullOrBlank()) {
                            ImageLoader.loadInto(this, updatedRelease.posterUrl, detailPoster, 500)
                        }
                        renderDetailMeta(updatedRelease)
                        detailDesc.text = updatedRelease.description?.takeIf { it.isNotBlank() }
                            ?: "Описание отсутствует."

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

        updateDetailActionButton()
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
                        alSelectedEp = 0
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
                        val key = "hls:$hlsUrl"
                        if (loadedWebContentKey != key) {
                            loadedWebContentKey = key
                            detailWebView.onResume()
                            detailWebView.loadDataWithBaseURL(
                                "https://aniliberty.top/",
                                buildHlsPlayerHtml(hlsUrl),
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

    private fun buildHlsPlayerHtml(hlsUrl: String): String {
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
  const video = document.getElementById('v');
  if (window.Hls && Hls.isSupported()) {
    const hls = new Hls();
    hls.loadSource(src);
    hls.attachMedia(video);
  } else {
    video.src = src;
  }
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

    private fun updateDetailActionButton() {
        val release = currentDetail ?: return
        val existingIdx = findWatchedIndex(release)
        if (existingIdx >= 0) {
            detailActionBtn.text = "В просмотренных (нажмите, чтобы удалить)"
            detailActionBtn.background = roundedBg(Color.parseColor("#301E22"), 8, Color.parseColor("#E17878"))
            detailActionBtn.setTextColor(Color.parseColor("#E17878"))
            detailActionBtn.setOnClickListener {
                watched.removeAt(existingIdx)
                persistAndSync()
                refreshWatchedUi()
                updateDetailActionButton()
                showToast("Удалено из просмотренных")
            }
        } else {
            detailActionBtn.text = "Добавить в просмотренные"
            detailActionBtn.background = roundedBg(Color.parseColor("#4276DA"), 8)
            detailActionBtn.setTextColor(Color.WHITE)
            detailActionBtn.setOnClickListener {
                val entry = (currentDetail ?: release).toWatchedEntry()
                watched.add(entry)
                persistAndSync()
                refreshWatchedUi()
                updateDetailActionButton()
                showToast("Добавлено в просмотренные")
            }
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

    private fun refreshWatchedUi() {
        val groups = FranchiseGrouping.groupWatched(watched)
        countBadge.text = "✦ Просмотрено: ${groups.size}"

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

        if (watched.isEmpty()) {
            emptyStateView.visibility = View.VISIBLE
            watchedListView.visibility = View.GONE
        } else {
            emptyStateView.visibility = View.GONE
            watchedListView.visibility = View.VISIBLE
        }
        watchedAdapter.notifyDataSetChanged()
    }

    private fun persistAndSync() {
        Storage.saveWatched(this, watched)
        val activeSession = session ?: return
        val snapshot = watched.toList()
        cloudStatusText.visibility = View.VISIBLE
        cloudStatusText.setTextColor(Color.parseColor("#A0B9E6"))
        cloudStatusText.text = "Синхронизация с облаком..."

        bgPool.execute {
            val res = FirebaseClient.pushCloudWatched(activeSession, snapshot)
            mainHandler.post {
                when (res) {
                    is ApiResult.Ok -> {
                        session = res.value
                        FirebaseClient.saveSession(this, res.value)
                        cloudStatusText.setTextColor(Color.parseColor("#00E5FF"))
                        cloudStatusText.text = "✨ Синхронизировано"
                    }
                    is ApiResult.Err -> {
                        cloudStatusText.setTextColor(Color.parseColor("#E17878"))
                        cloudStatusText.text = "Офлайн (${res.message})"
                    }
                }
            }
        }
    }

    private fun pullCloudAsync(silent: Boolean = false) {
        val activeSession = session ?: return
        cloudStatusText.visibility = View.VISIBLE
        cloudStatusText.setTextColor(Color.parseColor("#A0B9E6"))
        cloudStatusText.text = "Загрузка из облака..."

        bgPool.execute {
            val res = FirebaseClient.fetchCloudWatched(activeSession)
            mainHandler.post {
                when (res) {
                    is ApiResult.Ok -> {
                        val (newSess, cloudEntries) = res.value
                        session = newSess
                        FirebaseClient.saveSession(this, newSess)
                        if (!cloudEntries.isNullOrEmpty()) {
                            watched = cloudEntries
                            Storage.saveWatched(this, watched)
                            refreshWatchedUi()
                            cloudStatusText.setTextColor(Color.parseColor("#78E1A5"))
                            cloudStatusText.text = "Синхронизировано"
                        } else if (watched.isNotEmpty()) {
                            persistAndSync()
                        } else {
                            cloudStatusText.setTextColor(Color.parseColor("#78E1A5"))
                            cloudStatusText.text = "Синхронизировано"
                        }
                        if (!silent) showToast("Облако синхронизировано")
                    }
                    is ApiResult.Err -> {
                        cloudStatusText.setTextColor(Color.parseColor("#E17878"))
                        cloudStatusText.text = "Офлайн (${res.message})"
                        if (!silent) showToast(res.message)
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
        } else {
            cloudBtn.text = "✨ Войти / Облако"
            cloudBtn.background = roundedBg(Color.parseColor("#2A163E"), 6, Color.parseColor("#D500F9"))
            cloudBtn.setTextColor(Color.parseColor("#F5C8FF"))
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
                                session = null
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
                    pullCloudAsync(silent = false)
                }
                .setNegativeButton("Выйти") { _, _ ->
                    FirebaseClient.clearSession(this)
                    Storage.clearWatchedCache(this)
                    session = null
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

                                if (pullRes is ApiResult.Ok && !pullRes.value.second.isNullOrEmpty()) {
                                    watched = pullRes.value.second!!
                                    Storage.saveWatched(this, watched)
                                    refreshWatchedUi()
                                    cloudStatusText.visibility = View.VISIBLE
                                    cloudStatusText.setTextColor(Color.parseColor("#78E1A5"))
                                    cloudStatusText.text = "Синхронизировано"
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
            val delBtn: TextView

            if (convertView == null) {
                rowContainer = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(9), dp(10), dp(9))
                }
                titleTv = TextView(this@MainActivity).apply {
                    maxLines = 1
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    }
                }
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
                rowContainer.addView(titleTv)
                rowContainer.addView(delBtn)
                rowContainer.tag = arrayOf(titleTv, delBtn)
            } else {
                rowContainer = convertView as LinearLayout
                val h = rowContainer.tag as Array<*>
                titleTv = h[0] as TextView
                delBtn = h[1] as TextView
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
