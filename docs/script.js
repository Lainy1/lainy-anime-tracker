const GITHUB_OWNER = "Lainy1";
const GITHUB_REPO = "lainy-anime-tracker";
const DEFAULT_VERSION = "v2.3.1";
const LANG_STORAGE_KEY = "lainy_lang";

const I18N_DICT = {
  ru: {
    page_title_index: "Lainy Anime Tracker v2.3.1 — Центр просмотра и учёта аниме для Windows и Android",
    page_title_privacy: "Политика конфиденциальности и условия использования — Lainy Anime Tracker",
    alt_hero_logo: "Логотип Lainy Anime Tracker",
    alt_release_banner: "Релиз Lainy Anime Tracker v2.3.1 на lainytracker.ru",
    aria_nav_main: "Основная навигация",
    aria_nav_mobile: "Мобильная навигация",
    aria_menu_open: "Открыть меню",
    aria_menu_close: "Закрыть меню",
    latest_version_prefix: "✦ Актуальная версия: ",
    unit_kb: "КБ",
    unit_mb: "МБ",

    nav_home: "Главная",
    nav_features: "Возможности",
    nav_changelog: "Что нового",
    nav_install: "Установка",
    nav_premium: "Premium",

    hero_subtitle: "Кроссплатформенный центр просмотра и учёта аниме для Windows и Android с неоновым дизайном, системой друзей, личным профилем, встроенным онлайн-плеером и автосинхронизацией прогресса — теперь на <strong>lainytracker.ru</strong>",
    btn_win_title: "Скачать для Windows (.exe)",
    btn_android_title: "Скачать для Android (.apk)",

    features_title: "Почему Lainy Anime Tracker",
    feat_1_title: "Плеер Kodik + AniLiberty (1080p HLS)",
    feat_1_desc: "Озвучки и субтитры Kodik запускаются первыми по <code>shikimori_id</code>, пункт <code>Kodik (Все озвучки)</code> всегда доступен в списке, а <strong>AniLiberty (1080p HLS)</strong> включается вручную или при отсутствии <code>shikimori_id</code>. Skip OP/ED, автопереход, PiP и трейлеры.",
    feat_2_title: "Личный профиль и Telegram Mini App",
    feat_2_desc: "Настраивайте аватарку и никнейм с синхронизацией в Firestore, следите за таймером подписки (дни и часы) и оформляйте <strong>Premium</strong> на 1, 3, 6 или 12 месяцев (−10%) через <strong>Telegram Stars</strong> или <strong>Карту РФ / СБП</strong>.",
    feat_3_title: "Отметка серий из других источников",
    feat_3_desc: "Смотрите аниме на ТВ, другом сайте или офлайн? Быстрая кнопка отметки серий позволяет в пару кликов обновить прогресс, перевести тайтл в «Просмотрено» и синхронизировать статус между ПК и Android.",
    feat_4_title: "Обновлённый календарь онгоингов",
    feat_4_desc: "Вкладка <code>📅 Календарь</code> с расписанием выхода серий по дням недели (Пн–Вс), исправленными обложками и карточками, закреплением ваших тайтлов из «Смотрю» и уведомлениями о новых эпизодах.",
    feat_5_title: "Импорт со Shikimori и JSON-бэкап",
    feat_5_desc: "Импорт всей коллекции со Shikimori по нику, нечёткое сравнение названий, ручная привязка по ссылке, лента хронологии франшиз, экспорт/импорт в <code>.json</code> и <code>.txt</code> без дубликатов.",
    feat_6_title: "Нативная скорость и офлайн-кэш",
    feat_6_desc: "Написано на чистом <strong>Rust (eframe)</strong> и <strong>Kotlin</strong> без тяжёлых движков. Параллельная загрузка постеров с каскадным восстановлением, офлайн-кэш <code>covers_cache</code> и облачная синхронизация.",

    changelog_title: "Что нового в v2.3.1",
    changelog_sub: "Синхронизация «Аниме дня», нативный офлайн-плеер (для тестеров), автоочистка серий, уведомления, улучшения поиска и автообновление",
    cl_1: "<strong>Синхронизация «Аниме дня»:</strong> кросс-девайс синхронизация через Firebase Firestore с офлайн-поддержкой.",
    cl_2: "<strong>Офлайн-плеер и загрузки (пока доступно только тестерам):</strong> новый нативный движок <code>MediaExtractor + MediaCodec + AudioTrack</code> на Android (мгновенный старт звука, исправлена нарезка ADTS AAC и плавное сглаживание видео PTS); плавная подгрузка и Range-запросы на ПК.",
    cl_3: "<strong>Ограниченный доступ к загрузкам:</strong> меню <strong>«Тестировщики загрузок»</strong> по коду друга (только для владельца) с синхронизацией через Firestore (<code>config/downloads_testers</code>).",
    cl_4: "<strong>Автоочистка просмотренного:</strong> кнопка <strong>«Удалить просмотренное»</strong> и настройка автоматического удаления просмотренных серий.",
    cl_5: "<strong>Уведомления о новых сериях:</strong> локальная фоновая проверка онгоингов из списка «Смотрю».",
    cl_6: "<strong>Улучшения поиска:</strong> фильтр <strong>«Скрывать просмотренное»</strong> и история последних запросов.",
    cl_7: "<strong>Автообновление с GitHub:</strong> окно с changelog, ссылкой на скачивание и ручной проверкой в настройках.",
    cl_8: "<strong>Исправления:</strong> починен тест парсинга Kodik; обновлены сборки Windows (<code>.exe</code>) и Android (<code>.apk</code>) до <code>v2.3.1</code>.",

    install_title: "Как установить",
    inst_win_1: "Скачайте файл <strong>Lainy Anime Tracker.exe</strong> и запустите его.",
    inst_win_2: "Если появится окно <em>Windows SmartScreen</em> («Система Windows защитила ваш компьютер»), нажмите <strong>«Подробнее»</strong>.",
    inst_win_3: "Нажмите <strong>«Выполнить в любом случае»</strong> — приложение не требует установки и сразу готово к работе.",
    inst_and_1: "Скачайте файл <strong>Lainy Anime Tracker.apk</strong> на смартфон.",
    inst_and_2: "Откройте файл из уведомлений или «Загрузок» и разрешите установку из неизвестных источников для браузера/файлового менеджера.",
    inst_and_3: "Подтвердите установку и войдите в облачный аккаунт, чтобы подхватить список и профиль с ПК.",

    footer_privacy: "Политика конфиденциальности",
    footer_repo: "Репозиторий GitHub",
    footer_issues: "Issues / Сообщить об ошибке",

    priv_back: "← Вернуться на главную",
    priv_title: "Политика конфиденциальности",
    priv_meta: "Приложение: <strong>Lainy Anime Tracker</strong> (Android и Windows) • Дата последнего обновления: 2026 г.",
    priv_s1_title: "1. Общие положения",
    priv_s1_p1: "Настоящая Политика конфиденциальности описывает, какие данные собирает, хранит и обрабатывает приложение <strong>Lainy Anime Tracker</strong>, а также как пользователь может управлять своими данными или полностью удалить аккаунт.",
    priv_s1_p2: "Используя приложение <strong>Lainy Anime Tracker</strong>, вы соглашаетесь с условиями настоящей Политики конфиденциальности.",
    priv_s2_title: "2. Какие данные обрабатываются",
    priv_s2_p1: "Для обеспечения работы синхронизации, профиля, списка друзей и персонализации приложение обрабатывает следующие категории данных:",
    priv_s2_l1: "<strong>Учётные данные (Firebase Authentication):</strong> адрес электронной почты (Email) и уникальный идентификатор пользователя (<code>UID</code>), используемые для входа в аккаунт, восстановления пароля и привязки облачных данных.",
    priv_s2_l2: "<strong>Данные профиля и списков просмотра (Cloud Firestore):</strong> ваши списки аниме (статусы, просмотренные серии, оценки, таймкоды просмотра), никнейм, аватар, счётчик ударного режима (стрика), настройки приватности (режим невидимки), список друзей и статус подписки <strong>Premium</strong>.",
    priv_s2_l3: "<strong>Идентификатор устройства для защиты 2FA:</strong> технический идентификатор устройства и сведения об активной сессии для подтверждения доверенных устройств при двухфакторной аутентификации (2FA) и защиты от несанкционированного доступа.",
    priv_s2_l4: "<strong>Опциональная привязка Telegram:</strong> ваш Telegram ID и флаг уведомлений — сохраняются исключительно по вашему желанию для отправки оповещений о выходе новых серий и управления подпиской через Telegram Mini App.",
    priv_s2_l5: "<strong>Опциональная привязка Shikimori:</strong> OAuth2-токены и пользовательские настройки синхронизации — хранятся локально на вашем устройстве и используются только для двусторонней синхронизации прогресса с вашим аккаунтом Shikimori.",
    priv_s3_title: "3. Реклама и сторонние SDK (Рекламная сеть Яндекса)",
    priv_s3_p1: "Для пользователей без активной подписки <strong>Premium</strong> в Android-версии приложения используется рекламный SDK <strong>Яндекс (Yandex Mobile Ads / Рекламная сеть Яндекса)</strong>.",
    priv_s3_l1: "Yandex Mobile Ads может автоматически обрабатывать технические и обезличенные данные устройства (например, рекламный идентификатор устройства, модель устройства, версию ОС, язык интерфейса, IP-адрес и события показа/клика по рекламе) для показа релевантных объявлений и борьбы с фродом.",
    priv_s3_l2: "Обработка данных рекламным SDK регулируется политикой конфиденциальности ООО «ЯНДЕКС»: <a href=\"https://yandex.ru/legal/confidential/\" target=\"_blank\" rel=\"noopener\">yandex.ru/legal/confidential</a>.",
    priv_s3_l3: "При наличии активной подписки <strong>Premium</strong> показ рекламы в приложении полностью отключается.",
    priv_s4_title: "4. Хранение и защита данных",
    priv_s4_p1: "Облачные данные передаются по защищённому протоколу <code>HTTPS/TLS</code> и хранятся в инфраструктуре <strong>Google Firebase (Authentication и Cloud Firestore)</strong> с разграничением прав доступа на уровне правил безопасности Firestore.",
    priv_s4_p2: "Мы не продаём и не передаём ваши персональные данные третьим лицам, за исключением технических сервисов, необходимых для работы приложения (Firebase, Resend для отправки писем восстановления пароля от <code>noreply@lainytracker.ru</code>, Yandex Mobile Ads для бесплатной версии и выбранных вами интеграций Telegram / Shikimori).",
    priv_s5_title: "5. Удаление аккаунта и всех пользовательских данных",
    priv_s5_p1: "Вы имеете право в любой момент безвозвратно удалить свой аккаунт и все связанные с ним данные. Удаление доступно двумя способами:",
    priv_s5_l1: "<strong>Непосредственно в приложении (Android и Windows):</strong> откройте раздел <strong>«Профиль»</strong>, прокрутите страницу вниз до блока управления аккаунтом под кнопкой <em>«Выйти из аккаунта»</em>, нажмите кнопку <strong>«Удалить аккаунт»</strong> и подтвердите действие. После подтверждения будут безвозвратно удалены ваша подколлекция друзей (<code>friends</code>), документ профиля и списков просмотра (<code>users/{uid}</code>) в Cloud Firestore, учётная запись в Firebase Authentication, а также локальные данные сессии и кэш на устройстве.",
    priv_s5_l2: "<strong>По обращению к разработчику:</strong> если у вас нет доступа к приложению, вы можете запросить полное удаление аккаунта, написав разработчику через раздел <a href=\"https://github.com/Lainy1/lainy-anime-tracker/issues\" target=\"_blank\" rel=\"noopener\">GitHub Issues</a> или на электронную почту: <a href=\"mailto:aleksandrlapoha53@gmail.com\">aleksandrlapoha53@gmail.com</a> (укажите Email, на который зарегистрирован аккаунт). Запрос обрабатывается в срок до 7 рабочих дней.",
    priv_s5_p2: "<em>Примечание по безопасности:</em> если вы давно не входили в аккаунт, Firebase может запросить повторную авторизацию — в этом случае выйдите из аккаунта, войдите заново и повторите удаление.",
    priv_s6_title: "6. Пользовательское соглашение и условия использования",
    priv_s6_p1: "Приложение <strong>Lainy Anime Tracker</strong> предоставляется «как есть» (as is) для личного некоммерческого учёта и просмотра аниме. Пользователь обязуется не нарушать работу серверов, не использовать автоматизированные средства обхода защиты (2FA, промокоды, подписка) и соблюдать правила сторонних сервисов (Shikimori, AniLiberty, Kodik, Telegram).",
    priv_s6_p2: "Оформление подписки <strong>Premium</strong> отключает показ рекламы в приложении и открывает функции персонализации. Администрация вправе обновлять настоящие условия и Политику конфиденциальности; актуальная версия всегда доступна по адресу <a href=\"https://lainytracker.ru/privacy.html\">https://lainytracker.ru/privacy.html</a>.",
    priv_s7_title: "7. Контакты разработчика",
    priv_s7_p1: "По всем вопросам, связанным с обработкой персональных данных, работой приложения или удалением аккаунта, вы можете связаться с разработчиком:",
    priv_s7_l1: "Электронная почта: <a href=\"mailto:aleksandrlapoha53@gmail.com\">aleksandrlapoha53@gmail.com</a>",
    priv_s7_l2: "Официальный сайт: <a href=\"https://lainytracker.ru/\">https://lainytracker.ru/</a>",
  },
  en: {
    page_title_index: "Lainy Anime Tracker v2.3.1 — Anime Tracking & Streaming Hub for Windows and Android",
    page_title_privacy: "Privacy Policy & Terms of Use — Lainy Anime Tracker",
    alt_hero_logo: "Lainy Anime Tracker logo",
    alt_release_banner: "Lainy Anime Tracker v2.3.1 release on lainytracker.ru",
    aria_nav_main: "Main navigation",
    aria_nav_mobile: "Mobile navigation",
    aria_menu_open: "Open menu",
    aria_menu_close: "Close menu",
    latest_version_prefix: "✦ Latest version: ",
    unit_kb: "KB",
    unit_mb: "MB",

    nav_home: "Home",
    nav_features: "Features",
    nav_changelog: "What's New",
    nav_install: "Install",
    nav_premium: "Premium",

    hero_subtitle: "Cross-platform anime tracking and streaming hub for Windows and Android featuring a neon UI, friends system, personal profile, built-in online player, and automatic progress sync — now at <strong>lainytracker.ru</strong>",
    btn_win_title: "Download for Windows (.exe)",
    btn_android_title: "Download for Android (.apk)",

    features_title: "Why Lainy Anime Tracker",
    feat_1_title: "Kodik + AniLiberty Player (1080p HLS)",
    feat_1_desc: "Kodik dubs and subtitles launch first via <code>shikimori_id</code>, <code>Kodik (All dubs)</code> is always available in the selector, and <strong>AniLiberty (1080p HLS)</strong> can be chosen manually or used when <code>shikimori_id</code> is unavailable. Skip OP/ED, auto-next, PiP, and trailers.",
    feat_2_title: "Personal Profile & Telegram Mini App",
    feat_2_desc: "Customize your avatar and nickname with Firestore sync, track your subscription timer (days & hours), and subscribe to <strong>Premium</strong> for 1, 3, 6, or 12 months (−10%) via <strong>Telegram Stars</strong> or <strong>RU Card / SBP</strong>.",
    feat_3_title: "Mark Episodes from External Sources",
    feat_3_desc: "Watching anime on TV, another website, or offline? A quick episode marker updates your progress in a couple of clicks, moves titles to Completed, and syncs status between PC and Android.",
    feat_4_title: "Updated Ongoing Calendar",
    feat_4_desc: "The <code>📅 Calendar</code> tab displays weekly airing schedules (Mon–Sun) with fixed covers and cards, pinned titles from your Watching list, and new episode notifications.",
    feat_5_title: "Shikimori Import & JSON Backup",
    feat_5_desc: "Import your entire Shikimori collection by username, fuzzy title matching, manual link binding, franchise chronology timeline, and duplicate-free <code>.json</code> / <code>.txt</code> import and export.",
    feat_6_title: "Native Speed & Offline Cache",
    feat_6_desc: "Built in pure <strong>Rust (eframe)</strong> and <strong>Kotlin</strong> without heavy frameworks. Parallel poster loading with cascading fallbacks, offline <code>covers_cache</code>, and cloud sync.",

    changelog_title: "What's New in v2.3.1",
    changelog_sub: "Anime of the Day sync, native offline player (testers), watched cleanup, episode alerts, search improvements, and GitHub auto-update",
    cl_1: "<strong>Anime of the Day sync:</strong> cross-device synchronization via Firebase Firestore with offline support.",
    cl_2: "<strong>Offline player & downloads (currently testers only):</strong> new native <code>MediaExtractor + MediaCodec + AudioTrack</code> engine on Android (instant audio start, fixed ADTS AAC splitting, and smooth video PTS pacing); smooth buffering and HTTP Range requests on PC.",
    cl_3: "<strong>Restricted downloads access:</strong> owner-only <strong>Downloads Testers</strong> menu by friend code synced via Firestore (<code>config/downloads_testers</code>).",
    cl_4: "<strong>Watched episode cleanup:</strong> <strong>Delete Watched</strong> button and optional auto-delete setting for watched episodes.",
    cl_5: "<strong>New episode notifications:</strong> local background checks for ongoing titles in your Watching list.",
    cl_6: "<strong>Search improvements:</strong> <strong>Hide Completed</strong> filter and recent search history.",
    cl_7: "<strong>GitHub auto-update:</strong> update dialog with changelog, download link, and manual check in settings.",
    cl_8: "<strong>Fixes:</strong> fixed the Kodik parsing unit test; updated Windows (<code>.exe</code>) and Android (<code>.apk</code>) builds to <code>v2.3.1</code>.",

    install_title: "How to Install",
    inst_win_1: "Download <strong>Lainy Anime Tracker.exe</strong> and run it.",
    inst_win_2: "If <em>Windows SmartScreen</em> appears (“Windows protected your PC”), click <strong>“More info”</strong>.",
    inst_win_3: "Click <strong>“Run anyway”</strong> — the app is portable and ready to use immediately.",
    inst_and_1: "Download <strong>Lainy Anime Tracker.apk</strong> onto your smartphone.",
    inst_and_2: "Open the file from notifications or Downloads and allow installation from unknown sources for your browser/file manager.",
    inst_and_3: "Confirm installation and sign in to your cloud account to sync your list and profile from PC.",

    footer_privacy: "Privacy Policy",
    footer_repo: "GitHub Repository",
    footer_issues: "Issues / Report a Bug",

    priv_back: "← Back to Home",
    priv_title: "Privacy Policy",
    priv_meta: "App: <strong>Lainy Anime Tracker</strong> (Android & Windows) • Last updated: 2026",
    priv_s1_title: "1. General Provisions",
    priv_s1_p1: "This Privacy Policy describes what data <strong>Lainy Anime Tracker</strong> collects, stores, and processes, and how users can manage their data or permanently delete their account.",
    priv_s1_p2: "By using <strong>Lainy Anime Tracker</strong>, you agree to the terms of this Privacy Policy.",
    priv_s2_title: "2. Data We Process",
    priv_s2_p1: "To provide synchronization, user profiles, friend lists, and personalization, the app processes the following categories of data:",
    priv_s2_l1: "<strong>Account Credentials (Firebase Authentication):</strong> email address and unique user ID (<code>UID</code>) used for sign-in, password recovery, and linking cloud data.",
    priv_s2_l2: "<strong>Profile & Watchlist Data (Cloud Firestore):</strong> your anime lists (statuses, watched episodes, ratings, playback timestamps), nickname, avatar, streak counter, privacy settings (ghost mode), friend list, and <strong>Premium</strong> subscription status.",
    priv_s2_l3: "<strong>Device Identifier for 2FA Protection:</strong> technical device identifier and active session info to confirm trusted devices during two-factor authentication (2FA) and prevent unauthorized access.",
    priv_s2_l4: "<strong>Optional Telegram Link:</strong> your Telegram ID and notification flag — stored solely at your request to send new episode alerts and manage subscriptions via Telegram Mini App.",
    priv_s2_l5: "<strong>Optional Shikimori Link:</strong> OAuth2 tokens and custom sync preferences — stored locally on your device and used exclusively for two-way progress synchronization with your Shikimori account.",
    priv_s3_title: "3. Advertising & Third-Party SDKs (Yandex Advertising Network)",
    priv_s3_p1: "For users without an active <strong>Premium</strong> subscription, the Android version uses the <strong>Yandex Mobile Ads (Yandex Advertising Network)</strong> SDK.",
    priv_s3_l1: "Yandex Mobile Ads may automatically process technical and anonymized device data (such as advertising ID, device model, OS version, interface language, IP address, and ad impression/click events) to serve relevant ads and combat fraud.",
    priv_s3_l2: "Data processing by the ad SDK is governed by the YANDEX LLC privacy policy: <a href=\"https://yandex.ru/legal/confidential/\" target=\"_blank\" rel=\"noopener\">yandex.ru/legal/confidential</a>.",
    priv_s3_l3: "With an active <strong>Premium</strong> subscription, ads in the app are completely disabled.",
    priv_s4_title: "4. Data Storage & Security",
    priv_s4_p1: "Cloud data is transmitted over encrypted <code>HTTPS/TLS</code> and stored in <strong>Google Firebase (Authentication and Cloud Firestore)</strong> with access control enforced by Firestore security rules.",
    priv_s4_p2: "We do not sell or transfer your personal data to third parties, except for technical services required to operate the app (Firebase, Resend for sending password reset emails from <code>noreply@lainytracker.ru</code>, Yandex Mobile Ads for the free tier, and optional Telegram / Shikimori integrations you choose to enable).",
    priv_s5_title: "5. Account & Data Deletion",
    priv_s5_p1: "You may permanently delete your account and all associated data at any time using either of the following methods:",
    priv_s5_l1: "<strong>Directly in the app (Android & Windows):</strong> open the <strong>Profile</strong> section, scroll down to account management beneath <em>“Sign Out”</em>, press <strong>“Delete Account”</strong>, and confirm. This permanently removes your <code>friends</code> subcollection, your profile and watchlist document (<code>users/{uid}</code>) in Cloud Firestore, your Firebase Authentication account, and local session/cache data on your device.",
    priv_s5_l2: "<strong>By contacting the developer:</strong> if you no longer have access to the app, you may request full account deletion via <a href=\"https://github.com/Lainy1/lainy-anime-tracker/issues\" target=\"_blank\" rel=\"noopener\">GitHub Issues</a> or by emailing <a href=\"mailto:aleksandrlapoha53@gmail.com\">aleksandrlapoha53@gmail.com</a> (include your registered email address). Requests are processed within 7 business days.",
    priv_s5_p2: "<em>Security note:</em> if you have not signed in recently, Firebase may require re-authentication — sign out, sign back in, and repeat deletion.",
    priv_s6_title: "6. User Agreement & Terms of Use",
    priv_s6_p1: "<strong>Lainy Anime Tracker</strong> is provided “as is” for personal, non-commercial anime tracking and viewing. Users agree not to disrupt servers, attempt to bypass security controls (2FA, promo codes, subscriptions), and to comply with the terms of third-party services (Shikimori, AniLiberty, Kodik, Telegram).",
    priv_s6_p2: "A <strong>Premium</strong> subscription disables ads in the app and unlocks personalization features. The developer may update these terms and Privacy Policy; the latest version is always available at <a href=\"https://lainytracker.ru/privacy.html\">https://lainytracker.ru/privacy.html</a>.",
    priv_s7_title: "7. Developer Contact",
    priv_s7_p1: "For any questions regarding personal data processing, app functionality, or account deletion, please contact the developer:",
    priv_s7_l1: "Email: <a href=\"mailto:aleksandrlapoha53@gmail.com\">aleksandrlapoha53@gmail.com</a>",
    priv_s7_l2: "Official website: <a href=\"https://lainytracker.ru/\">https://lainytracker.ru/</a>",
  },
};

