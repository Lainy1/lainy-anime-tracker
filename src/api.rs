use std::collections::{HashMap, HashSet};
use std::io::Read;
use std::sync::{Mutex, OnceLock};
use std::thread;
use std::time::Duration;

use eframe::egui::ColorImage;
use serde::{Deserialize, Serialize};

use crate::models::{
    is_missing_poster_url, normalize_shikimori_url, normalize_shikimori_url_with_base,
    AnimeEpisode, AnimeName, AnimeRelease, AnimeSource, CalendarAnimeItem, Poster, RelatedAnime,
    ReleaseType, ShikimoriAnime, ShikimoriImage, WatchedEntry, BASE_URL, SHIKIMORI_BASE_URL,
    STATUS_DROPPED, STATUS_PLANNED, STATUS_WATCHED, STATUS_WATCHING,
};

const USER_AGENT: &str = concat!("LainyAnimeTracker/", env!("CARGO_PKG_VERSION"));
pub const SHIKIMORI_USER_AGENT: &str = "LainyAnimeTracker";
pub const SHIKIMORI_OAUTH_REDIRECT_URI: &str = "urn:ietf:wg:oauth:2.0:oob";
const SHIKIMORI_TIMEOUT_SECS: u64 = 12;
const SEARCH_PROXY_URL: &str = "https://functions.yandexcloud.net/d4evspshn7e16uffl7tp";
const ANILIBRIA_V3_BASE_URL: &str = "https://api.anilibria.tv";
const ANILIBRIA_MEDIA_BASE_URL: &str = "https://anilibria.tv";
const KODIK_BROWSER_UA: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
pub const KODIK_PRIMARY_HOST: &str = "kodikplayer.com";
pub const KODIK_MIRRORS: [&str; 3] = ["kodikplayer.com", "kodik.biz", "kodik.cc"];
const KODIK_API_SEARCH_URL: &str = "https://kodik-api.com/search";
const KODIK_API_SEARCH_URL_FALLBACK: &str = "https://kodikapi.com/search";
const SHIKIMORI_API_USER_AGENT: &str = "LainyAnimeTracker";
const KODIK_API_TOKENS: [&str; 2] = [
    "447d179e875efe44217f20d1ee2146be",
    "b7cc4293ed475c4ad1fd599d114f4435",
];
pub const SHIKIMORI_TIMEOUT_MSG: &str = "Не удалось подключиться к Shikimori (таймаут сети / ошибка DNS на shikimori.io и резервном прокси). Проверьте интернет или включите VPN/обход блокировок";
pub const SHIKIMORI_RATE_LIMIT_MSG: &str = "Shikimori вернул HTTP 429 Too Many Requests (превышен лимит запросов). Подождите пару секунд и повторите поиск";

#[derive(Debug, Clone)]
pub struct SearchReleasesResult {
    pub items: Vec<AnimeRelease>,
    pub warning: Option<String>,
}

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
        .timeout_connect(Duration::from_secs(SHIKIMORI_TIMEOUT_SECS))
        .timeout_read(Duration::from_secs(SHIKIMORI_TIMEOUT_SECS))
        .user_agent(USER_AGENT)
        .build()
}

fn shikimori_agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .redirects(5)
        .timeout_connect(Duration::from_secs(SHIKIMORI_TIMEOUT_SECS))
        .timeout_read(Duration::from_secs(SHIKIMORI_TIMEOUT_SECS))
        .user_agent(SHIKIMORI_USER_AGENT)
        .build()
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

fn get_shikimori_json_once(url: &str) -> Result<String, String> {
    match shikimori_agent()
        .get(url)
        .set("User-Agent", SHIKIMORI_USER_AGENT)
        .set("Accept", "application/json")
        .call()
    {
        Ok(resp) => {
            if resp.status() != 200 {
                return Err(format!("HTTP {}", resp.status()));
            }
            let mut body = String::new();
            resp.into_reader()
                .take(8 * 1024 * 1024)
                .read_to_string(&mut body)
                .map_err(|e| format!("Ошибка чтения ответа: {e}"))?;
            Ok(body)
        }
        Err(ureq::Error::Status(code, _)) => Err(format!("HTTP {code}")),
        Err(ureq::Error::Transport(t)) => Err(format!("Ошибка сети: {t}")),
    }
}

