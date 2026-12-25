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
- `src/downloads.rs` — система офлайн-загрузок ПК: индекс `downloads.json`, резолвер потоков AniLiberty/Kodik (с автоподбором Caesar/Base64 и парсингом `m3u8`), AES-128 HLS-загрузчик, опциональное сжатие `ffmpeg` (HEVC/H.264 без даунскейла), очередь задач и HTML5 офлайн-плеер.
- `src/ts_to_mp4.rs` — встроенный pure-Rust ремуксер MPEG-TS (H.264/AAC) в faststart MP4 без обязательного `ffmpeg`.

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
- `mobile/app/src/main/java/com/aniliberty/tracker/DownloadManager.kt` — система офлайн-загрузок Android: индекс `downloads.json`, персистентная очередь `download_queue.json`, хранилище `Movies/downloads`, резолвер потоков AniLiberty/Kodik, AES-128 HLS, lossless `MediaExtractor`/`MediaMuxer` TS→MP4 ремукс и опциональное аппаратное сжатие `MediaCodec` (`Surface`).
- `mobile/app/src/main/java/com/aniliberty/tracker/DownloadForegroundService.kt` — `ForegroundService` (`dataSync`) для фоновой загрузки серий с `WakeLock`, каналом уведомлений `downloads_channel`, живым прогрессом «Скачивание», кнопкой «Отмена» и итоговым уведомлением.
- `mobile/app/src/main/java/com/aniliberty/tracker/DownloadBootReceiver.kt` — `BroadcastReceiver` (`BOOT_COMPLETED` / `MY_PACKAGE_REPLACED`) для автоматического возобновления или уведомления о незавершённых загрузках после перезагрузки устройства.
- `mobile/app/src/main/java/com/aniliberty/tracker/OfflinePlayerController.kt` — нативный офлайн-плеер Android (`VideoView` + тёмный HUD, адаптивный макет для телефонов и планшетов, автопереход, автопропуск OP, точное возобновление, PiP и синхронизация прогресса).

## Веб-сайт и документация (менять только при релизе)
- `README.md` — публичное описание проекта и ссылки на скачивание актуальных версий на GitHub.
- `docs/index.html` — главная страница публичного лендинга на GitHub Pages (включая адаптивное мобильное бургер-меню в шапке).
- `docs/privacy.html` — страница политики конфиденциальности с единой адаптивной шапкой.
- `docs/style.css` — стили сайта и медиа-запросы мобильной шапки (`<= 768px`).
- `docs/script.js` — логика загрузки релизов GitHub и управления мобильным выпадающим меню.
- `docs/assets/og-banner-v2.1.0.png` — неоновый баннер для Open Graph превью (`og:image` / `twitter:image` на `lainytracker.ru`).
- `docs/miniapp/` — Telegram Mini App для подписок Premium и админ-панели (управление подписками, промокодами и доверенными устройствами 2FA через Cloud Functions).

## Серверная часть (Yandex Cloud Functions)
- `server/yandex-cloud-telegram-bot/index.js` — серверный обработчик Telegram Mini App, 2FA (автоочистка `admin_2fa_sessions`, доверенные устройства и их немедленный отзыв), промокодов (единая авторизация `initData` / `session_2fa_token` / Firebase Admin ID Token) и почасового таймера.
- `server/yandex-cloud-telegram-bot/package.json` — манифест CommonJS-пакета и зависимости Yandex Cloud Function.
- `server/yandex-cloud-telegram-bot/index.test.mjs` — автотесты (`node:test`) авторизации промокодов, автоочистки `admin_2fa_sessions` и жизненного цикла доверенных устройств.

## Локальный предпросмотр (AI Studio)
- `package.json` — скрипты запуска dev-сервера (`dev`, `start`, `build`, `lint`) для среды предпросмотра.
- `dev-server.mjs` — минимальный статический HTTP-сервер на порту 3000 для отдачи `docs/` в предпросмотре.