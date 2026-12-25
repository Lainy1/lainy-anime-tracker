package com.aniliberty.tracker

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.util.TreeMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class DownloadedEpisode(
    val episodeNumber: Int,
    val dubName: String,
    val dubSlug: String,
    val resolution: String,
    val compressed: Boolean,
    val filePath: String,
    val fileSizeBytes: Long,
    val downloadedAt: Long,
    val lastPositionSec: Int = 0,
    val durationSec: Int = 0,
    val completed: Boolean = false,
    val openingStart: Double? = null,
    val openingStop: Double? = null,
    val endingStart: Double? = null,
    val endingStop: Double? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("episode_number", episodeNumber)
        put("dub_name", dubName)
        put("dub_slug", dubSlug)
        put("resolution", resolution)
        put("compressed", compressed)
        put("file_path", filePath)
        put("file_size_bytes", fileSizeBytes)
        put("downloaded_at", downloadedAt)
        put("last_position_sec", lastPositionSec)
        put("duration_sec", durationSec)
        put("completed", completed)
        openingStart?.let { put("opening_start", it) }
        openingStop?.let { put("opening_stop", it) }
        endingStart?.let { put("ending_start", it) }
        endingStop?.let { put("ending_stop", it) }
    }

    companion object {
        fun fromJson(o: JSONObject): DownloadedEpisode = DownloadedEpisode(
            episodeNumber = o.optInt("episode_number", 1),
            dubName = o.optString("dub_name", ""),
            dubSlug = o.optString("dub_slug", "dub"),
            resolution = o.optString("resolution", "720p"),
            compressed = o.optBoolean("compressed", false),
            filePath = o.optString("file_path", ""),
            fileSizeBytes = o.optLong("file_size_bytes", 0L),
            downloadedAt = o.optLong("downloaded_at", 0L),
            lastPositionSec = o.optInt("last_position_sec", 0),
            durationSec = o.optInt("duration_sec", 0),
            completed = o.optBoolean("completed", false),
            openingStart = if (o.has("opening_start") && !o.isNull("opening_start")) o.optDouble("opening_start") else null,
            openingStop = if (o.has("opening_stop") && !o.isNull("opening_stop")) o.optDouble("opening_stop") else null,
            endingStart = if (o.has("ending_start") && !o.isNull("ending_start")) o.optDouble("ending_start") else null,
            endingStop = if (o.has("ending_stop") && !o.isNull("ending_stop")) o.optDouble("ending_stop") else null
        )
    }
}

