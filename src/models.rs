use serde::{Deserialize, Deserializer, Serialize};

pub const BASE_URL: &str = "https://aniliberty.top";
pub const SHIKIMORI_BASE_URL: &str = "https://shikimori.io";

pub const STATUS_WATCHING: &str = "watching";
pub const STATUS_PLANNED: &str = "planned";
pub const STATUS_WATCHED: &str = "watched";
pub const STATUS_DROPPED: &str = "dropped";

pub fn normalize_status(status: &str) -> String {
    match status.trim().to_lowercase().as_str() {
        STATUS_WATCHING => STATUS_WATCHING.to_string(),
        STATUS_PLANNED => STATUS_PLANNED.to_string(),
        STATUS_DROPPED => STATUS_DROPPED.to_string(),
        _ => STATUS_WATCHED.to_string(),
    }
}

pub fn status_label(status: &str) -> &'static str {
    match status {
        STATUS_WATCHING => crate::i18n::tr("Смотрю", "Watching"),
        STATUS_PLANNED => crate::i18n::tr("В планах", "Planned"),
        STATUS_DROPPED => crate::i18n::tr("Брошено", "Dropped"),
        _ => crate::i18n::tr("Просмотрено", "Completed"),
    }
}

/// Normalizes a Unix timestamp (seconds or milliseconds) into milliseconds.
/// Values below `10_000_000_000` (10 digits, i.e. Unix seconds) are multiplied by `1000`.
pub fn normalize_timestamp_ms(raw: u64) -> u64 {
    if raw == 0 {
        0
    } else if raw < 10_000_000_000 {
        raw.saturating_mul(1000)
    } else {
        raw
    }
}

/// Normalizes a Unix timestamp (seconds or milliseconds) into seconds.
pub fn normalize_timestamp_secs(raw: u64) -> u64 {
    if raw >= 10_000_000_000 {
        raw / 1000
    } else {
        raw
    }
}

/// Current UTC timestamp in milliseconds since Unix epoch.
pub fn now_unix_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// Unified Premium check (identical across PC and Android):
/// active if `is_premium == true`, OR `subscription_permanent == true`,
/// OR (`subscription_tier` is non-empty and not `"free"`, AND normalized `expires_at_ms > now_ms`).
pub fn is_user_premium(
    is_premium: bool,
    permanent: bool,
    tier: &str,
    expires_at: u64,
    now_ms: u64,
) -> bool {
    if is_premium || permanent {
        return true;
    }
    let t = tier.trim().to_lowercase();
    if t.is_empty() || t == "free" {
        return false;
    }
    normalize_timestamp_ms(expires_at) > normalize_timestamp_ms(now_ms)
}

/// Backward-compatible alias for `is_user_premium`.
#[allow(dead_code)]
pub fn is_subscription_premium(
    is_premium: bool,
    permanent: bool,
    tier: &str,
    expires_at: u64,
    now_ms: u64,
) -> bool {
    is_user_premium(is_premium, permanent, tier, expires_at, now_ms)
}

fn default_status() -> String {
    STATUS_WATCHED.to_string()
}

fn deserialize_status<'de, D>(deserializer: D) -> Result<String, D::Error>
where
    D: Deserializer<'de>,
{
    let opt = Option::<String>::deserialize(deserializer)?;
    Ok(opt
        .as_deref()
        .map(normalize_status)
        .unwrap_or_else(default_status))
}

fn deserialize_rating<'de, D>(deserializer: D) -> Result<Option<u8>, D::Error>
where
    D: Deserializer<'de>,
{
    let opt = Option::<i64>::deserialize(deserializer)?;
    Ok(opt.and_then(|v| if (1..=10).contains(&v) { Some(v as u8) } else { None }))
}

fn deserialize_string_default<'de, D>(deserializer: D) -> Result<String, D::Error>
where
    D: Deserializer<'de>,
{
    let opt = Option::<String>::deserialize(deserializer)?;
    Ok(opt.unwrap_or_default())
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Deserialize, Serialize, Default)]
pub enum AnimeSource {
    #[default]
    AniLiberty,
    Shikimori,
}

