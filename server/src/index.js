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

async function hashPw(password, salt) {
  const key = await crypto.subtle.importKey("raw", new TextEncoder().encode(password), "PBKDF2", false, ["deriveBits"]);
  const bits = await crypto.subtle.deriveBits(
    { name: "PBKDF2", hash: "SHA-256", salt: new TextEncoder().encode(salt), iterations: 50000 }, key, 256);
  return hex(bits);
}

export class Hub extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.sql = ctx.storage.sql;
    this.waiters = new Set();
    this.sql.exec(`CREATE TABLE IF NOT EXISTS users(
      id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT UNIQUE COLLATE NOCASE NOT NULL,
      salt TEXT NOT NULL, hash TEXT NOT NULL, created INTEGER NOT NULL)`);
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
    return this.sql.exec("SELECT id, username FROM users WHERE id = ?", id).toArray()[0];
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
    const rows = this.sql.exec("SELECT id, username FROM users ORDER BY id").toArray();
    rows.push({ id: SYSTEM_ID, username: "metagram" });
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
      if (op === "auth") return await this.opAuth(b);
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

  async opAuth(b) {
    const username = String(b.username || "").trim();
    const password = String(b.password || "");
    if (!/^[A-Za-z0-9_]{3,20}$/.test(username)) return json({ ok: false, error: "BAD_USERNAME" }, 400);
    if (password.length < 4 || password.length > 100) return json({ ok: false, error: "BAD_PASSWORD" }, 400);
    let row = this.sql.exec("SELECT id, username, salt, hash FROM users WHERE username = ?", username).toArray()[0];
    if (!row) {
      const max = Number(this.env.MAX_USERS || 50);
      if (this.count() - 1 >= max) return json({ ok: false, error: "FULL" }, 403);
      const salt = rnd(16);
      const hash = await hashPw(password, salt);
      this.sql.exec("INSERT INTO users(username, salt, hash, created) VALUES(?,?,?,?)",
        username, salt, hash, Math.floor(Date.now() / 1000));
      row = this.sql.exec("SELECT id, username, salt, hash FROM users WHERE username = ?", username).toArray()[0];
    } else {
      const h = await hashPw(password, row.salt);
      if (h !== row.hash) return json({ ok: false, error: "WRONG_PASSWORD" }, 403);
    }
    const token = rnd(32);
    this.sql.exec("INSERT INTO sessions(token, user_id) VALUES(?,?)", token, row.id);
    return json({
      ok: true, token, me: { id: row.id, username: row.username },
      group: { id: GROUP_ID, title: this.env.GROUP_TITLE || "Public group", count: this.count() },
      last: this.lastId(), users: this.allUsers(), now: Math.floor(Date.now() / 1000),
    });
  }
}
