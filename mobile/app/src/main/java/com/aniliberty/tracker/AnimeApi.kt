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
    val year: Int? = null,
    val genres: List<String> = emptyList(),
    val releaseType: String? = null,
    val ageRating: String? = null
)

object AnimeApi {
    private const val USER_AGENT = "LainyAnimeTracker/1.2.0"
    private val searchPool = Executors.newFixedThreadPool(4)

    private fun getJsonText(urlStr: String): ApiResult<String> {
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
            if (code >= 400) {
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

    private fun searchAniLiberty(encodedQuery: String): ApiResult<List<AnimeRelease>> {
        val url = "$BASE_URL/api/v1/app/search/releases?query=$encodedQuery"
        val body = when (val r = getJsonText(url)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        return try {
            val arr = JSONArray(body)
            val limit = minOf(arr.length(), 10)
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
        val url = "$SHIKIMORI_BASE_URL/api/animes?search=$encodedQuery&limit=12"
        val body = when (val r = getJsonText(url)) {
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
                        posterUrl = fullPath?.let { normalizeShikimoriUrl(it) },
                        thumbUrl = thumbPath?.let { normalizeShikimoriUrl(it) },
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
        val seenTitles = HashSet<String>()
        val merged = ArrayList<AnimeRelease>(aniLibertyItems.size + shikimoriItems.size)

        for (item in aniLibertyItems) {
            seenTitles.add(item.displayTitle().trim().lowercase())
            merged.add(item)
        }
        for (item in shikimoriItems) {
            val key = item.displayTitle().trim().lowercase()
            if (seenTitles.add(key)) {
                merged.add(item)
            }
        }

        val qLower = query.trim().lowercase()
        if (qLower.isNotEmpty()) {
            merged.sortWith(compareBy<AnimeRelease>(
                { item ->
                    val mainLower = item.displayTitle().trim().lowercase()
                    val engLower = item.englishTitle?.trim()?.lowercase() ?: ""
                    when {
                        mainLower.startsWith(qLower) || engLower.startsWith(qLower) -> 0
                        mainLower.contains(qLower) || engLower.contains(qLower) -> 1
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
        val url = "$SHIKIMORI_BASE_URL/api/animes/$id"
        val body = when (val r = getJsonText(url)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return null
        }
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

    private fun findShikimoriIdByQuery(query: String): Long? {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return null
        val encoded = URLEncoder.encode(trimmed, "UTF-8").replace("+", "%20")
        val url = "$SHIKIMORI_BASE_URL/api/animes?search=$encoded&limit=5"
        val body = (getJsonText(url) as? ApiResult.Ok)?.value ?: return null
        return try {
            val arr = JSONArray(body)
            if (arr.length() == 0) return null

            // Find best matching anime by comparing normalized titles
            val queryLower = normalizeTitleForMatch(trimmed)
            var bestMatch: Pair<Long, Int>? = null // id to match score

            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optLong("id", 0L).takeIf { it > 0L } ?: continue
                val name = obj.optString("name", "")
                val russian = obj.optStringOrNull("russian")?.trim()?.takeIf { it.isNotEmpty() }

                val score = when {
                    russian != null && normalizeTitleForMatch(russian) == queryLower -> 100
                    normalizeTitleForMatch(name) == queryLower -> 100
                    russian != null && normalizeTitleForMatch(russian).startsWith(queryLower) -> 80
                    normalizeTitleForMatch(name).startsWith(queryLower) -> 80
                    russian != null && normalizeTitleForMatch(russian).contains(queryLower) -> 60
                    normalizeTitleForMatch(name).contains(queryLower) -> 60
                    else -> 0
                }

                if (score > 0 && (bestMatch == null || score > bestMatch.second)) {
                    bestMatch = Pair(id, score)
                }
            }

            bestMatch?.first
        } catch (_: Exception) {
            null
        }
    }

    private fun normalizeTitleForMatch(title: String): String {
        return title
            .lowercase()
            .replace(Regex("[^a-zа-яёЁ0-9]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun fetchShikimoriDetails(id: Long): FetchedMetadata? {
        val url = "$SHIKIMORI_BASE_URL/api/animes/$id"
        val body = (getJsonText(url) as? ApiResult.Ok)?.value ?: return null
        return try {
            val obj = JSONObject(body)
            val rawDesc = obj.optStringOrNull("description")?.takeIf { it.isNotBlank() }
                ?: obj.optStringOrNull("description_html")?.takeIf { it.isNotBlank() }
            val desc = rawDesc?.let { cleanMarkup(it) }?.takeIf { it.isNotBlank() }

            val imgObj = obj.optJSONObject("image")
            val orig = imgObj?.optStringOrNull("original")
            val preview = imgObj?.optStringOrNull("preview")
            val x96 = imgObj?.optStringOrNull("x96")
            val posterUrl = (orig ?: preview)?.let { normalizeShikimoriUrl(it) }
            val thumbUrl = (preview ?: x96 ?: orig)?.let { normalizeShikimoriUrl(it) }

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

            FetchedMetadata(
                shikimoriId = id,
                posterUrl = posterUrl,
                thumbUrl = thumbUrl,
                description = desc,
                episodesTotal = episodes,
                year = year,
                genres = genres,
                releaseType = kind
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
        existingShikimoriId: Long?
    ): FetchedMetadata? {
        val targetShId = existingShikimoriId
            ?: (if (source == AnimeSource.Shikimori && id > 0L) id else null)
            ?: findShikimoriIdByQuery(title)
            ?: englishTitle?.let { findShikimoriIdByQuery(it) }

        if (targetShId != null) {
            val shMeta = fetchShikimoriDetails(targetShId)
            if (shMeta != null) return shMeta
        }

        // Fallback to AniLiberty if Shikimori returned nothing
        val trimmed = title.trim()
        if (trimmed.isNotEmpty()) {
            val encoded = URLEncoder.encode(trimmed, "UTF-8").replace("+", "%20")
            val alRes = searchAniLiberty(encoded)
            val first = (alRes as? ApiResult.Ok)?.value?.firstOrNull()
            if (first != null) {
                return FetchedMetadata(
                    shikimoriId = null,
                    posterUrl = first.posterUrl,
                    thumbUrl = first.thumbUrl,
                    description = first.description?.let { cleanMarkup(it) }?.takeIf { it.isNotBlank() },
                    episodesTotal = first.episodesTotal,
                    year = first.year,
                    genres = first.genres,
                    releaseType = first.releaseType,
                    ageRating = first.ageRating
                )
            }
        }
        return null
    }
}
