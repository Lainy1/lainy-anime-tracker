use std::collections::{HashMap, HashSet};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::sync::{mpsc, Mutex, OnceLock};
use std::thread;
use std::time::{Duration, Instant};

use eframe::egui::ColorImage;
use serde::{Deserialize, Serialize};

use crate::models::{
    is_missing_poster_url, normalize_shikimori_url, normalize_shikimori_url_with_base,
    normalize_status, AnimeEpisode, AnimeName, AnimeRelease, AnimeSource, CalendarAnimeItem,
    Poster, RelatedAnime, ReleaseType, ShikimoriAnime, ShikimoriImage, WatchedEntry, BASE_URL,
    SHIKIMORI_BASE_URL, STATUS_DROPPED, STATUS_PLANNED, STATUS_WATCHED, STATUS_WATCHING,
};

const USER_AGENT: &str = concat!("LainyAnimeTracker/", env!("CARGO_PKG_VERSION"));
pub const SHIKIMORI_USER_AGENT: &str = concat!("LainyAnimeTracker/", env!("CARGO_PKG_VERSION"));
pub const SHIKIMORI_OAUTH_REDIRECT_URI: &str = "urn:ietf:wg:oauth:2.0:oob";
const SHIKIMORI_CONNECT_TIMEOUT_SECS: u64 = 8;
const SHIKIMORI_READ_TIMEOUT_SECS: u64 = 20;
const SHIKIMORI_PROXY_COOLDOWN_SECS: u64 = 600;
const CATALOG_GENRES_CACHE_FILE: &str = "shikimori_genres_cache.json";
const SEARCH_PROXY_URL: &str = "https://functions.yandexcloud.net/d4evspshn7e16uffl7tp";
const ANILIBRIA_V3_BASE_URL: &str = "https://api.anilibria.tv";
const ANILIBRIA_MEDIA_BASE_URL: &str = "https://anilibria.tv";
#[allow(dead_code)]
pub const KODIK_WIDGET_HOST: &str = "kodik.ydns.eu";
pub const KODIK_WIDGET_BASE_URL: &str = "https://kodik.ydns.eu";
pub const SHIKIMORI_TIMEOUT_MSG: &str = "Не удалось подключиться к Shikimori (таймаут сети / ошибка DNS на shikimori.io и резервном прокси). Проверьте интернет или включите VPN/обход блокировок";
pub const SHIKIMORI_RATE_LIMIT_MSG: &str = "Shikimori вернул HTTP 429 Too Many Requests (превышен лимит запросов). Подождите пару секунд и повторите поиск";

#[derive(Debug, Clone)]
pub struct SearchReleasesResult {
    pub items: Vec<AnimeRelease>,
    pub warning: Option<String>,
    pub has_more: bool,
    pub page: u32,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CatalogSeason {
    Winter,
    Spring,
    Summer,
    Autumn,
}

impl CatalogSeason {
    pub const ALL: [CatalogSeason; 4] = [
        CatalogSeason::Winter,
        CatalogSeason::Spring,
        CatalogSeason::Summer,
        CatalogSeason::Autumn,
    ];

    pub fn aniliberty_code(self) -> &'static str {
        match self {
            CatalogSeason::Winter => "winter",
            CatalogSeason::Spring => "spring",
            CatalogSeason::Summer => "summer",
            CatalogSeason::Autumn => "autumn",
        }
    }

    pub fn shikimori_code(self) -> &'static str {
        match self {
            CatalogSeason::Winter => "winter",
            CatalogSeason::Spring => "spring",
            CatalogSeason::Summer => "summer",
            CatalogSeason::Autumn => "fall",
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            CatalogSeason::Winter => crate::i18n::tr("Зима", "Winter"),
            CatalogSeason::Spring => crate::i18n::tr("Весна", "Spring"),
            CatalogSeason::Summer => crate::i18n::tr("Лето", "Summer"),
            CatalogSeason::Autumn => crate::i18n::tr("Осень", "Autumn"),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CatalogKind {
    Tv,
    Movie,
    Ova,
    Ona,
    Special,
}

impl CatalogKind {
    pub const ALL: [CatalogKind; 5] = [
        CatalogKind::Tv,
        CatalogKind::Movie,
        CatalogKind::Ova,
        CatalogKind::Ona,
        CatalogKind::Special,
    ];

    pub fn aniliberty_code(self) -> &'static str {
        match self {
            CatalogKind::Tv => "TV",
            CatalogKind::Movie => "MOVIE",
            CatalogKind::Ova => "OVA",
            CatalogKind::Ona => "ONA",
            CatalogKind::Special => "SPECIAL",
        }
    }

    pub fn shikimori_code(self) -> &'static str {
        match self {
            CatalogKind::Tv => "tv",
            CatalogKind::Movie => "movie",
            CatalogKind::Ova => "ova",
            CatalogKind::Ona => "ona",
            CatalogKind::Special => "special",
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            CatalogKind::Tv => "TV",
            CatalogKind::Movie => crate::i18n::tr("Фильм", "Movie"),
            CatalogKind::Ova => "OVA",
            CatalogKind::Ona => "ONA",
            CatalogKind::Special => crate::i18n::tr("Спешл", "Special"),
        }
    }

    pub fn matches_type_label(self, raw: &str) -> bool {
        let low = raw.trim().to_lowercase();
        if low.is_empty() {
            return false;
        }
        match self {
            CatalogKind::Tv => low == "tv" || low == "тв" || low.starts_with("tv ") || low.starts_with("тв"),
            CatalogKind::Movie => low.contains("movie") || low.contains("фильм") || low.contains("полнометр"),
            CatalogKind::Ova => low.contains("ova"),
            CatalogKind::Ona => low.contains("ona") || low.contains("web"),
            CatalogKind::Special => low.contains("special") || low.contains("спешл") || low.contains("спэшл"),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CatalogStatus {
    Ongoing,
    Released,
}

impl CatalogStatus {
    pub const ALL: [CatalogStatus; 2] = [CatalogStatus::Ongoing, CatalogStatus::Released];

    pub fn aniliberty_code(self) -> &'static str {
        match self {
            CatalogStatus::Ongoing => "IS_ONGOING",
            CatalogStatus::Released => "IS_NOT_ONGOING",
        }
    }

    pub fn shikimori_code(self) -> &'static str {
        match self {
            CatalogStatus::Ongoing => "ongoing",
            CatalogStatus::Released => "released",
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            CatalogStatus::Ongoing => crate::i18n::tr("Онгоинг", "Ongoing"),
            CatalogStatus::Released => crate::i18n::tr("Завершён", "Released"),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum CatalogSort {
    #[default]
    Popularity,
    Updated,
    Rating,
}

impl CatalogSort {
    pub const ALL: [CatalogSort; 3] = [
        CatalogSort::Popularity,
        CatalogSort::Updated,
        CatalogSort::Rating,
    ];

    pub fn aniliberty_code(self) -> &'static str {
        match self {
            CatalogSort::Popularity => "RATING_DESC",
            CatalogSort::Updated => "FRESH_AT_DESC",
            CatalogSort::Rating => "RATING_DESC",
        }
    }

    pub fn shikimori_code(self) -> &'static str {
        match self {
            CatalogSort::Popularity => "popularity",
            CatalogSort::Updated => "aired_on",
            CatalogSort::Rating => "ranked",
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            CatalogSort::Popularity => crate::i18n::tr("По популярности", "By popularity"),
            CatalogSort::Updated => crate::i18n::tr("По новизне", "Newest"),
            CatalogSort::Rating => crate::i18n::tr("По рейтингу", "By rating"),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CatalogFilters {
    pub query: String,
    pub genres: Vec<CatalogGenre>,
    pub year_from: Option<u32>,
    pub year_to: Option<u32>,
    pub season: Option<CatalogSeason>,
    pub kind: Option<CatalogKind>,
    pub status: Option<CatalogStatus>,
    pub sort: CatalogSort,
    pub page: u32,
}

impl Default for CatalogFilters {
    fn default() -> Self {
        Self {
            query: String::new(),
            genres: Vec::new(),
            year_from: None,
            year_to: None,
            season: None,
            kind: None,
            status: None,
            sort: CatalogSort::Popularity,
            page: 1,
        }
    }
}

impl CatalogFilters {
    pub fn active_filter_count(&self) -> usize {
        self.genres.len()
            + usize::from(self.year_from.is_some() || self.year_to.is_some())
            + usize::from(self.season.is_some())
            + usize::from(self.kind.is_some())
            + usize::from(self.status.is_some())
            + usize::from(self.sort != CatalogSort::Popularity)
    }

    pub fn has_active_filters(&self) -> bool {
        self.active_filter_count() > 0
    }

    pub fn year_label(&self) -> Option<String> {
        match (self.year_from, self.year_to) {
            (Some(a), Some(b)) if a == b => Some(a.to_string()),
            (Some(a), Some(b)) => Some(format!("{a}–{b}")),
            (Some(a), None) => Some(format!("{a}+")),
            (None, Some(b)) => Some(format!("≤ {b}")),
            (None, None) => None,
        }
    }

    pub fn clear_filters(&mut self) {
        self.genres.clear();
        self.year_from = None;
        self.year_to = None;
        self.season = None;
        self.kind = None;
        self.status = None;
        self.sort = CatalogSort::Popularity;
        self.page = 1;
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CatalogGenre {
    pub id: u64,
    pub name_ru: String,
    pub name_en: String,
}

impl CatalogGenre {
    pub fn display_name(&self) -> &str {
        if crate::i18n::is_en() {
            if !self.name_en.trim().is_empty() {
                &self.name_en
            } else {
                &self.name_ru
            }
        } else if !self.name_ru.trim().is_empty() {
            &self.name_ru
        } else {
            &self.name_en
        }
    }
}

pub fn fallback_catalog_genres() -> Vec<CatalogGenre> {
    const ITEMS: &[(u64, &str, &str)] = &[
        (1, "Экшен", "Action"),
        (2, "Приключения", "Adventure"),
        (4, "Комедия", "Comedy"),
        (7, "Детектив", "Mystery"),
        (8, "Драма", "Drama"),
        (9, "Этти", "Ecchi"),
        (10, "Фэнтези", "Fantasy"),
        (13, "Исторический", "Historical"),
        (14, "Ужасы", "Horror"),
        (17, "Боевые искусства", "Martial Arts"),
        (18, "Меха", "Mecha"),
        (19, "Музыка", "Music"),
        (22, "Романтика", "Romance"),
        (23, "Школа", "School"),
        (24, "Фантастика", "Sci-Fi"),
        (25, "Сёдзё", "Shoujo"),
        (27, "Сёнен", "Shounen"),
        (30, "Спорт", "Sports"),
        (36, "Повседневность", "Slice of Life"),
        (37, "Сверхъестественное", "Supernatural"),
        (38, "Военное", "Military"),
        (40, "Психологическое", "Psychological"),
        (41, "Триллер", "Thriller"),
        (42, "Сэйнэн", "Seinen"),
        (62, "Исэкай", "Isekai"),
    ];
    let mut out: Vec<CatalogGenre> = ITEMS
        .iter()
        .map(|&(id, ru, en)| CatalogGenre {
            id,
            name_ru: ru.to_string(),
            name_en: en.to_string(),
        })
        .collect();
    out.sort_by(|a, b| a.name_ru.to_lowercase().cmp(&b.name_ru.to_lowercase()));
    out
}

static CATALOG_GENRES_CACHE: OnceLock<Mutex<Option<Vec<CatalogGenre>>>> = OnceLock::new();

fn genres_cache_path() -> PathBuf {
    crate::storage::data_dir().join(CATALOG_GENRES_CACHE_FILE)
}

fn ensure_ecchi_and_sort_genres(out: &mut Vec<CatalogGenre>) {
    let mut seen: HashSet<u64> = out.iter().map(|g| g.id).collect();
    if seen.insert(9) {
        out.push(CatalogGenre {
            id: 9,
            name_ru: "Этти".to_string(),
            name_en: "Ecchi".to_string(),
        });
    }
    out.sort_by(|a, b| a.name_ru.to_lowercase().cmp(&b.name_ru.to_lowercase()));
}

fn load_catalog_genres_from_path(path: &Path) -> Option<Vec<CatalogGenre>> {
    let text = std::fs::read_to_string(path).ok()?;
    let mut list: Vec<CatalogGenre> = serde_json::from_str(&text).ok()?;
    list.retain(|g| {
        g.id != 0
            && !matches!(g.id, 12 | 49 | 539)
            && (!g.name_ru.trim().is_empty() || !g.name_en.trim().is_empty())
    });
    if list.is_empty() {
        return None;
    }
    ensure_ecchi_and_sort_genres(&mut list);
    Some(list)
}

fn save_catalog_genres_to_path(path: &Path, genres: &[CatalogGenre]) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)
            .map_err(|e| format!("Не удалось создать папку кеша жанров: {e}"))?;
    }
    let json = serde_json::to_string_pretty(genres)
        .map_err(|e| format!("Не удалось сериализовать жанры: {e}"))?;
    let tmp = path.with_extension("json.tmp");
    std::fs::write(&tmp, json)
        .map_err(|e| format!("Не удалось записать временный файл жанров: {e}"))?;
    if path.exists() {
        let _ = std::fs::remove_file(path);
    }
    std::fs::rename(&tmp, path)
        .map_err(|e| format!("Не удалось сохранить кеш жанров: {e}"))?;
    Ok(())
}

pub fn load_cached_catalog_genres() -> Vec<CatalogGenre> {
    let cell = CATALOG_GENRES_CACHE.get_or_init(|| Mutex::new(None));
    if let Ok(guard) = cell.lock() {
        if let Some(ref cached) = *guard {
            if !cached.is_empty() {
                return cached.clone();
            }
        }
    }
    let path = genres_cache_path();
    if let Some(disk_list) = load_catalog_genres_from_path(&path) {
        if let Ok(mut guard) = cell.lock() {
            *guard = Some(disk_list.clone());
        }
        return disk_list;
    }
    fallback_catalog_genres()
}

#[allow(dead_code)]
pub fn fetch_catalog_genres() -> Vec<CatalogGenre> {
    fetch_catalog_genres_force(false)
}

pub fn fetch_catalog_genres_force(force_refresh: bool) -> Vec<CatalogGenre> {
    let cell = CATALOG_GENRES_CACHE.get_or_init(|| Mutex::new(None));
    if !force_refresh {
        if let Ok(guard) = cell.lock() {
            if let Some(ref cached) = *guard {
                if !cached.is_empty() {
                    return cached.clone();
                }
            }
        }
    }

    let parsed: Option<Vec<CatalogGenre>> = get_shikimori_json("/api/genres")
        .ok()
        .and_then(|(body, _)| serde_json::from_str::<Vec<serde_json::Value>>(&body).ok())
        .map(|arr| {
            let mut seen = HashSet::new();
            let mut out = Vec::new();
            for item in arr {
                let id = item.get("id").and_then(|v| v.as_u64()).unwrap_or(0);
                if id == 0 || matches!(id, 12 | 49 | 539) {
                    continue;
                }
                let entry_type = item
                    .get("entry_type")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .trim()
                    .to_lowercase();
                let kind = item
                    .get("kind")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .trim()
                    .to_lowercase();
                if entry_type == "manga" || kind == "manga" {
                    continue;
                }
                let name_en = item
                    .get("name")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .trim()
                    .to_string();
                let name_ru = item
                    .get("russian")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .trim()
                    .to_string();
                if name_ru.is_empty() && name_en.is_empty() {
                    continue;
                }
                if seen.insert(id) {
                    out.push(CatalogGenre {
                        id,
                        name_ru: if name_ru.is_empty() {
                            name_en.clone()
                        } else {
                            name_ru
                        },
                        name_en: if name_en.is_empty() {
                            item.get("russian")
                                .and_then(|v| v.as_str())
                                .unwrap_or("")
                                .trim()
                                .to_string()
                        } else {
                            name_en
                        },
                    });
                }
            }
            ensure_ecchi_and_sort_genres(&mut out);
            out
        })
        .filter(|list| !list.is_empty());

    if let Some(list) = parsed {
        if let Ok(mut guard) = cell.lock() {
            *guard = Some(list.clone());
        }
        let path = genres_cache_path();
        if let Err(err) = save_catalog_genres_to_path(&path, &list) {
            crate::debug_log(&format!("[ShikimoriSearch] genres cache save failed: {err}"));
        }
        list
    } else {
        load_cached_catalog_genres()
    }
}

fn normalize_genre_key(raw: &str) -> String {
    let base = raw.trim().to_lowercase().replace('ё', "е");
    match base.as_str() {
        "экшн" | "экшен" | "action" => "action".to_string(),
        "приключения" | "adventure" => "adventure".to_string(),
        "комедия" | "comedy" => "comedy".to_string(),
        "детектив" | "mystery" => "mystery".to_string(),
        "драма" | "drama" => "drama".to_string(),
        "фэнтези" | "фентези" | "fantasy" => "fantasy".to_string(),
        "исторический" | "история" | "historical" => "historical".to_string(),
        "ужасы" | "horror" => "horror".to_string(),
        "боевые искусства" | "martial arts" => "martial arts".to_string(),
        "меха" | "mecha" => "mecha".to_string(),
        "музыка" | "music" => "music".to_string(),
        "романтика" | "romance" => "romance".to_string(),
        "школа" | "school" => "school".to_string(),
        "фантастика" | "научная фантастика" | "sci-fi" | "scifi" => "sci-fi".to_string(),
        "седзе" | "седзё" | "сёдзе" | "shoujo" => "shoujo".to_string(),
        "сенен" | "сёнен" | "сёнэн" | "сенэн" | "shounen" => "shounen".to_string(),
        "спорт" | "sports" => "sports".to_string(),
        "повседневность" | "slice of life" => "slice of life".to_string(),
        "сверхъестественное" | "supernatural" => "supernatural".to_string(),
        "военное" | "military" => "military".to_string(),
        "психологическое" | "психология" | "psychological" => "psychological".to_string(),
        "триллер" | "thriller" => "thriller".to_string(),
        "сэйнэн" | "сейнен" | "сэйнен" | "seinen" => "seinen".to_string(),
        "исэкай" | "исекай" | "isekai" => "isekai".to_string(),
        "этти" | "ecchi" | "etchi" => "ecchi".to_string(),
        _ => base,
    }
}

pub fn filters_include_ecchi(filters: &CatalogFilters) -> bool {
    filters.genres.iter().any(|g| {
        g.id == 9
            || normalize_genre_key(&g.name_ru) == "ecchi"
            || normalize_genre_key(&g.name_en) == "ecchi"
    })
}

pub fn genre_matches_item(item_genres: &[String], selected: &[CatalogGenre]) -> bool {
    if selected.is_empty() {
        return true;
    }
    if item_genres.is_empty() {
        return false;
    }
    let normalized_item: HashSet<String> = item_genres
        .iter()
        .map(|g| normalize_genre_key(g))
        .filter(|g| !g.is_empty())
        .collect();
    selected.iter().all(|sel| {
        let ru = normalize_genre_key(&sel.name_ru);
        let en = normalize_genre_key(&sel.name_en);
        normalized_item.contains(&ru) || normalized_item.contains(&en)
    })
}

#[allow(dead_code)]
#[derive(Debug, Clone)]
pub struct FetchedMetadata {
    pub shikimori_id: Option<u64>,
    pub title: Option<String>,
    pub english_title: Option<String>,
    pub poster_url: Option<String>,
    pub thumb_url: Option<String>,
    pub description: Option<String>,
    pub episodes_total: Option<u32>,
    pub episodes_aired: Option<u32>,
    pub year: Option<u32>,
    pub genres: Vec<String>,
    pub release_type: Option<String>,
    pub age_rating: Option<String>,
    pub trailer_url: Option<String>,
    pub trailer_watch_url: Option<String>,
}

#[derive(Deserialize, Default)]
struct ShikimoriGenre {
    #[serde(default)]
    name: Option<String>,
    #[serde(default)]
    russian: Option<String>,
}

#[derive(Deserialize, Default)]
struct ShikimoriVideo {
    #[serde(default)]
    url: Option<String>,
    #[serde(default)]
    player_url: Option<String>,
    #[serde(default)]
    kind: Option<String>,
    #[serde(default)]
    hosting: Option<String>,
}

#[allow(dead_code)]
#[derive(Deserialize)]
struct ShikimoriDetail {
    #[serde(default)]
    name: Option<String>,
    #[serde(default)]
    russian: Option<String>,
    #[serde(default)]
    english: Vec<Option<String>>,
    #[serde(default)]
    synonyms: Vec<Option<String>>,
    #[serde(default)]
    japanese: Vec<Option<String>>,
    #[serde(default)]
    franchise: Option<String>,
    #[serde(default)]
    status: Option<String>,
    #[serde(default)]
    description: Option<String>,
    #[serde(default)]
    description_html: Option<String>,
    #[serde(default)]
    image: Option<ShikimoriImage>,
    #[serde(default)]
    kind: Option<String>,
    #[serde(default)]
    aired_on: Option<String>,
    #[serde(default)]
    episodes: Option<u32>,
    #[serde(default)]
    episodes_aired: Option<u32>,
    #[serde(default)]
    genres: Vec<ShikimoriGenre>,
    #[serde(default)]
    videos: Vec<ShikimoriVideo>,
}

#[derive(Deserialize)]
struct AniLibertyReleaseDetail {
    #[serde(default)]
    episodes: Vec<AnimeEpisode>,
    #[serde(default)]
    episodes_total: Option<u32>,
}

fn agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .redirects(5)
        .timeout_connect(Duration::from_secs(SHIKIMORI_CONNECT_TIMEOUT_SECS))
        .timeout_read(Duration::from_secs(SHIKIMORI_READ_TIMEOUT_SECS))
        .user_agent(USER_AGENT)
        .build()
}

fn shikimori_agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .redirects(5)
        .timeout_connect(Duration::from_secs(SHIKIMORI_CONNECT_TIMEOUT_SECS))
        .timeout_read(Duration::from_secs(SHIKIMORI_READ_TIMEOUT_SECS))
        .user_agent(SHIKIMORI_USER_AGENT)
        .build()
}

#[derive(Debug, Default)]
pub struct ShikimoriRouteState {
    prefer_proxy_until: Option<Instant>,
    bg_probe_in_flight: bool,
}

impl ShikimoriRouteState {
    pub fn should_prefer_proxy(&self, now: Instant) -> bool {
        self.prefer_proxy_until.map(|until| now < until).unwrap_or(false)
    }

    pub fn cooldown_expired(&self, now: Instant) -> bool {
        self.prefer_proxy_until.map(|until| now >= until).unwrap_or(false)
    }

    pub fn mark_direct_failed(&mut self, now: Instant, cooldown: Duration) {
        self.prefer_proxy_until = Some(now + cooldown);
        self.bg_probe_in_flight = false;
    }

    pub fn mark_direct_succeeded(&mut self) {
        self.prefer_proxy_until = None;
        self.bg_probe_in_flight = false;
    }

    pub fn mark_proxy_failed(&mut self) {
        // Emergency direct fallback will call mark_direct_succeeded() if it works.
    }

    pub fn try_begin_bg_probe(&mut self, now: Instant) -> bool {
        if self.cooldown_expired(now) && !self.bg_probe_in_flight {
            self.bg_probe_in_flight = true;
            true
        } else {
            false
        }
    }

    pub fn finish_bg_probe(&mut self, direct_ok: bool, now: Instant, cooldown: Duration) {
        self.bg_probe_in_flight = false;
        if direct_ok {
            self.prefer_proxy_until = None;
        } else {
            self.prefer_proxy_until = Some(now + cooldown);
        }
    }
}

static SHIKIMORI_ROUTE_STATE: OnceLock<Mutex<ShikimoriRouteState>> = OnceLock::new();

fn shikimori_route_state() -> &'static Mutex<ShikimoriRouteState> {
    SHIKIMORI_ROUTE_STATE.get_or_init(|| Mutex::new(ShikimoriRouteState::default()))
}

struct ShikimoriHttpErr {
    status: Option<u16>,
    retry_after_secs: Option<u64>,
    message: String,
    is_transport: bool,
    latency_ms: u128,
}

fn percent_encode(input: &str) -> String {
    let mut out = String::with_capacity(input.len() * 3);
    for &b in input.as_bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char);
            }
            b' ' => out.push_str("%20"),
            _ => {
                out.push('%');
                out.push_str(&format!("{b:02X}"));
            }
        }
    }
    out
}

fn get_json_text(url: &str) -> Result<String, String> {
    let resp = agent()
        .get(url)
        .set("Accept", "application/json")
        .call()
        .map_err(|e| format!("Ошибка сети: {e}"))?;

    let mut body = String::new();
    resp.into_reader()
        .take(4 * 1024 * 1024)
        .read_to_string(&mut body)
        .map_err(|e| format!("Ошибка чтения ответа: {e}"))?;
    Ok(body)
}

pub fn validate_shikimori_json_body(body: &str) -> Result<(), String> {
    let trimmed = body.trim();
    if trimmed.is_empty() {
        return Err("Пустой ответ от Shikimori".to_string());
    }
    if !trimmed.starts_with('[') && !trimmed.starts_with('{') {
        return Err("Некорректный JSON от Shikimori".to_string());
    }
    let val: serde_json::Value = serde_json::from_str(trimmed)
        .map_err(|_| "Некорректный JSON от Shikimori".to_string())?;
    if let Some(obj) = val.as_object() {
        if obj.get("ok").and_then(|v| v.as_bool()) == Some(false) {
            let msg = obj
                .get("error")
                .and_then(|v| v.as_str())
                .unwrap_or("ошибка прокси");
            return Err(format!("Ошибка прокси Shikimori: {msg}"));
        }
    }
    Ok(())
}

