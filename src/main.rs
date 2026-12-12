#![windows_subsystem = "windows"]

mod api;
mod firebase;
mod firebase_config;
mod models;
mod storage;

use std::collections::{HashMap, HashSet};
use std::fs;
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use eframe::egui::{
    self, Color32, ColorImage, FontData, FontDefinitions, FontFamily, RichText, Rounding, Stroke,
    TextureHandle, TextureOptions, Vec2,
};
use serde::Deserialize;

use api::{FetchedMetadata, ReleaseUpdate};
use firebase::AuthSession;
use firebase_config::FirebaseConfig;
use models::{
    normalize_status, status_label, AnimeEpisode, AnimeRelease, AnimeSource, WatchedEntry,
    STATUS_DROPPED, STATUS_PLANNED, STATUS_WATCHED, STATUS_WATCHING,
};

const APP_VERSION: &str = "v1.3.0";
const APP_VERSION_NUM: &str = "1.3.0";
const GITHUB_OWNER: &str = "Lainy1";
const GITHUB_REPO: &str = "lainy-anime-tracker";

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
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum PlayerTab {
    Kodik,
    AniLiberty,
}

enum ImageState<'a> {
    Loaded(&'a TextureHandle),
    Loading,
    Failed,
}

enum SearchOutcome {
    List(Result<Vec<AnimeRelease>, String>),
    Direct(Result<AnimeRelease, String>),
}

type SearchMsg = (u64, SearchOutcome);
type ImageMsg = (String, Result<ColorImage, String>);
type DetailMsg = (String, Result<FetchedMetadata, String>);
type EpisodesMsg = (String, Result<Vec<AnimeEpisode>, String>);
type KodikProbeMsg = (u64, Result<String, String>);
type OngoingCheckMsg = (String, u32, Option<u32>);

