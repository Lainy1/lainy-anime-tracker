package com.aniliberty.tracker

import org.json.JSONArray
import org.json.JSONObject

const val BASE_URL = "https://aniliberty.top"
const val SHIKIMORI_BASE_URL = "https://shikimori.io"

val APP_USER_AGENT: String = "LainyAnimeTracker/${BuildConfig.VERSION_NAME}"
const val PAYMENT_API_URL = "https://lainy-pay.example.workers.dev"
const val PAYMENT_RETURN_URL = "https://lainy1.github.io/lainy-anime-tracker/paid.html"
const val PLAYER_VAST_TAG_URL = "https://lainy1.github.io/lainy-anime-tracker/vast.xml"
const val YANDEX_REWARDED_AD_UNIT_ID = "R-M-20655289-1"
const val YANDEX_DEMO_AD_UNIT_ID = "demo-rewarded-yandex"
const val ADMIN_EMAIL = "aleksandrlapoha53@gmail.com"
val DOWNLOADS_ALLOWED_EMAILS = setOf("aleksandrlapoha53@gmail.com")

data class DownloadsTesterEntry(
    val uid: String,
    val code: String,
    val nickname: String = ""
)

data class DownloadsTestersConfig(
    val testers: List<DownloadsTesterEntry> = emptyList(),
    val uids: List<String> = emptyList(),
    val codes: List<String> = emptyList(),
    val updatedAt: Long = 0L
) {
    fun normalized(): DownloadsTestersConfig {
        val seenUids = HashSet<String>()
        val seenCodes = HashSet<String>()
        val cleanTesters = ArrayList<DownloadsTesterEntry>()
        for (t in testers) {
            val u = t.uid.trim()
            val c = t.code.trim().uppercase()
            val n = t.nickname.trim()
            if (u.isEmpty() && c.isEmpty()) continue
            if ((u.isNotEmpty() && u in seenUids) || (c.isNotEmpty() && c in seenCodes)) continue
            if (u.isNotEmpty()) seenUids.add(u)
            if (c.isNotEmpty()) seenCodes.add(c)
            cleanTesters.add(DownloadsTesterEntry(u, c, n))
        }
        val cleanUids = ArrayList<String>()
        val cleanCodes = ArrayList<String>()
        for (t in cleanTesters) {
            if (t.uid.isNotEmpty() && t.uid !in cleanUids) cleanUids.add(t.uid)
            if (t.code.isNotEmpty() && t.code !in cleanCodes) cleanCodes.add(t.code)
        }
        for (u in uids) {
            val cu = u.trim()
            if (cu.isNotEmpty() && cu !in cleanUids) cleanUids.add(cu)
        }
        for (c in codes) {
            val cc = c.trim().uppercase()
            if (cc.isNotEmpty() && cc !in cleanCodes) cleanCodes.add(cc)
        }
        return DownloadsTestersConfig(cleanTesters, cleanUids, cleanCodes, updatedAt)
    }
}

fun canAccessDownloads(
    email: String?,
    uid: String? = null,
    friendCode: String? = null,
    testers: DownloadsTestersConfig? = null
): Boolean {
    val normEmail = email?.trim()?.lowercase()
    if (!normEmail.isNullOrEmpty() && normEmail in DOWNLOADS_ALLOWED_EMAILS) {
        return true
    }
    if (testers != null) {
        val normUid = uid?.trim().orEmpty()
        if (normUid.isNotEmpty() &&
            (testers.uids.any { it.trim() == normUid } || testers.testers.any { it.uid.trim() == normUid })
        ) {
            return true
        }
        val normCode = friendCode?.trim()?.uppercase().orEmpty()
        if (normCode.isNotEmpty() &&
            (testers.codes.any { it.trim().equals(normCode, ignoreCase = true) } ||
                testers.testers.any { it.code.trim().equals(normCode, ignoreCase = true) })
        ) {
            return true
        }
    }
    return false
}