fn get_shikimori_json_once(url: &str, force_fresh_conn: bool) -> Result<(String, u16, u128), ShikimoriHttpErr> {
    let started = Instant::now();
    let mut req = shikimori_agent()
        .get(url)
        .set("User-Agent", SHIKIMORI_USER_AGENT)
        .set("Accept", "application/json");
    if force_fresh_conn {
        req = req.set("Connection", "close");
    }
    match req.call() {
        Ok(resp) => {
            let status = resp.status();
            let latency_ms = started.elapsed().as_millis();
            if !(200..300).contains(&status) {
                let retry_after_secs = if status == 429 {
                    resp.header("Retry-After").and_then(|v| v.trim().parse::<u64>().ok())
                } else {
                    None
                };
                return Err(ShikimoriHttpErr {
                    status: Some(status),
                    retry_after_secs,
                    message: format!("HTTP {status}"),
                    is_transport: false,
                    latency_ms,
                });
            }
            let mut body = String::new();
            resp.into_reader()
                .take(8 * 1024 * 1024)
                .read_to_string(&mut body)
                .map_err(|e| ShikimoriHttpErr {
                    status: Some(status),
                    retry_after_secs: None,
                    message: format!("Ошибка чтения ответа: {e}"),
                    is_transport: true,
                    latency_ms: started.elapsed().as_millis(),
                })?;
            if let Err(err) = validate_shikimori_json_body(&body) {
                return Err(ShikimoriHttpErr {
                    status: Some(status),
                    retry_after_secs: None,
                    message: err,
                    is_transport: false,
                    latency_ms: started.elapsed().as_millis(),
                });
            }
            Ok((body, status, started.elapsed().as_millis()))
        }
        Err(ureq::Error::Status(code, resp)) => {
            let retry_after_secs = if code == 429 {
                resp.header("Retry-After").and_then(|v| v.trim().parse::<u64>().ok())
            } else {
                None
            };
            Err(ShikimoriHttpErr {
                status: Some(code),
                retry_after_secs,
                message: format!("HTTP {code}"),
                is_transport: false,
                latency_ms: started.elapsed().as_millis(),
            })
        }
        Err(ureq::Error::Transport(t)) => {
            let message = format!("Ошибка сети: {t}");
            Err(ShikimoriHttpErr {
                status: None,
                retry_after_secs: None,
                is_transport: true,
                message,
                latency_ms: started.elapsed().as_millis(),
            })
        }
    }
}

fn is_connection_or_timeout_error(err: &str) -> bool {
    let lower = err.to_lowercase();
    lower.contains("10060")
        || lower.contains("10054")
        || lower.contains("10053")
        || lower.contains("timed out")
        || lower.contains("timeout")
        || lower.contains("tls")
        || lower.contains("ssl")
        || lower.contains("handshake")
        || lower.contains("broken pipe")
        || lower.contains("unexpected eof")
        || lower.contains("connection")
        || lower.contains("ошибка сети")
        || lower.contains("dns")
        || lower.contains("connect")
        || lower.contains("eof")
        || lower.contains("reset")
}

fn build_shikimori_proxy_url(path_and_query: &str) -> String {
    let normalized = path_and_query.trim();
    let (raw_path, raw_query) = match normalized.split_once('?') {
        Some((p, q)) => (p, Some(q)),
        None => (normalized, None),
    };
    let trimmed_path = raw_path.trim_start_matches('/');
    let clean_path = trimmed_path
        .strip_prefix("api/")
        .unwrap_or(trimmed_path)
        .trim_start_matches('/');
    match raw_query {
        Some(q) if !q.is_empty() => {
            format!("{SEARCH_PROXY_URL}?route=api/shikimori-proxy&path={clean_path}&{q}")
        }
        _ => format!("{SEARCH_PROXY_URL}?route=api/shikimori-proxy&path={clean_path}"),
    }
}

pub fn should_fallback_to_shikimori_proxy(err: &str) -> bool {
    err.starts_with("HTTP ")
        || err.contains("Пустой ответ")
        || err.contains("Некорректный JSON")
        || err.contains("Ошибка прокси")
        || err.contains("Ошибка чтения")
        || is_connection_or_timeout_error(err)
}

fn is_retryable_shikimori_error(err: &str) -> bool {
    err.contains("HTTP 429")
        || err.contains("HTTP 5")
        || err.contains("Пустой ответ")
        || err.contains("Некорректный JSON")
        || err.contains("Ошибка чтения")
        || is_connection_or_timeout_error(err)
}

fn format_shikimori_failure(direct_err: Option<&ShikimoriHttpErr>, proxy_err: Option<&ShikimoriHttpErr>) -> String {
    let d_msg = direct_err.map(|e| e.message.as_str()).unwrap_or("");
    let p_msg = proxy_err.map(|e| e.message.as_str()).unwrap_or("");
    let d_is_429 = direct_err.and_then(|e| e.status) == Some(429) || d_msg.contains("HTTP 429");
    let p_is_429 = proxy_err.and_then(|e| e.status) == Some(429) || p_msg.contains("HTTP 429");
    if p_is_429 || (d_is_429 && !p_msg.starts_with("HTTP ")) {
        SHIKIMORI_RATE_LIMIT_MSG.to_string()
    } else if (d_msg.is_empty() || is_connection_or_timeout_error(d_msg))
        && (p_msg.is_empty() || is_connection_or_timeout_error(p_msg) || !p_msg.starts_with("HTTP "))
    {
        SHIKIMORI_TIMEOUT_MSG.to_string()
    } else if p_msg.starts_with("HTTP ") {
        format!("Ошибка Shikimori: {p_msg}")
    } else if d_msg.starts_with("HTTP ") {
        format!("Ошибка Shikimori: {d_msg}")
    } else {
        SHIKIMORI_TIMEOUT_MSG.to_string()
    }
}

fn maybe_spawn_direct_probe() {
    thread::spawn(|| {
        let probe_url = format!("{SHIKIMORI_BASE_URL}/api/animes?limit=1");
        let res = get_shikimori_json_once(&probe_url, true);
        let ok = res.is_ok();
        match &res {
            Ok((_, status, ms)) => {
                crate::debug_log(&format!(
                    "[ShikimoriSearch] route=direct bg_probe=OK status={status} latency_ms={ms}"
                ));
            }
            Err(err) => {
                crate::debug_log(&format!(
                    "[ShikimoriSearch] route=direct bg_probe=FAIL status={:?} latency_ms={} err={}",
                    err.status, err.latency_ms, err.message
                ));
            }
        }
        if let Ok(mut st) = shikimori_route_state().lock() {
            st.finish_bg_probe(
                ok,
                Instant::now(),
                Duration::from_secs(SHIKIMORI_PROXY_COOLDOWN_SECS),
            );
        }
    });
}

fn execute_proxy_with_retry(proxy_url: &str, normalized_path: &str, reason: &str) -> Result<String, ShikimoriHttpErr> {
    match get_shikimori_json_once(proxy_url, false) {
        Ok((body, status, ms)) => {
            crate::debug_log(&format!(
                "[ShikimoriSearch] route=proxy status={status} latency_ms={ms} path={normalized_path} reason={reason}"
            ));
            Ok(body)
        }
        Err(err) => {
            let short_429 = err.status == Some(429) && err.retry_after_secs.is_some_and(|s| s <= 2);
            let should_retry = short_429 || err.is_transport || is_retryable_shikimori_error(&err.message);
            if !should_retry {
                crate::debug_log(&format!(
                    "[ShikimoriSearch] route=proxy FAILED status={:?} latency_ms={} path={normalized_path} reason={reason} err={}",
                    err.status, err.latency_ms, err.message
                ));
                return Err(err);
            }
            let wait_ms = if short_429 {
                (err.retry_after_secs.unwrap_or(1).max(1) * 1000).min(2000)
            } else {
                550
            };
            crate::debug_log(&format!(
                "[ShikimoriSearch] route=proxy retry_in_ms={wait_ms} fresh_conn=true status={:?} latency_ms={} path={normalized_path} err={}",
                err.status, err.latency_ms, err.message
            ));
            thread::sleep(Duration::from_millis(wait_ms));
            match get_shikimori_json_once(proxy_url, true) {
                Ok((body, status, ms)) => {
                    crate::debug_log(&format!(
                        "[ShikimoriSearch] route=proxy retry=OK status={status} latency_ms={ms} path={normalized_path}"
                    ));
                    Ok(body)
                }
                Err(retry_err) => {
                    crate::debug_log(&format!(
                        "[ShikimoriSearch] route=proxy retry=FAIL status={:?} latency_ms={} path={normalized_path} err={}",
                        retry_err.status, retry_err.latency_ms, retry_err.message
                    ));
                    Err(retry_err)
                }
            }
        }
    }
}

/// Единая функция HTTP-запросов к API Shikimori (поиск, детали, импорт, связи, календарь):
/// - Домен: https://shikimori.io
/// - User-Agent: LainyAnimeTracker/<version>, Accept: application/json (без Origin и Referer)
/// - Раздельные таймауты для слабых сетей и VPN: connect 8s, read 20s
/// - Адаптивная память маршрута (10 мин cooldown на резервный прокси Яндекс Облака)
/// - Один чистый ретрай с Connection: close при сетевых/TLS сбоях и уважение Retry-After <= 2s
pub fn get_shikimori_json(path_and_query: &str) -> Result<(String, String), String> {
    let normalized_path = if path_and_query.starts_with('/') {
        path_and_query.to_string()
    } else {
        format!("/{path_and_query}")
    };
    let primary_url = format!("{SHIKIMORI_BASE_URL}{normalized_path}");
    let proxy_url = build_shikimori_proxy_url(&normalized_path);
    let cooldown = Duration::from_secs(SHIKIMORI_PROXY_COOLDOWN_SECS);
    let now = Instant::now();

    let (prefer_proxy, should_spawn_probe) = match shikimori_route_state().lock() {
        Ok(mut st) => {
            let prefer = st.should_prefer_proxy(now);
            let probe = st.try_begin_bg_probe(now);
            (prefer, probe)
        }
        Err(_) => (false, false),
    };

    if should_spawn_probe {
        crate::debug_log(&format!(
            "[ShikimoriSearch] route=proxy cooldown_expired=true spawning_direct_probe path={normalized_path}"
        ));
        maybe_spawn_direct_probe();
    }

    if prefer_proxy || should_spawn_probe {
        let reason = if should_spawn_probe { "cooldown_expired_probe" } else { "route_memory" };
        match execute_proxy_with_retry(&proxy_url, &normalized_path, reason) {
            Ok(body) => return Ok((body, SHIKIMORI_BASE_URL.to_string())),
            Err(proxy_err) => {
                if let Ok(mut st) = shikimori_route_state().lock() {
                    st.mark_proxy_failed();
                }
                crate::debug_log(&format!(
                    "[ShikimoriSearch] route=direct emergency_fallback=true path={normalized_path} proxy_err={}",
                    proxy_err.message
                ));
                match get_shikimori_json_once(&primary_url, true) {
                    Ok((body, status, ms)) => {
                        crate::debug_log(&format!(
                            "[ShikimoriSearch] route=direct emergency_fallback=OK status={status} latency_ms={ms} path={normalized_path}"
                        ));
                        if let Ok(mut st) = shikimori_route_state().lock() {
                            st.mark_direct_succeeded();
                        }
                        return Ok((body, SHIKIMORI_BASE_URL.to_string()));
                    }
                    Err(direct_err) => {
                        crate::debug_log(&format!(
                            "[ShikimoriSearch] FAILED path={normalized_path} route=proxy+emergency_direct proxy_err={} direct_err={}",
                            proxy_err.message, direct_err.message
                        ));
                        return Err(format_shikimori_failure(Some(&direct_err), Some(&proxy_err)));
                    }
                }
            }
        }
    }

    // Direct preferred
    match get_shikimori_json_once(&primary_url, false) {
        Ok((body, status, ms)) => {
            crate::debug_log(&format!(
                "[ShikimoriSearch] route=direct status={status} latency_ms={ms} path={normalized_path}"
            ));
            if let Ok(mut st) = shikimori_route_state().lock() {
                st.mark_direct_succeeded();
            }
            Ok((body, SHIKIMORI_BASE_URL.to_string()))
        }
        Err(first_err) => {
            crate::debug_log(&format!(
                "[ShikimoriSearch] route=direct failed status={:?} latency_ms={} path={normalized_path} err={}",
                first_err.status, first_err.latency_ms, first_err.message
            ));
            if !should_fallback_to_shikimori_proxy(&first_err.message) {
                return Err(first_err.message);
            }

            let mut latest_direct_err = first_err;
            let short_429 = latest_direct_err.status == Some(429)
                && latest_direct_err.retry_after_secs.is_some_and(|s| s <= 2);
            let retry_direct = short_429
                || latest_direct_err.is_transport
                || is_connection_or_timeout_error(&latest_direct_err.message);

            if retry_direct {
                let wait_ms = if short_429 {
                    (latest_direct_err.retry_after_secs.unwrap_or(1).max(1) * 1000).min(2000)
                } else {
                    250
                };
                crate::debug_log(&format!(
                    "[ShikimoriSearch] route=direct retry_in_ms={wait_ms} fresh_conn=true path={normalized_path}"
                ));
                thread::sleep(Duration::from_millis(wait_ms));
                match get_shikimori_json_once(&primary_url, true) {
                    Ok((body, status, ms)) => {
                        crate::debug_log(&format!(
                            "[ShikimoriSearch] route=direct retry=OK status={status} latency_ms={ms} path={normalized_path}"
                        ));
                        if let Ok(mut st) = shikimori_route_state().lock() {
                            st.mark_direct_succeeded();
                        }
                        return Ok((body, SHIKIMORI_BASE_URL.to_string()));
                    }
                    Err(retry_err) => {
                        crate::debug_log(&format!(
                            "[ShikimoriSearch] route=direct retry=FAIL status={:?} latency_ms={} path={normalized_path} err={}",
                            retry_err.status, retry_err.latency_ms, retry_err.message
                        ));
                        latest_direct_err = retry_err;
                    }
                }
            }

            if let Ok(mut st) = shikimori_route_state().lock() {
                st.mark_direct_failed(Instant::now(), cooldown);
            }
            let fallback_reason = format!("direct_failed:{}", latest_direct_err.message);
            match execute_proxy_with_retry(&proxy_url, &normalized_path, &fallback_reason) {
                Ok(body) => Ok((body, SHIKIMORI_BASE_URL.to_string())),
                Err(proxy_err) => {
                    crate::debug_log(&format!(
                        "[ShikimoriSearch] FAILED path={normalized_path} proxy_used=true direct_err={} proxy_err={}",
                        latest_direct_err.message, proxy_err.message
                    ));
                    Err(format_shikimori_failure(Some(&latest_direct_err), Some(&proxy_err)))
                }
            }
        }
    }
}

fn normalize_anilibria_media_url(path: &str) -> String {
    let trimmed = path.trim();
    if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
        trimmed.to_string()
    } else if trimmed.starts_with('/') {
        format!("{ANILIBRIA_MEDIA_BASE_URL}{trimmed}")
    } else {
        format!("{ANILIBRIA_MEDIA_BASE_URL}/{trimmed}")
    }
}

fn parse_aniliberty_or_v3_json(body: &str) -> Result<Vec<AnimeRelease>, String> {
    let trimmed = body.trim();
    if trimmed.starts_with('[') {
        let mut items = serde_json::from_str::<Vec<AnimeRelease>>(trimmed)
            .map_err(|e| format!("Ошибка разбора JSON AniLiberty: {e}"))?;
        items.truncate(15);
        return Ok(items);
    }

    let val = serde_json::from_str::<serde_json::Value>(trimmed)
        .map_err(|e| format!("Ошибка разбора JSON AniLiberty/v3: {e}"))?;
    let list = val
        .get("list")
        .and_then(|v| v.as_array())
        .ok_or_else(|| "Неожиданный формат ответа AniLibria v3".to_string())?;

    let mut out = Vec::with_capacity(list.len().min(15));
    for item in list.iter().take(15) {
        let id = item.get("id").and_then(|v| v.as_u64()).unwrap_or(0);
        let names = item.get("names");
        let ru = names
            .and_then(|n| n.get("ru"))
            .and_then(|v| v.as_str())
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty());
        let en = names
            .and_then(|n| n.get("en"))
            .and_then(|v| v.as_str())
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty());
        let alt = names
            .and_then(|n| n.get("alternative"))
            .and_then(|v| v.as_str())
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty());
        let main = ru.or_else(|| en.clone()).unwrap_or_default();
        if main.is_empty() {
            continue;
        }

        let type_obj = item.get("type");
        let type_str = type_obj
            .and_then(|t| t.get("string").or_else(|| t.get("full_string")))
            .and_then(|v| v.as_str())
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty());
        let episodes_total = type_obj
            .and_then(|t| t.get("episodes"))
            .and_then(|v| v.as_u64())
            .map(|v| v as u32)
            .filter(|&v| v > 0);
        let year = item
            .get("season")
            .and_then(|s| s.get("year"))
            .and_then(|v| v.as_u64())
            .map(|v| v as u32);
        let description = item
            .get("description")
            .and_then(|v| v.as_str())
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty());

        let posters = item.get("posters");
        let orig = posters
            .and_then(|p| p.get("original"))
            .and_then(|o| o.get("url"))
            .and_then(|v| v.as_str())
            .filter(|s| !s.trim().is_empty())
            .map(normalize_anilibria_media_url);
        let med = posters
            .and_then(|p| p.get("medium"))
            .and_then(|o| o.get("url"))
            .and_then(|v| v.as_str())
            .filter(|s| !s.trim().is_empty())
            .map(normalize_anilibria_media_url);
        let small = posters
            .and_then(|p| p.get("small"))
            .and_then(|o| o.get("url"))
            .and_then(|v| v.as_str())
            .filter(|s| !s.trim().is_empty())
            .map(normalize_anilibria_media_url);

        let poster = if orig.is_some() || med.is_some() || small.is_some() {
            Some(Poster {
                src: orig.or_else(|| med.clone()),
                preview: med.or_else(|| small.clone()),
                thumbnail: small,
            })
        } else {
            None
        };

        let genres = item
            .get("genres")
            .and_then(|v| v.as_array())
            .map(|arr| {
                arr.iter()
                    .filter_map(|g| {
                        g.as_str()
                            .or_else(|| g.get("name").and_then(|n| n.as_str()))
                            .map(|s| s.trim().to_string())
                            .filter(|s| !s.is_empty())
                    })
                    .collect()
            })
            .unwrap_or_default();

        out.push(AnimeRelease {
            id,
            source: AnimeSource::AniLiberty,
            name: AnimeName {
                main,
                english: en,
                alternative: alt,
            },
            release_type: type_str.map(|s| ReleaseType {
                value: Some(s.clone()),
                description: Some(s),
            }),
            year,
            episodes_total,
            age_rating: None,
            description,
            poster,
            shikimori_id: None,
            genres,
            score: None,
            release_status: item
                .get("is_ongoing")
                .and_then(|v| v.as_bool())
                .map(|b| if b { "ongoing" } else { "released" }.to_string()),
            season: item
                .get("season")
                .and_then(|s| s.get("value").or_else(|| s.get("string")))
                .and_then(|v| v.as_str())
                .and_then(normalize_season_code),
            trailer_url: None,
            trailer_watch_url: None,
        });
    }
    Ok(out)
}

fn search_aniliberty(encoded_query: &str) -> Result<Vec<AnimeRelease>, String> {
    let primary_url = format!("{BASE_URL}/api/v1/app/search/releases?query={encoded_query}");
    let first_err = match get_json_text(&primary_url).and_then(|b| parse_aniliberty_or_v3_json(&b)) {
        Ok(items) => return Ok(items),
        Err(e) => e,
    };

    // Fallback 1: AniLibria v3 mirror
    let mirror_url = format!("{ANILIBRIA_V3_BASE_URL}/v3/title/search?search={encoded_query}&limit=20");
    if let Ok(items) = get_json_text(&mirror_url).and_then(|b| parse_aniliberty_or_v3_json(&b)) {
        return Ok(items);
    }

    // Fallback 2: Yandex Cloud search proxy
    let proxy_url = format!("{SEARCH_PROXY_URL}?route=api/search-proxy&source=aniliberty&q={encoded_query}");
    if let Ok(items) = get_json_text(&proxy_url).and_then(|b| parse_aniliberty_or_v3_json(&b)) {
        return Ok(items);
    }

    Err(first_err)
}

fn normalize_season_code(raw: &str) -> Option<String> {
    match raw.trim().to_lowercase().as_str() {
        "winter" | "зима" | "1" => Some("winter".to_string()),
        "spring" | "весна" | "2" => Some("spring".to_string()),
        "summer" | "лето" | "3" => Some("summer".to_string()),
        "autumn" | "fall" | "осень" | "4" => Some("autumn".to_string()),
        _ => None,
    }
}

fn parse_aniliberty_catalog_json(body: &str) -> Result<(Vec<AnimeRelease>, bool), String> {
    let val = serde_json::from_str::<serde_json::Value>(body.trim())
        .map_err(|e| format!("Ошибка разбора каталога AniLiberty: {e}"))?;
    if let Some(arr) = val.get("data").and_then(|v| v.as_array()) {
        let mut items = Vec::with_capacity(arr.len());
        for obj in arr {
            let Ok(mut rel) = serde_json::from_value::<AnimeRelease>(obj.clone()) else {
                continue;
            };
            if rel.id == 0 {
                continue;
            }
            rel.source = AnimeSource::AniLiberty;
            if rel.release_status.is_none() {
                rel.release_status = obj
                    .get("is_ongoing")
                    .and_then(|v| v.as_bool())
                    .map(|b| if b { "ongoing" } else { "released" }.to_string());
            }
            if rel.season.is_none() {
                rel.season = obj
                    .get("season")
                    .and_then(|s| s.get("value").or_else(|| s.get("description")))
                    .and_then(|v| v.as_str())
                    .and_then(normalize_season_code);
            }
            items.push(rel);
        }
        let has_more = val
            .get("meta")
            .and_then(|m| m.get("pagination"))
            .map(|p| {
                let cur = p.get("current_page").and_then(|v| v.as_u64()).unwrap_or(1);
                let total = p.get("total_pages").and_then(|v| v.as_u64()).unwrap_or(1);
                cur < total
            })
            .unwrap_or_else(|| items.len() >= 18);
        return Ok((items, has_more));
    }
    let items = parse_aniliberty_or_v3_json(body)?;
    let has_more = items.len() >= 15;
    Ok((items, has_more))
}

fn fetch_aniliberty_genre_id_map() -> HashMap<String, u64> {
    static CACHE: OnceLock<Mutex<Option<HashMap<String, u64>>>> = OnceLock::new();
    let cell = CACHE.get_or_init(|| Mutex::new(None));
    if let Ok(g) = cell.lock() {
        if let Some(ref map) = *g {
            if !map.is_empty() {
                return map.clone();
            }
        }
    }
    let mut map = HashMap::new();
    let url = format!("{BASE_URL}/api/v1/anime/catalog/references/genres");
    if let Ok(body) = get_json_text(&url) {
        if let Ok(arr) = serde_json::from_str::<Vec<serde_json::Value>>(&body) {
            for item in arr {
                let id = item.get("id").and_then(|v| v.as_u64()).unwrap_or(0);
                let name = item.get("name").and_then(|v| v.as_str()).unwrap_or("");
                if id > 0 && !name.trim().is_empty() {
                    map.insert(normalize_genre_key(name), id);
                }
            }
        }
    }
    if !map.is_empty() {
        if let Ok(mut g) = cell.lock() {
            *g = Some(map.clone());
        }
    }
    map
}

fn build_shikimori_season_param(filters: &CatalogFilters) -> Option<String> {
    match (filters.season, filters.year_from, filters.year_to) {
        (Some(s), Some(y1), Some(y2)) if y1 == y2 => {
            Some(format!("{}_{y1}", s.shikimori_code()))
        }
        (Some(s), Some(y1), Some(y2)) => {
            let (a, b) = (y1.min(y2), y1.max(y2));
            if b - a <= 6 {
                let list = (a..=b)
                    .map(|y| format!("{}_{y}", s.shikimori_code()))
                    .collect::<Vec<_>>()
                    .join(",");
                Some(list)
            } else {
                Some(format!("{a}_{b}"))
            }
        }
        (Some(_), Some(y1), None) => Some(format!("{y1}_2027")),
        (Some(_), None, Some(y2)) => Some(format!("1970_{y2}")),
        // Shikimori /api/animes rejects bare season=winter without a year; filter client-side instead
        (Some(_), None, None) => None,
        (None, Some(y1), Some(y2)) if y1 == y2 => Some(y1.to_string()),
        (None, Some(y1), Some(y2)) => Some(format!("{}_{}", y1.min(y2), y1.max(y2))),
        (None, Some(y1), None) => Some(format!("{y1}_2027")),
        (None, None, Some(y2)) => Some(format!("1970_{y2}")),
        (None, None, None) => None,
    }
}

pub fn build_shikimori_catalog_path(filters: &CatalogFilters) -> String {
    let page = filters.page.max(1);
    let censored = if filters_include_ecchi(filters) {
        "false"
    } else {
        "true"
    };
    let mut params: Vec<String> = vec![
        "limit=25".to_string(),
        format!("page={page}"),
        format!("censored={censored}"),
        format!("order={}", filters.sort.shikimori_code()),
    ];
    let q = filters.query.trim();
    if !q.is_empty() {
        params.push(format!("search={}", percent_encode(q)));
    }
    if !filters.genres.is_empty() {
        let ids = filters
            .genres
            .iter()
            .map(|g| g.id.to_string())
            .collect::<Vec<_>>()
            .join(",");
        params.push(format!("genre={ids}"));
    }
    if let Some(kind) = filters.kind {
        params.push(format!("kind={}", kind.shikimori_code()));
    }
    if let Some(status) = filters.status {
        params.push(format!("status={}", status.shikimori_code()));
    }
    if let Some(season_param) = build_shikimori_season_param(filters) {
        params.push(format!("season={season_param}"));
    }
    format!("/api/animes?{}", params.join("&"))
}

