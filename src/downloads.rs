use std::collections::{BTreeMap, HashMap};
use std::fs::{self, File};
use std::io::{BufWriter, Read, Write};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::mpsc::{self, Sender};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use serde::{Deserialize, Serialize};

use crate::models::{AnimeEpisode, AnimeSource};
use crate::storage;
use crate::ts_to_mp4;

const DOWNLOADS_INDEX_JSON: &str = "downloads.json";
const BROWSER_UA: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DownloadsIndex {
    #[serde(default = "default_index_version")]
    pub version: u32,
    #[serde(default)]
    pub animes: Vec<DownloadedAnime>,
}

fn default_index_version() -> u32 {
    1
}

impl Default for DownloadsIndex {
    fn default() -> Self {
        Self {
            version: 1,
            animes: Vec::new(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DownloadedAnime {
    pub anime_id: u64,
    #[serde(default)]
    pub source: AnimeSource,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub shikimori_id: Option<u64>,
    #[serde(default)]
    pub title_ru: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub title_en: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub poster_path: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub poster_url: Option<String>,
    #[serde(default)]
    pub total_episodes: u32,
    #[serde(default)]
    pub episodes: Vec<DownloadedEpisode>,
}

impl DownloadedAnime {
    pub fn display_title(&self) -> &str {
        if crate::i18n::is_en() {
            if let Some(en) = &self.title_en {
                if !en.trim().is_empty() {
                    return en;
                }
            }
        }
        if !self.title_ru.trim().is_empty() {
            &self.title_ru
        } else {
            self.title_en.as_deref().unwrap_or("Untitled")
        }
    }

    pub fn total_size_bytes(&self) -> u64 {
        self.episodes.iter().map(|e| e.file_size_bytes).sum()
    }

    pub fn unique_dubs(&self) -> Vec<(String, String)> {
        let mut out: Vec<(String, String)> = Vec::new();
        for ep in &self.episodes {
            if !out.iter().any(|(slug, _)| slug == &ep.dub_slug) {
                out.push((ep.dub_slug.clone(), ep.dub_name.clone()));
            }
        }
        out
    }

    pub fn watched_count(&self) -> usize {
        self.episodes.iter().filter(|e| e.completed).count()
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DownloadedEpisode {
    pub episode_number: u32,
    #[serde(default)]
    pub dub_name: String,
    #[serde(default)]
    pub dub_slug: String,
    #[serde(default)]
    pub resolution: String,
    #[serde(default)]
    pub compressed: bool,
    #[serde(default)]
    pub file_path: String,
    #[serde(default)]
    pub file_size_bytes: u64,
    #[serde(default)]
    pub downloaded_at: u64,
    #[serde(default)]
    pub last_position_sec: u32,
    #[serde(default)]
    pub duration_sec: u32,
    #[serde(default)]
    pub completed: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub opening_start: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub opening_stop: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub ending_start: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub ending_stop: Option<f64>,
}

pub fn downloads_root_dir() -> PathBuf {
    let dir = storage::data_dir().join("downloads");
    let _ = fs::create_dir_all(&dir);
    dir
}

pub fn downloads_index_path() -> PathBuf {
    storage::data_dir().join(DOWNLOADS_INDEX_JSON)
}

pub fn load_downloads_index() -> DownloadsIndex {
    let path = downloads_index_path();
    let Ok(raw) = fs::read_to_string(&path) else {
        return DownloadsIndex::default();
    };
    serde_json::from_str::<DownloadsIndex>(&raw).unwrap_or_default()
}

pub fn save_downloads_index(index: &DownloadsIndex) -> Result<(), String> {
    let json = serde_json::to_string_pretty(index)
        .map_err(|e| format!("Ошибка сериализации downloads.json: {e}"))?;
    let tmp = downloads_index_path().with_extension("json.tmp");
    let _ = fs::write(&tmp, json.as_bytes());
    let dst = downloads_index_path();
    if fs::rename(&tmp, &dst).is_err() {
        fs::write(&dst, json.as_bytes())
            .map_err(|e| format!("Ошибка записи downloads.json: {e}"))?;
    }
    Ok(())
}

pub fn format_bytes(bytes: u64) -> String {
    const KB: f64 = 1024.0;
    const MB: f64 = 1024.0 * 1024.0;
    const GB: f64 = 1024.0 * 1024.0 * 1024.0;
    let b = bytes as f64;
    if b >= GB {
        format!("{:.2} ГБ", b / GB)
    } else if b >= MB {
        format!("{:.1} МБ", b / MB)
    } else if b >= KB {
        format!("{:.0} КБ", b / KB)
    } else {
        format!("{bytes} Б")
    }
}

pub fn format_bytes_localized(bytes: u64) -> String {
    if !crate::i18n::is_en() {
        return format_bytes(bytes);
    }
    const KB: f64 = 1024.0;
    const MB: f64 = 1024.0 * 1024.0;
    const GB: f64 = 1024.0 * 1024.0 * 1024.0;
    let b = bytes as f64;
    if b >= GB {
        format!("{:.2} GB", b / GB)
    } else if b >= MB {
        format!("{:.1} MB", b / MB)
    } else if b >= KB {
        format!("{:.0} KB", b / KB)
    } else {
        format!("{bytes} B")
    }
}

pub fn format_speed_localized(speed_bps: u64) -> String {
    let suffix = if crate::i18n::is_en() { "/s" } else { "/с" };
    format!("{}{}", format_bytes_localized(speed_bps), suffix)
}

pub fn format_bytes_pair_localized(downloaded: u64, total: u64) -> String {
    const KB: f64 = 1024.0;
    const MB: f64 = 1024.0 * 1024.0;
    const GB: f64 = 1024.0 * 1024.0 * 1024.0;
    let is_en = crate::i18n::is_en();
    let d = downloaded as f64;
    let t = total as f64;
    if t >= GB {
        let u = if is_en { "GB" } else { "ГБ" };
        if d >= GB || d == 0.0 {
            format!("{:.2} / {:.2} {u}", d / GB, t / GB)
        } else {
            format!("{} / {}", format_bytes_localized(downloaded), format_bytes_localized(total))
        }
    } else if t >= MB {
        let u = if is_en { "MB" } else { "МБ" };
        if d >= MB || d == 0.0 {
            format!("{:.1} / {:.1} {u}", d / MB, t / MB)
        } else {
            format!("{} / {}", format_bytes_localized(downloaded), format_bytes_localized(total))
        }
    } else if t >= KB {
        let u = if is_en { "KB" } else { "КБ" };
        format!("{:.0} / {:.0} {u}", d / KB, t / KB)
    } else {
        let u = if is_en { "B" } else { "Б" };
        format!("{downloaded} / {total} {u}")
    }
}

pub fn format_task_status_localized(t: &DownloadTaskSnapshot) -> String {
    match &t.status {
        DownloadStatus::Queued => crate::i18n::tr("В очереди", "Queued").to_string(),
        DownloadStatus::Resolving => {
            crate::i18n::tr("Получение потока...", "Fetching stream...").to_string()
        }
        DownloadStatus::Downloading => {
            let pct = if t.total_segments > 0 {
                ((t.completed_segments as f32 / t.total_segments as f32) * 100.0).round() as u32
            } else if t.total_bytes > 0 {
                ((t.downloaded_bytes as f64 / t.total_bytes as f64) * 100.0).round() as u32
            } else {
                (t.progress * 100.0).round() as u32
            }
            .min(100);
            let mut parts: Vec<String> = Vec::with_capacity(3);
            if t.total_segments > 0 {
                let seg_lbl = crate::i18n::tr("сегм.", "seg.");
                parts.push(format!("{} / {} {seg_lbl}", t.completed_segments, t.total_segments));
            }
            if t.total_bytes > 0 && (t.total_bytes_known || t.completed_segments >= 3) {
                parts.push(format!(
                    "{} ({pct}%)",
                    format_bytes_pair_localized(t.downloaded_bytes, t.total_bytes)
                ));
            } else if t.downloaded_bytes > 0 {
                parts.push(format!(
                    "{} ({pct}%)",
                    format_bytes_localized(t.downloaded_bytes)
                ));
            } else {
                parts.push(format!("{pct}%"));
            }
            if t.speed_bps > 0 {
                parts.push(format_speed_localized(t.speed_bps));
            }
            let prefix = crate::i18n::tr("Скачивание...", "Downloading...");
            format!("{prefix} {}", parts.join(" • "))
        }
        DownloadStatus::Remuxing => {
            crate::i18n::tr("Сборка MP4...", "Building MP4...").to_string()
        }
        DownloadStatus::Compressing => {
            let prefix = crate::i18n::tr("Сжатие...", "Compressing...");
            if t.compress_progress > 0.0 {
                let pct = (t.compress_progress * 100.0).round().clamp(0.0, 100.0) as u32;
                if t.compress_speed_x >= 0.05 {
                    format!("{prefix} {pct}% • {:.1}x", t.compress_speed_x)
                } else {
                    format!("{prefix} {pct}%")
                }
            } else {
                prefix.to_string()
            }
        }
        DownloadStatus::Completed => {
            format!(
                "{} • {}",
                crate::i18n::tr("Завершено", "Completed"),
                format_bytes_localized(t.file_size_bytes)
            )
        }
        DownloadStatus::Error(e) => format!("⚠ {e}"),
        DownloadStatus::Cancelled => crate::i18n::tr("Отменено", "Cancelled").to_string(),
    }
}

pub fn format_mmss(sec: u32) -> String {
    let h = sec / 3600;
    let m = (sec % 3600) / 60;
    let s = sec % 60;
    if h > 0 {
        format!("{h}:{m:02}:{s:02}")
    } else {
        format!("{m:02}:{s:02}")
    }
}

pub fn slugify_dub(name: &str) -> String {
    let mut out = String::with_capacity(name.len());
    let mut last_dash = false;
    for ch in name.trim().chars() {
        let mapped: &str = match ch.to_lowercase().next().unwrap_or(ch) {
            'а' => "a",
            'б' => "b",
            'в' => "v",
            'г' => "g",
            'д' => "d",
            'е' | 'ё' => "e",
            'ж' => "zh",
            'з' => "z",
            'и' | 'й' => "i",
            'к' => "k",
            'л' => "l",
            'м' => "m",
            'н' => "n",
            'о' => "o",
            'п' => "p",
            'р' => "r",
            'с' => "s",
            'т' => "t",
            'у' => "u",
            'ф' => "f",
            'х' => "kh",
            'ц' => "ts",
            'ч' => "ch",
            'ш' => "sh",
            'щ' => "shch",
            'ъ' | 'ь' => "",
            'ы' => "y",
            'э' => "e",
            'ю' => "yu",
            'я' => "ya",
            c if c.is_ascii_alphanumeric() => {
                out.push(c);
                last_dash = false;
                continue;
            }
            '_' => {
                out.push('_');
                last_dash = false;
                continue;
            }
            _ => {
                if !last_dash && !out.is_empty() {
                    out.push('-');
                    last_dash = true;
                }
                continue;
            }
        };
        if !mapped.is_empty() {
            out.push_str(mapped);
            last_dash = false;
        }
    }
    let trimmed = out.trim_matches(['-', '_']).to_string();
    let final_slug: String = trimmed.chars().take(48).collect();
    if final_slug.is_empty() {
        "dub".to_string()
    } else {
        final_slug
    }
}

pub fn episode_relative_path(anime_id: u64, dub_slug: &str, episode_number: u32) -> String {
    format!("{anime_id}/{dub_slug}/ep_{episode_number:02}.mp4")
}

pub fn episode_abs_path(anime_id: u64, dub_slug: &str, episode_number: u32) -> PathBuf {
    downloads_root_dir()
        .join(anime_id.to_string())
        .join(dub_slug)
        .join(format!("ep_{episode_number:02}.mp4"))
}

pub fn poster_abs_path(anime_id: u64) -> PathBuf {
    downloads_root_dir().join(anime_id.to_string()).join("poster.jpg")
}

pub fn resolve_episode_file_path(ep: &DownloadedEpisode) -> PathBuf {
    let p = PathBuf::from(&ep.file_path);
    if p.is_absolute() && p.exists() {
        p
    } else {
        downloads_root_dir().join(&ep.file_path)
    }
}

pub fn detect_ffmpeg_path() -> Option<PathBuf> {
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            let local = dir.join("ffmpeg.exe");
            if local.is_file() {
                return Some(local);
            }
        }
    }
    let app_local = storage::data_dir().join("ffmpeg.exe");
    if app_local.is_file() {
        return Some(app_local);
    }
    let mut cmd = Command::new("ffmpeg");
    cmd.arg("-version");
    apply_no_window(&mut cmd);
    if let Ok(out) = cmd.output() {
        if out.status.success() {
            return Some(PathBuf::from("ffmpeg"));
        }
    }
    None
}

fn apply_no_window(cmd: &mut Command) {
    #[cfg(target_os = "windows")]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000);
    }
    let _ = cmd;
}

#[derive(Debug, Clone)]
pub enum DownloadSourceSpec {
    AniLiberty {
        episode: AnimeEpisode,
    },
    Kodik {
        embed_url: String,
        is_movie: bool,
    },
}

#[derive(Debug, Clone)]
pub struct ResolvedStream {
    pub resolution: String,
    pub url: String,
    pub referer: Option<String>,
    pub origin: Option<String>,
    pub is_hls: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DownloadStatus {
    Queued,
    Resolving,
    Downloading,
    Remuxing,
    Compressing,
    Completed,
    Error(String),
    Cancelled,
}

#[allow(dead_code)]
#[derive(Debug, Clone)]
pub struct DownloadTaskSnapshot {
    pub task_id: u64,
    pub anime_id: u64,
    pub title_ru: String,
    pub title_en: Option<String>,
    pub episode_number: u32,
    pub dub_name: String,
    pub dub_slug: String,
    pub resolution: String,
    pub compress: bool,
    pub status: DownloadStatus,
    pub progress: f32,
    pub speed_bps: u64,
    pub downloaded_bytes: u64,
    pub total_bytes: u64,
    pub total_bytes_known: bool,
    pub completed_segments: u32,
    pub total_segments: u32,
    pub file_size_bytes: u64,
    pub compress_progress: f32,
    pub compress_speed_x: f32,
}

#[derive(Debug, Clone)]
pub struct EnqueueRequest {
    pub anime_id: u64,
    pub source: AnimeSource,
    pub shikimori_id: Option<u64>,
    pub title_ru: String,
    pub title_en: Option<String>,
    pub poster_url: Option<String>,
    pub total_episodes: u32,
    pub episode_number: u32,
    pub dub_name: String,
    pub resolution: String,
    pub compress: bool,
    pub source_spec: DownloadSourceSpec,
}

struct DownloadTaskInternal {
    req: EnqueueRequest,
    dub_slug: String,
    task_id: u64,
    status: DownloadStatus,
    progress: f32,
    speed_bps: u64,
    downloaded_bytes: u64,
    total_bytes: u64,
    total_bytes_known: bool,
    completed_segments: u32,
    total_segments: u32,
    file_size_bytes: u64,
    compress_progress: f32,
    compress_speed_x: f32,
    cancel_flag: Arc<AtomicBool>,
}

impl DownloadTaskInternal {
    fn snapshot(&self) -> DownloadTaskSnapshot {
        DownloadTaskSnapshot {
            task_id: self.task_id,
            anime_id: self.req.anime_id,
            title_ru: self.req.title_ru.clone(),
            title_en: self.req.title_en.clone(),
            episode_number: self.req.episode_number,
            dub_name: self.req.dub_name.clone(),
            dub_slug: self.dub_slug.clone(),
            resolution: self.req.resolution.clone(),
            compress: self.req.compress,
            status: self.status.clone(),
            progress: self.progress,
            speed_bps: self.speed_bps,
            downloaded_bytes: self.downloaded_bytes,
            total_bytes: self.total_bytes,
            total_bytes_known: self.total_bytes_known,
            completed_segments: self.completed_segments,
            total_segments: self.total_segments,
            file_size_bytes: self.file_size_bytes,
            compress_progress: self.compress_progress,
            compress_speed_x: self.compress_speed_x,
        }
    }
}

struct DownloadManagerState {
    next_id: u64,
    tasks: Vec<DownloadTaskInternal>,
    index: DownloadsIndex,
    worker_running: bool,
    index_revision: u64,
}

#[derive(Clone)]
pub struct DownloadManager {
    state: Arc<Mutex<DownloadManagerState>>,
    notify_tx: Arc<Mutex<Option<Sender<()>>>>,
}

impl DownloadManager {
    pub fn new() -> Self {
        let index = load_downloads_index();
        Self {
            state: Arc::new(Mutex::new(DownloadManagerState {
                next_id: 1,
                tasks: Vec::new(),
                index,
                worker_running: false,
                index_revision: 0,
            })),
            notify_tx: Arc::new(Mutex::new(None)),
        }
    }

    pub fn set_notifier(&self, tx: Sender<()>) {
        if let Ok(mut g) = self.notify_tx.lock() {
            *g = Some(tx);
        }
    }

    fn emit_notify(&self) {
        if let Ok(g) = self.notify_tx.lock() {
            if let Some(tx) = g.as_ref() {
                let _ = tx.send(());
            }
        }
    }

    pub fn index_snapshot(&self) -> DownloadsIndex {
        self.state
            .lock()
            .map(|g| g.index.clone())
            .unwrap_or_default()
    }

    #[allow(dead_code)]
    pub fn index_revision(&self) -> u64 {
        self.state.lock().map(|g| g.index_revision).unwrap_or(0)
    }

    pub fn tasks_snapshot(&self) -> Vec<DownloadTaskSnapshot> {
        self.state
            .lock()
            .map(|g| g.tasks.iter().map(|t| t.snapshot()).collect())
            .unwrap_or_default()
    }

    pub fn active_count(&self) -> usize {
        self.state
            .lock()
            .map(|g| {
                g.tasks
                    .iter()
                    .filter(|t| {
                        matches!(
                            t.status,
                            DownloadStatus::Queued
                                | DownloadStatus::Resolving
                                | DownloadStatus::Downloading
                                | DownloadStatus::Remuxing
                                | DownloadStatus::Compressing
                        )
                    })
                    .count()
            })
            .unwrap_or(0)
    }

    pub fn has_episode(&self, anime_id: u64, dub_slug: &str, episode_number: u32) -> bool {
        self.state
            .lock()
            .map(|g| {
                g.index
                    .animes
                    .iter()
                    .find(|a| a.anime_id == anime_id)
                    .map(|a| {
                        a.episodes
                            .iter()
                            .any(|e| e.dub_slug == dub_slug && e.episode_number == episode_number)
                    })
                    .unwrap_or(false)
            })
            .unwrap_or(false)
    }

    pub fn enqueue(&self, reqs: Vec<EnqueueRequest>) -> usize {
        if reqs.is_empty() {
            return 0;
        }
        let mut added = 0usize;
        let should_spawn;
        {
            let Ok(mut g) = self.state.lock() else {
                return 0;
            };
            for req in reqs {
                let dub_slug = slugify_dub(&req.dub_name);
                // Avoid duplicate queued/active tasks for exact same (anime, dub, ep)
                let dup = g.tasks.iter().any(|t| {
                    t.req.anime_id == req.anime_id
                        && t.dub_slug == dub_slug
                        && t.req.episode_number == req.episode_number
                        && matches!(
                            t.status,
                            DownloadStatus::Queued
                                | DownloadStatus::Resolving
                                | DownloadStatus::Downloading
                                | DownloadStatus::Remuxing
                                | DownloadStatus::Compressing
                        )
                });
                if dup {
                    continue;
                }
                let id = g.next_id;
                g.next_id += 1;
                g.tasks.push(DownloadTaskInternal {
                    req,
                    dub_slug,
                    task_id: id,
                    status: DownloadStatus::Queued,
                    progress: 0.0,
                    speed_bps: 0,
                    downloaded_bytes: 0,
                    total_bytes: 0,
                    total_bytes_known: false,
                    completed_segments: 0,
                    total_segments: 0,
                    file_size_bytes: 0,
                    compress_progress: 0.0,
                    compress_speed_x: 0.0,
                    cancel_flag: Arc::new(AtomicBool::new(false)),
                });
                added += 1;
            }
            should_spawn = !g.worker_running && added > 0;
            if should_spawn {
                g.worker_running = true;
            }
        }
        self.emit_notify();
        if should_spawn {
            self.spawn_worker();
        }
        added
    }

    pub fn cancel_task(&self, task_id: u64) {
        if let Ok(mut g) = self.state.lock() {
            if let Some(t) = g.tasks.iter_mut().find(|t| t.task_id == task_id) {
                t.cancel_flag.store(true, Ordering::Relaxed);
                if matches!(t.status, DownloadStatus::Queued) {
                    t.status = DownloadStatus::Cancelled;
                }
            }
        }
        self.emit_notify();
    }

    pub fn retry_task(&self, task_id: u64) {
        let should_spawn;
        {
            let Ok(mut g) = self.state.lock() else {
                return;
            };
            if let Some(t) = g.tasks.iter_mut().find(|t| t.task_id == task_id) {
                if matches!(t.status, DownloadStatus::Error(_) | DownloadStatus::Cancelled) {
                    t.cancel_flag = Arc::new(AtomicBool::new(false));
                    t.status = DownloadStatus::Queued;
                    t.progress = 0.0;
                    t.speed_bps = 0;
                    t.downloaded_bytes = 0;
                    t.total_bytes = 0;
                    t.total_bytes_known = false;
                    t.completed_segments = 0;
                    t.total_segments = 0;
                    t.compress_progress = 0.0;
                    t.compress_speed_x = 0.0;
                }
            }
            should_spawn = !g.worker_running;
            if should_spawn {
                g.worker_running = true;
            }
        }
        self.emit_notify();
        if should_spawn {
            self.spawn_worker();
        }
    }

    pub fn clear_finished_tasks(&self) {
        if let Ok(mut g) = self.state.lock() {
            g.tasks.retain(|t| {
                !matches!(
                    t.status,
                    DownloadStatus::Completed | DownloadStatus::Error(_) | DownloadStatus::Cancelled
                )
            });
        }
        self.emit_notify();
    }

    pub fn delete_episode(&self, anime_id: u64, dub_slug: &str, episode_number: u32) {
        let mut to_remove: Option<PathBuf> = None;
        let mut remove_dir: Option<PathBuf> = None;
        if let Ok(mut g) = self.state.lock() {
            if let Some(anime_idx) = g.index.animes.iter().position(|a| a.anime_id == anime_id) {
                let anime = &mut g.index.animes[anime_idx];
                if let Some(ep_idx) = anime
                    .episodes
                    .iter()
                    .position(|e| e.dub_slug == dub_slug && e.episode_number == episode_number)
                {
                    let ep = anime.episodes.remove(ep_idx);
                    to_remove = Some(resolve_episode_file_path(&ep));
                }
                if anime.episodes.is_empty() {
                    g.index.animes.remove(anime_idx);
                    remove_dir = Some(downloads_root_dir().join(anime_id.to_string()));
                }
                g.index_revision += 1;
                let _ = save_downloads_index(&g.index);
            }
        }
        if let Some(p) = to_remove {
            let _ = fs::remove_file(&p);
            if let Some(parent) = p.parent() {
                if fs::read_dir(parent)
                    .map(|mut d| d.next().is_none())
                    .unwrap_or(false)
                {
                    let _ = fs::remove_dir(parent);
                }
            }
        }
        if let Some(dir) = remove_dir {
            let _ = fs::remove_dir_all(&dir);
        }
        self.emit_notify();
    }

    pub fn delete_anime(&self, anime_id: u64) {
        if let Ok(mut g) = self.state.lock() {
            g.index.animes.retain(|a| a.anime_id != anime_id);
            g.index_revision += 1;
            let _ = save_downloads_index(&g.index);
        }
        let dir = downloads_root_dir().join(anime_id.to_string());
        let _ = fs::remove_dir_all(&dir);
        self.emit_notify();
    }

    pub fn update_episode_progress(
        &self,
        anime_id: u64,
        dub_slug: &str,
        episode_number: u32,
        last_position_sec: u32,
        duration_sec: u32,
        completed: bool,
    ) {
        if let Ok(mut g) = self.state.lock() {
            if let Some(anime) = g.index.animes.iter_mut().find(|a| a.anime_id == anime_id) {
                if let Some(ep) = anime
                    .episodes
                    .iter_mut()
                    .find(|e| e.dub_slug == dub_slug && e.episode_number == episode_number)
                {
                    ep.last_position_sec = last_position_sec;
                    if duration_sec > 0 {
                        ep.duration_sec = duration_sec;
                    }
                    if completed {
                        ep.completed = true;
                    }
                    g.index_revision += 1;
                    let _ = save_downloads_index(&g.index);
                }
            }
        }
    }

    pub fn set_episode_completed(
        &self,
        anime_id: u64,
        dub_slug: &str,
        episode_number: u32,
        completed: bool,
    ) {
        if let Ok(mut g) = self.state.lock() {
            if let Some(anime) = g.index.animes.iter_mut().find(|a| a.anime_id == anime_id) {
                if let Some(ep) = anime
                    .episodes
                    .iter_mut()
                    .find(|e| e.dub_slug == dub_slug && e.episode_number == episode_number)
                {
                    ep.completed = completed;
                    if completed {
                        ep.last_position_sec = 0;
                    }
                    g.index_revision += 1;
                    let _ = save_downloads_index(&g.index);
                }
            }
        }
        self.emit_notify();
    }

    fn spawn_worker(&self) {
        let mgr = self.clone();
        thread::spawn(move || {
            loop {
                let next_job = {
                    let Ok(mut g) = mgr.state.lock() else {
                        break;
                    };
                    if let Some(t) = g
                        .tasks
                        .iter_mut()
                        .find(|t| matches!(t.status, DownloadStatus::Queued))
                    {
                        t.status = DownloadStatus::Resolving;
                        t.progress = 0.0;
                        Some((t.task_id, t.req.clone(), t.dub_slug.clone(), Arc::clone(&t.cancel_flag)))
                    } else {
                        g.worker_running = false;
                        None
                    }
                };
                let Some((task_id, req, dub_slug, cancel_flag)) = next_job else {
                    break;
                };
                mgr.emit_notify();
                let res = mgr.execute_task(task_id, &req, &dub_slug, &cancel_flag);
                match res {
                    Ok((final_ep, poster_path)) => {
                        if let Ok(mut g) = mgr.state.lock() {
                            if let Some(t) = g.tasks.iter_mut().find(|t| t.task_id == task_id) {
                                t.status = DownloadStatus::Completed;
                                t.progress = 1.0;
                                t.speed_bps = 0;
                                t.file_size_bytes = final_ep.file_size_bytes;
                            }
                            upsert_downloaded_episode(&mut g.index, &req, &final_ep, poster_path);
                            g.index_revision += 1;
                            let _ = save_downloads_index(&g.index);
                        }
                    }
                    Err(err) => {
                        if let Ok(mut g) = mgr.state.lock() {
                            if let Some(t) = g.tasks.iter_mut().find(|t| t.task_id == task_id) {
                                if cancel_flag.load(Ordering::Relaxed) {
                                    t.status = DownloadStatus::Cancelled;
                                } else {
                                    t.status = DownloadStatus::Error(err);
                                }
                                t.speed_bps = 0;
                            }
                        }
                    }
                }
                mgr.emit_notify();
            }
        });
    }

    fn update_task_compress_progress(
        &self,
        task_id: u64,
        compress_progress: f32,
        compress_speed_x: f32,
    ) {
        let pct = compress_progress.clamp(0.0, 1.0);
        if let Ok(mut g) = self.state.lock() {
            if let Some(t) = g.tasks.iter_mut().find(|t| t.task_id == task_id) {
                t.status = DownloadStatus::Compressing;
                t.compress_progress = pct;
                t.compress_speed_x = compress_speed_x.max(0.0);
                t.progress = (0.72 + pct * 0.27).clamp(0.72, 0.99);
            }
        }
        self.emit_notify();
    }

    fn update_task_progress(
        &self,
        task_id: u64,
        status: Option<DownloadStatus>,
        progress: f32,
        speed_bps: u64,
        downloaded: u64,
        total: u64,
        total_known: bool,
        done_segs: u32,
        total_segs: u32,
    ) {
        if let Ok(mut g) = self.state.lock() {
            if let Some(t) = g.tasks.iter_mut().find(|t| t.task_id == task_id) {
                if let Some(st) = status {
                    t.status = st;
                }
                t.progress = progress.clamp(0.0, 1.0);
                t.speed_bps = speed_bps;
                t.downloaded_bytes = downloaded;
                t.total_bytes = total;
                t.total_bytes_known = total_known;
                t.completed_segments = done_segs;
                t.total_segments = total_segs;
            }
        }
        self.emit_notify();
    }

    fn execute_task(
        &self,
        task_id: u64,
        req: &EnqueueRequest,
        dub_slug: &str,
        cancel_flag: &AtomicBool,
    ) -> Result<(DownloadedEpisode, Option<String>), String> {
        let ep_dir = downloads_root_dir()
            .join(req.anime_id.to_string())
            .join(dub_slug);
        fs::create_dir_all(&ep_dir).map_err(|e| format!("Не удалось создать папку загрузок: {e}"))?;

        // 1. Cache poster locally
        let poster_dst = poster_abs_path(req.anime_id);
        let poster_path = if poster_dst.is_file() {
            Some(poster_dst.to_string_lossy().to_string())
        } else if let Some(url) = req.poster_url.as_deref() {
            if download_poster_to_file(url, &poster_dst).is_ok() {
                Some(poster_dst.to_string_lossy().to_string())
            } else {
                None
            }
        } else {
            None
        };

        if cancel_flag.load(Ordering::Relaxed) {
            return Err("Отменено".to_string());
        }

        // 2. Resolve streams
        let (opening_pair, ending_pair) = match &req.source_spec {
            DownloadSourceSpec::AniLiberty { episode } => {
                (episode.effective_opening(), episode.effective_ending())
            }
            DownloadSourceSpec::Kodik { .. } => (None, None),
        };
        let streams = resolve_episode_streams(&req.source_spec, req.episode_number)?;
        let stream = pick_stream_for_resolution(&streams, &req.resolution)
            .ok_or_else(|| "Не найден поток для выбранного качества".to_string())?;

        if cancel_flag.load(Ordering::Relaxed) {
            return Err("Отменено".to_string());
        }

        // 3. Download stream to temp file
        let out_mp4 = episode_abs_path(req.anime_id, dub_slug, req.episode_number);
        let temp_ts = ep_dir.join(format!("ep_{:02}.part.ts", req.episode_number));
        let temp_mp4 = ep_dir.join(format!("ep_{:02}.part.mp4", req.episode_number));
        let _ = fs::remove_file(&temp_ts);
        let _ = fs::remove_file(&temp_mp4);

        self.update_task_progress(task_id, Some(DownloadStatus::Downloading), 0.0, 0, 0, 0, false, 0, 0);

        let is_fmp4: bool;
        let downloaded_raw = if stream.is_hls {
            let (raw_path, fmp4) = download_hls_to_file(
                &stream.url,
                stream.referer.as_deref(),
                stream.origin.as_deref(),
                &temp_ts,
                &temp_mp4,
                cancel_flag,
                |pct, speed, dl, tot, done_segs, tot_segs| {
                    let scaled = if req.compress { pct * 0.72 } else { pct * 0.94 };
                    self.update_task_progress(task_id, None, scaled, speed, dl, tot, false, done_segs, tot_segs);
                },
            )?;
            is_fmp4 = fmp4;
            raw_path
        } else {
            download_direct_file(
                &stream.url,
                stream.referer.as_deref(),
                stream.origin.as_deref(),
                &temp_mp4,
                cancel_flag,
                |pct, speed, dl, tot, tot_known| {
                    let scaled = if req.compress { pct * 0.72 } else { pct * 0.94 };
                    self.update_task_progress(task_id, None, scaled, speed, dl, tot, tot_known, 0, 0);
                },
            )?;
            is_fmp4 = true;
            temp_mp4.clone()
        };

        if cancel_flag.load(Ordering::Relaxed) {
            let _ = fs::remove_file(&downloaded_raw);
            return Err("Отменено".to_string());
        }

        // 4. Remux to verified MP4 first, then optionally fast-compress with verified AAC-LC audio
        let ffmpeg = detect_ffmpeg_path();
        let remuxed_mp4 = ep_dir.join(format!("ep_{:02}.remux.mp4", req.episode_number));
        let compressed_out = ep_dir.join(format!("ep_{:02}.enc.mp4", req.episode_number));
        let _ = fs::remove_file(&remuxed_mp4);
        let _ = fs::remove_file(&compressed_out);

        let base_mp4 = if !is_fmp4 {
            self.update_task_progress(task_id, Some(DownloadStatus::Remuxing), 0.74, 0, 0, 0, false, 0, 0);
            if let Some(ref ff) = ffmpeg {
                log_ffmpeg_probe_stderr(ff, &downloaded_raw, "raw-ts-input");
            }
            let mut remuxed = false;
            if let Some(ref ff) = ffmpeg {
                let raw_s = downloaded_raw.to_string_lossy().to_string();
                let out_s = remuxed_mp4.to_string_lossy().to_string();
                let copy_args = vec![
                    "-y".to_string(),
                    "-fflags".to_string(),
                    "+genpts+discardcorrupt".to_string(),
                    "-analyzeduration".to_string(),
                    "20000000".to_string(),
                    "-probesize".to_string(),
                    "20000000".to_string(),
                    "-i".to_string(),
                    raw_s.clone(),
                    "-map".to_string(),
                    "0:v:0".to_string(),
                    "-map".to_string(),
                    "0:a:0?".to_string(),
                    "-c:v".to_string(),
                    "copy".to_string(),
                    "-c:a".to_string(),
                    "copy".to_string(),
                    "-bsf:a".to_string(),
                    "aac_adtstoasc".to_string(),
                    "-movflags".to_string(),
                    "+faststart".to_string(),
                    out_s.clone(),
                ];
                let ok_copy = run_ffmpeg_logged(ff, &copy_args, "ts-remux-copy")
                    && file_looks_valid(&remuxed_mp4);
                if ok_copy {
                    let probe = probe_and_log_media(Some(ff), &remuxed_mp4, "post-ts-remux-copy");
                    if probe.has_video && probe.video_samples > 0 && probe.has_audio && probe.audio_samples > 0 && probe.audio_bytes > 1024 {
                        remuxed = true;
                    } else if probe.has_video && probe.video_samples > 0 {
                        // Retry remux re-encoding audio to standard AAC-LC in case ADTS copy dropped or broke audio
                        crate::debug_log("[LainyDownload] TS remux copy produced missing/empty audio — retrying with AAC-LC re-encode");
                        let _ = fs::remove_file(&remuxed_mp4);
                        let sr = if probe.audio_sample_rate == 48000 { "48000" } else { "44100" };
                        let aac_args = vec![
                            "-y".to_string(),
                            "-fflags".to_string(),
                            "+genpts+discardcorrupt".to_string(),
                            "-analyzeduration".to_string(),
                            "20000000".to_string(),
                            "-probesize".to_string(),
                            "20000000".to_string(),
                            "-i".to_string(),
                            raw_s,
                            "-map".to_string(),
                            "0:v:0".to_string(),
                            "-map".to_string(),
                            "0:a:0?".to_string(),
                            "-c:v".to_string(),
                            "copy".to_string(),
                            "-c:a".to_string(),
                            "aac".to_string(),
                            "-profile:a".to_string(),
                            "aac_low".to_string(),
                            "-ar".to_string(),
                            sr.to_string(),
                            "-ac".to_string(),
                            "2".to_string(),
                            "-b:a".to_string(),
                            "128k".to_string(),
                            "-af".to_string(),
                            "aresample=async=1:first_pts=0".to_string(),
                            "-movflags".to_string(),
                            "+faststart".to_string(),
                            out_s,
                        ];
                        if run_ffmpeg_logged(ff, &aac_args, "ts-remux-aac-fix")
                            && file_looks_valid(&remuxed_mp4)
                        {
                            let p2 = probe_and_log_media(Some(ff), &remuxed_mp4, "post-ts-remux-aac-fix");
                            if p2.has_video && p2.video_samples > 0 {
                                remuxed = true;
                            }
                        } else {
                            let _ = fs::remove_file(&remuxed_mp4);
                        }
                    } else {
                        let _ = fs::remove_file(&remuxed_mp4);
                    }
                } else {
                    let _ = fs::remove_file(&remuxed_mp4);
                }
            }
            if !remuxed {
                ts_to_mp4::remux_ts_to_mp4(&downloaded_raw, &remuxed_mp4)?;
                let _ = probe_and_log_media(ffmpeg.as_deref(), &remuxed_mp4, "post-rust-ts-remux");
            }
            let _ = fs::remove_file(&downloaded_raw);
            remuxed_mp4
        } else {
            downloaded_raw
        };

        let base_probe = probe_and_log_media(ffmpeg.as_deref(), &base_mp4, "pre-compress");
        let base_size = fs::metadata(&base_mp4).map(|m| m.len()).unwrap_or(0);
        let mut did_compress = false;

        if req.compress {
            if let Some(ref ff) = ffmpeg {
                let target_v_bps = target_video_bitrate_bps(&stream.resolution);
                let est_dur_sec = base_probe.duration_sec();
                let est_v_bps = if est_dur_sec >= 10.0 && base_size > 0 {
                    let total_bps = (base_size as f64 * 8.0 / est_dur_sec) as u64;
                    total_bps.saturating_sub(if base_probe.has_audio { 128_000 } else { 0 })
                } else {
                    base_probe.video_bitrate_bps
                };
                if est_dur_sec >= 10.0 && est_v_bps > 0 && est_v_bps <= target_v_bps {
                    crate::debug_log(&format!(
                        "[LainyDownload] Skip compress: {} already compact ({} kbps <= target {} kbps, dur={:.1}s, size={})",
                        base_mp4.display(),
                        est_v_bps / 1000,
                        target_v_bps / 1000,
                        est_dur_sec,
                        base_size
                    ));
                } else {
                    self.update_task_compress_progress(task_id, 0.0, 0.0);
                    let best_enc = detect_best_h264_encoder(ff);
                    let candidates: Vec<&str> = if best_enc != "libx264" {
                        vec![best_enc.as_str(), "libx264"]
                    } else {
                        vec!["libx264"]
                    };
                    let target_sr = if base_probe.audio_sample_rate == 48000 {
                        "48000"
                    } else {
                        "44100"
                    };

                    for enc in candidates {
                        if cancel_flag.load(Ordering::Relaxed) {
                            let _ = fs::remove_file(&compressed_out);
                            let _ = fs::remove_file(&base_mp4);
                            return Err("Отменено".to_string());
                        }
                        let _ = fs::remove_file(&compressed_out);
                        let mut args: Vec<String> = vec![
                            "-y".to_string(),
                            "-progress".to_string(),
                            "pipe:1".to_string(),
                            "-nostats".to_string(),
                            "-i".to_string(),
                            base_mp4.to_string_lossy().to_string(),
                            "-map".to_string(),
                            "0:v:0".to_string(),
                            "-map".to_string(),
                            "0:a:0?".to_string(),
                        ];
                        match enc {
                            "h264_nvenc" => {
                                args.extend([
                                    "-c:v".to_string(), "h264_nvenc".to_string(),
                                    "-preset".to_string(), "p4".to_string(),
                                    "-rc".to_string(), "vbr".to_string(),
                                    "-cq".to_string(), "25".to_string(),
                                    "-b:v".to_string(), "0".to_string(),
                                    "-pix_fmt".to_string(), "yuv420p".to_string(),
                                ]);
                            }
                            "h264_qsv" => {
                                args.extend([
                                    "-c:v".to_string(), "h264_qsv".to_string(),
                                    "-preset".to_string(), "veryfast".to_string(),
                                    "-global_quality".to_string(), "25".to_string(),
                                    "-pix_fmt".to_string(), "yuv420p".to_string(),
                                ]);
                            }
                            "h264_amf" => {
                                args.extend([
                                    "-c:v".to_string(), "h264_amf".to_string(),
                                    "-quality".to_string(), "speed".to_string(),
                                    "-rc".to_string(), "cqp".to_string(),
                                    "-qp_i".to_string(), "25".to_string(),
                                    "-qp_p".to_string(), "25".to_string(),
                                    "-pix_fmt".to_string(), "yuv420p".to_string(),
                                ]);
                            }
                            _ => {
                                args.extend([
                                    "-c:v".to_string(), "libx264".to_string(),
                                    "-preset".to_string(), "veryfast".to_string(),
                                    "-tune".to_string(), "animation".to_string(),
                                    "-crf".to_string(), "24".to_string(),
                                    "-threads".to_string(), "0".to_string(),
                                    "-pix_fmt".to_string(), "yuv420p".to_string(),
                                ]);
                            }
                        }
                        args.extend([
                            "-c:a".to_string(), "aac".to_string(),
                            "-profile:a".to_string(), "aac_low".to_string(),
                            "-ar".to_string(), target_sr.to_string(),
                            "-ac".to_string(), "2".to_string(),
                            "-b:a".to_string(), "128k".to_string(),
                            "-af".to_string(), "aresample=async=1:first_pts=0".to_string(),
                            "-movflags".to_string(), "+faststart".to_string(),
                            compressed_out.to_string_lossy().to_string(),
                        ]);

                        let ok = run_ffmpeg_with_progress(
                            ff,
                            &args,
                            est_dur_sec,
                            cancel_flag,
                            |pct, speed_x| {
                                self.update_task_compress_progress(task_id, pct, speed_x);
                            },
                        );
                        if !ok || !file_looks_valid(&compressed_out) {
                            crate::debug_log(&format!(
                                "[LainyDownload] Compress failed with encoder={enc}, trying next fallback"
                            ));
                            let _ = fs::remove_file(&compressed_out);
                            continue;
                        }
                        let out_probe = probe_and_log_media(Some(ff), &compressed_out, &format!("post-compress-{enc}"));
                        let video_ok = out_probe.has_video && out_probe.video_samples > 0 && out_probe.video_dur_sec > 0.5;
                        let audio_ok = if base_probe.has_audio {
                            out_probe.has_audio
                                && out_probe.audio_samples > 0
                                && out_probe.audio_bytes > 1024
                                && out_probe.audio_dur_sec > 0.5
                                && out_probe.audio_dur_sec >= out_probe.video_dur_sec * 0.5
                                && out_probe.audio_bitrate_bps >= 8_000
                        } else {
                            true
                        };
                        let out_size = fs::metadata(&compressed_out).map(|m| m.len()).unwrap_or(0);
                        if video_ok && audio_ok && out_size < base_size {
                            crate::debug_log(&format!(
                                "[LainyDownload] Compress OK enc={enc} {} -> {} bytes (a_samples={} a_dur={:.1}s a_bps={})",
                                base_size,
                                out_size,
                                out_probe.audio_samples,
                                out_probe.audio_dur_sec,
                                out_probe.audio_bitrate_bps
                            ));
                            did_compress = true;
                            break;
                        } else {
                            crate::debug_log(&format!(
                                "[LainyDownload] Compress rejected enc={enc} video_ok={video_ok} audio_ok={audio_ok} out_size={out_size} base_size={base_size} (a_samples={} a_bytes={} a_dur={:.1}s a_bps={})",
                                out_probe.audio_samples,
                                out_probe.audio_bytes,
                                out_probe.audio_dur_sec,
                                out_probe.audio_bitrate_bps
                            ));
                            let _ = fs::remove_file(&compressed_out);
                        }
                    }
                }
            }
        }

        if did_compress {
            let _ = fs::remove_file(&out_mp4);
            fs::rename(&compressed_out, &out_mp4)
                .map_err(|e| format!("Не удалось сохранить сжатый файл: {e}"))?;
            let _ = fs::remove_file(&base_mp4);
        } else {
            let _ = fs::remove_file(&compressed_out);
            let _ = fs::remove_file(&out_mp4);
            fs::rename(&base_mp4, &out_mp4)
                .map_err(|e| format!("Не удалось сохранить mp4: {e}"))?;
        }

        let file_size_bytes = fs::metadata(&out_mp4).map(|m| m.len()).unwrap_or(0);
        if file_size_bytes < 10_000 {
            let _ = fs::remove_file(&out_mp4);
            return Err("Скачанный файл пуст или повреждён".to_string());
        }

        let ep = DownloadedEpisode {
            episode_number: req.episode_number,
            dub_name: req.dub_name.clone(),
            dub_slug: dub_slug.to_string(),
            resolution: stream.resolution.clone(),
            compressed: did_compress,
            file_path: episode_relative_path(req.anime_id, dub_slug, req.episode_number),
            file_size_bytes,
            downloaded_at: crate::firebase::now_unix(),
            last_position_sec: 0,
            duration_sec: 0,
            completed: false,
            opening_start: opening_pair.map(|p| p.0),
            opening_stop: opening_pair.map(|p| p.1),
            ending_start: ending_pair.map(|p| p.0),
            ending_stop: ending_pair.map(|p| p.1),
        };
        Ok((ep, poster_path))
    }
}

fn upsert_downloaded_episode(
    index: &mut DownloadsIndex,
    req: &EnqueueRequest,
    ep: &DownloadedEpisode,
    poster_path: Option<String>,
) {
    if let Some(anime) = index.animes.iter_mut().find(|a| a.anime_id == req.anime_id) {
        if let Some(p) = poster_path {
            anime.poster_path = Some(p);
        }
        if anime.total_episodes == 0 && req.total_episodes > 0 {
            anime.total_episodes = req.total_episodes;
        }
        if let Some(existing) = anime
            .episodes
            .iter_mut()
            .find(|e| e.dub_slug == ep.dub_slug && e.episode_number == ep.episode_number)
        {
            let keep_pos = existing.last_position_sec;
            let keep_done = existing.completed;
            let keep_dur = existing.duration_sec;
            *existing = ep.clone();
            existing.last_position_sec = keep_pos;
            existing.completed = keep_done;
            existing.duration_sec = keep_dur;
        } else {
            anime.episodes.push(ep.clone());
        }
        anime.episodes.sort_by(|a, b| {
            a.episode_number
                .cmp(&b.episode_number)
                .then_with(|| a.dub_slug.cmp(&b.dub_slug))
        });
    } else {
        index.animes.insert(
            0,
            DownloadedAnime {
                anime_id: req.anime_id,
                source: req.source,
                shikimori_id: req.shikimori_id,
                title_ru: req.title_ru.clone(),
                title_en: req.title_en.clone(),
                poster_path,
                poster_url: req.poster_url.clone(),
                total_episodes: req.total_episodes,
                episodes: vec![ep.clone()],
            },
        );
    }
}

fn file_looks_valid(path: &Path) -> bool {
    fs::metadata(path).map(|m| m.len() > 10_000).unwrap_or(false)
}

#[derive(Debug, Clone, Default)]
struct MediaProbeSummary {
    has_video: bool,
    video_samples: u32,
    video_dur_sec: f64,
    video_bitrate_bps: u64,
    has_audio: bool,
    audio_samples: u32,
    audio_bytes: u64,
    audio_dur_sec: f64,
    audio_bitrate_bps: u64,
    audio_sample_rate: u32,
    audio_channels: u16,
    audio_has_esds: bool,
    format_dur_sec: f64,
}

impl MediaProbeSummary {
    fn duration_sec(&self) -> f64 {
        self.video_dur_sec
            .max(self.audio_dur_sec)
            .max(self.format_dur_sec)
    }
}

fn target_video_bitrate_bps(res_label: &str) -> u64 {
    match res_label {
        "1080p" => 2_200_000,
        "720p" => 1_200_000,
        "480p" => 650_000,
        _ => 500_000,
    }
}

fn detect_ffprobe_path(ffmpeg: &Path) -> Option<PathBuf> {
    if let Some(parent) = ffmpeg.parent() {
        let local = parent.join("ffprobe.exe");
        if local.is_file() {
            return Some(local);
        }
    }
    let app_local = storage::data_dir().join("ffprobe.exe");
    if app_local.is_file() {
        return Some(app_local);
    }
    let mut cmd = Command::new("ffprobe");
    cmd.arg("-version");
    apply_no_window(&mut cmd);
    if let Ok(out) = cmd.output() {
        if out.status.success() {
            return Some(PathBuf::from("ffprobe"));
        }
    }
    None
}

fn log_ffmpeg_probe_stderr(ffmpeg: &Path, path: &Path, label: &str) {
    let mut cmd = Command::new(ffmpeg);
    cmd.args(["-hide_banner", "-i"]).arg(path);
    apply_no_window(&mut cmd);
    if let Ok(out) = cmd.output() {
        let stderr = String::from_utf8_lossy(&out.stderr);
        let interesting: Vec<&str> = stderr
            .lines()
            .filter(|l| l.contains("Duration:") || l.contains("Stream #") || l.contains("Audio:") || l.contains("Video:") || l.contains("Error"))
            .take(12)
            .collect();
        crate::debug_log(&format!(
            "[LainyProbe:{label}] file={} {}",
            path.display(),
            interesting.join(" | ")
        ));
    }
}

fn probe_and_log_media(ffmpeg: Option<&Path>, path: &Path, label: &str) -> MediaProbeSummary {
    let mut summary = MediaProbeSummary::default();
    if let Ok(tracks) = ts_to_mp4::inspect_mp4_file(path) {
        for t in tracks {
            if &t.handler == b"vide" {
                summary.has_video = true;
                summary.video_samples = t.sample_count;
                summary.video_dur_sec = t.duration_sec;
                summary.video_bitrate_bps = t.bitrate_bps;
            } else if &t.handler == b"soun" {
                summary.has_audio = true;
                summary.audio_samples = t.sample_count;
                summary.audio_bytes = t.total_bytes;
                summary.audio_dur_sec = t.duration_sec;
                summary.audio_bitrate_bps = t.bitrate_bps;
                summary.audio_sample_rate = t.sample_rate;
                summary.audio_channels = t.channels;
                summary.audio_has_esds = t.has_esds;
            }
        }
    }
    if let Some(ff) = ffmpeg {
        if let Some(fp) = detect_ffprobe_path(ff) {
            let mut cmd = Command::new(&fp);
            cmd.args(["-v", "error", "-show_format", "-show_streams", "-of", "json"])
                .arg(path);
            apply_no_window(&mut cmd);
            if let Ok(out) = cmd.output() {
                if out.status.success() {
                    if let Ok(val) = serde_json::from_slice::<serde_json::Value>(&out.stdout) {
                        if let Some(d) = val
                            .get("format")
                            .and_then(|f| f.get("duration"))
                            .and_then(|v| v.as_str())
                            .and_then(|s| s.parse::<f64>().ok())
                        {
                            summary.format_dur_sec = d;
                        }
                        let mut stream_notes = Vec::new();
                        if let Some(streams) = val.get("streams").and_then(|v| v.as_array()) {
                            for st in streams {
                                let ctype = st.get("codec_type").and_then(|v| v.as_str()).unwrap_or("");
                                let cname = st.get("codec_name").and_then(|v| v.as_str()).unwrap_or("");
                                let prof = st.get("profile").and_then(|v| v.as_str()).unwrap_or("");
                                let sr = st.get("sample_rate").and_then(|v| v.as_str()).unwrap_or("");
                                let ch = st.get("channels").and_then(|v| v.as_u64()).unwrap_or(0);
                                let br = st.get("bit_rate").and_then(|v| v.as_str()).unwrap_or("");
                                let dur = st.get("duration").and_then(|v| v.as_str()).unwrap_or("");
                                if ctype == "audio" {
                                    summary.has_audio = true;
                                    if summary.audio_sample_rate == 0 {
                                        summary.audio_sample_rate = sr.parse().unwrap_or(0);
                                    }
                                    if summary.audio_channels == 0 {
                                        summary.audio_channels = ch as u16;
                                    }
                                    if summary.audio_bitrate_bps == 0 {
                                        summary.audio_bitrate_bps = br.parse().unwrap_or(0);
                                    }
                                } else if ctype == "video" {
                                    summary.has_video = true;
                                    if summary.video_bitrate_bps == 0 {
                                        summary.video_bitrate_bps = br.parse().unwrap_or(0);
                                    }
                                }
                                stream_notes.push(format!("{ctype}:{cname}({prof}) sr={sr} ch={ch} br={br} dur={dur}"));
                            }
                        }
                        crate::debug_log(&format!(
                            "[LainyProbe:{label}] ffprobe file={} fmt_dur={:.2}s {}",
                            path.display(),
                            summary.format_dur_sec,
                            stream_notes.join(" | ")
                        ));
                    }
                }
            }
        } else {
            log_ffmpeg_probe_stderr(ff, path, label);
        }
    }
    crate::debug_log(&format!(
        "[LainyProbe:{label}] mp4_stats file={} v=({}/samples={}/dur={:.2}s/bps={}) a=({}/samples={}/bytes={}/dur={:.2}s/bps={}/sr={}/ch={}/esds={})",
        path.display(),
        summary.has_video,
        summary.video_samples,
        summary.video_dur_sec,
        summary.video_bitrate_bps,
        summary.has_audio,
        summary.audio_samples,
        summary.audio_bytes,
        summary.audio_dur_sec,
        summary.audio_bitrate_bps,
        summary.audio_sample_rate,
        summary.audio_channels,
        summary.audio_has_esds
    ));
    summary
}

fn detect_best_h264_encoder(ffmpeg: &Path) -> String {
    use std::sync::OnceLock;
    static CACHE: OnceLock<Mutex<Option<(PathBuf, String)>>> = OnceLock::new();
    let cell = CACHE.get_or_init(|| Mutex::new(None));
    if let Ok(guard) = cell.lock() {
        if let Some((ref cached_path, ref enc)) = *guard {
            if cached_path == ffmpeg {
                return enc.clone();
            }
        }
    }
    let mut chosen = "libx264".to_string();
    for enc in ["h264_nvenc", "h264_qsv", "h264_amf"] {
        let mut cmd = Command::new(ffmpeg);
        cmd.args([
            "-hide_banner",
            "-loglevel",
            "error",
            "-f",
            "lavfi",
            "-i",
            "color=c=black:s=256x144:d=0.1",
            "-frames:v",
            "2",
            "-pix_fmt",
            "yuv420p",
            "-c:v",
            enc,
            "-f",
            "null",
            "-",
        ]);
        apply_no_window(&mut cmd);
        let ok = cmd.output().map(|o| o.status.success()).unwrap_or(false);
        crate::debug_log(&format!("[LainyDownload] HW encoder probe {enc} => {ok}"));
        if ok {
            chosen = enc.to_string();
            break;
        }
    }
    if let Ok(mut guard) = cell.lock() {
        *guard = Some((ffmpeg.to_path_buf(), chosen.clone()));
    }
    chosen
}

fn run_ffmpeg_logged(ffmpeg: &Path, args: &[String], label: &str) -> bool {
    crate::debug_log(&format!(
        "[LainyFFmpeg:{label}] cmd={} {}",
        ffmpeg.display(),
        args.join(" ")
    ));
    let mut cmd = Command::new(ffmpeg);
    cmd.args(args);
    apply_no_window(&mut cmd);
    match cmd.output() {
        Ok(out) => {
            let stderr = String::from_utf8_lossy(&out.stderr);
            let tail: Vec<&str> = stderr.lines().rev().take(12).collect::<Vec<_>>().into_iter().rev().collect();
            crate::debug_log(&format!(
                "[LainyFFmpeg:{label}] exit={} stderr_tail={}",
                out.status,
                tail.join(" | ")
            ));
            out.status.success()
        }
        Err(e) => {
            crate::debug_log(&format!("[LainyFFmpeg:{label}] spawn_err={e}"));
            false
        }
    }
}

fn run_ffmpeg_with_progress<F>(
    ffmpeg: &Path,
    args: &[String],
    total_dur_sec: f64,
    cancel_flag: &AtomicBool,
    mut on_progress: F,
) -> bool
where
    F: FnMut(f32, f32),
{
    use std::io::{BufRead, BufReader};
    use std::process::Stdio;
    crate::debug_log(&format!(
        "[LainyFFmpeg:compress] cmd={} {}",
        ffmpeg.display(),
        args.join(" ")
    ));
    let mut cmd = Command::new(ffmpeg);
    cmd.args(args)
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    apply_no_window(&mut cmd);
    let mut child = match cmd.spawn() {
        Ok(c) => c,
        Err(e) => {
            crate::debug_log(&format!("[LainyFFmpeg:compress] spawn_err={e}"));
            return false;
        }
    };
    let stdout = child.stdout.take();
    let stderr = child.stderr.take();
    let stderr_handle = stderr.map(|se| {
        thread::spawn(move || {
            let mut lines = Vec::new();
            for line in BufReader::new(se).lines().map_while(Result::ok) {
                lines.push(line);
                if lines.len() > 20 {
                    lines.remove(0);
                }
            }
            lines
        })
    });

    let mut cur_out_us: u64 = 0;
    let mut cur_speed_x: f32 = 0.0;
    let mut last_emit = Instant::now();
    if let Some(so) = stdout {
        for line in BufReader::new(so).lines().map_while(Result::ok) {
            if cancel_flag.load(Ordering::Relaxed) {
                let _ = child.kill();
                break;
            }
            if let Some(v) = line.strip_prefix("out_time_us=").or_else(|| line.strip_prefix("out_time_ms=")) {
                if let Ok(us) = v.trim().parse::<u64>() {
                    cur_out_us = us;
                }
            } else if let Some(v) = line.strip_prefix("speed=") {
                let cleaned = v.trim().trim_end_matches('x').trim();
                if let Ok(sp) = cleaned.parse::<f32>() {
                    if sp.is_finite() && sp > 0.0 {
                        cur_speed_x = sp;
                    }
                }
            } else if line.starts_with("progress=") {
                let now = Instant::now();
                let done = line.trim() == "progress=end";
                if done || now.duration_since(last_emit) >= Duration::from_millis(250) {
                    let pct = if done {
                        1.0
                    } else if total_dur_sec > 0.5 {
                        ((cur_out_us as f64 / 1_000_000.0) / total_dur_sec).clamp(0.0, 0.99) as f32
                    } else {
                        0.0
                    };
                    on_progress(pct, cur_speed_x);
                    last_emit = now;
                }
            }
        }
    }

    let status = child.wait();
    let tail = stderr_handle
        .and_then(|h| h.join().ok())
        .unwrap_or_default();
    let ok = status.as_ref().map(|s| s.success()).unwrap_or(false)
        && !cancel_flag.load(Ordering::Relaxed);
    crate::debug_log(&format!(
        "[LainyFFmpeg:compress] exit={:?} ok={ok} stderr_tail={}",
        status,
        tail.join(" | ")
    ));
    ok
}

fn pooled_http_agent(timeout_secs: u64) -> ureq::Agent {
    ureq::AgentBuilder::new()
        .redirects(6)
        .timeout_connect(Duration::from_secs(15))
        .timeout_read(Duration::from_secs(timeout_secs))
        .max_idle_connections(16)
        .max_idle_connections_per_host(8)
        .user_agent(BROWSER_UA)
        .build()
}

fn http_agent(timeout_secs: u64) -> ureq::Agent {
    pooled_http_agent(timeout_secs)
}

fn fetch_bytes_with_agent(
    agent: &ureq::Agent,
    url: &str,
    referer: Option<&str>,
    origin: Option<&str>,
) -> Result<Vec<u8>, String> {
    let mut req = agent
        .get(url)
        .set("User-Agent", BROWSER_UA)
        .set("Connection", "keep-alive");
    if let Some(r) = referer {
        req = req.set("Referer", r);
    }
    if let Some(o) = origin {
        req = req.set("Origin", o);
    }
    let resp = req.call().map_err(|e| format!("HTTP ошибка: {e}"))?;
    let cap = resp
        .header("Content-Length")
        .and_then(|v| v.parse::<usize>().ok())
        .map(|n| n.min(64 * 1024 * 1024))
        .unwrap_or(256 * 1024);
    let mut buf = Vec::with_capacity(cap);
    let mut reader = resp.into_reader().take(64 * 1024 * 1024);
    let mut chunk = [0u8; 64 * 1024];
    loop {
        let n = reader.read(&mut chunk).map_err(|e| format!("Ошибка чтения данных: {e}"))?;
        if n == 0 {
            break;
        }
        buf.extend_from_slice(&chunk[..n]);
    }
    Ok(buf)
}

fn download_poster_to_file(url: &str, dst: &Path) -> Result<(), String> {
    if let Some(parent) = dst.parent() {
        let _ = fs::create_dir_all(parent);
    }
    let resp = http_agent(15)
        .get(url)
        .set("User-Agent", BROWSER_UA)
        .call()
        .map_err(|e| e.to_string())?;
    let mut buf = Vec::new();
    resp.into_reader()
        .take(8 * 1024 * 1024)
        .read_to_end(&mut buf)
        .map_err(|e| e.to_string())?;
    if buf.len() < 128 {
        return Err("Poster too small".to_string());
    }
    fs::write(dst, &buf).map_err(|e| e.to_string())
}

fn fetch_text_with_meta(
    url: &str,
    referer: Option<&str>,
    origin: Option<&str>,
) -> Result<(String, u16, String), String> {
    let mut req = http_agent(18).get(url).set("User-Agent", BROWSER_UA);
    if let Some(r) = referer {
        req = req.set("Referer", r);
    }
    if let Some(o) = origin {
        req = req.set("Origin", o);
    }
    let resp = req.call().map_err(|e| format!("HTTP ошибка: {e}"))?;
    let status = resp.status();
    let final_url = resp.get_url().to_string();
    let mut text = String::new();
    resp.into_reader()
        .take(8 * 1024 * 1024)
        .read_to_string(&mut text)
        .map_err(|e| format!("Ошибка чтения ответа: {e}"))?;
    Ok((text, status, final_url))
}

fn fetch_text(
    url: &str,
    referer: Option<&str>,
    origin: Option<&str>,
) -> Result<String, String> {
    fetch_text_with_meta(url, referer, origin).map(|(text, _, _)| text)
}

fn fetch_bytes(
    url: &str,
    referer: Option<&str>,
    origin: Option<&str>,
) -> Result<Vec<u8>, String> {
    let agent = pooled_http_agent(30);
    fetch_bytes_with_agent(&agent, url, referer, origin)
}

pub fn url_origin(url: &str) -> String {
    if let Some(idx) = url.find("://") {
        let after = idx + 3;
        let end = url[after..].find('/').map(|p| after + p).unwrap_or(url.len());
        url[..end].to_string()
    } else {
        "https://kodik.ydns.eu".to_string()
    }
}

pub fn resolve_relative_url(base_url: &str, raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
        return trimmed.to_string();
    }
    if trimmed.starts_with("//") {
        return format!("https:{trimmed}");
    }
    let origin = url_origin(base_url);
    if trimmed.starts_with('/') {
        return format!("{origin}{trimmed}");
    }
    let base_no_q = base_url.split('?').next().unwrap_or(base_url);
    let dir = base_no_q
        .rfind('/')
        .map(|i| &base_no_q[..=i])
        .unwrap_or(&origin);
    let clean_rel = trimmed.strip_prefix("./").unwrap_or(trimmed);
    format!("{dir}{clean_rel}")
}

fn height_to_label(height: u32) -> &'static str {
    if height >= 900 {
        "1080p"
    } else if height >= 600 {
        "720p"
    } else if height >= 400 {
        "480p"
    } else {
        "360p"
    }
}

fn parse_m3u8_variants(
    playlist_url: &str,
    text: &str,
    referer: Option<&str>,
    origin: Option<&str>,
) -> Vec<ResolvedStream> {
    let mut out = Vec::new();
    let lines: Vec<&str> = text.lines().map(str::trim).collect();
    for i in 0..lines.len() {
        let line = lines[i];
        if !line.starts_with("#EXT-X-STREAM-INF:") {
            continue;
        }
        let mut height = 0u32;
        if let Some(pos) = line.find("RESOLUTION=") {
            let val = &line[pos + "RESOLUTION=".len()..];
            let token = val.split(',').next().unwrap_or("");
            if let Some((_, h)) = token.split_once('x') {
                height = h.trim().parse::<u32>().unwrap_or(0);
            }
        }
        let mut next_url = None;
        for next in lines.iter().skip(i + 1) {
            if !next.is_empty() && !next.starts_with('#') {
                next_url = Some(resolve_relative_url(playlist_url, next));
                break;
            }
        }
        if let Some(u) = next_url {
            let label = if height > 0 {
                height_to_label(height).to_string()
            } else {
                "720p".to_string()
            };
            if !out.iter().any(|s: &ResolvedStream| s.resolution == label) {
                out.push(ResolvedStream {
                    resolution: label,
                    url: u,
                    referer: referer.map(str::to_string),
                    origin: origin.map(str::to_string),
                    is_hls: true,
                });
            }
        }
    }
    out
}

pub fn pick_stream_for_resolution<'a>(
    streams: &'a [ResolvedStream],
    preferred: &str,
) -> Option<&'a ResolvedStream> {
    if let Some(exact) = streams.iter().find(|s| s.resolution == preferred) {
        return Some(exact);
    }
    let order: [&str; 4] = if preferred == "1080p" {
        ["1080p", "720p", "480p", "360p"]
    } else {
        ["720p", "1080p", "480p", "360p"]
    };
    for fb in order {
        if let Some(s) = streams.iter().find(|s| s.resolution == fb) {
            return Some(s);
        }
    }
    streams.first()
}

