use std::fs;
use std::io::Read;
use std::net::{SocketAddr, ToSocketAddrs};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Mutex, OnceLock};
use std::thread;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use serde_json::json;

use crate::firebase_config::FirebaseConfig;
use crate::models::{
    normalize_timestamp_secs, AgeRating, AnimeName, AnimeRelease, AnimeSource, Poster,
    ReleaseType, WatchedEntry,
};
use crate::storage;

const USER_AGENT: &str = concat!("LainyAnimeTracker/", env!("CARGO_PKG_VERSION"));
pub const CLOUD_BACKEND_URL: &str = "https://functions.yandexcloud.net/d4evspshn7e16uffl7tp";
const CONNECT_TLS_TIMEOUT_SECS: u64 = 15;
const READ_TIMEOUT_SECS: u64 = 20;
const WRITE_TIMEOUT_SECS: u64 = 15;
const RETRY_DELAYS_MS: [u64; 3] = [700, 1500, 3000];
pub const AUTH_NETWORK_ERROR_MSG: &str =
    "Не удалось подключиться к серверу авторизации. Проверьте интернет и повторите попытку";

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AuthSession {
    pub email: String,
    pub user_id: String,
    pub id_token: String,
    pub refresh_token: String,
    pub expires_at_unix: u64,
}

impl AuthSession {
    pub fn is_expiring_soon(&self) -> bool {
        now_unix() + 60 >= self.expires_at_unix
    }
}

pub fn now_unix() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

pub fn load_session() -> Option<AuthSession> {
    let raw = fs::read_to_string(storage::auth_session_path()).ok()?;
    serde_json::from_str::<AuthSession>(&raw).ok()
}

pub fn save_session(session: &AuthSession) -> Result<(), String> {
    let json = serde_json::to_string_pretty(session)
        .map_err(|e| format!("Ошибка сериализации сессии: {e}"))?;
    fs::write(storage::auth_session_path(), json.as_bytes())
        .map_err(|e| format!("Не удалось сохранить сессию: {e}"))
}

pub fn clear_session() {
    let _ = fs::remove_file(storage::auth_session_path());
}

struct Ipv4FallbackResolver {
    force_ipv4_only: bool,
}

impl ureq::Resolver for Ipv4FallbackResolver {
    fn resolve(&self, netloc: &str) -> std::io::Result<Vec<SocketAddr>> {
        let mut addrs: Vec<SocketAddr> = netloc.to_socket_addrs()?.collect();
        if self.force_ipv4_only {
            let v4: Vec<SocketAddr> = addrs.iter().copied().filter(|a| a.is_ipv4()).collect();
            if !v4.is_empty() {
                return Ok(v4);
            }
        } else {
            // Prefer IPv4 before IPv6 to avoid Windows IPv6 blackhole timeouts (os error 10060).
            addrs.sort_by_key(|a| if a.is_ipv4() { 0u8 } else { 1u8 });
        }
        Ok(addrs)
    }
}

fn build_agent(force_ipv4_only: bool) -> ureq::Agent {
    ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(CONNECT_TLS_TIMEOUT_SECS))
        .timeout_read(Duration::from_secs(READ_TIMEOUT_SECS))
        .timeout_write(Duration::from_secs(WRITE_TIMEOUT_SECS))
        .resolver(Ipv4FallbackResolver { force_ipv4_only })
        .user_agent(USER_AGENT)
        .build()
}

/// Strips URL query parameters (e.g. `?key=AIzaSy...`) and any Firebase API key tokens
/// so sensitive keys never appear in UI error messages.
pub fn sanitize_error_text(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let chars: Vec<char> = raw.chars().collect();
    let mut i = 0;
    while i < chars.len() {
        // Detect URL query start `?` inside an http(s) URL or `key=` parameter
        if chars[i] == '?' {
            let tail: String = chars[i + 1..chars.len().min(i + 24)].iter().collect();
            let tail_lower = tail.to_ascii_lowercase();
            let lookback_start = i.saturating_sub(80);
            let lookback: String = chars[lookback_start..i].iter().collect();
            let in_url = lookback.contains("http://")
                || lookback.contains("https://")
                || lookback.contains(".googleapis.com")
                || tail_lower.starts_with("key=")
                || tail_lower.contains("aizasy");
            if in_url {
                // Skip until whitespace or closing delimiter
                i += 1;
                while i < chars.len()
                    && !chars[i].is_whitespace()
                    && !matches!(chars[i], '"' | '\'' | ')' | ']' | '>' | ',' | ';')
                {
                    i += 1;
                }
                continue;
            }
        }
        // Also redact bare `AIza...` tokens if present outside a URL query
        if i + 4 <= chars.len()
            && chars[i] == 'A'
            && chars[i + 1] == 'I'
            && chars[i + 2] == 'z'
            && chars[i + 3] == 'a'
        {
            out.push_str("[hidden]");
            i += 4;
            while i < chars.len()
                && (chars[i].is_ascii_alphanumeric() || matches!(chars[i], '_' | '-'))
            {
                i += 1;
            }
            continue;
        }
        out.push(chars[i]);
        i += 1;
    }
    out
}

pub fn is_network_error(err: &str) -> bool {
    let lower = err.to_lowercase();
    lower.contains("не удалось подключиться")
        || lower.contains("нет связи с сервером")
        || lower.contains("timed out")
        || lower.contains("timeout")
        || lower.contains("10060")
        || lower.contains("dns")
        || lower.contains("connection")
        || lower.contains("офлайн")
}

#[derive(Deserialize)]
struct FirebaseErrorBody {
    error: Option<FirebaseErrorDetail>,
}

#[derive(Deserialize)]
struct FirebaseErrorDetail {
    message: Option<String>,
}

fn translate_firebase_error(raw: &str) -> String {
    let msg = serde_json::from_str::<FirebaseErrorBody>(raw)
        .ok()
        .and_then(|b| b.error)
        .and_then(|e| e.message)
        .unwrap_or_else(|| raw.to_string());

    let clean_msg = sanitize_error_text(&msg);
    let code = clean_msg.split(':').next().unwrap_or(&clean_msg).trim();
    match code {
        "EMAIL_NOT_FOUND" => "Пользователь с такой почтой не найден.".to_string(),
        "INVALID_PASSWORD" => "Неверный пароль.".to_string(),
        "INVALID_LOGIN_CREDENTIALS" => "Неверный Email или пароль.".to_string(),
        "EMAIL_EXISTS" => "Этот Email уже зарегистрирован.".to_string(),
        "INVALID_EMAIL" => "Некорректный формат Email.".to_string(),
        "WEAK_PASSWORD" => "Пароль слишком слабый (минимум 6 символов).".to_string(),
        "USER_DISABLED" => "Аккаунт отключён.".to_string(),
        "TOO_MANY_ATTEMPTS_TRY_LATER" => {
            "Слишком много попыток. Попробуйте позже.".to_string()
        }
        "CREDENTIAL_TOO_OLD_LOGIN_AGAIN" => {
            "Для безопасности сначала выйдите из аккаунта, войдите заново и повторите удаление"
                .to_string()
        }
        _ => format!("Ошибка Firebase: {clean_msg}"),
    }
}

#[allow(dead_code)]
enum TransportAttempt {
    Http(u16, String),
    RetryableNetwork(String),
}

fn read_ureq_attempt(res: Result<ureq::Response, ureq::Error>) -> TransportAttempt {
    match res {
        Ok(resp) => {
            let status = resp.status();
            let mut body = String::new();
            match resp
                .into_reader()
                .take(2 * 1024 * 1024)
                .read_to_string(&mut body)
            {
                Ok(_) => TransportAttempt::Http(status, body),
                Err(e) => TransportAttempt::RetryableNetwork(sanitize_error_text(&e.to_string())),
            }
        }
        Err(ureq::Error::Status(status, resp)) => {
            let mut body = String::new();
            let _ = resp
                .into_reader()
                .take(1024 * 1024)
                .read_to_string(&mut body);
            TransportAttempt::Http(status, body)
        }
        Err(ureq::Error::Transport(t)) => {
            TransportAttempt::RetryableNetwork(sanitize_error_text(&t.to_string()))
        }
    }
}

