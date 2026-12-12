package com.aniliberty.tracker

import org.json.JSONArray
import org.json.JSONObject

const val BASE_URL = "https://aniliberty.top"
const val SHIKIMORI_BASE_URL = "https://shikimori.one"

enum class AnimeSource(val jsonValue: String, val badge: String) {
    AniLiberty("AniLiberty", "AniLiberty"),
    Shikimori("Shikimori", "Shikimori");

    companion object {
        fun fromJson(value: String?): AnimeSource {
            return if (value == "Shikimori") Shikimori else AniLiberty
        }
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
    val genres: List<String> = emptyList()
) {
    fun displayTitle(): String {
        if (mainTitle.isNotBlank()) return mainTitle
        if (!englishTitle.isNullOrBlank()) return englishTitle
        return "Без названия"
    }

    fun effectiveShikimoriId(): Long? =
        shikimoriId?.takeIf { it > 0L } ?: if (source == AnimeSource.Shikimori && id > 0L) id else null

    fun toWatchedEntry(): WatchedEntry = WatchedEntry(
        id = id,
        source = source,
        title = displayTitle(),
        englishTitle = englishTitle,
        year = year,
        releaseType = releaseType,
        episodesTotal = episodesTotal,
        ageRating = ageRating,
        description = description,
        posterUrl = posterUrl,
        thumbUrl = thumbUrl,
        shikimoriId = effectiveShikimoriId(),
        genres = genres
    )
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
    val genres: List<String> = emptyList()
) {
    fun toAnimeRelease(): AnimeRelease = AnimeRelease(
        id = id,
        source = source,
        mainTitle = title,
        englishTitle = englishTitle,
        releaseType = releaseType,
        year = year,
        episodesTotal = episodesTotal,
        ageRating = ageRating,
        description = description,
        posterUrl = normalizeCachedPosterUrl(posterUrl, source),
        thumbUrl = normalizeCachedPosterUrl(thumbUrl, source),
        shikimoriId = shikimoriId?.takeIf { it > 0L } ?: if (source == AnimeSource.Shikimori && id > 0L) id else null,
        genres = genres
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("source", source.jsonValue)
        put("title", title)
        put("english_title", englishTitle ?: JSONObject.NULL)
        put("year", year ?: JSONObject.NULL)
        put("release_type", releaseType ?: JSONObject.NULL)
        put("episodes_total", episodesTotal ?: JSONObject.NULL)
        put("age_rating", ageRating ?: JSONObject.NULL)
        put("description", description ?: JSONObject.NULL)
        put("poster_url", posterUrl ?: JSONObject.NULL)
        put("thumb_url", thumbUrl ?: JSONObject.NULL)
        put("shikimori_id", shikimoriId ?: JSONObject.NULL)
        if (genres.isNotEmpty()) {
            put("genres", JSONArray(genres))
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
            return WatchedEntry(
                id = obj.optLong("id", 0L),
                source = AnimeSource.fromJson(obj.optStringOrNull("source")),
                title = obj.optString("title", ""),
                englishTitle = obj.optStringOrNull("english_title"),
                year = obj.optIntOrNull("year"),
                releaseType = obj.optStringOrNull("release_type"),
                episodesTotal = obj.optIntOrNull("episodes_total"),
                ageRating = obj.optStringOrNull("age_rating"),
                description = obj.optStringOrNull("description"),
                posterUrl = obj.optStringOrNull("poster_url"),
                thumbUrl = obj.optStringOrNull("thumb_url"),
                shikimoriId = shId,
                genres = genresList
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
    val hls1080: String? = null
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

fun normalizeShikimoriUrl(path: String): String {
    val fixed = path
        .replace("https://shikimori.io/", "$SHIKIMORI_BASE_URL/")
        .replace("http://shikimori.io/", "$SHIKIMORI_BASE_URL/")
    return when {
        fixed.startsWith("http://") || fixed.startsWith("https://") -> fixed
        fixed.startsWith("/") -> "$SHIKIMORI_BASE_URL$fixed"
        else -> "$SHIKIMORI_BASE_URL/$fixed"
    }
}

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