const val STATUS_WATCHING = "watching"
const val STATUS_PLANNED = "planned"
const val STATUS_WATCHED = "watched"
const val STATUS_DROPPED = "dropped"

fun normalizeStatus(raw: String?): String = when (raw?.trim()?.lowercase()) {
    STATUS_WATCHING -> STATUS_WATCHING
    STATUS_PLANNED -> STATUS_PLANNED
    STATUS_DROPPED -> STATUS_DROPPED
    else -> STATUS_WATCHED
}

fun statusLabel(status: String): String = when (normalizeStatus(status)) {
    STATUS_WATCHING -> I18n.tr("Смотрю", "Watching")
    STATUS_PLANNED -> I18n.tr("В планах", "Planned")
    STATUS_DROPPED -> I18n.tr("Брошено", "Dropped")
    else -> I18n.tr("Просмотрено", "Completed")
}

fun normalizeTimestampSecs(raw: Long): Long = when {
    raw <= 0L -> 0L
    raw >= 10_000_000_000L -> raw / 1000L
    else -> raw
}

enum class AnimeSource(val jsonValue: String, val badge: String) {
    AniLiberty("AniLiberty", "AniLiberty"),
    Shikimori("Shikimori", "Shikimori");

    companion object {
        fun fromJson(value: String?): AnimeSource {
            return if (value == "Shikimori") Shikimori else AniLiberty
        }
    }
}

enum class CatalogSeason(val aniLibertyCode: String, val shikimoriCode: String, val ru: String, val en: String) {
    WINTER("winter", "winter", "Зима", "Winter"),
    SPRING("spring", "spring", "Весна", "Spring"),
    SUMMER("summer", "summer", "Лето", "Summer"),
    AUTUMN("autumn", "fall", "Осень", "Autumn");

    fun label(): String = I18n.tr(ru, en)
}

enum class CatalogKind(val aniLibertyCode: String, val shikimoriCode: String, val ru: String, val en: String) {
    TV("TV", "tv", "TV", "TV"),
    MOVIE("MOVIE", "movie", "Фильм", "Movie"),
    OVA("OVA", "ova", "OVA", "OVA"),
    ONA("ONA", "ona", "ONA", "ONA"),
    SPECIAL("SPECIAL", "special", "Спешл", "Special");

    fun label(): String = I18n.tr(ru, en)

    fun matchesTypeLabel(raw: String): Boolean {
        val low = raw.trim().lowercase()
        if (low.isEmpty()) return false
        return when (this) {
            TV -> low == "tv" || low == "тв" || low.startsWith("tv ") || low.startsWith("тв")
            MOVIE -> low.contains("movie") || low.contains("фильм") || low.contains("полнометр")
            OVA -> low.contains("ova")
            ONA -> low.contains("ona") || low.contains("web")
            SPECIAL -> low.contains("special") || low.contains("спешл") || low.contains("спэшл")
        }
    }
}

enum class CatalogStatus(val aniLibertyCode: String, val shikimoriCode: String, val ru: String, val en: String) {
    ONGOING("IS_ONGOING", "ongoing", "Онгоинг", "Ongoing"),
    RELEASED("IS_NOT_ONGOING", "released", "Завершён", "Released");

    fun label(): String = I18n.tr(ru, en)
}

enum class CatalogSort(val aniLibertyCode: String, val shikimoriCode: String, val ru: String, val en: String) {
    POPULARITY("RATING_DESC", "popularity", "По популярности", "By popularity"),
    UPDATED("FRESH_AT_DESC", "aired_on", "По новизне", "Newest"),
    RATING("RATING_DESC", "ranked", "По рейтингу", "By rating");

    fun label(): String = I18n.tr(ru, en)
}

