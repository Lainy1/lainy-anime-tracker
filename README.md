<div align="center">
  <img src="docs/assets/icon.png" alt="Lainy Anime Tracker" width="110" />
  <h1>Lainy Anime Tracker</h1>
  <p><strong>Кроссплатформенный центр просмотра и учёта аниме для Windows и Android с встроенным онлайн-плеером, запоминанием таймкода и автосинхронизацией прогресса</strong></p>

  <p>
    <img src="https://img.shields.io/badge/Windows-Rust%20%2F%20eframe-00E5FF?style=for-the-badge&logo=windows" alt="Windows" />
    <img src="https://img.shields.io/badge/Android-Kotlin-D500F9?style=for-the-badge&logo=android" alt="Android" />
    <img src="https://img.shields.io/badge/Sync-Firebase%20Firestore-FF007F?style=for-the-badge&logo=firebase" alt="Firebase" />
    <img src="https://img.shields.io/badge/Release-v1.3.0-00E5FF?style=for-the-badge" alt="Version v1.3.0" />
  </p>

  <p>
    <a href="https://Lainy1.github.io/lainy-anime-tracker/"><strong>🌐 Скачать с сайта (GitHub Pages)</strong></a> •
    <a href="https://github.com/Lainy1/lainy-anime-tracker/releases/latest"><strong>📦 Последний релиз</strong></a>
  </p>
</div>

---

## ✦ Возможности (v1.3.0)

- **Встроенный онлайн-плеер:** просмотр прямо в приложении (**AniLiberty 1080p HLS** и выбор озвучек **Kodik**) с полноэкранным режимом, запоминанием серии/таймкода и автопереводом в «Просмотрено» после финала сезона.
- **Автосинхронизация в реальном времени (ПК ↔ Android):** фоновый двусторонний обмен с Cloud Firestore каждые 5 минут и при локальных правках.
- **Гибкие статусы, оценки и заметки:** вкладки **Смотрю**, **В планах**, **Просмотрено**, **Брошено**, рейтинг **1–10 ★** и личные заметки.
- **Уведомления о новых сериях:** автоматическая проверка выхода свежих эпизодов для онгоингов из «Смотрю» с бейджем **`Новая серия!`**.
- **Двойной поиск и умные франшизы:** параллельный поиск по **AniLiberty** и **Shikimori**, открытие по прямым ссылкам/ID, кнопка **`↻ Обновить данные`** и автогруппировка сезонов.
- **Личная статистика и встроенные обновления:** вкладка «Статистика» (серии, часы просмотра, топ-3 жанров), импорт/экспорт `.txt` с поддержкой тегов статусов и проверка релизов GitHub.
- **Минимальный вес и офлайн-кэш:** нативный Rust (`eframe` + `wry`) для Windows и чистый Kotlin для Android.

---

## 🛠 Сборка из исходников

### Windows (Rust)
```powershell
cargo test
cargo build --release
```
Готовый бинарник: `target/release/Lainy Anime Tracker.exe`.

### Android (Kotlin / Gradle)
```powershell
cd mobile
gradle assembleRelease
```
Готовый APK: `mobile/app/build/outputs/apk/release/app-release.apk`.
