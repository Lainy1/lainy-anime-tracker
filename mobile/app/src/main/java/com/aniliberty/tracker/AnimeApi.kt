package com.aniliberty.tracker

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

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
    val downloadUrl: String
)

data class SearchReleasesResult(
    val items: List<AnimeRelease>,
    val warning: String? = null
)

object AnimeApi {
    private val USER_AGENT: String = "LainyAnimeTracker/${BuildConfig.VERSION_NAME}"
    const val SHIKIMORI_USER_AGENT: String = "LainyAnimeTracker"
    const val SHIKIMORI_OAUTH_REDIRECT_URI: String = "urn:ietf:wg:oauth:2.0:oob"
    private const val SHIKIMORI_TIMEOUT_MS = 12_000
    private const val SEARCH_PROXY_URL = "https://functions.yandexcloud.net/d4evspshn7e16uffl7tp"
    private const val ANILIBRIA_V3_BASE_URL = "https://api.anilibria.tv"
    private const val ANILIBRIA_MEDIA_BASE_URL = "https://anilibria.tv"
    private const val KODIK_BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    const val KODIK_PRIMARY_HOST = "kodikplayer.com"
    val KODIK_MIRRORS = listOf("kodikplayer.com", "kodik.biz", "kodik.cc")
    private const val KODIK_API_SEARCH_URL = "https://kodik-api.com/search"
    private const val KODIK_API_SEARCH_URL_FALLBACK = "https://kodikapi.com/search"
    private const val SHIKIMORI_API_USER_AGENT = "LainyAnimeTracker"
    private val KODIK_API_TOKENS = listOf(
        "447d179e875efe44217f20d1ee2146be",
        "b7cc4293ed475c4ad1fd599d114f4435"
    )
    const val SHIKIMORI_TIMEOUT_MSG =
        "Не удалось подключиться к Shikimori (таймаут сети / ошибка DNS на shikimori.io и резервном прокси). Проверьте интернет или включите VPN/обход блокировок"
    const val SHIKIMORI_RATE_LIMIT_MSG =
        "Shikimori вернул HTTP 429 Too Many Requests (превышен лимит запросов). Подождите пару секунд и повторите поиск"
    private val searchPool = Executors.newFixedThreadPool(4)

    private fun isConnectionOrTimeoutError(err: String): Boolean {
        val lower = err.lowercase()
        return lower.contains("10060") ||
            lower.contains("timed out") ||
            lower.contains("timeout") ||
            lower.contains("tls") ||
            lower.contains("ssl") ||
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
        timeoutMs: Int = SHIKIMORI_TIMEOUT_MS,
        userAgent: String = USER_AGENT
    ): ApiResult<String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                requestMethod = "GET"
                connectTimeout = timeoutMs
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

    private fun shouldFallbackToShikimoriProxy(err: String): Boolean =
        err.contains("HTTP 403") ||
            err.contains("HTTP 429") ||
            err.contains("HTTP 5") ||
            isConnectionOrTimeoutError(err)

    /**
     * Единая функция HTTP-запросов к API Shikimori (поиск, детали, импорт, связи, календарь):
     * - Домен: https://shikimori.io
     * - User-Agent: LainyAnimeTracker/1.9.0, Accept: application/json (без Origin и Referer)
     * - Таймаут подключения и чтения: 12 секунд
     * - Автоматический фолбэк на резервный прокси Яндекс Облака при 403, 429, 5xx или таймауте/сетевой ошибке
     */
    fun getShikimoriJson(pathAndQuery: String): ApiResult<Pair<String, String>> {
        val normalizedPath = if (pathAndQuery.startsWith("/")) pathAndQuery else "/$pathAndQuery"
        val primaryUrl = "$SHIKIMORI_BASE_URL$normalizedPath"
        val primaryRes = getJsonText(
            primaryUrl,
            require200 = true,
            timeoutMs = SHIKIMORI_TIMEOUT_MS,
            userAgent = SHIKIMORI_USER_AGENT
        )
        if (primaryRes is ApiResult.Ok) {
            return ApiResult.Ok(primaryRes.value to SHIKIMORI_BASE_URL)
        }
        val firstErr = (primaryRes as ApiResult.Err).message
        if (!shouldFallbackToShikimoriProxy(firstErr)) {
            return primaryRes
        }
        val proxyUrl = buildShikimoriProxyUrl(normalizedPath)
        val proxyRes = getJsonText(
            proxyUrl,
            require200 = true,
            timeoutMs = SHIKIMORI_TIMEOUT_MS,
            userAgent = SHIKIMORI_USER_AGENT
        )
        if (proxyRes is ApiResult.Ok) {
            return ApiResult.Ok(proxyRes.value to SHIKIMORI_BASE_URL)
        }
        val secondErr = (proxyRes as ApiResult.Err).message
        return when {
            secondErr.contains("HTTP 429") ||
                (firstErr.contains("HTTP 429") && !secondErr.startsWith("HTTP ")) ->
                ApiResult.Err(SHIKIMORI_RATE_LIMIT_MSG)
            isConnectionOrTimeoutError(firstErr) &&
                (isConnectionOrTimeoutError(secondErr) || !secondErr.startsWith("HTTP ")) ->
                ApiResult.Err(SHIKIMORI_TIMEOUT_MSG)
            secondErr.startsWith("HTTP ") ->
                ApiResult.Err("Ошибка Shikimori: $secondErr")
            firstErr.startsWith("HTTP ") ->
                ApiResult.Err("Ошибка Shikimori: $firstErr")
            else ->
                ApiResult.Err(SHIKIMORI_TIMEOUT_MSG)
        }
    }

