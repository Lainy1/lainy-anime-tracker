# Карта монорепозитория Lainy Anime Tracker

## ПК-клиент (Windows / Rust)
- `Cargo.toml` — конфигурация Rust-проекта, зависимости и метаданные сборки `.exe`.
- `src/main.rs` — точка входа ПК-приложения, инициализация окна и основной логики трекера.
*(Агент: дополни актуальными модулями из `src/` или папки ПК-клиента при первом сканировании)*

## Android-приложение (`mobile/`)
- `mobile/app/build.gradle.kts` — зависимости Android-модуля, версии SDK и параметры сборки `.apk`.
- `mobile/app/src/main/AndroidManifest.xml` — разрешения приложения (интернет), конфигурация `supportsPictureInPicture` и ориентации экрана.
- `mobile/app/src/main/java/.../MainActivity.kt` — главный экран с WebView плеера Kodik, логика масштабирования `fitKodikViewport`, автопереключение серий и режим Picture-in-Picture (PiP).
*(Агент: уточни полный пакет `java/...` и добавь остальные Kotlin-файлы из `mobile/app/src/main/`)*

## Веб-сайт и документация (менять только при релизе)
- `README.md` — публичное описание проекта и ссылки на скачивание актуальных версий на GitHub.
- `index.html` (или папка лендинга) — публичный сайт проекта на GitHub Pages.