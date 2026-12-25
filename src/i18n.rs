use std::borrow::Cow;
use std::sync::atomic::{AtomicU8, Ordering};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Lang {
    Ru,
    En,
}

impl Lang {
    pub fn from_code(raw: &str) -> Self {
        if raw.trim().eq_ignore_ascii_case("en") {
            Self::En
        } else {
            Self::Ru
        }
    }

    pub fn code(self) -> &'static str {
        match self {
            Self::Ru => "ru",
            Self::En => "en",
        }
    }
}

static CURRENT_LANG: AtomicU8 = AtomicU8::new(0); // 0 = Ru, 1 = En

pub fn set_lang(lang: Lang) {
    CURRENT_LANG.store(
        match lang {
            Lang::Ru => 0,
            Lang::En => 1,
        },
        Ordering::Relaxed,
    );
}

pub fn current_lang() -> Lang {
    if CURRENT_LANG.load(Ordering::Relaxed) == 1 {
        Lang::En
    } else {
        Lang::Ru
    }
}

pub fn is_en() -> bool {
    current_lang() == Lang::En
}

#[allow(dead_code)]
pub fn lang_code() -> &'static str {
    current_lang().code()
}

#[inline]
pub fn tr(ru: &'static str, en: &'static str) -> &'static str {
    if is_en() {
        en
    } else {
        ru
    }
}

/// Translates Russian anime genre names into English when `Lang::En` is active.
pub fn translate_genre(genre: &str) -> Cow<'_, str> {
    if !is_en() || genre.is_empty() {
        return Cow::Borrowed(genre);
    }
    let key = genre.trim();
    let mapped = match key {
        "Все жанры" => "All genres",
        "Экшен" => "Action",
        "Приключения" => "Adventure",
        "Комедия" => "Comedy",
        "Драма" => "Drama",
        "Фэнтези" => "Fantasy",
        "Романтика" => "Romance",
        "Фантастика" => "Sci-Fi",
        "Сверхъестественное" => "Supernatural",
        "Повседневность" => "Slice of Life",
        "Триллер" => "Thriller",
        "Ужасы" => "Horror",
        "Детектив" => "Mystery",
        "Тайна" => "Mystery",
        "Психологическое" => "Psychological",
        "Спорт" => "Sports",
        "Меха" => "Mecha",
        "Музыка" => "Music",
        "Школа" => "School",
        "Исекай" => "Isekai",
        "Сёнен" => "Shounen",
        "Сэйнэн" => "Seinen",
        "Сёдзё" => "Shoujo",
        "Сёнен-ай" => "Shounen Ai",
        "Сёдзё-ай" => "Shoujo Ai",
        "Дзёсэй" => "Josei",
        "Исторический" => "Historical",
        "Военное" => "Military",
        "Пародия" => "Parody",
        "Игры" => "Game",
        "Демоны" => "Demons",
        "Магия" => "Magic",
        "Вампиры" => "Vampires",
        "Космос" => "Space",
        "Боевые искусства" => "Martial Arts",
        "Самураи" => "Samurai",
        "Суперсила" => "Super Power",
        "Гарем" => "Harem",
        "Этти" => "Ecchi",
        "Гурман" => "Gourmet",
        "Работа" => "Workplace",
        "Детское" => "Kids",
        "Безумие" => "Avant Garde",
        "Авангард" => "Avant Garde",
        "Машины" => "Cars",
        "Полиция" => "Police",
        "Боевой" => "Action",
        "Саспенс" => "Suspense",
        "ТВ" => "TV",
        "Фильм" => "Movie",
        "Спешл" => "Special",
        "Клип" => "Music",
        "Приквел" => "Prequel",
        "Сиквел" => "Sequel",
        "Ответвление" => "Side story",
        "Спин-офф" => "Spin-off",
        "Основа" => "Parent story",
        "Полная история" => "Full story",
        "Рекап" => "Summary",
        "Альт. сеттинг" => "Alt. setting",
        "Альт. версия" => "Alt. version",
        "Персонажи" => "Character",
        "Связано" => "Related",
        _ => "",
    };
    if !mapped.is_empty() {
        Cow::Borrowed(mapped)
    } else {
        t(key)
    }
}

