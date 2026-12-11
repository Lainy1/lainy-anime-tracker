use std::fs;
use std::path::PathBuf;

use serde::Deserialize;

/// Вставьте сюда ваши реальные значения из Firebase Console перед финальной сборкой,
/// либо положите файл `firebase.json` рядом с `.exe` или в `%APPDATA%\Lainy Anime Tracker\`.
pub const API_KEY: &str = "AIzaSyBuX_K2VQi4h9nzjBPWs6i9SML9x3QrExk";
pub const PROJECT_ID: &str = "aniliberty-2d81a";

#[derive(Debug, Clone, Deserialize)]
struct ExternalFirebaseConfig {
    #[serde(default)]
    api_key: String,
    #[serde(default)]
    project_id: String,
}

#[derive(Debug, Clone)]
pub struct FirebaseConfig {
    pub api_key: String,
    pub project_id: String,
}

impl FirebaseConfig {
    pub fn load(app_data_dir: &std::path::Path) -> Self {
        let mut cfg = Self {
            api_key: API_KEY.to_string(),
            project_id: PROJECT_ID.to_string(),
        };

        let mut candidates = Vec::new();
        if let Ok(exe_path) = std::env::current_exe() {
            if let Some(parent) = exe_path.parent() {
                candidates.push(parent.join("firebase.json"));
            }
        }
        candidates.push(app_data_dir.join("firebase.json"));

        for path in candidates {
            if let Ok(raw) = fs::read_to_string(&path) {
                if let Ok(ext) = serde_json::from_str::<ExternalFirebaseConfig>(&raw) {
                    if !ext.api_key.trim().is_empty() {
                        cfg.api_key = ext.api_key.trim().to_string();
                    }
                    if !ext.project_id.trim().is_empty() {
                        cfg.project_id = ext.project_id.trim().to_string();
                    }
                    break;
                }
            }
        }

        cfg
    }

    pub fn is_configured(&self) -> bool {
        !self.api_key.trim().is_empty()
            && !self.project_id.trim().is_empty()
            && self.api_key != "YOUR_FIREBASE_API_KEY"
            && self.project_id != "YOUR_FIREBASE_PROJECT_ID"
    }
}

pub fn config_path_hint(app_data_dir: &std::path::Path) -> PathBuf {
    app_data_dir.join("firebase.json")
}