#[derive(Debug, Clone, Deserialize, Serialize, Default)]
pub struct AnimeName {
    #[serde(default)]
    pub main: String,
    #[serde(default)]
    pub english: Option<String>,
    #[serde(default)]
    pub alternative: Option<String>,
}

#[derive(Debug, Clone, Deserialize, Serialize, Default)]
pub struct ReleaseType {
    #[serde(default)]
    pub value: Option<String>,
    #[serde(default)]
    pub description: Option<String>,
}

#[derive(Debug, Clone, Deserialize, Serialize, Default)]
pub struct AgeRating {
    #[serde(default)]
    pub label: Option<String>,
}

#[derive(Debug, Clone, Deserialize, Serialize, Default)]
pub struct Poster {
    #[serde(default)]
    pub src: Option<String>,
    #[serde(default)]
    pub preview: Option<String>,
    #[serde(default)]
    pub thumbnail: Option<String>,
}

fn deserialize_genres_list<'de, D>(deserializer: D) -> Result<Vec<String>, D::Error>
where
    D: Deserializer<'de>,
{
    #[derive(Deserialize)]
    #[serde(untagged)]
    enum GenreEntry {
        Str(String),
        Obj {
            #[serde(default)]
            russian: Option<String>,
            #[serde(default)]
            name: Option<String>,
        },
        Null,
    }
    match Option::<Vec<GenreEntry>>::deserialize(deserializer)? {
        Some(entries) => Ok(entries
            .into_iter()
            .filter_map(|e| match e {
                GenreEntry::Str(s) => {
                    let t = s.trim().to_string();
                    (!t.is_empty()).then_some(t)
                }
                GenreEntry::Obj { russian, name } => russian
                    .or(name)
                    .map(|s| s.trim().to_string())
                    .filter(|s| !s.is_empty()),
                GenreEntry::Null => None,
            })
            .collect()),
        None => Ok(Vec::new()),
    }
}

fn deserialize_season_lenient<'de, D>(deserializer: D) -> Result<Option<String>, D::Error>
where
    D: Deserializer<'de>,
{
    #[derive(Deserialize)]
    #[serde(untagged)]
    enum SeasonEntry {
        Str(String),
        Obj {
            #[serde(default)]
            value: Option<String>,
            #[serde(default)]
            string: Option<String>,
            #[serde(default)]
            description: Option<String>,
        },
        Null,
    }
    let raw = match Option::<SeasonEntry>::deserialize(deserializer)? {
        Some(SeasonEntry::Str(s)) => Some(s),
        Some(SeasonEntry::Obj {
            value,
            string,
            description,
        }) => value.or(string).or(description),
        Some(SeasonEntry::Null) | None => None,
    };
    Ok(raw.and_then(|s| match s.trim().to_lowercase().as_str() {
        "winter" | "зима" | "1" => Some("winter".to_string()),
        "spring" | "весна" | "2" => Some("spring".to_string()),
        "summer" | "лето" | "3" => Some("summer".to_string()),
        "autumn" | "fall" | "осень" | "4" => Some("autumn".to_string()),
        _ => None,
    }))
}

#[derive(Debug, Clone, Deserialize, Serialize, Default)]
pub struct AnimeRelease {
    pub id: u64,
    #[serde(default)]
    pub source: AnimeSource,
    #[serde(default)]
    pub name: AnimeName,
    #[serde(rename = "type", default)]
    pub release_type: Option<ReleaseType>,
    #[serde(default)]
    pub year: Option<u32>,
    #[serde(default)]
    pub episodes_total: Option<u32>,
    #[serde(default)]
    pub age_rating: Option<AgeRating>,
    #[serde(default)]
    pub description: Option<String>,
    #[serde(default)]
    pub poster: Option<Poster>,
    #[serde(default)]
    pub shikimori_id: Option<u64>,
    #[serde(default, deserialize_with = "deserialize_genres_list")]
    pub genres: Vec<String>,
    #[serde(default)]
    pub score: Option<f32>,
    #[serde(default)]
    pub release_status: Option<String>,
    #[serde(default, deserialize_with = "deserialize_season_lenient")]
    pub season: Option<String>,
    #[serde(default)]
    pub trailer_url: Option<String>,
    #[serde(default)]
    pub trailer_watch_url: Option<String>,
}

