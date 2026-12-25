package com.aniliberty.tracker

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class AuthSession(
    val email: String,
    val userId: String,
    val idToken: String,
    val refreshToken: String,
    val expiresAtUnix: Long
) {
    fun isExpiringSoon(): Boolean = nowUnix() + 60 >= expiresAtUnix
}

fun nowUnix(): Long = System.currentTimeMillis() / 1000L

/** Normalizes a Unix timestamp (seconds or milliseconds) into milliseconds. */
fun normalizeTimestampMs(raw: Long): Long = when {
    raw <= 0L -> 0L
    raw < 10_000_000_000L -> raw * 1000L
    else -> raw
}

/**
 * Unified premium determination shared across Android and PC logic.
 * Mirrors Rust `is_user_premium(...)`.
 */
fun isUserPremium(
    isPremium: Boolean,
    permanent: Boolean,
    tier: String,
    expiresAtRaw: Long,
    nowMs: Long = System.currentTimeMillis()
): Boolean {
    if (isPremium || permanent) return true
    val t = tier.trim().lowercase()
    if (t.isEmpty() || t == "free") return false
    val expMs = normalizeTimestampMs(expiresAtRaw)
    val curMs = normalizeTimestampMs(nowMs)
    return expMs > curMs
}

/** Parses ISO-8601 / RFC3339 UTC or offset timestamps into Unix milliseconds (0L on failure). */
fun parseIso8601ToUnixMs(raw: String): Long {
    val s = raw.trim()
    if (s.length < 10) return 0L
    val year = s.substring(0, 4).toIntOrNull() ?: return 0L
    if (s.getOrNull(4) != '-') return 0L
    val month = s.substring(5, 7).toIntOrNull() ?: return 0L
    if (s.getOrNull(7) != '-') return 0L
    val day = s.substring(8, 10).toIntOrNull() ?: return 0L
    if (month !in 1..12 || day !in 1..31) return 0L

    var hour = 0
    var minute = 0
    var second = 0
    var millis = 0L
    var tzOffsetSec = 0L

    if (s.length > 10 && (s[10] == 'T' || s[10] == 't' || s[10] == ' ')) {
        val rest = s.substring(11)
        if (rest.length < 5 || rest.getOrNull(2) != ':') return 0L
        hour = rest.substring(0, 2).toIntOrNull() ?: return 0L
        minute = rest.substring(3, 5).toIntOrNull() ?: return 0L
        var idx = 5
        if (idx < rest.length && rest[idx] == ':') {
            if (idx + 3 > rest.length) return 0L
            second = rest.substring(idx + 1, idx + 3).toIntOrNull() ?: return 0L
            idx += 3
        }
        if (idx < rest.length && rest[idx] == '.') {
            idx++
            val fracStart = idx
            while (idx < rest.length && rest[idx] in '0'..'9') idx++
            val frac = rest.substring(fracStart, idx)
            if (frac.isNotEmpty()) {
                val msStr = when {
                    frac.length >= 3 -> frac.substring(0, 3)
                    frac.length == 2 -> "${frac}0"
                    else -> "${frac}00"
                }
                millis = msStr.toLongOrNull() ?: 0L
            }
        }
        if (idx < rest.length) {
            val tz = rest.substring(idx).trim()
            if (tz.isNotEmpty() && tz != "Z" && tz != "z") {
                val sign = when (tz[0]) {
                    '+' -> 1L
                    '-' -> -1L
                    else -> 0L
                }
                if (sign != 0L) {
                    val tzDigits = tz.substring(1).replace(":", "")
                    if (tzDigits.length >= 2) {
                        val tzH = tzDigits.substring(0, 2).toLongOrNull() ?: 0L
                        val tzM = if (tzDigits.length >= 4) tzDigits.substring(2, 4).toLongOrNull() ?: 0L else 0L
                        tzOffsetSec = sign * (tzH * 3600L + tzM * 60L)
                    }
                }
            }
        }
    }

    if (hour !in 0..23 || minute !in 0..59 || second !in 0..60) return 0L

    // Howard Hinnant civil-from-days inverse (UTC)
    val y = if (month <= 2) year - 1 else year
    val era = if (y >= 0) y / 400 else (y - 399) / 400
    val yoe = (y - era * 400).toLong()
    val m = month.toLong()
    val doy = (153L * (m + if (m > 2L) -3L else 9L) + 2L) / 5L + day.toLong() - 1L
    val doe = yoe * 365L + yoe / 4L - yoe / 100L + doy
    val daysSinceEpoch = era.toLong() * 146097L + doe - 719468L
    val totalSec = daysSinceEpoch * 86400L + hour.toLong() * 3600L + minute.toLong() * 60L + second.toLong() - tzOffsetSec
    return if (totalSec <= 0L) 0L else totalSec * 1000L + millis
}

private fun parseNumericLongString(raw: String): Long? {
    val s = raw.trim()
    if (s.isEmpty()) return null
    s.toLongOrNull()?.let { return if (it >= 0L) it else 0L }
    val d = s.toDoubleOrNull()
    if (d != null && !d.isNaN() && !d.isInfinite() && d >= 0.0) {
        return d.toLong()
    }
    return null
}

private fun parseFirestoreLong(field: JSONObject?): Long {
    if (field == null) return 0L
    if (field.has("integerValue")) {
        parseNumericLongString(field.optString("integerValue", ""))?.let { return it }
    }
    if (field.has("doubleValue")) {
        val d = field.optDouble("doubleValue", Double.NaN)
        if (!d.isNaN() && !d.isInfinite() && d >= 0.0) return d.toLong()
    }
    if (field.has("timestampValue")) {
        val ts = parseIso8601ToUnixMs(field.optString("timestampValue", ""))
        if (ts > 0L) return ts
    }
    if (field.has("stringValue")) {
        val raw = field.optString("stringValue", "").trim()
        parseNumericLongString(raw)?.let { return it }
        val ts = parseIso8601ToUnixMs(raw)
        if (ts > 0L) return ts
    }
    return 0L
}

private fun parseFirestoreTimestampMs(field: JSONObject?): Long =
    normalizeTimestampMs(parseFirestoreLong(field))

private fun parseFirestoreBool(field: JSONObject?): Boolean {
    if (field == null) return false
    if (field.has("booleanValue")) {
        return field.optBoolean("booleanValue", false)
    }
    if (field.has("integerValue")) {
        val n = parseNumericLongString(field.optString("integerValue", "")) ?: 0L
        return n != 0L
    }
    if (field.has("doubleValue")) {
        val d = field.optDouble("doubleValue", 0.0)
        return !d.isNaN() && d != 0.0
    }
    if (field.has("stringValue")) {
        return when (field.optString("stringValue", "").trim().lowercase()) {
            "true", "1", "yes" -> true
            else -> false
        }
    }
    return false
}

data class CloudSnapshot(
    val entries: MutableList<WatchedEntry>?,
    val updatedAt: Long,
    val dailyAnime: DailyAnimeState? = null
)

data class UserProfile(
    val nickname: String = "",
    val avatarB64: String = "",
    val tier: String = "free",
    val expiresAt: Long = 0L,
    val permanent: Boolean = false,
    val isPremium: Boolean = false,
    val grantedBy: String = "",
    val hideWatchingStatus: Boolean = false,
    val notifyNewEpisodes: Boolean = false,
    val telegramId: Long = 0L,
    val watchStreakDays: Int = 0,
    val lastWatchDate: String = "",
    val accentTheme: String = "default",
    val avatarFrame: String = "none",
    val friendCode: String = "",
    val language: String = ""
) {
    fun expiresAtMs(): Long = normalizeTimestampMs(expiresAt)

    fun isActive(nowMs: Long = System.currentTimeMillis()): Boolean =
        isUserPremium(isPremium, permanent, tier, expiresAt, nowMs)

    /** "free" | "premium" | "special" (or custom paid tier) after expiry check. */
    fun effectiveTier(nowMs: Long = System.currentTimeMillis()): String {
        if (!isActive(nowMs)) return "free"
        val t = tier.trim().lowercase()
        return when {
            t == "special" -> "special"
            t.isNotEmpty() && t != "free" -> t
            else -> "premium"
        }
    }

    fun daysLeft(nowMs: Long = System.currentTimeMillis()): Long {
        if (!isActive(nowMs)) return 0L
        val expMs = expiresAtMs()
        if (permanent || expMs <= 0L) return -1L
        val curMs = normalizeTimestampMs(nowMs)
        return maxOf(0L, (expMs - curMs + 86_399_999L) / 86_400_000L)
    }

    fun tierLabel(nowMs: Long = System.currentTimeMillis()): String = when (effectiveTier(nowMs)) {
        "special" -> "Специальный"
        "free" -> "Бесплатный"
        else -> "Premium"
    }
    fun effectiveAccentTheme(nowMs: Long = System.currentTimeMillis()): String {
        if (!isActive(nowMs)) return "default"
        return when (accentTheme.trim()) {
            "cyberpunk_pink", "emerald", "gold" -> accentTheme.trim()
            else -> "default"
        }
    }
    fun effectiveAvatarFrame(nowMs: Long = System.currentTimeMillis()): String {
        if (!isActive(nowMs)) return "none"
        return when (avatarFrame.trim()) {
            "neon_cyber", "emerald_pulse", "solar_gold", "aurora" -> avatarFrame.trim()
            else -> "none"
        }
    }
    fun withRecordedWatchToday(): Pair<UserProfile, Boolean> {
        val (today, yesterday) = todayAndYesterdayYmdUtc()
        if (lastWatchDate == today) {
            return if (watchStreakDays <= 0) {
                copy(watchStreakDays = 1) to true
            } else {
                this to false
            }
        }
        val nextStreak = if (lastWatchDate == yesterday) maxOf(1, watchStreakDays) + 1 else 1
        return copy(watchStreakDays = nextStreak, lastWatchDate = today) to true
    }
}

fun todayAndYesterdayYmdUtc(): Pair<String, String> {
    val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply {
        timeZone = java.util.TimeZone.getTimeZone("UTC")
    }
    val nowMs = System.currentTimeMillis()
    return fmt.format(java.util.Date(nowMs)) to fmt.format(java.util.Date(nowMs - 86_400_000L))
}
sealed class ApiResult<out T> {
    data class Ok<T>(val value: T) : ApiResult<T>()
    data class Err(val message: String) : ApiResult<Nothing>()
}

sealed class AdminGrantResult {
    data class Ok(val message: String) : AdminGrantResult()
    data class TokenExpired(val message: String) : AdminGrantResult()
    data class Err(val message: String) : AdminGrantResult()
}

object FirebaseClient {
    private const val PREFS_NAME = "aniliberty_auth"
    private const val KEY_EMAIL = "email"
    private const val KEY_USER_ID = "user_id"
    private const val KEY_ID_TOKEN = "id_token"
    private const val KEY_REFRESH_TOKEN = "refresh_token"
    private const val KEY_EXPIRES_AT = "expires_at_unix"
    private val USER_AGENT: String = "LainyAnimeTracker/${BuildConfig.VERSION_NAME}"
    const val CLOUD_BACKEND_URL = "https://functions.yandexcloud.net/d4evspshn7e16uffl7tp"
    private const val CONNECT_TLS_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 20_000
    private val RETRY_DELAYS_MS = longArrayOf(700L, 1500L, 3000L)
    const val AUTH_NETWORK_ERROR_MSG =
        "Не удалось подключиться к серверу авторизации. Проверьте интернет и повторите попытку"

    init {
        try {
            System.setProperty("java.net.preferIPv4Addresses", "true")
        } catch (_: Throwable) {
        }
    }

    /** Strips `?key=...` query params and any `AIza...` tokens so API keys never leak to UI. */
    fun sanitizeErrorMessage(raw: String): String {
        val noQuery = raw.replace(Regex("(https?://[^\\s\"')>]+?)\\?[^\\s\"')>,;]+"), "$1")
            .replace(Regex("(?i)\\?key=[^\\s\"')>&,;]+"), "")
            .replace(Regex("AIza[0-9A-Za-z_\\-]+"), "[hidden]")
        return I18n.t(noQuery)
    }

    fun isNetworkError(err: String): Boolean {
        val lower = err.lowercase()
        return lower.contains("не удалось подключиться")
            || lower.contains("нет связи с сервером")
            || lower.contains("timeout")
            || lower.contains("timed out")
            || lower.contains("10060")
            || lower.contains("dns")
            || lower.contains("офлайн")
    }

    fun isAdminEmail(email: String?): Boolean =
        email?.trim()?.lowercase() == ADMIN_EMAIL

