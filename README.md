<div align="center">
  <img src="docs/assets/icon.png" alt="Lainy Anime Tracker" width="110" />
  <h1>Lainy Anime Tracker</h1>
  <p><strong>Кроссплатформенный центр просмотра и учёта аниме для Windows и Android с встроенным онлайн-плеером, запоминанием таймкода и автосинхронизацией прогресса</strong></p>

  <p>
    <img src="https://img.shields.io/badge/Windows-Rust%20%2F%20eframe-00E5FF?style=for-the-badge&logo=windows" alt="Windows" />
    <img src="https://img.shields.io/badge/Android-Kotlin-D500F9?style=for-the-badge&logo=android" alt="Android" />
    <img src="https://img.shields.io/badge/Sync-Firebase%20Firestore-FF007F?style=for-the-badge&logo=firebase" alt="Firebase" />
    <img src="https://img.shields.io/badge/Release-v1.4.0-00E5FF?style=for-the-badge" alt="Version v1.4.0" />
  </p>

  <p>
    <a href="https://Lainy1.github.io/lainy-anime-tracker/"><strong>🌐 Скачать с сайта (GitHub Pages)</strong></a> •
    <a href="https://github.com/Lainy1/lainy-anime-tracker/releases/latest"><strong>📦 Последний релиз</strong></a>
  </p>
</div>

---

## ✦ Возможности (v1.4.0)

- **Единый встроенный видеоплеер:** единый встроенный видеоплеер с общим списком всех озвучек (**AniLiberty 1080p HLS** и **Kodik**), переключением серий (`← Пред.` / `След. →`) и качества (`1080p` / `720p` / `480p`) прямо в окне видео, автопереключением при региональных ограничениях, запоминанием таймкода и автопереводом в «Просмотрено» после финала сезона.
- **Автосинхронизация в реальном времени (ПК ↔ Android):** фоновый двусторонний обмен с Cloud Firestore каждые 5 минут и при локальных правках.
- **Гибкие статусы, оценки и заметки:** вкладки **Смотрю**, **В планах**, **Просмотрено**, **Брошено**, рейтинг **1–10 ★** и личные заметки.
- **Уведомления о новых сериях:** автоматическая проверка выхода свежих эпизодов для онгоингов из «Смотрю» с бейджем **`Новая серия!`**.
- **Двойной поиск и умные франшизы:** параллельный поиск по **AniLiberty** и **Shikimori**, открытие по прямым ссылкам/ID, кнопка **`↻ Обновить данные`** и автогруппировка сезонов.
- **Личная статистика и встроенные обновления:** вкладка «Статистика» (серии, часы просмотра, топ-3 жанров), импорт/экспорт `.txt` с поддержкой тегов статусов и проверка релизов GitHub.
- **Минимальный вес и офлайн-кэш:** нативный Rust (`eframe` + `wry`) для Windows и чистый Kotlin для Android.

---

## 🆕 Что нового в v1.4.0

- **Один единый плеер на обеих платформах:** удалены внешние переключатели плееров и выпадающие списки над WebView2 — все озвучки (AniLibria 1080p HLS первой по умолчанию + переводы Kodik) объединены внутри единой верхней панели плеера.
- **Исправлена геометрия плеера на Windows:** убрана лишняя кнопка разворачивания, плеер занимает 100% ширины правой колонки в строгом соотношении 16:9, а полноэкранный режим работает по двойному клику и кнопке в панели видео (`Esc` для выхода).
- **Стабильная работа Kodik без зависаний:** автопоиск `shikimori_id`, локальный HTTP-сервер (`127.0.0.1`) на Windows и `Referer: https://shikimori.one/` на Android, 6-секундный таймаут и автопереключение на AniLiberty при региональных блокировках (`Error code`).
- **Обновление пакета:** `Cargo.toml` обновлён на `name = "lainy-anime-tracker"`, `version = "1.4.0"` с итоговым бинарником `Lainy Anime Tracker.exe`.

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