let currentLang = (() => {
  try {
    return localStorage.getItem(LANG_STORAGE_KEY) === "en" ? "en" : "ru";
  } catch (_) {
    return "ru";
  }
})();

let latestReleaseState = {
  tagName: DEFAULT_VERSION,
  winBytes: null,
  androidBytes: null,
};

function t(key) {
  return (I18N_DICT[currentLang] && I18N_DICT[currentLang][key]) || I18N_DICT.ru[key] || key;
}

function updateReleaseLabels() {
  const versionBadge = document.getElementById("version-badge");
  const winSize = document.getElementById("win-size");
  const androidSize = document.getElementById("android-size");

  if (versionBadge) {
    versionBadge.textContent = `${t("latest_version_prefix")}${latestReleaseState.tagName}`;
  }
  if (winSize && latestReleaseState.winBytes) {
    const sz = formatBytes(latestReleaseState.winBytes);
    if (sz) winSize.textContent = `Windows 10 / 11 • ${sz}`;
  }
  if (androidSize && latestReleaseState.androidBytes) {
    const sz = formatBytes(latestReleaseState.androidBytes);
    if (sz) androidSize.textContent = `Android 7.0+ • ${sz}`;
  }
}

function applyLang(lang) {
  currentLang = lang === "en" ? "en" : "ru";
  try {
    localStorage.setItem(LANG_STORAGE_KEY, currentLang);
  } catch (_) {
    // Ignore storage quota / privacy mode errors
  }

  document.documentElement.lang = currentLang;

  const isPrivacy = (window.location.pathname || "").toLowerCase().includes("privacy");
  document.title = t(isPrivacy ? "page_title_privacy" : "page_title_index");

  document.querySelectorAll("[data-i18n]").forEach((el) => {
    const key = el.getAttribute("data-i18n");
    if (key) el.textContent = t(key);
  });

  document.querySelectorAll("[data-i18n-html]").forEach((el) => {
    const key = el.getAttribute("data-i18n-html");
    if (key) el.innerHTML = t(key);
  });

  document.querySelectorAll("[data-i18n-aria]").forEach((el) => {
    const key = el.getAttribute("data-i18n-aria");
    if (key) el.setAttribute("aria-label", t(key));
  });

  document.querySelectorAll("[data-i18n-alt]").forEach((el) => {
    const key = el.getAttribute("data-i18n-alt");
    if (key) el.setAttribute("alt", t(key));
  });

  document.querySelectorAll("[data-i18n-placeholder]").forEach((el) => {
    const key = el.getAttribute("data-i18n-placeholder");
    if (key) el.setAttribute("placeholder", t(key));
  });

  document.querySelectorAll("[data-i18n-title]").forEach((el) => {
    const key = el.getAttribute("data-i18n-title");
    if (key) el.setAttribute("title", t(key));
  });

  document.querySelectorAll(".lang-btn").forEach((btn) => {
    const active = btn.getAttribute("data-lang") === currentLang;
    btn.classList.toggle("is-active", active);
    btn.setAttribute("aria-pressed", active ? "true" : "false");
  });

  const toggleBtn = document.getElementById("menu-toggle");
  if (toggleBtn) {
    const isOpen = toggleBtn.getAttribute("aria-expanded") === "true";
    toggleBtn.setAttribute("aria-label", t(isOpen ? "aria_menu_close" : "aria_menu_open"));
  }

  updateReleaseLabels();
}

