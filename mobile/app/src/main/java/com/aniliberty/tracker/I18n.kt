package com.aniliberty.tracker

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView

/**
 * Lightweight RU/EN localization and winter UI preferences (snow toggle, seamless reopen target).
 */
object I18n {
    private const val PREFS = "aniliberty_ui_prefs"
    private const val KEY_LANG = "app_lang"
    private const val KEY_SNOW = "snow_enabled"
    private const val KEY_REOPEN = "reopen_after_lang"

    @Volatile
    private var currentLang: String = "ru"

    @Volatile
    private var snowEnabled: Boolean = true

    fun init(ctx: Context) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = p.getString(KEY_LANG, "ru") ?: "ru"
        currentLang = if (raw.equals("en", ignoreCase = true)) "en" else "ru"
        snowEnabled = p.getBoolean(KEY_SNOW, true)
    }

    fun lang(): String = currentLang
    fun isEn(): Boolean = currentLang == "en"

    fun setLang(ctx: Context, code: String) {
        val norm = if (code.equals("en", ignoreCase = true)) "en" else "ru"
        currentLang = norm
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_LANG, norm)
            .apply()
    }

    fun isSnowEnabled(): Boolean = snowEnabled

    fun setSnowEnabled(ctx: Context, enabled: Boolean) {
        snowEnabled = enabled
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_SNOW, enabled)
            .apply()
    }

    fun setReopenTarget(ctx: Context, target: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_REOPEN, target)
            .apply()
    }

    fun consumeReopenTarget(ctx: Context): String {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val t = p.getString(KEY_REOPEN, "").orEmpty()
        if (t.isNotEmpty()) p.edit().remove(KEY_REOPEN).apply()
        return t
    }

    fun tr(ru: String, en: String): String = if (isEn()) en else ru

    private val genreEn: Map<String, String> = mapOf(
        "Все жанры" to "All genres",
        "Экшен" to "Action",
        "Приключения" to "Adventure",
        "Комедия" to "Comedy",
        "Драма" to "Drama",
        "Фэнтези" to "Fantasy",
        "Романтика" to "Romance",
        "Фантастика" to "Sci-Fi",
        "Сверхъестественное" to "Supernatural",
        "Повседневность" to "Slice of Life",
        "Триллер" to "Thriller",
        "Ужасы" to "Horror",
        "Детектив" to "Mystery",
        "Тайна" to "Mystery",
        "Психологическое" to "Psychological",
        "Спорт" to "Sports",
        "Меха" to "Mecha",
        "Музыка" to "Music",
        "Школа" to "School",
        "Исекай" to "Isekai",
        "Сёнен" to "Shounen",
        "Сэйнэн" to "Seinen",
        "Сёдзё" to "Shoujo",
        "Сёнен-ай" to "Shounen Ai",
        "Сёдзё-ай" to "Shoujo Ai",
        "Дзёсэй" to "Josei",
        "Исторический" to "Historical",
        "Военное" to "Military",
        "Пародия" to "Parody",
        "Игры" to "Game",
        "Демоны" to "Demons",
        "Магия" to "Magic",
        "Вампиры" to "Vampires",
        "Космос" to "Space",
        "Боевые искусства" to "Martial Arts",
        "Самураи" to "Samurai",
        "Суперсила" to "Super Power",
        "Гарем" to "Harem",
        "Этти" to "Ecchi",
        "Гурман" to "Gourmet",
        "Работа" to "Workplace",
        "Детское" to "Kids",
        "Безумие" to "Avant Garde",
        "Авангард" to "Avant Garde",
        "Машины" to "Cars",
        "Полиция" to "Police",
        "Саспенс" to "Suspense",
        "ТВ" to "TV",
        "Фильм" to "Movie",
        "Спешл" to "Special",
        "Клип" to "Music",
        "Приквел" to "Prequel",
        "Сиквел" to "Sequel",
        "Ответвление" to "Side story",
        "Спин-офф" to "Spin-off",
        "Основа" to "Parent story",
        "Полная история" to "Full story",
        "Рекап" to "Summary",
        "Альт. сеттинг" to "Alt. setting",
        "Альт. версия" to "Alt. version",
        "Персонажи" to "Character",
        "Связано" to "Related"
    )

    fun translateGenre(genre: String): String {
        if (!isEn() || genre.isEmpty()) return genre
        return genreEn[genre.trim()] ?: t(genre)
    }

    private val exactEn: Map<String, String> = mapOf(
        // Top & navigation
        "Мой список" to "My List",
        "Поиск" to "Search",
        "Календарь" to "Calendar",
        "📅 Календарь" to "📅 Calendar",
        "Загрузки" to "Downloads",
        "📥 Загрузки" to "📥 Downloads",
        "Скачать" to "Download",
        "⬇ Скачать" to "⬇ Download",
        "Сжимать видео (экономия места)" to "Compress video (save space)",
        "Автопереход" to "Auto-next",
        "Автопропуск OP" to "Auto-skip OP",
        "↺ Сначала" to "↺ Start over",
        "Очередь загрузок" to "Download queue",
        "Очистить завершённые" to "Clear finished",
        "Загрузок пока нет" to "No downloads yet",
        "В очереди" to "Queued",
        "Подготовка..." to "Resolving...",
        "Скачивание..." to "Downloading...",
        "Сжатие..." to "Compressing...",
        "Завершено" to "Completed",
        "Отменено" to "Cancelled",
        "Статистика" to "Statistics",
        "📊 Статистика" to "📊 Statistics",
        "Онгоинги" to "Ongoings",
        "📡 Онгоинги" to "📡 Ongoings",
        "Рулетка" to "Roulette",
        "🎲 Рулетка" to "🎲 Roulette",
        "🎲 Случайный тайтл" to "🎲 Random title",
        "Фильтр: Все" to "Filter: All",
        "Фильтр: ≤13 серий" to "Filter: ≤13 eps",
        "Друзья" to "Friends",
        "👥 Друзья" to "👥 Friends",
        "👥 Друзья и активность" to "👥 Friends",
        "Профиль" to "Profile",
        "👤 Профиль" to "👤 Profile",
        "👤 Профиль и подписка" to "👤 Profile & Subscription",
        "Войти" to "Sign In",
        "Регистрация" to "Sign Up",
        "Вход / Регистрация" to "Sign In / Register",
        "Войти / Облако" to "Sign In / Cloud",
        "✨ Войти / Облако" to "✨ Sign In / Cloud",
        "Аккаунт / Облако" to "Account / Cloud",
        "Скрывать статус \"Смотрю сейчас\" (режим невидимки)" to "Hide \"Watching now\" status (ghost mode)",
        "Друзья будут видеть «Статус просмотра скрыт» вместо текущего аниме и серии." to "Friends will see \"Watching status hidden\" instead of your current anime and episode.",
        "Анимированная рамка аватара (видна друзьям):" to "Animated avatar frame (visible to friends):",
        "2. Подключить аккаунт Shikimori" to "2. Connect Shikimori account",
        "1 мес" to "1 mo",
        "3 мес" to "3 mo",
        "6 мес" to "6 mo",
        "30 дн." to "30 d.",
        "90 дн." to "90 d.",
        "180 дн." to "180 d.",
        "365 дн." to "365 d.",
        "Сорт: По дате добавления ▾" to "Sort: Date added ▾",
        "Сорт: По оценке (10 → 1) ▾" to "Sort: Rating (10 → 1) ▾",
        "Сорт: По названию (А–Я) ▾" to "Sort: Title (A–Z) ▾",
        "Сорт: По году выхода ▾" to "Sort: Year (newest) ▾",
        "Жанр: Все жанры ▾" to "Genre: All genres ▾",
        "Войти / Облако" to "Sign In / Cloud",
        "⬆ Обновить" to "⬆ Update",
        "← Назад" to "← Back",
        "← К друзьям" to "← Back to friends",
        "Закрыть" to "Close",
        "Отмена" to "Cancel",
        "Сохранить" to "Save",
        "Удалить" to "Delete",
        "🗑 Удалить" to "🗑 Delete",
        "✕ Убрать" to "✕ Remove",
        "Удалить навсегда" to "Delete permanently",
        "Принять" to "Accept",
        "Отклонить" to "Decline",
        "Отменить" to "Cancel",
        "Найти" to "Find",
        "Открыть" to "Open",
        "Отправить" to "Send",
        "Обновить" to "Refresh",
        "↻ Обновить" to "↻ Refresh",
        "↻ Обновление..." to "↻ Updating...",
        "↻ Обновить данные" to "↻ Refresh data",
        "Повторить" to "Retry",
        "Готово" to "Done",
        "Подтвердить" to "Confirm",
        "Активировать" to "Redeem",
        "Нет обложки" to "No cover",
        "Оценка:" to "Rating:",
        // Statuses & sort
        "Все" to "All",
        "Все жанры" to "All genres",
        "Смотрю" to "Watching",
        "В планах" to "Planned",
        "Просмотрено" to "Completed",
        "Брошено" to "Dropped",
        "По дате добавления" to "Date added",
        "По дате добавления (новые)" to "Date added (newest)",
        "По оценке (10 → 1)" to "Rating (10 → 1)",
        "По названию (А–Я)" to "Title (A–Z)",
        "По году выхода" to "Year (newest)",
        "Сортировка" to "Sort",
        "Жанр" to "Genre",
        "Новая серия!" to "New episode!",
        "Сезон завершён! Перенесено в «Просмотрено»" to "Season completed! Moved to Completed",
        "Удалено из списка" to "Removed from list",
        "Список пока пуст" to "Your list is empty",
        "В этой категории пока нет тайтлов" to "No titles in this category yet",
        "Введите от 3 символов (или ссылку Shikimori / AniLiberty) в строку поиска сверху." to "Enter at least 3 characters (or a Shikimori / AniLiberty URL) in the search bar above.",
        "▶ Продолжить просмотр" to "▶ Continue watching",
        "Автосинхронизация" to "Auto-sync",
        "Синхронизация..." to "Syncing...",
        "Сохранение в облако..." to "Saving to cloud...",
        "Собранo" to "Total",
        // Import / Export
        "📦 Импорт / Экспорт ▾" to "📦 Import / Export ▾",
        "🌸 Импорт со Shikimori" to "🌸 Import from Shikimori",
        "🌸 Экспорт для Shikimori (.json)" to "🌸 Export for Shikimori (.json)",
        "💾 Полный бэкап (.json)" to "💾 Full backup (.json)",
        "📂 Восстановить из .json" to "📂 Restore from .json",
        "Сохранить в .txt" to "Save to .txt",
        "Загрузить из .txt" to "Load from .txt",
        "Список успешно сохранён в .txt" to "List saved to .txt",
        "Полный бэкап сохранён в .json" to "Full backup saved to .json",
        "Новых тайтлов не найдено" to "No new titles found",
        // Auth & 2FA
        "Облачная синхронизация" to "Cloud Sync",
        "Синхронизировать" to "Sync",
        "Выйти из аккаунта" to "Sign Out",
        "Удалить аккаунт" to "Delete Account",
        "🗑 Удалить аккаунт" to "🗑 Delete Account",
        "Пароль" to "Password",
        "Зарегистрироваться" to "Sign Up",
        "Забыли пароль?" to "Forgot password?",
        "Войдите в аккаунт" to "Please sign in",
        "Сначала войдите в аккаунт" to "Please sign in first",
        "Вход отменён" to "Sign in cancelled",
        "Вход выполнен успешно" to "Signed in successfully",
        "Введите Email и пароль." to "Enter Email and password.",
        "Введите почту в поле Email для сброса пароля." to "Enter your email address in the Email field to reset your password.",
        "Письмо для сброса пароля отправлено на указанную почту" to "Password reset email sent to your inbox",
        "Облако обновлено" to "Cloud updated",
        "Облако синхронизировано" to "Cloud synced",
        "Список актуален" to "List is up to date",
        "🔐 Подтверждение входа (2FA)" to "🔐 Two-Factor Verification (2FA)",
        "Для входа в аккаунт введите 6-значный код, отправленный в Telegram" to "Enter the 6-digit code sent to your Email / Telegram to sign in",
        "Для входа в аккаунт введите 6-значный код, отправленный на Email / в Telegram" to "Enter the 6-digit code sent to your Email / Telegram to sign in",
        "Для подтверждения действия введите 6-значный код, отправленный в Telegram" to "Enter the 6-digit code sent to your Email / Telegram to confirm this action",
        "Для подтверждения действия введите 6-значный код, отправленный на Email / в Telegram" to "Enter the 6-digit code sent to your Email / Telegram to confirm this action",
        "Код из Telegram (6 цифр)" to "Verification code (6 digits)",
        "Код подтверждения (6 цифр)" to "Verification code (6 digits)",
        "Доверять этому устройству 30 дней" to "Trust this device for 30 days",
        "Отправка 2FA-кода в Telegram..." to "Sending 2FA code...",
        "Отправка 2FA-кода на Email / в Telegram..." to "Sending 2FA code to Email / Telegram...",
        "6-значный код отправлен в Telegram (действует 3 минуты)." to "6-digit code sent (valid for 3 minutes).",
        "6-значный код отправлен на Email / в Telegram (действует 3 минуты)." to "6-digit code sent to Email / Telegram (valid for 3 minutes).",
        "Введите 6-значный цифровой код из Telegram." to "Enter the 6-digit numeric code.",
        "Введите 6-значный цифровой код." to "Enter the 6-digit numeric code.",
        "Проверка кода..." to "Verifying code...",
        "Отправить код повторно" to "Resend code",
        "2FA подтверждена. Добро пожаловать!" to "2FA verified. Welcome!",
        // Profile & Settings
        "Ваш никнейм" to "Your nickname",
        "📷 Загрузить аватар" to "📷 Upload avatar",
        "📋 Копировать" to "📋 Copy",
        "Код друга скопирован" to "Friend code copied",
        "Никнейм сохранён" to "Nickname saved",
        "Никнейм сохранён локально" to "Nickname saved locally",
        "Аватар сохранён" to "Avatar saved",
        "Аватар сохранён локально" to "Avatar saved locally",
        "Профиль обновлён." to "Profile updated.",
        "Оплата получена! Подписка активна." to "Payment received! Subscription is active.",
        "Оплата пока не найдена." to "Payment not found yet.",
        "Подписка не активна. Premium отключает рекламу перед сериями." to "No active subscription. Premium removes pre-roll ads.",
        "Действует: навсегда" to "Valid: forever",
        "Подписка активна • реклама отключена" to "Subscription active • ads disabled",
        "Вы не вошли в аккаунт — войдите, чтобы сохранять профиль в облаке" to "Not signed in — sign in to save your profile in the cloud",
        "⚙ Настройки" to "⚙ Settings",
        "❄ Падающий снег" to "❄ Falling snow",
        "Показывать анимацию снега поверх интерфейса." to "Show falling snow animation over the interface.",
        "Падающий снег: ВКЛ" to "Falling snow: ON",
        "Падающий снег: ВЫКЛ" to "Falling snow: OFF",
        "Пользуйся с удовольствием :)" to "Enjoy! :)",
        "🔔 Уведомлять в Telegram о новых сериях" to "🔔 Notify in Telegram about new episodes",
        "Уведомлять в Telegram о новых сериях" to "Notify in Telegram about new episodes",
        "🎟 Активировать промокод" to "🎟 Redeem promo code",
        "Активировать промокод" to "Redeem promo code",
        "🌸 Синхронизация со Shikimori (OAuth2)" to "🌸 Shikimori Sync (OAuth2)",
        "Синхронизация со Shikimori (OAuth2)" to "Shikimori Sync (OAuth2)",
        "При +1 серии, смене статуса или завершении серии прогресс автоматически отправляется в Shikimori (user_rates)." to "On +1 episode, status change, or episode completion, progress is automatically sent to Shikimori (user_rates).",
        "🔄 Обновить токен" to "🔄 Refresh token",
        "Отвязать Shikimori" to "Disconnect Shikimori",
        "1. Открыть авторизацию Shikimori" to "1. Open Shikimori authorization",
        "2. Подключить" to "2. Connect",
        "Код авторизации OAuth" to "OAuth authorization code",
        "Аккаунт Shikimori отвязан" to "Shikimori account disconnected",
        "🔒 Политика конфиденциальности" to "🔒 Privacy Policy",
        "✨ Оформить / Продлить в Telegram" to "✨ Subscribe / Renew in Telegram",
        "🔄 Проверить статус подписки" to "🔄 Check subscription status",
        "🎨 Персонализация Premium" to "🎨 Premium Personalization",
        "🔒 Требуется Premium" to "🔒 Premium Required",
        "Акцентный цвет интерфейса:" to "Interface accent color:",
        "Стандартный" to "Default",
        "Киберпанк" to "Cyberpunk",
        "Изумрудный" to "Emerald",
        "Золотой" to "Gold",
        "Без рамки" to "No frame",
        "Изумруд" to "Emerald",
        "Золото" to "Gold",
        "Аврора" to "Aurora",
        "1 мес." to "1 mo",
        "3 мес." to "3 mo",
        "6 мес." to "6 mo",
        "1 год" to "1 yr",
        "Специальный" to "Special",
        "Бесплатный" to "Free",
        "30 дней" to "30 days",
        "90 дней" to "90 days",
        "180 дней" to "180 days",
        "365 дней" to "365 days",
        "Навсегда" to "Forever",
        "👑 Админ-панель: Выдача подписки" to "👑 Admin Panel: Grant Subscription",
        "Выдать тариф «Специальный»" to "Grant \"Special\" plan",
        "Отозвать подписку" to "Revoke subscription",
        "🎟 Генератор промокодов" to "🎟 Promo Code Generator",
        "Лимит активаций (1 = одноразовый, 0 = ∞):" to "Max uses (1 = single-use, 0 = ∞):",
        "Введите промокод." to "Enter a promo code.",
        "Войдите в аккаунт для активации промокода." to "Sign in to redeem a promo code.",
        "Проверка промокода..." to "Checking promo code...",
        "Промокод успешно активирован!" to "Promo code redeemed successfully!",
        "Настройки Telegram-уведомлений сохранены" to "Telegram notification settings saved",
        "например, 7881379983" to "e.g. 7881379983",
        // Friends & Chat
        "🔎 Результаты поиска" to "🔎 Search results",
        "8-значный код друга (например: 48291037)" to "8-digit friend code (e.g. 48291037)",
        "У вас пока нет друзей. Введите 8-значный код друга выше!" to "No friends yet. Enter an 8-digit friend code above!",
        "💬 Чат" to "💬 Chat",
        "📋 Список друга" to "📋 Friend's list",
        "Напишите сообщение..." to "Write a message...",
        "Загрузка сообщений..." to "Loading messages...",
        "Сообщений пока нет. Напишите первым!" to "No messages yet. Say hi first!",
        "Заявка в друзья отправлена!" to "Friend request sent!",
        "Заявка принята!" to "Friend request accepted!",
        "Удалено из списка друзей" to "Removed from friends",
        "Пользователи не найдены" to "No users found",
        "Обновление списка друзей..." to "Refreshing friends list...",
        "Список друзей обновлён" to "Friends list updated",
        "Поиск пользователей..." to "Searching users...",
        "Введите ровно 8 цифр кода друга." to "Enter exactly 8 digits of a friend code.",
        "Это ваш собственный код друга." to "That is your own friend code.",
        "Нельзя добавить себя в друзья." to "You cannot add yourself as a friend.",
        "✓ Друг" to "✓ Friend",
        "⏳ Отправлено" to "⏳ Sent",
        "+ Добавить" to "+ Add",
        "+ В планах" to "+ Planned",
        "● В сети" to "● Online",
        "● Не в сети" to "● Offline",
        "Общих аниме пока не найдено." to "No shared anime found yet.",
        "У друга пока нет тайтлов во вкладке «Смотрю»." to "Your friend has no titles in Watching yet.",
        // Detail, Stats, Comments & Search
        "Поиск аниме, ссылка или ID..." to "Search anime, URL or ID...",
        "Поиск аниме, ссылка Shikimori/AniLiberty или ID..." to "Search anime, Shikimori/AniLiberty URL or ID...",
        "Открытие тайтла по ссылке / ID..." to "Opening title by URL / ID...",
        "Поиск на AniLiberty и Shikimori..." to "Searching AniLiberty & Shikimori...",
        "Ничего не найдено" to "Nothing found",
        "Загрузка описания и постера..." to "Loading description and poster...",
        "Описание отсутствует." to "No description available.",
        "Загрузка хронологии..." to "Loading chronology...",
        "🔗 Хронология и связанные релизы" to "🔗 Chronology & related releases",
        "Поделитесь мнением об этом сезоне..." to "Share your thoughts on this season...",
        "Войдите в аккаунт, чтобы оставить комментарий." to "Sign in to post a comment.",
        "Загрузка комментариев..." to "Loading comments...",
        "Комментариев пока нет. Будьте первым!" to "No comments yet. Be the first!",
        "▶ Онлайн Плеер" to "▶ Online Player",
        "▶ Онлайн-плеер" to "▶ Online Player",
        "В браузере" to "In Browser",
        "Не удалось открыть браузер" to "Could not open browser",
        "Трейлер" to "Trailer",
        "🎬 Трейлер" to "🎬 Trailer",
        "Отметить серии" to "Mark episodes",
        "✓ Отметить серии" to "✓ Mark episodes",
        "✓ Серии" to "✓ Episodes",
        "Обновить данные" to "Refresh data",
        "Данные тайтла обновлены" to "Anime data updated",
        "Не удалось обновить данные" to "Failed to refresh data",
        "Поиск аниме..." to "Search anime...",
        "Личная заметка..." to "Personal note...",
        "Личная заметка к тайтлу..." to "Personal note for this anime...",
        "★ Топ-3 любимых жанра (Смотрю и Просмотрено)" to "★ Top 3 favorite genres (Watching & Completed)",
        "Недостаточно данных о жанрах. Откройте карточки тайтлов или нажмите «↻ Обновить данные»." to "Not enough genre data. Open anime cards or click \"↻ Refresh data\".",
        "✦ Всего тайтлов" to "✦ Total titles",
        "▶ Просмотрено серий и время" to "▶ Episodes watched & time",
        "PiP недоступен на этом устройстве" to "PiP is unavailable on this device",
        // Errors
        "Пользователь с такой почтой не найден." to "No account found with this email.",
        "Неверный пароль." to "Incorrect password.",
        "Неверный Email или пароль." to "Invalid email or password.",
        "Этот Email уже зарегистрирован." to "This email is already registered.",
        "Некорректный формат Email." to "Invalid email format.",
        "Пароль слишком слабый (минимум 6 символов)." to "Password is too weak (at least 6 characters).",
        "Аккаунт отключён." to "Account is disabled.",
        "Слишком много попыток. Попробуйте позже." to "Too many attempts. Please try again later.",
        "Firebase не настроен." to "Firebase is not configured.",
        "Shikimori ID не найден" to "Shikimori ID not found",
        "Код авторизации OAuth" to "OAuth authorization code",
        "2. Подключить аккаунт Shikimori" to "2. Connect Shikimori account",
        "1. Открыть авторизацию Shikimori" to "1. Open Shikimori authorization",
        "🎨 Персонализация Premium" to "🎨 Premium Personalization",
        "Акцентный цвет интерфейса:" to "Interface accent color:",
        "Анимированная рамка аватара (видна друзьям):" to "Animated avatar frame (visible to friends):",
        "Без рамки" to "No frame",
        "Киберпанк" to "Cyberpunk",
        "Изумруд" to "Emerald",
        "Золото" to "Gold",
        "Золотой" to "Gold",
        "Аврора" to "Aurora",
        "1 мес." to "1 mo",
        "3 мес." to "3 mo",
        "6 мес." to "6 mo",
        "1 год" to "1 yr",
        "1 мес" to "1 mo",
        "3 мес" to "3 mo",
        "6 мес" to "6 mo",
        "✨ Оформить / Продлить в Telegram" to "✨ Subscribe / Renew in Telegram",
        "🔄 Проверить статус подписки" to "🔄 Check subscription status",
        "👑 Админ-панель: Выдача подписки" to "👑 Admin Panel: Grant Subscription",
        "Email пользователя" to "User email",
        "30 дн." to "30 d.",
        "90 дн." to "90 d.",
        "180 дн." to "180 d.",
        "365 дн." to "365 d.",
        "Навсегда" to "Forever",
        "Выдать тариф «Специальный»" to "Grant \"Special\" plan",
        "Отозвать подписку" to "Revoke subscription",
        "🎟 Генератор промокодов" to "🎟 Promo Code Generator",
        "🗑 Удалить" to "🗑 Delete",
        "Выйти из аккаунта" to "Sign Out",
        "🗑 Удалить аккаунт" to "🗑 Delete Account",
        "Удалить аккаунт" to "Delete Account",
        "🔒 Политика конфиденциальности" to "🔒 Privacy Policy",
        "✦ Подписка Premium (без рекламы в плеере)" to "✦ Premium Subscription (ad-free player)"
    )

    fun t(raw: String): String {
        if (!isEn() || raw.isEmpty()) return raw
        exactEn[raw]?.let { return it }
        return when {
            raw.startsWith("Код друга: ") -> "Friend code: " + raw.removePrefix("Код друга: ")
                .replace("генерируется...", "generating...")
                .replace("войдите в аккаунт", "sign in")
            raw.startsWith("Ваш код друга: ") -> "Your friend code: " + raw.removePrefix("Ваш код друга: ")
                .replace("генерируется...", "generating...")
            raw.startsWith("Почта: ") -> "Email: " + raw.removePrefix("Почта: ")
            raw.startsWith("Аккаунт: ") -> "Account: " + raw.removePrefix("Аккаунт: ")
            raw.startsWith("Тариф: ") -> "Plan: " + t(raw.removePrefix("Тариф: "))
            raw.startsWith("✦ Всего: ") -> "✦ Total: " + raw.removePrefix("✦ Всего: ")
            raw.startsWith("Всего: ") -> "Total: " + raw.removePrefix("Всего: ")
            raw.startsWith("Сорт: ") -> {
                val inner = raw.removePrefix("Сорт: ").removeSuffix(" ▾")
                val suffix = if (raw.endsWith(" ▾")) " ▾" else ""
                "Sort: " + t(inner) + suffix
            }
            raw.startsWith("Жанр: ") -> {
                val inner = raw.removePrefix("Жанр: ").removeSuffix(" ▾")
                val suffix = if (raw.endsWith(" ▾")) " ▾" else ""
                "Genre: " + translateGenre(inner) + suffix
            }
            raw.startsWith("Найдено: ") -> "Found: " + raw.removePrefix("Найдено: ")
            raw.startsWith("Действует до ") -> raw
                .replace("Действует до ", "Valid until ")
                .replace("осталось дней:", "days left:")
            raw.startsWith("🔥 Ударный режим: ") -> "🔥 Streak: " + raw.removePrefix("🔥 Ударный режим: ").replace(" дн.", " d.")
            raw.startsWith("Автосинхронизация • ") -> "Auto-sync • " + raw.removePrefix("Автосинхронизация • ")
            raw.startsWith("Офлайн (") -> "Offline (" + t(raw.removePrefix("Офлайн (").removeSuffix(")")) + ")"
            raw.startsWith("💬 Комментарии к этому сезону (") -> "💬 Comments for this season (" + raw.removePrefix("💬 Комментарии к этому сезону (")
            raw.startsWith("✦ Мои друзья (") -> "✦ My friends (" + raw.removePrefix("✦ Мои друзья (")
            raw.startsWith("📩 Входящие заявки (") -> "📩 Incoming requests (" + raw.removePrefix("📩 Входящие заявки (")
            raw.startsWith("⏳ Исходящие заявки (") -> "⏳ Outgoing requests (" + raw.removePrefix("⏳ Исходящие заявки (")
            raw.startsWith("📋 Список (") -> "📋 List (" + raw.removePrefix("📋 Список (")
            raw.startsWith("Список: ") -> "List: " + raw.removePrefix("Список: ")
            raw.startsWith("Продолжить с ") -> "Continue ep " + raw.removePrefix("Продолжить с ").replace(" серии", "")
            raw.startsWith("Серия ") -> "Ep " + raw.removePrefix("Серия ")
            raw.startsWith("⏱ Остановились: Серия ") -> "⏱ Paused at: Ep " + raw.removePrefix("⏱ Остановились: Серия ")
            raw.endsWith(" тайтл.") -> raw.removeSuffix(" тайтл.") + " titles"
            raw.endsWith(" сер.") -> raw.removeSuffix(" сер.") + " eps"
            raw.endsWith(" эп.") -> raw.removeSuffix(" эп.") + " ep."
            raw.startsWith("Экспорт для Shikimori: сохранено ") ->
                "Shikimori export: saved " + raw.removePrefix("Экспорт для Shikimori: сохранено ")
                    .replace("пропущено без Shikimori ID:", "skipped without Shikimori ID:")
            raw.startsWith("Импорт со Shikimori: ") ->
                "Shikimori import: " + raw.removePrefix("Импорт со Shikimori: ")
                    .replace("добавлено", "added").replace("обновлено", "updated")
            raw.startsWith("Восстановлено из .json: ") ->
                "Restored from .json: " + raw.removePrefix("Восстановлено из .json: ")
                    .replace("добавлено", "added").replace("обновлено", "updated")
            raw.startsWith("Импортировано новых тайтлов: ") ->
                "Imported new titles: " + raw.removePrefix("Импортировано новых тайтлов: ")
            raw.startsWith("Добавлено в «В планах»: ") ->
                "Added to Planned: " + raw.removePrefix("Добавлено в «В планах»: ")
            raw.startsWith("Все (") -> "All (" + raw.removePrefix("Все (")
            raw.startsWith("Смотрю (") -> "Watching (" + raw.removePrefix("Смотрю (")
            raw.startsWith("В планах (") -> "Planned (" + raw.removePrefix("В планах (")
            raw.startsWith("Просмотрено (") -> "Completed (" + raw.removePrefix("Просмотрено (")
            raw.startsWith("Брошено (") -> "Dropped (" + raw.removePrefix("Брошено (")
            raw.startsWith("Затрачено времени") -> raw
                .replace("Затрачено времени (~24 мин/серия):", "Time spent (~24 min/ep):")
                .replace(" ч.", " h")
                .replace(" дн.", " d")
            else -> raw
        }
    }

    /** Recursively translates TextView texts and EditText hints when English mode is enabled. */
    fun applyToViewTree(root: View?) {
        if (root == null || !isEn()) return
        if (root is EditText) {
            val h = root.hint?.toString()
            if (!h.isNullOrEmpty()) {
                val th = t(h)
                if (th != h) root.hint = th
            }
        } else if (root is TextView) {
            val cur = root.text?.toString()
            if (!cur.isNullOrEmpty()) {
                val trText = t(cur)
                if (trText != cur) root.text = trText
            }
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                applyToViewTree(root.getChildAt(i))
            }
        }
    }
}
