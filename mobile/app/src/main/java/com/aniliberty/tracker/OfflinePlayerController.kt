package com.aniliberty.tracker

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Dedicated native offline player built on MediaExtractor + MediaCodec + AudioTrack.
 * Bypasses legacy MediaPlayer/NuPlayer completely so AudioTrack starts immediately
 * and video frames pace smoothly against the hardware audio master clock.
 */
class OfflinePlayerController(
    private val activity: Activity,
    private val downloadManager: DownloadManager,
    private val onRequestPip: () -> Unit,
    private val onRequestFullscreen: (Boolean) -> Unit,
    private val onProgressUpdated: (DownloadedAnime, DownloadedEpisode, Int, Int, Boolean) -> Unit,
    private val onClosed: () -> Unit
) {
    companion object {
        private const val TAG = "OfflinePlayer"
        private const val TICK_INTERVAL_MS = 400L
        private const val VIDEO_LATE_DROP_US = 120_000L
        private const val VIDEO_EARLY_WAIT_US = 12_000L
        private const val MAX_WAIT_CHUNK_MS = 15L
        private const val MAX_PTS_GAP_WAIT_US = 1_500_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val persistExecutor = Executors.newSingleThreadExecutor()

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density + 0.5f).toInt()
    private fun bg(fill: String, radiusDp: Int, stroke: String? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(fill))
            cornerRadius = dp(radiusDp).toFloat()
            if (stroke != null) setStroke(dp(1), Color.parseColor(stroke))
        }

    val rootView: LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.parseColor("#0B0F19"))
        visibility = View.GONE
        isClickable = true
        isFocusable = true
    }

    private var currentAnime: DownloadedAnime? = null
    private var activeDubSlug: String = ""
    private var activeEp: DownloadedEpisode? = null
    private var autoNext = true
    private var autoSkipOp = false
    private var opSkippedThisEp = false
    private var isFullscreen = false
    private var isPipHidden = false
    private var hudVisible = true
    private var userSeeking = false

    private val surfaceLock = Object()
    @Volatile
    private var activeSurface: Surface? = null
    private var activeSession: NativePlaybackSession? = null
    private var openSessionSeq = 0L

    private var lastShownDurSec = -1
    private var lastShownCurSec = -1
    private var hasAudioFocus = false
    private var isDucked = false
    private var pausedByTransientFocusLoss = false
    private var previousVolumeControlStream = AudioManager.USE_DEFAULT_STREAM_TYPE

    private val titleTv = TextView(activity)
    private val subtitleTv = TextView(activity)
    private val videoHost: FrameLayout = FrameLayout(activity).apply {
        setBackgroundColor(Color.BLACK)
    }
    private val surfaceView: SurfaceView = SurfaceView(activity).apply {
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.CENTER
        )
    }
    private val hudOverlay = LinearLayout(activity)
    private val playPauseBtn = TextView(activity)
    private val timeCurTv = TextView(activity)
    private val timeDurTv = TextView(activity)
    private val seekBar = SeekBar(activity)
    private val fsBtn = TextView(activity)
    private val startOverChip = TextView(activity)
    private val skipOpFloatingBtn = TextView(activity)

    private val contentHost = LinearLayout(activity)
    private val epScroll = ScrollView(activity).apply { isFillViewport = true }
    private val leftCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val rightCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val controlsRow = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val dubRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
    private val epListContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val autoNextBtn = TextView(activity)
    private val autoSkipBtn = TextView(activity)
    private val prevBtn = TextView(activity)
    private val nextBtn = TextView(activity)

    private var fsSavedParent: ViewGroup? = null
    private var fsSavedIndex = -1
    private var fsSavedLp: ViewGroup.LayoutParams? = null
    private var fsOverlay: FrameLayout? = null
    private var lastSaveMs = 0L
    private val audioManager: AudioManager? =
        activity.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        handler.post {
            Log.i(TAG, "AudioFocus changed=$change")
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> {
                    hasAudioFocus = false
                    pausedByTransientFocusLoss = false
                    pauseSession()
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    if (isPlaying()) {
                        pausedByTransientFocusLoss = true
                        pauseSession()
                    }
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    isDucked = true
                    activeSession?.applyVolume(0.25f)
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    hasAudioFocus = true
                    isDucked = false
                    activeSession?.applyVolume(1f)
                    if (pausedByTransientFocusLoss && isShown) {
                        pausedByTransientFocusLoss = false
                        resumeSession()
                    }
                }
            }
        }
    }

    private fun requestPlaybackAudioFocus(): Int {
        if (hasAudioFocus) {
            return AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        val am = audioManager ?: return AudioManager.AUDIOFOCUS_REQUEST_FAILED
        return try {
            val res = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build()
                    )
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener(audioFocusListener)
                    .build()
                    .also { audioFocusRequest = it }
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    audioFocusListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN
                )
            }
            hasAudioFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val muted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.isStreamMute(AudioManager.STREAM_MUSIC)
            } else false
            Log.i(TAG, "requestAudioFocus result=$res streamMusic=$curVol/$maxVol muted=$muted")
            res
        } catch (t: Throwable) {
            Log.w(TAG, "requestAudioFocus err=${t.message}")
            AudioManager.AUDIOFOCUS_REQUEST_FAILED
        }
    }

    private fun abandonPlaybackAudioFocus() {
        if (!hasAudioFocus && audioFocusRequest == null) return
        val am = audioManager
        try {
            if (am != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
                } else {
                    @Suppress("DEPRECATION")
                    am.abandonAudioFocus(audioFocusListener)
                }
            }
        } catch (_: Throwable) {}
        hasAudioFocus = false
        isDucked = false
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isShown) return
            updatePlaybackTick()
            handler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    val isShown: Boolean get() = rootView.visibility == View.VISIBLE

    fun isPlaying(): Boolean {
        val s = activeSession ?: return false
        return !s.stopRequested.get() && !s.isPaused
    }

    fun getVideoHostView(): View = videoHost

    init {
        buildHeader()
        buildVideoArea()
        buildControlsBar()
        contentHost.setPadding(dp(12), dp(8), dp(12), dp(12))
        rootView.addView(
            contentHost,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
    }

    private fun buildHeader() {
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#111624"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        val backBtn = makeChip(I18n.tr("← Назад", "← Back"), "#1A2236", "#DCE6FA") {
            close()
        }
        val textCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
                marginEnd = dp(8)
            }
        }
        titleTv.apply {
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F0F6FF"))
            maxLines = 1
        }
        subtitleTv.apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#7DD3FC"))
            maxLines = 1
        }
        textCol.addView(titleTv)
        textCol.addView(subtitleTv)

        val pipBtn = makeChip("⧉ PiP", "#142C3A", "#00E5FF") {
            onRequestPip()
        }
        bar.addView(backBtn)
        bar.addView(textCol)
        bar.addView(pipBtn)
        rootView.addView(bar)
    }

    private fun buildVideoArea() {
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                val surf = holder.surface
                Log.i(TAG, "surfaceCreated valid=${surf?.isValid}")
                synchronized(surfaceLock) {
                    activeSurface = if (surf != null && surf.isValid) surf else null
                    surfaceLock.notifyAll()
                }
                activeSession?.onSurfaceAvailable(surf)
                updateSurfaceAspectRatio()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                updateSurfaceAspectRatio()
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                Log.i(TAG, "surfaceDestroyed")
                synchronized(surfaceLock) {
                    activeSurface = null
                    surfaceLock.notifyAll()
                }
                activeSession?.onSurfaceLost()
            }
        })
        videoHost.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if ((r - l) != (or - ol) || (b - t) != (ob - ot)) {
                updateSurfaceAspectRatio()
            }
        }
        videoHost.addView(surfaceView)

        hudOverlay.apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#66000000"))
            gravity = Gravity.BOTTOM
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Top badges inside video HUD
        val topStrip = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                gravity = Gravity.TOP
            }
        }
        startOverChip.apply {
            text = I18n.tr("↺ Сначала", "↺ Start over")
            textSize = 12f
            setTextColor(Color.parseColor("#A0F8FF"))
            background = bg("#CC142C3A", 6, "#00E5FF")
            setPadding(dp(10), dp(5), dp(10), dp(5))
            visibility = View.GONE
            setOnClickListener {
                seekToSec(0)
                startOverChip.visibility = View.GONE
            }
        }
        topStrip.addView(startOverChip)
        hudOverlay.addView(topStrip)

        // Center transport buttons
        val centerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
        }
        val rwBtn = makeHudBtn("−10с") { seekDelta(-10) }
        playPauseBtn.apply {
            text = "❚❚"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = bg("#B30E7490", 999, "#00E5FF")
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(10), dp(18), dp(10))
            setOnClickListener { togglePlayPause() }
        }
        val ffBtn = makeHudBtn("+10с") { seekDelta(10) }
        val opBtn = makeHudBtn("+85с OP") { skipOpening() }
        centerRow.addView(rwBtn, mEnd(dp(10)))
        centerRow.addView(playPauseBtn, mEnd(dp(10)))
        centerRow.addView(ffBtn, mEnd(dp(10)))
        centerRow.addView(opBtn)
        hudOverlay.addView(centerRow)

        // Bottom seekbar strip
        val seekRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        timeCurTv.apply {
            text = "00:00"
            textSize = 11.5f
            setTextColor(Color.WHITE)
        }
        timeDurTv.apply {
            text = "00:00"
            textSize = 11.5f
            setTextColor(Color.parseColor("#CBD5E1"))
        }
        seekBar.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(6)
                marginEnd = dp(6)
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val sec = progress / 1000
                        timeCurTv.text = DownloadManager.formatMmSs(sec)
                        lastShownCurSec = sec
                    }
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {
                    userSeeking = true
                }

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    userSeeking = false
                    sb?.let {
                        seekToMs(it.progress)
                        persistCurrentProgress(false, true)
                    }
                }
            })
        }
        fsBtn.apply {
            text = "⛶"
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(dp(8), dp(2), dp(4), dp(2))
            setOnClickListener { setFullscreen(!isFullscreen) }
        }
        seekRow.addView(timeCurTv)
        seekRow.addView(seekBar)
        seekRow.addView(timeDurTv)
        seekRow.addView(fsBtn)
        hudOverlay.addView(seekRow)

        skipOpFloatingBtn.apply {
            text = I18n.tr("Пропустить OP", "Skip OP")
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#A0F8FF"))
            background = bg("#E6102A3A", 8, "#00E5FF")
            setPadding(dp(12), dp(7), dp(12), dp(7))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply { setMargins(0, 0, dp(14), dp(54)) }
            setOnClickListener { skipOpening() }
        }

        videoHost.addView(hudOverlay)
        videoHost.addView(skipOpFloatingBtn)
        videoHost.setOnClickListener {
            if (isPipHidden) return@setOnClickListener
            hudVisible = !hudVisible
            hudOverlay.visibility = if (hudVisible) View.VISIBLE else View.GONE
            if (hudVisible) {
                lastShownCurSec = -1
                updatePlaybackTick()
            }
        }
    }

    private fun updateSurfaceAspectRatio() {
        val hostW = videoHost.width
        val hostH = videoHost.height
        val s = activeSession
        val vw = s?.videoWidth ?: 0
        val vh = s?.videoHeight ?: 0
        if (hostW <= 0 || hostH <= 0 || vw <= 0 || vh <= 0) return
        val videoAspect = vw.toFloat() / vh.toFloat()
        val hostAspect = hostW.toFloat() / hostH.toFloat()
        val targetW: Int
        val targetH: Int
        if (videoAspect > hostAspect) {
            targetW = hostW
            targetH = (hostW / videoAspect).toInt().coerceAtLeast(1)
        } else {
            targetH = hostH
            targetW = (hostH * videoAspect).toInt().coerceAtLeast(1)
        }
        val lp = surfaceView.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.width != targetW || lp.height != targetH || lp.gravity != Gravity.CENTER) {
            lp.width = targetW
            lp.height = targetH
            lp.gravity = Gravity.CENTER
            surfaceView.layoutParams = lp
        }
    }

    private fun stopActiveSession() {
        val old = activeSession
        activeSession = null
        surfaceView.keepScreenOn = false
        old?.stop()
    }

    private fun pauseSession() {
        val s = activeSession ?: return
        s.pause()
        surfaceView.keepScreenOn = false
        playPauseBtn.text = "▶"
    }

    private fun resumeSession() {
        val s = activeSession ?: return
        requestPlaybackAudioFocus()
        s.resume()
        surfaceView.keepScreenOn = true
        playPauseBtn.text = "❚❚"
    }

    private fun seekToMs(posMs: Int) {
        val s = activeSession ?: return
        val dur = s.durationMs
        val target = if (dur > 0) posMs.coerceIn(0, dur) else posMs.coerceAtLeast(0)
        s.seekTo(target)
        lastShownCurSec = -1
    }

    private inner class NativePlaybackSession(
        val seq: Long,
        val file: File,
        val compressed: Boolean,
        private val initialPosMs: Int
    ) {
        val openStartedMs = SystemClock.elapsedRealtime()
        val stopRequested = AtomicBoolean(false)
        val seekGen = AtomicInteger(0)
        val seekTargetUs = AtomicLong(if (initialPosMs > 3000) initialPosMs.toLong() * 1000L else 0L)
        val stateLock = Object()

        @Volatile
        var durationMs: Int = 0
        @Volatile
        var currentPosMs: Int = initialPosMs.coerceAtLeast(0)
        @Volatile
        var videoWidth: Int = 0
        @Volatile
        var videoHeight: Int = 0
        @Volatile
        var isPaused: Boolean = false
        @Volatile
        var hasAudio: Boolean = false

        @Volatile
        private var audioTrackRef: AudioTrack? = null
        @Volatile
        private var audioSampleRate: Int = 44100
        @Volatile
        private var audioClockAnchorPtsUs: Long = -1L
        @Volatile
        private var audioClockAnchorFrames: Long = 0L
        @Volatile
        private var audioAnchorHeadPos: Long = 0L
        @Volatile
        private var audioFramesWritten: Long = 0L
        @Volatile
        private var videoSurfaceSwapped: Surface? = null
        @Volatile
        private var surfaceLostFlag: Boolean = false
        @Volatile
        private var audioEosReached: Boolean = false
        @Volatile
        private var videoEosReached: Boolean = false
        @Volatile
        private var completionEmitted: Boolean = false
        @Volatile
        private var currentVolume: Float = if (isDucked) 0.25f else 1f

        private var audioThread: Thread? = null
        private var videoThread: Thread? = null

        fun start() {
            if (!file.exists() || file.length() <= 0L) {
                Log.e(TAG, "File missing or empty path=${file.absolutePath} exists=${file.exists()} size=${file.length()}")
                handler.post {
                    if (seq != openSessionSeq) return@post
                    subtitleTv.text = I18n.tr("Файл серии не найден", "Episode file not found")
                    playPauseBtn.text = "▶"
                }
                return
            }

            // Probe container tracks once so we know immediately whether audio/video exist.
            val probeEx = MediaExtractor()
            var vTrack = -1
            var aTrack = -1
            var vDurUs = 0L
            var aDurUs = 0L
            val trackSummary = ArrayList<String>()
            try {
                probeEx.setDataSource(file.absolutePath)
                for (i in 0 until probeEx.trackCount) {
                    val fmt = probeEx.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: "unknown"
                    val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
                    if (mime.startsWith("video/") && vTrack < 0) {
                        vTrack = i
                        vDurUs = durUs
                        val w = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else 0
                        val h = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
                        if (w > 0 && h > 0) {
                            videoWidth = w
                            videoHeight = h
                        }
                        val fps = if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                            try { fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toString() }
                            catch (_: Throwable) {
                                try { fmt.getFloat(MediaFormat.KEY_FRAME_RATE).toString() } catch (_: Throwable) { "?" }
                            }
                        } else "?"
                        trackSummary.add("#$i:$mime ${w}x${h}@${fps}fps")
                    } else if (mime.startsWith("audio/") && aTrack < 0) {
                        aTrack = i
                        aDurUs = durUs
                        val sr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else -1
                        val ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else -1
                        val hasCsd0 = fmt.containsKey("csd-0")
                        trackSummary.add("#$i:$mime ${sr}Hz/${ch}ch/csd0=$hasCsd0")
                    } else {
                        trackSummary.add("#$i:$mime")
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Probe failed file=${file.absolutePath} err=${t.message}", t)
                handler.post {
                    if (seq != openSessionSeq) return@post
                    subtitleTv.text = I18n.tr("Ошибка открытия файла", "Failed to open file")
                    playPauseBtn.text = "▶"
                }
                return
            } finally {
                try { probeEx.release() } catch (_: Throwable) {}
            }

            hasAudio = aTrack >= 0
            audioEosReached = !hasAudio
            durationMs = (maxOf(vDurUs, aDurUs) / 1000L).toInt().coerceAtLeast(0)
            Log.i(
                TAG,
                "Open backend=MediaCodec+AudioTrack+SurfaceView file=${file.absolutePath} sizeBytes=${file.length()} " +
                    "compressed=$compressed durMs=$durationMs initialPosMs=$initialPosMs tracks=[${trackSummary.joinToString(", ")}]"
            )

            handler.post {
                if (seq != openSessionSeq) return@post
                if (durationMs > 0) {
                    val durSec = durationMs / 1000
                    seekBar.max = durationMs
                    timeDurTv.text = DownloadManager.formatMmSs(durSec)
                    lastShownDurSec = durSec
                }
                updateSurfaceAspectRatio()
                playPauseBtn.text = "❚❚"
                surfaceView.keepScreenOn = true
                if (initialPosMs > 3000 && (durationMs <= 0 || initialPosMs < durationMs - 5000)) {
                    startOverChip.visibility = View.VISIBLE
                }
            }

            if (hasAudio) {
                val at = Thread({ runAudioLoop(aTrack) }, "OfflineAudio-$seq").apply {
                    priority = Thread.MAX_PRIORITY - 1
                }
                audioThread = at
                at.start()
            }
            if (vTrack >= 0) {
                val vt = Thread({ runVideoLoop(vTrack) }, "OfflineVideo-$seq").apply {
                    priority = Thread.NORM_PRIORITY + 2
                }
                videoThread = vt
                vt.start()
            } else {
                videoEosReached = true
            }
        }

        fun pause() {
            synchronized(stateLock) {
                isPaused = true
                try {
                    audioTrackRef?.let {
                        if (it.playState == AudioTrack.PLAYSTATE_PLAYING) it.pause()
                    }
                } catch (_: Throwable) {}
                stateLock.notifyAll()
            }
        }

        fun resume() {
            synchronized(stateLock) {
                isPaused = false
                try {
                    audioTrackRef?.let {
                        if (it.playState != AudioTrack.PLAYSTATE_PLAYING) it.play()
                    }
                } catch (_: Throwable) {}
                stateLock.notifyAll()
            }
        }

        fun seekTo(targetMs: Int) {
            val safeMs = if (durationMs > 0) targetMs.coerceIn(0, durationMs) else targetMs.coerceAtLeast(0)
            synchronized(stateLock) {
                seekTargetUs.set(safeMs.toLong() * 1000L)
                currentPosMs = safeMs
                audioClockAnchorPtsUs = -1L
                audioEosReached = !hasAudio
                videoEosReached = false
                completionEmitted = false
                seekGen.incrementAndGet()
                stateLock.notifyAll()
            }
        }

        fun applyVolume(vol: Float) {
            currentVolume = vol.coerceIn(0f, 1f)
            try {
                audioTrackRef?.setVolume(currentVolume)
            } catch (_: Throwable) {}
        }

        fun onSurfaceAvailable(surface: Surface?) {
            if (surface != null && surface.isValid) {
                synchronized(stateLock) {
                    videoSurfaceSwapped = surface
                    surfaceLostFlag = false
                    stateLock.notifyAll()
                }
            }
        }

        fun onSurfaceLost() {
            synchronized(stateLock) {
                surfaceLostFlag = true
                videoSurfaceSwapped = null
                stateLock.notifyAll()
            }
        }

        fun stop() {
            stopRequested.set(true)
            synchronized(stateLock) {
                stateLock.notifyAll()
            }
            synchronized(surfaceLock) {
                surfaceLock.notifyAll()
            }
            audioThread?.interrupt()
            videoThread?.interrupt()
            audioThread = null
            videoThread = null
        }

        private fun resetAudioClock() {
            audioClockAnchorPtsUs = -1L
            audioClockAnchorFrames = 0L
            audioAnchorHeadPos = 0L
            audioFramesWritten = 0L
        }

        private fun currentAudioClockUs(): Long {
            val anchorPts = audioClockAnchorPtsUs
            if (anchorPts < 0L) return -1L
            val sr = audioSampleRate.coerceAtLeast(8000)
            val writtenDelta = (audioFramesWritten - audioClockAnchorFrames).coerceAtLeast(0L)
            val track = audioTrackRef
            val playedFrames = if (track != null && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                try {
                    val head = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    val headDelta = (head - audioAnchorHeadPos).coerceAtLeast(0L)
                    if (headDelta <= writtenDelta + sr) headDelta else writtenDelta
                } catch (_: Throwable) {
                    writtenDelta
                }
            } else {
                writtenDelta
            }
            return anchorPts + (playedFrames * 1_000_000L) / sr
        }

        private fun createAndStartAudioTrack(sampleRate: Int, channelCount: Int): AudioTrack {
            val safeSr = sampleRate.coerceIn(8000, 192000)
            val safeCh = channelCount.coerceIn(1, 6)
            val chMask = when (safeCh) {
                1 -> AudioFormat.CHANNEL_OUT_MONO
                6 -> AudioFormat.CHANNEL_OUT_5POINT1
                else -> AudioFormat.CHANNEL_OUT_STEREO
            }
            val minBuf = AudioTrack.getMinBufferSize(safeSr, chMask, AudioFormat.ENCODING_PCM_16BIT)
                .coerceAtLeast(4096)
            val bytesPerFrame = safeCh * 2
            val bufSize = maxOf(minBuf * 4, (safeSr * bytesPerFrame) / 5) // >= ~200 ms buffer

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(safeSr)
                        .setChannelMask(chMask)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bufSize)
                .build()

            track.setVolume(currentVolume)
            if (!isPaused) {
                track.play()
            }
            audioSampleRate = safeSr
            resetAudioClock()
            audioTrackRef = track
            val elapsedMs = SystemClock.elapsedRealtime() - openStartedMs
            Log.i(
                TAG,
                "AudioTrack created sessionId=${track.audioSessionId} sr=$safeSr ch=$safeCh bufBytes=$bufSize " +
                    "vol=$currentVolume playState=${track.playState} (+${elapsedMs}ms)"
            )
            return track
        }

        private fun splitAdtsOrRaw(data: ByteArray, size: Int): List<Pair<Int, Int>> {
            if (size >= 7 &&
                (data[0].toInt() and 0xFF) == 0xFF &&
                (data[1].toInt() and 0xF6) == 0xF0
            ) {
                val out = ArrayList<Pair<Int, Int>>(8)
                var off = 0
                while (off + 7 <= size &&
                    (data[off].toInt() and 0xFF) == 0xFF &&
                    (data[off + 1].toInt() and 0xF6) == 0xF0
                ) {
                    val protectionAbsent = data[off + 1].toInt() and 0x01
                    val hdrLen = if (protectionAbsent == 1) 7 else 9
                    val frameLen = ((data[off + 3].toInt() and 0x03) shl 11) or
                        ((data[off + 4].toInt() and 0xFF) shl 3) or
                        ((data[off + 5].toInt() and 0xE0) ushr 5)
                    if (frameLen <= hdrLen || off + frameLen > size) break
                    out.add((off + hdrLen) to (frameLen - hdrLen))
                    off += frameLen
                }
                if (out.isNotEmpty()) return out
            }
            return listOf(0 to size)
        }

        private fun bytesHeadHex(data: ByteArray, size: Int, maxLen: Int = 8): String {
            val n = minOf(size, maxLen)
            val sb = StringBuilder(n * 3)
            for (i in 0 until n) {
                if (i > 0) sb.append(' ')
                sb.append(String.format("%02x", data[i].toInt() and 0xFF))
            }
            return sb.toString()
        }

        private fun runAudioLoop(trackIndex: Int) {
            val extractor = MediaExtractor()
            var codec: MediaCodec? = null
            var track: AudioTrack? = null
            try {
                extractor.setDataSource(file.absolutePath)
                extractor.selectTrack(trackIndex)
                val fmt = extractor.getTrackFormat(trackIndex)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: return
                var curSr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
                var curCh = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
                var bytesPerFrame = curCh.coerceIn(1, 6) * 2
                val frameDurUs = (1024L * 1_000_000L) / curSr.coerceAtLeast(8000)

                codec = MediaCodec.createDecoderByType(mime)
                codec.configure(fmt, null, null, 0)
                codec.start()
                Log.i(TAG, "Audio decoder started codec=${codec.name} mime=$mime sr=$curSr ch=$curCh")

                track = createAndStartAudioTrack(curSr, curCh)

                var skipBeforeUs = seekTargetUs.get()
                if (skipBeforeUs > 0L) {
                    extractor.seekTo(skipBeforeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                }

                var lastSeekGen = seekGen.get()
                var inputDone = false
                var outputDone = false
                val info = MediaCodec.BufferInfo()
                var inBuf = ByteArray(64 * 1024)
                var inByteBuf = java.nio.ByteBuffer.wrap(inBuf)
                var pcmBuf = ByteArray(16384)
                var loggedFirstPcm = false
                var pktLogCount = 0
                var dqOutLogCount = 0
                var nextAudioPtsUs = -1L

                fun drainOutput(timeoutUs: Long) {
                    val activeCodec = codec ?: return
                    var firstCall = true
                    while (!stopRequested.get() && seekGen.get() == lastSeekGen && !isPaused) {
                        val tOut = if (firstCall) timeoutUs else 0L
                        firstCall = false
                        val outIdx = activeCodec.dequeueOutputBuffer(info, tOut)
                        if (dqOutLogCount < 10) {
                            dqOutLogCount++
                            Log.i(
                                TAG,
                                "audioDQout#$dqOutLogCount ret=$outIdx size=${if (outIdx >= 0) info.size else 0} " +
                                    "ptsUs=${if (outIdx >= 0) info.presentationTimeUs else -1} flags=${if (outIdx >= 0) info.flags else 0}"
                            )
                        }
                        when {
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val outFmt = activeCodec.outputFormat
                                val newSr = if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else curSr
                                val newCh = if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else curCh
                                if (newSr != curSr || newCh != curCh) {
                                    Log.i(TAG, "Audio output format changed sr=$curSr->$newSr ch=$curCh->$newCh")
                                    curSr = newSr
                                    curCh = newCh
                                    bytesPerFrame = curCh.coerceIn(1, 6) * 2
                                    try { track?.stop(); track?.release() } catch (_: Throwable) {}
                                    track = createAndStartAudioTrack(curSr, curCh)
                                }
                            }
                            outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                            outIdx >= 0 -> {
                                val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                                if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                    val ptsUs = info.presentationTimeUs.coerceAtLeast(0L)
                                    if (skipBeforeUs > 0L && ptsUs < skipBeforeUs - 20_000L && !isEos) {
                                        // Fast-skip decoded audio frames before seek target.
                                    } else {
                                        skipBeforeUs = 0L
                                        val ob = activeCodec.getOutputBuffer(outIdx)
                                        val t = track
                                        if (ob != null && t != null) {
                                            if (pcmBuf.size < info.size) {
                                                pcmBuf = ByteArray(info.size)
                                            }
                                            ob.position(info.offset)
                                            ob.limit(info.offset + info.size)
                                            ob.get(pcmBuf, 0, info.size)

                                            if (audioClockAnchorPtsUs < 0L) {
                                                audioClockAnchorPtsUs = ptsUs
                                                audioClockAnchorFrames = audioFramesWritten
                                                audioAnchorHeadPos = try {
                                                    t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                                                } catch (_: Throwable) { 0L }
                                            }

                                            if (!loggedFirstPcm) {
                                                loggedFirstPcm = true
                                                val elapsedMs = SystemClock.elapsedRealtime() - openStartedMs
                                                Log.i(TAG, "firstAudioPcm ptsMs=${ptsUs / 1000} bytes=${info.size} (+${elapsedMs}ms)")
                                            }

                                            var writtenTotal = 0
                                            while (writtenTotal < info.size && !stopRequested.get() && seekGen.get() == lastSeekGen && !isPaused) {
                                                val n = t.write(
                                                    pcmBuf,
                                                    writtenTotal,
                                                    info.size - writtenTotal,
                                                    AudioTrack.WRITE_BLOCKING
                                                )
                                                if (n <= 0) break
                                                writtenTotal += n
                                                audioFramesWritten += (n / bytesPerFrame.coerceAtLeast(2)).toLong()
                                            }
                                            val clockUs = currentAudioClockUs()
                                            if (clockUs >= 0L) {
                                                currentPosMs = (clockUs / 1000L).toInt().coerceAtLeast(0)
                                            }
                                        }
                                    }
                                }
                                activeCodec.releaseOutputBuffer(outIdx, false)
                                if (isEos) {
                                    outputDone = true
                                    audioEosReached = true
                                    checkCompletion()
                                    return
                                }
                            }
                            else -> return
                        }
                    }
                }

                while (!stopRequested.get()) {
                    val curGen = seekGen.get()
                    if (curGen != lastSeekGen) {
                        lastSeekGen = curGen
                        val targetUs = seekTargetUs.get().coerceAtLeast(0L)
                        skipBeforeUs = targetUs
                        nextAudioPtsUs = -1L
                        inputDone = false
                        outputDone = false
                        try { codec.flush() } catch (_: Throwable) {}
                        try {
                            track?.let {
                                if (it.playState == AudioTrack.PLAYSTATE_PLAYING) it.pause()
                                it.flush()
                                if (!isPaused) it.play()
                            }
                        } catch (_: Throwable) {}
                        resetAudioClock()
                        extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    }

                    if (isPaused || outputDone) {
                        synchronized(stateLock) {
                            if (!stopRequested.get() && (isPaused || outputDone) && seekGen.get() == lastSeekGen) {
                                try {
                                    track?.let {
                                        if (isPaused && it.playState == AudioTrack.PLAYSTATE_PLAYING) it.pause()
                                    }
                                } catch (_: Throwable) {}
                                try { stateLock.wait(25L) } catch (_: InterruptedException) { return }
                            }
                        }
                        if (!isPaused && !stopRequested.get()) {
                            try {
                                track?.let {
                                    if (it.playState != AudioTrack.PLAYSTATE_PLAYING) it.play()
                                }
                            } catch (_: Throwable) {}
                        }
                        continue
                    }

                    if (!inputDone) {
                        inByteBuf.clear()
                        val sz = extractor.readSampleData(inByteBuf, 0)
                        if (sz < 0) {
                            val inIdx = codec.dequeueInputBuffer(10_000L)
                            if (inIdx >= 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            }
                            drainOutput(10_000L)
                        } else {
                            val rawPtsUs = extractor.sampleTime.coerceAtLeast(0L)
                            if (nextAudioPtsUs < 0L || kotlin.math.abs(rawPtsUs - nextAudioPtsUs) > 500_000L) {
                                nextAudioPtsUs = rawPtsUs
                            }
                            val frames = splitAdtsOrRaw(inBuf, sz)
                            if (pktLogCount < 10) {
                                pktLogCount++
                                Log.i(
                                    TAG,
                                    "audioPkt#$pktLogCount ptsUs=$rawPtsUs size=$sz head=[${bytesHeadHex(inBuf, sz)}] adtsFrames=${frames.size}"
                                )
                            }
                            for ((off, len) in frames) {
                                if (stopRequested.get() || seekGen.get() != lastSeekGen || isPaused) break
                                var queued = false
                                while (!queued && !stopRequested.get() && seekGen.get() == lastSeekGen && !isPaused) {
                                    val inIdx = codec.dequeueInputBuffer(10_000L)
                                    if (inIdx >= 0) {
                                        val ib = codec.getInputBuffer(inIdx)
                                        if (ib != null) {
                                            ib.clear()
                                            ib.put(inBuf, off, len)
                                            codec.queueInputBuffer(inIdx, 0, len, nextAudioPtsUs, 0)
                                            nextAudioPtsUs += frameDurUs
                                        }
                                        queued = true
                                    }
                                    // Always drain output continuously so multi-ADTS packets never stall the decoder.
                                    drainOutput(if (queued) 2_000L else 5_000L)
                                }
                            }
                            extractor.advance()
                        }
                    } else {
                        drainOutput(10_000L)
                    }
                }
            } catch (t: Throwable) {
                if (!stopRequested.get()) {
                    Log.e(TAG, "Audio loop err=${t.message}", t)
                }
                audioEosReached = true
                checkCompletion()
            } finally {
                audioTrackRef = null
                try { track?.pause(); track?.flush(); track?.stop(); track?.release() } catch (_: Throwable) {}
                try { codec?.stop(); codec?.release() } catch (_: Throwable) {}
                try { extractor.release() } catch (_: Throwable) {}
            }
        }

        private fun createVideoDecoder(mime: String, fmt: MediaFormat, surface: Surface): MediaCodec {
            try {
                val c = MediaCodec.createDecoderByType(mime)
                c.configure(fmt, surface, null, 0)
                c.start()
                return c
            } catch (hwErr: Throwable) {
                Log.w(TAG, "Default video decoder failed mime=$mime err=${hwErr.message} — trying fallback")
            }
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            var lastErr: Throwable? = null
            for (info in list.codecInfos) {
                if (info.isEncoder) continue
                if (!info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) continue
                try {
                    val c = MediaCodec.createByCodecName(info.name)
                    c.configure(fmt, surface, null, 0)
                    c.start()
                    Log.i(TAG, "Fallback video decoder started codec=${info.name}")
                    return c
                } catch (e: Throwable) {
                    lastErr = e
                }
            }
            throw (lastErr ?: IllegalStateException("No video decoder available for $mime"))
        }

        private fun runVideoLoop(trackIndex: Int) {
            val extractor = MediaExtractor()
            var codec: MediaCodec? = null
            try {
                extractor.setDataSource(file.absolutePath)
                extractor.selectTrack(trackIndex)
                val fmt = extractor.getTrackFormat(trackIndex)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: return

                // Wait for a valid SurfaceView Surface before configuring video decoder.
                var surf: Surface? = null
                while (!stopRequested.get()) {
                    synchronized(surfaceLock) {
                        val candidate = activeSurface
                        if (candidate != null && candidate.isValid) {
                            surf = candidate
                        } else {
                            try { surfaceLock.wait(25L) } catch (_: InterruptedException) { return }
                        }
                    }
                    if (surf != null) break
                }
                val initialSurface = surf ?: return

                codec = createVideoDecoder(mime, fmt, initialSurface)
                val nominalFps = if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                    try {
                        fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble()
                    } catch (_: Throwable) {
                        try { fmt.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble() } catch (_: Throwable) { 23.976 }
                    }
                } else 23.976
                val frameDurUs = if (nominalFps in 10.0..120.0) (1_000_000.0 / nominalFps).toLong() else 41_708L
                Log.i(TAG, "Video decoder started codec=${codec.name} mime=$mime size=${videoWidth}x${videoHeight} frameDurUs=$frameDurUs")

                var skipBeforeUs = seekTargetUs.get()
                if (skipBeforeUs > 0L) {
                    extractor.seekTo(skipBeforeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                }

                var lastSeekGen = seekGen.get()
                var inputDone = false
                var outputDone = false
                val info = MediaCodec.BufferInfo()
                var loggedFirstFrame = false
                var droppedFrames = 0
                var lastDropLogMs = SystemClock.elapsedRealtime()
                var wallBasePtsUs = -1L
                var wallBaseNs = 0L
                var smoothedPtsUs = -1L
                var lastRawPtsUs = -1L

                while (!stopRequested.get()) {
                    val curGen = seekGen.get()
                    if (curGen != lastSeekGen) {
                        lastSeekGen = curGen
                        val targetUs = seekTargetUs.get().coerceAtLeast(0L)
                        skipBeforeUs = targetUs
                        inputDone = false
                        outputDone = false
                        wallBasePtsUs = -1L
                        smoothedPtsUs = -1L
                        lastRawPtsUs = -1L
                        try { codec.flush() } catch (_: Throwable) {}
                        extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    }

                    // Handle fullscreen/PiP surface transitions cleanly.
                    val swapped = synchronized(stateLock) {
                        val s = videoSurfaceSwapped
                        videoSurfaceSwapped = null
                        s
                    }
                    if (swapped != null && swapped.isValid) {
                        try {
                            codec.setOutputSurface(swapped)
                        } catch (t: Throwable) {
                            Log.w(TAG, "setOutputSurface err=${t.message}")
                        }
                    }

                    if (surfaceLostFlag || isPaused || outputDone) {
                        synchronized(stateLock) {
                            if (!stopRequested.get() && (surfaceLostFlag || isPaused || outputDone) && seekGen.get() == lastSeekGen) {
                                try { stateLock.wait(25L) } catch (_: InterruptedException) { return }
                            }
                        }
                        if (!isPaused && wallBasePtsUs >= 0L) {
                            wallBaseNs = System.nanoTime() - ((currentPosMs.toLong() * 1000L - wallBasePtsUs).coerceAtLeast(0L) * 1000L)
                        }
                        continue
                    }

                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(10_000L)
                        if (inIdx >= 0) {
                            val ib = codec.getInputBuffer(inIdx)
                            if (ib != null) {
                                ib.clear()
                                val sz = extractor.readSampleData(ib, 0)
                                if (sz < 0) {
                                    codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                                    codec.queueInputBuffer(inIdx, 0, sz, ptsUs, 0)
                                    extractor.advance()
                                }
                            }
                        }
                    }

                    val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outFmt = codec.outputFormat
                            val w = if (outFmt.containsKey(MediaFormat.KEY_WIDTH)) outFmt.getInteger(MediaFormat.KEY_WIDTH) else videoWidth
                            val h = if (outFmt.containsKey(MediaFormat.KEY_HEIGHT)) outFmt.getInteger(MediaFormat.KEY_HEIGHT) else videoHeight
                            if (w > 0 && h > 0 && (w != videoWidth || h != videoHeight)) {
                                videoWidth = w
                                videoHeight = h
                                handler.post {
                                    if (seq == openSessionSeq) updateSurfaceAspectRatio()
                                }
                            }
                        }
                        outIdx >= 0 -> {
                            val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            val rawPtsUs = info.presentationTimeUs.coerceAtLeast(0L)
                            var renderFrame = info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0

                            if (renderFrame && skipBeforeUs > 0L && rawPtsUs < skipBeforeUs - 40_000L && !isEos) {
                                renderFrame = false
                            } else if (renderFrame) {
                                if (skipBeforeUs > 0L) {
                                    smoothedPtsUs = -1L
                                    lastRawPtsUs = -1L
                                }
                                skipBeforeUs = 0L
                            }

                            // Smooth clamped/stair-stepped B-frame PTS from older remuxed MP4 files.
                            val ptsUs = if (renderFrame) {
                                val nextPts = if (smoothedPtsUs < 0L) {
                                    rawPtsUs
                                } else {
                                    val expectedUs = smoothedPtsUs + frameDurUs
                                    when {
                                        rawPtsUs <= lastRawPtsUs + 2_000L -> expectedUs
                                        kotlin.math.abs(rawPtsUs - expectedUs) <= 250_000L ->
                                            expectedUs + ((rawPtsUs - expectedUs) / 4L)
                                        else -> rawPtsUs
                                    }
                                }
                                smoothedPtsUs = nextPts
                                lastRawPtsUs = rawPtsUs
                                nextPts
                            } else {
                                rawPtsUs
                            }

                            if (renderFrame && !surfaceLostFlag) {
                                var waitAborted = false
                                while (!stopRequested.get() && !isPaused && !surfaceLostFlag && seekGen.get() == lastSeekGen) {
                                    val masterUs = if (hasAudio) {
                                        val ac = currentAudioClockUs()
                                        if (ac >= 0L) ac else {
                                            if (wallBasePtsUs < 0L) {
                                                wallBasePtsUs = ptsUs
                                                wallBaseNs = System.nanoTime()
                                            }
                                            wallBasePtsUs + (System.nanoTime() - wallBaseNs) / 1000L
                                        }
                                    } else {
                                        if (wallBasePtsUs < 0L) {
                                            wallBasePtsUs = ptsUs
                                            wallBaseNs = System.nanoTime()
                                        }
                                        wallBasePtsUs + (System.nanoTime() - wallBaseNs) / 1000L
                                    }

                                    val diffUs = ptsUs - masterUs
                                    if (diffUs > MAX_PTS_GAP_WAIT_US) {
                                        // Prevent stalling on a large container PTS jump.
                                        break
                                    }
                                    if (diffUs > VIDEO_EARLY_WAIT_US) {
                                        val sleepMs = (diffUs / 1000L).coerceIn(1L, MAX_WAIT_CHUNK_MS)
                                        synchronized(stateLock) {
                                            if (!stopRequested.get() && !isPaused && !surfaceLostFlag && seekGen.get() == lastSeekGen) {
                                                try { stateLock.wait(sleepMs) } catch (_: InterruptedException) { return }
                                            }
                                        }
                                    } else {
                                        if (diffUs < -VIDEO_LATE_DROP_US) {
                                            renderFrame = false
                                            droppedFrames++
                                            val nowMs = SystemClock.elapsedRealtime()
                                            if (nowMs - lastDropLogMs >= 3000L) {
                                                Log.w(TAG, "Dropped late video frames=$droppedFrames diffMs=${diffUs / 1000}")
                                                lastDropLogMs = nowMs
                                            }
                                        }
                                        break
                                    }
                                }
                                if (seekGen.get() != lastSeekGen || surfaceLostFlag || stopRequested.get()) {
                                    waitAborted = true
                                    renderFrame = false
                                }
                                if (!waitAborted && !hasAudio) {
                                    currentPosMs = (ptsUs / 1000L).toInt().coerceAtLeast(0)
                                }
                            }

                            codec.releaseOutputBuffer(outIdx, renderFrame && !surfaceLostFlag)
                            if (renderFrame && !loggedFirstFrame) {
                                loggedFirstFrame = true
                                val elapsedMs = SystemClock.elapsedRealtime() - openStartedMs
                                Log.i(TAG, "firstVideoFrame ptsMs=${ptsUs / 1000} (+${elapsedMs}ms)")
                            }

                            if (isEos) {
                                outputDone = true
                                videoEosReached = true
                                checkCompletion()
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                if (!stopRequested.get()) {
                    Log.e(TAG, "Video loop err=${t.message}", t)
                    handler.post {
                        if (seq != openSessionSeq) return@post
                        subtitleTv.text = I18n.tr("Ошибка декодера видео", "Video decoder error")
                    }
                }
                videoEosReached = true
                checkCompletion()
            } finally {
                try { codec?.stop(); codec?.release() } catch (_: Throwable) {}
                try { extractor.release() } catch (_: Throwable) {}
            }
        }

        private fun checkCompletion() {
            if (stopRequested.get()) return
            if (audioEosReached && videoEosReached && !completionEmitted) {
                completionEmitted = true
                handler.post {
                    if (seq != openSessionSeq) return@post
                    surfaceView.keepScreenOn = false
                    playPauseBtn.text = "▶"
                    persistCurrentProgress(true, true)
                    if (autoNext) playNextEpisode()
                }
            }
        }
    }

    private fun buildControlsBar() {
        prevBtn.apply {
            text = "◀ ${I18n.tr("Пред.", "Prev")}"
            setChipStyle(false)
            setOnClickListener { playPrevEpisode() }
        }
        nextBtn.apply {
            text = "${I18n.tr("След.", "Next")} ▶"
            setChipStyle(false)
            setOnClickListener { playNextEpisode() }
        }
        autoNextBtn.apply {
            text = I18n.tr("Автопереход", "Auto-next")
            setChipStyle(autoNext)
            setOnClickListener {
                autoNext = !autoNext
                setChipStyle(autoNext)
            }
        }
        autoSkipBtn.apply {
            text = I18n.tr("Автопропуск OP", "Auto-skip OP")
            setChipStyle(autoSkipOp)
            setOnClickListener {
                autoSkipOp = !autoSkipOp
                setChipStyle(autoSkipOp)
            }
        }
        val wrap = android.widget.HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(8), 0, dp(8))
        }
        controlsRow.addView(prevBtn, mEnd(dp(6)))
        controlsRow.addView(nextBtn, mEnd(dp(6)))
        controlsRow.addView(autoNextBtn, mEnd(dp(6)))
        controlsRow.addView(autoSkipBtn)
        wrap.addView(controlsRow)
        leftCol.addView(videoHost)
        leftCol.addView(wrap)
    }

    private fun applyResponsiveLayout() {
        val cfg = activity.resources.configuration
        val widthDp = activity.resources.displayMetrics.widthPixels / activity.resources.displayMetrics.density
        val isWideTabletLand = widthDp >= 720f && cfg.orientation == Configuration.ORIENTATION_LANDSCAPE

        (leftCol.parent as? ViewGroup)?.removeView(leftCol)
        (epScroll.parent as? ViewGroup)?.removeView(epScroll)
        (rightCol.parent as? ViewGroup)?.removeView(rightCol)
        contentHost.removeAllViews()

        epScroll.removeAllViews()
        epScroll.setPadding(0, 0, 0, dp(16))
        epScroll.clipToPadding = false
        epScroll.addView(
            rightCol,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        if (isWideTabletLand) {
            contentHost.orientation = LinearLayout.HORIZONTAL
            val leftW = ((activity.resources.displayMetrics.widthPixels - dp(36)) * 0.62f).toInt()
            val vH = (leftW * 9 / 16).coerceAtLeast(dp(220))
            if (!isFullscreen && !isPipHidden) {
                videoHost.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, vH)
            }
            contentHost.addView(
                leftCol,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.62f).apply {
                    marginEnd = dp(12)
                }
            )
            contentHost.addView(
                epScroll,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.38f)
            )
        } else {
            contentHost.orientation = LinearLayout.VERTICAL
            val availW = (activity.resources.displayMetrics.widthPixels - dp(24)).coerceAtLeast(dp(240))
            val vH = (availW * 9 / 16).coerceAtLeast(dp(190))
            if (!isFullscreen && !isPipHidden) {
                videoHost.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, vH)
            }
            contentHost.addView(
                leftCol,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            contentHost.addView(
                epScroll,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                    topMargin = dp(6)
                }
            )
        }

        rightCol.removeAllViews()
        rightCol.addView(dubRow)
        rightCol.addView(epListContainer)
        updateSurfaceAspectRatio()
    }

    fun open(anime: DownloadedAnime) {
        currentAnime = anime
        val target = anime.episodes.firstOrNull { !it.completed && it.lastPositionSec > 0 }
            ?: anime.episodes.firstOrNull { !it.completed }
            ?: anime.episodes.firstOrNull()
            ?: return
        activeDubSlug = target.dubSlug
        pausedByTransientFocusLoss = false
        if (previousVolumeControlStream == AudioManager.USE_DEFAULT_STREAM_TYPE) {
            previousVolumeControlStream = activity.volumeControlStream
        }
        activity.volumeControlStream = AudioManager.STREAM_MUSIC
        rootView.visibility = View.VISIBLE
        requestPlaybackAudioFocus()
        applyResponsiveLayout()
        playEpisode(target)
        handler.removeCallbacks(tickRunnable)
        handler.postDelayed(tickRunnable, TICK_INTERVAL_MS)
    }

    fun onConfigChanged() {
        if (isShown && !isFullscreen && !isPipHidden) {
            applyResponsiveLayout()
        }
    }

    fun setPipChromeHidden(hidden: Boolean) {
        isPipHidden = hidden
        hudOverlay.visibility = if (hidden || !hudVisible) View.GONE else View.VISIBLE
        skipOpFloatingBtn.visibility = View.GONE
        if (!hidden && !isFullscreen) {
            applyResponsiveLayout()
        }
    }

    fun setFullscreen(enable: Boolean) {
        if (enable == isFullscreen) return
        isFullscreen = enable
        val rootParent = rootView.parent as? ViewGroup ?: return
        if (enable) {
            fsSavedParent = videoHost.parent as? ViewGroup
            fsSavedIndex = fsSavedParent?.indexOfChild(videoHost) ?: -1
            fsSavedLp = videoHost.layoutParams
            fsSavedParent?.removeView(videoHost)
            val ov = fsOverlay ?: FrameLayout(activity).apply {
                setBackgroundColor(Color.BLACK)
                isClickable = true
            }.also { fsOverlay = it }
            if (ov.parent == null) {
                rootParent.addView(
                    ov,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }
            ov.addView(
                videoHost,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            fsBtn.text = "✕"
            onRequestFullscreen(true)
        } else {
            fsOverlay?.let { ov ->
                ov.removeView(videoHost)
                rootParent.removeView(ov)
            }
            val p = fsSavedParent
            if (p != null && videoHost.parent == null) {
                p.addView(videoHost, fsSavedIndex.coerceIn(0, p.childCount), fsSavedLp)
            }
            fsBtn.text = "⛶"
            onRequestFullscreen(false)
            applyResponsiveLayout()
        }
        updateSurfaceAspectRatio()
    }

    fun onHostPause(inPip: Boolean) {
        if (!isShown) return
        if (!inPip) {
            persistCurrentProgress(false, true)
            pauseSession()
        }
    }

    fun onHostStop(inPip: Boolean) {
        if (!isShown) return
        persistCurrentProgress(false, true)
        if (!inPip) {
            pauseSession()
        }
    }

    fun close() {
        if (!isShown) return
        if (isFullscreen) setFullscreen(false)
        persistCurrentProgress(false, true)
        handler.removeCallbacks(tickRunnable)
        stopActiveSession()
        abandonPlaybackAudioFocus()
        activity.volumeControlStream = previousVolumeControlStream
        previousVolumeControlStream = AudioManager.USE_DEFAULT_STREAM_TYPE
        pausedByTransientFocusLoss = false
        rootView.visibility = View.GONE
        currentAnime = null
        activeEp = null
        onClosed()
    }

    private fun playEpisode(ep: DownloadedEpisode) {
        val anime = currentAnime ?: return
        activeEp?.let { persistCurrentProgress(false, true) }
        stopActiveSession()
        activeEp = ep
        activeDubSlug = ep.dubSlug
        opSkippedThisEp = false
        lastShownDurSec = -1
        lastShownCurSec = -1
        seekBar.progress = 0
        timeCurTv.text = "00:00"
        timeDurTv.text = "00:00"
        skipOpFloatingBtn.visibility = View.GONE
        startOverChip.visibility = View.GONE
        titleTv.text = anime.displayTitle()
        val compBadge = if (ep.compressed) " • H.264" else ""
        subtitleTv.text = "${I18n.tr("Серия", "Ep.")} ${ep.episodeNumber} • ${ep.dubName} • ${ep.resolution}$compBadge • ${DownloadManager.formatBytes(ep.fileSizeBytes)}"

        val file = downloadManager.resolveEpisodeFile(ep)
        val seq = ++openSessionSeq
        val startMs = if (ep.lastPositionSec > 3 && (ep.durationSec <= 0 || ep.lastPositionSec < ep.durationSec - 5)) {
            ep.lastPositionSec * 1000
        } else 0
        val session = NativePlaybackSession(seq, file, ep.compressed, startMs)
        activeSession = session
        requestPlaybackAudioFocus()
        session.start()
        refreshEpisodeListUi()
    }

    private fun dubEpisodes(): List<DownloadedEpisode> {
        val anime = currentAnime ?: return emptyList()
        return anime.episodes.filter { it.dubSlug == activeDubSlug }
    }

    private fun playPrevEpisode() {
        val eps = dubEpisodes()
        val idx = eps.indexOfFirst { it.episodeNumber == activeEp?.episodeNumber }
        if (idx > 0) playEpisode(eps[idx - 1])
    }

    private fun playNextEpisode() {
        val eps = dubEpisodes()
        val idx = eps.indexOfFirst { it.episodeNumber == activeEp?.episodeNumber }
        if (idx >= 0 && idx + 1 < eps.size) playEpisode(eps[idx + 1])
    }

    private fun togglePlayPause() {
        if (activeSession == null) return
        if (isPlaying()) {
            pausedByTransientFocusLoss = false
            pauseSession()
            persistCurrentProgress(false, true)
        } else {
            pausedByTransientFocusLoss = false
            resumeSession()
        }
    }

    private fun seekToSec(sec: Int) {
        seekToMs(sec.coerceAtLeast(0) * 1000)
        persistCurrentProgress(false, true)
    }

    private fun seekDelta(deltaSec: Int) {
        val s = activeSession ?: return
        seekToMs(s.currentPosMs + deltaSec * 1000)
        persistCurrentProgress(false, true)
    }

    private fun skipOpening() {
        val ep = activeEp ?: return
        val opStop = ep.openingStop
        val curSec = (activeSession?.currentPosMs ?: 0) / 1000.0
        if (opStop != null && curSec < opStop) {
            seekToSec(opStop.toInt())
            opSkippedThisEp = true
            skipOpFloatingBtn.visibility = View.GONE
        } else {
            seekDelta(85)
        }
    }

    private fun updatePlaybackTick() {
        if (!isShown || activeEp == null) return
        val s = activeSession ?: return
        val posMs = s.currentPosMs
        val durMs = s.durationMs
        val posSec = (posMs / 1000).coerceAtLeast(0)
        val durSec = (durMs / 1000).coerceAtLeast(0)
        if (!userSeeking && hudVisible && !isPipHidden && durMs > 0) {
            if (durSec != lastShownDurSec) {
                seekBar.max = durMs
                timeDurTv.text = DownloadManager.formatMmSs(durSec)
                lastShownDurSec = durSec
            }
            if (posSec != lastShownCurSec) {
                seekBar.progress = posMs.coerceIn(0, durMs)
                timeCurTv.text = DownloadManager.formatMmSs(posSec)
                lastShownCurSec = posSec
            }
        }
        val ep = activeEp!!
        val opS = ep.openingStart
        val opE = ep.openingStop
        val wantSkipVisible = if (opS != null && opE != null && !isPipHidden) {
            val curS = posMs / 1000.0
            if (curS >= opS && curS < opE - 1.0) {
                if (autoSkipOp && !opSkippedThisEp) {
                    opSkippedThisEp = true
                    seekToSec(opE.toInt())
                    false
                } else {
                    true
                }
            } else {
                false
            }
        } else {
            false
        }
        val nextSkipVis = if (wantSkipVisible) View.VISIBLE else View.GONE
        if (skipOpFloatingBtn.visibility != nextSkipVis) {
            skipOpFloatingBtn.visibility = nextSkipVis
        }

        if (durSec > 30 && posSec * 10 >= durSec * 9 && !ep.completed) {
            persistCurrentProgress(true, true)
        } else if (System.currentTimeMillis() - lastSaveMs >= 4000L && isPlaying()) {
            persistCurrentProgress(false, false)
        }
    }

    private fun persistCurrentProgress(forceCompleted: Boolean, immediateSync: Boolean) {
        val anime = currentAnime ?: return
        val ep = activeEp ?: return
        val s = activeSession
        val posSec = ((s?.currentPosMs ?: (ep.lastPositionSec * 1000)) / 1000).coerceAtLeast(0)
        val durSec = ((s?.durationMs ?: (ep.durationSec * 1000)) / 1000).coerceAtLeast(0)
        val done = forceCompleted || ep.completed || (durSec > 30 && posSec * 10 >= durSec * 9)
        lastSaveMs = System.currentTimeMillis()
        val effPos = if (forceCompleted && durSec > 0 && posSec * 10 >= durSec * 9) 0 else posSec
        val updatedEp = ep.copy(
            lastPositionSec = effPos,
            durationSec = if (durSec > 0) durSec else ep.durationSec,
            completed = done
        )
        activeEp = updatedEp

        val animeId = anime.animeId
        val dubSlug = ep.dubSlug
        val epNum = ep.episodeNumber
        persistExecutor.execute {
            downloadManager.updateEpisodeProgress(animeId, dubSlug, epNum, effPos, durSec, done)
            val refreshed = downloadManager.findAnime(animeId) ?: anime
            if (immediateSync || done) {
                handler.post {
                    currentAnime = refreshed
                    onProgressUpdated(refreshed, updatedEp, effPos, durSec, done)
                }
            } else if (currentAnime?.animeId == animeId) {
                handler.post {
                    currentAnime = refreshed
                }
            }
        }
    }

    private fun refreshEpisodeListUi() {
        val anime = currentAnime ?: return
        dubRow.removeAllViews()
        val dubs = anime.uniqueDubs()
        if (dubs.size > 1) {
            dubRow.setPadding(0, 0, 0, dp(8))
            for ((slug, name) in dubs) {
                val sel = slug == activeDubSlug
                dubRow.addView(
                    makeChip(name, if (sel) "#142C3A" else "#161C2C", if (sel) "#00E5FF" else "#9EB0CE") {
                        activeDubSlug = slug
                        anime.episodes.firstOrNull { it.dubSlug == slug }?.let { playEpisode(it) }
                    },
                    mEnd(dp(6))
                )
            }
        }

        val eps = dubEpisodes()
        val curIdx = eps.indexOfFirst { it.episodeNumber == activeEp?.episodeNumber }
        prevBtn.alpha = if (curIdx > 0) 1f else 0.4f
        nextBtn.alpha = if (curIdx >= 0 && curIdx + 1 < eps.size) 1f else 0.4f

        epListContainer.removeAllViews()
        for (ep in eps) {
            val isCur = ep.episodeNumber == activeEp?.episodeNumber
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = bg(
                    if (isCur) "#142C3A" else if (ep.completed) "#101622" else "#141A2B",
                    8,
                    if (isCur) "#00E5FF" else "#263252"
                )
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
                setOnClickListener { playEpisode(ep) }
            }
            val top = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val chk = TextView(activity).apply {
                text = if (ep.completed) "✓" else "○"
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (ep.completed) Color.parseColor("#34D399") else Color.parseColor("#64748B"))
                setPadding(dp(4), dp(2), dp(10), dp(2))
                setOnClickListener {
                    val next = !ep.completed
                    downloadManager.setEpisodeCompleted(anime.animeId, ep.dubSlug, ep.episodeNumber, next)
                    currentAnime = downloadManager.findAnime(anime.animeId)
                    onProgressUpdated(
                        currentAnime ?: anime,
                        ep.copy(completed = next),
                        if (next) 0 else ep.lastPositionSec,
                        ep.durationSec,
                        next
                    )
                    refreshEpisodeListUi()
                }
            }
            val info = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            info.addView(TextView(activity).apply {
                text = "${I18n.tr("Серия", "Ep.")} ${ep.episodeNumber}"
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(
                    if (isCur) Color.parseColor("#A0F8FF")
                    else if (ep.completed) Color.parseColor("#94A3B8")
                    else Color.parseColor("#F0F6FF")
                )
            })
            val timePart = if (ep.lastPositionSec > 0) " • ⏱ ${DownloadManager.formatMmSs(ep.lastPositionSec)}" else ""
            info.addView(TextView(activity).apply {
                text = "${ep.resolution} • ${DownloadManager.formatBytes(ep.fileSizeBytes)}$timePart"
                textSize = 11.5f
                setTextColor(Color.parseColor("#93A3BF"))
            })
            val del = TextView(activity).apply {
                text = "🗑"
                textSize = 14f
                setPadding(dp(8), dp(4), dp(4), dp(4))
                setOnClickListener {
                    downloadManager.deleteEpisode(anime.animeId, ep.dubSlug, ep.episodeNumber)
                    val updated = downloadManager.findAnime(anime.animeId)
                    if (updated == null) {
                        close()
                    } else {
                        currentAnime = updated
                        if (isCur) {
                            updated.episodes.firstOrNull()?.let { playEpisode(it) } ?: close()
                        } else {
                            refreshEpisodeListUi()
                        }
                    }
                }
            }
            top.addView(chk)
            top.addView(info)
            top.addView(del)
            row.addView(top)

            if (ep.durationSec > 0 && ep.lastPositionSec > 0) {
                val pb = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = ep.durationSec
                    progress = ep.lastPositionSec.coerceAtMost(ep.durationSec)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(3)
                    ).apply { topMargin = dp(6) }
                }
                row.addView(pb)
            }
            epListContainer.addView(row)
        }
    }

    private fun makeChip(label: String, fillHex: String, fgHex: String, onClick: () -> Unit): TextView =
        TextView(activity).apply {
            text = label
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(fgHex))
            background = bg(fillHex, 7, fgHex)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { onClick() }
        }

    private fun makeHudBtn(label: String, onClick: () -> Unit): TextView =
        TextView(activity).apply {
            text = label
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = bg("#99111827", 8, "#66FFFFFF")
            setPadding(dp(10), dp(7), dp(10), dp(7))
            setOnClickListener { onClick() }
        }

    private fun TextView.setChipStyle(active: Boolean) {
        textSize = 12f
        setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        setTextColor(Color.parseColor(if (active) "#A0F8FF" else "#CBD5E1"))
        background = bg(if (active) "#142C3A" else "#161C2C", 7, if (active) "#00E5FF" else "#334155")
        setPadding(dp(10), dp(6), dp(10), dp(6))
    }

    private fun mEnd(px: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = px
        }
}