fn search_aniliberty_catalog(filters: &CatalogFilters) -> Result<(Vec<AnimeRelease>, bool, bool), String> {
    let trimmed = filters.query.trim();
    let encoded_q = percent_encode(trimmed);
    let page = filters.page.max(1);

    // Simple text search without extra filters on page 1 uses the fast primary search endpoint
    if !trimmed.is_empty() && !filters.has_active_filters() && page == 1 {
        return search_aniliberty(&encoded_q).map(|items| (items, false, false));
    }

    let mut al_genres_filtered_on_server = false;
    let mut params: Vec<String> = vec![
        "limit=20".to_string(),
        format!("page={page}"),
        format!("f[sorting]={}", filters.sort.aniliberty_code()),
    ];
    if !encoded_q.is_empty() {
        params.push(format!("f[search]={encoded_q}"));
    }
    if !filters.genres.is_empty() {
        let al_map = fetch_aniliberty_genre_id_map();
        let mapped: Vec<String> = filters
            .genres
            .iter()
            .filter_map(|g| {
                al_map
                    .get(&normalize_genre_key(&g.name_ru))
                    .or_else(|| al_map.get(&normalize_genre_key(&g.name_en)))
                    .map(|id| id.to_string())
            })
            .collect();
        if !mapped.is_empty() {
            al_genres_filtered_on_server = true;
            params.push(format!("f[genres]={}", mapped.join(",")));
        }
    }
    if let Some(kind) = filters.kind {
        params.push(format!("f[types]={}", kind.aniliberty_code()));
    }
    if let Some(season) = filters.season {
        params.push(format!("f[seasons]={}", season.aniliberty_code()));
    }
    if let Some(y_from) = filters.year_from {
        params.push(format!("f[years][from_year]={y_from}"));
    }
    if let Some(y_to) = filters.year_to {
        params.push(format!("f[years][to_year]={y_to}"));
    }
    if let Some(status) = filters.status {
        params.push(format!("f[publish_statuses]={}", status.aniliberty_code()));
    }

    let url = format!("{BASE_URL}/api/v1/anime/catalog/releases?{}", params.join("&"));
    if let Ok((items, has_more)) = get_json_text(&url).and_then(|b| parse_aniliberty_catalog_json(&b)) {
        return Ok((items, has_more, al_genres_filtered_on_server));
    }

    // Fallback to AniLibria v3 search
    let mut v3_params: Vec<String> = vec!["limit=20".to_string(), format!("page={page}")];
    let mut v3_genres_on_server = false;
    if !encoded_q.is_empty() {
        v3_params.push(format!("search={encoded_q}"));
    }
    if !filters.genres.is_empty() {
        let ru_csv = filters
            .genres
            .iter()
            .map(|g| percent_encode(g.name_ru.trim()))
            .filter(|s| !s.is_empty())
            .collect::<Vec<_>>()
            .join(",");
        if !ru_csv.is_empty() {
            v3_genres_on_server = true;
            v3_params.push(format!("genres={ru_csv}"));
        }
    }
    if let (Some(y1), Some(y2)) = (filters.year_from, filters.year_to) {
        if y1 == y2 {
            v3_params.push(format!("year={y1}"));
        }
    }
    if let Some(season) = filters.season {
        let code = match season {
            CatalogSeason::Winter => 1,
            CatalogSeason::Spring => 2,
            CatalogSeason::Summer => 3,
            CatalogSeason::Autumn => 4,
        };
        v3_params.push(format!("season_code={code}"));
    }
    let v3_url = format!("{ANILIBRIA_V3_BASE_URL}/v3/title/search?{}", v3_params.join("&"));
    get_json_text(&v3_url)
        .and_then(|b| parse_aniliberty_or_v3_json(&b))
        .map(|items| {
            let has_more = items.len() >= 15;
            (items, has_more, v3_genres_on_server)
        })
}

fn search_shikimori_catalog(filters: &CatalogFilters) -> Result<(Vec<AnimeRelease>, bool), String> {
    let path = build_shikimori_catalog_path(filters);
    let (body, base) = match get_shikimori_json(&path) {
        Ok(res) => res,
        Err(e) => {
            crate::debug_log(&format!("[ShikimoriSearch] catalog error path={path} err={e}"));
            return Err(e);
        }
    };
    let raw_items = serde_json::from_str::<Vec<ShikimoriAnime>>(&body)
        .map_err(|e| format!("Ошибка разбора ответа Shikimori: {e}"))?;
    let has_more = raw_items.len() >= 20;
    let count = raw_items.len();
    crate::debug_log(&format!(
        "[ShikimoriSearch] catalog OK path={path} items={count} has_more={has_more}"
    ));
    let mut items: Vec<AnimeRelease> = raw_items
        .into_iter()
        .map(|s| s.into_release_with_base(&base))
        .collect();
    // Apply client-side season filter when Shikimori query did not encode exact season_year
    if let Some(season) = filters.season {
        let exact_season_sent = match (filters.year_from, filters.year_to) {
            (Some(a), Some(b)) => a.abs_diff(b) <= 6,
            _ => false,
        };
        if !exact_season_sent {
            items.retain(|it| {
                it.season
                    .as_deref()
                    .map(|s| s == season.aniliberty_code())
                    .unwrap_or(true)
            });
        }
    }
    Ok((items, has_more))
}

pub fn release_matches_filters(
    item: &AnimeRelease,
    filters: &CatalogFilters,
    sh_titles: &HashSet<String>,
) -> bool {
    if let Some(y_from) = filters.year_from {
        if let Some(y) = item.year {
            if y < y_from {
                return false;
            }
        } else {
            return false;
        }
    }
    if let Some(y_to) = filters.year_to {
        if let Some(y) = item.year {
            if y > y_to {
                return false;
            }
        } else {
            return false;
        }
    }
    if let Some(kind) = filters.kind {
        match item.type_label() {
            Some(lbl) if kind.matches_type_label(lbl) => {}
            Some(_) => return false,
            None => return false,
        }
    }
    if let Some(status) = filters.status {
        if let Some(ref st) = item.release_status {
            if st != status.shikimori_code() {
                return false;
            }
        }
    }
    if let Some(season) = filters.season {
        if let Some(ref item_s) = item.season {
            if item_s != season.aniliberty_code() {
                return false;
            }
        }
    }
    if !filters.genres.is_empty() && item.source == AnimeSource::AniLiberty {
        if !item.genres.is_empty() {
            if !genre_matches_item(&item.genres, &filters.genres) {
                return false;
            }
        } else {
            let mk = normalize_title_for_match(item.display_title());
            let ek = item
                .name
                .english
                .as_deref()
                .map(normalize_title_for_match)
                .unwrap_or_default();
            let matches_sh = (!mk.is_empty() && sh_titles.contains(&mk))
                || (!ek.is_empty() && sh_titles.contains(&ek));
            if !matches_sh {
                return false;
            }
        }
    }
    true
}

pub fn merge_and_rank_results(
    query: &str,
    aniliberty_items: Vec<AnimeRelease>,
    shikimori_items: Vec<AnimeRelease>,
) -> Vec<AnimeRelease> {
    let mut seen_sh_ids: HashSet<u64> = HashSet::new();
    let mut seen_titles: HashSet<String> = HashSet::new();
    let mut title_to_merged_idx: std::collections::HashMap<String, usize> =
        std::collections::HashMap::new();
    let mut merged = Vec::with_capacity(aniliberty_items.len() + shikimori_items.len());

    for item in aniliberty_items {
        if let Some(sh_id) = item.effective_shikimori_id() {
            seen_sh_ids.insert(sh_id);
        }
        let main_key = normalize_title_for_match(item.display_title());
        let eng_key = item
            .name
            .english
            .as_deref()
            .map(normalize_title_for_match)
            .unwrap_or_default();
        let idx = merged.len();
        if !main_key.is_empty() {
            seen_titles.insert(main_key.clone());
            title_to_merged_idx.entry(main_key).or_insert(idx);
        }
        if !eng_key.is_empty() {
            seen_titles.insert(eng_key.clone());
            title_to_merged_idx.entry(eng_key).or_insert(idx);
        }
        merged.push(item);
    }

    for item in shikimori_items {
        let sh_id = item.effective_shikimori_id();
        let main_key = normalize_title_for_match(item.display_title());
        let eng_key = item
            .name
            .english
            .as_deref()
            .map(normalize_title_for_match)
            .unwrap_or_default();

        if let Some(id) = sh_id {
            if seen_sh_ids.contains(&id) {
                continue;
            }
        }
        let matched_idx = title_to_merged_idx
            .get(&main_key)
            .copied()
            .or_else(|| (!eng_key.is_empty()).then(|| title_to_merged_idx.get(&eng_key).copied()).flatten());

        if let Some(idx) = matched_idx {
            if merged[idx].shikimori_id.is_none() && sh_id.is_some() {
                merged[idx].shikimori_id = sh_id;
            }
            if let Some(id) = sh_id {
                seen_sh_ids.insert(id);
            }
            continue;
        }

        if let Some(id) = sh_id {
            seen_sh_ids.insert(id);
        }
        if !main_key.is_empty() {
            seen_titles.insert(main_key);
        }
        if !eng_key.is_empty() {
            seen_titles.insert(eng_key);
        }
        merged.push(item);
    }
    let _ = seen_titles;

    let q_lower = query.trim().to_lowercase();
    let q_norm = normalize_title_for_match(query);
    if !q_lower.is_empty() {
        merged.sort_by_key(|item| {
            let main_lower = item.display_title().trim().to_lowercase();
            let eng_lower = item
                .name
                .english
                .as_deref()
                .map(|s| s.trim().to_lowercase())
                .unwrap_or_default();
            let main_norm = normalize_title_for_match(item.display_title());
            let eng_norm = item
                .name
                .english
                .as_deref()
                .map(normalize_title_for_match)
                .unwrap_or_default();

            let match_tier = if main_lower.starts_with(&q_lower)
                || eng_lower.starts_with(&q_lower)
                || (!q_norm.is_empty()
                    && (main_norm.starts_with(&q_norm) || eng_norm.starts_with(&q_norm)))
            {
                0
            } else if main_lower.contains(&q_lower)
                || eng_lower.contains(&q_lower)
                || (!q_norm.is_empty()
                    && (main_norm.contains(&q_norm) || eng_norm.contains(&q_norm)))
            {
                1
            } else {
                2
            };

            let source_tier = match item.source {
                AnimeSource::AniLiberty => 0,
                AnimeSource::Shikimori => 1,
            };

            (match_tier, source_tier)
        });
    }

    merged
}

#[allow(dead_code)]
pub fn search_releases(query: &str) -> Result<SearchReleasesResult, String> {
    search_catalog(&CatalogFilters {
        query: query.to_string(),
        ..Default::default()
    })
}

#[allow(dead_code)]
pub fn search_releases_with_genres(
    query: &str,
    genres: &[CatalogGenre],
) -> Result<SearchReleasesResult, String> {
    search_catalog(&CatalogFilters {
        query: query.to_string(),
        genres: genres.to_vec(),
        ..Default::default()
    })
}

pub fn search_catalog(filters: &CatalogFilters) -> Result<SearchReleasesResult, String> {
    let mut final_res = None;
    search_catalog_streaming(filters, |res, is_final| {
        if is_final || final_res.is_none() {
            final_res = Some(res);
        }
    });
    final_res.unwrap_or_else(|| Err("Поиск завершился без результата".to_string()))
}

pub fn search_catalog_streaming<F>(filters: &CatalogFilters, mut on_update: F)
where
    F: FnMut(Result<SearchReleasesResult, String>, bool),
{
    let trimmed = filters.query.trim().to_string();
    let page = filters.page.max(1);
    let eff_filters = CatalogFilters {
        query: trimmed.clone(),
        page,
        ..filters.clone()
    };

    enum SourceMsg {
        AniLiberty(Result<(Vec<AnimeRelease>, bool, bool), String>),
        Shikimori(Result<(Vec<AnimeRelease>, bool), String>),
    }

    let (tx, rx) = mpsc::channel::<SourceMsg>();
    {
        let tx_al = tx.clone();
        let f_al = eff_filters.clone();
        thread::spawn(move || {
            let _ = tx_al.send(SourceMsg::AniLiberty(search_aniliberty_catalog(&f_al)));
        });
    }
    {
        let tx_sh = tx;
        let f_sh = eff_filters.clone();
        thread::spawn(move || {
            let _ = tx_sh.send(SourceMsg::Shikimori(search_shikimori_catalog(&f_sh)));
        });
    }

    let apply_sort = |items: &mut Vec<AnimeRelease>| {
        if !trimmed.is_empty() {
            return;
        }
        match eff_filters.sort {
            CatalogSort::Updated => {
                items.sort_by(|a, b| b.year.unwrap_or(0).cmp(&a.year.unwrap_or(0)));
            }
            CatalogSort::Rating => {
                items.sort_by(|a, b| {
                    b.score
                        .unwrap_or(0.0)
                        .partial_cmp(&a.score.unwrap_or(0.0))
                        .unwrap_or(std::cmp::Ordering::Equal)
                });
            }
            CatalogSort::Popularity => {}
        }
    };

    let filter_al_without_sh = |al: &[AnimeRelease], al_g_srv: bool| -> Vec<AnimeRelease> {
        let empty = HashSet::new();
        if eff_filters.has_active_filters() {
            al.iter()
                .filter(|item| {
                    if al_g_srv && item.genres.is_empty() {
                        let mut no_g = eff_filters.clone();
                        no_g.genres.clear();
                        release_matches_filters(item, &no_g, &empty)
                    } else {
                        release_matches_filters(item, &eff_filters, &empty)
                    }
                })
                .cloned()
                .collect()
        } else {
            al.to_vec()
        }
    };

    let mut al_opt: Option<Result<(Vec<AnimeRelease>, bool, bool), String>> = None;
    let mut sh_opt: Option<Result<(Vec<AnimeRelease>, bool), String>> = None;

    for idx in 0..2 {
        match rx.recv() {
            Ok(SourceMsg::AniLiberty(res)) => {
                if idx == 0 {
                    if let Ok((ref al, al_more, al_g_srv)) = res {
                        let filtered = filter_al_without_sh(al, al_g_srv);
                        if !filtered.is_empty() {
                            let mut partial_items = merge_and_rank_results(&trimmed, filtered, Vec::new());
                            apply_sort(&mut partial_items);
                            on_update(
                                Ok(SearchReleasesResult {
                                    items: partial_items,
                                    warning: None,
                                    has_more: al_more,
                                    page,
                                }),
                                false,
                            );
                        }
                    }
                }
                al_opt = Some(res);
            }
            Ok(SourceMsg::Shikimori(res)) => {
                if idx == 0 {
                    if let Ok((ref sh, sh_more)) = res {
                        if !sh.is_empty() {
                            let mut partial_items = merge_and_rank_results(&trimmed, Vec::new(), sh.clone());
                            apply_sort(&mut partial_items);
                            on_update(
                                Ok(SearchReleasesResult {
                                    items: partial_items,
                                    warning: None,
                                    has_more: sh_more,
                                    page,
                                }),
                                false,
                            );
                        }
                    }
                }
                sh_opt = Some(res);
            }
            Err(_) => break,
        }
    }

    let al_res = al_opt.unwrap_or_else(|| Err("Поток AniLiberty завершился с ошибкой".to_string()));
    let sh_res = sh_opt.unwrap_or_else(|| Err("Поток Shikimori завершился с ошибкой".to_string()));

    let final_res = match (al_res, sh_res) {
        (Ok((al, al_more, _al_g_srv)), Ok((sh, sh_more))) => {
            let sh_titles: HashSet<String> = sh
                .iter()
                .flat_map(|item| {
                    let mut keys = Vec::new();
                    let mk = normalize_title_for_match(item.display_title());
                    if !mk.is_empty() {
                        keys.push(mk);
                    }
                    if let Some(en) = item.name.english.as_deref() {
                        let ek = normalize_title_for_match(en);
                        if !ek.is_empty() {
                            keys.push(ek);
                        }
                    }
                    keys
                })
                .collect();
            let filtered_al = if eff_filters.has_active_filters() {
                al.into_iter()
                    .filter(|item| release_matches_filters(item, &eff_filters, &sh_titles))
                    .collect()
            } else {
                al
            };
            let mut items = merge_and_rank_results(&trimmed, filtered_al, sh);
            apply_sort(&mut items);
            Ok(SearchReleasesResult {
                items,
                warning: None,
                has_more: sh_more || al_more,
                page,
            })
        }
        (Err(_al_err), Ok((sh, sh_more))) => {
            let mut items = merge_and_rank_results(&trimmed, Vec::new(), sh);
            apply_sort(&mut items);
            Ok(SearchReleasesResult {
                items,
                warning: None,
                has_more: sh_more,
                page,
            })
        }
        (Ok((al, al_more, al_g_srv)), Err(sh_err)) => {
            let filtered_al = filter_al_without_sh(&al, al_g_srv);
            if filtered_al.is_empty() {
                Err(sh_err)
            } else {
                let mut items = merge_and_rank_results(&trimmed, filtered_al, Vec::new());
                apply_sort(&mut items);
                Ok(SearchReleasesResult {
                    items,
                    warning: Some(format!(
                        "Shikimori: {sh_err} (показаны результаты AniLiberty)"
                    )),
                    has_more: al_more,
                    page,
                })
            }
        }
        (Err(al_err), Err(sh_err)) => Err(format!("Shikimori: {sh_err}\nAniLiberty: {al_err}")),
    };
    on_update(final_res, true);
}

pub fn normalize_title_for_match(title: &str) -> String {
    title
        .to_lowercase()
        .replace('ё', "е")
        .chars()
        .map(|c| if c.is_alphanumeric() { c } else { ' ' })
        .collect::<String>()
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
}

#[derive(Debug, Clone, Default)]
pub struct DailyExcludeSet {
    pub shikimori_ids: HashSet<u64>,
    pub aniliberty_ids: HashSet<u64>,
    pub titles: HashSet<String>,
}

impl DailyExcludeSet {
    pub fn from_watched_and_current(
        watched: &[WatchedEntry],
        current: Option<&AnimeRelease>,
    ) -> Self {
        let mut set = Self::default();
        for w in watched {
            let st = normalize_status(&w.status);
            if st != STATUS_WATCHING && st != STATUS_WATCHED {
                continue;
            }
            if let Some(sh) = w.shikimori_id.filter(|&id| id > 0) {
                set.shikimori_ids.insert(sh);
            }
            if w.id > 0 {
                match w.source {
                    AnimeSource::Shikimori => {
                        set.shikimori_ids.insert(w.id);
                    }
                    AnimeSource::AniLiberty => {
                        set.aniliberty_ids.insert(w.id);
                    }
                }
            }
            let tk = normalize_title_for_match(&w.title);
            if !tk.is_empty() {
                set.titles.insert(tk);
            }
            if let Some(en) = w.english_title.as_deref() {
                let ek = normalize_title_for_match(en);
                if !ek.is_empty() {
                    set.titles.insert(ek);
                }
            }
        }
        if let Some(cur) = current {
            if let Some(sh) = cur.effective_shikimori_id() {
                set.shikimori_ids.insert(sh);
            }
            if cur.id > 0 {
                match cur.source {
                    AnimeSource::Shikimori => {
                        set.shikimori_ids.insert(cur.id);
                    }
                    AnimeSource::AniLiberty => {
                        set.aniliberty_ids.insert(cur.id);
                    }
                }
            }
            for raw in [
                Some(cur.display_title()),
                Some(cur.name.main.as_str()),
                cur.name.english.as_deref(),
            ]
            .into_iter()
            .flatten()
            {
                let k = normalize_title_for_match(raw);
                if !k.is_empty() {
                    set.titles.insert(k);
                }
            }
        }
        set
    }

    pub fn is_excluded(&self, release: &AnimeRelease) -> bool {
        if let Some(sh) = release.effective_shikimori_id() {
            if self.shikimori_ids.contains(&sh) {
                return true;
            }
        }
        if release.id > 0 {
            let hit = match release.source {
                AnimeSource::Shikimori => self.shikimori_ids.contains(&release.id),
                AnimeSource::AniLiberty => self.aniliberty_ids.contains(&release.id),
            };
            if hit {
                return true;
            }
        }
        for raw in [
            Some(release.display_title()),
            Some(release.name.main.as_str()),
            release.name.english.as_deref(),
        ]
        .into_iter()
        .flatten()
        {
            let k = normalize_title_for_match(raw);
            if !k.is_empty() && self.titles.contains(&k) {
                return true;
            }
        }
        false
    }
}

fn random_index_offset(len: usize) -> usize {
    if len <= 1 {
        return 0;
    }
    let mut buf = [0u8; 8];
    let seed = if getrandom::getrandom(&mut buf).is_ok() {
        u64::from_le_bytes(buf)
    } else {
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos() as u64)
            .unwrap_or(0)
    };
    (seed as usize) % len
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum KodikCheckStatus {
    Available,
    NotFound,
    NetworkError,
}

const KODIK_CHECK_SEARCH_URLS: &[&str] = &[
    "https://kodikapi.com/search",
    "https://kodik-api.com/search",
];

fn kodik_check_agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .redirects(5)
        .timeout_connect(Duration::from_secs(5))
        .timeout_read(Duration::from_secs(6))
        .user_agent(USER_AGENT)
        .build()
}

pub fn parse_kodik_get_player_availability(body: &str) -> Option<bool> {
    let root = serde_json::from_str::<serde_json::Value>(body.trim()).ok()?;
    let found = root.get("found").and_then(|v| v.as_bool()).unwrap_or(false);
    if !found {
        return Some(false);
    }
    let link = root
        .get("link")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .unwrap_or("");
    if link.is_empty() || link.to_lowercase().contains("not found") {
        return Some(false);
    }
    Some(true)
}

pub fn parse_kodik_search_availability(body: &str) -> Option<bool> {
    let root = serde_json::from_str::<serde_json::Value>(body.trim()).ok()?;
    let results = root.get("results").and_then(|v| v.as_array())?;
    let has_valid = results.iter().any(|item| {
        let link = item
            .get("link")
            .and_then(|v| v.as_str())
            .map(str::trim)
            .unwrap_or("");
        !link.is_empty() && !link.to_lowercase().contains("not found")
    });
    Some(has_valid)
}

fn check_kodik_search_url(url: &str) -> KodikCheckStatus {
    match kodik_check_agent()
        .get(url)
        .set("Accept", "application/json")
        .call()
    {
        Ok(resp) => {
            let status = resp.status();
            if status == 404 {
                return KodikCheckStatus::NotFound;
            }
            if !(200..300).contains(&status) {
                return KodikCheckStatus::NetworkError;
            }
            let mut body = String::new();
            if resp
                .into_reader()
                .take(1024 * 1024)
                .read_to_string(&mut body)
                .is_err()
            {
                return KodikCheckStatus::NetworkError;
            }
            match parse_kodik_search_availability(&body) {
                Some(true) => KodikCheckStatus::Available,
                Some(false) => KodikCheckStatus::NotFound,
                None => KodikCheckStatus::NetworkError,
            }
        }
        Err(ureq::Error::Status(404, _)) => KodikCheckStatus::NotFound,
        Err(_) => KodikCheckStatus::NetworkError,
    }
}

fn check_kodik_by_shikimori_id(sh_id: u64) -> KodikCheckStatus {
    if sh_id == 0 {
        return KodikCheckStatus::NotFound;
    }
    let get_player_url = format!(
        "{KODIK_GET_PLAYER_API_URL}?token={KODIK_ADD_PLAYER_TOKEN}&shikimoriID={sh_id}&url=https://kodik.ydns.eu/&title=Kodik"
    );
    match kodik_check_agent()
        .get(&get_player_url)
        .set("Accept", "application/json")
        .call()
    {
        Ok(resp) => {
            let status = resp.status();
            if status == 404 {
                return KodikCheckStatus::NotFound;
            }
            if (200..300).contains(&status) {
                let mut body = String::new();
                if resp
                    .into_reader()
                    .take(512 * 1024)
                    .read_to_string(&mut body)
                    .is_ok()
                {
                    if let Some(avail) = parse_kodik_get_player_availability(&body) {
                        return if avail {
                            KodikCheckStatus::Available
                        } else {
                            KodikCheckStatus::NotFound
                        };
                    }
                }
            }
        }
        Err(ureq::Error::Status(404, _)) => return KodikCheckStatus::NotFound,
        Err(_) => {}
    }

    for base in KODIK_CHECK_SEARCH_URLS {
        let url = format!("{base}?token={KODIK_ADD_PLAYER_TOKEN}&shikimori_id={sh_id}&limit=1");
        let st = check_kodik_search_url(&url);
        if st != KodikCheckStatus::NetworkError {
            return st;
        }
    }
    KodikCheckStatus::NetworkError
}

fn check_kodik_availability_for_release(release: &mut AnimeRelease) -> KodikCheckStatus {
    if let Some(sh_id) = release.effective_shikimori_id() {
        return check_kodik_by_shikimori_id(sh_id);
    }
    let resolved_sh_id = find_shikimori_id_by_query(release.display_title(), release.year).or_else(
        || {
            release
                .name
                .english
                .as_deref()
                .and_then(|en| find_shikimori_id_by_query(en, release.year))
        },
    );
    if let Some(sh_id) = resolved_sh_id {
        release.shikimori_id = Some(sh_id);
        return check_kodik_by_shikimori_id(sh_id);
    }
    let encoded = percent_encode(release.display_title());
    if encoded.is_empty() {
        return KodikCheckStatus::NotFound;
    }
    for base in KODIK_CHECK_SEARCH_URLS {
        let url = format!(
            "{base}?token={KODIK_ADD_PLAYER_TOKEN}&title={encoded}&types=anime,anime-serial&limit=5"
        );
        let st = check_kodik_search_url(&url);
        if st != KodikCheckStatus::NetworkError {
            return st;
        }
    }
    KodikCheckStatus::NetworkError
}

fn enrich_daily_candidate_from_shikimori(picked: &mut AnimeRelease, sh_id: u64) {
    if let Ok(meta) = fetch_shikimori_details(sh_id) {
        if let Some(desc) = sanitize_description(meta.description.as_deref()) {
            picked.description = Some(desc);
        }
        if !meta.genres.is_empty() {
            picked.genres = meta.genres;
        }
        if meta.episodes_total.is_some() {
            picked.episodes_total = meta.episodes_total;
        }
        if let Some(rt) = meta.release_type {
            picked.release_type = Some(ReleaseType {
                value: None,
                description: Some(rt),
            });
        }
        if let Some(poster) = meta.poster_url {
            let thumb = meta.thumb_url.clone().unwrap_or_else(|| poster.clone());
            picked.poster = Some(Poster {
                src: Some(poster),
                thumbnail: Some(thumb),
                preview: None,
            });
        }
    }
}

