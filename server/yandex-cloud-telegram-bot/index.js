"use strict";

const crypto = require("crypto");
const admin = require("firebase-admin");

const MINIAPP_URL = "https://lainy1.github.io/lainy-anime-tracker/miniapp/";
const ALLOWED_ORIGINS = new Set([
  "https://lainy1.github.io",
  "https://Lainy1.github.io",
  "https://sashalainy.github.io",
]);
const PROXY_USER_AGENT = "LainyAnimeTracker/1.7.13";
const PROXY_TIMEOUT_MS = 10000;

const PLANS = Object.freeze({
  "1m": {
    key: "1m",
    days: 30,
    rub: 150,
    stars: 85,
    title: "Lainy Premium — 1 месяц",
    description: "Отключение рекламы перед сериями на Windows и Android (30 дней)",
  },
  "3m": {
    key: "3m",
    days: 90,
    rub: 450,
    stars: 255,
    title: "Lainy Premium — 3 месяца",
    description: "Отключение рекламы перед сериями на Windows и Android (90 дней)",
  },
  "6m": {
    key: "6m",
    days: 180,
    rub: 900,
    stars: 510,
    title: "Lainy Premium — 6 месяцев",
    description: "Отключение рекламы перед сериями на Windows и Android (180 дней)",
  },
  "12m": {
    key: "12m",
    days: 365,
    rub: 1620,
    stars: 920,
    title: "Lainy Premium — 1 год (−10%)",
    description: "Отключение рекламы перед сериями на Windows и Android (365 дней, скидка 10%)",
  },
});

const DAY_SEC = 86400;
const UID_RE = /^[A-Za-z0-9_-]{6,128}$/;
const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

let _db = null;
function getDb() {
  if (_db) return _db;
  if (!admin.apps.length) {
    const projectId = process.env.FIREBASE_PROJECT_ID;
    const clientEmail = process.env.FIREBASE_CLIENT_EMAIL;
    const privateKey = (process.env.FIREBASE_PRIVATE_KEY || "").replace(/\\n/g, "\n");
    if (!projectId || !clientEmail || !privateKey) {
      throw new Error("Firebase Admin environment variables are not configured");
    }
    admin.initializeApp({
      credential: admin.credential.cert({
        projectId,
        clientEmail,
        privateKey,
      }),
    });
  }
  _db = admin.firestore();
  return _db;
}

function nowSec() {
  return Math.floor(Date.now() / 1000);
}

function getCorsOrigin(headers) {
  const origin = headers.origin || headers.Origin || "";
  if (ALLOWED_ORIGINS.has(origin)) return origin;
  return "https://lainy1.github.io";
}

function makeResponse(statusCode, body, headers = {}) {
  return {
    statusCode,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Access-Control-Allow-Origin": getCorsOrigin(headers),
      "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
      "Access-Control-Allow-Headers": "Content-Type, X-Telegram-Init-Data",
      "Vary": "Origin",
    },
    body: statusCode === 204 ? "" : JSON.stringify(body),
  };
}

function parseBody(event) {
  if (!event || !event.body) return {};
  const raw = event.isBase64Encoded
    ? Buffer.from(event.body, "base64").toString("utf8")
    : String(event.body);
  if (!raw.trim()) return {};
  try {
    return JSON.parse(raw);
  } catch {
    return {};
  }
}

function resolveRoute(event, body) {
  const qsRoute = (event && event.queryStringParameters && event.queryStringParameters.route) || "";
  const clean = String(qsRoute).trim().replace(/^\/+/, "");
  if (clean) return clean;
  if (body && typeof body.update_id === "number") return "webhook";
  return "";
}

