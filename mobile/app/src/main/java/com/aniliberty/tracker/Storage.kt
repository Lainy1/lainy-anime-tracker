package com.aniliberty.tracker

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

data class ShikimoriOAuthTokens(
    val clientId: String = "",
    val clientSecret: String = "",
    val redirectUri: String = "urn:ietf:wg:oauth:2.0:oob",
    val accessToken: String = "",
    val refreshToken: String = "",
    val expiresAtUnix: Long = 0L,
    val userId: Long = 0L,
    val nickname: String = ""
) {
    fun isConnected(): Boolean =
        accessToken.isNotBlank() && refreshToken.isNotBlank() && userId > 0L

    fun effectiveRedirectUri(): String =
        redirectUri.trim().ifEmpty { "urn:ietf:wg:oauth:2.0:oob" }
}

object Storage {
    private const val WATCHED_CACHE_FILE = "watched_cache.json"
    private const val SYNC_PREFS = "aniliberty_sync"
    private const val PLAYBACK_TIMECODE_PREFS = "aniliberty_playback_timecodes"
    private const val DEVICE_PREFS = "aniliberty_device"
    private const val SHIKIMORI_OAUTH_PREFS = "aniliberty_shikimori_oauth"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_TRUSTED_DEVICE_ID = "trusted_device_id"
    private const val KEY_TRUSTED_UNTIL = "trusted_until"
    private const val KEY_TRUSTED_UID = "trusted_uid"
    private const val KEY_TRUSTED_EMAIL = "trusted_email"
    private const val KEY_LOCAL_UPDATED_AT = "local_updated_at"
    private const val KEY_LAST_SYNCED_AT = "last_synced_at"
    const val TRUSTED_DEVICE_TTL_SECS = 30L * 86_400L

    fun loadShikimoriOAuth(context: Context): ShikimoriOAuthTokens {
        return try {
            val prefs = context.getSharedPreferences(SHIKIMORI_OAUTH_PREFS, Context.MODE_PRIVATE)
            fun safeStr(k: String, def: String): String = try {
                prefs.getString(k, def) ?: def
            } catch (_: Throwable) {
                prefs.edit().remove(k).apply()
                def
            }
            fun safeLong(k: String, def: Long): Long = try {
                prefs.getLong(k, def)
            } catch (_: Throwable) {
                prefs.edit().remove(k).apply()
                def
            }
            ShikimoriOAuthTokens(
                clientId = safeStr("client_id", ""),
                clientSecret = safeStr("client_secret", ""),
                redirectUri = safeStr("redirect_uri", "urn:ietf:wg:oauth:2.0:oob"),
                accessToken = safeStr("shikimori_access_token", ""),
                refreshToken = safeStr("shikimori_refresh_token", ""),
                expiresAtUnix = safeLong("expires_at_unix", 0L),
                userId = safeLong("user_id", 0L),
                nickname = safeStr("nickname", "")
            )
        } catch (_: Throwable) {
            try {
                context.getSharedPreferences(SHIKIMORI_OAUTH_PREFS, Context.MODE_PRIVATE).edit().clear().apply()
            } catch (_: Throwable) {}
            ShikimoriOAuthTokens()
        }
    }

    fun saveShikimoriOAuth(context: Context, tokens: ShikimoriOAuthTokens) {
        context.getSharedPreferences(SHIKIMORI_OAUTH_PREFS, Context.MODE_PRIVATE).edit()
            .putString("client_id", tokens.clientId.trim())
            .putString("client_secret", tokens.clientSecret.trim())
            .putString("redirect_uri", tokens.effectiveRedirectUri())
            .putString("shikimori_access_token", tokens.accessToken.trim())
            .putString("shikimori_refresh_token", tokens.refreshToken.trim())
            .putLong("expires_at_unix", tokens.expiresAtUnix)
            .putLong("user_id", tokens.userId)
            .putString("nickname", tokens.nickname.trim())
            .apply()
    }

    fun clearShikimoriOAuth(context: Context) {
        val existing = loadShikimoriOAuth(context)
        saveShikimoriOAuth(
            context,
            existing.copy(
                accessToken = "",
                refreshToken = "",
                expiresAtUnix = 0L,
                userId = 0L,
                nickname = ""
            )
        )
    }