/// Translates known Russian UI strings and dynamic patterns into English when `Lang::En` is active.
pub fn t(ru: &str) -> Cow<'_, str> {
    if !is_en() || ru.is_empty() {
        return Cow::Borrowed(ru);
    }

    let exact = match ru {
        // Navigation & tabs
        "Мой список" => "My List",
        "📋 Мой список" => "📋 My List",
        "Поиск" => "Search",
        "🔎 Поиск" => "🔎 Search",
        "🔍 Поиск" => "🔍 Search",
        "📅 Календарь" => "📅 Calendar",
        "Календарь" => "Calendar",
        "📥 Загрузки" => "📥 Downloads",
        "Загрузки" => "Downloads",
        "⬇ Скачать" => "⬇ Download",
        "Скачать" => "Download",
        "Сжимать видео (экономия места)" => "Compress video (save space)",
        "Автопереход" => "Auto-next",
        "Автопропуск OP" => "Auto-skip OP",
        "↺ Сначала" => "↺ Start over",
        "Очередь загрузок" => "Download queue",
        "Очистить завершённые" => "Clear finished",
        "Загрузок пока нет" => "No downloads yet",
        "Откройте любой тайтл и нажмите «Скачать», чтобы смотреть серии офлайн." => {
            "Open any anime and click Download to watch episodes offline."
        }
        "В очереди" => "Queued",
        "Подготовка..." => "Resolving...",
        "Скачивание..." => "Downloading...",
        "Сжатие..." => "Compressing...",
        "Завершено" => "Completed",
        "Отменено" => "Cancelled",
        "📊 Статистика" => "📊 Statistics",
        "Статистика" => "Statistics",
        "📡 Онгоинги" => "📡 Ongoings",
        "Онгоинги" => "Ongoings",
        "🎲 Рулетка" => "🎲 Roulette",
        "Рулетка" => "Roulette",
        "🎲 Рулетка «Запланировано»" => "🎲 Planned Roulette",
        "🎲 Случайный тайтл" => "🎲 Random title",
        "🎲 Крутить ещё" => "🎲 Spin again",
        "✨ Выпало аниме!" => "✨ Selected anime!",
        "🎰 Крутим рулетку..." => "🎰 Spinning...",
        "▶ Смотреть сейчас" => "▶ Watch now",
        "Фильтр:" => "Filter:",
        "Короткие до 13 серий" => "Short (up to 13 eps)",
        "Фильтр: ≤13 серий" => "Filter: ≤13 eps",
        "Фильтр: Все" => "Filter: All",
        "Переключить фильтр рулетки: Все / Короткие до 13 серий" => {
            "Toggle roulette filter: All / Short up to 13 eps"
        }
        "В списке «В планах» нет коротких тайтлов (до 13 серий)." => {
            "No short titles (up to 13 eps) in Planned list."
        }
        "Список «В планах» пуст." => "Planned list is empty.",
        "👥 Друзья" => "👥 Friends",
        "Друзья" => "Friends",
        "👥 Друзья и активность" => "👥 Friends",
        "Профиль" => "Profile",
        "👤 Профиль" => "👤 Profile",
        "👤 Профиль и подписка" => "👤 Profile & Subscription",
        "Открыть профиль и подписку" => "Open profile and subscription",
        "Войти" => "Sign In",
        "Войти / Аккаунт" => "Sign In / Account",
        "✨ Войти / Облако" => "✨ Sign In / Cloud",
        "Назад" => "Back",
        "← Назад" => "← Back",
        "← К друзьям" => "← Back to friends",
        "Закрыть" => "Close",
        "Отмена" => "Cancel",
        "Сохранить" => "Save",
        "Удалить" => "Delete",
        "🗑 Удалить" => "🗑 Delete",
        "✕ Убрать" => "✕ Remove",
        "Удалить навсегда" => "Delete permanently",
        "Принять" => "Accept",
        "Отклонить" => "Decline",
        "Отменить" => "Cancel",
        "Найти" => "Find",
        "Открыть" => "Open",
        "Отправить" => "Send",
        "Обновить" => "Refresh",
        "↻ Обновить" => "↻ Refresh",
        "↻ Загрузка..." => "↻ Loading...",
        "↻ Обновление..." => "↻ Updating...",
        "↻ Обновить данные" => "↻ Refresh data",
        "Повторить" => "Retry",
        "Готово" => "Done",
        "Ок" => "OK",
        "Подтвердить" => "Confirm",
        "Автообновление" => "Auto-update",
        "Привязать и обновить" => "Link & refresh",
        "↻ Обновить данные / Привязать Shikimori" => "↻ Refresh data / Link Shikimori",
        "Вставьте ссылку на Shikimori, ID (например 51716) или уточните название:" => {
            "Paste a Shikimori link, ID (e.g. 51716), or refine the title:"
        }

        // Main window controls & sorting
        "Всего" => "Total",
        "Автосинхронизация" => "Auto-sync",
        "Синхронизация..." => "Syncing...",
        "Сохранение в облако..." => "Saving to cloud...",
        "Сортировка:" => "Sort:",
        "По дате добавления (новые)" => "Date added (newest)",
        "По оценке (10 → 1)" => "Rating (10 → 1)",
        "По названию (А–Я)" => "Title (A–Z)",
        "По году выхода" => "Year (newest)",
        "Жанр:" => "Genre:",
        "Все жанры" => "All genres",
        "Поиск аниме, ссылка Shikimori/AniLiberty или ID..." => {
            "Search anime, Shikimori/AniLiberty URL or ID..."
        }
        "Поиск аниме..." => "Searching anime...",
        "Очистить поиск" => "Clear search",
        "Ничего не найдено" => "Nothing found",
        "Список пока пуст" => "Your list is empty",
        "В этой категории пока нет тайтлов" => "No titles in this category yet",
        "Введите от 3 символов (или ссылку Shikimori / AniLiberty) в строку поиска сверху." => {
            "Enter at least 3 characters (or a Shikimori / AniLiberty URL) in the search bar above."
        }
        "▶ Продолжить просмотр" => "▶ Continue watching",
        "Новая серия!" => "New episode!",
        "Добавить +1 просмотренную серию" => "Add +1 watched episode",
        "Нет обложки" => "No cover",
        "Сезон завершён! Перенесено в «Просмотрено»" => "Season completed! Moved to Completed",
        "Оценка:" => "Rating:",
        "Сбросить оценку" => "Clear rating",
        "✓ Отметить серии" => "✓ Mark episodes",
        "✓ Отметить просмотренные серии" => "✓ Mark watched episodes",
        "С 1-й по" => "From ep 1 to",
        "Отметить с 1-й по N-ю" => "Mark 1 to N",
        "Отметить все" => "Mark all",
        "Сбросить все" => "Reset all",
        "🎬 Трейлер" => "🎬 Trailer",
        "📌 Поверх окон" => "📌 Always on top",
        "Закрепить окно поверх всех окон и разрешить компактный размер" => {
            "Pin window on top of all windows and allow compact sizing"
        }
        "Режим «Поверх всех окон» включён" => "Always on top enabled",
        "Режим «Поверх всех окон» выключен" => "Always on top disabled",
        "Данные тайтла обновлены" => "Title data updated",
        "Не удалось обновить данные тайтла" => "Failed to update title data",

        // Import / Export
        "📦 Импорт / Экспорт ▾" => "📦 Import / Export ▾",
        "Сохранить в .txt" => "Save to .txt",
        "Загрузить из .txt" => "Load from .txt",
        "💾 Полный бэкап (.json)" => "💾 Full backup (.json)",
        "📂 Восстановить из .json" => "📂 Restore from .json",
        "🌸 Импорт со Shikimori" => "🌸 Import from Shikimori",
        "🌸 Импорт списка со Shikimori" => "🌸 Import list from Shikimori",
        "🌸 Экспорт для Shikimori (.json)" => "🌸 Export for Shikimori (.json)",
        "Введите никнейм (или ссылку на профиль) Shikimori:" => {
            "Enter Shikimori username (or profile URL):"
        }
        "Например: Lainy" => "e.g. Lainy",
        "Загрузить список" => "Load list",
        "Загрузка..." => "Loading...",
        "Введите никнейм пользователя Shikimori." => "Enter a Shikimori username.",
        "Текстовый файл" => "Text file",
        "Текстовые файлы" => "Text files",
        "JSON-бэкап" => "JSON backup",
        "JSON-файлы" => "JSON files",
        "Изображения" => "Images",
        "Список успешно сохранён в .txt" => "List saved to .txt",
        "Полный бэкап сохранён в .json" => "Full backup saved to .json",
        "Новых тайтлов не найдено" => "No new titles found",

        // Calendar & Stats
        "📅 Расписание выхода онгоингов" => "📅 Ongoing Release Schedule",
        "Загрузка расписания со Shikimori..." => "Loading schedule from Shikimori...",
        "Нет данных о ближайших сериях." => "No upcoming episode data.",
        "Понедельник" => "Monday",
        "Вторник" => "Tuesday",
        "Среда" => "Wednesday",
        "Четверг" => "Thursday",
        "Пятница" => "Friday",
        "Суббота" => "Saturday",
        "Воскресенье" => "Sunday",
        "Сегодня" => "Today",
        "★ Смотрю" => "★ Watching",
        "✦ Всего тайтлов" => "✦ Total titles",
        "▶ Просмотрено серий и время" => "▶ Episodes watched & time",
        "★ Топ-3 любимых жанра (Смотрю и Просмотрено)" => {
            "★ Top 3 favorite genres (Watching & Completed)"
        }
        "Недостаточно данных о жанрах. Откройте карточки тайтлов или нажмите «↻ Обновить данные»." => {
            "Not enough genre data. Open anime cards or click \"↻ Refresh data\"."
        }

        // Statuses
        "Смотрю" => "Watching",
        "В планах" => "Planned",
        "Просмотрено" => "Completed",
        "Брошено" => "Dropped",
        "Все" => "All",

        // Auth & 2FA
        "✨ Облачный аккаунт (Firebase)" => "✨ Cloud Account (Firebase)",
        "Пароль:" => "Password:",
        "Пароль" => "Password",
        "Минимум 6 символов" => "At least 6 characters",
        "Регистрация" => "Sign Up",
        "Зарегистрироваться" => "Sign Up",
        "Забыли пароль?" => "Forgot password?",
        "Синхронизировать" => "Sync",
        "Синхронизировать с облаком" => "Sync with cloud",
        "Выйти из аккаунта" => "Sign Out",
        "Удалить аккаунт" => "Delete Account",
        "🗑 Удалить аккаунт" => "🗑 Delete Account",
        "⚠ Удаление аккаунта" => "⚠ Delete Account",
        "Удаление аккаунта и данных..." => "Deleting account and data...",
        "Будут безвозвратно удалены:\n• Все списки просмотра, оценки и таймкоды;\n• Список друзей и заявки в друзья;\n• Профиль и статус подписки Premium;\n• Учётная запись Firebase и локальные данные.\n\nЭто действие невозможно отменить." => {
            "The following will be permanently deleted:\n• All watchlists, ratings, and playback timestamps;\n• Friends list and friend requests;\n• Profile and Premium subscription status;\n• Firebase account and local data.\n\nThis action cannot be undone."
        }
        "Выполняется запрос..." => "Processing request...",
        "Вы вышли из аккаунта." => "You signed out.",
        "Вход выполнен успешно" => "Signed in successfully",
        "Вход отменён." => "Sign in cancelled.",
        "Введите Email и пароль." => "Enter Email and password.",
        "Введите почту в поле Email для сброса пароля." => {
            "Enter your email address in the Email field to reset your password."
        }
        "Письмо для сброса пароля отправлено на указанную почту" => {
            "Password reset email sent to your inbox"
        }
        "Аккаунт и все облачные данные безвозвратно удалены" => {
            "Account and all cloud data permanently deleted"
        }
        "🔐 Подтверждение входа (2FA)" => "🔐 Two-Factor Verification (2FA)",
        "Для входа в аккаунт введите 6-значный код, отправленный на Email / в Telegram" => {
            "Enter the 6-digit code sent to your Email / Telegram to sign in"
        }
        "Для входа в аккаунт введите 6-значный код, отправленный в Telegram" => {
            "Enter the 6-digit code sent to your Email / Telegram to sign in"
        }
        "Для подтверждения действия введите 6-значный код, отправленный на Email / в Telegram" => {
            "Enter the 6-digit code sent to your Email / Telegram to confirm this action"
        }
        "Для подтверждения действия введите 6-значный код, отправленный в Telegram" => {
            "Enter the 6-digit code sent to your Email / Telegram to confirm this action"
        }
        "Код подтверждения (6 цифр)" => "Verification code (6 digits)",
        "Код из Telegram (6 цифр)" => "Verification code (6 digits)",
        "Доверять этому устройству 30 дней" => "Trust this device for 30 days",
        "Отправить код повторно" => "Resend code",
        "Связь с сервером 2FA..." => "Contacting 2FA server...",
        "Проверка кода..." => "Verifying code...",
        "Проверка доверенного устройства..." => "Checking trusted device...",
        "Отправка 2FA-кода..." => "Sending 2FA code...",
        "Отправка 2FA-кода в Telegram..." => "Sending 2FA code...",
        "6-значный код отправлен (действует 3 минуты)." => {
            "6-digit code sent (valid for 3 minutes)."
        }
        "6-значный код отправлен в Telegram (действует 3 минуты)." => {
            "6-digit code sent (valid for 3 minutes)."
        }
        "Введите 6-значный цифровой код." => "Enter the 6-digit numeric code.",
        "Введите 6-значный цифровой код из Telegram." => "Enter the 6-digit numeric code.",
        "2FA подтверждена. Добро пожаловать!" => "2FA verified. Welcome!",
        "Требуется 2FA-подтверждение. Отправляем код..." => "2FA verification required. Sending code...",
        "Требуется 2FA-подтверждение. Отправляем код в Telegram..." => {
            "2FA verification required. Sending code..."
        }
        "Требуется активная 2FA-сессия. Сначала пройдите подтверждение в Telegram." => {
            "Active 2FA session required. Please complete 2FA verification first."
        }

        // Profile, subscription, promo, TG, Shikimori OAuth, Admin
        "Ваш никнейм" => "Your nickname",
        "Код друга" => "Friend code",
        "Ваш код друга" => "Your friend code",
        "Код друга скопирован" => "Friend code copied",
        "📋 Копировать" => "📋 Copy",
        "📷 Загрузить аватар" => "📷 Upload avatar",
        "Профиль сохранён" => "Profile saved",
        "Настройки" => "Settings",
        "⚙ Настройки" => "⚙ Settings",
        "☁ Настройки синхронизации" => "☁ Sync settings",
        "🔒 Политика конфиденциальности" => "🔒 Privacy Policy",
        "❄ Падающий снег" => "❄ Falling snow",
        "Падающий снег: ВКЛ" => "Falling snow: ON",
        "Падающий снег: ВЫКЛ" => "Falling snow: OFF",
        "Пользуйся с удовольствием :)" => "Enjoy! :)",
        "генерируется..." => "generating...",
        "Реклама включена перед началом серии" => "Ads enabled before episodes",
        "Активна навсегда • без рекламы" => "Active forever • ad-free",
        "Подписка активна • без рекламы" => "Subscription active • ad-free",
        "🎨 Персонализация Premium" => "🎨 Premium Personalization",
        "🔒 Требуется Premium" => "🔒 Premium Required",
        "Персонализация доступна только с подпиской Premium." => {
            "Personalization is available only with a Premium subscription."
        }
        "Акцентный цвет интерфейса:" => "Interface accent color:",
        "Стандартный" => "Default",
        "Киберпанк" => "Cyberpunk",
        "Изумрудный" => "Emerald",
        "Золотой" => "Gold",
        "Анимированная градиентная рамка аватара (видна друзьям):" => {
            "Animated gradient avatar frame (visible to friends):"
        }
        "Без рамки" => "No frame",
        "Изумруд" => "Emerald",
        "Золото" => "Gold",
        "Аврора" => "Aurora",
        "✦ Подписка Premium (без рекламы в плеере)" => "✦ Premium Subscription (ad-free player)",
        "1 мес." => "1 mo",
        "3 мес." => "3 mo",
        "6 мес." => "6 mo",
        "1 год" => "1 yr",
        "✨ Оформить / Продлить в Telegram" => "✨ Subscribe / Renew in Telegram",
        "🔄 Проверить статус подписки" => "🔄 Check subscription status",
        "Страница оплаты открыта в браузере. Статус обновится автоматически." => {
            "Payment page opened in browser. Status will update automatically."
        }
        "🎟 Активировать промокод" => "🎟 Redeem promo code",
        "Активировать" => "Redeem",
        "Войдите в аккаунт для активации промокода." => "Sign in to redeem a promo code.",
        "Введите промокод." => "Enter a promo code.",
        "Проверка промокода..." => "Checking promo code...",
        "🔔 Уведомлять в Telegram о новых сериях" => "🔔 Notify in Telegram about new episodes",
        "например, 7881379983" => "e.g. 7881379983",
        "Настройки Telegram-уведомлений сохранены" => "Telegram notification settings saved",
        "👑 Админ-панель: Выдача подписки" => "👑 Admin Panel: Grant Subscription",
        "30 дней" => "30 days",
        "90 дней" => "90 days",
        "180 дней" => "180 days",
        "365 дней" => "365 days",
        "Навсегда" => "Forever",
        "Выдать тариф «Специальный»" => "Grant \"Special\" plan",
        "Отозвать подписку" => "Revoke subscription",
        "Доступ запрещён." => "Access denied.",
        "Введите корректный Email пользователя." => "Enter a valid user Email.",
        "🎟 Генератор промокодов" => "🎟 Promo Code Generator",
        "Лимит активаций (1 = одноразовый, 0 = ∞):" => "Max uses (1 = single-use, 0 = ∞):",
        "Укажите корректный лимит активаций (0 = безлимит, 1 = одноразовый)." => {
            "Enter a valid activation limit (0 = unlimited, 1 = single-use)."
        }
        "Введите промокод для удаления." => "Enter a promo code to delete.",
        "🌸 Синхронизация со Shikimori (OAuth2)" => "🌸 Shikimori Sync (OAuth2)",
        "При +1 серии, смене статуса или завершении серии прогресс автоматически отправляется в Shikimori (user_rates)." => {
            "On +1 episode, status change, or episode completion, progress is automatically sent to Shikimori (user_rates)."
        }
        "🔄 Обновить токен" => "🔄 Refresh token",
        "Отвязать Shikimori" => "Disconnect Shikimori",
        "1. Открыть авторизацию Shikimori" => "1. Open Shikimori authorization",
        "Код авторизации OAuth" => "OAuth authorization code",
        "2. Подключить" => "2. Connect",
        "Подключение Shikimori..." => "Connecting Shikimori...",
        "Обновление токена..." => "Refreshing token...",
        "Токен Shikimori обновлён" => "Shikimori token refreshed",
        "Аккаунт Shikimori отвязан" => "Shikimori account disconnected",
        "Введите Client ID приложения Shikimori (redirect_uri: urn:ietf:wg:oauth:2.0:oob)." => {
            "Enter Shikimori app Client ID (redirect_uri: urn:ietf:wg:oauth:2.0:oob)."
        }
        "Скопируйте код со страницы Shikimori и вставьте его в поле ниже." => {
            "Copy the code from the Shikimori page and paste it below."
        }
        "Сначала войдите в аккаунт." => "Please sign in first.",
        "Firebase не настроен." => "Firebase is not configured.",

        // Friends & chat
        "🔎 Результаты поиска" => "🔎 Search results",
        "У вас пока нет друзей. Введите 8-значный код друга выше!" => {
            "You have no friends yet. Enter an 8-digit friend code above!"
        }
        "8-значный код друга (например: 48291037)" => "8-digit friend code (e.g. 48291037)",
        "💬 Чат" => "💬 Chat",
        "📋 Список друга" => "📋 Friend's list",
        "✓ Уже в друзьях" => "✓ Already friends",
        "⏳ Заявка отправлена" => "⏳ Request sent",
        "+ Добавить" => "+ Add",
        "+ В планах" => "+ Planned",
        "● В сети" => "● Online",
        "● Не в сети" => "● Offline",
        "Друг" => "Friend",
        "Пользователь" => "User",
        "Обновить список друзей" => "Refresh friends list",
        "Общих аниме пока не найдено." => "No shared anime found yet.",
        "У друга пока нет тайтлов во вкладке «Смотрю»." => "Your friend has no titles in Watching yet.",
        "Напишите сообщение..." => "Write a message...",
        "Загрузка сообщений..." => "Loading messages...",
        "Сообщений пока нет. Напишите первым!" => "No messages yet. Say hi first!",
        "Заявка в друзья отправлена!" => "Friend request sent!",
        "Заявка принята!" => "Friend request accepted!",
        "Удалено из списка друзей." => "Removed from friends.",
        "Пользователи не найдены." => "No users found.",
        "Введите ровно 8 цифр кода друга." => "Enter exactly 8 digits of a friend code.",
        "Это ваш собственный код друга." => "That is your own friend code.",
        "Нельзя добавить себя в друзья." => "You cannot add yourself as a friend.",

        // Detail & player & comments
        "Заметка:" => "Note:",
        "Личная заметка к тайтлу..." => "Personal note for this anime...",
        "Загрузка описания и постера..." => "Loading description and poster...",
        "Описание отсутствует." => "No description available.",
        "🔗 Хронология и связанные релизы" => "🔗 Chronology & related releases",
        "Загрузка хронологии..." => "Loading chronology...",
        "▶ Онлайн Плеер" => "▶ Online Player",
        "В браузере" => "In Browser",
        "Обновить данные" => "Refresh data",
        "Отметить серии" => "Mark episodes",
        "Трейлер" => "Trailer",
        "💬 Комментарии к этому сезону" => "💬 Comments for this season",
        "Обновить комментарии" => "Refresh comments",
        "Поделитесь мнением об этом сезоне..." => "Share your thoughts on this season...",
        "Войдите в аккаунт, чтобы оставить комментарий." => "Sign in to post a comment.",
        "Загрузка комментариев..." => "Loading comments...",
        "Комментариев пока нет. Будьте первым!" => "No comments yet. Be the first!",
        "Удалить комментарий" => "Delete comment",
        "WebView2 недоступен. Нажмите «В браузере»." => "WebView2 unavailable. Click \"In Browser\".",
        "Список актуален" => "List is up to date",
        "Облако обновлено" => "Cloud updated",
        "Специальный" => "Special",
        "Бесплатный" => "Free",
        "Промокод успешно активирован!" => "Promo code redeemed successfully!",
        "Shikimori ID не найден" => "Shikimori ID not found",
        "Kodik (Все озвучки)" => "Kodik (All dubs)",
        // Firebase & API errors
        "Пользователь с такой почтой не найден." => "No account found with this email.",
        "Неверный пароль." => "Incorrect password.",
        "Неверный Email или пароль." => "Invalid email or password.",
        "Этот Email уже зарегистрирован." => "This email is already registered.",
        "Некорректный формат Email." => "Invalid email format.",
        "Пароль слишком слабый (минимум 6 символов)." => "Password is too weak (at least 6 characters).",
        "Аккаунт отключён." => "Account is disabled.",
        "Слишком много попыток. Попробуйте позже." => "Too many attempts. Please try again later.",
        "Для безопасности сначала выйдите из аккаунта, войдите заново и повторите удаление" => {
            "For security, sign out, sign back in, and retry deletion."
        }
        "Не удалось подключиться к серверу авторизации. Проверьте интернет и повторите попытку" => {
            "Could not connect to the auth server. Check your internet connection and try again."
        }
        "Firebase API_KEY и PROJECT_ID не настроены." => "Firebase API_KEY and PROJECT_ID are not configured.",
        "Сессия Firebase устарела. Перезайдите в аккаунт." => "Firebase session expired. Please sign in again.",
        "Сервер не вернул session_2fa_token" => "Server did not return session_2fa_token",
        "Сервер не вернул промокод" => "Server did not return promo code",
        "Введите текст сообщения." => "Enter message text.",
        "Сообщение не должно превышать 1000 символов." => "Message must not exceed 1000 characters.",
        "Введите текст комментария." => "Enter comment text.",
        "Комментарий не должен превышать 1000 символов." => "Comment must not exceed 1000 characters.",
        "Не определён идентификатор сезона." => "Season identifier is missing.",
        _ => "",
    };

    if !exact.is_empty() {
        return Cow::Borrowed(exact);
    }

    // Dynamic prefixes & patterns
    if let Some(rest) = ru.strip_prefix("Код друга: ") {
        return Cow::Owned(format!("Friend code: {rest}"));
    }
    if let Some(rest) = ru.strip_prefix("Ваш код друга: ") {
        return Cow::Owned(format!("Your friend code: {rest}"));
    }
    if let Some(rest) = ru.strip_prefix("Автосинхронизация • ") {
        return Cow::Owned(format!("Auto-sync • {rest}"));
    }
    if let Some(rest) = ru.strip_prefix("Офлайн (") {
        let inner = rest.strip_suffix(')').unwrap_or(rest);
        return Cow::Owned(format!("Offline ({})", t(inner)));
    }
    if let Some(rest) = ru.strip_prefix("Аккаунт: ") {
        return Cow::Owned(format!("Account: {rest}"));
    }
    if let Some(rest) = ru.strip_prefix("Статус: ") {
        return Cow::Owned(format!("Status: {}", t(rest)));
    }
    if let Some(rest) = ru.strip_prefix("Тариф: ") {
        return Cow::Owned(format!("Plan: {}", t(rest)));
    }
    if let Some(rest) = ru.strip_prefix("Подключено: ") {
        return Cow::Owned(format!("Connected: {rest}"));
    }
    if let Some(rest) = ru.strip_prefix("Ошибка синхронизации: ") {
        return Cow::Owned(format!("Sync error: {}", t(rest)));
    }
    if let Some(rest) = ru.strip_prefix("Ошибка Firebase: ") {
        return Cow::Owned(format!("Firebase error: {rest}"));
    }
    if let Some(rest) = ru.strip_prefix("Промокод создан: ") {
        return Cow::Owned(format!("Promo code created: {rest}"));
    }
    if let Some(rest) = ru.strip_prefix("Удаление промокода ") {
        return Cow::Owned(format!("Deleting promo code {rest}"));
    }
    if let Some(rest) = ru.strip_prefix("Не удалось загрузить календарь: ") {
        return Cow::Owned(format!("Failed to load calendar: {rest}"));
    }
    if let Some(rest) = ru.strip_prefix("⬆ Обновить до ") {
        return Cow::Owned(format!("⬆ Update to {rest}"));
    }
    if let Some(rest) = ru.strip_prefix("💬 Комментарии к этому сезону (") {
        return Cow::Owned(format!("💬 Comments for this season ({rest}"));
    }
    if let Some(rest) = ru.strip_prefix("✦ Мои друзья (") {
        return Cow::Owned(format!("✦ My friends ({rest}"));
    }
    if let Some(rest) = ru.strip_prefix("📩 Входящие заявки (") {
        return Cow::Owned(format!("📩 Incoming requests ({rest}"));
    }
    if let Some(rest) = ru.strip_prefix("⏳ Исходящие заявки (") {
        return Cow::Owned(format!("⏳ Outgoing requests ({rest}"));
    }
    if let Some(rest) = ru.strip_prefix("▶ Смотрю (") {
        return Cow::Owned(format!("▶ Watching ({rest}"));
    }
    if let Some(rest) = ru.strip_prefix("✦ Общие аниме (") {
        return Cow::Owned(format!("✦ Shared anime ({rest}"));
    }
    if let Some(rest) = ru.strip_prefix("Серия ") {
        return Cow::Owned(format!("Ep. {rest}"));
    }
    if let Some(rest) = ru.strip_prefix("⏱ Остановились: Серия ") {
        return Cow::Owned(format!("⏱ Paused at: Ep. {rest}"));
    }
    if let Some(rest) = ru.strip_prefix("Вы: ") {
        return Cow::Owned(format!("You: {rest}"));
    }
    if let Some(rest) = ru.strip_prefix("Экспорт для Shikimori: сохранено ") {
        return Cow::Owned(format!(
            "Shikimori export: saved {}",
            rest.replace("пропущено без Shikimori ID:", "skipped without Shikimori ID:")
        ));
    }
    if let Some(rest) = ru.strip_prefix("Импорт со Shikimori: ") {
        return Cow::Owned(format!(
            "Shikimori import: {}",
            rest.replace("добавлено", "added").replace("обновлено", "updated")
        ));
    }
    if let Some(rest) = ru.strip_prefix("Восстановлено из .json: ") {
        return Cow::Owned(format!(
            "Restored from .json: {}",
            rest.replace("добавлено", "added").replace("обновлено", "updated")
        ));
    }
    if let Some(rest) = ru.strip_prefix("Импортировано новых тайтлов: ") {
        return Cow::Owned(format!("Imported new titles: {rest}"));
    }
    if let Some(rest) = ru.strip_prefix("Добавлено в «В планах»: ") {
        return Cow::Owned(format!("Added to Planned: {rest}"));
    }
    if let Some(rest) = ru.strip_prefix("🔥 ").and_then(|s| s.strip_suffix(" дн.")) {
        return Cow::Owned(format!("🔥 {rest} d."));
    }
    if let Some(rest) = ru.strip_prefix("+ Промокод ").and_then(|s| s.strip_suffix(" дн.")) {
        return Cow::Owned(format!("+ Promo {rest} d."));
    }
    if let Some(rest) = ru.strip_prefix("До ").filter(|s| s.contains(" • осталось ")) {
        return Cow::Owned(format!(
            "Until {}",
            rest.replace(" • осталось ", " • ")
                .replace(" дн. • без рекламы", " d. left • ad-free")
        ));
    }

    Cow::Borrowed(ru)
}