pub fn probe_available_resolutions(
    spec: &DownloadSourceSpec,
    episode_number: u32,
) -> Result<Vec<String>, String> {
    let streams = resolve_episode_streams(spec, episode_number)?;
    let mut res: Vec<String> = Vec::new();
    for label in ["360p", "480p", "720p", "1080p"] {
        if streams.iter().any(|s| s.resolution == label) {
            res.push(label.to_string());
        }
    }
    if res.is_empty() {
        Err("Не удалось определить доступные разрешения".to_string())
    } else {
        Ok(res)
    }
}

pub fn resolve_episode_streams(
    spec: &DownloadSourceSpec,
    episode_number: u32,
) -> Result<Vec<ResolvedStream>, String> {
    match spec {
        DownloadSourceSpec::AniLiberty { episode } => {
            let mut out = Vec::new();
            for (label, opt) in [
                ("480p", episode.hls_480.as_deref()),
                ("720p", episode.hls_720.as_deref()),
                ("1080p", episode.hls_1080.as_deref()),
            ] {
                if let Some(u) = opt.map(str::trim).filter(|s| !s.is_empty()) {
                    let norm = if u.starts_with("//") {
                        format!("https:{u}")
                    } else {
                        u.to_string()
                    };
                    out.push(ResolvedStream {
                        resolution: label.to_string(),
                        url: norm.clone(),
                        referer: Some("https://aniliberty.top/".to_string()),
                        origin: Some("https://aniliberty.top".to_string()),
                        is_hls: norm.contains(".m3u8"),
                    });
                }
            }
            if out.len() == 1 && out[0].is_hls {
                if let Ok(m3u8) = fetch_text(&out[0].url, out[0].referer.as_deref(), out[0].origin.as_deref()) {
                    if m3u8.contains("#EXT-X-STREAM-INF") {
                        let variants = parse_m3u8_variants(
                            &out[0].url,
                            &m3u8,
                            out[0].referer.as_deref(),
                            out[0].origin.as_deref(),
                        );
                        if !variants.is_empty() {
                            return Ok(variants);
                        }
                    }
                }
            }
            if out.is_empty() {
                Err("У этой серии AniLiberty нет HLS-потоков".to_string())
            } else {
                Ok(out)
            }
        }
        DownloadSourceSpec::Kodik { embed_url, is_movie } => {
            resolve_kodik_streams(embed_url, episode_number, *is_movie)
        }
    }
}