data class CatalogFilters(
    val query: String = "",
    val genres: List<CatalogGenre> = emptyList(),
    val yearFrom: Int? = null,
    val yearTo: Int? = null,
    val season: CatalogSeason? = null,
    val kind: CatalogKind? = null,
    val status: CatalogStatus? = null,
    val sort: CatalogSort = CatalogSort.POPULARITY,
    val page: Int = 1
) {
    fun activeFilterCount(): Int =
        genres.size +
            (if (yearFrom != null || yearTo != null) 1 else 0) +
            (if (season != null) 1 else 0) +
            (if (kind != null) 1 else 0) +
            (if (status != null) 1 else 0) +
            (if (sort != CatalogSort.POPULARITY) 1 else 0)

    fun hasActiveFilters(): Boolean = activeFilterCount() > 0

    fun yearLabel(): String? = when {
        yearFrom != null && yearTo != null && yearFrom == yearTo -> "$yearFrom"
        yearFrom != null && yearTo != null -> "$yearFrom–$yearTo"
        yearFrom != null -> "$yearFrom+"
        yearTo != null -> "≤ $yearTo"
        else -> null
    }

    fun clearedFilters(): CatalogFilters = CatalogFilters(query = query)
}

data class CatalogGenre(
    val id: Long,
    val nameRu: String,
    val nameEn: String
) {
    fun displayName(): String = if (I18n.isEn()) {
        nameEn.ifBlank { nameRu }
    } else {
        nameRu.ifBlank { nameEn }
    }
}

