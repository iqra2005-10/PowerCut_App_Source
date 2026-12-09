const encoder = new TextEncoder();
let page = "__POWER_CUT_PAGE__";

const json = (data, status = 200) => new Response(JSON.stringify(data), {
  status,
  headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" },
});

function encodeBase64Url(bytes) {
  let binary = "";
  for (const byte of new Uint8Array(bytes)) binary += String.fromCharCode(byte);
  return btoa(binary).replaceAll("+", "-").replaceAll("/", "_").replace(/=+$/, "");
}

function decodeBase64Url(value) {
  const base64 = value.replaceAll("-", "+").replaceAll("_", "/");
  const binary = atob(base64 + "=".repeat((4 - base64.length % 4) % 4));
  return Uint8Array.from(binary, (char) => char.charCodeAt(0));
}

async function signToken(secret, payload) {
  const key = await crypto.subtle.importKey("raw", encoder.encode(secret), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  const body = encodeBase64Url(encoder.encode(JSON.stringify(payload)));
  const signature = await crypto.subtle.sign("HMAC", key, encoder.encode(body));
  return `${body}.${encodeBase64Url(signature)}`;
}

async function isAdmin(request, secret) {
  if (!secret) return false;
  const token = (request.headers.get("authorization") || "").replace(/^Bearer\s+/i, "");
  const [body, signature, extra] = token.split(".");
  if (!body || !signature || extra) return false;
  try {
    const key = await crypto.subtle.importKey("raw", encoder.encode(secret), { name: "HMAC", hash: "SHA-256" }, false, ["verify"]);
    const valid = await crypto.subtle.verify("HMAC", key, decodeBase64Url(signature), encoder.encode(body));
    if (!valid) return false;
    const claims = JSON.parse(new TextDecoder().decode(decodeBase64Url(body)));
    return claims.role === "admin" && Number(claims.exp) > Math.floor(Date.now() / 1000);
  } catch {
    return false;
  }
}

async function form(request) {
  return Object.fromEntries(new URLSearchParams(await request.text()));
}

function number(value, label, { min = 0, allowZero = true } = {}) {
  const n = Number(value);
  if (!Number.isFinite(n) || n < min || (!allowZero && n === 0)) throw new Error(`${label} must be a valid number.`);
  return n;
}

function required(value, label) {
  const result = String(value ?? "").trim();
  if (!result) throw new Error(`${label} is required.`);
  return result;
}

async function all(db, sql, ...params) {
  const result = await db.prepare(sql).bind(...params).all();
  return result.results || [];
}

async function state(db) {
  const [residents, outages, runs, payments, settings] = await Promise.all([
    all(db, "SELECT id, name, unit, phone, status FROM residents ORDER BY id"),
    all(db, "SELECT id, date, off, back, generator FROM outages ORDER BY date DESC, id DESC"),
    all(db, "SELECT id, date, start, end, litres, price FROM runs ORDER BY date DESC, id DESC"),
    all(db, "SELECT id, resident_id AS residentId, date, amount, method FROM payments ORDER BY date DESC, id DESC"),
    db.prepare("SELECT fuel, capacity, fuel_price AS fuelPrice FROM settings WHERE id = 1").first(),
  ]);
  const totalCost = runs.reduce((sum, row) => sum + row.litres * row.price, 0);
  const active = residents.filter((row) => row.status === "Active");
  const share = active.length ? totalCost / active.length : 0;
  const totalPaid = payments.reduce((sum, row) => sum + row.amount, 0);
  const paidBy = (id) => payments.filter((row) => Number(row.residentId) === Number(id)).reduce((sum, row) => sum + row.amount, 0);
  const unpaid = active.reduce((sum, row) => sum + Math.max(0, share - paidBy(row.id)), 0);
  const fuelUsed = runs.reduce((sum, row) => sum + row.litres, 0);
  const runMinutes = runs.reduce((sum, row) => {
    const [ah, am] = row.start.split(":").map(Number), [bh, bm] = row.end.split(":").map(Number);
    let minutes = bh * 60 + bm - (ah * 60 + am);
    if (minutes < 0) minutes += 1440;
    return sum + minutes;
  }, 0);
  return {
    residents, outages: outages.map((r) => ({ ...r, generator: !!r.generator })), runs, payments,
    fuel: settings?.fuel ?? 0, fuelCapacity: settings?.capacity ?? 100, fuelPrice: settings?.fuelPrice ?? 0,
    summary: { totalCost, share, unpaid, totalPaid, fuelUsed, runMinutes },
  };
}

async function failLogin(db, ip) {
  const now = Math.floor(Date.now() / 1000);
  const current = await db.prepare("SELECT failures, blocked_until FROM login_attempts WHERE ip = ?").bind(ip).first();
  if (current?.blocked_until > now) return { blocked: true, retry: current.blocked_until - now };
  const failures = (current?.failures || 0) + 1;
  const blockedUntil = failures >= 5 ? now + 900 : 0;
  await db.prepare(`INSERT INTO login_attempts (ip, failures, blocked_until) VALUES (?, ?, ?)
    ON CONFLICT(ip) DO UPDATE SET failures = excluded.failures, blocked_until = excluded.blocked_until`)
    .bind(ip, failures, blockedUntil).run();
  return { blocked: failures >= 5, retry: blockedUntil ? 900 : 0 };
}

async function handleApi(request, env, url) {
  const db = env.DB;
  if (!db) return json({ error: "The online database is not ready yet." }, 503);
  const path = url.pathname;
  const method = request.method;
  if (path === "/api/health" && method === "GET") return json({ status: "ok", backend: "online" });
  if (path === "/api/active-members" && method === "GET") {
    return json(await all(db, "SELECT id, name FROM residents WHERE status = 'Active' ORDER BY name COLLATE NOCASE"));
  }
  if (path === "/api/admin/login" && method === "POST") {
    if (!env.ADMIN_PIN || !env.ADMIN_TOKEN_SECRET) return json({ error: "Admin login is not configured." }, 503);
    const ip = request.headers.get("CF-Connecting-IP") || request.headers.get("x-forwarded-for")?.split(",")[0]?.trim() || "unknown";
    const now = Math.floor(Date.now() / 1000);
    const current = await db.prepare("SELECT failures, blocked_until FROM login_attempts WHERE ip = ?").bind(ip).first();
    if (current?.blocked_until > now) return json({ error: "Too many attempts. Try again in 15 minutes." }, 429);
    const values = await form(request);
    if (values.pin !== env.ADMIN_PIN) {
      const result = await failLogin(db, ip);
      return json({ error: result.blocked ? "Too many incorrect PINs. Login is locked for 15 minutes." : "Incorrect admin PIN." }, result.blocked ? 429 : 401);
    }
    await db.prepare("DELETE FROM login_attempts WHERE ip = ?").bind(ip).run();
    const token = await signToken(env.ADMIN_TOKEN_SECRET, { role: "admin", exp: now + 28800 });
    return json({ token, expiresInSeconds: 28800 });
  }

  if (!(await isAdmin(request, env.ADMIN_TOKEN_SECRET))) return json({ error: "Admin login is required." }, 401);
  if (path === "/api/state" && method === "GET") return json(await state(db));
  if (method !== "POST") return json({ error: "Use GET or POST for this endpoint." }, 405);

  const values = await form(request);
  if (path === "/api/residents") {
    const name = required(values.name, "Resident name");
    const unit = required(values.unit, "Apartment number");
    try { await db.prepare("INSERT INTO residents (name, unit, phone, status) VALUES (?, ?, ?, 'Active')").bind(name, unit, values.phone || "").run(); }
    catch { return json({ error: "That apartment number is already registered." }, 400); }
  } else if (path === "/api/outages") {
    await db.prepare("INSERT INTO outages (date, off, back, generator) VALUES (?, ?, ?, ?)")
      .bind(required(values.date, "Date"), required(values.off, "Power-off time"), required(values.back, "Power-return time"), values.generator === "Yes" ? 1 : 0).run();
  } else if (path === "/api/runs") {
    const litres = number(values.litres, "Fuel used", { allowZero: false });
    const price = number(values.price, "Price per litre", { allowZero: false });
    const setting = await db.prepare("SELECT fuel FROM settings WHERE id = 1").first();
    if (litres > Number(setting?.fuel || 0)) return json({ error: "There is not enough fuel in the tank for this run." }, 400);
    await db.batch([
      db.prepare("INSERT INTO runs (date, start, end, litres, price) VALUES (?, ?, ?, ?, ?)").bind(required(values.date, "Date"), required(values.start, "Start time"), required(values.end, "End time"), litres, price),
      db.prepare("UPDATE settings SET fuel = fuel - ?, fuel_price = ? WHERE id = 1").bind(litres, price),
    ]);
  } else if (path === "/api/payments") {
    const residentId = number(values.residentId, "Resident", { min: 1, allowZero: false });
    const amount = number(values.amount, "Payment amount", { allowZero: false });
    const resident = await db.prepare("SELECT id FROM residents WHERE id = ?").bind(residentId).first();
    if (!resident) return json({ error: "Resident not found." }, 404);
    await db.prepare("INSERT INTO payments (resident_id, date, amount, method) VALUES (?, ?, ?, ?)")
      .bind(residentId, required(values.date, "Payment date"), amount, required(values.method, "Payment method")).run();
  } else if (path === "/api/fuel") {
    const litres = number(values.litres, "Fuel added", { allowZero: false });
    const price = number(values.price, "Price per litre", { allowZero: false });
    await db.prepare("UPDATE settings SET fuel = MIN(capacity, fuel + ?), fuel_price = ? WHERE id = 1").bind(litres, price).run();
  } else {
    return json({ error: "API endpoint not found." }, 404);
  }
  return json(await state(db));
}

export default {
  async fetch(request, env) {
    try {
      const url = new URL(request.url);
      if (url.pathname.startsWith("/api/")) return await handleApi(request, env, url);
      if (request.method !== "GET") return new Response("Method not allowed", { status: 405 });
      if (url.pathname === "/" || url.pathname === "/index.html") {
        return new Response(page, { headers: { "content-type": "text/html; charset=utf-8", "cache-control": "no-store" } });
      }
      return new Response("Not found", { status: 404 });
    } catch (error) {
      const message = error instanceof Error ? error.message : "Request failed.";
      return json({ error: message }, 400);
    }
  },
};