function initLangSwitcher() {
  document.querySelectorAll(".lang-btn").forEach((btn) => {
    btn.addEventListener("click", () => {
      applyLang(btn.getAttribute("data-lang"));
    });
  });
  applyLang(currentLang);
}

function parseSemver(tag) {
  const match = String(tag || "").trim().match(/^v?(\d+)\.(\d+)\.(\d+)/i);
  if (!match) return null;
  return [Number(match[1]), Number(match[2]), Number(match[3])];
}

function isVersionAtLeast(candidateTag, minTag) {
  const a = parseSemver(candidateTag);
  const b = parseSemver(minTag);
  if (!a || !b) return true;
  for (let i = 0; i < 3; i += 1) {
    if (a[i] !== b[i]) return a[i] > b[i];
  }
  return true;
}

function detectRepo() {
  const host = window.location.hostname || "";
  const pathParts = (window.location.pathname || "/").split("/").filter(Boolean);

  if (host.endsWith(".github.io")) {
    const owner = host.replace(/\.github\.io$/, "");
    const repo = pathParts.length > 0 ? pathParts[0] : GITHUB_REPO;
    return { owner, repo };
  }
  return { owner: GITHUB_OWNER, repo: GITHUB_REPO };
}

function formatBytes(bytes) {
  if (!Number.isFinite(bytes) || bytes <= 0) return "";
  if (bytes < 1024 * 1024) {
    return `${Math.round(bytes / 1024)} ${t("unit_kb")}`;
  }
  return `${(bytes / (1024 * 1024)).toFixed(1)} ${t("unit_mb")}`;
}

