"use strict";

const dns = require("node:dns");
if (dns.setDefaultResultOrder) {
  dns.setDefaultResultOrder("ipv4first");
}
const https = require("node:https");
const crypto = require("crypto");
const admin = require("firebase-admin");

const MINIAPP_URL = "https://lainy1.github.io/lainy-anime-tracker/miniapp/";
const TELEGRAM_API_BASE =
  process.env.TELEGRAM_API_BASE || "https://tg-api-relay.aleksandrlapoha53.workers.dev";
const PROXY_USER_AGENT = "LainyAnimeTracker/1.9.0";
const PROXY_TIMEOUT_MS = 12000;
const SHIKIMORI_API_BASE = "https://shikimori.io/api";
const TELEGRAM_API_TIMEOUT_MS = 12000;

const ADMIN_EMAIL = "aleksandrlapoha53@gmail.com";
const TELEGRAM_ADMIN_ID = 7881379983;
const TWO_FA_CODE_TTL_SEC = 3 * 60; // 3 минуты
const TWO_FA_MAX_ATTEMPTS = 3;
const TWO_FA_SESSION_TTL_SEC = 12 * 3600; // 12 часов
const TWO_FA_TRUSTED_DEVICE_TTL_SEC = 30 * 86400; // 30 дней
const TWO_FA_ACTIONS = new Set(["login", "admin_grant"]);
const TWO_FA_CODE_RE = /^\d{6}$/;
const TWO_FA_TOKEN_RE = /^[0-9a-f]{64}$/i;
const DEVICE_ID_RE = /^[A-Za-z0-9_-]{8,128}$/;
const PROMO_CODE_RE = /^[A-Z0-9_-]{4,48}$/;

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

const ALLOWED_CORS_ORIGINS = new Set([
  "https://lainy1.github.io",
  "https://web.telegram.org",
  "https://webk.telegram.org",
  "https://webz.telegram.org",
]);

let _db = null;
let _authOverride = null;
let _telegramRequestOverride = null;
let _nowSecOverride = null;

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

function getAuth() {
  if (_authOverride) return _authOverride;
  return admin.auth();
}

function safeDecodeSegment(value) {
  try {
    return decodeURIComponent(String(value || ""));
  } catch {
    return String(value || "");
  }
}

function nowSec() {
  if (typeof _nowSecOverride === "function") {
    return _nowSecOverride();
  }
  return Math.floor(Date.now() / 1000);
}

function getHeaderCaseInsensitive(headers, name) {
  if (!headers || typeof headers !== "object") return "";
  const target = String(name || "").toLowerCase();
  for (const [k, v] of Object.entries(headers)) {
    if (String(k).toLowerCase() === target && v !== undefined && v !== null) {
      return String(v).trim();
    }
  }
  return "";
}

function resolveCorsOrigin(headers) {
  const origin = getHeaderCaseInsensitive(headers, "origin");
  if (!origin) return "https://lainy1.github.io";
  const configured = String(process.env.ALLOWED_ORIGIN || "").trim();
  if (configured && origin === configured) return origin;
  if (ALLOWED_CORS_ORIGINS.has(origin)) return origin;
  try {
    const parsed = new URL(origin);
    if (
      (parsed.protocol === "http:" || parsed.protocol === "https:") &&
      (parsed.hostname === "localhost" ||
        parsed.hostname === "127.0.0.1" ||
        parsed.hostname.endsWith(".telegram.org") ||
        parsed.hostname.endsWith(".github.io"))
    ) {
      return origin;
    }
  } catch {
    // запасной вариант ниже
  }
  return "https://lainy1.github.io";
}

function getClientIp(event) {
  const headers = (event && event.headers) || {};
  const xff = getHeaderCaseInsensitive(headers, "x-forwarded-for");
  if (xff) {
    const firstIp = String(xff).split(",")[0].trim();
    if (firstIp) return firstIp;
  }
  const sourceIp = event?.requestContext?.identity?.sourceIp;
  if (sourceIp && String(sourceIp).trim()) {
    return String(sourceIp).trim();
  }
  return "unknown";
}

function parseBody(event) {
  if (!event || event.body === undefined || event.body === null) return {};
  if (typeof event.body === "object" && !Buffer.isBuffer(event.body)) {
    return event.body;
  }
  const raw = event.isBase64Encoded
    ? Buffer.from(String(event.body), "base64").toString("utf8")
    : String(event.body);
  if (!raw.trim()) return {};
  try {
    const parsed = JSON.parse(raw);
    return parsed && typeof parsed === "object" ? parsed : {};
  } catch {
    return {};
  }
}

function getQueryParams(event) {
  const result = {};
  const qs = event && event.queryStringParameters;
  if (qs && typeof qs === "object") {
    for (const [k, v] of Object.entries(qs)) {
      if (v !== undefined && v !== null) result[k] = String(v);
    }
  }
  const rawUrl = String((event && event.url) || "").trim();
  if (rawUrl) {
    try {
      const parsed = new URL(rawUrl, "https://localhost");
      for (const [k, v] of parsed.searchParams.entries()) {
        if (!(k in result)) result[k] = v;
      }
    } catch {
      // игнорируем некорректный URL
    }
  }
  return result;
}

function normalizeRoutePath(rawPath) {
  const clean = String(rawPath || "")
    .trim()
    .split("?")[0]
    .replace(/^\/+|\/+$/g, "");
  if (!clean) return "";
  const apiIdx = clean.indexOf("api/");
  if (apiIdx >= 0) return clean.slice(apiIdx);
  if (clean === "webhook" || clean.endsWith("/webhook")) return "webhook";
  if (clean === "health" || clean.endsWith("/health")) return "health";
  return clean;
}

function resolveRoute(event, body, queryParams) {
  if (queryParams && queryParams.route) {
    const fromQs = normalizeRoutePath(queryParams.route);
    if (fromQs) return fromQs;
  }

  const rawPath = (event && event.path) || "";
  if (rawPath) {
    const fromPath = normalizeRoutePath(rawPath);
    if (fromPath) return fromPath;
  }

  const rawUrl = (event && event.url) || "";
  if (rawUrl) {
    try {
      const parsed = new URL(rawUrl, "https://localhost");
      const fromUrlQs = normalizeRoutePath(parsed.searchParams.get("route") || "");
      if (fromUrlQs) return fromUrlQs;
      const fromUrlPath = normalizeRoutePath(parsed.pathname);
      if (fromUrlPath) return fromUrlPath;
    } catch {
      const fromRaw = normalizeRoutePath(rawUrl);
      if (fromRaw) return fromRaw;
    }
  }

  if (body && typeof body.update_id === "number") return "webhook";
  return "";
}

function safeTimingEqualStr(aStr, bStr) {
  const a = Buffer.from(String(aStr || ""), "utf8");
  const b = Buffer.from(String(bStr || ""), "utf8");
  if (a.length !== b.length) return false;
  return crypto.timingSafeEqual(a, b);
}

function extractTelegramInitData(headers, body, queryParams) {
  const fromHeader =
    getHeaderCaseInsensitive(headers, "x-telegram-init-data") ||
    getHeaderCaseInsensitive(headers, "x-init-data");
  if (fromHeader) return fromHeader;

  const fromBody =
    (body && (body.initData || body.init_data || body.telegramInitData)) || "";
  if (typeof fromBody === "string" && fromBody.trim()) {
    return fromBody.trim();
  }

  const fromQuery =
    (queryParams && (queryParams.initData || queryParams.init_data)) || "";
  if (typeof fromQuery === "string" && fromQuery.trim()) {
    return fromQuery.trim();
  }

  return "";
}