    fun getOrCreateDeviceId(context: Context): String {
        return try {
            val prefs = context.getSharedPreferences(DEVICE_PREFS, Context.MODE_PRIVATE)
            val existing = try {
                prefs.getString(KEY_DEVICE_ID, null)?.trim()
            } catch (_: Throwable) {
                prefs.edit().remove(KEY_DEVICE_ID).apply()
                null
            }
            if (!existing.isNullOrEmpty() && existing.length >= 8) {
                return existing
            }
            val created = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_DEVICE_ID, created).apply()
            created
        } catch (_: Throwable) {
            UUID.randomUUID().toString()
        }
    }

    fun getDeviceName(): String {
        val manufacturer = (Build.MANUFACTURER ?: "").trim()
        val model = (Build.MODEL ?: "").trim()
        val label = when {
            manufacturer.isEmpty() && model.isEmpty() -> "Android"
            model.lowercase().startsWith(manufacturer.lowercase()) -> "Android ($model)"
            else -> "Android ($manufacturer $model)"
        }
        return label.replace(Regex("\\s+"), " ").trim()
    }

    fun isDeviceLocallyTrusted(
        context: Context,
        deviceId: String,
        uid: String,
        email: String,
        nowUnix: Long = nowUnix()
    ): Boolean {
        return try {
            val prefs = context.getSharedPreferences(DEVICE_PREFS, Context.MODE_PRIVATE)
            val savedId = prefs.getString(KEY_TRUSTED_DEVICE_ID, "")?.trim().orEmpty()
            val trustedUntil = prefs.getLong(KEY_TRUSTED_UNTIL, 0L)
            val savedUid = prefs.getString(KEY_TRUSTED_UID, "")?.trim().orEmpty()
            val savedEmail = prefs.getString(KEY_TRUSTED_EMAIL, "")?.trim().orEmpty()
            if (savedId.isEmpty() || savedId != deviceId.trim()) return false
            if (trustedUntil <= nowUnix) return false
            val uidOk = savedUid.isEmpty() || uid.trim().isEmpty() || savedUid == uid.trim()
            val emailOk = savedEmail.isEmpty() || email.trim().isEmpty() || savedEmail.equals(email.trim(), ignoreCase = true)
            uidOk && emailOk
        } catch (_: Throwable) {
            false
        }
    }

    fun saveTrustedDevice(
        context: Context,
        deviceId: String,
        uid: String,
        email: String,
        nowUnix: Long = nowUnix()
    ): Long {
        val trustedUntil = nowUnix + TRUSTED_DEVICE_TTL_SECS
        try {
            context.getSharedPreferences(DEVICE_PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_TRUSTED_DEVICE_ID, deviceId.trim())
                .putLong(KEY_TRUSTED_UNTIL, trustedUntil)
                .putString(KEY_TRUSTED_UID, uid.trim())
                .putString(KEY_TRUSTED_EMAIL, email.trim().lowercase())
                .apply()
        } catch (_: Throwable) {
        }
        return trustedUntil
    }

    private fun cacheFile(context: Context): File = File(context.filesDir, WATCHED_CACHE_FILE)

    fun loadLocalUpdatedAt(context: Context): Long {
        return try {
            val prefs = context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
            try {
                prefs.getLong(KEY_LOCAL_UPDATED_AT, 0L)
            } catch (_: Throwable) {
                prefs.edit().remove(KEY_LOCAL_UPDATED_AT).apply()
                0L
            }
        } catch (_: Throwable) {
            0L
        }
    }

    fun saveSyncMeta(context: Context, localUpdatedAt: Long, lastSyncedAt: Long) {
        context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_LOCAL_UPDATED_AT, localUpdatedAt)
            .putLong(KEY_LAST_SYNCED_AT, lastSyncedAt)
            .apply()
    }

    fun clearSyncMeta(context: Context) {
        context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }

    data class LocalPlaybackTimecode(
        val episode: Int,
        val sec: Int,
        val durationSec: Int,
        val updatedAt: Long
    )

    fun playbackTimecodeKey(
        id: Long,
        source: AnimeSource,
        shikimoriId: Long?,
        title: String
    ): String {
        val sh = shikimoriId?.takeIf { it > 0L }
            ?: if (source == AnimeSource.Shikimori && id > 0L) id else null
        return when {
            sh != null -> "sh:$sh"
            id > 0L -> "${source.jsonValue}:$id"
            else -> "t:${normalizeTitleKey(title)}"
        }
    }

    fun saveLocalPlaybackTimecode(
        context: Context,
        key: String,
        episode: Int,
        sec: Int,
        durationSec: Int,
        updatedAt: Long = nowUnix()
    ) {
        if (key.isBlank() || episode <= 0) return
        try {
            val safeSec = sec.coerceAtLeast(0)
            val safeDur = durationSec.coerceAtLeast(0)
            val safeTs = if (updatedAt > 0L) updatedAt else nowUnix()
            context.getSharedPreferences(PLAYBACK_TIMECODE_PREFS, Context.MODE_PRIVATE).edit()
                .putString(key, "$episode|$safeSec|$safeDur|$safeTs")
                .apply()
        } catch (_: Throwable) {
        }
    }

    fun loadLocalPlaybackTimecode(context: Context, key: String): LocalPlaybackTimecode? {
        if (key.isBlank()) return null
        return try {
            val raw = context.getSharedPreferences(PLAYBACK_TIMECODE_PREFS, Context.MODE_PRIVATE)
                .getString(key, null) ?: return null
            val parts = raw.split('|')
            if (parts.size < 4) return null
            val ep = parts[0].toIntOrNull()?.takeIf { it > 0 } ?: return null
            val sec = parts[1].toIntOrNull()?.coerceAtLeast(0) ?: 0
            val dur = parts[2].toIntOrNull()?.coerceAtLeast(0) ?: 0
            val ts = parts[3].toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            LocalPlaybackTimecode(ep, sec, dur, ts)
        } catch (_: Throwable) {
            null
        }
    }

    fun applyLocalPlaybackTimecodes(context: Context, entries: MutableList<WatchedEntry>) {
        if (entries.isEmpty()) return
        for (i in entries.indices) {
            val e = entries[i]
            val key = playbackTimecodeKey(e.id, e.source, e.shikimoriId, e.title)
            val titleKey = "t:${normalizeTitleKey(e.title)}"
            val local = loadLocalPlaybackTimecode(context, key)
                ?: (if (titleKey != key) loadLocalPlaybackTimecode(context, titleKey) else null)
                ?: continue
            if (local.updatedAt > e.lastWatchedAt ||
                (local.updatedAt == e.lastWatchedAt && local.episode == e.currentEpisode && local.sec > e.effectivePositionSec())
            ) {
                entries[i] = e.copy(
                    currentEpisode = local.episode,
                    timestampSec = local.sec,
                    lastPositionSec = local.sec,
                    durationSec = if (local.durationSec > 0) local.durationSec else e.durationSec,
                    lastWatchedAt = maxOf(e.lastWatchedAt, local.updatedAt)
                )
            }
        }
    }

    fun clearLocalPlaybackTimecodes(context: Context) {
        try {
            context.getSharedPreferences(PLAYBACK_TIMECODE_PREFS, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .apply()
        } catch (_: Throwable) {
        }
    }

    fun loadWatched(context: Context): MutableList<WatchedEntry> {
        return try {
            val file = cacheFile(context)
            if (!file.exists()) return mutableListOf()
            val raw = file.readText(Charsets.UTF_8)
            val list = sanitizeAndDedupWatched(WatchedEntry.listFromJsonString(raw))
            applyLocalPlaybackTimecodes(context, list)
            list
        } catch (_: Throwable) {
            clearWatchedCache(context)
            mutableListOf()
        }
    }

    fun saveWatched(context: Context, entries: List<WatchedEntry>) {
        try {
            cacheFile(context).writeText(WatchedEntry.listToJsonString(entries), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    fun clearWatchedCache(context: Context) {
        try {
            cacheFile(context).delete()
        } catch (_: Exception) {
        }
        clearLocalPlaybackTimecodes(context)
    }

    fun normalizeTitleKey(title: String): String {
        return title.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ").lowercase().replace('ё', 'е')
    }

    private fun mergeWatchedEntry(target: WatchedEntry, dup: WatchedEntry): WatchedEntry {
        val nextId = if (target.id == 0L && dup.id > 0L) dup.id else target.id
        val nextSource = if (target.id == 0L && dup.id > 0L) dup.source else target.source
        val nextShId = target.shikimoriId?.takeIf { it > 0L } ?: dup.shikimoriId?.takeIf { it > 0L }
        val nextEng = target.englishTitle?.takeIf { it.isNotBlank() } ?: dup.englishTitle?.takeIf { it.isNotBlank() }
        val nextYear = target.year ?: dup.year
        val nextType = target.releaseType ?: dup.releaseType
        val nextEpTotal = target.episodesTotal ?: dup.episodesTotal
        val nextAge = target.ageRating ?: dup.ageRating
        val nextPoster = target.posterUrl?.takeIf { it.isNotBlank() } ?: dup.posterUrl?.takeIf { it.isNotBlank() }
        val nextThumb = target.thumbUrl?.takeIf { it.isNotBlank() } ?: dup.thumbUrl?.takeIf { it.isNotBlank() }
        val nextGenres = if (target.genres.isNotEmpty()) target.genres else dup.genres
        val nextStatus = if (target.status == STATUS_WATCHED && dup.status != STATUS_WATCHED) dup.status else target.status
        val targetPos = target.effectivePositionSec()
        val dupPos = dup.effectivePositionSec()
        val (nextEp, nextSec, nextDur) = when {
            dup.lastWatchedAt > target.lastWatchedAt && dup.currentEpisode > 0 ->
                Triple(dup.currentEpisode, dupPos, if (dup.durationSec > 0) dup.durationSec else target.durationSec)
            dup.currentEpisode > target.currentEpisode ->
                Triple(dup.currentEpisode, dupPos, if (dup.durationSec > 0) dup.durationSec else target.durationSec)
            dup.currentEpisode == target.currentEpisode && dupPos > targetPos ->
                Triple(target.currentEpisode, dupPos, if (dup.durationSec > 0) dup.durationSec else target.durationSec)
            else ->
                Triple(target.currentEpisode, targetPos, if (target.durationSec > 0) target.durationSec else dup.durationSec)
        }
        val nextLastWatchedAt = maxOf(target.lastWatchedAt, dup.lastWatchedAt)
        val nextRating = if (target.rating in 1..10) target.rating else dup.rating
        val nextNote = target.note.takeIf { it.isNotBlank() } ?: dup.note
        val nextDub = target.preferredDub.takeIf { it.isNotBlank() } ?: dup.preferredDub
        return target.copy(
            id = nextId,
            source = nextSource,
            englishTitle = nextEng,
            year = nextYear,
            releaseType = nextType,
            episodesTotal = nextEpTotal,
            ageRating = nextAge,
            description = null,
            posterUrl = nextPoster,
            thumbUrl = nextThumb,
            shikimoriId = nextShId,
            genres = nextGenres,
            status = nextStatus,
            currentEpisode = nextEp,
            timestampSec = nextSec,
            lastPositionSec = nextSec,
            durationSec = nextDur,
            lastWatchedAt = nextLastWatchedAt,
            rating = nextRating,
            note = nextNote,
            preferredDub = nextDub,
            totalEpisodes = maxOf(target.totalEpisodes, dup.totalEpisodes),
            knownReleasedEpisodes = maxOf(target.knownReleasedEpisodes, dup.knownReleasedEpisodes),
            hasNewEpisode = target.hasNewEpisode || dup.hasNewEpisode,
            watchedEpisodes = (target.watchedEpisodes + dup.watchedEpisodes).distinct().sorted()
        )
    }

    fun sanitizeAndDedupWatched(entries: List<WatchedEntry>): MutableList<WatchedEntry> {
        val result = ArrayList<WatchedEntry>(entries.size)
        val byShId = HashMap<Long, Int>()
        val byTitle = HashMap<String, Int>()

        for (raw in entries) {
            val cleanTitle = raw.title.trim()
            if (cleanTitle.isEmpty()) continue
            val normStatus = normalizeStatus(raw.status)
            val shId = raw.shikimoriId?.takeIf { it > 0L }
                ?: if (raw.source == AnimeSource.Shikimori && raw.id > 0L) raw.id else null
            val entry = raw.copy(
                title = cleanTitle,
                status = normStatus,
                shikimoriId = shId,
                description = null
            )
            val titleKey = normalizeTitleKey(cleanTitle)
            val existingIdx = shId?.let { byShId[it] } ?: byTitle[titleKey]
            if (existingIdx != null) {
                val merged = mergeWatchedEntry(result[existingIdx], entry)
                result[existingIdx] = merged
                merged.shikimoriId?.takeIf { it > 0L }?.let { byShId.putIfAbsent(it, existingIdx) }
                byTitle.putIfAbsent(titleKey, existingIdx)
            } else {
                val idx = result.size
                shId?.let { byShId[it] = idx }
                byTitle[titleKey] = idx
                result.add(entry)
            }
        }
        return result
    }

    fun buildExportTxt(entries: List<WatchedEntry>): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm 'UTC'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val dateStr = sdf.format(Date())

        val sb = StringBuilder()
        sb.append("Список аниме (Lainy Anime Tracker)\r\n")
        sb.append("Дата выгрузки: ").append(dateStr).append("\r\n")
        sb.append("Всего тайтлов: ").append(entries.size).append("\r\n\r\n")

        val sections = listOf(
            STATUS_WATCHING to "[Смотрю]",
            STATUS_PLANNED to "[В планах]",
            STATUS_WATCHED to "[Просмотрено]",
            STATUS_DROPPED to "[Брошено]"
        )

        for ((statusKey, header) in sections) {
            val sectionEntries = entries.filter { normalizeStatus(it.status) == statusKey }
            if (sectionEntries.isEmpty()) continue
            val groups = FranchiseGrouping.groupWatched(sectionEntries)
            sb.append(header).append("\r\n")
            for ((idx, group) in groups.withIndex()) {
                if (group.items.size == 1) {
                    sb.append(idx + 1).append(". ").append(group.items[0].second.title).append("\r\n")
                } else {
                    sb.append(idx + 1).append(". ").append(group.title).append(" (").append(group.items.size).append(")\r\n")
                    for ((_, entry) in group.items) {
                        sb.append("   • ").append(entry.title).append("\r\n")
                    }
                }
            }
            sb.append("\r\n")
        }
        return sb.toString()
    }

    private fun isServiceOrSeparatorLine(trimmed: String): Boolean {
        if (trimmed.isEmpty()) return true
        if (trimmed.all { it == '-' || it == '=' || it == '_' || it == '─' || it == '═' }) {
            return true
        }
        val lower = trimmed.lowercase()
        return lower.startsWith("список просмотренн")
            || lower.startsWith("список аниме")
            || lower == "дата"
            || lower.startsWith("дата ")
            || lower.startsWith("дата:")
            || lower.startsWith("дата\t")
            || lower.startsWith("всего категорий")
            || lower.startsWith("всего тайтлов")
            || lower.startsWith("всего аниме")
            || lower.startsWith("экспортировано")
    }

    private fun parseStatusSectionTag(trimmed: String): String? = when (trimmed.trim().lowercase()) {
        "[смотрю]" -> STATUS_WATCHING
        "[в планах]" -> STATUS_PLANNED
        "[просмотрено]" -> STATUS_WATCHED
        "[брошено]" -> STATUS_DROPPED
        else -> null
    }

    private fun cleanTitlePrefixes(line: String): String {
        var s = line.trim()
        val markers = charArrayOf('▶', '▼', '▸', '▾', '•')
        val bullets = listOf("- ", "* ", "— ", "– ", "-\t", "*\t", "—\t", "–\t")

        while (true) {
            val prev = s
            s = s.trimStart()

            for (m in markers) {
                if (s.startsWith(m)) {
                    s = s.substring(1).trimStart()
                }
            }

            for (b in bullets) {
                if (s.startsWith(b)) {
                    s = s.substring(b.length).trimStart()
                }
            }

            val digitLen = s.takeWhile { it in '0'..'9' }.length
            if (digitLen > 0 && digitLen < s.length) {
                val nextCh = s[digitLen]
                if (nextCh == '.' || nextCh == ')') {
                    val rest = s.substring(digitLen + 1)
                    if (rest.isEmpty() || rest[0].isWhitespace()) {
                        s = rest.trimStart()
                    }
                }
            }

            if (s == prev) break
        }

        return s.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
    }

    private fun endsWithCountParens(title: String): Boolean {
        val trimmed = title.trimEnd()
        if (!trimmed.endsWith(')')) return false
        val openIdx = trimmed.lastIndexOf('(')
        if (openIdx < 0) return false
        val inner = trimmed.substring(openIdx + 1, trimmed.length - 1).trim()
        return inner.isNotEmpty() && inner.all { it in '0'..'9' }
    }

    fun parseWatchedTxtWithStatus(content: String): List<Pair<String, String>> {
        val cleanContent = if (content.startsWith('\uFEFF')) content.substring(1) else content
        val meaningful = ArrayList<Pair<Int, String>>()

        for (rawLine in cleanContent.lines()) {
            val trimmed = rawLine.trim()
            if (!isServiceOrSeparatorLine(trimmed)) {
                val indent = rawLine.length - rawLine.trimStart().length
                meaningful.add(indent to trimmed)
            }
        }

        var currentStatus = STATUS_WATCHED
        val items = ArrayList<Pair<String, String>>()
        for (i in meaningful.indices) {
            val (indent, trimmed) = meaningful[i]
            val tagStatus = parseStatusSectionTag(trimmed)
            if (tagStatus != null) {
                currentStatus = tagStatus
                continue
            }
            val cleaned = cleanTitlePrefixes(trimmed)
            if (cleaned.isEmpty()) continue

            val hasIndentedChildren = i + 1 < meaningful.size &&
                parseStatusSectionTag(meaningful[i + 1].second) == null &&
                meaningful[i + 1].first > indent
            if (endsWithCountParens(cleaned) && hasIndentedChildren) {
                continue
            }
            items.add(cleaned to currentStatus)
        }
        return items
    }

    fun parseWatchedTxt(content: String): List<String> =
        parseWatchedTxtWithStatus(content).map { it.first }

    fun importWatchedTxt(content: String, existing: MutableList<WatchedEntry>): Int {
        val deduped = sanitizeAndDedupWatched(existing)
        existing.clear()
        existing.addAll(deduped)

        val parsedItems = parseWatchedTxtWithStatus(content)
        val seen = existing.map { normalizeTitleKey(it.title) }.toHashSet()
        var added = 0

        for ((title, status) in parsedItems) {
            val key = normalizeTitleKey(title)
            if (key.isEmpty() || !seen.add(key)) continue
            existing.add(
                WatchedEntry(
                    id = 0L,
                    source = AnimeSource.AniLiberty,
                    title = title,
                    status = normalizeStatus(status)
                )
            )
            added++
        }
        return added
    }

    fun todayYmdUtc(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return sdf.format(Date())
    }

    fun buildExportJson(entries: List<WatchedEntry>): String {
        val arr = JSONArray()
        for (e in entries) arr.put(e.toJson())
        return arr.toString(2)
    }

    fun importWatchedJson(content: String, existing: MutableList<WatchedEntry>): Pair<Int, Int> {
        val clean = (if (content.startsWith('\uFEFF')) content.substring(1) else content).trim()
        if (clean.isEmpty()) throw IllegalArgumentException("Файл резервной копии пуст")

        val arr = if (clean.startsWith("[")) {
            JSONArray(clean)
        } else {
            val obj = JSONObject(clean)
            obj.optJSONArray("entries") ?: obj.optJSONArray("watched")
                ?: throw IllegalArgumentException("Некорректный формат JSON")
        }

        val deduped = sanitizeAndDedupWatched(existing)
        existing.clear()
        existing.addAll(deduped)

        val byShId = HashMap<Long, Int>()
        val byTitle = HashMap<String, Int>()
        for ((idx, item) in existing.withIndex()) {
            item.shikimoriId?.takeIf { it > 0L }?.let { byShId.putIfAbsent(it, idx) }
            val k = normalizeTitleKey(item.title)
            if (k.isNotEmpty()) byTitle.putIfAbsent(k, idx)
        }

        var added = 0
        var updated = 0
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val raw = WatchedEntry.fromJson(obj)
            val cleanTitle = raw.title.trim()
            if (cleanTitle.isEmpty()) continue
            val shId = raw.shikimoriId?.takeIf { it > 0L }
                ?: if (raw.source == AnimeSource.Shikimori && raw.id > 0L) raw.id else null
            val imp = raw.copy(title = cleanTitle, status = normalizeStatus(raw.status), shikimoriId = shId)
            val titleKey = normalizeTitleKey(cleanTitle)

            val existingIdx = shId?.let { byShId[it] } ?: byTitle[titleKey]
            if (existingIdx != null) {
                val merged = mergeWatchedEntry(existing[existingIdx], imp)
                existing[existingIdx] = merged
                merged.shikimoriId?.takeIf { it > 0L }?.let { byShId.putIfAbsent(it, existingIdx) }
                if (titleKey.isNotEmpty()) byTitle.putIfAbsent(titleKey, existingIdx)
                updated++
            } else {
                val idx = existing.size
                shId?.let { byShId[it] = idx }
                if (titleKey.isNotEmpty()) byTitle[titleKey] = idx
                existing.add(imp)
                added++
            }
        }
        return added to updated
    }

    fun mergeShikimoriImport(
        imported: List<WatchedEntry>,
        existing: MutableList<WatchedEntry>
    ): Pair<Int, Int> {
        val deduped = sanitizeAndDedupWatched(existing)
        existing.clear()
        existing.addAll(deduped)

        val byShId = HashMap<Long, Int>()
        val byTitle = HashMap<String, Int>()
        for ((idx, item) in existing.withIndex()) {
            item.shikimoriId?.takeIf { it > 0L }?.let { byShId.putIfAbsent(it, idx) }
            val k = normalizeTitleKey(item.title)
            if (k.isNotEmpty()) byTitle.putIfAbsent(k, idx)
        }

        var added = 0
        var updated = 0
        for (raw in imported) {
            val cleanTitle = raw.title.trim()
            if (cleanTitle.isEmpty()) continue
            val shId = raw.shikimoriId?.takeIf { it > 0L }
            val imp = raw.copy(title = cleanTitle, status = normalizeStatus(raw.status), shikimoriId = shId)
            val titleKey = normalizeTitleKey(cleanTitle)

            val existingIdx = shId?.let { byShId[it] } ?: byTitle[titleKey]
            if (existingIdx != null) {
                val target = existing[existingIdx]
                val nextEp = maxOf(target.currentEpisode, imp.currentEpisode)
                val nextRating = if (imp.rating in 1..10) imp.rating else target.rating
                val nextShId = target.shikimoriId?.takeIf { it > 0L } ?: shId
                val updatedEntry = target.copy(
                    status = imp.status,
                    currentEpisode = nextEp,
                    rating = nextRating,
                    shikimoriId = nextShId,
                    posterUrl = target.posterUrl?.takeIf { it.isNotBlank() } ?: imp.posterUrl,
                    thumbUrl = target.thumbUrl?.takeIf { it.isNotBlank() } ?: imp.thumbUrl,
                    englishTitle = target.englishTitle?.takeIf { it.isNotBlank() } ?: imp.englishTitle,
                    year = target.year ?: imp.year,
                    releaseType = target.releaseType ?: imp.releaseType,
                    episodesTotal = target.episodesTotal ?: imp.episodesTotal,
                    totalEpisodes = maxOf(target.totalEpisodes, imp.totalEpisodes),
                    note = target.note.takeIf { it.isNotBlank() } ?: imp.note
                )
                existing[existingIdx] = updatedEntry
                nextShId?.let { byShId.putIfAbsent(it, existingIdx) }
                if (titleKey.isNotEmpty()) byTitle.putIfAbsent(titleKey, existingIdx)
                updated++
            } else {
                val idx = existing.size
                shId?.let { byShId[it] = idx }
                if (titleKey.isNotEmpty()) byTitle[titleKey] = idx
                existing.add(imp)
                added++
            }
        }
        return added to updated
    }
}