pub fn fetch_random_daily_anime(exclude: &DailyExcludeSet) -> Result<AnimeRelease, String> {
    let mut last_resort: Option<AnimeRelease> = None;
    let mut kodik_net_errors = 0u32;
    let mut checked_without_desc = 0u32;

    // Primary source: Shikimori (pure random, NO filters, reuses route memory + proxy fallback)
    for attempt in 0..4 {
        match get_shikimori_json("/api/animes?order=random&limit=20&censored=true") {
            Ok((body, base)) => {
                if let Ok(raw_items) = serde_json::from_str::<Vec<ShikimoriAnime>>(&body) {
                    let candidates: Vec<AnimeRelease> = raw_items
                        .into_iter()
                        .map(|s| s.into_release_with_base(&base))
                        .filter(|r| !r.display_title().trim().is_empty())
                        .collect();
                    if !candidates.is_empty() {
                        let start = random_index_offset(candidates.len());
                        let mut excluded_count = 0usize;
                        let mut not_found_count = 0usize;
                        for i in 0..candidates.len() {
                            let mut cand = candidates[(start + i) % candidates.len()].clone();
                            if exclude.is_excluded(&cand) {
                                excluded_count += 1;
                                continue;
                            }
                            match check_kodik_availability_for_release(&mut cand) {
                                KodikCheckStatus::NotFound => {
                                    not_found_count += 1;
                                    crate::debug_log(&format!(
                                        "[DailyAnime] skip sh_id={:?} title='{}' kodik=not_found",
                                        cand.effective_shikimori_id(),
                                        cand.display_title()
                                    ));
                                    continue;
                                }
                                KodikCheckStatus::NetworkError => {
                                    kodik_net_errors += 1;
                                    crate::debug_log(&format!(
                                        "[DailyAnime] kodik network error ({kodik_net_errors}) sh_id={:?}",
                                        cand.effective_shikimori_id()
                                    ));
                                    if kodik_net_errors >= 2 {
                                        break;
                                    }
                                    continue;
                                }
                                KodikCheckStatus::Available => {
                                    kodik_net_errors = 0;
                                    if let Some(sh_id) = cand.effective_shikimori_id() {
                                        enrich_daily_candidate_from_shikimori(&mut cand, sh_id);
                                    }
                                    cand.description =
                                        sanitize_description(cand.description.as_deref());
                                    if cand.description.is_some() {
                                        return Ok(cand);
                                    }
                                    crate::debug_log(&format!(
                                        "[DailyAnime] candidate sh_id={:?} title='{}' has no description, keeping as last resort",
                                        cand.effective_shikimori_id(),
                                        cand.display_title()
                                    ));
                                    if last_resort.is_none() {
                                        last_resort = Some(cand);
                                    }
                                    checked_without_desc += 1;
                                    if checked_without_desc >= 5 {
                                        break;
                                    }
                                }
                            }
                        }
                        if kodik_net_errors >= 2 || checked_without_desc >= 5 {
                            break;
                        }
                        crate::debug_log(&format!(
                            "[DailyAnime] shikimori attempt={} batch={} excluded={} kodik_not_found={}",
                            attempt + 1,
                            candidates.len(),
                            excluded_count,
                            not_found_count
                        ));
                    }
                }
            }
            Err(err) => {
                crate::debug_log(&format!(
                    "[DailyAnime] shikimori failed attempt={}: {err} -> fallback AniLiberty",
                    attempt + 1
                ));
                break;
            }
        }
    }

    // Fallback source: AniLiberty v1 random releases (pure random, NO filters)
    if kodik_net_errors < 2 {
        let al_url = format!("{BASE_URL}/api/v1/anime/releases/random?limit=15");
        if let Ok(body) = get_json_text(&al_url) {
            let parsed = parse_aniliberty_catalog_json(&body)
                .map(|(items, _)| items)
                .or_else(|_| parse_aniliberty_or_v3_json(&body));
            if let Ok(raw_items) = parsed {
                let candidates: Vec<AnimeRelease> = raw_items
                    .into_iter()
                    .filter(|r| !r.display_title().trim().is_empty())
                    .collect();
                if !candidates.is_empty() {
                    let start = random_index_offset(candidates.len());
                    for i in 0..candidates.len() {
                        let mut cand = candidates[(start + i) % candidates.len()].clone();
                        if exclude.is_excluded(&cand) {
                            continue;
                        }
                        match check_kodik_availability_for_release(&mut cand) {
                            KodikCheckStatus::NotFound => continue,
                            KodikCheckStatus::NetworkError => {
                                kodik_net_errors += 1;
                                if kodik_net_errors >= 2 {
                                    break;
                                }
                                continue;
                            }
                            KodikCheckStatus::Available => {
                                kodik_net_errors = 0;
                                cand.description =
                                    sanitize_description(cand.description.as_deref());
                                if cand.description.is_some() {
                                    return Ok(cand);
                                }
                                if last_resort.is_none() {
                                    last_resort = Some(cand);
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if let Some(fallback) = last_resort {
        return Ok(fallback);
    }
    if kodik_net_errors >= 2 {
        return Err("Не удалось проверить доступность аниме в Kodik (ошибка сети). Попробуйте ещё раз.".to_string());
    }
    Err("Не удалось подобрать случайное аниме, доступное в Kodik (все найденные уже в списках «Смотрю»/«Просмотрено» или отсутствуют в плеере). Попробуйте ещё раз.".to_string())
}

const GENERIC_WORDS: &[&str] = &[
    "волшебник",
    "маг",
    "мастер",
    "герой",
    "рыцарь",
    "король",
    "принц",
    "мир",
    "жизнь",
    "история",
    "легенда",
    "хроники",
    "школа",
    "академия",
    "девушка",
    "любовь",
    "перерождение",
    "из",
    "в",
    "на",
    "по",
    "со",
    "не",
    "и",
    "о",
    "с",
    "к",
    "у",
    "а",
    "но",
    "как",
    "что",
    "это",
    "мой",
    "моя",
    "мое",
    "мной",
    "другой",
    "другого",
    "мира",
    "the",
    "of",
    "in",
    "to",
    "a",
    "no",
    "wa",
    "wo",
    "ga",
    "ni",
];

fn is_generic_word(w: &str) -> bool {
    w.chars().count() <= 2 || GENERIC_WORDS.contains(&w)
}

pub fn levenshtein_distance(a: &str, b: &str) -> usize {
    let a_chars: Vec<char> = a.chars().collect();
    let b_chars: Vec<char> = b.chars().collect();
    if a_chars.is_empty() {
        return b_chars.len();
    }
    if b_chars.is_empty() {
        return a_chars.len();
    }
    let mut prev: Vec<usize> = (0..=b_chars.len()).collect();
    let mut curr = vec![0usize; b_chars.len() + 1];
    for (i, &ca) in a_chars.iter().enumerate() {
        curr[0] = i + 1;
        for (j, &cb) in b_chars.iter().enumerate() {
            let cost = usize::from(ca != cb);
            curr[j + 1] = (prev[j + 1] + 1).min(curr[j] + 1).min(prev[j] + cost);
        }
        std::mem::swap(&mut prev, &mut curr);
    }
    prev[b_chars.len()]
}

pub fn levenshtein_similarity(a: &str, b: &str) -> f64 {
    let max_len = a.chars().count().max(b.chars().count());
    if max_len == 0 {
        return 1.0;
    }
    let dist = levenshtein_distance(a, b);
    1.0 - (dist as f64 / max_len as f64)
}

fn year_bonus(expected_year: Option<u32>, candidate_year: Option<u32>) -> i32 {
    match (expected_year, candidate_year) {
        (Some(ey), Some(cy)) if ey > 1900 && cy > 1900 => {
            let diff = ey.abs_diff(cy);
            if diff == 0 {
                80
            } else if diff == 1 {
                25
            } else if diff >= 3 {
                -60
            } else {
                0
            }
        }
        _ => 0,
    }
}

pub fn score_title_match_with_year(
    query: &str,
    candidate: &str,
    expected_year: Option<u32>,
    candidate_year: Option<u32>,
) -> u32 {
    let q = normalize_title_for_match(query);
    let c = normalize_title_for_match(candidate);
    if q.is_empty() || c.is_empty() {
        return 0;
    }
    let y_bonus = year_bonus(expected_year, candidate_year);
    if c == q {
        return (1000 + y_bonus).max(0) as u32;
    }

    let q_tokens: HashSet<&str> = q.split_whitespace().collect();
    let c_tokens: HashSet<&str> = c.split_whitespace().collect();
    if q_tokens.is_empty() || c_tokens.is_empty() {
        return 0;
    }

    let common = q_tokens.intersection(&c_tokens).count();
    let shared_meaningful = q_tokens
        .intersection(&c_tokens)
        .filter(|&&tok| !is_generic_word(tok))
        .count();
    let lev_sim = levenshtein_similarity(&q, &c);

    let q_chars = q.chars().count();
    let c_chars = c.chars().count();

    if c.starts_with(&format!("{q} ")) && (q_tokens.len() >= 2 || shared_meaningful >= 1) {
        let base = 850i32 - c_chars.saturating_sub(q_chars).min(150) as i32;
        return (base + y_bonus).max(0) as u32;
    }
    if q.starts_with(&format!("{c} ")) && c_tokens.len() * 2 >= q_tokens.len() {
        let base = 800i32 - q_chars.saturating_sub(c_chars).min(150) as i32;
        return (base + y_bonus).max(0) as u32;
    }

    // Reject single generic-word false positives ("Волшебник-воин Орфен" vs "Волшебник ледяного клинка...")
    if q_tokens.len() >= 2 && c_tokens.len() >= 2 {
        if (common <= 1 && lev_sim < 0.72)
            || (shared_meaningful == 0 && lev_sim < 0.75)
        {
            return 0;
        }
    } else if common == 0 && lev_sim < 0.78 {
        return 0;
    }

    let union = q_tokens.union(&c_tokens).count();
    let jaccard = common as f64 / union as f64;
    let coverage = common as f64 / q_tokens.len() as f64;

    if (jaccard >= 0.45 && common >= 2)
        || (coverage >= 0.70 && common >= 2 && shared_meaningful >= 1)
        || (lev_sim >= 0.78 && (common >= 2 || q_tokens.len() == 1))
    {
        let combined = (jaccard * 0.45) + (coverage * 0.25) + (lev_sim * 0.30);
        let base = 300 + (combined * 520.0) as i32;
        (base + y_bonus).max(0) as u32
    } else {
        0
    }
}

#[allow(dead_code)]
pub fn score_title_match(query: &str, candidate: &str) -> u32 {
    score_title_match_with_year(query, candidate, None, None)
}

fn best_score_for_candidate_with_year(
    query: &str,
    russian: Option<&str>,
    name: Option<&str>,
    english: &[String],
    expected_year: Option<u32>,
    candidate_year: Option<u32>,
) -> u32 {
    let mut best = russian
        .map(|r| score_title_match_with_year(query, r, expected_year, candidate_year))
        .unwrap_or(0);
    if let Some(n) = name {
        best = best.max(score_title_match_with_year(
            query,
            n,
            expected_year,
            candidate_year,
        ));
    }
    for e in english {
        best = best.max(score_title_match_with_year(
            query,
            e,
            expected_year,
            candidate_year,
        ));
    }
    best
}

fn extract_key_words(title: &str) -> Option<String> {
    let norm = normalize_title_for_match(title);
    let mut words: Vec<&str> = norm
        .split_whitespace()
        .filter(|w| !is_generic_word(w) && w.chars().count() >= 4)
        .collect();
    if words.len() < 2 {
        return None;
    }
    words.sort_by(|a, b| b.chars().count().cmp(&a.chars().count()));
    words.truncate(3);
    Some(words.join(" "))
}

fn query_shikimori_and_pick_best(
    search_query: &str,
    score_against: &str,
    expected_year: Option<u32>,
) -> Option<u64> {
    let encoded = percent_encode(search_query);
    let (body, _) = get_shikimori_json(&format!("/api/animes?search={encoded}&limit=15")).ok()?;
    let items = serde_json::from_str::<Vec<ShikimoriAnime>>(&body).ok()?;
    let mut best: Option<(u64, u32)> = None;
    for s in items {
        if s.id == 0 {
            continue;
        }
        let russian = s.russian.as_deref().map(str::trim).filter(|v| !v.is_empty());
        let cand_year = s
            .aired_on
            .as_deref()
            .and_then(|d| d.get(0..4))
            .and_then(|y| y.parse::<u32>().ok());
        let score = best_score_for_candidate_with_year(
            score_against,
            russian,
            Some(&s.name),
            &s.english,
            expected_year,
            cand_year,
        );
        if score >= 480 && best.map(|(_, b)| score > b).unwrap_or(true) {
            best = Some((s.id, score));
        }
    }
    best.map(|(id, _)| id)
}

fn find_shikimori_id_by_query(query: &str, expected_year: Option<u32>) -> Option<u64> {
    let trimmed = query.trim();
    if trimmed.is_empty() {
        return None;
    }
    if let Some(id) = query_shikimori_and_pick_best(trimmed, trimmed, expected_year) {
        return Some(id);
    }
    let cleaned = normalize_title_for_match(trimmed);
    if !cleaned.is_empty() && cleaned != trimmed {
        if let Some(id) = query_shikimori_and_pick_best(&cleaned, trimmed, expected_year) {
            return Some(id);
        }
    }
    if let Some(kw) = extract_key_words(trimmed) {
        if let Some(id) = query_shikimori_and_pick_best(&kw, trimmed, expected_year) {
            return Some(id);
        }
    }
    None
}

fn find_best_aniliberty_match(
    title: &str,
    english_title: Option<&str>,
    expected_year: Option<u32>,
) -> Option<AnimeRelease> {
    let mut queries: Vec<String> = Vec::new();
    let mut push_unique = |s: String| {
        let t = s.trim().to_string();
        if !t.is_empty() && !queries.iter().any(|q| q.eq_ignore_ascii_case(&t)) {
            queries.push(t);
        }
    };
    push_unique(title.to_string());
    if let Some(eng) = english_title {
        push_unique(eng.to_string());
    }
    push_unique(build_base_franchise_title(title));
    if let Some(eng) = english_title {
        push_unique(build_base_franchise_title(eng));
    }

    for q in queries {
        if let Ok(items) = search_aniliberty(&percent_encode(&q)) {
            let mut best: Option<(AnimeRelease, u32)> = None;
            for item in items {
                if item.id == 0 {
                    continue;
                }
                let alt: Vec<String> = item.name.alternative.iter().cloned().collect();
                let score = best_score_for_candidate_with_year(
                    &q,
                    Some(&item.name.main),
                    item.name.english.as_deref(),
                    &alt,
                    expected_year,
                    item.year,
                );
                if score >= 500 && best.as_ref().map(|(_, b)| score > *b).unwrap_or(true) {
                    best = Some((item, score));
                }
            }
            if let Some((item, _)) = best {
                return Some(item);
            }
        }
    }
    None
}

fn map_shikimori_kind_label(kind: &str) -> &str {
    match kind {
        "tv" => "ТВ",
        "movie" => "Фильм",
        "ova" => "OVA",
        "ona" => "ONA",
        "special" | "tv_special" => "Спешл",
        "music" => "Клип",
        _ => kind,
    }
}

fn normalize_video_url(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.starts_with("//") {
        format!("https:{trimmed}")
    } else if let Some(rest) = trimmed.strip_prefix("http://") {
        format!("https://{rest}")
    } else {
        trimmed.to_string()
    }
}

fn youtube_embed_from_watch(watch_url: &str) -> Option<String> {
    let lower = watch_url.to_lowercase();
    if let Some(pos) = lower.find("youtu.be/") {
        let id = watch_url[pos + "youtu.be/".len()..]
            .split(['?', '&', '#', '/'])
            .next()
            .map(str::trim)
            .filter(|s| !s.is_empty())?;
        return Some(format!("https://www.youtube.com/embed/{id}?autoplay=1&rel=0"));
    }
    if lower.contains("youtube.com/watch") {
        if let Some(v_pos) = watch_url.find("v=") {
            let id = watch_url[v_pos + 2..]
                .split(['&', '#', '/'])
                .next()
                .map(str::trim)
                .filter(|s| !s.is_empty())?;
            return Some(format!("https://www.youtube.com/embed/{id}?autoplay=1&rel=0"));
        }
    }
    if lower.contains("youtube.com/embed/") {
        return Some(normalize_video_url(watch_url));
    }
    None
}

fn pick_best_trailer(videos: &[ShikimoriVideo]) -> (Option<String>, Option<String>) {
    let mut best: Option<(i32, String, String)> = None;

    for v in videos {
        let raw_player = v
            .player_url
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(normalize_video_url);
        let raw_watch = v
            .url
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(normalize_video_url);

        let watch_url = match (raw_watch.clone(), raw_player.clone()) {
            (Some(w), _) => w,
            (None, Some(p)) => p,
            (None, None) => continue,
        };

        let embed_url = raw_player
            .or_else(|| youtube_embed_from_watch(&watch_url))
            .unwrap_or_else(|| watch_url.clone());

        let kind = v.kind.as_deref().unwrap_or("").to_lowercase();
        let hosting = v.hosting.as_deref().unwrap_or("").to_lowercase();
        let mut score = 0;
        if kind == "pv" {
            score += 40;
        } else if matches!(kind.as_str(), "cm" | "trailer" | "promo" | "teaser") {
            score += 25;
        } else {
            score += 10;
        }
        if hosting.contains("youtube") {
            score += 20;
        } else if hosting.contains("vk") || hosting.contains("rutube") || hosting.contains("vimeo") {
            score += 12;
        }
        if best.as_ref().map(|(s, _, _)| score > *s).unwrap_or(true) {
            best = Some((score, embed_url, watch_url));
        }
    }

    match best {
        Some((_, embed, watch)) => (Some(embed), Some(watch)),
        None => (None, None),
    }
}

pub fn fetch_shikimori_details(id: u64) -> Result<FetchedMetadata, String> {
    let (body, base) = get_shikimori_json(&format!("/api/animes/{id}"))?;
    let detail = serde_json::from_str::<ShikimoriDetail>(&body)
        .map_err(|e| format!("Ошибка разбора деталей Shikimori: {e}"))?;

    let mut description = sanitize_description(detail.description.as_deref())
        .or_else(|| sanitize_description(detail.description_html.as_deref()));

    let (poster_url, thumb_url) = if let Some(img) = detail.image {
        let clean = |opt: Option<&str>| {
            opt.map(str::trim)
                .filter(|p| !p.is_empty() && !is_missing_poster_url(p))
                .map(|p| normalize_shikimori_url_with_base(p, &base))
        };
        let poster = clean(img.original.as_deref())
            .or_else(|| clean(img.preview.as_deref()))
            .or_else(|| clean(img.x96.as_deref()));
        let thumb = clean(img.preview.as_deref())
            .or_else(|| clean(img.x96.as_deref()))
            .or_else(|| clean(img.original.as_deref()));
        (poster, thumb)
    } else {
        (None, None)
    };

    let year = detail
        .aired_on
        .as_deref()
        .and_then(|d| d.get(0..4))
        .and_then(|y| y.parse::<u32>().ok());
    let episodes_total = detail
        .episodes
        .filter(|&e| e > 0)
        .or_else(|| detail.episodes_aired.filter(|&e| e > 0));
    let release_type = detail
        .kind
        .as_deref()
        .map(map_shikimori_kind_label)
        .filter(|k| !k.is_empty())
        .map(str::to_string);
    let genres = detail
        .genres
        .into_iter()
        .filter_map(|g| {
            g.russian
                .filter(|s| !s.trim().is_empty())
                .or_else(|| g.name.filter(|s| !s.trim().is_empty()))
        })
        .collect();
    let (trailer_url, trailer_watch_url) = pick_best_trailer(&detail.videos);
    let title = detail
        .russian
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .or_else(|| {
            detail
                .name
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_string)
        });
    let english_title = detail
        .english
        .iter()
        .flatten()
        .map(|s| s.trim())
        .find(|s| !s.is_empty())
        .map(str::to_string)
        .or_else(|| {
            detail
                .name
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_string)
        });

    if description.is_none() {
        if let Some(ref t) = title {
            if let Some(al) = find_best_aniliberty_match(t, english_title.as_deref(), year) {
                description = sanitize_description(al.description.as_deref());
            }
        }
    }

    Ok(FetchedMetadata {
        shikimori_id: Some(id),
        title,
        english_title,
        poster_url,
        thumb_url,
        description,
        episodes_total,
        episodes_aired: detail.episodes_aired,
        year,
        genres,
        release_type,
        age_rating: None,
        trailer_url,
        trailer_watch_url,
    })
}

pub fn fetch_anime_metadata(
    title: &str,
    english_title: Option<&str>,
    source: AnimeSource,
    id: u64,
    existing_shikimori_id: Option<u64>,
    expected_year: Option<u32>,
) -> Result<FetchedMetadata, String> {
    let franchise_base = crate::storage::extract_franchise_name(title);
    let franchise_alt = (!franchise_base.is_empty()
        && !franchise_base.eq_ignore_ascii_case(title.trim()))
    .then_some(franchise_base.as_str());

    let mut target_sh_id = existing_shikimori_id
        .filter(|&v| v > 0)
        .or_else(|| {
            if source == AnimeSource::Shikimori && id > 0 {
                Some(id)
            } else {
                None
            }
        })
        .or_else(|| find_shikimori_id_by_query(title, expected_year))
        .or_else(|| english_title.and_then(|q| find_shikimori_id_by_query(q, expected_year)))
        .or_else(|| franchise_alt.and_then(|q| find_shikimori_id_by_query(q, expected_year)));

    let best_al = find_best_aniliberty_match(title, english_title, expected_year);
    if target_sh_id.is_none() {
        if let Some(ref al) = best_al {
            if let Some(al_sh_id) = al.effective_shikimori_id() {
                target_sh_id = Some(al_sh_id);
            } else if let Some(ref al_eng) = al.name.english {
                target_sh_id = find_shikimori_id_by_query(al_eng, expected_year.or(al.year));
            }
        }
    }

    if let Some(sh_id) = target_sh_id {
        if let Ok(meta) = fetch_shikimori_details(sh_id) {
            return Ok(meta);
        }
    }

    if let Some(best) = best_al {
        return Ok(FetchedMetadata {
            shikimori_id: best.effective_shikimori_id(),
            title: Some(best.display_title().to_string()),
            english_title: best.name.english.clone(),
            poster_url: best.poster_full_url(),
            thumb_url: best.poster_thumb_url(),
            description: best
                .description
                .as_deref()
                .map(clean_markup)
                .filter(|s| !s.trim().is_empty()),
            episodes_total: best.episodes_total,
            episodes_aired: None,
            year: best.year,
            genres: best.genres,
            release_type: best.release_type.and_then(|t| t.description.or(t.value)),
            age_rating: best.age_rating.and_then(|a| a.label),
            trailer_url: None,
            trailer_watch_url: None,
        });
    }

    Err("Метаданные не найдены".to_string())
}

fn parse_anilibria_v3_episodes(body: &str) -> Result<Vec<AnimeEpisode>, String> {
    let root = serde_json::from_str::<serde_json::Value>(body)
        .map_err(|e| format!("Ошибка разбора JSON AniLibria v3: {e}"))?;
    let player = root
        .get("player")
        .ok_or_else(|| "В ответе AniLibria v3 нет блока player".to_string())?;
    let host = player
        .get("host")
        .and_then(|v| v.as_str())
        .map(|s| s.trim().trim_end_matches('/'))
        .filter(|s| !s.is_empty())
        .unwrap_or("cache.libria.fun");
    let host_prefix = if host.starts_with("http://") || host.starts_with("https://") {
        host.to_string()
    } else {
        format!("https://{host}")
    };
    let normalize_hls = |raw: Option<&str>| -> Option<String> {
        let s = raw?.trim();
        if s.is_empty() {
            return None;
        }
        if s.starts_with("http://") || s.starts_with("https://") {
            Some(s.to_string())
        } else if s.starts_with('/') {
            Some(format!("{host_prefix}{s}"))
        } else {
            Some(format!("{host_prefix}/{s}"))
        }
    };
    let parse_skip = |skips: Option<&serde_json::Value>, key: &str| -> Option<crate::models::EpisodeTimeRange> {
        let arr = skips?.get(key)?.as_array()?;
        if arr.len() < 2 {
            return None;
        }
        let s = arr[0].as_f64()?;
        let e = arr[1].as_f64()?;
        if e > s {
            Some(crate::models::EpisodeTimeRange {
                start: Some(s),
                stop: Some(e),
            })
        } else {
            None
        }
    };

    let list_val = player
        .get("list")
        .ok_or_else(|| "У релиза AniLibria v3 нет списка серий".to_string())?;
    let mut items: Vec<&serde_json::Value> = Vec::new();
    if let Some(map) = list_val.as_object() {
        for v in map.values() {
            items.push(v);
        }
    } else if let Some(arr) = list_val.as_array() {
        for v in arr {
            items.push(v);
        }
    }

    let mut episodes = Vec::with_capacity(items.len());
    for item in items {
        let hls = item.get("hls");
        let hls_1080 = normalize_hls(hls.and_then(|h| h.get("fhd")).and_then(|v| v.as_str()));
        let hls_720 = normalize_hls(hls.and_then(|h| h.get("hd")).and_then(|v| v.as_str()));
        let hls_480 = normalize_hls(hls.and_then(|h| h.get("sd")).and_then(|v| v.as_str()));
        if hls_1080.is_none() && hls_720.is_none() && hls_480.is_none() {
            continue;
        }
        let ordinal = item
            .get("episode")
            .and_then(|v| v.as_f64())
            .or_else(|| item.get("ordinal").and_then(|v| v.as_f64()));
        let name = item
            .get("name")
            .and_then(|v| v.as_str())
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty());
        let skips = item.get("skips");
        let duration = item.get("duration").and_then(|v| v.as_f64());
        episodes.push(AnimeEpisode {
            ordinal: ordinal.map(|v| v as f32),
            name,
            hls_480,
            hls_720,
            hls_1080,
            opening: parse_skip(skips, "opening"),
            ending: parse_skip(skips, "ending"),
            skips: None,
            duration,
        });
    }
    episodes.sort_by(|a, b| {
        a.ordinal
            .unwrap_or(0.0)
            .partial_cmp(&b.ordinal.unwrap_or(0.0))
            .unwrap_or(std::cmp::Ordering::Equal)
    });
    if episodes.is_empty() {
        Err("У релиза AniLibria v3 нет доступных HLS-потоков".to_string())
    } else {
        Ok(episodes)
    }
}

pub fn fetch_aniliberty_episodes(
    title: &str,
    english_title: Option<&str>,
    source: AnimeSource,
    id: u64,
) -> Result<Vec<AnimeEpisode>, String> {
    let al_id = if source == AnimeSource::AniLiberty && id > 0 {
        id
    } else {
        find_best_aniliberty_match(title, english_title, None)
            .map(|r| r.id)
            .ok_or_else(|| "Релиз не найден на AniLiberty".to_string())?
    };

    let url = format!("{BASE_URL}/api/v1/anime/releases/{al_id}");
    let primary_err = match get_json_text(&url) {
        Ok(body) => match serde_json::from_str::<AniLibertyReleaseDetail>(&body) {
            Ok(detail) => {
                let playable: Vec<AnimeEpisode> = detail
                    .episodes
                    .into_iter()
                    .filter(|ep| ep.hls_1080.is_some() || ep.hls_720.is_some() || ep.hls_480.is_some())
                    .collect();
                if !playable.is_empty() {
                    return Ok(playable);
                }
                "У релиза AniLiberty нет доступных HLS-потоков".to_string()
            }
            Err(e) => format!("Ошибка разбора серий AniLiberty: {e}"),
        },
        Err(e) => e,
    };

    let v3_url = format!("{ANILIBRIA_V3_BASE_URL}/v3/title?id={al_id}");
    if let Ok(v3_body) = get_json_text(&v3_url) {
        if let Ok(eps) = parse_anilibria_v3_episodes(&v3_body) {
            return Ok(eps);
        }
    }

    Err(primary_err)
}

/// Strips Shikimori BBCode (`[character=1]...[/character]`, `[b]...[/b]`) and HTML tags (`<br>`, `<a ...>`).
pub fn clean_markup(input: &str) -> String {
    let with_newlines = input
        .replace("<br>", "\n")
        .replace("<br/>", "\n")
        .replace("<br />", "\n")
        .replace("\r\n", "\n");

    let mut out = String::with_capacity(with_newlines.len());
    let mut chars = with_newlines.chars().peekable();

    while let Some(c) = chars.next() {
        if c == '<' {
            for ch in chars.by_ref() {
                if ch == '>' {
                    break;
                }
            }
            continue;
        }
        if c == '[' {
            // Check if it looks like a BBCode tag (starts with `/` or ASCII letters)
            let is_bbcode = chars
                .peek()
                .map(|&next| next == '/' || next.is_ascii_alphabetic())
                .unwrap_or(false);
            if is_bbcode {
                let mut tag_buf = String::new();
                let mut closed = false;
                for ch in chars.by_ref() {
                    if ch == ']' {
                        closed = true;
                        break;
                    }
                    tag_buf.push(ch);
                }
                if !closed {
                    out.push('[');
                    out.push_str(&tag_buf);
                }
                continue;
            }
        }
        out.push(c);
    }

    let decoded = out
        .replace("&quot;", "\"")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&nbsp;", " ")
        .replace("&mdash;", "—")
        .replace("&ndash;", "–")
        .replace("&laquo;", "«")
        .replace("&raquo;", "»")
        .replace("&hellip;", "…");

    let mut collapsed = String::with_capacity(decoded.len());
    let mut newline_run = 0u32;
    for ch in decoded.chars() {
        if ch == '\n' {
            newline_run += 1;
            if newline_run <= 2 {
                collapsed.push(ch);
            }
        } else {
            newline_run = 0;
            collapsed.push(ch);
        }
    }
    collapsed.trim().to_string()
}

pub fn sanitize_description(raw: Option<&str>) -> Option<String> {
    let cleaned = clean_markup(raw?);
    if cleaned.is_empty() {
        return None;
    }
    let normalized = cleaned
        .trim()
        .trim_end_matches(|c: char| matches!(c, '.' | '!' | ':' | ' '))
        .to_lowercase();
    if matches!(
        normalized.as_str(),
        ""
            | "нет описания"
            | "описание отсутствует"
            | "отсутствует описание"
            | "без описания"
            | "no description"
            | "no synopsis"
            | "n/a"
            | "none"
            | "-"
    ) {
        None
    } else {
        Some(cleaned)
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KodikTranslation {
    pub title: String,
    pub embed_url: String,
    #[serde(default)]
    pub translation_id: Option<String>,
    pub episodes_count: u32,
    pub is_subtitles: bool,
    pub is_movie: bool,
    pub is_fallback_find_player: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct KodikCatalog {
    pub browser_url: String,
    pub translations: Vec<KodikTranslation>,
}

pub fn is_kodik_blocked_html(html: &str) -> bool {
    let lower = html.to_lowercase();
    if lower.contains("плеер не найден")
        || lower.contains("player not found")
        || lower.contains("видео не найдено")
        || lower.contains("ничего не найдено")
        || lower.contains("контент не найден")
        || lower.contains("error code:")
        || lower.contains("error code")
        || lower.contains("видео недоступно")
        || lower.contains("видео запрещено")
        || lower.contains("запрещено к просмотру")
        || lower.contains("недоступно в вашей стране")
        || lower.contains("доступ ограничен")
        || lower.contains("video not found")
        || lower.contains("blocked in your country")
    {
        return true;
    }
    html.len() < 2000
        && !lower.contains("<iframe")
        && !lower.contains("translations-box")
        && !lower.contains("serial-translations-box")
        && !lower.contains("movie-translations-box")
        && !lower.contains("videoinfo")
        && !lower.contains("/serial/")
        && !lower.contains("/video/")
}

#[allow(dead_code)]
fn has_kodik_player_content(html: &str) -> bool {
    if is_kodik_blocked_html(html) {
        return false;
    }
    let lower = html.to_lowercase();
    lower.contains("translations-box")
        || lower.contains("serial-translations-box")
        || lower.contains("movie-translations-box")
        || lower.contains("videoinfo")
        || lower.contains("play_button")
        || lower.contains("fp-player")
        || lower.contains("<video")
        || lower.contains("/serial/")
        || lower.contains("/video/")
}

fn decode_html_entities(s: &str) -> String {
    s.replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&nbsp;", " ")
}

fn extract_attr(tag: &str, attr_name: &str) -> Option<String> {
    let lower = tag.to_lowercase();
    let needle = attr_name.to_lowercase();
    let mut offset = 0usize;
    while let Some(pos) = lower[offset..].find(&needle) {
        let abs = offset + pos;
        let prev_ok = abs == 0
            || tag.as_bytes()[abs - 1].is_ascii_whitespace()
            || tag.as_bytes()[abs - 1] == b'<';
        let after_name = &tag[abs + needle.len()..];
        let trimmed = after_name.trim_start();
        if prev_ok && trimmed.starts_with('=') {
            let after_eq = trimmed[1..].trim_start();
            let mut chars = after_eq.chars();
            if let Some(quote) = chars.next() {
                if quote == '"' || quote == '\'' {
                    let rest = &after_eq[quote.len_utf8()..];
                    if let Some(end_q) = rest.find(quote) {
                        return Some(decode_html_entities(&rest[..end_q]));
                    }
                } else {
                    let val: String = after_eq
                        .chars()
                        .take_while(|c| !c.is_whitespace() && *c != '>')
                        .collect();
                    if !val.is_empty() {
                        return Some(decode_html_entities(&val));
                    }
                }
            }
        }
        offset = abs + needle.len();
    }
    None
}

fn strip_html_tags(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut in_tag = false;
    for c in s.chars() {
        match c {
            '<' => in_tag = true,
            '>' => in_tag = false,
            _ if !in_tag => out.push(c),
            _ => {}
        }
    }
    decode_html_entities(&out)
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
}

fn is_html_tag_name(rest: &str, name: &str) -> bool {
    rest.strip_prefix(name)
        .and_then(|after| after.bytes().next())
        .map(|b| b.is_ascii_whitespace() || b == b'>' || b == b'/')
        .unwrap_or(false)
}

fn skip_html_tag_block<'a>(lower: &'a str, start: usize, tag_name: &str) -> Option<usize> {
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

fn extract_select_block<'a>(html: &'a str, marker_class: &str) -> Option<&'a str> {
    let lower = html.to_lowercase();
    let needle = marker_class.to_lowercase();
    let mut pos = 0usize;
    let len = lower.len();
    while pos < len {
        let Some(rel) = lower[pos..].find('<') else {
            break;
        };
        let lt = pos + rel;
        let rest = &lower[lt..];
        if is_html_tag_name(rest, "<style") {
            pos = skip_html_tag_block(&lower, lt, "style").unwrap_or(len);
            continue;
        }
        if is_html_tag_name(rest, "<script") {
            pos = skip_html_tag_block(&lower, lt, "script").unwrap_or(len);
            continue;
        }
        if rest.starts_with("<!--") {
            pos = lower[lt + 4..].find("-->").map(|e| lt + 4 + e + 3).unwrap_or(len);
            continue;
        }
        let Some(gt_rel) = html[lt..].find('>') else {
            break;
        };
        let tag_end = lt + gt_rel + 1;
        let tag = &html[lt..tag_end];
        if !tag.starts_with("</") {
            if let Some(cls) = extract_attr(tag, "class") {
                if cls.to_lowercase().contains(&needle) {
                    let after_marker = &html[lt..];
                    let after_marker_lower = &lower[lt..];
                    let select_start = after_marker_lower.find("<select")?;
                    let select_rest = &after_marker[select_start..];
                    let select_rest_lower = &after_marker_lower[select_start..];
                    let select_end = select_rest_lower.find("</select>")?;
                    return Some(&select_rest[..select_end + "</select>".len()]);
                }
            }
        }
        pos = tag_end;
    }
    None
}

pub fn parse_kodik_translations_html(html: &str, host_origin: &str) -> (Vec<KodikTranslation>, u32) {
    let normalized_origin = normalize_kodik_url(host_origin);
    let origin = normalized_origin.trim_end_matches('/');
    let mut max_episodes = 0u32;

    if let Some(series_block) = extract_select_block(html, "serial-series-box") {
        let lower_block = series_block.to_lowercase();
        let mut idx = 0usize;
        while let Some(pos) = lower_block[idx..].find("<option") {
            let abs = idx + pos;
            if let Some(tag_end) = series_block[abs..].find('>') {
                let tag = &series_block[abs..abs + tag_end + 1];
                if let Some(val) = extract_attr(tag, "value") {
                    if let Ok(num) = val.trim().parse::<u32>() {
                        max_episodes = max_episodes.max(num);
                    }
                }
                idx = abs + tag_end + 1;
            } else {
                break;
            }
        }
    }

    let mut blocks: Vec<(&str, bool)> = Vec::new();
    if let Some(b) = extract_select_block(html, "serial-translations-box") {
        blocks.push((b, false));
    }
    if let Some(b) = extract_select_block(html, "movie-translations-box") {
        blocks.push((b, true));
    }
    if blocks.is_empty() {
        if let Some(b) = extract_select_block(html, "translations-box") {
            blocks.push((b, false));
        }
    }

    let mut translations = Vec::new();
    let mut seen_keys = HashSet::new();

    for (block, default_is_movie) in blocks {
        let lower_block = block.to_lowercase();
        let mut idx = 0usize;
        while let Some(pos) = lower_block[idx..].find("<option") {
            let abs = idx + pos;
            let Some(tag_end) = block[abs..].find('>') else {
                break;
            };
            let tag = &block[abs..abs + tag_end + 1];
            let after_tag = abs + tag_end + 1;
            let close_opt = lower_block[after_tag..]
                .find("</option>")
                .map(|c| after_tag + c)
                .unwrap_or(block.len());
            let inner_text = strip_html_tags(&block[after_tag..close_opt]);
            idx = (close_opt + "</option>".len()).min(block.len());

            let translation_id = extract_attr(tag, "value")
                .or_else(|| extract_attr(tag, "data-translation-id"))
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty());

            let media_id = extract_attr(tag, "data-media-id")
                .or_else(|| extract_attr(tag, "data-id"))
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty());
            let media_hash = extract_attr(tag, "data-media-hash")
                .or_else(|| extract_attr(tag, "data-hash"))
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty());
            let (Some(mid), Some(mhash)) = (media_id, media_hash) else {
                continue;
            };

            let media_type = extract_attr(tag, "data-media-type")
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| {
                    if default_is_movie {
                        "video".to_string()
                    } else {
                        "serial".to_string()
                    }
                });

            let tr_type = extract_attr(tag, "data-translation-type")
                .unwrap_or_default()
                .to_lowercase();
            let is_subtitles = tr_type.contains("sub");

            let opt_eps = extract_option_episodes_count(&inner_text);
            if let Some(n) = opt_eps {
                max_episodes = max_episodes.max(n);
            }

            let raw_title = extract_attr(tag, "data-title")
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
                .unwrap_or(inner_text);
            let mut title = if raw_title.is_empty() {
                format!("Озвучка #{mid}")
            } else {
                raw_title
            };
            if is_subtitles && !title.to_lowercase().contains("субтит") {
                title.push_str(" (Субтитры)");
            }

            let embed_url = format!("{origin}/{media_type}/{mid}/{mhash}/720p");
            let dedup_key = format!("{mid}:{mhash}:{embed_url}");
            if !seen_keys.insert(dedup_key) {
                continue;
            }

            let is_movie = default_is_movie || media_type == "video";
            translations.push(KodikTranslation {
                title,
                embed_url,
                translation_id,
                episodes_count: if is_movie {
                    1
                } else {
                    opt_eps.unwrap_or(max_episodes)
                },
                is_subtitles,
                is_movie,
                is_fallback_find_player: false,
            });
        }
    }

    (translations, max_episodes)
}

fn extract_option_episodes_count(text: &str) -> Option<u32> {
    let lower = text.to_lowercase();
    let bytes = lower.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() {
        if bytes[i].is_ascii_digit() {
            let start = i;
            while i < bytes.len() && bytes[i].is_ascii_digit() {
                i += 1;
            }
            let after = lower[i..].trim_start();
            if after.starts_with("эп") || after.starts_with("сер") || after.starts_with("ep") {
                if let Ok(n) = lower[start..i].parse::<u32>() {
                    if n > 0 && n < 5000 {
                        return Some(n);
                    }
                }
            }
        } else {
            i += 1;
        }
    }
    None
}

#[allow(dead_code)]
fn extract_first_iframe_src(html: &str) -> Option<String> {
    let lower = html.to_lowercase();
    let mut offset = 0usize;
    let mut first_valid: Option<String> = None;
    while let Some(pos) = lower[offset..].find("<iframe") {
        let abs = offset + pos;
        let Some(end) = html[abs..].find('>') else {
            break;
        };
        let tag = &html[abs..abs + end + 1];
        offset = abs + end + 1;
        if let Some(raw_src) = extract_attr(tag, "src") {
            let src = raw_src.trim();
            let normalized = if src.starts_with("//") {
                Some(format!("https:{src}"))
            } else if src.starts_with("http://") || src.starts_with("https://") {
                Some(src.to_string())
            } else {
                None
            };
            if let Some(url) = normalized {
                let u_low = url.to_lowercase();
                if u_low.contains("kodik")
                    || u_low.contains("aniqit")
                    || u_low.contains("/serial/")
                    || u_low.contains("/video/")
                    || u_low.contains("/seria/")
                {
                    return Some(url);
                }
                if first_valid.is_none() {
                    first_valid = Some(url);
                }
            }
        }
    }
    first_valid
}

#[allow(dead_code)]
pub fn is_any_kodik_host(host: &str) -> bool {
    let h = host.trim().to_ascii_lowercase();
    let h = h.split(':').next().unwrap_or(&h);
    matches!(
        h,
        "kodik.ydns.eu"
            | "www.kodik.ydns.eu"
            | "kodikplayer.com"
            | "www.kodikplayer.com"
            | "kodik.cc"
            | "www.kodik.cc"
            | "aniqit.com"
            | "www.aniqit.com"
    )
}

pub fn normalize_kodik_url(url: &str) -> String {
    let trimmed = url.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    if trimmed.starts_with("//") {
        format!("https:{trimmed}")
    } else {
        trimmed.to_string()
    }
}

/// Builds the working Kodik widget URL for all seasons (1st, 2nd, 3rd, 4th+):
/// `https://kodik.ydns.eu/?shikimoriID=<numericId>&noEmbed`.
pub fn kodik_widget_url(numeric_id: u64) -> String {
    format!("{KODIK_WIDGET_BASE_URL}/?shikimoriID={numeric_id}&noEmbed")
}

#[allow(dead_code)]
pub fn default_kodik_catalog(shikimori_id: u64) -> KodikCatalog {
    let url = kodik_widget_url(shikimori_id);
    KodikCatalog {
        browser_url: url.clone(),
        translations: vec![KodikTranslation {
            title: "Kodik (Все озвучки)".to_string(),
            embed_url: url,
            translation_id: None,
            episodes_count: 0,
            is_subtitles: false,
            is_movie: false,
            is_fallback_find_player: true,
        }],
    }
}

/// Strips non-numeric prefixes/slugs from Shikimori IDs (e.g. "x1519-black-lagoon" -> "1519", "x1519" -> "1519").
pub fn normalize_kodik_shikimori_id(raw: &str) -> String {
    raw.trim()
        .chars()
        .skip_while(|c| !c.is_ascii_digit())
        .take_while(|c| c.is_ascii_digit())
        .collect()
}

/// Cleans Russian titles for Kodik text search by removing guillemets and quotes.
pub fn clean_russian_title_for_kodik(raw: &str) -> String {
    let replaced: String = raw
        .chars()
        .map(|c| match c {
            '«' | '»' | '"' | '„' | '“' | '”' => ' ',
            _ => c,
        })
        .collect();
    replaced.split_whitespace().collect::<Vec<_>>().join(" ")
}

fn parse_roman_season(token: &str) -> Option<u32> {
    match token.to_ascii_lowercase().as_str() {
        "ii" => Some(2),
        "iii" => Some(3),
        "iv" => Some(4),
        "v" => Some(5),
        "vi" => Some(6),
        "vii" => Some(7),
        "viii" => Some(8),
        "ix" => Some(9),
        "x" => Some(10),
        _ => None,
    }
}

fn parse_ordinal_number(token: &str) -> Option<u32> {
    let low = token.to_ascii_lowercase();
    for suffix in ["st", "nd", "rd", "th", "-й", "й", "-я", "я"] {
        if let Some(num_part) = low.strip_suffix(suffix) {
            if !num_part.is_empty() && num_part.bytes().all(|b| b.is_ascii_digit()) {
                return num_part.parse::<u32>().ok().filter(|&n| (1..=30).contains(&n));
            }
        }
    }
    None
}

fn strip_brackets_from_title(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut round_depth = 0usize;
    let mut square_depth = 0usize;
    let mut cjk_depth = 0usize;
    for ch in raw.chars() {
        match ch {
            '(' => round_depth += 1,
            ')' => round_depth = round_depth.saturating_sub(1),
            '[' => square_depth += 1,
            ']' => square_depth = square_depth.saturating_sub(1),
            '【' => cjk_depth += 1,
            '】' => cjk_depth = cjk_depth.saturating_sub(1),
            _ if round_depth == 0 && square_depth == 0 && cjk_depth == 0 => out.push(ch),
            _ => {}
        }
    }
    out
}

/// Extracts target season/part number from a title:
/// `2nd Season`, `3rd Season`, `4th Season`, `5th Season`, `Season N`, `Part N`,
/// `ТВ-N`, `Сезон N`, `Часть N`, or trailing Roman numerals `II`, `III`, `IV`, `V`.
#[allow(dead_code)]
pub fn extract_target_season(title: &str) -> Option<u32> {
    let lower = title.to_lowercase();
    let tokens: Vec<String> = lower
        .split(|c: char| !c.is_alphanumeric() && c != '-')
        .map(|s| s.trim_matches('-').to_string())
        .filter(|s| !s.is_empty())
        .collect();

    for i in 0..tokens.len() {
        let tok = tokens[i].as_str();
        let next = tokens.get(i + 1).map(|s| s.as_str());

        // "ТВ-2", "TV-3", "ТВ2", "TV3"
        for prefix in ["тв-", "tv-", "тв", "tv"] {
            if let Some(rest) = tok.strip_prefix(prefix) {
                if !rest.is_empty() && rest.bytes().all(|b| b.is_ascii_digit()) {
                    if let Ok(n) = rest.parse::<u32>() {
                        if (1..=30).contains(&n) {
                            return Some(n);
                        }
                    }
                }
            }
        }

        // "Season 2", "Part 2", "Сезон 2", "Часть 2", "ТВ 2", "TV 2"
        if matches!(tok, "season" | "part" | "cour" | "сезон" | "часть" | "тв" | "tv") {
            if let Some(nxt) = next {
                if let Ok(n) = nxt.parse::<u32>() {
                    if (1..=30).contains(&n) {
                        return Some(n);
                    }
                }
            }
        }

        // "2nd Season", "3rd Season", "2-й сезон", "2 сезон", "2 часть"
        if let Some(nxt) = next {
            if matches!(nxt, "season" | "сезон" | "часть" | "part") {
                if let Some(n) = parse_ordinal_number(tok)
                    .or_else(|| tok.parse::<u32>().ok().filter(|&n| (1..=30).contains(&n)))
                {
                    return Some(n);
                }
            }
        }

        // Standalone "s2", "s3", "s4", "s5"
        if let Some(rest) = tok.strip_prefix('s') {
            if !rest.is_empty() && rest.bytes().all(|b| b.is_ascii_digit()) {
                if let Ok(n) = rest.parse::<u32>() {
                    if (2..=30).contains(&n) {
                        return Some(n);
                    }
                }
            }
        }
    }

    // Trailing Roman numeral (II, III, IV, V...) or trailing season digit (2..=9) outside brackets
    let without_brackets = strip_brackets_from_title(title);
    let clean_tokens: Vec<&str> = without_brackets
        .split(|c: char| !c.is_alphanumeric())
        .filter(|s| !s.is_empty())
        .collect();
    if clean_tokens.len() >= 2 {
        if let Some(&last) = clean_tokens.last() {
            if let Some(roman) = parse_roman_season(last) {
                return Some(roman);
            }
            if last.len() == 1 && last.bytes().all(|b| b.is_ascii_digit()) {
                if let Ok(n) = last.parse::<u32>() {
                    if (2..=9).contains(&n) {
                        return Some(n);
                    }
                }
            }
        }
    }

    None
}

/// Builds a base franchise title by stripping brackets `[ТВ-2]`, `(2024)`, subtitles after `:`,
/// and season/part indicators (`2nd Season`, `Season N`, `Part N`, `ТВ-N`, `Сезон N`, `Часть N`, `II`..`V`).
pub fn build_base_franchise_title(raw: &str) -> String {
    let no_brackets = strip_brackets_from_title(raw);
    let cleaned_quotes = clean_russian_title_for_kodik(&no_brackets);

    // Strip subtitle after `:` while preserving short prefixes like "Re:Zero"
    let without_subtitle = if let Some(idx) = cleaned_quotes.find(": ") {
        cleaned_quotes[..idx].trim().to_string()
    } else if let Some(idx) = cleaned_quotes.find(':') {
        let prefix = cleaned_quotes[..idx].trim();
        if prefix.chars().count() >= 4 {
            prefix.to_string()
        } else {
            cleaned_quotes.clone()
        }
    } else {
        cleaned_quotes.clone()
    };

    let raw_words: Vec<&str> = without_subtitle.split_whitespace().collect();
    let mut kept: Vec<&str> = Vec::with_capacity(raw_words.len());

    let mut i = 0;
    while i < raw_words.len() {
        let w_clean = raw_words[i]
            .trim_matches(|c: char| !c.is_alphanumeric() && c != '-')
            .to_lowercase();
        let next_clean = raw_words
            .get(i + 1)
            .map(|w| {
                w.trim_matches(|c: char| !c.is_alphanumeric() && c != '-')
                    .to_lowercase()
            })
            .unwrap_or_default();

        let is_tv_dash_num = ["тв-", "tv-", "тв", "tv"].iter().any(|p| {
            w_clean
                .strip_prefix(p)
                .is_some_and(|r| !r.is_empty() && r.bytes().all(|b| b.is_ascii_digit()))
        });
        let is_keyword_num = matches!(
            w_clean.as_str(),
            "season" | "part" | "cour" | "сезон" | "часть" | "тв" | "tv"
        ) && !next_clean.is_empty()
            && next_clean.bytes().all(|b| b.is_ascii_digit());
        let is_num_keyword = matches!(next_clean.as_str(), "season" | "сезон" | "часть" | "part")
            && (parse_ordinal_number(&w_clean).is_some()
                || (!w_clean.is_empty() && w_clean.bytes().all(|b| b.is_ascii_digit())));
        let is_short_season = w_clean
            .strip_prefix('s')
            .is_some_and(|r| !r.is_empty() && r.bytes().all(|b| b.is_ascii_digit()));

        if !kept.is_empty() && (is_tv_dash_num || is_keyword_num || is_num_keyword || is_short_season)
        {
            break;
        }
        kept.push(raw_words[i]);
        i += 1;
    }

    // Pop trailing Roman numerals (II..X) or single season digit (2..=9) if preceded by franchise words
    while kept.len() >= 2 {
        let last_clean = kept
            .last()
            .unwrap()
            .trim_matches(|c: char| !c.is_alphanumeric())
            .to_lowercase();
        let is_trailing_roman = parse_roman_season(&last_clean).is_some();
        let is_trailing_digit = last_clean.len() == 1
            && last_clean.bytes().all(|b| b.is_ascii_digit())
            && last_clean.parse::<u32>().is_ok_and(|n| (2..=9).contains(&n));
        if is_trailing_roman || is_trailing_digit {
            kept.pop();
        } else {
            break;
        }
    }

    kept.join(" ")
        .trim_end_matches(|c: char| matches!(c, ':' | '-' | '–' | '—' | '/' | ',' | '.'))
        .trim()
        .to_string()
}

#[allow(dead_code)]
fn json_val_to_u32(val: Option<&serde_json::Value>) -> Option<u32> {
    let v = val?;
    v.as_u64()
        .map(|n| n as u32)
        .or_else(|| v.as_str().and_then(|s| s.trim().parse::<u32>().ok()))
}

#[allow(dead_code)]
fn json_val_to_clean_id(val: Option<&serde_json::Value>) -> String {
    let Some(v) = val else {
        return String::new();
    };
    if let Some(n) = v.as_u64() {
        return n.to_string();
    }
    if let Some(s) = v.as_str() {
        return normalize_kodik_shikimori_id(s);
    }
    String::new()
}

#[allow(dead_code)]
#[derive(Deserialize)]
struct KodikApiResponse {
    #[serde(default)]
    results: Vec<KodikApiItem>,
}

#[allow(dead_code)]
#[derive(Deserialize, Default)]
struct KodikMaterialData {
    #[serde(default)]
    shikimori_id: Option<serde_json::Value>,
    #[serde(default)]
    year: Option<serde_json::Value>,
}

#[allow(dead_code)]
#[derive(Deserialize)]
struct KodikApiItem {
    #[serde(default)]
    link: String,
    #[serde(rename = "type", default)]
    media_type: String,
    #[serde(default)]
    title: String,
    #[serde(default)]
    title_orig: String,
    #[serde(default)]
    year: Option<serde_json::Value>,
    #[serde(default)]
    last_season: Option<serde_json::Value>,
    #[serde(default)]
    episodes_count: Option<u32>,
    #[serde(default)]
    last_episode: Option<u32>,
    #[serde(default)]
    shikimori_id: Option<serde_json::Value>,
    #[serde(default)]
    material_data: Option<KodikMaterialData>,
    #[serde(default)]
    translation: Option<KodikApiTranslation>,
    #[serde(default)]
    seasons: Option<serde_json::Map<String, serde_json::Value>>,
}

#[allow(dead_code)]
#[derive(Deserialize)]
struct KodikApiTranslation {
    #[serde(default)]
    id: u64,
    #[serde(default)]
    title: String,
    #[serde(rename = "type", default)]
    tr_type: String,
}

#[allow(dead_code)]
fn kodik_item_shikimori_id(item: &KodikApiItem) -> String {
    let from_mat = item
        .material_data
        .as_ref()
        .map(|m| json_val_to_clean_id(m.shikimori_id.as_ref()))
        .unwrap_or_default();
    if !from_mat.is_empty() {
        from_mat
    } else {
        json_val_to_clean_id(item.shikimori_id.as_ref())
    }
}

#[allow(dead_code)]
fn kodik_item_year(item: &KodikApiItem) -> Option<u32> {
    item.material_data
        .as_ref()
        .and_then(|m| json_val_to_u32(m.year.as_ref()))
        .or_else(|| json_val_to_u32(item.year.as_ref()))
}

#[allow(dead_code)]
fn kodik_item_season(item: &KodikApiItem) -> Option<u32> {
    json_val_to_u32(item.last_season.as_ref())
        .or_else(|| extract_target_season(&item.title_orig))
        .or_else(|| extract_target_season(&item.title))
}

#[allow(dead_code)]
fn kodik_item_has_season(item: &KodikApiItem, target_season: u32) -> bool {
    let key = target_season.to_string();
    item.seasons
        .as_ref()
        .is_some_and(|map| map.contains_key(&key))
}

#[allow(dead_code)]
fn kodik_item_season_count(item: &KodikApiItem) -> usize {
    item.seasons.as_ref().map(|m| m.len()).unwrap_or(0)
}

#[allow(dead_code)]
fn kodik_item_season_link_and_eps(
    item: &KodikApiItem,
    target_season: u32,
) -> (Option<String>, Option<u32>) {
    let key = target_season.to_string();
    let Some(season_val) = item.seasons.as_ref().and_then(|m| m.get(&key)) else {
        return (None, None);
    };
    let Some(obj) = season_val.as_object() else {
        return (None, None);
    };
    let link = obj
        .get("link")
        .and_then(|v| v.as_str())
        .map(normalize_kodik_url)
        .filter(|s| !s.is_empty());
    let eps = obj
        .get("episodes")
        .and_then(|v| v.as_object())
        .map(|m| m.len() as u32)
        .filter(|&n| n > 0);
    (link, eps)
}

#[allow(dead_code)]
fn append_kodik_season_param(url: &str, season: u32) -> String {
    if url.to_ascii_lowercase().contains("season=") {
        return url.to_string();
    }
    let sep = if url.contains('?') { '&' } else { '?' };
    let with_season = format!("{url}{sep}season={season}");
    if with_season.to_ascii_lowercase().contains("episode=") {
        with_season
    } else {
        format!("{with_season}&episode=1")
    }
}

#[allow(dead_code)]
fn score_kodik_item(
    item: &KodikApiItem,
    target_sh_id: &str,
    target_season: Option<u32>,
    target_year: Option<u32>,
) -> i32 {
    let mut score = 0i32;

    // Priority 1: exact material_data.shikimori_id / shikimori_id match
    let item_sh_id = kodik_item_shikimori_id(item);
    if !target_sh_id.is_empty() && item_sh_id == target_sh_id {
        score += 10_000;
    }

    // Priority 2: season number match (last_season, title/title_orig, or `seasons` dict key)
    let item_last_season = json_val_to_u32(item.last_season.as_ref());
    let title_season = extract_target_season(&item.title);
    let orig_season = extract_target_season(&item.title_orig);
    let resolved_season = item_last_season.or(orig_season).or(title_season);
    let seasons_count = kodik_item_season_count(item);

    if let Some(ts) = target_season {
        let has_in_seasons = kodik_item_has_season(item, ts);
        let direct_match = item_last_season == Some(ts)
            || title_season == Some(ts)
            || orig_season == Some(ts);
        if direct_match {
            score += 1_000;
            if seasons_count <= 1 {
                score += 150;
            }
        } else if has_in_seasons {
            // Multi-season Kodik entry containing the requested season in its `seasons` dictionary
            score += 750;
        } else if let Some(other) = resolved_season {
            if other != ts {
                score -= 400;
            }
        } else if ts == 1 {
            score += 200;
        }
    } else if let Some(s) = resolved_season {
        if s == 1 {
            score += 100;
        } else {
            score -= 100;
        }
    } else {
        score += 100;
    }

    // Priority 3: release year match (material_data.year == anime.year)
    if let (Some(ty), Some(iy)) = (target_year, kodik_item_year(item)) {
        let diff = ty.abs_diff(iy);
        if diff == 0 {
            score += 300;
        } else if diff == 1 {
            score += 100;
        } else if diff >= 3 {
            score -= 150;
        }
    }

    score
}

#[allow(dead_code)]
fn kodik_items_to_translations(
    items: Vec<&KodikApiItem>,
    target_season: Option<u32>,
) -> Option<Vec<KodikTranslation>> {
    let mut translations = Vec::new();
    let mut seen = HashSet::new();

    for item in items {
        let mut embed_url = normalize_kodik_url(&item.link);
        if embed_url.is_empty() {
            continue;
        }
        let is_movie = item.media_type.eq_ignore_ascii_case("anime")
            || embed_url.to_lowercase().contains("/video/");

        let mut season_eps_override: Option<u32> = None;
        if let Some(ts) = target_season {
            if !is_movie && kodik_item_has_season(item, ts) {
                let is_multi_season = kodik_item_season_count(item) > 1
                    || json_val_to_u32(item.last_season.as_ref()) != Some(ts);
                let (season_link, season_eps) = kodik_item_season_link_and_eps(item, ts);
                if let Some(sl) = season_link {
                    embed_url = sl;
                }
                if is_multi_season || ts > 1 {
                    embed_url = append_kodik_season_param(&embed_url, ts);
                }
                season_eps_override = season_eps;
            }
        }

        let tr = item.translation.as_ref();
        let tr_id = tr.map(|t| t.id).unwrap_or(0);
        let tr_type = tr.map(|t| t.tr_type.to_lowercase()).unwrap_or_default();
        let is_subtitles = tr_type.contains("sub");
        let mut title = tr
            .map(|t| t.title.trim().to_string())
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| {
                if tr_id > 0 {
                    format!("Озвучка #{tr_id}")
                } else {
                    "Kodik".to_string()
                }
            });
        if is_subtitles && !title.to_lowercase().contains("субтит") {
            title.push_str(" (Субтитры)");
        }
        let dedup_key = format!("{tr_id}:{embed_url}");
        if !seen.insert(dedup_key) {
            continue;
        }
        let episodes_count = if is_movie {
            1
        } else {
            season_eps_override
                .or(item.episodes_count)
                .or(item.last_episode)
                .unwrap_or(0)
        };
        translations.push(KodikTranslation {
            title,
            embed_url,
            translation_id: (tr_id > 0).then(|| tr_id.to_string()),
            episodes_count,
            is_subtitles,
            is_movie,
            is_fallback_find_player: false,
        });
    }

    if translations.is_empty() {
        None
    } else {
        Some(translations)
    }
}

#[allow(dead_code)]
fn select_best_kodik_translations(
    results: &[KodikApiItem],
    target_sh_id: &str,
    target_season: Option<u32>,
    target_year: Option<u32>,
    pick_best_release: bool,
) -> Option<Vec<KodikTranslation>> {
    let valid: Vec<&KodikApiItem> = results
        .iter()
        .filter(|it| !normalize_kodik_url(&it.link).is_empty())
        .collect();
    if valid.is_empty() {
        return None;
    }

    if !pick_best_release {
        return kodik_items_to_translations(valid, target_season);
    }

    let scored: Vec<(&KodikApiItem, i32)> = valid
        .into_iter()
        .map(|it| (it, score_kodik_item(it, target_sh_id, target_season, target_year)))
        .collect();

    let (best_item, best_score) = scored
        .iter()
        .copied()
        .max_by_key(|&(_, sc)| sc)?;

    let best_sh_id = kodik_item_shikimori_id(best_item);
    let best_title_key = normalize_title_for_match(
        if !best_item.title_orig.trim().is_empty() {
            &best_item.title_orig
        } else {
            &best_item.title
        },
    );
    let best_season = kodik_item_season(best_item);
    let best_year = kodik_item_year(best_item);

    let group: Vec<&KodikApiItem> = scored
        .into_iter()
        .filter(|&(it, sc)| {
            if !best_sh_id.is_empty() {
                kodik_item_shikimori_id(it) == best_sh_id
            } else {
                let it_key = normalize_title_for_match(if !it.title_orig.trim().is_empty() {
                    &it.title_orig
                } else {
                    &it.title
                });
                sc == best_score
                    || (it_key == best_title_key
                        && kodik_item_season(it) == best_season
                        && kodik_item_year(it) == best_year)
            }
        })
        .map(|(it, _)| it)
        .collect();

    kodik_items_to_translations(group, target_season)
}

const KODIK_GET_PLAYER_API_URL: &str = "https://v1.kod-api.com/get-player";
const KODIK_ADD_PLAYER_TOKEN: &str = "447d179e875efe44217f20d1ee2146be";

/// Resolves the direct Kodik player embed URL (e.g. `https://kodikplayer.com/serial/...`)
/// so the iframe talks directly to our player shell via `window.parent.postMessage`,
/// instead of being trapped inside the `kodik.ydns.eu` double-iframe wrapper.
pub fn resolve_direct_kodik_embed_url(numeric_id: u64) -> Option<String> {
    if numeric_id == 0 {
        return None;
    }
    let url = format!(
        "{KODIK_GET_PLAYER_API_URL}?token={KODIK_ADD_PLAYER_TOKEN}&shikimoriID={numeric_id}&url=https://kodik.ydns.eu/&title=Kodik"
    );
    let body = get_json_text(&url).ok()?;
    let root = serde_json::from_str::<serde_json::Value>(&body).ok()?;
    let found = root.get("found").and_then(|v| v.as_bool()).unwrap_or(false);
    if !found {
        return None;
    }
    let raw_link = root.get("link").and_then(|v| v.as_str())?;
    let normalized = normalize_kodik_url(raw_link);
    if normalized.starts_with("http://") || normalized.starts_with("https://") {
        Some(normalized)
    } else {
        None
    }
}

#[allow(dead_code)]
pub fn fetch_kodik_catalog(shikimori_id: u64) -> Result<KodikCatalog, String> {
    fetch_kodik_catalog_with_titles(&shikimori_id.to_string(), None, None, None)
}

const KODIK_BROWSER_USER_AGENT: &str =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";

fn extract_url_origin(url: &str) -> String {
    let trimmed = url.trim();
    if let Some(pos) = trimmed.find("://") {
        let after_scheme = pos + 3;
        let end = trimmed[after_scheme..]
            .find(['/', '?', '#'])
            .map(|rel| after_scheme + rel)
            .unwrap_or(trimmed.len());
        return trimmed[..end].to_string();
    }
    "https://kodikplayer.com".to_string()
}

fn fetch_kodik_embed_html(embed_url: &str) -> Option<(String, String)> {
    let kodik_agent = ureq::AgentBuilder::new()
        .redirects(5)
        .timeout_connect(Duration::from_secs(6))
        .timeout_read(Duration::from_secs(6))
        .user_agent(KODIK_BROWSER_USER_AGENT)
        .build();
    let referers = ["https://kodik.ydns.eu/", "https://shikimori.io/"];
    for ref_hdr in referers {
        let resp = match kodik_agent
            .get(embed_url)
            .set(
                "Accept",
                "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            )
            .set("Accept-Language", "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7")
            .set("Referer", ref_hdr)
            .call()
        {
            Ok(r) => r,
            Err(e) => {
                crate::debug_log(&format!(
                    "[LainyPlayer] fetch_kodik_embed_html err={} url={} ref={}",
                    e, embed_url, ref_hdr
                ));
                continue;
            }
        };
        let status = resp.status();
        let final_url = resp.get_url().to_string();
        if status < 200 || status >= 300 {
            crate::debug_log(&format!(
                "[LainyPlayer] fetch_kodik_embed_html HTTP {} final_url={} ref={}",
                status, final_url, ref_hdr
            ));
            continue;
        }
        let mut body = String::new();
        if resp
            .into_reader()
            .take(2 * 1024 * 1024)
            .read_to_string(&mut body)
            .is_err()
            || body.is_empty()
        {
            continue;
        }
        let has_tr_box = extract_select_block(&body, "translations-box").is_some();
        crate::debug_log(&format!(
            "[LainyPlayer] fetch_kodik_embed_html HTTP {} final_url={} len={} has_tr_box={}",
            status,
            final_url,
            body.len(),
            has_tr_box
        ));
        if !is_kodik_blocked_html(&body) {
            if !has_tr_box {
                if let Some(inner) = extract_first_iframe_src(&body) {
                    crate::debug_log(&format!(
                        "[LainyPlayer] fetch_kodik_embed_html unwrapping iframe={}",
                        inner
                    ));
                    if let Ok(r2) = kodik_agent
                        .get(&inner)
                        .set("Referer", &final_url)
                        .set("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                        .call()
                    {
                        let s2 = r2.status();
                        let u2 = r2.get_url().to_string();
                        if s2 >= 200 && s2 < 300 {
                            let mut b2 = String::new();
                            if r2.into_reader().take(2 * 1024 * 1024).read_to_string(&mut b2).is_ok()
                                && extract_select_block(&b2, "translations-box").is_some()
                            {
                                crate::debug_log(&format!(
                                    "[LainyPlayer] fetch_kodik_embed_html iframe HTTP {} final_url={} has_tr_box=true",
                                    s2, u2
                                ));
                                return Some((b2, u2));
                            }
                        }
                    }
                }
            }
            return Some((body, final_url));
        }
    }
    None
}

/// Resolves real Kodik studio translations directly from the player HTML (`v1.kod-api.com/get-player`
/// or `kodik.ydns.eu` wrapper iframe), falling back to `"Kodik (Все озвучки)"` only if unavailable.
pub fn fetch_kodik_catalog_with_titles(
    shikimori_id_raw: &str,
    _title_orig: Option<&str>,
    _title_ru: Option<&str>,
    _year: Option<u32>,
) -> Result<KodikCatalog, String> {
    let clean_id = normalize_kodik_shikimori_id(shikimori_id_raw);
    let numeric_id = clean_id.parse::<u64>().unwrap_or(0);
    if numeric_id == 0 {
        return Err("Отсутствует Shikimori ID для запуска плеера Kodik".to_string());
    }
    let widget_url = kodik_widget_url(numeric_id);
    let direct_url = resolve_direct_kodik_embed_url(numeric_id);
    let candidate_urls: Vec<String> = match direct_url.clone() {
        Some(d) => vec![d, widget_url.clone()],
        None => vec![widget_url.clone()],
    };
    for cand_url in candidate_urls {
        if let Some((html, final_url)) = fetch_kodik_embed_html(&cand_url) {
            if !is_kodik_blocked_html(&html) {
                let host_origin = extract_url_origin(&final_url);
                let (translations, max_eps) = parse_kodik_translations_html(&html, &host_origin);
                if !translations.is_empty() {
                    crate::debug_log(&format!(
                        "[LainyPlayer] fetch_kodik_catalog shikimori_id={} direct={} translations={} max_eps={} embed_url={}",
                        numeric_id,
                        direct_url.is_some(),
                        translations.len(),
                        max_eps,
                        final_url
                    ));
                    return Ok(KodikCatalog {
                        browser_url: final_url,
                        translations,
                    });
                }
            }
        }
    }
    let embed_url = direct_url.clone().unwrap_or_else(|| widget_url.clone());
    let is_movie = embed_url.contains("/video/");
    crate::debug_log(&format!(
        "[LainyPlayer] fetch_kodik_catalog shikimori_id={} direct={} translations=0 embed_url={}",
        numeric_id,
        direct_url.is_some(),
        embed_url
    ));
    Ok(KodikCatalog {
        browser_url: embed_url.clone(),
        translations: vec![KodikTranslation {
            title: "Kodik (Все озвучки)".to_string(),
            embed_url,
            translation_id: None,
            episodes_count: 0,
            is_subtitles: false,
            is_movie,
            is_fallback_find_player: true,
        }],
    })
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DirectLookup {
    ShikimoriId(u64),
    AniLibertyRelease(String),
}

pub fn parse_direct_lookup(query: &str) -> Option<DirectLookup> {
    let trimmed = query.trim();
    if trimmed.is_empty() {
        return None;
    }

    if (1..=9).contains(&trimmed.len()) && trimmed.bytes().all(|b| b.is_ascii_digit()) {
        if let Ok(id) = trimmed.parse::<u64>() {
            if id > 0 {
                return Some(DirectLookup::ShikimoriId(id));
            }
        }
    }

    let lower = trimmed.to_lowercase();
    if let Some(sh_pos) = lower.find("shikimori.") {
        let after_host = &lower[sh_pos + "shikimori.".len()..];
        if let Some(animes_pos) = after_host.find("/animes/") {
            let tld = &after_host[..animes_pos];
            if !tld.is_empty() && tld.bytes().all(|b| b.is_ascii_alphanumeric()) {
                let after = &trimmed[sh_pos + "shikimori.".len() + animes_pos + "/animes/".len()..];
                let without_prefix = after.trim_start_matches(|c: char| !c.is_ascii_digit());
                let digits: String = without_prefix
                    .chars()
                    .take_while(|c| c.is_ascii_digit())
                    .collect();
                if let Ok(id) = digits.parse::<u64>() {
                    if id > 0 {
                        return Some(DirectLookup::ShikimoriId(id));
                    }
                }
            }
        }
    }

    if let Some(pos) = lower.find("aniliberty.top/anime/releases/release/") {
        let after = &trimmed[pos + "aniliberty.top/anime/releases/release/".len()..];
        let segment = after
            .split(['?', '#', '/'])
            .next()
            .map(str::trim)
            .unwrap_or("");
        if !segment.is_empty() {
            return Some(DirectLookup::AniLibertyRelease(segment.to_string()));
        }
    }

    None
}

pub fn fetch_release_by_direct_lookup(lookup: &DirectLookup) -> Result<AnimeRelease, String> {
    match lookup {
        DirectLookup::ShikimoriId(id) => {
            let (body, base) = get_shikimori_json(&format!("/api/animes/{id}"))?;
            let detail = serde_json::from_str::<ShikimoriDetail>(&body)
                .map_err(|e| format!("Ошибка разбора Shikimori: {e}"))?;

            let main = detail
                .russian
                .as_deref()
                .map(str::trim)
                .filter(|v| !v.is_empty())
                .map(str::to_string)
                .or_else(|| {
                    detail
                        .name
                        .as_deref()
                        .map(str::trim)
                        .filter(|v| !v.is_empty())
                        .map(str::to_string)
                })
                .unwrap_or_else(|| format!("Shikimori #{id}"));

            let year = detail
                .aired_on
                .as_deref()
                .and_then(|d| d.get(0..4))
                .and_then(|y| y.parse::<u32>().ok());
            let episodes_total = detail
                .episodes
                .filter(|&e| e > 0)
                .or_else(|| detail.episodes_aired.filter(|&e| e > 0));
            let kind_label = detail
                .kind
                .as_deref()
                .map(map_shikimori_kind_label)
                .filter(|k| !k.is_empty())
                .map(str::to_string);
            let raw_desc = detail
                .description
                .as_deref()
                .filter(|s| !s.trim().is_empty())
                .or_else(|| {
                    detail
                        .description_html
                        .as_deref()
                        .filter(|s| !s.trim().is_empty())
                });
            let description = raw_desc.map(clean_markup).filter(|s| !s.trim().is_empty());
            let poster = detail.image.map(|img| {
                let clean = |opt: Option<&str>| {
                    opt.map(str::trim)
                        .filter(|p| !p.is_empty() && !is_missing_poster_url(p))
                        .map(|p| normalize_shikimori_url_with_base(p, &base))
                };
                Poster {
                    src: clean(img.original.as_deref()),
                    preview: clean(img.preview.as_deref())
                        .or_else(|| clean(img.original.as_deref())),
                    thumbnail: clean(img.preview.as_deref())
                        .or_else(|| clean(img.x96.as_deref()))
                        .or_else(|| clean(img.original.as_deref())),
                }
            });
            let genres = detail
                .genres
                .into_iter()
                .filter_map(|g| {
                    g.russian
                        .filter(|s| !s.trim().is_empty())
                        .or_else(|| g.name.filter(|s| !s.trim().is_empty()))
                })
                .collect();
            let (trailer_url, trailer_watch_url) = pick_best_trailer(&detail.videos);

            Ok(AnimeRelease {
                id: *id,
                source: AnimeSource::Shikimori,
                name: AnimeName {
                    main,
                    english: detail.name.filter(|s| !s.trim().is_empty()),
                    alternative: None,
                },
                release_type: kind_label.map(|k| ReleaseType {
                    value: Some(k.clone()),
                    description: Some(k),
                }),
                year,
                episodes_total,
                age_rating: None,
                description,
                poster,
                shikimori_id: Some(*id),
                genres,
                score: None,
                release_status: detail.status.as_deref().and_then(|st| match st.trim().to_lowercase().as_str() {
                    "ongoing" => Some("ongoing".to_string()),
                    "released" => Some("released".to_string()),
                    _ => None,
                }),
                season: crate::models::season_from_aired_on(detail.aired_on.as_deref()),
                trailer_url,
                trailer_watch_url,
            })
        }
        DirectLookup::AniLibertyRelease(key) => {
            let encoded = percent_encode(key);
            let url = format!("{BASE_URL}/api/v1/anime/releases/{encoded}");
            if let Ok(body) = get_json_text(&url) {
                if let Ok(mut release) = serde_json::from_str::<AnimeRelease>(&body) {
                    if release.id > 0 {
                        release.source = AnimeSource::AniLiberty;
                        return Ok(release);
                    }
                }
            }
            let query = key.replace('-', " ");
            find_best_aniliberty_match(&query, None, None)
                .ok_or_else(|| "Релиз по ссылке AniLiberty не найден".to_string())
        }
    }
}

pub fn fetch_released_episodes_count(entry: &WatchedEntry) -> Option<(u32, Option<u32>)> {
    if entry.source == AnimeSource::AniLiberty && entry.id > 0 {
        let url = format!("{BASE_URL}/api/v1/anime/releases/{}", entry.id);
        if let Ok(body) = get_json_text(&url) {
            if let Ok(detail) = serde_json::from_str::<AniLibertyReleaseDetail>(&body) {
                let count = detail.episodes.len() as u32;
                let total = detail.episodes_total.filter(|&e| e > 0);
                if count > 0 || total.is_some() {
                    return Some((count, total));
                }
            }
        }
    }

    let sh_id = entry
        .shikimori_id
        .filter(|&id| id > 0)
        .or_else(|| (entry.source == AnimeSource::Shikimori && entry.id > 0).then_some(entry.id))
        .or_else(|| find_shikimori_id_by_query(&entry.title, entry.year))
        .or_else(|| {
            entry
                .english_title
                .as_deref()
                .and_then(|q| find_shikimori_id_by_query(q, entry.year))
        })?;

    let (body, _) = get_shikimori_json(&format!("/api/animes/{sh_id}")).ok()?;
    let detail = serde_json::from_str::<ShikimoriDetail>(&body).ok()?;
    let total = detail.episodes.filter(|&e| e > 0);
    let aired = detail
        .episodes_aired
        .filter(|&e| e > 0)
        .or_else(|| {
            if detail.status.as_deref() == Some("released") {
                total
            } else {
                None
            }
        })
        .unwrap_or(0);
    if aired > 0 || total.is_some() {
        Some((aired, total))
    } else {
        None
    }
}

#[derive(Debug, Clone)]
pub struct ReleaseUpdate {
    pub tag_name: String,
    pub download_url: String,
    pub body: String,
    pub html_url: String,
}

#[derive(Deserialize)]
struct GitHubReleaseResp {
    #[serde(default)]
    tag_name: String,
    #[serde(default)]
    html_url: String,
    #[serde(default)]
    body: String,
    #[serde(default)]
    assets: Vec<GitHubAsset>,
}

#[derive(Deserialize)]
struct GitHubAsset {
    #[serde(default)]
    name: String,
    #[serde(default)]
    browser_download_url: String,
}

fn parse_semver_tuple(ver: &str) -> (u32, u32, u32) {
    let clean = ver.trim().trim_start_matches(['v', 'V']);
    let clean = clean.split(['-', '+']).next().unwrap_or(clean);
    let mut parts = clean.split('.');
    let major = parts.next().and_then(|p| p.parse::<u32>().ok()).unwrap_or(0);
    let minor = parts.next().and_then(|p| p.parse::<u32>().ok()).unwrap_or(0);
    let patch = parts.next().and_then(|p| p.parse::<u32>().ok()).unwrap_or(0);
    (major, minor, patch)
}

pub fn is_newer_version(remote_tag: &str, current_version: &str) -> bool {
    parse_semver_tuple(remote_tag) > parse_semver_tuple(current_version)
}

pub fn check_github_update_result(
    owner: &str,
    repo: &str,
    current_version: &str,
    asset_ext: &str,
) -> Result<Option<ReleaseUpdate>, String> {
    let url = format!("https://api.github.com/repos/{owner}/{repo}/releases/latest");
    let resp = agent()
        .get(&url)
        .set("Accept", "application/vnd.github+json")
        .call()
        .map_err(|e| format!("Ошибка проверки обновлений: {e}"))?;
    let mut body = String::new();
    resp.into_reader()
        .take(512 * 1024)
        .read_to_string(&mut body)
        .map_err(|e| format!("Ошибка чтения ответа GitHub: {e}"))?;
    let parsed: GitHubReleaseResp = serde_json::from_str(&body)
        .map_err(|e| format!("Ошибка разбора ответа GitHub: {e}"))?;
    if parsed.tag_name.trim().is_empty() || !is_newer_version(&parsed.tag_name, current_version) {
        return Ok(None);
    }

    let html_url = if !parsed.html_url.trim().is_empty() {
        parsed.html_url
    } else {
        format!("https://github.com/{owner}/{repo}/releases/latest")
    };

    let ext_lower = asset_ext.to_lowercase();
    let asset_url = parsed
        .assets
        .into_iter()
        .find(|a| {
            a.name.to_lowercase().ends_with(&ext_lower) && !a.browser_download_url.is_empty()
        })
        .map(|a| a.browser_download_url);

    let download_url = asset_url.unwrap_or_else(|| html_url.clone());

    Ok(Some(ReleaseUpdate {
        tag_name: parsed.tag_name,
        download_url,
        body: parsed.body,
        html_url,
    }))
}

pub fn check_github_update(
    owner: &str,
    repo: &str,
    current_version: &str,
    asset_ext: &str,
) -> Option<ReleaseUpdate> {
    check_github_update_result(owner, repo, current_version, asset_ext)
        .ok()
        .flatten()
}

fn normalize_cover_seed_url(url: &str) -> String {
    let trimmed = url.trim();
    if trimmed.starts_with("/system/") || trimmed.contains("shikimori.") {
        normalize_shikimori_url(trimmed)
    } else {
        trimmed.to_string()
    }
}

pub fn build_cover_fallback_urls(primary_url: &str, extra_fallbacks: &[String]) -> Vec<String> {
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    let mut push_url = |u: String| {
        let trimmed = u.trim().to_string();
        if !trimmed.is_empty()
            && !trimmed.starts_with("fallback:")
            && !is_missing_poster_url(&trimmed)
            && seen.insert(trimmed.clone())
        {
            out.push(trimmed);
        }
    };

    let mut seeds = Vec::new();
    if !primary_url.trim().is_empty() && !primary_url.starts_with("fallback:") {
        seeds.push(normalize_cover_seed_url(primary_url));
    }
    for extra in extra_fallbacks {
        if !extra.trim().is_empty() && !extra.starts_with("fallback:") {
            seeds.push(normalize_cover_seed_url(extra));
        }
    }

    // 1) Primary + extra URLs (normalized to https://shikimori.io)
    for s in &seeds {
        push_url(s.clone());
    }

    // 2) Lower-res Shikimori variants (preview, x96) on https://shikimori.io
    for s in &seeds {
        let variants = if s.contains("/system/animes/original/") {
            vec![
                s.replace("/system/animes/original/", "/system/animes/preview/"),
                s.replace("/system/animes/original/", "/system/animes/x96/"),
            ]
        } else if s.contains("/system/animes/preview/") {
            vec![
                s.replace("/system/animes/preview/", "/system/animes/original/"),
                s.replace("/system/animes/preview/", "/system/animes/x96/"),
            ]
        } else {
            Vec::new()
        };
        for v in variants {
            push_url(v);
        }
    }

    out
}

fn al_poster_cache() -> &'static Mutex<HashMap<String, Vec<String>>> {
    static CACHE: OnceLock<Mutex<HashMap<String, Vec<String>>>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

pub fn find_aniliberty_poster_fallback(
    title: &str,
    english_title: Option<&str>,
    expected_year: Option<u32>,
) -> Vec<String> {
    let trimmed = title.trim();
    if trimmed.is_empty() {
        return Vec::new();
    }
    let cache_key = format!(
        "{}|{}|{:?}",
        trimmed.to_lowercase(),
        english_title.unwrap_or("").trim().to_lowercase(),
        expected_year
    );
    if let Ok(guard) = al_poster_cache().lock() {
        if let Some(cached) = guard.get(&cache_key) {
            return cached.clone();
        }
    }

    let mut urls = Vec::new();
    if let Some(best) = find_best_aniliberty_match(trimmed, english_title, expected_year) {
        if let Some(u) = best.poster_full_url() {
            urls.push(u);
        }
        if let Some(u) = best.poster_thumb_url() {
            if !urls.contains(&u) {
                urls.push(u);
            }
        }
    }

    if let Ok(mut guard) = al_poster_cache().lock() {
        if guard.len() > 256 {
            guard.clear();
        }
        guard.insert(cache_key, urls.clone());
    }
    urls
}

fn try_download_valid_image(candidate_url: &str) -> Result<(Vec<u8>, ColorImage), String> {
    let resp = agent()
        .get(candidate_url)
        .call()
        .map_err(|e| format!("Ошибка загрузки постера: {e}"))?;

    if resp.status() != 200 {
        return Err(format!("HTTP {}", resp.status()));
    }

    let final_url = resp.get_url().to_string();
    if is_missing_poster_url(&final_url) {
        return Err("Shikimori returned 404/missing poster URL".to_string());
    }

    if let Some(ct) = resp.header("content-type") {
        let ct_low = ct.to_lowercase();
        if !ct_low.starts_with("image/") || ct_low.contains("svg") {
            return Err(format!("Invalid Content-Type: {ct}"));
        }
    } else {
        return Err("Missing image Content-Type".to_string());
    }

    let mut bytes = Vec::with_capacity(64 * 1024);
    resp.into_reader()
        .take(8 * 1024 * 1024)
        .read_to_end(&mut bytes)
        .map_err(|e| format!("Ошибка чтения изображения: {e}"))?;

    if crate::storage::is_invalid_or_404_image_bytes(&bytes) {
        return Err("Изображение распознано как заглушка 404".to_string());
    }

    let dyn_img = image::load_from_memory(&bytes)
        .map_err(|e| format!("Ошибка декодирования изображения: {e}"))?;
    let rgba = dyn_img.to_rgba8();
    let size = [rgba.width() as usize, rgba.height() as usize];
    Ok((bytes, ColorImage::from_rgba_unmultiplied(size, rgba.as_raw())))
}

pub fn download_image_with_fallback(
    url: &str,
    shikimori_id: Option<u64>,
    is_thumb: bool,
    force_network: bool,
    title: Option<&str>,
    english_title: Option<&str>,
    year: Option<u32>,
    extra_fallback_url: Option<&str>,
) -> Result<ColorImage, String> {
    let cache_path = crate::storage::cover_cache_path(url, shikimori_id, is_thumb);
    if !force_network && cache_path.is_file() {
        if let Ok(bytes) = std::fs::read(&cache_path) {
            if !crate::storage::is_invalid_or_404_image_bytes(&bytes) {
                if let Ok(dyn_img) = image::load_from_memory(&bytes) {
                    let rgba = dyn_img.to_rgba8();
                    let size = [rgba.width() as usize, rgba.height() as usize];
                    return Ok(ColorImage::from_rgba_unmultiplied(size, rgba.as_raw()));
                }
            }
            let _ = std::fs::remove_file(&cache_path);
        }
    }

    let mut extra = Vec::new();
    if let Some(ex) = extra_fallback_url {
        extra.push(ex.to_string());
    }
    let candidates = build_cover_fallback_urls(url, &extra);

    let mut last_err = String::from("Ошибка загрузки постера");
    for candidate in candidates {
        match try_download_valid_image(&candidate) {
            Ok((bytes, img)) => {
                let _ = std::fs::write(&cache_path, &bytes);
                return Ok(img);
            }
            Err(e) => {
                last_err = e;
            }
        }
    }

    let already_aniliberty = url.to_lowercase().contains("aniliberty")
        || url.to_lowercase().contains("anilibria");
    if !already_aniliberty {
        if let Some(t) = title.map(str::trim).filter(|s| !s.is_empty()) {
            let al_urls = find_aniliberty_poster_fallback(t, english_title, year);
            for al_url in al_urls {
                match try_download_valid_image(&al_url) {
                    Ok((bytes, img)) => {
                        let _ = std::fs::write(&cache_path, &bytes);
                        return Ok(img);
                    }
                    Err(e) => {
                        last_err = e;
                    }
                }
            }
        }
    }

    Err(last_err)
}

#[allow(dead_code)]
pub fn download_image_cached(
    url: &str,
    shikimori_id: Option<u64>,
    is_thumb: bool,
    force_network: bool,
) -> Result<ColorImage, String> {
    download_image_with_fallback(url, shikimori_id, is_thumb, force_network, None, None, None, None)
}

#[allow(dead_code)]
pub fn download_image(url: &str) -> Result<ColorImage, String> {
    download_image_cached(url, None, false, false)
}

#[derive(Deserialize)]
struct ShikimoriUserRate {
    #[serde(default)]
    score: u32,
    #[serde(default)]
    status: String,
    #[serde(default)]
    episodes: u32,
    #[serde(default)]
    text: Option<String>,
    #[serde(default)]
    anime: Option<ShikimoriAnime>,
}

fn clean_shikimori_nickname(input: &str) -> String {
    let trimmed = input.trim().trim_end_matches('/');
    if let Some(pos) = trimmed.to_lowercase().find("shikimori.") {
        let after = &trimmed[pos..];
        if let Some(slash) = after.find('/') {
            let tail = &after[slash + 1..];
            let seg = tail.split(['/', '?', '#']).next().unwrap_or("").trim();
            if !seg.is_empty() {
                return seg.to_string();
            }
        }
    }
    trimmed.trim_start_matches('@').to_string()
}

fn map_shikimori_rate_status(status: &str) -> &'static str {
    match status.trim().to_lowercase().as_str() {
        "watching" | "rewatching" => STATUS_WATCHING,
        "planned" => STATUS_PLANNED,
        "completed" => STATUS_WATCHED,
        "on_hold" | "dropped" => STATUS_DROPPED,
        _ => STATUS_WATCHED,
    }
}

pub fn fetch_shikimori_user_list(nickname: &str) -> Result<Vec<WatchedEntry>, String> {
    let nick = clean_shikimori_nickname(nickname);
    if nick.is_empty() {
        return Err("Введите никнейм пользователя Shikimori".to_string());
    }
    let encoded = percent_encode(&nick);
    let path = format!("/api/users/{encoded}/anime_rates?limit=5000");
    let (body, base) = get_shikimori_json(&path).map_err(|e| {
        if e == SHIKIMORI_TIMEOUT_MSG || e == SHIKIMORI_RATE_LIMIT_MSG {
            e
        } else if e.contains("404") {
            "Пользователь с таким ником не найден на Shikimori".to_string()
        } else if e.contains("403") || e.contains("422") {
            "Список пользователя скрыт настройками приватности на Shikimori".to_string()
        } else {
            format!("Ошибка загрузки списка Shikimori: {e}")
        }
    })?;

    let rates = serde_json::from_str::<Vec<ShikimoriUserRate>>(&body)
        .map_err(|e| format!("Ошибка разбора списка Shikimori: {e}"))?;

    let mut out = Vec::with_capacity(rates.len());
    for rate in rates {
        let Some(anime) = rate.anime else {
            continue;
        };
        if anime.id == 0 {
            continue;
        }
        let effective_base = if base.trim().is_empty() {
            crate::models::SHIKIMORI_BASE_URL
        } else {
            base.as_str()
        };
        let release = anime.into_release_with_base(effective_base);
        let mapped_status = map_shikimori_rate_status(&rate.status);
        let mut entry = WatchedEntry::from_release_with_status(&release, mapped_status);
        entry.current_episode = rate.episodes;
        entry.rating = if (1..=10).contains(&rate.score) {
            Some(rate.score as u8)
        } else {
            None
        };
        if let Some(txt) = rate.text.as_deref().map(clean_markup).filter(|s| !s.is_empty()) {
            entry.note = txt;
        }
        out.push(entry);
    }

    Ok(out)
}

#[derive(Deserialize)]
struct ShikimoriRelatedItem {
    #[serde(default)]
    relation: String,
    #[serde(default)]
    relation_russian: Option<String>,
    #[serde(default)]
    anime: Option<ShikimoriAnime>,
}

fn relation_meta(relation: &str, russian: Option<&str>) -> (String, u8) {
    let rel_low = relation.trim().to_lowercase();
    let order = match rel_low.as_str() {
        "prequel" => 0,
        "parent story" | "parent_story" => 1,
        "sequel" => 2,
        "full story" | "full_story" | "summary" => 3,
        "side story" | "side_story" | "spin-off" => 4,
        "alternative setting" | "alternative version" => 5,
        _ => 6,
    };
    let label = russian
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .unwrap_or_else(|| match rel_low.as_str() {
            "prequel" => "Приквел".to_string(),
            "sequel" => "Сиквел".to_string(),
            "side story" | "side_story" => "Ответвление".to_string(),
            "spin-off" => "Спин-офф".to_string(),
            "parent story" | "parent_story" => "Основа".to_string(),
            "full story" | "full_story" => "Полная история".to_string(),
            "summary" => "Рекап".to_string(),
            "alternative setting" => "Альт. сеттинг".to_string(),
            "alternative version" => "Альт. версия".to_string(),
            "character" => "Персонажи".to_string(),
            _ => "Связано".to_string(),
        });
    (label, order)
}

pub fn fetch_shikimori_related(shikimori_id: u64) -> Result<Vec<RelatedAnime>, String> {
    let (body, base) = get_shikimori_json(&format!("/api/animes/{shikimori_id}/related"))?;
    let items = serde_json::from_str::<Vec<ShikimoriRelatedItem>>(&body)
        .map_err(|e| format!("Ошибка разбора связей Shikimori: {e}"))?;

    let mut out = Vec::new();
    let mut seen_ids = HashSet::new();
    for item in items {
        let Some(anime) = item.anime else {
            continue;
        };
        if anime.id == 0 || anime.id == shikimori_id || !seen_ids.insert(anime.id) {
            continue;
        }
        let (mut label, order) = relation_meta(&item.relation, item.relation_russian.as_deref());
        let effective_base = if base.trim().is_empty() {
            crate::models::SHIKIMORI_BASE_URL
        } else {
            base.as_str()
        };
        let release = anime.into_release_with_base(effective_base);
        if order >= 6 {
            if let Some(t) = release.type_label() {
                if matches!(t, "Фильм" | "OVA" | "ONA" | "Спешл") {
                    label = t.to_string();
                }
            }
        }
        out.push(RelatedAnime {
            relation_label: label,
            relation_order: order,
            release,
        });
    }

    out.sort_by(|a, b| {
        a.relation_order
            .cmp(&b.relation_order)
            .then_with(|| a.release.year.unwrap_or(9999).cmp(&b.release.year.unwrap_or(9999)))
            .then_with(|| a.release.id.cmp(&b.release.id))
    });
    Ok(out)
}

#[derive(Deserialize)]
struct ShikimoriCalendarRaw {
    #[serde(default)]
    next_episode: u32,
    #[serde(default)]
    next_episode_at: Option<String>,
    #[serde(default)]
    anime: Option<ShikimoriAnime>,
}

fn days_from_civil(y: i64, m: i64, d: i64) -> i64 {
    let y = y - if m <= 2 { 1 } else { 0 };
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let doy = (153 * (m + if m > 2 { -3 } else { 9 }) + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

pub fn parse_iso8601_to_unix(s: &str) -> Option<i64> {
    let t = s.trim();
    if t.len() < 19 {
        return None;
    }
    let year: i64 = t.get(0..4)?.parse().ok()?;
    let month: i64 = t.get(5..7)?.parse().ok()?;
    let day: i64 = t.get(8..10)?.parse().ok()?;
    let hour: i64 = t.get(11..13)?.parse().ok()?;
    let min: i64 = t.get(14..16)?.parse().ok()?;
    let sec: i64 = t.get(17..19)?.parse().ok()?;

    let rest = &t[19..];
    let mut offset_secs: i64 = 0;
    if let Some(tz_pos) = rest.find(['Z', 'z', '+', '-']) {
        let tz = &rest[tz_pos..];
        if !tz.starts_with('Z') && !tz.starts_with('z') && tz.len() >= 3 {
            let sign = if tz.starts_with('-') { -1 } else { 1 };
            let tz_digits: String = tz[1..].chars().filter(|c| c.is_ascii_digit()).collect();
            if tz_digits.len() >= 2 {
                let tz_h: i64 = tz_digits[..2].parse().ok()?;
                let tz_m: i64 = if tz_digits.len() >= 4 {
                    tz_digits[2..4].parse().unwrap_or(0)
                } else {
                    0
                };
                offset_secs = sign * (tz_h * 3600 + tz_m * 60);
            }
        }
    }

    let days = days_from_civil(year, month, day);
    Some(days * 86400 + hour * 3600 + min * 60 + sec - offset_secs)
}

#[cfg(target_os = "windows")]
fn local_utc_offset_secs() -> i64 {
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
    #[repr(C)]
    struct TimeZoneInfo {
        bias: i32,
        standard_name: [u16; 32],
        standard_date: SystemTimeWin,
        standard_bias: i32,
        daylight_name: [u16; 32],
        daylight_date: SystemTimeWin,
        daylight_bias: i32,
    }
    extern "system" {
        fn GetTimeZoneInformation(lp_tzi: *mut TimeZoneInfo) -> u32;
    }
    let mut tzi = unsafe { std::mem::zeroed::<TimeZoneInfo>() };
    let state = unsafe { GetTimeZoneInformation(&mut tzi) };
    let extra_bias = match state {
        1 => tzi.standard_bias,
        2 => tzi.daylight_bias,
        _ => 0,
    };
    // Windows Bias is UTC - Local in minutes, so Local - UTC = -(Bias + extra_bias) * 60
    -((tzi.bias + extra_bias) as i64) * 60
}

#[cfg(not(target_os = "windows"))]
fn local_utc_offset_secs() -> i64 {
    0
}

fn format_local_calendar_slot(unix_utc: i64, tz_offset_secs: i64) -> (usize, String, String) {
    let local_secs = unix_utc + tz_offset_secs;
    let days = local_secs.div_euclid(86400);
    let day_secs = local_secs.rem_euclid(86400);
    // 1970-01-01 was Thursday (index 3 in Mon=0..Sun=6)
    let weekday = (days + 3).rem_euclid(7) as usize;
    let hour = day_secs / 3600;
    let minute = (day_secs % 3600) / 60;

    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = mp + if mp < 10 { 3 } else { -9 };
    let _year = y + if m <= 2 { 1 } else { 0 };

    (weekday, format!("{hour:02}:{minute:02}"), format!("{d:02}.{m:02}"))
}

pub fn local_today_weekday() -> usize {
    let now_utc = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);
    let (wd, _, _) = format_local_calendar_slot(now_utc, local_utc_offset_secs());
    wd
}

pub fn fetch_shikimori_english_titles_batch(ids: &[u64]) -> Vec<(u64, String)> {
    let mut out = Vec::new();
    for chunk in ids.chunks(40) {
        if chunk.is_empty() {
            continue;
        }
        let ids_str = chunk
            .iter()
            .map(|id| id.to_string())
            .collect::<Vec<_>>()
            .join(",");
        let path = format!("/api/animes?ids={ids_str}&limit=50");
        if let Ok((body, _)) = get_shikimori_json(&path) {
            if let Ok(items) = serde_json::from_str::<Vec<serde_json::Value>>(&body) {
                for item in items {
                    let Some(id) = item.get("id").and_then(|v| v.as_u64()).filter(|&i| i > 0) else {
                        continue;
                    };
                    let en = item
                        .get("english")
                        .and_then(|v| v.as_array())
                        .and_then(|arr| {
                            arr.iter()
                                .filter_map(|v| v.as_str())
                                .map(str::trim)
                                .find(|s| !s.is_empty())
                        })
                        .or_else(|| {
                            item.get("name")
                                .and_then(|v| v.as_str())
                                .map(str::trim)
                                .filter(|s| !s.is_empty())
                        });
                    if let Some(title) = en {
                        out.push((id, title.to_string()));
                    }
                }
            }
        }
        std::thread::sleep(std::time::Duration::from_millis(250));
    }
    out
}

pub fn fetch_shikimori_calendar() -> Result<Vec<CalendarAnimeItem>, String> {
    let (body, base) = get_shikimori_json("/api/calendar")?;
    let raw_items = serde_json::from_str::<Vec<ShikimoriCalendarRaw>>(&body)
        .map_err(|e| format!("Ошибка разбора календаря Shikimori: {e}"))?;

    let tz_offset = local_utc_offset_secs();
    let mut out = Vec::with_capacity(raw_items.len());
    for raw in raw_items {
        let Some(anime) = raw.anime else {
            continue;
        };
        if anime.id == 0 {
            continue;
        }
        let next_at = raw.next_episode_at.unwrap_or_default();
        let unix = parse_iso8601_to_unix(&next_at).unwrap_or(0);
        let (weekday, time_hhmm, date_ddmm) = if unix > 0 {
            format_local_calendar_slot(unix, tz_offset)
        } else {
            (0, "--:--".to_string(), "".to_string())
        };
        let effective_base = if base.trim().is_empty() {
            crate::models::SHIKIMORI_BASE_URL
        } else {
            base.as_str()
        };
        let release = anime.into_release_with_base(effective_base);
        out.push(CalendarAnimeItem {
            next_episode: raw.next_episode.max(1),
            next_episode_at: next_at,
            weekday,
            time_hhmm,
            date_ddmm,
            sort_unix: unix,
            release,
        });
    }

    out.sort_by(|a, b| {
        a.weekday
            .cmp(&b.weekday)
            .then_with(|| a.sort_unix.cmp(&b.sort_unix))
    });
    Ok(out)
}

// ===================== v2.0.0: Shikimori OAuth2 & user_rates sync =====================

pub fn build_shikimori_oauth_authorize_url(client_id: &str, _redirect_uri: &str) -> String {
    let cid = percent_encode(client_id.trim());
    let ruri = percent_encode(SHIKIMORI_OAUTH_REDIRECT_URI);
    format!(
        "{SHIKIMORI_BASE_URL}/oauth/authorize?client_id={cid}&redirect_uri={ruri}&response_type=code&scope=user_rates"
    )
}

fn map_status_to_shikimori(status: &str) -> &'static str {
    match crate::models::normalize_status(status).as_str() {
        STATUS_WATCHING => "watching",
        STATUS_PLANNED => "planned",
        STATUS_DROPPED => "dropped",
        _ => "completed",
    }
}

fn read_ureq_text_status(res: Result<ureq::Response, ureq::Error>) -> Result<(u16, String), String> {
    match res {
        Ok(resp) => {
            let status = resp.status();
            let mut body = String::new();
            resp.into_reader()
                .take(2 * 1024 * 1024)
                .read_to_string(&mut body)
                .map_err(|e| format!("Ошибка чтения ответа Shikimori: {e}"))?;
            Ok((status, body))
        }
        Err(ureq::Error::Status(status, resp)) => {
            let mut body = String::new();
            let _ = resp.into_reader().take(1024 * 1024).read_to_string(&mut body);
            Ok((status, body))
        }
        Err(ureq::Error::Transport(t)) => Err(format!("Ошибка сети Shikimori: {t}")),
    }
}

fn parse_shikimori_token_response(
    body: &str,
    client_id: &str,
    client_secret: &str,
    _redirect_uri: &str,
    prev_user_id: u64,
    prev_nickname: &str,
) -> Result<crate::storage::ShikimoriOAuthTokens, String> {
    let v: serde_json::Value = serde_json::from_str(body)
        .map_err(|e| format!("Ошибка разбора OAuth-ответа Shikimori: {e}"))?;
    let access_token = v
        .get("access_token")
        .and_then(|x| x.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| "Shikimori не вернул access_token".to_string())?
        .to_string();
    let refresh_token = v
        .get("refresh_token")
        .and_then(|x| x.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| "Shikimori не вернул refresh_token".to_string())?
        .to_string();
    let expires_in = v.get("expires_in").and_then(|x| x.as_u64()).unwrap_or(86400);
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    Ok(crate::storage::ShikimoriOAuthTokens {
        client_id: client_id.trim().to_string(),
        client_secret: client_secret.trim().to_string(),
        redirect_uri: SHIKIMORI_OAUTH_REDIRECT_URI.to_string(),
        shikimori_access_token: access_token,
        shikimori_refresh_token: refresh_token,
        expires_at_unix: now + expires_in,
        user_id: prev_user_id,
        nickname: prev_nickname.to_string(),
    })
}

pub fn fetch_shikimori_whoami(access_token: &str) -> Result<(u64, String), String> {
    let url = format!("{SHIKIMORI_BASE_URL}/api/users/whoami");
    let (status, body) = read_ureq_text_status(
        shikimori_agent()
            .get(&url)
            .set("User-Agent", SHIKIMORI_USER_AGENT)
            .set("Accept", "application/json")
            .set("Authorization", &format!("Bearer {}", access_token.trim()))
            .call(),
    )?;
    if status >= 400 {
        return Err(format!("Shikimori whoami: HTTP {status}"));
    }
    let v: serde_json::Value = serde_json::from_str(&body)
        .map_err(|e| format!("Ошибка разбора профиля Shikimori: {e}"))?;
    let uid = v
        .get("id")
        .and_then(|x| x.as_u64())
        .filter(|&id| id > 0)
        .ok_or_else(|| "Не удалось определить user_id Shikimori".to_string())?;
    let nick = v
        .get("nickname")
        .and_then(|x| x.as_str())
        .unwrap_or("Shikimori")
        .trim()
        .to_string();
    Ok((uid, nick))
}

pub fn exchange_shikimori_oauth_code(
    client_id: &str,
    client_secret: &str,
    _redirect_uri: &str,
    code: &str,
) -> Result<crate::storage::ShikimoriOAuthTokens, String> {
    let cid = client_id.trim();
    let csec = client_secret.trim();
    let code_clean = code.trim();
    let ruri = SHIKIMORI_OAUTH_REDIRECT_URI;
    if cid.is_empty() || csec.is_empty() {
        return Err("Укажите Client ID и Client Secret приложения Shikimori.".to_string());
    }
    if code_clean.is_empty() {
        return Err("Введите код авторизации Shikimori.".to_string());
    }
    let url = format!("{SHIKIMORI_BASE_URL}/oauth/token");
    let (status, body) = read_ureq_text_status(
        shikimori_agent()
            .post(&url)
            .set("User-Agent", SHIKIMORI_USER_AGENT)
            .set("Accept", "application/json")
            .send_form(&[
                ("grant_type", "authorization_code"),
                ("client_id", cid),
                ("client_secret", csec),
                ("code", code_clean),
                ("redirect_uri", ruri),
            ]),
    )?;
    if status >= 400 {
        return Err(format!("Ошибка OAuth Shikimori (HTTP {status}): {body}"));
    }
    let mut tokens = parse_shikimori_token_response(&body, cid, csec, ruri, 0, "")?;
    let (uid, nick) = fetch_shikimori_whoami(&tokens.shikimori_access_token)?;
    tokens.user_id = uid;
    tokens.nickname = nick;
    Ok(tokens)
}

pub fn refresh_shikimori_oauth_token(
    tokens: &crate::storage::ShikimoriOAuthTokens,
) -> Result<crate::storage::ShikimoriOAuthTokens, String> {
    let cid = tokens.client_id.trim();
    let csec = tokens.client_secret.trim();
    let rtok = tokens.shikimori_refresh_token.trim();
    if cid.is_empty() || csec.is_empty() || rtok.is_empty() {
        return Err("Недостаточно данных для обновления токена Shikimori.".to_string());
    }
    let url = format!("{SHIKIMORI_BASE_URL}/oauth/token");
    let (status, body) = read_ureq_text_status(
        shikimori_agent()
            .post(&url)
            .set("User-Agent", SHIKIMORI_USER_AGENT)
            .set("Accept", "application/json")
            .send_form(&[
                ("grant_type", "refresh_token"),
                ("client_id", cid),
                ("client_secret", csec),
                ("refresh_token", rtok),
            ]),
    )?;
    if status >= 400 {
        return Err(format!("Ошибка обновления токена Shikimori (HTTP {status})"));
    }
    let mut refreshed = parse_shikimori_token_response(
        &body,
        cid,
        csec,
        SHIKIMORI_OAUTH_REDIRECT_URI,
        tokens.user_id,
        &tokens.nickname,
    )?;
    if refreshed.user_id == 0 {
        if let Ok((uid, nick)) = fetch_shikimori_whoami(&refreshed.shikimori_access_token) {
            refreshed.user_id = uid;
            refreshed.nickname = nick;
        }
    }
    Ok(refreshed)
}

pub fn sync_shikimori_user_rate(
    tokens: &crate::storage::ShikimoriOAuthTokens,
    shikimori_anime_id: u64,
    status: &str,
    episodes: u32,
    score: Option<u8>,
) -> Result<crate::storage::ShikimoriOAuthTokens, String> {
    if !tokens.is_connected() || shikimori_anime_id == 0 {
        return Ok(tokens.clone());
    }
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let mut active = if now + 120 >= tokens.expires_at_unix {
        refresh_shikimori_oauth_token(tokens)?
    } else {
        tokens.clone()
    };

    let shiki_status = map_status_to_shikimori(status);
    let mut rate_obj = serde_json::json!({
        "user_id": active.user_id,
        "target_id": shikimori_anime_id,
        "target_type": "Anime",
        "status": shiki_status,
        "episodes": episodes,
    });
    if let Some(sc) = score.filter(|&s| (1..=10).contains(&s)) {
        if let Some(map) = rate_obj.as_object_mut() {
            map.insert("score".to_string(), serde_json::json!(sc));
        }
    }
    let payload = serde_json::json!({ "user_rate": rate_obj }).to_string();
    let url = format!("{SHIKIMORI_BASE_URL}/api/v2/user_rates");

    let send_once = |access_token: &str| {
        read_ureq_text_status(
            shikimori_agent()
                .post(&url)
                .set("User-Agent", SHIKIMORI_USER_AGENT)
                .set("Accept", "application/json")
                .set("Content-Type", "application/json")
                .set("Authorization", &format!("Bearer {}", access_token.trim()))
                .send_string(&payload),
        )
    };

    let (mut code, mut resp_body) = send_once(&active.shikimori_access_token)?;
    if code == 401 {
        active = refresh_shikimori_oauth_token(&active)?;
        let retry = send_once(&active.shikimori_access_token)?;
        code = retry.0;
        resp_body = retry.1;
    }
    if code >= 400 {
        return Err(format!(
            "Shikimori user_rates HTTP {code}: {}",
            resp_body.chars().take(160).collect::<String>()
        ));
    }
    Ok(active)
}

#[cfg(test)]
mod tests {
    use super::{
        is_newer_version, merge_and_rank_results, parse_direct_lookup, score_title_match,
        DirectLookup,
    };
    use crate::models::{AnimeName, AnimeRelease, AnimeSource};

    fn mk_release(id: u64, source: AnimeSource, title: &str) -> AnimeRelease {
        AnimeRelease {
            id,
            source,
            name: AnimeName {
                main: title.to_string(),
                english: None,
                alternative: None,
            },
            ..Default::default()
        }
    }

    #[test]
    fn merges_deduplicates_and_ranks_by_relevance() {
        let al = vec![
            mk_release(1, AnimeSource::AniLiberty, "Мастер меча"),
            mk_release(2, AnimeSource::AniLiberty, "Звёздное дитя"),
        ];
        let sh = vec![
            mk_release(10, AnimeSource::Shikimori, "Мастер меча"), // duplicate
            mk_release(
                11,
                AnimeSource::Shikimori,
                "Мастер фруктов: Навык, который позволяет мне есть сколько угодно",
            ),
        ];

        let merged = merge_and_rank_results("мастер фруктов", al, sh);
        assert_eq!(merged.len(), 3);
        assert_eq!(merged[0].source, AnimeSource::Shikimori);
        assert!(merged[0].display_title().starts_with("Мастер фруктов"));
        assert_eq!(merged[1].source, AnimeSource::AniLiberty);
        assert_eq!(merged[1].display_title(), "Мастер меча");
    }

    #[test]
    fn scores_title_matches_accurately() {
        assert_eq!(score_title_match("Звёздное дитя", "Звёздное дитя"), 1000);
        assert_eq!(score_title_match("Звёздное дитя", "Звездное дитя"), 1000);
        assert_eq!(
            score_title_match("Звёздное дитя", "Звёздные войны: Видения"),
            0
        );
        // Reject generic single-word false positive
        assert_eq!(
            score_title_match(
                "Волшебник ледяного клинка правит миром",
                "Волшебник-воин Орфен"
            ),
            0
        );
        // Fuzzy match for slight Russian phrasing differences
        assert!(
            score_title_match(
                "Аля иногда кокетничает со мной по-русски",
                "Иногда Аля внезапно кокетничает по-русски"
            ) >= 480
        );
        // Year bonus breaks ties
        let exact_yr = super::score_title_match_with_year("Фрирен", "Фрирен", Some(2023), Some(2023));
        let wrong_yr = super::score_title_match_with_year("Фрирен", "Фрирен", Some(2023), Some(2015));
        assert!(exact_yr > wrong_yr);
    }

    #[test]
    fn parses_direct_urls_and_ids() {
        assert_eq!(
            parse_direct_lookup("https://shikimori.io/animes/52991-sousou-no-frieren"),
            Some(DirectLookup::ShikimoriId(52991))
        );
        assert_eq!(
            parse_direct_lookup("https://shikimori.io/animes/z52991-frieren"),
            Some(DirectLookup::ShikimoriId(52991))
        );
        assert_eq!(
            parse_direct_lookup("52991"),
            Some(DirectLookup::ShikimoriId(52991))
        );
        assert_eq!(
            parse_direct_lookup("https://aniliberty.top/anime/releases/release/solo-leveling"),
            Some(DirectLookup::AniLibertyRelease("solo-leveling".to_string()))
        );
        assert_eq!(parse_direct_lookup("Звёздное дитя"), None);
    }

    #[test]
    fn compares_semver_tags() {
        assert!(is_newer_version("v1.3.1", "1.3.0"));
        assert!(is_newer_version("v2.0.0", "v1.3.0"));
        assert!(!is_newer_version("v1.3.0", "1.3.0"));
        assert!(!is_newer_version("v1.2.9", "1.3.0"));
    }

    #[test]
    fn parses_kodik_serial_and_movie_translations() {
        let serial_html = r#"
        <div class="serial-series-box">
          <select>
            <option value="1">1 серия</option>
            <option value="12">12 серия</option>
          </select>
        </div>
        <div class="serial-translations-box">
          <select>
            <option value="610" data-media-id="111" data-media-hash="aaa111" data-media-type="serial" data-translation-type="voice" data-title="AniDUB">AniDUB (12 эп.)</option>
            <option value="611" data-media-id="222" data-media-hash="bbb222" data-media-type="serial" data-translation-type="subtitles" data-title="Crunchyroll">Crunchyroll</option>
          </select>
        </div>"#;
        let (trs, max_ep) = super::parse_kodik_translations_html(serial_html, "https://kodik.info");
        assert_eq!(max_ep, 12);
        assert_eq!(trs.len(), 2);
        assert_eq!(trs[0].title, "AniDUB");
        assert_eq!(trs[0].translation_id.as_deref(), Some("610"));
        assert_eq!(trs[0].embed_url, "https://kodik.info/serial/111/aaa111/720p");
        assert_eq!(trs[0].episodes_count, 12);
        assert!(!trs[0].is_subtitles);
        assert!(!trs[0].is_movie);
        assert_eq!(trs[1].title, "Crunchyroll (Субтитры)");
        assert_eq!(trs[1].translation_id.as_deref(), Some("611"));
        assert!(trs[1].is_subtitles);

        let serialized = serde_json::to_value(&trs[0]).unwrap();
        assert!(serialized.get("embedUrl").is_some());
        assert!(serialized.get("translationId").is_some());
        assert!(serialized.get("episodesCount").is_some());

        let movie_html = r#"
        <div class="movie-translations-box">
          <select>
            <option value="700" data-media-id="333" data-media-hash="ccc333" data-media-type="video" data-translation-type="voice">Студийная Банда &amp; Co</option>
          </select>
        </div>"#;
        let (mtrs, _) = super::parse_kodik_translations_html(movie_html, "https://kodik.biz/");
        assert_eq!(mtrs.len(), 1);
        assert_eq!(mtrs[0].title, "Студийная Банда & Co");
        assert_eq!(mtrs[0].translation_id.as_deref(), Some("700"));
        assert_eq!(mtrs[0].embed_url, "https://kodik.biz/video/333/ccc333/720p");
        assert!(mtrs[0].is_movie);
        assert_eq!(mtrs[0].episodes_count, 1);
    }

    #[test]
    fn parses_kodik_translations_after_self_closing_script_and_css() {
        let html = r#"
        <html><head><style>
        .serial-translations-box:hover select, .serial-series-box:hover select { color: #fff; }
        </style></head><body>
        <svg><path d="M0 0"/><script id="wappalyzerEnvDetection"/></svg></div>
        <div class="serial-translations-box">
          <select>
            <option value="923" data-media-id="55917" data-media-hash="abc" data-media-type="serial" data-translation-type="voice" data-title="AnimeVost">AnimeVost (12 эп.)</option>
            <option value="3560" data-media-id="55918" data-media-hash="def" data-media-type="serial" data-translation-type="voice" data-title="AniStar">AniStar (12 эп.)</option>
          </select>
        </div>
        </body></html>"#;
        let (trs, max_ep) = super::parse_kodik_translations_html(html, "https://kodikplayer.com");
        assert_eq!(max_ep, 12);
        assert_eq!(trs.len(), 2);
        assert_eq!(trs[0].title, "AnimeVost");
        assert_eq!(trs[1].title, "AniStar");
    }

    #[test]
    fn detects_kodik_blocked_html() {
        assert!(super::is_kodik_blocked_html("<html><body>Error code: 5</body></html>"));
        assert!(super::is_kodik_blocked_html("<html><body>Видео недоступно в вашей стране</body></html>"));
        assert!(super::is_kodik_blocked_html("<html><body>Видео запрещено к просмотру в данной стране</body></html>"));
        assert!(super::is_kodik_blocked_html("<html><body>Плеер не найден</body></html>"));
        assert!(super::is_kodik_blocked_html("<html><body>Player not found</body></html>"));
        let valid = format!(
            "<html><body><div class=\"serial-translations-box\"><select><option data-media-id=\"1\" data-media-hash=\"a\">Test</option></select></div>{}</body></html>",
            "x".repeat(2100)
        );
        assert!(!super::is_kodik_blocked_html(&valid));
    }

    #[test]
    fn filters_missing_poster_urls_and_builds_fallback_cascade() {
        assert!(crate::models::is_missing_poster_url("https://shikimori.io/assets/globals/missing_original.jpg"));
        assert!(crate::models::is_missing_poster_url("https://shikimori.io/assets/globals/missing_preview.jpg"));
        assert!(!crate::models::is_missing_poster_url("https://shikimori.io/system/animes/original/54744.jpg"));

        let list = super::build_cover_fallback_urls(
            "/system/animes/original/54744.jpg",
            &["https://shikimori.io/assets/globals/missing_preview.jpg".to_string()],
        );
        assert_eq!(list[0], "https://shikimori.io/system/animes/original/54744.jpg");
        assert!(list.iter().any(|u| u.contains("/system/animes/preview/54744.jpg")));
        assert!(list.iter().any(|u| u.contains("/system/animes/x96/54744.jpg")));
        assert!(!list.iter().any(|u| u.contains("missing_preview")));

        assert_eq!(
            super::build_shikimori_proxy_url("/api/animes?search=Frieren&limit=20"),
            "https://functions.yandexcloud.net/d4evspshn7e16uffl7tp?route=api/shikimori-proxy&path=animes&search=Frieren&limit=20"
        );
        assert_eq!(
            super::build_shikimori_proxy_url("/api/animes/52991"),
            "https://functions.yandexcloud.net/d4evspshn7e16uffl7tp?route=api/shikimori-proxy&path=animes/52991"
        );
    }

    #[test]
    fn parses_iso8601_calendar_timestamps() {
        let unix = super::parse_iso8601_to_unix("2026-12-13T18:30:00.000+03:00").unwrap();
        let (wd, hhmm, ddmm) = super::format_local_calendar_slot(unix, 3 * 3600);
        assert_eq!(wd, 6); // 2026-12-13 is Sunday
        assert_eq!(hhmm, "18:30");
        assert_eq!(ddmm, "13.12");
    }

    #[test]
    fn merges_by_shikimori_id_and_preserves_unique_shikimori_titles() {
        let mut al = mk_release(101, AnimeSource::AniLiberty, "Фрирен");
        al.shikimori_id = Some(52991);
        let mut sh_dup = mk_release(52991, AnimeSource::Shikimori, "Провожающая в последний путь Фрирен");
        sh_dup.shikimori_id = Some(52991);
        let sh_unique = mk_release(99999, AnimeSource::Shikimori, "Уникальный тайтл Shikimori");

        let merged = merge_and_rank_results("Фрирен", vec![al], vec![sh_dup, sh_unique]);
        assert_eq!(merged.len(), 2);
        assert!(merged.iter().any(|r| r.id == 99999 && r.source == AnimeSource::Shikimori));
    }

    #[test]
    fn picks_best_trailer_and_parses_episode_timings() {
        let videos = vec![
            super::ShikimoriVideo {
                url: Some("https://youtu.be/abc123XYZ".to_string()),
                player_url: None,
                kind: Some("pv".to_string()),
                hosting: Some("youtube".to_string()),
            },
            super::ShikimoriVideo {
                url: Some("http://example.com/cm".to_string()),
                player_url: Some("//example.com/embed".to_string()),
                kind: Some("cm".to_string()),
                hosting: Some("other".to_string()),
            },
        ];
        let (embed, watch) = super::pick_best_trailer(&videos);
        assert_eq!(
            embed.as_deref(),
            Some("https://www.youtube.com/embed/abc123XYZ?autoplay=1&rel=0")
        );
        assert_eq!(watch.as_deref(), Some("https://youtu.be/abc123XYZ"));

        let ep_json = r#"{"ordinal": 1, "hls_1080": "https://cdn/1080.m3u8", "opening": {"start": 45.0, "stop": 135.0}, "ending": {"start": 1320.0, "stop": 1410.0}}"#;
        let ep: crate::models::AnimeEpisode = serde_json::from_str(ep_json).unwrap();
        assert_eq!(ep.opening.as_ref().and_then(|o| o.start), Some(45.0));
        assert_eq!(ep.opening.as_ref().and_then(|o| o.stop), Some(135.0));
        assert_eq!(ep.ending.as_ref().and_then(|e| e.start), Some(1320.0));
    }

    #[test]
    fn builds_default_kodik_catalog_fallback() {
        let cat = super::default_kodik_catalog(51716);
        assert_eq!(
            cat.browser_url,
            "https://kodik.ydns.eu/?shikimoriID=51716&noEmbed"
        );
        assert_eq!(cat.translations.len(), 1);
        assert_eq!(cat.translations[0].title, "Kodik (Все озвучки)");
        assert_eq!(
            cat.translations[0].embed_url,
            "https://kodik.ydns.eu/?shikimoriID=51716&noEmbed"
        );
        assert!(cat.translations[0].is_fallback_find_player);
        assert_eq!(
            super::normalize_kodik_shikimori_id("x51716-season-2"),
            "51716"
        );
        assert_eq!(
            super::normalize_kodik_shikimori_id("z12345"),
            "12345"
        );
    }

    #[test]
    fn matches_genre_aliases_and_fallback_list() {
        let fallbacks = super::fallback_catalog_genres();
        assert!(fallbacks.len() >= 20);
        let action = fallbacks.iter().find(|g| g.id == 1).unwrap().clone();
        let sci_fi = fallbacks.iter().find(|g| g.id == 24).unwrap().clone();
        let item_genres = vec!["Экшн".to_string(), "Sci-Fi".to_string()];
        assert!(super::genre_matches_item(&item_genres, &[action.clone()]));
        assert!(super::genre_matches_item(&item_genres, &[action, sci_fi]));
        let comedy = fallbacks.iter().find(|g| g.id == 4).unwrap().clone();
        assert!(!super::genre_matches_item(&item_genres, &[comedy]));
    }

    #[test]
    fn builds_catalog_filter_queries_and_parses_v1_catalog() {
        let mut f = super::CatalogFilters::default();
        assert_eq!(f.active_filter_count(), 0);
        assert_eq!(f.year_label(), None);

        let action = super::fallback_catalog_genres().into_iter().find(|g| g.id == 1).unwrap();
        f.genres.push(action);
        f.year_from = Some(2020);
        f.year_to = Some(2023);
        f.season = Some(super::CatalogSeason::Winter);
        f.kind = Some(super::CatalogKind::Tv);
        f.status = Some(super::CatalogStatus::Ongoing);
        f.sort = super::CatalogSort::Rating;
        f.page = 2;
        assert_eq!(f.active_filter_count(), 6);
        assert_eq!(f.year_label().as_deref(), Some("2020–2023"));

        let sh_path = super::build_shikimori_catalog_path(&f);
        assert!(sh_path.contains("page=2"));
        assert!(sh_path.contains("genre=1"));
        assert!(sh_path.contains("kind=tv"));
        assert!(sh_path.contains("status=ongoing"));
        assert!(sh_path.contains("order=ranked"));
        assert!(sh_path.contains("censored=true"));
        assert!(sh_path.contains("season=winter_2020,winter_2021,winter_2022,winter_2023"));

        // Ecchi (id 9) must be present in fallback list, match aliases, and disable censored=true
        let ecchi = super::fallback_catalog_genres().into_iter().find(|g| g.id == 9).expect("Ecchi genre missing");
        assert_eq!(ecchi.name_ru, "Этти");
        assert!(super::genre_matches_item(&["этти".to_string()], &[ecchi.clone()]));
        assert!(super::genre_matches_item(&["Ecchi".to_string()], &[ecchi.clone()]));
        assert!(super::genre_matches_item(&["etchi".to_string()], &[ecchi.clone()]));

        let ecchi_filters = super::CatalogFilters {
            genres: vec![ecchi],
            season: Some(super::CatalogSeason::Winter),
            ..Default::default()
        };
        let ecchi_path = super::build_shikimori_catalog_path(&ecchi_filters);
        assert!(ecchi_path.contains("censored=false"));
        assert!(ecchi_path.contains("genre=9"));
        assert!(!ecchi_path.contains("season=winter"));

        let v1_json = r#"{
            "data": [{
                "id": 9901,
                "name": {"main": "Тест Каталог", "english": "Test Catalog"},
                "type": {"value": "TV", "description": "ТВ"},
                "year": 2022,
                "is_ongoing": true,
                "season": {"value": "winter"},
                "genres": [{"id": 1, "name": "Экшен"}]
            }],
            "meta": {"pagination": {"current_page": 1, "total_pages": 3}}
        }"#;
        let (items, has_more) = super::parse_aniliberty_catalog_json(v1_json).unwrap();
        assert_eq!(items.len(), 1);
        assert!(has_more);
        assert_eq!(items[0].release_status.as_deref(), Some("ongoing"));
        assert_eq!(items[0].season.as_deref(), Some("winter"));
        assert_eq!(items[0].genres, vec!["Экшен"]);

        let empty = std::collections::HashSet::new();
        assert!(super::release_matches_filters(&items[0], &f, &empty));
        let mut wrong_kind = f.clone();
        wrong_kind.kind = Some(super::CatalogKind::Movie);
        assert!(!super::release_matches_filters(&items[0], &wrong_kind, &empty));
    }

    #[test]
    fn shikimori_proxy_fallback_and_json_validation() {
        for err in [
            "HTTP 403",
            "HTTP 429",
            "HTTP 500",
            "HTTP 502",
            "HTTP 503",
            "HTTP 504",
            "Пустой ответ от Shikimori",
            "Некорректный JSON от Shikimori",
            "Ошибка сети: timed out",
        ] {
            assert!(super::should_fallback_to_shikimori_proxy(err), "must fallback on {err}");
        }
        assert!(super::validate_shikimori_json_body("[]").is_ok());
        assert!(super::validate_shikimori_json_body(r#"[{"id":1}]"#).is_ok());
        assert!(super::validate_shikimori_json_body("   ").is_err());
        assert!(super::validate_shikimori_json_body("<html>403 Cloudflare</html>").is_err());
        assert!(super::validate_shikimori_json_body(r#"{"ok":false,"error":"blocked"}"#).is_err());
    }

    #[test]
    fn shikimori_route_memory_cooldown_and_recovery() {
        let mut st = super::ShikimoriRouteState::default();
        let t0 = std::time::Instant::now();
        let cd = std::time::Duration::from_secs(600);
        assert!(!st.should_prefer_proxy(t0));
        assert!(!st.cooldown_expired(t0));
        assert!(!st.try_begin_bg_probe(t0));

        st.mark_direct_failed(t0, cd);
        assert!(st.should_prefer_proxy(t0 + std::time::Duration::from_secs(599)));
        assert!(!st.cooldown_expired(t0 + std::time::Duration::from_secs(599)));
        assert!(!st.try_begin_bg_probe(t0 + std::time::Duration::from_secs(599)));

        let t_exp = t0 + cd;
        assert!(!st.should_prefer_proxy(t_exp));
        assert!(st.cooldown_expired(t_exp));
        assert!(st.try_begin_bg_probe(t_exp));
        assert!(!st.try_begin_bg_probe(t_exp), "only one probe in flight");

        st.finish_bg_probe(false, t_exp, cd);
        assert!(st.should_prefer_proxy(t_exp + std::time::Duration::from_secs(10)));

        let t_exp2 = t_exp + cd;
        assert!(st.try_begin_bg_probe(t_exp2));
        st.finish_bg_probe(true, t_exp2, cd);
        assert!(!st.should_prefer_proxy(t_exp2 + std::time::Duration::from_secs(1)));
        assert!(!st.cooldown_expired(t_exp2 + std::time::Duration::from_secs(1)));
    }

    #[test]
    fn catalog_genres_disk_cache_roundtrip_preserves_ecchi() {
        let tmp_dir = std::env::temp_dir().join("lainy_genres_cache_test");
        let cache_path = tmp_dir.join("shikimori_genres_cache.json");
        let sample = vec![super::CatalogGenre {
            id: 1,
            name_ru: "Экшен".to_string(),
            name_en: "Action".to_string(),
        }];
        super::save_catalog_genres_to_path(&cache_path, &sample).unwrap();
        let loaded = super::load_catalog_genres_from_path(&cache_path).unwrap();
        assert!(loaded.iter().any(|g| g.id == 1 && g.name_ru == "Экшен"));
        assert!(loaded.iter().any(|g| g.id == 9 && g.name_ru == "Этти"));
        let _ = std::fs::remove_dir_all(&tmp_dir);
    }

    #[test]
    fn daily_anime_excludes_watching_completed_and_current() {
        use crate::models::{
            WatchedEntry, STATUS_DROPPED, STATUS_PLANNED, STATUS_WATCHED, STATUS_WATCHING,
        };
        let watched = vec![
            WatchedEntry {
                id: 52991,
                source: AnimeSource::Shikimori,
                shikimori_id: Some(52991),
                title: "Фрирен".to_string(),
                english_title: Some("Frieren".to_string()),
                status: STATUS_WATCHING.to_string(),
                ..Default::default()
            },
            WatchedEntry {
                id: 777,
                source: AnimeSource::AniLiberty,
                title: "Стальной алхимик".to_string(),
                status: STATUS_WATCHED.to_string(),
                ..Default::default()
            },
            WatchedEntry {
                id: 888,
                source: AnimeSource::Shikimori,
                shikimori_id: Some(888),
                title: "В планах тайтл".to_string(),
                status: STATUS_PLANNED.to_string(),
                ..Default::default()
            },
            WatchedEntry {
                id: 999,
                source: AnimeSource::Shikimori,
                shikimori_id: Some(999),
                title: "Брошенный тайтл".to_string(),
                status: STATUS_DROPPED.to_string(),
                ..Default::default()
            },
        ];
        let mut current = AnimeRelease::default();
        current.id = 4444;
        current.source = AnimeSource::Shikimori;
        current.shikimori_id = Some(4444);
        current.name.main = "Текущее аниме дня".to_string();

        let excl = super::DailyExcludeSet::from_watched_and_current(&watched, Some(&current));

        let mut hit_sh_id = AnimeRelease::default();
        hit_sh_id.id = 52991;
        hit_sh_id.source = AnimeSource::Shikimori;
        assert!(excl.is_excluded(&hit_sh_id));

        let mut hit_al_id = AnimeRelease::default();
        hit_al_id.id = 777;
        hit_al_id.source = AnimeSource::AniLiberty;
        assert!(excl.is_excluded(&hit_al_id));

        let mut hit_en_title = AnimeRelease::default();
        hit_en_title.id = 1;
        hit_en_title.name.english = Some("frieren!".to_string());
        assert!(excl.is_excluded(&hit_en_title));

        assert!(excl.is_excluded(&current));

        let mut planned_ok = AnimeRelease::default();
        planned_ok.id = 888;
        planned_ok.source = AnimeSource::Shikimori;
        planned_ok.name.main = "В планах тайтл".to_string();
        assert!(!excl.is_excluded(&planned_ok));

        let mut dropped_ok = AnimeRelease::default();
        dropped_ok.id = 999;
        dropped_ok.source = AnimeSource::Shikimori;
        dropped_ok.name.main = "Брошенный тайтл".to_string();
        assert!(!excl.is_excluded(&dropped_ok));
    }

    #[test]
    fn sanitizes_shikimori_placeholder_descriptions_and_entities() {
        assert_eq!(super::sanitize_description(Some("Нет описания")), None);
        assert_eq!(
            super::sanitize_description(Some("<div class=\"b-nothing_here\">Нет описания</div>")),
            None
        );
        assert_eq!(super::sanitize_description(Some("No description.")), None);
        assert_eq!(super::sanitize_description(Some("[b][/b]")), None);
        assert_eq!(
            super::sanitize_description(Some(
                "[b]Герой[/b] &mdash; &laquo;лучший&raquo;!<br><br><br>Финал &quot;2026&quot;."
            )),
            Some("Герой — «лучший»!\n\nФинал \"2026\".".to_string())
        );
    }

    #[test]
    fn parses_kodik_availability_responses() {
        assert_eq!(
            super::parse_kodik_get_player_availability(
                r#"{"found":true,"link":"//kodikplayer.com/serial/12345/abc/720p"}"#
            ),
            Some(true)
        );
        assert_eq!(
            super::parse_kodik_get_player_availability(r#"{"found":false,"link":""}"#),
            Some(false)
        );
        assert_eq!(
            super::parse_kodik_get_player_availability(
                r#"{"found":true,"link":"Not Found"}"#
            ),
            Some(false)
        );
        assert_eq!(
            super::parse_kodik_get_player_availability("<html>502 Bad Gateway</html>"),
            None
        );
        assert_eq!(
            super::parse_kodik_search_availability(
                r#"{"results":[{"link":"//kodikplayer.com/video/1/abc/720p"}]}"#
            ),
            Some(true)
        );
        assert_eq!(
            super::parse_kodik_search_availability(r#"{"results":[]}"#),
            Some(false)
        );
        assert_eq!(super::parse_kodik_search_availability("bad json"), None);
    }
}