fn kodik_post_video_info(
    active_origin: &str,
    active_page_url: &str,
    endpoints: &[String],
    v_type: &str,
    v_id: &str,
    v_hash: &str,
    url_params: &KodikUrlParams,
) -> Option<serde_json::Value> {
    let form_pairs = [
        ("hash", v_hash),
        ("id", v_id),
        ("type", v_type),
        ("d", url_params.d.as_str()),
        ("d_sign", url_params.d_sign.as_str()),
        ("pd", url_params.pd.as_str()),
        ("pd_sign", url_params.pd_sign.as_str()),
        ("ref", url_params.ref_val.as_str()),
        ("ref_sign", url_params.ref_sign.as_str()),
        ("bad_user", url_params.bad_user.as_str()),
        ("cdn_is_working", "true"),
        ("info", "{}"),
    ];
    let body_encoded = form_urlencode(&form_pairs);

    for ep in endpoints {
        let endpoint_url = format!("{active_origin}{ep}");
        let res = http_agent(15)
            .post(&endpoint_url)
            .set("User-Agent", BROWSER_UA)
            .set("Referer", active_page_url)
            .set("Origin", active_origin)
            .set("X-Requested-With", "XMLHttpRequest")
            .set("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .send_string(&body_encoded);
        match res {
            Ok(resp) => {
                let status = resp.status();
                let mut text = String::new();
                let _ = resp.into_reader().take(4 * 1024 * 1024).read_to_string(&mut text);
                if (200..300).contains(&status) {
                    if let Ok(v) = serde_json::from_str::<serde_json::Value>(&text) {
                        if v.get("links").is_some() {
                            crate::debug_log(&format!(
                                "[LainyDownload] Kodik POST {} HTTP {} OK (links present) type={} id={}",
                                ep, status, v_type, v_id
                            ));
                            return Some(v);
                        }
                    }
                    let snip: String = text.chars().take(200).collect();
                    crate::debug_log(&format!(
                        "[LainyDownload] Kodik POST {} HTTP {} missing links snip={}",
                        ep, status, snip
                    ));
                } else {
                    let snip: String = text.chars().take(200).collect();
                    crate::debug_log(&format!(
                        "[LainyDownload] Kodik POST {} HTTP {} snip={}",
                        ep, status, snip
                    ));
                }
            }
            Err(ureq::Error::Status(code, resp)) => {
                let mut text = String::new();
                let _ = resp.into_reader().take(512).read_to_string(&mut text);
                let snip: String = text.chars().take(200).collect();
                crate::debug_log(&format!(
                    "[LainyDownload] Kodik POST {} HTTP {} err_snip={}",
                    ep, code, snip
                ));
            }
            Err(e) => {
                crate::debug_log(&format!(
                    "[LainyDownload] Kodik POST {} transport_err={}",
                    ep, e
                ));
            }
        }
    }
    None
}

fn resolve_kodik_streams(
    embed_url: &str,
    episode_number: u32,
    is_movie: bool,
) -> Result<Vec<ResolvedStream>, String> {
    let clean_err = || {
        crate::i18n::tr(
            "Не удалось получить доступные качества",
            "Failed to fetch available qualities",
        )
        .to_string()
    };
    let base_url = crate::api::normalize_kodik_url(embed_url);
    if base_url.is_empty() {
        return Err(clean_err());
    }
    let (mut active_html, initial_status, mut active_page_url) =
        fetch_text_with_meta(&base_url, Some("https://kodik.ydns.eu/"), None)
            .or_else(|_| fetch_text_with_meta(&base_url, Some("https://shikimori.io/"), None))
            .map_err(|e| {
                crate::debug_log(&format!("[LainyDownload] Kodik GET {} failed: {}", base_url, e));
                clean_err()
            })?;

    let mut iframe_unwrapped = false;
    // Unwrap wrapper iframe (e.g. kodik.ydns.eu) when urlParams is not on the outer page
    if !active_html.contains("urlParams") {
        if let Some(iframe_url) = extract_kodik_iframe_src(&active_html) {
            match fetch_text_with_meta(&iframe_url, Some(&active_page_url), None) {
                Ok((inner_html, inner_status, inner_final)) => {
                    iframe_unwrapped = true;
                    crate::debug_log(&format!(
                        "[LainyDownload] Kodik unwrapped iframe HTTP {} {} -> {}",
                        inner_status, iframe_url, inner_final
                    ));
                    active_page_url = inner_final;
                    active_html = inner_html;
                }
                Err(e) => {
                    crate::debug_log(&format!(
                        "[LainyDownload] Kodik iframe fetch failed {}: {}",
                        iframe_url, e
                    ));
                }
            }
        }
    }
    crate::debug_log(&format!(
        "[LainyDownload] Kodik page initial={} final={} HTTP={} iframe_unwrapped={} has_urlParams={}",
        base_url,
        active_page_url,
        initial_status,
        iframe_unwrapped,
        active_html.contains("urlParams")
    ));

    let url_params = extract_kodik_url_params(&active_html).ok_or_else(|| {
        crate::debug_log(&format!(
            "[LainyDownload] Kodik missing urlParams on {}",
            active_page_url
        ));
        clean_err()
    })?;
    let (mut v_type, mut v_id, mut v_hash) =
        extract_kodik_video_info(&active_html, &active_page_url).ok_or_else(|| {
            crate::debug_log(&format!(
                "[LainyDownload] Kodik missing videoInfo on {}",
                active_page_url
            ));
            clean_err()
        })?;

    let active_origin = url_origin(&active_page_url);
    let ep_info = if !is_movie {
        extract_kodik_episode_info(&active_html, episode_number)
    } else {
        None
    };
    if let Some((ref ep_id, ref ep_hash)) = ep_info {
        v_type = "seria".to_string();
        v_id = ep_id.clone();
        v_hash = ep_hash.clone();
    }
    crate::debug_log(&format!(
        "[LainyDownload] Kodik target ep={} type={} id={} hash={} ref={} bad_user={}",
        episode_number, v_type, v_id, v_hash, url_params.ref_val, url_params.bad_user
    ));

    let mut endpoints = detect_kodik_video_endpoints(&active_html, &active_origin, &active_page_url);
    for default_ep in ["/ftor", "/gvi", "/get-video-info"] {
        if !endpoints.iter().any(|e| e == default_ep) {
            endpoints.push(default_ep.to_string());
        }
    }

    let mut parsed_json = kodik_post_video_info(
        &active_origin,
        &active_page_url,
        &endpoints,
        &v_type,
        &v_id,
        &v_hash,
        &url_params,
    );

    // Fallback: if direct POST failed and we have an episode URL, fetch episode page & retry once
    if parsed_json.is_none() && !is_movie && !active_page_url.contains("/seria/") {
        if let Some((ep_id, ep_hash)) = ep_info {
            let ep_url = format!("{}/seria/{}/{}/720p", active_origin.trim_end_matches('/'), ep_id, ep_hash);
            if let Ok((ep_html, ep_status, ep_final)) = fetch_text_with_meta(&ep_url, Some(&active_page_url), None) {
                crate::debug_log(&format!(
                    "[LainyDownload] Kodik fallback ep GET HTTP {} {}",
                    ep_status, ep_final
                ));
                if let (Some(ep_params), Some((et, eid, eh))) = (
                    extract_kodik_url_params(&ep_html),
                    extract_kodik_video_info(&ep_html, &ep_final),
                ) {
                    let ep_origin = url_origin(&ep_final);
                    parsed_json = kodik_post_video_info(
                        &ep_origin,
                        &ep_final,
                        &endpoints,
                        &et,
                        &eid,
                        &eh,
                        &ep_params,
                    );
                }
            }
        }
    }

    let json = parsed_json.ok_or_else(clean_err)?;
    let links = json
        .get("links")
        .and_then(|v| v.as_object())
        .ok_or_else(clean_err)?;

    let mut out = Vec::new();
    for (raw_q, arr_val) in links {
        let label = match raw_q.trim() {
            "1080" | "1080p" => "1080p",
            "720" | "720p" => "720p",
            "480" | "480p" => "480p",
            "360" | "360p" => "360p",
            _ => continue,
        };
        let Some(arr) = arr_val.as_array() else {
            continue;
        };
        for item in arr {
            let Some(raw_src) = item.get("src").and_then(|s| s.as_str()) else {
                continue;
            };
            if let Some(decoded) = decode_kodik_link(raw_src) {
                let norm = if decoded.starts_with("//") {
                    format!("https:{decoded}")
                } else {
                    decoded
                };
                if !norm.starts_with("http://") && !norm.starts_with("https://") {
                    continue;
                }
                let is_hls = norm.contains(".m3u8") || norm.contains(":hls:");
                if !out.iter().any(|s: &ResolvedStream| s.resolution == label) {
                    out.push(ResolvedStream {
                        resolution: label.to_string(),
                        url: norm,
                        referer: Some(active_page_url.clone()),
                        origin: Some(active_origin.clone()),
                        is_hls,
                    });
                    break;
                }
            }
        }
    }

    // If only 1 HLS link was returned and it is a master playlist, expand variants
    if out.len() == 1 && out[0].is_hls {
        if let Ok(m3u8) = fetch_text(&out[0].url, out[0].referer.as_deref(), out[0].origin.as_deref()) {
            if m3u8.contains("#EXT-X-STREAM-INF") {
                let variants = parse_m3u8_variants(
                    &out[0].url,
                    &m3u8,
                    out[0].referer.as_deref(),
                    out[0].origin.as_deref(),
                );
                if !variants.is_empty() {
                    out = variants;
                }
            }
        }
    }

    if out.is_empty() {
        return Err(clean_err());
    }
    out.sort_by_key(|s| match s.resolution.as_str() {
        "360p" => 0,
        "480p" => 1,
        "720p" => 2,
        "1080p" => 3,
        _ => 4,
    });
    Ok(out)
}

fn extract_kodik_iframe_src(html: &str) -> Option<String> {
    let lower = html.to_lowercase();
    let mut off = 0usize;
    while let Some(pos) = lower[off..].find("<iframe") {
        let abs = off + pos;
        let end = html[abs..].find('>')?;
        let tag = &html[abs..abs + end + 1];
        off = abs + end + 1;
        if let Some(raw) = extract_html_attr(tag, "src") {
            let norm = if raw.starts_with("//") {
                format!("https:{raw}")
            } else {
                raw
            };
            let nl = norm.to_lowercase();
            if (nl.starts_with("http://") || nl.starts_with("https://"))
                && (nl.contains("kodik") || nl.contains("aniqit") || nl.contains("/serial/") || nl.contains("/video/") || nl.contains("/seria/"))
            {
                return Some(norm);
            }
        }
    }
    None
}

#[derive(Default)]
struct KodikUrlParams {
    d: String,
    d_sign: String,
    pd: String,
    pd_sign: String,
    ref_val: String,
    ref_sign: String,
    bad_user: String,
}

fn is_html_tag_start(rest: &str, tag_with_lt: &str) -> bool {
    rest.strip_prefix(tag_with_lt)
        .and_then(|after| after.bytes().next())
        .map(|b| b.is_ascii_whitespace() || b == b'>' || b == b'/')
        .unwrap_or(false)
}

fn skip_tag_block(lower: &str, start: usize, tag_name: &str) -> Option<usize> {
    let gt = lower[start..].find('>')?;
    let tag_head = &lower[start..start + gt];
    if tag_head.trim_end().ends_with('/') {
        return Some(start + gt + 1);
    }
    let close_pat = format!("</{tag_name}");
    let body_start = start + gt + 1;
    let end_rel = lower[body_start..].find(&close_pat)?;
    let close_gt = lower[body_start + end_rel..].find('>')?;
    Some(body_start + end_rel + close_gt + 1)
}

fn extract_select_block_by_class<'a>(html: &'a str, marker_class: &str) -> Option<&'a str> {
    let lower = html.to_lowercase();
    let needle = marker_class.to_lowercase();
    let mut pos = 0usize;
    let len = lower.len();
    while pos < len {
        let Some(rel) = lower[pos..].find('<') else { break };
        let lt = pos + rel;
        let rest = &lower[lt..];
        if is_html_tag_start(rest, "<style") {
            pos = skip_tag_block(&lower, lt, "style").unwrap_or(len);
            continue;
        }
        if is_html_tag_start(rest, "<script") {
            pos = skip_tag_block(&lower, lt, "script").unwrap_or(len);
            continue;
        }
        if rest.starts_with("<!--") {
            pos = lower[lt + 4..].find("-->").map(|e| lt + 4 + e + 3).unwrap_or(len);
            continue;
        }
        let Some(gt_rel) = html[lt..].find('>') else { break };
        let tag_end = lt + gt_rel + 1;
        let tag = &html[lt..tag_end];
        if !tag.starts_with("</") {
            if let Some(cls) = extract_html_attr(tag, "class") {
                if cls.to_lowercase().contains(&needle) {
                    let after_lower = &lower[lt..];
                    let sel_start = after_lower.find("<select")?;
                    let sel_end = after_lower[sel_start..].find("</select>")?;
                    return Some(&html[lt + sel_start..lt + sel_start + sel_end + "</select>".len()]);
                }
            }
        }
        pos = tag_end;
    }
    None
}