#[derive(Debug, Clone, Deserialize, Serialize, Default)]
pub struct EpisodeTimeRange {
    #[serde(default, alias = "from")]
    pub start: Option<f64>,
    #[serde(default, alias = "end", alias = "to")]
    pub stop: Option<f64>,
}

impl EpisodeTimeRange {
    pub fn as_valid_pair(&self) -> Option<(f64, f64)> {
        let s = self.start?;
        let e = self.stop?;
        if s.is_finite() && e.is_finite() && s >= 0.0 && e > s + 2.0 {
            Some((s, e))
        } else {
            None
        }
    }
}

#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(untagged)]
pub enum EpisodeSkipEntry {
    Pair(Vec<f64>),
    Range(EpisodeTimeRange),
}

impl EpisodeSkipEntry {
    pub fn as_valid_pair(&self) -> Option<(f64, f64)> {
        match self {
            EpisodeSkipEntry::Pair(v) => {
                if v.len() >= 2 {
                    let s = v[0];
                    let e = v[1];
                    if s.is_finite() && e.is_finite() && s >= 0.0 && e > s + 2.0 {
                        return Some((s, e));
                    }
                }
                None
            }
            EpisodeSkipEntry::Range(r) => r.as_valid_pair(),
        }
    }
}

#[derive(Debug, Clone, Deserialize, Serialize, Default)]
pub struct EpisodeSkips {
    #[serde(default)]
    pub opening: Option<EpisodeSkipEntry>,
    #[serde(default)]
    pub ending: Option<EpisodeSkipEntry>,
}

#[derive(Debug, Clone, Deserialize, Serialize, Default)]
pub struct AnimeEpisode {
    #[serde(default)]
    pub ordinal: Option<f32>,
    #[serde(default)]
    pub name: Option<String>,
    #[serde(default)]
    pub hls_480: Option<String>,
    #[serde(default)]
    pub hls_720: Option<String>,
    #[serde(default)]
    pub hls_1080: Option<String>,
    #[serde(default)]
    pub opening: Option<EpisodeTimeRange>,
    #[serde(default)]
    pub ending: Option<EpisodeTimeRange>,
    #[serde(default)]
    pub skips: Option<EpisodeSkips>,
    #[serde(default)]
    pub duration: Option<f64>,
}

impl AnimeEpisode {
    pub fn effective_opening(&self) -> Option<(f64, f64)> {
        self.opening
            .as_ref()
            .and_then(|r| r.as_valid_pair())
            .or_else(|| {
                self.skips
                    .as_ref()
                    .and_then(|sk| sk.opening.as_ref())
                    .and_then(|e| e.as_valid_pair())
            })
    }

    pub fn effective_ending(&self) -> Option<(f64, f64)> {
        self.ending
            .as_ref()
            .and_then(|r| r.as_valid_pair())
            .or_else(|| {
                self.skips
                    .as_ref()
                    .and_then(|sk| sk.ending.as_ref())
                    .and_then(|e| e.as_valid_pair())
            })
    }
}

impl AnimeRelease {
    pub fn display_title(&self) -> &str {
        if crate::i18n::is_en() {
            if let Some(eng) = &self.name.english {
                if !eng.trim().is_empty() {
                    return eng;
                }
            }
        }
        if !self.name.main.trim().is_empty() {
            &self.name.main
        } else if let Some(eng) = &self.name.english {
            if !eng.trim().is_empty() {
                return eng;
            }
            crate::i18n::tr("Без названия", "Untitled")
        } else {
            crate::i18n::tr("Без названия", "Untitled")
        }
    }

    pub fn type_label(&self) -> Option<&str> {
        self.release_type
            .as_ref()
            .and_then(|t| t.description.as_deref().or(t.value.as_deref()))
            .filter(|s| !s.trim().is_empty())
    }

