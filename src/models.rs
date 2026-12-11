use serde::{Deserialize, Serialize};

pub const BASE_URL: &str = "https://aniliberty.top";
pub const SHIKIMORI_BASE_URL: &str = "https://shikimori.io";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize, Serialize, Default)]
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
}

impl AnimeRelease {
    pub fn display_title(&self) -> &str {
        if !self.name.main.trim().is_empty() {
            &self.name.main
        } else if let Some(eng) = &self.name.english {
            if !eng.trim().is_empty() {
                return eng;
            }
            "Без названия"
        } else {
            "Без названия"
        }
    }

    pub fn type_label(&self) -> Option<&str> {
        self.release_type
            .as_ref()
            .and_then(|t| t.description.as_deref().or(t.value.as_deref()))
            .filter(|s| !s.trim().is_empty())
    }

    pub fn poster_full_url(&self) -> Option<String> {
        let p = self.poster.as_ref()?;
        let path = p
            .preview
            .as_deref()
            .or(p.src.as_deref())
            .or(p.thumbnail.as_deref())?;
        Some(normalize_url(path))
    }

    pub fn poster_thumb_url(&self) -> Option<String> {
        let p = self.poster.as_ref()?;
        let path = p
            .thumbnail
            .as_deref()
            .or(p.preview.as_deref())
            .or(p.src.as_deref())?;
        Some(normalize_url(path))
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
    pub id: u64,
    #[serde(default)]
    pub source: AnimeSource,
    pub title: String,
    pub english_title: Option<String>,
    pub year: Option<u32>,
    pub release_type: Option<String>,
    pub episodes_total: Option<u32>,
    pub age_rating: Option<String>,
    pub description: Option<String>,
    pub poster_url: Option<String>,
    pub thumb_url: Option<String>,
}

impl From<&AnimeRelease> for WatchedEntry {
    fn from(r: &AnimeRelease) -> Self {
        Self {
            id: r.id,
            source: r.source,
            title: r.display_title().to_string(),
            english_title: r.name.english.clone(),
            year: r.year,
            release_type: r.type_label().map(str::to_string),
            episodes_total: r.episodes_total,
            age_rating: r.age_rating.as_ref().and_then(|a| a.label.clone()),
            description: r.description.clone(),
            poster_url: r.poster_full_url(),
            thumb_url: r.poster_thumb_url(),
        }
    }
}

impl From<&WatchedEntry> for AnimeRelease {
    fn from(w: &WatchedEntry) -> Self {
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
            episodes_total: w.episodes_total,
            age_rating: w.age_rating.as_ref().map(|l| AgeRating {
                label: Some(l.clone()),
            }),
            description: w.description.clone(),
            poster: if w.poster_url.is_some() || w.thumb_url.is_some() {
                Some(Poster {
                    src: w.poster_url.clone(),
                    preview: w.poster_url.clone(),
                    thumbnail: w.thumb_url.clone(),
                })
            } else {
                None
            },
        }
    }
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

#[derive(Debug, Clone, Deserialize)]
pub struct ShikimoriAnime {
    pub id: u64,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub russian: Option<String>,
    #[serde(default)]
    pub image: Option<ShikimoriImage>,
    #[serde(default)]
    pub kind: Option<String>,
    #[serde(default)]
    pub aired_on: Option<String>,
    #[serde(default)]
    pub episodes: Option<u32>,
}

fn normalize_shikimori_url(path: &str) -> String {
    if path.starts_with("http://") || path.starts_with("https://") {
        path.to_string()
    } else if path.starts_with('/') {
        format!("{SHIKIMORI_BASE_URL}{path}")
    } else {
        format!("{SHIKIMORI_BASE_URL}/{path}")
    }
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

impl From<ShikimoriAnime> for AnimeRelease {
    fn from(s: ShikimoriAnime) -> Self {
        let main = s
            .russian
            .as_deref()
            .map(str::trim)
            .filter(|v| !v.is_empty())
            .map(str::to_string)
            .unwrap_or_else(|| s.name.clone());

        let year = s
            .aired_on
            .as_deref()
            .and_then(|d| d.get(0..4))
            .and_then(|y| y.parse::<u32>().ok());

        let kind_label = s
            .kind
            .as_deref()
            .map(map_shikimori_kind)
            .filter(|k| !k.is_empty())
            .map(str::to_string);

        let poster = s.image.map(|img| Poster {
            src: img.original.as_deref().map(normalize_shikimori_url),
            preview: img
                .preview
                .as_deref()
                .or(img.original.as_deref())
                .map(normalize_shikimori_url),
            thumbnail: img
                .preview
                .as_deref()
                .or(img.x96.as_deref())
                .map(normalize_shikimori_url),
        });

        Self {
            id: s.id,
            source: AnimeSource::Shikimori,
            name: AnimeName {
                main,
                english: if s.name.is_empty() {
                    None
                } else {
                    Some(s.name)
                },
                alternative: None,
            },
            release_type: kind_label.map(|k| ReleaseType {
                value: Some(k.clone()),
                description: Some(k),
            }),
            year,
            episodes_total: s.episodes.filter(|&e| e > 0),
            age_rating: None,
            description: None,
            poster,
        }
    }
}