fn extract_kodik_episode_info(html: &str, target_ep: u32) -> Option<(String, String)> {
    let block = extract_select_block_by_class(html, "serial-series-box")?;
    let block_lower = block.to_lowercase();
    let mut idx = 0usize;
    let mut first_ep: Option<(String, String)> = None;
    while let Some(pos) = block_lower[idx..].find("<option") {
        let abs = idx + pos;
        let end = block[abs..].find('>')?;
        let tag = &block[abs..abs + end + 1];
        idx = abs + end + 1;

        let val_ep = extract_html_attr(tag, "value")
            .and_then(|s| s.trim().parse::<u32>().ok())
            .unwrap_or(0);
        if let (Some(id), Some(hash)) = (extract_html_attr(tag, "data-id"), extract_html_attr(tag, "data-hash")) {
            let pair = (id.trim().to_string(), hash.trim().to_string());
            if !pair.0.is_empty() && !pair.1.is_empty() {
                if first_ep.is_none() {
                    first_ep = Some(pair.clone());
                }
                if val_ep == target_ep {
                    return Some(pair);
                }
            }
        }
    }
    first_ep
}

fn extract_html_attr(tag: &str, attr: &str) -> Option<String> {
    let lower = tag.to_lowercase();
    let needle = format!("{attr}=");
    let pos = lower.find(&needle)?;
    let rest = tag[pos + needle.len()..].trim_start();
    let quote = rest.chars().next()?;
    if quote == '"' || quote == '\'' {
        let inner = &rest[1..];
        let end = inner.find(quote)?;
        Some(inner[..end].to_string())
    } else {
        let end = rest
            .find(|c: char| c.is_whitespace() || c == '>')
            .unwrap_or(rest.len());
        Some(rest[..end].to_string())
    }
}

