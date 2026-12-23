#![windows_subsystem = "windows"]

mod api;
mod firebase;
mod firebase_config;
mod i18n;
mod models;
mod storage;
mod winter;

use std::collections::{HashMap, HashSet};
use std::fs;
use std::io::{BufRead, BufReader, Write};
use std::net::TcpListener;
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use eframe::egui::{
    self, Color32, ColorImage, FontData, FontDefinitions, FontFamily, RichText, Rounding, Stroke,
    TextureHandle, TextureOptions, Vec2,
};
use serde::Deserialize;
use serde_json::json;

use api::{FetchedMetadata, KodikCatalog, ReleaseUpdate};
use firebase::AuthSession;
use firebase_config::FirebaseConfig;
use models::{
    normalize_status, normalize_timestamp_secs, status_label, AnimeEpisode, AnimeRelease,
    AnimeSource, CalendarAnimeItem, RelatedAnime, WatchedEntry, STATUS_DROPPED, STATUS_PLANNED,
    STATUS_WATCHED, STATUS_WATCHING,
};

const APP_VERSION: &str = concat!("v", env!("CARGO_PKG_VERSION"));
const APP_VERSION_NUM: &str = env!("CARGO_PKG_VERSION");
const GITHUB_OWNER: &str = "Lainy1";
const GITHUB_REPO: &str = "lainy-anime-tracker";
const TELEGRAM_BOT_USERNAME: &str = "lainy_pay_bot";
const PLAYER_VAST_TAG_URL: &str = "https://lainy1.github.io/lainy-anime-tracker/vast.xml";
const CLOUD_PLAYBACK_SYNC_INTERVAL_SECS: u64 = 180;

pub(crate) fn debug_log_path() -> std::path::PathBuf {
    storage::data_dir().join("lainy_debug.log")
}

#[cfg(target_os = "windows")]
fn local_timestamp_ms() -> String {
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
    format!(
        "{:04}-{:02}-{:02} {:02}:{:02}:{:02}.{:03}",
        st.w_year, st.w_month, st.w_day, st.w_hour, st.w_minute, st.w_second, st.w_milliseconds
    )
}

#[cfg(not(target_os = "windows"))]
fn local_timestamp_ms() -> String {
    let dur = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default();
    let total_secs = dur.as_secs();
    let millis = dur.subsec_millis();
    let days = (total_secs / 86_400) as i64;
    let rem = total_secs % 86_400;
    let hh = rem / 3600;
    let mm = (rem % 3600) / 60;
    let ss = rem % 60;
    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146_096) / 365;
    let y = (yoe as i64) + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = y + if m <= 2 { 1 } else { 0 };
    format!(
        "{:04}-{:02}-{:02} {:02}:{:02}:{:02}.{:03}",
        year, m, d, hh, mm, ss, millis
    )
}

pub(crate) fn debug_log(line: &str) {
    static LOG_FILE: std::sync::OnceLock<Mutex<Option<fs::File>>> = std::sync::OnceLock::new();
    let formatted = format!("[{}] {}", local_timestamp_ms(), line);
    println!("{formatted}");

    let mutex = LOG_FILE.get_or_init(|| {
        let path = debug_log_path();
        if let Some(parent) = path.parent() {
            let _ = fs::create_dir_all(parent);
        }
        let should_truncate = fs::metadata(&path)
            .map(|m| m.len() > 5 * 1024 * 1024)
            .unwrap_or(false);
        let file = fs::OpenOptions::new()
            .create(true)
            .write(true)
            .append(!should_truncate)
            .truncate(should_truncate)
            .open(&path)
            .ok();
        Mutex::new(file)
    });

    if let Ok(mut guard) = mutex.lock() {
        if guard.is_none() {
            let path = debug_log_path();
            *guard = fs::OpenOptions::new()
                .create(true)
                .write(true)
                .append(true)
                .open(&path)
                .ok();
        }
        if let Some(ref mut file) = *guard {
            let _ = writeln!(file, "{formatted}");
            let _ = file.flush();
        }
    }
}

fn ease_out_cubic(t: f32) -> f32 {
    let x = 1.0 - t.clamp(0.0, 1.0);
    1.0 - x * x * x
}

fn lerp_color(a: Color32, b: Color32, t: f32) -> Color32 {
    let t = t.clamp(0.0, 1.0);
    let mix = |u: u8, v: u8| -> u8 {
        ((u as f32) + ((v as f32) - (u as f32)) * t).round().clamp(0.0, 255.0) as u8
    };
    Color32::from_rgba_unmultiplied(
        mix(a.r(), b.r()),
        mix(a.g(), b.g()),
        mix(a.b(), b.b()),
        mix(a.a(), b.a()),
    )
}

fn scale_alpha(c: Color32, factor: f32) -> Color32 {
    let a = ((c.a() as f32) * factor.clamp(0.0, 1.0)).round().clamp(0.0, 255.0) as u8;
    Color32::from_rgba_unmultiplied(c.r(), c.g(), c.b(), a)
}

fn anim_progress(ctx: &egui::Context, started: Instant, duration_secs: f32) -> f32 {
    let elapsed = started.elapsed().as_secs_f32();
    if elapsed < duration_secs {
        ctx.request_repaint();
        ease_out_cubic(elapsed / duration_secs)
    } else {
        1.0
    }
}

fn modal_anim(ctx: &egui::Context, key: &str, open: bool) -> (f32, f32) {
    let id = egui::Id::new(key);
    if !open {
        ctx.animate_bool_with_time(id, false, 0.0);
        return (0.0, 10.0);
    }
    let raw = ctx.animate_bool_with_time(id, true, 0.20);
    let t = ease_out_cubic(raw);
    if raw < 1.0 {
        ctx.request_repaint();
    }
    (t, (1.0 - t) * 10.0)
}

#[derive(Clone)]
struct LocalPlayerServer {
    port: u16,
    shared: Arc<Mutex<(String, String)>>,
}

impl LocalPlayerServer {
    fn start() -> Option<Self> {
        let listener = TcpListener::bind("127.0.0.1:0").ok()?;
        let port = listener.local_addr().ok()?.port();
        let shared = Arc::new(Mutex::new((
            "<!DOCTYPE html><html><body style=\"background:#080a0f\"></body></html>".to_string(),
            "{}".to_string(),
        )));
        let shared_srv = Arc::clone(&shared);
        thread::spawn(move || {
            for stream in listener.incoming().flatten() {
                let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
                let _ = stream.set_write_timeout(Some(Duration::from_secs(2)));
                let shared_conn = Arc::clone(&shared_srv);
                thread::spawn(move || {
                    let mut stream = stream;
                    let mut reader = BufReader::new(&stream);
                    let mut request_line = String::new();
                    if reader.read_line(&mut request_line).is_err() {
                        return;
                    }
                    let path = request_line
                        .split_whitespace()
                        .nth(1)
                        .unwrap_or("/player");
                    let is_state = path.starts_with("/state");
                    let (html, state_json) = shared_conn
                        .lock()
                        .map(|g| g.clone())
                        .unwrap_or_else(|_| (String::new(), "{}".to_string()));
                    let (content_type, body) = if is_state {
                        ("application/json; charset=utf-8", state_json)
                    } else {
                        ("text/html; charset=utf-8", html)
                    };
                    let header = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: {content_type}\r\nReferrer-Policy: origin\r\nCache-Control: no-store, no-cache, must-revalidate\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        body.len()
                    );
                    let _ = stream.write_all(header.as_bytes());
                    let _ = stream.write_all(body.as_bytes());
                    let _ = stream.flush();
                });
            }
        });
        Some(Self { port, shared })
    }

    fn set_content(&self, html: String, state_json: String) {
        if let Ok(mut guard) = self.shared.lock() {
            *guard = (html, state_json);
        }
    }
}

enum Screen {
    Home,
    Detail(AnimeRelease),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum HomeTab {
    All,
    Watching,
    Planned,
    Watched,
    Dropped,
    Stats,
    Calendar,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum SortOrder {
    DateAddedDesc,
    RatingDesc,
    TitleAsc,
    YearDesc,
}

impl SortOrder {
    fn label(self) -> &'static str {
        match self {
            SortOrder::DateAddedDesc => i18n::tr("По дате добавления (новые)", "Date added (newest)"),
            SortOrder::RatingDesc => i18n::tr("По оценке (10 → 1)", "Rating (10 → 1)"),
            SortOrder::TitleAsc => i18n::tr("По названию (А–Я)", "Title (A–Z)"),
            SortOrder::YearDesc => i18n::tr("По году выхода", "Year (newest)"),
        }
    }
}

enum ImageState<'a> {
    Loaded(&'a TextureHandle),
    Loading,
    Failed,
}

enum SearchOutcome {
    List(Result<api::SearchReleasesResult, String>),
    Direct(Result<AnimeRelease, String>),
}

type SearchMsg = (u64, SearchOutcome);
type ImageMsg = (String, Result<ColorImage, String>);
type DetailMsg = (String, String, Result<FetchedMetadata, String>);
type EpisodesMsg = (String, Result<Vec<AnimeEpisode>, String>);
type KodikCatalogMsg = (u64, Result<KodikCatalog, String>);
type OngoingCheckMsg = (String, u32, Option<u32>);
type RelatedMsg = (u64, Result<Vec<RelatedAnime>, String>);
type ShikimoriImportMsg = Result<Vec<WatchedEntry>, String>;
type CalendarMsg = Result<Vec<CalendarAnimeItem>, String>;

fn deserialize_u32_lenient<'de, D>(deserializer: D) -> Result<u32, D::Error>
where
    D: serde::Deserializer<'de>,
{
    let opt = Option::<serde_json::Value>::deserialize(deserializer)?;
    let Some(val) = opt else {
        return Ok(0);
    };
    if let Some(u) = val.as_u64() {
        return Ok(u.min(u32::MAX as u64) as u32);
    }
    if let Some(f) = val.as_f64() {
        if f.is_finite() && f >= 0.0 {
            return Ok(f.floor().min(u32::MAX as f64) as u32);
        }
    }
    if let Some(s) = val.as_str() {
        if let Ok(f) = s.trim().parse::<f64>() {
            if f.is_finite() && f >= 0.0 {
                return Ok(f.floor().min(u32::MAX as f64) as u32);
            }
        }
    }
    Ok(0)
}

#[derive(Deserialize)]
struct PlayerIpcEvent {
    #[serde(rename = "type")]
    kind: String,
    #[serde(default, deserialize_with = "deserialize_u32_lenient")]
    episode: u32,
    #[serde(default, deserialize_with = "deserialize_u32_lenient")]
    time: u32,
    #[serde(default, deserialize_with = "deserialize_u32_lenient")]
    duration: u32,
    #[serde(default, deserialize_with = "deserialize_u32_lenient")]
    from_sec: u32,
    #[serde(default, deserialize_with = "deserialize_u32_lenient")]
    to_sec: u32,
    #[serde(default, deserialize_with = "deserialize_u32_lenient")]
    next_episode: u32,
    #[serde(default)]
    immediate: bool,
    #[serde(default)]
    playing: bool,
    #[serde(default)]
    voice: Option<String>,
    #[serde(default)]
    save_dub: bool,
    #[serde(default)]
    browser_url: Option<String>,
    #[serde(default)]
    source: Option<String>,
    #[serde(default)]
    translation_id: Option<String>,
    #[serde(default)]
    reason: Option<String>,
    #[serde(default)]
    message: Option<String>,
}

enum ShikimoriOAuthMsg {
    Connected(Result<storage::ShikimoriOAuthTokens, String>),
    Refreshed(Result<storage::ShikimoriOAuthTokens, String>),
    RateSynced(Result<storage::ShikimoriOAuthTokens, String>),
}

enum FirebaseMsg {
    AuthSuccess {
        session: AuthSession,
        cloud_entries: Option<Vec<WatchedEntry>>,
        cloud_updated_at: u64,
    },
    AuthError(String),
    ResetSent(String),
    SyncPullSuccess {
        session: AuthSession,
        cloud_entries: Option<Vec<WatchedEntry>>,
        cloud_updated_at: u64,
    },
    AutoSyncPulled {
        session: AuthSession,
        cloud_entries: Vec<WatchedEntry>,
        cloud_updated_at: u64,
    },
    AutoSyncUpToDate(AuthSession),
    SyncPushSuccess {
        session: AuthSession,
        pushed_at: u64,
        sent_local_updated_at: u64,
        merged_entries: Vec<WatchedEntry>,
        merged_local_changed: bool,
    },
    SyncError(String),
}

struct PosterJob {
    cache_key: String,
    url: String,
    shikimori_id: Option<u64>,
    is_thumb: bool,
    title: Option<String>,
    english_title: Option<String>,
    year: Option<u32>,
    extra_fallback_url: Option<String>,
}

const PRIVACY_POLICY_URL: &str = "https://lainy1.github.io/lainy-anime-tracker/privacy.html";

enum ProfileMsg {
    Loaded(Result<(AuthSession, firebase::ProfileData), String>),
    Saved(Result<AuthSession, String>),
    PaymentCreated(Result<(String, String), String>),
    AdminResult(Result<String, firebase::AdminGrantError>),
    PromoRedeemed(Result<(AuthSession, String), String>),
    PromoCreated(Result<String, firebase::AdminGrantError>),
    PromoDeleted(Result<String, firebase::AdminGrantError>),
    TelegramNotifySaved(Result<AuthSession, String>),
    AccountDeleted(Result<(), String>),
}

struct Pending2FALogin {
    session: AuthSession,
    cloud_entries: Option<Vec<WatchedEntry>>,
    cloud_updated_at: u64,
    from_startup: bool,
}

#[derive(Debug, Clone)]
struct PendingAdminGrant {
    target_email: String,
    grant: bool,
    days: u64,
    permanent: bool,
}

enum TwoFaMsg {
    DeviceChecked {
        res: Result<firebase::TwoFaCheckResult, String>,
        silent: bool,
    },
    CodeSent(Result<String, String>),
    Verified(Result<String, String>),
}

#[derive(Clone, Copy)]
enum UnifiedButtonStyle {
    Primary,
    Secondary,
    Danger,
}

fn format_timecode(total_sec: u32) -> String {
    let h = total_sec / 3600;
    let m = (total_sec % 3600) / 60;
    let s = total_sec % 60;
    format!("{:02}:{:02}:{:02}", h, m, s)
}

fn unified_action_button(
    ui: &mut egui::Ui,
    label: &str,
    style: UnifiedButtonStyle,
    enabled: bool,
    full_width: bool,
) -> egui::Response {
    let (fill, stroke, text_color) = match style {
        UnifiedButtonStyle::Primary => (
            Color32::from_rgb(124, 58, 237),  // #7C3AED
            Color32::from_rgb(139, 92, 246),  // #8B5CF6
            Color32::WHITE,
        ),
        UnifiedButtonStyle::Secondary => (
            Color32::from_rgb(30, 34, 51),    // #1E2233
            Color32::from_rgb(42, 45, 61),    // #2A2D3D
            Color32::from_rgb(203, 213, 225), // #CBD5E1
        ),
        UnifiedButtonStyle::Danger => (
            Color32::from_rgb(43, 22, 30),    // #2B161E
            Color32::from_rgb(110, 40, 56),   // #6E2838
            Color32::from_rgb(248, 113, 113), // #F87171
        ),
    };
    let btn = egui::Button::new(RichText::new(label).size(13.5).strong().color(text_color))
        .fill(fill)
        .stroke(Stroke::new(1.0, stroke))
        .rounding(Rounding::same(12.0));
    if full_width {
        let width = ui.available_width();
        ui.add_enabled_ui(enabled, |ui| ui.add_sized([width, 36.0], btn))
            .inner
            .on_hover_cursor(egui::CursorIcon::PointingHand)
    } else {
        ui.add_enabled(enabled, btn.min_size(Vec2::new(0.0, 34.0)))
            .on_hover_cursor(egui::CursorIcon::PointingHand)
    }
}

enum FriendsMsg {
    ListLoaded(Result<(AuthSession, Vec<firebase::FriendProfile>), String>),
    SearchLoaded(Result<(AuthSession, Vec<firebase::FriendProfile>), String>),
    ActionDone(Result<(AuthSession, String), String>),
    PublicStatusPushed(Result<AuthSession, String>),
    ChatLoaded(String, Result<(AuthSession, Vec<firebase::ChatMessage>), String>),
    ChatSent(String, Result<(AuthSession, firebase::ChatMessage), String>),
    CommentsLoaded(String, Result<(Option<AuthSession>, Vec<firebase::ReleaseComment>), String>),
    CommentPosted(String, Result<(AuthSession, firebase::ReleaseComment), String>),
    CommentDeleted(String, String, Result<AuthSession, String>),
}

struct AniLibertyApp {
    screen: Screen,
    home_tab: HomeTab,
    watched: Vec<WatchedEntry>,
    open_folders: HashSet<String>,
    status_error: Option<String>,
    toast: Option<(String, Instant)>,

    // Firebase Auth & Sync state
    firebase_cfg: FirebaseConfig,
    session: Option<AuthSession>,
    show_auth_window: bool,
    auth_email: String,
    auth_password: String,
    auth_busy: bool,
    auth_notice: Option<(String, bool)>, // (message, is_error)
    cloud_busy: bool,
    cloud_status: Option<String>,
    local_updated_at: u64,
    is_dirty: bool,
    dirty_push_deadline: Option<Instant>,
    last_sync_hhmm: Option<String>,
    firebase_tx: Sender<FirebaseMsg>,
    firebase_rx: Receiver<FirebaseMsg>,
    auto_sync_rx: Receiver<()>,

    // Search state
    search_query: String,
    refocus_search: bool,
    debounce_deadline: Option<Instant>,
    latest_search_id: u64,
    is_searching: bool,
    search_results: Vec<AnimeRelease>,
    search_error: Option<String>,

    // Background channels
    search_tx: Sender<SearchMsg>,
    search_rx: Receiver<SearchMsg>,
    image_tx: Sender<ImageMsg>,
    image_rx: Receiver<ImageMsg>,
    detail_tx: Sender<DetailMsg>,
    detail_rx: Receiver<DetailMsg>,
    episodes_tx: Sender<EpisodesMsg>,
    episodes_rx: Receiver<EpisodesMsg>,
    kodik_tx: Sender<KodikCatalogMsg>,
    kodik_rx: Receiver<KodikCatalogMsg>,
    ongoing_tx: Sender<OngoingCheckMsg>,
    ongoing_rx: Receiver<OngoingCheckMsg>,
    update_rx: Receiver<Option<ReleaseUpdate>>,
    available_update: Option<ReleaseUpdate>,
    ongoing_check_started: bool,

    // In-memory texture & metadata cache
    app_logo: Option<TextureHandle>,
    textures: HashMap<String, TextureHandle>,
    loading_images: HashSet<String>,
    failed_images: HashSet<String>,
    loading_details: HashSet<String>,
    force_refresh_keys: HashSet<String>,
    fetched_metadata: HashMap<String, Option<FetchedMetadata>>,

    // Unified inline player (WebView2 via wry + local HTTP server)
    local_server: Option<LocalPlayerServer>,
    player_webview: Option<wry::WebView>,
    player_web_context: Option<wry::WebContext>,
    player_webview_failed: bool,
    is_player_fullscreen: bool,
    is_always_on_top: bool,
    esc_was_down: bool,
    last_webview_bounds: Option<(i32, i32, u32, u32)>,
    ipc_tx: Sender<String>,
    ipc_rx: Receiver<String>,
    detail_session_token: u64,
    player_loaded_token: Option<u64>,
    player_sources_dirty: bool,
    active_browser_url: Option<String>,
    kodik_loading_id: Option<u64>,
    kodik_catalogs: HashMap<u64, Result<KodikCatalog, String>>,
    al_episodes_key: Option<String>,
    al_episodes: Vec<AnimeEpisode>,
    al_episodes_loading: bool,
    al_episodes_error: Option<String>,
    pending_resume_episode: Option<u32>,
    pending_resume_sec: u32,
    restored_player_source: String,
    restored_preferred_dub: String,
    restored_translation_id: String,
    player_source_user_set_in_session: bool,

    // Detail note input state
    current_note_buffer: String,
    current_note_dirty: bool,
    note_save_deadline: Option<Instant>,
    request_host_focus: bool,

    // v1.6.0: Sort, filter, random, Shikimori import, manual refresh, chronology, calendar
    sort_order: SortOrder,
    selected_genre: Option<String>,
    last_random_title: Option<String>,

    show_shiki_import_modal: bool,
    shiki_import_nick: String,
    shiki_import_busy: bool,
    shiki_import_notice: Option<(String, bool)>,
    shiki_import_tx: Sender<ShikimoriImportMsg>,
    shiki_import_rx: Receiver<ShikimoriImportMsg>,

    show_refresh_modal: bool,
    refresh_input: String,
    refresh_target: Option<AnimeRelease>,

    related_tx: Sender<RelatedMsg>,
    related_rx: Receiver<RelatedMsg>,
    related_loading_id: Option<u64>,
    related_cache: HashMap<u64, Vec<RelatedAnime>>,

    calendar_tx: Sender<CalendarMsg>,
    calendar_rx: Receiver<CalendarMsg>,
    calendar_loading: bool,
    calendar_fetched: bool,
    calendar_items: Vec<CalendarAnimeItem>,
    calendar_error: Option<String>,
    selected_calendar_day: usize,
    use_grid_layout: bool,
    open_collection_group: Option<storage::WatchedGroup>,
    english_backfill_tx: Sender<Vec<(u64, String)>>,
    english_backfill_rx: Receiver<Vec<(u64, String)>>,
    english_backfill_started: bool,

    // v1.7.0: 4-worker poster download queue, profile/subscription/admin, episode marking
    poster_queue_tx: Sender<PosterJob>,
    profile: firebase::ProfileData,
    profile_loaded: bool,
    profile_refresh_in_flight: Option<String>,
    avatar_tex: Option<TextureHandle>,
    show_profile_window: bool,
    profile_nick_buf: String,
    profile_busy: bool,
    profile_notice: Option<(String, bool)>,
    show_delete_account_confirm: bool,
    delete_account_busy: bool,
    selected_plan: String,
    payment_poll_until: Option<Instant>,
    payment_next_poll: Option<Instant>,
    was_focused: bool,
    admin_email_buf: String,
    admin_duration_idx: usize,
    admin_busy: bool,
    admin_notice: Option<(String, bool)>,
    profile_tx: Sender<ProfileMsg>,
    profile_rx: Receiver<ProfileMsg>,
    show_mark_window: bool,
    mark_range_n: u32,
    tab_anim_at: Instant,
    detail_anim_at: Instant,

    // v1.8.0: Friends & live watching status
    show_friends_window: bool,
    friends_list: Vec<firebase::FriendProfile>,
    friends_search_buf: String,
    friends_search_results: Vec<firebase::FriendProfile>,
    friends_busy: bool,
    friends_notice: Option<(String, bool)>,
    selected_friend_uid: Option<String>,
    friend_detail_tab: usize,
    friend_avatars: HashMap<String, TextureHandle>,
    friends_tx: Sender<FriendsMsg>,
    friends_rx: Receiver<FriendsMsg>,
    last_friends_refresh: Instant,
    // Direct friend chat state
    chat_friend_uid: Option<String>,
    chat_messages: Vec<firebase::ChatMessage>,
    chat_input_buf: String,
    chat_busy: bool,
    chat_error: Option<String>,
    chat_last_poll: Option<Instant>,
    // Public comments scoped strictly to current season/release
    comments_release_key: Option<String>,
    comments_list: Vec<firebase::ReleaseComment>,
    comments_loading: bool,
    comments_posting: bool,
    comments_error: Option<String>,
    comments_input_buf: String,
    // Winter effects & localization prefs
    app_prefs: storage::AppPrefs,
    garland: winter::GarlandState,
    snow: winter::SnowState,

    // v1.8.1 / v2.0.1: Telegram 2FA + Trusted Device (local config.json + Firestore)
    device_id: String,
    device_name: String,
    admin_2fa_token: Option<String>,
    two_fa_checking_device: bool,
    show_2fa_modal: bool,
    two_fa_trust_device: bool,
    two_fa_code_buf: String,
    two_fa_busy: bool,
    two_fa_notice: Option<(String, bool)>,
    two_fa_action: String,
    two_fa_uid: String,
    two_fa_email: String,
    pending_2fa_login: Option<Pending2FALogin>,
    pending_admin_grant: Option<PendingAdminGrant>,
    two_fa_tx: Sender<TwoFaMsg>,
    two_fa_rx: Receiver<TwoFaMsg>,
    last_auth_is_signup: bool,
    bg_token_refresh_next: Option<Instant>,

    // v2.0.0 Stage 3: Timecode tracking + Shikimori OAuth2 two-way sync
    last_player_ep: u32,
    last_player_pos_sec: u32,
    last_player_dur_sec: u32,
    pending_cloud_flush_after_busy: bool,
    last_cloud_progress_write: Option<Instant>,
    pending_current_watching_update: firebase::CurrentWatchingUpdate,
    current_watching_is_set: bool,
    last_pushed_current_watching_key: Option<(u64, String, u32)>,
    player_session_had_change: bool,
    was_minimized: bool,
    shikimori_oauth: storage::ShikimoriOAuthTokens,
    shiki_client_id_buf: String,
    shiki_client_secret_buf: String,
    shiki_code_buf: String,
    shiki_oauth_busy: bool,
    shiki_oauth_notice: Option<(String, bool)>,
    shiki_oauth_tx: Sender<ShikimoriOAuthMsg>,
    shiki_oauth_rx: Receiver<ShikimoriOAuthMsg>,

    // v2.0.0 Stage 4: Promo codes & Telegram new-episode notifications
    promo_code_buf: String,
    promo_busy: bool,
    promo_notice: Option<(String, bool)>,
    admin_generated_promo: Option<String>,
    admin_promo_max_uses_buf: String,
    admin_delete_promo_buf: String,
    tg_id_buf: String,

    // v2.0.0 Stage 5: Planned Roulette + Premium theme tracking
    roulette_short_only: bool,
    show_roulette_modal: bool,
    roulette_candidates: Vec<WatchedEntry>,
    roulette_target_idx: usize,
    roulette_started_at: Option<Instant>,
    roulette_finished: bool,
    applied_accent_theme: String,
}

impl AniLibertyApp {
    fn new(cc: &eframe::CreationContext<'_>) -> Self {
        configure_fonts(&cc.egui_ctx);
        configure_theme(&cc.egui_ctx);

        let (search_tx, search_rx) = mpsc::channel();
        let (image_tx, image_rx) = mpsc::channel();
        let (detail_tx, detail_rx) = mpsc::channel();
        let (episodes_tx, episodes_rx) = mpsc::channel();
        let (kodik_tx, kodik_rx) = mpsc::channel();
        let (ipc_tx, ipc_rx) = mpsc::channel();
        let (firebase_tx, firebase_rx) = mpsc::channel();
        let (auto_sync_tx, auto_sync_rx) = mpsc::channel();
        let (ongoing_tx, ongoing_rx) = mpsc::channel();
        let (update_tx, update_rx) = mpsc::channel();
        let (shiki_import_tx, shiki_import_rx) = mpsc::channel();
        let (related_tx, related_rx) = mpsc::channel();
        let (calendar_tx, calendar_rx) = mpsc::channel();
        let (english_backfill_tx, english_backfill_rx) = mpsc::channel();
        let (profile_tx, profile_rx) = mpsc::channel();
        let (friends_tx, friends_rx) = mpsc::channel();
        let (shiki_oauth_tx, shiki_oauth_rx) = mpsc::channel();
        let shikimori_oauth = storage::load_shikimori_oauth();
        let shiki_client_id_buf = shikimori_oauth.client_id.clone();
        let shiki_client_secret_buf = shikimori_oauth.client_secret.clone();
        let (two_fa_tx, two_fa_rx) = mpsc::channel();
        let (poster_queue_tx, poster_queue_rx) = mpsc::channel::<PosterJob>();

        // 4-worker bounded pool for poster downloads (prevents rate-limit bursts in Calendar/Home)
        let shared_poster_rx = Arc::new(Mutex::new(poster_queue_rx));
        for _ in 0..4 {
            let rx_clone = Arc::clone(&shared_poster_rx);
            let tx_img = image_tx.clone();
            let ctx_img = cc.egui_ctx.clone();
            thread::spawn(move || loop {
                let job = {
                    let guard = match rx_clone.lock() {
                        Ok(g) => g,
                        Err(_) => break,
                    };
                    guard.recv()
                };
                let Ok(job) = job else { break };
                let res = api::download_image_with_fallback(
                    &job.url,
                    job.shikimori_id,
                    job.is_thumb,
                    false,
                    job.title.as_deref(),
                    job.english_title.as_deref(),
                    job.year,
                    job.extra_fallback_url.as_deref(),
                );
                let _ = tx_img.send((job.cache_key, res));
                ctx_img.request_repaint();
            });
        }

        let ctx_timer = cc.egui_ctx.clone();
        thread::spawn(move || loop {
            thread::sleep(Duration::from_secs(300));
            if auto_sync_tx.send(()).is_err() {
                break;
            }
            ctx_timer.request_repaint();
        });

        let ctx_upd = cc.egui_ctx.clone();
        thread::spawn(move || {
            let _ = storage::cleanup_invalid_covers_cache();
            let upd = api::check_github_update(GITHUB_OWNER, GITHUB_REPO, APP_VERSION_NUM, ".exe");
            let _ = update_tx.send(upd);
            ctx_upd.request_repaint();
        });

        let device_id = storage::load_or_create_device_id();
        let device_name = storage::device_name();
        let firebase_cfg = FirebaseConfig::load(&storage::data_dir());
        let loaded_session = firebase::load_session();
        let mut startup_silent_2fa_check = false;
        let (session, pending_2fa_login, startup_2fa_uid, startup_2fa_email) = match loaded_session {
            Some(s) if firebase::is_admin_email(&s.email) => {
                let uid = s.user_id.clone();
                let email = s.email.clone();
                if storage::is_device_locally_trusted(
                    &device_id,
                    &uid,
                    &email,
                    firebase::now_unix(),
                ) {
                    // Device is already trusted locally: enter app immediately with cached profile
                    // and silently refresh 2FA token in background (never blocking on network errors).
                    startup_silent_2fa_check = true;
                    (Some(s), None, uid, email)
                } else {
                    (
                        None,
                        Some(Pending2FALogin {
                            session: s,
                            cloud_entries: None,
                            cloud_updated_at: 0,
                            from_startup: true,
                        }),
                        uid,
                        email,
                    )
                }
            }
            other => (other, None, String::new(), String::new()),
        };
        let need_startup_2fa = pending_2fa_login.is_some();
        let profile = firebase::load_profile_cache();
        let profile_nick_buf = profile.nickname.clone();
        let tg_id_buf = if profile.telegram_id > 0 {
            profile.telegram_id.to_string()
        } else {
            String::new()
        };
        let avatar_tex = load_avatar_texture(&cc.egui_ctx, &profile.avatar);
        let app_logo = load_app_logo(&cc.egui_ctx);
        let sync_meta = storage::load_sync_meta();
        let local_server = LocalPlayerServer::start();
        let profile_loaded =
            (session.is_none() && !need_startup_2fa) || !firebase_cfg.is_configured();

        let mut app = Self {
            screen: Screen::Home,
            home_tab: HomeTab::All,
            watched: storage::load_watched(),
            open_folders: HashSet::new(),
            status_error: None,
            toast: None,
            firebase_cfg,
            session,
            show_auth_window: false,
            auth_email: String::new(),
            auth_password: String::new(),
            auth_busy: false,
            auth_notice: None,
            cloud_busy: false,
            cloud_status: None,
            local_updated_at: sync_meta.local_updated_at,
            is_dirty: false,
            dirty_push_deadline: None,
            last_sync_hhmm: None,
            firebase_tx,
            firebase_rx,
            auto_sync_rx,
            search_query: String::new(),
            refocus_search: false,
            debounce_deadline: None,
            latest_search_id: 0,
            is_searching: false,
            search_results: Vec::new(),
            search_error: None,
            search_tx,
            search_rx,
            image_tx,
            image_rx,
            detail_tx,
            detail_rx,
            episodes_tx,
            episodes_rx,
            kodik_tx,
            kodik_rx,
            ongoing_tx,
            ongoing_rx,
            update_rx,
            available_update: None,
            ongoing_check_started: false,
            app_logo,
            textures: HashMap::new(),
            loading_images: HashSet::new(),
            failed_images: HashSet::new(),
            loading_details: HashSet::new(),
            force_refresh_keys: HashSet::new(),
            fetched_metadata: HashMap::new(),
            local_server,
            player_webview: None,
            player_web_context: None,
            player_webview_failed: false,
            is_player_fullscreen: false,
            is_always_on_top: false,
            esc_was_down: false,
            last_webview_bounds: None,
            ipc_tx,
            ipc_rx,
            detail_session_token: 0,
            player_loaded_token: None,
            player_sources_dirty: false,
            active_browser_url: None,
            kodik_loading_id: None,
            kodik_catalogs: HashMap::new(),
            al_episodes_key: None,
            al_episodes: Vec::new(),
            al_episodes_loading: false,
            al_episodes_error: None,
            pending_resume_episode: None,
            pending_resume_sec: 0,
            restored_player_source: storage::PLAYER_SOURCE_KODIK.to_string(),
            restored_preferred_dub: String::new(),
            restored_translation_id: String::new(),
            player_source_user_set_in_session: false,
            current_note_buffer: String::new(),
            current_note_dirty: false,
            note_save_deadline: None,
            request_host_focus: false,
            sort_order: SortOrder::DateAddedDesc,
            selected_genre: None,
            last_random_title: None,
            show_shiki_import_modal: false,
            shiki_import_nick: String::new(),
            shiki_import_busy: false,
            shiki_import_notice: None,
            shiki_import_tx,
            shiki_import_rx,
            show_refresh_modal: false,
            refresh_input: String::new(),
            refresh_target: None,
            related_tx,
            related_rx,
            related_loading_id: None,
            related_cache: HashMap::new(),
            calendar_tx,
            calendar_rx,
            calendar_loading: false,
            calendar_fetched: false,
            calendar_items: Vec::new(),
            calendar_error: None,
            selected_calendar_day: api::local_today_weekday(),
            use_grid_layout: true,
            open_collection_group: None,
            english_backfill_tx,
            english_backfill_rx,
            english_backfill_started: false,
            poster_queue_tx,
            profile,
            profile_loaded,
            profile_refresh_in_flight: None,
            avatar_tex,
            show_profile_window: false,
            profile_nick_buf,
            profile_busy: false,
            profile_notice: None,
            show_delete_account_confirm: false,
            delete_account_busy: false,
            selected_plan: "1m".to_string(),
            payment_poll_until: None,
            payment_next_poll: None,
            was_focused: true,
            admin_email_buf: String::new(),
            admin_duration_idx: 0,
            admin_busy: false,
            admin_notice: None,
            profile_tx,
            profile_rx,
            show_mark_window: false,
            mark_range_n: 1,
            tab_anim_at: Instant::now(),
            detail_anim_at: Instant::now(),
            show_friends_window: false,
            friends_list: Vec::new(),
            friends_search_buf: String::new(),
            friends_search_results: Vec::new(),
            friends_busy: false,
            friends_notice: None,
            selected_friend_uid: None,
            friend_detail_tab: 0,
            friend_avatars: HashMap::new(),
            friends_tx,
            friends_rx,
            last_friends_refresh: Instant::now() - Duration::from_secs(120),
            chat_friend_uid: None,
            chat_messages: Vec::new(),
            chat_input_buf: String::new(),
            chat_busy: false,
            chat_error: None,
            chat_last_poll: None,
            comments_release_key: None,
            comments_list: Vec::new(),
            comments_loading: false,
            comments_posting: false,
            comments_error: None,
            comments_input_buf: String::new(),
            app_prefs: {
                let p = storage::load_app_prefs();
                i18n::set_lang(i18n::Lang::from_code(&p.lang));
                p
            },
            garland: winter::GarlandState::new(),
            snow: winter::SnowState::new(),
            device_id,
            device_name,
            admin_2fa_token: None,
            two_fa_checking_device: need_startup_2fa,
            show_2fa_modal: false,
            two_fa_trust_device: true,
            two_fa_code_buf: String::new(),
            two_fa_busy: false,
            two_fa_notice: None,
            two_fa_action: "login".to_string(),
            two_fa_uid: startup_2fa_uid,
            two_fa_email: startup_2fa_email,
            pending_2fa_login,
            pending_admin_grant: None,
            two_fa_tx,
            two_fa_rx,
            last_auth_is_signup: false,
            bg_token_refresh_next: None,
            last_player_ep: 0,
            last_player_pos_sec: 0,
            last_player_dur_sec: 0,
            pending_cloud_flush_after_busy: false,
            last_cloud_progress_write: None,
            pending_current_watching_update: firebase::CurrentWatchingUpdate::Keep,
            current_watching_is_set: false,
            last_pushed_current_watching_key: None,
            player_session_had_change: false,
            was_minimized: false,
            shikimori_oauth,
            shiki_client_id_buf,
            shiki_client_secret_buf,
            shiki_code_buf: String::new(),
            shiki_oauth_busy: false,
            shiki_oauth_notice: None,
            shiki_oauth_tx,
            shiki_oauth_rx,
            promo_code_buf: String::new(),
            promo_busy: false,
            promo_notice: None,
            admin_generated_promo: None,
            admin_promo_max_uses_buf: "1".to_string(),
            admin_delete_promo_buf: String::new(),
            tg_id_buf,
            roulette_short_only: false,
            show_roulette_modal: false,
            roulette_candidates: Vec::new(),
            roulette_target_idx: 0,
            roulette_started_at: None,
            roulette_finished: false,
            applied_accent_theme: String::new(),
        };

        if need_startup_2fa {
            app.check_2fa_device_async(&cc.egui_ctx, false);
        } else if app.session.is_some() && app.firebase_cfg.is_configured() {
            app.refresh_profile_async(&cc.egui_ctx);
            app.auto_sync_async(&cc.egui_ctx);
            app.refresh_friends_async(&cc.egui_ctx);
            if startup_silent_2fa_check {
                app.check_2fa_device_async(&cc.egui_ctx, true);
            }
        }
        app.start_ongoing_check(&cc.egui_ctx);

        app
    }

    fn poll_background(&mut self, ctx: &egui::Context) {
        while let Ok(upd) = self.update_rx.try_recv() {
            self.available_update = upd;
        }

        while let Ok((req_id, outcome)) = self.search_rx.try_recv() {
            if req_id != self.latest_search_id {
                continue;
            }
            self.is_searching = false;
            match outcome {
                SearchOutcome::List(Ok(res)) => {
                    self.search_results = res.items;
                    self.search_error = res.warning;
                }
                SearchOutcome::List(Err(err)) => {
                    self.search_results.clear();
                    self.search_error = Some(err);
                }
                SearchOutcome::Direct(Ok(release)) => {
                    self.search_query.clear();
                    self.search_results.clear();
                    self.search_error = None;
                    self.debounce_deadline = None;
                    self.open_detail(ctx, release);
                }
                SearchOutcome::Direct(Err(err)) => {
                    self.search_results.clear();
                    self.search_error = Some(err);
                }
            }
        }

        while let Ok((url, res)) = self.image_rx.try_recv() {
            self.loading_images.remove(&url);
            match res {
                Ok(color_img) => {
                    let handle = ctx.load_texture(&url, color_img, TextureOptions::LINEAR);
                    self.textures.insert(url, handle);
                }
                Err(_) => {
                    self.failed_images.insert(url);
                }
            }
        }

        while let Ok((key, title_key, res)) = self.detail_rx.try_recv() {
            self.loading_details.remove(&key);
            let is_force = self.force_refresh_keys.remove(&key);
            let meta_opt = res.ok();
            self.fetched_metadata.insert(key.clone(), meta_opt.clone());
            if let Screen::Detail(ref r) = self.screen {
                if detail_cache_key(r) == key {
                    self.player_sources_dirty = true;
                }
            }

            if let Some(meta) = meta_opt {
                if is_force {
                    for u in [meta.poster_url.as_deref(), meta.thumb_url.as_deref()]
                        .into_iter()
                        .flatten()
                    {
                        self.textures.remove(u);
                        self.failed_images.remove(u);
                        storage::remove_cached_cover(u, meta.shikimori_id);
                    }
                }
                let mut new_sh_id: Option<u64> = meta.shikimori_id.filter(|&v| v > 0);
                let mut updated_detail_release: Option<AnimeRelease> = None;
                if let Screen::Detail(ref mut r) = self.screen {
                    let r_key = detail_cache_key(r);
                    if r_key == key {
                        if is_force {
                            overwrite_release_with_metadata(r, &meta);
                        } else {
                            apply_metadata_to_release(r, &meta);
                        }
                        if new_sh_id.is_none() {
                            new_sh_id = r.effective_shikimori_id();
                        }
                        updated_detail_release = Some(r.clone());
                        self.player_sources_dirty = true;
                    }
                }
                if let Some(updated_rel) = updated_detail_release {
                    if !self.player_source_user_set_in_session {
                        self.restore_player_source_for_release(&updated_rel);
                    } else {
                        let keys_after_meta = self.collect_player_source_keys(&updated_rel);
                        storage::save_local_player_source(
                            &keys_after_meta,
                            &self.restored_player_source,
                            &self.restored_preferred_dub,
                            &self.restored_translation_id,
                            firebase::now_unix(),
                        );
                    }
                    let new_comment_key = firebase::release_comment_key(&updated_rel);
                    if new_comment_key != self.comments_release_key {
                        self.comments_release_key = new_comment_key.clone();
                        self.comments_list.clear();
                        self.comments_error = None;
                        if let Some(ck) = new_comment_key {
                            self.fetch_release_comments_async(ctx, ck);
                        }
                    }
                }
                let mut updated = false;
                for w in &mut self.watched {
                    let w_key = storage::normalize_title_key(&w.title);
                    let matches = (!title_key.is_empty() && w_key == title_key)
                        || w_key == key
                        || (meta.shikimori_id.is_some()
                            && meta.shikimori_id == w.shikimori_id
                            && w.shikimori_id.is_some())
                        || (w.id > 0
                            && (key == format!("sh:{}", w.id) || key == format!("al:{}", w.id)));
                    if matches {
                        let changed = if is_force {
                            overwrite_watched_with_metadata(w, &meta)
                        } else {
                            apply_metadata_to_watched(w, &meta)
                        };
                        if changed {
                            updated = true;
                        }
                    }
                }
                if updated {
                    self.mark_dirty_and_save(ctx);
                }
                if let Some(id) = new_sh_id {
                    self.ensure_kodik_catalog(
                        ctx,
                        id,
                        meta.english_title.clone(),
                        meta.title.clone(),
                        meta.year,
                    );
                    self.ensure_related(ctx, id);
                }
                if is_force {
                    self.toast = Some((
                        "Данные тайтла обновлены".to_string(),
                        Instant::now() + Duration::from_secs(3),
                    ));
                }
            } else if is_force {
                self.toast = Some((
                    "Не удалось обновить данные тайтла".to_string(),
                    Instant::now() + Duration::from_secs(3),
                ));
            }
        }

        while let Ok((sh_id, res)) = self.related_rx.try_recv() {
            if self.related_loading_id == Some(sh_id) {
                self.related_loading_id = None;
            }
            if let Ok(list) = res {
                self.related_cache.insert(sh_id, list);
            } else {
                self.related_cache.entry(sh_id).or_default();
            }
        }

        while let Ok(res) = self.shiki_import_rx.try_recv() {
            self.shiki_import_busy = false;
            match res {
                Ok(entries) => {
                    let (added, updated) =
                        storage::merge_shikimori_import(entries, &mut self.watched);
                    if added > 0 || updated > 0 {
                        self.mark_dirty_and_save(ctx);
                    }
                    self.show_shiki_import_modal = false;
                    self.shiki_import_notice = None;
                    self.toast = Some((
                        format!("Импорт со Shikimori: добавлено {added}, обновлено {updated}"),
                        Instant::now() + Duration::from_secs(5),
                    ));
                }
                Err(err) => {
                    self.shiki_import_notice = Some((err, true));
                }
            }
        }

        while let Ok(res) = self.calendar_rx.try_recv() {
            self.calendar_loading = false;
            self.calendar_fetched = true;
            match res {
                Ok(items) => {
                    self.calendar_items = items;
                    self.calendar_error = None;
                }
                Err(err) => {
                    self.calendar_error = Some(err);
                }
            }
        }

        while let Ok(pairs) = self.english_backfill_rx.try_recv() {
            if !pairs.is_empty() {
                let map: HashMap<u64, String> = pairs.into_iter().collect();
                let mut changed = false;
                for entry in &mut self.watched {
                    if entry.english_title.as_deref().unwrap_or("").trim().is_empty() {
                        if let Some(sh_id) = entry.shikimori_id.filter(|&id| id > 0) {
                            if let Some(en) = map.get(&sh_id) {
                                entry.english_title = Some(en.clone());
                                changed = true;
                            }
                        }
                    }
                }
                if changed {
                    let _ = storage::save_watched(&self.watched);
                    ctx.request_repaint();
                }
            }
        }
        if !self.english_backfill_started && !self.watched.is_empty() {
            let missing_ids: Vec<u64> = self
                .watched
                .iter()
                .filter(|w| w.english_title.as_deref().unwrap_or("").trim().is_empty())
                .filter_map(|w| w.shikimori_id.filter(|&id| id > 0))
                .collect::<HashSet<_>>()
                .into_iter()
                .collect();
            self.english_backfill_started = true;
            if !missing_ids.is_empty() {
                let tx = self.english_backfill_tx.clone();
                let ctx_clone = ctx.clone();
                std::thread::spawn(move || {
                    let res = api::fetch_shikimori_english_titles_batch(&missing_ids);
                    let _ = tx.send(res);
                    ctx_clone.request_repaint();
                });
            }
        }

        while let Ok((key, res)) = self.episodes_rx.try_recv() {
            if self.al_episodes_key.as_deref() == Some(key.as_str()) {
                self.al_episodes_loading = false;
                match res {
                    Ok(eps) => {
                        self.al_episodes = eps;
                        self.al_episodes_error = None;

                        // Update total_episodes if still 0
                        if !self.al_episodes.is_empty() {
                            if let Screen::Detail(ref mut r) = self.screen {
                                if r.episodes_total.is_none() {
                                    r.episodes_total = Some(self.al_episodes.len() as u32);
                                }
                                let r_clone = r.clone();
                                if let Some(idx) = self.find_watched_index(&r_clone) {
                                    let ep_len = self.al_episodes.len() as u32;
                                    if self.watched[idx].effective_total_episodes() == 0 {
                                        self.watched[idx].total_episodes = ep_len;
                                        self.watched[idx].episodes_total = Some(ep_len);
                                        self.mark_dirty_and_save(ctx);
                                    }
                                }
                            }
                        }
                    }
                    Err(err) => {
                        self.al_episodes.clear();
                        self.al_episodes_error = Some(err);
                    }
                }
                self.player_sources_dirty = true;
            }
        }

        while let Ok((sh_id, res)) = self.kodik_rx.try_recv() {
            if self.kodik_loading_id == Some(sh_id) {
                self.kodik_loading_id = None;
            }
            self.kodik_catalogs.insert(sh_id, res);
            if let Screen::Detail(ref r) = self.screen {
                if r.effective_shikimori_id() == Some(sh_id) {
                    self.player_sources_dirty = true;
                }
            }
        }

        while let Ok(msg) = self.ipc_rx.try_recv() {
            match msg.as_str() {
                "enter_fullscreen" => self.set_player_fullscreen(ctx, true),
                "exit_fullscreen" => self.set_player_fullscreen(ctx, false),
                "toggle_fullscreen" => self.set_player_fullscreen(ctx, !self.is_player_fullscreen),
                other => {
                    match serde_json::from_str::<PlayerIpcEvent>(other) {
                        Ok(ev) => {
                            let active_anime_id = match &self.screen {
                                Screen::Detail(r) => r.id,
                                Screen::Home => 0,
                            };
                            if let Some(url) = ev.browser_url.as_deref().filter(|u| !u.trim().is_empty()) {
                                self.active_browser_url = Some(url.to_string());
                            }
                            match ev.kind.as_str() {
                                "playback_state" => {
                                    if ev.playing {
                                        self.mark_current_watching_active(
                                            ctx,
                                            ev.episode,
                                            ev.source.as_deref().unwrap_or("player"),
                                        );
                                    }
                                }
                                "progress" => {
                                    let pct = if ev.duration > 0 {
                                        (ev.time as f64 / ev.duration as f64) * 100.0
                                    } else {
                                        0.0
                                    };
                                    debug_log(&format!(
                                        "[LainyPlayer] event=timecode source={} anime_id={} episode={} sec={} duration={} percent={:.1}% timecode={} immediate={}",
                                        ev.source.as_deref().unwrap_or("unknown"),
                                        active_anime_id,
                                        ev.episode,
                                        ev.time,
                                        ev.duration,
                                        pct,
                                        format_timecode(ev.time),
                                        ev.immediate
                                    ));
                                    if ev.episode > 0 {
                                        if ev.episode != self.last_player_ep {
                                            self.last_player_ep = ev.episode;
                                            self.last_player_pos_sec = ev.time;
                                        } else if ev.time > 0 {
                                            self.last_player_pos_sec = ev.time;
                                        }
                                    }
                                    if ev.duration > 0 {
                                        self.last_player_dur_sec = ev.duration;
                                    }
                                    self.record_player_progress(
                                        ctx,
                                        ev.episode,
                                        ev.time,
                                        ev.duration,
                                        false,
                                        ev.immediate,
                                        false,
                                        false,
                                    );
                                }
                                "episode_watched" => {
                                    let pct = if ev.duration > 0 {
                                        (ev.time as f64 / ev.duration as f64) * 100.0
                                    } else {
                                        0.0
                                    };
                                    debug_log(&format!(
                                        "[LainyPlayer] event=watched_95 source={} anime_id={} episode={} sec={} duration={} percent={:.1}%",
                                        ev.source.as_deref().unwrap_or("unknown"),
                                        active_anime_id,
                                        ev.episode,
                                        ev.time,
                                        ev.duration,
                                        pct
                                    ));
                                    if ev.episode > 0 {
                                        self.last_player_ep = ev.episode;
                                        if ev.time > 0 {
                                            self.last_player_pos_sec = ev.time;
                                        }
                                        if ev.duration > 0 {
                                            self.last_player_dur_sec = ev.duration;
                                        }
                                        self.record_player_progress(
                                            ctx,
                                            ev.episode,
                                            ev.time,
                                            ev.duration,
                                            false,
                                            true,
                                            true,
                                            false,
                                        );
                                    }
                                }
                                "ended" => {
                                    let pct = if ev.duration > 0 {
                                        (ev.time as f64 / ev.duration as f64) * 100.0
                                    } else {
                                        100.0
                                    };
                                    debug_log(&format!(
                                        "[LainyPlayer] event=ended source={} anime_id={} episode={} sec={} duration={} percent={:.1}%",
                                        ev.source.as_deref().unwrap_or("unknown"),
                                        active_anime_id,
                                        ev.episode,
                                        ev.time,
                                        ev.duration,
                                        pct
                                    ));
                                    self.last_player_ep = ev.episode;
                                    self.last_player_pos_sec = 0;
                                    if ev.duration > 0 {
                                        self.last_player_dur_sec = ev.duration;
                                    }
                                    self.record_player_progress(
                                        ctx,
                                        ev.episode,
                                        ev.time,
                                        ev.duration,
                                        true,
                                        true,
                                        true,
                                        false,
                                    );
                                }
                                "op_skip" => {
                                    let pct = if ev.duration > 0 {
                                        (ev.from_sec as f64 / ev.duration as f64) * 100.0
                                    } else {
                                        0.0
                                    };
                                    debug_log(&format!(
                                        "[LainyPlayer] event=op_skip source={} anime_id={} episode={} sec={} to_sec={} duration={} percent={:.1}%",
                                        ev.source.as_deref().unwrap_or("unknown"),
                                        active_anime_id,
                                        ev.episode,
                                        ev.from_sec,
                                        ev.to_sec,
                                        ev.duration,
                                        pct
                                    ));
                                }
                                "auto_next" => {
                                    let pct = if ev.duration > 0 {
                                        (ev.time as f64 / ev.duration as f64) * 100.0
                                    } else {
                                        100.0
                                    };
                                    debug_log(&format!(
                                        "[LainyPlayer] event=auto_next source={} anime_id={} episode={} next_episode={} sec={} duration={} percent={:.1}%",
                                        ev.source.as_deref().unwrap_or("unknown"),
                                        active_anime_id,
                                        ev.episode,
                                        ev.next_episode,
                                        ev.time,
                                        ev.duration,
                                        pct
                                    ));
                                }
                                "debug_log" => {
                                    if let Some(m) = ev.message.as_deref() {
                                        if m.starts_with("[Lainy") {
                                            debug_log(m);
                                        } else {
                                            debug_log(&format!("[LainyPlayerJS] {m}"));
                                        }
                                    }
                                }
                                "episode_change" => {
                                    let ev_reason = ev
                                        .reason
                                        .as_deref()
                                        .map(str::trim)
                                        .filter(|s| !s.is_empty())
                                        .unwrap_or("manual");
                                    debug_log(&format!(
                                        "[LainyPlayer] event=episode_change anime_id={} episode={} source={:?} voice={:?} translation_id={:?} reason={}",
                                        active_anime_id, ev.episode, ev.source, ev.voice, ev.translation_id, ev_reason
                                    ));
                                    let has_voice = ev
                                        .voice
                                        .as_deref()
                                        .map(|v| !v.trim().is_empty())
                                        .unwrap_or(false);
                                    if ev.source.is_some() || has_voice {
                                        self.save_entry_player_source(
                                            ctx,
                                            ev.source.as_deref(),
                                            ev.voice.as_deref(),
                                            ev.translation_id.as_deref(),
                                            has_voice,
                                            ev_reason,
                                            false,
                                        );
                                    }
                                    if ev.episode != self.last_player_ep {
                                        self.last_player_ep = ev.episode;
                                        self.last_player_pos_sec = 0;
                                        self.last_player_dur_sec = 0;
                                    }
                                    self.record_player_progress(
                                        ctx,
                                        ev.episode,
                                        0,
                                        0,
                                        false,
                                        true,
                                        false,
                                        false,
                                    );
                                }
                                "voice_change" => {
                                    let ev_reason = ev
                                        .reason
                                        .as_deref()
                                        .map(str::trim)
                                        .filter(|s| !s.is_empty())
                                        .unwrap_or("manual");
                                    debug_log(&format!(
                                        "[LainyPlayer] event=voice_change anime_id={} episode={} sec={} duration={} source={:?} voice={:?} translation_id={:?} save_dub={} reason={}",
                                        active_anime_id,
                                        ev.episode,
                                        ev.time,
                                        ev.duration,
                                        ev.source,
                                        ev.voice,
                                        ev.translation_id,
                                        ev.save_dub,
                                        ev_reason
                                    ));
                                    self.save_entry_player_source(
                                        ctx,
                                        ev.source.as_deref(),
                                        ev.voice.as_deref(),
                                        ev.translation_id.as_deref(),
                                        ev.save_dub,
                                        ev_reason,
                                        ev_reason == "manual",
                                    );
                                    if ev.episode > 0 && ev.time > 0 {
                                        self.record_player_progress(
                                            ctx,
                                            ev.episode,
                                            ev.time,
                                            ev.duration,
                                            false,
                                            false,
                                            false,
                                            false,
                                        );
                                    }
                                }
                                "open_external" => {
                                    if let Some(url) = ev.browser_url.filter(|u| !u.trim().is_empty()) {
                                        open_in_browser(&url);
                                    }
                                }
                                "open_profile" => {
                                    if self.session.is_some() {
                                        self.show_profile_window = true;
                                        self.refresh_profile_async(ctx);
                                    } else {
                                        self.show_auth_window = true;
                                    }
                                }
                                _ => {}
                            }
                        }
                        Err(e) => {
                            debug_log(&format!("[LainyPlayer] IPC JSON parse error: {e} payload={other}"));
                        }
                    }
                }
            }
        }

        while let Ok((title_key, released_count, opt_total)) = self.ongoing_rx.try_recv() {
            let mut changed = false;
            for w in &mut self.watched {
                if storage::normalize_title_key(&w.title) == title_key
                    && normalize_status(&w.status) == STATUS_WATCHING
                {
                    if let Some(tot) = opt_total {
                        if tot > 0 && w.effective_total_episodes() == 0 {
                            w.total_episodes = tot;
                            w.episodes_total = Some(tot);
                            changed = true;
                        }
                    }
                    if released_count > 0 {
                        if w.known_released_episodes == 0 {
                            if w.current_episode > 0 && released_count > w.current_episode {
                                w.has_new_episode = true;
                            }
                            w.known_released_episodes = released_count;
                            changed = true;
                        } else if released_count > w.known_released_episodes {
                            w.known_released_episodes = released_count;
                            w.has_new_episode = true;
                            changed = true;
                        }
                    }
                }
            }
            if changed {
                self.mark_dirty_and_save(ctx);
            }
        }

        let esc_async_now = is_escape_pressed_for_this_process();
        let esc_async_edge = esc_async_now && !self.esc_was_down;
        self.esc_was_down = esc_async_now;

        if self.is_player_fullscreen {
            if ctx.input(|i| i.key_pressed(egui::Key::Escape)) || esc_async_edge {
                self.set_player_fullscreen(ctx, false);
            } else {
                ctx.request_repaint_after(Duration::from_millis(50));
            }
        }

        if let Some(deadline) = self.note_save_deadline {
            let now = Instant::now();
            if now >= deadline {
                self.flush_current_note(ctx);
            } else {
                ctx.request_repaint_after(deadline - now);
            }
        }

        if let Some((_, until)) = &self.toast {
            if Instant::now() >= *until {
                self.toast = None;
            }
        }

        while let Ok(msg) = self.shiki_oauth_rx.try_recv() {
            match msg {
                ShikimoriOAuthMsg::Connected(Ok(tokens)) => {
                    self.shiki_oauth_busy = false;
                    self.shiki_code_buf.clear();
                    self.shiki_client_id_buf = tokens.client_id.clone();
                    self.shiki_client_secret_buf = tokens.client_secret.clone();
                    self.shikimori_oauth = tokens;
                    let _ = storage::save_shikimori_oauth(&self.shikimori_oauth);
                    self.shiki_oauth_notice = Some((
                        format!("Подключено: {}", self.shikimori_oauth.nickname),
                        false,
                    ));
                    self.toast = Some((
                        format!("Shikimori подключён ({})", self.shikimori_oauth.nickname),
                        Instant::now() + Duration::from_secs(4),
                    ));
                }
                ShikimoriOAuthMsg::Connected(Err(err)) => {
                    self.shiki_oauth_busy = false;
                    self.shiki_oauth_notice = Some((err, true));
                }
                ShikimoriOAuthMsg::Refreshed(Ok(tokens)) => {
                    self.shiki_oauth_busy = false;
                    self.shikimori_oauth = tokens;
                    let _ = storage::save_shikimori_oauth(&self.shikimori_oauth);
                    self.shiki_oauth_notice =
                        Some(("Токен Shikimori обновлён".to_string(), false));
                }
                ShikimoriOAuthMsg::Refreshed(Err(err)) => {
                    self.shiki_oauth_busy = false;
                    self.shiki_oauth_notice = Some((err, true));
                }
                ShikimoriOAuthMsg::RateSynced(Ok(tokens)) => {
                    if tokens.shikimori_access_token != self.shikimori_oauth.shikimori_access_token
                        || tokens.expires_at_unix != self.shikimori_oauth.expires_at_unix
                    {
                        self.shikimori_oauth = tokens;
                        let _ = storage::save_shikimori_oauth(&self.shikimori_oauth);
                    }
                }
                ShikimoriOAuthMsg::RateSynced(Err(err)) => {
                    self.shiki_oauth_notice = Some((format!("Ошибка синхронизации: {err}"), true));
                }
            }
        }

        while let Ok(msg) = self.profile_rx.try_recv() {
            match msg {
                ProfileMsg::Loaded(Ok((fresh_sess, prof))) => {
                    self.profile_refresh_in_flight = None;
                    if self.session.as_ref().map(|s| s.user_id.as_str())
                        != Some(fresh_sess.user_id.as_str())
                    {
                        continue;
                    }
                    let was_loaded = self.profile_loaded;
                    let was_premium = self.profile.is_premium_active();
                    let _ = firebase::save_session(&fresh_sess);
                    self.session = Some(fresh_sess);
                    if !prof.avatar.is_empty() && prof.avatar != self.profile.avatar {
                        self.avatar_tex = load_avatar_texture(ctx, &prof.avatar);
                    } else if prof.avatar.is_empty() {
                        self.avatar_tex = None;
                    }
                    if self.profile_nick_buf.trim().is_empty() && !prof.nickname.is_empty() {
                        self.profile_nick_buf = prof.nickname.clone();
                    }
                    if self.tg_id_buf.trim().is_empty() && prof.telegram_id > 0 {
                        self.tg_id_buf = prof.telegram_id.to_string();
                    }
                    if !prof.language.is_empty() {
                        let norm = if prof.language.eq_ignore_ascii_case("en") {
                            i18n::Lang::En
                        } else if prof.language.eq_ignore_ascii_case("ru") {
                            i18n::Lang::Ru
                        } else {
                            i18n::current_lang()
                        };
                        if norm != i18n::current_lang() {
                            i18n::set_lang(norm);
                            self.app_prefs.lang = norm.code().to_string();
                            storage::save_app_prefs(&self.app_prefs);
                            self.player_sources_dirty = true;
                        }
                    }
                    self.profile = prof;
                    self.profile_loaded = true;
                    firebase::save_profile_cache(&self.profile);
                    self.profile_busy = false;
                    let eff_prem = self.profile.is_premium_active();
                    debug_log(&format!(
                        "[LainyPremium] PC profile applied: profile_loaded=true is_premium={} tier='{}' permanent={} expires_at_ms={} effectivePremium={} adsAllowed={}",
                        self.profile.is_premium,
                        self.profile.tier,
                        self.profile.permanent,
                        self.profile.expires_at_ms(),
                        eff_prem,
                        self.profile_loaded && !eff_prem,
                    ));
                    if eff_prem {
                        self.payment_poll_until = None;
                        self.payment_next_poll = None;
                    }
                    if !was_loaded {
                        self.sync_public_status_async(ctx, firebase::CurrentWatchingUpdate::Keep);
                    }
                    if !was_loaded || was_premium != eff_prem {
                        self.player_sources_dirty = true;
                        if was_premium != eff_prem && eff_prem {
                            self.toast = Some((
                                format!("Подписка «{}» активирована! Реклама отключена.", self.profile.tier_label()),
                                Instant::now() + Duration::from_secs(5),
                            ));
                        }
                    }
                }
                ProfileMsg::Loaded(Err(err)) => {
                    self.profile_refresh_in_flight = None;
                    self.profile_busy = false;
                    // Strictly keep profile_loaded=false on error so Yandex Ads NEVER initialize/render before real Firestore load!
                    debug_log(&format!(
                        "[LainyPremium] PC profile load FAILED: err='{}' -> keeping profile_loaded={} adsAllowed=false",
                        err, self.profile_loaded
                    ));
                    if self.show_profile_window {
                        self.profile_notice = Some((err, true));
                    }
                }
                ProfileMsg::Saved(Ok(fresh_sess)) => {
                    let _ = firebase::save_session(&fresh_sess);
                    self.session = Some(fresh_sess);
                    self.profile_busy = false;
                    self.profile_notice = Some(("Профиль сохранён".to_string(), false));
                }
                ProfileMsg::Saved(Err(err)) => {
                    self.profile_busy = false;
                    self.profile_notice = Some((err, true));
                }
                ProfileMsg::PaymentCreated(Ok((url, _pid))) => {
                    self.profile_busy = false;
                    open_in_browser(&url);
                    self.payment_poll_until = Some(Instant::now() + Duration::from_secs(600));
                    self.payment_next_poll = Some(Instant::now() + Duration::from_secs(5));
                    self.profile_notice = Some((
                        "Страница оплаты открыта в браузере. Статус обновится автоматически.".to_string(),
                        false,
                    ));
                }
                ProfileMsg::PaymentCreated(Err(err)) => {
                    self.profile_busy = false;
                    self.profile_notice = Some((err, true));
                }
                ProfileMsg::AdminResult(Ok(info)) => {
                    self.admin_busy = false;
                    self.pending_admin_grant = None;
                    self.admin_notice = Some((info, false));
                }
                ProfileMsg::AdminResult(Err(firebase::AdminGrantError::TokenExpired(err))) => {
                    self.admin_busy = false;
                    self.admin_2fa_token = None;
                    self.admin_notice = Some((
                        if i18n::is_en() { format!("{err} Requesting a new 2FA code...") } else { format!("{err} Запрашиваем новый 2FA-код...") },
                        true,
                    ));
                    self.open_2fa_for_admin_grant(ctx);
                }
                ProfileMsg::AdminResult(Err(firebase::AdminGrantError::Failed(err))) => {
                    self.admin_busy = false;
                    self.pending_admin_grant = None;
                    self.admin_notice = Some((err, true));
                }
                ProfileMsg::PromoRedeemed(Ok((fresh_sess, msg))) => {
                    self.promo_busy = false;
                    self.promo_code_buf.clear();
                    self.session = Some(fresh_sess.clone());
                    let _ = firebase::save_session(&fresh_sess);
                    self.promo_notice = Some((msg.clone(), false));
                    self.toast = Some((msg, Instant::now() + Duration::from_secs(5)));
                    self.refresh_profile_async(ctx);
                }
                ProfileMsg::PromoRedeemed(Err(err)) => {
                    self.promo_busy = false;
                    self.promo_notice = Some((err, true));
                }
                ProfileMsg::PromoCreated(Ok(code)) => {
                    self.admin_busy = false;
                    self.admin_generated_promo = Some(code.clone());
                    self.admin_notice = Some((format!("Промокод создан: {code}"), false));
                }
                ProfileMsg::PromoCreated(Err(firebase::AdminGrantError::TokenExpired(err))) => {
                    self.admin_busy = false;
                    self.admin_2fa_token = None;
                    self.admin_notice = Some((err, true));
                }
                ProfileMsg::PromoCreated(Err(firebase::AdminGrantError::Failed(err))) => {
                    self.admin_busy = false;
                    self.admin_notice = Some((err, true));
                }
                ProfileMsg::PromoDeleted(Ok(msg)) => {
                    self.admin_busy = false;
                    self.admin_delete_promo_buf.clear();
                    self.admin_notice = Some((msg, false));
                }
                ProfileMsg::PromoDeleted(Err(firebase::AdminGrantError::TokenExpired(err))) => {
                    self.admin_busy = false;
                    self.admin_2fa_token = None;
                    self.admin_notice = Some((err, true));
                }
                ProfileMsg::PromoDeleted(Err(firebase::AdminGrantError::Failed(err))) => {
                    self.admin_busy = false;
                    self.admin_notice = Some((err, true));
                }
                ProfileMsg::TelegramNotifySaved(Ok(fresh_sess)) => {
                    self.profile_busy = false;
                    self.session = Some(fresh_sess.clone());
                    let _ = firebase::save_session(&fresh_sess);
                    firebase::save_profile_cache(&self.profile);
                    self.profile_notice = Some((
                        "Настройки Telegram-уведомлений сохранены".to_string(),
                        false,
                    ));
                }
                ProfileMsg::TelegramNotifySaved(Err(err)) => {
                    self.profile_busy = false;
                    self.profile_notice = Some((err, true));
                }
                ProfileMsg::AccountDeleted(Ok(())) => {
                    self.delete_account_busy = false;
                    self.profile_busy = false;
                    self.show_delete_account_confirm = false;
                    self.show_profile_window = false;
                    self.show_friends_window = false;
                    firebase::clear_session();
                    firebase::reset_last_seen_throttle();
                    firebase::clear_profile_cache();
                    storage::clear_watched_cache();
                    storage::clear_sync_meta();
                    storage::clear_shikimori_oauth();
                    self.shikimori_oauth = storage::load_shikimori_oauth();
                    self.session = None;
                    self.is_dirty = false;
                    self.dirty_push_deadline = None;
                    self.pending_cloud_flush_after_busy = false;
                    self.last_cloud_progress_write = None;
                    self.pending_current_watching_update = firebase::CurrentWatchingUpdate::Keep;
                    self.current_watching_is_set = false;
                    self.last_pushed_current_watching_key = None;
                    self.player_session_had_change = false;
                    self.admin_2fa_token = None;
                    self.two_fa_checking_device = false;
                    self.pending_2fa_login = None;
                    self.pending_admin_grant = None;
                    self.show_2fa_modal = false;
                    self.profile = firebase::ProfileData::default();
                    self.profile_loaded = true;
                    self.avatar_tex = None;
                    self.watched.clear();
                    self.friends_list.clear();
                    self.friends_search_results.clear();
                    self.selected_friend_uid = None;
                    self.chat_friend_uid = None;
                    self.chat_messages.clear();
                    self.chat_input_buf.clear();
                    self.chat_error = None;
                    self.payment_poll_until = None;
                    self.payment_next_poll = None;
                    self.player_sources_dirty = true;
                    self.show_auth_window = true;
                    self.toast = Some((
                        "Аккаунт и все облачные данные безвозвратно удалены".to_string(),
                        Instant::now() + Duration::from_secs(6),
                    ));
                }
                ProfileMsg::AccountDeleted(Err(err)) => {
                    self.delete_account_busy = false;
                    self.profile_busy = false;
                    self.show_delete_account_confirm = false;
                    self.profile_notice = Some((err, true));
                }
            }
        }

        while let Ok(msg) = self.two_fa_rx.try_recv() {
            match msg {
                TwoFaMsg::DeviceChecked {
                    res: Ok(firebase::TwoFaCheckResult::Trusted(token)),
                    silent,
                } => {
                    self.two_fa_checking_device = false;
                    self.two_fa_busy = false;
                    self.admin_2fa_token = Some(token);
                    if !silent {
                        self.show_2fa_modal = false;
                        self.two_fa_code_buf.clear();
                        self.two_fa_notice = None;
                        if let Some(pending) = self.pending_2fa_login.take() {
                            let uid = pending.session.user_id.clone();
                            let email = pending.session.email.clone();
                            let trusted_until = storage::save_trusted_device(
                                &self.device_id,
                                &uid,
                                &email,
                                firebase::now_unix(),
                            );
                            let sess_for_fs = pending.session.clone();
                            self.complete_login_session(
                                ctx,
                                pending.session,
                                pending.cloud_entries,
                                pending.cloud_updated_at,
                                pending.from_startup,
                            );
                            self.push_trusted_device_to_firestore_async(sess_for_fs, trusted_until);
                        }
                    }
                }
                TwoFaMsg::DeviceChecked {
                    res: Ok(firebase::TwoFaCheckResult::Untrusted(_)),
                    silent,
                } => {
                    if silent {
                        // Do not interrupt user or reset local trust on background check.
                        continue;
                    }
                    self.two_fa_checking_device = false;
                    self.show_2fa_modal = true;
                    self.send_2fa_code_async(ctx, "login");
                }
                TwoFaMsg::DeviceChecked { res: Err(err), silent } => {
                    if silent {
                        // Never reset local passed-2FA status on temporary network errors.
                        continue;
                    }
                    self.two_fa_checking_device = false;
                    // If device is already locally trusted, allow offline/cached entry without re-prompting 2FA.
                    if let Some(ref pending) = self.pending_2fa_login {
                        if storage::is_device_locally_trusted(
                            &self.device_id,
                            &pending.session.user_id,
                            &pending.session.email,
                            firebase::now_unix(),
                        ) {
                            let pending = self.pending_2fa_login.take().unwrap();
                            self.show_2fa_modal = false;
                            self.two_fa_busy = false;
                            self.complete_login_session(
                                ctx,
                                pending.session,
                                pending.cloud_entries,
                                pending.cloud_updated_at,
                                pending.from_startup,
                            );
                            continue;
                        }
                    }
                    self.show_2fa_modal = true;
                    self.two_fa_busy = false;
                    self.two_fa_notice = Some((firebase::sanitize_error_text(&err), true));
                    self.send_2fa_code_async(ctx, "login");
                }
                TwoFaMsg::CodeSent(Ok(resolved_uid)) => {
                    self.two_fa_busy = false;
                    if !resolved_uid.is_empty() {
                        self.two_fa_uid = resolved_uid;
                    }
                    self.two_fa_notice = Some((
                        i18n::tr("6-значный код отправлен на Email / в Telegram (действует 3 минуты).", "6-digit code sent to Email / Telegram (valid for 3 minutes).").to_string(),
                        false,
                    ));
                }
                TwoFaMsg::CodeSent(Err(err)) => {
                    self.two_fa_busy = false;
                    self.two_fa_notice = Some((firebase::sanitize_error_text(&err), true));
                }
                TwoFaMsg::Verified(Ok(token)) => {
                    self.two_fa_busy = false;
                    self.admin_2fa_token = Some(token);
                    self.show_2fa_modal = false;
                    self.two_fa_code_buf.clear();
                    self.two_fa_notice = None;

                    let trust_device = self.two_fa_trust_device;

                    if let Some(pending) = self.pending_2fa_login.take() {
                        let uid = pending.session.user_id.clone();
                        let email = pending.session.email.clone();
                        let sess_for_fs = pending.session.clone();
                        if trust_device {
                            let trusted_until = storage::save_trusted_device(
                                &self.device_id,
                                &uid,
                                &email,
                                firebase::now_unix(),
                            );
                            self.push_trusted_device_to_firestore_async(sess_for_fs, trusted_until);
                        }
                        self.complete_login_session(
                            ctx,
                            pending.session,
                            pending.cloud_entries,
                            pending.cloud_updated_at,
                            pending.from_startup,
                        );
                        self.toast = Some((
                            i18n::tr("2FA подтверждена. Добро пожаловать!", "2FA verified. Welcome!").to_string(),
                            Instant::now() + Duration::from_secs(3),
                        ));
                    } else if trust_device {
                        if let Some(sess) = self.session.clone() {
                            let trusted_until = storage::save_trusted_device(
                                &self.device_id,
                                &sess.user_id,
                                &sess.email,
                                firebase::now_unix(),
                            );
                            self.push_trusted_device_to_firestore_async(sess, trusted_until);
                        }
                    }

                    if let Some(req) = self.pending_admin_grant.clone() {
                        self.execute_admin_grant_with_token(ctx, req);
                    }
                }
                TwoFaMsg::Verified(Err(err)) => {
                    self.two_fa_busy = false;
                    self.two_fa_notice = Some((firebase::sanitize_error_text(&err), true));
                }
            }
        }

        while let Ok(msg) = self.friends_rx.try_recv() {
            match msg {
                FriendsMsg::ListLoaded(Ok((fresh_sess, list))) => {
                    let _ = firebase::save_session(&fresh_sess);
                    self.session = Some(fresh_sess);
                    for f in &list {
                        if !f.avatar_b64.is_empty() && !self.friend_avatars.contains_key(&f.uid) {
                            if let Some(tex) = load_avatar_texture(ctx, &f.avatar_b64) {
                                self.friend_avatars.insert(f.uid.clone(), tex);
                            }
                        }
                    }
                    self.friends_list = list;
                    self.friends_busy = false;
                    self.last_friends_refresh = Instant::now();
                }
                FriendsMsg::ListLoaded(Err(err)) => {
                    self.friends_busy = false;
                    if self.show_friends_window {
                        self.friends_notice = Some((err, true));
                    }
                }
                FriendsMsg::SearchLoaded(Ok((fresh_sess, results))) => {
                    let _ = firebase::save_session(&fresh_sess);
                    self.session = Some(fresh_sess);
                    for f in &results {
                        if !f.avatar_b64.is_empty() && !self.friend_avatars.contains_key(&f.uid) {
                            if let Some(tex) = load_avatar_texture(ctx, &f.avatar_b64) {
                                self.friend_avatars.insert(f.uid.clone(), tex);
                            }
                        }
                    }
                    self.friends_busy = false;
                    if results.is_empty() {
                        self.friends_notice = Some(("Пользователи не найдены.".to_string(), false));
                    } else {
                        self.friends_notice = None;
                    }
                    self.friends_search_results = results;
                }
                FriendsMsg::SearchLoaded(Err(err)) => {
                    self.friends_busy = false;
                    self.friends_notice = Some((err, true));
                }
                FriendsMsg::ActionDone(Ok((fresh_sess, info))) => {
                    let _ = firebase::save_session(&fresh_sess);
                    self.session = Some(fresh_sess);
                    self.friends_busy = false;
                    self.friends_notice = Some((info, false));
                    self.refresh_friends_async(ctx);
                }
                FriendsMsg::ActionDone(Err(err)) => {
                    self.friends_busy = false;
                    self.friends_notice = Some((err, true));
                }
                FriendsMsg::PublicStatusPushed(Ok(fresh_sess)) => {
                    let _ = firebase::save_session(&fresh_sess);
                    self.session = Some(fresh_sess);
                }
                FriendsMsg::PublicStatusPushed(Err(_)) => {}
                FriendsMsg::ChatLoaded(fuid, Ok((fresh_sess, msgs))) => {
                    let _ = firebase::save_session(&fresh_sess);
                    self.session = Some(fresh_sess);
                    if self.chat_friend_uid.as_deref() == Some(fuid.as_str()) {
                        self.chat_messages = msgs;
                        self.chat_busy = false;
                        self.chat_error = None;
                        self.chat_last_poll = Some(Instant::now());
                    }
                }
                FriendsMsg::ChatLoaded(fuid, Err(err)) => {
                    if self.chat_friend_uid.as_deref() == Some(fuid.as_str()) {
                        self.chat_busy = false;
                        self.chat_error = Some(err);
                    }
                }
                FriendsMsg::ChatSent(fuid, Ok((fresh_sess, msg))) => {
                    let _ = firebase::save_session(&fresh_sess);
                    self.session = Some(fresh_sess);
                    if self.chat_friend_uid.as_deref() == Some(fuid.as_str()) {
                        self.chat_busy = false;
                        self.chat_error = None;
                        self.chat_messages.push(msg);
                        self.chat_last_poll = Some(Instant::now());
                    }
                }
                FriendsMsg::ChatSent(fuid, Err(err)) => {
                    if self.chat_friend_uid.as_deref() == Some(fuid.as_str()) {
                        self.chat_busy = false;
                        self.chat_error = Some(err);
                    }
                }
                FriendsMsg::CommentsLoaded(rkey, Ok((maybe_sess, list))) => {
                    if let Some(fresh_sess) = maybe_sess {
                        let _ = firebase::save_session(&fresh_sess);
                        self.session = Some(fresh_sess);
                    }
                    if self.comments_release_key.as_deref() == Some(rkey.as_str()) {
                        self.comments_list = list;
                        self.comments_loading = false;
                        self.comments_error = None;
                    }
                }
                FriendsMsg::CommentsLoaded(rkey, Err(err)) => {
                    if self.comments_release_key.as_deref() == Some(rkey.as_str()) {
                        self.comments_loading = false;
                        self.comments_error = Some(err);
                    }
                }
                FriendsMsg::CommentPosted(rkey, Ok((fresh_sess, comment))) => {
                    let _ = firebase::save_session(&fresh_sess);
                    self.session = Some(fresh_sess);
                    if self.comments_release_key.as_deref() == Some(rkey.as_str()) {
                        self.comments_posting = false;
                        self.comments_error = None;
                        self.comments_input_buf.clear();
                        self.comments_list.insert(0, comment);
                    }
                }
                FriendsMsg::CommentPosted(rkey, Err(err)) => {
                    if self.comments_release_key.as_deref() == Some(rkey.as_str()) {
                        self.comments_posting = false;
                        self.comments_error = Some(err);
                    }
                }
                FriendsMsg::CommentDeleted(rkey, cid, Ok(fresh_sess)) => {
                    let _ = firebase::save_session(&fresh_sess);
                    self.session = Some(fresh_sess);
                    if self.comments_release_key.as_deref() == Some(rkey.as_str()) {
                        self.comments_list.retain(|c| c.id != cid);
                    }
                }
                FriendsMsg::CommentDeleted(rkey, _cid, Err(err)) => {
                    if self.comments_release_key.as_deref() == Some(rkey.as_str()) {
                        self.comments_error = Some(err);
                    }
                }
            }
        }

        if self.show_friends_window && self.session.is_some() {
            if let Some(chat_uid) = self.chat_friend_uid.clone() {
                let need_poll = !self.chat_busy
                    && self
                        .chat_last_poll
                        .map(|t| t.elapsed() >= Duration::from_secs(4))
                        .unwrap_or(true);
                if need_poll {
                    self.fetch_chat_messages_async(ctx, chat_uid);
                }
                ctx.request_repaint_after(Duration::from_secs(4));
            }
        }

        if self.show_friends_window
            && self.session.is_some()
            && !self.friends_busy
            && self.last_friends_refresh.elapsed() >= Duration::from_secs(45)
        {
            self.refresh_friends_async(ctx);
        }

        // Refresh subscription status on window focus regain or active payment polling
        let is_focused = ctx.input(|i| i.viewport().focused.unwrap_or(true));
        if is_focused && !self.was_focused && self.session.is_some()
            && (self.payment_poll_until.is_some() || self.show_profile_window)
        {
            self.refresh_profile_async(ctx);
        }
        self.was_focused = is_focused;

        if let Some(until) = self.payment_poll_until {
            let now = Instant::now();
            if now >= until {
                self.payment_poll_until = None;
                self.payment_next_poll = None;
            } else if let Some(next_t) = self.payment_next_poll {
                if now >= next_t {
                    self.payment_next_poll = Some(now + Duration::from_secs(5));
                    self.refresh_profile_async(ctx);
                } else {
                    ctx.request_repaint_after(next_t - now);
                }
            }
        }

        while let Ok(msg) = self.firebase_rx.try_recv() {
            match msg {
                FirebaseMsg::AuthSuccess {
                    session,
                    cloud_entries,
                    cloud_updated_at,
                } => {
                    self.auth_busy = false;
                    self.auth_password.clear();
                    if firebase::is_admin_email(&session.email) {
                        self.show_auth_window = false;
                        self.auth_notice = None;
                        self.two_fa_uid = session.user_id.clone();
                        self.two_fa_email = session.email.clone();
                        self.two_fa_code_buf.clear();
                        self.two_fa_notice = None;
                        if storage::is_device_locally_trusted(
                            &self.device_id,
                            &session.user_id,
                            &session.email,
                            firebase::now_unix(),
                        ) {
                            self.complete_login_session(
                                ctx,
                                session,
                                cloud_entries,
                                cloud_updated_at,
                                false,
                            );
                            self.check_2fa_device_async(ctx, true);
                        } else {
                            self.pending_2fa_login = Some(Pending2FALogin {
                                session,
                                cloud_entries,
                                cloud_updated_at,
                                from_startup: false,
                            });
                            self.show_2fa_modal = false;
                            self.two_fa_checking_device = true;
                            self.check_2fa_device_async(ctx, false);
                        }
                    } else {
                        self.complete_login_session(
                            ctx,
                            session,
                            cloud_entries,
                            cloud_updated_at,
                            false,
                        );
                    }
                }
                FirebaseMsg::AuthError(err) => {
                    self.auth_busy = false;
                    self.auth_notice = Some((firebase::sanitize_error_text(&err), true));
                }
                FirebaseMsg::ResetSent(msg_text) => {
                    self.auth_busy = false;
                    self.auth_notice = Some((msg_text, false));
                }
                FirebaseMsg::SyncPullSuccess {
                    session,
                    cloud_entries,
                    cloud_updated_at,
                } => {
                    self.cloud_busy = false;
                    let _ = firebase::save_session(&session);
                    self.session = Some(session);
                    self.refresh_profile_async(ctx);

                    let cloud_items = cloud_entries.unwrap_or_default();
                    let merge = storage::merge_watched_for_sync(
                        "pull",
                        &self.watched,
                        self.local_updated_at,
                        self.is_dirty,
                        &cloud_items,
                        cloud_updated_at,
                    );
                    for line in &merge.logs {
                        debug_log(line);
                    }
                    if merge.local_changed || self.watched.len() != merge.entries.len() {
                        self.watched = merge.entries;
                        let _ = storage::save_watched(&self.watched);
                        storage::sync_local_playback_timecodes_from_entries(&self.watched);
                                        storage::sync_local_player_sources_from_entries(&self.watched);
                        self.sync_note_buffer_from_watched();
                    }
                    self.local_updated_at = merge.merged_updated_at;
                    storage::save_sync_meta(&storage::SyncMeta {
                        local_updated_at: self.local_updated_at,
                        last_synced_at: firebase::now_unix(),
                    });
                    if merge.cloud_needs_push {
                        self.is_dirty = true;
                        self.dirty_push_deadline = None;
                        self.push_cloud_async(ctx);
                    } else {
                        self.is_dirty = false;
                        self.dirty_push_deadline = None;
                        let hhmm = local_hh_mm();
                        self.last_sync_hhmm = Some(hhmm.clone());
                        self.cloud_status = Some(format!("Автосинхронизация • {hhmm}"));
                    }
                    if !self.watched.is_empty() {
                        self.start_ongoing_check(ctx);
                    }
                }
                FirebaseMsg::AutoSyncPulled {
                    session,
                    cloud_entries,
                    cloud_updated_at,
                } => {
                    self.cloud_busy = false;
                    let _ = firebase::save_session(&session);
                    self.session = Some(session);
                    self.refresh_profile_async(ctx);
                    let merge = storage::merge_watched_for_sync(
                        "auto_sync_apply",
                        &self.watched,
                        self.local_updated_at,
                        self.is_dirty,
                        &cloud_entries,
                        cloud_updated_at,
                    );
                    for line in &merge.logs {
                        debug_log(line);
                    }
                    if merge.local_changed || self.watched.len() != merge.entries.len() {
                        self.watched = merge.entries;
                        let _ = storage::save_watched(&self.watched);
                        storage::sync_local_playback_timecodes_from_entries(&self.watched);
                                        storage::sync_local_player_sources_from_entries(&self.watched);
                        self.sync_note_buffer_from_watched();
                    }
                    self.local_updated_at = merge.merged_updated_at;
                    if !merge.cloud_needs_push {
                        self.is_dirty = false;
                        self.dirty_push_deadline = None;
                    }
                    storage::save_sync_meta(&storage::SyncMeta {
                        local_updated_at: self.local_updated_at,
                        last_synced_at: firebase::now_unix(),
                    });
                    let hhmm = local_hh_mm();
                    self.last_sync_hhmm = Some(hhmm.clone());
                    self.cloud_status = Some(format!("Автосинхронизация • {hhmm}"));
                    if merge.cloud_needs_push {
                        self.is_dirty = true;
                        self.push_cloud_async(ctx);
                    } else if !self.watched.is_empty() {
                        self.start_ongoing_check(ctx);
                    }
                }
                FirebaseMsg::AutoSyncUpToDate(session) => {
                    self.cloud_busy = false;
                    let _ = firebase::save_session(&session);
                    self.session = Some(session);
                    let hhmm = local_hh_mm();
                    self.last_sync_hhmm = Some(hhmm.clone());
                    self.cloud_status = Some(format!("Автосинхронизация • {hhmm}"));
                    debug_log(&format!(
                        "[LainySync] auto_sync_up_to_date local_updated_at={}",
                        self.local_updated_at
                    ));
                }
                FirebaseMsg::SyncPushSuccess {
                    session,
                    pushed_at,
                    sent_local_updated_at,
                    merged_entries,
                    merged_local_changed,
                } => {
                    self.cloud_busy = false;
                    let _ = firebase::save_session(&session);
                    self.session = Some(session);
                    self.last_cloud_progress_write = Some(Instant::now());
                    if self.local_updated_at <= sent_local_updated_at {
                        if merged_local_changed {
                            self.watched = merged_entries;
                            let _ = storage::save_watched(&self.watched);
                            storage::sync_local_playback_timecodes_from_entries(&self.watched);
                                        storage::sync_local_player_sources_from_entries(&self.watched);
                            self.sync_note_buffer_from_watched();
                        }
                        self.local_updated_at = self.local_updated_at.max(pushed_at);
                        self.is_dirty = false;
                        self.dirty_push_deadline = None;
                    } else if merged_local_changed {
                        let rec = storage::merge_watched_for_sync(
                            "push_reconcile",
                            &self.watched,
                            self.local_updated_at,
                            true,
                            &merged_entries,
                            pushed_at,
                        );
                        for line in &rec.logs {
                            debug_log(line);
                        }
                        if rec.local_changed {
                            self.watched = rec.entries;
                            let _ = storage::save_watched(&self.watched);
                            storage::sync_local_playback_timecodes_from_entries(&self.watched);
                                        storage::sync_local_player_sources_from_entries(&self.watched);
                            self.sync_note_buffer_from_watched();
                        }
                    }
                    storage::save_sync_meta(&storage::SyncMeta {
                        local_updated_at: self.local_updated_at,
                        last_synced_at: firebase::now_unix(),
                    });
                    let hhmm = local_hh_mm();
                    self.last_sync_hhmm = Some(hhmm.clone());
                    self.cloud_status = Some(format!("Автосинхронизация • {hhmm}"));
                    debug_log(&format!(
                        "[LainySync] push_success pushed_at={} local_updated_at={} remaining_dirty={}",
                        pushed_at, self.local_updated_at, self.is_dirty
                    ));
                    if self.pending_cloud_flush_after_busy && self.is_dirty {
                        self.pending_cloud_flush_after_busy = false;
                        self.flush_cloud_progress_if_dirty(ctx);
                    }
                }
                FirebaseMsg::SyncError(err) => {
                    self.cloud_busy = false;
                    let clean_err = firebase::sanitize_error_text(&err);
                    debug_log(&format!("[LainySync] sync_error err='{clean_err}'"));
                    self.cloud_status = Some(format!("Офлайн ({clean_err})"));
                    // Never log out on temporary network error: retry token refresh & sync in background.
                    if firebase::is_network_error(&clean_err) && self.session.is_some() {
                        self.bg_token_refresh_next =
                            Some(Instant::now() + Duration::from_secs(30));
                    }
                }
            }
        }

        if let Some(next_retry) = self.bg_token_refresh_next {
            if Instant::now() >= next_retry {
                self.bg_token_refresh_next = None;
                if self.session.is_some() && self.firebase_cfg.is_configured() && !self.cloud_busy {
                    self.auto_sync_async(ctx);
                    self.refresh_profile_async(ctx);
                }
            } else {
                ctx.request_repaint_after(Duration::from_secs(5));
            }
        }

        while let Ok(()) = self.auto_sync_rx.try_recv() {
            if self.session.is_some() && self.firebase_cfg.is_configured() && !self.cloud_busy {
                self.auto_sync_async(ctx);
            }
        }

        if let Some(deadline) = self.dirty_push_deadline {
            let now = Instant::now();
            if now >= deadline {
                self.dirty_push_deadline = None;
                if self.is_dirty
                    && !self.cloud_busy
                    && self.session.is_some()
                    && self.firebase_cfg.is_configured()
                {
                    self.push_cloud_async(ctx);
                }
            } else {
                ctx.request_repaint_after(deadline - now);
            }
        }

        if let Some(deadline) = self.debounce_deadline {
            let now = Instant::now();
            if now >= deadline {
                self.debounce_deadline = None;
                self.trigger_search(ctx);
            } else {
                ctx.request_repaint_after(deadline - now);
            }
        }
    }

    fn trigger_search(&mut self, ctx: &egui::Context) {
        let query = self.search_query.trim().to_string();
        let direct = api::parse_direct_lookup(&query);

        if direct.is_none() && query.chars().count() < 3 {
            self.is_searching = false;
            self.search_results.clear();
            self.search_error = None;
            return;
        }

        self.latest_search_id += 1;
        let req_id = self.latest_search_id;
        self.is_searching = true;
        self.search_error = None;

        let tx = self.search_tx.clone();
        let ctx_clone = ctx.clone();

        thread::spawn(move || {
            let outcome = if let Some(lookup) = direct {
                SearchOutcome::Direct(api::fetch_release_by_direct_lookup(&lookup))
            } else {
                SearchOutcome::List(api::search_releases(&query))
            };
            let _ = tx.send((req_id, outcome));
            ctx_clone.request_repaint();
        });
    }

    fn get_or_load_poster(
        &mut self,
        ctx: &egui::Context,
        url: &str,
        shikimori_id: Option<u64>,
        is_thumb: bool,
        title: Option<&str>,
        english_title: Option<&str>,
        year: Option<u32>,
        extra_fallback_url: Option<&str>,
    ) -> ImageState<'_> {
        let cache_key = format!(
            "{}|sh={}|t={}",
            url,
            shikimori_id.unwrap_or(0),
            if is_thumb { 1 } else { 0 }
        );
        if self.textures.contains_key(&cache_key) {
            return ImageState::Loaded(&self.textures[&cache_key]);
        }
        if self.failed_images.contains(&cache_key) {
            return ImageState::Failed;
        }
        if !self.loading_images.contains(&cache_key) {
            self.loading_images.insert(cache_key.clone());
            let _ = self.poster_queue_tx.send(PosterJob {
                cache_key,
                url: url.to_string(),
                shikimori_id,
                is_thumb,
                title: title.map(str::to_string),
                english_title: english_title.map(str::to_string),
                year,
                extra_fallback_url: extra_fallback_url.map(str::to_string),
            });
        }
        ImageState::Loading
    }

    fn get_or_load_image_cached(
        &mut self,
        ctx: &egui::Context,
        url: &str,
        shikimori_id: Option<u64>,
        is_thumb: bool,
    ) -> ImageState<'_> {
        self.get_or_load_poster(ctx, url, shikimori_id, is_thumb, None, None, None, None)
    }

    fn get_or_load_image(&mut self, ctx: &egui::Context, url: &str) -> ImageState<'_> {
        self.get_or_load_image_cached(ctx, url, None, true)
    }

    fn ensure_metadata(&mut self, ctx: &egui::Context, release: &AnimeRelease) -> bool {
        let key = detail_cache_key(release);
        if self.fetched_metadata.contains_key(&key) {
            return false;
        }
        if !self.loading_details.contains(&key) {
            self.loading_details.insert(key.clone());
            let tx = self.detail_tx.clone();
            let ctx_clone = ctx.clone();
            let title = release.display_title().to_string();
            let title_key = storage::normalize_title_key(&title);
            let eng = release.name.english.clone();
            let source = release.source;
            let id = release.id;
            let sh_id = release.effective_shikimori_id();
            let year = release.year;
            thread::spawn(move || {
                let res =
                    api::fetch_anime_metadata(&title, eng.as_deref(), source, id, sh_id, year);
                let _ = tx.send((key, title_key, res));
                ctx_clone.request_repaint();
            });
        }
        true
    }

    fn force_refresh_metadata(
        &mut self,
        ctx: &egui::Context,
        release: &AnimeRelease,
        override_input: Option<String>,
    ) {
        let key = detail_cache_key(release);
        self.fetched_metadata.remove(&key);
        self.loading_details.remove(&key);
        self.force_refresh_keys.insert(key.clone());
        self.loading_details.insert(key.clone());

        let old_sh_id = release.effective_shikimori_id();
        if let Some(id) = old_sh_id {
            self.kodik_catalogs.remove(&id);
            self.related_cache.remove(&id);
        }

        if let Some(old) = release.poster_full_url() {
            self.textures.remove(&old);
            self.failed_images.remove(&old);
            storage::remove_cached_cover(&old, old_sh_id);
        }
        if let Some(old_t) = release.poster_thumb_url() {
            self.textures.remove(&old_t);
            self.failed_images.remove(&old_t);
            storage::remove_cached_cover(&old_t, old_sh_id);
        }

        let tx = self.detail_tx.clone();
        let ctx_clone = ctx.clone();
        let orig_title = release.display_title().to_string();
        let title_key = storage::normalize_title_key(&orig_title);
        let eng = release.name.english.clone();
        let source = release.source;
        let id = release.id;
        let year = release.year;
        let trimmed_override = override_input
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty());

        thread::spawn(move || {
            let res = if let Some(ref inp) = trimmed_override {
                match api::parse_direct_lookup(inp) {
                    Some(api::DirectLookup::ShikimoriId(direct_id)) => {
                        api::fetch_shikimori_details(direct_id)
                    }
                    _ => api::fetch_anime_metadata(inp, None, AnimeSource::AniLiberty, 0, None, None),
                }
            } else {
                api::fetch_anime_metadata(&orig_title, eng.as_deref(), source, id, old_sh_id, year)
            };
            let _ = tx.send((key, title_key, res));
            ctx_clone.request_repaint();
        });
    }

    fn ensure_related(&mut self, ctx: &egui::Context, sh_id: u64) {
        if sh_id == 0
            || self.related_cache.contains_key(&sh_id)
            || self.related_loading_id == Some(sh_id)
        {
            return;
        }
        self.related_loading_id = Some(sh_id);
        let tx = self.related_tx.clone();
        let ctx_clone = ctx.clone();
        thread::spawn(move || {
            let res = api::fetch_shikimori_related(sh_id);
            let _ = tx.send((sh_id, res));
            ctx_clone.request_repaint();
        });
    }

    fn ensure_calendar(&mut self, ctx: &egui::Context, force: bool) {
        if self.calendar_loading || (self.calendar_fetched && !force) {
            return;
        }
        self.calendar_loading = true;
        self.calendar_error = None;
        let tx = self.calendar_tx.clone();
        let ctx_clone = ctx.clone();
        thread::spawn(move || {
            let res = api::fetch_shikimori_calendar();
            let _ = tx.send(res);
            ctx_clone.request_repaint();
        });
    }

    fn start_shikimori_import(&mut self, ctx: &egui::Context) {
        let nick = self.shiki_import_nick.trim().to_string();
        if nick.is_empty() {
            self.shiki_import_notice =
                Some(("Введите никнейм пользователя Shikimori.".to_string(), true));
            return;
        }
        self.shiki_import_busy = true;
        self.shiki_import_notice = None;
        let tx = self.shiki_import_tx.clone();
        let ctx_clone = ctx.clone();
        thread::spawn(move || {
            let res = api::fetch_shikimori_user_list(&nick);
            let _ = tx.send(res);
            ctx_clone.request_repaint();
        });
    }

    fn ensure_al_episodes(&mut self, ctx: &egui::Context, release: &AnimeRelease) {
        let key = detail_cache_key(release);
        if self.al_episodes_key.as_deref() == Some(key.as_str()) {
            return;
        }
        self.al_episodes_key = Some(key.clone());
        self.al_episodes.clear();
        self.al_episodes_error = None;
        self.al_episodes_loading = true;
        self.player_sources_dirty = true;

        let tx = self.episodes_tx.clone();
        let ctx_clone = ctx.clone();
        let title = release.display_title().to_string();
        let eng = release.name.english.clone();
        let source = release.source;
        let id = release.id;
        thread::spawn(move || {
            let res = api::fetch_aniliberty_episodes(&title, eng.as_deref(), source, id);
            let _ = tx.send((key, res));
            ctx_clone.request_repaint();
        });
    }

    fn ensure_kodik_catalog(
        &mut self,
        ctx: &egui::Context,
        sh_id: u64,
        title_orig: Option<String>,
        title_ru: Option<String>,
        year: Option<u32>,
    ) {
        if self.kodik_catalogs.contains_key(&sh_id) || self.kodik_loading_id == Some(sh_id) {
            return;
        }
        self.kodik_loading_id = Some(sh_id);
        self.player_sources_dirty = true;
        let tx = self.kodik_tx.clone();
        let ctx_clone = ctx.clone();
        thread::spawn(move || {
            let res = api::fetch_kodik_catalog_with_titles(
                &sh_id.to_string(),
                title_orig.as_deref(),
                title_ru.as_deref(),
                year,
            );
            let _ = tx.send((sh_id, res));
            ctx_clone.request_repaint();
        });
    }

    fn start_ongoing_check(&mut self, ctx: &egui::Context) {
        let watching_list: Vec<WatchedEntry> = self
            .watched
            .iter()
            .filter(|w| normalize_status(&w.status) == STATUS_WATCHING)
            .cloned()
            .collect();
        if watching_list.is_empty() {
            return;
        }
        self.ongoing_check_started = true;
        let tx = self.ongoing_tx.clone();
        let ctx_clone = ctx.clone();
        thread::spawn(move || {
            for entry in watching_list {
                if let Some((released, opt_total)) = api::fetch_released_episodes_count(&entry) {
                    let key = storage::normalize_title_key(&entry.title);
                    if tx.send((key, released, opt_total)).is_err() {
                        break;
                    }
                    ctx_clone.request_repaint();
                }
                thread::sleep(Duration::from_millis(250));
            }
        });
    }

    fn set_player_fullscreen(&mut self, ctx: &egui::Context, enabled: bool) {
        if self.is_player_fullscreen != enabled {
            self.is_player_fullscreen = enabled;
            ctx.send_viewport_cmd(egui::ViewportCommand::Fullscreen(enabled));
            self.last_webview_bounds = None;
            ctx.request_repaint();
        }
        if let Some(wv) = &self.player_webview {
            let flag = if enabled { "true" } else { "false" };
            let _ = wv.evaluate_script(&format!("window.__lainyWinFullscreen = {flag};"));
            if !enabled {
                let _ = wv.evaluate_script(
                    "if (document.fullscreenElement || document.webkitFullscreenElement) { (document.exitFullscreen || document.webkitExitFullscreen)?.call(document)?.catch?.(() => {}); }",
                );
            }
        }
    }

    fn sync_note_buffer_from_watched(&mut self) {
        if self.current_note_dirty {
            return;
        }
        if let Screen::Detail(ref release) = self.screen {
            let r_clone = release.clone();
            self.current_note_buffer = self
                .find_watched_index(&r_clone)
                .map(|i| self.watched[i].note.clone())
                .unwrap_or_default();
        }
    }

    fn flush_current_note(&mut self, ctx: &egui::Context) {
        if !self.current_note_dirty {
            return;
        }
        self.current_note_dirty = false;
        self.note_save_deadline = None;
        if let Screen::Detail(ref release) = self.screen {
            let r_clone = release.clone();
            let note = self.current_note_buffer.clone();
            self.set_entry_note(ctx, &r_clone, note);
        }
    }

    fn set_entry_preferred_dub(&mut self, ctx: &egui::Context, dub: String) {
        let release = match &self.screen {
            Screen::Detail(r) => r.clone(),
            Screen::Home => return,
        };
        let clean_dub = dub.trim().to_string();
        if clean_dub.is_empty() || clean_dub.to_lowercase() == "kodik (все озвучки)" {
            return;
        }
        let idx = if let Some(i) = self.find_watched_index(&release) {
            i
        } else {
            self.watched
                .push(WatchedEntry::from_release_with_status(&release, STATUS_WATCHING));
            self.watched.len() - 1
        };
        if self.watched[idx].preferred_dub != clean_dub {
            self.watched[idx].preferred_dub = clean_dub;
            self.watched[idx].updated_at = self.watched[idx]
                .effective_updated_at()
                .max(firebase::now_unix());
            self.mark_dirty_and_save(ctx);
        }
    }

    fn collect_player_source_keys(&self, release: &AnimeRelease) -> Vec<String> {
        let mut raw_keys = storage::player_source_keys(
            release.id,
            release.source,
            release.effective_shikimori_id(),
            release.display_title(),
        );
        if let Some(eng) = release.name.english.as_deref() {
            let norm_eng = storage::normalize_title_key(eng);
            if !norm_eng.is_empty() {
                raw_keys.push(format!("t:{norm_eng}"));
            }
        }
        if let Some(idx) = self.find_watched_index(release) {
            let w = &self.watched[idx];
            raw_keys.extend(storage::player_source_keys(
                w.id,
                w.source,
                w.shikimori_id,
                &w.title,
            ));
            if let Some(w_eng) = w.english_title.as_deref() {
                let norm_eng = storage::normalize_title_key(w_eng);
                if !norm_eng.is_empty() {
                    raw_keys.push(format!("t:{norm_eng}"));
                }
            }
        }
        storage::prioritize_player_source_keys(&raw_keys)
    }

    fn restore_player_source_for_release(&mut self, release: &AnimeRelease) {
        let (watched_src_raw, watched_pref_dub, watched_tr_id, watched_ts) = self
            .find_watched_index(release)
            .map(|i| {
                let w = &self.watched[i];
                (
                    w.player_source.trim().to_string(),
                    w.preferred_dub.trim().to_string(),
                    w.translation_id.trim().to_string(),
                    w.effective_updated_at(),
                )
            })
            .unwrap_or_default();
        let watched_norm_src = storage::normalize_player_source(&watched_src_raw);
        let watched_has_pref = watched_norm_src.is_some()
            || !watched_tr_id.is_empty()
            || (!watched_pref_dub.is_empty() && !storage::is_generic_kodik_dub_label(&watched_pref_dub));
        let src_keys = self.collect_player_source_keys(release);
        let local_match = storage::load_best_local_player_source_with_key(&src_keys);
        let local_ts = local_match
            .as_ref()
            .map(|m| crate::models::normalize_timestamp_secs(m.entry.updated_at))
            .unwrap_or(0);
        let prefer_watched_over_local = watched_has_pref
            && (local_match.is_none() || (watched_ts > 0 && watched_ts > local_ts));
        let matched_key: String;
        if prefer_watched_over_local {
            matched_key = "watched.synced".to_string();
            let resolved_src = watched_norm_src.unwrap_or_else(|| {
                if !watched_tr_id.is_empty() {
                    storage::PLAYER_SOURCE_KODIK
                } else if storage::is_anilibria_dub_label(&watched_pref_dub) {
                    storage::PLAYER_SOURCE_ANILIBRIA
                } else {
                    storage::PLAYER_SOURCE_KODIK
                }
            });
            self.restored_player_source = resolved_src.to_string();
            if resolved_src == storage::PLAYER_SOURCE_KODIK {
                self.restored_preferred_dub = if storage::is_generic_kodik_dub_label(&watched_pref_dub) {
                    String::new()
                } else {
                    watched_pref_dub.clone()
                };
                self.restored_translation_id = watched_tr_id.clone();
            } else {
                self.restored_preferred_dub = watched_pref_dub.clone();
                self.restored_translation_id.clear();
            }
            if !src_keys.is_empty() {
                storage::save_local_player_source(
                    &src_keys,
                    &self.restored_player_source,
                    &self.restored_preferred_dub,
                    &self.restored_translation_id,
                    watched_ts,
                );
            }
        } else if let Some(found) = local_match {
            let saved = found.entry;
            matched_key = found.matched_key;
            self.restored_player_source = saved.source.clone();
            if saved.source == storage::PLAYER_SOURCE_KODIK {
                let watched_allows_kodik_dub = !watched_pref_dub.is_empty()
                    && !storage::is_generic_kodik_dub_label(&watched_pref_dub)
                    && (watched_norm_src == Some(storage::PLAYER_SOURCE_KODIK)
                        || (watched_norm_src.is_none() && !storage::is_anilibria_dub_label(&watched_pref_dub)));
                self.restored_preferred_dub =
                    if !saved.preferred_dub.is_empty() && !storage::is_generic_kodik_dub_label(&saved.preferred_dub) {
                        saved.preferred_dub.clone()
                    } else if watched_allows_kodik_dub {
                        watched_pref_dub.clone()
                    } else {
                        String::new()
                    };
                self.restored_translation_id = if !saved.translation_id.is_empty() {
                    saved.translation_id.clone()
                } else if !watched_tr_id.is_empty()
                    && watched_norm_src != Some(storage::PLAYER_SOURCE_ANILIBRIA)
                    && (self.restored_preferred_dub.is_empty()
                        || watched_pref_dub.is_empty()
                        || self.restored_preferred_dub.eq_ignore_ascii_case(&watched_pref_dub))
                {
                    watched_tr_id.clone()
                } else {
                    String::new()
                };
            } else {
                self.restored_translation_id.clear();
                self.restored_preferred_dub = saved.preferred_dub.clone();
            }
            if src_keys.len() > 1 {
                storage::save_local_player_source(
                    &src_keys,
                    &self.restored_player_source,
                    &self.restored_preferred_dub,
                    &self.restored_translation_id,
                    saved.updated_at,
                );
            }
        } else {
            matched_key = "default".to_string();
            self.restored_player_source = storage::PLAYER_SOURCE_KODIK.to_string();
            self.restored_preferred_dub.clear();
            self.restored_translation_id.clear();
        }

        debug_log(&format!(
            "[LainyPlayer] restored_source={} preferred_dub={} trId={} lookup_keys=[{}] matched_key={}",
            self.restored_player_source,
            self.restored_preferred_dub,
            self.restored_translation_id,
            src_keys.join(","),
            matched_key
        ));
    }

    fn save_entry_player_source(
        &mut self,
        ctx: &egui::Context,
        player_source: Option<&str>,
        dub: Option<&str>,
        translation_id: Option<&str>,
        save_dub: bool,
        reason: &str,
        allow_clear_dub: bool,
    ) {
        let release = match &self.screen {
            Screen::Detail(r) => r.clone(),
            Screen::Home => return,
        };
        let norm_reason = match reason.trim() {
            "kodik_msg" => "kodik_msg",
            "auto_next" => "auto_next",
            _ => "manual",
        };
        let raw_dub = dub.map(str::trim).unwrap_or("");
        let norm_src = player_source
            .and_then(storage::normalize_player_source)
            .or_else(|| {
                if storage::is_anilibria_dub_label(raw_dub) {
                    Some(storage::PLAYER_SOURCE_ANILIBRIA)
                } else if !raw_dub.is_empty() {
                    Some(storage::PLAYER_SOURCE_KODIK)
                } else {
                    None
                }
            });
        let Some(norm_src) = norm_src else {
            return;
        };

        let keys = self.collect_player_source_keys(&release);
        let existing_kodik = if norm_src == storage::PLAYER_SOURCE_KODIK && !allow_clear_dub {
            let mem_dub = if self.restored_player_source == storage::PLAYER_SOURCE_KODIK
                && !storage::is_generic_kodik_dub_label(&self.restored_preferred_dub)
            {
                self.restored_preferred_dub.clone()
            } else {
                String::new()
            };
            let mem_tr = if self.restored_player_source == storage::PLAYER_SOURCE_KODIK {
                self.restored_translation_id.clone()
            } else {
                String::new()
            };
            if !mem_dub.is_empty() && !mem_tr.is_empty() {
                (mem_dub, mem_tr)
            } else if let Some(saved) = storage::load_best_local_player_source(&keys)
                .filter(|s| s.source == storage::PLAYER_SOURCE_KODIK)
            {
                let dub_fallback = if !mem_dub.is_empty() {
                    mem_dub
                } else if !storage::is_generic_kodik_dub_label(&saved.preferred_dub) {
                    saved.preferred_dub
                } else {
                    String::new()
                };
                let tr_fallback = if !mem_tr.is_empty() {
                    mem_tr
                } else {
                    saved.translation_id
                };
                (dub_fallback, tr_fallback)
            } else {
                (mem_dub, mem_tr)
            }
        } else {
            (String::new(), String::new())
        };

        let mut clean_dub = if norm_src == storage::PLAYER_SOURCE_KODIK {
            if storage::is_generic_kodik_dub_label(raw_dub) {
                String::new()
            } else {
                raw_dub.to_string()
            }
        } else if !raw_dub.is_empty() {
            raw_dub.to_string()
        } else {
            "AniLiberty (1080p HLS)".to_string()
        };
        let mut clean_tr_id = if norm_src == storage::PLAYER_SOURCE_KODIK {
            translation_id.map(str::trim).unwrap_or("").to_string()
        } else {
            String::new()
        };

        if norm_src == storage::PLAYER_SOURCE_KODIK && !allow_clear_dub {
            if clean_dub.is_empty() && !existing_kodik.0.is_empty() {
                clean_dub = existing_kodik.0;
            }
            if clean_tr_id.is_empty() && !existing_kodik.1.is_empty() {
                clean_tr_id = existing_kodik.1;
            }
        }

        self.restored_player_source = norm_src.to_string();
        self.restored_preferred_dub = clean_dub.clone();
        self.restored_translation_id = clean_tr_id.clone();
        if norm_reason == "manual" || norm_reason == "kodik_msg" {
            self.player_source_user_set_in_session = true;
        }

        let now_ts = firebase::now_unix();
        storage::save_local_player_source(
            &keys,
            norm_src,
            &clean_dub,
            &clean_tr_id,
            now_ts,
        );

        let should_upsert_watched = (save_dub && !clean_dub.is_empty())
            || (norm_src == storage::PLAYER_SOURCE_KODIK
                && (!clean_dub.is_empty() || !clean_tr_id.is_empty()));
        let watched_idx = if let Some(idx) = self.find_watched_index(&release) {
            Some(idx)
        } else if should_upsert_watched {
            self.watched
                .push(WatchedEntry::from_release_with_status(&release, STATUS_WATCHING));
            Some(self.watched.len() - 1)
        } else {
            None
        };
        if let Some(idx) = watched_idx {
            let prev_src = self.watched[idx].player_source.clone();
            let mut changed = false;
            if self.watched[idx].player_source != norm_src {
                self.watched[idx].player_source = norm_src.to_string();
                changed = true;
            }
            if !clean_dub.is_empty() && !storage::is_generic_kodik_dub_label(&clean_dub) {
                if self.watched[idx].preferred_dub != clean_dub {
                    self.watched[idx].preferred_dub = clean_dub.clone();
                    changed = true;
                }
            } else if norm_src == storage::PLAYER_SOURCE_KODIK
                && storage::is_anilibria_dub_label(&self.watched[idx].preferred_dub)
                && prev_src != storage::PLAYER_SOURCE_KODIK
            {
                self.watched[idx].preferred_dub.clear();
                changed = true;
            }
            let target_tr_id = if norm_src == storage::PLAYER_SOURCE_KODIK {
                clean_tr_id.as_str()
            } else {
                ""
            };
            if self.watched[idx].translation_id != target_tr_id
                && (norm_src != storage::PLAYER_SOURCE_KODIK || !target_tr_id.is_empty() || allow_clear_dub)
            {
                self.watched[idx].translation_id = target_tr_id.to_string();
                changed = true;
            }
            if changed {
                self.watched[idx].updated_at = self.watched[idx].effective_updated_at().max(now_ts);
                self.player_session_had_change = true;
                self.mark_dirty_and_save(ctx);
                if norm_reason == "manual" || norm_reason == "kodik_msg" {
                    self.dirty_push_deadline = Some(Instant::now() + Duration::from_millis(500));
                    ctx.request_repaint_after(Duration::from_millis(520));
                }
            }
        }

        debug_log(&format!(
            "[LainyPlayer] save_source keys=[{}] source={} dub={} trId={} reason={}",
            keys.join(","),
            norm_src,
            clean_dub,
            clean_tr_id,
            norm_reason
        ));
    }

    fn toggle_always_on_top(&mut self, ctx: &egui::Context) {
        self.is_always_on_top = !self.is_always_on_top;
        let level = if self.is_always_on_top {
            egui::WindowLevel::AlwaysOnTop
        } else {
            egui::WindowLevel::Normal
        };
        ctx.send_viewport_cmd(egui::ViewportCommand::WindowLevel(level));
        let min_size = if self.is_always_on_top {
            Vec2::new(420.0, 280.0)
        } else {
            Vec2::new(760.0, 580.0)
        };
        ctx.send_viewport_cmd(egui::ViewportCommand::MinInnerSize(min_size));
        self.last_webview_bounds = None;
        self.toast = Some((
            if self.is_always_on_top {
                "Режим «Поверх всех окон» включён".to_string()
            } else {
                "Режим «Поверх всех окон» выключен".to_string()
            },
            Instant::now() + Duration::from_secs(2),
        ));
    }

    fn open_detail(&mut self, ctx: &egui::Context, mut release: AnimeRelease) {
        self.flush_current_note(ctx);
        if let Some(Some(meta)) = self
            .fetched_metadata
            .get(&detail_cache_key(&release))
            .cloned()
        {
            apply_metadata_to_release(&mut release, &meta);
        }
        self.detail_session_token += 1;
        self.player_loaded_token = None;
        self.player_sources_dirty = true;
        self.active_browser_url = None;
        self.kodik_loading_id = None;
        self.al_episodes_key = None;
        self.al_episodes.clear();
        self.al_episodes_error = None;
        self.al_episodes_loading = false;
        self.last_webview_bounds = None;
        self.pending_resume_episode = None;
        self.pending_resume_sec = 0;
        self.restored_player_source = storage::PLAYER_SOURCE_KODIK.to_string();
        self.restored_preferred_dub.clear();
        self.restored_translation_id.clear();
        self.player_source_user_set_in_session = false;
        self.current_note_dirty = false;
        self.note_save_deadline = None;
        self.current_note_buffer = String::new();
        self.show_refresh_modal = false;
        self.refresh_target = None;

        self.last_player_ep = 0;
        self.last_player_pos_sec = 0;
        self.last_player_dur_sec = 0;
        self.player_session_had_change = false;
        self.last_cloud_progress_write = Some(Instant::now());

        let initial_comment_key = firebase::release_comment_key(&release);
        self.comments_release_key = initial_comment_key.clone();
        self.comments_list.clear();
        self.comments_loading = false;
        self.comments_posting = false;
        self.comments_error = None;
        self.comments_input_buf.clear();
        if let Some(ck) = initial_comment_key {
            self.fetch_release_comments_async(ctx, ck);
        }

        if release.shikimori_id == Some(0) {
            release.shikimori_id = None;
        }
        if let Some(idx) = self.find_watched_index(&release) {
            if release.effective_shikimori_id().is_none() {
                if let Some(sh_id) = self.watched[idx].shikimori_id.filter(|&id| id > 0) {
                    release.shikimori_id = Some(sh_id);
                }
            }
            if self.watched[idx].has_new_episode {
                self.watched[idx].has_new_episode = false;
                let _ = storage::save_watched(&self.watched);
            }
            let mut resume_ep = self.watched[idx].current_episode;
            let mut pos = self.watched[idx].effective_position_sec();
            let mut dur = self.watched[idx].duration_sec;
            let tc_key = storage::playback_timecode_key(
                self.watched[idx].id,
                self.watched[idx].source,
                self.watched[idx].shikimori_id,
                &self.watched[idx].title,
            );
            let title_key = format!("t:{}", storage::normalize_title_key(&self.watched[idx].title));
            let local_tc = storage::load_local_playback_timecode(&tc_key)
                .or_else(|| (title_key != tc_key).then(|| storage::load_local_playback_timecode(&title_key)).flatten());
            if let Some(local) = local_tc {
                let entry_ts = self.watched[idx].effective_updated_at();
                let local_ts = normalize_timestamp_secs(local.updated_at);
                let zero_blocked = pos > 0 && local.sec == 0;
                if local.episode > 0
                    && !zero_blocked
                    && (resume_ep == 0
                        || local_ts > entry_ts
                        || (local_ts == entry_ts && local.episode == resume_ep && local.sec > pos)
                        || (pos == 0
                            && local.sec > 0
                            && !storage::is_legitimate_zero_override(
                                resume_ep,
                                &self.watched[idx].status,
                                &self.watched[idx].watched_episodes,
                                local.episode,
                            )))
                {
                    resume_ep = local.episode;
                    pos = local.sec;
                    if local.duration_sec > 0 {
                        dur = local.duration_sec;
                    }
                }
            }
            if resume_ep > 0 {
                self.pending_resume_episode = Some(resume_ep);
                self.pending_resume_sec = pos;
                self.last_player_ep = resume_ep;
                self.last_player_pos_sec = pos;
                self.last_player_dur_sec = dur;
            }
            self.current_note_buffer = self.watched[idx].note.clone();
        } else {
            let tc_key = storage::playback_timecode_key(
                release.id,
                release.source,
                release.effective_shikimori_id(),
                release.display_title(),
            );
            let title_key = format!("t:{}", storage::normalize_title_key(release.display_title()));
            let local_tc = storage::load_local_playback_timecode(&tc_key)
                .or_else(|| (title_key != tc_key).then(|| storage::load_local_playback_timecode(&title_key)).flatten());
            if let Some(local) = local_tc {
                if local.episode > 0 {
                    self.pending_resume_episode = Some(local.episode);
                    self.pending_resume_sec = local.sec;
                    self.last_player_ep = local.episode;
                    self.last_player_pos_sec = local.sec;
                    self.last_player_dur_sec = local.duration_sec;
                }
            }
        }

        self.restore_player_source_for_release(&release);
        debug_log(&format!(
            "[LainyPlayer] open_detail anime_id={} shikimori_id={:?} title='{}' resume_ep={:?} resume_sec={} timecode={} preferred_dub='{}'",
            release.id,
            release.effective_shikimori_id(),
            release.display_title(),
            self.pending_resume_episode,
            self.pending_resume_sec,
            format_timecode(self.pending_resume_sec),
            self.restored_preferred_dub
        ));

        self.last_pushed_current_watching_key = None;
        self.detail_anim_at = Instant::now();
        self.screen = Screen::Detail(release);
    }

    fn build_current_watching_for_detail(
        &self,
        release: &AnimeRelease,
        episode: u32,
    ) -> firebase::CurrentWatchingInfo {
        let now_ts = firebase::now_unix();
        let ep_count_hint = self.al_episodes.len() as u32;
        if let Some(idx) = self.find_watched_index(release) {
            let entry = &self.watched[idx];
            let total = entry.effective_total_episodes().max(ep_count_hint);
            let sh_id = entry
                .shikimori_id
                .or_else(|| release.effective_shikimori_id())
                .unwrap_or(0);
            firebase::CurrentWatchingInfo {
                title: entry.title.clone(),
                episode: episode.max(entry.current_episode).max(1),
                episodes_total: total,
                poster_url: entry
                    .poster_url
                    .clone()
                    .or_else(|| entry.thumb_url.clone())
                    .or_else(|| release.poster_full_url())
                    .or_else(|| release.poster_thumb_url())
                    .unwrap_or_default(),
                updated_at: now_ts,
                shikimori_id: sh_id,
                anime_id: entry.id,
                source: match entry.source {
                    AnimeSource::Shikimori => "Shikimori".to_string(),
                    AnimeSource::AniLiberty => "AniLiberty".to_string(),
                },
            }
        } else {
            let total = release.episodes_total.unwrap_or(0).max(ep_count_hint);
            firebase::CurrentWatchingInfo {
                title: release.display_title().to_string(),
                episode: episode.max(1),
                episodes_total: total,
                poster_url: release
                    .poster_full_url()
                    .or_else(|| release.poster_thumb_url())
                    .unwrap_or_default(),
                updated_at: now_ts,
                shikimori_id: release.effective_shikimori_id().unwrap_or(0),
                anime_id: release.id,
                source: match release.source {
                    AnimeSource::Shikimori => "Shikimori".to_string(),
                    AnimeSource::AniLiberty => "AniLiberty".to_string(),
                },
            }
        }
    }

    fn mark_current_watching_active(&mut self, _ctx: &egui::Context, _episode: u32, _reason: &str) {
        // Temporarily disabled: "what friend is watching now" feature is hidden.
        return;
    }

    #[allow(dead_code)]
    fn _mark_current_watching_active_disabled(&mut self, ctx: &egui::Context, episode: u32, reason: &str) {
        let release = match &self.screen {
            Screen::Detail(r) => r.clone(),
            Screen::Home => return,
        };
        if self.profile.hide_watching_status {
            return;
        }
        let ep = episode
            .max(self.last_player_ep)
            .max(self.pending_resume_episode.unwrap_or(0))
            .max(1);
        let key = (
            release.effective_shikimori_id().unwrap_or(release.id),
            storage::normalize_title_key(release.display_title()),
            ep,
        );
        if self.current_watching_is_set && self.last_pushed_current_watching_key.as_ref() == Some(&key)
        {
            return;
        }
        let cw = self.build_current_watching_for_detail(&release, ep);
        self.current_watching_is_set = true;
        self.last_pushed_current_watching_key = Some(key);
        self.pending_current_watching_update = firebase::CurrentWatchingUpdate::Keep;
        debug_log(&format!(
            "[LainySync] current_watching set reason={reason} title=\"{}\" ep={}",
            cw.title, cw.episode
        ));
        self.sync_public_status_async(ctx, firebase::CurrentWatchingUpdate::Set(cw));
    }

    fn clear_current_watching_now(&mut self, ctx: &egui::Context, reason: &str) {
        self.current_watching_is_set = false;
        self.last_pushed_current_watching_key = None;
        self.pending_current_watching_update = firebase::CurrentWatchingUpdate::Keep;
        debug_log(&format!("[LainySync] current_watching clear reason={reason}"));
        self.sync_public_status_async(ctx, firebase::CurrentWatchingUpdate::Clear);
    }

    fn close_detail(&mut self, ctx: &egui::Context) {
        let should_clear_cw = self.current_watching_is_set
            || self.last_player_ep > 0
            || self.player_session_had_change
            || matches!(self.screen, Screen::Detail(_));
        if should_clear_cw {
            self.pending_current_watching_update = firebase::CurrentWatchingUpdate::Clear;
        }
        self.flush_current_note(ctx);
        if self.player_session_had_change && self.last_player_ep > 0 {
            self.record_player_progress(
                ctx,
                self.last_player_ep,
                self.last_player_pos_sec,
                self.last_player_dur_sec,
                false,
                true,
                false,
                true,
            );
        } else if self.is_dirty {
            let _ = storage::save_watched(&self.watched);
            storage::save_sync_meta(&storage::SyncMeta {
                local_updated_at: self.local_updated_at,
                last_synced_at: 0,
            });
            self.flush_cloud_progress_if_dirty(ctx);
        }
        if should_clear_cw {
            if matches!(
                self.pending_current_watching_update,
                firebase::CurrentWatchingUpdate::Clear
            ) {
                self.clear_current_watching_now(ctx, "close_detail");
            } else {
                self.current_watching_is_set = false;
                self.last_pushed_current_watching_key = None;
                debug_log("[LainySync] current_watching clear reason=close_detail_with_push");
            }
        }
        self.last_player_ep = 0;
        self.last_player_pos_sec = 0;
        self.last_player_dur_sec = 0;
        self.player_session_had_change = false;
        if self.is_player_fullscreen {
            self.set_player_fullscreen(ctx, false);
        }
        if let Some(wv) = &self.player_webview {
            let _ = wv.set_visible(false);
            let _ = wv.load_url("about:blank");
        }
        self.last_webview_bounds = None;
        self.player_loaded_token = None;
        self.player_sources_dirty = false;
        self.player_source_user_set_in_session = false;
        self.active_browser_url = None;
        self.current_note_buffer.clear();
        self.current_note_dirty = false;
        self.note_save_deadline = None;
        self.show_refresh_modal = false;
        self.refresh_target = None;
        self.tab_anim_at = Instant::now();
        self.screen = Screen::Home;
    }

    fn find_watched_index(&self, release: &AnimeRelease) -> Option<usize> {
        let title_key = storage::normalize_title_key(release.display_title());
        let sh_id = release.effective_shikimori_id();
        self.watched.iter().position(|w| {
            (sh_id.is_some() && w.shikimori_id == sh_id)
                || (release.id != 0 && w.id == release.id && w.source == release.source)
                || storage::normalize_title_key(&w.title) == title_key
        })
    }

    fn set_entry_status(&mut self, ctx: &egui::Context, release: &AnimeRelease, new_status: &str) {
        let norm = normalize_status(new_status);
        let now_ts = firebase::now_unix();
        let sync_target = if let Some(idx) = self.find_watched_index(release) {
            if self.watched[idx].status != norm {
                self.watched[idx].status = norm.clone();
                self.watched[idx].updated_at = now_ts;
                if norm == STATUS_WATCHING {
                    self.watched[idx].has_new_episode = false;
                }
                self.mark_dirty_and_save(ctx);
                Some((
                    self.watched[idx].shikimori_id.or_else(|| release.effective_shikimori_id()),
                    norm,
                    self.watched[idx].current_episode,
                    self.watched[idx].rating,
                ))
            } else {
                None
            }
        } else {
            let mut entry = WatchedEntry::from_release_with_status(release, &norm);
            entry.updated_at = now_ts;
            let sh_id = entry.shikimori_id.or_else(|| release.effective_shikimori_id());
            let ep = entry.current_episode;
            let rating = entry.rating;
            self.watched.push(entry);
            self.mark_dirty_and_save(ctx);
            Some((sh_id, norm, ep, rating))
        };
        if let Some((Some(sh_id), status_str, ep, rating)) = sync_target {
            if sh_id > 0 {
                self.sync_shikimori_rate_async(ctx, sh_id, status_str, ep, rating);
            }
        }
    }

    fn set_entry_rating(
        &mut self,
        ctx: &egui::Context,
        release: &AnimeRelease,
        rating: Option<u8>,
    ) {
        let idx = if let Some(i) = self.find_watched_index(release) {
            i
        } else {
            self.watched.push(WatchedEntry::from(release));
            self.watched.len() - 1
        };
        let clean = rating.filter(|&r| (1..=10).contains(&r));
        if self.watched[idx].rating != clean {
            self.watched[idx].rating = clean;
            self.watched[idx].updated_at = firebase::now_unix();
            self.mark_dirty_and_save(ctx);
        }
    }

    fn set_entry_note(&mut self, ctx: &egui::Context, release: &AnimeRelease, note: String) {
        let idx = if let Some(i) = self.find_watched_index(release) {
            i
        } else {
            if note.trim().is_empty() {
                return;
            }
            self.watched.push(WatchedEntry::from(release));
            self.watched.len() - 1
        };
        if self.watched[idx].note != note {
            self.watched[idx].note = note;
            self.watched[idx].updated_at = firebase::now_unix();
            self.mark_dirty_and_save(ctx);
        }
    }

    fn remove_entry_for_release(&mut self, ctx: &egui::Context, release: &AnimeRelease) {
        if let Some(idx) = self.find_watched_index(release) {
            self.watched.remove(idx);
            self.mark_dirty_and_save(ctx);
        }
    }

    fn record_player_progress(
        &mut self,
        ctx: &egui::Context,
        episode: u32,
        time_sec: u32,
        duration_sec: u32,
        ended: bool,
        immediate_push: bool,
        force_mark_watched: bool,
        closing: bool,
    ) {
        let release = match &self.screen {
            Screen::Detail(r) => r.clone(),
            Screen::Home => return,
        };
        if episode == 0 {
            return;
        }
        let (idx, is_new_entry) = if let Some(i) = self.find_watched_index(&release) {
            (i, false)
        } else {
            self.watched
                .push(WatchedEntry::from_release_with_status(&release, STATUS_WATCHING));
            (self.watched.len() - 1, true)
        };

        let ep_count_hint = self.al_episodes.len() as u32;
        let now_ts = firebase::now_unix();
        let prev_status = normalize_status(&self.watched[idx].status);
        let prev_ep = self.watched[idx].current_episode;
        let prev_pos = self.watched[idx].effective_position_sec();
        let prev_dur = self.watched[idx].duration_sec;
        let had_new_ep = self.watched[idx].has_new_episode;

        if !ended && time_sec == 0 && !force_mark_watched && prev_pos > 0 {
            debug_log(&format!(
                "[LainySync] skip_zero_overwrite title=\"{}\" ep={} prev_ep={} kept_sec={}",
                self.watched[idx].title, episode, prev_ep, prev_pos
            ));
            if immediate_push && self.is_dirty {
                let _ = storage::save_watched(&self.watched);
                storage::save_sync_meta(&storage::SyncMeta {
                    local_updated_at: self.local_updated_at,
                    last_synced_at: 0,
                });
                self.flush_cloud_progress_if_dirty(ctx);
            }
            return;
        }

        let saved_pos = if ended {
            0
        } else if time_sec > 0 {
            time_sec
        } else if prev_ep != episode {
            0
        } else {
            prev_pos
        };
        let effective_dur = if duration_sec > 0 {
            duration_sec
        } else {
            prev_dur
        };
        let reached_watched_threshold = effective_dur >= 30
            && saved_pos > 0
            && (saved_pos as f64 / effective_dur as f64) >= 0.95;
        let should_mark_watched = ended || force_mark_watched || reached_watched_threshold;
        let will_mark_watched =
            should_mark_watched && !self.watched[idx].watched_episodes.contains(&episode);

        let total_preview = self.watched[idx].effective_total_episodes().max(ep_count_hint);
        let completed_season_preview = (ended
            || (will_mark_watched
                && total_preview > 0
                && (self.watched[idx].watched_episodes.len() as u32 + 1) >= total_preview))
            && total_preview > 0
            && episode >= total_preview;
        let next_status_preview = if completed_season_preview {
            STATUS_WATCHED.to_string()
        } else if prev_status == STATUS_PLANNED {
            STATUS_WATCHING.to_string()
        } else {
            prev_status.clone()
        };

        let progress_changed = is_new_entry
            || prev_ep != episode
            || prev_pos != saved_pos
            || prev_dur != effective_dur
            || prev_status != next_status_preview
            || will_mark_watched
            || had_new_ep
            || ended;

        if !closing && !ended && (time_sec > 0 || force_mark_watched || prev_ep != episode) {
            self.mark_current_watching_active(ctx, episode, "progress");
        }

        if !progress_changed {
            if immediate_push && self.is_dirty {
                let _ = storage::save_watched(&self.watched);
                storage::save_sync_meta(&storage::SyncMeta {
                    local_updated_at: self.local_updated_at,
                    last_synced_at: 0,
                });
                self.flush_cloud_progress_if_dirty(ctx);
            }
            return;
        }

        let entry = &mut self.watched[idx];
        if entry.status == STATUS_PLANNED {
            entry.status = STATUS_WATCHING.to_string();
        }
        if ep_count_hint > 0 && entry.effective_total_episodes() == 0 {
            entry.total_episodes = ep_count_hint;
            entry.episodes_total = Some(ep_count_hint);
        }
        entry.current_episode = episode;
        entry.timestamp_sec = saved_pos;
        entry.last_position_sec = saved_pos;
        if duration_sec > 0 {
            entry.duration_sec = duration_sec;
        }
        entry.last_watched_at = now_ts;
        entry.updated_at = now_ts;
        entry.has_new_episode = false;

        let mut newly_marked_watched = false;
        if should_mark_watched && !entry.watched_episodes.contains(&episode) {
            entry.watched_episodes.push(episode);
            entry.watched_episodes.sort_unstable();
            self.player_sources_dirty = true;
            newly_marked_watched = true;
        }

        let total = entry.effective_total_episodes().max(ep_count_hint);
        let completed_season = (ended
            || (newly_marked_watched && total > 0 && entry.watched_episodes.len() as u32 >= total))
            && total > 0
            && episode >= total;
        if completed_season {
            entry.status = STATUS_WATCHED.to_string();
            if ended {
                entry.timestamp_sec = 0;
                entry.last_position_sec = 0;
                self.toast = Some((
                    "Сезон завершён! Перенесено в «Просмотрено»".to_string(),
                    Instant::now() + Duration::from_secs(4),
                ));
            }
        }

        let sh_id = entry
            .shikimori_id
            .or_else(|| release.effective_shikimori_id())
            .unwrap_or(0);
        let sh_status = entry.status.clone();
        let sh_rating = entry.rating;

        let tc_key = storage::playback_timecode_key(
            self.watched[idx].id,
            self.watched[idx].source,
            self.watched[idx].shikimori_id,
            &self.watched[idx].title,
        );
        let title_tc_key = format!("t:{}", storage::normalize_title_key(&self.watched[idx].title));
        let saved_dur = self.watched[idx].duration_sec;

        // Во время воспроизведения сохраняем текущий таймкод в лёгкий локальный кэш
        // (playback_timecodes.json) с защитой от перезаписи нулём.
        storage::save_local_playback_timecode_with_opts(
            &tc_key,
            episode,
            saved_pos,
            saved_dur,
            now_ts,
            ended,
        );
        if title_tc_key != tc_key {
            storage::save_local_playback_timecode_with_opts(
                &title_tc_key,
                episode,
                saved_pos,
                saved_dur,
                now_ts,
                ended,
            );
        }
        self.local_updated_at = now_ts.max(self.local_updated_at + 1);
        self.is_dirty = true;
        self.player_session_had_change = true;

        if self.last_cloud_progress_write.is_none() {
            self.last_cloud_progress_write = Some(Instant::now());
        }
        let elapsed_since_cloud = self
            .last_cloud_progress_write
            .map(|t| t.elapsed() >= Duration::from_secs(CLOUD_PLAYBACK_SYNC_INTERVAL_SECS))
            .unwrap_or(false);
        let should_flush_cloud =
            immediate_push || ended || newly_marked_watched || force_mark_watched || elapsed_since_cloud;

        self.record_watch_streak_today(ctx);
        if should_flush_cloud {
            match storage::save_watched(&self.watched) {
                Ok(()) => self.status_error = None,
                Err(err) => self.status_error = Some(err),
            }
            storage::save_sync_meta(&storage::SyncMeta {
                local_updated_at: self.local_updated_at,
                last_synced_at: 0,
            });
            self.flush_cloud_progress_if_dirty(ctx);
        }

        if (ended || newly_marked_watched) && sh_id > 0 {
            self.sync_shikimori_rate_async(ctx, sh_id, sh_status, episode, sh_rating);
        }
    }

    fn increment_episode_at(&mut self, ctx: &egui::Context, idx: usize) {
        if idx >= self.watched.len() {
            return;
        }
        let now_ts = firebase::now_unix();
        let total = self.watched[idx].effective_total_episodes();
        let next_ep = if total > 0 {
            (self.watched[idx].current_episode + 1).min(total)
        } else {
            self.watched[idx].current_episode + 1
        };
        let finished = total > 0 && next_ep >= total;
        {
            let entry = &mut self.watched[idx];
            let prev_ep = entry.current_episode;
            if prev_ep > 0 && !entry.watched_episodes.contains(&prev_ep) {
                entry.watched_episodes.push(prev_ep);
            }
            entry.current_episode = next_ep;
            entry.timestamp_sec = 0;
            entry.last_position_sec = 0;
            entry.last_watched_at = now_ts;
            entry.updated_at = now_ts;
            entry.has_new_episode = false;
            if !entry.watched_episodes.contains(&next_ep) {
                entry.watched_episodes.push(next_ep);
            }
            entry.watched_episodes.sort_unstable();
            entry.status = if finished {
                STATUS_WATCHED.to_string()
            } else {
                STATUS_WATCHING.to_string()
            };
        }
        let sh_id = self.watched[idx].shikimori_id.unwrap_or(0);
        let sh_status = self.watched[idx].status.clone();
        let sh_rating = self.watched[idx].rating;
        self.mark_dirty_and_save(ctx);
        if sh_id > 0 {
            self.sync_shikimori_rate_async(ctx, sh_id, sh_status, next_ep, sh_rating);
        }
        if finished {
            self.toast = Some((
                "Сезон завершён! Перенесено в «Просмотрено»".to_string(),
                Instant::now() + Duration::from_secs(4),
            ));
        }
    }

    fn find_continue_watching_entry(&self) -> Option<WatchedEntry> {
        let mut best: Option<&WatchedEntry> = None;
        for e in &self.watched {
            let st = normalize_status(&e.status);
            if st == STATUS_DROPPED {
                continue;
            }
            let has_activity = e.last_watched_at > 0
                || (st == STATUS_WATCHING && (e.current_episode > 0 || e.effective_position_sec() > 0));
            if !has_activity {
                continue;
            }
            match best {
                None => best = Some(e),
                Some(cur) => {
                    if e.last_watched_at > cur.last_watched_at
                        || (e.last_watched_at == cur.last_watched_at
                            && st == STATUS_WATCHING
                            && normalize_status(&cur.status) != STATUS_WATCHING)
                    {
                        best = Some(e);
                    }
                }
            }
        }
        best.cloned()
    }

    fn mark_dirty_and_save_immediate(&mut self, ctx: &egui::Context) {
        self.mark_dirty_and_save(ctx);
        if self.session.is_some() && self.firebase_cfg.is_configured() {
            self.dirty_push_deadline = Some(Instant::now());
            ctx.request_repaint();
        }
    }

    fn connect_shikimori_oauth_async(&mut self, ctx: &egui::Context) {
        let cid = self.shiki_client_id_buf.trim().to_string();
        let csec = self.shiki_client_secret_buf.trim().to_string();
        let code = self.shiki_code_buf.trim().to_string();
        let ruri = self.shikimori_oauth.effective_redirect_uri().to_string();
        self.shiki_oauth_busy = true;
        self.shiki_oauth_notice = Some(("Подключение Shikimori...".to_string(), false));
        let tx = self.shiki_oauth_tx.clone();
        let ctx_clone = ctx.clone();
        thread::spawn(move || {
            let res = api::exchange_shikimori_oauth_code(&cid, &csec, &ruri, &code);
            let _ = tx.send(ShikimoriOAuthMsg::Connected(res));
            ctx_clone.request_repaint();
        });
    }

    fn refresh_shikimori_oauth_async(&mut self, ctx: &egui::Context) {
        if !self.shikimori_oauth.is_connected() {
            return;
        }
        self.shiki_oauth_busy = true;
        self.shiki_oauth_notice = Some(("Обновление токена...".to_string(), false));
        let tokens = self.shikimori_oauth.clone();
        let tx = self.shiki_oauth_tx.clone();
        let ctx_clone = ctx.clone();
        thread::spawn(move || {
            let res = api::refresh_shikimori_oauth_token(&tokens);
            let _ = tx.send(ShikimoriOAuthMsg::Refreshed(res));
            ctx_clone.request_repaint();
        });
    }

    fn sync_shikimori_rate_async(
        &self,
        ctx: &egui::Context,
        shikimori_anime_id: u64,
        status: String,
        episodes: u32,
        score: Option<u8>,
    ) {
        if !self.shikimori_oauth.is_connected() || shikimori_anime_id == 0 {
            return;
        }
        let tokens = self.shikimori_oauth.clone();
        let tx = self.shiki_oauth_tx.clone();
        let ctx_clone = ctx.clone();
        thread::spawn(move || {
            let res = api::sync_shikimori_user_rate(
                &tokens,
                shikimori_anime_id,
                &status,
                episodes,
                score,
            );
            let _ = tx.send(ShikimoriOAuthMsg::RateSynced(res));
            ctx_clone.request_repaint();
        });
    }

    fn remove_watched_at(&mut self, ctx: &egui::Context, idx: usize) {
        if idx < self.watched.len() {
            self.watched.remove(idx);
            self.mark_dirty_and_save(ctx);
        }
    }

    fn remove_watched_indices(&mut self, ctx: &egui::Context, mut indices: Vec<usize>) {
        indices.sort_unstable();
        indices.dedup();
        for idx in indices.into_iter().rev() {
            if idx < self.watched.len() {
                self.watched.remove(idx);
            }
        }
        self.mark_dirty_and_save(ctx);
    }

    fn mark_dirty_and_save(&mut self, ctx: &egui::Context) {
        match storage::save_watched(&self.watched) {
            Ok(()) => self.status_error = None,
            Err(err) => self.status_error = Some(err),
        }
        let now = firebase::now_unix();
        self.local_updated_at = now.max(self.local_updated_at + 1);
        self.is_dirty = true;
        storage::save_sync_meta(&storage::SyncMeta {
            local_updated_at: self.local_updated_at,
            last_synced_at: 0,
        });
        if self.session.is_some() && self.firebase_cfg.is_configured() {
            self.dirty_push_deadline = Some(Instant::now() + Duration::from_secs(4));
            ctx.request_repaint_after(Duration::from_secs(4));
        }
    }

    fn pull_cloud_async(&mut self, ctx: &egui::Context) {
        let Some(session) = self.session.clone() else {
            return;
        };
        let cfg = self.firebase_cfg.clone();
        let tx = self.firebase_tx.clone();
        let ctx_clone = ctx.clone();
        self.cloud_busy = true;
        self.cloud_status = Some("Синхронизация...".to_string());

        thread::spawn(move || {
            match firebase::fetch_cloud_watched(&cfg, &session) {
                Ok((fresh_session, snap)) => {
                    let _ = tx.send(FirebaseMsg::SyncPullSuccess {
                        session: fresh_session,
                        cloud_entries: snap.entries,
                        cloud_updated_at: snap.updated_at,
                    });
                }
                Err(err) => {
                    let _ = tx.send(FirebaseMsg::SyncError(err));
                }
            }
            ctx_clone.request_repaint();
        });
    }

    fn auto_sync_async(&mut self, ctx: &egui::Context) {
        let Some(session) = self.session.clone() else {
            return;
        };
        if matches!(self.screen, Screen::Detail(_))
            && self.is_dirty
            && self
                .last_cloud_progress_write
                .is_some_and(|t| t.elapsed() < Duration::from_secs(CLOUD_PLAYBACK_SYNC_INTERVAL_SECS))
        {
            return;
        }
        let cfg = self.firebase_cfg.clone();
        let local_entries = self.watched.clone();
        let profile = self.profile.clone();
        let include_is_premium = self.profile_loaded;
        let cw_update = std::mem::replace(
            &mut self.pending_current_watching_update,
            firebase::CurrentWatchingUpdate::Keep,
        );
        let local_updated_at = self.local_updated_at;
        let is_dirty = self.is_dirty;
        let tx = self.firebase_tx.clone();
        let ctx_clone = ctx.clone();
        self.cloud_busy = true;
        self.cloud_status = Some("Синхронизация...".to_string());

        thread::spawn(move || {
            match firebase::fetch_cloud_watched(&cfg, &session) {
                Ok((fresh_session, snap)) => {
                    let cloud_items = snap.entries.unwrap_or_default();
                    let merge = storage::merge_watched_for_sync(
                        "auto_sync",
                        &local_entries,
                        local_updated_at,
                        is_dirty,
                        &cloud_items,
                        snap.updated_at,
                    );
                    for line in &merge.logs {
                        debug_log(line);
                    }
                    let has_cw_update = !matches!(cw_update, firebase::CurrentWatchingUpdate::Keep);
                    if merge.cloud_needs_push || has_cw_update {
                        let push_ts = merge.merged_updated_at.max(firebase::now_unix());
                        match firebase::push_cloud_watched_and_status(
                            &cfg,
                            &fresh_session,
                            &profile,
                            &merge.entries,
                            push_ts,
                            cw_update,
                            include_is_premium,
                        ) {
                            Ok((s2, ts)) => {
                                let _ = tx.send(FirebaseMsg::SyncPushSuccess {
                                    session: s2,
                                    pushed_at: ts,
                                    sent_local_updated_at: local_updated_at,
                                    merged_entries: merge.entries,
                                    merged_local_changed: merge.local_changed,
                                });
                            }
                            Err(err) => {
                                let _ = tx.send(FirebaseMsg::SyncError(err));
                            }
                        }
                    } else if merge.local_changed {
                        let _ = tx.send(FirebaseMsg::AutoSyncPulled {
                            session: fresh_session,
                            cloud_entries: merge.entries,
                            cloud_updated_at: merge.merged_updated_at,
                        });
                    } else {
                        let _ = tx.send(FirebaseMsg::AutoSyncUpToDate(fresh_session));
                    }
                }
                Err(err) => {
                    let _ = tx.send(FirebaseMsg::SyncError(err));
                }
            }
            ctx_clone.request_repaint();
        });
    }

    fn flush_cloud_progress_if_dirty(&mut self, ctx: &egui::Context) {
        if !self.is_dirty || self.session.is_none() || !self.firebase_cfg.is_configured() {
            return;
        }
        self.dirty_push_deadline = None;
        if self.cloud_busy {
            self.pending_cloud_flush_after_busy = true;
            return;
        }
        self.push_cloud_async(ctx);
    }

    fn push_cloud_async(&mut self, ctx: &egui::Context) {
        let has_cw_update = !matches!(
            self.pending_current_watching_update,
            firebase::CurrentWatchingUpdate::Keep
        );
        if !self.is_dirty && !has_cw_update {
            return;
        }
        let Some(session) = self.session.clone() else {
            return;
        };
        let cfg = self.firebase_cfg.clone();
        let entries = self.watched.clone();
        let local_updated_at = self.local_updated_at;
        let is_dirty = self.is_dirty;
        let profile = self.profile.clone();
        let include_is_premium = self.profile_loaded;
        let cw_update = std::mem::replace(
            &mut self.pending_current_watching_update,
            firebase::CurrentWatchingUpdate::Keep,
        );
        let push_ts_floor = self.local_updated_at.max(firebase::now_unix());
        let tx = self.firebase_tx.clone();
        let ctx_clone = ctx.clone();
        self.pending_cloud_flush_after_busy = false;
        self.dirty_push_deadline = None;
        self.cloud_busy = true;
        self.last_cloud_progress_write = Some(Instant::now());
        self.cloud_status = Some("Сохранение в облако...".to_string());
        debug_log(&format!(
            "[LainySync] push_start entries={} local_updated_at={} cw_update={:?}",
            entries.len(),
            local_updated_at,
            match &cw_update {
                firebase::CurrentWatchingUpdate::Keep => "keep",
                firebase::CurrentWatchingUpdate::Set(_) => "set",
                firebase::CurrentWatchingUpdate::Clear => "clear",
            }
        ));

        thread::spawn(move || {
            match firebase::fetch_cloud_watched(&cfg, &session) {
                Ok((active_session, snap)) => {
                    let cloud_items = snap.entries.unwrap_or_default();
                    let merge = storage::merge_watched_for_sync(
                        "push",
                        &entries,
                        local_updated_at,
                        is_dirty,
                        &cloud_items,
                        snap.updated_at,
                    );
                    for line in &merge.logs {
                        debug_log(line);
                    }
                    let push_ts = merge.merged_updated_at.max(push_ts_floor);
                    match firebase::push_cloud_watched_and_status(
                        &cfg,
                        &active_session,
                        &profile,
                        &merge.entries,
                        push_ts,
                        cw_update,
                        include_is_premium,
                    ) {
                        Ok((fresh_session, ts)) => {
                            let _ = tx.send(FirebaseMsg::SyncPushSuccess {
                                session: fresh_session,
                                pushed_at: ts,
                                sent_local_updated_at: local_updated_at,
                                merged_entries: merge.entries,
                                merged_local_changed: merge.local_changed,
                            });
                        }
                        Err(err) => {
                            let _ = tx.send(FirebaseMsg::SyncError(err));
                        }
                    }
                }
                Err(err) => {
                    debug_log(&format!("[LainySync] push_preflight_fetch_err err='{err}'"));
                    let _ = tx.send(FirebaseMsg::SyncError(err));
                }
            }
            ctx_clone.request_repaint();
        });
    }

    fn sync_public_status_async(
        &self,
        ctx: &egui::Context,
        current_watching: firebase::CurrentWatchingUpdate,
    ) {
        let Some(session) = self.session.clone() else {
            return;
        };
        if !self.firebase_cfg.is_configured() {
            return;
        }
        // Stealth mode: do not set public current_watching on player start
        if self.profile.hide_watching_status
            && matches!(current_watching, firebase::CurrentWatchingUpdate::Set(_))
        {
            return;
        }
        let cfg = self.firebase_cfg.clone();
        let profile = self.profile.clone();
        let include_is_premium = self.profile_loaded;
        let entries = self.watched.clone();
        let tx = self.friends_tx.clone();
        let ctx_clone = ctx.clone();
        thread::spawn(move || {
            let effective_current = if profile.hide_watching_status {
                firebase::CurrentWatchingUpdate::Clear
            } else {
                current_watching
            };
            let res = firebase::push_public_status(
                &cfg,
                &session,
                &profile,
                &entries,
                effective_current,
                include_is_premium,
            );
            let _ = tx.send(FriendsMsg::PublicStatusPushed(res));
            ctx_clone.request_repaint();
        });
    }

    fn refresh_friends_async(&mut self, ctx: &egui::Context) {
        let Some(session) = self.session.clone() else {
            return;
        };
        if !self.firebase_cfg.is_configured() {
            return;
        }
        self.friends_busy = true;
        self.last_friends_refresh = Instant::now();
        let cfg = self.firebase_cfg.clone();
        let tx = self.friends_tx.clone();
        let ctx_clone = ctx.clone();
        thread::spawn(move || {
            let res = firebase::fetch_friends_list(&cfg, &session);
            let _ = tx.send(FriendsMsg::ListLoaded(res));
            ctx_clone.request_repaint();
        });
    }

    fn search_friends_async(&mut self, ctx: &egui::Context) {
        let Some(session) = self.session.clone() else {
            return;
        };
        let query = self.friends_search_buf.trim().to_string();
        if query.is_empty() {
            self.friends_search_results.clear();
            self.friends_notice = None;
            return;
        }
        self.friends_busy = true;
        self.friends_notice = None;
        let cfg = self.firebase_cfg.clone();
        let tx = self.friends_tx.clone();
        let ctx_clone = ctx.clone();
        thread::spawn(move || {
            let res = firebase::search_users_for_friends(&cfg, &session, &query);
            let _ = tx.send(FriendsMsg::SearchLoaded(res));
            ctx_clone.request_repaint();
        });
    }

    fn friend_action_async(&mut self, ctx: &egui::Context, target_uid: String, action: &'static str) {
        let Some(session) = self.session.clone() else {
            return;
        };
        self.friends_busy = true;
        let cfg = self.firebase_cfg.clone();
        let tx = self.friends_tx.clone();
        let ctx_clone = ctx.clone();
        thread::spawn(move || {
            let res = match action {
                "send" => firebase::send_friend_request(&cfg, &session, &target_uid)
                    .map(|s| (s, "Заявка в друзья отправлена!".to_string())),
                "accept" => firebase::accept_friend_request(&cfg, &session, &target_uid)
                    .map(|s| (s, "Заявка принята!".to_string())),
                _ => firebase::remove_friend_or_request(&cfg, &session, &target_uid)
                    .map(|s| (s, "Удалено из списка друзей.".to_string())),
            };
            let _ = tx.send(FriendsMsg::ActionDone(res));
            ctx_clone.request_repaint();
        });
    }

    fn fetch_chat_messages_async(&mut self, ctx: &egui::Context, friend_uid: String) {
        let Some(session) = self.session.clone() else {
            return;
        };
        if !self.firebase_cfg.is_configured() {
            return;
        }
        self.chat_busy = true;
        self.chat_last_poll = Some(Instant::now());
        let cfg = self.firebase_cfg.clone();
        let tx = self.friends_tx.clone();
        let ctx_c = ctx.clone();
        thread::spawn(move || {
            let res = firebase::fetch_chat_messages(&cfg, &session, &friend_uid);
            let _ = tx.send(FriendsMsg::ChatLoaded(friend_uid, res));
            ctx_c.request_repaint();
        });
    }

    fn send_chat_message_async(&mut self, ctx: &egui::Context, friend_uid: String) {
        let Some(session) = self.session.clone() else {
            return;
        };
        let text = self.chat_input_buf.trim().to_string();
        if text.is_empty() {
            return;
        }
        let sender_name = if !self.profile.nickname.trim().is_empty() {
            self.profile.nickname.trim().to_string()
        } else if firebase::is_valid_friend_code(&self.profile.friend_code) {
            format!("ID {}", self.profile.friend_code.trim())
        } else {
            "Пользователь".to_string()
        };
        self.chat_input_buf.clear();
        self.chat_busy = true;
        self.chat_error = None;
        let cfg = self.firebase_cfg.clone();
        let tx = self.friends_tx.clone();
        let ctx_c = ctx.clone();
        thread::spawn(move || {
            let res = firebase::send_chat_message(&cfg, &session, &friend_uid, &sender_name, &text);
            let _ = tx.send(FriendsMsg::ChatSent(friend_uid, res));
            ctx_c.request_repaint();
        });
    }

    fn fetch_release_comments_async(&mut self, ctx: &egui::Context, release_key: String) {
        if !self.firebase_cfg.is_configured() || release_key.trim().is_empty() {
            return;
        }
        self.comments_loading = true;
        self.comments_error = None;
        let cfg = self.firebase_cfg.clone();
        let session = self.session.clone();
        let tx = self.friends_tx.clone();
        let ctx_c = ctx.clone();
        thread::spawn(move || {
            let res = firebase::fetch_release_comments(&cfg, session.as_ref(), &release_key);
            let _ = tx.send(FriendsMsg::CommentsLoaded(release_key, res));
            ctx_c.request_repaint();
        });
    }

    fn post_release_comment_async(&mut self, ctx: &egui::Context, release_key: String) {
        let Some(session) = self.session.clone() else {
            return;
        };
        let text = self.comments_input_buf.trim().to_string();
        if text.is_empty() {
            return;
        }
        self.comments_posting = true;
        self.comments_error = None;
        let cfg = self.firebase_cfg.clone();
        let profile = self.profile.clone();
        let tx = self.friends_tx.clone();
        let ctx_c = ctx.clone();
        thread::spawn(move || {
            let res = firebase::post_release_comment(&cfg, &session, &profile, &release_key, &text);
            let _ = tx.send(FriendsMsg::CommentPosted(release_key, res));
            ctx_c.request_repaint();
        });
    }

    fn delete_release_comment_async(
        &mut self,
        ctx: &egui::Context,
        release_key: String,
        comment_id: String,
    ) {
        let Some(session) = self.session.clone() else {
            return;
        };
        let cfg = self.firebase_cfg.clone();
        let tx = self.friends_tx.clone();
        let ctx_c = ctx.clone();
        thread::spawn(move || {
            let res = firebase::delete_release_comment(&cfg, &session, &release_key, &comment_id);
            let _ = tx.send(FriendsMsg::CommentDeleted(release_key, comment_id, res));
            ctx_c.request_repaint();
        });
    }

    fn add_friend_anime_to_planned(&mut self, ctx: &egui::Context, item: &firebase::FriendWatchingItem) {
        let key = storage::normalize_title_key(&item.title);
        if self.watched.iter().any(|w| {
            (item.shikimori_id > 0 && w.shikimori_id == Some(item.shikimori_id))
                || storage::normalize_title_key(&w.title) == key
        }) {
            self.toast = Some((
                format!("«{}» уже есть в вашем списке", item.title),
                Instant::now() + Duration::from_secs(3),
            ));
            return;
        }
        let source = if item.source.eq_ignore_ascii_case("Shikimori") {
            AnimeSource::Shikimori
        } else {
            AnimeSource::AniLiberty
        };
        self.watched.push(WatchedEntry {
            id: item.anime_id,
            source,
            title: item.title.clone(),
            episodes_total: (item.episodes_total > 0).then_some(item.episodes_total),
            total_episodes: item.episodes_total,
            poster_url: (!item.poster_url.is_empty()).then_some(item.poster_url.clone()),
            thumb_url: (!item.poster_url.is_empty()).then_some(item.poster_url.clone()),
            shikimori_id: (item.shikimori_id > 0).then_some(item.shikimori_id),
            status: STATUS_PLANNED.to_string(),
            updated_at: firebase::now_unix(),
            ..Default::default()
        });
        self.mark_dirty_and_save(ctx);
        self.toast = Some((
            format!("Добавлено в «В планах»: {}", item.title),
            Instant::now() + Duration::from_secs(3),
        ));
    }

    fn start_auth(&mut self, ctx: &egui::Context, is_signup: bool) {
        self.last_auth_is_signup = is_signup;
        let email = self.auth_email.trim().to_string();
        let password = self.auth_password.clone();
        if email.is_empty() || password.is_empty() {
            self.auth_notice = Some(("Введите Email и пароль.".to_string(), true));
            return;
        }
        self.auth_busy = true;
        self.auth_notice = None;
        let cfg = self.firebase_cfg.clone();
        let tx = self.firebase_tx.clone();
        let ctx_clone = ctx.clone();

        thread::spawn(move || {
            let auth_res = if is_signup {
                firebase::sign_up(&cfg, &email, &password)
            } else {
                firebase::sign_in(&cfg, &email, &password)
            };
            match auth_res {
                Ok(session) => match firebase::fetch_cloud_watched(&cfg, &session) {
                    Ok((fresh_session, snap)) => {
                        let _ = tx.send(FirebaseMsg::AuthSuccess {
                            session: fresh_session,
                            cloud_entries: snap.entries,
                            cloud_updated_at: snap.updated_at,
                        });
                    }
                    Err(_) => {
                        let _ = tx.send(FirebaseMsg::AuthSuccess {
                            session,
                            cloud_entries: None,
                            cloud_updated_at: 0,
                        });
                    }
                },
                Err(err) => {
                    let _ = tx.send(FirebaseMsg::AuthError(err));
                }
            }
            ctx_clone.request_repaint();
        });
    }

    fn start_password_reset(&mut self, ctx: &egui::Context) {
        let email = self.auth_email.trim().to_string();
        if email.is_empty() {
            self.auth_notice = Some(("Введите почту в поле Email для сброса пароля.".to_string(), true));
            return;
        }
        self.auth_busy = true;
        self.auth_notice = None;
        let cfg = self.firebase_cfg.clone();
        let tx = self.firebase_tx.clone();
        let ctx_clone = ctx.clone();

        thread::spawn(move || {
            match firebase::send_password_reset(&cfg, &email) {
                Ok(()) => {
                    let _ = tx.send(FirebaseMsg::ResetSent(
                        "Письмо для сброса пароля отправлено на указанную почту".to_string(),
                    ));
                }
                Err(err) => {
                    let _ = tx.send(FirebaseMsg::AuthError(err));
                }
            }
            ctx_clone.request_repaint();
        });
    }

    fn complete_login_session(
        &mut self,
        ctx: &egui::Context,
        session: AuthSession,
        cloud_entries: Option<Vec<WatchedEntry>>,
        cloud_updated_at: u64,
        from_startup: bool,
    ) {
        let switched_uid =
            self.session.as_ref().map(|s| s.user_id.as_str()) != Some(session.user_id.as_str());
        if switched_uid {
            self.profile.friend_code.clear();
            self.profile_refresh_in_flight = None;
        }
        self.auth_notice = Some(("Вход выполнен успешно".to_string(), false));
        let _ = firebase::save_session(&session);
        self.session = Some(session);
        self.profile_loaded = !self.firebase_cfg.is_configured();

        if from_startup {
            if self.firebase_cfg.is_configured() {
                self.refresh_profile_async(ctx);
                self.auto_sync_async(ctx);
                self.refresh_friends_async(ctx);
            }
            return;
        }

        self.refresh_profile_async(ctx);
        self.push_profile_email_async(ctx);
        self.refresh_friends_async(ctx);

        let cloud_items = cloud_entries.unwrap_or_default();
        let merge = storage::merge_watched_for_sync(
            "login",
            &self.watched,
            self.local_updated_at,
            self.is_dirty,
            &cloud_items,
            cloud_updated_at,
        );
        for line in &merge.logs {
            debug_log(line);
        }
        if merge.local_changed || self.watched.len() != merge.entries.len() {
            self.watched = merge.entries;
            let _ = storage::save_watched(&self.watched);
            storage::sync_local_playback_timecodes_from_entries(&self.watched);
                                        storage::sync_local_player_sources_from_entries(&self.watched);
            self.sync_note_buffer_from_watched();
        }
        self.local_updated_at = merge.merged_updated_at;
        storage::save_sync_meta(&storage::SyncMeta {
            local_updated_at: self.local_updated_at,
            last_synced_at: firebase::now_unix(),
        });
        if merge.cloud_needs_push {
            self.is_dirty = true;
            self.dirty_push_deadline = None;
            self.push_cloud_async(ctx);
        } else {
            self.is_dirty = false;
            self.dirty_push_deadline = None;
            let hhmm = local_hh_mm();
            self.last_sync_hhmm = Some(hhmm.clone());
            self.cloud_status = Some(format!("Автосинхронизация • {hhmm}"));
        }
        if !self.watched.is_empty() && !self.ongoing_check_started {
            self.start_ongoing_check(ctx);
        }
    }

    fn push_trusted_device_to_firestore_async(
        &self,
        session: AuthSession,
        trusted_until: u64,
    ) {
        if !self.firebase_cfg.is_configured() {
            return;
        }
        let cfg = self.firebase_cfg.clone();
        let dev_id = self.device_id.clone();
        let dev_name = self.device_name.clone();
        thread::spawn(move || {
            let _ = firebase::push_trusted_device(&cfg, &session, &dev_id, &dev_name, trusted_until);
        });
    }

    fn check_2fa_device_async(&mut self, ctx: &egui::Context, silent: bool) {
        if !silent {
            self.two_fa_checking_device = true;
            self.two_fa_busy = true;
        }
        let email = if !self.two_fa_email.is_empty() {
            self.two_fa_email.clone()
        } else if let Some(ref p) = self.pending_2fa_login {
            p.session.email.clone()
        } else if let Some(ref s) = self.session {
            s.email.clone()
        } else {
            firebase::ADMIN_EMAIL.to_string()
        };
        let uid = if !self.two_fa_uid.is_empty() {
            self.two_fa_uid.clone()
        } else if let Some(ref p) = self.pending_2fa_login {
            p.session.user_id.clone()
        } else if let Some(ref s) = self.session {
            s.user_id.clone()
        } else {
            String::new()
        };
        let device_id = self.device_id.clone();
        let tx = self.two_fa_tx.clone();
        let ctx_c = ctx.clone();
        thread::spawn(move || {
            let res = firebase::check_admin_2fa_trusted(&uid, &email, &device_id);
            let _ = tx.send(TwoFaMsg::DeviceChecked { res, silent });
            ctx_c.request_repaint();
        });
    }

    fn send_2fa_code_async(&mut self, ctx: &egui::Context, action: &str) {
        self.two_fa_action = action.to_string();
        self.two_fa_busy = true;
        self.two_fa_notice = Some((i18n::tr("Отправка 2FA-кода на Email / в Telegram...", "Sending 2FA code to Email / Telegram...").to_string(), false));
        let email = if !self.two_fa_email.is_empty() {
            self.two_fa_email.clone()
        } else if let Some(ref s) = self.session {
            s.email.clone()
        } else {
            firebase::ADMIN_EMAIL.to_string()
        };
        let uid = if !self.two_fa_uid.is_empty() {
            self.two_fa_uid.clone()
        } else if let Some(ref s) = self.session {
            s.user_id.clone()
        } else {
            String::new()
        };
        let act = action.to_string();
        let tx = self.two_fa_tx.clone();
        let ctx_c = ctx.clone();
        thread::spawn(move || {
            let res = firebase::send_admin_2fa_code(&email, &uid, &act);
            let _ = tx.send(TwoFaMsg::CodeSent(res));
            ctx_c.request_repaint();
        });
    }

    fn verify_2fa_code_async(&mut self, ctx: &egui::Context) {
        let code = self.two_fa_code_buf.trim().to_string();
        if code.len() != 6 || !code.chars().all(|c| c.is_ascii_digit()) {
            self.two_fa_notice = Some((i18n::tr("Введите 6-значный цифровой код.", "Enter the 6-digit numeric code.").to_string(), true));
            return;
        }
        self.two_fa_busy = true;
        self.two_fa_notice = Some((i18n::tr("Проверка кода...", "Verifying code...").to_string(), false));
        let uid = if !self.two_fa_uid.is_empty() {
            self.two_fa_uid.clone()
        } else if let Some(ref s) = self.session {
            s.user_id.clone()
        } else {
            String::new()
        };
        let email = if !self.two_fa_email.is_empty() {
            self.two_fa_email.clone()
        } else {
            firebase::ADMIN_EMAIL.to_string()
        };
        let device_id = self.device_id.clone();
        let device_name = self.device_name.clone();
        let tx = self.two_fa_tx.clone();
        let ctx_c = ctx.clone();
        thread::spawn(move || {
            let res = firebase::verify_admin_2fa_code(&uid, &email, &code, &device_id, &device_name);
            let _ = tx.send(TwoFaMsg::Verified(res));
            ctx_c.request_repaint();
        });
    }

    fn open_2fa_for_admin_grant(&mut self, ctx: &egui::Context) {
        if let Some(ref s) = self.session {
            self.two_fa_uid = s.user_id.clone();
            self.two_fa_email = s.email.clone();
        }
        self.two_fa_code_buf.clear();
        self.show_2fa_modal = true;
        self.send_2fa_code_async(ctx, "admin_grant");
    }

    fn execute_admin_grant_with_token(&mut self, ctx: &egui::Context, req: PendingAdminGrant) {
        let Some(token) = self.admin_2fa_token.clone() else {
            self.pending_admin_grant = Some(req);
            self.open_2fa_for_admin_grant(ctx);
            return;
        };
        self.admin_busy = true;
        self.admin_notice = None;
        let tx = self.profile_tx.clone();
        let ctx_c = ctx.clone();
        thread::spawn(move || {
            let res = firebase::admin_grant_via_cloud(
                &token,
                &req.target_email,
                req.grant,
                req.days,
                req.permanent,
            );
            let _ = tx.send(ProfileMsg::AdminResult(res));
            ctx_c.request_repaint();
        });
    }

    fn logout(&mut self) {
        firebase::clear_session();
        firebase::reset_last_seen_throttle();
        storage::clear_watched_cache();
        storage::clear_sync_meta();
        self.session = None;
        self.profile = firebase::ProfileData::default();
        self.profile_loaded = true;
        self.player_sources_dirty = true;
        self.admin_2fa_token = None;
        self.two_fa_checking_device = false;
        self.pending_2fa_login = None;
        self.pending_admin_grant = None;
        self.show_2fa_modal = false;
        self.watched.clear();
        self.open_folders.clear();
        self.cloud_status = None;
        self.cloud_busy = false;
        self.pending_cloud_flush_after_busy = false;
        self.last_cloud_progress_write = None;
        self.pending_current_watching_update = firebase::CurrentWatchingUpdate::Keep;
        self.current_watching_is_set = false;
        self.last_pushed_current_watching_key = None;
        self.player_session_had_change = false;
        self.is_dirty = false;
        self.dirty_push_deadline = None;
        self.local_updated_at = 0;
        self.last_sync_hhmm = None;
        self.auth_notice = Some(("Вы вышли из аккаунта.".to_string(), false));
    }

    fn export_to_txt(&mut self) {
        if let Some(path) = rfd::FileDialog::new()
            .set_file_name("anime_list.txt")
            .add_filter(i18n::tr("Текстовый файл", "Text file"), &["txt"])
            .save_file()
        {
            match storage::export_watched_txt(&path, &self.watched) {
                Ok(()) => {
                    self.toast = Some((
                        "Список успешно сохранён в .txt".to_string(),
                        Instant::now() + Duration::from_secs(4),
                    ));
                }
                Err(err) => {
                    self.status_error = Some(err);
                }
            }
        }
    }

    fn import_from_txt(&mut self, ctx: &egui::Context) {
        if let Some(path) = rfd::FileDialog::new()
            .add_filter(i18n::tr("Текстовые файлы", "Text files"), &["txt"])
            .pick_file()
        {
            match storage::import_watched_txt(&path, &mut self.watched) {
                Ok(added) => {
                    if added > 0 {
                        self.mark_dirty_and_save(ctx);
                        self.toast = Some((
                            format!("Импортировано новых тайтлов: {added}"),
                            Instant::now() + Duration::from_secs(4),
                        ));
                    } else {
                        self.toast = Some((
                            "Новых тайтлов не найдено".to_string(),
                            Instant::now() + Duration::from_secs(4),
                        ));
                    }
                }
                Err(err) => {
                    self.status_error = Some(err);
                }
            }
        }
    }

    fn export_to_json(&mut self) {
        let default_name = format!("lainy_anime_backup_{}.json", storage::today_ymd_utc());
        if let Some(path) = rfd::FileDialog::new()
            .set_file_name(&default_name)
            .add_filter(i18n::tr("JSON-бэкап", "JSON backup"), &["json"])
            .save_file()
        {
            match storage::export_watched_json(&path, &self.watched) {
                Ok(()) => {
                    self.toast = Some((
                        "Полный бэкап сохранён в .json".to_string(),
                        Instant::now() + Duration::from_secs(4),
                    ));
                }
                Err(err) => {
                    self.status_error = Some(err);
                }
            }
        }
    }

    fn export_to_shikimori_json(&mut self) {
        let default_name = format!("shikimori_anime_list_{}.json", storage::today_ymd_utc());
        if let Some(path) = rfd::FileDialog::new()
            .set_file_name(&default_name)
            .add_filter("Shikimori JSON", &["json"])
            .save_file()
        {
            match storage::export_watched_shikimori_json(&path, &self.watched) {
                Ok((exported, skipped)) => {
                    let msg = if skipped > 0 {
                        format!(
                            "Экспорт для Shikimori: сохранено {exported} (пропущено без Shikimori ID: {skipped})"
                        )
                    } else {
                        format!("Экспорт для Shikimori: сохранено {exported}")
                    };
                    self.toast = Some((msg, Instant::now() + Duration::from_secs(5)));
                }
                Err(err) => {
                    self.status_error = Some(err);
                }
            }
        }
    }

    fn import_from_json(&mut self, ctx: &egui::Context) {
        if let Some(path) = rfd::FileDialog::new()
            .add_filter(i18n::tr("JSON-файлы", "JSON files"), &["json"])
            .pick_file()
        {
            match storage::import_watched_json(&path, &mut self.watched) {
                Ok((added, updated)) => {
                    if added > 0 || updated > 0 {
                        self.mark_dirty_and_save(ctx);
                    }
                    self.toast = Some((
                        format!("Восстановлено из .json: добавлено {added}, обновлено {updated}"),
                        Instant::now() + Duration::from_secs(4),
                    ));
                }
                Err(err) => {
                    self.status_error = Some(err);
                }
            }
        }
    }

    fn all_library_genres(&self) -> Vec<String> {
        let mut set: HashSet<String> = HashSet::new();
        for w in &self.watched {
            for g in &w.genres {
                let t = g.trim();
                if !t.is_empty() {
                    set.insert(t.to_string());
                }
            }
        }
        let mut list: Vec<String> = set.into_iter().collect();
        list.sort_by(|a, b| a.to_lowercase().cmp(&b.to_lowercase()));
        list
    }

    fn grouped_entries_for_tab_filtered(
        &self,
        tab: HomeTab,
        genre_filter: Option<&str>,
        apply_sort: bool,
    ) -> Vec<storage::WatchedGroup> {
        let filtered: Vec<(usize, WatchedEntry)> = self
            .watched
            .iter()
            .enumerate()
            .filter(|(_, w)| {
                let st_ok = match tab {
                    HomeTab::All => true,
                    HomeTab::Watching => normalize_status(&w.status) == STATUS_WATCHING,
                    HomeTab::Planned => normalize_status(&w.status) == STATUS_PLANNED,
                    HomeTab::Watched => normalize_status(&w.status) == STATUS_WATCHED,
                    HomeTab::Dropped => normalize_status(&w.status) == STATUS_DROPPED,
                    HomeTab::Stats | HomeTab::Calendar => false,
                };
                if !st_ok {
                    return false;
                }
                if let Some(g) = genre_filter {
                    w.genres.iter().any(|item| item.trim().eq_ignore_ascii_case(g))
                } else {
                    true
                }
            })
            .map(|(i, w)| (i, w.clone()))
            .collect();
        let mut groups = storage::group_watched_indexed(&filtered);
        if apply_sort {
            match self.sort_order {
                SortOrder::DateAddedDesc => {
                    groups.sort_by(|a, b| {
                        let max_a = a.items.iter().map(|(i, _)| *i).max().unwrap_or(0);
                        let max_b = b.items.iter().map(|(i, _)| *i).max().unwrap_or(0);
                        max_b.cmp(&max_a)
                    });
                }
                SortOrder::RatingDesc => {
                    groups.sort_by(|a, b| {
                        let ra = a.items.iter().filter_map(|(_, e)| e.rating).max().unwrap_or(0);
                        let rb = b.items.iter().filter_map(|(_, e)| e.rating).max().unwrap_or(0);
                        rb.cmp(&ra)
                            .then_with(|| a.title.to_lowercase().cmp(&b.title.to_lowercase()))
                    });
                }
                SortOrder::TitleAsc => {
                    groups.sort_by(|a, b| a.title.to_lowercase().cmp(&b.title.to_lowercase()));
                }
                SortOrder::YearDesc => {
                    groups.sort_by(|a, b| {
                        let ya = a.items.iter().filter_map(|(_, e)| e.year).max().unwrap_or(0);
                        let yb = b.items.iter().filter_map(|(_, e)| e.year).max().unwrap_or(0);
                        yb.cmp(&ya)
                            .then_with(|| a.title.to_lowercase().cmp(&b.title.to_lowercase()))
                    });
                }
            }
        }
        groups
    }

    fn grouped_entries_for_tab(&self, tab: HomeTab) -> Vec<storage::WatchedGroup> {
        self.grouped_entries_for_tab_filtered(tab, None, false)
    }

    fn start_planned_roulette(&mut self, ctx: &egui::Context) {
        let planned: Vec<WatchedEntry> = self
            .watched
            .iter()
            .filter(|w| normalize_status(&w.status) == STATUS_PLANNED)
            .filter(|w| {
                if !self.roulette_short_only {
                    true
                } else {
                    let ep = w.effective_total_episodes();
                    ep > 0 && ep <= 13
                }
            })
            .cloned()
            .collect();
        if planned.is_empty() {
            let msg = if self.roulette_short_only {
                i18n::tr("В списке «В планах» нет коротких тайтлов (до 13 серий).", "No short titles (up to 13 eps) in Planned list.")
            } else {
                i18n::tr("Список «В планах» пуст.", "Planned list is empty.")
            };
            self.toast = Some((msg.to_string(), Instant::now() + Duration::from_secs(3)));
            return;
        }
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos() as usize)
            .unwrap_or(0);
        let mut idx =
            (nanos ^ (nanos >> 16) ^ planned.len().wrapping_mul(2654435761)) % planned.len();
        if planned.len() > 1 {
            if let Some(ref prev) = self.last_random_title {
                if planned[idx].title == *prev {
                    idx = (idx + 1) % planned.len();
                }
            }
        }
        self.last_random_title = Some(planned[idx].title.clone());
        self.roulette_candidates = planned;
        self.roulette_target_idx = idx;
        self.roulette_started_at = Some(Instant::now());
        self.roulette_finished = false;
        self.show_roulette_modal = true;
        ctx.request_repaint();
    }

    fn render_roulette_modal(&mut self, ctx: &egui::Context) {
        if !self.show_roulette_modal {
            return;
        }
        let accent = self.accent_primary();
        let accent_sec = self.accent_secondary();
        let mut open = self.show_roulette_modal;
        let mut watch_now: Option<AnimeRelease> = None;
        let mut spin_again = false;

        let total_steps: usize = 16;
        let duration_secs: f32 = 1.8;
        let elapsed = self
            .roulette_started_at
            .map(|s| s.elapsed().as_secs_f32())
            .unwrap_or(duration_secs);
        let progress = (elapsed / duration_secs).clamp(0.0, 1.0);
        let eased = 1.0 - (1.0 - progress).powi(3);
        let step = (eased * total_steps as f32).floor() as usize;
        if progress >= 1.0 {
            self.roulette_finished = true;
        } else {
            ctx.request_repaint();
        }

        let current_entry: Option<WatchedEntry> = if self.roulette_candidates.is_empty() {
            None
        } else {
            let n = self.roulette_candidates.len();
            let display_idx = if self.roulette_finished {
                self.roulette_target_idx % n
            } else {
                (self.roulette_target_idx + total_steps.saturating_sub(step)) % n
            };
            self.roulette_candidates.get(display_idx).cloned()
        };

        let win_w = (ctx.screen_rect().width() - 32.0).clamp(360.0, 480.0);
        egui::Window::new(i18n::tr("🎲 Рулетка «Запланировано»", "🎲 Planned Roulette"))
            .open(&mut open)
            .collapsible(false)
            .resizable(false)
            .min_width(win_w)
            .max_width(win_w)
            .anchor(egui::Align2::CENTER_CENTER, [0.0, 0.0])
            .frame(
                egui::Frame::window(&ctx.style())
                    .fill(Color32::from_rgb(18, 24, 41))
                    .stroke(Stroke::new(1.5, if self.roulette_finished { accent_sec } else { accent }))
                    .rounding(Rounding::same(14.0))
                    .inner_margin(egui::Margin::same(16.0)),
            )
            .show(ctx, |ui| {
                // Filter toggle: Все | Короткие до 13 серий
                ui.horizontal(|ui| {
                    ui.label(
                        RichText::new(i18n::tr("Фильтр:", "Filter:"))
                            .size(12.0)
                            .color(Color32::from_rgb(160, 175, 200)),
                    );
                    let all_active = !self.roulette_short_only;
                    if ui
                        .add(
                            egui::Button::new(
                                RichText::new(i18n::tr("Все", "All"))
                                    .size(12.0)
                                    .strong()
                                    .color(if all_active {
                                        Color32::WHITE
                                    } else {
                                        Color32::from_rgb(175, 190, 215)
                                    }),
                            )
                            .fill(if all_active {
                                Color32::from_rgba_unmultiplied(accent.r(), accent.g(), accent.b(), 55)
                            } else {
                                Color32::from_rgb(22, 30, 51)
                            })
                            .stroke(Stroke::new(
                                1.0,
                                if all_active {
                                    accent
                                } else {
                                    Color32::from_rgb(35, 46, 74)
                                },
                            ))
                            .rounding(Rounding::same(7.0)),
                        )
                        .clicked()
                    {
                        self.roulette_short_only = false;
                        spin_again = true;
                    }
                    let short_active = self.roulette_short_only;
                    if ui
                        .add(
                            egui::Button::new(
                                RichText::new(i18n::tr("Короткие до 13 серий", "Short (up to 13 eps)"))
                                    .size(12.0)
                                    .strong()
                                    .color(if short_active {
                                        Color32::WHITE
                                    } else {
                                        Color32::from_rgb(175, 190, 215)
                                    }),
                            )
                            .fill(if short_active {
                                Color32::from_rgba_unmultiplied(accent_sec.r(), accent_sec.g(), accent_sec.b(), 55)
                            } else {
                                Color32::from_rgb(22, 30, 51)
                            })
                            .stroke(Stroke::new(
                                1.0,
                                if short_active {
                                    accent_sec
                                } else {
                                    Color32::from_rgb(35, 46, 74)
                                },
                            ))
                            .rounding(Rounding::same(7.0)),
                        )
                        .clicked()
                    {
                        self.roulette_short_only = true;
                        spin_again = true;
                    }
                });

                ui.add_space(12.0);
                let status_text = if self.roulette_finished {
                    i18n::tr("✨ Выпало аниме!", "✨ Selected anime!")
                } else {
                    i18n::tr("🎰 Крутим рулетку...", "🎰 Spinning...")
                };
                ui.vertical_centered(|ui| {
                    ui.label(
                        RichText::new(status_text)
                            .size(14.0)
                            .strong()
                            .color(if self.roulette_finished {
                                accent_sec
                            } else {
                                accent
                            }),
                    );
                });
                ui.add_space(8.0);

                if let Some(entry) = &current_entry {
                    let card_border = if self.roulette_finished {
                        Stroke::new(2.2, accent_sec)
                    } else {
                        Stroke::new(1.2, accent)
                    };
                    let card_fill = if self.roulette_finished {
                        Color32::from_rgb(24, 28, 52)
                    } else {
                        Color32::from_rgb(16, 22, 38)
                    };
                    egui::Frame::none()
                        .fill(card_fill)
                        .stroke(card_border)
                        .rounding(Rounding::same(12.0))
                        .inner_margin(egui::Margin::same(12.0))
                        .show(ui, |ui| {
                            ui.set_width(ui.available_width());
                            ui.horizontal(|ui| {
                                let poster_size = Vec2::new(76.0, 108.0);
                                let rel = AnimeRelease::from(entry);
                                let poster_url = rel.poster_thumb_url().or_else(|| rel.poster_full_url());
                                if let Some(url) = poster_url {
                                    if let ImageState::Loaded(tex) = self.get_or_load_image_cached(
                                        ctx,
                                        &url,
                                        rel.effective_shikimori_id(),
                                        true,
                                    ) {
                                        ui.add(
                                            egui::Image::new(tex)
                                                .fit_to_exact_size(poster_size)
                                                .rounding(Rounding::same(8.0)),
                                        );
                                    } else {
                                        let (rect, _) = ui.allocate_exact_size(poster_size, egui::Sense::hover());
                                        ui.painter().rect_filled(rect, Rounding::same(8.0), Color32::from_rgb(22, 30, 51));
                                    }
                                } else {
                                    let (rect, _) = ui.allocate_exact_size(poster_size, egui::Sense::hover());
                                    ui.painter().rect_filled(rect, Rounding::same(8.0), Color32::from_rgb(22, 30, 51));
                                }

                                ui.add_space(10.0);
                                ui.vertical(|ui| {
                                    ui.label(
                                        RichText::new(entry.localized_title())
                                            .size(15.5)
                                            .strong()
                                            .color(Color32::from_rgb(245, 248, 255)),
                                    );
                                    if let Some(eng) = &entry.english_title {
                                        if !eng.trim().is_empty() && eng != &entry.title {
                                            ui.label(
                                                RichText::new(eng)
                                                    .size(11.5)
                                                    .color(Color32::from_rgb(148, 163, 184)),
                                            );
                                        }
                                    }
                                    ui.add_space(6.0);
                                    let mut meta_parts = Vec::new();
                                    if let Some(y) = entry.year {
                                        meta_parts.push(y.to_string());
                                    }
                                    let ep_total = entry.effective_total_episodes();
                                    if ep_total > 0 {
                                        meta_parts.push(if i18n::is_en() { format!("{ep_total} ep.") } else { format!("{ep_total} эп.") });
                                    }
                                    if let Some(t) = &entry.release_type {
                                        if !t.is_empty() {
                                            meta_parts.push(t.clone());
                                        }
                                    }
                                    if !meta_parts.is_empty() {
                                        ui.label(
                                            RichText::new(meta_parts.join("  •  "))
                                                .size(12.0)
                                                .color(accent),
                                        );
                                    }
                                    if !entry.genres.is_empty() {
                                        ui.add_space(4.0);
                                        let g_line = entry
                                            .genres
                                            .iter()
                                            .take(4)
                                            .cloned()
                                            .collect::<Vec<_>>()
                                            .join(", ");
                                        ui.label(
                                            RichText::new(g_line)
                                                .size(11.0)
                                                .color(Color32::from_rgb(148, 163, 184)),
                                        );
                                    }
                                });
                            });
                        });
                }

                ui.add_space(14.0);
                ui.horizontal(|ui| {
                    let can_act = self.roulette_finished && current_entry.is_some();
                    if ui
                        .add_enabled(
                            can_act,
                            egui::Button::new(
                                RichText::new(i18n::tr("▶ Смотреть сейчас", "▶ Watch now"))
                                    .size(13.5)
                                    .strong()
                                    .color(Color32::from_rgb(10, 14, 24)),
                            )
                            .fill(accent)
                            .rounding(Rounding::same(9.0))
                            .min_size(Vec2::new(175.0, 34.0)),
                        )
                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                        .clicked()
                    {
                        if let Some(entry) = current_entry {
                            watch_now = Some(AnimeRelease::from(&entry));
                        }
                    }

                    ui.add_space(8.0);
                    if ui
                        .add(
                            egui::Button::new(
                                RichText::new(i18n::tr("🎲 Крутить ещё", "🎲 Spin again"))
                                    .size(13.0)
                                    .strong()
                                    .color(Color32::from_rgb(235, 240, 255)),
                            )
                            .fill(Color32::from_rgb(26, 34, 58))
                            .stroke(Stroke::new(1.0, accent_sec))
                            .rounding(Rounding::same(9.0))
                            .min_size(Vec2::new(130.0, 34.0)),
                        )
                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                        .clicked()
                    {
                        spin_again = true;
                    }
                });
            });

        self.show_roulette_modal = open;
        if let Some(rel) = watch_now {
            self.show_roulette_modal = false;
            self.open_detail(ctx, rel);
        } else if spin_again {
            self.start_planned_roulette(ctx);
        }
    }

    fn render_home(&mut self, ctx: &egui::Context, ui: &mut egui::Ui) {
        let all_count = self.grouped_entries_for_tab(HomeTab::All).len();
        let watching_count = self.grouped_entries_for_tab(HomeTab::Watching).len();
        let planned_count = self.grouped_entries_for_tab(HomeTab::Planned).len();
        let watched_count = self.grouped_entries_for_tab(HomeTab::Watched).len();
        let dropped_count = self.grouped_entries_for_tab(HomeTab::Dropped).len();

        let active_groups = if matches!(self.home_tab, HomeTab::Stats | HomeTab::Calendar) {
            Vec::new()
        } else {
            self.grouped_entries_for_tab_filtered(
                self.home_tab,
                self.selected_genre.as_deref(),
                true,
            )
        };
        let total_count = match self.home_tab {
            HomeTab::All | HomeTab::Stats | HomeTab::Calendar => all_count,
            _ => active_groups.len(),
        };

        let mut action_export_txt = false;
        let mut action_import_txt = false;
        let mut action_export_json = false;
        let mut action_export_shiki_json = false;
        let mut action_import_json = false;
        let mut action_shiki_import = false;

        ui.horizontal(|ui| {
            if let Some(logo) = &self.app_logo {
                ui.add(
                    egui::Image::new(logo)
                        .fit_to_exact_size(Vec2::new(30.0, 30.0))
                        .rounding(Rounding::same(15.0)),
                );
                ui.add_space(4.0);
            }
            ui.label(
                RichText::new("Lainy Anime Tracker")
                    .size(21.0)
                    .strong()
                    .color(Color32::from_rgb(240, 246, 255)),
            );
            ui.label(
                RichText::new("✦")
                    .size(15.0)
                    .color(Color32::from_rgb(0, 229, 255)),
            );
            ui.label(
                RichText::new(APP_VERSION)
                    .size(12.0)
                    .color(Color32::from_rgb(125, 140, 170)),
            );
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                egui::Frame::none()
                    .fill(Color32::from_rgb(22, 27, 42))
                    .stroke(Stroke::new(1.0, Color32::from_rgb(0, 229, 255)))
                    .rounding(Rounding::same(8.0))
                    .inner_margin(egui::Margin::symmetric(10.0, 4.0))
                    .show(ui, |ui| {
                        ui.label(
                            RichText::new(format!(
                                "✦ {}: {total_count}",
                                i18n::tr("Всего", "Total")
                            ))
                                .size(12.5)
                                .strong()
                                .color(Color32::from_rgb(0, 229, 255)),
                        );
                    });

                ui.add_space(5.0);
                let snow_on = self.app_prefs.snow_enabled;
                if ui
                    .add(
                        egui::Button::new(
                            RichText::new("❄")
                                .size(13.0)
                                .color(if snow_on {
                                    Color32::from_rgb(125, 211, 252)
                                } else {
                                    Color32::from_rgb(100, 116, 139)
                                }),
                        )
                        .fill(if snow_on {
                            Color32::from_rgb(18, 36, 56)
                        } else {
                            Color32::from_rgb(20, 24, 38)
                        })
                        .stroke(Stroke::new(
                            1.0_f32,
                            if snow_on {
                                Color32::from_rgb(56, 189, 248)
                            } else {
                                Color32::from_rgb(48, 58, 82)
                            },
                        ))
                        .rounding(Rounding::same(8.0)),
                    )
                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                    .on_hover_text(if snow_on {
                        i18n::tr("Падающий снег: ВКЛ", "Falling snow: ON")
                    } else {
                        i18n::tr("Падающий снег: ВЫКЛ", "Falling snow: OFF")
                    })
                    .clicked()
                {
                    self.app_prefs.snow_enabled = !self.app_prefs.snow_enabled;
                    storage::save_app_prefs(&self.app_prefs);
                    self.snow.register_snow_toggle_tap();
                }

                ui.add_space(6.0);

                ui.menu_button(
                    RichText::new(i18n::tr("📦 Импорт / Экспорт ▾", "📦 Import / Export ▾"))
                        .size(12.0)
                        .color(Color32::from_rgb(220, 230, 250)),
                    |ui| {
                        ui.set_min_width(220.0);
                        if ui.button(i18n::tr("Сохранить в .txt", "Save to .txt")).clicked() {
                            action_export_txt = true;
                            ui.close_menu();
                        }
                        if ui.button(i18n::tr("Загрузить из .txt", "Load from .txt")).clicked() {
                            action_import_txt = true;
                            ui.close_menu();
                        }
                        ui.separator();
                        if ui.button(i18n::tr("💾 Полный бэкап (.json)", "💾 Full backup (.json)")).clicked() {
                            action_export_json = true;
                            ui.close_menu();
                        }
                        if ui.button(i18n::tr("📂 Восстановить из .json", "📂 Restore from .json")).clicked() {
                            action_import_json = true;
                            ui.close_menu();
                        }
                        ui.separator();
                        if ui.button(i18n::tr("🌸 Импорт со Shikimori", "🌸 Import from Shikimori")).clicked() {
                            action_shiki_import = true;
                            ui.close_menu();
                        }
                        if ui.button(i18n::tr("🌸 Экспорт для Shikimori (.json)", "🌸 Export for Shikimori (.json)")).clicked() {
                            action_export_shiki_json = true;
                            ui.close_menu();
                        }
                    },
                );

                ui.add_space(5.0);

                if self.session.is_some() {
                    if ui
                        .add_enabled(
                            !self.cloud_busy,
                            egui::Button::new(
                                RichText::new("↻")
                                    .size(13.0)
                                    .color(Color32::from_rgb(0, 229, 255)),
                            )
                            .fill(Color32::from_rgb(20, 34, 48))
                            .stroke(Stroke::new(1.0, Color32::from_rgb(44, 86, 112)))
                            .rounding(Rounding::same(7.0)),
                        )
                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                        .on_hover_text(i18n::tr("Синхронизировать с облаком", "Sync with cloud"))
                        .clicked()
                    {
                        self.auto_sync_async(ctx);
                    }
                    if let Some(status) = &self.cloud_status {
                        ui.add_space(4.0);
                        let is_err = status.starts_with("Офлайн");
                        ui.label(
                            RichText::new(i18n::t(status).into_owned())
                                .size(11.5)
                                .color(if is_err {
                                    Color32::from_rgb(235, 130, 130)
                                } else {
                                    Color32::from_rgb(130, 225, 185)
                                }),
                        );
                    }
                    ui.add_space(5.0);
                }

                if let Some(sess) = &self.session {
                    let display_name = if !self.profile.nickname.trim().is_empty() {
                        self.profile.nickname.trim().to_string()
                    } else {
                        sess.email.clone()
                    };
                    let tier_badge = match self.profile.effective_tier() {
                        "premium" => " ✦",
                        "special" => " 👑",
                        _ => "",
                    };
                    let mut open_prof = false;
                    let pill = egui::Frame::none()
                        .fill(Color32::from_rgb(18, 24, 41))
                        .stroke(Stroke::new(
                            1.0,
                            if self.profile.is_premium_active() {
                                Color32::from_rgb(168, 85, 247)
                            } else {
                                Color32::from_rgb(56, 189, 248)
                            },
                        ))
                        .rounding(Rounding::same(8.0))
                        .inner_margin(egui::Margin::symmetric(8.0, 4.0))
                        .show(ui, |ui| {
                            ui.horizontal(|ui| {
                                ui.spacing_mut().item_spacing.x = 6.0;
                                draw_avatar_with_frame(
                                    ui,
                                    ctx,
                                    self.avatar_tex.as_ref(),
                                    20.0,
                                    10.0,
                                    self.profile.effective_avatar_frame(),
                                    self.profile.is_premium_active(),
                                    self.accent_primary(),
                                );
                                ui.label(
                                    RichText::new(format!("{display_name}{tier_badge}"))
                                        .size(12.0)
                                        .strong()
                                        .color(Color32::from_rgb(230, 242, 255)),
                                );
                                if self.profile.watch_streak_days > 0 {
                                    ui.label(
                                        RichText::new(format!("🔥 {}", self.profile.watch_streak_days))
                                            .size(11.5)
                                            .strong()
                                            .color(Color32::from_rgb(251, 146, 60)),
                                    );
                                }
                            });
                        })
                        .response
                        .interact(egui::Sense::click())
                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                        .on_hover_text(i18n::tr("Открыть профиль и подписку", "Open profile and subscription"));
                    if pill.clicked() {
                        open_prof = true;
                    }
                    if open_prof {
                        self.show_profile_window = !self.show_profile_window;
                        if self.show_profile_window {
                            self.profile_nick_buf = self.profile.nickname.clone();
                            self.refresh_profile_async(ctx);
                        }
                    }

                    ui.add_space(5.0);
                    let pending_in = self
                        .friends_list
                        .iter()
                        .filter(|f| f.status == "pending_in")
                        .count();
                    let friends_lbl = if pending_in > 0 {
                        format!("{} ({pending_in})", i18n::tr("👥 Друзья", "👥 Friends"))
                    } else {
                        i18n::tr("👥 Друзья", "👥 Friends").to_string()
                    };
                    if ui
                        .add(
                            egui::Button::new(
                                RichText::new(friends_lbl)
                                    .size(12.0)
                                    .strong()
                                    .color(if pending_in > 0 {
                                        Color32::from_rgb(74, 222, 128)
                                    } else {
                                        Color32::from_rgb(215, 232, 255)
                                    }),
                            )
                            .fill(Color32::from_rgb(18, 24, 41))
                            .stroke(Stroke::new(
                                1.0,
                                if pending_in > 0 {
                                    Color32::from_rgb(74, 222, 128)
                                } else {
                                    Color32::from_rgb(34, 211, 238)
                                },
                            ))
                            .rounding(Rounding::same(8.0)),
                        )
                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                        .on_hover_text(i18n::tr("Друзья", "Friends"))
                        .clicked()
                    {
                        self.show_friends_window = !self.show_friends_window;
                        if self.show_friends_window {
                            self.selected_friend_uid = None;
                            self.refresh_friends_async(ctx);
                        }
                    }
                } else if ui
                    .add(
                        egui::Button::new(
                            RichText::new(i18n::tr("✨ Войти / Облако", "✨ Sign In / Cloud"))
                                .size(12.0)
                                .color(Color32::from_rgb(245, 200, 255)),
                        )
                        .fill(Color32::from_rgb(28, 22, 54))
                        .stroke(Stroke::new(1.0, Color32::from_rgb(168, 85, 247)))
                        .rounding(Rounding::same(8.0)),
                    )
                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                    .clicked()
                {
                    self.show_auth_window = !self.show_auth_window;
                }

                if let Some(upd) = self.available_update.clone() {
                    ui.add_space(5.0);
                    if ui
                        .add(
                            egui::Button::new(
                                RichText::new(i18n::t(&format!("⬆ Обновить до {}", upd.tag_name)).into_owned())
                                    .size(12.0)
                                    .strong()
                                    .color(Color32::from_rgb(15, 24, 34)),
                            )
                            .fill(Color32::from_rgb(0, 229, 255))
                            .rounding(Rounding::same(7.0)),
                        )
                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                        .clicked()
                    {
                        open_in_browser(&upd.download_url);
                    }
                }
            });
        });

        if action_export_txt {
            self.export_to_txt();
        }
        if action_import_txt {
            self.import_from_txt(ctx);
        }
        if action_export_json {
            self.export_to_json();
        }
        if action_export_shiki_json {
            self.export_to_shikimori_json();
        }
        if action_import_json {
            self.import_from_json(ctx);
        }
        if action_shiki_import {
            self.show_shiki_import_modal = true;
            self.shiki_import_notice = None;
        }

        egui::ScrollArea::vertical()
            .id_salt("home_unified_scroll")
            .auto_shrink([false, false])
            .show(ui, |ui| {
                self.render_home_scroll_body(
                    ctx,
                    ui,
                    all_count,
                    watching_count,
                    planned_count,
                    watched_count,
                    dropped_count,
                    active_groups,
                );
            });
    }

    #[allow(clippy::too_many_arguments)]
    fn render_home_scroll_body(
        &mut self,
        ctx: &egui::Context,
        ui: &mut egui::Ui,
        all_count: usize,
        watching_count: usize,
        planned_count: usize,
        watched_count: usize,
        dropped_count: usize,
        active_groups: Vec<storage::WatchedGroup>,
    ) {
        if let Some((msg, _)) = &self.toast {
            ui.add_space(6.0);
            ui.label(
                RichText::new(i18n::t(msg).into_owned())
                    .size(13.0)
                    .color(Color32::from_rgb(120, 225, 165)),
            );
        }

        // Compact "Continue Watching" card right under the header
        if let Some(cw_entry) = self.find_continue_watching_entry() {
            let mut open_cw = false;
            let cw_ep = cw_entry.current_episode.max(1);
            let cw_pos = cw_entry.effective_position_sec();
            let cw_dur = cw_entry.duration_sec;
            let cw_pos_str = format_timecode(cw_pos);
            let cw_total_ep = cw_entry.effective_total_episodes();
            let poster_url = cw_entry
                .thumb_url
                .clone()
                .or_else(|| cw_entry.poster_url.clone())
                .unwrap_or_default();
            let poster_tex_id = if !poster_url.is_empty() {
                match self.get_or_load_poster(
                    ctx,
                    &poster_url,
                    cw_entry.shikimori_id,
                    true,
                    Some(&cw_entry.title),
                    cw_entry.english_title.as_deref(),
                    cw_entry.year,
                    cw_entry.poster_url.as_deref(),
                ) {
                    ImageState::Loaded(tex) => Some(tex.id()),
                    _ => None,
                }
            } else {
                None
            };

            ui.add_space(8.0);
            let cw_hov_id = ui.id().with("continue_watching_card_hovered");
            let cw_hovered = ctx.data(|d| d.get_temp::<bool>(cw_hov_id)).unwrap_or(false);
            let cw_fill = if cw_hovered {
                Color32::from_rgb(24, 33, 56)
            } else {
                Color32::from_rgb(18, 24, 41)
            };
            let cw_stroke = if cw_hovered {
                Stroke::new(1.2, Color32::from_rgb(0, 229, 255))
            } else {
                Stroke::new(1.0, Color32::from_rgb(0, 195, 225))
            };
            let mut cw_btn_clicked = false;
            let mut cw_btn_hovered = false;
            let cw_card_resp = egui::Frame::none()
                .fill(cw_fill)
                .stroke(cw_stroke)
                .rounding(Rounding::same(10.0))
                .inner_margin(egui::Margin::symmetric(12.0, 8.0))
                .show(ui, |ui| {
                    ui.set_min_width(ui.available_width().max(0.0));
                    ui.horizontal(|ui| {
                        ui.spacing_mut().item_spacing.x = 12.0;
                        if let Some(tex_id) = poster_tex_id {
                            ui.add(
                                egui::Image::new((tex_id, Vec2::new(40.0, 56.0)))
                                    .rounding(Rounding::same(6.0)),
                            );
                        } else {
                            let (rect, _) = ui.allocate_exact_size(
                                Vec2::new(40.0, 56.0),
                                egui::Sense::hover(),
                            );
                            ui.painter().rect_filled(
                                rect,
                                Rounding::same(6.0),
                                Color32::from_rgb(28, 36, 58),
                            );
                            ui.painter().text(
                                rect.center(),
                                egui::Align2::CENTER_CENTER,
                                "▶",
                                egui::FontId::proportional(16.0),
                                Color32::from_rgb(0, 229, 255),
                            );
                        }

                        let btn_text = if i18n::is_en() {
                            format!("Continue ep {} ({})", cw_ep, cw_pos_str)
                        } else {
                            format!("Продолжить с {} серии ({})", cw_ep, cw_pos_str)
                        };
                        let btn_text_w = ui
                            .painter()
                            .layout_no_wrap(
                                btn_text.clone(),
                                egui::FontId::proportional(12.5),
                                Color32::WHITE,
                            )
                            .size()
                            .x;
                        let reserved_right_w = btn_text_w + 32.0 + 16.0;
                        let text_col_w = (ui.available_width() - reserved_right_w).max(90.0);

                        ui.vertical(|ui| {
                            ui.set_width(text_col_w);
                            ui.set_max_width(text_col_w);
                            ui.spacing_mut().item_spacing.y = 3.0;
                            ui.horizontal(|ui| {
                                ui.label(
                                    RichText::new(i18n::tr("▶ Продолжить просмотр", "▶ Continue watching"))
                                        .size(11.0)
                                        .strong()
                                        .color(Color32::from_rgb(0, 229, 255)),
                                );
                                if cw_total_ep > 0 {
                                    let ep_lbl = if i18n::is_en() {
                                        format!("• Ep {} / {}", cw_ep, cw_total_ep)
                                    } else {
                                        format!("• Серия {} / {}", cw_ep, cw_total_ep)
                                    };
                                    ui.label(
                                        RichText::new(ep_lbl)
                                            .size(11.0)
                                            .color(Color32::from_rgb(148, 163, 184)),
                                    );
                                } else {
                                    let ep_lbl = if i18n::is_en() {
                                        format!("• Ep {}", cw_ep)
                                    } else {
                                        format!("• Серия {}", cw_ep)
                                    };
                                    ui.label(
                                        RichText::new(ep_lbl)
                                            .size(11.0)
                                            .color(Color32::from_rgb(148, 163, 184)),
                                    );
                                }
                                if cw_dur > 0 {
                                    let cw_dur_str = format_timecode(cw_dur);
                                    ui.label(
                                        RichText::new(format!(
                                            "({} / {})",
                                            cw_pos_str, cw_dur_str
                                        ))
                                        .size(11.0)
                                        .color(Color32::from_rgb(165, 180, 205)),
                                    );
                                }
                            });

                            ui.add(
                                egui::Label::new(
                                    RichText::new(cw_entry.localized_title())
                                        .size(14.5)
                                        .strong()
                                        .color(Color32::from_rgb(240, 246, 255)),
                                )
                                .truncate(),
                            );

                            let frac = if cw_dur > 0 {
                                (cw_pos as f32 / cw_dur as f32).clamp(0.0, 1.0)
                            } else if cw_total_ep > 0 {
                                (cw_ep as f32 / cw_total_ep as f32).clamp(0.0, 1.0)
                            } else {
                                0.0
                            };
                            let bar_w = text_col_w.clamp(80.0, 320.0);
                            let (bar_rect, _) = ui.allocate_exact_size(
                                Vec2::new(bar_w, 5.0),
                                egui::Sense::hover(),
                            );
                            ui.painter().rect_filled(
                                bar_rect,
                                Rounding::same(2.5),
                                Color32::from_rgb(30, 41, 59),
                            );
                            if frac > 0.0 {
                                let fill_rect = egui::Rect::from_min_size(
                                    bar_rect.min,
                                    Vec2::new(bar_rect.width() * frac, bar_rect.height()),
                                );
                                ui.painter().rect_filled(
                                    fill_rect,
                                    Rounding::same(2.5),
                                    Color32::from_rgb(0, 229, 255),
                                );
                            }
                        });

                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            let btn_resp = ui
                                .add(
                                    egui::Button::new(
                                        RichText::new(btn_text)
                                            .size(12.5)
                                            .strong()
                                            .color(Color32::from_rgb(11, 15, 25)),
                                    )
                                    .fill(Color32::from_rgb(0, 229, 255))
                                    .rounding(Rounding::same(8.0))
                                    .min_size(Vec2::new(0.0, 32.0)),
                                )
                                .on_hover_cursor(egui::CursorIcon::PointingHand);
                            if btn_resp.hovered() {
                                cw_btn_hovered = true;
                            }
                            if btn_resp.clicked() {
                                cw_btn_clicked = true;
                            }
                        });
                    });
                })
                .response
                .interact(egui::Sense::click())
                .on_hover_cursor(egui::CursorIcon::PointingHand);

            ctx.data_mut(|d| d.insert_temp(cw_hov_id, cw_card_resp.hovered() || cw_btn_hovered));
            if cw_btn_clicked {
                open_cw = true;
            } else if cw_card_resp.clicked() {
                open_cw = true;
            }

            if open_cw {
                self.open_detail(ctx, AnimeRelease::from(&cw_entry));
                return;
            }
        }

        ui.add_space(10.0);

        // Search input bar: fixed ID, TextEdit rendered FIRST so dynamic buttons never shift its ID or steal focus
        let search_id = egui::Id::new("global_search_input");
        let mut search_changed = false;
        let mut enter_pressed = false;
        egui::Frame::none()
            .fill(Color32::from_rgb(16, 19, 30))
            .stroke(Stroke::new(1.0_f32, Color32::from_rgb(45, 58, 92)))
            .rounding(Rounding::same(9.0))
            .inner_margin(egui::Margin::symmetric(12.0, 8.0))
            .show(ui, |ui| {
                let total_w = ui.available_width().max(120.0);
                let clear_slot_w = 24.0_f32;
                let input_w = (total_w - clear_slot_w - 6.0).max(80.0);
                ui.allocate_ui_with_layout(
                    Vec2::new(total_w, 24.0),
                    egui::Layout::left_to_right(egui::Align::Center),
                    |ui| {
                        let text_edit = egui::TextEdit::singleline(&mut self.search_query)
                            .id(search_id)
                            .hint_text(i18n::tr("Поиск аниме, ссылка Shikimori/AniLiberty или ID...", "Search anime, Shikimori/AniLiberty URL or ID..."))
                            .font(egui::FontId::proportional(15.5))
                            .frame(false)
                            .desired_width(input_w);

                        let response = ui.add(text_edit);
                        if response.clicked() || response.gained_focus() {
                            self.request_host_focus = true;
                        }
                        if response.changed() {
                            search_changed = true;
                        }
                        if response.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter)) {
                            enter_pressed = true;
                        }
                        if self.refocus_search {
                            self.refocus_search = false;
                            if !response.has_focus() {
                                response.request_focus();
                                if let Some(mut state) = egui::TextEdit::load_state(ctx, search_id) {
                                    let c = egui::text::CCursor::new(
                                        self.search_query.chars().count(),
                                    );
                                    state
                                        .cursor
                                        .set_char_range(Some(egui::text::CCursorRange::one(c)));
                                    state.store(ctx, search_id);
                                }
                            }
                        }

                        ui.add_sized(
                            Vec2::new(clear_slot_w, 24.0),
                            |ui: &mut egui::Ui| {
                                if !self.search_query.is_empty() {
                                    let btn = ui
                                        .add(
                                            egui::Button::new(
                                                RichText::new("✕")
                                                    .size(14.0)
                                                    .color(Color32::GRAY),
                                            )
                                            .frame(false),
                                        )
                                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                                        .on_hover_text(i18n::tr("Очистить поиск", "Clear search"));
                                    if btn.clicked() {
                                        self.search_query.clear();
                                        self.refocus_search = true;
                                        search_changed = true;
                                    }
                                    btn
                                } else {
                                    ui.allocate_response(Vec2::new(clear_slot_w, 24.0), egui::Sense::hover())
                                }
                            },
                        );
                    },
                );
            });

        if search_changed || enter_pressed {
            let trimmed = self.search_query.trim();
            let has_direct = api::parse_direct_lookup(trimmed).is_some();
            if enter_pressed && (has_direct || trimmed.chars().count() >= 3) {
                self.debounce_deadline = None;
                self.trigger_search(ctx);
            } else if has_direct || trimmed.chars().count() >= 3 {
                self.debounce_deadline = Some(Instant::now() + Duration::from_millis(450));
                ctx.request_repaint_after(Duration::from_millis(460));
            } else {
                self.debounce_deadline = None;
                self.latest_search_id += 1;
                self.is_searching = false;
                self.search_results.clear();
                self.search_error = None;
            }
        }

        if let Some(err) = &self.status_error {
            ui.add_space(6.0);
            ui.label(RichText::new(i18n::t(err).into_owned()).color(Color32::from_rgb(240, 100, 100)).size(13.0));
        }

        ui.add_space(8.0);

        // Live search results (when >= 3 chars or direct URL/ID)
        let trimmed_q = self.search_query.trim();
        let show_search_panel =
            trimmed_q.chars().count() >= 3 || api::parse_direct_lookup(trimmed_q).is_some();
        if show_search_panel {
            ui.push_id("search_results_panel", |ui| {
                self.render_search_results(ctx, ui);
            });
            ui.add_space(8.0);
        }

        // Status Tabs + Stats + Calendar buttons
        ui.horizontal_wrapped(|ui| {
            let tabs = [
                (HomeTab::All, format!("{} ({all_count})", i18n::tr("Все", "All"))),
                (HomeTab::Watching, format!("{} ({watching_count})", i18n::tr("Смотрю", "Watching"))),
                (HomeTab::Planned, format!("{} ({planned_count})", i18n::tr("В планах", "Planned"))),
                (HomeTab::Watched, format!("{} ({watched_count})", i18n::tr("Просмотрено", "Completed"))),
                (HomeTab::Dropped, format!("{} ({dropped_count})", i18n::tr("Брошено", "Dropped"))),
                (HomeTab::Stats, i18n::tr("📊 Статистика", "📊 Statistics").to_string()),
                (HomeTab::Calendar, i18n::tr("📅 Календарь", "📅 Calendar").to_string()),
            ];
            for (tab, label) in tabs {
                let active = self.home_tab == tab;
                let (fill, stroke_c, fg) = if active {
                    if matches!(tab, HomeTab::Stats | HomeTab::Calendar) {
                        (
                            Color32::from_rgb(42, 22, 62),
                            Color32::from_rgb(213, 0, 249),
                            Color32::from_rgb(245, 205, 255),
                        )
                    } else {
                        (
                            Color32::from_rgb(20, 44, 58),
                            Color32::from_rgb(0, 229, 255),
                            Color32::from_rgb(160, 248, 255),
                        )
                    }
                } else {
                    (
                        Color32::from_rgb(22, 27, 42),
                        Color32::from_rgb(48, 58, 84),
                        Color32::from_rgb(175, 188, 212),
                    )
                };
                if ui
                    .add(
                        egui::Button::new(RichText::new(label).size(12.5).color(fg))
                            .fill(fill)
                            .stroke(Stroke::new(1.0, stroke_c))
                            .rounding(Rounding::same(7.0)),
                    )
                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                    .clicked()
                {
                    if self.home_tab != tab {
                        self.tab_anim_at = Instant::now();
                    }
                    self.home_tab = tab;
                    if tab == HomeTab::Calendar {
                        self.ensure_calendar(ctx, false);
                    }
                }
            }
        });

        ui.add_space(6.0);
        ui.separator();
        ui.add_space(6.0);

        let tab_t = anim_progress(ctx, self.tab_anim_at, 0.20);
        if tab_t < 1.0 {
            ui.add_space((1.0 - tab_t) * 10.0);
            ui.set_opacity(tab_t);
        }

        if self.home_tab == HomeTab::Stats {
            self.render_stats(ui);
            return;
        }

        if self.home_tab == HomeTab::Calendar {
            self.render_calendar(ctx, ui);
            return;
        }

        // Compact Sort + Genre filter + Random Planned button bar
        let genres = self.all_library_genres();
        if let Some(ref sel_g) = self.selected_genre {
            if !genres.iter().any(|g| g.eq_ignore_ascii_case(sel_g)) {
                self.selected_genre = None;
            }
        }
        let planned_raw_count = self
            .watched
            .iter()
            .filter(|w| normalize_status(&w.status) == STATUS_PLANNED)
            .count();
        let mut pick_random_clicked = false;
        ui.horizontal_wrapped(|ui| {
            ui.label(
                RichText::new(i18n::tr("Сортировка:", "Sort:"))
                    .size(12.0)
                    .color(Color32::from_rgb(150, 164, 190)),
            );
            egui::ComboBox::from_id_salt("library_sort_combo")
                .selected_text(self.sort_order.label())
                .show_ui(ui, |ui| {
                    for order in [
                        SortOrder::DateAddedDesc,
                        SortOrder::RatingDesc,
                        SortOrder::TitleAsc,
                        SortOrder::YearDesc,
                    ] {
                        ui.selectable_value(&mut self.sort_order, order, order.label());
                    }
                });

            ui.add_space(8.0);
            ui.label(
                RichText::new(i18n::tr("Жанр:", "Genre:"))
                    .size(12.0)
                    .color(Color32::from_rgb(150, 164, 190)),
            );
            let all_genres_lbl = i18n::tr("Все жанры", "All genres");
            let genre_label = self
                .selected_genre
                .as_deref()
                .map(|g| i18n::translate_genre(g).into_owned())
                .unwrap_or_else(|| all_genres_lbl.to_string());
            egui::ComboBox::from_id_salt("library_genre_combo")
                .selected_text(genre_label)
                .show_ui(ui, |ui| {
                    if ui
                        .selectable_label(self.selected_genre.is_none(), all_genres_lbl)
                        .clicked()
                    {
                        self.selected_genre = None;
                    }
                    for g in &genres {
                        let is_sel = self
                            .selected_genre
                            .as_deref()
                            .is_some_and(|s| s.eq_ignore_ascii_case(g));
                        if ui
                            .selectable_label(is_sel, i18n::translate_genre(g).as_ref())
                            .clicked()
                        {
                            self.selected_genre = Some(g.clone());
                        }
                    }
                });

            if self.home_tab == HomeTab::Planned && planned_raw_count >= 1 {
                ui.add_space(8.0);
                let filter_lbl = if self.roulette_short_only {
                    i18n::tr("Фильтр: ≤13 серий", "Filter: ≤13 eps")
                } else {
                    i18n::tr("Фильтр: Все", "Filter: All")
                };
                if ui
                    .add(
                        egui::Button::new(
                            RichText::new(filter_lbl)
                                .size(11.5)
                                .color(if self.roulette_short_only {
                                    Color32::from_rgb(165, 243, 252)
                                } else {
                                    Color32::from_rgb(190, 205, 230)
                                }),
                        )
                        .fill(Color32::from_rgb(20, 28, 48))
                        .stroke(Stroke::new(
                            1.0,
                            if self.roulette_short_only {
                                self.accent_primary()
                            } else {
                                Color32::from_rgb(45, 58, 92)
                            },
                        ))
                        .rounding(Rounding::same(7.0)),
                    )
                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                    .on_hover_text(i18n::tr(
                        "Переключить фильтр рулетки: Все / Короткие до 13 серий",
                        "Toggle roulette filter: All / Short up to 13 eps",
                    ))
                    .clicked()
                {
                    self.roulette_short_only = !self.roulette_short_only;
                }
                ui.add_space(4.0);
                if ui
                    .add(
                        egui::Button::new(
                            RichText::new(i18n::tr("🎲 Случайный тайтл", "🎲 Random title"))
                                .size(12.0)
                                .strong()
                                .color(Color32::from_rgb(245, 205, 255)),
                        )
                        .fill(Color32::from_rgb(44, 22, 66))
                        .stroke(Stroke::new(1.0, self.accent_secondary()))
                        .rounding(Rounding::same(7.0)),
                    )
                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                    .clicked()
                {
                    pick_random_clicked = true;
                }
            }
        });
        if pick_random_clicked {
            self.start_planned_roulette(ctx);
            return;
        }
        ui.add_space(6.0);

        if active_groups.is_empty() {
            ui.vertical_centered(|ui| {
                ui.add_space(ui.available_height() * 0.28);
                let empty_msg = if self.watched.is_empty() {
                    i18n::tr("Список пока пуст", "Your list is empty")
                } else {
                    i18n::tr("В этой категории пока нет тайтлов", "No titles in this category yet")
                };
                ui.label(
                    RichText::new(empty_msg)
                        .size(17.0)
                        .color(Color32::from_rgb(175, 182, 196)),
                );
                ui.add_space(6.0);
                ui.label(
                    RichText::new(i18n::tr(
                        "Введите от 3 символов (или ссылку Shikimori / AniLiberty) в строку поиска сверху.",
                        "Enter at least 3 characters (or a Shikimori / AniLiberty URL) in the search bar above.",
                    ))
                    .size(13.5)
                    .color(Color32::from_rgb(120, 128, 142)),
                );
            });
            return;
        }

        let groups = active_groups;
        let show_status_pill = self.home_tab == HomeTab::All;
        let mut open_release: Option<AnimeRelease> = None;
        let mut remove_indices: Vec<usize> = Vec::new();
        let mut plus_one_idx: Option<usize> = None;
        let mut toggle_folder: Option<String> = None;

        let avail_w = ui.available_width();
        let show_grid = avail_w >= 600.0 && self.use_grid_layout;

        if avail_w >= 600.0 {
            ui.horizontal(|ui| {
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    let lbl = if self.use_grid_layout {
                        i18n::tr("▦ Сетка", "▦ Grid")
                    } else {
                        i18n::tr("☰ Список", "☰ List")
                    };
                    if ui
                        .add(
                            egui::Button::new(RichText::new(lbl).size(11.5).color(Color32::from_rgb(34, 211, 238)))
                                .fill(Color32::from_rgb(20, 28, 48))
                                .stroke(Stroke::new(1.0, Color32::from_rgb(34, 211, 238)))
                                .rounding(Rounding::same(6.0)),
                        )
                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                        .clicked()
                    {
                        self.use_grid_layout = !self.use_grid_layout;
                    }
                });
            });
            ui.add_space(4.0);
        }

        {
            if show_grid {
                    let scrollbar_reserve = 16.0_f32;
                    let gap = 10.0_f32;
                    let usable_w = (ui.available_width() - scrollbar_reserve).max(200.0);
                    let cols = ((usable_w / 190.0).floor() as usize).clamp(3, 5);
                    let card_outer_w = ((usable_w - gap * (cols as f32 - 1.0)) / cols as f32)
                        .floor()
                        .max(120.0);
                    let card_inner_w = (card_outer_w - 14.0).max(100.0);
                    let poster_h = (card_inner_w * 1.5).floor();
                    let ep_prefix = i18n::tr("Сер.", "Ep");

                    for chunk in groups.chunks(cols) {
                        ui.horizontal(|ui| {
                            ui.spacing_mut().item_spacing.x = gap;
                            for group in chunk {
                                let (orig_idx, entry) = &group.items[0];
                                let is_folder = group.items.len() > 1;
                                egui::Frame::none()
                                    .fill(Color32::from_rgb(20, 26, 43))
                                    .stroke(Stroke::new(
                                        1.0_f32,
                                        if entry.has_new_episode {
                                            Color32::from_rgb(34, 211, 238)
                                        } else {
                                            Color32::from_rgb(38, 50, 82)
                                        },
                                    ))
                                    .rounding(Rounding::same(10.0))
                                    .inner_margin(egui::Margin::same(6.0))
                                    .show(ui, |ui| {
                                        ui.vertical(|ui| {
                                            ui.set_width(card_inner_w);
                                            ui.set_max_width(card_inner_w);
                                            ui.spacing_mut().item_spacing.y = 0.0;

                                            let p_sz = Vec2::new(card_inner_w, poster_h);
                                            let p_url = entry
                                                .poster_url
                                                .as_deref()
                                                .or(entry.thumb_url.as_deref())
                                                .map(str::to_string)
                                                .unwrap_or_else(|| format!("fallback:{}", entry.title));
                                            let (rect, img_resp) = ui.allocate_exact_size(p_sz, egui::Sense::click());
                                            match self.get_or_load_poster(
                                                ctx,
                                                &p_url,
                                                entry.shikimori_id,
                                                false,
                                                Some(&entry.title),
                                                entry.english_title.as_deref(),
                                                entry.year,
                                                entry.thumb_url.as_deref(),
                                            ) {
                                                ImageState::Loaded(tex) => {
                                                    ui.painter().image(
                                                        tex.id(),
                                                        rect,
                                                        egui::Rect::from_min_max(egui::pos2(0.0, 0.0), egui::pos2(1.0, 1.0)),
                                                        Color32::WHITE,
                                                    );
                                                }
                                                _ => {
                                                    ui.painter().rect_filled(rect, Rounding::same(6.0), Color32::from_rgb(14, 18, 30));
                                                }
                                            }
                                            let badge = if is_folder {
                                                format!("📚 ×{}", group.items.len())
                                            } else if let Some(r) = entry.rating.filter(|&v| v > 0) {
                                                format!("★ {r}")
                                            } else {
                                                match normalize_status(&entry.status).as_str() {
                                                    STATUS_WATCHING => i18n::tr("Смотрю", "Watching").to_string(),
                                                    STATUS_PLANNED => i18n::tr("Планы", "Planned").to_string(),
                                                    STATUS_DROPPED => i18n::tr("Брош.", "Drop").to_string(),
                                                    _ => "✓".to_string(),
                                                }
                                            };
                                            let badge_bg = if is_folder {
                                                Color32::from_rgba_unmultiplied(124, 58, 237, 230)
                                            } else if entry.rating.is_some_and(|v| v > 0) {
                                                Color32::from_rgba_unmultiplied(217, 119, 6, 225)
                                            } else {
                                                Color32::from_rgba_unmultiplied(14, 116, 144, 225)
                                            };
                                            let badge_w = if is_folder { 58.0 } else { 51.0 };
                                            let b_rect = egui::Rect::from_min_size(
                                                egui::pos2(rect.right() - (badge_w + 5.0), rect.top() + 5.0),
                                                Vec2::new(badge_w, 18.0),
                                            );
                                            ui.painter().rect_filled(b_rect, Rounding::same(4.0), badge_bg);
                                            ui.painter().text(
                                                b_rect.center(),
                                                egui::Align2::CENTER_CENTER,
                                                badge,
                                                egui::FontId::proportional(10.0),
                                                Color32::WHITE,
                                            );
                                            if img_resp.on_hover_cursor(egui::CursorIcon::PointingHand).clicked() {
                                                if is_folder {
                                                    self.open_collection_group = Some(group.clone());
                                                } else {
                                                    open_release = Some(AnimeRelease::from(entry));
                                                }
                                            }

                                            ui.add_space(6.0);
                                            let (title_rect, title_resp) = ui.allocate_exact_size(
                                                Vec2::new(card_inner_w, 34.0),
                                                egui::Sense::click(),
                                            );
                                            let display_card_title = if is_folder {
                                                if i18n::is_en() {
                                                    entry.english_title.as_deref().filter(|s| !s.trim().is_empty()).unwrap_or(&group.title).to_string()
                                                } else {
                                                    group.title.clone()
                                                }
                                            } else {
                                                entry.localized_title().to_string()
                                            };
                                            let mut job = egui::text::LayoutJob::simple(
                                                display_card_title,
                                                egui::FontId::proportional(12.0),
                                                Color32::from_rgb(240, 246, 255),
                                                card_inner_w,
                                            );
                                            job.wrap.max_rows = 2;
                                            job.wrap.break_anywhere = false;
                                            job.wrap.overflow_character = Some('…');
                                            let galley = ui.painter().layout_job(job);
                                            ui.painter().galley(
                                                title_rect.min,
                                                galley,
                                                Color32::from_rgb(240, 246, 255),
                                            );
                                            if title_resp.on_hover_cursor(egui::CursorIcon::PointingHand).clicked() {
                                                if is_folder {
                                                    self.open_collection_group = Some(group.clone());
                                                } else {
                                                    open_release = Some(AnimeRelease::from(entry));
                                                }
                                            }

                                            ui.add_space(4.0);
                                            ui.allocate_ui_with_layout(
                                                Vec2::new(card_inner_w, 24.0),
                                                egui::Layout::left_to_right(egui::Align::Center),
                                                |ui| {
                                                    if is_folder {
                                                        let parts_txt = if i18n::is_en() {
                                                            format!("{} parts", group.items.len())
                                                        } else {
                                                            format!("{} частей", group.items.len())
                                                        };
                                                        ui.label(
                                                            RichText::new(parts_txt)
                                                                .size(11.0)
                                                                .color(Color32::from_rgb(196, 181, 253)),
                                                        );
                                                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                                                            ui.label(
                                                                RichText::new("▸")
                                                                    .size(12.0)
                                                                    .strong()
                                                                    .color(Color32::from_rgb(196, 181, 253)),
                                                            );
                                                        });
                                                    } else {
                                                        let tot = entry.effective_total_episodes();
                                                        let ep_txt = if tot > 0 {
                                                            format!("{ep_prefix} {}/{}", entry.current_episode, tot)
                                                        } else {
                                                            format!("{ep_prefix} {}", entry.current_episode)
                                                        };
                                                        ui.label(
                                                            RichText::new(ep_txt)
                                                                .size(11.0)
                                                                .color(Color32::from_rgb(147, 163, 191)),
                                                        );
                                                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                                                            if ui
                                                                .add(
                                                                    egui::Button::new(
                                                                        RichText::new("+1").size(10.5).strong().color(Color32::WHITE),
                                                                    )
                                                                    .fill(Color32::from_rgb(14, 116, 144))
                                                                    .rounding(Rounding::same(4.0)),
                                                                )
                                                                .on_hover_cursor(egui::CursorIcon::PointingHand)
                                                                .clicked()
                                                            {
                                                                plus_one_idx = Some(*orig_idx);
                                                            }
                                                        });
                                                    }
                                                },
                                            );
                                        });
                                    });
                            }
                        });
                        ui.add_space(gap);
                    }
                    ui.add_space(44.0);
                    return;
                }

                for (group_idx, group) in groups.iter().enumerate() {
                    let row_bg = if group_idx % 2 == 0 {
                        Color32::from_rgb(22, 27, 42)
                    } else {
                        Color32::from_rgb(16, 19, 30)
                    };

                    if group.items.len() == 1 {
                        let (orig_idx, entry) = &group.items[0];
                        let label_text = format!("{}. {}", group_idx + 1, entry.localized_title());
                        let (clicked_title, clicked_del, clicked_plus) = render_watched_row(
                            ui,
                            row_bg,
                            None,
                            &label_text,
                            &entry.title,
                            false,
                            Some(entry),
                            show_status_pill,
                        );
                        if clicked_title {
                            open_release = Some(AnimeRelease::from(entry));
                        }
                        if clicked_del {
                            remove_indices.push(*orig_idx);
                        }
                        if clicked_plus {
                            plus_one_idx = Some(*orig_idx);
                        }
                    } else {
                        let is_open = self.open_folders.contains(&group.key);
                        let arrow = if is_open { "▼" } else { "▶" };
                        let folder_label = format!(
                            "{}. {} ✦ {} ({})",
                            group_idx + 1,
                            arrow,
                            group.title,
                            group.items.len()
                        );

                        let (clicked_folder, clicked_del, _) = render_watched_row(
                            ui,
                            row_bg,
                            None,
                            &folder_label,
                            &group.title,
                            true,
                            None,
                            false,
                        );
                        if clicked_folder {
                            toggle_folder = Some(group.key.clone());
                        }
                        if clicked_del {
                            for (orig_idx, _) in &group.items {
                                remove_indices.push(*orig_idx);
                            }
                        }

                        if is_open {
                            for (orig_idx, entry) in &group.items {
                                ui.add_space(3.0);
                                ui.horizontal(|ui| {
                                    ui.add_space(22.0);
                                    let (clicked_item, clicked_item_del, clicked_item_plus) =
                                        render_watched_row(
                                            ui,
                                            Color32::from_rgb(20, 24, 32),
                                            Some(Stroke::new(
                                                1.0_f32,
                                                Color32::from_rgb(38, 45, 58),
                                            )),
                                            &format!("• {}", entry.localized_title()),
                                            &entry.title,
                                            false,
                                            Some(entry),
                                            show_status_pill,
                                        );
                                    if clicked_item {
                                        open_release = Some(AnimeRelease::from(entry));
                                    }
                                    if clicked_item_del {
                                        remove_indices.push(*orig_idx);
                                    }
                                    if clicked_item_plus {
                                        plus_one_idx = Some(*orig_idx);
                                    }
                                });
                            }
                        }
                    }
                    ui.add_space(4.0);
                }
                ui.add_space(44.0);
        }

        if let Some(key) = toggle_folder {
            if !self.open_folders.remove(&key) {
                self.open_folders.insert(key);
            }
        }
        if let Some(idx) = plus_one_idx {
            self.increment_episode_at(ctx, idx);
        }
        if !remove_indices.is_empty() {
            if remove_indices.len() == 1 {
                self.remove_watched_at(ctx, remove_indices[0]);
            } else {
                self.remove_watched_indices(ctx, remove_indices);
            }
        }
        if let Some(release) = open_release {
            self.open_detail(ctx, release);
        }
    }

    fn render_calendar(&mut self, ctx: &egui::Context, ui: &mut egui::Ui) {
        let mut refresh_cal = false;
        ui.horizontal(|ui| {
            ui.label(
                RichText::new(i18n::tr("📅 Расписание выхода онгоингов", "📅 Ongoing Release Schedule"))
                    .size(16.0)
                    .strong()
                    .color(Color32::from_rgb(240, 246, 255)),
            );
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                if ui
                    .add_enabled(
                        !self.calendar_loading,
                        egui::Button::new(
                            RichText::new(if self.calendar_loading {
                                i18n::tr("↻ Загрузка...", "↻ Loading...")
                            } else {
                                i18n::tr("↻ Обновить", "↻ Refresh")
                            })
                            .size(12.0)
                            .color(Color32::from_rgb(0, 229, 255)),
                        )
                        .fill(Color32::from_rgb(20, 34, 48))
                        .stroke(Stroke::new(1.0, Color32::from_rgb(44, 86, 112)))
                        .rounding(Rounding::same(6.0)),
                    )
                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                    .clicked()
                {
                    refresh_cal = true;
                }
            });
        });
        if refresh_cal {
            self.ensure_calendar(ctx, true);
        }
        ui.add_space(8.0);

        if self.calendar_loading && self.calendar_items.is_empty() {
            ui.horizontal(|ui| {
                ui.spinner();
                ui.label(
                    RichText::new(i18n::tr("Загрузка расписания со Shikimori...", "Loading schedule from Shikimori..."))
                        .size(13.5)
                        .color(Color32::from_rgb(165, 180, 205)),
                );
            });
            return;
        }
        if let Some(err) = &self.calendar_error {
            if self.calendar_items.is_empty() {
                ui.label(
                    RichText::new(i18n::t(&format!("Не удалось загрузить календарь: {err}")).into_owned())
                        .size(13.5)
                        .color(Color32::from_rgb(240, 115, 115)),
                );
                return;
            }
        }
        if self.calendar_items.is_empty() {
            ui.label(
                RichText::new(i18n::tr("Нет данных о ближайших сериях.", "No upcoming episode data."))
                    .size(14.0)
                    .color(Color32::from_rgb(155, 165, 185)),
            );
            return;
        }

        let watching_sh_ids: HashSet<u64> = self
            .watched
            .iter()
            .filter(|w| normalize_status(&w.status) == STATUS_WATCHING)
            .filter_map(|w| w.shikimori_id.filter(|&id| id > 0))
            .collect();
        let watching_titles: HashSet<String> = self
            .watched
            .iter()
            .filter(|w| normalize_status(&w.status) == STATUS_WATCHING)
            .map(|w| storage::normalize_title_key(&w.title))
            .collect();

        let today_wd = api::local_today_weekday();
        let short_days = [
            i18n::tr("Пн", "Mon"),
            i18n::tr("Вт", "Tue"),
            i18n::tr("Ср", "Wed"),
            i18n::tr("Чт", "Thu"),
            i18n::tr("Пт", "Fri"),
            i18n::tr("Сб", "Sat"),
            i18n::tr("Вс", "Sun"),
        ];

        // Day-of-week tabs (clean labels without counts)
        ui.horizontal_wrapped(|ui| {
            for (wd_idx, sname) in short_days.iter().enumerate() {
                let active = self.selected_calendar_day == wd_idx;
                let is_today = wd_idx == today_wd;
                let fill = if active {
                    Color32::from_rgb(14, 116, 144)
                } else if is_today {
                    Color32::from_rgb(19, 38, 56)
                } else {
                    Color32::from_rgb(20, 26, 43)
                };
                let stroke = if active || is_today {
                    Stroke::new(1.0_f32, Color32::from_rgb(34, 211, 238))
                } else {
                    Stroke::new(1.0_f32, Color32::from_rgb(38, 50, 82))
                };
                let fg = if active {
                    Color32::WHITE
                } else if is_today {
                    Color32::from_rgb(125, 211, 252)
                } else {
                    Color32::from_rgb(184, 199, 224)
                };
                if ui
                    .add(
                        egui::Button::new(RichText::new(*sname).size(12.5).strong().color(fg))
                            .fill(fill)
                            .stroke(stroke)
                            .rounding(Rounding::same(14.0)),
                    )
                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                    .clicked()
                {
                    self.selected_calendar_day = wd_idx;
                }
            }
        });
        ui.add_space(10.0);

        let items_snapshot: Vec<CalendarAnimeItem> = self
            .calendar_items
            .iter()
            .filter(|it| it.weekday == self.selected_calendar_day)
            .cloned()
            .collect();
        let mut open_release: Option<AnimeRelease> = None;

        if items_snapshot.is_empty() {
            ui.label(
                RichText::new(i18n::tr("На этот день релизов не найдено.", "No releases scheduled for this day."))
                    .size(13.5)
                    .color(Color32::from_rgb(155, 165, 185)),
            );
            return;
        }

        let mut ordered: Vec<(bool, CalendarAnimeItem)> = items_snapshot
            .into_iter()
            .map(|item| {
                let is_watching = item
                    .release
                    .effective_shikimori_id()
                    .is_some_and(|id| watching_sh_ids.contains(&id))
                    || watching_titles.contains(&storage::normalize_title_key(&item.release.name.main));
                (is_watching, item)
            })
            .collect();
        ordered.sort_by_key(|(w, _)| !*w);

        {
            let scrollbar_reserve = 16.0_f32;
            let gap = 10.0_f32;
            let usable_w = (ui.available_width() - scrollbar_reserve).max(200.0);
            let cols = ((usable_w / 190.0).floor() as usize).clamp(3, 5);
            let card_outer_w = ((usable_w - gap * (cols as f32 - 1.0)) / cols as f32)
                .floor()
                .max(120.0);
            let card_inner_w = (card_outer_w - 14.0).max(100.0);
            let poster_h = (card_inner_w * 1.5).floor();

            for chunk in ordered.chunks(cols) {
                    ui.horizontal(|ui| {
                        ui.spacing_mut().item_spacing.x = gap;
                        for (is_watching, item) in chunk {
                            let fill = if *is_watching {
                                Color32::from_rgb(22, 30, 51)
                            } else {
                                Color32::from_rgb(18, 24, 41)
                            };
                            let stroke = if *is_watching {
                                Stroke::new(1.5_f32, Color32::from_rgb(34, 211, 238))
                            } else {
                                Stroke::new(1.0_f32, Color32::from_rgb(35, 46, 74))
                            };
                            let resp = egui::Frame::none()
                                .fill(fill)
                                .stroke(stroke)
                                .rounding(Rounding::same(10.0))
                                .inner_margin(egui::Margin::same(6.0))
                                .show(ui, |ui| {
                                    ui.vertical(|ui| {
                                        ui.set_width(card_inner_w);
                                        ui.set_max_width(card_inner_w);
                                        ui.spacing_mut().item_spacing.y = 0.0;

                                        let p_sz = Vec2::new(card_inner_w, poster_h);
                                        let p_key = item
                                            .release
                                            .poster_full_url()
                                            .or_else(|| item.release.poster_thumb_url())
                                            .unwrap_or_else(|| format!("fallback:{}", item.release.display_title()));
                                        let (rect, _) = ui.allocate_exact_size(p_sz, egui::Sense::hover());
                                        match self.get_or_load_poster(
                                            ctx,
                                            &p_key,
                                            item.release.effective_shikimori_id(),
                                            false,
                                            Some(item.release.display_title()),
                                            item.release.name.english.as_deref(),
                                            item.release.year,
                                            item.release.poster_fallback_url().as_deref(),
                                        ) {
                                            ImageState::Loaded(tex) => {
                                                ui.painter().image(
                                                    tex.id(),
                                                    rect,
                                                    egui::Rect::from_min_max(egui::pos2(0.0, 0.0), egui::pos2(1.0, 1.0)),
                                                    Color32::WHITE,
                                                );
                                            }
                                            _ => {
                                                ui.painter().rect_filled(rect, Rounding::same(6.0), Color32::from_rgb(14, 18, 30));
                                            }
                                        }
                                        if *is_watching {
                                            let b_rect = egui::Rect::from_min_size(
                                                egui::pos2(rect.right() - 71.0, rect.top() + 5.0),
                                                Vec2::new(66.0, 18.0),
                                            );
                                            ui.painter().rect_filled(
                                                b_rect,
                                                Rounding::same(4.0),
                                                Color32::from_rgba_unmultiplied(14, 116, 144, 225),
                                            );
                                            ui.painter().text(
                                                b_rect.center(),
                                                egui::Align2::CENTER_CENTER,
                                                i18n::tr("★ Смотрю", "★ Watching"),
                                                egui::FontId::proportional(10.0),
                                                Color32::WHITE,
                                            );
                                        }

                                        ui.add_space(6.0);
                                        let (title_rect, _) = ui.allocate_exact_size(
                                            Vec2::new(card_inner_w, 34.0),
                                            egui::Sense::hover(),
                                        );
                                        let mut job = egui::text::LayoutJob::simple(
                                            item.release.display_title().to_string(),
                                            egui::FontId::proportional(12.0),
                                            Color32::from_rgb(236, 242, 252),
                                            card_inner_w,
                                        );
                                        job.wrap.max_rows = 2;
                                        job.wrap.break_anywhere = false;
                                        job.wrap.overflow_character = Some('…');
                                        let galley = ui.painter().layout_job(job);
                                        ui.painter().galley(
                                            title_rect.min,
                                            galley,
                                            Color32::from_rgb(236, 242, 252),
                                        );

                                        ui.add_space(4.0);
                                        let ep_status = if let Some(tot) = item.release.episodes_total.filter(|&t| t > 0) {
                                            if i18n::is_en() {
                                                format!("Waiting ep {} of {tot}", item.next_episode)
                                            } else {
                                                format!("Ждём {}-й из {tot}", item.next_episode)
                                            }
                                        } else if i18n::is_en() {
                                            format!("Ep {} • {}", item.next_episode, item.time_hhmm)
                                        } else {
                                            format!("{} эпизод • {}", item.next_episode, item.time_hhmm)
                                        };
                                        let (status_rect, _) = ui.allocate_exact_size(
                                            Vec2::new(card_inner_w, 18.0),
                                            egui::Sense::hover(),
                                        );
                                        let s_color = if *is_watching {
                                            Color32::from_rgb(125, 211, 252)
                                        } else {
                                            Color32::from_rgb(147, 163, 191)
                                        };
                                        let mut s_job = egui::text::LayoutJob::simple(
                                            ep_status,
                                            egui::FontId::proportional(11.0),
                                            s_color,
                                            card_inner_w,
                                        );
                                        s_job.wrap.max_rows = 1;
                                        s_job.wrap.overflow_character = Some('…');
                                        let s_galley = ui.painter().layout_job(s_job);
                                        ui.painter().galley(status_rect.min, s_galley, s_color);
                                    });
                                })
                                .response
                                .interact(egui::Sense::click())
                                .on_hover_cursor(egui::CursorIcon::PointingHand);
                            if resp.clicked() {
                                open_release = Some(item.release.clone());
                            }
                        }
                    });
                ui.add_space(gap);
            }
            ui.add_space(44.0);
        }

        if let Some(r) = open_release {
            self.open_detail(ctx, r);
        }
    }

    fn render_stats(&self, ui: &mut egui::Ui) {
        let total_titles = self.grouped_entries_for_tab(HomeTab::All).len();
        let watching = self.grouped_entries_for_tab(HomeTab::Watching).len();
        let planned = self.grouped_entries_for_tab(HomeTab::Planned).len();
        let watched = self.grouped_entries_for_tab(HomeTab::Watched).len();
        let dropped = self.grouped_entries_for_tab(HomeTab::Dropped).len();
        let mut total_episodes = 0u64;
        let mut genre_counts: HashMap<String, usize> = HashMap::new();

        for entry in &self.watched {
            let st = normalize_status(&entry.status);
            match st.as_str() {
                STATUS_WATCHING => {
                    total_episodes += entry.current_episode as u64;
                    for g in &entry.genres {
                        let trimmed = g.trim();
                        if !trimmed.is_empty() {
                            *genre_counts.entry(trimmed.to_string()).or_insert(0) += 1;
                        }
                    }
                }
                STATUS_PLANNED | STATUS_DROPPED => {}
                _ => {
                    let ep = entry.effective_total_episodes();
                    let counted = if ep > 0 { ep } else { entry.current_episode };
                    total_episodes += counted as u64;
                    for g in &entry.genres {
                        let trimmed = g.trim();
                        if !trimmed.is_empty() {
                            *genre_counts.entry(trimmed.to_string()).or_insert(0) += 1;
                        }
                    }
                }
            }
        }
        let total_minutes = total_episodes * 24;
        let total_hours = total_minutes as f64 / 60.0;
        let total_days = total_hours / 24.0;

        let mut top_genres: Vec<(String, usize)> = genre_counts.into_iter().collect();
        top_genres.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
        top_genres.truncate(3);

        {
            ui.columns(2, |cols| {
                    // Card 1: Total titles
                    egui::Frame::none()
                        .fill(Color32::from_rgb(22, 27, 42))
                        .stroke(Stroke::new(1.0, Color32::from_rgb(0, 229, 255)))
                        .rounding(Rounding::same(12.0))
                        .inner_margin(egui::Margin::same(16.0))
                        .show(&mut cols[0], |ui| {
                            ui.set_min_height(130.0);
                            ui.label(
                                RichText::new(i18n::tr("✦ Всего тайтлов", "✦ Total titles"))
                                    .size(14.0)
                                    .color(Color32::from_rgb(160, 178, 208)),
                            );
                            ui.add_space(6.0);
                            ui.label(
                                RichText::new(total_titles.to_string())
                                    .size(34.0)
                                    .strong()
                                    .color(Color32::from_rgb(0, 229, 255)),
                            );
                            ui.add_space(8.0);
                            ui.label(
                                RichText::new(if i18n::is_en() {
                                    format!("Completed: {watched}  •  Watching: {watching}\nPlanned: {planned}  •  Dropped: {dropped}")
                                } else {
                                    format!("Просмотрено: {watched}  •  Смотрю: {watching}\nВ планах: {planned}  •  Брошено: {dropped}")
                                })
                                .size(12.5)
                                .color(Color32::from_rgb(185, 198, 222)),
                            );
                        });

                    // Card 2: Episodes & Time
                    egui::Frame::none()
                        .fill(Color32::from_rgb(22, 27, 42))
                        .stroke(Stroke::new(1.0, Color32::from_rgb(213, 0, 249)))
                        .rounding(Rounding::same(12.0))
                        .inner_margin(egui::Margin::same(16.0))
                        .show(&mut cols[1], |ui| {
                            ui.set_min_height(130.0);
                            ui.label(
                                RichText::new(i18n::tr("▶ Просмотрено серий и время", "▶ Episodes watched & time"))
                                    .size(14.0)
                                    .color(Color32::from_rgb(160, 178, 208)),
                            );
                            ui.add_space(6.0);
                            ui.label(
                                RichText::new(if i18n::is_en() { format!("{total_episodes} eps") } else { format!("{total_episodes} сер.") })
                                    .size(34.0)
                                    .strong()
                                    .color(Color32::from_rgb(234, 128, 252)),
                            );
                            ui.add_space(8.0);
                            ui.label(
                                RichText::new(if i18n::is_en() {
                                    format!("Time spent (~24 min/ep):\n{total_hours:.1} h ({total_days:.1} d)")
                                } else {
                                    format!("Затрачено времени (~24 мин/серия):\n{total_hours:.1} ч. ({total_days:.1} дн.)")
                                })
                                .size(12.5)
                                .color(Color32::from_rgb(185, 198, 222)),
                            );
                        });
                });

                ui.add_space(14.0);

                // Card 3: Top-3 Genres
                egui::Frame::none()
                    .fill(Color32::from_rgb(22, 27, 42))
                    .stroke(Stroke::new(1.0, Color32::from_rgb(255, 0, 127)))
                    .rounding(Rounding::same(12.0))
                    .inner_margin(egui::Margin::same(16.0))
                    .show(ui, |ui| {
                        ui.label(
                            RichText::new(i18n::tr("★ Топ-3 любимых жанра (Смотрю и Просмотрено)", "★ Top 3 favorite genres (Watching & Completed)"))
                                .size(15.0)
                                .strong()
                                .color(Color32::from_rgb(240, 246, 255)),
                        );
                        ui.add_space(10.0);
                        if top_genres.is_empty() {
                            ui.label(
                                RichText::new(
                                    i18n::tr("Недостаточно данных о жанрах. Откройте карточки тайтлов или нажмите «↻ Обновить данные».", "Not enough genre data. Open anime cards or click \"↻ Refresh data\"."),
                                )
                                .size(13.0)
                                .color(Color32::from_rgb(150, 162, 184)),
                            );
                        } else {
                            let max_cnt = top_genres[0].1.max(1) as f32;
                            let bar_colors = [
                                Color32::from_rgb(0, 229, 255),
                                Color32::from_rgb(213, 0, 249),
                                Color32::from_rgb(255, 0, 127),
                            ];
                            for (i, (genre, cnt)) in top_genres.iter().enumerate() {
                                let ratio = (*cnt as f32 / max_cnt).clamp(0.08, 1.0);
                                let color = bar_colors[i % bar_colors.len()];
                                ui.horizontal(|ui| {
                                    ui.label(
                                        RichText::new(format!("{}. {}", i + 1, i18n::translate_genre(genre)))
                                            .size(13.5)
                                            .strong()
                                            .color(Color32::from_rgb(230, 238, 250)),
                                    );
                                    ui.with_layout(
                                        egui::Layout::right_to_left(egui::Align::Center),
                                        |ui| {
                                            ui.label(
                                                RichText::new(if i18n::is_en() { format!("{cnt} titles") } else { format!("{cnt} тайтл.") })
                                                    .size(12.5)
                                                    .color(color),
                                            );
                                        },
                                    );
                                });
                                ui.add_space(4.0);
                                let bar_w = ui.available_width().max(100.0);
                                let (rect, _) = ui.allocate_exact_size(
                                    Vec2::new(bar_w, 8.0),
                                    egui::Sense::hover(),
                                );
                                ui.painter().rect_filled(
                                    rect,
                                    Rounding::same(4.0),
                                    Color32::from_rgb(14, 18, 28),
                                );
                                let fill_rect = egui::Rect::from_min_size(
                                    rect.min,
                                    Vec2::new(rect.width() * ratio, rect.height()),
                                );
                                ui.painter().rect_filled(fill_rect, Rounding::same(4.0), color);
                                ui.add_space(10.0);
                            }
                        }
                    });
        }
    }

    fn render_search_results(&mut self, ctx: &egui::Context, ui: &mut egui::Ui) {
        let mut clicked_release: Option<AnimeRelease> = None;

        egui::Frame::none()
            .fill(Color32::from_rgb(24, 28, 37))
            .stroke(Stroke::new(1.0_f32, Color32::from_rgb(52, 62, 82)))
            .rounding(Rounding::same(8.0))
            .inner_margin(egui::Margin::same(8.0))
            .show(ui, |ui| {
                if self.is_searching {
                    ui.horizontal(|ui| {
                        ui.spinner();
                        ui.label(
                            RichText::new(i18n::tr("Поиск аниме...", "Searching anime..."))
                                .size(14.0)
                                .color(Color32::from_rgb(170, 180, 195)),
                        );
                    });
                    return;
                }

                if let Some(err) = &self.search_error {
                    ui.label(
                        RichText::new(i18n::t(err).into_owned())
                            .size(13.5)
                            .color(Color32::from_rgb(240, 110, 110)),
                    );
                    if self.search_results.is_empty() {
                        return;
                    }
                    ui.add_space(6.0);
                }

                if self.search_results.is_empty() {
                    ui.label(
                        RichText::new(i18n::tr("Ничего не найдено", "Nothing found"))
                            .size(14.0)
                            .color(Color32::from_rgb(150, 158, 172)),
                    );
                    return;
                }

                let results = self.search_results.clone();
                egui::ScrollArea::vertical()
                    .id_salt("search_results_scroll")
                    .max_height(260.0)
                    .auto_shrink([false, true])
                    .show(ui, |ui| {
                        for item in results {
                            let thumb_url = item.poster_thumb_url();
                            let resp = egui::Frame::none()
                                .fill(Color32::from_rgb(31, 36, 48))
                                .rounding(Rounding::same(6.0))
                                .inner_margin(egui::Margin::same(8.0))
                                .show(ui, |ui| {
                                    ui.horizontal(|ui| {
                                        // Thumbnail
                                        let thumb_size = Vec2::new(40.0, 56.0);
                                        let thumb_key = thumb_url.clone().unwrap_or_else(|| {
                                            format!("fallback:{}", item.display_title())
                                        });
                                        match self.get_or_load_poster(
                                            ctx,
                                            &thumb_key,
                                            item.effective_shikimori_id(),
                                            true,
                                            Some(item.display_title()),
                                            item.name.english.as_deref(),
                                            item.year,
                                            item.poster_fallback_url().as_deref(),
                                        ) {
                                            ImageState::Loaded(tex) => {
                                                ui.add(
                                                    egui::Image::new(tex)
                                                        .fit_to_exact_size(thumb_size)
                                                        .rounding(Rounding::same(4.0)),
                                                );
                                            }
                                            ImageState::Loading => {
                                                ui.allocate_ui_with_layout(
                                                    thumb_size,
                                                    egui::Layout::centered_and_justified(
                                                        egui::Direction::LeftToRight,
                                                    ),
                                                    |ui| {
                                                        ui.spinner();
                                                    },
                                                );
                                            }
                                            ImageState::Failed => {
                                                render_poster_placeholder(
                                                    ui,
                                                    thumb_size,
                                                    item.display_title(),
                                                    4.0,
                                                );
                                            }
                                        }

                                        ui.add_space(6.0);

                                        ui.vertical(|ui| {
                                            ui.horizontal(|ui| {
                                                ui.label(
                                                    RichText::new(item.display_title())
                                                        .size(15.0)
                                                        .strong()
                                                        .color(Color32::from_rgb(236, 240, 248)),
                                                );
                                                let (badge_text, badge_bg, badge_fg) = match item.source {
                                                    AnimeSource::AniLiberty => (
                                                        "[AniLiberty]",
                                                        Color32::from_rgb(58, 18, 48),
                                                        Color32::from_rgb(255, 110, 199),
                                                    ),
                                                    AnimeSource::Shikimori => (
                                                        "[Shikimori]",
                                                        Color32::from_rgb(14, 44, 62),
                                                        Color32::from_rgb(0, 229, 255),
                                                    ),
                                                };
                                                egui::Frame::none()
                                                    .fill(badge_bg)
                                                    .rounding(Rounding::same(4.0))
                                                    .inner_margin(egui::Margin::symmetric(6.0, 2.0))
                                                    .show(ui, |ui| {
                                                        ui.label(
                                                            RichText::new(badge_text)
                                                                .size(11.5)
                                                                .color(badge_fg),
                                                        );
                                                    });
                                            });
                                            let mut meta_parts = Vec::new();
                                            if let Some(eng) = &item.name.english {
                                                if !eng.trim().is_empty() {
                                                    meta_parts.push(eng.clone());
                                                }
                                            }
                                            if let Some(year) = item.year {
                                                meta_parts.push(year.to_string());
                                            }
                                            if let Some(t) = item.type_label() {
                                                meta_parts.push(t.to_string());
                                            }
                                            if !meta_parts.is_empty() {
                                                ui.label(
                                                    RichText::new(meta_parts.join(" • "))
                                                        .size(12.5)
                                                        .color(Color32::from_rgb(150, 160, 178)),
                                                );
                                            }
                                        });
                                    });
                                })
                                .response
                                .interact(egui::Sense::click())
                                .on_hover_cursor(egui::CursorIcon::PointingHand);

                            if resp.clicked() {
                                clicked_release = Some(item);
                            }
                            ui.add_space(4.0);
                        }
                    });
            });

        if let Some(release) = clicked_release {
            self.open_detail(ctx, release);
        }
    }

    fn render_detail(
        &mut self,
        ctx: &egui::Context,
        ui: &mut egui::Ui,
        release: AnimeRelease,
    ) -> Option<egui::Rect> {
        let det_t = anim_progress(ctx, self.detail_anim_at, 0.20);
        if det_t < 1.0 {
            ui.add_space((1.0 - det_t) * 10.0);
            ui.set_opacity(det_t);
        }

        let mut go_back = false;
        let mut refresh_meta_clicked = false;
        let mut trailer_clicked = false;
        let mut toggle_aot_clicked = false;
        let mut mark_eps_clicked = false;
        let has_trailer = release.trailer_url.is_some() || release.trailer_watch_url.is_some();

        ui.horizontal(|ui| {
            let back_clicked = ui
                .scope(|ui| {
                    ui.spacing_mut().button_padding = Vec2::new(14.0, 7.0);
                    ui.add(
                        egui::Button::new(
                            RichText::new(i18n::tr("← Назад", "← Back"))
                                .size(14.5)
                                .color(Color32::from_rgb(225, 232, 244)),
                        )
                        .fill(Color32::from_rgb(36, 42, 54))
                        .rounding(Rounding::same(7.0)),
                    )
                    .clicked()
                })
                .inner;
            if back_clicked {
                go_back = true;
            }

            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                let d_key = detail_cache_key(&release);
                let refreshing = self.loading_details.contains(&d_key);
                if ui
                    .add_enabled(
                        !refreshing,
                        egui::Button::new(
                            RichText::new(if refreshing {
                                i18n::tr("↻ Обновление...", "↻ Updating...")
                            } else {
                                i18n::tr("↻ Обновить данные", "↻ Refresh data")
                            })
                            .size(13.0)
                            .color(Color32::from_rgb(0, 229, 255)),
                        )
                        .fill(Color32::from_rgb(20, 34, 48))
                        .stroke(Stroke::new(1.0_f32, Color32::from_rgb(44, 86, 112)))
                        .rounding(Rounding::same(7.0)),
                    )
                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                    .clicked()
                {
                    refresh_meta_clicked = true;
                }

                if ui
                    .add(
                        egui::Button::new(
                            RichText::new(i18n::tr("✓ Отметить серии", "✓ Mark episodes"))
                                .size(13.0)
                                .color(Color32::from_rgb(190, 245, 215)),
                        )
                        .fill(Color32::from_rgb(18, 44, 36))
                        .stroke(Stroke::new(1.0_f32, Color32::from_rgb(52, 190, 130)))
                        .rounding(Rounding::same(7.0)),
                    )
                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                    .clicked()
                {
                    mark_eps_clicked = true;
                }

                if has_trailer {
                    ui.add_space(6.0);
                    if ui
                        .add(
                            egui::Button::new(
                                RichText::new(i18n::tr("🎬 Трейлер", "🎬 Trailer"))
                                    .size(13.0)
                                    .color(Color32::from_rgb(255, 200, 245)),
                            )
                            .fill(Color32::from_rgb(42, 20, 58))
                            .stroke(Stroke::new(1.0_f32, Color32::from_rgb(213, 0, 249)))
                            .rounding(Rounding::same(7.0)),
                        )
                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                        .clicked()
                    {
                        trailer_clicked = true;
                    }
                }
            });
        });

        if mark_eps_clicked {
            self.show_mark_window = true;
        }
        if refresh_meta_clicked {
            self.refresh_input = release
                .effective_shikimori_id()
                .map(|id| format!("https://shikimori.io/animes/{id}"))
                .unwrap_or_else(|| release.display_title().to_string());
            self.refresh_target = Some(release.clone());
            self.show_refresh_modal = true;
        }
        if trailer_clicked {
            let embed = release
                .trailer_url
                .as_deref()
                .or(release.trailer_watch_url.as_deref());
            let watch = release
                .trailer_watch_url
                .as_deref()
                .or(release.trailer_url.as_deref());
            if let Some(embed_url) = embed {
                if !self.player_webview_failed {
                    if let Some(wv) = &self.player_webview {
                        let e_json = serde_json::to_string(embed_url).unwrap_or_else(|_| "\"\"".into());
                        let w_json = serde_json::to_string(watch.unwrap_or(embed_url))
                            .unwrap_or_else(|_| "\"\"".into());
                        let _ = wv.evaluate_script(&format!(
                            "window.__lainyOpenTrailer && window.__lainyOpenTrailer({e_json}, {w_json});"
                        ));
                    } else if let Some(w_url) = watch {
                        open_in_browser(w_url);
                    }
                } else if let Some(w_url) = watch {
                    open_in_browser(w_url);
                }
            }
        }

        ui.add_space(10.0);

        let needs_poster = release.poster_full_url().is_none();
        let needs_desc = release
            .description
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .is_none();
        let needs_sh_id = release.effective_shikimori_id().is_none();
        let needs_trailer = !has_trailer;
        let is_loading_meta = if needs_poster || needs_desc || needs_sh_id || needs_trailer {
            self.ensure_metadata(ctx, &release)
        } else {
            false
        };

        // Always fetch AniLiberty episodes in background so episode strip & fallback work seamlessly
        self.ensure_al_episodes(ctx, &release);

        let poster_url = release.poster_full_url();
        let existing_idx = self.find_watched_index(&release);
        let entry_snapshot = existing_idx.map(|i| self.watched[i].clone());
        let mut new_status_pick: Option<String> = None;
        let mut remove_clicked = false;
        let mut new_rating_pick: Option<Option<u8>> = None;
        let mut player_target: Option<egui::Rect> = None;

        let sh_id = release.effective_shikimori_id();
        if let Some(id) = sh_id {
            self.ensure_kodik_catalog(
                ctx,
                id,
                release.name.english.clone(),
                Some(release.display_title().to_string()),
                release.year,
            );
            self.ensure_related(ctx, id);
        }
        let kodik_fallback_url = sh_id.map(|id| {
            self.kodik_catalogs
                .get(&id)
                .and_then(|res| res.as_ref().ok())
                .map(|cat| cat.browser_url.clone())
                .unwrap_or_else(|| api::kodik_widget_url(id))
        });
        let browser_open_url = self
            .active_browser_url
            .clone()
            .or(kodik_fallback_url);

        let total_avail_h = ui.available_height().max(220.0);
        let compact_aot = self.is_always_on_top && ui.available_width() < 640.0;
        let left_w = 260.0_f32;

        ui.horizontal_top(|ui| {
            // ==================== LEFT COLUMN (fixed width ~260px, hidden in compact PiP/mini mode) ====================
            if !compact_aot {
            ui.allocate_ui_with_layout(
                Vec2::new(left_w, total_avail_h),
                egui::Layout::top_down(egui::Align::LEFT),
                |ui| {
                    // 1. Poster (2:3 aspect ratio, rounded)
                    let poster_size = Vec2::new(240.0, 360.0);
                    egui::Frame::none()
                        .fill(Color32::from_rgb(24, 28, 37))
                        .stroke(Stroke::new(1.0_f32, Color32::from_rgb(48, 56, 72)))
                        .rounding(Rounding::same(10.0))
                        .show(ui, |ui| {
                            let poster_key = poster_url.clone().unwrap_or_else(|| {
                                format!("fallback:{}", release.display_title())
                            });
                            if poster_url.is_none() && is_loading_meta {
                                ui.allocate_ui_with_layout(
                                    poster_size,
                                    egui::Layout::centered_and_justified(
                                        egui::Direction::LeftToRight,
                                    ),
                                    |ui| {
                                        ui.spinner();
                                    },
                                );
                            } else {
                                match self.get_or_load_poster(
                                    ctx,
                                    &poster_key,
                                    sh_id,
                                    false,
                                    Some(release.display_title()),
                                    release.name.english.as_deref(),
                                    release.year,
                                    release.poster_fallback_url().as_deref(),
                                ) {
                                    ImageState::Loaded(tex) => {
                                        ui.add(
                                            egui::Image::new(tex)
                                                .fit_to_exact_size(poster_size)
                                                .rounding(Rounding::same(10.0)),
                                        );
                                    }
                                    ImageState::Loading => {
                                        ui.allocate_ui_with_layout(
                                            poster_size,
                                            egui::Layout::centered_and_justified(
                                                egui::Direction::LeftToRight,
                                            ),
                                            |ui| {
                                                ui.spinner();
                                            },
                                        );
                                    }
                                    ImageState::Failed => {
                                        render_poster_placeholder(
                                            ui,
                                            poster_size,
                                            release.display_title(),
                                            10.0,
                                        );
                                    }
                                }
                            }
                        });

                    ui.add_space(10.0);

                    // 2. Compact 2-line grey metadata block under poster
                    let mut line1_parts = Vec::new();
                    if let Some(t) = release.type_label() {
                        line1_parts.push(i18n::translate_genre(t).into_owned());
                    }
                    if let Some(ep) = release.episodes_total {
                        line1_parts.push(if i18n::is_en() { format!("{ep} eps") } else { format!("{ep} сер.") });
                    }
                    if let Some(year) = release.year {
                        line1_parts.push(year.to_string());
                    }

                    let mut line2_parts = Vec::new();
                    if !release.genres.is_empty() {
                        let translated: Vec<String> = release
                            .genres
                            .iter()
                            .map(|g| i18n::translate_genre(g).into_owned())
                            .collect();
                        line2_parts.push(translated.join(", "));
                    }
                    if let Some(age) = release.age_rating.as_ref().and_then(|a| a.label.as_deref())
                    {
                        line2_parts.push(age.to_string());
                    }

                    if !line1_parts.is_empty() {
                        let mut l1 = line1_parts.join(" • ");
                        if !line2_parts.is_empty() {
                            l1.push_str(" •");
                        }
                        ui.add(
                            egui::Label::new(
                                RichText::new(l1)
                                    .size(12.5)
                                    .color(Color32::from_rgb(155, 165, 184)),
                            )
                            .wrap(),
                        );
                    }
                    if !line2_parts.is_empty() {
                        ui.add(
                            egui::Label::new(
                                RichText::new(line2_parts.join(" • "))
                                    .size(12.5)
                                    .color(Color32::from_rgb(140, 152, 174)),
                            )
                            .wrap(),
                        );
                    }

                    // 3. Version pinned at the bottom-left corner
                    ui.with_layout(egui::Layout::bottom_up(egui::Align::LEFT), |ui| {
                        ui.label(
                            RichText::new(APP_VERSION)
                                .size(11.5)
                                .color(Color32::from_rgb(108, 120, 145)),
                        );
                    });
                },
            );

            ui.add_space(16.0);
            }

            // ==================== RIGHT COLUMN (remaining width, scrollable) ====================
            let right_w = ui.available_width().max(260.0);
            ui.allocate_ui_with_layout(
                Vec2::new(right_w, total_avail_h),
                egui::Layout::top_down(egui::Align::LEFT),
                |ui| {
                    egui::ScrollArea::vertical()
                        .id_salt("detail_right_scroll")
                        .auto_shrink([false, false])
                        .scroll_bar_visibility(
                            egui::scroll_area::ScrollBarVisibility::VisibleWhenNeeded,
                        )
                        .show(ui, |ui| {
                            // 1. Large title
                            ui.add(
                                egui::Label::new(
                                    RichText::new(release.display_title())
                                        .size(22.0)
                                        .strong()
                                        .color(Color32::from_rgb(242, 245, 250)),
                                )
                                .wrap(),
                            );

                            if let Some(eng) = &release.name.english {
                                if !eng.trim().is_empty() && eng.trim() != release.display_title()
                                {
                                    ui.add_space(2.0);
                                    ui.add(
                                        egui::Label::new(
                                            RichText::new(eng)
                                                .size(13.5)
                                                .color(Color32::from_rgb(155, 165, 184)),
                                        )
                                        .wrap(),
                                    );
                                }
                            }

                            ui.add_space(10.0);

                            // 2. Status selector, rating (1-10) and personal note
                            let current_status = entry_snapshot
                                .as_ref()
                                .map(|e| normalize_status(&e.status));
                            ui.horizontal_wrapped(|ui| {
                                let statuses = [
                                    (STATUS_WATCHING, i18n::tr("Смотрю", "Watching"), Color32::from_rgb(0, 175, 210)),
                                    (STATUS_PLANNED, i18n::tr("В планах", "Planned"), Color32::from_rgb(138, 86, 224)),
                                    (
                                        STATUS_WATCHED,
                                        "Просмотрено",
                                        Color32::from_rgb(38, 128, 84),
                                    ),
                                    (STATUS_DROPPED, i18n::tr("Брошено", "Dropped"), Color32::from_rgb(168, 66, 78)),
                                ];
                                for (st_key, st_label, active_col) in statuses {
                                    let is_active = current_status.as_deref() == Some(st_key);
                                    let resp = ui
                                        .add(
                                            egui::Button::new(
                                                RichText::new(st_label)
                                                    .size(12.5)
                                                    .strong()
                                                    .color(if is_active {
                                                        Color32::WHITE
                                                    } else {
                                                        Color32::from_rgb(190, 202, 224)
                                                    }),
                                            )
                                            .fill(if is_active {
                                                active_col
                                            } else {
                                                Color32::from_rgb(24, 30, 46)
                                            })
                                            .stroke(Stroke::new(
                                                1.0_f32,
                                                if is_active {
                                                    Color32::from_rgb(0, 229, 255)
                                                } else {
                                                    Color32::from_rgb(48, 58, 84)
                                                },
                                            ))
                                            .rounding(Rounding::same(7.0)),
                                        )
                                        .on_hover_cursor(egui::CursorIcon::PointingHand);
                                    if resp.clicked() {
                                        new_status_pick = Some(st_key.to_string());
                                    }
                                }

                                if existing_idx.is_some()
                                    && ui
                                        .add(
                                            egui::Button::new(
                                                RichText::new(i18n::tr("✕ Убрать", "✕ Remove"))
                                                    .size(12.0)
                                                    .color(Color32::from_rgb(235, 130, 130)),
                                            )
                                            .fill(Color32::from_rgb(48, 28, 34))
                                            .rounding(Rounding::same(7.0)),
                                        )
                                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                                        .clicked()
                                {
                                    remove_clicked = true;
                                }
                            });

                            ui.add_space(6.0);

                            let current_rating = entry_snapshot.as_ref().and_then(|e| e.rating);
                            ui.horizontal_wrapped(|ui| {
                                ui.label(
                                    RichText::new(i18n::tr("Оценка:", "Rating:"))
                                        .size(12.5)
                                        .color(Color32::from_rgb(155, 168, 190)),
                                );
                                for star in 1u8..=10u8 {
                                    let filled =
                                        current_rating.map(|r| star <= r).unwrap_or(false);
                                    let exact = current_rating == Some(star);
                                    if ui
                                        .add(
                                            egui::Button::new(
                                                RichText::new(format!("{star}★"))
                                                    .size(11.5)
                                                    .color(if filled {
                                                        Color32::from_rgb(255, 215, 80)
                                                    } else {
                                                        Color32::from_rgb(125, 138, 160)
                                                    }),
                                            )
                                            .fill(if exact {
                                                Color32::from_rgb(56, 48, 22)
                                            } else if filled {
                                                Color32::from_rgb(36, 34, 24)
                                            } else {
                                                Color32::from_rgb(22, 27, 42)
                                            })
                                            .stroke(Stroke::new(
                                                1.0_f32,
                                                if exact {
                                                    Color32::from_rgb(255, 215, 80)
                                                } else {
                                                    Color32::from_rgb(44, 54, 76)
                                                },
                                            ))
                                            .rounding(Rounding::same(5.0)),
                                        )
                                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                                        .clicked()
                                    {
                                        new_rating_pick =
                                            Some(if exact { None } else { Some(star) });
                                    }
                                }
                                if current_rating.is_some()
                                    && ui
                                        .add(
                                            egui::Button::new(
                                                RichText::new("✕")
                                                    .size(11.5)
                                                    .color(Color32::GRAY),
                                            )
                                            .frame(false),
                                        )
                                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                                        .on_hover_text(i18n::tr("Сбросить оценку", "Clear rating"))
                                        .clicked()
                                {
                                    new_rating_pick = Some(None);
                                }
                            });

                            ui.add_space(6.0);

                            let note_id = egui::Id::new(("anime_note_input", detail_cache_key(&release)));
                            ui.horizontal(|ui| {
                                ui.label(
                                    RichText::new(i18n::tr("Заметка:", "Note:"))
                                        .size(12.5)
                                        .color(Color32::from_rgb(155, 168, 190)),
                                );
                                let note_resp = ui.add(
                                    egui::TextEdit::singleline(&mut self.current_note_buffer)
                                        .id(note_id)
                                        .interactive(true)
                                        .hint_text(i18n::tr(
                                            i18n::tr("Личная заметка к тайтлу...", "Personal note for this anime..."),
                                            "Personal note for this anime...",
                                        ))
                                        .desired_width((ui.available_width() - 8.0).max(120.0)),
                                );
                                if note_resp.clicked() || note_resp.gained_focus() {
                                    self.request_host_focus = true;
                                }
                                if note_resp.changed() {
                                    self.current_note_dirty = true;
                                    self.note_save_deadline =
                                        Some(Instant::now() + Duration::from_millis(1500));
                                    ctx.request_repaint_after(Duration::from_millis(1500));
                                }
                                if note_resp.lost_focus() && self.current_note_dirty {
                                    self.flush_current_note(ctx);
                                }
                            });

                            if let Some(ref e) = entry_snapshot {
                                if e.current_episode > 0 {
                                    ui.add_space(4.0);
                                    let pos_sec = e.effective_position_sec();
                                    let pos_str = format_timecode(pos_sec);
                                    let time_label = if e.duration_sec > 0 {
                                        if i18n::is_en() {
                                            format!(
                                                "⏱ Paused at: Ep {} • {} / {}",
                                                e.current_episode,
                                                pos_str,
                                                format_timecode(e.duration_sec)
                                            )
                                        } else {
                                            format!(
                                                "⏱ Остановились: Серия {} • {} / {}",
                                                e.current_episode,
                                                pos_str,
                                                format_timecode(e.duration_sec)
                                            )
                                        }
                                    } else if i18n::is_en() {
                                        format!(
                                            "⏱ Paused at: Ep {} • {}",
                                            e.current_episode, pos_str
                                        )
                                    } else {
                                        format!(
                                            "⏱ Остановились: Серия {} • {}",
                                            e.current_episode, pos_str
                                        )
                                    };
                                    ui.label(
                                        RichText::new(time_label)
                                            .size(12.0)
                                            .color(Color32::from_rgb(0, 229, 255)),
                                    );
                                }
                            }

                            ui.add_space(8.0);

                            // 3. Description with proper wrapping
                            if is_loading_meta && needs_desc {
                                ui.horizontal(|ui| {
                                    ui.spinner();
                                    ui.label(
                                        RichText::new(i18n::tr("Загрузка описания и постера...", "Loading description and poster..."))
                                            .size(13.5)
                                            .color(Color32::from_rgb(160, 170, 188)),
                                    );
                                });
                            } else {
                                let desc = release
                                    .description
                                    .as_deref()
                                    .map(str::trim)
                                    .filter(|s| !s.is_empty())
                                    .unwrap_or(i18n::tr("Описание отсутствует.", "No description available."));

                                egui::ScrollArea::vertical()
                                    .id_salt("detail_desc_scroll")
                                    .max_height(88.0)
                                    .auto_shrink([false, true])
                                    .show(ui, |ui| {
                                        ui.add(
                                            egui::Label::new(
                                                RichText::new(desc)
                                                    .size(13.5)
                                                    .color(Color32::from_rgb(205, 212, 224)),
                                            )
                                            .wrap(),
                                        );
                                        ui.add_space(8.0);
                                    });
                            }

                            ui.add_space(8.0);

                            // 3.5 Franchise chronology & related releases strip
                            if let Some(sid) = sh_id {
                                let is_rel_loading = self.related_loading_id == Some(sid)
                                    && !self.related_cache.contains_key(&sid);
                                let rel_list = self.related_cache.get(&sid).cloned();
                                if is_rel_loading || rel_list.as_ref().is_some_and(|v| !v.is_empty())
                                {
                                    ui.label(
                                        RichText::new(i18n::tr("🔗 Хронология и связанные релизы", "🔗 Chronology & related releases"))
                                            .size(13.5)
                                            .strong()
                                            .color(Color32::from_rgb(0, 229, 255)),
                                    );
                                    ui.add_space(4.0);
                                    if is_rel_loading {
                                        ui.horizontal(|ui| {
                                            ui.spinner();
                                            ui.label(
                                                RichText::new(i18n::tr("Загрузка хронологии...", "Loading chronology..."))
                                                    .size(12.0)
                                                    .color(Color32::from_rgb(155, 168, 190)),
                                            );
                                        });
                                    } else if let Some(items) = rel_list {
                                        let mut open_rel: Option<AnimeRelease> = None;
                                        egui::ScrollArea::horizontal()
                                            .id_salt(("related_scroll", sid))
                                            .auto_shrink([false, true])
                                            .show(ui, |ui| {
                                                ui.horizontal_top(|ui| {
                                                    ui.spacing_mut().item_spacing.x = 8.0;
                                                    for item in &items {
                                                        let lib_status = self
                                                            .find_watched_index(&item.release)
                                                            .map(|idx| {
                                                                normalize_status(
                                                                    &self.watched[idx].status,
                                                                )
                                                            });
                                                        let border_col = if lib_status.is_some() {
                                                            Color32::from_rgb(0, 229, 255)
                                                        } else {
                                                            Color32::from_rgb(48, 58, 84)
                                                        };
                                                        let mut sub = Vec::new();
                                                        if let Some(y) = item.release.year {
                                                            sub.push(y.to_string());
                                                        }
                                                        if let Some(st) = lib_status.as_deref() {
                                                            sub.push(status_label(st).to_string());
                                                        }
                                                        let hover_tip = format!(
                                                            "{}\n{}",
                                                            item.relation_label,
                                                            item.release.display_title()
                                                        );
                                                        let card_resp = ui
                                                            .allocate_ui_with_layout(
                                                                egui::vec2(220.0, 74.0),
                                                                egui::Layout::left_to_right(
                                                                    egui::Align::Center,
                                                                ),
                                                                |ui| {
                                                                    egui::Frame::none()
                                                                        .fill(Color32::from_rgb(
                                                                            20, 25, 38,
                                                                        ))
                                                                        .stroke(Stroke::new(
                                                                            1.0_f32, border_col,
                                                                        ))
                                                                        .rounding(Rounding::same(
                                                                            8.0,
                                                                        ))
                                                                        .inner_margin(
                                                                            egui::Margin::symmetric(
                                                                                8.0, 6.0,
                                                                            ),
                                                                        )
                                                                        .show(ui, |ui| {
                                                                            ui.set_min_size(
                                                                                Vec2::new(
                                                                                    204.0, 62.0,
                                                                                ),
                                                                            );
                                                                            ui.set_max_size(
                                                                                Vec2::new(
                                                                                    204.0, 62.0,
                                                                                ),
                                                                            );
                                                                            ui.horizontal_centered(|ui| {
                                                                                let t_sz = Vec2::new(42.0, 60.0);
                                                                                let t_key = item
                                                                                    .release
                                                                                    .poster_thumb_url()
                                                                                    .unwrap_or_else(|| {
                                                                                        format!(
                                                                                            "fallback:{}",
                                                                                            item.release.display_title()
                                                                                        )
                                                                                    });
                                                                                match self.get_or_load_poster(
                                                                                    ctx,
                                                                                    &t_key,
                                                                                    item.release.effective_shikimori_id(),
                                                                                    true,
                                                                                    Some(item.release.display_title()),
                                                                                    item.release.name.english.as_deref(),
                                                                                    item.release.year,
                                                                                    item.release.poster_fallback_url().as_deref(),
                                                                                ) {
                                                                                    ImageState::Loaded(tex) => {
                                                                                        let uv = center_crop_uv(
                                                                                            tex.size_vec2(),
                                                                                            t_sz,
                                                                                        );
                                                                                        ui.add(
                                                                                            egui::Image::new(tex)
                                                                                                .uv(uv)
                                                                                                .maintain_aspect_ratio(false)
                                                                                                .fit_to_exact_size(t_sz)
                                                                                                .rounding(Rounding::same(4.0)),
                                                                                        );
                                                                                    }
                                                                                    _ => {
                                                                                        render_poster_placeholder(
                                                                                            ui,
                                                                                            t_sz,
                                                                                            item.release.display_title(),
                                                                                            4.0,
                                                                                        );
                                                                                    }
                                                                                }
                                                                                ui.add_space(6.0);
                                                                                let text_w = 148.0;
                                                                                ui.allocate_ui_with_layout(
                                                                                    Vec2::new(text_w, 60.0),
                                                                                    egui::Layout::top_down(egui::Align::Min),
                                                                                    |ui| {
                                                                                        ui.set_max_width(text_w);
                                                                                        ui.add(
                                                                                            egui::Label::new(
                                                                                                RichText::new(i18n::translate_genre(&item.relation_label).into_owned())
                                                                                                    .size(10.5)
                                                                                                    .strong()
                                                                                                    .color(Color32::from_rgb(213, 128, 255)),
                                                                                            )
                                                                                            .truncate(),
                                                                                        );
                                                                                        ui.add(
                                                                                            egui::Label::new(
                                                                                                RichText::new(item.release.display_title())
                                                                                                    .size(12.0)
                                                                                                    .color(Color32::from_rgb(234, 240, 250)),
                                                                                            )
                                                                                            .truncate(),
                                                                                        );
                                                                                        if !sub.is_empty() {
                                                                                            ui.add(
                                                                                                egui::Label::new(
                                                                                                    RichText::new(sub.join(" • "))
                                                                                                        .size(10.5)
                                                                                                        .color(Color32::from_rgb(0, 229, 255)),
                                                                                                )
                                                                                                .truncate(),
                                                                                            );
                                                                                        }
                                                                                    },
                                                                                );
                                                                            });
                                                                        })
                                                                        .response
                                                                },
                                                            )
                                                            .inner
                                                            .interact(egui::Sense::click())
                                                            .on_hover_cursor(
                                                                egui::CursorIcon::PointingHand,
                                                            )
                                                            .on_hover_text(hover_tip);
                                                        if card_resp.clicked() {
                                                            open_rel = Some(item.release.clone());
                                                        }
                                                    }
                                                });
                                            });
                                        if let Some(r) = open_rel {
                                            self.open_detail(ctx, r);
                                            return;
                                        }
                                    }
                                    ui.add_space(6.0);
                                }
                            }

                            ui.separator();
                            ui.add_space(6.0);

                            // 3.6 Public comments strictly scoped to this season/release
                            if let Some(comment_key) = self.comments_release_key.clone() {
                                let mut do_refresh_comments = false;
                                let mut do_post_comment = false;
                                let mut do_delete_comment: Option<String> = None;
                                ui.horizontal(|ui| {
                                    ui.label(
                                        RichText::new(format!(
                                            "{} ({})",
                                            i18n::tr("💬 Комментарии к этому сезону", "💬 Comments for this season"),
                                            self.comments_list.len()
                                        ))
                                        .size(13.5)
                                        .strong()
                                        .color(Color32::from_rgb(0, 229, 255)),
                                    );
                                    if ui
                                        .add_enabled(
                                            !self.comments_loading,
                                            egui::Button::new(
                                                RichText::new("↻")
                                                    .size(12.0)
                                                    .color(Color32::from_rgb(0, 229, 255)),
                                            )
                                            .fill(Color32::from_rgb(20, 26, 43))
                                            .rounding(Rounding::same(999.0)),
                                        )
                                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                                        .on_hover_text(i18n::tr("Обновить комментарии", "Refresh comments"))
                                        .clicked()
                                    {
                                        do_refresh_comments = true;
                                    }
                                });
                                ui.add_space(4.0);
                                if let Some(ref err) = self.comments_error {
                                    ui.label(
                                        RichText::new(i18n::t(err).into_owned())
                                            .size(11.5)
                                            .color(Color32::from_rgb(248, 113, 113)),
                                    );
                                }
                                if self.session.is_some() {
                                    ui.horizontal(|ui| {
                                        let in_w = (ui.available_width() - 108.0).max(140.0);
                                        let resp = ui.add(
                                            egui::TextEdit::multiline(&mut self.comments_input_buf)
                                                .id(egui::Id::new(("season_comment_input", &comment_key)))
                                                .desired_rows(2)
                                                .desired_width(in_w)
                                                .hint_text(i18n::tr(
                                                    i18n::tr("Поделитесь мнением об этом сезоне...", "Share your thoughts on this season..."),
                                                    "Share your thoughts on this season...",
                                                )),
                                        );
                                        if resp.clicked() || resp.gained_focus() {
                                            self.request_host_focus = true;
                                        }
                                        if ui
                                            .add_enabled(
                                                !self.comments_posting
                                                    && !self.comments_input_buf.trim().is_empty(),
                                                egui::Button::new(
                                                    RichText::new(i18n::tr("Отправить", "Send"))
                                                        .size(12.0)
                                                        .strong()
                                                        .color(Color32::from_rgb(11, 14, 23)),
                                                )
                                                .fill(Color32::from_rgb(34, 211, 238))
                                                .rounding(Rounding::same(8.0)),
                                            )
                                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                                            .clicked()
                                        {
                                            do_post_comment = true;
                                        }
                                    });
                                } else {
                                    ui.label(
                                        RichText::new(i18n::tr(
                                            i18n::tr("Войдите в аккаунт, чтобы оставить комментарий.", "Sign in to post a comment."),
                                            "Sign in to post a comment.",
                                        ))
                                            .size(11.5)
                                            .color(Color32::from_rgb(148, 163, 184)),
                                    );
                                }
                                ui.add_space(4.0);
                                if self.comments_loading && self.comments_list.is_empty() {
                                    ui.horizontal(|ui| {
                                        ui.spinner();
                                        ui.label(
                                            RichText::new(i18n::tr(
                                                i18n::tr("Загрузка комментариев...", "Loading comments..."),
                                                "Loading comments...",
                                            ))
                                                .size(11.5)
                                                .color(Color32::from_rgb(148, 163, 184)),
                                        );
                                    });
                                } else if self.comments_list.is_empty() {
                                    ui.label(
                                        RichText::new(i18n::tr(
                                            i18n::tr("Комментариев пока нет. Будьте первым!", "No comments yet. Be the first!"),
                                            "No comments yet. Be the first!",
                                        ))
                                            .size(11.5)
                                            .color(Color32::from_rgb(130, 144, 168)),
                                    );
                                } else {
                                    let my_uid = self
                                        .session
                                        .as_ref()
                                        .map(|s| s.user_id.as_str())
                                        .unwrap_or("");
                                    let am_admin = self
                                        .session
                                        .as_ref()
                                        .map(|s| firebase::is_admin_email(&s.email))
                                        .unwrap_or(false);
                                    egui::ScrollArea::vertical()
                                        .id_salt(("season_comments_scroll", &comment_key))
                                        .max_height(180.0)
                                        .auto_shrink([false, true])
                                        .show(ui, |ui| {
                                            for c in &self.comments_list {
                                                egui::Frame::none()
                                                    .fill(Color32::from_rgb(18, 24, 38))
                                                    .stroke(Stroke::new(1.0_f32, Color32::from_rgb(34, 46, 72)))
                                                    .rounding(Rounding::same(8.0))
                                                    .inner_margin(egui::Margin::symmetric(8.0, 6.0))
                                                    .show(ui, |ui| {
                                                        ui.horizontal(|ui| {
                                                            let crown = if c.author_premium { " 👑" } else { "" };
                                                            ui.label(
                                                                RichText::new(format!("{}{}", c.author_name, crown))
                                                                    .size(12.0)
                                                                    .strong()
                                                                    .color(Color32::from_rgb(240, 246, 255)),
                                                            );
                                                            if c.created_at > 0 {
                                                                ui.label(
                                                                    RichText::new(format_unix_date(c.created_at))
                                                                        .size(10.5)
                                                                        .color(Color32::from_rgb(125, 140, 168)),
                                                                );
                                                            }
                                                            if !my_uid.is_empty()
                                                                && (c.author_uid == my_uid || am_admin)
                                                            {
                                                                ui.with_layout(
                                                                    egui::Layout::right_to_left(egui::Align::Center),
                                                                    |ui| {
                                                                        if ui
                                                                            .small_button("🗑")
                                                                            .on_hover_text(i18n::tr("Удалить комментарий", "Delete comment"))
                                                                            .clicked()
                                                                        {
                                                                            do_delete_comment = Some(c.id.clone());
                                                                        }
                                                                    },
                                                                );
                                                            }
                                                        });
                                                        ui.add(
                                                            egui::Label::new(
                                                                RichText::new(&c.text)
                                                                    .size(12.0)
                                                                    .color(Color32::from_rgb(214, 224, 238)),
                                                            )
                                                            .wrap(),
                                                        );
                                                    });
                                                ui.add_space(4.0);
                                            }
                                        });
                                }
                                if do_refresh_comments {
                                    self.fetch_release_comments_async(ctx, comment_key.clone());
                                }
                                if do_post_comment {
                                    self.post_release_comment_async(ctx, comment_key.clone());
                                }
                                if let Some(cid) = do_delete_comment {
                                    self.delete_release_comment_async(ctx, comment_key, cid);
                                }
                                ui.add_space(6.0);
                            }

                            ui.separator();
                            ui.add_space(6.0);

                            // 4. Unified Online Player header
                            ui.horizontal(|ui| {
                                ui.label(
                                    RichText::new(i18n::tr("▶ Онлайн Плеер", "▶ Online Player"))
                                        .size(15.0)
                                        .strong()
                                        .color(Color32::from_rgb(240, 245, 255)),
                                );

                                ui.with_layout(
                                    egui::Layout::right_to_left(egui::Align::Center),
                                    |ui| {
                                        if let Some(url) = browser_open_url.as_deref() {
                                            if ui
                                                .add(
                                                    egui::Button::new(
                                                        RichText::new(i18n::tr("В браузере", "In Browser"))
                                                            .size(12.0)
                                                            .color(Color32::from_rgb(
                                                                220, 230, 250,
                                                            )),
                                                    )
                                                    .fill(Color32::from_rgb(28, 34, 48))
                                                    .stroke(Stroke::new(
                                                        1.0_f32,
                                                        Color32::from_rgb(54, 68, 102),
                                                    ))
                                                    .rounding(Rounding::same(6.0)),
                                                )
                                                .on_hover_cursor(egui::CursorIcon::PointingHand)
                                                .clicked()
                                            {
                                                open_in_browser(url);
                                            }
                                            ui.add_space(6.0);
                                        }

                                        let aot_active = self.is_always_on_top;
                                        if ui
                                            .add(
                                                egui::Button::new(
                                                    RichText::new(i18n::tr("📌 Поверх окон", "📌 Always on top"))
                                                        .size(12.0)
                                                        .color(if aot_active {
                                                            Color32::from_rgb(160, 248, 255)
                                                        } else {
                                                            Color32::from_rgb(210, 222, 244)
                                                        }),
                                                )
                                                .fill(if aot_active {
                                                    Color32::from_rgb(20, 44, 58)
                                                } else {
                                                    Color32::from_rgb(28, 34, 48)
                                                })
                                                .stroke(Stroke::new(
                                                    1.0_f32,
                                                    if aot_active {
                                                        Color32::from_rgb(0, 229, 255)
                                                    } else {
                                                        Color32::from_rgb(54, 68, 102)
                                                    },
                                                ))
                                                .rounding(Rounding::same(6.0)),
                                            )
                                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                                            .on_hover_text(i18n::tr("Закрепить окно поверх всех окон и разрешить компактный размер", "Pin window on top of all windows and allow compact sizing"))
                                            .clicked()
                                        {
                                            toggle_aot_clicked = true;
                                        }
                                    },
                                );
                            });

                            ui.add_space(6.0);

                            // 5. Video player area: 100% of right column width, strict 16:9 aspect ratio
                            let width = ui.available_width().max(240.0);
                            let height = (width * 9.0 / 16.0).round();
                            let (rect, _) = ui.allocate_exact_size(
                                Vec2::new(width, height),
                                egui::Sense::hover(),
                            );
                            ui.painter().rect(
                                rect,
                                Rounding::same(8.0),
                                Color32::from_rgb(8, 10, 15),
                                Stroke::new(1.0_f32, Color32::from_rgb(42, 50, 68)),
                            );

                            if self.player_webview_failed {
                                ui.painter().text(
                                    rect.center(),
                                    egui::Align2::CENTER_CENTER,
                                    i18n::tr("WebView2 недоступен. Нажмите «В браузере».", "WebView2 unavailable. Click \"In Browser\"."),
                                    egui::FontId::proportional(13.5),
                                    Color32::from_rgb(230, 160, 120),
                                );
                            } else {
                                let clipped = rect.shrink(1.0).intersect(ui.clip_rect());
                                if clipped.width() > 4.0 && clipped.height() > 4.0 {
                                    player_target = Some(clipped);
                                }
                            }
                        });
                },
            );
        });

        if let Some(status) = new_status_pick {
            self.set_entry_status(ctx, &release, &status);
        }
        if remove_clicked {
            self.remove_entry_for_release(ctx, &release);
        }
        if let Some(rating) = new_rating_pick {
            self.set_entry_rating(ctx, &release, rating);
        }
        if toggle_aot_clicked {
            self.toggle_always_on_top(ctx);
        }
        if go_back {
            self.close_detail(ctx);
            return None;
        }

        player_target
    }
}

impl AniLibertyApp {
    fn render_lang_switcher(&mut self, ctx: &egui::Context, ui: &mut egui::Ui) {
        let cur = i18n::current_lang();
        ui.horizontal(|ui| {
            ui.label(
                RichText::new("🌐 Язык / Language:")
                    .size(12.0)
                    .color(Color32::from_rgb(176, 190, 214)),
            );
            for (lang, label) in [(i18n::Lang::Ru, "🇷🇺 RU"), (i18n::Lang::En, "🇬🇧 EN")] {
                let active = cur == lang;
                let btn = egui::Button::new(
                    RichText::new(label)
                        .size(11.5)
                        .strong()
                        .color(if active {
                            Color32::from_rgb(11, 15, 25)
                        } else {
                            Color32::from_rgb(220, 230, 250)
                        }),
                )
                .fill(if active {
                    Color32::from_rgb(34, 211, 238)
                } else {
                    Color32::from_rgb(22, 30, 51)
                })
                .stroke(Stroke::new(
                    1.0_f32,
                    if active {
                        Color32::from_rgb(34, 211, 238)
                    } else {
                        Color32::from_rgb(48, 62, 92)
                    },
                ))
                .rounding(Rounding::same(999.0));
                if ui
                    .add(btn)
                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                    .clicked()
                    && !active
                {
                    i18n::set_lang(lang);
                    self.app_prefs.lang = lang.code().to_string();
                    storage::save_app_prefs(&self.app_prefs);
                    self.player_sources_dirty = true;
                    if let Some(sess) = self.session.clone() {
                        let cfg = self.firebase_cfg.clone();
                        let code = lang.code().to_string();
                        std::thread::spawn(move || {
                            let _ = firebase::push_language(&cfg, &sess, &code);
                        });
                    }
                    ctx.request_repaint();
                }
            }
        });
    }

    fn render_collection_modal(&mut self, ctx: &egui::Context) {
        let Some(group) = self.open_collection_group.clone() else {
            return;
        };
        let mut close_modal = false;
        let mut pick_release: Option<AnimeRelease> = None;
        let mut plus_one_idx: Option<usize> = None;
        let ep_prefix = i18n::tr("Сер.", "Ep");
        let title_text = format!("📚 {} ({})", group.title, group.items.len());

        egui::Window::new(title_text)
            .id(egui::Id::new("collection_modal_win"))
            .anchor(egui::Align2::CENTER_CENTER, Vec2::ZERO)
            .collapsible(false)
            .resizable(false)
            .default_width(500.0)
            .max_height(520.0)
            .show(ctx, |ui| {
                egui::ScrollArea::vertical()
                    .max_height(410.0)
                    .show(ui, |ui| {
                        for (orig_idx, entry) in &group.items {
                            let tot = entry.effective_total_episodes();
                            let ep_txt = if tot > 0 {
                                format!("{ep_prefix} {}/{}", entry.current_episode, tot)
                            } else {
                                format!("{ep_prefix} {}", entry.current_episode)
                            };
                            let st_lbl = match normalize_status(&entry.status).as_str() {
                                STATUS_WATCHING => i18n::tr("Смотрю", "Watching"),
                                STATUS_PLANNED => i18n::tr("В планах", "Planned"),
                                STATUS_DROPPED => i18n::tr("Брошено", "Dropped"),
                                _ => i18n::tr("Просмотрено", "Completed"),
                            };
                            egui::Frame::none()
                                .fill(Color32::from_rgb(20, 26, 43))
                                .stroke(Stroke::new(1.0_f32, Color32::from_rgb(38, 50, 82)))
                                .rounding(Rounding::same(8.0))
                                .inner_margin(egui::Margin::symmetric(10.0, 8.0))
                                .show(ui, |ui| {
                                    ui.horizontal(|ui| {
                                        let row_resp = ui
                                            .vertical(|ui| {
                                                ui.label(
                                                    RichText::new(entry.localized_title())
                                                        .size(13.5)
                                                        .strong()
                                                        .color(Color32::from_rgb(240, 246, 255)),
                                                );
                                                ui.label(
                                                    RichText::new(format!("{st_lbl} • {ep_txt}"))
                                                        .size(11.5)
                                                        .color(Color32::from_rgb(147, 163, 191)),
                                                );
                                            })
                                            .response
                                            .interact(egui::Sense::click())
                                            .on_hover_cursor(egui::CursorIcon::PointingHand);
                                        if row_resp.clicked() {
                                            pick_release = Some(AnimeRelease::from(entry));
                                        }
                                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                                            if ui
                                                .add(
                                                    egui::Button::new(
                                                        RichText::new("+1").size(11.0).strong().color(Color32::WHITE),
                                                    )
                                                    .fill(Color32::from_rgb(14, 116, 144))
                                                    .rounding(Rounding::same(5.0)),
                                                )
                                                .on_hover_cursor(egui::CursorIcon::PointingHand)
                                                .clicked()
                                            {
                                                plus_one_idx = Some(*orig_idx);
                                            }
                                        });
                                    });
                                });
                            ui.add_space(5.0);
                        }
                    });
                ui.add_space(8.0);
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if ui
                        .button(i18n::tr("✕ Закрыть", "✕ Close"))
                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                        .clicked()
                    {
                        close_modal = true;
                    }
                });
            });

        if let Some(idx) = plus_one_idx {
            self.increment_episode_at(ctx, idx);
            if let Some(ref mut g) = self.open_collection_group {
                for (i, e) in &mut g.items {
                    if *i == idx && idx < self.watched.len() {
                        *e = self.watched[idx].clone();
                    }
                }
            }
        }
        if let Some(rel) = pick_release {
            self.open_collection_group = None;
            self.open_detail(ctx, rel);
        } else if close_modal {
            self.open_collection_group = None;
        }
    }

    fn render_auth_modal(&mut self, ctx: &egui::Context) {
        let (alpha, dy) = modal_anim(ctx, "modal_auth", self.show_auth_window);
        if !self.show_auth_window {
            return;
        }
        let mut open = self.show_auth_window;
        egui::Window::new(i18n::tr("✨ Облачный аккаунт (Firebase)", "✨ Cloud Account (Firebase)"))
            .open(&mut open)
            .collapsible(false)
            .resizable(false)
            .anchor(egui::Align2::CENTER_CENTER, Vec2::new(0.0, dy))
            .fixed_size(Vec2::new(370.0, 255.0))
            .frame(
                egui::Frame::window(&ctx.style())
                    .fill(scale_alpha(Color32::from_rgba_unmultiplied(16, 19, 30, 245), alpha))
                    .stroke(Stroke::new(1.5, scale_alpha(Color32::from_rgb(0, 229, 255), alpha)))
                    .rounding(Rounding::same(12.0))
                    .inner_margin(egui::Margin::same(16.0)),
            )
            .show(ctx, |ui| {
                ui.set_opacity(alpha);
                self.render_lang_switcher(ctx, ui);
                ui.add_space(6.0);
                ui.separator();
                ui.add_space(6.0);
                if !self.firebase_cfg.is_configured() {
                    ui.label(
                        RichText::new(if i18n::is_en() {
                            format!(
                                "Firebase is not configured: set API_KEY and PROJECT_ID in src/firebase_config.rs or place firebase.json in {}",
                                firebase_config::config_path_hint(&storage::data_dir()).display()
                            )
                        } else {
                            format!(
                                "Firebase не настроен: укажите API_KEY и PROJECT_ID в src/firebase_config.rs или положите firebase.json в {}",
                                firebase_config::config_path_hint(&storage::data_dir()).display()
                            )
                        })
                        .size(12.5)
                        .color(Color32::from_rgb(240, 185, 100)),
                    );
                    ui.add_space(8.0);
                }

                if let Some(sess) = self.session.clone() {
                    ui.label(
                        RichText::new(format!("{}: {}", i18n::tr("Аккаунт", "Account"), sess.email))
                            .size(14.5)
                            .strong()
                            .color(Color32::from_rgb(230, 238, 250)),
                    );
                    if let Some(status) = &self.cloud_status {
                        ui.add_space(4.0);
                        ui.label(
                            RichText::new(format!("{}: {status}", i18n::tr("Статус", "Status")))
                                .size(13.0)
                                .color(Color32::from_rgb(155, 195, 235)),
                        );
                    }
                    ui.add_space(12.0);
                    ui.horizontal(|ui| {
                        if ui
                            .add_enabled(!self.cloud_busy, egui::Button::new(i18n::tr("Синхронизировать", "Sync")))
                            .clicked()
                        {
                            self.auto_sync_async(ctx);
                        }
                        if unified_action_button(
                            ui,
                            i18n::tr("Выйти из аккаунта", "Sign Out"),
                            UnifiedButtonStyle::Danger,
                            true,
                            false,
                        )
                        .clicked()
                        {
                            self.logout();
                        }
                    });
                } else {
                    ui.label(RichText::new("Email:").size(13.0));
                    let em_resp = ui.add(
                        egui::TextEdit::singleline(&mut self.auth_email)
                            .hint_text("name@example.com")
                            .desired_width(f32::INFINITY),
                    );
                    if em_resp.clicked() || em_resp.gained_focus() {
                        self.request_host_focus = true;
                    }
                    ui.add_space(6.0);
                    ui.label(RichText::new(i18n::tr("Пароль:", "Password:")).size(13.0));
                    let pw_resp = ui.add(
                        egui::TextEdit::singleline(&mut self.auth_password)
                            .password(true)
                            .hint_text(i18n::tr("Минимум 6 символов", "At least 6 characters"))
                            .desired_width(f32::INFINITY),
                    );
                    if pw_resp.clicked() || pw_resp.gained_focus() {
                        self.request_host_focus = true;
                    }
                    ui.add_space(10.0);

                    ui.horizontal(|ui| {
                        if ui
                            .add_enabled(!self.auth_busy, egui::Button::new(i18n::tr("Войти", "Sign In")))
                            .clicked()
                        {
                            self.start_auth(ctx, false);
                        }
                        if ui
                            .add_enabled(!self.auth_busy, egui::Button::new(i18n::tr("Зарегистрироваться", "Sign Up")))
                            .clicked()
                        {
                            self.start_auth(ctx, true);
                        }
                        if ui
                            .add_enabled(
                                !self.auth_busy,
                                egui::Button::new(i18n::tr("Забыли пароль?", "Forgot password?")).frame(false),
                            )
                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                            .clicked()
                        {
                            self.start_password_reset(ctx);
                        }
                    });

                    if self.auth_busy {
                        ui.add_space(6.0);
                        ui.horizontal(|ui| {
                            ui.spinner();
                            ui.label(i18n::tr("Выполняется запрос...", "Processing request..."));
                        });
                    }
                }

                let mut retry_auth = false;
                if let Some((msg, is_err)) = &self.auth_notice {
                    ui.add_space(8.0);
                    let color = if *is_err {
                        Color32::from_rgb(240, 115, 115)
                    } else {
                        Color32::from_rgb(130, 225, 165)
                    };
                    ui.label(
                        RichText::new(i18n::t(&firebase::sanitize_error_text(msg)).into_owned())
                            .size(13.0)
                            .color(color),
                    );
                    if *is_err && self.session.is_none() {
                        ui.add_space(6.0);
                        if ui
                            .add_enabled(!self.auth_busy, egui::Button::new(i18n::tr("Повторить", "Retry")))
                            .clicked()
                        {
                            retry_auth = true;
                        }
                    }
                }
                if retry_auth {
                    self.start_auth(ctx, self.last_auth_is_signup);
                }
            });
        self.show_auth_window = open;
    }

    fn render_2fa_modal(&mut self, ctx: &egui::Context) {
        let (alpha, dy) = modal_anim(ctx, "modal_2fa", self.show_2fa_modal);
        if !self.show_2fa_modal {
            return;
        }
        let is_login_gate = self.pending_2fa_login.is_some();
        let mut do_verify = false;
        let mut do_resend = false;
        let mut do_cancel = false;

        let screen = ctx.screen_rect();
        let backdrop_alpha = if is_login_gate { 255 } else { 235 };
        egui::Area::new(egui::Id::new("modal_2fa_backdrop"))
            .fixed_pos(screen.min)
            .order(egui::Order::Foreground)
            .interactable(true)
            .show(ctx, |ui| {
                egui::Frame::none()
                    .fill(scale_alpha(
                        Color32::from_rgba_unmultiplied(13, 14, 20, backdrop_alpha),
                        alpha,
                    ))
                    .show(ui, |ui| {
                        ui.allocate_space(screen.size());
                    });
            });

        let card_w = (screen.width() - 48.0).clamp(320.0, 420.0);
        egui::Area::new(egui::Id::new("modal_2fa_card"))
            .anchor(egui::Align2::CENTER_CENTER, egui::vec2(0.0, dy.max(0.0)))
            .order(egui::Order::Foreground)
            .interactable(true)
            .show(ctx, |ui| {
                ui.set_max_width(420.0);
                egui::Frame::none()
                    .fill(scale_alpha(Color32::from_rgb(22, 24, 34), alpha)) // #161822
                    .stroke(Stroke::new(
                        1.0_f32,
                        scale_alpha(Color32::from_rgb(42, 45, 61), alpha), // #2A2D3D
                    ))
                    .rounding(Rounding::same(20.0))
                    .inner_margin(egui::Margin::same(24.0))
                    .show(ui, |ui| {
                        ui.set_width(card_w);
                        ui.set_max_width(420.0);
                        ui.set_opacity(alpha);

                        ui.vertical(|ui| {
                                            ui.label(
                                                RichText::new(i18n::tr("🔐 Подтверждение входа (2FA)", "🔐 Two-Factor Verification (2FA)"))
                                                    .size(18.0)
                                                    .strong()
                                                    .color(Color32::from_rgb(240, 244, 250)),
                                            );
                                            ui.add_space(8.0);

                                            let subtitle = if is_login_gate {
                                                i18n::tr("Для входа в аккаунт введите 6-значный код, отправленный на Email / в Telegram", "Enter the 6-digit code sent to your Email / Telegram to sign in")
                                            } else {
                                                i18n::tr("Для подтверждения действия введите 6-значный код, отправленный на Email / в Telegram", "Enter the 6-digit code sent to your Email / Telegram to confirm this action")
                                            };
                                            ui.label(
                                                RichText::new(subtitle)
                                                    .size(13.0)
                                                    .color(Color32::from_rgb(148, 163, 184)),
                                            );
                                            ui.add_space(14.0);

                                            ui.label(
                                                RichText::new(i18n::tr("Код подтверждения (6 цифр)", "Verification code (6 digits)"))
                                                    .size(12.5)
                                                    .strong()
                                                    .color(Color32::from_rgb(203, 213, 225)),
                                            );
                                            ui.add_space(6.0);

                                            let code_resp = egui::Frame::none()
                                                .fill(Color32::from_rgb(13, 14, 20)) // #0D0E14
                                                .stroke(Stroke::new(
                                                    1.0,
                                                    Color32::from_rgb(42, 45, 61), // #2A2D3D
                                                ))
                                                .rounding(Rounding::same(12.0))
                                                .inner_margin(egui::Margin::symmetric(12.0, 10.0))
                                                .show(ui, |ui| {
                                                    ui.add(
                                                        egui::TextEdit::singleline(
                                                            &mut self.two_fa_code_buf,
                                                        )
                                                        .frame(false)
                                                        .hint_text("123456")
                                                        .horizontal_align(egui::Align::Center)
                                                        .desired_width(f32::INFINITY)
                                                        .font(egui::FontId::monospace(20.0)),
                                                    )
                                                })
                                                .inner;

                                            // Keep digits only, max 6 chars
                                            self.two_fa_code_buf.retain(|c| c.is_ascii_digit());
                                            if self.two_fa_code_buf.len() > 6 {
                                                self.two_fa_code_buf.truncate(6);
                                            }
                                            if code_resp.clicked() || code_resp.gained_focus() {
                                                self.request_host_focus = true;
                                            }
                                            if code_resp.lost_focus()
                                                && ui.input(|i| i.key_pressed(egui::Key::Enter))
                                                && !self.two_fa_busy
                                            {
                                                do_verify = true;
                                            }

                                            ui.add_space(10.0);
                                            ui.checkbox(
                                                &mut self.two_fa_trust_device,
                                                RichText::new(i18n::tr("Доверять этому устройству 30 дней", "Trust this device for 30 days"))
                                                    .size(12.5)
                                                    .color(Color32::from_rgb(203, 213, 225)),
                                            );

                                            ui.add_space(14.0);
                                            if unified_action_button(
                                                ui,
                                                i18n::tr("Подтвердить", "Confirm"),
                                                UnifiedButtonStyle::Primary,
                                                !self.two_fa_busy,
                                                true,
                                            )
                                            .clicked()
                                            {
                                                do_verify = true;
                                            }

                                            ui.add_space(8.0);
                                            if unified_action_button(
                                                ui,
                                                i18n::tr("Отправить код повторно", "Resend code"),
                                                UnifiedButtonStyle::Secondary,
                                                !self.two_fa_busy,
                                                true,
                                            )
                                            .clicked()
                                            {
                                                do_resend = true;
                                            }

                                            ui.add_space(8.0);
                                            let cancel_label = if is_login_gate {
                                                i18n::tr("Выйти из аккаунта", "Sign Out")
                                            } else {
                                                i18n::tr("Отмена", "Cancel")
                                            };
                                            if unified_action_button(
                                                ui,
                                                cancel_label,
                                                UnifiedButtonStyle::Danger,
                                                !self.two_fa_busy,
                                                true,
                                            )
                                            .clicked()
                                            {
                                                do_cancel = true;
                                            }

                                            if self.two_fa_busy {
                                                ui.add_space(10.0);
                                                ui.horizontal(|ui| {
                                                    ui.spinner();
                                                    ui.label(
                                                        RichText::new(i18n::tr("Связь с сервером 2FA...", "Contacting 2FA server..."))
                                                            .size(12.5)
                                                            .color(Color32::from_rgb(148, 163, 184)),
                                                    );
                                                });
                                            }

                                            if let Some((msg, is_err)) = &self.two_fa_notice {
                                                ui.add_space(10.0);
                                                let color = if *is_err {
                                                    Color32::from_rgb(248, 113, 113)
                                                } else {
                                                    Color32::from_rgb(120, 225, 165)
                                                };
                                                ui.label(
                                                    RichText::new(i18n::t(&firebase::sanitize_error_text(msg)).into_owned())
                                                        .size(12.5)
                                                        .color(color),
                                                );
                                            }
                        });
                    });
            });

        if do_verify {
            self.verify_2fa_code_async(ctx);
        }
        if do_resend {
            let act = if is_login_gate { "login" } else { "admin_grant" };
            self.send_2fa_code_async(ctx, act);
        }
        if do_cancel {
            self.show_2fa_modal = false;
            self.two_fa_checking_device = false;
            self.two_fa_code_buf.clear();
            self.two_fa_notice = None;
            if is_login_gate {
                self.pending_2fa_login = None;
                firebase::clear_session();
                self.session = None;
                self.admin_2fa_token = None;
                self.auth_notice = Some((i18n::tr("Вход отменён.", "Sign in cancelled.").to_string(), true));
            } else {
                self.pending_admin_grant = None;
                self.admin_busy = false;
            }
        }
    }

    fn render_shiki_import_modal(&mut self, ctx: &egui::Context) {
        let (alpha, dy) = modal_anim(ctx, "modal_shiki", self.show_shiki_import_modal);
        if !self.show_shiki_import_modal {
            return;
        }
        let mut open = self.show_shiki_import_modal;
        let mut start_import = false;
        egui::Window::new(i18n::tr("🌸 Импорт списка со Shikimori", "🌸 Import list from Shikimori"))
            .open(&mut open)
            .collapsible(false)
            .resizable(false)
            .anchor(egui::Align2::CENTER_CENTER, Vec2::new(0.0, dy))
            .fixed_size(Vec2::new(380.0, 170.0))
            .frame(
                egui::Frame::window(&ctx.style())
                    .fill(scale_alpha(Color32::from_rgba_unmultiplied(16, 19, 30, 248), alpha))
                    .stroke(Stroke::new(1.5, scale_alpha(Color32::from_rgb(0, 229, 255), alpha)))
                    .rounding(Rounding::same(12.0))
                    .inner_margin(egui::Margin::same(16.0)),
            )
            .show(ctx, |ui| {
                ui.set_opacity(alpha);
                ui.label(
                    RichText::new(i18n::tr("Введите никнейм (или ссылку на профиль) Shikimori:", "Enter Shikimori username (or profile URL):"))
                        .size(13.0)
                        .color(Color32::from_rgb(200, 212, 232)),
                );
                ui.add_space(6.0);
                let resp = ui.add(
                    egui::TextEdit::singleline(&mut self.shiki_import_nick)
                        .hint_text(i18n::tr("Например: Lainy", "e.g. Lainy"))
                        .desired_width(f32::INFINITY),
                );
                if resp.clicked() || resp.gained_focus() {
                    self.request_host_focus = true;
                }
                if resp.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter)) {
                    start_import = true;
                }
                ui.add_space(10.0);
                ui.horizontal(|ui| {
                    if ui
                        .add_enabled(
                            !self.shiki_import_busy,
                            egui::Button::new(
                                RichText::new(i18n::tr("Загрузить список", "Load list"))
                                    .color(Color32::from_rgb(15, 24, 34))
                                    .strong(),
                            )
                            .fill(Color32::from_rgb(0, 229, 255))
                            .rounding(Rounding::same(7.0)),
                        )
                        .clicked()
                    {
                        start_import = true;
                    }
                    if self.shiki_import_busy {
                        ui.spinner();
                        ui.label(i18n::tr("Загрузка...", "Loading..."));
                    }
                });
                if let Some((msg, is_err)) = &self.shiki_import_notice {
                    ui.add_space(8.0);
                    ui.label(
                        RichText::new(msg).size(12.5).color(if *is_err {
                            Color32::from_rgb(240, 115, 115)
                        } else {
                            Color32::from_rgb(130, 225, 165)
                        }),
                    );
                }
            });
        self.show_shiki_import_modal = open;
        if start_import && !self.shiki_import_busy {
            self.start_shikimori_import(ctx);
        }
    }

    fn render_refresh_modal(&mut self, ctx: &egui::Context) {
        let (alpha, dy) = modal_anim(ctx, "modal_refresh", self.show_refresh_modal);
        if !self.show_refresh_modal {
            return;
        }
        let mut open = self.show_refresh_modal;
        let mut run_override = false;
        let mut run_auto = false;
        egui::Window::new(i18n::tr("↻ Обновить данные / Привязать Shikimori", "↻ Refresh data / Link Shikimori"))
            .open(&mut open)
            .collapsible(false)
            .resizable(false)
            .anchor(egui::Align2::CENTER_CENTER, Vec2::new(0.0, dy))
            .fixed_size(Vec2::new(430.0, 190.0))
            .frame(
                egui::Frame::window(&ctx.style())
                    .fill(scale_alpha(Color32::from_rgba_unmultiplied(16, 19, 30, 248), alpha))
                    .stroke(Stroke::new(1.5, scale_alpha(Color32::from_rgb(0, 229, 255), alpha)))
                    .rounding(Rounding::same(12.0))
                    .inner_margin(egui::Margin::same(16.0)),
            )
            .show(ctx, |ui| {
                ui.set_opacity(alpha);
                ui.label(
                    RichText::new(i18n::tr("Вставьте ссылку на Shikimori, ID (например 51716) или уточните название:", "Paste a Shikimori link, ID (e.g. 51716), or refine the title:"))
                        .size(12.5)
                        .color(Color32::from_rgb(200, 212, 232)),
                );
                ui.add_space(6.0);
                let resp = ui.add(
                    egui::TextEdit::singleline(&mut self.refresh_input)
                        .hint_text("https://shikimori.io/animes/51716-... или 51716")
                        .desired_width(f32::INFINITY),
                );
                if resp.clicked() || resp.gained_focus() {
                    self.request_host_focus = true;
                }
                if resp.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter)) {
                    run_override = true;
                }
                ui.add_space(12.0);
                ui.horizontal(|ui| {
                    if ui
                        .add(
                            egui::Button::new(
                                RichText::new(i18n::tr("Привязать и обновить", "Link & refresh"))
                                    .color(Color32::from_rgb(15, 24, 34))
                                    .strong(),
                            )
                            .fill(Color32::from_rgb(0, 229, 255))
                            .rounding(Rounding::same(7.0)),
                        )
                        .clicked()
                    {
                        run_override = true;
                    }
                    if ui
                        .add(
                            egui::Button::new(i18n::tr("Автообновление", "Auto-update"))
                                .fill(Color32::from_rgb(28, 36, 54))
                                .rounding(Rounding::same(7.0)),
                        )
                        .clicked()
                    {
                        run_auto = true;
                    }
                });
            });
        self.show_refresh_modal = open;
        if run_override || run_auto {
            if let Some(target) = self.refresh_target.clone() {
                let ov = if run_override {
                    Some(self.refresh_input.clone())
                } else {
                    None
                };
                self.force_refresh_metadata(ctx, &target, ov);
            }
            self.show_refresh_modal = false;
        }
    }
}

impl AniLibertyApp {
    fn refresh_profile_async(&mut self, ctx: &egui::Context) {
        let Some(session) = self.session.clone() else {
            return;
        };
        if !self.firebase_cfg.is_configured() {
            return;
        }
        if self.profile_refresh_in_flight.as_deref() == Some(session.user_id.as_str()) {
            return;
        }
        self.profile_refresh_in_flight = Some(session.user_id.clone());
        let cfg = self.firebase_cfg.clone();
        let tx = self.profile_tx.clone();
        let ctx_c = ctx.clone();
        thread::spawn(move || {
            let res = firebase::fetch_profile(&cfg, &session).map(|(mut active, mut prof)| {
                if !firebase::is_valid_friend_code(&prof.friend_code) {
                    if let Ok((s2, code)) = firebase::ensure_friend_code(&cfg, &active, &prof) {
                        active = s2;
                        prof.friend_code = code;
                    }
                }
                (active, prof)
            });
            let _ = tx.send(ProfileMsg::Loaded(res));
            ctx_c.request_repaint();
        });
    }

    fn push_profile_email_async(&mut self, ctx: &egui::Context) {
        let Some(session) = self.session.clone() else {
            return;
        };
        if !self.firebase_cfg.is_configured() {
            return;
        }
        let cfg = self.firebase_cfg.clone();
        let tx = self.profile_tx.clone();
        let ctx_c = ctx.clone();
        thread::spawn(move || {
            let res = firebase::push_profile_fields(&cfg, &session, None, None);
            let _ = tx.send(ProfileMsg::Saved(res));
            ctx_c.request_repaint();
        });
    }

    fn save_profile_async(
        &mut self,
        ctx: &egui::Context,
        nickname: Option<String>,
        avatar_b64: Option<String>,
    ) {
        let Some(session) = self.session.clone() else {
            return;
        };
        if !self.firebase_cfg.is_configured() {
            self.profile_notice = Some(("Firebase не настроен.".to_string(), true));
            return;
        }
        if let Some(ref n) = nickname {
            self.profile.nickname = n.clone();
        }
        if let Some(ref a) = avatar_b64 {
            self.profile.avatar = a.clone();
            self.avatar_tex = load_avatar_texture(ctx, a);
        }
        firebase::save_profile_cache(&self.profile);
        self.profile_busy = true;
        self.profile_notice = None;
        let cfg = self.firebase_cfg.clone();
        let prof_snap = self.profile.clone();
        let profile_loaded = self.profile_loaded;
        let tx = self.profile_tx.clone();
        let ctx_c = ctx.clone();
        thread::spawn(move || {
            let res = firebase::push_profile_fields(
                &cfg,
                &session,
                nickname.as_deref(),
                avatar_b64.as_deref(),
            )
            .map(|active| {
                if profile_loaded && firebase::is_valid_friend_code(&prof_snap.friend_code) {
                    firebase::sync_friend_code_profile(&cfg, &active, &prof_snap).unwrap_or(active)
                } else {
                    active
                }
            });
            let _ = tx.send(ProfileMsg::Saved(res));
            ctx_c.request_repaint();
        });
    }

    fn save_hide_watching_status_async(&mut self, ctx: &egui::Context, hide: bool) {
        self.profile.hide_watching_status = hide;
        firebase::save_profile_cache(&self.profile);
        let Some(session) = self.session.clone() else {
            return;
        };
        if !self.firebase_cfg.is_configured() {
            self.profile_notice = Some(("Firebase не настроен.".to_string(), true));
            return;
        }
        self.profile_busy = true;
        self.profile_notice = None;
        let cfg = self.firebase_cfg.clone();
        let tx = self.profile_tx.clone();
        let ctx_c = ctx.clone();
        thread::spawn(move || {
            let res = firebase::push_hide_watching_status(&cfg, &session, hide);
            let _ = tx.send(ProfileMsg::Saved(res));
            ctx_c.request_repaint();
        });
        if !hide {
            self.sync_public_status_async(ctx, firebase::CurrentWatchingUpdate::Keep);
        }
    }

    fn accent_primary(&self) -> Color32 {
        accent_theme_colors(self.profile.effective_accent_theme()).0
    }

    fn accent_secondary(&self) -> Color32 {
        accent_theme_colors(self.profile.effective_accent_theme()).1
    }

    fn apply_accent_theme_if_needed(&mut self, ctx: &egui::Context) {
        let theme = self.profile.effective_accent_theme().to_string();
        if self.applied_accent_theme == theme {
            return;
        }
        self.applied_accent_theme = theme.clone();
        let (primary, secondary) = accent_theme_colors(&theme);
        ctx.style_mut(|style| {
            style.visuals.widgets.hovered.bg_stroke = Stroke::new(1.0, primary);
            style.visuals.widgets.active.bg_fill = primary;
            style.visuals.selection.bg_fill =
                Color32::from_rgba_unmultiplied(primary.r(), primary.g(), primary.b(), 65);
            style.visuals.selection.stroke = Stroke::new(1.0, secondary);
            style.visuals.hyperlink_color = primary;
        });
    }

    fn record_watch_streak_today(&mut self, ctx: &egui::Context) {
        if !self.profile.record_watch_today() {
            return;
        }
        firebase::save_profile_cache(&self.profile);
        let Some(session) = self.session.clone() else {
            return;
        };
        if !self.firebase_cfg.is_configured() {
            return;
        }
        let cfg = self.firebase_cfg.clone();
        let streak = self.profile.watch_streak_days;
        let date = self.profile.last_watch_date.clone();
        let ctx_c = ctx.clone();
        thread::spawn(move || {
            let _ = firebase::push_watch_streak(&cfg, &session, streak, &date);
            ctx_c.request_repaint();
        });
    }

    fn save_premium_cosmetics_async(
        &mut self,
        ctx: &egui::Context,
        accent_theme: String,
        avatar_frame: String,
    ) {
        if !self.profile.is_premium_active() {
            self.profile_notice = Some((
                "Персонализация доступна только с подпиской Premium.".to_string(),
                true,
            ));
            return;
        }
        self.profile.accent_theme = accent_theme.clone();
        self.profile.avatar_frame = avatar_frame.clone();
        firebase::save_profile_cache(&self.profile);
        self.apply_accent_theme_if_needed(ctx);
        let Some(session) = self.session.clone() else {
            return;
        };
        if !self.firebase_cfg.is_configured() {
            return;
        }
        self.profile_busy = true;
        self.profile_notice = None;
        let cfg = self.firebase_cfg.clone();
        let tx = self.profile_tx.clone();
        let ctx_c = ctx.clone();
        thread::spawn(move || {
            let res = firebase::push_premium_cosmetics(&cfg, &session, &accent_theme, &avatar_frame);
            let _ = tx.send(ProfileMsg::Saved(res));
            ctx_c.request_repaint();
        });
    }

    fn start_payment_async(&mut self, ctx: &egui::Context, plan: &str) {
        let Some(session) = self.session.clone() else {
            self.profile_notice = Some(("Сначала войдите в аккаунт.".to_string(), true));
            return;
        };
        let url = format!(
            "https://t.me/{}?startapp=pay_{}_{}",
            TELEGRAM_BOT_USERNAME, session.user_id, plan
        );
        open_in_browser(&url);
        self.payment_poll_until = Some(Instant::now() + Duration::from_secs(600));
        self.payment_next_poll = Some(Instant::now() + Duration::from_secs(5));
        self.profile_notice = Some((
            format!("Открыт Telegram Mini App (@{TELEGRAM_BOT_USERNAME}). Статус обновится автоматически."),
            false,
        ));
        ctx.request_repaint();
    }

    fn admin_subscription_async(&mut self, ctx: &egui::Context, grant: bool) {
        let Some(session) = self.session.clone() else {
            return;
        };
        if !firebase::is_admin_email(&session.email) {
            self.admin_notice = Some(("Доступ запрещён.".to_string(), true));
            return;
        }
        let target_email = self.admin_email_buf.trim().to_lowercase();
        if target_email.is_empty() || !target_email.contains('@') {
            self.admin_notice = Some(("Введите корректный Email пользователя.".to_string(), true));
            return;
        }
        let (days, permanent) = if grant {
            match self.admin_duration_idx {
                0 => (30u64, false),
                1 => (90u64, false),
                2 => (180u64, false),
                3 => (365u64, false),
                _ => (0u64, true),
            }
        } else {
            (0u64, false)
        };
        let req = PendingAdminGrant {
            target_email,
            grant,
            days,
            permanent,
        };
        self.pending_admin_grant = Some(req.clone());
        if self.admin_2fa_token.is_none() {
            self.admin_notice = Some((
                i18n::tr("Требуется 2FA-подтверждение. Отправляем код...", "2FA verification required. Sending code...").to_string(),
                false,
            ));
            self.open_2fa_for_admin_grant(ctx);
        } else {
            self.execute_admin_grant_with_token(ctx, req);
        }
    }

    fn save_telegram_notify_async(&mut self, ctx: &egui::Context, notify: bool, tg_id: u64) {
        let Some(sess) = self.session.clone() else {
            return;
        };
        self.profile.notify_new_episodes = notify;
        if tg_id > 0 {
            self.profile.telegram_id = tg_id;
        }
        firebase::save_profile_cache(&self.profile);
        self.profile_busy = true;
        let cfg = self.firebase_cfg.clone();
        let tx = self.profile_tx.clone();
        let ctx_clone = ctx.clone();
        thread::spawn(move || {
            let res = firebase::push_telegram_notify_settings(&cfg, &sess, notify, tg_id);
            let _ = tx.send(ProfileMsg::TelegramNotifySaved(res));
            ctx_clone.request_repaint();
        });
    }

    fn redeem_promo_async(&mut self, ctx: &egui::Context) {
        let Some(sess) = self.session.clone() else {
            self.promo_notice = Some(("Войдите в аккаунт для активации промокода.".to_string(), true));
            return;
        };
        let code = self.promo_code_buf.trim().to_uppercase();
        if code.is_empty() {
            self.promo_notice = Some(("Введите промокод.".to_string(), true));
            return;
        }
        self.promo_busy = true;
        self.promo_notice = Some(("Проверка промокода...".to_string(), false));
        let cfg = self.firebase_cfg.clone();
        let tx = self.profile_tx.clone();
        let ctx_clone = ctx.clone();
        thread::spawn(move || {
            let res = firebase::redeem_promo_code(&cfg, &sess, &code);
            let _ = tx.send(ProfileMsg::PromoRedeemed(res));
            ctx_clone.request_repaint();
        });
    }

    fn admin_create_promo_async(&mut self, ctx: &egui::Context, days: u64) {
        let Some(token) = self.admin_2fa_token.clone() else {
            self.admin_notice = Some((
                "Требуется активная 2FA-сессия. Сначала пройдите подтверждение в Telegram.".to_string(),
                true,
            ));
            self.open_2fa_for_admin_grant(ctx);
            return;
        };
        let max_uses: u32 = match self.admin_promo_max_uses_buf.trim() {
            "" => 1,
            s => match s.parse::<u32>() {
                Ok(v) if v <= 100_000 => v,
                _ => {
                    self.admin_notice = Some((
                        "Укажите корректный лимит активаций (0 = безлимит, 1 = одноразовый).".to_string(),
                        true,
                    ));
                    return;
                }
            },
        };
        self.admin_busy = true;
        self.admin_notice = Some((
            format!(
                "Генерация промокода на {days} дн. (лимит: {})...",
                if max_uses == 0 {
                    "∞".to_string()
                } else {
                    max_uses.to_string()
                }
            ),
            false,
        ));
        let tx = self.profile_tx.clone();
        let ctx_clone = ctx.clone();
        thread::spawn(move || {
            let res = firebase::create_promo_code_via_cloud(&token, days, max_uses);
            let _ = tx.send(ProfileMsg::PromoCreated(res));
            ctx_clone.request_repaint();
        });
    }

    fn admin_delete_promo_async(&mut self, ctx: &egui::Context) {
        let Some(token) = self.admin_2fa_token.clone() else {
            self.admin_notice = Some((
                "Требуется активная 2FA-сессия. Сначала пройдите подтверждение в Telegram.".to_string(),
                true,
            ));
            self.open_2fa_for_admin_grant(ctx);
            return;
        };
        let code = self.admin_delete_promo_buf.trim().to_uppercase();
        if code.is_empty() {
            self.admin_notice = Some(("Введите промокод для удаления.".to_string(), true));
            return;
        }
        self.admin_busy = true;
        self.admin_notice = Some((format!("Удаление промокода {code}..."), false));
        let tx = self.profile_tx.clone();
        let ctx_clone = ctx.clone();
        thread::spawn(move || {
            let res = firebase::delete_promo_code_via_cloud(&token, &code);
            let _ = tx.send(ProfileMsg::PromoDeleted(res));
            ctx_clone.request_repaint();
        });
    }

    fn delete_account_async(&mut self, ctx: &egui::Context) {
        let Some(sess) = self.session.clone() else {
            return;
        };
        self.delete_account_busy = true;
        self.profile_busy = true;
        let cfg = self.firebase_cfg.clone();
        let tx = self.profile_tx.clone();
        let ctx_c = ctx.clone();
        thread::spawn(move || {
            let res = firebase::delete_account(&cfg, &sess);
            let _ = tx.send(ProfileMsg::AccountDeleted(res));
            ctx_c.request_repaint();
        });
    }

    fn render_delete_account_confirm_modal(&mut self, ctx: &egui::Context) {
        if !self.show_delete_account_confirm {
            return;
        }
        let email = self
            .session
            .as_ref()
            .map(|s| s.email.clone())
            .unwrap_or_default();
        let mut open = self.show_delete_account_confirm;
        let mut confirm_delete = false;
        let mut cancel_delete = false;

        egui::Window::new(i18n::tr("⚠ Удаление аккаунта", "⚠ Delete Account"))
            .open(&mut open)
            .collapsible(false)
            .resizable(false)
            .min_width(360.0)
            .max_width(440.0)
            .anchor(egui::Align2::CENTER_CENTER, [0.0, 0.0])
            .frame(
                egui::Frame::window(&ctx.style())
                    .fill(Color32::from_rgb(20, 18, 28))
                    .stroke(Stroke::new(1.5, Color32::from_rgb(220, 38, 38)))
                    .rounding(Rounding::same(12.0))
                    .inner_margin(egui::Margin::same(16.0)),
            )
            .show(ctx, |ui| {
                ui.label(
                    RichText::new(format!(
                        "Вы действительно хотите безвозвратно удалить аккаунт {email}?"
                    ))
                    .size(14.0)
                    .strong()
                    .color(Color32::from_rgb(248, 113, 113)),
                );
                ui.add_space(8.0);
                ui.label(
                    RichText::new(
                        "Будут безвозвратно удалены:\n• Все списки просмотра, оценки и таймкоды;\n• Список друзей и заявки в друзья;\n• Профиль и статус подписки Premium;\n• Учётная запись Firebase и локальные данные.\n\nЭто действие невозможно отменить.",
                    )
                    .size(12.5)
                    .color(Color32::from_rgb(203, 213, 225)),
                );
                ui.add_space(14.0);
                if self.delete_account_busy {
                    ui.horizontal(|ui| {
                        ui.spinner();
                        ui.label(
                            RichText::new(i18n::tr("Удаление аккаунта и данных...", "Deleting account and data..."))
                                .size(12.5)
                                .color(Color32::from_rgb(248, 113, 113)),
                        );
                    });
                } else {
                    ui.horizontal(|ui| {
                        if unified_action_button(
                            ui,
                            "Отмена",
                            UnifiedButtonStyle::Secondary,
                            true,
                            false,
                        )
                        .clicked()
                        {
                            cancel_delete = true;
                        }
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            if unified_action_button(
                                ui,
                                i18n::tr("Удалить навсегда", "Delete permanently"),
                                UnifiedButtonStyle::Danger,
                                true,
                                false,
                            )
                            .clicked()
                            {
                                confirm_delete = true;
                            }
                        });
                    });
                }
            });

        if !self.delete_account_busy {
            self.show_delete_account_confirm = open && !cancel_delete;
        }
        if confirm_delete && !self.delete_account_busy {
            self.delete_account_async(ctx);
        }
    }

    fn render_profile_modal(&mut self, ctx: &egui::Context) {
        let (alpha, dy) = modal_anim(ctx, "modal_profile", self.show_profile_window);
        if !self.show_profile_window {
            return;
        }
        let Some(sess) = self.session.clone() else {
            self.show_profile_window = false;
            self.show_auth_window = true;
            return;
        };

        let mut open = self.show_profile_window;
        let mut pick_avatar = false;
        let mut save_nick = false;
        let mut buy_plan: Option<String> = None;
        let mut check_pay = false;
        let mut open_cloud = false;
        let mut do_logout = false;
        let mut admin_grant = false;
        let mut admin_revoke = false;
        let mut toggle_hide_status: Option<bool> = None;
        let mut shiki_open_auth = false;
        let mut shiki_connect = false;
        let mut shiki_refresh = false;
        let mut shiki_disconnect = false;
        let mut save_tg_notify: Option<(bool, u64)> = None;
        let mut do_redeem_promo = false;
        let mut admin_create_promo_days: Option<u64> = None;
        let mut admin_delete_promo = false;
        let mut save_cosmetics: Option<(String, String)> = None;

        let win_w = (ctx.screen_rect().width() - 32.0).clamp(360.0, 520.0);

        egui::Window::new(i18n::tr("👤 Профиль и подписка", "👤 Profile & Subscription"))
            .open(&mut open)
            .collapsible(false)
            .resizable(false)
            .min_width(win_w)
            .max_width(win_w)
            .anchor(egui::Align2::CENTER_CENTER, [0.0, dy])
            .frame(
                egui::Frame::window(&ctx.style())
                    .fill(scale_alpha(Color32::from_rgb(18, 24, 41), alpha))
                    .stroke(Stroke::new(1.2, scale_alpha(Color32::from_rgb(56, 189, 248), alpha)))
                    .rounding(Rounding::same(12.0))
                    .inner_margin(egui::Margin::same(14.0)),
            )
            .show(ctx, |ui| {
                ui.set_opacity(alpha);
                egui::ScrollArea::vertical()
                    .max_height((ctx.screen_rect().height() - 100.0).clamp(360.0, 580.0))
                    .auto_shrink([false, false])
                    .show(ui, |ui| {
                        let content_w = ui.available_width().max(300.0);

                        // Header card: strict 80x80 avatar + right vertical column (Email, nickname, upload)
                        egui::Frame::none()
                            .fill(Color32::from_rgb(14, 20, 36))
                            .stroke(Stroke::new(1.0, Color32::from_rgb(35, 46, 74)))
                            .rounding(Rounding::same(12.0))
                            .inner_margin(egui::Margin::same(10.0))
                            .show(ui, |ui| {
                                ui.set_width((content_w - 20.0).max(260.0));
                                ui.horizontal(|ui| {
                                    // Strict 80x80 avatar container with optional animated Premium frame
                                    draw_avatar_with_frame(
                                        ui,
                                        ctx,
                                        self.avatar_tex.as_ref(),
                                        80.0,
                                        16.0,
                                        self.profile.effective_avatar_frame(),
                                        self.profile.is_premium_active(),
                                        self.accent_primary(),
                                    );

                                    ui.add_space(10.0);
                                    let right_w = ui.available_width().max(160.0);
                                    ui.allocate_ui_with_layout(
                                        Vec2::new(right_w, 92.0),
                                        egui::Layout::top_down(egui::Align::LEFT),
                                        |ui| {
                                            ui.set_max_width(right_w);
                                            // Single-line truncated email + Watch Streak flame badge
                                            ui.horizontal(|ui| {
                                                ui.add(
                                                    egui::Label::new(
                                                        RichText::new(&sess.email)
                                                            .size(12.0)
                                                            .color(Color32::from_rgb(148, 163, 184)),
                                                    )
                                                    .truncate(),
                                                );
                                                ui.add_space(6.0);
                                                let streak = self.profile.watch_streak_days;
                                                egui::Frame::none()
                                                    .fill(Color32::from_rgb(48, 26, 14))
                                                    .stroke(Stroke::new(
                                                        1.0,
                                                        Color32::from_rgb(249, 115, 22),
                                                    ))
                                                    .rounding(Rounding::same(999.0))
                                                    .inner_margin(egui::Margin::symmetric(7.0, 2.0))
                                                    .show(ui, |ui| {
                                                        ui.label(
                                                            RichText::new(if i18n::is_en() { format!("🔥 {streak} d.") } else { format!("🔥 {streak} дн.") })
                                                                .size(11.0)
                                                                .strong()
                                                                .color(Color32::from_rgb(253, 186, 116)),
                                                        );
                                                    });
                                            });
                                            ui.add_space(4.0);
                                            let fc_display = if firebase::is_valid_friend_code(&self.profile.friend_code) {
                                                self.profile.friend_code.clone()
                                            } else {
                                                i18n::tr("генерируется...", "generating...").to_string()
                                            };
                                            ui.horizontal(|ui| {
                                                ui.label(
                                                    RichText::new(format!(
                                                        "{}: {fc_display}",
                                                        i18n::tr("Код друга", "Friend code")
                                                    ))
                                                        .size(11.5)
                                                        .strong()
                                                        .color(Color32::from_rgb(34, 211, 238)),
                                                );
                                                if firebase::is_valid_friend_code(&self.profile.friend_code)
                                                    && ui
                                                        .small_button(i18n::tr("📋 Копировать", "📋 Copy"))
                                                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                                                        .clicked()
                                                {
                                                    ctx.copy_text(self.profile.friend_code.clone());
                                                    self.toast = Some((
                                                        i18n::tr("Код друга скопирован", "Friend code copied").to_string(),
                                                        Instant::now() + Duration::from_secs(3),
                                                    ));
                                                }
                                            });
                                            ui.add_space(5.0);
                                            let save_w = 88.0;
                                            let nick_w = (right_w - save_w - 8.0).max(90.0);
                                            ui.horizontal(|ui| {
                                                ui.add(
                                                    egui::TextEdit::singleline(&mut self.profile_nick_buf)
                                                        .desired_width(nick_w)
                                                        .hint_text(i18n::tr("Ваш никнейм", "Your nickname")),
                                                );
                                                if ui
                                                    .add_enabled(
                                                        !self.profile_busy,
                                                        egui::Button::new(i18n::tr("Сохранить", "Save"))
                                                            .min_size(Vec2::new(save_w, 24.0))
                                                            .fill(Color32::from_rgb(22, 30, 51))
                                                            .stroke(Stroke::new(
                                                                1.0,
                                                                Color32::from_rgb(56, 189, 248),
                                                            )),
                                                    )
                                                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                                                    .clicked()
                                                {
                                                    save_nick = true;
                                                }
                                            });
                                            ui.add_space(5.0);
                                            if ui
                                                .add_enabled(
                                                    !self.profile_busy,
                                                    egui::Button::new(i18n::tr("📷 Загрузить аватар", "📷 Upload avatar"))
                                                        .fill(Color32::from_rgb(22, 30, 51))
                                                        .stroke(Stroke::new(
                                                            1.0,
                                                            Color32::from_rgb(35, 46, 74),
                                                        )),
                                                )
                                                .on_hover_cursor(egui::CursorIcon::PointingHand)
                                                .clicked()
                                            {
                                                pick_avatar = true;
                                            }
                                        },
                                    );
                                });
                            });

                        ui.add_space(10.0);
                        // Winter & Language Settings card
                        egui::Frame::none()
                            .fill(Color32::from_rgb(22, 30, 51))
                            .stroke(Stroke::new(1.0_f32, Color32::from_rgb(35, 46, 74)))
                            .rounding(Rounding::same(10.0))
                            .inner_margin(egui::Margin::same(10.0))
                            .show(ui, |ui| {
                                ui.set_width((content_w - 20.0).max(260.0));
                                ui.label(
                                    RichText::new(i18n::tr("⚙ Настройки", "⚙ Settings"))
                                        .size(13.0)
                                        .strong()
                                        .color(Color32::from_rgb(226, 232, 240)),
                                );
                                ui.add_space(5.0);
                                self.render_lang_switcher(ctx, ui);
                                ui.add_space(5.0);
                                let mut snow_val = self.app_prefs.snow_enabled;
                                if ui
                                    .checkbox(
                                        &mut snow_val,
                                        RichText::new(i18n::tr("❄ Падающий снег", "❄ Falling snow"))
                                            .size(12.5)
                                            .color(Color32::from_rgb(226, 232, 240)),
                                    )
                                    .changed()
                                {
                                    self.app_prefs.snow_enabled = snow_val;
                                    storage::save_app_prefs(&self.app_prefs);
                                    self.snow.register_snow_toggle_tap();
                                }
                            });

                        ui.add_space(10.0);
                        // Privacy setting ("Watching now" status) temporarily hidden.
                        let _ = &mut toggle_hide_status;
                        // Current subscription badge
                        let tier_lbl = self.profile.tier_label();
                        let is_active = self.profile.is_premium_active();
                        let sub_info = if !is_active {
                            i18n::tr("Реклама включена перед началом серии", "Ads enabled before episodes").to_string()
                        } else if self.profile.permanent {
                            i18n::tr("Активна навсегда • без рекламы", "Active forever • ad-free").to_string()
                        } else if self.profile.expires_at_ms() == 0 {
                            i18n::tr("Подписка активна • без рекламы", "Subscription active • ad-free").to_string()
                        } else {
                            let date_str = format_unix_date(self.profile.expires_at_ms());
                            let days = self.profile.days_left().unwrap_or(0);
                            if i18n::is_en() { format!("Until {date_str} • {days} d. left • ad-free") } else { format!("До {date_str} • осталось {days} дн. • без рекламы") }
                        };
                        egui::Frame::none()
                            .fill(Color32::from_rgb(22, 30, 51))
                            .stroke(Stroke::new(
                                1.0,
                                if is_active {
                                    Color32::from_rgb(168, 85, 247)
                                } else {
                                    Color32::from_rgb(35, 46, 74)
                                },
                            ))
                            .rounding(Rounding::same(10.0))
                            .inner_margin(egui::Margin::same(10.0))
                            .show(ui, |ui| {
                                ui.set_width((content_w - 20.0).max(260.0));
                                ui.label(
                                    RichText::new(format!("{}: {}", i18n::tr("Тариф", "Plan"), i18n::t(tier_lbl)))
                                        .size(14.5)
                                        .strong()
                                        .color(if is_active {
                                            Color32::from_rgb(56, 189, 248)
                                        } else {
                                            Color32::from_rgb(226, 232, 240)
                                        }),
                                );
                                ui.label(
                                    RichText::new(sub_info)
                                        .size(12.0)
                                        .color(Color32::from_rgb(165, 180, 205)),
                                );
                            });

                        ui.add_space(10.0);
                        // v2.0.0 Stage 5: Premium Customization (Accent Theme + Animated Avatar Frame)
                        let accent_now = self.profile.effective_accent_theme().to_string();
                        let frame_now = self.profile.effective_avatar_frame().to_string();
                        egui::Frame::none()
                            .fill(Color32::from_rgb(22, 30, 51))
                            .stroke(Stroke::new(
                                1.0,
                                if is_active {
                                    self.accent_primary()
                                } else {
                                    Color32::from_rgb(35, 46, 74)
                                },
                            ))
                            .rounding(Rounding::same(10.0))
                            .inner_margin(egui::Margin::same(10.0))
                            .show(ui, |ui| {
                                ui.set_width((content_w - 20.0).max(260.0));
                                ui.horizontal(|ui| {
                                    ui.label(
                                        RichText::new(i18n::tr("🎨 Персонализация Premium", "🎨 Premium Personalization"))
                                            .size(13.5)
                                            .strong()
                                            .color(Color32::from_rgb(240, 246, 255)),
                                    );
                                    if !is_active {
                                        ui.add_space(6.0);
                                        ui.label(
                                            RichText::new(i18n::tr("🔒 Требуется Premium", "🔒 Premium Required"))
                                                .size(11.0)
                                                .color(Color32::from_rgb(245, 158, 11)),
                                        );
                                    }
                                });
                                ui.add_space(6.0);
                                ui.label(
                                    RichText::new(i18n::tr("Акцентный цвет интерфейса:", "Interface accent color:"))
                                        .size(11.5)
                                        .color(Color32::from_rgb(165, 180, 205)),
                                );
                                ui.add_space(4.0);
                                let theme_presets = [
                                    ("default", i18n::tr("Стандартный", "Default")),
                                    ("cyberpunk_pink", i18n::tr("Киберпанк", "Cyberpunk")),
                                    ("emerald", i18n::tr("Изумрудный", "Emerald")),
                                    ("gold", i18n::tr("Золотой", "Gold")),
                                ];
                                ui.horizontal_wrapped(|ui| {
                                    for (id, label) in theme_presets {
                                        let (p_col, _) = accent_theme_colors(id);
                                        let selected = accent_now == id;
                                        if ui
                                            .add_enabled(
                                                is_active && !self.profile_busy,
                                                egui::Button::new(
                                                    RichText::new(format!("● {label}"))
                                                        .size(11.5)
                                                        .strong()
                                                        .color(if selected {
                                                            Color32::WHITE
                                                        } else {
                                                            p_col
                                                        }),
                                                )
                                                .fill(if selected {
                                                    Color32::from_rgba_unmultiplied(
                                                        p_col.r(),
                                                        p_col.g(),
                                                        p_col.b(),
                                                        65,
                                                    )
                                                } else {
                                                    Color32::from_rgb(14, 20, 36)
                                                })
                                                .stroke(Stroke::new(
                                                    if selected { 1.6 } else { 1.0 },
                                                    p_col,
                                                ))
                                                .rounding(Rounding::same(8.0)),
                                            )
                                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                                            .clicked()
                                        {
                                            save_cosmetics = Some((id.to_string(), frame_now.clone()));
                                        }
                                    }
                                });

                                ui.add_space(8.0);
                                ui.label(
                                    RichText::new(i18n::tr("Анимированная градиентная рамка аватара (видна друзьям):", "Animated gradient avatar frame (visible to friends):"))
                                        .size(11.5)
                                        .color(Color32::from_rgb(165, 180, 205)),
                                );
                                ui.add_space(4.0);
                                let frame_presets = [
                                    ("none", i18n::tr("Без рамки", "No frame"), Color32::from_rgb(148, 163, 184)),
                                    ("neon_cyber", i18n::tr("Киберпанк", "Cyberpunk"), Color32::from_rgb(255, 46, 147)),
                                    ("emerald_pulse", i18n::tr("Изумруд", "Emerald"), Color32::from_rgb(16, 185, 129)),
                                    ("solar_gold", i18n::tr("Золото", "Gold"), Color32::from_rgb(251, 191, 36)),
                                    ("aurora", i18n::tr("Аврора", "Aurora"), Color32::from_rgb(168, 85, 247)),
                                ];
                                ui.horizontal_wrapped(|ui| {
                                    for (id, label, col) in frame_presets {
                                        let selected = frame_now == id;
                                        if ui
                                            .add_enabled(
                                                is_active && !self.profile_busy,
                                                egui::Button::new(
                                                    RichText::new(label)
                                                        .size(11.5)
                                                        .strong()
                                                        .color(if selected {
                                                            Color32::WHITE
                                                        } else {
                                                            col
                                                        }),
                                                )
                                                .fill(if selected {
                                                    Color32::from_rgba_unmultiplied(
                                                        col.r(),
                                                        col.g(),
                                                        col.b(),
                                                        60,
                                                    )
                                                } else {
                                                    Color32::from_rgb(14, 20, 36)
                                                })
                                                .stroke(Stroke::new(
                                                    if selected { 1.6 } else { 1.0 },
                                                    col,
                                                ))
                                                .rounding(Rounding::same(8.0)),
                                            )
                                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                                            .clicked()
                                        {
                                            save_cosmetics = Some((accent_now.clone(), id.to_string()));
                                        }
                                    }
                                });
                            });

                        ui.add_space(10.0);
                        ui.label(
                            RichText::new(i18n::tr("✦ Подписка Premium (без рекламы в плеере)", "✦ Premium Subscription (ad-free player)"))
                                .size(13.5)
                                .strong()
                                .color(Color32::from_rgb(236, 244, 255)),
                        );
                        ui.add_space(6.0);

                        // 4 plan cards (2x2 grid bound strictly to available_width) with smooth glow/border animation
                        let plans: [(&str, &str, &str, Option<&str>, Option<&str>); 4] = [
                            ("1m", i18n::tr("1 мес.", "1 mo"), "150 ₽ / 85 ★", None, None),
                            ("3m", i18n::tr("3 мес.", "3 mo"), "450 ₽ / 255 ★", None, None),
                            ("6m", i18n::tr("6 мес.", "6 mo"), "900 ₽ / 510 ★", None, None),
                            ("12m", i18n::tr("1 год", "1 yr"), "1 620 ₽ / 920 ★", Some("1 800 ₽"), Some("−10%")),
                        ];
                        let spacing = 8.0_f32;
                        let col_w = ((content_w - spacing) / 2.0).max(130.0);
                        let inner_w = (col_w - 20.0).max(110.0);

                        for row in 0..2 {
                            ui.horizontal(|ui| {
                                ui.spacing_mut().item_spacing.x = spacing;
                                for col in 0..2 {
                                    let idx = row * 2 + col;
                                    let (id, title, price, old_p, badge) = plans[idx];
                                    let selected = self.selected_plan == id;
                                    let sel_t = ctx.animate_bool_with_time(
                                        egui::Id::new(("plan_sel", id)),
                                        selected,
                                        0.18,
                                    );
                                    let hov_id = egui::Id::new(("plan_hov_state", id));
                                    let prev_hov = ctx.data(|d| d.get_temp::<bool>(hov_id).unwrap_or(false));
                                    let hov_t = ctx.animate_bool_with_time(
                                        egui::Id::new(("plan_hov", id)),
                                        prev_hov,
                                        0.14,
                                    );
                                    let glow = sel_t.max(hov_t * 0.45);
                                    if (sel_t > 0.0 && sel_t < 1.0) || (hov_t > 0.0 && hov_t < 1.0) {
                                        ctx.request_repaint();
                                    }

                                    let bg = lerp_color(
                                        Color32::from_rgb(20, 27, 46),
                                        Color32::from_rgb(26, 42, 74),
                                        glow,
                                    );
                                    let border = lerp_color(
                                        Color32::from_rgb(35, 46, 74),
                                        if selected {
                                            Color32::from_rgb(56, 189, 248)
                                        } else {
                                            Color32::from_rgb(168, 85, 247)
                                        },
                                        glow,
                                    );
                                    let stroke_w = 1.0 + 0.8 * sel_t + 0.3 * hov_t * (1.0 - sel_t);

                                    let resp = egui::Frame::none()
                                        .fill(bg)
                                        .stroke(Stroke::new(stroke_w, border))
                                        .rounding(Rounding::same(10.0))
                                        .inner_margin(egui::Margin::same(10.0))
                                        .show(ui, |ui| {
                                            ui.set_width(inner_w);
                                            ui.horizontal(|ui| {
                                                ui.label(
                                                    RichText::new(title)
                                                        .size(13.5)
                                                        .strong()
                                                        .color(Color32::from_rgb(240, 246, 255)),
                                                );
                                                if let Some(b) = badge {
                                                    egui::Frame::none()
                                                        .fill(Color32::from_rgb(236, 72, 153))
                                                        .rounding(Rounding::same(4.0))
                                                        .inner_margin(egui::Margin::symmetric(5.0, 1.0))
                                                        .show(ui, |ui| {
                                                            ui.label(
                                                                RichText::new(b)
                                                                    .size(10.5)
                                                                    .strong()
                                                                    .color(Color32::WHITE),
                                                            );
                                                        });
                                                }
                                            });
                                            ui.horizontal_wrapped(|ui| {
                                                ui.label(
                                                    RichText::new(price)
                                                        .size(12.5)
                                                        .strong()
                                                        .color(Color32::from_rgb(56, 189, 248)),
                                                );
                                                if let Some(op) = old_p {
                                                    ui.label(
                                                        RichText::new(op)
                                                            .size(11.0)
                                                            .strikethrough()
                                                            .color(Color32::from_rgb(130, 145, 170)),
                                                    );
                                                }
                                            });
                                        })
                                        .response
                                        .interact(egui::Sense::click())
                                        .on_hover_cursor(egui::CursorIcon::PointingHand);

                                    ctx.data_mut(|d| d.insert_temp(hov_id, resp.hovered()));
                                    if resp.clicked() {
                                        self.selected_plan = id.to_string();
                                    }
                                }
                            });
                            if row == 0 {
                                ui.add_space(spacing);
                            }
                        }

                        ui.add_space(10.0);
                        // Full-width action buttons so neither button clips horizontally
                        if ui
                            .add_enabled(
                                !self.profile_busy,
                                egui::Button::new(
                                    RichText::new(i18n::tr("✨ Оформить / Продлить в Telegram", "✨ Subscribe / Renew in Telegram"))
                                        .size(13.5)
                                        .strong()
                                        .color(Color32::from_rgb(11, 15, 25)),
                                )
                                .min_size(Vec2::new(content_w, 34.0))
                                .fill(Color32::from_rgb(56, 189, 248))
                                .rounding(Rounding::same(8.0)),
                            )
                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                            .clicked()
                        {
                            buy_plan = Some(self.selected_plan.clone());
                        }
                        ui.add_space(6.0);
                        if ui
                            .add_enabled(
                                !self.profile_busy,
                                egui::Button::new(
                                    RichText::new(i18n::tr("🔄 Проверить статус подписки", "🔄 Check subscription status"))
                                        .size(12.5)
                                        .color(Color32::from_rgb(200, 230, 255)),
                                )
                                .min_size(Vec2::new(content_w, 30.0))
                                .fill(Color32::from_rgb(22, 30, 51))
                                .stroke(Stroke::new(1.0, Color32::from_rgb(35, 46, 74)))
                                .rounding(Rounding::same(8.0)),
                            )
                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                            .clicked()
                        {
                            check_pay = true;
                        }

                        if let Some((msg, is_err)) = &self.profile_notice {
                            ui.add_space(6.0);
                            ui.label(
                                RichText::new(i18n::t(msg).into_owned()).size(12.0).color(if *is_err {
                                    Color32::from_rgb(248, 113, 113)
                                } else {
                                    Color32::from_rgb(120, 225, 165)
                                }),
                            );
                        }

                        // Promo code redemption card
                        ui.add_space(10.0);
                        egui::Frame::none()
                            .fill(Color32::from_rgb(20, 26, 46))
                            .stroke(Stroke::new(1.0_f32, Color32::from_rgb(168, 85, 247)))
                            .rounding(Rounding::same(10.0))
                            .inner_margin(egui::Margin::same(10.0))
                            .show(ui, |ui| {
                                let pr_w = (content_w - 20.0).max(260.0);
                                ui.set_width(pr_w);
                                ui.label(
                                    RichText::new(i18n::tr("🎟 Активировать промокод", "🎟 Redeem promo code"))
                                        .size(13.5)
                                        .strong()
                                        .color(Color32::from_rgb(232, 190, 255)),
                                );
                                ui.add_space(5.0);
                                ui.horizontal(|ui| {
                                    ui.add(
                                        egui::TextEdit::singleline(&mut self.promo_code_buf)
                                            .desired_width((pr_w - 118.0).max(120.0))
                                            .hint_text("LAINY-XXXX-XXXX"),
                                    );
                                    if ui
                                        .add_enabled(
                                            !self.promo_busy,
                                            egui::Button::new(
                                                RichText::new(i18n::tr("Активировать", "Redeem"))
                                                    .size(12.0)
                                                    .strong()
                                                    .color(Color32::WHITE),
                                            )
                                            .fill(Color32::from_rgb(138, 60, 215))
                                            .rounding(Rounding::same(7.0)),
                                        )
                                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                                        .clicked()
                                    {
                                        do_redeem_promo = true;
                                    }
                                });
                                if let Some((msg, is_err)) = &self.promo_notice {
                                    ui.add_space(4.0);
                                    ui.label(
                                        RichText::new(i18n::t(msg).into_owned()).size(11.5).color(if *is_err {
                                            Color32::from_rgb(248, 113, 113)
                                        } else {
                                            Color32::from_rgb(120, 225, 165)
                                        }),
                                    );
                                }
                            });

                        // Telegram new-episode notifications card
                        ui.add_space(10.0);
                        egui::Frame::none()
                            .fill(Color32::from_rgb(20, 26, 46))
                            .stroke(Stroke::new(1.0_f32, Color32::from_rgb(34, 211, 238)))
                            .rounding(Rounding::same(10.0))
                            .inner_margin(egui::Margin::same(10.0))
                            .show(ui, |ui| {
                                let tg_w = (content_w - 20.0).max(260.0);
                                ui.set_width(tg_w);
                                let mut notify_val = self.profile.notify_new_episodes;
                                if ui
                                    .checkbox(
                                        &mut notify_val,
                                        RichText::new(i18n::tr("🔔 Уведомлять в Telegram о новых сериях", "🔔 Notify in Telegram about new episodes"))
                                            .size(13.0)
                                            .strong()
                                            .color(Color32::from_rgb(230, 242, 255)),
                                    )
                                    .changed()
                                {
                                    let parsed_tg = self.tg_id_buf.trim().parse::<u64>().unwrap_or(self.profile.telegram_id);
                                    save_tg_notify = Some((notify_val, parsed_tg));
                                }
                                ui.add_space(4.0);
                                ui.horizontal(|ui| {
                                    ui.label(
                                        RichText::new("Telegram ID:")
                                            .size(11.5)
                                            .color(Color32::from_rgb(165, 180, 205)),
                                    );
                                    ui.add(
                                        egui::TextEdit::singleline(&mut self.tg_id_buf)
                                            .desired_width((tg_w - 175.0).max(90.0))
                                            .hint_text(i18n::tr("например, 7881379983", "e.g. 7881379983")),
                                    );
                                    if ui
                                        .add_enabled(
                                            !self.profile_busy,
                                            egui::Button::new(
                                                RichText::new(i18n::tr("Сохранить", "Save"))
                                                    .size(11.5)
                                                    .strong()
                                                    .color(Color32::from_rgb(11, 15, 25)),
                                            )
                                            .fill(Color32::from_rgb(34, 211, 238))
                                            .rounding(Rounding::same(7.0)),
                                        )
                                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                                        .clicked()
                                    {
                                        let parsed_tg = self.tg_id_buf.trim().parse::<u64>().unwrap_or(0);
                                        save_tg_notify = Some((self.profile.notify_new_episodes, parsed_tg));
                                    }
                                });
                            });

                        // Admin panel strictly for aleksandrlapoha53@gmail.com
                        if sess.email.trim().eq_ignore_ascii_case(firebase::ADMIN_EMAIL) {
                            ui.add_space(12.0);
                            egui::Frame::none()
                                .fill(Color32::from_rgb(24, 18, 42))
                                .stroke(Stroke::new(1.2, Color32::from_rgb(168, 85, 247)))
                                .rounding(Rounding::same(10.0))
                                .inner_margin(egui::Margin::same(10.0))
                                .show(ui, |ui| {
                                    let admin_w = (content_w - 20.0).max(260.0);
                                    ui.set_width(admin_w);
                                    ui.label(
                                        RichText::new(i18n::tr("👑 Админ-панель: Выдача подписки", "👑 Admin Panel: Grant Subscription"))
                                            .size(13.5)
                                            .strong()
                                            .color(Color32::from_rgb(232, 180, 255)),
                                    );
                                    ui.add_space(6.0);
                                    ui.horizontal(|ui| {
                                        ui.label("Email:");
                                        ui.add(
                                            egui::TextEdit::singleline(&mut self.admin_email_buf)
                                                .desired_width((admin_w - 60.0).max(150.0))
                                                .hint_text("user@example.com"),
                                        );
                                    });
                                    ui.add_space(5.0);
                                    let durs = [i18n::tr("30 дней", "30 days"), i18n::tr("90 дней", "90 days"), i18n::tr("180 дней", "180 days"), i18n::tr("365 дней", "365 days"), i18n::tr("Навсегда", "Forever")];
                                    ui.horizontal_wrapped(|ui| {
                                        for (i, d) in durs.iter().enumerate() {
                                            let sel = self.admin_duration_idx == i;
                                            if ui
                                                .selectable_label(sel, *d)
                                                .clicked()
                                            {
                                                self.admin_duration_idx = i;
                                            }
                                        }
                                    });
                                    ui.add_space(6.0);
                                    ui.horizontal_wrapped(|ui| {
                                        if ui
                                            .add_enabled(
                                                !self.admin_busy,
                                                egui::Button::new(
                                                    RichText::new(i18n::tr("Выдать тариф «Специальный»", "Grant \"Special\" plan"))
                                                        .color(Color32::WHITE),
                                                )
                                                .fill(Color32::from_rgb(138, 60, 215))
                                                .rounding(Rounding::same(7.0)),
                                            )
                                            .clicked()
                                        {
                                            admin_grant = true;
                                        }
                                        if ui
                                            .add_enabled(
                                                !self.admin_busy,
                                                egui::Button::new(
                                                    RichText::new(i18n::tr("Отозвать подписку", "Revoke subscription"))
                                                        .color(Color32::from_rgb(255, 180, 180)),
                                                )
                                                .fill(Color32::from_rgb(64, 24, 38))
                                                .stroke(Stroke::new(1.0, Color32::from_rgb(225, 100, 120)))
                                                .rounding(Rounding::same(7.0)),
                                            )
                                            .clicked()
                                        {
                                            admin_revoke = true;
                                        }
                                    });
                                    if let Some((msg, is_err)) = &self.admin_notice {
                                        ui.add_space(5.0);
                                        ui.label(
                                            RichText::new(i18n::t(msg).into_owned()).size(12.0).color(if *is_err {
                                                Color32::from_rgb(248, 113, 113)
                                            } else {
                                                Color32::from_rgb(120, 225, 165)
                                            }),
                                        );
                                    }
                                    ui.add_space(8.0);
                                    ui.separator();
                                    ui.add_space(6.0);
                                    ui.label(
                                        RichText::new(i18n::tr("🎟 Генератор промокодов", "🎟 Promo Code Generator"))
                                            .size(12.5)
                                            .strong()
                                            .color(Color32::from_rgb(232, 180, 255)),
                                    );
                                    ui.add_space(4.0);
                                    ui.horizontal(|ui| {
                                        ui.label(
                                            RichText::new(i18n::tr("Лимит активаций (1 = одноразовый, 0 = ∞):", "Max uses (1 = single-use, 0 = ∞):"))
                                                .size(11.5)
                                                .color(Color32::from_rgb(180, 195, 220)),
                                        );
                                        ui.add(
                                            egui::TextEdit::singleline(&mut self.admin_promo_max_uses_buf)
                                                .desired_width(60.0)
                                                .hint_text("1"),
                                        );
                                    });
                                    ui.add_space(4.0);
                                    ui.horizontal_wrapped(|ui| {
                                        for days in [7u64, 30, 90] {
                                            if ui
                                                .add_enabled(
                                                    !self.admin_busy,
                                                    egui::Button::new(
                                                        RichText::new(i18n::t(&format!("+ Промокод {days} дн.")).into_owned())
                                                            .size(11.5)
                                                            .color(Color32::from_rgb(220, 235, 255)),
                                                    )
                                                    .fill(Color32::from_rgb(36, 26, 64))
                                                    .stroke(Stroke::new(1.0_f32, Color32::from_rgb(168, 85, 247)))
                                                    .rounding(Rounding::same(7.0)),
                                                )
                                                .on_hover_cursor(egui::CursorIcon::PointingHand)
                                                .clicked()
                                            {
                                                admin_create_promo_days = Some(days);
                                            }
                                        }
                                    });
                                    if let Some(code) = &self.admin_generated_promo {
                                        ui.add_space(4.0);
                                        let mut ro = code.clone();
                                        ui.horizontal(|ui| {
                                            ui.add(
                                                egui::TextEdit::singleline(&mut ro)
                                                    .desired_width(170.0),
                                            );
                                            if ui.button(i18n::tr("📋 Копировать", "📋 Copy")).clicked() {
                                                ui.output_mut(|o| o.copied_text = code.clone());
                                            }
                                        });
                                    }
                                    ui.add_space(6.0);
                                    ui.horizontal(|ui| {
                                        ui.add(
                                            egui::TextEdit::singleline(&mut self.admin_delete_promo_buf)
                                                .desired_width(170.0)
                                                .hint_text("LAINY-XXXX-XXXX"),
                                        );
                                        if ui
                                            .add_enabled(
                                                !self.admin_busy,
                                                egui::Button::new(
                                                    RichText::new(i18n::tr("🗑 Удалить", "🗑 Delete"))
                                                        .size(11.5)
                                                        .color(Color32::from_rgb(252, 165, 165)),
                                                )
                                                .fill(Color32::from_rgb(48, 18, 28))
                                                .stroke(Stroke::new(1.0_f32, Color32::from_rgb(220, 38, 38)))
                                                .rounding(Rounding::same(7.0)),
                                            )
                                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                                            .clicked()
                                        {
                                            admin_delete_promo = true;
                                        }
                                    });
                                });
                        }

                        // Shikimori OAuth2 two-way progress sync card
                        ui.add_space(10.0);
                        egui::Frame::none()
                            .fill(Color32::from_rgb(20, 26, 46))
                            .stroke(Stroke::new(
                                1.0,
                                if self.shikimori_oauth.is_connected() {
                                    Color32::from_rgb(74, 222, 128)
                                } else {
                                    Color32::from_rgb(56, 189, 248)
                                },
                            ))
                            .rounding(Rounding::same(10.0))
                            .inner_margin(egui::Margin::same(10.0))
                            .show(ui, |ui| {
                                let sh_w = (content_w - 20.0).max(260.0);
                                ui.set_width(sh_w);
                                ui.label(
                                    RichText::new(i18n::tr("🌸 Синхронизация со Shikimori (OAuth2)", "🌸 Shikimori Sync (OAuth2)"))
                                        .size(13.5)
                                        .strong()
                                        .color(Color32::from_rgb(230, 242, 255)),
                                );
                                ui.add_space(4.0);
                                ui.label(
                                    RichText::new(
                                        i18n::tr("При +1 серии, смене статуса или завершении серии прогресс автоматически отправляется в Shikimori (user_rates).", "On +1 episode, status change, or episode completion, progress is automatically sent to Shikimori (user_rates)."),
                                    )
                                    .size(11.5)
                                    .color(Color32::from_rgb(148, 163, 184)),
                                );
                                ui.add_space(6.0);

                                if self.shikimori_oauth.is_connected() {
                                    ui.label(
                                        RichText::new(if i18n::is_en() {
                                            format!(
                                                "✓ Connected: {} (ID: {})",
                                                self.shikimori_oauth.nickname,
                                                self.shikimori_oauth.user_id
                                            )
                                        } else {
                                            format!(
                                                "✓ Подключено: {} (ID: {})",
                                                self.shikimori_oauth.nickname,
                                                self.shikimori_oauth.user_id
                                            )
                                        })
                                        .size(12.5)
                                        .strong()
                                        .color(Color32::from_rgb(74, 222, 128)),
                                    );
                                    ui.add_space(6.0);
                                    ui.horizontal_wrapped(|ui| {
                                        if ui
                                            .add_enabled(
                                                !self.shiki_oauth_busy,
                                                egui::Button::new(
                                                    RichText::new(i18n::tr("🔄 Обновить токен", "🔄 Refresh token"))
                                                        .size(12.0)
                                                        .color(Color32::from_rgb(200, 230, 255)),
                                                )
                                                .fill(Color32::from_rgb(24, 34, 58))
                                                .stroke(Stroke::new(1.0, Color32::from_rgb(44, 70, 108)))
                                                .rounding(Rounding::same(7.0)),
                                            )
                                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                                            .clicked()
                                        {
                                            shiki_refresh = true;
                                        }
                                        if ui
                                            .add_enabled(
                                                !self.shiki_oauth_busy,
                                                egui::Button::new(
                                                    RichText::new(i18n::tr("Отвязать Shikimori", "Disconnect Shikimori"))
                                                        .size(12.0)
                                                        .color(Color32::from_rgb(255, 180, 180)),
                                                )
                                                .fill(Color32::from_rgb(64, 24, 38))
                                                .stroke(Stroke::new(1.0, Color32::from_rgb(225, 100, 120)))
                                                .rounding(Rounding::same(7.0)),
                                            )
                                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                                            .clicked()
                                        {
                                            shiki_disconnect = true;
                                        }
                                    });
                                } else {
                                    ui.horizontal(|ui| {
                                        ui.label(
                                            RichText::new("Client ID:")
                                                .size(11.5)
                                                .color(Color32::from_rgb(175, 190, 215)),
                                        );
                                        ui.add(
                                            egui::TextEdit::singleline(&mut self.shiki_client_id_buf)
                                                .desired_width((sh_w - 86.0).max(140.0))
                                                .hint_text("OAuth Client ID"),
                                        );
                                    });
                                    ui.add_space(4.0);
                                    ui.horizontal(|ui| {
                                        ui.label(
                                            RichText::new("Secret:")
                                                .size(11.5)
                                                .color(Color32::from_rgb(175, 190, 215)),
                                        );
                                        ui.add(
                                            egui::TextEdit::singleline(&mut self.shiki_client_secret_buf)
                                                .password(true)
                                                .desired_width((sh_w - 86.0).max(140.0))
                                                .hint_text("OAuth Client Secret"),
                                        );
                                    });
                                    ui.add_space(6.0);
                                    if ui
                                        .add_enabled(
                                            !self.shiki_oauth_busy,
                                            egui::Button::new(
                                                RichText::new(i18n::tr("1. Открыть авторизацию Shikimori", "1. Open Shikimori authorization"))
                                                    .size(12.0)
                                                    .strong()
                                                    .color(Color32::from_rgb(11, 15, 25)),
                                            )
                                            .min_size(Vec2::new(sh_w, 28.0))
                                            .fill(Color32::from_rgb(56, 189, 248))
                                            .rounding(Rounding::same(7.0)),
                                        )
                                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                                        .clicked()
                                    {
                                        shiki_open_auth = true;
                                    }
                                    ui.add_space(6.0);
                                    ui.horizontal(|ui| {
                                        ui.add(
                                            egui::TextEdit::singleline(&mut self.shiki_code_buf)
                                                .desired_width((sh_w - 118.0).max(120.0))
                                                .hint_text(i18n::tr("Код авторизации OAuth", "OAuth authorization code")),
                                        );
                                        if ui
                                            .add_enabled(
                                                !self.shiki_oauth_busy,
                                                egui::Button::new(
                                                    RichText::new(i18n::tr("2. Подключить", "2. Connect"))
                                                        .size(12.0)
                                                        .strong()
                                                        .color(Color32::WHITE),
                                                )
                                                .fill(Color32::from_rgb(138, 60, 215))
                                                .rounding(Rounding::same(7.0)),
                                            )
                                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                                            .clicked()
                                        {
                                            shiki_connect = true;
                                        }
                                    });
                                }

                                if let Some((msg, is_err)) = &self.shiki_oauth_notice {
                                    ui.add_space(5.0);
                                    ui.label(
                                        RichText::new(i18n::t(msg).into_owned()).size(11.5).color(if *is_err {
                                            Color32::from_rgb(248, 113, 113)
                                        } else {
                                            Color32::from_rgb(120, 225, 165)
                                        }),
                                    );
                                }
                            });

                        ui.add_space(10.0);
                        ui.separator();
                        ui.add_space(6.0);
                        ui.horizontal(|ui| {
                            if ui.button(i18n::tr("☁ Настройки синхронизации", "☁ Sync settings")).clicked() {
                                open_cloud = true;
                            }
                            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                                if ui
                                    .add(
                                        egui::Button::new(
                                            RichText::new(i18n::tr("🔒 Политика конфиденциальности", "🔒 Privacy Policy"))
                                                .size(12.0)
                                                .color(Color32::from_rgb(56, 189, 248)),
                                        )
                                        .frame(false),
                                    )
                                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                                    .clicked()
                                {
                                    open_in_browser(PRIVACY_POLICY_URL);
                                }
                            });
                        });
                        ui.add_space(10.0);
                        if unified_action_button(
                            ui,
                            i18n::tr("Выйти из аккаунта", "Sign Out"),
                            UnifiedButtonStyle::Danger,
                            !self.delete_account_busy,
                            true,
                        )
                        .clicked()
                        {
                            do_logout = true;
                        }
                        ui.add_space(6.0);
                        if ui
                            .add_sized(
                                [ui.available_width(), 36.0],
                                egui::Button::new(
                                    RichText::new(i18n::tr("🗑 Удалить аккаунт", "🗑 Delete Account"))
                                        .size(13.0)
                                        .strong()
                                        .color(Color32::from_rgb(252, 165, 165)),
                                )
                                .fill(Color32::from_rgb(30, 15, 22))
                                .stroke(Stroke::new(1.0, Color32::from_rgb(127, 29, 29)))
                                .rounding(Rounding::same(12.0)),
                            )
                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                            .clicked()
                        {
                            self.show_delete_account_confirm = true;
                        }
                    });
            });

        self.show_profile_window = open;
        if save_nick {
            let n = self.profile_nick_buf.trim().to_string();
            self.save_profile_async(ctx, Some(n), None);
        }
        if let Some(hide) = toggle_hide_status {
            self.save_hide_watching_status_async(ctx, hide);
        }
        if pick_avatar {
            if let Some(path) = rfd::FileDialog::new()
                .add_filter(i18n::tr("Изображения", "Images"), &["png", "jpg", "jpeg", "webp"])
                .pick_file()
            {
                match encode_avatar_256_jpeg(&path) {
                    Ok((jpeg_bytes, b64)) => {
                        let _ = std::fs::write(firebase::avatar_cache_path(), &jpeg_bytes);
                        self.save_profile_async(ctx, None, Some(b64));
                    }
                    Err(err) => {
                        self.profile_notice = Some((err, true));
                    }
                }
            }
        }
        if let Some(plan) = buy_plan {
            self.start_payment_async(ctx, &plan);
        }
        if check_pay {
            self.profile_busy = true;
            self.refresh_profile_async(ctx);
        }
        if admin_grant {
            self.admin_subscription_async(ctx, true);
        }
        if admin_revoke {
            self.admin_subscription_async(ctx, false);
        }
        if let Some((notify, tg_id)) = save_tg_notify {
            self.save_telegram_notify_async(ctx, notify, tg_id);
        }
        if let Some((theme_id, frame_id)) = save_cosmetics {
            self.save_premium_cosmetics_async(ctx, theme_id, frame_id);
        }
        if do_redeem_promo {
            self.redeem_promo_async(ctx);
        }
        if let Some(days) = admin_create_promo_days {
            self.admin_create_promo_async(ctx, days);
        }
        if admin_delete_promo {
            self.admin_delete_promo_async(ctx);
        }
        if shiki_open_auth {
            let cid = self.shiki_client_id_buf.trim().to_string();
            if cid.is_empty() {
                self.shiki_oauth_notice = Some((
                    "Введите Client ID приложения Shikimori (redirect_uri: urn:ietf:wg:oauth:2.0:oob).".to_string(),
                    true,
                ));
            } else {
                self.shikimori_oauth.client_id = cid.clone();
                self.shikimori_oauth.client_secret = self.shiki_client_secret_buf.trim().to_string();
                let _ = storage::save_shikimori_oauth(&self.shikimori_oauth);
                let url = api::build_shikimori_oauth_authorize_url(
                    &cid,
                    self.shikimori_oauth.effective_redirect_uri(),
                );
                open_in_browser(&url);
                self.shiki_oauth_notice = Some((
                    "Скопируйте код со страницы Shikimori и вставьте его в поле ниже.".to_string(),
                    false,
                ));
            }
        }
        if shiki_connect {
            self.connect_shikimori_oauth_async(ctx);
        }
        if shiki_refresh {
            self.refresh_shikimori_oauth_async(ctx);
        }
        if shiki_disconnect {
            storage::clear_shikimori_oauth();
            self.shikimori_oauth = storage::load_shikimori_oauth();
            self.shiki_code_buf.clear();
            self.shiki_oauth_notice = Some(("Аккаунт Shikimori отвязан".to_string(), false));
        }
        if open_cloud {
            self.show_profile_window = false;
            self.show_auth_window = true;
        }
        if do_logout {
            firebase::clear_session();
            firebase::clear_profile_cache();
            self.session = None;
            self.admin_2fa_token = None;
            self.two_fa_checking_device = false;
            self.pending_2fa_login = None;
            self.pending_admin_grant = None;
            self.show_2fa_modal = false;
            self.profile = firebase::ProfileData::default();
            self.profile_loaded = true;
            self.avatar_tex = None;
            self.show_profile_window = false;
            self.payment_poll_until = None;
            self.player_sources_dirty = true;
        }
    }

    fn render_friends_modal(&mut self, ctx: &egui::Context) {
        let (alpha, dy) = modal_anim(ctx, "modal_friends", self.show_friends_window);
        if !self.show_friends_window {
            return;
        }
        if self.session.is_none() {
            self.show_friends_window = false;
            self.show_auth_window = true;
            return;
        }

        let mut open = self.show_friends_window;
        let mut do_search = false;
        let mut do_refresh = false;
        let mut action_send: Option<String> = None;
        let mut action_accept: Option<String> = None;
        let mut action_remove: Option<String> = None;
        let mut open_friend_list: Option<String> = None;
        let mut close_friend_list = false;
        let mut open_chat_uid: Option<String> = None;
        let mut close_chat = false;
        let mut do_send_chat: Option<String> = None;
        let mut do_refresh_chat: Option<String> = None;
        let mut add_planned_item: Option<firebase::FriendWatchingItem> = None;
        let mut open_anime_ep: Option<(AnimeRelease, Option<u32>)> = None;

        let win_w = (ctx.screen_rect().width() - 32.0).clamp(380.0, 560.0);
        let friends_snapshot = self.friends_list.clone();
        let search_snapshot = self.friends_search_results.clone();
        let selected_uid = self.selected_friend_uid.clone();
        let chat_uid_opt = self.chat_friend_uid.clone();
        let my_uid_chat = self
            .session
            .as_ref()
            .map(|s| s.user_id.clone())
            .unwrap_or_default();
        let my_watched_snapshot = self.watched.clone();

        egui::Window::new(i18n::tr("👥 Друзья и активность", "👥 Friends"))
            .open(&mut open)
            .collapsible(false)
            .resizable(false)
            .min_width(win_w)
            .max_width(win_w)
            .anchor(egui::Align2::CENTER_CENTER, [0.0, dy])
            .frame(
                egui::Frame::window(&ctx.style())
                    .fill(scale_alpha(Color32::from_rgb(15, 20, 34), alpha))
                    .stroke(Stroke::new(1.2, scale_alpha(Color32::from_rgb(34, 211, 238), alpha)))
                    .rounding(Rounding::same(14.0))
                    .inner_margin(egui::Margin::same(14.0)),
            )
            .show(ctx, |ui| {
                ui.set_opacity(alpha);
                let content_w = ui.available_width().max(320.0);

                // If chatting with a specific accepted friend
                if let Some(cuid) = &chat_uid_opt {
                    let friend_name = friends_snapshot
                        .iter()
                        .find(|f| &f.uid == cuid)
                        .map(|f| f.display_name().to_string())
                        .unwrap_or_else(|| "Друг".to_string());
                    ui.horizontal(|ui| {
                        if ui
                            .add(
                                egui::Button::new(
                                    RichText::new(i18n::tr("← К друзьям", "← Back to friends"))
                                        .size(12.5)
                                        .color(Color32::from_rgb(215, 226, 244)),
                                )
                                .fill(Color32::from_rgb(20, 26, 43))
                                .stroke(Stroke::new(1.0_f32, Color32::from_rgb(38, 50, 80)))
                                .rounding(Rounding::same(999.0)),
                            )
                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                            .clicked()
                        {
                            close_chat = true;
                        }
                        ui.add_space(6.0);
                        ui.label(
                            RichText::new(format!("💬 {friend_name}"))
                                .size(15.0)
                                .strong()
                                .color(Color32::from_rgb(240, 246, 255)),
                        );
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            if ui
                                .add_enabled(
                                    !self.chat_busy,
                                    egui::Button::new(
                                        RichText::new("↻")
                                            .size(13.0)
                                            .color(Color32::from_rgb(34, 211, 238)),
                                    )
                                    .fill(Color32::from_rgb(20, 26, 43))
                                    .stroke(Stroke::new(1.0_f32, Color32::from_rgb(34, 211, 238)))
                                    .rounding(Rounding::same(999.0)),
                                )
                                .on_hover_cursor(egui::CursorIcon::PointingHand)
                                .clicked()
                            {
                                do_refresh_chat = Some(cuid.clone());
                            }
                        });
                    });
                    if let Some(ref err) = self.chat_error {
                        ui.add_space(4.0);
                        ui.label(
                            RichText::new(i18n::t(err).into_owned())
                                .size(11.5)
                                .color(Color32::from_rgb(248, 113, 113)),
                        );
                    }
                    ui.add_space(8.0);
                    let chat_h = (ctx.screen_rect().height() - 250.0).clamp(240.0, 420.0);
                    egui::ScrollArea::vertical()
                        .id_salt(("friend_chat_scroll", cuid))
                        .max_height(chat_h)
                        .stick_to_bottom(true)
                        .auto_shrink([false, false])
                        .show(ui, |ui| {
                            if self.chat_messages.is_empty() {
                                ui.label(
                                    RichText::new(if self.chat_busy {
                                        i18n::tr("Загрузка сообщений...", "Loading messages...")
                                    } else {
                                        i18n::tr("Сообщений пока нет. Напишите первым!", "No messages yet. Say hi first!")
                                    })
                                    .size(12.0)
                                    .color(Color32::from_rgb(148, 163, 184)),
                                );
                            } else {
                                for m in &self.chat_messages {
                                    let is_mine = !my_uid_chat.is_empty() && m.sender_uid == my_uid_chat;
                                    let align = if is_mine {
                                        egui::Align::Max
                                    } else {
                                        egui::Align::Min
                                    };
                                    ui.with_layout(egui::Layout::top_down(align), |ui| {
                                        let bg = if is_mine {
                                            Color32::from_rgb(16, 62, 84)
                                        } else {
                                            Color32::from_rgb(22, 30, 50)
                                        };
                                        let stroke = if is_mine {
                                            Color32::from_rgb(34, 211, 238)
                                        } else {
                                            Color32::from_rgb(48, 62, 92)
                                        };
                                        egui::Frame::none()
                                            .fill(bg)
                                            .stroke(Stroke::new(1.0_f32, stroke))
                                            .rounding(Rounding::same(10.0))
                                            .inner_margin(egui::Margin::symmetric(10.0, 6.0))
                                            .show(ui, |ui| {
                                                ui.set_max_width((content_w * 0.78).max(180.0));
                                                ui.add(
                                                    egui::Label::new(
                                                        RichText::new(&m.text)
                                                            .size(12.5)
                                                            .color(Color32::from_rgb(240, 246, 255)),
                                                    )
                                                    .wrap(),
                                                );
                                                if m.created_at > 0 {
                                                    let secs = m.created_at / 1000;
                                                    let hh = (secs / 3600) % 24;
                                                    let mm = (secs / 60) % 60;
                                                    ui.label(
                                                        RichText::new(format!("{hh:02}:{mm:02}"))
                                                            .size(10.0)
                                                            .color(Color32::from_rgb(148, 163, 184)),
                                                    );
                                                }
                                            });
                                    });
                                    ui.add_space(4.0);
                                }
                            }
                        });
                    ui.add_space(8.0);
                    ui.horizontal(|ui| {
                        let in_w = (content_w - 110.0).max(140.0);
                        let resp = ui.add(
                            egui::TextEdit::singleline(&mut self.chat_input_buf)
                                .desired_width(in_w)
                                .hint_text(i18n::tr("Напишите сообщение...", "Write a message...")),
                        );
                        if resp.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter)) {
                            do_send_chat = Some(cuid.clone());
                        }
                        if ui
                            .add_enabled(
                                !self.chat_busy && !self.chat_input_buf.trim().is_empty(),
                                egui::Button::new(
                                    RichText::new(i18n::tr("Отправить", "Send"))
                                        .size(12.0)
                                        .strong()
                                        .color(Color32::from_rgb(11, 14, 23)),
                                )
                                .fill(Color32::from_rgb(34, 211, 238))
                                .rounding(Rounding::same(999.0)),
                            )
                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                            .clicked()
                        {
                            do_send_chat = Some(cuid.clone());
                        }
                    });
                    return;
                }

                // If viewing a specific friend's profile (Watching list + Common anime compatibility)
                if let Some(fuid) = &selected_uid {
                    if let Some(friend) = friends_snapshot.iter().find(|f| &f.uid == fuid) {
                        ui.horizontal(|ui| {
                            if ui
                                .add(
                                    egui::Button::new(
                                        RichText::new(i18n::tr("← К друзьям", "← Back to friends"))
                                            .size(12.5)
                                            .color(Color32::from_rgb(215, 226, 244)),
                                    )
                                    .fill(Color32::from_rgb(20, 26, 43))
                                    .stroke(Stroke::new(1.0_f32, Color32::from_rgb(38, 50, 80)))
                                    .rounding(Rounding::same(999.0)),
                                )
                                .on_hover_cursor(egui::CursorIcon::PointingHand)
                                .clicked()
                            {
                                close_friend_list = true;
                            }
                            ui.add_space(6.0);
                            let crown = if friend.is_premium { " 👑" } else { "" };
                            ui.label(
                                RichText::new(format!("{}{}", friend.display_name(), crown))
                                    .size(15.0)
                                    .strong()
                                    .color(Color32::from_rgb(240, 246, 255)),
                            );
                        });
                        ui.add_space(8.0);

                        // Compute shared anime & taste match percentage
                        let mut common_items: Vec<(WatchedEntry, WatchedEntry)> = Vec::new();
                        for fe in &friend.all_entries {
                            let f_key = storage::normalize_title_key(&fe.title);
                            let f_sh = fe.shikimori_id.filter(|&id| id > 0);
                            if let Some(me) = my_watched_snapshot.iter().find(|m| {
                                (f_sh.is_some() && m.shikimori_id == f_sh)
                                    || (!f_key.is_empty()
                                        && storage::normalize_title_key(&m.title) == f_key)
                            }) {
                                common_items.push((me.clone(), fe.clone()));
                            }
                        }
                        let union_count = (my_watched_snapshot.len() + friend.all_entries.len())
                            .saturating_sub(common_items.len());
                        let compat_pct = if union_count > 0 {
                            ((common_items.len() as f32 / union_count as f32) * 100.0).round()
                                as u32
                        } else {
                            0
                        };

                        ui.horizontal(|ui| {
                            let tab0_sel = self.friend_detail_tab == 0;
                            if ui
                                .add(
                                    egui::Button::new(
                                        RichText::new(if i18n::is_en() {
                                            format!("▶ Watching ({})", friend.watching_list.len())
                                        } else {
                                            format!("▶ Смотрю ({})", friend.watching_list.len())
                                        })
                                        .size(12.0)
                                        .strong()
                                        .color(if tab0_sel {
                                            Color32::from_rgb(11, 15, 25)
                                        } else {
                                            Color32::from_rgb(200, 218, 244)
                                        }),
                                    )
                                    .fill(if tab0_sel {
                                        Color32::from_rgb(34, 211, 238)
                                    } else {
                                        Color32::from_rgb(20, 26, 43)
                                    })
                                    .rounding(Rounding::same(999.0)),
                                )
                                .on_hover_cursor(egui::CursorIcon::PointingHand)
                                .clicked()
                            {
                                self.friend_detail_tab = 0;
                            }
                            let tab1_sel = self.friend_detail_tab == 1;
                            if ui
                                .add(
                                    egui::Button::new(
                                        RichText::new(if i18n::is_en() {
                                            format!("✦ Shared anime ({})", common_items.len())
                                        } else {
                                            format!("✦ Общие аниме ({})", common_items.len())
                                        })
                                        .size(12.0)
                                        .strong()
                                        .color(if tab1_sel {
                                            Color32::from_rgb(11, 15, 25)
                                        } else {
                                            Color32::from_rgb(220, 195, 255)
                                        }),
                                    )
                                    .fill(if tab1_sel {
                                        Color32::from_rgb(168, 85, 247)
                                    } else {
                                        Color32::from_rgb(20, 26, 43)
                                    })
                                    .rounding(Rounding::same(999.0)),
                                )
                                .on_hover_cursor(egui::CursorIcon::PointingHand)
                                .clicked()
                            {
                                self.friend_detail_tab = 1;
                            }
                        });
                        ui.add_space(8.0);

                        egui::ScrollArea::vertical()
                            .max_height((ctx.screen_rect().height() - 190.0).clamp(280.0, 480.0))
                            .auto_shrink([false, false])
                            .show(ui, |ui| {
                                if self.friend_detail_tab == 1 {
                                    egui::Frame::none()
                                        .fill(Color32::from_rgb(24, 18, 44))
                                        .stroke(Stroke::new(1.0_f32, Color32::from_rgb(168, 85, 247)))
                                        .rounding(Rounding::same(10.0))
                                        .inner_margin(egui::Margin::same(10.0))
                                        .show(ui, |ui| {
                                            ui.set_width((content_w - 24.0).max(260.0));
                                            ui.label(
                                                RichText::new(if i18n::is_en() {
                                                    format!(
                                                        "✦ Taste match: {compat_pct}% • Shared titles: {}",
                                                        common_items.len()
                                                    )
                                                } else {
                                                    format!(
                                                        "✦ Совпадение вкусов: {compat_pct}% • Общих тайтлов: {}",
                                                        common_items.len()
                                                    )
                                                })
                                                .size(13.5)
                                                .strong()
                                                .color(Color32::from_rgb(232, 190, 255)),
                                            );
                                            ui.label(
                                                RichText::new(if i18n::is_en() {
                                                    format!(
                                                        "In your list: {} • Friend's: {}",
                                                        my_watched_snapshot.len(),
                                                        friend.all_entries.len()
                                                    )
                                                } else {
                                                    format!(
                                                        "В вашем списке: {} • У друга: {}",
                                                        my_watched_snapshot.len(),
                                                        friend.all_entries.len()
                                                    )
                                                })
                                                .size(11.5)
                                                .color(Color32::from_rgb(156, 170, 196)),
                                            );
                                        });
                                    ui.add_space(8.0);

                                    if common_items.is_empty() {
                                        ui.label(
                                            RichText::new(i18n::tr("Общих аниме пока не найдено.", "No shared anime found yet."))
                                                .size(13.0)
                                                .color(Color32::from_rgb(148, 163, 184)),
                                        );
                                    } else {
                                        for (me, fe) in &common_items {
                                            egui::Frame::none()
                                                .fill(Color32::from_rgb(20, 26, 43))
                                                .stroke(Stroke::new(1.0_f32, Color32::from_rgb(38, 50, 80)))
                                                .rounding(Rounding::same(10.0))
                                                .inner_margin(egui::Margin::same(9.0))
                                                .show(ui, |ui| {
                                                    ui.set_width((content_w - 24.0).max(260.0));
                                                    ui.horizontal(|ui| {
                                                        ui.vertical(|ui| {
                                                            ui.label(
                                                                RichText::new(&me.title)
                                                                    .size(13.0)
                                                                    .strong()
                                                                    .color(Color32::from_rgb(240, 246, 255)),
                                                            );
                                                            let my_r = me
                                                                .rating
                                                                .map(|r| format!("★ {r}"))
                                                                .unwrap_or_else(|| "—".to_string());
                                                            let fr_r = fe
                                                                .rating
                                                                .map(|r| format!("★ {r}"))
                                                                .unwrap_or_else(|| "—".to_string());
                                                            ui.horizontal(|ui| {
                                                                ui.label(
                                                                    RichText::new(if i18n::is_en() { format!("You: {my_r}") } else { format!("Вы: {my_r}") })
                                                                        .size(11.5)
                                                                        .color(Color32::from_rgb(56, 189, 248)),
                                                                );
                                                                ui.label(
                                                                    RichText::new("•")
                                                                        .size(11.5)
                                                                        .color(Color32::from_rgb(100, 116, 139)),
                                                                );
                                                                ui.label(
                                                                    RichText::new(format!(
                                                                        "{}: {fr_r}",
                                                                        friend.display_name()
                                                                    ))
                                                                    .size(11.5)
                                                                    .color(Color32::from_rgb(250, 204, 21)),
                                                                );
                                                            });
                                                        });
                                                        ui.with_layout(
                                                            egui::Layout::right_to_left(egui::Align::Center),
                                                            |ui| {
                                                                if ui
                                                                    .add(
                                                                        egui::Button::new(
                                                                            RichText::new(i18n::tr("Открыть", "Open"))
                                                                                .size(11.5)
                                                                                .strong()
                                                                                .color(Color32::from_rgb(11, 15, 25)),
                                                                        )
                                                                        .fill(Color32::from_rgb(34, 211, 238))
                                                                        .rounding(Rounding::same(999.0)),
                                                                    )
                                                                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                                                                    .clicked()
                                                                {
                                                                    open_anime_ep = Some((AnimeRelease::from(me), None));
                                                                }
                                                            },
                                                        );
                                                    });
                                                });
                                            ui.add_space(6.0);
                                        }
                                    }
                                } else if friend.watching_list.is_empty() {
                                    ui.label(
                                        RichText::new(i18n::tr("У друга пока нет тайтлов во вкладке «Смотрю».", "Your friend has no titles in Watching yet."))
                                            .size(13.0)
                                            .color(Color32::from_rgb(148, 163, 184)),
                                    );
                                } else {
                                    for item in &friend.watching_list {
                                        egui::Frame::none()
                                            .fill(Color32::from_rgb(20, 26, 43))
                                            .stroke(Stroke::new(1.0, Color32::from_rgb(38, 50, 80)))
                                            .rounding(Rounding::same(12.0))
                                            .inner_margin(egui::Margin::same(10.0))
                                            .show(ui, |ui| {
                                                ui.set_width((content_w - 24.0).max(260.0));
                                                ui.horizontal(|ui| {
                                                    let psize = Vec2::new(42.0, 60.0);
                                                    if !item.poster_url.is_empty() {
                                                        let sh = (item.shikimori_id > 0).then_some(item.shikimori_id);
                                                        match self.get_or_load_poster(
                                                            ctx,
                                                            &item.poster_url,
                                                            sh,
                                                            true,
                                                            Some(&item.title),
                                                            None,
                                                            None,
                                                            None,
                                                        ) {
                                                            ImageState::Loaded(tex) => {
                                                                ui.add(
                                                                    egui::Image::new(tex)
                                                                        .fit_to_exact_size(psize)
                                                                        .rounding(Rounding::same(8.0)),
                                                                );
                                                            }
                                                            _ => {
                                                                render_poster_placeholder(ui, psize, &item.title, 8.0);
                                                            }
                                                        }
                                                    } else {
                                                        render_poster_placeholder(ui, psize, &item.title, 8.0);
                                                    }
                                                    ui.add_space(8.0);
                                                    ui.vertical(|ui| {
                                                        ui.label(
                                                            RichText::new(&item.title)
                                                                .size(13.5)
                                                                .strong()
                                                                .color(Color32::from_rgb(240, 246, 255)),
                                                        );
                                                        let ep_lbl = if item.episodes_total > 0 {
                                                            if i18n::is_en() { format!("Ep {} / {}", item.current_episode, item.episodes_total) } else { format!("Серия {} / {}", item.current_episode, item.episodes_total) }
                                                        } else {
                                                            if i18n::is_en() { format!("Ep {}", item.current_episode) } else { format!("Серия {}", item.current_episode) }
                                                        };
                                                        ui.label(
                                                            RichText::new(ep_lbl)
                                                                .size(12.0)
                                                                .color(Color32::from_rgb(34, 211, 238)),
                                                        );
                                                        ui.add_space(4.0);
                                                        if ui
                                                            .add(
                                                                egui::Button::new(
                                                                    RichText::new(i18n::tr("+ В планах", "+ Planned"))
                                                                        .size(11.5)
                                                                        .strong()
                                                                        .color(Color32::from_rgb(15, 20, 34)),
                                                                )
                                                                .fill(Color32::from_rgb(34, 211, 238))
                                                                .rounding(Rounding::same(999.0)),
                                                            )
                                                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                                                            .clicked()
                                                        {
                                                            add_planned_item = Some(item.clone());
                                                        }
                                                    });
                                                });
                                            });
                                        ui.add_space(6.0);
                                    }
                                }
                            });
                        return;
                    } else {
                        close_friend_list = true;
                    }
                }

                // Own 8-digit friend code badge
                egui::Frame::none()
                    .fill(Color32::from_rgb(18, 28, 46))
                    .stroke(Stroke::new(1.0_f32, Color32::from_rgb(34, 211, 238)))
                    .rounding(Rounding::same(10.0))
                    .inner_margin(egui::Margin::symmetric(10.0, 6.0))
                    .show(ui, |ui| {
                        ui.horizontal(|ui| {
                            let my_fc = if firebase::is_valid_friend_code(&self.profile.friend_code) {
                                self.profile.friend_code.clone()
                            } else {
                                "—".to_string()
                            };
                            ui.label(
                                RichText::new(format!(
                                    "{}: {my_fc}",
                                    i18n::tr("Ваш код друга", "Your friend code")
                                ))
                                    .size(12.5)
                                    .strong()
                                    .color(Color32::from_rgb(34, 211, 238)),
                            );
                            if firebase::is_valid_friend_code(&self.profile.friend_code)
                                && ui
                                    .small_button(i18n::tr("📋 Копировать", "📋 Copy"))
                                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                                    .clicked()
                            {
                                ctx.copy_text(self.profile.friend_code.clone());
                                self.toast = Some((
                                    i18n::tr("Код друга скопирован", "Friend code copied").to_string(),
                                    Instant::now() + Duration::from_secs(3),
                                ));
                            }
                        });
                    });
                ui.add_space(6.0);

                // Top search bar + refresh button
                ui.horizontal(|ui| {
                    let search_w = (content_w - 135.0).max(160.0);
                    let resp = ui.add(
                        egui::TextEdit::singleline(&mut self.friends_search_buf)
                            .desired_width(search_w)
                            .hint_text(i18n::tr(
                                i18n::tr("8-значный код друга (например: 48291037)", "8-digit friend code (e.g. 48291037)"),
                                "8-digit friend code (e.g. 48291037)",
                            )),
                    );
                    if resp.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter)) {
                        do_search = true;
                    }
                    if ui
                        .add_enabled(
                            !self.friends_busy,
                            egui::Button::new(
                                RichText::new(i18n::tr("Найти", "Find"))
                                    .size(12.5)
                                    .strong()
                                    .color(Color32::from_rgb(11, 14, 23)),
                            )
                            .fill(Color32::from_rgb(34, 211, 238))
                            .rounding(Rounding::same(999.0)),
                        )
                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                        .clicked()
                    {
                        do_search = true;
                    }
                    if ui
                        .add_enabled(
                            !self.friends_busy,
                            egui::Button::new(
                                RichText::new("↻")
                                    .size(13.0)
                                    .color(Color32::from_rgb(34, 211, 238)),
                            )
                            .fill(Color32::from_rgb(20, 26, 43))
                            .stroke(Stroke::new(1.0, Color32::from_rgb(34, 211, 238)))
                            .rounding(Rounding::same(999.0)),
                        )
                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                        .on_hover_text(i18n::tr("Обновить список друзей", "Refresh friends list"))
                        .clicked()
                    {
                        do_refresh = true;
                    }
                });

                if let Some((msg, is_err)) = &self.friends_notice {
                    ui.add_space(6.0);
                    ui.label(
                        RichText::new(i18n::t(msg).into_owned()).size(12.0).color(if *is_err {
                            Color32::from_rgb(248, 113, 113)
                        } else {
                            Color32::from_rgb(74, 222, 128)
                        }),
                    );
                }

                ui.add_space(8.0);
                egui::ScrollArea::vertical()
                    .max_height((ctx.screen_rect().height() - 180.0).clamp(320.0, 520.0))
                    .auto_shrink([false, false])
                    .show(ui, |ui| {
                        // 1. Search Results
                        if !search_snapshot.is_empty() {
                            ui.label(
                                RichText::new(i18n::tr("🔎 Результаты поиска", "🔎 Search results"))
                                    .size(13.0)
                                    .strong()
                                    .color(Color32::from_rgb(34, 211, 238)),
                            );
                            ui.add_space(4.0);
                            for u in &search_snapshot {
                                let existing_st = friends_snapshot
                                    .iter()
                                    .find(|f| f.uid == u.uid)
                                    .map(|f| f.status.as_str());
                                egui::Frame::none()
                                    .fill(Color32::from_rgb(20, 26, 43))
                                    .stroke(Stroke::new(1.0, Color32::from_rgb(38, 50, 80)))
                                    .rounding(Rounding::same(12.0))
                                    .inner_margin(egui::Margin::same(10.0))
                                    .show(ui, |ui| {
                                        ui.set_width((content_w - 24.0).max(260.0));
                                        ui.horizontal(|ui| {
                                            draw_avatar_with_frame(
                                                ui,
                                                ctx,
                                                self.friend_avatars.get(&u.uid),
                                                36.0,
                                                12.0,
                                                &u.avatar_frame,
                                                u.is_premium,
                                                Color32::from_rgb(56, 189, 248),
                                            );
                                            ui.add_space(6.0);
                                            ui.vertical(|ui| {
                                                let crown = if u.is_premium { " 👑" } else { "" };
                                                ui.label(
                                                    RichText::new(format!("{}{}", u.display_name(), crown))
                                                        .size(13.5)
                                                        .strong()
                                                        .color(Color32::from_rgb(240, 246, 255)),
                                                );
                                                if firebase::is_valid_friend_code(&u.friend_code) {
                                                    ui.label(
                                                        RichText::new(format!("ID: {}", u.friend_code))
                                                            .size(11.0)
                                                            .color(Color32::from_rgb(148, 163, 184)),
                                                    );
                                                }
                                            });
                                            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                                                match existing_st {
                                                    Some("accepted") => {
                                                        ui.label(
                                                            RichText::new(i18n::tr("✓ Уже в друзьях", "✓ Already friends"))
                                                                .size(11.5)
                                                                .color(Color32::from_rgb(74, 222, 128)),
                                                        );
                                                    }
                                                    Some("pending_out") => {
                                                        ui.label(
                                                            RichText::new(i18n::tr("⏳ Заявка отправлена", "⏳ Request sent"))
                                                                .size(11.5)
                                                                .color(Color32::from_rgb(148, 163, 184)),
                                                        );
                                                    }
                                                    Some("pending_in") => {
                                                        if ui
                                                            .add(
                                                                egui::Button::new(
                                                                    RichText::new(i18n::tr("Принять", "Accept"))
                                                                        .size(11.5)
                                                                        .strong()
                                                                        .color(Color32::from_rgb(11, 14, 23)),
                                                                )
                                                                .fill(Color32::from_rgb(74, 222, 128))
                                                                .rounding(Rounding::same(999.0)),
                                                            )
                                                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                                                            .clicked()
                                                        {
                                                            action_accept = Some(u.uid.clone());
                                                        }
                                                    }
                                                    _ => {
                                                        if ui
                                                            .add_enabled(
                                                                !self.friends_busy,
                                                                egui::Button::new(
                                                                    RichText::new(i18n::tr("+ Добавить", "+ Add"))
                                                                        .size(11.5)
                                                                        .strong()
                                                                        .color(Color32::from_rgb(11, 14, 23)),
                                                                )
                                                                .fill(Color32::from_rgb(34, 211, 238))
                                                                .rounding(Rounding::same(999.0)),
                                                            )
                                                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                                                            .clicked()
                                                        {
                                                            action_send = Some(u.uid.clone());
                                                        }
                                                    }
                                                }
                                            });
                                        });
                                    });
                                ui.add_space(6.0);
                            }
                            ui.add_space(6.0);
                        }

                        // 2. Incoming Requests
                        let incoming: Vec<&firebase::FriendProfile> = friends_snapshot
                            .iter()
                            .filter(|f| f.status == "pending_in")
                            .collect();
                        if !incoming.is_empty() {
                            ui.label(
                                RichText::new(if i18n::is_en() { format!("📩 Incoming requests ({})", incoming.len()) } else { format!("📩 Входящие заявки ({})", incoming.len()) })
                                    .size(13.0)
                                    .strong()
                                    .color(Color32::from_rgb(74, 222, 128)),
                            );
                            ui.add_space(4.0);
                            for f in incoming {
                                egui::Frame::none()
                                    .fill(Color32::from_rgb(20, 26, 43))
                                    .stroke(Stroke::new(1.0, Color32::from_rgb(74, 222, 128)))
                                    .rounding(Rounding::same(12.0))
                                    .inner_margin(egui::Margin::same(10.0))
                                    .show(ui, |ui| {
                                        ui.set_width((content_w - 24.0).max(260.0));
                                        ui.horizontal(|ui| {
                                            draw_avatar_with_frame(
                                                ui,
                                                ctx,
                                                self.friend_avatars.get(&f.uid),
                                                36.0,
                                                12.0,
                                                &f.avatar_frame,
                                                f.is_premium,
                                                Color32::from_rgb(74, 222, 128),
                                            );
                                            ui.add_space(6.0);
                                            ui.vertical(|ui| {
                                                let crown = if f.is_premium { " 👑" } else { "" };
                                                ui.label(
                                                    RichText::new(format!("{}{}", f.display_name(), crown))
                                                        .size(13.5)
                                                        .strong()
                                                        .color(Color32::from_rgb(240, 246, 255)),
                                                );
                                                if firebase::is_valid_friend_code(&f.friend_code) {
                                                    ui.label(
                                                        RichText::new(format!("ID: {}", f.friend_code))
                                                            .size(11.0)
                                                            .color(Color32::from_rgb(148, 163, 184)),
                                                    );
                                                }
                                            });
                                            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                                                if ui
                                                    .add_enabled(
                                                        !self.friends_busy,
                                                        egui::Button::new(
                                                            RichText::new(i18n::tr("Отклонить", "Decline"))
                                                                .size(11.5)
                                                                .color(Color32::from_rgb(248, 113, 113)),
                                                        )
                                                        .fill(Color32::from_rgb(48, 24, 34))
                                                        .rounding(Rounding::same(999.0)),
                                                    )
                                                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                                                    .clicked()
                                                {
                                                    action_remove = Some(f.uid.clone());
                                                }
                                                if ui
                                                    .add_enabled(
                                                        !self.friends_busy,
                                                        egui::Button::new(
                                                            RichText::new(i18n::tr("Принять", "Accept"))
                                                                .size(11.5)
                                                                .strong()
                                                                .color(Color32::from_rgb(11, 14, 23)),
                                                        )
                                                        .fill(Color32::from_rgb(74, 222, 128))
                                                        .rounding(Rounding::same(999.0)),
                                                    )
                                                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                                                    .clicked()
                                                {
                                                    action_accept = Some(f.uid.clone());
                                                }
                                            });
                                        });
                                    });
                                ui.add_space(6.0);
                            }
                            ui.add_space(6.0);
                        }

                        // 3. Accepted Friends
                        let accepted: Vec<&firebase::FriendProfile> = friends_snapshot
                            .iter()
                            .filter(|f| f.status == "accepted")
                            .collect();
                        ui.label(
                            RichText::new(if i18n::is_en() { format!("✦ My friends ({})", accepted.len()) } else { format!("✦ Мои друзья ({})", accepted.len()) })
                                .size(13.5)
                                .strong()
                                .color(Color32::from_rgb(240, 246, 255)),
                        );
                        ui.add_space(4.0);
                        if accepted.is_empty() {
                            ui.label(
                                RichText::new(i18n::tr("У вас пока нет друзей. Введите 8-значный код друга выше!", "You have no friends yet. Enter an 8-digit friend code above!"))
                                    .size(12.5)
                                    .color(Color32::from_rgb(148, 163, 184)),
                            );
                        } else {
                            for f in accepted {
                                let online = f.is_online_recently();
                                let stroke_col = if f.is_premium {
                                    Color32::from_rgb(155, 81, 224)
                                } else {
                                    Color32::from_rgb(38, 50, 80)
                                };
                                egui::Frame::none()
                                    .fill(Color32::from_rgb(20, 26, 43))
                                    .stroke(Stroke::new(1.0, stroke_col))
                                    .rounding(Rounding::same(14.0))
                                    .inner_margin(egui::Margin::same(12.0))
                                    .show(ui, |ui| {
                                        ui.set_width((content_w - 24.0).max(260.0));
                                        ui.horizontal(|ui| {
                                            draw_avatar_with_frame(
                                                ui,
                                                ctx,
                                                self.friend_avatars.get(&f.uid),
                                                42.0,
                                                12.0,
                                                &f.avatar_frame,
                                                f.is_premium,
                                                stroke_col,
                                            );
                                            ui.add_space(8.0);
                                            ui.vertical(|ui| {
                                                ui.horizontal(|ui| {
                                                    let crown = if f.is_premium { " 👑" } else { "" };
                                                    ui.label(
                                                        RichText::new(format!("{}{}", f.display_name(), crown))
                                                            .size(14.0)
                                                            .strong()
                                                            .color(Color32::from_rgb(240, 246, 255)),
                                                    );
                                                    let status_txt = if online {
                                                        i18n::tr("● В сети", "● Online")
                                                    } else {
                                                        i18n::tr("● Не в сети", "● Offline")
                                                    };
                                                    ui.label(
                                                        RichText::new(status_txt).size(11.0).color(
                                                            if online {
                                                                Color32::from_rgb(74, 222, 128)
                                                            } else {
                                                                Color32::from_rgb(125, 140, 168)
                                                            },
                                                        ),
                                                    );
                                                });
                                                if firebase::is_valid_friend_code(&f.friend_code) {
                                                    ui.label(
                                                        RichText::new(format!("ID: {}", f.friend_code))
                                                            .size(11.0)
                                                            .color(Color32::from_rgb(130, 146, 174)),
                                                    );
                                                }
                                            });
                                            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                                                if ui
                                                    .add_enabled(
                                                        !self.friends_busy,
                                                        egui::Button::new(
                                                            RichText::new(i18n::tr("Удалить", "Delete"))
                                                                .size(11.0)
                                                                .color(Color32::from_rgb(248, 113, 113)),
                                                        )
                                                        .fill(Color32::from_rgb(44, 22, 32))
                                                        .rounding(Rounding::same(999.0)),
                                                    )
                                                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                                                    .clicked()
                                                {
                                                    action_remove = Some(f.uid.clone());
                                                }
                                                if ui
                                                    .add(
                                                        egui::Button::new(
                                                            RichText::new(i18n::tr("💬 Чат", "💬 Chat"))
                                                                .size(11.5)
                                                                .color(Color32::from_rgb(74, 222, 128)),
                                                        )
                                                        .fill(Color32::from_rgb(16, 36, 34))
                                                        .stroke(Stroke::new(1.0_f32, Color32::from_rgb(74, 222, 128)))
                                                        .rounding(Rounding::same(999.0)),
                                                    )
                                                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                                                    .clicked()
                                                {
                                                    open_chat_uid = Some(f.uid.clone());
                                                }
                                                if ui
                                                    .add(
                                                        egui::Button::new(
                                                            RichText::new(i18n::tr("📋 Список друга", "📋 Friend's list"))
                                                                .size(11.5)
                                                                .color(Color32::from_rgb(34, 211, 238)),
                                                        )
                                                        .fill(Color32::from_rgb(18, 30, 48))
                                                        .stroke(Stroke::new(1.0, Color32::from_rgb(34, 211, 238)))
                                                        .rounding(Rounding::same(999.0)),
                                                    )
                                                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                                                    .clicked()
                                                {
                                                    open_friend_list = Some(f.uid.clone());
                                                }
                                            });
                                        });

                                        // Current Watching block temporarily hidden.
                                        let _ = &mut open_anime_ep;
                                    });
                                ui.add_space(8.0);
                            }
                        }

                        // 4. Outgoing Requests
                        let outgoing: Vec<&firebase::FriendProfile> = friends_snapshot
                            .iter()
                            .filter(|f| f.status == "pending_out")
                            .collect();
                        if !outgoing.is_empty() {
                            ui.add_space(6.0);
                            ui.label(
                                RichText::new(if i18n::is_en() { format!("⏳ Outgoing requests ({})", outgoing.len()) } else { format!("⏳ Исходящие заявки ({})", outgoing.len()) })
                                    .size(12.5)
                                    .strong()
                                    .color(Color32::from_rgb(148, 163, 184)),
                            );
                            ui.add_space(4.0);
                            for f in outgoing {
                                egui::Frame::none()
                                    .fill(Color32::from_rgb(18, 22, 36))
                                    .stroke(Stroke::new(1.0, Color32::from_rgb(38, 50, 80)))
                                    .rounding(Rounding::same(10.0))
                                    .inner_margin(egui::Margin::same(8.0))
                                    .show(ui, |ui| {
                                        ui.set_width((content_w - 24.0).max(260.0));
                                        ui.horizontal(|ui| {
                                            ui.label(
                                                RichText::new(f.display_name())
                                                    .size(13.0)
                                                    .color(Color32::from_rgb(220, 230, 248)),
                                            );
                                            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                                                if ui
                                                    .add_enabled(
                                                        !self.friends_busy,
                                                        egui::Button::new(
                                                            RichText::new(i18n::tr("Отменить", "Cancel"))
                                                                .size(11.0)
                                                                .color(Color32::from_rgb(248, 113, 113)),
                                                        )
                                                        .fill(Color32::from_rgb(44, 22, 32))
                                                        .rounding(Rounding::same(999.0)),
                                                    )
                                                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                                                    .clicked()
                                                {
                                                    action_remove = Some(f.uid.clone());
                                                }
                                            });
                                        });
                                    });
                                ui.add_space(4.0);
                            }
                        }
                    });
            });

        self.show_friends_window = open;
        if !open {
            self.chat_friend_uid = None;
            self.chat_error = None;
        }
        if close_chat {
            self.chat_friend_uid = None;
            self.chat_messages.clear();
            self.chat_input_buf.clear();
            self.chat_error = None;
            self.chat_last_poll = None;
        }
        if let Some(uid) = open_chat_uid {
            self.selected_friend_uid = None;
            self.chat_friend_uid = Some(uid.clone());
            self.chat_messages.clear();
            self.chat_error = None;
            self.chat_last_poll = None;
            self.fetch_chat_messages_async(ctx, uid);
        }
        if let Some(uid) = do_refresh_chat {
            self.fetch_chat_messages_async(ctx, uid);
        }
        if let Some(uid) = do_send_chat {
            self.send_chat_message_async(ctx, uid);
        }
        if close_friend_list {
            self.selected_friend_uid = None;
            self.friend_detail_tab = 0;
        }
        if let Some(uid) = open_friend_list {
            self.selected_friend_uid = Some(uid);
            self.friend_detail_tab = 0;
        }
        if let Some((rel, ep_opt)) = open_anime_ep {
            self.show_friends_window = false;
            self.selected_friend_uid = None;
            self.open_detail(ctx, rel);
            if let Some(ep) = ep_opt {
                if ep > 0 {
                    self.pending_resume_episode = Some(ep);
                    self.pending_resume_sec = 0;
                    self.player_sources_dirty = true;
                }
            }
        }
        if let Some(item) = add_planned_item {
            self.add_friend_anime_to_planned(ctx, &item);
        }
        if do_search {
            self.search_friends_async(ctx);
        }
        if do_refresh {
            self.refresh_friends_async(ctx);
        }
        if let Some(uid) = action_send {
            self.friend_action_async(ctx, uid, "send");
        }
        if let Some(uid) = action_accept {
            self.friend_action_async(ctx, uid, "accept");
        }
        if let Some(uid) = action_remove {
            self.friend_action_async(ctx, uid, "remove");
        }
    }

    fn render_mark_episodes_modal(&mut self, ctx: &egui::Context) {
        let (alpha, dy) = modal_anim(ctx, "modal_mark", self.show_mark_window);
        if !self.show_mark_window {
            return;
        }
        let release = match &self.screen {
            Screen::Detail(r) => r.clone(),
            Screen::Home => {
                self.show_mark_window = false;
                return;
            }
        };

        let existing_total = self
            .find_watched_index(&release)
            .map(|i| self.watched[i].effective_total_episodes())
            .unwrap_or(0);
        let al_count = self.al_episodes.len() as u32;
        let kodik_max = release
            .effective_shikimori_id()
            .and_then(|id| self.kodik_catalogs.get(&id))
            .and_then(|r| r.as_ref().ok())
            .map(|c| {
                c.translations
                    .iter()
                    .map(|t| t.episodes_count)
                    .max()
                    .unwrap_or(0)
            })
            .unwrap_or(0);
        let total = existing_total
            .max(release.episodes_total.unwrap_or(0))
            .max(al_count)
            .max(kodik_max)
            .max(12);

        if self.mark_range_n == 0 || self.mark_range_n > total {
            self.mark_range_n = self
                .find_watched_index(&release)
                .map(|i| self.watched[i].current_episode.max(1))
                .unwrap_or(1)
                .min(total);
        }

        let mut open = self.show_mark_window;
        let mut watched_set: HashSet<u32> = self
            .find_watched_index(&release)
            .map(|i| self.watched[i].watched_episodes.iter().copied().collect())
            .unwrap_or_default();
        let mut changed = false;

        egui::Window::new(i18n::tr("✓ Отметить просмотренные серии", "✓ Mark watched episodes"))
            .open(&mut open)
            .collapsible(false)
            .resizable(false)
            .default_width(480.0)
            .anchor(egui::Align2::CENTER_CENTER, [0.0, dy])
            .frame(
                egui::Frame::window(&ctx.style())
                    .fill(scale_alpha(Color32::from_rgb(18, 24, 41), alpha))
                    .stroke(Stroke::new(1.2, scale_alpha(Color32::from_rgb(56, 189, 248), alpha)))
                    .rounding(Rounding::same(12.0)),
            )
            .show(ctx, |ui| {
                ui.set_opacity(alpha);
                ui.label(
                    RichText::new(if i18n::is_en() {
                        format!(
                            "{} • marked {} of {}",
                            release.display_title(),
                            watched_set.len(),
                            total
                        )
                    } else {
                        format!(
                            "{} • отмечено {} из {}",
                            release.display_title(),
                            watched_set.len(),
                            total
                        )
                    })
                    .size(13.0)
                    .color(Color32::from_rgb(190, 210, 238)),
                );
                ui.add_space(8.0);
                ui.horizontal_wrapped(|ui| {
                    ui.label(i18n::tr("С 1-й по", "From ep 1 to"));
                    ui.add(
                        egui::DragValue::new(&mut self.mark_range_n)
                            .range(1..=total)
                            .speed(0.2),
                    );
                    if ui
                        .add(
                            egui::Button::new(i18n::tr("Отметить с 1-й по N-ю", "Mark 1 to N"))
                                .fill(Color32::from_rgb(22, 40, 64))
                                .stroke(Stroke::new(1.0, Color32::from_rgb(56, 189, 248))),
                        )
                        .clicked()
                    {
                        for ep in 1..=self.mark_range_n {
                            watched_set.insert(ep);
                        }
                        changed = true;
                    }
                    if ui
                        .add(
                            egui::Button::new(i18n::tr("Отметить все", "Mark all"))
                                .fill(Color32::from_rgb(20, 48, 42))
                                .stroke(Stroke::new(1.0, Color32::from_rgb(52, 190, 130))),
                        )
                        .clicked()
                    {
                        for ep in 1..=total {
                            watched_set.insert(ep);
                        }
                        changed = true;
                    }
                    if ui
                        .add(
                            egui::Button::new(i18n::tr("Сбросить все", "Reset all"))
                                .fill(Color32::from_rgb(56, 26, 43))
                                .stroke(Stroke::new(1.0, Color32::from_rgb(225, 100, 120))),
                        )
                        .clicked()
                    {
                        watched_set.clear();
                        changed = true;
                    }
                });

                ui.add_space(8.0);
                egui::ScrollArea::vertical().max_height(320.0).show(ui, |ui| {
                    let cols = 8usize;
                    egui::Grid::new("mark_episodes_grid")
                        .num_columns(cols)
                        .spacing([5.0, 5.0])
                        .show(ui, |ui| {
                            for ep in 1..=total {
                                let is_w = watched_set.contains(&ep);
                                let lbl = if is_w {
                                    format!("✓ {ep}")
                                } else {
                                    format!("{ep}")
                                };
                                let btn = egui::Button::new(
                                    RichText::new(lbl).size(12.0).color(if is_w {
                                        Color32::from_rgb(11, 15, 25)
                                    } else {
                                        Color32::from_rgb(210, 224, 244)
                                    }),
                                )
                                .min_size(Vec2::new(50.0, 28.0))
                                .fill(if is_w {
                                    Color32::from_rgb(56, 189, 248)
                                } else {
                                    Color32::from_rgb(22, 30, 51)
                                })
                                .stroke(Stroke::new(
                                    1.0,
                                    if is_w {
                                        Color32::from_rgb(168, 85, 247)
                                    } else {
                                        Color32::from_rgb(35, 46, 74)
                                    },
                                ))
                                .rounding(Rounding::same(6.0));
                                if ui.add(btn).clicked() {
                                    if is_w {
                                        watched_set.remove(&ep);
                                    } else {
                                        watched_set.insert(ep);
                                    }
                                    changed = true;
                                }
                                if (ep as usize) % cols == 0 {
                                    ui.end_row();
                                }
                            }
                        });
                });
            });

        self.show_mark_window = open;
        if changed {
            let mut sorted: Vec<u32> = watched_set.into_iter().collect();
            sorted.sort_unstable();
            let idx = if let Some(i) = self.find_watched_index(&release) {
                i
            } else {
                self.watched
                    .push(WatchedEntry::from_release_with_status(&release, STATUS_WATCHING));
                self.watched.len() - 1
            };
            let entry = &mut self.watched[idx];
            entry.watched_episodes = sorted.clone();
            if let Some(&max_ep) = sorted.last() {
                entry.current_episode = max_ep;
                if total > 0 && sorted.len() as u32 >= total {
                    entry.status = STATUS_WATCHED.to_string();
                } else if entry.status == STATUS_PLANNED {
                    entry.status = STATUS_WATCHING.to_string();
                }
            }
            self.mark_dirty_and_save(ctx);
            self.player_sources_dirty = true;
        }
    }
}

fn base64_encode(bytes: &[u8]) -> String {
    const TBL: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity((bytes.len() + 2) / 3 * 4);
    for chunk in bytes.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = if chunk.len() > 1 { chunk[1] as u32 } else { 0 };
        let b2 = if chunk.len() > 2 { chunk[2] as u32 } else { 0 };
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(TBL[((n >> 18) & 63) as usize] as char);
        out.push(TBL[((n >> 12) & 63) as usize] as char);
        out.push(if chunk.len() > 1 { TBL[((n >> 6) & 63) as usize] as char } else { '=' });
        out.push(if chunk.len() > 2 { TBL[(n & 63) as usize] as char } else { '=' });
    }
    out
}

fn base64_decode(s: &str) -> Option<Vec<u8>> {
    let mut out = Vec::with_capacity(s.len() * 3 / 4);
    let mut buf: u32 = 0;
    let mut bits: u32 = 0;
    for b in s.bytes() {
        let val = match b {
            b'A'..=b'Z' => b - b'A',
            b'a'..=b'z' => b - b'a' + 26,
            b'0'..=b'9' => b - b'0' + 52,
            b'+' => 62,
            b'/' => 63,
            b'=' | b'\r' | b'\n' | b' ' | b'\t' => continue,
            _ => return None,
        };
        buf = (buf << 6) | (val as u32);
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push(((buf >> bits) & 0xFF) as u8);
        }
    }
    Some(out)
}

fn load_avatar_texture(ctx: &egui::Context, b64: &str) -> Option<TextureHandle> {
    let bytes = if !b64.trim().is_empty() {
        base64_decode(b64)?
    } else {
        std::fs::read(firebase::avatar_cache_path()).ok()?
    };
    let img = image::load_from_memory(&bytes).ok()?.to_rgba8();
    let (w, h) = img.dimensions();
    let ci = ColorImage::from_rgba_unmultiplied([w as usize, h as usize], img.as_raw());
    Some(ctx.load_texture("user_avatar", ci, egui::TextureOptions::LINEAR))
}

fn encode_avatar_256_jpeg(path: &std::path::Path) -> Result<(Vec<u8>, String), String> {
    let img = image::open(path).map_err(|e| format!("Не удалось открыть изображение: {e}"))?;
    let (w, h) = (img.width(), img.height());
    let side = w.min(h);
    let cropped = img.crop_imm((w - side) / 2, (h - side) / 2, side, side);
    let resized = cropped.resize_exact(256, 256, image::imageops::FilterType::Lanczos3);
    let rgb = resized.to_rgb8();
    let mut buf = Vec::new();
    let mut enc = image::codecs::jpeg::JpegEncoder::new_with_quality(&mut buf, 82);
    enc.encode_image(&rgb)
        .map_err(|e| format!("Ошибка сжатия аватарки: {e}"))?;
    let b64 = base64_encode(&buf);
    Ok((buf, b64))
}

fn format_unix_date(unix_raw: u64) -> String {
    let unix_secs = models::normalize_timestamp_secs(unix_raw);
    // Civil date from days since 1970-01-01 (Howard Hinnant algorithm)
    let z = (unix_secs / 86400) as i64 + 719468;
    let era = if z >= 0 { z } else { z - 146096 } / 146097;
    let doe = (z - era * 146097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    let y = (yoe as i64) + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let yr = if m <= 2 { y + 1 } else { y };
    format!("{d:02}.{m:02}.{yr:04}")
}

fn accent_theme_colors(theme_id: &str) -> (Color32, Color32) {
    match theme_id.trim() {
        "cyberpunk_pink" => (
            Color32::from_rgb(255, 46, 147),
            Color32::from_rgb(217, 70, 239),
        ),
        "emerald" => (
            Color32::from_rgb(16, 185, 129),
            Color32::from_rgb(6, 182, 212),
        ),
        "gold" => (
            Color32::from_rgb(245, 158, 11),
            Color32::from_rgb(249, 115, 22),
        ),
        _ => (
            Color32::from_rgb(56, 189, 248),
            Color32::from_rgb(168, 85, 247),
        ),
    }
}

fn avatar_frame_colors(frame_id: &str) -> Option<[Color32; 3]> {
    match frame_id.trim() {
        "neon_cyber" => Some([
            Color32::from_rgb(56, 189, 248),
            Color32::from_rgb(217, 70, 239),
            Color32::from_rgb(255, 46, 147),
        ]),
        "emerald_pulse" => Some([
            Color32::from_rgb(16, 185, 129),
            Color32::from_rgb(52, 211, 153),
            Color32::from_rgb(6, 182, 212),
        ]),
        "solar_gold" => Some([
            Color32::from_rgb(251, 191, 36),
            Color32::from_rgb(249, 115, 22),
            Color32::from_rgb(244, 63, 94),
        ]),
        "aurora" => Some([
            Color32::from_rgb(168, 85, 247),
            Color32::from_rgb(59, 130, 246),
            Color32::from_rgb(45, 212, 191),
        ]),
        _ => None,
    }
}

fn lerp_color32(a: Color32, b: Color32, t: f32) -> Color32 {
    let t = t.clamp(0.0, 1.0);
    Color32::from_rgba_unmultiplied(
        (a.r() as f32 + (b.r() as f32 - a.r() as f32) * t).round() as u8,
        (a.g() as f32 + (b.g() as f32 - a.g() as f32) * t).round() as u8,
        (a.b() as f32 + (b.b() as f32 - a.b() as f32) * t).round() as u8,
        (a.a() as f32 + (b.a() as f32 - a.a() as f32) * t).round() as u8,
    )
}

fn sample_gradient3(cols: [Color32; 3], phase: f32) -> Color32 {
    let p = phase.rem_euclid(1.0) * 3.0;
    let idx = (p.floor() as usize) % 3;
    let next = (idx + 1) % 3;
    let frac = p - p.floor();
    lerp_color32(cols[idx], cols[next], frac)
}

fn draw_avatar_with_frame(
    ui: &mut egui::Ui,
    ctx: &egui::Context,
    tex: Option<&TextureHandle>,
    size: f32,
    rounding: f32,
    frame_id: &str,
    is_premium: bool,
    fallback_stroke: Color32,
) {
    let palette = if is_premium {
        avatar_frame_colors(frame_id)
    } else {
        None
    };
    let pad = if palette.is_some() { 3.0 } else { 0.0 };
    let total = size + pad * 2.0;
    let (outer_rect, _) = ui.allocate_exact_size(Vec2::splat(total), egui::Sense::hover());
    let inner_rect = outer_rect.shrink(pad);

    if let Some(cols) = palette {
        let t = (ctx.input(|i| i.time) * 0.35) as f32;
        let c1 = sample_gradient3(cols, t);
        let c2 = sample_gradient3(cols, t + 0.33);
        let c3 = sample_gradient3(cols, t + 0.66);
        let painter = ui.painter();
        // Soft outer halo
        painter.rect_stroke(
            outer_rect.expand(1.5),
            Rounding::same(rounding + pad + 1.0),
            Stroke::new(3.0, Color32::from_rgba_unmultiplied(c1.r(), c1.g(), c1.b(), 65)),
        );
        // Primary animated gradient ring
        painter.rect_stroke(
            outer_rect,
            Rounding::same(rounding + pad),
            Stroke::new(2.6, c1),
        );
        // Secondary shimmering inner accent ring
        painter.rect_stroke(
            outer_rect.shrink(1.2),
            Rounding::same(rounding + pad - 1.0),
            Stroke::new(1.2, lerp_color32(c2, c3, 0.5)),
        );
        ctx.request_repaint_after(Duration::from_millis(40));
    }

    if let Some(av) = tex {
        let img = egui::Image::new(av)
            .fit_to_exact_size(Vec2::splat(size))
            .rounding(Rounding::same(rounding));
        img.paint_at(ui, inner_rect);
    } else {
        ui.painter().rect(
            inner_rect,
            Rounding::same(rounding),
            Color32::from_rgb(22, 30, 51),
            Stroke::new(1.0, fallback_stroke),
        );
        ui.painter().text(
            inner_rect.center(),
            egui::Align2::CENTER_CENTER,
            "👤",
            egui::FontId::proportional((size * 0.42).clamp(11.0, 30.0)),
            Color32::from_rgb(190, 215, 245),
        );
    }
}

impl eframe::App for AniLibertyApp {
    fn update(&mut self, ctx: &egui::Context, frame: &mut eframe::Frame) {
        self.apply_accent_theme_if_needed(ctx);
        self.poll_background(ctx);
        let locked_by_2fa_login =
            self.pending_2fa_login.is_some() && (self.show_2fa_modal || self.two_fa_checking_device);

        if locked_by_2fa_login {
            egui::CentralPanel::default()
                .frame(
                    egui::Frame::none()
                        .fill(Color32::from_rgb(13, 14, 20)) // #0D0E14
                        .inner_margin(egui::Margin::same(18.0)),
                )
                .show(ctx, |_ui| {});
            if self.two_fa_checking_device {
                let card_w = (ctx.screen_rect().width() - 48.0).clamp(280.0, 420.0);
                egui::Area::new(egui::Id::new("modal_2fa_checking_card"))
                    .anchor(egui::Align2::CENTER_CENTER, egui::vec2(0.0, 0.0))
                    .order(egui::Order::Foreground)
                    .interactable(true)
                    .show(ctx, |ui| {
                        ui.set_max_width(420.0);
                        egui::Frame::none()
                            .fill(Color32::from_rgb(22, 24, 34)) // #161822
                            .stroke(Stroke::new(1.0_f32, Color32::from_rgb(42, 45, 61))) // #2A2D3D
                            .rounding(Rounding::same(20.0))
                            .inner_margin(egui::Margin::same(24.0))
                            .show(ui, |ui| {
                                ui.set_width(card_w);
                                ui.set_max_width(420.0);
                                ui.vertical_centered(|ui| {
                                    ui.horizontal(|ui| {
                                        ui.spinner();
                                        ui.add_space(8.0);
                                        ui.label(
                                            RichText::new(i18n::tr("Проверка доверенного устройства...", "Checking trusted device..."))
                                                .size(14.0)
                                                .color(Color32::from_rgb(203, 213, 225)),
                                        );
                                    });
                                });
                            });
                    });
            } else {
                self.render_2fa_modal(ctx);
            }
            self.sync_player_webview(ctx, frame, None);
            return;
        }

        self.render_auth_modal(ctx);
        self.render_collection_modal(ctx);
        self.render_2fa_modal(ctx);
        self.render_profile_modal(ctx);
        self.render_delete_account_confirm_modal(ctx);
        self.render_friends_modal(ctx);
        self.render_roulette_modal(ctx);
        self.render_mark_episodes_modal(ctx);
        self.render_shiki_import_modal(ctx);
        self.render_refresh_modal(ctx);

        let mut player_target: Option<egui::Rect> = None;

        if self.garland.render_garland_bar(ctx) {
            self.snow.trigger_easter_egg();
        }

        egui::CentralPanel::default()
            .frame(
                egui::Frame::none()
                    .fill(Color32::from_rgb(11, 15, 25))
                    .inner_margin(egui::Margin::same(18.0)),
            )
            .show(ctx, |ui| match &self.screen {
                Screen::Home => self.render_home(ctx, ui),
                Screen::Detail(release) => {
                    let cloned = release.clone();
                    player_target = self.render_detail(ctx, ui, cloned);
                }
            });

        self.snow.render_snow_overlay(ctx, self.app_prefs.snow_enabled);
        self.sync_player_webview(ctx, frame, player_target);
    }

    fn on_exit(&mut self, _gl: Option<&eframe::glow::Context>) {
        if self.current_note_dirty {
            if let Screen::Detail(ref r) = self.screen {
                let r_clone = r.clone();
                let note = self.current_note_buffer.clone();
                let idx = if let Some(i) = self.find_watched_index(&r_clone) {
                    Some(i)
                } else if !note.trim().is_empty() {
                    self.watched.push(WatchedEntry::from(&r_clone));
                    Some(self.watched.len() - 1)
                } else {
                    None
                };
                if let Some(i) = idx {
                    if self.watched[i].note != note {
                        let now_ts = firebase::now_unix();
                        self.watched[i].note = note;
                        self.watched[i].updated_at = now_ts;
                        let _ = storage::save_watched(&self.watched);
                        self.local_updated_at = now_ts.max(self.local_updated_at + 1);
                        self.is_dirty = true;
                    }
                }
            }
            self.current_note_dirty = false;
        }
        if self.is_dirty {
            let _ = storage::save_watched(&self.watched);
            storage::save_sync_meta(&storage::SyncMeta {
                local_updated_at: self.local_updated_at,
                last_synced_at: 0,
            });
        }
        let should_clear_cw = self.current_watching_is_set
            || matches!(self.screen, Screen::Detail(_))
            || matches!(
                self.pending_current_watching_update,
                firebase::CurrentWatchingUpdate::Clear
            );
        if self.firebase_cfg.is_configured() {
            if let Some(session) = self.session.clone() {
                if self.is_dirty {
                    let cw_update = if should_clear_cw {
                        debug_log("[LainySync] current_watching clear reason=on_exit");
                        firebase::CurrentWatchingUpdate::Clear
                    } else {
                        firebase::CurrentWatchingUpdate::Keep
                    };
                    if let Ok((s1, snap)) = firebase::fetch_cloud_watched(&self.firebase_cfg, &session)
                    {
                        let cloud_items = snap.entries.unwrap_or_default();
                        let merge = storage::merge_watched_for_sync(
                            "on_exit",
                            &self.watched,
                            self.local_updated_at,
                            true,
                            &cloud_items,
                            snap.updated_at,
                        );
                        for line in &merge.logs {
                            debug_log(line);
                        }
                        self.watched = merge.entries;
                        let _ = storage::save_watched(&self.watched);
                        storage::sync_local_playback_timecodes_from_entries(&self.watched);
                                        storage::sync_local_player_sources_from_entries(&self.watched);
                        let ts = merge.merged_updated_at.max(firebase::now_unix());
                        if let Ok((fresh_sess, pushed_ts)) = firebase::push_cloud_watched_and_status(
                            &self.firebase_cfg,
                            &s1,
                            &self.profile,
                            &self.watched,
                            ts,
                            cw_update,
                            self.profile_loaded,
                        ) {
                            let _ = firebase::save_session(&fresh_sess);
                            self.local_updated_at = pushed_ts;
                            self.is_dirty = false;
                            self.current_watching_is_set = false;
                            storage::save_sync_meta(&storage::SyncMeta {
                                local_updated_at: self.local_updated_at,
                                last_synced_at: pushed_ts,
                            });
                        }
                    } else if should_clear_cw {
                        let _ = firebase::push_public_status(
                            &self.firebase_cfg,
                            &session,
                            &self.profile,
                            &self.watched,
                            firebase::CurrentWatchingUpdate::Clear,
                            self.profile_loaded,
                        );
                        self.current_watching_is_set = false;
                    }
                } else if should_clear_cw {
                    debug_log("[LainySync] current_watching clear reason=on_exit");
                    if let Ok(fresh_sess) = firebase::push_public_status(
                        &self.firebase_cfg,
                        &session,
                        &self.profile,
                        &self.watched,
                        firebase::CurrentWatchingUpdate::Clear,
                        self.profile_loaded,
                    ) {
                        let _ = firebase::save_session(&fresh_sess);
                    }
                    self.current_watching_is_set = false;
                }
            }
        }
    }
}

fn webview2_user_data_dir() -> std::path::PathBuf {
    let base = std::env::var_os("LOCALAPPDATA")
        .map(std::path::PathBuf::from)
        .unwrap_or_else(storage::data_dir);
    let dir = base.join("LainyAnimeTracker").join("WebView2");
    let _ = std::fs::create_dir_all(&dir);
    dir
}

#[cfg(target_os = "windows")]
fn attach_kodik_referer_interceptor(wv: &wry::WebView) {
    use webview2_com::{
        take_pwstr,
        Microsoft::Web::WebView2::Win32::{
            ICoreWebView2_22, COREWEBVIEW2_WEB_RESOURCE_CONTEXT_DOCUMENT,
            COREWEBVIEW2_WEB_RESOURCE_REQUEST_SOURCE_KINDS_ALL,
        },
        WebResourceRequestedEventHandler,
    };
    use windows_core::{w, Interface, HSTRING, PWSTR};
    use wry::WebViewExtWindows;

    let core = wv.webview();
    let filters = [
        "*://kodik.ydns.eu/*",
        "*://*.kodik.ydns.eu/*",
        "*://kodikplayer.com/*",
        "*://*.kodikplayer.com/*",
        "*://kodik.cc/*",
        "*://*.kodik.cc/*",
        "*://aniqit.com/*",
        "*://*.aniqit.com/*",
    ];

    unsafe {
        let core22 = core.cast::<ICoreWebView2_22>().ok();
        for pat in filters {
            let filter = HSTRING::from(pat);
            if let Some(ref c22) = core22 {
                let _ = c22.AddWebResourceRequestedFilterWithRequestSourceKinds(
                    &filter,
                    COREWEBVIEW2_WEB_RESOURCE_CONTEXT_DOCUMENT,
                    COREWEBVIEW2_WEB_RESOURCE_REQUEST_SOURCE_KINDS_ALL,
                );
            } else {
                let _ = core.AddWebResourceRequestedFilter(
                    &filter,
                    COREWEBVIEW2_WEB_RESOURCE_CONTEXT_DOCUMENT,
                );
            }
        }

        let mut token = 0i64;
        let handler = WebResourceRequestedEventHandler::create(Box::new(move |_, args| {
            let Some(args) = args else {
                return Ok(());
            };
            let Ok(req) = args.Request() else {
                return Ok(());
            };
            let Ok(headers) = req.Headers() else {
                return Ok(());
            };
            let mut ref_pwstr = PWSTR::null();
            let has_valid_referer = headers
                .GetHeader(w!("Referer"), &mut ref_pwstr)
                .map(|_| {
                    let cur = take_pwstr(ref_pwstr);
                    let low = cur.trim().to_ascii_lowercase();
                    !low.is_empty()
                        && !low.starts_with("http://127.0.0.1")
                        && !low.starts_with("http://localhost")
                        && !low.starts_with("about:")
                })
                .unwrap_or(false);
            if !has_valid_referer {
                let _ = headers.SetHeader(w!("Referer"), w!("https://shikimori.io/"));
            }
            Ok(())
        }));
        let _ = core.add_WebResourceRequested(&handler, &mut token);
    }
}

const SUBFRAME_FULLSCREEN_INIT_JS: &str = r#"(function() {
  if (window.__lainyFsInit || window.top === window) return;
  window.__lainyFsInit = true;
  var FIT_CSS = [
    'html, body {',
    '  margin: 0 !important;',
    '  padding: 0 !important;',
    '  width: 100% !important;',
    '  height: 100% !important;',
    '  max-width: none !important;',
    '  max-height: none !important;',
    '  overflow: hidden !important;',
    '  background: #000 !important;',
    '  box-sizing: border-box !important;',
    '}',
    'body > div, iframe, video, #player, .player, [id*="kodik"], [class*="kodik"] {',
    '  width: 100% !important;',
    '  height: 100% !important;',
    '  max-width: none !important;',
    '  max-height: none !important;',
    '  min-width: 0 !important;',
    '  min-height: 0 !important;',
    '  border: 0 !important;',
    '  box-sizing: border-box !important;',
    '}'
  ].join('\n');

  function applySubframeFit() {
    try {
      var head = document.head || document.documentElement;
      if (!head) return;
      var meta = document.querySelector('meta[name="viewport"]');
      if (!meta) {
        meta = document.createElement('meta');
        meta.name = 'viewport';
        head.appendChild(meta);
      }
      if (meta.content !== 'width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no') {
        meta.content = 'width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no';
      }
      var style = document.getElementById('lainy-fit-style');
      if (!style) {
        style = document.createElement('style');
        style.id = 'lainy-fit-style';
        head.appendChild(style);
      }
      if (style.textContent !== FIT_CSS) {
        style.textContent = FIT_CSS;
      }
      var nodes = document.querySelectorAll('iframe, video, #player, .player');
      for (var i = 0; i < nodes.length; i++) {
        if (nodes[i].hasAttribute('width')) nodes[i].removeAttribute('width');
        if (nodes[i].hasAttribute('height')) nodes[i].removeAttribute('height');
        nodes[i].style.setProperty('width', '100%', 'important');
        nodes[i].style.setProperty('height', '100%', 'important');
      }
    } catch (_) {}
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', applySubframeFit, { once: true });
  } else {
    applySubframeFit();
  }

  try {
    var obs = new MutationObserver(applySubframeFit);
    obs.observe(document.documentElement, {
      childList: true,
      subtree: true,
      attributes: true,
      attributeFilter: ['style', 'width', 'height', 'class']
    });
  } catch (_) {}

  function notifyFs() {
    var isFs = !!(document.fullscreenElement || document.webkitFullscreenElement);
    try {
      window.top.postMessage({ __lainyFs: isFs ? 'enter_fullscreen' : 'exit_fullscreen' }, '*');
    } catch (_) {}
  }
  document.addEventListener('fullscreenchange', notifyFs, true);
  document.addEventListener('webkitfullscreenchange', notifyFs, true);
  document.addEventListener('keydown', function(e) {
    if (e.key === 'Escape') {
      if (document.fullscreenElement || document.webkitFullscreenElement) {
        (document.exitFullscreen || document.webkitExitFullscreen)?.call(document)?.catch?.(function() {});
      }
      try {
        window.top.postMessage({ __lainyFs: 'exit_fullscreen', byUserKey: true }, '*');
      } catch (_) {}
    }
  }, true);

  // Report active Kodik translation/URL from inside Kodik subframes so auto_next keeps the chosen dub
  var lastKodikStateSig = '';
  var kodikStateTimer = null;
  function isKodikLikeFrame() {
    try {
      var h = (window.location && window.location.hostname || '').toLowerCase();
      if (h.indexOf('kodik') !== -1 || h.indexOf('aniqit') !== -1) return true;
      return !!document.querySelector('.serial-translations-box select, .movie-translations-box select, .translations-box select');
    } catch (_) {
      return false;
    }
  }
  function reportKodikFrameState(force, fromUserChange) {
    if (!isKodikLikeFrame()) return;
    try {
      var href = String(window.location.href || '');
      var baseUrl = href.split('?')[0].split('#')[0];
      var origin = window.location.origin || 'https://kodikplayer.com';
      var sel = document.querySelector('.serial-translations-box select, .movie-translations-box select, .translations-box select');
      var trId = '';
      var trTitle = '';
      var trEmbedUrl = '';
      var list = [];
      if (sel && sel.options && sel.options.length > 0) {
        var idx = sel.selectedIndex >= 0 ? sel.selectedIndex : 0;
        var activeOpt = sel.options[idx] || sel.querySelector('option[selected]');
        for (var i = 0; i < sel.options.length && i < 60; i++) {
          var opt = sel.options[i];
          var oid = String(opt.value || opt.getAttribute('data-translation-id') || '').trim();
          var mid = String(opt.getAttribute('data-media-id') || opt.getAttribute('data-id') || '').trim();
          var mhash = String(opt.getAttribute('data-media-hash') || opt.getAttribute('data-hash') || '').trim();
          var mtype = String(opt.getAttribute('data-media-type') || (sel.closest('.movie-translations-box') ? 'video' : 'serial')).trim();
          var ttype = String(opt.getAttribute('data-translation-type') || '').toLowerCase();
          var isSub = ttype.indexOf('sub') !== -1;
          var otitle = String(opt.getAttribute('data-title') || opt.textContent || '').replace(/\s+/g, ' ').trim();
          if (isSub && otitle && otitle.toLowerCase().indexOf('субтит') === -1) {
            otitle = otitle + ' (Субтитры)';
          }
          var oembed = (mid && mhash) ? (origin.replace(/\/+$/, '') + '/' + mtype + '/' + mid + '/' + mhash + '/720p') : '';
          list.push({
            id: oid,
            title: otitle,
            embedUrl: oembed,
            isMovie: mtype === 'video',
            isSubtitles: isSub
          });
          if (opt === activeOpt) {
            trId = oid;
            trTitle = otitle;
            trEmbedUrl = oembed;
          }
        }
      }
      if (!trEmbedUrl && (baseUrl.indexOf('/serial/') !== -1 || baseUrl.indexOf('/video/') !== -1)) {
        trEmbedUrl = baseUrl;
      }
      if (!trId) {
        try {
          var usp = new URLSearchParams(window.location.search || '');
          trId = String(usp.get('translation_id') || '').trim();
        } catch (_) {}
      }
      var payload = {
        url: href,
        baseUrl: baseUrl,
        translationId: trId,
        translationTitle: trTitle,
        embedUrl: trEmbedUrl,
        translations: list,
        fromUserChange: !!fromUserChange
      };
      var sig = JSON.stringify([payload.baseUrl, payload.translationId, payload.translationTitle, payload.embedUrl, list.length]);
      if (!force && !fromUserChange && sig === lastKodikStateSig) return;
      lastKodikStateSig = sig;
      window.top.postMessage({ __lainyKodikState: payload }, '*');
    } catch (_) {}
  }
  var pendingUserChangeFlag = false;
  function scheduleKodikStateReport(fromUserChange) {
    if (fromUserChange) pendingUserChangeFlag = true;
    if (kodikStateTimer) return;
    kodikStateTimer = setTimeout(function() {
      kodikStateTimer = null;
      var wasUser = pendingUserChangeFlag;
      pendingUserChangeFlag = false;
      reportKodikFrameState(wasUser, wasUser);
    }, 120);
  }
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', function() { reportKodikFrameState(true, false); }, { once: true });
  } else {
    reportKodikFrameState(true, false);
  }
  window.addEventListener('load', function() { reportKodikFrameState(true, false); });
  document.addEventListener('change', function(ev) {
    var tgt = ev && ev.target;
    var isTrSelect = !!(tgt && tgt.tagName === 'SELECT' && tgt.closest && tgt.closest('.serial-translations-box, .movie-translations-box, .translations-box'));
    if (isTrSelect) {
      reportKodikFrameState(true, true);
    }
    scheduleKodikStateReport(isTrSelect);
  }, true);
  setTimeout(function() { reportKodikFrameState(false, false); }, 400);
  setTimeout(function() { reportKodikFrameState(false, false); }, 1400);
  try {
    var trObs = new MutationObserver(function() { scheduleKodikStateReport(false); });
    trObs.observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ['selected', 'value', 'class'] });
  } catch (_) {}

  // Bidirectional Kodik postMessage relay for nested wrapper frames (e.g. kodik.ydns.eu -> kodikplayer.com)
  window.addEventListener('message', function(e) {
    try {
      if (!e || !e.data) return;
      var msg = e.data;
      if (typeof msg === 'string') {
        try { msg = JSON.parse(msg); } catch (_) { return; }
      }
      if (!msg || typeof msg !== 'object') return;
      if (msg.__lainyKodikState && window.parent !== window.top) {
        window.top.postMessage(msg, '*');
        return;
      }
      var k = typeof msg.key === 'string' ? msg.key : '';
      if (k === 'kodik_player_api') {
        var frames = document.querySelectorAll('iframe');
        for (var i = 0; i < frames.length; i++) {
          try {
            if (frames[i].contentWindow && frames[i].contentWindow !== e.source) {
              frames[i].contentWindow.postMessage(msg, '*');
            }
          } catch (_) {}
        }
      } else if (k.indexOf('kodik_player_') === 0 && window.parent !== window.top && e.source !== window.parent) {
        window.top.postMessage(msg, '*');
      }
    } catch (_) {}
  });
})();"#;
impl AniLibertyApp {
    fn build_player_state_json(&self) -> String {
        let active_anime_id = match &self.screen {
            Screen::Detail(r) => r.id,
            Screen::Home => 0,
        };
        let (sh_id, is_meta_loading, preferred_dub, watched_player_source, watched_tr_id, watched_eps, release_total_eps, entry_total_eps) =
            match &self.screen {
                Screen::Detail(r) => {
                    let (dub, w_src, w_tr, weps, w_total) = self
                        .find_watched_index(r)
                        .map(|i| {
                            (
                                self.watched[i].preferred_dub.clone(),
                                self.watched[i].player_source.clone(),
                                self.watched[i].translation_id.clone(),
                                self.watched[i].watched_episodes.clone(),
                                self.watched[i].effective_total_episodes(),
                            )
                        })
                        .unwrap_or_default();
                    (
                        r.effective_shikimori_id(),
                        self.loading_details.contains(&detail_cache_key(r)),
                        dub,
                        w_src,
                        w_tr,
                        weps,
                        r.episodes_total.unwrap_or(0),
                        w_total,
                    )
                }
                Screen::Home => (None, false, String::new(), String::new(), String::new(), Vec::new(), 0, 0),
            };

        let al_eps: Vec<serde_json::Value> = self
            .al_episodes
            .iter()
            .enumerate()
            .map(|(idx, ep)| {
                let ord = ep
                    .ordinal
                    .map(|o| o.round().max(1.0) as u32)
                    .unwrap_or((idx + 1) as u32);
                let label = ep
                    .ordinal
                    .map(|o| {
                        if (o - o.round()).abs() < 0.01 {
                            format!("{}", o.round() as i32)
                        } else {
                            format!("{o}")
                        }
                    })
                    .unwrap_or_else(|| format!("{}", idx + 1));
                let op = ep.effective_opening();
                let ed = ep.effective_ending();
                json!({
                    "ordinal": ord,
                    "label": label,
                    "hls1080": ep.hls_1080,
                    "hls720": ep.hls_720,
                    "hls480": ep.hls_480,
                    "duration": ep.duration,
                    "openingStart": op.map(|p| p.0),
                    "openingStop": op.map(|p| p.1),
                    "endingStart": ed.map(|p| p.0),
                    "endingStop": ed.map(|p| p.1),
                    "skips": {
                        "opening": op.map(|p| json!([p.0, p.1])),
                        "ending": ed.map(|p| json!([p.0, p.1])),
                    },
                })
            })
            .collect();

        let (loading_kodik, kodik_error, kodik_browser_url, kodik_translations, kodik_max_eps) =
            match sh_id {
                Some(id) => match self.kodik_catalogs.get(&id) {
                    Some(Ok(cat)) => {
                        let k_max = cat
                            .translations
                            .iter()
                            .map(|t| t.episodes_count)
                            .max()
                            .unwrap_or(0);
                        (
                            false,
                            serde_json::Value::Null,
                            json!(cat.browser_url),
                            serde_json::to_value(&cat.translations).unwrap_or_else(|_| json!([])),
                            k_max,
                        )
                    }
                    Some(Err(err)) => (
                        false,
                        json!(err),
                        json!(api::kodik_widget_url(id)),
                        json!([]),
                        0,
                    ),
                    None => (
                        true,
                        serde_json::Value::Null,
                        json!(api::kodik_widget_url(id)),
                        json!([]),
                        0,
                    ),
                },
                None => (
                    is_meta_loading,
                    if is_meta_loading {
                        serde_json::Value::Null
                    } else {
                        json!(i18n::tr("Shikimori ID не найден", "Shikimori ID not found"))
                    },
                    serde_json::Value::Null,
                    json!([]),
                    0,
                ),
            };

        let known_total_eps = release_total_eps
            .max(entry_total_eps)
            .max(self.al_episodes.len() as u32)
            .max(kodik_max_eps);

        let watched_is_kodik =
            storage::normalize_player_source(&watched_player_source) == Some(storage::PLAYER_SOURCE_KODIK);
        let effective_preferred_dub = if !self.restored_preferred_dub.is_empty() {
            self.restored_preferred_dub.clone()
        } else if self.restored_player_source == storage::PLAYER_SOURCE_KODIK
            && !storage::is_generic_kodik_dub_label(&preferred_dub)
            && (watched_is_kodik || !storage::is_anilibria_dub_label(&preferred_dub))
        {
            preferred_dub
        } else {
            String::new()
        };
        let effective_preferred_tr_id = if !self.restored_translation_id.is_empty() {
            self.restored_translation_id.clone()
        } else if self.restored_player_source == storage::PLAYER_SOURCE_KODIK && !watched_tr_id.is_empty() {
            watched_tr_id
        } else {
            String::new()
        };

        let is_prem = self.profile.is_premium_active();
        json!({
            "token": self.detail_session_token,
            "animeId": active_anime_id,
            "shikimoriId": sh_id,
            "episodesTotal": known_total_eps,
            "initialEpisode": self.pending_resume_episode.unwrap_or(1).max(1),
            "initialTimeSec": self.pending_resume_sec,
            "preferredSource": self.restored_player_source,
            "preferredDub": effective_preferred_dub,
            "preferredTranslationId": effective_preferred_tr_id,
            "loadingAl": self.al_episodes_loading,
            "loadingKodik": loading_kodik,
            "kodikError": kodik_error,
            "kodikBrowserUrl": kodik_browser_url,
            "alEpisodes": al_eps,
            "kodikTranslations": kodik_translations,
            "premium": is_prem,
            "adsAllowed": self.profile_loaded && !is_prem,
            "vastUrl": PLAYER_VAST_TAG_URL,
            "watchedEpisodes": watched_eps,
            "lang": i18n::current_lang().code(),
        })
        .to_string()
    }

    fn sync_player_webview(
        &mut self,
        ctx: &egui::Context,
        frame: &eframe::Frame,
        target: Option<egui::Rect>,
    ) {
        let is_minimized = ctx.input(|i| i.viewport().minimized.unwrap_or(false));
        if is_minimized && !self.was_minimized {
            self.flush_current_note(ctx);
            if self.is_dirty {
                if self.player_session_had_change {
                    if let Some(wv) = &self.player_webview {
                        let _ = wv.evaluate_script(
                            "window.__lainyFlushProgress && window.__lainyFlushProgress(false);",
                        );
                    }
                }
                let _ = storage::save_watched(&self.watched);
                storage::save_sync_meta(&storage::SyncMeta {
                    local_updated_at: self.local_updated_at,
                    last_synced_at: 0,
                });
                self.flush_cloud_progress_if_dirty(ctx);
            } else if self.player_session_had_change {
                if let Some(wv) = &self.player_webview {
                    let _ = wv.evaluate_script(
                        "window.__lainyFlushProgress && window.__lainyFlushProgress(true);",
                    );
                }
            }
        }
        self.was_minimized = is_minimized;
        if is_minimized
            || self.show_auth_window
            || self.show_2fa_modal
            || self.two_fa_checking_device
            || self.show_profile_window
            || self.show_mark_window
            || self.show_refresh_modal
            || self.show_shiki_import_modal
            || self.show_roulette_modal
            || target.is_none()
        {
            if let Some(wv) = &self.player_webview {
                let _ = wv.set_visible(false);
            }
            self.last_webview_bounds = None;
            return;
        }

        let Some(rect) = target else {
            return;
        };

        if self.player_webview.is_none() && !self.player_webview_failed {
            let ipc_tx = self.ipc_tx.clone();
            let ctx_ipc = ctx.clone();
            let user_data_dir = webview2_user_data_dir();
            let _ = std::fs::create_dir_all(&user_data_dir);
            std::env::set_var("WEBVIEW2_USER_DATA_FOLDER", &user_data_dir);
            let web_ctx = self
                .player_web_context
                .get_or_insert_with(|| wry::WebContext::new(Some(user_data_dir)));
            match wry::WebViewBuilder::new_with_web_context(web_ctx)
                .with_visible(false)
                .with_background_color((8, 10, 15, 255))
                .with_navigation_handler(|_url| true)
                .with_initialization_script_for_main_only(SUBFRAME_FULLSCREEN_INIT_JS, false)
                .with_ipc_handler(move |req| {
                    let _ = ipc_tx.send(req.into_body());
                    ctx_ipc.request_repaint();
                })
                .build_as_child(frame)
            {
                Ok(wv) => {
                    #[cfg(target_os = "windows")]
                    attach_kodik_referer_interceptor(&wv);
                    self.player_webview = Some(wv);
                }
                Err(_) => {
                    self.player_webview_failed = true;
                    return;
                }
            }
        }

        let ppp = ctx.pixels_per_point();

        // Use 100% of window rect if in fullscreen mode, otherwise use player rect
        let display_rect = if self.is_player_fullscreen {
            ctx.screen_rect()
        } else {
            rect
        };

        let bounds_tuple = (
            (display_rect.min.x * ppp).round() as i32,
            (display_rect.min.y * ppp).round() as i32,
            (display_rect.width() * ppp).round().max(1.0) as u32,
            (display_rect.height() * ppp).round().max(1.0) as u32,
        );
        if self.last_webview_bounds != Some(bounds_tuple) {
            if let Some(wv) = &self.player_webview {
                let _ = wv.set_bounds(wry::Rect {
                    position: wry::dpi::PhysicalPosition::new(bounds_tuple.0, bounds_tuple.1)
                        .into(),
                    size: wry::dpi::PhysicalSize::new(bounds_tuple.2, bounds_tuple.3).into(),
                });
            }
            self.last_webview_bounds = Some(bounds_tuple);
        }

        if self.player_loaded_token != Some(self.detail_session_token) {
            let state_json = self.build_player_state_json();
            let html = build_unified_player_html(&state_json, self.local_server.is_some());
            if let Some(srv) = &self.local_server {
                srv.set_content(html, state_json);
                let url = format!(
                    "http://127.0.0.1:{}/player?t={}",
                    srv.port, self.detail_session_token
                );
                if let Some(wv) = &self.player_webview {
                    let _ = wv.load_url(&url);
                }
            } else if let Some(wv) = &self.player_webview {
                let _ = wv.load_html(&html);
            }
            self.player_loaded_token = Some(self.detail_session_token);
            self.player_sources_dirty = false;
        } else if self.player_sources_dirty {
            let state_json = self.build_player_state_json();
            let html = build_unified_player_html(&state_json, self.local_server.is_some());
            if let Some(srv) = &self.local_server {
                srv.set_content(html, state_json.clone());
            }
            if let Some(wv) = &self.player_webview {
                let _ = wv.evaluate_script(&format!(
                    "window.__lainyUpdateSources && window.__lainyUpdateSources({state_json});"
                ));
            }
            self.player_sources_dirty = false;
        }

        if let Some(wv) = &self.player_webview {
            let _ = wv.set_visible(true);
        }

        if self.request_host_focus {
            self.request_host_focus = false;
            focus_host_window();
        }
    }
}

fn detail_cache_key(release: &AnimeRelease) -> String {
    if release.id > 0 {
        match release.source {
            AnimeSource::Shikimori => format!("sh:{}", release.id),
            AnimeSource::AniLiberty => format!("al:{}", release.id),
        }
    } else {
        storage::normalize_title_key(release.display_title())
    }
}

fn apply_metadata_to_release(r: &mut AnimeRelease, meta: &FetchedMetadata) {
    if r.poster_full_url().is_none() && (meta.poster_url.is_some() || meta.thumb_url.is_some()) {
        r.poster = Some(models::Poster {
            src: meta.poster_url.clone(),
            preview: meta.poster_url.clone(),
            thumbnail: meta.thumb_url.clone(),
        });
    }
    if r.description
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .is_none()
    {
        r.description = meta.description.clone();
    }
    if r.shikimori_id.filter(|&id| id > 0).is_none() {
        r.shikimori_id = meta.shikimori_id.filter(|&id| id > 0);
    }
    if r.episodes_total.is_none() {
        r.episodes_total = meta.episodes_total;
    }
    if r.year.is_none() {
        r.year = meta.year;
    }
    if r.release_type.is_none() {
        if let Some(t) = &meta.release_type {
            r.release_type = Some(models::ReleaseType {
                value: Some(t.clone()),
                description: Some(t.clone()),
            });
        }
    }
    if r.age_rating.is_none() {
        if let Some(a) = &meta.age_rating {
            r.age_rating = Some(models::AgeRating {
                label: Some(a.clone()),
            });
        }
    }
    if r.genres.is_empty() && !meta.genres.is_empty() {
        r.genres = meta.genres.clone();
    }
    if r.trailer_url.is_none() && meta.trailer_url.is_some() {
        r.trailer_url = meta.trailer_url.clone();
    }
    if r.trailer_watch_url.is_none() && meta.trailer_watch_url.is_some() {
        r.trailer_watch_url = meta.trailer_watch_url.clone();
    }
}

fn apply_metadata_to_watched(w: &mut WatchedEntry, meta: &FetchedMetadata) -> bool {
    let mut changed = false;
    if w.poster_url.is_none() && meta.poster_url.is_some() {
        w.poster_url = meta.poster_url.clone();
        changed = true;
    }
    if w.thumb_url.is_none() && meta.thumb_url.is_some() {
        w.thumb_url = meta.thumb_url.clone();
        changed = true;
    }
    if w.shikimori_id.filter(|&id| id > 0).is_none() {
        if let Some(sh_id) = meta.shikimori_id.filter(|&id| id > 0) {
            w.shikimori_id = Some(sh_id);
            changed = true;
        }
    }
    if w.episodes_total.is_none() && meta.episodes_total.is_some() {
        w.episodes_total = meta.episodes_total;
        w.total_episodes = meta.episodes_total.unwrap_or(0);
        changed = true;
    } else if w.total_episodes == 0 {
        if let Some(ep) = meta.episodes_total.or(w.episodes_total) {
            if ep > 0 {
                w.total_episodes = ep;
                changed = true;
            }
        }
    }
    if w.year.is_none() && meta.year.is_some() {
        w.year = meta.year;
        changed = true;
    }
    if w.release_type.is_none() && meta.release_type.is_some() {
        w.release_type = meta.release_type.clone();
        changed = true;
    }
    if w.age_rating.is_none() && meta.age_rating.is_some() {
        w.age_rating = meta.age_rating.clone();
        changed = true;
    }
    if w.genres.is_empty() && !meta.genres.is_empty() {
        w.genres = meta.genres.clone();
        changed = true;
    }
    changed
}

fn overwrite_release_with_metadata(r: &mut AnimeRelease, meta: &FetchedMetadata) {
    if meta.poster_url.is_some() || meta.thumb_url.is_some() {
        r.poster = Some(models::Poster {
            src: meta.poster_url.clone().or_else(|| r.poster_full_url()),
            preview: meta.poster_url.clone().or_else(|| r.poster_full_url()),
            thumbnail: meta.thumb_url.clone().or_else(|| r.poster_thumb_url()),
        });
    }
    if let Some(desc) = &meta.description {
        r.description = Some(desc.clone());
    }
    if let Some(sh_id) = meta.shikimori_id.filter(|&id| id > 0) {
        r.shikimori_id = Some(sh_id);
    }
    if let Some(ep) = meta.episodes_total {
        r.episodes_total = Some(ep);
    }
    if let Some(y) = meta.year {
        r.year = Some(y);
    }
    if let Some(t) = &meta.release_type {
        r.release_type = Some(models::ReleaseType {
            value: Some(t.clone()),
            description: Some(t.clone()),
        });
    }
    if let Some(a) = &meta.age_rating {
        r.age_rating = Some(models::AgeRating {
            label: Some(a.clone()),
        });
    }
    if !meta.genres.is_empty() {
        r.genres = meta.genres.clone();
    }
    if meta.trailer_url.is_some() {
        r.trailer_url = meta.trailer_url.clone();
    }
    if meta.trailer_watch_url.is_some() {
        r.trailer_watch_url = meta.trailer_watch_url.clone();
    }
}

fn overwrite_watched_with_metadata(w: &mut WatchedEntry, meta: &FetchedMetadata) -> bool {
    let mut changed = false;
    if meta.poster_url.is_some() && w.poster_url != meta.poster_url {
        w.poster_url = meta.poster_url.clone();
        changed = true;
    }
    if meta.thumb_url.is_some() && w.thumb_url != meta.thumb_url {
        w.thumb_url = meta.thumb_url.clone();
        changed = true;
    }
    if let Some(sh_id) = meta.shikimori_id.filter(|&id| id > 0) {
        if w.shikimori_id != Some(sh_id) {
            w.shikimori_id = Some(sh_id);
            changed = true;
        }
    }
    if let Some(ep) = meta.episodes_total {
        if w.episodes_total != Some(ep) || w.total_episodes != ep {
            w.episodes_total = Some(ep);
            w.total_episodes = ep;
            changed = true;
        }
    }
    if meta.year.is_some() && w.year != meta.year {
        w.year = meta.year;
        changed = true;
    }
    if meta.release_type.is_some() && w.release_type != meta.release_type {
        w.release_type = meta.release_type.clone();
        changed = true;
    }
    if meta.age_rating.is_some() && w.age_rating != meta.age_rating {
        w.age_rating = meta.age_rating.clone();
        changed = true;
    }
    if !meta.genres.is_empty() && w.genres != meta.genres {
        w.genres = meta.genres.clone();
        changed = true;
    }
    changed
}

#[cfg(target_os = "windows")]
fn focus_host_window() {
    extern "system" {
        fn GetActiveWindow() -> *mut std::ffi::c_void;
        fn GetFocus() -> *mut std::ffi::c_void;
        fn SetFocus(hwnd: *mut std::ffi::c_void) -> *mut std::ffi::c_void;
    }
    unsafe {
        let active = GetActiveWindow();
        if !active.is_null() && GetFocus() != active {
            SetFocus(active);
        }
    }
}

#[cfg(not(target_os = "windows"))]
fn focus_host_window() {}

#[cfg(target_os = "windows")]
fn is_escape_pressed_for_this_process() -> bool {
    extern "system" {
        fn GetAsyncKeyState(v_key: i32) -> i16;
        fn GetForegroundWindow() -> *mut std::ffi::c_void;
        fn GetWindowThreadProcessId(hwnd: *mut std::ffi::c_void, lpdw_process_id: *mut u32)
            -> u32;
    }
    unsafe {
        if (GetAsyncKeyState(0x1B) as u16 & 0x8000) == 0 {
            return false;
        }
        let fg = GetForegroundWindow();
        if fg.is_null() {
            return false;
        }
        let mut pid: u32 = 0;
        GetWindowThreadProcessId(fg, &mut pid);
        pid == std::process::id()
    }
}

#[cfg(not(target_os = "windows"))]
fn is_escape_pressed_for_this_process() -> bool {
    false
}

#[cfg(target_os = "windows")]
fn local_hh_mm() -> String {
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
    format!("{:02}:{:02}", st.w_hour, st.w_minute)
}

#[cfg(not(target_os = "windows"))]
fn local_hh_mm() -> String {
    let secs = firebase::now_unix() % 86400;
    format!("{:02}:{:02}", secs / 3600, (secs % 3600) / 60)
}

fn open_in_browser(url: &str) {
    let _ = std::process::Command::new("cmd")
        .args(["/C", "start", "", url])
        .spawn();
}

fn build_unified_player_html(initial_state_json: &str, has_local_server: bool) -> String {
    let safe_json = initial_state_json.replace("</", "<\\/");
    let fetch_state_flag = if has_local_server { "true" } else { "false" };
    format!(
        r#"<!DOCTYPE html>
<html lang="ru">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
<meta name="referrer" content="origin" />
<style>
  * {{ box-sizing: border-box; }}
  html, body {{
    margin: 0; padding: 0; width: 100%; height: 100%;
    background: #080a0f; color: #eef3ff; overflow: hidden;
    font-family: 'Segoe UI', system-ui, -apple-system, sans-serif;
  }}
  .player-shell {{
    display: flex; flex-direction: column; width: 100%; height: 100%; background: #080a0f; overflow: hidden;
  }}
  #topBar {{
    height: 42px; flex: 0 0 42px; display: flex; align-items: center; gap: 6px;
    padding: 0 8px; background: #0e131f; border-bottom: 1px solid #1e2a44;
    overflow: hidden;
  }}
  .lbl {{
    font-size: 12px; color: #8da2c8; white-space: nowrap; flex-shrink: 0;
  }}
  select, button {{
    height: 28px; border-radius: 6px; font-size: 12px; outline: none;
    font-family: inherit;
  }}
  select {{
    background: #161d2e; color: #eaf1ff; border: 1px solid #2c3b5c;
    padding: 0 8px; cursor: pointer;
  }}
  select:hover, button:hover:not(:disabled) {{
    border-color: #00e5ff;
  }}
  #voiceSelect {{
    flex: 1 1 auto; min-width: 110px; max-width: 280px; text-overflow: ellipsis;
  }}
  .ep-group {{
    display: flex; align-items: center; gap: 4px; flex-shrink: 0;
  }}
  #episodeSelect {{
    min-width: 96px; max-width: 130px;
  }}
  #qualitySelect {{
    min-width: 68px; flex-shrink: 0;
  }}
  #mirrorSelect {{
    min-width: 118px; max-width: 168px; flex-shrink: 0;
  }}
  .nav-btn {{
    background: #161d2e; color: #cfe2ff; border: 1px solid #2c3b5c;
    padding: 0 9px; cursor: pointer; white-space: nowrap; flex-shrink: 0;
  }}
  .nav-btn:disabled {{
    opacity: 0.42; cursor: default;
  }}
  #stage {{
    position: relative; flex: 1 1 auto; min-width: 0; min-height: 0; width: 100%;
    background: #05070c; display: flex; align-items: center; justify-content: center;
    overflow: hidden;
  }}
  #hlsVideo {{
    position: absolute; inset: 0; width: 100%; height: 100%; max-width: 100%; max-height: 100%;
    background: #000; object-fit: contain; outline: none; display: none;
  }}
  #kodikFrame {{
    position: absolute; inset: 0; width: 100%; height: 100%; max-width: 100%; max-height: 100%;
    border: 0; display: none; background: #05070c;
  }}
  #statusOverlay {{
    position: absolute; inset: 0; z-index: 15; display: none;
    align-items: center; justify-content: center; flex-direction: column; gap: 10px;
    background: rgba(8, 10, 15, 0.88); padding: 18px; text-align: center;
  }}
  .status-text {{
    font-size: 13.5px; color: #c7d4ec; max-width: 460px; line-height: 1.45;
  }}
  .retry-btn {{
    background: #142c3a; color: #00e5ff; border: 1px solid #00e5ff;
    padding: 0 14px; height: 30px; cursor: pointer; font-weight: 600;
  }}
  #noticeBanner {{
    position: absolute; top: 8px; left: 50%; transform: translateX(-50%); z-index: 20;
    display: none; align-items: center; gap: 10px; max-width: calc(100% - 24px);
    background: rgba(16, 26, 44, 0.94); border: 1px solid rgba(0, 229, 255, 0.55);
    color: #b8f6ff; border-radius: 7px; padding: 6px 12px; font-size: 12px;
    box-shadow: 0 4px 14px rgba(0, 0, 0, 0.45);
  }}
  #noticeClose {{
    background: transparent; border: 0; color: #00e5ff; cursor: pointer;
    height: auto; padding: 0 2px; font-size: 13px;
  }}
  .auto-op-btn {{
    background: #161d2e; color: #9ab0d6; border: 1px solid #2c3b5c;
    padding: 0 8px; cursor: pointer; white-space: nowrap; flex-shrink: 0; font-size: 11.5px;
  }}
  .auto-op-btn.active {{
    background: #143648; color: #00e5ff; border-color: #00e5ff; font-weight: 600;
  }}
  #skipSegmentBtn {{
    position: absolute; right: 16px; bottom: 56px; z-index: 22; display: none;
    height: 36px; padding: 0 16px; border-radius: 10px; cursor: pointer;
    background: rgba(14, 24, 42, 0.72); color: #f0faff;
    backdrop-filter: blur(8px); -webkit-backdrop-filter: blur(8px);
    border: 1.5px solid rgba(56, 189, 248, 0.85); font-weight: 700; font-size: 13px;
    box-shadow: 0 4px 18px rgba(0, 0, 0, 0.45), 0 0 16px rgba(56, 189, 248, 0.32);
    transition: transform 0.14s ease, background 0.14s ease;
  }}
  #skipSegmentBtn:hover {{
    background: rgba(20, 56, 82, 0.88);
    transform: translateY(-1px);
  }}
  #nextEpOverlay {{
    position: absolute; right: 16px; bottom: 56px; z-index: 23; display: none;
    align-items: center; gap: 10px; padding: 8px 12px; border-radius: 9px;
    background: rgba(12, 18, 32, 0.92); border: 1px solid rgba(213, 0, 249, 0.7);
    color: #eef5ff; font-size: 12.5px; box-shadow: 0 4px 18px rgba(0, 0, 0, 0.55);
  }}
  #nextEpNowBtn {{
    background: #2b1644; color: #f5c8ff; border: 1px solid #d500f9;
    padding: 0 9px; height: 26px; cursor: pointer; font-weight: 600;
  }}
  #nextEpCancelBtn {{
    background: #232a3d; color: #c7d4ec; border: 1px solid #445376;
    padding: 0 9px; height: 26px; cursor: pointer;
  }}
  #trailerOverlay {{
    position: absolute; inset: 0; z-index: 30; display: none;
    flex-direction: column; background: #05070c;
  }}
  #trailerHeader {{
    height: 38px; flex: 0 0 38px; display: flex; align-items: center; justify-content: space-between;
    padding: 0 10px; background: #121728; border-bottom: 1px solid #2b385a;
  }}
  #trailerTitle {{
    font-size: 12.5px; font-weight: 600; color: #f5c8ff;
  }}
  #trailerFrame {{
    flex: 1 1 auto; width: 100%; height: 100%; border: 0; background: #000;
  }}
  #adOverlay {{
    position: absolute; inset: 0; z-index: 40; display: none; background: #080a0f;
    flex-direction: column;
  }}
  #adFrame {{
    flex: 1 1 auto; width: 100%; height: 100%; border: 0; background: #080a0f;
  }}
  #adFooterBar {{
    flex: 0 0 38px; height: 38px; display: flex; align-items: center; justify-content: space-between;
    gap: 10px; padding: 0 12px; background: #0e131f; border-top: 1px solid #1e2a44;
  }}
  #adTimerText {{
    font-size: 12px; color: #b8d4f5; font-weight: 600;
  }}
  #adPromoBtn {{
    height: 26px; padding: 0 12px; border: 0; border-radius: 7px; font-weight: 700; font-size: 11.5px; color: #0B0F19; cursor: pointer;
    background: linear-gradient(90deg, #38BDF8, #A855F7);
  }}
  #timecodeBadge {{
    font-size: 11.5px; color: #00e5ff; font-variant-numeric: tabular-nums;
    white-space: nowrap; flex-shrink: 0; padding: 0 4px; opacity: 0.92;
  }}
</style>
<script src="https://cdn.jsdelivr.net/npm/hls.js@1.5.17/dist/hls.min.js" onerror="var s=document.createElement('script');s.src='https://unpkg.com/hls.js@1.5.17/dist/hls.min.js';document.head.appendChild(s);"></script>
</head>
<body>
<div class="player-shell">
  <div id="topBar">
    <span id="voiceLbl" class="lbl">Озвучка:</span>
    <select id="voiceSelect" title="Выбор озвучки"></select>
    <div class="ep-group">
      <button id="prevEpBtn" class="nav-btn" type="button">← Пред.</button>
      <select id="episodeSelect" title="Выбор серии"></select>
      <button id="nextEpBtn" class="nav-btn" type="button">След. →</button>
    </div>
    <select id="qualitySelect" title="Качество видео" style="display:none;">
      <option value="1080">1080p</option>
      <option value="720">720p</option>
      <option value="480">480p</option>
    </select>
    <button id="autoSkipOpBtn" class="auto-op-btn" type="button" title="Автоматически пропускать опенинг">Автопропуск OP</button>
    <button id="autoNextEpBtn" class="auto-op-btn" type="button" title="Автопереход на следующую серию">Автопереход: ВКЛ</button>
    <button id="fsToggleBtn" class="nav-btn" type="button" title="Полный экран (F)">⛶</button>
    <span id="timecodeBadge" title="Текущий таймкод">00:00:00</span>
    <select id="mirrorSelect" title="Источник плеера Kodik" style="display:none;">
      <option value="kodik.ydns.eu">Kodik: kodik.ydns.eu</option>
    </select>
  </div>
  <div id="stage">
    <video id="hlsVideo" controls playsinline></video>
    <iframe id="kodikFrame" allowfullscreen allow="autoplay; fullscreen; encrypted-media; picture-in-picture" referrerpolicy="origin"></iframe>
    <button id="skipSegmentBtn" type="button">Пропустить опенинг ⏭</button>
    <div id="nextEpOverlay">
      <span id="nextEpLabel">Следующая серия через 5...</span>
      <button id="nextEpNowBtn" type="button">Сейчас ⏭</button>
      <button id="nextEpCancelBtn" type="button">Отмена</button>
    </div>
    <div id="trailerOverlay">
      <div id="trailerHeader">
        <span id="trailerTitle">🎬 Трейлер</span>
        <div style="display:flex; gap:6px;">
          <button id="trailerExternalBtn" class="nav-btn" type="button">В браузере</button>
          <button id="trailerCloseBtn" class="nav-btn" type="button">✕ Закрыть</button>
        </div>
      </div>
      <iframe id="trailerFrame" allowfullscreen allow="autoplay; fullscreen; encrypted-media; picture-in-picture" referrerpolicy="strict-origin-when-cross-origin"></iframe>
    </div>
    <div id="adOverlay">
      <iframe id="adFrame" referrerpolicy="no-referrer-when-downgrade" allow="autoplay"></iframe>
      <div id="adFooterBar">
        <span id="adTimerText">Реклама Яндекс • запуск серии через 10 с...</span>
        <button id="adPromoBtn" type="button">Убрать рекламу с Premium</button>
      </div>
    </div>
    <div id="noticeBanner">
      <span id="noticeText"></span>
      <button id="noticeClose" type="button">✕</button>
    </div>
    <div id="statusOverlay">
      <div id="statusText" class="status-text">Загрузка плеера...</div>
      <button id="retryBtn" class="retry-btn" type="button" style="display:none;">Повторить</button>
    </div>
  </div>
</div>
<script>
  window.__lainyWinFullscreen = false;
  const HAS_LOCAL_SERVER = {fetch_state_flag};
  let state = {safe_json};
  const openedAtMs = Date.now();

  const voiceSelect = document.getElementById('voiceSelect');
  const episodeSelect = document.getElementById('episodeSelect');
  const prevEpBtn = document.getElementById('prevEpBtn');
  const nextEpBtn = document.getElementById('nextEpBtn');
  const qualitySelect = document.getElementById('qualitySelect');
  const autoSkipOpBtn = document.getElementById('autoSkipOpBtn');
  const autoNextEpBtn = document.getElementById('autoNextEpBtn');
  const fsToggleBtn = document.getElementById('fsToggleBtn');
  const timecodeBadge = document.getElementById('timecodeBadge');
  const voiceLbl = document.getElementById('voiceLbl');
  function isEnUi() {{ return String(state && state.lang || '').toLowerCase() === 'en'; }}
  function trUi(ru, en) {{ return isEnUi() ? en : ru; }}
  function applyPlayerLang() {{
    const en = isEnUi();
    if (voiceLbl) voiceLbl.textContent = en ? 'Audio:' : 'Озвучка:';
    if (voiceSelect) voiceSelect.title = en ? 'Select audio' : 'Выбор озвучки';
    if (prevEpBtn) prevEpBtn.textContent = en ? '← Prev' : '← Пред.';
    if (episodeSelect) episodeSelect.title = en ? 'Select episode' : 'Выбор серии';
    if (nextEpBtn) nextEpBtn.textContent = en ? 'Next →' : 'След. →';
    if (qualitySelect) qualitySelect.title = en ? 'Video quality' : 'Качество видео';
    if (fsToggleBtn) fsToggleBtn.title = en ? 'Fullscreen (F)' : 'Полный экран (F)';
    if (timecodeBadge) timecodeBadge.title = en ? 'Current timecode' : 'Текущий таймкод';
    const nextNow = document.getElementById('nextEpNowBtn');
    const nextCancel = document.getElementById('nextEpCancelBtn');
    const trTitle = document.getElementById('trailerTitle');
    const trExt = document.getElementById('trailerExternalBtn');
    const trClose = document.getElementById('trailerCloseBtn');
    const adPromo = document.getElementById('adPromoBtn');
    const rBtn = document.getElementById('retryBtn');
    if (nextNow) nextNow.textContent = en ? 'Now ⏭' : 'Сейчас ⏭';
    if (nextCancel) nextCancel.textContent = en ? 'Cancel' : 'Отмена';
    if (trTitle) trTitle.textContent = en ? '🎬 Trailer' : '🎬 Трейлер';
    if (trExt) trExt.textContent = en ? 'In Browser' : 'В браузере';
    if (trClose) trClose.textContent = en ? '✕ Close' : '✕ Закрыть';
    if (adPromo) adPromo.textContent = en ? 'Remove ads with Premium' : 'Убрать рекламу с Premium';
    if (rBtn) rBtn.textContent = en ? 'Retry' : 'Повторить';
  }}
  applyPlayerLang();
  if (fsToggleBtn) fsToggleBtn.addEventListener('click', () => {{
    fsEpisodeSwitchGuardUntil = 0;
    togglePlayerFullscreen();
  }});
  const mirrorSelect = document.getElementById('mirrorSelect');
  const video = document.getElementById('hlsVideo');
  const kodikFrame = document.getElementById('kodikFrame');
  const skipSegmentBtn = document.getElementById('skipSegmentBtn');
  const nextEpOverlay = document.getElementById('nextEpOverlay');
  const nextEpLabel = document.getElementById('nextEpLabel');
  const nextEpNowBtn = document.getElementById('nextEpNowBtn');
  const nextEpCancelBtn = document.getElementById('nextEpCancelBtn');
  const trailerOverlay = document.getElementById('trailerOverlay');
  const trailerFrame = document.getElementById('trailerFrame');
  const trailerExternalBtn = document.getElementById('trailerExternalBtn');
  const trailerCloseBtn = document.getElementById('trailerCloseBtn');
  const statusOverlay = document.getElementById('statusOverlay');
  const statusText = document.getElementById('statusText');
  const retryBtn = document.getElementById('retryBtn');
  const noticeBanner = document.getElementById('noticeBanner');
  const noticeText = document.getElementById('noticeText');
  const noticeClose = document.getElementById('noticeClose');

  const WATCHED_PROGRESS_THRESHOLD = 0.95;

  function parseTimeSec(raw) {{
    if (raw === null || raw === undefined) return NaN;
    if (typeof raw === 'number') {{
      return Number.isFinite(raw) && raw >= 0 ? raw : NaN;
    }}
    if (typeof raw === 'string') {{
      const s = raw.trim();
      if (!s) return NaN;
      if (/^\d+(\.\d+)?$/.test(s)) {{
        const n = Number(s);
        return Number.isFinite(n) && n >= 0 ? n : NaN;
      }}
      const parts = s.split(':').map(p => Number(p.trim()));
      if ((parts.length === 2 || parts.length === 3) && parts.every(n => Number.isFinite(n) && n >= 0)) {{
        if (parts.length === 3) return parts[0] * 3600 + parts[1] * 60 + parts[2];
        return parts[0] * 60 + parts[1];
      }}
      if (s[0] === '{{') {{
        try {{ return parseTimeSec(JSON.parse(s)); }} catch (_) {{ return NaN; }}
      }}
      return NaN;
    }}
    if (typeof raw === 'object') {{
      const candidates = [raw.seconds, raw.time, raw.currentTime, raw.duration, raw.to, raw.end, raw.stop, raw.skip_to, raw.end_time, raw.value];
      for (let i = 0; i < candidates.length; i++) {{
        const parsed = parseTimeSec(candidates[i]);
        if (Number.isFinite(parsed)) return parsed;
      }}
    }}
    return NaN;
  }}

  function formatTimecode(totalSec) {{
    const sec = Math.max(0, Math.floor(Number(totalSec) || 0));
    const h = Math.floor(sec / 3600);
    const m = Math.floor((sec % 3600) / 60);
    const s = sec % 60;
    const pad = n => String(n).padStart(2, '0');
    return pad(h) + ':' + pad(m) + ':' + pad(s);
  }}

  let voices = [];
  let activeVoiceId = null;
  let activeKind = null;
  let userSelectedVoice = false;
  let lastSubframeUserPickAtMs = 0;
  let fsEpisodeSwitchGuardUntil = 0;
  let kodikAutoRestoredVoiceKey = '';
  let currentEpisode = Math.max(1, Number(state.initialEpisode) || 1);
  let pendingSeekSec = Math.max(0, Math.floor(parseTimeSec(state.initialTimeSec) || 0));
  let resumeSeekCompleted = pendingSeekSec <= 2;
  let selectedQuality = 1080;
  let hlsInstance = null;
  let lastProgressMs = 0;
  let lastKodikReportMs = 0;
  let kodikCurrentTimeSec = 0;
  let kodikDurationSec = 0;
  let kodikActiveTranslationId = (String(state.preferredSource || '').toLowerCase() === 'kodik' && state.preferredTranslationId)
    ? String(state.preferredTranslationId).trim()
    : null;
  let kodikActiveTranslationTitle = (String(state.preferredSource || '').toLowerCase() === 'kodik' && state.preferredDub)
    ? String(state.preferredDub).trim()
    : '';
  let kodikActiveEmbedUrl = '';
  let kodikFallbackRedirected = false;
  let kodikDiscoveredTranslations = [];
  let kodikReportedMaxEp = 0;
  let pendingKodikSeekSec = 0;
  let pendingKodikSeekAttempts = 0;
  let pendingKodikSeekSentAfterPlay = false;
  let lastKodikSeekSentMs = 0;
  let kodikPlayStarted = false;
  let kodikLoadStartedMs = 0;
  let pendingKodikAutoPlay = false;
  let pendingAlSeekSec = 0;
  let alSeekCleanup = null;
  let kodikEndedForEp = -1;
  let alEndedForEp = -1;
  let kodikLoadSeq = 0;
  let deferredPickTimer = null;
  let preferredWaitExpired = false;
  let noticeTimer = null;
  let activeStreamKey = '';
  let activeKodikSrc = '';
  let autoSkipOp = false;
  try {{ autoSkipOp = localStorage.getItem('lainy_auto_skip_op') === '1'; }} catch (_) {{}}
  let autoNextEp = true;
  try {{
    const savedAutoNext = localStorage.getItem('lainy_auto_next_ep');
    if (savedAutoNext === '0') autoNextEp = false;
  }} catch (_) {{}}
  let autoSkippedOpEp = -1;
  let autoSkippedKodikOpEp = -1;
  let currentSkipTargetSec = null;
  let currentSkipFallbackCmd = null;
  let watchedSentForEp = Object.create(null);
  if (Array.isArray(state.watchedEpisodes)) {{
    state.watchedEpisodes.forEach(ep => {{
      const n = Number(ep);
      if (Number.isFinite(n) && n > 0) watchedSentForEp[n] = true;
    }});
  }}
  const aniSkipCache = Object.create(null);

  function updateTimecodeBadge(sec, dur) {{
    if (!timecodeBadge) return;
    const s = Math.max(0, Math.floor(Number(sec) || 0));
    const d = Math.max(0, Math.floor(Number(dur) || 0));
    timecodeBadge.textContent = d > 0 ? (formatTimecode(s) + ' / ' + formatTimecode(d)) : formatTimecode(s);
  }}

  function getVideoDurationSec() {{
    const d = Number(video.duration);
    if (Number.isFinite(d) && d > 0) return d;
    try {{
      if (video.seekable && video.seekable.length > 0) {{
        const sEnd = Number(video.seekable.end(video.seekable.length - 1));
        if (Number.isFinite(sEnd) && sEnd > 0) return sEnd;
      }}
    }} catch (_) {{}}
    const epObj = pickAlEpisodeObject(currentEpisode);
    const metaDur = epObj ? Number(epObj.duration) : 0;
    if (Number.isFinite(metaDur) && metaDur > 0) return metaDur;
    return 0;
  }}

  function fetchAniSkipTimes(malId, epNum) {{
    const mid = Number(malId);
    const ep = Number(epNum);
    if (!Number.isFinite(mid) || mid <= 0 || !Number.isFinite(ep) || ep <= 0) return;
    const key = mid + ':' + ep;
    if (aniSkipCache[key] !== undefined) return;
    aniSkipCache[key] = null;
    const url = 'https://api.aniskip.com/v2/skip-times/' + mid + '/' + ep + '?types=op&types=ed&episodeLength=0';
    fetch(url, {{ method: 'GET' }})
      .then(resp => {{
        if (!resp.ok) return null;
        return resp.json();
      }})
      .then(data => {{
        if (!data || !data.found || !Array.isArray(data.results)) return;
        const parsed = {{ opStart: null, opEnd: null, edStart: null, edEnd: null }};
        for (const item of data.results) {{
          const iv = item && item.interval;
          if (!iv) continue;
          const st = Number(iv.startTime);
          const en = Number(iv.endTime);
          if (!Number.isFinite(st) || !Number.isFinite(en) || en <= st + 2) continue;
          if (item.skipType === 'op' && parsed.opStart === null) {{
            parsed.opStart = st;
            parsed.opEnd = en;
          }} else if (item.skipType === 'ed' && parsed.edStart === null) {{
            parsed.edStart = st;
            parsed.edEnd = en;
          }}
        }}
        if (parsed.opStart !== null || parsed.edStart !== null) {{
          aniSkipCache[key] = parsed;
        }}
      }})
      .catch(() => {{}});
  }}

  function extractEpSkipPair(epObj, kind) {{
    if (!epObj) return [null, null];
    const startKey = kind === 'op' ? 'openingStart' : 'endingStart';
    const stopKey = kind === 'op' ? 'openingStop' : 'endingStop';
    let s = parseTimeSec(epObj[startKey]);
    let e = parseTimeSec(epObj[stopKey]);
    if (Number.isFinite(s) && Number.isFinite(e) && e > s + 2) return [s, e];

    const rawNested = (epObj.skips && epObj.skips[kind === 'op' ? 'opening' : 'ending'])
      || epObj[kind === 'op' ? 'opening' : 'ending'];
    if (Array.isArray(rawNested) && rawNested.length >= 2) {{
      s = parseTimeSec(rawNested[0]);
      e = parseTimeSec(rawNested[1]);
      if (Number.isFinite(s) && Number.isFinite(e) && e > s + 2) return [s, e];
    }} else if (rawNested && typeof rawNested === 'object') {{
      s = parseTimeSec(rawNested.start != null ? rawNested.start : rawNested.from);
      e = parseTimeSec(rawNested.stop != null ? rawNested.stop : (rawNested.end != null ? rawNested.end : rawNested.to));
      if (Number.isFinite(s) && Number.isFinite(e) && e > s + 2) return [s, e];
    }}
    return [null, null];
  }}

  function getSkipIntervalsForEpisode(epNum) {{
    const eps = Array.isArray(state.alEpisodes) ? state.alEpisodes : [];
    const epObj = eps.find((e, idx) => (Number(e.ordinal) || (idx + 1)) === epNum) || null;
    const [alOpStart, alOpEnd] = extractEpSkipPair(epObj, 'op');
    const [alEdStart, alEdEnd] = extractEpSkipPair(epObj, 'ed');
    const mid = Number(state.shikimoriId);
    const cached = (Number.isFinite(mid) && mid > 0) ? aniSkipCache[mid + ':' + epNum] : null;
    if (activeKind === 'al') {{
      const opStart = alOpStart != null ? alOpStart : (cached ? cached.opStart : null);
      const opEnd = alOpEnd != null ? alOpEnd : (cached ? cached.opEnd : null);
      const edStart = alEdStart != null ? alEdStart : (cached ? cached.edStart : null);
      const edEnd = alEdEnd != null ? alEdEnd : (cached ? cached.edEnd : null);
      return {{ opStart, opEnd, edStart, edEnd }};
    }}
    const opStart = (cached && cached.opStart != null) ? cached.opStart : alOpStart;
    const opEnd = (cached && cached.opEnd != null) ? cached.opEnd : alOpEnd;
    const edStart = (cached && cached.edStart != null) ? cached.edStart : alEdStart;
    const edEnd = (cached && cached.edEnd != null) ? cached.edEnd : alEdEnd;
    return {{ opStart, opEnd, edStart, edEnd }};
  }}

  function sendKodikCommand(method, extra) {{
    try {{
      if (!kodikFrame || !kodikFrame.contentWindow) return false;
      const val = Object.assign({{ method: method }}, extra || {{}});
      kodikFrame.contentWindow.postMessage({{ key: 'kodik_player_api', value: val }}, '*');
      return true;
    }} catch (_) {{
      return false;
    }}
  }}

  function seekActivePlayer(targetSec) {{
    const sec = Math.max(0, Number(targetSec));
    if (!Number.isFinite(sec)) return false;
    if (activeKind === 'al') {{
      try {{
        if (video.readyState >= 1) {{
          video.currentTime = sec;
          return true;
        }}
      }} catch (_) {{}}
      return false;
    }}
    if (activeKind === 'kodik') {{
      const ok = sendKodikCommand('seek', {{ seconds: Math.floor(sec) }});
      if (ok) kodikCurrentTimeSec = sec;
      return ok;
    }}
    return false;
  }}

  function getEffectiveResumeSec(explicitOverride) {{
    if (explicitOverride !== null && explicitOverride !== undefined) {{
      const parsed = parseTimeSec(explicitOverride);
      return Number.isFinite(parsed) && parsed > 0 ? Math.floor(parsed) : 0;
    }}
    if (!resumeSeekCompleted && pendingSeekSec > 2) {{
      return Math.floor(pendingSeekSec);
    }}
    if (activeKind === 'kodik' && pendingKodikSeekSec > 2) {{
      return Math.floor(pendingKodikSeekSec);
    }}
    if (activeKind === 'al' && pendingAlSeekSec > 2) {{
      return Math.floor(pendingAlSeekSec);
    }}
    return 0;
  }}

  function getCurrentPreservableSec() {{
    if (activeKind === 'al') {{
      const t = Math.floor(Number(video.currentTime) || 0);
      if (t > 2) return t;
    }}
    if (activeKind === 'kodik') {{
      const t = Math.floor(Number(kodikCurrentTimeSec) || 0);
      if (t > 2) return t;
    }}
    if (!resumeSeekCompleted && pendingSeekSec > 2) return Math.floor(pendingSeekSec);
    if (pendingKodikSeekSec > 2) return Math.floor(pendingKodikSeekSec);
    if (pendingAlSeekSec > 2) return Math.floor(pendingAlSeekSec);
    return 0;
  }}

  function markResumeCompleted(sourceKind, trigger, curSec, durSec) {{
    const target = Math.floor(pendingKodikSeekSec || pendingAlSeekSec || pendingSeekSec || 0);
    pendingKodikSeekSec = 0;
    pendingAlSeekSec = 0;
    pendingSeekSec = 0;
    resumeSeekCompleted = true;
    logPlayer(
      '[LainyPlayer] resume_seek_confirmed source=' + sourceKind
      + ' trigger=' + (trigger || 'unknown')
      + ' ep=' + currentEpisode
      + ' resumeTime=' + target
      + ' currentTime=' + Math.floor(Number(curSec) || 0)
      + ' duration=' + Math.floor(Number(durSec) || 0)
    );
  }}

  function tryPendingKodikSeek(trigger, force) {{
    if (activeKind !== 'kodik' || pendingKodikSeekSec <= 2) return false;
    // Ignore short pre-roll ad bumpers (< 120s) inside Kodik so saved resumeTime is not cleared early
    if (kodikDurationSec >= 120 && pendingKodikSeekSec >= kodikDurationSec - 2) {{
      logPlayer(
        '[LainyPlayer] resume_skip_near_end source=kodik trigger=' + (trigger || 'unknown')
        + ' ep=' + currentEpisode
        + ' resumeTime=' + Math.floor(pendingKodikSeekSec)
        + ' currentTime=' + Math.floor(kodikCurrentTimeSec || 0)
        + ' duration=' + Math.floor(kodikDurationSec)
      );
      pendingKodikSeekSec = 0;
      pendingSeekSec = 0;
      resumeSeekCompleted = true;
      return false;
    }}
    if (kodikDurationSec > 0 && kodikDurationSec < 120 && pendingKodikSeekSec >= kodikDurationSec - 2) {{
      logPlayer(
        '[LainyPlayer] resume_wait_ad_bumper source=kodik trigger=' + (trigger || 'unknown')
        + ' ep=' + currentEpisode
        + ' resumeTime=' + Math.floor(pendingKodikSeekSec)
        + ' shortDuration=' + Math.floor(kodikDurationSec)
      );
      return false;
    }}
    const now = Date.now();
    if (!force && (now - lastKodikSeekSentMs < 900 || pendingKodikSeekAttempts >= 6)) {{
      if (kodikPlayStarted && pendingKodikSeekAttempts >= 6) {{
        logPlayer(
          '[LainyPlayer] resume_seek_give_up source=kodik trigger=' + (trigger || 'unknown')
          + ' ep=' + currentEpisode
          + ' resumeTime=' + Math.floor(pendingKodikSeekSec)
          + ' currentTime=' + Math.floor(kodikCurrentTimeSec || 0)
          + ' attempts=' + pendingKodikSeekAttempts
        );
        pendingKodikSeekSec = 0;
        pendingSeekSec = 0;
        resumeSeekCompleted = true;
      }}
      return false;
    }}
    const targetSec = Math.floor(pendingKodikSeekSec);
    const ok = sendKodikCommand('seek', {{ seconds: targetSec }});
    if (ok) {{
      lastKodikSeekSentMs = now;
      if (kodikPlayStarted) {{
        pendingKodikSeekAttempts += 1;
        pendingKodikSeekSentAfterPlay = true;
      }}
      logPlayer(
        '[LainyPlayer] resume_seek_sent source=kodik trigger=' + (trigger || 'unknown')
        + ' ep=' + currentEpisode
        + ' resumeTime=' + targetSec
        + ' currentTime=' + Math.floor(kodikCurrentTimeSec || 0)
        + ' duration=' + Math.floor(kodikDurationSec || 0)
        + ' playStarted=' + kodikPlayStarted
        + ' attempt=' + pendingKodikSeekAttempts
      );
    }}
    return ok;
  }}

  function markEpisodeWatchedLocallyAndIpc(epNum, timeSec, durSec, fromEnded) {{
    const ep = Number(epNum);
    if (!Number.isFinite(ep) || ep <= 0) return;
    if (!Array.isArray(state.watchedEpisodes)) state.watchedEpisodes = [];
    if (!state.watchedEpisodes.some(n => Number(n) === ep)) {{
      state.watchedEpisodes.push(ep);
      renderEpisodeSelect();
    }}
    if (watchedSentForEp[ep]) return;
    watchedSentForEp[ep] = true;
    if (fromEnded) return;
    const sFloor = Math.max(0, Math.floor(Number(timeSec) || 0));
    const dFloor = Math.max(0, Math.floor(Number(durSec) || 0));
    console.log('[LainyPlayer] 95% watched', {{ source: activeKind, anime_id: Number(state.animeId) || 0, episode: ep, sec: sFloor, duration: dFloor, percent: dFloor > 0 ? Number(((sFloor / dFloor) * 100).toFixed(1)) : 0 }});
    sendIpc({{
      type: 'episode_watched',
      source: activeKind || 'unknown',
      episode: ep,
      time: sFloor,
      duration: dFloor,
      immediate: true
    }});
  }}

  function checkWatchedThreshold(epNum, timeSec, durSec) {{
    const s = Number(timeSec);
    const d = Number(durSec);
    if (!Number.isFinite(s) || !Number.isFinite(d) || d < 30 || s <= 0) return;
    if ((s / d) >= WATCHED_PROGRESS_THRESHOLD) {{
      markEpisodeWatchedLocallyAndIpc(epNum, s, d, false);
    }}
  }}

  function evaluateSkipForTime(tSec, sourceKind) {{
    if (!Number.isFinite(tSec) || tSec < 0) return;
    const skipIv = getSkipIntervalsForEpisode(currentEpisode);
    let shownSkip = false;
    if (skipIv.opStart != null && skipIv.opEnd != null && skipIv.opEnd > skipIv.opStart + 2) {{
      if (tSec >= skipIv.opStart && tSec < skipIv.opEnd - 0.5) {{
        if (autoSkipOp && autoSkippedOpEp !== currentEpisode) {{
          if (sourceKind === 'al' && (video.readyState < 1 || video.seeking)) {{
            return;
          }}
          if (seekActivePlayer(skipIv.opEnd)) {{
            autoSkippedOpEp = currentEpisode;
            autoSkippedKodikOpEp = currentEpisode;
            const durFloor = Math.max(0, Math.floor(sourceKind === 'al' ? getVideoDurationSec() : (kodikDurationSec || 0)));
            console.log('[LainyPlayer] auto OP skip', {{ source: sourceKind, anime_id: Number(state.animeId) || 0, episode: currentEpisode, sec: Math.floor(tSec), to_sec: Math.floor(skipIv.opEnd), duration: durFloor }});
            sendIpc({{
              type: 'op_skip',
              source: sourceKind,
              episode: currentEpisode,
              from_sec: Math.max(0, Math.floor(tSec)),
              to_sec: Math.max(0, Math.floor(skipIv.opEnd)),
              duration: durFloor
            }});
            showNotice(trUi('Опенинг пропущен (', 'Intro skipped (') + formatTimecode(skipIv.opEnd) + ')');
            hideSkipSegmentBtn();
            return;
          }}
        }}
        currentSkipTargetSec = skipIv.opEnd;
        currentSkipFallbackCmd = null;
        skipSegmentBtn.textContent = trUi('Пропустить опенинг ⏭', 'Skip Intro ⏭');
        skipSegmentBtn.style.display = 'inline-block';
        shownSkip = true;
      }}
    }}
    if (!shownSkip && skipIv.edStart != null && skipIv.edEnd != null && skipIv.edEnd > skipIv.edStart + 2) {{
      if (tSec >= skipIv.edStart && tSec < skipIv.edEnd - 0.5) {{
        currentSkipTargetSec = skipIv.edEnd;
        currentSkipFallbackCmd = null;
        skipSegmentBtn.textContent = trUi('Пропустить эндинг ⏭', 'Skip Outro ⏭');
        skipSegmentBtn.style.display = 'inline-block';
        shownSkip = true;
      }}
    }}
    if (!shownSkip && (sourceKind === 'al' || !currentSkipFallbackCmd)) {{
      hideSkipSegmentBtn();
    }}
  }}

  function handleKodikSkipButton(rawVal) {{
    if (activeKind !== 'kodik') return;
    const info = (rawVal && typeof rawVal === 'object') ? rawVal : {{ type: String(rawVal || '') }};
    if (info.visible === false || info.show === false || info.hidden === true || rawVal === false || rawVal === null) {{
      hideSkipSegmentBtn();
      return;
    }}
    const kindStr = String(info.type || info.button || info.title || info.label || info.segment || '').toLowerCase();
    const isEnding = kindStr.indexOf('end') !== -1 || kindStr.indexOf('outro') !== -1 || kindStr.indexOf('эндинг') !== -1 || kindStr === 'ed';
    const isOpening = !isEnding && (
      kindStr === ''
      || kindStr.indexOf('open') !== -1
      || kindStr.indexOf('intro') !== -1
      || kindStr.indexOf('опенинг') !== -1
      || kindStr.indexOf('заставк') !== -1
      || kindStr === 'op'
      || rawVal === true
    );
    const explicitTarget = parseTimeSec(
      info.to != null ? info.to
      : (info.end != null ? info.end
      : (info.stop != null ? info.stop
      : (info.skip_to != null ? info.skip_to
      : (info.seconds != null ? info.seconds : info.time))))
    );
    const skipIv = getSkipIntervalsForEpisode(currentEpisode);
    const targetSec = Number.isFinite(explicitTarget) && explicitTarget > kodikCurrentTimeSec + 1
      ? explicitTarget
      : (isOpening ? skipIv.opEnd : skipIv.edEnd);

    if (isOpening && autoSkipOp && autoSkippedKodikOpEp !== currentEpisode) {{
      autoSkippedKodikOpEp = currentEpisode;
      autoSkippedOpEp = currentEpisode;
      const toFloor = (targetSec != null && Number.isFinite(targetSec)) ? Math.floor(targetSec) : 0;
      const durFloor = Math.max(0, Math.floor(kodikDurationSec || 0));
      if (targetSec != null && Number.isFinite(targetSec) && targetSec > kodikCurrentTimeSec + 1) {{
        sendKodikCommand('seek', {{ seconds: toFloor }});
        showNotice(trUi('Опенинг пропущен (', 'Intro skipped (') + formatTimecode(targetSec) + ')');
      }} else {{
        sendKodikCommand('skip_button');
        showNotice(trUi('Опенинг пропущен', 'Intro skipped'));
      }}
      sendIpc({{
        type: 'op_skip',
        source: 'kodik',
        episode: currentEpisode,
        from_sec: Math.max(0, Math.floor(kodikCurrentTimeSec || 0)),
        to_sec: toFloor,
        duration: durFloor
      }});
      hideSkipSegmentBtn();
      return;
    }}

    if (targetSec != null && Number.isFinite(targetSec)) {{
      currentSkipTargetSec = targetSec;
      currentSkipFallbackCmd = null;
      skipSegmentBtn.textContent = isEnding ? trUi('Пропустить эндинг ⏭', 'Skip Outro ⏭') : trUi('Пропустить опенинг ⏭', 'Skip Intro ⏭');
      skipSegmentBtn.style.display = 'inline-block';
    }} else if (isOpening || isEnding) {{
      currentSkipTargetSec = null;
      currentSkipFallbackCmd = 'skip_button';
      skipSegmentBtn.textContent = isEnding ? trUi('Пропустить эндинг ⏭', 'Skip Outro ⏭') : trUi('Пропустить опенинг ⏭', 'Skip Intro ⏭');
      skipSegmentBtn.style.display = 'inline-block';
    }}
  }}

  let nextEpTimer = null;
  let nextEpCountdown = 0;
  let nextEpCancelledForEp = -1;
  let trailerWatchUrl = '';

  const KODIK_MIRRORS = ['kodik.ydns.eu'];
  let activeKodikMirror = KODIK_MIRRORS[0];
  if (mirrorSelect) {{
    mirrorSelect.value = activeKodikMirror;
  }}

  function rewriteKodikMirror(rawUrl, _mirrorHost) {{
    let s = (rawUrl || '').trim();
    if (!s) return '';
    if (s.indexOf('//') === 0) s = 'https:' + s;
    return s;
  }}

  function syncAutoSkipBtn() {{
    autoSkipOpBtn.classList.toggle('active', autoSkipOp);
    autoSkipOpBtn.textContent = autoSkipOp ? trUi('Автопропуск OP: ВКЛ', 'Auto-skip OP: ON') : trUi('Автопропуск OP', 'Auto-skip OP');
  }}
  syncAutoSkipBtn();
  autoSkipOpBtn.addEventListener('click', () => {{
    autoSkipOp = !autoSkipOp;
    try {{ localStorage.setItem('lainy_auto_skip_op', autoSkipOp ? '1' : '0'); }} catch (_) {{}}
    syncAutoSkipBtn();
    if (autoSkipOp) {{
      autoSkippedOpEp = -1;
      autoSkippedKodikOpEp = -1;
      if (activeKind === 'al' && video.readyState >= 1) {{
        evaluateSkipForTime(Number(video.currentTime) || 0, 'al');
      }} else if (activeKind === 'kodik') {{
        evaluateSkipForTime(kodikCurrentTimeSec, 'kodik');
      }}
    }}
  }});
  function syncAutoNextBtn() {{
    if (!autoNextEpBtn) return;
    autoNextEpBtn.classList.toggle('active', autoNextEp);
    const isEnLang = String(state.lang || '').toLowerCase() === 'en';
    autoNextEpBtn.textContent = isEnLang
      ? (autoNextEp ? 'Auto-next: ON' : 'Auto-next: OFF')
      : (autoNextEp ? trUi('Автопереход: ВКЛ', 'Auto-next: ON') : trUi('Автопереход: ВЫКЛ', 'Auto-next: OFF'));
  }}
  syncAutoNextBtn();
  if (autoNextEpBtn) {{
    autoNextEpBtn.addEventListener('click', () => {{
      autoNextEp = !autoNextEp;
      try {{ localStorage.setItem('lainy_auto_next_ep', autoNextEp ? '1' : '0'); }} catch (_) {{}}
      syncAutoNextBtn();
      if (!autoNextEp) {{
        cancelAutoNextCountdown(false);
      }}
    }});
  }}
  if (mirrorSelect) {{
    mirrorSelect.addEventListener('change', () => {{
      const picked = mirrorSelect.value;
      if (KODIK_MIRRORS.indexOf(picked) === -1) return;
      activeKodikMirror = picked;
      try {{ localStorage.setItem('lainy_kodik_mirror', activeKodikMirror); }} catch (_) {{}}
      showNotice(trUi('Зеркало Kodik: ', 'Kodik mirror: ') + activeKodikMirror);
      const v = voices.find(item => item.id === activeVoiceId);
      if (v && v.kind === 'kodik') {{
        const preservedSec = getCurrentPreservableSec();
        playKodik(v, true, {{ resumeTime: preservedSec }});
      }}
    }});
  }}

  function hideSkipSegmentBtn() {{
    currentSkipTargetSec = null;
    currentSkipFallbackCmd = null;
    skipSegmentBtn.style.display = 'none';
  }}

  function cancelAutoNextCountdown(markCancelled) {{
    if (nextEpTimer) {{
      clearInterval(nextEpTimer);
      nextEpTimer = null;
    }}
    nextEpCountdown = 0;
    nextEpOverlay.style.display = 'none';
    if (markCancelled) {{
      nextEpCancelledForEp = currentEpisode;
    }}
  }}

  function getNextEpisodeNumber() {{
    const v = getActiveVoice();
    if (v && v.kind === 'al' && Array.isArray(state.alEpisodes) && state.alEpisodes.length > 0) {{
      const ords = state.alEpisodes.map((ep, idx) => Number(ep.ordinal) || (idx + 1));
      const pos = ords.indexOf(currentEpisode);
      if (pos >= 0 && pos + 1 < ords.length) return ords[pos + 1];
      const nextHigher = ords.find(n => n > currentEpisode);
      return nextHigher || null;
    }}
    const maxEp = computeMaxEpisodes();
    return currentEpisode < maxEp ? (currentEpisode + 1) : null;
  }}

  function hasNextEpisode() {{
    return getNextEpisodeNumber() !== null;
  }}

  function triggerAutoNextEpisode(nextNum, secFloor, durFloor, sourceKind) {{
    console.log('[LainyPlayer] auto_next', {{ source: sourceKind, anime_id: Number(state.animeId) || 0, episode: currentEpisode, next_episode: nextNum, sec: secFloor, duration: durFloor }});
    sendIpc({{
      type: 'auto_next',
      source: sourceKind || activeKind || 'unknown',
      episode: currentEpisode,
      next_episode: nextNum,
      time: secFloor,
      duration: durFloor
    }});
    switchEpisode(nextNum, {{ autoPlay: true, reason: 'auto_next' }});
  }}

  function startAutoNextCountdown(startFromSec) {{
    if (!autoNextEp) return;
    const nextNum = getNextEpisodeNumber();
    if (nextNum === null || nextEpCancelledForEp === currentEpisode) return;
    if (nextEpTimer) return;
    nextEpCountdown = Math.max(1, Math.min(5, Math.ceil(startFromSec || 5)));
    nextEpLabel.textContent = trUi('Следующая серия через ', 'Next episode in ') + nextEpCountdown + '...';
    nextEpOverlay.style.display = 'flex';
    nextEpTimer = setInterval(() => {{
      nextEpCountdown -= 1;
      if (nextEpCountdown <= 0) {{
        cancelAutoNextCountdown(false);
        const curT = activeKind === 'al' ? Math.max(0, Math.floor(Number(video.currentTime) || 0)) : Math.max(0, Math.floor(kodikCurrentTimeSec || 0));
        const curD = activeKind === 'al' ? Math.max(0, Math.floor(getVideoDurationSec())) : Math.max(0, Math.floor(kodikDurationSec || 0));
        triggerAutoNextEpisode(nextNum, curT, curD, activeKind || 'unknown');
      }} else {{
        nextEpLabel.textContent = trUi('Следующая серия через ', 'Next episode in ') + nextEpCountdown + '...';
      }}
    }}, 1000);
  }}

  nextEpCancelBtn.addEventListener('click', () => cancelAutoNextCountdown(true));
  nextEpNowBtn.addEventListener('click', () => {{
    const nextNum = getNextEpisodeNumber();
    cancelAutoNextCountdown(false);
    if (nextNum !== null) {{
      const curT = activeKind === 'al' ? Math.max(0, Math.floor(Number(video.currentTime) || 0)) : Math.max(0, Math.floor(kodikCurrentTimeSec || 0));
      const curD = activeKind === 'al' ? Math.max(0, Math.floor(getVideoDurationSec())) : Math.max(0, Math.floor(kodikDurationSec || 0));
      triggerAutoNextEpisode(nextNum, curT, curD, activeKind || 'unknown');
    }}
  }});

  skipSegmentBtn.addEventListener('click', () => {{
    if (currentSkipTargetSec !== null && Number.isFinite(currentSkipTargetSec)) {{
      seekActivePlayer(currentSkipTargetSec);
      hideSkipSegmentBtn();
    }} else if (currentSkipFallbackCmd && activeKind === 'kodik') {{
      sendKodikCommand(currentSkipFallbackCmd);
      hideSkipSegmentBtn();
    }}
  }});

  window.__lainyOpenTrailer = function(embedUrl, watchUrl) {{
    trailerWatchUrl = watchUrl || embedUrl || '';
    try {{ video.pause(); }} catch (_) {{}}
    trailerFrame.src = embedUrl || watchUrl || 'about:blank';
    trailerOverlay.style.display = 'flex';
  }};
  window.__lainyCloseTrailer = function() {{
    trailerOverlay.style.display = 'none';
    trailerFrame.src = 'about:blank';
  }};
  trailerCloseBtn.addEventListener('click', window.__lainyCloseTrailer);
  trailerExternalBtn.addEventListener('click', () => {{
    if (trailerWatchUrl) {{
      sendIpc({{ type: 'open_external', browser_url: trailerWatchUrl }});
    }}
  }});

  function sendIpc(payload) {{
    try {{
      if (typeof payload === 'string') {{
        window.ipc?.postMessage(payload);
      }} else {{
        window.ipc?.postMessage(JSON.stringify(payload));
      }}
    }} catch (_) {{}}
  }}

  function logPlayer(msg) {{
    console.log(msg);
    sendIpc({{ type: 'debug_log', message: String(msg || '') }});
  }}

  function showNotice(msg) {{
    noticeText.textContent = msg;
    noticeBanner.style.display = 'flex';
    if (noticeTimer) clearTimeout(noticeTimer);
    noticeTimer = setTimeout(() => {{
      noticeBanner.style.display = 'none';
    }}, 7000);
  }}

  noticeClose.addEventListener('click', () => {{
    noticeBanner.style.display = 'none';
    if (noticeTimer) clearTimeout(noticeTimer);
  }});

  function showStatus(msg, showRetry) {{
    statusText.textContent = msg;
    retryBtn.style.display = showRetry ? 'inline-block' : 'none';
    statusOverlay.style.display = 'flex';
  }}

  function hideStatus() {{
    statusOverlay.style.display = 'none';
  }}

  function buildVoices(st) {{
    const list = [];
    const shId = Number(st.shikimoriId) > 0 ? Number(st.shikimoriId) : 0;
    const fallbackFindUrl = shId > 0 ? ('https://kodik.ydns.eu/?shikimoriID=' + shId + '&noEmbed') : '';
    const mirrorFindUrl = fallbackFindUrl;
    const alEps = Array.isArray(st.alEpisodes) ? st.alEpisodes : [];
    const hasAl = alEps.length > 0;
    const kodikList = Array.isArray(st.kodikTranslations) ? st.kodikTranslations : [];
    kodikList.forEach((tr, idx) => {{
      let lbl = (tr.title || (trUi('Озвучка #', 'Audio #') + (idx + 1))).trim();
      const low = lbl.toLowerCase();
      if (hasAl && (low.indexOf('anilibria') !== -1 || low.indexOf('анилибри') !== -1 || low.indexOf('aniliberty') !== -1)) {{
        lbl = lbl + ' (Kodik)';
      }}
      const normUrl = rewriteKodikMirror(tr.embedUrl, activeKodikMirror);
      const trId = tr.translationId !== undefined && tr.translationId !== null && String(tr.translationId).trim() !== ''
        ? String(tr.translationId).trim()
        : null;
      list.push({{
        id: 'kodik:' + (trId ? ('tr:' + trId + ':') : (idx + ':')) + tr.embedUrl,
        kind: 'kodik',
        label: lbl,
        embedUrl: normUrl,
        translationId: trId,
        fallbackEmbedUrl: fallbackFindUrl || normUrl,
        episodesCount: Number(tr.episodesCount) || 0,
        isMovie: !!tr.isMovie,
        isFallback: !!tr.isFallbackFindPlayer
      }});
    }});
    if (shId > 0 && !st.loadingKodik && !list.some(v => v.kind === 'kodik' && (v.isFallback || v.label === 'Kodik (Все озвучки)'))) {{
      list.push({{
        id: 'kodik:all:' + shId,
        kind: 'kodik',
        label: 'Kodik (Все озвучки)',
        embedUrl: fallbackFindUrl,
        translationId: null,
        fallbackEmbedUrl: mirrorFindUrl,
        episodesCount: 0,
        isMovie: false,
        isFallback: true
      }});
    }}
    if (hasAl) {{
      list.push({{
        id: 'al',
        kind: 'al',
        label: 'AniLiberty (1080p HLS)',
        episodesCount: alEps.length,
        isMovie: false
      }});
    }}
    return list;
  }}

  function canonicalKodikBaseUrl(rawUrl) {{
    let s = rewriteKodikMirror(rawUrl || '', activeKodikMirror);
    if (!s) return '';
    const q = s.indexOf('?');
    if (q >= 0) s = s.slice(0, q);
    const h = s.indexOf('#');
    if (h >= 0) s = s.slice(0, h);
    return s.replace(/\/+$/, '');
  }}

  function kodikMediaPathKey(rawUrl) {{
    const s = canonicalKodikBaseUrl(rawUrl).toLowerCase();
    if (!s) return '';
    const m = s.match(/\/(serial|video|seria)\/([^\/?#]+)\/([^\/?#]+)/);
    return m ? ('/' + m[1] + '/' + m[2] + '/' + m[3]) : '';
  }}

  function isKodikContainerUrl(rawUrl) {{
    const low = canonicalKodikBaseUrl(rawUrl).toLowerCase();
    return low.indexOf('/serial/') !== -1 || low.indexOf('/video/') !== -1;
  }}

  function isDirectKodikMediaUrl(rawUrl) {{
    const low = canonicalKodikBaseUrl(rawUrl).toLowerCase();
    return low.indexOf('/serial/') !== -1 || low.indexOf('/video/') !== -1 || low.indexOf('/seria/') !== -1;
  }}

  function isGenericFallbackVoiceLabel(lbl) {{
    const s = String(lbl || '').trim().toLowerCase();
    return !s || s === 'kodik (все озвучки)' || s === 'kodik';
  }}

  function normalizeDubKey(raw) {{
    return String(raw || '')
      .trim()
      .toLowerCase()
      .replace(/\s*\(субтитры\)\s*/g, '')
      .replace(/\s*\(subtitles?\)\s*/g, '')
      .replace(/\s*\(kodik\)\s*/g, '')
      .replace(/\s*\[[^\]]*(?:эп|сер|ep)[^\]]*\]\s*/gi, '')
      .replace(/\s*\([^)]*(?:эп|сер|ep)[^)]*\)\s*/gi, '')
      .replace(/\s+/g, ' ')
      .trim();
  }}

  function getPreferredSource() {{
    const raw = String(state.preferredSource || '').trim().toLowerCase();
    if (raw === 'kodik') return 'kodik';
    if (raw === 'anilibria' || raw === 'aniliberty' || raw === 'al') return 'anilibria';
    return 'kodik';
  }}

  function findPreferredKodikVoice() {{
    const cleanTrId = String(state.preferredTranslationId || '').trim();
    if (cleanTrId) {{
      const byId = voices.find(v => v.kind === 'kodik' && !v.isFallback && v.translationId && String(v.translationId).trim() === cleanTrId);
      if (byId) return byId;
    }}
    const p = String(state.preferredDub || '').trim().toLowerCase();
    if (!p || isGenericFallbackVoiceLabel(p)) return null;
    let found = voices.find(v => v.kind === 'kodik' && !v.isFallback && v.label.trim().toLowerCase() === p);
    if (found) return found;
    const basePref = normalizeDubKey(p);
    if (basePref) {{
      found = voices.find(v => {{
        if (v.kind !== 'kodik' || v.isFallback) return false;
        const vl = normalizeDubKey(v.label);
        return vl === basePref || vl.indexOf(basePref) === 0 || basePref.indexOf(vl) === 0;
      }});
    }}
    return found || null;
  }}

  function findVoiceByPreferredDub(pref) {{
    if (getPreferredSource() === 'kodik') {{
      return findPreferredKodikVoice();
    }}
    return voices.find(v => v.kind === 'al') || null;
  }}

  function findMatchingKodikVoice(trId, trTitle, trEmbedUrl) {{
    const cleanId = trId !== undefined && trId !== null ? String(trId).trim() : '';
    if (cleanId) {{
      const byId = voices.find(v => v.kind === 'kodik' && !v.isFallback && v.translationId && String(v.translationId).trim() === cleanId);
      if (byId) return byId;
    }}
    const targetPathKey = kodikMediaPathKey(trEmbedUrl);
    const baseTarget = canonicalKodikBaseUrl(trEmbedUrl);
    if (targetPathKey || (baseTarget && isDirectKodikMediaUrl(baseTarget))) {{
      const byUrl = voices.find(v => {{
        if (v.kind !== 'kodik' || v.isFallback) return false;
        if (targetPathKey && kodikMediaPathKey(v.embedUrl) === targetPathKey) return true;
        if (baseTarget && canonicalKodikBaseUrl(v.embedUrl) === baseTarget) return true;
        return false;
      }});
      if (byUrl) return byUrl;
    }}
    const cleanTitle = String(trTitle || '').trim();
    if (cleanTitle && !isGenericFallbackVoiceLabel(cleanTitle)) {{
      const tLow = cleanTitle.toLowerCase();
      let byTitle = voices.find(v => v.kind === 'kodik' && !v.isFallback && v.label.trim().toLowerCase() === tLow);
      if (byTitle) return byTitle;
      const tKey = normalizeDubKey(cleanTitle);
      if (tKey) {{
        byTitle = voices.find(v => v.kind === 'kodik' && !v.isFallback && normalizeDubKey(v.label) === tKey);
        if (byTitle) return byTitle;
      }}
    }}
    return null;
  }}

  function findDiscoveredKodikTranslation(trId, trTitle, trEmbedUrl) {{
    const list = Array.isArray(kodikDiscoveredTranslations) ? kodikDiscoveredTranslations : [];
    if (list.length === 0) return null;
    const cleanId = trId !== undefined && trId !== null ? String(trId).trim() : '';
    if (cleanId) {{
      const byId = list.find(t => t && t.id && String(t.id).trim() === cleanId);
      if (byId) return byId;
    }}
    const targetPathKey = kodikMediaPathKey(trEmbedUrl);
    const baseTarget = canonicalKodikBaseUrl(trEmbedUrl);
    if (targetPathKey || (baseTarget && isDirectKodikMediaUrl(baseTarget))) {{
      const byUrl = list.find(t => {{
        if (!t || !t.embedUrl) return false;
        if (targetPathKey && kodikMediaPathKey(t.embedUrl) === targetPathKey) return true;
        return baseTarget && canonicalKodikBaseUrl(t.embedUrl) === baseTarget;
      }});
      if (byUrl) return byUrl;
    }}
    const cleanTitle = String(trTitle || '').trim();
    if (cleanTitle && !isGenericFallbackVoiceLabel(cleanTitle)) {{
      const tKey = normalizeDubKey(cleanTitle);
      const byTitle = list.find(t => t && t.title && (t.title.trim().toLowerCase() === cleanTitle.toLowerCase() || (tKey && normalizeDubKey(t.title) === tKey)));
      if (byTitle) return byTitle;
    }}
    return null;
  }}

  function resolveEffectiveKodikVoice(voiceObj) {{
    let baseUrl = voiceObj ? (voiceObj.embedUrl || '') : '';
    const activeTrId = kodikActiveTranslationId ? String(kodikActiveTranslationId).trim() : '';
    const voiceTrId = (voiceObj && !voiceObj.isFallback && voiceObj.translationId)
      ? String(voiceObj.translationId).trim()
      : '';
    const stateTrId = (getPreferredSource() === 'kodik' && state.preferredTranslationId)
      ? String(state.preferredTranslationId).trim()
      : '';
    let trId = activeTrId || voiceTrId || stateTrId;

    const activeTitle = !isGenericFallbackVoiceLabel(kodikActiveTranslationTitle)
      ? String(kodikActiveTranslationTitle || '').trim()
      : '';
    const voiceTitle = (voiceObj && !voiceObj.isFallback) ? String(voiceObj.label || '').trim() : '';
    const stateTitle = (getPreferredSource() === 'kodik' && !isGenericFallbackVoiceLabel(state.preferredDub))
      ? String(state.preferredDub || '').trim()
      : '';
    const trIdDiffersFromVoice = !!(activeTrId && voiceTrId && activeTrId !== voiceTrId);
    const titleDiffersFromVoice = !!(activeTitle && voiceTitle && normalizeDubKey(activeTitle) && normalizeDubKey(activeTitle) !== normalizeDubKey(voiceTitle));
    let trTitle = (voiceObj && !voiceObj.isFallback && !trIdDiffersFromVoice && !titleDiffersFromVoice)
      ? (voiceTitle || activeTitle || stateTitle)
      : (activeTitle || voiceTitle || stateTitle);

    let isMovie = !!(voiceObj && voiceObj.isMovie);
    let isFallback = !!(voiceObj && voiceObj.isFallback);

    const hasOverride = isFallback || trIdDiffersFromVoice || titleDiffersFromVoice;
    const matchedVoice = findMatchingKodikVoice(trId, trTitle, kodikActiveEmbedUrl);
    if (matchedVoice && (hasOverride || matchedVoice.id !== (voiceObj && voiceObj.id))) {{
      baseUrl = matchedVoice.embedUrl || baseUrl;
      trId = matchedVoice.translationId || trId;
      trTitle = matchedVoice.label || trTitle;
      isMovie = !!matchedVoice.isMovie;
      isFallback = false;
    }} else if (hasOverride) {{
      const disc = findDiscoveredKodikTranslation(trId, trTitle, kodikActiveEmbedUrl);
      if (disc && isKodikContainerUrl(disc.embedUrl)) {{
        baseUrl = disc.embedUrl;
        trId = disc.id || trId;
        trTitle = disc.title || trTitle;
        isMovie = !!disc.isMovie || baseUrl.toLowerCase().indexOf('/video/') !== -1;
        isFallback = false;
      }} else if (isKodikContainerUrl(kodikActiveEmbedUrl)) {{
        baseUrl = kodikActiveEmbedUrl;
        isMovie = baseUrl.toLowerCase().indexOf('/video/') !== -1;
        isFallback = false;
      }}
    }}
    return {{ baseUrl, translationId: trId || null, translationTitle: trTitle, isMovie, isFallback }};
  }}

  function extractKodikTranslationFromPayload(val, fullMsg) {{
    const primary = (val && typeof val === 'object') ? val : null;
    const secondary = (fullMsg && typeof fullMsg === 'object' && fullMsg !== primary) ? fullMsg : null;
    if (!primary && !secondary) return null;
    const pTr = (primary && primary.translation && typeof primary.translation === 'object') ? primary.translation : null;
    const sTr = (secondary && secondary.translation && typeof secondary.translation === 'object') ? secondary.translation : null;
    const trObj = pTr || sTr;
    const rawId = (primary ? (primary.translation_id ?? primary.translationId) : null)
      ?? (trObj ? (trObj.id ?? trObj.translation_id) : null)
      ?? (secondary ? (secondary.translation_id ?? secondary.translationId) : null);
    let trId = (rawId !== undefined && rawId !== null && String(rawId).trim() !== '') ? String(rawId).trim() : '';
    const rawTitle = (trObj && (trObj.title || trObj.name))
      || (primary && (primary.translation_title || primary.translationTitle || (typeof primary.translation === 'string' ? primary.translation : '')))
      || (secondary && (secondary.translation_title || secondary.translationTitle || (typeof secondary.translation === 'string' ? secondary.translation : '')))
      || '';
    const trTitle = String(rawTitle || '').trim();
    let trEmbedUrl = '';
    const rawLink = (primary && (primary.link || primary.url || primary.embed_url || primary.embedUrl))
      || (trObj && (trObj.link || trObj.url))
      || (secondary && (secondary.link || secondary.url || secondary.embed_url || secondary.embedUrl))
      || '';
    if (rawLink) {{
      const linkStr = String(rawLink).trim();
      if (!trId) {{
        const qMatch = linkStr.match(/[?&]translation_id=([^&#]+)/i);
        if (qMatch && qMatch[1]) {{
          try {{ trId = decodeURIComponent(qMatch[1]).trim(); }} catch (_) {{ trId = qMatch[1].trim(); }}
        }}
      }}
      if (isDirectKodikMediaUrl(linkStr)) {{
        trEmbedUrl = canonicalKodikBaseUrl(linkStr);
      }}
    }}
    if (!trEmbedUrl) {{
      const mid = (primary && primary.media_id) || (secondary && secondary.media_id);
      const mhash = (primary && primary.media_hash) || (secondary && secondary.media_hash);
      if (mid && mhash) {{
        const mtype = String((primary && primary.media_type) || (secondary && secondary.media_type) || 'serial').trim() || 'serial';
        trEmbedUrl = 'https://kodikplayer.com/' + mtype + '/' + String(mid).trim() + '/' + String(mhash).trim() + '/720p';
      }}
    }}
    if (!trId && !trTitle && !trEmbedUrl) return null;
    return {{ trId, trTitle, trEmbedUrl }};
  }}

  function syncKodikTranslationSelection(trId, trTitle, trEmbedUrl, discoveredList, opts) {{
    const options = opts || {{}};
    const fromUserChange = !!options.fromUserChange;
    const forceSave = !!options.forceSave;
    if (Array.isArray(discoveredList) && discoveredList.length > 0) {{
      kodikDiscoveredTranslations = discoveredList.filter(t => t && (t.id || t.embedUrl || t.title));
    }}
    if (activeKind !== 'kodik') return;
    const cleanId = trId !== undefined && trId !== null ? String(trId).trim() : '';
    const cleanTitle = String(trTitle || '').trim();
    const rawDirectUrl = isDirectKodikMediaUrl(trEmbedUrl) ? canonicalKodikBaseUrl(trEmbedUrl) : '';
    const containerUrl = isKodikContainerUrl(rawDirectUrl) ? rawDirectUrl : '';

    const prevPrefSource = getPreferredSource();
    const prevPrefDub = String(state.preferredDub || '').trim();
    const prevPrefTrId = String(state.preferredTranslationId || '').trim();
    const hasSavedKodikPref = prevPrefSource === 'kodik' && !!(prevPrefTrId || (prevPrefDub && !isGenericFallbackVoiceLabel(prevPrefDub)));
    if (fromUserChange) {{
      lastSubframeUserPickAtMs = Date.now();
    }}

    // Prevent initial default dub of Kodik iframe (or fallback kodik.ydns.eu) from overwriting a restored saved dub
    const activeV = getActiveVoice();
    const idMatchesSaved = !!(cleanId && prevPrefTrId && cleanId === prevPrefTrId);
    const titleMatchesSaved = !!(cleanTitle && prevPrefDub && normalizeDubKey(cleanTitle) === normalizeDubKey(prevPrefDub));
    if (!fromUserChange && !userSelectedVoice && hasSavedKodikPref && !idMatchesSaved && !titleMatchesSaved) {{
      const wantedVoice = findPreferredKodikVoice();
      if (wantedVoice && !wantedVoice.isFallback && wantedVoice.id !== activeVoiceId) {{
        const restoreKey = String(state.token || '') + '|' + wantedVoice.id;
        if (kodikAutoRestoredVoiceKey !== restoreKey) {{
          kodikAutoRestoredVoiceKey = restoreKey;
          logPlayer('[LainyPlayer] kodik_auto_restore_saved_voice id=' + wantedVoice.id + ' dub=' + wantedVoice.label);
          activateVoice(wantedVoice.id, {{
            userAction: false,
            forceReload: true,
            resumeTime: pendingKodikSeekSec > 2 ? pendingKodikSeekSec : undefined,
            autoPlay: pendingKodikAutoPlay
          }});
        }}
        return;
      }}
      const wantedDisc = findDiscoveredKodikTranslation(prevPrefTrId, prevPrefDub, '');
      if (wantedDisc && isKodikContainerUrl(wantedDisc.embedUrl) && !kodikFallbackRedirected) {{
        kodikFallbackRedirected = true;
        if (wantedDisc.id) kodikActiveTranslationId = String(wantedDisc.id).trim();
        if (wantedDisc.title && !isGenericFallbackVoiceLabel(wantedDisc.title)) kodikActiveTranslationTitle = wantedDisc.title;
        kodikActiveEmbedUrl = canonicalKodikBaseUrl(wantedDisc.embedUrl);
        logPlayer('[LainyPlayer] kodik_fallback_redirect_saved trId=' + (kodikActiveTranslationId || '') + ' dub=' + (kodikActiveTranslationTitle || '') + ' url=' + kodikActiveEmbedUrl);
        playKodik(activeV, true, {{
          resumeTime: pendingKodikSeekSec > 2 ? pendingKodikSeekSec : undefined,
          autoPlay: pendingKodikAutoPlay
        }});
        return;
      }}
      // Never overwrite the saved preference with an unrequested initial default translation!
      return;
    }}

    let changed = false;
    if (cleanId && kodikActiveTranslationId !== cleanId) {{
      kodikActiveTranslationId = cleanId;
      changed = true;
    }}
    if (cleanTitle && !isGenericFallbackVoiceLabel(cleanTitle) && kodikActiveTranslationTitle !== cleanTitle) {{
      kodikActiveTranslationTitle = cleanTitle;
      changed = true;
    }}
    if (containerUrl && kodikActiveEmbedUrl !== containerUrl) {{
      kodikActiveEmbedUrl = containerUrl;
      changed = true;
    }}

    const matchedVoice = findMatchingKodikVoice(cleanId, cleanTitle, rawDirectUrl)
      || findMatchingKodikVoice(
        cleanId || kodikActiveTranslationId,
        cleanTitle || kodikActiveTranslationTitle,
        rawDirectUrl || kodikActiveEmbedUrl
      );
    if (matchedVoice) {{
      if (matchedVoice.translationId && kodikActiveTranslationId !== matchedVoice.translationId) {{
        kodikActiveTranslationId = matchedVoice.translationId;
        changed = true;
      }}
      if (!isGenericFallbackVoiceLabel(matchedVoice.label) && kodikActiveTranslationTitle !== matchedVoice.label) {{
        kodikActiveTranslationTitle = matchedVoice.label;
        changed = true;
      }}
      if (isKodikContainerUrl(matchedVoice.embedUrl)) {{
        const mvUrl = canonicalKodikBaseUrl(matchedVoice.embedUrl);
        if (kodikActiveEmbedUrl !== mvUrl) {{
          kodikActiveEmbedUrl = mvUrl;
          changed = true;
        }}
      }}
      if (activeVoiceId !== matchedVoice.id) {{
        activeVoiceId = matchedVoice.id;
        renderVoiceSelect();
        renderEpisodeSelect();
        changed = true;
      }}
    }} else if (kodikActiveTranslationId || kodikActiveTranslationTitle || rawDirectUrl) {{
      const disc = findDiscoveredKodikTranslation(cleanId, cleanTitle, rawDirectUrl)
        || findDiscoveredKodikTranslation(
          cleanId || kodikActiveTranslationId,
          cleanTitle || kodikActiveTranslationTitle,
          rawDirectUrl || kodikActiveEmbedUrl
        );
      if (disc) {{
        if (disc.id && kodikActiveTranslationId !== String(disc.id).trim()) {{
          kodikActiveTranslationId = String(disc.id).trim();
          changed = true;
        }}
        if (disc.title && !isGenericFallbackVoiceLabel(disc.title) && kodikActiveTranslationTitle !== disc.title) {{
          kodikActiveTranslationTitle = disc.title;
          changed = true;
        }}
        if (isKodikContainerUrl(disc.embedUrl)) {{
          const dUrl = canonicalKodikBaseUrl(disc.embedUrl);
          if (kodikActiveEmbedUrl !== dUrl) {{
            kodikActiveEmbedUrl = dUrl;
            changed = true;
          }}
        }}
      }}
    }}

    const dubToSave = (matchedVoice && !matchedVoice.isFallback)
      ? matchedVoice.label
      : (!isGenericFallbackVoiceLabel(kodikActiveTranslationTitle) ? kodikActiveTranslationTitle : '');
    const trIdToSave = kodikActiveTranslationId ? String(kodikActiveTranslationId).trim() : '';
    const sourceChanged = prevPrefSource !== 'kodik';
    const dubChanged = !!(dubToSave && prevPrefDub !== dubToSave);
    const trIdChanged = !!(trIdToSave && prevPrefTrId !== trIdToSave);

    if ((fromUserChange || userSelectedVoice || !hasSavedKodikPref) && (changed || forceSave) && (sourceChanged || dubChanged || trIdChanged)) {{
      state.preferredSource = 'kodik';
      if (dubToSave) state.preferredDub = dubToSave;
      if (trIdToSave) state.preferredTranslationId = trIdToSave;
      if (fromUserChange) userSelectedVoice = true;
      sendIpc({{
        type: 'voice_change',
        episode: currentEpisode,
        time: getCurrentPreservableSec(),
        duration: Math.max(0, Math.floor(kodikDurationSec || 0)),
        source: 'kodik',
        voice: dubToSave || null,
        translation_id: trIdToSave || null,
        save_dub: !!dubToSave,
        reason: fromUserChange ? 'kodik_msg' : 'auto_next',
        browser_url: kodikActiveEmbedUrl || activeKodikSrc || ''
      }});
    }}
    if (changed || forceSave) {{
      logPlayer('[LainyPlayer] kodik_translation_sync id=' + (kodikActiveTranslationId || '') + ' title=' + (kodikActiveTranslationTitle || '') + ' url=' + (kodikActiveEmbedUrl || '') + ' activeVoiceId=' + (activeVoiceId || '') + ' fromUser=' + fromUserChange + ' resumeTime=' + Math.floor(pendingKodikSeekSec || pendingSeekSec || 0));
    }}
  }}

  function getActiveVoice() {{
    return voices.find(v => v.id === activeVoiceId) || null;
  }}

  function computeMaxEpisodes() {{
    const v = getActiveVoice();
    const stateTotal = Number(state.episodesTotal) || 0;
    const alLen = Array.isArray(state.alEpisodes) ? state.alEpisodes.length : 0;
    const kMax = voices.reduce((m, item) => Math.max(m, Number(item.episodesCount) || 0), 0);
    let maxEp = 1;
    if (v && v.kind === 'al' && alLen > 0) {{
      const maxOrd = state.alEpisodes.reduce((m, ep, idx) => Math.max(m, Number(ep.ordinal) || (idx + 1)), 1);
      maxEp = Math.max(1, alLen, maxOrd);
    }} else if (v && v.kind === 'kodik') {{
      if (v.isMovie) {{
        maxEp = 1;
      }} else {{
        maxEp = Math.max(1, Number(v.episodesCount) || 0, kodikReportedMaxEp, stateTotal, alLen, kMax, currentEpisode);
      }}
    }} else {{
      maxEp = Math.max(1, stateTotal, alLen, kMax, kodikReportedMaxEp, currentEpisode);
    }}
    return maxEp;
  }}

  function renderVoiceSelect() {{
    voiceSelect.innerHTML = '';
    if (voices.length === 0) {{
      const opt = document.createElement('option');
      opt.value = '';
      if (state.loadingKodik) {{
        opt.textContent = trUi('⏳ Поиск озвучек Kodik...', '⏳ Loading Kodik dubs...');
      }} else if (state.loadingAl) {{
        opt.textContent = trUi('⏳ Поиск озвучек AniLiberty...', '⏳ Loading AniLiberty dubs...');
      }} else {{
        opt.textContent = trUi('Озвучки не найдены', 'No audio tracks found');
      }}
      voiceSelect.appendChild(opt);
      voiceSelect.disabled = true;
      return;
    }}
    voiceSelect.disabled = false;
    if (state.loadingKodik) {{
      const loadingOpt = document.createElement('option');
      loadingOpt.value = '__loading_kodik__';
      loadingOpt.textContent = trUi('⏳ Поиск озвучек Kodik...', '⏳ Loading Kodik dubs...');
      loadingOpt.disabled = true;
      voiceSelect.appendChild(loadingOpt);
    }}
    voices.forEach(v => {{
      const opt = document.createElement('option');
      opt.value = v.id;
      opt.textContent = v.label;
      if (v.id === activeVoiceId) opt.selected = true;
      voiceSelect.appendChild(opt);
    }});
  }}

  function renderEpisodeSelect() {{
    const maxEp = computeMaxEpisodes();
    if (currentEpisode > maxEp) currentEpisode = maxEp;
    if (currentEpisode < 1) currentEpisode = 1;
    const watchedSet = new Set(Array.isArray(state.watchedEpisodes) ? state.watchedEpisodes.map(Number) : []);
    episodeSelect.innerHTML = '';
    const v = getActiveVoice();
    if (v && v.kind === 'al' && Array.isArray(state.alEpisodes) && state.alEpisodes.length > 0) {{
      state.alEpisodes.forEach((ep, idx) => {{
        const num = Number(ep.ordinal) || (idx + 1);
        const opt = document.createElement('option');
        opt.value = String(num);
        opt.textContent = trUi('Серия ', 'Ep ') + (ep.label || num) + (watchedSet.has(num) ? ' ✓' : '');
        if (num === currentEpisode) opt.selected = true;
        episodeSelect.appendChild(opt);
      }});
      if (!Array.from(episodeSelect.options).some(o => Number(o.value) === currentEpisode)) {{
        const firstVal = Number(episodeSelect.options[0]?.value) || 1;
        currentEpisode = firstVal;
        episodeSelect.value = String(firstVal);
      }}
    }} else {{
      for (let i = 1; i <= maxEp; i++) {{
        const opt = document.createElement('option');
        opt.value = String(i);
        opt.textContent = trUi('Серия ', 'Ep ') + i + (watchedSet.has(i) ? ' ✓' : '');
        if (i === currentEpisode) opt.selected = true;
        episodeSelect.appendChild(opt);
      }}
    }}
    prevEpBtn.disabled = currentEpisode <= 1;
    nextEpBtn.disabled = !hasNextEpisode();
  }}

  // ---------- Yandex RSYA Pre-roll (episode start only; skipped for Premium/Special) ----------
  const PREROLL_URL = 'https://lainy1.github.io/lainy-anime-tracker/ads/preroll.html';
  const adOverlay = document.getElementById('adOverlay');
  const adFrame = document.getElementById('adFrame');
  const adTimerText = document.getElementById('adTimerText');
  const adPromoBtn = document.getElementById('adPromoBtn');
  let adDoneEp = -1;
  let adActive = false;
  let adPending = null;
  let adFinishFn = null;

  function isAdsBlocked() {{
    return !!state.premium || state.adsAllowed !== true;
  }}

  function runPreroll() {{
    if (isAdsBlocked()) return;
    adActive = true;
    adOverlay.style.display = 'flex';
    let finished = false;
    let left = 10;
    function updateTimer() {{
      if (adTimerText) {{
        adTimerText.textContent = left > 0
          ? (trUi('Реклама Яндекс • запуск серии через ', 'Yandex Ad • starting episode in ') + left + trUi(' с...', ' s...'))
          : trUi('Запуск серии...', 'Starting episode...');
      }}
    }}
    updateTimer();
    function finish() {{
      if (finished) return;
      finished = true;
      clearInterval(timer);
      try {{ adFrame.src = 'about:blank'; }} catch (_) {{}}
      adOverlay.style.display = 'none';
      adActive = false;
      adFinishFn = null;
      const next = adPending;
      adPending = null;
      if (next) next();
    }}
    const timer = setInterval(() => {{
      left -= 1;
      updateTimer();
      if (left <= 0) finish();
    }}, 1000);
    adFinishFn = finish;
    adPromoBtn.onclick = () => {{ sendIpc({{ type: 'open_profile' }}); }};
    adFrame.src = PREROLL_URL + '?ep=' + encodeURIComponent(String(currentEpisode)) + '&lang=' + encodeURIComponent(isEnUi() ? 'en' : 'ru') + '&_=' + Date.now();
  }}
  function adGate(fn) {{
    if (isAdsBlocked()) return false;
    if (adActive) {{ adPending = fn; return true; }}
    if (adDoneEp === currentEpisode) return false;
    adDoneEp = currentEpisode;
    adPending = fn;
    stopHlsVideo();
    stopKodikFrame();
    hideStatus();
    runPreroll();
    return true;
  }}

  function destroyHls() {{
    if (hlsInstance) {{
      try {{ hlsInstance.destroy(); }} catch (_) {{}}
      hlsInstance = null;
    }}
  }}

  function stopHlsVideo() {{
    if (alSeekCleanup) {{
      try {{ alSeekCleanup(); }} catch (_) {{}}
      alSeekCleanup = null;
    }}
    pendingAlSeekSec = 0;
    destroyHls();
    try {{
      video.pause();
      video.removeAttribute('src');
      video.load();
    }} catch (_) {{}}
    video.style.display = 'none';
    activeStreamKey = '';
  }}

  function stopKodikFrame() {{
    kodikLoadSeq++;
    kodikFrame.style.display = 'none';
    if (kodikFrame.src && kodikFrame.src !== 'about:blank') {{
      kodikFrame.src = 'about:blank';
    }}
    activeKodikSrc = '';
    pendingKodikSeekSec = 0;
    pendingKodikSeekAttempts = 0;
    pendingKodikSeekSentAfterPlay = false;
    lastKodikSeekSentMs = 0;
    kodikPlayStarted = false;
    pendingKodikAutoPlay = false;
  }}

  function pickAlEpisodeObject(epNum) {{
    const eps = Array.isArray(state.alEpisodes) ? state.alEpisodes : [];
    if (eps.length === 0) return null;
    let found = eps.find(e => Number(e.ordinal) === epNum);
    if (!found) {{
      const idx = Math.max(0, Math.min(eps.length - 1, epNum - 1));
      found = eps[idx];
    }}
    return found || null;
  }}

  function pickHlsUrl(epObj, quality) {{
    if (!epObj) return null;
    if (quality === 1080) return epObj.hls1080 || epObj.hls720 || epObj.hls480 || null;
    if (quality === 720) return epObj.hls720 || epObj.hls1080 || epObj.hls480 || null;
    return epObj.hls480 || epObj.hls720 || epObj.hls1080 || null;
  }}

  function playAniLiberty(resumeTimeOverride, shouldAutoPlay) {{
    if (adGate(() => playAniLiberty(resumeTimeOverride, shouldAutoPlay))) return;
    if (window.__lainyWinFullscreen) {{
      fsEpisodeSwitchGuardUntil = Date.now() + 4500;
    }}
    fetchAniSkipTimes(state.shikimoriId, currentEpisode);
    stopKodikFrame();
    if (mirrorSelect) mirrorSelect.style.display = 'none';
    qualitySelect.style.display = 'inline-block';
    qualitySelect.value = String(selectedQuality);
    const epObj = pickAlEpisodeObject(currentEpisode);
    const url = pickHlsUrl(epObj, selectedQuality);
    if (!url) {{
      stopHlsVideo();
      showStatus(trUi('Нет HLS-потока для выбранной серии.', 'No HLS stream available for this episode.'), false);
      return;
    }}
    hideStatus();
    video.style.display = 'block';
    sendIpc({{ type: 'browser_url', browser_url: url }});

    const streamKey = currentEpisode + ':' + url;
    if (activeStreamKey === streamKey) return;
    activeStreamKey = streamKey;

    const seekSec = getEffectiveResumeSec(resumeTimeOverride);
    if (resumeTimeOverride === 0) {{
      pendingSeekSec = 0;
      resumeSeekCompleted = true;
    }} else if (seekSec > 2) {{
      pendingSeekSec = seekSec;
      resumeSeekCompleted = false;
    }}
    pendingAlSeekSec = seekSec > 2 ? seekSec : 0;
    alEndedForEp = -1;
    lastProgressMs = Date.now();

    if (alSeekCleanup) {{
      try {{ alSeekCleanup(); }} catch (_) {{}}
      alSeekCleanup = null;
    }}
    destroyHls();
    updateTimecodeBadge(seekSec, 0);
    logPlayer(
      '[LainyPlayer] playAniLiberty ep=' + currentEpisode
      + ' resumeTime=' + seekSec
      + ' pendingSeekSec=' + pendingSeekSec
      + ' quality=' + selectedQuality
    );

    let didSeek = false;
    function cleanupSeekListeners() {{
      video.removeEventListener('loadedmetadata', onLoadedMetadata);
      video.removeEventListener('loadeddata', onLoadedData);
      video.removeEventListener('canplay', onCanPlay);
      if (alSeekCleanup === cleanupSeekListeners) alSeekCleanup = null;
    }}
    function applySeek(triggerName) {{
      if (didSeek || pendingAlSeekSec <= 2) {{
        cleanupSeekListeners();
        return;
      }}
      if (video.readyState < 1) return;
      try {{
        const target = Math.floor(pendingAlSeekSec);
        const dur = getVideoDurationSec();
        if (dur > 0 && target >= dur - 2) {{
          logPlayer(
            '[LainyPlayer] resume_skip_near_end source=al trigger=' + triggerName
            + ' ep=' + currentEpisode
            + ' resumeTime=' + target
            + ' duration=' + Math.floor(dur)
          );
          didSeek = true;
          pendingAlSeekSec = 0;
          pendingSeekSec = 0;
          resumeSeekCompleted = true;
          cleanupSeekListeners();
          return;
        }}
        const beforeSec = Number(video.currentTime) || 0;
        if (Math.abs(beforeSec - target) > 2) {{
          video.currentTime = target;
        }}
        const afterSec = Number(video.currentTime) || 0;
        logPlayer(
          '[LainyPlayer] resume_seek_sent source=al trigger=' + triggerName
          + ' ep=' + currentEpisode
          + ' resumeTime=' + target
          + ' currentTimeBefore=' + Math.floor(beforeSec)
          + ' currentTime=' + Math.floor(afterSec)
          + ' duration=' + Math.floor(dur)
        );
        didSeek = true;
        pendingAlSeekSec = 0;
        pendingSeekSec = 0;
        resumeSeekCompleted = true;
        cleanupSeekListeners();
      }} catch (_) {{}}
    }}
    function onLoadedMetadata() {{ applySeek('loadedmetadata'); }}
    function onLoadedData() {{ applySeek('loadeddata'); }}
    function onCanPlay() {{ applySeek('canplay'); }}

    if (seekSec > 2) {{
      alSeekCleanup = cleanupSeekListeners;
      video.addEventListener('loadedmetadata', onLoadedMetadata);
      video.addEventListener('loadeddata', onLoadedData);
      video.addEventListener('canplay', onCanPlay);
    }}

    if (window.Hls && Hls.isSupported()) {{
      hlsInstance = new Hls(seekSec > 2 ? {{ startPosition: seekSec }} : {{}});
      hlsInstance.loadSource(url);
      hlsInstance.attachMedia(video);
      hlsInstance.on(Hls.Events.MANIFEST_PARSED, () => {{
        applySeek('MANIFEST_PARSED');
        if (shouldAutoPlay !== false) {{
          video.play().catch(() => {{}});
        }}
      }});
    }} else if (video.canPlayType('application/vnd.apple.mpegurl')) {{
      video.src = url;
      if (shouldAutoPlay !== false) {{
        video.play().catch(() => {{}});
      }}
    }}
  }}

  function buildKodikEmbedUrl(voiceObj, epNum, mirrorHost, opts) {{
    const options = opts || {{}};
    const eff = resolveEffectiveKodikVoice(voiceObj);
    let base = rewriteKodikMirror(eff.baseUrl || '', mirrorHost || activeKodikMirror);
    if (!base) return '';
    const isYdns = base.toLowerCase().indexOf('kodik.ydns.eu') !== -1;
    const qIdx = base.indexOf('?');
    let keptParts = [];
    if (qIdx >= 0) {{
      keptParts = base.slice(qIdx + 1).split('&').filter(p => {{
        if (!p) return false;
        const k = p.split('=')[0].toLowerCase();
        return k !== 'episode' && k !== 'start_from' && k !== 'auto_play' && k !== 'autoplay' && k !== 'translation_id' && k !== 'hide_selectors';
      }});
      base = base.slice(0, qIdx);
    }}
    if (!eff.isMovie) {{
      keptParts.push('episode=' + encodeURIComponent(String(epNum)));
      if (!isYdns && !eff.isFallback && !keptParts.some(p => p.toLowerCase().indexOf('season=') === 0)) {{
        keptParts.push('season=1');
      }}
    }}
    if (eff.translationId) {{
      keptParts.push('translation_id=' + encodeURIComponent(String(eff.translationId)));
    }}
    const startSec = Math.max(0, Math.floor(Number(options.startFrom) || 0));
    if (startSec > 2) {{
      keptParts.push('start_from=' + encodeURIComponent(String(startSec)));
    }}
    if (options.autoPlay) {{
      keptParts.push('auto_play=true');
    }}
    return keptParts.length ? (base + '?' + keptParts.join('&')) : base;
  }}

  function playKodik(voiceObj, forceReload, opts) {{
    const options = opts || {{}};
    if (adGate(() => playKodik(voiceObj, forceReload, options))) return;
    if (window.__lainyWinFullscreen) {{
      fsEpisodeSwitchGuardUntil = Date.now() + 4500;
    }}
    fetchAniSkipTimes(state.shikimoriId, currentEpisode);
    stopHlsVideo();
    qualitySelect.style.display = 'none';
    if (mirrorSelect) mirrorSelect.style.display = 'none';

    const seekSec = getEffectiveResumeSec(options.resumeTime);
    if (options.resumeTime === 0) {{
      pendingSeekSec = 0;
      resumeSeekCompleted = true;
    }} else if (seekSec > 2) {{
      pendingSeekSec = seekSec;
      resumeSeekCompleted = false;
    }}

    const embedUrl = buildKodikEmbedUrl(voiceObj, currentEpisode, activeKodikMirror, {{
      startFrom: seekSec,
      autoPlay: !!options.autoPlay
    }});
    sendIpc({{ type: 'browser_url', browser_url: embedUrl }});
    if (!forceReload && activeKodikSrc === embedUrl && kodikFrame.style.display === 'block') {{
      return;
    }}
    activeKodikSrc = embedUrl;
    kodikCurrentTimeSec = 0;
    kodikDurationSec = 0;
    kodikEndedForEp = -1;
    pendingKodikSeekSec = seekSec > 2 ? seekSec : 0;
    pendingKodikSeekAttempts = 0;
    pendingKodikSeekSentAfterPlay = false;
    lastKodikSeekSentMs = 0;
    kodikPlayStarted = false;
    kodikLoadStartedMs = Date.now();
    lastKodikReportMs = Date.now();
    pendingKodikAutoPlay = !!options.autoPlay;
    const seq = ++kodikLoadSeq;
    kodikFrame.style.display = 'block';
    updateTimecodeBadge(seekSec, 0);
    showStatus(trUi('Подключение к плееру Kodik...', 'Connecting to Kodik player...'), false);
    logPlayer(
      '[LainyPlayer] playKodik ep=' + currentEpisode
      + ' voice=' + (voiceObj ? voiceObj.label : '')
      + ' trId=' + (kodikActiveTranslationId || (voiceObj && voiceObj.translationId) || '')
      + ' resumeTime=' + seekSec
      + ' pendingSeekSec=' + pendingSeekSec
      + ' url=' + embedUrl
    );

    kodikFrame.onload = () => {{
      if (seq === kodikLoadSeq && activeKind === 'kodik') {{
        hideStatus();
        if (pendingKodikAutoPlay) {{
          setTimeout(() => {{
            if (seq === kodikLoadSeq && activeKind === 'kodik') {{
              sendKodikCommand('play');
            }}
          }}, 600);
        }}
        if (pendingKodikSeekSec > 2) {{
          const targetSeek = pendingKodikSeekSec;
          setTimeout(() => {{
            if (seq === kodikLoadSeq && activeKind === 'kodik' && pendingKodikSeekSec === targetSeek && !pendingKodikSeekSentAfterPlay) {{
              tryPendingKodikSeek('iframe_onload', true);
            }}
          }}, 1200);
        }}
      }}
    }};
    kodikFrame.onerror = () => {{
      if (seq !== kodikLoadSeq || activeKind !== 'kodik') return;
      showStatus(trUi('Не удалось загрузить плеер Kodik. Нажмите «Повторить» или откройте в браузере.', 'Failed to load Kodik player. Click Retry or open in browser.'), true);
    }};
    kodikFrame.src = embedUrl;
  }}

  function activateVoice(voiceId, opts) {{
    const options = opts || {{}};
    const v = voices.find(item => item.id === voiceId);
    if (!v) return;
    activeVoiceId = v.id;
    activeKind = v.kind;
    if (options.userAction) kodikFallbackRedirected = false;
    if (v.kind === 'kodik') {{
      if (!v.isFallback) {{
        if (v.translationId) kodikActiveTranslationId = String(v.translationId).trim();
        else if (options.userAction) kodikActiveTranslationId = null;
        kodikActiveTranslationTitle = v.label;
        kodikActiveEmbedUrl = isKodikContainerUrl(v.embedUrl) ? canonicalKodikBaseUrl(v.embedUrl) : '';
      }} else if (options.userAction) {{
        kodikActiveTranslationId = null;
        kodikActiveTranslationTitle = '';
        kodikActiveEmbedUrl = '';
      }}
    }}
    renderVoiceSelect();
    renderEpisodeSelect();
    if (v.kind === 'al') {{
      playAniLiberty(options.resumeTime, options.autoPlay);
    }} else {{
      playKodik(v, !!options.forceReload, {{ resumeTime: options.resumeTime, autoPlay: !!options.autoPlay }});
    }}
    if (options.userAction) {{
      const browserUrl = v.kind === 'kodik'
        ? buildKodikEmbedUrl(v, currentEpisode)
        : (pickHlsUrl(pickAlEpisodeObject(currentEpisode), selectedQuality) || state.kodikBrowserUrl || '');
      const saveDub = !v.isFallback && !isGenericFallbackVoiceLabel(v.label);
      const preservedForIpc = getEffectiveResumeSec(options.resumeTime);
      const playerSource = v.kind === 'kodik' ? 'kodik' : 'anilibria';
      const trId = v.kind === 'kodik'
        ? (kodikActiveTranslationId || (v.translationId ? String(v.translationId).trim() : ''))
        : '';
      sendIpc({{
        type: 'voice_change',
        episode: currentEpisode,
        time: preservedForIpc,
        source: playerSource,
        voice: saveDub ? v.label : null,
        translation_id: trId || null,
        save_dub: saveDub,
        reason: 'manual',
        browser_url: browserUrl
      }});
    }}
  }}

  function evaluateSelection() {{
    voices = buildVoices(state);
    renderVoiceSelect();
    renderEpisodeSelect();

    if (userSelectedVoice && activeVoiceId && voices.some(v => v.id === activeVoiceId)) {{
      return;
    }}

    const prefSource = getPreferredSource();
    const hasShikimoriId = Number(state.shikimoriId) > 0;
    const alVoice = voices.find(v => v.kind === 'al') || null;
    const directKodik = voices.find(v => v.kind === 'kodik' && !v.isFallback && isDirectKodikMediaUrl(v.embedUrl))
      || voices.find(v => v.kind === 'kodik' && !v.isFallback)
      || null;
    const anyKodik = voices.find(v => v.kind === 'kodik') || null;

    if (!userSelectedVoice && prefSource === 'kodik') {{
      const prefKodik = findPreferredKodikVoice();
      if (prefKodik) {{
        if (activeVoiceId !== prefKodik.id) {{
          if (deferredPickTimer) {{ clearTimeout(deferredPickTimer); deferredPickTimer = null; }}
          activateVoice(prefKodik.id, {{ userAction: false }});
        }}
        return;
      }}

      if (state.loadingKodik) {{
        const hasSpecificDub = !!(String(state.preferredTranslationId || '').trim()
          || (String(state.preferredDub || '').trim() && !isGenericFallbackVoiceLabel(state.preferredDub)));
        showStatus(
          hasSpecificDub
            ? trUi('Восстановление озвучки Kodik...', 'Restoring Kodik audio...')
            : (hasShikimoriId ? trUi('Загрузка плеера Kodik...', 'Loading Kodik player...') : trUi('Поиск Shikimori ID и озвучек Kodik...', 'Finding Shikimori ID and Kodik dubs...')),
          false
        );
        return;
      }}

      if (activeVoiceId && activeKind === 'kodik' && voices.some(v => v.id === activeVoiceId)) {{
        return;
      }}

      const chosenKodik = directKodik || anyKodik;
      if (chosenKodik) {{
        if (deferredPickTimer) {{ clearTimeout(deferredPickTimer); deferredPickTimer = null; }}
        activateVoice(chosenKodik.id, {{ userAction: false }});
        return;
      }}

      if (alVoice) {{
        if (deferredPickTimer) {{ clearTimeout(deferredPickTimer); deferredPickTimer = null; }}
        activateVoice(alVoice.id, {{ userAction: false }});
        return;
      }}
      if (state.loadingAl) {{
        showStatus(trUi('Kodik недоступен — подключение к AniLiberty (1080p)...', 'Kodik unavailable — switching to AniLiberty (1080p)...'), false);
        return;
      }}
    }} else if (!userSelectedVoice) {{
      if (alVoice) {{
        if (activeVoiceId !== alVoice.id) {{
          if (deferredPickTimer) {{ clearTimeout(deferredPickTimer); deferredPickTimer = null; }}
          activateVoice(alVoice.id, {{ userAction: false }});
        }}
        return;
      }}

      if (state.loadingAl && !activeVoiceId) {{
        showStatus(trUi('Подключение к AniLiberty (1080p)...', 'Connecting to AniLiberty (1080p)...'), false);
        return;
      }}

      if (activeVoiceId && voices.some(v => v.id === activeVoiceId)) {{
        return;
      }}

      if (directKodik) {{
        if (deferredPickTimer) {{ clearTimeout(deferredPickTimer); deferredPickTimer = null; }}
        activateVoice(directKodik.id, {{ userAction: false }});
        return;
      }}

      if (state.loadingKodik && !activeVoiceId) {{
        showStatus(hasShikimoriId ? trUi('Загрузка плеера Kodik...', 'Loading Kodik player...') : trUi('Поиск Shikimori ID и озвучек...', 'Finding Shikimori ID and audio...'), false);
        return;
      }}

      if (anyKodik) {{
        if (deferredPickTimer) {{ clearTimeout(deferredPickTimer); deferredPickTimer = null; }}
        activateVoice(anyKodik.id, {{ userAction: false }});
        return;
      }}
    }}

    if (activeVoiceId && voices.some(v => v.id === activeVoiceId)) {{
      return;
    }}

    if (voices.length > 0) {{
      activateVoice(voices[0].id, {{ userAction: false }});
    }} else {{
      const errMsg = state.kodikError || trUi('Не удалось загрузить ни одну озвучку для этого тайтла.', 'Could not load any audio track for this anime.');
      showStatus(errMsg, false);
    }}
  }}

  window.__lainyUpdateSources = function(nextState) {{
    if (!nextState || nextState.token !== state.token) return;
    const prevVoice = getActiveVoice();
    const prevPrefSource = state.preferredSource;
    const prevPrefDub = state.preferredDub;
    const prevPrefTrId = state.preferredTranslationId;
    state = nextState;
    if (userSelectedVoice) {{
      state.preferredSource = prevPrefSource;
      state.preferredDub = prevPrefDub;
      state.preferredTranslationId = prevPrefTrId;
    }} else if (getPreferredSource() === 'kodik') {{
      const nextTrId = String(state.preferredTranslationId || '').trim();
      const nextDub = String(state.preferredDub || '').trim();
      if (nextTrId && !kodikActiveTranslationId) kodikActiveTranslationId = nextTrId;
      if (nextDub && !isGenericFallbackVoiceLabel(nextDub) && !kodikActiveTranslationTitle) kodikActiveTranslationTitle = nextDub;
    }}
    if (!hasPlaybackActivity && !resumeSeekCompleted && pendingSeekSec <= 2) {{
      const nextInitSeek = Math.max(0, Math.floor(parseTimeSec(state.initialTimeSec) || 0));
      if (nextInitSeek > 2) {{
        pendingSeekSec = nextInitSeek;
      }}
    }}
    if (Array.isArray(state.watchedEpisodes)) {{
      state.watchedEpisodes.forEach(ep => {{
        const n = Number(ep);
        if (Number.isFinite(n) && n > 0) watchedSentForEp[n] = true;
      }});
    }}
    if (isAdsBlocked() && adActive && adFinishFn) adFinishFn();
    voices = buildVoices(state);
    if (activeVoiceId && !voices.some(v => v.id === activeVoiceId) && prevVoice) {{
      let rematched = null;
      if (prevVoice.kind === 'al') {{
        rematched = voices.find(v => v.kind === 'al') || null;
      }} else if (prevVoice.kind === 'kodik') {{
        rematched = findMatchingKodikVoice(
          kodikActiveTranslationId || prevVoice.translationId,
          kodikActiveTranslationTitle || (prevVoice.isFallback ? '' : prevVoice.label),
          kodikActiveEmbedUrl || prevVoice.embedUrl
        );
        if (!rematched && prevVoice.isFallback) {{
          rematched = voices.find(v => v.kind === 'kodik' && v.isFallback) || null;
        }}
      }}
      if (rematched) {{
        activeVoiceId = rematched.id;
        activeKind = rematched.kind;
      }}
    }}
    renderEpisodeSelect();
    const prefSourceNow = getPreferredSource();
    const prefNow = !userSelectedVoice ? findVoiceByPreferredDub(state.preferredDub) : null;
    const activeStillExists = !!(activeVoiceId && voices.some(v => v.id === activeVoiceId));
    const sourceMismatch = !userSelectedVoice && (
      (prefSourceNow === 'kodik' && activeKind === 'al')
      || (prefSourceNow === 'anilibria' && activeKind === 'kodik')
    );
    if (sourceMismatch && prefSourceNow === 'kodik' && state.loadingKodik) {{
      stopHlsVideo();
      activeVoiceId = null;
      activeKind = null;
    }}
    if (!activeStillExists || sourceMismatch || (!hasPlaybackActivity && prefNow && activeVoiceId !== prefNow.id)) {{
      logPlayer(
        '[LainyPlayer] sources_update_reselect ep=' + currentEpisode
        + ' activeVoiceId=' + (activeVoiceId || '')
        + ' prefSource=' + prefSourceNow
        + ' sourceMismatch=' + sourceMismatch
        + ' prefNow=' + (prefNow ? prefNow.label : '')
        + ' resumeTime=' + getEffectiveResumeSec(undefined)
        + ' loadingKodik=' + !!state.loadingKodik
        + ' loadingAl=' + !!state.loadingAl
      );
      evaluateSelection();
    }} else {{
      applyPlayerLang();
      renderVoiceSelect();
      renderEpisodeSelect();
    }}
  }};

  voiceSelect.addEventListener('change', () => {{
    if (voiceSelect.value && voiceSelect.value !== '__loading_kodik__') {{
      const preservedSec = getCurrentPreservableSec();
      userSelectedVoice = true;
      const v = voices.find(item => item.id === voiceSelect.value);
      if (v) {{
        if (v.kind === 'kodik') {{
          state.preferredSource = 'kodik';
          if (!v.isFallback) {{
            kodikActiveTranslationId = v.translationId ? String(v.translationId).trim() : null;
            kodikActiveTranslationTitle = v.label;
            kodikActiveEmbedUrl = isKodikContainerUrl(v.embedUrl) ? canonicalKodikBaseUrl(v.embedUrl) : '';
            state.preferredDub = v.label;
            state.preferredTranslationId = kodikActiveTranslationId || '';
          }} else {{
            kodikActiveTranslationId = null;
            kodikActiveTranslationTitle = '';
            kodikActiveEmbedUrl = '';
            state.preferredDub = '';
            state.preferredTranslationId = '';
          }}
        }} else {{
          state.preferredSource = 'anilibria';
          state.preferredDub = v.label;
          state.preferredTranslationId = '';
        }}
      }}
      if (preservedSec > 2) {{
        pendingSeekSec = preservedSec;
        resumeSeekCompleted = false;
      }}
      logPlayer(
        '[LainyPlayer] voice_select_change ep=' + currentEpisode
        + ' voice=' + (v ? v.label : '')
        + ' resumeTime=' + preservedSec
      );
      cancelAutoNextCountdown(false);
      hideSkipSegmentBtn();
      activateVoice(voiceSelect.value, {{ userAction: true, forceReload: true, resumeTime: preservedSec }});
    }}
  }});

  function switchEpisode(nextEp, opts) {{
    const options = opts || {{}};
    const maxEp = computeMaxEpisodes();
    const clamped = Math.max(1, Math.min(maxEp, nextEp));
    if (clamped === currentEpisode) return;
    currentEpisode = clamped;
    pendingSeekSec = 0;
    resumeSeekCompleted = true;
    pendingKodikSeekSec = 0;
    pendingKodikSeekAttempts = 0;
    pendingKodikSeekSentAfterPlay = false;
    lastKodikSeekSentMs = 0;
    kodikPlayStarted = false;
    pendingAlSeekSec = 0;
    kodikCurrentTimeSec = 0;
    kodikDurationSec = 0;
    kodikEndedForEp = -1;
    alEndedForEp = -1;
    autoSkippedOpEp = -1;
    autoSkippedKodikOpEp = -1;
    nextEpCancelledForEp = -1;
    cancelAutoNextCountdown(false);
    hideSkipSegmentBtn();
    let v = getActiveVoice();
    if (v && v.kind === 'kodik') {{
      const matched = findMatchingKodikVoice(
        kodikActiveTranslationId || (v.isFallback ? state.preferredTranslationId : v.translationId),
        kodikActiveTranslationTitle || (v.isFallback ? state.preferredDub : v.label),
        kodikActiveEmbedUrl
      );
      if (matched) {{
        v = matched;
        activeVoiceId = matched.id;
        if (matched.translationId) kodikActiveTranslationId = String(matched.translationId).trim();
        if (!isGenericFallbackVoiceLabel(matched.label)) kodikActiveTranslationTitle = matched.label;
        if (isKodikContainerUrl(matched.embedUrl)) kodikActiveEmbedUrl = canonicalKodikBaseUrl(matched.embedUrl);
      }}
    }}
    const effKodik = (v && v.kind === 'kodik') ? resolveEffectiveKodikVoice(v) : null;
    const epPlayerSource = v ? (v.kind === 'kodik' ? 'kodik' : 'anilibria') : getPreferredSource();
    const epTrId = (v && v.kind === 'kodik')
      ? String((effKodik && effKodik.translationId) || kodikActiveTranslationId || (v.translationId || '') || (getPreferredSource() === 'kodik' ? (state.preferredTranslationId || '') : '')).trim()
      : '';
    const effectiveVoiceLabel = (v && v.kind === 'kodik')
      ? (
          (effKodik && !isGenericFallbackVoiceLabel(effKodik.translationTitle) ? effKodik.translationTitle : '')
          || (!v.isFallback && !isGenericFallbackVoiceLabel(v.label) ? v.label : '')
          || (!isGenericFallbackVoiceLabel(kodikActiveTranslationTitle) ? kodikActiveTranslationTitle : '')
          || (getPreferredSource() === 'kodik' && !isGenericFallbackVoiceLabel(state.preferredDub) ? String(state.preferredDub).trim() : '')
          || null
        )
      : (v ? v.label : null);
    if (v) {{
      userSelectedVoice = true;
      state.preferredSource = epPlayerSource;
      if (effectiveVoiceLabel) state.preferredDub = effectiveVoiceLabel;
      if (epPlayerSource === 'kodik') {{
        if (epTrId) {{
          kodikActiveTranslationId = epTrId;
          state.preferredTranslationId = epTrId;
        }}
        if (effectiveVoiceLabel) kodikActiveTranslationTitle = effectiveVoiceLabel;
      }}
    }}
    renderVoiceSelect();
    renderEpisodeSelect();
    const bUrl = v && v.kind === 'kodik'
      ? buildKodikEmbedUrl(v, currentEpisode, activeKodikMirror, {{ autoPlay: options.autoPlay !== false }})
      : (pickHlsUrl(pickAlEpisodeObject(currentEpisode), selectedQuality) || state.kodikBrowserUrl || '');
    const epReason = options.reason === 'auto_next' ? 'auto_next' : 'manual';
    logPlayer('[LainyPlayer] switchEpisode ep=' + currentEpisode + ' source=' + epPlayerSource + ' voice=' + (effectiveVoiceLabel || (v ? v.label : '')) + ' trId=' + epTrId + ' reason=' + epReason + ' url=' + bUrl);
    sendIpc({{
      type: 'episode_change',
      episode: currentEpisode,
      time: 0,
      source: epPlayerSource,
      voice: effectiveVoiceLabel,
      translation_id: epTrId || null,
      reason: epReason,
      browser_url: bUrl
    }});
    if (v) {{
      if (v.kind === 'al') playAniLiberty(0, options.autoPlay !== false);
      else playKodik(v, true, {{ resumeTime: 0, autoPlay: options.autoPlay !== false }});
    }}
  }}

  episodeSelect.addEventListener('change', () => {{
    const ep = Number(episodeSelect.value);
    if (Number.isFinite(ep) && ep > 0) switchEpisode(ep, {{ autoPlay: true }});
  }});
  prevEpBtn.addEventListener('click', () => switchEpisode(currentEpisode - 1, {{ autoPlay: true }}));
  nextEpBtn.addEventListener('click', () => {{
    const nextNum = getNextEpisodeNumber();
    if (nextNum !== null) switchEpisode(nextNum, {{ autoPlay: true }});
  }});

  qualitySelect.addEventListener('change', () => {{
    const q = Number(qualitySelect.value);
    if (q === 1080 || q === 720 || q === 480) {{
      selectedQuality = q;
      if (activeKind === 'al') {{
        const curSec = getCurrentPreservableSec();
        const shouldPlay = !video.paused && !video.ended;
        activeStreamKey = '';
        playAniLiberty(curSec, shouldPlay);
      }}
    }}
  }});

  retryBtn.addEventListener('click', () => {{
    const v = getActiveVoice();
    const preservedSec = getCurrentPreservableSec();
    if (v && v.kind === 'kodik') {{
      playKodik(v, true, {{ resumeTime: preservedSec, autoPlay: true }});
    }} else if (v && v.kind === 'al') {{
      activeStreamKey = '';
      playAniLiberty(preservedSec, true);
    }}
  }});

  let hasPlaybackActivity = false;

  window.__lainyFlushProgress = function(immediate) {{
    if (!hasPlaybackActivity) return;
    const doImmediate = immediate !== false;
    if (activeKind === 'al') {{
      const t = Math.max(0, Math.floor(Number(video.currentTime) || 0));
      const d = Math.max(0, Math.floor(getVideoDurationSec()));
      checkWatchedThreshold(currentEpisode, t, d);
      sendIpc({{ type: 'progress', episode: currentEpisode, time: t, duration: d, immediate: doImmediate }});
    }} else if (activeKind === 'kodik' && (kodikCurrentTimeSec > 0 || kodikDurationSec > 0)) {{
      const t = Math.max(0, Math.floor(Number(kodikCurrentTimeSec) || 0));
      const d = Math.max(0, Math.floor(Number(kodikDurationSec) || 0));
      checkWatchedThreshold(currentEpisode, t, d);
      sendIpc({{ type: 'progress', episode: currentEpisode, time: t, duration: d, immediate: doImmediate }});
    }}
  }};
  window.addEventListener('pagehide', () => window.__lainyFlushProgress(true));
  window.addEventListener('beforeunload', () => window.__lainyFlushProgress(true));

  video.addEventListener('loadedmetadata', () => {{
    if (activeKind !== 'al') return;
    const t = Number(video.currentTime) || 0;
    const dur = getVideoDurationSec();
    updateTimecodeBadge(t, dur);
    if (dur > 0) checkWatchedThreshold(currentEpisode, t, dur);
  }});

  video.addEventListener('durationchange', () => {{
    if (activeKind !== 'al') return;
    const t = Number(video.currentTime) || 0;
    const dur = getVideoDurationSec();
    updateTimecodeBadge(t, dur);
    if (dur > 0) checkWatchedThreshold(currentEpisode, t, dur);
  }});

  video.addEventListener('timeupdate', () => {{
    if (activeKind !== 'al') return;
    const now = Date.now();
    const t = Number(video.currentTime) || 0;
    const dur = getVideoDurationSec();
    if (pendingAlSeekSec > 2 && t < 10) {{
      return;
    }}
    updateTimecodeBadge(t, dur);
    if (t > 0) hasPlaybackActivity = true;
    if (now - lastProgressMs >= 3000) {{
      lastProgressMs = now;
      sendIpc({{
        type: 'progress',
        source: 'al',
        episode: currentEpisode,
        time: Math.max(0, Math.floor(t)),
        duration: Math.max(0, Math.floor(dur)),
        immediate: false
      }});
    }}

    checkWatchedThreshold(currentEpisode, t, dur);

    if (video.readyState >= 1 && !video.seeking) {{
      evaluateSkipForTime(t, 'al');
    }}

    if (autoNextEp && dur > 15 && !video.paused && !video.ended && hasNextEpisode() && nextEpCancelledForEp !== currentEpisode) {{
      const rem = dur - t;
      if (rem > 0.1 && rem <= 5.2) {{
        nextEpOverlay.style.display = 'flex';
        nextEpLabel.textContent = trUi('Следующая серия через ', 'Next episode in ') + Math.max(1, Math.ceil(rem)) + '...';
      }} else if (!nextEpTimer) {{
        nextEpOverlay.style.display = 'none';
      }}
    }} else if (!autoNextEp && !nextEpTimer) {{
      nextEpOverlay.style.display = 'none';
    }}
  }});

  video.addEventListener('play', () => {{
    if (activeKind === 'al') {{
      sendIpc({{ type: 'playback_state', source: 'al', episode: currentEpisode, playing: true }});
    }}
  }});

  video.addEventListener('playing', () => {{
    if (activeKind === 'al') {{
      sendIpc({{ type: 'playback_state', source: 'al', episode: currentEpisode, playing: true }});
    }}
  }});

  video.addEventListener('pause', () => {{
    if (activeKind === 'al' && !video.ended) {{
      const t = Math.max(0, Math.floor(video.currentTime || 0));
      const d = Math.max(0, Math.floor(getVideoDurationSec()));
      if (!hasPlaybackActivity && t <= 0) return;
      if (t > 0) hasPlaybackActivity = true;
      checkWatchedThreshold(currentEpisode, t, d);
      sendIpc({{
        type: 'progress',
        source: 'al',
        episode: currentEpisode,
        time: t,
        duration: d,
        immediate: true
      }});
    }}
  }});

  video.addEventListener('ended', () => {{
    hideSkipSegmentBtn();
    if (activeKind === 'al') {{
      if (alEndedForEp === currentEpisode) return;
      alEndedForEp = currentEpisode;
      hasPlaybackActivity = true;
      const d = Math.max(0, Math.floor(getVideoDurationSec() || video.currentTime || 0));
      markEpisodeWatchedLocallyAndIpc(currentEpisode, d, d, true);
      sendIpc({{ type: 'ended', source: 'al', episode: currentEpisode, time: d, duration: d, immediate: true }});
      const nextNum = getNextEpisodeNumber();
      if (autoNextEp && nextNum !== null && nextEpCancelledForEp !== currentEpisode) {{
        if (nextEpOverlay.style.display === 'flex' && !nextEpTimer) {{
          nextEpOverlay.style.display = 'none';
          triggerAutoNextEpisode(nextNum, d, d, 'al');
        }} else {{
          startAutoNextCountdown(5);
        }}
      }}
    }}
  }});

  function handleDomFsChange() {{
    const isFs = !!(document.fullscreenElement || document.webkitFullscreenElement);
    if (!isFs && window.__lainyWinFullscreen && Date.now() < fsEpisodeSwitchGuardUntil) {{
      return;
    }}
    sendIpc(isFs ? 'enter_fullscreen' : 'exit_fullscreen');
  }}
  document.addEventListener('fullscreenchange', handleDomFsChange, true);
  document.addEventListener('webkitfullscreenchange', handleDomFsChange, true);

  function togglePlayerFullscreen() {{
    if (document.fullscreenElement || document.webkitFullscreenElement) {{
      (document.exitFullscreen || document.webkitExitFullscreen)?.call(document)?.catch?.(() => {{}});
      sendIpc('exit_fullscreen');
    }} else if (window.__lainyWinFullscreen) {{
      sendIpc('exit_fullscreen');
    }} else {{
      const req = video.requestFullscreen || video.webkitRequestFullscreen;
      if (activeKind === 'al' && req) {{
        Promise.resolve(req.call(video)).catch(() => {{
          sendIpc('toggle_fullscreen');
        }});
      }} else {{
        sendIpc('toggle_fullscreen');
      }}
    }}
  }}

  video.addEventListener('dblclick', togglePlayerFullscreen);

  function isEditableTarget(el) {{
    if (!el) return false;
    const tag = (el.tagName || '').toUpperCase();
    return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || !!el.isContentEditable;
  }}

  document.addEventListener('keydown', (e) => {{
    if (e.key === 'Escape') {{
      if (trailerOverlay.style.display === 'flex') {{
        window.__lainyCloseTrailer();
        return;
      }}
      if (document.fullscreenElement || document.webkitFullscreenElement) {{
        (document.exitFullscreen || document.webkitExitFullscreen)?.call(document)?.catch?.(() => {{}});
      }}
      sendIpc('exit_fullscreen');
      return;
    }}
    if (e.ctrlKey || e.metaKey || e.altKey || isEditableTarget(document.activeElement)) return;
    if (e.code === 'Space') {{
      if (activeKind === 'al') {{
        e.preventDefault();
        if (video.paused || video.ended) video.play().catch(() => {{}});
        else video.pause();
      }}
    }} else if (e.code === 'ArrowLeft') {{
      if (activeKind === 'al') {{
        e.preventDefault();
        const step = e.shiftKey ? 15 : 5;
        video.currentTime = Math.max(0, (Number(video.currentTime) || 0) - step);
      }}
    }} else if (e.code === 'ArrowRight') {{
      if (activeKind === 'al') {{
        e.preventDefault();
        const step = e.shiftKey ? 15 : 5;
        const dur = Number.isFinite(video.duration) ? video.duration : ((Number(video.currentTime) || 0) + step);
        video.currentTime = Math.min(dur, (Number(video.currentTime) || 0) + step);
      }}
    }} else if (e.code === 'KeyF') {{
      e.preventDefault();
      togglePlayerFullscreen();
    }} else if (e.code === 'KeyM') {{
      if (activeKind === 'al') {{
        e.preventDefault();
        video.muted = !video.muted;
      }}
    }} else if (e.code === 'KeyN') {{
      e.preventDefault();
      const nextNum = getNextEpisodeNumber();
      if (nextNum !== null) switchEpisode(nextNum, {{ autoPlay: true }});
    }}
  }}, true);

  let lastKodikMsgLogMs = 0;
  window.addEventListener('message', (e) => {{
    if (!e || e.data === undefined || e.data === null) return;
    if (e.data.__lainyPrerollDone && adFinishFn) {{
      adFinishFn();
      return;
    }}
    if (e.data.__lainyOpenProfile) {{
      sendIpc({{ type: 'open_profile' }});
      return;
    }}
    if (typeof e.data.__lainyFs === 'string') {{
      if (e.data.__lainyFs === 'exit_fullscreen' && !e.data.byUserKey && window.__lainyWinFullscreen && Date.now() < fsEpisodeSwitchGuardUntil) {{
        return;
      }}
      if (e.data.byUserKey) {{
        fsEpisodeSwitchGuardUntil = 0;
      }}
      sendIpc(e.data.__lainyFs);
      return;
    }}
    if (e.data && typeof e.data === 'object' && e.data.__lainyKodikState) {{
      const ks = e.data.__lainyKodikState;
      syncKodikTranslationSelection(ks.translationId, ks.translationTitle, ks.embedUrl || ks.baseUrl, ks.translations, {{ fromUserChange: !!ks.fromUserChange }});
      return;
    }}
    const rawType = typeof e.data;
    let rawPreview = '';
    try {{
      rawPreview = rawType === 'string' ? e.data.slice(0, 240) : JSON.stringify(e.data).slice(0, 240);
    }} catch (_) {{
      rawPreview = String(e.data).slice(0, 240);
    }}
    let msg = e.data;
    if (typeof msg === 'string') {{
      try {{ msg = JSON.parse(msg); }} catch (_) {{
        console.log('[LainyKodikMsg] non-json string origin=' + (e.origin || '') + ' data=' + rawPreview);
        sendIpc({{ type: 'debug_log', message: '[LainyKodikMsg] non-json string origin=' + (e.origin || '') + ' data=' + rawPreview }});
        return;
      }}
    }}
    if (!msg || typeof msg !== 'object') return;
    const msgKeys = Object.keys(msg);
    const key = typeof msg.key === 'string'
      ? msg.key
      : (typeof msg.event === 'string' ? msg.event : (typeof msg.type === 'string' ? msg.type : ''));
    const logLine = '[LainyKodikMsg] origin=' + (e.origin || '') + ' rawType=' + rawType + ' key=' + key + ' keys=[' + msgKeys.join(',') + '] data=' + rawPreview;
    console.log(logLine);
    const nowLog = Date.now();
    if (key !== 'kodik_player_time_update' || (nowLog - lastKodikMsgLogMs >= 3000)) {{
      if (key === 'kodik_player_time_update') lastKodikMsgLogMs = nowLog;
      sendIpc({{ type: 'debug_log', message: logLine }});
    }}
    if (!key) return;

    const isExplicitTrEvent = (key === 'kodik_player_translation_changed' || key === 'kodik_player_change_translation' || key === 'kodik_player_translation');
    if (key.indexOf('kodik_player_') === 0) {{
      hideStatus();
      if (!isExplicitTrEvent && key !== 'kodik_player_current_episode') {{
        const trInfo = extractKodikTranslationFromPayload(msg.value && typeof msg.value === 'object' ? msg.value : msg, msg);
        if (trInfo) {{
          syncKodikTranslationSelection(trInfo.trId, trInfo.trTitle, trInfo.trEmbedUrl, null, {{
            forceSave: false,
            fromUserChange: false
          }});
        }}
      }}
    }}

    if (key === 'kodik_player_translation_changed' || key === 'kodik_player_change_translation' || key === 'kodik_player_translation') {{
      const trInfo = extractKodikTranslationFromPayload(msg.value && typeof msg.value === 'object' ? msg.value : msg, msg);
      if (trInfo) {{
        syncKodikTranslationSelection(trInfo.trId, trInfo.trTitle, trInfo.trEmbedUrl, null, {{ forceSave: true, fromUserChange: true }});
      }}
    }} else if (key === 'kodik_player_play' || key === 'kodik_player_video_started') {{
      pendingKodikAutoPlay = false;
      const wasPlayStarted = kodikPlayStarted;
      kodikPlayStarted = true;
      sendIpc({{ type: 'playback_state', source: 'kodik', episode: currentEpisode, playing: true }});
      if (pendingKodikSeekSec > 2 && kodikCurrentTimeSec < pendingKodikSeekSec - 5) {{
        if (!wasPlayStarted) {{
          pendingKodikSeekAttempts = 0;
        }}
        if (!pendingKodikSeekSentAfterPlay || (Date.now() - lastKodikSeekSentMs >= 600)) {{
          const seqAtPlay = kodikLoadSeq;
          const targetAtPlay = pendingKodikSeekSec;
          tryPendingKodikSeek(key, true);
          if (!wasPlayStarted) {{
            setTimeout(() => {{
              if (seqAtPlay === kodikLoadSeq && activeKind === 'kodik' && pendingKodikSeekSec === targetAtPlay && kodikCurrentTimeSec < targetAtPlay - 5) {{
                tryPendingKodikSeek(key + '_followup', true);
              }}
            }}, 550);
          }}
        }}
      }}
    }} else if (key === 'kodik_player_duration_update') {{
      const dur = parseTimeSec(msg.value && typeof msg.value === 'object' ? (msg.value.duration ?? msg.value.seconds) : msg.value);
      if (Number.isFinite(dur) && dur > 0) {{
        kodikDurationSec = dur;
        updateTimecodeBadge(kodikCurrentTimeSec, kodikDurationSec);
        if (pendingKodikSeekSec > 2 && kodikPlayStarted && kodikCurrentTimeSec < pendingKodikSeekSec - 5) {{
          tryPendingKodikSeek('kodik_player_duration_update', false);
        }}
        checkWatchedThreshold(currentEpisode, kodikCurrentTimeSec, kodikDurationSec);
      }}
    }} else if (key === 'kodik_player_current_episode') {{
      const valObj = (msg.value && typeof msg.value === 'object') ? msg.value : null;
      const epTrInfo = extractKodikTranslationFromPayload(valObj || msg, msg);
      if (epTrInfo) {{
        const recentUserPick = (Date.now() - lastSubframeUserPickAtMs) < 4000;
        syncKodikTranslationSelection(epTrInfo.trId, epTrInfo.trTitle, epTrInfo.trEmbedUrl, null, {{
          forceSave: recentUserPick,
          fromUserChange: recentUserPick
        }});
      }}
      const epVal = valObj ? (valObj.episode ?? valObj.number) : msg.value;
      const epNum = Number(epVal);
      if (valObj) {{
        const tot = Number(valObj.episodes_count ?? valObj.total_episodes ?? valObj.count);
        if (Number.isFinite(tot) && tot > kodikReportedMaxEp) {{
          kodikReportedMaxEp = tot;
        }}
      }}
      if (Number.isFinite(epNum) && epNum > 0) {{
        if (epNum > kodikReportedMaxEp) kodikReportedMaxEp = epNum;
        if (epNum !== currentEpisode) {{
          const isEarlySpuriousEp1 = !hasPlaybackActivity && !kodikPlayStarted && epNum === 1 && currentEpisode > 1 && (Date.now() - kodikLoadStartedMs < 2500);
          if (isEarlySpuriousEp1) {{
            logPlayer('[LainyPlayer] kodik_current_episode_ignored_early epReported=' + epNum + ' expectedEp=' + currentEpisode + ' resumeTime=' + Math.floor(pendingKodikSeekSec || pendingSeekSec || 0));
          }} else {{
            logPlayer('[LainyPlayer] kodik_current_episode_changed from=' + currentEpisode + ' to=' + epNum + ' prevResumeTime=' + Math.floor(pendingKodikSeekSec || 0));
            currentEpisode = epNum;
            kodikCurrentTimeSec = 0;
            kodikDurationSec = 0;
            kodikEndedForEp = -1;
            pendingSeekSec = 0;
            resumeSeekCompleted = true;
            pendingKodikSeekSec = 0;
            pendingKodikSeekAttempts = 0;
            pendingKodikSeekSentAfterPlay = false;
            autoSkippedOpEp = -1;
            autoSkippedKodikOpEp = -1;
            nextEpCancelledForEp = -1;
            hideSkipSegmentBtn();
            cancelAutoNextCountdown(false);
            hasPlaybackActivity = true;
            updateTimecodeBadge(0, 0);
            fetchAniSkipTimes(state.shikimoriId, currentEpisode);
            renderEpisodeSelect();
            sendIpc({{ type: 'progress', source: 'kodik', episode: currentEpisode, time: 0, duration: 0, immediate: true }});
          }}
        }} else {{
          renderEpisodeSelect();
          if (pendingKodikSeekSec > 2 && kodikCurrentTimeSec < pendingKodikSeekSec - 5) {{
            tryPendingKodikSeek('kodik_player_current_episode', true);
          }}
        }}
      }}
    }} else if (key === 'kodik_player_time_update' || key === 'kodik_player_time') {{
      const valObj = (msg.value && typeof msg.value === 'object') ? msg.value : null;
      const sec = parseTimeSec(valObj ? (valObj.time ?? valObj.seconds ?? valObj.currentTime) : msg.value);
      if (valObj) {{
        const dOpt = parseTimeSec(valObj.duration);
        if (Number.isFinite(dOpt) && dOpt > 0) kodikDurationSec = dOpt;
      }}
      if (!Number.isFinite(sec)) return;
      if (pendingKodikSeekSec > 2) {{
        if (sec >= pendingKodikSeekSec - 5) {{
          markResumeCompleted('kodik', key, sec, kodikDurationSec);
        }} else if (sec < 12) {{
          kodikPlayStarted = true;
          tryPendingKodikSeek(key, false);
          kodikCurrentTimeSec = sec;
          if (pendingKodikSeekSec > 2) return;
        }} else {{
          logPlayer(
            '[LainyPlayer] resume_seek_abandoned source=kodik trigger=' + key
            + ' ep=' + currentEpisode
            + ' resumeTime=' + Math.floor(pendingKodikSeekSec)
            + ' currentTime=' + Math.floor(sec)
          );
          pendingKodikSeekSec = 0;
          pendingSeekSec = 0;
          resumeSeekCompleted = true;
        }}
      }}
      kodikCurrentTimeSec = sec;
      updateTimecodeBadge(kodikCurrentTimeSec, kodikDurationSec);
      if (sec > 0) hasPlaybackActivity = true;
      const durFloor = Math.max(0, Math.floor(kodikDurationSec || 0));
      const now = Date.now();
      if (now - lastKodikReportMs >= 3000) {{
        lastKodikReportMs = now;
        sendIpc({{ type: 'progress', source: 'kodik', episode: currentEpisode, time: Math.floor(sec), duration: durFloor, immediate: false }});
      }}
      checkWatchedThreshold(currentEpisode, sec, kodikDurationSec);
      evaluateSkipForTime(sec, 'kodik');
      if (autoNextEp && kodikDurationSec > 15 && hasNextEpisode() && nextEpCancelledForEp !== currentEpisode) {{
        const rem = kodikDurationSec - sec;
        if (rem > 0.1 && rem <= 5.2) {{
          nextEpOverlay.style.display = 'flex';
          nextEpLabel.textContent = trUi('Следующая серия через ', 'Next episode in ') + Math.max(1, Math.ceil(rem)) + '...';
        }} else if (!nextEpTimer) {{
          nextEpOverlay.style.display = 'none';
        }}
      }}
    }} else if (key === 'kodik_player_seek') {{
      const sec = parseTimeSec(msg.value && typeof msg.value === 'object' ? (msg.value.time ?? msg.value.seconds) : msg.value);
      if (Number.isFinite(sec)) {{
        kodikCurrentTimeSec = sec;
        updateTimecodeBadge(kodikCurrentTimeSec, kodikDurationSec);
        if (pendingKodikSeekSec > 2 && sec >= pendingKodikSeekSec - 5) {{
          markResumeCompleted('kodik', 'kodik_player_seek', sec, kodikDurationSec);
        }}
        if (sec > 0) hasPlaybackActivity = true;
        checkWatchedThreshold(currentEpisode, sec, kodikDurationSec);
        sendIpc({{ type: 'progress', source: 'kodik', episode: currentEpisode, time: Math.floor(sec), duration: Math.max(0, Math.floor(kodikDurationSec || 0)), immediate: false }});
      }}
    }} else if (key === 'kodik_player_pause' || key === 'anilibria_player_pause' || key === 'anilibria_pause') {{
      const sec = parseTimeSec(msg.value && typeof msg.value === 'object' ? (msg.value.time ?? msg.value.seconds) : msg.value);
      if (Number.isFinite(sec)) kodikCurrentTimeSec = sec;
      const tFloor = Math.max(0, Math.floor(kodikCurrentTimeSec || 0));
      if (!hasPlaybackActivity && tFloor <= 0) return;
      if (tFloor > 0) hasPlaybackActivity = true;
      checkWatchedThreshold(currentEpisode, kodikCurrentTimeSec, kodikDurationSec);
      sendIpc({{ type: 'progress', source: 'kodik', episode: currentEpisode, time: tFloor, duration: Math.max(0, Math.floor(kodikDurationSec || 0)), immediate: true }});
    }} else if (key === 'kodik_player_skip_button') {{
      handleKodikSkipButton(msg.value);
    }} else if (key === 'kodik_player_video_ended') {{
      hideSkipSegmentBtn();
      if (kodikEndedForEp === currentEpisode) return;
      kodikEndedForEp = currentEpisode;
      hasPlaybackActivity = true;
      const dFloor = Math.max(0, Math.floor(kodikDurationSec || kodikCurrentTimeSec || 0));
      markEpisodeWatchedLocallyAndIpc(currentEpisode, dFloor, dFloor, true);
      sendIpc({{ type: 'ended', source: 'kodik', episode: currentEpisode, time: dFloor, duration: dFloor, immediate: true }});
      const nextNum = getNextEpisodeNumber();
      if (autoNextEp && nextNum !== null && nextEpCancelledForEp !== currentEpisode) {{
        if (nextEpOverlay.style.display === 'flex' && !nextEpTimer) {{
          nextEpOverlay.style.display = 'none';
          triggerAutoNextEpisode(nextNum, dFloor, dFloor, 'kodik');
        }} else {{
          startAutoNextCountdown(3);
        }}
      }}
    }} else if (key === 'anilibria_player_time_update' || key === 'anilibria_time_update' || key === 'timeupdate') {{
      const valObj = (msg.value && typeof msg.value === 'object') ? msg.value : msg;
      const sec = parseTimeSec(valObj.time ?? valObj.currentTime ?? valObj.seconds ?? msg.value);
      const dur = parseTimeSec(valObj.duration);
      if (Number.isFinite(sec)) {{
        updateTimecodeBadge(sec, dur);
        if (sec > 0) hasPlaybackActivity = true;
        const now = Date.now();
        if (now - lastProgressMs >= 3000) {{
          lastProgressMs = now;
          sendIpc({{ type: 'progress', source: 'al', episode: currentEpisode, time: Math.floor(sec), duration: Number.isFinite(dur) ? Math.floor(dur) : 0, immediate: false }});
        }}
        if (Number.isFinite(dur) && dur > 0) checkWatchedThreshold(currentEpisode, sec, dur);
        evaluateSkipForTime(sec, 'al');
        if (autoNextEp && Number.isFinite(dur) && dur > 15 && hasNextEpisode() && nextEpCancelledForEp !== currentEpisode) {{
          const rem = dur - sec;
          if (rem > 0.1 && rem <= 5.2) {{
            nextEpOverlay.style.display = 'flex';
            nextEpLabel.textContent = trUi('Следующая серия через ', 'Next episode in ') + Math.max(1, Math.ceil(rem)) + '...';
          }} else if (!nextEpTimer) {{
            nextEpOverlay.style.display = 'none';
          }}
        }}
      }}
    }} else if (key === 'anilibria_player_duration_update' || key === 'durationchange') {{
      const dur = parseTimeSec(msg.value && typeof msg.value === 'object' ? msg.value.duration : (msg.duration ?? msg.value));
      if (Number.isFinite(dur) && dur > 0) {{
        checkWatchedThreshold(currentEpisode, Number(video.currentTime) || 0, dur);
      }}
    }} else if (key === 'anilibria_player_video_ended' || key === 'anilibria_ended' || key === 'ended') {{
      hideSkipSegmentBtn();
      if (alEndedForEp === currentEpisode) return;
      alEndedForEp = currentEpisode;
      hasPlaybackActivity = true;
      const d = Math.max(0, Math.floor(parseTimeSec(msg.duration ?? (msg.value && msg.value.duration)) || getVideoDurationSec() || 0));
      markEpisodeWatchedLocallyAndIpc(currentEpisode, d, d, true);
      sendIpc({{ type: 'ended', source: 'al', episode: currentEpisode, time: d, duration: d, immediate: true }});
      const nextNum = getNextEpisodeNumber();
      if (autoNextEp && nextNum !== null && nextEpCancelledForEp !== currentEpisode) {{
        if (nextEpOverlay.style.display === 'flex' && !nextEpTimer) {{
          nextEpOverlay.style.display = 'none';
          triggerAutoNextEpisode(nextNum, d, d, 'al');
        }} else {{
          startAutoNextCountdown(3);
        }}
      }}
    }}
  }});

  logPlayer(
    '[LainyPlayer] init ep=' + currentEpisode
    + ' resumeTime=' + Math.floor(pendingSeekSec || 0)
    + ' initialTime=' + Math.floor(state.initialTimeSec || 0)
    + ' restored_source=' + getPreferredSource()
    + ' preferred_dub=' + String(state.preferredDub || '')
    + ' translation_id=' + String(state.preferredTranslationId || '')
    + ' loadingAl=' + Boolean(state.loadingAl)
    + ' loadingKodik=' + Boolean(state.loadingKodik)
  );
  evaluateSelection();
  if (HAS_LOCAL_SERVER && (state.loadingAl || state.loadingKodik)) {{
    fetch('/state?t=' + encodeURIComponent(String(state.token)) + '&_=' + Date.now())
      .then(r => r.json())
      .then(d => window.__lainyUpdateSources(d))
      .catch(() => {{}});
  }}
</script>
</body>
</html>"#
    )
}

fn render_watched_row(
    ui: &mut egui::Ui,
    fill: Color32,
    stroke: Option<Stroke>,
    display_text: &str,
    hover_title: &str,
    is_bold: bool,
    entry: Option<&WatchedEntry>,
    show_status_pill: bool,
) -> (bool, bool, bool) {
    let mut clicked_title = false;
    let mut clicked_del = false;
    let mut clicked_plus = false;

    let mut frame = egui::Frame::none()
        .fill(fill)
        .rounding(Rounding::same(6.0))
        .inner_margin(egui::Margin::symmetric(12.0, 7.0));
    if let Some(s) = stroke {
        frame = frame.stroke(s);
    }

    frame.show(ui, |ui| {
        let full_w = ui.available_width().max(60.0);
        ui.allocate_ui_with_layout(
            Vec2::new(full_w, 24.0),
            egui::Layout::right_to_left(egui::Align::Center),
            |ui| {
                if delete_button(ui).clicked() {
                    clicked_del = true;
                }
                ui.add_space(6.0);

                if let Some(e) = entry {
                    let norm_st = normalize_status(&e.status);
                    if norm_st == STATUS_WATCHING {
                        if ui
                            .add(
                                egui::Button::new(
                                    RichText::new("+1")
                                        .size(11.0)
                                        .strong()
                                        .color(Color32::from_rgb(11, 15, 25)),
                                )
                                .fill(Color32::from_rgb(0, 229, 255))
                                .rounding(Rounding::same(6.0))
                                .min_size(Vec2::new(28.0, 20.0)),
                            )
                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                            .on_hover_text(i18n::tr(
                                "Добавить +1 просмотренную серию",
                                "Add +1 watched episode",
                            ))
                            .clicked()
                        {
                            clicked_plus = true;
                        }
                        ui.add_space(4.0);
                    }
                    if show_status_pill {
                        let (st_bg, st_fg) = match norm_st.as_str() {
                            STATUS_WATCHING => (
                                Color32::from_rgb(16, 46, 58),
                                Color32::from_rgb(0, 229, 255),
                            ),
                            STATUS_PLANNED => (
                                Color32::from_rgb(42, 24, 64),
                                Color32::from_rgb(220, 160, 255),
                            ),
                            STATUS_DROPPED => (
                                Color32::from_rgb(56, 26, 32),
                                Color32::from_rgb(235, 130, 130),
                            ),
                            _ => (
                                Color32::from_rgb(22, 46, 34),
                                Color32::from_rgb(120, 225, 165),
                            ),
                        };
                        egui::Frame::none()
                            .fill(st_bg)
                            .rounding(Rounding::same(4.0))
                            .inner_margin(egui::Margin::symmetric(6.0, 2.0))
                            .show(ui, |ui| {
                                ui.label(
                                    RichText::new(status_label(&norm_st))
                                        .size(11.0)
                                        .color(st_fg),
                                );
                            });
                        ui.add_space(4.0);
                    }

                    if let Some(rating) = e.rating {
                        egui::Frame::none()
                            .fill(Color32::from_rgb(46, 40, 20))
                            .rounding(Rounding::same(4.0))
                            .inner_margin(egui::Margin::symmetric(6.0, 2.0))
                            .show(ui, |ui| {
                                ui.label(
                                    RichText::new(format!("★ {rating}"))
                                        .size(11.0)
                                        .strong()
                                        .color(Color32::from_rgb(255, 215, 80)),
                                );
                            });
                        ui.add_space(4.0);
                    }

                    if norm_st == STATUS_WATCHING {
                        let tot = e.effective_total_episodes();
                        if e.current_episode > 0 || tot > 0 {
                            let ep_text = if tot > 0 {
                                if i18n::is_en() {
                                    format!("Ep {} / {}", e.current_episode, tot)
                                } else {
                                    format!("Серия {} / {}", e.current_episode, tot)
                                }
                            } else if i18n::is_en() {
                                format!("Ep {}", e.current_episode)
                            } else {
                                format!("Серия {}", e.current_episode)
                            };
                            egui::Frame::none()
                                .fill(Color32::from_rgb(24, 34, 52))
                                .stroke(Stroke::new(1.0, Color32::from_rgb(48, 72, 110)))
                                .rounding(Rounding::same(4.0))
                                .inner_margin(egui::Margin::symmetric(6.0, 2.0))
                                .show(ui, |ui| {
                                    ui.label(
                                        RichText::new(ep_text)
                                            .size(11.0)
                                            .color(Color32::from_rgb(175, 215, 255)),
                                    );
                                });
                            ui.add_space(4.0);
                        }
                    }

                    if e.has_new_episode {
                        egui::Frame::none()
                            .fill(Color32::from_rgb(56, 16, 46))
                            .stroke(Stroke::new(1.0, Color32::from_rgb(0, 229, 255)))
                            .rounding(Rounding::same(4.0))
                            .inner_margin(egui::Margin::symmetric(6.0, 2.0))
                            .show(ui, |ui| {
                                ui.label(
                                    RichText::new(i18n::tr("Новая серия!", "New episode!"))
                                        .size(11.0)
                                        .strong()
                                        .color(Color32::from_rgb(0, 229, 255)),
                                );
                            });
                        ui.add_space(4.0);
                    }
                }

                ui.add_space(4.0);

                let text_w = ui.available_width().max(20.0);
                ui.allocate_ui_with_layout(
                    Vec2::new(text_w, 24.0),
                    egui::Layout::left_to_right(egui::Align::Center),
                    |ui| {
                        let mut rich = RichText::new(display_text)
                            .size(if stroke.is_some() { 14.0 } else { 15.0 })
                            .color(if is_bold {
                                Color32::from_rgb(236, 240, 250)
                            } else if stroke.is_some() {
                                Color32::from_rgb(210, 218, 232)
                            } else {
                                Color32::from_rgb(230, 235, 245)
                            });
                        if is_bold {
                            rich = rich.strong();
                        }

                        let label_resp = ui
                            .add(
                                egui::Label::new(rich)
                                    .truncate()
                                    .sense(egui::Sense::click()),
                            )
                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                            .on_hover_text(hover_title);
                        if label_resp.clicked() {
                            clicked_title = true;
                        }
                    },
                );
            },
        );
    });

    (clicked_title, clicked_del, clicked_plus)
}

fn delete_button(ui: &mut egui::Ui) -> egui::Response {
    ui.add(
        egui::Button::new(
            RichText::new(i18n::tr("Удалить", "Delete"))
                .size(12.5)
                .color(Color32::from_rgb(225, 120, 120)),
        )
        .fill(Color32::from_rgb(48, 30, 34))
        .rounding(Rounding::same(5.0)),
    )
    .on_hover_cursor(egui::CursorIcon::PointingHand)
}

fn center_crop_uv(tex_size: Vec2, target_size: Vec2) -> egui::Rect {
    if tex_size.x <= 0.0 || tex_size.y <= 0.0 || target_size.x <= 0.0 || target_size.y <= 0.0 {
        return egui::Rect::from_min_max(egui::pos2(0.0, 0.0), egui::pos2(1.0, 1.0));
    }
    let src_aspect = tex_size.x / tex_size.y;
    let dst_aspect = target_size.x / target_size.y;
    if src_aspect > dst_aspect {
        let keep_u = (dst_aspect / src_aspect).clamp(0.05, 1.0);
        let pad = (1.0 - keep_u) * 0.5;
        egui::Rect::from_min_max(egui::pos2(pad, 0.0), egui::pos2(1.0 - pad, 1.0))
    } else if src_aspect < dst_aspect {
        let keep_v = (src_aspect / dst_aspect).clamp(0.05, 1.0);
        let pad = (1.0 - keep_v) * 0.5;
        egui::Rect::from_min_max(egui::pos2(0.0, pad), egui::pos2(1.0, 1.0 - pad))
    } else {
        egui::Rect::from_min_max(egui::pos2(0.0, 0.0), egui::pos2(1.0, 1.0))
    }
}

fn render_poster_placeholder(ui: &mut egui::Ui, size: Vec2, title: &str, rounding: f32) {
    let (rect, _) = ui.allocate_exact_size(size, egui::Sense::hover());
    let hash = title
        .bytes()
        .fold(0usize, |acc, b| acc.wrapping_mul(31).wrapping_add(b as usize));
    let (bg_top, bg_bot, accent) = match hash % 3 {
        0 => (
            Color32::from_rgb(16, 36, 54),
            Color32::from_rgb(12, 18, 30),
            Color32::from_rgb(0, 229, 255),
        ),
        1 => (
            Color32::from_rgb(42, 20, 62),
            Color32::from_rgb(16, 14, 28),
            Color32::from_rgb(213, 0, 249),
        ),
        _ => (
            Color32::from_rgb(56, 20, 46),
            Color32::from_rgb(18, 14, 26),
            Color32::from_rgb(255, 64, 129),
        ),
    };

    let painter = ui.painter_at(rect);
    let r = Rounding::same(rounding);
    painter.rect_filled(rect, r, bg_bot);
    let top_rect = egui::Rect::from_min_max(
        rect.min,
        egui::pos2(rect.max.x, rect.min.y + rect.height() * 0.58),
    );
    painter.rect_filled(
        top_rect,
        Rounding {
            nw: rounding,
            ne: rounding,
            sw: 0.0,
            se: 0.0,
        },
        bg_top,
    );
    let circle_r = (size.x.min(size.y) * 0.28).max(8.0);
    let center = if size.y >= 120.0 {
        egui::pos2(rect.center().x, rect.center().y - 10.0)
    } else {
        rect.center()
    };
    painter.circle_filled(
        center,
        circle_r,
        Color32::from_rgba_unmultiplied(accent.r(), accent.g(), accent.b(), 28),
    );
    painter.rect_stroke(
        rect,
        r,
        Stroke::new(
            1.0_f32,
            Color32::from_rgba_unmultiplied(accent.r(), accent.g(), accent.b(), 95),
        ),
    );

    let initial = title
        .trim()
        .chars()
        .find(|c| c.is_alphanumeric())
        .map(|c| c.to_uppercase().to_string())
        .unwrap_or_else(|| "★".to_string());
    let font_size = (size.y * 0.36).clamp(15.0, 64.0);
    painter.text(
        center,
        egui::Align2::CENTER_CENTER,
        &initial,
        egui::FontId::proportional(font_size),
        accent,
    );
    if size.y >= 120.0 {
        painter.text(
            egui::pos2(rect.center().x, rect.max.y - 24.0),
            egui::Align2::CENTER_CENTER,
            i18n::tr("Нет обложки", "No cover"),
            egui::FontId::proportional(11.5),
            Color32::from_rgb(155, 165, 185),
        );
    }
}

fn info_chip(ui: &mut egui::Ui, text: &str) {
    egui::Frame::none()
        .fill(Color32::from_rgb(33, 39, 51))
        .stroke(Stroke::new(1.0_f32, Color32::from_rgb(52, 62, 80)))
        .rounding(Rounding::same(5.0))
        .inner_margin(egui::Margin::symmetric(8.0, 4.0))
        .show(ui, |ui| {
            ui.label(
                RichText::new(text)
                    .size(12.5)
                    .color(Color32::from_rgb(185, 196, 215)),
            );
        });
}

fn configure_fonts(ctx: &egui::Context) {
    let mut fonts = FontDefinitions::default();
    let font_candidates = [
        r"C:\Windows\Fonts\segoeui.ttf",
        r"C:\Windows\Fonts\arial.ttf",
    ];

    let mut insert_idx = 0;
    for path in font_candidates {
        if let Ok(bytes) = fs::read(path) {
            fonts
                .font_data
                .insert("win_cyrillic".to_string(), FontData::from_owned(bytes));
            fonts
                .families
                .entry(FontFamily::Proportional)
                .or_default()
                .insert(insert_idx, "win_cyrillic".to_string());
            fonts
                .families
                .entry(FontFamily::Monospace)
                .or_default()
                .insert(insert_idx, "win_cyrillic".to_string());
            insert_idx += 1;
            break;
        }
    }

    if let Ok(sym_bytes) = fs::read(r"C:\Windows\Fonts\seguisym.ttf") {
        fonts
            .font_data
            .insert("win_symbols".to_string(), FontData::from_owned(sym_bytes));
        fonts
            .families
            .entry(FontFamily::Proportional)
            .or_default()
            .insert(insert_idx, "win_symbols".to_string());
        fonts
            .families
            .entry(FontFamily::Monospace)
            .or_default()
            .insert(insert_idx, "win_symbols".to_string());
    }

    ctx.set_fonts(fonts);
}

fn load_app_logo(ctx: &egui::Context) -> Option<TextureHandle> {
    let bytes = include_bytes!("../assets/icon.png");
    let img = image::load_from_memory(bytes).ok()?.to_rgba8();
    let (w, h) = img.dimensions();
    let color_img = egui::ColorImage::from_rgba_unmultiplied([w as usize, h as usize], &img);
    Some(ctx.load_texture("app_logo", color_img, egui::TextureOptions::LINEAR))
}

fn load_app_icon() -> Option<egui::IconData> {
    let bytes = include_bytes!("../assets/icon.png");
    let img = image::load_from_memory(bytes).ok()?.to_rgba8();
    let (width, height) = img.dimensions();
    Some(egui::IconData {
        rgba: img.into_raw(),
        width,
        height,
    })
}

fn configure_theme(ctx: &egui::Context) {
    let mut visuals = egui::Visuals::dark();
    visuals.window_fill = Color32::from_rgb(18, 24, 41); // #121829
    visuals.window_stroke = Stroke::new(1.0, Color32::from_rgb(35, 46, 74)); // #232E4A
    visuals.panel_fill = Color32::from_rgb(11, 15, 25); // #0B0F19
    visuals.extreme_bg_color = Color32::from_rgb(11, 15, 25);
    visuals.faint_bg_color = Color32::from_rgb(22, 30, 51); // #161E33
    visuals.widgets.noninteractive.bg_fill = Color32::from_rgb(18, 24, 41);
    visuals.widgets.noninteractive.bg_stroke = Stroke::new(1.0, Color32::from_rgb(35, 46, 74));
    visuals.widgets.inactive.bg_fill = Color32::from_rgb(22, 30, 51);
    visuals.widgets.inactive.bg_stroke = Stroke::new(1.0, Color32::from_rgb(35, 46, 74));
    visuals.widgets.hovered.bg_fill = Color32::from_rgb(30, 42, 72);
    visuals.widgets.hovered.bg_stroke = Stroke::new(1.0, Color32::from_rgb(56, 189, 248)); // #38BDF8
    visuals.widgets.active.bg_fill = Color32::from_rgb(56, 189, 248);
    visuals.selection.bg_fill = Color32::from_rgba_unmultiplied(56, 189, 248, 65);
    visuals.selection.stroke = Stroke::new(1.0, Color32::from_rgb(168, 85, 247)); // #A855F7
    ctx.style_mut(|style| {
        style.visuals = visuals;
        style.interaction.selectable_labels = false;
    });
}

fn main() -> eframe::Result<()> {
    debug_log(&format!(
        "[LainyPlayer] === Session started v{} log_path={} ===",
        APP_VERSION_NUM,
        debug_log_path().display()
    ));
    let user_data_dir = webview2_user_data_dir();
    let _ = std::fs::create_dir_all(&user_data_dir);
    std::env::set_var("WEBVIEW2_USER_DATA_FOLDER", &user_data_dir);

    let mut viewport = egui::ViewportBuilder::default()
        .with_inner_size([1040.0, 800.0])
        .with_min_inner_size([760.0, 580.0])
        .with_title("Lainy Anime Tracker");

    if let Some(icon) = load_app_icon() {
        viewport = viewport.with_icon(Arc::new(icon));
    }

    let options = eframe::NativeOptions {
        viewport,
        ..Default::default()
    };

    eframe::run_native(
        "Lainy Anime Tracker",
        options,
        Box::new(|cc| Ok(Box::new(AniLibertyApp::new(cc)))),
    )
}
