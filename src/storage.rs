use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};

use crate::models::{
    normalize_status, WatchedEntry, STATUS_DROPPED, STATUS_PLANNED, STATUS_WATCHED,
    STATUS_WATCHING,
};

const WATCHED_CACHE_JSON: &str = "watched_cache.json";
const PLAYBACK_TIMECODES_JSON: &str = "playback_timecodes.json";
const SYNC_META_JSON: &str = "sync_meta.json";
const DEVICE_CONFIG_JSON: &str = "device_config.json";
const APP_CONFIG_JSON: &str = "config.json";
const SHIKIMORI_OAUTH_JSON: &str = "shikimori_oauth.json";
const LEGACY_TXT: &str = "watched_anime.txt";
const LEGACY_META_JSON: &str = "watched_anime_meta.json";
pub const TRUSTED_DEVICE_TTL_SECS: u64 = 30 * 86_400;

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct ShikimoriOAuthTokens {
    #[serde(default)]
    pub client_id: String,
    #[serde(default)]
    pub client_secret: String,
    #[serde(default)]
    pub redirect_uri: String,
    #[serde(default)]
    pub shikimori_access_token: String,
    #[serde(default)]
    pub shikimori_refresh_token: String,
    #[serde(default)]
    pub expires_at_unix: u64,
    #[serde(default)]
    pub user_id: u64,
    #[serde(default)]
    pub nickname: String,
}

impl ShikimoriOAuthTokens {
    pub fn is_connected(&self) -> bool {
        !self.shikimori_access_token.trim().is_empty()
            && !self.shikimori_refresh_token.trim().is_empty()
            && self.user_id > 0
    }

    pub fn effective_redirect_uri(&self) -> &str {
        let s = self.redirect_uri.trim();
        if s.is_empty() {
            "urn:ietf:wg:oauth:2.0:oob"
        } else {
            s
        }
    }
}

fn shikimori_oauth_path() -> PathBuf {
    data_dir().join(SHIKIMORI_OAUTH_JSON)
}

pub fn load_shikimori_oauth() -> ShikimoriOAuthTokens {
    fs::read_to_string(shikimori_oauth_path())
        .ok()
        .and_then(|raw| serde_json::from_str::<ShikimoriOAuthTokens>(&raw).ok())
        .unwrap_or_default()
}

pub fn save_shikimori_oauth(tokens: &ShikimoriOAuthTokens) -> Result<(), String> {
    let json = serde_json::to_string_pretty(tokens)
        .map_err(|e| format!("Ошибка сериализации Shikimori OAuth: {e}"))?;
    fs::write(shikimori_oauth_path(), json.as_bytes())
        .map_err(|e| format!("Не удалось сохранить токены Shikimori: {e}"))
}

