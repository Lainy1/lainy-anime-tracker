package com.aniliberty.tracker

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.util.Rational
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.yandex.mobile.ads.common.AdError
import com.yandex.mobile.ads.common.AdRequestConfiguration
import com.yandex.mobile.ads.common.AdRequestError
import com.yandex.mobile.ads.common.ImpressionData
import com.yandex.mobile.ads.common.MobileAds
import com.yandex.mobile.ads.rewarded.Reward
import com.yandex.mobile.ads.rewarded.RewardedAd
import com.yandex.mobile.ads.rewarded.RewardedAdEventListener
import com.yandex.mobile.ads.rewarded.RewardedAdLoadListener
import com.yandex.mobile.ads.rewarded.RewardedAdLoader
import org.json.JSONArray
import org.json.JSONObject
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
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
    // v1.8.1 / v2.0.0: Admin Telegram 2FA + Trusted Device (session_2fa_token kept strictly in memory)
    private var admin2faToken: String? = null
    private var twoFaOverlay: View? = null
    private lateinit var deviceId: String

    private enum class UnifiedButtonStyle { PRIMARY, SECONDARY, DANGER }

    private enum class HomeTab { All, Watching, Planned, Watched, Dropped, Downloads, Stats, Calendar, DailyAnime }

    private enum class PipTarget { NONE, ONLINE_CUSTOM_VIEW, ONLINE_WEBVIEW, OFFLINE_PLAYER }
    private enum class SortOrder(val label: String) {
        DateAddedDesc("По дате добавления"),
        RatingDesc("По оценке (10 → 1)"),
        TitleAsc("По названию (А–Я)"),
        YearDesc("По году выхода")
    }
    private var activeTab = HomeTab.All
    private var activeSort = SortOrder.DateAddedDesc
    private var selectedGenre: String? = null
    private var lastRandomTitle: String? = null
    private var rouletteShortOnly = false

    private var calendarLoading = false
    private var calendarFetched = false
    private var calendarItems: List<CalendarAnimeItem> = emptyList()
    private var calendarError: String? = null
    private var selectedCalendarDay: Int = AnimeApi.todayWeekdayIndex()
    private var useGridLayout: Boolean = true
    private var englishBackfillStarted: Boolean = false
    private lateinit var layoutToggleBtn: TextView

    private var localUpdatedAt = 0L
    private var isDirty = false
    private var cloudBusy = false
    private var pendingCloudFlushAfterBusy = false
    private var dirtyPushRunnable: Runnable? = null
    private var autoSyncRunnable: Runnable? = null
    private var lastAutoSyncCheckMs = 0L
    private var lastCloudProgressWriteMs = 0L
    private var lastLocalWatchedSaveMs = 0L
    private var pendingCurrentWatchingUpdate: FirebaseClient.CurrentWatchingUpdate =
        FirebaseClient.CurrentWatchingUpdate.Keep
    private var currentWatchingIsSet = false
    private var lastPushedCurrentWatchingKey: String? = null
    private var playerSessionHadChange = false
    private var ongoingCheckStarted = false

    private var latestSearchId = 0L
    private var searchRunnable: Runnable? = null
    private var noteSaveRunnable: Runnable? = null
    private var suppressNoteWatcher = false
    @Volatile
    private var currentDetail: AnimeRelease? = null
    private var backCallback: Any? = null

    // UI references
    private lateinit var rootContainer: FrameLayout
    private lateinit var homeView: LinearLayout
    private lateinit var statsView: ScrollView
    private lateinit var calendarView: ScrollView
    private lateinit var dailyView: ScrollView
    private lateinit var downloadsView: ScrollView
    private lateinit var detailView: ScrollView

    private lateinit var countBadge: TextView
    private lateinit var updateBtn: TextView
    private lateinit var cloudBtn: TextView
    private lateinit var friendsBtn: TextView
    private lateinit var importExportBtn: TextView
    private lateinit var syncNowBtn: TextView
    private lateinit var cloudStatusText: TextView
    private lateinit var searchInput: EditText
    private lateinit var clearSearchBtn: TextView
    private lateinit var searchGenreBtn: TextView
    private lateinit var activeSearchGenresScroll: HorizontalScrollView
    private lateinit var activeSearchGenresRow: LinearLayout
    private var catalogGenres: List<CatalogGenre> = AnimeApi.fallbackCatalogGenres()
    private var catalogFilters = CatalogFilters()
    private var searchPage = 1
    private var searchHasMore = false
    private var isLoadingMoreSearch = false
    private var searchGenresDialog: AlertDialog? = null
    private lateinit var searchPanel: LinearLayout
    private lateinit var searchLoadMoreFooter: LinearLayout
    private lateinit var searchLoadMoreBtn: TextView
    private lateinit var searchLoadMoreProgress: ProgressBar
    private lateinit var searchProgress: ProgressBar
    private lateinit var searchStatusLabel: TextView
    private lateinit var searchListView: ListView
    private lateinit var tabsRow: LinearLayout
    private lateinit var filterBar: HorizontalScrollView
    private lateinit var sortBtn: TextView
    private lateinit var genreBtn: TextView
    private lateinit var randomBtn: TextView
    private lateinit var rouletteFilterBtn: TextView
    private lateinit var emptyStateView: LinearLayout
    private lateinit var emptyStateScroll: ScrollView
    private lateinit var emptyTitleTv: TextView
    private lateinit var watchedListView: ListView
    private lateinit var homeScrollHeader: LinearLayout
    private lateinit var watchedHeaderHost: FrameLayout
    private lateinit var calendarHeaderHost: FrameLayout
    private lateinit var dailyHeaderHost: FrameLayout
    private lateinit var statsHeaderHost: FrameLayout
    private lateinit var downloadsHeaderHost: FrameLayout
    private var dailyState: DailyAnimeState = DailyAnimeState()
    private var dailyLoading = false
    private var dailyError: String? = null
    private var dailyReqId = 0L
    private var dailyDirty = false
    private var dailySyncInFlight = false
    private var dailyWaitingInitialSync = false
    private var dailyCountdownRunnable: Runnable? = null
    private var downloadsTesters: DownloadsTestersConfig = DownloadsTestersConfig()
    private var hideCompletedInSearch: Boolean = false
    private var searchHistory: List<String> = emptyList()
    private lateinit var searchHistoryScroll: HorizontalScrollView
    private lateinit var searchHistoryRow: LinearLayout
    private var updateDialogShownThisSession = false
    private var periodicOngoingRunnable: Runnable? = null
    private lateinit var emptyHeaderHost: FrameLayout

    // Detail UI references
    private lateinit var detailContainer: LinearLayout
    private lateinit var detailPoster: ImageView
    private lateinit var detailTitle: TextView
    private lateinit var detailEngTitle: TextView
    private lateinit var detailChipsRow: LinearLayout
    private lateinit var detailGenresText: TextView
    private lateinit var detailDesc: TextView
    private lateinit var relatedSection: LinearLayout
    private lateinit var commentsSection: LinearLayout
    private lateinit var commentsTitleTv: TextView
    private lateinit var commentsStatusTv: TextView
    private lateinit var commentsInputEt: EditText
    private lateinit var commentsInputRow: LinearLayout
    private lateinit var commentsGuestTv: TextView
    private lateinit var commentsListContainer: LinearLayout
    private var currentCommentsReleaseKey: String? = null
    private var commentsList: List<ReleaseComment> = emptyList()
    private var commentsLoading = false
    private var commentsPosting = false
    private lateinit var relatedStatusTv: TextView
    private lateinit var relatedContainer: LinearLayout
    private lateinit var detailTrailerBtn: TextView
    private lateinit var detailRefreshBtn: TextView
    private lateinit var detailStatusRow: LinearLayout
    private lateinit var detailRatingRow: LinearLayout
    private lateinit var detailNoteInput: EditText
    private lateinit var detailProgressText: TextView

    // Online Player UI references
    private lateinit var playerContainer: FrameLayout
    private lateinit var detailWebView: WebView
    private lateinit var playerPipBtn: TextView
    private lateinit var playerDownloadBtn: TextView
    private lateinit var playerOpenBrowserBtn: TextView
    private var defaultPlayerHeightPx = 0
    private var isPlayerPlaying = false
    private var lastPlayerEp = 0
    private var lastPlayerPosSec = 0
    private var lastPlayerDurSec = 0
    private var rewardedAdLoader: RewardedAdLoader? = null
    private var activeRewardedAd: RewardedAd? = null
    private var adRequestToken: Long = 0L
    private var adLoadTimeoutRunnable: Runnable? = null

    // Compact "Continue Watching" card references (v2.0.0 Stage 3)
    private lateinit var continueCard: LinearLayout
    private lateinit var continuePosterIv: ImageView
    private lateinit var continueTitleTv: TextView
    private lateinit var continueMetaTv: TextView
    private lateinit var continueProgTrack: FrameLayout
    private lateinit var continueProgFill: View
    private lateinit var continueBtn: TextView
    private var isInPipMode = false
    private var pipTarget = PipTarget.NONE
    private var pipOverlayContainer: FrameLayout? = null
    private val pipSavedRootVisibilities = HashMap<View, Int>()
    private var pipSavedViewParent: ViewGroup? = null
    private var pipSavedViewIndex = -1
    private var pipSavedViewLp: ViewGroup.LayoutParams? = null
    private var pipWasFullscreen = false
    private lateinit var downloadManager: DownloadManager
    private var pendingNotificationDownloadReqs: List<EnqueueDownloadRequest>? = null
    private val downloadUiListener: () -> Unit = {
        if (!isFinishing && !isDestroyed) {
            refreshWatchedUi()
        }
    }
    private lateinit var offlinePlayerController: OfflinePlayerController
    private val localPosterCache = HashMap<String, Bitmap?>()
    private var dlConfirmDeleteAnimeId: Long? = null

    @Volatile
    private var currentDetailToken = 0L
    private var isMetaFetching = false
    private var kodikLoading = false
    private var kodikCatalog: KodikCatalog? = null
    private var liveKodikTranslations: List<KodikTranslation> = emptyList()
    private var onLiveKodikDubsUpdated: (() -> Unit)? = null
    private val kodikCatalogCache = HashMap<Long, KodikCatalog>()
    private var kodikError: String? = null
    private var alEpisodesLoading = false
    private var alEpisodes: List<AnimeEpisode> = emptyList()
    private var alEpisodesError: String? = null
    private var pendingResumeEpisode: Int? = null
    private var pendingResumeSec: Int = 0
    private var restoredPlayerSource: String = Storage.PLAYER_SOURCE_KODIK
    private var restoredPreferredDub: String = ""
    private var restoredTranslationId: String = ""
    private var playerSourceUserSetInSession: Boolean = false
    private var playerPageTokenLoaded: Long = -1L
    private var currentBrowserUrl: String? = null
    private var playerWebViewUserAgent: String = AnimeApi.KODIK_BROWSER_USER_AGENT
    private var customVideoView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var isPlayerContainerFullscreen = false
    private var episodeSwitchFsGuardUntilMs = 0L
    private var fullscreenOverlayContainer: FrameLayout? = null
    private var savedPlayerContainerIndex = -1
    private var savedPlayerContainerLp: ViewGroup.LayoutParams? = null

    private val searchResults = ArrayList<AnimeRelease>()
    private val flatRows = ArrayList<WatchedRow>()

    private lateinit var searchAdapter: SearchAdapter
    private lateinit var watchedAdapter: WatchedAdapter
    private var userProfile: UserProfile = UserProfile()
    private var profileLoadedFromCloud: Boolean = false
    private lateinit var profileScreen: ProfileScreen
    private lateinit var friendsScreen: FriendsScreen
    private lateinit var garlandView: GarlandView
    private lateinit var snowOverlayView: SnowOverlayView
    private lateinit var snowToggleBtn: TextView
    private var pendingFriendRequests: Int = 0
    private lateinit var headerAvatarView: ImageView
    private lateinit var detailMarkEpsBtn: TextView

    companion object {
        private const val REQ_EXPORT_TXT = 1001
        private const val REQ_IMPORT_TXT = 1002
        private const val REQ_EXPORT_JSON = 1003
        private const val REQ_IMPORT_JSON = 1004
        private const val REQ_PICK_AVATAR = 1005
        private const val REQ_EXPORT_SHIKIMORI_JSON = 1006
        private const val REQ_CODE_POST_NOTIFICATIONS = 4210
        private val APP_VERSION_NUM: String get() = BuildConfig.VERSION_NAME
        private val APP_VERSION: String get() = "v${BuildConfig.VERSION_NAME}"
        private const val GITHUB_OWNER = "Lainy1"
        private const val GITHUB_REPO = "lainy-anime-tracker"
        private const val PLAYER_VAST_TAG_URL = "https://lainy1.github.io/lainy-anime-tracker/vast.xml"
        private const val AUTO_SYNC_INTERVAL_MS = 300_000L
        private const val CLOUD_PLAYBACK_SYNC_INTERVAL_MS = 180_000L
        private const val LOCAL_WATCHED_SAVE_INTERVAL_MS = 10_000L
    }

    sealed class WatchedRow {
        data class Single(val groupIdx: Int, val origIdx: Int, val entry: WatchedEntry) : WatchedRow()
        data class Folder(val groupIdx: Int, val group: WatchedGroup, val isOpen: Boolean) : WatchedRow()
        data class Child(val origIdx: Int, val entry: WatchedEntry) : WatchedRow()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        I18n.init(this)
        downloadManager = App.getDownloadManager(this)
        downloadManager.addListener(downloadUiListener)

        deviceId = Storage.getOrCreateDeviceId(this)
        watched = Storage.loadWatched(this)
        val loadedSession = FirebaseClient.loadSession(this)
        val isAdminStartup = loadedSession != null && FirebaseClient.isAdminEmail(loadedSession.email)
        val locallyTrustedStartup = isAdminStartup && Storage.isDeviceLocallyTrusted(
            this,
            deviceId,
            loadedSession!!.userId,
            loadedSession.email
        )
        val needStartup2FA = isAdminStartup && !locallyTrustedStartup
        session = if (needStartup2FA) null else loadedSession
        userProfile = ProfileStore.load(this)
        profileLoadedFromCloud = session == null && !needStartup2FA
        localUpdatedAt = Storage.loadLocalUpdatedAt(this)

        ImageLoader.cleanupCache(this)
        buildUi()
        refreshWatchedUi()
        updateCloudHeader()
        startEnglishTitlesBackfillIfNeeded()
        handleOpenDownloadsIntent(intent)
        if (downloadManager.hasPendingQueuedTasks()) {
            val resumed = downloadManager.resumePendingQueue()
            if (resumed > 0) {
                showToast(
                    I18n.tr(
                        "Возобновление прерванных загрузок ($resumed)...",
                        "Resuming interrupted downloads ($resumed)..."
                    )
                )
            }
        }

        when (I18n.consumeReopenTarget(this)) {
            "auth" -> mainHandler.post { showAuthDialog() }
            "profile" -> mainHandler.post {
                profileScreen.show()
                syncBackDispatcherState()
            }
        }

        if (needStartup2FA && loadedSession != null) {
            homeView.visibility = View.INVISIBLE
            checkTrustedDeviceOrShow2FA(
                uid = loadedSession.userId,
                email = loadedSession.email,
                sessionForTrust = loadedSession,
                onVerified = { trustedAuto ->
                    session = loadedSession
                    profileLoadedFromCloud = false
                    homeView.visibility = View.VISIBLE
                    updateCloudHeader()
                    runAutoSyncCycle(silent = true)
                    profileScreen.refresh(manual = false)
                    friendsScreen.refreshSilentBackground()
                    if (!trustedAuto) {
                        showToast("2FA подтверждена. Добро пожаловать!")
                    }
                },
                onCancelled = {
                    FirebaseClient.clearSession(this)
                    session = null
                    admin2faToken = null
                    profileLoadedFromCloud = true
                    if (!userProfile.isActive()) {
                        App.initMobileAdsSafely(this)
                    }
                    homeView.visibility = View.VISIBLE
                    updateCloudHeader()
                    showToast("Вход отменён")
                }
            )
        } else if (session != null) {
            profileLoadedFromCloud = false
            runAutoSyncCycle(silent = true)
            profileScreen.refresh(manual = false)
            friendsScreen.refreshSilentBackground()
            fetchDownloadsTestersAsync()
            if (locallyTrustedStartup && loadedSession != null) {
                // Silently refresh 2FA token in background without ever interrupting startup or resetting trust.
                bgPool.execute {
                    val res = FirebaseClient.checkAdmin2FATrusted(
                        loadedSession.userId,
                        loadedSession.email,
                        deviceId
                    )
                    if (res is ApiResult.Ok && res.value is FirebaseClient.TwoFaCheckResult.Trusted) {
                        mainHandler.post {
                            if (!isFinishing && !isDestroyed) {
                                admin2faToken = res.value.token
                            }
                        }
                    }
                }
            }
        } else {
            profileLoadedFromCloud = true
            if (!userProfile.isActive()) {
                App.initMobileAdsSafely(this)
            }
        }
        startOngoingCheck()
        schedulePeriodicOngoingCheck()
        checkGithubUpdates(manual = false)
    }

    override fun onResume() {
        super.onResume()
        startAutoSyncLoop()
        if (::profileScreen.isInitialized) {
            profileScreen.onResume()
        }
        if (::detailView.isInitialized && detailView.visibility == View.VISIBLE && isPlayerPlaying) {
            markCurrentWatchingActive(episode = lastPlayerEp, reason = "onResume")
        }
        if (session != null &&
            System.currentTimeMillis() - lastAutoSyncCheckMs >= 3_000L &&
            (!::detailView.isInitialized || detailView.visibility != View.VISIBLE || !isPlayerPlaying)
        ) {
            runAutoSyncCycle(silent = true)
        }
    }

    override fun onPause() {
        super.onPause()
        val inPip = isInPipMode || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode)
        if (::offlinePlayerController.isInitialized) {
            offlinePlayerController.onHostPause(inPip)
        }
        flushPendingDetailNote()
        flushActivePlayerProgressForLifecycle("onPause")
        if (!inPip) {
            stopAutoSyncLoop()
        }
    }

    override fun onStop() {
        super.onStop()
        val inPip = isInPipMode || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode)
        if (::offlinePlayerController.isInitialized) {
            offlinePlayerController.onHostStop(inPip)
        }
        val shouldClearCw = currentWatchingIsSet ||
            (::detailView.isInitialized && detailView.visibility == View.VISIBLE) ||
            pendingCurrentWatchingUpdate is FirebaseClient.CurrentWatchingUpdate.Clear
        if (shouldClearCw) {
            pendingCurrentWatchingUpdate = FirebaseClient.CurrentWatchingUpdate.Clear
        }
        flushPendingDetailNote()
        flushActivePlayerProgressForLifecycle("onStop")
        if (shouldClearCw && !inPip) {
            if (pendingCurrentWatchingUpdate is FirebaseClient.CurrentWatchingUpdate.Clear) {
                clearCurrentWatchingNow("onStop")
            } else {
                currentWatchingIsSet = false
                lastPushedCurrentWatchingKey = null
                Log.i("LainySync", "[LainySync] current_watching clear reason=onStop_with_push")
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::offlinePlayerController.isInitialized) {
            offlinePlayerController.onConfigChanged()
        }
        if (activeTab == HomeTab.Downloads && ::downloadsView.isInitialized && downloadsView.visibility == View.VISIBLE) {
            renderDownloadsView()
        }
    }

    private fun parseJsProgressPayload(raw: String?): Triple<Int, Int, Int>? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty() || trimmed == "null" || trimmed == "\"\"") return null
        return try {
            val jsonStr = if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                JSONArray("[$trimmed]").optString(0, "")
            } else {
                trimmed
            }
            if (jsonStr.isBlank()) return null
            val obj = JSONObject(jsonStr)
            val ep = obj.optInt("ep", 0)
            val sec = obj.optInt("sec", 0).coerceAtLeast(0)
            val dur = obj.optInt("dur", 0).coerceAtLeast(0)
            if (ep > 0 && sec > 0) Triple(ep, sec, dur) else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun flushActivePlayerProgressForLifecycle(reason: String) {
        val rel = currentDetail
        val detailVisible = ::detailView.isInitialized && detailView.visibility == View.VISIBLE && rel != null
        val snapEp = lastPlayerEp
        val snapSec = lastPlayerPosSec
        val snapDur = lastPlayerDurSec

        if (rel != null && snapEp > 0 && snapSec > 0) {
            handlePlayerProgress(
                episode = snapEp,
                sec = snapSec,
                durationSec = snapDur,
                ended = false,
                immediatePush = true,
                reason = reason,
                targetRelease = rel
            )
        } else if (isDirty) {
            Storage.saveWatched(this, watched)
            Storage.saveSyncMeta(this, localUpdatedAt, 0L)
            flushCloudProgressIfDirty()
        }

        if (detailVisible && ::detailWebView.isInitialized) {
            val capturedRel = rel!!
            val capturedToken = currentDetailToken
            try {
                detailWebView.evaluateJavascript(
                    "window.__lainyReadProgress ? window.__lainyReadProgress(false) : '';"
                ) { raw ->
                    val parsed = parseJsProgressPayload(raw) ?: return@evaluateJavascript
                    val (ep, sec, dur) = parsed
                    if (capturedToken == currentDetailToken) {
                        lastPlayerEp = ep
                        lastPlayerPosSec = sec
                        if (dur > 0) lastPlayerDurSec = dur
                    }
                    if (ep != snapEp || sec != snapSec || (dur > 0 && dur != snapDur) || isDirty) {
                        handlePlayerProgress(
                            episode = ep,
                            sec = sec,
                            durationSec = if (dur > 0) dur else snapDur,
                            ended = false,
                            immediatePush = true,
                            reason = "${reason}_js",
                            targetRelease = capturedRel
                        )
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOpenDownloadsIntent(intent)
    }

    private fun isDownloadsAllowed(): Boolean = canAccessDownloads(
        email = session?.email,
        uid = session?.userId,
        friendCode = userProfile.friendCode,
        testers = downloadsTesters
    )

    private fun fetchDownloadsTestersAsync() {
        val activeSession = session ?: return
        bgPool.execute {
            when (val res = FirebaseClient.fetchDownloadsTesters(activeSession)) {
                is ApiResult.Ok -> {
                    val (freshSess, cfg) = res.value
                    mainHandler.post {
                        if (isFinishing || isDestroyed) return@post
                        session = freshSess
                        FirebaseClient.saveSession(this, freshSess)
                        downloadsTesters = cfg
                        Storage.saveDownloadsTestersCache(this, cfg)
                        updateCloudHeader()
                        refreshWatchedUi()
                        if (::profileScreen.isInitialized) profileScreen.refreshViews()
                    }
                }
                is ApiResult.Err -> {
                    // Keep cached list silently on network error.
                }
            }
        }
    }

    private fun handleOpenDownloadsIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(DownloadForegroundService.EXTRA_OPEN_DOWNLOADS, false) != true) return
        intent.removeExtra(DownloadForegroundService.EXTRA_OPEN_DOWNLOADS)
        mainHandler.post {
            if (!isDownloadsAllowed()) return@post
            if (::offlinePlayerController.isInitialized && offlinePlayerController.isShown) {
                offlinePlayerController.close()
            }
            if (::detailView.isInitialized && detailView.visibility == View.VISIBLE) {
                closeDetail()
            }
            activeTab = HomeTab.Downloads
            refreshWatchedUi()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CODE_POST_NOTIFICATIONS) {
            val reqs = pendingNotificationDownloadReqs
            pendingNotificationDownloadReqs = null
            if (!reqs.isNullOrEmpty()) {
                performEnqueueDownloads(reqs)
            }
        }
    }

    private fun enqueueDownloadsWithNotifPermission(reqs: List<EnqueueDownloadRequest>) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            pendingNotificationDownloadReqs = reqs
            requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                REQ_CODE_POST_NOTIFICATIONS
            )
        } else {
            performEnqueueDownloads(reqs)
        }
    }

    private fun performEnqueueDownloads(reqs: List<EnqueueDownloadRequest>) {
        val added = downloadManager.enqueue(reqs)
        showToast(
            if (I18n.isEn()) "Added $added episode(s) to queue"
            else "Добавлено в очередь: $added эп."
        )
        refreshWatchedUi()
    }

    override fun onDestroy() {
        stopDailyCountdownTicker()
        if (::downloadManager.isInitialized) {
            downloadManager.removeListener(downloadUiListener)
        }
        if (currentWatchingIsSet || (::detailView.isInitialized && detailView.visibility == View.VISIBLE)) {
            clearCurrentWatchingNow("onDestroy")
        }
        if (::profileScreen.isInitialized) {
            profileScreen.onDestroy()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            (backCallback as? OnBackInvokedCallback)?.let { cb ->
                try {
                    onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb)
                } catch (_: Throwable) {
                }
            }
            backCallback = null
        }
        super.onDestroy()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val offlineActive = ::offlinePlayerController.isInitialized &&
                offlinePlayerController.isShown &&
                offlinePlayerController.isPlaying()
            val onlineActive = ::detailView.isInitialized &&
                detailView.visibility == View.VISIBLE &&
                (isPlayerPlaying || customVideoView != null)
            if (offlineActive || onlineActive) {
                enterPipMode()
            }
        }
    }

    private fun preparePipUi(enable: Boolean) {
        if (!::rootContainer.isInitialized) return
        if (enable) {
            if (pipTarget != PipTarget.NONE && pipSavedRootVisibilities.isNotEmpty()) {
                if (pipTarget == PipTarget.ONLINE_WEBVIEW && ::detailWebView.isInitialized) {
                    injectWebViewPipStyle(true)
                    detailWebView.onResume()
                    detailWebView.resumeTimers()
                }
                return
            }
            val target = when {
                ::offlinePlayerController.isInitialized && offlinePlayerController.isShown -> PipTarget.OFFLINE_PLAYER
                customVideoView != null -> PipTarget.ONLINE_CUSTOM_VIEW
                ::detailView.isInitialized && detailView.visibility == View.VISIBLE && ::playerContainer.isInitialized -> PipTarget.ONLINE_WEBVIEW
                else -> PipTarget.NONE
            }
            if (target == PipTarget.NONE) return
            pipTarget = target
            pipSavedRootVisibilities.clear()
            for (i in 0 until rootContainer.childCount) {
                val ch = rootContainer.getChildAt(i)
                pipSavedRootVisibilities[ch] = ch.visibility
                val keep = (target == PipTarget.ONLINE_CUSTOM_VIEW && ch === customVideoView)
                if (!keep) {
                    ch.visibility = View.GONE
                }
            }
            rootContainer.setPadding(0, 0, 0, 0)
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            when (target) {
                PipTarget.ONLINE_CUSTOM_VIEW -> {
                    customVideoView?.let { cv ->
                        cv.visibility = View.VISIBLE
                        cv.layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    }
                }
                PipTarget.ONLINE_WEBVIEW -> {
                    pipWasFullscreen = isPlayerContainerFullscreen
                    val ov = pipOverlayContainer ?: FrameLayout(this).apply {
                        setBackgroundColor(Color.BLACK)
                    }.also { pipOverlayContainer = it }
                    val parent = playerContainer.parent as? ViewGroup
                    if (parent != null && parent !== ov) {
                        pipSavedViewParent = parent
                        pipSavedViewIndex = parent.indexOfChild(playerContainer)
                        pipSavedViewLp = playerContainer.layoutParams
                        parent.removeView(playerContainer)
                    }
                    if (ov.parent == null) {
                        rootContainer.addView(
                            ov,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        )
                    }
                    ov.visibility = View.VISIBLE
                    if (playerContainer.parent !== ov) {
                        ov.addView(
                            playerContainer,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        )
                    }
                    playerContainer.visibility = View.VISIBLE
                    if (::detailWebView.isInitialized) {
                        detailWebView.onResume()
                        detailWebView.resumeTimers()
                        injectWebViewPipStyle(true)
                    }
                }
                PipTarget.OFFLINE_PLAYER -> {
                    val vHost = offlinePlayerController.getVideoHostView()
                    offlinePlayerController.setPipChromeHidden(true)
                    val ov = pipOverlayContainer ?: FrameLayout(this).apply {
                        setBackgroundColor(Color.BLACK)
                    }.also { pipOverlayContainer = it }
                    val parent = vHost.parent as? ViewGroup
                    if (parent != null && parent !== ov) {
                        pipSavedViewParent = parent
                        pipSavedViewIndex = parent.indexOfChild(vHost)
                        pipSavedViewLp = vHost.layoutParams
                        parent.removeView(vHost)
                    }
                    if (ov.parent == null) {
                        rootContainer.addView(
                            ov,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        )
                    }
                    ov.visibility = View.VISIBLE
                    if (vHost.parent !== ov) {
                        ov.addView(
                            vHost,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        )
                    }
                    vHost.visibility = View.VISIBLE
                }
                PipTarget.NONE -> {}
            }
        } else {
            val prevTarget = pipTarget
            if (prevTarget == PipTarget.NONE && pipSavedRootVisibilities.isEmpty()) return
            pipTarget = PipTarget.NONE

            val ov = pipOverlayContainer
            if (ov != null) {
                val detached = when (prevTarget) {
                    PipTarget.ONLINE_WEBVIEW -> if (::playerContainer.isInitialized) playerContainer else null
                    PipTarget.OFFLINE_PLAYER -> if (::offlinePlayerController.isInitialized) offlinePlayerController.getVideoHostView() else null
                    else -> null
                }
                if (detached != null && detached.parent === ov) {
                    ov.removeView(detached)
                    val savedP = pipSavedViewParent
                    if (savedP != null && detached.parent == null) {
                        savedP.addView(
                            detached,
                            pipSavedViewIndex.coerceIn(0, savedP.childCount),
                            pipSavedViewLp
                        )
                    }
                }
                if (ov.parent != null) {
                    rootContainer.removeView(ov)
                }
            }
            pipSavedViewParent = null
            pipSavedViewIndex = -1
            pipSavedViewLp = null

            for ((v, vis) in pipSavedRootVisibilities) {
                if (::snowOverlayView.isInitialized && v === snowOverlayView && !I18n.isSnowEnabled()) {
                    v.visibility = View.GONE
                } else {
                    v.visibility = vis
                }
            }
            pipSavedRootVisibilities.clear()

            if (prevTarget == PipTarget.ONLINE_WEBVIEW && ::detailWebView.isInitialized) {
                injectWebViewPipStyle(false)
                if (!pipWasFullscreen && ::playerContainer.isInitialized) {
                    val maxW = (resources.displayMetrics.widthPixels - dp(28)).coerceAtLeast(dp(240))
                    val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                    val h = defaultPlayerHeightPx.coerceAtLeast(dp(180))
                    val w = if (isLandscape) ((h - dp(42)).coerceAtLeast(dp(140)) * 16 / 9).coerceAtMost(maxW) else ViewGroup.LayoutParams.MATCH_PARENT
                    playerContainer.layoutParams = LinearLayout.LayoutParams(w, h).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                        topMargin = dp(8)
                    }
                }
            }
            if (prevTarget == PipTarget.OFFLINE_PLAYER && ::offlinePlayerController.isInitialized) {
                offlinePlayerController.setPipChromeHidden(false)
            }
            if (!isPlayerContainerFullscreen) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            rootContainer.requestApplyInsets()
        }
    }

    private fun injectWebViewPipStyle(enable: Boolean) {
        if (!::detailWebView.isInitialized) return
        val js = if (enable) {
            """
            (function(){
              window.__lainySetPipMode && window.__lainySetPipMode(true);
              var s = document.getElementById('lainy-pip-style');
              if (!s) {
                s = document.createElement('style');
                s.id = 'lainy-pip-style';
                (document.head || document.documentElement).appendChild(s);
              }
              s.textContent = 'html, body { margin:0!important; padding:0!important; width:100vw!important; height:100vh!important; overflow:hidden!important; background:#000!important; } #topBar, #noticeBanner, #statusOverlay, #trailerOverlay { display:none!important; } iframe, #kodikFrame, #stage, #hlsVideo, video { position:fixed!important; inset:0!important; top:0!important; left:0!important; width:100vw!important; height:100vh!important; max-width:none!important; max-height:none!important; border:0!important; z-index:999999!important; object-fit:contain!important; background:#000!important; }';
            })();
            """.trimIndent()
        } else {
            """
            (function(){
              var s = document.getElementById('lainy-pip-style');
              if (s && s.parentNode) s.parentNode.removeChild(s);
              window.__lainySetPipMode && window.__lainySetPipMode(false);
            })();
            """.trimIndent()
        }
        detailWebView.evaluateJavascript(js, null)
    }

    private fun enterPipMode() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            showToast(I18n.t("PiP недоступен на этом устройстве"))
            return
        }
        try {
            preparePipUi(true)
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .build()
            val entered = enterPictureInPictureMode(params)
            if (!entered) {
                preparePipUi(false)
                showToast(I18n.t("PiP недоступен на этом устройстве"))
            }
        } catch (_: Exception) {
            preparePipUi(false)
            showToast(I18n.t("PiP недоступен на этом устройстве"))
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isInPipMode = isInPictureInPictureMode
        if (isInPictureInPictureMode) {
            preparePipUi(true)
            if (::detailWebView.isInitialized) {
                detailWebView.onResume()
                detailWebView.resumeTimers()
            }
        } else {
            preparePipUi(false)
        }
    }

    private fun hasActiveBackConsumer(): Boolean =
        twoFaOverlay != null ||
            customVideoView != null ||
            isPlayerContainerFullscreen ||
            (::offlinePlayerController.isInitialized && offlinePlayerController.isShown) ||
            (::friendsScreen.isInitialized && friendsScreen.isShown) ||
            (::profileScreen.isInitialized && profileScreen.isShown) ||
            (::detailView.isInitialized && detailView.visibility == View.VISIBLE)

    private fun syncHomeSearchFocusPolicy() {
        if (!::homeView.isInitialized || !::searchInput.isInitialized) return
        val overlayOpen =
            (searchGenresDialog?.isShowing == true) ||
            (::friendsScreen.isInitialized && friendsScreen.isShown) ||
            (::profileScreen.isInitialized && profileScreen.isShown) ||
            (::offlinePlayerController.isInitialized && offlinePlayerController.isShown) ||
            (::detailView.isInitialized && detailView.visibility == View.VISIBLE)
        if (overlayOpen) {
            searchInput.clearFocus()
            searchInput.isFocusable = false
            searchInput.isFocusableInTouchMode = false
            homeView.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        } else {
            homeView.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            searchInput.isFocusable = true
            searchInput.isFocusableInTouchMode = true
        }
    }

    private fun syncBackDispatcherState() {
        syncHomeSearchFocusPolicy()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val needCallback = hasActiveBackConsumer()
        if (needCallback && backCallback == null) {
            val cb = OnBackInvokedCallback { handleBackPress() }
            backCallback = cb
            try {
                onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    cb
                )
            } catch (_: Throwable) {
                backCallback = null
            }
        } else if (!needCallback && backCallback != null) {
            (backCallback as? OnBackInvokedCallback)?.let { cb ->
                try {
                    onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb)
                } catch (_: Throwable) {
                }
            }
            backCallback = null
        }
    }

    override fun onBackPressed() {
        handleBackPress()
    }

    private fun handleBackPress() {
        when {
            twoFaOverlay != null -> return
            customVideoView != null || isPlayerContainerFullscreen -> {
                setPlayerContainerFullscreen(false)
                syncBackDispatcherState()
            }
            ::offlinePlayerController.isInitialized && offlinePlayerController.isShown -> {
                offlinePlayerController.close()
                syncBackDispatcherState()
            }
            ::friendsScreen.isInitialized && friendsScreen.isShown -> {
                friendsScreen.close()
                syncBackDispatcherState()
            }
            ::profileScreen.isInitialized && profileScreen.isShown -> {
                profileScreen.close()
                syncBackDispatcherState()
            }
            ::detailView.isInitialized && detailView.visibility == View.VISIBLE -> {
                closeDetail()
                syncBackDispatcherState()
            }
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
        } else if (requestCode == REQ_EXPORT_JSON) {
            try {
                val json = Storage.buildExportJson(watched)
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(json.toByteArray(Charsets.UTF_8))
                }
                showToast("Полный бэкап сохранён в .json")
            } catch (e: Exception) {
                showToast("Ошибка экспорта JSON: ${e.message}")
            }
        } else if (requestCode == REQ_EXPORT_SHIKIMORI_JSON) {
            try {
                val res = Storage.buildExportShikimoriJson(watched)
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(res.json.toByteArray(Charsets.UTF_8))
                }
                val msg = if (res.skipped > 0) {
                    I18n.t("Экспорт для Shikimori: сохранено ${res.exported} (пропущено без Shikimori ID: ${res.skipped})")
                } else {
                    I18n.t("Экспорт для Shikimori: сохранено ${res.exported}")
                }
                showToast(msg)
            } catch (e: Exception) {
                showToast("Ошибка экспорта Shikimori JSON: ${e.message}")
            }
        } else if (requestCode == REQ_PICK_AVATAR) {
            if (::profileScreen.isInitialized) {
                profileScreen.onAvatarPicked(uri)
            }
        } else if (requestCode == REQ_IMPORT_JSON) {
            try {
                val content = contentResolver.openInputStream(uri)?.use { inp ->
                    inp.bufferedReader(Charsets.UTF_8).readText()
                } ?: ""
                val (added, updated) = Storage.importWatchedJson(content, watched)
                if (added > 0 || updated > 0) {
                    persistAndSync()
                    refreshWatchedUi()
                }
                showToast("Восстановлено из .json: добавлено $added, обновлено $updated")
            } catch (e: Exception) {
                showToast("Ошибка импорта JSON: ${e.message}")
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
            setBackgroundColor(Color.parseColor("#0B0E17"))
            descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            setOnApplyWindowInsetsListener { v, insets ->
                if (customVideoView != null) {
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

        // Interactive Christmas neon garland (tap bulbs to pop / replace)
        garlandView = GarlandView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(44)
            ).apply { bottomMargin = dp(2) }
            onAllBulbsPopped = {
                if (::snowOverlayView.isInitialized && !isInPipMode) {
                    snowOverlayView.triggerEasterEgg()
                }
            }
        }
        homeView.addView(garlandView)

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

        headerAvatarView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = roundedBg(Color.parseColor("#141A2B"), 14, Color.parseColor("#9B51E0"))
            circleOutline(this)
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(8) }
            visibility = View.GONE
            setOnClickListener { openProfileOrAuth() }
        }

        countBadge = TextView(this).apply {
            text = I18n.t("✦ Всего: 0")
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#22D3EE"))
            background = roundedBg(Color.parseColor("#141A2B"), 999, Color.parseColor("#22D3EE"))
            setPadding(dp(11), dp(5), dp(11), dp(5))
        }

        topRow.addView(logoView)
        topRow.addView(titleCol)
        snowToggleBtn = TextView(this).apply {
            text = "❄"
            textSize = 14f
            gravity = Gravity.CENTER
            val on = I18n.isSnowEnabled()
            setTextColor(Color.parseColor(if (on) "#7DD3FC" else "#64748B"))
            background = roundedBg(
                Color.parseColor(if (on) "#122438" else "#141826"),
                999,
                Color.parseColor(if (on) "#38BDF8" else "#303A52")
            )
            setPadding(dp(9), dp(4), dp(9), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            setOnClickListener {
                val next = !I18n.isSnowEnabled()
                I18n.setSnowEnabled(this@MainActivity, next)
                snowOverlayView.snowEnabled = next
                snowOverlayView.registerSnowToggleTap()
                updateSnowToggleBtnUi()
                if (::profileScreen.isInitialized) profileScreen.refreshViews()
                showToast(
                    if (next) I18n.tr("Падающий снег: ВКЛ", "Falling snow: ON")
                    else I18n.tr("Падающий снег: ВЫКЛ", "Falling snow: OFF")
                )
            }
        }
        topRow.addView(snowToggleBtn)
        topRow.addView(headerAvatarView)
        topRow.addView(countBadge)
        homeView.addView(topRow)

        // Compact adaptive desktop-style header bar (scrolls cleanly on 360-412dp without clipping)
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

        updateBtn = makeChipButton("⬆ Обновить", "#22D3EE", "#0B0E17") {}
        updateBtn.setTypeface(null, Typeface.BOLD)
        updateBtn.visibility = View.GONE

        cloudBtn = makeChipButton("✨ Войти / Облако", "#1D1433", "#F0DBFF") {
            openProfileOrAuth()
        }.apply {
            background = roundedBg(Color.parseColor("#1D1433"), 999, Color.parseColor("#9B51E0"))
            setTypeface(null, Typeface.BOLD)
        }

        friendsBtn = makeChipButton("👥 Друзья", "#141A2B", "#D7E8FF") {
            openFriendsOrAuth()
        }.apply {
            background = roundedBg(Color.parseColor("#141A2B"), 999, Color.parseColor("#22D3EE"))
            setTypeface(null, Typeface.BOLD)
        }

        syncNowBtn = TextView(this).apply {
            text = "↻"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#22D3EE"))
            background = roundedBg(Color.parseColor("#141A2B"), 999, Color.parseColor("#22D3EE"))
            setOnClickListener { runAutoSyncCycle(silent = false) }
            visibility = View.GONE
        }

        importExportBtn = makeChipButton("📦 Импорт / Экспорт ▾", "#141A2B", "#DCE6FA") {
            showImportExportMenu(importExportBtn)
        }.apply {
            background = roundedBg(Color.parseColor("#141A2B"), 999, Color.parseColor("#263252"))
        }

        actionsRow.addView(updateBtn, marginEndParams(dp(6)))
        actionsRow.addView(cloudBtn, marginEndParams(dp(6)))
        actionsRow.addView(friendsBtn, marginEndParams(dp(6)))
        actionsRow.addView(
            syncNowBtn,
            LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(6) }
        )
        actionsRow.addView(importExportBtn)
        actionsScroll.addView(actionsRow)
        homeView.addView(actionsScroll)

        cloudStatusText = TextView(this).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#4ADE80"))
            visibility = View.GONE
            setPadding(dp(2), dp(5), 0, 0)
        }
        homeView.addView(cloudStatusText)

        // Compact "Continue Watching" card right under the header
        continueCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = RippleDrawable(
                ColorStateList.valueOf(Color.parseColor("#3300E5FF")),
                roundedBg(Color.parseColor("#121829"), 12, Color.parseColor("#00C3E1")),
                null
            )
            setPadding(dp(10), dp(8), dp(10), dp(8))
            isClickable = true
            isFocusable = true
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val cwTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = false
            isFocusable = false
        }
        continuePosterIv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = roundedBg(Color.parseColor("#1C243A"), 6)
            isClickable = false
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(62)).apply { marginEnd = dp(10) }
        }
        val cwInfoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = false
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        continueMetaTv = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#22D3EE"))
            setTypeface(null, Typeface.BOLD)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            isClickable = false
            isFocusable = false
        }
        continueTitleTv = TextView(this).apply {
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F0F6FF"))
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            isClickable = false
            isFocusable = false
        }
        continueProgTrack = FrameLayout(this).apply {
            background = roundedBg(Color.parseColor("#1E293B"), 4)
            isClickable = false
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(4)
            ).apply { topMargin = dp(5) }
        }
        continueProgFill = View(this).apply {
            background = roundedBg(Color.parseColor("#00E5FF"), 4)
            isClickable = false
            isFocusable = false
            layoutParams = FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        continueProgTrack.addView(continueProgFill)
        cwInfoCol.addView(continueMetaTv)
        cwInfoCol.addView(continueTitleTv)
        cwInfoCol.addView(continueProgTrack)
        cwTopRow.addView(continuePosterIv)
        cwTopRow.addView(cwInfoCol)
        continueCard.addView(cwTopRow)

        continueBtn = TextView(this).apply {
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0B0F19"))
            gravity = Gravity.CENTER
            background = roundedBg(Color.parseColor("#00E5FF"), 8)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            isClickable = false
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        continueCard.addView(continueBtn)
        homeScrollHeader = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        watchedHeaderHost = FrameLayout(this)
        calendarHeaderHost = FrameLayout(this)
        dailyHeaderHost = FrameLayout(this)
        statsHeaderHost = FrameLayout(this)
        downloadsHeaderHost = FrameLayout(this)
        emptyHeaderHost = FrameLayout(this)
        homeScrollHeader.addView(continueCard)

        // Search Bar (pill-shaped desktop style) + compact Genres button
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        val searchBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(Color.parseColor("#141A2B"), 999, Color.parseColor("#263252"))
            setPadding(dp(14), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            ).apply { marginEnd = dp(8) }
        }

        searchInput = EditText(this).apply {
            hint = I18n.t("Поиск аниме, ссылка или ID...")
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

        searchGenreBtn = TextView(this).apply {
            text = "${I18n.tr("Фильтры", "Filters")} ▾"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#DCE6FA"))
            background = roundedBg(Color.parseColor("#141A2B"), 999, Color.parseColor("#263252"))
            setPadding(dp(12), dp(9), dp(12), dp(9))
            isFocusable = false
            isFocusableInTouchMode = false
            setOnClickListener { showSearchGenrePickerDialog() }
        }

        searchBox.addView(searchInput)
        searchBox.addView(clearSearchBtn)
        searchRow.addView(searchBox)
        searchRow.addView(searchGenreBtn)
        homeScrollHeader.addView(searchRow)

        activeSearchGenresScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        activeSearchGenresRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        activeSearchGenresScroll.addView(activeSearchGenresRow)
        homeScrollHeader.addView(activeSearchGenresScroll)

        // Search history quick chips (shown when input is empty & focused)
        searchHistoryScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        searchHistoryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        searchHistoryScroll.addView(searchHistoryRow)
        homeScrollHeader.addView(searchHistoryScroll)

        // Search Results Panel
        searchPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(Color.parseColor("#181C25"), 8, Color.parseColor("#343E52"))
            setPadding(dp(8), dp(8), dp(8), dp(8))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(280)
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
        val footerWrapper = FrameLayout(this)
        searchLoadMoreFooter = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(10), dp(8), dp(8))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        searchLoadMoreProgress = ProgressBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) }
            visibility = View.GONE
        }
        searchLoadMoreBtn = TextView(this).apply {
            text = I18n.tr("Загрузить ещё", "Load more")
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#A0F8FF"))
            background = roundedBg(Color.parseColor("#122E42"), 8, Color.parseColor("#00C3E1"))
            setPadding(dp(18), dp(8), dp(18), dp(8))
            setOnClickListener {
                if (!isLoadingMoreSearch && searchHasMore) {
                    val q = searchInput.text?.toString()?.trim().orEmpty()
                    val effQ = if (q.length >= 3) q else ""
                    triggerSearch(effQ, append = true)
                }
            }
        }
        searchLoadMoreFooter.addView(searchLoadMoreProgress)
        searchLoadMoreFooter.addView(searchLoadMoreBtn)
        footerWrapper.addView(searchLoadMoreFooter)

        val searchTouchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        searchListView = ListView(this).apply {
            addFooterView(footerWrapper, null, false)
            adapter = searchAdapter
            isFocusable = false
            isFocusableInTouchMode = false
            isNestedScrollingEnabled = true
            divider = null
            dividerHeight = dp(6)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply { topMargin = dp(4) }
            var touchStartY = 0f
            setOnTouchListener { v, event ->
                val canScrollUp = v.canScrollVertically(-1)
                val canScrollDown = v.canScrollVertically(1)
                val canScroll = canScrollUp || canScrollDown
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        touchStartY = event.y
                        v.parent?.requestDisallowInterceptTouchEvent(canScroll)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (!canScroll) {
                            v.parent?.requestDisallowInterceptTouchEvent(false)
                        } else {
                            val dy = event.y - touchStartY
                            val atTopPullingDown = dy > searchTouchSlop && !canScrollUp
                            val atBottomPullingUp = dy < -searchTouchSlop && !canScrollDown
                            v.parent?.requestDisallowInterceptTouchEvent(!(atTopPullingDown || atBottomPullingUp))
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                    }
                }
                false
            }
            setOnItemClickListener { _, _, position, _ ->
                if (position in searchResults.indices) {
                    openDetail(searchResults[position])
                }
            }
        }
        searchPanel.addView(searchListView)
        homeScrollHeader.addView(searchPanel)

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
        homeScrollHeader.addView(tabsScroll)

        // Sort + Genre Filter + Random Planned row
        filterBar = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        sortBtn = makeChipButton(I18n.t("Сорт: ${activeSort.label} ▾"), "#161B2A", "#DCE6FA") {
            showSortDialog()
        }
        genreBtn = makeChipButton(I18n.t("Жанр: Все жанры ▾"), "#161B2A", "#DCE6FA") {
            showGenreDialog()
        }
        rouletteFilterBtn = makeChipButton(I18n.t("Фильтр: Все"), "#161B2A", "#DCE6FA") {
            rouletteShortOnly = !rouletteShortOnly
            refreshWatchedUi()
        }.apply {
            visibility = View.GONE
        }
        randomBtn = makeChipButton("🎲 Случайный тайтл", "#2C1642", "#F5CDFF") {
            pickRandomPlanned()
        }.apply {
            background = roundedBg(Color.parseColor("#2C1642"), 7, Color.parseColor("#D500F9"))
            visibility = View.GONE
        }
        layoutToggleBtn = makeChipButton(if (useGridLayout) "▦" else "☰", "#161B2A", "#22D3EE") {
            useGridLayout = !useGridLayout
            layoutToggleBtn.text = if (useGridLayout) "▦" else "☰"
            refreshWatchedUi()
        }.apply {
            visibility = if (isWideScreen()) View.VISIBLE else View.GONE
        }
        filterRow.addView(sortBtn, marginEndParams(dp(6)))
        filterRow.addView(genreBtn, marginEndParams(dp(6)))
        filterRow.addView(rouletteFilterBtn, marginEndParams(dp(6)))
        filterRow.addView(randomBtn, marginEndParams(dp(6)))
        filterRow.addView(layoutToggleBtn)
        filterBar.addView(filterRow)
        homeScrollHeader.addView(filterBar)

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
        homeScrollHeader.addView(divider)

        // Empty State (wrapped in ScrollView with shared header)
        emptyStateScroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            setPadding(0, 0, 0, dp(54))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val emptyWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        emptyWrap.addView(
            emptyHeaderHost,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        emptyStateView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(40), dp(20), dp(40))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        emptyTitleTv = TextView(this).apply {
            text = I18n.t("Список пока пуст")
            textSize = 17f
            setTextColor(Color.parseColor("#AFB6C4"))
            gravity = Gravity.CENTER
        }
        emptyStateView.addView(emptyTitleTv)
        emptyStateView.addView(TextView(this).apply {
            text = I18n.t("Введите от 3 символов (или ссылку Shikimori / AniLiberty) в строку поиска сверху.")
            textSize = 13.5f
            setTextColor(Color.parseColor("#78808E"))
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        })
        emptyWrap.addView(emptyStateView)
        emptyStateScroll.addView(emptyWrap)
        homeView.addView(emptyStateScroll)

        // Watched ListView (with unified scrollable headerView)
        watchedAdapter = WatchedAdapter()
        watchedListView = ListView(this).apply {
            isFocusable = false
            isFocusableInTouchMode = false
            clipToPadding = false
            setPadding(0, 0, 0, dp(54))
            setDivider(null)
            dividerHeight = dp(5)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        watchedListView.addHeaderView(watchedHeaderHost, null, false)
        watchedListView.adapter = watchedAdapter
        homeView.addView(watchedListView)

        // Stats View
        statsView = ScrollView(this).apply {
            visibility = View.GONE
            clipToPadding = false
            setPadding(0, 0, 0, dp(54))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        homeView.addView(statsView)

        // Calendar View
        calendarView = ScrollView(this).apply {
            visibility = View.GONE
            clipToPadding = false
            setPadding(0, 0, 0, dp(54))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        homeView.addView(calendarView)

        // Daily Anime View
        dailyState = Storage.loadDailyAnimeState(this)
        dailyDirty = Storage.loadDailyAnimeDirty(this)
        dailyView = ScrollView(this).apply {
            visibility = View.GONE
            clipToPadding = false
            setPadding(0, 0, 0, dp(54))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        homeView.addView(dailyView)

        // Downloads View
        downloadsView = ScrollView(this).apply {
            visibility = View.GONE
            clipToPadding = false
            setPadding(0, 0, 0, dp(54))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        homeView.addView(downloadsView)

        downloadsTesters = Storage.loadDownloadsTestersCache(this)
        hideCompletedInSearch = Storage.loadHideCompletedInSearch(this)
        searchHistory = Storage.loadSearchHistory(this)
        setupSearchWatcher()
        catalogGenres = AnimeApi.loadCachedCatalogGenres(this)
        bgPool.execute {
            val fetched = AnimeApi.fetchCatalogGenres(this, forceRefresh = true)
            mainHandler.post {
                if (!isFinishing && !isDestroyed && fetched.isNotEmpty()) {
                    catalogGenres = fetched
                }
            }
        }

        // --- DETAIL VIEW ---
        detailView = buildDetailView()
        detailView.visibility = View.GONE

        // --- PROFILE SCREEN ---
        profileScreen = ProfileScreen(
            activity = this,
            pool = bgPool,
            getSession = { session },
            setSession = { s ->
                session = s
                FirebaseClient.saveSession(this, s)
            },
            getProfile = { userProfile },
            onProfileChanged = { pr ->
                val wasPrem = userProfile.isActive()
                userProfile = pr
                ProfileStore.save(this, pr)
                if (pr.isActive()) {
                    cancelPendingEpisodeAd()
                    notifyWebViewAdComplete()
                }
                updateCloudHeader()
                refreshWatchedUi()
                if (wasPrem != pr.isActive() && currentDetail != null) {
                    pushSourcesToWebView()
                }
            },
            onClose = {
                syncBackDispatcherState()
            },
            onAccount = {
                profileScreen.close()
                showAuthDialog()
            },
            onLogout = {
                performLogout()
            },
            onDeleteAccount = {
                val s = session
                if (s != null) {
                    confirmDeleteAccount(s)
                }
            },
            pickAvatar = {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                }
                startActivityForResult(intent, REQ_PICK_AVATAR)
            },
            getAdmin2FAToken = { admin2faToken },
            clearAdmin2FAToken = { admin2faToken = null },
            requestAdmin2FA = { onVerified, onCancelled ->
                val s = session
                if (s == null) {
                    onCancelled()
                } else {
                    showAdmin2FADialog(
                        uid = s.userId,
                        email = s.email,
                        action = "admin_grant",
                        isLoginGate = false,
                        onVerified = onVerified,
                        onCancelled = onCancelled
                    )
                }
            },
            onProfileSyncFinished = { pr, loadedOk ->
                if (!loadedOk && session != null) {
                    profileLoadedFromCloud = false
                    Log.w(
                        "LainyPremium",
                        "profile sync FAILED -> keeping profileLoadedFromCloud=false (Yandex Mobile Ads NOT initialized, retrying in 15s)"
                    )
                    mainHandler.postDelayed({
                        if (!isFinishing && !isDestroyed && session != null && !profileLoadedFromCloud) {
                            profileScreen.refresh(manual = false)
                        }
                    }, 15_000L)
                } else {
                    profileLoadedFromCloud = true
                    val effectivePremium = isUserPremium(
                        isPremium = pr.isPremium,
                        permanent = pr.permanent,
                        tier = pr.tier,
                        expiresAtRaw = pr.expiresAt
                    )
                    Log.i(
                        "LainyPremium",
                        "profile applied: profileLoadedFromCloud=true is_premium=${pr.isPremium} tier=${pr.tier} permanent=${pr.permanent} expires_at_ms=${pr.expiresAtMs()} effectivePremium=$effectivePremium adsAllowed=${!effectivePremium}"
                    )
                    if (effectivePremium) {
                        cancelPendingEpisodeAd()
                        notifyWebViewAdComplete()
                    } else {
                        App.initMobileAdsSafely(this)
                    }
                    if (session != null) {
                        val cloudLang = pr.language.trim().lowercase()
                        if ((cloudLang == "ru" || cloudLang == "en") && cloudLang != I18n.lang()) {
                            I18n.setLang(this, cloudLang)
                            recreate()
                            return@ProfileScreen
                        }
                        pushPublicStatusAsync(FirebaseClient.CurrentWatchingUpdate.Keep)
                    }
                }
                if (currentDetail != null) {
                    pushSourcesToWebView()
                }
                if (activeTab == HomeTab.DailyAnime && ::dailyView.isInitialized && dailyView.visibility == View.VISIBLE) {
                    renderDailyAnimeView()
                }
            },
            onSnowChanged = { enabled ->
                if (::snowOverlayView.isInitialized) {
                    snowOverlayView.snowEnabled = enabled
                    snowOverlayView.registerSnowToggleTap()
                }
                updateSnowToggleBtnUi()
            },
            onLanguageChanged = {
                recreate()
            },
            onDownloadsTestersChanged = { nextCfg ->
                downloadsTesters = nextCfg
                updateCloudHeader()
                refreshWatchedUi()
            },
            getDownloadsTesters = { downloadsTesters },
            isDownloadsAllowedForUser = { isDownloadsAllowed() },
            onManualCheckUpdates = { checkGithubUpdates(manual = true) },
            onRequestCleanupWatched = { confirmCleanupWatchedDownloads() }
        )

        // --- FRIENDS SCREEN ---
        friendsScreen = FriendsScreen(
            activity = this,
            pool = bgPool,
            getSession = { session },
            setSession = { s ->
                session = s
                FirebaseClient.saveSession(this, s)
            },
            getProfile = { userProfile },
            getMyWatched = { watched.toList() },
            onOpenAnime = { rel, epOpt ->
                friendsScreen.close()
                openDetail(rel)
                if (epOpt != null && epOpt > 0) {
                    pendingResumeEpisode = epOpt
                    pendingResumeSec = 0
                    pushSourcesToWebView()
                }
            },
            onAddPlanned = { item -> addFriendAnimeToPlanned(item) },
            onPendingCountChanged = { cnt ->
                pendingFriendRequests = cnt
                updateCloudHeader()
            },
            onClose = {
                syncBackDispatcherState()
            }
        )

        offlinePlayerController = OfflinePlayerController(
            activity = this,
            downloadManager = downloadManager,
            onRequestPip = { enterPipMode() },
            onRequestFullscreen = { fs -> applyFullscreenSystemUi(fs) },
            onProgressUpdated = { anime, ep, posSec, durSec, completed ->
                handleOfflineProgressUpdated(anime, ep, posSec, durSec, completed)
            },
            onClosed = {
                if (::snowOverlayView.isInitialized) {
                    snowOverlayView.visibility = View.VISIBLE
                }
                homeView.visibility = View.VISIBLE
                activeTab = if (isDownloadsAllowed()) HomeTab.Downloads else HomeTab.All
                refreshWatchedUi()
                syncBackDispatcherState()
            }
        )

        rootContainer.addView(homeView)
        rootContainer.addView(detailView)
        rootContainer.addView(
            offlinePlayerController.rootView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        rootContainer.addView(profileScreen.root)
        rootContainer.addView(
            friendsScreen.root,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        snowOverlayView = SnowOverlayView(this).apply {
            snowEnabled = I18n.isSnowEnabled()
        }
        rootContainer.addView(
            snowOverlayView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        I18n.applyToViewTree(rootContainer)
        setContentView(rootContainer)
    }

    private fun updateSnowToggleBtnUi() {
        if (!::snowToggleBtn.isInitialized) return
        val on = I18n.isSnowEnabled()
        snowToggleBtn.setTextColor(Color.parseColor(if (on) "#7DD3FC" else "#64748B"))
        snowToggleBtn.background = roundedBg(
            Color.parseColor(if (on) "#122438" else "#141826"),
            999,
            Color.parseColor(if (on) "#38BDF8" else "#303A52")
        )
    }

    private fun openProfileOrAuth() {
        if (session != null) {
            profileScreen.show()
            syncBackDispatcherState()
        } else {
            showAuthDialog()
        }
    }

    private fun openFriendsOrAuth() {
        if (session != null) {
            friendsScreen.show()
            syncBackDispatcherState()
        } else {
            showAuthDialog()
        }
    }

    private fun showImportExportMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, 1, 0, I18n.t("🌸 Импорт со Shikimori"))
        menu.menu.add(0, 6, 1, I18n.t("🌸 Экспорт для Shikimori (.json)"))
        menu.menu.add(0, 2, 2, I18n.t("💾 Полный бэкап (.json)"))
        menu.menu.add(0, 3, 3, I18n.t("📂 Восстановить из .json"))
        menu.menu.add(0, 4, 4, I18n.t("Сохранить в .txt"))
        menu.menu.add(0, 5, 5, I18n.t("Загрузить из .txt"))
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> showShikimoriImportDialog()
                6 -> {
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/json"
                        putExtra(Intent.EXTRA_TITLE, "shikimori_anime_list_${Storage.todayYmdUtc()}.json")
                    }
                    startActivityForResult(intent, REQ_EXPORT_SHIKIMORI_JSON)
                }
                2 -> {
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/json"
                        putExtra(Intent.EXTRA_TITLE, "lainy_anime_backup_${Storage.todayYmdUtc()}.json")
                    }
                    startActivityForResult(intent, REQ_EXPORT_JSON)
                }
                3 -> {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain", "application/octet-stream"))
                    }
                    startActivityForResult(intent, REQ_IMPORT_JSON)
                }
                4 -> {
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TITLE, "anime_list.txt")
                    }
                    startActivityForResult(intent, REQ_EXPORT_TXT)
                }
                5 -> {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "text/plain"
                    }
                    startActivityForResult(intent, REQ_IMPORT_TXT)
                }
            }
            true
        }
        menu.show()
    }

    private fun addFriendAnimeToPlanned(item: FriendWatchingItem) {
        val key = Storage.normalizeTitleKey(item.title)
        if (watched.any {
                (item.shikimoriId > 0L && it.shikimoriId == item.shikimoriId) ||
                    Storage.normalizeTitleKey(it.title) == key
            }
        ) {
            showToast("«${item.title}» уже есть в вашем списке")
            return
        }
        val src = if (item.source.equals("Shikimori", ignoreCase = true)) AnimeSource.Shikimori else AnimeSource.AniLiberty
        watched.add(
            WatchedEntry(
                id = item.animeId,
                source = src,
                title = item.title,
                episodesTotal = item.episodesTotal.takeIf { it > 0 },
                totalEpisodes = item.episodesTotal,
                posterUrl = item.posterUrl.ifBlank { null },
                thumbUrl = item.posterUrl.ifBlank { null },
                shikimoriId = item.shikimoriId.takeIf { it > 0L },
                status = STATUS_PLANNED,
                updatedAt = nowUnix()
            )
        )
        persistAndSync()
        refreshWatchedUi()
        showToast("Добавлено в «В планах»: ${item.title}")
    }

    private fun buildCurrentWatchingForDetail(
        release: AnimeRelease,
        episode: Int
    ): CurrentWatchingInfo {
        val nowTs = nowUnix()
        val epHint = if (currentDetail == release) alEpisodes.size else 0
        val idx = findWatchedIndex(release)
        return if (idx >= 0) {
            val entry = watched[idx]
            val total = maxOf(entry.effectiveTotalEpisodes(), epHint)
            val resolvedShId = entry.shikimoriId?.takeIf { it > 0L }
                ?: release.effectiveShikimoriId()?.takeIf { it > 0L }
                ?: 0L
            val resolvedAnimeId = entry.id.takeIf { it > 0L } ?: release.id.takeIf { it > 0L } ?: resolvedShId
            CurrentWatchingInfo(
                title = entry.title,
                episode = maxOf(episode, entry.currentEpisode, 1),
                episodesTotal = total,
                posterUrl = entry.posterUrl ?: entry.thumbUrl ?: release.posterUrl ?: release.thumbUrl ?: "",
                updatedAt = nowTs,
                shikimoriId = resolvedShId,
                animeId = resolvedAnimeId,
                source = entry.source.jsonValue
            )
        } else {
            val total = maxOf(release.episodesTotal ?: 0, epHint)
            val shId = release.effectiveShikimoriId() ?: 0L
            CurrentWatchingInfo(
                title = release.displayTitle(),
                episode = maxOf(episode, 1),
                episodesTotal = total,
                posterUrl = release.posterUrl ?: release.thumbUrl ?: "",
                updatedAt = nowTs,
                shikimoriId = shId,
                animeId = release.id.takeIf { it > 0L } ?: shId,
                source = release.source.jsonValue
            )
        }
    }

    private fun markCurrentWatchingActive(
        episode: Int = lastPlayerEp,
        reason: String = "play",
        targetRelease: AnimeRelease? = currentDetail
    ) {
        // Temporarily disabled: "what friend is watching now" feature is hidden.
        return
    }

    @Suppress("unused")
    private fun markCurrentWatchingActiveDisabled(
        episode: Int = lastPlayerEp,
        reason: String = "play",
        targetRelease: AnimeRelease? = currentDetail
    ) {
        val release = targetRelease ?: currentDetail ?: return
        if (userProfile.hideWatchingStatus) return
        if (!::detailView.isInitialized || detailView.visibility != View.VISIBLE) return
        val ep = maxOf(episode, lastPlayerEp, pendingResumeEpisode ?: 0, 1)
        val key = "${release.effectiveShikimoriId() ?: release.id}:${Storage.normalizeTitleKey(release.displayTitle())}:$ep"
        if (currentWatchingIsSet && lastPushedCurrentWatchingKey == key) return
        val cw = buildCurrentWatchingForDetail(release, ep)
        currentWatchingIsSet = true
        lastPushedCurrentWatchingKey = key
        pendingCurrentWatchingUpdate = FirebaseClient.CurrentWatchingUpdate.Keep
        Log.i("LainySync", "[LainySync] current_watching set reason=$reason title=\"${cw.title}\" ep=${cw.episode}")
        pushPublicStatusAsync(FirebaseClient.CurrentWatchingUpdate.Set(cw))
    }

    private fun clearCurrentWatchingNow(reason: String) {
        currentWatchingIsSet = false
        lastPushedCurrentWatchingKey = null
        pendingCurrentWatchingUpdate = FirebaseClient.CurrentWatchingUpdate.Keep
        Log.i("LainySync", "[LainySync] current_watching clear reason=$reason")
        pushPublicStatusAsync(FirebaseClient.CurrentWatchingUpdate.Clear)
    }

    private fun pushPublicStatusAsync(currentWatching: FirebaseClient.CurrentWatchingUpdate) {
        val s = session ?: return
        val pr = userProfile
        val includeIsPrem = profileLoadedFromCloud
        // Stealth mode: do not set public current_watching on player start
        if (pr.hideWatchingStatus && currentWatching is FirebaseClient.CurrentWatchingUpdate.Set) return
        val snap = watched.toList()
        val effectiveCurrent = if (pr.hideWatchingStatus) {
            FirebaseClient.CurrentWatchingUpdate.Clear
        } else {
            currentWatching
        }
        bgPool.execute {
            val res = FirebaseClient.pushPublicStatus(s, pr, snap, effectiveCurrent, includeIsPremium = includeIsPrem)
            if (res is ApiResult.Ok) {
                mainHandler.post {
                    session = res.value
                    FirebaseClient.saveSession(this, res.value)
                }
            }
        }
    }

    private fun buildDetailView(): ScrollView {
        val scroll = object : ScrollView(this) {
            override fun requestChildRectangleOnScreen(
                child: View,
                rectangle: android.graphics.Rect,
                immediate: Boolean
            ): Boolean {
                if (::playerContainer.isInitialized && (child === playerContainer || child === detailWebView || child.parent === playerContainer)) {
                    return false
                }
                if (::detailWebView.isInitialized && isDescendantOf(detailWebView, child)) {
                    return false
                }
                return super.requestChildRectangleOnScreen(child, rectangle, immediate)
            }

            private fun isDescendantOf(target: View, ancestor: View): Boolean {
                var p: android.view.ViewParent? = target.parent
                while (p is View) {
                    if (p === ancestor) return true
                    p = (p as View).parent
                }
                return false
            }
        }.apply {
            setBackgroundColor(Color.parseColor("#0B0F19"))
            isFillViewport = true
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(24))
        }
        detailContainer = container

        val topDetailRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val backBtn = makeChipButton("← Назад", "#161E33", "#D7E0F0") {
            closeDetail()
        }
        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 0, 1f)
        }
        detailMarkEpsBtn = makeChipButton("✓ Серии", "#122C24", "#BEF5D7") {
            showMarkEpisodesDialog()
        }.apply {
            background = roundedBg(Color.parseColor("#122C24"), 7, Color.parseColor("#34BE82"))
        }
        detailTrailerBtn = makeChipButton("🎬 Трейлер", "#2A143A", "#FFC8F5") {
            openCurrentTrailer()
        }.apply {
            visibility = View.GONE
        }
        detailRefreshBtn = makeChipButton("↻ Обновить", "#12243A", "#38BDF8") {
            forceRefreshCurrentDetail()
        }
        topDetailRow.addView(backBtn)
        topDetailRow.addView(spacer)
        topDetailRow.addView(detailMarkEpsBtn, marginEndParams(dp(6)))
        topDetailRow.addView(detailTrailerBtn, marginEndParams(dp(6)))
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
            hint = I18n.t("Личная заметка к тайтлу...")
            setHintTextColor(Color.parseColor("#78808E"))
            setTextColor(Color.parseColor("#F0F4FA"))
            highlightColor = Color.parseColor("#4D00E5FF")
            textSize = 13.5f
            isSingleLine = true
            isEnabled = true
            isFocusable = true
            isFocusableInTouchMode = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = roundedBg(Color.parseColor("#181C28"), 8, Color.parseColor("#323B54"))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        detailNoteInput.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                flushPendingDetailNote()
            }
        }
        detailNoteInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (suppressNoteWatcher) return
                val text = s?.toString() ?: ""
                noteSaveRunnable?.let { mainHandler.removeCallbacks(it) }
                val r = Runnable {
                    noteSaveRunnable = null
                    saveDetailNote(text)
                }
                noteSaveRunnable = r
                mainHandler.postDelayed(r, 1200L)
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

        // Franchise Chronology & Related strip
        relatedSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        relatedSection.addView(TextView(this).apply {
            text = I18n.t("🔗 Хронология и связанные релизы")
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#00E5FF"))
            setPadding(0, 0, 0, dp(6))
        })
        relatedStatusTv = TextView(this).apply {
            text = I18n.t("Загрузка хронологии...")
            textSize = 12f
            setTextColor(Color.parseColor("#9BA8BE"))
            visibility = View.GONE
        }
        relatedSection.addView(relatedStatusTv)
        val relatedScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        relatedContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        relatedScroll.addView(relatedContainer)
        relatedSection.addView(relatedScroll)
        container.addView(relatedSection)

        // --- PUBLIC COMMENTS SCOPED STRICTLY TO THIS SEASON/RELEASE ---
        commentsSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = roundedBg(Color.parseColor("#0F1524"), 14, Color.parseColor("#263252"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val commentsHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        commentsTitleTv = TextView(this).apply {
            text = I18n.t("💬 Комментарии к этому сезону (0)")
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#22D3EE"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val commentsRefreshBtn = TextView(this).apply {
            text = "↻"
            textSize = 14f
            setTextColor(Color.parseColor("#22D3EE"))
            background = roundedBg(Color.parseColor("#141A2B"), 999, Color.parseColor("#22D3EE"))
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener {
                val key = currentCommentsReleaseKey
                if (key != null) startCommentsFetch(currentDetailToken, key)
            }
        }
        commentsHeaderRow.addView(commentsTitleTv)
        commentsHeaderRow.addView(commentsRefreshBtn)
        commentsSection.addView(commentsHeaderRow)

        commentsInputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        commentsInputEt = EditText(this).apply {
            hint = I18n.t("Поделитесь мнением об этом сезоне...")
            setHintTextColor(Color.parseColor("#7886A0"))
            setTextColor(Color.parseColor("#F0F6FF"))
            textSize = 13.5f
            maxLines = 3
            background = roundedBg(Color.parseColor("#141A2B"), 12, Color.parseColor("#263252"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val commentsSendBtn = TextView(this).apply {
            text = I18n.t("Отправить")
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0B0E17"))
            background = roundedBg(Color.parseColor("#22D3EE"), 999)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { postCurrentReleaseComment() }
        }
        commentsInputRow.addView(commentsInputEt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        commentsInputRow.addView(
            commentsSendBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            }
        )
        commentsSection.addView(commentsInputRow)

        commentsGuestTv = TextView(this).apply {
            text = I18n.t("Войдите в аккаунт, чтобы оставить комментарий.")
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(6), 0, 0)
            visibility = View.GONE
        }
        commentsSection.addView(commentsGuestTv)

        commentsStatusTv = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(6), 0, 0)
            visibility = View.GONE
        }
        commentsSection.addView(commentsStatusTv)

        commentsListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        commentsSection.addView(commentsListContainer)
        container.addView(commentsSection)

        // --- UNIFIED ONLINE PLAYER SECTION ---
        val playerHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(18) }
        }
        val playerTitle = TextView(this).apply {
            text = I18n.t("▶ Онлайн-плеер")
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F0F4FA"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        playerDownloadBtn = makeChipButton(I18n.tr("⬇ Скачать", "⬇ Download"), "#142C3A", "#00E5FF") {
            showDownloadDialog()
        }.apply {
            visibility = if (isDownloadsAllowed()) View.VISIBLE else View.GONE
        }
        playerPipBtn = makeChipButton("⧉ PiP", "#142C3A", "#00E5FF") {
            enterPipMode()
        }.apply {
            visibility = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) View.VISIBLE else View.GONE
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
        playerHeaderRow.addView(playerDownloadBtn, marginEndParams(dp(6)))
        playerHeaderRow.addView(playerPipBtn, marginEndParams(dp(6)))
        playerHeaderRow.addView(playerOpenBrowserBtn)
        container.addView(playerHeaderRow)

        fun calcAdaptivePlayerSize(maxAvailWidthPx: Int): Pair<Int, Int> {
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val topBarPx = dp(42)
        return if (isLandscape) {
            val maxLandscapeH = (resources.displayMetrics.heightPixels * 0.72f).toInt().coerceAtLeast(dp(200))
            val rawH = maxAvailWidthPx * 9 / 16 + topBarPx
            val finalH = rawH.coerceIn(dp(200), maxLandscapeH)
            val stageH = (finalH - topBarPx).coerceAtLeast(dp(140))
            val finalW = (stageH * 16 / 9).coerceAtMost(maxAvailWidthPx)
            finalW to finalH
        } else {
            val finalH = (maxAvailWidthPx * 9 / 16 + topBarPx).coerceAtLeast(dp(180))
            maxAvailWidthPx to finalH
        }
    }

    val maxPlayerWidthPx = (resources.displayMetrics.widthPixels - dp(28)).coerceAtLeast(dp(240))
    val (initW, initH) = calcAdaptivePlayerSize(maxPlayerWidthPx)
    defaultPlayerHeightPx = initH
    playerContainer = FrameLayout(this).apply {
        setPadding(0, 0, 0, 0)
        background = roundedBg(Color.parseColor("#080A0F"), 8, Color.parseColor("#2A3244"))
        layoutParams = LinearLayout.LayoutParams(initW, initH).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(8)
        }
    }
    playerContainer.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
        if (isInPipMode) return@addOnLayoutChangeListener
        val parentW = (v.parent as? View)?.let { it.width - it.paddingLeft - it.paddingRight }
            ?: (resources.displayMetrics.widthPixels - dp(28))
        if (parentW > 0) {
            val (targetW, targetH) = calcAdaptivePlayerSize(parentW)
            if (v.layoutParams.width != targetW || v.layoutParams.height != targetH) {
                defaultPlayerHeightPx = targetH
                v.post {
                    if (!isInPipMode && (v.layoutParams.width != targetW || v.layoutParams.height != targetH)) {
                        val lp = v.layoutParams as? LinearLayout.LayoutParams ?: return@post
                        lp.width = targetW
                        lp.height = targetH
                        lp.gravity = Gravity.CENTER_HORIZONTAL
                        v.layoutParams = lp
                    }
                }
            }
        }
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

    private fun resolveEffectiveAnimeId(release: AnimeRelease? = currentDetail): Long {
        val rel = release ?: return 0L
        rel.id.takeIf { it > 0L }?.let { return it }
        rel.effectiveShikimoriId()?.takeIf { it > 0L }?.let { return it }
        val idx = findWatchedIndex(rel)
        if (idx >= 0) {
            val w = watched[idx]
            w.id.takeIf { it > 0L }?.let { return it }
            w.shikimoriId?.takeIf { it > 0L }?.let { return it }
        }
        return 0L
    }

    private fun effectiveCurrentAnimeId(): Long = resolveEffectiveAnimeId(currentDetail)

    private inner class PlayerJsBridge {
        @JavascriptInterface
        fun onProgress(episode: Int, sec: Int, duration: Int, immediate: Boolean) {
            onProgressWithReason(episode, sec, duration, immediate, if (immediate) "flush" else "tick")
        }

        @JavascriptInterface
        fun toggleFullscreen() {
            mainHandler.post {
                setPlayerContainerFullscreen(!isPlayerContainerFullscreen)
            }
        }

        @JavascriptInterface
        fun notifyEpisodeSwitch() {
            episodeSwitchFsGuardUntilMs = android.os.SystemClock.elapsedRealtime() + 5000L
        }

        @JavascriptInterface
        fun openVoicePicker(itemsJson: String, selectedId: String) {
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                try {
                    val arr = JSONArray(itemsJson)
                    val ids = ArrayList<String>(arr.length())
                    val labels = ArrayList<String>(arr.length())
                    var selIdx = -1
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val id = obj.optString("id", "")
                        val label = obj.optString("label", "")
                        if (id.isEmpty() || id == "__loading_kodik__") continue
                        if (id == selectedId) {
                            selIdx = ids.size
                            labels.add("✓ $label")
                        } else {
                            labels.add(label)
                        }
                        ids.add(id)
                    }
                    if (ids.isEmpty()) {
                        showToast(I18n.tr("Озвучки не найдены", "No audio tracks found"))
                        return@post
                    }
                    val dlg = AlertDialog.Builder(this@MainActivity)
                        .setTitle(I18n.tr("Выберите озвучку", "Select audio"))
                        .setItems(labels.toTypedArray()) { _, which ->
                            val picked = ids[which]
                            val quoted = JSONObject.quote(picked)
                            detailWebView.evaluateJavascript(
                                "window.__lainyPickVoice && window.__lainyPickVoice($quoted);",
                                null
                            )
                        }
                        .setNegativeButton(I18n.tr("Отмена", "Cancel"), null)
                        .create()
                    styleAlertDialog(dlg)
                    dlg.show()
                    if (selIdx >= 0) {
                        dlg.listView?.setSelection(selIdx)
                    }
                } catch (e: Exception) {
                    Log.w("LainyPlayer", "openVoicePicker error=${e.message}")
                }
            }
        }

        @JavascriptInterface
        fun openEpisodePicker(itemsJson: String, selectedEp: Int) {
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                try {
                    val arr = JSONArray(itemsJson)
                    val values = ArrayList<Int>(arr.length())
                    val labels = ArrayList<String>(arr.length())
                    var selIdx = -1
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val ep = obj.optInt("value", -1)
                        val label = obj.optString("label", "")
                        if (ep <= 0) continue
                        if (ep == selectedEp) {
                            selIdx = values.size
                            labels.add("▶ $label")
                        } else {
                            labels.add(label)
                        }
                        values.add(ep)
                    }
                    if (values.isEmpty()) {
                        showToast(I18n.tr("Серии не найдены", "No episodes found"))
                        return@post
                    }
                    val dlg = AlertDialog.Builder(this@MainActivity)
                        .setTitle(I18n.tr("Выберите серию", "Select episode"))
                        .setItems(labels.toTypedArray()) { _, which ->
                            val picked = values[which]
                            detailWebView.evaluateJavascript(
                                "window.__lainyPickEpisode && window.__lainyPickEpisode($picked);",
                                null
                            )
                        }
                        .setNegativeButton(I18n.tr("Отмена", "Cancel"), null)
                        .create()
                    styleAlertDialog(dlg)
                    dlg.show()
                    if (selIdx >= 0) {
                        dlg.listView?.setSelection((selIdx - 2).coerceAtLeast(0))
                    }
                } catch (e: Exception) {
                    Log.w("LainyPlayer", "openEpisodePicker error=${e.message}")
                }
            }
        }

        @JavascriptInterface
        fun onProgressWithReason(episode: Int, sec: Int, duration: Int, immediate: Boolean, reason: String?) {
            val detailSnapshot = currentDetail
            val tokenSnapshot = currentDetailToken
            mainHandler.post {
                val targetRel = if (tokenSnapshot == currentDetailToken && currentDetail != null) {
                    currentDetail
                } else {
                    detailSnapshot
                }
                val animeId = resolveEffectiveAnimeId(targetRel)
                val safeSec = sec.coerceAtLeast(0)
                val safeDur = duration.coerceAtLeast(0)
                val safeReason = reason?.trim()?.takeIf { it.isNotEmpty() } ?: if (immediate) "flush" else "tick"
                if (episode <= 0 || safeSec <= 0) {
                    Log.d(
                        "LainyPlayer",
                        "skip zero/empty timecode anime_id=$animeId episode=$episode sec=$safeSec duration=$safeDur immediate=$immediate reason=$safeReason"
                    )
                    return@post
                }
                if (targetRel == null) {
                    Log.w(
                        "LainyPlayer",
                        "skip progress without active release anime_id=$animeId episode=$episode sec=$safeSec duration=$safeDur reason=$safeReason"
                    )
                    return@post
                }
                val pct = if (safeDur > 0) (safeSec * 100.0 / safeDur) else 0.0
                Log.i(
                    "LainyPlayer",
                    String.format(
                        Locale.US,
                        "event=timecode anime_id=%d episode=%d sec=%d (%s) duration=%d percent=%.1f%% immediate=%s reason=%s",
                        animeId, episode, safeSec, formatTimecode(safeSec), safeDur, pct, immediate, safeReason
                    )
                )
                if (tokenSnapshot == currentDetailToken) {
                    lastPlayerEp = episode
                    lastPlayerPosSec = safeSec
                    if (safeDur > 0) lastPlayerDurSec = safeDur
                }
                handlePlayerProgress(
                    episode = episode,
                    sec = safeSec,
                    durationSec = safeDur,
                    ended = false,
                    immediatePush = immediate,
                    reason = safeReason,
                    targetRelease = targetRel
                )
            }
        }

        @JavascriptInterface
        fun onEnded(episode: Int, sec: Int, duration: Int) {
            val detailSnapshot = currentDetail
            val tokenSnapshot = currentDetailToken
            mainHandler.post {
                val targetRel = if (tokenSnapshot == currentDetailToken && currentDetail != null) {
                    currentDetail
                } else {
                    detailSnapshot
                }
                val animeId = resolveEffectiveAnimeId(targetRel)
                val safeSec = sec.coerceAtLeast(0)
                val safeDur = duration.coerceAtLeast(0)
                val pct = if (safeDur > 0) (safeSec * 100.0 / safeDur) else 100.0
                Log.i(
                    "LainyPlayer",
                    String.format(
                        Locale.US,
                        "event=ended anime_id=%d episode=%d sec=%d (%s) duration=%d percent=%.1f%%",
                        animeId, episode, safeSec, formatTimecode(safeSec), safeDur, pct
                    )
                )
                if (tokenSnapshot == currentDetailToken) {
                    lastPlayerEp = episode
                    lastPlayerPosSec = 0
                    if (safeDur > 0) lastPlayerDurSec = safeDur
                }
                handlePlayerProgress(
                    episode = episode,
                    sec = safeSec,
                    durationSec = safeDur,
                    ended = true,
                    immediatePush = true,
                    reason = "ended",
                    targetRelease = targetRel
                )
            }
        }

        @JavascriptInterface
        fun onEpisodeWatched(episode: Int, sec: Int, duration: Int) {
            val detailSnapshot = currentDetail
            val tokenSnapshot = currentDetailToken
            mainHandler.post {
                if (episode <= 0) return@post
                val targetRel = if (tokenSnapshot == currentDetailToken && currentDetail != null) {
                    currentDetail
                } else {
                    detailSnapshot
                }
                val animeId = resolveEffectiveAnimeId(targetRel)
                val safeSec = sec.coerceAtLeast(0)
                val safeDur = duration.coerceAtLeast(0)
                val pct = if (safeDur > 0) (safeSec * 100.0 / safeDur) else 0.0
                Log.i(
                    "LainyPlayer",
                    String.format(
                        Locale.US,
                        "event=watched_95 anime_id=%d episode=%d sec=%d (%s) duration=%d percent=%.1f%%",
                        animeId, episode, safeSec, formatTimecode(safeSec), safeDur, pct
                    )
                )
                if (tokenSnapshot == currentDetailToken) {
                    lastPlayerEp = episode
                    if (safeSec > 0) lastPlayerPosSec = safeSec
                    if (safeDur > 0) lastPlayerDurSec = safeDur
                }
                handlePlayerProgress(
                    episode = episode,
                    sec = safeSec,
                    durationSec = safeDur,
                    ended = false,
                    immediatePush = true,
                    forceMarkWatched = true,
                    reason = "watched_95",
                    targetRelease = targetRel
                )
            }
        }

        @JavascriptInterface
        fun onOpSkip(episode: Int, fromSec: Int, toSec: Int, duration: Int, source: String?) {
            mainHandler.post {
                val animeId = effectiveCurrentAnimeId()
                val safeFrom = fromSec.coerceAtLeast(0)
                val safeTo = toSec.coerceAtLeast(0)
                val safeDur = duration.coerceAtLeast(0)
                val pct = if (safeDur > 0) (safeTo * 100.0 / safeDur) else 0.0
                Log.i(
                    "LainyPlayer",
                    String.format(
                        Locale.US,
                        "event=op_skip source=%s anime_id=%d episode=%d from_sec=%d (%s) to_sec=%d (%s) duration=%d percent=%.1f%%",
                        source ?: "unknown", animeId, episode, safeFrom, formatTimecode(safeFrom), safeTo, formatTimecode(safeTo), safeDur, pct
                    )
                )
            }
        }

        @JavascriptInterface
        fun onAutoNext(fromEpisode: Int, toEpisode: Int, sec: Int, duration: Int, source: String?) {
            mainHandler.post {
                val animeId = effectiveCurrentAnimeId()
                val safeSec = sec.coerceAtLeast(0)
                val safeDur = duration.coerceAtLeast(0)
                val pct = if (safeDur > 0) (safeSec * 100.0 / safeDur) else 0.0
                Log.i(
                    "LainyPlayer",
                    String.format(
                        Locale.US,
                        "event=auto_next source=%s anime_id=%d episode=%d->%d sec=%d (%s) duration=%d percent=%.1f%%",
                        source ?: "unknown", animeId, fromEpisode, toEpisode, safeSec, formatTimecode(safeSec), safeDur, pct
                    )
                )
            }
        }

        @JavascriptInterface
        fun onEpisodeChange(
            episode: Int,
            voice: String?,
            source: String?,
            translationId: String?,
            reason: String?
        ) {
            val detailSnapshot = currentDetail
            val tokenSnapshot = currentDetailToken
            val normReason = reason?.trim()?.takeIf { it.isNotEmpty() } ?: "manual"
            mainHandler.post {
                val targetRel = if (tokenSnapshot == currentDetailToken && currentDetail != null) {
                    currentDetail
                } else {
                    detailSnapshot
                }
                if (!source.isNullOrBlank() || !voice.isNullOrBlank()) {
                    savePlayerSourcePreference(
                        playerSource = source,
                        dub = voice,
                        translationId = translationId,
                        saveDub = !voice.isNullOrBlank(),
                        targetRelease = targetRel,
                        reason = normReason,
                        allowClearDub = false
                    )
                }
                if (episode > 0) {
                    if (tokenSnapshot == currentDetailToken) {
                        lastPlayerEp = episode
                        lastPlayerPosSec = 0
                        lastPlayerDurSec = 0
                    }
                    // Never overwrite an already saved non-zero timecode with 0 when switching episode;
                    // the new episode's timecode will be recorded as soon as non-zero playback begins.
                    handlePlayerProgress(
                        episode = episode,
                        sec = 0,
                        durationSec = 0,
                        ended = false,
                        immediatePush = true,
                        reason = "episode_change",
                        targetRelease = targetRel
                    )
                }
            }
        }

        @JavascriptInterface
        fun onKodikDubs(itemsJson: String?) {
            if (itemsJson.isNullOrBlank()) return
            try {
                val arr = JSONArray(itemsJson)
                val parsed = ArrayList<KodikTranslation>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val title = o.optString("title", "").trim()
                    val embed = o.optString("embedUrl", "").trim()
                    if (title.isEmpty() || embed.isEmpty() || Storage.isGenericKodikDubLabel(title)) continue
                    val rawEp = o.optInt("episodesCount", 0)
                    parsed.add(
                        KodikTranslation(
                            title = title,
                            embedUrl = embed,
                            translationId = o.optString("id", "").trim().ifEmpty { null },
                            episodesCount = if (rawEp > 0) rawEp else (currentDetail?.episodesTotal ?: 0),
                            isSubtitles = o.optBoolean("isSubtitles", false),
                            isMovie = o.optBoolean("isMovie", false),
                            isFallbackFindPlayer = false
                        )
                    )
                }
                if (parsed.isNotEmpty()) {
                    mainHandler.post {
                        liveKodikTranslations = parsed
                        onLiveKodikDubsUpdated?.invoke()
                    }
                }
            } catch (_: Throwable) {}
        }

        @JavascriptInterface
        fun onVoiceChange(
            episode: Int,
            sec: Int,
            voice: String?,
            browserUrl: String?,
            saveDub: Boolean,
            source: String?,
            translationId: String?,
            reason: String?
        ) {
            val detailSnapshot = currentDetail
            val tokenSnapshot = currentDetailToken
            val normReason = reason?.trim()?.takeIf { it.isNotEmpty() } ?: "manual"
            mainHandler.post {
                if (!browserUrl.isNullOrBlank()) {
                    currentBrowserUrl = browserUrl
                    updateBrowserButtonVisibility()
                }
                val targetRel = if (tokenSnapshot == currentDetailToken && currentDetail != null) {
                    currentDetail
                } else {
                    detailSnapshot
                }
                savePlayerSourcePreference(
                    playerSource = source,
                    dub = voice,
                    translationId = translationId,
                    saveDub = saveDub,
                    targetRelease = targetRel,
                    reason = normReason,
                    allowClearDub = normReason == "manual"
                )
                val safeSec = sec.coerceAtLeast(0)
                if (episode > 0 && safeSec > 0) {
                    if (tokenSnapshot == currentDetailToken) {
                        lastPlayerEp = episode
                        lastPlayerPosSec = safeSec
                    }
                    handlePlayerProgress(
                        episode = episode,
                        sec = safeSec,
                        durationSec = lastPlayerDurSec,
                        ended = false,
                        immediatePush = true,
                        reason = "voice_change",
                        targetRelease = targetRel
                    )
                }
            }
        }

        @JavascriptInterface
        fun onPlaybackState(playing: Boolean) {
            mainHandler.post {
                isPlayerPlaying = playing
                if (playing) {
                    markCurrentWatchingActive(episode = lastPlayerEp, reason = "playback_state")
                }
            }
        }

        @JavascriptInterface
        fun openExternalUrl(url: String?) {
            val u = url?.trim()?.takeIf { it.isNotEmpty() } ?: return
            mainHandler.post {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)))
                } catch (_: Exception) {
                    showToast("Не удалось открыть браузер")
                }
            }
        }

        @JavascriptInterface
        fun onBrowserUrl(url: String?) {
            mainHandler.post {
                if (!url.isNullOrBlank()) {
                    currentBrowserUrl = url
                    updateBrowserButtonVisibility()
                }
            }
        }

        @JavascriptInterface
        fun openProfile() {
            mainHandler.post {
                openProfileOrAuth()
            }
        }

        @JavascriptInterface
        fun requestEpisodeAd(episode: Int) {
            mainHandler.post {
                startYandexEpisodeAd(episode)
            }
        }
    }

    private fun cancelPendingEpisodeAd() {
        adRequestToken++
        adLoadTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        adLoadTimeoutRunnable = null
        try {
            rewardedAdLoader?.setAdLoadListener(null)
        } catch (_: Throwable) {
        }
        try {
            activeRewardedAd?.setAdEventListener(null)
        } catch (_: Throwable) {
        }
        activeRewardedAd = null
    }

    private fun notifyWebViewAdComplete() {
        if (::detailWebView.isInitialized) {
            detailWebView.evaluateJavascript("window.__lainyAdComplete && window.__lainyAdComplete();", null)
        }
    }

    private fun notifyWebViewAdFallback(seconds: Int = 5) {
        if (::detailWebView.isInitialized) {
            detailWebView.evaluateJavascript(
                "window.__lainyAdFallbackTimer && window.__lainyAdFallbackTimer($seconds);",
                null
            )
        }
    }

    private fun startYandexEpisodeAd(@Suppress("UNUSED_PARAMETER") episode: Int) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread { startYandexEpisodeAd(episode) }
            return
        }
        val effectivePremium = isUserPremium(
            isPremium = userProfile.isPremium,
            permanent = userProfile.permanent,
            tier = userProfile.tier,
            expiresAtRaw = userProfile.expiresAt
        )
        if (!profileLoadedFromCloud || effectivePremium) {
            Log.i(
                "LainyPremium",
                "startYandexEpisodeAd BLOCKED ep=$episode profileLoadedFromCloud=$profileLoadedFromCloud effectivePremium=$effectivePremium"
            )
            notifyWebViewAdComplete()
            return
        }
        cancelPendingEpisodeAd()
        val token = adRequestToken

        val timeoutTask = Runnable {
            if (token != adRequestToken) return@Runnable
            adLoadTimeoutRunnable = null
            try {
                rewardedAdLoader?.setAdLoadListener(null)
            } catch (_: Throwable) {
            }
            notifyWebViewAdFallback(5)
        }
        adLoadTimeoutRunnable = timeoutTask
        mainHandler.postDelayed(timeoutTask, 5000L)

        fun attemptLoad(adUnitId: String, isRetry: Boolean) {
            runOnUiThread {
                if (token != adRequestToken) return@runOnUiThread
                try {
                    App.initMobileAdsSafely(this@MainActivity)
                    val loader = rewardedAdLoader ?: RewardedAdLoader(this@MainActivity).also { rewardedAdLoader = it }
                    loader.setAdLoadListener(object : RewardedAdLoadListener {
                        override fun onAdLoaded(rewarded: RewardedAd) {
                            runOnUiThread {
                                if (token != adRequestToken) return@runOnUiThread
                                adLoadTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                                adLoadTimeoutRunnable = null
                                activeRewardedAd = rewarded
                                try {
                                    rewarded.setAdEventListener(object : RewardedAdEventListener {
                                        override fun onAdShown() {}
                                        override fun onAdFailedToShow(adError: AdError) {
                                            runOnUiThread {
                                                if (token != adRequestToken) return@runOnUiThread
                                                activeRewardedAd = null
                                                notifyWebViewAdFallback(5)
                                            }
                                        }
                                        override fun onAdDismissed() {
                                            runOnUiThread {
                                                if (token != adRequestToken) return@runOnUiThread
                                                activeRewardedAd = null
                                                notifyWebViewAdComplete()
                                            }
                                        }
                                        override fun onAdClicked() {}
                                        override fun onAdImpression(impressionData: ImpressionData?) {}
                                        override fun onRewarded(reward: Reward) {}
                                    })
                                    if (!isFinishing && !isDestroyed) {
                                        rewarded.show(this@MainActivity)
                                    } else {
                                        notifyWebViewAdComplete()
                                    }
                                } catch (t: Throwable) {
                                    android.util.Log.e("LainyAds", "Failed to show rewarded ad", t)
                                    activeRewardedAd = null
                                    notifyWebViewAdFallback(5)
                                }
                            }
                        }

                        override fun onAdFailedToLoad(error: AdRequestError) {
                            runOnUiThread {
                                if (token != adRequestToken) return@runOnUiThread
                                if (!isRetry) {
                                    attemptLoad(YANDEX_DEMO_AD_UNIT_ID, isRetry = true)
                                } else {
                                    adLoadTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                                    adLoadTimeoutRunnable = null
                                    notifyWebViewAdFallback(5)
                                }
                            }
                        }
                    })
                    loader.loadAd(AdRequestConfiguration.Builder(adUnitId).build())
                } catch (t: Throwable) {
                    android.util.Log.e("LainyAds", "Failed to load rewarded ad ($adUnitId)", t)
                    if (!isRetry) {
                        attemptLoad(YANDEX_DEMO_AD_UNIT_ID, isRetry = true)
                    } else {
                        adLoadTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                        adLoadTimeoutRunnable = null
                        notifyWebViewAdFallback(5)
                    }
                }
            }
        }

        attemptLoad(YANDEX_REWARDED_AD_UNIT_ID, isRetry = false)
    }

    private fun injectPlayerFitViewportAndCss(view: WebView?) {
        view ?: return
        val js = """
            (function() {
              var meta = document.querySelector('meta[name="viewport"]');
              if (!meta) {
                meta = document.createElement('meta');
                meta.name = 'viewport';
                if (document.head) document.head.appendChild(meta);
              }
              if (meta) {
                meta.content = 'width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no';
              }
              var isShell = !!(document.getElementById('topBar') && document.getElementById('stage'));
              var cssText = isShell
                ? 'html, body, .shell { margin: 0 !important; padding: 0 !important; width: 100% !important; height: 100% !important; max-width: 100% !important; overflow: hidden !important; background: #080A0F !important; } #stage { position: relative !important; flex: 1 1 auto !important; min-width: 0 !important; min-height: 0 !important; width: 100% !important; overflow: hidden !important; } #hlsVideo { position: absolute !important; inset: 0 !important; width: 100% !important; height: 100% !important; max-width: none !important; max-height: none !important; border: 0 !important; }'
                : 'html, body { margin: 0 !important; padding: 0 !important; width: 100% !important; height: 100% !important; overflow: hidden !important; background: #000 !important; } body > div, iframe, video, #player, .player, [id*="kodik"], [class*="kodik"] { width: 100% !important; height: 100% !important; max-width: none !important; max-height: none !important; border: 0 !important; }';
              var style = document.getElementById('lainy-fit-style');
              if (!style && document.head) {
                style = document.createElement('style');
                style.id = 'lainy-fit-style';
                document.head.appendChild(style);
              }
              if (style && style.textContent !== cssText) {
                style.textContent = cssText;
              }
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    private fun injectKodikSubframeBridge(rawBytes: ByteArray, charsetName: String): ByteArray {
        return try {
            val cs = try {
                java.nio.charset.Charset.forName(charsetName)
            } catch (_: Throwable) {
                Charsets.UTF_8
            }
            val html = String(rawBytes, cs)
            if (html.contains("data-lainy-kodik-bridge")) return rawBytes
            val script = """
<script data-lainy-kodik-bridge="1">(function(){
  if (window.__lainyKodikBridgeInstalled) return;
  window.__lainyKodikBridgeInstalled = true;
  var lastKodikStateSig = '';
  var kodikStateTimer = null;
  var pendingUserChangeFlag = false;
  function isKodikLikeFrame() {
    try {
      var h = (window.location && window.location.hostname || '').toLowerCase();
      if (h.indexOf('kodik') !== -1 || h.indexOf('aniqit') !== -1) return true;
      return !!document.querySelector('.serial-translations-box select, .movie-translations-box select, .translations-box select');
    } catch (_) { return false; }
  }
  function reportKodikFrameState(force, fromUserChange) {
    if (!isKodikLikeFrame()) return;
    try {
      var href = String(window.location.href || '');
      var baseUrl = href.split('?')[0].split('#')[0];
      var origin = window.location.origin || 'https://kodikplayer.com';
      var sel = document.querySelector('.serial-translations-box select, .movie-translations-box select, .translations-box select');
      var trId = '', trTitle = '', trEmbedUrl = '', list = [];
      if (sel && sel.options && sel.options.length > 0) {
        var idx = sel.selectedIndex >= 0 ? sel.selectedIndex : 0;
        var activeOpt = sel.options[idx] || sel.querySelector('option[selected]');
        for (var i = 0; i < sel.options.length && i < 60; i++) {
          var opt = sel.options[i];
          var oid = String(opt.value || opt.getAttribute('data-translation-id') || '').trim();
          var mid = String(opt.getAttribute('data-media-id') || opt.getAttribute('data-id') || '').trim();
          var mhash = String(opt.getAttribute('data-media-hash') || opt.getAttribute('data-hash') || '').trim();
          var mtype = String(opt.getAttribute('data-media-type') || (sel.closest('.movie-translations-box') ? 'video' : 'serial')).trim();
          var ttype = String(opt.getAttribute('data-translation-type') || '').toLowerCase();
          var isSub = ttype.indexOf('sub') !== -1;
          var otitle = String(opt.getAttribute('data-title') || opt.textContent || '').replace(/\s+/g, ' ').trim();
          if (isSub && otitle && otitle.toLowerCase().indexOf('субтит') === -1) otitle += ' (Субтитры)';
          var oembed = (mid && mhash) ? (origin.replace(/\/+$/, '') + '/' + mtype + '/' + mid + '/' + mhash + '/720p') : '';
          var rawText = String(opt.textContent || '').replace(/\s+/g, ' ');
          var epMatch = rawText.match(/\b(\d{1,4})\s*(?:эп|сер|ep)/i);
          var epCnt = epMatch ? parseInt(epMatch[1], 10) : 0;
          list.push({ id: oid, title: otitle, embedUrl: oembed, episodesCount: Number.isFinite(epCnt) && epCnt > 0 ? epCnt : 0, isMovie: mtype === 'video', isSubtitles: isSub });
          if (opt === activeOpt) { trId = oid; trTitle = otitle; trEmbedUrl = oembed; }
        }
      }
      if (!trEmbedUrl && (baseUrl.indexOf('/serial/') !== -1 || baseUrl.indexOf('/video/') !== -1)) trEmbedUrl = baseUrl;
      if (!trId) {
        try {
          var usp = new URLSearchParams(window.location.search || '');
          trId = String(usp.get('translation_id') || '').trim();
        } catch (_) {}
      }
      var payload = { url: href, baseUrl: baseUrl, translationId: trId, translationTitle: trTitle, embedUrl: trEmbedUrl, translations: list, fromUserChange: !!fromUserChange };
      var sig = JSON.stringify([payload.baseUrl, payload.translationId, payload.translationTitle, payload.embedUrl, list.length]);
      if (!force && !fromUserChange && sig === lastKodikStateSig) return;
      lastKodikStateSig = sig;
      if (window.top && window.top !== window) window.top.postMessage({ __lainyKodikState: payload }, '*');
    } catch (_) {}
  }
  function scheduleKodikStateReport(fromUserChange) {
    if (fromUserChange) pendingUserChangeFlag = true;
    if (kodikStateTimer) return;
    kodikStateTimer = setTimeout(function() {
      kodikStateTimer = null;
      var wasUser = pendingUserChangeFlag;
      pendingUserChangeFlag = false;
      reportKodikFrameState(wasUser, wasUser);
    }, 120);
  }
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', function() { reportKodikFrameState(true, false); }, { once: true });
  } else {
    reportKodikFrameState(true, false);
  }
  window.addEventListener('load', function() { reportKodikFrameState(true, false); });
  document.addEventListener('change', function(ev) {
    var tgt = ev && ev.target;
    var isTrSelect = !!(tgt && tgt.tagName === 'SELECT' && tgt.closest && tgt.closest('.serial-translations-box, .movie-translations-box, .translations-box'));
    if (isTrSelect) {
      reportKodikFrameState(true, true);
    }
    scheduleKodikStateReport(isTrSelect);
  }, true);
  setTimeout(function() { reportKodikFrameState(false, false); }, 400);
  setTimeout(function() { reportKodikFrameState(false, false); }, 1400);
  try {
    var trObs = new MutationObserver(function() { scheduleKodikStateReport(false); });
    trObs.observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ['selected', 'value', 'class'] });
  } catch (_) {}
  window.addEventListener('message', function(e) {
    try {
      if (!e || !e.data || !window.top || window.top === window) return;
      if (window.parent === window.top) return;
      var msg = e.data;
      if (typeof msg === 'string') {
        try { msg = JSON.parse(msg); } catch (_) { return; }
      }
      if (msg && typeof msg === 'object' && typeof msg.key === 'string' && msg.key.indexOf('kodik_player_') === 0 && msg.key !== 'kodik_player_api') {
        window.top.postMessage(e.data, '*');
      }
    } catch (_) {}
  });
})();</script>
""".trimIndent()
            val bodyIdx = html.lastIndexOf("</body>", ignoreCase = true)
            val headIdx = html.lastIndexOf("</head>", ignoreCase = true)
            val patched = when {
                bodyIdx >= 0 -> html.substring(0, bodyIdx) + script + html.substring(bodyIdx)
                headIdx >= 0 -> html.substring(0, headIdx) + script + html.substring(headIdx)
                else -> html + script
            }
            patched.toByteArray(cs)
        } catch (_: Throwable) {
            rawBytes
        }
    }

    private fun buildCleanPlayerUserAgent(): String {
        val raw = try {
            WebSettings.getDefaultUserAgent(this)
        } catch (_: Exception) {
            ""
        }
        if (raw.isBlank()) return AnimeApi.KODIK_BROWSER_USER_AGENT
        val cleaned = raw
            .replace("; wv)", ")")
            .replace("; wv;", ";")
            .replace(Regex("""Version/[\d.]+\s*"""), "")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
        return if (cleaned.contains("Chrome/", ignoreCase = true) && !cleaned.contains("; wv")) {
            cleaned
        } else {
            AnimeApi.KODIK_BROWSER_USER_AGENT
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility", "AddJavascriptInterface")
    private fun createPlayerWebView(): WebView {
        val cleanUa = buildCleanPlayerUserAgent()
        playerWebViewUserAgent = cleanUa
        Log.i("LainyPlayer", "createPlayerWebView ua=$cleanUa")
        return WebView(this).apply {
            setBackgroundColor(Color.parseColor("#080A0F"))
            setPadding(0, 0, 0, 0)
            setInitialScale(0)
            isHorizontalScrollBarEnabled = false
            isVerticalScrollBarEnabled = false
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = false
                displayZoomControls = false
                allowContentAccess = true
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                userAgentString = cleanUa
            }
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            addJavascriptInterface(PlayerJsBridge(), "LainyPlayer")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val scheme = request?.url?.scheme?.lowercase().orEmpty()
                    // Allow kodik.ydns.eu and its child player domains / redirects inside WebView
                    return !(scheme == "http" || scheme == "https" || scheme == "about")
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val uri = request?.url ?: return null
                    val scheme = uri.scheme?.lowercase().orEmpty()
                    if (scheme != "http" && scheme != "https") return null
                    val host = uri.host
                    if (!AnimeApi.isAnyKodikHost(host)) return null

                    val urlStr = uri.toString()
                    val method = request.method?.uppercase() ?: "GET"
                    val headers = request.requestHeaders ?: emptyMap()
                    val existingRef = headers.entries
                        .firstOrNull { it.key.equals("Referer", ignoreCase = true) }
                        ?.value
                        ?.trim()
                    val accept = headers.entries
                        .firstOrNull { it.key.equals("Accept", ignoreCase = true) }
                        ?.value
                        ?.lowercase()
                        .orEmpty()
                    val pathLower = uri.path?.lowercase().orEmpty()
                    val isHtmlDocRequest = method == "GET" && (
                        accept.contains("text/html") ||
                            pathLower.contains("/serial/") ||
                            pathLower.contains("/video/") ||
                            pathLower.contains("/seria/") ||
                            urlStr.contains("shikimoriID=", ignoreCase = true)
                        ) && !pathLower.endsWith(".js") && !pathLower.endsWith(".css") &&
                        !pathLower.endsWith(".m3u8") && !pathLower.endsWith(".ts") &&
                        !pathLower.endsWith(".mp4") && !pathLower.endsWith(".png") &&
                        !pathLower.endsWith(".jpg") && !pathLower.endsWith(".webp") &&
                        !pathLower.endsWith(".svg") && !pathLower.endsWith(".woff2")

                    if (isHtmlDocRequest) {
                        Log.i(
                            "LainyPlayer",
                            "WebView Kodik request main=${request.isForMainFrame} referer=${existingRef ?: "<none>"} url=$urlStr"
                        )
                    }

                    val refLower = existingRef?.lowercase().orEmpty()
                    val hasValidReferer = refLower.isNotEmpty() &&
                        !refLower.startsWith("http://127.0.0.1") &&
                        !refLower.startsWith("http://localhost") &&
                        !refLower.startsWith("about:") &&
                        !refLower.startsWith("file:") &&
                        !refLower.startsWith("data:")

                    if (!isHtmlDocRequest) {
                        return null
                    }

                    val effReferer = if (hasValidReferer && !existingRef.isNullOrBlank()) {
                        existingRef
                    } else {
                        "https://shikimori.io/"
                    }
                    val effOrigin = try {
                        val refUri = Uri.parse(effReferer)
                        val rScheme = refUri.scheme?.takeIf { it.isNotBlank() } ?: "https"
                        val rAuth = refUri.authority?.takeIf { it.isNotBlank() }
                        if (rAuth != null) "$rScheme://$rAuth" else "https://shikimori.io"
                    } catch (_: Throwable) {
                        "https://shikimori.io"
                    }

                    return try {
                        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                            requestMethod = "GET"
                            instanceFollowRedirects = false
                            connectTimeout = 10_000
                            readTimeout = 10_000
                            setRequestProperty("User-Agent", playerWebViewUserAgent)
                            setRequestProperty("Referer", effReferer)
                            setRequestProperty("Origin", effOrigin)
                            setRequestProperty(
                                "Accept",
                                "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                            )
                            setRequestProperty("Accept-Encoding", "identity")
                            setRequestProperty("Accept-Language", "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7")
                            CookieManager.getInstance().getCookie(urlStr)?.takeIf { it.isNotBlank() }?.let {
                                setRequestProperty("Cookie", it)
                            }
                        }
                        val code = conn.responseCode
                        if (code in 300..399) {
                            Log.i("LainyPlayer", "WebView Kodik redirect HTTP $code -> native WebView url=$urlStr")
                            conn.disconnect()
                            return null
                        }
                        val setCookies = conn.headerFields
                            .filterKeys { it != null && it.equals("Set-Cookie", ignoreCase = true) }
                            .values
                            .flatten()
                        if (setCookies.isNotEmpty()) {
                            val cm = CookieManager.getInstance()
                            setCookies.forEach { cookie -> cm.setCookie(urlStr, cookie) }
                        }
                        val rawContentType = conn.contentType ?: "text/html; charset=utf-8"
                        val mimeType = rawContentType.substringBefore(';').trim().ifEmpty { "text/html" }
                        val charset = Regex("""charset=([^\s;]+)""", RegexOption.IGNORE_CASE)
                            .find(rawContentType)?.groupValues?.getOrNull(1)?.trim() ?: "UTF-8"
                        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                        val rawBytes = stream?.use { it.readBytes() } ?: ByteArray(0)
                        val bytes = if (code in 200..299 && mimeType.contains("html", ignoreCase = true) && rawBytes.isNotEmpty()) {
                            injectKodikSubframeBridge(rawBytes, charset)
                        } else {
                            rawBytes
                        }
                        val reason = conn.responseMessage?.takeIf { it.isNotBlank() } ?: "OK"
                        val respHeaders = LinkedHashMap<String, String>()
                        for ((k, vList) in conn.headerFields) {
                            if (k.isNullOrBlank() || vList.isNullOrEmpty()) continue
                            val kl = k.lowercase()
                            if (kl == "x-frame-options" || kl == "content-security-policy" ||
                                kl == "content-encoding" || kl == "transfer-encoding" ||
                                kl == "content-length" || kl == "set-cookie"
                            ) continue
                            respHeaders[k] = vList.joinToString(", ")
                        }
                        conn.disconnect()
                        Log.i(
                            "LainyPlayer",
                            "WebView Kodik bridge-injected HTTP $code mime=$mimeType bytes=${bytes.size} ref=$effReferer url=$urlStr"
                        )
                        WebResourceResponse(
                            mimeType,
                            charset,
                            code,
                            reason,
                            respHeaders,
                            ByteArrayInputStream(bytes)
                        )
                    } catch (e: Exception) {
                        Log.w("LainyPlayer", "WebView Kodik intercept fallback error=${e.message} url=$urlStr")
                        null
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    val reqUrl = request?.url?.toString().orEmpty()
                    val method = request?.method.orEmpty()
                    val code = error?.errorCode
                    val desc = error?.description?.toString().orEmpty()
                    val isMain = request?.isForMainFrame == true
                    val logMsg = "[WebView onReceivedError] code=$code desc=$desc method=$method main=$isMain url=$reqUrl"
                    Log.e("LainyPlayerJS", logMsg)
                    Log.e("LainyPlayer", logMsg)
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?
                ) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    val reqUrl = request?.url?.toString().orEmpty()
                    val host = request?.url?.host
                    val method = request?.method.orEmpty()
                    val status = errorResponse?.statusCode
                    val reason = errorResponse?.reasonPhrase.orEmpty()
                    val mime = errorResponse?.mimeType.orEmpty()
                    val isMain = request?.isForMainFrame == true
                    val logMsg = "[WebView onReceivedHttpError] status=$status reason=$reason mime=$mime method=$method main=$isMain url=$reqUrl"
                    Log.e("LainyPlayerJS", logMsg)
                    if (isMain || AnimeApi.isAnyKodikHost(host) ||
                        reqUrl.contains(".m3u8", ignoreCase = true) ||
                        reqUrl.contains(".mp4", ignoreCase = true) ||
                        reqUrl.contains(".ts", ignoreCase = true)
                    ) {
                        Log.e("LainyPlayer", logMsg)
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (url != null && url != "about:blank") {
                        Log.i("LainyPlayer", "WebView onPageFinished url=$url")
                        injectPlayerFitViewportAndCss(view)
                        if (currentDetail != null) {
                            pushSourcesToWebView()
                        }
                    }
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    val msg = consoleMessage?.message().orEmpty()
                    val src = consoleMessage?.sourceId().orEmpty()
                    val line = consoleMessage?.lineNumber() ?: 0
                    val level = consoleMessage?.messageLevel()
                    when {
                        level == ConsoleMessage.MessageLevel.ERROR ->
                            Log.e("LainyPlayerJS", "$msg ($src:$line)")
                        level == ConsoleMessage.MessageLevel.WARNING ->
                            Log.w("LainyPlayerJS", "$msg ($src:$line)")
                        msg.contains("[LainyKodikMsg]") || msg.contains("[LainyPlayer]") ->
                            Log.i("LainyPlayerJS", "$msg ($src:$line)")
                        msg.isNotBlank() ->
                            Log.d("LainyPlayerJS", "$msg ($src:$line)")
                    }
                    return true
                }

                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    super.onProgressChanged(view, newProgress)
                    val curUrl = view?.url
                    if (newProgress >= 80 && curUrl != null && curUrl != "about:blank") {
                        injectPlayerFitViewportAndCss(view)
                    }
                }

                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (view == null) return
                    setPlayerContainerFullscreen(true)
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
                    syncBackDispatcherState()
                }

                override fun onHideCustomView() {
                    hideCustomVideoView()
                }
            }
            var touchStartX = 0f
            var touchStartY = 0f
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        touchStartX = event.x
                        touchStartY = event.y
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = kotlin.math.abs(event.x - touchStartX)
                        val dy = kotlin.math.abs(event.y - touchStartY)
                        if (dy > dx && dy > dp(6)) {
                            v.parent?.requestDisallowInterceptTouchEvent(false)
                        }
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

    private fun setPlayerContainerFullscreen(enable: Boolean) {
        if (!::playerContainer.isInitialized || !::rootContainer.isInitialized || !::detailContainer.isInitialized) return
        if (enable) {
            if (!isPlayerContainerFullscreen) {
                isPlayerContainerFullscreen = true
                val parent = playerContainer.parent as? ViewGroup
                if (parent != null && parent !== fullscreenOverlayContainer) {
                    savedPlayerContainerIndex = parent.indexOfChild(playerContainer)
                    savedPlayerContainerLp = playerContainer.layoutParams
                    parent.removeView(playerContainer)
                }
                val overlay = fullscreenOverlayContainer ?: FrameLayout(this).apply {
                    setBackgroundColor(Color.BLACK)
                    isClickable = true
                }.also {
                    fullscreenOverlayContainer = it
                }
                if (overlay.parent == null) {
                    rootContainer.addView(
                        overlay,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                }
                if (playerContainer.parent !== overlay) {
                    overlay.addView(
                        playerContainer,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                }
            }
            applyFullscreenSystemUi(true)
            detailWebView.evaluateJavascript("window.__lainySetWinFullscreen && window.__lainySetWinFullscreen(true);", null)
            syncBackDispatcherState()
        } else {
            customVideoView?.let { rootContainer.removeView(it) }
            customVideoView = null
            val cb = customViewCallback
            customViewCallback = null
            cb?.onCustomViewHidden()

            if (isPlayerContainerFullscreen) {
                isPlayerContainerFullscreen = false
                episodeSwitchFsGuardUntilMs = 0L
                fullscreenOverlayContainer?.let { overlay ->
                    overlay.removeView(playerContainer)
                    rootContainer.removeView(overlay)
                }
                if (playerContainer.parent == null) {
                    val idx = savedPlayerContainerIndex.coerceIn(0, detailContainer.childCount)
                    val lp = savedPlayerContainerLp ?: LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        defaultPlayerHeightPx.coerceAtLeast(dp(230))
                    ).apply { topMargin = dp(8) }
                    detailContainer.addView(playerContainer, idx, lp)
                }
            }
            applyFullscreenSystemUi(false)
            detailWebView.evaluateJavascript("window.__lainySetWinFullscreen && window.__lainySetWinFullscreen(false);", null)
            syncBackDispatcherState()
        }
    }

    private fun hideCustomVideoView() {
        customVideoView?.let { rootContainer.removeView(it) }
        customVideoView = null
        val cb = customViewCallback
        customViewCallback = null
        cb?.onCustomViewHidden()
        val keepFs = isPlayerContainerFullscreen &&
            android.os.SystemClock.elapsedRealtime() < episodeSwitchFsGuardUntilMs
        if (keepFs) {
            // Keep playerContainer expanded in fullscreen landscape across episode reload
            applyFullscreenSystemUi(true)
            syncBackDispatcherState()
        } else {
            setPlayerContainerFullscreen(false)
        }
    }

    private fun updateSearchLoadMoreFooter() {
        if (!::searchLoadMoreFooter.isInitialized) return
        val show = (searchHasMore || isLoadingMoreSearch) && searchResults.isNotEmpty()
        searchLoadMoreFooter.visibility = if (show) View.VISIBLE else View.GONE
        searchLoadMoreProgress.visibility = if (isLoadingMoreSearch) View.VISIBLE else View.GONE
        searchLoadMoreBtn.visibility = if (isLoadingMoreSearch) View.GONE else View.VISIBLE
    }

    private fun refreshSearchGenreControls() {
        if (!::searchGenreBtn.isInitialized || !::activeSearchGenresScroll.isInitialized) return
        val count = catalogFilters.activeFilterCount()
        val baseLabel = I18n.tr("Фильтры", "Filters")
        if (count > 0) {
            searchGenreBtn.text = "$baseLabel ($count) ▾"
            searchGenreBtn.setTextColor(Color.parseColor("#A0F8FF"))
            searchGenreBtn.background = roundedBg(Color.parseColor("#103042"), 999, Color.parseColor("#00E5FF"))
            activeSearchGenresScroll.visibility = View.VISIBLE
            activeSearchGenresRow.removeAllViews()

            fun addPill(label: String, fill: String = "#102C3E", stroke: String = "#00C3E1", fg: String = "#A0F8FF", onRemove: () -> Unit) {
                val pill = TextView(this).apply {
                    text = "$label ✕"
                    textSize = 11.5f
                    setTextColor(Color.parseColor(fg))
                    background = roundedBg(Color.parseColor(fill), 999, Color.parseColor(stroke))
                    setPadding(dp(10), dp(5), dp(10), dp(5))
                    setOnClickListener { onRemove() }
                }
                activeSearchGenresRow.addView(pill, marginEndParams(dp(6)))
            }

            for (g in catalogFilters.genres.toList()) {
                addPill(g.displayName()) {
                    catalogFilters = catalogFilters.copy(genres = catalogFilters.genres.filterNot { it.id == g.id })
                    onSearchGenresUpdated()
                }
            }
            catalogFilters.yearLabel()?.let { yl ->
                addPill(yl) {
                    catalogFilters = catalogFilters.copy(yearFrom = null, yearTo = null)
                    onSearchGenresUpdated()
                }
            }
            catalogFilters.season?.let { sn ->
                addPill(sn.label()) {
                    catalogFilters = catalogFilters.copy(season = null)
                    onSearchGenresUpdated()
                }
            }
            catalogFilters.kind?.let { k ->
                addPill(k.label()) {
                    catalogFilters = catalogFilters.copy(kind = null)
                    onSearchGenresUpdated()
                }
            }
            catalogFilters.status?.let { st ->
                addPill(st.label()) {
                    catalogFilters = catalogFilters.copy(status = null)
                    onSearchGenresUpdated()
                }
            }
            if (catalogFilters.sort != CatalogSort.POPULARITY) {
                addPill(catalogFilters.sort.label(), "#26163A", "#BE5AFA", "#E9D5FF") {
                    catalogFilters = catalogFilters.copy(sort = CatalogSort.POPULARITY)
                    onSearchGenresUpdated()
                }
            }

            val clearPill = TextView(this).apply {
                text = I18n.tr("Сбросить всё", "Reset all")
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#F8A5A5"))
                background = roundedBg(Color.parseColor("#2C181E"), 999, Color.parseColor("#823A44"))
                setPadding(dp(10), dp(5), dp(10), dp(5))
                setOnClickListener {
                    catalogFilters = catalogFilters.clearedFilters()
                    onSearchGenresUpdated()
                }
            }
            activeSearchGenresRow.addView(clearPill)
        } else {
            searchGenreBtn.text = "$baseLabel ▾"
            searchGenreBtn.setTextColor(Color.parseColor("#DCE6FA"))
            searchGenreBtn.background = roundedBg(Color.parseColor("#141A2B"), 999, Color.parseColor("#263252"))
            activeSearchGenresScroll.visibility = View.GONE
            activeSearchGenresRow.removeAllViews()
        }
    }

    private fun onSearchGenresUpdated() {
        refreshSearchGenreControls()
        searchRunnable?.let { mainHandler.removeCallbacks(it) }
        val q = searchInput.text?.toString()?.trim().orEmpty()
        val direct = AnimeApi.parseDirectLookup(q)
        if (direct != null || q.length >= 3 || catalogFilters.hasActiveFilters()) {
            val effQ = if (direct != null || q.length >= 3) q else ""
            triggerSearch(effQ, append = false)
        } else {
            latestSearchId++
            searchHasMore = false
            isLoadingMoreSearch = false
            searchPage = 1
            searchPanel.visibility = View.GONE
            searchResults.clear()
            searchAdapter.notifyDataSetChanged()
            updateSearchLoadMoreFooter()
        }
    }

    private fun showSearchGenrePickerDialog() {
        if (::friendsScreen.isInitialized && friendsScreen.isShown) return
        if (::profileScreen.isInitialized && profileScreen.isShown) return
        if (::detailView.isInitialized && detailView.visibility == View.VISIBLE) return
        if (::offlinePlayerController.isInitialized && offlinePlayerController.isShown) return
        searchInput.clearFocus()
        if (catalogGenres.size <= 25) {
            bgPool.execute {
                val fetched = AnimeApi.fetchCatalogGenres(this, forceRefresh = true)
                mainHandler.post {
                    if (!isFinishing && !isDestroyed && fetched.size > catalogGenres.size) {
                        catalogGenres = fetched
                    }
                }
            }
        }

        var wSort = catalogFilters.sort
        var wKind = catalogFilters.kind
        var wStatus = catalogFilters.status
        var wSeason = catalogFilters.season
        var wYearFrom = catalogFilters.yearFrom
        var wYearTo = catalogFilters.yearTo
        val wGenres = HashSet<Long>(catalogFilters.genres.map { it.id })
        val genres = catalogGenres

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(10))
            background = roundedBg(Color.parseColor("#121829"), 14, Color.parseColor("#00C3E1"))
        }

        val titleTv = TextView(this).apply {
            textSize = 16.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F0F6FF"))
        }
        fun refreshTitle() {
            val n = wGenres.size +
                (if (wYearFrom != null || wYearTo != null) 1 else 0) +
                (if (wSeason != null) 1 else 0) +
                (if (wKind != null) 1 else 0) +
                (if (wStatus != null) 1 else 0) +
                (if (wSort != CatalogSort.POPULARITY) 1 else 0)
            titleTv.text = if (n == 0) {
                I18n.tr("Фильтры каталога", "Catalog filters")
            } else {
                "${I18n.tr("Фильтры каталога", "Catalog filters")} ($n)"
            }
        }
        refreshTitle()
        root.addView(titleTv)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                minOf(dp(400), (resources.displayMetrics.heightPixels * 0.58f).toInt())
            ).apply { topMargin = dp(8) }
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(body)
        root.addView(scroll)

        fun addSectionHeader(label: String): TextView = TextView(this).apply {
            text = label
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94B2D2"))
            setPadding(0, dp(10), 0, dp(5))
        }.also { body.addView(it) }

        fun makeToggleChip(label: String, selected: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(Color.parseColor(if (selected) "#A0F8FF" else "#CBD5E1"))
            background = roundedBg(
                Color.parseColor(if (selected) "#12384E" else "#1A2236"),
                999,
                Color.parseColor(if (selected) "#00E5FF" else "#2F3E63")
            )
            setPadding(dp(11), dp(6), dp(11), dp(6))
            setOnClickListener { onClick() }
        }

        fun addHorizChipRow(build: (LinearLayout) -> Unit): LinearLayout {
            val hsv = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            hsv.addView(row)
            build(row)
            body.addView(hsv)
            return row
        }

        // 1. Sort
        addSectionHeader(I18n.tr("Сортировка", "Sort"))
        val sortRow = addHorizChipRow {}
        fun renderSortRow() {
            sortRow.removeAllViews()
            for (s in CatalogSort.values()) {
                sortRow.addView(makeToggleChip(s.label(), wSort == s) {
                    wSort = s
                    renderSortRow()
                    refreshTitle()
                }, marginEndParams(dp(6)))
            }
        }
        renderSortRow()

        // 2. Type
        addSectionHeader(I18n.tr("Тип", "Type"))
        val kindRow = addHorizChipRow {}
        fun renderKindRow() {
            kindRow.removeAllViews()
            kindRow.addView(makeToggleChip(I18n.tr("Любой", "Any"), wKind == null) {
                wKind = null
                renderKindRow()
                refreshTitle()
            }, marginEndParams(dp(6)))
            for (k in CatalogKind.values()) {
                kindRow.addView(makeToggleChip(k.label(), wKind == k) {
                    wKind = if (wKind == k) null else k
                    renderKindRow()
                    refreshTitle()
                }, marginEndParams(dp(6)))
            }
        }
        renderKindRow()

        // 3. Status
        addSectionHeader(I18n.tr("Статус", "Status"))
        val statusRow = addHorizChipRow {}
        fun renderStatusRow() {
            statusRow.removeAllViews()
            statusRow.addView(makeToggleChip(I18n.tr("Любой", "Any"), wStatus == null) {
                wStatus = null
                renderStatusRow()
                refreshTitle()
            }, marginEndParams(dp(6)))
            for (st in CatalogStatus.values()) {
                statusRow.addView(makeToggleChip(st.label(), wStatus == st) {
                    wStatus = if (wStatus == st) null else st
                    renderStatusRow()
                    refreshTitle()
                }, marginEndParams(dp(6)))
            }
        }
        renderStatusRow()

        // 4. Season
        addSectionHeader(I18n.tr("Сезон", "Season"))
        val seasonRow = addHorizChipRow {}
        fun renderSeasonRow() {
            seasonRow.removeAllViews()
            seasonRow.addView(makeToggleChip(I18n.tr("Любой", "Any"), wSeason == null) {
                wSeason = null
                renderSeasonRow()
                refreshTitle()
            }, marginEndParams(dp(6)))
            for (sn in CatalogSeason.values()) {
                seasonRow.addView(makeToggleChip(sn.label(), wSeason == sn) {
                    wSeason = if (wSeason == sn) null else sn
                    renderSeasonRow()
                    refreshTitle()
                }, marginEndParams(dp(6)))
            }
        }
        renderSeasonRow()

        // 5. Year / Range
        addSectionHeader(I18n.tr("Год / Период", "Year / Range"))
        val yearRow = addHorizChipRow {}
        val yearFromEt = EditText(this).apply {
            hint = I18n.tr("От", "From")
            setHintTextColor(Color.parseColor("#78808E"))
            setTextColor(Color.parseColor("#F0F4FA"))
            textSize = 13f
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            background = roundedBg(Color.parseColor("#182036"), 8, Color.parseColor("#2E3D63"))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setText(wYearFrom?.toString().orEmpty())
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        }
        val yearToEt = EditText(this).apply {
            hint = I18n.tr("До", "To")
            setHintTextColor(Color.parseColor("#78808E"))
            setTextColor(Color.parseColor("#F0F4FA"))
            textSize = 13f
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            background = roundedBg(Color.parseColor("#182036"), 8, Color.parseColor("#2E3D63"))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setText(wYearTo?.toString().orEmpty())
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val yearPresets = listOf(
            Triple(null, null, I18n.tr("Любой", "Any")),
            Triple(2026, 2026, "2026"),
            Triple(2025, 2025, "2025"),
            Triple(2024, 2024, "2024"),
            Triple(2020, 2023, "2020–2023"),
            Triple(2010, 2019, "2010–2019"),
            Triple(null, 2009, I18n.tr("До 2010", "Before 2010"))
        )
        fun renderYearRow() {
            yearRow.removeAllViews()
            for ((yf, yt, lbl) in yearPresets) {
                val active = wYearFrom == yf && wYearTo == yt
                yearRow.addView(makeToggleChip(lbl, active) {
                    wYearFrom = yf
                    wYearTo = yt
                    yearFromEt.setText(yf?.toString().orEmpty())
                    yearToEt.setText(yt?.toString().orEmpty())
                    renderYearRow()
                    refreshTitle()
                }, marginEndParams(dp(6)))
            }
        }
        renderYearRow()
        val yearInputsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        yearInputsRow.addView(yearFromEt)
        yearInputsRow.addView(yearToEt)
        body.addView(yearInputsRow)

        val yearWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                wYearFrom = yearFromEt.text?.toString()?.trim()?.toIntOrNull()?.takeIf { it in 1960..2030 }
                wYearTo = yearToEt.text?.toString()?.trim()?.toIntOrNull()?.takeIf { it in 1960..2030 }
                renderYearRow()
                refreshTitle()
            }
        }
        yearFromEt.addTextChangedListener(yearWatcher)
        yearToEt.addTextChangedListener(yearWatcher)

        // 6. Genres
        val genresHeaderTv = addSectionHeader(
            if (wGenres.isEmpty()) I18n.tr("Жанры", "Genres")
            else "${I18n.tr("Жанры", "Genres")} (${wGenres.size})"
        )
        val filterEt = EditText(this).apply {
            hint = I18n.tr("Фильтр по названию жанра...", "Filter genre name...")
            setHintTextColor(Color.parseColor("#78808E"))
            setTextColor(Color.parseColor("#F0F4FA"))
            textSize = 13.5f
            background = roundedBg(Color.parseColor("#182036"), 8, Color.parseColor("#2E3D63"))
            setPadding(dp(10), dp(7), dp(10), dp(7))
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        body.addView(filterEt)

        val listCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(listCol)

        fun renderGenreRows(filterRaw: String) {
            listCol.removeAllViews()
            val fq = filterRaw.trim().lowercase()
            val filtered = genres.filter {
                fq.isEmpty() ||
                    it.nameRu.lowercase().contains(fq) ||
                    it.nameEn.lowercase().contains(fq)
            }
            var i = 0
            while (i < filtered.size) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                }
                for (col in 0 until 2) {
                    val idx = i + col
                    val cellLp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (col == 0) marginEnd = dp(6)
                    }
                    if (idx < filtered.size) {
                        val g = filtered[idx]
                        val chip = TextView(this).apply {
                            fun style(sel: Boolean) {
                                text = if (sel) "✓ ${g.displayName()}" else g.displayName()
                                setTextColor(Color.parseColor(if (sel) "#A0F8FF" else "#CBD5E1"))
                                background = roundedBg(
                                    Color.parseColor(if (sel) "#12384E" else "#1A2236"),
                                    8,
                                    Color.parseColor(if (sel) "#00E5FF" else "#2F3E63")
                                )
                            }
                            textSize = 12.5f
                            setPadding(dp(10), dp(8), dp(10), dp(8))
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            style(wGenres.contains(g.id))
                            setOnClickListener {
                                val nextSel = if (wGenres.contains(g.id)) {
                                    wGenres.remove(g.id)
                                    false
                                } else {
                                    wGenres.add(g.id)
                                    true
                                }
                                style(nextSel)
                                genresHeaderTv.text = if (wGenres.isEmpty()) {
                                    I18n.tr("Жанры", "Genres")
                                } else {
                                    "${I18n.tr("Жанры", "Genres")} (${wGenres.size})"
                                }
                                refreshTitle()
                            }
                        }
                        row.addView(chip, cellLp)
                    } else {
                        row.addView(View(this), cellLp)
                    }
                }
                listCol.addView(row)
                i += 2
            }
        }
        renderGenreRows("")

        filterEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                renderGenreRows(s?.toString().orEmpty())
            }
        })

        var dlg: AlertDialog? = null
        val hideCompletedCb = android.widget.CheckBox(this).apply {
            text = I18n.tr("Скрывать просмотренное", "Hide completed")
            isChecked = hideCompletedInSearch
            setTextColor(Color.parseColor("#E2E8F0"))
            setOnCheckedChangeListener { _, checked ->
                hideCompletedInSearch = checked
                Storage.saveHideCompletedInSearch(this@MainActivity, checked)
                searchAdapter.notifyDataSetChanged()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        (filterEt.parent as? LinearLayout)?.addView(hideCompletedCb)
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val clearBtn = TextView(this).apply {
            text = I18n.tr("Сбросить всё", "Reset all")
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8A5A5"))
            background = roundedBg(Color.parseColor("#30181E"), 8, Color.parseColor("#823A44"))
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener {
                catalogFilters = catalogFilters.clearedFilters()
                dlg?.dismiss()
                onSearchGenresUpdated()
            }
        }
        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 0, 1f)
        }
        val applyBtn = TextView(this).apply {
            text = I18n.tr("Применить", "Apply")
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0B0F19"))
            background = roundedBg(Color.parseColor("#00E5FF"), 8)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnClickListener {
                catalogFilters = CatalogFilters(
                    query = searchInput.text?.toString()?.trim().orEmpty(),
                    genres = genres.filter { wGenres.contains(it.id) },
                    yearFrom = wYearFrom,
                    yearTo = wYearTo,
                    season = wSeason,
                    kind = wKind,
                    status = wStatus,
                    sort = wSort,
                    page = 1
                )
                dlg?.dismiss()
                onSearchGenresUpdated()
            }
        }
        btnRow.addView(clearBtn)
        btnRow.addView(spacer)
        btnRow.addView(applyBtn)
        root.addView(btnRow)

        dlg = AlertDialog.Builder(this)
            .setView(root)
            .create()
        dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dlg.setOnDismissListener {
            if (searchGenresDialog === dlg) {
                searchGenresDialog = null
            }
            syncHomeSearchFocusPolicy()
        }
        searchGenresDialog = dlg
        syncHomeSearchFocusPolicy()
        dlg.show()
    }

    private fun renderSearchHistoryChips() {
        if (!::searchHistoryScroll.isInitialized || !::searchHistoryRow.isInitialized) return
        val q = searchInput.text?.toString()?.trim().orEmpty()
        val show = q.isEmpty() && searchHistory.isNotEmpty() &&
            (!::detailView.isInitialized || detailView.visibility != View.VISIBLE)
        searchHistoryScroll.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        searchHistoryRow.removeAllViews()
        searchHistoryRow.addView(TextView(this).apply {
            text = I18n.tr("Недавние:", "Recent:")
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, dp(6), 0)
        })
        for (item in searchHistory) {
            searchHistoryRow.addView(TextView(this).apply {
                text = item
                textSize = 11.5f
                setTextColor(Color.parseColor("#C8DCF8"))
                background = roundedBg(Color.parseColor("#141A28"), 999, Color.parseColor("#2E3A56"))
                setPadding(dp(10), dp(4), dp(10), dp(4))
                setOnClickListener {
                    searchInput.setText(item)
                    searchInput.setSelection(item.length)
                    triggerSearch(item, append = false)
                    renderSearchHistoryChips()
                }
            }, marginEndParams(dp(6)))
        }
        searchHistoryRow.addView(TextView(this).apply {
            text = I18n.tr("Очистить", "Clear")
            textSize = 11.5f
            setTextColor(Color.parseColor("#F8A5A5"))
            setPadding(dp(6), dp(4), dp(4), dp(4))
            setOnClickListener {
                Storage.clearSearchHistory(this@MainActivity)
                searchHistory = emptyList()
                renderSearchHistoryChips()
            }
        })
    }

    private fun setupSearchWatcher() {
        searchInput.setOnFocusChangeListener { _, _ -> renderSearchHistoryChips() }
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString()?.trim() ?: ""
                clearSearchBtn.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
                searchRunnable?.let { mainHandler.removeCallbacks(it) }
                renderSearchHistoryChips()

                val direct = AnimeApi.parseDirectLookup(q)
                if (direct == null && q.length < 3 && !catalogFilters.hasActiveFilters()) {
                    latestSearchId++
                    searchHasMore = false
                    isLoadingMoreSearch = false
                    searchPage = 1
                    searchPanel.visibility = View.GONE
                    searchResults.clear()
                    searchAdapter.notifyDataSetChanged()
                    updateSearchLoadMoreFooter()
                    return
                }

                val effQ = if (direct != null || q.length >= 3) q else ""
                val r = Runnable { triggerSearch(effQ, append = false) }
                searchRunnable = r
                mainHandler.postDelayed(r, 450L)
            }
        })
    }

    private fun triggerSearch(query: String, append: Boolean = false) {
        val reqId = ++latestSearchId
        val direct = if (!append) AnimeApi.parseDirectLookup(query) else null
        if (!append && direct == null && query.length >= 2) {
            searchHistory = Storage.addSearchHistory(this, query)
            renderSearchHistoryChips()
        }
        val targetPage = if (append) searchPage + 1 else 1
        val filtersSnapshot = catalogFilters.copy(query = query, page = targetPage)

        searchPanel.visibility = View.VISIBLE
        if (append) {
            isLoadingMoreSearch = true
            updateSearchLoadMoreFooter()
        } else {
            searchPage = 1
            searchHasMore = false
            isLoadingMoreSearch = false
            searchProgress.visibility = View.VISIBLE
            searchStatusLabel.setTextColor(Color.parseColor("#A8B4C8"))
            searchStatusLabel.text = when {
                direct != null -> I18n.t("Открытие тайтла по ссылке / ID...")
                query.isEmpty() && filtersSnapshot.hasActiveFilters() -> I18n.tr("Поиск по каталогу...", "Browsing catalog...")
                else -> I18n.t("Поиск на AniLiberty и Shikimori...")
            }
            searchResults.clear()
            searchAdapter.notifyDataSetChanged()
            updateSearchLoadMoreFooter()
        }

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
                            searchStatusLabel.setTextColor(Color.parseColor("#F06E6E"))
                            searchStatusLabel.text = res.message
                        }
                    }
                }
            } else if (!append) {
                var hadPartialRender = false
                AnimeApi.searchCatalogProgressive(filtersSnapshot) { res, isFinal ->
                    mainHandler.post {
                        if (reqId != latestSearchId) return@post
                        if (isFinal) {
                            searchProgress.visibility = View.GONE
                            isLoadingMoreSearch = false
                        }
                        when (res) {
                            is ApiResult.Ok -> {
                                searchPage = targetPage
                                searchHasMore = res.value.hasMore
                                val keepScroll = hadPartialRender && isFinal
                                searchResults.clear()
                                searchResults.addAll(res.value.items)
                                searchAdapter.notifyDataSetChanged()
                                if (!keepScroll) {
                                    searchListView.setSelectionFromTop(0, 0)
                                }
                                if (!isFinal) {
                                    hadPartialRender = true
                                }
                                updateSearchLoadMoreFooter()
                                val warn = res.value.warning
                                if (!isFinal) {
                                    searchStatusLabel.setTextColor(Color.parseColor("#A8B4C8"))
                                    searchStatusLabel.text = I18n.tr(
                                        "Найдено: ${searchResults.size} • Дозагрузка Shikimori...",
                                        "Found: ${searchResults.size} • Loading Shikimori..."
                                    )
                                } else if (warn != null) {
                                    searchStatusLabel.setTextColor(Color.parseColor("#F06E6E"))
                                    searchStatusLabel.text = I18n.t("Найдено: ${searchResults.size} • $warn")
                                } else {
                                    searchStatusLabel.setTextColor(Color.parseColor("#A8B4C8"))
                                    searchStatusLabel.text = if (searchResults.isEmpty()) I18n.t("Ничего не найдено") else I18n.t("Найдено: ${searchResults.size}")
                                }
                            }
                            is ApiResult.Err -> {
                                if (isFinal) {
                                    searchResults.clear()
                                    searchHasMore = false
                                    searchAdapter.notifyDataSetChanged()
                                    updateSearchLoadMoreFooter()
                                    searchStatusLabel.setTextColor(Color.parseColor("#F06E6E"))
                                    searchStatusLabel.text = res.message
                                }
                            }
                        }
                    }
                }
            } else {
                val res = AnimeApi.searchCatalog(filtersSnapshot)
                mainHandler.post {
                    if (reqId != latestSearchId) return@post
                    searchProgress.visibility = View.GONE
                    isLoadingMoreSearch = false
                    when (res) {
                        is ApiResult.Ok -> {
                            searchPage = targetPage
                            searchHasMore = res.value.hasMore
                            val seenKeys = HashSet<String>(searchResults.map { "${it.source}:${it.id}" })
                            val seenSh = HashSet<Long>(searchResults.mapNotNull { it.effectiveShikimoriId() })
                            val seenTitles = HashSet<String>(
                                searchResults.map { AnimeApi.normalizeTitleForMatch(it.displayTitle()) }.filter { it.isNotEmpty() }
                            )
                            for (item in res.value.items) {
                                val k = "${item.source}:${item.id}"
                                val sh = item.effectiveShikimoriId()
                                val tk = AnimeApi.normalizeTitleForMatch(item.displayTitle())
                                if (seenKeys.contains(k) || (sh != null && seenSh.contains(sh)) || (tk.isNotEmpty() && seenTitles.contains(tk))) {
                                    continue
                                }
                                seenKeys.add(k)
                                if (sh != null) seenSh.add(sh)
                                if (tk.isNotEmpty()) seenTitles.add(tk)
                                searchResults.add(item)
                            }
                            searchAdapter.notifyDataSetChanged()
                            updateSearchLoadMoreFooter()
                            val warn = res.value.warning
                            if (warn != null) {
                                searchStatusLabel.setTextColor(Color.parseColor("#F06E6E"))
                                searchStatusLabel.text = I18n.t("Найдено: ${searchResults.size} • $warn")
                            } else {
                                searchStatusLabel.setTextColor(Color.parseColor("#A8B4C8"))
                                searchStatusLabel.text = if (searchResults.isEmpty()) I18n.t("Ничего не найдено") else I18n.t("Найдено: ${searchResults.size}")
                            }
                        }
                        is ApiResult.Err -> {
                            updateSearchLoadMoreFooter()
                            searchStatusLabel.setTextColor(Color.parseColor("#F06E6E"))
                            searchStatusLabel.text = res.message
                        }
                    }
                }
            }
        }
    }

    private fun animateViewIn(v: View) {
        v.animate().cancel()
        v.alpha = 0f
        v.translationY = dp(10).toFloat()
        v.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(200L)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .start()
    }

    private fun openDetail(rawRelease: AnimeRelease) {
        if (currentDetail != null) {
            flushActivePlayerProgressForLifecycle("switch_detail")
        }
        flushPendingDetailNote()
        detailNoteInput.clearFocus()
        val token = ++currentDetailToken
        val existingIdx = findWatchedIndex(rawRelease)
        val existingEntry = if (existingIdx >= 0) watched[existingIdx] else null
        val sanitizedShId = rawRelease.effectiveShikimoriId()
            ?: existingEntry?.shikimoriId?.takeIf { it > 0L }
        val sanitizedId = rawRelease.id.takeIf { it > 0L }
            ?: existingEntry?.id?.takeIf { it > 0L }
            ?: sanitizedShId
            ?: 0L
        val sanitizedSource = when {
            rawRelease.id > 0L -> rawRelease.source
            existingEntry != null && existingEntry.id > 0L -> existingEntry.source
            sanitizedShId != null -> AnimeSource.Shikimori
            else -> rawRelease.source
        }
        val release = rawRelease.copy(
            id = sanitizedId,
            source = sanitizedSource,
            shikimoriId = sanitizedShId
        )
        currentDetail = release
        if (::playerDownloadBtn.isInitialized) {
            playerDownloadBtn.visibility = if (isDownloadsAllowed()) View.VISIBLE else View.GONE
        }
        isPlayerPlaying = false
        homeView.visibility = View.GONE
        detailView.visibility = View.VISIBLE
        detailView.scrollTo(0, 0)
        animateViewIn(detailView)
        syncBackDispatcherState()

        pendingResumeEpisode = null
        pendingResumeSec = 0
        restoredPlayerSource = Storage.PLAYER_SOURCE_KODIK
        restoredPreferredDub = ""
        restoredTranslationId = ""
        playerSourceUserSetInSession = false
        lastPlayerEp = 0
        lastPlayerPosSec = 0
        lastPlayerDurSec = 0
        playerSessionHadChange = false
        lastPushedCurrentWatchingKey = null
        lastLocalWatchedSaveMs = 0L
        lastCloudProgressWriteMs = System.currentTimeMillis()
        if (existingIdx >= 0) {
            val existing = watched[existingIdx]
            var resumeEp = existing.currentEpisode
            var pos = existing.effectivePositionSec()
            var dur = existing.durationSec
            val localTc = Storage.loadBestLocalPlaybackTimecode(
                this,
                existing.id.takeIf { it > 0L } ?: release.id,
                if (existing.id > 0L) existing.source else release.source,
                existing.shikimoriId ?: release.effectiveShikimoriId(),
                existing.title
            )
            if (localTc != null && localTc.episode > 0) {
                val entryTs = existing.effectiveUpdatedAt()
                val localTs = normalizeTimestampSecs(localTc.updatedAt)
                val zeroBlocked = pos > 0 && localTc.sec <= 0
                val useLocal = !zeroBlocked && (
                    resumeEp <= 0 ||
                        localTs > entryTs ||
                        (localTs == entryTs && localTc.episode == resumeEp && localTc.sec > pos) ||
                        (pos <= 0 && localTc.sec > 0 &&
                            !Storage.isLegitimateZeroOverride(resumeEp, existing.status, existing.watchedEpisodes, localTc.episode))
                    )
                if (useLocal) {
                    resumeEp = localTc.episode
                    pos = localTc.sec
                    if (localTc.durationSec > 0) dur = localTc.durationSec
                }
            }
            if (existing.hasNewEpisode) {
                watched[existingIdx] = existing.copy(hasNewEpisode = false)
                Storage.saveWatched(this, watched)
                refreshWatchedUi()
            }
            if (resumeEp > 0) {
                pendingResumeEpisode = resumeEp
                pendingResumeSec = pos
                lastPlayerEp = resumeEp
                lastPlayerPosSec = pos
                lastPlayerDurSec = dur
            }
            suppressNoteWatcher = true
            detailNoteInput.setText(existing.note)
            suppressNoteWatcher = false
        } else {
            val localTc = Storage.loadBestLocalPlaybackTimecode(
                this,
                release.id,
                release.source,
                release.effectiveShikimoriId(),
                release.displayTitle()
            )
            if (localTc != null && localTc.episode > 0) {
                pendingResumeEpisode = localTc.episode
                pendingResumeSec = localTc.sec
                lastPlayerEp = localTc.episode
                lastPlayerPosSec = localTc.sec
                lastPlayerDurSec = localTc.durationSec
            }
            suppressNoteWatcher = true
            detailNoteInput.setText("")
            suppressNoteWatcher = false
        }

        detailTitle.text = release.displayTitle()
        val eng = release.englishTitle?.takeIf { it.isNotBlank() && it != release.displayTitle() }
        detailEngTitle.text = eng ?: ""
        detailEngTitle.visibility = if (eng != null) View.VISIBLE else View.GONE

        ImageLoader.loadInto(
            this,
            release.posterUrl ?: release.thumbUrl,
            detailPoster,
            500,
            shikimoriId = release.effectiveShikimoriId(),
            isThumb = false,
            fallbackUrl = release.thumbUrl ?: release.posterUrl,
            title = release.displayTitle(),
            englishTitle = release.englishTitle,
            year = release.year
        )
        renderDetailMeta(release)
        updateTrailerButton(release)
        relatedSection.visibility = View.GONE
        relatedContainer.removeAllViews()
        relatedStatusTv.visibility = View.GONE

        val initCommentKey = FirebaseClient.releaseCommentKey(release)
        currentCommentsReleaseKey = initCommentKey
        commentsList = emptyList()
        commentsLoading = false
        commentsPosting = false
        if (::commentsInputEt.isInitialized) commentsInputEt.setText("")
        renderCommentsSection()
        if (initCommentKey != null) {
            startCommentsFetch(currentDetailToken, initCommentKey)
        }

        // Reset unified player state
        kodikLoading = false
        kodikCatalog = null
        liveKodikTranslations = emptyList()
        kodikError = null
        alEpisodesLoading = false
        alEpisodes = emptyList()
        alEpisodesError = null
        playerPageTokenLoaded = -1L
        currentBrowserUrl = null

        val initialShId = release.effectiveShikimoriId()
        val suspectAlMeta = release.id == 0L &&
            (release.posterUrl?.contains("aniliberty", ignoreCase = true) == true)
        val needsTrailerFetch = release.trailerUrl.isNullOrBlank() && release.trailerWatchUrl.isNullOrBlank()
        val needsMetaFetch = initialShId == null ||
            release.posterUrl.isNullOrBlank() ||
            release.description.isNullOrBlank() ||
            needsTrailerFetch ||
            suspectAlMeta
        isMetaFetching = needsMetaFetch

        val desc = release.description?.takeIf { it.isNotBlank() }
        if (desc != null) {
            detailDesc.text = desc
        } else {
            detailDesc.text = if (needsMetaFetch) I18n.t("Загрузка описания и постера...") else I18n.t("Описание отсутствует.")
        }

        restorePlayerSourceForRelease(release)

        // Pre-set loading state / cached Kodik catalog BEFORE the first updatePlayerUi() call
        // so the player shell never prematurely loads kodik.ydns.eu and wipes pendingSeekSec.
        alEpisodesLoading = true
        if (initialShId != null) {
            val cachedCat = kodikCatalogCache[initialShId]
            if (cachedCat != null) {
                kodikCatalog = cachedCat
                kodikLoading = false
            } else {
                kodikLoading = true
            }
        }

        // Load AniLiberty HLS episodes, Kodik catalog and related chronology in parallel
        startAniLibertyEpisodesFetch(token, release)
        if (initialShId != null) {
            startKodikCatalogFetch(token, initialShId, release.englishTitle, release.displayTitle(), release.year)
            startRelatedFetch(token, initialShId)
        }
        if (needsMetaFetch) {
            fetchAndApplyDetailMetadata(token, release, forceOverwrite = false, checkStaleAl = suspectAlMeta)
        }

        updatePlayerUi()
        updateDetailControls()
    }

    private fun startCommentsFetch(token: Long, releaseKey: String) {
        commentsLoading = true
        renderCommentsSection()
        val sessSnap = session
        bgPool.execute {
            val res = FirebaseClient.fetchReleaseComments(sessSnap, releaseKey)
            mainHandler.post {
                if (currentDetailToken != token || currentCommentsReleaseKey != releaseKey) return@post
                commentsLoading = false
                when (res) {
                    is ApiResult.Ok -> {
                        res.value.first?.let { s ->
                            session = s
                            FirebaseClient.saveSession(this, s)
                        }
                        commentsList = res.value.second
                        if (::commentsStatusTv.isInitialized) commentsStatusTv.visibility = View.GONE
                    }
                    is ApiResult.Err -> {
                        if (::commentsStatusTv.isInitialized) {
                            commentsStatusTv.text = res.message
                            commentsStatusTv.setTextColor(Color.parseColor("#F87171"))
                            commentsStatusTv.visibility = View.VISIBLE
                        }
                    }
                }
                renderCommentsSection()
            }
        }
    }

    private fun postCurrentReleaseComment() {
        val s = session ?: run { showToast("Войдите в аккаунт"); return }
        val key = currentCommentsReleaseKey ?: return
        if (commentsPosting) return
        val txt = commentsInputEt.text.toString().trim()
        if (txt.isEmpty()) return
        val token = currentDetailToken
        commentsPosting = true
        bgPool.execute {
            val res = FirebaseClient.postReleaseComment(s, userProfile, key, txt)
            mainHandler.post {
                if (currentDetailToken != token || currentCommentsReleaseKey != key) return@post
                commentsPosting = false
                when (res) {
                    is ApiResult.Ok -> {
                        session = res.value.first
                        FirebaseClient.saveSession(this, res.value.first)
                        commentsInputEt.setText("")
                        commentsList = listOf(res.value.second) + commentsList
                        if (::commentsStatusTv.isInitialized) commentsStatusTv.visibility = View.GONE
                        renderCommentsSection()
                    }
                    is ApiResult.Err -> {
                        showToast(res.message)
                    }
                }
            }
        }
    }

    private fun renderCommentsSection() {
        if (!::commentsSection.isInitialized) return
        val key = currentCommentsReleaseKey
        if (key == null) {
            commentsSection.visibility = View.GONE
            return
        }
        commentsSection.visibility = View.VISIBLE
        commentsTitleTv.text = I18n.t("💬 Комментарии к этому сезону (${commentsList.size})")
        val loggedIn = session != null
        commentsInputRow.visibility = if (loggedIn) View.VISIBLE else View.GONE
        commentsGuestTv.visibility = if (loggedIn) View.GONE else View.VISIBLE
        commentsListContainer.removeAllViews()
        if (commentsLoading && commentsList.isEmpty()) {
            commentsListContainer.addView(TextView(this).apply {
                text = I18n.t("Загрузка комментариев...")
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
            })
            return
        }
        if (commentsList.isEmpty()) {
            commentsListContainer.addView(TextView(this).apply {
                text = I18n.t("Комментариев пока нет. Будьте первым!")
                textSize = 12f
                setTextColor(Color.parseColor("#8A98B4"))
            })
            return
        }
        val myUid = session?.userId.orEmpty()
        val amAdmin = FirebaseClient.isAdminEmail(session?.email)
        val fmt = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())
        for (c in commentsList) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg(Color.parseColor("#141B2D"), 10, Color.parseColor("#243150"))
                setPadding(dp(10), dp(7), dp(10), dp(7))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            }
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val crown = if (c.authorPremium) " 👑" else ""
            top.addView(TextView(this).apply {
                text = "${c.authorName}$crown"
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#F0F6FF"))
            })
            if (c.createdAt > 0L) {
                top.addView(TextView(this).apply {
                    text = "  ${fmt.format(Date(normalizeTimestampMs(c.createdAt)))}"
                    textSize = 10.5f
                    setTextColor(Color.parseColor("#7E8DA8"))
                })
            }
            top.addView(View(this), LinearLayout.LayoutParams(0, 0, 1f))
            if (myUid.isNotEmpty() && (c.authorUid == myUid || amAdmin)) {
                val cid = c.id
                val token = currentDetailToken
                top.addView(TextView(this).apply {
                    text = "🗑"
                    textSize = 13f
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                    setOnClickListener {
                        val s = session ?: return@setOnClickListener
                        bgPool.execute {
                            val delRes = FirebaseClient.deleteReleaseComment(s, key, cid)
                            mainHandler.post {
                                if (currentDetailToken != token || currentCommentsReleaseKey != key) return@post
                                when (delRes) {
                                    is ApiResult.Ok -> {
                                        session = delRes.value
                                        FirebaseClient.saveSession(this@MainActivity, delRes.value)
                                        commentsList = commentsList.filterNot { it.id == cid }
                                        renderCommentsSection()
                                    }
                                    is ApiResult.Err -> showToast(delRes.message)
                                }
                            }
                        }
                    }
                })
            }
            card.addView(top)
            card.addView(TextView(this).apply {
                text = c.text
                textSize = 12.5f
                setTextColor(Color.parseColor("#D6E0EE"))
                setPadding(0, dp(3), 0, 0)
            })
            commentsListContainer.addView(card)
        }
    }

    private fun startRelatedFetch(token: Long, shikimoriId: Long) {
        relatedSection.visibility = View.VISIBLE
        relatedStatusTv.visibility = View.VISIBLE
        relatedStatusTv.text = I18n.t("Загрузка хронологии...")
        relatedContainer.removeAllViews()

        bgPool.execute {
            val res = AnimeApi.fetchShikimoriRelated(shikimoriId)
            mainHandler.post {
                if (token != currentDetailToken) return@post
                relatedStatusTv.visibility = View.GONE
                when (res) {
                    is ApiResult.Ok -> renderRelatedStrip(res.value)
                    is ApiResult.Err -> relatedSection.visibility = View.GONE
                }
            }
        }
    }

    private fun renderRelatedStrip(items: List<RelatedAnime>) {
        relatedContainer.removeAllViews()
        if (items.isEmpty()) {
            relatedSection.visibility = View.GONE
            return
        }
        relatedSection.visibility = View.VISIBLE
        for (item in items) {
            val idx = findWatchedIndex(item.release)
            val libStatus = if (idx >= 0) normalizeStatus(watched[idx].status) else null
            val borderHex = if (libStatus != null) "#00E5FF" else "#303A54"

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBg(Color.parseColor("#141926"), 8, Color.parseColor(borderHex))
                setPadding(dp(8), dp(7), dp(10), dp(7))
                layoutParams = LinearLayout.LayoutParams(dp(220), dp(76)).apply {
                    marginEnd = dp(8)
                    gravity = Gravity.CENTER_VERTICAL
                }
                setOnClickListener { openDetail(item.release) }
            }
            val thumb = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = roundedBg(Color.parseColor("#10141E"), 4)
                clipToOutline = true
                outlineProvider = ViewOutlineProvider.BACKGROUND
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(60)).apply { marginEnd = dp(8) }
            }
            ImageLoader.loadInto(
                this,
                item.release.thumbUrl ?: item.release.posterUrl,
                thumb,
                160,
                shikimoriId = item.release.effectiveShikimoriId(),
                isThumb = true,
                fallbackUrl = item.release.posterUrl,
                title = item.release.displayTitle(),
                englishTitle = item.release.englishTitle,
                year = item.release.year
            )
            val subParts = listOfNotNull(
                item.release.year?.toString(),
                libStatus?.let { statusLabel(it) }
            )
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(TextView(this).apply {
                text = item.relationLabel
                textSize = 10.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#D580FF"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            col.addView(TextView(this).apply {
                text = item.release.displayTitle()
                textSize = 12f
                setTextColor(Color.parseColor("#EAF0FA"))
                maxLines = if (subParts.isEmpty()) 2 else 1
                ellipsize = TextUtils.TruncateAt.END
            })
            if (subParts.isNotEmpty()) {
                col.addView(TextView(this).apply {
                    text = subParts.joinToString(" • ")
                    textSize = 10.5f
                    setTextColor(Color.parseColor("#00E5FF"))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
            }
            card.addView(thumb)
            card.addView(col)
            relatedContainer.addView(card)
        }
    }

    private fun updateTrailerButton(release: AnimeRelease?) {
        val hasTrailer = release != null && (!release.trailerUrl.isNullOrBlank() || !release.trailerWatchUrl.isNullOrBlank())
        detailTrailerBtn.visibility = if (hasTrailer) View.VISIBLE else View.GONE
    }

    private fun openCurrentTrailer() {
        val rel = currentDetail ?: return
        val embedUrl = rel.trailerUrl?.takeIf { it.isNotBlank() } ?: rel.trailerWatchUrl?.takeIf { it.isNotBlank() } ?: return
        val watchUrl = rel.trailerWatchUrl?.takeIf { it.isNotBlank() } ?: embedUrl
        val qEmbed = JSONObject.quote(embedUrl)
        val qWatch = JSONObject.quote(watchUrl)
        detailWebView.evaluateJavascript("window.__lainyOpenTrailer && window.__lainyOpenTrailer($qEmbed, $qWatch);", null)
        detailView.post {
            detailView.smoothScrollTo(0, playerContainer.top)
        }
    }

    private fun forceRefreshCurrentDetail() {
        val active = currentDetail ?: return
        val initialVal = active.effectiveShikimoriId()?.let { "https://shikimori.io/animes/$it" }
            ?: active.displayTitle()

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        layout.addView(TextView(this).apply {
            text = I18n.tr("Вставьте ссылку на Shikimori, ID (например 51716) или уточните название:", "Paste a Shikimori link, ID (e.g. 51716), or refine the title:")
            textSize = 12.5f
            setTextColor(Color.parseColor("#C8D4E8"))
            setPadding(0, 0, 0, dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })
        val inputEdit = EditText(this).apply {
            setText(initialVal)
            setSelection(initialVal.length)
            hint = "https://shikimori.io/animes/51716-... или 51716"
            setTextColor(Color.parseColor("#F0F4FA"))
            setHintTextColor(Color.parseColor("#78808E"))
            background = roundedBg(Color.parseColor("#11141B"), 8, Color.parseColor("#384154"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        layout.addView(inputEdit)

        val dialog = AlertDialog.Builder(this)
            .setTitle(I18n.tr("↻ Обновить данные / Привязать Shikimori", "↻ Refresh data / Link Shikimori"))
            .setView(layout)
            .setPositiveButton(I18n.tr("Привязать и обновить", "Link & refresh")) { _, _ ->
                runForcedMetadataRefresh(active, inputEdit.text.toString().trim().takeIf { it.isNotEmpty() })
            }
            .setNeutralButton(I18n.tr("Автообновление", "Auto-update")) { _, _ ->
                runForcedMetadataRefresh(active, null)
            }
            .setNegativeButton(I18n.t("Отмена"), null)
            .create()
        styleAlertDialog(dialog)
        dialog.show()
    }

    private fun runForcedMetadataRefresh(active: AnimeRelease, overrideInput: String?) {
        val token = currentDetailToken
        detailRefreshBtn.isEnabled = false
        detailRefreshBtn.text = I18n.t("↻ Обновление...")
        isMetaFetching = true
        val oldShId = active.effectiveShikimoriId()
        ImageLoader.invalidate(this, active.posterUrl, oldShId)
        ImageLoader.invalidate(this, active.thumbUrl, oldShId)
        kodikCatalog = null
        liveKodikTranslations = emptyList()
        kodikError = null
        kodikLoading = true
        updatePlayerUi()
        fetchAndApplyDetailMetadata(
            token,
            active,
            forceOverwrite = true,
            checkStaleAl = false,
            overrideInput = overrideInput
        )
    }

    private fun fetchAndApplyDetailMetadata(
        token: Long,
        release: AnimeRelease,
        forceOverwrite: Boolean,
        checkStaleAl: Boolean,
        overrideInput: String? = null
    ) {
        val targetTitleKey = Storage.normalizeTitleKey(release.displayTitle())
        val targetId = release.id
        val targetSource = release.source
        val initialShId = release.effectiveShikimoriId()

        bgPool.execute {
            val meta = if (!overrideInput.isNullOrBlank()) {
                when (val lookup = AnimeApi.parseDirectLookup(overrideInput)) {
                    is DirectLookup.ShikimoriId -> AnimeApi.fetchShikimoriDetails(lookup.id)?.copy(fromShikimori = true)
                    else -> AnimeApi.fetchMetadata(
                        title = overrideInput,
                        englishTitle = null,
                        source = AnimeSource.AniLiberty,
                        id = 0L,
                        existingShikimoriId = null,
                        checkStaleAniLiberty = false
                    )
                }
            } else {
                AnimeApi.fetchMetadata(
                    title = release.displayTitle(),
                    englishTitle = release.englishTitle,
                    source = targetSource,
                    id = targetId,
                    existingShikimoriId = initialShId,
                    checkStaleAniLiberty = checkStaleAl,
                    expectedYear = release.year
                )
            }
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
                            val validMetaShId = meta.shikimoriId?.takeIf { it > 0L }
                            val nextShId = if (forceOverwrite) (validMetaShId ?: w.shikimoriId?.takeIf { it > 0L }) else (w.shikimoriId?.takeIf { it > 0L } ?: validMetaShId)
                            val nextId = if (w.id > 0L) w.id else (nextShId ?: 0L)
                            val nextSource = if (w.id <= 0L && nextShId != null) AnimeSource.Shikimori else w.source
                            val nextEp = if (forceOverwrite) (meta.episodesTotal ?: w.episodesTotal) else (w.episodesTotal ?: meta.episodesTotal)
                            val nextTotalEp = maxOf(w.totalEpisodes, nextEp ?: 0)
                            val nextYear = if (forceOverwrite) (meta.year ?: w.year) else (w.year ?: meta.year)
                            val nextType = if (forceOverwrite) (meta.releaseType ?: w.releaseType) else (w.releaseType ?: meta.releaseType)
                            val nextAge = if (forceOverwrite) (meta.ageRating ?: w.ageRating) else (w.ageRating ?: meta.ageRating)
                            val nextGenres = if (forceOverwrite && meta.genres.isNotEmpty()) meta.genres else if (w.genres.isNotEmpty()) w.genres else meta.genres
                            if (nextId != w.id || nextSource != w.source ||
                                nextPoster != w.posterUrl || nextThumb != w.thumbUrl ||
                                nextShId != w.shikimoriId ||
                                nextEp != w.episodesTotal || nextTotalEp != w.totalEpisodes ||
                                nextYear != w.year || nextType != w.releaseType || nextGenres != w.genres
                            ) {
                                val updatedW = w.copy(
                                    id = nextId,
                                    source = nextSource,
                                    posterUrl = nextPoster,
                                    thumbUrl = nextThumb,
                                    description = null,
                                    shikimoriId = nextShId,
                                    episodesTotal = nextEp,
                                    totalEpisodes = nextTotalEp,
                                    year = nextYear,
                                    releaseType = nextType,
                                    ageRating = nextAge,
                                    genres = nextGenres
                                )
                                watched[i] = updatedW
                                if (updatedW.currentEpisode > 0 && updatedW.effectivePositionSec() > 0) {
                                    val newKey = Storage.playbackTimecodeKey(updatedW.id, updatedW.source, updatedW.shikimoriId, updatedW.title)
                                    Storage.saveLocalPlaybackTimecode(
                                        this,
                                        newKey,
                                        updatedW.currentEpisode,
                                        updatedW.effectivePositionSec(),
                                        updatedW.durationSec,
                                        updatedW.lastWatchedAt
                                    )
                                }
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
                detailRefreshBtn.text = I18n.t("↻ Обновить данные")

                val active = currentDetail ?: return@post
                if (meta != null) {
                    val replaceAl = forceOverwrite || (meta.fromShikimori && meta.replaceExistingMeta)
                    val resolvedActiveShId = if (forceOverwrite) {
                        meta.shikimoriId?.takeIf { it > 0L } ?: active.shikimoriId?.takeIf { it > 0L }
                    } else {
                        active.shikimoriId?.takeIf { it > 0L } ?: meta.shikimoriId?.takeIf { it > 0L }
                    }
                    val resolvedActiveId = if (active.id > 0L) active.id else (resolvedActiveShId ?: 0L)
                    val resolvedActiveSource = if (active.id <= 0L && resolvedActiveShId != null) AnimeSource.Shikimori else active.source
                    val updatedRelease = active.copy(
                        id = resolvedActiveId,
                        source = resolvedActiveSource,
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
                        shikimoriId = resolvedActiveShId,
                        episodesTotal = if (forceOverwrite) (meta.episodesTotal ?: active.episodesTotal) else (active.episodesTotal ?: meta.episodesTotal),
                        year = if (forceOverwrite) (meta.year ?: active.year) else (active.year ?: meta.year),
                        releaseType = if (forceOverwrite) (meta.releaseType ?: active.releaseType) else (active.releaseType ?: meta.releaseType),
                        ageRating = if (forceOverwrite) (meta.ageRating ?: active.ageRating) else (active.ageRating ?: meta.ageRating),
                        genres = if (forceOverwrite && meta.genres.isNotEmpty()) meta.genres else if (active.genres.isNotEmpty()) active.genres else meta.genres,
                        trailerUrl = if (forceOverwrite) (meta.trailerUrl ?: active.trailerUrl) else (active.trailerUrl ?: meta.trailerUrl),
                        trailerWatchUrl = if (forceOverwrite) (meta.trailerWatchUrl ?: active.trailerWatchUrl) else (active.trailerWatchUrl ?: meta.trailerWatchUrl)
                    )
                    currentDetail = updatedRelease
                    if (lastPlayerEp > 0 && lastPlayerPosSec > 0) {
                        val keyAfterMeta = Storage.playbackTimecodeKey(
                            updatedRelease.id,
                            updatedRelease.source,
                            updatedRelease.effectiveShikimoriId(),
                            updatedRelease.displayTitle()
                        )
                        Storage.saveLocalPlaybackTimecode(
                            this,
                            keyAfterMeta,
                            lastPlayerEp,
                            lastPlayerPosSec,
                            lastPlayerDurSec,
                            nowUnix()
                        )
                    }
                    if (!playerSourceUserSetInSession) {
                        restorePlayerSourceForRelease(updatedRelease)
                    } else {
                        val srcKeysAfterMeta = collectPlayerSourceKeys(updatedRelease)
                        Storage.saveLocalPlayerSource(
                            this,
                            srcKeysAfterMeta,
                            restoredPlayerSource,
                            restoredPreferredDub,
                            restoredTranslationId,
                            nowUnix()
                        )
                    }
                    updateTrailerButton(updatedRelease)
                    if (forceOverwrite || updatedRelease.posterUrl != active.posterUrl || updatedRelease.posterUrl.isNullOrBlank()) {
                        ImageLoader.loadInto(
                            this,
                            updatedRelease.posterUrl ?: updatedRelease.thumbUrl,
                            detailPoster,
                            500,
                            shikimoriId = updatedRelease.effectiveShikimoriId(),
                            isThumb = false,
                            forceRefresh = forceOverwrite,
                            fallbackUrl = updatedRelease.thumbUrl ?: updatedRelease.posterUrl,
                            title = updatedRelease.displayTitle(),
                            englishTitle = updatedRelease.englishTitle,
                            year = updatedRelease.year
                        )
                    }
                    renderDetailMeta(updatedRelease)
                    detailDesc.text = updatedRelease.description?.takeIf { it.isNotBlank() }
                        ?: I18n.t("Описание отсутствует.")
                    if (forceOverwrite) {
                        showToast("Данные тайтла обновлены")
                    }

                    val shId = updatedRelease.effectiveShikimoriId()
                    if (shId != null && (forceOverwrite || (!kodikLoading && kodikCatalog == null && kodikError == null))) {
                        startKodikCatalogFetch(token, shId, updatedRelease.englishTitle, updatedRelease.displayTitle(), updatedRelease.year, forceRefresh = forceOverwrite)
                    } else {
                        if (forceOverwrite) kodikLoading = false
                        updatePlayerUi()
                    }
                    if (shId != null && (forceOverwrite || relatedContainer.childCount == 0)) {
                        startRelatedFetch(token, shId)
                    }
                    val newCommentKey = FirebaseClient.releaseCommentKey(updatedRelease)
                    if (newCommentKey != currentCommentsReleaseKey) {
                        currentCommentsReleaseKey = newCommentKey
                        commentsList = emptyList()
                        renderCommentsSection()
                        if (newCommentKey != null) {
                            startCommentsFetch(token, newCommentKey)
                        }
                    }
                } else {
                    if (forceOverwrite) {
                        kodikLoading = false
                        showToast("Не удалось обновить данные")
                    }
                    if (active.description.isNullOrBlank()) {
                        detailDesc.text = I18n.t("Описание отсутствует.")
                    }
                    updatePlayerUi()
                }
            }
        }
    }

    private fun renderDetailMeta(release: AnimeRelease) {
        detailChipsRow.removeAllViews()
        addInfoChip(release.source.badge, isAccent = true)
        release.year?.let { addInfoChip(if (I18n.isEn()) "$it" else "$it г.") }
        release.releaseType?.let { addInfoChip(it) }
        release.episodesTotal?.let { addInfoChip(if (I18n.isEn()) "$it ep." else "$it эп.") }
        release.ageRating?.let { addInfoChip(it) }

        if (release.genres.isNotEmpty()) {
            detailGenresText.visibility = View.VISIBLE
            detailGenresText.text = if (I18n.isEn()) "Genres: ${release.genres.joinToString(", ") { I18n.translateGenre(it) }}" else "Жанры: ${release.genres.joinToString(", ")}"
        } else {
            detailGenresText.visibility = View.GONE
        }
    }

    private fun startKodikCatalogFetch(
        token: Long,
        shikimoriId: Long,
        titleOrig: String? = null,
        titleRu: String? = null,
        year: Int? = null,
        forceRefresh: Boolean = false
    ) {
        if (!forceRefresh) {
            val cached = kodikCatalogCache[shikimoriId]
            if (cached != null) {
                kodikLoading = false
                kodikError = null
                kodikCatalog = cached
                updatePlayerUi()
                return
            }
        } else {
            kodikCatalogCache.remove(shikimoriId)
        }
        kodikLoading = true
        kodikError = null
        kodikCatalog = null
        liveKodikTranslations = emptyList()
        updatePlayerUi()

        bgPool.execute {
            val res = AnimeApi.fetchKodikCatalog(shikimoriId, titleOrig, titleRu, year)
            mainHandler.post {
                if (token != currentDetailToken) return@post
                kodikLoading = false
                when (res) {
                    is ApiResult.Ok -> {
                        val isDirectResolved = !res.value.browserUrl.contains(AnimeApi.KODIK_WIDGET_HOST, ignoreCase = true)
                        if (isDirectResolved) {
                            kodikCatalogCache[shikimoriId] = res.value
                        }
                        kodikCatalog = res.value
                        kodikError = null
                    }
                    is ApiResult.Err -> {
                        kodikCatalog = null
        liveKodikTranslations = emptyList()
                        kodikError = res.message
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

    private fun updateBrowserButtonVisibility() {
        val fallback = currentBrowserUrl ?: currentDetail?.effectiveShikimoriId()?.let {
            kodikCatalog?.browserUrl ?: AnimeApi.kodikWidgetUrl(it)
        }
        playerOpenBrowserBtn.visibility = if (!fallback.isNullOrBlank()) View.VISIBLE else View.GONE
    }

    private fun buildUnifiedPlayerStateJson(): String {
        val shId = currentDetail?.effectiveShikimoriId()
        val watchedEntry = currentDetail?.let { rel ->
            val idx = findWatchedIndex(rel)
            if (idx >= 0) watched[idx] else null
        }
        val preferredDub = watchedEntry?.preferredDub ?: ""
        val watchedPlayerSource = watchedEntry?.playerSource ?: ""
        val watchedTranslationId = watchedEntry?.translationId?.trim().orEmpty()
        val alArr = JSONArray()
        for ((idx, ep) in alEpisodes.withIndex()) {
            val ord = ep.ordinal?.let { Math.round(it).toInt().coerceAtLeast(1) } ?: (idx + 1)
            val label = ep.ordinal?.let { o ->
                val r = Math.round(o)
                if (Math.abs(o - r) < 0.01) r.toString() else o.toString()
            } ?: (idx + 1).toString()
            alArr.put(
                JSONObject().apply {
                    put("ordinal", ord)
                    put("label", label)
                    put("hls1080", ep.hls1080 ?: JSONObject.NULL)
                    put("hls720", ep.hls720 ?: JSONObject.NULL)
                    put("hls480", ep.hls480 ?: JSONObject.NULL)
                    put("openingStart", ep.openingStart ?: JSONObject.NULL)
                    put("openingStop", ep.openingStop ?: JSONObject.NULL)
                    put("endingStart", ep.endingStart ?: JSONObject.NULL)
                    put("endingStop", ep.endingStop ?: JSONObject.NULL)
                    put("duration", ep.durationSec ?: JSONObject.NULL)
                    val skipsObj = JSONObject()
                    if (ep.openingStart != null && ep.openingStop != null && ep.openingStop > ep.openingStart) {
                        skipsObj.put("opening", JSONArray().put(ep.openingStart).put(ep.openingStop))
                    }
                    if (ep.endingStart != null && ep.endingStop != null && ep.endingStop > ep.endingStart) {
                        skipsObj.put("ending", JSONArray().put(ep.endingStart).put(ep.endingStop))
                    }
                    put("skips", skipsObj)
                }
            )
        }

        val kodikArr = JSONArray()
        kodikCatalog?.translations?.forEach { tr ->
            kodikArr.put(
                JSONObject().apply {
                    put("title", tr.title)
                    put("embedUrl", tr.embedUrl)
                    put("translationId", tr.translationId ?: JSONObject.NULL)
                    put("episodesCount", tr.episodesCount)
                    put("isSubtitles", tr.isSubtitles)
                    put("isMovie", tr.isMovie)
                    put("isFallbackFindPlayer", tr.isFallbackFindPlayer)
                    put("season", tr.season.coerceAtLeast(1))
                    if (tr.episodeUrls.isNotEmpty()) {
                        val epUrlsObj = JSONObject()
                        tr.episodeUrls.forEach { (epNum, epUrl) ->
                            epUrlsObj.put(epNum.toString(), epUrl)
                        }
                        put("episodeUrls", epUrlsObj)
                    }
                }
            )
        }

        val isLoadingKodik = if (shId != null) {
            kodikLoading || (kodikCatalog == null && kodikError == null)
        } else {
            isMetaFetching
        }
        val effectiveKodikErr = when {
            shId != null -> kodikError
            isMetaFetching -> null
            else -> I18n.t("Shikimori ID не найден")
        }
        val browserUrl = kodikCatalog?.browserUrl
            ?: shId?.let { AnimeApi.kodikWidgetUrl(it) }

        val watchedEpsArr = JSONArray()
        val detailEpisodesTotal: Int = currentDetail?.episodesTotal ?: 0
        val kodikEpisodesMax: Int = kodikCatalog?.translations?.maxOfOrNull { it.episodesCount } ?: 0
        var knownTotalEps: Int = maxOf(
            detailEpisodesTotal,
            alEpisodes.size,
            kodikEpisodesMax
        )
        currentDetail?.let { rel ->
            val idx = findWatchedIndex(rel)
            if (idx >= 0) {
                watched[idx].watchedEpisodes.forEach { watchedEpsArr.put(it) }
                knownTotalEps = maxOf(
                    knownTotalEps,
                    watched[idx].effectiveTotalEpisodes(),
                    watched[idx].knownReleasedEpisodes
                )
            }
        }

        val watchedIsKodik = Storage.normalizePlayerSource(watchedPlayerSource) == Storage.PLAYER_SOURCE_KODIK
        val effectivePreferredDub = when {
            restoredPreferredDub.isNotEmpty() -> restoredPreferredDub
            restoredPlayerSource == Storage.PLAYER_SOURCE_KODIK &&
                !Storage.isGenericKodikDubLabel(preferredDub) &&
                (watchedIsKodik || !Storage.isAniLibriaDubLabel(preferredDub)) -> preferredDub
            else -> ""
        }
        val effectivePreferredTrId = when {
            restoredTranslationId.isNotEmpty() -> restoredTranslationId
            restoredPlayerSource == Storage.PLAYER_SOURCE_KODIK && watchedTranslationId.isNotEmpty() -> watchedTranslationId
            else -> ""
        }

        val effectivePremium = isUserPremium(
            isPremium = userProfile.isPremium,
            permanent = userProfile.permanent,
            tier = userProfile.tier,
            expiresAtRaw = userProfile.expiresAt
        )
        return JSONObject().apply {
            put("token", currentDetailToken)
            put("animeId", effectiveCurrentAnimeId())
            put("shikimoriId", shId ?: JSONObject.NULL)
            put("initialEpisode", (pendingResumeEpisode ?: 1).coerceAtLeast(1))
            put("initialTimeSec", pendingResumeSec.coerceAtLeast(0))
            put("episodesTotal", knownTotalEps)
            put("preferredSource", restoredPlayerSource)
            put("preferredDub", effectivePreferredDub)
            put("preferredTranslationId", effectivePreferredTrId)
            put("loadingAl", alEpisodesLoading)
            put("loadingKodik", isLoadingKodik)
            put("kodikError", effectiveKodikErr ?: JSONObject.NULL)
            put("kodikBrowserUrl", browserUrl ?: JSONObject.NULL)
            put("alEpisodes", alArr)
            put("kodikTranslations", kodikArr)
            put("premium", effectivePremium)
            put("adsAllowed", profileLoadedFromCloud && !effectivePremium)
            put("vastUrl", PLAYER_VAST_TAG_URL)
            put("watchedEpisodes", watchedEpsArr)
            put("lang", I18n.lang())
        }.toString()
    }

    private fun pushSourcesToWebView() {
        val json = buildUnifiedPlayerStateJson()
        detailWebView.evaluateJavascript(
            "window.__lainyUpdateSources && window.__lainyUpdateSources($json);",
            null
        )
    }

    private fun updatePlayerUi() {
        if (currentDetail == null) return
        if (currentBrowserUrl == null) {
            currentBrowserUrl = kodikCatalog?.browserUrl
                ?: currentDetail?.effectiveShikimoriId()?.let { AnimeApi.kodikWidgetUrl(it) }
        }
        updateBrowserButtonVisibility()

        if (playerPageTokenLoaded != currentDetailToken) {
            playerPageTokenLoaded = currentDetailToken
            val stateJson = buildUnifiedPlayerStateJson()
            Log.i(
                "LainyPlayer",
                "loadPlayerShell token=$currentDetailToken shiki=${currentDetail?.effectiveShikimoriId()} ep=${pendingResumeEpisode ?: 1} seekSec=$pendingResumeSec kodikLoading=$kodikLoading kodikCount=${kodikCatalog?.translations?.size ?: 0}"
            )
            detailWebView.onResume()
            detailWebView.loadDataWithBaseURL(
                "https://shikimori.io/",
                buildUnifiedPlayerHtml(stateJson),
                "text/html",
                "UTF-8",
                "https://shikimori.io/"
            )
        } else {
            pushSourcesToWebView()
        }
    }

    private fun buildUnifiedPlayerHtml(initialStateJson: String): String {
        val safeJson = initialStateJson.replace("</", "<\\/")
        return """<!DOCTYPE html>
<html lang="ru">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
<meta name="referrer" content="origin" />
<style>
  * { box-sizing: border-box; }
  html, body {
    margin: 0; padding: 0; width: 100%; height: 100%;
    background: #080A0F; color: #EEF3FF; overflow: hidden !important;
    overscroll-behavior: none; touch-action: manipulation;
    font-family: sans-serif;
  }
  .shell { display: flex; flex-direction: column; width: 100%; height: 100%; background: #080A0F; overflow: hidden !important; overscroll-behavior: none; }
  .picker-btn {
    background: #161D2E; color: #EAF1FF; border: 1px solid #2C3B5C; padding: 0 8px;
    display: inline-flex; align-items: center; gap: 4px; max-width: 175px; min-width: 78px;
    overflow: hidden; text-overflow: ellipsis; white-space: nowrap; cursor: pointer;
    height: 30px; border-radius: 6px; font-size: 12px; flex-shrink: 0; touch-action: manipulation;
  }
  .picker-btn:disabled { opacity: 0.5; }
  #topBar {
    position: relative; z-index: 10;
    height: 42px; flex: 0 0 42px; flex-shrink: 0; display: flex; flex-wrap: nowrap; align-items: center; gap: 5px;
    padding: 0 6px; background: #0E131F; border-bottom: 1px solid #1E2A44;
    overflow-x: auto; overflow-y: hidden; -webkit-overflow-scrolling: touch; scrollbar-width: none;
  }
  #topBar::-webkit-scrollbar { display: none; }
  select, button {
    height: 30px; border-radius: 6px; font-size: 12px; outline: none; font-family: inherit; flex-shrink: 0;
  }
  select {
    background: #161D2E; color: #EAF1FF; border: 1px solid #2C3B5C; padding: 0 6px;
  }
  #voiceSelect { flex: 0 0 auto; min-width: 110px; max-width: 175px; }
  #episodeSelect { min-width: 78px; max-width: 105px; }
  #qualitySelect { min-width: 62px; flex-shrink: 0; }
  #mirrorSelect { min-width: 112px; max-width: 158px; flex-shrink: 0; }
  .nav-btn {
    background: #161D2E; color: #CFE2FF; border: 1px solid #2C3B5C;
    padding: 0 8px; white-space: nowrap; flex-shrink: 0;
  }
  .nav-btn:disabled { opacity: 0.42; }
  #stage {
    position: relative; flex: 1 1 auto; min-width: 0; min-height: 0; width: 100%;
    background: #05070C; display: flex; align-items: center; justify-content: center; overflow: hidden;
  }
  #hlsVideo {
    position: absolute; inset: 0; width: 100%; height: 100%; max-width: 100%; max-height: 100%;
    background: #000; object-fit: contain; outline: none; display: none;
  }
  #kodikFrame {
    position: absolute; inset: 0; width: 100%; height: 100%; max-width: 100%; max-height: 100%;
    border: 0; display: none; background: #05070C;
  }
  #statusOverlay {
    position: absolute; inset: 0; z-index: 15; display: none;
    align-items: center; justify-content: center; flex-direction: column; gap: 10px;
    background: rgba(8, 10, 15, 0.9); padding: 14px; text-align: center;
  }
  .status-spinner {
    width: 28px; height: 28px; border-radius: 50%;
    border: 3px solid rgba(56, 189, 248, 0.24);
    border-top-color: #38BDF8;
    animation: lainySpin 0.85s linear infinite;
  }
  @keyframes lainySpin {
    from { transform: rotate(0deg); }
    to { transform: rotate(360deg); }
  }
  .status-text { font-size: 13px; color: #C7D4EC; line-height: 1.4; }
  .retry-btn {
    background: #142C3A; color: #00E5FF; border: 1px solid #00E5FF; padding: 0 12px; font-weight: 600;
  }
  #noticeBanner {
    position: absolute; top: 6px; left: 8px; right: 8px; z-index: 20; display: none;
    align-items: center; justify-content: space-between; gap: 8px;
    background: rgba(16, 26, 44, 0.94); border: 1px solid rgba(0, 229, 255, 0.55);
    color: #B8F6FF; border-radius: 6px; padding: 5px 10px; font-size: 11.5px;
  }
  #noticeClose { background: transparent; border: 0; color: #00E5FF; height: auto; padding: 0 4px; font-size: 13px; }
  .auto-op-btn {
    background: #161D2E; color: #9AB0D6; border: 1px solid #2C3B5C;
    padding: 0 7px; white-space: nowrap; flex-shrink: 0; font-size: 11px;
  }
  .auto-op-btn.active {
    background: #143648; color: #00E5FF; border-color: #00E5FF; font-weight: 700;
  }
  #timecodeBadge {
    display: inline-flex; align-items: center; height: 28px; padding: 0 7px; border-radius: 6px;
    background: #101626; border: 1px solid #263452; color: #7DD3FC;
    font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 11px; font-weight: 700;
    white-space: nowrap; flex-shrink: 0;
  }
  #skipSegmentBtn {
    position: absolute; right: 12px; bottom: 50px; z-index: 22; display: none;
    height: 34px; padding: 0 14px; border-radius: 10px;
    background: rgba(14, 24, 42, 0.72); color: #F0FAFF;
    backdrop-filter: blur(8px); -webkit-backdrop-filter: blur(8px);
    border: 1.5px solid rgba(56, 189, 248, 0.85); font-weight: 700; font-size: 12.5px;
    box-shadow: 0 4px 16px rgba(0, 0, 0, 0.45), 0 0 12px rgba(56, 189, 248, 0.32);
  }
  #nextEpOverlay {
    position: absolute; right: 10px; bottom: 48px; z-index: 23; display: none;
    align-items: center; gap: 8px; padding: 7px 10px; border-radius: 8px;
    background: rgba(12, 18, 32, 0.92); border: 1px solid rgba(213, 0, 249, 0.7);
    color: #EEF5FF; font-size: 12px;
  }
  #nextEpNowBtn {
    background: #2B1644; color: #F5C8FF; border: 1px solid #D500F9;
    padding: 0 8px; height: 26px; font-weight: 600;
  }
  #nextEpCancelBtn {
    background: #232A3D; color: #C7D4EC; border: 1px solid #445376;
    padding: 0 8px; height: 26px;
  }
  #trailerOverlay {
    position: absolute; inset: 0; z-index: 30; display: none;
    flex-direction: column; background: #05070C;
  }
  #trailerHeader {
    height: 36px; flex: 0 0 36px; display: flex; align-items: center; justify-content: space-between;
    padding: 0 8px; background: #121728; border-bottom: 1px solid #2B385A;
  }
  #trailerTitle { font-size: 12px; font-weight: 700; color: #F5C8FF; }
  #trailerFrame { flex: 1 1 auto; width: 100%; height: 100%; border: 0; background: #000; }
  #adOverlay {
    position: absolute; inset: 0; z-index: 40; display: none; background: #000;
    align-items: center; justify-content: center; flex-direction: column;
  }
  #adVideo { width: 100%; height: 100%; background: #000; object-fit: contain; }
  #adBadge {
    position: absolute; top: 8px; left: 8px; z-index: 42; padding: 2px 8px; border-radius: 6px;
    background: rgba(11, 15, 25, 0.85); color: #38BDF8; border: 1px solid #38BDF8; font-size: 11px; font-weight: 700;
  }
  #adSkipBtn {
    position: absolute; right: 10px; bottom: 12px; z-index: 42; height: 34px; padding: 0 14px; border-radius: 8px;
    background: rgba(18, 24, 41, 0.92); color: #EAF1FF; border: 1.5px solid #38BDF8; font-weight: 700; font-size: 12px;
  }
  #adSkipBtn:disabled { opacity: 0.6; color: #9AA5B8; border-color: #232E4A; }
  #adPromo {
    position: absolute; inset: 0; z-index: 41; display: none; flex-direction: column; align-items: center;
    justify-content: center; gap: 12px; padding: 16px; text-align: center;
    background: linear-gradient(135deg, #0B0F19, #1A1233);
  }
  #adPromoText { font-size: 14px; color: #C7D4EC; line-height: 1.4; }
  #adPromoBtn {
    height: 38px; padding: 0 16px; border: 0; border-radius: 10px; font-weight: 700; font-size: 13px; color: #0B0F19;
    background: linear-gradient(90deg, #38BDF8, #A855F7);
  }
</style>
<script src="https://cdn.jsdelivr.net/npm/hls.js@1.5.17/dist/hls.min.js" onerror="var s=document.createElement('script');s.src='https://unpkg.com/hls.js@1.5.17/dist/hls.min.js';document.head.appendChild(s);"></script>
</head>
<body>
<div class="shell">
  <div id="topBar">
    <button id="voicePickerBtn" class="picker-btn" type="button" tabindex="-1">Озвучка ▾</button>
    <select id="voiceSelect" title="Озвучка" style="display:none;" tabindex="-1"></select>
    <button id="prevEpBtn" class="nav-btn" type="button" tabindex="-1">← Пред.</button>
    <button id="episodePickerBtn" class="picker-btn" type="button" tabindex="-1">Серия 1 ▾</button>
    <select id="episodeSelect" title="Серия" style="display:none;" tabindex="-1"></select>
    <button id="nextEpBtn" class="nav-btn" type="button" tabindex="-1">След. →</button>
    <select id="qualitySelect" title="Качество" style="display:none;">
      <option value="1080">1080p</option>
      <option value="720">720p</option>
      <option value="480">480p</option>
    </select>
    <span id="timecodeBadge" title="Текущий таймкод">00:00:00 / 00:00:00</span>
    <button id="autoSkipOpBtn" class="auto-op-btn" type="button">Авто OP</button>
    <button id="autoNextEpBtn" class="auto-op-btn" type="button">Автопереход: ВКЛ</button>
    <button id="fsToggleBtn" class="nav-btn" type="button" title="Полный экран">⛶</button>
    <select id="mirrorSelect" title="Источник Kodik" style="display:none;">
      <option value="kodik.ydns.eu">Kodik: kodik.ydns.eu</option>
    </select>
  </div>
  <div id="stage">
    <video id="hlsVideo" controls playsinline></video>
    <iframe id="kodikFrame" allowfullscreen allow="autoplay; fullscreen; encrypted-media; picture-in-picture" referrerpolicy="origin"></iframe>
    <button id="skipSegmentBtn" type="button">Пропустить опенинг ⏭</button>
    <div id="nextEpOverlay">
      <span id="nextEpLabel">Следующая серия через 5...</span>
      <button id="nextEpNowBtn" type="button">Сейчас ⏭</button>
      <button id="nextEpCancelBtn" type="button">Отмена</button>
    </div>
    <div id="trailerOverlay">
      <div id="trailerHeader">
        <span id="trailerTitle">🎬 Трейлер</span>
        <div style="display:flex; gap:6px;">
          <button id="trailerExternalBtn" class="nav-btn" type="button">Браузер</button>
          <button id="trailerCloseBtn" class="nav-btn" type="button">✕ Закрыть</button>
        </div>
      </div>
      <iframe id="trailerFrame" allowfullscreen allow="autoplay; fullscreen; encrypted-media; picture-in-picture" referrerpolicy="strict-origin-when-cross-origin"></iframe>
    </div>
    <div id="adOverlay">
      <div id="adPromo" style="display:flex;">
        <div id="adPromoText">Подготовка плеера...</div>
      </div>
      <div id="adFooterBar" style="position:absolute;left:0;right:0;bottom:0;z-index:43;height:40px;display:flex;align-items:center;justify-content:space-between;gap:8px;padding:0 10px;background:#0e131f;border-top:1px solid #1e2a44;">
        <span id="adTimerText" style="font-size:11.5px;color:#b8d4f5;font-weight:600;">Загрузка рекламы Яндекс...</span>
        <button id="adPromoBtn" type="button" style="height:26px;padding:0 10px;border-radius:7px;font-size:11px;">Убрать рекламу с Premium</button>
      </div>
    </div>
    <div id="noticeBanner">
      <span id="noticeText"></span>
      <button id="noticeClose" type="button">✕</button>
    </div>
    <div id="statusOverlay">
      <div id="statusSpinner" class="status-spinner"></div>
      <div id="statusText" class="status-text">Загрузка плеера...</div>
      <button id="retryBtn" class="retry-btn" type="button" style="display:none;">Повторить</button>
    </div>
  </div>
</div>
<script>
  let state = $safeJson;
  const openedAtMs = Date.now();
  const topBar = document.getElementById('topBar');
  const voicePickerBtn = document.getElementById('voicePickerBtn');
  const voiceSelect = document.getElementById('voiceSelect');
  const episodePickerBtn = document.getElementById('episodePickerBtn');
  const episodeSelect = document.getElementById('episodeSelect');
  const prevEpBtn = document.getElementById('prevEpBtn');
  const nextEpBtn = document.getElementById('nextEpBtn');
  const qualitySelect = document.getElementById('qualitySelect');
  const timecodeBadge = document.getElementById('timecodeBadge');
  const autoSkipOpBtn = document.getElementById('autoSkipOpBtn');
  const autoNextEpBtn = document.getElementById('autoNextEpBtn');
  const fsToggleBtn = document.getElementById('fsToggleBtn');
  let lastSubframeUserPickAtMs = 0;
  let kodikAutoRestoredVoiceKey = '';
  let isWinFullscreen = false;
  window.__lainySetWinFullscreen = function(v) {
    isWinFullscreen = !!v;
    if (fsToggleBtn) fsToggleBtn.textContent = isWinFullscreen ? '⤢' : '⛶';
  };
  if (fsToggleBtn) {
    fsToggleBtn.addEventListener('click', () => {
      try { window.LainyPlayer?.toggleFullscreen(); } catch (_) {}
    });
  }
  function isEnUi() { return String(state && state.lang || '').toLowerCase() === 'en'; }
  function trUi(ru, en) { return isEnUi() ? en : ru; }
  function applyPlayerLang() {
    const en = isEnUi();
    if (voiceSelect) voiceSelect.title = en ? 'Audio' : 'Озвучка';
    if (voicePickerBtn) voicePickerBtn.title = en ? 'Audio' : 'Озвучка';
    if (prevEpBtn) prevEpBtn.textContent = en ? '← Prev' : '← Пред.';
    if (episodeSelect) episodeSelect.title = en ? 'Episode' : 'Серия';
    if (episodePickerBtn) episodePickerBtn.title = en ? 'Episode' : 'Серия';
    if (nextEpBtn) nextEpBtn.textContent = en ? 'Next →' : 'След. →';
    if (qualitySelect) qualitySelect.title = en ? 'Quality' : 'Качество';
    if (timecodeBadge) timecodeBadge.title = en ? 'Current timecode' : 'Текущий таймкод';
    if (fsToggleBtn) fsToggleBtn.title = en ? 'Fullscreen' : 'Полный экран';
    if (nextEpNowBtn) nextEpNowBtn.textContent = en ? 'Now ⏭' : 'Сейчас ⏭';
    if (nextEpCancelBtn) nextEpCancelBtn.textContent = en ? 'Cancel' : 'Отмена';
    const trTitle = document.getElementById('trailerTitle');
    if (trTitle) trTitle.textContent = en ? '🎬 Trailer' : '🎬 Трейлер';
    if (trailerExternalBtn) trailerExternalBtn.textContent = en ? 'Browser' : 'Браузер';
    if (trailerCloseBtn) trailerCloseBtn.textContent = en ? '✕ Close' : '✕ Закрыть';
    const adPromoBtn = document.getElementById('adPromoBtn');
    if (adPromoBtn) adPromoBtn.textContent = en ? 'Remove ads with Premium' : 'Убрать рекламу с Premium';
    if (retryBtn) retryBtn.textContent = en ? 'Retry' : 'Повторить';
  }
  const mirrorSelect = document.getElementById('mirrorSelect');
  const video = document.getElementById('hlsVideo');
  const kodikFrame = document.getElementById('kodikFrame');
  const skipSegmentBtn = document.getElementById('skipSegmentBtn');
  const nextEpOverlay = document.getElementById('nextEpOverlay');
  const nextEpLabel = document.getElementById('nextEpLabel');
  const nextEpNowBtn = document.getElementById('nextEpNowBtn');
  const nextEpCancelBtn = document.getElementById('nextEpCancelBtn');
  const trailerOverlay = document.getElementById('trailerOverlay');
  const trailerFrame = document.getElementById('trailerFrame');
  const trailerExternalBtn = document.getElementById('trailerExternalBtn');
  const trailerCloseBtn = document.getElementById('trailerCloseBtn');
  const statusOverlay = document.getElementById('statusOverlay');
  const statusSpinner = document.getElementById('statusSpinner');
  const statusText = document.getElementById('statusText');
  const retryBtn = document.getElementById('retryBtn');
  const noticeBanner = document.getElementById('noticeBanner');
  const noticeText = document.getElementById('noticeText');
  const noticeClose = document.getElementById('noticeClose');
  applyPlayerLang();

  const WATCHED_PROGRESS_THRESHOLD = 0.95;

  function parseTimeSec(raw) {
    if (raw === null || raw === undefined) return NaN;
    if (typeof raw === 'number') {
      return Number.isFinite(raw) && raw >= 0 ? raw : NaN;
    }
    if (typeof raw === 'string') {
      const s = raw.trim();
      if (!s) return NaN;
      if (/^\d+(\.\d+)?$/.test(s)) {
        const n = Number(s);
        return Number.isFinite(n) && n >= 0 ? n : NaN;
      }
      const parts = s.split(':').map(p => Number(p.trim()));
      if (parts.length === 3 && parts.every(n => Number.isFinite(n) && n >= 0)) {
        return parts[0] * 3600 + parts[1] * 60 + parts[2];
      }
      if (parts.length === 2 && parts.every(n => Number.isFinite(n) && n >= 0)) {
        return parts[0] * 60 + parts[1];
      }
      return NaN;
    }
    if (typeof raw === 'object') {
      const candidates = [raw.seconds, raw.time, raw.currentTime, raw.duration, raw.to, raw.end, raw.stop, raw.skip_to, raw.end_time, raw.value];
      for (let i = 0; i < candidates.length; i++) {
        const parsed = parseTimeSec(candidates[i]);
        if (Number.isFinite(parsed)) return parsed;
      }
    }
    return NaN;
  }

  function formatTimecode(totalSec) {
    const safe = Math.max(0, Math.floor(Number(totalSec) || 0));
    const h = Math.floor(safe / 3600);
    const m = Math.floor((safe % 3600) / 60);
    const s = safe % 60;
    const pad2 = n => (n < 10 ? '0' + n : String(n));
    return pad2(h) + ':' + pad2(m) + ':' + pad2(s);
  }

  function effectiveAnimeId() {
    const aid = Number(state.animeId) || 0;
    if (aid > 0) return aid;
    const shId = Number(state.shikimoriId) || 0;
    return shId > 0 ? shId : 0;
  }

  let voices = [];
  let activeVoiceId = null;
  let activeKind = null;
  let userSelectedVoice = false;
  let currentEpisode = Math.max(1, Number(state.initialEpisode) || 1);
  let initialResumeEp = currentEpisode;
  let pendingSeekSec = Math.max(0, Number(parseTimeSec(state.initialTimeSec)) || 0);
  let resumeSeekCompleted = pendingSeekSec <= 2;
  let selectedQuality = 1080;
  let hlsInstance = null;
  let lastProgressMs = 0;
  let lastKodikReportMs = 0;
  let lastKnownNonZeroEp = 0;
  let lastKnownNonZeroSec = 0;
  let lastKnownNonZeroDur = 0;
  let pendingAlSeekSec = 0;
  let playerClosingTeardown = false;
  let kodikLoadSeq = 0;
  let deferredPickTimer = null;
  let preferredWaitExpired = false;
  let noticeTimer = null;
  let activeStreamKey = '';
  let activeKodikSrc = '';
  let kodikCurrentTimeSec = 0;
  let kodikDurationSec = 0;
  let kodikActiveSeason = 1;
  let kodikActiveTranslationId = (String(state.preferredSource || '').toLowerCase() === 'kodik' && state.preferredTranslationId)
    ? String(state.preferredTranslationId).trim()
    : null;
  let kodikActiveTranslationTitle = (String(state.preferredSource || '').toLowerCase() === 'kodik' && state.preferredDub)
    ? String(state.preferredDub).trim()
    : '';
  let kodikActiveEmbedUrl = '';
  let kodikFallbackRedirected = false;
  let kodikEpSwitchRedirected = false;
  let kodikPinnedForEpSwitchUntilMs = 0;
  let kodikDiscoveredTranslations = [];
  let kodikReportedMaxEp = 0;
  let pendingKodikSeekSec = 0;
  let pendingKodikSeekAttempts = 0;
  let pendingKodikSeekSentAfterPlay = false;
  let kodikPlayStarted = false;
  let lastKodikSeekSentMs = 0;
  let pendingKodikAutoPlay = false;
  let kodikAdPlaying = false;
  let pendingKodikTargetEp = 0;
  let pendingKodikEpSwitchAttempts = 0;
  let kodikLoadedAtMs = 0;
  let kodikEpSwitchTimer = null;
  let kodikErrorFallbackTimer = null;
  const kodikCode4TriedAlForEp = Object.create(null);
  const kodikCode4TriedYdnsForEp = Object.create(null);
  let kodikEndedForEp = -1;
  let alEndedForEp = -1;

  function recordNonZeroProgress(ep, sec, dur) {
    const e = Math.floor(Number(ep) || 0);
    const s = Math.floor(Number(sec) || 0);
    const d = Math.floor(Number(dur) || 0);
    if (e <= 0 || s <= 0) return;
    if (lastKnownNonZeroEp !== e) {
      lastKnownNonZeroDur = 0;
    }
    lastKnownNonZeroEp = e;
    lastKnownNonZeroSec = s;
    if (d > 0) lastKnownNonZeroDur = d;
  }

  function clearNonZeroProgressCache() {
    lastKnownNonZeroEp = 0;
    lastKnownNonZeroSec = 0;
    lastKnownNonZeroDur = 0;
  }

  function sendProgressToBridge(ep, sec, dur, immediate, reason) {
    const e = Math.floor(Number(ep) || 0);
    const s = Math.floor(Number(sec) || 0);
    const d = Math.floor(Number(dur) || 0);
    if (e <= 0 || s <= 0) return false;
    const doImmediate = !!immediate;
    const r = String(reason || (doImmediate ? 'flush' : 'tick'));
    try {
      if (window.LainyPlayer && typeof window.LainyPlayer.onProgressWithReason === 'function') {
        window.LainyPlayer.onProgressWithReason(e, s, d, doImmediate, r);
        return true;
      }
      if (window.LainyPlayer && typeof window.LainyPlayer.onProgress === 'function') {
        window.LainyPlayer.onProgress(e, s, d, doImmediate);
        return true;
      }
    } catch (_) {}
    return false;
  }

  function captureLiveNonZeroProgress() {
    if (activeKind === 'al') {
      const t = Math.max(0, Math.floor(Number(video.currentTime) || 0));
      const d = Math.max(0, Math.floor(getVideoDurationSec()));
      if (pendingAlSeekSec > 0 && t < 15 && t < pendingAlSeekSec - 5) {
        return null;
      }
      if (t > 0) {
        recordNonZeroProgress(currentEpisode, t, d);
        return {
          ep: currentEpisode,
          sec: t,
          dur: d > 0 ? d : (lastKnownNonZeroEp === currentEpisode ? lastKnownNonZeroDur : 0)
        };
      }
      if (lastKnownNonZeroEp === currentEpisode && lastKnownNonZeroSec > 0) {
        return {
          ep: lastKnownNonZeroEp,
          sec: lastKnownNonZeroSec,
          dur: d > 0 ? d : lastKnownNonZeroDur
        };
      }
      return null;
    }
    if (activeKind === 'kodik') {
      const t = Math.max(0, Math.floor(kodikCurrentTimeSec || 0));
      const d = Math.max(0, Math.floor(kodikDurationSec || 0));
      if (pendingKodikSeekSec > 0 && t < 15 && t < pendingKodikSeekSec - 5) {
        return null;
      }
      if (t > 0) {
        recordNonZeroProgress(currentEpisode, t, d);
        return {
          ep: currentEpisode,
          sec: t,
          dur: d > 0 ? d : (lastKnownNonZeroEp === currentEpisode ? lastKnownNonZeroDur : 0)
        };
      }
      if (lastKnownNonZeroEp === currentEpisode && lastKnownNonZeroSec > 0) {
        return {
          ep: lastKnownNonZeroEp,
          sec: lastKnownNonZeroSec,
          dur: d > 0 ? d : lastKnownNonZeroDur
        };
      }
      return null;
    }
    if (lastKnownNonZeroEp === currentEpisode && lastKnownNonZeroSec > 0) {
      return {
        ep: lastKnownNonZeroEp,
        sec: lastKnownNonZeroSec,
        dur: lastKnownNonZeroDur
      };
    }
    return null;
  }
  const autoMarkedWatchedSet = new Set(Array.isArray(state.watchedEpisodes) ? state.watchedEpisodes.map(Number) : []);
  let autoSkipOp = false;
  try { autoSkipOp = localStorage.getItem('lainy_auto_skip_op') === '1'; } catch (_) {}
  let autoNextEp = true;
  try {
    const savedAutoNext = localStorage.getItem('lainy_auto_next_ep');
    if (savedAutoNext === '0') autoNextEp = false;
  } catch (_) {}
  const KODIK_MIRRORS = ['kodik.ydns.eu'];
  let activeKodikMirror = KODIK_MIRRORS[0];
  if (mirrorSelect) {
    mirrorSelect.value = activeKodikMirror;
  }

  function rewriteKodikMirror(rawUrl, _mirrorHost) {
    let s = (rawUrl || '').trim();
    if (!s) return '';
    if (s.indexOf('//') === 0) s = 'https:' + s;
    return s;
  }
  if (mirrorSelect) {
    mirrorSelect.addEventListener('change', () => {
      const picked = mirrorSelect.value;
      if (KODIK_MIRRORS.indexOf(picked) === -1) return;
      const liveSnap = captureLiveNonZeroProgress();
      if (liveSnap && liveSnap.sec > 0) {
        sendProgressToBridge(liveSnap.ep, liveSnap.sec, liveSnap.dur, true, 'switch_mirror');
      }
      const keepResumeSec = (liveSnap && liveSnap.sec > 0)
        ? liveSnap.sec
        : Math.max(0, Math.floor(pendingKodikSeekSec || pendingSeekSec || 0));
      activeKodikMirror = picked;
      try { localStorage.setItem('lainy_kodik_mirror', activeKodikMirror); } catch (_) {}
      showNotice(trUi('Зеркало Kodik: ', 'Kodik mirror: ') + activeKodikMirror);
      const v = voices.find(item => item.id === activeVoiceId);
      if (v && v.kind === 'kodik') {
        playKodik(v, true, { resumeTimeSec: keepResumeSec, autoPlay: true });
      }
    });
  }
  let autoSkippedOpEp = -1;
  let currentSkipTargetSec = null;
  let currentSkipFallbackCmd = null;
  const aniSkipCache = Object.create(null);

  function updateTimecodeBadge(sec, dur) {
    if (!timecodeBadge) return;
    const s = Math.max(0, Math.floor(Number(sec) || 0));
    const d = Math.max(0, Math.floor(Number(dur) || 0));
    timecodeBadge.textContent = d > 0
      ? (formatTimecode(s) + ' / ' + formatTimecode(d))
      : formatTimecode(s);
  }

  function getVideoDurationSec() {
    const d = Number(video.duration);
    if (Number.isFinite(d) && d > 0) return d;
    try {
      if (video.seekable && video.seekable.length > 0) {
        const sEnd = Number(video.seekable.end(video.seekable.length - 1));
        if (Number.isFinite(sEnd) && sEnd > 0) return sEnd;
      }
    } catch (_) {}
    const epObj = pickAlEpisodeObject(currentEpisode);
    const metaDur = epObj ? Number(epObj.duration) : 0;
    if (Number.isFinite(metaDur) && metaDur > 0) return metaDur;
    return 0;
  }

  function fetchAniSkipTimes(malId, epNum) {
    const mid = Number(malId);
    const ep = Number(epNum);
    if (!Number.isFinite(mid) || mid <= 0 || !Number.isFinite(ep) || ep <= 0) return;
    const key = mid + ':' + ep;
    if (aniSkipCache[key] !== undefined) return;
    aniSkipCache[key] = null;
    const url = 'https://api.aniskip.com/v2/skip-times/' + mid + '/' + ep + '?types=op&types=ed&episodeLength=0';
    fetch(url, { method: 'GET' })
      .then(resp => {
        if (!resp.ok) return null;
        return resp.json();
      })
      .then(data => {
        if (!data || !data.found || !Array.isArray(data.results)) return;
        const parsed = { opStart: null, opEnd: null, edStart: null, edEnd: null };
        for (const item of data.results) {
          const iv = item && item.interval;
          if (!iv) continue;
          const st = Number(iv.startTime);
          const en = Number(iv.endTime);
          if (!Number.isFinite(st) || !Number.isFinite(en) || en <= st + 2) continue;
          if (item.skipType === 'op' && parsed.opStart === null) {
            parsed.opStart = st;
            parsed.opEnd = en;
          } else if (item.skipType === 'ed' && parsed.edStart === null) {
            parsed.edStart = st;
            parsed.edEnd = en;
          }
        }
        if (parsed.opStart !== null || parsed.edStart !== null) {
          aniSkipCache[key] = parsed;
        }
      })
      .catch(() => {});
  }

  function extractEpSkipPair(epObj, kindKey) {
    if (!epObj) return [null, null];
    const startProp = kindKey === 'opening' ? 'openingStart' : 'endingStart';
    const stopProp = kindKey === 'opening' ? 'openingStop' : 'endingStop';
    if (epObj[startProp] != null && epObj[stopProp] != null) {
      const s = Number(epObj[startProp]);
      const e = Number(epObj[stopProp]);
      if (Number.isFinite(s) && Number.isFinite(e) && e > s + 1) return [s, e];
    }
    const raw = epObj.skips && epObj.skips[kindKey];
    if (Array.isArray(raw) && raw.length >= 2) {
      const s = Number(raw[0]);
      const e = Number(raw[1]);
      if (Number.isFinite(s) && Number.isFinite(e) && e > s + 1) return [s, e];
    } else if (raw && typeof raw === 'object') {
      const s = Number(raw.start != null ? raw.start : raw.from);
      const e = Number(raw.stop != null ? raw.stop : (raw.end != null ? raw.end : raw.to));
      if (Number.isFinite(s) && Number.isFinite(e) && e > s + 1) return [s, e];
    }
    return [null, null];
  }

  function getSkipIntervalsForEpisode(epNum) {
    const eps = Array.isArray(state.alEpisodes) ? state.alEpisodes : [];
    const epObj = eps.find((e, idx) => (Number(e.ordinal) || (idx + 1)) === epNum) || null;
    const alOp = extractEpSkipPair(epObj, 'opening');
    const alEd = extractEpSkipPair(epObj, 'ending');
    const mid = Number(state.shikimoriId);
    const cached = (Number.isFinite(mid) && mid > 0) ? aniSkipCache[mid + ':' + epNum] : null;
    const preferAl = activeKind === 'al';
    const opStart = preferAl
      ? (alOp[0] != null ? alOp[0] : (cached && cached.opStart != null ? cached.opStart : null))
      : (cached && cached.opStart != null ? cached.opStart : alOp[0]);
    const opEnd = preferAl
      ? (alOp[1] != null ? alOp[1] : (cached && cached.opEnd != null ? cached.opEnd : null))
      : (cached && cached.opEnd != null ? cached.opEnd : alOp[1]);
    const edStart = preferAl
      ? (alEd[0] != null ? alEd[0] : (cached && cached.edStart != null ? cached.edStart : null))
      : (cached && cached.edStart != null ? cached.edStart : alEd[0]);
    const edEnd = preferAl
      ? (alEd[1] != null ? alEd[1] : (cached && cached.edEnd != null ? cached.edEnd : null))
      : (cached && cached.edEnd != null ? cached.edEnd : alEd[1]);
    return { opStart, opEnd, edStart, edEnd };
  }

  function sendKodikCommand(method, extra) {
    if (!kodikFrame || !kodikFrame.contentWindow) return false;
    try {
      const val = Object.assign({ method: method }, extra || {});
      kodikFrame.contentWindow.postMessage({ key: 'kodik_player_api', value: val }, '*');
      return true;
    } catch (_) {
      return false;
    }
  }

  function seekActivePlayer(targetSec) {
    if (!Number.isFinite(targetSec) || targetSec < 0) return false;
    if (activeKind === 'al') {
      try {
        if (video.readyState >= 1) {
          video.currentTime = targetSec;
          return true;
        }
      } catch (_) {}
      return false;
    }
    if (activeKind === 'kodik') {
      const ok = sendKodikCommand('seek', { seconds: Math.floor(targetSec) });
      if (ok) kodikCurrentTimeSec = targetSec;
      return ok;
    }
    return false;
  }

  function tryPendingKodikSeek(force) {
    if (activeKind !== 'kodik' || pendingKodikSeekSec <= 0) return false;
    if (kodikAdPlaying && !force) return false;
    if (kodikDurationSec > 0 && pendingKodikSeekSec >= kodikDurationSec - 2) {
      pendingKodikSeekSec = 0;
      pendingSeekSec = 0;
      resumeSeekCompleted = true;
      return false;
    }
    const now = Date.now();
    // Do not burn seek attempts or clear pendingKodikSeekSec before playback actually starts on mobile WebView.
    if (!force && kodikPlayStarted && (now - lastKodikSeekSentMs < 800 || pendingKodikSeekAttempts >= 10)) {
      if (pendingKodikSeekAttempts >= 10) pendingKodikSeekSec = 0;
      return false;
    }
    if (!force && !kodikPlayStarted && (now - lastKodikSeekSentMs < 1500)) {
      return false;
    }
    const targetSec = Math.floor(pendingKodikSeekSec);
    if (targetSec <= 0) {
      pendingKodikSeekSec = 0;
      return false;
    }
    const ok = sendKodikCommand('seek', { seconds: targetSec });
    if (ok) {
      lastKodikSeekSentMs = now;
      if (kodikPlayStarted) {
        pendingKodikSeekAttempts += 1;
      }
      console.log('[LainyPlayer] kodik_seek anime_id=' + effectiveAnimeId() + ' ep=' + currentEpisode + ' targetSec=' + targetSec + ' attempt=' + pendingKodikSeekAttempts + ' started=' + kodikPlayStarted + ' force=' + (!!force));
    }
    return ok;
  }

  function scheduleKodikPostStartSeek(reason) {
    if (activeKind !== 'kodik' || pendingKodikSeekSec <= 0) return;
    const seqSnap = kodikLoadSeq;
    const targetSnap = pendingKodikSeekSec;
    pendingKodikSeekAttempts = 0;
    tryPendingKodikSeek(true);
    setTimeout(() => {
      if (seqSnap === kodikLoadSeq && activeKind === 'kodik' && !kodikAdPlaying && pendingKodikSeekSec === targetSnap && kodikCurrentTimeSec < targetSnap - 5) {
        console.log('[LainyPlayer] kodik_seek_retry reason=' + reason + ' delay=600ms targetSec=' + targetSnap);
        tryPendingKodikSeek(true);
      }
    }, 600);
    setTimeout(() => {
      if (seqSnap === kodikLoadSeq && activeKind === 'kodik' && !kodikAdPlaying && pendingKodikSeekSec === targetSnap && kodikCurrentTimeSec < targetSnap - 5) {
        console.log('[LainyPlayer] kodik_seek_retry reason=' + reason + ' delay=1500ms targetSec=' + targetSnap);
        tryPendingKodikSeek(true);
      }
    }, 1500);
  }

  function markEpisodeWatchedLocallyAndBridge(epNum, sec, dur, fromEnded) {
    const ep = Number(epNum);
    if (!Number.isFinite(ep) || ep <= 0) return;
    const wasMarked = autoMarkedWatchedSet.has(ep);
    autoMarkedWatchedSet.add(ep);
    if (!Array.isArray(state.watchedEpisodes)) state.watchedEpisodes = [];
    if (state.watchedEpisodes.indexOf(ep) === -1) {
      state.watchedEpisodes.push(ep);
      renderEpisodeSelect();
    }
    if (!fromEnded && !wasMarked) {
      const s = Math.max(0, Math.floor(Number(sec) || 0));
      const d = Math.max(0, Math.floor(Number(dur) || 0));
      const pct = d > 0 ? ((s * 100) / d).toFixed(1) : '0.0';
      console.log('[LainyPlayer] watched_95 source=' + (activeKind || 'unknown') + ' anime_id=' + effectiveAnimeId() + ' episode=' + ep + ' sec=' + s + ' (' + formatTimecode(s) + ') duration=' + d + ' percent=' + pct + '%');
      try {
        if (window.LainyPlayer && typeof window.LainyPlayer.onEpisodeWatched === 'function') {
          window.LainyPlayer.onEpisodeWatched(ep, s, d);
        } else {
          window.LainyPlayer?.onProgress(ep, s, d, true);
        }
      } catch (_) {}
    }
  }

  function checkWatchedThreshold(epNum, sec, dur) {
    const s = Number(sec) || 0;
    const d = Number(dur) || 0;
    if (d >= 30 && s > 0 && (s / d) >= WATCHED_PROGRESS_THRESHOLD) {
      if (!autoMarkedWatchedSet.has(epNum)) {
        markEpisodeWatchedLocallyAndBridge(epNum, s, d, false);
      }
    }
  }

  function evaluateSkipForTime(t, kind) {
    if (!Number.isFinite(t) || t < 0) return;
    const skipIv = getSkipIntervalsForEpisode(currentEpisode);
    let shownSkip = false;
    if (skipIv.opStart != null && skipIv.opEnd != null && skipIv.opEnd > skipIv.opStart + 2) {
      if (t >= skipIv.opStart && t < skipIv.opEnd - 0.5) {
        if (autoSkipOp && autoSkippedOpEp !== currentEpisode) {
          if (kind === 'al' && (video.readyState < 1 || video.seeking)) {
            return;
          }
          if (seekActivePlayer(skipIv.opEnd)) {
            autoSkippedOpEp = currentEpisode;
            const dur = kind === 'al' ? getVideoDurationSec() : kodikDurationSec;
            const fromS = Math.max(0, Math.floor(t));
            const toS = Math.max(0, Math.floor(skipIv.opEnd));
            const durS = Math.max(0, Math.floor(dur));
            const pct = durS > 0 ? ((toS * 100) / durS).toFixed(1) : '0.0';
            console.log('[LainyPlayer] op_skip source=' + (kind || 'unknown') + ' anime_id=' + effectiveAnimeId() + ' episode=' + currentEpisode + ' from_sec=' + fromS + ' to_sec=' + toS + ' duration=' + durS + ' percent=' + pct + '%');
            try { window.LainyPlayer?.onOpSkip(currentEpisode, fromS, toS, durS, kind || 'unknown'); } catch (_) {}
            showNotice(trUi('Опенинг пропущен (', 'Intro skipped (') + formatTimecode(skipIv.opEnd) + ')');
            hideSkipSegmentBtn();
            return;
          }
        }
        currentSkipTargetSec = skipIv.opEnd;
        currentSkipFallbackCmd = null;
        skipSegmentBtn.textContent = trUi('Пропустить опенинг ⏭', 'Skip Intro ⏭');
        skipSegmentBtn.style.display = 'inline-block';
        shownSkip = true;
      }
    }
    if (!shownSkip && skipIv.edStart != null && skipIv.edEnd != null && skipIv.edEnd > skipIv.edStart + 2) {
      if (t >= skipIv.edStart && t < skipIv.edEnd - 0.5) {
        currentSkipTargetSec = skipIv.edEnd;
        currentSkipFallbackCmd = null;
        skipSegmentBtn.textContent = trUi('Пропустить эндинг ⏭', 'Skip Outro ⏭');
        skipSegmentBtn.style.display = 'inline-block';
        shownSkip = true;
      }
    }
    if (!shownSkip && (kind === 'al' || !currentSkipFallbackCmd)) {
      hideSkipSegmentBtn();
    }
  }

  function handleKodikSkipButton(rawVal) {
    if (rawVal === false || rawVal === null || rawVal === undefined) {
      hideSkipSegmentBtn();
      return;
    }
    if (typeof rawVal === 'object' && (rawVal.visible === false || rawVal.show === false || rawVal.hidden === true)) {
      hideSkipSegmentBtn();
      return;
    }
    const labelStr = (typeof rawVal === 'object'
      ? String(rawVal.title || rawVal.type || rawVal.name || rawVal.label || rawVal.button || rawVal.segment || '')
      : String(rawVal || '')).toLowerCase();
    const isEnding = labelStr.indexOf('энд') !== -1 || labelStr.indexOf('end') !== -1 || labelStr.indexOf('outro') !== -1 || labelStr.indexOf('титр') !== -1 || labelStr.indexOf('credit') !== -1 || labelStr === 'ed';
    let targetSec = parseTimeSec(rawVal);
    if (!Number.isFinite(targetSec) || targetSec <= kodikCurrentTimeSec + 1) {
      const iv = getSkipIntervalsForEpisode(currentEpisode);
      targetSec = isEnding ? iv.edEnd : iv.opEnd;
    }
    if (!isEnding && autoSkipOp && autoSkippedOpEp !== currentEpisode) {
      autoSkippedOpEp = currentEpisode;
      const fromS = Math.max(0, Math.floor(kodikCurrentTimeSec));
      const durS = Math.max(0, Math.floor(kodikDurationSec));
      if (Number.isFinite(targetSec) && targetSec > kodikCurrentTimeSec + 1) {
        const toS = Math.floor(targetSec);
        sendKodikCommand('seek', { seconds: toS });
        console.log('[LainyPlayer] op_skip source=kodik_btn anime_id=' + effectiveAnimeId() + ' episode=' + currentEpisode + ' from_sec=' + fromS + ' to_sec=' + toS + ' duration=' + durS);
        try { window.LainyPlayer?.onOpSkip(currentEpisode, fromS, toS, durS, 'kodik'); } catch (_) {}
        showNotice(trUi('Опенинг пропущен (', 'Intro skipped (') + formatTimecode(targetSec) + ')');
      } else {
        sendKodikCommand('skip_button');
        console.log('[LainyPlayer] op_skip source=kodik_btn_cmd anime_id=' + effectiveAnimeId() + ' episode=' + currentEpisode + ' from_sec=' + fromS + ' to_sec=0 duration=' + durS);
        try { window.LainyPlayer?.onOpSkip(currentEpisode, fromS, 0, durS, 'kodik'); } catch (_) {}
        showNotice(trUi('Опенинг пропущен', 'Intro skipped'));
      }
      hideSkipSegmentBtn();
      return;
    }
    if (Number.isFinite(targetSec) && targetSec > kodikCurrentTimeSec + 1) {
      currentSkipTargetSec = targetSec;
      currentSkipFallbackCmd = null;
      skipSegmentBtn.textContent = isEnding ? trUi('Пропустить эндинг ⏭', 'Skip Outro ⏭') : trUi('Пропустить опенинг ⏭', 'Skip Intro ⏭');
      skipSegmentBtn.style.display = 'inline-block';
    } else {
      currentSkipTargetSec = null;
      currentSkipFallbackCmd = 'skip_button';
      skipSegmentBtn.textContent = isEnding ? trUi('Пропустить эндинг ⏭', 'Skip Outro ⏭') : trUi('Пропустить опенинг ⏭', 'Skip Intro ⏭');
      skipSegmentBtn.style.display = 'inline-block';
    }
  }
  let nextEpTimer = null;
  let nextEpCountdown = 0;
  let nextEpCancelledForEp = -1;
  let trailerWatchUrl = '';

  // ---------- Yandex Mobile Ads Rewarded Pre-roll (episode start only; skipped for premium/special) ----------
  const adOverlay = document.getElementById('adOverlay');
  const adPromoText = document.getElementById('adPromoText');
  const adTimerText = document.getElementById('adTimerText');
  const adPromoBtn = document.getElementById('adPromoBtn');
  let adDoneEp = -1;
  let adActive = false;
  let adPending = null;
  let adFinishFn = null;
  let adFallbackInterval = null;

  function clearAdFallbackTimer() {
    if (adFallbackInterval) {
      clearInterval(adFallbackInterval);
      adFallbackInterval = null;
    }
  }

  function finishAdAndResume() {
    clearAdFallbackTimer();
    adOverlay.style.display = 'none';
    adActive = false;
    adFinishFn = null;
    const next = adPending;
    adPending = null;
    if (next) next();
  }

  window.__lainyAdComplete = function() {
    finishAdAndResume();
  };

  window.__lainyAdFallbackTimer = function(sec) {
    if (!adActive) return;
    clearAdFallbackTimer();
    let left = Math.max(1, Math.min(5, Number(sec) || 5));
    const renderTick = () => {
      if (adPromoText) adPromoText.textContent = 'Подготовка плеера: ' + left + ' с...';
      if (adTimerText) adTimerText.textContent = 'Запуск серии через ' + left + ' с...';
    };
    renderTick();
    adFallbackInterval = setInterval(() => {
      left -= 1;
      if (left <= 0) {
        finishAdAndResume();
      } else {
        renderTick();
      }
    }, 1000);
  };

  function isAdsBlocked() {
    return !!state.premium || state.adsAllowed !== true;
  }

  function runPreroll() {
    if (isAdsBlocked()) return;
    adActive = true;
    clearAdFallbackTimer();
    adOverlay.style.display = 'flex';
    if (adPromoText) adPromoText.textContent = 'Подготовка серии...';
    if (adTimerText) adTimerText.textContent = 'Загрузка рекламы Яндекс...';
    adFinishFn = finishAdAndResume;
    if (adPromoBtn) {
      adPromoBtn.onclick = () => { try { window.LainyPlayer?.openProfile(); } catch (_) {} };
    }
    try {
      if (window.LainyPlayer && typeof window.LainyPlayer.requestEpisodeAd === 'function') {
        window.LainyPlayer.requestEpisodeAd(currentEpisode);
      } else {
        window.__lainyAdFallbackTimer(5);
      }
    } catch (_) {
      window.__lainyAdFallbackTimer(5);
    }
  }

  /** Returns true when an ad is (or just started) blocking playback; fn is replayed after the ad. */
  function adGate(fn) {
    if (isAdsBlocked()) return false;
    if (adActive) { adPending = fn; return true; }
    if (adDoneEp === currentEpisode) return false;
    adDoneEp = currentEpisode;
    adPending = fn;
    stopHlsVideo();
    stopKodikFrame();
    hideStatus();
    runPreroll();
    return true;
  }

  function syncAutoSkipBtn() {
    autoSkipOpBtn.classList.toggle('active', autoSkipOp);
    autoSkipOpBtn.textContent = autoSkipOp ? 'Авто OP: ВКЛ' : 'Авто OP: ВЫКЛ';
  }
  syncAutoSkipBtn();
  autoSkipOpBtn.addEventListener('click', () => {
    autoSkipOp = !autoSkipOp;
    try { localStorage.setItem('lainy_auto_skip_op', autoSkipOp ? '1' : '0'); } catch (_) {}
    syncAutoSkipBtn();
    if (autoSkipOp) {
      autoSkippedOpEp = -1;
      const curT = activeKind === 'al' ? (Number(video.currentTime) || 0) : kodikCurrentTimeSec;
      evaluateSkipForTime(curT, activeKind);
    }
  });
  function syncAutoNextBtn() {
    if (!autoNextEpBtn) return;
    autoNextEpBtn.classList.toggle('active', autoNextEp);
    const isEnLang = String(state.lang || '').toLowerCase() === 'en';
    autoNextEpBtn.textContent = isEnLang
      ? (autoNextEp ? 'Auto-next: ON' : 'Auto-next: OFF')
      : (autoNextEp ? trUi('Автопереход: ВКЛ', 'Auto-next: ON') : trUi('Автопереход: ВЫКЛ', 'Auto-next: OFF'));
  }
  syncAutoNextBtn();
  if (autoNextEpBtn) {
    autoNextEpBtn.addEventListener('click', () => {
      autoNextEp = !autoNextEp;
      try { localStorage.setItem('lainy_auto_next_ep', autoNextEp ? '1' : '0'); } catch (_) {}
      syncAutoNextBtn();
      if (!autoNextEp) cancelAutoNextCountdown(false);
    });
  }

  function hideSkipSegmentBtn() {
    currentSkipTargetSec = null;
    currentSkipFallbackCmd = null;
    skipSegmentBtn.style.display = 'none';
  }

  function cancelAutoNextCountdown(markCancelled) {
    if (nextEpTimer) { clearInterval(nextEpTimer); nextEpTimer = null; }
    nextEpCountdown = 0;
    nextEpOverlay.style.display = 'none';
    if (markCancelled) nextEpCancelledForEp = currentEpisode;
  }

  function triggerAutoNextEpisode(targetEp) {
    if (targetEp === null || targetEp === undefined) return;
    const fromEp = currentEpisode;
    const curSec = Math.max(0, Math.floor(activeKind === 'al' ? (Number(video.currentTime) || 0) : kodikCurrentTimeSec));
    const curDur = Math.max(0, Math.floor(activeKind === 'al' ? getVideoDurationSec() : kodikDurationSec));
    const pct = curDur > 0 ? ((curSec * 100) / curDur).toFixed(1) : '100.0';
    console.log('[LainyPlayer] auto_next source=' + (activeKind || 'unknown') + ' anime_id=' + effectiveAnimeId() + ' episode=' + fromEp + '->' + targetEp + ' sec=' + curSec + ' duration=' + curDur + ' percent=' + pct + '%');
    try { window.LainyPlayer?.onAutoNext(fromEp, targetEp, curSec, curDur, activeKind || 'unknown'); } catch (_) {}
    switchEpisode(targetEp, { autoPlay: true, reason: 'auto_next' });
  }

  function startAutoNextCountdown(startFromSec) {
    if (!autoNextEp) return;
    const nextEp = getNextEpisodeNumber(currentEpisode);
    if (nextEp === null || nextEpCancelledForEp === currentEpisode) return;
    if (nextEpTimer) return;
    nextEpCountdown = Math.max(1, Math.min(5, Math.ceil(startFromSec || 5)));
    nextEpLabel.textContent = trUi('Следующая серия через ', 'Next episode in ') + nextEpCountdown + '...';
    nextEpOverlay.style.display = 'flex';
    nextEpTimer = setInterval(() => {
      nextEpCountdown -= 1;
      if (nextEpCountdown <= 0) {
        cancelAutoNextCountdown(false);
        const targetEp = getNextEpisodeNumber(currentEpisode);
        if (targetEp !== null) triggerAutoNextEpisode(targetEp);
      } else {
        nextEpLabel.textContent = trUi('Следующая серия через ', 'Next episode in ') + nextEpCountdown + '...';
      }
    }, 1000);
  }

  nextEpCancelBtn.addEventListener('click', () => cancelAutoNextCountdown(true));
  nextEpNowBtn.addEventListener('click', () => {
    cancelAutoNextCountdown(false);
    const targetEp = getNextEpisodeNumber(currentEpisode);
    if (targetEp !== null) triggerAutoNextEpisode(targetEp);
  });

  skipSegmentBtn.addEventListener('click', () => {
    if (currentSkipTargetSec !== null && Number.isFinite(currentSkipTargetSec)) {
      seekActivePlayer(currentSkipTargetSec);
      hideSkipSegmentBtn();
    } else if (currentSkipFallbackCmd && activeKind === 'kodik') {
      sendKodikCommand(currentSkipFallbackCmd);
      hideSkipSegmentBtn();
    }
  });

  window.__lainySetPipMode = function(enabled) {
    topBar.style.display = enabled ? 'none' : 'flex';
    if (enabled) {
      noticeBanner.style.display = 'none';
    }
  };

  window.__lainyOpenTrailer = function(embedUrl, watchUrl) {
    trailerWatchUrl = watchUrl || embedUrl || '';
    try { video.pause(); } catch (_) {}
    trailerFrame.src = embedUrl || watchUrl || 'about:blank';
    trailerOverlay.style.display = 'flex';
  };
  window.__lainyCloseTrailer = function() {
    trailerOverlay.style.display = 'none';
    trailerFrame.src = 'about:blank';
  };
  trailerCloseBtn.addEventListener('click', window.__lainyCloseTrailer);
  trailerExternalBtn.addEventListener('click', () => {
    if (trailerWatchUrl) {
      try { window.LainyPlayer?.openExternalUrl(trailerWatchUrl); } catch (_) {}
    }
  });

  function showNotice(msg) {
    noticeText.textContent = msg;
    noticeBanner.style.display = 'flex';
    if (noticeTimer) clearTimeout(noticeTimer);
    noticeTimer = setTimeout(() => { noticeBanner.style.display = 'none'; }, 7000);
  }
  noticeClose.addEventListener('click', () => {
    noticeBanner.style.display = 'none';
    if (noticeTimer) clearTimeout(noticeTimer);
  });

  function showStatus(msg, showRetry, showSpinner) {
    statusText.textContent = msg;
    retryBtn.style.display = showRetry ? 'inline-block' : 'none';
    if (statusSpinner) {
      const wantSpinner = showSpinner !== undefined ? !!showSpinner : !showRetry;
      statusSpinner.style.display = wantSpinner ? 'block' : 'none';
    }
    statusOverlay.style.display = 'flex';
  }
  function hideStatus() { statusOverlay.style.display = 'none'; }

  function buildVoices(st) {
    const list = [];
    const shId = Number(st.shikimoriId) > 0 ? Number(st.shikimoriId) : 0;
    const fallbackFindUrl = shId > 0 ? ('https://kodik.ydns.eu/?shikimoriID=' + shId + '&noEmbed') : '';
    const mirrorFindUrl = fallbackFindUrl;
    const alEps = Array.isArray(st.alEpisodes) ? st.alEpisodes : [];
    const hasAl = alEps.length > 0;
    const kodikList = Array.isArray(st.kodikTranslations) ? st.kodikTranslations : [];
    kodikList.forEach((tr, idx) => {
      let lbl = (tr.title || ('Озвучка #' + (idx + 1))).trim();
      const low = lbl.toLowerCase();
      if (hasAl && (low.indexOf('anilibria') !== -1 || low.indexOf('анилибри') !== -1 || low.indexOf('aniliberty') !== -1)) {
        lbl = lbl + ' (Kodik)';
      }
      const normUrl = rewriteKodikMirror(tr.embedUrl, activeKodikMirror);
      const trId = tr.translationId !== undefined && tr.translationId !== null && String(tr.translationId).trim() !== ''
        ? String(tr.translationId).trim()
        : null;
      list.push({
        id: 'kodik:' + (trId ? ('tr:' + trId + ':') : (idx + ':')) + tr.embedUrl,
        kind: 'kodik',
        label: lbl,
        embedUrl: normUrl,
        translationId: trId,
        fallbackEmbedUrl: fallbackFindUrl || normUrl,
        episodesCount: Number(tr.episodesCount) || 0,
        isMovie: !!tr.isMovie,
        isFallback: !!tr.isFallbackFindPlayer,
        season: Math.max(1, Number(tr.season) || 1),
        episodeUrls: (tr.episodeUrls && typeof tr.episodeUrls === 'object') ? tr.episodeUrls : null
      });
    });
    if (shId > 0 && !st.loadingKodik && !list.some(v => v.kind === 'kodik' && (v.isFallback || v.label === 'Kodik (Все озвучки)'))) {
      list.push({
        id: 'kodik:all:' + shId,
        kind: 'kodik',
        label: 'Kodik (Все озвучки)',
        embedUrl: fallbackFindUrl,
        translationId: null,
        fallbackEmbedUrl: mirrorFindUrl,
        episodesCount: 0,
        isMovie: false,
        isFallback: true,
        season: 1,
        episodeUrls: null
      });
    }
    if (hasAl) {
      list.push({ id: 'al', kind: 'al', label: 'AniLiberty (1080p HLS)', episodesCount: alEps.length, isMovie: false });
    }
    return list;
  }

  function canonicalKodikBaseUrl(rawUrl) {
    let s = rewriteKodikMirror(rawUrl || '', activeKodikMirror);
    if (!s) return '';
    const q = s.indexOf('?');
    if (q >= 0) s = s.slice(0, q);
    const h = s.indexOf('#');
    if (h >= 0) s = s.slice(0, h);
    return s.replace(/\/+$/, '');
  }

  function kodikMediaPathKey(rawUrl) {
    const s = canonicalKodikBaseUrl(rawUrl).toLowerCase();
    if (!s) return '';
    const m = s.match(/\/(serial|video|seria)\/([^\/?#]+)\/([^\/?#]+)/);
    return m ? ('/' + m[1] + '/' + m[2] + '/' + m[3]) : '';
  }

  function isKodikContainerUrl(rawUrl) {
    const low = canonicalKodikBaseUrl(rawUrl).toLowerCase();
    return low.indexOf('/serial/') !== -1 || low.indexOf('/video/') !== -1;
  }

  function isDirectKodikMediaUrl(rawUrl) {
    const low = canonicalKodikBaseUrl(rawUrl).toLowerCase();
    return low.indexOf('/serial/') !== -1 || low.indexOf('/video/') !== -1 || low.indexOf('/seria/') !== -1;
  }

  function isGenericFallbackVoiceLabel(lbl) {
    const s = String(lbl || '').trim().toLowerCase();
    return !s || s === 'kodik (все озвучки)' || s === 'kodik';
  }

  function normalizeDubKey(raw) {
    return String(raw || '')
      .trim()
      .toLowerCase()
      .replace(/\s*\(субтитры\)\s*/g, '')
      .replace(/\s*\(subtitles?\)\s*/g, '')
      .replace(/\s*\(kodik\)\s*/g, '')
      .replace(/\s*\[[^\]]*(?:эп|сер|ep)[^\]]*\]\s*/gi, '')
      .replace(/\s*\([^)]*(?:эп|сер|ep)[^)]*\)\s*/gi, '')
      .replace(/\s+/g, ' ')
      .trim();
  }

  function getPreferredSource() {
    const raw = String(state.preferredSource || '').trim().toLowerCase();
    if (raw === 'kodik') return 'kodik';
    if (raw === 'anilibria' || raw === 'aniliberty' || raw === 'al') return 'anilibria';
    return 'kodik';
  }

  function findPreferredKodikVoice() {
    const cleanTrId = String(state.preferredTranslationId || '').trim();
    if (cleanTrId) {
      const byId = voices.find(v => v.kind === 'kodik' && !v.isFallback && v.translationId && String(v.translationId).trim() === cleanTrId);
      if (byId) return byId;
    }
    const p = String(state.preferredDub || '').trim().toLowerCase();
    if (!p || isGenericFallbackVoiceLabel(p)) return null;
    let found = voices.find(v => v.kind === 'kodik' && !v.isFallback && v.label.trim().toLowerCase() === p);
    if (found) return found;
    const basePref = normalizeDubKey(p);
    if (basePref) {
      found = voices.find(v => {
        if (v.kind !== 'kodik' || v.isFallback) return false;
        const vl = normalizeDubKey(v.label);
        return vl === basePref || vl.indexOf(basePref) === 0 || basePref.indexOf(vl) === 0;
      });
    }
    return found || null;
  }

  function findVoiceByPreferredDub(pref) {
    if (getPreferredSource() === 'kodik') {
      return findPreferredKodikVoice();
    }
    return voices.find(v => v.kind === 'al') || null;
  }

  function findMatchingKodikVoice(trId, trTitle, trEmbedUrl) {
    const cleanId = trId !== undefined && trId !== null ? String(trId).trim() : '';
    if (cleanId) {
      const byId = voices.find(v => v.kind === 'kodik' && !v.isFallback && v.translationId && String(v.translationId).trim() === cleanId);
      if (byId) return byId;
    }
    const targetPathKey = kodikMediaPathKey(trEmbedUrl);
    const baseTarget = canonicalKodikBaseUrl(trEmbedUrl);
    if (targetPathKey || (baseTarget && isDirectKodikMediaUrl(baseTarget))) {
      const byUrl = voices.find(v => {
        if (v.kind !== 'kodik' || v.isFallback) return false;
        if (targetPathKey && kodikMediaPathKey(v.embedUrl) === targetPathKey) return true;
        if (baseTarget && canonicalKodikBaseUrl(v.embedUrl) === baseTarget) return true;
        if (v.episodeUrls && typeof v.episodeUrls === 'object') {
          const epVals = Object.values(v.episodeUrls);
          for (let i = 0; i < epVals.length; i++) {
            const epU = epVals[i];
            if (!epU) continue;
            if (targetPathKey && kodikMediaPathKey(epU) === targetPathKey) return true;
            if (baseTarget && canonicalKodikBaseUrl(epU) === baseTarget) return true;
          }
        }
        return false;
      });
      if (byUrl) return byUrl;
    }
    const cleanTitle = String(trTitle || '').trim();
    if (cleanTitle && !isGenericFallbackVoiceLabel(cleanTitle)) {
      const tLow = cleanTitle.toLowerCase();
      let byTitle = voices.find(v => v.kind === 'kodik' && !v.isFallback && v.label.trim().toLowerCase() === tLow);
      if (byTitle) return byTitle;
      const tKey = normalizeDubKey(cleanTitle);
      if (tKey) {
        byTitle = voices.find(v => v.kind === 'kodik' && !v.isFallback && normalizeDubKey(v.label) === tKey);
        if (byTitle) return byTitle;
      }
    }
    return null;
  }

  function findDiscoveredKodikTranslation(trId, trTitle, trEmbedUrl) {
    const list = Array.isArray(kodikDiscoveredTranslations) ? kodikDiscoveredTranslations : [];
    if (list.length === 0) return null;
    const cleanId = trId !== undefined && trId !== null ? String(trId).trim() : '';
    if (cleanId) {
      const byId = list.find(t => t && t.id && String(t.id).trim() === cleanId);
      if (byId) return byId;
    }
    const targetPathKey = kodikMediaPathKey(trEmbedUrl);
    const baseTarget = canonicalKodikBaseUrl(trEmbedUrl);
    if (targetPathKey || (baseTarget && isDirectKodikMediaUrl(baseTarget))) {
      const byUrl = list.find(t => {
        if (!t || !t.embedUrl) return false;
        if (targetPathKey && kodikMediaPathKey(t.embedUrl) === targetPathKey) return true;
        return baseTarget && canonicalKodikBaseUrl(t.embedUrl) === baseTarget;
      });
      if (byUrl) return byUrl;
    }
    const cleanTitle = String(trTitle || '').trim();
    if (cleanTitle && !isGenericFallbackVoiceLabel(cleanTitle)) {
      const tKey = normalizeDubKey(cleanTitle);
      const byTitle = list.find(t => t && t.title && (t.title.trim().toLowerCase() === cleanTitle.toLowerCase() || (tKey && normalizeDubKey(t.title) === tKey)));
      if (byTitle) return byTitle;
    }
    return null;
  }

  function resolveEffectiveKodikVoice(voiceObj) {
    let baseUrl = voiceObj ? (voiceObj.embedUrl || '') : '';
    const activeTrId = kodikActiveTranslationId ? String(kodikActiveTranslationId).trim() : '';
    const voiceTrId = (voiceObj && !voiceObj.isFallback && voiceObj.translationId)
      ? String(voiceObj.translationId).trim()
      : '';
    const stateTrId = (getPreferredSource() === 'kodik' && state.preferredTranslationId)
      ? String(state.preferredTranslationId).trim()
      : '';
    let trId = activeTrId || voiceTrId || stateTrId;

    const activeTitle = !isGenericFallbackVoiceLabel(kodikActiveTranslationTitle)
      ? String(kodikActiveTranslationTitle || '').trim()
      : '';
    const voiceTitle = (voiceObj && !voiceObj.isFallback && !isGenericFallbackVoiceLabel(voiceObj.label))
      ? String(voiceObj.label || '').trim()
      : '';
    const stateTitle = (getPreferredSource() === 'kodik' && !isGenericFallbackVoiceLabel(state.preferredDub))
      ? String(state.preferredDub || '').trim()
      : '';
    const trIdDiffersFromVoice = !!(activeTrId && voiceTrId && activeTrId !== voiceTrId);
    const titleDiffersFromVoice = !!(activeTitle && voiceTitle && normalizeDubKey(activeTitle) && normalizeDubKey(activeTitle) !== normalizeDubKey(voiceTitle));
    let trTitle = (voiceObj && !voiceObj.isFallback && !trIdDiffersFromVoice && !titleDiffersFromVoice)
      ? (voiceTitle || activeTitle || stateTitle)
      : (activeTitle || voiceTitle || stateTitle);

    let isMovie = !!(voiceObj && voiceObj.isMovie);
    let isFallback = !!(voiceObj && (voiceObj.isFallback || isGenericFallbackVoiceLabel(voiceObj.label)));
    let season = Math.max(1, Number(voiceObj && voiceObj.season) || Number(kodikActiveSeason) || 1);

    const hasOverride = isFallback || trIdDiffersFromVoice || titleDiffersFromVoice;
    const matchedVoice = findMatchingKodikVoice(trId, trTitle, kodikActiveEmbedUrl);
    if (matchedVoice && (hasOverride || matchedVoice.id !== (voiceObj && voiceObj.id))) {
      baseUrl = matchedVoice.embedUrl || baseUrl;
      trId = matchedVoice.translationId || trId;
      trTitle = matchedVoice.label || trTitle;
      isMovie = !!matchedVoice.isMovie;
      isFallback = false;
      if (Number(matchedVoice.season) > 0) season = Number(matchedVoice.season);
    } else if (hasOverride) {
      const disc = findDiscoveredKodikTranslation(trId, trTitle, kodikActiveEmbedUrl);
      if (disc && isKodikContainerUrl(disc.embedUrl)) {
        baseUrl = disc.embedUrl;
        trId = disc.id || trId;
        trTitle = disc.title || trTitle;
        isMovie = !!disc.isMovie || baseUrl.toLowerCase().indexOf('/video/') !== -1;
        isFallback = false;
      } else if (isKodikContainerUrl(kodikActiveEmbedUrl)) {
        baseUrl = kodikActiveEmbedUrl;
        isMovie = baseUrl.toLowerCase().indexOf('/video/') !== -1;
        isFallback = false;
      }
    }
    return { baseUrl, translationId: trId || null, translationTitle: trTitle, isMovie, isFallback, season };
  }

  function extractKodikTranslationFromPayload(val, fullMsg) {
    const primary = (val && typeof val === 'object') ? val : null;
    const secondary = (fullMsg && typeof fullMsg === 'object' && fullMsg !== primary) ? fullMsg : null;
    if (!primary && !secondary) return null;
    const pTr = (primary && primary.translation && typeof primary.translation === 'object') ? primary.translation : null;
    const sTr = (secondary && secondary.translation && typeof secondary.translation === 'object') ? secondary.translation : null;
    const trObj = pTr || sTr;
    const rawId = (primary ? (primary.translation_id ?? primary.translationId) : null)
      ?? (trObj ? (trObj.id ?? trObj.translation_id) : null)
      ?? (secondary ? (secondary.translation_id ?? secondary.translationId) : null);
    let trId = (rawId !== undefined && rawId !== null && String(rawId).trim() !== '') ? String(rawId).trim() : '';
    const rawTitle = (trObj && (trObj.title || trObj.name))
      || (primary && (primary.translation_title || primary.translationTitle || (typeof primary.translation === 'string' ? primary.translation : '')))
      || (secondary && (secondary.translation_title || secondary.translationTitle || (typeof secondary.translation === 'string' ? secondary.translation : '')))
      || '';
    const trTitle = String(rawTitle || '').trim();
    let trEmbedUrl = '';
    const rawLink = (primary && (primary.link || primary.url || primary.embed_url || primary.embedUrl))
      || (trObj && (trObj.link || trObj.url))
      || (secondary && (secondary.link || secondary.url || secondary.embed_url || secondary.embedUrl))
      || '';
    if (rawLink) {
      const linkStr = String(rawLink).trim();
      if (!trId) {
        const qMatch = linkStr.match(/[?&]translation_id=([^&#]+)/i);
        if (qMatch && qMatch[1]) {
          try { trId = decodeURIComponent(qMatch[1]).trim(); } catch (_) { trId = qMatch[1].trim(); }
        }
      }
      if (isDirectKodikMediaUrl(linkStr)) {
        trEmbedUrl = canonicalKodikBaseUrl(linkStr);
      }
    }
    if (!trEmbedUrl) {
      const mid = (primary && primary.media_id) || (secondary && secondary.media_id);
      const mhash = (primary && primary.media_hash) || (secondary && secondary.media_hash);
      if (mid && mhash) {
        const mtype = String((primary && primary.media_type) || (secondary && secondary.media_type) || 'serial').trim() || 'serial';
        trEmbedUrl = 'https://kodikplayer.com/' + mtype + '/' + String(mid).trim() + '/' + String(mhash).trim() + '/720p';
      }
    }
    if (!trId && !trTitle && !trEmbedUrl) return null;
    return { trId, trTitle, trEmbedUrl };
  }

  function syncKodikTranslationSelection(trId, trTitle, trEmbedUrl, discoveredList, opts) {
    const options = opts || {};
    const fromUserChange = !!options.fromUserChange;
    const forceSave = !!options.forceSave;
    if (Array.isArray(discoveredList) && discoveredList.length > 0) {
      kodikDiscoveredTranslations = discoveredList.filter(t => t && (t.id || t.embedUrl || t.title));
    }
    if (activeKind !== 'kodik') return;
    const cleanId = trId !== undefined && trId !== null ? String(trId).trim() : '';
    const cleanTitle = String(trTitle || '').trim();
    const rawDirectUrl = isDirectKodikMediaUrl(trEmbedUrl) ? canonicalKodikBaseUrl(trEmbedUrl) : '';
    const containerUrl = isKodikContainerUrl(rawDirectUrl) ? rawDirectUrl : '';

    const prevPrefSource = getPreferredSource();
    const prevPrefDub = String(state.preferredDub || '').trim();
    const prevPrefTrId = String(state.preferredTranslationId || '').trim();

    const activeV = getActiveVoice();
    const isPinnedEpSwitch = Date.now() < kodikPinnedForEpSwitchUntilMs;
    const hasSavedKodikPref = prevPrefSource === 'kodik' && !!(prevPrefTrId || (prevPrefDub && !isGenericFallbackVoiceLabel(prevPrefDub)));
    if (fromUserChange) {
      lastSubframeUserPickAtMs = Date.now();
    }
    if (isPinnedEpSwitch && !fromUserChange && hasSavedKodikPref) {
      const idMatchesSaved = !!(cleanId && prevPrefTrId && cleanId === prevPrefTrId);
      const titleMatchesSaved = !!(cleanTitle && prevPrefDub && normalizeDubKey(cleanTitle) === normalizeDubKey(prevPrefDub));
      if ((cleanId || cleanTitle) && !idMatchesSaved && !titleMatchesSaved) {
        console.log('[LainyPlayer] kodik_ep_switch_pin_guard gotId=' + cleanId + ' gotTitle=' + cleanTitle + ' keepId=' + prevPrefTrId + ' keepTitle=' + prevPrefDub);
        if (!kodikEpSwitchRedirected && activeV) {
          const wantedVoice = findMatchingKodikVoice(prevPrefTrId, prevPrefDub, kodikActiveEmbedUrl);
          const wantedDisc = wantedVoice ? null : findDiscoveredKodikTranslation(prevPrefTrId, prevPrefDub, '');
          const targetUrl = (wantedVoice && isKodikContainerUrl(wantedVoice.embedUrl))
            ? canonicalKodikBaseUrl(wantedVoice.embedUrl)
            : ((wantedDisc && isKodikContainerUrl(wantedDisc.embedUrl)) ? canonicalKodikBaseUrl(wantedDisc.embedUrl) : '');
          if (targetUrl) {
            kodikEpSwitchRedirected = true;
            if (prevPrefTrId) kodikActiveTranslationId = prevPrefTrId;
            if (prevPrefDub) kodikActiveTranslationTitle = prevPrefDub;
            kodikActiveEmbedUrl = targetUrl;
            playKodik(wantedVoice || activeV, true, {
              resumeTimeSec: 0,
              autoPlay: true,
              overrideBaseUrl: targetUrl,
              preserveEpSwitchAttempts: true
            });
          }
        }
        return;
      }
    }
    const idMatchesSaved = !!(cleanId && prevPrefTrId && cleanId === prevPrefTrId);
    const titleMatchesSaved = !!(cleanTitle && prevPrefDub && normalizeDubKey(cleanTitle) === normalizeDubKey(prevPrefDub));
    if (!fromUserChange && !userSelectedVoice && hasSavedKodikPref && !idMatchesSaved && !titleMatchesSaved) {
      const wantedVoice = findPreferredKodikVoice();
      if (wantedVoice && !wantedVoice.isFallback && wantedVoice.id !== activeVoiceId) {
        const restoreKey = String(state.token || '') + '|' + wantedVoice.id;
        if (kodikAutoRestoredVoiceKey !== restoreKey) {
          kodikAutoRestoredVoiceKey = restoreKey;
          console.log('[LainyPlayer] kodik_auto_restore_saved_voice id=' + wantedVoice.id + ' dub=' + wantedVoice.label);
          activateVoice(wantedVoice.id, {
            userAction: false,
            forceReload: true,
            resumeTime: pendingKodikSeekSec > 0 ? pendingKodikSeekSec : undefined,
            autoPlay: pendingKodikAutoPlay
          });
        }
        return;
      }
      const wantedDisc = findDiscoveredKodikTranslation(prevPrefTrId, prevPrefDub, '');
      if (wantedDisc && isKodikContainerUrl(wantedDisc.embedUrl) && !kodikFallbackRedirected) {
        kodikFallbackRedirected = true;
        if (wantedDisc.id) kodikActiveTranslationId = String(wantedDisc.id).trim();
        if (wantedDisc.title && !isGenericFallbackVoiceLabel(wantedDisc.title)) kodikActiveTranslationTitle = wantedDisc.title;
        kodikActiveEmbedUrl = canonicalKodikBaseUrl(wantedDisc.embedUrl);
        console.log('[LainyPlayer] kodik_fallback_redirect_saved trId=' + (kodikActiveTranslationId || '') + ' dub=' + (kodikActiveTranslationTitle || '') + ' url=' + kodikActiveEmbedUrl);
        playKodik(activeV, true, {
          resumeTimeSec: pendingKodikSeekSec > 0 ? pendingKodikSeekSec : undefined,
          autoPlay: pendingKodikAutoPlay
        });
        return;
      }
      // Never overwrite saved voiceover with unrequested default translation on initial load
      return;
    }

    let changed = false;
    if (cleanId && kodikActiveTranslationId !== cleanId) {
      kodikActiveTranslationId = cleanId;
      changed = true;
    }
    if (cleanTitle && !isGenericFallbackVoiceLabel(cleanTitle) && kodikActiveTranslationTitle !== cleanTitle) {
      kodikActiveTranslationTitle = cleanTitle;
      changed = true;
    }
    if (containerUrl && kodikActiveEmbedUrl !== containerUrl) {
      kodikActiveEmbedUrl = containerUrl;
      changed = true;
    }

    const matchedVoice = findMatchingKodikVoice(cleanId, cleanTitle, rawDirectUrl)
      || findMatchingKodikVoice(
        cleanId || kodikActiveTranslationId,
        cleanTitle || kodikActiveTranslationTitle,
        rawDirectUrl || kodikActiveEmbedUrl
      );
    if (matchedVoice) {
      if (matchedVoice.translationId && kodikActiveTranslationId !== matchedVoice.translationId) {
        kodikActiveTranslationId = matchedVoice.translationId;
        changed = true;
      }
      if (!isGenericFallbackVoiceLabel(matchedVoice.label) && kodikActiveTranslationTitle !== matchedVoice.label) {
        kodikActiveTranslationTitle = matchedVoice.label;
        changed = true;
      }
      if (isKodikContainerUrl(matchedVoice.embedUrl)) {
        const mvUrl = canonicalKodikBaseUrl(matchedVoice.embedUrl);
        if (kodikActiveEmbedUrl !== mvUrl) {
          kodikActiveEmbedUrl = mvUrl;
          changed = true;
        }
      }
      if (activeVoiceId !== matchedVoice.id) {
        activeVoiceId = matchedVoice.id;
        renderVoiceSelect();
        renderEpisodeSelect();
        changed = true;
      }
    } else if (kodikActiveTranslationId || kodikActiveTranslationTitle || rawDirectUrl) {
      const disc = findDiscoveredKodikTranslation(cleanId, cleanTitle, rawDirectUrl)
        || findDiscoveredKodikTranslation(
          cleanId || kodikActiveTranslationId,
          cleanTitle || kodikActiveTranslationTitle,
          rawDirectUrl || kodikActiveEmbedUrl
        );
      if (disc) {
        if (disc.id && kodikActiveTranslationId !== String(disc.id).trim()) {
          kodikActiveTranslationId = String(disc.id).trim();
          changed = true;
        }
        if (disc.title && !isGenericFallbackVoiceLabel(disc.title) && kodikActiveTranslationTitle !== disc.title) {
          kodikActiveTranslationTitle = disc.title;
          changed = true;
        }
        if (isKodikContainerUrl(disc.embedUrl)) {
          const dUrl = canonicalKodikBaseUrl(disc.embedUrl);
          if (kodikActiveEmbedUrl !== dUrl) {
            kodikActiveEmbedUrl = dUrl;
            changed = true;
          }
        }
      }
    }

    const dubToSave = (matchedVoice && !matchedVoice.isFallback)
      ? matchedVoice.label
      : (!isGenericFallbackVoiceLabel(kodikActiveTranslationTitle) ? kodikActiveTranslationTitle : '');
    const trIdToSave = kodikActiveTranslationId ? String(kodikActiveTranslationId).trim() : '';
    const sourceChanged = prevPrefSource !== 'kodik';
    const dubChanged = !!(dubToSave && prevPrefDub !== dubToSave);
    const trIdChanged = !!(trIdToSave && prevPrefTrId !== trIdToSave);

    if ((fromUserChange || userSelectedVoice || !hasSavedKodikPref) && (changed || forceSave) && (sourceChanged || dubChanged || trIdChanged)) {
      state.preferredSource = 'kodik';
      if (dubToSave) state.preferredDub = dubToSave;
      if (trIdToSave) state.preferredTranslationId = trIdToSave;
      if (fromUserChange) userSelectedVoice = true;
      const liveSnap = captureLiveNonZeroProgress();
      const voiceSec = liveSnap && liveSnap.sec > 0 ? liveSnap.sec : 0;
      try {
        window.LainyPlayer?.onVoiceChange(
          currentEpisode,
          voiceSec,
          dubToSave || '',
          kodikActiveEmbedUrl || activeKodikSrc || '',
          !!dubToSave,
          'kodik',
          trIdToSave,
          fromUserChange ? 'kodik_msg' : 'auto_next'
        );
      } catch (_) {}
    }
    if (changed || forceSave) {
      console.log('[LainyPlayer] kodik_translation_sync id=' + (kodikActiveTranslationId || '') + ' title=' + (kodikActiveTranslationTitle || '') + ' url=' + (kodikActiveEmbedUrl || '') + ' activeVoiceId=' + (activeVoiceId || '') + ' fromUser=' + fromUserChange);
    }
  }

  function getActiveVoice() {
    return voices.find(v => v.id === activeVoiceId) || null;
  }

  function computeMaxEpisodes() {
    const v = getActiveVoice();
    const totalHint = Number(state.episodesTotal) || 0;
    if (v && v.kind === 'al' && Array.isArray(state.alEpisodes) && state.alEpisodes.length > 0) {
      const maxOrd = state.alEpisodes.reduce((m, ep, idx) => Math.max(m, Number(ep.ordinal) || (idx + 1)), 1);
      return Math.max(1, state.alEpisodes.length, maxOrd);
    }
    if (v && v.kind === 'kodik') {
      if (v.isMovie) return 1;
      const alLen = Array.isArray(state.alEpisodes) ? state.alEpisodes.length : 0;
      return Math.max(1, v.episodesCount || 0, kodikReportedMaxEp, totalHint, alLen, currentEpisode);
    }
    const alLen = Array.isArray(state.alEpisodes) ? state.alEpisodes.length : 0;
    const kMax = voices.reduce((m, item) => Math.max(m, item.episodesCount || 0), 0);
    return Math.max(1, alLen, kMax, kodikReportedMaxEp, totalHint, currentEpisode);
  }

  function getNextEpisodeNumber(curEp) {
    const v = getActiveVoice();
    if (v && v.kind === 'al' && Array.isArray(state.alEpisodes) && state.alEpisodes.length > 0) {
      const ords = state.alEpisodes.map((ep, idx) => Number(ep.ordinal) || (idx + 1));
      const idx = ords.indexOf(curEp);
      if (idx >= 0 && idx + 1 < ords.length) return ords[idx + 1];
      const higher = ords.find(o => o > curEp);
      return higher !== undefined ? higher : null;
    }
    const maxEp = computeMaxEpisodes();
    return curEp < maxEp ? (curEp + 1) : null;
  }

  function hasNextEpisode() {
    return getNextEpisodeNumber(currentEpisode) !== null;
  }

  function syncPickerButtons() {
    if (voicePickerBtn && voiceSelect) {
      const idx = voiceSelect.selectedIndex >= 0 ? voiceSelect.selectedIndex : 0;
      const opt = voiceSelect.options[idx];
      const lbl = opt ? opt.textContent : trUi('Озвучка', 'Audio');
      voicePickerBtn.textContent = lbl + ' ▾';
      voicePickerBtn.disabled = voiceSelect.disabled || voiceSelect.options.length === 0;
    }
    if (episodePickerBtn && episodeSelect) {
      const idx = episodeSelect.selectedIndex >= 0 ? episodeSelect.selectedIndex : 0;
      const opt = episodeSelect.options[idx];
      const lbl = opt ? opt.textContent : trUi('Серия 1', 'Ep 1');
      episodePickerBtn.textContent = lbl + ' ▾';
      episodePickerBtn.disabled = episodeSelect.options.length === 0;
    }
  }
  if (voicePickerBtn) {
    voicePickerBtn.addEventListener('click', (e) => {
      e.preventDefault();
      e.stopPropagation();
      if (!voiceSelect || voiceSelect.disabled) return;
      const items = [];
      for (let i = 0; i < voiceSelect.options.length; i++) {
        const o = voiceSelect.options[i];
        if (!o.value || o.value === '__loading_kodik__' || o.disabled) continue;
        items.push({ id: o.value, label: o.textContent || o.value });
      }
      if (window.LainyPlayer && typeof window.LainyPlayer.openVoicePicker === 'function') {
        window.LainyPlayer.openVoicePicker(JSON.stringify(items), activeVoiceId || voiceSelect.value || '');
      }
    });
  }
  if (episodePickerBtn) {
    episodePickerBtn.addEventListener('click', (e) => {
      e.preventDefault();
      e.stopPropagation();
      if (!episodeSelect || episodeSelect.options.length === 0) return;
      const items = [];
      for (let i = 0; i < episodeSelect.options.length; i++) {
        const o = episodeSelect.options[i];
        const v = Number(o.value);
        if (!Number.isFinite(v) || v <= 0) continue;
        items.push({ value: v, label: o.textContent || String(v) });
      }
      if (window.LainyPlayer && typeof window.LainyPlayer.openEpisodePicker === 'function') {
        window.LainyPlayer.openEpisodePicker(JSON.stringify(items), Number(currentEpisode) || 1);
      }
    });
  }
  window.__lainyPickVoice = function(id) {
    if (!voiceSelect || !id) return;
    voiceSelect.value = id;
    voiceSelect.dispatchEvent(new Event('change'));
    syncPickerButtons();
  };
  window.__lainyPickEpisode = function(ep) {
    if (!episodeSelect || !ep) return;
    episodeSelect.value = String(ep);
    episodeSelect.dispatchEvent(new Event('change'));
    syncPickerButtons();
  };
  function renderVoiceSelect() {
    voiceSelect.innerHTML = '';
    if (voices.length === 0) {
      const opt = document.createElement('option');
      opt.value = '';
      if (state.loadingKodik) {
        opt.textContent = trUi('⏳ Поиск озвучек Kodik...', '⏳ Loading Kodik dubs...');
      } else if (state.loadingAl) {
        opt.textContent = trUi('⏳ Поиск озвучек AniLiberty...', '⏳ Loading AniLiberty dubs...');
      } else {
        opt.textContent = trUi('Озвучки не найдены', 'No audio tracks found');
      }
      voiceSelect.appendChild(opt);
      voiceSelect.disabled = true;
      syncPickerButtons();
      return;
    }
    voiceSelect.disabled = false;
    if (state.loadingKodik) {
      const loadingOpt = document.createElement('option');
      loadingOpt.value = '__loading_kodik__';
      loadingOpt.textContent = trUi('⏳ Поиск озвучек Kodik...', '⏳ Loading Kodik dubs...');
      loadingOpt.disabled = true;
      voiceSelect.appendChild(loadingOpt);
    }
    voices.forEach(v => {
      const opt = document.createElement('option');
      opt.value = v.id;
      opt.textContent = v.label;
      if (v.id === activeVoiceId) opt.selected = true;
      voiceSelect.appendChild(opt);
    });
    syncPickerButtons();
  }

  function renderEpisodeSelect() {
    const maxEp = computeMaxEpisodes();
    if (currentEpisode > maxEp) currentEpisode = maxEp;
    if (currentEpisode < 1) currentEpisode = 1;
    const watchedSet = new Set(Array.isArray(state.watchedEpisodes) ? state.watchedEpisodes.map(Number) : []);
    episodeSelect.innerHTML = '';
    const v = getActiveVoice();
    if (v && v.kind === 'al' && Array.isArray(state.alEpisodes) && state.alEpisodes.length > 0) {
      state.alEpisodes.forEach((ep, idx) => {
        const num = Number(ep.ordinal) || (idx + 1);
        const opt = document.createElement('option');
        opt.value = String(num);
        opt.textContent = trUi('Серия ', 'Ep ') + (ep.label || num) + (watchedSet.has(num) ? ' ✓' : '');
        if (num === currentEpisode) opt.selected = true;
        episodeSelect.appendChild(opt);
      });
      if (!Array.from(episodeSelect.options).some(o => Number(o.value) === currentEpisode)) {
        const firstVal = Number(episodeSelect.options[0] && episodeSelect.options[0].value) || 1;
        currentEpisode = firstVal;
        episodeSelect.value = String(firstVal);
      }
    } else {
      for (let i = 1; i <= maxEp; i++) {
        const opt = document.createElement('option');
        opt.value = String(i);
        opt.textContent = trUi('Серия ', 'Ep ') + i + (watchedSet.has(i) ? ' ✓' : '');
        if (i === currentEpisode) opt.selected = true;
        episodeSelect.appendChild(opt);
      }
    }
    prevEpBtn.disabled = currentEpisode <= 1;
    nextEpBtn.disabled = !hasNextEpisode();
    syncPickerButtons();
  }

  function destroyHls() {
    if (hlsInstance) { try { hlsInstance.destroy(); } catch (_) {} hlsInstance = null; }
  }

  function stopHlsVideo() {
    destroyHls();
    try { video.pause(); video.removeAttribute('src'); video.load(); } catch (_) {}
    video.style.display = 'none';
    activeStreamKey = '';
  }

  function stopKodikFrame() {
    kodikLoadSeq++;
    if (kodikEpSwitchTimer) { clearTimeout(kodikEpSwitchTimer); kodikEpSwitchTimer = null; }
    if (kodikErrorFallbackTimer) { clearTimeout(kodikErrorFallbackTimer); kodikErrorFallbackTimer = null; }
    kodikFrame.style.display = 'none';
    if (kodikFrame.src && kodikFrame.src !== 'about:blank') kodikFrame.src = 'about:blank';
    activeKodikSrc = '';
    pendingKodikSeekSec = 0;
    pendingKodikSeekAttempts = 0;
    lastKodikSeekSentMs = 0;
    pendingKodikAutoPlay = false;
    kodikAdPlaying = false;
    pendingKodikTargetEp = 0;
    pendingKodikEpSwitchAttempts = 0;
  }

  function pickAlEpisodeObject(epNum) {
    const eps = Array.isArray(state.alEpisodes) ? state.alEpisodes : [];
    if (eps.length === 0) return null;
    let found = eps.find(e => Number(e.ordinal) === epNum);
    if (!found) found = eps[Math.max(0, Math.min(eps.length - 1, epNum - 1))];
    return found || null;
  }

  function pickExactAlEpisodeObject(epNum) {
    const eps = Array.isArray(state.alEpisodes) ? state.alEpisodes : [];
    if (eps.length === 0) return null;
    const byOrd = eps.find(e => Number(e.ordinal) === epNum);
    if (byOrd) return byOrd;
    if (epNum >= 1 && epNum <= eps.length) {
      const candidate = eps[epNum - 1];
      if (!candidate || candidate.ordinal === undefined || candidate.ordinal === null || Number(candidate.ordinal) === epNum) {
        return candidate || null;
      }
    }
    return null;
  }

  function pickHlsUrl(epObj, quality) {
    if (!epObj) return null;
    if (quality === 1080) return epObj.hls1080 || epObj.hls720 || epObj.hls480 || null;
    if (quality === 720) return epObj.hls720 || epObj.hls1080 || epObj.hls480 || null;
    return epObj.hls480 || epObj.hls720 || epObj.hls1080 || null;
  }

  function playAniLiberty(resumeTimeOverride, shouldAutoPlay) {
    if (adGate(() => playAniLiberty(resumeTimeOverride, shouldAutoPlay))) return;
    fetchAniSkipTimes(state.shikimoriId, currentEpisode);
    stopKodikFrame();
    if (mirrorSelect) mirrorSelect.style.display = 'none';
    qualitySelect.style.display = 'inline-block';
    qualitySelect.value = String(selectedQuality);
    const epObj = pickAlEpisodeObject(currentEpisode);
    const url = pickHlsUrl(epObj, selectedQuality);
    if (!url) {
      stopHlsVideo();
      showStatus('Нет HLS-потока для выбранной серии.', false);
      return;
    }
    hideStatus();
    video.style.display = 'block';
    try { window.LainyPlayer?.onBrowserUrl(url); } catch (_) {}

    const streamKey = currentEpisode + ':' + url;
    if (activeStreamKey === streamKey) return;
    activeStreamKey = streamKey;

    const rawSeek = (resumeTimeOverride !== null && resumeTimeOverride !== undefined)
      ? parseTimeSec(resumeTimeOverride)
      : pendingSeekSec;
    const seekSec = Number.isFinite(rawSeek) && rawSeek > 0 ? rawSeek : 0;
    if (resumeTimeOverride === 0) {
      pendingSeekSec = 0;
      resumeSeekCompleted = true;
    } else if (seekSec > 2) {
      pendingSeekSec = seekSec;
      resumeSeekCompleted = false;
    }
    pendingAlSeekSec = seekSec > 2 ? Math.floor(seekSec) : 0;
    lastProgressMs = 0;
    alEndedForEp = -1;

    destroyHls();
    let didSeek = false;
    function cleanupSeekListeners() {
      video.removeEventListener('loadedmetadata', applySeek);
      video.removeEventListener('loadeddata', applySeek);
      video.removeEventListener('canplay', applySeek);
    }
    function applySeek() {
      if (didSeek || seekSec <= 2) {
        pendingAlSeekSec = 0;
        if (seekSec <= 2) pendingSeekSec = 0;
        resumeSeekCompleted = true;
        cleanupSeekListeners();
        return;
      }
      if (video.readyState < 1) return;
      try {
        const dur = getVideoDurationSec();
        if (dur <= 0 || seekSec < dur - 2) {
          video.currentTime = seekSec;
        }
        didSeek = true;
        pendingAlSeekSec = 0;
        pendingSeekSec = 0;
        resumeSeekCompleted = true;
        cleanupSeekListeners();
      } catch (_) {}
    }

    if (seekSec > 2) {
      video.addEventListener('loadedmetadata', applySeek);
      video.addEventListener('loadeddata', applySeek);
      video.addEventListener('canplay', applySeek);
    }

    if (window.Hls && Hls.isSupported()) {
      hlsInstance = new Hls();
      hlsInstance.loadSource(url);
      hlsInstance.attachMedia(video);
      hlsInstance.on(Hls.Events.MANIFEST_PARSED, () => {
        applySeek();
        if (shouldAutoPlay !== false) video.play().catch(() => {});
      });
    } else {
      video.src = url;
      if (shouldAutoPlay !== false) video.play().catch(() => {});
    }
  }

  function buildKodikEmbedUrl(voiceObj, epNum, mirrorHost, opts) {
    const options = opts || {};
    const eff = resolveEffectiveKodikVoice(voiceObj);
    let base = rewriteKodikMirror(options.overrideBaseUrl || eff.baseUrl || '', mirrorHost || activeKodikMirror);
    if (!base) return '';
    const isSingleEpisodeUrl = base.toLowerCase().indexOf('/seria/') !== -1;
    const qIdx = base.indexOf('?');
    let keptParts = [];
    let existingSeason = 0;
    if (qIdx >= 0) {
      keptParts = base.slice(qIdx + 1).split('&').filter(p => {
        if (!p) return false;
        const eqIdx = p.indexOf('=');
        const k = (eqIdx >= 0 ? p.slice(0, eqIdx) : p).toLowerCase();
        if (k === 'season' && eqIdx >= 0) {
          const parsedS = Number(decodeURIComponent(p.slice(eqIdx + 1)));
          if (Number.isFinite(parsedS) && parsedS > 0) existingSeason = parsedS;
          return false;
        }
        return k !== 'episode' && k !== 'start_from' && k !== 'auto_play' && k !== 'autoplay' && k !== 'translation_id' && k !== 'hide_selectors';
      });
      base = base.slice(0, qIdx);
    }
    const params = keptParts.slice();
    const targetSeason = Math.max(
      1,
      Number(options.season) || existingSeason || Number(eff.season) || Number(kodikActiveSeason) || 1
    );
    if (!eff.isMovie && !isSingleEpisodeUrl) {
      params.push('season=' + encodeURIComponent(String(targetSeason)));
      params.push('episode=' + encodeURIComponent(String(epNum)));
    }
    if (eff.translationId && !isSingleEpisodeUrl) {
      params.push('translation_id=' + encodeURIComponent(String(eff.translationId)));
    }
    const rawStart = options.resumeTimeSec !== undefined ? options.resumeTimeSec : options.startFrom;
    const startSec = Math.max(0, Math.floor(Number(rawStart) || 0));
    if (startSec > 0) {
      params.push('start_from=' + encodeURIComponent(String(startSec)));
    }
    if (options.autoPlay) {
      params.push('auto_play=true');
    }
    return params.length ? (base + '?' + params.join('&')) : base;
  }

  function playKodik(voiceObj, forceReload, opts) {
    const options = opts || {};
    if (adGate(() => playKodik(voiceObj, forceReload, options))) return;
    if (isWinFullscreen) {
      try { window.LainyPlayer?.notifyEpisodeSwitch(); } catch (_) {}
    }
    fetchAniSkipTimes(state.shikimoriId, currentEpisode);
    stopHlsVideo();
    qualitySelect.style.display = 'none';
    if (mirrorSelect) mirrorSelect.style.display = 'none';

    const eff = resolveEffectiveKodikVoice(voiceObj);
    const resolvedSeason = Math.max(1, Number(options.season) || Number(eff.season) || Number(kodikActiveSeason) || 1);
    kodikActiveSeason = resolvedSeason;

    const rawSeek = (options.resumeTimeSec !== null && options.resumeTimeSec !== undefined)
      ? parseTimeSec(options.resumeTimeSec)
      : (pendingSeekSec > 0
        ? pendingSeekSec
        : (pendingKodikSeekSec > 0 && currentEpisode === initialResumeEp ? pendingKodikSeekSec : 0));
    const seekSec = Number.isFinite(rawSeek) && rawSeek > 0 ? Math.floor(rawSeek) : 0;

    const embedUrl = buildKodikEmbedUrl(voiceObj, currentEpisode, activeKodikMirror, {
      resumeTimeSec: seekSec > 0 ? seekSec : 0,
      autoPlay: !!options.autoPlay,
      season: resolvedSeason,
      overrideBaseUrl: options.overrideBaseUrl
    });
    try { window.LainyPlayer?.onBrowserUrl(embedUrl); } catch (_) {}
    if (!forceReload && activeKodikSrc === embedUrl && kodikFrame.style.display === 'block') return;

    if (kodikEpSwitchTimer) { clearTimeout(kodikEpSwitchTimer); kodikEpSwitchTimer = null; }
    if (kodikErrorFallbackTimer) { clearTimeout(kodikErrorFallbackTimer); kodikErrorFallbackTimer = null; }

    activeKodikSrc = embedUrl;
    kodikCurrentTimeSec = 0;
    kodikDurationSec = 0;
    kodikEndedForEp = -1;
    kodikAdPlaying = false;
    lastKodikReportMs = 0;
    pendingKodikSeekSec = seekSec > 0 ? seekSec : 0;
    pendingKodikSeekAttempts = 0;
    pendingKodikSeekSentAfterPlay = false;
    kodikPlayStarted = false;
    lastKodikSeekSentMs = 0;
    pendingKodikAutoPlay = !!options.autoPlay;
    pendingKodikTargetEp = eff.isMovie ? 0 : currentEpisode;
    if (!options.preserveEpSwitchAttempts) {
      pendingKodikEpSwitchAttempts = 0;
    }
    kodikLoadedAtMs = Date.now();
    const seq = ++kodikLoadSeq;
    kodikFrame.style.display = 'block';
    updateTimecodeBadge(seekSec, 0);
    fitKodikViewport();
    showStatus(trUi('Подключение к плееру Kodik...', 'Connecting to Kodik player...'), false, true);
    console.log('[LainyPlayer] playKodik anime_id=' + effectiveAnimeId() + ' episode=' + currentEpisode + ' season=' + resolvedSeason + ' voice=' + (voiceObj ? voiceObj.label : '') + ' trId=' + (kodikActiveTranslationId || (voiceObj && voiceObj.translationId) || '') + ' seekSec=' + seekSec + ' embedUrl=' + embedUrl);

    kodikFrame.onload = () => {
      if (seq === kodikLoadSeq && activeKind === 'kodik') {
        hideStatus();
        console.log('[LainyPlayer] kodikFrame onload anime_id=' + effectiveAnimeId() + ' ep=' + currentEpisode + ' season=' + resolvedSeason + ' pendingSeek=' + pendingKodikSeekSec + ' autoPlay=' + pendingKodikAutoPlay);
        if (pendingKodikAutoPlay) {
          setTimeout(() => {
            if (seq === kodikLoadSeq && activeKind === 'kodik' && pendingKodikAutoPlay) {
              sendKodikCommand('play');
            }
          }, 500);
        }
        if (pendingKodikSeekSec > 0) {
          const targetSeek = pendingKodikSeekSec;
          setTimeout(() => {
            if (seq === kodikLoadSeq && activeKind === 'kodik' && !kodikAdPlaying && pendingKodikSeekSec === targetSeek && kodikCurrentTimeSec < targetSeek - 5) {
              tryPendingKodikSeek(true);
            }
          }, 1200);
        }
      }
    };
    kodikFrame.onerror = () => {
      if (seq !== kodikLoadSeq || activeKind !== 'kodik') return;
      console.error('[LainyPlayer] kodikFrame onerror anime_id=' + effectiveAnimeId() + ' ep=' + currentEpisode + ' embedUrl=' + embedUrl);
      showStatus(trUi('Не удалось загрузить плеер Kodik. Нажмите «Повторить» или откройте в браузере.', 'Failed to load Kodik player. Tap Retry or open in browser.'), true, false);
    };
    kodikFrame.src = embedUrl;
  }

  function activateVoice(voiceId, opts) {
    const options = opts || {};
    const v = voices.find(item => item.id === voiceId);
    if (!v) return;
    activeVoiceId = v.id;
    activeKind = v.kind;
    if (options.userAction) kodikFallbackRedirected = false;
    if (v.kind === 'kodik') {
      if (Number(v.season) > 0) kodikActiveSeason = Number(v.season);
      if (!v.isFallback && !isGenericFallbackVoiceLabel(v.label)) {
        if (v.translationId) kodikActiveTranslationId = String(v.translationId).trim();
        else if (options.userAction) kodikActiveTranslationId = null;
        kodikActiveTranslationTitle = v.label;
        kodikActiveEmbedUrl = isKodikContainerUrl(v.embedUrl) ? canonicalKodikBaseUrl(v.embedUrl) : '';
      } else if (options.userAction) {
        kodikActiveTranslationId = null;
        kodikActiveTranslationTitle = '';
        kodikActiveEmbedUrl = '';
      }
    }
    renderVoiceSelect();
    renderEpisodeSelect();
    if (v.kind === 'al') {
      playAniLiberty(options.resumeTime, options.autoPlay);
    } else {
      playKodik(v, !!options.forceReload, { resumeTimeSec: options.resumeTime, autoPlay: options.autoPlay });
    }
    if (options.userAction) {
      const bUrl = v.kind === 'kodik'
        ? buildKodikEmbedUrl(v, currentEpisode)
        : (pickHlsUrl(pickAlEpisodeObject(currentEpisode), selectedQuality) || state.kodikBrowserUrl || '');
      const saveDub = !v.isFallback && !isGenericFallbackVoiceLabel(v.label);
      const resumeSec = Math.max(0, Math.floor(Number(options.resumeTime) || 0));
      const playerSource = v.kind === 'kodik' ? 'kodik' : 'anilibria';
      const trId = v.kind === 'kodik'
        ? (kodikActiveTranslationId || (v.translationId ? String(v.translationId).trim() : ''))
        : '';
      try {
        window.LainyPlayer?.onVoiceChange(
          currentEpisode,
          resumeSec,
          saveDub ? v.label : '',
          bUrl,
          saveDub,
          playerSource,
          trId,
          'manual'
        );
      } catch (_) {}
    }
  }

  function evaluateSelection() {
    voices = buildVoices(state);
    renderVoiceSelect();
    renderEpisodeSelect();

    if (userSelectedVoice && activeVoiceId && voices.some(v => v.id === activeVoiceId)) return;

    const prefSource = getPreferredSource();
    const hasShikimoriId = Number(state.shikimoriId) > 0;
    const alVoice = voices.find(v => v.kind === 'al') || null;
    const directKodik = voices.find(v => v.kind === 'kodik' && !v.isFallback && isDirectKodikMediaUrl(v.embedUrl))
      || voices.find(v => v.kind === 'kodik' && !v.isFallback)
      || null;
    const anyKodik = voices.find(v => v.kind === 'kodik') || null;

    if (!userSelectedVoice && prefSource === 'kodik') {
      const prefKodik = findPreferredKodikVoice();
      if (prefKodik) {
        if (activeVoiceId !== prefKodik.id) {
          if (deferredPickTimer) { clearTimeout(deferredPickTimer); deferredPickTimer = null; }
          activateVoice(prefKodik.id, { userAction: false });
        }
        return;
      }

      // Never launch kodik.ydns.eu or AniLiberty while Kodik catalog is still loading.
      if (state.loadingKodik) {
        const hasSpecificDub = !!(String(state.preferredTranslationId || '').trim()
          || (String(state.preferredDub || '').trim() && !isGenericFallbackVoiceLabel(state.preferredDub)));
        showStatus(
          hasSpecificDub
            ? trUi('Восстановление озвучки Kodik...', 'Restoring Kodik audio...')
            : (hasShikimoriId ? trUi('Загрузка плеера Kodik...', 'Loading Kodik player...') : trUi('Поиск Shikimori ID и озвучек Kodik...', 'Finding Shikimori ID and Kodik dubs...')),
          false,
          true
        );
        return;
      }

      if (activeVoiceId && activeKind === 'kodik' && voices.some(v => v.id === activeVoiceId)) return;

      const chosenKodik = directKodik || anyKodik;
      if (chosenKodik) {
        if (deferredPickTimer) { clearTimeout(deferredPickTimer); deferredPickTimer = null; }
        activateVoice(chosenKodik.id, { userAction: false });
        return;
      }

      if (alVoice) {
        if (deferredPickTimer) { clearTimeout(deferredPickTimer); deferredPickTimer = null; }
        activateVoice(alVoice.id, { userAction: false });
        return;
      }
      if (state.loadingAl) {
        showStatus(trUi('Kodik недоступен — подключение к AniLiberty (1080p)...', 'Kodik unavailable — switching to AniLiberty (1080p)...'), false, true);
        return;
      }
    } else if (!userSelectedVoice) {
      if (alVoice) {
        if (activeVoiceId !== alVoice.id) {
          if (deferredPickTimer) { clearTimeout(deferredPickTimer); deferredPickTimer = null; }
          activateVoice(alVoice.id, { userAction: false });
        }
        return;
      }

      if (state.loadingAl && !activeVoiceId) {
        showStatus(trUi('Подключение к AniLiberty (1080p)...', 'Connecting to AniLiberty (1080p)...'), false, true);
        return;
      }

      if (activeVoiceId && voices.some(v => v.id === activeVoiceId)) return;

      if (directKodik) {
        if (deferredPickTimer) { clearTimeout(deferredPickTimer); deferredPickTimer = null; }
        activateVoice(directKodik.id, { userAction: false });
        return;
      }

      if (state.loadingKodik && !activeVoiceId) {
        showStatus(hasShikimoriId ? 'Загрузка плеера Kodik...' : 'Поиск Shikimori ID и озвучек...', false, true);
        return;
      }

      if (anyKodik) {
        if (deferredPickTimer) { clearTimeout(deferredPickTimer); deferredPickTimer = null; }
        activateVoice(anyKodik.id, { userAction: false });
        return;
      }
    }

    if (activeVoiceId && voices.some(v => v.id === activeVoiceId)) return;

    if (voices.length > 0) {
      activateVoice(voices[0].id, { userAction: false });
    } else {
      showStatus(state.kodikError || 'Не удалось загрузить ни одну озвучку для этого тайтла.', false, false);
    }
  }

  window.__lainyUpdateSources = function(nextState) {
    if (!nextState || nextState.token !== state.token) return;
    const prevVoice = getActiveVoice();
    const prevPrefSource = state.preferredSource;
    const prevPrefDub = state.preferredDub;
    const prevPrefTrId = state.preferredTranslationId;
    state = nextState;
    applyPlayerLang();
    let resumeStateUpdated = false;
    let pendingUpdatedResumeSec = 0;
    if (!hasPlaybackActivity) {
      const nextEp = Math.max(1, Number(state.initialEpisode) || 1);
      const nextSec = Math.max(0, Number(parseTimeSec(state.initialTimeSec)) || 0);
      const curBestSeek = Math.max(pendingSeekSec, pendingKodikSeekSec, pendingAlSeekSec, 0);
      if (nextEp !== currentEpisode || (nextSec > 0 && Math.abs(nextSec - curBestSeek) >= 3)) {
        currentEpisode = nextEp;
        initialResumeEp = nextEp;
        pendingSeekSec = nextSec;
        pendingKodikSeekSec = nextSec;
        pendingAlSeekSec = nextSec;
        resumeSeekCompleted = nextSec <= 2;
        pendingUpdatedResumeSec = nextSec;
        resumeStateUpdated = true;
        updateTimecodeBadge(nextSec, 0);
      }
    }
    if (userSelectedVoice) {
      state.preferredSource = prevPrefSource;
      state.preferredDub = prevPrefDub;
      state.preferredTranslationId = prevPrefTrId;
    } else if (getPreferredSource() === 'kodik') {
      const nextTrId = String(state.preferredTranslationId || '').trim();
      const nextDub = String(state.preferredDub || '').trim();
      if (nextTrId && (nextTrId !== prevPrefTrId || !kodikActiveTranslationId)) kodikActiveTranslationId = nextTrId;
      if (nextDub && !isGenericFallbackVoiceLabel(nextDub) && (nextDub !== prevPrefDub || !kodikActiveTranslationTitle)) kodikActiveTranslationTitle = nextDub;
    }
    if (Array.isArray(state.watchedEpisodes)) {
      state.watchedEpisodes.forEach(ep => autoMarkedWatchedSet.add(Number(ep)));
    }
    if (isAdsBlocked() && adActive && adFinishFn) adFinishFn();
    voices = buildVoices(state);
    if (activeVoiceId && !voices.some(v => v.id === activeVoiceId) && prevVoice) {
      let rematched = null;
      if (prevVoice.kind === 'al') {
        rematched = voices.find(v => v.kind === 'al') || null;
      } else if (prevVoice.kind === 'kodik') {
        rematched = findMatchingKodikVoice(
          kodikActiveTranslationId || prevVoice.translationId,
          kodikActiveTranslationTitle || (prevVoice.isFallback ? '' : prevVoice.label),
          kodikActiveEmbedUrl || prevVoice.embedUrl
        );
        if (!rematched && prevVoice.isFallback) {
          rematched = voices.find(v => v.kind === 'kodik' && v.isFallback) || null;
        }
      }
      if (rematched) {
        activeVoiceId = rematched.id;
        activeKind = rematched.kind;
      }
    }
    renderEpisodeSelect();
    const prefSourceNow = getPreferredSource();
    const prefNow = !userSelectedVoice ? findVoiceByPreferredDub(state.preferredDub) : null;
    const activeStillExists = !!(activeVoiceId && voices.some(v => v.id === activeVoiceId));
    const sourceMismatch = !userSelectedVoice && (
      (prefSourceNow === 'kodik' && activeKind === 'al')
      || (prefSourceNow === 'anilibria' && activeKind === 'kodik')
    );
    if (sourceMismatch && prefSourceNow === 'kodik' && state.loadingKodik) {
      stopHlsVideo();
      activeVoiceId = null;
      activeKind = null;
    }
    if (!activeStillExists || sourceMismatch || (!hasPlaybackActivity && prefNow && activeVoiceId !== prefNow.id)) {
      evaluateSelection();
    } else if (resumeStateUpdated && activeVoiceId) {
      renderVoiceSelect();
      renderEpisodeSelect();
      activateVoice(activeVoiceId, {
        userAction: false,
        forceReload: true,
        resumeTime: pendingUpdatedResumeSec
      });
    } else {
      renderVoiceSelect();
      renderEpisodeSelect();
    }
  };

  voiceSelect.addEventListener('change', () => {
    if (voiceSelect.value && voiceSelect.value !== '__loading_kodik__') {
      const liveSnap = captureLiveNonZeroProgress();
      if (liveSnap && liveSnap.sec > 0) {
        sendProgressToBridge(liveSnap.ep, liveSnap.sec, liveSnap.dur, true, 'switch_voice');
      }
      const keepResumeSec = (liveSnap && liveSnap.sec > 0)
        ? liveSnap.sec
        : Math.max(0, Math.floor(pendingSeekSec || pendingKodikSeekSec || pendingAlSeekSec || 0));
      userSelectedVoice = true;
      const v = voices.find(item => item.id === voiceSelect.value);
      if (v) {
        if (v.kind === 'kodik') {
          state.preferredSource = 'kodik';
          if (!v.isFallback) {
            kodikActiveTranslationId = v.translationId ? String(v.translationId).trim() : null;
            kodikActiveTranslationTitle = v.label;
            kodikActiveEmbedUrl = isKodikContainerUrl(v.embedUrl) ? canonicalKodikBaseUrl(v.embedUrl) : '';
            state.preferredDub = v.label;
            state.preferredTranslationId = kodikActiveTranslationId || '';
          } else {
            kodikActiveTranslationId = null;
            kodikActiveTranslationTitle = '';
            kodikActiveEmbedUrl = '';
            state.preferredDub = '';
            state.preferredTranslationId = '';
          }
        } else {
          state.preferredSource = 'anilibria';
          state.preferredDub = v.label;
          state.preferredTranslationId = '';
        }
      }
      pendingSeekSec = keepResumeSec;
      cancelAutoNextCountdown(false);
      hideSkipSegmentBtn();
      activateVoice(voiceSelect.value, {
        userAction: true,
        forceReload: true,
        resumeTime: keepResumeSec > 0 ? keepResumeSec : undefined
      });
    }
  });

  function switchEpisode(nextEp, opts) {
    const options = opts || {};
    const maxEp = computeMaxEpisodes();
    const clamped = Math.max(1, Math.min(maxEp, nextEp));
    if (clamped === currentEpisode) return;
    const prevSnap = captureLiveNonZeroProgress();
    if (prevSnap && prevSnap.sec > 0) {
      checkWatchedThreshold(prevSnap.ep, prevSnap.sec, prevSnap.dur);
      sendProgressToBridge(prevSnap.ep, prevSnap.sec, prevSnap.dur, true, 'switch_episode');
    }
    let v = getActiveVoice();
    if (v && v.kind === 'kodik') {
      const matched = findMatchingKodikVoice(
        kodikActiveTranslationId || (v.isFallback ? state.preferredTranslationId : v.translationId),
        kodikActiveTranslationTitle || (v.isFallback ? state.preferredDub : v.label),
        kodikActiveEmbedUrl
      );
      if (matched) {
        v = matched;
        activeVoiceId = matched.id;
        if (matched.translationId) kodikActiveTranslationId = String(matched.translationId).trim();
        if (!isGenericFallbackVoiceLabel(matched.label)) kodikActiveTranslationTitle = matched.label;
        if (isKodikContainerUrl(matched.embedUrl)) kodikActiveEmbedUrl = canonicalKodikBaseUrl(matched.embedUrl);
      }
    }
    const effKodik = (v && v.kind === 'kodik') ? resolveEffectiveKodikVoice(v) : null;
    const epPlayerSource = v ? (v.kind === 'kodik' ? 'kodik' : 'anilibria') : getPreferredSource();
    const epTrId = (v && v.kind === 'kodik')
      ? String((effKodik && effKodik.translationId) || kodikActiveTranslationId || (v.translationId || '') || (getPreferredSource() === 'kodik' ? (state.preferredTranslationId || '') : '')).trim()
      : '';
    const effectiveVoiceLabel = (v && v.kind === 'kodik')
      ? (
          (effKodik && !isGenericFallbackVoiceLabel(effKodik.translationTitle) ? effKodik.translationTitle : '')
          || (!v.isFallback && !isGenericFallbackVoiceLabel(v.label) ? v.label : '')
          || (!isGenericFallbackVoiceLabel(kodikActiveTranslationTitle) ? kodikActiveTranslationTitle : '')
          || (getPreferredSource() === 'kodik' && !isGenericFallbackVoiceLabel(state.preferredDub) ? String(state.preferredDub).trim() : '')
          || ''
        )
      : (v ? v.label : '');
    if (v) {
      userSelectedVoice = true;
      state.preferredSource = epPlayerSource;
      if (effectiveVoiceLabel) state.preferredDub = effectiveVoiceLabel;
      if (epPlayerSource === 'kodik') {
        if (epTrId) {
          kodikActiveTranslationId = epTrId;
          state.preferredTranslationId = epTrId;
        }
        if (effectiveVoiceLabel) kodikActiveTranslationTitle = effectiveVoiceLabel;
      }
    }
    currentEpisode = clamped;
    pendingSeekSec = 0;
    pendingAlSeekSec = 0;
    pendingKodikSeekSec = 0;
    pendingKodikSeekAttempts = 0;
    pendingKodikSeekSentAfterPlay = false;
    kodikPlayStarted = false;
    resumeSeekCompleted = true;
    lastKodikSeekSentMs = 0;
    lastProgressMs = 0;
    lastKodikReportMs = 0;
    clearNonZeroProgressCache();
    kodikCurrentTimeSec = 0;
    kodikDurationSec = 0;
    kodikEndedForEp = -1;
    alEndedForEp = -1;
    autoSkippedOpEp = -1;
    nextEpCancelledForEp = -1;
    cancelAutoNextCountdown(false);
    hideSkipSegmentBtn();
    updateTimecodeBadge(0, 0);
    renderVoiceSelect();
    renderEpisodeSelect();
    const epReason = options.reason === 'auto_next' ? 'auto_next' : 'manual';
    const directEpUrl = (v && v.kind === 'kodik' && v.episodeUrls && v.episodeUrls[String(currentEpisode)])
      ? v.episodeUrls[String(currentEpisode)]
      : '';
    if (v && v.kind === 'kodik') {
      kodikPinnedForEpSwitchUntilMs = Date.now() + 8000;
      kodikEpSwitchRedirected = false;
    }
    console.log('[LainyPlayer] switchEpisode ep=' + currentEpisode + ' source=' + epPlayerSource + ' voice=' + (effectiveVoiceLabel || (v ? v.label : '')) + ' trId=' + epTrId + ' reason=' + epReason);
    try { window.LainyPlayer?.onEpisodeChange(currentEpisode, effectiveVoiceLabel, epPlayerSource, epTrId, epReason); } catch (_) {}
    if (v) {
      if (v.kind === 'al') playAniLiberty(0, options.autoPlay !== false);
      else playKodik(v, true, {
        autoPlay: options.autoPlay !== false,
        resumeTimeSec: 0,
        overrideBaseUrl: directEpUrl || undefined
      });
    }
  }

  episodeSelect.addEventListener('change', () => {
    const ep = Number(episodeSelect.value);
    if (Number.isFinite(ep) && ep > 0) switchEpisode(ep, { autoPlay: true });
  });
  prevEpBtn.addEventListener('click', () => switchEpisode(currentEpisode - 1, { autoPlay: true }));
  nextEpBtn.addEventListener('click', () => {
    const targetEp = getNextEpisodeNumber(currentEpisode);
    if (targetEp !== null) switchEpisode(targetEp, { autoPlay: true });
  });

  qualitySelect.addEventListener('change', () => {
    const q = Number(qualitySelect.value);
    if (q === 1080 || q === 720 || q === 480) {
      selectedQuality = q;
      if (activeKind === 'al') {
        const liveSnap = captureLiveNonZeroProgress();
        if (liveSnap && liveSnap.sec > 0) {
          sendProgressToBridge(liveSnap.ep, liveSnap.sec, liveSnap.dur, true, 'switch_quality');
        }
        const curSec = liveSnap ? liveSnap.sec : Math.max(0, Math.floor(video.currentTime || 0));
        const shouldPlay = !video.paused && !video.ended;
        activeStreamKey = '';
        playAniLiberty(curSec, shouldPlay);
      }
    }
  });

  retryBtn.addEventListener('click', () => {
    const v = getActiveVoice();
    if (v && v.kind === 'kodik') playKodik(v, true, { resumeTimeSec: kodikCurrentTimeSec, autoPlay: true });
    else if (v && v.kind === 'al') { activeStreamKey = ''; playAniLiberty(Math.floor(video.currentTime || 0), true); }
  });

  let hasPlaybackActivity = false;

  window.__lainyReadProgress = function(pauseAndTeardown) {
    const snap = captureLiveNonZeroProgress();
    if (pauseAndTeardown) {
      playerClosingTeardown = true;
      try { if (activeKind === 'al' && !video.paused) video.pause(); } catch (_) {}
      try { if (activeKind === 'kodik') sendKodikCommand('pause'); } catch (_) {}
    }
    if (!snap || snap.sec <= 0) return '';
    return JSON.stringify(snap);
  };

  window.__lainyFlushProgress = function(immediate, reason) {
    if (playerClosingTeardown) return false;
    if (!hasPlaybackActivity && lastKnownNonZeroSec <= 0) return false;
    const snap = captureLiveNonZeroProgress();
    if (!snap || snap.sec <= 0) return false;
    const doImmediate = immediate !== false;
    checkWatchedThreshold(snap.ep, snap.sec, snap.dur);
    return sendProgressToBridge(snap.ep, snap.sec, snap.dur, doImmediate, reason || 'flush');
  };
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) window.__lainyFlushProgress(true, 'visibilitychange');
  });
  window.addEventListener('pagehide', () => window.__lainyFlushProgress(true, 'pagehide'));
  window.addEventListener('beforeunload', () => window.__lainyFlushProgress(true, 'beforeunload'));

  video.addEventListener('play', () => {
    try { window.LainyPlayer?.onPlaybackState(true); } catch (_) {}
  });
  video.addEventListener('playing', () => {
    try { window.LainyPlayer?.onPlaybackState(true); } catch (_) {}
  });
  video.addEventListener('loadedmetadata', () => {
    if (activeKind !== 'al') return;
    const t = Number(video.currentTime) || 0;
    const dur = getVideoDurationSec();
    updateTimecodeBadge(t, dur);
    console.log('[LainyPlayer] al_loadedmetadata anime_id=' + effectiveAnimeId() + ' episode=' + currentEpisode + ' sec=' + Math.floor(t) + ' duration=' + Math.floor(dur));
  });
  video.addEventListener('durationchange', () => {
    if (activeKind !== 'al') return;
    const t = Number(video.currentTime) || 0;
    const dur = getVideoDurationSec();
    updateTimecodeBadge(t, dur);
    if (dur > 0) checkWatchedThreshold(currentEpisode, t, dur);
  });
  video.addEventListener('seeked', () => {
    if (activeKind !== 'al') return;
    const t = Number(video.currentTime) || 0;
    const dur = getVideoDurationSec();
    const secInt = Math.max(0, Math.floor(t));
    const durInt = Math.max(0, Math.floor(dur));
    if (pendingAlSeekSec > 0 && secInt >= pendingAlSeekSec - 5) {
      pendingAlSeekSec = 0;
    }
    updateTimecodeBadge(t, dur);
    if (secInt > 0 && !(pendingAlSeekSec > 0 && secInt < 15 && secInt < pendingAlSeekSec - 5)) {
      hasPlaybackActivity = true;
      recordNonZeroProgress(currentEpisode, secInt, durInt);
      lastProgressMs = Date.now();
      checkWatchedThreshold(currentEpisode, t, dur);
      sendProgressToBridge(currentEpisode, secInt, durInt, false, 'al_seeked');
    }
  });
  video.addEventListener('timeupdate', () => {
    if (activeKind !== 'al') return;
    const now = Date.now();
    const t = Number(video.currentTime) || 0;
    const dur = getVideoDurationSec();
    if (pendingAlSeekSec > 0) {
      if (t >= pendingAlSeekSec - 5) {
        pendingAlSeekSec = 0;
      } else if (t < 15) {
        updateTimecodeBadge(t, dur);
        return;
      } else {
        pendingAlSeekSec = 0;
      }
    }
    updateTimecodeBadge(t, dur);
    const secInt = Math.max(0, Math.floor(t));
    const durInt = Math.max(0, Math.floor(dur));
    if (secInt > 0) {
      hasPlaybackActivity = true;
      recordNonZeroProgress(currentEpisode, secInt, durInt);
    }
    checkWatchedThreshold(currentEpisode, t, dur);
    if (secInt > 0 && now - lastProgressMs >= 3000) {
      lastProgressMs = now;
      sendProgressToBridge(currentEpisode, secInt, durInt, false, 'al_timeupdate');
    }

    evaluateSkipForTime(t, 'al');

    if (autoNextEp && dur > 15 && !video.paused && !video.ended && hasNextEpisode() && nextEpCancelledForEp !== currentEpisode) {
      const rem = dur - t;
      if (rem > 0.1 && rem <= 5.2) {
        nextEpOverlay.style.display = 'flex';
        nextEpLabel.textContent = 'Следующая серия через ' + Math.max(1, Math.ceil(rem)) + '...';
      } else if (!nextEpTimer) {
        nextEpOverlay.style.display = 'none';
      }
    } else if (!autoNextEp && !nextEpTimer) {
      nextEpOverlay.style.display = 'none';
    }
  });
  video.addEventListener('pause', () => {
    try { window.LainyPlayer?.onPlaybackState(false); } catch (_) {}
    if (playerClosingTeardown) return;
    if (activeKind === 'al' && !video.ended) {
      const t = Math.max(0, Math.floor(video.currentTime || 0));
      const d = Math.max(0, Math.floor(getVideoDurationSec()));
      updateTimecodeBadge(t, d);
      if (pendingAlSeekSec > 0 && t < 15 && t < pendingAlSeekSec - 5) return;
      if (t <= 0) return;
      hasPlaybackActivity = true;
      recordNonZeroProgress(currentEpisode, t, d);
      checkWatchedThreshold(currentEpisode, t, d);
      sendProgressToBridge(currentEpisode, t, d, true, 'al_pause');
    }
  });
  video.addEventListener('ended', () => {
    hideSkipSegmentBtn();
    try { window.LainyPlayer?.onPlaybackState(false); } catch (_) {}
    if (activeKind === 'al') {
      if (alEndedForEp === currentEpisode) return;
      alEndedForEp = currentEpisode;
      clearNonZeroProgressCache();
      const d = Math.max(0, Math.floor(getVideoDurationSec() || video.currentTime || 0));
      updateTimecodeBadge(d, d);
      markEpisodeWatchedLocallyAndBridge(currentEpisode, d, d, true);
      try { window.LainyPlayer?.onEnded(currentEpisode, d, d); } catch (_) {}
      if (autoNextEp && hasNextEpisode() && nextEpCancelledForEp !== currentEpisode) {
        if (nextEpOverlay.style.display === 'flex' && !nextEpTimer) {
          nextEpOverlay.style.display = 'none';
          const nextEp = getNextEpisodeNumber(currentEpisode);
          if (nextEp !== null) triggerAutoNextEpisode(nextEp);
        } else {
          startAutoNextCountdown(5);
        }
      }
    }
  });
  function togglePlayerFullscreen() {
    if (document.fullscreenElement || document.webkitFullscreenElement) {
      (document.exitFullscreen || document.webkitExitFullscreen)?.call(document)?.catch?.(() => {});
    } else {
      (video.requestFullscreen || video.webkitRequestFullscreen)?.call(video)?.catch?.(() => {});
    }
  }
  video.addEventListener('dblclick', togglePlayerFullscreen);

  function isEditableTarget(el) {
    if (!el) return false;
    const tag = (el.tagName || '').toUpperCase();
    return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || !!el.isContentEditable;
  }

  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') {
      if (trailerOverlay.style.display === 'flex') {
        window.__lainyCloseTrailer();
        return;
      }
      if (document.fullscreenElement || document.webkitFullscreenElement) {
        (document.exitFullscreen || document.webkitExitFullscreen)?.call(document)?.catch?.(() => {});
      }
      return;
    }
    if (e.ctrlKey || e.metaKey || e.altKey || isEditableTarget(document.activeElement)) return;
    if (e.code === 'Space') {
      if (activeKind === 'al') {
        e.preventDefault();
        if (video.paused || video.ended) video.play().catch(() => {});
        else video.pause();
      }
    } else if (e.code === 'ArrowLeft') {
      if (activeKind === 'al') {
        e.preventDefault();
        const step = e.shiftKey ? 15 : 5;
        video.currentTime = Math.max(0, (Number(video.currentTime) || 0) - step);
      }
    } else if (e.code === 'ArrowRight') {
      if (activeKind === 'al') {
        e.preventDefault();
        const step = e.shiftKey ? 15 : 5;
        const dur = Number.isFinite(video.duration) ? video.duration : ((Number(video.currentTime) || 0) + step);
        video.currentTime = Math.min(dur, (Number(video.currentTime) || 0) + step);
      }
    } else if (e.code === 'KeyF') {
      e.preventDefault();
      togglePlayerFullscreen();
    } else if (e.code === 'KeyM') {
      if (activeKind === 'al') {
        e.preventDefault();
        video.muted = !video.muted;
      }
    } else if (e.code === 'KeyN') {
      e.preventDefault();
      const targetEp = getNextEpisodeNumber(currentEpisode);
      if (targetEp !== null) switchEpisode(targetEp, { autoPlay: true });
    }
  }, true);

  function handleIframeTimeUpdate(rawTime, rawDur) {
    const sec = parseTimeSec(rawTime);
    if (!Number.isFinite(sec)) return;
    const maybeDur = parseTimeSec(rawDur);
    if (Number.isFinite(maybeDur) && maybeDur > 0) {
      kodikDurationSec = maybeDur;
    }
    if (sec > 1 && kodikErrorFallbackTimer) {
      clearTimeout(kodikErrorFallbackTimer);
      kodikErrorFallbackTimer = null;
    }
    if (sec > 0 && kodikAdPlaying && kodikDurationSec > 60) {
      kodikAdPlaying = false;
    }
    if (pendingKodikSeekSec > 0) {
      if (sec >= pendingKodikSeekSec - 5) {
        pendingKodikSeekSec = 0;
        pendingSeekSec = 0;
      } else if (sec < 15) {
        if (!kodikAdPlaying) {
          tryPendingKodikSeek(false);
        }
        // Do not overwrite saved resume timecode with 0..14s while seek is still pending
        kodikCurrentTimeSec = sec;
        updateTimecodeBadge(sec, kodikDurationSec);
        return;
      } else {
        pendingKodikSeekSec = 0;
        pendingSeekSec = 0;
      }
    }
    kodikCurrentTimeSec = sec;
    updateTimecodeBadge(kodikCurrentTimeSec, kodikDurationSec);
    checkWatchedThreshold(currentEpisode, kodikCurrentTimeSec, kodikDurationSec);
    evaluateSkipForTime(kodikCurrentTimeSec, 'kodik');
    if (autoNextEp && kodikDurationSec > 15 && hasNextEpisode() && nextEpCancelledForEp !== currentEpisode) {
      const rem = kodikDurationSec - kodikCurrentTimeSec;
      if (rem > 0.1 && rem <= 5.2) {
        nextEpOverlay.style.display = 'flex';
        nextEpLabel.textContent = 'Следующая серия через ' + Math.max(1, Math.ceil(rem)) + '...';
      } else if (!nextEpTimer) {
        nextEpOverlay.style.display = 'none';
      }
    } else if (!autoNextEp && !nextEpTimer) {
      nextEpOverlay.style.display = 'none';
    }
    const reportSec = Math.max(0, Math.floor(kodikCurrentTimeSec));
    const reportDur = Math.max(0, Math.floor(kodikDurationSec));
    if (reportSec > 0) {
      if (!hasPlaybackActivity) {
        try { window.LainyPlayer?.onPlaybackState(true); } catch (_) {}
      }
      hasPlaybackActivity = true;
      recordNonZeroProgress(currentEpisode, reportSec, reportDur);
    }
    const now = Date.now();
    if (reportSec > 0 && now - lastKodikReportMs >= 3000) {
      lastKodikReportMs = now;
      sendProgressToBridge(currentEpisode, reportSec, reportDur, false, 'kodik_timeupdate');
    }
  }

  function handleIframeDurationUpdate(rawDur) {
    const dur = parseTimeSec(rawDur);
    if (!Number.isFinite(dur) || dur <= 0) return;
    kodikDurationSec = dur;
    updateTimecodeBadge(kodikCurrentTimeSec, kodikDurationSec);
    if (pendingKodikSeekSec > 0 && !kodikAdPlaying && kodikCurrentTimeSec < pendingKodikSeekSec - 5) {
      tryPendingKodikSeek(false);
    }
    if (pendingKodikAutoPlay) {
      pendingKodikAutoPlay = false;
      sendKodikCommand('play');
    }
    checkWatchedThreshold(currentEpisode, kodikCurrentTimeSec, kodikDurationSec);
  }

  function extractKodikMediaErrorCode(key, msg, val) {
    const kLow = String(key || '').toLowerCase();
    const isErrKey = kLow === 'error' || kLow === 'flow_error' || kLow === 'kodik_player_error' || kLow === 'kodik_player_flow_error' || kLow.indexOf('_error') !== -1;
    const obj = (val && typeof val === 'object') ? val : ((msg && typeof msg === 'object') ? msg : null);
    const evLow = obj && typeof obj.event === 'string' ? obj.event.toLowerCase() : '';
    if (!isErrKey && evLow !== 'error') return null;
    const rawCode = (obj && (obj.code !== undefined ? obj.code : (obj.error_code !== undefined ? obj.error_code : obj.errorCode)))
      ?? (msg && msg.code);
    const num = Number(rawCode);
    return Number.isFinite(num) ? num : -1;
  }

  function handleKodikMediaCode4Error(rawPreview) {
    if (activeKind !== 'kodik') return;
    const seqSnap = kodikLoadSeq;
    const srcSnap = activeKodikSrc || '';
    const isYdnsNow = srcSnap.toLowerCase().indexOf('kodik.ydns.eu') !== -1;
    console.error('[LainyPlayer] kodik_flow_error code=4 anime_id=' + effectiveAnimeId() + ' ep=' + currentEpisode + ' adPlaying=' + kodikAdPlaying + ' isYdns=' + isYdnsNow + ' src=' + srcSnap + ' raw=' + (rawPreview || ''));

    if (kodikErrorFallbackTimer) {
      clearTimeout(kodikErrorFallbackTimer);
      kodikErrorFallbackTimer = null;
    }

    const triggerFallback = () => {
      kodikErrorFallbackTimer = null;
      if (seqSnap !== kodikLoadSeq || activeKind !== 'kodik') return;
      if (kodikCurrentTimeSec > 1 && hasPlaybackActivity) return;

      const resumeSec = kodikCurrentTimeSec > 0
        ? Math.floor(kodikCurrentTimeSec)
        : (pendingKodikSeekSec > 0 ? Math.floor(pendingKodikSeekSec) : (pendingSeekSec > 0 ? Math.floor(pendingSeekSec) : 0));

      const alVoice = voices.find(v => v.kind === 'al');
      const alEpObj = alVoice ? pickExactAlEpisodeObject(currentEpisode) : null;
      const hasAlForEp = !!(alVoice && alEpObj && pickHlsUrl(alEpObj, selectedQuality));

      if (hasAlForEp && !kodikCode4TriedAlForEp[currentEpisode]) {
        kodikCode4TriedAlForEp[currentEpisode] = true;
        console.warn('[LainyPlayer] kodik_code4_fallback -> AniLiberty anime_id=' + effectiveAnimeId() + ' ep=' + currentEpisode + ' resumeSec=' + resumeSec);
        showNotice('Kodik вернул ошибку воспроизведения (code 4) — переключено на AniLiberty (1080p)');
        activateVoice(alVoice.id, { userAction: false, resumeTime: resumeSec, autoPlay: true });
        return;
      }

      const shId = Number(state.shikimoriId) > 0 ? Number(state.shikimoriId) : 0;
      if (!isYdnsNow && shId > 0 && !kodikCode4TriedYdnsForEp[currentEpisode]) {
        kodikCode4TriedYdnsForEp[currentEpisode] = true;
        const ydnsBase = 'https://kodik.ydns.eu/?shikimoriID=' + shId + '&noEmbed';
        const curVoice = getActiveVoice();
        console.warn('[LainyPlayer] kodik_code4_fallback -> kodik.ydns.eu anime_id=' + effectiveAnimeId() + ' ep=' + currentEpisode + ' resumeSec=' + resumeSec);
        showNotice('Kodik (kodikplayer.com) вернул ошибку code 4 — переключение на резервный kodik.ydns.eu...');
        playKodik(
          curVoice || { id: 'kodik:all:' + shId, kind: 'kodik', label: 'Kodik (Все озвучки)', embedUrl: ydnsBase, isFallback: true, season: kodikActiveSeason },
          true,
          { resumeTimeSec: resumeSec, autoPlay: true, season: kodikActiveSeason, overrideBaseUrl: ydnsBase }
        );
        return;
      }

      showStatus('Ошибка воспроизведения Kodik (code 4: формат не поддерживается). Попробуйте другую озвучку или откройте в браузере.', true, false);
    };

    kodikErrorFallbackTimer = setTimeout(triggerFallback, kodikAdPlaying ? 2500 : 800);
  }

  function handleIframeVideoEnded() {
    hideSkipSegmentBtn();
    try { window.LainyPlayer?.onPlaybackState(false); } catch (_) {}
    if (kodikEndedForEp === currentEpisode) return;
    kodikEndedForEp = currentEpisode;
    hasPlaybackActivity = true;
    clearNonZeroProgressCache();
    const finalDur = Math.max(0, Math.floor(kodikDurationSec || kodikCurrentTimeSec || 0));
    updateTimecodeBadge(finalDur, finalDur);
    markEpisodeWatchedLocallyAndBridge(currentEpisode, finalDur, finalDur, true);
    try { window.LainyPlayer?.onEnded(currentEpisode, finalDur, finalDur); } catch (_) {}
    if (autoNextEp && hasNextEpisode() && nextEpCancelledForEp !== currentEpisode) {
      if (nextEpOverlay.style.display === 'flex' && !nextEpTimer) {
        nextEpOverlay.style.display = 'none';
        const nextEp = getNextEpisodeNumber(currentEpisode);
        if (nextEp !== null) triggerAutoNextEpisode(nextEp);
      } else {
        startAutoNextCountdown(3);
      }
    }
  }

  window.addEventListener('message', (e) => {
    if (!e || e.data === undefined || e.data === null) return;
    if (e.data && typeof e.data === 'object' && e.data.__lainyKodikState) {
      const ks = e.data.__lainyKodikState;
      if (Array.isArray(ks.translations) && ks.translations.length > 0) {
        try { window.LainyPlayer?.onKodikDubs(JSON.stringify(ks.translations)); } catch (_) {}
      }
      syncKodikTranslationSelection(ks.translationId, ks.translationTitle, ks.embedUrl || ks.baseUrl, ks.translations, { fromUserChange: !!ks.fromUserChange });
      return;
    }
    const rawType = typeof e.data;
    let rawPreview = '';
    try {
      rawPreview = rawType === 'string' ? e.data.slice(0, 300) : JSON.stringify(e.data).slice(0, 300);
    } catch (_) {
      rawPreview = String(e.data).slice(0, 300);
    }
    let msg = e.data;
    if (typeof msg === 'string') {
      try { msg = JSON.parse(msg); } catch (_) {
        console.log('[LainyKodikMsg] origin=' + (e.origin || '') + ' rawType=string(non-json) data=' + rawPreview);
        return;
      }
    }
    const keysStr = (msg && typeof msg === 'object') ? Object.keys(msg).join(',') : '';
    const key = (msg && typeof msg === 'object')
      ? (typeof msg.key === 'string'
        ? msg.key
        : (typeof msg.event === 'string' ? msg.event : (typeof msg.type === 'string' ? msg.type : '')))
      : '';
    console.log('[LainyKodikMsg] origin=' + (e.origin || '') + ' rawType=' + rawType + ' key=' + key + ' keys=[' + keysStr + '] data=' + rawPreview);
    if (!msg || typeof msg !== 'object' || !key) return;
    const val = msg.value !== undefined ? msg.value : (msg.data !== undefined ? msg.data : msg);

    if (key.indexOf('kodik_player_') === 0 || key.indexOf('anilibria_') === 0) {
      hideStatus();
    }
    const isExplicitTrEvent = (key === 'kodik_player_translation_changed' || key === 'kodik_player_change_translation' || key === 'kodik_player_translation');
    if (key.indexOf('kodik_player_') === 0 && !isExplicitTrEvent && key !== 'kodik_player_current_episode') {
      const trInfo = extractKodikTranslationFromPayload(val && typeof val === 'object' ? val : msg, msg);
      if (trInfo) {
        syncKodikTranslationSelection(trInfo.trId, trInfo.trTitle, trInfo.trEmbedUrl, null, {
          forceSave: false,
          fromUserChange: false
        });
      }
    }

    const mediaErrCode = extractKodikMediaErrorCode(key, msg, val);
    if (mediaErrCode === 4) {
      handleKodikMediaCode4Error(rawPreview);
      return;
    }

    if (key === 'kodik_player_translation_changed' || key === 'kodik_player_change_translation' || key === 'kodik_player_translation') {
      const trInfo = extractKodikTranslationFromPayload(val && typeof val === 'object' ? val : msg, msg);
      if (trInfo) {
        syncKodikTranslationSelection(trInfo.trId, trInfo.trTitle, trInfo.trEmbedUrl, null, { forceSave: true, fromUserChange: true });
      }
    } else if (key === 'kodik_player_advert_started' || key === 'kodik_player_ad_started') {
      kodikAdPlaying = true;
    } else if (key === 'kodik_player_advert_ended' || key === 'kodik_player_advert_skipped' || key === 'kodik_player_ad_ended') {
      kodikAdPlaying = false;
      console.log('[LainyPlayer] kodik_advert_ended anime_id=' + effectiveAnimeId() + ' ep=' + currentEpisode + ' pendingSeek=' + pendingKodikSeekSec);
      if (pendingKodikSeekSec > 0 && kodikCurrentTimeSec < pendingKodikSeekSec - 5) {
        scheduleKodikPostStartSeek('advert_ended');
      }
    } else if (key === 'kodik_player_play' || key === 'kodik_player_video_started' || key === 'anilibria_player_play') {
      kodikAdPlaying = false;
      kodikPlayStarted = true;
      pendingKodikAutoPlay = false;
      if (pendingKodikSeekSec > 0 && kodikCurrentTimeSec < pendingKodikSeekSec - 5) {
        pendingKodikSeekSentAfterPlay = true;
        pendingKodikSeekAttempts = 0;
        scheduleKodikPostStartSeek(key);
      }
      try { window.LainyPlayer?.onPlaybackState(true); } catch (_) {}
    } else if (key === 'kodik_player_pause' || key === 'anilibria_player_pause') {
      try { window.LainyPlayer?.onPlaybackState(false); } catch (_) {}
      if (playerClosingTeardown) return;
      const parsedSec = parseTimeSec(val);
      if (Number.isFinite(parsedSec) && parsedSec > 0) kodikCurrentTimeSec = parsedSec;
      const tFloor = Math.max(0, Math.floor(kodikCurrentTimeSec));
      const dFloor = Math.max(0, Math.floor(kodikDurationSec));
      updateTimecodeBadge(tFloor, kodikDurationSec);
      if (pendingKodikSeekSec > 0 && tFloor < 15 && tFloor < pendingKodikSeekSec - 5) return;
      const snap = tFloor > 0 ? { ep: currentEpisode, sec: tFloor, dur: dFloor } : captureLiveNonZeroProgress();
      if (!snap || snap.sec <= 0) return;
      hasPlaybackActivity = true;
      recordNonZeroProgress(snap.ep, snap.sec, snap.dur);
      checkWatchedThreshold(snap.ep, snap.sec, snap.dur);
      sendProgressToBridge(snap.ep, snap.sec, snap.dur, true, 'kodik_pause');
    } else if (key === 'kodik_player_current_episode' || key === 'anilibria_player_current_episode') {
      const obj = (val && typeof val === 'object') ? val : null;
      if (key === 'kodik_player_current_episode') {
        const epTrInfo = extractKodikTranslationFromPayload(obj || msg, msg);
        if (epTrInfo) {
          const isPinnedSwitch = Date.now() < kodikPinnedForEpSwitchUntilMs;
          const recentUserPick = (Date.now() - lastSubframeUserPickAtMs) < 4000;
          syncKodikTranslationSelection(epTrInfo.trId, epTrInfo.trTitle, epTrInfo.trEmbedUrl, null, {
            forceSave: recentUserPick && !isPinnedSwitch,
            fromUserChange: recentUserPick && !isPinnedSwitch
          });
        }
      }
      const countHint = obj ? Number(obj.episodes_count || obj.episodesCount || obj.total || 0) : 0;
      if (Number.isFinite(countHint) && countHint > kodikReportedMaxEp) {
        kodikReportedMaxEp = countHint;
      }
      const reportedSeason = obj ? Number(obj.season || 0) : 0;
      if (Number.isFinite(reportedSeason) && reportedSeason > 0) {
        kodikActiveSeason = reportedSeason;
      }
      const epVal = obj ? (obj.episode !== undefined ? obj.episode : obj.ordinal) : val;
      const epNum = Number(epVal);
      if (Number.isFinite(epNum) && epNum > 0) {
        if (epNum > kodikReportedMaxEp) kodikReportedMaxEp = epNum;
        if (pendingKodikTargetEp > 0) {
          if (epNum === pendingKodikTargetEp) {
            pendingKodikTargetEp = 0;
            pendingKodikEpSwitchAttempts = 0;
            if (kodikEpSwitchTimer) { clearTimeout(kodikEpSwitchTimer); kodikEpSwitchTimer = null; }
            if (pendingKodikSeekSec > 0 && !kodikAdPlaying && kodikCurrentTimeSec < pendingKodikSeekSec - 5) {
              tryPendingKodikSeek(true);
            }
          } else {
            const targetEp = pendingKodikTargetEp;
            const targetOutOfRange = countHint > 0 && targetEp > countHint;
            if (!targetOutOfRange && pendingKodikEpSwitchAttempts < 2 && (Date.now() - kodikLoadedAtMs) < 15000) {
              pendingKodikEpSwitchAttempts += 1;
              const useSeason = (Number.isFinite(reportedSeason) && reportedSeason > 0) ? reportedSeason : kodikActiveSeason;
              console.log('[LainyPlayer] kodik_ep_mismatch anime_id=' + effectiveAnimeId() + ' requested=' + targetEp + ' got=' + epNum + ' season=' + useSeason + ' attempt=' + pendingKodikEpSwitchAttempts);
              if (pendingKodikEpSwitchAttempts === 1) {
                sendKodikCommand('change_episode', { season: useSeason, episode: targetEp });
                const seqSnap = kodikLoadSeq;
                if (kodikEpSwitchTimer) clearTimeout(kodikEpSwitchTimer);
                kodikEpSwitchTimer = setTimeout(() => {
                  kodikEpSwitchTimer = null;
                  if (seqSnap !== kodikLoadSeq || activeKind !== 'kodik' || pendingKodikTargetEp !== targetEp) return;
                  const v = getActiveVoice();
                  const directEpUrl = (v && v.episodeUrls && v.episodeUrls[String(targetEp)]) ? v.episodeUrls[String(targetEp)] : '';
                  const resumeNow = pendingKodikSeekSec > 0 ? pendingKodikSeekSec : (pendingSeekSec > 0 ? pendingSeekSec : 0);
                  pendingKodikEpSwitchAttempts = 2;
                  console.log('[LainyPlayer] kodik_ep_mismatch_reload targetEp=' + targetEp + ' season=' + useSeason + ' directEpUrl=' + (directEpUrl || '<none>'));
                  if (v && v.kind === 'kodik') {
                    playKodik(v, true, {
                      resumeTimeSec: resumeNow,
                      autoPlay: pendingKodikAutoPlay,
                      season: useSeason,
                      overrideBaseUrl: directEpUrl || undefined,
                      preserveEpSwitchAttempts: true
                    });
                  }
                }, 1200);
                return;
              } else {
                const v = getActiveVoice();
                const directEpUrl = (v && v.episodeUrls && v.episodeUrls[String(targetEp)]) ? v.episodeUrls[String(targetEp)] : '';
                if (directEpUrl && activeKodikSrc.indexOf(directEpUrl) === -1) {
                  const resumeNow = pendingKodikSeekSec > 0 ? pendingKodikSeekSec : (pendingSeekSec > 0 ? pendingSeekSec : 0);
                  playKodik(v, true, {
                    resumeTimeSec: resumeNow,
                    autoPlay: pendingKodikAutoPlay,
                    season: useSeason,
                    overrideBaseUrl: directEpUrl,
                    preserveEpSwitchAttempts: true
                  });
                  return;
                }
              }
            }
            const prevSnapMismatch = captureLiveNonZeroProgress();
            if (prevSnapMismatch && prevSnapMismatch.sec > 0) {
              sendProgressToBridge(prevSnapMismatch.ep, prevSnapMismatch.sec, prevSnapMismatch.dur, true, 'kodik_episode_switch');
            }
            pendingKodikTargetEp = 0;
            pendingKodikEpSwitchAttempts = 0;
            if (kodikEpSwitchTimer) { clearTimeout(kodikEpSwitchTimer); kodikEpSwitchTimer = null; }
            currentEpisode = epNum;
            lastKodikReportMs = 0;
            clearNonZeroProgressCache();
            kodikCurrentTimeSec = 0;
            kodikDurationSec = 0;
            kodikEndedForEp = -1;
            autoSkippedOpEp = -1;
            nextEpCancelledForEp = -1;
            cancelAutoNextCountdown(false);
            hideSkipSegmentBtn();
            updateTimecodeBadge(0, 0);
            fetchAniSkipTimes(state.shikimoriId, currentEpisode);
          }
        } else if (epNum !== currentEpisode) {
          const prevSnapSwitch = captureLiveNonZeroProgress();
          if (prevSnapSwitch && prevSnapSwitch.sec > 0) {
            sendProgressToBridge(prevSnapSwitch.ep, prevSnapSwitch.sec, prevSnapSwitch.dur, true, 'kodik_episode_switch');
          }
          currentEpisode = epNum;
          lastKodikReportMs = 0;
          clearNonZeroProgressCache();
          kodikCurrentTimeSec = 0;
          kodikDurationSec = 0;
          kodikEndedForEp = -1;
          pendingSeekSec = 0;
          pendingKodikSeekSec = 0;
          pendingKodikSeekAttempts = 0;
          autoSkippedOpEp = -1;
          nextEpCancelledForEp = -1;
          cancelAutoNextCountdown(false);
          hideSkipSegmentBtn();
          updateTimecodeBadge(0, 0);
          fetchAniSkipTimes(state.shikimoriId, currentEpisode);
        }
        renderEpisodeSelect();
      }
    } else if (key === 'kodik_player_duration_update' || key === 'anilibria_player_duration_update' || key === 'anilibria_duration_update') {
      handleIframeDurationUpdate(val);
    } else if (key === 'kodik_player_time_update' || key === 'kodik_player_time' || key === 'anilibria_player_time_update' || key === 'anilibria_time_update') {
      try { window.LainyPlayer?.onPlaybackState(true); } catch (_) {}
      const extraDur = (val && typeof val === 'object' && val.duration !== undefined) ? val.duration : msg.duration;
      handleIframeTimeUpdate(val, extraDur);
    } else if (key === 'kodik_player_seek') {
      const parsedSec = parseTimeSec(val);
      if (Number.isFinite(parsedSec)) {
        kodikCurrentTimeSec = parsedSec;
        updateTimecodeBadge(kodikCurrentTimeSec, kodikDurationSec);
        if (pendingKodikSeekSec > 0 && parsedSec >= pendingKodikSeekSec - 5) {
          pendingKodikSeekSec = 0;
          pendingSeekSec = 0;
        }
        const sFloor = Math.max(0, Math.floor(parsedSec));
        const dFloor = Math.max(0, Math.floor(kodikDurationSec || 0));
        if (sFloor > 0) {
          hasPlaybackActivity = true;
          recordNonZeroProgress(currentEpisode, sFloor, dFloor);
          checkWatchedThreshold(currentEpisode, kodikCurrentTimeSec, kodikDurationSec);
          lastKodikReportMs = Date.now();
          sendProgressToBridge(currentEpisode, sFloor, dFloor, false, 'kodik_seek');
        }
      }
    } else if (key === 'kodik_player_skip_button' || key === 'anilibria_player_skip_button' || key === 'anilibria_skip_opening') {
      handleKodikSkipButton(val);
    } else if (key === 'kodik_player_video_ended' || key === 'anilibria_player_video_ended' || key === 'anilibria_video_ended') {
      handleIframeVideoEnded();
    }
  });

  console.log(
    '[LainyPlayer] init ep=' + currentEpisode
    + ' resumeTime=' + Math.floor(pendingSeekSec || 0)
    + ' restored_source=' + getPreferredSource()
    + ' preferred_dub=' + String(state.preferredDub || '')
    + ' translation_id=' + String(state.preferredTranslationId || '')
    + ' loadingAl=' + Boolean(state.loadingAl)
    + ' loadingKodik=' + Boolean(state.loadingKodik)
  );
  evaluateSelection();

  function fitKodikViewport() {
    try {
      const stageEl = document.getElementById('stage');
      if (!stageEl || !kodikFrame) return;
      const sw = stageEl.clientWidth || 0;
      const sh = stageEl.clientHeight || 0;
      if (sw <= 0 || sh <= 0) return;
      const baseW = 640;
      const baseH = 360;
      const scale = Math.min(sw / baseW, sh / baseH);
      const frameW = Math.ceil(sw / scale);
      const frameH = Math.ceil(sh / scale);
      kodikFrame.style.setProperty('width', frameW + 'px', 'important');
      kodikFrame.style.setProperty('height', frameH + 'px', 'important');
      kodikFrame.style.setProperty('max-width', 'none', 'important');
      kodikFrame.style.setProperty('max-height', 'none', 'important');
      kodikFrame.style.setProperty('transform-origin', '0 0', 'important');
      kodikFrame.style.setProperty('transform', 'scale(' + scale + ')', 'important');
    } catch (_) {}
  }
  window.addEventListener('resize', fitKodikViewport);
  const stageForObserver = document.getElementById('stage');
  if (window.ResizeObserver && stageForObserver) {
    new ResizeObserver(fitKodikViewport).observe(stageForObserver);
  }
  fitKodikViewport();
</script>
</body>
</html>"""
    }

    private fun formatTimecode(totalSec: Int): String {
        val safe = totalSec.coerceAtLeast(0)
        val hours = safe / 3600
        val minutes = (safe % 3600) / 60
        val seconds = safe % 60
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }

    private fun handlePlayerProgress(
        episode: Int,
        sec: Int,
        durationSec: Int = 0,
        ended: Boolean,
        immediatePush: Boolean = false,
        forceMarkWatched: Boolean = false,
        reason: String = "progress",
        targetRelease: AnimeRelease? = currentDetail
    ) {
        val release = targetRelease ?: currentDetail ?: return
        if (episode <= 0) return
        val safeSec = sec.coerceAtLeast(0)
        var idx = findWatchedIndex(release)
        val isNewEntry = idx < 0
        if (isNewEntry && !ended && !forceMarkWatched && safeSec <= 0) {
            return
        }
        if (isNewEntry) {
            watched.add(release.toWatchedEntry(STATUS_WATCHING))
            idx = watched.size - 1
        }
        val prev = watched[idx]
        val resolvedShId = prev.shikimoriId?.takeIf { it > 0L }
            ?: release.effectiveShikimoriId()?.takeIf { it > 0L }
        val resolvedId = prev.id.takeIf { it > 0L }
            ?: release.id.takeIf { it > 0L }
            ?: resolvedShId
            ?: 0L
        val resolvedSource = when {
            prev.id > 0L -> prev.source
            release.id > 0L -> release.source
            resolvedShId != null -> AnimeSource.Shikimori
            else -> prev.source
        }
        val resolvedAnimeId = resolvedId.takeIf { it > 0L } ?: resolvedShId ?: 0L

        // Never overwrite an already saved non-zero timecode with 0 during init, episode switch, or WebView close
        if (!ended && safeSec <= 0 && !forceMarkWatched) {
            if (prev.effectivePositionSec() > 0) {
                Log.d(
                    "LainyPlayer",
                    "skip_zero_overwrite anime_id=$resolvedAnimeId ep=$episode prev_ep=${prev.currentEpisode} prev_sec=${prev.effectivePositionSec()} reason=$reason"
                )
                if (immediatePush && isDirty) {
                    Storage.saveWatched(this, watched)
                    Storage.saveSyncMeta(this, localUpdatedAt, 0L)
                    flushCloudProgressIfDirty()
                }
                return
            }
            if (episode == prev.currentEpisode && durationSec <= 0) {
                return
            }
        }

        val nowTs = nowUnix()
        val nowMs = System.currentTimeMillis()
        val epHint = if (currentDetail == release) alEpisodes.size else 0
        val nextTotal = maxOf(prev.effectiveTotalEpisodes(), epHint)
        var nextStatus = if (normalizeStatus(prev.status) == STATUS_PLANNED) STATUS_WATCHING else normalizeStatus(prev.status)
        var nextSec = when {
            ended -> 0
            safeSec > 0 -> safeSec
            episode == prev.currentEpisode && prev.effectivePositionSec() > 0 -> prev.effectivePositionSec()
            else -> 0
        }
        val nextDur = if (durationSec > 0) {
            durationSec
        } else if (episode == prev.currentEpisode) {
            prev.durationSec
        } else {
            0
        }
        val reachedWatchedThreshold = nextDur >= 30 && safeSec > 0 && (safeSec.toDouble() / nextDur.toDouble()) >= 0.95
        val shouldMarkWatched = ended || forceMarkWatched || reachedWatchedThreshold
        val nextWatchedEps = if (shouldMarkWatched && episode !in prev.watchedEpisodes) {
            (prev.watchedEpisodes + episode).distinct().sorted()
        } else {
            prev.watchedEpisodes
        }
        val newlyMarkedWatched = nextWatchedEps != prev.watchedEpisodes
        val completedSeason = (ended || (newlyMarkedWatched && nextTotal > 0 && nextWatchedEps.size >= nextTotal)) &&
            nextTotal > 0 && episode >= nextTotal
        if (completedSeason) {
            nextStatus = STATUS_WATCHED
            if (ended) {
                nextSec = 0
                showToast("Сезон завершён! Перенесено в «Просмотрено»")
            }
        }

        fun saveLocalTimecodesForEntry(entry: WatchedEntry, syncCommit: Boolean) {
            val tcKey = Storage.playbackTimecodeKey(entry.id, entry.source, entry.shikimoriId, entry.title)
            Storage.saveLocalPlaybackTimecode(
                this, tcKey, episode, nextSec, nextDur, nowTs,
                allowZero = ended, syncCommit = syncCommit
            )
            if (entry.id > 0L) {
                val idTcKey = "${entry.source.jsonValue}:${entry.id}"
                if (idTcKey != tcKey) {
                    Storage.saveLocalPlaybackTimecode(
                        this, idTcKey, episode, nextSec, nextDur, nowTs,
                        allowZero = ended, syncCommit = syncCommit
                    )
                }
            }
            val titleTcKey = "t:${Storage.normalizeTitleKey(entry.title)}"
            if (titleTcKey != "t:" && titleTcKey != tcKey) {
                Storage.saveLocalPlaybackTimecode(
                    this, titleTcKey, episode, nextSec, nextDur, nowTs,
                    allowZero = ended, syncCommit = syncCommit
                )
            }
        }

        val idHealed = resolvedId != prev.id || resolvedSource != prev.source || resolvedShId != prev.shikimoriId
        val progressChanged = isNewEntry ||
            idHealed ||
            episode != prev.currentEpisode ||
            nextSec != prev.effectivePositionSec() ||
            nextDur != prev.durationSec ||
            nextStatus != normalizeStatus(prev.status) ||
            newlyMarkedWatched ||
            prev.hasNewEpisode ||
            ended

        val isClosingOrBackground = reason.startsWith("close_detail") ||
            reason.startsWith("onStop") ||
            reason.startsWith("onPause") ||
            reason == "switch_detail"
        if (!isClosingOrBackground && !ended && (safeSec > 0 || forceMarkWatched || episode != prev.currentEpisode)) {
            markCurrentWatchingActive(episode = episode, reason = reason, targetRelease = release)
        }

        if (!progressChanged) {
            if (immediatePush && (nextSec > 0 || isDirty)) {
                Log.i(
                    "LainyPlayer",
                    "save_progress anime_id=$resolvedAnimeId ep=$episode sec=$nextSec dur=$nextDur reason=$reason immediate=$immediatePush"
                )
                saveLocalTimecodesForEntry(prev, syncCommit = true)
                Storage.saveWatched(this, watched)
                lastLocalWatchedSaveMs = nowMs
                if (isDirty) {
                    Storage.saveSyncMeta(this, localUpdatedAt, 0L)
                    flushCloudProgressIfDirty()
                }
            }
            return
        }

        val updatedEntry = prev.copy(
            id = resolvedId,
            source = resolvedSource,
            shikimoriId = resolvedShId,
            status = nextStatus,
            currentEpisode = episode,
            timestampSec = nextSec,
            lastPositionSec = nextSec,
            durationSec = nextDur,
            lastWatchedAt = nowTs,
            updatedAt = nowTs,
            totalEpisodes = nextTotal,
            episodesTotal = nextTotal.takeIf { it > 0 } ?: prev.episodesTotal,
            hasNewEpisode = false,
            watchedEpisodes = nextWatchedEps
        )
        watched[idx] = updatedEntry
        playerSessionHadChange = true
        isDirty = true
        localUpdatedAt = maxOf(nowTs, localUpdatedAt + 1L)

        Log.i(
            "LainyPlayer",
            "save_progress anime_id=$resolvedAnimeId ep=$episode sec=$nextSec dur=$nextDur reason=$reason immediate=$immediatePush"
        )

        saveLocalTimecodesForEntry(updatedEntry, syncCommit = immediatePush || ended)

        if (lastCloudProgressWriteMs == 0L) {
            lastCloudProgressWriteMs = nowMs
        }
        val elapsedSinceCloudMs = nowMs - lastCloudProgressWriteMs
        val shouldFlushCloud = immediatePush ||
            ended ||
            newlyMarkedWatched ||
            forceMarkWatched ||
            elapsedSinceCloudMs >= CLOUD_PLAYBACK_SYNC_INTERVAL_MS
        val shouldSaveLocalWatched = isNewEntry ||
            shouldFlushCloud ||
            (nowMs - lastLocalWatchedSaveMs) >= LOCAL_WATCHED_SAVE_INTERVAL_MS

        recordWatchStreakToday()
        if (shouldSaveLocalWatched) {
            Storage.saveWatched(this, watched)
            lastLocalWatchedSaveMs = nowMs
        }
        if (shouldFlushCloud) {
            Storage.saveSyncMeta(this, localUpdatedAt, 0L)
            flushCloudProgressIfDirty()
        }
        refreshWatchedUi()
        if (currentDetail != null && findWatchedIndex(currentDetail!!) == idx) {
            updateDetailControls()
            if (newlyMarkedWatched) {
                pushSourcesToWebView()
            }
        }
        if (ended || newlyMarkedWatched) {
            val shId = updatedEntry.shikimoriId ?: release.effectiveShikimoriId() ?: 0L
            if (shId > 0L) {
                syncShikimoriRateAsync(shId, nextStatus, episode, updatedEntry.rating)
            }
        }
    }

    private fun showMarkEpisodesDialog() {
        val release = currentDetail ?: return
        val existingIdx = findWatchedIndex(release)
        val existingTotal = if (existingIdx >= 0) watched[existingIdx].effectiveTotalEpisodes() else 0
        val kodikMax = kodikCatalog?.translations?.maxOfOrNull { it.episodesCount } ?: 0
        val total = maxOf(existingTotal, release.episodesTotal ?: 0, alEpisodes.size, kodikMax, 12)
        val selected = LinkedHashSet<Int>().apply {
            if (existingIdx >= 0) addAll(watched[existingIdx].watchedEpisodes)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(10))
            setBackgroundColor(Color.parseColor("#121829"))
        }
        val summary = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#C7D4EC"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        root.addView(summary)

        val rangeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val nInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText((if (existingIdx >= 0) watched[existingIdx].currentEpisode.coerceAtLeast(1) else 1).coerceAtMost(total).toString())
            setTextColor(Color.parseColor("#F0F4FA"))
            setHintTextColor(Color.parseColor("#78808E"))
            background = roundedBg(Color.parseColor("#161E33"), 6, Color.parseColor("#232E4A"))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(dp(56), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) }
        }
        lateinit var renderGrid: () -> Unit
        val rangeBtn = makeChipButton("С 1-й по N-ю", "#162A44", "#38BDF8") {
            val n = (nInput.text?.toString()?.toIntOrNull() ?: 1).coerceIn(1, total)
            for (ep in 1..n) selected.add(ep)
            renderGrid()
        }
        val allBtn = makeChipButton("Все", "#122C24", "#BEF5D7") {
            for (ep in 1..total) selected.add(ep)
            renderGrid()
        }
        val clearBtn = makeChipButton("Сбросить", "#381A2B", "#FFB4B4") {
            selected.clear()
            renderGrid()
        }
        rangeRow.addView(nInput)
        rangeRow.addView(rangeBtn, marginEndParams(dp(5)))
        rangeRow.addView(allBtn, marginEndParams(dp(5)))
        rangeRow.addView(clearBtn)
        root.addView(rangeRow)

        val gridContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val gridScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(280))
            addView(gridContainer)
        }
        root.addView(gridScroll)

        renderGrid = {
            summary.text = "${release.displayTitle()} • отмечено ${selected.size} из $total"
            gridContainer.removeAllViews()
            val cols = 5
            var row: LinearLayout? = null
            for (ep in 1..total) {
                if ((ep - 1) % cols == 0) {
                    row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(5) }
                    }
                    gridContainer.addView(row)
                }
                val isW = ep in selected
                val btn = TextView(this).apply {
                    text = if (isW) "✓ $ep" else "$ep"
                    textSize = 12.5f
                    gravity = Gravity.CENTER
                    setTypeface(null, if (isW) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(Color.parseColor(if (isW) "#0B0F19" else "#D7E4FA"))
                    background = roundedBg(
                        Color.parseColor(if (isW) "#38BDF8" else "#161E33"),
                        6,
                        Color.parseColor(if (isW) "#A855F7" else "#232E4A")
                    )
                    setPadding(dp(4), dp(8), dp(4), dp(8))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (ep % cols != 0) marginEnd = dp(5)
                    }
                    setOnClickListener {
                        if (ep in selected) selected.remove(ep) else selected.add(ep)
                        renderGrid()
                    }
                }
                row!!.addView(btn)
            }
        }
        renderGrid()

        AlertDialog.Builder(this)
            .setTitle(I18n.t("✓ Отметить серии"))
            .setView(root)
            .setPositiveButton(I18n.t("Сохранить")) { _, _ ->
                val sorted = selected.sorted()
                var idx = findWatchedIndex(release)
                if (idx < 0) {
                    watched.add(release.toWatchedEntry(STATUS_WATCHING))
                    idx = watched.size - 1
                }
                val prev = watched[idx]
                val maxEp = sorted.lastOrNull() ?: prev.currentEpisode
                val nextStatus = when {
                    total > 0 && sorted.size >= total -> STATUS_WATCHED
                    sorted.isNotEmpty() && normalizeStatus(prev.status) == STATUS_PLANNED -> STATUS_WATCHING
                    else -> prev.status
                }
                watched[idx] = prev.copy(
                    status = nextStatus,
                    currentEpisode = maxEp,
                    totalEpisodes = maxOf(prev.totalEpisodes, total),
                    watchedEpisodes = sorted,
                    updatedAt = nowUnix()
                )
                persistAndSync()
                refreshWatchedUi()
                updateDetailControls()
                pushSourcesToWebView()
            }
            .setNegativeButton(I18n.t("Отмена"), null)
            .show()
    }

    private fun savePreferredDub(dub: String, targetRelease: AnimeRelease? = currentDetail) {
        val release = targetRelease ?: currentDetail ?: return
        val cleanDub = dub.trim()
        if (cleanDub.isEmpty() || Storage.isGenericKodikDubLabel(cleanDub)) return
        var idx = findWatchedIndex(release)
        if (idx < 0) {
            watched.add(release.toWatchedEntry(STATUS_WATCHING))
            idx = watched.size - 1
        }
        if (watched[idx].preferredDub != cleanDub) {
            watched[idx] = watched[idx].copy(
                preferredDub = cleanDub,
                updatedAt = maxOf(watched[idx].effectiveUpdatedAt(), nowUnix())
            )
            persistAndSync()
        }
    }

    private fun collectPlayerSourceKeys(release: AnimeRelease): List<String> {
        val keys = ArrayList<String>(8)
        for (k in Storage.playerSourceKeys(
            release.id,
            release.source,
            release.effectiveShikimoriId(),
            release.displayTitle()
        )) {
            keys.add(k)
        }
        val relEng = release.englishTitle?.trim().orEmpty()
        if (relEng.isNotEmpty()) {
            val normEng = Storage.normalizeTitleKey(relEng)
            if (normEng.isNotEmpty()) {
                keys.add("t:$normEng")
            }
        }
        val idx = findWatchedIndex(release)
        if (idx >= 0) {
            val w = watched[idx]
            for (k in Storage.playerSourceKeys(w.id, w.source, w.shikimoriId, w.title)) {
                keys.add(k)
            }
            val wEng = w.englishTitle?.trim().orEmpty()
            if (wEng.isNotEmpty()) {
                val normWEng = Storage.normalizeTitleKey(wEng)
                if (normWEng.isNotEmpty()) {
                    keys.add("t:$normWEng")
                }
            }
        }
        return Storage.prioritizePlayerSourceKeys(keys)
    }

    private fun restorePlayerSourceForRelease(release: AnimeRelease) {
        val idx = findWatchedIndex(release)
        val watchedEntry = if (idx >= 0) watched[idx] else null
        val watchedSrcRaw = watchedEntry?.playerSource?.trim().orEmpty()
        val watchedNormSrc = Storage.normalizePlayerSource(watchedSrcRaw)
        val watchedPrefDub = watchedEntry?.preferredDub?.trim().orEmpty()
        val watchedTrId = watchedEntry?.translationId?.trim().orEmpty()
        val watchedTs = watchedEntry?.effectiveUpdatedAt() ?: 0L
        val watchedHasPref = watchedNormSrc != null ||
            watchedTrId.isNotEmpty() ||
            (watchedPrefDub.isNotEmpty() && !Storage.isGenericKodikDubLabel(watchedPrefDub))
        val srcKeys = collectPlayerSourceKeys(release)
        val localMatch = Storage.loadBestLocalPlayerSourceWithKey(this, srcKeys)
        val localTs = localMatch?.entry?.updatedAt?.let { normalizeTimestampSecs(it) } ?: 0L
        val preferWatchedOverLocal = watchedHasPref &&
            (localMatch == null || (watchedTs > 0L && watchedTs >= localTs))
        var matchedKey = "none"
        if (preferWatchedOverLocal) {
            matchedKey = "watched.synced"
            val resolvedSrc = watchedNormSrc ?: when {
                watchedTrId.isNotEmpty() -> Storage.PLAYER_SOURCE_KODIK
                Storage.isAniLibriaDubLabel(watchedPrefDub) -> Storage.PLAYER_SOURCE_ANILIBRIA
                else -> Storage.PLAYER_SOURCE_KODIK
            }
            restoredPlayerSource = resolvedSrc
            if (resolvedSrc == Storage.PLAYER_SOURCE_KODIK) {
                restoredPreferredDub = if (Storage.isGenericKodikDubLabel(watchedPrefDub)) "" else watchedPrefDub
                restoredTranslationId = watchedTrId
            } else {
                restoredPreferredDub = watchedPrefDub
                restoredTranslationId = ""
            }
            if (srcKeys.isNotEmpty() && watchedTs > 0L) {
                Storage.saveLocalPlayerSource(
                    context = this,
                    keys = srcKeys,
                    playerSource = restoredPlayerSource,
                    preferredDub = restoredPreferredDub,
                    translationId = restoredTranslationId,
                    updatedAt = watchedTs
                )
            }
        } else if (localMatch != null) {
            val localSrc = localMatch.entry
            matchedKey = localMatch.matchedKey
            restoredPlayerSource = localSrc.source
            if (localSrc.source == Storage.PLAYER_SOURCE_KODIK) {
                val watchedAllowsKodikDub = watchedPrefDub.isNotEmpty() &&
                    !Storage.isGenericKodikDubLabel(watchedPrefDub) &&
                    (watchedNormSrc == Storage.PLAYER_SOURCE_KODIK ||
                        (watchedNormSrc == null && !Storage.isAniLibriaDubLabel(watchedPrefDub)))
                restoredPreferredDub = when {
                    localSrc.preferredDub.isNotEmpty() && !Storage.isGenericKodikDubLabel(localSrc.preferredDub) ->
                        localSrc.preferredDub
                    watchedAllowsKodikDub -> watchedPrefDub
                    else -> ""
                }
                restoredTranslationId = when {
                    localSrc.translationId.isNotEmpty() -> localSrc.translationId
                    watchedTrId.isNotEmpty() &&
                        watchedNormSrc != Storage.PLAYER_SOURCE_ANILIBRIA &&
                        (restoredPreferredDub.isEmpty() ||
                            watchedPrefDub.isEmpty() ||
                            restoredPreferredDub.equals(watchedPrefDub, ignoreCase = true)) -> watchedTrId
                    else -> ""
                }
            } else {
                restoredTranslationId = ""
                restoredPreferredDub = localSrc.preferredDub
            }
            if (localSrc.updatedAt > 0L) {
                Storage.saveLocalPlayerSource(
                    context = this,
                    keys = srcKeys,
                    playerSource = restoredPlayerSource,
                    preferredDub = restoredPreferredDub,
                    translationId = restoredTranslationId,
                    updatedAt = localSrc.updatedAt
                )
            }
        } else {
            restoredPlayerSource = Storage.PLAYER_SOURCE_KODIK
            restoredPreferredDub = ""
            restoredTranslationId = ""
        }
        Log.i(
            "LainyPlayer",
            "[LainyPlayer] restored_source=$restoredPlayerSource preferred_dub=$restoredPreferredDub trId=$restoredTranslationId lookup_keys=[${srcKeys.joinToString(",")}] matched_key=$matchedKey"
        )
    }

    private fun savePlayerSourcePreference(
        playerSource: String?,
        dub: String?,
        translationId: String?,
        saveDub: Boolean,
        targetRelease: AnimeRelease? = currentDetail,
        reason: String = "manual",
        allowClearDub: Boolean = false
    ) {
        val release = targetRelease ?: currentDetail ?: return
        val normReason = reason.trim().ifEmpty { "manual" }
        val rawDub = dub?.trim().orEmpty()
        val normSrc = Storage.normalizePlayerSource(playerSource) ?: when {
            Storage.isAniLibriaDubLabel(rawDub) -> Storage.PLAYER_SOURCE_ANILIBRIA
            rawDub.isNotEmpty() -> Storage.PLAYER_SOURCE_KODIK
            else -> return
        }
        var cleanDub = if (normSrc == Storage.PLAYER_SOURCE_KODIK) {
            if (Storage.isGenericKodikDubLabel(rawDub)) "" else rawDub
        } else {
            rawDub.ifEmpty { "AniLiberty (1080p HLS)" }
        }
        var cleanTrId = if (normSrc == Storage.PLAYER_SOURCE_KODIK) {
            translationId?.trim().orEmpty()
        } else {
            ""
        }

        val isCurrentDetail = currentDetail == null || currentDetail === release ||
            (currentDetail?.id == release.id && currentDetail?.source == release.source) ||
            (currentDetail?.effectiveShikimoriId() != null &&
                currentDetail?.effectiveShikimoriId() == release.effectiveShikimoriId())

        val keys = collectPlayerSourceKeys(release)

        // Never wipe a previously saved Kodik dub/translation_id on auto_next or partial messages
        if (normSrc == Storage.PLAYER_SOURCE_KODIK && !allowClearDub) {
            if (isCurrentDetail && restoredPlayerSource == Storage.PLAYER_SOURCE_KODIK) {
                if (cleanDub.isEmpty() && restoredPreferredDub.isNotEmpty() && !Storage.isGenericKodikDubLabel(restoredPreferredDub)) {
                    cleanDub = restoredPreferredDub
                }
                if (cleanTrId.isEmpty() && restoredTranslationId.isNotEmpty()) {
                    cleanTrId = restoredTranslationId
                }
            }
            if (cleanDub.isEmpty() || cleanTrId.isEmpty()) {
                val existingSaved = Storage.loadBestLocalPlayerSource(this, keys)
                if (existingSaved != null && existingSaved.source == Storage.PLAYER_SOURCE_KODIK) {
                    if (cleanDub.isEmpty() && existingSaved.preferredDub.isNotEmpty() && !Storage.isGenericKodikDubLabel(existingSaved.preferredDub)) {
                        cleanDub = existingSaved.preferredDub
                    }
                    if (cleanTrId.isEmpty() && existingSaved.translationId.isNotEmpty()) {
                        cleanTrId = existingSaved.translationId
                    }
                }
            }
        }

        if (isCurrentDetail) {
            restoredPlayerSource = normSrc
            restoredPreferredDub = cleanDub
            restoredTranslationId = cleanTrId
            if (normReason == "manual" || normReason == "kodik_msg") {
                playerSourceUserSetInSession = true
            }
        }

        val nowTs = nowUnix()
        Storage.saveLocalPlayerSource(
            context = this,
            keys = keys,
            playerSource = normSrc,
            preferredDub = cleanDub,
            translationId = cleanTrId,
            updatedAt = nowTs
        )

        val shouldUpsertWatched = (saveDub && cleanDub.isNotEmpty()) ||
            (normSrc == Storage.PLAYER_SOURCE_KODIK && (cleanDub.isNotEmpty() || cleanTrId.isNotEmpty()))
        var wIdx = findWatchedIndex(release)
        if (wIdx < 0 && shouldUpsertWatched) {
            watched.add(release.toWatchedEntry(STATUS_WATCHING))
            wIdx = watched.size - 1
        }
        if (wIdx >= 0) {
            val cur = watched[wIdx]
            var nextSrc = cur.playerSource
            var nextDub = cur.preferredDub
            var nextTrId = cur.translationId
            if (nextSrc != normSrc) {
                nextSrc = normSrc
            }
            if (cleanDub.isNotEmpty() && !Storage.isGenericKodikDubLabel(cleanDub)) {
                nextDub = cleanDub
            } else if (normSrc == Storage.PLAYER_SOURCE_KODIK &&
                Storage.isAniLibriaDubLabel(cur.preferredDub) &&
                cur.playerSource != Storage.PLAYER_SOURCE_KODIK
            ) {
                nextDub = ""
            }
            val targetTrId = if (normSrc == Storage.PLAYER_SOURCE_KODIK) cleanTrId else ""
            if (nextTrId != targetTrId &&
                (normSrc != Storage.PLAYER_SOURCE_KODIK || targetTrId.isNotEmpty() || allowClearDub)
            ) {
                nextTrId = targetTrId
            }
            if (nextSrc != cur.playerSource || nextDub != cur.preferredDub || nextTrId != cur.translationId) {
                watched[wIdx] = cur.copy(
                    playerSource = nextSrc,
                    preferredDub = nextDub,
                    translationId = nextTrId,
                    updatedAt = maxOf(cur.effectiveUpdatedAt(), nowTs)
                )
                playerSessionHadChange = true
                persistAndSync(immediate = (normReason == "manual" || normReason == "kodik_msg"))
            }
        }

        Log.i(
            "LainyPlayer",
            "[LainyPlayer] save_source keys=[${keys.joinToString(",")}] source=$normSrc dub=$cleanDub trId=$cleanTrId reason=$normReason"
        )
    }

    private fun flushPendingDetailNote() {
        val pending = noteSaveRunnable ?: return
        mainHandler.removeCallbacks(pending)
        noteSaveRunnable = null
        if (::detailNoteInput.isInitialized && currentDetail != null) {
            saveDetailNote(detailNoteInput.text.toString())
        }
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
            watched[idx] = watched[idx].copy(note = noteText, updatedAt = nowUnix())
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
            Triple(STATUS_WATCHING, I18n.tr("Смотрю", "Watching"), "#0E7490"),
            Triple(STATUS_PLANNED, I18n.tr("В планах", "Planned"), "#8A56E0"),
            Triple(STATUS_WATCHED, I18n.tr("Просмотрено", "Completed"), "#268054"),
            Triple(STATUS_DROPPED, I18n.tr("Брошено", "Dropped"), "#A8424E")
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
                    val nowTs = nowUnix()
                    val updatedEntry = if (idx >= 0) {
                        watched[idx].copy(status = stKey, hasNewEpisode = false, updatedAt = nowTs).also {
                            watched[idx] = it
                        }
                    } else {
                        (currentDetail ?: release).toWatchedEntry(stKey).copy(updatedAt = nowTs).also {
                            watched.add(it)
                        }
                    }
                    persistAndSync()
                    refreshWatchedUi()
                    updateDetailControls()
                    val shId = updatedEntry.shikimoriId ?: release.effectiveShikimoriId() ?: 0L
                    if (shId > 0L) {
                        syncShikimoriRateAsync(shId, stKey, updatedEntry.currentEpisode, updatedEntry.rating)
                    }
                }
            }
            detailStatusRow.addView(tv, marginEndParams(dp(6)))
        }

        if (existingIdx >= 0) {
            val delTv = TextView(this).apply {
                text = I18n.t("✕ Убрать")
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
            text = I18n.t("Оценка:")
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
                    watched[idx] = watched[idx].copy(rating = nextRating, updatedAt = nowUnix())
                    persistAndSync()
                    refreshWatchedUi()
                    updateDetailControls()
                }
            }
            detailRatingRow.addView(starBtn, marginEndParams(dp(4)))
        }

        val targetNote = entry?.note ?: ""
        if (!detailNoteInput.hasFocus() && detailNoteInput.text.toString() != targetNote) {
            suppressNoteWatcher = true
            detailNoteInput.setText(targetNote)
            suppressNoteWatcher = false
        }

        if (entry != null && entry.currentEpisode > 0) {
            val pos = entry.effectivePositionSec()
            val posStr = formatTimecode(pos)
            val durStr = if (entry.durationSec > 0) " / ${formatTimecode(entry.durationSec)}" else ""
            detailProgressText.visibility = View.VISIBLE
            detailProgressText.text = I18n.t("⏱ Остановились: Серия ${entry.currentEpisode} • $posStr$durStr")
        } else {
            detailProgressText.visibility = View.GONE
        }
    }

    private fun findWatchedIndex(release: AnimeRelease): Int {
        val key = Storage.normalizeTitleKey(release.displayTitle())
        val shId = release.effectiveShikimoriId()
        return watched.indexOfFirst {
            (shId != null && it.shikimoriId == shId) ||
                (release.id > 0L && it.id == release.id && it.source == release.source) ||
                Storage.normalizeTitleKey(it.title) == key
        }
    }

    private fun closeDetail() {
        cancelPendingEpisodeAd()
        flushPendingDetailNote()
        detailNoteInput.clearFocus()
        val closingRelease = currentDetail
        val closingToken = currentDetailToken
        val snapEp = lastPlayerEp
        val snapSec = lastPlayerPosSec
        val snapDur = lastPlayerDurSec
        val hadLoadedPlayer = playerPageTokenLoaded == closingToken && ::detailWebView.isInitialized
        val shouldClearCw = currentWatchingIsSet ||
            closingRelease != null ||
            snapEp > 0 ||
            playerSessionHadChange
        if (shouldClearCw) {
            pendingCurrentWatchingUpdate = FirebaseClient.CurrentWatchingUpdate.Clear
        }

        if (closingRelease != null && snapEp > 0 && snapSec > 0) {
            handlePlayerProgress(
                episode = snapEp,
                sec = snapSec,
                durationSec = snapDur,
                ended = false,
                immediatePush = true,
                reason = "close_detail",
                targetRelease = closingRelease
            )
        } else if (isDirty) {
            Storage.saveWatched(this, watched)
            Storage.saveSyncMeta(this, localUpdatedAt, 0L)
            flushCloudProgressIfDirty()
        }

        if (shouldClearCw) {
            if (pendingCurrentWatchingUpdate is FirebaseClient.CurrentWatchingUpdate.Clear) {
                clearCurrentWatchingNow("close_detail")
            } else {
                currentWatchingIsSet = false
                lastPushedCurrentWatchingKey = null
                Log.i("LainySync", "[LainySync] current_watching clear reason=close_detail_with_push")
            }
        }

        lastPlayerEp = 0
        lastPlayerPosSec = 0
        lastPlayerDurSec = 0
        playerSessionHadChange = false
        playerSourceUserSetInSession = false
        val postCloseToken = ++currentDetailToken
        isPlayerPlaying = false
        if (customVideoView != null) {
            hideCustomVideoView()
        }
        applyFullscreenSystemUi(false)
        currentBrowserUrl = null
        detailView.visibility = View.GONE
        homeView.visibility = View.VISIBLE
        animateViewIn(homeView)
        currentDetail = null
        syncBackDispatcherState()

        if (closingRelease != null && hadLoadedPlayer) {
            var tornDown = false
            val tearDownWebView = Runnable {
                if (!tornDown) {
                    tornDown = true
                    if (currentDetailToken == postCloseToken) {
                        try {
                            detailWebView.loadUrl("about:blank")
                            detailWebView.onPause()
                            playerPageTokenLoaded = -1L
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
            mainHandler.postDelayed(tearDownWebView, 250L)
            try {
                detailWebView.evaluateJavascript(
                    "window.__lainyReadProgress ? window.__lainyReadProgress(true) : '';"
                ) { raw ->
                    val parsed = parseJsProgressPayload(raw)
                    if (parsed != null) {
                        val (ep, sec, dur) = parsed
                        if (ep != snapEp || sec != snapSec || (dur > 0 && dur != snapDur) || isDirty) {
                            handlePlayerProgress(
                                episode = ep,
                                sec = sec,
                                durationSec = if (dur > 0) dur else snapDur,
                                ended = false,
                                immediatePush = true,
                                reason = "close_detail_js",
                                targetRelease = closingRelease
                            )
                        }
                    }
                    tearDownWebView.run()
                }
            } catch (_: Throwable) {
                tearDownWebView.run()
            }
        } else if (::detailWebView.isInitialized) {
            try {
                detailWebView.loadUrl("about:blank")
                detailWebView.onPause()
                playerPageTokenLoaded = -1L
            } catch (_: Throwable) {
            }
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

    private fun allLibraryGenres(): List<String> {
        val set = HashSet<String>()
        for (w in watched) {
            for (g in w.genres) {
                val t = g.trim()
                if (t.isNotEmpty()) set.add(t)
            }
        }
        return set.sortedBy { it.lowercase() }
    }

    private fun groupedEntriesForTabFiltered(
        tab: HomeTab,
        genreFilter: String?,
        applySort: Boolean
    ): List<WatchedGroup> {
        val filtered = watched.mapIndexedNotNull { idx, entry ->
            val st = normalizeStatus(entry.status)
            val matchesStatus = when (tab) {
                HomeTab.All -> true
                HomeTab.Watching -> st == STATUS_WATCHING
                HomeTab.Planned -> st == STATUS_PLANNED
                HomeTab.Watched -> st == STATUS_WATCHED
                HomeTab.Dropped -> st == STATUS_DROPPED
                HomeTab.Stats, HomeTab.Calendar, HomeTab.Downloads, HomeTab.DailyAnime -> false
            }
            if (!matchesStatus) return@mapIndexedNotNull null
            if (genreFilter != null && entry.genres.none { it.trim().equals(genreFilter, ignoreCase = true) }) {
                return@mapIndexedNotNull null
            }
            idx to entry
        }
        val groups = FranchiseGrouping.groupWatchedIndexed(filtered)
        if (!applySort) return groups
        return when (activeSort) {
            SortOrder.DateAddedDesc -> groups.sortedByDescending { g -> g.items.maxOfOrNull { it.first } ?: 0 }
            SortOrder.RatingDesc -> groups.sortedWith(
                compareByDescending<WatchedGroup> { g -> g.items.maxOfOrNull { it.second.rating } ?: 0 }
                    .thenBy { it.title.lowercase() }
            )
            SortOrder.TitleAsc -> groups.sortedBy { it.title.lowercase() }
            SortOrder.YearDesc -> groups.sortedWith(
                compareByDescending<WatchedGroup> { g -> g.items.maxOfOrNull { it.second.year ?: 0 } ?: 0 }
                    .thenBy { it.title.lowercase() }
            )
        }
    }

    private fun groupedEntriesForTab(tab: HomeTab): List<WatchedGroup> =
        groupedEntriesForTabFiltered(tab, null, false)

    private fun findContinueWatchingEntry(): WatchedEntry? {
        var best: WatchedEntry? = null
        for (e in watched) {
            val st = normalizeStatus(e.status)
            if (st == STATUS_DROPPED) continue
            val hasActivity = e.lastWatchedAt > 0L ||
                (st == STATUS_WATCHING && (e.currentEpisode > 0 || e.effectivePositionSec() > 0))
            if (!hasActivity) continue
            val cur = best
            if (cur == null ||
                e.lastWatchedAt > cur.lastWatchedAt ||
                (e.lastWatchedAt == cur.lastWatchedAt && st == STATUS_WATCHING && normalizeStatus(cur.status) != STATUS_WATCHING)
            ) {
                best = e
            }
        }
        return best
    }

    private fun updateContinueWatchingCard() {
        if (!::continueCard.isInitialized) return
        val entry = findContinueWatchingEntry()
        if (entry == null) {
            continueCard.visibility = View.GONE
            continueCard.setOnClickListener(null)
            return
        }
        continueCard.visibility = View.VISIBLE
        val ep = entry.currentEpisode.coerceAtLeast(1)
        val pos = entry.effectivePositionSec()
        val dur = entry.durationSec
        val tot = entry.effectiveTotalEpisodes()
        val timeStr = formatTimecode(pos)
        val metaParts = ArrayList<String>()
        metaParts.add(I18n.t("▶ Продолжить просмотр"))
        metaParts.add(
            if (tot > 0) (if (I18n.isEn()) "Ep $ep / $tot" else "Серия $ep / $tot")
            else (if (I18n.isEn()) "Ep $ep" else "Серия $ep")
        )
        if (dur > 0) {
            val dStr = formatTimecode(dur)
            metaParts.add("($timeStr / $dStr)")
        }
        continueMetaTv.text = metaParts.joinToString(" • ")
        continueTitleTv.text = entry.localizedTitle()
        continueBtn.text = if (I18n.isEn()) "Continue ep $ep ($timeStr)" else "Продолжить с $ep серии ($timeStr)"

        ImageLoader.loadInto(
            context = this,
            url = entry.thumbUrl ?: entry.posterUrl,
            imageView = continuePosterIv,
            maxWidthPx = 160,
            shikimoriId = entry.shikimoriId,
            isThumb = true,
            title = entry.title
        )

        val frac = when {
            dur > 0 -> (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
            tot > 0 -> (ep.toFloat() / tot.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }
        continueProgTrack.post {
            val w = continueProgTrack.width
            if (w > 0) {
                val lp = continueProgFill.layoutParams
                lp.width = (w * frac).toInt()
                continueProgFill.layoutParams = lp
            }
        }
        continueCard.setOnClickListener {
            openDetail(entry.toAnimeRelease())
        }
    }

    private fun refreshWatchedUi() {
        updateContinueWatchingCard()
        if (!isDownloadsAllowed() && activeTab == HomeTab.Downloads) {
            activeTab = HomeTab.All
        }
        val allCount = groupedEntriesForTab(HomeTab.All).size
        val watchingCount = groupedEntriesForTab(HomeTab.Watching).size
        val plannedCount = groupedEntriesForTab(HomeTab.Planned).size
        val watchedCount = groupedEntriesForTab(HomeTab.Watched).size
        val droppedCount = groupedEntriesForTab(HomeTab.Dropped).size
        val isSpecialTab = activeTab == HomeTab.Stats || activeTab == HomeTab.Calendar || activeTab == HomeTab.Downloads || activeTab == HomeTab.DailyAnime
        val genres = allLibraryGenres()
        if (selectedGenre != null && genres.none { it.equals(selectedGenre, ignoreCase = true) }) {
            selectedGenre = null
        }
        val activeGroups = if (isSpecialTab) emptyList() else groupedEntriesForTabFiltered(activeTab, selectedGenre, true)
        val displayedCount = if (activeTab == HomeTab.All || isSpecialTab) allCount else activeGroups.size

        countBadge.text = I18n.t("✦ Всего: $displayedCount")
        rebuildTabsRow(allCount, watchingCount, plannedCount, watchedCount, droppedCount)

        if (isSpecialTab) {
            filterBar.visibility = View.GONE
            emptyStateScroll.visibility = View.GONE
            watchedListView.visibility = View.GONE
            if (activeTab == HomeTab.Downloads) {
                stopDailyCountdownTicker()
                statsView.visibility = View.GONE
                calendarView.visibility = View.GONE
                dailyView.visibility = View.GONE
                downloadsView.visibility = View.VISIBLE
                attachHomeScrollHeaderTo(downloadsHeaderHost)
                renderDownloadsView()
            } else if (activeTab == HomeTab.Stats) {
                stopDailyCountdownTicker()
                downloadsView.visibility = View.GONE
                calendarView.visibility = View.GONE
                dailyView.visibility = View.GONE
                statsView.visibility = View.VISIBLE
                attachHomeScrollHeaderTo(statsHeaderHost)
                renderStatsView()
            } else if (activeTab == HomeTab.DailyAnime) {
                downloadsView.visibility = View.GONE
                statsView.visibility = View.GONE
                calendarView.visibility = View.GONE
                dailyView.visibility = View.VISIBLE
                attachHomeScrollHeaderTo(dailyHeaderHost)
                normalizeLocalDailyForToday()
                if (session == null && dailyState.anime == null && !dailyLoading && dailyError == null) {
                    rollDailyAnime(isReroll = false)
                }
                renderDailyAnimeView()
                startDailyCountdownTicker()
            } else {
                stopDailyCountdownTicker()
                downloadsView.visibility = View.GONE
                statsView.visibility = View.GONE
                dailyView.visibility = View.GONE
                calendarView.visibility = View.VISIBLE
                attachHomeScrollHeaderTo(calendarHeaderHost)
                if (!calendarFetched && !calendarLoading) {
                    fetchCalendarAsync(force = false)
                }
                renderCalendarView()
            }
            return
        }

        stopDailyCountdownTicker()
        downloadsView.visibility = View.GONE
        statsView.visibility = View.GONE
        calendarView.visibility = View.GONE
        dailyView.visibility = View.GONE
        filterBar.visibility = View.VISIBLE
        sortBtn.text = I18n.t("Сорт: ${activeSort.label} ▾")
        genreBtn.text = I18n.t("Жанр: ${selectedGenre ?: "Все жанры"} ▾")
        val plannedRawCount = watched.count { normalizeStatus(it.status) == STATUS_PLANNED }
        val showRouletteControls = activeTab == HomeTab.Planned && plannedRawCount >= 1
        rouletteFilterBtn.visibility = if (showRouletteControls) View.VISIBLE else View.GONE
        randomBtn.visibility = if (showRouletteControls) View.VISIBLE else View.GONE
        if (showRouletteControls) {
            val pal = currentAccentPalette()
            rouletteFilterBtn.text = if (rouletteShortOnly) I18n.t("Фильтр: ≤13 серий") else I18n.t("Фильтр: Все")
            rouletteFilterBtn.background = roundedBg(
                Color.parseColor("#161B2A"),
                7,
                if (rouletteShortOnly) pal.primary else Color.parseColor("#303A54")
            )
            rouletteFilterBtn.setTextColor(if (rouletteShortOnly) pal.textAccent else Color.parseColor("#DCE6FA"))
            randomBtn.background = roundedBg(Color.parseColor("#2C1642"), 7, pal.secondary)
        }

        val groups = activeGroups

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

        if (groups.isEmpty()) {
            emptyTitleTv.text = if (watched.isEmpty()) "Список пока пуст" else "В этой категории пока нет тайтлов"
            emptyStateScroll.visibility = View.VISIBLE
            watchedListView.visibility = View.GONE
            attachHomeScrollHeaderTo(emptyHeaderHost)
        } else {
            emptyStateScroll.visibility = View.GONE
            watchedListView.visibility = View.VISIBLE
            attachHomeScrollHeaderTo(watchedHeaderHost)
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
        val dlCount = downloadManager.animesSnapshot().size
        val dlActive = downloadManager.activeCount()
        val dlLabel = if (dlActive > 0) {
            I18n.tr("📥 Загрузки ($dlCount) • $dlActive", "📥 Downloads ($dlCount) • $dlActive")
        } else {
            I18n.tr("📥 Загрузки ($dlCount)", "📥 Downloads ($dlCount)")
        }
        val tabs = ArrayList<Pair<HomeTab, String>>(9).apply {
            add(HomeTab.All to I18n.tr("Все ($allCount)", "All ($allCount)"))
            add(HomeTab.Watching to I18n.tr("Смотрю ($watchingCount)", "Watching ($watchingCount)"))
            add(HomeTab.Planned to I18n.tr("В планах ($plannedCount)", "Plan to watch ($plannedCount)"))
            add(HomeTab.Watched to I18n.tr("Просмотрено ($watchedCount)", "Completed ($watchedCount)"))
            add(HomeTab.Dropped to I18n.tr("Брошено ($droppedCount)", "Dropped ($droppedCount)"))
            if (isDownloadsAllowed()) {
                add(HomeTab.Downloads to dlLabel)
            }
            add(HomeTab.Stats to I18n.tr("📊 Статистика", "📊 Statistics"))
            add(HomeTab.Calendar to I18n.tr("📅 Календарь", "📅 Calendar"))
            add(HomeTab.DailyAnime to I18n.tr("✨ Аниме дня", "✨ Daily Anime"))
        }
        val pal = currentAccentPalette()
        for ((tab, label) in tabs) {
            val active = activeTab == tab
            val isAccentTab = tab == HomeTab.Stats || tab == HomeTab.Calendar
            val bgColor = if (active) {
                if (isAccentTab) Color.parseColor("#26153D") else pal.softBg
            } else Color.parseColor("#141A2B")
            val strokeColor = if (active) {
                if (isAccentTab) pal.secondary else pal.primary
            } else Color.parseColor("#263252")
            val fgColor = if (active) {
                if (isAccentTab) Color.parseColor("#F3DCFF") else pal.textAccent
            } else Color.parseColor("#9EB0CE")

            val tv = TextView(this).apply {
                text = label
                textSize = 12f
                setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(fgColor)
                background = roundedBg(bgColor, 999, strokeColor)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnClickListener {
                    if (activeTab != tab) {
                        activeTab = tab
                        if (tab == HomeTab.DailyAnime) {
                            normalizeLocalDailyForToday()
                            val autoRoll = dailyState.anime == null && !dailyLoading && dailyError == null
                            if (session != null) {
                                syncDailyAnimeFromCloudAsync(autoRollIfEmpty = autoRoll)
                            }
                        }
                        refreshWatchedUi()
                        val targetView = when {
                            tab == HomeTab.Downloads -> downloadsView
                            tab == HomeTab.Stats -> statsView
                            tab == HomeTab.Calendar -> calendarView
                            tab == HomeTab.DailyAnime -> dailyView
                            watchedListView.visibility == View.VISIBLE -> watchedListView
                            else -> emptyStateScroll
                        }
                        animateViewIn(targetView)
                    }
                }
            }
            tabsRow.addView(tv, marginEndParams(dp(6)))
        }
    }

    private fun loadLocalPosterInto(path: String?, target: ImageView) {
        if (path.isNullOrBlank()) {
            target.setImageDrawable(null)
            return
        }
        synchronized(localPosterCache) {
            if (localPosterCache.containsKey(path)) {
                target.setImageBitmap(localPosterCache[path])
                return
            }
        }
        target.tag = path
        bgPool.execute {
            val bmp = try {
                BitmapFactory.decodeFile(path)
            } catch (_: Throwable) {
                null
            }
            synchronized(localPosterCache) {
                localPosterCache[path] = bmp
            }
            mainHandler.post {
                if (target.tag == path) {
                    target.setImageBitmap(bmp)
                }
            }
        }
    }

    private fun renderDownloadsView() {
        downloadsView.isFillViewport = true
        (downloadsHeaderHost.parent as? ViewGroup)?.removeView(downloadsHeaderHost)
        downloadsView.removeAllViews()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(0, 0, 0, dp(16))
        }
        root.addView(downloadsHeaderHost)

        val cleanupRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(10))
        }
        val autoDelOn = Storage.loadAutoDeleteWatchedDownloads(this)
        cleanupRow.addView(makeChipButton(
            if (autoDelOn) I18n.tr("✓ Автоудаление", "✓ Auto-delete") else I18n.tr("Автоудаление", "Auto-delete"),
            if (autoDelOn) "#142C3A" else "#161C2C",
            if (autoDelOn) "#00E5FF" else "#9EB0CE"
        ) {
            Storage.saveAutoDeleteWatchedDownloads(this, !autoDelOn)
            renderDownloadsView()
        }, marginEndParams(dp(6)))
        val (wc, wb) = collectWatchedDownloadedStats()
        if (wc > 0) {
            cleanupRow.addView(makeChipButton(
                I18n.tr(
                    "🧹 Удалить просмотренное ($wc, ${DownloadManager.formatBytes(wb)})",
                    "🧹 Delete watched ($wc, ${DownloadManager.formatBytes(wb)})"
                ),
                "#30161C",
                "#FCA5A5"
            ) {
                confirmCleanupWatchedDownloads()
            })
        }
        root.addView(cleanupRow)

        val tasks = downloadManager.tasksSnapshot()
        if (tasks.isNotEmpty()) {
            val qCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg(Color.parseColor("#131A2B"), 10, Color.parseColor("#2A3B5E"))
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }
            val qHead = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            qHead.addView(TextView(this).apply {
                text = I18n.tr("Очередь загрузок", "Download queue")
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#F0F6FF"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            qHead.addView(makeChipButton(I18n.tr("Очистить", "Clear"), "#1C2436", "#CBD5E1") {
                downloadManager.clearFinishedTasks()
            })
            qCard.addView(qHead)

            for (t in tasks) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, dp(8), 0, 0)
                }
                val top = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val title = if (I18n.isEn() && !t.titleEn.isNullOrBlank()) t.titleEn else t.titleRu
                val statusTxt = DownloadManager.formatTaskStatus(t)
                val infoCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                infoCol.addView(TextView(this).apply {
                    text = "$title • Ep ${t.episodeNumber} (${t.dubName}, ${t.resolution})"
                    textSize = 12.5f
                    setTextColor(Color.parseColor("#E2ECF8"))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                infoCol.addView(TextView(this).apply {
                    text = statusTxt
                    textSize = 11f
                    setTextColor(
                        when (t.status) {
                            DownloadStatus.ERROR -> Color.parseColor("#F87171")
                            DownloadStatus.COMPLETED -> Color.parseColor("#6EE7B7")
                            DownloadStatus.CANCELLED -> Color.parseColor("#94A3B8")
                            else -> Color.parseColor("#7DD3FC")
                        }
                    )
                })
                top.addView(infoCol)
                if (t.status == DownloadStatus.QUEUED || t.status == DownloadStatus.RESOLVING ||
                    t.status == DownloadStatus.DOWNLOADING || t.status == DownloadStatus.REMUXING ||
                    t.status == DownloadStatus.COMPRESSING
                ) {
                    top.addView(makeChipButton("✕", "#2D1C24", "#F87171") {
                        downloadManager.cancelTask(t.taskId)
                    })
                } else if (t.status == DownloadStatus.ERROR || t.status == DownloadStatus.CANCELLED) {
                    top.addView(makeChipButton(I18n.tr("Повторить", "Retry"), "#1A2C3E", "#7DD3FC") {
                        downloadManager.retryTask(t.taskId)
                    })
                }
                row.addView(top)
                if (t.status == DownloadStatus.DOWNLOADING || t.status == DownloadStatus.REMUXING ||
                    t.status == DownloadStatus.COMPRESSING || t.status == DownloadStatus.RESOLVING
                ) {
                    row.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                        max = 100
                        progress = (t.progress * 100).toInt().coerceIn(0, 100)
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4)).apply { topMargin = dp(4) }
                    })
                }
                qCard.addView(row)
            }
            root.addView(qCard)
        }

        val animes = downloadManager.animesSnapshot()
        if (animes.isEmpty()) {
            val emptyCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(20), dp(42), dp(20), dp(42))
            }
            emptyCol.addView(TextView(this).apply {
                text = I18n.tr("Загрузок пока нет", "No downloads yet")
                textSize = 16.5f
                setTextColor(Color.parseColor("#AFB6C4"))
                gravity = Gravity.CENTER
            })
            emptyCol.addView(TextView(this).apply {
                text = I18n.tr(
                    "Откройте любой тайтл и нажмите «Скачать», чтобы смотреть серии офлайн.",
                    "Open any anime and tap Download to watch episodes offline."
                )
                textSize = 13f
                setTextColor(Color.parseColor("#78808E"))
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, 0)
            })
            root.addView(emptyCol)
            downloadsView.addView(root)
            return
        }

        // Responsive poster grid: 2 columns on phone, 3-5 on tablet
        val cols = if (isWideScreen()) gridColumnCount() else 2
        val gap = dp(10)
        val availW = (resources.displayMetrics.widthPixels - dp(28) - gap * (cols - 1)).coerceAtLeast(dp(120))
        val cardW = availW / cols
        val posterH = (cardW * 3 / 2).coerceAtLeast(dp(140))

        var r = 0
        while (r < animes.size) {
            val gridRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = gap }
            }
            for (c in 0 until cols) {
                val idx = r + c
                if (idx < animes.size) {
                    val anime = animes[idx]
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        background = roundedBg(Color.parseColor("#141A2B"), 10, Color.parseColor("#263252"))
                        setPadding(dp(6), dp(6), dp(6), dp(8))
                        setOnClickListener {
                            pauseOnlineWebViewForOffline()
                            if (::snowOverlayView.isInitialized) {
                                snowOverlayView.visibility = View.GONE
                            }
                            homeView.visibility = View.GONE
                            offlinePlayerController.open(anime)
                            syncBackDispatcherState()
                        }
                    }
                    val pFrame = FrameLayout(this).apply {
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, posterH)
                    }
                    val pIv = ImageView(this).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        background = roundedBg(Color.parseColor("#0B0F19"), 8)
                        outlineProvider = ViewOutlineProvider.BACKGROUND
                        clipToOutline = true
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    }
                    loadLocalPosterInto(anime.posterPath, pIv)
                    val badge = TextView(this).apply {
                        text = "${anime.episodes.size} ${I18n.tr("эп.", "ep.")}"
                        textSize = 10f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.WHITE)
                        background = roundedBg(Color.parseColor("#CC0E7490"), 5)
                        setPadding(dp(6), dp(2), dp(6), dp(2))
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            Gravity.TOP or Gravity.END
                        ).apply { setMargins(0, dp(5), dp(5), 0) }
                    }
                    pFrame.addView(pIv)
                    pFrame.addView(badge)
                    card.addView(pFrame)

                    card.addView(TextView(this).apply {
                        text = anime.displayTitle()
                        textSize = 12.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor("#F0F6FF"))
                        maxLines = 2
                        setLines(2)
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(dp(2), dp(6), dp(2), dp(2))
                    })

                    val dubsStr = anime.uniqueDubs().joinToString(", ") { it.second }
                    card.addView(TextView(this).apply {
                        text = dubsStr
                        textSize = 10.5f
                        setTextColor(Color.parseColor("#7DD3FC"))
                        isSingleLine = true
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(dp(2), 0, dp(2), dp(2))
                    })

                    card.addView(TextView(this).apply {
                        text = "${anime.watchedCount()}/${anime.episodes.size} • ${DownloadManager.formatBytes(anime.totalSizeBytes())}"
                        textSize = 10.5f
                        setTextColor(Color.parseColor("#93A3BF"))
                        isSingleLine = true
                        setPadding(dp(2), 0, dp(2), dp(4))
                    })

                    val btnRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val playBtn = TextView(this).apply {
                        text = I18n.tr("▶ Смотреть", "▶ Watch")
                        textSize = 11f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor("#0A121C"))
                        background = roundedBg(Color.parseColor("#00E5FF"), 6)
                        gravity = Gravity.CENTER
                        setPadding(dp(6), dp(5), dp(6), dp(5))
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(5) }
                        setOnClickListener {
                            pauseOnlineWebViewForOffline()
                            if (::snowOverlayView.isInitialized) {
                                snowOverlayView.visibility = View.GONE
                            }
                            homeView.visibility = View.GONE
                            offlinePlayerController.open(anime)
                            syncBackDispatcherState()
                        }
                    }
                    val delBtn = TextView(this).apply {
                        text = if (dlConfirmDeleteAnimeId == anime.animeId) "✓?" else "🗑"
                        textSize = 12f
                        setTextColor(Color.parseColor("#F87171"))
                        background = roundedBg(Color.parseColor("#2A1A22"), 6)
                        setPadding(dp(8), dp(5), dp(8), dp(5))
                        setOnClickListener {
                            if (dlConfirmDeleteAnimeId == anime.animeId) {
                                dlConfirmDeleteAnimeId = null
                                downloadManager.deleteAnime(anime.animeId)
                            } else {
                                dlConfirmDeleteAnimeId = anime.animeId
                                renderDownloadsView()
                            }
                        }
                    }
                    btnRow.addView(playBtn)
                    btnRow.addView(delBtn)
                    card.addView(btnRow)

                    gridRow.addView(card, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (c < cols - 1) marginEnd = gap
                    })
                } else {
                    gridRow.addView(View(this), LinearLayout.LayoutParams(0, 0, 1f).apply {
                        if (c < cols - 1) marginEnd = gap
                    })
                }
            }
            root.addView(gridRow)
            r += cols
        }
        downloadsView.addView(root)
    }

    private fun pauseOnlineWebViewForOffline() {
        try {
            if (::detailWebView.isInitialized) {
                detailWebView.evaluateJavascript(
                    "document.querySelectorAll('video,audio').forEach(function(m){try{m.pause();}catch(e){}});",
                    null
                )
                detailWebView.onPause()
            }
        } catch (_: Throwable) {
        }
    }

    private fun handleOfflineProgressUpdated(
        anime: DownloadedAnime,
        ep: DownloadedEpisode,
        posSec: Int,
        durSec: Int,
        completed: Boolean
    ) {
        val nowTs = System.currentTimeMillis() / 1000L
        val shId = anime.shikimoriId?.takeIf { it > 0L }
        val titleKey = Storage.normalizeTitleKey(anime.titleRu)
        val idx = watched.indexOfFirst {
            (shId != null && it.shikimoriId == shId) ||
                (anime.animeId > 0L && it.id == anime.animeId) ||
                Storage.normalizeTitleKey(it.title) == titleKey
        }
        val entry = if (idx >= 0) {
            watched[idx]
        } else {
            val created = WatchedEntry(
                id = anime.animeId,
                source = anime.source,
                title = anime.titleRu,
                englishTitle = anime.titleEn,
                posterUrl = anime.posterUrl,
                shikimoriId = shId,
                status = STATUS_WATCHING,
                totalEpisodes = anime.totalEpisodes,
                episodesTotal = anime.totalEpisodes.takeIf { it > 0 },
                currentEpisode = ep.episodeNumber,
                updatedAt = nowTs
            )
            watched.add(created)
            created
        }
        val targetIdx = watched.indexOf(entry).takeIf { it >= 0 } ?: (watched.size - 1)
        val nextWatchedEps = if (completed) {
            (entry.watchedEpisodes + ep.episodeNumber).distinct().sorted()
        } else {
            entry.watchedEpisodes.filterNot { it == ep.episodeNumber }
        }
        watched[targetIdx] = entry.copy(
            currentEpisode = maxOf(entry.currentEpisode, ep.episodeNumber),
            timestampSec = posSec,
            lastPositionSec = posSec,
            durationSec = if (durSec > 0) durSec else entry.durationSec,
            lastWatchedAt = nowTs,
            updatedAt = nowTs,
            watchedEpisodes = nextWatchedEps
        )
        val tcKey = Storage.playbackTimecodeKey(entry.id, entry.source, entry.shikimoriId, entry.title)
        Storage.saveLocalPlaybackTimecode(this, tcKey, ep.episodeNumber, posSec, durSec, nowTs, allowZero = completed)
        Storage.saveWatched(this, watched)
        localUpdatedAt = maxOf(nowTs, localUpdatedAt + 1L)
        isDirty = true
        Storage.saveSyncMeta(this, localUpdatedAt, 0L)
        if (session != null) {
            flushCloudProgressIfDirty()
        }
        if (completed && Storage.loadAutoDeleteWatchedDownloads(this) && isDownloadsAllowed()) {
            val playingCur = ::offlinePlayerController.isInitialized && offlinePlayerController.isShown
            if (!playingCur) {
                downloadManager.deleteEpisode(anime.animeId, ep.dubSlug, ep.episodeNumber)
            }
        }
    }

    private fun collectWatchedDownloadedEpisodes(): List<Triple<Long, String, Pair<Int, Long>>> {
        val out = ArrayList<Triple<Long, String, Pair<Int, Long>>>()
        for (anime in downloadManager.animesSnapshot()) {
            for (ep in anime.episodes) {
                if (ep.completed) {
                    out.add(Triple(anime.animeId, ep.dubSlug, ep.episodeNumber to ep.fileSizeBytes))
                }
            }
        }
        return out
    }

    private fun collectWatchedDownloadedStats(): Pair<Int, Long> {
        val list = collectWatchedDownloadedEpisodes()
        return list.size to list.sumOf { it.third.second }
    }

    private fun confirmCleanupWatchedDownloads() {
        val list = collectWatchedDownloadedEpisodes()
        if (list.isEmpty()) {
            showToast(I18n.tr("Нет просмотренных скачанных серий", "No watched downloaded episodes"))
            return
        }
        val count = list.size
        val freed = list.sumOf { it.third.second }
        val dlg = AlertDialog.Builder(this)
            .setTitle(I18n.tr("🧹 Удалить просмотренное", "🧹 Delete watched"))
            .setMessage(
                I18n.tr(
                    "Удалить $count просмотренных серий и освободить примерно ${DownloadManager.formatBytes(freed)}?",
                    "Remove $count watched episode file(s) and free approximately ${DownloadManager.formatBytes(freed)}?"
                )
            )
            .setPositiveButton(I18n.tr("Удалить", "Delete")) { _, _ ->
                for ((aId, slug, pair) in list) {
                    downloadManager.deleteEpisode(aId, slug, pair.first)
                }
                showToast(
                    I18n.tr(
                        "Удалено просмотренных серий: $count (~${DownloadManager.formatBytes(freed)})",
                        "Removed $count watched episode(s) (~${DownloadManager.formatBytes(freed)})"
                    )
                )
                if (activeTab == HomeTab.Downloads) renderDownloadsView()
            }
            .setNegativeButton(I18n.tr("Отмена", "Cancel"), null)
            .create()
        styleAlertDialog(dlg)
        dlg.show()
    }

    private fun showDownloadDialog() {
        if (!isDownloadsAllowed()) return
        val rel = currentDetail ?: return
        data class DubOpt(val name: String, val isAl: Boolean, val embedUrl: String, val isMovie: Boolean, val epCount: Int)

        fun collectDubOptions(): List<DubOpt> {
            val out = ArrayList<DubOpt>()
            if (alEpisodes.isNotEmpty()) {
                out.add(
                    DubOpt(
                        name = "AniLiberty",
                        isAl = true,
                        embedUrl = "",
                        isMovie = alEpisodes.size == 1 && rel.releaseType?.lowercase()?.contains("фильм") == true,
                        epCount = alEpisodes.size
                    )
                )
            }
            val realKodik = ArrayList<DubOpt>()
            val fallbackKodik = ArrayList<DubOpt>()
            fun addTr(tr: KodikTranslation) {
                if (tr.embedUrl.isBlank()) return
                val opt = DubOpt(
                    name = tr.title,
                    isAl = false,
                    embedUrl = tr.embedUrl,
                    isMovie = tr.isMovie,
                    epCount = maxOf(tr.episodesCount, if (tr.isMovie) 1 else 0)
                )
                if (tr.isFallbackFindPlayer || Storage.isGenericKodikDubLabel(tr.title)) {
                    fallbackKodik.add(opt)
                } else if (realKodik.none { it.name.equals(opt.name, ignoreCase = true) }) {
                    realKodik.add(opt)
                }
            }
            kodikCatalog?.translations?.forEach { addTr(it) }
            liveKodikTranslations.forEach { addTr(it) }
            if (realKodik.isNotEmpty()) out.addAll(realKodik) else out.addAll(fallbackKodik)
            return out
        }

        val options = ArrayList(collectDubOptions())
        if (options.isEmpty()) {
            showToast(I18n.tr("Дождитесь загрузки источников плеера", "Wait for player sources to load"))
            return
        }

        val animeId = rel.effectiveShikimoriId() ?: rel.id
        var selectedDubIdx = if (restoredPreferredDub.isNotBlank()) {
            options.indexOfFirst { it.name.contains(restoredPreferredDub, ignoreCase = true) }.coerceAtLeast(0)
        } else 0
        var selectedRes = "720p"
        var availableRes = emptyList<String>()
        var probing = true
        var probeFailed = false
        val selectedEps = HashSet<Int>()
        val curEp = maxOf(lastPlayerEp, pendingResumeEpisode ?: 1, 1)
        selectedEps.add(curEp)
        var compressEnabled = false

        val dlgRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#121726"))
            setPadding(dp(16), dp(14), dp(16), dp(12))
        }
        val dlgTitle = TextView(this).apply {
            text = rel.displayTitle()
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F0F6FF"))
        }
        dlgRoot.addView(dlgTitle)

        // Dub picker chip
        val dubBtn = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#A0F8FF"))
            background = roundedBg(Color.parseColor("#162336"), 8, Color.parseColor("#00E5FF"))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        }
        dlgRoot.addView(dubBtn)

        val resOuter = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        }
        resOuter.addView(TextView(this).apply {
            text = "${I18n.tr("Качество:", "Quality:")} "
            textSize = 12.5f
            setTextColor(Color.parseColor("#A8B4C8"))
        })
        val resScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val resRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        resScroll.addView(resRow)
        resOuter.addView(resScroll)
        dlgRoot.addView(resOuter)

        val resErrorTv = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#FBBF24"))
            setPadding(dp(2), dp(4), 0, 0)
            visibility = View.GONE
        }
        dlgRoot.addView(resErrorTv)

        val compressCb = CheckBox(this).apply {
            text = I18n.tr("Сжимать видео (экономия места)", "Compress video (save space)")
            setTextColor(Color.parseColor("#DCE6FA"))
            textSize = 12.5f
            isChecked = false
            setOnCheckedChangeListener { _, checked -> compressEnabled = checked }
        }
        dlgRoot.addView(compressCb)
        dlgRoot.addView(TextView(this).apply {
            text = I18n.tr(
                "По умолчанию быстрое сохранение MP4 без потерь. При включении выполняется аппаратное сжатие MediaCodec (если поддерживается устройством).",
                "Fast lossless MP4 remux by default. Enabling attempts hardware MediaCodec compression (if supported by device)."
            )
            textSize = 10.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(dp(4), 0, 0, dp(8))
        })

        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        dlgRoot.addView(quickRow)

        val epScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(210)).apply { topMargin = dp(8) }
        }
        val epList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        epScroll.addView(epList)
        dlgRoot.addView(epScroll)

        var dialogRef: AlertDialog? = null
        val okBtnRef = arrayOfNulls<TextView>(1)
        lateinit var probeResolutions: () -> Unit

        fun updateOkBtn() {
            val btn = okBtnRef[0] ?: return
            val canStart = selectedEps.isNotEmpty() && options.isNotEmpty()
            btn.text = "${I18n.tr("⬇ Скачать", "⬇ Download")} (${selectedEps.size})"
            btn.alpha = if (canStart) 1f else 0.45f
            btn.isEnabled = canStart
        }

        fun renderResRow() {
            resRow.removeAllViews()
            if (probing) {
                resErrorTv.visibility = View.GONE
                resRow.addView(ProgressBar(this).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(6) }
                })
                resRow.addView(TextView(this).apply {
                    text = I18n.tr("Проверка...", "Checking...")
                    textSize = 12f
                    setTextColor(Color.parseColor("#94A3B8"))
                })
            } else {
                val allOrdered = listOf("360p", "480p", "720p", "1080p")
                val chips = if (availableRes.isNotEmpty() && !probeFailed) {
                    allOrdered.filter { it in availableRes || it == "1080p" }
                } else {
                    allOrdered
                }
                if (selectedRes !in chips) {
                    selectedRes = if ("720p" in chips) "720p" else chips.last()
                }
                for (r in chips) {
                    val active = r == selectedRes
                    val present = availableRes.isEmpty() || r in availableRes
                    val chip = makeChipButton(
                        r,
                        if (active) "#143448" else "#1D2436",
                        if (active) "#A0F8FF" else if (present) "#CBD5E1" else "#94A3B8"
                    ) {
                        selectedRes = r
                        renderResRow()
                    }
                    resRow.addView(chip, marginEndParams(dp(6)))
                }
                if (probeFailed) {
                    resRow.addView(makeChipButton(I18n.tr("Повторить", "Retry"), "#2D2234", "#FCD34D") {
                        probeResolutions()
                    })
                    resErrorTv.setTextColor(Color.parseColor("#FBBF24"))
                    resErrorTv.text = I18n.tr(
                        "Не удалось получить доступные качества — будет выбрано ближайшее доступное.",
                        "Failed to fetch available qualities — closest available quality will be used."
                    )
                    resErrorTv.visibility = View.VISIBLE
                } else if (selectedRes == "1080p" && availableRes.isNotEmpty() && "1080p" !in availableRes) {
                    val best = availableRes.last()
                    resErrorTv.setTextColor(Color.parseColor("#7DD3FC"))
                    resErrorTv.text = if (I18n.isEn()) {
                        "If 1080p is unavailable for an episode, the highest available ($best) will be downloaded automatically."
                    } else {
                        "Если 1080p недоступно для серии, автоматически скачается максимальное доступное ($best)."
                    }
                    resErrorTv.visibility = View.VISIBLE
                } else {
                    resErrorTv.visibility = View.GONE
                }
            }
            updateOkBtn()
        }

        fun renderEpCheckboxes() {
            val opt = options[selectedDubIdx]
            val totalEps = maxOf(opt.epCount, rel.episodesTotal ?: 0, curEp, 1)
            val slug = DownloadManager.slugifyDub(opt.name)
            epList.removeAllViews()
            for (ep in 1..totalEps) {
                val already = downloadManager.hasEpisode(animeId, slug, ep)
                val cb = CheckBox(this).apply {
                    text = "${I18n.tr("Серия", "Ep.")} $ep" + if (already) " ✓" else ""
                    setTextColor(if (already) Color.parseColor("#34D399") else Color.parseColor("#E2ECF8"))
                    textSize = 13f
                    isChecked = ep in selectedEps
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) selectedEps.add(ep) else selectedEps.remove(ep)
                        updateOkBtn()
                    }
                }
                epList.addView(cb)
            }
            updateOkBtn()
        }

        probeResolutions = {
            val opt = options[selectedDubIdx]
            dubBtn.text = "${I18n.tr("Озвучка:", "Dub:")} ${opt.name} ▾"
            probing = true
            probeFailed = false
            availableRes = emptyList()
            renderResRow()
            renderEpCheckboxes()
            val probeEp = minOf(curEp, maxOf(opt.epCount, rel.episodesTotal ?: 0, 1))
            val spec = if (opt.isAl) {
                val epObj = alEpisodes.firstOrNull { (it.ordinal?.toInt() ?: 0) == probeEp } ?: alEpisodes.first()
                DownloadSourceSpec.AniLiberty(epObj)
            } else {
                DownloadSourceSpec.Kodik(opt.embedUrl, opt.isMovie)
            }
            bgPool.execute {
                try {
                    val found = DownloadManager.probeAvailableResolutions(spec, probeEp)
                    mainHandler.post {
                        probing = false
                        probeFailed = false
                        availableRes = found
                        if (selectedRes != "1080p" && selectedRes !in found) {
                            selectedRes = if ("720p" in found) "720p" else found.last()
                        }
                        renderResRow()
                    }
                } catch (_: Throwable) {
                    mainHandler.post {
                        probing = false
                        probeFailed = true
                        availableRes = emptyList()
                        renderResRow()
                    }
                }
            }
        }

        // If only fallback dub exists, refresh real Kodik translations in background
        val shIdForRefresh = rel.effectiveShikimoriId()
        val onlyGenericKodik = options.none { !it.isAl && !Storage.isGenericKodikDubLabel(it.name) }
        if (shIdForRefresh != null && shIdForRefresh > 0L && onlyGenericKodik) {
            bgPool.execute {
                val res = AnimeApi.fetchKodikCatalogWithTitles(
                    shIdForRefresh.toString(),
                    rel.englishTitle,
                    rel.mainTitle,
                    rel.year
                )
                if (res is ApiResult.Ok && res.value.translations.any { !it.isFallbackFindPlayer && !Storage.isGenericKodikDubLabel(it.title) }) {
                    mainHandler.post {
                        kodikCatalog = res.value
                        val prevName = options.getOrNull(selectedDubIdx)?.name.orEmpty()
                        val updated = collectDubOptions()
                        if (updated.isNotEmpty()) {
                            options.clear()
                            options.addAll(updated)
                            selectedDubIdx = options.indexOfFirst { it.name.equals(prevName, ignoreCase = true) }.coerceAtLeast(0)
                            if (dialogRef?.isShowing == true) {
                                probeResolutions()
                            }
                        }
                    }
                }
            }
        }

        dubBtn.setOnClickListener {
            val names = options.map { it.name }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle(I18n.tr("Выберите озвучку", "Select dub"))
                .setItems(names) { _, which ->
                    selectedDubIdx = which
                    probeResolutions()
                }
                .show()
        }

        quickRow.addView(makeChipButton(I18n.tr("Текущая", "Current"), "#1B2234", "#DCE6FA") {
            selectedEps.clear()
            selectedEps.add(curEp)
            renderEpCheckboxes()
        }, marginEndParams(dp(6)))
        quickRow.addView(makeChipButton(I18n.tr("Все", "All"), "#1B2234", "#DCE6FA") {
            val total = maxOf(options[selectedDubIdx].epCount, rel.episodesTotal ?: 0, curEp, 1)
            for (e in 1..total) selectedEps.add(e)
            renderEpCheckboxes()
        }, marginEndParams(dp(6)))
        quickRow.addView(makeChipButton(I18n.tr("Диапазон", "Range"), "#1B2234", "#DCE6FA") {
            val total = maxOf(options[selectedDubIdx].epCount, rel.episodesTotal ?: 0, curEp, 1)
            val rangeBox = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(6))
            }
            val fromEt = EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText("1")
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val toEt = EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(total.toString())
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            rangeBox.addView(TextView(this).apply { text = I18n.tr("С ", "From "); setTextColor(Color.LTGRAY) })
            rangeBox.addView(fromEt)
            rangeBox.addView(TextView(this).apply { text = I18n.tr(" по ", " to "); setTextColor(Color.LTGRAY) })
            rangeBox.addView(toEt)
            val rd = AlertDialog.Builder(this)
                .setTitle(I18n.tr("Выбор диапазона серий", "Select episode range"))
                .setView(rangeBox)
                .setPositiveButton(I18n.tr("Применить", "Apply")) { _, _ ->
                    val a = fromEt.text.toString().toIntOrNull()?.coerceIn(1, total) ?: 1
                    val b = toEt.text.toString().toIntOrNull()?.coerceIn(1, total) ?: total
                    val lo = minOf(a, b)
                    val hi = maxOf(a, b)
                    for (e in lo..hi) selectedEps.add(e)
                    renderEpCheckboxes()
                }
                .setNegativeButton(I18n.tr("Отмена", "Cancel"), null)
                .create()
            styleAlertDialog(rd)
            rd.show()
        }, marginEndParams(dp(6)))
        quickRow.addView(makeChipButton(I18n.tr("Сброс", "Clear"), "#1B2234", "#DCE6FA") {
            selectedEps.clear()
            renderEpCheckboxes()
        })

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(10), 0, 0)
        }
        val cancelBtn = makeChipButton(I18n.tr("Отмена", "Cancel"), "#1E2538", "#CBD5E1") {
            dialogRef?.dismiss()
        }
        val startBtn = TextView(this).apply {
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0A121C"))
            background = roundedBg(Color.parseColor("#00E5FF"), 7)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener {
                if (selectedEps.isEmpty() || options.isEmpty()) return@setOnClickListener
                val opt = options[selectedDubIdx]
                val reqs = selectedEps.sorted().map { epNum ->
                    val spec = if (opt.isAl) {
                        val epObj = alEpisodes.firstOrNull { (it.ordinal?.toInt() ?: 0) == epNum } ?: alEpisodes.first()
                        DownloadSourceSpec.AniLiberty(epObj)
                    } else {
                        DownloadSourceSpec.Kodik(opt.embedUrl, opt.isMovie)
                    }
                    EnqueueDownloadRequest(
                        animeId = animeId,
                        source = rel.source,
                        shikimoriId = rel.effectiveShikimoriId(),
                        titleRu = rel.mainTitle,
                        titleEn = rel.englishTitle,
                        posterUrl = rel.posterUrl ?: rel.thumbUrl,
                        totalEpisodes = rel.episodesTotal ?: opt.epCount,
                        episodeNumber = epNum,
                        dubName = opt.name,
                        resolution = selectedRes,
                        compress = compressEnabled,
                        sourceSpec = spec
                    )
                }
                enqueueDownloadsWithNotifPermission(reqs)
                dialogRef?.dismiss()
            }
        }
        okBtnRef[0] = startBtn
        footer.addView(cancelBtn, marginEndParams(dp(8)))
        footer.addView(startBtn)
        dlgRoot.addView(footer)

        val dlg = AlertDialog.Builder(this)
            .setTitle(I18n.tr("⬇ Скачать серии", "⬇ Download episodes"))
            .setView(dlgRoot)
            .create()
        onLiveKodikDubsUpdated = {
            if (dlg.isShowing) {
                val prevName = options.getOrNull(selectedDubIdx)?.name.orEmpty()
                val prevUrl = options.getOrNull(selectedDubIdx)?.embedUrl.orEmpty()
                val updated = collectDubOptions()
                if (updated.isNotEmpty()) {
                    options.clear()
                    options.addAll(updated)
                    selectedDubIdx = options.indexOfFirst { prevName.isNotEmpty() && it.name.equals(prevName, ignoreCase = true) }.coerceAtLeast(0)
                    val cur = options[selectedDubIdx]
                    if (cur.name != prevName || cur.embedUrl != prevUrl) {
                        probeResolutions()
                    }
                }
            }
        }
        dlg.setOnDismissListener {
            onLiveKodikDubsUpdated = null
        }
        dialogRef = dlg
        styleAlertDialog(dlg)
        dlg.show()
        probeResolutions()
    }

    private fun showCollectionDialog(group: WatchedGroup) {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#10131E"))
        }
        val listCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(12))
        }
        var dlgRef: AlertDialog? = null
        val epPrefix = I18n.tr("Сер.", "Ep")
        for ((_, entry) in group.items) {
            val tot = entry.effectiveTotalEpisodes()
            val epTxt = if (tot > 0) "$epPrefix ${entry.currentEpisode}/$tot" else "$epPrefix ${entry.currentEpisode}"
            val stLbl = when (normalizeStatus(entry.status)) {
                STATUS_WATCHING -> I18n.tr("Смотрю", "Watching")
                STATUS_PLANNED -> I18n.tr("В планах", "Planned")
                STATUS_DROPPED -> I18n.tr("Брошено", "Dropped")
                else -> I18n.tr("Просмотрено", "Completed")
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg(Color.parseColor("#141A2B"), 10, Color.parseColor("#263252"))
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                setOnClickListener {
                    dlgRef?.dismiss()
                    openDetail(entry.toAnimeRelease())
                }
            }
            row.addView(TextView(this).apply {
                text = entry.localizedTitle()
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#F0F6FF"))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            row.addView(TextView(this).apply {
                text = "$stLbl • $epTxt"
                textSize = 12f
                setTextColor(Color.parseColor("#93A3BF"))
                setPadding(0, dp(3), 0, 0)
            })
            listCol.addView(row)
        }
        scroll.addView(listCol)
        val dlg = AlertDialog.Builder(this)
            .setTitle("📚 ${group.title} (${group.items.size})")
            .setView(scroll)
            .setNegativeButton(I18n.tr("Закрыть", "Close"), null)
            .create()
        dlgRef = dlg
        styleAlertDialog(dlg)
        dlg.show()
    }

    private fun showSortDialog() {
        val orders = SortOrder.values()
        val labels = orders.map { I18n.t(it.label) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(I18n.tr("Сортировка библиотеки", "Sort library"))
            .setItems(labels) { _, which ->
                activeSort = orders[which]
                refreshWatchedUi()
            }
            .show()
    }

    private fun showGenreDialog() {
        val genres = allLibraryGenres()
        val labels = (listOf(I18n.tr("Все жанры", "All genres")) + genres.map { I18n.translateGenre(it) }).toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(I18n.tr("Фильтр по жанру", "Filter by genre"))
            .setItems(labels) { _, which ->
                selectedGenre = if (which == 0) null else genres[which - 1]
                refreshWatchedUi()
            }
            .show()
    }

    private fun pickRandomPlanned() {
        val pal = currentAccentPalette()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = roundedBg(Color.parseColor("#121829"), 14, pal.primary)
        }

        val titleTv = TextView(this).apply {
            text = "🎲 Рулетка «Запланировано»"
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F0F6FF"))
        }
        root.addView(titleTv)

        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val allFilterBtn = TextView(this).apply {
            text = "Все"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        val shortFilterBtn = TextView(this).apply {
            text = "Короткие до 13 серий"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        filterRow.addView(allFilterBtn, marginEndParams(dp(8)))
        filterRow.addView(shortFilterBtn)
        root.addView(filterRow)

        val statusTv = TextView(this).apply {
            text = "🎰 Крутим рулетку..."
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(pal.primary)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12); bottomMargin = dp(8) }
        }
        root.addView(statusTv)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(Color.parseColor("#161E33"), 12, pal.primary)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val posterIv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = roundedBg(Color.parseColor("#1D2640"), 8)
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(102)).apply { marginEnd = dp(12) }
        }
        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val animeTitleTv = TextView(this).apply {
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F5F8FF"))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val animeMetaTv = TextView(this).apply {
            textSize = 12f
            setTextColor(pal.primary)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(5) }
        }
        val animeGenresTv = TextView(this).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        infoCol.addView(animeTitleTv)
        infoCol.addView(animeMetaTv)
        infoCol.addView(animeGenresTv)
        card.addView(posterIv)
        card.addView(infoCol)
        root.addView(card)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        val watchNowBtn = TextView(this).apply {
            text = "▶ Смотреть сейчас"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0B0F19"))
            gravity = Gravity.CENTER
            background = roundedBg(pal.primary, 10)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            isEnabled = false
            alpha = 0.5f
        }
        val spinAgainBtn = TextView(this).apply {
            text = "🎲 Крутить ещё"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E8F0FF"))
            gravity = Gravity.CENTER
            background = roundedBg(Color.parseColor("#1D2640"), 10, pal.secondary)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        btnRow.addView(
            watchNowBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f).apply { marginEnd = dp(8) }
        )
        btnRow.addView(
            spinAgainBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        root.addView(btnRow)

        val dialog = AlertDialog.Builder(this)
            .setView(root)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        var activeSpinToken = 0
        var winnerEntry: WatchedEntry? = null
        val pendingRunnables = ArrayList<Runnable>()

        fun cancelPendingSpins() {
            activeSpinToken++
            for (r in pendingRunnables) mainHandler.removeCallbacks(r)
            pendingRunnables.clear()
        }

        fun updateFilterPills() {
            allFilterBtn.background = roundedBg(
                if (!rouletteShortOnly) pal.softBg else Color.parseColor("#161E33"),
                8,
                if (!rouletteShortOnly) pal.primary else Color.parseColor("#2A3550")
            )
            allFilterBtn.setTextColor(if (!rouletteShortOnly) Color.WHITE else Color.parseColor("#9EB0CE"))
            shortFilterBtn.background = roundedBg(
                if (rouletteShortOnly) pal.softBg else Color.parseColor("#161E33"),
                8,
                if (rouletteShortOnly) pal.secondary else Color.parseColor("#2A3550")
            )
            shortFilterBtn.setTextColor(if (rouletteShortOnly) Color.WHITE else Color.parseColor("#9EB0CE"))
        }

        fun bindCard(entry: WatchedEntry, isWinner: Boolean) {
            animeTitleTv.text = entry.localizedTitle()
            val meta = ArrayList<String>()
            entry.year?.let { meta.add(it.toString()) }
            val ep = entry.effectiveTotalEpisodes()
            if (ep > 0) meta.add("$ep эп.")
            entry.releaseType?.takeIf { it.isNotBlank() }?.let { meta.add(it) }
            animeMetaTv.text = meta.joinToString("  •  ")
            animeGenresTv.text = entry.genres.take(4).joinToString(", ")
            val pUrl = entry.thumbUrl ?: entry.posterUrl
            posterIv.setImageDrawable(null)
            if (!pUrl.isNullOrBlank()) {
                ImageLoader.loadInto(
                    context = this,
                    url = pUrl,
                    imageView = posterIv,
                    maxWidthPx = 220,
                    shikimoriId = entry.shikimoriId,
                    isThumb = true,
                    title = entry.title
                )
            }
            card.background = roundedBg(
                if (isWinner) Color.parseColor("#1B2142") else Color.parseColor("#161E33"),
                12,
                if (isWinner) pal.secondary else pal.primary
            )
            card.animate().cancel()
            card.scaleX = if (isWinner) 0.96f else 0.985f
            card.scaleY = if (isWinner) 0.96f else 0.985f
            card.animate().scaleX(1f).scaleY(1f).setDuration(if (isWinner) 220L else 85L).start()
        }

        fun startSpin() {
            cancelPendingSpins()
            updateFilterPills()
            val candidates = watched.filter { normalizeStatus(it.status) == STATUS_PLANNED }.filter {
                if (!rouletteShortOnly) true else {
                    val ep = it.effectiveTotalEpisodes()
                    ep in 1..13
                }
            }
            if (candidates.isEmpty()) {
                winnerEntry = null
                statusTv.text = if (rouletteShortOnly) {
                    "Нет коротких тайтлов (≤13 серий) в «Запланировано»"
                } else {
                    "Список «Запланировано» пуст"
                }
                statusTv.setTextColor(Color.parseColor("#F59E0B"))
                animeTitleTv.text = "—"
                animeMetaTv.text = ""
                animeGenresTv.text = ""
                posterIv.setImageDrawable(null)
                watchNowBtn.isEnabled = false
                watchNowBtn.alpha = 0.45f
                return
            }

            val pool = candidates.filter { it.title != lastRandomTitle }.ifEmpty { candidates }
            val chosen = pool[(Math.random() * pool.size).toInt().coerceIn(0, pool.lastIndex)]
            val targetIdx = candidates.indexOfFirst { it.title == chosen.title }.coerceAtLeast(0)
            lastRandomTitle = chosen.title
            winnerEntry = null
            watchNowBtn.isEnabled = false
            watchNowBtn.alpha = 0.5f
            statusTv.text = "🎰 Крутим рулетку..."
            statusTv.setTextColor(pal.primary)

            val spinToken = activeSpinToken
            val totalSteps = 16
            var delayMs = 0L
            for (step in 0..totalSteps) {
                val frac = step.toFloat() / totalSteps.toFloat()
                val stepDelay = (55L + (frac * frac * 175f).toLong())
                val isLast = step == totalSteps
                val showIdx = if (isLast) targetIdx else (targetIdx + (totalSteps - step)) % candidates.size
                val r = Runnable {
                    if (spinToken != activeSpinToken || !dialog.isShowing) return@Runnable
                    val item = candidates[showIdx]
                    bindCard(item, isLast)
                    if (isLast) {
                        winnerEntry = item
                        statusTv.text = "✨ Выпало аниме!"
                        statusTv.setTextColor(pal.secondary)
                        watchNowBtn.isEnabled = true
                        watchNowBtn.alpha = 1f
                    }
                }
                pendingRunnables.add(r)
                mainHandler.postDelayed(r, delayMs)
                delayMs += stepDelay
            }
        }

        allFilterBtn.setOnClickListener {
            if (rouletteShortOnly) {
                rouletteShortOnly = false
                refreshWatchedUi()
                startSpin()
            }
        }
        shortFilterBtn.setOnClickListener {
            if (!rouletteShortOnly) {
                rouletteShortOnly = true
                refreshWatchedUi()
                startSpin()
            }
        }
        spinAgainBtn.setOnClickListener { startSpin() }
        watchNowBtn.setOnClickListener {
            val w = winnerEntry ?: return@setOnClickListener
            cancelPendingSpins()
            dialog.dismiss()
            openDetail(w.toAnimeRelease())
        }
        dialog.setOnDismissListener { cancelPendingSpins() }
        dialog.show()
        startSpin()
    }

    private fun showShikimoriImportDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#10131E"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(dp(20), dp(14), dp(20), dp(14))
        }
        layout.addView(TextView(this).apply {
            text = "Введите никнейм (или ссылку на профиль) пользователя Shikimori:"
            textSize = 13f
            setTextColor(Color.parseColor("#C8D4E8"))
            setPadding(0, 0, 0, dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })
        val nickEdit = EditText(this).apply {
            hint = "Например: Lainy"
            isSingleLine = true
            setTextColor(Color.parseColor("#F0F4FA"))
            setHintTextColor(Color.parseColor("#78808E"))
            background = roundedBg(Color.parseColor("#11141B"), 8, Color.parseColor("#384154"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val statusTv = TextView(this).apply {
            textSize = 12.5f
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        layout.addView(nickEdit)
        layout.addView(statusTv)

        val dialog = AlertDialog.Builder(this)
            .setTitle("🌸 Импорт со Shikimori")
            .setView(layout)
            .setPositiveButton(I18n.tr("Загрузить список", "Load list"), null)
            .setNegativeButton(I18n.t("Отмена"), null)
            .create()
        styleAlertDialog(dialog)

        dialog.setOnShowListener {
            val btn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            btn.setOnClickListener {
                val nick = nickEdit.text.toString().trim()
                if (nick.isEmpty()) {
                    statusTv.visibility = View.VISIBLE
                    statusTv.setTextColor(Color.parseColor("#E17878"))
                    statusTv.text = I18n.tr("Введите никнейм пользователя Shikimori.", "Enter a Shikimori username.")
                    return@setOnClickListener
                }
                btn.isEnabled = false
                statusTv.visibility = View.VISIBLE
                statusTv.setTextColor(Color.parseColor("#A0B9E6"))
                statusTv.text = I18n.tr("Загрузка списка со Shikimori...", "Loading list from Shikimori...")

                bgPool.execute {
                    val res = AnimeApi.fetchShikimoriUserList(nick)
                    mainHandler.post {
                        btn.isEnabled = true
                        when (res) {
                            is ApiResult.Ok -> {
                                val (added, updated) = Storage.mergeShikimoriImport(res.value, watched)
                                if (added > 0 || updated > 0) {
                                    persistAndSync()
                                    refreshWatchedUi()
                                }
                                dialog.dismiss()
                                showToast("Импорт со Shikimori: добавлено $added, обновлено $updated")
                            }
                            is ApiResult.Err -> {
                                statusTv.setTextColor(Color.parseColor("#E17878"))
                                statusTv.text = res.message
                            }
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    private fun fetchCalendarAsync(force: Boolean) {
        if (calendarLoading || (calendarFetched && !force)) return
        calendarLoading = true
        calendarError = null
        if (activeTab == HomeTab.Calendar) renderCalendarView()

        bgPool.execute {
            val res = AnimeApi.fetchShikimoriCalendar()
            mainHandler.post {
                calendarLoading = false
                calendarFetched = true
                when (res) {
                    is ApiResult.Ok -> {
                        calendarItems = res.value
                        calendarError = null
                    }
                    is ApiResult.Err -> {
                        calendarError = res.message
                    }
                }
                if (activeTab == HomeTab.Calendar) {
                    renderCalendarView()
                }
            }
        }
    }

    private fun isWideScreen(): Boolean = resources.displayMetrics.widthPixels >= dp(600)

    private fun gridColumnCount(): Int {
        val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        return (widthDp / 175f).toInt().coerceIn(3, 5)
    }

    private fun startEnglishTitlesBackfillIfNeeded() {
        if (englishBackfillStarted) return
        val missingIds = watched
            .filter { it.englishTitle.isNullOrBlank() && (it.shikimoriId ?: 0L) > 0L }
            .mapNotNull { it.shikimoriId }
            .distinct()
        if (missingIds.isEmpty()) return
        englishBackfillStarted = true
        bgPool.execute {
            val map = AnimeApi.fetchShikimoriEnglishTitlesBatch(missingIds)
            if (map.isEmpty()) return@execute
            mainHandler.post {
                var changed = false
                for (i in watched.indices) {
                    val e = watched[i]
                    val shId = e.shikimoriId ?: continue
                    if (e.englishTitle.isNullOrBlank()) {
                        val en = map[shId]
                        if (!en.isNullOrBlank()) {
                            watched[i] = e.copy(englishTitle = en)
                            changed = true
                        }
                    }
                }
                if (changed) {
                    Storage.saveWatched(this, watched)
                    refreshWatchedUi()
                }
            }
        }
    }

    private fun attachHomeScrollHeaderTo(host: FrameLayout) {
        if (!::homeScrollHeader.isInitialized) return
        if (homeScrollHeader.parent === host) return
        (homeScrollHeader.parent as? ViewGroup)?.removeView(homeScrollHeader)
        host.addView(
            homeScrollHeader,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
    }

    private fun isSubscribed(): Boolean = isUserPremium(
        isPremium = userProfile.isPremium,
        permanent = userProfile.permanent,
        tier = userProfile.tier,
        expiresAtRaw = userProfile.expiresAt
    )

    private fun stopDailyCountdownTicker() {
        dailyCountdownRunnable?.let { mainHandler.removeCallbacks(it) }
        dailyCountdownRunnable = null
    }

    private fun normalizeLocalDailyForToday(): Boolean {
        val today = Storage.localDateString()
        if (!Storage.isValidYmd(dailyState.date) || dailyState.date < today) {
            dailyState = DailyAnimeState(date = today, anime = null, rerollsUsed = 0, updatedAt = 0L)
            Storage.saveDailyAnimeState(this, dailyState)
            return true
        }
        return false
    }

    private fun applyMergedDailyStateFromCloud(remote: DailyAnimeState?): Storage.DailyAnimeMergeResult {
        val normalized = normalizeLocalDailyForToday()
        val merge = Storage.mergeDailyAnimeStates(dailyState, remote)
        if (merge.localChanged || normalized) {
            dailyState = merge.state
            Storage.saveDailyAnimeState(this, dailyState)
            if (activeTab == HomeTab.DailyAnime && ::dailyView.isInitialized && dailyView.visibility == View.VISIBLE) {
                renderDailyAnimeView()
            }
        }
        return merge
    }

    private fun syncDailyAnimeFromCloudAsync(autoRollIfEmpty: Boolean) {
        val activeSession = session ?: return
        if (dailySyncInFlight) return
        dailySyncInFlight = true
        if (autoRollIfEmpty) {
            dailyWaitingInitialSync = true
        }
        bgPool.execute {
            val res = FirebaseClient.fetchCloudDailyAnime(activeSession)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                dailySyncInFlight = false
                dailyWaitingInitialSync = false
                when (res) {
                    is ApiResult.Ok -> {
                        val (freshSess, remote) = res.value
                        session = freshSess
                        FirebaseClient.saveSession(this, freshSess)
                        val dm = applyMergedDailyStateFromCloud(remote)
                        if (dm.cloudNeedsPush || (dailyDirty && dailyState.hasData())) {
                            dailyDirty = true
                            Storage.saveDailyAnimeDirty(this, true)
                            pushDailyAnimeAsync()
                        } else if (autoRollIfEmpty && dailyState.anime == null && !dailyLoading && dailyError == null) {
                            rollDailyAnime(isReroll = false)
                        } else if (autoRollIfEmpty && activeTab == HomeTab.DailyAnime) {
                            renderDailyAnimeView()
                        }
                    }
                    is ApiResult.Err -> {
                        Log.w("DailyAnime", "tab sync fetch err='${res.message}'")
                        if (autoRollIfEmpty && dailyState.anime == null && !dailyLoading && dailyError == null) {
                            rollDailyAnime(isReroll = false)
                        } else if (autoRollIfEmpty && activeTab == HomeTab.DailyAnime) {
                            renderDailyAnimeView()
                        }
                    }
                }
            }
        }
    }

    private fun pushDailyAnimeAsync() {
        val activeSession = session ?: return
        val localNorm = dailyState
        if (!localNorm.hasData() || !Storage.isValidYmd(localNorm.date)) return
        val sentUpdatedAt = normalizeTimestampSecs(localNorm.updatedAt)
        bgPool.execute {
            val fetchRes = FirebaseClient.fetchCloudDailyAnime(activeSession)
            if (fetchRes !is ApiResult.Ok) {
                if (fetchRes is ApiResult.Err) {
                    Log.w("DailyAnime", "push preflight fetch err='${fetchRes.message}'")
                }
                return@execute
            }
            val (s1, remote) = fetchRes.value
            val merged = Storage.mergeDailyAnimeStates(localNorm, remote)
            if (!merged.state.hasData()) {
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    session = s1
                    FirebaseClient.saveSession(this, s1)
                    if (normalizeTimestampSecs(dailyState.updatedAt) <= sentUpdatedAt) {
                        dailyDirty = false
                        Storage.saveDailyAnimeDirty(this, false)
                    }
                }
                return@execute
            }
            when (val pushRes = FirebaseClient.pushCloudDailyAnime(s1, merged.state)) {
                is ApiResult.Ok -> {
                    val freshSess = pushRes.value
                    mainHandler.post {
                        if (isFinishing || isDestroyed) return@post
                        session = freshSess
                        FirebaseClient.saveSession(this, freshSess)
                        applyMergedDailyStateFromCloud(merged.state)
                        if (normalizeTimestampSecs(dailyState.updatedAt) <= sentUpdatedAt) {
                            dailyDirty = false
                            Storage.saveDailyAnimeDirty(this, false)
                        }
                    }
                }
                is ApiResult.Err -> {
                    // Never deduct a reroll or revert the UI on push failure; keep dirty for retry.
                    Log.w("DailyAnime", "push err='${pushRes.message}'")
                }
            }
        }
    }

    private fun startDailyCountdownTicker() {
        stopDailyCountdownTicker()
        val r = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed || activeTab != HomeTab.DailyAnime) {
                    dailyCountdownRunnable = null
                    return
                }
                normalizeLocalDailyForToday()
                renderDailyAnimeView()
                mainHandler.postDelayed(this, 15_000L)
            }
        }
        dailyCountdownRunnable = r
        mainHandler.postDelayed(r, 15_000L)
    }

    private fun rollDailyAnime(isReroll: Boolean) {
        val today = Storage.localDateString()
        var effectiveReroll = isReroll
        if (normalizeLocalDailyForToday()) {
            effectiveReroll = false
        }
        if (dailyLoading) return
        if (effectiveReroll && dailyState.remainingRerolls(isSubscribed()) <= 0) return

        val watchedSnapshot = ArrayList(watched)
        val currentSnapshot = if (effectiveReroll) dailyState.anime else null
        val reqId = ++dailyReqId
        dailyLoading = true
        dailyError = null
        renderDailyAnimeView()

        bgPool.execute {
            val res = AnimeApi.fetchRandomDailyAnime(watchedSnapshot, currentSnapshot)
            mainHandler.post {
                if (isFinishing || isDestroyed || reqId != dailyReqId) return@post
                dailyLoading = false
                when (res) {
                    is ApiResult.Ok -> {
                        val nowDate = Storage.localDateString()
                        if (nowDate == today) {
                            val nextUsed = if (effectiveReroll) dailyState.rerollsUsed + 1 else dailyState.rerollsUsed
                            dailyState = DailyAnimeState(
                                date = today,
                                anime = res.value,
                                rerollsUsed = nextUsed,
                                updatedAt = nowUnix()
                            )
                            Storage.saveDailyAnimeState(this, dailyState)
                            dailyDirty = true
                            Storage.saveDailyAnimeDirty(this, true)
                            dailyError = null
                            if (session != null) {
                                pushDailyAnimeAsync()
                            }
                        }
                    }
                    is ApiResult.Err -> {
                        dailyError = res.message
                    }
                }
                if (activeTab == HomeTab.DailyAnime) {
                    renderDailyAnimeView()
                }
            }
        }
    }

    private fun updateWatchedStatusQuick(release: AnimeRelease, statusKey: String) {
        val idx = findWatchedIndex(release)
        val nowTs = nowUnix()
        val updatedEntry = if (idx >= 0) {
            watched[idx].copy(status = statusKey, hasNewEpisode = false, updatedAt = nowTs).also {
                watched[idx] = it
            }
        } else {
            release.toWatchedEntry(statusKey).copy(updatedAt = nowTs).also {
                watched.add(it)
            }
        }
        persistAndSync()
        refreshWatchedUi()
        val shId = updatedEntry.shikimoriId ?: release.effectiveShikimoriId() ?: 0L
        if (shId > 0L) {
            syncShikimoriRateAsync(shId, statusKey, updatedEntry.currentEpisode, updatedEntry.rating)
        }
    }

    private fun renderDailyAnimeView() {
        if (!::dailyView.isInitialized) return
        normalizeLocalDailyForToday()
        val savedScrollY = if (dailyView.childCount > 0) dailyView.scrollY else 0

        dailyView.isFillViewport = true
        (dailyHeaderHost.parent as? ViewGroup)?.removeView(dailyHeaderHost)
        dailyView.removeAllViews()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(0, dp(4), 0, dp(24))
        }
        container.addView(
            dailyHeaderHost,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        attachHomeScrollHeaderTo(dailyHeaderHost)
        syncHomeSearchFocusPolicy()

        val (remH, remM) = Storage.dailyCountdownHoursMinutes()
        val sub = isSubscribed()
        val maxRerolls = DailyAnimeState.maxRerolls(sub)
        val remRerolls = dailyState.remainingRerolls(sub)
        val pal = currentAccentPalette()

        // Title + countdown + quota pills
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        header.addView(TextView(this).apply {
            text = I18n.tr("✨ Аниме дня", "✨ Daily Anime")
            textSize = 16.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F0F6FF"))
        })
        val pillsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        pillsRow.addView(TextView(this).apply {
            text = I18n.tr(
                "⏱ Обновление через $remH ч $remM мин",
                "⏱ Resets in $remH h $remM min"
            )
            textSize = 11.5f
            setTextColor(Color.parseColor("#9BF2FF"))
            background = roundedBg(Color.parseColor("#122230"), 999, Color.parseColor("#00B4D8"))
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }, marginEndParams(dp(6)))
        pillsRow.addView(TextView(this).apply {
            text = if (sub) {
                I18n.tr("Premium: 10 рероллов", "Premium: 10 rerolls")
            } else {
                I18n.tr("1 реролл/день", "1 reroll/day")
            }
            textSize = 11.5f
            setTextColor(if (sub) Color.parseColor("#F5CDFF") else Color.parseColor("#AFBCD4"))
            background = roundedBg(
                Color.parseColor(if (sub) "#2A163E" else "#181E2E"),
                999,
                Color.parseColor(if (sub) "#D500F9" else "#384460")
            )
            setPadding(dp(10), dp(4), dp(10), dp(4))
        })
        header.addView(pillsRow)
        container.addView(header)

        val release = dailyState.anime
        if ((dailyLoading || dailyWaitingInitialSync) && release == null) {
            val loadingCard = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), dp(22), dp(18), dp(22))
                background = roundedBg(Color.parseColor("#141926"), 12, Color.parseColor("#2A3650"))
            }
            loadingCard.addView(ProgressBar(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(12) }
            })
            loadingCard.addView(TextView(this).apply {
                text = I18n.tr("Подбираем случайное аниме...", "Picking a random anime...")
                textSize = 13.5f
                setTextColor(Color.parseColor("#B9C8E0"))
            })
            container.addView(loadingCard)
            dailyView.addView(container)
            return
        }

        if (release == null) {
            val emptyCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(18), dp(22), dp(18), dp(22))
                background = roundedBg(Color.parseColor("#141926"), 12, Color.parseColor("#2A3650"))
            }
            emptyCard.addView(TextView(this).apply {
                text = I18n.tr(
                    "Готовы узнать, что посмотреть сегодня?",
                    "Ready to discover today's random anime?"
                )
                textSize = 14.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#E8F0FF"))
                gravity = Gravity.CENTER
            })
            emptyCard.addView(TextView(this).apply {
                text = I18n.tr(
                    "Случайный выбор без фильтров с исключением тайтлов из «Смотрю» и «Просмотрено».",
                    "Pure random pick excluding titles already in Watching or Completed."
                )
                textSize = 12f
                setTextColor(Color.parseColor("#96A5C0"))
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            })
            val err = dailyError
            if (!err.isNullOrBlank()) {
                emptyCard.addView(TextView(this).apply {
                    text = I18n.t(err)
                    textSize = 12f
                    setTextColor(Color.parseColor("#F47676"))
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8) }
                })
            }
            emptyCard.addView(TextView(this).apply {
                text = I18n.tr("✨ Получить аниме дня", "✨ Get Daily Anime")
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(pal.textAccent)
                background = roundedBg(Color.parseColor("#143040"), 8, pal.primary)
                setPadding(dp(18), dp(10), dp(18), dp(10))
                setOnClickListener { rollDailyAnime(isReroll = false) }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12) }
            })
            container.addView(emptyCard)
            dailyView.addView(container)
            return
        }

        // Main anime card
        val existingIdx = findWatchedIndex(release)
        val existingStatus = if (existingIdx >= 0) normalizeStatus(watched[existingIdx].status) else null

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedBg(Color.parseColor("#141926"), 12, Color.parseColor("#00AFD2"))
        }

        val clickableContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    roundedBg(Color.parseColor("#1A00E5FF"), 8, Color.parseColor("#4600E5FF"))
                )
                addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            }
            setOnClickListener { openDetail(release) }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val posterIv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = roundedBg(Color.parseColor("#1E2638"), 8)
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(dp(106), dp(152)).apply {
                marginEnd = dp(12)
            }
        }
        ImageLoader.loadInto(
            this,
            release.posterUrl ?: release.thumbUrl,
            posterIv,
            400,
            shikimoriId = release.effectiveShikimoriId(),
            isThumb = false,
            fallbackUrl = release.thumbUrl,
            title = release.displayTitle(),
            englishTitle = release.englishTitle,
            year = release.year
        )
        topRow.addView(posterIv)

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        infoCol.addView(TextView(this).apply {
            text = release.displayTitle()
            textSize = 16.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F4F8FF"))
        })
        val enTitle = release.englishTitle?.trim()
        if (!enTitle.isNullOrEmpty() && !enTitle.equals(release.displayTitle(), ignoreCase = true)) {
            infoCol.addView(TextView(this).apply {
                text = enTitle
                textSize = 12f
                setTextColor(Color.parseColor("#94A4C0"))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) }
            })
        }

        val badgesParts = ArrayList<String>()
        release.year?.let { badgesParts.add(it.toString()) }
        release.releaseType?.takeIf { it.isNotBlank() }?.let { badgesParts.add(it) }
        release.episodesTotal?.takeIf { it > 0 }?.let {
            badgesParts.add(if (I18n.isEn()) "$it ep." else "$it сер.")
        }
        release.score?.takeIf { it > 0f }?.let {
            badgesParts.add(String.format(Locale.US, "★ %.1f", it))
        }
        if (badgesParts.isNotEmpty()) {
            infoCol.addView(TextView(this).apply {
                text = badgesParts.joinToString(" • ")
                textSize = 12f
                setTextColor(Color.parseColor("#FFD666"))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            })
        }
        if (release.genres.isNotEmpty()) {
            infoCol.addView(TextView(this).apply {
                text = release.genres.take(6).joinToString(" • ")
                textSize = 11.5f
                setTextColor(Color.parseColor("#98C8E4"))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(5) }
            })
        }
        topRow.addView(infoCol)
        clickableContent.addView(topRow)

        val cleanDesc = AnimeApi.sanitizeDescription(release.description)
        if (!cleanDesc.isNullOrEmpty()) {
            val shortDesc = if (cleanDesc.length > 340) cleanDesc.substring(0, 340) + "…" else cleanDesc
            clickableContent.addView(TextView(this).apply {
                text = shortDesc
                textSize = 12.5f
                setTextColor(Color.parseColor("#BAC6DC"))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            })
        }
        card.addView(clickableContent)

        val err = dailyError
        if (!err.isNullOrBlank()) {
            card.addView(TextView(this).apply {
                text = I18n.t(err)
                textSize = 11.5f
                setTextColor(Color.parseColor("#F47676"))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            })
        }

        // Actions row (scrollable horizontally so narrow screens never clip)
        val actionsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val canReroll = remRerolls > 0 && !dailyLoading
        actionsRow.addView(TextView(this).apply {
            text = when {
                dailyLoading -> I18n.tr("🎲 Подбираем...", "🎲 Rolling...")
                I18n.isEn() -> "🎲 Reroll ($remRerolls/$maxRerolls)"
                else -> "🎲 Реролл ($remRerolls/$maxRerolls)"
            }
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(if (canReroll) "#F5CDFF" else "#788296"))
            background = roundedBg(
                Color.parseColor("#2A163E"),
                7,
                Color.parseColor(if (canReroll) "#D500F9" else "#384256")
            )
            alpha = if (canReroll) 1f else 0.65f
            isEnabled = canReroll
            setPadding(dp(11), dp(7), dp(11), dp(7))
            setOnClickListener { if (canReroll) rollDailyAnime(isReroll = true) }
        }, marginEndParams(dp(6)))

        val isWatching = existingStatus == STATUS_WATCHING
        actionsRow.addView(TextView(this).apply {
            text = if (isWatching) I18n.tr("✓ Смотрю", "✓ Watching") else I18n.tr("Смотрю", "Watching")
            textSize = 12.5f
            setTextColor(Color.WHITE)
            background = roundedBg(
                Color.parseColor(if (isWatching) "#0E7490" else "#182030"),
                7,
                Color.parseColor(if (isWatching) "#00E5FF" else "#34425E")
            )
            setPadding(dp(11), dp(7), dp(11), dp(7))
            setOnClickListener { updateWatchedStatusQuick(release, STATUS_WATCHING) }
        }, marginEndParams(dp(6)))

        val isPlanned = existingStatus == STATUS_PLANNED
        actionsRow.addView(TextView(this).apply {
            text = if (isPlanned) I18n.tr("✓ В планах", "✓ Planned") else I18n.tr("В планы", "Plan to watch")
            textSize = 12.5f
            setTextColor(Color.WHITE)
            background = roundedBg(
                Color.parseColor(if (isPlanned) "#6D28D9" else "#182030"),
                7,
                Color.parseColor(if (isPlanned) "#C084FC" else "#34425E")
            )
            setPadding(dp(11), dp(7), dp(11), dp(7))
            setOnClickListener { updateWatchedStatusQuick(release, STATUS_PLANNED) }
        })

        actionsScroll.addView(actionsRow)
        card.addView(actionsScroll)

        if (remRerolls == 0) {
            card.addView(TextView(this).apply {
                text = I18n.tr(
                    "Рероллы на сегодня закончились — новый откроется через $remH ч $remM мин.",
                    "No rerolls left today — next reroll unlocks in $remH h $remM min."
                )
                textSize = 11.5f
                setTextColor(Color.parseColor("#8E9BB4"))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(7) }
            })
        }

        container.addView(card)
        dailyView.addView(container)
        if (savedScrollY > 0) {
            dailyView.post { dailyView.scrollTo(0, savedScrollY) }
        }
    }

    private fun renderCalendarView() {
        calendarView.isFillViewport = true
        (calendarHeaderHost.parent as? ViewGroup)?.removeView(calendarHeaderHost)
        calendarView.removeAllViews()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(0, dp(4), 0, dp(20))
        }
        container.addView(
            calendarHeaderHost,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        attachHomeScrollHeaderTo(calendarHeaderHost)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        header.addView(TextView(this).apply {
            text = I18n.tr("📅 Расписание онгоингов", "📅 Ongoing Schedule")
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F0F6FF"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val refreshBtn = makeChipButton(if (calendarLoading) I18n.tr("↻ Загрузка...", "↻ Loading...") else I18n.tr("↻ Обновить", "↻ Refresh"), "#142230", "#00E5FF") {
            if (!calendarLoading) fetchCalendarAsync(force = true)
        }
        header.addView(refreshBtn)
        container.addView(header)

        if (calendarLoading && calendarItems.isEmpty()) {
            container.addView(TextView(this).apply {
                text = I18n.tr("Загрузка расписания со Shikimori...", "Loading schedule from Shikimori...")
                textSize = 13.5f
                setTextColor(Color.parseColor("#A5B4CD"))
                setPadding(0, dp(16), 0, 0)
            })
            calendarView.addView(container)
            return
        }
        if (calendarError != null && calendarItems.isEmpty()) {
            container.addView(TextView(this).apply {
                text = if (I18n.isEn()) "Failed to load calendar: $calendarError" else "Ошибка загрузки календаря: $calendarError"
                textSize = 13.5f
                setTextColor(Color.parseColor("#F07373"))
                setPadding(0, dp(16), 0, 0)
            })
            calendarView.addView(container)
            return
        }

        val watchingShIds = watched.filter { normalizeStatus(it.status) == STATUS_WATCHING }
            .mapNotNull { it.shikimoriId?.takeIf { id -> id > 0L } }.toHashSet()
        val watchingTitles = watched.filter { normalizeStatus(it.status) == STATUS_WATCHING }
            .map { Storage.normalizeTitleKey(it.title) }.toHashSet()

        val todayWd = AnimeApi.todayWeekdayIndex()
        val shortDays = if (I18n.isEn()) {
            listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        } else {
            listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс")
        }

        // Day-of-week tabs with release counts
        val dayTabsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val dayTabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for ((wdIdx, shortName) in shortDays.withIndex()) {
            val active = selectedCalendarDay == wdIdx
            val isToday = wdIdx == todayWd
            val bg = when {
                active -> Color.parseColor("#0E7490")
                isToday -> Color.parseColor("#132638")
                else -> Color.parseColor("#141A2B")
            }
            val stroke = when {
                active -> Color.parseColor("#22D3EE")
                isToday -> Color.parseColor("#00E5FF")
                else -> Color.parseColor("#263252")
            }
            val fg = if (active) Color.WHITE else if (isToday) Color.parseColor("#7DD3FC") else Color.parseColor("#B8C7E0")
            val tabBtn = TextView(this).apply {
                text = shortName
                textSize = 12.5f
                setTypeface(null, if (active || isToday) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(fg)
                background = roundedBg(bg, 999, stroke)
                setPadding(dp(12), dp(7), dp(12), dp(7))
                setOnClickListener {
                    selectedCalendarDay = wdIdx
                    renderCalendarView()
                }
            }
            dayTabsRow.addView(tabBtn, marginEndParams(dp(6)))
        }
        dayTabsScroll.addView(dayTabsRow)
        container.addView(dayTabsScroll)

        val dayItems = calendarItems.filter { it.weekday == selectedCalendarDay }
        if (dayItems.isEmpty()) {
            container.addView(TextView(this).apply {
                text = I18n.tr("На этот день релизов не найдено.", "No releases scheduled for this day.")
                textSize = 13.5f
                setTextColor(Color.parseColor("#9AA5B8"))
                setPadding(0, dp(16), 0, 0)
            })
            calendarView.addView(container)
            return
        }

        val ordered = dayItems.map { item ->
            val isWatching = (item.release.effectiveShikimoriId()?.let { watchingShIds.contains(it) } == true) ||
                watchingTitles.contains(Storage.normalizeTitleKey(item.release.mainTitle.ifBlank { item.release.displayTitle() }))
            isWatching to item
        }.sortedByDescending { it.first }

        val cols = if (isWideScreen()) gridColumnCount() else 2
        val gap = dp(10)
        val availW = (resources.displayMetrics.widthPixels - dp(28) - gap * (cols - 1)).coerceAtLeast(dp(120))
        val cardW = availW / cols
        val posterH = (cardW * 1.42f).toInt().coerceAtLeast(dp(140))

        for (rowChunk in ordered.chunked(cols)) {
            val gridRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }
            for (cIdx in 0 until cols) {
                if (cIdx < rowChunk.size) {
                    val (isWatching, item) = rowChunk[cIdx]
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        background = roundedBg(
                            Color.parseColor(if (isWatching) "#161E33" else "#121829"),
                            12,
                            Color.parseColor(if (isWatching) "#22D3EE" else "#232E4A")
                        )
                        setPadding(dp(6), dp(6), dp(6), dp(8))
                        setOnClickListener { openDetail(item.release) }
                    }
                    val posterFrame = FrameLayout(this).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            posterH
                        )
                    }
                    val posterIv = ImageView(this).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        background = roundedBg(Color.parseColor("#0B0F19"), 8)
                        outlineProvider = object : ViewOutlineProvider() {
                            override fun getOutline(view: View, outline: android.graphics.Outline) {
                                outline.setRoundRect(0, 0, view.width, view.height, dp(8).toFloat())
                            }
                        }
                        clipToOutline = true
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    }
                    ImageLoader.loadInto(
                        this,
                        item.release.posterUrl ?: item.release.thumbUrl,
                        posterIv,
                        360,
                        shikimoriId = item.release.effectiveShikimoriId(),
                        isThumb = false,
                        fallbackUrl = item.release.thumbUrl,
                        title = item.release.displayTitle(),
                        englishTitle = item.release.englishTitle,
                        year = item.release.year,
                        executor = ImageLoader.calendarPool
                    )
                    posterFrame.addView(posterIv)
                    if (isWatching) {
                        posterFrame.addView(TextView(this).apply {
                            text = I18n.tr("★ Смотрю", "★ Watching")
                            textSize = 10f
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(Color.WHITE)
                            background = roundedBg(Color.parseColor("#CC0E7490"), 6)
                            setPadding(dp(6), dp(2), dp(6), dp(2))
                            layoutParams = FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                Gravity.TOP or Gravity.START
                            ).apply { setMargins(dp(5), dp(5), 0, 0) }
                        })
                    }
                    card.addView(posterFrame)

                    val totEp = item.release.episodesTotal ?: 0
                    val epStatus = if (totEp > 0) {
                        I18n.tr("Ждём ${item.nextEpisode}-й из $totEp", "Waiting ep ${item.nextEpisode} of $totEp")
                    } else {
                        I18n.tr("${item.nextEpisode} эпизод • ${item.timeHhMm}", "Ep ${item.nextEpisode} • ${item.timeHhMm}")
                    }
                    card.addView(TextView(this).apply {
                        text = epStatus
                        textSize = 11f
                        setTextColor(Color.parseColor(if (isWatching) "#7DD3FC" else "#93A3BF"))
                        isSingleLine = true
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(dp(2), dp(6), dp(2), dp(2))
                    })
                    card.addView(TextView(this).apply {
                        text = item.release.localizedTitle()
                        textSize = 12.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor("#ECF2FC"))
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(dp(2), 0, dp(2), 0)
                    })
                    gridRow.addView(card, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (cIdx < cols - 1) marginEnd = gap
                    })
                } else {
                    gridRow.addView(View(this), LinearLayout.LayoutParams(0, 0, 1f).apply {
                        if (cIdx < cols - 1) marginEnd = gap
                    })
                }
            }
            container.addView(gridRow)
        }
        calendarView.addView(container)
    }

    private fun renderStatsView() {
        (statsHeaderHost.parent as? ViewGroup)?.removeView(statsHeaderHost)
        statsView.removeAllViews()
        val allCount = groupedEntriesForTab(HomeTab.All).size
        val watching = groupedEntriesForTab(HomeTab.Watching).size
        val planned = groupedEntriesForTab(HomeTab.Planned).size
        val completed = groupedEntriesForTab(HomeTab.Watched).size
        val dropped = groupedEntriesForTab(HomeTab.Dropped).size
        var totalEpisodes = 0L
        val genreCounts = HashMap<String, Int>()

        for (entry in watched) {
            when (normalizeStatus(entry.status)) {
                STATUS_WATCHING -> {
                    totalEpisodes += entry.currentEpisode
                    for (g in entry.genres) {
                        val t = g.trim()
                        if (t.isNotEmpty()) genreCounts[t] = (genreCounts[t] ?: 0) + 1
                    }
                }
                STATUS_PLANNED, STATUS_DROPPED -> {}
                else -> {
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
        container.addView(
            statsHeaderHost,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        attachHomeScrollHeaderTo(statsHeaderHost)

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
                I18n.t("✦ Всего тайтлов"),
                allCount.toString(),
                "#00E5FF",
                if (I18n.isEn()) "Completed: $completed  •  Watching: $watching\nPlanned: $planned  •  Dropped: $dropped" else "Просмотрено: $completed  •  Смотрю: $watching\nВ планах: $planned  •  Брошено: $dropped"
            )
        )
        container.addView(
            makeStatCard(
                "#D500F9",
                I18n.tr("▶ Просмотрено серий и затрачено времени", "▶ Episodes watched & time"),
                if (I18n.isEn()) "$totalEpisodes eps" else "$totalEpisodes сер.",
                "#EA80FC",
                String.format(Locale.US, if (I18n.isEn()) "Approx. ~24 min/ep: %.1f h (%.1f d)" else "Примерно ~24 мин/серия: %.1f ч. (%.1f дн.)", totalHours, totalDays)
            )
        )

        val genresCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(Color.parseColor("#161B2A"), 12, Color.parseColor("#FF007F"))
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        genresCard.addView(TextView(this).apply {
            text = I18n.t("★ Топ-3 любимых жанра (Смотрю и Просмотрено)")
            textSize = 14.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F0F6FF"))
            setPadding(0, 0, 0, dp(10))
        })

        if (topGenres.isEmpty()) {
            genresCard.addView(TextView(this).apply {
                text = I18n.t("Недостаточно данных о жанрах. Откройте карточки тайтлов или нажмите «↻ Обновить данные».")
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
                    text = "${i + 1}. ${I18n.translateGenre(entry.key)}"
                    textSize = 13.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#E6EEFA"))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                headerRow.addView(TextView(this).apply {
                    text = I18n.t("${entry.value} тайтл.")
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

    private fun persistAndSync(immediate: Boolean = false) {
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
        mainHandler.postDelayed(r, if (immediate) 0L else 4000L)
    }

    private fun syncShikimoriRateAsync(
        shikimoriAnimeId: Long,
        status: String,
        episodes: Int,
        score: Int = 0
    ) {
        if (shikimoriAnimeId <= 0L) return
        val tokens = Storage.loadShikimoriOAuth(this)
        if (!tokens.isConnected()) return
        bgPool.execute {
            try {
                val updated = AnimeApi.syncShikimoriUserRate(
                    tokens = tokens,
                    shikimoriAnimeId = shikimoriAnimeId,
                    status = status,
                    episodes = episodes,
                    score = score
                )
                if (updated.accessToken != tokens.accessToken || updated.expiresAtUnix != tokens.expiresAtUnix) {
                    Storage.saveShikimoriOAuth(this, updated)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun flushCloudProgressIfDirty() {
        if (!isDirty || session == null) return
        dirtyPushRunnable?.let { mainHandler.removeCallbacks(it) }
        dirtyPushRunnable = null
        if (cloudBusy) {
            pendingCloudFlushAfterBusy = true
            return
        }
        pushCloudSnapshotAsync()
    }

    private fun pushCloudSnapshotAsync() {
        val hasCwUpdate = pendingCurrentWatchingUpdate !is FirebaseClient.CurrentWatchingUpdate.Keep
        if (!isDirty && !hasCwUpdate && !dailyDirty) return
        val activeSession = session ?: return
        val snapshot = watched.toList()
        val localTs = localUpdatedAt
        val dirtyNow = isDirty
        val profSnap = userProfile
        val cwUpdate = pendingCurrentWatchingUpdate
        pendingCurrentWatchingUpdate = FirebaseClient.CurrentWatchingUpdate.Keep
        val pushTsFloor = maxOf(localUpdatedAt, nowUnix())
        normalizeLocalDailyForToday()
        val dailySnap = dailyState
        val dailyDirtyNow = dailyDirty
        val sentDailyTs = normalizeTimestampSecs(dailySnap.updatedAt)
        pendingCloudFlushAfterBusy = false
        cloudBusy = true
        lastCloudProgressWriteMs = System.currentTimeMillis()
        cloudStatusText.visibility = View.VISIBLE
        cloudStatusText.setTextColor(Color.parseColor("#94A3B8"))
        cloudStatusText.text = I18n.t("Сохранение в облако...")

        val includeIsPrem = profileLoadedFromCloud
        bgPool.execute {
            when (val fetchRes = FirebaseClient.fetchCloudWatched(activeSession)) {
                is ApiResult.Ok -> {
                    val (freshSess, snap) = fetchRes.value
                    val cloudItems = snap.entries ?: emptyList()
                    val merge = Storage.mergeWatchedForSync(
                        op = "push",
                        localEntries = snapshot,
                        localUpdatedAt = localTs,
                        localIsDirty = dirtyNow,
                        cloudEntries = cloudItems,
                        cloudUpdatedAt = snap.updatedAt
                    )
                    for (line in merge.logs) {
                        Log.i("LainySync", line)
                    }
                    val dailyMerge = Storage.mergeDailyAnimeStates(dailySnap, snap.dailyAnime)
                    val dailyNeedsPush = dailyMerge.cloudNeedsPush || (dailyDirtyNow && dailyMerge.state.hasData())
                    val pushTs = maxOf(merge.mergedUpdatedAt, pushTsFloor)
                    val finalRes = FirebaseClient.pushCloudWatchedAndStatus(
                        session = freshSess,
                        profile = profSnap,
                        entries = merge.entries,
                        updatedAt = pushTs,
                        currentWatching = cwUpdate,
                        includeIsPremium = includeIsPrem,
                        dailyAnime = if (dailyNeedsPush) dailyMerge.state else null
                    )
                    mainHandler.post {
                        cloudBusy = false
                        when (finalRes) {
                            is ApiResult.Ok -> {
                                val (newSess, pushedAt) = finalRes.value
                                session = newSess
                                FirebaseClient.saveSession(this, newSess)
                                lastCloudProgressWriteMs = System.currentTimeMillis()
                                applyMergedDailyStateFromCloud(dailyMerge.state)
                                if (dailyNeedsPush && normalizeTimestampSecs(dailyState.updatedAt) <= sentDailyTs) {
                                    dailyDirty = false
                                    Storage.saveDailyAnimeDirty(this, false)
                                }
                                if (localUpdatedAt <= localTs) {
                                    if (merge.localChanged) {
                                        watched = merge.entries
                                        Storage.saveWatched(this, watched)
                                        Storage.syncLocalPlaybackTimecodesFromEntries(this, watched)
                                        Storage.syncLocalPlayerSourcesFromEntries(this, watched)
                                        refreshWatchedUi()
                                        reconcileOpenDetailAfterCloudSync()
                                    }
                                    localUpdatedAt = maxOf(localUpdatedAt, pushedAt)
                                    isDirty = false
                                } else if (merge.localChanged) {
                                    val rec = Storage.mergeWatchedForSync(
                                        op = "push_reconcile",
                                        localEntries = watched,
                                        localUpdatedAt = localUpdatedAt,
                                        localIsDirty = true,
                                        cloudEntries = merge.entries,
                                        cloudUpdatedAt = pushedAt
                                    )
                                    for (line in rec.logs) {
                                        Log.i("LainySync", line)
                                    }
                                    if (rec.localChanged) {
                                        watched = rec.entries
                                        Storage.saveWatched(this, watched)
                                        Storage.syncLocalPlaybackTimecodesFromEntries(this, watched)
                                        Storage.syncLocalPlayerSourcesFromEntries(this, watched)
                                        refreshWatchedUi()
                                        reconcileOpenDetailAfterCloudSync()
                                    }
                                }
                                Storage.saveSyncMeta(this, localUpdatedAt, nowUnix())
                                cloudStatusText.setTextColor(Color.parseColor("#4ADE80"))
                                cloudStatusText.text = "● " + I18n.t("Автосинхронизация • ${currentHhMm()}")
                                if (pendingCloudFlushAfterBusy && isDirty) {
                                    pendingCloudFlushAfterBusy = false
                                    flushCloudProgressIfDirty()
                                }
                            }
                            is ApiResult.Err -> {
                                cloudStatusText.setTextColor(Color.parseColor("#F87171"))
                                cloudStatusText.text = I18n.t("Офлайн (${finalRes.message})")
                            }
                        }
                    }
                }
                is ApiResult.Err -> {
                    Log.w("LainySync", "[LainySync] push_preflight_fetch_err err='${fetchRes.message}'")
                    mainHandler.post {
                        cloudBusy = false
                        cloudStatusText.setTextColor(Color.parseColor("#F87171"))
                        cloudStatusText.text = I18n.t("Офлайн (${fetchRes.message})")
                    }
                }
            }
        }
    }

    private fun reconcileOpenDetailAfterCloudSync() {
        val release = currentDetail ?: return
        if (!::detailView.isInitialized || detailView.visibility != View.VISIBLE) return
        if (playerSessionHadChange || isPlayerPlaying) return
        val existingIdx = findWatchedIndex(release)
        if (existingIdx < 0) return
        val existing = watched[existingIdx]
        var resumeEp = existing.currentEpisode
        var pos = existing.effectivePositionSec()
        var dur = existing.durationSec
        val localTc = Storage.loadBestLocalPlaybackTimecode(
            this,
            existing.id.takeIf { it > 0L } ?: release.id,
            if (existing.id > 0L) existing.source else release.source,
            existing.shikimoriId ?: release.effectiveShikimoriId(),
            existing.title
        )
        if (localTc != null && localTc.episode > 0) {
            val entryTs = existing.effectiveUpdatedAt()
            val localTs = normalizeTimestampSecs(localTc.updatedAt)
            val zeroBlocked = pos > 0 && localTc.sec <= 0
            val useLocal = !zeroBlocked && (
                resumeEp <= 0 ||
                    localTs > entryTs ||
                    (localTs == entryTs && localTc.episode == resumeEp && localTc.sec > pos) ||
                    (pos <= 0 && localTc.sec > 0 &&
                        !Storage.isLegitimateZeroOverride(resumeEp, existing.status, existing.watchedEpisodes, localTc.episode))
                )
            if (useLocal) {
                resumeEp = localTc.episode
                pos = localTc.sec
                if (localTc.durationSec > 0) dur = localTc.durationSec
            }
        }
        val resumeChanged = (resumeEp > 0 && resumeEp != (pendingResumeEpisode ?: 0)) ||
            (resumeEp > 0 && kotlin.math.abs(pos - pendingResumeSec) >= 3)
        if (resumeEp > 0) {
            pendingResumeEpisode = resumeEp
            pendingResumeSec = pos
            lastPlayerEp = resumeEp
            lastPlayerPosSec = pos
            lastPlayerDurSec = dur
        }
        val prevSrc = restoredPlayerSource
        val prevDub = restoredPreferredDub
        val prevTrId = restoredTranslationId
        if (!playerSourceUserSetInSession) {
            restorePlayerSourceForRelease(release)
        }
        val sourceChanged = prevSrc != restoredPlayerSource ||
            prevDub != restoredPreferredDub ||
            prevTrId != restoredTranslationId
        if (resumeChanged || sourceChanged) {
            Log.i(
                "LainySync",
                "[LainySync] reconcile_open_detail ep=${pendingResumeEpisode ?: 0} sec=$pendingResumeSec src=$restoredPlayerSource dub=$restoredPreferredDub trId=$restoredTranslationId"
            )
            pushSourcesToWebView()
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
        val detailOpen = ::detailView.isInitialized && detailView.visibility == View.VISIBLE
        if (silent && detailOpen && isDirty &&
            (System.currentTimeMillis() - lastCloudProgressWriteMs) < CLOUD_PLAYBACK_SYNC_INTERVAL_MS
        ) {
            return
        }
        lastAutoSyncCheckMs = System.currentTimeMillis()
        cloudBusy = true
        cloudStatusText.visibility = View.VISIBLE
        cloudStatusText.setTextColor(Color.parseColor("#A0B9E6"))
        cloudStatusText.text = I18n.tr("Автосинхронизация...", "Auto-syncing...")

        val localSnapshot = watched.toList()
        val profSnap = userProfile
        val cwUpdate = pendingCurrentWatchingUpdate
        pendingCurrentWatchingUpdate = FirebaseClient.CurrentWatchingUpdate.Keep
        val localTs = localUpdatedAt
        val dirtyNow = isDirty
        val includeIsPrem = profileLoadedFromCloud
        normalizeLocalDailyForToday()
        val dailySnap = dailyState
        val dailyDirtyNow = dailyDirty
        val sentDailyTs = normalizeTimestampSecs(dailySnap.updatedAt)

        bgPool.execute {
            when (val fetchRes = FirebaseClient.fetchCloudWatched(activeSession)) {
                is ApiResult.Ok -> {
                    val (freshSess, snap) = fetchRes.value
                    val cloudItems = snap.entries ?: emptyList()
                    val merge = Storage.mergeWatchedForSync(
                        op = "auto_sync",
                        localEntries = localSnapshot,
                        localUpdatedAt = localTs,
                        localIsDirty = dirtyNow,
                        cloudEntries = cloudItems,
                        cloudUpdatedAt = snap.updatedAt
                    )
                    for (line in merge.logs) {
                        Log.i("LainySync", line)
                    }
                    val dailyMerge = Storage.mergeDailyAnimeStates(dailySnap, snap.dailyAnime)
                    val dailyNeedsPush = dailyMerge.cloudNeedsPush || (dailyDirtyNow && dailyMerge.state.hasData())
                    val hasCwUpdate = cwUpdate !is FirebaseClient.CurrentWatchingUpdate.Keep
                    if (merge.cloudNeedsPush || hasCwUpdate || dailyNeedsPush) {
                        val pushTs = maxOf(merge.mergedUpdatedAt, nowUnix())
                        val pushRes = FirebaseClient.pushCloudWatchedAndStatus(
                            session = freshSess,
                            profile = profSnap,
                            entries = merge.entries,
                            updatedAt = pushTs,
                            currentWatching = cwUpdate,
                            includeIsPremium = includeIsPrem,
                            dailyAnime = if (dailyNeedsPush) dailyMerge.state else null
                        )
                        mainHandler.post {
                            cloudBusy = false
                            when (pushRes) {
                                is ApiResult.Ok -> {
                                    val (s2, pushedAt) = pushRes.value
                                    session = s2
                                    FirebaseClient.saveSession(this, s2)
                                    lastCloudProgressWriteMs = System.currentTimeMillis()
                                    applyMergedDailyStateFromCloud(dailyMerge.state)
                                    if (dailyNeedsPush && normalizeTimestampSecs(dailyState.updatedAt) <= sentDailyTs) {
                                        dailyDirty = false
                                        Storage.saveDailyAnimeDirty(this, false)
                                    }
                                    if (localUpdatedAt <= localTs) {
                                        if (merge.localChanged) {
                                            watched = merge.entries
                                            Storage.saveWatched(this, watched)
                                            Storage.syncLocalPlaybackTimecodesFromEntries(this, watched)
                                            Storage.syncLocalPlayerSourcesFromEntries(this, watched)
                                            refreshWatchedUi()
                                            reconcileOpenDetailAfterCloudSync()
                                        }
                                        localUpdatedAt = maxOf(localUpdatedAt, pushedAt)
                                        isDirty = false
                                    } else if (merge.localChanged) {
                                        val rec = Storage.mergeWatchedForSync(
                                            op = "auto_sync_reconcile",
                                            localEntries = watched,
                                            localUpdatedAt = localUpdatedAt,
                                            localIsDirty = true,
                                            cloudEntries = merge.entries,
                                            cloudUpdatedAt = pushedAt
                                        )
                                        for (line in rec.logs) {
                                            Log.i("LainySync", line)
                                        }
                                        if (rec.localChanged) {
                                            watched = rec.entries
                                            Storage.saveWatched(this, watched)
                                            Storage.syncLocalPlaybackTimecodesFromEntries(this, watched)
                                            Storage.syncLocalPlayerSourcesFromEntries(this, watched)
                                            refreshWatchedUi()
                                            reconcileOpenDetailAfterCloudSync()
                                        }
                                    }
                                    Storage.saveSyncMeta(this, localUpdatedAt, nowUnix())
                                    cloudStatusText.setTextColor(Color.parseColor("#00E5FF"))
                                    cloudStatusText.text = I18n.t("Автосинхронизация • ${currentHhMm()}")
                                    if (!silent) showToast("Облако обновлено")
                                    if (pendingCloudFlushAfterBusy && isDirty) {
                                        pendingCloudFlushAfterBusy = false
                                        flushCloudProgressIfDirty()
                                    }
                                }
                                is ApiResult.Err -> {
                                    val cleanMsg = FirebaseClient.sanitizeErrorMessage(pushRes.message)
                                    cloudStatusText.setTextColor(Color.parseColor("#E17878"))
                                    cloudStatusText.text = I18n.t("Офлайн ($cleanMsg)")
                                    if (!silent) showToast(cleanMsg)
                                    if (FirebaseClient.isNetworkError(cleanMsg) && session != null) {
                                        mainHandler.postDelayed({
                                            if (!isFinishing && !isDestroyed && session != null && !cloudBusy) {
                                                runAutoSyncCycle(silent = true)
                                            }
                                        }, 30_000L)
                                    }
                                }
                            }
                        }
                    } else if (merge.localChanged) {
                        mainHandler.post {
                            cloudBusy = false
                            session = freshSess
                            FirebaseClient.saveSession(this, freshSess)
                            val dm = applyMergedDailyStateFromCloud(snap.dailyAnime)
                            if (dm.cloudNeedsPush || (dailyDirty && dailyState.hasData())) {
                                dailyDirty = true
                                Storage.saveDailyAnimeDirty(this, true)
                                pushDailyAnimeAsync()
                            }
                            val applied = Storage.mergeWatchedForSync(
                                op = "auto_sync_apply",
                                localEntries = watched,
                                localUpdatedAt = localUpdatedAt,
                                localIsDirty = isDirty,
                                cloudEntries = merge.entries,
                                cloudUpdatedAt = merge.mergedUpdatedAt
                            )
                            for (line in applied.logs) {
                                Log.i("LainySync", line)
                            }
                            if (applied.localChanged || watched.size != applied.entries.size) {
                                watched = applied.entries
                                Storage.saveWatched(this, watched)
                                Storage.syncLocalPlaybackTimecodesFromEntries(this, watched)
                                Storage.syncLocalPlayerSourcesFromEntries(this, watched)
                                refreshWatchedUi()
                                reconcileOpenDetailAfterCloudSync()
                            }
                            localUpdatedAt = applied.mergedUpdatedAt
                            if (!applied.cloudNeedsPush) {
                                isDirty = false
                            }
                            Storage.saveSyncMeta(this, localUpdatedAt, nowUnix())
                            cloudStatusText.setTextColor(Color.parseColor("#78E1A5"))
                            cloudStatusText.text = I18n.t("Автосинхронизация • ${currentHhMm()}")
                            startOngoingCheck()
                            if (!silent) showToast("Облако синхронизировано")
                            if (applied.cloudNeedsPush) {
                                isDirty = true
                                flushCloudProgressIfDirty()
                            } else if (pendingCloudFlushAfterBusy && isDirty) {
                                pendingCloudFlushAfterBusy = false
                                flushCloudProgressIfDirty()
                            }
                        }
                    } else {
                        mainHandler.post {
                            cloudBusy = false
                            session = freshSess
                            FirebaseClient.saveSession(this, freshSess)
                            val dm = applyMergedDailyStateFromCloud(snap.dailyAnime)
                            if (dm.cloudNeedsPush || (dailyDirty && dailyState.hasData())) {
                                dailyDirty = true
                                Storage.saveDailyAnimeDirty(this, true)
                                pushDailyAnimeAsync()
                            }
                            if (watched.isNotEmpty()) {
                                Storage.syncLocalPlaybackTimecodesFromEntries(this, watched)
                                Storage.syncLocalPlayerSourcesFromEntries(this, watched)
                            }
                            reconcileOpenDetailAfterCloudSync()
                            cloudStatusText.setTextColor(Color.parseColor("#78E1A5"))
                            cloudStatusText.text = I18n.t("Автосинхронизация • ${currentHhMm()}")
                            if (!ongoingCheckStarted) startOngoingCheck()
                            if (!silent) showToast("Список актуален")
                            if (pendingCloudFlushAfterBusy && isDirty) {
                                pendingCloudFlushAfterBusy = false
                                flushCloudProgressIfDirty()
                            }
                        }
                    }
                }
                is ApiResult.Err -> {
                    mainHandler.post {
                        cloudBusy = false
                        val cleanMsg = FirebaseClient.sanitizeErrorMessage(fetchRes.message)
                        cloudStatusText.setTextColor(Color.parseColor("#E17878"))
                        cloudStatusText.text = I18n.t("Офлайн ($cleanMsg)")
                        if (!silent) showToast(cleanMsg)
                        if (FirebaseClient.isNetworkError(cleanMsg) && session != null) {
                            mainHandler.postDelayed({
                                if (!isFinishing && !isDestroyed && session != null && !cloudBusy) {
                                    runAutoSyncCycle(silent = true)
                                    profileScreen.refresh(manual = false)
                                }
                            }, 30_000L)
                        }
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
                                        if (Storage.loadLocalNewEpisodeNotify(this)) {
                                            postNewEpisodeNotification(w.localizedTitle(), releasedCount)
                                        }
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

    private fun schedulePeriodicOngoingCheck() {
        periodicOngoingRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                if (!isFinishing && !isDestroyed && Storage.loadLocalNewEpisodeNotify(this@MainActivity)) {
                    startOngoingCheck()
                }
                mainHandler.postDelayed(this, 3L * 3600L * 1000L)
            }
        }
        periodicOngoingRunnable = r
        mainHandler.postDelayed(r, 3L * 3600L * 1000L)
    }

    private fun postNewEpisodeNotification(title: String, episode: Int) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val nm = getSystemService(android.content.Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
            val channelId = "new_episodes_channel"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = android.app.NotificationChannel(
                    channelId,
                    I18n.tr("Новые серии", "New episodes"),
                    android.app.NotificationManager.IMPORTANCE_DEFAULT
                )
                nm.createNotificationChannel(ch)
            }
            val text = I18n.tr(
                "$title — вышла серия $episode",
                "$title — Episode $episode is out"
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                android.app.Notification.Builder(this, channelId)
            } else {
                @Suppress("DEPRECATION")
                android.app.Notification.Builder(this)
            }
            val notif = builder
                .setSmallIcon(R.drawable.ic_header_logo)
                .setContentTitle(I18n.tr("Новая серия", "New episode"))
                .setContentText(text)
                .setAutoCancel(true)
                .build()
            nm.notify((title.hashCode() and 0x7FFFFFFF) + episode, notif)
        } catch (_: Throwable) {
        }
    }

    private fun showUpdateDialog(upd: ReleaseUpdate) {
        val scroll = ScrollView(this)
        val bodyTv = TextView(this).apply {
            text = upd.body.trim().ifEmpty {
                I18n.tr("Описание изменений не указано.", "No release notes provided.")
            }
            textSize = 13f
            setTextColor(Color.parseColor("#D7E2F5"))
            setPadding(dp(18), dp(8), dp(18), dp(12))
        }
        scroll.addView(bodyTv)
        val dlg = AlertDialog.Builder(this)
            .setTitle(
                I18n.tr(
                    "⬆ Доступно обновление ${upd.tagName}",
                    "⬆ Update available ${upd.tagName}"
                )
            )
            .setView(scroll)
            .setPositiveButton(I18n.tr("⬇ Скачать", "⬇ Download")) { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(upd.downloadUrl)))
                } catch (_: Exception) {
                    showToast("Не удалось открыть ссылку обновления")
                }
            }
            .setNegativeButton(I18n.tr("Позже", "Later"), null)
            .create()
        styleAlertDialog(dlg)
        dlg.show()
    }

    private fun checkGithubUpdates(manual: Boolean = false) {
        bgPool.execute {
            val res = AnimeApi.checkGithubUpdateResult(GITHUB_OWNER, GITHUB_REPO, APP_VERSION_NUM, ".apk")
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                when (res) {
                    is ApiResult.Ok -> {
                        val upd = res.value
                        if (upd != null) {
                            updateBtn.text = if (I18n.isEn()) "⬆ Update to ${upd.tagName}" else "⬆ Обновить до ${upd.tagName}"
                            updateBtn.visibility = View.VISIBLE
                            updateBtn.setOnClickListener { showUpdateDialog(upd) }
                            if (manual || !updateDialogShownThisSession) {
                                updateDialogShownThisSession = true
                                showUpdateDialog(upd)
                            }
                        } else if (manual) {
                            showToast(I18n.tr("У вас установлена последняя версия.", "You are on the latest version."))
                        }
                    }
                    is ApiResult.Err -> {
                        if (manual) showToast(res.message)
                    }
                }
            }
        }
    }

    private fun currentAccentPalette(): AccentPalette =
        accentPaletteFor(userProfile.effectiveAccentTheme())

    private fun recordWatchStreakToday() {
        val (nextProfile, changed) = userProfile.withRecordedWatchToday()
        if (!changed) return
        userProfile = nextProfile
        ProfileStore.save(this, nextProfile)
        updateCloudHeader()
        val s = session ?: return
        bgPool.execute {
            when (val r = FirebaseClient.pushWatchStreak(s, nextProfile.watchStreakDays, nextProfile.lastWatchDate)) {
                is ApiResult.Ok -> mainHandler.post {
                    session = r.value
                    FirebaseClient.saveSession(this, r.value)
                }
                is ApiResult.Err -> {}
            }
        }
    }

    private fun updateCloudHeader() {
        val dlAllowed = isDownloadsAllowed()
        if (::playerDownloadBtn.isInitialized) {
            playerDownloadBtn.visibility = if (dlAllowed) View.VISIBLE else View.GONE
        }
        if (!dlAllowed) {
            if (::offlinePlayerController.isInitialized && offlinePlayerController.isShown) {
                offlinePlayerController.close()
            }
            if (activeTab == HomeTab.Downloads) {
                activeTab = HomeTab.All
                refreshWatchedUi()
            }
        }
        val s = session
        val pal = currentAccentPalette()
        if (s != null) {
            val nick = userProfile.nickname.trim().ifEmpty { s.email }
            val badge = when (userProfile.effectiveTier()) {
                "premium", "special" -> " 👑"
                else -> ""
            }
            val streakPart = if (userProfile.watchStreakDays > 0) " 🔥${userProfile.watchStreakDays}" else ""
            cloudBtn.text = "👤 $nick$badge$streakPart"
            cloudBtn.background = roundedBg(
                Color.parseColor("#141A2B"),
                999,
                pal.secondary
            )
            cloudBtn.setTextColor(Color.parseColor("#F0F6FF"))
            syncNowBtn.visibility = View.VISIBLE

            if (pendingFriendRequests > 0) {
                friendsBtn.text = "${I18n.t("👥 Друзья")} ($pendingFriendRequests)"
                friendsBtn.background = roundedBg(Color.parseColor("#141A2B"), 999, Color.parseColor("#4ADE80"))
                friendsBtn.setTextColor(Color.parseColor("#4ADE80"))
            } else {
                friendsBtn.text = I18n.t("👥 Друзья")
                friendsBtn.background = roundedBg(Color.parseColor("#141A2B"), 999, pal.primary)
                friendsBtn.setTextColor(Color.parseColor("#D7E8FF"))
            }

            val bmp = ProfileStore.decodeAvatar(userProfile.avatarB64)
            if (bmp != null) {
                headerAvatarView.setImageBitmap(bmp)
                headerAvatarView.visibility = View.VISIBLE
            } else {
                headerAvatarView.setImageResource(R.drawable.ic_header_logo)
                headerAvatarView.visibility = View.VISIBLE
            }
        } else {
            cloudBtn.text = I18n.t("✨ Войти / Облако")
            cloudBtn.background = roundedBg(Color.parseColor("#1D1433"), 999, Color.parseColor("#9B51E0"))
            cloudBtn.setTextColor(Color.parseColor("#F0DBFF"))
            friendsBtn.text = I18n.t("👥 Друзья")
            friendsBtn.background = roundedBg(Color.parseColor("#141A2B"), 999, Color.parseColor("#263252"))
            friendsBtn.setTextColor(Color.parseColor("#9EB0CE"))
            syncNowBtn.visibility = View.GONE
            cloudStatusText.visibility = View.GONE
            headerAvatarView.visibility = View.GONE
        }
    }

    private fun confirmDeleteAccount(currentSess: AuthSession) {
        AlertDialog.Builder(this)
            .setTitle(I18n.t("Удаление аккаунта"))
            .setMessage(
                "Вы уверены, что хотите безвозвратно удалить аккаунт ${currentSess.email}?\n\n" +
                    "Будут навсегда удалены:\n" +
                    "• Все ваши списки просмотра, оценки и таймкоды;\n" +
                    "• Список друзей и заявки в друзья;\n" +
                    "• Профиль и статус подписки Premium;\n" +
                    "• Учётная запись Firebase и локальные данные.\n\n" +
                    "Это действие невозможно отменить."
            )
            .setPositiveButton(I18n.t("Удалить навсегда")) { _, _ ->
                showToast("Удаление аккаунта...")
                bgPool.execute {
                    val res = FirebaseClient.deleteAccount(currentSess)
                    mainHandler.post {
                        when (res) {
                            is ApiResult.Ok -> {
                                FirebaseClient.clearSession(this)
                                FirebaseClient.resetLastSeenThrottle()
                                ProfileStore.clear(this)
                                Storage.clearWatchedCache(this)
                                Storage.clearSyncMeta(this)
                                Storage.clearShikimoriOAuth(this)
                                session = null
                                userProfile = UserProfile()
                                profileLoadedFromCloud = true
                                admin2faToken = null
                                isDirty = false
                                pendingCloudFlushAfterBusy = false
                                pendingCurrentWatchingUpdate = FirebaseClient.CurrentWatchingUpdate.Keep
                                currentWatchingIsSet = false
                                lastPushedCurrentWatchingKey = null
                                lastCloudProgressWriteMs = 0L
                                localUpdatedAt = 0L
                                watched.clear()
                                openFolders.clear()
                                profileScreen.close()
                                refreshWatchedUi()
                                updateCloudHeader()
                                showToast("Аккаунт и все облачные данные удалены")
                                showAuthDialog()
                            }
                            is ApiResult.Err -> {
                                showToast(res.message)
                            }
                        }
                    }
                }
            }
            .setNegativeButton(I18n.t("Отмена"), null)
            .show()
    }

    private fun styleAlertDialog(dialog: AlertDialog) {
        val cardBg = roundedBg(Color.parseColor("#10131E"), 14, Color.parseColor("#00E5FF"))
        dialog.window?.setBackgroundDrawable(InsetDrawable(cardBg, dp(16), dp(16), dp(16), dp(16)))
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        dialog.window?.setDimAmount(0.75f)
        dialog.setOnShowListener {
            dialog.window?.decorView?.let { I18n.applyToViewTree(it) }
        }
    }

    private fun buildLanguageSwitcherRow(onSelected: (String) -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
            addView(TextView(this@MainActivity).apply {
                text = "🌐 Язык / Language:"
                textSize = 12.5f
                setTextColor(Color.parseColor("#B0BED6"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            val cur = I18n.lang()
            for ((code, label) in listOf("ru" to "🇷🇺 RU", "en" to "🇬🇧 EN")) {
                val active = cur == code
                addView(TextView(this@MainActivity).apply {
                    text = label
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(if (active) "#0B0F19" else "#DCE6FA"))
                    background = roundedBg(
                        Color.parseColor(if (active) "#22D3EE" else "#161E33"),
                        999,
                        Color.parseColor(if (active) "#22D3EE" else "#303E5C")
                    )
                    setPadding(dp(11), dp(5), dp(11), dp(5))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(6) }
                    setOnClickListener {
                        if (I18n.lang() != code) {
                            I18n.setLang(this@MainActivity, code)
                            session?.let { s ->
                                bgPool.execute {
                                    FirebaseClient.pushProfileFields(s, mapOf("language" to code))
                                }
                            }
                            onSelected(code)
                        }
                    }
                })
            }
        }
    }

    private fun showAuthDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#10131E"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(dp(20), dp(14), dp(20), dp(14))
        }
        var dialogRef: AlertDialog? = null
        layout.addView(buildLanguageSwitcherRow {
            I18n.setReopenTarget(this, "auth")
            dialogRef?.dismiss()
            recreate()
        })

        val currentSess = session
        if (currentSess != null) {
            layout.addView(TextView(this).apply {
                text = I18n.t("Аккаунт: ${currentSess.email}")
                textSize = 15f
                setTextColor(Color.parseColor("#F0F4FA"))
                setPadding(0, 0, 0, dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            })

            val deleteBtn = TextView(this).apply {
                text = I18n.t("Удалить аккаунт")
                textSize = 13.5f
                setTextColor(Color.parseColor("#F08282"))
                background = roundedBg(Color.parseColor("#381E22"), 8, Color.parseColor("#5C2D34"))
                gravity = Gravity.CENTER
                textAlignment = View.TEXT_ALIGNMENT_CENTER
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            layout.addView(deleteBtn)

            val dialog = AlertDialog.Builder(this)
                .setTitle(I18n.t("Облачная синхронизация"))
                .setView(layout)
                .setPositiveButton(I18n.t("Синхронизировать")) { _, _ ->
                    runAutoSyncCycle(silent = false)
                }
                .setNegativeButton(I18n.t("Выйти из аккаунта")) { _, _ ->
                    performLogout()
                }
                .setNeutralButton(I18n.t("Закрыть"), null)
                .create()
            styleAlertDialog(dialog)

            deleteBtn.setOnClickListener {
                dialog.dismiss()
                confirmDeleteAccount(currentSess)
            }

            dialog.show()
            dialogRef = dialog
            return
        }

        val emailEdit = EditText(this).apply {
            hint = "Email"
            isSingleLine = true
            inputType = InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setTextColor(Color.parseColor("#F0F4FA"))
            setHintTextColor(Color.parseColor("#78808E"))
            background = roundedBg(Color.parseColor("#11141B"), 8, Color.parseColor("#384154"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val passEdit = EditText(this).apply {
            hint = I18n.t("Пароль")
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(Color.parseColor("#F0F4FA"))
            setHintTextColor(Color.parseColor("#78808E"))
            background = roundedBg(Color.parseColor("#11141B"), 8, Color.parseColor("#384154"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val noticeText = TextView(this).apply {
            textSize = 12.5f
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val retryBtn = makeUnifiedActionButton("Повторить", UnifiedButtonStyle.SECONDARY) {}
        retryBtn.visibility = View.GONE
        val forgotBtn = TextView(this).apply {
            text = I18n.t("Забыли пароль?")
            textSize = 13f
            setTextColor(Color.parseColor("#7FA8F0"))
            setPadding(0, dp(10), 0, dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        layout.addView(emailEdit)
        layout.addView(passEdit)
        layout.addView(forgotBtn)
        layout.addView(noticeText)
        layout.addView(
            retryBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        )

        val dialog = AlertDialog.Builder(this)
            .setTitle(I18n.t("Вход / Регистрация"))
            .setView(layout)
            .setPositiveButton(I18n.t("Войти"), null)
            .setNeutralButton(I18n.t("Регистрация"), null)
            .setNegativeButton(I18n.t("Отмена"), null)
            .create()
        styleAlertDialog(dialog)

        dialog.setOnShowListener {
            val btnLogin = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val btnReg = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            var lastIsSignUp = false

            fun handleAuth(isSignUp: Boolean) {
                lastIsSignUp = isSignUp
                val email = emailEdit.text.toString().trim()
                val pass = passEdit.text.toString()
                if (email.isEmpty() || pass.isEmpty()) {
                    noticeText.visibility = View.VISIBLE
                    noticeText.setTextColor(Color.parseColor("#E17878"))
                    noticeText.text = I18n.t("Введите Email и пароль.")
                    retryBtn.visibility = View.GONE
                    return
                }
                btnLogin.isEnabled = false
                btnReg.isEnabled = false
                retryBtn.visibility = View.GONE
                noticeText.visibility = View.VISIBLE
                noticeText.setTextColor(Color.parseColor("#A0B9E6"))
                noticeText.text = I18n.tr("Выполняется запрос...", "Processing request...")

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

                                fun finalizeAuthSession() {
                                    if (session?.userId != finalSession.userId && userProfile.friendCode.isNotEmpty()) {
                                        userProfile = userProfile.copy(friendCode = "")
                                        ProfileStore.save(this, userProfile)
                                    }
                                    session = finalSession
                                    profileLoadedFromCloud = false
                                    FirebaseClient.saveSession(this, finalSession)
                                    homeView.visibility = View.VISIBLE
                                    updateCloudHeader()

                                    if (pullRes is ApiResult.Ok) {
                                        val dm = applyMergedDailyStateFromCloud(pullRes.value.second.dailyAnime)
                                        if (dm.cloudNeedsPush || (dailyDirty && dailyState.hasData())) {
                                            dailyDirty = true
                                            Storage.saveDailyAnimeDirty(this, true)
                                            pushDailyAnimeAsync()
                                        }
                                        val cloudItems = pullRes.value.second.entries ?: emptyList()
                                        val cloudTs = pullRes.value.second.updatedAt
                                        val merge = Storage.mergeWatchedForSync(
                                            op = "login",
                                            localEntries = watched,
                                            localUpdatedAt = localUpdatedAt,
                                            localIsDirty = isDirty,
                                            cloudEntries = cloudItems,
                                            cloudUpdatedAt = cloudTs
                                        )
                                        for (line in merge.logs) {
                                            Log.i("LainySync", line)
                                        }
                                        if (merge.localChanged || watched.size != merge.entries.size) {
                                            watched = merge.entries
                                            Storage.saveWatched(this, watched)
                                            Storage.syncLocalPlaybackTimecodesFromEntries(this, watched)
                                            Storage.syncLocalPlayerSourcesFromEntries(this, watched)
                                            refreshWatchedUi()
                                            reconcileOpenDetailAfterCloudSync()
                                        }
                                        localUpdatedAt = merge.mergedUpdatedAt
                                        Storage.saveSyncMeta(this, localUpdatedAt, nowUnix())
                                        if (merge.cloudNeedsPush) {
                                            isDirty = true
                                            pushCloudSnapshotAsync()
                                        } else {
                                            isDirty = false
                                            cloudStatusText.visibility = View.VISIBLE
                                            cloudStatusText.setTextColor(Color.parseColor("#78E1A5"))
                                            cloudStatusText.text = I18n.t("Автосинхронизация • ${currentHhMm()}")
                                        }
                                        if (watched.isNotEmpty()) {
                                            startOngoingCheck()
                                        }
                                    } else if (watched.isNotEmpty()) {
                                        persistAndSync()
                                    }
                                    profileScreen.refresh(manual = false)
                                    friendsScreen.refreshSilentBackground()
                                }

                                if (FirebaseClient.isAdminEmail(finalSession.email)) {
                                    dialog.dismiss()
                                    if (Storage.isDeviceLocallyTrusted(this, deviceId, finalSession.userId, finalSession.email)) {
                                        finalizeAuthSession()
                                        showToast("Вход выполнен успешно")
                                        bgPool.execute {
                                            val r = FirebaseClient.checkAdmin2FATrusted(
                                                finalSession.userId,
                                                finalSession.email,
                                                deviceId
                                            )
                                            if (r is ApiResult.Ok && r.value is FirebaseClient.TwoFaCheckResult.Trusted) {
                                                mainHandler.post {
                                                    if (!isFinishing && !isDestroyed) admin2faToken = r.value.token
                                                }
                                            }
                                        }
                                    } else {
                                        homeView.visibility = View.INVISIBLE
                                        checkTrustedDeviceOrShow2FA(
                                            uid = finalSession.userId,
                                            email = finalSession.email,
                                            sessionForTrust = finalSession,
                                            onVerified = { trustedAuto ->
                                                finalizeAuthSession()
                                                showToast(
                                                    if (trustedAuto) "Вход выполнен успешно"
                                                    else "2FA подтверждена. Вход выполнен успешно"
                                                )
                                            },
                                            onCancelled = {
                                                FirebaseClient.clearSession(this)
                                                session = null
                                                admin2faToken = null
                                                profileLoadedFromCloud = true
                                                homeView.visibility = View.VISIBLE
                                                updateCloudHeader()
                                                showToast("Вход отменён")
                                            }
                                        )
                                    }
                                } else {
                                    finalizeAuthSession()
                                    dialog.dismiss()
                                    showToast("Вход выполнен успешно")
                                }
                            }
                        }
                        is ApiResult.Err -> {
                            mainHandler.post {
                                btnLogin.isEnabled = true
                                btnReg.isEnabled = true
                                noticeText.setTextColor(Color.parseColor("#E17878"))
                                noticeText.text = FirebaseClient.sanitizeErrorMessage(authRes.message)
                                retryBtn.visibility = View.VISIBLE
                            }
                        }
                    }
                }
            }

            retryBtn.setOnClickListener { handleAuth(lastIsSignUp) }
            btnLogin.setOnClickListener { handleAuth(false) }
            btnReg.setOnClickListener { handleAuth(true) }

            forgotBtn.setOnClickListener {
                val email = emailEdit.text.toString().trim()
                if (email.isEmpty()) {
                    noticeText.visibility = View.VISIBLE
                    noticeText.setTextColor(Color.parseColor("#E17878"))
                    noticeText.text = I18n.t("Введите почту в поле Email для сброса пароля.")
                    return@setOnClickListener
                }
                noticeText.visibility = View.VISIBLE
                noticeText.setTextColor(Color.parseColor("#A0B9E6"))
                noticeText.text = I18n.tr("Отправка письма...", "Sending email...")
                bgPool.execute {
                    val res = FirebaseClient.sendPasswordReset(email)
                    mainHandler.post {
                        when (res) {
                            is ApiResult.Ok -> {
                                noticeText.setTextColor(Color.parseColor("#78E1A5"))
                                noticeText.text = I18n.tr("Письмо для сброса пароля отправлено на указанную почту.", "Password reset email sent to your inbox.")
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

    private fun performLogout() {
        FirebaseClient.clearSession(this)
        FirebaseClient.resetLastSeenThrottle()
        Storage.clearWatchedCache(this)
        Storage.clearSyncMeta(this)
        ProfileStore.clear(this)
        session = null
        admin2faToken = null
        userProfile = UserProfile()
        profileLoadedFromCloud = true
        isDirty = false
        pendingCloudFlushAfterBusy = false
        pendingCurrentWatchingUpdate = FirebaseClient.CurrentWatchingUpdate.Keep
        currentWatchingIsSet = false
        lastPushedCurrentWatchingKey = null
        lastCloudProgressWriteMs = 0L
        localUpdatedAt = 0L
        watched.clear()
        openFolders.clear()
        dismissTwoFaOverlay()
        if (::profileScreen.isInitialized && profileScreen.isShown) {
            profileScreen.close()
        }
        if (::friendsScreen.isInitialized && friendsScreen.isShown) {
            friendsScreen.close()
        }
        homeView.visibility = View.VISIBLE
        refreshWatchedUi()
        updateCloudHeader()
        showToast("Вы вышли из аккаунта")
    }

    private fun makeUnifiedActionButton(
        label: String,
        style: UnifiedButtonStyle,
        onClick: () -> Unit
    ): TextView {
        val (fillHex, strokeHex, textHex) = when (style) {
            UnifiedButtonStyle.PRIMARY -> Triple("#7C3AED", "#8B5CF6", "#FFFFFF")
            UnifiedButtonStyle.SECONDARY -> Triple("#1E2233", "#2A2D3D", "#CBD5E1")
            UnifiedButtonStyle.DANGER -> Triple("#2B161E", "#6E2838", "#F87171")
        }
        return TextView(this).apply {
            text = I18n.t(label)
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(textHex))
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            background = roundedBg(Color.parseColor(fillHex), 12, Color.parseColor(strokeHex))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    private fun dismissTwoFaOverlay() {
        val overlay = twoFaOverlay ?: return
        twoFaOverlay = null
        (overlay.parent as? ViewGroup)?.removeView(overlay)
        syncBackDispatcherState()
    }

    private fun setTwoFaOverlay(view: View) {
        dismissTwoFaOverlay()
        twoFaOverlay = view
        rootContainer.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        syncBackDispatcherState()
    }

    private fun pushTrustedDeviceToFirestoreAsync(sess: AuthSession?, trustedUntil: Long) {
        val active = sess ?: session ?: return
        val devId = deviceId
        val devName = Storage.getDeviceName()
        bgPool.execute {
            FirebaseClient.pushTrustedDevice(active, devId, devName, trustedUntil)
        }
    }

    private fun checkTrustedDeviceOrShow2FA(
        uid: String,
        email: String,
        sessionForTrust: AuthSession? = null,
        onVerified: (trustedAuto: Boolean) -> Unit,
        onCancelled: () -> Unit
    ) {
        val backdrop = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0D0E14"))
            isClickable = true
            isFocusable = true
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = roundedBg(Color.parseColor("#161822"), 20, Color.parseColor("#2A2D3D"))
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val spinner = ProgressBar(this)
        val statusLabel = TextView(this).apply {
            text = I18n.tr("Проверка доверенного устройства...", "Checking trusted device...")
            textSize = 14f
            setTextColor(Color.parseColor("#CBD5E1"))
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        }
        card.addView(spinner)
        card.addView(statusLabel)
        val maxCheckCardWidth = minOf(resources.displayMetrics.widthPixels - dp(40), dp(420))
        backdrop.addView(
            card,
            FrameLayout.LayoutParams(
                maxCheckCardWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
        setTwoFaOverlay(backdrop)

        bgPool.execute {
            val checkRes = FirebaseClient.checkAdmin2FATrusted(uid, email, deviceId)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                when (checkRes) {
                    is ApiResult.Ok -> {
                        when (val data = checkRes.value) {
                            is FirebaseClient.TwoFaCheckResult.Trusted -> {
                                admin2faToken = data.token
                                val trustedUntil = Storage.saveTrustedDevice(this, deviceId, uid, email)
                                pushTrustedDeviceToFirestoreAsync(sessionForTrust, trustedUntil)
                                dismissTwoFaOverlay()
                                onVerified(true)
                            }
                            is FirebaseClient.TwoFaCheckResult.Untrusted -> {
                                showAdmin2FADialog(
                                    uid = uid,
                                    email = email,
                                    action = "login",
                                    isLoginGate = true,
                                    sessionForTrust = sessionForTrust,
                                    onVerified = { onVerified(false) },
                                    onCancelled = onCancelled
                                )
                            }
                        }
                    }
                    is ApiResult.Err -> {
                        if (Storage.isDeviceLocallyTrusted(this, deviceId, uid, email)) {
                            dismissTwoFaOverlay()
                            onVerified(true)
                        } else {
                            showAdmin2FADialog(
                                uid = uid,
                                email = email,
                                action = "login",
                                isLoginGate = true,
                                sessionForTrust = sessionForTrust,
                                onVerified = { onVerified(false) },
                                onCancelled = onCancelled
                            )
                        }
                    }
                }
            }
        }
    }

    private fun showAdmin2FADialog(
        uid: String,
        email: String,
        action: String,
        isLoginGate: Boolean,
        sessionForTrust: AuthSession? = null,
        onVerified: (String) -> Unit,
        onCancelled: () -> Unit
    ) {
        var resolvedUid = uid

        // Fullscreen #0D0E14 backdrop with a single centered #161822 card (20dp radius, 1dp #2A2D3D border)
        val backdrop = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0D0E14"))
            isClickable = true
            isFocusable = true
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(Color.parseColor("#161822"), 20, Color.parseColor("#2A2D3D"))
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }

        val titleText = TextView(this).apply {
            text = I18n.tr("🔐 Подтверждение входа (2FA)", "🔐 Two-Factor Verification (2FA)")
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F0F4FA"))
        }

        val subtitle = TextView(this).apply {
            text = if (isLoginGate) {
                I18n.tr("Для входа в аккаунт введите 6-значный код, отправленный на Email / в Telegram", "Enter the 6-digit code sent to your Email / Telegram to sign in")
            } else {
                I18n.tr("Для подтверждения действия введите 6-значный код, отправленный на Email / в Telegram", "Enter the 6-digit code sent to your Email / Telegram to confirm this action")
            }
            textSize = 13.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(8), 0, dp(14))
        }

        val codeLabel = TextView(this).apply {
            text = I18n.tr("Код подтверждения (6 цифр)", "Verification code (6 digits)")
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 0, 0, dp(6))
        }

        val codeEdit = EditText(this).apply {
            hint = "123456"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor("#F0F4FA"))
            textSize = 20f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(android.text.InputFilter.LengthFilter(6))
            background = roundedBg(Color.parseColor("#0D0E14"), 12, Color.parseColor("#2A2D3D"))
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }

        val trustCheck = CheckBox(this).apply {
            text = I18n.tr("Доверять этому устройству 30 дней", "Trust this device for 30 days")
            isChecked = true
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
        }

        val noticeText = TextView(this).apply {
            textSize = 12.5f
            setPadding(0, dp(12), 0, 0)
            setTextColor(Color.parseColor("#94A3B8"))
            text = I18n.tr("Отправка 2FA-кода на Email / в Telegram...", "Sending 2FA code to Email / Telegram...")
        }

        lateinit var btnConfirm: TextView
        lateinit var btnResend: TextView
        lateinit var btnCancel: TextView

        fun setButtonsEnabled(enabled: Boolean) {
            btnConfirm.isEnabled = enabled
            btnResend.isEnabled = enabled
            btnCancel.isEnabled = enabled
            val alphaVal = if (enabled) 1f else 0.55f
            btnConfirm.alpha = alphaVal
            btnResend.alpha = alphaVal
            btnCancel.alpha = alphaVal
        }

        fun sendCode() {
            setButtonsEnabled(false)
            noticeText.setTextColor(Color.parseColor("#94A3B8"))
            noticeText.text = I18n.tr("Отправка 2FA-кода на Email / в Telegram...", "Sending 2FA code to Email / Telegram...")
            bgPool.execute {
                val res = FirebaseClient.sendAdmin2FACode(email, resolvedUid, action)
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    setButtonsEnabled(true)
                    when (res) {
                        is ApiResult.Ok -> {
                            if (res.value.isNotBlank()) resolvedUid = res.value
                            noticeText.setTextColor(Color.parseColor("#78E1A5"))
                            noticeText.text = I18n.tr("6-значный код отправлен на Email / в Telegram (действует 3 минуты).", "6-digit code sent to Email / Telegram (valid for 3 minutes).")
                        }
                        is ApiResult.Err -> {
                            noticeText.setTextColor(Color.parseColor("#F87171"))
                            noticeText.text = FirebaseClient.sanitizeErrorMessage(res.message)
                        }
                    }
                }
            }
        }

        btnConfirm = makeUnifiedActionButton("Подтвердить", UnifiedButtonStyle.PRIMARY) {
            val code = codeEdit.text.toString().trim()
            if (code.length != 6 || !code.all { it.isDigit() }) {
                noticeText.setTextColor(Color.parseColor("#F87171"))
                noticeText.text = I18n.tr("Введите 6-значный цифровой код.", "Enter the 6-digit numeric code.")
                return@makeUnifiedActionButton
            }
            setButtonsEnabled(false)
            noticeText.setTextColor(Color.parseColor("#94A3B8"))
            noticeText.text = I18n.tr("Проверка кода...", "Verifying code...")
            val devName = Storage.getDeviceName()
            val shouldTrust = trustCheck.isChecked
            bgPool.execute {
                val res = FirebaseClient.verifyAdmin2FACode(resolvedUid, email, code, deviceId, devName)
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    setButtonsEnabled(true)
                    when (res) {
                        is ApiResult.Ok -> {
                            admin2faToken = res.value
                            if (shouldTrust) {
                                val trustedUntil = Storage.saveTrustedDevice(this, deviceId, resolvedUid, email)
                                pushTrustedDeviceToFirestoreAsync(sessionForTrust, trustedUntil)
                            }
                            dismissTwoFaOverlay()
                            onVerified(res.value)
                        }
                        is ApiResult.Err -> {
                            noticeText.setTextColor(Color.parseColor("#F87171"))
                            noticeText.text = FirebaseClient.sanitizeErrorMessage(res.message)
                        }
                    }
                }
            }
        }

        btnResend = makeUnifiedActionButton("Отправить код повторно", UnifiedButtonStyle.SECONDARY) {
            sendCode()
        }

        btnCancel = makeUnifiedActionButton(
            if (isLoginGate) I18n.tr("Выйти из аккаунта", "Sign Out") else I18n.tr("Отмена", "Cancel"),
            UnifiedButtonStyle.DANGER
        ) {
            dismissTwoFaOverlay()
            onCancelled()
        }

        fun fullWidthLp(topDp: Int) = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(topDp) }

        card.addView(titleText, fullWidthLp(0))
        card.addView(subtitle, fullWidthLp(0))
        card.addView(codeLabel, fullWidthLp(0))
        card.addView(codeEdit, fullWidthLp(0))
        card.addView(trustCheck, fullWidthLp(10))
        card.addView(btnConfirm, fullWidthLp(14))
        card.addView(btnResend, fullWidthLp(8))
        card.addView(btnCancel, fullWidthLp(8))
        card.addView(noticeText, fullWidthLp(4))

        val maxCardWidth = minOf(resources.displayMetrics.widthPixels - dp(40), dp(420))
        backdrop.addView(
            card,
            FrameLayout.LayoutParams(
                maxCardWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        setTwoFaOverlay(backdrop)
        sendCode()
    }

    private fun makeChipButton(label: String, bgHex: String, fgHex: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = I18n.t(label)
            textSize = 12f
            maxLines = 1
            isSingleLine = true
            setTextColor(Color.parseColor(fgHex))
            background = roundedBg(Color.parseColor(bgHex), 999, Color.parseColor("#263252"))
            setPadding(dp(11), dp(6), dp(11), dp(6))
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
        Toast.makeText(this, I18n.t(msg), Toast.LENGTH_SHORT).show()
    }

    // --- ADAPTERS ---

    private inner class SearchAdapter : BaseAdapter() {
        private fun filtered(): List<AnimeRelease> {
            if (!hideCompletedInSearch) return searchResults
            val compSh = HashSet<Long>()
            val compIds = HashSet<Pair<AnimeSource, Long>>()
            val compTitles = HashSet<String>()
            for (w in watched) {
                if (normalizeStatus(w.status) != STATUS_WATCHED) continue
                val sh = w.shikimoriId?.takeIf { it > 0L }
                    ?: if (w.source == AnimeSource.Shikimori && w.id > 0L) w.id else null
                if (sh != null) compSh.add(sh)
                if (w.id > 0L) compIds.add(w.source to w.id)
                val tk = Storage.normalizeTitleKey(w.title)
                if (tk.isNotEmpty()) compTitles.add(tk)
                w.englishTitle?.let { Storage.normalizeTitleKey(it) }?.takeIf { it.isNotEmpty() }?.let { compTitles.add(it) }
            }
            return searchResults.filter { rel ->
                val sh = rel.effectiveShikimoriId()
                if (sh != null && sh in compSh) return@filter false
                if (rel.id > 0L && (rel.source to rel.id) in compIds) return@filter false
                val tk = Storage.normalizeTitleKey(rel.mainTitle)
                if (tk.isNotEmpty() && tk in compTitles) return@filter false
                val ek = rel.englishTitle?.let { Storage.normalizeTitleKey(it) }.orEmpty()
                if (ek.isNotEmpty() && ek in compTitles) return@filter false
                true
            }
        }
        override fun getCount(): Int = filtered().size
        override fun getItem(position: Int): AnimeRelease = filtered()[position]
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
            val statusLbl = item.releaseStatus?.let { st ->
                if (st == "ongoing") I18n.tr("Онгоинг", "Ongoing") else I18n.tr("Завершён", "Released")
            }
            val scoreLbl = item.score?.let { "★ ${String.format("%.1f", it)}" }
            val meta = listOfNotNull(
                item.year?.toString(),
                item.releaseType,
                item.episodesTotal?.let { if (I18n.isEn()) "$it ep." else "$it эп." },
                statusLbl,
                scoreLbl
            ).joinToString(" • ")
            val genresPreview = item.genres.take(3).joinToString(", ") { I18n.translateGenre(it) }
            val combined = if (genresPreview.isNotEmpty() && meta.isNotEmpty()) {
                "$meta\n$genresPreview"
            } else {
                meta.ifEmpty { genresPreview }
            }
            subTv.maxLines = 2
            subTv.text = combined
            subTv.visibility = if (combined.isEmpty()) View.GONE else View.VISIBLE

            badgeTv.text = item.source.badge
            if (item.source == AnimeSource.AniLiberty) {
                badgeTv.background = roundedBg(Color.parseColor("#3A1230"), 4)
                badgeTv.setTextColor(Color.parseColor("#FF6EC7"))
            } else {
                badgeTv.background = roundedBg(Color.parseColor("#0E2C3E"), 4)
                badgeTv.setTextColor(Color.parseColor("#00E5FF"))
            }

            ImageLoader.loadInto(
                this@MainActivity,
                item.thumbUrl ?: item.posterUrl,
                thumb,
                160,
                shikimoriId = item.effectiveShikimoriId(),
                isThumb = true,
                fallbackUrl = item.posterUrl,
                title = item.displayTitle(),
                englishTitle = item.englishTitle,
                year = item.year
            )
            return row
        }
    }

    private class GridSlotHolder(
        val card: LinearLayout,
        val posterFrame: FrameLayout,
        val posterIv: ImageView,
        val badgeTv: TextView,
        val titleTv: TextView,
        val epTv: TextView,
        val plusBtn: TextView
    )

    private class GridRowHolder(
        val cols: Int,
        val posterH: Int,
        val slots: List<GridSlotHolder>
    )

    private inner class WatchedAdapter : BaseAdapter() {
        private fun isGridMode(): Boolean = isWideScreen() && useGridLayout

        private fun gridRows(): List<WatchedRow> = flatRows.filter { it !is WatchedRow.Child }

        override fun getCount(): Int {
            return if (isGridMode()) {
                val cols = gridColumnCount()
                val rows = gridRows()
                (rows.size + cols - 1) / cols
            } else {
                flatRows.size
            }
        }

        override fun getItem(position: Int): WatchedRow =
            if (isGridMode()) {
                val rows = gridRows()
                rows[(position * gridColumnCount()).coerceAtMost((rows.size - 1).coerceAtLeast(0))]
            } else flatRows[position]

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getViewTypeCount(): Int = 2
        override fun getItemViewType(position: Int): Int = if (isGridMode()) 1 else 0

        private fun clipPoster(v: View, radiusDp: Int) {
            v.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(radiusDp).toFloat())
                }
            }
            v.clipToOutline = true
        }

        private fun incrementEpisode(origIdx: Int) {
            if (origIdx !in watched.indices) return
            val cur = watched[origIdx]
            val nowTs = nowUnix()
            val tot = cur.effectiveTotalEpisodes()
            val nextEp = if (tot > 0) (cur.currentEpisode + 1).coerceAtMost(tot) else cur.currentEpisode + 1
            val prevCompleted = if (cur.currentEpisode > 0) listOf(cur.currentEpisode) else emptyList()
            val nextWatchedEps = (cur.watchedEpisodes + prevCompleted + nextEp).distinct().sorted()
            val finished = tot > 0 && nextEp >= tot
            val nextStatus = if (finished) STATUS_WATCHED else STATUS_WATCHING
            val updated = cur.copy(
                currentEpisode = nextEp,
                timestampSec = 0,
                lastPositionSec = 0,
                lastWatchedAt = nowTs,
                updatedAt = nowTs,
                status = nextStatus,
                hasNewEpisode = false,
                watchedEpisodes = nextWatchedEps
            )
            watched[origIdx] = updated
            persistAndSync()
            refreshWatchedUi()
            val shId = updated.shikimoriId ?: 0L
            if (shId > 0L) {
                syncShikimoriRateAsync(shId, nextStatus, nextEp, updated.rating)
            }
            if (finished) {
                showToast("Сезон завершён! Перенесено в «Просмотрено»")
            }
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            if (isGridMode()) {
                val cols = gridColumnCount()
                val startIdx = position * cols
                val gap = dp(10)
                val availW = (resources.displayMetrics.widthPixels - dp(28) - gap * (cols - 1)).coerceAtLeast(dp(120))
                val cardW = availW / cols
                val posterH = (cardW * 3 / 2).coerceAtLeast(dp(150))

                val existingHolder = convertView?.tag as? GridRowHolder
                val rowLayout: LinearLayout
                val holder: GridRowHolder
                if (convertView is LinearLayout && existingHolder != null && existingHolder.cols == cols) {
                    rowLayout = convertView
                    holder = existingHolder
                } else {
                    rowLayout = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, dp(3), 0, dp(7))
                    }
                    val slots = ArrayList<GridSlotHolder>(cols)
                    for (c in 0 until cols) {
                        val card = LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(6), dp(6), dp(6), dp(8))
                        }
                        val posterFrame = FrameLayout(this@MainActivity).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                posterH
                            )
                        }
                        val pIv = ImageView(this@MainActivity).apply {
                            scaleType = ImageView.ScaleType.CENTER_CROP
                            background = roundedBg(Color.parseColor("#0B0F19"), 8)
                            clipPoster(this, 8)
                            layoutParams = FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        }
                        val badgeTv = TextView(this@MainActivity).apply {
                            textSize = 10f
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(Color.WHITE)
                            setPadding(dp(6), dp(2), dp(6), dp(2))
                            layoutParams = FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                Gravity.TOP or Gravity.END
                            ).apply { setMargins(0, dp(5), dp(5), 0) }
                        }
                        posterFrame.addView(pIv)
                        posterFrame.addView(badgeTv)
                        card.addView(posterFrame)

                        val titleTv = TextView(this@MainActivity).apply {
                            textSize = 12.5f
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(Color.parseColor("#F0F6FF"))
                            setLines(2)
                            maxLines = 2
                            ellipsize = TextUtils.TruncateAt.END
                            setPadding(dp(2), dp(6), dp(2), dp(2))
                        }
                        card.addView(titleTv)

                        val footRow = LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(2), dp(2), dp(2), 0)
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                dp(28)
                            )
                        }
                        val epTv = TextView(this@MainActivity).apply {
                            textSize = 11f
                            setTextColor(Color.parseColor("#93A3BF"))
                            isSingleLine = true
                            ellipsize = TextUtils.TruncateAt.END
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        }
                        val plusBtn = TextView(this@MainActivity).apply {
                            text = "+1"
                            textSize = 11f
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(Color.WHITE)
                            background = roundedBg(Color.parseColor("#0E7490"), 6)
                            setPadding(dp(8), dp(3), dp(8), dp(3))
                        }
                        footRow.addView(epTv)
                        footRow.addView(plusBtn)
                        card.addView(footRow)

                        rowLayout.addView(card, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (c < cols - 1) marginEnd = gap
                        })
                        slots.add(GridSlotHolder(card, posterFrame, pIv, badgeTv, titleTv, epTv, plusBtn))
                    }
                    holder = GridRowHolder(cols, posterH, slots)
                    rowLayout.tag = holder
                }

                val epPrefix = I18n.tr("Сер.", "Ep")
                val gRows = gridRows()
                for (c in 0 until cols) {
                    val slot = holder.slots[c]
                    if (slot.posterFrame.layoutParams.height != posterH) {
                        slot.posterFrame.layoutParams = slot.posterFrame.layoutParams.apply { height = posterH }
                    }
                    val idx = startIdx + c
                    if (idx < gRows.size) {
                        val rowItem = gRows[idx]
                        val (origIdx, entry, folderGroup) = when (rowItem) {
                            is WatchedRow.Single -> Triple(rowItem.origIdx, rowItem.entry, null)
                            is WatchedRow.Folder -> Triple(rowItem.group.items[0].first, rowItem.group.items[0].second, rowItem.group)
                            is WatchedRow.Child -> Triple(rowItem.origIdx, rowItem.entry, null)
                        }
                        val st = normalizeStatus(entry.status)
                        slot.card.visibility = View.VISIBLE
                        slot.card.background = roundedBg(
                            Color.parseColor("#141A2B"),
                            12,
                            Color.parseColor(if (folderGroup != null) "#7C3AED" else if (entry.hasNewEpisode) "#22D3EE" else "#263252")
                        )
                        if (folderGroup != null) {
                            slot.card.setOnClickListener { showCollectionDialog(folderGroup) }
                        } else {
                            slot.card.setOnClickListener { openDetail(entry.toAnimeRelease()) }
                        }

                        slot.posterIv.tag = null
                        slot.posterIv.setImageDrawable(null)
                        ImageLoader.loadInto(
                            this@MainActivity,
                            entry.posterUrl ?: entry.thumbUrl,
                            slot.posterIv,
                            360,
                            shikimoriId = entry.shikimoriId,
                            isThumb = false,
                            fallbackUrl = entry.thumbUrl,
                            title = entry.title,
                            englishTitle = entry.englishTitle,
                            year = entry.year
                        )

                        val badgeText = when {
                            folderGroup != null -> "📚 ×${folderGroup.items.size}"
                            entry.rating in 1..10 -> "★ ${entry.rating}"
                            else -> when (st) {
                                STATUS_WATCHING -> I18n.tr("Смотрю", "Watching")
                                STATUS_PLANNED -> I18n.tr("Планы", "Planned")
                                STATUS_DROPPED -> I18n.tr("Брош.", "Drop")
                                else -> "✓"
                            }
                        }
                        val badgeColor = when {
                            folderGroup != null -> "#7C3AED"
                            entry.rating in 1..10 -> "#D97706"
                            st == STATUS_WATCHING -> "#0E7490"
                            st == STATUS_PLANNED -> "#6D28D9"
                            st == STATUS_DROPPED -> "#991B1B"
                            else -> "#15803D"
                        }
                        slot.badgeTv.text = badgeText
                        slot.badgeTv.background = roundedBg(Color.parseColor("#CC" + badgeColor.removePrefix("#")), 6)

                        if (folderGroup != null) {
                            slot.titleTv.text = if (I18n.isEn()) {
                                entry.englishTitle?.takeIf { it.isNotBlank() } ?: folderGroup.title
                            } else {
                                folderGroup.title
                            }
                            slot.epTv.text = if (I18n.isEn()) "${folderGroup.items.size} parts" else "${folderGroup.items.size} частей"
                            slot.plusBtn.visibility = View.GONE
                            slot.plusBtn.setOnClickListener(null)
                        } else {
                            slot.titleTv.text = entry.localizedTitle()
                            val tot = entry.effectiveTotalEpisodes()
                            slot.epTv.text = if (tot > 0) "$epPrefix ${entry.currentEpisode}/$tot" else "$epPrefix ${entry.currentEpisode}"
                            slot.plusBtn.visibility = View.VISIBLE
                            slot.plusBtn.setOnClickListener { incrementEpisode(origIdx) }
                        }
                    } else {
                        slot.card.visibility = View.INVISIBLE
                        slot.posterIv.tag = null
                        slot.posterIv.setImageDrawable(null)
                        slot.card.setOnClickListener(null)
                        slot.plusBtn.setOnClickListener(null)
                    }
                }
                return rowLayout
            }

            val rowContainer: LinearLayout
            val posterIv: ImageView
            val titleTv: TextView
            val badgesRow: LinearLayout
            val progTrack: FrameLayout
            val progFill: View
            val plusOneBtn: TextView
            val delBtn: TextView

            if (convertView == null) {
                rowContainer = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(9), dp(10), dp(9))
                }
                posterIv = ImageView(this@MainActivity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = roundedBg(Color.parseColor("#1D2640"), 8)
                    clipPoster(this, 8)
                    layoutParams = LinearLayout.LayoutParams(dp(42), dp(60)).apply {
                        marginEnd = dp(10)
                    }
                }
                val leftCol = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    }
                }
                titleTv = TextView(this@MainActivity).apply {
                    maxLines = 2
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
                progTrack = FrameLayout(this@MainActivity).apply {
                    background = roundedBg(Color.parseColor("#1E293B"), 999)
                    visibility = View.GONE
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(4)
                    ).apply { topMargin = dp(5) }
                }
                progFill = View(this@MainActivity).apply {
                    background = roundedBg(Color.parseColor("#22D3EE"), 999)
                    layoutParams = FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
                }
                progTrack.addView(progFill)
                leftCol.addView(titleTv)
                leftCol.addView(badgesRow)
                leftCol.addView(progTrack)

                val rightActions = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                plusOneBtn = TextView(this@MainActivity).apply {
                    text = "+1"
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#0B0E17"))
                    background = roundedBg(Color.parseColor("#22D3EE"), 999)
                    setPadding(dp(10), dp(5), dp(10), dp(5))
                    visibility = View.GONE
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(6) }
                }
                delBtn = TextView(this@MainActivity).apply {
                    text = "✕"
                    textSize = 12.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#F87171"))
                    background = roundedBg(Color.parseColor("#2D1824"), 999, Color.parseColor("#5C2D3A"))
                    setPadding(dp(9), dp(5), dp(9), dp(5))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        0f
                    )
                }
                rightActions.addView(plusOneBtn)
                rightActions.addView(delBtn)

                rowContainer.addView(posterIv)
                rowContainer.addView(leftCol)
                rowContainer.addView(rightActions)
                rowContainer.tag = arrayOf(posterIv, titleTv, badgesRow, progTrack, progFill, plusOneBtn, delBtn)
            } else {
                rowContainer = convertView as LinearLayout
                val h = rowContainer.tag as Array<*>
                posterIv = h[0] as ImageView
                titleTv = h[1] as TextView
                badgesRow = h[2] as LinearLayout
                progTrack = h[3] as FrameLayout
                progFill = h[4] as View
                plusOneBtn = h[5] as TextView
                delBtn = h[6] as TextView
            }

            fun bindEntryMeta(entry: WatchedEntry, origIdx: Int) {
                posterIv.visibility = View.VISIBLE
                ImageLoader.loadInto(
                    context = this@MainActivity,
                    url = entry.posterUrl ?: entry.thumbUrl,
                    imageView = posterIv,
                    maxWidthPx = 180,
                    shikimoriId = entry.shikimoriId,
                    isThumb = true,
                    title = entry.title
                )
                posterIv.setOnClickListener { openDetail(entry.toAnimeRelease()) }

                badgesRow.removeAllViews()
                val normSt = normalizeStatus(entry.status)
                val tot = entry.effectiveTotalEpisodes()
                if (entry.hasNewEpisode) {
                    badgesRow.addView(TextView(this@MainActivity).apply {
                        text = I18n.tr("Новая серия!", "New episode!")
                        textSize = 10f
                        maxLines = 1
                        isSingleLine = true
                        ellipsize = TextUtils.TruncateAt.END
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor("#22D3EE"))
                        background = roundedBg(Color.parseColor("#10283B"), 999, Color.parseColor("#22D3EE"))
                        setPadding(dp(8), dp(2), dp(8), dp(2))
                    }, marginEndParams(dp(5)))
                }
                if (normSt == STATUS_WATCHING) {
                    if (entry.currentEpisode > 0 || tot > 0) {
                        val epText = if (tot > 0) {
                            if (I18n.isEn()) "Ep ${entry.currentEpisode} / $tot" else "Серия ${entry.currentEpisode} / $tot"
                        } else {
                            if (I18n.isEn()) "Ep ${entry.currentEpisode}" else "Серия ${entry.currentEpisode}"
                        }
                        badgesRow.addView(TextView(this@MainActivity).apply {
                            text = epText
                            textSize = 10.5f
                            maxLines = 1
                            isSingleLine = true
                            ellipsize = TextUtils.TruncateAt.END
                            setTextColor(Color.parseColor("#A5F3FC"))
                            background = roundedBg(Color.parseColor("#102436"), 999, Color.parseColor("#22D3EE"))
                            setPadding(dp(8), dp(2), dp(8), dp(2))
                        }, marginEndParams(dp(5)))
                    }
                    plusOneBtn.visibility = View.VISIBLE
                    plusOneBtn.setOnClickListener { incrementEpisode(origIdx) }
                } else {
                    plusOneBtn.visibility = View.GONE
                }
                if (entry.rating in 1..10) {
                    badgesRow.addView(TextView(this@MainActivity).apply {
                        text = "★ ${entry.rating}"
                        textSize = 10.5f
                        maxLines = 1
                        isSingleLine = true
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor("#FACC15"))
                        background = roundedBg(Color.parseColor("#2E2610"), 999)
                        setPadding(dp(8), dp(2), dp(8), dp(2))
                    }, marginEndParams(dp(5)))
                }
                if (activeTab == HomeTab.All) {
                    val (bgHex, fgHex) = when (normSt) {
                        STATUS_WATCHING -> "#10283B" to "#22D3EE"
                        STATUS_PLANNED -> "#26153D" to "#D8B4FE"
                        STATUS_DROPPED -> "#381A24" to "#F87171"
                        else -> "#122E22" to "#4ADE80"
                    }
                    badgesRow.addView(TextView(this@MainActivity).apply {
                        text = statusLabel(normSt)
                        textSize = 10f
                        maxLines = 1
                        isSingleLine = true
                        ellipsize = TextUtils.TruncateAt.END
                        setTextColor(Color.parseColor(fgHex))
                        background = roundedBg(Color.parseColor(bgHex), 999)
                        setPadding(dp(8), dp(2), dp(8), dp(2))
                    }, marginEndParams(dp(5)))
                }
                badgesRow.visibility = if (badgesRow.childCount > 0) View.VISIBLE else View.GONE

                // Progress bar for episodes
                if (tot > 0 && (normSt == STATUS_WATCHING || entry.currentEpisode > 0)) {
                    val frac = (entry.currentEpisode.toFloat() / tot.toFloat()).coerceIn(0f, 1f)
                    progTrack.visibility = View.VISIBLE
                    progTrack.post {
                        val w = (progTrack.width * frac).toInt().coerceAtLeast(if (frac > 0f) dp(4) else 0)
                        val lp = progFill.layoutParams
                        if (lp.width != w) {
                            lp.width = w
                            progFill.layoutParams = lp
                        }
                    }
                } else {
                    progTrack.visibility = View.GONE
                }
            }

            when (val item = getItem(position)) {
                is WatchedRow.Single -> {
                    rowContainer.background = roundedBg(Color.parseColor("#141A2B"), 14, Color.parseColor("#263252"))
                    (rowContainer.layoutParams as? ViewGroup.MarginLayoutParams)?.leftMargin = 0
                    rowContainer.setPadding(dp(10), dp(9), dp(10), dp(9))

                    titleTv.text = "${item.groupIdx + 1}. ${item.entry.localizedTitle()}"
                    titleTv.textSize = 14.5f
                    titleTv.setTypeface(null, Typeface.BOLD)
                    titleTv.setTextColor(Color.parseColor("#F0F6FF"))
                    titleTv.setOnClickListener { openDetail(item.entry.toAnimeRelease()) }
                    bindEntryMeta(item.entry, item.origIdx)

                    delBtn.setOnClickListener {
                        watched.removeAt(item.origIdx)
                        persistAndSync()
                        refreshWatchedUi()
                    }
                }
                is WatchedRow.Folder -> {
                    rowContainer.background = roundedBg(Color.parseColor("#141A2B"), 14, Color.parseColor("#9B51E0"))
                    rowContainer.setPadding(dp(12), dp(10), dp(10), dp(10))
                    posterIv.visibility = View.GONE
                    badgesRow.visibility = View.GONE
                    progTrack.visibility = View.GONE
                    plusOneBtn.visibility = View.GONE

                    val arrow = if (item.isOpen) "▼" else "▶"
                    titleTv.text = "${item.groupIdx + 1}. $arrow ${item.group.title} (${item.group.items.size})"
                    titleTv.textSize = 14.5f
                    titleTv.setTypeface(null, Typeface.BOLD)
                    titleTv.setTextColor(Color.parseColor("#F0F6FF"))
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
                    rowContainer.background = roundedBg(Color.parseColor("#0F1422"), 12, Color.parseColor("#263252"))
                    rowContainer.setPadding(dp(18), dp(8), dp(10), dp(8))

                    titleTv.text = "• ${item.entry.localizedTitle()}"
                    titleTv.textSize = 13.5f
                    titleTv.setTypeface(null, Typeface.BOLD)
                    titleTv.setTextColor(Color.parseColor("#DCE6FA"))
                    titleTv.setOnClickListener { openDetail(item.entry.toAnimeRelease()) }
                    bindEntryMeta(item.entry, item.origIdx)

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
