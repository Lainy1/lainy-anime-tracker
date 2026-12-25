package com.aniliberty.tracker

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException

data class FetchedMetadata(
    val shikimoriId: Long? = null,
    val posterUrl: String? = null,
    val thumbUrl: String? = null,
    val description: String? = null,
    val episodesTotal: Int? = null,
    val episodesAired: Int? = null,
    val year: Int? = null,
    val genres: List<String> = emptyList(),
    val releaseType: String? = null,
    val ageRating: String? = null,
    val trailerUrl: String? = null,
    val trailerWatchUrl: String? = null,
    val fromShikimori: Boolean = false,
    val replaceExistingMeta: Boolean = false
)

sealed class DirectLookup {
    data class ShikimoriId(val id: Long) : DirectLookup()
    data class AniLibertyRelease(val key: String) : DirectLookup()
}

data class ReleaseUpdate(
    val tagName: String,
    val downloadUrl: String,
    val body: String = "",
    val htmlUrl: String = ""
)

data class SearchReleasesResult(
    val items: List<AnimeRelease>,
    val warning: String? = null,
    val hasMore: Boolean = false,
    val page: Int = 1
)

private val FALLBACK_CATALOG_GENRES: List<CatalogGenre> by lazy {
    listOf(
        CatalogGenre(1L, "Экшен", "Action"),
        CatalogGenre(2L, "Приключения", "Adventure"),
        CatalogGenre(4L, "Комедия", "Comedy"),
        CatalogGenre(7L, "Детектив", "Mystery"),
        CatalogGenre(8L, "Драма", "Drama"),
        CatalogGenre(9L, "Этти", "Ecchi"),
        CatalogGenre(10L, "Фэнтези", "Fantasy"),
        CatalogGenre(13L, "Исторический", "Historical"),
        CatalogGenre(14L, "Ужасы", "Horror"),
        CatalogGenre(17L, "Боевые искусства", "Martial Arts"),
        CatalogGenre(18L, "Меха", "Mecha"),
        CatalogGenre(19L, "Музыка", "Music"),
        CatalogGenre(22L, "Романтика", "Romance"),
        CatalogGenre(23L, "Школа", "School"),
        CatalogGenre(24L, "Фантастика", "Sci-Fi"),
        CatalogGenre(25L, "Сёдзё", "Shoujo"),
        CatalogGenre(27L, "Сёнен", "Shounen"),
        CatalogGenre(30L, "Спорт", "Sports"),
        CatalogGenre(36L, "Повседневность", "Slice of Life"),
        CatalogGenre(37L, "Сверхъестественное", "Supernatural"),
        CatalogGenre(38L, "Военное", "Military"),
        CatalogGenre(40L, "Психологическое", "Psychological"),
        CatalogGenre(41L, "Триллер", "Thriller"),
        CatalogGenre(42L, "Сэйнэн", "Seinen"),
        CatalogGenre(62L, "Исэкай", "Isekai")
    ).sortedBy { it.nameRu.lowercase() }
}

object AnimeApi {
    private val USER_AGENT: String = "LainyAnimeTracker/${BuildConfig.VERSION_NAME}"
    val SHIKIMORI_USER_AGENT: String = "LainyAnimeTracker/${BuildConfig.VERSION_NAME}"
    const val SHIKIMORI_OAUTH_REDIRECT_URI: String = "urn:ietf:wg:oauth:2.0:oob"
    private const val SHIKIMORI_CONNECT_TIMEOUT_MS = 8_000
    private const val SHIKIMORI_READ_TIMEOUT_MS = 20_000
    private const val SHIKIMORI_PROXY_COOLDOWN_MS = 10L * 60L * 1000L
    private const val CATALOG_GENRES_CACHE_FILE = "shikimori_genres_cache.json"
    private const val SEARCH_PROXY_URL = "https://functions.yandexcloud.net/d4evspshn7e16uffl7tp"
    private const val ANILIBRIA_V3_BASE_URL = "https://api.anilibria.tv"
    private const val ANILIBRIA_MEDIA_BASE_URL = "https://anilibria.tv"
    const val KODIK_WIDGET_HOST = "kodik.ydns.eu"
    const val KODIK_WIDGET_BASE_URL = "https://kodik.ydns.eu"
    private const val KODIK_GET_PLAYER_API_URL = "https://v1.kod-api.com/get-player"
    private val KODIK_SEARCH_API_URLS = listOf(
        "https://kodikapi.com/search",
        "https://kodik-api.com/search"
    )
    private const val KODIK_ADD_PLAYER_TOKEN = "447d179e875efe44217f20d1ee2146be"
    const val KODIK_BROWSER_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.6478.122 Mobile Safari/537.36"

    fun kodikWidgetUrl(numericId: Long): String =
        "$KODIK_WIDGET_BASE_URL/?shikimoriID=$numericId&noEmbed"

    fun isAnyKodikHost(host: String?): Boolean {
        val h = host?.trim()?.lowercase()?.substringBefore(':') ?: return false
        return h == "kodik.ydns.eu" || h.endsWith(".kodik.ydns.eu") ||
            h == "kodikplayer.com" || h.endsWith(".kodikplayer.com") ||
            h == "kodik.cc" || h.endsWith(".kodik.cc") ||
            h == "kodik.info" || h.endsWith(".kodik.info") ||
            h == "kodik.biz" || h.endsWith(".kodik.biz") ||
            h == "aniqit.com" || h.endsWith(".aniqit.com")
    }
    const val SHIKIMORI_TIMEOUT_MSG =
        "Не удалось подключиться к Shikimori (таймаут сети / ошибка DNS на shikimori.io и резервном прокси). Проверьте интернет или включите VPN/обход блокировок"
    const val SHIKIMORI_RATE_LIMIT_MSG =
        "Shikimori вернул HTTP 429 Too Many Requests (превышен лимит запросов). Подождите пару секунд и повторите поиск"
    private val searchPool = Executors.newFixedThreadPool(4)
    @Volatile
    private var preferProxyUntilMs = 0L
    private val bgProbeInFlight = AtomicBoolean(false)

