import { DurableObject } from "cloudflare:workers";

const GROUP_ID = 1;
const SYSTEM_ID = 1000; // "Metagram" service user that posts the welcome message
const json = (o, s = 200) =>
  new Response(JSON.stringify(o), { status: s, headers: { "content-type": "application/json; charset=utf-8" } });

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method === "GET") return new Response("Metagram server OK", { status: 200 });
    if (url.pathname !== "/api" || request.method !== "POST") return json({ ok: false, error: "NOT_FOUND" }, 404);
    const stub = env.HUB.get(env.HUB.idFromName("main"));
    return stub.fetch(request);
  },
};

const hex = (buf) => [...new Uint8Array(buf)].map((b) => b.toString(16).padStart(2, "0")).join("");
const rnd = (n) => hex(crypto.getRandomValues(new Uint8Array(n)));

async function sha(text) {
  return hex(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text)));
}

const EMAIL_RE = /^[^\s@]{1,64}@[^\s@.]{1,100}(\.[^\s@.]{1,100})*\.[^\s@.]{2,}$/;
const CODE_TTL = 600;      // seconds a code stays valid
const CODE_GAP = 60;       // seconds between two codes for one email
const CODE_HOURLY = 5;     // codes per email per hour
const CODE_TRIES = 5;      // wrong attempts before the code is burned

/** Sends the login code by email. Provider is picked from the configured secrets. */
async function sendMail(env, to, code) {
  if (env.DEV_RETURN_CODE === "1") return; // local tests only, never set in production
  const subject = "کد ورود متاگرام: " + code;
  const text = "کد ورود شما به متاگرام: " + code + "\n\nاین کد ۱۰ دقیقه اعتبار دارد.\nاگر شما درخواست نکرده‌اید این ایمیل را نادیده بگیرید.";
  const provider = env.MAIL_PROVIDER || (env.AGENTMAIL_API_KEY ? "agentmail" : env.APPS_SCRIPT_URL ? "appsscript" : "");
  if (provider === "agentmail") {
    if (!env.AGENTMAIL_API_KEY || !env.AGENTMAIL_INBOX) throw new Error("MAIL_NOT_CONFIGURED");
    const r = await fetch("https://api.agentmail.to/v0/inboxes/" + encodeURIComponent(env.AGENTMAIL_INBOX) + "/messages/send", {
      method: "POST",
      headers: { Authorization: "Bearer " + env.AGENTMAIL_API_KEY, "content-type": "application/json" },
      body: JSON.stringify({ to, subject, text }),
    });
    if (!r.ok) throw new Error("MAIL_FAILED " + r.status + " " + (await r.text()).slice(0, 200));
    return;
  }
  if (provider === "appsscript") {
    if (!env.APPS_SCRIPT_URL || !env.APPS_SCRIPT_SECRET) throw new Error("MAIL_NOT_CONFIGURED");
    const r = await fetch(env.APPS_SCRIPT_URL, {
      method: "POST", redirect: "follow",
      headers: { "content-type": "text/plain;charset=utf-8" },
      body: JSON.stringify({ secret: env.APPS_SCRIPT_SECRET, to, subject, body: text }),
    });
    const t = await r.text();
    if (!r.ok || !/"ok"\s*:\s*true/.test(t)) throw new Error("MAIL_FAILED " + r.status + " " + t.slice(0, 200));
    return;
  }
  throw new Error("MAIL_NOT_CONFIGURED");
}