function verifyTelegramInitData(initDataRaw) {
  const botToken = process.env.TELEGRAM_BOT_TOKEN;
  if (!botToken) throw new Error("TELEGRAM_BOT_TOKEN is not configured");
  if (!initDataRaw || typeof initDataRaw !== "string") {
    return null;
  }

  const params = new URLSearchParams(initDataRaw);
  const hash = params.get("hash");
  if (!hash || !/^[0-9a-f]{64}$/i.test(hash)) return null;

  const pairs = [];
  for (const [key, value] of params.entries()) {
    if (key === "hash") continue;
    pairs.push([key, value]);
  }
  pairs.sort((a, b) => (a[0] < b[0] ? -1 : a[0] > b[0] ? 1 : 0));
  const dataCheckString = pairs.map(([k, v]) => `${k}=${v}`).join("\n");

  const secretKey = crypto
    .createHmac("sha256", "WebAppData")
    .update(botToken)
    .digest();

  const computedHex = crypto
    .createHmac("sha256", secretKey)
    .update(dataCheckString)
    .digest("hex");

  const a = Buffer.from(computedHex, "hex");
  const b = Buffer.from(hash, "hex");
  if (a.length !== b.length || !crypto.timingSafeEqual(a, b)) {
    return null;
  }

  const authDate = Number(params.get("auth_date") || 0);
  if (authDate > 0 && nowSec() - authDate > 86400) {
    return null;
  }

  let user = null;
  const userStr = params.get("user");
  if (userStr) {
    try {
      user = JSON.parse(userStr);
    } catch {
      return null;
    }
  }
  if (!user || !user.id) return null;

  return {
    user,
    startParam: params.get("start_param") || "",
    authDate,
  };
}

function isAdminUser(tgUser) {
  const adminId = Number(process.env.ADMIN_TELEGRAM_ID || 0);
  return adminId > 0 && Number(tgUser?.id) === adminId;
}

function parseStartParam(param) {
  const s = String(param || "").trim();
  if (!s.startsWith("pay_")) return { uid: "", plan: "" };
  const rest = s.slice(4);
  const idx = rest.lastIndexOf("_");
  if (idx <= 0) return { uid: rest, plan: "" };
  return { uid: rest.slice(0, idx), plan: rest.slice(idx + 1) };
}

function buildSubscriptionView(uid, data) {
  const now = nowSec();
  const rawTier = String(data.subscription_tier || "free").toLowerCase();
  const permanent = Boolean(data.subscription_permanent);
  const expiresAt = Number(data.subscription_expires_at || 0);
  const isPaidTier = rawTier === "premium" || rawTier === "special";
  const isActive = isPaidTier && (permanent || expiresAt > now);
  const effectiveTier = isActive ? rawTier : "free";

  let daysLeft = 0;
  let hoursLeft = 0;
  if (isActive && !permanent) {
    const diff = Math.max(0, expiresAt - now);
    daysLeft = Math.floor(diff / DAY_SEC);
    hoursLeft = Math.floor((diff % DAY_SEC) / 3600);
  }

  return {
    uid,
    email: String(data.email || ""),
    nickname: String(data.nickname || ""),
    telegramId: Number(data.telegram_id || 0) || null,
    tier: effectiveTier,
    expiresAt: isActive && !permanent ? expiresAt : 0,
    permanent: isActive && permanent,
    isActive,
    daysLeft,
    hoursLeft,
  };
}

