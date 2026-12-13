package com.aniliberty.tracker

import android.content.Context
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

data class CloudSnapshot(
    val entries: MutableList<WatchedEntry>?,
    val updatedAt: Long
)

sealed class ApiResult<out T> {
    data class Ok<T>(val value: T) : ApiResult<T>()
    data class Err(val message: String) : ApiResult<Nothing>()
}

object FirebaseClient {
    private const val PREFS_NAME = "aniliberty_auth"
    private const val KEY_EMAIL = "email"
    private const val KEY_USER_ID = "user_id"
    private const val KEY_ID_TOKEN = "id_token"
    private const val KEY_REFRESH_TOKEN = "refresh_token"
    private const val KEY_EXPIRES_AT = "expires_at_unix"
    private const val USER_AGENT = "LainyAnimeTracker/1.6.0"

    fun loadSession(context: Context): AuthSession? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val userId = prefs.getString(KEY_USER_ID, null) ?: return null
        val idToken = prefs.getString(KEY_ID_TOKEN, null) ?: return null
        val refreshToken = prefs.getString(KEY_REFRESH_TOKEN, null) ?: return null
        val email = prefs.getString(KEY_EMAIL, "") ?: ""
        val expiresAt = prefs.getLong(KEY_EXPIRES_AT, 0L)
        if (userId.isBlank() || refreshToken.isBlank()) return null
        return AuthSession(email, userId, idToken, refreshToken, expiresAt)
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
        val code = msg.substringBefore(':').trim()
        return when (code) {
            "EMAIL_NOT_FOUND" -> "Пользователь с такой почтой не найден."
            "INVALID_PASSWORD" -> "Неверный пароль."
            "INVALID_LOGIN_CREDENTIALS" -> "Неверный Email или пароль."
            "EMAIL_EXISTS" -> "Этот Email уже зарегистрирован."
            "INVALID_EMAIL" -> "Некорректный формат Email."
            "WEAK_PASSWORD" -> "Пароль слишком слабый (минимум 6 символов)."
            "USER_DISABLED" -> "Аккаунт отключён."
            "TOO_MANY_ATTEMPTS_TRY_LATER" -> "Слишком много попыток. Попробуйте позже."
            else -> "Ошибка Firebase: $msg"
        }
    }

    private fun executeHttp(
        urlStr: String,
        method: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null
    ): ApiResult<Pair<Int, String>> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 7000
                readTimeout = 12000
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
            ApiResult.Ok(code to text)
        } catch (e: Exception) {
            ApiResult.Err("Нет связи с сервером: ${e.message ?: "ошибка сети"}")
        } finally {
            conn?.disconnect()
        }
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
        val url = "https://identitytoolkit.googleapis.com/v1/accounts:sendOobCode?key=${FirebaseConfig.API_KEY}"
        val payload = JSONObject().apply {
            put("requestType", "PASSWORD_RESET")
            put("email", email.trim())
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
        if (status == 404) return ApiResult.Ok(active to CloudSnapshot(null, 0L))
        if (status >= 400) return ApiResult.Err(translateFirebaseError(body))

        return try {
            val doc = JSONObject(body)
            val fields = doc.optJSONObject("fields")
            val updatedAtStr = fields?.optJSONObject("updated_at")?.optString("integerValue", "0") ?: "0"
            val updatedAt = updatedAtStr.toLongOrNull() ?: 0L
            val rawJson = fields
                ?.optJSONObject("watched_json")
                ?.optStringOrNull("stringValue")
                ?: return ApiResult.Ok(active to CloudSnapshot(null, updatedAt))
            val entries = WatchedEntry.listFromJsonString(rawJson)
            ApiResult.Ok(active to CloudSnapshot(entries, updatedAt))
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
        val url = "${firestoreDocUrl(active.userId)}?updateMask.fieldPaths=watched_json&updateMask.fieldPaths=updated_at"
        val ts = if (updatedAt > 0L) updatedAt else nowUnix()
        val watchedJson = WatchedEntry.listToJsonString(entries)
        val payload = JSONObject().apply {
            put("fields", JSONObject().apply {
                put("watched_json", JSONObject().put("stringValue", watchedJson))
                put("updated_at", JSONObject().put("integerValue", ts.toString()))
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

        // 1. Delete user's Firestore document (ignore 404 if document doesn't exist yet)
        val docUrl = firestoreDocUrl(active.userId)
        var fsResp = when (val r = executeHttp(docUrl, "DELETE", mapOf("Authorization" to "Bearer ${active.idToken}"))) {
            is ApiResult.Ok -> r.value
            is ApiResult.Err -> return r
        }
        if (fsResp.first == 401) {
            active = when (val r = refreshSession(active)) {
                is ApiResult.Ok -> r.value
                is ApiResult.Err -> return r
            }
            fsResp = when (val r = executeHttp(docUrl, "DELETE", mapOf("Authorization" to "Bearer ${active.idToken}"))) {
                is ApiResult.Ok -> r.value
                is ApiResult.Err -> return r
            }
        }
        if (fsResp.first >= 400 && fsResp.first != 404) {
            return ApiResult.Err(translateFirebaseError(fsResp.second))
        }

        // 2. Delete Firebase Auth account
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
}