export class Hub extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.sql = ctx.storage.sql;
    this.waiters = new Set();
    this.sql.exec(`CREATE TABLE IF NOT EXISTS users(
      id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT UNIQUE COLLATE NOCASE NOT NULL,
      salt TEXT NOT NULL, hash TEXT NOT NULL, created INTEGER NOT NULL)`);
    for (const col of ["email TEXT", "name TEXT"]) {
      try { this.sql.exec("ALTER TABLE users ADD COLUMN " + col); } catch (e) { /* column already there */ }
    }
    this.sql.exec(`CREATE TABLE IF NOT EXISTS codes(
      email TEXT PRIMARY KEY, hash TEXT NOT NULL, exp INTEGER NOT NULL, tries INTEGER NOT NULL DEFAULT 0,
      sent INTEGER NOT NULL, hour_start INTEGER NOT NULL, hour_count INTEGER NOT NULL)`);
    this.sql.exec(`CREATE TABLE IF NOT EXISTS sessions(token TEXT PRIMARY KEY, user_id INTEGER NOT NULL)`);
    this.sql.exec(`CREATE TABLE IF NOT EXISTS messages(
      id INTEGER PRIMARY KEY AUTOINCREMENT, user_id INTEGER NOT NULL, text TEXT NOT NULL,
      date INTEGER NOT NULL, rid TEXT)`);
    if (this.sql.exec("SELECT COUNT(*) AS c FROM messages").toArray()[0].c === 0) {
      this.sql.exec("INSERT INTO messages(user_id, text, date) VALUES(?,?,?)", SYSTEM_ID,
        "به گروه عمومی متاگرام خوش آمدید 👋", Math.floor(Date.now() / 1000));
    }
  }

  userRow(id) {
    return this.sql.exec("SELECT id, username, COALESCE(name, username) AS name FROM users WHERE id = ?", id).toArray()[0];
  }
  auth(token) {
    if (!token) return null;
    const r = this.sql.exec("SELECT user_id FROM sessions WHERE token = ?", String(token)).toArray()[0];
    return r ? r.user_id : null;
  }
  lastId() {
    const r = this.sql.exec("SELECT COALESCE(MAX(id),0) AS m FROM messages").toArray()[0];
    return r.m;
  }
  allUsers() {
    const rows = this.sql.exec("SELECT id, username, COALESCE(name, username) AS name FROM users ORDER BY id").toArray();
    rows.push({ id: SYSTEM_ID, username: "metagram", name: "متاگرام" });
    return rows;
  }
  msgs(afterId, limit) {
    return this.sql.exec(
      "SELECT id, user_id AS u, text, date FROM messages WHERE id > ? ORDER BY id ASC LIMIT ?", afterId, limit).toArray();
  }
  count() {
    return this.sql.exec("SELECT COUNT(*) AS c FROM users").toArray()[0].c + 1;
  }
  wake() {
    for (const w of [...this.waiters]) w();
  }

  async fetch(request) {
    let b;
    try { b = await request.json(); } catch { return json({ ok: false, error: "BAD_JSON" }, 400); }
    const op = b.op;
    try {
      if (op === "code_send") return await this.opCodeSend(b);
      if (op === "code_verify") return await this.opCodeVerify(b);
      const uid = this.auth(b.token);
      if (!uid) return json({ ok: false, error: "AUTH" }, 401);
      const me = this.userRow(uid);
      const base = { ok: true, group: { id: GROUP_ID, title: this.env.GROUP_TITLE || "Public group", count: this.count() } };
      if (op === "state") {
        return json({ ...base, me, last: this.lastId(), users: this.allUsers(), now: Math.floor(Date.now() / 1000) });
      }
      if (op === "history") {
        // newest first, ids lower than "before" (0 = from the end)
        const before = Number(b.before) > 0 ? Number(b.before) : 2147483647;
        const limit = Math.min(Math.max(Number(b.limit) || 30, 1), 100);
        const rows = this.sql.exec(
          "SELECT id, user_id AS u, text, date FROM messages WHERE id < ? ORDER BY id DESC LIMIT ?", before, limit).toArray();
        return json({ ...base, me, messages: rows, last: this.lastId(), users: this.allUsers() });
      }
      if (op === "send") {
        const text = String(b.text || "").slice(0, 4000);
        if (!text.trim()) return json({ ok: false, error: "EMPTY" }, 400);
        const rid = b.rid ? String(b.rid) : null;
        if (rid) {
          const dup = this.sql.exec("SELECT id, date FROM messages WHERE user_id = ? AND rid = ?", uid, rid).toArray()[0];
          if (dup) return json({ ...base, me, message: { id: dup.id, u: uid, text, date: dup.date } });
        }
        const date = Math.floor(Date.now() / 1000);
        const r = this.sql.exec(
          "INSERT INTO messages(user_id, text, date, rid) VALUES(?,?,?,?) RETURNING id", uid, text, date, rid).toArray()[0];
        this.wake();
        return json({ ...base, me, message: { id: r.id, u: uid, text, date } });
      }
      if (op === "poll") {
        // long-poll: wait up to ~20s for messages with id > since
        const since = Math.max(Number(b.since) || 0, 0);
        const wait = Math.min(Math.max(Number(b.wait) || 0, 0), 25) * 1000;
        const have = () => this.lastId() > since;
        if (!have() && wait > 0) {
          await new Promise((resolve) => {
            let done = false;
            const fin = () => { if (done) return; done = true; clearTimeout(t); this.waiters.delete(check); resolve(); };
            const check = () => { if (have()) fin(); };
            const t = setTimeout(fin, wait);
            this.waiters.add(check);
          });
        }
        const rows = this.msgs(since, 100);
        return json({ ...base, me, messages: rows, last: this.lastId(), users: rows.length ? this.allUsers() : [] });
      }
      return json({ ok: false, error: "UNKNOWN_OP" }, 400);
    } catch (e) {
      return json({ ok: false, error: "SERVER", detail: String(e && e.message || e) }, 500);
    }
  }

  session(row) {
    const token = rnd(32);
    this.sql.exec("INSERT INTO sessions(token, user_id) VALUES(?,?)", token, row.id);
    return json({
      ok: true, token, me: this.userRow(row.id),
      group: { id: GROUP_ID, title: this.env.GROUP_TITLE || "Public group", count: this.count() },
      last: this.lastId(), users: this.allUsers(), now: Math.floor(Date.now() / 1000),
    });
  }

  userByEmail(email) {
    return this.sql.exec("SELECT id FROM users WHERE email = ?", email).toArray()[0];
  }

  async opCodeSend(b) {
    const email = String(b.email || "").trim().toLowerCase();
    if (!EMAIL_RE.test(email) || email.length > 254) return json({ ok: false, error: "BAD_EMAIL" }, 400);
    const exists = !!this.userByEmail(email);
    if (!exists && this.count() - 1 >= Number(this.env.MAX_USERS || 50)) return json({ ok: false, error: "FULL" }, 403);
    const now = Math.floor(Date.now() / 1000);
    const old = this.sql.exec("SELECT sent, hour_start, hour_count FROM codes WHERE email = ?", email).toArray()[0];
    let hourStart = now, hourCount = 1;
    if (old) {
      if (now - old.sent < CODE_GAP) return json({ ok: false, error: "WAIT", wait: CODE_GAP - (now - old.sent) }, 429);
      if (now - old.hour_start < 3600) {
        if (old.hour_count >= CODE_HOURLY) return json({ ok: false, error: "TOO_MANY_CODES" }, 429);
        hourStart = old.hour_start; hourCount = old.hour_count + 1;
      }
    }
    const code = String(100000 + (crypto.getRandomValues(new Uint32Array(1))[0] % 900000));
    this.sql.exec(
      "INSERT OR REPLACE INTO codes(email, hash, exp, tries, sent, hour_start, hour_count) VALUES(?,?,?,?,?,?,?)",
      email, await sha(email + ":" + code), now + CODE_TTL, 0, now, hourStart, hourCount);
    try {
      await sendMail(this.env, email, code);
    } catch (e) {
      this.sql.exec("DELETE FROM codes WHERE email = ?", email);
      const m = String(e && e.message || e);
      return json({ ok: false, error: m.startsWith("MAIL_NOT_CONFIGURED") ? "MAIL_NOT_CONFIGURED" : "MAIL_FAILED", detail: m.slice(0, 200) }, 502);
    }
    const out = { ok: true, exists, length: 6, wait: CODE_GAP, ttl: CODE_TTL };
    if (this.env.DEV_RETURN_CODE === "1") out.dev_code = code;
    return json(out);
  }

  async opCodeVerify(b) {
    const email = String(b.email || "").trim().toLowerCase();
    const code = String(b.code || "").trim();
    if (!EMAIL_RE.test(email) || !/^\d{6}$/.test(code)) return json({ ok: false, error: "CODE_INVALID" }, 400);
    const now = Math.floor(Date.now() / 1000);
    const row = this.sql.exec("SELECT hash, exp, tries FROM codes WHERE email = ?", email).toArray()[0];
    if (!row || row.exp < now) return json({ ok: false, error: "CODE_EXPIRED" }, 400);
    if (row.tries >= CODE_TRIES) {
      this.sql.exec("DELETE FROM codes WHERE email = ?", email);
      return json({ ok: false, error: "CODE_EXPIRED" }, 400);
    }
    if ((await sha(email + ":" + code)) !== row.hash) {
      this.sql.exec("UPDATE codes SET tries = tries + 1 WHERE email = ?", email);
      return json({ ok: false, error: "CODE_INVALID" }, 400);
    }
    let user = this.userByEmail(email);
    if (!user) {
      const first = String(b.first_name || "").trim().slice(0, 40);
      const last = String(b.last_name || "").trim().slice(0, 40);
      if (!first) return json({ ok: true, need_signup: true }); // code stays valid for the next call
      if (this.count() - 1 >= Number(this.env.MAX_USERS || 50)) return json({ ok: false, error: "FULL" }, 403);
      const name = (first + " " + last).trim();
      let username = "";
      for (let i = 0; i < 20; i++) {
        username = "user" + (100000 + (crypto.getRandomValues(new Uint32Array(1))[0] % 900000));
        if (!this.sql.exec("SELECT 1 FROM users WHERE username = ?", username).toArray().length) break;
      }
      this.sql.exec("INSERT INTO users(username, salt, hash, created, email, name) VALUES(?,?,?,?,?,?)",
        username, "", "", now, email, name);
      user = this.userByEmail(email);
    }
    this.sql.exec("DELETE FROM codes WHERE email = ?", email);
    return this.session(user);
  }
}
