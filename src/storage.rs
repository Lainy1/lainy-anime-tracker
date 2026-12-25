use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};

use crate::models::{
    normalize_status, normalize_timestamp_secs, AnimeRelease, WatchedEntry, STATUS_DROPPED,
    STATUS_PLANNED, STATUS_WATCHED, STATUS_WATCHING,
};

const WATCHED_CACHE_JSON: &str = "watched_cache.json";
const PLAYBACK_TIMECODES_JSON: &str = "playback_timecodes.json";
const PLAYER_SOURCES_JSON: &str = "player_sources.json";
const SYNC_META_JSON: &str = "sync_meta.json";
const DEVICE_CONFIG_JSON: &str = "device_config.json";
const APP_CONFIG_JSON: &str = "config.json";
const SHIKIMORI_OAUTH_JSON: &str = "shikimori_oauth.json";
const APP_PREFS_JSON: &str = "app_prefs.json";

fn default_true_pref() -> bool {
    true
}

fn default_lang_ru() -> String {
    "ru".to_string()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AppPrefs {
    #[serde(default = "default_true_pref")]
    pub snow_enabled: bool,
    #[serde(default = "default_lang_ru")]
    pub lang: String,
    #[serde(default)]
    pub auto_delete_watched_downloads: bool,
    #[serde(default = "default_true_pref")]
    pub notify_new_episodes_local: bool,
    #[serde(default)]
    pub hide_completed_in_search: bool,
    #[serde(default)]
    pub search_history: Vec<String>,
}

impl Default for AppPrefs {
    fn default() -> Self {
        Self {
            snow_enabled: true,
            lang: "ru".to_string(),
            auto_delete_watched_downloads: false,
            notify_new_episodes_local: true,
            hide_completed_in_search: false,
            search_history: Vec::new(),
        }
    }
}

pub const SEARCH_HISTORY_MAX_ITEMS: usize = 8;

pub fn push_search_history(history: &mut Vec<String>, query: &str, max_items: usize) -> bool {
    let trimmed = query.trim();
    if trimmed.chars().count() < 2 || max_items == 0 {
        return false;
    }
    let norm = trimmed.to_lowercase();
    if history
        .first()
        .is_some_and(|first| first.trim().to_lowercase() == norm)
    {
        return false;
    }
    history.retain(|item| item.trim().to_lowercase() != norm);
    history.insert(0, trimmed.to_string());
    if history.len() > max_items {
        history.truncate(max_items);
    }
    true
}

pub fn filter_search_results_hide_completed(
    items: Vec<AnimeRelease>,
    watched: &[WatchedEntry],
    hide_completed: bool,
) -> Vec<AnimeRelease> {
    if !hide_completed || items.is_empty() || watched.is_empty() {
        return items;
    }
    let mut completed_sh_ids: HashSet<u64> = HashSet::new();
    let mut completed_src_ids: HashSet<(crate::models::AnimeSource, u64)> = HashSet::new();
    let mut completed_titles: HashSet<String> = HashSet::new();

    for w in watched {
        if normalize_status(&w.status) != STATUS_WATCHED {
            continue;
        }
        if let Some(sh) = w.shikimori_id.filter(|&v| v > 0).or_else(|| {
            if w.source == crate::models::AnimeSource::Shikimori && w.id > 0 {
                Some(w.id)
            } else {
                None
            }
        }) {
            completed_sh_ids.insert(sh);
        }
        if w.id > 0 {
            completed_src_ids.insert((w.source, w.id));
        }
        let tk = normalize_title_key(&w.title);
        if !tk.is_empty() {
            completed_titles.insert(tk);
        }
        if let Some(eng) = w.english_title.as_deref() {
            let ek = normalize_title_key(eng);
            if !ek.is_empty() {
                completed_titles.insert(ek);
            }
        }
    }

    items
        .into_iter()
        .filter(|rel| {
            if let Some(sh) = rel.effective_shikimori_id() {
                if completed_sh_ids.contains(&sh) {
                    return false;
                }
            }
            if rel.id > 0 && completed_src_ids.contains(&(rel.source, rel.id)) {
                return false;
            }
            let tk = normalize_title_key(&rel.name.main);
            if !tk.is_empty() && completed_titles.contains(&tk) {
                return false;
            }
            if let Some(eng) = rel.name.english.as_deref() {
                let ek = normalize_title_key(eng);
                if !ek.is_empty() && completed_titles.contains(&ek) {
                    return false;
                }
            }
            true
        })
        .collect()
}

/// Returns `(next_known_released, should_set_new_badge, notify_episode_opt)`.
/// Only emits `notify_episode_opt = Some(ep)` when `known_released > 0 && fetched_released > known_released`.
pub fn detect_new_episode_update(
    known_released: u32,
    current_ep: u32,
    fetched_released: u32,
) -> (u32, bool, Option<u32>) {
    if fetched_released == 0 {
        return (known_released, false, None);
    }
    if known_released == 0 {
        let badge = current_ep > 0 && fetched_released > current_ep;
        (fetched_released, badge, None)
    } else if fetched_released > known_released {
        (fetched_released, true, Some(fetched_released))
    } else {
        (known_released, false, None)
    }
}

const DOWNLOADS_TESTERS_CACHE_JSON: &str = "downloads_testers_cache.json";

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
pub struct DownloadsTesterEntry {
    #[serde(default)]
    pub uid: String,
    #[serde(default)]
    pub code: String,
    #[serde(default)]
    pub nickname: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
pub struct DownloadsTestersConfig {
    #[serde(default)]
    pub testers: Vec<DownloadsTesterEntry>,
    #[serde(default)]
    pub uids: Vec<String>,
    #[serde(default)]
    pub codes: Vec<String>,
    #[serde(default)]
    pub updated_at: u64,
}

impl DownloadsTestersConfig {
    pub fn normalize(&mut self) {
        let mut seen_uids: HashSet<String> = HashSet::new();
        let mut seen_codes: HashSet<String> = HashSet::new();
        let mut clean_testers: Vec<DownloadsTesterEntry> = Vec::new();
        for t in self.testers.drain(..) {
            let uid = t.uid.trim().to_string();
            let code = t.code.trim().to_uppercase();
            let nickname = t.nickname.trim().to_string();
            if uid.is_empty() && code.is_empty() {
                continue;
            }
            if (!uid.is_empty() && seen_uids.contains(&uid))
                || (!code.is_empty() && seen_codes.contains(&code))
            {
                continue;
            }
            if !uid.is_empty() {
                seen_uids.insert(uid.clone());
            }
            if !code.is_empty() {
                seen_codes.insert(code.clone());
            }
            clean_testers.push(DownloadsTesterEntry {
                uid,
                code,
                nickname,
            });
        }
        let mut clean_uids: Vec<String> = Vec::new();
        let mut clean_codes: Vec<String> = Vec::new();
        for t in &clean_testers {
            if !t.uid.is_empty() && !clean_uids.contains(&t.uid) {
                clean_uids.push(t.uid.clone());
            }
            if !t.code.is_empty() && !clean_codes.contains(&t.code) {
                clean_codes.push(t.code.clone());
            }
        }
        for u in self.uids.drain(..) {
            let cu = u.trim().to_string();
            if !cu.is_empty() && !clean_uids.contains(&cu) {
                clean_uids.push(cu);
            }
        }
        for c in self.codes.drain(..) {
            let cc = c.trim().to_uppercase();
            if !cc.is_empty() && !clean_codes.contains(&cc) {
                clean_codes.push(cc);
            }
        }
        self.testers = clean_testers;
        self.uids = clean_uids;
        self.codes = clean_codes;
    }
}

fn downloads_testers_cache_path() -> PathBuf {
    data_dir().join(DOWNLOADS_TESTERS_CACHE_JSON)
}

pub fn load_downloads_testers_cache() -> DownloadsTestersConfig {
    let mut cfg = fs::read_to_string(downloads_testers_cache_path())
        .ok()
        .and_then(|raw| serde_json::from_str::<DownloadsTestersConfig>(&raw).ok())
        .unwrap_or_default();
    cfg.normalize();
    cfg
}

pub fn save_downloads_testers_cache(cfg: &DownloadsTestersConfig) {
    let mut norm = cfg.clone();
    norm.normalize();
    if let Ok(json) = serde_json::to_string_pretty(&norm) {
        let _ = fs::write(downloads_testers_cache_path(), json.as_bytes());
    }
}

fn app_prefs_path() -> PathBuf {
    data_dir().join(APP_PREFS_JSON)
}

pub fn load_app_prefs() -> AppPrefs {
    fs::read_to_string(app_prefs_path())
        .ok()
        .and_then(|raw| serde_json::from_str::<AppPrefs>(&raw).ok())
        .unwrap_or_default()
}

pub fn save_app_prefs(prefs: &AppPrefs) {
    if let Ok(json) = serde_json::to_string_pretty(prefs) {
        let _ = fs::write(app_prefs_path(), json.as_bytes());
    }
}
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
    #[serde(default)]
    pub daily_dirty: bool,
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

#[allow(dead_code)]
pub fn save_local_playback_timecode(
    key: &str,
    episode: u32,
    sec: u32,
    duration_sec: u32,
    updated_at: u64,
) {
    save_local_playback_timecode_with_opts(key, episode, sec, duration_sec, updated_at, false);
}

pub fn save_local_playback_timecode_with_opts(
    key: &str,
    episode: u32,
    sec: u32,
    duration_sec: u32,
    updated_at: u64,
    allow_zero: bool,
) {
    if key.trim().is_empty() || episode == 0 {
        return;
    }
    let mut map = load_local_playback_timecodes_map();
    let norm_ts = normalize_timestamp_secs(updated_at);
    if let Some(prev) = map.get(key) {
        let prev_ts = normalize_timestamp_secs(prev.updated_at);
        if prev.sec > 0 && sec == 0 && !allow_zero && episode <= prev.episode {
            return;
        }
        if prev_ts > norm_ts && norm_ts > 0 {
            return;
        }
    }
    let eff_dur = if duration_sec > 0 {
        duration_sec
    } else {
        map.get(key).map(|p| p.duration_sec).unwrap_or(0)
    };
    map.insert(
        key.to_string(),
        LocalPlaybackTimecode {
            episode,
            sec,
            duration_sec: eff_dur,
            updated_at: norm_ts,
        },
    );
    if let Ok(json) = serde_json::to_string(&map) {
        let _ = fs::write(playback_timecodes_path(), json.as_bytes());
    }
}

pub fn sync_local_playback_timecodes_from_entries(entries: &[WatchedEntry]) {
    if entries.is_empty() {
        return;
    }
    let mut map = load_local_playback_timecodes_map();
    let mut changed = false;
    for e in entries {
        if e.current_episode == 0 {
            continue;
        }
        let sec = e.effective_position_sec();
        let entry_ts = e.effective_updated_at();
        let primary_key = playback_timecode_key(e.id, e.source, e.shikimori_id, &e.title);
        let title_key = format!("t:{}", normalize_title_key(&e.title));
        for key in [primary_key, title_key] {
            if key.trim().is_empty() || key == "t:" {
                continue;
            }
            let should_write = match map.get(&key) {
                None => sec > 0 || entry_ts > 0,
                Some(prev) => {
                    let prev_ts = normalize_timestamp_secs(prev.updated_at);
                    let zero_blocked = prev.sec > 0
                        && sec == 0
                        && !is_legitimate_zero_override(
                            e.current_episode,
                            &e.status,
                            &e.watched_episodes,
                            prev.episode,
                        );
                    if zero_blocked {
                        false
                    } else if entry_ts > prev_ts {
                        true
                    } else if entry_ts == prev_ts {
                        e.current_episode > prev.episode
                            || (e.current_episode == prev.episode && sec > prev.sec)
                    } else {
                        prev.sec == 0 && sec > 0
                    }
                }
            };
            if should_write {
                let eff_dur = if e.duration_sec > 0 {
                    e.duration_sec
                } else {
                    map.get(&key).map(|p| p.duration_sec).unwrap_or(0)
                };
                map.insert(
                    key,
                    LocalPlaybackTimecode {
                        episode: e.current_episode,
                        sec,
                        duration_sec: eff_dur,
                        updated_at: entry_ts,
                    },
                );
                changed = true;
            }
        }
    }
    if changed {
        if let Ok(json) = serde_json::to_string(&map) {
            let _ = fs::write(playback_timecodes_path(), json.as_bytes());
        }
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
        let existing_pos = e.effective_position_sec();
        let existing_ts = e.effective_updated_at();
        let local_ts = normalize_timestamp_secs(local.updated_at);
        if existing_pos > 0 && local.sec == 0 {
            continue;
        }
        let should_apply = if local_ts > existing_ts {
            true
        } else if local_ts == existing_ts {
            local.episode > e.current_episode
                || (local.episode == e.current_episode && local.sec > existing_pos)
        } else {
            existing_pos == 0
                && local.sec > 0
                && !is_legitimate_zero_override(
                    e.current_episode,
                    &e.status,
                    &e.watched_episodes,
                    local.episode,
                )
        };
        if should_apply {
            e.current_episode = local.episode;
            e.timestamp_sec = local.sec;
            e.last_position_sec = local.sec;
            if local.duration_sec > 0 {
                e.duration_sec = local.duration_sec;
            }
            e.last_watched_at = e.last_watched_at.max(local_ts);
            e.updated_at = e.effective_updated_at().max(local_ts);
        }
    }
}

pub fn clear_local_playback_timecodes() {
    let _ = fs::remove_file(playback_timecodes_path());
}

pub const PLAYER_SOURCE_KODIK: &str = "kodik";
pub const PLAYER_SOURCE_ANILIBRIA: &str = "anilibria";

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
pub struct LocalPlayerSource {
    #[serde(default)]
    pub source: String,
    #[serde(default)]
    pub preferred_dub: String,
    #[serde(default)]
    pub translation_id: String,
    #[serde(default)]
    pub updated_at: u64,
}

fn player_sources_path() -> PathBuf {
    data_dir().join(PLAYER_SOURCES_JSON)
}

pub fn normalize_player_source(raw: &str) -> Option<&'static str> {
    match raw.trim().to_lowercase().as_str() {
        "kodik" => Some(PLAYER_SOURCE_KODIK),
        "anilibria" | "aniliberty" | "al" => Some(PLAYER_SOURCE_ANILIBRIA),
        _ => None,
    }
}

pub fn is_anilibria_dub_label(dub: &str) -> bool {
    let p = dub.trim().to_lowercase();
    !p.is_empty() && (p.contains("anilibria") || p.contains("aniliberty")) && !p.contains("kodik")
}

pub fn is_generic_kodik_dub_label(dub: &str) -> bool {
    let p = dub.trim().to_lowercase();
    p.is_empty() || p == "kodik" || p == "kodik (все озвучки)"
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LocalPlayerSourceMatch {
    pub entry: LocalPlayerSource,
    pub matched_key: String,
}

fn player_source_key_priority(key: &str) -> u8 {
    if key.starts_with("sh:") {
        0
    } else if key.starts_with("t:") {
        2
    } else {
        1
    }
}

pub fn prioritize_player_source_keys<S: AsRef<str>>(raw_keys: &[S]) -> Vec<String> {
    let mut sh_keys: Vec<String> = Vec::new();
    let mut id_keys: Vec<String> = Vec::new();
    let mut title_keys: Vec<String> = Vec::new();

    for raw in raw_keys {
        let k = raw.as_ref().trim();
        if k.is_empty() || k == "sh:" || k == "t:" {
            continue;
        }
        let target = match player_source_key_priority(k) {
            0 => &mut sh_keys,
            1 => &mut id_keys,
            _ => &mut title_keys,
        };
        if !target.iter().any(|existing| existing == k) {
            target.push(k.to_string());
        }
    }

    let mut out = Vec::with_capacity(sh_keys.len() + id_keys.len() + title_keys.len());
    out.extend(sh_keys);
    out.extend(id_keys);
    out.extend(title_keys);
    out
}

pub fn player_source_keys(
    id: u64,
    source: crate::models::AnimeSource,
    shikimori_id: Option<u64>,
    title: &str,
) -> Vec<String> {
    let mut keys = Vec::with_capacity(3);
    let sh = shikimori_id.filter(|&v| v > 0).or_else(|| {
        if source == crate::models::AnimeSource::Shikimori && id > 0 {
            Some(id)
        } else {
            None
        }
    });
    if let Some(sh_id) = sh {
        keys.push(format!("sh:{sh_id}"));
    }
    if id > 0 {
        let src = match source {
            crate::models::AnimeSource::Shikimori => "Shikimori",
            crate::models::AnimeSource::AniLiberty => "AniLiberty",
        };
        let id_key = format!("{src}:{id}");
        if !keys.contains(&id_key) {
            keys.push(id_key);
        }
    }
    let norm_title = normalize_title_key(title);
    if !norm_title.is_empty() {
        let title_key = format!("t:{norm_title}");
        if !keys.contains(&title_key) {
            keys.push(title_key);
        }
    }
    prioritize_player_source_keys(&keys)
}

fn load_local_player_sources_map() -> HashMap<String, LocalPlayerSource> {
    fs::read_to_string(player_sources_path())
        .ok()
        .and_then(|raw| serde_json::from_str::<HashMap<String, LocalPlayerSource>>(&raw).ok())
        .unwrap_or_default()
}

pub fn save_local_player_source(
    keys: &[String],
    player_source: &str,
    preferred_dub: &str,
    translation_id: &str,
    updated_at: u64,
) {
    let Some(norm_src) = normalize_player_source(player_source) else {
        return;
    };
    let ordered_keys = prioritize_player_source_keys(keys);
    if ordered_keys.is_empty() {
        return;
    }
    let clean_dub = if norm_src == PLAYER_SOURCE_KODIK {
        if is_generic_kodik_dub_label(preferred_dub) {
            String::new()
        } else {
            preferred_dub.trim().to_string()
        }
    } else {
        preferred_dub.trim().to_string()
    };
    let clean_tr_id = if norm_src == PLAYER_SOURCE_KODIK {
        translation_id.trim().to_string()
    } else {
        String::new()
    };
    let entry = LocalPlayerSource {
        source: norm_src.to_string(),
        preferred_dub: clean_dub,
        translation_id: clean_tr_id,
        updated_at,
    };
    let mut map = load_local_player_sources_map();
    for k in ordered_keys {
        map.insert(k, entry.clone());
    }
    if let Ok(json) = serde_json::to_string(&map) {
        let _ = fs::write(player_sources_path(), json.as_bytes());
    }
}

pub fn load_best_local_player_source_with_key(keys: &[String]) -> Option<LocalPlayerSourceMatch> {
    let ordered_keys = prioritize_player_source_keys(keys);
    if ordered_keys.is_empty() {
        return None;
    }
    let map = load_local_player_sources_map();
    if map.is_empty() {
        return None;
    }
    let mut best: Option<LocalPlayerSourceMatch> = None;
    for k in ordered_keys {
        let Some(raw) = map.get(&k) else {
            continue;
        };
        let Some(norm_src) = normalize_player_source(&raw.source) else {
            continue;
        };
        let candidate = LocalPlayerSource {
            source: norm_src.to_string(),
            preferred_dub: raw.preferred_dub.trim().to_string(),
            translation_id: raw.translation_id.trim().to_string(),
            updated_at: raw.updated_at,
        };
        let replace = match &best {
            None => true,
            Some(cur_match) => {
                let cur = &cur_match.entry;
                if candidate.updated_at != cur.updated_at {
                    candidate.updated_at > cur.updated_at
                } else if candidate.source == cur.source {
                    (!candidate.translation_id.is_empty() && cur.translation_id.is_empty())
                        || (!candidate.preferred_dub.is_empty() && cur.preferred_dub.is_empty())
                } else {
                    false
                }
            }
        };
        if replace {
            best = Some(LocalPlayerSourceMatch {
                entry: candidate,
                matched_key: k,
            });
        }
    }
    best
}

pub fn load_best_local_player_source(keys: &[String]) -> Option<LocalPlayerSource> {
    load_best_local_player_source_with_key(keys).map(|m| m.entry)
}

pub fn sync_local_player_sources_from_entries(entries: &[WatchedEntry]) {
    if entries.is_empty() {
        return;
    }
    let mut map = load_local_player_sources_map();
    let mut changed = false;
    for e in entries {
        let explicit_src = normalize_player_source(&e.player_source);
        let raw_dub = e.preferred_dub.trim();
        let raw_tr_id = e.translation_id.trim();
        let norm_src = match explicit_src {
            Some(s) => s,
            None if !raw_tr_id.is_empty() => PLAYER_SOURCE_KODIK,
            None if !raw_dub.is_empty() && !is_generic_kodik_dub_label(raw_dub) => {
                if is_anilibria_dub_label(raw_dub) {
                    PLAYER_SOURCE_ANILIBRIA
                } else {
                    PLAYER_SOURCE_KODIK
                }
            }
            None => continue,
        };
        let clean_dub = if norm_src == PLAYER_SOURCE_KODIK {
            if is_generic_kodik_dub_label(raw_dub) {
                String::new()
            } else {
                raw_dub.to_string()
            }
        } else {
            raw_dub.to_string()
        };
        let clean_tr_id = if norm_src == PLAYER_SOURCE_KODIK {
            raw_tr_id.to_string()
        } else {
            String::new()
        };
        if explicit_src.is_none() && clean_dub.is_empty() && clean_tr_id.is_empty() {
            continue;
        }
        let mut raw_keys = player_source_keys(e.id, e.source, e.shikimori_id, &e.title);
        if let Some(eng) = e.english_title.as_deref() {
            let norm_eng = normalize_title_key(eng);
            if !norm_eng.is_empty() {
                raw_keys.push(format!("t:{norm_eng}"));
            }
        }
        let ordered_keys = prioritize_player_source_keys(&raw_keys);
        if ordered_keys.is_empty() {
            continue;
        }
        let entry_ts = e.effective_updated_at();
        for key in ordered_keys {
            let next = match map.get(&key) {
                None => Some(LocalPlayerSource {
                    source: norm_src.to_string(),
                    preferred_dub: clean_dub.clone(),
                    translation_id: clean_tr_id.clone(),
                    updated_at: entry_ts,
                }),
                Some(prev) => {
                    let prev_ts = normalize_timestamp_secs(prev.updated_at);
                    if entry_ts > prev_ts {
                        let same_src_and_dub = prev.source == norm_src
                            && (clean_dub.is_empty()
                                || prev.preferred_dub.trim().eq_ignore_ascii_case(&clean_dub));
                        let merged_dub = if !clean_dub.is_empty() {
                            clean_dub.clone()
                        } else if prev.source == norm_src && clean_tr_id.is_empty() {
                            prev.preferred_dub.clone()
                        } else {
                            String::new()
                        };
                        let merged_tr = if norm_src == PLAYER_SOURCE_KODIK {
                            if !clean_tr_id.is_empty() {
                                clean_tr_id.clone()
                            } else if same_src_and_dub {
                                prev.translation_id.clone()
                            } else {
                                String::new()
                            }
                        } else {
                            String::new()
                        };
                        let cand = LocalPlayerSource {
                            source: norm_src.to_string(),
                            preferred_dub: merged_dub,
                            translation_id: merged_tr,
                            updated_at: entry_ts,
                        };
                        if &cand != prev { Some(cand) } else { None }
                    } else if entry_ts == prev_ts && prev.source == norm_src {
                        let merged_dub = if !clean_dub.is_empty() {
                            clean_dub.clone()
                        } else {
                            prev.preferred_dub.clone()
                        };
                        let merged_tr = if norm_src == PLAYER_SOURCE_KODIK {
                            if !clean_tr_id.is_empty() {
                                clean_tr_id.clone()
                            } else {
                                prev.translation_id.clone()
                            }
                        } else {
                            String::new()
                        };
                        if merged_dub != prev.preferred_dub || merged_tr != prev.translation_id {
                            Some(LocalPlayerSource {
                                source: norm_src.to_string(),
                                preferred_dub: merged_dub,
                                translation_id: merged_tr,
                                updated_at: entry_ts,
                            })
                        } else {
                            None
                        }
                    } else {
                        None
                    }
                }
            };
            if let Some(entry_val) = next {
                map.insert(key, entry_val);
                changed = true;
            }
        }
    }
    if changed {
        if let Ok(json) = serde_json::to_string(&map) {
            let _ = fs::write(player_sources_path(), json.as_bytes());
        }
    }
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

pub fn apply_local_player_sources(entries: &mut [WatchedEntry]) {
    if entries.is_empty() {
        return;
    }
    let map = load_local_player_sources_map();
    if map.is_empty() {
        return;
    }
    for e in entries.iter_mut() {
        let mut raw_keys = player_source_keys(e.id, e.source, e.shikimori_id, &e.title);
        if let Some(eng) = e.english_title.as_deref() {
            let norm_eng = normalize_title_key(eng);
            if !norm_eng.is_empty() {
                raw_keys.push(format!("t:{norm_eng}"));
            }
        }
        let ordered_keys = prioritize_player_source_keys(&raw_keys);
        let mut best: Option<LocalPlayerSource> = None;
        for k in ordered_keys {
            let Some(raw) = map.get(&k) else {
                continue;
            };
            let Some(norm_src) = normalize_player_source(&raw.source) else {
                continue;
            };
            let cand = LocalPlayerSource {
                source: norm_src.to_string(),
                preferred_dub: raw.preferred_dub.trim().to_string(),
                translation_id: raw.translation_id.trim().to_string(),
                updated_at: normalize_timestamp_secs(raw.updated_at),
            };
            let replace = match &best {
                None => true,
                Some(cur) => {
                    if cand.updated_at != cur.updated_at {
                        cand.updated_at > cur.updated_at
                    } else if cand.source == cur.source {
                        (!cand.translation_id.is_empty() && cur.translation_id.is_empty())
                            || (!cand.preferred_dub.is_empty() && cur.preferred_dub.is_empty())
                    } else {
                        false
                    }
                }
            };
            if replace {
                best = Some(cand);
            }
        }
        let Some(local) = best else {
            continue;
        };
        let entry_ts = e.effective_updated_at();
        let entry_has_real_dub =
            !e.preferred_dub.trim().is_empty() && !is_generic_kodik_dub_label(&e.preferred_dub);
        let local_has_real_dub = !local.preferred_dub.is_empty()
            && !is_generic_kodik_dub_label(&local.preferred_dub);
        let should_apply = local.updated_at > entry_ts
            || (local.updated_at == entry_ts
                && local.source == PLAYER_SOURCE_KODIK
                && ((!entry_has_real_dub && local_has_real_dub)
                    || (e.translation_id.trim().is_empty() && !local.translation_id.is_empty())));
        if should_apply {
            e.player_source = local.source;
            if local_has_real_dub || e.player_source == PLAYER_SOURCE_ANILIBRIA {
                e.preferred_dub = local.preferred_dub;
            }
            if e.player_source == PLAYER_SOURCE_KODIK {
                if !local.translation_id.is_empty() {
                    e.translation_id = local.translation_id;
                }
            } else {
                e.translation_id.clear();
            }
            if local.updated_at > entry_ts {
                e.updated_at = local.updated_at;
            }
        }
    }
}

pub fn load_watched() -> Vec<WatchedEntry> {
    if let Ok(raw) = fs::read_to_string(cache_path()) {
        if let Ok(entries) = serde_json::from_str::<Vec<WatchedEntry>>(&raw) {
            let mut list = sanitize_and_dedup_watched(entries);
            apply_local_playback_timecodes(&mut list);
            apply_local_player_sources(&mut list);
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

pub fn is_legitimate_zero_override(
    newer_ep: u32,
    newer_status: &str,
    newer_watched_episodes: &[u32],
    older_ep: u32,
) -> bool {
    let norm_status = normalize_status(newer_status);
    (newer_ep > older_ep
        && (newer_watched_episodes.contains(&older_ep) || norm_status == STATUS_WATCHED))
        || (norm_status == STATUS_WATCHED && newer_ep > 0 && newer_ep >= older_ep)
}

fn fill_missing_metadata(target: &mut WatchedEntry, other: &WatchedEntry) {
    if target.id == 0 && other.id > 0 {
        target.id = other.id;
        target.source = other.source;
    }
    if target.shikimori_id.filter(|&id| id > 0).is_none()
        && other.shikimori_id.filter(|&id| id > 0).is_some()
    {
        target.shikimori_id = other.shikimori_id;
    }
    if target
        .english_title
        .as_deref()
        .unwrap_or("")
        .trim()
        .is_empty()
        && other
            .english_title
            .as_deref()
            .map(str::trim)
            .is_some_and(|s| !s.is_empty())
    {
        target.english_title = other.english_title.clone();
    }
    if target.year.is_none() {
        target.year = other.year;
    }
    if target.release_type.is_none() {
        target.release_type = other.release_type.clone();
    }
    if target.episodes_total.is_none() {
        target.episodes_total = other.episodes_total;
    }
    if target.age_rating.is_none() {
        target.age_rating = other.age_rating.clone();
    }
    target.description = None;
    if target.poster_url.as_deref().unwrap_or("").trim().is_empty()
        && other
            .poster_url
            .as_deref()
            .map(str::trim)
            .is_some_and(|s| !s.is_empty())
    {
        target.poster_url = other.poster_url.clone();
    }
    if target.thumb_url.as_deref().unwrap_or("").trim().is_empty()
        && other
            .thumb_url
            .as_deref()
            .map(str::trim)
            .is_some_and(|s| !s.is_empty())
    {
        target.thumb_url = other.thumb_url.clone();
    }
    if target.genres.is_empty() && !other.genres.is_empty() {
        target.genres = other.genres.clone();
    }
    if target.duration_sec == 0 && other.duration_sec > 0 {
        target.duration_sec = other.duration_sec;
    }
    if target.rating.is_none() && other.rating.is_some() {
        target.rating = other.rating;
    }
    if target.note.trim().is_empty() && !other.note.trim().is_empty() {
        target.note = other.note.clone();
    }
    if target.player_source.trim().is_empty() && !other.player_source.trim().is_empty() {
        target.player_source = other.player_source.clone();
    }
    if target.preferred_dub.trim().is_empty() && !other.preferred_dub.trim().is_empty() {
        target.preferred_dub = other.preferred_dub.clone();
    }
    if normalize_player_source(&target.player_source) == Some(PLAYER_SOURCE_ANILIBRIA) {
        target.translation_id.clear();
    } else if target.translation_id.trim().is_empty() && !other.translation_id.trim().is_empty() {
        let same_dub = target.preferred_dub.trim().is_empty()
            || target
                .preferred_dub
                .trim()
                .eq_ignore_ascii_case(other.preferred_dub.trim());
        if same_dub {
            target.translation_id = other.translation_id.clone();
        }
    }
    target.total_episodes = target.total_episodes.max(other.total_episodes);
    target.known_released_episodes = target
        .known_released_episodes
        .max(other.known_released_episodes);
    target.has_new_episode = target.has_new_episode || other.has_new_episode;
    if !other.watched_episodes.is_empty() {
        for &ep in &other.watched_episodes {
            if ep > 0 && !target.watched_episodes.contains(&ep) {
                target.watched_episodes.push(ep);
            }
        }
        target.watched_episodes.sort_unstable();
    }
}

fn merge_watched_entry(target: &mut WatchedEntry, dup: WatchedEntry) {
    let target_ts = target.effective_updated_at();
    let dup_ts = dup.effective_updated_at();
    let target_pos = target.effective_position_sec();
    let dup_pos = dup.effective_position_sec();

    if dup_ts > target_ts {
        // dup is strictly newer by updated_at
        let zero_blocked = dup_pos == 0
            && target_pos > 0
            && !is_legitimate_zero_override(
                dup.current_episode,
                &dup.status,
                &dup.watched_episodes,
                target.current_episode,
            );
        if !zero_blocked && (dup.current_episode > 0 || dup_pos > 0) {
            target.current_episode = dup.current_episode;
            target.timestamp_sec = dup_pos;
            target.last_position_sec = dup_pos;
            if dup.duration_sec > 0 {
                target.duration_sec = dup.duration_sec;
            }
        }
        target.status = normalize_status(&dup.status);
        if dup.rating.is_some() {
            target.rating = dup.rating;
        }
        if !dup.note.trim().is_empty() {
            target.note = dup.note.clone();
        }
        let prev_dub = target.preferred_dub.clone();
        if !dup.player_source.trim().is_empty() {
            target.player_source = dup.player_source.clone();
        }
        if !dup.preferred_dub.trim().is_empty() {
            target.preferred_dub = dup.preferred_dub.clone();
        }
        if normalize_player_source(&dup.player_source) == Some(PLAYER_SOURCE_ANILIBRIA) {
            target.translation_id.clear();
        } else if !dup.translation_id.trim().is_empty() {
            target.translation_id = dup.translation_id.clone();
        } else if !dup.preferred_dub.trim().is_empty()
            && !dup.preferred_dub.trim().eq_ignore_ascii_case(prev_dub.trim())
        {
            target.translation_id.clear();
        }
        target.last_watched_at = target.last_watched_at.max(dup.last_watched_at);
        target.updated_at = dup_ts;
    } else if target_ts > dup_ts {
        // target is strictly newer: never overwrite with older record, only rescue non-zero timecode
        let rescue_zero = target_pos == 0
            && dup_pos > 0
            && !is_legitimate_zero_override(
                target.current_episode,
                &target.status,
                &target.watched_episodes,
                dup.current_episode,
            );
        if rescue_zero {
            target.current_episode = dup.current_episode;
            target.timestamp_sec = dup_pos;
            target.last_position_sec = dup_pos;
            if dup.duration_sec > 0 {
                target.duration_sec = dup.duration_sec;
            }
        }
        target.last_watched_at = target.last_watched_at.max(dup.last_watched_at);
        target.updated_at = target_ts;
    } else {
        // Equal timestamps (including legacy 0 == 0)
        if target.status == STATUS_WATCHED && dup.status != STATUS_WATCHED {
            target.status = normalize_status(&dup.status);
        }
        if dup.current_episode > target.current_episode {
            if dup_pos > 0
                || target_pos == 0
                || is_legitimate_zero_override(
                    dup.current_episode,
                    &dup.status,
                    &dup.watched_episodes,
                    target.current_episode,
                )
            {
                target.current_episode = dup.current_episode;
                target.timestamp_sec = dup_pos;
                target.last_position_sec = dup_pos;
                if dup.duration_sec > 0 {
                    target.duration_sec = dup.duration_sec;
                }
            }
        } else if dup.current_episode == target.current_episode && dup_pos > target_pos {
            target.timestamp_sec = dup_pos;
            target.last_position_sec = dup_pos;
            if dup.duration_sec > 0 {
                target.duration_sec = dup.duration_sec;
            }
        } else if target_pos == 0
            && dup_pos > 0
            && !is_legitimate_zero_override(
                target.current_episode,
                &target.status,
                &target.watched_episodes,
                dup.current_episode,
            )
        {
            target.current_episode = dup.current_episode;
            target.timestamp_sec = dup_pos;
            target.last_position_sec = dup_pos;
            if dup.duration_sec > 0 {
                target.duration_sec = dup.duration_sec;
            }
        }
    }

    fill_missing_metadata(target, &dup);

    let eff_pos = target.effective_position_sec();
    target.timestamp_sec = eff_pos;
    target.last_position_sec = eff_pos;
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
        let eff_pos = entry.effective_position_sec();
        entry.timestamp_sec = eff_pos;
        entry.last_position_sec = eff_pos;
        let eff_ts = entry.effective_updated_at();
        if entry.updated_at == 0 && eff_ts > 0 {
            entry.updated_at = eff_ts;
        }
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

#[derive(Debug, Clone)]
pub struct SyncMergeResult {
    pub entries: Vec<WatchedEntry>,
    pub merged_updated_at: u64,
    pub local_changed: bool,
    pub cloud_needs_push: bool,
    pub logs: Vec<String>,
}

fn watched_entry_key(entry: &WatchedEntry) -> (Option<u64>, String) {
    let sh_id = entry.shikimori_id.filter(|&id| id > 0).or_else(|| {
        if entry.source == crate::models::AnimeSource::Shikimori && entry.id > 0 {
            Some(entry.id)
        } else {
            None
        }
    });
    (sh_id, normalize_title_key(&entry.title))
}

fn entries_core_equal(a: &WatchedEntry, b: &WatchedEntry) -> bool {
    a.status == b.status
        && a.current_episode == b.current_episode
        && a.effective_position_sec() == b.effective_position_sec()
        && a.duration_sec == b.duration_sec
        && a.rating == b.rating
        && a.note == b.note
        && a.preferred_dub == b.preferred_dub
        && a.player_source == b.player_source
        && a.translation_id == b.translation_id
        && a.watched_episodes == b.watched_episodes
        && a.effective_updated_at() == b.effective_updated_at()
}

fn lists_core_equal(a: &[WatchedEntry], b: &[WatchedEntry]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut b_by_sh: HashMap<u64, usize> = HashMap::new();
    let mut b_by_title: HashMap<String, usize> = HashMap::new();
    for (idx, item) in b.iter().enumerate() {
        let (sh, tk) = watched_entry_key(item);
        if let Some(id) = sh {
            b_by_sh.insert(id, idx);
        }
        b_by_title.insert(tk, idx);
    }
    for item in a {
        let (sh, tk) = watched_entry_key(item);
        let b_idx = sh
            .and_then(|id| b_by_sh.get(&id).copied())
            .or_else(|| b_by_title.get(&tk).copied());
        let Some(idx) = b_idx else {
            return false;
        };
        if !entries_core_equal(item, &b[idx]) {
            return false;
        }
    }
    true
}

fn merge_sync_pair(
    op: &str,
    local: &WatchedEntry,
    cloud: &WatchedEntry,
    local_snap_ts: u64,
    cloud_snap_ts: u64,
) -> (WatchedEntry, Option<String>) {
    let l_raw_ts = local.effective_updated_at();
    let c_raw_ts = cloud.effective_updated_at();
    let l_ts = if l_raw_ts == 0 && c_raw_ts == 0 {
        local_snap_ts
    } else {
        l_raw_ts
    };
    let c_ts = if l_raw_ts == 0 && c_raw_ts == 0 {
        cloud_snap_ts
    } else {
        c_raw_ts
    };

    let l_ep = local.current_episode;
    let c_ep = cloud.current_episode;
    let l_sec = local.effective_position_sec();
    let c_sec = cloud.effective_position_sec();

    let (mut merged, chosen_label) = if c_ts > l_ts {
        let zero_blocked = c_sec == 0
            && l_sec > 0
            && !is_legitimate_zero_override(c_ep, &cloud.status, &cloud.watched_episodes, l_ep);
        let mut base = cloud.clone();
        fill_missing_metadata(&mut base, local);
        if zero_blocked {
            base.current_episode = l_ep;
            base.timestamp_sec = l_sec;
            base.last_position_sec = l_sec;
            if local.duration_sec > 0 {
                base.duration_sec = local.duration_sec;
            }
            base.last_watched_at = local.last_watched_at.max(cloud.last_watched_at);
            base.updated_at = c_ts.max(l_ts);
            (base, "local(zero_guard)")
        } else {
            base.last_watched_at = local.last_watched_at.max(cloud.last_watched_at);
            base.updated_at = c_ts.max(l_ts);
            (base, "cloud(newer)")
        }
    } else if l_ts > c_ts {
        let zero_blocked = l_sec == 0
            && c_sec > 0
            && !is_legitimate_zero_override(l_ep, &local.status, &local.watched_episodes, c_ep);
        let mut base = local.clone();
        fill_missing_metadata(&mut base, cloud);
        if zero_blocked {
            base.current_episode = c_ep;
            base.timestamp_sec = c_sec;
            base.last_position_sec = c_sec;
            if cloud.duration_sec > 0 {
                base.duration_sec = cloud.duration_sec;
            }
            base.last_watched_at = local.last_watched_at.max(cloud.last_watched_at);
            base.updated_at = l_ts.max(c_ts);
            (base, "cloud(zero_guard)")
        } else {
            base.last_watched_at = local.last_watched_at.max(cloud.last_watched_at);
            base.updated_at = l_ts.max(c_ts);
            (base, "local(newer)")
        }
    } else {
        // Equal updated_at: prefer non-zero timecode / further progress
        let pick_cloud = if c_sec > 0 && l_sec == 0 && !is_legitimate_zero_override(l_ep, &local.status, &local.watched_episodes, c_ep) {
            true
        } else if l_sec > 0 && c_sec == 0 && !is_legitimate_zero_override(c_ep, &cloud.status, &cloud.watched_episodes, l_ep) {
            false
        } else if c_ep != l_ep {
            c_ep > l_ep
        } else if c_sec != l_sec {
            c_sec > l_sec
        } else {
            cloud_snap_ts > local_snap_ts
        };
        if pick_cloud {
            let mut base = cloud.clone();
            fill_missing_metadata(&mut base, local);
            base.last_watched_at = local.last_watched_at.max(cloud.last_watched_at);
            base.updated_at = c_ts.max(l_ts);
            (base, "cloud(tie)")
        } else {
            let mut base = local.clone();
            fill_missing_metadata(&mut base, cloud);
            base.last_watched_at = local.last_watched_at.max(cloud.last_watched_at);
            base.updated_at = l_ts.max(c_ts);
            (base, "local(tie)")
        }
    };

    let eff_pos = merged.effective_position_sec();
    merged.timestamp_sec = eff_pos;
    merged.last_position_sec = eff_pos;

    let differs = l_ep != c_ep || l_sec != c_sec || l_ts != c_ts || local.status != cloud.status;
    let log = if differs {
        Some(format!(
            "[LainySync] merge op={op} title=\"{}\" local=(ep={l_ep}, sec={l_sec}, updated_at={l_ts}) cloud=(ep={c_ep}, sec={c_sec}, updated_at={c_ts}) -> chosen={chosen_label} (ep={}, sec={}, updated_at={})",
            merged.title,
            merged.current_episode,
            merged.effective_position_sec(),
            merged.effective_updated_at()
        ))
    } else {
        None
    };

    (merged, log)
}

/// Deterministic two-way merge for Firebase `watched_json` sync (pull, push, auto-sync, login).
/// Newer record by `updated_at` wins, and a non-zero timecode (`sec > 0`) is never overwritten
/// by an older or zero (`0`) record from another device.
pub fn merge_watched_for_sync(
    op: &str,
    local_entries: &[WatchedEntry],
    local_updated_at: u64,
    local_is_dirty: bool,
    cloud_entries: &[WatchedEntry],
    cloud_updated_at: u64,
) -> SyncMergeResult {
    let local_clean = sanitize_and_dedup_watched(local_entries.to_vec());
    let cloud_clean = sanitize_and_dedup_watched(cloud_entries.to_vec());
    let local_snap_ts = normalize_timestamp_secs(local_updated_at);
    let cloud_snap_ts = normalize_timestamp_secs(cloud_updated_at);

    let mut cloud_by_sh: HashMap<u64, usize> = HashMap::new();
    let mut cloud_by_title: HashMap<String, usize> = HashMap::new();
    for (idx, c) in cloud_clean.iter().enumerate() {
        let (sh, tk) = watched_entry_key(c);
        if let Some(id) = sh {
            cloud_by_sh.insert(id, idx);
        }
        cloud_by_title.insert(tk, idx);
    }

    let mut matched_cloud = vec![false; cloud_clean.len()];
    let mut merged: Vec<WatchedEntry> = Vec::with_capacity(local_clean.len().max(cloud_clean.len()));
    let mut logs: Vec<String> = Vec::new();

    for l in &local_clean {
        let (sh, tk) = watched_entry_key(l);
        let c_idx = sh
            .and_then(|id| cloud_by_sh.get(&id).copied())
            .or_else(|| cloud_by_title.get(&tk).copied());
        if let Some(idx) = c_idx {
            matched_cloud[idx] = true;
            let (entry, log) = merge_sync_pair(op, l, &cloud_clean[idx], local_snap_ts, cloud_snap_ts);
            if let Some(line) = log {
                logs.push(line);
            }
            merged.push(entry);
        } else {
            let l_ts = l.effective_updated_at();
            let keep_local_only = local_is_dirty
                || cloud_snap_ts == 0
                || local_snap_ts >= cloud_snap_ts
                || l_ts > cloud_snap_ts
                || (l.effective_position_sec() > 0 && l_ts >= cloud_snap_ts);
            if keep_local_only {
                logs.push(format!(
                    "[LainySync] merge op={op} title=\"{}\" local=(ep={}, sec={}, updated_at={}) cloud=none -> chosen=local_only",
                    l.title,
                    l.current_episode,
                    l.effective_position_sec(),
                    l_ts
                ));
                merged.push(l.clone());
            } else {
                logs.push(format!(
                    "[LainySync] merge op={op} title=\"{}\" local=(ep={}, sec={}, updated_at={}) cloud=deleted(updated_at={}) -> chosen=cloud_deleted",
                    l.title,
                    l.current_episode,
                    l.effective_position_sec(),
                    l_ts,
                    cloud_snap_ts
                ));
            }
        }
    }

    for (idx, c) in cloud_clean.iter().enumerate() {
        if matched_cloud[idx] {
            continue;
        }
        let c_ts = c.effective_updated_at();
        let keep_cloud_only = local_clean.is_empty()
            || local_snap_ts == 0
            || cloud_snap_ts >= local_snap_ts
            || c_ts > local_snap_ts;
        if keep_cloud_only {
            logs.push(format!(
                "[LainySync] merge op={op} title=\"{}\" local=none cloud=(ep={}, sec={}, updated_at={}) -> chosen=cloud_only",
                c.title,
                c.current_episode,
                c.effective_position_sec(),
                c_ts
            ));
            merged.push(c.clone());
        } else {
            logs.push(format!(
                "[LainySync] merge op={op} title=\"{}\" local=deleted(updated_at={}) cloud=(ep={}, sec={}, updated_at={}) -> chosen=local_deleted",
                c.title,
                local_snap_ts,
                c.current_episode,
                c.effective_position_sec(),
                c_ts
            ));
        }
    }

    let merged = sanitize_and_dedup_watched(merged);
    let local_changed = !lists_core_equal(&local_clean, &merged);
    let cloud_differs = !lists_core_equal(&cloud_clean, &merged);
    let max_entry_ts = merged
        .iter()
        .map(|e| e.effective_updated_at())
        .max()
        .unwrap_or(0);
    let mut merged_updated_at = local_snap_ts.max(cloud_snap_ts).max(max_entry_ts);
    let cloud_needs_push = cloud_differs || (local_is_dirty && merged_updated_at > cloud_snap_ts);
    if cloud_needs_push && merged_updated_at <= cloud_snap_ts {
        let now_ts = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0);
        merged_updated_at = now_ts.max(cloud_snap_ts.saturating_add(1));
    }

    logs.push(format!(
        "[LainySync] sync op={op} local=(items={}, updated_at={}) cloud=(items={}, updated_at={}) -> merged=(items={}, updated_at={}, local_changed={}, cloud_needs_push={})",
        local_clean.len(),
        local_snap_ts,
        cloud_clean.len(),
        cloud_snap_ts,
        merged.len(),
        merged_updated_at,
        local_changed,
        cloud_needs_push
    ));

    SyncMergeResult {
        entries: merged,
        merged_updated_at,
        local_changed,
        cloud_needs_push,
        logs,
    }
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

#[allow(dead_code)]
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

#[derive(Serialize)]
struct ShikimoriExportItem {
    target_title: String,
    target_id: u64,
    target_type: &'static str,
    score: u8,
    status: &'static str,
    rewatches: u32,
    episodes: u32,
    text: Option<String>,
}

pub fn export_watched_shikimori_json(
    path: &Path,
    entries: &[WatchedEntry],
) -> Result<(usize, usize), String> {
    let mut items = Vec::with_capacity(entries.len());
    let mut skipped = 0usize;
    for e in entries {
        let target_id = e.shikimori_id.filter(|&id| id > 0).or_else(|| {
            if e.source == crate::models::AnimeSource::Shikimori && e.id > 0 {
                Some(e.id)
            } else {
                None
            }
        });
        let Some(target_id) = target_id else {
            skipped += 1;
            continue;
        };
        let norm_status = normalize_status(&e.status);
        let shiki_status = match norm_status.as_str() {
            STATUS_WATCHING => "watching",
            STATUS_PLANNED => "planned",
            STATUS_DROPPED => "dropped",
            _ => "completed",
        };
        let watched_count = e.watched_episodes.len() as u32;
        let episodes = if shiki_status == "completed" {
            e.effective_total_episodes()
                .max(watched_count)
                .max(e.current_episode)
        } else {
            watched_count.max(e.current_episode)
        };
        let score = e.rating.filter(|&r| (1..=10).contains(&r)).unwrap_or(0);
        let note_trimmed = e.note.trim();
        let text = if note_trimmed.is_empty() {
            None
        } else {
            Some(note_trimmed.to_string())
        };
        items.push(ShikimoriExportItem {
            target_title: e.title.clone(),
            target_id,
            target_type: "Anime",
            score,
            status: shiki_status,
            rewatches: 0,
            episodes,
            text,
        });
    }
    let exported = items.len();
    let json = serde_json::to_string_pretty(&items)
        .map_err(|e| format!("Ошибка сериализации Shikimori JSON: {e}"))?;
    fs::write(path, json.as_bytes())
        .map_err(|e| format!("Не удалось сохранить файл для Shikimori: {e}"))?;
    Ok((exported, skipped))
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

// ===================== v2.3.0: Daily Random Anime =====================

pub const DAILY_ANIME_FREE_REROLLS: u32 = 1;
pub const DAILY_ANIME_PREMIUM_REROLLS: u32 = 10;
const DAILY_ANIME_FILE: &str = "daily_anime.json";

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct DailyAnimeState {
    #[serde(default)]
    pub date: String,
    #[serde(default)]
    pub anime: Option<AnimeRelease>,
    #[serde(default)]
    pub rerolls_used: u32,
    #[serde(default)]
    pub updated_at: u64,
}

#[derive(Debug, Clone)]
pub struct DailyAnimeMergeResult {
    pub state: DailyAnimeState,
    pub local_changed: bool,
    pub cloud_needs_push: bool,
}

pub fn is_valid_ymd(s: &str) -> bool {
    let b = s.as_bytes();
    b.len() == 10
        && b[4] == b'-'
        && b[7] == b'-'
        && b.iter()
            .enumerate()
            .all(|(i, c)| i == 4 || i == 7 || c.is_ascii_digit())
}

fn daily_anime_identity(rel: Option<&AnimeRelease>) -> Option<(u64, crate::models::AnimeSource, Option<u64>, &str)> {
    rel.map(|r| (r.id, r.source, r.effective_shikimori_id(), r.name.main.as_str()))
}

fn daily_state_sync_eq(a: &DailyAnimeState, b: &DailyAnimeState) -> bool {
    a.date == b.date
        && a.rerolls_used == b.rerolls_used
        && normalize_timestamp_secs(a.updated_at) == normalize_timestamp_secs(b.updated_at)
        && daily_anime_identity(a.anime.as_ref()) == daily_anime_identity(b.anime.as_ref())
}

pub fn merge_daily_anime_states(
    local: &DailyAnimeState,
    remote: Option<&DailyAnimeState>,
) -> DailyAnimeMergeResult {
    let mut local_norm = local.clone();
    local_norm.updated_at = normalize_timestamp_secs(local_norm.updated_at);

    let remote_valid = remote.filter(|r| is_valid_ymd(&r.date));
    let Some(r) = remote_valid else {
        let cloud_needs_push = local_norm.has_data() && is_valid_ymd(&local_norm.date);
        return DailyAnimeMergeResult {
            state: local_norm,
            local_changed: false,
            cloud_needs_push,
        };
    };

    let mut remote_norm = r.clone();
    remote_norm.updated_at = normalize_timestamp_secs(remote_norm.updated_at);

    if !is_valid_ymd(&local_norm.date) || remote_norm.date > local_norm.date {
        let local_changed = !daily_state_sync_eq(&local_norm, &remote_norm);
        return DailyAnimeMergeResult {
            state: remote_norm,
            local_changed,
            cloud_needs_push: false,
        };
    }

    if local_norm.date > remote_norm.date {
        let cloud_needs_push = local_norm.has_data();
        return DailyAnimeMergeResult {
            state: local_norm,
            local_changed: false,
            cloud_needs_push,
        };
    }

    // Same date: never allow double rerolls across devices.
    let rerolls_used = local_norm.rerolls_used.max(remote_norm.rerolls_used);
    let local_ts = local_norm.updated_at;
    let remote_ts = remote_norm.updated_at;
    let (anime, updated_at) = if remote_norm.rerolls_used > local_norm.rerolls_used {
        let a = remote_norm.anime.clone().or_else(|| local_norm.anime.clone());
        let ts = if remote_norm.anime.is_some() || local_norm.anime.is_none() {
            remote_ts
        } else {
            local_ts.max(remote_ts)
        };
        (a, ts)
    } else if local_norm.rerolls_used > remote_norm.rerolls_used {
        let a = local_norm.anime.clone().or_else(|| remote_norm.anime.clone());
        let ts = if local_norm.anime.is_some() || remote_norm.anime.is_none() {
            local_ts
        } else {
            local_ts.max(remote_ts)
        };
        (a, ts)
    } else if local_norm.anime.is_none() && remote_norm.anime.is_some() {
        (remote_norm.anime.clone(), local_ts.max(remote_ts))
    } else if local_norm.anime.is_some() && remote_norm.anime.is_none() {
        (local_norm.anime.clone(), local_ts.max(remote_ts))
    } else if remote_ts > local_ts {
        (remote_norm.anime.clone(), remote_ts)
    } else {
        (local_norm.anime.clone(), local_ts)
    };

    let merged = DailyAnimeState {
        date: local_norm.date.clone(),
        anime,
        rerolls_used,
        updated_at,
    };
    let local_changed = !daily_state_sync_eq(&local_norm, &merged);
    let cloud_needs_push = merged.has_data() && !daily_state_sync_eq(&remote_norm, &merged);
    DailyAnimeMergeResult {
        state: merged,
        local_changed,
        cloud_needs_push,
    }
}

impl DailyAnimeState {
    pub fn has_data(&self) -> bool {
        self.anime.is_some() || self.rerolls_used > 0
    }

    pub fn max_rerolls(is_subscribed: bool) -> u32 {
        if is_subscribed {
            DAILY_ANIME_PREMIUM_REROLLS
        } else {
            DAILY_ANIME_FREE_REROLLS
        }
    }

    pub fn remaining_rerolls(&self, is_subscribed: bool) -> u32 {
        Self::max_rerolls(is_subscribed).saturating_sub(self.rerolls_used)
    }

    pub fn normalize_for_date(&mut self, today: &str) -> bool {
        if !is_valid_ymd(&self.date) || self.date.as_str() < today {
            self.date = today.to_string();
            self.anime = None;
            self.rerolls_used = 0;
            self.updated_at = 0;
            true
        } else {
            false
        }
    }
}

#[cfg(target_os = "windows")]
pub fn local_date_and_hms() -> (String, u32, u32, u32) {
    #[repr(C)]
    struct SystemTimeWin {
        w_year: u16,
        w_month: u16,
        w_day_of_week: u16,
        w_day: u16,
        w_hour: u16,
        w_minute: u16,
        w_second: u16,
        w_milliseconds: u16,
    }
    #[link(name = "kernel32")]
    extern "system" {
        fn GetLocalTime(lp_system_time: *mut SystemTimeWin);
    }
    let mut st = SystemTimeWin {
        w_year: 0,
        w_month: 0,
        w_day_of_week: 0,
        w_day: 0,
        w_hour: 0,
        w_minute: 0,
        w_second: 0,
        w_milliseconds: 0,
    };
    unsafe {
        GetLocalTime(&mut st);
    }
    (
        format!("{:04}-{:02}-{:02}", st.w_year, st.w_month, st.w_day),
        st.w_hour as u32,
        st.w_minute as u32,
        st.w_second as u32,
    )
}

#[cfg(not(target_os = "windows"))]
pub fn local_date_and_hms() -> (String, u32, u32, u32) {
    let secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);
    let (year, m, d, hour, minute) = civil_ymd_from_unix(secs);
    let sec = secs.rem_euclid(60) as u32;
    (
        format!("{year:04}-{m:02}-{d:02}"),
        hour as u32,
        minute as u32,
        sec,
    )
}

pub fn seconds_until_local_midnight(hour: u32, minute: u32, second: u32) -> u32 {
    let elapsed = hour.min(23) * 3600 + minute.min(59) * 60 + second.min(59);
    86_400u32.saturating_sub(elapsed).max(1)
}

pub fn format_daily_countdown_hm(secs_until_midnight: u32) -> (u32, u32) {
    let total_mins = secs_until_midnight.div_ceil(60).min(24 * 60);
    (total_mins / 60, total_mins % 60)
}

pub fn daily_anime_cache_path() -> PathBuf {
    data_dir().join(DAILY_ANIME_FILE)
}

pub fn load_daily_anime_from_path(path: &Path) -> DailyAnimeState {
    fs::read_to_string(path)
        .ok()
        .and_then(|s| serde_json::from_str::<DailyAnimeState>(&s).ok())
        .unwrap_or_default()
}

pub fn save_daily_anime_to_path(path: &Path, state: &DailyAnimeState) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)
            .map_err(|e| format!("Не удалось создать папку данных для аниме дня: {e}"))?;
    }
    let json = serde_json::to_string_pretty(state)
        .map_err(|e| format!("Ошибка сериализации аниме дня: {e}"))?;
    let tmp = path.with_extension("json.tmp");
    fs::write(&tmp, json)
        .map_err(|e| format!("Ошибка записи временного файла аниме дня: {e}"))?;
    if path.exists() {
        let _ = fs::remove_file(path);
    }
    fs::rename(&tmp, path).map_err(|e| format!("Ошибка сохранения аниме дня: {e}"))?;
    Ok(())
}

pub fn load_daily_anime() -> DailyAnimeState {
    let path = daily_anime_cache_path();
    let mut state = load_daily_anime_from_path(&path);
    let (today, _, _, _) = local_date_and_hms();
    if state.normalize_for_date(&today) {
        let _ = save_daily_anime_to_path(&path, &state);
    }
    state
}

pub fn save_daily_anime(state: &DailyAnimeState) {
    let path = daily_anime_cache_path();
    if let Err(err) = save_daily_anime_to_path(&path, state) {
        crate::debug_log(&format!("[DailyAnime] save failed: {err}"));
    }
}

#[cfg(test)]
mod tests {
    use super::{extract_franchise_name, group_watched, parse_numbered_line, sanitize_and_dedup_watched};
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

    #[test]
    fn sync_merge_prefers_newer_updated_at_and_guards_nonzero_timecode() {
        let local = vec![WatchedEntry {
            id: 52991,
            shikimori_id: Some(52991),
            title: "Фрирен".to_string(),
            status: STATUS_WATCHING.to_string(),
            current_episode: 5,
            timestamp_sec: 720,
            last_position_sec: 720,
            last_watched_at: 1000,
            updated_at: 1000,
            ..Default::default()
        }];
        // Cloud has newer updated_at but zero timecode (e.g. accidental 00:00:00 from another device)
        let cloud_zero = vec![WatchedEntry {
            id: 52991,
            shikimori_id: Some(52991),
            title: "Фрирен".to_string(),
            status: STATUS_WATCHING.to_string(),
            current_episode: 5,
            timestamp_sec: 0,
            last_position_sec: 0,
            last_watched_at: 2000,
            updated_at: 2000,
            ..Default::default()
        }];
        let res = super::merge_watched_for_sync("test_zero_guard", &local, 1000, false, &cloud_zero, 2000);
        assert_eq!(res.entries.len(), 1);
        assert_eq!(res.entries[0].current_episode, 5);
        assert_eq!(res.entries[0].effective_position_sec(), 720);
        assert!(res.cloud_needs_push);
        assert!(res.logs.iter().any(|l| l.contains("[LainySync]") && l.contains("local(zero_guard)")));

        // Cloud has genuinely newer non-zero rewind timecode
        let cloud_newer = vec![WatchedEntry {
            id: 52991,
            shikimori_id: Some(52991),
            title: "Фрирен".to_string(),
            status: STATUS_WATCHING.to_string(),
            current_episode: 5,
            timestamp_sec: 410,
            last_position_sec: 410,
            last_watched_at: 2500,
            updated_at: 2500,
            ..Default::default()
        }];
        let res2 = super::merge_watched_for_sync("test_newer", &local, 1000, false, &cloud_newer, 2500);
        assert_eq!(res2.entries[0].effective_position_sec(), 410);
        assert!(res2.local_changed);
        assert!(!res2.cloud_needs_push);

        // Cloud has older higher episode/timecode: must NOT overwrite newer local record
        let local_newer = vec![WatchedEntry {
            id: 52991,
            shikimori_id: Some(52991),
            title: "Фрирен".to_string(),
            status: STATUS_WATCHING.to_string(),
            current_episode: 5,
            timestamp_sec: 300,
            last_position_sec: 300,
            last_watched_at: 3000,
            updated_at: 3000,
            ..Default::default()
        }];
        let cloud_older = vec![WatchedEntry {
            id: 52991,
            shikimori_id: Some(52991),
            title: "Фрирен".to_string(),
            status: STATUS_WATCHING.to_string(),
            current_episode: 6,
            timestamp_sec: 900,
            last_position_sec: 900,
            last_watched_at: 1500,
            updated_at: 1500,
            ..Default::default()
        }];
        let res3 = super::merge_watched_for_sync("test_older_blocked", &local_newer, 3000, true, &cloud_older, 1500);
        assert_eq!(res3.entries[0].current_episode, 5);
        assert_eq!(res3.entries[0].effective_position_sec(), 300);
        assert!(res3.cloud_needs_push);
    }

    #[test]
    fn syncs_kodik_anilibria_dub_and_translation_id() {
        let local = vec![WatchedEntry {
            id: 52991,
            shikimori_id: Some(52991),
            title: "Фрирен".to_string(),
            status: STATUS_WATCHING.to_string(),
            current_episode: 3,
            timestamp_sec: 120,
            last_position_sec: 120,
            last_watched_at: 1000,
            updated_at: 1000,
            player_source: "kodik".to_string(),
            preferred_dub: "AniDUB".to_string(),
            translation_id: "609".to_string(),
            ..Default::default()
        }];
        let cloud = vec![WatchedEntry {
            id: 52991,
            shikimori_id: Some(52991),
            title: "Фрирен".to_string(),
            status: STATUS_WATCHING.to_string(),
            current_episode: 3,
            timestamp_sec: 611,
            last_position_sec: 611,
            last_watched_at: 2000,
            updated_at: 2000,
            player_source: "kodik".to_string(),
            preferred_dub: "AniLibria".to_string(),
            translation_id: "610".to_string(),
            ..Default::default()
        }];
        let merged = super::merge_watched_for_sync("test_dub", &local, 1000, false, &cloud, 2000);
        assert!(merged.local_changed);
        assert_eq!(merged.entries[0].player_source, "kodik");
        assert_eq!(merged.entries[0].preferred_dub, "AniLibria");
        assert_eq!(merged.entries[0].translation_id, "610");
        assert_eq!(merged.entries[0].effective_position_sec(), 611);
    }

    #[test]
    fn daily_anime_quota_reset_and_countdown() {
        assert_eq!(super::DailyAnimeState::max_rerolls(false), 1);
        assert_eq!(super::DailyAnimeState::max_rerolls(true), 10);

        let mut st = super::DailyAnimeState {
            date: "2026-12-25".to_string(),
            anime: Some(crate::models::AnimeRelease {
                id: 52991,
                ..Default::default()
            }),
            rerolls_used: 1,
            updated_at: 1_766_600_000,
        };
        assert_eq!(st.remaining_rerolls(false), 0);
        assert_eq!(st.remaining_rerolls(true), 9);

        assert!(!st.normalize_for_date("2026-12-25"));
        assert_eq!(st.rerolls_used, 1);
        assert!(st.anime.is_some());

        // Newer synced date from ahead timezone is preserved.
        assert!(!st.normalize_for_date("2026-12-24"));
        assert_eq!(st.date, "2026-12-25");

        assert!(st.normalize_for_date("2026-12-26"));
        assert_eq!(st.date, "2026-12-26");
        assert_eq!(st.rerolls_used, 0);
        assert_eq!(st.updated_at, 0);
        assert!(st.anime.is_none());
        assert_eq!(st.remaining_rerolls(false), 1);
        assert_eq!(st.remaining_rerolls(true), 10);

        let s1 = super::seconds_until_local_midnight(9, 37, 0);
        assert_eq!(super::format_daily_countdown_hm(s1), (14, 23));
        let s2 = super::seconds_until_local_midnight(23, 59, 30);
        assert_eq!(super::format_daily_countdown_hm(s2), (0, 1));
    }

    #[test]
    fn daily_anime_storage_roundtrip() {
        let dir = std::env::temp_dir().join("lainy_daily_anime_test");
        let path = dir.join("daily_anime.json");
        let mut rel = crate::models::AnimeRelease::default();
        rel.id = 12345;
        rel.name.main = "Тестовое аниме дня".to_string();
        let st = super::DailyAnimeState {
            date: "2026-12-25".to_string(),
            anime: Some(rel),
            rerolls_used: 1,
            updated_at: 1_766_600_123,
        };
        super::save_daily_anime_to_path(&path, &st).unwrap();
        let loaded = super::load_daily_anime_from_path(&path);
        assert_eq!(loaded.date, "2026-12-25");
        assert_eq!(loaded.rerolls_used, 1);
        assert_eq!(loaded.updated_at, 1_766_600_123);
        assert_eq!(loaded.anime.as_ref().map(|a| a.id), Some(12345));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn daily_anime_sync_merge_rules() {
        let make_rel = |id: u64, title: &str| crate::models::AnimeRelease {
            id,
            name: crate::models::AnimeName {
                main: title.to_string(),
                ..Default::default()
            },
            ..Default::default()
        };

        // 1. Different dates: remote newer wins.
        let local_old = super::DailyAnimeState {
            date: "2026-12-24".to_string(),
            anime: Some(make_rel(1, "Old")),
            rerolls_used: 1,
            updated_at: 1000,
        };
        let remote_new = super::DailyAnimeState {
            date: "2026-12-25".to_string(),
            anime: Some(make_rel(2, "New")),
            rerolls_used: 0,
            updated_at: 2000,
        };
        let m1 = super::merge_daily_anime_states(&local_old, Some(&remote_new));
        assert!(m1.local_changed);
        assert!(!m1.cloud_needs_push);
        assert_eq!(m1.state.date, "2026-12-25");
        assert_eq!(m1.state.anime.as_ref().map(|a| a.id), Some(2));
        assert_eq!(m1.state.rerolls_used, 0);

        // 2. Different dates: local newer wins and needs push if it has data.
        let m2 = super::merge_daily_anime_states(&remote_new, Some(&local_old));
        assert!(!m2.local_changed);
        assert!(m2.cloud_needs_push);
        assert_eq!(m2.state.date, "2026-12-25");
        assert_eq!(m2.state.anime.as_ref().map(|a| a.id), Some(2));

        // 3. Different dates: empty unrolled local today vs remote yesterday -> no push.
        let local_empty_today = super::DailyAnimeState {
            date: "2026-12-25".to_string(),
            anime: None,
            rerolls_used: 0,
            updated_at: 0,
        };
        let m3 = super::merge_daily_anime_states(&local_empty_today, Some(&local_old));
        assert!(!m3.local_changed);
        assert!(!m3.cloud_needs_push);
        assert_eq!(m3.state.date, "2026-12-25");

        // 4. Same date, higher remote rerolls_used -> remote rerolls and release win.
        let local_r0 = super::DailyAnimeState {
            date: "2026-12-25".to_string(),
            anime: Some(make_rel(10, "LocalFirst")),
            rerolls_used: 0,
            updated_at: 5000,
        };
        let remote_r2 = super::DailyAnimeState {
            date: "2026-12-25".to_string(),
            anime: Some(make_rel(20, "RemoteReroll")),
            rerolls_used: 2,
            updated_at: 3000,
        };
        let m4 = super::merge_daily_anime_states(&local_r0, Some(&remote_r2));
        assert!(m4.local_changed);
        assert!(!m4.cloud_needs_push);
        assert_eq!(m4.state.rerolls_used, 2);
        assert_eq!(m4.state.anime.as_ref().map(|a| a.id), Some(20));
        assert_eq!(m4.state.updated_at, 3000);

        // 5. Same date, higher local rerolls_used -> local rerolls and release win + push.
        let m5 = super::merge_daily_anime_states(&remote_r2, Some(&local_r0));
        assert!(!m5.local_changed);
        assert!(m5.cloud_needs_push);
        assert_eq!(m5.state.rerolls_used, 2);
        assert_eq!(m5.state.anime.as_ref().map(|a| a.id), Some(20));

        // 6. Same date, equal rerolls_used, newer updated_at (including ms vs secs).
        let local_t1 = super::DailyAnimeState {
            date: "2026-12-25".to_string(),
            anime: Some(make_rel(30, "Earlier")),
            rerolls_used: 1,
            updated_at: 1_766_600_100,
        };
        let remote_t2_ms = super::DailyAnimeState {
            date: "2026-12-25".to_string(),
            anime: Some(make_rel(40, "LaterMs")),
            rerolls_used: 1,
            updated_at: 1_766_600_200_000,
        };
        let m6 = super::merge_daily_anime_states(&local_t1, Some(&remote_t2_ms));
        assert!(m6.local_changed);
        assert!(!m6.cloud_needs_push);
        assert_eq!(m6.state.anime.as_ref().map(|a| a.id), Some(40));
        assert_eq!(m6.state.updated_at, 1_766_600_200);

        let m7 = super::merge_daily_anime_states(&remote_t2_ms, Some(&local_t1));
        assert!(!m7.local_changed);
        assert!(m7.cloud_needs_push);
        assert_eq!(m7.state.anime.as_ref().map(|a| a.id), Some(40));
        assert_eq!(m7.state.updated_at, 1_766_600_200);

        // 7. Missing remote daily_anime backward compatibility.
        let m8 = super::merge_daily_anime_states(&local_t1, None);
        assert!(!m8.local_changed);
        assert!(m8.cloud_needs_push);
        assert_eq!(m8.state.anime.as_ref().map(|a| a.id), Some(30));

        let m9 = super::merge_daily_anime_states(&local_empty_today, None);
        assert!(!m9.local_changed);
        assert!(!m9.cloud_needs_push);

        // Legacy daily_anime.json without updated_at deserializes cleanly.
        let legacy: super::DailyAnimeState = serde_json::from_str(
            r#"{"date":"2026-12-25","anime":{"id":77,"name":{"main":"Legacy"}},"rerolls_used":1}"#,
        )
        .unwrap();
        assert_eq!(legacy.date, "2026-12-25");
        assert_eq!(legacy.rerolls_used, 1);
        assert_eq!(legacy.updated_at, 0);
        assert_eq!(legacy.anime.as_ref().map(|a| a.id), Some(77));
    }

    #[test]
    fn search_history_dedup_and_limit() {
        let mut h = Vec::new();
        assert!(!super::push_search_history(&mut h, "a", 5));
        assert!(super::push_search_history(&mut h, "Frieren", 3));
        assert!(super::push_search_history(&mut h, "Naruto", 3));
        assert!(!super::push_search_history(&mut h, "naruto", 3));
        assert!(super::push_search_history(&mut h, "Bleach", 3));
        assert!(super::push_search_history(&mut h, "frieren", 3));
        assert_eq!(h, vec!["frieren", "Bleach", "Naruto"]);
        assert!(super::push_search_history(&mut h, "One Piece", 3));
        assert_eq!(h, vec!["One Piece", "frieren", "Bleach"]);
    }

    #[test]
    fn hide_completed_filters_watched_releases() {
        let watched = vec![WatchedEntry {
            id: 52991,
            source: crate::models::AnimeSource::Shikimori,
            title: "Фрирен".to_string(),
            shikimori_id: Some(52991),
            status: STATUS_WATCHED.to_string(),
            ..Default::default()
        }];
        let items = vec![
            crate::models::AnimeRelease {
                id: 52991,
                source: crate::models::AnimeSource::Shikimori,
                name: crate::models::AnimeName {
                    main: "Фрирен".to_string(),
                    ..Default::default()
                },
                shikimori_id: Some(52991),
                ..Default::default()
            },
            crate::models::AnimeRelease {
                id: 1,
                source: crate::models::AnimeSource::AniLiberty,
                name: crate::models::AnimeName {
                    main: "Ван Пис".to_string(),
                    ..Default::default()
                },
                ..Default::default()
            },
        ];
        let unfiltered = super::filter_search_results_hide_completed(items.clone(), &watched, false);
        assert_eq!(unfiltered.len(), 2);
        let filtered = super::filter_search_results_hide_completed(items, &watched, true);
        assert_eq!(filtered.len(), 1);
        assert_eq!(filtered[0].id, 1);
    }

    #[test]
    fn new_episode_detection_only_notifies_on_increase() {
        // First baseline discovery does not spam a notification.
        assert_eq!(super::detect_new_episode_update(0, 5, 7), (7, true, None));
        assert_eq!(super::detect_new_episode_update(0, 7, 7), (7, false, None));
        // Same or lower count -> no badge, no notification.
        assert_eq!(super::detect_new_episode_update(7, 7, 7), (7, false, None));
        assert_eq!(super::detect_new_episode_update(7, 7, 6), (7, false, None));
        // Strictly higher count -> badge + notify!
        assert_eq!(super::detect_new_episode_update(7, 7, 8), (8, true, Some(8)));
    }
}