data class DownloadedAnime(
    val animeId: Long,
    val source: AnimeSource = AnimeSource.AniLiberty,
    val shikimoriId: Long? = null,
    val titleRu: String,
    val titleEn: String? = null,
    val posterPath: String? = null,
    val posterUrl: String? = null,
    val totalEpisodes: Int = 0,
    val episodes: List<DownloadedEpisode> = emptyList()
) {
    fun displayTitle(): String {
        if (I18n.isEn() && !titleEn.isNullOrBlank()) return titleEn
        return titleRu.ifBlank { titleEn ?: "Untitled" }
    }

    fun totalSizeBytes(): Long = episodes.sumOf { it.fileSizeBytes }

    fun watchedCount(): Int = episodes.count { it.completed }

    fun uniqueDubs(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        for (ep in episodes) {
            if (out.none { it.first == ep.dubSlug }) {
                out.add(ep.dubSlug to ep.dubName)
            }
        }
        return out
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("anime_id", animeId)
        put("source", source.jsonValue)
        shikimoriId?.takeIf { it > 0L }?.let { put("shikimori_id", it) }
        put("title_ru", titleRu)
        titleEn?.takeIf { it.isNotBlank() }?.let { put("title_en", it) }
        posterPath?.takeIf { it.isNotBlank() }?.let { put("poster_path", it) }
        posterUrl?.takeIf { it.isNotBlank() }?.let { put("poster_url", it) }
        put("total_episodes", totalEpisodes)
        put("episodes", JSONArray().apply { episodes.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(o: JSONObject): DownloadedAnime {
            val epsArr = o.optJSONArray("episodes") ?: JSONArray()
            val eps = ArrayList<DownloadedEpisode>(epsArr.length())
            for (i in 0 until epsArr.length()) {
                val eo = epsArr.optJSONObject(i) ?: continue
                eps.add(DownloadedEpisode.fromJson(eo))
            }
            val sh = if (o.has("shikimori_id") && !o.isNull("shikimori_id")) {
                o.optLong("shikimori_id", 0L).takeIf { it > 0L }
            } else null
            return DownloadedAnime(
                animeId = o.optLong("anime_id", 0L),
                source = AnimeSource.fromJson(o.optStringOrNull("source")),
                shikimoriId = sh,
                titleRu = o.optString("title_ru", ""),
                titleEn = o.optStringOrNull("title_en"),
                posterPath = o.optStringOrNull("poster_path"),
                posterUrl = o.optStringOrNull("poster_url"),
                totalEpisodes = o.optInt("total_episodes", 0),
                episodes = eps
            )
        }
    }
}

sealed class DownloadSourceSpec {
    data class AniLiberty(val episode: AnimeEpisode) : DownloadSourceSpec()
    data class Kodik(val embedUrl: String, val isMovie: Boolean) : DownloadSourceSpec()

    fun toJson(): JSONObject = JSONObject().apply {
        when (this@DownloadSourceSpec) {
            is AniLiberty -> {
                put("kind", "aniliberty")
                put("episode", JSONObject().apply {
                    episode.ordinal?.let { put("ordinal", it) }
                    episode.name?.let { put("name", it) }
                    episode.hls480?.let { put("hls480", it) }
                    episode.hls720?.let { put("hls720", it) }
                    episode.hls1080?.let { put("hls1080", it) }
                    episode.openingStart?.let { put("openingStart", it) }
                    episode.openingStop?.let { put("openingStop", it) }
                    episode.endingStart?.let { put("endingStart", it) }
                    episode.endingStop?.let { put("endingStop", it) }
                    episode.durationSec?.let { put("durationSec", it) }
                })
            }
            is Kodik -> {
                put("kind", "kodik")
                put("embedUrl", embedUrl)
                put("isMovie", isMovie)
            }
        }
    }

    companion object {
        fun fromJson(o: JSONObject): DownloadSourceSpec? {
            return when (o.optString("kind", "")) {
                "aniliberty" -> {
                    val eo = o.optJSONObject("episode") ?: return null
                    AniLiberty(
                        AnimeEpisode(
                            ordinal = eo.optDoubleOrNull("ordinal"),
                            name = eo.optStringOrNull("name"),
                            hls480 = eo.optStringOrNull("hls480"),
                            hls720 = eo.optStringOrNull("hls720"),
                            hls1080 = eo.optStringOrNull("hls1080"),
                            openingStart = eo.optDoubleOrNull("openingStart"),
                            openingStop = eo.optDoubleOrNull("openingStop"),
                            endingStart = eo.optDoubleOrNull("endingStart"),
                            endingStop = eo.optDoubleOrNull("endingStop"),
                            durationSec = eo.optDoubleOrNull("durationSec")
                        )
                    )
                }
                "kodik" -> {
                    val u = o.optString("embedUrl", "")
                    if (u.isBlank()) null else Kodik(u, o.optBoolean("isMovie", false))
                }
                else -> null
            }
        }
    }
}

data class ResolvedStream(
    val resolution: String,
    val url: String,
    val referer: String?,
    val origin: String?,
    val isHls: Boolean
)

enum class DownloadStatus {
    QUEUED, RESOLVING, DOWNLOADING, REMUXING, COMPRESSING, COMPLETED, ERROR, CANCELLED
}

data class DownloadTaskSnapshot(
    val taskId: Long,
    val animeId: Long,
    val titleRu: String,
    val titleEn: String?,
    val episodeNumber: Int,
    val dubName: String,
    val dubSlug: String,
    val resolution: String,
    val compress: Boolean,
    val status: DownloadStatus,
    val progress: Float,
    val speedBps: Long,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val totalBytesKnown: Boolean = false,
    val completedSegments: Int = 0,
    val totalSegments: Int = 0,
    val fileSizeBytes: Long,
    val compressProgress: Float = 0f,
    val compressSpeedX: Float = 0f,
    val errorMessage: String? = null
)

data class EnqueueDownloadRequest(
    val animeId: Long,
    val source: AnimeSource,
    val shikimoriId: Long?,
    val titleRu: String,
    val titleEn: String?,
    val posterUrl: String?,
    val totalEpisodes: Int,
    val episodeNumber: Int,
    val dubName: String,
    val resolution: String,
    val compress: Boolean,
    val sourceSpec: DownloadSourceSpec
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("animeId", animeId)
        put("source", source.jsonValue)
        shikimoriId?.takeIf { it > 0L }?.let { put("shikimoriId", it) }
        put("titleRu", titleRu)
        titleEn?.takeIf { it.isNotBlank() }?.let { put("titleEn", it) }
        posterUrl?.takeIf { it.isNotBlank() }?.let { put("posterUrl", it) }
        put("totalEpisodes", totalEpisodes)
        put("episodeNumber", episodeNumber)
        put("dubName", dubName)
        put("resolution", resolution)
        put("compress", compress)
        put("sourceSpec", sourceSpec.toJson())
    }

    companion object {
        fun fromJson(o: JSONObject): EnqueueDownloadRequest? {
            val specObj = o.optJSONObject("sourceSpec") ?: return null
            val spec = DownloadSourceSpec.fromJson(specObj) ?: return null
            val sh = if (o.has("shikimoriId") && !o.isNull("shikimoriId")) {
                o.optLong("shikimoriId", 0L).takeIf { it > 0L }
            } else null
            return EnqueueDownloadRequest(
                animeId = o.optLong("animeId", 0L),
                source = AnimeSource.fromJson(o.optStringOrNull("source")),
                shikimoriId = sh,
                titleRu = o.optString("titleRu", ""),
                titleEn = o.optStringOrNull("titleEn"),
                posterUrl = o.optStringOrNull("posterUrl"),
                totalEpisodes = o.optInt("totalEpisodes", 0),
                episodeNumber = o.optInt("episodeNumber", 1),
                dubName = o.optString("dubName", ""),
                resolution = o.optString("resolution", "720p"),
                compress = o.optBoolean("compress", false),
                sourceSpec = spec
            )
        }
    }
}

class DownloadManager(context: Context) {
    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val lock = Any()
    private val indexFile = File(appContext.filesDir, "downloads.json")
    private val queueFile = File(appContext.filesDir, "download_queue.json")
    private val downloadsRoot: File = File(
        appContext.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: appContext.filesDir,
        "downloads"
    ).apply { mkdirs() }

    private var nextId = 1L
    private val animes = ArrayList<DownloadedAnime>()
    private val tasks = ArrayList<InternalTask>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private var batchCompleted = 0
    private var batchErrors = 0
    private var batchCancelledByUser = false

    private class InternalTask(
        val id: Long,
        val req: EnqueueDownloadRequest,
        val dubSlug: String,
        var status: DownloadStatus = DownloadStatus.QUEUED,
        var progress: Float = 0f,
        var speedBps: Long = 0L,
        var downloadedBytes: Long = 0L,
        var totalBytes: Long = 0L,
        var totalBytesKnown: Boolean = false,
        var completedSegments: Int = 0,
        var totalSegments: Int = 0,
        var fileSizeBytes: Long = 0L,
        var compressProgress: Float = 0f,
        var compressSpeedX: Float = 0f,
        var errorMessage: String? = null,
        var submitted: Boolean = false,
        @Volatile var cancelFlag: AtomicBoolean = AtomicBoolean(false)
    ) {
        fun snapshot() = DownloadTaskSnapshot(
            taskId = id,
            animeId = req.animeId,
            titleRu = req.titleRu,
            titleEn = req.titleEn,
            episodeNumber = req.episodeNumber,
            dubName = req.dubName,
            dubSlug = dubSlug,
            resolution = req.resolution,
            compress = req.compress,
            status = status,
            progress = progress,
            speedBps = speedBps,
            downloadedBytes = downloadedBytes,
            totalBytes = totalBytes,
            totalBytesKnown = totalBytesKnown,
            completedSegments = completedSegments,
            totalSegments = totalSegments,
            fileSizeBytes = fileSizeBytes,
            compressProgress = compressProgress,
            compressSpeedX = compressSpeedX,
            errorMessage = errorMessage
        )
    }

    init {
        loadIndex()
        loadPersistedQueue()
    }

    fun addListener(l: () -> Unit) {
        listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    private fun notifyListeners() {
        mainHandler.post {
            for (l in listeners) l()
        }
    }

    private fun loadIndex() {
        synchronized(lock) {
            animes.clear()
            if (!indexFile.exists()) return
            try {
                val root = JSONObject(indexFile.readText(Charsets.UTF_8))
                val arr = root.optJSONArray("animes") ?: return
                for (i in 0 until arr.length()) {
                    val ao = arr.optJSONObject(i) ?: continue
                    animes.add(DownloadedAnime.fromJson(ao))
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun saveIndexLocked() {
        try {
            val root = JSONObject().apply {
                put("version", 1)
                put("animes", JSONArray().apply { animes.forEach { put(it.toJson()) } })
            }
            val tmp = File(indexFile.parentFile, "downloads.json.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(indexFile)) {
                indexFile.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    fun animesSnapshot(): List<DownloadedAnime> = synchronized(lock) { animes.toList() }

    fun findAnime(animeId: Long): DownloadedAnime? =
        synchronized(lock) { animes.firstOrNull { it.animeId == animeId } }

    fun tasksSnapshot(): List<DownloadTaskSnapshot> =
        synchronized(lock) { tasks.map { it.snapshot() } }

    fun activeCount(): Int = synchronized(lock) {
        tasks.count {
            it.status == DownloadStatus.QUEUED ||
                it.status == DownloadStatus.RESOLVING ||
                it.status == DownloadStatus.DOWNLOADING ||
                it.status == DownloadStatus.REMUXING ||
                it.status == DownloadStatus.COMPRESSING
        }
    }

    fun hasEpisode(animeId: Long, dubSlug: String, episodeNumber: Int): Boolean =
        synchronized(lock) {
            animes.firstOrNull { it.animeId == animeId }
                ?.episodes
                ?.any { it.dubSlug == dubSlug && it.episodeNumber == episodeNumber } == true
        }

    fun resolveEpisodeFile(ep: DownloadedEpisode): File {
        val f = File(ep.filePath)
        return if (f.isAbsolute && f.exists()) f else File(downloadsRoot, ep.filePath)
    }

    private fun cleanupTempFiles(animeId: Long, dubSlug: String, episodeNumber: Int) {
        val epDir = File(downloadsRoot, "$animeId/$dubSlug")
        if (!epDir.exists()) return
        val base = "ep_${String.format("%02d", episodeNumber)}"
        for (ext in listOf(".part.ts", ".part.mp4", ".remux.mp4", ".enc.mp4")) {
            try {
                val f = File(epDir, "$base$ext")
                if (f.exists()) f.delete()
            } catch (_: Throwable) {}
        }
    }

    private fun saveQueueLocked() {
        try {
            val arr = JSONArray()
            for (t in tasks) {
                val persist = t.status == DownloadStatus.QUEUED ||
                    t.status == DownloadStatus.RESOLVING ||
                    t.status == DownloadStatus.DOWNLOADING ||
                    t.status == DownloadStatus.REMUXING ||
                    t.status == DownloadStatus.COMPRESSING ||
                    t.status == DownloadStatus.ERROR
                if (!persist) continue
                arr.put(JSONObject().apply {
                    put("id", t.id)
                    put("dubSlug", t.dubSlug)
                    put("status", t.status.name)
                    t.errorMessage?.let { put("errorMessage", it) }
                    put("req", t.req.toJson())
                })
            }
            val root = JSONObject().apply {
                put("version", 1)
                put("tasks", arr)
            }
            val tmp = File(queueFile.parentFile, "download_queue.json.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(queueFile)) {
                queueFile.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {}
    }

    private fun loadPersistedQueue() {
        synchronized(lock) {
            if (!queueFile.exists()) return
            try {
                val root = JSONObject(queueFile.readText(Charsets.UTF_8))
                val arr = root.optJSONArray("tasks") ?: return
                var maxId = 0L
                var cleanedAny = false
                for (i in 0 until arr.length()) {
                    val to = arr.optJSONObject(i) ?: continue
                    val reqObj = to.optJSONObject("req") ?: continue
                    val req = EnqueueDownloadRequest.fromJson(reqObj) ?: continue
                    val id = to.optLong("id", nextId++).coerceAtLeast(1L)
                    if (id > maxId) maxId = id
                    val slug = to.optString("dubSlug", slugifyDub(req.dubName)).ifBlank { slugifyDub(req.dubName) }
                    val rawStatus = to.optString("status", DownloadStatus.QUEUED.name)
                    val restoredStatus = if (rawStatus == DownloadStatus.ERROR.name) {
                        DownloadStatus.ERROR
                    } else {
                        // Interrupted active/queued task — clean partial temp files and queue for resume
                        cleanupTempFiles(req.animeId, slug, req.episodeNumber)
                        cleanedAny = true
                        DownloadStatus.QUEUED
                    }
                    val err = if (restoredStatus == DownloadStatus.ERROR) to.optStringOrNull("errorMessage") else null
                    tasks.add(
                        InternalTask(
                            id = id,
                            req = req,
                            dubSlug = slug,
                            status = restoredStatus,
                            errorMessage = err,
                            submitted = false
                        )
                    )
                }
                if (maxId >= nextId) nextId = maxId + 1L
                if (cleanedAny) {
                    saveQueueLocked()
                }
                Log.i("LainyDownload", "Loaded ${tasks.size} persisted queue item(s)")
            } catch (t: Throwable) {
                Log.w("LainyDownload", "Failed to load persisted queue: ${t.message}")
            }
        }
    }

    fun hasPendingQueuedTasks(): Boolean = synchronized(lock) {
        tasks.any { it.status == DownloadStatus.QUEUED && !it.submitted }
    }

    fun pendingQueuedCount(): Int = synchronized(lock) {
        tasks.count { it.status == DownloadStatus.QUEUED && !it.submitted }
    }

    fun consumeBatchSummary(): Triple<Int, Int, Boolean> = synchronized(lock) {
        val res = Triple(batchCompleted, batchErrors, batchCancelledByUser)
        batchCompleted = 0
        batchErrors = 0
        batchCancelledByUser = false
        res
    }

    fun resumePendingQueue(): Int {
        val toRun = ArrayList<InternalTask>()
        synchronized(lock) {
            val wasIdle = tasks.none { it.submitted && isActiveStatus(it.status) }
            if (wasIdle) {
                batchCancelledByUser = false
            }
            for (t in tasks) {
                if (t.status == DownloadStatus.QUEUED && !t.submitted) {
                    t.submitted = true
                    t.cancelFlag = AtomicBoolean(false)
                    toRun.add(t)
                }
            }
            if (toRun.isNotEmpty()) {
                saveQueueLocked()
            }
        }
        if (toRun.isNotEmpty()) {
            notifyListeners()
            for (t in toRun) {
                worker.execute { runTask(t) }
            }
            DownloadForegroundService.startOrUpdate(appContext)
        }
        return toRun.size
    }

    fun cancelAllActiveTasks() {
        synchronized(lock) {
            batchCancelledByUser = true
            for (t in tasks) {
                if (isActiveStatus(t.status)) {
                    t.cancelFlag.set(true)
                    if (t.status == DownloadStatus.QUEUED) {
                        t.status = DownloadStatus.CANCELLED
                        t.submitted = false
                    }
                    cleanupTempFiles(t.req.animeId, t.dubSlug, t.req.episodeNumber)
                }
            }
            saveQueueLocked()
        }
        notifyListeners()
    }

    private fun isActiveStatus(st: DownloadStatus): Boolean =
        st == DownloadStatus.QUEUED ||
            st == DownloadStatus.RESOLVING ||
            st == DownloadStatus.DOWNLOADING ||
            st == DownloadStatus.REMUXING ||
            st == DownloadStatus.COMPRESSING

    fun enqueue(requests: List<EnqueueDownloadRequest>): Int {
        if (requests.isEmpty()) return 0
        val toRun = ArrayList<InternalTask>()
        synchronized(lock) {
            val wasIdle = tasks.none { isActiveStatus(it.status) }
            if (wasIdle) {
                batchCompleted = 0
                batchErrors = 0
                batchCancelledByUser = false
            }
            for (req in requests) {
                val slug = slugifyDub(req.dubName)
                val dup = tasks.any {
                    it.req.animeId == req.animeId &&
                        it.dubSlug == slug &&
                        it.req.episodeNumber == req.episodeNumber &&
                        isActiveStatus(it.status)
                }
                if (dup) continue
                val t = InternalTask(nextId++, req, slug, submitted = true)
                tasks.add(t)
                toRun.add(t)
            }
            if (toRun.isNotEmpty()) {
                saveQueueLocked()
            }
        }
        if (toRun.isNotEmpty()) {
            notifyListeners()
            for (t in toRun) {
                worker.execute { runTask(t) }
            }
            DownloadForegroundService.startOrUpdate(appContext)
        }
        return toRun.size
    }

    fun cancelTask(taskId: Long) {
        synchronized(lock) {
            val t = tasks.firstOrNull { it.id == taskId } ?: return
            t.cancelFlag.set(true)
            if (t.status == DownloadStatus.QUEUED) {
                t.status = DownloadStatus.CANCELLED
                t.submitted = false
            }
            saveQueueLocked()
        }
        notifyListeners()
    }

    fun retryTask(taskId: Long) {
        val task: InternalTask
        synchronized(lock) {
            val t = tasks.firstOrNull { it.id == taskId } ?: return
            if (t.status != DownloadStatus.ERROR && t.status != DownloadStatus.CANCELLED) return
            val wasIdle = tasks.none { isActiveStatus(it.status) }
            if (wasIdle) {
                batchCompleted = 0
                batchErrors = 0
                batchCancelledByUser = false
            }
            t.cancelFlag = AtomicBoolean(false)
            t.status = DownloadStatus.QUEUED
            t.submitted = true
            t.progress = 0f
            t.speedBps = 0L
            t.downloadedBytes = 0L
            t.totalBytes = 0L
            t.totalBytesKnown = false
            t.completedSegments = 0
            t.totalSegments = 0
            t.compressProgress = 0f
            t.compressSpeedX = 0f
            t.errorMessage = null
            saveQueueLocked()
            task = t
        }
        notifyListeners()
        worker.execute { runTask(task) }
        DownloadForegroundService.startOrUpdate(appContext)
    }

    fun clearFinishedTasks() {
        synchronized(lock) {
            tasks.removeAll {
                it.status == DownloadStatus.COMPLETED ||
                    it.status == DownloadStatus.ERROR ||
                    it.status == DownloadStatus.CANCELLED
            }
            saveQueueLocked()
        }
        notifyListeners()
    }

    fun deleteEpisode(animeId: Long, dubSlug: String, episodeNumber: Int) {
        var fileToDelete: File? = null
        var dirToDelete: File? = null
        synchronized(lock) {
            val aIdx = animes.indexOfFirst { it.animeId == animeId }
            if (aIdx >= 0) {
                val anime = animes[aIdx]
                val ep = anime.episodes.firstOrNull { it.dubSlug == dubSlug && it.episodeNumber == episodeNumber }
                if (ep != null) fileToDelete = resolveEpisodeFile(ep)
                val nextEps = anime.episodes.filterNot { it.dubSlug == dubSlug && it.episodeNumber == episodeNumber }
                if (nextEps.isEmpty()) {
                    animes.removeAt(aIdx)
                    dirToDelete = File(downloadsRoot, animeId.toString())
                } else {
                    animes[aIdx] = anime.copy(episodes = nextEps)
                }
                saveIndexLocked()
            }
        }
        try { fileToDelete?.delete() } catch (_: Throwable) {}
        try {
            val p = fileToDelete?.parentFile
            if (p != null && p.isDirectory && p.listFiles().isNullOrEmpty()) p.delete()
        } catch (_: Throwable) {}
        try { dirToDelete?.deleteRecursively() } catch (_: Throwable) {}
        notifyListeners()
    }

    fun deleteAnime(animeId: Long) {
        synchronized(lock) {
            animes.removeAll { it.animeId == animeId }
            saveIndexLocked()
        }
        try { File(downloadsRoot, animeId.toString()).deleteRecursively() } catch (_: Throwable) {}
        notifyListeners()
    }

    fun updateEpisodeProgress(
        animeId: Long,
        dubSlug: String,
        episodeNumber: Int,
        lastPositionSec: Int,
        durationSec: Int,
        completed: Boolean
    ) {
        synchronized(lock) {
            val aIdx = animes.indexOfFirst { it.animeId == animeId }
            if (aIdx < 0) return
            val anime = animes[aIdx]
            val eIdx = anime.episodes.indexOfFirst { it.dubSlug == dubSlug && it.episodeNumber == episodeNumber }
            if (eIdx < 0) return
            val old = anime.episodes[eIdx]
            val nextEp = old.copy(
                lastPositionSec = lastPositionSec.coerceAtLeast(0),
                durationSec = if (durationSec > 0) durationSec else old.durationSec,
                completed = old.completed || completed
            )
            if (nextEp != old) {
                val list = anime.episodes.toMutableList()
                list[eIdx] = nextEp
                animes[aIdx] = anime.copy(episodes = list)
                saveIndexLocked()
            }
        }
    }

    fun setEpisodeCompleted(animeId: Long, dubSlug: String, episodeNumber: Int, completed: Boolean) {
        synchronized(lock) {
            val aIdx = animes.indexOfFirst { it.animeId == animeId }
            if (aIdx < 0) return
            val anime = animes[aIdx]
            val eIdx = anime.episodes.indexOfFirst { it.dubSlug == dubSlug && it.episodeNumber == episodeNumber }
            if (eIdx < 0) return
            val list = anime.episodes.toMutableList()
            val old = list[eIdx]
            list[eIdx] = old.copy(
                completed = completed,
                lastPositionSec = if (completed) 0 else old.lastPositionSec
            )
            animes[aIdx] = anime.copy(episodes = list)
            saveIndexLocked()
        }
        notifyListeners()
    }

    private fun updateTask(
        t: InternalTask,
        status: DownloadStatus? = null,
        progress: Float? = null,
        speedBps: Long? = null,
        downloadedBytes: Long? = null,
        totalBytes: Long? = null,
        totalBytesKnown: Boolean? = null,
        completedSegments: Int? = null,
        totalSegments: Int? = null,
        sizeBytes: Long? = null,
        compressProgress: Float? = null,
        compressSpeedX: Float? = null,
        err: String? = null
    ) {
        synchronized(lock) {
            if (status != null) t.status = status
            if (progress != null) t.progress = progress.coerceIn(0f, 1f)
            if (speedBps != null) t.speedBps = speedBps
            if (downloadedBytes != null) t.downloadedBytes = downloadedBytes
            if (totalBytes != null) t.totalBytes = totalBytes
            if (totalBytesKnown != null) t.totalBytesKnown = totalBytesKnown
            if (completedSegments != null) t.completedSegments = completedSegments
            if (totalSegments != null) t.totalSegments = totalSegments
            if (sizeBytes != null) t.fileSizeBytes = sizeBytes
            if (compressProgress != null) t.compressProgress = compressProgress.coerceIn(0f, 1f)
            if (compressSpeedX != null) t.compressSpeedX = compressSpeedX.coerceAtLeast(0f)
            if (err != null) t.errorMessage = err
        }
        notifyListeners()
    }

    private fun runTask(t: InternalTask) {
        if (t.cancelFlag.get()) {
            updateTask(t, status = DownloadStatus.CANCELLED)
            return
        }
        try {
            updateTask(t, status = DownloadStatus.RESOLVING, progress = 0f, speedBps = 0L)
            val req = t.req
            val epDir = File(downloadsRoot, "${req.animeId}/${t.dubSlug}").apply { mkdirs() }
            val posterFile = File(downloadsRoot, "${req.animeId}/poster.jpg")
            val posterPath = if (posterFile.exists() && posterFile.length() > 128L) {
                posterFile.absolutePath
            } else if (!req.posterUrl.isNullOrBlank()) {
                if (downloadPoster(req.posterUrl, posterFile)) posterFile.absolutePath else null
            } else null

            if (t.cancelFlag.get()) {
                updateTask(t, status = DownloadStatus.CANCELLED)
                return
            }

            val streams = resolveEpisodeStreams(req.sourceSpec, req.episodeNumber)
            val stream = pickStreamForResolution(streams, req.resolution)
                ?: throw IllegalStateException("Поток для выбранного качества не найден")

            val outFile = File(epDir, "ep_${String.format("%02d", req.episodeNumber)}.mp4")
            val tempTs = File(epDir, "ep_${String.format("%02d", req.episodeNumber)}.part.ts")
            val tempMp4 = File(epDir, "ep_${String.format("%02d", req.episodeNumber)}.part.mp4")
            tempTs.delete()
            tempMp4.delete()

            updateTask(t, status = DownloadStatus.DOWNLOADING, progress = 0f, downloadedBytes = 0L, totalBytes = 0L, totalBytesKnown = false, completedSegments = 0, totalSegments = 0)
            val isFmp4: Boolean
            val rawFile: File
            if (stream.isHls) {
                val res = downloadHls(stream, tempTs, tempMp4, t.cancelFlag) { pct, spd, dl, tot, doneSegs, totSegs ->
                    val scaled = if (req.compress) pct * 0.75f else pct * 0.90f
                    updateTask(
                        t,
                        progress = scaled,
                        speedBps = spd,
                        downloadedBytes = dl,
                        totalBytes = tot,
                        totalBytesKnown = false,
                        completedSegments = doneSegs,
                        totalSegments = totSegs
                    )
                }
                rawFile = res.first
                isFmp4 = res.second
            } else {
                downloadDirect(stream, tempMp4, t.cancelFlag) { pct, spd, dl, tot, totKnown ->
                    val scaled = if (req.compress) pct * 0.75f else pct * 0.94f
                    updateTask(
                        t,
                        progress = scaled,
                        speedBps = spd,
                        downloadedBytes = dl,
                        totalBytes = tot,
                        totalBytesKnown = totKnown,
                        completedSegments = 0,
                        totalSegments = 0
                    )
                }
                rawFile = tempMp4
                isFmp4 = true
            }

            if (t.cancelFlag.get()) {
                rawFile.delete()
                updateTask(t, status = DownloadStatus.CANCELLED)
                return
            }

            val baseMp4: File = if (!isFmp4) {
                updateTask(t, status = DownloadStatus.REMUXING, progress = 0.92f, speedBps = 0L)
                val remuxed = File(epDir, "ep_${String.format("%02d", req.episodeNumber)}.remux.mp4")
                remuxed.delete()
                val ok = remuxTsToMp4(rawFile, remuxed)
                if (ok && remuxed.exists() && remuxed.length() > 10_000L) {
                    rawFile.delete()
                    remuxed
                } else {
                    remuxed.delete()
                    throw IllegalStateException("Не удалось перепаковать TS в MP4 на этом устройстве")
                }
            } else {
                rawFile
            }

            var compressed = false
            val finalSource: File = if (req.compress) {
                updateTask(t, status = DownloadStatus.COMPRESSING, progress = 0.75f, speedBps = 0L, compressProgress = 0f, compressSpeedX = 0f)
                val encOut = File(epDir, "ep_${String.format("%02d", req.episodeNumber)}.enc.mp4")
                encOut.delete()
                val ok = tryHardwareCompressKeepResolution(baseMp4, encOut, req.resolution, t.cancelFlag) { pct, speedX ->
                    updateTask(
                        t,
                        status = DownloadStatus.COMPRESSING,
                        progress = 0.75f + pct * 0.24f,
                        compressProgress = pct,
                        compressSpeedX = speedX
                    )
                }
                if (ok && encOut.exists() && encOut.length() > 10_000L && encOut.length() < baseMp4.length()) {
                    compressed = true
                    baseMp4.delete()
                    encOut
                } else {
                    encOut.delete()
                    baseMp4
                }
            } else {
                baseMp4
            }

            outFile.delete()
            if (!finalSource.renameTo(outFile)) {
                finalSource.copyTo(outFile, overwrite = true)
                finalSource.delete()
            }
            val size = outFile.length()
            if (size < 10_000L) {
                outFile.delete()
                throw IllegalStateException("Скачанный файл пуст")
            }

            val epObj = (req.sourceSpec as? DownloadSourceSpec.AniLiberty)?.episode
            val relPath = "${req.animeId}/${t.dubSlug}/ep_${String.format("%02d", req.episodeNumber)}.mp4"
            val newEp = DownloadedEpisode(
                episodeNumber = req.episodeNumber,
                dubName = req.dubName,
                dubSlug = t.dubSlug,
                resolution = stream.resolution,
                compressed = compressed,
                filePath = relPath,
                fileSizeBytes = size,
                downloadedAt = System.currentTimeMillis() / 1000L,
                openingStart = epObj?.openingStart,
                openingStop = epObj?.openingStop,
                endingStart = epObj?.endingStart,
                endingStop = epObj?.endingStop
            )

            synchronized(lock) {
                val aIdx = animes.indexOfFirst { it.animeId == req.animeId }
                if (aIdx >= 0) {
                    val existing = animes[aIdx]
                    val eps = existing.episodes.toMutableList()
                    val eIdx = eps.indexOfFirst { it.dubSlug == newEp.dubSlug && it.episodeNumber == newEp.episodeNumber }
                    if (eIdx >= 0) {
                        val prev = eps[eIdx]
                        eps[eIdx] = newEp.copy(
                            lastPositionSec = prev.lastPositionSec,
                            durationSec = prev.durationSec,
                            completed = prev.completed
                        )
                    } else {
                        eps.add(newEp)
                    }
                    eps.sortWith(compareBy({ it.episodeNumber }, { it.dubSlug }))
                    animes[aIdx] = existing.copy(
                        posterPath = posterPath ?: existing.posterPath,
                        totalEpisodes = maxOf(existing.totalEpisodes, req.totalEpisodes),
                        episodes = eps
                    )
                } else {
                    animes.add(
                        0,
                        DownloadedAnime(
                            animeId = req.animeId,
                            source = req.source,
                            shikimoriId = req.shikimoriId,
                            titleRu = req.titleRu,
                            titleEn = req.titleEn,
                            posterPath = posterPath,
                            posterUrl = req.posterUrl,
                            totalEpisodes = req.totalEpisodes,
                            episodes = listOf(newEp)
                        )
                    )
                }
                saveIndexLocked()
            }

            synchronized(lock) {
                batchCompleted++
                saveQueueLocked()
            }
            updateTask(t, status = DownloadStatus.COMPLETED, progress = 1f, speedBps = 0L, sizeBytes = size)
        } catch (e: Throwable) {
            cleanupTempFiles(t.req.animeId, t.dubSlug, t.req.episodeNumber)
            if (t.cancelFlag.get()) {
                synchronized(lock) { saveQueueLocked() }
                updateTask(t, status = DownloadStatus.CANCELLED, speedBps = 0L)
            } else {
                synchronized(lock) {
                    batchErrors++
                    t.errorMessage = e.message ?: "Ошибка загрузки"
                    t.status = DownloadStatus.ERROR
                    t.speedBps = 0L
                    saveQueueLocked()
                }
                notifyListeners()
            }
        }
    }

    private fun downloadPoster(url: String, dst: File): Boolean {
        return try {
            val conn = openConn(url, null, null, 15_000)
            val bytes = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            if (bytes.size > 128) {
                dst.parentFile?.mkdirs()
                dst.writeBytes(bytes)
                true
            } else false
        } catch (_: Throwable) {
            false
        }
    }

    private fun downloadDirect(
        stream: ResolvedStream,
        dst: File,
        cancelFlag: AtomicBoolean,
        onProgress: (Float, Long, Long, Long, Boolean) -> Unit
    ) {
        val conn = openConn(stream.url, stream.referer, stream.origin, 30_000)
        val total = conn.contentLengthLong
        val totalKnown = total > 0L
        var downloaded = 0L
        var lastBytes = 0L
        var emaSpeed = 0.0
        var lastEmit = System.currentTimeMillis()
        BufferedInputStream(conn.inputStream, 128 * 1024).use { input ->
            BufferedOutputStream(FileOutputStream(dst), 512 * 1024).use { output ->
                val buf = ByteArray(128 * 1024)
                while (true) {
                    if (cancelFlag.get()) throw IllegalStateException("Отменено")
                    val n = input.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    downloaded += n
                    val now = System.currentTimeMillis()
                    val dtMs = now - lastEmit
                    if (dtMs >= 300L) {
                        val dtSec = (dtMs.coerceAtLeast(50L)) / 1000.0
                        val instSpd = (downloaded - lastBytes).coerceAtLeast(0L) / dtSec
                        emaSpeed = if (emaSpeed <= 0.0) instSpd else emaSpeed * 0.6 + instSpd * 0.4
                        val pct = if (totalKnown) downloaded.toFloat() / total.toFloat() else 0.5f
                        onProgress(pct, emaSpeed.toLong(), downloaded, total.coerceAtLeast(0L), totalKnown)
                        lastBytes = downloaded
                        lastEmit = now
                    }
                }
            }
        }
        onProgress(1f, emaSpeed.toLong(), downloaded, if (totalKnown) total else downloaded, true)
        conn.disconnect()
    }

    private fun downloadHls(
        stream: ResolvedStream,
        tempTs: File,
        tempMp4: File,
        cancelFlag: AtomicBoolean,
        onProgress: (Float, Long, Long, Long, Int, Int) -> Unit
    ): Pair<File, Boolean> {
        var activeUrl = stream.url
        var text = fetchText(activeUrl, stream.referer, stream.origin)
        if (text.contains("#EXT-X-STREAM-INF")) {
            val variants = parseM3u8Variants(activeUrl, text, stream.referer, stream.origin)
            pickStreamForResolution(variants, stream.resolution)?.let {
                activeUrl = it.url
                text = fetchText(activeUrl, stream.referer, stream.origin)
            }
        }

        var initMapUrl: String? = null
        val keyCache = HashMap<String, ByteArray>()
        var activeKey: ByteArray? = null
        var activeIv: ByteArray? = null
        var mediaSeq = 0L
        val segments = ArrayList<Triple<String, ByteArray?, ByteArray?>>()

        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") ->
                    mediaSeq = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                line.startsWith("#EXT-X-MAP:") ->
                    extractM3u8Attr(line, "URI")?.let { initMapUrl = resolveRelativeUrl(activeUrl, it) }
                line.startsWith("#EXT-X-KEY:") -> {
                    val method = extractM3u8Attr(line, "METHOD").orEmpty()
                    if (method.equals("NONE", true)) {
                        activeKey = null
                        activeIv = null
                    } else if (method.equals("AES-128", true)) {
                        val uri = extractM3u8Attr(line, "URI")
                        if (uri != null) {
                            val ku = resolveRelativeUrl(activeUrl, uri)
                            activeKey = keyCache.getOrPut(ku) { fetchBytes(ku, stream.referer, stream.origin) }
                            activeIv = extractM3u8Attr(line, "IV")?.let { parseHex16(it) }
                        }
                    } else {
                        throw IllegalStateException("Неподдерживаемое шифрование HLS: $method")
                    }
                }
                !line.startsWith("#") -> {
                    val segUrl = resolveRelativeUrl(activeUrl, line)
                    val iv = if (activeKey != null) {
                        activeIv ?: ByteArray(16).also { arr ->
                            val seq = mediaSeq + segments.size
                            for (i in 0..7) arr[15 - i] = ((seq shr (i * 8)) and 0xFF).toByte()
                        }
                    } else null
                    segments.add(Triple(segUrl, activeKey, iv))
                }
            }
        }
        if (segments.isEmpty()) throw IllegalStateException("Плейлист HLS пуст")

        val isFmp4 = initMapUrl != null
        val dst = if (isFmp4) tempMp4 else tempTs
        var downloaded = 0L
        var lastBytes = 0L
        var emaSpeed = 0.0
        var lastEmit = System.currentTimeMillis()
        BufferedOutputStream(FileOutputStream(dst), 512 * 1024).use { out ->
            initMapUrl?.let { initUrl ->
                val b = fetchBytes(initUrl, stream.referer, stream.origin)
                out.write(b)
                downloaded += b.size
            }
            val totalSegs = segments.size
            val total = totalSegs.toFloat()
            val workerCount = minOf(6, totalSegs).coerceAtLeast(1)
            val pool = Executors.newFixedThreadPool(workerCount)
            val nextIdx = AtomicInteger(0)
            val writtenIdx = AtomicInteger(0)
            val abortFlag = AtomicBoolean(false)
            val firstErr = AtomicReference<Throwable?>(null)
            val doneQueue = LinkedBlockingQueue<Pair<Int, ByteArray>>()
            try {
                for (w in 0 until workerCount) {
                    pool.execute {
                        while (!cancelFlag.get() && !abortFlag.get()) {
                            val idx = nextIdx.getAndIncrement()
                            if (idx >= totalSegs) break
                            while (idx >= writtenIdx.get() + 18 && !cancelFlag.get() && !abortFlag.get()) {
                                try {
                                    Thread.sleep(15L)
                                } catch (_: InterruptedException) {
                                    return@execute
                                }
                            }
                            if (cancelFlag.get() || abortFlag.get()) break
                            val (segUrl, k, iv) = segments[idx]
                            var segBytes: ByteArray? = null
                            var lastErr: Throwable? = null
                            for (attempt in 0 until 3) {
                                if (cancelFlag.get() || abortFlag.get()) return@execute
                                try {
                                    segBytes = fetchBytes(segUrl, stream.referer, stream.origin)
                                    break
                                } catch (e: Throwable) {
                                    lastErr = e
                                    if (attempt < 2) {
                                        try {
                                            Thread.sleep(200L * (attempt + 1))
                                        } catch (_: InterruptedException) {
                                            return@execute
                                        }
                                    }
                                }
                            }
                            val fetched = segBytes
                            if (fetched == null) {
                                firstErr.compareAndSet(null, lastErr ?: IllegalStateException("Ошибка сегмента ${idx + 1}"))
                                abortFlag.set(true)
                                doneQueue.offer(-1 to ByteArray(0))
                                return@execute
                            }
                            var data: ByteArray = fetched
                            if (k != null && iv != null) {
                                try {
                                    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                                    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), IvParameterSpec(iv))
                                    data = cipher.doFinal(data)
                                } catch (e: Throwable) {
                                    firstErr.compareAndSet(null, e)
                                    abortFlag.set(true)
                                    doneQueue.offer(-1 to ByteArray(0))
                                    return@execute
                                }
                            }
                            doneQueue.offer(idx to data)
                        }
                    }
                }

                val pending = TreeMap<Int, ByteArray>()
                var nextWrite = 0
                var completedSegs = 0
                while (nextWrite < totalSegs) {
                    if (cancelFlag.get()) {
                        abortFlag.set(true)
                        dst.delete()
                        throw IllegalStateException("Отменено")
                    }
                    firstErr.get()?.let { err ->
                        abortFlag.set(true)
                        dst.delete()
                        throw err
                    }
                    val item = doneQueue.poll(200L, TimeUnit.MILLISECONDS) ?: continue
                    if (item.first < 0) {
                        firstErr.get()?.let { err ->
                            dst.delete()
                            throw err
                        }
                        continue
                    }
                    downloaded += item.second.size
                    completedSegs++
                    pending[item.first] = item.second
                    while (true) {
                        val buf = pending.remove(nextWrite) ?: break
                        out.write(buf)
                        nextWrite++
                    }
                    writtenIdx.set(nextWrite)
                    val now = System.currentTimeMillis()
                    val dtMs = now - lastEmit
                    if (completedSegs == 1 || completedSegs == totalSegs || dtMs >= 300L) {
                        val dtSec = (dtMs.coerceAtLeast(50L)) / 1000.0
                        val instSpd = (downloaded - lastBytes).coerceAtLeast(0L) / dtSec
                        emaSpeed = if (emaSpeed <= 0.0) instSpd else emaSpeed * 0.6 + instSpd * 0.4
                        val estTotal = (downloaded * totalSegs.toLong()) / completedSegs.toLong()
                        onProgress(completedSegs / total, emaSpeed.toLong(), downloaded, estTotal, completedSegs, totalSegs)
                        lastBytes = downloaded
                        lastEmit = now
                    }
                }
            } finally {
                abortFlag.set(true)
                pool.shutdownNow()
            }
        }
        return dst to isFmp4
    }

    private data class Mp4InspectResult(
        val exists: Boolean = false,
        val fileSize: Long = 0L,
        val hasVideo: Boolean = false,
        val videoMime: String = "",
        val videoWidth: Int = 0,
        val videoHeight: Int = 0,
        val videoDurationUs: Long = 0L,
        val videoBitrate: Int = 0,
        val firstVideoPtsUs: Long = -1L,
        val hasAudio: Boolean = false,
        val audioMime: String = "",
        val audioSampleRate: Int = 0,
        val audioChannels: Int = 0,
        val audioDurationUs: Long = 0L,
        val audioBitrate: Int = 0,
        val audioIsAdts: Int = 0,
        val audioAacProfile: Int = -1,
        val audioCsd0Hex: String = "",
        val audioObjectType: Int = -1,
        val audioSamples: Int = 0,
        val audioBytes: Long = 0L,
        val firstAudioPtsUs: Long = -1L,
        val lastAudioPtsUs: Long = -1L
    )

    private fun bytesToHex(buf: ByteBuffer?): String {
        if (buf == null) return ""
        val dup = buf.duplicate()
        val arr = ByteArray(dup.remaining().coerceAtMost(32))
        dup.get(arr)
        return arr.joinToString("") { "%02X".format(it) }
    }

    private fun parseAscObjectType(csd0: ByteBuffer?): Int {
        if (csd0 == null) return -1
        val dup = csd0.duplicate()
        if (dup.remaining() < 2) return -1
        val b0 = dup.get().toInt() and 0xFF
        return (b0 shr 3) and 0x1F
    }

    private fun inspectMp4File(file: File, label: String, countAllAudioSamples: Boolean = false): Mp4InspectResult {
        if (!file.exists() || file.length() < 10_000L) {
            Log.w("LainyDownload", "[Probe:$label] file missing/small: ${file.name} size=${if (file.exists()) file.length() else -1}")
            return Mp4InspectResult(exists = file.exists(), fileSize = if (file.exists()) file.length() else 0L)
        }
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(file.absolutePath)
            var hasVideo = false
            var vMime = ""
            var vW = 0
            var vH = 0
            var vDur = 0L
            var vBr = 0
            var vTrack = -1
            var firstVPts = -1L

            var hasAudio = false
            var aMime = ""
            var aSr = 0
            var aCh = 0
            var aDur = 0L
            var aBr = 0
            var aIsAdts = 0
            var aProf = -1
            var aCsdHex = ""
            var aObjType = -1
            var aTrack = -1

            for (i in 0 until ex.trackCount) {
                val fmt = ex.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && !hasVideo) {
                    hasVideo = true
                    vTrack = i
                    vMime = mime
                    if (fmt.containsKey(MediaFormat.KEY_WIDTH)) vW = fmt.getInteger(MediaFormat.KEY_WIDTH)
                    if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) vH = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                    if (fmt.containsKey(MediaFormat.KEY_DURATION)) vDur = fmt.getLong(MediaFormat.KEY_DURATION)
                    if (fmt.containsKey(MediaFormat.KEY_BIT_RATE)) vBr = fmt.getInteger(MediaFormat.KEY_BIT_RATE)
                } else if (mime.startsWith("audio/") && !hasAudio) {
                    hasAudio = true
                    aTrack = i
                    aMime = mime
                    if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) aSr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) aCh = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    if (fmt.containsKey(MediaFormat.KEY_DURATION)) aDur = fmt.getLong(MediaFormat.KEY_DURATION)
                    if (fmt.containsKey(MediaFormat.KEY_BIT_RATE)) aBr = fmt.getInteger(MediaFormat.KEY_BIT_RATE)
                    if (fmt.containsKey(MediaFormat.KEY_IS_ADTS)) aIsAdts = fmt.getInteger(MediaFormat.KEY_IS_ADTS)
                    if (fmt.containsKey(MediaFormat.KEY_AAC_PROFILE)) aProf = fmt.getInteger(MediaFormat.KEY_AAC_PROFILE)
                    val csd0 = if (fmt.containsKey("csd-0")) fmt.getByteBuffer("csd-0") else null
                    aCsdHex = bytesToHex(csd0)
                    aObjType = parseAscObjectType(csd0)
                }
            }

            if (vTrack >= 0) {
                ex.selectTrack(vTrack)
                firstVPts = ex.sampleTime
                ex.unselectTrack(vTrack)
            }

            var aSamples = 0
            var aBytes = 0L
            var firstAPts = -1L
            var lastAPts = -1L
            if (aTrack >= 0) {
                ex.selectTrack(aTrack)
                val buf = ByteBuffer.allocate(64 * 1024)
                val maxProbe = if (countAllAudioSamples) Int.MAX_VALUE else 200
                while (aSamples < maxProbe) {
                    buf.clear()
                    val sz = ex.readSampleData(buf, 0)
                    if (sz <= 0) break
                    val pts = ex.sampleTime
                    if (firstAPts < 0L) firstAPts = pts
                    lastAPts = pts
                    aBytes += sz.toLong()
                    aSamples++
                    if (!ex.advance()) break
                }
                if (!countAllAudioSamples && aSamples > 0) {
                    // Jump near the end to read last audio PTS quickly
                    val seekTarget = (aDur - 1_000_000L).coerceAtLeast(0L)
                    if (seekTarget > 0L) {
                        ex.seekTo(seekTarget, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                        var guard = 0
                        while (guard++ < 300) {
                            val pts = ex.sampleTime
                            if (pts >= 0L) lastAPts = pts
                            if (!ex.advance()) break
                        }
                    }
                }
                ex.unselectTrack(aTrack)
            }

            val res = Mp4InspectResult(
                exists = true,
                fileSize = file.length(),
                hasVideo = hasVideo,
                videoMime = vMime,
                videoWidth = vW,
                videoHeight = vH,
                videoDurationUs = vDur,
                videoBitrate = vBr,
                firstVideoPtsUs = firstVPts,
                hasAudio = hasAudio,
                audioMime = aMime,
                audioSampleRate = aSr,
                audioChannels = aCh,
                audioDurationUs = aDur,
                audioBitrate = aBr,
                audioIsAdts = aIsAdts,
                audioAacProfile = aProf,
                audioCsd0Hex = aCsdHex,
                audioObjectType = aObjType,
                audioSamples = aSamples,
                audioBytes = aBytes,
                firstAudioPtsUs = firstAPts,
                lastAudioPtsUs = lastAPts
            )
            Log.i(
                "LainyDownload",
                "[Probe:$label] file=${file.name} size=${res.fileSize} " +
                    "v=($hasVideo,$vMime,${vW}x${vH},durMs=${vDur / 1000},br=$vBr,firstPtsUs=$firstVPts) " +
                    "a=($hasAudio,$aMime,sr=$aSr,ch=$aCh,durMs=${aDur / 1000},br=$aBr,adts=$aIsAdts,prof=$aProf,aot=$aObjType,csd0=$aCsdHex,samples=$aSamples,bytes=$aBytes,firstPtsUs=$firstAPts,lastPtsUs=$lastAPts)"
            )
            res
        } catch (e: Throwable) {
            Log.w("LainyDownload", "[Probe:$label] err=${e.message} file=${file.name}")
            Mp4InspectResult(exists = true, fileSize = file.length())
        } finally {
            try { ex.release() } catch (_: Throwable) {}
        }
    }

    private fun buildCleanAudioFormat(srcFmt: MediaFormat): MediaFormat? {
        val mime = srcFmt.getString(MediaFormat.KEY_MIME) ?: return null
        val sr = if (srcFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) srcFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else return null
        val ch = if (srcFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) srcFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else return null
        if (sr !in 8000..96000 || ch !in 1..6) return null
        val clean = MediaFormat.createAudioFormat(mime, sr, ch)
        if (srcFmt.containsKey("csd-0")) {
            val csd = srcFmt.getByteBuffer("csd-0")
            if (csd != null && csd.remaining() > 0) {
                val copy = ByteArray(csd.duplicate().remaining())
                csd.duplicate().get(copy)
                clean.setByteBuffer("csd-0", ByteBuffer.wrap(copy))
            }
        }
        if (srcFmt.containsKey(MediaFormat.KEY_BIT_RATE)) {
            val br = srcFmt.getInteger(MediaFormat.KEY_BIT_RATE)
            if (br > 0) clean.setInteger(MediaFormat.KEY_BIT_RATE, br)
        }
        return clean
    }

    private fun isAudioCleanlyCopyable(info: Mp4InspectResult): Boolean {
        if (!info.hasAudio) return false
        return info.audioMime == MediaFormat.MIMETYPE_AUDIO_AAC &&
            info.audioCsd0Hex.length >= 4 &&
            info.audioIsAdts != 1 &&
            info.audioSampleRate in 8000..96000 &&
            info.audioChannels in 1..2 &&
            info.audioObjectType == 2
    }

    private fun reencodeAudioTrackToTempMp4(
        inputMp4: File,
        tempAudioMp4: File,
        cancelFlag: AtomicBoolean
    ): Boolean {
        val ex = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        return try {
            tempAudioMp4.delete()
            ex.setDataSource(inputMp4.absolutePath)
            var aTrack = -1
            var aFmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val fmt = ex.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    aTrack = i
                    aFmt = fmt
                    break
                }
            }
            if (aTrack < 0 || aFmt == null) return false
            val inMime = aFmt.getString(MediaFormat.KEY_MIME) ?: return false
            val inSr = if (aFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) aFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            val outSr = if (inSr == 48000) 48000 else 44100
            val outCh = 2

            decoder = MediaCodec.createDecoderByType(inMime)
            decoder.configure(aFmt, null, null, 0)
            decoder.start()

            val encFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, outSr, outCh).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder.configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            muxer = MediaMuxer(tempAudioMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var muxATrack = -1
            var muxStarted = false

            ex.selectTrack(aTrack)
            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var decDone = false
            var encDone = false
            var pcmSamplesWritten = 0L
            var outSamples = 0
            var outBytes = 0L
            var lastOutPts = -1L
            var decSr = inSr
            var decCh = if (aFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) aFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2

            val pcmPending = java.io.ByteArrayOutputStream()
            var pcmOffset = 0
            var pcmBuf = ByteArray(0)

            while (!encDone) {
                if (cancelFlag.get()) return false
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(5_000)
                    if (inIdx >= 0) {
                        val ib = decoder.getInputBuffer(inIdx)!!
                        val sz = ex.readSampleData(ib, 0)
                        if (sz < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val rawPts = ex.sampleTime.coerceAtLeast(0L)
                            val cFlags = if (aFmt.containsKey(MediaFormat.KEY_IS_ADTS) && aFmt.getInteger(MediaFormat.KEY_IS_ADTS) == 1) 0 else 0
                            decoder.queueInputBuffer(inIdx, 0, sz, rawPts, cFlags)
                            ex.advance()
                        }
                    }
                }

                if (!decDone) {
                    val outIdx = decoder.dequeueOutputBuffer(decInfo, 5_000)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val of = decoder.outputFormat
                            if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) decSr = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) decCh = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                        outIdx >= 0 -> {
                            val ob = decoder.getOutputBuffer(outIdx)
                            if (ob != null && decInfo.size > 0) {
                                ob.position(decInfo.offset)
                                ob.limit(decInfo.offset + decInfo.size)
                                val raw = ByteArray(decInfo.size)
                                ob.get(raw)
                                val converted = convertPcm16ToStereoTargetRate(raw, decCh, decSr, outCh, outSr)
                                pcmPending.write(converted)
                            }
                            if ((decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                decDone = true
                            }
                            decoder.releaseOutputBuffer(outIdx, false)
                        }
                    }
                }

                // Feed pending PCM into AAC encoder (only dequeue when data or EOS is ready)
                if (pcmOffset >= pcmBuf.size && pcmPending.size() > 0) {
                    pcmBuf = pcmPending.toByteArray()
                    pcmPending.reset()
                    pcmOffset = 0
                }
                val hasPcmToSend = pcmOffset < pcmBuf.size
                val readyForAudioEos = decDone && !hasPcmToSend && pcmPending.size() == 0
                if (hasPcmToSend || readyForAudioEos) {
                    val encInIdx = encoder.dequeueInputBuffer(5_000)
                    if (encInIdx >= 0) {
                        val eib = encoder.getInputBuffer(encInIdx)!!
                        eib.clear()
                        if (hasPcmToSend) {
                            val take = minOf(eib.remaining(), pcmBuf.size - pcmOffset)
                            val alignedTake = take - (take % (2 * outCh))
                            if (alignedTake > 0) {
                                eib.put(pcmBuf, pcmOffset, alignedTake)
                                val ptsUs = (pcmSamplesWritten * 1_000_000L) / outSr.toLong()
                                pcmSamplesWritten += (alignedTake / (2 * outCh)).toLong()
                                pcmOffset += alignedTake
                                encoder.queueInputBuffer(encInIdx, 0, alignedTake, ptsUs, 0)
                            } else {
                                encoder.queueInputBuffer(encInIdx, 0, 0, 0L, 0)
                            }
                        } else {
                            val ptsUs = (pcmSamplesWritten * 1_000_000L) / outSr.toLong()
                            encoder.queueInputBuffer(encInIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        }
                    }
                }

                val encOutIdx = encoder.dequeueOutputBuffer(encInfo, 5_000)
                when {
                    encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxStarted) {
                            muxATrack = muxer.addTrack(encoder.outputFormat)
                            muxer.start()
                            muxStarted = true
                        }
                    }
                    encOutIdx >= 0 -> {
                        val eb = encoder.getOutputBuffer(encOutIdx)
                        if (eb != null && encInfo.size > 0 && muxStarted &&
                            (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            val rawPts = encInfo.presentationTimeUs.coerceAtLeast(0L)
                            val pts = if (lastOutPts >= 0L && rawPts <= lastOutPts) lastOutPts + 1L else rawPts
                            lastOutPts = pts
                            encInfo.presentationTimeUs = pts
                            eb.position(encInfo.offset)
                            eb.limit(encInfo.offset + encInfo.size)
                            muxer.writeSampleData(muxATrack, eb, encInfo)
                            outSamples++
                            outBytes += encInfo.size.toLong()
                        }
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encDone = true
                        }
                        encoder.releaseOutputBuffer(encOutIdx, false)
                    }
                }
            }
            if (!muxStarted || outSamples == 0 || outBytes < 1024L) {
                Log.w("LainyDownload", "reencodeAudioTrackToTempMp4 produced empty output samples=$outSamples bytes=$outBytes")
                return false
            }
            muxer.stop()
            Log.i("LainyDownload", "reencodeAudioTrackToTempMp4 OK samples=$outSamples bytes=$outBytes sr=$outSr ch=$outCh")
            true
        } catch (e: Throwable) {
            Log.w("LainyDownload", "reencodeAudioTrackToTempMp4 err=${e.message}")
            false
        } finally {
            try { decoder?.stop(); decoder?.release() } catch (_: Throwable) {}
            try { encoder?.stop(); encoder?.release() } catch (_: Throwable) {}
            try { muxer?.release() } catch (_: Throwable) {}
            try { ex.release() } catch (_: Throwable) {}
        }
    }

    private fun convertPcm16ToStereoTargetRate(
        src: ByteArray,
        inCh: Int,
        inSr: Int,
        outCh: Int,
        outSr: Int
    ): ByteArray {
        val safeInCh = inCh.coerceAtLeast(1)
        val inFrames = src.size / (2 * safeInCh)
        if (inFrames <= 0) return ByteArray(0)
        if (safeInCh == outCh && inSr == outSr) return src

        fun sampleAt(frame: Int, ch: Int): Short {
            val f = frame.coerceIn(0, inFrames - 1)
            val c = ch.coerceIn(0, safeInCh - 1)
            val off = (f * safeInCh + c) * 2
            return ((src[off].toInt() and 0xFF) or (src[off + 1].toInt() shl 8)).toShort()
        }

        val outFrames = ((inFrames.toLong() * outSr.toLong()) / inSr.coerceAtLeast(1).toLong()).toInt().coerceAtLeast(1)
        val out = ByteArray(outFrames * outCh * 2)
        for (i in 0 until outFrames) {
            val srcPos = (i.toLong() * inFrames.toLong()) / outFrames.toLong()
            val frameIdx = srcPos.toInt().coerceIn(0, inFrames - 1)
            val left = sampleAt(frameIdx, 0)
            val right = if (safeInCh >= 2) sampleAt(frameIdx, 1) else left
            val base = i * outCh * 2
            out[base] = (left.toInt() and 0xFF).toByte()
            out[base + 1] = ((left.toInt() shr 8) and 0xFF).toByte()
            if (outCh >= 2) {
                out[base + 2] = (right.toInt() and 0xFF).toByte()
                out[base + 3] = ((right.toInt() shr 8) and 0xFF).toByte()
            }
        }
        return out
    }

    private fun remuxVideoWithSeparateAudio(
        videoMp4: File,
        audioMp4: File,
        outputMp4: File
    ): Boolean {
        val vEx = MediaExtractor()
        val aEx = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            outputMp4.delete()
            vEx.setDataSource(videoMp4.absolutePath)
            aEx.setDataSource(audioMp4.absolutePath)
            var vTrack = -1
            var vFmt: MediaFormat? = null
            for (i in 0 until vEx.trackCount) {
                val f = vEx.getTrackFormat(i)
                if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("video/")) {
                    vTrack = i
                    vFmt = f
                    break
                }
            }
            var aTrack = -1
            var aFmt: MediaFormat? = null
            for (i in 0 until aEx.trackCount) {
                val f = aEx.getTrackFormat(i)
                if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) {
                    aTrack = i
                    aFmt = buildCleanAudioFormat(f)
                    break
                }
            }
            if (vTrack < 0 || vFmt == null || aTrack < 0 || aFmt == null) return false
            muxer = MediaMuxer(outputMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val mV = muxer.addTrack(vFmt)
            val mA = muxer.addTrack(aFmt)
            muxer.start()
            vEx.selectTrack(vTrack)
            aEx.selectTrack(aTrack)

            val buf = ByteBuffer.allocate(2 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var vBase = -1L
            var aBase = -1L
            var vLast = -1L
            var aLast = -1L
            var vDone = false
            var aDone = false
            var aWritten = 0
            var aBytes = 0L

            while (!vDone || !aDone) {
                val vRaw = if (!vDone) vEx.sampleTime else Long.MAX_VALUE
                val aRaw = if (!aDone) aEx.sampleTime else Long.MAX_VALUE
                if (vRaw < 0L) vDone = true
                if (aRaw < 0L) aDone = true
                if (vDone && aDone) break

                val vPtsNorm = if (!vDone) {
                    if (vBase < 0L) vBase = vRaw
                    (vRaw - vBase).coerceAtLeast(0L)
                } else Long.MAX_VALUE
                val aPtsNorm = if (!aDone) {
                    if (aBase < 0L) aBase = aRaw
                    (aRaw - aBase).coerceAtLeast(0L)
                } else Long.MAX_VALUE

                if (!vDone && vPtsNorm <= aPtsNorm) {
                    buf.clear()
                    val sz = vEx.readSampleData(buf, 0)
                    if (sz < 0) {
                        vDone = true
                    } else {
                        val pts = if (vLast >= 0L && vPtsNorm <= vLast) vLast + 1L else vPtsNorm
                        vLast = pts
                        info.offset = 0
                        info.size = sz
                        info.presentationTimeUs = pts
                        info.flags = if ((vEx.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        muxer.writeSampleData(mV, buf, info)
                        if (!vEx.advance()) vDone = true
                    }
                } else if (!aDone) {
                    buf.clear()
                    val sz = aEx.readSampleData(buf, 0)
                    if (sz < 0) {
                        aDone = true
                    } else {
                        val pts = if (aLast >= 0L && aPtsNorm <= aLast) aLast + 1L else aPtsNorm
                        aLast = pts
                        info.offset = 0
                        info.size = sz
                        info.presentationTimeUs = pts
                        info.flags = if ((aEx.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        muxer.writeSampleData(mA, buf, info)
                        aWritten++
                        aBytes += sz.toLong()
                        if (!aEx.advance()) aDone = true
                    }
                }
            }
            muxer.stop()
            Log.i("LainyDownload", "remuxVideoWithSeparateAudio OK aWritten=$aWritten aBytes=$aBytes vLastMs=${vLast / 1000} aLastMs=${aLast / 1000}")
            aWritten > 0 && aBytes > 1024L
        } catch (e: Throwable) {
            Log.w("LainyDownload", "remuxVideoWithSeparateAudio err=${e.message}")
            false
        } finally {
            try { muxer?.release() } catch (_: Throwable) {}
            try { vEx.release() } catch (_: Throwable) {}
            try { aEx.release() } catch (_: Throwable) {}
        }
    }

    private fun remuxTsToMp4(inputTs: File, outputMp4: File): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            extractor.setDataSource(inputTs.absolutePath)
            val trackMap = HashMap<Int, Int>()
            muxer = MediaMuxer(outputMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var videoTrackAdded = false
            var hasAudioTrack = false
            var videoTrackDst = -1
            var audioTrackDst = -1
            var videoFrameDurUs = 41_708L
            var audioSampleRate = 44100
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    extractor.selectTrack(i)
                    val outFmt = if (mime.startsWith("audio/")) buildCleanAudioFormat(fmt) ?: fmt else fmt
                    val dst = muxer.addTrack(outFmt)
                    trackMap[i] = dst
                    if (mime.startsWith("video/")) {
                        videoTrackAdded = true
                        videoTrackDst = dst
                        if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                            val fps = try {
                                fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble()
                            } catch (_: Throwable) {
                                try { fmt.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble() } catch (_: Throwable) { 23.976 }
                            }
                            if (fps in 10.0..120.0) {
                                videoFrameDurUs = (1_000_000.0 / fps).toLong().coerceAtLeast(8_000L)
                            }
                        }
                    }
                    if (mime.startsWith("audio/")) {
                        hasAudioTrack = true
                        audioTrackDst = dst
                        if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            val sr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            if (sr in 8000..192000) audioSampleRate = sr
                        }
                    }
                }
            }
            if (!videoTrackAdded || trackMap.isEmpty()) return false
            muxer.start()
            val audioFrameDurUs = (1024L * 1_000_000L) / audioSampleRate.coerceAtLeast(8000)
            val rawArr = ByteArray(2 * 1024 * 1024)
            val buf = ByteBuffer.wrap(rawArr)
            val info = MediaCodec.BufferInfo()
            val basePtsByTrack = HashMap<Int, Long>()
            val offsetByTrack = HashMap<Int, Long>()
            val lastRawByTrack = HashMap<Int, Long>()
            val lastOutPts = HashMap<Int, Long>()
            while (true) {
                val sampleTrack = extractor.sampleTrackIndex
                if (sampleTrack < 0) break
                val dstTrack = trackMap[sampleTrack]
                if (dstTrack != null) {
                    buf.clear()
                    val size = extractor.readSampleData(buf, 0)
                    if (size < 0) break
                    val rawPts = extractor.sampleTime.coerceAtLeast(0L)
                    val base = basePtsByTrack.getOrPut(dstTrack) { rawPts }
                    var offset = offsetByTrack[dstTrack] ?: 0L
                    val prevRaw = lastRawByTrack[dstTrack]
                    val prevOut = lastOutPts[dstTrack]
                    if (prevRaw != null && prevOut != null && rawPts + 2_000_000L < prevRaw) {
                        // HLS segment PTS discontinuity: continue smoothly from previous output PTS
                        val step = if (dstTrack == videoTrackDst) videoFrameDurUs else audioFrameDurUs
                        offset = (prevOut + step) - (rawPts - base)
                        offsetByTrack[dstTrack] = offset
                        Log.i("LainyDownload", "remuxTsToMp4 PTS discontinuity track=$dstTrack prevRaw=$prevRaw raw=$rawPts newOffset=$offset")
                    }
                    lastRawByTrack[dstTrack] = rawPts
                    val rebased = (rawPts - base + offset).coerceAtLeast(0L)
                    val flags = extractor.sampleFlags
                    var cFlags = 0
                    if ((flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) cFlags = cFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME

                    if (dstTrack == audioTrackDst &&
                        size >= 7 &&
                        (rawArr[0].toInt() and 0xFF) == 0xFF &&
                        (rawArr[1].toInt() and 0xF6) == 0xF0
                    ) {
                        // Split concatenated ADTS AAC frames inside MPEG-TS PES packets and strip ADTS headers.
                        var off = 0
                        var nextAudioPts = if (prevOut != null && rebased <= prevOut) prevOut + audioFrameDurUs else rebased
                        var wroteSplit = 0
                        while (off + 7 <= size &&
                            (rawArr[off].toInt() and 0xFF) == 0xFF &&
                            (rawArr[off + 1].toInt() and 0xF6) == 0xF0
                        ) {
                            val protectionAbsent = rawArr[off + 1].toInt() and 0x01
                            val hdrLen = if (protectionAbsent == 1) 7 else 9
                            val frameLen = ((rawArr[off + 3].toInt() and 0x03) shl 11) or
                                ((rawArr[off + 4].toInt() and 0xFF) shl 3) or
                                ((rawArr[off + 5].toInt() and 0xE0) ushr 5)
                            if (frameLen <= hdrLen || off + frameLen > size) break
                            val payloadOff = off + hdrLen
                            val payloadLen = frameLen - hdrLen
                            buf.position(payloadOff)
                            buf.limit(payloadOff + payloadLen)
                            info.offset = payloadOff
                            info.size = payloadLen
                            info.presentationTimeUs = nextAudioPts
                            info.flags = MediaCodec.BUFFER_FLAG_KEY_FRAME
                            muxer.writeSampleData(dstTrack, buf, info)
                            lastOutPts[dstTrack] = nextAudioPts
                            nextAudioPts += audioFrameDurUs
                            wroteSplit++
                            off += frameLen
                        }
                        if (wroteSplit == 0) {
                            val pts = if (prevOut != null && rebased <= prevOut) prevOut + audioFrameDurUs else rebased
                            lastOutPts[dstTrack] = pts
                            buf.position(0)
                            buf.limit(size)
                            info.offset = 0
                            info.size = size
                            info.presentationTimeUs = pts
                            info.flags = cFlags
                            muxer.writeSampleData(dstTrack, buf, info)
                        }
                    } else {
                        val step = if (dstTrack == videoTrackDst) videoFrameDurUs else audioFrameDurUs
                        val pts = if (prevOut != null && rebased <= prevOut) prevOut + step else rebased
                        lastOutPts[dstTrack] = pts
                        buf.position(0)
                        buf.limit(size)
                        info.offset = 0
                        info.size = size
                        info.presentationTimeUs = pts
                        info.flags = cFlags
                        muxer.writeSampleData(dstTrack, buf, info)
                    }
                }
                extractor.advance()
            }
            muxer.stop()
            val probe = inspectMp4File(outputMp4, "post-remux")
            probe.hasVideo && (!hasAudioTrack || (probe.hasAudio && probe.audioSamples > 0 && probe.audioBytes > 1024L))
        } catch (e: Throwable) {
            Log.w("LainyDownload", "remuxTsToMp4 err=${e.message}")
            false
        } finally {
            try { extractor.release() } catch (_: Throwable) {}
            try { muxer?.release() } catch (_: Throwable) {}
        }
    }

    private fun tryHardwareCompressKeepResolution(
        inputMp4: File,
        outputMp4: File,
        resLabel: String,
        cancelFlag: AtomicBoolean,
        onProgress: (Float, Float) -> Unit
    ): Boolean {
        val targetBitrate = when (resLabel) {
            "1080p" -> 2_200_000
            "720p" -> 1_200_000
            "480p" -> 650_000
            else -> 500_000
        }
        val inInfo = inspectMp4File(inputMp4, "pre-compress")
        if (!inInfo.hasVideo) return false

        val totalDurUs = maxOf(inInfo.videoDurationUs, inInfo.audioDurationUs)
        val estVideoBitrate = if (inInfo.videoBitrate > 0) {
            inInfo.videoBitrate
        } else if (totalDurUs >= 10_000_000L && inputMp4.length() > 0L) {
            val totalBps = ((inputMp4.length() * 8L * 1_000_000L) / totalDurUs).toInt()
            (totalBps - if (inInfo.hasAudio) 128_000 else 0).coerceAtLeast(0)
        } else {
            0
        }
        if (totalDurUs >= 10_000_000L && estVideoBitrate in 1..targetBitrate) {
            Log.i(
                "LainyDownload",
                "Skip compress: ${inputMp4.name} already compact (${estVideoBitrate / 1000} kbps <= target ${targetBitrate / 1000} kbps)"
            )
            return false
        }

        val tempAudioMp4 = File(outputMp4.parentFile, "${outputMp4.nameWithoutExtension}.aud.mp4")
        val tempRemuxMp4 = File(outputMp4.parentFile, "${outputMp4.nameWithoutExtension}.fix.mp4")
        tempAudioMp4.delete()
        tempRemuxMp4.delete()

        var usedReencodedAudio = false
        val audioSourceFile: File? = if (!inInfo.hasAudio) {
            null
        } else if (isAudioCleanlyCopyable(inInfo)) {
            inputMp4
        } else {
            Log.i(
                "LainyDownload",
                "Input audio not cleanly copyable (mime=${inInfo.audioMime}, adts=${inInfo.audioIsAdts}, aot=${inInfo.audioObjectType}, csd0=${inInfo.audioCsd0Hex}) — pre-reencoding to AAC-LC"
            )
            if (reencodeAudioTrackToTempMp4(inputMp4, tempAudioMp4, cancelFlag)) {
                usedReencodedAudio = true
                tempAudioMp4
            } else {
                inputMp4
            }
        }

        val extractor = MediaExtractor()
        var audioExtractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var inputSurface: android.view.Surface? = null
        var muxer: MediaMuxer? = null
        return try {
            extractor.setDataSource(inputMp4.absolutePath)
            var vTrack = -1
            var vFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && vTrack < 0) {
                    vTrack = i
                    vFormat = fmt
                    break
                }
            }
            if (vTrack < 0 || vFormat == null) return false

            var aTrackInSrc = -1
            var cleanAFormat: MediaFormat? = null
            if (audioSourceFile != null) {
                val aEx = MediaExtractor()
                audioExtractor = aEx
                aEx.setDataSource(audioSourceFile.absolutePath)
                for (i in 0 until aEx.trackCount) {
                    val fmt = aEx.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("audio/")) {
                        aTrackInSrc = i
                        cleanAFormat = buildCleanAudioFormat(fmt)
                        break
                    }
                }
                if (aTrackInSrc >= 0) {
                    aEx.selectTrack(aTrackInSrc)
                }
            }
            val muxAudioEnabled = aTrackInSrc >= 0 && cleanAFormat != null

            val width = vFormat.getInteger(MediaFormat.KEY_WIDTH)
            val height = vFormat.getInteger(MediaFormat.KEY_HEIGHT)
            val fps = if (vFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) vFormat.getInteger(MediaFormat.KEY_FRAME_RATE) else 24

            // Zero-copy hardware Surface encoder with max operating rate + real-time priority
            fun createEncFormat(highSpeed: Boolean): MediaFormat =
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3)
                    if (highSpeed && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                    }
                }

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                encoder.configure(createEncFormat(true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (cfgErr: Throwable) {
                Log.w("LainyDownload", "Encoder rejected KEY_OPERATING_RATE, retrying without it: ${cfgErr.message}")
                encoder.reset()
                encoder.configure(createEncFormat(false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            inputSurface = encoder.createInputSurface()
            encoder.start()

            val vMime = vFormat.getString(MediaFormat.KEY_MIME) ?: return false
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                try {
                    vFormat.setInteger(MediaFormat.KEY_PRIORITY, 0)
                    vFormat.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                } catch (_: Throwable) {}
            }
            decoder = MediaCodec.createDecoderByType(vMime)
            try {
                decoder.configure(vFormat, inputSurface, null, 0)
            } catch (_: Throwable) {
                decoder.reset()
                val baseDec = MediaFormat.createVideoFormat(vMime, width, height)
                if (vFormat.containsKey("csd-0")) baseDec.setByteBuffer("csd-0", vFormat.getByteBuffer("csd-0"))
                if (vFormat.containsKey("csd-1")) baseDec.setByteBuffer("csd-1", vFormat.getByteBuffer("csd-1"))
                decoder.configure(baseDec, inputSurface, null, 0)
            }
            decoder.start()

            muxer = MediaMuxer(outputMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var muxVTrack = -1
            val muxATrack = if (muxAudioEnabled) muxer.addTrack(cleanAFormat!!) else -1
            var muxStarted = false

            extractor.selectTrack(vTrack)
            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var decDone = false
            var encDone = false
            var baseVideoPts = -1L
            var lastVideoPts = -1L
            var firstVideoWrittenPts = -1L
            val aBuf = ByteBuffer.allocate(512 * 1024)
            val aInfo = MediaCodec.BufferInfo()
            var aDone = !muxAudioEnabled
            var baseAudioPts = -1L
            var lastAudioPts = -1L
            var firstAudioWrittenPts = -1L
            var audioSamplesWritten = 0
            var audioBytesWritten = 0L

            val startWallMs = System.currentTimeMillis()
            var lastProgEmitMs = startWallMs

            fun drainAudioUpTo(limitPtsUs: Long) {
                if (!muxStarted || aDone || muxATrack < 0) return
                val aEx = audioExtractor ?: return
                while (!aDone) {
                    val rawPts = aEx.sampleTime
                    if (rawPts < 0L) {
                        aDone = true
                        break
                    }
                    if (baseAudioPts < 0L) baseAudioPts = rawPts
                    val normPts = (rawPts - baseAudioPts).coerceAtLeast(0L)
                    if (normPts > limitPtsUs) break
                    aBuf.clear()
                    val sz = aEx.readSampleData(aBuf, 0)
                    if (sz < 0) {
                        aDone = true
                        break
                    }
                    val pts = if (lastAudioPts >= 0L && normPts <= lastAudioPts) lastAudioPts + 1L else normPts
                    lastAudioPts = pts
                    if (firstAudioWrittenPts < 0L) firstAudioWrittenPts = pts
                    aInfo.offset = 0
                    aInfo.size = sz
                    aInfo.presentationTimeUs = pts
                    aInfo.flags = if ((aEx.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else 0
                    muxer!!.writeSampleData(muxATrack, aBuf, aInfo)
                    audioSamplesWritten++
                    audioBytesWritten += sz.toLong()
                    if (!aEx.advance()) aDone = true
                }
            }

            while (!encDone) {
                if (cancelFlag.get()) {
                    outputMp4.delete()
                    return false
                }
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(5_000)
                    if (inIdx >= 0) {
                        val ib = decoder.getInputBuffer(inIdx)!!
                        val sz = extractor.readSampleData(ib, 0)
                        if (sz < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val rawPts = extractor.sampleTime.coerceAtLeast(0L)
                            if (baseVideoPts < 0L) baseVideoPts = rawPts
                            val normPts = (rawPts - baseVideoPts).coerceAtLeast(0L)
                            decoder.queueInputBuffer(inIdx, 0, sz, normPts, 0)
                            extractor.advance()
                        }
                    }
                }
                if (!decDone) {
                    val outIdx = decoder.dequeueOutputBuffer(decInfo, 5_000)
                    if (outIdx >= 0) {
                        val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (decInfo.size > 0) {
                            decoder.releaseOutputBuffer(outIdx, decInfo.presentationTimeUs.coerceAtLeast(0L) * 1000L)
                        } else {
                            decoder.releaseOutputBuffer(outIdx, false)
                        }
                        if (isEos) {
                            decDone = true
                            encoder.signalEndOfInputStream()
                        }
                    }
                }
                val encOut = encoder.dequeueOutputBuffer(encInfo, 5_000)
                when {
                    encOut == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxStarted) {
                            muxVTrack = muxer.addTrack(encoder.outputFormat)
                            muxer.start()
                            muxStarted = true
                        }
                    }
                    encOut >= 0 -> {
                        val eb = encoder.getOutputBuffer(encOut)
                        if (eb != null && encInfo.size > 0 && muxStarted &&
                            (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            val rawPts = encInfo.presentationTimeUs.coerceAtLeast(0L)
                            val pts = if (lastVideoPts >= 0L && rawPts <= lastVideoPts) lastVideoPts + 1L else rawPts
                            lastVideoPts = pts
                            if (firstVideoWrittenPts < 0L) firstVideoWrittenPts = pts
                            encInfo.presentationTimeUs = pts
                            eb.position(encInfo.offset)
                            eb.limit(encInfo.offset + encInfo.size)
                            muxer.writeSampleData(muxVTrack, eb, encInfo)
                            // Interleave audio slightly ahead of video so MP4 stays playback-smooth
                            drainAudioUpTo(pts + 500_000L)

                            val nowMs = System.currentTimeMillis()
                            if (nowMs - lastProgEmitMs >= 350L && totalDurUs > 500_000L) {
                                val pct = (pts.toFloat() / totalDurUs.toFloat()).coerceIn(0f, 0.99f)
                                val elapsedSec = ((nowMs - startWallMs).coerceAtLeast(100L)) / 1000.0
                                val speedX = ((pts / 1_000_000.0) / elapsedSec).toFloat().coerceAtLeast(0f)
                                onProgress(pct, speedX)
                                lastProgEmitMs = nowMs
                            }
                        }
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encDone = true
                        }
                        encoder.releaseOutputBuffer(encOut, false)
                    }
                }
            }

            if (muxStarted && muxAudioEnabled) {
                drainAudioUpTo(Long.MAX_VALUE)
            }
            if (!muxStarted) return false
            muxer.stop()
            muxer.release()
            muxer = null

            Log.i(
                "LainyDownload",
                "Compress mux stats: vPts=[$firstVideoWrittenPts..$lastVideoPts] aPts=[$firstAudioWrittenPts..$lastAudioPts] aSamples=$audioSamplesWritten aBytes=$audioBytesWritten reencAudio=$usedReencodedAudio"
            )

            var outInfo = inspectMp4File(outputMp4, "post-compress")
            fun audioVerified(info: Mp4InspectResult): Boolean {
                if (!inInfo.hasAudio) return true
                val ptsDelta = if (info.firstAudioPtsUs >= 0L && info.firstVideoPtsUs >= 0L) {
                    kotlin.math.abs(info.firstAudioPtsUs - info.firstVideoPtsUs)
                } else Long.MAX_VALUE
                return info.hasAudio &&
                    info.audioSamples > 0 &&
                    info.audioBytes > 1024L &&
                    info.audioCsd0Hex.length >= 4 &&
                    info.audioDurationUs > 500_000L &&
                    info.audioDurationUs >= (info.videoDurationUs * 0.5).toLong() &&
                    ptsDelta <= 2_000_000L
            }

            if (inInfo.hasAudio && !audioVerified(outInfo) && !usedReencodedAudio) {
                Log.w("LainyDownload", "Copied audio failed verification — re-encoding audio to AAC-LC and remuxing")
                if (reencodeAudioTrackToTempMp4(inputMp4, tempAudioMp4, cancelFlag) &&
                    remuxVideoWithSeparateAudio(outputMp4, tempAudioMp4, tempRemuxMp4)
                ) {
                    outputMp4.delete()
                    if (!tempRemuxMp4.renameTo(outputMp4)) {
                        tempRemuxMp4.copyTo(outputMp4, overwrite = true)
                        tempRemuxMp4.delete()
                    }
                    outInfo = inspectMp4File(outputMp4, "post-compress-aac-fix")
                }
            }

            val videoOk = outInfo.hasVideo && outInfo.videoDurationUs > 500_000L
            val audioOk = audioVerified(outInfo)
            val smaller = outputMp4.length() < inputMp4.length()
            if (videoOk && audioOk && smaller) {
                onProgress(1f, ((totalDurUs / 1_000_000.0) / ((System.currentTimeMillis() - startWallMs).coerceAtLeast(100L) / 1000.0)).toFloat())
                Log.i("LainyDownload", "tryHardwareCompress OK ${inputMp4.length()} -> ${outputMp4.length()} bytes (audio=$audioOk)")
                true
            } else {
                Log.w("LainyDownload", "tryHardwareCompress rejected videoOk=$videoOk audioOk=$audioOk smaller=$smaller (${inputMp4.length()} -> ${outputMp4.length()}) — keeping lossless MP4")
                false
            }
        } catch (e: Throwable) {
            Log.w("LainyDownload", "tryHardwareCompress err=${e.message}")
            false
        } finally {
            try { decoder?.stop(); decoder?.release() } catch (_: Throwable) {}
            try { encoder?.stop(); encoder?.release() } catch (_: Throwable) {}
            try { inputSurface?.release() } catch (_: Throwable) {}
            try { muxer?.release() } catch (_: Throwable) {}
            try { audioExtractor?.release() } catch (_: Throwable) {}
            try { extractor.release() } catch (_: Throwable) {}
            try { tempAudioMp4.delete() } catch (_: Throwable) {}
            try { tempRemuxMp4.delete() } catch (_: Throwable) {}
        }
    }

    companion object {
        init {
            try {
                System.setProperty("http.keepAlive", "true")
                System.setProperty("http.maxConnections", "12")
            } catch (_: Throwable) {}
        }

        fun formatBytes(bytes: Long): String {
            val kb = 1024.0
            val mb = kb * 1024.0
            val gb = mb * 1024.0
            val b = bytes.toDouble()
            return when {
                b >= gb -> String.format("%.2f %s", b / gb, I18n.tr("ГБ", "GB"))
                b >= mb -> String.format("%.1f %s", b / mb, I18n.tr("МБ", "MB"))
                b >= kb -> String.format("%.0f %s", b / kb, I18n.tr("КБ", "KB"))
                else -> "$bytes ${I18n.tr("Б", "B")}"
            }
        }

        fun formatSpeed(speedBps: Long): String =
            "${formatBytes(speedBps)}${I18n.tr("/с", "/s")}"

        fun formatBytesPair(downloaded: Long, total: Long): String {
            val kb = 1024.0
            val mb = kb * 1024.0
            val gb = mb * 1024.0
            val d = downloaded.toDouble()
            val t = total.toDouble()
            return when {
                t >= gb && (d >= gb || downloaded == 0L) ->
                    String.format("%.2f / %.2f %s", d / gb, t / gb, I18n.tr("ГБ", "GB"))
                t >= mb && (d >= mb || downloaded == 0L) ->
                    String.format("%.1f / %.1f %s", d / mb, t / mb, I18n.tr("МБ", "MB"))
                t >= kb && d < mb ->
                    String.format("%.0f / %.0f %s", d / kb, t / kb, I18n.tr("КБ", "KB"))
                else -> "${formatBytes(downloaded)} / ${formatBytes(total)}"
            }
        }

        fun formatTaskStatus(t: DownloadTaskSnapshot): String = when (t.status) {
            DownloadStatus.QUEUED -> I18n.tr("В очереди", "Queued")
            DownloadStatus.RESOLVING -> I18n.tr("Получение потока...", "Fetching stream...")
            DownloadStatus.DOWNLOADING -> {
                val pct = when {
                    t.totalSegments > 0 -> ((t.completedSegments.toFloat() / t.totalSegments.toFloat()) * 100f).toInt()
                    t.totalBytes > 0L -> ((t.downloadedBytes.toDouble() / t.totalBytes.toDouble()) * 100.0).toInt()
                    else -> (t.progress * 100f).toInt()
                }.coerceIn(0, 100)
                val parts = ArrayList<String>(3)
                if (t.totalSegments > 0) {
                    parts.add("${t.completedSegments} / ${t.totalSegments} ${I18n.tr("сегм.", "seg.")}")
                }
                if (t.totalBytes > 0L && (t.totalBytesKnown || t.completedSegments >= 3)) {
                    parts.add("${formatBytesPair(t.downloadedBytes, t.totalBytes)} ($pct%)")
                } else if (t.downloadedBytes > 0L) {
                    parts.add("${formatBytes(t.downloadedBytes)} ($pct%)")
                } else {
                    parts.add("$pct%")
                }
                if (t.speedBps > 0L) parts.add(formatSpeed(t.speedBps))
                "${I18n.tr("Скачивание...", "Downloading...")} ${parts.joinToString(" • ")}"
            }
            DownloadStatus.REMUXING -> I18n.tr("Сборка MP4...", "Building MP4...")
            DownloadStatus.COMPRESSING -> {
                val prefix = I18n.tr("Сжатие...", "Compressing...")
                if (t.compressProgress > 0f) {
                    val pct = (t.compressProgress * 100f).toInt().coerceIn(0, 100)
                    if (t.compressSpeedX >= 0.05f) {
                        String.format("%s %d%% • %.1fx", prefix, pct, t.compressSpeedX)
                    } else {
                        "$prefix $pct%"
                    }
                } else {
                    prefix
                }
            }
            DownloadStatus.COMPLETED -> "${I18n.tr("Завершено", "Completed")} • ${formatBytes(t.fileSizeBytes)}"
            DownloadStatus.ERROR -> "⚠ ${t.errorMessage ?: "Error"}"
            DownloadStatus.CANCELLED -> I18n.tr("Отменено", "Cancelled")
        }

        fun formatMmSs(sec: Int): String {
            val s = sec.coerceAtLeast(0)
            val h = s / 3600
            val m = (s % 3600) / 60
            val r = s % 60
            return if (h > 0) String.format("%d:%02d:%02d", h, m, r) else String.format("%02d:%02d", m, r)
        }

        fun slugifyDub(name: String): String {
            val map = mapOf(
                'а' to "a", 'б' to "b", 'в' to "v", 'г' to "g", 'д' to "d",
                'е' to "e", 'ё' to "e", 'ж' to "zh", 'з' to "z", 'и' to "i",
                'й' to "i", 'к' to "k", 'л' to "l", 'м' to "m", 'н' to "n",
                'о' to "o", 'п' to "p", 'р' to "r", 'с' to "s", 'т' to "t",
                'у' to "u", 'ф' to "f", 'х' to "kh", 'ц' to "ts", 'ч' to "ch",
                'ш' to "sh", 'щ' to "shch", 'ъ' to "", 'ы' to "y", 'ь' to "",
                'э' to "e", 'ю' to "yu", 'я' to "ya"
            )
            val sb = StringBuilder()
            var lastDash = false
            for (ch in name.trim().lowercase()) {
                val mapped = map[ch]
                when {
                    mapped != null -> {
                        if (mapped.isNotEmpty()) {
                            sb.append(mapped)
                            lastDash = false
                        }
                    }
                    ch in 'a'..'z' || ch in '0'..'9' || ch == '_' -> {
                        sb.append(ch)
                        lastDash = false
                    }
                    else -> {
                        if (!lastDash && sb.isNotEmpty()) {
                            sb.append('-')
                            lastDash = true
                        }
                    }
                }
            }
            val res = sb.toString().trim('-', '_').take(48)
            return res.ifEmpty { "dub" }
        }

        fun openConn(url: String, referer: String?, origin: String?, timeoutMs: Int): HttpURLConnection {
            return (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = timeoutMs
                setRequestProperty("User-Agent", AnimeApi.KODIK_BROWSER_USER_AGENT)
                setRequestProperty("Connection", "keep-alive")
                if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
                if (!origin.isNullOrBlank()) setRequestProperty("Origin", origin)
            }
        }

        fun fetchTextWithMeta(url: String, referer: String?, origin: String?, timeoutMs: Int = 15_000): Triple<String, Int, String> {
            val conn = openConn(url, referer, origin, timeoutMs).apply {
                connectTimeout = 12_000
            }
            return try {
                val code = conn.responseCode
                val finalUrl = conn.url?.toString() ?: url
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code finalUrl=$finalUrl")
                }
                Triple(body, code, finalUrl)
            } finally {
                conn.disconnect()
            }
        }

        fun fetchText(url: String, referer: String?, origin: String?): String =
            fetchTextWithMeta(url, referer, origin, 20_000).first

        fun fetchBytes(url: String, referer: String?, origin: String?): ByteArray {
            val conn = openConn(url, referer, origin, 30_000)
            return try {
                val cap = conn.contentLength.takeIf { it in 1024..(64 * 1024 * 1024) } ?: (256 * 1024)
                val out = ByteArrayOutputStream(cap)
                val buf = ByteArray(64 * 1024)
                // Closing inputStream without conn.disconnect() returns socket to Keep-Alive pool
                conn.inputStream.use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
                out.toByteArray()
            } catch (e: Throwable) {
                try { conn.disconnect() } catch (_: Throwable) {}
                throw e
            }
        }

        fun urlOrigin(url: String): String {
            val i = url.indexOf("://")
            if (i < 0) return "https://kodik.ydns.eu"
            val after = i + 3
            val end = url.indexOf('/', after).let { if (it >= 0) it else url.length }
            return url.substring(0, end)
        }

        fun resolveRelativeUrl(baseUrl: String, raw: String): String {
            val t = raw.trim()
            return when {
                t.startsWith("http://") || t.startsWith("https://") -> t
                t.startsWith("//") -> "https:$t"
                t.startsWith("/") -> urlOrigin(baseUrl) + t
                else -> {
                    val noQ = baseUrl.substringBefore('?')
                    val slash = noQ.lastIndexOf('/')
                    val cleanRel = t.removePrefix("./")
                    (if (slash >= 0) noQ.substring(0, slash + 1) else urlOrigin(baseUrl) + "/") + cleanRel
                }
            }
        }

        fun probeAvailableResolutions(spec: DownloadSourceSpec, episodeNumber: Int): List<String> {
            val streams = resolveEpisodeStreams(spec, episodeNumber)
            val labels = listOf("360p", "480p", "720p", "1080p").filter { lbl ->
                streams.any { it.resolution == lbl }
            }
            if (labels.isEmpty()) throw IllegalStateException("Не удалось определить доступные качества")
            return labels
        }

        fun pickStreamForResolution(streams: List<ResolvedStream>, preferred: String): ResolvedStream? {
            streams.firstOrNull { it.resolution == preferred }?.let { return it }
            val order = if (preferred == "1080p") {
                listOf("1080p", "720p", "480p", "360p")
            } else {
                listOf("720p", "1080p", "480p", "360p")
            }
            for (fb in order) {
                streams.firstOrNull { it.resolution == fb }?.let { return it }
            }
            return streams.firstOrNull()
        }

        fun resolveEpisodeStreams(spec: DownloadSourceSpec, episodeNumber: Int): List<ResolvedStream> {
            return when (spec) {
                is DownloadSourceSpec.AniLiberty -> {
                    val ep = spec.episode
                    val out = ArrayList<ResolvedStream>()
                    listOf("480p" to ep.hls480, "720p" to ep.hls720, "1080p" to ep.hls1080).forEach { (lbl, u) ->
                        val clean = u?.trim().orEmpty()
                        if (clean.isNotEmpty()) {
                            val norm = if (clean.startsWith("//")) "https:$clean" else clean
                            out.add(
                                ResolvedStream(
                                    lbl,
                                    norm,
                                    "https://aniliberty.top/",
                                    "https://aniliberty.top",
                                    norm.contains(".m3u8")
                                )
                            )
                        }
                    }
                    if (out.size == 1 && out[0].isHls) {
                        try {
                            val txt = fetchText(out[0].url, out[0].referer, out[0].origin)
                            if (txt.contains("#EXT-X-STREAM-INF")) {
                                val v = parseM3u8Variants(out[0].url, txt, out[0].referer, out[0].origin)
                                if (v.isNotEmpty()) return v
                            }
                        } catch (_: Throwable) {}
                    }
                    if (out.isEmpty()) throw IllegalStateException("У этой серии AniLiberty нет HLS-потоков")
                    out
                }
                is DownloadSourceSpec.Kodik -> resolveKodikStreams(spec.embedUrl, episodeNumber, spec.isMovie)
            }
        }

        private fun postKodikVideoInfo(
            activeOrigin: String,
            activeUrl: String,
            endpoints: List<String>,
            vType: String,
            vId: String,
            vHash: String,
            paramsObj: JSONObject
        ): JSONObject? {
            val rawRef = paramsObj.optString("ref", "")
            val decodedRef = if (rawRef.contains('%')) {
                try { URLDecoder.decode(rawRef, "UTF-8") } catch (_: Throwable) { rawRef }
            } else rawRef
            val badUser = paramsObj.optString("bad_user", "").ifBlank { "false" }
            val form = listOf(
                "hash" to vHash,
                "id" to vId,
                "type" to vType,
                "d" to paramsObj.optString("d", ""),
                "d_sign" to paramsObj.optString("d_sign", ""),
                "pd" to paramsObj.optString("pd", ""),
                "pd_sign" to paramsObj.optString("pd_sign", ""),
                "ref" to decodedRef,
                "ref_sign" to paramsObj.optString("ref_sign", ""),
                "bad_user" to badUser,
                "cdn_is_working" to "true",
                "info" to "{}"
            ).joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }

            for (ep in endpoints) {
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL("$activeOrigin$ep").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = 12_000
                        readTimeout = 15_000
                        setRequestProperty("User-Agent", AnimeApi.KODIK_BROWSER_USER_AGENT)
                        setRequestProperty("Referer", activeUrl)
                        setRequestProperty("Origin", activeOrigin)
                        setRequestProperty("X-Requested-With", "XMLHttpRequest")
                        setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    }
                    OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(form) }
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val txt = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                    if (code !in 200..299) {
                        Log.w("LainyDownload", "Kodik POST $ep HTTP $code snip=${txt.take(200)}")
                        continue
                    }
                    val parsed = JSONObject(txt)
                    if (parsed.has("links")) {
                        Log.i("LainyDownload", "Kodik POST $ep HTTP $code OK type=$vType id=$vId")
                        return parsed
                    }
                    Log.w("LainyDownload", "Kodik POST $ep HTTP $code missing links snip=${txt.take(200)}")
                } catch (e: Throwable) {
                    Log.w("LainyDownload", "Kodik POST $ep err=${e.message}")
                } finally {
                    conn?.disconnect()
                }
            }
            return null
        }

        private fun resolveKodikStreams(embedUrl: String, episodeNumber: Int, isMovie: Boolean): List<ResolvedStream> {
            fun cleanErr(): String = I18n.tr(
                "Не удалось получить доступные качества",
                "Failed to fetch available qualities"
            )
            val baseUrl = AnimeApi.normalizeKodikUrl(embedUrl)
            if (baseUrl.isBlank()) throw IllegalStateException(cleanErr())
            val first = try {
                fetchTextWithMeta(baseUrl, "https://kodik.ydns.eu/", null, 15_000)
            } catch (e1: Throwable) {
                try {
                    fetchTextWithMeta(baseUrl, "https://shikimori.io/", null, 15_000)
                } catch (e2: Throwable) {
                    Log.w("LainyDownload", "Kodik GET $baseUrl failed: ${e1.message} / ${e2.message}")
                    throw IllegalStateException(cleanErr())
                }
            }
            var html = first.first
            val initialCode = first.second
            var activeUrl = first.third
            var iframeUnwrapped = false

            // Unwrap wrapper iframe (e.g. kodik.ydns.eu) when urlParams is not on the outer page
            if (!html.contains("urlParams")) {
                extractKodikIframeSrc(html)?.let { innerUrl ->
                    try {
                        val inner = fetchTextWithMeta(innerUrl, activeUrl, null, 15_000)
                        iframeUnwrapped = true
                        Log.i("LainyDownload", "Kodik unwrapped iframe HTTP ${inner.second} $innerUrl -> ${inner.third}")
                        activeUrl = inner.third
                        html = inner.first
                    } catch (e: Throwable) {
                        Log.w("LainyDownload", "Kodik iframe fetch failed $innerUrl: ${e.message}")
                    }
                }
            }
            Log.i("LainyDownload", "Kodik page initial=$baseUrl final=$activeUrl HTTP=$initialCode iframeUnwrapped=$iframeUnwrapped hasUrlParams=${html.contains("urlParams")}")

            val paramsObj = extractKodikUrlParams(html) ?: run {
                Log.w("LainyDownload", "Kodik missing urlParams on $activeUrl")
                throw IllegalStateException(cleanErr())
            }
            var (vType, vId, vHash) = extractKodikVideoInfo(html, activeUrl) ?: run {
                Log.w("LainyDownload", "Kodik missing videoInfo on $activeUrl")
                throw IllegalStateException(cleanErr())
            }

            val activeOrigin = urlOrigin(activeUrl)
            val epInfo = if (!isMovie) extractKodikEpisodeInfo(html, episodeNumber) else null
            if (epInfo != null) {
                vType = "seria"
                vId = epInfo.first
                vHash = epInfo.second
            }
            Log.i("LainyDownload", "Kodik target ep=$episodeNumber type=$vType id=$vId hash=$vHash")

            val endpoints = ArrayList<String>()
            endpoints.addAll(detectKodikEndpoints(html, activeOrigin, activeUrl))
            for (ep in listOf("/ftor", "/gvi", "/get-video-info")) {
                if (ep !in endpoints) endpoints.add(ep)
            }

            var json = postKodikVideoInfo(activeOrigin, activeUrl, endpoints, vType, vId, vHash, paramsObj)
            if (json == null && !isMovie && epInfo != null && !activeUrl.contains("/seria/")) {
                val epUrl = "${activeOrigin.trimEnd('/')}/seria/${epInfo.first}/${epInfo.second}/720p"
                try {
                    val epRes = fetchTextWithMeta(epUrl, activeUrl, null, 15_000)
                    Log.i("LainyDownload", "Kodik fallback ep GET HTTP ${epRes.second} ${epRes.third}")
                    val epParams = extractKodikUrlParams(epRes.first)
                    val epVi = extractKodikVideoInfo(epRes.first, epRes.third)
                    if (epParams != null && epVi != null) {
                        json = postKodikVideoInfo(
                            urlOrigin(epRes.third),
                            epRes.third,
                            endpoints,
                            epVi.first,
                            epVi.second,
                            epVi.third,
                            epParams
                        )
                    }
                } catch (e: Throwable) {
                    Log.w("LainyDownload", "Kodik fallback ep GET failed: ${e.message}")
                }
            }
            val links = json?.optJSONObject("links") ?: throw IllegalStateException(cleanErr())
            var out = ArrayList<ResolvedStream>()
            val keys = links.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val label = when (k.trim()) {
                    "1080", "1080p" -> "1080p"
                    "720", "720p" -> "720p"
                    "480", "480p" -> "480p"
                    "360", "360p" -> "360p"
                    else -> continue
                }
                val arr = links.optJSONArray(k) ?: continue
                for (i in 0 until arr.length()) {
                    val rawSrc = arr.optJSONObject(i)?.optString("src", "").orEmpty()
                    val decoded = decodeKodikLink(rawSrc) ?: continue
                    val norm = if (decoded.startsWith("//")) "https:$decoded" else decoded
                    if (!norm.startsWith("http://") && !norm.startsWith("https://")) continue
                    if (out.none { it.resolution == label }) {
                        out.add(
                            ResolvedStream(
                                label,
                                norm,
                                activeUrl,
                                activeOrigin,
                                norm.contains(".m3u8") || norm.contains(":hls:")
                            )
                        )
                        break
                    }
                }
            }
            if (out.size == 1 && out[0].isHls) {
                try {
                    val m3u8 = fetchText(out[0].url, out[0].referer, out[0].origin)
                    if (m3u8.contains("#EXT-X-STREAM-INF")) {
                        val variants = parseM3u8Variants(out[0].url, m3u8, out[0].referer, out[0].origin)
                        if (variants.isNotEmpty()) {
                            out = ArrayList(variants)
                        }
                    }
                } catch (_: Throwable) {}
            }
            if (out.isEmpty()) throw IllegalStateException(cleanErr())
            return out.sortedBy {
                when (it.resolution) {
                    "360p" -> 0
                    "480p" -> 1
                    "720p" -> 2
                    "1080p" -> 3
                    else -> 4
                }
            }
        }

        private fun extractKodikIframeSrc(html: String): String? {
            val regex = Regex("<iframe\\b[^>]*>", RegexOption.IGNORE_CASE)
            for (m in regex.findAll(html)) {
                val src = Regex("""src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                    .find(m.value)?.groupValues?.getOrNull(1)?.trim() ?: continue
                val norm = if (src.startsWith("//")) "https:$src" else src
                val nl = norm.lowercase()
                if ((nl.startsWith("http://") || nl.startsWith("https://")) &&
                    (nl.contains("kodik") || nl.contains("aniqit") || nl.contains("/serial/") || nl.contains("/video/") || nl.contains("/seria/"))
                ) {
                    return norm
                }
            }
            return null
        }

        private fun isHtmlTagStart(lower: String, lt: Int, tagWithLt: String): Boolean {
            if (!lower.startsWith(tagWithLt, lt)) return false
            val nextIdx = lt + tagWithLt.length
            if (nextIdx >= lower.length) return false
            val ch = lower[nextIdx]
            return ch.isWhitespace() || ch == '>' || ch == '/'
        }

        private fun skipTagBlock(lower: String, start: Int, tagName: String): Int {
            val gt = lower.indexOf('>', start)
            if (gt < 0) return lower.length
            val tagHead = lower.substring(start, gt)
            if (tagHead.trimEnd().endsWith('/')) {
                return gt + 1
            }
            val closeIdx = lower.indexOf("</$tagName", gt + 1)
            if (closeIdx < 0) return lower.length
            val closeGt = lower.indexOf('>', closeIdx)
            return if (closeGt < 0) lower.length else closeGt + 1
        }

        private fun extractSelectBlockByClass(html: String, markerClass: String): String? {
            val lower = html.lowercase()
            val needle = markerClass.lowercase()
            var pos = 0
            val len = lower.length
            while (pos < len) {
                val lt = lower.indexOf('<', pos)
                if (lt < 0) break
                if (isHtmlTagStart(lower, lt, "<style")) {
                    pos = skipTagBlock(lower, lt, "style")
                    continue
                }
                if (isHtmlTagStart(lower, lt, "<script")) {
                    pos = skipTagBlock(lower, lt, "script")
                    continue
                }
                if (lower.startsWith("<!--", lt)) {
                    val ec = lower.indexOf("-->", lt + 4)
                    pos = if (ec < 0) len else ec + 3
                    continue
                }
                val gt = html.indexOf('>', lt)
                if (gt < 0) break
                val tagEnd = gt + 1
                val tag = html.substring(lt, tagEnd)
                if (!tag.startsWith("</")) {
                    val cls = Regex("""class=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(tag)?.groupValues?.getOrNull(1)
                    if (cls != null && cls.lowercase().contains(needle)) {
                        val selStart = lower.indexOf("<select", lt)
                        if (selStart < 0) return null
                        val selEnd = lower.indexOf("</select>", selStart)
                        if (selEnd < 0) return null
                        return html.substring(selStart, selEnd + "</select>".length)
                    }
                }
                pos = tagEnd
            }
            return null
        }

        private fun extractKodikEpisodeInfo(html: String, targetEp: Int): Pair<String, String>? {
            val block = extractSelectBlockByClass(html, "serial-series-box") ?: return null
            val optRegex = Regex("<option\\b[^>]*>", RegexOption.IGNORE_CASE)
            var firstPair: Pair<String, String>? = null
            for (m in optRegex.findAll(block)) {
                val tag = m.value
                val ep = Regex("""value=["']?(\d+)["']?""", RegexOption.IGNORE_CASE).find(tag)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                val id = Regex("""data-id=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(tag)?.groupValues?.getOrNull(1)?.trim()
                val hash = Regex("""data-hash=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(tag)?.groupValues?.getOrNull(1)?.trim()
                if (!id.isNullOrBlank() && !hash.isNullOrBlank()) {
                    if (firstPair == null) firstPair = id to hash
                    if (ep == targetEp) return id to hash
                }
            }
            return firstPair
        }

        private fun extractKodikUrlParams(html: String): JSONObject? {
            val m = Regex("""urlParams\s*=\s*['"](\{.*?\})['"]""", RegexOption.DOT_MATCHES_ALL).find(html)
                ?: Regex("""urlParams\s*=\s*(\{.*?\})""", RegexOption.DOT_MATCHES_ALL).find(html)
                ?: return null
            return try { JSONObject(m.groupValues[1]) } catch (_: Throwable) { null }
        }

        private fun extractKodikVideoInfo(html: String, pageUrl: String): Triple<String, String, String>? {
            fun findJs(name: String): String? =
                Regex("""$name\s*=\s*['"]([^'"]+)['"]""").find(html)?.groupValues?.getOrNull(1)
            var t = findJs("vInfo\\.type") ?: findJs("videoInfo\\.type").orEmpty()
            var id = findJs("vInfo\\.id") ?: findJs("videoInfo\\.id").orEmpty()
            var h = findJs("vInfo\\.hash") ?: findJs("videoInfo\\.hash").orEmpty()
            if (t.isBlank() || id.isBlank() || h.isBlank()) {
                val parts = pageUrl.substringBefore('?').split('/').filter { it.isNotEmpty() }
                val pos = parts.indexOfFirst { it == "seria" || it == "video" || it == "serial" }
                if (pos >= 0 && pos + 2 < parts.size) {
                    if (t.isBlank()) t = parts[pos]
                    if (id.isBlank()) id = parts[pos + 1]
                    if (h.isBlank()) h = parts[pos + 2]
                }
            }
            return if (t.isNotBlank() && id.isNotBlank() && h.isNotBlank()) Triple(t, id, h) else null
        }

        private fun isValidEndpointPath(s: String): Boolean {
            if (s.length !in 2..32 || !s.startsWith("/")) return false
            val low = s.lowercase()
            if (low.endsWith(".js") || low.endsWith(".css") || low.endsWith(".png") ||
                low.endsWith(".jpg") || low.endsWith(".svg") || low.endsWith(".html")
            ) return false
            return s.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '/' || it == '_' || it == '-' }
        }

        private fun detectKodikEndpoints(html: String, origin: String, referer: String): List<String> {
            val prioritized = ArrayList<String>()
            val fallback = ArrayList<String>()
            val jsUrls = ArrayList<String>()
            val scriptRegex = Regex("""<script\b[^>]*src=["']([^"']+)["'][^>]*>""", RegexOption.IGNORE_CASE)
            for (m in scriptRegex.findAll(html)) {
                val src = m.groupValues[1]
                val sl = src.lowercase()
                if (sl.contains("player_single") || sl.contains("app.serial") ||
                    sl.contains("app.video") || sl.contains("/assets/js/app.")
                ) {
                    val full = resolveRelativeUrl("$origin/", src)
                    if (full !in jsUrls) {
                        jsUrls.add(full)
                        if (jsUrls.size >= 3) break
                    }
                }
            }
            val atobRegex = Regex("""atob\(\s*["']([^"']+)["']\s*\)""")
            for (jsUrl in jsUrls) {
                val js = try { fetchText(jsUrl, referer, null) } catch (_: Throwable) { continue }
                for (m in atobRegex.findAll(js)) {
                    val decoded = try {
                        String(Base64.decode(m.groupValues[1], Base64.DEFAULT), Charsets.UTF_8)
                    } catch (_: Throwable) {
                        continue
                    }
                    if (!isValidEndpointPath(decoded)) continue
                    val start = (m.range.first - 120).coerceAtLeast(0)
                    val end = (m.range.last + 120).coerceAtMost(js.length)
                    val ctx = js.substring(start, end)
                    val high = ctx.contains("POST") || ctx.contains("ajax") ||
                        ctx.contains("videoInfo") || ctx.contains("vInfo")
                    if (high) {
                        if (decoded !in prioritized) prioritized.add(decoded)
                    } else if (decoded !in fallback) {
                        fallback.add(decoded)
                    }
                }
            }
            for (f in fallback) if (f !in prioritized) prioritized.add(f)
            return prioritized
        }

        fun decodeKodikLink(encoded: String): String? {
            val trimmed = encoded.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith("http://") || trimmed.startsWith("https://") || trimmed.startsWith("//")) return trimmed
            for (shift in 0 until 26) {
                val shifted = buildString(trimmed.length) {
                    for (c in trimmed) {
                        when (c) {
                            in 'a'..'z' -> append(('a' + ((c - 'a' + shift) % 26)))
                            in 'A'..'Z' -> append(('A' + ((c - 'A' + shift) % 26)))
                            else -> append(c)
                        }
                    }
                }
                try {
                    val normB64 = shifted.replace('-', '+').replace('_', '/')
                    val s = String(Base64.decode(normB64, Base64.DEFAULT), Charsets.UTF_8)
                    if (s.contains("http://") || s.contains("https://") || s.startsWith("//") || s.contains(".m3u8") || s.contains(".mp4")) {
                        return s
                    }
                } catch (_: Throwable) {}
            }
            return null
        }

        private fun parseM3u8Variants(url: String, text: String, referer: String?, origin: String?): List<ResolvedStream> {
            val out = ArrayList<ResolvedStream>()
            val lines = text.lines().map { it.trim() }
            for (i in lines.indices) {
                val line = lines[i]
                if (!line.startsWith("#EXT-X-STREAM-INF:")) continue
                val h = Regex("""RESOLUTION=\d+x(\d+)""").find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                val next = lines.drop(i + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: continue
                val label = when {
                    h >= 900 -> "1080p"
                    h >= 600 -> "720p"
                    h >= 400 -> "480p"
                    else -> "360p"
                }
                if (out.none { it.resolution == label }) {
                    out.add(ResolvedStream(label, resolveRelativeUrl(url, next), referer, origin, true))
                }
            }
            return out
        }

        private fun extractM3u8Attr(line: String, name: String): String? =
            Regex("""$name="([^"]+)"""").find(line)?.groupValues?.getOrNull(1)
                ?: Regex("""$name=([^,\s]+)""").find(line)?.groupValues?.getOrNull(1)

        private fun parseHex16(s: String): ByteArray? {
            val h = s.trim().removePrefix("0x").removePrefix("0X")
            if (h.length != 32) return null
            return ByteArray(16) { i -> h.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }
    }
}
