use std::fs;
use std::io::Read;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use serde_json::json;

use crate::firebase_config::FirebaseConfig;
use crate::models::WatchedEntry;
use crate::storage;

const USER_AGENT: &str = "LainyAnimeTracker/1.7.13";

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

fn agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(7))
        .timeout_read(Duration::from_secs(12))
        .user_agent(USER_AGENT)
        .build()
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

    let code = msg.split(':').next().unwrap_or(&msg).trim();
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
        _ => format!("Ошибка Firebase: {msg}"),
    }
}

fn read_ureq_response(res: Result<ureq::Response, ureq::Error>) -> Result<(u16, String), String> {
    match res {
        Ok(resp) => {
            let status = resp.status();
            let mut body = String::new();
            resp.into_reader()
                .take(2 * 1024 * 1024)
                .read_to_string(&mut body)
                .map_err(|e| format!("Ошибка чтения ответа: {e}"))?;
            Ok((status, body))
        }
        Err(ureq::Error::Status(status, resp)) => {
            let mut body = String::new();
            let _ = resp
                .into_reader()
                .take(1024 * 1024)
                .read_to_string(&mut body);
            Ok((status, body))
        }
        Err(ureq::Error::Transport(t)) => Err(format!("Нет связи с сервером: {t}")),
    }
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
    let (status, body) = read_ureq_response(
        agent()
            .post(&url)
            .set("Content-Type", "application/json")
            .send_string(&payload.to_string()),
    )?;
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
    let (status, body) = read_ureq_response(
        agent()
            .post(&url)
            .set("Content-Type", "application/json")
            .send_string(&payload.to_string()),
    )?;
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
    let url = format!(
        "https://identitytoolkit.googleapis.com/v1/accounts:sendOobCode?key={}",
        config.api_key
    );
    let payload = json!({
        "requestType": "PASSWORD_RESET",
        "email": email.trim()
    });
    let (status, body) = read_ureq_response(
        agent()
            .post(&url)
            .set("Content-Type", "application/json")
            .send_string(&payload.to_string()),
    )?;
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
    let (status, body) = read_ureq_response(
        agent()
            .post(&url)
            .send_form(&[("grant_type", "refresh_token"), ("refresh_token", &session.refresh_token)]),
    )?;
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
}

#[derive(Deserialize)]
struct FirestoreDoc {
    fields: Option<FirestoreFields>,
}

#[derive(Deserialize)]
struct FirestoreFields {
    watched_json: Option<FirestoreStringVal>,
    updated_at: Option<FirestoreIntVal>,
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

    let (mut status, mut body) = read_ureq_response(
        agent()
            .get(&url)
            .set("Authorization", &format!("Bearer {}", active.id_token))
            .call(),
    )?;

    if status == 401 {
        active = refresh_session(config, &active)?;
        let retry = read_ureq_response(
            agent()
                .get(&url)
                .set("Authorization", &format!("Bearer {}", active.id_token))
                .call(),
        )?;
        status = retry.0;
        body = retry.1;
    }

    if status == 404 {
        return Ok((
            active,
            CloudSnapshot {
                entries: None,
                updated_at: 0,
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
            },
        ));
    };

    let updated_at = fields
        .updated_at
        .and_then(|v| v.integer_value)
        .and_then(|s| s.parse::<u64>().ok())
        .unwrap_or(0);

    let Some(raw_json) = fields.watched_json.and_then(|v| v.string_value) else {
        return Ok((
            active,
            CloudSnapshot {
                entries: None,
                updated_at,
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
        },
    ))
}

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
    let (mut status, mut body) = read_ureq_response(
        agent()
            .patch(&url)
            .set("Authorization", &format!("Bearer {}", active.id_token))
            .set("Content-Type", "application/json")
            .send_string(&body_str),
    )?;

    if status == 401 {
        active = refresh_session(config, &active)?;
        let retry = read_ureq_response(
            agent()
                .patch(&url)
                .set("Authorization", &format!("Bearer {}", active.id_token))
                .set("Content-Type", "application/json")
                .send_string(&body_str),
        )?;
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
}

impl ProfileData {
    /// Effective active tier: "premium" / "special" or "free" when absent/expired.
    pub fn effective_tier(&self) -> &'static str {
        let t = self.tier.trim().to_lowercase();
        let active = self.permanent || self.expires_at > now_unix();
        match t.as_str() {
            "premium" if active => "premium",
            "special" if active => "special",
            _ => "free",
        }
    }

    pub fn is_premium_active(&self) -> bool {
        self.effective_tier() != "free"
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
        let left = self.expires_at.saturating_sub(now_unix());
        Some(left.div_ceil(86400))
    }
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
        let req = agent()
            .request(method, url)
            .set("Authorization", &format!("Bearer {token}"))
            .set("Content-Type", "application/json");
        match body {
            Some(b) => read_ureq_response(req.send_string(b)),
            None => read_ureq_response(req.call()),
        }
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

fn fv_int(fields: &serde_json::Value, key: &str) -> Option<u64> {
    let v = fields.get(key)?.get("integerValue")?;
    v.as_str()
        .and_then(|s| s.parse::<u64>().ok())
        .or_else(|| v.as_u64())
}

fn fv_bool(fields: &serde_json::Value, key: &str) -> Option<bool> {
    fields.get(key)?.get("booleanValue")?.as_bool()
}

fn parse_profile_fields(fields: &serde_json::Value) -> ProfileData {
    ProfileData {
        nickname: fv_string(fields, "nickname").unwrap_or_default(),
        avatar: fv_string(fields, "avatar").unwrap_or_default(),
        tier: fv_string(fields, "subscription_tier").unwrap_or_default(),
        expires_at: fv_int(fields, "subscription_expires_at").unwrap_or(0),
        permanent: fv_bool(fields, "subscription_permanent").unwrap_or(false),
    }
}

pub fn fetch_profile(
    config: &FirebaseConfig,
    session: &AuthSession,
) -> Result<(AuthSession, ProfileData), String> {
    let url = firestore_doc_url(config, &session.user_id);
    let (active, status, body) = authed_call(config, session, "GET", &url, None)?;
    if status == 404 {
        return Ok((active, ProfileData::default()));
    }
    if status >= 400 {
        return Err(translate_firebase_error(&body));
    }
    let doc: serde_json::Value =
        serde_json::from_str(&body).map_err(|e| format!("Ошибка разбора профиля: {e}"))?;
    let profile = doc
        .get("fields")
        .map(parse_profile_fields)
        .unwrap_or_default();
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

/// Admin: find a user's uid by email field (structured runQuery on `users`).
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
    let (status, body) = read_ureq_response(
        agent()
            .post(&url)
            .set("Content-Type", "application/json")
            .send_string(&payload),
    )?;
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