fn execute_with_retry<F>(mut make_call: F) -> Result<(u16, String), String>
where
    F: FnMut(&ureq::Agent) -> Result<ureq::Response, ureq::Error>,
{
    let total_attempts = 1 + RETRY_DELAYS_MS.len();
    for attempt in 0..total_attempts {
        // Attempt 0 prefers IPv4; retries force IPv4-only to bypass IPv6 timeouts (os error 10060).
        let force_ipv4 = attempt > 0;
        let ag = build_agent(force_ipv4);
        match read_ureq_attempt(make_call(&ag)) {
            TransportAttempt::Http(status, body) => return Ok((status, body)),
            TransportAttempt::RetryableNetwork(_) => {
                if attempt < RETRY_DELAYS_MS.len() {
                    thread::sleep(Duration::from_millis(RETRY_DELAYS_MS[attempt]));
                }
            }
        }
    }
    Err(AUTH_NETWORK_ERROR_MSG.to_string())
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct AuthResponse {
    id_token: String,
    refresh_token: String,
    expires_in: String,
    local_id: String,
    email: Option<String>,
}

pub fn sign_in(
    config: &FirebaseConfig,
    email: &str,
    password: &str,
) -> Result<AuthSession, String> {
    if !config.is_configured() {
        return Err("Firebase API_KEY и PROJECT_ID не настроены.".to_string());
    }
    let url = format!(
        "https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key={}",
        config.api_key
    );
    let payload = json!({
        "email": email.trim(),
        "password": password,
        "returnSecureToken": true
    });
    let body_str = payload.to_string();
    let (status, body) = execute_with_retry(|ag| {
        ag.post(&url)
            .set("Content-Type", "application/json")
            .send_string(&body_str)
    })?;
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    let parsed: AuthResponse =
        serde_json::from_str(&body).map_err(|e| format!("Ошибка разбора ответа входа: {e}"))?;
    let ttl = parsed.expires_in.parse::<u64>().unwrap_or(3600);
    Ok(AuthSession {
        email: parsed.email.unwrap_or_else(|| email.trim().to_string()),
        user_id: parsed.local_id,
        id_token: parsed.id_token,
        refresh_token: parsed.refresh_token,
        expires_at_unix: now_unix() + ttl,
    })
}

pub fn sign_up(
    config: &FirebaseConfig,
    email: &str,
    password: &str,
) -> Result<AuthSession, String> {
    if !config.is_configured() {
        return Err("Firebase API_KEY и PROJECT_ID не настроены.".to_string());
    }
    let url = format!(
        "https://identitytoolkit.googleapis.com/v1/accounts:signUp?key={}",
        config.api_key
    );
    let payload = json!({
        "email": email.trim(),
        "password": password,
        "returnSecureToken": true
    });
    let body_str = payload.to_string();
    let (status, body) = execute_with_retry(|ag| {
        ag.post(&url)
            .set("Content-Type", "application/json")
            .send_string(&body_str)
    })?;
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    let parsed: AuthResponse = serde_json::from_str(&body)
        .map_err(|e| format!("Ошибка разбора ответа регистрации: {e}"))?;
    let ttl = parsed.expires_in.parse::<u64>().unwrap_or(3600);
    Ok(AuthSession {
        email: parsed.email.unwrap_or_else(|| email.trim().to_string()),
        user_id: parsed.local_id,
        id_token: parsed.id_token,
        refresh_token: parsed.refresh_token,
        expires_at_unix: now_unix() + ttl,
    })
}

pub fn send_password_reset(config: &FirebaseConfig, email: &str) -> Result<(), String> {
    if !config.is_configured() {
        return Err("Firebase API_KEY и PROJECT_ID не настроены.".to_string());
    }
    let clean_email = email.trim();

    // 1. Сначала пробуем отправить красивое HTML-письмо через Yandex Cloud Function
    let cloud_url = format!("{CLOUD_BACKEND_URL}?route=api/auth/reset-password");
    let cloud_payload = json!({
        "email": clean_email
    })
    .to_string();

    if let Ok((status, body)) = execute_with_retry(|ag| {
        ag.post(&cloud_url)
            .set("Content-Type", "application/json")
            .send_string(&cloud_payload)
    }) {
        if (200..300).contains(&status) {
            if let Ok(v) = serde_json::from_str::<serde_json::Value>(&body) {
                if v.get("ok").and_then(|x| x.as_bool()) == Some(true) {
                    return Ok(());
                }
            }
        } else if status == 400 || status == 429 {
            return Err(extract_cloud_error(&body, status));
        }
    }

    // 2. Резервный вариант: стандартное письмо Firebase
    let url = format!(
        "https://identitytoolkit.googleapis.com/v1/accounts:sendOobCode?key={}",
        config.api_key
    );
    let payload = json!({
        "requestType": "PASSWORD_RESET",
        "email": clean_email
    });
    let body_str = payload.to_string();
    let (status, body) = execute_with_retry(|ag| {
        ag.post(&url)
            .set("Content-Type", "application/json")
            .send_string(&body_str)
    })?;
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    Ok(())
}

#[derive(Deserialize)]
struct RefreshResponse {
    id_token: String,
    refresh_token: String,
    expires_in: String,
    user_id: String,
}

pub fn refresh_session(
    config: &FirebaseConfig,
    session: &AuthSession,
) -> Result<AuthSession, String> {
    let url = format!(
        "https://securetoken.googleapis.com/v1/token?key={}",
        config.api_key
    );
    let (status, body) = execute_with_retry(|ag| {
        ag.post(&url).send_form(&[
            ("grant_type", "refresh_token"),
            ("refresh_token", &session.refresh_token),
        ])
    })?;
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    let parsed: RefreshResponse = serde_json::from_str(&body)
        .map_err(|e| format!("Ошибка обновления токена: {e}"))?;
    let ttl = parsed.expires_in.parse::<u64>().unwrap_or(3600);
    Ok(AuthSession {
        email: session.email.clone(),
        user_id: parsed.user_id,
        id_token: parsed.id_token,
        refresh_token: parsed.refresh_token,
        expires_at_unix: now_unix() + ttl,
    })
}

fn ensure_fresh_session(
    config: &FirebaseConfig,
    session: &AuthSession,
) -> Result<AuthSession, String> {
    if session.is_expiring_soon() {
        refresh_session(config, session)
    } else {
        Ok(session.clone())
    }
}

#[derive(Debug, Clone)]
pub struct CloudSnapshot {
    pub entries: Option<Vec<WatchedEntry>>,
    pub updated_at: u64,
    pub daily_anime: Option<storage::DailyAnimeState>,
}

#[derive(Deserialize)]
struct FirestoreDoc {
    fields: Option<FirestoreFields>,
}

#[derive(Deserialize)]
struct FirestoreFields {
    watched_json: Option<FirestoreStringVal>,
    updated_at: Option<FirestoreIntVal>,
    daily_anime: Option<serde_json::Value>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct FirestoreStringVal {
    string_value: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct FirestoreIntVal {
    integer_value: Option<String>,
}

fn fs_str(fields: &serde_json::Map<String, serde_json::Value>, key: &str) -> Option<String> {
    fields
        .get(key)
        .and_then(|v| v.get("stringValue"))
        .and_then(|v| v.as_str())
        .map(|s| s.to_string())
        .filter(|s| !s.trim().is_empty())
}

fn fs_u64(fields: &serde_json::Map<String, serde_json::Value>, key: &str) -> Option<u64> {
    let val = fields.get(key)?;
    if let Some(s) = val.get("integerValue").and_then(|v| v.as_str()) {
        return s.trim().parse::<u64>().ok();
    }
    if let Some(n) = val.get("integerValue").and_then(|v| v.as_u64()) {
        return Some(n);
    }
    if let Some(d) = val.get("doubleValue").and_then(|v| v.as_f64()) {
        if d.is_finite() && d >= 0.0 {
            return Some(d as u64);
        }
    }
    None
}

fn fs_f32(fields: &serde_json::Map<String, serde_json::Value>, key: &str) -> Option<f32> {
    let val = fields.get(key)?;
    if let Some(d) = val.get("doubleValue").and_then(|v| v.as_f64()) {
        if d.is_finite() {
            return Some(d as f32);
        }
    }
    if let Some(s) = val.get("integerValue").and_then(|v| v.as_str()) {
        if let Ok(f) = s.trim().parse::<f32>() {
            return Some(f);
        }
    }
    None
}

fn fs_str_vec(fields: &serde_json::Map<String, serde_json::Value>, key: &str) -> Vec<String> {
    fields
        .get(key)
        .and_then(|v| v.get("arrayValue"))
        .and_then(|v| v.get("values"))
        .and_then(|v| v.as_array())
        .map(|arr| {
            arr.iter()
                .filter_map(|item| item.get("stringValue").and_then(|s| s.as_str()))
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
                .collect()
        })
        .unwrap_or_default()
}

pub fn daily_anime_to_firestore_value(state: &storage::DailyAnimeState) -> serde_json::Value {
    let mut map = serde_json::Map::new();
    map.insert("date".into(), json!({ "stringValue": state.date }));
    map.insert(
        "rerolls_used".into(),
        json!({ "integerValue": state.rerolls_used.to_string() }),
    );
    map.insert(
        "updated_at".into(),
        json!({ "integerValue": normalize_timestamp_secs(state.updated_at).to_string() }),
    );

    if let Some(rel) = &state.anime {
        let mut rf = serde_json::Map::new();
        rf.insert("id".into(), json!({ "integerValue": rel.id.to_string() }));
        let src_str = match rel.source {
            AnimeSource::AniLiberty => "AniLiberty",
            AnimeSource::Shikimori => "Shikimori",
        };
        rf.insert("source".into(), json!({ "stringValue": src_str }));
        rf.insert("main_title".into(), json!({ "stringValue": rel.name.main }));
        if let Some(en) = rel.name.english.as_deref().filter(|s| !s.trim().is_empty()) {
            rf.insert("english_title".into(), json!({ "stringValue": en }));
        }
        if let Some(rt) = rel.type_label() {
            rf.insert("release_type".into(), json!({ "stringValue": rt }));
        }
        if let Some(y) = rel.year {
            rf.insert("year".into(), json!({ "integerValue": y.to_string() }));
        }
        if let Some(ep) = rel.episodes_total {
            rf.insert(
                "episodes_total".into(),
                json!({ "integerValue": ep.to_string() }),
            );
        }
        if let Some(age) = rel
            .age_rating
            .as_ref()
            .and_then(|a| a.label.as_deref())
            .filter(|s| !s.trim().is_empty())
        {
            rf.insert("age_rating".into(), json!({ "stringValue": age }));
        }
        if let Some(desc) = rel.description.as_deref().filter(|s| !s.trim().is_empty()) {
            let trimmed: String = if desc.chars().count() > 1200 {
                let mut s: String = desc.chars().take(1200).collect();
                s.push('…');
                s
            } else {
                desc.to_string()
            };
            rf.insert("description".into(), json!({ "stringValue": trimmed }));
        }
        if let Some(poster) = rel.poster_full_url() {
            rf.insert("poster_url".into(), json!({ "stringValue": poster }));
        }
        if let Some(thumb) = rel.poster_thumb_url() {
            rf.insert("thumb_url".into(), json!({ "stringValue": thumb }));
        }
        if let Some(sh_id) = rel.effective_shikimori_id() {
            rf.insert(
                "shikimori_id".into(),
                json!({ "integerValue": sh_id.to_string() }),
            );
        }
        if !rel.genres.is_empty() {
            let g_vals: Vec<serde_json::Value> = rel
                .genres
                .iter()
                .filter(|g| !g.trim().is_empty())
                .map(|g| json!({ "stringValue": g.trim() }))
                .collect();
            if !g_vals.is_empty() {
                rf.insert(
                    "genres".into(),
                    json!({ "arrayValue": { "values": g_vals } }),
                );
            }
        }
        if let Some(sc) = rel.score.filter(|s| s.is_finite()) {
            rf.insert("score".into(), json!({ "doubleValue": sc as f64 }));
        }
        if let Some(rs) = rel.release_status.as_deref().filter(|s| !s.trim().is_empty()) {
            rf.insert("release_status".into(), json!({ "stringValue": rs }));
        }
        if let Some(season) = rel.season.as_deref().filter(|s| !s.trim().is_empty()) {
            rf.insert("season".into(), json!({ "stringValue": season }));
        }
        if let Some(tr) = rel.trailer_url.as_deref().filter(|s| !s.trim().is_empty()) {
            rf.insert("trailer_url".into(), json!({ "stringValue": tr }));
        }
        if let Some(tw) = rel
            .trailer_watch_url
            .as_deref()
            .filter(|s| !s.trim().is_empty())
        {
            rf.insert("trailer_watch_url".into(), json!({ "stringValue": tw }));
        }
        map.insert("release".into(), json!({ "mapValue": { "fields": rf } }));
    }

    json!({ "mapValue": { "fields": map } })
}

fn parse_flat_release_json(obj: &serde_json::Value) -> Option<AnimeRelease> {
    let id = obj.get("id").and_then(|v| v.as_u64()).unwrap_or(0);
    let main_title = obj
        .get("main_title")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();
    let english_title = obj
        .get("english_title")
        .and_then(|v| v.as_str())
        .map(|s| s.to_string())
        .filter(|s| !s.trim().is_empty());
    if id == 0 && main_title.trim().is_empty() && english_title.is_none() {
        return None;
    }
    let source = match obj.get("source").and_then(|v| v.as_str()).unwrap_or("") {
        "Shikimori" => AnimeSource::Shikimori,
        _ => AnimeSource::AniLiberty,
    };
    let release_type = obj
        .get("release_type")
        .and_then(|v| v.as_str())
        .filter(|s| !s.trim().is_empty())
        .map(|s| ReleaseType {
            value: Some(s.to_string()),
            description: Some(s.to_string()),
        });
    let age_rating = obj
        .get("age_rating")
        .and_then(|v| v.as_str())
        .filter(|s| !s.trim().is_empty())
        .map(|s| AgeRating {
            label: Some(s.to_string()),
        });
    let poster_url = obj
        .get("poster_url")
        .and_then(|v| v.as_str())
        .map(|s| s.to_string())
        .filter(|s| !s.trim().is_empty());
    let thumb_url = obj
        .get("thumb_url")
        .and_then(|v| v.as_str())
        .map(|s| s.to_string())
        .filter(|s| !s.trim().is_empty());
    let poster = if poster_url.is_some() || thumb_url.is_some() {
        Some(Poster {
            src: poster_url.clone(),
            preview: poster_url,
            thumbnail: thumb_url,
        })
    } else {
        None
    };
    let genres = obj
        .get("genres")
        .and_then(|v| v.as_array())
        .map(|arr| {
            arr.iter()
                .filter_map(|g| g.as_str())
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
                .collect()
        })
        .unwrap_or_default();
    Some(AnimeRelease {
        id,
        source,
        name: AnimeName {
            main: main_title,
            english: english_title,
            alternative: None,
        },
        release_type,
        year: obj.get("year").and_then(|v| v.as_u64()).map(|n| n as u32),
        episodes_total: obj
            .get("episodes_total")
            .and_then(|v| v.as_u64())
            .map(|n| n as u32),
        age_rating,
        description: obj
            .get("description")
            .and_then(|v| v.as_str())
            .map(|s| s.to_string())
            .filter(|s| !s.trim().is_empty()),
        poster,
        shikimori_id: obj
            .get("shikimori_id")
            .and_then(|v| v.as_u64())
            .filter(|&n| n > 0),
        genres,
        score: obj
            .get("score")
            .and_then(|v| v.as_f64())
            .filter(|f| f.is_finite())
            .map(|f| f as f32),
        release_status: obj
            .get("release_status")
            .and_then(|v| v.as_str())
            .map(|s| s.to_string())
            .filter(|s| !s.trim().is_empty()),
        season: obj
            .get("season")
            .and_then(|v| v.as_str())
            .map(|s| s.to_string())
            .filter(|s| !s.trim().is_empty()),
        trailer_url: obj
            .get("trailer_url")
            .and_then(|v| v.as_str())
            .map(|s| s.to_string())
            .filter(|s| !s.trim().is_empty()),
        trailer_watch_url: obj
            .get("trailer_watch_url")
            .and_then(|v| v.as_str())
            .map(|s| s.to_string())
            .filter(|s| !s.trim().is_empty()),
    })
}

pub fn parse_firestore_daily_anime(val: &serde_json::Value) -> Option<storage::DailyAnimeState> {
    if val.get("nullValue").is_some() {
        return None;
    }

    if let Some(fields) = val
        .get("mapValue")
        .and_then(|v| v.get("fields"))
        .and_then(|v| v.as_object())
    {
        let date = fs_str(fields, "date")?;
        if !storage::is_valid_ymd(&date) {
            return None;
        }
        let rerolls_used = fs_u64(fields, "rerolls_used").unwrap_or(0) as u32;
        let updated_at = normalize_timestamp_secs(fs_u64(fields, "updated_at").unwrap_or(0));
        let anime = fields
            .get("release")
            .and_then(|v| v.get("mapValue"))
            .and_then(|v| v.get("fields"))
            .and_then(|v| v.as_object())
            .and_then(|rf| {
                let id = fs_u64(rf, "id").unwrap_or(0);
                let main_title = fs_str(rf, "main_title").unwrap_or_default();
                let english_title = fs_str(rf, "english_title");
                if id == 0 && main_title.trim().is_empty() && english_title.is_none() {
                    return None;
                }
                let source = match fs_str(rf, "source").as_deref() {
                    Some("Shikimori") => AnimeSource::Shikimori,
                    _ => AnimeSource::AniLiberty,
                };
                let release_type = fs_str(rf, "release_type").map(|s| ReleaseType {
                    value: Some(s.clone()),
                    description: Some(s),
                });
                let age_rating = fs_str(rf, "age_rating").map(|s| AgeRating { label: Some(s) });
                let poster_url = fs_str(rf, "poster_url");
                let thumb_url = fs_str(rf, "thumb_url");
                let poster = if poster_url.is_some() || thumb_url.is_some() {
                    Some(Poster {
                        src: poster_url.clone(),
                        preview: poster_url,
                        thumbnail: thumb_url,
                    })
                } else {
                    None
                };
                Some(AnimeRelease {
                    id,
                    source,
                    name: AnimeName {
                        main: main_title,
                        english: english_title,
                        alternative: None,
                    },
                    release_type,
                    year: fs_u64(rf, "year").map(|n| n as u32),
                    episodes_total: fs_u64(rf, "episodes_total").map(|n| n as u32),
                    age_rating,
                    description: fs_str(rf, "description"),
                    poster,
                    shikimori_id: fs_u64(rf, "shikimori_id").filter(|&n| n > 0),
                    genres: fs_str_vec(rf, "genres"),
                    score: fs_f32(rf, "score"),
                    release_status: fs_str(rf, "release_status"),
                    season: fs_str(rf, "season"),
                    trailer_url: fs_str(rf, "trailer_url"),
                    trailer_watch_url: fs_str(rf, "trailer_watch_url"),
                })
            });
        return Some(storage::DailyAnimeState {
            date,
            anime,
            rerolls_used,
            updated_at,
        });
    }

    // Fallback: stringValue JSON payload.
    if let Some(raw) = val.get("stringValue").and_then(|v| v.as_str()) {
        let parsed: serde_json::Value = serde_json::from_str(raw).ok()?;
        let date = parsed.get("date").and_then(|v| v.as_str())?.to_string();
        if !storage::is_valid_ymd(&date) {
            return None;
        }
        let rerolls_used = parsed
            .get("rerolls_used")
            .and_then(|v| v.as_u64())
            .unwrap_or(0) as u32;
        let updated_at = normalize_timestamp_secs(
            parsed
                .get("updated_at")
                .and_then(|v| v.as_u64())
                .unwrap_or(0),
        );
        let anime = parsed
            .get("release")
            .or_else(|| parsed.get("anime"))
            .and_then(parse_flat_release_json);
        return Some(storage::DailyAnimeState {
            date,
            anime,
            rerolls_used,
            updated_at,
        });
    }

    None
}

fn firestore_doc_url(config: &FirebaseConfig, user_id: &str) -> String {
    format!(
        "https://firestore.googleapis.com/v1/projects/{}/databases/(default)/documents/users/{}",
        config.project_id, user_id
    )
}

pub fn fetch_cloud_watched(
    config: &FirebaseConfig,
    session: &AuthSession,
) -> Result<(AuthSession, CloudSnapshot), String> {
    if !config.is_configured() {
        return Err("Firebase не настроен.".to_string());
    }
    let mut active = ensure_fresh_session(config, session)?;
    let url = firestore_doc_url(config, &active.user_id);

    let (mut status, mut body) = execute_with_retry(|ag| {
        ag.get(&url)
            .set("Authorization", &format!("Bearer {}", active.id_token))
            .call()
    })?;

    if status == 401 {
        active = refresh_session(config, &active)?;
        let retry = execute_with_retry(|ag| {
            ag.get(&url)
                .set("Authorization", &format!("Bearer {}", active.id_token))
                .call()
        })?;
        status = retry.0;
        body = retry.1;
    }

    if status == 404 {
        return Ok((
            active,
            CloudSnapshot {
                entries: None,
                updated_at: 0,
                daily_anime: None,
            },
        ));
    }
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }

    let doc: FirestoreDoc = serde_json::from_str(&body)
        .map_err(|e| format!("Ошибка разбора документа Firestore: {e}"))?;
    let Some(fields) = doc.fields else {
        return Ok((
            active,
            CloudSnapshot {
                entries: None,
                updated_at: 0,
                daily_anime: None,
            },
        ));
    };

    let updated_at = fields
        .updated_at
        .and_then(|v| v.integer_value)
        .and_then(|s| s.parse::<u64>().ok())
        .unwrap_or(0);
    let daily_anime = fields.daily_anime.as_ref().and_then(parse_firestore_daily_anime);

    let Some(raw_json) = fields.watched_json.and_then(|v| v.string_value) else {
        return Ok((
            active,
            CloudSnapshot {
                entries: None,
                updated_at,
                daily_anime,
            },
        ));
    };

    let entries = serde_json::from_str::<Vec<WatchedEntry>>(&raw_json)
        .map_err(|e| format!("Ошибка разбора облачного списка: {e}"))?;
    Ok((
        active,
        CloudSnapshot {
            entries: Some(entries),
            updated_at,
            daily_anime,
        },
    ))
}

pub fn fetch_cloud_daily_anime(
    config: &FirebaseConfig,
    session: &AuthSession,
) -> Result<(AuthSession, Option<storage::DailyAnimeState>), String> {
    if !config.is_configured() {
        return Err("Firebase не настроен.".to_string());
    }
    let url = format!(
        "{}?mask.fieldPaths=daily_anime",
        firestore_doc_url(config, &session.user_id)
    );
    let (active, status, body) = authed_call(config, session, "GET", &url, None)?;
    if status == 404 {
        return Ok((active, None));
    }
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    let doc: serde_json::Value = serde_json::from_str(&body)
        .map_err(|e| format!("Ошибка разбора документа Firestore: {e}"))?;
    let daily = doc
        .get("fields")
        .and_then(|f| f.get("daily_anime"))
        .and_then(parse_firestore_daily_anime);
    Ok((active, daily))
}

pub fn push_cloud_daily_anime(
    config: &FirebaseConfig,
    session: &AuthSession,
    state: &storage::DailyAnimeState,
) -> Result<AuthSession, String> {
    if !config.is_configured() {
        return Err("Firebase не настроен.".to_string());
    }
    let url = format!(
        "{}?updateMask.fieldPaths=daily_anime",
        firestore_doc_url(config, &session.user_id)
    );
    let payload = json!({
        "fields": {
            "daily_anime": daily_anime_to_firestore_value(state)
        }
    })
    .to_string();
    let (active, status, body) = authed_call(config, session, "PATCH", &url, Some(&payload))?;
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    Ok(active)
}

#[allow(dead_code)]
pub fn push_cloud_watched(
    config: &FirebaseConfig,
    session: &AuthSession,
    entries: &[WatchedEntry],
    updated_at: u64,
) -> Result<(AuthSession, u64), String> {
    if !config.is_configured() {
        return Err("Firebase не настроен.".to_string());
    }
    let mut active = ensure_fresh_session(config, session)?;
    let url = format!(
        "{}?updateMask.fieldPaths=watched_json&updateMask.fieldPaths=updated_at",
        firestore_doc_url(config, &active.user_id)
    );
    let ts = if updated_at > 0 { updated_at } else { now_unix() };
    let watched_json = serde_json::to_string(entries)
        .map_err(|e| format!("Ошибка сериализации списка: {e}"))?;
    let payload = json!({
        "fields": {
            "watched_json": { "stringValue": watched_json },
            "updated_at": { "integerValue": ts.to_string() }
        }
    });

    let body_str = payload.to_string();
    let (mut status, mut body) = execute_with_retry(|ag| {
        ag.patch(&url)
            .set("Authorization", &format!("Bearer {}", active.id_token))
            .set("Content-Type", "application/json")
            .send_string(&body_str)
    })?;

    if status == 401 {
        active = refresh_session(config, &active)?;
        let retry = execute_with_retry(|ag| {
            ag.patch(&url)
                .set("Authorization", &format!("Bearer {}", active.id_token))
                .set("Content-Type", "application/json")
                .send_string(&body_str)
        })?;
        status = retry.0;
        body = retry.1;
    }

    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }

    Ok((active, ts))
}

// ===================== v1.7.0: profile, subscription, admin =====================

pub const ADMIN_EMAIL: &str = "aleksandrlapoha53@gmail.com";
pub const DOWNLOADS_ALLOWED_EMAILS: &[&str] = &["aleksandrlapoha53@gmail.com"];

pub fn can_access_downloads_with_testers(
    email: Option<&str>,
    uid: Option<&str>,
    friend_code: Option<&str>,
    testers: &storage::DownloadsTestersConfig,
) -> bool {
    if let Some(raw_email) = email {
        let norm_email = raw_email.trim().to_lowercase();
        if DOWNLOADS_ALLOWED_EMAILS
            .iter()
            .any(|allowed| allowed.eq_ignore_ascii_case(&norm_email))
        {
            return true;
        }
    }
    if let Some(raw_uid) = uid {
        let norm_uid = raw_uid.trim();
        if !norm_uid.is_empty()
            && (testers.uids.iter().any(|u| u.trim() == norm_uid)
                || testers.testers.iter().any(|t| t.uid.trim() == norm_uid))
        {
            return true;
        }
    }
    if let Some(raw_code) = friend_code {
        let norm_code = raw_code.trim().to_uppercase();
        if !norm_code.is_empty()
            && (testers
                .codes
                .iter()
                .any(|c| c.trim().eq_ignore_ascii_case(&norm_code))
                || testers
                    .testers
                    .iter()
                    .any(|t| t.code.trim().eq_ignore_ascii_case(&norm_code)))
        {
            return true;
        }
    }
    false
}

#[allow(dead_code)]
pub fn can_access_downloads(email: Option<&str>) -> bool {
    can_access_downloads_with_testers(email, None, None, &storage::DownloadsTestersConfig::default())
}

fn firestore_downloads_testers_url(config: &FirebaseConfig) -> String {
    format!(
        "https://firestore.googleapis.com/v1/projects/{}/databases/(default)/documents/config/downloads_testers",
        config.project_id
    )
}

pub fn fetch_downloads_testers(
    config: &FirebaseConfig,
    session: &AuthSession,
) -> Result<(AuthSession, storage::DownloadsTestersConfig), String> {
    if !config.is_configured() {
        return Err("Firebase не настроен.".to_string());
    }
    let url = firestore_downloads_testers_url(config);
    let (active, status, body) = authed_call(config, session, "GET", &url, None)?;
    if status == 404 {
        return Ok((active, storage::DownloadsTestersConfig::default()));
    }
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    let doc: serde_json::Value =
        serde_json::from_str(&body).map_err(|e| format!("Ошибка разбора списка тестеров: {e}"))?;
    let mut cfg = storage::DownloadsTestersConfig::default();
    if let Some(fields) = doc.get("fields").and_then(|v| v.as_object()) {
        cfg.updated_at = fs_u64(fields, "updated_at").unwrap_or(0);
        cfg.uids = fs_str_vec(fields, "uids");
        cfg.codes = fs_str_vec(fields, "codes");
        if let Some(arr) = fields
            .get("testers")
            .and_then(|v| v.get("arrayValue"))
            .and_then(|v| v.get("values"))
            .and_then(|v| v.as_array())
        {
            for item in arr {
                if let Some(tf) = item
                    .get("mapValue")
                    .and_then(|v| v.get("fields"))
                    .and_then(|v| v.as_object())
                {
                    cfg.testers.push(storage::DownloadsTesterEntry {
                        uid: fs_str(tf, "uid").unwrap_or_default(),
                        code: fs_str(tf, "code").unwrap_or_default().to_uppercase(),
                        nickname: fs_str(tf, "nickname").unwrap_or_default(),
                    });
                }
            }
        }
    }
    cfg.normalize();
    Ok((active, cfg))
}

pub fn lookup_tester_by_friend_code(
    config: &FirebaseConfig,
    session: &AuthSession,
    raw_code: &str,
) -> Result<(AuthSession, Option<storage::DownloadsTesterEntry>), String> {
    if !config.is_configured() {
        return Err("Firebase не настроен.".to_string());
    }
    let code = normalize_friend_code(raw_code);
    if !is_valid_friend_code(&code) {
        return Err("Код друга должен состоять из 8 цифр.".to_string());
    }
    let url = firestore_friend_code_doc_url(config, &code);
    let (active, status, body) = authed_call(config, session, "GET", &url, None)?;
    if status == 404 {
        return Ok((active, None));
    }
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    let doc: serde_json::Value =
        serde_json::from_str(&body).map_err(|e| format!("Ошибка разбора кода друга: {e}"))?;
    let Some(fields) = doc.get("fields") else {
        return Ok((active, None));
    };
    let uid = fv_string(fields, "uid").unwrap_or_default();
    if uid.trim().is_empty() {
        return Ok((active, None));
    }
    let resolved_code = fv_string(fields, "friend_code")
        .filter(|s| !s.trim().is_empty())
        .unwrap_or(code)
        .to_uppercase();
    let nickname = fv_string(fields, "nickname").unwrap_or_default();
    Ok((
        active,
        Some(storage::DownloadsTesterEntry {
            uid: uid.trim().to_string(),
            code: resolved_code,
            nickname: nickname.trim().to_string(),
        }),
    ))
}

pub fn save_downloads_testers(
    config: &FirebaseConfig,
    session: &AuthSession,
    cfg: &storage::DownloadsTestersConfig,
) -> Result<AuthSession, String> {
    if !config.is_configured() {
        return Err("Firebase не настроен.".to_string());
    }
    let mut norm = cfg.clone();
    norm.normalize();
    let ts = now_unix();
    let tester_vals: Vec<serde_json::Value> = norm
        .testers
        .iter()
        .map(|t| {
            json!({
                "mapValue": {
                    "fields": {
                        "uid": { "stringValue": t.uid },
                        "code": { "stringValue": t.code },
                        "nickname": { "stringValue": t.nickname }
                    }
                }
            })
        })
        .collect();
    let uid_vals: Vec<serde_json::Value> = norm
        .uids
        .iter()
        .map(|u| json!({ "stringValue": u }))
        .collect();
    let code_vals: Vec<serde_json::Value> = norm
        .codes
        .iter()
        .map(|c| json!({ "stringValue": c }))
        .collect();
    let payload = json!({
        "fields": {
            "testers": { "arrayValue": { "values": tester_vals } },
            "uids": { "arrayValue": { "values": uid_vals } },
            "codes": { "arrayValue": { "values": code_vals } },
            "updated_at": { "integerValue": ts.to_string() }
        }
    })
    .to_string();
    let url = format!(
        "{}?updateMask.fieldPaths=testers&updateMask.fieldPaths=uids&updateMask.fieldPaths=codes&updateMask.fieldPaths=updated_at",
        firestore_downloads_testers_url(config)
    );
    let (active, status, body) = authed_call(config, session, "PATCH", &url, Some(&payload))?;
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    Ok(active)
}

pub fn is_admin_email(email: &str) -> bool {
    email.trim().eq_ignore_ascii_case(ADMIN_EMAIL)
}

#[derive(Debug, Clone)]
pub enum AdminGrantError {
    TokenExpired(String),
    Failed(String),
}

fn extract_cloud_error(body: &str, status: u16) -> String {
    let clean_body = sanitize_error_text(body).trim().to_string();
    if status == 403 {
        eprintln!("[cloud] HTTP 403 response body: {clean_body}");
    }
    if let Ok(v) = serde_json::from_str::<serde_json::Value>(body) {
        let is_app_error = v.get("ok").and_then(|x| x.as_bool()) == Some(false);
        for key in ["error", "errorMessage", "message", "reason"] {
            if let Some(msg) = v.get(key).and_then(|x| x.as_str()) {
                let m = sanitize_error_text(msg).trim().to_string();
                if !m.is_empty() {
                    if status == 403 && !is_app_error {
                        return format!("HTTP 403: {m}");
                    }
                    return m;
                }
            }
        }
    }
    if !clean_body.is_empty() {
        let snippet: String = clean_body.chars().take(300).collect();
        return format!("Сервер вернул ошибку (HTTP {status}): {snippet}");
    }
    format!("Сервер вернул ошибку (HTTP {status})")
}

#[allow(dead_code)]
#[derive(Debug, Clone)]
pub enum TwoFaCheckResult {
    Trusted(String),
    Untrusted(String),
}

/// POST ?route=api/2fa/check -> checks whether (uid, device_id, IP) is a trusted device
pub fn check_admin_2fa_trusted(
    uid: &str,
    email: &str,
    device_id: &str,
) -> Result<TwoFaCheckResult, String> {
    let url = format!("{CLOUD_BACKEND_URL}?route=api/2fa/check");
    let payload = json!({
        "uid": uid.trim(),
        "email": email.trim().to_lowercase(),
        "device_id": device_id.trim(),
    })
    .to_string();
    let (status, body) = execute_with_retry(|ag| {
        ag.post(&url)
            .set("Content-Type", "application/json")
            .send_string(&payload)
    })?;
    if status >= 400 {
        return Err(extract_cloud_error(&body, status));
    }
    let v: serde_json::Value =
        serde_json::from_str(&body).map_err(|e| format!("Ошибка ответа 2FA check: {e}"))?;
    if v.get("ok").and_then(|x| x.as_bool()) != Some(true) {
        return Err(extract_cloud_error(&body, status));
    }
    if v.get("trusted").and_then(|x| x.as_bool()) == Some(true) {
        let token = v
            .get("session_2fa_token")
            .or_else(|| v.get("token"))
            .and_then(|x| x.as_str())
            .filter(|s| !s.is_empty())
            .ok_or_else(|| "Сервер не вернул session_2fa_token".to_string())?
            .to_string();
        Ok(TwoFaCheckResult::Trusted(token))
    } else {
        let reason = v
            .get("reason")
            .and_then(|x| x.as_str())
            .unwrap_or("new_device_or_ip")
            .to_string();
        Ok(TwoFaCheckResult::Untrusted(reason))
    }
}

/// POST ?route=api/2fa/send -> returns verified admin UID
pub fn send_admin_2fa_code(email: &str, uid: &str, action: &str) -> Result<String, String> {
    let url = format!("{CLOUD_BACKEND_URL}?route=api/2fa/send");
    let payload = json!({
        "email": email.trim().to_lowercase(),
        "uid": uid.trim(),
        "action": action,
    })
    .to_string();
    let (status, body) = execute_with_retry(|ag| {
        ag.post(&url)
            .set("Content-Type", "application/json")
            .send_string(&payload)
    })?;
    if status >= 400 {
        return Err(extract_cloud_error(&body, status));
    }
    let v: serde_json::Value =
        serde_json::from_str(&body).map_err(|e| format!("Ошибка ответа 2FA: {e}"))?;
    if v.get("ok").and_then(|x| x.as_bool()) != Some(true) {
        return Err(extract_cloud_error(&body, status));
    }
    let resolved_uid = v
        .get("uid")
        .and_then(|x| x.as_str())
        .filter(|s| !s.is_empty())
        .unwrap_or(uid)
        .to_string();
    Ok(resolved_uid)
}

/// POST ?route=api/2fa/verify -> returns session_2fa_token and registers trusted device
pub fn verify_admin_2fa_code(
    uid: &str,
    email: &str,
    code: &str,
    device_id: &str,
    device_name: &str,
) -> Result<String, String> {
    let url = format!("{CLOUD_BACKEND_URL}?route=api/2fa/verify");
    let payload = json!({
        "uid": uid.trim(),
        "email": email.trim().to_lowercase(),
        "code": code.trim(),
        "device_id": device_id.trim(),
        "device_name": device_name.trim(),
    })
    .to_string();
    let (status, body) = execute_with_retry(|ag| {
        ag.post(&url)
            .set("Content-Type", "application/json")
            .send_string(&payload)
    })?;
    if status >= 400 {
        return Err(extract_cloud_error(&body, status));
    }
    let v: serde_json::Value =
        serde_json::from_str(&body).map_err(|e| format!("Ошибка ответа 2FA: {e}"))?;
    if v.get("ok").and_then(|x| x.as_bool()) != Some(true) {
        return Err(extract_cloud_error(&body, status));
    }
    let token = v
        .get("session_2fa_token")
        .or_else(|| v.get("token"))
        .and_then(|x| x.as_str())
        .filter(|s| !s.is_empty())
        .ok_or_else(|| "Сервер не вернул session_2fa_token".to_string())?
        .to_string();
    Ok(token)
}

/// POST ?route=api/admin/grant -> grant or revoke subscription using session_2fa_token
pub fn admin_grant_via_cloud(
    session_2fa_token: &str,
    target_email: &str,
    grant: bool,
    days: u64,
    permanent: bool,
) -> Result<String, AdminGrantError> {
    let url = format!("{CLOUD_BACKEND_URL}?route=api/admin/grant");
    let clean_email = target_email.trim().to_lowercase();
    let payload = if grant {
        json!({
            "session_2fa_token": session_2fa_token,
            "email": clean_email,
            "action": "grant",
            "tier": "special",
            "days": days,
            "permanent": permanent,
        })
    } else {
        json!({
            "session_2fa_token": session_2fa_token,
            "email": clean_email,
            "action": "revoke",
        })
    }
    .to_string();

    let (status, body) = execute_with_retry(|ag| {
        ag.post(&url)
            .set("Content-Type", "application/json")
            .set("X-2FA-Token", session_2fa_token)
            .send_string(&payload)
    })
    .map_err(AdminGrantError::Failed)?;

    if status == 401 {
        return Err(AdminGrantError::TokenExpired(extract_cloud_error(&body, status)));
    }
    if status >= 400 {
        return Err(AdminGrantError::Failed(extract_cloud_error(&body, status)));
    }
    let v: serde_json::Value = serde_json::from_str(&body)
        .map_err(|e| AdminGrantError::Failed(format!("Ошибка ответа сервера: {e}")))?;
    if v.get("ok").and_then(|x| x.as_bool()) != Some(true) {
        return Err(AdminGrantError::Failed(extract_cloud_error(&body, status)));
    }
    if grant {
        let label = if permanent {
            "Навсегда".to_string()
        } else {
            format!("{days} дн.")
        };
        Ok(format!("Выдан «Специальный» ({label}) для {clean_email}"))
    } else {
        Ok(format!("Подписка отозвана у {clean_email}"))
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct ProfileData {
    #[serde(default)]
    pub nickname: String,
    /// base64 of 256x256 JPEG (no data: prefix)
    #[serde(default)]
    pub avatar: String,
    /// "free" | "premium" | "special"
    #[serde(default)]
    pub tier: String,
    #[serde(default)]
    pub expires_at: u64,
    #[serde(default)]
    pub permanent: bool,
    #[serde(default)]
    pub is_premium: bool,
    #[serde(default)]
    pub hide_watching_status: bool,
    #[serde(default)]
    pub notify_new_episodes: bool,
    #[serde(default)]
    pub telegram_id: u64,
    #[serde(default)]
    pub watch_streak_days: u32,
    #[serde(default)]
    pub last_watch_date: String,
    /// "default" | "cyberpunk_pink" | "emerald" | "gold"
    #[serde(default)]
    pub accent_theme: String,
    /// "none" | "neon_cyber" | "emerald_pulse" | "solar_gold" | "aurora"
    #[serde(default)]
    pub avatar_frame: String,
    /// Public random 8-digit code used for friend discovery without exposing private uid.
    #[serde(default)]
    pub friend_code: String,
    /// Synced UI language preference: "ru" | "en" | "".
    #[serde(default)]
    pub language: String,
}

impl ProfileData {
    pub fn expires_at_ms(&self) -> u64 {
        crate::models::normalize_timestamp_ms(self.expires_at)
    }

    pub fn is_premium_active(&self) -> bool {
        crate::models::is_user_premium(
            self.is_premium,
            self.permanent,
            &self.tier,
            self.expires_at,
            crate::models::now_unix_ms(),
        )
    }

    /// Effective active tier: "premium" / "special" or "free" when absent/expired.
    pub fn effective_tier(&self) -> &'static str {
        if !self.is_premium_active() {
            return "free";
        }
        let t = self.tier.trim().to_lowercase();
        match t.as_str() {
            "special" => "special",
            _ => "premium",
        }
    }

    pub fn tier_label(&self) -> &'static str {
        match self.effective_tier() {
            "premium" => "Premium",
            "special" => "Специальный",
            _ => "Бесплатный",
        }
    }

    pub fn days_left(&self) -> Option<u64> {
        if !self.is_premium_active() || self.permanent {
            return None;
        }
        let exp_ms = self.expires_at_ms();
        if exp_ms == 0 {
            return None;
        }
        let left_ms = exp_ms.saturating_sub(crate::models::now_unix_ms());
        Some(left_ms.div_ceil(86_400_000))
    }

    pub fn effective_accent_theme(&self) -> &str {
        if !self.is_premium_active() {
            return "default";
        }
        match self.accent_theme.trim() {
            "cyberpunk_pink" => "cyberpunk_pink",
            "emerald" => "emerald",
            "gold" => "gold",
            _ => "default",
        }
    }

    pub fn effective_avatar_frame(&self) -> &str {
        if !self.is_premium_active() {
            return "none";
        }
        match self.avatar_frame.trim() {
            "neon_cyber" => "neon_cyber",
            "emerald_pulse" => "emerald_pulse",
            "solar_gold" => "solar_gold",
            "aurora" => "aurora",
            _ => "none",
        }
    }

    /// Updates `watch_streak_days` and `last_watch_date` for a watch event today (UTC YYYY-MM-DD).
    /// Returns `true` if the streak or date changed and should be persisted to Firestore.
    pub fn record_watch_today(&mut self) -> bool {
        let (today, yesterday) = today_and_yesterday_ymd_utc();
        if self.last_watch_date == today {
            if self.watch_streak_days == 0 {
                self.watch_streak_days = 1;
                return true;
            }
            return false;
        }
        if self.last_watch_date == yesterday {
            self.watch_streak_days = self.watch_streak_days.max(1).saturating_add(1);
        } else {
            self.watch_streak_days = 1;
        }
        self.last_watch_date = today;
        true
    }
}

fn unix_secs_to_ymd_utc(secs: i64) -> String {
    let days = secs.div_euclid(86400);
    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = mp + if mp < 10 { 3 } else { -9 };
    let year = y + if m <= 2 { 1 } else { 0 };
    format!("{year:04}-{m:02}-{d:02}")
}

pub fn today_and_yesterday_ymd_utc() -> (String, String) {
    let now = now_unix() as i64;
    (unix_secs_to_ymd_utc(now), unix_secs_to_ymd_utc(now - 86400))
}

pub fn profile_cache_path() -> std::path::PathBuf {
    storage::data_dir().join("profile.json")
}

pub fn avatar_cache_path() -> std::path::PathBuf {
    storage::data_dir().join("avatar.jpg")
}

pub fn load_profile_cache() -> ProfileData {
    fs::read_to_string(profile_cache_path())
        .ok()
        .and_then(|s| serde_json::from_str::<ProfileData>(&s).ok())
        .unwrap_or_default()
}

pub fn save_profile_cache(p: &ProfileData) {
    if let Ok(s) = serde_json::to_string(p) {
        let _ = fs::write(profile_cache_path(), s);
    }
}

pub fn clear_profile_cache() {
    let _ = fs::remove_file(profile_cache_path());
    let _ = fs::remove_file(avatar_cache_path());
}

/// Authorized Firestore/REST call with auto refresh on 401.
fn authed_call(
    config: &FirebaseConfig,
    session: &AuthSession,
    method: &str,
    url: &str,
    body: Option<&str>,
) -> Result<(AuthSession, u16, String), String> {
    if !config.is_configured() {
        return Err("Firebase не настроен.".to_string());
    }
    let mut active = ensure_fresh_session(config, session)?;
    let do_call = |token: &str| {
        execute_with_retry(|ag| {
            let req = ag
                .request(method, url)
                .set("Authorization", &format!("Bearer {token}"))
                .set("Content-Type", "application/json");
            match body {
                Some(b) => req.send_string(b),
                None => req.call(),
            }
        })
    };
    let (mut status, mut resp) = do_call(&active.id_token)?;
    if status == 401 {
        active = refresh_session(config, &active)?;
        let retry = do_call(&active.id_token)?;
        status = retry.0;
        resp = retry.1;
    }
    Ok((active, status, resp))
}

fn fv_string(fields: &serde_json::Value, key: &str) -> Option<String> {
    fields
        .get(key)?
        .get("stringValue")?
        .as_str()
        .map(|s| s.to_string())
}

fn parse_iso8601_to_unix_ms(raw: &str) -> Option<u64> {
    let s = raw.trim();
    // Expect at least "YYYY-MM-DDTHH:MM:SS"
    if s.len() < 19 {
        return None;
    }
    let bytes = s.as_bytes();
    if bytes[4] != b'-' || bytes[7] != b'-' || (bytes[10] != b'T' && bytes[10] != b't' && bytes[10] != b' ')
        || bytes[13] != b':' || bytes[16] != b':'
    {
        return None;
    }
    let year: i64 = s[0..4].parse().ok()?;
    let month: i64 = s[5..7].parse().ok()?;
    let day: i64 = s[8..10].parse().ok()?;
    let hour: i64 = s[11..13].parse().ok()?;
    let minute: i64 = s[14..16].parse().ok()?;
    let second: i64 = s[17..19].parse().ok()?;
    if !(1..=12).contains(&month)
        || !(1..=31).contains(&day)
        || !(0..=23).contains(&hour)
        || !(0..=59).contains(&minute)
        || !(0..=60).contains(&second)
    {
        return None;
    }
    let mut rest = &s[19..];
    let mut millis: i64 = 0;
    if let Some(after_dot) = rest.strip_prefix('.') {
        let digits: String = after_dot.chars().take_while(|c| c.is_ascii_digit()).collect();
        rest = &after_dot[digits.len()..];
        if !digits.is_empty() {
            let ms_str = match digits.len() {
                1 => format!("{digits}00"),
                2 => format!("{digits}0"),
                _ => digits[0..3].to_string(),
            };
            millis = ms_str.parse::<i64>().unwrap_or(0);
        }
    }
    let tz_offset_secs: i64 = if rest.is_empty() || rest == "Z" || rest == "z" {
        0
    } else if (rest.starts_with('+') || rest.starts_with('-')) && rest.len() >= 6 && rest.as_bytes()[3] == b':' {
        let sign: i64 = if rest.starts_with('+') { 1 } else { -1 };
        let tz_h: i64 = rest[1..3].parse().ok()?;
        let tz_m: i64 = rest[4..6].parse().ok()?;
        sign * (tz_h * 3600 + tz_m * 60)
    } else {
        0
    };
    // Howard Hinnant civil_from_days inverse: days since 1970-01-01
    let y = year - if month <= 2 { 1 } else { 0 };
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let mp = month + if month > 2 { -3 } else { 9 };
    let doy = (153 * mp + 2) / 5 + day - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    let days = era * 146097 + doe - 719468;
    let secs = days * 86400 + hour * 3600 + minute * 60 + second - tz_offset_secs;
    if secs < 0 {
        return None;
    }
    Some((secs as u64).saturating_mul(1000).saturating_add(millis.max(0) as u64))
}

fn parse_numeric_u64_str(s: &str) -> Option<u64> {
    let trimmed = s.trim();
    if trimmed.is_empty() {
        return None;
    }
    if let Ok(n) = trimmed.parse::<u64>() {
        return Some(n);
    }
    if let Ok(f) = trimmed.parse::<f64>() {
        if f.is_finite() && f >= 0.0 {
            return Some(f as u64);
        }
    }
    None
}

fn fv_int(fields: &serde_json::Value, key: &str) -> Option<u64> {
    let field = fields.get(key)?;
    if let Some(v) = field.get("integerValue") {
        if let Some(n) = v
            .as_str()
            .and_then(parse_numeric_u64_str)
            .or_else(|| v.as_u64())
        {
            return Some(n);
        }
    }
    if let Some(v) = field.get("doubleValue") {
        if let Some(f) = v.as_f64().filter(|f| f.is_finite() && *f >= 0.0) {
            return Some(f as u64);
        }
        if let Some(n) = v.as_str().and_then(parse_numeric_u64_str) {
            return Some(n);
        }
    }
    if let Some(v) = field.get("timestampValue") {
        if let Some(ms) = v.as_str().and_then(parse_iso8601_to_unix_ms) {
            return Some(ms);
        }
    }
    if let Some(v) = field.get("stringValue") {
        if let Some(s) = v.as_str() {
            if let Some(n) = parse_numeric_u64_str(s) {
                return Some(n);
            }
            if let Some(ms) = parse_iso8601_to_unix_ms(s) {
                return Some(ms);
            }
        }
    }
    None
}

fn fv_timestamp_ms(fields: &serde_json::Value, key: &str) -> Option<u64> {
    fv_int(fields, key).map(crate::models::normalize_timestamp_ms)
}

fn fv_bool(fields: &serde_json::Value, key: &str) -> Option<bool> {
    let field = fields.get(key)?;
    if let Some(b) = field.get("booleanValue").and_then(|v| v.as_bool()) {
        return Some(b);
    }
    if let Some(s) = field.get("stringValue").and_then(|v| v.as_str()) {
        match s.trim().to_ascii_lowercase().as_str() {
            "true" | "1" | "yes" => return Some(true),
            "false" | "0" | "no" => return Some(false),
            _ => {}
        }
    }
    if let Some(n) = field
        .get("integerValue")
        .and_then(|v| v.as_str().and_then(|s| s.trim().parse::<i64>().ok()).or_else(|| v.as_i64()))
    {
        return Some(n != 0);
    }
    None
}

fn parse_profile_fields(fields: &serde_json::Value) -> ProfileData {
    ProfileData {
        nickname: fv_string(fields, "nickname").unwrap_or_default(),
        avatar: fv_string(fields, "avatar").unwrap_or_default(),
        tier: fv_string(fields, "subscription_tier").unwrap_or_default(),
        expires_at: fv_timestamp_ms(fields, "subscription_expires_at").unwrap_or(0),
        permanent: fv_bool(fields, "subscription_permanent").unwrap_or(false),
        is_premium: fv_bool(fields, "is_premium").unwrap_or(false),
        hide_watching_status: fv_bool(fields, "hide_watching_status").unwrap_or(false),
        notify_new_episodes: fv_bool(fields, "notify_new_episodes").unwrap_or(false),
        telegram_id: fv_int(fields, "telegram_id").unwrap_or(0),
        watch_streak_days: fv_int(fields, "watch_streak_days").unwrap_or(0) as u32,
        last_watch_date: fv_string(fields, "last_watch_date").unwrap_or_default(),
        accent_theme: fv_string(fields, "accent_theme").unwrap_or_default(),
        avatar_frame: fv_string(fields, "avatar_frame").unwrap_or_default(),
        friend_code: normalize_friend_code(
            &fv_string(fields, "friend_code")
                .or_else(|| fv_int(fields, "friend_code").map(|n| n.to_string()))
                .unwrap_or_default(),
        ),
        language: fv_string(fields, "language").unwrap_or_default(),
    }
}

pub fn fetch_profile(
    config: &FirebaseConfig,
    session: &AuthSession,
) -> Result<(AuthSession, ProfileData), String> {
    let url = firestore_doc_url(config, &session.user_id);
    let (active, status, body) = authed_call(config, session, "GET", &url, None)?;
    if status == 404 {
        crate::debug_log(&format!(
            "[LainyPremium] fetch_profile uid={} status=404 (default free) effectivePremium=false",
            session.user_id
        ));
        return Ok((active, ProfileData::default()));
    }
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    let doc: serde_json::Value =
        serde_json::from_str(&body).map_err(|e| format!("Ошибка разбора профиля: {e}"))?;
    let fields_opt = doc.get("fields");
    let profile = fields_opt
        .map(parse_profile_fields)
        .unwrap_or_default();
    let raw_is_prem = fields_opt
        .and_then(|f| f.get("is_premium"))
        .map(|v| v.to_string())
        .unwrap_or_else(|| "null".to_string());
    let raw_tier = fields_opt
        .and_then(|f| f.get("subscription_tier"))
        .map(|v| v.to_string())
        .unwrap_or_else(|| "null".to_string());
    let raw_perm = fields_opt
        .and_then(|f| f.get("subscription_permanent"))
        .map(|v| v.to_string())
        .unwrap_or_else(|| "null".to_string());
    let raw_exp = fields_opt
        .and_then(|f| f.get("subscription_expires_at"))
        .map(|v| v.to_string())
        .unwrap_or_else(|| "null".to_string());
    let now_ms = crate::models::now_unix_ms();
    let effective_premium = crate::models::is_user_premium(
        profile.is_premium,
        profile.permanent,
        &profile.tier,
        profile.expires_at,
        now_ms,
    );
    crate::debug_log(&format!(
        "[LainyPremium] fetch_profile uid={} raw_is_premium={} parsed_is_premium={} raw_tier={} parsed_tier='{}' raw_permanent={} parsed_permanent={} raw_expires_at={} parsed_expires_at_ms={} now_ms={} effectivePremium={}",
        session.user_id,
        raw_is_prem,
        profile.is_premium,
        raw_tier,
        profile.tier,
        raw_perm,
        profile.permanent,
        raw_exp,
        profile.expires_at_ms(),
        now_ms,
        effective_premium,
    ));
    Ok((active, profile))
}

/// Writes only nickname / avatar / email (never subscription fields).
pub fn push_profile_fields(
    config: &FirebaseConfig,
    session: &AuthSession,
    nickname: Option<&str>,
    avatar_b64: Option<&str>,
) -> Result<AuthSession, String> {
    let mut mask = vec!["email".to_string()];
    let mut fields = serde_json::Map::new();
    fields.insert(
        "email".into(),
        json!({ "stringValue": session.email.trim().to_lowercase() }),
    );
    if let Some(n) = nickname {
        mask.push("nickname".into());
        fields.insert("nickname".into(), json!({ "stringValue": n }));
        mask.push("nickname_lower".into());
        fields.insert(
            "nickname_lower".into(),
            json!({ "stringValue": n.trim().to_lowercase() }),
        );
    }
    if let Some(a) = avatar_b64 {
        mask.push("avatar".into());
        fields.insert("avatar".into(), json!({ "stringValue": a }));
    }
    let query = mask
        .iter()
        .map(|m| format!("updateMask.fieldPaths={m}"))
        .collect::<Vec<_>>()
        .join("&");
    let url = format!("{}?{}", firestore_doc_url(config, &session.user_id), query);
    let payload = json!({ "fields": serde_json::Value::Object(fields) }).to_string();
    let (active, status, body) = authed_call(config, session, "PATCH", &url, Some(&payload))?;
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    Ok(active)
}

/// Saves `hide_watching_status` in `users/{uid}` and clears `current_watching` when enabling stealth mode.
pub fn push_hide_watching_status(
    config: &FirebaseConfig,
    session: &AuthSession,
    hide: bool,
) -> Result<AuthSession, String> {
    let mut mask = vec!["hide_watching_status"];
    let mut fields = serde_json::Map::new();
    fields.insert(
        "hide_watching_status".into(),
        json!({ "booleanValue": hide }),
    );
    if hide {
        mask.push("current_watching");
        fields.insert("current_watching".into(), json!({ "nullValue": null }));
    }
    let query = mask
        .iter()
        .map(|m| format!("updateMask.fieldPaths={m}"))
        .collect::<Vec<_>>()
        .join("&");
    let url = format!("{}?{}", firestore_doc_url(config, &session.user_id), query);
    let payload = json!({ "fields": serde_json::Value::Object(fields) }).to_string();
    let (active, status, body) = authed_call(config, session, "PATCH", &url, Some(&payload))?;
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    Ok(active)
}

/// Saves `notify_new_episodes` and `telegram_id` in `users/{uid}`.
pub fn push_telegram_notify_settings(
    config: &FirebaseConfig,
    session: &AuthSession,
    notify: bool,
    telegram_id: u64,
) -> Result<AuthSession, String> {
    let mut mask = vec!["notify_new_episodes"];
    let mut fields = serde_json::Map::new();
    fields.insert(
        "notify_new_episodes".into(),
        json!({ "booleanValue": notify }),
    );
    if telegram_id > 0 {
        mask.push("telegram_id");
        fields.insert(
            "telegram_id".into(),
            json!({ "integerValue": telegram_id.to_string() }),
        );
    }
    let query = mask
        .iter()
        .map(|m| format!("updateMask.fieldPaths={m}"))
        .collect::<Vec<_>>()
        .join("&");
    let url = format!("{}?{}", firestore_doc_url(config, &session.user_id), query);
    let payload = json!({ "fields": serde_json::Value::Object(fields) }).to_string();
    let (active, status, body) = authed_call(config, session, "PATCH", &url, Some(&payload))?;
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    Ok(active)
}

/// Saves `watch_streak_days` and `last_watch_date` (`YYYY-MM-DD`) in `users/{uid}`.
pub fn push_watch_streak(
    config: &FirebaseConfig,
    session: &AuthSession,
    streak_days: u32,
    last_watch_date: &str,
) -> Result<AuthSession, String> {
    let url = format!(
        "{}?updateMask.fieldPaths=watch_streak_days&updateMask.fieldPaths=last_watch_date",
        firestore_doc_url(config, &session.user_id)
    );
    let payload = json!({
        "fields": {
            "watch_streak_days": { "integerValue": streak_days.to_string() },
            "last_watch_date": { "stringValue": last_watch_date }
        }
    })
    .to_string();
    let (active, status, body) = authed_call(config, session, "PATCH", &url, Some(&payload))?;
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    Ok(active)
}

/// Saves the user's selected UI language ("ru" | "en") in `users/{uid}`.
pub fn push_language(
    config: &FirebaseConfig,
    session: &AuthSession,
    lang: &str,
) -> Result<AuthSession, String> {
    let norm = if lang.eq_ignore_ascii_case("en") { "en" } else { "ru" };
    let url = format!(
        "{}?updateMask.fieldPaths=language",
        firestore_doc_url(config, &session.user_id)
    );
    let payload = json!({
        "fields": {
            "language": { "stringValue": norm }
        }
    })
    .to_string();
    let (active, status, body) = authed_call(config, session, "PATCH", &url, Some(&payload))?;
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    Ok(active)
}

/// Saves Premium cosmetic preferences (`accent_theme` and `avatar_frame`) in `users/{uid}`.
pub fn push_premium_cosmetics(
    config: &FirebaseConfig,
    session: &AuthSession,
    accent_theme: &str,
    avatar_frame: &str,
) -> Result<AuthSession, String> {
    let url = format!(
        "{}?updateMask.fieldPaths=accent_theme&updateMask.fieldPaths=avatar_frame",
        firestore_doc_url(config, &session.user_id)
    );
    let payload = json!({
        "fields": {
            "accent_theme": { "stringValue": accent_theme },
            "avatar_frame": { "stringValue": avatar_frame }
        }
    })
    .to_string();
    let (active, status, body) = authed_call(config, session, "PATCH", &url, Some(&payload))?;
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    Ok(active)
}

/// POST ?route=api/promo/redeem -> activates a promo code via Yandex Cloud Function (Firebase Admin SDK)
pub fn redeem_promo_code(
    config: &FirebaseConfig,
    session: &AuthSession,
    code: &str,
) -> Result<(AuthSession, String), String> {
    let clean_code = code.trim().to_uppercase();
    if clean_code.is_empty() {
        return Err("Введите промокод.".to_string());
    }
    if session.refresh_token.trim().is_empty() {
        return Err("Сессия Firebase устарела. Перезайдите в аккаунт.".to_string());
    }

    // Always force-refresh Firebase Auth idToken via securetoken.googleapis.com/v1/token before promo activation
    let mut active = refresh_session(config, session)?;
    let url = format!("{CLOUD_BACKEND_URL}?route=api/promo/redeem");

    let send_promo_request = |sess: &AuthSession, include_bearer_header: bool| -> Result<(u16, String), String> {
        let payload = json!({
            "code": clean_code,
            "id_token": sess.id_token,
        })
        .to_string();
        execute_with_retry(|ag| {
            let mut req = ag
                .post(&url)
                .set("Content-Type", "application/json")
                .set("X-Firebase-Token", &sess.id_token);
            if include_bearer_header {
                req = req.set("Authorization", &format!("Bearer {}", sess.id_token));
            }
            req.send_string(&payload)
        })
    };

    let (mut status, mut body) = send_promo_request(&active, true)?;

    // Yandex Cloud Functions gateway rejects non-IAM `Authorization: Bearer <firebase_jwt>` with HTTP 403.
    // If 403 is not a business-logic JSON response from our handler (`{"ok": false, ...}`), retry using X-Firebase-Token + body.id_token.
    if status == 403 {
        let clean_body = sanitize_error_text(&body);
        eprintln!("[promo/redeem] HTTP 403 with Authorization header: {clean_body}");
        let is_app_json_rejection = serde_json::from_str::<serde_json::Value>(&body)
            .ok()
            .and_then(|v| v.get("ok").and_then(|x| x.as_bool()))
            == Some(false);
        if !is_app_json_rejection {
            let retry = send_promo_request(&active, false)?;
            status = retry.0;
            body = retry.1;
        }
    }

    if status == 401 {
        active = refresh_session(config, &active)?;
        let retry = send_promo_request(&active, true)?;
        status = retry.0;
        body = retry.1;
        if status == 403 {
            let is_app_json_rejection = serde_json::from_str::<serde_json::Value>(&body)
                .ok()
                .and_then(|v| v.get("ok").and_then(|x| x.as_bool()))
                == Some(false);
            if !is_app_json_rejection {
                let retry2 = send_promo_request(&active, false)?;
                status = retry2.0;
                body = retry2.1;
            }
        }
    }

    if status == 403 {
        let clean_body = sanitize_error_text(&body).trim().to_string();
        eprintln!("[promo/redeem] Final HTTP 403 body: {clean_body}");
        return Err(extract_cloud_error(&body, status));
    }
    if status >= 400 {
        return Err(extract_cloud_error(&body, status));
    }
    let v: serde_json::Value =
        serde_json::from_str(&body).map_err(|e| format!("Ошибка ответа сервера: {e}"))?;
    if v.get("ok").and_then(|x| x.as_bool()) != Some(true) {
        return Err(extract_cloud_error(&body, status));
    }
    let msg = v
        .get("message")
        .and_then(|x| x.as_str())
        .unwrap_or("Промокод успешно активирован!")
        .to_string();
    Ok((active, msg))
}

/// POST ?route=api/promo/create -> admin generates a promo code (days, max_uses: 1 = one-time, 0 = unlimited)
pub fn create_promo_code_via_cloud(
    session_2fa_token: &str,
    days: u64,
    max_uses: u32,
) -> Result<String, AdminGrantError> {
    let url = format!("{CLOUD_BACKEND_URL}?route=api/promo/create");
    let payload = json!({
        "session_2fa_token": session_2fa_token,
        "days": days,
        "max_uses": max_uses,
    })
    .to_string();
    let (status, body) = execute_with_retry(|ag| {
        ag.post(&url)
            .set("Content-Type", "application/json")
            .set("X-2FA-Token", session_2fa_token)
            .send_string(&payload)
    })
    .map_err(AdminGrantError::Failed)?;
    if status == 401 {
        return Err(AdminGrantError::TokenExpired(extract_cloud_error(&body, status)));
    }
    if status >= 400 {
        return Err(AdminGrantError::Failed(extract_cloud_error(&body, status)));
    }
    let v: serde_json::Value = serde_json::from_str(&body)
        .map_err(|e| AdminGrantError::Failed(format!("Ошибка ответа сервера: {e}")))?;
    if v.get("ok").and_then(|x| x.as_bool()) != Some(true) {
        return Err(AdminGrantError::Failed(extract_cloud_error(&body, status)));
    }
    let code = v
        .get("code")
        .and_then(|x| x.as_str())
        .filter(|s| !s.is_empty())
        .ok_or_else(|| AdminGrantError::Failed("Сервер не вернул промокод".to_string()))?
        .to_string();
    Ok(code)
}

/// POST ?route=api/promo/delete -> admin deletes a promo code from Firestore `promo_codes`
pub fn delete_promo_code_via_cloud(
    session_2fa_token: &str,
    code: &str,
) -> Result<String, AdminGrantError> {
    let clean_code = code.trim().to_uppercase();
    if clean_code.is_empty() {
        return Err(AdminGrantError::Failed("Введите промокод для удаления.".to_string()));
    }
    let url = format!("{CLOUD_BACKEND_URL}?route=api/promo/delete");
    let payload = json!({
        "session_2fa_token": session_2fa_token,
        "code": clean_code,
    })
    .to_string();
    let (status, body) = execute_with_retry(|ag| {
        ag.post(&url)
            .set("Content-Type", "application/json")
            .set("X-2FA-Token", session_2fa_token)
            .send_string(&payload)
    })
    .map_err(AdminGrantError::Failed)?;
    if status == 401 {
        return Err(AdminGrantError::TokenExpired(extract_cloud_error(&body, status)));
    }
    if status >= 400 {
        return Err(AdminGrantError::Failed(extract_cloud_error(&body, status)));
    }
    let v: serde_json::Value = serde_json::from_str(&body)
        .map_err(|e| AdminGrantError::Failed(format!("Ошибка ответа сервера: {e}")))?;
    if v.get("ok").and_then(|x| x.as_bool()) != Some(true) {
        return Err(AdminGrantError::Failed(extract_cloud_error(&body, status)));
    }
    let msg = v
        .get("message")
        .and_then(|x| x.as_str())
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .unwrap_or_else(|| format!("Промокод {clean_code} удалён."));
    Ok(msg)
}

/// Admin: find a user's uid by email field (structured runQuery on `users`).
#[allow(dead_code)]
pub fn lookup_uid_by_email(
    config: &FirebaseConfig,
    session: &AuthSession,
    email: &str,
) -> Result<(AuthSession, Option<String>), String> {
    let url = format!(
        "https://firestore.googleapis.com/v1/projects/{}/databases/(default)/documents:runQuery",
        config.project_id
    );
    let payload = json!({
        "structuredQuery": {
            "from": [{ "collectionId": "users" }],
            "where": { "fieldFilter": {
                "field": { "fieldPath": "email" },
                "op": "EQUAL",
                "value": { "stringValue": email.trim().to_lowercase() }
            }},
            "limit": 1
        }
    })
    .to_string();
    let (active, status, body) = authed_call(config, session, "POST", &url, Some(&payload))?;
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    let arr: serde_json::Value =
        serde_json::from_str(&body).map_err(|e| format!("Ошибка разбора поиска: {e}"))?;
    let uid = arr
        .as_array()
        .and_then(|a| {
            a.iter().find_map(|item| {
                item.get("document")?
                    .get("name")?
                    .as_str()
                    .and_then(|n| n.rsplit('/').next())
                    .map(|s| s.to_string())
            })
        });
    Ok((active, uid))
}

/// Admin: grant ("special") or revoke ("free") subscription on another user's doc.
#[allow(dead_code)]
pub fn admin_set_subscription(
    config: &FirebaseConfig,
    session: &AuthSession,
    target_uid: &str,
    tier: &str,
    expires_at: u64,
    permanent: bool,
) -> Result<AuthSession, String> {
    let url = format!(
        "{}?updateMask.fieldPaths=subscription_tier&updateMask.fieldPaths=subscription_expires_at&updateMask.fieldPaths=subscription_permanent&updateMask.fieldPaths=granted_by",
        firestore_doc_url(config, target_uid)
    );
    let payload = json!({ "fields": {
        "subscription_tier": { "stringValue": tier },
        "subscription_expires_at": { "integerValue": expires_at.to_string() },
        "subscription_permanent": { "booleanValue": permanent },
        "granted_by": { "stringValue": ADMIN_EMAIL }
    }})
    .to_string();
    let (active, status, body) = authed_call(config, session, "PATCH", &url, Some(&payload))?;
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    Ok(active)
}

/// POST {api}/create-payment -> (confirmation_url, payment_id)
#[allow(dead_code)]
pub fn create_payment(
    api_url: &str,
    session: &AuthSession,
    plan: &str,
    return_url: &str,
) -> Result<(String, String), String> {
    let url = format!("{}/create-payment", api_url.trim_end_matches('/'));
    let payload = json!({
        "uid": session.user_id,
        "email": session.email.trim().to_lowercase(),
        "plan": plan,
        "return_url": return_url
    })
    .to_string();
    let (status, body) = execute_with_retry(|ag| {
        ag.post(&url)
            .set("Content-Type", "application/json")
            .send_string(&payload)
    })?;
    if status >= 400 {
        return Err(format!("Платёжный сервис вернул ошибку ({status}): {body}"));
    }
    let v: serde_json::Value =
        serde_json::from_str(&body).map_err(|e| format!("Ошибка ответа платёжного сервиса: {e}"))?;
    let conf = v
        .get("confirmation_url")
        .and_then(|x| x.as_str())
        .ok_or_else(|| "В ответе нет confirmation_url".to_string())?
        .to_string();
    let pid = v
        .get("payment_id")
        .and_then(|x| x.as_str())
        .unwrap_or("")
        .to_string();
    Ok((conf, pid))
}

// ===================== v1.8.0: friends & live watching status =====================

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct CurrentWatchingInfo {
    pub title: String,
    pub episode: u32,
    pub episodes_total: u32,
    pub poster_url: String,
    pub updated_at: u64,
    pub shikimori_id: u64,
    pub anime_id: u64,
    pub source: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct FriendWatchingItem {
    pub title: String,
    pub current_episode: u32,
    pub episodes_total: u32,
    pub poster_url: String,
    pub shikimori_id: u64,
    pub anime_id: u64,
    pub source: String,
}

#[allow(dead_code)]
#[derive(Debug, Clone, Default)]
pub struct FriendProfile {
    pub uid: String,
    pub friend_code: String,
    pub nickname: String,
    pub email: String,
    pub avatar_b64: String,
    pub avatar_url: String,
    pub is_premium: bool,
    pub tier: String,
    pub last_seen: u64,
    /// "accepted" | "pending_in" | "pending_out" | "" (search result)
    pub status: String,
    pub created_at: u64,
    pub hide_watching_status: bool,
    pub current_watching: Option<CurrentWatchingInfo>,
    pub watching_list: Vec<FriendWatchingItem>,
    pub all_entries: Vec<WatchedEntry>,
    pub avatar_frame: String,
    pub watch_streak_days: u32,
}

impl FriendProfile {
    pub fn display_name(&self) -> &str {
        let n = self.nickname.trim();
        if !n.is_empty() {
            n
        } else if is_valid_friend_code(&self.friend_code) {
            self.friend_code.trim()
        } else if !self.email.trim().is_empty() {
            self.email.trim()
        } else {
            "Пользователь"
        }
    }

    pub fn is_online_recently(&self) -> bool {
        let now = now_unix();
        self.last_seen > 0 && now.saturating_sub(self.last_seen) <= 900
    }
}

fn firestore_friend_doc_url(config: &FirebaseConfig, uid: &str, friend_uid: &str) -> String {
    format!(
        "https://firestore.googleapis.com/v1/projects/{}/databases/(default)/documents/users/{}/friends/{}",
        config.project_id, uid, friend_uid
    )
}

fn firestore_friends_col_url(config: &FirebaseConfig, uid: &str) -> String {
    format!(
        "https://firestore.googleapis.com/v1/projects/{}/databases/(default)/documents/users/{}/friends?pageSize=100",
        config.project_id, uid
    )
}

static FRIEND_CODE_LOCK: OnceLock<Mutex<()>> = OnceLock::new();

fn firestore_friend_code_doc_url(config: &FirebaseConfig, code: &str) -> String {
    format!(
        "https://firestore.googleapis.com/v1/projects/{}/databases/(default)/documents/friend_codes/{}",
        config.project_id, code
    )
}

fn firestore_commit_url(config: &FirebaseConfig) -> String {
    format!(
        "https://firestore.googleapis.com/v1/projects/{}/databases/(default)/documents:commit",
        config.project_id
    )
}

fn firestore_doc_resource_name(config: &FirebaseConfig, rel_path: &str) -> String {
    format!(
        "projects/{}/databases/(default)/documents/{}",
        config.project_id, rel_path
    )
}

fn is_firestore_precondition_error(status: u16, body: &str) -> bool {
    if status == 409 || status == 412 {
        return true;
    }
    if status == 400 {
        let low = body.to_lowercase();
        return low.contains("failed_precondition")
            || low.contains("already_exists")
            || low.contains("already exists")
            || low.contains("precondition")
            || low.contains("aborted")
            || low.contains("updatetime")
            || low.contains("update_time");
    }
    false
}

enum RemoteUserDocState {
    NotFound,
    Exists {
        update_time: String,
        profile: ProfileData,
    },
}

fn fetch_user_doc_state(
    config: &FirebaseConfig,
    session: &AuthSession,
) -> Result<(AuthSession, RemoteUserDocState), String> {
    let url = firestore_doc_url(config, &session.user_id);
    let (active, status, body) = authed_call(config, session, "GET", &url, None)?;
    if status == 404 {
        return Ok((active, RemoteUserDocState::NotFound));
    }
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    let doc: serde_json::Value =
        serde_json::from_str(&body).map_err(|e| format!("Ошибка разбора профиля: {e}"))?;
    let update_time = doc
        .get("updateTime")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .trim()
        .to_string();
    let profile = doc
        .get("fields")
        .map(parse_profile_fields)
        .unwrap_or_default();
    Ok((
        active,
        RemoteUserDocState::Exists {
            update_time,
            profile,
        },
    ))
}

fn firestore_chat_doc_url(config: &FirebaseConfig, chat_id: &str) -> String {
    format!(
        "https://firestore.googleapis.com/v1/projects/{}/databases/(default)/documents/chats/{}",
        config.project_id, chat_id
    )
}

fn firestore_chat_messages_url(config: &FirebaseConfig, chat_id: &str) -> String {
    format!(
        "https://firestore.googleapis.com/v1/projects/{}/databases/(default)/documents/chats/{}/messages",
        config.project_id, chat_id
    )
}

fn firestore_release_comments_url(config: &FirebaseConfig, release_key: &str) -> String {
    format!(
        "https://firestore.googleapis.com/v1/projects/{}/databases/(default)/documents/release_comments/{}/comments",
        config.project_id, release_key
    )
}

pub fn normalize_friend_code(raw: &str) -> String {
    raw.chars().filter(|c| c.is_ascii_digit()).collect()
}

pub fn is_valid_friend_code(code: &str) -> bool {
    code.len() == 8 && code.bytes().all(|b| b.is_ascii_digit())
}

/// Cryptographically random 8-digit code in 10_000_000..=99_999_999 using OS CSPRNG (rejection sampling).
pub fn generate_friend_code() -> Result<String, String> {
    const RANGE: u64 = 90_000_000;
    const LIMIT: u64 = u64::MAX - (u64::MAX % RANGE);
    let mut buf = [0u8; 8];
    loop {
        getrandom::getrandom(&mut buf)
            .map_err(|e| format!("Ошибка генерации кода друга (OS RNG): {e}"))?;
        let n = u64::from_le_bytes(buf);
        if n < LIMIT {
            return Ok(format!("{}", 10_000_000 + (n % RANGE)));
        }
    }
}

fn build_friend_code_fields(uid: &str, code: &str, profile: &ProfileData) -> serde_json::Value {
    let now = now_unix();
    let is_prem = profile.is_premium_active();
    let frame = if is_prem {
        profile.effective_avatar_frame()
    } else {
        "none"
    };
    json!({
        "uid": { "stringValue": uid },
        "friend_code": { "stringValue": code },
        "nickname": { "stringValue": profile.nickname.trim() },
        "avatar": { "stringValue": profile.avatar },
        "avatar_url": { "stringValue": "" },
        "is_premium": { "booleanValue": is_prem },
        "avatar_frame": { "stringValue": frame },
        "updated_at": { "integerValue": now.to_string() }
    })
}

fn build_friend_code_payload(uid: &str, code: &str, profile: &ProfileData) -> String {
    json!({
        "fields": build_friend_code_fields(uid, code, profile)
    })
    .to_string()
}

fn build_ensure_friend_code_commit_payload(
    config: &FirebaseConfig,
    uid: &str,
    candidate: &str,
    profile: &ProfileData,
    existing_update_time: Option<&str>,
) -> String {
    let user_name = firestore_doc_resource_name(config, &format!("users/{uid}"));
    let fc_name = firestore_doc_resource_name(config, &format!("friend_codes/{candidate}"));
    let user_write = match existing_update_time {
        Some(ts) => json!({
            "update": {
                "name": user_name,
                "fields": {
                    "friend_code": { "stringValue": candidate }
                }
            },
            "updateMask": {
                "fieldPaths": ["friend_code"]
            },
            "currentDocument": {
                "updateTime": ts
            }
        }),
        None => json!({
            "update": {
                "name": user_name,
                "fields": {
                    "friend_code": { "stringValue": candidate }
                }
            },
            "currentDocument": {
                "exists": false
            }
        }),
    };
    let fc_write = json!({
        "update": {
            "name": fc_name,
            "fields": build_friend_code_fields(uid, candidate, profile)
        },
        "currentDocument": {
            "exists": false
        }
    });
    json!({
        "writes": [user_write, fc_write]
    })
    .to_string()
}

/// Ensures the user has a unique 8-digit `friend_code` in `/users/{uid}` and `/friend_codes/{code}`.
/// Always fetches `/users/{uid}` first, adopts an existing remote code without creating a new
/// `/friend_codes` document, and commits new codes atomically with preconditions.
pub fn ensure_friend_code(
    config: &FirebaseConfig,
    session: &AuthSession,
    profile: &ProfileData,
) -> Result<(AuthSession, String), String> {
    let _guard = FRIEND_CODE_LOCK
        .get_or_init(|| Mutex::new(()))
        .lock()
        .unwrap_or_else(|e| e.into_inner());

    let mut active = ensure_fresh_session(config, session)?;
    let commit_url = firestore_commit_url(config);

    for attempt in 0..8usize {
        let (s1, state) = fetch_user_doc_state(config, &active)?;
        active = s1;

        let (existing_update_time, public_profile) = match state {
            RemoteUserDocState::Exists {
                update_time,
                profile: remote_prof,
            } => {
                let remote_code = normalize_friend_code(&remote_prof.friend_code);
                if is_valid_friend_code(&remote_code) {
                    return Ok((active, remote_code));
                }
                if update_time.is_empty() {
                    return Err(
                        "Firestore не вернул updateTime документа пользователя.".to_string(),
                    );
                }
                let mut merged = remote_prof;
                if merged.nickname.trim().is_empty() {
                    merged.nickname = profile.nickname.clone();
                }
                if merged.avatar.trim().is_empty() {
                    merged.avatar = profile.avatar.clone();
                }
                (Some(update_time), merged)
            }
            RemoteUserDocState::NotFound => (None, profile.clone()),
        };

        let candidate = generate_friend_code()?;
        let commit_payload = build_ensure_friend_code_commit_payload(
            config,
            &active.user_id,
            &candidate,
            &public_profile,
            existing_update_time.as_deref(),
        );
        let (s2, status, body) =
            authed_call(config, &active, "POST", &commit_url, Some(&commit_payload))?;
        active = s2;

        if status < 400 {
            return Ok((active, candidate));
        }
        if is_firestore_precondition_error(status, &body) {
            thread::sleep(Duration::from_millis(150 * (attempt as u64 + 1)));
            continue;
        }
        return Err(translate_firebase_error(&body));
    }
    Err("Не удалось сгенерировать уникальный код друга. Попробуйте позже.".to_string())
}

/// Syncs public friend discovery profile fields to an existing `/friend_codes/{code}` document.
pub fn sync_friend_code_profile(
    config: &FirebaseConfig,
    session: &AuthSession,
    profile: &ProfileData,
) -> Result<AuthSession, String> {
    let code = normalize_friend_code(&profile.friend_code);
    if !is_valid_friend_code(&code) {
        return Ok(session.clone());
    }
    let url = format!(
        "{}?currentDocument.exists=true",
        firestore_friend_code_doc_url(config, &code)
    );
    let payload = build_friend_code_payload(&session.user_id, &code, profile);
    let (active, status, body) = authed_call(config, session, "PATCH", &url, Some(&payload))?;
    if status == 404 {
        return Ok(active);
    }
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    Ok(active)
}

fn build_watching_items(entries: &[WatchedEntry]) -> Vec<FriendWatchingItem> {
    entries
        .iter()
        .filter(|e| crate::models::normalize_status(&e.status) == crate::models::STATUS_WATCHING)
        .take(10)
        .map(|e| FriendWatchingItem {
            title: e.title.clone(),
            current_episode: e.current_episode,
            episodes_total: e.effective_total_episodes(),
            poster_url: e
                .poster_url
                .clone()
                .or_else(|| e.thumb_url.clone())
                .unwrap_or_default(),
            shikimori_id: e.shikimori_id.unwrap_or(0),
            anime_id: e.id,
            source: match e.source {
                crate::models::AnimeSource::Shikimori => "Shikimori".to_string(),
                crate::models::AnimeSource::AniLiberty => "AniLiberty".to_string(),
            },
        })
        .collect()
}

pub const LAST_SEEN_THROTTLE_SECS: u64 = 300;

static LAST_SEEN_PUSHED_AT: AtomicU64 = AtomicU64::new(0);

pub fn reset_last_seen_throttle() {
    LAST_SEEN_PUSHED_AT.store(0, Ordering::Relaxed);
}

fn try_claim_last_seen(now: u64) -> Option<u64> {
    loop {
        let prev = LAST_SEEN_PUSHED_AT.load(Ordering::Acquire);
        if prev > 0 && now.saturating_sub(prev) < LAST_SEEN_THROTTLE_SECS {
            return None;
        }
        if LAST_SEEN_PUSHED_AT
            .compare_exchange(prev, now, Ordering::AcqRel, Ordering::Acquire)
            .is_ok()
        {
            return Some(prev);
        }
    }
}

fn rollback_last_seen(claimed_now: u64, prev: u64) {
    let _ = LAST_SEEN_PUSHED_AT.compare_exchange(
        claimed_now,
        prev,
        Ordering::AcqRel,
        Ordering::Acquire,
    );
}

#[derive(Debug, Clone)]
pub enum CurrentWatchingUpdate {
    Keep,
    Set(CurrentWatchingInfo),
    Clear,
}

fn build_public_status_fields(
    session: &AuthSession,
    profile: &ProfileData,
    entries: &[WatchedEntry],
    current_watching: CurrentWatchingUpdate,
    now: u64,
    include_last_seen: bool,
    include_is_premium: bool,
    mask: &mut Vec<&'static str>,
    fields: &mut serde_json::Map<String, serde_json::Value>,
) {
    let watching_items = build_watching_items(entries);

    let effective_cw = if profile.hide_watching_status {
        CurrentWatchingUpdate::Clear
    } else {
        current_watching
    };

    let nick = profile.nickname.trim();
    for key in ["email", "hide_watching_status", "watching_list"] {
        if !mask.contains(&key) {
            mask.push(key);
        }
    }
    if !matches!(effective_cw, CurrentWatchingUpdate::Keep) && !mask.contains(&"current_watching") {
        mask.push("current_watching");
    }
    if include_is_premium && !mask.contains(&"is_premium") {
        mask.push("is_premium");
    }
    if include_last_seen && !mask.contains(&"last_seen") {
        mask.push("last_seen");
    }

    fields.insert(
        "email".into(),
        json!({ "stringValue": session.email.trim().to_lowercase() }),
    );
    if !nick.is_empty() {
        if !mask.contains(&"nickname") {
            mask.push("nickname");
        }
        if !mask.contains(&"nickname_lower") {
            mask.push("nickname_lower");
        }
        fields.insert("nickname".into(), json!({ "stringValue": nick }));
        fields.insert(
            "nickname_lower".into(),
            json!({ "stringValue": nick.to_lowercase() }),
        );
    }
    if include_is_premium {
        fields.insert(
            "is_premium".into(),
            json!({ "booleanValue": profile.is_premium_active() }),
        );
    }
    if include_last_seen {
        fields.insert("last_seen".into(), json!({ "integerValue": now.to_string() }));
    }
    fields.insert(
        "hide_watching_status".into(),
        json!({ "booleanValue": profile.hide_watching_status }),
    );

    match effective_cw {
        CurrentWatchingUpdate::Set(cw) => {
            fields.insert(
                "current_watching".into(),
                json!({
                    "mapValue": {
                        "fields": {
                            "title": { "stringValue": cw.title },
                            "episode": { "integerValue": cw.episode.to_string() },
                            "episodes_total": { "integerValue": cw.episodes_total.to_string() },
                            "poster_url": { "stringValue": cw.poster_url },
                            "updated_at": { "integerValue": (if cw.updated_at > 0 { cw.updated_at } else { now }).to_string() },
                            "shikimori_id": { "integerValue": cw.shikimori_id.to_string() },
                            "anime_id": { "integerValue": cw.anime_id.to_string() },
                            "source": { "stringValue": cw.source }
                        }
                    }
                }),
            );
        }
        CurrentWatchingUpdate::Clear => {
            fields.insert("current_watching".into(), json!({ "nullValue": null }));
        }
        CurrentWatchingUpdate::Keep => {}
    }

    let arr_vals: Vec<serde_json::Value> = watching_items
        .into_iter()
        .map(|w| {
            json!({
                "mapValue": {
                    "fields": {
                        "title": { "stringValue": w.title },
                        "current_episode": { "integerValue": w.current_episode.to_string() },
                        "episodes_total": { "integerValue": w.episodes_total.to_string() },
                        "poster_url": { "stringValue": w.poster_url },
                        "shikimori_id": { "integerValue": w.shikimori_id.to_string() },
                        "anime_id": { "integerValue": w.anime_id.to_string() },
                        "source": { "stringValue": w.source }
                    }
                }
            })
        })
        .collect();
    fields.insert(
        "watching_list".into(),
        json!({ "arrayValue": { "values": arr_vals } }),
    );
}

pub fn push_cloud_watched_and_status(
    config: &FirebaseConfig,
    session: &AuthSession,
    profile: &ProfileData,
    entries: &[WatchedEntry],
    updated_at: u64,
    current_watching: CurrentWatchingUpdate,
    include_is_premium: bool,
    daily_anime: Option<&storage::DailyAnimeState>,
) -> Result<(AuthSession, u64), String> {
    if !config.is_configured() {
        return Err("Firebase не настроен.".to_string());
    }
    let now = now_unix();
    let ts = if updated_at > 0 { updated_at } else { now };
    let claimed_last_seen_prev = try_claim_last_seen(now);
    let include_last_seen = claimed_last_seen_prev.is_some();
    let watched_json = match serde_json::to_string(entries) {
        Ok(s) => s,
        Err(e) => {
            if let Some(prev) = claimed_last_seen_prev {
                rollback_last_seen(now, prev);
            }
            return Err(format!("Ошибка сериализации списка: {e}"));
        }
    };

    let mut mask = vec!["watched_json", "updated_at"];
    let mut fields = serde_json::Map::new();
    fields.insert("watched_json".into(), json!({ "stringValue": watched_json }));
    fields.insert("updated_at".into(), json!({ "integerValue": ts.to_string() }));
    if let Some(daily) = daily_anime {
        if daily.has_data() && storage::is_valid_ymd(&daily.date) {
            mask.push("daily_anime");
            fields.insert("daily_anime".into(), daily_anime_to_firestore_value(daily));
        }
    }

    build_public_status_fields(
        session,
        profile,
        entries,
        current_watching,
        now,
        include_last_seen,
        include_is_premium,
        &mut mask,
        &mut fields,
    );

    let query = mask
        .iter()
        .map(|m| format!("updateMask.fieldPaths={m}"))
        .collect::<Vec<_>>()
        .join("&");
    let url = format!("{}?{}", firestore_doc_url(config, &session.user_id), query);
    let payload = json!({ "fields": serde_json::Value::Object(fields) }).to_string();
    let (active, status, body) = match authed_call(config, session, "PATCH", &url, Some(&payload)) {
        Ok(res) => res,
        Err(err) => {
            if let Some(prev) = claimed_last_seen_prev {
                rollback_last_seen(now, prev);
            }
            return Err(err);
        }
    };
    if status >= 400 {
        if let Some(prev) = claimed_last_seen_prev {
            rollback_last_seen(now, prev);
        }
        return Err(translate_firebase_error(&body));
    }
    Ok((active, ts))
}

pub fn push_public_status(
    config: &FirebaseConfig,
    session: &AuthSession,
    profile: &ProfileData,
    entries: &[WatchedEntry],
    current_watching: CurrentWatchingUpdate,
    include_is_premium: bool,
) -> Result<AuthSession, String> {
    let now = now_unix();
    let claimed_last_seen_prev = try_claim_last_seen(now);
    let include_last_seen = claimed_last_seen_prev.is_some();
    if matches!(current_watching, CurrentWatchingUpdate::Keep)
        && !profile.hide_watching_status
        && !include_last_seen
    {
        return Ok(session.clone());
    }

    let mut mask = Vec::new();
    let mut fields = serde_json::Map::new();
    build_public_status_fields(
        session,
        profile,
        entries,
        current_watching,
        now,
        include_last_seen,
        include_is_premium,
        &mut mask,
        &mut fields,
    );

    let query = mask
        .iter()
        .map(|m| format!("updateMask.fieldPaths={m}"))
        .collect::<Vec<_>>()
        .join("&");
    let url = format!("{}?{}", firestore_doc_url(config, &session.user_id), query);
    let payload = json!({ "fields": serde_json::Value::Object(fields) }).to_string();
    let (active, status, body) = match authed_call(config, session, "PATCH", &url, Some(&payload)) {
        Ok(res) => res,
        Err(err) => {
            if let Some(prev) = claimed_last_seen_prev {
                rollback_last_seen(now, prev);
            }
            return Err(err);
        }
    };
    if status >= 400 {
        if let Some(prev) = claimed_last_seen_prev {
            rollback_last_seen(now, prev);
        }
        return Err(translate_firebase_error(&body));
    }
    Ok(active)
}

fn parse_friend_user_doc(
    uid: String,
    fields: &serde_json::Value,
    status: String,
    created_at: u64,
) -> FriendProfile {
    let profile = parse_profile_fields(fields);
    let tier = profile.effective_tier().to_string();
    let is_prem = fv_bool(fields, "is_premium").unwrap_or_else(|| profile.is_premium_active())
        || profile.is_premium_active();
    let hide_watching_status =
        profile.hide_watching_status || fv_bool(fields, "hide_watching_status").unwrap_or(false);
    let current_watching = if hide_watching_status {
        None
    } else {
        fields
            .get("current_watching")
            .and_then(|v| v.get("mapValue"))
            .and_then(|m| m.get("fields"))
            .and_then(|f| {
                let title = fv_string(f, "title").unwrap_or_default();
                if title.trim().is_empty() {
                    None
                } else {
                    Some(CurrentWatchingInfo {
                        title,
                        episode: fv_int(f, "episode").unwrap_or(0) as u32,
                        episodes_total: fv_int(f, "episodes_total").unwrap_or(0) as u32,
                        poster_url: fv_string(f, "poster_url").unwrap_or_default(),
                        updated_at: fv_int(f, "updated_at").unwrap_or(0),
                        shikimori_id: fv_int(f, "shikimori_id").unwrap_or(0),
                        anime_id: fv_int(f, "anime_id").unwrap_or(0),
                        source: fv_string(f, "source").unwrap_or_else(|| "AniLiberty".to_string()),
                    })
                }
            })
    };

    let mut watching_list = Vec::new();
    if let Some(vals) = fields
        .get("watching_list")
        .and_then(|v| v.get("arrayValue"))
        .and_then(|a| a.get("values"))
        .and_then(|v| v.as_array())
    {
        for item in vals {
            if let Some(f) = item.get("mapValue").and_then(|m| m.get("fields")) {
                let title = fv_string(f, "title").unwrap_or_default();
                if !title.trim().is_empty() {
                    watching_list.push(FriendWatchingItem {
                        title,
                        current_episode: fv_int(f, "current_episode").unwrap_or(0) as u32,
                        episodes_total: fv_int(f, "episodes_total").unwrap_or(0) as u32,
                        poster_url: fv_string(f, "poster_url").unwrap_or_default(),
                        shikimori_id: fv_int(f, "shikimori_id").unwrap_or(0),
                        anime_id: fv_int(f, "anime_id").unwrap_or(0),
                        source: fv_string(f, "source").unwrap_or_else(|| "AniLiberty".to_string()),
                    });
                }
            }
        }
    }

    let all_entries: Vec<WatchedEntry> = fv_string(fields, "watched_json")
        .and_then(|raw| serde_json::from_str::<Vec<WatchedEntry>>(&raw).ok())
        .unwrap_or_default();

    FriendProfile {
        uid,
        friend_code: profile.friend_code,
        nickname: profile.nickname,
        email: fv_string(fields, "email").unwrap_or_default(),
        avatar_b64: profile.avatar,
        avatar_url: fv_string(fields, "avatar_url").unwrap_or_default(),
        is_premium: is_prem,
        tier,
        last_seen: fv_int(fields, "last_seen")
            .or_else(|| fv_int(fields, "updated_at"))
            .unwrap_or(0),
        status,
        created_at,
        hide_watching_status,
        current_watching,
        watching_list,
        all_entries,
        avatar_frame: if is_prem {
            profile.avatar_frame
        } else {
            "none".to_string()
        },
        watch_streak_days: profile.watch_streak_days,
    }
}

/// Exact-match friend lookup by random 8-digit `friend_code` (no `/users` listing).
pub fn search_users_for_friends(
    config: &FirebaseConfig,
    session: &AuthSession,
    raw_query: &str,
) -> Result<(AuthSession, Vec<FriendProfile>), String> {
    let code = normalize_friend_code(raw_query);
    if code.is_empty() {
        return Ok((session.clone(), Vec::new()));
    }
    if !is_valid_friend_code(&code) {
        return Err("Введите ровно 8 цифр кода друга.".to_string());
    }
    let url = firestore_friend_code_doc_url(config, &code);
    let (active, status, body) = authed_call(config, session, "GET", &url, None)?;
    if status == 404 {
        return Ok((active, Vec::new()));
    }
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    let doc: serde_json::Value =
        serde_json::from_str(&body).map_err(|e| format!("Ошибка разбора кода друга: {e}"))?;
    let Some(fields) = doc.get("fields") else {
        return Ok((active, Vec::new()));
    };
    let uid = fv_string(fields, "uid").unwrap_or_default();
    if uid.is_empty() {
        return Ok((active, Vec::new()));
    }
    if uid == active.user_id {
        return Err("Это ваш собственный код друга.".to_string());
    }
    let is_prem = fv_bool(fields, "is_premium").unwrap_or(false);
    let profile = FriendProfile {
        uid,
        friend_code: fv_string(fields, "friend_code").unwrap_or(code),
        nickname: fv_string(fields, "nickname").unwrap_or_default(),
        avatar_b64: fv_string(fields, "avatar").unwrap_or_default(),
        avatar_url: fv_string(fields, "avatar_url").unwrap_or_default(),
        is_premium: is_prem,
        avatar_frame: if is_prem {
            fv_string(fields, "avatar_frame").unwrap_or_else(|| "none".to_string())
        } else {
            "none".to_string()
        },
        last_seen: fv_int(fields, "updated_at").unwrap_or(0),
        ..Default::default()
    };
    Ok((active, vec![profile]))
}

pub fn fetch_friends_list(
    config: &FirebaseConfig,
    session: &AuthSession,
) -> Result<(AuthSession, Vec<FriendProfile>), String> {
    let url = firestore_friends_col_url(config, &session.user_id);
    let (mut active, status, body) = authed_call(config, session, "GET", &url, None)?;
    if status == 404 {
        return Ok((active, Vec::new()));
    }
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }

    let parsed: serde_json::Value =
        serde_json::from_str(&body).map_err(|e| format!("Ошибка разбора списка друзей: {e}"))?;
    let mut relations: Vec<(String, String, u64)> = Vec::new();
    if let Some(docs) = parsed.get("documents").and_then(|d| d.as_array()) {
        for doc in docs {
            let Some(fuid) = doc
                .get("name")
                .and_then(|n| n.as_str())
                .and_then(|n| n.rsplit('/').next())
                .map(|s| s.to_string())
            else {
                continue;
            };
            let fields = doc.get("fields");
            let st = fields
                .and_then(|f| fv_string(f, "status"))
                .unwrap_or_else(|| "accepted".to_string());
            let created_at = fields.and_then(|f| fv_int(f, "created_at")).unwrap_or(0);
            relations.push((fuid, st, created_at));
        }
    }

    let mut out = Vec::with_capacity(relations.len());
    for (fuid, st, created_at) in relations {
        let u_url = firestore_doc_url(config, &fuid);
        match authed_call(config, &active, "GET", &u_url, None) {
            Ok((s2, u_status, u_body)) => {
                active = s2;
                if u_status < 400 {
                    if let Ok(u_doc) = serde_json::from_str::<serde_json::Value>(&u_body) {
                        if let Some(fields) = u_doc.get("fields") {
                            out.push(parse_friend_user_doc(fuid, fields, st, created_at));
                            continue;
                        }
                    }
                }
                out.push(FriendProfile {
                    uid: fuid,
                    status: st,
                    created_at,
                    ..Default::default()
                });
            }
            Err(_) => {
                out.push(FriendProfile {
                    uid: fuid,
                    status: st,
                    created_at,
                    ..Default::default()
                });
            }
        }
    }

    // Sort: pending_in first, then accepted (online / watching first), then pending_out
    out.sort_by(|a, b| {
        let rank = |s: &str| match s {
            "pending_in" => 0u8,
            "accepted" => 1u8,
            "pending_out" => 2u8,
            _ => 3u8,
        };
        rank(&a.status)
            .cmp(&rank(&b.status))
            .then_with(|| b.last_seen.cmp(&a.last_seen))
    });

    Ok((active, out))
}

pub fn send_friend_request(
    config: &FirebaseConfig,
    session: &AuthSession,
    target_uid: &str,
) -> Result<AuthSession, String> {
    if target_uid == session.user_id {
        return Err("Нельзя добавить себя в друзья.".to_string());
    }
    let now = now_unix();
    let out_url = firestore_friend_doc_url(config, &session.user_id, target_uid);
    let out_payload = json!({
        "fields": {
            "status": { "stringValue": "pending_out" },
            "created_at": { "integerValue": now.to_string() }
        }
    })
    .to_string();
    let (active, status, body) = authed_call(config, session, "PATCH", &out_url, Some(&out_payload))?;
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }

    let in_url = firestore_friend_doc_url(config, target_uid, &active.user_id);
    let in_payload = json!({
        "fields": {
            "status": { "stringValue": "pending_in" },
            "created_at": { "integerValue": now.to_string() }
        }
    })
    .to_string();
    let (active2, status2, body2) = authed_call(config, &active, "PATCH", &in_url, Some(&in_payload))?;
    if status2 >= 400 {
        return Err(translate_firebase_error(&body2));
    }
    Ok(active2)
}