data class AnimeRelease(
    val id: Long,
    val source: AnimeSource = AnimeSource.AniLiberty,
    val mainTitle: String = "",
    val englishTitle: String? = null,
    val releaseType: String? = null,
    val year: Int? = null,
    val episodesTotal: Int? = null,
    val ageRating: String? = null,
    val description: String? = null,
    val posterUrl: String? = null,
    val thumbUrl: String? = null,
    val shikimoriId: Long? = null,
    val genres: List<String> = emptyList(),
    val score: Float? = null,
    val releaseStatus: String? = null,
    val season: String? = null,
    val trailerUrl: String? = null,
    val trailerWatchUrl: String? = null
) {
    fun displayTitle(): String {
        if (I18n.isEn() && !englishTitle.isNullOrBlank()) return englishTitle
        if (mainTitle.isNotBlank()) return mainTitle
        if (!englishTitle.isNullOrBlank()) return englishTitle
        return I18n.tr("Без названия", "Untitled")
    }

    fun localizedTitle(): String = displayTitle()

    fun effectiveShikimoriId(): Long? =
        shikimoriId?.takeIf { it > 0L } ?: if (source == AnimeSource.Shikimori && id > 0L) id else null

    fun toWatchedEntry(status: String = STATUS_WATCHED): WatchedEntry = WatchedEntry(
        id = id,
        source = source,
        title = displayTitle(),
        englishTitle = englishTitle,
        year = year,
        releaseType = releaseType,
        episodesTotal = episodesTotal,
        ageRating = ageRating,
        description = null,
        posterUrl = posterUrl,
        thumbUrl = thumbUrl,
        shikimoriId = effectiveShikimoriId(),
        genres = genres,
        status = normalizeStatus(status),
        totalEpisodes = episodesTotal ?: 0
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("source", source.name)
        put("main_title", mainTitle)
        if (!englishTitle.isNullOrBlank()) put("english_title", englishTitle)
        if (!releaseType.isNullOrBlank()) put("release_type", releaseType)
        if (year != null) put("year", year)
        if (episodesTotal != null) put("episodes_total", episodesTotal)
        if (!ageRating.isNullOrBlank()) put("age_rating", ageRating)
        if (!description.isNullOrBlank()) put("description", description)
        if (!posterUrl.isNullOrBlank()) put("poster_url", posterUrl)
        if (!thumbUrl.isNullOrBlank()) put("thumb_url", thumbUrl)
        if (shikimoriId != null) put("shikimori_id", shikimoriId)
        if (genres.isNotEmpty()) put("genres", JSONArray(genres))
        if (score != null && score.isFinite()) put("score", score.toDouble())
        if (!releaseStatus.isNullOrBlank()) put("release_status", releaseStatus)
        if (!season.isNullOrBlank()) put("season", season)
        if (!trailerUrl.isNullOrBlank()) put("trailer_url", trailerUrl)
        if (!trailerWatchUrl.isNullOrBlank()) put("trailer_watch_url", trailerWatchUrl)
    }

    companion object {
        fun fromJson(obj: JSONObject): AnimeRelease {
            val src = try {
                AnimeSource.valueOf(obj.optString("source", AnimeSource.AniLiberty.name))
            } catch (_: Throwable) {
                AnimeSource.AniLiberty
            }
            val gArr = obj.optJSONArray("genres")
            val genres = ArrayList<String>()
            if (gArr != null) {
                for (i in 0 until gArr.length()) {
                    val g = gArr.optString(i, "").trim()
                    if (g.isNotEmpty()) genres.add(g)
                }
            }
            val scoreVal = if (obj.has("score") && !obj.isNull("score")) {
                obj.optDouble("score", Double.NaN).takeIf { it.isFinite() }?.toFloat()
            } else null
            return AnimeRelease(
                id = obj.optLong("id", 0L),
                source = src,
                mainTitle = obj.optString("main_title", ""),
                englishTitle = obj.optString("english_title", "").takeIf { it.isNotBlank() },
                releaseType = obj.optString("release_type", "").takeIf { it.isNotBlank() },
                year = if (obj.has("year") && !obj.isNull("year")) obj.optInt("year") else null,
                episodesTotal = if (obj.has("episodes_total") && !obj.isNull("episodes_total")) obj.optInt("episodes_total") else null,
                ageRating = obj.optString("age_rating", "").takeIf { it.isNotBlank() },
                description = obj.optString("description", "").takeIf { it.isNotBlank() },
                posterUrl = obj.optString("poster_url", "").takeIf { it.isNotBlank() },
                thumbUrl = obj.optString("thumb_url", "").takeIf { it.isNotBlank() },
                shikimoriId = if (obj.has("shikimori_id") && !obj.isNull("shikimori_id")) obj.optLong("shikimori_id").takeIf { it > 0L } else null,
                genres = genres,
                score = scoreVal,
                releaseStatus = obj.optString("release_status", "").takeIf { it.isNotBlank() },
                season = obj.optString("season", "").takeIf { it.isNotBlank() },
                trailerUrl = obj.optString("trailer_url", "").takeIf { it.isNotBlank() },
                trailerWatchUrl = obj.optString("trailer_watch_url", "").takeIf { it.isNotBlank() }
            )
        }
    }
}

data class DailyAnimeState(
    val date: String = "",
    val anime: AnimeRelease? = null,
    val rerollsUsed: Int = 0,
    val updatedAt: Long = 0L
) {
    fun hasData(): Boolean = anime != null || rerollsUsed > 0

    fun remainingRerolls(isSubscribed: Boolean): Int =
        (maxRerolls(isSubscribed) - rerollsUsed).coerceAtLeast(0)

    companion object {
        const val FREE_REROLLS = 1
        const val PREMIUM_REROLLS = 10

        fun maxRerolls(isSubscribed: Boolean): Int =
            if (isSubscribed) PREMIUM_REROLLS else FREE_REROLLS
    }
}