fn extract_kodik_url_params(html: &str) -> Option<KodikUrlParams> {
    let marker = "urlParams";
    let idx = html.find(marker)?;
    let after = &html[idx..];
    let eq = after.find('=')?;
    let val_start = after[eq + 1..].trim_start();
    let json_str = if val_start.starts_with('\'') || val_start.starts_with('"') {
        let q = val_start.chars().next()?;
        let inner = &val_start[1..];
        let end = inner.find(q)?;
        inner[..end].to_string()
    } else {
        let brace_end = val_start.find('}')?;
        val_start[..=brace_end].to_string()
    };
    let v: serde_json::Value = serde_json::from_str(&json_str).ok()?;
    let get_s = |k: &str| {
        v.get(k)
            .and_then(|x| x.as_str().map(str::to_string).or_else(|| Some(x.to_string())))
            .unwrap_or_default()
    };
    let raw_ref = get_s("ref");
    let ref_val = if raw_ref.contains('%') {
        percent_decode(&raw_ref)
    } else {
        raw_ref
    };
    Some(KodikUrlParams {
        d: get_s("d"),
        d_sign: get_s("d_sign"),
        pd: get_s("pd"),
        pd_sign: get_s("pd_sign"),
        ref_val,
        ref_sign: get_s("ref_sign"),
        bad_user: {
            let b = get_s("bad_user");
            if b.is_empty() { "false".to_string() } else { b }
        },
    })
}