pub fn accept_friend_request(
    config: &FirebaseConfig,
    session: &AuthSession,
    friend_uid: &str,
) -> Result<AuthSession, String> {
    let now = now_unix();
    let payload = json!({
        "fields": {
            "status": { "stringValue": "accepted" },
            "created_at": { "integerValue": now.to_string() }
        }
    })
    .to_string();
    let url1 = firestore_friend_doc_url(config, &session.user_id, friend_uid);
    let (active, status, body) = authed_call(config, session, "PATCH", &url1, Some(&payload))?;
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    let url2 = firestore_friend_doc_url(config, friend_uid, &active.user_id);
    let (active2, status2, body2) = authed_call(config, &active, "PATCH", &url2, Some(&payload))?;
    if status2 >= 400 {
        return Err(translate_firebase_error(&body2));
    }
    Ok(active2)
}

pub fn remove_friend_or_request(
    config: &FirebaseConfig,
    session: &AuthSession,
    friend_uid: &str,
) -> Result<AuthSession, String> {
    let url1 = firestore_friend_doc_url(config, &session.user_id, friend_uid);
    let (active, status, body) = authed_call(config, session, "DELETE", &url1, None)?;
    if status >= 400 && status != 404 {
        return Err(translate_firebase_error(&body));
    }
    let url2 = firestore_friend_doc_url(config, friend_uid, &active.user_id);
    let (active2, status2, body2) = authed_call(config, &active, "DELETE", &url2, None)?;
    if status2 >= 400 && status2 != 404 {
        return Err(translate_firebase_error(&body2));
    }
    Ok(active2)
}

