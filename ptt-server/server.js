// Server relay PTT Keluarga untuk Raka Hub.
// Meneruskan suara dari satu anggota ke anggota lain di keluarga yang sama.
// Tidak ada suara yang disimpan.
//
// PRIVASI: tiap keluarga punya KODE UNDANGAN unik, mis. K7QM-4XRP-9TBW.
//   - 6 karakter pertama = ID keluarga acak, 6 karakter terakhir = tanda tangan HMAC dari PTT_SECRET.
//   - Tanpa PTT_SECRET, kode tidak bisa dipalsukan; menebak kode yang sah ±1 banding 900 juta,
//     dan tiap alamat IP dibatasi 10 percobaan salah per 10 menit.
//   - Kode tidak disimpan di disk, jadi tetap berlaku walau server restart (cocok untuk hosting gratis).
//
// Variabel lingkungan:
//   PTT_SECRET  WAJIB, rahasia acak panjang (min. 16 karakter). Jangan diganti: semua kode jadi tidak berlaku.
//   CREATE_KEY  opsional. Jika diisi, membuat keluarga baru perlu kunci ini (agar orang lain tidak memakai server Anda).
//   REVOKED     opsional. Daftar kode yang dicabut, dipisah koma.
//   PORT        port (bawaan 8080; Render/Railway mengisinya sendiri)
//   RENDER_API_KEY  opsional. API key Render agar widget menampilkan pemakaian bandwidth resmi bulan ini.
//                   Tanpa ini server memakai perkiraan hitungannya sendiri (mulai dari 0 saat restart).
//   BW_LIMIT_GB     opsional. Batas bandwidth bulanan yang ditampilkan (bawaan 5 di Render).
//                   Di server sendiri (Synology dsb.) biarkan kosong: info pemakaian tidak dikirim.
//
// HTTP:
//   POST /family  body {"key":"..."}  -> {"code":"XXXX-XXXX-XXXX"}
// WebSocket (wss://host/?code=KODE&name=NAMA):
//   teks  {"t":"start"} / {"t":"end"}  minta / lepas giliran bicara
//         {"t":"loc","lat":..,"lon":..,"acc":meter}  posisi pengirim (opsional, saat bicara)
//   biner potongan suara (diteruskan hanya dari pemegang giliran)
//   server -> {"t":"members","names":[..]}, {"t":"talk","name":..}, {"t":"idle"},
//             {"t":"granted"}, {"t":"busy","name":..},
//             {"t":"usage","used":byte,"limit":byte,"src":"render"|"est","reset":ms},
//             {"t":"loc","name":..,"lat":..,"lon":..,"acc":..,"ts":ms}  posisi terakhir anggota lain
//   tutup: 4004 kode tidak valid, 4003 kode dicabut, 4029 terlalu banyak percobaan

const http = require("http");
const fs = require("fs");
const path = require("path");
const crypto = require("crypto");
const { WebSocketServer } = require("ws");

const PORT = Number(process.env.PORT) || 8080;
const SECRET = process.env.PTT_SECRET || "";
const CREATE_KEY = process.env.CREATE_KEY || "";
const ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ"; // tanpa 0/O, 1/I/L agar tidak tertukar
const ID_LEN = 6;
const MAC_LEN = 6;
const MAX_TALK_MS = 60_000;
const MAX_FRAME = 4096;

// ---------- Pemakaian bandwidth (untuk widget) ----------
// Render memberi kuota bandwidth keluar per bulan kalender. Widget menampilkan pemakaiannya.
const RENDER_API_KEY = process.env.RENDER_API_KEY || "";
const RENDER_SERVICE_ID = process.env.RENDER_SERVICE_ID || ""; // diisi otomatis oleh Render
const BW_LIMIT = (Number(process.env.BW_LIMIT_GB) || (process.env.RENDER ? 5 : 0)) * 1e9;
const OVERHEAD = 66; // perkiraan header TCP/IP + TLS + WebSocket per pesan

function monthStart(d = new Date()) { return Date.UTC(d.getUTCFullYear(), d.getUTCMonth(), 1); }
function nextMonthStart(d = new Date()) { return Date.UTC(d.getUTCFullYear(), d.getUTCMonth() + 1, 1); }