async function telegramApi(method, payload) {
  const botToken = process.env.TELEGRAM_BOT_TOKEN;
  if (!botToken) throw new Error("TELEGRAM_BOT_TOKEN is not configured");
  const resp = await fetch(`https://api.telegram.org/bot${botToken}/${method}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(payload),
  });
  const json = await resp.json().catch(() => ({}));
  if (!resp.ok || !json.ok) {
    throw new Error(json.description || `Telegram API ${method} failed (${resp.status})`);
  }
  return json.result;
}

async function findUserByTelegramId(db, tgId) {
  const snap = await db
    .collection("users")
    .where("telegram_id", "==", Number(tgId))
    .limit(1)
    .get();
  if (snap.empty) return null;
  const doc = snap.docs[0];
  return { uid: doc.id, data: doc.data() || {} };
}

async function findUserByEmail(db, email) {
  const clean = String(email || "").trim().toLowerCase();
  if (!EMAIL_RE.test(clean)) return null;
  const snap = await db
    .collection("users")
    .where("email", "==", clean)
    .limit(1)
    .get();
  if (snap.empty) return null;
  const doc = snap.docs[0];
  return { uid: doc.id, data: doc.data() || {} };
}

// ==================== API HANDLERS ====================

async function handleApiMe(auth, body) {
  const db = getDb();
  const tgId = Number(auth.user.id);
  const adminFlag = isAdminUser(auth.user);

  const startParam = String(body.start_param || auth.startParam || "").trim();
  const parsed = parseStartParam(startParam);
  const requestedEmail = String(body.email || "").trim().toLowerCase();

  let found = null;

  // 1. Explicit email linking
  if (requestedEmail) {
    if (!EMAIL_RE.test(requestedEmail)) {
      return [400, { error: "Введите корректный Email" }];
    }
    found = await findUserByEmail(db, requestedEmail);
    if (!found) {
      return [404, { error: "Пользователь с таким Email не найден в Firestore. Сначала войдите в приложение." }];
    }
    await db.collection("users").doc(found.uid).set(
      {
        telegram_id: tgId,
        telegram_username: auth.user.username || "",
      },
      { merge: true }
    );
    found.data.telegram_id = tgId;
  }

  // 2. Link via start_param pay_<uid>_<plan>
  if (!found && parsed.uid && UID_RE.test(parsed.uid)) {
    const ref = db.collection("users").doc(parsed.uid);
    const snap = await ref.get();
    if (snap.exists) {
      await ref.set(
        {
          telegram_id: tgId,
          telegram_username: auth.user.username || "",
        },
        { merge: true }
      );
      found = { uid: snap.id, data: { ...(snap.data() || {}), telegram_id: tgId } };
    }
  }

  // 3. Existing link by telegram_id
  if (!found) {
    found = await findUserByTelegramId(db, tgId);
  }

  if (!found) {
    return [
      200,
      {
        ok: true,
        linked: false,
        isAdmin: adminFlag,
        telegramUser: {
          id: tgId,
          username: auth.user.username || "",
          first_name: auth.user.first_name || "",
        },
      },
    ];
  }

  return [
    200,
    {
      ok: true,
      linked: true,
      isAdmin: adminFlag,
      ...buildSubscriptionView(found.uid, found.data),
    },
  ];
}

async function handleCreateInvoice(auth, body) {
  const db = getDb();
  const tgId = Number(auth.user.id);
  const planKey = String(body.plan || "");
  const method = String(body.method || "stars").toLowerCase();
  const plan = PLANS[planKey];

  if (!plan) {
    return [400, { error: "Неизвестный тариф" }];
  }
  if (method !== "stars" && method !== "card") {
    return [400, { error: "Неподдерживаемый способ оплаты" }];
  }

  let uid = String(body.uid || "").trim();
  if (!uid || !UID_RE.test(uid)) {
    const linked = await findUserByTelegramId(db, tgId);
    if (!linked) {
      return [400, { error: "Аккаунт не привязан. Укажите Email трекера." }];
    }
    uid = linked.uid;
  }

  // Keep payload compact (Telegram requires 1-128 bytes)
  const payload = `lainy:${uid}:${plan.key}:${tgId}`;

  let invoiceReq;
  if (method === "stars") {
    invoiceReq = {
      title: plan.title,
      description: plan.description,
      payload,
      provider_token: "",
      currency: "XTR",
      prices: [{ label: plan.title, amount: plan.stars }],
    };
  } else {
    const providerToken = process.env.PAYMENT_PROVIDER_TOKEN || "";
    if (!providerToken) {
      return [503, { error: "Оплата картой / СБП временно не настроена (нет PAYMENT_PROVIDER_TOKEN)" }];
    }
    invoiceReq = {
      title: plan.title,
      description: plan.description,
      payload,
      provider_token: providerToken,
      currency: "RUB",
      prices: [{ label: plan.title, amount: plan.rub * 100 }],
    };
  }

  const invoiceUrl = await telegramApi("createInvoiceLink", invoiceReq);
  return [200, { ok: true, invoiceUrl }];
}

async function handleAdminSubscribers(auth, body) {
  if (!isAdminUser(auth.user)) return [403, { error: "Доступ запрещён" }];
  const db = getDb();
  const q = String(body.query || "").trim().toLowerCase();

  const snap = await db
    .collection("users")
    .where("subscription_tier", "in", ["premium", "special"])
    .get();

  const subscribers = [];
  for (const doc of snap.docs) {
    const view = buildSubscriptionView(doc.id, doc.data() || {});
    if (!view.isActive) continue;
    if (q && !view.email.toLowerCase().includes(q) && !view.uid.toLowerCase().includes(q)) {
      continue;
    }
    subscribers.push(view);
  }

  subscribers.sort((a, b) => {
    if (a.permanent && !b.permanent) return -1;
    if (!a.permanent && b.permanent) return 1;
    return (b.expiresAt || 0) - (a.expiresAt || 0);
  });

  return [200, { ok: true, subscribers }];
}

async function handleAdminUpdateDays(auth, body) {
  if (!isAdminUser(auth.user)) return [403, { error: "Доступ запрещён" }];
  const db = getDb();
  const uid = String(body.uid || "").trim();
  const days = Math.floor(Number(body.days || 0));
  if (!UID_RE.test(uid)) return [400, { error: "Некорректный UID" }];
  if (!Number.isFinite(days) || days < 1 || days > 3650) {
    return [400, { error: "Укажите количество дней от 1 до 3650" }];
  }

  const ref = db.collection("users").doc(uid);
  const snap = await ref.get();
  if (!snap.exists) return [404, { error: "Пользователь не найден" }];

  const curTier = String(snap.get("subscription_tier") || "premium").toLowerCase();
  const nextTier = curTier === "special" ? "special" : "premium";
  const expiresAt = nowSec() + days * DAY_SEC;

  await ref.set(
    {
      subscription_tier: nextTier,
      subscription_expires_at: expiresAt,
      subscription_permanent: false,
      granted_by: `tg_admin_${auth.user.id}`,
    },
    { merge: true }
  );

  return [200, { ok: true, uid, expiresAt, days }];
}

async function handleAdminRevoke(auth, body) {
  if (!isAdminUser(auth.user)) return [403, { error: "Доступ запрещён" }];
  const db = getDb();
  const uid = String(body.uid || "").trim();
  if (!UID_RE.test(uid)) return [400, { error: "Некорректный UID" }];

  await db.collection("users").doc(uid).set(
    {
      subscription_tier: "free",
      subscription_expires_at: 0,
      subscription_permanent: false,
      granted_by: `tg_admin_${auth.user.id}`,
    },
    { merge: true }
  );

  return [200, { ok: true, uid }];
}

async function handleAdminGrantSpecial(auth, body) {
  if (!isAdminUser(auth.user)) return [403, { error: "Доступ запрещён" }];
  const db = getDb();
  const email = String(body.email || "").trim().toLowerCase();
  const permanent = Boolean(body.permanent);
  const days = Math.floor(Number(body.days || 0));

  if (!EMAIL_RE.test(email)) return [400, { error: "Введите корректный Email" }];
  if (!permanent && (!Number.isFinite(days) || days < 1 || days > 3650)) {
    return [400, { error: "Укажите корректный срок подписки" }];
  }

  const found = await findUserByEmail(db, email);
  if (!found) {
    return [404, { error: "Пользователь с таким Email не найден в Firestore" }];
  }

  const expiresAt = permanent ? 0 : nowSec() + days * DAY_SEC;
  await db.collection("users").doc(found.uid).set(
    {
      subscription_tier: "special",
      subscription_expires_at: expiresAt,
      subscription_permanent: permanent,
      granted_by: `tg_admin_${auth.user.id}`,
    },
    { merge: true }
  );

  return [200, { ok: true, uid: found.uid, email, permanent, expiresAt }];
}

// ==================== TELEGRAM WEBHOOK ====================

function parseInvoicePayload(payloadStr) {
  const parts = String(payloadStr || "").split(":");
  if (parts.length < 4 || parts[0] !== "lainy") return null;
  const uid = parts[1];
  const planKey = parts[2];
  const tgId = Number(parts[3] || 0);
  const plan = PLANS[planKey];
  if (!UID_RE.test(uid) || !plan) return null;
  return { uid, plan, tgId };
}

async function handleTelegramWebhook(update) {
  // 1. Pre-checkout query (must answer within 10s)
  if (update.pre_checkout_query) {
    const pq = update.pre_checkout_query;
    const parsed = parseInvoicePayload(pq.invoice_payload);
    if (!parsed) {
      await telegramApi("answerPreCheckoutQuery", {
        pre_checkout_query_id: pq.id,
        ok: false,
        error_message: "Некорректные данные платежа. Попробуйте снова в Mini App.",
      });
      return [200, { ok: true }];
    }
    await telegramApi("answerPreCheckoutQuery", {
      pre_checkout_query_id: pq.id,
      ok: true,
    });
    return [200, { ok: true }];
  }

  // 2. Successful payment
  if (update.message && update.message.successful_payment) {
    const msg = update.message;
    const sp = msg.successful_payment;
    const parsed = parseInvoicePayload(sp.invoice_payload);
    if (!parsed) {
      console.error("Invalid successful_payment payload:", sp.invoice_payload);
      return [200, { ok: true }];
    }

    const db = getDb();
    const txId = String(sp.telegram_payment_charge_id || `tg_${Date.now()}`);
    const payRef = db.collection("payments").doc(txId);
    const userRef = db.collection("users").doc(parsed.uid);
    const now = nowSec();
    const tgId = Number(msg.from?.id || parsed.tgId || 0);

    const result = await db.runTransaction(async (tx) => {
      const [paySnap, userSnap] = await Promise.all([tx.get(payRef), tx.get(userRef)]);
      if (paySnap.exists) return { duplicate: true };

      const curExpires = userSnap.exists ? Number(userSnap.get("subscription_expires_at") || 0) : 0;
      const newExpires = Math.max(now, curExpires) + parsed.plan.days * DAY_SEC;

      const userUpdate = {
        subscription_tier: "premium",
        subscription_expires_at: newExpires,
        subscription_permanent: false,
        subscription_plan: parsed.plan.key,
      };
      if (tgId > 0) userUpdate.telegram_id = tgId;

      tx.set(userRef, userUpdate, { merge: true });
      tx.set(payRef, {
        uid: parsed.uid,
        telegram_id: tgId || null,
        plan: parsed.plan.key,
        days: parsed.plan.days,
        currency: sp.currency,
        total_amount: sp.total_amount,
        telegram_payment_charge_id: sp.telegram_payment_charge_id || "",
        provider_payment_charge_id: sp.provider_payment_charge_id || "",
        status: "succeeded",
        processed_at: now,
        expires_at: newExpires,
      });

      return { duplicate: false, expiresAt: newExpires };
    });

    if (!result.duplicate && msg.chat && msg.chat.id) {
      const endDate = new Date(result.expiresAt * 1000).toLocaleDateString("ru-RU");
      await telegramApi("sendMessage", {
        chat_id: msg.chat.id,
        text: `✨ Оплата успешно получена!\n\nТариф «Premium» (${parsed.plan.title}) активирован до ${endDate}.\nПодписка автоматически обновится в Lainy Anime Tracker на Windows и Android.`,
        reply_markup: {
          inline_keyboard: [
            [{ text: "✨ Открыть Lainy Premium", web_app: { url: MINIAPP_URL } }],
          ],
        },
      }).catch((e) => console.error("sendMessage after payment failed:", e));
    }

    return [200, { ok: true, ...result }];
  }

  // 3. /start command
  if (update.message && typeof update.message.text === "string" && update.message.text.startsWith("/start")) {
    const chatId = update.message.chat.id;
    const parts = update.message.text.trim().split(/\s+/);
    const startArg = parts[1] || "";
    const webAppUrl = startArg
      ? `${MINIAPP_URL}?startapp=${encodeURIComponent(startArg)}`
      : MINIAPP_URL;

    await telegramApi("sendMessage", {
      chat_id: chatId,
      text: "✨ Добро пожаловать в Lainy Premium!\n\nНажмите кнопку ниже, чтобы посмотреть остаток подписки, продлить Premium (Telegram Stars или Карта РФ / СБП) и управлять аккаунтом.",
      reply_markup: {
        inline_keyboard: [
          [{ text: "🚀 Открыть Lainy Premium", web_app: { url: webAppUrl } }],
        ],
      },
    });
    return [200, { ok: true }];
  }

  return [200, { ok: true }];
}

// ==================== SEARCH PROXY ====================

async function fetchJsonWithFallback(urls, extraHeaders = {}) {
  let lastError = null;
  for (const url of urls) {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), PROXY_TIMEOUT_MS);
    try {
      const resp = await fetch(url, {
        method: "GET",
        headers: {
          Accept: "application/json",
          "User-Agent": PROXY_USER_AGENT,
          ...extraHeaders,
        },
        signal: controller.signal,
      });
      if (!resp.ok) {
        lastError = new Error(`Upstream ${url} responded with HTTP ${resp.status}`);
        continue;
      }
      const data = await resp.json();
      return data;
    } catch (err) {
      lastError = err;
    } finally {
      clearTimeout(timer);
    }
  }
  throw lastError || new Error("All upstream search endpoints failed");
}

async function handleSearchProxy(event, body) {
  const qs = (event && event.queryStringParameters) || {};
  const q = String(qs.q ?? body.q ?? "").trim();
  const source = String(qs.source ?? body.source ?? "").trim().toLowerCase();

  if (!q) {
    return [400, { error: "Параметр q (поисковый запрос) обязателен" }];
  }
  if (source !== "shikimori" && source !== "aniliberty") {
    return [400, { error: "Параметр source должен быть 'shikimori' или 'aniliberty'" }];
  }

  const encodedQ = encodeURIComponent(q);
  const urls =
    source === "shikimori"
      ? [
          `https://shikimori.one/api/animes?search=${encodedQ}&limit=20`,
          `https://shikimori.me/api/animes?search=${encodedQ}&limit=20`,
        ]
      : [
          `https://aniliberty.top/api/v1/app/search/releases?query=${encodedQ}`,
          `https://api.anilibria.tv/v3/title/search?search=${encodedQ}&limit=20`,
        ];

  try {
    const data = await fetchJsonWithFallback(urls);
    return [200, data];
  } catch (err) {
    console.error(`Search proxy error (${source}):`, err);
    return [502, { error: `Не удалось получить данные от ${source}: ${err.message || "upstream error"}` }];
  }
}