data class WatchedEntry(
    val id: Long,
    val source: AnimeSource = AnimeSource.AniLiberty,
    val title: String,
    val englishTitle: String? = null,
    val year: Int? = null,
    val releaseType: String? = null,
    val episodesTotal: Int? = null,
    val ageRating: String? = null,
    val description: String? = null,
    val posterUrl: String? = null,
    val thumbUrl: String? = null,
    val shikimoriId: Long? = null,
    val genres: List<String> = emptyList(),
    val status: String = STATUS_WATCHED,
    val currentEpisode: Int = 0,
    val timestampSec: Int = 0,
    val lastPositionSec: Int = 0,
    val durationSec: Int = 0,
    val lastWatchedAt: Long = 0L,
    val updatedAt: Long = 0L,
    val rating: Int = 0,
    val note: String = "",
    val preferredDub: String = "",
    val playerSource: String = "",
    val translationId: String = "",
    val totalEpisodes: Int = 0,
    val knownReleasedEpisodes: Int = 0,
    val hasNewEpisode: Boolean = false,
    val watchedEpisodes: List<Int> = emptyList()
) {
    fun effectiveTotalEpisodes(): Int = maxOf(totalEpisodes, episodesTotal ?: 0)
    fun localizedTitle(): String =
        if (I18n.isEn() && !englishTitle.isNullOrBlank()) englishTitle else title
    fun effectivePositionSec(): Int = if (lastPositionSec > 0) lastPositionSec else timestampSec
    fun effectiveUpdatedAt(): Long =
        maxOf(normalizeTimestampSecs(updatedAt), normalizeTimestampSecs(lastWatchedAt))

    fun toAnimeRelease(): AnimeRelease = AnimeRelease(
        id = id,
        source = source,
        mainTitle = title,
        englishTitle = englishTitle,
        releaseType = releaseType,
        year = year,
        episodesTotal = episodesTotal ?: totalEpisodes.takeIf { it > 0 },
        ageRating = ageRating,
        description = null,
        posterUrl = normalizeCachedPosterUrl(posterUrl, source),
        thumbUrl = normalizeCachedPosterUrl(thumbUrl, source),
        shikimoriId = shikimoriId?.takeIf { it > 0L } ?: if (source == AnimeSource.Shikimori && id > 0L) id else null,
        genres = genres
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("source", source.jsonValue)
        put("title", title)
        englishTitle?.takeIf { it.isNotBlank() }?.let { put("english_title", it) }
        year?.let { put("year", it) }
        releaseType?.takeIf { it.isNotBlank() }?.let { put("release_type", it) }
        (episodesTotal ?: totalEpisodes.takeIf { it > 0 })?.let { put("episodes_total", it) }
        ageRating?.takeIf { it.isNotBlank() }?.let { put("age_rating", it) }
        // description намеренно исключено из watched_json для экономии квот и трафика Firestore;
        // описание всегда подгружается из API (AniLiberty / Shikimori) при открытии карточки.
        posterUrl?.takeIf { it.isNotBlank() }?.let { put("poster_url", it) }
        thumbUrl?.takeIf { it.isNotBlank() }?.let { put("thumb_url", it) }
        shikimoriId?.takeIf { it > 0L }?.let { put("shikimori_id", it) }
        if (genres.isNotEmpty()) {
            put("genres", JSONArray(genres))
        }
        put("status", normalizeStatus(status))
        put("current_episode", currentEpisode)
        val effPos = effectivePositionSec()
        put("timestamp_sec", effPos)
        put("last_position_sec", effPos)
        put("duration_sec", durationSec.coerceAtLeast(0))
        put("last_watched_at", lastWatchedAt.coerceAtLeast(0L))
        put("updated_at", effectiveUpdatedAt())
        if (rating in 1..10) {
            put("rating", rating)
        }
        if (note.isNotEmpty()) {
            put("note", note)
        }
        if (preferredDub.isNotEmpty()) {
            put("preferred_dub", preferredDub)
        }
        if (playerSource.isNotEmpty()) {
            put("player_source", playerSource)
        }
        if (translationId.isNotEmpty()) {
            put("translation_id", translationId)
        }
        put("total_episodes", effectiveTotalEpisodes())
        put("known_released_episodes", knownReleasedEpisodes)
        put("has_new_episode", hasNewEpisode)
        if (watchedEpisodes.isNotEmpty()) {
            put("watched_episodes", JSONArray(watchedEpisodes.distinct().sorted()))
        }
    }

    companion object {
        fun fromJson(obj: JSONObject): WatchedEntry {
            val genresArr = obj.optJSONArray("genres")
            val genresList = if (genresArr != null) {
                (0 until genresArr.length()).mapNotNull { i ->
                    genresArr.optString(i, "").takeIf { it.isNotBlank() }
                }
            } else {
                emptyList()
            }
            val shId = if (obj.has("shikimori_id") && !obj.isNull("shikimori_id")) {
                obj.optLong("shikimori_id", 0L).takeIf { it > 0L }
            } else null
            val epTotal = obj.optIntOrNull("episodes_total")
            val totalEpField = if (obj.has("total_episodes") && !obj.isNull("total_episodes")) {
                obj.optInt("total_episodes", 0).coerceAtLeast(0)
            } else 0
            val resolvedTotalEp = maxOf(totalEpField, epTotal ?: 0)
            val rawRating = if (obj.has("rating") && !obj.isNull("rating")) {
                obj.optInt("rating", 0).let { if (it in 1..10) it else 0 }
            } else 0
            val parsedLastPos = obj.optInt("last_position_sec", 0).coerceAtLeast(0)
            val parsedTsSec = obj.optInt("timestamp_sec", 0).coerceAtLeast(0)
            val resolvedPosSec = if (parsedLastPos > 0) parsedLastPos else parsedTsSec
            return WatchedEntry(
                id = obj.optLong("id", 0L),
                source = AnimeSource.fromJson(obj.optStringOrNull("source")),
                title = obj.optString("title", ""),
                englishTitle = obj.optStringOrNull("english_title"),
                year = obj.optIntOrNull("year"),
                releaseType = obj.optStringOrNull("release_type"),
                episodesTotal = epTotal ?: resolvedTotalEp.takeIf { it > 0 },
                ageRating = obj.optStringOrNull("age_rating"),
                description = null,
                posterUrl = obj.optStringOrNull("poster_url"),
                thumbUrl = obj.optStringOrNull("thumb_url"),
                shikimoriId = shId,
                genres = genresList,
                status = normalizeStatus(obj.optStringOrNull("status")),
                currentEpisode = obj.optInt("current_episode", 0).coerceAtLeast(0),
                timestampSec = resolvedPosSec,
                lastPositionSec = resolvedPosSec,
                durationSec = obj.optInt("duration_sec", 0).coerceAtLeast(0),
                lastWatchedAt = obj.optLong("last_watched_at", 0L).coerceAtLeast(0L),
                updatedAt = obj.optLong("updated_at", 0L).coerceAtLeast(0L),
                rating = rawRating,
                note = obj.optStringOrNull("note") ?: "",
                preferredDub = obj.optStringOrNull("preferred_dub") ?: "",
                playerSource = obj.optStringOrNull("player_source") ?: "",
                translationId = obj.optStringOrNull("translation_id") ?: "",
                totalEpisodes = resolvedTotalEp,
                knownReleasedEpisodes = obj.optInt("known_released_episodes", 0).coerceAtLeast(0),
                hasNewEpisode = obj.optBoolean("has_new_episode", false),
                watchedEpisodes = obj.optJSONArray("watched_episodes")?.let { a ->
                    (0 until a.length()).map { a.optInt(it, 0) }.filter { it > 0 }.distinct().sorted()
                } ?: emptyList()
            )
        }

        fun listToJsonString(entries: List<WatchedEntry>): String {
            val arr = JSONArray()
            for (e in entries) arr.put(e.toJson())
            return arr.toString()
        }

        fun listFromJsonString(raw: String): MutableList<WatchedEntry> {
            val arr = JSONArray(raw)
            val list = ArrayList<WatchedEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val entry = fromJson(obj)
                if (entry.title.isNotBlank()) {
                    list.add(entry)
                }
            }
            return list
        }
    }
}