async function loadLatestRelease() {
  const { owner, repo } = detectRepo();
  const repoUrl = `https://github.com/${owner}/${repo}`;
  const fallbackReleaseUrl = `${repoUrl}/releases/latest`;

  const navRepo = document.getElementById("nav-repo");
  const mobileNavRepo = document.getElementById("mobile-nav-repo");
  const footerRepo = document.getElementById("footer-repo");
  const footerIssues = document.getElementById("footer-issues");
  const btnWin = document.getElementById("btn-win");
  const btnAndroid = document.getElementById("btn-android");
  const versionBadge = document.getElementById("version-badge");

  if (navRepo) navRepo.href = repoUrl;
  if (mobileNavRepo) mobileNavRepo.href = repoUrl;
  if (footerRepo) footerRepo.href = repoUrl;
  if (footerIssues) footerIssues.href = `${repoUrl}/issues`;
  updateReleaseLabels();

  if (!btnWin && !btnAndroid && !versionBadge) {
    return;
  }

  try {
    const resp = await fetch(`https://api.github.com/repos/${owner}/${repo}/releases/latest`, {
      headers: { Accept: "application/vnd.github+json" },
    });
    if (!resp.ok) return;

    const release = await resp.json();
    if (!release.tag_name || !isVersionAtLeast(release.tag_name, DEFAULT_VERSION)) {
      return;
    }

    latestReleaseState.tagName = release.tag_name;

    const releaseUrl = release.html_url || fallbackReleaseUrl;
    if (btnWin) btnWin.href = releaseUrl;
    if (btnAndroid) btnAndroid.href = releaseUrl;

    const assets = Array.isArray(release.assets) ? release.assets : [];
    const exeAsset = assets.find((a) => typeof a.name === "string" && a.name.toLowerCase().endsWith(".exe"));
    const apkAsset = assets.find((a) => typeof a.name === "string" && a.name.toLowerCase().endsWith(".apk"));

    if (exeAsset && btnWin) {
      btnWin.href = exeAsset.browser_download_url;
      latestReleaseState.winBytes = exeAsset.size;
    }

    if (apkAsset && btnAndroid) {
      btnAndroid.href = apkAsset.browser_download_url;
      latestReleaseState.androidBytes = apkAsset.size;
    }

    updateReleaseLabels();
  } catch (_) {
    // Fallback URLs remain active
  }
}