pub fn clear_shikimori_oauth() {
    let mut cfg = load_shikimori_oauth();
    cfg.shikimori_access_token.clear();
    cfg.shikimori_refresh_token.clear();
    cfg.expires_at_unix = 0;
    cfg.user_id = 0;
    cfg.nickname.clear();
    let _ = save_shikimori_oauth(&cfg);
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct DeviceConfig {
    #[serde(default)]
    device_id: String,
}

fn device_config_path() -> PathBuf {
    data_dir().join(DEVICE_CONFIG_JSON)
}

fn generate_uuid_v4() -> String {
    use std::collections::hash_map::RandomState;
    use std::hash::{BuildHasher, Hasher};

    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let pid = std::process::id() as u64;

    let mut h1 = RandomState::new().build_hasher();
    h1.write_u128(nanos);
    h1.write_u64(pid);
    let hi = h1.finish();

    let mut h2 = RandomState::new().build_hasher();
    h2.write_u64(hi.rotate_left(17));
    h2.write_u128(nanos.wrapping_mul(6364136223846793005));
    let lo = h2.finish();

    let mut bytes = [0u8; 16];
    bytes[..8].copy_from_slice(&hi.to_be_bytes());
    bytes[8..].copy_from_slice(&lo.to_be_bytes());

    // Set UUID v4 version and RFC 4122 variant bits
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;

    format!(
        "{:02x}{:02x}{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}{:02x}{:02x}{:02x}{:02x}",
        bytes[0], bytes[1], bytes[2], bytes[3],
        bytes[4], bytes[5],
        bytes[6], bytes[7],
        bytes[8], bytes[9],
        bytes[10], bytes[11], bytes[12], bytes[13], bytes[14], bytes[15]
    )
}

pub fn load_or_create_device_id() -> String {
    if let Ok(raw) = fs::read_to_string(device_config_path()) {
        if let Ok(cfg) = serde_json::from_str::<DeviceConfig>(&raw) {
            let clean = cfg.device_id.trim();
            if clean.len() >= 8 {
                return clean.to_string();
            }
        }
    }
    let id = generate_uuid_v4();
    let cfg = DeviceConfig {
        device_id: id.clone(),
    };
    if let Ok(json) = serde_json::to_string_pretty(&cfg) {
        let _ = fs::write(device_config_path(), json.as_bytes());
    }
    id
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct AppConfig {
    #[serde(default)]
    pub trusted_device_id: String,
    #[serde(default)]
    pub trusted_until: u64,
    #[serde(default)]
    pub trusted_uid: String,
    #[serde(default)]
    pub trusted_email: String,
}

pub fn app_config_path() -> PathBuf {
    data_dir().join(APP_CONFIG_JSON)
}

pub fn load_app_config() -> AppConfig {
    fs::read_to_string(app_config_path())
        .ok()
        .and_then(|raw| serde_json::from_str::<AppConfig>(&raw).ok())
        .unwrap_or_default()
}

pub fn save_app_config(cfg: &AppConfig) {
    if let Ok(json) = serde_json::to_string_pretty(cfg) {
        let _ = fs::write(app_config_path(), json.as_bytes());
    }
}

pub fn is_device_locally_trusted(device_id: &str, uid: &str, email: &str, now_unix: u64) -> bool {
    let cfg = load_app_config();
    let saved_id = cfg.trusted_device_id.trim();
    if saved_id.is_empty() || saved_id != device_id.trim() {
        return false;
    }
    if cfg.trusted_until <= now_unix {
        return false;
    }
    let uid_ok = cfg.trusted_uid.trim().is_empty()
        || uid.trim().is_empty()
        || cfg.trusted_uid.trim() == uid.trim();
    let email_ok = cfg.trusted_email.trim().is_empty()
        || email.trim().is_empty()
        || cfg
            .trusted_email
            .trim()
            .eq_ignore_ascii_case(email.trim());
    uid_ok && email_ok
}

pub fn save_trusted_device(device_id: &str, uid: &str, email: &str, now_unix: u64) -> u64 {
    let trusted_until = now_unix.saturating_add(TRUSTED_DEVICE_TTL_SECS);
    let cfg = AppConfig {
        trusted_device_id: device_id.trim().to_string(),
        trusted_until,
        trusted_uid: uid.trim().to_string(),
        trusted_email: email.trim().to_lowercase(),
    };
    save_app_config(&cfg);
    trusted_until
}

pub fn device_name() -> String {
    let host = std::env::var("COMPUTERNAME")
        .or_else(|_| std::env::var("HOSTNAME"))
        .unwrap_or_default();
    let host = host.trim();
    if host.is_empty() {
        "Windows PC".to_string()
    } else {
        format!("Windows PC ({host})")
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct SyncMeta {
    #[serde(default)]
    pub local_updated_at: u64,
    #[serde(default)]
    pub last_synced_at: u64,
}

fn sync_meta_path() -> PathBuf {
    data_dir().join(SYNC_META_JSON)
}

pub fn load_sync_meta() -> SyncMeta {
    fs::read_to_string(sync_meta_path())
        .ok()
        .and_then(|raw| serde_json::from_str::<SyncMeta>(&raw).ok())
        .unwrap_or_default()
}

pub fn save_sync_meta(meta: &SyncMeta) {
    if let Ok(json) = serde_json::to_string_pretty(meta) {
        let _ = fs::write(sync_meta_path(), json.as_bytes());
    }
}

pub fn clear_sync_meta() {
    let _ = fs::remove_file(sync_meta_path());
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct LocalPlaybackTimecode {
    #[serde(default)]
    pub episode: u32,
    #[serde(default)]
    pub sec: u32,
    #[serde(default)]
    pub duration_sec: u32,
    #[serde(default)]
    pub updated_at: u64,
}

fn playback_timecodes_path() -> PathBuf {
    data_dir().join(PLAYBACK_TIMECODES_JSON)
}

pub fn playback_timecode_key(
    id: u64,
    source: crate::models::AnimeSource,
    shikimori_id: Option<u64>,
    title: &str,
) -> String {
    let sh = shikimori_id.filter(|&v| v > 0).or_else(|| {
        if source == crate::models::AnimeSource::Shikimori && id > 0 {
            Some(id)
        } else {
            None
        }
    });
    if let Some(sh_id) = sh {
        format!("sh:{sh_id}")
    } else if id > 0 {
        let src = match source {
            crate::models::AnimeSource::Shikimori => "Shikimori",
            crate::models::AnimeSource::AniLiberty => "AniLiberty",
        };
        format!("{src}:{id}")
    } else {
        format!("t:{}", normalize_title_key(title))
    }
}

fn load_local_playback_timecodes_map() -> HashMap<String, LocalPlaybackTimecode> {
    fs::read_to_string(playback_timecodes_path())
        .ok()
        .and_then(|raw| serde_json::from_str::<HashMap<String, LocalPlaybackTimecode>>(&raw).ok())
        .unwrap_or_default()
}

pub fn save_local_playback_timecode(
    key: &str,
    episode: u32,
    sec: u32,
    duration_sec: u32,
    updated_at: u64,
) {
    if key.trim().is_empty() || episode == 0 {
        return;
    }
    let mut map = load_local_playback_timecodes_map();
    map.insert(
        key.to_string(),
        LocalPlaybackTimecode {
            episode,
            sec,
            duration_sec,
            updated_at,
        },
    );
    if let Ok(json) = serde_json::to_string(&map) {
        let _ = fs::write(playback_timecodes_path(), json.as_bytes());
    }
}

pub fn load_local_playback_timecode(key: &str) -> Option<LocalPlaybackTimecode> {
    if key.trim().is_empty() {
        return None;
    }
    load_local_playback_timecodes_map().remove(key)
}

pub fn apply_local_playback_timecodes(entries: &mut [WatchedEntry]) {
    if entries.is_empty() {
        return;
    }
    let map = load_local_playback_timecodes_map();
    if map.is_empty() {
        return;
    }
    for e in entries.iter_mut() {
        let primary_key = playback_timecode_key(e.id, e.source, e.shikimori_id, &e.title);
        let title_key = format!("t:{}", normalize_title_key(&e.title));
        let local = map.get(&primary_key).or_else(|| map.get(&title_key));
        let Some(local) = local else {
            continue;
        };
        if local.episode == 0 {
            continue;
        }
        if local.updated_at > e.last_watched_at
            || (local.updated_at == e.last_watched_at
                && local.episode == e.current_episode
                && local.sec > e.effective_position_sec())
        {
            e.current_episode = local.episode;
            e.timestamp_sec = local.sec;
            e.last_position_sec = local.sec;
            if local.duration_sec > 0 {
                e.duration_sec = local.duration_sec;
            }
            e.last_watched_at = e.last_watched_at.max(local.updated_at);
        }
    }
}

pub fn clear_local_playback_timecodes() {
    let _ = fs::remove_file(playback_timecodes_path());
}

/// Returns `%APPDATA%\Lainy Anime Tracker` (creating it if needed) so no technical files clutter the Desktop.
/// On first run, if the new directory does not exist yet and `%APPDATA%\aniliberty` exists,
/// migrates `auth_session.json` and local cache files into the new directory.
pub fn data_dir() -> PathBuf {
    let base = std::env::var_os("APPDATA")
        .map(PathBuf::from)
        .unwrap_or_else(exe_dir);
    let dir = base.join("Lainy Anime Tracker");
    if !dir.exists() {
        let old_dir = base.join("aniliberty");
        let _ = fs::create_dir_all(&dir);
        if old_dir.is_dir() {
            for file_name in [
                "auth_session.json",
                WATCHED_CACHE_JSON,
                LEGACY_TXT,
                LEGACY_META_JSON,
                "firebase.json",
            ] {
                let src = old_dir.join(file_name);
                let dst = dir.join(file_name);
                if src.is_file() && !dst.exists() {
                    let _ = fs::copy(&src, &dst);
                }
            }
        }
    } else {
        let _ = fs::create_dir_all(&dir);
    }
    dir
}

fn exe_dir() -> PathBuf {
    std::env::current_exe()
        .ok()
        .and_then(|p| p.parent().map(PathBuf::from))
        .unwrap_or_else(|| PathBuf::from("."))
}

fn cache_path() -> PathBuf {
    data_dir().join(WATCHED_CACHE_JSON)
}

pub fn auth_session_path() -> PathBuf {
    data_dir().join("auth_session.json")
}

pub fn covers_cache_dir() -> PathBuf {
    let dir = data_dir().join("covers_cache");
    let _ = fs::create_dir_all(&dir);
    dir
}

fn fnv1a64(s: &str) -> u64 {
    let mut hash: u64 = 0xcbf29ce484222325;
    for b in s.as_bytes() {
        hash ^= *b as u64;
        hash = hash.wrapping_mul(0x100000001b3);
    }
    hash
}

pub fn cover_cache_path(url: &str, shikimori_id: Option<u64>, is_thumb: bool) -> PathBuf {
    let dir = covers_cache_dir();
    if let Some(id) = shikimori_id.filter(|&v| v > 0) {
        if is_thumb {
            dir.join(format!("{id}_thumb.jpg"))
        } else {
            dir.join(format!("{id}.jpg"))
        }
    } else {
        let suffix = if is_thumb { "_thumb" } else { "" };
        dir.join(format!("{:016x}{suffix}.jpg", fnv1a64(url)))
    }
}

pub fn remove_cached_cover(url: &str, shikimori_id: Option<u64>) {
    let _ = fs::remove_file(cover_cache_path(url, None, false));
    let _ = fs::remove_file(cover_cache_path(url, None, true));
    if let Some(id) = shikimori_id.filter(|&v| v > 0) {
        let _ = fs::remove_file(cover_cache_path(url, Some(id), false));
        let _ = fs::remove_file(cover_cache_path(url, Some(id), true));
    }
}

pub fn is_invalid_or_404_image_bytes(bytes: &[u8]) -> bool {
    if bytes.len() < 1024 || bytes.len() > 8 * 1024 * 1024 {
        return true;
    }

    let head_len = bytes.len().min(512);
    let head = String::from_utf8_lossy(&bytes[..head_len]);
    let trimmed = head.trim_start();
    if trimmed.starts_with('<') || trimmed.starts_with('{') {
        return true;
    }
    let lower_head = head.to_lowercase();
    if lower_head.contains("<!doctype")
        || lower_head.contains("<html")
        || lower_head.contains("404 not found")
        || lower_head.contains("<svg")
    {
        return true;
    }

    let Ok(dyn_img) = image::load_from_memory(bytes) else {
        return true;
    };
    let rgba = dyn_img.to_rgba8();
    let w = rgba.width();
    let h = rgba.height();
    if w < 24 || h < 24 {
        return true;
    }

    // Heuristic to catch small Shikimori gray/flat "404 / missing_original" stubs without
    // rejecting detailed monochrome manga posters.
    if bytes.len() < 25_000 {
        let step_x = (w / 24).max(1);
        let step_y = (h / 24).max(1);
        let mut total = 0u32;
        let mut gray = 0u32;
        let mut bins: HashMap<(u8, u8, u8), u32> = HashMap::new();
        let mut samples: Vec<(u8, u8, u8)> = Vec::new();

        let mut y = 0;
        while y < h {
            let mut x = 0;
            while x < w {
                let p = rgba.get_pixel(x, y).0;
                total += 1;
                let max_c = p[0].max(p[1]).max(p[2]);
                let min_c = p[0].min(p[1]).min(p[2]);
                if max_c - min_c <= 10 {
                    gray += 1;
                }
                let key = (p[0] / 16, p[1] / 16, p[2] / 16);
                *bins.entry(key).or_insert(0) += 1;
                samples.push((p[0], p[1], p[2]));
                x += step_x;
            }
            y += step_y;
        }

        if total > 0 {
            let best_bin = bins
                .into_iter()
                .max_by_key(|(_, c)| *c)
                .map(|(k, _)| k)
                .unwrap_or((0, 0, 0));
            let target = (
                best_bin.0.saturating_mul(16).saturating_add(8),
                best_bin.1.saturating_mul(16).saturating_add(8),
                best_bin.2.saturating_mul(16).saturating_add(8),
            );
            let near_dominant = samples
                .iter()
                .filter(|&&(r, g, b)| {
                    r.abs_diff(target.0) <= 16
                        && g.abs_diff(target.1) <= 16
                        && b.abs_diff(target.2) <= 16
                })
                .count() as u32;

            let corner = rgba.get_pixel(0, 0).0;
            let mut border_total = 0u32;
            let mut border_same = 0u32;
            let mut bx = 0;
            while bx < w {
                for by in [0, h - 1] {
                    let bp = rgba.get_pixel(bx, by).0;
                    border_total += 1;
                    if bp[0].abs_diff(corner[0]) <= 12
                        && bp[1].abs_diff(corner[1]) <= 12
                        && bp[2].abs_diff(corner[2]) <= 12
                    {
                        border_same += 1;
                    }
                }
                bx += (w / 16).max(1);
            }
            let mut by = 0;
            while by < h {
                for bx2 in [0, w - 1] {
                    let bp = rgba.get_pixel(bx2, by).0;
                    border_total += 1;
                    if bp[0].abs_diff(corner[0]) <= 12
                        && bp[1].abs_diff(corner[1]) <= 12
                        && bp[2].abs_diff(corner[2]) <= 12
                    {
                        border_same += 1;
                    }
                }
                by += (h / 16).max(1);
            }

            let gray_ratio = gray as f32 / total as f32;
            let dom_ratio = near_dominant as f32 / total as f32;
            let border_ratio = if border_total > 0 {
                border_same as f32 / border_total as f32
            } else {
                0.0
            };

            if gray_ratio >= 0.96 && dom_ratio >= 0.78 && border_ratio >= 0.92 {
                return true;
            }
        }
    }

    false
}

pub fn cleanup_invalid_covers_cache() -> usize {
    let dir = covers_cache_dir();
    let Ok(entries) = fs::read_dir(&dir) else {
        return 0;
    };
    let mut removed = 0usize;
    for entry in entries.flatten() {
        let path = entry.path();
        if !path.is_file() {
            continue;
        }
        let invalid = match fs::read(&path) {
            Ok(bytes) => is_invalid_or_404_image_bytes(&bytes),
            Err(_) => true,
        };
        if invalid && fs::remove_file(&path).is_ok() {
            removed += 1;
        }
    }
    removed
}

/// Parses a line like "1. Маг-обманщик из другого мира" -> "Маг-обманщик из другого мира".
fn parse_numbered_line(line: &str) -> Option<String> {
    let trimmed = line.trim();
    if trimmed.is_empty() {
        return None;
    }
    if let Some(dot_idx) = trimmed.find('.') {
        let prefix = trimmed[..dot_idx].trim();
        if !prefix.is_empty() && prefix.chars().all(|c| c.is_ascii_digit()) {
            let title = trimmed[dot_idx + 1..].trim();
            if !title.is_empty() {
                return Some(title.to_string());
            }
            return None;
        }
    }
    Some(trimmed.to_string())
}

pub fn load_watched() -> Vec<WatchedEntry> {
    if let Ok(raw) = fs::read_to_string(cache_path()) {
        if let Ok(entries) = serde_json::from_str::<Vec<WatchedEntry>>(&raw) {
            let mut list = sanitize_and_dedup_watched(entries);
            apply_local_playback_timecodes(&mut list);
            return list;
        }
    }

    // One-time migration from legacy watched_anime.txt next to exe (if present)
    let legacy_dir = exe_dir();
    let legacy_txt = legacy_dir.join(LEGACY_TXT);
    let legacy_meta = legacy_dir.join(LEGACY_META_JSON);

    let meta_map: HashMap<String, WatchedEntry> = fs::read_to_string(legacy_meta)
        .ok()
        .and_then(|raw| serde_json::from_str::<Vec<WatchedEntry>>(&raw).ok())
        .unwrap_or_default()
        .into_iter()
        .map(|entry| (entry.title.to_lowercase(), entry))
        .collect();

    let Ok(txt_content) = fs::read_to_string(legacy_txt) else {
        return Vec::new();
    };

    let mut seen = HashSet::new();
    let mut result = Vec::new();

    for line in txt_content.lines() {
        let Some(title) = parse_numbered_line(line) else {
            continue;
        };
        let key = title.to_lowercase();
        if !seen.insert(key.clone()) {
            continue;
        }
        if let Some(meta) = meta_map.get(&key) {
            result.push(meta.clone());
        } else {
            result.push(WatchedEntry {
                title,
                ..Default::default()
            });
        }
    }

    let result = sanitize_and_dedup_watched(result);
    if !result.is_empty() {
        let _ = save_watched(&result);
    }

    result
}

pub fn save_watched(entries: &[WatchedEntry]) -> Result<(), String> {
    let json = serde_json::to_string_pretty(entries)
        .map_err(|e| format!("Ошибка сериализации кэша: {e}"))?;
    fs::write(cache_path(), json.as_bytes())
        .map_err(|e| format!("Не удалось сохранить локальный кэш: {e}"))?;
    Ok(())
}

pub fn clear_watched_cache() {
    let _ = fs::remove_file(cache_path());
    clear_local_playback_timecodes();
}

fn civil_ymd_from_unix(secs: i64) -> (i64, i64, i64, i64, i64) {
    let days = secs.div_euclid(86400);
    let day_secs = secs.rem_euclid(86400);
    let hour = day_secs / 3600;
    let minute = (day_secs % 3600) / 60;

    // Howard Hinnant's civil_from_days algorithm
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
    (year, m, d, hour, minute)
}

pub fn today_ymd_utc() -> String {
    let secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);
    let (year, m, d, _, _) = civil_ymd_from_unix(secs);
    format!("{year:04}-{m:02}-{d:02}")
}

fn format_utc_datetime() -> String {
    let secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);
    let (year, m, d, hour, minute) = civil_ymd_from_unix(secs);
    format!("{year:04}-{m:02}-{d:02} {hour:02}:{minute:02} UTC")
}

pub fn export_watched_txt(path: &Path, entries: &[WatchedEntry]) -> Result<(), String> {
    let mut out = String::new();
    out.push_str("Список аниме (Lainy Anime Tracker)\r\n");
    out.push_str(&format!("Дата выгрузки: {}\r\n", format_utc_datetime()));
    out.push_str(&format!("Всего тайтлов: {}\r\n\r\n", entries.len()));

    let sections = [
        (STATUS_WATCHING, "[Смотрю]"),
        (STATUS_PLANNED, "[В планах]"),
        (STATUS_WATCHED, "[Просмотрено]"),
        (STATUS_DROPPED, "[Брошено]"),
    ];

    for (status_key, header) in sections {
        let section_entries: Vec<WatchedEntry> = entries
            .iter()
            .filter(|e| normalize_status(&e.status) == status_key)
            .cloned()
            .collect();
        if section_entries.is_empty() {
            continue;
        }
        let groups = group_watched(&section_entries);
        out.push_str(&format!("{header}\r\n"));
        for (idx, group) in groups.iter().enumerate() {
            if group.items.len() == 1 {
                out.push_str(&format!("{}. {}\r\n", idx + 1, group.items[0].1.title));
            } else {
                out.push_str(&format!(
                    "{}. {} ({})\r\n",
                    idx + 1,
                    group.title,
                    group.items.len()
                ));
                for (_, entry) in &group.items {
                    out.push_str(&format!("   • {}\r\n", entry.title));
                }
            }
        }
        out.push_str("\r\n");
    }

    fs::write(path, out.as_bytes()).map_err(|e| format!("Не удалось записать файл: {e}"))
}

pub fn normalize_title_key(title: &str) -> String {
    title
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .to_lowercase()
        .replace('ё', "е")
}

fn merge_watched_entry(target: &mut WatchedEntry, dup: WatchedEntry) {
    if target.id == 0 && dup.id > 0 {
        target.id = dup.id;
        target.source = dup.source;
    }
    if target.shikimori_id.filter(|&id| id > 0).is_none()
        && dup.shikimori_id.filter(|&id| id > 0).is_some()
    {
        target.shikimori_id = dup.shikimori_id;
    }
    if target.english_title.as_deref().unwrap_or("").trim().is_empty()
        && dup.english_title.as_deref().map(str::trim).is_some_and(|s| !s.is_empty())
    {
        target.english_title = dup.english_title;
    }
    if target.year.is_none() {
        target.year = dup.year;
    }
    if target.release_type.is_none() {
        target.release_type = dup.release_type;
    }
    if target.episodes_total.is_none() {
        target.episodes_total = dup.episodes_total;
    }
    if target.age_rating.is_none() {
        target.age_rating = dup.age_rating;
    }
    target.description = None;
    if target.poster_url.as_deref().unwrap_or("").trim().is_empty()
        && dup.poster_url.as_deref().map(str::trim).is_some_and(|s| !s.is_empty())
    {
        target.poster_url = dup.poster_url;
    }
    if target.thumb_url.as_deref().unwrap_or("").trim().is_empty()
        && dup.thumb_url.as_deref().map(str::trim).is_some_and(|s| !s.is_empty())
    {
        target.thumb_url = dup.thumb_url;
    }
    if target.genres.is_empty() && !dup.genres.is_empty() {
        target.genres = dup.genres;
    }
    if target.status == STATUS_WATCHED && dup.status != STATUS_WATCHED {
        target.status = dup.status;
    }
    let target_pos = target.effective_position_sec();
    let dup_pos = if dup.last_position_sec > 0 {
        dup.last_position_sec
    } else {
        dup.timestamp_sec
    };
    if dup.last_watched_at > target.last_watched_at {
        target.last_watched_at = dup.last_watched_at;
        if dup.current_episode > 0 {
            target.current_episode = dup.current_episode;
            target.timestamp_sec = dup_pos;
            target.last_position_sec = dup_pos;
            if dup.duration_sec > 0 {
                target.duration_sec = dup.duration_sec;
            }
        }
    } else if dup.current_episode > target.current_episode {
        target.current_episode = dup.current_episode;
        target.timestamp_sec = dup_pos;
        target.last_position_sec = dup_pos;
        if dup.duration_sec > 0 {
            target.duration_sec = dup.duration_sec;
        }
    } else if dup.current_episode == target.current_episode && dup_pos > target_pos {
        target.timestamp_sec = dup_pos;
        target.last_position_sec = dup_pos;
        if dup.duration_sec > 0 {
            target.duration_sec = dup.duration_sec;
        }
    } else if target.duration_sec == 0 && dup.duration_sec > 0 {
        target.duration_sec = dup.duration_sec;
    }
    if target.last_position_sec == 0 && target.timestamp_sec > 0 {
        target.last_position_sec = target.timestamp_sec;
    }
    if target.rating.is_none() && dup.rating.is_some() {
        target.rating = dup.rating;
    }
    if target.note.trim().is_empty() && !dup.note.trim().is_empty() {
        target.note = dup.note;
    }
    if target.preferred_dub.trim().is_empty() && !dup.preferred_dub.trim().is_empty() {
        target.preferred_dub = dup.preferred_dub;
    }
    target.total_episodes = target.total_episodes.max(dup.total_episodes);
    target.known_released_episodes = target
        .known_released_episodes
        .max(dup.known_released_episodes);
    target.has_new_episode = target.has_new_episode || dup.has_new_episode;
    if !dup.watched_episodes.is_empty() {
        for ep in dup.watched_episodes {
            if ep > 0 && !target.watched_episodes.contains(&ep) {
                target.watched_episodes.push(ep);
            }
        }
        target.watched_episodes.sort_unstable();
    }
}

pub fn sanitize_and_dedup_watched(entries: Vec<WatchedEntry>) -> Vec<WatchedEntry> {
    let mut result: Vec<WatchedEntry> = Vec::with_capacity(entries.len());
    let mut by_sh_id: HashMap<u64, usize> = HashMap::new();
    let mut by_title: HashMap<String, usize> = HashMap::new();

    for mut entry in entries {
        entry.title = entry.title.trim().to_string();
        if entry.title.is_empty() {
            continue;
        }
        entry.status = normalize_status(&entry.status);
        entry.description = None;
        let sh_id = entry.shikimori_id.filter(|&id| id > 0).or_else(|| {
            if entry.source == crate::models::AnimeSource::Shikimori && entry.id > 0 {
                Some(entry.id)
            } else {
                None
            }
        });
        if entry.shikimori_id.is_none() && sh_id.is_some() {
            entry.shikimori_id = sh_id;
        }
        let title_key = normalize_title_key(&entry.title);

        let existing_idx = sh_id
            .and_then(|id| by_sh_id.get(&id).copied())
            .or_else(|| by_title.get(&title_key).copied());

        if let Some(idx) = existing_idx {
            merge_watched_entry(&mut result[idx], entry);
            if let Some(id) = result[idx].shikimori_id.filter(|&v| v > 0) {
                by_sh_id.entry(id).or_insert(idx);
            }
            by_title.entry(title_key).or_insert(idx);
        } else {
            let idx = result.len();
            if let Some(id) = sh_id {
                by_sh_id.insert(id, idx);
            }
            by_title.insert(title_key, idx);
            result.push(entry);
        }
    }

    result
}

fn is_service_or_separator_line(trimmed: &str) -> bool {
    if trimmed.is_empty() {
        return true;
    }
    if trimmed
        .chars()
        .all(|c| matches!(c, '-' | '=' | '_' | '─' | '═'))
    {
        return true;
    }
    let lower = trimmed.to_lowercase();
    lower.starts_with("список просмотренн")
        || lower.starts_with("список аниме")
        || lower == "дата"
        || lower.starts_with("дата ")
        || lower.starts_with("дата:")
        || lower.starts_with("дата\t")
        || lower.starts_with("всего категорий")
        || lower.starts_with("всего тайтлов")
        || lower.starts_with("всего аниме")
        || lower.starts_with("экспортировано")
}

fn parse_status_section_tag(trimmed: &str) -> Option<&'static str> {
    match trimmed.trim().to_lowercase().as_str() {
        "[смотрю]" => Some(STATUS_WATCHING),
        "[в планах]" => Some(STATUS_PLANNED),
        "[просмотрено]" => Some(STATUS_WATCHED),
        "[брошено]" => Some(STATUS_DROPPED),
        _ => None,
    }
}

fn clean_title_prefixes(line: &str) -> String {
    let mut s = line.trim();
    loop {
        let prev = s;
        s = s.trim_start();

        for marker in ['▶', '▼', '▸', '▾', '•'] {
            if let Some(rest) = s.strip_prefix(marker) {
                s = rest.trim_start();
            }
        }

        for bullet in ["- ", "* ", "— ", "– ", "-\t", "*\t", "—\t", "–\t"] {
            if let Some(rest) = s.strip_prefix(bullet) {
                s = rest.trim_start();
            }
        }

        let digit_len = s.bytes().take_while(|b| b.is_ascii_digit()).count();
        if digit_len > 0 {
            let after_digits = &s[digit_len..];
            if let Some(rest) = after_digits
                .strip_prefix('.')
                .or_else(|| after_digits.strip_prefix(')'))
            {
                if rest.is_empty() || rest.starts_with(char::is_whitespace) {
                    s = rest.trim_start();
                }
            }
        }

        if s == prev {
            break;
        }
    }

    s.split_whitespace().collect::<Vec<_>>().join(" ")
}

fn ends_with_count_parens(title: &str) -> bool {
    let trimmed = title.trim_end();
    if let Some(rest) = trimmed.strip_suffix(')') {
        if let Some(open_idx) = rest.rfind('(') {
            let inner = rest[open_idx + 1..].trim();
            return !inner.is_empty() && inner.chars().all(|c| c.is_ascii_digit());
        }
    }
    false
}

pub fn parse_watched_txt_with_status(content: &str) -> Vec<(String, String)> {
    let content = content.strip_prefix('\u{FEFF}').unwrap_or(content);
    let meaningful: Vec<(usize, &str)> = content
        .lines()
        .filter_map(|line| {
            let trimmed = line.trim();
            if is_service_or_separator_line(trimmed) {
                None
            } else {
                let indent = line.len() - line.trim_start().len();
                Some((indent, trimmed))
            }
        })
        .collect();

    let mut current_status = STATUS_WATCHED;
    let mut items = Vec::new();
    for (i, &(indent, trimmed)) in meaningful.iter().enumerate() {
        if let Some(tag_status) = parse_status_section_tag(trimmed) {
            current_status = tag_status;
            continue;
        }
        let cleaned = clean_title_prefixes(trimmed);
        if cleaned.is_empty() {
            continue;
        }
        let has_indented_children = meaningful
            .get(i + 1)
            .is_some_and(|&(next_indent, next_trimmed)| {
                parse_status_section_tag(next_trimmed).is_none() && next_indent > indent
            });
        if ends_with_count_parens(&cleaned) && has_indented_children {
            continue;
        }
        items.push((cleaned, current_status.to_string()));
    }
    items
}

pub fn parse_watched_txt(content: &str) -> Vec<String> {
    parse_watched_txt_with_status(content)
        .into_iter()
        .map(|(title, _)| title)
        .collect()
}

pub fn import_watched_txt(path: &Path, existing: &mut Vec<WatchedEntry>) -> Result<usize, String> {
    let content =
        fs::read_to_string(path).map_err(|e| format!("Не удалось прочитать файл: {e}"))?;
    let parsed_items = parse_watched_txt_with_status(&content);

    let deduped = sanitize_and_dedup_watched(std::mem::take(existing));
    *existing = deduped;

    let mut seen: HashSet<String> = existing
        .iter()
        .map(|e| normalize_title_key(&e.title))
        .collect();

    let mut added = 0usize;
    for (title, status) in parsed_items {
        let key = normalize_title_key(&title);
        if key.is_empty() || !seen.insert(key) {
            continue;
        }
        existing.push(WatchedEntry {
            title,
            status: normalize_status(&status),
            ..Default::default()
        });
        added += 1;
    }

    Ok(added)
}

pub fn export_watched_json(path: &Path, entries: &[WatchedEntry]) -> Result<(), String> {
    let json = serde_json::to_string_pretty(entries)
        .map_err(|e| format!("Ошибка сериализации JSON: {e}"))?;
    fs::write(path, json.as_bytes()).map_err(|e| format!("Не удалось сохранить бэкап: {e}"))
}

#[derive(Deserialize)]
struct WrappedBackup {
    #[serde(default)]
    entries: Option<Vec<WatchedEntry>>,
    #[serde(default)]
    watched: Option<Vec<WatchedEntry>>,
}

pub fn import_watched_json_str(
    content: &str,
    existing: &mut Vec<WatchedEntry>,
) -> Result<(usize, usize), String> {
    let clean = content.strip_prefix('\u{FEFF}').unwrap_or(content).trim();
    if clean.is_empty() {
        return Err("Файл резервной копии пуст".to_string());
    }
    let parsed_entries: Vec<WatchedEntry> = match serde_json::from_str::<Vec<WatchedEntry>>(clean) {
        Ok(list) => list,
        Err(first_err) => {
            if let Ok(wrapped) = serde_json::from_str::<WrappedBackup>(clean) {
                if let Some(list) = wrapped.entries.or(wrapped.watched) {
                    list
                } else {
                    return Err(format!("Некорректный формат JSON: {first_err}"));
                }
            } else {
                return Err(format!("Ошибка разбора JSON: {first_err}"));
            }
        }
    };

    let deduped = sanitize_and_dedup_watched(std::mem::take(existing));
    *existing = deduped;

    let mut by_sh_id: HashMap<u64, usize> = HashMap::new();
    let mut by_title: HashMap<String, usize> = HashMap::new();
    for (idx, item) in existing.iter().enumerate() {
        if let Some(id) = item.shikimori_id.filter(|&v| v > 0) {
            by_sh_id.entry(id).or_insert(idx);
        }
        let key = normalize_title_key(&item.title);
        if !key.is_empty() {
            by_title.entry(key).or_insert(idx);
        }
    }

    let mut added = 0usize;
    let mut updated = 0usize;

    for mut imp in parsed_entries {
        imp.title = imp.title.trim().to_string();
        if imp.title.is_empty() {
            continue;
        }
        imp.status = normalize_status(&imp.status);
        imp.description = None;
        let sh_id = imp.shikimori_id.filter(|&id| id > 0).or_else(|| {
            if imp.source == crate::models::AnimeSource::Shikimori && imp.id > 0 {
                Some(imp.id)
            } else {
                None
            }
        });
        if imp.shikimori_id.is_none() && sh_id.is_some() {
            imp.shikimori_id = sh_id;
        }
        let title_key = normalize_title_key(&imp.title);

        let existing_idx = sh_id
            .and_then(|id| by_sh_id.get(&id).copied())
            .or_else(|| by_title.get(&title_key).copied());

        if let Some(idx) = existing_idx {
            merge_watched_entry(&mut existing[idx], imp);
            if let Some(id) = existing[idx].shikimori_id.filter(|&v| v > 0) {
                by_sh_id.entry(id).or_insert(idx);
            }
            by_title.entry(title_key).or_insert(idx);
            updated += 1;
        } else {
            let idx = existing.len();
            if let Some(id) = sh_id {
                by_sh_id.insert(id, idx);
            }
            if !title_key.is_empty() {
                by_title.insert(title_key, idx);
            }
            existing.push(imp);
            added += 1;
        }
    }

    Ok((added, updated))
}

pub fn import_watched_json(
    path: &Path,
    existing: &mut Vec<WatchedEntry>,
) -> Result<(usize, usize), String> {
    let content =
        fs::read_to_string(path).map_err(|e| format!("Не удалось прочитать файл: {e}"))?;
    import_watched_json_str(&content, existing)
}

pub fn merge_shikimori_import(
    imported: Vec<WatchedEntry>,
    existing: &mut Vec<WatchedEntry>,
) -> (usize, usize) {
    let deduped = sanitize_and_dedup_watched(std::mem::take(existing));
    *existing = deduped;

    let mut by_sh_id: HashMap<u64, usize> = HashMap::new();
    let mut by_title: HashMap<String, usize> = HashMap::new();
    for (idx, item) in existing.iter().enumerate() {
        if let Some(id) = item.shikimori_id.filter(|&v| v > 0) {
            by_sh_id.entry(id).or_insert(idx);
        }
        let key = normalize_title_key(&item.title);
        if !key.is_empty() {
            by_title.entry(key).or_insert(idx);
        }
    }

    let mut added = 0usize;
    let mut updated = 0usize;

    for mut imp in imported {
        imp.title = imp.title.trim().to_string();
        if imp.title.is_empty() {
            continue;
        }
        imp.status = normalize_status(&imp.status);
        imp.description = None;
        let sh_id = imp.shikimori_id.filter(|&id| id > 0);
        let title_key = normalize_title_key(&imp.title);

        let existing_idx = sh_id
            .and_then(|id| by_sh_id.get(&id).copied())
            .or_else(|| by_title.get(&title_key).copied());

        if let Some(idx) = existing_idx {
            let target = &mut existing[idx];
            target.status = imp.status.clone();
            if imp.current_episode > target.current_episode {
                target.current_episode = imp.current_episode;
            }
            if let Some(r) = imp.rating {
                target.rating = Some(r);
            }
            if target.shikimori_id.filter(|&id| id > 0).is_none() && sh_id.is_some() {
                target.shikimori_id = sh_id;
            }
            if target.poster_url.as_deref().unwrap_or("").trim().is_empty() && imp.poster_url.is_some() {
                target.poster_url = imp.poster_url;
            }
            if target.thumb_url.as_deref().unwrap_or("").trim().is_empty() && imp.thumb_url.is_some() {
                target.thumb_url = imp.thumb_url;
            }
            if target.english_title.as_deref().unwrap_or("").trim().is_empty() && imp.english_title.is_some() {
                target.english_title = imp.english_title;
            }
            if target.year.is_none() && imp.year.is_some() {
                target.year = imp.year;
            }
            if target.release_type.is_none() && imp.release_type.is_some() {
                target.release_type = imp.release_type;
            }
            if target.episodes_total.is_none() && imp.episodes_total.is_some() {
                target.episodes_total = imp.episodes_total;
            }
            target.total_episodes = target.total_episodes.max(imp.total_episodes);
            if target.note.trim().is_empty() && !imp.note.trim().is_empty() {
                target.note = imp.note;
            }
            if let Some(id) = target.shikimori_id.filter(|&v| v > 0) {
                by_sh_id.entry(id).or_insert(idx);
            }
            by_title.entry(title_key).or_insert(idx);
            updated += 1;
        } else {
            let idx = existing.len();
            if let Some(id) = sh_id {
                by_sh_id.insert(id, idx);
            }
            if !title_key.is_empty() {
                by_title.insert(title_key, idx);
            }
            existing.push(imp);
            added += 1;
        }
    }

    (added, updated)
}

#[derive(Debug, Clone)]
pub struct WatchedGroup {
    pub key: String,
    pub title: String,
    pub items: Vec<(usize, WatchedEntry)>,
}

/// Extracts the base franchise name by applying special prefix rules and stripping trailing season/media suffixes.
pub fn extract_franchise_name(title: &str) -> String {
    let trimmed = title.trim().trim_end_matches('.').trim();
    let lower = trimmed.to_lowercase();

    // Special prefix rules for long franchises with varying subtitles
    if lower.starts_with("этот глупый свин не понимает") {
        return "Этот глупый свин не понимает мечту девочки-зайки".to_string();
    }
    if lower.starts_with("мастера меча онлайн") {
        return "Мастера меча онлайн".to_string();
    }
    if lower.starts_with("как и ожидалось, моя школьная романтическая жизнь не удалась")
    {
        return "Как и ожидалось, моя школьная романтическая жизнь не удалась".to_string();
    }

    // If there's a subtitle after `:`, `. `, or ` - `, strip it when:
    // 1) right side is a service/media suffix, OR
    // 2) left side ends with a season marker (e.g. "Поднятие уровня в одиночку 2: Восстаньте из тени").
    let mut s = trimmed.to_string();
    if let Some((left, right)) = split_subtitle(&s) {
        let right_lower = right.trim().to_lowercase();
        let left_stripped = strip_trailing_season_suffixes(left);
        if is_season_or_media_suffix(&right_lower) || left_stripped != left.trim() {
            s = left_stripped;
        }
    }

    strip_trailing_season_suffixes(&s)
}

fn strip_trailing_season_suffixes(input: &str) -> String {
    let mut s = input.trim().to_string();

    loop {
        let prev = s.clone();
        s = s
            .trim_end_matches(|c: char| {
                c.is_whitespace() || matches!(c, ':' | '-' | '—' | '–' | '.')
            })
            .to_string();

        // Strip trailing parenthesized season/media markers like "(ТВ-2)", "(2 сезон)", "(OVA)"
        if s.ends_with(')') {
            if let Some(open) = s.rfind('(') {
                let inner = s[open + 1..s.len() - 1].trim().to_lowercase();
                if is_season_or_media_suffix(&inner) {
                    s.truncate(open);
                    continue;
                }
            }
        }

        // If there's a subtitle after `:`, `. `, or ` - ` containing only service/media words, strip it
        if let Some((left, right)) = split_subtitle(&s) {
            let right_lower = right.trim().to_lowercase();
            if is_season_or_media_suffix(&right_lower) {
                s = left.trim().to_string();
                continue;
            }
        }

        let suffixes = ["сезон", "season", "часть", "part", "cour"];
        let mut stripped = false;

        // Pattern: "... <word> <number>" e.g. "Season 2", "Сезон 3", "Part 2", "Часть 2"
        if let Some((before_num, num_token)) = split_last_token(&s) {
            if is_number_or_roman(num_token) {
                if let Some((before_word, word_token)) = split_last_token(before_num) {
                    let word_lower = word_token.to_lowercase();
                    if suffixes.contains(&word_lower.as_str()) {
                        s = before_word.to_string();
                        stripped = true;
                    }
                }
            }
        }

        // Pattern: "... <number> сезон/season/часть/part" e.g. "2 сезон", "2nd season", "3-й сезон"
        if !stripped {
            if let Some((before_word, word_token)) = split_last_token(&s) {
                let word_lower = word_token.to_lowercase();
                if suffixes.contains(&word_lower.as_str()) {
                    if let Some((before_num, num_token)) = split_last_token(before_word) {
                        if is_ordinal_or_number(num_token) {
                            s = before_num.to_string();
                            stripped = true;
                        }
                    }
                }
            }
        }

        // Pattern: "... ТВ-2" / "TV-2" / "ТВ 2" / "TV 2"
        if !stripped {
            if let Some((before_last, last_token)) = split_last_token(&s) {
                let last_lower = last_token.to_lowercase();
                if last_lower.starts_with("тв-")
                    || last_lower.starts_with("tv-")
                    || (last_lower.starts_with("тв")
                        && last_lower.len() > 4
                        && last_lower[4..].chars().all(|c| c.is_ascii_digit()))
                    || (last_lower.starts_with("tv")
                        && last_lower.len() > 2
                        && last_lower[2..].chars().all(|c| c.is_ascii_digit()))
                {
                    s = before_last.to_string();
                    stripped = true;
                } else if is_number_or_roman(last_token) {
                    if let Some((before_tv, tv_token)) = split_last_token(before_last) {
                        let tv_lower = tv_token.to_lowercase();
                        if tv_lower == "тв" || tv_lower == "tv" {
                            s = before_tv.to_string();
                            stripped = true;
                        }
                    }
                }
            }
        }

        // Pattern: trailing media word + optional number ("Спецвыпуск", "Спецвыпуск 1", "OVA 2", "Рекап")
        if !stripped {
            if let Some((before_last, last_token)) = split_last_token(&s) {
                let last_lower = last_token.to_lowercase();
                if !before_last.trim().is_empty() && is_media_keyword(&last_lower) {
                    s = before_last.to_string();
                    stripped = true;
                } else if is_number_or_roman(last_token) {
                    if let Some((before_media, media_token)) = split_last_token(before_last) {
                        let media_lower = media_token.to_lowercase();
                        if !before_media.trim().is_empty() && is_media_keyword(&media_lower) {
                            s = before_media.to_string();
                            stripped = true;
                        }
                    }
                }
            }
        }

        // Pattern: trailing standalone season number or Roman numeral ("Звёздное дитя 2", "Title II")
        if !stripped {
            if let Some((before_num, num_token)) = split_last_token(&s) {
                let before_trimmed = before_num.trim();
                if !before_trimmed.is_empty() && is_number_or_roman(num_token) {
                    let is_small_num = num_token
                        .parse::<u32>()
                        .map(|n| (2..50).contains(&n))
                        .unwrap_or(true);
                    if is_small_num {
                        s = before_trimmed.to_string();
                    }
                }
            }
        }

        s = s
            .trim_end_matches(|c: char| {
                c.is_whitespace() || matches!(c, ':' | '-' | '—' | '–' | '.')
            })
            .to_string();

        if s == prev || s.is_empty() {
            if s.is_empty() {
                s = prev;
            }
            break;
        }
    }

    s
}

fn split_subtitle(s: &str) -> Option<(&str, &str)> {
    // Check last occurrence of `:`, `. `, ` - `, ` — `, ` – `
    let separators = [":", ". ", " - ", " — ", " – "];
    let mut best: Option<(usize, usize)> = None;
    for sep in separators {
        if let Some(pos) = s.rfind(sep) {
            if best.map(|(b_pos, _)| pos > b_pos).unwrap_or(true) {
                best = Some((pos, sep.len()));
            }
        }
    }
    let (pos, len) = best?;
    let left = s[..pos].trim();
    let right = s[pos + len..].trim();
    if left.is_empty() || right.is_empty() {
        None
    } else {
        Some((left, right))
    }
}

fn split_last_token(s: &str) -> Option<(&str, &str)> {
    let trimmed = s.trim_end();
    if let Some(idx) = trimmed.rfind(|c: char| c.is_whitespace()) {
        Some((trimmed[..idx].trim_end(), &trimmed[idx + 1..]))
    } else {
        None
    }
}

fn is_number_or_roman(tok: &str) -> bool {
    let clean = tok.trim_matches(|c: char| matches!(c, '.' | ',' | ':'));
    if clean.is_empty() {
        return false;
    }
    if clean.chars().all(|c| c.is_ascii_digit()) {
        return true;
    }
    matches!(
        clean.to_uppercase().as_str(),
        "II" | "III" | "IV" | "V" | "VI" | "VII" | "VIII"
    )
}

fn is_ordinal_or_number(tok: &str) -> bool {
    let lower = tok.to_lowercase();
    let digits_prefix: String = lower.chars().take_while(|c| c.is_ascii_digit()).collect();
    if digits_prefix.is_empty() {
        return false;
    }
    let rest = &lower[digits_prefix.len()..];
    rest.is_empty()
        || matches!(
            rest,
            "st" | "nd" | "rd" | "th" | "-й" | "-ый" | "-ой" | "-я" | "-е"
        )
}

fn is_media_keyword(tok: &str) -> bool {
    matches!(
        tok,
        "спецвыпуск"
            | "спешл"
            | "special"
            | "экстра"
            | "extra"
            | "recap"
            | "рекап"
            | "ona"
            | "ova"
            | "oad"
            | "фильм"
            | "movie"
    )
}

fn is_season_or_media_suffix(inner: &str) -> bool {
    let trimmed = inner.trim();
    if trimmed.is_empty() {
        return false;
    }
    let service_words = [
        "сезон",
        "season",
        "часть",
        "part",
        "фильм",
        "movie",
        "ova",
        "oad",
        "ona",
        "спецвыпуск",
        "спешл",
        "special",
        "экстра",
        "extra",
        "recap",
        "рекап",
        "сд драма",
        "тв",
        "tv",
    ];
    if service_words.iter().any(|w| trimmed.contains(w)) {
        return true;
    }
    is_number_or_roman(trimmed) || is_ordinal_or_number(trimmed)
}

pub fn group_watched_indexed(entries: &[(usize, WatchedEntry)]) -> Vec<WatchedGroup> {
    // First pass: collect canonical base keys from all entries
    let extracted: Vec<String> = entries
        .iter()
        .map(|(_, e)| extract_franchise_name(&e.title))
        .collect();
    let known_keys: HashSet<String> = extracted.iter().map(|b| b.to_lowercase()).collect();

    let mut groups: Vec<WatchedGroup> = Vec::new();
    let mut index_by_key: HashMap<String, usize> = HashMap::new();

    for (pos, (orig_idx, entry)) in entries.iter().enumerate() {
        let mut base = extracted[pos].clone();
        let mut key = base.to_lowercase();

        // Check if stripping a subtitle + trailing season number matches an existing category
        if let Some((left, _)) = split_subtitle(&base) {
            let left_base = extract_franchise_name(left);
            let left_key = left_base.to_lowercase();
            if known_keys.contains(&left_key) {
                base = left_base;
                key = left_key;
            }
        }

        if let Some(&g_idx) = index_by_key.get(&key) {
            groups[g_idx].items.push((*orig_idx, entry.clone()));
        } else {
            index_by_key.insert(key.clone(), groups.len());
            groups.push(WatchedGroup {
                key,
                title: base,
                items: vec![(*orig_idx, entry.clone())],
            });
        }
    }

    groups
}

pub fn group_watched(entries: &[WatchedEntry]) -> Vec<WatchedGroup> {
    let indexed: Vec<(usize, WatchedEntry)> = entries.iter().cloned().enumerate().collect();
    group_watched_indexed(&indexed)
}

#[cfg(test)]
mod tests {
    use super::{extract_franchise_name, group_watched, parse_numbered_line};
    use crate::models::{
        WatchedEntry, STATUS_DROPPED, STATUS_PLANNED, STATUS_WATCHED, STATUS_WATCHING,
    };

    #[test]
    fn parses_numbered_and_plain_lines() {
        assert_eq!(
            parse_numbered_line("1. Маг-обманщик из другого мира"),
            Some("Маг-обманщик из другого мира".to_string())
        );
        assert_eq!(
            parse_numbered_line("  12.   Берсерк  "),
            Some("Берсерк".to_string())
        );
        assert_eq!(
            parse_numbered_line("Стальной алхимик"),
            Some("Стальной алхимик".to_string())
        );
        assert_eq!(parse_numbered_line("   "), None);
        assert_eq!(parse_numbered_line("1.   "), None);
    }

    #[test]
    fn extracts_franchise_names() {
        assert_eq!(extract_franchise_name("Звёздное дитя"), "Звёздное дитя");
        assert_eq!(extract_franchise_name("Звёздное дитя 2"), "Звёздное дитя");
        assert_eq!(extract_franchise_name("Звёздное дитя 3"), "Звёздное дитя");
        assert_eq!(
            extract_franchise_name("Эта фарфоровая кукла влюбилась: 2 сезон"),
            "Эта фарфоровая кукла влюбилась"
        );
        assert_eq!(
            extract_franchise_name("Сведённые кукушкой - Season 2"),
            "Сведённые кукушкой"
        );
        assert_eq!(
            extract_franchise_name("Магическая битва ТВ-2"),
            "Магическая битва"
        );
        assert_eq!(
            extract_franchise_name("Восхождение героя щита (3 сезон)"),
            "Восхождение героя щита"
        );
        assert_eq!(
            extract_franchise_name("Киберпанк 2077"),
            "Киберпанк 2077"
        );
        assert_eq!(
            extract_franchise_name("Этот глупый свин не понимает мечту сестры на прогулке"),
            "Этот глупый свин не понимает мечту девочки-зайки"
        );
        assert_eq!(
            extract_franchise_name("Мастера Меча Онлайн: Алисизация"),
            "Мастера меча онлайн"
        );
        assert_eq!(
            extract_franchise_name(
                "Как и ожидалось, моя школьная романтическая жизнь не удалась. Трижды OVA"
            ),
            "Как и ожидалось, моя школьная романтическая жизнь не удалась"
        );
        assert_eq!(
            extract_franchise_name("Поднятие уровня в одиночку 2: Восстаньте из тени"),
            "Поднятие уровня в одиночку"
        );
        assert_eq!(
            extract_franchise_name("Это путешествие изменило мою жизнь Спецвыпуск"),
            "Это путешествие изменило мою жизнь"
        );
        assert_eq!(
            extract_franchise_name("Это путешествие изменило мою жизнь (Спецвыпуск)"),
            "Это путешествие изменило мою жизнь"
        );
        assert_eq!(
            extract_franchise_name("Это путешествие изменило мою жизнь: Спецвыпуск 1"),
            "Это путешествие изменило мою жизнь"
        );
    }

    #[test]
    fn groups_subtitles_under_existing_category() {
        let mk = |title: &str| WatchedEntry {
            title: title.to_string(),
            ..Default::default()
        };
        let entries = vec![
            mk("Аля иногда кокетничает со мной по-русски"),
            mk("Аля иногда кокетничает со мной по-русски: Продолжение"),
        ];
        let groups = group_watched(&entries);
        assert_eq!(groups.len(), 1);
        assert_eq!(groups[0].items.len(), 2);
    }

    #[test]
    fn parses_export_and_mixed_txt_formats() {
        let sample = concat!(
            "\u{FEFF}Список просмотренных аниме (Lainy Anime Tracker)\r\n",
            "Дата выгрузки: 2026-12-12 00:00 UTC\r\n",
            "Всего категорий: 3 (тайтлов: 5)\r\n",
            "---\r\n",
            "===\r\n",
            "1. Стальной алхимик\r\n",
            "2. Звёздное дитя (3)\r\n",
            "   • Звёздное дитя\r\n",
            "   • Звёздное дитя 2\r\n",
            "   - Звёздное дитя 3\r\n",
            "▶ Берсерк (1997)\r\n",
            "* Магическая битва\r\n",
            "42. Токийский гуль (2)\r\n",
        );

        let parsed = super::parse_watched_txt(sample);
        assert_eq!(
            parsed,
            vec![
                "Стальной алхимик",
                "Звёздное дитя",
                "Звёздное дитя 2",
                "Звёздное дитя 3",
                "Берсерк (1997)",
                "Магическая битва",
                "Токийский гуль (2)",
            ]
        );
    }

    #[test]
    fn imports_with_case_and_whitespace_dedup() {
        let mut existing = vec![WatchedEntry {
            id: 1,
            title: "Стальной алхимик".to_string(),
            ..Default::default()
        }];

        let temp_path = std::env::temp_dir().join("aniliberty_test_import.txt");
        std::fs::write(
            &temp_path,
            "1.   стальной   АЛХИМИК  \n2. Звёздное дитя\n3. звёздное   дитя\n",
        )
        .unwrap();

        let added = super::import_watched_txt(&temp_path, &mut existing).unwrap();
        let _ = std::fs::remove_file(&temp_path);

        assert_eq!(added, 1);
        assert_eq!(existing.len(), 2);
        assert_eq!(existing[1].title, "Звёздное дитя");
        assert_eq!(existing[1].status, STATUS_WATCHED);
    }

    #[test]
    fn deserializes_legacy_watched_json_safely() {
        let legacy_json = r#"[
            {
                "id": 42,
                "source": "AniLiberty",
                "title": "Стальной алхимик",
                "english_title": null,
                "year": 2009,
                "release_type": "ТВ",
                "episodes_total": 64,
                "age_rating": null,
                "description": "Длинное старое описание тайтла, которое должно игнорироваться при записи",
                "poster_url": null,
                "thumb_url": null
            },
            {
                "id": 99,
                "title": "Берсерк",
                "rating": 0,
                "note": null,
                "status": null
            }
        ]"#;
        let entries: Vec<WatchedEntry> = serde_json::from_str(legacy_json).unwrap();
        assert_eq!(entries.len(), 2);
        assert_eq!(entries[0].status, STATUS_WATCHED);
        assert_eq!(entries[0].current_episode, 0);
        assert_eq!(entries[0].timestamp_sec, 0);
        assert_eq!(entries[0].rating, None);
        assert_eq!(entries[0].note, "");
        assert_eq!(entries[0].effective_total_episodes(), 64);
        assert!(!entries[0].has_new_episode);

        assert_eq!(entries[1].status, STATUS_WATCHED);
        assert_eq!(entries[1].rating, None);
        assert_eq!(entries[1].note, "");

        let cleaned = sanitize_and_dedup_watched(entries);
        assert!(cleaned[0].description.is_none());
        let reserialized = serde_json::to_string(&cleaned).unwrap();
        assert!(!reserialized.contains("\"description\""));
        assert!(!reserialized.contains("Длинное старое описание"));
    }

    #[test]
    fn exports_and_imports_status_sections_roundtrip() {
        let entries = vec![
            WatchedEntry {
                title: "Поднятие уровня в одиночку".to_string(),
                status: STATUS_WATCHING.to_string(),
                ..Default::default()
            },
            WatchedEntry {
                title: "Провожающая в последний путь Фрирен".to_string(),
                status: STATUS_PLANNED.to_string(),
                ..Default::default()
            },
            WatchedEntry {
                title: "Стальной алхимик".to_string(),
                status: STATUS_WATCHED.to_string(),
                ..Default::default()
            },
            WatchedEntry {
                title: "Некий дропнутый тайтл".to_string(),
                status: STATUS_DROPPED.to_string(),
                ..Default::default()
            },
        ];

        let temp_path = std::env::temp_dir().join("aniliberty_test_status_export.txt");
        super::export_watched_txt(&temp_path, &entries).unwrap();
        let mut imported = Vec::new();
        let added = super::import_watched_txt(&temp_path, &mut imported).unwrap();
        let _ = std::fs::remove_file(&temp_path);

        assert_eq!(added, 4);
        assert_eq!(imported[0].status, STATUS_WATCHING);
        assert_eq!(imported[1].status, STATUS_PLANNED);
        assert_eq!(imported[2].status, STATUS_WATCHED);
        assert_eq!(imported[3].status, STATUS_DROPPED);
    }

    #[test]
    fn sanitizes_duplicates_empty_status_and_preferred_dub() {
        let raw = vec![
            WatchedEntry {
                id: 1,
                title: "  Звёздное   дитя  ".to_string(),
                status: "".to_string(),
                preferred_dub: "AniLibria (1080p)".to_string(),
                ..Default::default()
            },
            WatchedEntry {
                id: 2,
                title: "Звездное дитя".to_string(),
                status: STATUS_WATCHING.to_string(),
                current_episode: 5,
                note: "Топ".to_string(),
                ..Default::default()
            },
            WatchedEntry {
                title: "   ".to_string(),
                ..Default::default()
            },
        ];

        let cleaned = super::sanitize_and_dedup_watched(raw);
        assert_eq!(cleaned.len(), 1);
        assert_eq!(cleaned[0].status, STATUS_WATCHING);
        assert_eq!(cleaned[0].current_episode, 5);
        assert_eq!(cleaned[0].note, "Топ");
        assert_eq!(cleaned[0].preferred_dub, "AniLibria (1080p)");

        let json = serde_json::to_string(&cleaned[0]).unwrap();
        let back: WatchedEntry = serde_json::from_str(&json).unwrap();
        assert_eq!(back.preferred_dub, "AniLibria (1080p)");
    }

    #[test]
    fn exports_and_imports_json_backup_without_duplicates() {
        let entries = vec![WatchedEntry {
            id: 54744,
            source: crate::models::AnimeSource::Shikimori,
            shikimori_id: Some(54744),
            title: "Аля иногда кокетничает со мной по-русски".to_string(),
            status: STATUS_WATCHING.to_string(),
            current_episode: 7,
            timestamp_sec: 412,
            rating: Some(9),
            note: "Отличный ромком".to_string(),
            preferred_dub: "AniDUB".to_string(),
            total_episodes: 12,
            episodes_total: Some(12),
            ..Default::default()
        }];
        let temp_path = std::env::temp_dir().join("lainy_test_backup.json");
        super::export_watched_json(&temp_path, &entries).unwrap();
        let mut target = vec![WatchedEntry {
            title: "Аля иногда кокетничает со мной по-русски".to_string(),
            status: STATUS_PLANNED.to_string(),
            current_episode: 2,
            ..Default::default()
        }];
        let (added, updated) = super::import_watched_json(&temp_path, &mut target).unwrap();
        let _ = std::fs::remove_file(&temp_path);
        assert_eq!(added, 0);
        assert_eq!(updated, 1);
        assert_eq!(target.len(), 1);
        assert_eq!(target[0].current_episode, 7);
        assert_eq!(target[0].timestamp_sec, 412);
        assert_eq!(target[0].rating, Some(9));
        assert_eq!(target[0].preferred_dub, "AniDUB");
        assert_eq!(target[0].shikimori_id, Some(54744));
    }

    #[test]
    fn merges_shikimori_import_and_generates_cover_cache_paths() {
        let mut existing = vec![WatchedEntry {
            title: "Фрирен".to_string(),
            status: STATUS_WATCHING.to_string(),
            current_episode: 10,
            note: "Моя заметка".to_string(),
            ..Default::default()
        }];
        let imported = vec![
            WatchedEntry {
                id: 52991,
                source: crate::models::AnimeSource::Shikimori,
                shikimori_id: Some(52991),
                title: "Фрирен".to_string(),
                status: STATUS_WATCHED.to_string(),
                current_episode: 28,
                rating: Some(10),
                ..Default::default()
            },
            WatchedEntry {
                id: 54744,
                source: crate::models::AnimeSource::Shikimori,
                shikimori_id: Some(54744),
                title: "Аля".to_string(),
                status: STATUS_PLANNED.to_string(),
                ..Default::default()
            },
        ];
        let (added, updated) = super::merge_shikimori_import(imported, &mut existing);
        assert_eq!((added, updated), (1, 1));
        assert_eq!(existing[0].status, STATUS_WATCHED);
        assert_eq!(existing[0].current_episode, 28);
        assert_eq!(existing[0].rating, Some(10));
        assert_eq!(existing[0].note, "Моя заметка");

        let p_id = super::cover_cache_path("https://example.com/a.jpg", Some(52991), false);
        assert!(p_id.ends_with("52991.jpg"));
        let p_hash = super::cover_cache_path("https://example.com/a.jpg", None, true);
        assert!(p_hash.to_string_lossy().ends_with("_thumb.jpg"));
    }

    #[test]
    fn detects_invalid_and_404_stub_images() {
        use std::io::Cursor;
        assert!(super::is_invalid_or_404_image_bytes(b"tiny"));
        assert!(super::is_invalid_or_404_image_bytes(
            format!("<html><body>404 Not Found {}</body></html>", " ".repeat(1100)).as_bytes()
        ));

        // Synthetic flat gray PNG stub (like 404 placeholder)
        let mut flat = image::RgbaImage::from_pixel(64, 96, image::Rgba([235, 235, 235, 255]));
        for x in 20..44 {
            flat.put_pixel(x, 48, image::Rgba([140, 140, 140, 255]));
        }
        let mut flat_buf = Vec::new();
        // Pad PNG to >1024 bytes by increasing dimensions if needed
        let flat_large = image::imageops::resize(
            &flat,
            240,
            340,
            image::imageops::FilterType::Nearest,
        );
        image::DynamicImage::ImageRgba8(flat_large)
            .write_to(&mut Cursor::new(&mut flat_buf), image::ImageFormat::Png)
            .unwrap();
        assert!(
            super::is_invalid_or_404_image_bytes(&flat_buf),
            "Flat monochrome 404 stub should be rejected"
        );

        // Synthetic colorful poster PNG
        let mut poster = image::RgbaImage::new(120, 160);
        for y in 0..160u32 {
            for x in 0..120u32 {
                poster.put_pixel(
                    x,
                    y,
                    image::Rgba([((x * 2) % 255) as u8, ((y * 2) % 255) as u8, 190, 255]),
                );
            }
        }
        let mut poster_buf = Vec::new();
        image::DynamicImage::ImageRgba8(poster)
            .write_to(&mut Cursor::new(&mut poster_buf), image::ImageFormat::Png)
            .unwrap();
        assert!(
            !super::is_invalid_or_404_image_bytes(&poster_buf),
            "Colorful poster should be accepted"
        );
    }
}