    pub fn effective_shikimori_id(&self) -> Option<u64> {
        self.shikimori_id.filter(|&id| id > 0).or_else(|| {
            if self.source == AnimeSource::Shikimori && self.id > 0 {
                Some(self.id)
            } else {
                None
            }
        })
    }

    pub fn poster_full_url(&self) -> Option<String> {
        let p = self.poster.as_ref()?;
        for candidate in [
            p.src.as_deref(),
            p.preview.as_deref(),
            p.thumbnail.as_deref(),
        ]
        .into_iter()
        .flatten()
        {
            let trimmed = candidate.trim();
            if !trimmed.is_empty() && !is_missing_poster_url(trimmed) {
                return Some(normalize_for_source(trimmed, self.source));
            }
        }
        None
    }

    pub fn poster_thumb_url(&self) -> Option<String> {
        let p = self.poster.as_ref()?;
        for candidate in [
            p.thumbnail.as_deref(),
            p.preview.as_deref(),
            p.src.as_deref(),
        ]
        .into_iter()
        .flatten()
        {
            let trimmed = candidate.trim();
            if !trimmed.is_empty() && !is_missing_poster_url(trimmed) {
                return Some(normalize_for_source(trimmed, self.source));
            }
        }
        None
    }

    pub fn poster_fallback_url(&self) -> Option<String> {
        let p = self.poster.as_ref()?;
        let primary = self.poster_full_url();
        for candidate in [
            p.preview.as_deref(),
            p.thumbnail.as_deref(),
            p.src.as_deref(),
        ]
        .into_iter()
        .flatten()
        {
            let trimmed = candidate.trim();
            if !trimmed.is_empty() && !is_missing_poster_url(trimmed) {
                let norm = normalize_for_source(trimmed, self.source);
                if primary.as_deref() != Some(norm.as_str()) {
                    return Some(norm);
                }
            }
        }
        None
    }
}

pub fn normalize_for_source(path: &str, source: AnimeSource) -> String {
    if source == AnimeSource::Shikimori || path.contains("shikimori") {
        normalize_shikimori_url(path)
    } else {
        normalize_url(path)
    }
}