function initMobileMenu() {
  const toggleBtn = document.getElementById("menu-toggle");
  const mobileMenu = document.getElementById("mobile-menu");
  if (!toggleBtn || !mobileMenu) return;

  const setOpen = (open) => {
    toggleBtn.classList.toggle("is-open", open);
    toggleBtn.setAttribute("aria-expanded", open ? "true" : "false");
    toggleBtn.setAttribute("aria-label", t(open ? "aria_menu_close" : "aria_menu_open"));
    mobileMenu.classList.toggle("is-open", open);
    mobileMenu.hidden = !open;
  };

  toggleBtn.addEventListener("click", () => {
    const isOpen = toggleBtn.getAttribute("aria-expanded") === "true";
    setOpen(!isOpen);
  });

  mobileMenu.querySelectorAll("a").forEach((link) => {
    link.addEventListener("click", () => setOpen(false));
  });

  document.addEventListener("click", (e) => {
    if (toggleBtn.getAttribute("aria-expanded") !== "true") return;
    const header = toggleBtn.closest(".topbar");
    if (header && !header.contains(e.target)) {
      setOpen(false);
    }
  });

  document.addEventListener("keydown", (e) => {
    if (e.key === "Escape" && toggleBtn.getAttribute("aria-expanded") === "true") {
      setOpen(false);
    }
  });

  window.addEventListener("resize", () => {
    if (window.innerWidth > 768 && toggleBtn.getAttribute("aria-expanded") === "true") {
      setOpen(false);
    }
  });
}

document.addEventListener("DOMContentLoaded", () => {
  initLangSwitcher();
  initMobileMenu();
  loadLatestRelease();
});
