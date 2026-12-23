(() => {
  "use strict";

  const CFG = window.MINIAPP_CONFIG || {};
  const API_BASE = String(CFG.API_BASE_URL || "").replace(/\/+$/, "");
  const tg = window.Telegram && window.Telegram.WebApp ? window.Telegram.WebApp : null;
  const LANG_STORAGE_KEY = "lainy_lang";

  const I18N = {
    ru: {
      brand_sub: "Подписка Lainy Anime Tracker",
      refresh_status: "Обновить статус",
      tab_sub: "Подписка",
      tab_admin: "👑 Админ",
      link_title: "Привязка аккаунта",
      link_desc: "Укажите Email, с которым вы вошли в <strong>Lainy Anime Tracker</strong>, чтобы привязать Telegram и видеть статус подписки.",
      btn_link: "Привязать",
      current_plan: "Текущий тариф",
      tier_free: "Бесплатный",
      tier_special: "Специальный",
      sub_inactive: "Подписка не активна",
      sub_perm: "Бессрочно (Специальный)",
      sub_perm_desc: "Доступ выдан навсегда",
      sub_promo_desc: "Оформите Premium, чтобы отключить рекламу перед сериями",
      btn_change_email: "Сменить Email",
      choose_plan: "Выберите срок Premium",
      aria_plan_duration: "Срок подписки",
      dur_1m: "1 мес.",
      dur_3m: "3 мес.",
      dur_6m: "6 мес.",
      dur_12m: "1 год",
      gift_toggle: "🎁 Купить в подарок другу",
      gift_placeholder: "Никнейм или Email получателя...",
      pay_stars: "Оплатить Telegram Stars",
      pay_card: "Карта РФ / СБП",
      pay_note: "После оплаты подписка активируется мгновенно на Windows и Android.",
      aria_admin: "Админ-панель",
      admin_grant_title: "👑 Выдать «Специальный» по Email",
      days_7: "7 дн.",
      days_30: "30 дн.",
      days_90: "90 дн.",
      days_180: "180 дн.",
      days_365: "365 дн.",
      days_perm: "Бессрочно",
      btn_grant_special: "Выдать «Специальный»",
      admin_subs_title: "Активные подписчики",
      search_email_ph: "Поиск по Email...",
      btn_refresh: "Обновить",
      loading_list: "Загрузка списка...",
      admin_promos_title: "🎟 Промокоды",
      promo_limit_label: "Лимит активаций (0 = безлимит):",
      promo_limit_ph: "Лимит активаций (0 = безлимит)",
      promo_limit_aria: "Лимит активаций промокода",
      btn_create: "Создать",
      promo_del_ph: "Удалить код (LAINY-XXXX-XXXX)",
      promo_del_aria: "Код промокода для удаления",
      btn_delete: "Удалить",
      promo_list_label: "Список промокодов",
      loading_promos: "Загрузка промокодов...",
      admin_devices_title: "🛡 Доверенные устройства (2FA)",
      admin_devices_note: "Отозванное устройство сразу потребует повторную 2FA.",
      loading_devices: "Загрузка устройств...",
      days_modal_title: "Изменить срок подписки",
      days_modal_label: "Количество дней (от текущего момента):",
      btn_cancel: "Отмена",
      btn_save: "Сохранить",
      confirm_title: "Подтверждение",
      btn_confirm: "Подтвердить",
      account_linked: "Аккаунт привязан",
      link_first: "Сначала привяжите аккаунт трекера",
      gift_enter: "Введите никнейм или Email друга для подарка",
      pay_link_err: "Не удалось получить ссылку на оплату",
      pay_done: "Оплата прошла! Обновляем подписку...",
      pay_cancel: "Оплата отменена",
      pay_fail: "Ошибка при оплате",
      no_subs: "Активных подписчиков не найдено.",
      btn_edit_days: "Изменить дни",
      btn_revoke_sub: "Отобрать подписку",
      no_promos: "Промокодов пока нет.",
      promo_active: "Активен",
      promo_used: "Использован",
      btn_copy: "Копировать",
      copied: "Скопировано: ",
      promo_enter_del: "Введите промокод для удаления",
      promo_limit_err: "Укажите корректный лимит активаций (0 = безлимит)",
      no_devices: "Доверенных устройств нет.",
      btn_revoke_dev: "Отозвать доступ",
      dev_revoked: "Устройство отозвано",
      linked_ok: "Аккаунт успешно привязан!",
      linked_not_found: "Аккаунт с таким Email не найден в Firestore",
      days_updated: "Срок подписки обновлён",
      err_prefix: "Ошибка: ",
      server_err: "Ошибка сервера",
      api_not_set: "API_BASE_URL не настроен в config.js",
    },
    en: {
      brand_sub: "Lainy Anime Tracker Subscription",
      refresh_status: "Refresh status",
      tab_sub: "Subscription",
      tab_admin: "👑 Admin",
      link_title: "Link account",
      link_desc: "Enter the Email you used to sign in to <strong>Lainy Anime Tracker</strong> to link Telegram and view your subscription status.",
      btn_link: "Link",
      current_plan: "Current plan",
      tier_free: "Free",
      tier_special: "Special",
      sub_inactive: "Subscription inactive",
      sub_perm: "Lifetime (Special)",
      sub_perm_desc: "Permanent access granted",
      sub_promo_desc: "Get Premium to disable pre-roll ads before episodes",
      btn_change_email: "Change Email",
      choose_plan: "Choose Premium plan",
      aria_plan_duration: "Subscription duration",
      dur_1m: "1 mo",
      dur_3m: "3 mo",
      dur_6m: "6 mo",
      dur_12m: "1 yr",
      gift_toggle: "🎁 Buy as a gift for a friend",
      gift_placeholder: "Recipient nickname or Email...",
      pay_stars: "Pay with Telegram Stars",
      pay_card: "RU Card / SBP",
      pay_note: "After payment, your subscription activates instantly on Windows and Android.",
      aria_admin: "Admin Panel",
      admin_grant_title: "👑 Grant \"Special\" by Email",
      days_7: "7 d.",
      days_30: "30 d.",
      days_90: "90 d.",
      days_180: "180 d.",
      days_365: "365 d.",
      days_perm: "Lifetime",
      btn_grant_special: "Grant \"Special\"",
      admin_subs_title: "Active subscribers",
      search_email_ph: "Search by Email...",
      btn_refresh: "Refresh",
      loading_list: "Loading list...",
      admin_promos_title: "🎟 Promo codes",
      promo_limit_label: "Activation limit (0 = unlimited):",
      promo_limit_ph: "Activation limit (0 = unlimited)",
      promo_limit_aria: "Promo code activation limit",
      btn_create: "Create",
      promo_del_ph: "Delete code (LAINY-XXXX-XXXX)",
      promo_del_aria: "Promo code to delete",
      btn_delete: "Delete",
      promo_list_label: "Promo code list",
      loading_promos: "Loading promo codes...",
      admin_devices_title: "🛡 Trusted devices (2FA)",
      admin_devices_note: "A revoked device will immediately require fresh 2FA.",
      loading_devices: "Loading devices...",
      days_modal_title: "Edit subscription duration",
      days_modal_label: "Number of days (from now):",
      btn_cancel: "Cancel",
      btn_save: "Save",
      confirm_title: "Confirmation",
      btn_confirm: "Confirm",
      account_linked: "Account linked",
      link_first: "Link your tracker account first",
      gift_enter: "Enter a friend's nickname or Email for the gift",
      pay_link_err: "Failed to create payment link",
      pay_done: "Payment received! Updating subscription...",
      pay_cancel: "Payment cancelled",
      pay_fail: "Payment failed",
      no_subs: "No active subscribers found.",
      btn_edit_days: "Edit days",
      btn_revoke_sub: "Revoke subscription",
      no_promos: "No promo codes yet.",
      promo_active: "Active",
      promo_used: "Used",
      btn_copy: "Copy",
      copied: "Copied: ",
      promo_enter_del: "Enter a promo code to delete",
      promo_limit_err: "Enter a valid activation limit (0 = unlimited)",
      no_devices: "No trusted devices.",
      btn_revoke_dev: "Revoke access",
      dev_revoked: "Device revoked",
      linked_ok: "Account linked successfully!",
      linked_not_found: "Account with this Email was not found in Firestore",
      days_updated: "Subscription duration updated",
      err_prefix: "Error: ",
      server_err: "Server error",
      api_not_set: "API_BASE_URL is not configured in config.js",
    },
  };

  let currentLang = (() => {
    try {
      const saved = localStorage.getItem(LANG_STORAGE_KEY);
      if (saved === "en" || saved === "ru") return saved;
    } catch (_) {}
    const tgLang = tg && tg.initDataUnsafe && tg.initDataUnsafe.user && tg.initDataUnsafe.user.language_code;
    if (tgLang && String(tgLang).toLowerCase().startsWith("en")) return "en";
    return String(navigator.language || "").toLowerCase().startsWith("en") ? "en" : "ru";
  })();

  function t(key) {
    return (I18N[currentLang] && I18N[currentLang][key]) || I18N.ru[key] || key;
  }

  function applyLang(lang) {
    currentLang = lang === "en" ? "en" : "ru";
    try { localStorage.setItem(LANG_STORAGE_KEY, currentLang); } catch (_) {}
    document.documentElement.lang = currentLang;
    document.querySelectorAll("[data-i18n]").forEach((el) => {
      const k = el.getAttribute("data-i18n");
      if (k) el.textContent = t(k);
    });
    document.querySelectorAll("[data-i18n-html]").forEach((el) => {
      const k = el.getAttribute("data-i18n-html");
      if (k) el.innerHTML = t(k);
    });
    document.querySelectorAll("[data-i18n-placeholder]").forEach((el) => {
      const k = el.getAttribute("data-i18n-placeholder");
      if (k) el.setAttribute("placeholder", t(k));
    });
    document.querySelectorAll("[data-i18n-aria]").forEach((el) => {
      const k = el.getAttribute("data-i18n-aria");
      if (k) el.setAttribute("aria-label", t(k));
    });
    document.querySelectorAll("[data-i18n-title]").forEach((el) => {
      const k = el.getAttribute("data-i18n-title");
      if (k) el.setAttribute("title", t(k));
    });
    document.querySelectorAll(".lang-btn").forEach((btn) => {
      const active = btn.getAttribute("data-lang") === currentLang;
      btn.style.background = active ? "rgba(56, 189, 248, 0.22)" : "transparent";
      btn.style.color = active ? "#38BDF8" : "#94A3B8";
      btn.setAttribute("aria-pressed", active ? "true" : "false");
    });
    if (state.profile) renderProfile(state.profile);
    if (state.subscribers.length) renderSubscribers();
    if (state.promos.length) renderPromos();
    if (state.trustedDevices.length) renderTrustedDevices();
  }

  const state = {
    initData: tg ? tg.initData || "" : "",
    startParam: "",
    selectedPlan: "12m",
    profile: null,
    isAdmin: false,
    adminGrantDays: 0,
    adminGrantPermanent: true,
    adminPromoDays: 30,
    subscribers: [],
    promos: [],
    trustedDevices: [],
    editingSub: null,
    pendingConfirm: null,
  };

  function getInitData() {
    const live = window.Telegram && window.Telegram.WebApp ? window.Telegram.WebApp.initData || "" : "";
    if (live) state.initData = live;
    return state.initData || "";
  }

  const $ = (id) => document.getElementById(id);

  function showToast(msg, type = "info") {
    const el = $("toast");
    if (!el) return;
    el.textContent = msg;
    el.className = `toast ${type === "error" ? "error" : type === "success" ? "success" : ""}`;
    el.classList.remove("hidden");
    clearTimeout(showToast._t);
    showToast._t = setTimeout(() => el.classList.add("hidden"), 4500);
  }

  function extractStartParam() {
    const fromTg = tg && tg.initDataUnsafe && tg.initDataUnsafe.start_param ? String(tg.initDataUnsafe.start_param) : "";
    const qs = new URLSearchParams(window.location.search);
    const fromUrl = qs.get("tgWebAppStartParam") || qs.get("startapp") || qs.get("start") || "";
    return (fromTg || fromUrl).trim();
  }

  function parseStartParam(param) {
    if (!param || !param.startsWith("pay_")) return { uid: "", plan: "" };
    const rest = param.slice(4);
    const lastIdx = rest.lastIndexOf("_");
    if (lastIdx <= 0) return { uid: rest, plan: "" };
    return { uid: rest.slice(0, lastIdx), plan: rest.slice(lastIdx + 1) };
  }

  async function apiCall(route, payload = {}) {
    if (!API_BASE) throw new Error(t("api_not_set"));
    const cleanRoute = String(route || "").replace(/^\/+/, "");
    const url = `${API_BASE}?route=${cleanRoute}`;
    const initData = getInitData();
    const resp = await fetch(url, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Telegram-Init-Data": initData,
      },
      body: JSON.stringify({ ...payload, initData }),
    });
    const data = await resp.json().catch(() => ({}));
    if (!resp.ok || data.error) {
      throw new Error(data.error || `${t("server_err")} (${resp.status})`);
    }
    return data;
  }

  function formatDate(unixSec) {
    if (!unixSec) return "";
    const d = new Date(unixSec * 1000);
    return d.toLocaleString(currentLang === "en" ? "en-US" : "ru-RU", {
      day: "2-digit",
      month: "2-digit",
      year: "numeric",
      hour: "2-digit",
      minute: "2-digit",
    });
  }

  function formatRemaining(sub) {
    if (!sub || !sub.isActive) return t("sub_inactive");
    if (sub.permanent) return t("sub_perm");
    const d = Math.max(0, Number(sub.daysLeft || 0));
    const h = Math.max(0, Number(sub.hoursLeft || 0));
    return currentLang === "en" ? `Remaining: ${d} d. ${h} h.` : `Осталось: ${d} дн. ${h} ч.`;
  }

  function tierDisplay(tier) {
    if (tier === "special") return { label: t("tier_special"), badge: "Special", cls: "badge-special" };
    if (tier === "premium") return { label: "Premium", badge: "Premium", cls: "badge-premium" };
    return { label: t("tier_free"), badge: "Free", cls: "badge-free" };
  }

  function selectPlan(planKey) {
    if (!["1m", "3m", "6m", "12m"].includes(planKey)) return;
    state.selectedPlan = planKey;
    document.querySelectorAll(".plan-card").forEach((el) => {
      const active = el.dataset.plan === planKey;
      el.classList.toggle("selected", active);
      el.setAttribute("aria-checked", active ? "true" : "false");
    });
  }

  function renderProfile(data) {
    $("loading-card").classList.add("hidden");
    state.profile = data;
    state.isAdmin = Boolean(data.isAdmin);
    $("tab-bar").classList.toggle("hidden", !state.isAdmin);

    if (!data.linked) {
      $("link-card").classList.remove("hidden");
      $("status-card").classList.add("hidden");
      $("plans-section").classList.add("hidden");
      return;
    }

    $("link-card").classList.add("hidden");
    $("status-card").classList.remove("hidden");
    $("plans-section").classList.remove("hidden");

    const td = tierDisplay(data.tier);
    $("sub-tier").textContent = td.label;
    const badge = $("sub-badge");
    badge.textContent = td.badge;
    badge.className = `badge ${td.cls}`;

    $("sub-countdown").textContent = formatRemaining(data);
    if (!data.isActive) {
      $("sub-expiry").textContent = t("sub_promo_desc");
    } else if (data.permanent) {
      $("sub-expiry").textContent = t("sub_perm_desc");
    } else {
      $("sub-expiry").textContent = currentLang === "en"
        ? `Valid until ${formatDate(data.expiresAt)}`
        : `Действует до ${formatDate(data.expiresAt)}`;
    }
    $("account-email").textContent = data.email || data.uid || t("account_linked");
  }

  async function loadMe(extra = {}) {
    try {
      const payload = { ...extra };
      if (state.startParam) payload.start_param = state.startParam;
      const data = await apiCall("api/me", payload);
      renderProfile(data);
      return data;
    } catch (err) {
      $("loading-card").classList.add("hidden");
      $("link-card").classList.remove("hidden");
      showToast(err.message, "error");
      return null;
    }
  }

  async function handlePayment(method) {
    if (!state.profile || !state.profile.linked) {
      showToast(t("link_first"), "error");
      return;
    }
    const giftEnabled = Boolean($("gift-toggle") && $("gift-toggle").checked);
    const giftRecipient = giftEnabled && $("gift-recipient-input")
      ? $("gift-recipient-input").value.trim()
      : "";
    if (giftEnabled && !giftRecipient) {
      showToast(t("gift_enter"), "error");
      return;
    }

    const btnStars = $("btn-pay-stars");
    const btnCard = $("btn-pay-card");
    btnStars.disabled = true;
    btnCard.disabled = true;

    try {
      const payload = { plan: state.selectedPlan, method, uid: state.profile.uid };
      if (giftEnabled && giftRecipient) payload.gift_recipient = giftRecipient;
      const res = await apiCall("api/create-invoice", payload);
      if (!res.invoiceUrl) throw new Error(t("pay_link_err"));

      if (tg && typeof tg.openInvoice === "function") {
        tg.openInvoice(res.invoiceUrl, async (status) => {
          if (status === "paid") {
            showToast(t("pay_done"), "success");
            await new Promise((r) => setTimeout(r, 1400));
            await loadMe();
            setTimeout(() => loadMe(), 2500);
          } else if (status === "cancelled") {
            showToast(t("pay_cancel"));
          } else if (status === "failed") {
            showToast(t("pay_fail"), "error");
          }
        });
      } else {
        window.open(res.invoiceUrl, "_blank", "noopener");
      }
    } catch (err) {
      showToast(err.message, "error");
    } finally {
      btnStars.disabled = false;
      btnCard.disabled = false;
    }
  }

  function switchTab(tab) {
    const isUser = tab === "user";
    $("tab-user").classList.toggle("active", isUser);
    $("tab-user").setAttribute("aria-selected", isUser ? "true" : "false");
    $("tab-admin").classList.toggle("active", !isUser);
    $("tab-admin").setAttribute("aria-selected", !isUser ? "true" : "false");
    $("view-user").classList.toggle("hidden", !isUser);
    $("view-admin").classList.toggle("hidden", isUser);
    if (!isUser) {
      loadSubscribers();
      loadPromos();
      loadTrustedDevices();
    }
  }

  async function loadSubscribers() {
    const listEl = $("admin-subscribers-list");
    listEl.innerHTML = `<div class="muted-text">${escapeHtml(t("loading_list"))}</div>`;
    try {
      const query = ($("admin-search-input").value || "").trim();
      const res = await apiCall("api/admin/subscribers", { query });
      state.subscribers = Array.isArray(res.subscribers) ? res.subscribers : [];
      $("admin-count").textContent = String(state.subscribers.length);
      renderSubscribers();
    } catch (err) {
      listEl.innerHTML = `<div class="muted-text">${escapeHtml(t("err_prefix"))}${escapeHtml(err.message)}</div>`;
      showToast(err.message, "error");
    }
  }

  function escapeHtml(s) {
    return String(s || "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function renderSubscribers() {
    const listEl = $("admin-subscribers-list");
    if (!state.subscribers.length) {
      listEl.innerHTML = `<div class="muted-text">${escapeHtml(t("no_subs"))}</div>`;
      return;
    }
    const untilLbl = currentLang === "en" ? "until" : "до";
    listEl.innerHTML = "";
    for (const sub of state.subscribers) {
      const td = tierDisplay(sub.tier);
      const item = document.createElement("div");
      item.className = "sub-item";
      item.innerHTML = `
        <div class="sub-item-head">
          <span class="sub-item-email">${escapeHtml(sub.email || sub.uid)}</span>
          <span class="badge ${td.cls}">${td.label}</span>
        </div>
        <div class="sub-item-meta">${escapeHtml(formatRemaining(sub))}${!sub.permanent && sub.expiresAt ? ` • ${untilLbl} ${escapeHtml(formatDate(sub.expiresAt))}` : ""}</div>
        <div class="sub-item-actions">
          <button type="button" class="btn btn-ghost btn-sm btn-edit-days">${escapeHtml(t("btn_edit_days"))}</button>
          <button type="button" class="btn btn-danger btn-sm btn-revoke">${escapeHtml(t("btn_revoke_sub"))}</button>
        </div>
      `;
      item.querySelector(".btn-edit-days").addEventListener("click", () => openDaysModal(sub));
      item.querySelector(".btn-revoke").addEventListener("click", () => revokeSubscriber(sub));
      listEl.appendChild(item);
    }
  }

  function openDaysModal(sub) {
    state.editingSub = sub;
    $("days-modal-email").textContent = sub.email || sub.uid;
    $("days-modal-input").value = String(Math.max(1, Number(sub.daysLeft || 30)));
    $("days-modal").showModal();
  }

  function askConfirm(title, text, onConfirm) {
    const dlg = $("confirm-modal");
    if (!dlg || typeof dlg.showModal !== "function") {
      onConfirm();
      return;
    }
    $("confirm-modal-title").textContent = title;
    $("confirm-modal-text").textContent = text;
    state.pendingConfirm = onConfirm;
    dlg.showModal();
  }

  async function revokeSubscriber(sub) {
    const label = sub.email || sub.uid;
    askConfirm(
      t("btn_revoke_sub"),
      currentLang === "en" ? `Revoke subscription from ${label}?` : `Отобрать подписку у ${label}?`,
      async () => {
        try {
          await apiCall("api/admin/revoke", { uid: sub.uid });
          showToast(
            currentLang === "en" ? `Subscription revoked from ${label}` : `Подписка отозвана у ${label}`,
            "success"
          );
          loadSubscribers();
        } catch (err) {
          showToast(err.message, "error");
        }
      }
    );
  }

  async function loadPromos() {
    const listEl = $("admin-promos-list");
    if (!listEl) return;
    listEl.innerHTML = `<div class="muted-text">${escapeHtml(t("loading_promos"))}</div>`;
    try {
      const res = await apiCall("api/promo/list", {});
      state.promos = Array.isArray(res.promos) ? res.promos : [];
      $("admin-promos-count").textContent = String(state.promos.length);
      renderPromos();
    } catch (err) {
      listEl.innerHTML = `<div class="muted-text">${escapeHtml(t("err_prefix"))}${escapeHtml(err.message)}</div>`;
      showToast(err.message, "error");
    }
  }

  function renderPromos() {
    const listEl = $("admin-promos-list");
    if (!listEl) return;
    if (!state.promos.length) {
      listEl.innerHTML = `<div class="muted-text">${escapeHtml(t("no_promos"))}</div>`;
      return;
    }
    const dayLbl = currentLang === "en" ? "d." : "дн.";
    const usesLbl = currentLang === "en" ? "Uses:" : "Активаций:";
    listEl.innerHTML = "";
    for (const promo of state.promos) {
      const limitLabel = promo.max_uses === 0 ? "∞" : String(promo.max_uses);
      const badgeCls = promo.active ? "badge-premium" : "badge-muted";
      const badgeText = promo.active ? t("promo_active") : t("promo_used");
      const item = document.createElement("div");
      item.className = "sub-item";
      item.innerHTML = `
        <div class="sub-item-head">
          <span class="sub-item-email">${escapeHtml(promo.code)}</span>
          <span class="badge ${badgeCls}">${escapeHtml(badgeText)}</span>
        </div>
        <div class="sub-item-meta">${escapeHtml(String(promo.days))} ${dayLbl} • ${usesLbl} ${escapeHtml(String(promo.used_count || 0))} / ${escapeHtml(limitLabel)}</div>
        <div class="sub-item-actions">
          <button type="button" class="btn btn-ghost btn-sm btn-copy-promo">${escapeHtml(t("btn_copy"))}</button>
          <button type="button" class="btn btn-danger btn-sm btn-delete-promo">${escapeHtml(t("btn_delete"))}</button>
        </div>
      `;
      item.querySelector(".btn-copy-promo").addEventListener("click", async () => {
        try {
          if (navigator.clipboard && typeof navigator.clipboard.writeText === "function") {
            await navigator.clipboard.writeText(promo.code);
            showToast(`${t("copied")}${promo.code}`, "success");
          } else {
            showToast(promo.code, "info");
          }
        } catch {
          showToast(promo.code, "info");
        }
      });
      item.querySelector(".btn-delete-promo").addEventListener("click", () => {
        askConfirm(
          t("btn_delete"),
          currentLang === "en" ? `Delete promo code ${promo.code}?` : `Удалить промокод ${promo.code}?`,
          async () => { await deletePromoByCode(promo.code); }
        );
      });
      listEl.appendChild(item);
    }
  }

  async function deletePromoByCode(code) {
    const clean = String(code || "").trim().toUpperCase();
    if (!clean) {
      showToast(t("promo_enter_del"), "error");
      return;
    }
    try {
      const res = await apiCall("api/promo/delete", { code: clean });
      showToast(
        res.message || (currentLang === "en" ? `Promo code ${clean} deleted` : `Промокод ${clean} удалён`),
        "success"
      );
      const delInput = $("admin-promo-delete-input");
      if (delInput && delInput.value.trim().toUpperCase() === clean) delInput.value = "";
      await loadPromos();
    } catch (err) {
      showToast(err.message, "error");
    }
  }

  async function loadTrustedDevices() {
    const listEl = $("admin-devices-list");
    if (!listEl) return;
    listEl.innerHTML = `<div class="muted-text">${escapeHtml(t("loading_devices"))}</div>`;
    try {
      const res = await apiCall("api/admin/trusted-devices", {});
      state.trustedDevices = Array.isArray(res.devices) ? res.devices : [];
      $("admin-devices-count").textContent = String(state.trustedDevices.length);
      renderTrustedDevices();
    } catch (err) {
      listEl.innerHTML = `<div class="muted-text">${escapeHtml(t("err_prefix"))}${escapeHtml(err.message)}</div>`;
      showToast(err.message, "error");
    }
  }

  function renderTrustedDevices() {
    const listEl = $("admin-devices-list");
    if (!listEl) return;
    if (!state.trustedDevices.length) {
      listEl.innerHTML = `<div class="muted-text">${escapeHtml(t("no_devices"))}</div>`;
      return;
    }
    const untilLbl = currentLang === "en" ? "until" : "до";
    listEl.innerHTML = "";
    for (const dev of state.trustedDevices) {
      const item = document.createElement("div");
      item.className = "sub-item";
      const ipText = dev.last_ip || dev.ip || "—";
      const untilText = dev.trusted_until ? formatDate(dev.trusted_until) : "—";
      item.innerHTML = `
        <div class="sub-item-head">
          <span class="sub-item-email">${escapeHtml(dev.device_name || dev.device_id)}</span>
          <span class="badge badge-special">2FA</span>
        </div>
        <div class="sub-item-meta">ID: ${escapeHtml(dev.device_id)} • IP: ${escapeHtml(ipText)} • ${untilLbl} ${escapeHtml(untilText)}</div>
        <div class="sub-item-actions">
          <button type="button" class="btn btn-danger btn-sm btn-revoke-device">${escapeHtml(t("btn_revoke_dev"))}</button>
        </div>
      `;
      item.querySelector(".btn-revoke-device").addEventListener("click", () => {
        const label = dev.device_name || dev.device_id;
        askConfirm(
          t("btn_revoke_dev"),
          currentLang === "en"
            ? `Revoke trusted device "${label}"? Active 2FA sessions on this device will be invalidated immediately.`
            : `Отозвать доверенное устройство «${label}»? Текущие 2FA-сессии этого устройства будут немедленно сброшены.`,
          async () => {
            try {
              const res = await apiCall("api/admin/trusted-devices/revoke", { device_id: dev.device_id });
              showToast(res.message || t("dev_revoked"), "success");
              await loadTrustedDevices();
            } catch (err) {
              showToast(err.message, "error");
            }
          }
        );
      });
      listEl.appendChild(item);
    }
  }

  function bindEvents() {
    document.querySelectorAll(".lang-btn").forEach((btn) => {
      btn.addEventListener("click", () => applyLang(btn.getAttribute("data-lang")));
    });

    $("btn-refresh").addEventListener("click", () => {
      loadMe();
      if (!$("view-admin").classList.contains("hidden")) {
        loadSubscribers();
        loadPromos();
        loadTrustedDevices();
      }
    });

    $("tab-user").addEventListener("click", () => switchTab("user"));
    $("tab-admin").addEventListener("click", () => switchTab("admin"));

    $("btn-change-account").addEventListener("click", () => {
      $("link-card").classList.remove("hidden");
      $("link-email-input").focus();
    });

    $("link-form").addEventListener("submit", async (e) => {
      e.preventDefault();
      const email = $("link-email-input").value.trim().toLowerCase();
      if (!email) return;
      const btn = $("btn-link-email");
      btn.disabled = true;
      try {
        const res = await loadMe({ email });
        if (res && res.linked) {
          showToast(t("linked_ok"), "success");
          $("link-email-input").value = "";
        } else {
          showToast(t("linked_not_found"), "error");
        }
      } finally {
        btn.disabled = false;
      }
    });

    document.querySelectorAll(".plan-card").forEach((el) => {
      el.addEventListener("click", () => selectPlan(el.dataset.plan));
    });

    $("btn-pay-stars").addEventListener("click", () => handlePayment("stars"));
    $("btn-pay-card").addEventListener("click", () => handlePayment("card"));

    const giftToggle = $("gift-toggle");
    const giftWrap = $("gift-recipient-wrap");
    if (giftToggle && giftWrap) {
      giftToggle.addEventListener("change", () => {
        giftWrap.classList.toggle("hidden", !giftToggle.checked);
        if (giftToggle.checked && $("gift-recipient-input")) $("gift-recipient-input").focus();
      });
    }

    document.querySelectorAll("#admin-duration-chips .chip").forEach((chip) => {
      chip.addEventListener("click", () => {
        document.querySelectorAll("#admin-duration-chips .chip").forEach((c) => c.classList.remove("active"));
        chip.classList.add("active");
        state.adminGrantDays = Number(chip.dataset.days || 0);
        state.adminGrantPermanent = chip.dataset.perm === "1";
      });
    });

    $("admin-grant-form").addEventListener("submit", async (e) => {
      e.preventDefault();
      const email = $("admin-grant-email").value.trim().toLowerCase();
      if (!email) return;
      const btn = $("btn-admin-grant");
      btn.disabled = true;
      try {
        await apiCall("api/admin/grant-special", {
          email,
          days: state.adminGrantDays,
          permanent: state.adminGrantPermanent,
        });
        showToast(
          currentLang === "en" ? `Granted "Special" plan to ${email}` : `Тариф «Специальный» выдан для ${email}`,
          "success"
        );
        $("admin-grant-email").value = "";
        loadSubscribers();
      } catch (err) {
        showToast(err.message, "error");
      } finally {
        btn.disabled = false;
      }
    });

    $("btn-admin-reload").addEventListener("click", loadSubscribers);
    $("admin-search-input").addEventListener("input", () => {
      clearTimeout(bindEvents._searchT);
      bindEvents._searchT = setTimeout(loadSubscribers, 350);
    });

    document.querySelectorAll(".days-preset").forEach((btn) => {
      btn.addEventListener("click", () => { $("days-modal-input").value = btn.dataset.val; });
    });

    $("btn-days-cancel").addEventListener("click", () => $("days-modal").close());
    $("days-modal-form").addEventListener("submit", async (e) => {
      e.preventDefault();
      if (!state.editingSub) return;
      const days = Number($("days-modal-input").value);
      if (!Number.isFinite(days) || days < 1) return;
      try {
        await apiCall("api/admin/update-days", { uid: state.editingSub.uid, days: Math.floor(days) });
        $("days-modal").close();
        showToast(t("days_updated"), "success");
        loadSubscribers();
      } catch (err) {
        showToast(err.message, "error");
      }
    });

    if ($("btn-confirm-cancel")) {
      $("btn-confirm-cancel").addEventListener("click", () => {
        state.pendingConfirm = null;
        $("confirm-modal").close();
      });
    }
    if ($("confirm-modal-form")) {
      $("confirm-modal-form").addEventListener("submit", async (e) => {
        e.preventDefault();
        const fn = state.pendingConfirm;
        state.pendingConfirm = null;
        $("confirm-modal").close();
        if (typeof fn === "function") await fn();
      });
    }

    document.querySelectorAll("#admin-promo-days-chips .chip").forEach((chip) => {
      chip.addEventListener("click", () => {
        document.querySelectorAll("#admin-promo-days-chips .chip").forEach((c) => c.classList.remove("active"));
        chip.classList.add("active");
        state.adminPromoDays = Number(chip.dataset.days || 30);
      });
    });

    if ($("admin-promo-create-form")) {
      $("admin-promo-create-form").addEventListener("submit", async (e) => {
        e.preventDefault();
        const btn = $("btn-admin-promo-create");
        const maxUsesRaw = $("admin-promo-max-uses").value.trim();
        const maxUses = maxUsesRaw === "" ? 1 : Math.floor(Number(maxUsesRaw));
        if (!Number.isFinite(maxUses) || maxUses < 0) {
          showToast(t("promo_limit_err"), "error");
          return;
        }
        btn.disabled = true;
        try {
          const res = await apiCall("api/promo/create", { days: state.adminPromoDays, max_uses: maxUses });
          showToast(
            currentLang === "en" ? `Promo code created: ${res.code}` : `Промокод создан: ${res.code}`,
            "success"
          );
          await loadPromos();
        } catch (err) {
          showToast(err.message, "error");
        } finally {
          btn.disabled = false;
        }
      });
    }

    if ($("admin-promo-delete-form")) {
      $("admin-promo-delete-form").addEventListener("submit", async (e) => {
        e.preventDefault();
        const code = ($("admin-promo-delete-input").value || "").trim().toUpperCase();
        if (!code) {
          showToast(t("promo_enter_del"), "error");
          return;
        }
        const btn = $("btn-admin-promo-delete");
        btn.disabled = true;
        try {
          await deletePromoByCode(code);
        } finally {
          btn.disabled = false;
        }
      });
    }

    if ($("btn-admin-promos-reload")) $("btn-admin-promos-reload").addEventListener("click", loadPromos);
    if ($("btn-admin-devices-reload")) $("btn-admin-devices-reload").addEventListener("click", loadTrustedDevices);
  }

  function init() {
    if (tg) {
      tg.ready();
      tg.expand();
      if (typeof tg.setHeaderColor === "function") tg.setHeaderColor("#0B0F19");
      if (typeof tg.setBackgroundColor === "function") tg.setBackgroundColor("#0B0F19");
    }
    state.startParam = extractStartParam();
    const parsed = parseStartParam(state.startParam);
    if (parsed.plan) selectPlan(parsed.plan);
    bindEvents();
    applyLang(currentLang);
    loadMe();
  }

  document.addEventListener("DOMContentLoaded", init);
})();