fn extract_kodik_video_info(html: &str, page_url: &str) -> Option<(String, String, String)> {
    let mut v_type = extract_js_var(html, "vInfo.type")
        .or_else(|| extract_js_var(html, "videoInfo.type"))
        .unwrap_or_default();
    let mut v_id = extract_js_var(html, "vInfo.id")
        .or_else(|| extract_js_var(html, "videoInfo.id"))
        .unwrap_or_default();
    let mut v_hash = extract_js_var(html, "vInfo.hash")
        .or_else(|| extract_js_var(html, "videoInfo.hash"))
        .unwrap_or_default();

    if v_type.is_empty() || v_id.is_empty() || v_hash.is_empty() {
        let parts: Vec<&str> = page_url
            .split('?')
            .next()
            .unwrap_or(page_url)
            .split('/')
            .filter(|s| !s.is_empty())
            .collect();
        if let Some(pos) = parts
            .iter()
            .position(|&p| p == "seria" || p == "video" || p == "serial")
        {
            if v_type.is_empty() {
                v_type = parts[pos].to_string();
            }
            if v_id.is_empty() && pos + 1 < parts.len() {
                v_id = parts[pos + 1].to_string();
            }
            if v_hash.is_empty() && pos + 2 < parts.len() {
                v_hash = parts[pos + 2].to_string();
            }
        }
    }

    if !v_type.is_empty() && !v_id.is_empty() && !v_hash.is_empty() {
        Some((v_type, v_id, v_hash))
    } else {
        None
    }
}

fn extract_js_var(html: &str, name: &str) -> Option<String> {
    let idx = html.find(name)?;
    let rest = html[idx + name.len()..].trim_start();
    let rest = rest.strip_prefix('=')?.trim_start();
    let q = rest.chars().next()?;
    if q == '\'' || q == '"' {
        let inner = &rest[1..];
        let end = inner.find(q)?;
        Some(inner[..end].to_string())
    } else {
        None
    }
}

fn is_valid_endpoint_path(s: &str) -> bool {
    if s.len() < 2 || s.len() > 32 || !s.starts_with('/') {
        return false;
    }
    let low = s.to_ascii_lowercase();
    if low.ends_with(".js")
        || low.ends_with(".css")
        || low.ends_with(".png")
        || low.ends_with(".jpg")
        || low.ends_with(".svg")
        || low.ends_with(".html")
    {
        return false;
    }
    s.bytes()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'/' | b'_' | b'-'))
}

fn detect_kodik_video_endpoints(html: &str, origin: &str, referer: &str) -> Vec<String> {
    let mut prioritized = Vec::new();
    let mut fallback = Vec::new();

    // Collect up to 3 candidate player JS script URLs
    let mut js_urls = Vec::new();
    let lower = html.to_lowercase();
    let mut off = 0usize;
    while let Some(pos) = lower[off..].find("<script") {
        let abs = off + pos;
        let Some(end) = html[abs..].find('>') else { break };
        let tag = &html[abs..abs + end + 1];
        off = abs + end + 1;
        if let Some(raw_src) = extract_html_attr(tag, "src") {
            let sl = raw_src.to_lowercase();
            if sl.contains("player_single")
                || sl.contains("app.serial")
                || sl.contains("app.video")
                || sl.contains("/assets/js/app.")
            {
                let full = resolve_relative_url(&format!("{origin}/"), &raw_src);
                if !js_urls.contains(&full) {
                    js_urls.push(full);
                    if js_urls.len() >= 3 {
                        break;
                    }
                }
            }
        }
    }

    for js_url in js_urls {
        let Ok(js) = fetch_text(&js_url, Some(referer), None) else {
            continue;
        };
        let mut idx = 0usize;
        while let Some(pos) = js[idx..].find("atob(") {
            let abs = idx + pos + 5;
            idx = abs;
            let rest = js[abs..].trim_start();
            let Some(q) = rest.chars().next() else { continue };
            if q != '"' && q != '\'' {
                continue;
            }
            let inner = &rest[1..];
            let Some(q_end) = inner.find(q) else { continue };
            let b64 = &inner[..q_end];
            if let Ok(bytes) = base64_decode(b64) {
                if let Ok(decoded) = String::from_utf8(bytes) {
                    if is_valid_endpoint_path(&decoded) {
                        let ctx_start = abs.saturating_sub(120);
                        let ctx_end = (abs + 120).min(js.len());
                        let around = &js[ctx_start..ctx_end];
                        let is_high = around.contains("POST")
                            || around.contains("ajax")
                            || around.contains("videoInfo")
                            || around.contains("vInfo");
                        if is_high {
                            if !prioritized.contains(&decoded) {
                                prioritized.push(decoded);
                            }
                        } else if !fallback.contains(&decoded) {
                            fallback.push(decoded);
                        }
                    }
                }
            }
        }
    }

    for f in fallback {
        if !prioritized.contains(&f) {
            prioritized.push(f);
        }
    }
    prioritized
}

fn form_urlencode(pairs: &[(&str, &str)]) -> String {
    let mut out = String::new();
    for (i, (k, v)) in pairs.iter().enumerate() {
        if i > 0 {
            out.push('&');
        }
        out.push_str(&pct_encode(k));
        out.push('=');
        out.push_str(&pct_encode(v));
    }
    out
}

pub fn pct_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len() * 2);
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{b:02X}"));
        }
    }
    out
}

pub fn decode_kodik_link(encoded: &str) -> Option<String> {
    let trimmed = encoded.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.starts_with("http://") || trimmed.starts_with("https://") || trimmed.starts_with("//") {
        return Some(trimmed.to_string());
    }
    for shift in 0..26u8 {
        let shifted: String = trimmed
            .chars()
            .map(|c| {
                if c.is_ascii_lowercase() {
                    let base = b'a';
                    ((c as u8 - base + shift) % 26 + base) as char
                } else if c.is_ascii_uppercase() {
                    let base = b'A';
                    ((c as u8 - base + shift) % 26 + base) as char
                } else {
                    c
                }
            })
            .collect();
        if let Ok(decoded_bytes) = base64_decode(&shifted) {
            if let Ok(s) = String::from_utf8(decoded_bytes) {
                if s.contains("http://")
                    || s.contains("https://")
                    || s.starts_with("//")
                    || s.contains(".m3u8")
                    || s.contains(".mp4")
                {
                    return Some(s);
                }
            }
        }
    }
    None
}

fn base64_decode(input: &str) -> Result<Vec<u8>, ()> {
    let mut cleaned: Vec<u8> = input
        .bytes()
        .filter(|b| !b.is_ascii_whitespace())
        .collect();
    while cleaned.len() % 4 != 0 {
        cleaned.push(b'=');
    }
    let table = |b: u8| -> Result<u8, ()> {
        match b {
            b'A'..=b'Z' => Ok(b - b'A'),
            b'a'..=b'z' => Ok(b - b'a' + 26),
            b'0'..=b'9' => Ok(b - b'0' + 52),
            b'+' | b'-' => Ok(62),
            b'/' | b'_' => Ok(63),
            b'=' => Ok(0),
            _ => Err(()),
        }
    };
    let mut out = Vec::with_capacity((cleaned.len() / 4) * 3);
    for chunk in cleaned.chunks_exact(4) {
        let a = table(chunk[0])?;
        let b = table(chunk[1])?;
        let c = table(chunk[2])?;
        let d = table(chunk[3])?;
        out.push((a << 2) | (b >> 4));
        if chunk[2] != b'=' {
            out.push((b << 4) | (c >> 2));
        }
        if chunk[3] != b'=' {
            out.push((c << 6) | d);
        }
    }
    Ok(out)
}

fn download_direct_file<F>(
    url: &str,
    referer: Option<&str>,
    origin: Option<&str>,
    dst: &Path,
    cancel_flag: &AtomicBool,
    mut on_progress: F,
) -> Result<(), String>
where
    F: FnMut(f32, u64, u64, u64, bool),
{
    let mut req = http_agent(60).get(url).set("User-Agent", BROWSER_UA);
    if let Some(r) = referer {
        req = req.set("Referer", r);
    }
    if let Some(o) = origin {
        req = req.set("Origin", o);
    }
    let resp = req.call().map_err(|e| format!("Ошибка загрузки файла: {e}"))?;
    let total = resp
        .header("Content-Length")
        .and_then(|v| v.parse::<u64>().ok())
        .unwrap_or(0);
    let total_known = total > 0;
    let mut reader = resp.into_reader();
    let mut writer = BufWriter::with_capacity(512 * 1024, File::create(dst).map_err(|e| e.to_string())?);
    let mut buf = vec![0u8; 128 * 1024];
    let mut downloaded = 0u64;
    let mut last_bytes = 0u64;
    let mut ema_speed = 0.0_f64;
    let mut last_emit = Instant::now();
    loop {
        if cancel_flag.load(Ordering::Relaxed) {
            let _ = fs::remove_file(dst);
            return Err("Отменено".to_string());
        }
        let n = reader.read(&mut buf).map_err(|e| e.to_string())?;
        if n == 0 {
            break;
        }
        writer.write_all(&buf[..n]).map_err(|e| e.to_string())?;
        downloaded += n as u64;
        let dt = last_emit.elapsed().as_secs_f64();
        if dt >= 0.30 {
            let inst_speed = (downloaded.saturating_sub(last_bytes) as f64) / dt.max(0.05);
            ema_speed = if ema_speed <= 0.0 { inst_speed } else { ema_speed * 0.6 + inst_speed * 0.4 };
            let pct = if total_known {
                downloaded as f32 / total as f32
            } else {
                0.5
            };
            on_progress(pct, ema_speed as u64, downloaded, total, total_known);
            last_bytes = downloaded;
            last_emit = Instant::now();
        }
    }
    writer.flush().map_err(|e| e.to_string())?;
    on_progress(1.0, ema_speed as u64, downloaded, if total_known { total } else { downloaded }, true);
    Ok(())
}

struct HlsKey {
    key: [u8; 16],
    iv: Option<[u8; 16]>,
}

