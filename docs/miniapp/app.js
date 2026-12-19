(() => {
  "use strict";

  const CFG = window.MINIAPP_CONFIG || {};
  const API_BASE = String(CFG.API_BASE_URL || "").replace(/\/+$/, "");
  const tg = window.Telegram && window.Telegram.WebApp ? window.Telegram.WebApp : null;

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
    // Expected format: pay_<uid>_<plan>
    if (!param || !param.startsWith("pay_")) return { uid: "", plan: "" };
    const rest = param.slice(4);
    const lastIdx = rest.lastIndexOf("_");
    if (lastIdx <= 0) return { uid: rest, plan: "" };
    const uid = rest.slice(0, lastIdx);
    const plan = rest.slice(lastIdx + 1);
    return { uid, plan };
  }

  async function apiCall(route, payload = {}) {
    if (!API_BASE) throw new Error("API_BASE_URL не настроен в config.js");
    const cleanRoute = String(route || "").replace(/^\/+/, "");
    const url = `${API_BASE}?route=${cleanRoute}`;
    const initData = getInitData();
    const resp = await fetch(url, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Telegram-Init-Data": initData,
      },
      body: JSON.stringify({
        ...payload,
        initData,
      }),
    });
    const data = await resp.json().catch(() => ({}));
    if (!resp.ok || data.error) {
      throw new Error(data.error || `Ошибка сервера (${resp.status})`);
    }
    return data;
  }

  function formatDate(unixSec) {
    if (!unixSec) return "";
    const d = new Date(unixSec * 1000);
    return d.toLocaleString("ru-RU", {
      day: "2-digit",
      month: "2-digit",
      year: "numeric",
      hour: "2-digit",
      minute: "2-digit",
    });
  }

  function formatRemaining(sub) {
    if (!sub || !sub.isActive) return "Подписка не активна";
    if (sub.permanent) return "Бессрочно (Специальный)";
    const d = Math.max(0, Number(sub.daysLeft || 0));
    const h = Math.max(0, Number(sub.hoursLeft || 0));
    return `Осталось: ${d} дн. ${h} ч.`;
  }

  function tierDisplay(tier) {
    if (tier === "special") return { label: "Специальный", badge: "Special", cls: "badge-special" };
    if (tier === "premium") return { label: "Premium", badge: "Premium", cls: "badge-premium" };
    return { label: "Бесплатный", badge: "Free", cls: "badge-free" };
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

    if (state.isAdmin) {
      $("tab-bar").classList.remove("hidden");
    } else {
      $("tab-bar").classList.add("hidden");
    }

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
      $("sub-expiry").textContent = "Оформите Premium, чтобы отключить рекламу перед сериями";
    } else if (data.permanent) {
      $("sub-expiry").textContent = "Доступ выдан навсегда";
    } else {
      $("sub-expiry").textContent = `Действует до ${formatDate(data.expiresAt)}`;
    }

    $("account-email").textContent = data.email || data.uid || "Аккаунт привязан";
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
      showToast("Сначала привяжите аккаунт трекера", "error");
      return;
    }
    const giftEnabled = Boolean($("gift-toggle") && $("gift-toggle").checked);
    const giftRecipient = giftEnabled && $("gift-recipient-input")
      ? $("gift-recipient-input").value.trim()
      : "";
    if (giftEnabled && !giftRecipient) {
      showToast("Введите никнейм или Email друга для подарка", "error");
      return;
    }

    const btnStars = $("btn-pay-stars");
    const btnCard = $("btn-pay-card");
    btnStars.disabled = true;
    btnCard.disabled = true;

    try {
      const payload = {
        plan: state.selectedPlan,
        method,
        uid: state.profile.uid,
      };
      if (giftEnabled && giftRecipient) {
        payload.gift_recipient = giftRecipient;
      }
      const res = await apiCall("api/create-invoice", payload);

      if (!res.invoiceUrl) {
        throw new Error("Не удалось получить ссылку на оплату");
      }

      if (tg && typeof tg.openInvoice === "function") {
        tg.openInvoice(res.invoiceUrl, async (status) => {
          if (status === "paid") {
            showToast("Оплата прошла! Обновляем подписку...", "success");
            // Small delay to allow Telegram webhook to commit Firestore transaction
            await new Promise((r) => setTimeout(r, 1400));
            await loadMe();
            setTimeout(() => loadMe(), 2500);
          } else if (status === "cancelled") {
            showToast("Оплата отменена");
          } else if (status === "failed") {
            showToast("Ошибка при оплате", "error");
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

  // ==================== ADMIN ====================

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
    listEl.innerHTML = `<div class="muted-text">Загрузка списка...</div>`;
    try {
      const query = ($("admin-search-input").value || "").trim();
      const res = await apiCall("api/admin/subscribers", { query });
      state.subscribers = Array.isArray(res.subscribers) ? res.subscribers : [];
      $("admin-count").textContent = String(state.subscribers.length);
      renderSubscribers();
    } catch (err) {
      listEl.innerHTML = `<div class="muted-text">Ошибка: ${escapeHtml(err.message)}</div>`;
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
      listEl.innerHTML = `<div class="muted-text">Активных подписчиков не найдено.</div>`;
      return;
    }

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
        <div class="sub-item-meta">${escapeHtml(formatRemaining(sub))}${!sub.permanent && sub.expiresAt ? ` • до ${escapeHtml(formatDate(sub.expiresAt))}` : ""}</div>
        <div class="sub-item-actions">
          <button type="button" class="btn btn-ghost btn-sm btn-edit-days">Изменить дни</button>
          <button type="button" class="btn btn-danger btn-sm btn-revoke">Отобрать подписку</button>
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
    askConfirm("Отобрать подписку", `Отобрать подписку у ${label}?`, async () => {
      try {
        await apiCall("api/admin/revoke", { uid: sub.uid });
        showToast(`Подписка отозвана у ${label}`, "success");
        loadSubscribers();
      } catch (err) {
        showToast(err.message, "error");
      }
    });
  }

  async function loadPromos() {
    const listEl = $("admin-promos-list");
    if (!listEl) return;
    listEl.innerHTML = `<div class="muted-text">Загрузка промокодов...</div>`;
    try {
      const res = await apiCall("api/promo/list", {});
      state.promos = Array.isArray(res.promos) ? res.promos : [];
      $("admin-promos-count").textContent = String(state.promos.length);
      renderPromos();
    } catch (err) {
      listEl.innerHTML = `<div class="muted-text">Ошибка: ${escapeHtml(err.message)}</div>`;
      showToast(err.message, "error");
    }
  }

  function renderPromos() {
    const listEl = $("admin-promos-list");
    if (!listEl) return;
    if (!state.promos.length) {
      listEl.innerHTML = `<div class="muted-text">Промокодов пока нет.</div>`;
      return;
    }

    listEl.innerHTML = "";
    for (const promo of state.promos) {
      const limitLabel = promo.max_uses === 0 ? "∞" : String(promo.max_uses);
      const badgeCls = promo.active ? "badge-premium" : "badge-muted";
      const badgeText = promo.active ? "Активен" : "Использован";
      const item = document.createElement("div");
      item.className = "sub-item";
      item.innerHTML = `
        <div class="sub-item-head">
          <span class="sub-item-email">${escapeHtml(promo.code)}</span>
          <span class="badge ${badgeCls}">${badgeText}</span>
        </div>
        <div class="sub-item-meta">${escapeHtml(String(promo.days))} дн. • Активаций: ${escapeHtml(String(promo.used_count || 0))} / ${escapeHtml(limitLabel)}</div>
        <div class="sub-item-actions">
          <button type="button" class="btn btn-ghost btn-sm btn-copy-promo" aria-label="Скопировать промокод ${escapeHtml(promo.code)}">Копировать</button>
          <button type="button" class="btn btn-danger btn-sm btn-delete-promo" aria-label="Удалить промокод ${escapeHtml(promo.code)}">Удалить</button>
        </div>
      `;

      item.querySelector(".btn-copy-promo").addEventListener("click", async () => {
        try {
          if (navigator.clipboard && typeof navigator.clipboard.writeText === "function") {
            await navigator.clipboard.writeText(promo.code);
            showToast(`Скопировано: ${promo.code}`, "success");
          } else {
            showToast(promo.code, "info");
          }
        } catch {
          showToast(promo.code, "info");
        }
      });

      item.querySelector(".btn-delete-promo").addEventListener("click", () => {
        askConfirm("Удалить промокод", `Удалить промокод ${promo.code}?`, async () => {
          await deletePromoByCode(promo.code);
        });
      });

      listEl.appendChild(item);
    }
  }

  async function deletePromoByCode(code) {
    const clean = String(code || "").trim().toUpperCase();
    if (!clean) {
      showToast("Введите промокод для удаления", "error");
      return;
    }
    try {
      const res = await apiCall("api/promo/delete", { code: clean });
      showToast(res.message || `Промокод ${clean} удалён`, "success");
      const delInput = $("admin-promo-delete-input");
      if (delInput && delInput.value.trim().toUpperCase() === clean) {
        delInput.value = "";
      }
      await loadPromos();
    } catch (err) {
      showToast(err.message, "error");
    }
  }

  async function loadTrustedDevices() {
    const listEl = $("admin-devices-list");
    if (!listEl) return;
    listEl.innerHTML = `<div class="muted-text">Загрузка устройств...</div>`;
    try {
      const res = await apiCall("api/admin/trusted-devices", {});
      state.trustedDevices = Array.isArray(res.devices) ? res.devices : [];
      $("admin-devices-count").textContent = String(state.trustedDevices.length);
      renderTrustedDevices();
    } catch (err) {
      listEl.innerHTML = `<div class="muted-text">Ошибка: ${escapeHtml(err.message)}</div>`;
      showToast(err.message, "error");
    }
  }

  function renderTrustedDevices() {
    const listEl = $("admin-devices-list");
    if (!listEl) return;
    if (!state.trustedDevices.length) {
      listEl.innerHTML = `<div class="muted-text">Доверенных устройств нет.</div>`;
      return;
    }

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
        <div class="sub-item-meta">ID: ${escapeHtml(dev.device_id)} • IP: ${escapeHtml(ipText)} • до ${escapeHtml(untilText)}</div>
        <div class="sub-item-actions">
          <button type="button" class="btn btn-danger btn-sm btn-revoke-device" aria-label="Отозвать устройство ${escapeHtml(dev.device_name || dev.device_id)}">Отозвать доступ</button>
        </div>
      `;

      item.querySelector(".btn-revoke-device").addEventListener("click", () => {
        const label = dev.device_name || dev.device_id;
        askConfirm(
          "Отозвать устройство",
          `Отозвать доверенное устройство «${label}»? Текущие 2FA-сессии этого устройства будут немедленно сброшены.`,
          async () => {
            try {
              const res = await apiCall("api/admin/trusted-devices/revoke", {
                device_id: dev.device_id,
              });
              showToast(res.message || "Устройство отозвано", "success");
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
          showToast("Аккаунт успешно привязан!", "success");
          $("link-email-input").value = "";
        } else {
          showToast("Аккаунт с таким Email не найден в Firestore", "error");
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
        if (giftToggle.checked && $("gift-recipient-input")) {
          $("gift-recipient-input").focus();
        }
      });
    }

    // Admin duration chips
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
        showToast(`Тариф «Специальный» выдан для ${email}`, "success");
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

    // Days modal
    document.querySelectorAll(".days-preset").forEach((btn) => {
      btn.addEventListener("click", () => {
        $("days-modal-input").value = btn.dataset.val;
      });
    });

    $("btn-days-cancel").addEventListener("click", () => $("days-modal").close());

    $("days-modal-form").addEventListener("submit", async (e) => {
      e.preventDefault();
      if (!state.editingSub) return;
      const days = Number($("days-modal-input").value);
      if (!Number.isFinite(days) || days < 1) return;
      try {
        await apiCall("api/admin/update-days", {
          uid: state.editingSub.uid,
          days: Math.floor(days),
        });
        $("days-modal").close();
        showToast("Срок подписки обновлён", "success");
        loadSubscribers();
      } catch (err) {
        showToast(err.message, "error");
      }
    });

    // Confirmation dialog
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

    // Promo codes admin events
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
          showToast("Укажите корректный лимит активаций (0 = безлимит)", "error");
          return;
        }
        btn.disabled = true;
        try {
          const res = await apiCall("api/promo/create", {
            days: state.adminPromoDays,
            max_uses: maxUses,
          });
          showToast(`Промокод создан: ${res.code}`, "success");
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
          showToast("Введите промокод для удаления", "error");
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

    if ($("btn-admin-promos-reload")) {
      $("btn-admin-promos-reload").addEventListener("click", loadPromos);
    }

    if ($("btn-admin-devices-reload")) {
      $("btn-admin-devices-reload").addEventListener("click", loadTrustedDevices);
    }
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
    loadMe();
  }

  document.addEventListener("DOMContentLoaded", init);
})();