let estMonth = monthStart();
let estBytes = 0;
let official = null; // { bytes, month }
function count(n) {
  const m = monthStart();
  if (m !== estMonth) { estMonth = m; estBytes = 0; }
  estBytes += n + OVERHEAD;
}

function usageMsg() {
  const m = monthStart();
  const off = official && official.month === m ? official.bytes : null;
  return { t: "usage", used: Math.round(off ?? estBytes), limit: BW_LIMIT, src: off != null ? "render" : "est", reset: nextMonthStart() };
}

const UNIT = { b: 1, byte: 1, bytes: 1, kb: 1e3, mb: 1e6, gb: 1e9 };
/** Menjumlah semua titik {value} pada jawaban API metrik Render (satuan dari field unit, bawaan MB). */
function sumBandwidth(node, unit = "mb") {
  if (Array.isArray(node)) return node.reduce((t, x) => t + sumBandwidth(x, unit), 0);
  if (!node || typeof node !== "object") return 0;
  const u = typeof node.unit === "string" ? node.unit.toLowerCase() : unit;
  if (typeof node.value === "number" && ("timestamp" in node || "time" in node)) return node.value * (UNIT[u] || 1e6);
  let t = 0;
  for (const k of Object.keys(node)) if (k !== "labels" && typeof node[k] === "object") t += sumBandwidth(node[k], u);
  return t;
}

async function fetchRenderUsage() {
  if (!RENDER_API_KEY || !RENDER_SERVICE_ID || typeof fetch !== "function") return;
  const start = monthStart();
  const end = Date.now();
  const formats = [[Math.floor(start / 1000), Math.floor(end / 1000)], [new Date(start).toISOString(), new Date(end).toISOString()]];
  for (const [a, b] of formats) {
    const url = "https://api.render.com/v1/metrics/bandwidth?resource=" + encodeURIComponent(RENDER_SERVICE_ID) +
      "&startTime=" + encodeURIComponent(a) + "&endTime=" + encodeURIComponent(b);
    try {
      const r = await fetch(url, { headers: { authorization: "Bearer " + RENDER_API_KEY, accept: "application/json" }, signal: AbortSignal.timeout(15_000) });
      if (!r.ok) { console.warn("bandwidth Render: HTTP " + r.status); continue; }
      const bytes = sumBandwidth(await r.json());
      official = { bytes, month: start };
      return;
    } catch (e) {
      console.warn("bandwidth Render gagal:", e.message);
    }
  }
}

if (SECRET.length < 16) {
  console.error("PTT_SECRET wajib diisi (minimal 16 karakter acak). Contoh membuat: openssl rand -hex 24");
  process.exit(1);
}

// ---------- Kode undangan ----------

function normalize(code) {
  return String(code || "").toUpperCase().replace(/[^0-9A-Z]/g, "");
}

function mac(id) {
  const h = crypto.createHmac("sha256", SECRET).update("raka-family:" + id).digest();
  let out = "";
  for (let i = 0; i < MAC_LEN; i++) out += ALPHABET[h[i] % ALPHABET.length];
  return out;
}

function pretty(c) {
  return c.match(/.{1,4}/g).join("-");
}

function newCode() {
  let id = "";
  for (let i = 0; i < ID_LEN; i++) id += ALPHABET[crypto.randomInt(ALPHABET.length)];
  return pretty(id + mac(id));
}

const revoked = new Set((process.env.REVOKED || "").split(",").map(normalize).filter(Boolean));

/** Mengembalikan ID keluarga jika kode sah, "revoked" jika dicabut, atau null. */
function verify(code) {
  const c = normalize(code);
  if (c.length !== ID_LEN + MAC_LEN || [...c].some((ch) => !ALPHABET.includes(ch))) return null;
  const id = c.slice(0, ID_LEN);
  const a = Buffer.from(c.slice(ID_LEN));
  const b = Buffer.from(mac(id));
  if (!crypto.timingSafeEqual(a, b)) return null;
  if (revoked.has(c)) return "revoked";
  return id;
}

// ---------- Batas percobaan per IP ----------

const buckets = new Map(); // key -> {n, until}
function limited(key, max, windowMs) {
  const now = Date.now();
  let b = buckets.get(key);
  if (!b || b.until < now) buckets.set(key, (b = { n: 0, until: now + windowMs }));
  return b.n >= max ? true : (b.n++, false);
}
function isBlocked(key, max) {
  const b = buckets.get(key);
  return !!b && b.until > Date.now() && b.n >= max;
}
setInterval(() => {
  const now = Date.now();
  for (const [k, b] of buckets) if (b.until < now) buckets.delete(k);
}, 60_000);