    private fun normalizeAniLibriaMediaUrl(path: String): String {
        val trimmed = path.trim()
        return when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.startsWith("/") -> "$ANILIBRIA_MEDIA_BASE_URL$trimmed"
            else -> "$ANILIBRIA_MEDIA_BASE_URL/$trimmed"
        }
    }

    private fun parseAniLibertyOrV3Json(body: String): ApiResult<List<AnimeRelease>> {
        val trimmed = body.trim()
        return try {
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                val limit = minOf(arr.length(), 15)
                val list = ArrayList<AnimeRelease>(limit)
                for (i in 0 until limit) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val nameObj = obj.optJSONObject("name")
                    val typeObj = obj.optJSONObject("type")
                    val ageObj = obj.optJSONObject("age_rating")
                    val posterObj = obj.optJSONObject("poster")

                    val posterPreview = posterObj?.optStringOrNull("preview")
                    val posterSrc = posterObj?.optStringOrNull("src")
                    val posterThumb = posterObj?.optStringOrNull("thumbnail")

                    val fullPath = posterPreview ?: posterSrc ?: posterThumb
                    val thumbPath = posterThumb ?: posterPreview ?: posterSrc

                    list.add(
                        AnimeRelease(
                            id = obj.optLong("id", 0L),
                            source = AnimeSource.AniLiberty,
                            mainTitle = nameObj?.optString("main", "") ?: "",
                            englishTitle = nameObj?.optStringOrNull("english"),
                            releaseType = typeObj?.optStringOrNull("description") ?: typeObj?.optStringOrNull("value"),
                            year = obj.optIntOrNull("year"),
                            episodesTotal = obj.optIntOrNull("episodes_total"),
                            ageRating = ageObj?.optStringOrNull("label"),
                            description = obj.optStringOrNull("description"),
                            posterUrl = fullPath?.let { normalizeAniLibertyUrl(it) },
                            thumbUrl = thumbPath?.let { normalizeAniLibertyUrl(it) }
                        )
                    )
                }
                return ApiResult.Ok(list)
            }

            val root = JSONObject(trimmed)
            val arr = root.optJSONArray("list")
                ?: return ApiResult.Err("Неожиданный формат ответа AniLibria v3")
            val limit = minOf(arr.length(), 15)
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
                val year = obj.optJSONObject("season")?.optIntOrNull("year")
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
                        thumbUrl = thumbPath?.let { normalizeAniLibriaMediaUrl(it) }
                    )
                )
            }
            ApiResult.Ok(list)
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора JSON AniLiberty: ${e.message}")
        }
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
                        shikimoriId = obj.optLong("id", 0L).takeIf { it > 0L }
                    )
                )
            }
            ApiResult.Ok(list)
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора ответа Shikimori: ${e.message}")
        }
    }

    private fun searchShikimori(encodedQuery: String): ApiResult<List<AnimeRelease>> {
        val res = getShikimoriJson("/api/animes?search=$encodedQuery&limit=20")
        return when (res) {
            is ApiResult.Ok -> {
                val (body, activeBase) = res.value
                parseShikimoriSearchJson(body, activeBase)
            }
            is ApiResult.Err -> res
        }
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

    fun searchReleases(query: String): ApiResult<SearchReleasesResult> {
        val trimmed = query.trim()
        val encoded = URLEncoder.encode(trimmed, "UTF-8").replace("+", "%20")

        var alRes: ApiResult<List<AnimeRelease>> = ApiResult.Err("Не выполнено")
        var shRes: ApiResult<List<AnimeRelease>> = ApiResult.Err("Не выполнено")
        val latch = CountDownLatch(2)

        searchPool.execute {
            alRes = searchAniLiberty(encoded)
            latch.countDown()
        }
        searchPool.execute {
            shRes = searchShikimori(encoded)
            latch.countDown()
        }
        latch.await()

        return when {
            alRes is ApiResult.Ok && shRes is ApiResult.Ok ->
                ApiResult.Ok(
                    SearchReleasesResult(
                        items = mergeAndRankResults(trimmed, (alRes as ApiResult.Ok).value, (shRes as ApiResult.Ok).value),
                        warning = null
                    )
                )
            alRes is ApiResult.Ok && shRes is ApiResult.Err -> {
                val alItems = (alRes as ApiResult.Ok).value
                val shErr = (shRes as ApiResult.Err).message
                if (alItems.isEmpty()) {
                    ApiResult.Err(shErr)
                } else {
                    ApiResult.Ok(
                        SearchReleasesResult(
                            items = mergeAndRankResults(trimmed, alItems, emptyList()),
                            warning = "Shikimori: $shErr (показаны результаты AniLiberty)"
                        )
                    )
                }
            }
            alRes is ApiResult.Err && shRes is ApiResult.Ok -> {
                val shItems = (shRes as ApiResult.Ok).value
                val alErr = (alRes as ApiResult.Err).message
                if (shItems.isEmpty()) {
                    ApiResult.Err("AniLiberty: $alErr")
                } else {
                    ApiResult.Ok(
                        SearchReleasesResult(
                            items = mergeAndRankResults(trimmed, emptyList(), shItems),
                            warning = null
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

    fun fetchShikimoriDescription(id: Long): String? {
        val (body, _) = (getShikimoriJson("/api/animes/$id") as? ApiResult.Ok)?.value ?: return null
        return try {
            val obj = JSONObject(body)
            val raw = obj.optStringOrNull("description")?.takeIf { it.isNotBlank() }
                ?: obj.optStringOrNull("description_html")?.takeIf { it.isNotBlank() }
                ?: return null
            cleanMarkup(raw).takeIf { it.isNotBlank() }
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
        return out.toString().trim()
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
        val queries = listOfNotNull(
            title.trim().takeIf { it.isNotEmpty() },
            englishTitle?.trim()?.takeIf { it.isNotEmpty() }
        )
        for (q in queries) {
            val encoded = URLEncoder.encode(q, "UTF-8").replace("+", "%20")
            val items = (searchAniLiberty(encoded) as? ApiResult.Ok)?.value ?: continue
            var bestItem: AnimeRelease? = null
            var bestScore = 0
            for (item in items) {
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

    private fun extractSelectBlock(html: String, markerClass: String): String? {
        val lower = html.lowercase()
        val markerPos = lower.indexOf(markerClass.lowercase())
        if (markerPos < 0) return null
        val selectStart = lower.indexOf("<select", markerPos)
        if (selectStart < 0) return null
        val selectEnd = lower.indexOf("</select>", selectStart)
        if (selectEnd < 0) return null
        return html.substring(selectStart, selectEnd + "</select>".length)
    }

    private fun stripHtmlTags(s: String): String {
        val noTags = s.replace(Regex("<[^>]*>"), " ")
        return decodeHtmlEntities(noTags).replace(Regex("\\s+"), " ").trim()
    }

    fun parseKodikTranslationsHtml(html: String, hostOrigin: String): Pair<List<KodikTranslation>, Int> {
        val origin = normalizeKodikUrl(hostOrigin).trimEnd('/')
        var maxEpisodes = 0

        extractSelectBlock(html, "serial-series-box")?.let { seriesBlock ->
            val optRegex = Regex("<option\\b[^>]*>", RegexOption.IGNORE_CASE)
            for (m in optRegex.findAll(seriesBlock)) {
                val epNum = extractHtmlAttr(m.value, "value")?.trim()?.toIntOrNull()
                if (epNum != null && epNum > maxEpisodes) {
                    maxEpisodes = epNum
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

        for ((block, defaultIsMovie) in blocks) {
            val optRegex = Regex("(<option\\b[^>]*>)(.*?)(?:</option>|(?=<option\\b|</select>))", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            for (m in optRegex.findAll(block)) {
                val tag = m.groupValues[1]
                val innerText = stripHtmlTags(m.groupValues[2])
                val mid = (extractHtmlAttr(tag, "data-media-id") ?: extractHtmlAttr(tag, "data-id"))
                    ?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val mhash = (extractHtmlAttr(tag, "data-media-hash") ?: extractHtmlAttr(tag, "data-hash"))
                    ?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val mediaType = extractHtmlAttr(tag, "data-media-type")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: if (defaultIsMovie) "video" else "serial"
                val trType = extractHtmlAttr(tag, "data-translation-type")?.lowercase() ?: ""
                val isSub = trType.contains("sub")
                val rawTitle = extractHtmlAttr(tag, "data-title")?.trim()?.takeIf { it.isNotEmpty() } ?: innerText
                var title = rawTitle.ifBlank { "Озвучка #$mid" }
                if (isSub && !title.lowercase().contains("субтит")) {
                    title = "$title (Субтитры)"
                }
                val embedUrl = "$origin/$mediaType/$mid/$mhash/720p"
                val dedupKey = "$mid:$mhash:$embedUrl"
                if (!seenKeys.add(dedupKey)) continue
                val isMovie = defaultIsMovie || mediaType == "video"
                translations.add(
                    KodikTranslation(
                        title = title,
                        embedUrl = embedUrl,
                        episodesCount = if (isMovie) 1 else maxEpisodes,
                        isSubtitles = isSub,
                        isMovie = isMovie,
                        isFallbackFindPlayer = false
                    )
                )
            }
        }
        return translations to maxEpisodes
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

    private fun isOutdatedKodikHost(host: String): Boolean {
        val h = host.trim().lowercase().substringBefore(':')
        return h == "kodik.info" || h == "www.kodik.info" ||
            h == "kodik.online" || h == "www.kodik.online"
    }

    fun normalizeKodikUrl(urlStr: String): String {
        val trimmed = urlStr.trim()
        if (trimmed.isEmpty()) return ""
        val norm = if (trimmed.startsWith("//")) "https:$trimmed" else trimmed
        val schemeEnd = norm.indexOf("://")
        if (schemeEnd < 0) return norm
        val rest = norm.substring(schemeEnd + 3)
        val hostEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
        val host = rest.substring(0, hostEnd)
        return if (isOutdatedKodikHost(host)) {
            "https://$KODIK_PRIMARY_HOST${rest.substring(hostEnd)}"
        } else {
            norm
        }
    }

    private fun originFromUrl(urlStr: String): String {
        return try {
            val u = URL(normalizeKodikUrl(urlStr))
            "${u.protocol}://${u.authority}"
        } catch (_: Exception) {
            "https://$KODIK_PRIMARY_HOST"
        }
    }

    private fun fetchKodikHtml(urlStr: String): Pair<String, String>? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 6000
                setRequestProperty("User-Agent", KODIK_BROWSER_UA)
                setRequestProperty("Referer", "https://shikimori.io/")
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                setRequestProperty("Accept-Language", "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7")
            }
            if (conn.responseCode >= 400) return null
            val finalUrl = conn.url?.toString() ?: urlStr
            val html = conn.inputStream.use { s ->
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).readText()
            }
            finalUrl to html
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** Strips non-numeric prefixes/slugs from Shikimori IDs (e.g. "x1519-black-lagoon" -> "1519", "x1519" -> "1519"). */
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

    /**
     * Queries `https://kodik-api.com/search` (fallback: `https://kodikapi.com/search` on network error)
     * with `with_material_data=true&with_episodes=true`.
     * - Never passes `strict=true` / `full_match=true`; never filters by `blocked_countries`.
     * - For `shikimori_id`, does NOT restrict `types` (keeps anime, anime-serial, ova, special).
     * - For text search (`title_orig`, `title`), passes `types=anime-serial,anime`.
     */
    private fun queryKodikApiRaw(paramName: String, paramValue: String): List<JSONObject>? {
        val cleanVal = paramValue.trim()
        if (cleanVal.isEmpty()) return null
        val encodedVal = try {
            URLEncoder.encode(cleanVal, "UTF-8").replace("+", "%20")
        } catch (_: Exception) {
            return null
        }
        val typesParam = if (paramName == "shikimori_id") "" else "&types=anime-serial,anime"

        for (token in KODIK_API_TOKENS) {
            tokenLoop@ for (baseUrl in listOf(KODIK_API_SEARCH_URL, KODIK_API_SEARCH_URL_FALLBACK)) {
                val urlStr = "$baseUrl?token=$token&$paramName=$encodedVal$typesParam&with_material_data=true&with_episodes=true"
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = true
                        requestMethod = "GET"
                        connectTimeout = 6000
                        readTimeout = 8000
                        setRequestProperty("User-Agent", USER_AGENT)
                        setRequestProperty("Accept", "application/json")
                        setRequestProperty("Referer", "https://shikimori.io/")
                    }
                    val code = conn.responseCode
                    // Bad/blocked token: try next token
                    if (code == 401 || code == 403) break@tokenLoop
                    // Other HTTP error: try fallback host
                    if (code >= 400) continue@tokenLoop
                    val body = conn.inputStream.use { s ->
                        BufferedReader(InputStreamReader(s, Charsets.UTF_8)).readText()
                    }
                    val root = JSONObject(body)
                    val results = root.optJSONArray("results") ?: return null
                    if (results.length() == 0) return null

                    val items = ArrayList<JSONObject>(results.length())
                    for (i in 0 until results.length()) {
                        results.optJSONObject(i)?.let { items.add(it) }
                    }
                    return items.takeIf { it.isNotEmpty() }
                } catch (_: Exception) {
                    // Network / parse error: try fallback host
                } finally {
                    conn?.disconnect()
                }
            }
        }
        return null
    }

    private fun httpGetTextWithUa(urlStr: String, userAgent: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 10000
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode >= 400) return null
            conn.inputStream.use { s ->
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).readText()
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** Full Shikimori card `GET https://shikimori.io/api/animes/<id>` (User-Agent: LainyAnimeTracker, proxy fallback). */
    private fun fetchShikimoriDetailJson(shikimoriId: Long): JSONObject? {
        val direct = httpGetTextWithUa("https://shikimori.io/api/animes/$shikimoriId", SHIKIMORI_API_USER_AGENT)
        val body = direct
            ?: (getShikimoriJson("/api/animes/$shikimoriId") as? ApiResult.Ok)?.value?.first
        if (body.isNullOrBlank()) return null
        return try {
            JSONObject(body)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Finds the direct tv-prequel of a Shikimori anime via `/api/animes/<id>/related`
     * (`relation == "Prequel"` / `"Предыстория"` / `"Предыдущий сезон"` with `kind == "tv"`).
     */
    private fun fetchShikimoriTvPrequelId(shikimoriId: Long): Long? {
        val body = httpGetTextWithUa("https://shikimori.io/api/animes/$shikimoriId/related", SHIKIMORI_API_USER_AGENT)
            ?: (getShikimoriJson("/api/animes/$shikimoriId/related") as? ApiResult.Ok)?.value?.first
        if (body.isNullOrBlank()) return null
        return try {
            val arr = JSONArray(body)
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val relation = item.optString("relation", "").trim().lowercase()
                val relationRu = item.optString("relation_russian", "").trim().lowercase()
                val isPrequel = relation == "prequel" ||
                    relationRu == "предыстория" ||
                    relationRu == "предыдущий сезон" ||
                    relationRu == "приквел"
                if (!isPrequel) continue
                val anime = item.optJSONObject("anime") ?: continue
                if (anime.optString("kind", "").trim().lowercase() != "tv") continue
                val id = anime.optLong("id", 0L)
                if (id > 0L && id != shikimoriId) return id
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Walks the prequel chain up to the root 1st season.
     * Returns `(rootShikimoriId, seasonNumber)` where `seasonNumber = 1 + number_of_prequels`.
     */
    private fun resolveShikimoriRootSeason(shikimoriId: Long): Pair<Long, Int> {
        var current = shikimoriId
        var depth = 0
        val visited = HashSet<Long>()
        visited.add(current)
        while (depth < 20) {
            val prev = fetchShikimoriTvPrequelId(current) ?: break
            if (!visited.add(prev)) break
            current = prev
            depth++
        }
        return current to (1 + depth)
    }

    private fun kodikJsonArrayStrings(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            if (arr.isNull(i)) continue
            val s = arr.optString(i, "").trim()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    fun fetchKodikCatalog(
        shikimoriId: Long,
        titleOrig: String? = null,
        titleRu: String? = null,
        year: Int? = null
    ): ApiResult<KodikCatalog> = fetchKodikCatalogWithTitles(shikimoriId.toString(), titleOrig, titleRu, year)

    private fun pushUniqueKodikVariant(list: MutableList<String>, seen: MutableSet<String>, raw: String?) {
        if (raw.isNullOrBlank()) return
        val cleaned = cleanRussianTitleForKodik(raw)
        if (cleaned.isEmpty()) return
        if (seen.add(cleaned.lowercase())) {
            list.add(cleaned)
        }
    }

    private fun hasCyrillic(s: String): Boolean = s.any { it in '\u0400'..'\u04FF' }

    fun fetchKodikCatalogWithTitles(
        shikimoriIdRaw: String,
        titleOrig: String? = null,
        titleRu: String? = null,
        year: Int? = null
    ): ApiResult<KodikCatalog> {
        val cleanId = normalizeKodikShikimoriId(shikimoriIdRaw)
        val numericId = cleanId.toLongOrNull() ?: 0L
        val cleanOrig = titleOrig?.trim().orEmpty()
        val cleanRu = titleRu?.trim().orEmpty()

        if (numericId <= 0L && cleanOrig.isEmpty() && cleanRu.isEmpty()) {
            return ApiResult.Err("Отсутствует Shikimori ID и название для поиска Kodik")
        }

        var targetSeason = cleanOrig.takeIf { it.isNotEmpty() }?.let { extractTargetSeason(it) }
            ?: cleanRu.takeIf { it.isNotEmpty() }?.let { extractTargetSeason(it) }
        var effectiveYear = year

        val defaultBrowserUrl = if (numericId > 0L) {
            "https://$KODIK_PRIMARY_HOST/find-player?shikimoriID=$numericId"
        } else {
            "https://$KODIK_PRIMARY_HOST/"
        }

        fun makeCatalog(translations: List<KodikTranslation>): KodikCatalog = KodikCatalog(
            browserUrl = translations.firstOrNull()?.embedUrl ?: defaultBrowserUrl,
            translations = translations
        )

        // 4-stage cascading Kodik API search (with_material_data=true&with_episodes=true, no strict/full_match/year):
        // Stage 1: Clean numeric shikimori_id (without `types` restriction)
        if (numericId > 0L) {
            queryKodikApiRaw("shikimori_id", cleanId)?.let { items ->
                selectBestKodikTranslations(items, cleanId, targetSeason, effectiveYear, pickBestRelease = false)?.let {
                    return ApiResult.Ok(makeCatalog(it))
                }
            }
        }

        // Collect all title variants from caller + Shikimori detail (`russian`, `name`, `english[]`, `synonyms[]`)
        val origVariants = ArrayList<String>()
        val origSeen = HashSet<String>()
        val ruVariants = ArrayList<String>()
        val ruSeen = HashSet<String>()

        pushUniqueKodikVariant(origVariants, origSeen, cleanOrig)
        pushUniqueKodikVariant(ruVariants, ruSeen, cleanRu)

        var franchiseName = ""
        if (numericId > 0L) {
            val obj = fetchShikimoriDetailJson(numericId)
            if (obj != null) {
                if (effectiveYear == null) {
                    val aired = obj.optString("aired_on", "").trim()
                    if (aired.length >= 4) {
                        effectiveYear = aired.substring(0, 4).toIntOrNull()
                    }
                }
                franchiseName = obj.optString("franchise", "").replace('_', ' ').trim()
                kodikJsonArrayStrings(obj.optJSONArray("english")).forEach {
                    pushUniqueKodikVariant(origVariants, origSeen, it)
                }
                pushUniqueKodikVariant(origVariants, origSeen, obj.optString("name", ""))
                kodikJsonArrayStrings(obj.optJSONArray("japanese")).forEach {
                    pushUniqueKodikVariant(origVariants, origSeen, it)
                }
                pushUniqueKodikVariant(ruVariants, ruSeen, obj.optString("russian", ""))
                kodikJsonArrayStrings(obj.optJSONArray("synonyms")).forEach { syn ->
                    if (hasCyrillic(syn)) {
                        pushUniqueKodikVariant(ruVariants, ruSeen, syn)
                    } else {
                        pushUniqueKodikVariant(origVariants, origSeen, syn)
                        pushUniqueKodikVariant(ruVariants, ruSeen, syn)
                    }
                }
            }
        }

        if (targetSeason == null) {
            targetSeason = origVariants.firstNotNullOfOrNull { extractTargetSeason(it) }
                ?: ruVariants.firstNotNullOfOrNull { extractTargetSeason(it) }
        }

        // Step 2: Iterate all original / English title variants (`title_orig=<variant>`)
        for (orig in origVariants) {
            queryKodikApiRaw("title_orig", orig)?.let { items ->
                selectBestKodikTranslations(items, cleanId, targetSeason, effectiveYear, pickBestRelease = true)?.let {
                    return ApiResult.Ok(makeCatalog(it))
                }
            }
        }

        // Step 2b: Iterate all Russian titles & synonyms (`title=<variant>`)
        for (ru in ruVariants) {
            queryKodikApiRaw("title", ru)?.let { items ->
                selectBestKodikTranslations(items, cleanId, targetSeason, effectiveYear, pickBestRelease = true)?.let {
                    return ApiResult.Ok(makeCatalog(it))
                }
            }
        }

        // Step 3: Shikimori prequel chain (`/api/animes/<id>/related`) up to the root 1st season.
        // seasonNumber = 1 + number_of_prequels; Kodik stores later seasons inside the root's `seasons` map.
        var rootId = numericId
        var chainSeason: Int? = null
        if (numericId > 0L) {
            val (root, seasonNumber) = resolveShikimoriRootSeason(numericId)
            rootId = root
            if (root != numericId && seasonNumber > 1) {
                chainSeason = seasonNumber
                targetSeason = seasonNumber
                queryKodikApiRaw("shikimori_id", root.toString())?.let { items ->
                    val withSeason = items.filter {
                        normalizeKodikUrl(it.optString("link", "")).isNotEmpty() &&
                            kodikItemHasSeason(it, seasonNumber)
                    }
                    kodikItemsToTranslations(withSeason, seasonNumber)?.let {
                        return ApiResult.Ok(makeCatalog(it))
                    }
                }
            }
        }

        // Step 4: Base franchise title of the root 1st season (or Shikimori `franchise`) without `strict`.
        // Best match by: material_data.shikimori_id -> season (last_season / ТВ-N / Season N / `seasons` key) -> year.
        val baseOrigVariants = ArrayList<String>()
        val baseOrigSeen = HashSet<String>()
        val baseRuVariants = ArrayList<String>()
        val baseRuSeen = HashSet<String>()

        if (rootId > 0L && rootId != numericId) {
            val rootObj = fetchShikimoriDetailJson(rootId)
            if (rootObj != null) {
                kodikJsonArrayStrings(rootObj.optJSONArray("english")).forEach {
                    pushUniqueKodikVariant(baseOrigVariants, baseOrigSeen, it)
                }
                pushUniqueKodikVariant(baseOrigVariants, baseOrigSeen, rootObj.optString("name", ""))
                pushUniqueKodikVariant(baseRuVariants, baseRuSeen, rootObj.optString("russian", ""))
            }
        }
        if (franchiseName.isNotEmpty()) {
            pushUniqueKodikVariant(baseOrigVariants, baseOrigSeen, franchiseName)
        }
        for (orig in origVariants) {
            val base = buildBaseFranchiseTitle(orig)
            if (base.isNotEmpty()) pushUniqueKodikVariant(baseOrigVariants, baseOrigSeen, base)
        }
        for (ru in ruVariants) {
            val base = buildBaseFranchiseTitle(ru)
            if (base.isNotEmpty()) pushUniqueKodikVariant(baseRuVariants, baseRuSeen, base)
        }

        val step4Season = chainSeason ?: targetSeason
        for (baseOrig in baseOrigVariants) {
            queryKodikApiRaw("title_orig", baseOrig)?.let { items ->
                selectBestKodikTranslations(items, cleanId, step4Season, effectiveYear, pickBestRelease = true)?.let {
                    return ApiResult.Ok(makeCatalog(it))
                }
            }
        }
        for (baseRu in baseRuVariants) {
            queryKodikApiRaw("title", baseRu)?.let { items ->
                selectBestKodikTranslations(items, cleanId, step4Season, effectiveYear, pickBestRelease = true)?.let {
                    return ApiResult.Ok(makeCatalog(it))
                }
            }
        }

        if (numericId <= 0L) {
            return ApiResult.Err("Плеер Kodik не найден")
        }

        // 4) Fallback: direct HTML probe via Kodik `find-player` mirrors
        val candidates = listOf(
            "https://kodikplayer.com/find-player?shikimoriID=$numericId",
            "https://kodik.biz/find-player?shikimoriID=$numericId",
            "https://kodik.cc/find-player?shikimoriID=$numericId",
            "https://kodikplayer.com/find-player?shikimori_id=$numericId",
            "https://kodik.biz/find-player?shikimori_id=$numericId",
            "https://kodik.cc/find-player?shikimori_id=$numericId"
        )
        var fallbackCatalog: KodikCatalog? = null
        for (urlStr in candidates) {
            val (finalUrl, html) = fetchKodikHtml(urlStr) ?: continue
            if (isKodikBlockedHtml(html)) continue

            val origin = originFromUrl(finalUrl)
            val (translations, _) = parseKodikTranslationsHtml(html, origin)
            if (translations.isNotEmpty()) {
                return ApiResult.Ok(KodikCatalog(browserUrl = normalizeKodikUrl(urlStr), translations = translations))
            }

            val innerSrc = extractFirstIframeSrc(html)
            if (innerSrc != null) {
                val safeInnerSrc = normalizeKodikUrl(innerSrc)
                val inner = fetchKodikHtml(safeInnerSrc)
                if (inner != null) {
                    val (innerFinalUrl, innerHtml) = inner
                    if (!isKodikBlockedHtml(innerHtml)) {
                        val (parsedInner, _) = parseKodikTranslationsHtml(innerHtml, originFromUrl(innerFinalUrl))
                        if (parsedInner.isNotEmpty()) {
                            return ApiResult.Ok(KodikCatalog(browserUrl = normalizeKodikUrl(urlStr), translations = parsedInner))
                        }
                        val safeEmbed = normalizeKodikUrl(innerFinalUrl)
                        val uLow = safeEmbed.lowercase()
                        val isMediaUrl = uLow.contains("/serial/") || uLow.contains("/video/") ||
                            uLow.contains("/seria/") || uLow.contains("/uv/")
                        if (fallbackCatalog == null && isMediaUrl && hasKodikPlayerContent(innerHtml)) {
                            fallbackCatalog = KodikCatalog(
                                browserUrl = normalizeKodikUrl(urlStr),
                                translations = listOf(
                                    KodikTranslation(
                                        title = "Kodik (Все озвучки)",
                                        embedUrl = safeEmbed,
                                        isFallbackFindPlayer = true
                                    )
                                )
                            )
                        }
                    }
                }
                continue
            }

            val safeFinal = normalizeKodikUrl(finalUrl)
            val finalLow = safeFinal.lowercase()
            val redirectedMedia = finalLow.contains("/serial/") || finalLow.contains("/video/")
            if (fallbackCatalog == null && redirectedMedia && hasKodikPlayerContent(html)) {
                fallbackCatalog = KodikCatalog(
                    browserUrl = normalizeKodikUrl(urlStr),
                    translations = listOf(
                        KodikTranslation(
                            title = "Kodik (Все озвучки)",
                            embedUrl = safeFinal,
                            isFallbackFindPlayer = true
                        )
                    )
                )
            }
        }
        return ApiResult.Ok(
            fallbackCatalog ?: KodikCatalog(
                browserUrl = "https://$KODIK_PRIMARY_HOST/find-player?shikimoriID=$numericId",
                translations = listOf(
                    KodikTranslation(
                        title = "Kodik (Все озвучки)",
                        embedUrl = "https://$KODIK_PRIMARY_HOST/find-player?shikimoriID=$numericId",
                        isFallbackFindPlayer = true
                    )
                )
            )
        )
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
        val body = when (val r = getJsonText(url)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        return try {
            val obj = JSONObject(body)
            val arr = obj.optJSONArray("episodes")
                ?: return ApiResult.Err("У релиза AniLiberty нет доступных HLS-потоков")
            val playable = ArrayList<AnimeEpisode>(arr.length())
            for (i in 0 until arr.length()) {
                val epObj = arr.optJSONObject(i) ?: continue
                val hls480 = epObj.optStringOrNull("hls_480")
                val hls720 = epObj.optStringOrNull("hls_720")
                val hls1080 = epObj.optStringOrNull("hls_1080")
                if (hls1080 != null || hls720 != null || hls480 != null) {
                    val opObj = epObj.optJSONObject("opening")
                    val edObj = epObj.optJSONObject("ending")
                    playable.add(
                        AnimeEpisode(
                            ordinal = epObj.optDoubleOrNull("ordinal"),
                            name = epObj.optStringOrNull("name"),
                            hls480 = hls480,
                            hls720 = hls720,
                            hls1080 = hls1080,
                            openingStart = opObj?.optDoubleOrNull("start"),
                            openingStop = opObj?.optDoubleOrNull("stop"),
                            endingStart = edObj?.optDoubleOrNull("start"),
                            endingStop = edObj?.optDoubleOrNull("stop")
                        )
                    )
                }
            }
            if (playable.isEmpty()) {
                ApiResult.Err("У релиза AniLiberty нет доступных HLS-потоков")
            } else {
                ApiResult.Ok(playable)
            }
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора серий AniLiberty: ${e.message}")
        }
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

    fun checkGithubUpdate(owner: String, repo: String, currentVersion: String, assetExt: String): ReleaseUpdate? {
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
            if (conn.responseCode >= 400) return null
            val text = conn.inputStream.use { s ->
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).readText()
            }
            val obj = JSONObject(text)
            val tagName = obj.optString("tag_name", "").trim()
            if (tagName.isEmpty() || !isNewerVersion(tagName, currentVersion)) return null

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
            ReleaseUpdate(tagName, assetUrl ?: htmlUrl)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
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
