use std::collections::HashSet;
use std::io::Read;
use std::thread;
use std::time::Duration;

use eframe::egui::ColorImage;
use serde::{Deserialize, Serialize};

use crate::models::{
    normalize_shikimori_url_with_base, AnimeEpisode, AnimeName, AnimeRelease, AnimeSource,
    Poster, ReleaseType, ShikimoriAnime, ShikimoriImage, WatchedEntry, BASE_URL,
    SHIKIMORI_BASE_URL, SHIKIMORI_FALLBACK_URL,
};

const USER_AGENT: &str = "LainyAnimeTracker/1.5.0";
const KODIK_BROWSER_UA: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

#[derive(Debug, Clone)]
pub struct FetchedMetadata {
    pub shikimori_id: Option<u64>,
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
        .timeout_connect(Duration::from_secs(6))
        .timeout_read(Duration::from_secs(12))
        .user_agent(USER_AGENT)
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

fn get_json_text_strict_200(url: &str) -> Result<String, String> {
    let resp = agent()
        .get(url)
        .set("User-Agent", USER_AGENT)
        .set("Accept", "application/json")
        .call()
        .map_err(|e| format!("Ошибка сети: {e}"))?;

    if resp.status() != 200 {
        return Err(format!("HTTP {}", resp.status()));
    }

    let mut body = String::new();
    resp.into_reader()
        .take(4 * 1024 * 1024)
        .read_to_string(&mut body)
        .map_err(|e| format!("Ошибка чтения ответа: {e}"))?;
    Ok(body)
}

fn get_shikimori_json(path_and_query: &str) -> Result<(String, String), String> {
    let primary_url = format!("{SHIKIMORI_BASE_URL}{path_and_query}");
    match get_json_text_strict_200(&primary_url) {
        Ok(body) => Ok((body, SHIKIMORI_BASE_URL.to_string())),
        Err(first_err) => {
            let fallback_url = format!("{SHIKIMORI_FALLBACK_URL}{path_and_query}");
            match get_json_text_strict_200(&fallback_url) {
                Ok(body) => Ok((body, SHIKIMORI_FALLBACK_URL.to_string())),
                Err(_) => Err(first_err),
            }
        }
    }
}

fn search_aniliberty(encoded_query: &str) -> Result<Vec<AnimeRelease>, String> {
    let url = format!("{BASE_URL}/api/v1/app/search/releases?query={encoded_query}");
    let body = get_json_text(&url)?;
    let mut items = serde_json::from_str::<Vec<AnimeRelease>>(&body)
        .map_err(|e| format!("Ошибка разбора JSON AniLiberty: {e}"))?;
    items.truncate(15);
    Ok(items)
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

pub fn search_releases(query: &str) -> Result<Vec<AnimeRelease>, String> {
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
        (Ok(al), Ok(sh)) => Ok(merge_and_rank_results(trimmed, al, sh)),
        (Ok(al), Err(_)) => Ok(merge_and_rank_results(trimmed, al, Vec::new())),
        (Err(_), Ok(sh)) => Ok(merge_and_rank_results(trimmed, Vec::new(), sh)),
        (Err(e1), Err(_)) => Err(e1),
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

pub fn score_title_match(query: &str, candidate: &str) -> u32 {
    let q = normalize_title_for_match(query);
    let c = normalize_title_for_match(candidate);
    if q.is_empty() || c.is_empty() {
        return 0;
    }
    if c == q {
        return 1000;
    }

    let q_tokens: HashSet<&str> = q.split_whitespace().collect();
    let c_tokens: HashSet<&str> = c.split_whitespace().collect();
    if q_tokens.is_empty() || c_tokens.is_empty() {
        return 0;
    }

    let q_chars = q.chars().count();
    let c_chars = c.chars().count();
    if c.starts_with(&format!("{q} ")) {
        return 850 - c_chars.saturating_sub(q_chars).min(150) as u32;
    }
    if q.starts_with(&format!("{c} ")) && c_tokens.len() * 2 >= q_tokens.len() {
        return 800 - q_chars.saturating_sub(c_chars).min(150) as u32;
    }

    let common = q_tokens.intersection(&c_tokens).count();
    if common == 0 {
        return 0;
    }
    let union = q_tokens.union(&c_tokens).count();
    let jaccard = common as f64 / union as f64;
    let coverage = common as f64 / q_tokens.len() as f64;
    if jaccard >= 0.5 || (coverage >= 0.75 && common >= 2) {
        300 + (jaccard * 400.0) as u32 + (coverage * 100.0) as u32
    } else {
        0
    }
}

fn best_score_for_candidate(query: &str, russian: Option<&str>, english: Option<&str>) -> u32 {
    let s1 = russian.map(|r| score_title_match(query, r)).unwrap_or(0);
    let s2 = english.map(|e| score_title_match(query, e)).unwrap_or(0);
    s1.max(s2)
}

fn query_shikimori_and_pick_best(search_query: &str, score_against: &str) -> Option<u64> {
    let encoded = percent_encode(search_query);
    let (body, _) = get_shikimori_json(&format!("/api/animes?search={encoded}&limit=5")).ok()?;
    let items = serde_json::from_str::<Vec<ShikimoriAnime>>(&body).ok()?;
    let mut best: Option<(u64, u32)> = None;
    for s in items {
        if s.id == 0 {
            continue;
        }
        let russian = s.russian.as_deref().map(str::trim).filter(|v| !v.is_empty());
        let score = best_score_for_candidate(score_against, russian, Some(&s.name));
        if score >= 450 && best.map(|(_, b)| score > b).unwrap_or(true) {
            best = Some((s.id, score));
        }
    }
    best.map(|(id, _)| id)
}

fn find_shikimori_id_by_query(query: &str) -> Option<u64> {
    let trimmed = query.trim();
    if trimmed.is_empty() {
        return None;
    }
    if let Some(id) = query_shikimori_and_pick_best(trimmed, trimmed) {
        return Some(id);
    }
    let cleaned = normalize_title_for_match(trimmed);
    if !cleaned.is_empty() && cleaned != trimmed {
        return query_shikimori_and_pick_best(&cleaned, trimmed);
    }
    None
}

fn find_best_aniliberty_match(title: &str, english_title: Option<&str>) -> Option<AnimeRelease> {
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
                let score = best_score_for_candidate(
                    trimmed,
                    Some(&item.name.main),
                    item.name.english.as_deref(),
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
        let poster = img
            .original
            .as_deref()
            .or(img.preview.as_deref())
            .map(|p| normalize_shikimori_url_with_base(p, &base));
        let thumb = img
            .preview
            .as_deref()
            .or(img.x96.as_deref())
            .or(img.original.as_deref())
            .map(|p| normalize_shikimori_url_with_base(p, &base));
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

    Ok(FetchedMetadata {
        shikimori_id: Some(id),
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
) -> Result<FetchedMetadata, String> {
    let franchise_base = crate::storage::extract_franchise_name(title);
    let franchise_alt = (!franchise_base.is_empty()
        && !franchise_base.eq_ignore_ascii_case(title.trim()))
    .then_some(franchise_base.as_str());

    let target_sh_id = existing_shikimori_id
        .filter(|&v| v > 0)
        .or_else(|| {
            if source == AnimeSource::Shikimori && id > 0 {
                Some(id)
            } else {
                None
            }
        })
        .or_else(|| find_shikimori_id_by_query(title))
        .or_else(|| english_title.and_then(find_shikimori_id_by_query))
        .or_else(|| franchise_alt.and_then(find_shikimori_id_by_query));

    if let Some(sh_id) = target_sh_id {
        if let Ok(meta) = fetch_shikimori_details(sh_id) {
            return Ok(meta);
        }
    }

    if let Some(best) = find_best_aniliberty_match(title, english_title) {
        return Ok(FetchedMetadata {
            shikimori_id: None,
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
        find_best_aniliberty_match(title, english_title)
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
    if lower.contains("error code:")
        || lower.contains("видео недоступно")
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
    let origin = host_origin.trim_end_matches('/');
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

    let (block_opt, default_is_movie) =
        if let Some(b) = extract_select_block(html, "serial-translations-box") {
            (Some(b), false)
        } else if let Some(b) = extract_select_block(html, "movie-translations-box") {
            (Some(b), true)
        } else {
            (None, false)
        };

    let mut translations = Vec::new();
    let mut seen_keys = HashSet::new();

    if let Some(block) = block_opt {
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
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty());
            let media_hash = extract_attr(tag, "data-media-hash")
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
    let pos = lower.find("<iframe")?;
    let end = html[pos..].find('>')?;
    let tag = &html[pos..pos + end + 1];
    let src = extract_attr(tag, "src")?.trim().to_string();
    if src.is_empty() {
        return None;
    }
    if src.starts_with("//") {
        Some(format!("https:{src}"))
    } else if src.starts_with("http://") || src.starts_with("https://") {
        Some(src)
    } else {
        None
    }
}

fn origin_from_url(url: &str) -> String {
    if let Some(scheme_end) = url.find("://") {
        let rest = &url[scheme_end + 3..];
        let host_end = rest.find('/').unwrap_or(rest.len());
        return url[..scheme_end + 3 + host_end].to_string();
    }
    "https://kodik.info".to_string()
}

fn fetch_kodik_html(agent: &ureq::Agent, url: &str) -> Result<(String, String), String> {
    let resp = agent
        .get(url)
        .set("Referer", "https://shikimori.one/")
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

pub fn fetch_kodik_catalog(shikimori_id: u64) -> Result<KodikCatalog, String> {
    let probe_agent = ureq::AgentBuilder::new()
        .redirects(5)
        .timeout_connect(Duration::from_secs(4))
        .timeout_read(Duration::from_secs(5))
        .user_agent(KODIK_BROWSER_UA)
        .build();

    let candidates = [
        format!("https://kodik.info/find-player?shikimoriID={shikimori_id}"),
        format!("https://kodik.biz/find-player?shikimoriID={shikimori_id}"),
        format!("https://kodikplayer.com/find-player?shikimoriID={shikimori_id}"),
        format!("https://aniqit.com/find-player?shikimoriID={shikimori_id}"),
        format!("https://kodik.cc/find-player?shikimoriID={shikimori_id}"),
    ];

    for url in candidates {
        let Ok((final_url, html)) = fetch_kodik_html(&probe_agent, &url) else {
            continue;
        };

        let origin = origin_from_url(&final_url);
        let (mut translations, _) = parse_kodik_translations_html(&html, &origin);

        if translations.is_empty() {
            if let Some(iframe_src) = extract_first_iframe_src(&html) {
                if let Ok((iframe_final_url, iframe_html)) = fetch_kodik_html(&probe_agent, &iframe_src) {
                    if is_kodik_blocked_html(&iframe_html) {
                        continue;
                    }
                    let iframe_origin = origin_from_url(&iframe_final_url);
                    let (parsed_inner, _) = parse_kodik_translations_html(&iframe_html, &iframe_origin);
                    translations = parsed_inner;
                    if translations.is_empty() {
                        translations.push(KodikTranslation {
                            title: "Kodik (Все озвучки)".to_string(),
                            embed_url: iframe_final_url,
                            episodes_count: 0,
                            is_subtitles: false,
                            is_movie: false,
                            is_fallback_find_player: true,
                        });
                    }
                    return Ok(KodikCatalog {
                        browser_url: url,
                        translations,
                    });
                }
            }
        }

        if is_kodik_blocked_html(&html) {
            continue;
        }

        if translations.is_empty() {
            translations.push(KodikTranslation {
                title: "Kodik (Все озвучки)".to_string(),
                embed_url: url.clone(),
                episodes_count: 0,
                is_subtitles: false,
                is_movie: false,
                is_fallback_find_player: true,
            });
        }

        return Ok(KodikCatalog {
            browser_url: url,
            translations,
        });
    }

    Err("Плеер Kodik недоступен в вашей сети или заблокирован в регионе".to_string())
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
    for host in [
        "shikimori.one/animes/",
        "shikimori.me/animes/",
        "shikimori.io/animes/",
    ] {
        if let Some(pos) = lower.find(host) {
            let after = &trimmed[pos + host.len()..];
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
            let poster = detail.image.map(|img| Poster {
                src: img
                    .original
                    .as_deref()
                    .map(|p| normalize_shikimori_url_with_base(p, &base)),
                preview: img
                    .preview
                    .as_deref()
                    .or(img.original.as_deref())
                    .map(|p| normalize_shikimori_url_with_base(p, &base)),
                thumbnail: img
                    .preview
                    .as_deref()
                    .or(img.x96.as_deref())
                    .or(img.original.as_deref())
                    .map(|p| normalize_shikimori_url_with_base(p, &base)),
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
            let items = search_aniliberty(&percent_encode(&query))?;
            items
                .into_iter()
                .next()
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
        .or_else(|| find_shikimori_id_by_query(&entry.title))
        .or_else(|| {
            entry
                .english_title
                .as_deref()
                .and_then(find_shikimori_id_by_query)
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

pub fn download_image(url: &str) -> Result<ColorImage, String> {
    let mut candidates = vec![url.to_string()];
    if url.contains("shikimori.one") {
        candidates.push(
            url.replace("https://shikimori.one/", "https://shikimori.io/")
                .replace("http://shikimori.one/", "https://shikimori.io/"),
        );
    } else if url.contains("shikimori.io") {
        candidates.push(
            url.replace("https://shikimori.io/", "https://shikimori.one/")
                .replace("http://shikimori.io/", "https://shikimori.one/"),
        );
    }

    let mut last_err = String::from("Ошибка загрузки постера");
    for candidate in candidates {
        match agent().get(&candidate).call() {
            Ok(resp) => {
                let mut bytes = Vec::with_capacity(64 * 1024);
                if let Err(e) = resp.into_reader().take(8 * 1024 * 1024).read_to_end(&mut bytes) {
                    last_err = format!("Ошибка чтения изображения: {e}");
                    continue;
                }
                match image::load_from_memory(&bytes) {
                    Ok(dyn_img) => {
                        let rgba = dyn_img.to_rgba8();
                        let size = [rgba.width() as usize, rgba.height() as usize];
                        return Ok(ColorImage::from_rgba_unmultiplied(size, rgba.as_raw()));
                    }
                    Err(e) => {
                        last_err = format!("Ошибка декодирования изображения: {e}");
                    }
                }
            }
            Err(e) => {
                last_err = format!("Ошибка загрузки постера: {e}");
            }
        }
    }
    Err(last_err)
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
    }

    #[test]
    fn parses_direct_urls_and_ids() {
        assert_eq!(
            parse_direct_lookup("https://shikimori.one/animes/52991-sousou-no-frieren"),
            Some(DirectLookup::ShikimoriId(52991))
        );
        assert_eq!(
            parse_direct_lookup("https://shikimori.one/animes/z52991-frieren"),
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
        assert_eq!(trs[0].embed_url, "https://kodik.info/serial/111/aaa111/720p");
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
        let valid = format!(
            "<html><body><div class=\"serial-translations-box\"><select><option data-media-id=\"1\" data-media-hash=\"a\">Test</option></select></div>{}</body></html>",
            "x".repeat(2100)
        );
        assert!(!super::is_kodik_blocked_html(&valid));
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
}