/// Permanently deletes the user's `friends` subcollection, `users/{uid}` Firestore document,
/// and Firebase Authentication account.
pub fn delete_account(config: &FirebaseConfig, session: &AuthSession) -> Result<(), String> {
    if !config.is_configured() {
        return Err("Firebase не настроен.".to_string());
    }
    let mut active = ensure_fresh_session(config, session)?;

    // 1. Delete all documents in `users/{uid}/friends` (and reciprocal links in friends' subcollections)
    let friends_url = format!(
        "{}?pageSize=200",
        firestore_friends_col_url(config, &active.user_id)
    );
    if let Ok((s1, st1, body1)) = authed_call(config, &active, "GET", &friends_url, None) {
        active = s1;
        if st1 == 200 {
            if let Ok(val) = serde_json::from_str::<serde_json::Value>(&body1) {
                if let Some(docs) = val.get("documents").and_then(|d| d.as_array()) {
                    for doc in docs {
                        if let Some(name) = doc.get("name").and_then(|n| n.as_str()) {
                            if let Some(friend_uid) = name.rsplit('/').next() {
                                if !friend_uid.is_empty() {
                                    let own_friend_url =
                                        firestore_friend_doc_url(config, &active.user_id, friend_uid);
                                    if let Ok((s2, _, _)) =
                                        authed_call(config, &active, "DELETE", &own_friend_url, None)
                                    {
                                        active = s2;
                                    }
                                    let other_friend_url =
                                        firestore_friend_doc_url(config, friend_uid, &active.user_id);
                                    if let Ok((s3, _, _)) = authed_call(
                                        config,
                                        &active,
                                        "DELETE",
                                        &other_friend_url,
                                        None,
                                    ) {
                                        active = s3;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // 1b. Delete public `/friend_codes/{code}` document if assigned
    let doc_url = firestore_doc_url(config, &active.user_id);
    if let Ok((s_get, get_st, get_body)) = authed_call(config, &active, "GET", &doc_url, None) {
        active = s_get;
        if get_st == 200 {
            if let Ok(val) = serde_json::from_str::<serde_json::Value>(&get_body) {
                if let Some(code) = val
                    .get("fields")
                    .and_then(|f| fv_string(f, "friend_code"))
                    .map(|s| normalize_friend_code(&s))
                    .filter(|s| is_valid_friend_code(s))
                {
                    let fc_url = firestore_friend_code_doc_url(config, &code);
                    if let Ok((s_fc, _, _)) = authed_call(config, &active, "DELETE", &fc_url, None) {
                        active = s_fc;
                    }
                }
            }
        }
    }

    // 2. Delete `users/{uid}` document in Cloud Firestore
    let (s_doc, doc_status, doc_body) = authed_call(config, &active, "DELETE", &doc_url, None)?;
    active = s_doc;
    if doc_status >= 400 && doc_status != 404 && doc_status != 403 {
        return Err(translate_firebase_error(&doc_body));
    }

    // 3. Delete Firebase Authentication account
    let auth_url = format!(
        "https://identitytoolkit.googleapis.com/v1/accounts:delete?key={}",
        config.api_key
    );
    let payload = json!({
        "idToken": active.id_token
    })
    .to_string();
    let (auth_status, auth_body) = execute_with_retry(|ag| {
        ag.post(&auth_url)
            .set("Content-Type", "application/json")
            .send_string(&payload)
    })?;
    if auth_status >= 400 {
        return Err(translate_firebase_error(&auth_body));
    }

    Ok(())
}

/// Saves or updates a trusted 2FA device entry in `users/{uid}.trusted_devices` in Firestore.
// ===================== Direct Friend Chat & Season Comments =====================

pub fn chat_id_for_users(uid_a: &str, uid_b: &str) -> String {
    if uid_a <= uid_b {
        format!("{uid_a}_{uid_b}")
    } else {
        format!("{uid_b}_{uid_a}")
    }
}

#[allow(dead_code)]
#[derive(Debug, Clone, Default)]
pub struct ChatMessage {
    pub id: String,
    pub sender_uid: String,
    pub sender_name: String,
    pub text: String,
    pub created_at: u64,
}

pub fn fetch_chat_messages(
    config: &FirebaseConfig,
    session: &AuthSession,
    friend_uid: &str,
) -> Result<(AuthSession, Vec<ChatMessage>), String> {
    let chat_id = chat_id_for_users(&session.user_id, friend_uid);
    let url = format!("{}?pageSize=100", firestore_chat_messages_url(config, &chat_id));
    let (active, status, body) = authed_call(config, session, "GET", &url, None)?;
    if status == 404 {
        return Ok((active, Vec::new()));
    }
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    let parsed: serde_json::Value =
        serde_json::from_str(&body).map_err(|e| format!("Ошибка разбора сообщений: {e}"))?;
    let mut out = Vec::new();
    if let Some(docs) = parsed.get("documents").and_then(|d| d.as_array()) {
        for doc in docs {
            let id = doc
                .get("name")
                .and_then(|n| n.as_str())
                .and_then(|n| n.rsplit('/').next())
                .unwrap_or_default()
                .to_string();
            let Some(fields) = doc.get("fields") else { continue };
            let text = fv_string(fields, "text").unwrap_or_default();
            if text.is_empty() {
                continue;
            }
            out.push(ChatMessage {
                id,
                sender_uid: fv_string(fields, "sender_uid").unwrap_or_default(),
                sender_name: fv_string(fields, "sender_name").unwrap_or_default(),
                text,
                created_at: fv_int(fields, "created_at").unwrap_or(0),
            });
        }
    }
    out.sort_by_key(|m| m.created_at);
    Ok((active, out))
}

pub fn send_chat_message(
    config: &FirebaseConfig,
    session: &AuthSession,
    friend_uid: &str,
    sender_name: &str,
    raw_text: &str,
) -> Result<(AuthSession, ChatMessage), String> {
    let text = raw_text.trim();
    if text.is_empty() {
        return Err("Введите текст сообщения.".to_string());
    }
    if text.chars().count() > 1000 {
        return Err("Сообщение не должно превышать 1000 символов.".to_string());
    }
    let chat_id = chat_id_for_users(&session.user_id, friend_uid);
    let now_ms = crate::models::now_unix_ms();
    let msg_url = firestore_chat_messages_url(config, &chat_id);
    let clean_name = sender_name.trim().chars().take(64).collect::<String>();
    let payload = json!({
        "fields": {
            "sender_uid": { "stringValue": session.user_id },
            "sender_name": { "stringValue": clean_name },
            "text": { "stringValue": text },
            "created_at": { "integerValue": now_ms.to_string() }
        }
    })
    .to_string();
    let (mut active, status, body) = authed_call(config, session, "POST", &msg_url, Some(&payload))?;
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    let created_id = serde_json::from_str::<serde_json::Value>(&body)
        .ok()
        .and_then(|v| v.get("name").and_then(|n| n.as_str()).map(|s| s.to_string()))
        .and_then(|n| n.rsplit('/').next().map(|s| s.to_string()))
        .unwrap_or_default();

    // Update parent chat metadata (non-fatal if skipped)
    let (p0, p1) = if active.user_id <= friend_uid.to_string() {
        (active.user_id.as_str(), friend_uid)
    } else {
        (friend_uid, active.user_id.as_str())
    };
    let preview: String = text.chars().take(120).collect();
    let chat_meta_url = firestore_chat_doc_url(config, &chat_id);
    let chat_meta_payload = json!({
        "fields": {
            "participants": {
                "arrayValue": {
                    "values": [
                        { "stringValue": p0 },
                        { "stringValue": p1 }
                    ]
                }
            },
            "last_message": { "stringValue": preview },
            "last_sender_uid": { "stringValue": active.user_id },
            "last_message_at": { "integerValue": now_ms.to_string() },
            "updated_at": { "integerValue": now_ms.to_string() }
        }
    })
    .to_string();
    if let Ok((s2, _, _)) = authed_call(config, &active, "PATCH", &chat_meta_url, Some(&chat_meta_payload)) {
        active = s2;
    }

    Ok((
        active,
        ChatMessage {
            id: created_id,
            sender_uid: session.user_id.clone(),
            sender_name: clean_name,
            text: text.to_string(),
            created_at: now_ms,
        },
    ))
}

/// Strictly scopes comments to a single season/release (never shared across franchise/seasons).
pub fn release_comment_key(release: &crate::models::AnimeRelease) -> Option<String> {
    if let Some(sh) = release.effective_shikimori_id().filter(|&v| v > 0) {
        return Some(format!("shiki_{sh}"));
    }
    if release.source == crate::models::AnimeSource::AniLiberty && release.id > 0 {
        return Some(format!("al_{}", release.id));
    }
    None
}

#[allow(dead_code)]
#[derive(Debug, Clone, Default)]
pub struct ReleaseComment {
    pub id: String,
    pub release_key: String,
    pub author_uid: String,
    pub author_name: String,
    pub author_avatar: String,
    pub author_premium: bool,
    pub text: String,
    pub created_at: u64,
}

pub fn fetch_release_comments(
    config: &FirebaseConfig,
    session: Option<&AuthSession>,
    release_key: &str,
) -> Result<(Option<AuthSession>, Vec<ReleaseComment>), String> {
    let clean_key = release_key.trim();
    if clean_key.is_empty() {
        return Ok((session.cloned(), Vec::new()));
    }
    let url = format!("{}?pageSize=100", firestore_release_comments_url(config, clean_key));
    let (next_sess, status, body) = if let Some(s) = session {
        let (a, st, b) = authed_call(config, s, "GET", &url, None)?;
        (Some(a), st, b)
    } else {
        let (st, b) = execute_with_retry(|ag| ag.get(&url).call())?;
        (None, st, b)
    };
    if status == 404 {
        return Ok((next_sess, Vec::new()));
    }
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    let parsed: serde_json::Value =
        serde_json::from_str(&body).map_err(|e| format!("Ошибка разбора комментариев: {e}"))?;
    let mut out = Vec::new();
    if let Some(docs) = parsed.get("documents").and_then(|d| d.as_array()) {
        for doc in docs {
            let id = doc
                .get("name")
                .and_then(|n| n.as_str())
                .and_then(|n| n.rsplit('/').next())
                .unwrap_or_default()
                .to_string();
            let Some(fields) = doc.get("fields") else { continue };
            let doc_key = fv_string(fields, "release_key").unwrap_or_default();
            if doc_key != clean_key {
                continue;
            }
            let text = fv_string(fields, "text").unwrap_or_default();
            if text.is_empty() {
                continue;
            }
            out.push(ReleaseComment {
                id,
                release_key: doc_key,
                author_uid: fv_string(fields, "author_uid").unwrap_or_default(),
                author_name: fv_string(fields, "author_name")
                    .filter(|s| !s.trim().is_empty())
                    .unwrap_or_else(|| "Аноним".to_string()),
                author_avatar: fv_string(fields, "author_avatar").unwrap_or_default(),
                author_premium: fv_bool(fields, "author_premium").unwrap_or(false),
                text,
                created_at: fv_int(fields, "created_at").unwrap_or(0),
            });
        }
    }
    out.sort_by(|a, b| b.created_at.cmp(&a.created_at));
    Ok((next_sess, out))
}

pub fn post_release_comment(
    config: &FirebaseConfig,
    session: &AuthSession,
    profile: &ProfileData,
    release_key: &str,
    raw_text: &str,
) -> Result<(AuthSession, ReleaseComment), String> {
    let clean_key = release_key.trim();
    if clean_key.is_empty() {
        return Err("Не определён идентификатор сезона.".to_string());
    }
    let text = raw_text.trim();
    if text.is_empty() {
        return Err("Введите текст комментария.".to_string());
    }
    if text.chars().count() > 1000 {
        return Err("Комментарий не должен превышать 1000 символов.".to_string());
    }
    let now_ms = crate::models::now_unix_ms();
    let author_name = {
        let n = profile.nickname.trim();
        if !n.is_empty() {
            n.chars().take(64).collect::<String>()
        } else if is_valid_friend_code(&profile.friend_code) {
            format!("ID {}", profile.friend_code.trim())
        } else {
            "Пользователь".to_string()
        }
    };
    let author_avatar = if profile.avatar.len() <= 64 {
        profile.avatar.clone()
    } else {
        String::new()
    };
    let author_premium = profile.is_premium_active();
    let url = firestore_release_comments_url(config, clean_key);
    let payload = json!({
        "fields": {
            "release_key": { "stringValue": clean_key },
            "author_uid": { "stringValue": session.user_id },
            "author_name": { "stringValue": author_name },
            "author_avatar": { "stringValue": author_avatar },
            "author_premium": { "booleanValue": author_premium },
            "text": { "stringValue": text },
            "created_at": { "integerValue": now_ms.to_string() }
        }
    })
    .to_string();
    let (active, status, body) = authed_call(config, session, "POST", &url, Some(&payload))?;
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    let created_id = serde_json::from_str::<serde_json::Value>(&body)
        .ok()
        .and_then(|v| v.get("name").and_then(|n| n.as_str()).map(|s| s.to_string()))
        .and_then(|n| n.rsplit('/').next().map(|s| s.to_string()))
        .unwrap_or_default();
    Ok((
        active,
        ReleaseComment {
            id: created_id,
            release_key: clean_key.to_string(),
            author_uid: session.user_id.clone(),
            author_name,
            author_avatar,
            author_premium,
            text: text.to_string(),
            created_at: now_ms,
        },
    ))
}

pub fn delete_release_comment(
    config: &FirebaseConfig,
    session: &AuthSession,
    release_key: &str,
    comment_id: &str,
) -> Result<AuthSession, String> {
    let url = format!(
        "{}/{}",
        firestore_release_comments_url(config, release_key.trim()),
        comment_id.trim()
    );
    let (active, status, body) = authed_call(config, session, "DELETE", &url, None)?;
    if status >= 400 && status != 404 {
        return Err(translate_firebase_error(&body));
    }
    Ok(active)
}

pub fn push_trusted_device(
    config: &FirebaseConfig,
    session: &AuthSession,
    device_id: &str,
    device_name: &str,
    trusted_until: u64,
) -> Result<AuthSession, String> {
    let clean_id = device_id.trim();
    if clean_id.is_empty() {
        return Ok(session.clone());
    }
    let now = now_unix();
    let doc_url = firestore_doc_url(config, &session.user_id);

    // Preserve existing trusted devices for other platforms (e.g. PC + Android)
    let mut devices_map = serde_json::Map::new();
    let mut active = session.clone();
    if let Ok((s1, st, body)) = authed_call(config, session, "GET", &doc_url, None) {
        active = s1;
        if st == 200 {
            if let Ok(doc) = serde_json::from_str::<serde_json::Value>(&body) {
                if let Some(existing) = doc
                    .get("fields")
                    .and_then(|f| f.get("trusted_devices"))
                    .and_then(|v| v.get("mapValue"))
                    .and_then(|m| m.get("fields"))
                    .and_then(|f| f.as_object())
                {
                    for (k, v) in existing {
                        devices_map.insert(k.clone(), v.clone());
                    }
                }
            }
        }
    }

    devices_map.insert(
        clean_id.to_string(),
        json!({
            "mapValue": {
                "fields": {
                    "trusted_device_id": { "stringValue": clean_id },
                    "device_name": { "stringValue": device_name.trim() },
                    "trusted_until": { "integerValue": trusted_until.to_string() },
                    "updated_at": { "integerValue": now.to_string() }
                }
            }
        }),
    );

    let patch_url = format!("{doc_url}?updateMask.fieldPaths=trusted_devices");
    let payload = json!({
        "fields": {
            "trusted_devices": {
                "mapValue": {
                    "fields": serde_json::Value::Object(devices_map)
                }
            }
        }
    })
    .to_string();
    let (active2, status, body) = authed_call(config, &active, "PATCH", &patch_url, Some(&payload))?;
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    Ok(active2)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_config() -> FirebaseConfig {
        FirebaseConfig {
            api_key: "test-key".to_string(),
            project_id: "test-project".to_string(),
        }
    }

    #[test]
    fn parse_profile_fields_normalizes_string_and_integer_friend_code() {
        let f_str = json!({
            "friend_code": { "stringValue": "57345382" }
        });
        assert_eq!(parse_profile_fields(&f_str).friend_code, "57345382");

        let f_padded = json!({
            "friend_code": { "stringValue": " 1234-5678 " }
        });
        assert_eq!(parse_profile_fields(&f_padded).friend_code, "12345678");

        let f_int = json!({
            "friend_code": { "integerValue": "87654321" }
        });
        assert_eq!(parse_profile_fields(&f_int).friend_code, "87654321");
    }

    #[test]
    fn commit_payload_uses_preconditions_for_new_and_existing_user_doc() {
        let cfg = test_config();
        let prof = ProfileData {
            nickname: " Lain ".to_string(),
            avatar: "abc".to_string(),
            ..Default::default()
        };

        let raw_new =
            build_ensure_friend_code_commit_payload(&cfg, "uid1", "12345678", &prof, None);
        let parsed_new: serde_json::Value = serde_json::from_str(&raw_new).unwrap();
        let writes_new = parsed_new["writes"].as_array().unwrap();
        assert_eq!(writes_new.len(), 2);
        assert_eq!(
            writes_new[0]["update"]["name"],
            "projects/test-project/databases/(default)/documents/users/uid1"
        );
        assert_eq!(writes_new[0]["currentDocument"]["exists"], false);
        assert!(writes_new[0].get("updateMask").is_none());
        assert_eq!(writes_new[0]["update"]["fields"]["friend_code"]["stringValue"], "12345678");

        assert_eq!(
            writes_new[1]["update"]["name"],
            "projects/test-project/databases/(default)/documents/friend_codes/12345678"
        );
        assert_eq!(writes_new[1]["currentDocument"]["exists"], false);
        let fc_fields = writes_new[1]["update"]["fields"].as_object().unwrap();
        assert_eq!(fc_fields.len(), 8);
        for key in [
            "uid",
            "friend_code",
            "nickname",
            "avatar",
            "avatar_url",
            "is_premium",
            "avatar_frame",
            "updated_at",
        ] {
            assert!(fc_fields.contains_key(key), "missing field {key}");
        }

        let ts = "2026-12-22T16:00:00.123456Z";
        let raw_upd =
            build_ensure_friend_code_commit_payload(&cfg, "uid1", "12345678", &prof, Some(ts));
        let parsed_upd: serde_json::Value = serde_json::from_str(&raw_upd).unwrap();
        let writes_upd = parsed_upd["writes"].as_array().unwrap();
        assert_eq!(writes_upd.len(), 2);
        assert_eq!(writes_upd[0]["currentDocument"]["updateTime"], ts);
        assert_eq!(writes_upd[0]["updateMask"]["fieldPaths"], json!(["friend_code"]));
        assert_eq!(writes_upd[1]["currentDocument"]["exists"], false);
    }

    #[test]
    fn precondition_error_detection_matches_race_statuses() {
        assert!(is_firestore_precondition_error(409, ""));
        assert!(is_firestore_precondition_error(412, ""));
        assert!(is_firestore_precondition_error(
            400,
            r#"{"error":{"status":"FAILED_PRECONDITION","message":"update time mismatch"}}"#
        ));
        assert!(is_firestore_precondition_error(
            400,
            r#"{"error":{"status":"ALREADY_EXISTS"}}"#
        ));
        assert!(is_firestore_precondition_error(
            400,
            r#"{"error":{"status":"ABORTED"}}"#
        ));
        assert!(!is_firestore_precondition_error(403, "PERMISSION_DENIED"));
        assert!(!is_firestore_precondition_error(500, "INTERNAL"));
        assert!(!is_firestore_precondition_error(400, "INVALID_ARGUMENT"));
    }

    #[test]
    fn daily_anime_firestore_roundtrip_and_missing_compat() {
        let rel = AnimeRelease {
            id: 52991,
            source: AnimeSource::Shikimori,
            name: AnimeName {
                main: "Провожающая в последний путь Фрирен".to_string(),
                english: Some("Frieren: Beyond Journey's End".to_string()),
                alternative: None,
            },
            release_type: Some(ReleaseType {
                value: Some("TV".to_string()),
                description: Some("TV".to_string()),
            }),
            year: Some(2023),
            episodes_total: Some(28),
            age_rating: Some(AgeRating {
                label: Some("12+".to_string()),
            }),
            description: Some("Описание аниме дня".to_string()),
            poster: Some(Poster {
                src: Some("https://shikimori.io/poster.jpg".to_string()),
                preview: Some("https://shikimori.io/preview.jpg".to_string()),
                thumbnail: Some("https://shikimori.io/thumb.jpg".to_string()),
            }),
            shikimori_id: Some(52991),
            genres: vec!["Приключения".to_string(), "Фэнтези".to_string()],
            score: Some(9.3),
            release_status: Some("released".to_string()),
            season: Some("autumn".to_string()),
            trailer_url: None,
            trailer_watch_url: None,
        };
        let state = storage::DailyAnimeState {
            date: "2026-12-25".to_string(),
            anime: Some(rel),
            rerolls_used: 2,
            updated_at: 1_766_600_555,
        };
        let fs_val = daily_anime_to_firestore_value(&state);
        let parsed = parse_firestore_daily_anime(&fs_val).expect("parsed daily_anime");
        assert_eq!(parsed.date, "2026-12-25");
        assert_eq!(parsed.rerolls_used, 2);
        assert_eq!(parsed.updated_at, 1_766_600_555);
        let pr = parsed.anime.expect("parsed release");
        assert_eq!(pr.id, 52991);
        assert_eq!(pr.source, AnimeSource::Shikimori);
        assert_eq!(pr.name.main, "Провожающая в последний путь Фрирен");
        assert_eq!(pr.name.english.as_deref(), Some("Frieren: Beyond Journey's End"));
        assert_eq!(pr.year, Some(2023));
        assert_eq!(pr.episodes_total, Some(28));
        assert_eq!(pr.genres, vec!["Приключения", "Фэнтези"]);
        assert_eq!(pr.effective_shikimori_id(), Some(52991));

        // Missing or null daily_anime field parses cleanly as None.
        let doc_without_daily: FirestoreDoc = serde_json::from_str(
            r#"{"fields":{"updated_at":{"integerValue":"123"}}}"#,
        )
        .unwrap();
        assert!(doc_without_daily.fields.unwrap().daily_anime.is_none());
        assert!(parse_firestore_daily_anime(&json!({ "nullValue": null })).is_none());
    }

    #[test]
    fn downloads_access_owner_and_tester_allowlist() {
        let mut cfg = storage::DownloadsTestersConfig {
            testers: vec![storage::DownloadsTesterEntry {
                uid: "uid-tester-1".to_string(),
                code: "12345678".to_string(),
                nickname: "Tester".to_string(),
            }],
            uids: vec![],
            codes: vec![],
            updated_at: 100,
        };
        cfg.normalize();

        // Owner always allowed (case-insensitive, trimmed).
        assert!(can_access_downloads_with_testers(
            Some("  AleksandrLapoha53@gmail.com "),
            Some("uid-owner"),
            None,
            &storage::DownloadsTestersConfig::default()
        ));
        // Signed-out denied.
        assert!(!can_access_downloads_with_testers(None, None, None, &cfg));
        // Random user denied.
        assert!(!can_access_downloads_with_testers(
            Some("other@example.com"),
            Some("uid-other"),
            Some("99999999"),
            &cfg
        ));
        // Tester matched by UID.
        assert!(can_access_downloads_with_testers(
            Some("tester@example.com"),
            Some("uid-tester-1"),
            None,
            &cfg
        ));
        // Tester matched by friend code.
        assert!(can_access_downloads_with_testers(
            Some("tester@example.com"),
            Some("uid-unknown"),
            Some(" 12345678 "),
            &cfg
        ));
    }
}
