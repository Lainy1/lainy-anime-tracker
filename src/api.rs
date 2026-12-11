use std::collections::HashSet;
use std::io::Read;
use std::thread;
use std::time::Duration;

use eframe::egui::ColorImage;
use serde::Deserialize;

use crate::models::{AnimeRelease, AnimeSource, ShikimoriAnime, BASE_URL, SHIKIMORI_BASE_URL};

const USER_AGENT: &str = "aniliberty-tracker/1.0";

#[derive(Deserialize)]
struct ShikimoriDetail {
    #[serde(default)]
    description: Option<String>,
    #[serde(default)]
    description_html: Option<String>,
}

fn agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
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

fn search_aniliberty(encoded_query: &str) -> Result<Vec<AnimeRelease>, String> {
    let url = format!("{BASE_URL}/api/v1/app/search/releases?query={encoded_query}");
    let body = get_json_text(&url)?;
    let mut items = serde_json::from_str::<Vec<AnimeRelease>>(&body)
        .map_err(|e| format!("Ошибка разбора JSON AniLiberty: {e}"))?;
    items.truncate(10);
    Ok(items)
}

fn search_shikimori(encoded_query: &str) -> Result<Vec<AnimeRelease>, String> {
    let url = format!("{SHIKIMORI_BASE_URL}/api/animes?search={encoded_query}&limit=12");
    let body = get_json_text(&url)?;
    let items = serde_json::from_str::<Vec<ShikimoriAnime>>(&body)
        .map_err(|e| format!("Ошибка разбора ответа Shikimori: {e}"))?;
    Ok(items.into_iter().map(AnimeRelease::from).collect())
}

pub fn merge_and_rank_results(
    query: &str,
    aniliberty_items: Vec<AnimeRelease>,
    shikimori_items: Vec<AnimeRelease>,
) -> Vec<AnimeRelease> {
    let mut seen_titles = HashSet::new();
    let mut merged = Vec::with_capacity(aniliberty_items.len() + shikimori_items.len());

    for item in aniliberty_items {
        seen_titles.insert(item.display_title().trim().to_lowercase());
        merged.push(item);
    }

    for item in shikimori_items {
        let key = item.display_title().trim().to_lowercase();
        if seen_titles.insert(key) {
            merged.push(item);
        }
    }

    let q_lower = query.trim().to_lowercase();
    if !q_lower.is_empty() {
        merged.sort_by_key(|item| {
            let main_lower = item.display_title().trim().to_lowercase();
            let eng_lower = item
                .name
                .english
                .as_deref()
                .map(|s| s.trim().to_lowercase())
                .unwrap_or_default();

            let match_tier = if main_lower.starts_with(&q_lower) || eng_lower.starts_with(&q_lower)
            {
                0
            } else if main_lower.contains(&q_lower) || eng_lower.contains(&q_lower) {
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

pub fn fetch_shikimori_description(id: u64) -> Result<Option<String>, String> {
    let url = format!("{SHIKIMORI_BASE_URL}/api/animes/{id}");
    let body = get_json_text(&url)?;
    let detail = serde_json::from_str::<ShikimoriDetail>(&body)
        .map_err(|e| format!("Ошибка разбора описания Shikimori: {e}"))?;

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

    Ok(raw.map(clean_markup).filter(|s| !s.trim().is_empty()))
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

pub fn download_image(url: &str) -> Result<ColorImage, String> {
    let resp = agent()
        .get(url)
        .call()
        .map_err(|e| format!("Ошибка загрузки постера: {e}"))?;

    let mut bytes = Vec::with_capacity(64 * 1024);
    resp.into_reader()
        .take(8 * 1024 * 1024)
        .read_to_end(&mut bytes)
        .map_err(|e| format!("Ошибка чтения изображения: {e}"))?;

    let dyn_img = image::load_from_memory(&bytes)
        .map_err(|e| format!("Ошибка декодирования изображения: {e}"))?;
    let rgba = dyn_img.to_rgba8();
    let size = [rgba.width() as usize, rgba.height() as usize];
    Ok(ColorImage::from_rgba_unmultiplied(size, rgba.as_raw()))
}

#[cfg(test)]
mod tests {
    use super::merge_and_rank_results;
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
}
