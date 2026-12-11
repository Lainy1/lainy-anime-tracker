<div align="center">
  <img src="docs/assets/icon.png" alt="Lainy Anime Tracker" width="110" />
  <h1>Lainy Anime Tracker</h1>
  <p><strong>Лёгкий трекер просмотренного аниме для Windows и Android с единой облачной синхронизацией</strong></p>

  <p>
    <img src="https://img.shields.io/badge/Windows-Rust%20%2F%20eframe-00E5FF?style=for-the-badge&logo=windows" alt="Windows" />
    <img src="https://img.shields.io/badge/Android-Kotlin-D500F9?style=for-the-badge&logo=android" alt="Android" />
    <img src="https://img.shields.io/badge/Sync-Firebase%20Firestore-FF007F?style=for-the-badge&logo=firebase" alt="Firebase" />
  </p>

  <p>
    <a href="https://Lainy1.github.io/lainy-anime-tracker/"><strong>🌐 Скачать с сайта (GitHub Pages)</strong></a> •
    <a href="https://github.com/Lainy1/lainy-anime-tracker/releases/latest"><strong>📦 Последний релиз</strong></a>
  </p>
</div>

---

## ✦ Возможности

- **Единое облако (ПК ↔ Android):** авторизация по Email и синхронизация списка через Cloud Firestore.
- **Параллельный поиск:** одновременный поиск по базам **AniLiberty** и **Shikimori** с бейджами источников `[AniLiberty]` и `[Shikimori]`.
- **Умная группировка франшиз:** сезоны, OVA и фильмы автоматически собираются в раскрывающиеся папки.
- **Минимальный вес:** нативное приложение на Rust (`eframe`) для Windows и чистый Kotlin (без тяжёлых библиотек) для Android.
- **Импорт и экспорт `.txt`:** удобный перенос списка без дубликатов.
- **Офлайн-кэш:** работа со списком даже без подключения к сети (`%APPDATA%\Lainy Anime Tracker\` на Windows).

---

## 🛠 Сборка из исходников

### Windows (Rust)
```powershell
cargo test
cargo build --release
```
Готовый бинарник: `target/release/aniliberty.exe`.

### Android (Kotlin / Gradle)
```powershell
cd ../aniliberty_mobile
gradle assembleRelease
```
Готовый APK: `app/build/outputs/apk/release/app-release.apk`.