#[derive(Deserialize)]
struct PlayerIpcEvent {
    #[serde(rename = "type")]
    kind: String,
    #[serde(default)]
    episode: u32,
    #[serde(default)]
    time: u32,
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
    },
    SyncError(String),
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
    kodik_tx: Sender<KodikProbeMsg>,
    kodik_rx: Receiver<KodikProbeMsg>,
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

    // Inline player (WebView2 via wry)
    player_webview: Option<wry::WebView>,
    player_webview_failed: bool,
    is_player_fullscreen: bool,
    last_webview_bounds: Option<(i32, i32, u32, u32)>,
    ipc_tx: Sender<String>,
    ipc_rx: Receiver<String>,
    player_tab: PlayerTab,
    player_loaded_url: Option<String>,
    kodik_probing_id: Option<u64>,
    kodik_resolved_urls: HashMap<u64, Result<String, String>>,
    al_loaded_stream_key: Option<String>,
    al_episodes_key: Option<String>,
    al_episodes: Vec<AnimeEpisode>,
    al_episodes_loading: bool,
    al_episodes_error: Option<String>,
    al_selected_ep: usize,
    al_selected_quality: u16,
    pending_resume_episode: Option<u32>,
    pending_resume_sec: u32,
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
            let upd = api::check_github_update(GITHUB_OWNER, GITHUB_REPO, APP_VERSION_NUM, ".exe");
            let _ = update_tx.send(upd);
            ctx_upd.request_repaint();
        });

        let firebase_cfg = FirebaseConfig::load(&storage::data_dir());
        let session = firebase::load_session();
        let app_logo = load_app_logo(&cc.egui_ctx);
        let sync_meta = storage::load_sync_meta();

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
            player_webview: None,
            player_webview_failed: false,
            is_player_fullscreen: false,
            last_webview_bounds: None,
            ipc_tx,
            ipc_rx,
            player_tab: PlayerTab::Kodik,
            player_loaded_url: None,
            kodik_probing_id: None,
            kodik_resolved_urls: HashMap::new(),
            al_loaded_stream_key: None,
            al_episodes_key: None,
            al_episodes: Vec::new(),
            al_episodes_loading: false,
            al_episodes_error: None,
            al_selected_ep: 0,
            al_selected_quality: 1080,
            pending_resume_episode: None,
            pending_resume_sec: 0,
        };

        if app.session.is_some() && app.firebase_cfg.is_configured() {
            app.auto_sync_async(&cc.egui_ctx);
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
                SearchOutcome::List(Ok(items)) => {
                    self.search_results = items;
                    self.search_error = None;
                }
                SearchOutcome::List(Err(err)) => {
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

        while let Ok((key, res)) = self.detail_rx.try_recv() {
            self.loading_details.remove(&key);
            let is_force = self.force_refresh_keys.remove(&key);
            let meta_opt = res.ok();
            self.fetched_metadata.insert(key.clone(), meta_opt.clone());

            if let Some(meta) = meta_opt {
                if is_force {
                    for u in [meta.poster_url.as_deref(), meta.thumb_url.as_deref()]
                        .into_iter()
                        .flatten()
                    {
                        self.textures.remove(u);
                        self.failed_images.remove(u);
                    }
                }
                if let Screen::Detail(ref mut r) = self.screen {
                    let r_key = detail_cache_key(r);
                    if r_key == key {
                        if is_force {
                            overwrite_release_with_metadata(r, &meta);
                        } else {
                            apply_metadata_to_release(r, &meta);
                        }
                    }
                }
                let mut updated = false;
                for w in &mut self.watched {
                    let w_key = storage::normalize_title_key(&w.title);
                    let matches = w_key == key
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

        while let Ok((key, res)) = self.episodes_rx.try_recv() {
            if self.al_episodes_key.as_deref() == Some(key.as_str()) {
                self.al_episodes_loading = false;
                match res {
                    Ok(eps) => {
                        self.al_episodes = eps;
                        self.al_episodes_error = None;
                        let selected_idx = self
                            .pending_resume_episode
                            .take()
                            .and_then(|ep_num| find_episode_index(&self.al_episodes, ep_num))
                            .unwrap_or(0);
                        self.al_selected_ep = selected_idx;
                        self.al_loaded_stream_key = None;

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

                        if self.player_tab == PlayerTab::Kodik && !self.al_episodes.is_empty() {
                            if let Screen::Detail(ref r) = self.screen {
                                if let Some(sh_id) = r.effective_shikimori_id() {
                                    if matches!(self.kodik_resolved_urls.get(&sh_id), Some(Err(_))) {
                                        self.player_tab = PlayerTab::AniLiberty;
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
            }
        }

        while let Ok((sh_id, res)) = self.kodik_rx.try_recv() {
            if self.kodik_probing_id == Some(sh_id) {
                self.kodik_probing_id = None;
            }
            let is_err = res.is_err();
            self.kodik_resolved_urls.insert(sh_id, res);
            if is_err && self.player_tab == PlayerTab::Kodik && !self.al_episodes.is_empty() {
                self.player_tab = PlayerTab::AniLiberty;
            }
        }

        while let Ok(msg) = self.ipc_rx.try_recv() {
            match msg.as_str() {
                "enter_fullscreen" => self.set_player_fullscreen(ctx, true),
                "exit_fullscreen" => self.set_player_fullscreen(ctx, false),
                "toggle_fullscreen" => self.set_player_fullscreen(ctx, !self.is_player_fullscreen),
                other => {
                    if let Ok(ev) = serde_json::from_str::<PlayerIpcEvent>(other) {
                        match ev.kind.as_str() {
                            "progress" => {
                                self.record_player_progress(ctx, ev.episode, ev.time, false);
                            }
                            "ended" => {
                                self.record_player_progress(ctx, ev.episode, ev.time, true);
                            }
                            _ => {}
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

        if self.is_player_fullscreen && ctx.input(|i| i.key_pressed(egui::Key::Escape)) {
            self.set_player_fullscreen(ctx, false);
        }

        if let Some((_, until)) = &self.toast {
            if Instant::now() >= *until {
                self.toast = None;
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
                    self.auth_notice = Some(("Вход выполнен успешно".to_string(), false));
                    let _ = firebase::save_session(&session);
                    self.session = Some(session);

                    match cloud_entries {
                        Some(items) if !items.is_empty() => {
                            self.watched = items;
                            let _ = storage::save_watched(&self.watched);
                            self.local_updated_at = cloud_updated_at.max(firebase::now_unix());
                            self.is_dirty = false;
                            self.dirty_push_deadline = None;
                            storage::save_sync_meta(&storage::SyncMeta {
                                local_updated_at: self.local_updated_at,
                                last_synced_at: firebase::now_unix(),
                            });
                            let hhmm = local_hh_mm();
                            self.last_sync_hhmm = Some(hhmm.clone());
                            self.cloud_status = Some(format!("Автосинхронизация • {hhmm}"));
                            if !self.ongoing_check_started {
                                self.start_ongoing_check(ctx);
                            }
                        }
                        _ => {
                            if !self.watched.is_empty() {
                                self.push_cloud_async(ctx);
                            } else {
                                let hhmm = local_hh_mm();
                                self.last_sync_hhmm = Some(hhmm.clone());
                                self.cloud_status = Some(format!("Автосинхронизация • {hhmm}"));
                            }
                        }
                    }
                }
                FirebaseMsg::AuthError(err) => {
                    self.auth_busy = false;
                    self.auth_notice = Some((err, true));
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

                    match cloud_entries {
                        Some(items) if !items.is_empty() => {
                            self.watched = items;
                            let _ = storage::save_watched(&self.watched);
                            self.local_updated_at = cloud_updated_at.max(firebase::now_unix());
                            self.is_dirty = false;
                            self.dirty_push_deadline = None;
                            storage::save_sync_meta(&storage::SyncMeta {
                                local_updated_at: self.local_updated_at,
                                last_synced_at: firebase::now_unix(),
                            });
                            let hhmm = local_hh_mm();
                            self.last_sync_hhmm = Some(hhmm.clone());
                            self.cloud_status = Some(format!("Автосинхронизация • {hhmm}"));
                            self.start_ongoing_check(ctx);
                        }
                        _ => {
                            if !self.watched.is_empty() {
                                self.push_cloud_async(ctx);
                            } else {
                                let hhmm = local_hh_mm();
                                self.last_sync_hhmm = Some(hhmm.clone());
                                self.cloud_status = Some(format!("Автосинхронизация • {hhmm}"));
                            }
                        }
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
                    self.watched = cloud_entries;
                    let _ = storage::save_watched(&self.watched);
                    self.local_updated_at = cloud_updated_at;
                    self.is_dirty = false;
                    self.dirty_push_deadline = None;
                    storage::save_sync_meta(&storage::SyncMeta {
                        local_updated_at: self.local_updated_at,
                        last_synced_at: firebase::now_unix(),
                    });
                    let hhmm = local_hh_mm();
                    self.last_sync_hhmm = Some(hhmm.clone());
                    self.cloud_status = Some(format!("Автосинхронизация • {hhmm}"));
                    self.start_ongoing_check(ctx);
                }
                FirebaseMsg::AutoSyncUpToDate(session) => {
                    self.cloud_busy = false;
                    let _ = firebase::save_session(&session);
                    self.session = Some(session);
                    let hhmm = local_hh_mm();
                    self.last_sync_hhmm = Some(hhmm.clone());
                    self.cloud_status = Some(format!("Автосинхронизация • {hhmm}"));
                }
                FirebaseMsg::SyncPushSuccess { session, pushed_at } => {
                    self.cloud_busy = false;
                    let _ = firebase::save_session(&session);
                    self.session = Some(session);
                    if pushed_at >= self.local_updated_at {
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
                }
                FirebaseMsg::SyncError(err) => {
                    self.cloud_busy = false;
                    self.cloud_status = Some(format!("Офлайн ({err})"));
                }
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

    fn get_or_load_image(&mut self, ctx: &egui::Context, url: &str) -> ImageState<'_> {
        if self.textures.contains_key(url) {
            return ImageState::Loaded(&self.textures[url]);
        }
        if self.failed_images.contains(url) {
            return ImageState::Failed;
        }
        if !self.loading_images.contains(url) {
            self.loading_images.insert(url.to_string());
            let url_owned = url.to_string();
            let tx = self.image_tx.clone();
            let ctx_clone = ctx.clone();

            thread::spawn(move || {
                let res = api::download_image(&url_owned);
                let _ = tx.send((url_owned, res));
                ctx_clone.request_repaint();
            });
        }
        ImageState::Loading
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
            let eng = release.name.english.clone();
            let source = release.source;
            let id = release.id;
            let sh_id = release.effective_shikimori_id();
            thread::spawn(move || {
                let res = api::fetch_anime_metadata(&title, eng.as_deref(), source, id, sh_id);
                let _ = tx.send((key, res));
                ctx_clone.request_repaint();
            });
        }
        true
    }

    fn force_refresh_metadata(&mut self, ctx: &egui::Context, release: &AnimeRelease) {
        let key = detail_cache_key(release);
        self.fetched_metadata.remove(&key);
        self.loading_details.remove(&key);
        self.force_refresh_keys.insert(key.clone());
        self.loading_details.insert(key.clone());

        if let Some(old) = release.poster_full_url() {
            self.textures.remove(&old);
            self.failed_images.remove(&old);
        }
        if let Some(old_t) = release.poster_thumb_url() {
            self.textures.remove(&old_t);
            self.failed_images.remove(&old_t);
        }

        let tx = self.detail_tx.clone();
        let ctx_clone = ctx.clone();
        let title = release.display_title().to_string();
        let eng = release.name.english.clone();
        let source = release.source;
        let id = release.id;
        let sh_id = release.effective_shikimori_id();
        thread::spawn(move || {
            let res = api::fetch_anime_metadata(&title, eng.as_deref(), source, id, sh_id);
            let _ = tx.send((key, res));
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
        self.al_selected_ep = 0;
        self.al_loaded_stream_key = None;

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

    fn ensure_kodik_url(&mut self, ctx: &egui::Context, sh_id: u64) {
        if self.kodik_resolved_urls.contains_key(&sh_id) || self.kodik_probing_id == Some(sh_id) {
            return;
        }
        self.kodik_probing_id = Some(sh_id);
        let tx = self.kodik_tx.clone();
        let ctx_clone = ctx.clone();
        thread::spawn(move || {
            let res = api::probe_kodik_player_url(sh_id);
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

    fn open_detail(&mut self, ctx: &egui::Context, release: AnimeRelease) {
        self.player_tab = if release.source == AnimeSource::AniLiberty && release.id > 0 {
            PlayerTab::AniLiberty
        } else {
            PlayerTab::Kodik
        };
        self.player_loaded_url = None;
        self.kodik_probing_id = None;
        self.al_loaded_stream_key = None;
        self.al_episodes_key = None;
        self.al_episodes.clear();
        self.al_episodes_error = None;
        self.al_episodes_loading = false;
        self.al_selected_ep = 0;
        self.last_webview_bounds = None;
        self.pending_resume_episode = None;
        self.pending_resume_sec = 0;

        if let Some(idx) = self.find_watched_index(&release) {
            if self.watched[idx].has_new_episode {
                self.watched[idx].has_new_episode = false;
                self.mark_dirty_and_save(ctx);
            }
            if self.watched[idx].current_episode > 0 {
                self.pending_resume_episode = Some(self.watched[idx].current_episode);
                self.pending_resume_sec = self.watched[idx].timestamp_sec;
            }
        }

        self.screen = Screen::Detail(release);
    }

    fn close_detail(&mut self, ctx: &egui::Context) {
        if self.is_player_fullscreen {
            self.set_player_fullscreen(ctx, false);
        }
        if let Some(wv) = &self.player_webview {
            let _ = wv.set_visible(false);
            let _ = wv.load_url("about:blank");
        }
        self.last_webview_bounds = None;
        self.player_loaded_url = None;
        self.al_loaded_stream_key = None;
        self.screen = Screen::Home;
    }

    fn find_watched_index(&self, release: &AnimeRelease) -> Option<usize> {
        let title_key = storage::normalize_title_key(release.display_title());
        self.watched.iter().position(|w| {
            (release.id != 0 && w.id == release.id && w.source == release.source)
                || storage::normalize_title_key(&w.title) == title_key
        })
    }

    fn set_entry_status(&mut self, ctx: &egui::Context, release: &AnimeRelease, new_status: &str) {
        let norm = normalize_status(new_status);
        if let Some(idx) = self.find_watched_index(release) {
            if self.watched[idx].status != norm {
                self.watched[idx].status = norm.clone();
                if norm == STATUS_WATCHING {
                    self.watched[idx].has_new_episode = false;
                }
                self.mark_dirty_and_save(ctx);
            }
        } else {
            self.watched
                .push(WatchedEntry::from_release_with_status(release, &norm));
            self.mark_dirty_and_save(ctx);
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
        ended: bool,
    ) {
        let release = match &self.screen {
            Screen::Detail(r) => r.clone(),
            Screen::Home => return,
        };
        if episode == 0 {
            return;
        }
        let idx = if let Some(i) = self.find_watched_index(&release) {
            i
        } else {
            self.watched
                .push(WatchedEntry::from_release_with_status(&release, STATUS_WATCHING));
            self.watched.len() - 1
        };

        let ep_count_hint = self.al_episodes.len() as u32;
        let entry = &mut self.watched[idx];
        if entry.status == STATUS_PLANNED {
            entry.status = STATUS_WATCHING.to_string();
        }
        if ep_count_hint > 0 && entry.effective_total_episodes() == 0 {
            entry.total_episodes = ep_count_hint;
            entry.episodes_total = Some(ep_count_hint);
        }
        entry.current_episode = episode;
        entry.timestamp_sec = if ended { 0 } else { time_sec };
        entry.has_new_episode = false;

        let total = entry.effective_total_episodes().max(ep_count_hint);
        let completed_season = ended && total > 0 && episode >= total;
        if completed_season {
            entry.status = STATUS_WATCHED.to_string();
            entry.timestamp_sec = 0;
            self.toast = Some((
                "Сезон завершён! Перенесено в «Просмотрено»".to_string(),
                Instant::now() + Duration::from_secs(4),
            ));
        }

        self.mark_dirty_and_save(ctx);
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
        let cfg = self.firebase_cfg.clone();
        let local_entries = self.watched.clone();
        let local_updated_at = self.local_updated_at;
        let is_dirty = self.is_dirty;
        let tx = self.firebase_tx.clone();
        let ctx_clone = ctx.clone();
        self.cloud_busy = true;
        self.cloud_status = Some("Синхронизация...".to_string());

        thread::spawn(move || {
            match firebase::fetch_cloud_watched(&cfg, &session) {
                Ok((fresh_session, snap)) => {
                    let has_cloud_items = snap
                        .entries
                        .as_ref()
                        .map(|e| !e.is_empty())
                        .unwrap_or(false);
                    if !is_dirty && has_cloud_items && snap.updated_at > local_updated_at {
                        let _ = tx.send(FirebaseMsg::AutoSyncPulled {
                            session: fresh_session,
                            cloud_entries: snap.entries.unwrap_or_default(),
                            cloud_updated_at: snap.updated_at,
                        });
                    } else if is_dirty
                        || (!local_entries.is_empty() && local_updated_at > snap.updated_at)
                        || (!local_entries.is_empty() && !has_cloud_items)
                    {
                        let push_ts = local_updated_at.max(firebase::now_unix());
                        match firebase::push_cloud_watched(&cfg, &fresh_session, &local_entries, push_ts) {
                            Ok((s2, ts)) => {
                                let _ = tx.send(FirebaseMsg::SyncPushSuccess {
                                    session: s2,
                                    pushed_at: ts,
                                });
                            }
                            Err(err) => {
                                let _ = tx.send(FirebaseMsg::SyncError(err));
                            }
                        }
                    } else if has_cloud_items && local_entries.is_empty() {
                        let _ = tx.send(FirebaseMsg::AutoSyncPulled {
                            session: fresh_session,
                            cloud_entries: snap.entries.unwrap_or_default(),
                            cloud_updated_at: snap.updated_at,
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

    fn push_cloud_async(&mut self, ctx: &egui::Context) {
        let Some(session) = self.session.clone() else {
            return;
        };
        let cfg = self.firebase_cfg.clone();
        let entries = self.watched.clone();
        let push_ts = self.local_updated_at.max(firebase::now_unix());
        let tx = self.firebase_tx.clone();
        let ctx_clone = ctx.clone();
        self.cloud_busy = true;
        self.cloud_status = Some("Сохранение в облако...".to_string());

        thread::spawn(move || {
            match firebase::push_cloud_watched(&cfg, &session, &entries, push_ts) {
                Ok((fresh_session, ts)) => {
                    let _ = tx.send(FirebaseMsg::SyncPushSuccess {
                        session: fresh_session,
                        pushed_at: ts,
                    });
                }
                Err(err) => {
                    let _ = tx.send(FirebaseMsg::SyncError(err));
                }
            }
            ctx_clone.request_repaint();
        });
    }

    fn start_auth(&mut self, ctx: &egui::Context, is_signup: bool) {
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

    fn logout(&mut self) {
        firebase::clear_session();
        storage::clear_watched_cache();
        storage::clear_sync_meta();
        self.session = None;
        self.watched.clear();
        self.open_folders.clear();
        self.cloud_status = None;
        self.cloud_busy = false;
        self.is_dirty = false;
        self.dirty_push_deadline = None;
        self.local_updated_at = 0;
        self.last_sync_hhmm = None;
        self.auth_notice = Some(("Вы вышли из аккаунта.".to_string(), false));
    }

    fn export_to_txt(&mut self) {
        if let Some(path) = rfd::FileDialog::new()
            .set_file_name("anime_list.txt")
            .add_filter("Текстовый файл", &["txt"])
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
            .add_filter("Текстовые файлы", &["txt"])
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

    fn render_home(&mut self, ctx: &egui::Context, ui: &mut egui::Ui) {
        let total_count = self.watched.len();
        let mut watching_count = 0usize;
        let mut planned_count = 0usize;
        let mut watched_count = 0usize;
        let mut dropped_count = 0usize;
        for w in &self.watched {
            match normalize_status(&w.status).as_str() {
                STATUS_WATCHING => watching_count += 1,
                STATUS_PLANNED => planned_count += 1,
                STATUS_DROPPED => dropped_count += 1,
                _ => watched_count += 1,
            }
        }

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
                            RichText::new(format!("✦ Всего: {total_count}"))
                                .size(12.5)
                                .strong()
                                .color(Color32::from_rgb(0, 229, 255)),
                        );
                    });

                ui.add_space(6.0);

                if ui
                    .add(
                        egui::Button::new(
                            RichText::new("Сохранить в .txt")
                                .size(12.0)
                                .color(Color32::from_rgb(220, 230, 250)),
                        )
                        .fill(Color32::from_rgb(22, 27, 42))
                        .stroke(Stroke::new(1.0, Color32::from_rgb(54, 68, 102)))
                        .rounding(Rounding::same(7.0)),
                    )
                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                    .clicked()
                {
                    self.export_to_txt();
                }

                ui.add_space(5.0);

                if ui
                    .add(
                        egui::Button::new(
                            RichText::new("Загрузить из .txt")
                                .size(12.0)
                                .color(Color32::from_rgb(220, 230, 250)),
                        )
                        .fill(Color32::from_rgb(22, 27, 42))
                        .stroke(Stroke::new(1.0, Color32::from_rgb(54, 68, 102)))
                        .rounding(Rounding::same(7.0)),
                    )
                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                    .clicked()
                {
                    self.import_from_txt(ctx);
                }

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
                        .on_hover_text("Синхронизировать с облаком")
                        .clicked()
                    {
                        self.auto_sync_async(ctx);
                    }
                    if let Some(status) = &self.cloud_status {
                        ui.add_space(4.0);
                        let is_err = status.starts_with("Офлайн");
                        ui.label(
                            RichText::new(status)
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

                let (acc_label, acc_fill, acc_stroke, acc_fg) = if let Some(sess) = &self.session {
                    (
                        format!("✨ {}", sess.email),
                        Color32::from_rgb(20, 44, 58),
                        Color32::from_rgb(0, 229, 255),
                        Color32::from_rgb(160, 248, 255),
                    )
                } else {
                    (
                        "✨ Войти / Облако".to_string(),
                        Color32::from_rgb(42, 22, 62),
                        Color32::from_rgb(213, 0, 249),
                        Color32::from_rgb(245, 200, 255),
                    )
                };
                if ui
                    .add(
                        egui::Button::new(RichText::new(acc_label).size(12.0).color(acc_fg))
                            .fill(acc_fill)
                            .stroke(Stroke::new(1.0, acc_stroke))
                            .rounding(Rounding::same(7.0)),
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
                                RichText::new(format!("⬆ Обновить до {}", upd.tag_name))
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

        if let Some((msg, _)) = &self.toast {
            ui.add_space(6.0);
            ui.label(
                RichText::new(msg)
                    .size(13.0)
                    .color(Color32::from_rgb(120, 225, 165)),
            );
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
                            .hint_text("Поиск аниме, ссылка Shikimori/AniLiberty или ID...")
                            .font(egui::FontId::proportional(15.5))
                            .frame(false)
                            .desired_width(input_w);

                        let response = ui.add(text_edit);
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
                                        .on_hover_text("Очистить поиск");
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
                self.debounce_deadline = Some(Instant::now() + Duration::from_millis(350));
                ctx.request_repaint_after(Duration::from_millis(360));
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
            ui.label(RichText::new(err).color(Color32::from_rgb(240, 100, 100)).size(13.0));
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

        // Status Tabs + Stats button
        ui.horizontal_wrapped(|ui| {
            let tabs = [
                (HomeTab::All, format!("Все ({total_count})")),
                (HomeTab::Watching, format!("Смотрю ({watching_count})")),
                (HomeTab::Planned, format!("В планах ({planned_count})")),
                (HomeTab::Watched, format!("Просмотрено ({watched_count})")),
                (HomeTab::Dropped, format!("Брошено ({dropped_count})")),
                (HomeTab::Stats, "📊 Статистика".to_string()),
            ];
            for (tab, label) in tabs {
                let active = self.home_tab == tab;
                let (fill, stroke_c, fg) = if active {
                    if tab == HomeTab::Stats {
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
                    self.home_tab = tab;
                }
            }
        });

        ui.add_space(6.0);
        ui.separator();
        ui.add_space(8.0);

        if self.home_tab == HomeTab::Stats {
            self.render_stats(ui);
            return;
        }

        let filtered: Vec<(usize, WatchedEntry)> = self
            .watched
            .iter()
            .enumerate()
            .filter(|(_, w)| match self.home_tab {
                HomeTab::All => true,
                HomeTab::Watching => normalize_status(&w.status) == STATUS_WATCHING,
                HomeTab::Planned => normalize_status(&w.status) == STATUS_PLANNED,
                HomeTab::Watched => normalize_status(&w.status) == STATUS_WATCHED,
                HomeTab::Dropped => normalize_status(&w.status) == STATUS_DROPPED,
                HomeTab::Stats => false,
            })
            .map(|(i, w)| (i, w.clone()))
            .collect();

        if filtered.is_empty() {
            ui.vertical_centered(|ui| {
                ui.add_space(ui.available_height() * 0.28);
                let empty_msg = if self.watched.is_empty() {
                    "Список пока пуст"
                } else {
                    "В этой категории пока нет тайтлов"
                };
                ui.label(
                    RichText::new(empty_msg)
                        .size(17.0)
                        .color(Color32::from_rgb(175, 182, 196)),
                );
                ui.add_space(6.0);
                ui.label(
                    RichText::new(
                        "Введите от 3 символов (или ссылку Shikimori / AniLiberty) в строку поиска сверху.",
                    )
                    .size(13.5)
                    .color(Color32::from_rgb(120, 128, 142)),
                );
            });
            return;
        }

        let groups = storage::group_watched_indexed(&filtered);
        let show_status_pill = self.home_tab == HomeTab::All;
        let mut open_release: Option<AnimeRelease> = None;
        let mut remove_indices: Vec<usize> = Vec::new();
        let mut toggle_folder: Option<String> = None;

        egui::ScrollArea::vertical()
            .id_salt("watched_scroll")
            .auto_shrink([false, false])
            .show(ui, |ui| {
                for (group_idx, group) in groups.iter().enumerate() {
                    let row_bg = if group_idx % 2 == 0 {
                        Color32::from_rgb(22, 27, 42)
                    } else {
                        Color32::from_rgb(16, 19, 30)
                    };

                    if group.items.len() == 1 {
                        let (orig_idx, entry) = &group.items[0];
                        let label_text = format!("{}. {}", group_idx + 1, entry.title);
                        let (clicked_title, clicked_del) = render_watched_row(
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

                        let (clicked_folder, clicked_del) = render_watched_row(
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
                                    let (clicked_item, clicked_item_del) = render_watched_row(
                                        ui,
                                        Color32::from_rgb(20, 24, 32),
                                        Some(Stroke::new(
                                            1.0_f32,
                                            Color32::from_rgb(38, 45, 58),
                                        )),
                                        &format!("• {}", entry.title),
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
                                });
                            }
                        }
                    }
                    ui.add_space(4.0);
                }
            });

        if let Some(key) = toggle_folder {
            if !self.open_folders.remove(&key) {
                self.open_folders.insert(key);
            }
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

    fn render_stats(&self, ui: &mut egui::Ui) {
        let mut watching = 0usize;
        let mut planned = 0usize;
        let mut watched = 0usize;
        let mut dropped = 0usize;
        let mut total_episodes = 0u64;
        let mut genre_counts: HashMap<String, usize> = HashMap::new();

        for entry in &self.watched {
            let st = normalize_status(&entry.status);
            match st.as_str() {
                STATUS_WATCHING => {
                    watching += 1;
                    total_episodes += entry.current_episode as u64;
                    for g in &entry.genres {
                        let trimmed = g.trim();
                        if !trimmed.is_empty() {
                            *genre_counts.entry(trimmed.to_string()).or_insert(0) += 1;
                        }
                    }
                }
                STATUS_PLANNED => planned += 1,
                STATUS_DROPPED => dropped += 1,
                _ => {
                    watched += 1;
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

        let total_titles = self.watched.len();
        let total_minutes = total_episodes * 24;
        let total_hours = total_minutes as f64 / 60.0;
        let total_days = total_hours / 24.0;

        let mut top_genres: Vec<(String, usize)> = genre_counts.into_iter().collect();
        top_genres.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
        top_genres.truncate(3);

        egui::ScrollArea::vertical()
            .id_salt("stats_scroll")
            .auto_shrink([false, false])
            .show(ui, |ui| {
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
                                RichText::new("✦ Всего тайтлов")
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
                                RichText::new(format!(
                                    "Просмотрено: {watched}  •  Смотрю: {watching}\nВ планах: {planned}  •  Брошено: {dropped}"
                                ))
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
                                RichText::new("▶ Просмотрено серий и время")
                                    .size(14.0)
                                    .color(Color32::from_rgb(160, 178, 208)),
                            );
                            ui.add_space(6.0);
                            ui.label(
                                RichText::new(format!("{total_episodes} сер."))
                                    .size(34.0)
                                    .strong()
                                    .color(Color32::from_rgb(234, 128, 252)),
                            );
                            ui.add_space(8.0);
                            ui.label(
                                RichText::new(format!(
                                    "Затрачено времени (~24 мин/серия):\n{total_hours:.1} ч. ({total_days:.1} дн.)"
                                ))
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
                            RichText::new("★ Топ-3 любимых жанра (Смотрю и Просмотрено)")
                                .size(15.0)
                                .strong()
                                .color(Color32::from_rgb(240, 246, 255)),
                        );
                        ui.add_space(10.0);
                        if top_genres.is_empty() {
                            ui.label(
                                RichText::new(
                                    "Недостаточно данных о жанрах. Откройте карточки тайтлов или нажмите «↻ Обновить данные».",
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
                                        RichText::new(format!("{}. {genre}", i + 1))
                                            .size(13.5)
                                            .strong()
                                            .color(Color32::from_rgb(230, 238, 250)),
                                    );
                                    ui.with_layout(
                                        egui::Layout::right_to_left(egui::Align::Center),
                                        |ui| {
                                            ui.label(
                                                RichText::new(format!("{cnt} тайтл."))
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
            });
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
                            RichText::new("Поиск аниме...")
                                .size(14.0)
                                .color(Color32::from_rgb(170, 180, 195)),
                        );
                    });
                    return;
                }

                if let Some(err) = &self.search_error {
                    ui.label(
                        RichText::new(err)
                            .size(13.5)
                            .color(Color32::from_rgb(240, 110, 110)),
                    );
                    return;
                }

                if self.search_results.is_empty() {
                    ui.label(
                        RichText::new("Ничего не найдено")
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
                                        if let Some(url) = thumb_url.as_deref() {
                                            match self.get_or_load_image(ctx, url) {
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
                                                    ui.allocate_space(thumb_size);
                                                }
                                            }
                                        } else {
                                            ui.allocate_space(thumb_size);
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
    ) -> Option<(egui::Rect, PlayerContent)> {
        let mut go_back = false;
        let mut refresh_meta_clicked = false;
        ui.horizontal(|ui| {
            let back_clicked = ui
                .scope(|ui| {
                    ui.spacing_mut().button_padding = Vec2::new(14.0, 7.0);
                    ui.add(
                        egui::Button::new(
                            RichText::new("← Назад")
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
                                "↻ Обновление..."
                            } else {
                                "↻ Обновить данные"
                            })
                            .size(13.0)
                            .color(Color32::from_rgb(0, 229, 255)),
                        )
                        .fill(Color32::from_rgb(20, 34, 48))
                        .stroke(Stroke::new(1.0, Color32::from_rgb(44, 86, 112)))
                        .rounding(Rounding::same(7.0)),
                    )
                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                    .clicked()
                {
                    refresh_meta_clicked = true;
                }
            });
        });

        if refresh_meta_clicked {
            self.force_refresh_metadata(ctx, &release);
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
        let is_loading_meta = if needs_poster || needs_desc || needs_sh_id {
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
        let mut new_note_val: Option<String> = None;
        let mut player_target: Option<(egui::Rect, PlayerContent)> = None;

        let sh_id = release.effective_shikimori_id();
        if let Some(id) = sh_id {
            if self.player_tab == PlayerTab::Kodik {
                self.ensure_kodik_url(ctx, id);
            }
        }
        let kodik_fallback_url = match sh_id {
            Some(id) => match self.kodik_resolved_urls.get(&id) {
                Some(Ok(u)) => Some(u.clone()),
                _ => Some(format!("https://kodik.info/find-player?shikimoriID={id}")),
            },
            None => None,
        };

        let mut toggle_fullscreen_clicked = false;
        let total_avail_h = ui.available_height().max(420.0);
        let left_w = 260.0_f32;

        ui.horizontal_top(|ui| {
            // ==================== LEFT COLUMN (fixed width ~260px) ====================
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
                            if let Some(url) = poster_url.as_deref() {
                                match self.get_or_load_image(ctx, url) {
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
                                        ui.allocate_ui_with_layout(
                                            poster_size,
                                            egui::Layout::centered_and_justified(
                                                egui::Direction::LeftToRight,
                                            ),
                                            |ui| {
                                                ui.label(
                                                    RichText::new("Нет постера")
                                                        .color(Color32::GRAY)
                                                        .size(13.5),
                                                );
                                            },
                                        );
                                    }
                                }
                            } else if is_loading_meta {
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
                                ui.allocate_ui_with_layout(
                                    poster_size,
                                    egui::Layout::centered_and_justified(
                                        egui::Direction::LeftToRight,
                                    ),
                                    |ui| {
                                        ui.label(
                                            RichText::new("Нет постера")
                                                .color(Color32::GRAY)
                                                .size(13.5),
                                        );
                                    },
                                );
                            }
                        });

                    ui.add_space(10.0);

                    // 2. Compact 2-line grey metadata block under poster
                    let mut line1_parts = Vec::new();
                    if let Some(t) = release.type_label() {
                        line1_parts.push(t.to_string());
                    }
                    if let Some(ep) = release.episodes_total {
                        line1_parts.push(format!("{ep} сер."));
                    }
                    if let Some(year) = release.year {
                        line1_parts.push(year.to_string());
                    }

                    let mut line2_parts = Vec::new();
                    if !release.genres.is_empty() {
                        line2_parts.push(release.genres.join(", "));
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

                    // 3. Version v1.2.0 pinned at the bottom-left corner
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

            // ==================== RIGHT COLUMN (remaining width) ====================
            let right_w = ui.available_width().max(260.0);
            ui.allocate_ui_with_layout(
                Vec2::new(right_w, total_avail_h),
                egui::Layout::top_down(egui::Align::LEFT),
                |ui| {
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
                        if !eng.trim().is_empty() && eng.trim() != release.display_title() {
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
                            (STATUS_WATCHING, "Смотрю", Color32::from_rgb(0, 175, 210)),
                            (STATUS_PLANNED, "В планах", Color32::from_rgb(138, 86, 224)),
                            (STATUS_WATCHED, "Просмотрено", Color32::from_rgb(38, 128, 84)),
                            (STATUS_DROPPED, "Брошено", Color32::from_rgb(168, 66, 78)),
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
                                        1.0,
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
                                        RichText::new("✕ Убрать")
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
                            RichText::new("Оценка:")
                                .size(12.5)
                                .color(Color32::from_rgb(155, 168, 190)),
                        );
                        for star in 1u8..=10u8 {
                            let filled = current_rating.map(|r| star <= r).unwrap_or(false);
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
                                        1.0,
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
                                new_rating_pick = Some(if exact { None } else { Some(star) });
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
                                .on_hover_text("Сбросить оценку")
                                .clicked()
                        {
                            new_rating_pick = Some(None);
                        }
                    });

                    ui.add_space(6.0);

                    let mut note_buf = entry_snapshot
                        .as_ref()
                        .map(|e| e.note.clone())
                        .unwrap_or_default();
                    ui.horizontal(|ui| {
                        ui.label(
                            RichText::new("Заметка:")
                                .size(12.5)
                                .color(Color32::from_rgb(155, 168, 190)),
                        );
                        let note_resp = ui.add(
                            egui::TextEdit::singleline(&mut note_buf)
                                .id(egui::Id::new("detail_note_input"))
                                .hint_text("Личная заметка к тайтлу...")
                                .desired_width((ui.available_width() - 8.0).max(120.0)),
                        );
                        if note_resp.changed() {
                            new_note_val = Some(note_buf.clone());
                        }
                    });

                    if let Some(ref e) = entry_snapshot {
                        if e.current_episode > 0 {
                            ui.add_space(4.0);
                            let mm = e.timestamp_sec / 60;
                            let ss = e.timestamp_sec % 60;
                            ui.label(
                                RichText::new(format!(
                                    "⏱ Остановились: Серия {} • {:02}:{:02}",
                                    e.current_episode, mm, ss
                                ))
                                .size(12.0)
                                .color(Color32::from_rgb(0, 229, 255)),
                            );
                        }
                    }

                    ui.add_space(8.0);

                    // 3. Description with proper wrapping and bottom padding
                    if is_loading_meta && needs_desc {
                        ui.horizontal(|ui| {
                            ui.spinner();
                            ui.label(
                                RichText::new("Загрузка описания и постера...")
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
                            .unwrap_or("Описание отсутствует.");

                        egui::ScrollArea::vertical()
                            .id_salt("detail_desc_scroll")
                            .max_height(120.0)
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
                                ui.add_space(12.0);
                            });
                    }

                    ui.add_space(10.0);
                    ui.separator();
                    ui.add_space(8.0);

                    // 4. Online Player block
                    // Top player control bar in one horizontal line
                    ui.horizontal(|ui| {
                        ui.label(
                            RichText::new("▶ Онлайн Плеер")
                                .size(15.0)
                                .strong()
                                .color(Color32::from_rgb(240, 245, 255)),
                        );
                        ui.add_space(8.0);

                        let voice_label = match self.player_tab {
                            PlayerTab::AniLiberty => "Озвучка: AniLiberty (Дубляж)",
                            PlayerTab::Kodik => "Озвучка: Kodik (Все озвучки)",
                        };
                        egui::ComboBox::from_id_salt("player_voice_combo")
                            .selected_text(RichText::new(voice_label).size(12.5))
                            .show_ui(ui, |ui| {
                                if ui
                                    .selectable_label(
                                        self.player_tab == PlayerTab::AniLiberty,
                                        "AniLiberty (Дубляж / HLS)",
                                    )
                                    .clicked()
                                {
                                    self.player_tab = PlayerTab::AniLiberty;
                                }
                                if ui
                                    .selectable_label(
                                        self.player_tab == PlayerTab::Kodik,
                                        "Kodik (Все озвучки / Субтитры)",
                                    )
                                    .clicked()
                                {
                                    self.player_tab = PlayerTab::Kodik;
                                }
                            });

                        if self.player_tab == PlayerTab::AniLiberty && !self.al_episodes.is_empty()
                        {
                            for q in [1080u16, 720, 480] {
                                let active = self.al_selected_quality == q;
                                if ui
                                    .add(
                                        egui::Button::new(
                                            RichText::new(format!("{q}p"))
                                                .size(11.5)
                                                .color(if active {
                                                    Color32::WHITE
                                                } else {
                                                    Color32::from_rgb(165, 178, 200)
                                                }),
                                        )
                                        .fill(if active {
                                            Color32::from_rgb(66, 118, 218)
                                        } else {
                                            Color32::from_rgb(26, 32, 46)
                                        })
                                        .rounding(Rounding::same(5.0)),
                                    )
                                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                                    .clicked()
                                {
                                    self.al_selected_quality = q;
                                }
                            }
                        }

                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            if let Some(url) = kodik_fallback_url.as_deref() {
                                if ui
                                    .add(
                                        egui::Button::new(
                                            RichText::new("В браузере")
                                                .size(12.0)
                                                .color(Color32::from_rgb(220, 230, 250)),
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

                            if ui
                                .add(
                                    egui::Button::new(
                                        RichText::new(if self.is_player_fullscreen {
                                            "🗗"
                                        } else {
                                            "⛶"
                                        })
                                        .size(12.5)
                                        .color(Color32::from_rgb(0, 229, 255)),
                                    )
                                    .fill(Color32::from_rgb(24, 34, 48))
                                    .stroke(Stroke::new(
                                        1.0_f32,
                                        Color32::from_rgb(44, 86, 112),
                                    ))
                                    .rounding(Rounding::same(6.0)),
                                )
                                .on_hover_cursor(egui::CursorIcon::PointingHand)
                                .on_hover_text(if self.is_player_fullscreen {
                                    "Свернуть плеер (Esc)"
                                } else {
                                    "На весь экран"
                                })
                                .clicked()
                            {
                                toggle_fullscreen_clicked = true;
                            }
                        });
                    });

                    // Episode strip: compact square buttons [1] [2] [3] ... with horizontal scroll
                    let mut clicked_ep: Option<(usize, u32)> = None;
                    if self.player_tab == PlayerTab::AniLiberty && !self.al_episodes.is_empty() {
                        ui.add_space(6.0);
                        let sel = self.al_selected_ep.min(self.al_episodes.len() - 1);
                        egui::ScrollArea::horizontal()
                            .id_salt("al_episodes_strip")
                            .auto_shrink([false, true])
                            .show(ui, |ui| {
                                ui.horizontal(|ui| {
                                    ui.spacing_mut().item_spacing.x = 5.0;
                                    for (idx, ep) in self.al_episodes.iter().enumerate() {
                                        let ep_num = ep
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
                                        let is_active = idx == sel;
                                        let fill = if is_active {
                                            Color32::from_rgb(92, 86, 224)
                                        } else {
                                            Color32::from_rgb(26, 32, 46)
                                        };
                                        let stroke = if is_active {
                                            Stroke::new(1.2_f32, Color32::from_rgb(0, 229, 255))
                                        } else {
                                            Stroke::new(1.0_f32, Color32::from_rgb(46, 56, 78))
                                        };
                                        let resp = ui.add_sized(
                                            Vec2::new(30.0, 28.0),
                                            egui::Button::new(
                                                RichText::new(label)
                                                    .size(12.5)
                                                    .strong()
                                                    .color(if is_active {
                                                        Color32::WHITE
                                                    } else {
                                                        Color32::from_rgb(195, 206, 226)
                                                    }),
                                            )
                                            .fill(fill)
                                            .stroke(stroke)
                                            .rounding(Rounding::same(6.0)),
                                        );
                                        if resp
                                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                                            .clicked()
                                        {
                                            clicked_ep = Some((idx, ep_num));
                                        }
                                    }
                                });
                            });
                    }
                    if let Some((idx, ep_num)) = clicked_ep {
                        self.al_selected_ep = idx;
                        self.pending_resume_sec = 0;
                        self.record_player_progress(ctx, ep_num, 0, false);
                    }

                    ui.add_space(6.0);

                    // Video player area: 16:9 aspect ratio, full available width, limited by available height
                    let player_width = ui.available_width().max(200.0);
                    let avail_h = ui.available_height().max(120.0);
                    let player_height = (player_width * 9.0 / 16.0).round().min(avail_h);
                    let player_size = Vec2::new(player_width, player_height);

                    let frame_resp = egui::Frame::none()
                        .fill(Color32::from_rgb(8, 10, 15))
                        .stroke(Stroke::new(1.0_f32, Color32::from_rgb(42, 50, 68)))
                        .rounding(Rounding::same(8.0))
                        .show(ui, |ui| {
                            ui.allocate_ui_with_layout(
                                player_size,
                                egui::Layout::centered_and_justified(egui::Direction::LeftToRight),
                                |ui| match self.player_tab {
                                    PlayerTab::Kodik => {
                                        if self.player_webview_failed {
                                            ui.label(
                                                RichText::new(
                                                    "WebView2 недоступен. Нажмите «В браузере».",
                                                )
                                                .color(Color32::from_rgb(230, 160, 120))
                                                .size(13.5),
                                            );
                                        } else if let Some(id) = sh_id {
                                            if self.kodik_probing_id == Some(id) {
                                                ui.horizontal(|ui| {
                                                    ui.spinner();
                                                    ui.label(
                                                        RichText::new(
                                                            "Подключение к плееру Kodik...",
                                                        )
                                                        .color(Color32::GRAY)
                                                        .size(13.5),
                                                    );
                                                });
                                            } else {
                                                match self.kodik_resolved_urls.get(&id) {
                                                    Some(Ok(url)) => {
                                                        player_target = Some((
                                                            ui.max_rect(),
                                                            PlayerContent::KodikEmbed(url.clone()),
                                                        ));
                                                    }
                                                    Some(Err(_)) => {
                                                        ui.vertical_centered(|ui| {
                                                            ui.label(
                                                                RichText::new(
                                                                    "Плеер Kodik временно недоступен в вашей сети — переключитесь на AniLiberty или откройте в браузере",
                                                                )
                                                                .color(Color32::from_rgb(215, 165, 130))
                                                                .size(13.0),
                                                            );
                                                            if !self.al_episodes.is_empty() {
                                                                ui.add_space(8.0);
                                                                if ui
                                                                    .button("Переключиться на AniLiberty")
                                                                    .clicked()
                                                                {
                                                                    self.player_tab =
                                                                        PlayerTab::AniLiberty;
                                                                }
                                                            }
                                                        });
                                                    }
                                                    None => {
                                                        ui.horizontal(|ui| {
                                                            ui.spinner();
                                                            ui.label(
                                                                RichText::new(
                                                                    "Подготовка плеера Kodik...",
                                                                )
                                                                .color(Color32::GRAY)
                                                                .size(13.5),
                                                            );
                                                        });
                                                    }
                                                }
                                            }
                                        } else if is_loading_meta {
                                            ui.horizontal(|ui| {
                                                ui.spinner();
                                                ui.label(
                                                    RichText::new(
                                                        "Поиск плеера по Shikimori ID...",
                                                    )
                                                    .color(Color32::GRAY)
                                                    .size(13.5),
                                                );
                                            });
                                        } else {
                                            ui.label(
                                                RichText::new(
                                                    "Плеер Kodik не найден (отсутствует shikimori_id).",
                                                )
                                                .color(Color32::GRAY)
                                                .size(13.5),
                                            );
                                        }
                                    }
                                    PlayerTab::AniLiberty => {
                                        if self.player_webview_failed {
                                            ui.label(
                                                RichText::new(
                                                    "WebView2 недоступен. Нажмите «В браузере».",
                                                )
                                                .color(Color32::from_rgb(230, 160, 120))
                                                .size(13.5),
                                            );
                                        } else if self.al_episodes_loading {
                                            ui.horizontal(|ui| {
                                                ui.spinner();
                                                ui.label(
                                                    RichText::new("Загрузка серий AniLiberty...")
                                                        .color(Color32::GRAY)
                                                        .size(13.5),
                                                );
                                            });
                                        } else if let Some(err) = &self.al_episodes_error {
                                            ui.label(
                                                RichText::new(err)
                                                    .color(Color32::from_rgb(200, 150, 140))
                                                    .size(13.5),
                                            );
                                        } else if let Some(ep) =
                                            self.al_episodes.get(self.al_selected_ep)
                                        {
                                            let stream_url = match self.al_selected_quality {
                                                1080 => ep
                                                    .hls_1080
                                                    .as_deref()
                                                    .or(ep.hls_720.as_deref())
                                                    .or(ep.hls_480.as_deref()),
                                                720 => ep
                                                    .hls_720
                                                    .as_deref()
                                                    .or(ep.hls_1080.as_deref())
                                                    .or(ep.hls_480.as_deref()),
                                                _ => ep
                                                    .hls_480
                                                    .as_deref()
                                                    .or(ep.hls_720.as_deref())
                                                    .or(ep.hls_1080.as_deref()),
                                            };
                                            if let Some(hls) = stream_url {
                                                let ep_num = ep
                                                    .ordinal
                                                    .map(|o| o.round().max(1.0) as u32)
                                                    .unwrap_or((self.al_selected_ep + 1) as u32);
                                                let start_sec = self.pending_resume_sec;
                                                player_target = Some((
                                                    ui.max_rect(),
                                                    PlayerContent::HlsStream {
                                                        url: hls.to_string(),
                                                        episode: ep_num,
                                                        start_sec,
                                                    },
                                                ));
                                            } else {
                                                ui.label(
                                                    RichText::new(
                                                        "Нет HLS-потока для выбранной серии.",
                                                    )
                                                    .color(Color32::GRAY),
                                                );
                                            }
                                        }
                                    }
                                },
                            );
                        });

                    if let Some((_, content)) = &mut player_target {
                        let rect = frame_resp.response.rect.shrink(1.0);
                        let content_cloned = content.clone();
                        player_target = Some((rect, content_cloned));
                    }
                },
            );
        });

        if toggle_fullscreen_clicked {
            self.set_player_fullscreen(ctx, !self.is_player_fullscreen);
        }
        if let Some(status) = new_status_pick {
            self.set_entry_status(ctx, &release, &status);
        }
        if remove_clicked {
            self.remove_entry_for_release(ctx, &release);
        }
        if let Some(rating) = new_rating_pick {
            self.set_entry_rating(ctx, &release, rating);
        }
        if let Some(note) = new_note_val {
            self.set_entry_note(ctx, &release, note);
        }
        if go_back {
            self.close_detail(ctx);
            return None;
        }

        player_target
    }
}

impl AniLibertyApp {
    fn render_auth_modal(&mut self, ctx: &egui::Context) {
        if !self.show_auth_window {
            return;
        }
        let mut open = self.show_auth_window;
        egui::Window::new("✨ Облачный аккаунт (Firebase)")
            .open(&mut open)
            .collapsible(false)
            .resizable(false)
            .anchor(egui::Align2::CENTER_CENTER, Vec2::ZERO)
            .fixed_size(Vec2::new(370.0, 230.0))
            .frame(
                egui::Frame::window(&ctx.style())
                    .fill(Color32::from_rgba_unmultiplied(16, 19, 30, 245))
                    .stroke(Stroke::new(1.5, Color32::from_rgb(0, 229, 255)))
                    .rounding(Rounding::same(12.0))
                    .inner_margin(egui::Margin::same(16.0)),
            )
            .show(ctx, |ui| {
                if !self.firebase_cfg.is_configured() {
                    ui.label(
                        RichText::new(format!(
                            "Firebase не настроен: укажите API_KEY и PROJECT_ID в src/firebase_config.rs или положите firebase.json в {}",
                            firebase_config::config_path_hint(&storage::data_dir()).display()
                        ))
                        .size(12.5)
                        .color(Color32::from_rgb(240, 185, 100)),
                    );
                    ui.add_space(8.0);
                }

                if let Some(sess) = self.session.clone() {
                    ui.label(
                        RichText::new(format!("Аккаунт: {}", sess.email))
                            .size(14.5)
                            .strong()
                            .color(Color32::from_rgb(230, 238, 250)),
                    );
                    if let Some(status) = &self.cloud_status {
                        ui.add_space(4.0);
                        ui.label(
                            RichText::new(format!("Статус: {status}"))
                                .size(13.0)
                                .color(Color32::from_rgb(155, 195, 235)),
                        );
                    }
                    ui.add_space(12.0);
                    ui.horizontal(|ui| {
                        if ui
                            .add_enabled(!self.cloud_busy, egui::Button::new("Синхронизировать"))
                            .clicked()
                        {
                            self.auto_sync_async(ctx);
                        }
                        if ui
                            .add(
                                egui::Button::new(
                                    RichText::new("Выйти")
                                        .color(Color32::from_rgb(240, 130, 130)),
                                )
                                .fill(Color32::from_rgb(56, 30, 34)),
                            )
                            .clicked()
                        {
                            self.logout();
                        }
                    });
                } else {
                    ui.label(RichText::new("Email:").size(13.0));
                    ui.add(
                        egui::TextEdit::singleline(&mut self.auth_email)
                            .hint_text("name@example.com")
                            .desired_width(f32::INFINITY),
                    );
                    ui.add_space(6.0);
                    ui.label(RichText::new("Пароль:").size(13.0));
                    ui.add(
                        egui::TextEdit::singleline(&mut self.auth_password)
                            .password(true)
                            .hint_text("Минимум 6 символов")
                            .desired_width(f32::INFINITY),
                    );
                    ui.add_space(10.0);

                    ui.horizontal(|ui| {
                        if ui
                            .add_enabled(!self.auth_busy, egui::Button::new("Войти"))
                            .clicked()
                        {
                            self.start_auth(ctx, false);
                        }
                        if ui
                            .add_enabled(!self.auth_busy, egui::Button::new("Зарегистрироваться"))
                            .clicked()
                        {
                            self.start_auth(ctx, true);
                        }
                        if ui
                            .add_enabled(
                                !self.auth_busy,
                                egui::Button::new("Забыли пароль?").frame(false),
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
                            ui.label("Выполняется запрос...");
                        });
                    }
                }

                if let Some((msg, is_err)) = &self.auth_notice {
                    ui.add_space(8.0);
                    let color = if *is_err {
                        Color32::from_rgb(240, 115, 115)
                    } else {
                        Color32::from_rgb(130, 225, 165)
                    };
                    ui.label(RichText::new(msg).size(13.0).color(color));
                }
            });
        self.show_auth_window = open;
    }
}

impl eframe::App for AniLibertyApp {
    fn update(&mut self, ctx: &egui::Context, frame: &mut eframe::Frame) {
        self.poll_background(ctx);
        self.render_auth_modal(ctx);

        let mut player_target: Option<(egui::Rect, PlayerContent)> = None;

        egui::CentralPanel::default()
            .frame(
                egui::Frame::none()
                    .fill(Color32::from_rgb(11, 13, 19))
                    .inner_margin(egui::Margin::same(18.0)),
            )
            .show(ctx, |ui| match &self.screen {
                Screen::Home => self.render_home(ctx, ui),
                Screen::Detail(release) => {
                    let cloned = release.clone();
                    player_target = self.render_detail(ctx, ui, cloned);
                }
            });

        self.sync_player_webview(ctx, frame, player_target);
    }

    fn on_exit(&mut self, _gl: Option<&eframe::glow::Context>) {
        if self.is_dirty && self.firebase_cfg.is_configured() {
            if let Some(session) = &self.session {
                let ts = self.local_updated_at.max(firebase::now_unix());
                if let Ok((fresh_sess, pushed_ts)) =
                    firebase::push_cloud_watched(&self.firebase_cfg, session, &self.watched, ts)
                {
                    let _ = firebase::save_session(&fresh_sess);
                    storage::save_sync_meta(&storage::SyncMeta {
                        local_updated_at: self.local_updated_at,
                        last_synced_at: pushed_ts,
                    });
                }
            }
        }
    }
}

#[derive(Clone)]
enum PlayerContent {
    KodikEmbed(String),
    HlsStream {
        url: String,
        episode: u32,
        start_sec: u32,
    },
}

const SUBFRAME_FULLSCREEN_INIT_JS: &str = r#"(function() {
  if (window.__lainyFsInit || window.top === window) return;
  window.__lainyFsInit = true;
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
        window.top.postMessage({ __lainyFs: 'exit_fullscreen' }, '*');
      } catch (_) {}
    }
  }, true);
})();"#;

impl AniLibertyApp {
    fn sync_player_webview(
        &mut self,
        ctx: &egui::Context,
        frame: &eframe::Frame,
        target: Option<(egui::Rect, PlayerContent)>,
    ) {
        let is_minimized = ctx.input(|i| i.viewport().minimized.unwrap_or(false));
        if is_minimized || self.show_auth_window || target.is_none() {
            if let Some(wv) = &self.player_webview {
                let _ = wv.set_visible(false);
            }
            self.last_webview_bounds = None;
            return;
        }

        let Some((rect, content)) = target else {
            return;
        };

        if self.player_webview.is_none() && !self.player_webview_failed {
            let ipc_tx = self.ipc_tx.clone();
            let ctx_ipc = ctx.clone();
            match wry::WebViewBuilder::new()
                .with_visible(false)
                .with_background_color((8, 10, 15, 255))
                .with_initialization_script_for_main_only(SUBFRAME_FULLSCREEN_INIT_JS, false)
                .with_ipc_handler(move |req| {
                    let _ = ipc_tx.send(req.into_body());
                    ctx_ipc.request_repaint();
                })
                .build_as_child(frame)
            {
                Ok(wv) => self.player_webview = Some(wv),
                Err(_) => {
                    self.player_webview_failed = true;
                    return;
                }
            }
        }

        let Some(wv) = &self.player_webview else {
            return;
        };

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
            let _ = wv.set_bounds(wry::Rect {
                position: wry::dpi::PhysicalPosition::new(bounds_tuple.0, bounds_tuple.1).into(),
                size: wry::dpi::PhysicalSize::new(bounds_tuple.2, bounds_tuple.3).into(),
            });
            self.last_webview_bounds = Some(bounds_tuple);
        }

        match content {
            PlayerContent::KodikEmbed(url) => {
                if self.player_loaded_url.as_deref() != Some(url.as_str()) {
                    let html = build_kodik_iframe_html(&url);
                    let _ = wv.load_html(&html);
                    self.player_loaded_url = Some(url);
                    self.al_loaded_stream_key = None;
                }
            }
            PlayerContent::HlsStream {
                url: hls,
                episode,
                start_sec,
            } => {
                let stream_key = format!("{episode}:{hls}");
                if self.al_loaded_stream_key.as_deref() != Some(stream_key.as_str()) {
                    let html = build_hls_player_html(&hls, episode, start_sec);
                    let _ = wv.load_html(&html);
                    self.al_loaded_stream_key = Some(stream_key);
                    self.player_loaded_url = None;
                    self.pending_resume_sec = 0;
                }
            }
        }

        let _ = wv.set_visible(true);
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
        r.shikimori_id = meta.shikimori_id;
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
    if w.description
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .is_none()
        && meta.description.is_some()
    {
        w.description = meta.description.clone();
        changed = true;
    }
    if w.shikimori_id.filter(|&id| id > 0).is_none() && meta.shikimori_id.is_some() {
        w.shikimori_id = meta.shikimori_id;
        changed = true;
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
    if let Some(sh_id) = meta.shikimori_id {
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
    if meta.description.is_some() && w.description != meta.description {
        w.description = meta.description.clone();
        changed = true;
    }
    if meta.shikimori_id.is_some() && w.shikimori_id != meta.shikimori_id {
        w.shikimori_id = meta.shikimori_id;
        changed = true;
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

fn find_episode_index(episodes: &[AnimeEpisode], target_ep: u32) -> Option<usize> {
    if episodes.is_empty() || target_ep == 0 {
        return None;
    }
    if let Some(pos) = episodes.iter().position(|ep| {
        ep.ordinal
            .map(|o| o.round().max(1.0) as u32 == target_ep)
            .unwrap_or(false)
    }) {
        return Some(pos);
    }
    let fallback = (target_ep as usize).saturating_sub(1);
    Some(fallback.min(episodes.len() - 1))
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

fn build_kodik_iframe_html(kodik_url: &str) -> String {
    let escaped = kodik_url
        .replace('&', "&amp;")
        .replace('"', "&quot;");
    format!(
        r#"<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8" />
<meta name="referrer" content="origin" />
<style>
  html, body {{ margin: 0; padding: 0; width: 100%; height: 100%; background: #080a0f; overflow: hidden; }}
  iframe {{ width: 100%; height: 100%; border: 0; display: block; }}
</style>
</head>
<body>
<iframe id="player" src="{escaped}" allowfullscreen allow="autoplay; fullscreen; encrypted-media" referrerpolicy="origin"></iframe>
<script>
  window.__lainyWinFullscreen = false;
  function sendFsState() {{
    const isFs = !!(document.fullscreenElement || document.webkitFullscreenElement);
    window.ipc?.postMessage(isFs ? 'enter_fullscreen' : 'exit_fullscreen');
  }}
  document.addEventListener('fullscreenchange', sendFsState, true);
  document.addEventListener('webkitfullscreenchange', sendFsState, true);
  window.addEventListener('message', (e) => {{
    if (e.data && typeof e.data.__lainyFs === 'string') {{
      window.ipc?.postMessage(e.data.__lainyFs);
    }}
  }});
  document.addEventListener('keydown', (e) => {{
    if (e.key === 'Escape') {{
      if (document.fullscreenElement || document.webkitFullscreenElement) {{
        (document.exitFullscreen || document.webkitExitFullscreen)?.call(document)?.catch?.(() => {{}});
      }}
      window.ipc?.postMessage('exit_fullscreen');
    }}
  }}, true);
</script>
</body>
</html>"#
    )
}

fn build_hls_player_html(hls_url: &str, episode_num: u32, start_sec: u32) -> String {
    let escaped = hls_url.replace('\\', "\\\\").replace('"', "\\\"");
    format!(
        r#"<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8" />
<style>
  html, body {{ margin: 0; padding: 0; width: 100%; height: 100%; background: #080a0f; overflow: hidden; }}
  .wrap {{ position: relative; width: 100%; height: 100%; display: flex; align-items: center; justify-content: center; background: #000; }}
  video {{ width: 100%; height: 100%; outline: none; background: #000; object-fit: contain; }}
  video::-webkit-media-controls-fullscreen-button {{ display: block; }}
  #fsBtn {{
    position: absolute; top: 10px; right: 12px; z-index: 20;
    background: rgba(16, 20, 30, 0.72); color: #00e5ff; border: 1px solid rgba(0, 229, 255, 0.45);
    border-radius: 6px; padding: 4px 9px; font-size: 14px; cursor: pointer;
    opacity: 0; transition: opacity 0.18s ease;
  }}
  .wrap:hover #fsBtn {{ opacity: 0.92; }}
</style>
<script src="https://cdn.jsdelivr.net/npm/hls.js@latest"></script>
</head>
<body>
<div class="wrap">
  <video id="v" controls autoplay playsinline></video>
  <button id="fsBtn" type="button" title="Полный экран">⛶</button>
</div>
<script>
  window.__lainyWinFullscreen = false;
  const src = "{escaped}";
  const currentEpisode = {episode_num};
  const resumeSec = {start_sec};
  const video = document.getElementById('v');
  const fsBtn = document.getElementById('fsBtn');
  let didInitialSeek = false;
  let lastReportMs = 0;

  function applyResumeSeek() {{
    if (!didInitialSeek && resumeSec > 2) {{
      didInitialSeek = true;
      try {{
        if (!Number.isFinite(video.duration) || resumeSec < video.duration - 2) {{
          video.currentTime = resumeSec;
        }}
      }} catch (_) {{}}
    }}
  }}

  if (window.Hls && Hls.isSupported()) {{
    const hls = new Hls();
    hls.loadSource(src);
    hls.attachMedia(video);
    hls.on(Hls.Events.MANIFEST_PARSED, () => {{
      applyResumeSeek();
    }});
  }} else if (video.canPlayType('application/vnd.apple.mpegurl')) {{
    video.src = src;
  }}

  video.addEventListener('loadedmetadata', applyResumeSeek);

  function postProgress(kind) {{
    const sec = Math.max(0, Math.floor(video.currentTime || 0));
    try {{
      window.ipc?.postMessage(JSON.stringify({{ type: kind, episode: currentEpisode, time: sec }}));
    }} catch (_) {{}}
  }}

  video.addEventListener('timeupdate', () => {{
    const now = Date.now();
    if (now - lastReportMs >= 10000) {{
      lastReportMs = now;
      postProgress('progress');
    }}
  }});

  video.addEventListener('pause', () => {{
    if (!video.ended) {{
      postProgress('progress');
    }}
  }});

  video.addEventListener('ended', () => {{
    postProgress('ended');
  }});

  function handleDomFsChange() {{
    const isFs = !!(document.fullscreenElement || document.webkitFullscreenElement);
    window.ipc?.postMessage(isFs ? 'enter_fullscreen' : 'exit_fullscreen');
  }}
  document.addEventListener('fullscreenchange', handleDomFsChange, true);
  document.addEventListener('webkitfullscreenchange', handleDomFsChange, true);

  fsBtn.addEventListener('click', (e) => {{
    e.stopPropagation();
    if (document.fullscreenElement || document.webkitFullscreenElement) {{
      (document.exitFullscreen || document.webkitExitFullscreen)?.call(document)?.catch?.(() => {{}});
      window.ipc?.postMessage('exit_fullscreen');
    }} else {{
      window.ipc?.postMessage('toggle_fullscreen');
    }}
  }});

  video.addEventListener('dblclick', () => {{
    if (document.fullscreenElement || document.webkitFullscreenElement) {{
      (document.exitFullscreen || document.webkitExitFullscreen)?.call(document)?.catch?.(() => {{}});
      window.ipc?.postMessage('exit_fullscreen');
    }} else if (window.__lainyWinFullscreen) {{
      window.ipc?.postMessage('exit_fullscreen');
    }} else {{
      const req = video.requestFullscreen || video.webkitRequestFullscreen;
      if (req) {{
        Promise.resolve(req.call(video)).catch(() => {{
          window.ipc?.postMessage('toggle_fullscreen');
        }});
      }} else {{
        window.ipc?.postMessage('toggle_fullscreen');
      }}
    }}
  }});

  document.addEventListener('keydown', (e) => {{
    if (e.key === 'Escape') {{
      if (document.fullscreenElement || document.webkitFullscreenElement) {{
        (document.exitFullscreen || document.webkitExitFullscreen)?.call(document)?.catch?.(() => {{}});
      }}
      window.ipc?.postMessage('exit_fullscreen');
    }}
  }}, true);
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
) -> (bool, bool) {
    let mut clicked_title = false;
    let mut clicked_del = false;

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
                                format!("Серия {} / {}", e.current_episode, tot)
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
                                    RichText::new("Новая серия!")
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

    (clicked_title, clicked_del)
}

fn delete_button(ui: &mut egui::Ui) -> egui::Response {
    ui.add(
        egui::Button::new(
            RichText::new("Удалить")
                .size(12.5)
                .color(Color32::from_rgb(225, 120, 120)),
        )
        .fill(Color32::from_rgb(48, 30, 34))
        .rounding(Rounding::same(5.0)),
    )
    .on_hover_cursor(egui::CursorIcon::PointingHand)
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
    visuals.window_fill = Color32::from_rgb(11, 13, 19);
    visuals.panel_fill = Color32::from_rgb(11, 13, 19);
    visuals.widgets.noninteractive.bg_fill = Color32::from_rgb(22, 27, 42);
    visuals.widgets.inactive.bg_fill = Color32::from_rgb(27, 34, 54);
    visuals.widgets.hovered.bg_fill = Color32::from_rgb(38, 48, 76);
    visuals.widgets.active.bg_fill = Color32::from_rgb(0, 229, 255);
    visuals.selection.bg_fill = Color32::from_rgba_unmultiplied(0, 229, 255, 60);
    ctx.style_mut(|style| {
        style.visuals = visuals;
        style.interaction.selectable_labels = false;
    });
}

fn main() -> eframe::Result<()> {
    let mut viewport = egui::ViewportBuilder::default()
        .with_inner_size([980.0, 680.0])
        .with_min_inner_size([740.0, 560.0])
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