// ==================== YANDEX CLOUD FUNCTIONS ENTRY POINT ====================

module.exports.handler = async (event, _context) => {
  const headers = (event && event.headers) || {};
  const method = String(event?.httpMethod || "POST").toUpperCase();

  if (method === "OPTIONS") {
    return makeResponse(204, {}, headers);
  }

  try {
    const body = parseBody(event);
    const route = resolveRoute(event, body);

    if (method === "GET" && (route === "" || route === "health")) {
      return makeResponse(200, { ok: true, service: "lainy-yandex-cloud-telegram-bot", version: "1.7.0" }, headers);
    }

    if (event?.queryStringParameters?.route === "api/search-proxy" || route === "api/search-proxy") {
      if (method !== "GET" && method !== "POST") {
        return makeResponse(405, { error: "Method not allowed" }, headers);
      }
      const [status, resBody] = await handleSearchProxy(event, body);
      return makeResponse(status, resBody, headers);
    }

    if (route === "webhook") {
      const [status, resBody] = await handleTelegramWebhook(body);
      return makeResponse(status, resBody, headers);
    }

    // All api/* routes require cryptographically verified Telegram WebApp initData
    if (route.startsWith("api/")) {
      const initData =
        headers["x-telegram-init-data"] ||
        headers["X-Telegram-Init-Data"] ||
        body.initData ||
        "";
      const auth = verifyTelegramInitData(initData);
      if (!auth) {
        return makeResponse(401, { error: "Недействительная подпись Telegram WebApp (initData). Откройте страницу через Telegram." }, headers);
      }

      if (route === "api/me") {
        const [s, b] = await handleApiMe(auth, body);
        return makeResponse(s, b, headers);
      }
      if (route === "api/create-invoice") {
        const [s, b] = await handleCreateInvoice(auth, body);
        return makeResponse(s, b, headers);
      }
      if (route === "api/admin/subscribers") {
        const [s, b] = await handleAdminSubscribers(auth, body);
        return makeResponse(s, b, headers);
      }
      if (route === "api/admin/update-days") {
        const [s, b] = await handleAdminUpdateDays(auth, body);
        return makeResponse(s, b, headers);
      }
      if (route === "api/admin/revoke") {
        const [s, b] = await handleAdminRevoke(auth, body);
        return makeResponse(s, b, headers);
      }
      if (route === "api/admin/grant-special") {
        const [s, b] = await handleAdminGrantSpecial(auth, body);
        return makeResponse(s, b, headers);
      }
    }

    return makeResponse(404, { error: "Route not found" }, headers);
  } catch (err) {
    console.error("Handler error:", err);
    return makeResponse(500, { error: err.message || "Internal server error" }, headers);
  }
};