function clientIp(req) {
  const fwd = String(req.headers["x-forwarded-for"] || "").split(",")[0].trim();
  return fwd || req.socket.remoteAddress || "?";
}

// ---------- HTTP ----------

function json(res, status, obj) {
  res.writeHead(status, { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" });
  res.end(JSON.stringify(obj));
}

const server = http.createServer((req, res) => {
  if (req.method === "POST" && req.url.split("?")[0] === "/family") {
    let body = "";
    req.on("data", (d) => {
      body += d;
      if (body.length > 1024) req.destroy();
    });
    req.on("end", () => {
      const ip = clientIp(req);
      if (limited("create:" + ip, 20, 3_600_000)) return json(res, 429, { error: "Terlalu sering membuat keluarga, coba lagi nanti" });
      let key = "";
      try { key = String(JSON.parse(body || "{}").key || ""); } catch { /* kosong */ }
      if (CREATE_KEY && key !== CREATE_KEY) return json(res, 403, { error: "Kunci pembuat salah" });
      json(res, 200, { code: newCode() });
    });
    return;
  }
  if (req.method === "GET" || req.method === "HEAD") {
    const p = req.url.split("?")[0];
    const f = STATIC[p];
    // Pemeriksa kesehatan Render juga memanggil "/": jawab teks pendek, halaman hanya untuk browser
    const browser = String(req.headers.accept || "").includes("text/html");
    if (f && (p !== "/" || browser)) return serveStatic(req, res, f);
    if (p === "/" || p === "/health") {
      res.writeHead(200, { "content-type": "text/plain; charset=utf-8" });
      return res.end("Raka Hub PTT relay ok\n");
    }
  }
  res.writeHead(404, { "content-type": "text/plain; charset=utf-8" });
  res.end("Tidak ditemukan\n");
});

// ---------- Versi web (untuk iPhone / laptop) ----------
// Halaman PTT web disajikan dari folder public/, satu alamat dengan relay (https + wss).
const PUBLIC = path.join(__dirname, "public");
const STATIC = {
  "/": ["index.html", "text/html; charset=utf-8"],
  "/index.html": ["index.html", "text/html; charset=utf-8"],
  "/manifest.webmanifest": ["manifest.webmanifest", "application/manifest+json"],
  "/icon.png": ["icon.png", "image/png"],
};
const CSP = "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; " +
  "connect-src 'self' wss: ws:; media-src 'self' blob:; base-uri 'none'; form-action 'none'; frame-ancestors 'none'";
const fileCache = new Map();
function serveStatic(req, res, [file, type]) {
  const send = (buf) => {
    res.writeHead(200, {
      "content-type": type,
      "cache-control": file.endsWith(".png") ? "public, max-age=86400" : "no-cache",
      "content-security-policy": CSP,
      "x-content-type-options": "nosniff",
      "referrer-policy": "no-referrer",
      "permissions-policy": "microphone=(self), geolocation=(), camera=()",
    });
    if (req.method === "HEAD") return res.end();
    count(buf.length);
    res.end(buf);
  };
  const cached = fileCache.get(file);
  if (cached) return send(cached);
  fs.readFile(path.join(PUBLIC, file), (err, buf) => {
    if (err) { res.writeHead(404); return res.end(); }
    fileCache.set(file, buf);
    send(buf);
  });
}

// ---------- WebSocket ----------

const wss = new WebSocketServer({ server, maxPayload: MAX_FRAME });
const rooms = new Map(); // id -> { clients:Set, floor, floorTimer }

function clean(s, max) {
  return String(s || "").replace(/[\u0000-\u001f]/g, "").trim().slice(0, max);
}
function send(ws, obj) {
  if (ws.readyState !== ws.OPEN) return;
  const msg = JSON.stringify(obj);
  count(msg.length);
  ws.send(msg);
}
function broadcast(room, obj, except) {
  const msg = JSON.stringify(obj);
  for (const c of room.clients) if (c !== except && c.readyState === c.OPEN) { count(msg.length); c.send(msg); }
}
function members(room) {
  broadcast(room, { t: "members", names: [...room.clients].map((c) => c.pttName) });
}
function releaseFloor(room) {
  clearTimeout(room.floorTimer);
  room.floor = null;
  broadcast(room, { t: "idle" });
}

wss.on("connection", (ws, req) => {
  const ip = clientIp(req);
  if (isBlocked("join:" + ip, 10)) return ws.close(4029, "terlalu banyak percobaan, tunggu 10 menit");
  const q = new URL(req.url, "http://x").searchParams;
  const id = verify(q.get("code"));
  if (id === null) {
    limited("join:" + ip, 10, 600_000);
    return ws.close(4004, "kode undangan tidak valid");
  }
  if (id === "revoked") return ws.close(4003, "kode undangan sudah dicabut");

  ws.pttName = clean(q.get("name"), 24) || "Tanpa nama";
  ws.isAlive = true;
  ws.on("pong", () => (ws.isAlive = true));

  let room = rooms.get(id);
  if (!room) rooms.set(id, (room = { clients: new Set(), floor: null, floorTimer: null }));
  room.clients.add(ws);
  members(room);
  if (room.floor) send(ws, { t: "talk", name: room.floor.pttName });
  if (BW_LIMIT > 0) send(ws, usageMsg());
  for (const c of room.clients) if (c !== ws && c.loc) send(ws, { t: "loc", name: c.pttName, ...c.loc });

  ws.on("message", (data, isBinary) => {
    if (isBinary) {
      if (room.floor !== ws) return;
      for (const c of room.clients) if (c !== ws && c.readyState === c.OPEN) { count(data.length); c.send(data, { binary: true }); }
      return;
    }
    let m;
    try { m = JSON.parse(data.toString()); } catch { return; }
    if (m.t === "start") {
      if (room.floor && room.floor !== ws) return send(ws, { t: "busy", name: room.floor.pttName });
      room.floor = ws;
      clearTimeout(room.floorTimer);
      room.floorTimer = setTimeout(() => room.floor === ws && releaseFloor(room), MAX_TALK_MS);
      send(ws, { t: "granted" });
      broadcast(room, { t: "talk", name: ws.pttName }, ws);
    } else if (m.t === "end") {
      if (room.floor === ws) releaseFloor(room);
    } else if (m.t === "loc") {
      const lat = Number(m.lat), lon = Number(m.lon), acc = Math.round(Number(m.acc) || 0);
      if (!Number.isFinite(lat) || !Number.isFinite(lon) || Math.abs(lat) > 90 || Math.abs(lon) > 180) return;
      const now = Date.now();
      if (ws.loc && now - ws.loc.ts < 2000) return; // paling sering tiap 2 detik
      ws.loc = { lat: Math.round(lat * 1e6) / 1e6, lon: Math.round(lon * 1e6) / 1e6, acc: Math.min(Math.max(acc, 0), 100000), ts: now };
      broadcast(room, { t: "loc", name: ws.pttName, ...ws.loc }, ws);
    }
  });

  ws.on("close", () => {
    room.clients.delete(ws);
    if (room.floor === ws) releaseFloor(room);
    if (room.clients.size === 0) { clearTimeout(room.floorTimer); rooms.delete(id); }
    else members(room);
  });
});

setInterval(() => {
  for (const ws of wss.clients) {
    if (!ws.isAlive) { ws.terminate(); continue; }
    ws.isAlive = false;
    count(2);
    ws.ping();
  }
}, 50_000); // hemat baterai klien: jarang membangunkan radio HP

// Perbarui angka pemakaian tiap jam dan kirim ke semua HP yang tersambung (pesan kecil, ±100 byte).
async function pushUsage() {
  if (BW_LIMIT <= 0) return;
  await fetchRenderUsage();
  const msg = usageMsg();
  for (const ws of wss.clients) send(ws, msg);
}

module.exports = { newCode, verify, normalize, sumBandwidth };

if (require.main === module) {
  server.listen(PORT, () =>
    console.log(`Raka Hub PTT relay di port ${PORT}${CREATE_KEY ? " (buat keluarga perlu CREATE_KEY)" : ""}`)
  );
  if (BW_LIMIT > 0) {
    setTimeout(pushUsage, 10_000);
    setInterval(pushUsage, 3_600_000);
  }
}
