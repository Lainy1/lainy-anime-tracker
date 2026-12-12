use std::fs;
use std::io::Read;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use serde_json::json;

use crate::firebase_config::FirebaseConfig;
use crate::models::WatchedEntry;
use crate::storage;

const USER_AGENT: &str = "LainyAnimeTracker/1.3.0";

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
