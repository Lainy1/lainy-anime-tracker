# Деплой Telegram-бота и API Mini App в Yandex Cloud Functions

Этот сервис обрабатывает запросы **Telegram Mini App** (`docs/miniapp/`) и вебхук **Telegram Bot API** (команда `/start`, `pre_checkout_query`, `successful_payment`) с автоматическим зачислением подписки `Premium` в Cloud Firestore.

## 1. Подготовка функции в Yandex Cloud

1. Откройте консоль [Yandex Cloud Functions](https://console.yandex.cloud/) и создайте (или откройте) функцию с ID `d4evspshn7e16uffl7tp`.
2. Выберите среду выполнения: **Node.js 20** (или **Node.js 18**).
3. Укажите точку входа: `index.handler`.
4. Включите опцию **«Публичная функция»** (чтобы Telegram и Mini App могли обращаться к URL без IAM-токена).
5. Загрузите архив с файлами из папки `server/yandex-cloud-telegram-bot/`:
   - `index.js`
   - `package.json`

## 2. Переменные окружения (Секреты)

В настройках версии функции добавьте переменные окружения (см. `.env.example`):

| Переменная | Описание |
|---|---|
| `TELEGRAM_BOT_TOKEN` | Токен бота `@lainy_pay_bot` из `@BotFather` |
| `ADMIN_TELEGRAM_ID` | `7881379983` (открывает админ-вкладку в Mini App) |
| `PAYMENT_PROVIDER_TOKEN` | Токен платёжного провайдера (ЮKassa / СБП) из `@BotFather` → Payments |
| `FIREBASE_PROJECT_ID` | ID проекта Firebase (`project_id` из ключа сервисного аккаунта) |
| `FIREBASE_CLIENT_EMAIL` | Email сервисного аккаунта (`client_email`) |
| `FIREBASE_PRIVATE_KEY` | Приватный ключ (`private_key`), переносы строк `\n` обрабатываются автоматически |

> **Важно:** никогда не храните реальные ключи в Git-репозитории. Все секреты задаются только в панели Yandex Cloud Functions.

## 3. Регистрация вебхука Telegram

После публикации версии выполните команду, подставив реальный `TELEGRAM_BOT_TOKEN`:

```bash
curl -X POST "https://api.telegram.org/bot<TELEGRAM_BOT_TOKEN>/setWebhook" \
  -H "Content-Type: application/json" \
  -d '{
    "url": "https://functions.yandexcloud.net/d4evspshn7e16uffl7tp?path=/webhook/telegram",
    "allowed_updates": ["message", "pre_checkout_query"]
  }'
```

Проверить статус вебхука:

```bash
curl "https://api.telegram.org/bot<TELEGRAM_BOT_TOKEN>/getWebhookInfo"
```

## 4. Настройка кнопки Menu / Mini App в `@BotFather`

1. Откройте `@BotFather` → `/mybots` → выберите `@lainy_pay_bot`.
2. **Bot Settings → Menu Button → Configure menu button**:
   - URL: `https://sashalainy.github.io/lainy-anime-tracker/miniapp/`
   - Название кнопки: `Lainy Premium`
3. Для открытия по прямой ссылке `https://t.me/lainy_pay_bot?startapp=pay_<uid>_<plan>` создайте Main Mini App через `/newapp` или **Bot Settings → Configure Mini App** и укажите тот же URL: `https://sashalainy.github.io/lainy-anime-tracker/miniapp/`.