fn download_hls_to_file<F>(
    playlist_url: &str,
    referer: Option<&str>,
    origin: Option<&str>,
    temp_ts: &Path,
    temp_mp4: &Path,
    cancel_flag: &AtomicBool,
    mut on_progress: F,
) -> Result<(PathBuf, bool), String>
where
    F: FnMut(f32, u64, u64, u64, u32, u32),
{
    let mut active_url = playlist_url.to_string();
    let mut text = fetch_text(&active_url, referer, origin)?;
    if text.contains("#EXT-X-STREAM-INF") {
        let variants = parse_m3u8_variants(&active_url, &text, referer, origin);
        if let Some(best) = pick_stream_for_resolution(&variants, "720p") {
            active_url = best.url.clone();
            text = fetch_text(&active_url, referer, origin)?;
        }
    }

    let mut init_map_url: Option<String> = None;
    let mut key_cache: HashMap<String, [u8; 16]> = HashMap::new();
    let mut active_key: Option<HlsKey> = None;
    let mut media_seq = 0u64;
    let mut segments: Vec<(String, Option<[u8; 16]>, Option<[u8; 16]>)> = Vec::new();

    for raw_line in text.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        if let Some(rest) = line.strip_prefix("#EXT-X-MEDIA-SEQUENCE:") {
            media_seq = rest.trim().parse::<u64>().unwrap_or(0);
        } else if let Some(rest) = line.strip_prefix("#EXT-X-MAP:") {
            if let Some(uri) = extract_m3u8_attr(rest, "URI") {
                init_map_url = Some(resolve_relative_url(&active_url, &uri));
            }
        } else if let Some(rest) = line.strip_prefix("#EXT-X-KEY:") {
            let method = extract_m3u8_attr(rest, "METHOD").unwrap_or_default();
            if method.eq_ignore_ascii_case("NONE") {
                active_key = None;
            } else if method.eq_ignore_ascii_case("AES-128") {
                if let Some(uri) = extract_m3u8_attr(rest, "URI") {
                    let key_url = resolve_relative_url(&active_url, &uri);
                    let key_bytes = if let Some(k) = key_cache.get(&key_url) {
                        *k
                    } else {
                        let kb = fetch_bytes(&key_url, referer, origin)?;
                        if kb.len() != 16 {
                            return Err("Некорректная длина AES-128 ключа HLS".to_string());
                        }
                        let mut arr = [0u8; 16];
                        arr.copy_from_slice(&kb);
                        key_cache.insert(key_url, arr);
                        arr
                    };
                    let iv = extract_m3u8_attr(rest, "IV").and_then(|s| parse_hex_16(&s));
                    active_key = Some(HlsKey { key: key_bytes, iv });
                }
            } else {
                return Err(format!("Неподдерживаемое шифрование HLS: {method}"));
            }
        } else if !line.starts_with('#') {
            let seg_url = resolve_relative_url(&active_url, line);
            let (k, iv) = if let Some(ref ak) = active_key {
                let eff_iv = ak.iv.unwrap_or_else(|| {
                    let mut b = [0u8; 16];
                    b[8..16].copy_from_slice(&(media_seq + segments.len() as u64).to_be_bytes());
                    b
                });
                (Some(ak.key), Some(eff_iv))
            } else {
                (None, None)
            };
            segments.push((seg_url, k, iv));
        }
    }

    if segments.is_empty() {
        return Err("В HLS-плейлисте нет видеосегментов".to_string());
    }

    let is_fmp4 = init_map_url.is_some();
    let dst = if is_fmp4 { temp_mp4 } else { temp_ts };
    let mut writer = BufWriter::with_capacity(512 * 1024, File::create(dst).map_err(|e| e.to_string())?);
    let mut downloaded = 0u64;
    let mut last_bytes = 0u64;
    let mut ema_speed = 0.0_f64;
    let mut last_emit = Instant::now();

    const HLS_WORKERS: usize = 6;
    let agent = pooled_http_agent(30);

    if let Some(init_u) = init_map_url {
        let init_bytes = fetch_bytes_with_agent(&agent, &init_u, referer, origin)?;
        writer.write_all(&init_bytes).map_err(|e| e.to_string())?;
        downloaded += init_bytes.len() as u64;
    }

    let total_segs = segments.len();
    let worker_count = total_segs.min(HLS_WORKERS).max(1);
    let next_idx = AtomicUsize::new(0);
    let written_idx = AtomicUsize::new(0);
    let abort_flag = AtomicBool::new(false);
    let seg_ref = &segments;
    let agent_ref = &agent;
    let next_idx_ref = &next_idx;
    let written_idx_ref = &written_idx;
    let abort_flag_ref = &abort_flag;
    let mut err_out: Option<String> = None;

    thread::scope(|scope| {
        let (tx, rx) = mpsc::channel::<Result<(usize, Vec<u8>), String>>();
        for _ in 0..worker_count {
            let tx_w = tx.clone();
            scope.spawn(move || {
                loop {
                    if cancel_flag.load(Ordering::Relaxed) || abort_flag_ref.load(Ordering::Relaxed) {
                        break;
                    }
                    let idx = next_idx_ref.fetch_add(1, Ordering::Relaxed);
                    if idx >= total_segs {
                        break;
                    }
                    // Bounded in-memory window so RAM stays low while 6 workers saturate bandwidth
                    while idx >= written_idx_ref.load(Ordering::Acquire) + 18 {
                        if cancel_flag.load(Ordering::Relaxed) || abort_flag_ref.load(Ordering::Relaxed) {
                            return;
                        }
                        thread::sleep(Duration::from_millis(15));
                    }
                    let (seg_url, key_opt, iv_opt) = &seg_ref[idx];
                    let mut last_err = String::new();
                    let mut data_opt = None;
                    for attempt in 0..3 {
                        if cancel_flag.load(Ordering::Relaxed) || abort_flag_ref.load(Ordering::Relaxed) {
                            return;
                        }
                        match fetch_bytes_with_agent(agent_ref, seg_url, referer, origin) {
                            Ok(b) => {
                                data_opt = Some(b);
                                break;
                            }
                            Err(e) => {
                                last_err = e;
                                if attempt < 2 {
                                    thread::sleep(Duration::from_millis(200 * (attempt + 1) as u64));
                                }
                            }
                        }
                    }
                    let Some(mut seg_bytes) = data_opt else {
                        abort_flag_ref.store(true, Ordering::Relaxed);
                        let _ = tx_w.send(Err(format!("Ошибка сегмента {}: {last_err}", idx + 1)));
                        return;
                    };
                    if let (Some(key), Some(iv)) = (key_opt, iv_opt) {
                        match aes128_cbc_decrypt(&seg_bytes, key, iv) {
                            Ok(dec) => seg_bytes = dec,
                            Err(e) => {
                                abort_flag_ref.store(true, Ordering::Relaxed);
                                let _ = tx_w.send(Err(e));
                                return;
                            }
                        }
                    }
                    if tx_w.send(Ok((idx, seg_bytes))).is_err() {
                        break;
                    }
                }
            });
        }
        drop(tx);

        let mut pending: BTreeMap<usize, Vec<u8>> = BTreeMap::new();
        let mut next_write = 0usize;
        let mut completed_segs = 0u64;
        while next_write < total_segs {
            if cancel_flag.load(Ordering::Relaxed) {
                abort_flag_ref.store(true, Ordering::Relaxed);
                err_out = Some("Отменено".to_string());
                break;
            }
            match rx.recv_timeout(Duration::from_millis(250)) {
                Ok(Ok((idx, bytes))) => {
                    downloaded += bytes.len() as u64;
                    completed_segs += 1;
                    pending.insert(idx, bytes);
                    while let Some(buf) = pending.remove(&next_write) {
                        if let Err(e) = writer.write_all(&buf) {
                            abort_flag_ref.store(true, Ordering::Relaxed);
                            err_out = Some(e.to_string());
                            break;
                        }
                        next_write += 1;
                    }
                    written_idx.store(next_write, Ordering::Release);
                    if err_out.is_some() {
                        break;
                    }
                    let dt = last_emit.elapsed().as_secs_f64();
                    if completed_segs == 1 || completed_segs == total_segs as u64 || dt >= 0.30 {
                        let inst_speed = (downloaded.saturating_sub(last_bytes) as f64) / dt.max(0.05);
                        ema_speed = if ema_speed <= 0.0 {
                            inst_speed
                        } else {
                            ema_speed * 0.6 + inst_speed * 0.4
                        };
                        let pct = completed_segs as f32 / total_segs as f32;
                        let est_total = (downloaded * total_segs as u64) / completed_segs;
                        on_progress(
                            pct,
                            ema_speed as u64,
                            downloaded,
                            est_total,
                            completed_segs as u32,
                            total_segs as u32,
                        );
                        last_bytes = downloaded;
                        last_emit = Instant::now();
                    }
                }
                Ok(Err(e)) => {
                    abort_flag_ref.store(true, Ordering::Relaxed);
                    err_out = Some(e);
                    break;
                }
                Err(mpsc::RecvTimeoutError::Timeout) => continue,
                Err(mpsc::RecvTimeoutError::Disconnected) => {
                    if next_write < total_segs {
                        err_out = Some(if cancel_flag.load(Ordering::Relaxed) {
                            "Отменено".to_string()
                        } else {
                            "Поток загрузки сегментов прерван".to_string()
                        });
                    }
                    break;
                }
            }
        }
    });

    if let Some(err) = err_out {
        let _ = fs::remove_file(dst);
        return Err(err);
    }

    writer.flush().map_err(|e| e.to_string())?;
    Ok((dst.to_path_buf(), is_fmp4))
}

fn extract_m3u8_attr(line: &str, name: &str) -> Option<String> {
    let needle = format!("{name}=");
    let pos = line.find(&needle)?;
    let rest = &line[pos + needle.len()..];
    if let Some(after_q) = rest.strip_prefix('"') {
        let end = after_q.find('"')?;
        Some(after_q[..end].to_string())
    } else {
        let end = rest.find(',').unwrap_or(rest.len());
        Some(rest[..end].trim().to_string())
    }
}

fn parse_hex_16(s: &str) -> Option<[u8; 16]> {
    let h = s.trim().trim_start_matches("0x").trim_start_matches("0X");
    if h.len() != 32 {
        return None;
    }
    let mut out = [0u8; 16];
    for i in 0..16 {
        out[i] = u8::from_str_radix(&h[i * 2..i * 2 + 2], 16).ok()?;
    }
    Some(out)
}

// ---- Minimal pure-Rust AES-128-CBC decryptor (for HLS #EXT-X-KEY:METHOD=AES-128) ----

const AES_SBOX: [u8; 256] = [
    0x63,0x7c,0x77,0x7b,0xf2,0x6b,0x6f,0xc5,0x30,0x01,0x67,0x2b,0xfe,0xd7,0xab,0x76,
    0xca,0x82,0xc9,0x7d,0xfa,0x59,0x47,0xf0,0xad,0xd4,0xa2,0xaf,0x9c,0xa4,0x72,0xc0,
    0xb7,0xfd,0x93,0x26,0x36,0x3f,0xf7,0xcc,0x34,0xa5,0xe5,0xf1,0x71,0xd8,0x31,0x15,
    0x04,0xc7,0x23,0xc3,0x18,0x96,0x05,0x9a,0x07,0x12,0x80,0xe2,0xeb,0x27,0xb2,0x75,
    0x09,0x83,0x2c,0x1a,0x1b,0x6e,0x5a,0xa0,0x52,0x3b,0xd6,0xb3,0x29,0xe3,0x2f,0x84,
    0x53,0xd1,0x00,0xed,0x20,0xfc,0xb1,0x5b,0x6a,0xcb,0xbe,0x39,0x4a,0x4c,0x58,0xcf,
    0xd0,0xef,0xaa,0xfb,0x43,0x4d,0x33,0x85,0x45,0xf9,0x02,0x7f,0x50,0x3c,0x9f,0xa8,
    0x51,0xa3,0x40,0x8f,0x92,0x9d,0x38,0xf5,0xbc,0xb6,0xda,0x21,0x10,0xff,0xf3,0xd2,
    0xcd,0x0c,0x13,0xec,0x5f,0x97,0x44,0x17,0xc4,0xa7,0x7e,0x3d,0x64,0x5d,0x19,0x73,
    0x60,0x81,0x4f,0xdc,0x22,0x2a,0x90,0x88,0x46,0xee,0xb8,0x14,0xde,0x5e,0x0b,0xdb,
    0xe0,0x32,0x3a,0x0a,0x49,0x06,0x24,0x5c,0xc2,0xd3,0xac,0x62,0x91,0x95,0xe4,0x79,
    0xe7,0xc8,0x37,0x6d,0x8d,0xd5,0x4e,0xa9,0x6c,0x56,0xf4,0xea,0x65,0x7a,0xae,0x08,
    0xba,0x78,0x25,0x2e,0x1c,0xa6,0xb4,0xc6,0xe8,0xdd,0x74,0x1f,0x4b,0xbd,0x8b,0x8a,
    0x70,0x3e,0xb5,0x66,0x48,0x03,0xf6,0x0e,0x61,0x35,0x57,0xb9,0x86,0xc1,0x1d,0x9e,
    0xe1,0xf8,0x98,0x11,0x69,0xd9,0x8e,0x94,0x9b,0x1e,0x87,0xe9,0xce,0x55,0x28,0xdf,
    0x8c,0xa1,0x89,0x0d,0xbf,0xe6,0x42,0x68,0x41,0x99,0x2d,0x0f,0xb0,0x54,0xbb,0x16,
];

const AES_INV_SBOX: [u8; 256] = [
    0x52,0x09,0x6a,0xd5,0x30,0x36,0xa5,0x38,0xbf,0x40,0xa3,0x9e,0x81,0xf3,0xd7,0xfb,
    0x7c,0xe3,0x39,0x82,0x9b,0x2f,0xff,0x87,0x34,0x8e,0x43,0x44,0xc4,0xde,0xe9,0xcb,
    0x54,0x7b,0x94,0x32,0xa6,0xc2,0x23,0x3d,0xee,0x4c,0x95,0x0b,0x42,0xfa,0xc3,0x4e,
    0x08,0x2e,0xa1,0x66,0x28,0xd9,0x24,0xb2,0x76,0x5b,0xa2,0x49,0x6d,0x8b,0xd1,0x25,
    0x72,0xf8,0xf6,0x64,0x86,0x68,0x98,0x16,0xd4,0xa4,0x5c,0xcc,0x5d,0x65,0xb6,0x92,
    0x6c,0x70,0x48,0x50,0xfd,0xed,0xb9,0xda,0x5e,0x15,0x46,0x57,0xa7,0x8d,0x9d,0x84,
    0x90,0xd8,0xab,0x00,0x8c,0xbc,0xd3,0x0a,0xf7,0xe4,0x58,0x05,0xb8,0xb3,0x45,0x06,
    0xd0,0x2c,0x1e,0x8f,0xca,0x3f,0x0f,0x02,0xc1,0xaf,0xbd,0x03,0x01,0x13,0x8a,0x6b,
    0x3a,0x91,0x11,0x41,0x4f,0x67,0xdc,0xea,0x97,0xf2,0xcf,0xce,0xf0,0xb4,0xe6,0x73,
    0x96,0xac,0x74,0x22,0xe7,0xad,0x35,0x85,0xe2,0xf9,0x37,0xe8,0x1c,0x75,0xdf,0x6e,
    0x47,0xf1,0x1a,0x71,0x1d,0x29,0xc5,0x89,0x6f,0xb7,0x62,0x0e,0xaa,0x18,0xbe,0x1b,
    0xfc,0x56,0x3e,0x4b,0xc6,0xd2,0x79,0x20,0x9a,0xdb,0xc0,0xfe,0x78,0xcd,0x5a,0xf4,
    0x1f,0xdd,0xa8,0x33,0x88,0x07,0xc7,0x31,0xb1,0x12,0x10,0x59,0x27,0x80,0xec,0x5f,
    0x60,0x51,0x7f,0xa9,0x19,0xb5,0x4a,0x0d,0x2d,0xe5,0x7a,0x9f,0x93,0xc9,0x9c,0xef,
    0xa0,0xe0,0x3b,0x4d,0xae,0x2a,0xf5,0xb0,0xc8,0xeb,0xbb,0x3c,0x83,0x53,0x99,0x61,
    0x17,0x2b,0x04,0x7e,0xba,0x77,0xd6,0x26,0xe1,0x69,0x14,0x63,0x55,0x21,0x0c,0x7d,
];

const AES_RCON: [u8; 11] = [0x00, 0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1b, 0x36];

fn gmul(mut a: u8, mut b: u8) -> u8 {
    let mut p = 0u8;
    for _ in 0..8 {
        if (b & 1) != 0 {
            p ^= a;
        }
        let hi = a & 0x80;
        a <<= 1;
        if hi != 0 {
            a ^= 0x1b;
        }
        b >>= 1;
    }
    p
}