data class AnimeEpisode(
    val ordinal: Double? = null,
    val name: String? = null,
    val hls480: String? = null,
    val hls720: String? = null,
    val hls1080: String? = null,
    val openingStart: Double? = null,
    val openingStop: Double? = null,
    val endingStart: Double? = null,
    val endingStop: Double? = null,
    val durationSec: Double? = null
)

data class KodikTranslation(
    val title: String,
    val embedUrl: String,
    val translationId: String? = null,
    val episodesCount: Int = 0,
    val isSubtitles: Boolean = false,
    val isMovie: Boolean = false,
    val isFallbackFindPlayer: Boolean = false,
    val season: Int = 1,
    val episodeUrls: Map<Int, String> = emptyMap()
)

data class KodikCatalog(
    val browserUrl: String,
    val translations: List<KodikTranslation>
)

data class RelatedAnime(
    val relationLabel: String,
    val relationOrder: Int,
    val release: AnimeRelease
)

data class CalendarAnimeItem(
    val nextEpisode: Int,
    val nextEpisodeAt: String,
    val weekday: Int,
    val timeHhMm: String,
    val dateDdMm: String,
    val sortUnix: Long,
    val release: AnimeRelease
)

fun JSONObject.optStringOrNull(key: String): String? {
    if (!has(key) || isNull(key)) return null
    val s = optString(key, "")
    return s.ifEmpty { null }
}

