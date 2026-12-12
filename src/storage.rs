use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use crate::models::{AnimeSource, WatchedEntry};

const WATCHED_CACHE_JSON: &str = "watched_cache.json";
const LEGACY_TXT: &str = "watched_anime.txt";
const LEGACY_META_JSON: &str = "watched_anime_meta.json";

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
            return entries;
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
                id: 0,
                source: AnimeSource::AniLiberty,
                title,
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
            });
        }
    }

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
}

fn format_utc_datetime() -> String {
    let secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);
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

    format!("{year:04}-{m:02}-{d:02} {hour:02}:{minute:02} UTC")
}

pub fn export_watched_txt(path: &Path, entries: &[WatchedEntry]) -> Result<(), String> {
    let groups = group_watched(entries);
    let mut out = String::new();
    out.push_str("Список просмотренных аниме (Lainy Anime Tracker)\r\n");
    out.push_str(&format!("Дата выгрузки: {}\r\n", format_utc_datetime()));
    out.push_str(&format!(
        "Всего категорий: {} (тайтлов: {})\r\n\r\n",
        groups.len(),
        entries.len()
    ));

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

    fs::write(path, out.as_bytes()).map_err(|e| format!("Не удалось записать файл: {e}"))
}

pub fn normalize_title_key(title: &str) -> String {
    title
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .to_lowercase()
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
        || lower == "дата"
        || lower.starts_with("дата ")
        || lower.starts_with("дата:")
        || lower.starts_with("дата\t")
        || lower.starts_with("всего категорий")
        || lower.starts_with("всего тайтлов")
        || lower.starts_with("всего аниме")
        || lower.starts_with("экспортировано")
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

pub fn parse_watched_txt(content: &str) -> Vec<String> {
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

    let mut titles = Vec::new();
    for (i, &(indent, trimmed)) in meaningful.iter().enumerate() {
        let cleaned = clean_title_prefixes(trimmed);
        if cleaned.is_empty() {
            continue;
        }
        let has_indented_children = meaningful
            .get(i + 1)
            .is_some_and(|&(next_indent, _)| next_indent > indent);
        if ends_with_count_parens(&cleaned) && has_indented_children {
            continue;
        }
        titles.push(cleaned);
    }
    titles
}

pub fn import_watched_txt(path: &Path, existing: &mut Vec<WatchedEntry>) -> Result<usize, String> {
    let content =
        fs::read_to_string(path).map_err(|e| format!("Не удалось прочитать файл: {e}"))?;
    let parsed_titles = parse_watched_txt(&content);

    let mut seen: HashSet<String> = existing
        .iter()
        .map(|e| normalize_title_key(&e.title))
        .collect();

    let mut added = 0usize;
    for title in parsed_titles {
        let key = normalize_title_key(&title);
        if key.is_empty() || !seen.insert(key) {
            continue;
        }
        existing.push(WatchedEntry {
            id: 0,
            source: AnimeSource::AniLiberty,
            title,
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
        });
        added += 1;
    }

    Ok(added)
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

pub fn group_watched(entries: &[WatchedEntry]) -> Vec<WatchedGroup> {
    // First pass: collect canonical base keys from all entries
    let extracted: Vec<String> = entries
        .iter()
        .map(|e| extract_franchise_name(&e.title))
        .collect();
    let known_keys: HashSet<String> = extracted.iter().map(|b| b.to_lowercase()).collect();

    let mut groups: Vec<WatchedGroup> = Vec::new();
    let mut index_by_key: HashMap<String, usize> = HashMap::new();

    for (idx, entry) in entries.iter().enumerate() {
        let mut base = extracted[idx].clone();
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
            groups[g_idx].items.push((idx, entry.clone()));
        } else {
            index_by_key.insert(key.clone(), groups.len());
            groups.push(WatchedGroup {
                key,
                title: base,
                items: vec![(idx, entry.clone())],
            });
        }
    }

    groups
}

#[cfg(test)]
mod tests {
    use super::{extract_franchise_name, group_watched, parse_numbered_line};
    use crate::models::{AnimeSource, WatchedEntry};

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
            id: 0,
            source: AnimeSource::AniLiberty,
            title: title.to_string(),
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
            source: AnimeSource::AniLiberty,
            title: "Стальной алхимик".to_string(),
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
    }
}