fn is_connection_or_timeout_error(err: &str) -> bool {
    let lower = err.to_lowercase();
    lower.contains("10060")
        || lower.contains("timed out")
        || lower.contains("timeout")
        || lower.contains("tls")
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

fn should_fallback_to_shikimori_proxy(err: &str) -> bool {
    err.contains("HTTP 403")
        || err.contains("HTTP 429")
        || err.contains("HTTP 5")
        || is_connection_or_timeout_error(err)
}

/// Единая функция HTTP-запросов к API Shikimori (поиск, детали, импорт, связи, календарь):
/// - Домен: https://shikimori.io
/// - User-Agent: LainyAnimeTracker/1.9.0, Accept: application/json (без Origin и Referer)
/// - Таймаут подключения и чтения: 12 секунд
/// - Автоматический фолбэк на резервный прокси Яндекс Облака при 403, 429, 5xx или таймауте/сетевой ошибке
pub fn get_shikimori_json(path_and_query: &str) -> Result<(String, String), String> {
    let normalized_path = if path_and_query.starts_with('/') {
        path_and_query.to_string()
    } else {
        format!("/{path_and_query}")
    };
    let primary_url = format!("{SHIKIMORI_BASE_URL}{normalized_path}");
    match get_shikimori_json_once(&primary_url) {
        Ok(body) => Ok((body, SHIKIMORI_BASE_URL.to_string())),
        Err(first_err) => {
            if !should_fallback_to_shikimori_proxy(&first_err) {
                return Err(first_err);
            }
            let proxy_url = build_shikimori_proxy_url(&normalized_path);
            match get_shikimori_json_once(&proxy_url) {
                Ok(body) => Ok((body, SHIKIMORI_BASE_URL.to_string())),
                Err(second_err) => {
                    if second_err.contains("HTTP 429")
                        || (first_err.contains("HTTP 429") && !second_err.starts_with("HTTP "))
                    {
                        Err(SHIKIMORI_RATE_LIMIT_MSG.to_string())
                    } else if is_connection_or_timeout_error(&first_err)
                        && (is_connection_or_timeout_error(&second_err)
                            || !second_err.starts_with("HTTP "))
                    {
                        Err(SHIKIMORI_TIMEOUT_MSG.to_string())
                    } else if second_err.starts_with("HTTP ") {
                        Err(format!("Ошибка Shikimori: {second_err}"))
                    } else if first_err.starts_with("HTTP ") {
                        Err(format!("Ошибка Shikimori: {first_err}"))
                    } else {
                        Err(SHIKIMORI_TIMEOUT_MSG.to_string())
                    }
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
            genres: Vec::new(),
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

fn search_shikimori(encoded_query: &str) -> Result<Vec<AnimeRelease>, String> {
    let (body, base) = get_shikimori_json(&format!("/api/animes?search={encoded_query}&limit=20"))?;
    let items = serde_json::from_str::<Vec<ShikimoriAnime>>(&body)
        .map_err(|e| format!("Ошибка разбора ответа Shikimori: {e}"))?;
    Ok(items
        .into_iter()
        .map(|s| s.into_release_with_base(&base))
        .collect())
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

pub fn search_releases(query: &str) -> Result<SearchReleasesResult, String> {
    let trimmed = query.trim();
    let encoded = percent_encode(trimmed);

    let (al_res, sh_res) = thread::scope(|s| {
        let al_handle = s.spawn(|| search_aniliberty(&encoded));
        let sh_handle = s.spawn(|| search_shikimori(&encoded));
        (
            al_handle
                .join()
                .unwrap_or_else(|_| Err("Поток AniLiberty завершился с ошибкой".to_string())),
            sh_handle
                .join()
                .unwrap_or_else(|_| Err("Поток Shikimori завершился с ошибкой".to_string())),
        )
    });

    match (al_res, sh_res) {
        (Ok(al), Ok(sh)) => Ok(SearchReleasesResult {
            items: merge_and_rank_results(trimmed, al, sh),
            warning: None,
        }),
        (Ok(al), Err(sh_err)) => {
            if al.is_empty() {
                Err(sh_err)
            } else {
                Ok(SearchReleasesResult {
                    items: merge_and_rank_results(trimmed, al, Vec::new()),
                    warning: Some(format!(
                        "Shikimori: {sh_err} (показаны результаты AniLiberty)"
                    )),
                })
            }
        }
        (Err(al_err), Ok(sh)) => {
            if sh.is_empty() {
                Err(format!("AniLiberty: {al_err}"))
            } else {
                Ok(SearchReleasesResult {
                    items: merge_and_rank_results(trimmed, Vec::new(), sh),
                    warning: None,
                })
            }
        }
        (Err(al_err), Err(sh_err)) => Err(format!("Shikimori: {sh_err}\nAniLiberty: {al_err}")),
    }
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
    for q in [Some(title), english_title].into_iter().flatten() {
        let trimmed = q.trim();
        if trimmed.is_empty() {
            continue;
        }
        if let Ok(items) = search_aniliberty(&percent_encode(trimmed)) {
            let mut best: Option<(AnimeRelease, u32)> = None;
            for item in items {
                if item.id == 0 {
                    continue;
                }
                let alt: Vec<String> = item.name.alternative.iter().cloned().collect();
                let score = best_score_for_candidate_with_year(
                    trimmed,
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

    let raw = detail
        .description
        .as_deref()
        .filter(|s| !s.trim().is_empty())
        .or_else(|| {
            detail
                .description_html
                .as_deref()
                .filter(|s| !s.trim().is_empty())
        });
    let description = raw.map(clean_markup).filter(|s| !s.trim().is_empty());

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
        .name
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);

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
    let body = get_json_text(&url)?;
    let detail = serde_json::from_str::<AniLibertyReleaseDetail>(&body)
        .map_err(|e| format!("Ошибка разбора серий AniLiberty: {e}"))?;
    let playable: Vec<AnimeEpisode> = detail
        .episodes
        .into_iter()
        .filter(|ep| ep.hls_1080.is_some() || ep.hls_720.is_some() || ep.hls_480.is_some())
        .collect();
    if playable.is_empty() {
        Err("У релиза AniLiberty нет доступных HLS-потоков".to_string())
    } else {
        Ok(playable)
    }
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

    out.trim().to_string()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KodikTranslation {
    pub title: String,
    pub embed_url: String,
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

fn extract_select_block<'a>(html: &'a str, marker_class: &str) -> Option<&'a str> {
    let lower = html.to_lowercase();
    let marker_pos = lower.find(&marker_class.to_lowercase())?;
    let after_marker = &html[marker_pos..];
    let after_marker_lower = &lower[marker_pos..];
    let select_start = after_marker_lower.find("<select")?;
    let select_rest = &after_marker[select_start..];
    let select_rest_lower = &after_marker_lower[select_start..];
    let select_end = select_rest_lower.find("</select>")?;
    Some(&select_rest[..select_end + "</select>".len()])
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
                episodes_count: if is_movie { 1 } else { max_episodes },
                is_subtitles,
                is_movie,
                is_fallback_find_player: false,
            });
        }
    }

    (translations, max_episodes)
}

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

pub fn is_outdated_kodik_host(host: &str) -> bool {
    let h = host.trim().to_ascii_lowercase();
    let h = h.split(':').next().unwrap_or(&h);
    matches!(
        h,
        "kodik.info" | "www.kodik.info" | "kodik.online" | "www.kodik.online"
    )
}

pub fn is_any_kodik_host(host: &str) -> bool {
    let h = host.trim().to_ascii_lowercase();
    let h = h.split(':').next().unwrap_or(&h);
    matches!(
        h,
        "kodik.info"
            | "www.kodik.info"
            | "kodik.online"
            | "www.kodik.online"
            | "kodikplayer.com"
            | "www.kodikplayer.com"
            | "kodik.biz"
            | "www.kodik.biz"
            | "kodik.cc"
            | "www.kodik.cc"
            | "aniqit.com"
            | "www.aniqit.com"
    )
}

pub fn rewrite_kodik_host(url: &str, target_host: &str) -> String {
    let trimmed = url.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    let normalized = if trimmed.starts_with("//") {
        format!("https:{trimmed}")
    } else {
        trimmed.to_string()
    };
    let Some(scheme_end) = normalized.find("://") else {
        return normalized;
    };
    let rest = &normalized[scheme_end + 3..];
    let host_end = rest.find(['/', '?', '#']).unwrap_or(rest.len());
    let host = &rest[..host_end];
    if is_any_kodik_host(host) {
        let tail = &rest[host_end..];
        format!("https://{target_host}{tail}")
    } else {
        normalized
    }
}

pub fn normalize_kodik_url(url: &str) -> String {
    let trimmed = url.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    let normalized = if trimmed.starts_with("//") {
        format!("https:{trimmed}")
    } else {
        trimmed.to_string()
    };
    let Some(scheme_end) = normalized.find("://") else {
        return normalized;
    };
    let rest = &normalized[scheme_end + 3..];
    let host_end = rest.find(['/', '?', '#']).unwrap_or(rest.len());
    let host = &rest[..host_end];
    if is_outdated_kodik_host(host) {
        let tail = &rest[host_end..];
        format!("https://{KODIK_PRIMARY_HOST}{tail}")
    } else {
        normalized
    }
}

fn origin_from_url(url: &str) -> String {
    let normalized = normalize_kodik_url(url);
    if let Some(scheme_end) = normalized.find("://") {
        let rest = &normalized[scheme_end + 3..];
        let host_end = rest.find('/').unwrap_or(rest.len());
        return normalized[..scheme_end + 3 + host_end].to_string();
    }
    format!("https://{KODIK_PRIMARY_HOST}")
}

fn fetch_kodik_html(agent: &ureq::Agent, url: &str) -> Result<(String, String), String> {
    let resp = agent
        .get(url)
        .set("Referer", "https://shikimori.io/")
        .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .set("Accept-Language", "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7")
        .call()
        .map_err(|e| format!("Kodik HTTP error: {e}"))?;
    let final_url = resp.get_url().to_string();
    let mut body = String::new();
    resp.into_reader()
        .take(2 * 1024 * 1024)
        .read_to_string(&mut body)
        .map_err(|e| format!("Kodik read error: {e}"))?;
    Ok((final_url, body))
}

pub fn default_kodik_catalog(shikimori_id: u64) -> KodikCatalog {
    let url = format!("https://{KODIK_PRIMARY_HOST}/find-player?shikimoriID={shikimori_id}");
    KodikCatalog {
        browser_url: url.clone(),
        translations: vec![KodikTranslation {
            title: "Kodik (Все озвучки)".to_string(),
            embed_url: url,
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

fn json_val_to_u32(val: Option<&serde_json::Value>) -> Option<u32> {
    let v = val?;
    v.as_u64()
        .map(|n| n as u32)
        .or_else(|| v.as_str().and_then(|s| s.trim().parse::<u32>().ok()))
}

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

#[derive(Deserialize)]
struct KodikApiResponse {
    #[serde(default)]
    results: Vec<KodikApiItem>,
}

#[derive(Deserialize, Default)]
struct KodikMaterialData {
    #[serde(default)]
    shikimori_id: Option<serde_json::Value>,
    #[serde(default)]
    year: Option<serde_json::Value>,
}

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

#[derive(Deserialize)]
struct KodikApiTranslation {
    #[serde(default)]
    id: u64,
    #[serde(default)]
    title: String,
    #[serde(rename = "type", default)]
    tr_type: String,
}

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

fn kodik_item_year(item: &KodikApiItem) -> Option<u32> {
    item.material_data
        .as_ref()
        .and_then(|m| json_val_to_u32(m.year.as_ref()))
        .or_else(|| json_val_to_u32(item.year.as_ref()))
}

fn kodik_item_season(item: &KodikApiItem) -> Option<u32> {
    json_val_to_u32(item.last_season.as_ref())
        .or_else(|| extract_target_season(&item.title_orig))
        .or_else(|| extract_target_season(&item.title))
}

fn kodik_item_has_season(item: &KodikApiItem, target_season: u32) -> bool {
    let key = target_season.to_string();
    item.seasons
        .as_ref()
        .is_some_and(|map| map.contains_key(&key))
}

fn kodik_item_season_count(item: &KodikApiItem) -> usize {
    item.seasons.as_ref().map(|m| m.len()).unwrap_or(0)
}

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

/// Queries `https://kodik-api.com/search` (fallback: `https://kodikapi.com/search` on network error)
/// with `with_material_data=true&with_episodes=true`.
/// - Never passes `strict=true` / `full_match=true`.
/// - Never filters out items by `blocked_countries`.
/// - When searching by `shikimori_id`, does NOT restrict `types` (keeps anime, anime-serial, ova, special).
/// - When searching by text (`title_orig`, `title`), passes `types=anime-serial,anime`.
fn query_kodik_api_raw(
    agent: &ureq::Agent,
    param_name: &str,
    param_value: &str,
) -> Option<Vec<KodikApiItem>> {
    let clean_val = param_value.trim();
    if clean_val.is_empty() {
        return None;
    }
    let encoded_val = percent_encode(clean_val);
    let types_param = if param_name == "shikimori_id" {
        ""
    } else {
        "&types=anime-serial,anime"
    };

    for token in KODIK_API_TOKENS {
        for base_url in [KODIK_API_SEARCH_URL, KODIK_API_SEARCH_URL_FALLBACK] {
            let url = format!(
                "{base_url}?token={token}&{param_name}={encoded_val}{types_param}&with_material_data=true&with_episodes=true"
            );
            let resp = match agent
                .get(&url)
                .set("Accept", "application/json")
                .set("Referer", "https://shikimori.io/")
                .call()
            {
                Ok(r) => r,
                // Bad/blocked token: try next token
                Err(ureq::Error::Status(401 | 403, _)) => break,
                // Other HTTP status or network error: try fallback host
                Err(_) => continue,
            };

            let mut body = String::new();
            if resp
                .into_reader()
                .take(4 * 1024 * 1024)
                .read_to_string(&mut body)
                .is_err()
            {
                continue;
            }

            let Ok(parsed) = serde_json::from_str::<KodikApiResponse>(&body) else {
                continue;
            };

            if !parsed.results.is_empty() {
                return Some(parsed.results);
            }
            return None;
        }
    }

    None
}

fn fetch_shikimori_detail_ua(shikimori_id: u64) -> Option<ShikimoriDetail> {
    let url = format!("https://shikimori.io/api/animes/{shikimori_id}");
    let resp = agent()
        .get(&url)
        .set("User-Agent", SHIKIMORI_API_USER_AGENT)
        .set("Accept", "application/json")
        .call()
        .ok();
    if let Some(r) = resp {
        let mut body = String::new();
        if r.into_reader()
            .take(4 * 1024 * 1024)
            .read_to_string(&mut body)
            .is_ok()
        {
            if let Ok(d) = serde_json::from_str::<ShikimoriDetail>(&body) {
                return Some(d);
            }
        }
    }
    // Fallback to the app's proxy-aware Shikimori client
    let (body, _) = get_shikimori_json(&format!("/api/animes/{shikimori_id}")).ok()?;
    serde_json::from_str::<ShikimoriDetail>(&body).ok()
}

/// Finds the direct tv-prequel of a Shikimori anime via `/api/animes/<id>/related`
/// (`relation == "Prequel"` / `"Предыстория"` / `"Предыдущий сезон"` with `kind == "tv"`).
fn fetch_shikimori_tv_prequel_id(shikimori_id: u64) -> Option<u64> {
    let url = format!("https://shikimori.io/api/animes/{shikimori_id}/related");
    let mut body = String::new();
    let direct = agent()
        .get(&url)
        .set("User-Agent", SHIKIMORI_API_USER_AGENT)
        .set("Accept", "application/json")
        .call()
        .ok()
        .and_then(|r| r.into_reader().take(4 * 1024 * 1024).read_to_string(&mut body).ok());
    if direct.is_none() || body.trim().is_empty() {
        body = get_shikimori_json(&format!("/api/animes/{shikimori_id}/related"))
            .ok()?
            .0;
    }
    let arr: Vec<serde_json::Value> = serde_json::from_str(&body).ok()?;
    for item in arr {
        let relation = item
            .get("relation")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .trim()
            .to_lowercase();
        let relation_ru = item
            .get("relation_russian")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .trim()
            .to_lowercase();
        let is_prequel = relation == "prequel"
            || relation_ru == "предыстория"
            || relation_ru == "предыдущий сезон"
            || relation_ru == "приквел";
        if !is_prequel {
            continue;
        }
        let Some(anime) = item.get("anime") else {
            continue;
        };
        let kind = anime
            .get("kind")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .trim()
            .to_lowercase();
        if kind != "tv" {
            continue;
        }
        let id = anime
            .get("id")
            .and_then(|v| v.as_u64())
            .or_else(|| {
                anime
                    .get("id")
                    .and_then(|v| v.as_str())
                    .and_then(|s| s.parse::<u64>().ok())
            })
            .unwrap_or(0);
        if id > 0 && id != shikimori_id {
            return Some(id);
        }
    }
    None
}

/// Walks the prequel chain up to the root (1st season). Returns `(root_shikimori_id, season_number)`
/// where `season_number = 1 + number_of_prequels`.
fn resolve_shikimori_root_season(shikimori_id: u64) -> (u64, u32) {
    let mut current = shikimori_id;
    let mut depth = 0u32;
    let mut visited: HashSet<u64> = HashSet::new();
    visited.insert(current);
    while depth < 20 {
        match fetch_shikimori_tv_prequel_id(current) {
            Some(prev) if visited.insert(prev) => {
                current = prev;
                depth += 1;
            }
            _ => break,
        }
    }
    (current, 1 + depth)
}

pub fn fetch_kodik_catalog(shikimori_id: u64) -> Result<KodikCatalog, String> {
    fetch_kodik_catalog_with_titles(&shikimori_id.to_string(), None, None, None)
}

fn push_unique_kodik_variant(list: &mut Vec<String>, seen: &mut HashSet<String>, raw: &str) {
    let cleaned = clean_russian_title_for_kodik(raw);
    if cleaned.is_empty() {
        return;
    }
    let key = cleaned.to_lowercase();
    if seen.insert(key) {
        list.push(cleaned);
    }
}

fn has_cyrillic(s: &str) -> bool {
    s.chars().any(|c| ('\u{0400}'..='\u{04FF}').contains(&c))
}

pub fn fetch_kodik_catalog_with_titles(
    shikimori_id_raw: &str,
    title_orig: Option<&str>,
    title_ru: Option<&str>,
    year: Option<u32>,
) -> Result<KodikCatalog, String> {
    let clean_id = normalize_kodik_shikimori_id(shikimori_id_raw);
    let numeric_id = clean_id.parse::<u64>().unwrap_or(0);
    let clean_orig = title_orig.map(str::trim).filter(|s| !s.is_empty());
    let clean_ru = title_ru.map(str::trim).filter(|s| !s.is_empty());

    if numeric_id == 0 && clean_orig.is_none() && clean_ru.is_none() {
        return Err("Отсутствует Shikimori ID и название для поиска Kodik".to_string());
    }

    let mut target_season = clean_orig
        .and_then(extract_target_season)
        .or_else(|| clean_ru.and_then(extract_target_season));
    let mut effective_year = year;

    let api_agent = ureq::AgentBuilder::new()
        .redirects(5)
        .timeout_connect(Duration::from_secs(6))
        .timeout_read(Duration::from_secs(8))
        .user_agent(USER_AGENT)
        .build();

    let default_browser_url = if numeric_id > 0 {
        format!("https://{KODIK_PRIMARY_HOST}/find-player?shikimoriID={numeric_id}")
    } else {
        format!("https://{KODIK_PRIMARY_HOST}/")
    };

    let make_catalog = |translations: Vec<KodikTranslation>| -> KodikCatalog {
        let browser_url = translations
            .first()
            .map(|t| t.embed_url.clone())
            .unwrap_or_else(|| default_browser_url.clone());
        KodikCatalog {
            browser_url,
            translations,
        }
    };

    // 4-stage cascading Kodik API search (with_material_data=true&with_episodes=true, no strict/full_match/year):
    // Stage 1: Clean numeric shikimori_id (without `types` restriction)
    if numeric_id > 0 {
        if let Some(items) = query_kodik_api_raw(&api_agent, "shikimori_id", &clean_id) {
            if let Some(translations) = select_best_kodik_translations(
                &items,
                &clean_id,
                target_season,
                effective_year,
                false,
            ) {
                return Ok(make_catalog(translations));
            }
        }
    }

    // Collect all title variants from caller + Shikimori detail (`russian`, `name`, `english[]`, `synonyms[]`)
    let mut orig_variants: Vec<String> = Vec::new();
    let mut orig_seen: HashSet<String> = HashSet::new();
    let mut ru_variants: Vec<String> = Vec::new();
    let mut ru_seen: HashSet<String> = HashSet::new();

    if let Some(orig) = clean_orig {
        push_unique_kodik_variant(&mut orig_variants, &mut orig_seen, orig);
    }
    if let Some(ru) = clean_ru {
        push_unique_kodik_variant(&mut ru_variants, &mut ru_seen, ru);
    }

    let mut franchise_name = String::new();
    if numeric_id > 0 {
        if let Some(detail) = fetch_shikimori_detail_ua(numeric_id) {
            if effective_year.is_none() {
                effective_year = detail
                    .aired_on
                    .as_deref()
                    .and_then(|d| d.get(0..4))
                    .and_then(|y| y.parse::<u32>().ok());
            }
            if let Some(fr) = detail.franchise.as_deref() {
                franchise_name = fr.replace('_', " ").trim().to_string();
            }
            for eng in detail.english.iter().flatten() {
                push_unique_kodik_variant(&mut orig_variants, &mut orig_seen, eng);
            }
            if let Some(name) = detail.name.as_deref() {
                push_unique_kodik_variant(&mut orig_variants, &mut orig_seen, name);
            }
            for jp in detail.japanese.iter().flatten() {
                push_unique_kodik_variant(&mut orig_variants, &mut orig_seen, jp);
            }
            if let Some(ru) = detail.russian.as_deref() {
                push_unique_kodik_variant(&mut ru_variants, &mut ru_seen, ru);
            }
            for syn in detail.synonyms.iter().flatten() {
                if has_cyrillic(syn) {
                    push_unique_kodik_variant(&mut ru_variants, &mut ru_seen, syn);
                } else {
                    push_unique_kodik_variant(&mut orig_variants, &mut orig_seen, syn);
                    push_unique_kodik_variant(&mut ru_variants, &mut ru_seen, syn);
                }
            }
        }
    }

    if target_season.is_none() {
        target_season = orig_variants
            .iter()
            .find_map(|v| extract_target_season(v))
            .or_else(|| ru_variants.iter().find_map(|v| extract_target_season(v)));
    }

    // Step 2: Iterate all original / English title variants (`title_orig=<variant>`)
    for orig in &orig_variants {
        if let Some(items) = query_kodik_api_raw(&api_agent, "title_orig", orig) {
            if let Some(translations) = select_best_kodik_translations(
                &items,
                &clean_id,
                target_season,
                effective_year,
                true,
            ) {
                return Ok(make_catalog(translations));
            }
        }
    }

    // Step 2b: Iterate all Russian titles & synonyms (`title=<variant>`)
    for ru in &ru_variants {
        if let Some(items) = query_kodik_api_raw(&api_agent, "title", ru) {
            if let Some(translations) = select_best_kodik_translations(
                &items,
                &clean_id,
                target_season,
                effective_year,
                true,
            ) {
                return Ok(make_catalog(translations));
            }
        }
    }

    // Step 3: Shikimori prequel chain (`/api/animes/<id>/related`) up to the root 1st season.
    // season_number = 1 + number_of_prequels; Kodik stores later seasons inside the root's `seasons` map.
    let mut root_id = numeric_id;
    let mut chain_season: Option<u32> = None;
    if numeric_id > 0 {
        let (root, season_number) = resolve_shikimori_root_season(numeric_id);
        root_id = root;
        if root != numeric_id && season_number > 1 {
            chain_season = Some(season_number);
            target_season = Some(season_number);
            let root_str = root.to_string();
            if let Some(items) = query_kodik_api_raw(&api_agent, "shikimori_id", &root_str) {
                let with_season: Vec<&KodikApiItem> = items
                    .iter()
                    .filter(|it| {
                        !normalize_kodik_url(&it.link).is_empty()
                            && kodik_item_has_season(it, season_number)
                    })
                    .collect();
                if let Some(translations) =
                    kodik_items_to_translations(with_season, Some(season_number))
                {
                    return Ok(make_catalog(translations));
                }
            }
        }
    }

    // Step 4: Base franchise title of the root 1st season (or Shikimori `franchise`) without `strict`.
    // Best match by: material_data.shikimori_id -> season (last_season / ТВ-N / Season N / `seasons` key) -> year.
    let mut base_orig_variants: Vec<String> = Vec::new();
    let mut base_orig_seen: HashSet<String> = HashSet::new();
    let mut base_ru_variants: Vec<String> = Vec::new();
    let mut base_ru_seen: HashSet<String> = HashSet::new();

    if root_id > 0 && root_id != numeric_id {
        if let Some(root_detail) = fetch_shikimori_detail_ua(root_id) {
            let mut root_orig: Vec<String> = Vec::new();
            for eng in root_detail.english.iter().flatten() {
                root_orig.push(eng.clone());
            }
            if let Some(n) = root_detail.name.as_deref() {
                root_orig.push(n.to_string());
            }
            for o in &root_orig {
                push_unique_kodik_variant(&mut base_orig_variants, &mut base_orig_seen, o);
            }
            if let Some(ru) = root_detail.russian.as_deref() {
                push_unique_kodik_variant(&mut base_ru_variants, &mut base_ru_seen, ru);
            }
        }
    }
    if !franchise_name.is_empty() {
        push_unique_kodik_variant(&mut base_orig_variants, &mut base_orig_seen, &franchise_name);
    }
    for orig in &orig_variants {
        let base = build_base_franchise_title(orig);
        if !base.is_empty() {
            push_unique_kodik_variant(&mut base_orig_variants, &mut base_orig_seen, &base);
        }
    }
    for ru in &ru_variants {
        let base = build_base_franchise_title(ru);
        if !base.is_empty() {
            push_unique_kodik_variant(&mut base_ru_variants, &mut base_ru_seen, &base);
        }
    }

    let step4_season = chain_season.or(target_season);
    for base_orig in &base_orig_variants {
        if let Some(items) = query_kodik_api_raw(&api_agent, "title_orig", base_orig) {
            if let Some(translations) = select_best_kodik_translations(
                &items,
                &clean_id,
                step4_season,
                effective_year,
                true,
            ) {
                return Ok(make_catalog(translations));
            }
        }
    }
    for base_ru in &base_ru_variants {
        if let Some(items) = query_kodik_api_raw(&api_agent, "title", base_ru) {
            if let Some(translations) = select_best_kodik_translations(
                &items,
                &clean_id,
                step4_season,
                effective_year,
                true,
            ) {
                return Ok(make_catalog(translations));
            }
        }
    }

    if numeric_id == 0 {
        return Err("Плеер Kodik не найден".to_string());
    }

    // 4) Fallback: direct HTML probe via Kodik `find-player` mirrors
    let probe_agent = ureq::AgentBuilder::new()
        .redirects(5)
        .timeout_connect(Duration::from_secs(5))
        .timeout_read(Duration::from_secs(6))
        .user_agent(KODIK_BROWSER_UA)
        .build();

    let candidates = [
        format!("https://kodikplayer.com/find-player?shikimoriID={numeric_id}"),
        format!("https://kodik.biz/find-player?shikimoriID={numeric_id}"),
        format!("https://kodik.cc/find-player?shikimoriID={numeric_id}"),
        format!("https://kodikplayer.com/find-player?shikimori_id={numeric_id}"),
        format!("https://kodik.biz/find-player?shikimori_id={numeric_id}"),
        format!("https://kodik.cc/find-player?shikimori_id={numeric_id}"),
    ];

    let mut fallback_catalog: Option<KodikCatalog> = None;

    for url in candidates {
        let Ok((final_url, html)) = fetch_kodik_html(&probe_agent, &url) else {
            continue;
        };

        if is_kodik_blocked_html(&html) {
            continue;
        }

        let origin = origin_from_url(&final_url);
        let (translations, _) = parse_kodik_translations_html(&html, &origin);
        if !translations.is_empty() {
            return Ok(KodikCatalog {
                browser_url: normalize_kodik_url(&url),
                translations,
            });
        }

        if let Some(iframe_src) = extract_first_iframe_src(&html) {
            let safe_iframe_src = normalize_kodik_url(&iframe_src);
            if let Ok((iframe_final_url, iframe_html)) =
                fetch_kodik_html(&probe_agent, &safe_iframe_src)
            {
                if !is_kodik_blocked_html(&iframe_html) {
                    let iframe_origin = origin_from_url(&iframe_final_url);
                    let (parsed_inner, _) =
                        parse_kodik_translations_html(&iframe_html, &iframe_origin);
                    if !parsed_inner.is_empty() {
                        return Ok(KodikCatalog {
                            browser_url: normalize_kodik_url(&url),
                            translations: parsed_inner,
                        });
                    }
                    let safe_embed = normalize_kodik_url(&iframe_final_url);
                    let u_low = safe_embed.to_lowercase();
                    let is_media_url = u_low.contains("/serial/")
                        || u_low.contains("/video/")
                        || u_low.contains("/seria/")
                        || u_low.contains("/uv/");
                    if fallback_catalog.is_none()
                        && is_media_url
                        && has_kodik_player_content(&iframe_html)
                    {
                        fallback_catalog = Some(KodikCatalog {
                            browser_url: normalize_kodik_url(&url),
                            translations: vec![KodikTranslation {
                                title: "Kodik (Все озвучки)".to_string(),
                                embed_url: safe_embed,
                                episodes_count: 0,
                                is_subtitles: false,
                                is_movie: false,
                                is_fallback_find_player: true,
                            }],
                        });
                    }
                }
            }
            continue;
        }

        let safe_final = normalize_kodik_url(&final_url);
        let final_low = safe_final.to_lowercase();
        let redirected_media = final_low.contains("/serial/") || final_low.contains("/video/");
        if fallback_catalog.is_none() && redirected_media && has_kodik_player_content(&html) {
            fallback_catalog = Some(KodikCatalog {
                browser_url: normalize_kodik_url(&url),
                translations: vec![KodikTranslation {
                    title: "Kodik (Все озвучки)".to_string(),
                    embed_url: safe_final,
                    episodes_count: 0,
                    is_subtitles: false,
                    is_movie: false,
                    is_fallback_find_player: true,
                }],
            });
        }
    }

    Ok(fallback_catalog.unwrap_or_else(|| default_kodik_catalog(numeric_id)))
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
}

#[derive(Deserialize)]
struct GitHubReleaseResp {
    #[serde(default)]
    tag_name: String,
    #[serde(default)]
    html_url: String,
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

pub fn check_github_update(
    owner: &str,
    repo: &str,
    current_version: &str,
    asset_ext: &str,
) -> Option<ReleaseUpdate> {
    let url = format!("https://api.github.com/repos/{owner}/{repo}/releases/latest");
    let resp = agent()
        .get(&url)
        .set("Accept", "application/vnd.github+json")
        .call()
        .ok()?;
    let mut body = String::new();
    resp.into_reader()
        .take(512 * 1024)
        .read_to_string(&mut body)
        .ok()?;
    let parsed: GitHubReleaseResp = serde_json::from_str(&body).ok()?;
    if parsed.tag_name.trim().is_empty() || !is_newer_version(&parsed.tag_name, current_version) {
        return None;
    }

    let ext_lower = asset_ext.to_lowercase();
    let asset_url = parsed
        .assets
        .into_iter()
        .find(|a| {
            a.name.to_lowercase().ends_with(&ext_lower) && !a.browser_download_url.is_empty()
        })
        .map(|a| a.browser_download_url);

    let download_url = asset_url.unwrap_or_else(|| {
        if !parsed.html_url.trim().is_empty() {
            parsed.html_url
        } else {
            format!("https://github.com/{owner}/{repo}/releases/latest")
        }
    });

    Some(ReleaseUpdate {
        tag_name: parsed.tag_name,
        download_url,
    })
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

pub fn download_image_cached(
    url: &str,
    shikimori_id: Option<u64>,
    is_thumb: bool,
    force_network: bool,
) -> Result<ColorImage, String> {
    download_image_with_fallback(url, shikimori_id, is_thumb, force_network, None, None, None, None)
}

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
        assert_eq!(trs[0].embed_url, "https://kodikplayer.com/serial/111/aaa111/720p");
        assert_eq!(trs[0].episodes_count, 12);
        assert!(!trs[0].is_subtitles);
        assert!(!trs[0].is_movie);
        assert_eq!(trs[1].title, "Crunchyroll (Субтитры)");
        assert!(trs[1].is_subtitles);

        let serialized = serde_json::to_value(&trs[0]).unwrap();
        assert!(serialized.get("embedUrl").is_some());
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
        assert_eq!(mtrs[0].embed_url, "https://kodik.biz/video/333/ccc333/720p");
        assert!(mtrs[0].is_movie);
        assert_eq!(mtrs[0].episodes_count, 1);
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
            "https://kodikplayer.com/find-player?shikimoriID=51716"
        );
        assert_eq!(cat.translations.len(), 1);
        assert_eq!(cat.translations[0].title, "Kodik (Все озвучки)");
        assert_eq!(
            cat.translations[0].embed_url,
            "https://kodikplayer.com/find-player?shikimoriID=51716"
        );
        assert!(cat.translations[0].is_fallback_find_player);
        assert_eq!(
            super::normalize_kodik_url("https://kodik.online/serial/123/abc/720p"),
            "https://kodikplayer.com/serial/123/abc/720p"
        );
        assert_eq!(
            super::rewrite_kodik_host("https://kodik.info/serial/123/abc/720p", "kodik.biz"),
            "https://kodik.biz/serial/123/abc/720p"
        );
    }
}