fun JSONObject.optIntOrNull(key: String): Int? {
    if (!has(key) || isNull(key)) return null
    return optInt(key)
}

fun JSONObject.optDoubleOrNull(key: String): Double? {
    if (!has(key) || isNull(key)) return null
    val d = optDouble(key, Double.NaN)
    return if (d.isNaN()) null else d
}

fun normalizeAniLibertyUrl(path: String): String = when {
    path.startsWith("http://") || path.startsWith("https://") -> path
    path.startsWith("/") -> "$BASE_URL$path"
    else -> "$BASE_URL/$path"
}

fun normalizeShikimoriUrlWithBase(path: String, base: String = SHIKIMORI_BASE_URL): String {
    val trimmed = path.trim()
    val baseClean = base.trimEnd('/')
    return when {
        trimmed.startsWith("http://") || trimmed.startsWith("https://") -> {
            val lower = trimmed.lowercase()
            val schemeEnd = lower.indexOf("://")
            if (schemeEnd >= 0) {
                val afterScheme = lower.substring(schemeEnd + 3)
                val hostEnd = afterScheme.indexOf('/').let { if (it >= 0) it else afterScheme.length }
                val host = afterScheme.substring(0, hostEnd)
                if (host.startsWith("shikimori.") && host != "shikimori.io") {
                    val rest = trimmed.substring(schemeEnd + 3 + hostEnd)
                    return "$SHIKIMORI_BASE_URL$rest"
                }
            }
            trimmed
        }
        trimmed.startsWith("//") -> normalizeShikimoriUrlWithBase("https:$trimmed", base)
        trimmed.startsWith("/") -> "$baseClean$trimmed"
        else -> "$baseClean/$trimmed"
    }
}

fun normalizeShikimoriUrl(path: String): String =
    normalizeShikimoriUrlWithBase(path, SHIKIMORI_BASE_URL)

fun normalizeCachedPosterUrl(url: String?, source: AnimeSource): String? {
    val raw = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return if (source == AnimeSource.Shikimori || raw.contains("shikimori")) {
        normalizeShikimoriUrl(raw)
    } else {
        normalizeAniLibertyUrl(raw)
    }
}

fun mapShikimoriKind(kind: String): String = when (kind) {
    "tv" -> "ТВ"
    "movie" -> "Фильм"
    "ova" -> "OVA"
    "ona" -> "ONA"
    "special", "tv_special" -> "Спешл"
    "music" -> "Клип"
    else -> kind
}