function verifyTelegramInitData(initDataRaw) {
  const botToken = process.env.TELEGRAM_BOT_TOKEN;
  if (!botToken) throw new Error("TELEGRAM_BOT_TOKEN is not configured");
  if (!initDataRaw || typeof initDataRaw !== "string") {
    return null;
  }

  const normalized = initDataRaw.trim().replace(/^\?/, "");
  if (!normalized) return null;

  const params = new URLSearchParams(normalized);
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
  const adminId = Number(process.env.ADMIN_TELEGRAM_ID || TELEGRAM_ADMIN_ID);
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

function telegramRequest(method, payload, timeoutMs = TELEGRAM_API_TIMEOUT_MS) {
  if (typeof _telegramRequestOverride === "function") {
    return _telegramRequestOverride(method, payload, timeoutMs);
  }

  const botToken = process.env.TELEGRAM_BOT_TOKEN;
  if (!botToken) {
    return Promise.reject(new Error("TELEGRAM_BOT_TOKEN is not configured"));
  }

  const baseUrl = String(TELEGRAM_API_BASE).replace(/\/+$/, "");
  const fullUrl = new URL(`${baseUrl}/bot${botToken}/${method}`);
  const bodyStr = JSON.stringify(payload || {});
  const bodyBuf = Buffer.from(bodyStr, "utf8");

  return new Promise((resolve, reject) => {
    let settled = false;
    const finish = (err, result) => {
      if (settled) return;
      settled = true;
      clearTimeout(hardTimer);
      if (err) reject(err);
      else resolve(result);
    };

    const req = https.request(
      {
        protocol: fullUrl.protocol,
        hostname: fullUrl.hostname,
        port: fullUrl.port ? Number(fullUrl.port) : 443,
        path: `${fullUrl.pathname}${fullUrl.search}`,
        method: "POST",
        family: 4,
        timeout: timeoutMs,
        headers: {
          "Content-Type": "application/json; charset=utf-8",
          "Content-Length": bodyBuf.length,
          "User-Agent": PROXY_USER_AGENT,
        },
      },
      (res) => {
        const chunks = [];
        res.on("data", (chunk) => chunks.push(chunk));
        res.on("end", () => {
          const raw = Buffer.concat(chunks).toString("utf8");
          let json = {};
          try {
            json = raw ? JSON.parse(raw) : {};
          } catch {
            json = {};
          }
          const status = res.statusCode || 0;
          if (status >= 200 && status < 300 && json.ok) {
            finish(null, json.result);
          } else {
            finish(
              new Error(
                json.description || `Telegram API ${method} failed (HTTP ${status || "unknown"})`
              )
            );
          }
        });
        res.on("error", (err) => finish(err));
      }
    );

    const hardTimer = setTimeout(() => {
      req.destroy(new Error(`Telegram API ${method} timeout (${timeoutMs}ms)`));
    }, timeoutMs);

    req.on("timeout", () => {
      req.destroy(new Error(`Telegram API ${method} timeout (${timeoutMs}ms)`));
    });

    req.on("error", (err) => finish(err));

    req.write(bodyBuf);
    req.end();
  });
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

async function resolveUserByEmailOrAuth(db, email) {
  const clean = String(email || "").trim().toLowerCase();
  if (!EMAIL_RE.test(clean)) return null;

  const fromDb = await findUserByEmail(db, clean);
  if (fromDb) return fromDb;

  try {
    const authUser = await getAuth().getUserByEmail(clean);
    if (authUser && authUser.uid) {
      const snap = await db.collection("users").doc(authUser.uid).get();
      return {
        uid: authUser.uid,
        data: snap.exists ? snap.data() || {} : { email: clean },
      };
    }
  } catch (err) {
    if (err && err.code !== "auth/user-not-found") {
      console.error("Firebase Auth getUserByEmail error:", err);
    }
  }
  return null;
}

async function resolveAdminIdentity(db, { email, uid }) {
  const cleanEmail = String(email || "").trim().toLowerCase();
  const cleanUid = String(uid || "").trim();

  if (!cleanEmail && !cleanUid) {
    return { ok: false, status: 400, error: "Укажите email или uid администратора" };
  }

  if (cleanEmail && cleanEmail !== ADMIN_EMAIL) {
    return { ok: false, status: 403, error: "Доступ запрещён: запрос не относится к аккаунту администратора" };
  }

  if (cleanUid) {
    if (!UID_RE.test(cleanUid)) {
      return { ok: false, status: 400, error: "Некорректный формат UID" };
    }

    let resolvedEmail = "";
    const snap = await db.collection("users").doc(cleanUid).get();
    if (snap.exists) {
      resolvedEmail = String(snap.get("email") || "").trim().toLowerCase();
    }

    if (!resolvedEmail) {
      try {
        const authUser = await getAuth().getUser(cleanUid);
        resolvedEmail = String(authUser.email || "").trim().toLowerCase();
      } catch (err) {
        if (err && err.code !== "auth/user-not-found") {
          console.error("Firebase Auth getUser error:", err);
        }
      }
    }

    if (resolvedEmail !== ADMIN_EMAIL) {
      return { ok: false, status: 403, error: "Доступ запрещён: UID не принадлежит аккаунту администратора" };
    }

    return { ok: true, uid: cleanUid, email: ADMIN_EMAIL };
  }

  const adminRecord = await resolveUserByEmailOrAuth(db, ADMIN_EMAIL);
  if (!adminRecord || !adminRecord.uid) {
    return { ok: false, status: 404, error: "Аккаунт администратора не найден в Firebase" };
  }

  return { ok: true, uid: adminRecord.uid, email: ADMIN_EMAIL };
}

function extractSession2FAToken(headers, body, queryParams) {
  const headerToken =
    getHeaderCaseInsensitive(headers, "x-2fa-token") ||
    getHeaderCaseInsensitive(headers, "x-session-2fa-token");
  if (headerToken) return headerToken;

  const authHeader = getHeaderCaseInsensitive(headers, "authorization");
  if (authHeader.toLowerCase().startsWith("bearer ")) {
    const bearerToken = authHeader.slice(7).trim();
    if (TWO_FA_TOKEN_RE.test(bearerToken)) {
      return bearerToken;
    }
  }

  return String(
    (body && (body.session_2fa_token || body.token)) ||
      (queryParams && (queryParams.session_2fa_token || queryParams.token)) ||
      ""
  ).trim();
}

function extractFirebaseIdToken(headers, body, queryParams) {
  const firebaseHeader = getHeaderCaseInsensitive(headers, "x-firebase-token");
  if (firebaseHeader) return firebaseHeader;

  const authHeader = getHeaderCaseInsensitive(headers, "authorization");
  if (authHeader.toLowerCase().startsWith("bearer ")) {
    const bearerToken = authHeader.slice(7).trim();
    if (bearerToken && !TWO_FA_TOKEN_RE.test(bearerToken)) {
      return bearerToken;
    }
  }

  return String(
    (body && (body.id_token || body.idToken)) ||
      (queryParams && (queryParams.id_token || queryParams.idToken)) ||
      ""
  ).trim();
}

/**
- Удаляет просроченные документы из `admin_2fa_sessions`, у которых `expires_at <= now`.
- Работает ограниченными пакетами (батчами), чтобы коллекция не разрасталась бесконечно.
 */
async function cleanupExpired2FASessions(
  db,
  { now = nowSec(), batchSize = 100, maxBatches = 1 } = {}
) {
  let deleted = 0;
  const safeBatchSize = Math.max(1, Math.min(450, Math.floor(Number(batchSize) || 100)));
  const safeMaxBatches = Math.max(1, Math.min(25, Math.floor(Number(maxBatches) || 1)));

  try {
    for (let i = 0; i < safeMaxBatches; i++) {
      const snap = await db
        .collection("admin_2fa_sessions")
        .where("expires_at", "<=", now)
        .limit(safeBatchSize)
        .get();
      if (!snap || snap.empty) break;

      const batch = db.batch();
      for (const doc of snap.docs) {
        batch.delete(doc.ref);
      }
      await batch.commit();
      deleted += snap.docs.length;

      if (snap.docs.length < safeBatchSize) break;
    }
  } catch (err) {
    console.error("cleanupExpired2FASessions error:", err);
  }
  return { deleted };
}

/**
- Проверяет, что запись доверенного устройства существует, не отозвана и не истекла.
 */
async function isTrustedDeviceStillValid(db, uid, deviceId, now = nowSec()) {
  if (!uid || !deviceId || !DEVICE_ID_RE.test(deviceId)) {
    return false;
  }
  const ref = db.collection("admin_trusted_devices").doc(`${uid}_${deviceId}`);
  const snap = await ref.get();
  if (!snap.exists) {
    return false;
  }
  const data = snap.data() || {};
  const trustedUntil = Number(data.trusted_until || 0);
  if (
    data.revoked === true ||
    String(data.uid || "") !== uid ||
    String(data.device_id || "") !== deviceId ||
    trustedUntil <= now
  ) {
    await ref.delete().catch(() => {});
    return false;
  }
  return true;
}

async function verifySession2FAToken(db, token, { runCleanup = true } = {}) {
  const now = nowSec();

  if (runCleanup) {
    await cleanupExpired2FASessions(db, { now, batchSize: 100, maxBatches: 1 });
  }

  if (!token || !TWO_FA_TOKEN_RE.test(token)) {
    return null;
  }

  const ref = db.collection("admin_2fa_sessions").doc(token);
  const snap = await ref.get();
  if (!snap.exists) {
    return null;
  }

  const data = snap.data() || {};
  const expiresAt = Number(data.expires_at || 0);
  const email = String(data.email || "").trim().toLowerCase();
  const uid = String(data.uid || "").trim();
  const deviceId = String(data.device_id || "").trim();
  const boundToTrustedDevice = Boolean(deviceId && data.trusted_device !== false);

  if (expiresAt <= now || email !== ADMIN_EMAIL) {
    await ref.delete().catch(() => {});
    return null;
  }

  // Если сессия привязана к доверенному устройству, проверяем, что оно не отозвано и не истекло.
  if (boundToTrustedDevice) {
    const stillTrusted = await isTrustedDeviceStillValid(db, uid, deviceId, now);
    if (!stillTrusted) {
      await ref.delete().catch(() => {});
      return null;
    }
  }

  return {
    token,
    uid,
    email,
    action: String(data.action || ""),
    deviceId,
    trustedDevice: boundToTrustedDevice,
    expiresAt,
  };
}

/**
- Единая авторизация администратора для эндпоинтов управления промокодами и доверенными устройствами.
- Принимает любой из 3 валидных способов подтверждения для list/create/delete/revoke:
-   1. Telegram WebApp initData (подпись HMAC-SHA256 + ADMIN_TELEGRAM_ID)
-   2. Токен 2FA-сессии (session_2fa_token / X-2FA-Token)
-   3. Firebase Admin ID Token (X-Firebase-Token / id_token / Authorization: Bearer <jwt>)
 */
async function authorizeAdminRequest(db, headers, body, queryParams) {
  const initData = extractTelegramInitData(headers, body, queryParams);
  const sessionToken = extractSession2FAToken(headers, body, queryParams);
  const firebaseIdToken = extractFirebaseIdToken(headers, body, queryParams);

  // 1. Telegram WebApp initData (вкладка админки в Mini App)
  if (initData) {
    const auth = verifyTelegramInitData(initData);
    if (auth) {
      if (!isAdminUser(auth.user)) {
        return { ok: false, status: 403, error: "Доступ запрещён" };
      }
      const adminIdentity = await resolveAdminIdentity(db, { email: ADMIN_EMAIL }).catch(() => null);
      return {
        ok: true,
        via: "telegram_init_data",
        actor: `tg_admin_${auth.user.id}`,
        uid: adminIdentity && adminIdentity.ok ? adminIdentity.uid : "",
        tgUser: auth.user,
      };
    }
    if (!sessionToken && !firebaseIdToken) {
      return {
        ok: false,
        status: 401,
        error: "Недействительная подпись Telegram WebApp (initData). Откройте страницу через Telegram.",
      };
    }
  }

  // 2. Токен 2FA-сессии (админ-панель на ПК / Android)
  if (sessionToken) {
    const session = await verifySession2FAToken(db, sessionToken);
    if (session) {
      return {
        ok: true,
        via: "session_2fa_token",
        actor: session.uid || ADMIN_EMAIL,
        uid: session.uid,
        session,
      };
    }
    if (!firebaseIdToken) {
      return {
        ok: false,
        status: 401,
        error: "Недействительный или истёкший session_2fa_token. Пройдите 2FA-подтверждение через Telegram.",
      };
    }
  }

  // 3. Firebase Admin ID Token (например, прямой запрос из админки Android)
  if (firebaseIdToken) {
    try {
      const decoded = await getAuth().verifyIdToken(firebaseIdToken);
      const email = String(decoded.email || "").trim().toLowerCase();
      if (email !== ADMIN_EMAIL) {
        return { ok: false, status: 403, error: "Доступ запрещён: требуется аккаунт администратора." };
      }
      return {
        ok: true,
        via: "firebase_id_token",
        actor: String(decoded.uid || ADMIN_EMAIL),
        uid: String(decoded.uid || ""),
      };
    } catch (authErr) {
      console.error("authorizeAdminRequest verifyIdToken failed:", authErr?.code || authErr?.message || authErr);
      return {
        ok: false,
        status: 401,
        error: "Сессия Firebase истекла или недействительна. Перезайдите в аккаунт.",
      };
    }
  }

  return {
    ok: false,
    status: 401,
    error: "Требуется авторизация администратора (Telegram initData или session_2fa_token).",
  };
}

// ==================== ОБРАБОТЧИКИ 2FA И ЗАЩИЩЁННОЙ АДМИНКИ ====================

async function handle2FASend(body, queryParams) {
  const db = getDb();
  const email = body.email ?? (queryParams && queryParams.email) ?? "";
  const uid = body.uid ?? (queryParams && queryParams.uid) ?? "";
  const rawAction =
    body.action ??
    body.type ??
    (queryParams && (queryParams.action || queryParams.type)) ??
    "login";
  const action = String(rawAction).trim().toLowerCase() || "login";

  if (!TWO_FA_ACTIONS.has(action)) {
    return [400, { ok: false, error: "Некорректный тип действия. Допустимые значения: 'login' или 'admin_grant'" }];
  }

  const identity = await resolveAdminIdentity(db, { email, uid });
  if (!identity.ok) {
    return [identity.status, { ok: false, error: identity.error }];
  }

  const code = String(crypto.randomInt(100000, 1000000));
  const now = nowSec();
  const expiresAt = now + TWO_FA_CODE_TTL_SEC;

  // 1. Сначала записываем 6-значный код в Firestore
  await db.collection("admin_2fa_codes").doc(identity.uid).set({
    code,
    expires_at: expiresAt,
    attempts: 0,
    action,
    email: ADMIN_EMAIL,
    created_at: now,
  });

  // 2. Затем отправляем сообщение в Telegram через IPv4 (family: 4) с таймаутом 12 секунд
  try {
    await telegramRequest(
      "sendMessage",
      {
        chat_id: TELEGRAM_ADMIN_ID,
        text: `🔐 Код подтверждения входа / действия в Lainy Anime Tracker v1.9.0: ${code} (действует 3 минуты)`,
      },
      TELEGRAM_API_TIMEOUT_MS
    );

    return [
      200,
      {
        ok: true,
        code_saved: true,
        telegram_sent: true,
        uid: identity.uid,
        expires_at: expiresAt,
      },
    ];
  } catch (tgErr) {
    console.error("2FA Telegram sendMessage failed:", tgErr);
    return [
      200,
      {
        ok: true,
        code_saved: true,
        telegram_sent: false,
        warning: "Код сохранён в Firestore, но Telegram API задержал ответ",
        uid: identity.uid,
        expires_at: expiresAt,
      },
    ];
  }
}

async function handle2FACheck(event, body, queryParams) {
  const db = getDb();
  const uid = String(body.uid ?? (queryParams && queryParams.uid) ?? "").trim();
  const email = String(body.email ?? (queryParams && queryParams.email) ?? "").trim();
  const deviceId = String(body.device_id ?? (queryParams && queryParams.device_id) ?? "").trim();

  if (!deviceId || !DEVICE_ID_RE.test(deviceId)) {
    return [400, { ok: false, error: "Некорректный или отсутствующий device_id" }];
  }

  const identity = await resolveAdminIdentity(db, { email, uid });
  if (!identity.ok) {
    return [identity.status, { ok: false, error: identity.error }];
  }

  const clientIp = getClientIp(event);
  const now = nowSec();

  // Автоочистка просроченных сессий при каждой проверке 2FA
  await cleanupExpired2FASessions(db, { now, batchSize: 100, maxBatches: 1 });

  const docId = `${identity.uid}_${deviceId}`;
  const docRef = db.collection("admin_trusted_devices").doc(docId);
  const snap = await docRef.get();

  if (!snap.exists) {
    return [200, { ok: true, trusted: false, reason: "device_not_trusted" }];
  }

  const data = snap.data() || {};
  const trustedUntil = Number(data.trusted_until || 0);

  if (
    data.revoked === true ||
    String(data.uid || "") !== identity.uid ||
    String(data.device_id || "") !== deviceId ||
    trustedUntil <= now
  ) {
    await docRef.delete().catch(() => {});
    return [
      200,
      {
        ok: true,
        trusted: false,
        reason: trustedUntil <= now ? "trusted_device_expired" : "device_revoked",
      },
    ];
  }

  // Обновляем время последнего использования и IP, не сбрасывая доверенное устройство при смене динамического IP
  await docRef
    .set(
      {
        last_used_at: now,
        last_ip: clientIp,
      },
      { merge: true }
    )
    .catch(() => {});

  const sessionToken = crypto.randomBytes(32).toString("hex");
  const sessionExpiresAt = now + TWO_FA_SESSION_TTL_SEC;
  await db.collection("admin_2fa_sessions").doc(sessionToken).set({
    uid: identity.uid,
    email: ADMIN_EMAIL,
    action: "login",
    device_id: deviceId,
    trusted_device: true,
    ip: clientIp,
    created_at: now,
    expires_at: sessionExpiresAt,
  });

  return [
    200,
    {
      ok: true,
      trusted: true,
      session_2fa_token: sessionToken,
      token: sessionToken,
      expires_at: sessionExpiresAt,
      trusted_until: trustedUntil,
    },
  ];
}

function parseTrustDeviceFlag(body, queryParams) {
  const raw =
    body && body.trust_device !== undefined
      ? body.trust_device
      : body && body.remember_device !== undefined
        ? body.remember_device
        : queryParams && queryParams.trust_device !== undefined
          ? queryParams.trust_device
          : undefined;
  if (raw === undefined || raw === null || raw === "") return true;
  if (typeof raw === "boolean") return raw;
  const normalized = String(raw).trim().toLowerCase();
  return !(normalized === "false" || normalized === "0" || normalized === "no");
}

async function handle2FAVerify(event, body, queryParams) {
  const db = getDb();
  let uid = String(body.uid ?? (queryParams && queryParams.uid) ?? "").trim();
  const email = String(body.email ?? (queryParams && queryParams.email) ?? "").trim();
  const code = String(body.code ?? (queryParams && queryParams.code) ?? "").trim();
  const deviceId = String(body.device_id ?? (queryParams && queryParams.device_id) ?? "").trim();
  const rawDeviceName = String(body.device_name ?? (queryParams && queryParams.device_name) ?? "").trim();
  const deviceName = (rawDeviceName || "Неизвестное устройство").slice(0, 120);
  const clientIp = getClientIp(event);
  const wantsTrustDevice = parseTrustDeviceFlag(body, queryParams);

  if (!uid && email) {
    const identity = await resolveAdminIdentity(db, { email });
    if (!identity.ok) {
      return [identity.status, { ok: false, error: identity.error }];
    }
    uid = identity.uid;
  }

  if (!uid || !UID_RE.test(uid)) {
    return [400, { ok: false, error: "Некорректный или отсутствующий UID" }];
  }
  if (!TWO_FA_CODE_RE.test(code)) {
    return [400, { ok: false, error: "Код подтверждения должен состоять из 6 цифр" }];
  }

  const codeRef = db.collection("admin_2fa_codes").doc(uid);
  const now = nowSec();
  const canSaveTrustedDevice = Boolean(wantsTrustDevice && deviceId && DEVICE_ID_RE.test(deviceId));

  const checkResult = await db.runTransaction(async (tx) => {
    const snap = await tx.get(codeRef);
    if (!snap.exists) {
      return { status: 401, error: "Код подтверждения не найден или уже использован. Запросите новый код." };
    }

    const data = snap.data() || {};
    const savedCode = String(data.code || "");
    const expiresAt = Number(data.expires_at || 0);
    const attempts = Number(data.attempts || 0);

    if (expiresAt <= now) {
      tx.delete(codeRef);
      return { status: 401, error: "Срок действия кода истёк. Запросите новый код." };
    }

    if (attempts >= TWO_FA_MAX_ATTEMPTS) {
      tx.delete(codeRef);
      return { status: 429, error: "Превышено максимальное количество попыток (3). Запросите новый код." };
    }

    if (!safeTimingEqualStr(code, savedCode)) {
      const nextAttempts = attempts + 1;
      if (nextAttempts >= TWO_FA_MAX_ATTEMPTS) {
        tx.delete(codeRef);
        return {
          status: 429,
          error: "Неверный код. Превышено максимальное количество попыток (3), код аннулирован.",
          attemptsLeft: 0,
        };
      }
      tx.update(codeRef, { attempts: nextAttempts });
      return {
        status: 401,
        error: "Неверный код подтверждения.",
        attemptsLeft: TWO_FA_MAX_ATTEMPTS - nextAttempts,
      };
    }

    const sessionToken = crypto.randomBytes(32).toString("hex");
    const sessionExpiresAt = now + TWO_FA_SESSION_TTL_SEC;
    const sessionRef = db.collection("admin_2fa_sessions").doc(sessionToken);
    const trustedUntil = canSaveTrustedDevice ? now + TWO_FA_TRUSTED_DEVICE_TTL_SEC : 0;

    tx.delete(codeRef);
    tx.set(sessionRef, {
      uid,
      email: ADMIN_EMAIL,
      action: String(data.action || "login"),
      device_id: canSaveTrustedDevice ? deviceId : "",
      trusted_device: canSaveTrustedDevice,
      ip: clientIp,
      created_at: now,
      expires_at: sessionExpiresAt,
    });

    if (canSaveTrustedDevice) {
      const trustedRef = db.collection("admin_trusted_devices").doc(`${uid}_${deviceId}`);
      tx.set(trustedRef, {
        uid,
        device_id: deviceId,
        device_name: deviceName,
        ip: clientIp,
        last_ip: clientIp,
        verified_at: now,
        last_used_at: now,
        trusted_until: trustedUntil,
        revoked: false,
      });
    }

    return {
      status: 200,
      ok: true,
      token: sessionToken,
      expires_at: sessionExpiresAt,
      trusted_until: trustedUntil,
    };
  });

  if (!checkResult.ok) {
    const payload = { ok: false, error: checkResult.error };
    if (typeof checkResult.attemptsLeft === "number") {
      payload.attemptsLeft = checkResult.attemptsLeft;
    }
    return [checkResult.status, payload];
  }

  // Очищаем просроченные сессии после создания новой 2FA-сессии
  await cleanupExpired2FASessions(db, { now, batchSize: 100, maxBatches: 1 });

  const notifyLines = [
    "✅ Подтверждён вход администратора в Lainy Anime Tracker",
    `📱 Устройство: ${deviceName}`,
    `🌐 IP: ${clientIp}`,
  ];
  if (canSaveTrustedDevice) {
    notifyLines.push("🛡 Устройство добавлено в доверенные на 30 дней.");
  }
  await telegramRequest(
    "sendMessage",
    {
      chat_id: TELEGRAM_ADMIN_ID,
      text: notifyLines.join("\n"),
    },
    TELEGRAM_API_TIMEOUT_MS
  ).catch((err) => {
    console.error("2FA verify Telegram notification failed:", err);
  });

  return [
    200,
    {
      ok: true,
      token: checkResult.token,
      session_2fa_token: checkResult.token,
      expires_at: checkResult.expires_at,
      trusted_until: checkResult.trusted_until,
      trusted_device_saved: canSaveTrustedDevice,
    },
  ];
}

async function handleTrustedDevicesList(headers, body, queryParams) {
  const db = getDb();
  const authResult = await authorizeAdminRequest(db, headers, body, queryParams);
  if (!authResult.ok) {
    return [authResult.status, { ok: false, error: authResult.error }];
  }

  const now = nowSec();
  await cleanupExpired2FASessions(db, { now, batchSize: 100, maxBatches: 1 });

  const snap = await db.collection("admin_trusted_devices").get();
  const devices = [];
  const expiredRefs = [];

  for (const doc of snap.docs) {
    const data = doc.data() || {};
    const trustedUntil = Number(data.trusted_until || 0);
    if (data.revoked === true || trustedUntil <= now) {
      expiredRefs.push(doc.ref);
      continue;
    }
    devices.push({
      id: doc.id,
      uid: String(data.uid || ""),
      device_id: String(data.device_id || ""),
      device_name: String(data.device_name || "Неизвестное устройство"),
      ip: String(data.ip || ""),
      last_ip: String(data.last_ip || data.ip || ""),
      verified_at: Number(data.verified_at || 0),
      last_used_at: Number(data.last_used_at || data.verified_at || 0),
      trusted_until: trustedUntil,
    });
  }

  // Удаляем просроченные или отозванные документы доверенных устройств, найденные при получении списка
  if (expiredRefs.length > 0) {
    try {
      for (let i = 0; i < expiredRefs.length; i += 450) {
        const batch = db.batch();
        for (const ref of expiredRefs.slice(i, i + 450)) {
          batch.delete(ref);
        }
        await batch.commit();
      }
    } catch (err) {
      console.error("Cleanup expired trusted devices error:", err);
    }
  }

  devices.sort((a, b) => (b.last_used_at || b.verified_at || 0) - (a.last_used_at || a.verified_at || 0));

  return [200, { ok: true, devices }];
}

async function revokeSessionsForDevice(db, deviceId) {
  let deleted = 0;
  const query = deviceId
    ? db.collection("admin_2fa_sessions").where("device_id", "==", deviceId)
    : db.collection("admin_2fa_sessions").where("trusted_device", "==", true);
  const snap = await query.get();
  if (!snap || snap.empty) return 0;

  for (let i = 0; i < snap.docs.length; i += 450) {
    const batch = db.batch();
    for (const doc of snap.docs.slice(i, i + 450)) {
      batch.delete(doc.ref);
    }
    await batch.commit();
    deleted += Math.min(450, snap.docs.length - i);
  }
  return deleted;
}

async function handleTrustedDeviceRevoke(headers, body, queryParams, pathDeviceId = "") {
  const db = getDb();
  const authResult = await authorizeAdminRequest(db, headers, body, queryParams);
  if (!authResult.ok) {
    return [authResult.status, { ok: false, error: authResult.error }];
  }

  const revokeAll = Boolean(body.revoke_all || body.all || (queryParams && queryParams.revoke_all === "1"));
  const rawDeviceId = String(
    pathDeviceId ||
      body.device_id ||
      body.deviceId ||
      body.trusted_device_id ||
      (queryParams && (queryParams.device_id || queryParams.deviceId)) ||
      ""
  ).trim();

  let targetUid = String(body.uid || (queryParams && queryParams.uid) || authResult.uid || "").trim();
  if (!targetUid) {
    const adminIdentity = await resolveAdminIdentity(db, { email: ADMIN_EMAIL });
    if (adminIdentity.ok) targetUid = adminIdentity.uid;
  }

  if (revokeAll) {
    const snap = await db.collection("admin_trusted_devices").get();
    let revokedCount = 0;
    const affectedUids = new Set();
    if (targetUid) affectedUids.add(targetUid);

    if (snap && !snap.empty) {
      for (let i = 0; i < snap.docs.length; i += 450) {
        const batch = db.batch();
        for (const doc of snap.docs.slice(i, i + 450)) {
          const d = doc.data() || {};
          if (d.uid) affectedUids.add(String(d.uid));
          batch.delete(doc.ref);
          revokedCount++;
        }
        await batch.commit();
      }
    }

    for (const uid of affectedUids) {
      const uRef = db.collection("users").doc(uid);
      const uSnap = await uRef.get().catch(() => null);
      if (uSnap && uSnap.exists) {
        await uRef.update({ trusted_devices: {} }).catch(() => {});
      }
    }

    const sessionsRevoked = await revokeSessionsForDevice(db, null);
    await cleanupExpired2FASessions(db, { batchSize: 100, maxBatches: 1 });

    return [
      200,
      {
        ok: true,
        revoked_all: true,
        revoked_devices: revokedCount,
        revoked_sessions: sessionsRevoked,
        message: "Все доверенные устройства отозваны. Повторный вход потребует 2FA.",
      },
    ];
  }

  if (!rawDeviceId || !DEVICE_ID_RE.test(rawDeviceId)) {
    return [400, { ok: false, error: "Укажите корректный device_id доверенного устройства" }];
  }

  let deletedDoc = false;
  let resolvedUid = targetUid;

  if (resolvedUid) {
    const directRef = db.collection("admin_trusted_devices").doc(`${resolvedUid}_${rawDeviceId}`);
    const directSnap = await directRef.get();
    if (directSnap.exists) {
      await directRef.delete();
      deletedDoc = true;
    }
  }

  // Также ищем по device_id на случай, если uid не был передан или отличается
  const byDeviceSnap = await db
    .collection("admin_trusted_devices")
    .where("device_id", "==", rawDeviceId)
    .get();
  if (byDeviceSnap && !byDeviceSnap.empty) {
    const batch = db.batch();
    for (const doc of byDeviceSnap.docs) {
      const d = doc.data() || {};
      if (!resolvedUid && d.uid) resolvedUid = String(d.uid);
      batch.delete(doc.ref);
      deletedDoc = true;
    }
    await batch.commit();
  }

  // Синхронизируем зеркальную карту users/{uid}.trusted_devices (update заменяет её целиком)
  if (resolvedUid) {
    const userRef = db.collection("users").doc(resolvedUid);
    const userSnap = await userRef.get().catch(() => null);
    if (userSnap && userSnap.exists) {
      const userData = userSnap.data() || {};
      if (userData.trusted_devices && typeof userData.trusted_devices === "object" && rawDeviceId in userData.trusted_devices) {
        const nextMap = { ...userData.trusted_devices };
        delete nextMap[rawDeviceId];
        await userRef.update({ trusted_devices: nextMap }).catch(() => {});
        deletedDoc = true;
      }
    }
  }

  // Немедленно завершаем все активные 2FA-сессии, выданные для этого устройства
  const sessionsRevoked = await revokeSessionsForDevice(db, rawDeviceId);
  await cleanupExpired2FASessions(db, { batchSize: 100, maxBatches: 1 });

  if (!deletedDoc && sessionsRevoked === 0) {
    return [404, { ok: false, error: "Доверенное устройство не найдено." }];
  }

  return [
    200,
    {
      ok: true,
      device_id: rawDeviceId,
      revoked: true,
      revoked_sessions: sessionsRevoked,
      message: "Доверенное устройство отозвано. Для следующего действия потребуется 2FA.",
    },
  ];
}

async function handleAdminGrantWith2FA(headers, body, queryParams) {
  const db = getDb();
  const token = extractSession2FAToken(headers, body, queryParams);
  const session = await verifySession2FAToken(db, token);

  if (!session) {
    return [
      401,
      {
        ok: false,
        error: "Недействительный или истёкший session_2fa_token. Пройдите 2FA-подтверждение через Telegram.",
      },
    ];
  }

  const email = String(body.email || "").trim().toLowerCase();
  if (!EMAIL_RE.test(email)) {
    return [400, { ok: false, error: "Введите корректный Email пользователя" }];
  }

  const rawAction = String(body.action || "").trim().toLowerCase();
  const rawTier = String(body.tier || "").trim().toLowerCase();
  const isRevoke =
    rawAction === "revoke" ||
    rawTier === "free" ||
    body.revoke === true;

  const targetUser = await resolveUserByEmailOrAuth(db, email);
  if (!targetUser || !targetUser.uid) {
    return [404, { ok: false, error: "Пользователь с таким Email не найден в Firebase" }];
  }

  const now = nowSec();
  const userRef = db.collection("users").doc(targetUser.uid);

  if (isRevoke) {
    await userRef.set(
      {
        email,
        subscription_tier: "free",
        subscription_expires_at: 0,
        subscription_permanent: false,
        granted_by: `admin_2fa_${session.uid}`,
        updated_at: now,
      },
      { merge: true }
    );

    return [
      200,
      {
        ok: true,
        action: "revoke",
        uid: targetUser.uid,
        email,
        tier: "free",
        permanent: false,
        expiresAt: 0,
      },
    ];
  }

  const tier = rawTier === "special" ? "special" : "premium";
  if (rawTier && rawTier !== "premium" && rawTier !== "special") {
    return [400, { ok: false, error: "Некорректный тариф. Допустимые значения: 'premium', 'special' или 'free'" }];
  }

  const permanent = Boolean(body.permanent);
  const days = Math.floor(Number(body.days || 0));

  if (!permanent && (!Number.isFinite(days) || days < 1 || days > 3650)) {
    return [400, { ok: false, error: "Укажите количество дней от 1 до 3650 или установите permanent: true" }];
  }

  const expiresAt = permanent ? 0 : now + days * DAY_SEC;

  await userRef.set(
    {
      email,
      subscription_tier: tier,
      subscription_expires_at: expiresAt,
      subscription_permanent: permanent,
      granted_by: `admin_2fa_${session.uid}`,
      updated_at: now,
    },
    { merge: true }
  );

  return [
    200,
    {
      ok: true,
      action: "grant",
      uid: targetUser.uid,
      email,
      tier,
      permanent,
      days: permanent ? 0 : days,
      expiresAt,
    },
  ];
}

// ==================== СБРОС ПАРОЛЯ (КРАСИВОЕ HTML-ПИСЬМО) ====================

const RESET_RATE_MAP = new Map();
const RESET_COOLDOWN_SEC = 60;

function escapeHtml(str) {
  return String(str || "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

function buildResetPasswordHtml(email, resetLink) {
  const safeEmail = escapeHtml(email);
  const safeLink = escapeHtml(resetLink);
  return `<!DOCTYPE html><html lang="ru"><head><meta charset="UTF-8"/><meta name="viewport" content="width=device-width,initial-scale=1.0"/><title>Сброс пароля — Lainy Anime Tracker</title></head><body style="margin:0;padding:0;background-color:#0B0F19;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,Helvetica,Arial,sans-serif;color:#E2E8F0;"><table role="presentation" width="100%" cellspacing="0" cellpadding="0" border="0" style="background-color:#0B0F19;padding:32px 16px;"><tr><td align="center"><table role="presentation" width="100%" cellspacing="0" cellpadding="0" border="0" style="max-width:520px;background-color:#141A2B;border:1px solid #2A3452;border-radius:18px;overflow:hidden;"><tr><td style="height:4px;background:linear-gradient(90deg,#38BDF8 0%,#A855F7 55%,#EC4899 100%);font-size:0;line-height:0;">&nbsp;</td></tr><tr><td align="center" style="padding:28px 28px 12px 28px;"><img src="https://lainytracker.ru/assets/icon.png" alt="Lainy Anime Tracker" width="68" height="68" style="display:block;border-radius:16px;border:1px solid #38BDF8;"/><div style="margin-top:14px;font-size:20px;font-weight:700;color:#F8FAFC;letter-spacing:0.2px;">Lainy Anime Tracker</div><div style="margin-top:4px;font-size:13px;color:#38BDF8;">Сброс пароля от аккаунта</div></td></tr><tr><td style="padding:12px 28px 8px 28px;font-size:15px;line-height:1.6;color:#CBD5E1;"><p style="margin:0 0 12px 0;">Привет! 👋</p><p style="margin:0 0 16px 0;">Мы получили запрос на сброс пароля для аккаунта <strong style="color:#F8FAFC;">${safeEmail}</strong>. Нажми на кнопку ниже, чтобы задать новый пароль:</p></td></tr><tr><td align="center" style="padding:8px 28px 20px 28px;"><a href="${safeLink}" target="_blank" style="display:inline-block;padding:14px 32px;background:linear-gradient(90deg,#38BDF8 0%,#A855F7 100%);color:#FFFFFF;text-decoration:none;font-size:15px;font-weight:700;border-radius:12px;">Сбросить пароль</a></td></tr><tr><td style="padding:0 28px 24px 28px;"><div style="background-color:#0B0F19;border:1px solid #222B45;border-radius:12px;padding:12px 14px;font-size:12px;line-height:1.5;color:#94A3B8;word-break:break-all;">Если кнопка не открывается, скопируй и вставь эту ссылку в браузер:<br/><a href="${safeLink}" style="color:#38BDF8;text-decoration:none;">${safeLink}</a></div><p style="margin:16px 0 0 0;font-size:13px;line-height:1.5;color:#94A3B8;">Если ты не запрашивал сброс пароля — просто проигнорируй это письмо. Твой текущий пароль останется без изменений.</p></td></tr><tr><td align="center" style="padding:16px 28px 22px 28px;border-top:1px solid #222B45;font-size:12px;color:#64748B;">С уважением, команда <strong style="color:#94A3B8;">Lainy Anime Tracker</strong><br/><a href="https://lainytracker.ru" style="color:#38BDF8;text-decoration:none;">lainytracker.ru</a></td></tr></table></td></tr></table></body></html>`;
}

async function sendEmailViaResend({ to, subject, html, text }) {
  const apiKey = String(process.env.RESEND_API_KEY || "").trim();
  const from = String(
    process.env.MAIL_FROM || "Lainy Anime Tracker <noreply@lainytracker.ru>"
  ).trim();

  if (!apiKey) {
    const err = new Error("RESEND_API_KEY is not configured");
    err.code = "RESEND_NOT_CONFIGURED";
    throw err;
  }

  const res = await fetch("https://api.resend.com/emails", {
    method: "POST",
    headers: {
      Authorization: `Bearer ${apiKey}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({ from, to: [to], subject, html, text }),
  });

  if (!res.ok) {
    const errText = await res.text().catch(() => "");
    throw new Error(`Resend HTTP ${res.status}: ${errText.slice(0, 300)}`);
  }

  return res.json().catch(() => ({}));
}

async function handlePasswordReset(body, queryParams) {
  const email = String(
    (body && body.email) ?? (queryParams && queryParams.email) ?? ""
  )
    .trim()
    .toLowerCase();

  if (!EMAIL_RE.test(email)) {
    return [400, { ok: false, error: "Укажи корректный Email." }];
  }

  if (!String(process.env.RESEND_API_KEY || "").trim()) {
    return [
      503,
      { ok: false, fallback: true, error: "Почтовый сервис (RESEND_API_KEY) не настроен." },
    ];
  }

  const now = nowSec();
  const lastAt = RESET_RATE_MAP.get(email) || 0;
  if (now - lastAt < RESET_COOLDOWN_SEC) {
    return [
      429,
      {
        ok: false,
        error: "Письмо уже отправлялось недавно. Подожди минуту и попробуй снова.",
      },
    ];
  }
  RESET_RATE_MAP.set(email, now);

  try {
    const redirectUrl = String(process.env.RESET_REDIRECT_URL || "").trim();
    const actionCodeSettings = redirectUrl
      ? { url: redirectUrl, handleCodeInApp: false }
      : undefined;

    const resetLink = await getAuth().generatePasswordResetLink(
      email,
      actionCodeSettings
    );
    const html = buildResetPasswordHtml(email, resetLink);
    const text =
      `Привет!\n\n` +
      `Мы получили запрос на сброс пароля для аккаунта ${email} в Lainy Anime Tracker.\n` +
      `Перейди по ссылке: ${resetLink}\n\n` +
      `Если ты не запрашивал сброс пароля — просто проигнорируй это письмо.`;

    await sendEmailViaResend({
      to: email,
      subject: "Сброс пароля в Lainy Anime Tracker",
      html,
      text,
    });

    return [
      200,
      {
        ok: true,
        message: "Если аккаунт с таким Email существует, письмо отправлено.",
      },
    ];
  } catch (err) {
    const code = err?.code || err?.errorInfo?.code || "";
    if (code === "auth/user-not-found") {
      return [
        200,
        {
          ok: true,
          message: "Если аккаунт с таким Email существует, письмо отправлено.",
        },
      ];
    }
    console.error("handlePasswordReset error:", err);
    return [
      500,
      {
        ok: false,
        fallback: true,
        error: "Не удалось отправить письмо через почтовый сервис.",
      },
    ];
  }
}

// ==================== ОБРАБОТЧИКИ API (TELEGRAM MINI APP) ====================

async function handleApiMe(auth, body) {
  const db = getDb();
  const tgId = Number(auth.user.id);
  const adminFlag = isAdminUser(auth.user);

  const startParam = String(body.start_param || auth.startParam || "").trim();
  const parsed = parseStartParam(startParam);
  const requestedEmail = String(body.email || "").trim().toLowerCase();

  let found = null;

  // 1. Явная привязка по email
  if (requestedEmail) {
    if (!EMAIL_RE.test(requestedEmail)) {
      return [400, { ok: false, error: "Введите корректный Email" }];
    }
    found = await findUserByEmail(db, requestedEmail);
    if (!found) {
      return [404, { ok: false, error: "Пользователь с таким Email не найден в Firestore. Сначала войдите в приложение." }];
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

  // 2. Привязка через start_param pay_<uid>_<plan>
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

  // 3. Существующая привязка по telegram_id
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
    return [400, { ok: false, error: "Неизвестный тариф" }];
  }
  if (method !== "stars" && method !== "card") {
    return [400, { ok: false, error: "Неподдерживаемый способ оплаты" }];
  }

  let uid = String(body.uid || "").trim();
  let isGift = false;
  let giftLabel = "";
  const giftRecipient = String(body.gift_recipient || "").trim();

  if (giftRecipient) {
    isGift = true;
    const lowerRec = giftRecipient.toLowerCase();
    let foundGift = null;
    if (EMAIL_RE.test(lowerRec)) {
      foundGift = await resolveUserByEmailOrAuth(db, lowerRec);
    } else {
      const snapLower = await db
        .collection("users")
        .where("nickname_lower", "==", lowerRec)
        .limit(1)
        .get();
      if (!snapLower.empty) {
        const d = snapLower.docs[0];
        foundGift = { uid: d.id, data: d.data() || {} };
      } else {
        const snapExact = await db
          .collection("users")
          .where("nickname", "==", giftRecipient)
          .limit(1)
          .get();
        if (!snapExact.empty) {
          const d = snapExact.docs[0];
          foundGift = { uid: d.id, data: d.data() || {} };
        }
      }
    }
    if (!foundGift || !foundGift.uid) {
      return [404, { ok: false, error: `Получатель «${giftRecipient}» не найден. Проверьте никнейм или Email.` }];
    }
    uid = foundGift.uid;
    giftLabel = String(foundGift.data?.nickname || foundGift.data?.email || giftRecipient);
  } else if (!uid || !UID_RE.test(uid)) {
    const linked = await findUserByTelegramId(db, tgId);
    if (!linked) {
      return [400, { ok: false, error: "Аккаунт не привязан. Укажите Email трекера." }];
    }
    uid = linked.uid;
  }

  // Держим payload компактным (Telegram требует 1–128 байт)
  const payload = isGift
    ? `lainy:${uid}:${plan.key}:${tgId}:gift`
    : `lainy:${uid}:${plan.key}:${tgId}`;
  const invoiceTitle = isGift ? `🎁 Подарок: ${plan.title}` : plan.title;
  const invoiceDesc = isGift
    ? `Подарок подписки для ${giftLabel} (${plan.days} дн.)`
    : plan.description;

  let invoiceReq;
  if (method === "stars") {
    invoiceReq = {
      title: invoiceTitle,
      description: invoiceDesc,
      payload,
      provider_token: "",
      currency: "XTR",
      prices: [{ label: invoiceTitle, amount: plan.stars }],
    };
  } else {
    const providerToken = process.env.PAYMENT_PROVIDER_TOKEN || "";
    if (!providerToken) {
      return [503, { ok: false, error: "Оплата картой / СБП временно не настроена (нет PAYMENT_PROVIDER_TOKEN)" }];
    }
    invoiceReq = {
      title: invoiceTitle,
      description: invoiceDesc,
      payload,
      provider_token: providerToken,
      currency: "RUB",
      prices: [{ label: invoiceTitle, amount: plan.rub * 100 }],
    };
  }

  try {
    const invoiceUrl = await telegramRequest("createInvoiceLink", invoiceReq, TELEGRAM_API_TIMEOUT_MS);
    return [200, { ok: true, invoiceUrl }];
  } catch (err) {
    console.error("createInvoiceLink error:", err);
    return [
      502,
      {
        ok: false,
        error: `Не удалось создать счёт в Telegram: ${err.message || "network error"}`,
      },
    ];
  }
}

async function handleAdminSubscribers(auth, body) {
  if (!isAdminUser(auth.user)) return [403, { ok: false, error: "Доступ запрещён" }];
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
  if (!isAdminUser(auth.user)) return [403, { ok: false, error: "Доступ запрещён" }];
  const db = getDb();
  const uid = String(body.uid || "").trim();
  const days = Math.floor(Number(body.days || 0));
  if (!UID_RE.test(uid)) return [400, { ok: false, error: "Некорректный UID" }];
  if (!Number.isFinite(days) || days < 1 || days > 3650) {
    return [400, { ok: false, error: "Укажите количество дней от 1 до 3650" }];
  }

  const ref = db.collection("users").doc(uid);
  const snap = await ref.get();
  if (!snap.exists) return [404, { ok: false, error: "Пользователь не найден" }];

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
  if (!isAdminUser(auth.user)) return [403, { ok: false, error: "Доступ запрещён" }];
  const db = getDb();
  const uid = String(body.uid || "").trim();
  if (!UID_RE.test(uid)) return [400, { ok: false, error: "Некорректный UID" }];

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
  if (!isAdminUser(auth.user)) return [403, { ok: false, error: "Доступ запрещён" }];
  const db = getDb();
  const email = String(body.email || "").trim().toLowerCase();
  const permanent = Boolean(body.permanent);
  const days = Math.floor(Number(body.days || 0));

  if (!EMAIL_RE.test(email)) return [400, { ok: false, error: "Введите корректный Email" }];
  if (!permanent && (!Number.isFinite(days) || days < 1 || days > 3650)) {
    return [400, { ok: false, error: "Укажите корректный срок подписки" }];
  }

  const found = await findUserByEmail(db, email);
  if (!found) {
    return [404, { ok: false, error: "Пользователь с таким Email не найден в Firestore" }];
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

// ==================== ВЕБХУК TELEGRAM ====================

function parseInvoicePayload(payloadStr) {
  const parts = String(payloadStr || "").split(":");
  if (parts.length < 4 || parts[0] !== "lainy") return null;
  const uid = parts[1];
  const planKey = parts[2];
  const tgId = Number(parts[3] || 0);
  const isGift = parts[4] === "gift";
  const plan = PLANS[planKey];
  if (!UID_RE.test(uid) || !plan) return null;
  return { uid, plan, tgId, isGift };
}

async function handleTelegramWebhook(update) {
  // 1. Запрос pre_checkout_query (нужно ответить в течение 10 секунд)
  if (update.pre_checkout_query) {
    const pq = update.pre_checkout_query;
    const parsed = parseInvoicePayload(pq.invoice_payload);
    if (!parsed) {
      await telegramRequest("answerPreCheckoutQuery", {
        pre_checkout_query_id: pq.id,
        ok: false,
        error_message: "Некорректные данные платежа. Попробуйте снова в Mini App.",
      });
      return [200, { ok: true }];
    }
    await telegramRequest("answerPreCheckoutQuery", {
      pre_checkout_query_id: pq.id,
      ok: true,
    });
    return [200, { ok: true }];
  }

  // 2. Успешный платёж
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
      if (tgId > 0 && !parsed.isGift) userUpdate.telegram_id = tgId;
      const recipientTgId = userSnap.exists ? Number(userSnap.get("telegram_id") || 0) : 0;
      const recipientLabel = userSnap.exists
        ? String(userSnap.get("nickname") || userSnap.get("email") || parsed.uid)
        : parsed.uid;

      tx.set(userRef, userUpdate, { merge: true });
      tx.set(payRef, {
        uid: parsed.uid,
        telegram_id: tgId || null,
        is_gift: Boolean(parsed.isGift),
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

      return { duplicate: false, expiresAt: newExpires, recipientTgId, recipientLabel };
    });

    if (!result.duplicate && msg.chat && msg.chat.id) {
      const endDate = new Date(result.expiresAt * 1000).toLocaleDateString("ru-RU");
      const buyerText = parsed.isGift
        ? `🎁 Подарок успешно оплачен!\n\nПодписка «${parsed.plan.title}» активирована для ${result.recipientLabel} до ${endDate}.`
        : `✨ Оплата успешно получена!\n\nТариф «Premium» (${parsed.plan.title}) активирован до ${endDate}.\nПодписка автоматически обновится в Lainy Anime Tracker на Windows и Android.`;
      await telegramRequest("sendMessage", {
        chat_id: msg.chat.id,
        text: buyerText,
        reply_markup: {
          inline_keyboard: [
            [{ text: "✨ Открыть Lainy Premium", web_app: { url: MINIAPP_URL } }],
          ],
        },
      }).catch((e) => console.error("sendMessage after payment failed:", e));

      if (parsed.isGift && result.recipientTgId > 0 && result.recipientTgId !== msg.chat.id) {
        await telegramRequest("sendMessage", {
          chat_id: result.recipientTgId,
          text: `🎁 Вам подарили подписку Lainy Premium (${parsed.plan.title})!\n\nОна активна до ${endDate} на Windows и Android.`,
        }).catch((e) => console.error("sendMessage to gift recipient failed:", e));
      }
    }

    return [200, { ok: true, ...result }];
  }

  // 3. Админ-команды промокодов: /genpromo <days> [max_uses] и /delpromo <CODE>
  if (update.message && typeof update.message.text === "string") {
    const rawText = update.message.text.trim();
    const chatId = update.message.chat.id;

    if (/^\/genpromo(?:@\w+)?(?:\s|$)/i.test(rawText)) {
      if (!isAdminUser(update.message.from)) {
        await telegramRequest("sendMessage", {
          chat_id: chatId,
          text: "⛔ Команда доступна только администратору.",
        });
        return [200, { ok: true }];
      }

      const parts = rawText.split(/\s+/);
      const days = parts[1] !== undefined ? Math.floor(Number(parts[1])) : 30;
      const maxUses = parts[2] !== undefined ? Math.floor(Number(parts[2])) : 1;

      if (!Number.isFinite(days) || days < 1 || days > 3650) {
        await telegramRequest("sendMessage", {
          chat_id: chatId,
          text: "❌ Укажите количество дней от 1 до 3650.\nПример: /genpromo 30 1 (30 дней, 1 активация) или /genpromo 30 0 (безлимит).",
        });
        return [200, { ok: true }];
      }
      if (!Number.isFinite(maxUses) || maxUses < 0 || maxUses > 100000) {
        await telegramRequest("sendMessage", {
          chat_id: chatId,
          text: "❌ Укажите лимит активаций от 0 (безлимит) до 100000.\nПример: /genpromo 30 1",
        });
        return [200, { ok: true }];
      }

      const db = getDb();
      const created = await createPromoCodeDoc(db, {
        days,
        maxUses,
        createdBy: `tg_admin_${update.message.from.id}`,
      });
      if (!created.ok) {
        await telegramRequest("sendMessage", {
          chat_id: chatId,
          text: `❌ ${created.error}`,
        });
        return [200, { ok: true }];
      }

      const limitLabel =
        maxUses === 0
          ? "безлимитный"
          : maxUses === 1
            ? "1 активация (одноразовый)"
            : `до ${maxUses} активаций`;

      await telegramRequest("sendMessage", {
        chat_id: chatId,
        text: `🎟 Промокод создан:\n<code>${created.code}</code>\n\n📅 Срок: ${days} дн.\n🔢 Лимит: ${limitLabel}\n\nУдалить: /delpromo ${created.code}`,
        parse_mode: "HTML",
      });
      return [200, { ok: true, code: created.code, days, max_uses: maxUses }];
    }

    if (/^\/delpromo(?:@\w+)?(?:\s|$)/i.test(rawText)) {
      if (!isAdminUser(update.message.from)) {
        await telegramRequest("sendMessage", {
          chat_id: chatId,
          text: "⛔ Команда доступна только администратору.",
        });
        return [200, { ok: true }];
      }

      const parts = rawText.split(/\s+/);
      const code = String(parts[1] || "").trim().toUpperCase();
      if (!code || !PROMO_CODE_RE.test(code)) {
        await telegramRequest("sendMessage", {
          chat_id: chatId,
          text: "❌ Укажите корректный промокод для удаления.\nПример: /delpromo LAINY-XXXX-XXXX",
        });
        return [200, { ok: true }];
      }

      const db = getDb();
      const promoRef = db.collection("promo_codes").doc(code);
      const snap = await promoRef.get();
      if (!snap.exists) {
        await telegramRequest("sendMessage", {
          chat_id: chatId,
          text: `❌ Промокод <code>${code}</code> не найден в базе.`,
          parse_mode: "HTML",
        });
        return [200, { ok: true }];
      }

      await promoRef.delete();
      await telegramRequest("sendMessage", {
        chat_id: chatId,
        text: `🗑 Промокод <code>${code}</code> удалён из базы.`,
        parse_mode: "HTML",
      });
      return [200, { ok: true, deleted: code }];
    }
  }

  // 4. Команда /start
  if (update.message && typeof update.message.text === "string" && update.message.text.startsWith("/start")) {
    const chatId = update.message.chat.id;
    const parts = update.message.text.trim().split(/\s+/);
    const startArg = parts[1] || "";
    const webAppUrl = startArg
      ? `${MINIAPP_URL}?startapp=${encodeURIComponent(startArg)}`
      : MINIAPP_URL;

    await telegramRequest("sendMessage", {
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

// ==================== ПРОКСИ ПОИСКА ====================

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

async function handleSearchProxy(queryParams, body) {
  const q = String((queryParams && queryParams.q) ?? body.q ?? "").trim();
  const source = String((queryParams && queryParams.source) ?? body.source ?? "").trim().toLowerCase();

  if (!q) {
    return [400, { ok: false, error: "Параметр q (поисковый запрос) обязателен" }];
  }
  if (source !== "shikimori" && source !== "aniliberty") {
    return [400, { ok: false, error: "Параметр source должен быть 'shikimori' или 'aniliberty'" }];
  }

  const encodedQ = encodeURIComponent(q);
  const urls =
    source === "shikimori"
      ? [
          `${SHIKIMORI_API_BASE}/animes?search=${encodedQ}&limit=20`,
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
    return [502, { ok: false, error: `Не удалось получить данные от ${source}: ${err.message || "upstream error"}` }];
  }
}

async function handleShikimoriProxy(queryParams) {
  const rawPath = String((queryParams && queryParams.path) || "").trim();
  if (!rawPath) {
    return [400, { ok: false, error: "Параметр path обязателен" }];
  }

  let pathPart = rawPath;
  let embeddedQuery = "";
  const qIdx = rawPath.indexOf("?");
  if (qIdx >= 0) {
    pathPart = rawPath.slice(0, qIdx);
    embeddedQuery = rawPath.slice(qIdx + 1);
  }

  let cleanPath = pathPart.replace(/^\/+/, "");
  if (cleanPath.toLowerCase().startsWith("api/")) {
    cleanPath = cleanPath.slice(4);
  }
  cleanPath = cleanPath.replace(/^\/+/, "");

  if (
    !cleanPath ||
    cleanPath.includes("..") ||
    cleanPath.includes("://") ||
    /[\r\n\s]/.test(cleanPath)
  ) {
    return [400, { ok: false, error: "Некорректный параметр path" }];
  }

  const targetUrl = new URL(`${SHIKIMORI_API_BASE}/${cleanPath}`);
  if (embeddedQuery) {
    const embeddedParams = new URLSearchParams(embeddedQuery);
    for (const [k, v] of embeddedParams.entries()) {
      targetUrl.searchParams.append(k, v);
    }
  }
  if (queryParams && typeof queryParams === "object") {
    for (const [k, v] of Object.entries(queryParams)) {
      if (k === "route" || k === "path" || v === undefined || v === null) continue;
      targetUrl.searchParams.append(k, String(v));
    }
  }

  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), PROXY_TIMEOUT_MS);
  try {
    const resp = await fetch(targetUrl.toString(), {
      method: "GET",
      headers: {
        "User-Agent": PROXY_USER_AGENT,
        Accept: "application/json",
      },
      signal: controller.signal,
    });
    const text = await resp.text();
    let parsed = null;
    try {
      parsed = JSON.parse(text);
    } catch {
      parsed = null;
    }

    if (!resp.ok) {
      return [
        resp.status,
        parsed !== null
          ? parsed
          : { ok: false, error: `Shikimori вернул HTTP ${resp.status}` },
      ];
    }

    return [200, parsed !== null ? parsed : { ok: true, raw: text }];
  } catch (err) {
    console.error("Shikimori proxy error:", err);
    return [
      502,
      {
        ok: false,
        error: `Не удалось подключиться к Shikimori через прокси: ${err.message || "upstream error"}`,
      },
    ];
  } finally {
    clearTimeout(timer);
  }
}

// ==================== v2.0.0: ПРОМОКОДЫ И ПОЧАСОВЫЕ УВЕДОМЛЕНИЯ О НОВЫХ СЕРИЯХ ====================

const PROMO_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

function generatePromoCode() {
  const part = () => {
    const bytes = crypto.randomBytes(4);
    let out = "";
    for (let i = 0; i < 4; i++) {
      out += PROMO_ALPHABET[bytes[i] % PROMO_ALPHABET.length];
    }
    return out;
  };
  return `LAINY-${part()}-${part()}`;
}

function parsePromoMaxUses(rawValue) {
  if (rawValue === undefined || rawValue === "") {
    return { ok: true, value: 1 };
  }
  if (rawValue === null) {
    return { ok: true, value: 0 };
  }
  const n = Math.floor(Number(rawValue));
  if (!Number.isFinite(n) || n < 0 || n > 100000) {
    return { ok: false, error: "Лимит активаций (max_uses) должен быть от 0 (безлимит) до 100000." };
  }
  return { ok: true, value: n };
}

async function createPromoCodeDoc(db, { days, maxUses, createdBy, expiresAt = 0 }) {
  const now = nowSec();
  for (let attempt = 0; attempt < 5; attempt++) {
    const candidate = generatePromoCode();
    const ref = db.collection("promo_codes").doc(candidate);
    const snap = await ref.get();
    if (!snap.exists) {
      const doc = {
        code: candidate,
        days,
        max_uses: maxUses,
        used_count: 0,
        used_by: [],
        active: true,
        used: false,
        used_at: 0,
        created_at: now,
        created_by: createdBy,
      };
      if (expiresAt > 0) {
        doc.expires_at = expiresAt;
      }
      await ref.set(doc);
      return { ok: true, code: candidate, days, maxUses };
    }
  }
  return { ok: false, error: "Не удалось сгенерировать уникальный промокод" };
}

async function handlePromoList(headers, body, queryParams) {
  const db = getDb();
  const authResult = await authorizeAdminRequest(db, headers, body, queryParams);
  if (!authResult.ok) {
    return [authResult.status, { ok: false, error: authResult.error }];
  }

  const snap = await db.collection("promo_codes").get();
  const promos = [];
  for (const doc of snap.docs) {
    const d = doc.data() || {};
    const usedBy = Array.isArray(d.used_by) ? d.used_by : [];
    const maxUses =
      d.max_uses === null || d.max_uses === 0
        ? 0
        : d.max_uses === undefined
          ? 1
          : Math.max(0, Math.floor(Number(d.max_uses) || 0));
    const usedCount =
      typeof d.used_count === "number" && Number.isFinite(d.used_count)
        ? Math.max(0, Math.floor(d.used_count))
        : d.used === true
          ? Math.max(1, usedBy.length)
          : usedBy.length;
    promos.push({
      code: String(d.code || doc.id),
      days: Number(d.days || d.duration_days || 30),
      max_uses: maxUses,
      used_count: usedCount,
      active: d.active !== false && !(maxUses > 0 && usedCount >= maxUses),
      used: Boolean(d.used) || (maxUses > 0 && usedCount >= maxUses),
      created_at: Number(d.created_at || 0),
      expires_at: Number(d.expires_at || 0),
      created_by: String(d.created_by || ""),
    });
  }

  promos.sort((a, b) => (b.created_at || 0) - (a.created_at || 0));
  return [200, { ok: true, promos }];
}

async function handlePromoCreate(headers, body, queryParams) {
  const db = getDb();
  const authResult = await authorizeAdminRequest(db, headers, body, queryParams);
  if (!authResult.ok) {
    return [authResult.status, { ok: false, error: authResult.error }];
  }

  const days = Math.floor(Number(body.days ?? queryParams.days ?? 30));
  if (!Number.isFinite(days) || days < 1 || days > 3650) {
    return [400, { ok: false, error: "Укажите срок промокода от 1 до 3650 дней." }];
  }

  const rawMaxUses =
    body.max_uses !== undefined
      ? body.max_uses
      : body.maxUses !== undefined
        ? body.maxUses
        : queryParams.max_uses;
  const parsedMaxUses = parsePromoMaxUses(rawMaxUses);
  if (!parsedMaxUses.ok) {
    return [400, { ok: false, error: parsedMaxUses.error }];
  }

  const expiresAt = Math.max(0, Math.floor(Number(body.expires_at ?? queryParams.expires_at ?? 0) || 0));
  const created = await createPromoCodeDoc(db, {
    days,
    maxUses: parsedMaxUses.value,
    createdBy: authResult.actor,
    expiresAt,
  });
  if (!created.ok) {
    return [500, { ok: false, error: created.error }];
  }
  return [200, { ok: true, code: created.code, days: created.days, max_uses: created.maxUses }];
}

async function handlePromoDelete(headers, body, queryParams, pathCode = "") {
  const db = getDb();
  const authResult = await authorizeAdminRequest(db, headers, body, queryParams);
  if (!authResult.ok) {
    return [authResult.status, { ok: false, error: authResult.error }];
  }

  const rawCode = String(
    pathCode ||
      body.code ||
      body.promo_code ||
      body.promoCode ||
      (queryParams && (queryParams.code || queryParams.promo_code)) ||
      ""
  )
    .trim()
    .toUpperCase();
  if (!rawCode || !PROMO_CODE_RE.test(rawCode)) {
    return [400, { ok: false, error: "Введите корректный промокод для удаления." }];
  }

  const promoRef = db.collection("promo_codes").doc(rawCode);
  const snap = await promoRef.get();
  if (!snap.exists) {
    return [404, { ok: false, error: "Промокод не найден." }];
  }
  await promoRef.delete();
  return [200, { ok: true, code: rawCode, deleted: true, message: `Промокод ${rawCode} удалён.` }];
}

async function handlePromoRedeem(headers, body, queryParams) {
  const db = getDb();
  const rawCode = String(
    body.code || body.promo_code || body.promoCode || (queryParams && queryParams.code) || ""
  )
    .trim()
    .toUpperCase();
  if (!rawCode || !PROMO_CODE_RE.test(rawCode)) {
    return [400, { ok: false, error: "Введите корректный промокод." }];
  }

  const idToken = extractFirebaseIdToken(headers, body, queryParams);
  if (!idToken) {
    return [401, { ok: false, error: "Требуется авторизация (отсутствует Firebase ID Token)." }];
  }

  let uid = "";
  try {
    const decoded = await getAuth().verifyIdToken(idToken);
    uid = String(decoded.uid || "").trim();
  } catch (authErr) {
    console.error("handlePromoRedeem verifyIdToken failed:", authErr?.code || authErr?.message || authErr);
    return [
      401,
      {
        ok: false,
        error: "Сессия Firebase истекла или недействительна. Перезайдите в аккаунт.",
        reason: String(authErr?.code || authErr?.message || "invalid_id_token"),
      },
    ];
  }

  if (!uid) {
    return [401, { ok: false, error: "Не удалось определить UID пользователя из Firebase токена." }];
  }

  const now = nowSec();
  const promoRef = db.collection("promo_codes").doc(rawCode);
  const userRef = db.collection("users").doc(uid);

  try {
    const result = await db.runTransaction(async (tx) => {
      const [promoSnap, userSnap] = await Promise.all([tx.get(promoRef), tx.get(userRef)]);
      if (!promoSnap.exists) {
        return { errStatus: 404, errMsg: "Промокод не найден." };
      }
      const pData = promoSnap.data() || {};

      // Нормализуем used_by (массив UID; поддерживается старое строковое поле)
      const usedByList = Array.isArray(pData.used_by)
        ? pData.used_by.map((x) => String(x || "").trim()).filter(Boolean)
        : typeof pData.used_by === "string" && pData.used_by.trim()
          ? [pData.used_by.trim()]
          : [];

      // Нормализуем max_uses (null или 0 => безлимит; в старых документах без поля => 1)
      let maxUses = 0;
      if (pData.max_uses === null || pData.max_uses === 0) {
        maxUses = 0;
      } else if (pData.max_uses === undefined) {
        maxUses = 1;
      } else {
        maxUses = Math.max(0, Math.floor(Number(pData.max_uses) || 0));
      }

      const usedCount =
        typeof pData.used_count === "number" && Number.isFinite(pData.used_count)
          ? Math.max(0, Math.floor(pData.used_count))
          : pData.used === true
            ? Math.max(1, usedByList.length)
            : usedByList.length;

      if (usedByList.includes(uid)) {
        return { errStatus: 409, errMsg: "Вы уже активировали этот промокод." };
      }
      if ((maxUses > 0 && usedCount >= maxUses) || (maxUses === 1 && pData.used === true)) {
        return { errStatus: 409, errMsg: "Лимит активаций этого промокода исчерпан" };
      }
      if (pData.active === false) {
        return { errStatus: 403, errMsg: "Этот промокод деактивирован." };
      }
      const promoExpiresAt = Number(pData.expires_at || 0);
      if (promoExpiresAt > 0 && promoExpiresAt < now) {
        return { errStatus: 403, errMsg: "Срок действия промокода истёк." };
      }

      const days = Math.max(1, Number(pData.days || pData.duration_days || 30));
      const curExpires = userSnap.exists
        ? Math.max(
            Number(userSnap.get("subscription_expires_at") || 0),
            Number(userSnap.get("subscription_until") || 0)
          )
        : 0;
      const newExpires = Math.max(now, curExpires) + days * DAY_SEC;

      const nextUsedCount = usedCount + 1;
      const nextUsedBy = [...usedByList, uid];
      const isExhausted = maxUses > 0 && (maxUses === 1 || nextUsedCount >= maxUses);

      tx.update(promoRef, {
        used_count: nextUsedCount,
        used_by: nextUsedBy,
        used: isExhausted,
        active: isExhausted ? false : pData.active !== false,
        used_at: now,
      });
      tx.set(
        userRef,
        {
          subscription_tier: "premium",
          subscription_expires_at: newExpires,
          subscription_until: newExpires,
          subscription_permanent: false,
          is_premium: true,
          granted_by: `promo_${rawCode}`,
          updated_at: now,
        },
        { merge: true }
      );
      return { ok: true, days, expiresAt: newExpires, usedCount: nextUsedCount, maxUses };
    });

    if (result.errStatus) {
      return [result.errStatus, { ok: false, error: result.errMsg }];
    }
    const endDate = new Date(result.expiresAt * 1000).toLocaleDateString("ru-RU");
    return [
      200,
      {
        ok: true,
        code: rawCode,
        days: result.days,
        expiresAt: result.expiresAt,
        used_count: result.usedCount,
        max_uses: result.maxUses,
        subscription_tier: "premium",
        subscription_until: result.expiresAt,
        is_premium: true,
        message: `Промокод активирован! Premium продлён на ${result.days} дн. (до ${endDate}).`,
      },
    ];
  } catch (err) {
    console.error("handlePromoRedeem error:", err);
    return [
      500,
      {
        ok: false,
        error: `Ошибка активации промокода: ${err?.message || "internal error"}`,
      },
    ];
  }
}

function fetchShikimoriAnimeInfo(shikiId) {
  return new Promise((resolve) => {
    const url = `${SHIKIMORI_API_BASE}/animes/${encodeURIComponent(String(shikiId))}`;
    const req = https.get(
      url,
      {
        headers: {
          "User-Agent": PROXY_USER_AGENT,
          Accept: "application/json",
        },
        timeout: PROXY_TIMEOUT_MS,
      },
      (res) => {
        let raw = "";
        res.on("data", (chunk) => (raw += chunk));
        res.on("end", () => {
          if (res.statusCode !== 200) return resolve(null);
          try {
            resolve(JSON.parse(raw));
          } catch {
            resolve(null);
          }
        });
      }
    );
    req.on("error", () => resolve(null));
    req.on("timeout", () => {
      req.destroy();
      resolve(null);
    });
  });
}

async function handleNewEpisodesTimerTrigger() {
  const db = getDb();
  const cleanupStats = await cleanupExpired2FASessions(db, {
    batchSize: 200,
    maxBatches: 10,
  });

  const snap = await db.collection("users").where("notify_new_episodes", "==", true).get();
  if (snap.empty) {
    return {
      ok: true,
      checkedUsers: 0,
      notificationsSent: 0,
      expiredSessionsDeleted: cleanupStats.deleted,
    };
  }

  const animeCache = new Map();
  let notificationsSent = 0;

  for (const doc of snap.docs) {
    const data = doc.data() || {};
    const tgId = Number(data.telegram_id || 0);
    const rawWatched = String(data.watched_json || "").trim();
    if (!tgId || !rawWatched) continue;

    let entries;
    try {
      entries = JSON.parse(rawWatched);
    } catch {
      continue;
    }
    if (!Array.isArray(entries) || entries.length === 0) continue;

    let modified = false;
    const newEpisodesMessages = [];

    for (const entry of entries) {
      if (!entry || String(entry.status || "").toLowerCase() !== "watching") continue;
      const shId = Number(entry.shikimori_id || (entry.source === "Shikimori" ? entry.id : 0) || 0);
      if (!shId) continue;

      let info = animeCache.get(shId);
      if (info === undefined) {
        info = await fetchShikimoriAnimeInfo(shId);
        animeCache.set(shId, info);
      }
      if (!info) continue;

      const aired = Number(info.episodes_aired || 0);
      const total = Number(info.episodes || 0);
      const isOngoing = String(info.status || "").toLowerCase() === "ongoing";
      const released = aired > 0 ? aired : (!isOngoing && total > 0 ? total : 0);
      if (released <= 0) continue;

      const curEp = Number(entry.current_episode || 0);
      const known = Number(entry.known_released_episodes || 0);
      const baseline = Math.max(known, curEp);

      if (released > baseline) {
        entry.known_released_episodes = released;
        entry.has_new_episode = true;
        if (total > 0 && !entry.total_episodes) {
          entry.total_episodes = total;
          entry.episodes_total = total;
        }
        modified = true;
        const title = String(entry.title || info.russian || info.name || `Аниме #${shId}`);
        newEpisodesMessages.push(`• <b>${title.replace(/</g, "&lt;")}</b> — вышла ${released} серия!`);
      } else if (released > known) {
        entry.known_released_episodes = released;
        modified = true;
      }
    }

    if (modified) {
      await doc.ref.set(
        {
          watched_json: JSON.stringify(entries),
          updated_at: nowSec(),
        },
        { merge: true }
      );
    }

    if (newEpisodesMessages.length > 0) {
      const text = `🔔 <b>Вышли новые серии в Lainy Anime Tracker:</b>\n\n${newEpisodesMessages.join("\n")}`;
      await telegramRequest("sendMessage", {
        chat_id: tgId,
        text,
        parse_mode: "HTML",
      })
        .then(() => {
          notificationsSent++;
        })
        .catch((e) => console.error(`Notify tgId=${tgId} failed:`, e));
    }
  }

  return {
    ok: true,
    checkedUsers: snap.size,
    notificationsSent,
    expiredSessionsDeleted: cleanupStats.deleted,
  };
}

// ==================== ТОЧКА ВХОДА YANDEX CLOUD FUNCTIONS ====================

module.exports.handler = async (event, _context) => {
  // Почасовой триггер Yandex Cloud Timer для уведомлений о новых сериях в Telegram и очистки 2FA-сессий
  const isTimerTrigger =
    event?.event_metadata?.event_type === "yandex.cloud.events.serverless.triggers.TimerMessage" ||
    (Array.isArray(event?.messages) &&
      event.messages.some(
        (m) => m?.event_metadata?.event_type === "yandex.cloud.events.serverless.triggers.TimerMessage"
      ));
  if (isTimerTrigger) {
    try {
      const stats = await handleNewEpisodesTimerTrigger();
      return { statusCode: 200, body: JSON.stringify(stats) };
    } catch (err) {
      console.error("Timer trigger error:", err);
      return { statusCode: 500, body: JSON.stringify({ ok: false, error: err?.message || "timer error" }) };
    }
  }

  const headers = (event && event.headers) || {};
  const CORS_HEADERS = {
    "Access-Control-Allow-Origin": resolveCorsOrigin(headers),
    Vary: "Origin",
    "Access-Control-Allow-Methods": "GET, POST, DELETE, OPTIONS",
    "Access-Control-Allow-Headers":
      "Content-Type, Authorization, X-Requested-With, X-Telegram-Init-Data, X-Init-Data, X-2FA-Token, X-Session-2FA-Token, X-Firebase-Token, X-User-Id, X-Client-Platform, X-App-Client",
    "Content-Type": "application/json; charset=utf-8",
  };

  const respond = (statusCode, payload) => ({
    statusCode,
    headers: CORS_HEADERS,
    body: statusCode === 204 ? "" : JSON.stringify(payload),
  });

  try {
    const method = String((event && event.httpMethod) || "POST").toUpperCase();

    if (method === "OPTIONS") {
      return { statusCode: 204, headers: CORS_HEADERS, body: "" };
    }

    const queryParams = getQueryParams(event);
    const body = parseBody(event);
    const route = resolveRoute(event, body, queryParams);

    if (method === "GET" && (route === "" || route === "health")) {
      return respond(200, { ok: true, service: "lainy-yandex-cloud-telegram-bot", version: "2.0.1" });
    }

    if (route === "api/shikimori-proxy") {
      if (method !== "GET") {
        return respond(405, { ok: false, error: "Method not allowed" });
      }
      const [status, resBody] = await handleShikimoriProxy(queryParams);
      return respond(status, resBody);
    }

    if (route === "api/search-proxy") {
      if (method !== "GET" && method !== "POST") {
        return respond(405, { ok: false, error: "Method not allowed" });
      }
      const [status, resBody] = await handleSearchProxy(queryParams, body);
      return respond(status, resBody);
    }

    if (route === "webhook") {
      const [status, resBody] = await handleTelegramWebhook(body);
      return respond(status, resBody);
    }

    // Маршруты 2FA (не требуют Telegram WebApp initData или session_2fa_token)
    if (route === "api/2fa/check") {
      if (method !== "POST" && method !== "GET") {
        return respond(405, { ok: false, error: "Method not allowed" });
      }
      const [status, resBody] = await handle2FACheck(event, body, queryParams);
      return respond(status, resBody);
    }

    if (route === "api/2fa/send") {
      if (method !== "POST" && method !== "GET") {
        return respond(405, { ok: false, error: "Method not allowed" });
      }
      const [status, resBody] = await handle2FASend(body, queryParams);
      return respond(status, resBody);
    }

    if (route === "api/2fa/verify") {
      if (method !== "POST") {
        return respond(405, { ok: false, error: "Method not allowed" });
      }
      const [status, resBody] = await handle2FAVerify(event, body, queryParams);
      return respond(status, resBody);
    }

    // Управление доверенными устройствами (поддерживает Telegram initData, session_2fa_token и Firebase Admin ID token)
    if (route === "api/2fa/trusted-devices" || route === "api/admin/trusted-devices") {
      if (method !== "GET" && method !== "POST") {
        return respond(405, { ok: false, error: "Method not allowed" });
      }
      const [status, resBody] = await handleTrustedDevicesList(headers, body, queryParams);
      return respond(status, resBody);
    }

    if (
      route === "api/2fa/trusted-devices/revoke" ||
      route === "api/2fa/trusted-devices/delete" ||
      route === "api/admin/trusted-devices/revoke" ||
      route === "api/admin/trusted-devices/delete" ||
      route.startsWith("api/2fa/trusted-devices/") ||
      route.startsWith("api/admin/trusted-devices/")
    ) {
      if (method !== "POST" && method !== "DELETE") {
        return respond(405, { ok: false, error: "Method not allowed" });
      }
      let pathDeviceId = "";
      if (
        route.startsWith("api/2fa/trusted-devices/") &&
        route !== "api/2fa/trusted-devices/revoke" &&
        route !== "api/2fa/trusted-devices/delete"
      ) {
        pathDeviceId = safeDecodeSegment(route.slice("api/2fa/trusted-devices/".length));
      } else if (
        route.startsWith("api/admin/trusted-devices/") &&
        route !== "api/admin/trusted-devices/revoke" &&
        route !== "api/admin/trusted-devices/delete"
      ) {
        pathDeviceId = safeDecodeSegment(route.slice("api/admin/trusted-devices/".length));
      }
      const [status, resBody] = await handleTrustedDeviceRevoke(headers, body, queryParams, pathDeviceId);
      return respond(status, resBody);
    }

    // Защищённый маршрут выдачи/отзыва подписки через 2FA-сессию
    if (route === "api/admin/grant") {
      if (method !== "POST") {
        return respond(405, { ok: false, error: "Method not allowed" });
      }
      const [status, resBody] = await handleAdminGrantWith2FA(headers, body, queryParams);
      return respond(status, resBody);
    }

    // Админ-маршруты промокодов (единая авторизация: Telegram initData, session_2fa_token или Firebase Admin ID token)
    if (
      route === "api/promo/list" ||
      route === "api/admin/promos" ||
      route === "api/admin/promo/list"
    ) {
      if (method !== "GET" && method !== "POST") {
        return respond(405, { ok: false, error: "Method not allowed" });
      }
      const [status, resBody] = await handlePromoList(headers, body, queryParams);
      return respond(status, resBody);
    }

    if (route === "api/promo/create" || route === "api/admin/promo/create") {
      if (method !== "POST") {
        return respond(405, { ok: false, error: "Method not allowed" });
      }
      const [status, resBody] = await handlePromoCreate(headers, body, queryParams);
      return respond(status, resBody);
    }

    if (
      route === "api/promo/delete" ||
      route === "api/admin/promo/delete" ||
      route.startsWith("api/promo/delete/") ||
      route.startsWith("api/admin/promo/delete/")
    ) {
      if (method !== "POST" && method !== "DELETE") {
        return respond(405, { ok: false, error: "Method not allowed" });
      }
      let pathCode = "";
      if (route.startsWith("api/promo/delete/")) {
        pathCode = safeDecodeSegment(route.slice("api/promo/delete/".length));
      } else if (route.startsWith("api/admin/promo/delete/")) {
        pathCode = safeDecodeSegment(route.slice("api/admin/promo/delete/".length));
      }
      const [status, resBody] = await handlePromoDelete(headers, body, queryParams, pathCode);
      return respond(status, resBody);
    }

    if (route === "api/promo/redeem") {
      if (method !== "POST") {
        return respond(405, { ok: false, error: "Method not allowed" });
      }
      const [status, resBody] = await handlePromoRedeem(headers, body, queryParams);
      return respond(status, resBody);
    }

    // Сброс пароля с красивым неоновым HTML-письмом (не требует Telegram initData)
    if (route === "api/auth/reset-password") {
      if (method !== "POST") {
        return respond(405, { ok: false, error: "Method not allowed" });
      }
      const [status, resBody] = await handlePasswordReset(body, queryParams);
      return respond(status, resBody);
    }

    // Пользовательские маршруты и маршруты Mini App (проверяются через Telegram WebApp initData, без session_2fa_token)
    if (route.startsWith("api/")) {
      const initData = extractTelegramInitData(headers, body, queryParams);
      const auth = verifyTelegramInitData(initData);
      if (!auth) {
        return respond(401, {
          ok: false,
          error: "Недействительная подпись Telegram WebApp (initData). Откройте страницу через Telegram.",
        });
      }

      if (route === "api/me") {
        const [s, b] = await handleApiMe(auth, body);
        return respond(s, b);
      }
      if (route === "api/create-invoice") {
        const [s, b] = await handleCreateInvoice(auth, body);
        return respond(s, b);
      }
      if (route === "api/admin/subscribers") {
        const [s, b] = await handleAdminSubscribers(auth, body);
        return respond(s, b);
      }
      if (route === "api/admin/update-days") {
        const [s, b] = await handleAdminUpdateDays(auth, body);
        return respond(s, b);
      }
      if (route === "api/admin/revoke") {
        const [s, b] = await handleAdminRevoke(auth, body);
        return respond(s, b);
      }
      if (route === "api/admin/grant-special") {
        const [s, b] = await handleAdminGrantSpecial(auth, body);
        return respond(s, b);
      }
    }

    return respond(404, { ok: false, error: "Route not found" });
  } catch (err) {
    console.error("Handler error:", err);
    return {
      statusCode: 500,
      headers: CORS_HEADERS,
      body: JSON.stringify({
        ok: false,
        error: (err && err.message) || "Internal server error",
      }),
    };
  }
};

// Экспорты для детерминированных модульных и интеграционных тестов (не влияют на обработчик Yandex Cloud)
module.exports._internals = {
  cleanupExpired2FASessions,
  verifySession2FAToken,
  verifyTelegramInitData,
  extractTelegramInitData,
  authorizeAdminRequest,
  isTrustedDeviceStillValid,
  handleNewEpisodesTimerTrigger,
  setTestOverrides({ db = null, auth = null, telegramRequest = null, nowSec = null } = {}) {
    _db = db;
    _authOverride = auth;
    _telegramRequestOverride = telegramRequest;
    _nowSecOverride = nowSec;
  },
};