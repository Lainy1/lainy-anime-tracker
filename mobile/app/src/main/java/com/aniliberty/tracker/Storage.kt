package com.aniliberty.tracker

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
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
    private const val DAILY_ANIME_FILE = "daily_anime.json"
    private const val DOWNLOADS_TESTERS_FILE = "downloads_testers.json"
    private const val APP_LOCAL_PREFS = "aniliberty_local_prefs"
    private const val KEY_AUTO_DELETE_WATCHED_DL = "auto_delete_watched_downloads"
    private const val KEY_LOCAL_NOTIFY_NEW_EPS = "local_notify_new_episodes"
    private const val KEY_HIDE_COMPLETED_SEARCH = "hide_completed_in_search"
    private const val KEY_SEARCH_HISTORY = "search_history_json"
    const val SEARCH_HISTORY_MAX_ITEMS = 8
    private const val SYNC_PREFS = "aniliberty_sync"
    private const val PLAYBACK_TIMECODE_PREFS = "aniliberty_playback_timecodes"
    private const val PLAYER_SOURCE_PREFS = "aniliberty_player_sources"
    const val PLAYER_SOURCE_KODIK = "kodik"
    const val PLAYER_SOURCE_ANILIBRIA = "anilibria"
    private const val DEVICE_PREFS = "aniliberty_device"
    private const val SHIKIMORI_OAUTH_PREFS = "aniliberty_shikimori_oauth"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_TRUSTED_DEVICE_ID = "trusted_device_id"
    private const val KEY_TRUSTED_UNTIL = "trusted_until"
    private const val KEY_TRUSTED_UID = "trusted_uid"
    private const val KEY_TRUSTED_EMAIL = "trusted_email"
    private const val KEY_LOCAL_UPDATED_AT = "local_updated_at"
    private const val KEY_LAST_SYNCED_AT = "last_synced_at"
    private const val KEY_DAILY_ANIME_DIRTY = "daily_anime_dirty"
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
        updatedAt: Long = nowUnix(),
        allowZero: Boolean = false,
        syncCommit: Boolean = false
    ) {
        if (key.isBlank() || episode <= 0) return
        try {
            val safeSec = sec.coerceAtLeast(0)
            val existing = loadLocalPlaybackTimecode(context, key)
            if (safeSec <= 0 && !allowZero && existing != null && existing.sec > 0) {
                return
            }
            val safeDur = if (durationSec > 0) {
                durationSec
            } else if (existing != null && existing.episode == episode && existing.durationSec > 0) {
                existing.durationSec
            } else {
                0
            }
            val safeTs = if (updatedAt > 0L) normalizeTimestampSecs(updatedAt) else nowUnix()
            val editor = context.getSharedPreferences(PLAYBACK_TIMECODE_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(key, "$episode|$safeSec|$safeDur|$safeTs")
            if (syncCommit) {
                editor.commit()
            } else {
                editor.apply()
            }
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

    fun loadBestLocalPlaybackTimecode(
        context: Context,
        id: Long,
        source: AnimeSource,
        shikimoriId: Long?,
        title: String
    ): LocalPlaybackTimecode? {
        val candidates = ArrayList<String>(3)
        val primary = playbackTimecodeKey(id, source, shikimoriId, title)
        if (primary.isNotBlank()) candidates.add(primary)
        if (id > 0L) {
            val idKey = "${source.jsonValue}:$id"
            if (idKey != primary) candidates.add(idKey)
        }
        val titleKey = "t:${normalizeTitleKey(title)}"
        if (titleKey != "t:" && titleKey !in candidates) candidates.add(titleKey)

        var best: LocalPlaybackTimecode? = null
        for (k in candidates) {
            val tc = loadLocalPlaybackTimecode(context, k) ?: continue
            val cur = best
            if (cur == null ||
                normalizeTimestampSecs(tc.updatedAt) > normalizeTimestampSecs(cur.updatedAt) ||
                (normalizeTimestampSecs(tc.updatedAt) == normalizeTimestampSecs(cur.updatedAt) && tc.sec > cur.sec)
            ) {
                best = tc
            }
        }
        return best
    }

    fun syncLocalPlaybackTimecodesFromEntries(context: Context, entries: List<WatchedEntry>) {
        if (entries.isEmpty()) return
        try {
            val prefs = context.getSharedPreferences(PLAYBACK_TIMECODE_PREFS, Context.MODE_PRIVATE)
            val editor = prefs.edit()
            var changed = false
            for (e in entries) {
                if (e.currentEpisode <= 0) continue
                val sec = e.effectivePositionSec()
                val entryTs = e.effectiveUpdatedAt()
                val keys = ArrayList<String>(3)
                val primary = playbackTimecodeKey(e.id, e.source, e.shikimoriId, e.title)
                if (primary.isNotBlank()) keys.add(primary)
                if (e.id > 0L) {
                    val idKey = "${e.source.jsonValue}:${e.id}"
                    if (idKey != primary) keys.add(idKey)
                }
                val titleKey = "t:${normalizeTitleKey(e.title)}"
                if (titleKey != "t:" && titleKey !in keys) keys.add(titleKey)

                for (key in keys) {
                    val existing = loadLocalPlaybackTimecode(context, key)
                    val shouldWrite = if (existing == null) {
                        sec > 0 || entryTs > 0L
                    } else {
                        val prevTs = normalizeTimestampSecs(existing.updatedAt)
                        val zeroBlocked = existing.sec > 0 && sec <= 0 &&
                            !isLegitimateZeroOverride(e.currentEpisode, e.status, e.watchedEpisodes, existing.episode)
                        when {
                            zeroBlocked -> false
                            entryTs > prevTs -> true
                            entryTs == prevTs -> e.currentEpisode > existing.episode ||
                                (e.currentEpisode == existing.episode && sec > existing.sec)
                            else -> existing.sec <= 0 && sec > 0
                        }
                    }
                    if (shouldWrite) {
                        val effDur = if (e.durationSec > 0) e.durationSec else (existing?.durationSec ?: 0)
                        editor.putString(key, "${e.currentEpisode}|$sec|$effDur|$entryTs")
                        changed = true
                    }
                }
            }
            if (changed) {
                editor.apply()
            }
        } catch (_: Throwable) {
        }
    }

    fun applyLocalPlaybackTimecodes(context: Context, entries: MutableList<WatchedEntry>) {
        if (entries.isEmpty()) return
        for (i in entries.indices) {
            val e = entries[i]
            val local = loadBestLocalPlaybackTimecode(context, e.id, e.source, e.shikimoriId, e.title)
                ?: continue
            if (local.episode <= 0) continue
            val existingPos = e.effectivePositionSec()
            val existingTs = e.effectiveUpdatedAt()
            val localTs = normalizeTimestampSecs(local.updatedAt)
            if (existingPos > 0 && local.sec <= 0) continue
            val shouldApply = when {
                localTs > existingTs -> true
                localTs == existingTs -> local.episode > e.currentEpisode ||
                    (local.episode == e.currentEpisode && local.sec > existingPos)
                else -> existingPos <= 0 && local.sec > 0 &&
                    !isLegitimateZeroOverride(e.currentEpisode, e.status, e.watchedEpisodes, local.episode)
            }
            if (shouldApply) {
                entries[i] = e.copy(
                    currentEpisode = local.episode,
                    timestampSec = local.sec,
                    lastPositionSec = local.sec,
                    durationSec = if (local.durationSec > 0) local.durationSec else e.durationSec,
                    lastWatchedAt = maxOf(e.lastWatchedAt, localTs),
                    updatedAt = maxOf(existingTs, localTs)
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

    data class LocalPlayerSource(
        val source: String,
        val preferredDub: String = "",
        val translationId: String = "",
        val updatedAt: Long = 0L
    )

    fun normalizePlayerSource(raw: String?): String? = when (raw?.trim()?.lowercase()) {
        "kodik" -> PLAYER_SOURCE_KODIK
        "anilibria", "aniliberty", "al" -> PLAYER_SOURCE_ANILIBRIA
        else -> null
    }

    fun isAniLibriaDubLabel(dub: String?): Boolean {
        val p = dub?.trim()?.lowercase().orEmpty()
        return p.isNotEmpty() && (p.contains("anilibria") || p.contains("aniliberty")) && !p.contains("kodik")
    }

    fun isGenericKodikDubLabel(dub: String?): Boolean {
        val p = dub?.trim()?.lowercase().orEmpty()
        return p.isEmpty() || p == "kodik" || p == "kodik (все озвучки)"
    }

    data class LocalPlayerSourceMatch(
        val entry: LocalPlayerSource,
        val matchedKey: String
    )

    private fun playerSourceKeyPriority(key: String): Int = when {
        key.startsWith("sh:") -> 0
        key.startsWith("t:") -> 2
        else -> 1
    }

    fun prioritizePlayerSourceKeys(rawKeys: List<String>): List<String> {
        val shKeys = ArrayList<String>(2)
        val idKeys = ArrayList<String>(2)
        val titleKeys = ArrayList<String>(3)
        for (raw in rawKeys) {
            val k = raw.trim()
            if (k.isEmpty() || k == "sh:" || k == "t:") continue
            val bucket = when (playerSourceKeyPriority(k)) {
                0 -> shKeys
                1 -> idKeys
                else -> titleKeys
            }
            if (k !in bucket) bucket.add(k)
        }
        val out = ArrayList<String>(shKeys.size + idKeys.size + titleKeys.size)
        out.addAll(shKeys)
        out.addAll(idKeys)
        out.addAll(titleKeys)
        return out
    }

    fun playerSourceKeys(
        id: Long,
        source: AnimeSource,
        shikimoriId: Long?,
        title: String
    ): List<String> {
        val keys = ArrayList<String>(3)
        val sh = shikimoriId?.takeIf { it > 0L }
            ?: if (source == AnimeSource.Shikimori && id > 0L) id else null
        if (sh != null) {
            keys.add("sh:$sh")
        }
        if (id > 0L) {
            val idKey = "${source.jsonValue}:$id"
            if (idKey !in keys) keys.add(idKey)
        }
        val normTitle = normalizeTitleKey(title)
        if (normTitle.isNotEmpty()) {
            val titleKey = "t:$normTitle"
            if (titleKey !in keys) keys.add(titleKey)
        }
        return prioritizePlayerSourceKeys(keys)
    }

    fun saveLocalPlayerSource(
        context: Context,
        keys: List<String>,
        playerSource: String?,
        preferredDub: String?,
        translationId: String?,
        updatedAt: Long = nowUnix()
    ) {
        val normSrc = normalizePlayerSource(playerSource) ?: return
        val orderedKeys = prioritizePlayerSourceKeys(keys)
        if (orderedKeys.isEmpty()) return
        val cleanDub = if (normSrc == PLAYER_SOURCE_KODIK) {
            val rawDub = preferredDub?.trim().orEmpty()
            if (isGenericKodikDubLabel(rawDub)) "" else rawDub
        } else {
            preferredDub?.trim().orEmpty()
        }
        val cleanTrId = if (normSrc == PLAYER_SOURCE_KODIK) {
            translationId?.trim().orEmpty()
        } else {
            ""
        }
        val safeTs = if (updatedAt > 0L) normalizeTimestampSecs(updatedAt) else nowUnix()
        try {
            val payload = JSONObject().apply {
                put("source", normSrc)
                put("preferred_dub", cleanDub)
                put("translation_id", cleanTrId)
                put("updated_at", safeTs)
            }.toString()
            val editor = context.getSharedPreferences(PLAYER_SOURCE_PREFS, Context.MODE_PRIVATE).edit()
            for (k in orderedKeys) {
                editor.putString(k, payload)
            }
            editor.apply()
        } catch (_: Throwable) {
        }
    }

    fun loadBestLocalPlayerSourceWithKey(
        context: Context,
        keys: List<String>
    ): LocalPlayerSourceMatch? {
        val orderedKeys = prioritizePlayerSourceKeys(keys)
        if (orderedKeys.isEmpty()) return null
        return try {
            val prefs = context.getSharedPreferences(PLAYER_SOURCE_PREFS, Context.MODE_PRIVATE)
            var best: LocalPlayerSourceMatch? = null
            for (k in orderedKeys) {
                val raw = prefs.getString(k, null) ?: continue
                val obj = try {
                    JSONObject(raw)
                } catch (_: Throwable) {
                    continue
                }
                val normSrc = normalizePlayerSource(obj.optString("source", "")) ?: continue
                val cand = LocalPlayerSource(
                    source = normSrc,
                    preferredDub = obj.optString("preferred_dub", "").trim(),
                    translationId = obj.optString("translation_id", "").trim(),
                    updatedAt = obj.optLong("updated_at", 0L).coerceAtLeast(0L)
                )
                val curMatch = best
                val replace = if (curMatch == null) {
                    true
                } else {
                    val cur = curMatch.entry
                    when {
                        normalizeTimestampSecs(cand.updatedAt) != normalizeTimestampSecs(cur.updatedAt) ->
                            normalizeTimestampSecs(cand.updatedAt) > normalizeTimestampSecs(cur.updatedAt)
                        cand.source == cur.source ->
                            (cand.translationId.isNotEmpty() && cur.translationId.isEmpty()) ||
                                (cand.preferredDub.isNotEmpty() && cur.preferredDub.isEmpty())
                        else -> false
                    }
                }
                if (replace) {
                    best = LocalPlayerSourceMatch(entry = cand, matchedKey = k)
                }
            }
            best
        } catch (_: Throwable) {
            null
        }
    }

    fun loadBestLocalPlayerSource(
        context: Context,
        keys: List<String>
    ): LocalPlayerSource? = loadBestLocalPlayerSourceWithKey(context, keys)?.entry

    fun syncLocalPlayerSourcesFromEntries(context: Context, entries: List<WatchedEntry>) {
        if (entries.isEmpty()) return
        try {
            val prefs = context.getSharedPreferences(PLAYER_SOURCE_PREFS, Context.MODE_PRIVATE)
            val editor = prefs.edit()
            var changed = false
            for (e in entries) {
                val explicitSrc = normalizePlayerSource(e.playerSource)
                val rawDub = e.preferredDub.trim()
                val rawTrId = e.translationId.trim()
                val normSrc = when {
                    explicitSrc != null -> explicitSrc
                    rawTrId.isNotEmpty() -> PLAYER_SOURCE_KODIK
                    rawDub.isNotEmpty() && !isGenericKodikDubLabel(rawDub) ->
                        if (isAniLibriaDubLabel(rawDub)) PLAYER_SOURCE_ANILIBRIA else PLAYER_SOURCE_KODIK
                    else -> continue
                }
                val cleanDub = if (normSrc == PLAYER_SOURCE_KODIK) {
                    if (isGenericKodikDubLabel(rawDub)) "" else rawDub
                } else {
                    rawDub
                }
                val cleanTrId = if (normSrc == PLAYER_SOURCE_KODIK) rawTrId else ""
                if (explicitSrc == null && cleanDub.isEmpty() && cleanTrId.isEmpty()) continue

                val rawKeys = ArrayList<String>(4)
                rawKeys.addAll(playerSourceKeys(e.id, e.source, e.shikimoriId, e.title))
                val eng = e.englishTitle?.trim().orEmpty()
                if (eng.isNotEmpty()) {
                    val normEng = normalizeTitleKey(eng)
                    if (normEng.isNotEmpty()) rawKeys.add("t:$normEng")
                }
                val orderedKeys = prioritizePlayerSourceKeys(rawKeys)
                if (orderedKeys.isEmpty()) continue
                val entryTs = e.effectiveUpdatedAt()

                for (key in orderedKeys) {
                    val rawExisting = prefs.getString(key, null)
                    val prev = if (rawExisting != null) {
                        try {
                            val obj = JSONObject(rawExisting)
                            val pSrc = normalizePlayerSource(obj.optString("source", ""))
                            if (pSrc != null) {
                                LocalPlayerSource(
                                    source = pSrc,
                                    preferredDub = obj.optString("preferred_dub", "").trim(),
                                    translationId = obj.optString("translation_id", "").trim(),
                                    updatedAt = normalizeTimestampSecs(obj.optLong("updated_at", 0L).coerceAtLeast(0L))
                                )
                            } else null
                        } catch (_: Throwable) {
                            null
                        }
                    } else null

                    val next = when {
                        prev == null -> LocalPlayerSource(normSrc, cleanDub, cleanTrId, entryTs)
                        entryTs > prev.updatedAt -> {
                            val sameSrcAndDub = prev.source == normSrc &&
                                (cleanDub.isEmpty() || prev.preferredDub.trim().equals(cleanDub, ignoreCase = true))
                            val mergedDub = when {
                                cleanDub.isNotEmpty() -> cleanDub
                                prev.source == normSrc && cleanTrId.isEmpty() -> prev.preferredDub
                                else -> ""
                            }
                            val mergedTr = if (normSrc == PLAYER_SOURCE_KODIK) {
                                when {
                                    cleanTrId.isNotEmpty() -> cleanTrId
                                    sameSrcAndDub -> prev.translationId
                                    else -> ""
                                }
                            } else ""
                            val cand = LocalPlayerSource(normSrc, mergedDub, mergedTr, entryTs)
                            if (cand != prev) cand else null
                        }
                        entryTs == prev.updatedAt && prev.source == normSrc -> {
                            val mergedDub = cleanDub.ifEmpty { prev.preferredDub }
                            val mergedTr = if (normSrc == PLAYER_SOURCE_KODIK) {
                                cleanTrId.ifEmpty { prev.translationId }
                            } else ""
                            if (mergedDub != prev.preferredDub || mergedTr != prev.translationId) {
                                LocalPlayerSource(normSrc, mergedDub, mergedTr, entryTs)
                            } else null
                        }
                        entryTs == prev.updatedAt && prev.source != normSrc && explicitSrc != null -> {
                            LocalPlayerSource(normSrc, cleanDub, cleanTrId, entryTs)
                        }
                        else -> null
                    }
                    if (next != null) {
                        val payload = JSONObject().apply {
                            put("source", next.source)
                            put("preferred_dub", next.preferredDub)
                            put("translation_id", next.translationId)
                            put("updated_at", next.updatedAt)
                        }.toString()
                        editor.putString(key, payload)
                        changed = true
                    }
                }
            }
            if (changed) {
                editor.apply()
            }
        } catch (_: Throwable) {
        }
    }

    fun applyLocalPlayerSources(context: Context, entries: MutableList<WatchedEntry>) {
        if (entries.isEmpty()) return
        for (i in entries.indices) {
            val e = entries[i]
            val rawKeys = ArrayList(playerSourceKeys(e.id, e.source, e.shikimoriId, e.title))
            val normEng = e.englishTitle?.let { normalizeTitleKey(it) }.orEmpty()
            if (normEng.isNotEmpty()) rawKeys.add("t:$normEng")
            val found = loadBestLocalPlayerSource(context, rawKeys) ?: continue
            val local = found.copy(updatedAt = normalizeTimestampSecs(found.updatedAt))
            val entryTs = e.effectiveUpdatedAt()
            val entryHasRealDub = e.preferredDub.trim().isNotEmpty() && !isGenericKodikDubLabel(e.preferredDub)
            val localHasRealDub = local.preferredDub.isNotEmpty() && !isGenericKodikDubLabel(local.preferredDub)
            val shouldApply = local.updatedAt > entryTs ||
                (local.updatedAt == entryTs && local.source == PLAYER_SOURCE_KODIK &&
                    ((!entryHasRealDub && localHasRealDub) ||
                        (e.translationId.trim().isEmpty() && local.translationId.isNotEmpty())))
            if (shouldApply) {
                entries[i] = e.copy(
                    playerSource = local.source,
                    preferredDub = if (localHasRealDub || local.source == PLAYER_SOURCE_ANILIBRIA) local.preferredDub else e.preferredDub,
                    translationId = if (local.source == PLAYER_SOURCE_KODIK) {
                        local.translationId.ifEmpty { e.translationId }
                    } else {
                        ""
                    },
                    updatedAt = maxOf(entryTs, local.updatedAt)
                )
            }
        }
    }

    fun loadWatched(context: Context): MutableList<WatchedEntry> {
        return try {
            val file = cacheFile(context)
            if (!file.exists()) return mutableListOf()
            val raw = file.readText(Charsets.UTF_8)
            val list = sanitizeAndDedupWatched(WatchedEntry.listFromJsonString(raw))
            applyLocalPlaybackTimecodes(context, list)
            applyLocalPlayerSources(context, list)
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

    fun isLegitimateZeroOverride(
        newerEp: Int,
        newerStatus: String,
        newerWatchedEpisodes: List<Int>,
        olderEp: Int
    ): Boolean {
        val normStatus = normalizeStatus(newerStatus)
        return (newerEp > olderEp && (olderEp in newerWatchedEpisodes || normStatus == STATUS_WATCHED)) ||
            (normStatus == STATUS_WATCHED && newerEp > 0 && newerEp >= olderEp)
    }

    private fun fillMissingMetadata(base: WatchedEntry, other: WatchedEntry): WatchedEntry {
        val nextId = if (base.id == 0L && other.id > 0L) other.id else base.id
        val nextSource = if (base.id == 0L && other.id > 0L) other.source else base.source
        val nextShId = base.shikimoriId?.takeIf { it > 0L } ?: other.shikimoriId?.takeIf { it > 0L }
        val nextEng = base.englishTitle?.takeIf { it.isNotBlank() } ?: other.englishTitle?.takeIf { it.isNotBlank() }
        val nextYear = base.year ?: other.year
        val nextType = base.releaseType ?: other.releaseType
        val nextEpTotal = base.episodesTotal ?: other.episodesTotal
        val nextAge = base.ageRating ?: other.ageRating
        val nextPoster = base.posterUrl?.takeIf { it.isNotBlank() } ?: other.posterUrl?.takeIf { it.isNotBlank() }
        val nextThumb = base.thumbUrl?.takeIf { it.isNotBlank() } ?: other.thumbUrl?.takeIf { it.isNotBlank() }
        val nextGenres = if (base.genres.isNotEmpty()) base.genres else other.genres
        val nextDur = if (base.durationSec > 0) base.durationSec else other.durationSec
        val nextRating = if (base.rating in 1..10) base.rating else other.rating
        val nextNote = base.note.takeIf { it.isNotBlank() } ?: other.note
        val nextPlayerSource = base.playerSource.takeIf { it.isNotBlank() } ?: other.playerSource
        val nextDub = base.preferredDub.takeIf { it.isNotBlank() } ?: other.preferredDub
        val nextTrId = if (normalizePlayerSource(nextPlayerSource) == PLAYER_SOURCE_ANILIBRIA) {
            ""
        } else if (base.translationId.isNotBlank()) {
            base.translationId
        } else if (other.translationId.isNotBlank() &&
            (base.preferredDub.isBlank() || base.preferredDub.trim().equals(other.preferredDub.trim(), ignoreCase = true))
        ) {
            other.translationId
        } else {
            ""
        }
        val mergedWatched = (base.watchedEpisodes + other.watchedEpisodes).filter { it > 0 }.distinct().sorted()
        return base.copy(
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
            durationSec = nextDur,
            rating = nextRating,
            note = nextNote,
            preferredDub = nextDub,
            playerSource = nextPlayerSource,
            translationId = nextTrId,
            totalEpisodes = maxOf(base.totalEpisodes, other.totalEpisodes),
            knownReleasedEpisodes = maxOf(base.knownReleasedEpisodes, other.knownReleasedEpisodes),
            hasNewEpisode = base.hasNewEpisode || other.hasNewEpisode,
            watchedEpisodes = mergedWatched
        )
    }

    private fun mergeWatchedEntry(target: WatchedEntry, dup: WatchedEntry): WatchedEntry {
        val targetTs = target.effectiveUpdatedAt()
        val dupTs = dup.effectiveUpdatedAt()
        val targetPos = target.effectivePositionSec()
        val dupPos = dup.effectivePositionSec()

        val combined = when {
            dupTs > targetTs -> {
                val zeroBlocked = dupPos <= 0 && targetPos > 0 &&
                    !isLegitimateZeroOverride(dup.currentEpisode, dup.status, dup.watchedEpisodes, target.currentEpisode)
                val base = fillMissingMetadata(dup, target)
                if (zeroBlocked) {
                    base.copy(
                        currentEpisode = target.currentEpisode,
                        timestampSec = targetPos,
                        lastPositionSec = targetPos,
                        durationSec = if (target.durationSec > 0) target.durationSec else base.durationSec,
                        lastWatchedAt = maxOf(target.lastWatchedAt, dup.lastWatchedAt),
                        updatedAt = dupTs
                    )
                } else {
                    base.copy(
                        lastWatchedAt = maxOf(target.lastWatchedAt, dup.lastWatchedAt),
                        updatedAt = dupTs
                    )
                }
            }
            targetTs > dupTs -> {
                val rescueZero = targetPos <= 0 && dupPos > 0 &&
                    !isLegitimateZeroOverride(target.currentEpisode, target.status, target.watchedEpisodes, dup.currentEpisode)
                val base = fillMissingMetadata(target, dup)
                if (rescueZero) {
                    base.copy(
                        currentEpisode = dup.currentEpisode,
                        timestampSec = dupPos,
                        lastPositionSec = dupPos,
                        durationSec = if (dup.durationSec > 0) dup.durationSec else base.durationSec,
                        lastWatchedAt = maxOf(target.lastWatchedAt, dup.lastWatchedAt),
                        updatedAt = targetTs
                    )
                } else {
                    base.copy(
                        lastWatchedAt = maxOf(target.lastWatchedAt, dup.lastWatchedAt),
                        updatedAt = targetTs
                    )
                }
            }
            else -> {
                val nextStatus = if (target.status == STATUS_WATCHED && dup.status != STATUS_WATCHED) {
                    normalizeStatus(dup.status)
                } else {
                    normalizeStatus(target.status)
                }
                val (nextEp, nextSec, nextDur) = when {
                    dup.currentEpisode > target.currentEpisode &&
                        (dupPos > 0 || targetPos <= 0 || isLegitimateZeroOverride(dup.currentEpisode, dup.status, dup.watchedEpisodes, target.currentEpisode)) ->
                        Triple(dup.currentEpisode, dupPos, if (dup.durationSec > 0) dup.durationSec else target.durationSec)
                    dup.currentEpisode == target.currentEpisode && dupPos > targetPos ->
                        Triple(target.currentEpisode, dupPos, if (dup.durationSec > 0) dup.durationSec else target.durationSec)
                    targetPos <= 0 && dupPos > 0 &&
                        !isLegitimateZeroOverride(target.currentEpisode, target.status, target.watchedEpisodes, dup.currentEpisode) ->
                        Triple(dup.currentEpisode, dupPos, if (dup.durationSec > 0) dup.durationSec else target.durationSec)
                    else ->
                        Triple(target.currentEpisode, targetPos, if (target.durationSec > 0) target.durationSec else dup.durationSec)
                }
                fillMissingMetadata(target, dup).copy(
                    status = nextStatus,
                    currentEpisode = nextEp,
                    timestampSec = nextSec,
                    lastPositionSec = nextSec,
                    durationSec = nextDur,
                    lastWatchedAt = maxOf(target.lastWatchedAt, dup.lastWatchedAt),
                    updatedAt = maxOf(targetTs, dupTs)
                )
            }
        }
        val effPos = combined.effectivePositionSec()
        return combined.copy(timestampSec = effPos, lastPositionSec = effPos)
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
            val effPos = raw.effectivePositionSec()
            val effTs = raw.effectiveUpdatedAt()
            val entry = raw.copy(
                title = cleanTitle,
                status = normStatus,
                shikimoriId = shId,
                description = null,
                timestampSec = effPos,
                lastPositionSec = effPos,
                updatedAt = if (raw.updatedAt == 0L && effTs > 0L) effTs else raw.updatedAt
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

    data class SyncMergeResult(
        val entries: MutableList<WatchedEntry>,
        val mergedUpdatedAt: Long,
        val localChanged: Boolean,
        val cloudNeedsPush: Boolean,
        val logs: List<String>
    )

    private fun watchedEntryKey(entry: WatchedEntry): Pair<Long?, String> {
        val shId = entry.shikimoriId?.takeIf { it > 0L }
            ?: if (entry.source == AnimeSource.Shikimori && entry.id > 0L) entry.id else null
        return shId to normalizeTitleKey(entry.title)
    }

    private fun entriesCoreEqual(a: WatchedEntry, b: WatchedEntry): Boolean {
        return a.status == b.status &&
            a.currentEpisode == b.currentEpisode &&
            a.effectivePositionSec() == b.effectivePositionSec() &&
            a.durationSec == b.durationSec &&
            a.rating == b.rating &&
            a.note == b.note &&
            a.preferredDub == b.preferredDub &&
            a.playerSource == b.playerSource &&
            a.translationId == b.translationId &&
            a.watchedEpisodes == b.watchedEpisodes &&
            a.effectiveUpdatedAt() == b.effectiveUpdatedAt()
    }

    private fun listsCoreEqual(a: List<WatchedEntry>, b: List<WatchedEntry>): Boolean {
        if (a.size != b.size) return false
        val bBySh = HashMap<Long, Int>()
        val bByTitle = HashMap<String, Int>()
        for (i in b.indices) {
            val (sh, tk) = watchedEntryKey(b[i])
            if (sh != null) bBySh[sh] = i
            bByTitle[tk] = i
        }
        for (item in a) {
            val (sh, tk) = watchedEntryKey(item)
            val idx = sh?.let { bBySh[it] } ?: bByTitle[tk] ?: return false
            if (!entriesCoreEqual(item, b[idx])) return false
        }
        return true
    }

    private fun mergeSyncPair(
        op: String,
        local: WatchedEntry,
        cloud: WatchedEntry,
        localSnapTs: Long,
        cloudSnapTs: Long
    ): Pair<WatchedEntry, String?> {
        val lRawTs = local.effectiveUpdatedAt()
        val cRawTs = cloud.effectiveUpdatedAt()
        val lTs = if (lRawTs == 0L && cRawTs == 0L) localSnapTs else lRawTs
        val cTs = if (lRawTs == 0L && cRawTs == 0L) cloudSnapTs else cRawTs

        val lEp = local.currentEpisode
        val cEp = cloud.currentEpisode
        val lSec = local.effectivePositionSec()
        val cSec = cloud.effectivePositionSec()

        val (rawMerged, chosenLabel) = when {
            cTs > lTs -> {
                val zeroBlocked = cSec <= 0 && lSec > 0 &&
                    !isLegitimateZeroOverride(cEp, cloud.status, cloud.watchedEpisodes, lEp)
                val base = fillMissingMetadata(cloud, local)
                if (zeroBlocked) {
                    base.copy(
                        currentEpisode = lEp,
                        timestampSec = lSec,
                        lastPositionSec = lSec,
                        durationSec = if (local.durationSec > 0) local.durationSec else base.durationSec,
                        lastWatchedAt = maxOf(local.lastWatchedAt, cloud.lastWatchedAt),
                        updatedAt = maxOf(cTs, lTs)
                    ) to "local(zero_guard)"
                } else {
                    base.copy(
                        lastWatchedAt = maxOf(local.lastWatchedAt, cloud.lastWatchedAt),
                        updatedAt = maxOf(cTs, lTs)
                    ) to "cloud(newer)"
                }
            }
            lTs > cTs -> {
                val zeroBlocked = lSec <= 0 && cSec > 0 &&
                    !isLegitimateZeroOverride(lEp, local.status, local.watchedEpisodes, cEp)
                val base = fillMissingMetadata(local, cloud)
                if (zeroBlocked) {
                    base.copy(
                        currentEpisode = cEp,
                        timestampSec = cSec,
                        lastPositionSec = cSec,
                        durationSec = if (cloud.durationSec > 0) cloud.durationSec else base.durationSec,
                        lastWatchedAt = maxOf(local.lastWatchedAt, cloud.lastWatchedAt),
                        updatedAt = maxOf(lTs, cTs)
                    ) to "cloud(zero_guard)"
                } else {
                    base.copy(
                        lastWatchedAt = maxOf(local.lastWatchedAt, cloud.lastWatchedAt),
                        updatedAt = maxOf(lTs, cTs)
                    ) to "local(newer)"
                }
            }
            else -> {
                val pickCloud = when {
                    cSec > 0 && lSec <= 0 && !isLegitimateZeroOverride(lEp, local.status, local.watchedEpisodes, cEp) -> true
                    lSec > 0 && cSec <= 0 && !isLegitimateZeroOverride(cEp, cloud.status, cloud.watchedEpisodes, lEp) -> false
                    cEp != lEp -> cEp > lEp
                    cSec != lSec -> cSec > lSec
                    else -> cloudSnapTs > localSnapTs
                }
                if (pickCloud) {
                    fillMissingMetadata(cloud, local).copy(
                        lastWatchedAt = maxOf(local.lastWatchedAt, cloud.lastWatchedAt),
                        updatedAt = maxOf(cTs, lTs)
                    ) to "cloud(tie)"
                } else {
                    fillMissingMetadata(local, cloud).copy(
                        lastWatchedAt = maxOf(local.lastWatchedAt, cloud.lastWatchedAt),
                        updatedAt = maxOf(lTs, cTs)
                    ) to "local(tie)"
                }
            }
        }

        val effPos = rawMerged.effectivePositionSec()
        val merged = rawMerged.copy(timestampSec = effPos, lastPositionSec = effPos)
        val differs = lEp != cEp || lSec != cSec || lTs != cTs || local.status != cloud.status
        val log = if (differs) {
            "[LainySync] merge op=$op title=\"${merged.title}\" " +
                "local=(ep=$lEp, sec=$lSec, updated_at=$lTs) " +
                "cloud=(ep=$cEp, sec=$cSec, updated_at=$cTs) -> " +
                "chosen=$chosenLabel (ep=${merged.currentEpisode}, sec=${merged.effectivePositionSec()}, updated_at=${merged.effectiveUpdatedAt()})"
        } else {
            null
        }
        return merged to log
    }

    /**
     * Deterministic two-way merge for Firebase `watched_json` sync (pull, push, auto-sync, login).
     * Newer record by `updated_at` wins, and a non-zero timecode (`sec > 0`) is never overwritten
     * by an older or zero (`0`) record from another device.
     */
    fun mergeWatchedForSync(
        op: String,
        localEntries: List<WatchedEntry>,
        localUpdatedAt: Long,
        localIsDirty: Boolean,
        cloudEntries: List<WatchedEntry>,
        cloudUpdatedAt: Long
    ): SyncMergeResult {
        val localClean = sanitizeAndDedupWatched(localEntries)
        val cloudClean = sanitizeAndDedupWatched(cloudEntries)
        val localSnapTs = normalizeTimestampSecs(localUpdatedAt)
        val cloudSnapTs = normalizeTimestampSecs(cloudUpdatedAt)

        val cloudBySh = HashMap<Long, Int>()
        val cloudByTitle = HashMap<String, Int>()
        for (i in cloudClean.indices) {
            val (sh, tk) = watchedEntryKey(cloudClean[i])
            if (sh != null) cloudBySh[sh] = i
            cloudByTitle[tk] = i
        }

        val matchedCloud = BooleanArray(cloudClean.size)
        val mergedRaw = ArrayList<WatchedEntry>(maxOf(localClean.size, cloudClean.size))
        val logs = ArrayList<String>()

        for (l in localClean) {
            val (sh, tk) = watchedEntryKey(l)
            val cIdx = sh?.let { cloudBySh[it] } ?: cloudByTitle[tk]
            if (cIdx != null) {
                matchedCloud[cIdx] = true
                val (entry, log) = mergeSyncPair(op, l, cloudClean[cIdx], localSnapTs, cloudSnapTs)
                if (log != null) logs.add(log)
                mergedRaw.add(entry)
            } else {
                val lTs = l.effectiveUpdatedAt()
                val keepLocalOnly = localIsDirty ||
                    cloudSnapTs == 0L ||
                    localSnapTs >= cloudSnapTs ||
                    lTs > cloudSnapTs ||
                    (l.effectivePositionSec() > 0 && lTs >= cloudSnapTs)
                if (keepLocalOnly) {
                    logs.add(
                        "[LainySync] merge op=$op title=\"${l.title}\" " +
                            "local=(ep=${l.currentEpisode}, sec=${l.effectivePositionSec()}, updated_at=$lTs) " +
                            "cloud=none -> chosen=local_only"
                    )
                    mergedRaw.add(l)
                } else {
                    logs.add(
                        "[LainySync] merge op=$op title=\"${l.title}\" " +
                            "local=(ep=${l.currentEpisode}, sec=${l.effectivePositionSec()}, updated_at=$lTs) " +
                            "cloud=deleted(updated_at=$cloudSnapTs) -> chosen=cloud_deleted"
                    )
                }
            }
        }

        for (i in cloudClean.indices) {
            if (matchedCloud[i]) continue
            val c = cloudClean[i]
            val cTs = c.effectiveUpdatedAt()
            val keepCloudOnly = localClean.isEmpty() ||
                localSnapTs == 0L ||
                cloudSnapTs >= localSnapTs ||
                cTs > localSnapTs
            if (keepCloudOnly) {
                logs.add(
                    "[LainySync] merge op=$op title=\"${c.title}\" local=none " +
                        "cloud=(ep=${c.currentEpisode}, sec=${c.effectivePositionSec()}, updated_at=$cTs) " +
                        "-> chosen=cloud_only"
                )
                mergedRaw.add(c)
            } else {
                logs.add(
                    "[LainySync] merge op=$op title=\"${c.title}\" local=deleted(updated_at=$localSnapTs) " +
                        "cloud=(ep=${c.currentEpisode}, sec=${c.effectivePositionSec()}, updated_at=$cTs) " +
                        "-> chosen=local_deleted"
                )
            }
        }

        val merged = sanitizeAndDedupWatched(mergedRaw)
        val localChanged = !listsCoreEqual(localClean, merged)
        val cloudDiffers = !listsCoreEqual(cloudClean, merged)
        val maxEntryTs = merged.maxOfOrNull { it.effectiveUpdatedAt() } ?: 0L
        var mergedUpdatedAt = maxOf(localSnapTs, cloudSnapTs, maxEntryTs)
        val cloudNeedsPush = cloudDiffers || (localIsDirty && mergedUpdatedAt > cloudSnapTs)
        if (cloudNeedsPush && mergedUpdatedAt <= cloudSnapTs) {
            mergedUpdatedAt = maxOf(nowUnix(), cloudSnapTs + 1L)
        }

        logs.add(
            "[LainySync] sync op=$op local=(items=${localClean.size}, updated_at=$localSnapTs) " +
                "cloud=(items=${cloudClean.size}, updated_at=$cloudSnapTs) -> " +
                "merged=(items=${merged.size}, updated_at=$mergedUpdatedAt, local_changed=$localChanged, cloud_needs_push=$cloudNeedsPush)"
        )

        return SyncMergeResult(
            entries = merged,
            mergedUpdatedAt = mergedUpdatedAt,
            localChanged = localChanged,
            cloudNeedsPush = cloudNeedsPush,
            logs = logs
        )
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

    data class ShikimoriExportResult(
        val json: String,
        val exported: Int,
        val skipped: Int
    )

    fun buildExportJson(entries: List<WatchedEntry>): String {
        val arr = JSONArray()
        for (e in entries) arr.put(e.toJson())
        return arr.toString(2)
    }

    fun buildExportShikimoriJson(entries: List<WatchedEntry>): ShikimoriExportResult {
        val arr = JSONArray()
        var skipped = 0
        for (e in entries) {
            val targetId = e.shikimoriId?.takeIf { it > 0L }
                ?: if (e.source == AnimeSource.Shikimori && e.id > 0L) e.id else null
            if (targetId == null) {
                skipped++
                continue
            }
            val normStatus = normalizeStatus(e.status)
            val shikiStatus = when (normStatus) {
                STATUS_WATCHING -> "watching"
                STATUS_PLANNED -> "planned"
                STATUS_DROPPED -> "dropped"
                else -> "completed"
            }
            val watchedCount = e.watchedEpisodes.size
            val episodes = if (shikiStatus == "completed") {
                maxOf(e.effectiveTotalEpisodes(), watchedCount, e.currentEpisode)
            } else {
                maxOf(watchedCount, e.currentEpisode)
            }
            val score = if (e.rating in 1..10) e.rating else 0
            val noteTrimmed = e.note.trim()
            val obj = JSONObject().apply {
                put("target_title", e.title)
                put("target_id", targetId)
                put("target_type", "Anime")
                put("score", score)
                put("status", shikiStatus)
                put("rewatches", 0)
                put("episodes", episodes.coerceAtLeast(0))
                if (noteTrimmed.isNotEmpty()) {
                    put("text", noteTrimmed)
                } else {
                    put("text", JSONObject.NULL)
                }
            }
            arr.put(obj)
        }
        return ShikimoriExportResult(
            json = arr.toString(2),
            exported = arr.length(),
            skipped = skipped
        )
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

    fun localDateString(): String {
        val cal = Calendar.getInstance()
        val y = cal.get(Calendar.YEAR)
        val m = cal.get(Calendar.MONTH) + 1
        val d = cal.get(Calendar.DAY_OF_MONTH)
        return String.format(Locale.US, "%04d-%02d-%02d", y, m, d)
    }

    fun dailyCountdownHoursMinutes(): Pair<Int, Int> {
        val cal = Calendar.getInstance()
        val elapsed = cal.get(Calendar.HOUR_OF_DAY) * 3600 +
            cal.get(Calendar.MINUTE) * 60 +
            cal.get(Calendar.SECOND)
        val secsLeft = (86_400 - elapsed).coerceIn(1, 86_400)
        val totalMins = ((secsLeft + 59) / 60).coerceAtMost(24 * 60)
        return (totalMins / 60) to (totalMins % 60)
    }

    fun loadDailyAnimeDirty(context: Context): Boolean {
        return try {
            context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_DAILY_ANIME_DIRTY, false)
        } catch (_: Throwable) {
            false
        }
    }

    fun saveDailyAnimeDirty(context: Context, dirty: Boolean) {
        try {
            context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_DAILY_ANIME_DIRTY, dirty)
                .apply()
        } catch (_: Throwable) {
        }
    }

    fun isValidYmd(s: String): Boolean {
        if (s.length != 10 || s[4] != '-' || s[7] != '-') return false
        for (i in s.indices) {
            if (i == 4 || i == 7) continue
            if (s[i] !in '0'..'9') return false
        }
        return true
    }

    data class DailyAnimeMergeResult(
        val state: DailyAnimeState,
        val localChanged: Boolean,
        val cloudNeedsPush: Boolean
    )

    private fun dailyAnimeIdentity(rel: AnimeRelease?): String? =
        rel?.let { "${it.id}|${it.source.name}|${it.effectiveShikimoriId() ?: 0L}|${it.mainTitle}" }

    private fun dailyStateSyncEq(a: DailyAnimeState, b: DailyAnimeState): Boolean =
        a.date == b.date &&
            a.rerollsUsed == b.rerollsUsed &&
            normalizeTimestampSecs(a.updatedAt) == normalizeTimestampSecs(b.updatedAt) &&
            dailyAnimeIdentity(a.anime) == dailyAnimeIdentity(b.anime)

    fun mergeDailyAnimeStates(
        local: DailyAnimeState,
        remote: DailyAnimeState?
    ): DailyAnimeMergeResult {
        val localNorm = local.copy(updatedAt = normalizeTimestampSecs(local.updatedAt))
        val remoteValid = remote?.takeIf { isValidYmd(it.date) }
        if (remoteValid == null) {
            val cloudNeedsPush = localNorm.hasData() && isValidYmd(localNorm.date)
            return DailyAnimeMergeResult(localNorm, localChanged = false, cloudNeedsPush = cloudNeedsPush)
        }
        val remoteNorm = remoteValid.copy(updatedAt = normalizeTimestampSecs(remoteValid.updatedAt))

        if (!isValidYmd(localNorm.date) || remoteNorm.date > localNorm.date) {
            val localChanged = !dailyStateSyncEq(localNorm, remoteNorm)
            return DailyAnimeMergeResult(remoteNorm, localChanged = localChanged, cloudNeedsPush = false)
        }
        if (localNorm.date > remoteNorm.date) {
            return DailyAnimeMergeResult(
                localNorm,
                localChanged = false,
                cloudNeedsPush = localNorm.hasData()
            )
        }

        // Same date: never allow double rerolls across devices.
        val rerollsUsed = maxOf(localNorm.rerollsUsed, remoteNorm.rerollsUsed)
        val localTs = localNorm.updatedAt
        val remoteTs = remoteNorm.updatedAt
        val (anime, updatedAt) = when {
            remoteNorm.rerollsUsed > localNorm.rerollsUsed -> {
                val a = remoteNorm.anime ?: localNorm.anime
                val ts = if (remoteNorm.anime != null || localNorm.anime == null) remoteTs else maxOf(localTs, remoteTs)
                a to ts
            }
            localNorm.rerollsUsed > remoteNorm.rerollsUsed -> {
                val a = localNorm.anime ?: remoteNorm.anime
                val ts = if (localNorm.anime != null || remoteNorm.anime == null) localTs else maxOf(localTs, remoteTs)
                a to ts
            }
            localNorm.anime == null && remoteNorm.anime != null -> remoteNorm.anime to maxOf(localTs, remoteTs)
            localNorm.anime != null && remoteNorm.anime == null -> localNorm.anime to maxOf(localTs, remoteTs)
            remoteTs > localTs -> remoteNorm.anime to remoteTs
            else -> localNorm.anime to localTs
        }
        val merged = DailyAnimeState(
            date = localNorm.date,
            anime = anime,
            rerollsUsed = rerollsUsed,
            updatedAt = updatedAt
        )
        val localChanged = !dailyStateSyncEq(localNorm, merged)
        val cloudNeedsPush = merged.hasData() && !dailyStateSyncEq(remoteNorm, merged)
        return DailyAnimeMergeResult(merged, localChanged = localChanged, cloudNeedsPush = cloudNeedsPush)
    }

    fun loadDailyAnimeState(context: Context): DailyAnimeState {
        val today = localDateString()
        val file = File(context.filesDir, DAILY_ANIME_FILE)
        if (!file.isFile) {
            return DailyAnimeState(date = today, anime = null, rerollsUsed = 0, updatedAt = 0L)
        }
        return try {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            val savedDate = obj.optString("date", "")
            if (!isValidYmd(savedDate) || savedDate < today) {
                val reset = DailyAnimeState(date = today, anime = null, rerollsUsed = 0, updatedAt = 0L)
                saveDailyAnimeState(context, reset)
                reset
            } else {
                val animeObj = obj.optJSONObject("anime")
                DailyAnimeState(
                    date = savedDate,
                    anime = animeObj?.let { AnimeRelease.fromJson(it) },
                    rerollsUsed = obj.optInt("rerolls_used", 0).coerceAtLeast(0),
                    updatedAt = normalizeTimestampSecs(obj.optLong("updated_at", 0L).coerceAtLeast(0L))
                )
            }
        } catch (_: Throwable) {
            DailyAnimeState(date = today, anime = null, rerollsUsed = 0, updatedAt = 0L)
        }
    }

    fun saveDailyAnimeState(context: Context, state: DailyAnimeState) {
        try {
            val obj = JSONObject().apply {
                put("date", state.date)
                put("rerolls_used", state.rerollsUsed)
                put("updated_at", normalizeTimestampSecs(state.updatedAt))
                if (state.anime != null) put("anime", state.anime.toJson())
            }
            val target = File(context.filesDir, DAILY_ANIME_FILE)
            val tmp = File(context.filesDir, "$DAILY_ANIME_FILE.tmp")
            tmp.writeText(obj.toString(), Charsets.UTF_8)
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        } catch (_: Throwable) {
        }
    }

    fun loadAutoDeleteWatchedDownloads(context: Context): Boolean = try {
        context.getSharedPreferences(APP_LOCAL_PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_DELETE_WATCHED_DL, false)
    } catch (_: Throwable) {
        false
    }

    fun saveAutoDeleteWatchedDownloads(context: Context, enabled: Boolean) {
        try {
            context.getSharedPreferences(APP_LOCAL_PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_AUTO_DELETE_WATCHED_DL, enabled)
                .apply()
        } catch (_: Throwable) {
        }
    }

    fun loadLocalNewEpisodeNotify(context: Context): Boolean = try {
        context.getSharedPreferences(APP_LOCAL_PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_LOCAL_NOTIFY_NEW_EPS, true)
    } catch (_: Throwable) {
        true
    }

    fun saveLocalNewEpisodeNotify(context: Context, enabled: Boolean) {
        try {
            context.getSharedPreferences(APP_LOCAL_PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_LOCAL_NOTIFY_NEW_EPS, enabled)
                .apply()
        } catch (_: Throwable) {
        }
    }

    fun loadHideCompletedInSearch(context: Context): Boolean = try {
        context.getSharedPreferences(APP_LOCAL_PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_HIDE_COMPLETED_SEARCH, false)
    } catch (_: Throwable) {
        false
    }

    fun saveHideCompletedInSearch(context: Context, enabled: Boolean) {
        try {
            context.getSharedPreferences(APP_LOCAL_PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_HIDE_COMPLETED_SEARCH, enabled)
                .apply()
        } catch (_: Throwable) {
        }
    }

    fun loadSearchHistory(context: Context): List<String> {
        return try {
            val raw = context.getSharedPreferences(APP_LOCAL_PREFS, Context.MODE_PRIVATE)
                .getString(KEY_SEARCH_HISTORY, null) ?: return emptyList()
            val arr = JSONArray(raw)
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "").trim()
                if (s.length >= 2) out.add(s)
            }
            out.take(SEARCH_HISTORY_MAX_ITEMS)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun addSearchHistory(context: Context, query: String): List<String> {
        val trimmed = query.trim()
        val cur = loadSearchHistory(context).toMutableList()
        if (trimmed.length < 2) return cur
        val norm = trimmed.lowercase()
        cur.removeAll { it.trim().lowercase() == norm }
        cur.add(0, trimmed)
        val capped = cur.take(SEARCH_HISTORY_MAX_ITEMS)
        try {
            context.getSharedPreferences(APP_LOCAL_PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_SEARCH_HISTORY, JSONArray(capped).toString())
                .apply()
        } catch (_: Throwable) {
        }
        return capped
    }

    fun clearSearchHistory(context: Context) {
        try {
            context.getSharedPreferences(APP_LOCAL_PREFS, Context.MODE_PRIVATE).edit()
                .remove(KEY_SEARCH_HISTORY)
                .apply()
        } catch (_: Throwable) {
        }
    }

    fun loadDownloadsTestersCache(context: Context): DownloadsTestersConfig {
        val file = File(context.filesDir, DOWNLOADS_TESTERS_FILE)
        if (!file.isFile) return DownloadsTestersConfig()
        return try {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            val testersArr = obj.optJSONArray("testers")
            val testers = ArrayList<DownloadsTesterEntry>()
            if (testersArr != null) {
                for (i in 0 until testersArr.length()) {
                    val item = testersArr.optJSONObject(i) ?: continue
                    testers.add(
                        DownloadsTesterEntry(
                            uid = item.optString("uid", ""),
                            code = item.optString("code", "").uppercase(),
                            nickname = item.optString("nickname", "")
                        )
                    )
                }
            }
            val uidsArr = obj.optJSONArray("uids")
            val uids = ArrayList<String>()
            if (uidsArr != null) {
                for (i in 0 until uidsArr.length()) {
                    val u = uidsArr.optString(i, "").trim()
                    if (u.isNotEmpty()) uids.add(u)
                }
            }
            val codesArr = obj.optJSONArray("codes")
            val codes = ArrayList<String>()
            if (codesArr != null) {
                for (i in 0 until codesArr.length()) {
                    val c = codesArr.optString(i, "").trim().uppercase()
                    if (c.isNotEmpty()) codes.add(c)
                }
            }
            DownloadsTestersConfig(
                testers = testers,
                uids = uids,
                codes = codes,
                updatedAt = obj.optLong("updated_at", 0L).coerceAtLeast(0L)
            ).normalized()
        } catch (_: Throwable) {
            DownloadsTestersConfig()
        }
    }

    fun saveDownloadsTestersCache(context: Context, cfg: DownloadsTestersConfig) {
        try {
            val norm = cfg.normalized()
            val tArr = JSONArray()
            for (t in norm.testers) {
                tArr.put(
                    JSONObject().apply {
                        put("uid", t.uid)
                        put("code", t.code)
                        put("nickname", t.nickname)
                    }
                )
            }
            val root = JSONObject().apply {
                put("testers", tArr)
                put("uids", JSONArray(norm.uids))
                put("codes", JSONArray(norm.codes))
                put("updated_at", norm.updatedAt)
            }
            val target = File(context.filesDir, DOWNLOADS_TESTERS_FILE)
            val tmp = File(context.filesDir, "$DOWNLOADS_TESTERS_FILE.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        } catch (_: Throwable) {
        }
    }
}