    private fun shouldPreferShikimoriProxy(nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs < preferProxyUntilMs

    private fun isShikimoriCooldownExpired(nowMs: Long = System.currentTimeMillis()): Boolean =
        preferProxyUntilMs > 0L && nowMs >= preferProxyUntilMs

    private fun markShikimoriDirectFailed(nowMs: Long = System.currentTimeMillis()) {
        preferProxyUntilMs = nowMs + SHIKIMORI_PROXY_COOLDOWN_MS
        bgProbeInFlight.set(false)
    }

    private fun markShikimoriDirectSucceeded() {
        preferProxyUntilMs = 0L
        bgProbeInFlight.set(false)
    }

    private data class ShikimoriHttpResult(
        val body: String? = null,
        val status: Int? = null,
        val retryAfterSecs: Long? = null,
        val error: String? = null,
        val isTransport: Boolean = false,
        val latencyMs: Long = 0L
    )

    private fun isConnectionOrTimeoutError(err: String): Boolean {
        val lower = err.lowercase()
        return lower.contains("10060") ||
            lower.contains("10054") ||
            lower.contains("10053") ||
            lower.contains("timed out") ||
            lower.contains("timeout") ||
            lower.contains("tls") ||
            lower.contains("ssl") ||
            lower.contains("handshake") ||
            lower.contains("broken pipe") ||
            lower.contains("unexpected eof") ||
            lower.contains("connection") ||
            lower.contains("ошибка сети") ||
            lower.contains("unable to resolve host") ||
            lower.contains("unknownhost") ||
            lower.contains("connect") ||
            lower.contains("eof") ||
            lower.contains("reset")
    }

    private fun getJsonText(
        urlStr: String,
        require200: Boolean = false,
        timeoutMs: Int = SHIKIMORI_READ_TIMEOUT_MS,
        userAgent: String = USER_AGENT
    ): ApiResult<String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                requestMethod = "GET"
                connectTimeout = minOf(timeoutMs, SHIKIMORI_CONNECT_TIMEOUT_MS)
                readTimeout = timeoutMs
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            if (require200 && code != 200) {
                return ApiResult.Err("HTTP $code")
            } else if (!require200 && code >= 400) {
                return ApiResult.Err("HTTP $code")
            }
            val text = conn.inputStream.use { s ->
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).readText()
            }
            ApiResult.Ok(text)
        } catch (e: Exception) {
            ApiResult.Err("Ошибка сети: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            conn?.disconnect()
        }
    }

    private fun fetchShikimoriOnce(
        urlStr: String,
        forceFreshConn: Boolean = false
    ): ShikimoriHttpResult {
        val started = System.currentTimeMillis()
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                requestMethod = "GET"
                connectTimeout = SHIKIMORI_CONNECT_TIMEOUT_MS
                readTimeout = SHIKIMORI_READ_TIMEOUT_MS
                setRequestProperty("User-Agent", SHIKIMORI_USER_AGENT)
                setRequestProperty("Accept", "application/json")
                if (forceFreshConn) {
                    setRequestProperty("Connection", "close")
                }
            }
            val code = conn.responseCode
            val retryAfter = if (code == 429) {
                conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
            } else {
                null
            }
            if (code !in 200..299) {
                return ShikimoriHttpResult(
                    status = code,
                    retryAfterSecs = retryAfter,
                    error = "HTTP $code",
                    isTransport = false,
                    latencyMs = System.currentTimeMillis() - started
                )
            }
            val text = conn.inputStream.use { s ->
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).readText()
            }
            val validationErr = validateShikimoriJsonBody(text)
            if (validationErr != null) {
                ShikimoriHttpResult(
                    status = code,
                    error = validationErr,
                    isTransport = false,
                    latencyMs = System.currentTimeMillis() - started
                )
            } else {
                ShikimoriHttpResult(
                    body = text,
                    status = code,
                    latencyMs = System.currentTimeMillis() - started
                )
            }
        } catch (e: SocketTimeoutException) {
            ShikimoriHttpResult(
                error = "Ошибка сети: ${e.message ?: "timeout"}",
                isTransport = true,
                latencyMs = System.currentTimeMillis() - started
            )
        } catch (e: SSLException) {
            ShikimoriHttpResult(
                error = "Ошибка сети: TLS/SSL ${e.message ?: e.javaClass.simpleName}",
                isTransport = true,
                latencyMs = System.currentTimeMillis() - started
            )
        } catch (e: EOFException) {
            ShikimoriHttpResult(
                error = "Ошибка сети: EOF ${e.message ?: "unexpected eof"}",
                isTransport = true,
                latencyMs = System.currentTimeMillis() - started
            )
        } catch (e: IOException) {
            ShikimoriHttpResult(
                error = "Ошибка сети: ${e.message ?: e.javaClass.simpleName}",
                isTransport = true,
                latencyMs = System.currentTimeMillis() - started
            )
        } catch (e: Exception) {
            ShikimoriHttpResult(
                error = "Ошибка сети: ${e.message ?: e.javaClass.simpleName}",
                isTransport = true,
                latencyMs = System.currentTimeMillis() - started
            )
        } finally {
            conn?.disconnect()
        }
    }

    private fun buildShikimoriProxyUrl(pathAndQuery: String): String {
        val normalized = pathAndQuery.trim()
        val qIdx = normalized.indexOf('?')
        val rawPath = if (qIdx >= 0) normalized.substring(0, qIdx) else normalized
        val rawQuery = if (qIdx >= 0) normalized.substring(qIdx + 1) else ""
        val trimmedPath = rawPath.trimStart('/')
        val cleanPath = (if (trimmedPath.startsWith("api/", ignoreCase = true)) {
            trimmedPath.substring(4)
        } else {
            trimmedPath
        }).trimStart('/')
        return if (rawQuery.isNotEmpty()) {
            "$SEARCH_PROXY_URL?route=api/shikimori-proxy&path=$cleanPath&$rawQuery"
        } else {
            "$SEARCH_PROXY_URL?route=api/shikimori-proxy&path=$cleanPath"
        }
    }

    private fun validateShikimoriJsonBody(body: String): String? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return "Пустой ответ от Shikimori"
        if (!trimmed.startsWith("[") && !trimmed.startsWith("{")) {
            return "Некорректный JSON от Shikimori"
        }
        return try {
            if (trimmed.startsWith("{")) {
                val obj = JSONObject(trimmed)
                if (obj.has("ok") && !obj.optBoolean("ok", true)) {
                    val msg = obj.optString("error", "ошибка прокси")
                    return "Ошибка прокси Shikimori: $msg"
                }
            } else {
                JSONArray(trimmed)
            }
            null
        } catch (_: Throwable) {
            "Некорректный JSON от Shikimori"
        }
    }

    private fun shouldFallbackToShikimoriProxy(err: String): Boolean =
        err.startsWith("HTTP ") ||
            err.contains("Пустой ответ") ||
            err.contains("Некорректный JSON") ||
            err.contains("Ошибка прокси") ||
            err.contains("Ошибка чтения") ||
            isConnectionOrTimeoutError(err)

    private fun isRetryableShikimoriError(err: String): Boolean =
        err.contains("HTTP 429") ||
            err.contains("HTTP 5") ||
            err.contains("Пустой ответ") ||
            err.contains("Некорректный JSON") ||
            err.contains("Ошибка чтения") ||
            isConnectionOrTimeoutError(err)

    private fun formatShikimoriFailure(
        directErr: ShikimoriHttpResult?,
        proxyErr: ShikimoriHttpResult?
    ): String {
        val dMsg = directErr?.error.orEmpty()
        val pMsg = proxyErr?.error.orEmpty()
        val dIs429 = directErr?.status == 429 || dMsg.contains("HTTP 429")
        val pIs429 = proxyErr?.status == 429 || pMsg.contains("HTTP 429")
        return when {
            pIs429 || (dIs429 && !pMsg.startsWith("HTTP ")) -> SHIKIMORI_RATE_LIMIT_MSG
            (dMsg.isEmpty() || isConnectionOrTimeoutError(dMsg)) &&
                (pMsg.isEmpty() || isConnectionOrTimeoutError(pMsg) || !pMsg.startsWith("HTTP ")) ->
                SHIKIMORI_TIMEOUT_MSG
            pMsg.startsWith("HTTP ") -> "Ошибка Shikimori: $pMsg"
            dMsg.startsWith("HTTP ") -> "Ошибка Shikimori: $dMsg"
            else -> SHIKIMORI_TIMEOUT_MSG
        }
    }

    private fun maybeSpawnShikimoriDirectProbe() {
        searchPool.execute {
            val probeUrl = "$SHIKIMORI_BASE_URL/api/animes?limit=1"
            val res = fetchShikimoriOnce(probeUrl, forceFreshConn = true)
            if (res.body != null) {
                Log.i("ShikimoriSearch", "route=direct bgProbe=OK status=${res.status} latencyMs=${res.latencyMs}")
                markShikimoriDirectSucceeded()
            } else {
                Log.w("ShikimoriSearch", "route=direct bgProbe=FAIL status=${res.status} latencyMs=${res.latencyMs} err=${res.error}")
                markShikimoriDirectFailed(System.currentTimeMillis())
            }
        }
    }

    private fun executeProxyWithRetry(
        proxyUrl: String,
        normalizedPath: String,
        reason: String
    ): ShikimoriHttpResult {
        val first = fetchShikimoriOnce(proxyUrl, forceFreshConn = false)
        if (first.body != null) {
            Log.i("ShikimoriSearch", "route=proxy status=${first.status} latencyMs=${first.latencyMs} path=$normalizedPath reason=$reason")
            return first
        }
        val firstErr = first.error.orEmpty()
        val short429 = first.status == 429 && first.retryAfterSecs != null && first.retryAfterSecs <= 2L
        val shouldRetry = short429 || first.isTransport || isRetryableShikimoriError(firstErr)
        if (!shouldRetry) {
            Log.w("ShikimoriSearch", "route=proxy FAILED status=${first.status} latencyMs=${first.latencyMs} path=$normalizedPath reason=$reason err=$firstErr")
            return first
        }
        val waitMs = if (short429) {
            ((first.retryAfterSecs ?: 1L).coerceAtLeast(1L) * 1000L).coerceAtMost(2000L)
        } else {
            550L
        }
        Log.w("ShikimoriSearch", "route=proxy retryInMs=$waitMs freshConn=true status=${first.status} latencyMs=${first.latencyMs} path=$normalizedPath err=$firstErr")
        try { Thread.sleep(waitMs) } catch (_: InterruptedException) {}
        val second = fetchShikimoriOnce(proxyUrl, forceFreshConn = true)
        if (second.body != null) {
            Log.i("ShikimoriSearch", "route=proxy retry=OK status=${second.status} latencyMs=${second.latencyMs} path=$normalizedPath")
        } else {
            Log.w("ShikimoriSearch", "route=proxy retry=FAIL status=${second.status} latencyMs=${second.latencyMs} path=$normalizedPath err=${second.error}")
        }
        return second
    }

    /**
     * Единая функция HTTP-запросов к API Shikimori (поиск, детали, импорт, связи, календарь):
     * - Домен: https://shikimori.io
     * - User-Agent: LainyAnimeTracker/<version>, Accept: application/json (без Origin и Referer)
     * - Раздельные таймауты для слабых сетей и VPN: connect 8s, read 20s
     * - Адаптивная память маршрута (10 мин cooldown на резервный прокси Яндекс Облака)
     * - Один чистый ретрай с Connection: close при сетевых/TLS сбоях и уважение Retry-After <= 2s
     */
    fun getShikimoriJson(pathAndQuery: String): ApiResult<Pair<String, String>> {
        val normalizedPath = if (pathAndQuery.startsWith("/")) pathAndQuery else "/$pathAndQuery"
        val primaryUrl = "$SHIKIMORI_BASE_URL$normalizedPath"
        val proxyUrl = buildShikimoriProxyUrl(normalizedPath)
        val nowMs = System.currentTimeMillis()
        val preferProxy = shouldPreferShikimoriProxy(nowMs)
        val shouldSpawnProbe = isShikimoriCooldownExpired(nowMs) && bgProbeInFlight.compareAndSet(false, true)

        if (shouldSpawnProbe) {
            Log.i("ShikimoriSearch", "route=proxy cooldownExpired=true spawningDirectProbe path=$normalizedPath")
            maybeSpawnShikimoriDirectProbe()
        }

        if (preferProxy || shouldSpawnProbe) {
            val reason = if (shouldSpawnProbe) "cooldown_expired_probe" else "route_memory"
            val proxyRes = executeProxyWithRetry(proxyUrl, normalizedPath, reason)
            if (proxyRes.body != null) {
                return ApiResult.Ok(proxyRes.body to SHIKIMORI_BASE_URL)
            }
            Log.w("ShikimoriSearch", "route=direct emergencyFallback=true path=$normalizedPath proxyErr=${proxyRes.error}")
            val emergency = fetchShikimoriOnce(primaryUrl, forceFreshConn = true)
            if (emergency.body != null) {
                Log.i("ShikimoriSearch", "route=direct emergencyFallback=OK status=${emergency.status} latencyMs=${emergency.latencyMs} path=$normalizedPath")
                markShikimoriDirectSucceeded()
                return ApiResult.Ok(emergency.body to SHIKIMORI_BASE_URL)
            }
            Log.w("ShikimoriSearch", "FAILED path=$normalizedPath route=proxy+emergencyDirect proxyErr=${proxyRes.error} directErr=${emergency.error}")
            return ApiResult.Err(formatShikimoriFailure(emergency, proxyRes))
        }

        // Direct preferred
        val first = fetchShikimoriOnce(primaryUrl, forceFreshConn = false)
        if (first.body != null) {
            Log.i("ShikimoriSearch", "route=direct status=${first.status} latencyMs=${first.latencyMs} path=$normalizedPath")
            markShikimoriDirectSucceeded()
            return ApiResult.Ok(first.body to SHIKIMORI_BASE_URL)
        }
        val firstErr = first.error.orEmpty()
        Log.w("ShikimoriSearch", "route=direct failed status=${first.status} latencyMs=${first.latencyMs} path=$normalizedPath err=$firstErr")
        if (!shouldFallbackToShikimoriProxy(firstErr)) {
            return ApiResult.Err(firstErr)
        }

        var latestDirect = first
        val short429 = latestDirect.status == 429 && latestDirect.retryAfterSecs != null && latestDirect.retryAfterSecs!! <= 2L
        val retryDirect = short429 || latestDirect.isTransport || isConnectionOrTimeoutError(firstErr)
        if (retryDirect) {
            val waitMs = if (short429) {
                ((latestDirect.retryAfterSecs ?: 1L).coerceAtLeast(1L) * 1000L).coerceAtMost(2000L)
            } else {
                250L
            }
            Log.w("ShikimoriSearch", "route=direct retryInMs=$waitMs freshConn=true path=$normalizedPath")
            try { Thread.sleep(waitMs) } catch (_: InterruptedException) {}
            val retryRes = fetchShikimoriOnce(primaryUrl, forceFreshConn = true)
            if (retryRes.body != null) {
                Log.i("ShikimoriSearch", "route=direct retry=OK status=${retryRes.status} latencyMs=${retryRes.latencyMs} path=$normalizedPath")
                markShikimoriDirectSucceeded()
                return ApiResult.Ok(retryRes.body to SHIKIMORI_BASE_URL)
            }
            Log.w("ShikimoriSearch", "route=direct retry=FAIL status=${retryRes.status} latencyMs=${retryRes.latencyMs} path=$normalizedPath err=${retryRes.error}")
            latestDirect = retryRes
        }

        markShikimoriDirectFailed(System.currentTimeMillis())
        val proxyRes = executeProxyWithRetry(proxyUrl, normalizedPath, "direct_failed:${latestDirect.error}")
        if (proxyRes.body != null) {
            return ApiResult.Ok(proxyRes.body to SHIKIMORI_BASE_URL)
        }
        Log.w("ShikimoriSearch", "FAILED path=$normalizedPath proxyUsed=true directErr=${latestDirect.error} proxyErr=${proxyRes.error}")
        return ApiResult.Err(formatShikimoriFailure(latestDirect, proxyRes))
    }

    private fun normalizeAniLibriaMediaUrl(path: String): String {
        val trimmed = path.trim()
        return when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.startsWith("/") -> "$ANILIBRIA_MEDIA_BASE_URL$trimmed"
            else -> "$ANILIBRIA_MEDIA_BASE_URL/$trimmed"
        }
    }

    @Volatile
    private var cachedCatalogGenres: List<CatalogGenre>? = null

    fun fallbackCatalogGenres(): List<CatalogGenre> = FALLBACK_CATALOG_GENRES

    private fun ensureEcchiAndSortGenres(out: MutableList<CatalogGenre>) {
        if (out.none { it.id == 9L }) {
            out.add(CatalogGenre(9L, "Этти", "Ecchi"))
        }
        out.sortBy { it.nameRu.lowercase() }
    }

    private fun saveCatalogGenresToDisk(context: Context, list: List<CatalogGenre>) {
        try {
            val arr = JSONArray()
            for (g in list) {
                arr.put(
                    JSONObject().apply {
                        put("id", g.id)
                        put("name_ru", g.nameRu)
                        put("name_en", g.nameEn)
                    }
                )
            }
            val target = File(context.filesDir, CATALOG_GENRES_CACHE_FILE)
            val tmp = File(context.filesDir, "$CATALOG_GENRES_CACHE_FILE.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        } catch (t: Throwable) {
            Log.w("ShikimoriSearch", "genres cache save failed: ${t.message}")
        }
    }

    fun loadCachedCatalogGenres(context: Context): List<CatalogGenre> {
        cachedCatalogGenres?.takeIf { it.isNotEmpty() }?.let { return it }
        try {
            val target = File(context.filesDir, CATALOG_GENRES_CACHE_FILE)
            if (target.isFile) {
                val arr = JSONArray(target.readText(Charsets.UTF_8))
                val seen = HashSet<Long>()
                val out = ArrayList<CatalogGenre>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optLong("id", 0L)
                    if (id == 0L || id == 12L || id == 49L || id == 539L) continue
                    val ru = obj.optString("name_ru", "").trim()
                    val en = obj.optString("name_en", "").trim()
                    if (ru.isEmpty() && en.isEmpty()) continue
                    if (seen.add(id)) {
                        out.add(CatalogGenre(id, ru.ifEmpty { en }, en.ifEmpty { ru }))
                    }
                }
                if (out.isNotEmpty()) {
                    ensureEcchiAndSortGenres(out)
                    cachedCatalogGenres = out
                    return out
                }
            }
        } catch (t: Throwable) {
            Log.w("ShikimoriSearch", "genres cache load failed: ${t.message}")
        }
        return FALLBACK_CATALOG_GENRES
    }

    fun fetchCatalogGenres(
        context: Context? = null,
        forceRefresh: Boolean = false
    ): List<CatalogGenre> {
        if (!forceRefresh) {
            cachedCatalogGenres?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        val res = getShikimoriJson("/api/genres")
        if (res is ApiResult.Ok) {
            try {
                val arr = JSONArray(res.value.first)
                val seen = HashSet<Long>()
                val out = ArrayList<CatalogGenre>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optLong("id", 0L)
                    if (id == 0L || id == 12L || id == 49L || id == 539L) continue
                    val entryType = obj.optString("entry_type", "").trim().lowercase()
                    val kind = obj.optString("kind", "").trim().lowercase()
                    if (entryType == "manga" || kind == "manga") continue
                    val nameEn = obj.optString("name", "").trim()
                    val nameRu = obj.optString("russian", "").trim()
                    if (nameRu.isEmpty() && nameEn.isEmpty()) continue
                    if (seen.add(id)) {
                        out.add(
                            CatalogGenre(
                                id = id,
                                nameRu = nameRu.ifEmpty { nameEn },
                                nameEn = nameEn.ifEmpty { nameRu }
                            )
                        )
                    }
                }
                if (out.isNotEmpty()) {
                    ensureEcchiAndSortGenres(out)
                    cachedCatalogGenres = out
                    if (context != null) saveCatalogGenresToDisk(context, out)
                    return out
                }
            } catch (_: Throwable) {}
        }
        return if (context != null) loadCachedCatalogGenres(context) else (cachedCatalogGenres ?: FALLBACK_CATALOG_GENRES)
    }

    private fun normalizeGenreKey(raw: String): String {
        val base = raw.trim().lowercase().replace('ё', 'е')
        return when (base) {
            "экшн", "экшен", "action" -> "action"
            "приключения", "adventure" -> "adventure"
            "комедия", "comedy" -> "comedy"
            "детектив", "mystery" -> "mystery"
            "драма", "drama" -> "drama"
            "фэнтези", "фентези", "fantasy" -> "fantasy"
            "исторический", "история", "historical" -> "historical"
            "ужасы", "horror" -> "horror"
            "боевые искусства", "martial arts" -> "martial arts"
            "меха", "mecha" -> "mecha"
            "музыка", "music" -> "music"
            "романтика", "romance" -> "romance"
            "школа", "school" -> "school"
            "фантастика", "научная фантастика", "sci-fi", "scifi" -> "sci-fi"
            "седзе", "седзё", "сёдзе", "shoujo" -> "shoujo"
            "сенен", "сёнен", "сёнэн", "сенэн", "shounen" -> "shounen"
            "спорт", "sports" -> "sports"
            "повседневность", "slice of life" -> "slice of life"
            "сверхъестественное", "supernatural" -> "supernatural"
            "военное", "military" -> "military"
            "психологическое", "психология", "psychological" -> "psychological"
            "триллер", "thriller" -> "thriller"
            "сэйнэн", "сейнен", "сэйнен", "seinen" -> "seinen"
            "исэкай", "исекай", "isekai" -> "isekai"
            "этти", "ecchi", "etchi" -> "ecchi"
            else -> base
        }
    }

    fun genreMatchesItem(itemGenres: List<String>, selected: List<CatalogGenre>): Boolean {
        if (selected.isEmpty()) return true
        if (itemGenres.isEmpty()) return false
        val normSet = itemGenres.map { normalizeGenreKey(it) }.filter { it.isNotEmpty() }.toSet()
        return selected.all { sel ->
            normSet.contains(normalizeGenreKey(sel.nameRu)) ||
                normSet.contains(normalizeGenreKey(sel.nameEn))
        }
    }

    private fun parseGenresArray(arr: JSONArray?): List<String> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val raw = arr.opt(i) ?: continue
            val name = when (raw) {
                is String -> raw.trim()
                is JSONObject -> (raw.optStringOrNull("russian") ?: raw.optStringOrNull("name"))?.trim().orEmpty()
                else -> ""
            }
            if (name.isNotEmpty()) out.add(name)
        }
        return out
    }

    private fun normalizeSeasonCode(raw: String?): String? = when (raw?.trim()?.lowercase()) {
        "winter", "зима", "1" -> "winter"
        "spring", "весна", "2" -> "spring"
        "summer", "лето", "3" -> "summer"
        "autumn", "fall", "осень", "4" -> "autumn"
        else -> null
    }

    private fun seasonFromAiredOn(airedOn: String?): String? {
        val s = airedOn?.trim() ?: return null
        if (s.length < 7) return null
        val month = s.substring(5, 7).toIntOrNull() ?: return null
        return when (month) {
            12, 1, 2 -> "winter"
            3, 4, 5 -> "spring"
            6, 7, 8 -> "summer"
            9, 10, 11 -> "autumn"
            else -> null
        }
    }

    private fun parseAniLibertyV1Item(obj: JSONObject): AnimeRelease? {
        val id = obj.optLong("id", 0L)
        if (id <= 0L) return null
        val nameObj = obj.optJSONObject("name")
        val typeObj = obj.optJSONObject("type")
        val ageObj = obj.optJSONObject("age_rating")
        val posterObj = obj.optJSONObject("poster")

        val posterPreview = posterObj?.optStringOrNull("preview")
        val posterSrc = posterObj?.optStringOrNull("src")
        val posterThumb = posterObj?.optStringOrNull("thumbnail")

        val fullPath = posterPreview ?: posterSrc ?: posterThumb
        val thumbPath = posterThumb ?: posterPreview ?: posterSrc
        val statusStr = if (obj.has("is_ongoing") && !obj.isNull("is_ongoing")) {
            if (obj.optBoolean("is_ongoing", false)) "ongoing" else "released"
        } else null
        val seasonObj = obj.optJSONObject("season")
        val seasonStr = normalizeSeasonCode(
            seasonObj?.optStringOrNull("value") ?: seasonObj?.optStringOrNull("description")
        )

        return AnimeRelease(
            id = id,
            source = AnimeSource.AniLiberty,
            mainTitle = nameObj?.optString("main", "") ?: "",
            englishTitle = nameObj?.optStringOrNull("english"),
            releaseType = typeObj?.optStringOrNull("description") ?: typeObj?.optStringOrNull("value"),
            year = obj.optIntOrNull("year"),
            episodesTotal = obj.optIntOrNull("episodes_total")?.takeIf { it > 0 },
            ageRating = ageObj?.optStringOrNull("label"),
            description = obj.optStringOrNull("description"),
            posterUrl = fullPath?.let { normalizeAniLibertyUrl(it) },
            thumbUrl = thumbPath?.let { normalizeAniLibertyUrl(it) },
            genres = parseGenresArray(obj.optJSONArray("genres")),
            score = null,
            releaseStatus = statusStr,
            season = seasonStr
        )
    }

    private fun parseAniLibertyOrV3Json(body: String): ApiResult<List<AnimeRelease>> {
        val trimmed = body.trim()
        return try {
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                val limit = minOf(arr.length(), 20)
                val list = ArrayList<AnimeRelease>(limit)
                for (i in 0 until limit) {
                    val obj = arr.optJSONObject(i) ?: continue
                    parseAniLibertyV1Item(obj)?.let { list.add(it) }
                }
                return ApiResult.Ok(list)
            }

            val root = JSONObject(trimmed)
            val dataArr = root.optJSONArray("data")
            if (dataArr != null) {
                val list = ArrayList<AnimeRelease>(dataArr.length())
                for (i in 0 until dataArr.length()) {
                    val obj = dataArr.optJSONObject(i) ?: continue
                    parseAniLibertyV1Item(obj)?.let { list.add(it) }
                }
                return ApiResult.Ok(list)
            }

            val arr = root.optJSONArray("list")
                ?: return ApiResult.Err("Неожиданный формат ответа AniLibria v3")
            val limit = minOf(arr.length(), 20)
            val list = ArrayList<AnimeRelease>(limit)
            for (i in 0 until limit) {
                val obj = arr.optJSONObject(i) ?: continue
                val namesObj = obj.optJSONObject("names")
                val ru = namesObj?.optStringOrNull("ru")?.trim()?.takeIf { it.isNotEmpty() }
                val en = namesObj?.optStringOrNull("en")?.trim()?.takeIf { it.isNotEmpty() }
                val main = ru ?: en ?: continue

                val typeObj = obj.optJSONObject("type")
                val typeStr = typeObj?.optStringOrNull("string") ?: typeObj?.optStringOrNull("full_string")
                val episodesTotal = typeObj?.optIntOrNull("episodes")?.takeIf { it > 0 }
                val seasonObj = obj.optJSONObject("season")
                val year = seasonObj?.optIntOrNull("year")
                val seasonStr = normalizeSeasonCode(seasonObj?.optStringOrNull("string"))
                val statusStr = if (obj.has("is_ongoing") && !obj.isNull("is_ongoing")) {
                    if (obj.optBoolean("is_ongoing", false)) "ongoing" else "released"
                } else null
                val description = obj.optStringOrNull("description")?.trim()?.takeIf { it.isNotEmpty() }

                val postersObj = obj.optJSONObject("posters")
                val orig = postersObj?.optJSONObject("original")?.optStringOrNull("url")?.takeIf { it.isNotBlank() }
                val med = postersObj?.optJSONObject("medium")?.optStringOrNull("url")?.takeIf { it.isNotBlank() }
                val small = postersObj?.optJSONObject("small")?.optStringOrNull("url")?.takeIf { it.isNotBlank() }

                val fullPath = orig ?: med ?: small
                val thumbPath = small ?: med ?: orig

                list.add(
                    AnimeRelease(
                        id = obj.optLong("id", 0L),
                        source = AnimeSource.AniLiberty,
                        mainTitle = main,
                        englishTitle = en,
                        releaseType = typeStr,
                        year = year,
                        episodesTotal = episodesTotal,
                        ageRating = null,
                        description = description,
                        posterUrl = fullPath?.let { normalizeAniLibriaMediaUrl(it) },
                        thumbUrl = thumbPath?.let { normalizeAniLibriaMediaUrl(it) },
                        genres = parseGenresArray(obj.optJSONArray("genres")),
                        score = null,
                        releaseStatus = statusStr,
                        season = seasonStr
                    )
                )
            }
            ApiResult.Ok(list)
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора JSON AniLiberty: ${e.message}")
        }
    }

    private fun parseAniLibertyCatalogJson(body: String): ApiResult<Pair<List<AnimeRelease>, Boolean>> {
        return try {
            val root = JSONObject(body.trim())
            val dataArr = root.optJSONArray("data")
            if (dataArr != null) {
                val list = ArrayList<AnimeRelease>(dataArr.length())
                for (i in 0 until dataArr.length()) {
                    val obj = dataArr.optJSONObject(i) ?: continue
                    parseAniLibertyV1Item(obj)?.let { list.add(it) }
                }
                val pag = root.optJSONObject("meta")?.optJSONObject("pagination")
                val hasMore = if (pag != null) {
                    pag.optInt("current_page", 1) < pag.optInt("total_pages", 1)
                } else {
                    list.size >= 18
                }
                ApiResult.Ok(list to hasMore)
            } else {
                when (val r = parseAniLibertyOrV3Json(body)) {
                    is ApiResult.Ok -> ApiResult.Ok(r.value to (r.value.size >= 15))
                    is ApiResult.Err -> r
                }
            }
        } catch (_: Throwable) {
            when (val r = parseAniLibertyOrV3Json(body)) {
                is ApiResult.Ok -> ApiResult.Ok(r.value to (r.value.size >= 15))
                is ApiResult.Err -> r
            }
        }
    }

    @Volatile
    private var cachedAniLibertyGenreMap: Map<String, Long>? = null

    private fun fetchAniLibertyGenreIdMap(): Map<String, Long> {
        cachedAniLibertyGenreMap?.takeIf { it.isNotEmpty() }?.let { return it }
        val res = getJsonText("$BASE_URL/api/v1/anime/catalog/references/genres")
        if (res is ApiResult.Ok) {
            try {
                val arr = JSONArray(res.value)
                val map = HashMap<String, Long>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optLong("id", 0L)
                    val name = obj.optString("name", "").trim()
                    if (id > 0L && name.isNotEmpty()) {
                        map[normalizeGenreKey(name)] = id
                    }
                }
                if (map.isNotEmpty()) {
                    cachedAniLibertyGenreMap = map
                    return map
                }
            } catch (_: Throwable) {}
        }
        return emptyMap()
    }

    private fun searchAniLiberty(encodedQuery: String): ApiResult<List<AnimeRelease>> {
        val primaryUrl = "$BASE_URL/api/v1/app/search/releases?query=$encodedQuery"
        val primaryRes = when (val r = getJsonText(primaryUrl)) {
            is ApiResult.Ok -> parseAniLibertyOrV3Json(r.value)
            is ApiResult.Err -> r
        }
        if (primaryRes is ApiResult.Ok) return primaryRes

        // Fallback 1: AniLibria v3 mirror
        val mirrorUrl = "$ANILIBRIA_V3_BASE_URL/v3/title/search?search=$encodedQuery&limit=20"
        val mirrorRes = getJsonText(mirrorUrl)
        if (mirrorRes is ApiResult.Ok) {
            val parsed = parseAniLibertyOrV3Json(mirrorRes.value)
            if (parsed is ApiResult.Ok) return parsed
        }

        // Fallback 2: Yandex Cloud search proxy
        val proxyUrl = "$SEARCH_PROXY_URL?route=api/search-proxy&source=aniliberty&q=$encodedQuery"
        val proxyRes = getJsonText(proxyUrl)
        if (proxyRes is ApiResult.Ok) {
            val parsed = parseAniLibertyOrV3Json(proxyRes.value)
            if (parsed is ApiResult.Ok) return parsed
        }

        return primaryRes
    }

    private fun parseShikimoriSearchJson(body: String, activeBase: String): ApiResult<List<AnimeRelease>> {
        return try {
            val arr = JSONArray(body)
            val list = ArrayList<AnimeRelease>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name", "")
                val russian = obj.optStringOrNull("russian")?.trim()?.takeIf { it.isNotEmpty() }
                val main = russian ?: name
                val airedOn = obj.optStringOrNull("aired_on")
                val year = airedOn?.takeIf { it.length >= 4 }?.substring(0, 4)?.toIntOrNull()
                val kind = obj.optStringOrNull("kind")?.let { mapShikimoriKind(it) }?.takeIf { it.isNotEmpty() }
                val episodes = obj.optIntOrNull("episodes")?.takeIf { it > 0 }

                val imgObj = obj.optJSONObject("image")
                val orig = imgObj?.optStringOrNull("original")?.takeUnless { ImageLoader.isMissingOr404Url(it) }
                val preview = imgObj?.optStringOrNull("preview")?.takeUnless { ImageLoader.isMissingOr404Url(it) }
                val x96 = imgObj?.optStringOrNull("x96")?.takeUnless { ImageLoader.isMissingOr404Url(it) }

                val fullPath = orig ?: preview ?: x96
                val thumbPath = preview ?: x96 ?: orig

                val scoreVal = obj.optStringOrNull("score")?.toFloatOrNull()?.takeIf { it > 0f }
                    ?: obj.optDoubleOrNull("score")?.toFloat()?.takeIf { it > 0f }
                val statusStr = when (obj.optStringOrNull("status")?.trim()?.lowercase()) {
                    "ongoing" -> "ongoing"
                    "released" -> "released"
                    else -> null
                }
                val seasonStr = seasonFromAiredOn(airedOn)

                list.add(
                    AnimeRelease(
                        id = obj.optLong("id", 0L),
                        source = AnimeSource.Shikimori,
                        mainTitle = main,
                        englishTitle = name.takeIf { it.isNotEmpty() },
                        releaseType = kind,
                        year = year,
                        episodesTotal = episodes,
                        ageRating = null,
                        description = null,
                        posterUrl = fullPath?.let { normalizeShikimoriUrlWithBase(it, activeBase) },
                        thumbUrl = thumbPath?.let { normalizeShikimoriUrlWithBase(it, activeBase) },
                        shikimoriId = obj.optLong("id", 0L).takeIf { it > 0L },
                        score = scoreVal,
                        releaseStatus = statusStr,
                        season = seasonStr
                    )
                )
            }
            ApiResult.Ok(list)
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора ответа Shikimori: ${e.message}")
        }
    }

    fun filtersIncludeEcchi(filters: CatalogFilters): Boolean =
        filters.genres.any { g ->
            g.id == 9L ||
                normalizeGenreKey(g.nameRu) == "ecchi" ||
                normalizeGenreKey(g.nameEn) == "ecchi"
        }

    private fun buildShikimoriSeasonParam(filters: CatalogFilters): String? {
        val s = filters.season
        val y1 = filters.yearFrom
        val y2 = filters.yearTo
        return when {
            s != null && y1 != null && y2 != null && y1 == y2 -> "${s.shikimoriCode}_$y1"
            s != null && y1 != null && y2 != null -> {
                val a = minOf(y1, y2)
                val b = maxOf(y1, y2)
                if (b - a <= 6) {
                    (a..b).joinToString(",") { "${s.shikimoriCode}_$it" }
                } else {
                    "${a}_$b"
                }
            }
            s != null && y1 != null -> "${y1}_2027"
            s != null && y2 != null -> "1970_$y2"
            // Shikimori /api/animes rejects bare season=winter without a year; filter client-side instead
            s != null -> null
            y1 != null && y2 != null && y1 == y2 -> "$y1"
            y1 != null && y2 != null -> "${minOf(y1, y2)}_${maxOf(y1, y2)}"
            y1 != null -> "${y1}_2027"
            y2 != null -> "1970_$y2"
            else -> null
        }
    }

    private fun searchAniLibertyCatalog(filters: CatalogFilters): ApiResult<Triple<List<AnimeRelease>, Boolean, Boolean>> {
        val trimmed = filters.query.trim()
        val encodedQ = URLEncoder.encode(trimmed, "UTF-8").replace("+", "%20")
        val page = filters.page.coerceAtLeast(1)

        if (trimmed.isNotEmpty() && !filters.hasActiveFilters() && page == 1) {
            return when (val r = searchAniLiberty(encodedQ)) {
                is ApiResult.Ok -> ApiResult.Ok(Triple(r.value, false, false))
                is ApiResult.Err -> r
            }
        }

        var alGenresOnServer = false
        val params = ArrayList<String>()
        params.add("limit=20")
        params.add("page=$page")
        params.add("f[sorting]=${filters.sort.aniLibertyCode}")
        if (encodedQ.isNotEmpty()) params.add("f[search]=$encodedQ")
        if (filters.genres.isNotEmpty()) {
            val map = fetchAniLibertyGenreIdMap()
            val mapped = filters.genres.mapNotNull { g ->
                map[normalizeGenreKey(g.nameRu)] ?: map[normalizeGenreKey(g.nameEn)]
            }
            if (mapped.isNotEmpty()) {
                alGenresOnServer = true
                params.add("f[genres]=${mapped.joinToString(",")}")
            }
        }
        filters.kind?.let { params.add("f[types]=${it.aniLibertyCode}") }
        filters.season?.let { params.add("f[seasons]=${it.aniLibertyCode}") }
        filters.yearFrom?.let { params.add("f[years][from_year]=$it") }
        filters.yearTo?.let { params.add("f[years][to_year]=$it") }
        filters.status?.let { params.add("f[publish_statuses]=${it.aniLibertyCode}") }

        val url = "$BASE_URL/api/v1/anime/catalog/releases?${params.joinToString("&")}"
        val v1Res = getJsonText(url)
        if (v1Res is ApiResult.Ok) {
            val parsed = parseAniLibertyCatalogJson(v1Res.value)
            if (parsed is ApiResult.Ok) {
                return ApiResult.Ok(Triple(parsed.value.first, parsed.value.second, alGenresOnServer))
            }
        }

        // Fallback to AniLibria v3 search
        var v3GenresOnServer = false
        val v3Params = ArrayList<String>()
        v3Params.add("limit=20")
        v3Params.add("page=$page")
        if (encodedQ.isNotEmpty()) v3Params.add("search=$encodedQ")
        if (filters.genres.isNotEmpty()) {
            val ruCsv = filters.genres.mapNotNull { g ->
                val n = g.nameRu.trim()
                if (n.isEmpty()) null else URLEncoder.encode(n, "UTF-8").replace("+", "%20")
            }.joinToString(",")
            if (ruCsv.isNotEmpty()) {
                v3GenresOnServer = true
                v3Params.add("genres=$ruCsv")
            }
        }
        if (filters.yearFrom != null && filters.yearTo != null && filters.yearFrom == filters.yearTo) {
            v3Params.add("year=${filters.yearFrom}")
        }
        filters.season?.let { s ->
            val code = when (s) {
                CatalogSeason.WINTER -> 1
                CatalogSeason.SPRING -> 2
                CatalogSeason.SUMMER -> 3
                CatalogSeason.AUTUMN -> 4
            }
            v3Params.add("season_code=$code")
        }
        val v3Url = "$ANILIBRIA_V3_BASE_URL/v3/title/search?${v3Params.joinToString("&")}"
        return when (val r = getJsonText(v3Url)) {
            is ApiResult.Ok -> when (val p = parseAniLibertyOrV3Json(r.value)) {
                is ApiResult.Ok -> ApiResult.Ok(Triple(p.value, p.value.size >= 15, v3GenresOnServer))
                is ApiResult.Err -> p
            }
            is ApiResult.Err -> r
        }
    }

    private fun searchShikimoriCatalog(filters: CatalogFilters): ApiResult<Pair<List<AnimeRelease>, Boolean>> {
        val page = filters.page.coerceAtLeast(1)
        val censored = if (filtersIncludeEcchi(filters)) "false" else "true"
        val params = ArrayList<String>()
        params.add("limit=25")
        params.add("page=$page")
        params.add("censored=$censored")
        params.add("order=${filters.sort.shikimoriCode}")
        val trimmed = filters.query.trim()
        if (trimmed.isNotEmpty()) {
            params.add("search=${URLEncoder.encode(trimmed, "UTF-8").replace("+", "%20")}")
        }
        if (filters.genres.isNotEmpty()) {
            params.add("genre=${filters.genres.joinToString(",") { it.id.toString() }}")
        }
        filters.kind?.let { params.add("kind=${it.shikimoriCode}") }
        filters.status?.let { params.add("status=${it.shikimoriCode}") }
        buildShikimoriSeasonParam(filters)?.let { params.add("season=$it") }

        val path = "/api/animes?${params.joinToString("&")}"
        val res = getShikimoriJson(path)
        if (res is ApiResult.Err) {
            Log.w("ShikimoriSearch", "catalog error path=$path err=${res.message}")
            return res
        }
        val (body, activeBase) = (res as ApiResult.Ok).value
        return when (val parsed = parseShikimoriSearchJson(body, activeBase)) {
            is ApiResult.Ok -> {
                var items = parsed.value
                val hasMore = items.size >= 20
                Log.i("ShikimoriSearch", "catalog OK path=$path items=${items.size} hasMore=$hasMore")
                val season = filters.season
                if (season != null) {
                    val exactSeasonSent = filters.yearFrom != null && filters.yearTo != null &&
                        kotlin.math.abs(filters.yearFrom - filters.yearTo) <= 6
                    if (!exactSeasonSent) {
                        items = items.filter { it.season == null || it.season == season.aniLibertyCode }
                    }
                }
                ApiResult.Ok(items to hasMore)
            }
            is ApiResult.Err -> {
                Log.w("ShikimoriSearch", "catalog parse err path=$path err=${parsed.message}")
                parsed
            }
        }
    }

    fun releaseMatchesFilters(item: AnimeRelease, filters: CatalogFilters, shTitles: Set<String>): Boolean {
        filters.yearFrom?.let { yf ->
            val y = item.year ?: return false
            if (y < yf) return false
        }
        filters.yearTo?.let { yt ->
            val y = item.year ?: return false
            if (y > yt) return false
        }
        filters.kind?.let { k ->
            val lbl = item.releaseType ?: return false
            if (!k.matchesTypeLabel(lbl)) return false
        }
        filters.status?.let { st ->
            val itemSt = item.releaseStatus
            if (itemSt != null && itemSt != st.shikimoriCode) return false
        }
        filters.season?.let { sn ->
            val itemSn = item.season
            if (itemSn != null && itemSn != sn.aniLibertyCode) return false
        }
        if (filters.genres.isNotEmpty() && item.source == AnimeSource.AniLiberty) {
            if (item.genres.isNotEmpty()) {
                if (!genreMatchesItem(item.genres, filters.genres)) return false
            } else {
                val mk = normalizeTitleForMatch(item.displayTitle())
                val ek = item.englishTitle?.let { normalizeTitleForMatch(it) } ?: ""
                val matched = (mk.isNotEmpty() && shTitles.contains(mk)) || (ek.isNotEmpty() && shTitles.contains(ek))
                if (!matched) return false
            }
        }
        return true
    }

    fun mergeAndRankResults(
        query: String,
        aniLibertyItems: List<AnimeRelease>,
        shikimoriItems: List<AnimeRelease>
    ): List<AnimeRelease> {
        val seenShIds = HashSet<Long>()
        val titleToMergedIdx = HashMap<String, Int>()
        val merged = ArrayList<AnimeRelease>(aniLibertyItems.size + shikimoriItems.size)

        for (item in aniLibertyItems) {
            item.effectiveShikimoriId()?.let { seenShIds.add(it) }
            val mainKey = normalizeTitleForMatch(item.displayTitle())
            val engKey = item.englishTitle?.let { normalizeTitleForMatch(it) } ?: ""
            val idx = merged.size
            if (mainKey.isNotEmpty() && !titleToMergedIdx.containsKey(mainKey)) {
                titleToMergedIdx[mainKey] = idx
            }
            if (engKey.isNotEmpty() && !titleToMergedIdx.containsKey(engKey)) {
                titleToMergedIdx[engKey] = idx
            }
            merged.add(item)
        }
        for (item in shikimoriItems) {
            val shId = item.effectiveShikimoriId()
            if (shId != null && seenShIds.contains(shId)) {
                continue
            }
            val mainKey = normalizeTitleForMatch(item.displayTitle())
            val engKey = item.englishTitle?.let { normalizeTitleForMatch(it) } ?: ""
            val matchedIdx = titleToMergedIdx[mainKey]
                ?: engKey.takeIf { it.isNotEmpty() }?.let { titleToMergedIdx[it] }
            if (matchedIdx != null) {
                val existing = merged[matchedIdx]
                if (existing.shikimoriId == null && shId != null) {
                    merged[matchedIdx] = existing.copy(shikimoriId = shId)
                }
                if (shId != null) seenShIds.add(shId)
                continue
            }
            if (shId != null) seenShIds.add(shId)
            merged.add(item)
        }

        val qLower = query.trim().lowercase()
        val qNorm = normalizeTitleForMatch(query)
        if (qLower.isNotEmpty()) {
            merged.sortWith(compareBy<AnimeRelease>(
                { item ->
                    val mainLower = item.displayTitle().trim().lowercase()
                    val engLower = item.englishTitle?.trim()?.lowercase() ?: ""
                    val mainNorm = normalizeTitleForMatch(item.displayTitle())
                    val engNorm = item.englishTitle?.let { normalizeTitleForMatch(it) } ?: ""
                    when {
                        mainLower.startsWith(qLower) || engLower.startsWith(qLower) ||
                            (qNorm.isNotEmpty() && (mainNorm.startsWith(qNorm) || engNorm.startsWith(qNorm))) -> 0
                        mainLower.contains(qLower) || engLower.contains(qLower) ||
                            (qNorm.isNotEmpty() && (mainNorm.contains(qNorm) || engNorm.contains(qNorm))) -> 1
                        else -> 2
                    }
                },
                { item ->
                    if (item.source == AnimeSource.AniLiberty) 0 else 1
                }
            ))
        }
        return merged
    }

    fun searchReleases(query: String, genres: List<CatalogGenre> = emptyList()): ApiResult<SearchReleasesResult> =
        searchCatalog(CatalogFilters(query = query, genres = genres))

    fun searchCatalog(filters: CatalogFilters): ApiResult<SearchReleasesResult> {
        val latch = CountDownLatch(1)
        var finalRes: ApiResult<SearchReleasesResult> = ApiResult.Err("Не выполнено")
        searchCatalogProgressive(filters) { res, isFinal ->
            if (isFinal) {
                finalRes = res
                latch.countDown()
            }
        }
        latch.await()
        return finalRes
    }

    fun searchCatalogProgressive(
        filters: CatalogFilters,
        onUpdate: (ApiResult<SearchReleasesResult>, Boolean) -> Unit
    ) {
        val trimmed = filters.query.trim()
        val page = filters.page.coerceAtLeast(1)
        val effFilters = filters.copy(query = trimmed, page = page)

        fun applySort(items: List<AnimeRelease>): List<AnimeRelease> {
            if (trimmed.isNotEmpty()) return items
            return when (effFilters.sort) {
                CatalogSort.UPDATED -> items.sortedByDescending { it.year ?: 0 }
                CatalogSort.RATING -> items.sortedByDescending { it.score ?: 0f }
                CatalogSort.POPULARITY -> items
            }
        }

        fun filterAlWithoutSh(alItems: List<AnimeRelease>, alGenresOnServer: Boolean): List<AnimeRelease> {
            return if (effFilters.hasActiveFilters()) {
                alItems.filter { item ->
                    if (alGenresOnServer && item.genres.isEmpty()) {
                        releaseMatchesFilters(item, effFilters.copy(genres = emptyList()), emptySet())
                    } else {
                        releaseMatchesFilters(item, effFilters, emptySet())
                    }
                }
            } else {
                alItems
            }
        }

        val lock = Any()
        var alDone: ApiResult<Triple<List<AnimeRelease>, Boolean, Boolean>>? = null
        var shDone: ApiResult<Pair<List<AnimeRelease>, Boolean>>? = null

        fun maybeEmit() {
            var partialToEmit: ApiResult<SearchReleasesResult>? = null
            var finalToEmit: ApiResult<SearchReleasesResult>? = null
            synchronized(lock) {
                val alRes = alDone
                val shRes = shDone
                if (alRes != null && shRes == null) {
                    if (alRes is ApiResult.Ok) {
                        val (alItems, alMore, alGenresOnServer) = alRes.value
                        val filtered = filterAlWithoutSh(alItems, alGenresOnServer)
                        if (filtered.isNotEmpty()) {
                            partialToEmit = ApiResult.Ok(
                                SearchReleasesResult(
                                    items = applySort(mergeAndRankResults(trimmed, filtered, emptyList())),
                                    warning = null,
                                    hasMore = alMore,
                                    page = page
                                )
                            )
                        }
                    }
                } else if (shRes != null && alRes == null) {
                    if (shRes is ApiResult.Ok) {
                        val (shItems, shMore) = shRes.value
                        if (shItems.isNotEmpty()) {
                            partialToEmit = ApiResult.Ok(
                                SearchReleasesResult(
                                    items = applySort(mergeAndRankResults(trimmed, emptyList(), shItems)),
                                    warning = null,
                                    hasMore = shMore,
                                    page = page
                                )
                            )
                        }
                    }
                } else if (alRes != null && shRes != null) {
                    finalToEmit = when {
                        alRes is ApiResult.Ok && shRes is ApiResult.Ok -> {
                            val (alItems, alMore, _) = alRes.value
                            val (shItems, shMore) = shRes.value
                            val shTitles = HashSet<String>()
                            for (item in shItems) {
                                val mk = normalizeTitleForMatch(item.displayTitle())
                                if (mk.isNotEmpty()) shTitles.add(mk)
                                item.englishTitle?.let { en ->
                                    val ek = normalizeTitleForMatch(en)
                                    if (ek.isNotEmpty()) shTitles.add(ek)
                                }
                            }
                            val filteredAl = if (effFilters.hasActiveFilters()) {
                                alItems.filter { releaseMatchesFilters(it, effFilters, shTitles) }
                            } else {
                                alItems
                            }
                            ApiResult.Ok(
                                SearchReleasesResult(
                                    items = applySort(mergeAndRankResults(trimmed, filteredAl, shItems)),
                                    warning = null,
                                    hasMore = shMore || alMore,
                                    page = page
                                )
                            )
                        }
                        alRes is ApiResult.Err && shRes is ApiResult.Ok -> {
                            val (shItems, shMore) = shRes.value
                            ApiResult.Ok(
                                SearchReleasesResult(
                                    items = applySort(mergeAndRankResults(trimmed, emptyList(), shItems)),
                                    warning = null,
                                    hasMore = shMore,
                                    page = page
                                )
                            )
                        }
                        alRes is ApiResult.Ok && shRes is ApiResult.Err -> {
                            val (alItems, alMore, alGenresOnServer) = alRes.value
                            val filteredAl = filterAlWithoutSh(alItems, alGenresOnServer)
                            val shErr = shRes.message
                            if (filteredAl.isEmpty()) {
                                ApiResult.Err(shErr)
                            } else {
                                ApiResult.Ok(
                                    SearchReleasesResult(
                                        items = applySort(mergeAndRankResults(trimmed, filteredAl, emptyList())),
                                        warning = "Shikimori: $shErr (показаны результаты AniLiberty)",
                                        hasMore = alMore,
                                        page = page
                                    )
                                )
                            }
                        }
                        else -> {
                            val alErr = (alRes as ApiResult.Err).message
                            val shErr = (shRes as ApiResult.Err).message
                            ApiResult.Err("Shikimori: $shErr\nAniLiberty: $alErr")
                        }
                    }
                }
            }
            partialToEmit?.let { onUpdate(it, false) }
            finalToEmit?.let { onUpdate(it, true) }
        }

        searchPool.execute {
            val res = searchAniLibertyCatalog(effFilters)
            synchronized(lock) { alDone = res }
            maybeEmit()
        }
        searchPool.execute {
            val res = searchShikimoriCatalog(effFilters)
            synchronized(lock) { shDone = res }
            maybeEmit()
        }
    }

    private enum class KodikCheckStatus { Available, NotFound, NetworkError }

    fun fetchRandomDailyAnime(
        watched: List<WatchedEntry>,
        current: AnimeRelease? = null
    ): ApiResult<AnimeRelease> {
        val exclSh = HashSet<Long>()
        val exclAl = HashSet<Long>()
        val exclTitles = HashSet<String>()

        for (w in watched) {
            val st = normalizeStatus(w.status)
            if (st != STATUS_WATCHING && st != STATUS_WATCHED) continue
            w.shikimoriId?.takeIf { it > 0L }?.let { exclSh.add(it) }
            if (w.id > 0L) {
                if (w.source == AnimeSource.Shikimori) exclSh.add(w.id) else exclAl.add(w.id)
            }
            val tk = normalizeTitleForMatch(w.title)
            if (tk.isNotEmpty()) exclTitles.add(tk)
            w.englishTitle?.let { en ->
                val ek = normalizeTitleForMatch(en)
                if (ek.isNotEmpty()) exclTitles.add(ek)
            }
        }
        if (current != null) {
            current.effectiveShikimoriId()?.let { exclSh.add(it) }
            if (current.id > 0L) {
                if (current.source == AnimeSource.Shikimori) exclSh.add(current.id) else exclAl.add(current.id)
            }
            for (raw in listOfNotNull(current.displayTitle(), current.mainTitle, current.englishTitle)) {
                val k = normalizeTitleForMatch(raw)
                if (k.isNotEmpty()) exclTitles.add(k)
            }
        }

        fun isExcluded(r: AnimeRelease): Boolean {
            r.effectiveShikimoriId()?.let { if (exclSh.contains(it)) return true }
            if (r.id > 0L) {
                val hit = if (r.source == AnimeSource.Shikimori) exclSh.contains(r.id) else exclAl.contains(r.id)
                if (hit) return true
            }
            for (raw in listOfNotNull(r.displayTitle(), r.mainTitle, r.englishTitle)) {
                val k = normalizeTitleForMatch(raw)
                if (k.isNotEmpty() && exclTitles.contains(k)) return true
            }
            return false
        }

        fun parseKodikGetPlayerAvailability(body: String): Boolean? {
            return try {
                val root = JSONObject(body.trim())
                if (!root.optBoolean("found", false)) return false
                val link = root.optString("link", "").trim()
                link.isNotEmpty() && !link.lowercase().contains("not found")
            } catch (_: Throwable) {
                null
            }
        }

        fun parseKodikSearchAvailability(body: String): Boolean? {
            return try {
                val results = JSONObject(body.trim()).optJSONArray("results") ?: return null
                for (i in 0 until results.length()) {
                    val obj = results.optJSONObject(i) ?: continue
                    val link = obj.optString("link", "").trim()
                    if (link.isNotEmpty() && !link.lowercase().contains("not found")) return true
                }
                false
            } catch (_: Throwable) {
                null
            }
        }

        fun checkKodikSearchUrl(urlStr: String): KodikCheckStatus {
            var conn: HttpURLConnection? = null
            return try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = 5_000
                    readTimeout = 6_000
                    setRequestProperty("User-Agent", USER_AGENT)
                    setRequestProperty("Accept", "application/json")
                }
                val code = conn.responseCode
                if (code == 404) return KodikCheckStatus.NotFound
                if (code !in 200..299) return KodikCheckStatus.NetworkError
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                when (parseKodikSearchAvailability(body)) {
                    true -> KodikCheckStatus.Available
                    false -> KodikCheckStatus.NotFound
                    null -> KodikCheckStatus.NetworkError
                }
            } catch (_: Throwable) {
                KodikCheckStatus.NetworkError
            } finally {
                conn?.disconnect()
            }
        }

        fun checkKodikByShikimoriId(shId: Long): KodikCheckStatus {
            if (shId <= 0L) return KodikCheckStatus.NotFound
            var conn: HttpURLConnection? = null
            try {
                val apiUrl = "$KODIK_GET_PLAYER_API_URL?token=$KODIK_ADD_PLAYER_TOKEN&shikimoriID=$shId&url=$KODIK_WIDGET_BASE_URL/&title=Kodik"
                val c = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = 5_000
                    readTimeout = 6_000
                    setRequestProperty("User-Agent", USER_AGENT)
                    setRequestProperty("Accept", "application/json")
                }
                conn = c
                val code = c.responseCode
                if (code == 404) return KodikCheckStatus.NotFound
                if (code in 200..299) {
                    val body = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    when (parseKodikGetPlayerAvailability(body)) {
                        true -> return KodikCheckStatus.Available
                        false -> return KodikCheckStatus.NotFound
                        null -> {}
                    }
                }
            } catch (_: Throwable) {
            } finally {
                conn?.disconnect()
            }
            for (base in KODIK_SEARCH_API_URLS) {
                val url = "$base?token=$KODIK_ADD_PLAYER_TOKEN&shikimori_id=$shId&limit=1"
                val st = checkKodikSearchUrl(url)
                if (st != KodikCheckStatus.NetworkError) return st
            }
            return KodikCheckStatus.NetworkError
        }

        fun checkKodikAvailability(cand: AnimeRelease): Pair<KodikCheckStatus, AnimeRelease> {
            val directShId = cand.effectiveShikimoriId()
            if (directShId != null) {
                return checkKodikByShikimoriId(directShId) to cand
            }
            val resolvedShId = findShikimoriIdByQuery(cand.displayTitle(), cand.year)
                ?: cand.englishTitle?.let { findShikimoriIdByQuery(it, cand.year) }
            if (resolvedShId != null && resolvedShId > 0L) {
                return checkKodikByShikimoriId(resolvedShId) to cand.copy(shikimoriId = resolvedShId)
            }
            val encoded = URLEncoder.encode(cand.displayTitle(), "UTF-8").replace("+", "%20")
            if (encoded.isBlank()) return KodikCheckStatus.NotFound to cand
            for (base in KODIK_SEARCH_API_URLS) {
                val url = "$base?token=$KODIK_ADD_PLAYER_TOKEN&title=$encoded&types=anime,anime-serial&limit=5"
                val st = checkKodikSearchUrl(url)
                if (st != KodikCheckStatus.NetworkError) return st to cand
            }
            return KodikCheckStatus.NetworkError to cand
        }

        var lastResort: AnimeRelease? = null
        var kodikNetErrors = 0
        var checkedWithoutDesc = 0

        // Primary source: Shikimori (pure random, NO filters, reuses route memory + proxy fallback)
        for (attempt in 0 until 4) {
            val res = getShikimoriJson("/api/animes?order=random&limit=20&censored=true")
            if (res is ApiResult.Ok) {
                val (body, activeBase) = res.value
                try {
                    val arr = JSONArray(body)
                    val candidates = ArrayList<AnimeRelease>(arr.length())
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val parsed = parseShikimoriReleaseObj(obj, activeBase)
                        if (parsed.displayTitle().isNotBlank()) candidates.add(parsed)
                    }
                    if (candidates.isNotEmpty()) {
                        val start = (Math.abs(System.nanoTime()) % candidates.size.toLong()).toInt()
                        var notFoundCount = 0
                        var excludedCount = 0
                        for (i in candidates.indices) {
                            var cand = candidates[(start + i) % candidates.size]
                            if (isExcluded(cand)) {
                                excludedCount++
                                continue
                            }
                            val (status, updatedCand) = checkKodikAvailability(cand)
                            cand = updatedCand
                            when (status) {
                                KodikCheckStatus.NotFound -> {
                                    notFoundCount++
                                    Log.d("DailyAnime", "skip shId=${cand.effectiveShikimoriId()} title='${cand.displayTitle()}' kodik=not_found")
                                    continue
                                }
                                KodikCheckStatus.NetworkError -> {
                                    kodikNetErrors++
                                    Log.w("DailyAnime", "kodik network error ($kodikNetErrors) shId=${cand.effectiveShikimoriId()}")
                                    if (kodikNetErrors >= 2) break
                                    continue
                                }
                                KodikCheckStatus.Available -> {
                                    kodikNetErrors = 0
                                    val shId = cand.effectiveShikimoriId()
                                    val enriched = if (shId != null) {
                                        val meta = fetchShikimoriDetails(shId)
                                        if (meta != null) {
                                            cand.copy(
                                                description = sanitizeDescription(meta.description) ?: sanitizeDescription(cand.description),
                                                genres = if (meta.genres.isNotEmpty()) meta.genres else cand.genres,
                                                episodesTotal = meta.episodesTotal ?: cand.episodesTotal,
                                                releaseType = meta.releaseType ?: cand.releaseType,
                                                posterUrl = meta.posterUrl ?: cand.posterUrl,
                                                thumbUrl = meta.thumbUrl ?: cand.thumbUrl
                                            )
                                        } else {
                                            cand.copy(description = sanitizeDescription(cand.description))
                                        }
                                    } else {
                                        cand.copy(description = sanitizeDescription(cand.description))
                                    }
                                    if (enriched.description != null) {
                                        return ApiResult.Ok(enriched)
                                    }
                                    Log.d("DailyAnime", "candidate shId=$shId title='${enriched.displayTitle()}' has no description, keeping as last resort")
                                    if (lastResort == null) lastResort = enriched
                                    checkedWithoutDesc++
                                    if (checkedWithoutDesc >= 5) break
                                }
                            }
                        }
                        if (kodikNetErrors >= 2 || checkedWithoutDesc >= 5) break
                        Log.w("DailyAnime", "shikimori attempt=${attempt + 1} batch=${candidates.size} excluded=$excludedCount kodikNotFound=$notFoundCount")
                    }
                } catch (t: Throwable) {
                    Log.w("DailyAnime", "shikimori parse failed: ${t.message}")
                }
            } else {
                Log.w("DailyAnime", "shikimori failed attempt=${attempt + 1}: ${(res as ApiResult.Err).message} -> fallback AniLiberty")
                break
            }
        }

        // Fallback source: AniLiberty v1 random releases (pure random, NO filters)
        if (kodikNetErrors < 2) {
            val alRes = getJsonText("$BASE_URL/api/v1/anime/releases/random?limit=15")
            if (alRes is ApiResult.Ok) {
                val parsed = parseAniLibertyCatalogJson(alRes.value)
                if (parsed is ApiResult.Ok) {
                    val candidates = parsed.value.first.filter { it.displayTitle().isNotBlank() }
                    if (candidates.isNotEmpty()) {
                        val start = (Math.abs(System.nanoTime()) % candidates.size.toLong()).toInt()
                        for (i in candidates.indices) {
                            var cand = candidates[(start + i) % candidates.size]
                            if (isExcluded(cand)) continue
                            val (status, updatedCand) = checkKodikAvailability(cand)
                            cand = updatedCand
                            when (status) {
                                KodikCheckStatus.NotFound -> continue
                                KodikCheckStatus.NetworkError -> {
                                    kodikNetErrors++
                                    if (kodikNetErrors >= 2) break
                                    continue
                                }
                                KodikCheckStatus.Available -> {
                                    kodikNetErrors = 0
                                    val cleanCand = cand.copy(description = sanitizeDescription(cand.description))
                                    if (cleanCand.description != null) {
                                        return ApiResult.Ok(cleanCand)
                                    }
                                    if (lastResort == null) lastResort = cleanCand
                                }
                            }
                        }
                    }
                }
            }
        }

        lastResort?.let { return ApiResult.Ok(it) }
        if (kodikNetErrors >= 2) {
            return ApiResult.Err("Не удалось проверить доступность аниме в Kodik (ошибка сети). Попробуйте ещё раз.")
        }
        return ApiResult.Err("Не удалось подобрать случайное аниме, доступное в Kodik (все найденные уже в списках «Смотрю»/«Просмотрено» или отсутствуют в плеере). Попробуйте ещё раз.")
    }

    fun fetchShikimoriDescription(id: Long): String? {
        val (body, _) = (getShikimoriJson("/api/animes/$id") as? ApiResult.Ok)?.value ?: return null
        return try {
            val obj = JSONObject(body)
            sanitizeDescription(obj.optStringOrNull("description"))
                ?: sanitizeDescription(obj.optStringOrNull("description_html"))
        } catch (_: Exception) {
            null
        }
    }

    fun cleanMarkup(input: String): String {
        val withNewlines = input
            .replace("<br>", "\n")
            .replace("<br/>", "\n")
            .replace("<br />", "\n")
            .replace("\r\n", "\n")

        val out = StringBuilder(withNewlines.length)
        var i = 0
        val len = withNewlines.length
        while (i < len) {
            val c = withNewlines[i]
            if (c == '<') {
                val close = withNewlines.indexOf('>', i + 1)
                if (close >= 0) {
                    i = close + 1
                    continue
                }
            }
            if (c == '[' && i + 1 < len) {
                val next = withNewlines[i + 1]
                if (next == '/' || next in 'a'..'z' || next in 'A'..'Z') {
                    val close = withNewlines.indexOf(']', i + 1)
                    if (close >= 0) {
                        i = close + 1
                        continue
                    }
                }
            }
            out.append(c)
            i++
        }
        val decoded = out.toString()
            .replace("&quot;", "\"")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
            .replace("&mdash;", "—")
            .replace("&ndash;", "–")
            .replace("&laquo;", "«")
            .replace("&raquo;", "»")
            .replace("&hellip;", "…")
        val collapsed = StringBuilder(decoded.length)
        var newlineRun = 0
        for (ch in decoded) {
            if (ch == '\n') {
                newlineRun++
                if (newlineRun <= 2) collapsed.append(ch)
            } else {
                newlineRun = 0
                collapsed.append(ch)
            }
        }
        return collapsed.toString().trim()
    }

    fun sanitizeDescription(raw: String?): String? {
        val cleaned = raw?.let { cleanMarkup(it) } ?: return null
        if (cleaned.isEmpty()) return null
        val norm = cleaned.trim().trimEnd('.', '!', ':', ' ').lowercase()
        return when (norm) {
            "",
            "нет описания",
            "описание отсутствует",
            "отсутствует описание",
            "без описания",
            "no description",
            "no synopsis",
            "n/a",
            "none",
            "-" -> null
            else -> cleaned
        }
    }

    fun normalizeTitleForMatch(title: String): String {
        return title
            .lowercase()
            .replace('ё', 'е')
            .replace(Regex("[^a-zа-я0-9]+"), " ")
            .trim()
    }

    private val GENERIC_WORDS = setOf(
        "волшебник", "маг", "мастер", "герой", "рыцарь", "король", "принц",
        "мир", "жизнь", "история", "легенда", "хроники", "школа", "академия",
        "девушка", "любовь", "перерождение", "из", "в", "на", "по", "со", "не",
        "и", "о", "с", "к", "у", "а", "но", "как", "что", "это", "мой", "моя",
        "мое", "мной", "другой", "другого", "мира", "the", "of", "in", "to", "a",
        "no", "wa", "wo", "ga", "ni"
    )

    private fun isGenericWord(w: String): Boolean = w.length <= 2 || GENERIC_WORDS.contains(w)

    fun levenshteinDistance(a: String, b: String): Int {
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in a.indices) {
            curr[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                curr[j + 1] = minOf(prev[j + 1] + 1, curr[j] + 1, prev[j] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }

    fun levenshteinSimilarity(a: String, b: String): Double {
        val maxLen = maxOf(a.length, b.length)
        if (maxLen == 0) return 1.0
        return 1.0 - (levenshteinDistance(a, b).toDouble() / maxLen)
    }

    private fun yearBonus(expectedYear: Int?, candidateYear: Int?): Int {
        if (expectedYear == null || candidateYear == null || expectedYear <= 1900 || candidateYear <= 1900) return 0
        val diff = kotlin.math.abs(expectedYear - candidateYear)
        return when {
            diff == 0 -> 80
            diff == 1 -> 25
            diff >= 3 -> -60
            else -> 0
        }
    }

    fun scoreTitleMatch(
        query: String,
        candidate: String,
        expectedYear: Int? = null,
        candidateYear: Int? = null
    ): Int {
        val q = normalizeTitleForMatch(query)
        val c = normalizeTitleForMatch(candidate)
        if (q.isEmpty() || c.isEmpty()) return 0
        val yBonus = yearBonus(expectedYear, candidateYear)
        if (c == q) return maxOf(0, 1000 + yBonus)

        val qTokens = q.split(' ').filter { it.isNotEmpty() }.toSet()
        val cTokens = c.split(' ').filter { it.isNotEmpty() }.toSet()
        if (qTokens.isEmpty() || cTokens.isEmpty()) return 0

        val commonSet = qTokens.intersect(cTokens)
        val common = commonSet.size
        val sharedMeaningful = commonSet.count { !isGenericWord(it) }
        val levSim = levenshteinSimilarity(q, c)

        if (c.startsWith("$q ") && (qTokens.size >= 2 || sharedMeaningful >= 1)) {
            return maxOf(0, 850 - minOf(150, c.length - q.length) + yBonus)
        }
        if (q.startsWith("$c ") && cTokens.size * 2 >= qTokens.size) {
            return maxOf(0, 800 - minOf(150, q.length - c.length) + yBonus)
        }

        if (qTokens.size >= 2 && cTokens.size >= 2) {
            if ((common <= 1 && levSim < 0.72) || (sharedMeaningful == 0 && levSim < 0.75)) {
                return 0
            }
        } else if (common == 0 && levSim < 0.78) {
            return 0
        }

        val union = qTokens.union(cTokens).size
        val jaccard = common.toDouble() / union
        val coverage = common.toDouble() / qTokens.size
        return if ((jaccard >= 0.45 && common >= 2) ||
            (coverage >= 0.70 && common >= 2 && sharedMeaningful >= 1) ||
            (levSim >= 0.78 && (common >= 2 || qTokens.size == 1))
        ) {
            val combined = (jaccard * 0.45) + (coverage * 0.25) + (levSim * 0.30)
            maxOf(0, 300 + (combined * 520).toInt() + yBonus)
        } else {
            0
        }
    }

    private fun bestScoreForCandidate(
        query: String,
        russian: String?,
        name: String?,
        englishList: List<String> = emptyList(),
        expectedYear: Int? = null,
        candidateYear: Int? = null
    ): Int {
        var best = russian?.let { scoreTitleMatch(query, it, expectedYear, candidateYear) } ?: 0
        if (name != null) {
            best = maxOf(best, scoreTitleMatch(query, name, expectedYear, candidateYear))
        }
        for (e in englishList) {
            best = maxOf(best, scoreTitleMatch(query, e, expectedYear, candidateYear))
        }
        return best
    }

    private fun extractKeyWords(title: String): String? {
        val norm = normalizeTitleForMatch(title)
        val words = norm.split(' ')
            .filter { it.length >= 4 && !isGenericWord(it) }
            .sortedByDescending { it.length }
            .take(3)
        return if (words.size >= 2) words.joinToString(" ") else null
    }

    private fun queryShikimoriAndPickBest(
        searchQuery: String,
        scoreAgainst: String,
        expectedYear: Int? = null
    ): Long? {
        val encoded = URLEncoder.encode(searchQuery, "UTF-8").replace("+", "%20")
        val (body, _) = (getShikimoriJson("/api/animes?search=$encoded&limit=15") as? ApiResult.Ok)?.value ?: return null
        return try {
            val arr = JSONArray(body)
            var bestId: Long? = null
            var bestScore = 0
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optLong("id", 0L).takeIf { it > 0L } ?: continue
                val name = obj.optStringOrNull("name")
                val russian = obj.optStringOrNull("russian")?.trim()?.takeIf { it.isNotEmpty() }
                val candYear = obj.optStringOrNull("aired_on")?.takeIf { it.length >= 4 }?.substring(0, 4)?.toIntOrNull()
                val engList = ArrayList<String>()
                val engArr = obj.optJSONArray("english")
                if (engArr != null) {
                    for (j in 0 until engArr.length()) {
                        engArr.optString(j, "").trim().takeIf { it.isNotEmpty() }?.let { engList.add(it) }
                    }
                }
                val score = bestScoreForCandidate(scoreAgainst, russian, name, engList, expectedYear, candYear)
                if (score >= 480 && score > bestScore) {
                    bestScore = score
                    bestId = id
                }
            }
            bestId
        } catch (_: Exception) {
            null
        }
    }

    private fun findShikimoriIdByQuery(query: String, expectedYear: Int? = null): Long? {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return null
        queryShikimoriAndPickBest(trimmed, trimmed, expectedYear)?.let { return it }
        val cleaned = normalizeTitleForMatch(trimmed)
        if (cleaned.isNotEmpty() && cleaned != trimmed) {
            queryShikimoriAndPickBest(cleaned, trimmed, expectedYear)?.let { return it }
        }
        extractKeyWords(trimmed)?.let { kw ->
            queryShikimoriAndPickBest(kw, trimmed, expectedYear)?.let { return it }
        }
        return null
    }

    fun findBestAniLibertyMatch(
        title: String,
        englishTitle: String?,
        expectedYear: Int? = null
    ): AnimeRelease? {
        val queries = ArrayList<String>()
        fun addUnique(raw: String?) {
            val t = raw?.trim().orEmpty()
            if (t.isNotEmpty() && queries.none { it.equals(t, ignoreCase = true) }) {
                queries.add(t)
            }
        }
        addUnique(title)
        addUnique(englishTitle)
        addUnique(buildBaseFranchiseTitle(title))
        if (!englishTitle.isNullOrBlank()) addUnique(buildBaseFranchiseTitle(englishTitle))

        for (q in queries) {
            val encoded = URLEncoder.encode(q, "UTF-8").replace("+", "%20")
            val items = (searchAniLiberty(encoded) as? ApiResult.Ok)?.value ?: continue
            var bestItem: AnimeRelease? = null
            var bestScore = 0
            for (item in items) {
                if (item.id <= 0L) continue
                val score = bestScoreForCandidate(q, item.mainTitle, item.englishTitle, emptyList(), expectedYear, item.year)
                if (score >= 500 && score > bestScore) {
                    bestScore = score
                    bestItem = item
                }
            }
            if (bestItem != null) return bestItem
        }
        return null
    }

    private val alPosterCache = HashMap<String, List<String>>()

    fun findAniLibertyPosterFallback(
        title: String,
        englishTitle: String?,
        expectedYear: Int? = null
    ): List<String> {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return emptyList()
        val key = "${trimmed.lowercase()}|${englishTitle?.trim()?.lowercase().orEmpty()}|$expectedYear"
        synchronized(alPosterCache) {
            alPosterCache[key]?.let { return it }
        }
        val urls = ArrayList<String>(2)
        val best = findBestAniLibertyMatch(trimmed, englishTitle, expectedYear)
        if (best != null) {
            best.posterUrl?.takeIf { it.isNotBlank() && !ImageLoader.isMissingOr404Url(it) }?.let { urls.add(it) }
            best.thumbUrl?.takeIf { it.isNotBlank() && !ImageLoader.isMissingOr404Url(it) && !urls.contains(it) }?.let { urls.add(it) }
        }
        synchronized(alPosterCache) {
            if (alPosterCache.size > 256) alPosterCache.clear()
            alPosterCache[key] = urls
        }
        return urls
    }

    private fun normalizeVideoUrl(raw: String): String {
        val t = raw.trim()
        return when {
            t.startsWith("//") -> "https:$t"
            t.startsWith("http://") -> "https://${t.substring(7)}"
            else -> t
        }
    }

    private fun youtubeEmbedFromWatch(watchUrl: String): String? {
        val lower = watchUrl.lowercase()
        val shortIdx = lower.indexOf("youtu.be/")
        if (shortIdx >= 0) {
            val id = watchUrl.substring(shortIdx + "youtu.be/".length)
                .split('?', '&', '#', '/').firstOrNull()?.trim().orEmpty()
            if (id.isNotEmpty()) return "https://www.youtube.com/embed/$id?autoplay=1&rel=0"
        }
        if (lower.contains("youtube.com/watch")) {
            val vIdx = watchUrl.indexOf("v=")
            if (vIdx >= 0) {
                val id = watchUrl.substring(vIdx + 2)
                    .split('&', '#', '/').firstOrNull()?.trim().orEmpty()
                if (id.isNotEmpty()) return "https://www.youtube.com/embed/$id?autoplay=1&rel=0"
            }
        }
        if (lower.contains("youtube.com/embed/")) {
            return normalizeVideoUrl(watchUrl)
        }
        return null
    }

    private fun pickBestTrailer(videosArr: JSONArray?): Pair<String?, String?> {
        if (videosArr == null || videosArr.length() == 0) return null to null
        var bestScore = Int.MIN_VALUE
        var bestEmbed: String? = null
        var bestWatch: String? = null

        for (i in 0 until videosArr.length()) {
            val v = videosArr.optJSONObject(i) ?: continue
            val rawPlayer = v.optStringOrNull("player_url")?.trim()?.takeIf { it.isNotEmpty() }?.let { normalizeVideoUrl(it) }
            val rawWatch = v.optStringOrNull("url")?.trim()?.takeIf { it.isNotEmpty() }?.let { normalizeVideoUrl(it) }
            val watch = rawWatch ?: rawPlayer ?: continue
            val embed = rawPlayer ?: youtubeEmbedFromWatch(watch) ?: watch

            val kind = v.optStringOrNull("kind")?.lowercase() ?: ""
            val hosting = v.optStringOrNull("hosting")?.lowercase() ?: ""
            var score = when (kind) {
                "pv" -> 40
                "cm", "trailer", "promo", "teaser" -> 25
                else -> 10
            }
            score += when {
                hosting.contains("youtube") -> 20
                hosting.contains("vk") || hosting.contains("rutube") || hosting.contains("vimeo") -> 12
                else -> 0
            }
            if (score > bestScore) {
                bestScore = score
                bestEmbed = embed
                bestWatch = watch
            }
        }
        return bestEmbed to bestWatch
    }

    fun fetchShikimoriDetails(id: Long): FetchedMetadata? {
        val (body, activeBase) = (getShikimoriJson("/api/animes/$id") as? ApiResult.Ok)?.value ?: return null
        return try {
            val obj = JSONObject(body)
            val airedOn = obj.optStringOrNull("aired_on")
            val year = airedOn?.takeIf { it.length >= 4 }?.substring(0, 4)?.toIntOrNull()
            val ruTitle = obj.optStringOrNull("russian")?.takeIf { it.isNotBlank() }
                ?: obj.optStringOrNull("name")?.takeIf { it.isNotBlank() }
            val enTitle = obj.optJSONArray("english")?.let { arr ->
                (0 until arr.length()).firstNotNullOfOrNull { idx ->
                    arr.optString(idx, "").trim().takeIf { it.isNotEmpty() }
                }
            } ?: obj.optStringOrNull("name")?.takeIf { it.isNotBlank() }
            var desc = sanitizeDescription(obj.optStringOrNull("description"))
                ?: sanitizeDescription(obj.optStringOrNull("description_html"))
            if (desc == null && !ruTitle.isNullOrBlank()) {
                desc = findBestAniLibertyMatch(ruTitle, enTitle, year)
                    ?.description
                    ?.let { sanitizeDescription(it) }
            }

            val imgObj = obj.optJSONObject("image")
            val orig = imgObj?.optStringOrNull("original")?.takeUnless { ImageLoader.isMissingOr404Url(it) }
            val preview = imgObj?.optStringOrNull("preview")?.takeUnless { ImageLoader.isMissingOr404Url(it) }
            val x96 = imgObj?.optStringOrNull("x96")?.takeUnless { ImageLoader.isMissingOr404Url(it) }
            val posterUrl = (orig ?: preview ?: x96)?.let { normalizeShikimoriUrlWithBase(it, activeBase) }
            val thumbUrl = (preview ?: x96 ?: orig)?.let { normalizeShikimoriUrlWithBase(it, activeBase) }

            val episodes = obj.optIntOrNull("episodes")?.takeIf { it > 0 }
                ?: obj.optIntOrNull("episodes_aired")?.takeIf { it > 0 }
            val episodesAired = obj.optIntOrNull("episodes_aired")?.takeIf { it > 0 }
            val kind = obj.optStringOrNull("kind")?.let { mapShikimoriKind(it) }?.takeIf { it.isNotEmpty() }

            val genresArr = obj.optJSONArray("genres")
            val genres = ArrayList<String>()
            if (genresArr != null) {
                for (i in 0 until genresArr.length()) {
                    val g = genresArr.optJSONObject(i) ?: continue
                    val label = g.optStringOrNull("russian")?.takeIf { it.isNotBlank() }
                        ?: g.optStringOrNull("name")?.takeIf { it.isNotBlank() }
                    if (label != null) genres.add(label)
                }
            }
            val (trailerUrl, trailerWatchUrl) = pickBestTrailer(obj.optJSONArray("videos"))

            FetchedMetadata(
                shikimoriId = id,
                posterUrl = posterUrl,
                thumbUrl = thumbUrl,
                description = desc,
                episodesTotal = episodes,
                episodesAired = episodesAired,
                year = year,
                genres = genres,
                releaseType = kind,
                trailerUrl = trailerUrl,
                trailerWatchUrl = trailerWatchUrl,
                fromShikimori = true
            )
        } catch (_: Exception) {
            null
        }
    }

    fun fetchMetadata(
        title: String,
        englishTitle: String?,
        source: AnimeSource,
        id: Long,
        existingShikimoriId: Long?,
        checkStaleAniLiberty: Boolean = false,
        expectedYear: Int? = null
    ): FetchedMetadata? {
        val franchiseBase = FranchiseGrouping.extractFranchiseName(title).takeIf {
            it.isNotBlank() && !it.equals(title.trim(), ignoreCase = true)
        }
        var targetShId = existingShikimoriId?.takeIf { it > 0L }
            ?: (if (source == AnimeSource.Shikimori && id > 0L) id else null)
            ?: findShikimoriIdByQuery(title, expectedYear)
            ?: englishTitle?.let { findShikimoriIdByQuery(it, expectedYear) }
            ?: franchiseBase?.let { findShikimoriIdByQuery(it, expectedYear) }

        val bestAl = findBestAniLibertyMatch(title, englishTitle, expectedYear)
        if (targetShId == null && bestAl != null) {
            targetShId = bestAl.effectiveShikimoriId()
                ?: bestAl.englishTitle?.let { findShikimoriIdByQuery(it, expectedYear ?: bestAl.year) }
        }

        if (targetShId != null) {
            val shMeta = fetchShikimoriDetails(targetShId)
            if (shMeta != null) {
                val shouldReplace = if (checkStaleAniLiberty) {
                    bestAl == null
                } else {
                    false
                }
                return shMeta.copy(fromShikimori = true, replaceExistingMeta = shouldReplace)
            }
        }

        // Fallback to AniLiberty only when a high-similarity match exists
        if (bestAl != null) {
            return FetchedMetadata(
                shikimoriId = bestAl.effectiveShikimoriId(),
                posterUrl = bestAl.posterUrl,
                thumbUrl = bestAl.thumbUrl,
                description = bestAl.description?.let { cleanMarkup(it) }?.takeIf { it.isNotBlank() },
                episodesTotal = bestAl.episodesTotal,
                year = bestAl.year,
                genres = bestAl.genres,
                releaseType = bestAl.releaseType,
                ageRating = bestAl.ageRating,
                fromShikimori = false,
                replaceExistingMeta = false
            )
        }
        return null
    }

    fun isKodikBlockedHtml(html: String): Boolean {
        val lower = html.lowercase()
        if (lower.contains("плеер не найден") ||
            lower.contains("player not found") ||
            lower.contains("видео не найдено") ||
            lower.contains("ничего не найдено") ||
            lower.contains("контент не найден") ||
            lower.contains("error code:") ||
            lower.contains("error code") ||
            lower.contains("видео недоступно") ||
            lower.contains("видео запрещено") ||
            lower.contains("запрещено к просмотру") ||
            lower.contains("недоступно в вашей стране") ||
            lower.contains("доступ ограничен") ||
            lower.contains("video not found") ||
            lower.contains("blocked in your country")
        ) {
            return true
        }
        return html.length < 2000 &&
            !lower.contains("<iframe") &&
            !lower.contains("translations-box") &&
            !lower.contains("serial-translations-box") &&
            !lower.contains("movie-translations-box") &&
            !lower.contains("videoinfo") &&
            !lower.contains("/serial/") &&
            !lower.contains("/video/")
    }

    private fun hasKodikPlayerContent(html: String): Boolean {
        if (isKodikBlockedHtml(html)) return false
        val lower = html.lowercase()
        return lower.contains("translations-box") ||
            lower.contains("serial-translations-box") ||
            lower.contains("movie-translations-box") ||
            lower.contains("videoinfo") ||
            lower.contains("play_button") ||
            lower.contains("fp-player") ||
            lower.contains("<video") ||
            lower.contains("/serial/") ||
            lower.contains("/video/")
    }

    private fun decodeHtmlEntities(s: String): String = s
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&nbsp;", " ")

    private fun extractHtmlAttr(tag: String, attrName: String): String? {
        val regex = Regex(
            """(?:^|[\s<])${Regex.escape(attrName)}\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""",
            RegexOption.IGNORE_CASE
        )
        val match = regex.find(tag) ?: return null
        val raw = match.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: return null
        return decodeHtmlEntities(raw)
    }

    private fun isHtmlTagName(lower: String, lt: Int, tagWithBracket: String): Boolean {
        if (!lower.startsWith(tagWithBracket, lt)) return false
        val nextIdx = lt + tagWithBracket.length
        if (nextIdx >= lower.length) return false
        val ch = lower[nextIdx]
        return ch.isWhitespace() || ch == '>' || ch == '/'
    }

    private fun skipHtmlTagBlock(lower: String, start: Int, tagName: String): Int {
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

    private fun extractSelectBlock(html: String, markerClass: String): String? {
        val lower = html.lowercase()
        val needle = markerClass.lowercase()
        var pos = 0
        val len = lower.length
        while (pos < len) {
            val lt = lower.indexOf('<', pos)
            if (lt < 0) break
            if (isHtmlTagName(lower, lt, "<style")) {
                pos = skipHtmlTagBlock(lower, lt, "style")
                continue
            }
            if (isHtmlTagName(lower, lt, "<script")) {
                pos = skipHtmlTagBlock(lower, lt, "script")
                continue
            }
            if (lower.startsWith("<!--", lt)) {
                val endComment = lower.indexOf("-->", lt + 4)
                pos = if (endComment < 0) len else endComment + 3
                continue
            }
            val gt = html.indexOf('>', lt)
            if (gt < 0) break
            val tagEnd = gt + 1
            val tag = html.substring(lt, tagEnd)
            if (!tag.startsWith("</")) {
                val cls = extractHtmlAttr(tag, "class")
                if (cls != null && cls.lowercase().contains(needle)) {
                    val selectStart = lower.indexOf("<select", lt)
                    if (selectStart < 0) return null
                    val selectEnd = lower.indexOf("</select>", selectStart)
                    if (selectEnd < 0) return null
                    return html.substring(selectStart, selectEnd + "</select>".length)
                }
            }
            pos = tagEnd
        }
        return null
    }

    private fun stripHtmlTags(s: String): String {
        val noTags = s.replace(Regex("<[^>]*>"), " ")
        return decodeHtmlEntities(noTags).replace(Regex("\\s+"), " ").trim()
    }

    private data class ParsedKodikHtml(
        val translations: List<KodikTranslation>,
        val maxEpisodes: Int,
        val season: Int,
        val episodeUrls: Map<Int, String>
    )

    private fun extractSeasonFromUrl(url: String?): Int? {
        if (url.isNullOrBlank()) return null
        val m = Regex("""(?:[?&])season=(\d{1,3})""", RegexOption.IGNORE_CASE).find(url)
        return m?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
    }

    private fun parseKodikHtmlDetails(html: String, hostOrigin: String, pageUrl: String? = null): ParsedKodikHtml {
        val origin = normalizeKodikUrl(hostOrigin).trimEnd('/')
        var maxEpisodes = 0
        var activeSeason = extractSeasonFromUrl(pageUrl) ?: 1
        val episodeUrls = LinkedHashMap<Int, String>()
        val selectedRegex = Regex("""\bselected\b""", RegexOption.IGNORE_CASE)

        extractSelectBlock(html, "serial-seasons-box")?.let { seasonsBlock ->
            val optRegex = Regex("<option\\b[^>]*>", RegexOption.IGNORE_CASE)
            var firstSeason: Int? = null
            var selectedSeason: Int? = null
            for (m in optRegex.findAll(seasonsBlock)) {
                val sNum = extractHtmlAttr(m.value, "value")?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: continue
                if (firstSeason == null) firstSeason = sNum
                if (selectedRegex.containsMatchIn(m.value)) {
                    selectedSeason = sNum
                }
            }
            (selectedSeason ?: firstSeason)?.let { activeSeason = it }
        }

        extractSelectBlock(html, "serial-series-box")?.let { seriesBlock ->
            val optRegex = Regex("<option\\b[^>]*>", RegexOption.IGNORE_CASE)
            for (m in optRegex.findAll(seriesBlock)) {
                val epNum = extractHtmlAttr(m.value, "value")?.trim()?.toIntOrNull()
                if (epNum != null && epNum > 0) {
                    if (epNum > maxEpisodes) {
                        maxEpisodes = epNum
                    }
                    val epId = extractHtmlAttr(m.value, "data-id")?.trim()?.takeIf { it.isNotEmpty() }
                    val epHash = extractHtmlAttr(m.value, "data-hash")?.trim()?.takeIf { it.isNotEmpty() }
                    if (epId != null && epHash != null) {
                        episodeUrls[epNum] = "$origin/seria/$epId/$epHash/720p"
                    }
                }
            }
        }

        val blocks = ArrayList<Pair<String, Boolean>>()
        extractSelectBlock(html, "serial-translations-box")?.let { blocks.add(it to false) }
        extractSelectBlock(html, "movie-translations-box")?.let { blocks.add(it to true) }
        if (blocks.isEmpty()) {
            extractSelectBlock(html, "translations-box")?.let { blocks.add(it to false) }
        }

        val translations = ArrayList<KodikTranslation>()
        val seenKeys = HashSet<String>()
        var matchedSelectedEpisodeMap = false
        val pageBaseUrl = pageUrl?.substringBefore('?')?.trimEnd('/')?.lowercase().orEmpty()

        for ((block, defaultIsMovie) in blocks) {
            val optRegex = Regex("(<option\\b[^>]*>)(.*?)(?:</option>|(?=<option\\b|</select>))", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            for (m in optRegex.findAll(block)) {
                val tag = m.groupValues[1]
                val innerText = stripHtmlTags(m.groupValues[2])
                val translationId = (extractHtmlAttr(tag, "value") ?: extractHtmlAttr(tag, "data-translation-id"))
                    ?.trim()?.takeIf { it.isNotEmpty() }
                val mid = (extractHtmlAttr(tag, "data-media-id") ?: extractHtmlAttr(tag, "data-id"))
                    ?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val mhash = (extractHtmlAttr(tag, "data-media-hash") ?: extractHtmlAttr(tag, "data-hash"))
                    ?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val mediaType = extractHtmlAttr(tag, "data-media-type")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: if (defaultIsMovie) "video" else "serial"
                val trType = extractHtmlAttr(tag, "data-translation-type")?.lowercase() ?: ""
                val isSub = trType.contains("sub")
                val optEps = extractOptionEpisodesCount(innerText)
                if (optEps != null && optEps > maxEpisodes) {
                    maxEpisodes = optEps
                }
                val rawTitle = extractHtmlAttr(tag, "data-title")?.trim()?.takeIf { it.isNotEmpty() } ?: innerText
                var title = rawTitle.ifBlank { "Озвучка #$mid" }
                if (isSub && !title.lowercase().contains("субтит")) {
                    title = "$title (Субтитры)"
                }
                val embedUrl = "$origin/$mediaType/$mid/$mhash/720p"
                val dedupKey = "$mid:$mhash:$embedUrl"
                if (!seenKeys.add(dedupKey)) continue
                val isMovie = defaultIsMovie || mediaType == "video"
                val isSelectedOpt = selectedRegex.containsMatchIn(tag) ||
                    (pageBaseUrl.isNotEmpty() && embedUrl.lowercase() == pageBaseUrl)
                val attachedEpUrls = if (!isMovie && isSelectedOpt && episodeUrls.isNotEmpty()) {
                    matchedSelectedEpisodeMap = true
                    episodeUrls.toMap()
                } else {
                    emptyMap()
                }
                translations.add(
                    KodikTranslation(
                        title = title,
                        embedUrl = embedUrl,
                        translationId = translationId,
                        episodesCount = if (isMovie) 1 else (optEps ?: maxEpisodes),
                        isSubtitles = isSub,
                        isMovie = isMovie,
                        isFallbackFindPlayer = false,
                        season = activeSeason,
                        episodeUrls = attachedEpUrls
                    )
                )
            }
        }
        if (!matchedSelectedEpisodeMap && episodeUrls.isNotEmpty() && translations.size == 1 && !translations[0].isMovie) {
            translations[0] = translations[0].copy(episodeUrls = episodeUrls.toMap())
        }
        return ParsedKodikHtml(
            translations = translations,
            maxEpisodes = maxEpisodes,
            season = activeSeason,
            episodeUrls = episodeUrls
        )
    }

    fun parseKodikTranslationsHtml(html: String, hostOrigin: String): Pair<List<KodikTranslation>, Int> {
        val parsed = parseKodikHtmlDetails(html, hostOrigin, null)
        return parsed.translations to parsed.maxEpisodes
    }

    private fun extractOptionEpisodesCount(text: String): Int? {
        val m = Regex("""(\d{1,4})\s*(?:эп|сер|ep)""", RegexOption.IGNORE_CASE).find(text)
        val n = m?.groupValues?.getOrNull(1)?.toIntOrNull()
        return if (n != null && n in 1..4999) n else null
    }

    private fun extractFirstIframeSrc(html: String): String? {
        var firstValid: String? = null
        val regex = Regex("<iframe\\b[^>]*>", RegexOption.IGNORE_CASE)
        for (m in regex.findAll(html)) {
            val src = extractHtmlAttr(m.value, "src")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val norm = when {
                src.startsWith("//") -> "https:$src"
                src.startsWith("http://") || src.startsWith("https://") -> src
                else -> null
            } ?: continue
            val low = norm.lowercase()
            if (low.contains("kodik") || low.contains("aniqit") || low.contains("/serial/") || low.contains("/video/") || low.contains("/seria/")) {
                return norm
            }
            if (firstValid == null) firstValid = norm
        }
        return firstValid
    }

    fun normalizeKodikUrl(urlStr: String): String {
        val trimmed = urlStr.trim()
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("//")) "https:$trimmed" else trimmed
    }

    /** Strips non-numeric prefixes/slugs from Shikimori IDs (e.g. "x1519-black-lagoon" -> "1519", "z1519" -> "1519"). */
    fun normalizeKodikShikimoriId(raw: String): String {
        val trimmed = raw.trim()
        val digitsStart = trimmed.indexOfFirst { it in '0'..'9' }
        if (digitsStart < 0) return ""
        return trimmed.substring(digitsStart).takeWhile { it in '0'..'9' }
    }

    /** Cleans Russian titles for Kodik text search by removing guillemets «» and quotes. */
    fun cleanRussianTitleForKodik(raw: String): String {
        val cleaned = raw.replace(Regex("[«»\"„“”]"), " ")
        return cleaned.trim().replace(Regex("\\s+"), " ")
    }

    private fun parseRomanSeason(token: String): Int? = when (token.lowercase()) {
        "ii" -> 2
        "iii" -> 3
        "iv" -> 4
        "v" -> 5
        "vi" -> 6
        "vii" -> 7
        "viii" -> 8
        "ix" -> 9
        "x" -> 10
        else -> null
    }

    private fun parseOrdinalNumber(token: String): Int? {
        val low = token.lowercase()
        for (suffix in listOf("st", "nd", "rd", "th", "-й", "й", "-я", "я")) {
            if (low.endsWith(suffix)) {
                val numPart = low.removeSuffix(suffix)
                if (numPart.isNotEmpty() && numPart.all { it in '0'..'9' }) {
                    val n = numPart.toIntOrNull()
                    if (n != null && n in 1..30) return n
                }
            }
        }
        return null
    }

    private fun stripBracketsFromTitle(raw: String): String {
        val out = StringBuilder(raw.length)
        var roundDepth = 0
        var squareDepth = 0
        var cjkDepth = 0
        for (ch in raw) {
            when (ch) {
                '(' -> roundDepth++
                ')' -> if (roundDepth > 0) roundDepth--
                '[' -> squareDepth++
                ']' -> if (squareDepth > 0) squareDepth--
                '【' -> cjkDepth++
                '】' -> if (cjkDepth > 0) cjkDepth--
                else -> if (roundDepth == 0 && squareDepth == 0 && cjkDepth == 0) out.append(ch)
            }
        }
        return out.toString()
    }

    /**
     * Extracts target season/part number from a title:
     * `2nd Season`, `3rd Season`, `4th Season`, `5th Season`, `Season N`, `Part N`,
     * `ТВ-N`, `Сезон N`, `Часть N`, or trailing Roman numerals `II`, `III`, `IV`, `V`.
     */
    fun extractTargetSeason(title: String): Int? {
        val lower = title.lowercase()
        val tokens = lower
            .split(Regex("[^a-zа-яё0-9-]+"))
            .map { it.trim('-') }
            .filter { it.isNotEmpty() }

        for (i in tokens.indices) {
            val tok = tokens[i]
            val next = tokens.getOrNull(i + 1)

            // "ТВ-2", "TV-3", "ТВ2", "TV3"
            for (prefix in listOf("тв-", "tv-", "тв", "tv")) {
                if (tok.startsWith(prefix)) {
                    val rest = tok.removePrefix(prefix)
                    if (rest.isNotEmpty() && rest.all { it in '0'..'9' }) {
                        val n = rest.toIntOrNull()
                        if (n != null && n in 1..30) return n
                    }
                }
            }

            // "Season 2", "Part 2", "Сезон 2", "Часть 2", "ТВ 2", "TV 2"
            if (tok in setOf("season", "part", "cour", "сезон", "часть", "тв", "tv") && next != null) {
                val n = next.toIntOrNull()
                if (n != null && n in 1..30) return n
            }

            // "2nd Season", "3rd Season", "2-й сезон", "2 сезон", "2 часть"
            if (next != null && next in setOf("season", "сезон", "часть", "part")) {
                val n = parseOrdinalNumber(tok) ?: tok.toIntOrNull()?.takeIf { it in 1..30 }
                if (n != null) return n
            }

            // Standalone "s2", "s3", "s4", "s5"
            if (tok.startsWith("s") && tok.length >= 2) {
                val rest = tok.substring(1)
                if (rest.all { it in '0'..'9' }) {
                    val n = rest.toIntOrNull()
                    if (n != null && n in 2..30) return n
                }
            }
        }

        // Trailing Roman numeral (II, III, IV, V...) or trailing season digit (2..9) outside brackets
        val withoutBrackets = stripBracketsFromTitle(title)
        val cleanTokens = withoutBrackets
            .split(Regex("[^A-Za-zА-Яа-яЁё0-9]+"))
            .filter { it.isNotEmpty() }
        if (cleanTokens.size >= 2) {
            val last = cleanTokens.last()
            parseRomanSeason(last)?.let { return it }
            if (last.length == 1 && last[0] in '2'..'9') {
                return last.toInt()
            }
        }
        return null
    }

    /**
     * Builds a base franchise title by stripping brackets `[ТВ-2]`, `(2024)`, subtitles after `:`,
     * and season/part indicators (`2nd Season`, `Season N`, `Part N`, `ТВ-N`, `Сезон N`, `Часть N`, `II`..`V`).
     */
    fun buildBaseFranchiseTitle(raw: String): String {
        val noBrackets = stripBracketsFromTitle(raw)
        val cleanedQuotes = cleanRussianTitleForKodik(noBrackets)

        // Strip subtitle after `:` while preserving short prefixes like "Re:Zero"
        val colonSpaceIdx = cleanedQuotes.indexOf(": ")
        val withoutSubtitle = when {
            colonSpaceIdx >= 0 -> cleanedQuotes.substring(0, colonSpaceIdx).trim()
            else -> {
                val colonIdx = cleanedQuotes.indexOf(':')
                if (colonIdx >= 0 && cleanedQuotes.substring(0, colonIdx).trim().length >= 4) {
                    cleanedQuotes.substring(0, colonIdx).trim()
                } else {
                    cleanedQuotes
                }
            }
        }

        val rawWords = withoutSubtitle.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val kept = ArrayList<String>(rawWords.size)
        for (i in rawWords.indices) {
            val wClean = rawWords[i].trim { !it.isLetterOrDigit() && it != '-' }.lowercase()
            val nextClean = rawWords.getOrNull(i + 1)
                ?.trim { !it.isLetterOrDigit() && it != '-' }
                ?.lowercase()
                .orEmpty()

            val isTvDashNum = listOf("тв-", "tv-", "тв", "tv").any { p ->
                wClean.startsWith(p) && wClean.removePrefix(p).let { r -> r.isNotEmpty() && r.all { c -> c in '0'..'9' } }
            }
            val isKeywordNum = wClean in setOf("season", "part", "cour", "сезон", "часть", "тв", "tv") &&
                nextClean.isNotEmpty() && nextClean.all { it in '0'..'9' }
            val isNumKeyword = nextClean in setOf("season", "сезон", "часть", "part") &&
                (parseOrdinalNumber(wClean) != null || (wClean.isNotEmpty() && wClean.all { it in '0'..'9' }))
            val isShortSeason = wClean.startsWith("s") && wClean.length >= 2 &&
                wClean.substring(1).all { it in '0'..'9' }

            if (kept.isNotEmpty() && (isTvDashNum || isKeywordNum || isNumKeyword || isShortSeason)) {
                break
            }
            kept.add(rawWords[i])
        }

        while (kept.size >= 2) {
            val lastClean = kept.last().trim { !it.isLetterOrDigit() }.lowercase()
            val isTrailingRoman = parseRomanSeason(lastClean) != null
            val isTrailingDigit = lastClean.length == 1 && lastClean[0] in '2'..'9'
            if (isTrailingRoman || isTrailingDigit) {
                kept.removeAt(kept.lastIndex)
            } else {
                break
            }
        }

        return kept.joinToString(" ")
            .trimEnd(':', '-', '–', '—', '/', ',', '.')
            .trim()
    }

    private fun kodikItemShikimoriId(item: JSONObject): String {
        val mat = item.optJSONObject("material_data")
        val fromMat = mat?.opt("shikimori_id")?.toString()?.let { normalizeKodikShikimoriId(it) }.orEmpty()
        if (fromMat.isNotEmpty()) return fromMat
        return item.opt("shikimori_id")?.toString()?.let { normalizeKodikShikimoriId(it) }.orEmpty()
    }

    private fun kodikItemYear(item: JSONObject): Int? {
        val matYear = item.optJSONObject("material_data")?.optIntOrNull("year")?.takeIf { it > 1900 }
        if (matYear != null) return matYear
        return item.optIntOrNull("year")?.takeIf { it > 1900 }
    }

    private fun kodikItemLastSeason(item: JSONObject): Int? =
        item.optIntOrNull("last_season")?.takeIf { it > 0 }

    private fun kodikItemResolvedSeason(item: JSONObject): Int? =
        kodikItemLastSeason(item)
            ?: extractTargetSeason(item.optString("title_orig", ""))
            ?: extractTargetSeason(item.optString("title", ""))

    private fun kodikItemHasSeason(item: JSONObject, targetSeason: Int): Boolean {
        val seasonsObj = item.optJSONObject("seasons") ?: return false
        return seasonsObj.has(targetSeason.toString())
    }

    private fun kodikItemSeasonCount(item: JSONObject): Int {
        return item.optJSONObject("seasons")?.length() ?: 0
    }

    private fun kodikItemSeasonLinkAndEps(item: JSONObject, targetSeason: Int): Pair<String?, Int?> {
        val seasonObj = item.optJSONObject("seasons")?.optJSONObject(targetSeason.toString())
            ?: return null to null
        val link = seasonObj.optString("link", "").trim()
            .takeIf { it.isNotEmpty() }
            ?.let { normalizeKodikUrl(it) }
            ?.takeIf { it.isNotEmpty() }
        val eps = seasonObj.optJSONObject("episodes")?.length()?.takeIf { it > 0 }
        return link to eps
    }

    private fun appendKodikSeasonParam(url: String, season: Int): String {
        if (url.lowercase().contains("season=")) return url
        val sep = if (url.contains("?")) "&" else "?"
        val withSeason = "$url${sep}season=$season"
        return if (withSeason.lowercase().contains("episode=")) withSeason else "$withSeason&episode=1"
    }

    private fun scoreKodikItem(
        item: JSONObject,
        targetShId: String,
        targetSeason: Int?,
        targetYear: Int?
    ): Int {
        var score = 0

        // Priority 1: exact material_data.shikimori_id / shikimori_id match
        val itemShId = kodikItemShikimoriId(item)
        if (targetShId.isNotEmpty() && itemShId == targetShId) {
            score += 10_000
        }

        // Priority 2: season number match (last_season, title/title_orig, or `seasons` dict key)
        val itemLastSeason = kodikItemLastSeason(item)
        val titleSeason = extractTargetSeason(item.optString("title", ""))
        val origSeason = extractTargetSeason(item.optString("title_orig", ""))
        val resolvedSeason = itemLastSeason ?: origSeason ?: titleSeason
        val seasonsCount = kodikItemSeasonCount(item)

        if (targetSeason != null) {
            val hasInSeasons = kodikItemHasSeason(item, targetSeason)
            val directMatch = itemLastSeason == targetSeason ||
                titleSeason == targetSeason ||
                origSeason == targetSeason
            if (directMatch) {
                score += 1_000
                if (seasonsCount <= 1) {
                    score += 150
                }
            } else if (hasInSeasons) {
                // Multi-season Kodik object containing targetSeason in `seasons` dictionary
                score += 750
            } else if (resolvedSeason != null && resolvedSeason != targetSeason) {
                score -= 400
            } else if (targetSeason == 1) {
                score += 200
            }
        } else if (resolvedSeason != null) {
            score += if (resolvedSeason == 1) 100 else -100
        } else {
            score += 100
        }

        // Priority 3: release year match (material_data.year == anime.year)
        val itemYear = kodikItemYear(item)
        if (targetYear != null && itemYear != null) {
            val diff = kotlin.math.abs(targetYear - itemYear)
            score += when {
                diff == 0 -> 300
                diff == 1 -> 100
                diff >= 3 -> -150
                else -> 0
            }
        }

        return score
    }

    private fun kodikItemsToTranslations(
        items: List<JSONObject>,
        targetSeason: Int?
    ): List<KodikTranslation>? {
        val translations = ArrayList<KodikTranslation>(items.size)
        val seen = HashSet<String>()

        for (item in items) {
            val rawLink = item.optString("link", "").trim()
            var embedUrl = normalizeKodikUrl(rawLink)
            if (embedUrl.isEmpty()) continue

            val mediaType = item.optString("type", "")
            val isMovie = mediaType.equals("anime", ignoreCase = true) ||
                embedUrl.lowercase().contains("/video/")

            var seasonEpsOverride: Int? = null
            if (targetSeason != null && !isMovie && kodikItemHasSeason(item, targetSeason)) {
                val isMultiSeason = kodikItemSeasonCount(item) > 1 ||
                    kodikItemLastSeason(item) != targetSeason
                val (seasonLink, seasonEps) = kodikItemSeasonLinkAndEps(item, targetSeason)
                if (!seasonLink.isNullOrEmpty()) {
                    embedUrl = seasonLink
                }
                if (isMultiSeason || targetSeason > 1) {
                    embedUrl = appendKodikSeasonParam(embedUrl, targetSeason)
                }
                seasonEpsOverride = seasonEps
            }

            val trObj = item.optJSONObject("translation")
            val trId = trObj?.optLong("id", 0L) ?: 0L
            val trType = trObj?.optString("type", "")?.lowercase() ?: ""
            val isSub = trType.contains("sub")
            var title = trObj?.optString("title", "")?.trim().orEmpty()
            if (title.isEmpty()) {
                title = if (trId > 0L) "Озвучка #$trId" else "Kodik"
            }
            if (isSub && !title.lowercase().contains("субтит")) {
                title = "$title (Субтитры)"
            }
            val dedupKey = "$trId:$embedUrl"
            if (!seen.add(dedupKey)) continue

            val episodesCount = if (isMovie) {
                1
            } else {
                seasonEpsOverride
                    ?: item.optInt("episodes_count", 0).takeIf { it > 0 }
                    ?: item.optInt("last_episode", 0)
            }
            translations.add(
                KodikTranslation(
                    title = title,
                    embedUrl = embedUrl,
                    translationId = if (trId > 0L) trId.toString() else null,
                    episodesCount = episodesCount,
                    isSubtitles = isSub,
                    isMovie = isMovie,
                    isFallbackFindPlayer = false
                )
            )
        }

        return translations.takeIf { it.isNotEmpty() }
    }

    private fun selectBestKodikTranslations(
        results: List<JSONObject>,
        targetShId: String,
        targetSeason: Int?,
        targetYear: Int?,
        pickBestRelease: Boolean
    ): List<KodikTranslation>? {
        val valid = results.filter { normalizeKodikUrl(it.optString("link", "")).isNotEmpty() }
        if (valid.isEmpty()) return null
        if (!pickBestRelease) return kodikItemsToTranslations(valid, targetSeason)

        val scored = valid.map { it to scoreKodikItem(it, targetShId, targetSeason, targetYear) }
        val (bestItem, bestScore) = scored.maxByOrNull { it.second } ?: return null

        val bestShId = kodikItemShikimoriId(bestItem)
        val bestTitleKey = normalizeTitleForMatch(
            bestItem.optString("title_orig", "").ifBlank { bestItem.optString("title", "") }
        )
        val bestSeason = kodikItemResolvedSeason(bestItem)
        val bestYear = kodikItemYear(bestItem)

        val group = scored.filter { (it, sc) ->
            if (bestShId.isNotEmpty()) {
                kodikItemShikimoriId(it) == bestShId
            } else {
                val itKey = normalizeTitleForMatch(
                    it.optString("title_orig", "").ifBlank { it.optString("title", "") }
                )
                sc == bestScore ||
                    (itKey == bestTitleKey &&
                        kodikItemResolvedSeason(it) == bestSeason &&
                        kodikItemYear(it) == bestYear)
            }
        }.map { it.first }

        return kodikItemsToTranslations(group, targetSeason)
    }

    fun fetchKodikCatalog(
        shikimoriId: Long,
        titleOrig: String? = null,
        titleRu: String? = null,
        year: Int? = null
    ): ApiResult<KodikCatalog> = fetchKodikCatalogWithTitles(shikimoriId.toString(), titleOrig, titleRu, year)

    private fun extractUrlOrigin(url: String): String {
        val trimmed = url.trim()
        val schemeIdx = trimmed.indexOf("://")
        if (schemeIdx > 0) {
            val afterScheme = schemeIdx + 3
            val end = trimmed.indexOfAny(charArrayOf('/', '?', '#'), startIndex = afterScheme)
            return if (end > 0) trimmed.substring(0, end) else trimmed
        }
        return "https://kodikplayer.com"
    }

    private fun fetchKodikEmbedHtml(embedUrl: String): Pair<String, String>? {
        val referers = listOf("https://kodik.ydns.eu/", "https://shikimori.io/")
        for (refHdr in referers) {
            try {
                val conn = (URL(embedUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = 6_000
                    readTimeout = 6_000
                    setRequestProperty("User-Agent", KODIK_BROWSER_USER_AGENT)
                    setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    setRequestProperty("Accept-Language", "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7")
                    setRequestProperty("Referer", refHdr)
                }
                val code = conn.responseCode
                val finalUrl = conn.url?.toString() ?: embedUrl
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
                conn.disconnect()
                val hasTrBox = extractSelectBlock(body, "translations-box") != null
                Log.i("LainyPlayer", "fetchKodikEmbedHtml HTTP $code finalUrl=$finalUrl len=${body.length} hasTrBox=$hasTrBox ref=$refHdr")
                if (code !in 200..299 || body.isBlank() || isKodikBlockedHtml(body)) {
                    continue
                }
                if (!hasTrBox) {
                    val inner = extractFirstIframeSrc(body)
                    if (!inner.isNullOrBlank()) {
                        Log.i("LainyPlayer", "fetchKodikEmbedHtml unwrapping iframe=$inner")
                        try {
                            val c2 = (URL(inner).openConnection() as HttpURLConnection).apply {
                                requestMethod = "GET"
                                instanceFollowRedirects = true
                                connectTimeout = 6_000
                                readTimeout = 6_000
                                setRequestProperty("User-Agent", KODIK_BROWSER_USER_AGENT)
                                setRequestProperty("Referer", finalUrl)
                            }
                            val code2 = c2.responseCode
                            val finalUrl2 = c2.url?.toString() ?: inner
                            val b2 = if (code2 in 200..299) c2.inputStream.bufferedReader().use { it.readText() } else ""
                            c2.disconnect()
                            if (extractSelectBlock(b2, "translations-box") != null) {
                                Log.i("LainyPlayer", "fetchKodikEmbedHtml iframe HTTP $code2 finalUrl=$finalUrl2 hasTrBox=true")
                                return b2 to finalUrl2
                            }
                        } catch (e2: Exception) {
                            Log.w("LainyPlayer", "fetchKodikEmbedHtml iframe err=${e2.message} inner=$inner")
                        }
                    }
                }
                return body to finalUrl
            } catch (e: Exception) {
                Log.w("LainyPlayer", "fetchKodikEmbedHtml error=${e.message} url=$embedUrl ref=$refHdr")
            }
        }
        return null
    }

    private fun fetchKodikSearchTranslations(
        cleanId: String,
        targetSeason: Int?,
        targetYear: Int?
    ): List<KodikTranslation>? {
        if (cleanId.isBlank()) return null
        for (base in KODIK_SEARCH_API_URLS) {
            try {
                val url = "$base?token=$KODIK_ADD_PLAYER_TOKEN&shikimori_id=$cleanId&with_episodes=true"
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = 6_000
                    readTimeout = 6_000
                    setRequestProperty("User-Agent", KODIK_BROWSER_USER_AGENT)
                    setRequestProperty("Accept", "application/json")
                }
                val code = conn.responseCode
                val body = if (code in 200..299) conn.inputStream.bufferedReader().use { it.readText() } else ""
                conn.disconnect()
                if (code !in 200..299 || body.isBlank()) continue
                val resultsArr = JSONObject(body).optJSONArray("results") ?: continue
                val list = ArrayList<JSONObject>(resultsArr.length())
                for (i in 0 until resultsArr.length()) {
                    resultsArr.optJSONObject(i)?.let { list.add(it) }
                }
                val trs = selectBestKodikTranslations(list, cleanId, targetSeason, targetYear, true)
                if (!trs.isNullOrEmpty()) return trs
            } catch (e: Exception) {
                Log.w("LainyPlayer", "fetchKodikSearchTranslations base=$base error=${e.message}")
            }
        }
        return null
    }

    /**
     * Resolves a direct Kodik player iframe URL (`https://kodikplayer.com/serial/...` or `/video/...`)
     * using the exact same scheme/headers as the PC client so `window.parent.postMessage` reaches our
     * player shell directly instead of getting swallowed by the double-iframe wrapper on `kodik.ydns.eu`.
     */
    private fun resolveDirectKodikEmbedUrl(numericId: Long): String? {
        if (numericId <= 0L) return null
        val apiUrl = "$KODIK_GET_PLAYER_API_URL?token=$KODIK_ADD_PLAYER_TOKEN&shikimoriID=$numericId&url=$KODIK_WIDGET_BASE_URL/&title=Kodik"
        return try {
            val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = SHIKIMORI_CONNECT_TIMEOUT_MS
                readTimeout = SHIKIMORI_READ_TIMEOUT_MS
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
            conn.disconnect()
            if (code !in 200..299 || body.isBlank()) {
                Log.w("LainyPlayer", "resolveDirectKodikEmbedUrl shiki=$numericId HTTP $code")
                return null
            }
            val json = JSONObject(body)
            if (!json.optBoolean("found", false)) {
                Log.w("LainyPlayer", "resolveDirectKodikEmbedUrl shiki=$numericId found=false")
                return null
            }
            val rawLink = json.optString("link", "").trim()
            if (rawLink.isEmpty()) return null
            val normalized = normalizeKodikUrl(rawLink).let { link ->
                if (link.startsWith("http://") || link.startsWith("https://")) link else "https://$link"
            }
            Log.i("LainyPlayer", "resolveDirectKodikEmbedUrl shiki=$numericId -> $normalized")
            normalized
        } catch (e: Exception) {
            Log.w("LainyPlayer", "resolveDirectKodikEmbedUrl shiki=$numericId error=${e.message}")
            null
        }
    }

    /**
     * Resolves the direct Kodik player URL via `v1.kod-api.com/get-player`, parses studio translations
     * (with `translationId` and direct embed URLs) just like the PC client, and falls back to
     * `"Kodik (Все озвучки)"` if HTML parsing is unavailable.
     */
    fun fetchKodikCatalogWithTitles(
        shikimoriIdRaw: String,
        titleOrig: String? = null,
        titleRu: String? = null,
        year: Int? = null
    ): ApiResult<KodikCatalog> {
        val cleanId = normalizeKodikShikimoriId(shikimoriIdRaw)
        val numericId = cleanId.toLongOrNull() ?: 0L
        if (numericId <= 0L) {
            return ApiResult.Err("Отсутствует Shikimori ID для запуска плеера Kodik")
        }
        val widgetUrl = kodikWidgetUrl(numericId)
        val directUrl = resolveDirectKodikEmbedUrl(numericId)
        var parsedSeason = extractSeasonFromUrl(directUrl) ?: 1
        var parsedMaxEps = 0
        var parsedEpisodeUrls: Map<Int, String> = emptyMap()
        val candidateUrls = if (!directUrl.isNullOrBlank()) listOf(directUrl, widgetUrl) else listOf(widgetUrl)
        for (candUrl in candidateUrls) {
            val pair = fetchKodikEmbedHtml(candUrl) ?: continue
            val (html, finalUrl) = pair
            if (!isKodikBlockedHtml(html)) {
                val hostOrigin = extractUrlOrigin(finalUrl)
                val parsed = parseKodikHtmlDetails(html, hostOrigin, finalUrl)
                parsedSeason = parsed.season
                parsedMaxEps = parsed.maxEpisodes
                parsedEpisodeUrls = parsed.episodeUrls
                if (parsed.translations.isNotEmpty()) {
                    Log.i(
                        "LainyPlayer",
                        "fetchKodikCatalog shiki=$numericId direct=${!directUrl.isNullOrBlank()} translations=${parsed.translations.size} maxEps=${parsed.maxEpisodes} season=${parsed.season} epUrls=${parsed.episodeUrls.size} embedUrl=$finalUrl"
                    )
                    return ApiResult.Ok(
                        KodikCatalog(
                            browserUrl = finalUrl,
                            translations = parsed.translations
                        )
                    )
                }
            }
        }
        val embedUrl = directUrl ?: widgetUrl
        val isMovie = embedUrl.contains("/video/", ignoreCase = true)
        val isDirectFallback = !directUrl.isNullOrBlank()
        Log.i(
            "LainyPlayer",
            "fetchKodikCatalog shiki=$numericId direct=$isDirectFallback translations=0 maxEps=$parsedMaxEps season=$parsedSeason epUrls=${parsedEpisodeUrls.size} embedUrl=$embedUrl"
        )
        return ApiResult.Ok(
            KodikCatalog(
                browserUrl = embedUrl,
                translations = listOf(
                    KodikTranslation(
                        title = "Kodik (Все озвучки)",
                        embedUrl = embedUrl,
                        translationId = null,
                        episodesCount = if (isMovie) 1 else parsedMaxEps,
                        isMovie = isMovie,
                        isFallbackFindPlayer = !isDirectFallback,
                        season = parsedSeason,
                        episodeUrls = if (isMovie) emptyMap() else parsedEpisodeUrls
                    )
                )
            )
        )
    }

    private fun parseAniLibriaV3Episodes(body: String): ApiResult<List<AnimeEpisode>> {
        return try {
            val root = JSONObject(body)
            val player = root.optJSONObject("player")
                ?: return ApiResult.Err("В ответе AniLibria v3 нет блока player")
            val rawHost = player.optString("host", "").trim().trimEnd('/').ifEmpty { "cache.libria.fun" }
            val hostPrefix = if (rawHost.startsWith("http://") || rawHost.startsWith("https://")) {
                rawHost
            } else {
                "https://$rawHost"
            }
            fun normHls(raw: String?): String? {
                val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                return when {
                    s.startsWith("http://") || s.startsWith("https://") -> s
                    s.startsWith("/") -> "$hostPrefix$s"
                    else -> "$hostPrefix/$s"
                }
            }
            fun parseSkipArr(skipsObj: JSONObject?, key: String): Pair<Double?, Double?> {
                val arr = skipsObj?.optJSONArray(key) ?: return null to null
                if (arr.length() < 2) return null to null
                val s = arr.optDouble(0, Double.NaN).takeIf { !it.isNaN() && !it.isInfinite() && it >= 0.0 }
                val e = arr.optDouble(1, Double.NaN).takeIf { !it.isNaN() && !it.isInfinite() && it > 0.0 }
                return if (s != null && e != null && e > s) s to e else null to null
            }

            val items = ArrayList<JSONObject>()
            val listObj = player.optJSONObject("list")
            if (listObj != null) {
                val keys = listObj.keys()
                while (keys.hasNext()) {
                    listObj.optJSONObject(keys.next())?.let { items.add(it) }
                }
            } else {
                val listArr = player.optJSONArray("list")
                if (listArr != null) {
                    for (i in 0 until listArr.length()) {
                        listArr.optJSONObject(i)?.let { items.add(it) }
                    }
                }
            }

            val playable = ArrayList<AnimeEpisode>(items.size)
            for (epObj in items) {
                val hls = epObj.optJSONObject("hls")
                val hls1080 = normHls(hls?.optStringOrNull("fhd"))
                val hls720 = normHls(hls?.optStringOrNull("hd"))
                val hls480 = normHls(hls?.optStringOrNull("sd"))
                if (hls1080 == null && hls720 == null && hls480 == null) continue
                val skipsObj = epObj.optJSONObject("skips")
                val (opStart, opStop) = parseSkipArr(skipsObj, "opening")
                val (edStart, edStop) = parseSkipArr(skipsObj, "ending")
                playable.add(
                    AnimeEpisode(
                        ordinal = epObj.optDoubleOrNull("episode") ?: epObj.optDoubleOrNull("ordinal"),
                        name = epObj.optStringOrNull("name"),
                        hls480 = hls480,
                        hls720 = hls720,
                        hls1080 = hls1080,
                        openingStart = opStart,
                        openingStop = opStop,
                        endingStart = edStart,
                        endingStop = edStop,
                        durationSec = epObj.optDoubleOrNull("duration")?.takeIf { it > 0.0 }
                    )
                )
            }
            playable.sortBy { it.ordinal ?: 0.0 }
            if (playable.isEmpty()) {
                ApiResult.Err("У релиза AniLibria v3 нет доступных HLS-потоков")
            } else {
                ApiResult.Ok(playable)
            }
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора AniLibria v3: ${e.message}")
        }
    }

    fun fetchAniLibertyEpisodes(
        title: String,
        englishTitle: String?,
        source: AnimeSource,
        id: Long
    ): ApiResult<List<AnimeEpisode>> {
        val alId = if (source == AnimeSource.AniLiberty && id > 0L) {
            id
        } else {
            findBestAniLibertyMatch(title, englishTitle)?.id?.takeIf { it > 0L }
                ?: return ApiResult.Err("Релиз не найден на AniLiberty")
        }

        val url = "$BASE_URL/api/v1/anime/releases/$alId"
        val primaryRes: ApiResult<List<AnimeEpisode>> = when (val r = getJsonText(url)) {
            is ApiResult.Err -> r
            is ApiResult.Ok -> try {
                val obj = JSONObject(r.value)
                val arr = obj.optJSONArray("episodes")
                if (arr == null) {
                    ApiResult.Err("У релиза AniLiberty нет доступных HLS-потоков")
                } else {
                    fun parseSkipInterval(epObj: JSONObject, key: String): Pair<Double?, Double?> {
                        fun fromObj(o: JSONObject?): Pair<Double?, Double?>? {
                            if (o == null) return null
                            val start = o.optDoubleOrNull("start") ?: o.optDoubleOrNull("from")
                            val stop = o.optDoubleOrNull("stop") ?: o.optDoubleOrNull("end") ?: o.optDoubleOrNull("to")
                            return if (start != null && stop != null && stop > start) start to stop else null
                        }
                        fun fromArr(a: JSONArray?): Pair<Double?, Double?>? {
                            if (a == null || a.length() < 2) return null
                            val s = a.optDouble(0, Double.NaN).takeIf { !it.isNaN() && !it.isInfinite() && it >= 0.0 }
                            val e = a.optDouble(1, Double.NaN).takeIf { !it.isNaN() && !it.isInfinite() && it > 0.0 }
                            return if (s != null && e != null && e > s) s to e else null
                        }
                        fromObj(epObj.optJSONObject(key))?.let { return it }
                        fromArr(epObj.optJSONArray(key))?.let { return it }
                        val skipsObj = epObj.optJSONObject("skips")
                        if (skipsObj != null) {
                            fromArr(skipsObj.optJSONArray(key))?.let { return it }
                            fromObj(skipsObj.optJSONObject(key))?.let { return it }
                        }
                        return null to null
                    }
                    val playable = ArrayList<AnimeEpisode>(arr.length())
                    for (i in 0 until arr.length()) {
                        val epObj = arr.optJSONObject(i) ?: continue
                        val hls480 = epObj.optStringOrNull("hls_480")
                        val hls720 = epObj.optStringOrNull("hls_720")
                        val hls1080 = epObj.optStringOrNull("hls_1080")
                        if (hls1080 != null || hls720 != null || hls480 != null) {
                            val (opStart, opStop) = parseSkipInterval(epObj, "opening")
                            val (edStart, edStop) = parseSkipInterval(epObj, "ending")
                            playable.add(
                                AnimeEpisode(
                                    ordinal = epObj.optDoubleOrNull("ordinal"),
                                    name = epObj.optStringOrNull("name"),
                                    hls480 = hls480,
                                    hls720 = hls720,
                                    hls1080 = hls1080,
                                    openingStart = opStart,
                                    openingStop = opStop,
                                    endingStart = edStart,
                                    endingStop = edStop,
                                    durationSec = epObj.optDoubleOrNull("duration")?.takeIf { it > 0.0 }
                                )
                            )
                        }
                    }
                    if (playable.isEmpty()) {
                        ApiResult.Err("У релиза AniLiberty нет доступных HLS-потоков")
                    } else {
                        ApiResult.Ok(playable)
                    }
                }
            } catch (e: Exception) {
                ApiResult.Err("Ошибка разбора серий AniLiberty: ${e.message}")
            }
        }
        if (primaryRes is ApiResult.Ok) return primaryRes

        val v3Url = "$ANILIBRIA_V3_BASE_URL/v3/title?id=$alId"
        val v3Res = getJsonText(v3Url)
        if (v3Res is ApiResult.Ok) {
            val parsed = parseAniLibriaV3Episodes(v3Res.value)
            if (parsed is ApiResult.Ok) return parsed
        }
        return primaryRes
    }

    fun parseDirectLookup(query: String): DirectLookup? {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return null

        if (trimmed.length in 1..9 && trimmed.all { it in '0'..'9' }) {
            val id = trimmed.toLongOrNull()
            if (id != null && id > 0L) return DirectLookup.ShikimoriId(id)
        }

        val lower = trimmed.lowercase()
        val shPos = lower.indexOf("shikimori.")
        if (shPos >= 0) {
            val afterHost = lower.substring(shPos + "shikimori.".length)
            val animesPos = afterHost.indexOf("/animes/")
            if (animesPos > 0) {
                val tld = afterHost.substring(0, animesPos)
                if (tld.all { it.isLetterOrDigit() }) {
                    val after = trimmed.substring(shPos + "shikimori.".length + animesPos + "/animes/".length)
                    val withoutPrefix = after.dropWhile { it !in '0'..'9' }
                    val digits = withoutPrefix.takeWhile { it in '0'..'9' }
                    val id = digits.toLongOrNull()
                    if (id != null && id > 0L) return DirectLookup.ShikimoriId(id)
                }
            }
        }

        val alHost = "aniliberty.top/anime/releases/release/"
        val alPos = lower.indexOf(alHost)
        if (alPos >= 0) {
            val after = trimmed.substring(alPos + alHost.length)
            val seg = after.split('?', '#', '/').firstOrNull()?.trim() ?: ""
            if (seg.isNotEmpty()) return DirectLookup.AniLibertyRelease(seg)
        }

        return null
    }

    fun fetchReleaseByDirectLookup(lookup: DirectLookup): ApiResult<AnimeRelease> {
        return when (lookup) {
            is DirectLookup.ShikimoriId -> {
                val (body, activeBase) = when (val r = getShikimoriJson("/api/animes/${lookup.id}")) {
                    is ApiResult.Ok -> r.value
                    is ApiResult.Err -> return r
                }
                try {
                    val obj = JSONObject(body)
                    val name = obj.optStringOrNull("name")
                    val russian = obj.optStringOrNull("russian")?.trim()?.takeIf { it.isNotEmpty() }
                    val main = russian ?: name ?: "Shikimori #${lookup.id}"
                    val rawDesc = obj.optStringOrNull("description")?.takeIf { it.isNotBlank() }
                        ?: obj.optStringOrNull("description_html")?.takeIf { it.isNotBlank() }
                    val desc = rawDesc?.let { cleanMarkup(it) }?.takeIf { it.isNotBlank() }
                    val imgObj = obj.optJSONObject("image")
                    val orig = imgObj?.optStringOrNull("original")?.takeUnless { ImageLoader.isMissingOr404Url(it) }
                    val preview = imgObj?.optStringOrNull("preview")?.takeUnless { ImageLoader.isMissingOr404Url(it) }
                    val x96 = imgObj?.optStringOrNull("x96")?.takeUnless { ImageLoader.isMissingOr404Url(it) }
                    val posterUrl = (orig ?: preview ?: x96)?.let { normalizeShikimoriUrlWithBase(it, activeBase) }
                    val thumbUrl = (preview ?: x96 ?: orig)?.let { normalizeShikimoriUrlWithBase(it, activeBase) }
                    val airedOn = obj.optStringOrNull("aired_on")
                    val year = airedOn?.takeIf { it.length >= 4 }?.substring(0, 4)?.toIntOrNull()
                    val episodes = obj.optIntOrNull("episodes")?.takeIf { it > 0 }
                        ?: obj.optIntOrNull("episodes_aired")?.takeIf { it > 0 }
                    val kind = obj.optStringOrNull("kind")?.let { mapShikimoriKind(it) }?.takeIf { it.isNotEmpty() }
                    val genresArr = obj.optJSONArray("genres")
                    val genres = ArrayList<String>()
                    if (genresArr != null) {
                        for (i in 0 until genresArr.length()) {
                            val g = genresArr.optJSONObject(i) ?: continue
                            val label = g.optStringOrNull("russian")?.takeIf { it.isNotBlank() }
                                ?: g.optStringOrNull("name")?.takeIf { it.isNotBlank() }
                            if (label != null) genres.add(label)
                        }
                    }
                    val (trailerUrl, trailerWatchUrl) = pickBestTrailer(obj.optJSONArray("videos"))
                    ApiResult.Ok(
                        AnimeRelease(
                            id = lookup.id,
                            source = AnimeSource.Shikimori,
                            mainTitle = main,
                            englishTitle = name,
                            releaseType = kind,
                            year = year,
                            episodesTotal = episodes,
                            description = desc,
                            posterUrl = posterUrl,
                            thumbUrl = thumbUrl,
                            shikimoriId = lookup.id,
                            genres = genres,
                            trailerUrl = trailerUrl,
                            trailerWatchUrl = trailerWatchUrl
                        )
                    )
                } catch (e: Exception) {
                    ApiResult.Err("Ошибка разбора Shikimori: ${e.message}")
                }
            }
            is DirectLookup.AniLibertyRelease -> {
                val encoded = URLEncoder.encode(lookup.key, "UTF-8").replace("+", "%20")
                val url = "$BASE_URL/api/v1/anime/releases/$encoded"
                val body = (getJsonText(url) as? ApiResult.Ok)?.value
                if (body != null) {
                    try {
                        val obj = JSONObject(body)
                        val relId = obj.optLong("id", 0L)
                        if (relId > 0L) {
                            val nameObj = obj.optJSONObject("name")
                            val typeObj = obj.optJSONObject("type")
                            val ageObj = obj.optJSONObject("age_rating")
                            val posterObj = obj.optJSONObject("poster")
                            val fullPath = posterObj?.optStringOrNull("preview")
                                ?: posterObj?.optStringOrNull("src")
                                ?: posterObj?.optStringOrNull("thumbnail")
                            val thumbPath = posterObj?.optStringOrNull("thumbnail")
                                ?: posterObj?.optStringOrNull("preview")
                                ?: posterObj?.optStringOrNull("src")
                            val genresArr = obj.optJSONArray("genres")
                            val genres = ArrayList<String>()
                            if (genresArr != null) {
                                for (i in 0 until genresArr.length()) {
                                    val gObj = genresArr.optJSONObject(i)
                                    val label = gObj?.optStringOrNull("name") ?: genresArr.optString(i, "")
                                    if (label.isNotBlank()) genres.add(label)
                                }
                            }
                            return ApiResult.Ok(
                                AnimeRelease(
                                    id = relId,
                                    source = AnimeSource.AniLiberty,
                                    mainTitle = nameObj?.optString("main", "") ?: "",
                                    englishTitle = nameObj?.optStringOrNull("english"),
                                    releaseType = typeObj?.optStringOrNull("description") ?: typeObj?.optStringOrNull("value"),
                                    year = obj.optIntOrNull("year"),
                                    episodesTotal = obj.optIntOrNull("episodes_total"),
                                    ageRating = ageObj?.optStringOrNull("label"),
                                    description = obj.optStringOrNull("description")?.let { cleanMarkup(it) },
                                    posterUrl = fullPath?.let { normalizeAniLibertyUrl(it) },
                                    thumbUrl = thumbPath?.let { normalizeAniLibertyUrl(it) },
                                    genres = genres
                                )
                            )
                        }
                    } catch (_: Exception) {
                    }
                }
                val best = findBestAniLibertyMatch(lookup.key.replace('-', ' '), null)
                if (best != null) ApiResult.Ok(best) else ApiResult.Err("Релиз по ссылке AniLiberty не найден")
            }
        }
    }

    private fun parseShikimoriReleaseObj(obj: JSONObject, activeBase: String): AnimeRelease {
        val id = obj.optLong("id", 0L)
        val name = obj.optString("name", "")
        val russian = obj.optStringOrNull("russian")?.trim()?.takeIf { it.isNotEmpty() }
        val main = russian ?: name
        val airedOn = obj.optStringOrNull("aired_on")
        val year = airedOn?.takeIf { it.length >= 4 }?.substring(0, 4)?.toIntOrNull()
        val kind = obj.optStringOrNull("kind")?.let { mapShikimoriKind(it) }?.takeIf { it.isNotEmpty() }
        val episodes = obj.optIntOrNull("episodes")?.takeIf { it > 0 }
            ?: obj.optIntOrNull("episodes_aired")?.takeIf { it > 0 }
        val imgObj = obj.optJSONObject("image")
        val orig = imgObj?.optStringOrNull("original")?.takeUnless { ImageLoader.isMissingOr404Url(it) }
        val preview = imgObj?.optStringOrNull("preview")?.takeUnless { ImageLoader.isMissingOr404Url(it) }
        val x96 = imgObj?.optStringOrNull("x96")?.takeUnless { ImageLoader.isMissingOr404Url(it) }
        val fullPath = orig ?: preview ?: x96
        val thumbPath = preview ?: x96 ?: orig
        return AnimeRelease(
            id = id,
            source = AnimeSource.Shikimori,
            mainTitle = main,
            englishTitle = name.takeIf { it.isNotEmpty() },
            releaseType = kind,
            year = year,
            episodesTotal = episodes,
            posterUrl = fullPath?.let { normalizeShikimoriUrlWithBase(it, activeBase.ifBlank { SHIKIMORI_BASE_URL }) },
            thumbUrl = thumbPath?.let { normalizeShikimoriUrlWithBase(it, activeBase.ifBlank { SHIKIMORI_BASE_URL }) },
            shikimoriId = id.takeIf { it > 0L }
        )
    }

    private fun cleanShikimoriNickname(input: String): String {
        val trimmed = input.trim().trimEnd('/')
        val idx = trimmed.lowercase().indexOf("shikimori.")
        if (idx >= 0) {
            val slash = trimmed.indexOf('/', idx)
            if (slash >= 0) {
                val seg = trimmed.substring(slash + 1).split('/', '?', '#').firstOrNull()?.trim() ?: ""
                if (seg.isNotEmpty()) return seg
            }
        }
        return trimmed.trimStart('@')
    }

    private fun mapShikimoriRateStatus(status: String): String = when (status.trim().lowercase()) {
        "watching", "rewatching" -> STATUS_WATCHING
        "planned" -> STATUS_PLANNED
        "completed" -> STATUS_WATCHED
        "on_hold", "dropped" -> STATUS_DROPPED
        else -> STATUS_WATCHED
    }

    fun fetchShikimoriUserList(nickname: String): ApiResult<List<WatchedEntry>> {
        val nick = cleanShikimoriNickname(nickname)
        if (nick.isEmpty()) return ApiResult.Err("Введите никнейм пользователя Shikimori")
        val encoded = URLEncoder.encode(nick, "UTF-8").replace("+", "%20")
        val (body, activeBase) = when (val r = getShikimoriJson("/api/users/$encoded/anime_rates?limit=5000")) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> {
                val msg = when {
                    r.message == SHIKIMORI_TIMEOUT_MSG || r.message == SHIKIMORI_RATE_LIMIT_MSG -> r.message
                    r.message.contains("404") -> "Пользователь с таким ником не найден на Shikimori"
                    r.message.contains("403") || r.message.contains("422") -> "Список пользователя скрыт настройками приватности"
                    else -> "Ошибка загрузки списка Shikimori: ${r.message}"
                }
                return ApiResult.Err(msg)
            }
        }
        return try {
            val arr = JSONArray(body)
            val list = ArrayList<WatchedEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val animeObj = item.optJSONObject("anime") ?: continue
                val rel = parseShikimoriReleaseObj(animeObj, activeBase)
                if (rel.id <= 0L) continue
                val st = mapShikimoriRateStatus(item.optString("status", "completed"))
                val score = item.optInt("score", 0).let { if (it in 1..10) it else 0 }
                val ep = item.optInt("episodes", 0).coerceAtLeast(0)
                val note = item.optStringOrNull("text")?.let { cleanMarkup(it) }?.takeIf { it.isNotBlank() } ?: ""
                list.add(
                    rel.toWatchedEntry(st).copy(
                        currentEpisode = ep,
                        rating = score,
                        note = note
                    )
                )
            }
            ApiResult.Ok(list)
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора списка Shikimori: ${e.message}")
        }
    }

    fun fetchShikimoriRelated(shikimoriId: Long): ApiResult<List<RelatedAnime>> {
        val (body, activeBase) = when (val r = getShikimoriJson("/api/animes/$shikimoriId/related")) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        return try {
            val arr = JSONArray(body)
            val list = ArrayList<RelatedAnime>()
            val seenIds = HashSet<Long>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val animeObj = item.optJSONObject("anime") ?: continue
                val rel = parseShikimoriReleaseObj(animeObj, activeBase)
                if (rel.id <= 0L || rel.id == shikimoriId || !seenIds.add(rel.id)) continue
                val relRaw = item.optString("relation", "").trim().lowercase()
                val order = when (relRaw) {
                    "prequel" -> 0
                    "parent story", "parent_story" -> 1
                    "sequel" -> 2
                    "full story", "full_story", "summary" -> 3
                    "side story", "side_story", "spin-off" -> 4
                    "alternative setting", "alternative version" -> 5
                    else -> 6
                }
                var label = item.optStringOrNull("relation_russian")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: when (relRaw) {
                        "prequel" -> "Приквел"
                        "sequel" -> "Сиквел"
                        "side story", "side_story" -> "Ответвление"
                        "spin-off" -> "Спин-офф"
                        "parent story", "parent_story" -> "Основа"
                        "full story", "full_story" -> "Полная история"
                        "summary" -> "Рекап"
                        "alternative setting" -> "Альт. сеттинг"
                        "alternative version" -> "Альт. версия"
                        "character" -> "Персонажи"
                        else -> "Связано"
                    }
                if (order >= 6 && rel.releaseType in listOf("Фильм", "OVA", "ONA", "Спешл")) {
                    label = rel.releaseType!!
                }
                list.add(RelatedAnime(label, order, rel))
            }
            list.sortWith(compareBy<RelatedAnime>({ it.relationOrder }, { it.release.year ?: 9999 }, { it.release.id }))
            ApiResult.Ok(list)
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора хронологии: ${e.message}")
        }
    }

    private fun parseIso8601ToMillis(raw: String): Long? {
        val formats = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'"
        )
        for (fmt in formats) {
            try {
                val sdf = java.text.SimpleDateFormat(fmt, java.util.Locale.US).apply {
                    if (fmt.endsWith("'Z'")) timeZone = java.util.TimeZone.getTimeZone("UTC")
                }
                val d = sdf.parse(raw.trim())
                if (d != null) return d.time
            } catch (_: Exception) {
            }
        }
        return null
    }

    fun fetchShikimoriEnglishTitlesBatch(ids: List<Long>): Map<Long, String> {
        val out = LinkedHashMap<Long, String>()
        val clean = ids.filter { it > 0L }.distinct()
        for (chunk in clean.chunked(40)) {
            if (chunk.isEmpty()) continue
            val idsParam = chunk.joinToString(",")
            val (body, _) = (getShikimoriJson("/api/animes?ids=$idsParam&limit=50") as? ApiResult.Ok)?.value
                ?: continue
            try {
                val arr = JSONArray(body)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optLong("id", 0L)
                    if (id <= 0L) continue
                    val enArr = obj.optJSONArray("english")
                    var picked: String? = null
                    if (enArr != null) {
                        for (j in 0 until enArr.length()) {
                            val s = enArr.optString(j, "").trim()
                            if (s.isNotEmpty() && s != "null") {
                                picked = s
                                break
                            }
                        }
                    }
                    if (picked.isNullOrBlank()) {
                        picked = obj.optStringOrNull("name")?.trim()?.takeIf { it.isNotEmpty() }
                    }
                    if (!picked.isNullOrBlank()) {
                        out[id] = picked
                    }
                }
            } catch (_: Exception) {
            }
            try {
                Thread.sleep(250L)
            } catch (_: InterruptedException) {
                break
            }
        }
        return out
    }

    fun fetchShikimoriCalendar(): ApiResult<List<CalendarAnimeItem>> {
        val (body, activeBase) = when (val r = getShikimoriJson("/api/calendar")) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        return try {
            val arr = JSONArray(body)
            val list = ArrayList<CalendarAnimeItem>(arr.length())
            val hhmmFmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
            val ddmmFmt = java.text.SimpleDateFormat("dd.MM", java.util.Locale.getDefault())
            val cal = java.util.Calendar.getInstance()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val animeObj = item.optJSONObject("anime") ?: continue
                val rel = parseShikimoriReleaseObj(animeObj, activeBase)
                if (rel.id <= 0L) continue
                val nextEp = item.optInt("next_episode", 1).coerceAtLeast(1)
                val nextAt = item.optString("next_episode_at", "")
                val millis = parseIso8601ToMillis(nextAt) ?: 0L
                val (wd, hhmm, ddmm) = if (millis > 0L) {
                    val d = java.util.Date(millis)
                    cal.time = d
                    val dayIdx = when (cal.get(java.util.Calendar.DAY_OF_WEEK)) {
                        java.util.Calendar.MONDAY -> 0
                        java.util.Calendar.TUESDAY -> 1
                        java.util.Calendar.WEDNESDAY -> 2
                        java.util.Calendar.THURSDAY -> 3
                        java.util.Calendar.FRIDAY -> 4
                        java.util.Calendar.SATURDAY -> 5
                        else -> 6
                    }
                    Triple(dayIdx, hhmmFmt.format(d), ddmmFmt.format(d))
                } else {
                    Triple(0, "--:--", "")
                }
                list.add(CalendarAnimeItem(nextEp, nextAt, wd, hhmm, ddmm, millis / 1000L, rel))
            }
            list.sortWith(compareBy<CalendarAnimeItem>({ it.weekday }, { it.sortUnix }))
            ApiResult.Ok(list)
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора календаря: ${e.message}")
        }
    }

    fun todayWeekdayIndex(): Int {
        val cal = java.util.Calendar.getInstance()
        return when (cal.get(java.util.Calendar.DAY_OF_WEEK)) {
            java.util.Calendar.MONDAY -> 0
            java.util.Calendar.TUESDAY -> 1
            java.util.Calendar.WEDNESDAY -> 2
            java.util.Calendar.THURSDAY -> 3
            java.util.Calendar.FRIDAY -> 4
            java.util.Calendar.SATURDAY -> 5
            else -> 6
        }
    }

    fun fetchReleasedEpisodesCount(entry: WatchedEntry): Pair<Int, Int?>? {
        if (entry.source == AnimeSource.AniLiberty && entry.id > 0L) {
            val url = "$BASE_URL/api/v1/anime/releases/${entry.id}"
            val body = (getJsonText(url) as? ApiResult.Ok)?.value
            if (body != null) {
                try {
                    val obj = JSONObject(body)
                    val count = obj.optJSONArray("episodes")?.length() ?: 0
                    val total = obj.optIntOrNull("episodes_total")?.takeIf { it > 0 }
                    if (count > 0 || total != null) return count to total
                } catch (_: Exception) {
                }
            }
        }

        val shId = entry.shikimoriId?.takeIf { it > 0L }
            ?: (if (entry.source == AnimeSource.Shikimori && entry.id > 0L) entry.id else null)
            ?: findShikimoriIdByQuery(entry.title, entry.year)
            ?: entry.englishTitle?.let { findShikimoriIdByQuery(it, entry.year) }
            ?: return null

        val (body, _) = (getShikimoriJson("/api/animes/$shId") as? ApiResult.Ok)?.value ?: return null
        return try {
            val obj = JSONObject(body)
            val total = obj.optIntOrNull("episodes")?.takeIf { it > 0 }
            val status = obj.optStringOrNull("status")
            val aired = obj.optIntOrNull("episodes_aired")?.takeIf { it > 0 }
                ?: (if (status == "released") total else null)
                ?: 0
            if (aired > 0 || total != null) aired to total else null
        } catch (_: Exception) {
            null
        }
    }

    private fun parseSemverTriple(ver: String): Triple<Int, Int, Int> {
        val clean = ver.trim().trimStart('v', 'V').substringBefore('-').substringBefore('+')
        val parts = clean.split('.')
        val maj = parts.getOrNull(0)?.toIntOrNull() ?: 0
        val min = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val pat = parts.getOrNull(2)?.toIntOrNull() ?: 0
        return Triple(maj, min, pat)
    }

    fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
        val r = parseSemverTriple(remoteTag)
        val c = parseSemverTriple(currentVersion)
        if (r.first != c.first) return r.first > c.first
        if (r.second != c.second) return r.second > c.second
        return r.third > c.third
    }

    fun checkGithubUpdateResult(owner: String, repo: String, currentVersion: String, assetExt: String): ApiResult<ReleaseUpdate?> {
        val url = "https://api.github.com/repos/$owner/$repo/releases/latest"
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 8000
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/vnd.github+json")
            }
            val code = conn.responseCode
            if (code >= 400) return ApiResult.Err("GitHub HTTP $code")
            val text = conn.inputStream.use { s ->
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).readText()
            }
            val obj = JSONObject(text)
            val tagName = obj.optString("tag_name", "").trim()
            if (tagName.isEmpty() || !isNewerVersion(tagName, currentVersion)) return ApiResult.Ok(null)

            val extLower = assetExt.lowercase()
            var assetUrl: String? = null
            val assets = obj.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name", "").lowercase()
                    val dl = a.optString("browser_download_url", "")
                    if (name.endsWith(extLower) && dl.isNotBlank()) {
                        assetUrl = dl
                        break
                    }
                }
            }
            val htmlUrl = obj.optString("html_url", "").ifBlank {
                "https://github.com/$owner/$repo/releases/latest"
            }
            val body = obj.optString("body", "")
            ApiResult.Ok(ReleaseUpdate(tagName, assetUrl ?: htmlUrl, body, htmlUrl))
        } catch (e: Exception) {
            ApiResult.Err(e.message ?: "Ошибка проверки обновлений")
        } finally {
            conn?.disconnect()
        }
    }

    fun checkGithubUpdate(owner: String, repo: String, currentVersion: String, assetExt: String): ReleaseUpdate? =
        when (val r = checkGithubUpdateResult(owner, repo, currentVersion, assetExt)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> null
        }

    // ===================== v2.0.0: Shikimori OAuth2 & user_rates sync =====================

    fun buildShikimoriOAuthAuthorizeUrl(
        clientId: String,
        @Suppress("UNUSED_PARAMETER") redirectUri: String = SHIKIMORI_OAUTH_REDIRECT_URI
    ): String {
        val cid = URLEncoder.encode(clientId.trim(), "UTF-8").replace("+", "%20")
        val ruri = URLEncoder.encode(SHIKIMORI_OAUTH_REDIRECT_URI, "UTF-8")
        return "$SHIKIMORI_BASE_URL/oauth/authorize?client_id=$cid&redirect_uri=$ruri&response_type=code&scope=user_rates"
    }

    private fun mapStatusToShikimori(status: String): String = when (normalizeStatus(status)) {
        STATUS_WATCHING -> "watching"
        STATUS_PLANNED -> "planned"
        STATUS_DROPPED -> "dropped"
        else -> "completed"
    }

    private fun executeShikimoriOAuthHttp(
        urlStr: String,
        method: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null
    ): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 12000
                readTimeout = 12000
                setRequestProperty("User-Agent", SHIKIMORI_USER_AGENT)
                setRequestProperty("Accept", "application/json")
                for ((k, v) in headers) setRequestProperty(k, v)
                if (body != null) {
                    doOutput = true
                    outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
            }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream ?: conn.inputStream else conn.inputStream
            val text = stream?.use { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText() } ?: ""
            code to text
        } finally {
            conn?.disconnect()
        }
    }

    private fun parseShikimoriTokenResponse(
        body: String,
        clientId: String,
        clientSecret: String,
        @Suppress("UNUSED_PARAMETER") redirectUri: String,
        prevUserId: Long,
        prevNickname: String
    ): ShikimoriOAuthTokens {
        val obj = JSONObject(body)
        val accessToken = obj.optString("access_token", "").trim()
        val refreshToken = obj.optString("refresh_token", "").trim()
        if (accessToken.isEmpty() || refreshToken.isEmpty()) {
            throw IllegalStateException("Shikimori не вернул access_token / refresh_token")
        }
        val expiresIn = obj.optLong("expires_in", 86400L)
        return ShikimoriOAuthTokens(
            clientId = clientId.trim(),
            clientSecret = clientSecret.trim(),
            redirectUri = SHIKIMORI_OAUTH_REDIRECT_URI,
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtUnix = nowUnix() + expiresIn,
            userId = prevUserId,
            nickname = prevNickname
        )
    }

    fun fetchShikimoriWhoami(accessToken: String): Pair<Long, String> {
        val (code, body) = executeShikimoriOAuthHttp(
            urlStr = "$SHIKIMORI_BASE_URL/api/users/whoami",
            method = "GET",
            headers = mapOf("Authorization" to "Bearer ${accessToken.trim()}")
        )
        if (code >= 400) throw IllegalStateException("Shikimori whoami HTTP $code")
        val obj = JSONObject(body)
        val uid = obj.optLong("id", 0L)
        if (uid <= 0L) throw IllegalStateException("Не удалось определить user_id Shikimori")
        val nick = obj.optString("nickname", "Shikimori").trim().ifEmpty { "Shikimori" }
        return uid to nick
    }

    fun exchangeShikimoriOAuthCode(
        clientId: String,
        clientSecret: String,
        @Suppress("UNUSED_PARAMETER") redirectUri: String,
        code: String
    ): ShikimoriOAuthTokens {
        val cid = clientId.trim()
        val csec = clientSecret.trim()
        val cleanCode = code.trim()
        val ruri = SHIKIMORI_OAUTH_REDIRECT_URI
        if (cid.isEmpty() || csec.isEmpty()) {
            throw IllegalArgumentException("Укажите Client ID и Client Secret приложения Shikimori.")
        }
        if (cleanCode.isEmpty()) {
            throw IllegalArgumentException("Введите код авторизации Shikimori.")
        }
        val form = listOf(
            "grant_type=authorization_code",
            "client_id=${URLEncoder.encode(cid, "UTF-8")}",
            "client_secret=${URLEncoder.encode(csec, "UTF-8")}",
            "code=${URLEncoder.encode(cleanCode, "UTF-8")}",
            "redirect_uri=${URLEncoder.encode(ruri, "UTF-8")}"
        ).joinToString("&")
        val (status, body) = executeShikimoriOAuthHttp(
            urlStr = "$SHIKIMORI_BASE_URL/oauth/token",
            method = "POST",
            headers = mapOf("Content-Type" to "application/x-www-form-urlencoded"),
            body = form
        )
        if (status >= 400) {
            throw IllegalStateException("Ошибка OAuth Shikimori (HTTP $status): ${body.take(160)}")
        }
        val parsed = parseShikimoriTokenResponse(body, cid, csec, ruri, 0L, "")
        val (uid, nick) = fetchShikimoriWhoami(parsed.accessToken)
        return parsed.copy(userId = uid, nickname = nick)
    }

    fun refreshShikimoriOAuthToken(tokens: ShikimoriOAuthTokens): ShikimoriOAuthTokens {
        val cid = tokens.clientId.trim()
        val csec = tokens.clientSecret.trim()
        val rtok = tokens.refreshToken.trim()
        if (cid.isEmpty() || csec.isEmpty() || rtok.isEmpty()) {
            throw IllegalStateException("Недостаточно данных для обновления токена Shikimori.")
        }
        val form = listOf(
            "grant_type=refresh_token",
            "client_id=${URLEncoder.encode(cid, "UTF-8")}",
            "client_secret=${URLEncoder.encode(csec, "UTF-8")}",
            "refresh_token=${URLEncoder.encode(rtok, "UTF-8")}"
        ).joinToString("&")
        val (status, body) = executeShikimoriOAuthHttp(
            urlStr = "$SHIKIMORI_BASE_URL/oauth/token",
            method = "POST",
            headers = mapOf("Content-Type" to "application/x-www-form-urlencoded"),
            body = form
        )
        if (status >= 400) {
            throw IllegalStateException("Ошибка обновления токена Shikimori (HTTP $status)")
        }
        var refreshed = parseShikimoriTokenResponse(
            body,
            cid,
            csec,
            SHIKIMORI_OAUTH_REDIRECT_URI,
            tokens.userId,
            tokens.nickname
        )
        if (refreshed.userId <= 0L) {
            try {
                val (uid, nick) = fetchShikimoriWhoami(refreshed.accessToken)
                refreshed = refreshed.copy(userId = uid, nickname = nick)
            } catch (_: Exception) {
            }
        }
        return refreshed
    }

    fun syncShikimoriUserRate(
        tokens: ShikimoriOAuthTokens,
        shikimoriAnimeId: Long,
        status: String,
        episodes: Int,
        score: Int = 0
    ): ShikimoriOAuthTokens {
        if (!tokens.isConnected() || shikimoriAnimeId <= 0L) return tokens
        var active = if (nowUnix() + 120L >= tokens.expiresAtUnix) {
            refreshShikimoriOAuthToken(tokens)
        } else {
            tokens
        }
        val rateObj = JSONObject().apply {
            put("user_id", active.userId)
            put("target_id", shikimoriAnimeId)
            put("target_type", "Anime")
            put("status", mapStatusToShikimori(status))
            put("episodes", episodes.coerceAtLeast(0))
            if (score in 1..10) put("score", score)
        }
        val payload = JSONObject().put("user_rate", rateObj).toString()
        val url = "$SHIKIMORI_BASE_URL/api/v2/user_rates"

        fun sendOnce(token: String): Pair<Int, String> = executeShikimoriOAuthHttp(
            urlStr = url,
            method = "POST",
            headers = mapOf(
                "Content-Type" to "application/json",
                "Authorization" to "Bearer ${token.trim()}"
            ),
            body = payload
        )

        var (code, respBody) = sendOnce(active.accessToken)
        if (code == 401) {
            active = refreshShikimoriOAuthToken(active)
            val retry = sendOnce(active.accessToken)
            code = retry.first
            respBody = retry.second
        }
        if (code >= 400) {
            throw IllegalStateException("Shikimori user_rates HTTP $code: ${respBody.take(160)}")
        }
        return active
    }
}