    fun loadSession(context: Context): AuthSession? {
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val userId = try { prefs.getString(KEY_USER_ID, null) } catch (_: Throwable) {
                prefs.edit().remove(KEY_USER_ID).apply(); null
            } ?: return null
            val idToken = try { prefs.getString(KEY_ID_TOKEN, null) } catch (_: Throwable) {
                prefs.edit().remove(KEY_ID_TOKEN).apply(); null
            } ?: return null
            val refreshToken = try { prefs.getString(KEY_REFRESH_TOKEN, null) } catch (_: Throwable) {
                prefs.edit().remove(KEY_REFRESH_TOKEN).apply(); null
            } ?: return null
            val email = try { prefs.getString(KEY_EMAIL, "") ?: "" } catch (_: Throwable) {
                prefs.edit().remove(KEY_EMAIL).apply(); ""
            }
            val expiresAt = try { prefs.getLong(KEY_EXPIRES_AT, 0L) } catch (_: Throwable) {
                prefs.edit().remove(KEY_EXPIRES_AT).apply(); 0L
            }
            if (userId.isBlank() || refreshToken.isBlank()) return null
            AuthSession(email, userId, idToken, refreshToken, expiresAt)
        } catch (_: Throwable) {
            try { clearSession(context) } catch (_: Throwable) {}
            null
        }
    }

    fun saveSession(context: Context, session: AuthSession) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_EMAIL, session.email)
            .putString(KEY_USER_ID, session.userId)
            .putString(KEY_ID_TOKEN, session.idToken)
            .putString(KEY_REFRESH_TOKEN, session.refreshToken)
            .putLong(KEY_EXPIRES_AT, session.expiresAtUnix)
            .apply()
    }

    fun clearSession(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
    }

    private fun translateFirebaseError(raw: String): String {
        val msg = try {
            val obj = JSONObject(raw)
            obj.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() } ?: raw
        } catch (_: Exception) {
            raw
        }
        val cleanMsg = sanitizeErrorMessage(msg)
        val code = cleanMsg.substringBefore(':').trim()
        return when (code) {
            "EMAIL_NOT_FOUND" -> "Пользователь с такой почтой не найден."
            "INVALID_PASSWORD" -> "Неверный пароль."
            "INVALID_LOGIN_CREDENTIALS" -> "Неверный Email или пароль."
            "EMAIL_EXISTS" -> "Этот Email уже зарегистрирован."
            "INVALID_EMAIL" -> "Некорректный формат Email."
            "WEAK_PASSWORD" -> "Пароль слишком слабый (минимум 6 символов)."
            "USER_DISABLED" -> "Аккаунт отключён."
            "TOO_MANY_ATTEMPTS_TRY_LATER" -> "Слишком много попыток. Попробуйте позже."
            "CREDENTIAL_TOO_OLD_LOGIN_AGAIN" -> "Для безопасности сначала выйдите из аккаунта, войдите заново и повторите удаление"
            else -> "Ошибка Firebase: $cleanMsg"
        }
    }

    private fun executeHttp(
        urlStr: String,
        method: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null
    ): ApiResult<Pair<Int, String>> {
        val totalAttempts = 1 + RETRY_DELAYS_MS.size
        for (attempt in 0 until totalAttempts) {
            if (attempt > 0) {
                try {
                    System.setProperty("java.net.preferIPv4Stack", "true")
                    System.setProperty("java.net.preferIPv4Addresses", "true")
                } catch (_: Throwable) {
                }
            }
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = CONNECT_TLS_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    setRequestProperty("User-Agent", USER_AGENT)
                    for ((k, v) in headers) setRequestProperty(k, v)
                    if (body != null) {
                        doOutput = true
                        outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    }
                }
                val code = conn.responseCode
                val stream = if (code >= 400) conn.errorStream ?: conn.inputStream else conn.inputStream
                val text = stream?.use { s ->
                    BufferedReader(InputStreamReader(s, Charsets.UTF_8)).readText()
                } ?: ""
                return ApiResult.Ok(code to text)
            } catch (_: Exception) {
                if (attempt < RETRY_DELAYS_MS.size) {
                    try {
                        Thread.sleep(RETRY_DELAYS_MS[attempt])
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            } finally {
                conn?.disconnect()
            }
        }
        return ApiResult.Err(AUTH_NETWORK_ERROR_MSG)
    }

    fun signIn(email: String, password: String): ApiResult<AuthSession> {
        val url = "https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key=${FirebaseConfig.API_KEY}"
        val payload = JSONObject().apply {
            put("email", email.trim())
            put("password", password)
            put("returnSecureToken", true)
        }.toString()
        val resp = when (val r = executeHttp(url, "POST", mapOf("Content-Type" to "application/json"), payload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        val (status, body) = resp
        if (status >= 400) return ApiResult.Err(translateFirebaseError(body))
        return try {
            val obj = JSONObject(body)
            val ttl = obj.optString("expiresIn", "3600").toLongOrNull() ?: 3600L
            ApiResult.Ok(
                AuthSession(
                    email = obj.optString("email", email.trim()),
                    userId = obj.getString("localId"),
                    idToken = obj.getString("idToken"),
                    refreshToken = obj.getString("refreshToken"),
                    expiresAtUnix = nowUnix() + ttl
                )
            )
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора ответа входа: ${e.message}")
        }
    }

    fun signUp(email: String, password: String): ApiResult<AuthSession> {
        val url = "https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=${FirebaseConfig.API_KEY}"
        val payload = JSONObject().apply {
            put("email", email.trim())
            put("password", password)
            put("returnSecureToken", true)
        }.toString()
        val resp = when (val r = executeHttp(url, "POST", mapOf("Content-Type" to "application/json"), payload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        val (status, body) = resp
        if (status >= 400) return ApiResult.Err(translateFirebaseError(body))
        return try {
            val obj = JSONObject(body)
            val ttl = obj.optString("expiresIn", "3600").toLongOrNull() ?: 3600L
            ApiResult.Ok(
                AuthSession(
                    email = obj.optString("email", email.trim()),
                    userId = obj.getString("localId"),
                    idToken = obj.getString("idToken"),
                    refreshToken = obj.getString("refreshToken"),
                    expiresAtUnix = nowUnix() + ttl
                )
            )
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора ответа регистрации: ${e.message}")
        }
    }

    fun sendPasswordReset(email: String): ApiResult<Unit> {
        val cleanEmail = email.trim()

        // 1. Сначала пробуем отправить красивое HTML-письмо через Yandex Cloud Function
        val cloudUrl = "$CLOUD_BACKEND_URL?route=api/auth/reset-password"
        val cloudPayload = JSONObject().put("email", cleanEmail).toString()
        val cloudRes = executeHttp(
            cloudUrl,
            "POST",
            mapOf("Content-Type" to "application/json"),
            cloudPayload
        )
        if (cloudRes is ApiResult.Ok) {
            val (cStatus, cBody) = cloudRes.value
            if (cStatus in 200..299) {
                try {
                    if (JSONObject(cBody).optBoolean("ok", false)) {
                        return ApiResult.Ok(Unit)
                    }
                } catch (_: Exception) {
                }
            } else if (cStatus == 400 || cStatus == 429) {
                return ApiResult.Err(extractCloudError(cBody, cStatus))
            }
        }

        // 2. Резервный вариант: стандартное письмо Firebase
        val url = "https://identitytoolkit.googleapis.com/v1/accounts:sendOobCode?key=${FirebaseConfig.API_KEY}"
        val payload = JSONObject().apply {
            put("requestType", "PASSWORD_RESET")
            put("email", cleanEmail)
        }.toString()
        val resp = when (val r = executeHttp(url, "POST", mapOf("Content-Type" to "application/json"), payload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        val (status, body) = resp
        if (status >= 400) return ApiResult.Err(translateFirebaseError(body))
        return ApiResult.Ok(Unit)
    }

    fun refreshSession(session: AuthSession): ApiResult<AuthSession> {
        val url = "https://securetoken.googleapis.com/v1/token?key=${FirebaseConfig.API_KEY}"
        val form = "grant_type=refresh_token&refresh_token=${URLEncoder.encode(session.refreshToken, "UTF-8")}"
        val resp = when (
            val r = executeHttp(
                url,
                "POST",
                mapOf("Content-Type" to "application/x-www-form-urlencoded"),
                form
            )
        ) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        val (status, body) = resp
        if (status >= 400) return ApiResult.Err(translateFirebaseError(body))
        return try {
            val obj = JSONObject(body)
            val ttl = obj.optString("expires_in", "3600").toLongOrNull() ?: 3600L
            ApiResult.Ok(
                AuthSession(
                    email = session.email,
                    userId = obj.getString("user_id"),
                    idToken = obj.getString("id_token"),
                    refreshToken = obj.getString("refresh_token"),
                    expiresAtUnix = nowUnix() + ttl
                )
            )
        } catch (e: Exception) {
            ApiResult.Err("Ошибка обновления токена: ${e.message}")
        }
    }

    private fun ensureFreshSession(session: AuthSession): ApiResult<AuthSession> {
        return if (session.isExpiringSoon()) refreshSession(session) else ApiResult.Ok(session)
    }

    private fun firestoreDocUrl(userId: String): String {
        return "https://firestore.googleapis.com/v1/projects/${FirebaseConfig.PROJECT_ID}/databases/(default)/documents/users/$userId"
    }

    fun dailyAnimeToFirestoreValue(state: DailyAnimeState): JSONObject {
        val mapFields = JSONObject().apply {
            put("date", JSONObject().put("stringValue", state.date))
            put("rerolls_used", JSONObject().put("integerValue", state.rerollsUsed.coerceAtLeast(0).toString()))
            put("updated_at", JSONObject().put("integerValue", normalizeTimestampSecs(state.updatedAt).toString()))
            val rel = state.anime
            if (rel != null) {
                val rf = JSONObject().apply {
                    put("id", JSONObject().put("integerValue", rel.id.toString()))
                    put("source", JSONObject().put("stringValue", rel.source.name))
                    put("main_title", JSONObject().put("stringValue", rel.mainTitle))
                    rel.englishTitle?.takeIf { it.isNotBlank() }?.let {
                        put("english_title", JSONObject().put("stringValue", it))
                    }
                    rel.releaseType?.takeIf { it.isNotBlank() }?.let {
                        put("release_type", JSONObject().put("stringValue", it))
                    }
                    rel.year?.let { put("year", JSONObject().put("integerValue", it.toString())) }
                    rel.episodesTotal?.let { put("episodes_total", JSONObject().put("integerValue", it.toString())) }
                    rel.ageRating?.takeIf { it.isNotBlank() }?.let {
                        put("age_rating", JSONObject().put("stringValue", it))
                    }
                    rel.description?.takeIf { it.isNotBlank() }?.let { d ->
                        val trimmed = if (d.length > 1200) d.substring(0, 1200) + "…" else d
                        put("description", JSONObject().put("stringValue", trimmed))
                    }
                    rel.posterUrl?.takeIf { it.isNotBlank() }?.let {
                        put("poster_url", JSONObject().put("stringValue", it))
                    }
                    rel.thumbUrl?.takeIf { it.isNotBlank() }?.let {
                        put("thumb_url", JSONObject().put("stringValue", it))
                    }
                    rel.effectiveShikimoriId()?.let {
                        put("shikimori_id", JSONObject().put("integerValue", it.toString()))
                    }
                    if (rel.genres.isNotEmpty()) {
                        val vals = JSONArray()
                        for (g in rel.genres) {
                            val clean = g.trim()
                            if (clean.isNotEmpty()) vals.put(JSONObject().put("stringValue", clean))
                        }
                        if (vals.length() > 0) {
                            put("genres", JSONObject().put("arrayValue", JSONObject().put("values", vals)))
                        }
                    }
                    rel.score?.takeIf { it.isFinite() }?.let {
                        put("score", JSONObject().put("doubleValue", it.toDouble()))
                    }
                    rel.releaseStatus?.takeIf { it.isNotBlank() }?.let {
                        put("release_status", JSONObject().put("stringValue", it))
                    }
                    rel.season?.takeIf { it.isNotBlank() }?.let {
                        put("season", JSONObject().put("stringValue", it))
                    }
                    rel.trailerUrl?.takeIf { it.isNotBlank() }?.let {
                        put("trailer_url", JSONObject().put("stringValue", it))
                    }
                    rel.trailerWatchUrl?.takeIf { it.isNotBlank() }?.let {
                        put("trailer_watch_url", JSONObject().put("stringValue", it))
                    }
                }
                put("release", JSONObject().put("mapValue", JSONObject().put("fields", rf)))
            }
        }
        return JSONObject().put("mapValue", JSONObject().put("fields", mapFields))
    }

    fun parseFirestoreDailyAnime(field: JSONObject?): DailyAnimeState? {
        if (field == null || field.has("nullValue")) return null
        fun fsStr(obj: JSONObject, key: String): String? =
            obj.optJSONObject(key)?.optStringOrNull("stringValue")?.takeIf { it.isNotBlank() }
        fun fsLong(obj: JSONObject, key: String): Long? {
            val v = obj.optJSONObject(key) ?: return null
            if (v.has("integerValue")) {
                parseNumericLongString(v.optString("integerValue", ""))?.let { return it }
            }
            if (v.has("doubleValue")) {
                val d = v.optDouble("doubleValue", Double.NaN)
                if (!d.isNaN() && !d.isInfinite() && d >= 0.0) return d.toLong()
            }
            return null
        }
        fun fsFloat(obj: JSONObject, key: String): Float? {
            val v = obj.optJSONObject(key) ?: return null
            if (v.has("doubleValue")) {
                val d = v.optDouble("doubleValue", Double.NaN)
                if (!d.isNaN() && !d.isInfinite()) return d.toFloat()
            }
            if (v.has("integerValue")) {
                v.optString("integerValue", "").trim().toFloatOrNull()?.let { return it }
            }
            return null
        }
        fun fsGenres(obj: JSONObject): List<String> {
            val arr = obj.optJSONObject("genres")?.optJSONObject("arrayValue")?.optJSONArray("values")
                ?: return emptyList()
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i)?.optString("stringValue", "")?.trim().orEmpty()
                if (s.isNotEmpty()) out.add(s)
            }
            return out
        }

        val mapFields = field.optJSONObject("mapValue")?.optJSONObject("fields")
        if (mapFields != null) {
            val date = fsStr(mapFields, "date") ?: return null
            if (!Storage.isValidYmd(date)) return null
            val rerollsUsed = (fsLong(mapFields, "rerolls_used") ?: 0L).toInt().coerceAtLeast(0)
            val updatedAt = normalizeTimestampSecs(fsLong(mapFields, "updated_at") ?: 0L)
            val rf = mapFields.optJSONObject("release")?.optJSONObject("mapValue")?.optJSONObject("fields")
            val anime = rf?.let {
                val id = fsLong(it, "id") ?: 0L
                val mainTitle = fsStr(it, "main_title").orEmpty()
                val englishTitle = fsStr(it, "english_title")
                if (id == 0L && mainTitle.isBlank() && englishTitle == null) {
                    null
                } else {
                    val src = if (fsStr(it, "source") == "Shikimori") AnimeSource.Shikimori else AnimeSource.AniLiberty
                    AnimeRelease(
                        id = id,
                        source = src,
                        mainTitle = mainTitle,
                        englishTitle = englishTitle,
                        releaseType = fsStr(it, "release_type"),
                        year = fsLong(it, "year")?.toInt(),
                        episodesTotal = fsLong(it, "episodes_total")?.toInt(),
                        ageRating = fsStr(it, "age_rating"),
                        description = fsStr(it, "description"),
                        posterUrl = fsStr(it, "poster_url"),
                        thumbUrl = fsStr(it, "thumb_url"),
                        shikimoriId = fsLong(it, "shikimori_id")?.takeIf { n -> n > 0L },
                        genres = fsGenres(it),
                        score = fsFloat(it, "score"),
                        releaseStatus = fsStr(it, "release_status"),
                        season = fsStr(it, "season"),
                        trailerUrl = fsStr(it, "trailer_url"),
                        trailerWatchUrl = fsStr(it, "trailer_watch_url")
                    )
                }
            }
            return DailyAnimeState(date = date, anime = anime, rerollsUsed = rerollsUsed, updatedAt = updatedAt)
        }

        // Fallback: stringValue JSON payload.
        val rawStr = field.optStringOrNull("stringValue") ?: return null
        return try {
            val obj = JSONObject(rawStr)
            val date = obj.optString("date", "")
            if (!Storage.isValidYmd(date)) return null
            val rerollsUsed = obj.optInt("rerolls_used", 0).coerceAtLeast(0)
            val updatedAt = normalizeTimestampSecs(obj.optLong("updated_at", 0L).coerceAtLeast(0L))
            val relObj = obj.optJSONObject("release") ?: obj.optJSONObject("anime")
            val anime = relObj?.let { AnimeRelease.fromJson(it) }
            DailyAnimeState(date = date, anime = anime, rerollsUsed = rerollsUsed, updatedAt = updatedAt)
        } catch (_: Throwable) {
            null
        }
    }

    fun fetchCloudDailyAnime(session: AuthSession): ApiResult<Pair<AuthSession, DailyAnimeState?>> {
        val url = "${docUrlFor(session.userId)}?mask.fieldPaths=daily_anime"
        val (s, resp) = when (val r = authed(session, url, "GET")) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        val (status, body) = resp
        if (status == 404) return ApiResult.Ok(s to null)
        if (status >= 400) return ApiResult.Err(translateFirebaseError(body))
        return try {
            val doc = JSONObject(body)
            val daily = parseFirestoreDailyAnime(doc.optJSONObject("fields")?.optJSONObject("daily_anime"))
            ApiResult.Ok(s to daily)
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора аниме дня из облака: ${e.message}")
        }
    }

    fun pushCloudDailyAnime(session: AuthSession, state: DailyAnimeState): ApiResult<AuthSession> {
        val url = "${docUrlFor(session.userId)}?updateMask.fieldPaths=daily_anime"
        val payload = JSONObject().put(
            "fields",
            JSONObject().put("daily_anime", dailyAnimeToFirestoreValue(state))
        ).toString()
        val (s, resp) = when (val r = authed(session, url, "PATCH", payload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first >= 400) return ApiResult.Err(translateFirebaseError(resp.second))
        return ApiResult.Ok(s)
    }

    fun fetchCloudWatched(session: AuthSession): ApiResult<Pair<AuthSession, CloudSnapshot>> {
        var active = when (val r = ensureFreshSession(session)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        val url = firestoreDocUrl(active.userId)
        var resp = when (val r = executeHttp(url, "GET", mapOf("Authorization" to "Bearer ${active.idToken}"))) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first == 401) {
            active = when (val r = refreshSession(active)) {
                is ApiResult.Ok -> r.value
                is ApiResult.Err -> return r
            }
            resp = when (val r = executeHttp(url, "GET", mapOf("Authorization" to "Bearer ${active.idToken}"))) {
                is ApiResult.Ok -> r.value
                is ApiResult.Err -> return r
            }
        }
        val (status, body) = resp
        if (status == 404) return ApiResult.Ok(active to CloudSnapshot(null, 0L, null))
        if (status >= 400) return ApiResult.Err(translateFirebaseError(body))

        return try {
            val doc = JSONObject(body)
            val fields = doc.optJSONObject("fields")
            val updatedAtStr = fields?.optJSONObject("updated_at")?.optString("integerValue", "0") ?: "0"
            val updatedAt = updatedAtStr.toLongOrNull() ?: 0L
            val dailyAnime = parseFirestoreDailyAnime(fields?.optJSONObject("daily_anime"))
            val rawJson = fields
                ?.optJSONObject("watched_json")
                ?.optStringOrNull("stringValue")
                ?: return ApiResult.Ok(active to CloudSnapshot(null, updatedAt, dailyAnime))
            val entries = WatchedEntry.listFromJsonString(rawJson)
            ApiResult.Ok(active to CloudSnapshot(entries, updatedAt, dailyAnime))
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора облачного списка: ${e.message}")
        }
    }

    fun pushCloudWatched(
        session: AuthSession,
        entries: List<WatchedEntry>,
        updatedAt: Long = nowUnix()
    ): ApiResult<Pair<AuthSession, Long>> {
        var active = when (val r = ensureFreshSession(session)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        val url = "${firestoreDocUrl(active.userId)}?updateMask.fieldPaths=watched_json&updateMask.fieldPaths=updated_at&updateMask.fieldPaths=email"
        val ts = if (updatedAt > 0L) updatedAt else nowUnix()
        val watchedJson = WatchedEntry.listToJsonString(entries)
        val payload = JSONObject().apply {
            put("fields", JSONObject().apply {
                put("watched_json", JSONObject().put("stringValue", watchedJson))
                put("updated_at", JSONObject().put("integerValue", ts.toString()))
                put("email", JSONObject().put("stringValue", active.email.trim().lowercase()))
            })
        }.toString()

        val headers = mapOf(
            "Authorization" to "Bearer ${active.idToken}",
            "Content-Type" to "application/json"
        )
        var resp = when (val r = executeHttp(url, "PATCH", headers, payload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first == 401) {
            active = when (val r = refreshSession(active)) {
                is ApiResult.Ok -> r.value
                is ApiResult.Err -> return r
            }
            val retryHeaders = mapOf(
                "Authorization" to "Bearer ${active.idToken}",
                "Content-Type" to "application/json"
            )
            resp = when (val r = executeHttp(url, "PATCH", retryHeaders, payload)) {
                is ApiResult.Ok -> r.value
                is ApiResult.Err -> return r
            }
        }
        val (status, body) = resp
        if (status >= 400) return ApiResult.Err(translateFirebaseError(body))
        return ApiResult.Ok(active to ts)
    }

    fun deleteAccount(session: AuthSession): ApiResult<Unit> {
        var active = when (val r = ensureFreshSession(session)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }

        // 1. Delete user's `friends` subcollection (and reciprocal entries in friends' subcollections)
        val friendsColUrl = "${firestoreDocUrl(active.userId)}/friends?pageSize=200"
        val friendsListRes = authed(active, friendsColUrl, "GET")
        if (friendsListRes is ApiResult.Ok) {
            active = friendsListRes.value.first
            val (fStatus, fBody) = friendsListRes.value.second
            if (fStatus == 200) {
                try {
                    val docs = JSONObject(fBody).optJSONArray("documents")
                    if (docs != null) {
                        for (i in 0 until docs.length()) {
                            val name = docs.optJSONObject(i)?.optString("name", "") ?: ""
                            val friendUid = name.substringAfterLast('/', "")
                            if (friendUid.isNotBlank()) {
                                val ownUrl = "${firestoreDocUrl(active.userId)}/friends/$friendUid"
                                val delOwn = authed(active, ownUrl, "DELETE")
                                if (delOwn is ApiResult.Ok) active = delOwn.value.first
                                val otherUrl = "${firestoreDocUrl(friendUid)}/friends/${active.userId}"
                                val delOther = authed(active, otherUrl, "DELETE")
                                if (delOther is ApiResult.Ok) active = delOther.value.first
                            }
                        }
                    }
                } catch (_: Exception) {
                    // Best-effort cleanup of friends subcollection
                }
            }
        }

        // 1b. Delete public `/friend_codes/{code}` document if assigned
        val docUrl = firestoreDocUrl(active.userId)
        val docGetRes = authed(active, docUrl, "GET")
        if (docGetRes is ApiResult.Ok) {
            active = docGetRes.value.first
            val (gSt, gBody) = docGetRes.value.second
            if (gSt == 200) {
                try {
                    val codeRaw = JSONObject(gBody)
                        .optJSONObject("fields")
                        ?.optJSONObject("friend_code")
                        ?.optString("stringValue", "")
                        .orEmpty()
                    val code = normalizeFriendCode(codeRaw)
                    if (isValidFriendCode(code)) {
                        val delFc = authed(active, friendCodeDocUrl(code), "DELETE")
                        if (delFc is ApiResult.Ok) active = delFc.value.first
                    }
                } catch (_: Exception) {
                }
            }
        }

        // 2. Delete user's Firestore document `users/{uid}` (ignore 404/403 so Auth deletion still completes)
        val docDelRes = authed(active, docUrl, "DELETE")
        if (docDelRes is ApiResult.Err) return docDelRes
        val (sAfterDoc, fsResp) = (docDelRes as ApiResult.Ok).value
        active = sAfterDoc
        if (fsResp.first >= 400 && fsResp.first != 404 && fsResp.first != 403) {
            return ApiResult.Err(translateFirebaseError(fsResp.second))
        }

        // 3. Delete Firebase Auth account
        val authUrl = "https://identitytoolkit.googleapis.com/v1/accounts:delete?key=${FirebaseConfig.API_KEY}"
        val payload = JSONObject().put("idToken", active.idToken).toString()
        val authResp = when (val r = executeHttp(authUrl, "POST", mapOf("Content-Type" to "application/json"), payload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (authResp.first >= 400) {
            return ApiResult.Err(translateFirebaseError(authResp.second))
        }
        return ApiResult.Ok(Unit)
    }

    // ---------------------------------------------------------------- profile / subscription (v1.7.0)

    private fun docUrlFor(uid: String) =
        "https://firestore.googleapis.com/v1/projects/${FirebaseConfig.PROJECT_ID}/databases/(default)/documents/users/$uid"

    /** Authorized request with token refresh + one 401 retry. Returns refreshed session and (status, body). */
    private fun authed(
        session: AuthSession,
        url: String,
        method: String,
        body: String? = null
    ): ApiResult<Pair<AuthSession, Pair<Int, String>>> {
        var active = when (val r = ensureFreshSession(session)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        fun headers(s: AuthSession): Map<String, String> {
            val h = HashMap<String, String>()
            h["Authorization"] = "Bearer ${s.idToken}"
            if (body != null) h["Content-Type"] = "application/json"
            return h
        }
        var resp = when (val r = executeHttp(url, method, headers(active), body)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first == 401) {
            active = when (val r = refreshSession(active)) {
                is ApiResult.Ok -> r.value
                is ApiResult.Err -> return r
            }
            resp = when (val r = executeHttp(url, method, headers(active), body)) {
                is ApiResult.Ok -> r.value
                is ApiResult.Err -> return r
            }
        }
        return ApiResult.Ok(active to resp)
    }

    private fun parseProfile(fields: JSONObject?): UserProfile {
        fun str(k: String) = fields?.optJSONObject(k)?.optString("stringValue", "") ?: ""
        fun long(k: String): Long = parseFirestoreLong(fields?.optJSONObject(k))
        fun bool(k: String): Boolean = parseFirestoreBool(fields?.optJSONObject(k))
        return UserProfile(
            nickname = str("nickname"),
            avatarB64 = str("avatar"),
            tier = str("subscription_tier").ifBlank { "free" },
            expiresAt = parseFirestoreTimestampMs(fields?.optJSONObject("subscription_expires_at")),
            permanent = bool("subscription_permanent"),
            isPremium = bool("is_premium"),
            grantedBy = str("granted_by"),
            hideWatchingStatus = bool("hide_watching_status"),
            notifyNewEpisodes = bool("notify_new_episodes"),
            telegramId = long("telegram_id"),
            watchStreakDays = long("watch_streak_days").toInt().coerceAtLeast(0),
            lastWatchDate = str("last_watch_date"),
            accentTheme = str("accent_theme").ifBlank { "default" },
            avatarFrame = str("avatar_frame").ifBlank { "none" },
            friendCode = normalizeFriendCode(
                str("friend_code").ifBlank {
                    long("friend_code").takeIf { it > 0L }?.toString().orEmpty()
                }
            ),
            language = str("language")
        )
    }

    fun fetchProfile(session: AuthSession): ApiResult<Pair<AuthSession, UserProfile>> {
        val (s, resp) = when (val r = authed(session, docUrlFor(session.userId), "GET")) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first == 404) {
            Log.i("LainyPremium", "fetchProfile uid=${session.userId} HTTP 404 -> default free profile (effectivePremium=false)")
            return ApiResult.Ok(s to UserProfile())
        }
        if (resp.first >= 400) return ApiResult.Err(translateFirebaseError(resp.second))
        return try {
            val fields = JSONObject(resp.second).optJSONObject("fields")
            val profile = parseProfile(fields)
            val nowMs = System.currentTimeMillis()
            val effectivePremium = profile.isActive(nowMs)
            val rawIsPrem = fields?.optJSONObject("is_premium")?.toString() ?: "null"
            val rawTier = fields?.optJSONObject("subscription_tier")?.toString() ?: "null"
            val rawPerm = fields?.optJSONObject("subscription_permanent")?.toString() ?: "null"
            val rawExp = fields?.optJSONObject("subscription_expires_at")?.toString() ?: "null"
            Log.i(
                "LainyPremium",
                "fetchProfile uid=${session.userId} raw(is_premium=$rawIsPrem tier=$rawTier permanent=$rawPerm expires_at=$rawExp) -> parsed(is_premium=${profile.isPremium} tier=${profile.tier} permanent=${profile.permanent} expires_at_ms=${profile.expiresAtMs()} now_ms=$nowMs effectivePremium=$effectivePremium)"
            )
            ApiResult.Ok(s to profile)
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора профиля: ${e.message}")
        }
    }

    /** Writes only the given own-profile fields (nickname / nickname_lower / avatar / email) using updateMask. */
    fun pushProfileFields(session: AuthSession, strings: Map<String, String>): ApiResult<AuthSession> {
        val allowed = setOf("nickname", "nickname_lower", "avatar", "avatar_url", "email")
        val mutable = LinkedHashMap<String, String>()
        for ((k, v) in strings) {
            if (k in allowed) mutable[k] = v
        }
        val nick = mutable["nickname"]
        if (nick != null) {
            mutable["nickname_lower"] = nick.trim().lowercase()
        }
        if (mutable.isEmpty()) return ApiResult.Ok(session)
        val mask = mutable.keys.joinToString("&") { "updateMask.fieldPaths=$it" }
        val fields = JSONObject()
        for ((k, v) in mutable) fields.put(k, JSONObject().put("stringValue", v))
        val payload = JSONObject().put("fields", fields).toString()
        val (s, resp) = when (val r = authed(session, "${docUrlFor(session.userId)}?$mask", "PATCH", payload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first >= 400) return ApiResult.Err(translateFirebaseError(resp.second))
        return ApiResult.Ok(s)
    }

    /** Saves `hide_watching_status` in `users/{uid}` and clears `current_watching` when enabling stealth mode. */
    fun pushHideWatchingStatus(session: AuthSession, hide: Boolean): ApiResult<AuthSession> {
        val maskList = ArrayList<String>().apply {
            add("hide_watching_status")
            if (hide) add("current_watching")
        }
        val fields = JSONObject().apply {
            put("hide_watching_status", JSONObject().put("booleanValue", hide))
            if (hide) {
                put("current_watching", JSONObject().put("nullValue", JSONObject.NULL))
            }
        }
        val mask = maskList.joinToString("&") { "updateMask.fieldPaths=$it" }
        val payload = JSONObject().put("fields", fields).toString()
        val (s, resp) = when (val r = authed(session, "${docUrlFor(session.userId)}?$mask", "PATCH", payload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first >= 400) return ApiResult.Err(translateFirebaseError(resp.second))
        return ApiResult.Ok(s)
    }

    fun saveTelegramNotifySettings(
        session: AuthSession,
        notify: Boolean,
        telegramId: Long
    ): ApiResult<AuthSession> {
        val maskList = ArrayList<String>().apply {
            add("notify_new_episodes")
            if (telegramId > 0L) add("telegram_id")
        }
        val fields = JSONObject().apply {
            put("notify_new_episodes", JSONObject().put("booleanValue", notify))
            if (telegramId > 0L) {
                put("telegram_id", JSONObject().put("integerValue", telegramId.toString()))
            }
        }
        val mask = maskList.joinToString("&") { "updateMask.fieldPaths=$it" }
        val payload = JSONObject().put("fields", fields).toString()
        val (s, resp) = when (val r = authed(session, "${docUrlFor(session.userId)}?$mask", "PATCH", payload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first >= 400) return ApiResult.Err(translateFirebaseError(resp.second))
        return ApiResult.Ok(s)
    }

    fun pushWatchStreak(session: AuthSession, streakDays: Int, lastWatchDate: String): ApiResult<AuthSession> {
        val mask = "updateMask.fieldPaths=watch_streak_days&updateMask.fieldPaths=last_watch_date"
        val fields = JSONObject().apply {
            put("watch_streak_days", JSONObject().put("integerValue", streakDays.toString()))
            put("last_watch_date", JSONObject().put("stringValue", lastWatchDate))
        }
        val payload = JSONObject().put("fields", fields).toString()
        val (s, resp) = when (val r = authed(session, "${docUrlFor(session.userId)}?$mask", "PATCH", payload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first >= 400) return ApiResult.Err(translateFirebaseError(resp.second))
        return ApiResult.Ok(s)
    }

    fun pushPremiumCosmetics(session: AuthSession, accentTheme: String, avatarFrame: String): ApiResult<AuthSession> {
        val mask = "updateMask.fieldPaths=accent_theme&updateMask.fieldPaths=avatar_frame"
        val fields = JSONObject().apply {
            put("accent_theme", JSONObject().put("stringValue", accentTheme))
            put("avatar_frame", JSONObject().put("stringValue", avatarFrame))
        }
        val payload = JSONObject().put("fields", fields).toString()
        val (s, resp) = when (val r = authed(session, "${docUrlFor(session.userId)}?$mask", "PATCH", payload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first >= 400) return ApiResult.Err(translateFirebaseError(resp.second))
        return ApiResult.Ok(s)
    }

    fun redeemPromoCode(session: AuthSession, code: String): ApiResult<Pair<AuthSession, String>> {
        val clean = code.trim().uppercase()
        if (clean.isEmpty()) return ApiResult.Err("Введите промокод.")
        if (session.refreshToken.isBlank()) {
            return ApiResult.Err("Сессия Firebase устарела. Перезайдите в аккаунт.")
        }

        // Always force-refresh Firebase Auth idToken via securetoken.googleapis.com/v1/token before promo activation
        var active = when (val r = refreshSession(session)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        val url = "$CLOUD_BACKEND_URL?route=api/promo/redeem"
        fun callOnce(s: AuthSession, includeBearerHeader: Boolean): ApiResult<Pair<Int, String>> {
            val payload = JSONObject().apply {
                put("code", clean)
                put("id_token", s.idToken)
            }.toString()
            val headers = LinkedHashMap<String, String>().apply {
                put("Content-Type", "application/json")
                put("X-Firebase-Token", s.idToken)
                if (includeBearerHeader) {
                    put("Authorization", "Bearer ${s.idToken}")
                }
            }
            return executeHttp(url, "POST", headers, payload)
        }
        fun isAppJsonRejection(rawBody: String): Boolean {
            return try {
                val obj = JSONObject(rawBody)
                obj.has("ok") && !obj.optBoolean("ok", true)
            } catch (_: Exception) {
                false
            }
        }

        var resp = when (val r = callOnce(active, includeBearerHeader = true)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }

        // Yandex Cloud Functions gateway rejects non-IAM `Authorization: Bearer <firebase_jwt>` with HTTP 403.
        // If 403 is not a business-logic JSON response from our handler, retry using X-Firebase-Token + body.id_token.
        if (resp.first == 403) {
            android.util.Log.e("FirebaseClient", "[promo/redeem] HTTP 403 with Authorization header: ${sanitizeErrorMessage(resp.second)}")
            if (!isAppJsonRejection(resp.second)) {
                resp = when (val r = callOnce(active, includeBearerHeader = false)) {
                    is ApiResult.Ok -> r.value
                    is ApiResult.Err -> return r
                }
            }
        }

        if (resp.first == 401) {
            active = when (val r = refreshSession(active)) {
                is ApiResult.Ok -> r.value
                is ApiResult.Err -> return r
            }
            resp = when (val r = callOnce(active, includeBearerHeader = true)) {
                is ApiResult.Ok -> r.value
                is ApiResult.Err -> return r
            }
            if (resp.first == 403 && !isAppJsonRejection(resp.second)) {
                resp = when (val r = callOnce(active, includeBearerHeader = false)) {
                    is ApiResult.Ok -> r.value
                    is ApiResult.Err -> return r
                }
            }
        }

        val (status, body) = resp
        if (status == 403) {
            android.util.Log.e("FirebaseClient", "[promo/redeem] Final HTTP 403 body: ${sanitizeErrorMessage(body)}")
            return ApiResult.Err(extractCloudError(body, status))
        }
        if (status >= 400) return ApiResult.Err(extractCloudError(body, status))
        return try {
            val obj = JSONObject(body)
            if (!obj.optBoolean("ok", false)) return ApiResult.Err(extractCloudError(body, status))
            val msg = obj.optString("message", "Промокод успешно активирован!")
            ApiResult.Ok(active to msg)
        } catch (e: Exception) {
            ApiResult.Err("Ошибка ответа сервера: ${e.message}")
        }
    }

    fun createPromoCodeViaCloud(session2FAToken: String, days: Int, maxUses: Int = 1): AdminGrantResult {
        val url = "$CLOUD_BACKEND_URL?route=api/promo/create"
        val payload = JSONObject().apply {
            put("session_2fa_token", session2FAToken)
            put("days", days)
            put("max_uses", maxUses)
        }.toString()
        val resp = when (
            val r = executeHttp(
                url,
                "POST",
                mapOf(
                    "Content-Type" to "application/json",
                    "X-2FA-Token" to session2FAToken
                ),
                payload
            )
        ) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return AdminGrantResult.Err(r.message)
        }
        val (status, body) = resp
        if (status == 401) return AdminGrantResult.TokenExpired(extractCloudError(body, status))
        if (status >= 400) return AdminGrantResult.Err(extractCloudError(body, status))
        return try {
            val obj = JSONObject(body)
            if (!obj.optBoolean("ok", false)) return AdminGrantResult.Err(extractCloudError(body, status))
            val code = obj.optString("code", "").trim()
            if (code.isEmpty()) AdminGrantResult.Err("Сервер не вернул промокод")
            else AdminGrantResult.Ok(code)
        } catch (e: Exception) {
            AdminGrantResult.Err("Ошибка ответа сервера: ${e.message}")
        }
    }

    fun deletePromoCodeViaCloud(
        session: AuthSession,
        code: String,
        session2FAToken: String? = null
    ): ApiResult<Pair<AuthSession, String>> {
        val clean = code.trim().uppercase()
        if (clean.isEmpty()) return ApiResult.Err("Введите промокод для удаления.")
        if (session.refreshToken.isBlank()) {
            return ApiResult.Err("Сессия Firebase устарела. Перезайдите в аккаунт.")
        }

        // Refresh user's Firebase Auth idToken from current app session (no Telegram WebApp initData required)
        var active = when (val r = refreshSession(session)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }

        val url = "$CLOUD_BACKEND_URL?route=api/promo/delete"
        val payload = JSONObject().apply {
            put("code", clean)
            put("id_token", active.idToken)
            put("uid", active.userId)
            put("email", active.email.trim().lowercase())
            put("client", "android")
            put("platform", "android")
            if (!session2FAToken.isNullOrBlank()) {
                put("session_2fa_token", session2FAToken)
            }
        }.toString()

        val headers = LinkedHashMap<String, String>().apply {
            put("Content-Type", "application/json")
            put("X-Firebase-Token", active.idToken)
            put("X-User-Id", active.userId)
            put("X-Client-Platform", "android")
            put("X-App-Client", "android")
            if (!session2FAToken.isNullOrBlank()) {
                put("X-2FA-Token", session2FAToken)
            }
        }

        val cloudResp = executeHttp(url, "POST", headers, payload)
        if (cloudResp is ApiResult.Ok) {
            val (status, body) = cloudResp.value
            if (status < 400) {
                try {
                    val obj = JSONObject(body)
                    if (obj.optBoolean("ok", false)) {
                        val msg = obj.optString("message", "").trim().ifEmpty { "Промокод $clean удалён." }
                        return ApiResult.Ok(active to msg)
                    }
                } catch (_: Exception) {
                }
            }
            val lowerBody = body.lowercase()
            val needsFirestoreFallback = status == 401 || status == 403 || status == 404 ||
                lowerBody.contains("telegram") ||
                lowerBody.contains("initdata") ||
                lowerBody.contains("init_data") ||
                lowerBody.contains("mini app") ||
                lowerBody.contains("2fa")
            if (!needsFirestoreFallback) {
                return ApiResult.Err(extractCloudError(body, status))
            }
        }

        // Direct Firestore REST fallback authenticated by Firebase user session (validated by firestore.rules)
        val encodedCode = URLEncoder.encode(clean, "UTF-8")
        val docUrl = "https://firestore.googleapis.com/v1/projects/${FirebaseConfig.PROJECT_ID}/databases/(default)/documents/promo_codes/$encodedCode"

        val getRes = when (val r = authed(active, docUrl, "GET", null)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        active = getRes.first
        if (getRes.second.first == 404) {
            return ApiResult.Err("Промокод $clean не найден.")
        }
        if (getRes.second.first >= 400) {
            return ApiResult.Err(translateFirebaseError(getRes.second.second))
        }

        val delRes = when (val r = authed(active, docUrl, "DELETE", null)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        active = delRes.first
        if (delRes.second.first >= 400) {
            return ApiResult.Err(translateFirebaseError(delRes.second.second))
        }
        return ApiResult.Ok(active to "Промокод $clean удалён.")
    }

    /** Admin: find users/{uid} by `email` field via structured query. Returns uid or null. */
    fun findUidByEmail(session: AuthSession, email: String): ApiResult<Pair<AuthSession, String?>> {
        val url = "https://firestore.googleapis.com/v1/projects/${FirebaseConfig.PROJECT_ID}/databases/(default)/documents:runQuery"
        val query = JSONObject().put(
            "structuredQuery", JSONObject()
                .put("from", org.json.JSONArray().put(JSONObject().put("collectionId", "users")))
                .put(
                    "where", JSONObject().put(
                        "fieldFilter", JSONObject()
                            .put("field", JSONObject().put("fieldPath", "email"))
                            .put("op", "EQUAL")
                            .put("value", JSONObject().put("stringValue", email.trim().lowercase()))
                    )
                )
                .put("limit", 1)
        ).toString()
        val (s, resp) = when (val r = authed(session, url, "POST", query)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first >= 400) return ApiResult.Err(translateFirebaseError(resp.second))
        return try {
            val arr = org.json.JSONArray(resp.second)
            var uid: String? = null
            for (i in 0 until arr.length()) {
                val name = arr.optJSONObject(i)?.optJSONObject("document")?.optString("name", "")
                if (!name.isNullOrEmpty()) { uid = name.substringAfterLast('/'); break }
            }
            ApiResult.Ok(s to uid)
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора ответа поиска: ${e.message}")
        }
    }

    /** Admin only: write subscription fields to another user's document. */
    fun adminSetSubscription(
        session: AuthSession,
        targetUid: String,
        tier: String,
        expiresAt: Long,
        permanent: Boolean
    ): ApiResult<AuthSession> {
        val mask = listOf("subscription_tier", "subscription_expires_at", "subscription_permanent", "granted_by")
            .joinToString("&") { "updateMask.fieldPaths=$it" }
        val fields = JSONObject()
            .put("subscription_tier", JSONObject().put("stringValue", tier))
            .put("subscription_expires_at", JSONObject().put("integerValue", expiresAt.toString()))
            .put("subscription_permanent", JSONObject().put("booleanValue", permanent))
            .put("granted_by", JSONObject().put("stringValue", ADMIN_EMAIL))
        val payload = JSONObject().put("fields", fields).toString()
        val (s, resp) = when (val r = authed(session, "${docUrlFor(targetUid)}?$mask", "PATCH", payload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first >= 400) return ApiResult.Err(translateFirebaseError(resp.second))
        return ApiResult.Ok(s)
    }

    /** POST {PAYMENT_API_URL}/create-payment -> (confirmation_url, payment_id) */
    fun createPayment(session: AuthSession, plan: String): ApiResult<Pair<String, String>> {
        val payload = JSONObject()
            .put("uid", session.userId)
            .put("email", session.email.lowercase())
            .put("plan", plan)
            .put("return_url", PAYMENT_RETURN_URL)
            .toString()
        val resp = when (
            val r = executeHttp(
                "${PAYMENT_API_URL.trimEnd('/')}/create-payment", "POST",
                mapOf("Content-Type" to "application/json"), payload
            )
        ) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first >= 400) return ApiResult.Err("Ошибка платёжного сервиса (${resp.first})")
        return try {
            val o = JSONObject(resp.second)
            val url = o.getString("confirmation_url")
            ApiResult.Ok(url to o.optString("payment_id", ""))
        } catch (e: Exception) {
            ApiResult.Err("Некорректный ответ платёжного сервиса: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- admin Telegram 2FA (v1.8.1)

    private fun extractCloudError(raw: String, status: Int): String {
        val cleanRaw = sanitizeErrorMessage(raw).trim()
        if (status == 403) {
            android.util.Log.e("FirebaseClient", "[cloud] HTTP 403 response body: $cleanRaw")
        }
        try {
            val o = JSONObject(raw)
            val isAppError = o.has("ok") && !o.optBoolean("ok", true)
            for (key in listOf("error", "errorMessage", "message", "reason")) {
                val msg = sanitizeErrorMessage(o.optString(key, "")).trim()
                if (msg.isNotEmpty()) {
                    return if (status == 403 && !isAppError) "HTTP 403: $msg" else msg
                }
            }
        } catch (_: Exception) {
        }
        if (cleanRaw.isNotEmpty()) {
            val snippet = if (cleanRaw.length > 300) cleanRaw.substring(0, 300) else cleanRaw
            return "Сервер вернул ошибку (HTTP $status): $snippet"
        }
        return "Сервер вернул ошибку (HTTP $status)"
    }

    sealed class TwoFaCheckResult {
        data class Trusted(val token: String) : TwoFaCheckResult()
        data class Untrusted(val reason: String) : TwoFaCheckResult()
    }

    /** POST ?route=api/2fa/check -> checks whether (uid, device_id, IP) is a trusted device */
    fun checkAdmin2FATrusted(uid: String, email: String, deviceId: String): ApiResult<TwoFaCheckResult> {
        val url = "$CLOUD_BACKEND_URL?route=api/2fa/check"
        val payload = JSONObject()
            .put("uid", uid.trim())
            .put("email", email.trim().lowercase())
            .put("device_id", deviceId.trim())
            .toString()
        val resp = when (
            val r = executeHttp(url, "POST", mapOf("Content-Type" to "application/json"), payload)
        ) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first >= 400) {
            return ApiResult.Err(extractCloudError(resp.second, resp.first))
        }
        return try {
            val o = JSONObject(resp.second)
            if (!o.optBoolean("ok", false)) {
                return ApiResult.Err(extractCloudError(resp.second, resp.first))
            }
            if (o.optBoolean("trusted", false)) {
                val token = o.optString("session_2fa_token", "")
                    .ifBlank { o.optString("token", "") }
                    .trim()
                if (token.isEmpty()) {
                    ApiResult.Err("Сервер не вернул session_2fa_token")
                } else {
                    ApiResult.Ok(TwoFaCheckResult.Trusted(token))
                }
            } else {
                val reason = o.optString("reason", "new_device_or_ip").ifBlank { "new_device_or_ip" }
                ApiResult.Ok(TwoFaCheckResult.Untrusted(reason))
            }
        } catch (e: Exception) {
            ApiResult.Err("Ошибка ответа 2FA check: ${e.message}")
        }
    }

    /** POST ?route=api/2fa/send -> returns verified admin UID */
    fun sendAdmin2FACode(email: String, uid: String, action: String): ApiResult<String> {
        val url = "$CLOUD_BACKEND_URL?route=api/2fa/send"
        val payload = JSONObject()
            .put("email", email.trim().lowercase())
            .put("uid", uid.trim())
            .put("action", action)
            .toString()
        val resp = when (
            val r = executeHttp(url, "POST", mapOf("Content-Type" to "application/json"), payload)
        ) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first >= 400) {
            return ApiResult.Err(extractCloudError(resp.second, resp.first))
        }
        return try {
            val o = JSONObject(resp.second)
            if (!o.optBoolean("ok", false)) {
                return ApiResult.Err(extractCloudError(resp.second, resp.first))
            }
            val resolvedUid = o.optString("uid", "").ifBlank { uid.trim() }
            ApiResult.Ok(resolvedUid)
        } catch (e: Exception) {
            ApiResult.Err("Ошибка ответа 2FA: ${e.message}")
        }
    }

    /** POST ?route=api/2fa/verify -> returns session_2fa_token and registers trusted device */
    fun verifyAdmin2FACode(
        uid: String,
        email: String,
        code: String,
        deviceId: String,
        deviceName: String
    ): ApiResult<String> {
        val url = "$CLOUD_BACKEND_URL?route=api/2fa/verify"
        val payload = JSONObject()
            .put("uid", uid.trim())
            .put("email", email.trim().lowercase())
            .put("code", code.trim())
            .put("device_id", deviceId.trim())
            .put("device_name", deviceName.trim())
            .toString()
        val resp = when (
            val r = executeHttp(url, "POST", mapOf("Content-Type" to "application/json"), payload)
        ) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first >= 400) {
            return ApiResult.Err(extractCloudError(resp.second, resp.first))
        }
        return try {
            val o = JSONObject(resp.second)
            if (!o.optBoolean("ok", false)) {
                return ApiResult.Err(extractCloudError(resp.second, resp.first))
            }
            val token = o.optString("session_2fa_token", "")
                .ifBlank { o.optString("token", "") }
                .trim()
            if (token.isEmpty()) {
                ApiResult.Err("Сервер не вернул session_2fa_token")
            } else {
                ApiResult.Ok(token)
            }
        } catch (e: Exception) {
            ApiResult.Err("Ошибка ответа 2FA: ${e.message}")
        }
    }

    /** POST ?route=api/admin/grant -> grant or revoke subscription with session_2fa_token */
    fun adminGrantViaCloud(
        session2FAToken: String,
        targetEmail: String,
        grant: Boolean,
        days: Int,
        permanent: Boolean
    ): AdminGrantResult {
        val url = "$CLOUD_BACKEND_URL?route=api/admin/grant"
        val cleanEmail = targetEmail.trim().lowercase()
        val payload = JSONObject()
            .put("session_2fa_token", session2FAToken)
            .put("email", cleanEmail)
            .apply {
                if (grant) {
                    put("action", "grant")
                    put("tier", "special")
                    put("days", days)
                    put("permanent", permanent)
                } else {
                    put("action", "revoke")
                }
            }
            .toString()

        val resp = when (
            val r = executeHttp(
                url,
                "POST",
                mapOf(
                    "Content-Type" to "application/json",
                    "X-2FA-Token" to session2FAToken
                ),
                payload
            )
        ) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return AdminGrantResult.Err(r.message)
        }

        if (resp.first == 401) {
            return AdminGrantResult.TokenExpired(extractCloudError(resp.second, resp.first))
        }
        if (resp.first >= 400) {
            return AdminGrantResult.Err(extractCloudError(resp.second, resp.first))
        }
        return try {
            val o = JSONObject(resp.second)
            if (!o.optBoolean("ok", false)) {
                AdminGrantResult.Err(extractCloudError(resp.second, resp.first))
            } else if (grant) {
                val label = if (permanent) "Навсегда" else "$days дн."
                AdminGrantResult.Ok("Выдан тариф «Специальный» ($label) для $cleanEmail")
            } else {
                AdminGrantResult.Ok("Подписка отозвана у $cleanEmail")
            }
        } catch (e: Exception) {
            AdminGrantResult.Err("Ошибка ответа сервера: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- friends & public watching status (v1.8.0)

    private fun friendDocUrl(uid: String, friendUid: String) =
        "https://firestore.googleapis.com/v1/projects/${FirebaseConfig.PROJECT_ID}/databases/(default)/documents/users/$uid/friends/$friendUid"

    private fun friendsColUrl(uid: String) =
        "https://firestore.googleapis.com/v1/projects/${FirebaseConfig.PROJECT_ID}/databases/(default)/documents/users/$uid/friends?pageSize=100"

    private fun buildWatchingItems(entries: List<WatchedEntry>): List<FriendWatchingItem> {
        return entries
            .filter { normalizeStatus(it.status) == STATUS_WATCHING }
            .take(10)
            .map { e ->
                FriendWatchingItem(
                    title = e.title,
                    currentEpisode = e.currentEpisode,
                    episodesTotal = e.effectiveTotalEpisodes(),
                    posterUrl = e.posterUrl ?: e.thumbUrl ?: "",
                    shikimoriId = e.shikimoriId ?: 0L,
                    animeId = e.id.takeIf { it > 0L } ?: e.shikimoriId?.takeIf { it > 0L } ?: 0L,
                    source = e.source.jsonValue
                )
            }
    }

    const val LAST_SEEN_THROTTLE_SECS = 300L

    private val lastSeenLock = Any()

    @Volatile
    private var lastSeenPushedAtUnix: Long = 0L

    fun resetLastSeenThrottle() {
        synchronized(lastSeenLock) {
            lastSeenPushedAtUnix = 0L
        }
    }

    private fun tryClaimLastSeen(now: Long): Long? = synchronized(lastSeenLock) {
        val prev = lastSeenPushedAtUnix
        if (prev > 0L && (now - prev) < LAST_SEEN_THROTTLE_SECS) {
            null
        } else {
            lastSeenPushedAtUnix = now
            prev
        }
    }

    private fun rollbackLastSeen(claimedNow: Long, prev: Long) {
        synchronized(lastSeenLock) {
            if (lastSeenPushedAtUnix == claimedNow) {
                lastSeenPushedAtUnix = prev
            }
        }
    }

    sealed class CurrentWatchingUpdate {
        object Keep : CurrentWatchingUpdate()
        data class Set(val info: CurrentWatchingInfo) : CurrentWatchingUpdate()
        object Clear : CurrentWatchingUpdate()
    }

    private fun buildPublicStatusFields(
        session: AuthSession,
        profile: UserProfile,
        entries: List<WatchedEntry>,
        currentWatching: CurrentWatchingUpdate,
        now: Long,
        includeLastSeen: Boolean,
        includeIsPremium: Boolean,
        mask: MutableList<String>,
        fields: JSONObject
    ) {
        val watchingItems = buildWatchingItems(entries)
        val effectiveCw = if (profile.hideWatchingStatus) {
            CurrentWatchingUpdate.Clear
        } else {
            currentWatching
        }

        if ("email" !in mask) mask.add("email")
        if (includeIsPremium && "is_premium" !in mask) mask.add("is_premium")
        if (includeLastSeen && "last_seen" !in mask) mask.add("last_seen")
        if ("hide_watching_status" !in mask) mask.add("hide_watching_status")
        if (effectiveCw !is CurrentWatchingUpdate.Keep && "current_watching" !in mask) {
            mask.add("current_watching")
        }
        if ("watching_list" !in mask) mask.add("watching_list")

        fields.put("email", JSONObject().put("stringValue", session.email.trim().lowercase()))
        val nick = profile.nickname.trim()
        if (nick.isNotEmpty()) {
            if ("nickname" !in mask) mask.add("nickname")
            if ("nickname_lower" !in mask) mask.add("nickname_lower")
            fields.put("nickname", JSONObject().put("stringValue", nick))
            fields.put("nickname_lower", JSONObject().put("stringValue", nick.lowercase()))
        }
        if (includeIsPremium) {
            fields.put("is_premium", JSONObject().put("booleanValue", profile.isActive()))
        }
        if (includeLastSeen) {
            fields.put("last_seen", JSONObject().put("integerValue", now.toString()))
        }
        fields.put("hide_watching_status", JSONObject().put("booleanValue", profile.hideWatchingStatus))
        when (effectiveCw) {
            is CurrentWatchingUpdate.Set -> {
                val current = effectiveCw.info
                fields.put("current_watching", JSONObject().put("mapValue", JSONObject().put("fields", JSONObject().apply {
                    put("title", JSONObject().put("stringValue", current.title))
                    put("episode", JSONObject().put("integerValue", current.episode.toString()))
                    put("episodes_total", JSONObject().put("integerValue", current.episodesTotal.toString()))
                    put("poster_url", JSONObject().put("stringValue", current.posterUrl))
                    put("updated_at", JSONObject().put("integerValue", (if (current.updatedAt > 0L) current.updatedAt else now).toString()))
                    put("shikimori_id", JSONObject().put("integerValue", current.shikimoriId.toString()))
                    put("anime_id", JSONObject().put("integerValue", current.animeId.toString()))
                    put("source", JSONObject().put("stringValue", current.source))
                })))
            }
            is CurrentWatchingUpdate.Clear -> {
                fields.put("current_watching", JSONObject().put("nullValue", JSONObject.NULL))
            }
            is CurrentWatchingUpdate.Keep -> Unit
        }
        val arrVals = org.json.JSONArray()
        for (w in watchingItems) {
            arrVals.put(JSONObject().put("mapValue", JSONObject().put("fields", JSONObject().apply {
                put("title", JSONObject().put("stringValue", w.title))
                put("current_episode", JSONObject().put("integerValue", w.currentEpisode.toString()))
                put("episodes_total", JSONObject().put("integerValue", w.episodesTotal.toString()))
                put("poster_url", JSONObject().put("stringValue", w.posterUrl))
                put("shikimori_id", JSONObject().put("integerValue", w.shikimoriId.toString()))
                put("anime_id", JSONObject().put("integerValue", w.animeId.toString()))
                put("source", JSONObject().put("stringValue", w.source))
            })))
        }
        fields.put("watching_list", JSONObject().put("arrayValue", JSONObject().put("values", arrVals)))
    }

    fun pushCloudWatchedAndStatus(
        session: AuthSession,
        profile: UserProfile,
        entries: List<WatchedEntry>,
        updatedAt: Long = nowUnix(),
        currentWatching: CurrentWatchingUpdate = CurrentWatchingUpdate.Keep,
        includeIsPremium: Boolean = true,
        dailyAnime: DailyAnimeState? = null
    ): ApiResult<Pair<AuthSession, Long>> {
        val now = nowUnix()
        val ts = if (updatedAt > 0L) updatedAt else now
        val claimedLastSeenPrev = tryClaimLastSeen(now)
        val includeLastSeen = claimedLastSeenPrev != null
        val watchedJson = WatchedEntry.listToJsonString(entries)

        val mask = ArrayList<String>().apply {
            add("watched_json")
            add("updated_at")
        }
        val fields = JSONObject().apply {
            put("watched_json", JSONObject().put("stringValue", watchedJson))
            put("updated_at", JSONObject().put("integerValue", ts.toString()))
        }
        if (dailyAnime != null && dailyAnime.hasData() && Storage.isValidYmd(dailyAnime.date)) {
            mask.add("daily_anime")
            fields.put("daily_anime", dailyAnimeToFirestoreValue(dailyAnime))
        }
        buildPublicStatusFields(
            session = session,
            profile = profile,
            entries = entries,
            currentWatching = currentWatching,
            now = now,
            includeLastSeen = includeLastSeen,
            includeIsPremium = includeIsPremium,
            mask = mask,
            fields = fields
        )

        val query = mask.joinToString("&") { "updateMask.fieldPaths=$it" }
        val payload = JSONObject().put("fields", fields).toString()
        val (s, resp) = when (val r = authed(session, "${docUrlFor(session.userId)}?$query", "PATCH", payload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> {
                if (claimedLastSeenPrev != null) rollbackLastSeen(now, claimedLastSeenPrev)
                return r
            }
        }
        if (resp.first >= 400) {
            if (claimedLastSeenPrev != null) rollbackLastSeen(now, claimedLastSeenPrev)
            return ApiResult.Err(translateFirebaseError(resp.second))
        }
        return ApiResult.Ok(s to ts)
    }

    fun pushPublicStatus(
        session: AuthSession,
        profile: UserProfile,
        entries: List<WatchedEntry>,
        currentWatching: CurrentWatchingUpdate = CurrentWatchingUpdate.Keep,
        includeIsPremium: Boolean = true
    ): ApiResult<AuthSession> {
        val now = nowUnix()
        val claimedLastSeenPrev = tryClaimLastSeen(now)
        val includeLastSeen = claimedLastSeenPrev != null
        if (currentWatching is CurrentWatchingUpdate.Keep && !profile.hideWatchingStatus && !includeLastSeen) {
            return ApiResult.Ok(session)
        }

        val mask = ArrayList<String>()
        val fields = JSONObject()
        buildPublicStatusFields(
            session = session,
            profile = profile,
            entries = entries,
            currentWatching = currentWatching,
            now = now,
            includeLastSeen = includeLastSeen,
            includeIsPremium = includeIsPremium,
            mask = mask,
            fields = fields
        )

        val query = mask.joinToString("&") { "updateMask.fieldPaths=$it" }
        val payload = JSONObject().put("fields", fields).toString()
        val (s, resp) = when (val r = authed(session, "${docUrlFor(session.userId)}?$query", "PATCH", payload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> {
                if (claimedLastSeenPrev != null) rollbackLastSeen(now, claimedLastSeenPrev)
                return r
            }
        }
        if (resp.first >= 400) {
            if (claimedLastSeenPrev != null) rollbackLastSeen(now, claimedLastSeenPrev)
            return ApiResult.Err(translateFirebaseError(resp.second))
        }
        return ApiResult.Ok(s)
    }

    private fun parseFriendUserDoc(uid: String, fields: JSONObject?, status: String, createdAt: Long): FriendProfile {
        fun str(o: JSONObject?, k: String) = o?.optJSONObject(k)?.optString("stringValue", "") ?: ""
        fun long(o: JSONObject?, k: String): Long = parseFirestoreLong(o?.optJSONObject(k))
        fun bool(o: JSONObject?, k: String): Boolean = parseFirestoreBool(o?.optJSONObject(k))

        val prof = parseProfile(fields)
        val isPrem = bool(fields, "is_premium") || prof.isActive()
        val hideStatus = prof.hideWatchingStatus || bool(fields, "hide_watching_status")
        val cwFields = if (hideStatus) null else fields?.optJSONObject("current_watching")?.optJSONObject("mapValue")?.optJSONObject("fields")
        val cwTitle = str(cwFields, "title")
        val currentWatching = if (!hideStatus && cwTitle.isNotBlank()) {
            CurrentWatchingInfo(
                title = cwTitle,
                episode = long(cwFields, "episode").toInt(),
                episodesTotal = long(cwFields, "episodes_total").toInt(),
                posterUrl = str(cwFields, "poster_url"),
                updatedAt = long(cwFields, "updated_at"),
                shikimoriId = long(cwFields, "shikimori_id"),
                animeId = long(cwFields, "anime_id"),
                source = str(cwFields, "source").ifBlank { "AniLiberty" }
            )
        } else null

        val watchingList = ArrayList<FriendWatchingItem>()
        val vals = fields?.optJSONObject("watching_list")?.optJSONObject("arrayValue")?.optJSONArray("values")
        if (vals != null) {
            for (i in 0 until vals.length()) {
                val f = vals.optJSONObject(i)?.optJSONObject("mapValue")?.optJSONObject("fields") ?: continue
                val t = str(f, "title")
                if (t.isNotBlank()) {
                    watchingList.add(
                        FriendWatchingItem(
                            title = t,
                            currentEpisode = long(f, "current_episode").toInt(),
                            episodesTotal = long(f, "episodes_total").toInt(),
                            posterUrl = str(f, "poster_url"),
                            shikimoriId = long(f, "shikimori_id"),
                            animeId = long(f, "anime_id"),
                            source = str(f, "source").ifBlank { "AniLiberty" }
                        )
                    )
                }
            }
        }

        val allEntries: List<WatchedEntry> = try {
            val rawWatched = str(fields, "watched_json")
            if (rawWatched.isNotBlank()) WatchedEntry.listFromJsonString(rawWatched) else emptyList()
        } catch (_: Exception) {
            emptyList()
        }

        val lastSeen = long(fields, "last_seen").let { if (it > 0L) it else long(fields, "updated_at") }
        return FriendProfile(
            uid = uid,
            friendCode = prof.friendCode,
            nickname = prof.nickname,
            email = str(fields, "email"),
            avatarB64 = prof.avatarB64,
            avatarUrl = str(fields, "avatar_url"),
            isPremium = isPrem,
            tier = prof.effectiveTier(),
            lastSeen = lastSeen,
            status = status,
            createdAt = createdAt,
            hideWatchingStatus = hideStatus,
            currentWatching = currentWatching,
            watchingList = watchingList,
            allEntries = allEntries,
            avatarFrame = if (isPrem) prof.avatarFrame.trim().ifBlank { "none" } else "none",
            watchStreakDays = prof.watchStreakDays
        )
    }

    private val secureRandom = java.security.SecureRandom()
    private val friendCodeLock = Any()

    private fun friendCodeDocUrl(code: String): String =
        "https://firestore.googleapis.com/v1/projects/${FirebaseConfig.PROJECT_ID}/databases/(default)/documents/friend_codes/$code"

    private fun downloadsTestersDocUrl(): String =
        "https://firestore.googleapis.com/v1/projects/${FirebaseConfig.PROJECT_ID}/databases/(default)/documents/config/downloads_testers"

    fun fetchDownloadsTesters(session: AuthSession): ApiResult<Pair<AuthSession, DownloadsTestersConfig>> {
        val (s, resp) = when (val r = authed(session, downloadsTestersDocUrl(), "GET")) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first == 404) return ApiResult.Ok(s to DownloadsTestersConfig())
        if (resp.first >= 400) return ApiResult.Err(translateFirebaseError(resp.second))
        return try {
            val fields = JSONObject(resp.second).optJSONObject("fields")
            val testers = ArrayList<DownloadsTesterEntry>()
            val tVals = fields?.optJSONObject("testers")?.optJSONObject("arrayValue")?.optJSONArray("values")
            if (tVals != null) {
                for (i in 0 until tVals.length()) {
                    val tf = tVals.optJSONObject(i)?.optJSONObject("mapValue")?.optJSONObject("fields") ?: continue
                    testers.add(
                        DownloadsTesterEntry(
                            uid = tf.optJSONObject("uid")?.optString("stringValue", "").orEmpty(),
                            code = tf.optJSONObject("code")?.optString("stringValue", "").orEmpty().uppercase(),
                            nickname = tf.optJSONObject("nickname")?.optString("stringValue", "").orEmpty()
                        )
                    )
                }
            }
            fun strArr(key: String): List<String> {
                val arr = fields?.optJSONObject(key)?.optJSONObject("arrayValue")?.optJSONArray("values")
                    ?: return emptyList()
                val out = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val v = arr.optJSONObject(i)?.optString("stringValue", "")?.trim().orEmpty()
                    if (v.isNotEmpty()) out.add(v)
                }
                return out
            }
            val cfg = DownloadsTestersConfig(
                testers = testers,
                uids = strArr("uids"),
                codes = strArr("codes"),
                updatedAt = parseFirestoreLong(fields?.optJSONObject("updated_at"))
            ).normalized()
            ApiResult.Ok(s to cfg)
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора списка тестеров: ${e.message}")
        }
    }

    fun lookupTesterByFriendCode(
        session: AuthSession,
        rawCode: String
    ): ApiResult<Pair<AuthSession, DownloadsTesterEntry?>> {
        val code = normalizeFriendCode(rawCode)
        if (!isValidFriendCode(code)) {
            return ApiResult.Err("Код друга должен состоять из 8 цифр.")
        }
        val (s, resp) = when (val r = authed(session, friendCodeDocUrl(code), "GET")) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first == 404) return ApiResult.Ok(s to null)
        if (resp.first >= 400) return ApiResult.Err(translateFirebaseError(resp.second))
        return try {
            val fields = JSONObject(resp.second).optJSONObject("fields") ?: return ApiResult.Ok(s to null)
            val uid = fields.optJSONObject("uid")?.optString("stringValue", "").orEmpty().trim()
            if (uid.isEmpty()) return ApiResult.Ok(s to null)
            val resolvedCode = fields.optJSONObject("friend_code")?.optString("stringValue", code)
                .orEmpty().ifBlank { code }.uppercase()
            val nickname = fields.optJSONObject("nickname")?.optString("stringValue", "").orEmpty().trim()
            ApiResult.Ok(s to DownloadsTesterEntry(uid = uid, code = resolvedCode, nickname = nickname))
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора кода друга: ${e.message}")
        }
    }

    fun saveDownloadsTesters(session: AuthSession, cfg: DownloadsTestersConfig): ApiResult<AuthSession> {
        val norm = cfg.normalized()
        val ts = nowUnix()
        val tVals = JSONArray()
        for (t in norm.testers) {
            tVals.put(
                JSONObject().put(
                    "mapValue",
                    JSONObject().put(
                        "fields",
                        JSONObject().apply {
                            put("uid", JSONObject().put("stringValue", t.uid))
                            put("code", JSONObject().put("stringValue", t.code))
                            put("nickname", JSONObject().put("stringValue", t.nickname))
                        }
                    )
                )
            )
        }
        val uVals = JSONArray().apply { norm.uids.forEach { put(JSONObject().put("stringValue", it)) } }
        val cVals = JSONArray().apply { norm.codes.forEach { put(JSONObject().put("stringValue", it)) } }
        val payload = JSONObject().put(
            "fields",
            JSONObject().apply {
                put("testers", JSONObject().put("arrayValue", JSONObject().put("values", tVals)))
                put("uids", JSONObject().put("arrayValue", JSONObject().put("values", uVals)))
                put("codes", JSONObject().put("arrayValue", JSONObject().put("values", cVals)))
                put("updated_at", JSONObject().put("integerValue", ts.toString()))
            }
        ).toString()
        val url = "${downloadsTestersDocUrl()}?updateMask.fieldPaths=testers&updateMask.fieldPaths=uids&updateMask.fieldPaths=codes&updateMask.fieldPaths=updated_at"
        val (s, resp) = when (val r = authed(session, url, "PATCH", payload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first >= 400) return ApiResult.Err(translateFirebaseError(resp.second))
        return ApiResult.Ok(s)
    }

    private fun firestoreCommitUrl(): String =
        "https://firestore.googleapis.com/v1/projects/${FirebaseConfig.PROJECT_ID}/databases/(default)/documents:commit"

    private fun docResourceName(relativePath: String): String =
        "projects/${FirebaseConfig.PROJECT_ID}/databases/(default)/documents/$relativePath"

    private fun isFirestorePreconditionError(status: Int, body: String): Boolean {
        if (status == 409 || status == 412) return true
        if (status == 400) {
            val low = body.lowercase()
            return low.contains("failed_precondition")
                || low.contains("already_exists")
                || low.contains("already exists")
                || low.contains("precondition")
                || low.contains("aborted")
                || low.contains("updatetime")
                || low.contains("update_time")
        }
        return false
    }

    private sealed class RemoteUserDocState {
        object NotFound : RemoteUserDocState()
        data class Exists(val updateTime: String, val profile: UserProfile) : RemoteUserDocState()
    }

    private fun fetchUserDocState(session: AuthSession): ApiResult<Pair<AuthSession, RemoteUserDocState>> {
        val (s, resp) = when (val r = authed(session, docUrlFor(session.userId), "GET")) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first == 404) return ApiResult.Ok(s to RemoteUserDocState.NotFound)
        if (resp.first >= 400) return ApiResult.Err(translateFirebaseError(resp.second))
        return try {
            val doc = JSONObject(resp.second)
            val updateTime = doc.optString("updateTime", "").trim()
            val profile = parseProfile(doc.optJSONObject("fields"))
            ApiResult.Ok(s to RemoteUserDocState.Exists(updateTime, profile))
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора профиля: ${e.message}")
        }
    }

    private fun chatDocUrl(chatId: String): String =
        "https://firestore.googleapis.com/v1/projects/${FirebaseConfig.PROJECT_ID}/databases/(default)/documents/chats/$chatId"

    private fun chatMessagesUrl(chatId: String): String =
        "https://firestore.googleapis.com/v1/projects/${FirebaseConfig.PROJECT_ID}/databases/(default)/documents/chats/$chatId/messages"

    private fun releaseCommentsUrl(releaseKey: String): String =
        "https://firestore.googleapis.com/v1/projects/${FirebaseConfig.PROJECT_ID}/databases/(default)/documents/release_comments/$releaseKey/comments"

    fun normalizeFriendCode(raw: String): String =
        raw.filter { it in '0'..'9' }

    fun isValidFriendCode(code: String): Boolean =
        code.length == 8 && code.all { it in '0'..'9' }

    fun generateFriendCode(): String =
        (10_000_000 + secureRandom.nextInt(90_000_000)).toString()

    private fun buildFriendCodeFields(uid: String, code: String, profile: UserProfile): JSONObject {
        val isPrem = profile.isActive()
        val frame = if (isPrem) profile.effectiveAvatarFrame() else "none"
        return JSONObject().apply {
            put("uid", JSONObject().put("stringValue", uid))
            put("friend_code", JSONObject().put("stringValue", code))
            put("nickname", JSONObject().put("stringValue", profile.nickname.trim()))
            put("avatar", JSONObject().put("stringValue", profile.avatarB64))
            put("avatar_url", JSONObject().put("stringValue", ""))
            put("is_premium", JSONObject().put("booleanValue", isPrem))
            put("avatar_frame", JSONObject().put("stringValue", frame))
            put("updated_at", JSONObject().put("integerValue", nowUnix().toString()))
        }
    }

    private fun buildFriendCodePayload(uid: String, code: String, profile: UserProfile): String =
        JSONObject().put("fields", buildFriendCodeFields(uid, code, profile)).toString()

    fun syncFriendCodeProfile(session: AuthSession, profile: UserProfile): ApiResult<AuthSession> {
        val code = normalizeFriendCode(profile.friendCode)
        if (!isValidFriendCode(code)) return ApiResult.Ok(session)
        val payload = buildFriendCodePayload(session.userId, code, profile)
        val url = "${friendCodeDocUrl(code)}?currentDocument.exists=true"
        val (s, resp) = when (val r = authed(session, url, "PATCH", payload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first == 404) return ApiResult.Ok(s)
        if (resp.first >= 400) return ApiResult.Err(translateFirebaseError(resp.second))
        return ApiResult.Ok(s)
    }

    fun ensureFriendCode(session: AuthSession, profile: UserProfile): ApiResult<Pair<AuthSession, String>> {
        synchronized(friendCodeLock) {
            var active = when (val r = ensureFreshSession(session)) {
                is ApiResult.Ok -> r.value
                is ApiResult.Err -> return r
            }
            val commitUrl = firestoreCommitUrl()
            for (attempt in 0 until 8) {
                val (s1, state) = when (val r = fetchUserDocState(active)) {
                    is ApiResult.Ok -> r.value
                    is ApiResult.Err -> return r
                }
                active = s1

                val existingUpdateTime: String?
                val effectiveProfile: UserProfile
                when (state) {
                    is RemoteUserDocState.Exists -> {
                        val remoteCode = normalizeFriendCode(state.profile.friendCode)
                        if (isValidFriendCode(remoteCode)) {
                            return ApiResult.Ok(active to remoteCode)
                        }
                        if (state.updateTime.isBlank()) {
                            return ApiResult.Err("Firestore не вернул updateTime документа пользователя.")
                        }
                        effectiveProfile = state.profile.copy(
                            nickname = state.profile.nickname.ifBlank { profile.nickname },
                            avatarB64 = state.profile.avatarB64.ifBlank { profile.avatarB64 }
                        )
                        existingUpdateTime = state.updateTime
                    }
                    RemoteUserDocState.NotFound -> {
                        effectiveProfile = profile
                        existingUpdateTime = null
                    }
                }

                val candidate = generateFriendCode()
                val userWrite = JSONObject().apply {
                    put("update", JSONObject().apply {
                        put("name", docResourceName("users/${active.userId}"))
                        put("fields", JSONObject().apply {
                            put("friend_code", JSONObject().put("stringValue", candidate))
                        })
                    })
                    if (existingUpdateTime != null) {
                        put("updateMask", JSONObject().apply {
                            put("fieldPaths", JSONArray().put("friend_code"))
                        })
                        put("currentDocument", JSONObject().apply {
                            put("updateTime", existingUpdateTime)
                        })
                    } else {
                        put("currentDocument", JSONObject().apply {
                            put("exists", false)
                        })
                    }
                }
                val fcWrite = JSONObject().apply {
                    put("update", JSONObject().apply {
                        put("name", docResourceName("friend_codes/$candidate"))
                        put("fields", buildFriendCodeFields(active.userId, candidate, effectiveProfile))
                    })
                    put("currentDocument", JSONObject().apply {
                        put("exists", false)
                    })
                }
                val commitPayload = JSONObject().apply {
                    put("writes", JSONArray().put(userWrite).put(fcWrite))
                }.toString()

                val res = authed(active, commitUrl, "POST", commitPayload)
                if (res is ApiResult.Err) return res
                val (s2, resp) = (res as ApiResult.Ok).value
                active = s2
                if (resp.first < 400) {
                    return ApiResult.Ok(active to candidate)
                }
                if (isFirestorePreconditionError(resp.first, resp.second)) {
                    try {
                        Thread.sleep(150L * (attempt + 1))
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                return ApiResult.Err(translateFirebaseError(resp.second))
            }
            return ApiResult.Err("Не удалось сгенерировать уникальный код друга.")
        }
    }

    /** Exact-match lookup by 8-digit `friend_code` (never lists `/users`). */
    fun searchUsersForFriends(session: AuthSession, rawQuery: String): ApiResult<Pair<AuthSession, List<FriendProfile>>> {
        val code = normalizeFriendCode(rawQuery)
        if (code.isEmpty()) return ApiResult.Ok(session to emptyList())
        if (!isValidFriendCode(code)) {
            return ApiResult.Err("Введите ровно 8 цифр кода друга.")
        }
        val (s, resp) = when (val r = authed(session, friendCodeDocUrl(code), "GET")) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first == 404) return ApiResult.Ok(s to emptyList())
        if (resp.first >= 400) return ApiResult.Err(translateFirebaseError(resp.second))
        return try {
            val fields = JSONObject(resp.second).optJSONObject("fields") ?: return ApiResult.Ok(s to emptyList())
            val uid = fields.optJSONObject("uid")?.optString("stringValue", "").orEmpty()
            if (uid.isBlank()) return ApiResult.Ok(s to emptyList())
            if (uid == s.userId) return ApiResult.Err("Это ваш собственный код друга.")
            val isPrem = parseFirestoreBool(fields.optJSONObject("is_premium"))
            val found = FriendProfile(
                uid = uid,
                friendCode = fields.optJSONObject("friend_code")?.optString("stringValue", code).orEmpty().ifBlank { code },
                nickname = fields.optJSONObject("nickname")?.optString("stringValue", "").orEmpty(),
                avatarB64 = fields.optJSONObject("avatar")?.optString("stringValue", "").orEmpty(),
                avatarUrl = fields.optJSONObject("avatar_url")?.optString("stringValue", "").orEmpty(),
                isPremium = isPrem,
                avatarFrame = if (isPrem) {
                    fields.optJSONObject("avatar_frame")?.optString("stringValue", "none").orEmpty().ifBlank { "none" }
                } else "none",
                lastSeen = parseFirestoreLong(fields.optJSONObject("updated_at"))
            )
            ApiResult.Ok(s to listOf(found))
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора кода друга: ${e.message}")
        }
    }

    fun chatIdForUsers(uidA: String, uidB: String): String =
        if (uidA <= uidB) "${uidA}_$uidB" else "${uidB}_$uidA"

    fun fetchChatMessages(session: AuthSession, friendUid: String): ApiResult<Pair<AuthSession, List<ChatMessage>>> {
        val chatId = chatIdForUsers(session.userId, friendUid)
        val (s, resp) = when (val r = authed(session, "${chatMessagesUrl(chatId)}?pageSize=100", "GET")) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first == 404) return ApiResult.Ok(s to emptyList())
        if (resp.first >= 400) return ApiResult.Err(translateFirebaseError(resp.second))
        return try {
            val docs = JSONObject(resp.second).optJSONArray("documents")
            val out = ArrayList<ChatMessage>()
            if (docs != null) {
                for (i in 0 until docs.length()) {
                    val doc = docs.optJSONObject(i) ?: continue
                    val id = doc.optString("name", "").substringAfterLast('/')
                    val fields = doc.optJSONObject("fields") ?: continue
                    val text = fields.optJSONObject("text")?.optString("stringValue", "").orEmpty()
                    if (text.isEmpty()) continue
                    out.add(
                        ChatMessage(
                            id = id,
                            senderUid = fields.optJSONObject("sender_uid")?.optString("stringValue", "").orEmpty(),
                            senderName = fields.optJSONObject("sender_name")?.optString("stringValue", "").orEmpty(),
                            text = text,
                            createdAt = parseFirestoreLong(fields.optJSONObject("created_at"))
                        )
                    )
                }
            }
            out.sortBy { it.createdAt }
            ApiResult.Ok(s to out)
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора сообщений: ${e.message}")
        }
    }

    fun sendChatMessage(
        session: AuthSession,
        friendUid: String,
        senderName: String,
        rawText: String
    ): ApiResult<Pair<AuthSession, ChatMessage>> {
        val text = rawText.trim()
        if (text.isEmpty()) return ApiResult.Err("Введите текст сообщения.")
        if (text.length > 1000) return ApiResult.Err("Сообщение не должно превышать 1000 символов.")
        val chatId = chatIdForUsers(session.userId, friendUid)
        val nowMs = System.currentTimeMillis()
        val cleanName = senderName.trim().take(64)
        val payload = JSONObject().put("fields", JSONObject().apply {
            put("sender_uid", JSONObject().put("stringValue", session.userId))
            put("sender_name", JSONObject().put("stringValue", cleanName))
            put("text", JSONObject().put("stringValue", text))
            put("created_at", JSONObject().put("integerValue", nowMs.toString()))
        }).toString()
        val (s1, resp) = when (val r = authed(session, chatMessagesUrl(chatId), "POST", payload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first >= 400) return ApiResult.Err(translateFirebaseError(resp.second))
        val createdId = try {
            JSONObject(resp.second).optString("name", "").substringAfterLast('/')
        } catch (_: Exception) { "" }
        var active = s1
        val (p0, p1) = if (active.userId <= friendUid) active.userId to friendUid else friendUid to active.userId
        val metaPayload = JSONObject().put("fields", JSONObject().apply {
            put("participants", JSONObject().put("arrayValue", JSONObject().put(
                "values", org.json.JSONArray()
                    .put(JSONObject().put("stringValue", p0))
                    .put(JSONObject().put("stringValue", p1))
            )))
            put("last_message", JSONObject().put("stringValue", text.take(120)))
            put("last_sender_uid", JSONObject().put("stringValue", active.userId))
            put("last_message_at", JSONObject().put("integerValue", nowMs.toString()))
            put("updated_at", JSONObject().put("integerValue", nowMs.toString()))
        }).toString()
        val metaRes = authed(active, chatDocUrl(chatId), "PATCH", metaPayload)
        if (metaRes is ApiResult.Ok) active = metaRes.value.first
        return ApiResult.Ok(
            active to ChatMessage(
                id = createdId,
                senderUid = session.userId,
                senderName = cleanName,
                text = text,
                createdAt = nowMs
            )
        )
    }

    /** Strictly scopes comments to a single season/release. */
    fun releaseCommentKey(release: AnimeRelease): String? {
        val sh = release.effectiveShikimoriId()
        if (sh != null && sh > 0L) return "shiki_$sh"
        if (release.source == AnimeSource.AniLiberty && release.id > 0L) return "al_${release.id}"
        return null
    }

    fun fetchReleaseComments(
        session: AuthSession?,
        releaseKey: String
    ): ApiResult<Pair<AuthSession?, List<ReleaseComment>>> {
        val cleanKey = releaseKey.trim()
        if (cleanKey.isEmpty()) return ApiResult.Ok(session to emptyList())
        val url = "${releaseCommentsUrl(cleanKey)}?pageSize=100"
        val (nextSess, status, body) = if (session != null) {
            when (val r = authed(session, url, "GET")) {
                is ApiResult.Ok -> Triple(r.value.first, r.value.second.first, r.value.second.second)
                is ApiResult.Err -> return r
            }
        } else {
            when (val r = executeHttp(url, "GET")) {
                is ApiResult.Ok -> Triple(null, r.value.first, r.value.second)
                is ApiResult.Err -> return r
            }
        }
        if (status == 404) return ApiResult.Ok(nextSess to emptyList())
        if (status >= 400) return ApiResult.Err(translateFirebaseError(body))
        return try {
            val docs = JSONObject(body).optJSONArray("documents")
            val out = ArrayList<ReleaseComment>()
            if (docs != null) {
                for (i in 0 until docs.length()) {
                    val doc = docs.optJSONObject(i) ?: continue
                    val id = doc.optString("name", "").substringAfterLast('/')
                    val fields = doc.optJSONObject("fields") ?: continue
                    val docKey = fields.optJSONObject("release_key")?.optString("stringValue", "").orEmpty()
                    if (docKey != cleanKey) continue
                    val text = fields.optJSONObject("text")?.optString("stringValue", "").orEmpty()
                    if (text.isEmpty()) continue
                    out.add(
                        ReleaseComment(
                            id = id,
                            releaseKey = docKey,
                            authorUid = fields.optJSONObject("author_uid")?.optString("stringValue", "").orEmpty(),
                            authorName = fields.optJSONObject("author_name")?.optString("stringValue", "").orEmpty().ifBlank { "Аноним" },
                            authorAvatar = fields.optJSONObject("author_avatar")?.optString("stringValue", "").orEmpty(),
                            authorPremium = parseFirestoreBool(fields.optJSONObject("author_premium")),
                            text = text,
                            createdAt = parseFirestoreLong(fields.optJSONObject("created_at"))
                        )
                    )
                }
            }
            out.sortByDescending { it.createdAt }
            ApiResult.Ok(nextSess to out)
        } catch (e: Exception) {
            ApiResult.Err("Ошибка разбора комментариев: ${e.message}")
        }
    }

    fun postReleaseComment(
        session: AuthSession,
        profile: UserProfile,
        releaseKey: String,
        rawText: String
    ): ApiResult<Pair<AuthSession, ReleaseComment>> {
        val cleanKey = releaseKey.trim()
        if (cleanKey.isEmpty()) return ApiResult.Err("Не определён идентификатор сезона.")
        val text = rawText.trim()
        if (text.isEmpty()) return ApiResult.Err("Введите текст комментария.")
        if (text.length > 1000) return ApiResult.Err("Комментарий не должен превышать 1000 символов.")
        val nowMs = System.currentTimeMillis()
        val authorName = profile.nickname.trim().take(64).ifEmpty {
            if (isValidFriendCode(profile.friendCode)) "ID ${profile.friendCode.trim()}" else "Пользователь"
        }
        val authorAvatar = if (profile.avatarB64.length <= 64) profile.avatarB64 else ""
        val authorPremium = profile.isActive()
        val payload = JSONObject().put("fields", JSONObject().apply {
            put("release_key", JSONObject().put("stringValue", cleanKey))
            put("author_uid", JSONObject().put("stringValue", session.userId))
            put("author_name", JSONObject().put("stringValue", authorName))
            put("author_avatar", JSONObject().put("stringValue", authorAvatar))
            put("author_premium", JSONObject().put("booleanValue", authorPremium))
            put("text", JSONObject().put("stringValue", text))
            put("created_at", JSONObject().put("integerValue", nowMs.toString()))
        }).toString()
        val (s, resp) = when (val r = authed(session, releaseCommentsUrl(cleanKey), "POST", payload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first >= 400) return ApiResult.Err(translateFirebaseError(resp.second))
        val createdId = try {
            JSONObject(resp.second).optString("name", "").substringAfterLast('/')
        } catch (_: Exception) { "" }
        return ApiResult.Ok(
            s to ReleaseComment(
                id = createdId,
                releaseKey = cleanKey,
                authorUid = session.userId,
                authorName = authorName,
                authorAvatar = authorAvatar,
                authorPremium = authorPremium,
                text = text,
                createdAt = nowMs
            )
        )
    }

    fun deleteReleaseComment(session: AuthSession, releaseKey: String, commentId: String): ApiResult<AuthSession> {
        val url = "${releaseCommentsUrl(releaseKey.trim())}/${commentId.trim()}"
        val (s, resp) = when (val r = authed(session, url, "DELETE")) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first >= 400 && resp.first != 404) return ApiResult.Err(translateFirebaseError(resp.second))
        return ApiResult.Ok(s)
    }

    fun fetchFriendsList(session: AuthSession): ApiResult<Pair<AuthSession, List<FriendProfile>>> {
        val (s0, resp) = when (val r = authed(session, friendsColUrl(session.userId), "GET")) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first == 404) return ApiResult.Ok(s0 to emptyList())
        if (resp.first >= 400) return ApiResult.Err(translateFirebaseError(resp.second))

        var active = s0
        val relations = ArrayList<Triple<String, String, Long>>()
        try {
            val docs = JSONObject(resp.second).optJSONArray("documents")
            if (docs != null) {
                for (i in 0 until docs.length()) {
                    val doc = docs.optJSONObject(i) ?: continue
                    val fuid = doc.optString("name", "").substringAfterLast('/')
                    if (fuid.isBlank()) continue
                    val fields = doc.optJSONObject("fields")
                    val st = fields?.optJSONObject("status")?.optString("stringValue", "accepted") ?: "accepted"
                    val created = fields?.optJSONObject("created_at")?.optString("integerValue", "0")?.toLongOrNull() ?: 0L
                    relations.add(Triple(fuid, st, created))
                }
            }
        } catch (e: Exception) {
            return ApiResult.Err("Ошибка разбора списка друзей: ${e.message}")
        }

        val out = ArrayList<FriendProfile>(relations.size)
        for ((fuid, st, created) in relations) {
            val uRes = authed(active, docUrlFor(fuid), "GET")
            if (uRes is ApiResult.Ok) {
                active = uRes.value.first
                val (uCode, uBody) = uRes.value.second
                if (uCode < 400) {
                    try {
                        val fields = JSONObject(uBody).optJSONObject("fields")
                        out.add(parseFriendUserDoc(fuid, fields, st, created))
                        continue
                    } catch (_: Exception) {}
                }
            }
            out.add(FriendProfile(uid = fuid, status = st, createdAt = created))
        }

        out.sortWith(compareBy<FriendProfile> {
            when (it.status) {
                "pending_in" -> 0
                "accepted" -> 1
                "pending_out" -> 2
                else -> 3
            }
        }.thenByDescending { it.lastSeen })

        return ApiResult.Ok(active to out)
    }

    fun sendFriendRequest(session: AuthSession, targetUid: String): ApiResult<AuthSession> {
        if (targetUid == session.userId) return ApiResult.Err("Нельзя добавить себя в друзья.")
        val now = nowUnix()
        val outPayload = JSONObject().put("fields", JSONObject()
            .put("status", JSONObject().put("stringValue", "pending_out"))
            .put("created_at", JSONObject().put("integerValue", now.toString()))).toString()
        val (s1, r1) = when (val r = authed(session, friendDocUrl(session.userId, targetUid), "PATCH", outPayload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (r1.first >= 400) return ApiResult.Err(translateFirebaseError(r1.second))

        val inPayload = JSONObject().put("fields", JSONObject()
            .put("status", JSONObject().put("stringValue", "pending_in"))
            .put("created_at", JSONObject().put("integerValue", now.toString()))).toString()
        val (s2, r2) = when (val r = authed(s1, friendDocUrl(targetUid, s1.userId), "PATCH", inPayload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (r2.first >= 400) return ApiResult.Err(translateFirebaseError(r2.second))
        return ApiResult.Ok(s2)
    }

    fun acceptFriendRequest(session: AuthSession, friendUid: String): ApiResult<AuthSession> {
        val now = nowUnix()
        val payload = JSONObject().put("fields", JSONObject()
            .put("status", JSONObject().put("stringValue", "accepted"))
            .put("created_at", JSONObject().put("integerValue", now.toString()))).toString()
        val (s1, r1) = when (val r = authed(session, friendDocUrl(session.userId, friendUid), "PATCH", payload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (r1.first >= 400) return ApiResult.Err(translateFirebaseError(r1.second))

        val (s2, r2) = when (val r = authed(s1, friendDocUrl(friendUid, s1.userId), "PATCH", payload)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (r2.first >= 400) return ApiResult.Err(translateFirebaseError(r2.second))
        return ApiResult.Ok(s2)
    }

    fun removeFriendOrRequest(session: AuthSession, friendUid: String): ApiResult<AuthSession> {
        val (s1, r1) = when (val r = authed(session, friendDocUrl(session.userId, friendUid), "DELETE")) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (r1.first >= 400 && r1.first != 404) return ApiResult.Err(translateFirebaseError(r1.second))

        val (s2, r2) = when (val r = authed(s1, friendDocUrl(friendUid, s1.userId), "DELETE")) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (r2.first >= 400 && r2.first != 404) return ApiResult.Err(translateFirebaseError(r2.second))
        return ApiResult.Ok(s2)
    }

    /** Saves or updates a trusted 2FA device entry in `users/{uid}.trusted_devices` in Firestore. */
    fun pushTrustedDevice(
        session: AuthSession,
        deviceId: String,
        deviceName: String,
        trustedUntil: Long
    ): ApiResult<AuthSession> {
        val cleanId = deviceId.trim()
        if (cleanId.isEmpty()) return ApiResult.Ok(session)
        val now = nowUnix()
        val docUrl = docUrlFor(session.userId)
        val devicesFields = JSONObject()
        var active = session

        val existingRes = authed(session, docUrl, "GET")
        if (existingRes is ApiResult.Ok) {
            active = existingRes.value.first
            val (st, body) = existingRes.value.second
            if (st == 200) {
                try {
                    val existing = JSONObject(body)
                        .optJSONObject("fields")
                        ?.optJSONObject("trusted_devices")
                        ?.optJSONObject("mapValue")
                        ?.optJSONObject("fields")
                    if (existing != null) {
                        val keys = existing.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            devicesFields.put(k, existing.get(k))
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }

        devicesFields.put(
            cleanId,
            JSONObject().put(
                "mapValue",
                JSONObject().put(
                    "fields",
                    JSONObject()
                        .put("trusted_device_id", JSONObject().put("stringValue", cleanId))
                        .put("device_name", JSONObject().put("stringValue", deviceName.trim()))
                        .put("trusted_until", JSONObject().put("integerValue", trustedUntil.toString()))
                        .put("updated_at", JSONObject().put("integerValue", now.toString()))
                )
            )
        )

        val payload = JSONObject().put(
            "fields",
            JSONObject().put(
                "trusted_devices",
                JSONObject().put("mapValue", JSONObject().put("fields", devicesFields))
            )
        ).toString()
        val (s2, resp) = when (
            val r = authed(active, "$docUrl?updateMask.fieldPaths=trusted_devices", "PATCH", payload)
        ) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (resp.first >= 400) return ApiResult.Err(translateFirebaseError(resp.second))
        return ApiResult.Ok(s2)
    }
}

data class CurrentWatchingInfo(
    val title: String = "",
    val episode: Int = 0,
    val episodesTotal: Int = 0,
    val posterUrl: String = "",
    val updatedAt: Long = 0L,
    val shikimoriId: Long = 0L,
    val animeId: Long = 0L,
    val source: String = "AniLiberty"
)

data class FriendWatchingItem(
    val title: String = "",
    val currentEpisode: Int = 0,
    val episodesTotal: Int = 0,
    val posterUrl: String = "",
    val shikimoriId: Long = 0L,
    val animeId: Long = 0L,
    val source: String = "AniLiberty"
)

data class ChatMessage(
    val id: String = "",
    val senderUid: String = "",
    val senderName: String = "",
    val text: String = "",
    val createdAt: Long = 0L
)

data class ReleaseComment(
    val id: String = "",
    val releaseKey: String = "",
    val authorUid: String = "",
    val authorName: String = "",
    val authorAvatar: String = "",
    val authorPremium: Boolean = false,
    val text: String = "",
    val createdAt: Long = 0L
)

data class FriendProfile(
    val uid: String = "",
    val friendCode: String = "",
    val nickname: String = "",
    val email: String = "",
    val avatarB64: String = "",
    val avatarUrl: String = "",
    val isPremium: Boolean = false,
    val tier: String = "free",
    val lastSeen: Long = 0L,
    val status: String = "",
    val createdAt: Long = 0L,
    val hideWatchingStatus: Boolean = false,
    val currentWatching: CurrentWatchingInfo? = null,
    val watchingList: List<FriendWatchingItem> = emptyList(),
    val allEntries: List<WatchedEntry> = emptyList(),
    val avatarFrame: String = "none",
    val watchStreakDays: Int = 0
) {
    fun displayName(): String = nickname.trim().ifEmpty {
        friendCode.trim().takeIf { FirebaseClient.isValidFriendCode(it) }
            ?: email.trim().ifEmpty { "Пользователь" }
    }
    fun isOnlineRecently(): Boolean = lastSeen > 0L && (nowUnix() - lastSeen) <= 900L
}