/*
 * Shared helpers for the demo pages (no framework, no build). DEV ONLY.
 * Defaults are the PUBLIC lab demo values from README.md / .env.example — never put a real secret here.
 */
(function () {
  "use strict";

  const DEFAULTS = {
    baseUrl: "http://localhost:8080",
    ecommerceApiKey: "dev-ecommerce-key-local",
    merchantBoApiKey: "dev-merchant-bo-key-change-me",
    merchantId: "merchant-demo",          // part of the AAD; must match the merchant of the ECOMMERCE key
    aesKeyBase64: "OR+gyWqOKMP+WybfmCTzFW1LYLAZ6u2d5zCW46iv4fI=",
    payloadKeyId: "dev-2026-11",
  };
  const SETTINGS_KEY = "pgl-demo-settings";
  const PAYMENTS_KEY = "pgl-demo-payments";

  // localStorage may be unavailable (private mode, blocked storage): the pages still work, nothing is remembered.
  function readJson(key, fallback) {
    try { const v = localStorage.getItem(key); return v ? JSON.parse(v) : fallback; } catch { return fallback; }
  }
  function writeJson(key, value) {
    try { localStorage.setItem(key, JSON.stringify(value)); } catch { /* ignore */ }
  }

  const settings = {
    get() { return Object.assign({}, DEFAULTS, readJson(SETTINGS_KEY, {})); },
    save(partial) { writeJson(SETTINGS_KEY, Object.assign(readJson(SETTINGS_KEY, {}), partial)); },
    reset(keys) {
      const s = readJson(SETTINGS_KEY, {});
      keys.forEach(k => delete s[k]);
      writeJson(SETTINGS_KEY, s);
    },
    defaults: DEFAULTS,
  };

  /** Binds inputs [data-setting="name"] to the settings store. */
  function bindSettings(root, onChange) {
    const inputs = [...root.querySelectorAll("[data-setting]")];
    const fill = () => { const s = settings.get(); inputs.forEach(i => { i.value = s[i.dataset.setting]; }); };
    inputs.forEach(i => i.addEventListener("change", () => {
      settings.save({ [i.dataset.setting]: i.value.trim() });
      onChange && onChange();
    }));
    const resetBtn = root.querySelector("[data-reset-settings]");
    if (resetBtn) resetBtn.addEventListener("click", () => {
      settings.reset(inputs.map(i => i.dataset.setting));
      fill();
      onChange && onChange();
    });
    fill();
  }

  /** Payments created from the e-commerce page (the API has no list endpoint). Only ids and amounts, no PII. */
  const payments = {
    list() { return readJson(PAYMENTS_KEY, []); },
    upsert(p) {
      const all = payments.list().filter(x => x.payment_id !== p.payment_id);
      all.unshift({
        payment_id: p.payment_id, status: p.status, amount_minor: p.amount_minor, currency: p.currency,
        captured_amount_minor: p.captured_amount_minor, refunded_amount_minor: p.refunded_amount_minor,
        created_at: p.created_at,
      });
      writeJson(PAYMENTS_KEY, all.slice(0, 50));
    },
    clear() { writeJson(PAYMENTS_KEY, []); },
  };

  // ---- Idempotency keys: must match [A-Za-z0-9._:-]{8,128} (IdempotencyKey.java)
  function newIdempotencyKey(prefix) { return prefix + "-" + crypto.randomUUID(); }

  // ---- Money: always integer minor units (long), never floats.
  function parseMinor(text) {
    const t = String(text).trim();
    if (!/^\d{1,18}$/.test(t)) return null;
    const n = Number(t);
    return Number.isSafeInteger(n) && n > 0 ? n : null;
  }
  function fractionDigits(currency) {
    try {
      return new Intl.NumberFormat("fr-FR", { style: "currency", currency }).resolvedOptions().maximumFractionDigits;
    } catch { return 2; }
  }
  /** Display only: minor units -> "49,90 €". Uses string maths, no float rounding on the amount itself. */
  function formatMinor(minor, currency) {
    if (minor === null || minor === undefined || !currency) return "—";
    const digits = fractionDigits(currency);
    const s = String(minor).padStart(digits + 1, "0");
    const major = digits ? s.slice(0, -digits) + "." + s.slice(-digits) : s;
    try {
      return new Intl.NumberFormat("fr-FR", { style: "currency", currency, minimumFractionDigits: digits })
        .format(major); // string input keeps exactness in modern browsers
    } catch { return major + " " + currency; }
  }

  // ---- AES-256-GCM, same wire format as tools/EncryptPayload.java and AesGcmPayloadCipher:
  //      base64( IV(12) || ciphertext || tag(16) ), AAD = UTF-8("merchantId|idempotencyKey")
  function b64ToBytes(b64) {
    const bin = atob(b64.trim());
    return Uint8Array.from(bin, c => c.charCodeAt(0));
  }
  function bytesToB64(bytes) {
    let bin = "";
    for (let i = 0; i < bytes.length; i += 0x8000) bin += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
    return btoa(bin);
  }
  async function encryptPayload(aesKeyBase64, merchantId, idempotencyKey, plaintextJson) {
    if (!window.crypto || !crypto.subtle) {
      throw new Error("WebCrypto indisponible : ouvrez la page via http://localhost (contexte sécurisé), pas file://.");
    }
    let raw;
    try { raw = b64ToBytes(aesKeyBase64); } catch { throw new Error("Clé AES : base64 invalide."); }
    if (raw.length !== 32) throw new Error("Clé AES : 32 octets attendus (AES-256), reçu " + raw.length + ".");
    const key = await crypto.subtle.importKey("raw", raw, { name: "AES-GCM" }, false, ["encrypt"]);
    const iv = crypto.getRandomValues(new Uint8Array(12));
    const enc = new TextEncoder();
    const sealed = new Uint8Array(await crypto.subtle.encrypt(
      { name: "AES-GCM", iv, additionalData: enc.encode(merchantId + "|" + idempotencyKey), tagLength: 128 },
      key, enc.encode(plaintextJson)));
    const out = new Uint8Array(iv.length + sealed.length);
    out.set(iv, 0);
    out.set(sealed, iv.length);
    return bytesToB64(out);
  }

  // ---- HTTP
  function maskKey(k) { return !k ? "(vide)" : k.length <= 8 ? "****" : k.slice(0, 4) + "…" + k.slice(-4); }

  /** Calls the API and returns { request, status, ok, headers, body, isProblem, networkError }. Never throws. */
  async function callApi({ method, path, apiKey, idempotencyKey, body }) {
    const base = settings.get().baseUrl.replace(/\/+$/, "");
    const headers = { "X-Api-Key": apiKey };
    if (idempotencyKey) headers["Idempotency-Key"] = idempotencyKey;
    if (body !== undefined) headers["Content-Type"] = "application/json";
    const request = {
      method, url: base + path,
      headers: Object.assign({}, headers, { "X-Api-Key": maskKey(apiKey) }),
      body,
    };
    let res;
    try {
      res = await fetch(base + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
    } catch (e) {
      return { request, networkError: "Requête impossible (" + e.message + "). L'API tourne-t-elle sur " + base +
        " avec le profil local ? Le CORS n'accepte que http://localhost:5500 et http://127.0.0.1:5500." };
    }
    const type = res.headers.get("Content-Type") || "";
    const text = await res.text();
    let parsed = text;
    try { parsed = text ? JSON.parse(text) : null; } catch { /* keep text */ }
    const shown = {};
    ["Content-Type", "Location", "Idempotent-Replayed", "Retry-After"].forEach(h => {
      const v = res.headers.get(h); if (v) shown[h] = v;
    });
    return { request, status: res.status, ok: res.ok, headers: shown, body: parsed,
      isProblem: type.includes("application/problem+json") };
  }

  // ---- Rendering
  function el(tag, attrs, ...children) {
    const e = document.createElement(tag);
    Object.entries(attrs || {}).forEach(([k, v]) => {
      if (k === "class") e.className = v; else if (k === "text") e.textContent = v; else e.setAttribute(k, v);
    });
    children.flat().forEach(c => { if (c !== null && c !== undefined) e.append(c.nodeType ? c : String(c)); });
    return e;
  }
  function pre(obj) { return el("pre", { text: typeof obj === "string" ? obj : JSON.stringify(obj, null, 2) }); }

  /** Prepends an exchange (request + response, ProblemDetail highlighted) to a log container. */
  function renderExchange(container, label, r) {
    const entry = el("div", { class: "log-entry" });
    const statusText = r.networkError ? "erreur réseau" : r.status;
    entry.append(el("div", { class: "http-line" },
      new Date().toLocaleTimeString("fr-FR") + " · " + label + " → ",
      el("span", { class: "badge " + (r.ok ? "CAPTURED" : "FAILED"), text: String(statusText) })));
    entry.append(el("div", { class: "small muted", text: r.request.method + " " + r.request.url }));

    if (r.networkError) entry.append(el("div", { class: "problem", text: r.networkError }));
    if (r.isProblem && r.body && typeof r.body === "object") {
      entry.append(el("div", { class: "problem" },
        el("strong", { text: "ProblemDetail (RFC 7807) : " + (r.body.title || "") + " — " + (r.body.code || "") }),
        r.body.detail || ""));
    }
    const req = el("details", {}, el("summary", { class: "small", text: "Requête envoyée" }),
      pre({ headers: r.request.headers, body: r.request.body }));
    entry.append(req);
    if (!r.networkError) {
      entry.append(el("details", { open: "" }, el("summary", { class: "small", text: "Réponse" }),
        Object.keys(r.headers).length ? pre(r.headers) : null, pre(r.body === null ? "(corps vide)" : r.body)));
    }
    container.prepend(entry);
    container.closest(".card").hidden = false;
  }

  window.Demo = { settings, bindSettings, payments, newIdempotencyKey, parseMinor, formatMinor, encryptPayload,
    callApi, renderExchange, el };
})();
