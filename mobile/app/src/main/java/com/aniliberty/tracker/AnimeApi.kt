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

object AnimeApi {
    private const val USER_AGENT = "LainyAnimeTracker/1.5.0"
    private const val KODIK_BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    private val searchPool = Executors.newFixedThreadPool(4)

    private fun getJsonText(urlStr: String, require200: Boolean = false): ApiResult<String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 12000
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            if (require200 && code != 200) {
                return ApiResult.Err("Ошибка HTTP $code")
            } else if (!require200 && code >= 400) {
                return ApiResult.Err("Ошибка HTTP $code")
            }
            val text = conn.inputStream.use { s ->
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).readText()
            }
            ApiResult.Ok(text)
        } catch (e: Exception) {
            ApiResult.Err("Ошибка сети: ${e.message ?: "неизвестно"}")
        } finally {
            conn?.disconnect()
        }
    }

    private fun getShikimoriJson(pathAndQuery: String): ApiResult<Pair<String, String>> {
        val primaryUrl = "$SHIKIMORI_BASE_URL$pathAndQuery"
        val primaryRes = getJsonText(primaryUrl, require200 = true)
        if (primaryRes is ApiResult.Ok) {
            return ApiResult.Ok(primaryRes.value to SHIKIMORI_BASE_URL)
        }
        val fallbackUrl = "$SHIKIMORI_FALLBACK_URL$pathAndQuery"
        val fallbackRes = getJsonText(fallbackUrl, require200 = true)
        if (fallbackRes is ApiResult.Ok) {
            return ApiResult.Ok(fallbackRes.value to SHIKIMORI_FALLBACK_URL)
        }
        return primaryRes as ApiResult.Err
    }

    private fun searchAniLiberty(encodedQuery: String): ApiResult<List<AnimeRelease>> {
        val url = "$BASE_URL/api/v1/app/search/releases?query=$encodedQuery"
        val body = when (val r = getJsonText(url)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        return try {
            val arr = JSONArray(body)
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
            ApiResult.Ok(list)
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора JSON AniLiberty: ${e.message}")
        }
    }

    private fun searchShikimori(encodedQuery: String): ApiResult<List<AnimeRelease>> {
        val (body, activeBase) = when (val r = getShikimoriJson("/api/animes?search=$encodedQuery&limit=20")) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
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
                val orig = imgObj?.optStringOrNull("original")
                val preview = imgObj?.optStringOrNull("preview")
                val x96 = imgObj?.optStringOrNull("x96")

                val fullPath = preview ?: orig
                val thumbPath = preview ?: x96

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

    fun searchReleases(query: String): ApiResult<List<AnimeRelease>> {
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
                ApiResult.Ok(mergeAndRankResults(trimmed, (alRes as ApiResult.Ok).value, (shRes as ApiResult.Ok).value))
            alRes is ApiResult.Ok ->
                ApiResult.Ok(mergeAndRankResults(trimmed, (alRes as ApiResult.Ok).value, emptyList()))
            shRes is ApiResult.Ok ->
                ApiResult.Ok(mergeAndRankResults(trimmed, emptyList(), (shRes as ApiResult.Ok).value))
            else -> ApiResult.Err((alRes as ApiResult.Err).message)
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

    fun scoreTitleMatch(query: String, candidate: String): Int {
        val q = normalizeTitleForMatch(query)
        val c = normalizeTitleForMatch(candidate)
        if (q.isEmpty() || c.isEmpty()) return 0
        if (c == q) return 1000

        val qTokens = q.split(' ').filter { it.isNotEmpty() }.toSet()
        val cTokens = c.split(' ').filter { it.isNotEmpty() }.toSet()
        if (qTokens.isEmpty() || cTokens.isEmpty()) return 0

        if (c.startsWith("$q ")) {
            return 850 - minOf(150, c.length - q.length)
        }
        if (q.startsWith("$c ") && cTokens.size * 2 >= qTokens.size) {
            return 800 - minOf(150, q.length - c.length)
        }

        val common = qTokens.intersect(cTokens).size
        if (common == 0) return 0
        val union = qTokens.union(cTokens).size
        val jaccard = common.toDouble() / union
        val coverage = common.toDouble() / qTokens.size
        return if (jaccard >= 0.5 || (coverage >= 0.75 && common >= 2)) {
            300 + (jaccard * 400).toInt() + (coverage * 100).toInt()
        } else {
            0
        }
    }

    private fun bestScoreForCandidate(query: String, russian: String?, name: String?): Int {
        val s1 = russian?.let { scoreTitleMatch(query, it) } ?: 0
        val s2 = name?.let { scoreTitleMatch(query, it) } ?: 0
        return maxOf(s1, s2)
    }

    private fun queryShikimoriAndPickBest(searchQuery: String, scoreAgainst: String): Long? {
        val encoded = URLEncoder.encode(searchQuery, "UTF-8").replace("+", "%20")
        val (body, _) = (getShikimoriJson("/api/animes?search=$encoded&limit=5") as? ApiResult.Ok)?.value ?: return null
        return try {
            val arr = JSONArray(body)
            var bestId: Long? = null
            var bestScore = 0
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optLong("id", 0L).takeIf { it > 0L } ?: continue
                val name = obj.optStringOrNull("name")
                val russian = obj.optStringOrNull("russian")?.trim()?.takeIf { it.isNotEmpty() }
                val score = bestScoreForCandidate(scoreAgainst, russian, name)
                if (score >= 450 && score > bestScore) {
                    bestScore = score
                    bestId = id
                }
            }
            bestId
        } catch (_: Exception) {
            null
        }
    }

    private fun findShikimoriIdByQuery(query: String): Long? {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return null
        queryShikimoriAndPickBest(trimmed, trimmed)?.let { return it }
        val cleaned = normalizeTitleForMatch(trimmed)
        if (cleaned.isNotEmpty() && cleaned != trimmed) {
            return queryShikimoriAndPickBest(cleaned, trimmed)
        }
        return null
    }

    fun findBestAniLibertyMatch(title: String, englishTitle: String?): AnimeRelease? {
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
                val score = bestScoreForCandidate(q, item.mainTitle, item.englishTitle)
                if (score >= 500 && score > bestScore) {
                    bestScore = score
                    bestItem = item
                }
            }
            if (bestItem != null) return bestItem
        }
        return null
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

    private fun fetchShikimoriDetails(id: Long): FetchedMetadata? {
        val (body, activeBase) = (getShikimoriJson("/api/animes/$id") as? ApiResult.Ok)?.value ?: return null
        return try {
            val obj = JSONObject(body)
            val rawDesc = obj.optStringOrNull("description")?.takeIf { it.isNotBlank() }
                ?: obj.optStringOrNull("description_html")?.takeIf { it.isNotBlank() }
            val desc = rawDesc?.let { cleanMarkup(it) }?.takeIf { it.isNotBlank() }

            val imgObj = obj.optJSONObject("image")
            val orig = imgObj?.optStringOrNull("original")
            val preview = imgObj?.optStringOrNull("preview")
            val x96 = imgObj?.optStringOrNull("x96")
            val posterUrl = (orig ?: preview)?.let { normalizeShikimoriUrlWithBase(it, activeBase) }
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
        checkStaleAniLiberty: Boolean = false
    ): FetchedMetadata? {
        val franchiseBase = FranchiseGrouping.extractFranchiseName(title).takeIf {
            it.isNotBlank() && !it.equals(title.trim(), ignoreCase = true)
        }
        val targetShId = existingShikimoriId?.takeIf { it > 0L }
            ?: (if (source == AnimeSource.Shikimori && id > 0L) id else null)
            ?: findShikimoriIdByQuery(title)
            ?: englishTitle?.let { findShikimoriIdByQuery(it) }
            ?: franchiseBase?.let { findShikimoriIdByQuery(it) }

        if (targetShId != null) {
            val shMeta = fetchShikimoriDetails(targetShId)
            if (shMeta != null) {
                val shouldReplace = if (checkStaleAniLiberty) {
                    findBestAniLibertyMatch(title, englishTitle) == null
                } else {
                    false
                }
                return shMeta.copy(fromShikimori = true, replaceExistingMeta = shouldReplace)
            }
        }

        // Fallback to AniLiberty only when a high-similarity match exists
        val bestAl = findBestAniLibertyMatch(title, englishTitle)
        if (bestAl != null) {
            return FetchedMetadata(
                shikimoriId = null,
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
        if (lower.contains("error code:") ||
            lower.contains("видео недоступно") ||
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
            !lower.contains("movie-translations-box")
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
        val origin = hostOrigin.trimEnd('/')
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

        val serialBlock = extractSelectBlock(html, "serial-translations-box")
        val movieBlock = if (serialBlock == null) extractSelectBlock(html, "movie-translations-box") else null
        val block = serialBlock ?: movieBlock
        val defaultIsMovie = serialBlock == null && movieBlock != null

        val translations = ArrayList<KodikTranslation>()
        val seenKeys = HashSet<String>()

        if (block != null) {
            val optRegex = Regex("(<option\\b[^>]*>)(.*?)(?:</option>|(?=<option\\b|</select>))", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            for (m in optRegex.findAll(block)) {
                val tag = m.groupValues[1]
                val innerText = stripHtmlTags(m.groupValues[2])
                val mid = extractHtmlAttr(tag, "data-media-id")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val mhash = extractHtmlAttr(tag, "data-media-hash")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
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
        val m = Regex("<iframe\\b[^>]*>", RegexOption.IGNORE_CASE).find(html) ?: return null
        val src = extractHtmlAttr(m.value, "src")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            src.startsWith("//") -> "https:$src"
            src.startsWith("http://") || src.startsWith("https://") -> src
            else -> null
        }
    }

    private fun originFromUrl(urlStr: String): String {
        return try {
            val u = URL(urlStr)
            "${u.protocol}://${u.authority}"
        } catch (_: Exception) {
            "https://kodik.info"
        }
    }

    private fun fetchKodikHtml(urlStr: String): Pair<String, String>? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                requestMethod = "GET"
                connectTimeout = 4000
                readTimeout = 5000
                setRequestProperty("User-Agent", KODIK_BROWSER_UA)
                setRequestProperty("Referer", "https://shikimori.one/")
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

    fun fetchKodikCatalog(shikimoriId: Long): ApiResult<KodikCatalog> {
        val candidates = listOf(
            "https://kodik.info/find-player?shikimoriID=$shikimoriId",
            "https://kodik.biz/find-player?shikimoriID=$shikimoriId",
            "https://kodikplayer.com/find-player?shikimoriID=$shikimoriId",
            "https://aniqit.com/find-player?shikimoriID=$shikimoriId",
            "https://kodik.cc/find-player?shikimoriID=$shikimoriId"
        )
        for (urlStr in candidates) {
            val (finalUrl, html) = fetchKodikHtml(urlStr) ?: continue
            val origin = originFromUrl(finalUrl)
            var (translations, _) = parseKodikTranslationsHtml(html, origin)

            if (translations.isEmpty()) {
                val innerSrc = extractFirstIframeSrc(html)
                if (innerSrc != null) {
                    val inner = fetchKodikHtml(innerSrc)
                    if (inner != null) {
                        val (innerFinalUrl, innerHtml) = inner
                        if (isKodikBlockedHtml(innerHtml)) continue
                        val (parsedInner, _) = parseKodikTranslationsHtml(innerHtml, originFromUrl(innerFinalUrl))
                        val list = if (parsedInner.isNotEmpty()) {
                            parsedInner
                        } else {
                            listOf(
                                KodikTranslation(
                                    title = "Kodik (Все озвучки)",
                                    embedUrl = innerFinalUrl,
                                    isFallbackFindPlayer = true
                                )
                            )
                        }
                        return ApiResult.Ok(KodikCatalog(browserUrl = urlStr, translations = list))
                    }
                }
            }

            if (isKodikBlockedHtml(html)) continue

            if (translations.isEmpty()) {
                translations = listOf(
                    KodikTranslation(
                        title = "Kodik (Все озвучки)",
                        embedUrl = urlStr,
                        isFallbackFindPlayer = true
                    )
                )
            }
            return ApiResult.Ok(KodikCatalog(browserUrl = urlStr, translations = translations))
        }
        return ApiResult.Err("Плеер Kodik недоступен в вашей сети или заблокирован в регионе")
    }

    fun checkKodikUrlAccessible(urlStr: String): Pair<Boolean, String?> {
        val fetched = fetchKodikHtml(urlStr) ?: return false to "network"
        val (_, html) = fetched
        return if (isKodikBlockedHtml(html)) false to "geo_blocked" else true to null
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
        for (host in listOf("shikimori.one/animes/", "shikimori.me/animes/", "shikimori.io/animes/")) {
            val pos = lower.indexOf(host)
            if (pos >= 0) {
                val after = trimmed.substring(pos + host.length)
                val withoutPrefix = after.dropWhile { it !in '0'..'9' }
                val digits = withoutPrefix.takeWhile { it in '0'..'9' }
                val id = digits.toLongOrNull()
                if (id != null && id > 0L) return DirectLookup.ShikimoriId(id)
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
                    val orig = imgObj?.optStringOrNull("original")
                    val preview = imgObj?.optStringOrNull("preview")
                    val x96 = imgObj?.optStringOrNull("x96")
                    val posterUrl = (orig ?: preview)?.let { normalizeShikimoriUrlWithBase(it, activeBase) }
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
                val fallbackQ = URLEncoder.encode(lookup.key.replace('-', ' '), "UTF-8").replace("+", "%20")
                when (val r = searchAniLiberty(fallbackQ)) {
                    is ApiResult.Ok -> {
                        val first = r.value.firstOrNull()
                        if (first != null) ApiResult.Ok(first) else ApiResult.Err("Релиз по ссылке AniLiberty не найден")
                    }
                    is ApiResult.Err -> r
                }
            }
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
            ?: findShikimoriIdByQuery(entry.title)
            ?: entry.englishTitle?.let { findShikimoriIdByQuery(it) }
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
}