pub fn normalize_url(path: &str) -> String {
    if path.starts_with("http://") || path.starts_with("https://") {
        path.to_string()
    } else if path.starts_with('/') {
        format!("{BASE_URL}{path}")
    } else {
        format!("{BASE_URL}/{path}")
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WatchedEntry {
    #[serde(default)]
    pub id: u64,
    #[serde(default)]
    pub source: AnimeSource,
    #[serde(default)]
    pub title: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub english_title: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub year: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub release_type: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub episodes_total: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub age_rating: Option<String>,
    #[serde(default, skip_serializing)]
    pub description: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub poster_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub thumb_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub shikimori_id: Option<u64>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub genres: Vec<String>,
    #[serde(default = "default_status", deserialize_with = "deserialize_status")]
    pub status: String,
    #[serde(default)]
    pub current_episode: u32,
    #[serde(default)]
    pub timestamp_sec: u32,
    #[serde(default)]
    pub last_position_sec: u32,
    #[serde(default)]
    pub duration_sec: u32,
    #[serde(default)]
    pub last_watched_at: u64,
    #[serde(default)]
    pub updated_at: u64,
    #[serde(default, deserialize_with = "deserialize_rating", skip_serializing_if = "Option::is_none")]
    pub rating: Option<u8>,
    #[serde(default, deserialize_with = "deserialize_string_default", skip_serializing_if = "String::is_empty")]
    pub note: String,
    #[serde(default, deserialize_with = "deserialize_string_default", skip_serializing_if = "String::is_empty")]
    pub preferred_dub: String,
    #[serde(default, deserialize_with = "deserialize_string_default", skip_serializing_if = "String::is_empty")]
    pub player_source: String,
    #[serde(default, deserialize_with = "deserialize_string_default", skip_serializing_if = "String::is_empty")]
    pub translation_id: String,
    #[serde(default)]
    pub total_episodes: u32,
    #[serde(default)]
    pub known_released_episodes: u32,
    #[serde(default)]
    pub has_new_episode: bool,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub watched_episodes: Vec<u32>,
}

impl Default for WatchedEntry {
    fn default() -> Self {
        Self {
            id: 0,
            source: AnimeSource::AniLiberty,
            title: String::new(),
            english_title: None,
            year: None,
            release_type: None,
            episodes_total: None,
            age_rating: None,
            description: None,
            poster_url: None,
            thumb_url: None,
            shikimori_id: None,
            genres: Vec::new(),
            status: default_status(),
            current_episode: 0,
            timestamp_sec: 0,
            last_position_sec: 0,
            duration_sec: 0,
            last_watched_at: 0,
            updated_at: 0,
            rating: None,
            note: String::new(),
            preferred_dub: String::new(),
            player_source: String::new(),
            translation_id: String::new(),
            total_episodes: 0,
            known_released_episodes: 0,
            has_new_episode: false,
            watched_episodes: Vec::new(),
        }
    }
}

impl WatchedEntry {
    pub fn effective_total_episodes(&self) -> u32 {
        self.total_episodes.max(self.episodes_total.unwrap_or(0))
    }

    pub fn localized_title(&self) -> &str {
        if crate::i18n::is_en() {
            if let Some(eng) = &self.english_title {
                if !eng.trim().is_empty() {
                    return eng;
                }
            }
        }
        &self.title
    }

    pub fn effective_position_sec(&self) -> u32 {
        if self.last_position_sec > 0 {
            self.last_position_sec
        } else {
            self.timestamp_sec
        }
    }

    pub fn effective_updated_at(&self) -> u64 {
        normalize_timestamp_secs(self.updated_at).max(normalize_timestamp_secs(self.last_watched_at))
    }

    pub fn from_release_with_status(r: &AnimeRelease, status: &str) -> Self {
        Self {
            id: r.id,
            source: r.source,
            title: r.display_title().to_string(),
            english_title: r.name.english.clone(),
            year: r.year,
            release_type: r.type_label().map(str::to_string),
            episodes_total: r.episodes_total,
            age_rating: r.age_rating.as_ref().and_then(|a| a.label.clone()),
            description: None,
            poster_url: r.poster_full_url(),
            thumb_url: r.poster_thumb_url(),
            shikimori_id: r.effective_shikimori_id(),
            genres: r.genres.clone(),
            status: normalize_status(status),
            total_episodes: r.episodes_total.unwrap_or(0),
            ..Default::default()
        }
    }
}

impl From<&AnimeRelease> for WatchedEntry {
    fn from(r: &AnimeRelease) -> Self {
        Self::from_release_with_status(r, STATUS_WATCHED)
    }
}

impl From<&WatchedEntry> for AnimeRelease {
    fn from(w: &WatchedEntry) -> Self {
        let norm_poster = w
            .poster_url
            .as_deref()
            .map(|p| normalize_for_source(p, w.source));
        let norm_thumb = w
            .thumb_url
            .as_deref()
            .map(|p| normalize_for_source(p, w.source));
        Self {
            id: w.id,
            source: w.source,
            name: AnimeName {
                main: w.title.clone(),
                english: w.english_title.clone(),
                alternative: None,
            },
            release_type: w.release_type.as_ref().map(|t| ReleaseType {
                value: Some(t.clone()),
                description: Some(t.clone()),
            }),
            year: w.year,
            episodes_total: w
                .episodes_total
                .or_else(|| (w.total_episodes > 0).then_some(w.total_episodes)),
            age_rating: w.age_rating.as_ref().map(|l| AgeRating {
                label: Some(l.clone()),
            }),
            description: None,
            poster: if norm_poster.is_some() || norm_thumb.is_some() {
                Some(Poster {
                    src: norm_poster.clone(),
                    preview: norm_poster,
                    thumbnail: norm_thumb,
                })
            } else {
                None
            },
            shikimori_id: w.shikimori_id.filter(|&id| id > 0).or_else(|| {
                if w.source == AnimeSource::Shikimori && w.id > 0 {
                    Some(w.id)
                } else {
                    None
                }
            }),
            genres: w.genres.clone(),
            score: None,
            release_status: None,
            season: None,
            trailer_url: None,
            trailer_watch_url: None,
        }
    }
}

#[derive(Debug, Clone)]
pub struct RelatedAnime {
    pub relation_label: String,
    pub relation_order: u8,
    pub release: AnimeRelease,
}

#[allow(dead_code)]
#[derive(Debug, Clone)]
pub struct CalendarAnimeItem {
    pub next_episode: u32,
    pub next_episode_at: String,
    pub weekday: usize,
    pub time_hhmm: String,
    pub date_ddmm: String,
    pub sort_unix: i64,
    pub release: AnimeRelease,
}

#[derive(Debug, Clone, Deserialize, Default)]
pub struct ShikimoriImage {
    #[serde(default)]
    pub original: Option<String>,
    #[serde(default)]
    pub preview: Option<String>,
    #[serde(default)]
    pub x96: Option<String>,
}

fn deserialize_string_list<'de, D>(deserializer: D) -> Result<Vec<String>, D::Error>
where
    D: Deserializer<'de>,
{
    #[derive(Deserialize)]
    #[serde(untagged)]
    enum StringOrVec {
        One(String),
        Many(Vec<Option<String>>),
        Null,
    }
    match Option::<StringOrVec>::deserialize(deserializer)? {
        Some(StringOrVec::One(s)) => {
            let t = s.trim().to_string();
            Ok(if t.is_empty() { Vec::new() } else { vec![t] })
        }
        Some(StringOrVec::Many(v)) => Ok(v
            .into_iter()
            .flatten()
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .collect()),
        Some(StringOrVec::Null) | None => Ok(Vec::new()),
    }
}

fn deserialize_opt_f32_lenient<'de, D>(deserializer: D) -> Result<Option<f32>, D::Error>
where
    D: Deserializer<'de>,
{
    #[derive(Deserialize)]
    #[serde(untagged)]
    enum NumOrStr {
        F(f32),
        S(String),
        Null,
    }
    match Option::<NumOrStr>::deserialize(deserializer)? {
        Some(NumOrStr::F(v)) => Ok((v.is_finite() && v > 0.0).then_some(v)),
        Some(NumOrStr::S(s)) => Ok(s
            .trim()
            .parse::<f32>()
            .ok()
            .filter(|v| v.is_finite() && *v > 0.0)),
        Some(NumOrStr::Null) | None => Ok(None),
    }
}

pub fn season_from_aired_on(aired_on: Option<&str>) -> Option<String> {
    let s = aired_on?.trim();
    let month: u32 = s.get(5..7)?.parse().ok()?;
    let label = match month {
        12 | 1 | 2 => "winter",
        3 | 4 | 5 => "spring",
        6 | 7 | 8 => "summer",
        9 | 10 | 11 => "autumn",
        _ => return None,
    };
    Some(label.to_string())
}

#[allow(dead_code)]
#[derive(Debug, Clone, Deserialize)]
pub struct ShikimoriAnime {
    pub id: u64,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub russian: Option<String>,
    #[serde(default, deserialize_with = "deserialize_string_list")]
    pub english: Vec<String>,
    #[serde(default)]
    pub image: Option<ShikimoriImage>,
    #[serde(default)]
    pub kind: Option<String>,
    #[serde(default)]
    pub status: Option<String>,
    #[serde(default, deserialize_with = "deserialize_opt_f32_lenient")]
    pub score: Option<f32>,
    #[serde(default)]
    pub aired_on: Option<String>,
    #[serde(default)]
    pub episodes: Option<u32>,
    #[serde(default)]
    pub episodes_aired: Option<u32>,
}

pub fn is_missing_poster_url(url: &str) -> bool {
    let lower = url.trim().to_lowercase();
    if lower.is_empty() {
        return true;
    }
    lower.contains("missing_original")
        || lower.contains("missing_preview")
        || lower.contains("missing_x96")
        || lower.contains("missing_x48")
        || lower.contains("missing_main")
        || lower.contains("/assets/globals/missing")
        || lower.contains("/404.")
        || lower.contains("/404?")
        || lower.contains("not_found")
        || lower.contains("not-found")
        || lower.contains("no_image")
        || lower.contains("no-image")
}

pub fn normalize_shikimori_url_with_base(path: &str, base: &str) -> String {
    let trimmed = path.trim();
    if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
        let lower = trimmed.to_lowercase();
        if let Some(scheme_end) = lower.find("://") {
            let after_scheme = &lower[scheme_end + 3..];
            let host_end = after_scheme.find('/').unwrap_or(after_scheme.len());
            let host = &after_scheme[..host_end];
            if host.starts_with("shikimori.") && host != "shikimori.io" {
                let rest = &trimmed[scheme_end + 3 + host_end..];
                return format!("{SHIKIMORI_BASE_URL}{rest}");
            }
        }
        trimmed.to_string()
    } else if trimmed.starts_with("//") {
        normalize_shikimori_url_with_base(&format!("https:{trimmed}"), base)
    } else {
        let base_clean = base.trim_end_matches('/');
        if trimmed.starts_with('/') {
            format!("{base_clean}{trimmed}")
        } else {
            format!("{base_clean}/{trimmed}")
        }
    }
}

pub fn normalize_shikimori_url(path: &str) -> String {
    normalize_shikimori_url_with_base(path, SHIKIMORI_BASE_URL)
}

fn map_shikimori_kind(kind: &str) -> &str {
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

impl ShikimoriAnime {
    pub fn into_release_with_base(self, base: &str) -> AnimeRelease {
        let main = self
            .russian
            .as_deref()
            .map(str::trim)
            .filter(|v| !v.is_empty())
            .map(str::to_string)
            .unwrap_or_else(|| self.name.clone());

        let year = self
            .aired_on
            .as_deref()
            .and_then(|d| d.get(0..4))
            .and_then(|y| y.parse::<u32>().ok());

        let kind_label = self
            .kind
            .as_deref()
            .map(map_shikimori_kind)
            .filter(|k| !k.is_empty())
            .map(str::to_string);

        let poster = self.image.map(|img| {
            let clean = |opt: Option<&str>| {
                opt.map(str::trim)
                    .filter(|p| !p.is_empty() && !is_missing_poster_url(p))
                    .map(|p| normalize_shikimori_url_with_base(p, base))
            };
            Poster {
                src: clean(img.original.as_deref()),
                preview: clean(img.preview.as_deref()).or_else(|| clean(img.original.as_deref())),
                thumbnail: clean(img.preview.as_deref())
                    .or_else(|| clean(img.x96.as_deref()))
                    .or_else(|| clean(img.original.as_deref())),
            }
        });

        let alt_english = self.english.into_iter().next();
        let release_status = self.status.as_deref().and_then(|st| match st.trim().to_lowercase().as_str() {
            "ongoing" => Some("ongoing".to_string()),
            "released" => Some("released".to_string()),
            _ => None,
        });
        let season = season_from_aired_on(self.aired_on.as_deref());

        AnimeRelease {
            id: self.id,
            source: AnimeSource::Shikimori,
            name: AnimeName {
                main,
                english: if self.name.is_empty() {
                    None
                } else {
                    Some(self.name)
                },
                alternative: alt_english,
            },
            release_type: kind_label.map(|k| ReleaseType {
                value: Some(k.clone()),
                description: Some(k),
            }),
            year,
            episodes_total: self.episodes.filter(|&e| e > 0),
            age_rating: None,
            description: None,
            poster,
            shikimori_id: Some(self.id).filter(|&id| id > 0),
            genres: Vec::new(),
            score: self.score,
            release_status,
            season,
            trailer_url: None,
            trailer_watch_url: None,
        }
    }
}

impl From<ShikimoriAnime> for AnimeRelease {
    fn from(s: ShikimoriAnime) -> Self {
        s.into_release_with_base(SHIKIMORI_BASE_URL)
    }
}
