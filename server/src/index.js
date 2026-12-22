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

const USERNAME_RE = /^[A-Za-z][A-Za-z0-9_]{4,31}$/;
const RESERVED = new Set(["metagram", "admin", "support", "telegram", "root", "system"]);
const COLS = "id, username, name, first, last, bio, email, email_find AS find, email_see AS see, seen, seen_vis AS sv, online_vis AS ov";
const MSGCOLS = "id, user_id AS u, COALESCE(peer,0) AS p, text, date, reply AS r, edit_date AS e, fwd_name AS fn, fwd_uid AS fu";
const VIS = "deleted = 0 AND (COALESCE(peer,0) = 0 OR user_id = ? OR peer = ?) AND id NOT IN (SELECT mid FROM hidden WHERE user_id = ?)";
const ONLINE_SECS = 45;
const now = () => Math.floor(Date.now() / 1000);

export class Hub extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.sql = ctx.storage.sql;
    this.waiters = new Set();
    this.sql.exec(`CREATE TABLE IF NOT EXISTS users(
      id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT UNIQUE COLLATE NOCASE NOT NULL,
      salt TEXT NOT NULL, hash TEXT NOT NULL, created INTEGER NOT NULL)`);
    for (const col of ["email TEXT", "name TEXT", "first TEXT", "last TEXT", "bio TEXT",
      "email_find INTEGER DEFAULT 1", "email_see INTEGER DEFAULT 0"]) {
      try { this.sql.exec("ALTER TABLE users ADD COLUMN " + col); } catch (e) { /* column already there */ }
    }
    this.sql.exec(`CREATE TABLE IF NOT EXISTS codes(
      email TEXT PRIMARY KEY, hash TEXT NOT NULL, exp INTEGER NOT NULL, tries INTEGER NOT NULL DEFAULT 0,
      sent INTEGER NOT NULL, hour_start INTEGER NOT NULL, hour_count INTEGER NOT NULL)`);
    this.sql.exec(`CREATE TABLE IF NOT EXISTS sessions(token TEXT PRIMARY KEY, user_id INTEGER NOT NULL)`);
    for (const col of ["device TEXT", "created INTEGER", "last INTEGER", "ip TEXT"]) {
      try { this.sql.exec("ALTER TABLE sessions ADD COLUMN " + col); } catch (e) { /* column already there */ }
    }
    this.sql.exec(`CREATE TABLE IF NOT EXISTS messages(
      id INTEGER PRIMARY KEY AUTOINCREMENT, user_id INTEGER NOT NULL, text TEXT NOT NULL,
      date INTEGER NOT NULL, rid TEXT)`);
    try { this.sql.exec("ALTER TABLE messages ADD COLUMN peer INTEGER DEFAULT 0"); } catch (e) { /* column already there */ }
    this.sql.exec(`CREATE TABLE IF NOT EXISTS reads(user_id INTEGER NOT NULL, peer INTEGER NOT NULL, last INTEGER NOT NULL,
      PRIMARY KEY(user_id, peer))`);
    for (const col of ["seen INTEGER", "online_vis INTEGER DEFAULT 1", "seen_vis INTEGER DEFAULT 1"]) {
      try { this.sql.exec("ALTER TABLE users ADD COLUMN " + col); } catch (e) { /* column already there */ }
    }
    for (const col of ["reply INTEGER", "edit_date INTEGER", "deleted INTEGER DEFAULT 0", "fwd_name TEXT", "fwd_uid INTEGER"]) {
      try { this.sql.exec("ALTER TABLE messages ADD COLUMN " + col); } catch (e) { /* column already there */ }
    }
    this.sql.exec("CREATE TABLE IF NOT EXISTS hidden(user_id INTEGER NOT NULL, mid INTEGER NOT NULL, PRIMARY KEY(user_id, mid))");
    this.sql.exec("CREATE TABLE IF NOT EXISTS evlog(id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, mid INTEGER NOT NULL, date INTEGER)");
    this.sql.exec("CREATE TABLE IF NOT EXISTS meta(k TEXT PRIMARY KEY, v TEXT)");
    // one-time wipe (2026-12-22): the owner asked for every test account to be deleted
    if (!this.sql.exec("SELECT v FROM meta WHERE k = 'reset_v'").toArray().length) {
      for (const t of ["users", "sessions", "messages", "codes", "reads", "hidden", "evlog"]) this.sql.exec("DELETE FROM " + t);
      try { this.sql.exec("DELETE FROM sqlite_sequence"); } catch (e) { /* no sequences yet */ }
      this.sql.exec("INSERT INTO meta(k, v) VALUES('reset_v', '1')");
    }
    this.eph = [];
    this.ephId = 0;
    this.touched = {};
    if (this.sql.exec("SELECT COUNT(*) AS c FROM messages").toArray()[0].c === 0) {
      this.sql.exec("INSERT INTO messages(user_id, text, date, peer) VALUES(?,?,?,0)", SYSTEM_ID,
        "به گروه عمومی متاگرام خوش آمدید 👋", now());
    }
  }

  // ---------------------------------------------------------------- users

  /** can a viewer see this user's email? see: 0 nobody, 1 everybody, 2 people I have a private chat with */
  knows(a, b) {
    return this.sql.exec(
      "SELECT 1 FROM messages WHERE peer <> 0 AND ((user_id = ? AND peer = ?) OR (user_id = ? AND peer = ?)) LIMIT 1",
      a, b, b, a).toArray().length > 0;
  }
  userOut(r, viewer) {
    const unset = String(r.username).startsWith("~");
    const first = r.first != null ? r.first : (r.name != null ? r.name : (unset ? "" : r.username));
    const last = r.last != null ? r.last : "";
    const o = { id: r.id, username: unset ? "" : r.username, first, last, name: (first + " " + last).trim(),
      bio: r.bio || "" };
    const t = now();
    if (r.id === viewer || r.sv !== 0) { o.online = !!(r.seen && t - r.seen < ONLINE_SECS); o.seen = r.seen || 0; }
    else { o.online = false; o.seen = 0; o.hidden = true; }
    if (r.id === viewer) { o.email = r.email || ""; o.find = r.find; o.see = r.see; o.ov = r.ov; o.sv = r.sv; }
    else if (r.email && (r.see === 1 || (r.see === 2 && this.knows(r.id, viewer)))) o.email = r.email;
    return o;
  }
  userRow(id, viewer) {
    const r = this.sql.exec("SELECT " + COLS + " FROM users WHERE id = ?", id).toArray()[0];
    return r ? this.userOut(r, viewer == null ? id : viewer) : null;
  }
  allUsers(viewer) {
    const rows = this.sql.exec("SELECT " + COLS + " FROM users ORDER BY id").toArray().map((r) => this.userOut(r, viewer));
    rows.push({ id: SYSTEM_ID, username: "metagram", first: "متاگرام", last: "", name: "متاگرام", bio: "" });
    return rows;
  }
  usersOut(rows, viewer) {
    return rows.map((r) => this.userOut(r, viewer));
  }
  count() {
    return this.sql.exec("SELECT COUNT(*) AS c FROM users").toArray()[0].c + 1;
  }

  // ---------------------------------------------------------------- sessions

  auth(token, fg) {
    if (!token) return null;
    const r = this.sql.exec("SELECT rowid AS rid, user_id, last FROM sessions WHERE token = ?", String(token)).toArray()[0];
    if (!r) return null;
    const t = now();
    if (!r.last || t - r.last > 60) this.sql.exec("UPDATE sessions SET last = ? WHERE token = ?", t, String(token));
    this.currentSession = r.rid;
    if (fg !== false && t - (this.touched[r.user_id] || 0) >= 5) {
      this.touched[r.user_id] = t;
      this.sql.exec("UPDATE users SET seen = ? WHERE id = ?", t, r.user_id);
    }
    return r.user_id;
  }
  listSessions(uid) {
    return this.sql.exec("SELECT rowid AS id, device, created, last, ip FROM sessions WHERE user_id = ? ORDER BY COALESCE(last,0) DESC", uid)
      .toArray().map((r) => {
        let d = {};
        try { d = JSON.parse(r.device || "{}"); } catch (e) { /* old rows */ }
        return { id: r.id, current: r.id === this.currentSession, created: r.created || 0, last: r.last || r.created || 0,
          model: d.model || "", platform: d.platform || "", system: d.system || "", app: d.app || "", ip: r.ip || "", country: d.country || "" };
      });
  }

  // ---------------------------------------------------------------- messages

  /** newest message id in a chat the user takes part in (the group counts), used as the update counter */
  lastId(uid) {
    return this.sql.exec(
      "SELECT COALESCE(MAX(id),0) AS m FROM messages WHERE COALESCE(peer,0) = 0 OR user_id = ? OR peer = ?", uid, uid).toArray()[0].m;
  }
  visible(uid, afterId, limit) {
    return this.sql.exec("SELECT " + MSGCOLS + " FROM messages WHERE id > ? AND " + VIS + " ORDER BY id ASC LIMIT ?",
      afterId, uid, uid, uid, limit).toArray();
  }
  convo(uid, peer, before, limit) {
    if (!peer) {
      return this.sql.exec("SELECT " + MSGCOLS + " FROM messages WHERE id < ? AND COALESCE(peer,0) = 0 AND deleted = 0 AND id NOT IN (SELECT mid FROM hidden WHERE user_id = ?) ORDER BY id DESC LIMIT ?",
        before, uid, limit).toArray();
    }
    return this.sql.exec("SELECT " + MSGCOLS + " FROM messages WHERE id < ? AND deleted = 0 AND id NOT IN (SELECT mid FROM hidden WHERE user_id = ?) AND ((user_id = ? AND peer = ?) OR (user_id = ? AND peer = ?)) ORDER BY id DESC LIMIT ?",
      before, uid, uid, peer, peer, uid, limit).toArray();
  }
  lastRead(uid, peer) {
    const r = this.sql.exec("SELECT last FROM reads WHERE user_id = ? AND peer = ?", uid, peer).toArray()[0];
    return r ? r.last : 0;
  }
  dialogs(uid) {
    const out = [];
    const g = this.convo(uid, 0, 2147483647, 1)[0];
    if (g) out.push({ p: 0, m: g, read_in: this.lastRead(uid, 0), read_out: 0, unread: this.unread(uid, 0) });
    const others = this.sql.exec(
      "SELECT CASE WHEN user_id = ? THEN peer ELSE user_id END AS o, MAX(id) AS mid FROM messages WHERE peer <> 0 AND deleted = 0 AND (user_id = ? OR peer = ?) AND id NOT IN (SELECT mid FROM hidden WHERE user_id = ?) GROUP BY o ORDER BY mid DESC",
      uid, uid, uid, uid).toArray();
    for (const o of others) {
      const m = this.sql.exec("SELECT " + MSGCOLS + " FROM messages WHERE id = ?", o.mid).toArray()[0];
      out.push({ p: o.o, m, read_in: this.lastRead(uid, o.o), read_out: o.o === uid ? 0 : this.lastRead(o.o, uid), unread: this.unread(uid, o.o) });
    }
    return out;
  }
  unread(uid, peer) {
    const since = this.lastRead(uid, peer);
    if (!peer) {
      return this.sql.exec("SELECT COUNT(*) AS c FROM messages WHERE COALESCE(peer,0) = 0 AND deleted = 0 AND user_id <> ? AND user_id <> ? AND id > ?", uid, SYSTEM_ID, since).toArray()[0].c;
    }
    if (peer === uid) return 0;
    return this.sql.exec("SELECT COUNT(*) AS c FROM messages WHERE user_id = ? AND peer = ? AND deleted = 0 AND id > ?", peer, uid, since).toArray()[0].c;
  }
  /** short-lived events (typing, read receipts) that are only delivered to people who are connected right now */
  pushEph(e) {
    e.id = ++this.ephId;
    this.eph.push(e);
    if (this.eph.length > 300) this.eph.splice(0, this.eph.length - 300);
    this.wake();
  }
  relEph(uid, cur) {
    return this.eph.filter((e) => e.id > cur && ((e.k === "typing" && ((e.p === 0 && e.u !== uid) || e.p === uid)) || (e.k === "read" && e.p === uid)));
  }
  relEvlog(uid, cur, limit) {
    return this.sql.exec(
      "SELECT e.id AS id, e.kind AS kind, e.mid AS mid FROM evlog e JOIN messages m ON m.id = e.mid WHERE e.id > ? AND (COALESCE(m.peer,0) = 0 OR m.user_id = ? OR m.peer = ?) ORDER BY e.id ASC LIMIT ?",
      cur, uid, uid, limit).toArray();
  }
  maxEv() {
    return this.sql.exec("SELECT COALESCE(MAX(id),0) AS m FROM evlog").toArray()[0].m;
  }
  onlineList(uid) {
    return this.sql.exec("SELECT id, seen FROM users WHERE seen > ? AND id <> ? AND COALESCE(seen_vis,1) <> 0", now() - ONLINE_SECS, uid).toArray();
  }
  wake() {
    for (const w of [...this.waiters]) w();
  }

  // ---------------------------------------------------------------- requests

  async fetch(request) {
    let b;
    try { b = await request.json(); } catch { return json({ ok: false, error: "BAD_JSON" }, 400); }
    const op = b.op;
    try {
      if (op === "code_send") return await this.opCodeSend(b);
      if (op === "code_verify") return await this.opCodeVerify(b, request);
      if (op === "username_check" && !b.token) return json({ ok: true, ...this.checkUsername(b.username, 0) });
      const uid = this.auth(b.token, b.fg !== 0 && b.fg !== false);
      if (!uid) return json({ ok: false, error: "AUTH" }, 401);
      const me = this.userRow(uid);
      if (!me) return json({ ok: false, error: "AUTH" }, 401);
      const base = { ok: true, group: { id: GROUP_ID, title: this.env.GROUP_TITLE || "Public group", count: this.count() } };
      const peerOf = (x) => (Number(x) > 0 ? Number(x) : 0);
      if (op === "state") {
        return json({ ...base, me, last: this.lastId(uid), users: this.allUsers(uid), now: now() });
      }
      if (op === "history") {
        const peer = peerOf(b.peer);
        const before = Number(b.before) > 0 ? Number(b.before) : 2147483647;
        const limit = Math.min(Math.max(Number(b.limit) || 30, 1), 100);
        const rows = this.convo(uid, peer, before, limit);
        return json({ ...base, me, messages: rows, last: this.lastId(uid), users: this.allUsers(uid) });
      }
      if (op === "dialogs") {
        return json({ ...base, me, dialogs: this.dialogs(uid), last: this.lastId(uid), users: this.allUsers(uid) });
      }
      if (op === "send") {
        const text = String(b.text || "").slice(0, 4000);
        if (!text.trim()) return json({ ok: false, error: "EMPTY" }, 400);
        const peer = peerOf(b.peer);
        if (peer && !this.sql.exec("SELECT 1 FROM users WHERE id = ?", peer).toArray().length)
          return json({ ok: false, error: "PEER_INVALID" }, 400);
        const rid = b.rid ? String(b.rid) : null;
        if (rid) {
          const dup = this.sql.exec("SELECT " + MSGCOLS + " FROM messages WHERE user_id = ? AND rid = ?", uid, rid).toArray()[0];
          if (dup) return json({ ...base, me, users: this.allUsers(uid), message: dup });
        }
        let reply = Number(b.reply) > 0 ? Number(b.reply) : null;
        if (reply && !this.sql.exec("SELECT 1 FROM messages WHERE id = ? AND " + VIS, reply, uid, uid, uid).toArray().length) reply = null;
        const r = this.sql.exec(
          "INSERT INTO messages(user_id, text, date, rid, peer, reply) VALUES(?,?,?,?,?,?) RETURNING id", uid, text, now(), rid, peer, reply).toArray()[0];
        this.wake();
        return json({ ...base, me, users: this.allUsers(uid), prev: this.prevId(uid, r.id), message: this.msgOut(r.id) });
      }
      if (op === "edit") {
        const text = String(b.text || "").slice(0, 4000);
        const id = Number(b.id) || 0;
        const m = this.sql.exec("SELECT user_id FROM messages WHERE id = ? AND deleted = 0", id).toArray()[0];
        if (!m || m.user_id !== uid) return json({ ok: false, error: "MESSAGE_ID_INVALID" }, 400);
        if (!text.trim()) return json({ ok: false, error: "MESSAGE_EMPTY" }, 400);
        this.sql.exec("UPDATE messages SET text = ?, edit_date = ? WHERE id = ?", text, now(), id);
        this.sql.exec("INSERT INTO evlog(kind, mid, date) VALUES('edit', ?, ?)", id, now());
        this.wake();
        return json({ ...base, me, users: this.allUsers(uid), message: this.msgOut(id) });
      }
      if (op === "delete") {
        const ids = (Array.isArray(b.ids) ? b.ids : []).map(Number).filter((n) => n > 0).slice(0, 100);
        const done = [];
        for (const id of ids) {
          const m = this.sql.exec("SELECT user_id, peer FROM messages WHERE id = ? AND deleted = 0 AND (COALESCE(peer,0) = 0 OR user_id = ? OR peer = ?)", id, uid, uid).toArray()[0];
          if (!m) continue;
          const mayRevoke = m.user_id === uid || (m.peer && m.peer === uid);
          if (b.revoke && mayRevoke) {
            this.sql.exec("UPDATE messages SET deleted = 1 WHERE id = ?", id);
            this.sql.exec("INSERT INTO evlog(kind, mid, date) VALUES('del', ?, ?)", id, now());
          } else {
            this.sql.exec("INSERT OR IGNORE INTO hidden(user_id, mid) VALUES(?,?)", uid, id);
          }
          done.push(id);
        }
        this.wake();
        return json({ ok: true, deleted: done });
      }
      if (op === "forward") {
        const ids = (Array.isArray(b.ids) ? b.ids : []).map(Number).filter((n) => n > 0).slice(0, 50);
        const rids = Array.isArray(b.rids) ? b.rids.map(String) : [];
        const to = peerOf(b.to_peer);
        if (to && !this.sql.exec("SELECT 1 FROM users WHERE id = ?", to).toArray().length) return json({ ok: false, error: "PEER_INVALID" }, 400);
        const out = [];
        let i = 0;
        for (const id of ids.sort((x, y) => x - y)) {
          const src = this.sql.exec("SELECT text, user_id, fwd_name, fwd_uid FROM messages WHERE id = ? AND " + VIS, id, uid, uid, uid).toArray()[0];
          const rid = rids[i++] || null;
          if (!src) continue;
          let fn = src.fwd_name, fu = src.fwd_uid;
          if (!fn) {
            const o = this.userRow(src.user_id, uid);
            fn = o ? (o.name || o.username) : "متاگرام";
            fu = src.user_id === SYSTEM_ID ? null : src.user_id;
          }
          const r = this.sql.exec(
            "INSERT INTO messages(user_id, text, date, rid, peer, fwd_name, fwd_uid) VALUES(?,?,?,?,?,?,?) RETURNING id", uid, src.text, now(), rid, to, fn, fu).toArray()[0];
          out.push({ ...this.msgOut(r.id), rid });
        }
        this.wake();
        return json({ ...base, me, users: this.allUsers(uid), messages: out, prev: out.length ? this.prevId(uid, out[0].id) : 0 });
      }
      if (op === "get") {
        const ids = (Array.isArray(b.ids) ? b.ids : []).map(Number).filter((n) => n > 0).slice(0, 100);
        const rows = [];
        for (const id of ids) {
          const m = this.sql.exec("SELECT " + MSGCOLS + " FROM messages WHERE id = ? AND " + VIS, id, uid, uid, uid).toArray()[0];
          if (m) rows.push(m);
        }
        return json({ ...base, me, messages: rows, users: this.allUsers(uid) });
      }
      if (op === "typing") {
        this.pushEph({ k: "typing", u: uid, p: peerOf(b.peer) });
        return json({ ok: true });
      }
      if (op === "read") {
        const peer = peerOf(b.peer);
        const max = Math.max(Number(b.max_id) || 0, 0);
        const before = this.lastRead(uid, peer);
        this.sql.exec("INSERT INTO reads(user_id, peer, last) VALUES(?,?,?) ON CONFLICT(user_id, peer) DO UPDATE SET last = MAX(last, excluded.last)", uid, peer, max);
        if (peer && peer !== uid && max > before) this.pushEph({ k: "read", u: uid, p: peer, max });
        return json({ ok: true });
      }
      if (op === "poll") {
        const since = Math.max(Number(b.since) || 0, 0);
        const wait = Math.min(Math.max(Number(b.wait) || 0, 0), 25) * 1000;
        const ev = b.ev == null ? null : Math.max(Number(b.ev) || 0, 0);
        const eph = b.eph == null ? this.ephId : Math.max(Number(b.eph) || 0, 0);
        const haveMsg = () => this.sql.exec("SELECT 1 FROM messages WHERE id > ? AND " + VIS + " LIMIT 1", since, uid, uid, uid).toArray().length > 0;
        const have = () => haveMsg() || (ev != null && this.relEvlog(uid, ev, 1).length > 0) || this.relEph(uid, eph).length > 0;
        if (!have() && wait > 0) {
          await new Promise((resolve) => {
            let done = false;
            const fin = () => { if (done) return; done = true; clearTimeout(t); this.waiters.delete(check); resolve(); };
            const check = () => { if (have()) fin(); };
            const t = setTimeout(fin, wait);
            this.waiters.add(check);
          });
        }
        const rows = this.visible(uid, since, 100);
        const evs = [];
        if (ev != null) {
          for (const e of this.relEvlog(uid, ev, 100)) {
            if (e.kind === "edit") { const m = this.msgOut(e.mid); if (m && !m.deleted) evs.push({ id: e.id, k: "edit", m }); }
            else evs.push({ id: e.id, k: "del", mid: e.mid });
          }
        }
        const ephOut = this.relEph(uid, eph).map((e) => ({ id: e.id, k: e.k, u: e.u, p: e.p, max: e.max || 0 }));
        return json({ ...base, me, messages: rows, last: this.lastId(uid), users: (rows.length || evs.length) ? this.allUsers(uid) : [],
          evs, evmax: this.maxEv(), eph: ephOut, ephmax: this.ephId, online: this.onlineList(uid), now: now() });
      }
      // ---- people
      if (op === "online") {
        const rows = this.sql.exec("SELECT " + COLS + " FROM users WHERE seen > ? AND id <> ? AND COALESCE(online_vis,1) <> 0 ORDER BY seen DESC", now() - ONLINE_SECS, uid).toArray();
        return json({ ok: true, users: this.usersOut(rows, uid) });
      }
      if (op === "find") {
        const q = String(b.q || "").trim().replace(/^@/, "").toLowerCase().slice(0, 100);
        let rows = [];
        if (q.length >= 2) {
          if (q.includes("@")) {
            rows = this.sql.exec("SELECT " + COLS + " FROM users WHERE email = ? AND COALESCE(email_find,1) <> 0 AND id <> ?", q, uid).toArray();
          } else {
            const esc = q.replace(/[\\%_]/g, (c) => "\\" + c);
            rows = this.sql.exec(
              "SELECT " + COLS + " FROM users WHERE id <> ? AND ((username LIKE ? ESCAPE '\\' AND username NOT LIKE '~%') OR LOWER(COALESCE(name, '')) LIKE ? ESCAPE '\\') ORDER BY id LIMIT 20",
              uid, esc + "%", "%" + esc + "%").toArray();
          }
        }
        return json({ ok: true, users: this.usersOut(rows, uid) });
      }
      if (op === "resolve") {
        const q = String(b.username || "").trim().replace(/^@/, "");
        const r = this.sql.exec("SELECT " + COLS + " FROM users WHERE username = ? AND username NOT LIKE '~%'", q).toArray()[0];
        if (!r) return json({ ok: false, error: "USERNAME_NOT_OCCUPIED" }, 404);
        return json({ ok: true, user: this.userOut(r, uid) });
      }
      if (op === "user") {
        const id = Number(b.id) || 0;
        const u = id === SYSTEM_ID ? { id: SYSTEM_ID, username: "metagram", first: "متاگرام", last: "", name: "متاگرام", bio: "" } : this.userRow(id, uid);
        if (!u) return json({ ok: false, error: "USER_ID_INVALID" }, 404);
        return json({ ok: true, user: u });
      }
      // ---- profile
      if (op === "profile_set") {
        const cur = this.sql.exec("SELECT first, last, name, bio FROM users WHERE id = ?", uid).toArray()[0];
        const first = b.first != null ? String(b.first).trim().slice(0, 40) : (cur.first != null ? cur.first : cur.name || "");
        const last = b.last != null ? String(b.last).trim().slice(0, 40) : (cur.last || "");
        const bio = b.bio != null ? String(b.bio).trim().slice(0, 70) : (cur.bio || "");
        if (!first) return json({ ok: false, error: "FIRSTNAME_INVALID" }, 400);
        this.sql.exec("UPDATE users SET first = ?, last = ?, name = ?, bio = ? WHERE id = ?", first, last, (first + " " + last).trim(), bio, uid);
        this.wake();
        return json({ ok: true, me: this.userRow(uid) });
      }
      if (op === "username_check") return json({ ok: true, ...this.checkUsername(b.username, uid) });
      if (op === "username_set") {
        const name = String(b.username || "").trim();
        if (name === "") {
          this.sql.exec("UPDATE users SET username = ? WHERE id = ?", "~" + rnd(5), uid);
          return json({ ok: true, me: this.userRow(uid) });
        }
        const c = this.checkUsername(name, uid);
        if (!c.valid) return json({ ok: false, error: "USERNAME_INVALID" }, 400);
        if (!c.available) return json({ ok: false, error: "USERNAME_OCCUPIED" }, 400);
        this.sql.exec("UPDATE users SET username = ? WHERE id = ?", name, uid);
        return json({ ok: true, me: this.userRow(uid) });
      }
      // ---- change the e-mail address
      if (op === "email_change_send") {
        const email = String(b.email || "").trim().toLowerCase();
        if (!EMAIL_RE.test(email) || email.length > 254) return json({ ok: false, error: "BAD_EMAIL" }, 400);
        if (email === me.email) return json({ ok: false, error: "SAME_EMAIL" }, 400);
        if (this.userByEmail(email)) return json({ ok: false, error: "EMAIL_OCCUPIED" }, 400);
        return await this.opCodeSend({ email, change: true });
      }
      if (op === "email_change_verify") {
        const email = String(b.email || "").trim().toLowerCase();
        const bad = await this.checkCode(email, String(b.code || "").trim());
        if (bad) return bad;
        if (this.userByEmail(email)) return json({ ok: false, error: "EMAIL_OCCUPIED" }, 400);
        this.sql.exec("UPDATE users SET email = ? WHERE id = ?", email, uid);
        this.sql.exec("DELETE FROM codes WHERE email = ?", email);
        return json({ ok: true, me: this.userRow(uid) });
      }
      // ---- privacy: email visibility, find by email, online tab, last seen (0 = nobody, 1 = everybody)
      if (op === "privacy_get") return json({ ok: true, see: me.see, find: me.find, online: me.ov, seen: me.sv });
      if (op === "privacy_set") {
        const v = (x) => (x === 0 ? 0 : x === 1 || x === 2 ? 1 : null);
        const map = { see: "email_see", find: "email_find", online: "online_vis", seen: "seen_vis" };
        for (const k of Object.keys(map)) {
          const val = v(b[k]);
          if (val != null) this.sql.exec("UPDATE users SET " + map[k] + " = ? WHERE id = ?", val, uid);
        }
        const m = this.userRow(uid);
        return json({ ok: true, see: m.see, find: m.find, online: m.ov, seen: m.sv });
      }
      // ---- devices
      if (op === "sessions") return json({ ok: true, sessions: this.listSessions(uid) });
      if (op === "kill") {
        const id = Number(b.id) || 0;
        if (id === this.currentSession) return json({ ok: false, error: "FRESH_RESET_AUTH_REQUIRED" }, 400);
        this.sql.exec("DELETE FROM sessions WHERE rowid = ? AND user_id = ?", id, uid);
        return json({ ok: true });
      }
      if (op === "kill_others") {
        this.sql.exec("DELETE FROM sessions WHERE user_id = ? AND rowid <> ?", uid, this.currentSession);
        return json({ ok: true });
      }
      return json({ ok: false, error: "UNKNOWN_OP" }, 400);
    } catch (e) {
      return json({ ok: false, error: "SERVER", detail: String(e && e.message || e) }, 500);
    }
  }

  msgOut(id) {
    const m = this.sql.exec("SELECT " + MSGCOLS + ", deleted FROM messages WHERE id = ?", id).toArray()[0];
    return m || null;
  }
  prevId(uid, id) {
    return this.sql.exec("SELECT COALESCE(MAX(id),0) AS m FROM messages WHERE id < ? AND (COALESCE(peer,0) = 0 OR user_id = ? OR peer = ?)", id, uid, uid).toArray()[0].m;
  }

  checkUsername(name, uid) {
    name = String(name || "").trim();
    const valid = USERNAME_RE.test(name) && !RESERVED.has(name.toLowerCase());
    if (!valid) return { valid: false, available: false };
    const r = this.sql.exec("SELECT id FROM users WHERE username = ?", name).toArray()[0];
    return { valid: true, available: !r || r.id === uid };
  }

  session(row, request, device) {
    const token = rnd(32);
    const d = { ...(device && typeof device === "object" ? device : {}), country: request ? (request.headers.get("cf-ipcountry") || "") : "" };
    const ip = request ? (request.headers.get("cf-connecting-ip") || "") : "";
    const t = now();
    this.sql.exec("INSERT INTO sessions(token, user_id, device, created, last, ip) VALUES(?,?,?,?,?,?)",
      token, row.id, JSON.stringify(d).slice(0, 400), t, t, ip);
    return json({
      ok: true, token, me: this.userRow(row.id),
      group: { id: GROUP_ID, title: this.env.GROUP_TITLE || "Public group", count: this.count() },
      last: this.lastId(row.id), users: this.allUsers(row.id), now: t,
    });
  }

  userByEmail(email) {
    return this.sql.exec("SELECT id FROM users WHERE email = ?", email).toArray()[0];
  }

  async opCodeSend(b) {
    const email = String(b.email || "").trim().toLowerCase();
    if (!EMAIL_RE.test(email) || email.length > 254) return json({ ok: false, error: "BAD_EMAIL" }, 400);
    const exists = !!this.userByEmail(email);
    if (!exists && !b.change && this.count() - 1 >= Number(this.env.MAX_USERS || 50)) return json({ ok: false, error: "FULL" }, 403);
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

  /** null when the code is right, otherwise the error response */
  async checkCode(email, code) {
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
    return null;
  }

  async opCodeVerify(b, request) {
    const email = String(b.email || "").trim().toLowerCase();
    const code = String(b.code || "").trim();
    const bad = await this.checkCode(email, code);
    if (bad) return bad;
    let user = this.userByEmail(email);
    if (!user) {
      const first = String(b.first_name || "").trim().slice(0, 40);
      const last = String(b.last_name || "").trim().slice(0, 40);
      if (!first) return json({ ok: true, need_signup: true }); // code stays valid for the next call
      const uname = String(b.username || "").trim();
      const chk = this.checkUsername(uname, 0);
      if (!chk.valid) return json({ ok: false, error: "USERNAME_INVALID" }, 400);
      if (!chk.available) return json({ ok: false, error: "USERNAME_OCCUPIED" }, 400);
      if (this.count() - 1 >= Number(this.env.MAX_USERS || 50)) return json({ ok: false, error: "FULL" }, 403);
      this.sql.exec("INSERT INTO users(username, salt, hash, created, email, name, first, last) VALUES(?,?,?,?,?,?,?,?)",
        uname, "", "", Math.floor(Date.now() / 1000), email, (first + " " + last).trim(), first, last);
      user = this.userByEmail(email);
    }
    this.sql.exec("DELETE FROM codes WHERE email = ?", email);
    return this.session(user, request, b.device);
  }
}
