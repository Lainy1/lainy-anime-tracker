# Карта монорепозитория Lainy Anime Tracker

## ПК-клиент (Windows / Rust)
- `Cargo.toml` — конфигурация Rust-проекта, зависимости и метаданные сборки `.exe`.
- `src/main.rs` — точка входа ПК-приложения, GUI на egui, встроенный WebView плеер, дебаунс/флаш синхронизации прогресса с Firestore и локальное сохранение таймкодов.
- `src/models.rs` — модели данных (`AnimeRelease`, `WatchedEntry` без сериализации `description`, списки прогресса, профили).
- `src/storage.rs` — локальное хранение истории, кэша и файла локальных таймкодов `playback_timecodes.json`, импорт/экспорт `watched_json`.
- `src/firebase.rs` — клиент Firebase Auth / Firestore REST API, синхронизация `watched_json` и throttling обновления `last_seen` (не чаще раза в 5 минут).
- `src/firebase_config.rs` — конфигурация подключения к проекту Firebase.
- `src/api.rs` — запросы метаданных, описаний и каталога из AniLiberty / Shikimori API.
- `src/i18n.rs` — локализация ПК-клиента (RU/EN), словарь переводов и переключение языка интерфейса.
- `src/winter.rs` — зимние эффекты ПК-клиента: интерактивная лопающаяся гирлянда и неблокирующий оверлей падающего снега.

## Android-приложение (`mobile/`)
- `mobile/app/build.gradle.kts` — зависимости Android-модуля, версии SDK и параметры сборки `.apk`.
- `mobile/app/src/main/AndroidManifest.xml` — разрешения приложения (интернет), конфигурация `supportsPictureInPicture` и ориентации экрана.
- `mobile/app/src/main/java/com/aniliberty/tracker/App.kt` — класс `Application` и инициализация контекста.
- `mobile/app/src/main/java/com/aniliberty/tracker/MainActivity.kt` — главный экран с WebView плеера, масштабирование, PiP, автопереключение серий, локальный кэш таймкодов и редкая отправка прогресса в Firestore (`isDirty`, пауза, >=95%, закрытие/`onStop`, интервал 180с).
- `mobile/app/src/main/java/com/aniliberty/tracker/Models.kt` — модели данных (`WatchedEntry` без поля `description` в `toJson()` и с необязательным `description` в `fromJson()`).
- `mobile/app/src/main/java/com/aniliberty/tracker/Storage.kt` — `SharedPreferences`-хранилище истории, локальных таймкодов (`aniliberty_playback_timecodes`) и настроек.
- `mobile/app/src/main/java/com/aniliberty/tracker/FirebaseClient.kt` — клиент Firebase Auth / Firestore, синхронизация прогресса и throttling `last_seen` (5 минут).
- `mobile/app/src/main/java/com/aniliberty/tracker/FirebaseConfig.kt` — параметры проекта Firebase для Android.
- `mobile/app/src/main/java/com/aniliberty/tracker/AnimeApi.kt` — загрузка карточек, описаний и серий из AniLiberty / Shikimori API.
- `mobile/app/src/main/java/com/aniliberty/tracker/FranchiseGrouping.kt` — группировка релизов по франшизам.
- `mobile/app/src/main/java/com/aniliberty/tracker/FriendsScreen.kt` — экран друзей и просмотра их активности.
- `mobile/app/src/main/java/com/aniliberty/tracker/ProfileScreen.kt` — экран профиля пользователя и синхронизации.
- `mobile/app/src/main/java/com/aniliberty/tracker/ImageLoader.kt` — асинхронная загрузка и кэширование постеров.
- `mobile/app/src/main/java/com/aniliberty/tracker/I18n.kt` — локализация Android-приложения (RU/EN), хранение настроек языка и снега (`aniliberty_ui_prefs`) и обход дерева View.
- `mobile/app/src/main/java/com/aniliberty/tracker/WinterEffectsView.kt` — зимние эффекты Android: интерактивная гирлянда `GarlandView` и неблокирующий падающий снег `SnowOverlayView`.

## Веб-сайт и документация (менять только при релизе)
- `README.md` — публичное описание проекта и ссылки на скачивание актуальных версий на GitHub.
- `docs/index.html` — главная страница публичного лендинга на GitHub Pages (включая адаптивное мобильное бургер-меню в шапке).
- `docs/privacy.html` — страница политики конфиденциальности с единой адаптивной шапкой.
- `docs/style.css` — стили сайта и медиа-запросы мобильной шапки (`<= 768px`).
- `docs/script.js` — логика загрузки релизов GitHub и управления мобильным выпадающим меню.
- `docs/assets/og-banner-v2.1.0.png` — неоновый баннер и Open Graph превью релиза v2.1.0 (`lainytracker.ru`).
- `docs/assets/release-badge-v2.1.0.svg` — векторный неоновый бейдж релиза v2.1.0 для сайта.
- `docs/miniapp/` — Telegram Mini App для подписок Premium и админ-панели (управление подписками, промокодами и доверенными устройствами 2FA через Cloud Functions).

## Серверная часть (Yandex Cloud Functions)
- `server/yandex-cloud-telegram-bot/index.js` — серверный обработчик Telegram Mini App, 2FA (автоочистка `admin_2fa_sessions`, доверенные устройства и их немедленный отзыв), промокодов (единая авторизация `initData` / `session_2fa_token` / Firebase Admin ID Token) и почасового таймера.
- `server/yandex-cloud-telegram-bot/package.json` — манифест CommonJS-пакета и зависимости Yandex Cloud Function.
- `server/yandex-cloud-telegram-bot/index.test.mjs` — автотесты (`node:test`) авторизации промокодов, автоочистки `admin_2fa_sessions` и жизненного цикла доверенных устройств.

## Локальный предпросмотр (AI Studio)
- `package.json` — скрипты запуска dev-сервера (`dev`, `start`, `build`, `lint`) для среды предпросмотра.
- `dev-server.mjs` — минимальный статический HTTP-сервер на порту 3000 для отдачи `docs/` в предпросмотре.