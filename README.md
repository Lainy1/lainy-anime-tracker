<div align="center">
  <img src="docs/assets/icon.png" alt="Lainy Anime Tracker" width="116" />
  <h1>Lainy Anime Tracker</h1>
  <p><strong>Кроссплатформенный центр просмотра и учёта аниме для Windows и Android с неоновым дизайном, личным профилем, Telegram Mini App, встроенным плеером и автосинхронизацией прогресса</strong></p>

  <p>
    <img src="https://img.shields.io/badge/Windows-Rust%20%2F%20eframe-38BDF8?style=for-the-badge&logo=windows" alt="Windows" />
    <img src="https://img.shields.io/badge/Android-Kotlin-A855F7?style=for-the-badge&logo=android" alt="Android" />
    <img src="https://img.shields.io/badge/Sync-Firebase%20Firestore-EC4899?style=for-the-badge&logo=firebase" alt="Firebase" />
    <img src="https://img.shields.io/badge/Release-v1.7.0-38BDF8?style=for-the-badge" alt="Version v1.7.0" />
  </p>

  <p>
    <a href="https://Lainy1.github.io/lainy-anime-tracker/"><strong>🌐 Скачать с сайта (GitHub Pages)</strong></a> •
    <a href="https://github.com/Lainy1/lainy-anime-tracker/releases/latest"><strong>📦 Последний релиз</strong></a> •
    <a href="https://t.me/lainy_pay_bot"><strong>✨ Telegram Mini App (Premium)</strong></a>
  </p>
</div>

---

## ✦ Возможности (v1.7.0)

- **Новый фирменный стиль и логотип-сквиркл:** обновлённая иконка в форме закруглённого квадрата, глубокий тёмно-синий фон (`#0B0F19`) и неоновые цианово-фиолетовые градиенты (`#38BDF8` → `#A855F7` / `#EC4899`) в приложениях Windows, Android и на сайте.
- **Личный профиль и Telegram Mini App (`@lainy_pay_bot`):** загрузка аватарки и смена никнейма с облачной синхронизацией в Firestore, отображение таймера подписки (оставшиеся дни и часы) и мгновенное оформление **Premium** на 1, 3, 6 или 12 месяцев (−10%) через **Telegram Stars** или **Карту РФ / СБП** с бэкендом на **Yandex Cloud Functions**.
- **Приоритетный плеер Kodik + AniLiberty (1080p HLS):** все озвучки и субтитры **Kodik** загружаются первыми по `shikimori_id` (с основным доменом `kodik.info` и зеркалом `aniqit.com`), пункт `Kodik (Все озвучки)` всегда доступен в списке озвучек, а **AniLiberty (1080p HLS)** включается вручную или если у тайтла отсутствует `shikimori_id`. Поддерживаются запоминание озвучки, **Skip OP/ED**, автопереход серий, горячие клавиши (`Space`, `←`/`→`, `F`, `Esc`, `M`, `N`), **«Поверх всех окон»** (Windows) / **Picture-in-Picture** (Android) и официальные трейлеры.
- **Отметка серий из других источников:** быстрая отметка просмотренных эпизодов в карточке аниме, если вы смотрели серии на ТВ или другом сайте, с мгновенной синхронизацией статуса.
- **Обновлённый календарь онгоингов (`📅 Календарь`):** расписание выхода серий по дням недели (Пн–Вс) с исправленными обложками, ровной сеткой карточек, закреплением ваших тайтлов из «Смотрю» и уведомлениями о новых эпизодах.
- **Умное восстановление обложек и офлайн-кэш:** параллельная загрузка постеров, проверка HTTP 200 / `image/*`, каскадный фолбэк (`shikimori.one` → `shikimori.io` → `preview`/`x96` → постер AniLiberty → градиентная заглушка) и автоочистка битого кэша `covers_cache/`.
- **Импорт со Shikimori, хронология франшиз и JSON-бэкап:** импорт списка со Shikimori по нику, нечёткое сравнение названий, ручная привязка по ссылке, лента связанных релизов (приквелы, сиквелы, фильмы, OVA), сортировка, фильтры по жанрам, «Случайный тайтл» и экспорт/импорт `.json` / `.txt`.
- **Автосинхронизация в реальном времени (ПК ↔ Android):** фоновый двусторонний обмен с Cloud Firestore каждые 5 минут и при локальных правках.

---

## 🆕 Что нового в v1.7.0

- **Новый фирменный логотип-сквиркл и неоновый редизайн:** обновлённый дизайн приложений (Windows / Android) и сайта (`docs/`) в глубокой тёмно-синей палитре `#0B0F19` с неоновыми рамками и градиентами `#38BDF8 → #A855F7`.
- **Личный профиль с аватаркой и ником:** экран «Профиль» с загрузкой аватара (автообрезка 256×256), сменой никнейма и облачной синхронизацией в `users/{uid}`.
- **Telegram Mini App с таймером подписки и автооплатой Premium:** новый фронтенд `docs/miniapp/` и серверная функция Yandex Cloud Functions `server/yandex-cloud-telegram-bot/` с проверкой HMAC-SHA256 `initData`, отображением оставшихся дней и часов, тарифами на **1, 3, 6 и 12 месяцев (со скидкой 10%)**, оплатой через **Telegram Stars** и **Карту РФ / СБП** и админ-вкладкой.
- **Кнопка отметки серий из других источников:** позволяет отмечать просмотренные эпизоды без запуска встроенного плеера.
- **Исправление обложек и карточек в календаре онгоингов:** исправлены загрузка постеров и отображение карточек в календаре на Windows и Android.

---

## 📜 Предыдущие обновления

### v1.6.3
- Восстановлена стабильная работа встроенного плеера Kodik на Windows и Android (убрано ложное автопереключение и 5-секундный таймаут).
- Гарантированный пункт `Kodik (Все озвучки)` для любого тайтла с `shikimori_id` и передача `Referer: https://shikimori.one/`.

### v1.6.2
- Исправлена вёрстка ленты хронологии франшизы, пропорции миниатюр постеров 2:3 и обрезка длинных строк с многоточием.

### v1.6.1 / v1.6.0
- Защита кэша обложек от заглушек `404`, автофолбэк на AniLiberty (1080p HLS), импорт со Shikimori по нику, календарь онгоингов, фильтры, сортировка, «Случайный тайтл» и JSON-бэкап.

---

## 🛠 Сборка из исходников

### Windows (Rust)
```powershell
cargo test
cargo build --release
```
Готовый бинарник: `target/release/Lainy-Anime-Tracker.exe` (для релиза копируется как `Lainy Anime Tracker.exe`).

### Android (Kotlin / Gradle)
```powershell
cd mobile
.\gradlew.bat assembleRelease
```
Готовый APK: `mobile/app/build/outputs/apk/release/app-release.apk`.

### Telegram Mini App + Yandex Cloud Functions
- Фронтенд Mini App: `docs/miniapp/` (публикуется через GitHub Pages).
- Бэкенд функции: `server/yandex-cloud-telegram-bot/` (инструкция по деплою в [`DEPLOY_YANDEX_CLOUD.md`](server/yandex-cloud-telegram-bot/DEPLOY_YANDEX_CLOUD.md)).