fn aes128_expand_key(key: &[u8; 16]) -> [[u8; 16]; 11] {
    let mut w = [0u8; 176];
    w[..16].copy_from_slice(key);
    for i in 4..44 {
        let mut t = [w[(i - 1) * 4], w[(i - 1) * 4 + 1], w[(i - 1) * 4 + 2], w[(i - 1) * 4 + 3]];
        if i % 4 == 0 {
            t = [AES_SBOX[t[1] as usize] ^ AES_RCON[i / 4], AES_SBOX[t[2] as usize], AES_SBOX[t[3] as usize], AES_SBOX[t[0] as usize]];
        }
        for j in 0..4 {
            w[i * 4 + j] = w[(i - 4) * 4 + j] ^ t[j];
        }
    }
    let mut rk = [[0u8; 16]; 11];
    for r in 0..11 {
        rk[r].copy_from_slice(&w[r * 16..(r + 1) * 16]);
    }
    rk
}

fn aes128_decrypt_block(block: &[u8; 16], rk: &[[u8; 16]; 11]) -> [u8; 16] {
    let mut s = *block;
    for i in 0..16 { s[i] ^= rk[10][i]; }
    for r in (1..=9).rev() {
        // InvShiftRows
        let t = s;
        s[1] = t[13]; s[5] = t[1]; s[9] = t[5]; s[13] = t[9];
        s[2] = t[10]; s[6] = t[14]; s[10] = t[2]; s[14] = t[6];
        s[3] = t[7]; s[7] = t[11]; s[11] = t[15]; s[15] = t[3];
        // InvSubBytes
        for b in &mut s { *b = AES_INV_SBOX[*b as usize]; }
        // AddRoundKey
        for i in 0..16 { s[i] ^= rk[r][i]; }
        // InvMixColumns
        for c in 0..4 {
            let i = c * 4;
            let (a0, a1, a2, a3) = (s[i], s[i + 1], s[i + 2], s[i + 3]);
            s[i]     = gmul(a0, 14) ^ gmul(a1, 11) ^ gmul(a2, 13) ^ gmul(a3, 9);
            s[i + 1] = gmul(a0, 9)  ^ gmul(a1, 14) ^ gmul(a2, 11) ^ gmul(a3, 13);
            s[i + 2] = gmul(a0, 13) ^ gmul(a1, 9)  ^ gmul(a2, 14) ^ gmul(a3, 11);
            s[i + 3] = gmul(a0, 11) ^ gmul(a1, 13) ^ gmul(a2, 9)  ^ gmul(a3, 14);
        }
    }
    let t = s;
    s[1] = t[13]; s[5] = t[1]; s[9] = t[5]; s[13] = t[9];
    s[2] = t[10]; s[6] = t[14]; s[10] = t[2]; s[14] = t[6];
    s[3] = t[7]; s[7] = t[11]; s[11] = t[15]; s[15] = t[3];
    for b in &mut s { *b = AES_INV_SBOX[*b as usize]; }
    for i in 0..16 { s[i] ^= rk[0][i]; }
    s
}

fn aes128_cbc_decrypt(data: &[u8], key: &[u8; 16], iv: &[u8; 16]) -> Result<Vec<u8>, String> {
    if data.is_empty() || data.len() % 16 != 0 {
        return Err("Некорректный размер зашифрованного HLS-сегмента".to_string());
    }
    let rk = aes128_expand_key(key);
    let mut out = Vec::with_capacity(data.len());
    let mut prev = *iv;
    for chunk in data.chunks_exact(16) {
        let mut blk = [0u8; 16];
        blk.copy_from_slice(chunk);
        let dec = aes128_decrypt_block(&blk, &rk);
        for i in 0..16 {
            out.push(dec[i] ^ prev[i]);
        }
        prev = blk;
    }
    // Strip PKCS7 padding
    if let Some(&pad) = out.last() {
        let p = pad as usize;
        if p >= 1 && p <= 16 && p <= out.len() && out[out.len() - p..].iter().all(|&b| b == pad) {
            out.truncate(out.len() - p);
        }
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn slugifies_cyrillic_and_latin() {
        assert_eq!(slugify_dub("AniLiberty / Оригинал"), "aniliberty-original");
        assert_eq!(slugify_dub("Студийная Банда"), "studiinaya-banda");
        assert_eq!(slugify_dub("   "), "dub");
    }

    #[test]
    fn decodes_kodik_rot_base64_link() {
        let plain = "https://example.com/hls/720.m3u8";
        // Encode plain -> base64 -> rot13
        let mut b64 = String::new();
        let alphabet = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        for chunk in plain.as_bytes().chunks(3) {
            let b0 = chunk[0] as u32;
            let b1 = if chunk.len() > 1 { chunk[1] as u32 } else { 0 };
            let b2 = if chunk.len() > 2 { chunk[2] as u32 } else { 0 };
            let triple = (b0 << 16) | (b1 << 8) | b2;
            b64.push(alphabet[((triple >> 18) & 0x3F) as usize] as char);
            b64.push(alphabet[((triple >> 12) & 0x3F) as usize] as char);
            if chunk.len() > 1 { b64.push(alphabet[((triple >> 6) & 0x3F) as usize] as char); } else { b64.push('='); }
            if chunk.len() > 2 { b64.push(alphabet[(triple & 0x3F) as usize] as char); } else { b64.push('='); }
        }
        let rot13: String = b64
            .chars()
            .map(|c| {
                if c.is_ascii_lowercase() { ((c as u8 - b'a' + 13) % 26 + b'a') as char }
                else if c.is_ascii_uppercase() { ((c as u8 - b'A' + 13) % 26 + b'A') as char }
                else { c }
            })
            .collect();
        assert_eq!(decode_kodik_link(&rot13).as_deref(), Some(plain));
    }

    #[test]
    fn parses_kodik_episode_info_ignoring_css() {
        let html = r#"
        <html><head><style>
        .serial-series-box:hover select, .serial-translations-box select { color: #fff; }
        </style></head><body>
        <div class="serial-seasons-box"><select><option value="1" data-id="99" data-hash="bad">1 сезон</option></select></div>
        <div class="serial-series-box"><select>
          <option value="1" data-id="111" data-hash="h1">1 серия</option>
          <option value="2" data-id="222" data-hash="h2">2 серия</option>
        </select></div>
        </body></html>"#;
        assert_eq!(
            extract_kodik_episode_info(html, 2),
            Some(("222".to_string(), "h2".to_string()))
        );
    }

    #[test]
    fn decodes_kodik_url_params_ref_once() {
        let html = r#"var urlParams = '{"d":"kodik.ydns.eu","d_sign":"ds","pd":"kodikplayer.com","pd_sign":"ps","ref":"https%3A%2F%2Fkodik.ydns.eu%2F","ref_sign":"rs"}';"#;
        let p = extract_kodik_url_params(html).unwrap();
        assert_eq!(p.ref_val, "https://kodik.ydns.eu/");
        assert_eq!(p.bad_user, "false");
    }

    #[test]
    fn resolves_relative_hls_segment_without_dot_slash() {
        assert_eq!(
            resolve_relative_url("https://p14.solodcdn.com/s/m/abc/360.mp4:hls:manifest.m3u8", "./360.mp4:hls:seg-1-v1-a1.ts"),
            "https://p14.solodcdn.com/s/m/abc/360.mp4:hls:seg-1-v1-a1.ts"
        );
    }
}

pub fn percent_decode(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let (Some(h), Some(l)) = (hex_nibble(bytes[i + 1]), hex_nibble(bytes[i + 2])) {
                out.push((h << 4) | l);
                i += 3;
                continue;
            }
        }
        if bytes[i] == b'+' {
            out.push(b' ');
        } else {
            out.push(bytes[i]);
        }
        i += 1;
    }
    String::from_utf8_lossy(&out).to_string()
}

fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

pub fn build_offline_player_html() -> String {
    r#"<!DOCTYPE html>
<html lang="ru">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1"/>
<style>
*{box-sizing:border-box;margin:0;padding:0}
html,body{width:100%;height:100%;background:#080a0f;color:#e6eefc;font-family:-apple-system,Segoe UI,Roboto,sans-serif;overflow:hidden}
#wrap{position:relative;width:100%;height:100%;display:flex;align-items:center;justify-content:center;background:#000}
video{width:100%;height:100%;background:#000;outline:none;object-fit:contain}
#skipBtn{position:absolute;right:18px;bottom:62px;display:none;background:rgba(14,26,40,.92);color:#7ff0ff;border:1px solid #00e5ff;border-radius:8px;padding:8px 14px;font-size:13px;font-weight:600;cursor:pointer;z-index:20}
#skipBtn:hover{background:#12344d}
#resumeBadge{position:absolute;left:16px;top:14px;display:none;background:rgba(11,15,25,.85);color:#cbd5e1;border:1px solid rgba(0,229,255,.4);border-radius:6px;padding:4px 10px;font-size:12px;z-index:20;pointer-events:none}
#emptyMsg{position:absolute;inset:0;display:flex;align-items:center;justify-content:center;color:#94a3b8;font-size:14px;pointer-events:none}
</style>
</head>
<body>
<div id="wrap">
  <div id="emptyMsg">Выберите серию</div>
  <div id="resumeBadge"></div>
  <button id="skipBtn" type="button">Пропустить опенинг</button>
  <video id="vid" controls playsinline preload="metadata"></video>
</div>
<script>
(function(){
  let vid = document.getElementById('vid');
  const skipBtn = document.getElementById('skipBtn');
  const resumeBadge = document.getElementById('resumeBadge');
  const emptyMsg = document.getElementById('emptyMsg');
  try {
    const savedVol = parseFloat(localStorage.getItem('lainy_offline_vol'));
    vid.volume = Number.isFinite(savedVol) ? Math.min(1, Math.max(0.05, savedVol)) : 1.0;
  } catch (_) {
    vid.volume = 1.0;
  }
  vid.muted = false;
  vid.addEventListener('volumechange', () => {
    try {
      if (!vid.muted && vid.volume > 0) localStorage.setItem('lainy_offline_vol', String(vid.volume));
    } catch (_) {}
  });
  let curEp = 0;
  let curDub = '';
  let curAnimeId = 0;
  let opStart = null;
  let opStop = null;
  let autoSkipOp = false;
  let opSkippedThisEp = false;
  let pendingSeek = 0;
  let lastReportTs = 0;
  let watchedSent = false;

  function send(obj) {
    try {
      if (window.chrome && window.chrome.webview) {
        window.chrome.webview.postMessage(JSON.stringify(obj));
      } else if (window.ipc && window.ipc.postMessage) {
        window.ipc.postMessage(JSON.stringify(obj));
      }
    } catch (_) {}
  }

  function fmt(sec) {
    sec = Math.max(0, Math.floor(sec || 0));
    const m = Math.floor(sec / 60), s = sec % 60;
    return String(m).padStart(2,'0') + ':' + String(s).padStart(2,'0');
  }

  function report(kind, immediate) {
    if (!curEp) return;
    const t = Math.floor(vid.currentTime || 0);
    const d = Math.floor(vid.duration || 0);
    send({
      type: kind,
      episode: curEp,
      time: t,
      duration: Number.isFinite(d) ? d : 0,
      source: 'offline:' + curAnimeId + ':' + curDub,
      immediate: !!immediate
    });
  }

  function checkOp() {
    if (opStart === null || opStop === null) {
      skipBtn.style.display = 'none';
      return;
    }
    const t = vid.currentTime || 0;
    if (t >= opStart && t < opStop - 1) {
      if (autoSkipOp && !opSkippedThisEp) {
        opSkippedThisEp = true;
        vid.currentTime = opStop;
        skipBtn.style.display = 'none';
        return;
      }
      skipBtn.style.display = 'block';
    } else {
      skipBtn.style.display = 'none';
    }
  }

  skipBtn.addEventListener('click', () => {
    if (opStop !== null) {
      vid.currentTime = opStop;
      opSkippedThisEp = true;
      skipBtn.style.display = 'none';
    }
  });

  vid.addEventListener('loadedmetadata', () => {
    emptyMsg.style.display = 'none';
    if (pendingSeek > 2 && (!Number.isFinite(vid.duration) || pendingSeek < vid.duration - 5)) {
      vid.currentTime = pendingSeek;
      resumeBadge.textContent = '▶ ' + fmt(pendingSeek);
      resumeBadge.style.display = 'block';
      setTimeout(() => { resumeBadge.style.display = 'none'; }, 4000);
    }
    pendingSeek = 0;
  });

  vid.addEventListener('playing', () => {
    emptyMsg.style.display = 'none';
  });

  vid.addEventListener('error', () => {
    const code = vid.error ? vid.error.code : 0;
    emptyMsg.textContent = 'Не удалось воспроизвести файл (код ' + code + '). Попробуйте скачать серию заново.';
    emptyMsg.style.display = 'flex';
  });

  vid.addEventListener('timeupdate', () => {
    checkOp();
    const now = Date.now();
    if (vid.duration > 30 && (vid.currentTime / vid.duration) >= 0.90 && !watchedSent) {
      watchedSent = true;
      report('offline_watched', true);
    }
    if (now - lastReportTs >= 4000) {
      lastReportTs = now;
      report('offline_progress', false);
    }
  });

  vid.addEventListener('pause', () => report('offline_progress', true));
  vid.addEventListener('ended', () => {
    watchedSent = true;
    report('offline_ended', true);
  });

  vid.addEventListener('dblclick', () => {
    try {
      if (window.chrome && window.chrome.webview) window.chrome.webview.postMessage('toggle_fullscreen');
      else if (window.ipc && window.ipc.postMessage) window.ipc.postMessage('toggle_fullscreen');
    } catch (_) {}
  });

  window.__lainyOfflineLoad = function(cfg) {
    emptyMsg.style.display = 'none';
    curAnimeId = Number(cfg.animeId || 0);
    curDub = String(cfg.dubSlug || '');
    curEp = Number(cfg.episode || 0);
    opStart = (cfg.openingStart !== null && cfg.openingStart !== undefined) ? Number(cfg.openingStart) : null;
    opStop = (cfg.openingStop !== null && cfg.openingStop !== undefined) ? Number(cfg.openingStop) : null;
    autoSkipOp = !!cfg.autoSkipOp;
    opSkippedThisEp = false;
    watchedSent = false;
    pendingSeek = Number(cfg.startSec || 0);
    lastReportTs = 0;
    skipBtn.style.display = 'none';
    if (cfg.url) {
      vid.muted = false;
      vid.src = cfg.url;
      vid.load();
      if (cfg.autoplay !== false) {
        vid.play().catch(() => {});
      }
    }
  };

  window.__lainyOfflineSetFlags = function(flags) {
    if (flags && typeof flags.autoSkipOp === 'boolean') autoSkipOp = flags.autoSkipOp;
  };

  window.__lainyOfflineSeek = function(sec) {
    if (Number.isFinite(sec)) {
      vid.currentTime = Math.max(0, Math.min(Number.isFinite(vid.duration) ? vid.duration : sec, sec));
      report('offline_progress', true);
    }
  };

  window.__lainyOfflineSeekDelta = function(delta) {
    const target = Math.max(0, (vid.currentTime || 0) + Number(delta || 0));
    vid.currentTime = Number.isFinite(vid.duration) ? Math.min(vid.duration, target) : target;
    report('offline_progress', true);
  };

  window.__lainyOfflineSkipOp = function() {
    if (opStop !== null && (vid.currentTime || 0) < opStop) {
      vid.currentTime = opStop;
      opSkippedThisEp = true;
    } else {
      window.__lainyOfflineSeekDelta(85);
    }
    report('offline_progress', true);
  };

  window.__lainyOfflinePause = function() {
    try { vid.pause(); } catch (_) {}
  };

  window.__lainyFlushProgress = function(immediate) {
    report('offline_progress', immediate);
  };

  window.addEventListener('beforeunload', () => report('offline_progress', true));
  fetch('/offline-state').then(r => r.json()).then(cfg => {
    if (cfg && cfg.url) window.__lainyOfflineLoad(cfg);
  }).catch(() => {});
})();
</script>
</body>
</html>"#.to_string()
}
