// Party röle sunucusu: oda kodu başına birkaç istemci, mesajları odadaki diğerlerine iletir.
// Hiçbir şey kalıcı saklanmaz. Saat eşitleme için ping/pong (sunucu saati).
import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import { WebSocketServer } from "ws";

const PORT = Number(process.env.PORT || 8790);
const MAX_ROOMS = 2000;
const MAX_PER_ROOM = 10; // kişi başına uygulama + tarayıcıdaki YouTube sayfası
const ROOM_RE = /^[A-Z0-9]{4,8}$/;
const YT_ID_RE = /^[A-Za-z0-9_-]{11}$/;
const YT_OEMBED = process.env.YT_OEMBED !== "0";
const MAX_POS_MS = 48 * 3600 * 1000;

/**
 * Oda: istemciler + (varsa) ortak YouTube videosu.
 * yt: { videoId, title, playing, t (ms), at (sunucu saati ms; t bu andaki konum), owner (kişi kimliği), ownerName }
 * Bir kişinin uygulaması "ID", tarayıcı sayfası "ID:w" kimliğiyle bağlanır; kişi kimliği ":"den önceki kısım.
 * @type {Map<string, {clients: Map<string, any>, host: string|null, yt: any}>}
 */
const rooms = new Map();

// İndirme sayfası: public/ altındaki birkaç dosya (index.html, simgeler, Party.apk, version.json)
const PUBLIC_DIR = process.env.PUBLIC_DIR || path.join(path.dirname(new URL(import.meta.url).pathname.replace(/^\/(\w:)/, "$1")), "public");
const STATIC = {
  "/": ["index.html", "text/html; charset=utf-8", "no-cache"],
  "/icon.png": ["icon.png", "image/png", "public, max-age=3600"],
  "/icon-192.png": ["icon-192.png", "image/png", "public, max-age=3600"],
  "/favicon.png": ["favicon.png", "image/png", "public, max-age=3600"],
  "/version.json": ["version.json", "application/json", "no-cache"],
  "/Party.apk": ["Party.apk", "application/vnd.android.package-archive", "no-cache"],
  // Test sürümü (indirme sayfasında görünmez; bağlantıyla verilir). Yoksa 404.
  "/test/Party.apk": ["Party-test.apk", "application/vnd.android.package-archive", "no-cache"],
  "/.well-known/assetlinks.json": [".well-known/assetlinks.json", "application/json", "public, max-age=3600"],
};

// Davet bağlantısı: /j/KOD → uygulama yüklüyse Android doğrudan uygulamayı açar (App Links);
// tarayıcıya düşerse bu sayfa "Party'de aç" ve indirme seçeneği sunar.
function serveJoin(req, res) {
  const m = /^\/j\/([A-Za-z0-9]{4,8})\/?$/.exec((req.url || "").split("?")[0]);
  if (!m) return false;
  let html;
  try { html = fs.readFileSync(path.join(PUBLIC_DIR, "join.html"), "utf8"); } catch { return false; }
  const code = m[1].toUpperCase(); // yalnızca harf/rakam: HTML'e güvenle girer
  res.writeHead(200, { "content-type": "text/html; charset=utf-8", "cache-control": "no-cache",
                       "x-content-type-options": "nosniff" });
  res.end(html.replaceAll("{{CODE}}", code));
  return true;
}

function serveStatic(req, res) {
  const url = (req.url || "/").split("?")[0];
  const entry = STATIC[url];
  if (!entry || (req.method !== "GET" && req.method !== "HEAD")) return false;
  const file = path.join(PUBLIC_DIR, entry[0]);
  let st;
  try { st = fs.statSync(file); } catch { return false; }
  const headers = { "content-type": entry[1], "content-length": st.size, "cache-control": entry[2],
                    "x-content-type-options": "nosniff" };
  if (url === "/Party.apk" || url === "/test/Party.apk") {
    const test = url !== "/Party.apk";
    let v = "";
    try { const j = JSON.parse(fs.readFileSync(path.join(PUBLIC_DIR, "version.json"), "utf8")); v = (test ? j.test : j.version) || ""; } catch {}
    headers["content-disposition"] = `attachment; filename="Party${v ? "-" + v : ""}${test ? "-test" : ""}.apk"`;
  }
  res.writeHead(200, headers);
  if (req.method === "HEAD") { res.end(); return true; }
  fs.createReadStream(file).pipe(res);
  return true;
}

// YouTube ortak izleme sayfası: /w/KOD → Chrome'da açılır (YouTube oturumu, Premium orada geçerli)
function serveWatch(req, res) {
  const m = /^\/w\/([A-Za-z0-9]{4,8})\/?$/.exec((req.url || "").split("?")[0]);
  if (!m) return false;
  let html;
  try { html = fs.readFileSync(path.join(PUBLIC_DIR, "watch.html"), "utf8"); } catch { return false; }
  const code = m[1].toUpperCase();
  res.writeHead(200, { "content-type": "text/html; charset=utf-8", "cache-control": "no-cache",
                       "x-content-type-options": "nosniff", "referrer-policy": "strict-origin-when-cross-origin" });
  res.end(html.replaceAll("{{CODE}}", code));
  return true;
}

const server = http.createServer((req, res) => {
  if (serveStatic(req, res) || serveJoin(req, res) || serveWatch(req, res)) return;
  if (req.url === "/health") {
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({ ok: true, rooms: rooms.size }));
    return;
  }
  res.writeHead(404); res.end();
});

// ses: 20 ms Opus paketleri (~60-120 bayt); saniyede 50 normal, pay bırakıldı
const VOICE_MAX = 1500;
const VOICE_PER_SEC = 120;

const wss = new WebSocketServer({ server, path: "/ws", maxPayload: 16 * 1024 });

function send(ws, obj) {
  if (ws.readyState === 1) ws.send(JSON.stringify(obj));
}

function broadcast(room, obj, exceptId) {
  for (const [id, c] of room.clients) if (id !== exceptId) send(c.ws, obj);
}

function peerList(room) {
  return [...room.clients.values()].map((c) => ({ id: c.id, name: c.name, kind: c.kind }));
}

const person = (id) => String(id || "").split(":")[0];

/** Odadaki videonun şu anki görünümü (istemci konumu t + (şimdi - at) ile hesaplar). */
function ytView(room) {
  const y = room.yt;
  if (!y) return null;
  return { videoId: y.videoId, title: y.title, playing: y.playing, t: y.t, at: y.at, owner: y.owner, ownerName: y.ownerName };
}

function ytPos(y, now) {
  return Math.min(MAX_POS_MS, y.playing ? y.t + Math.max(0, now - y.at) : y.t);
}

async function ytTitle(videoId) {
  if (!YT_OEMBED) return "";
  try {
    const r = await fetch(`https://www.youtube.com/oembed?format=json&url=${encodeURIComponent("https://www.youtube.com/watch?v=" + videoId)}`,
                          { signal: AbortSignal.timeout(2500) });
    if (!r.ok) return "";
    const j = await r.json();
    return String(j.title || "").replace(/[\u0000-\u001f]/g, " ").trim().slice(0, 120);
  } catch { return ""; }
}

function broadcastYt(room, type, extra = {}) {
  broadcast(room, { type, yt: ytView(room), st: Date.now(), ...extra });
}

/** Kontrol sahibinin hiçbir bağlantısı kalmadıysa kontrol odanın yöneticisine geçer. */
function fixOwner(room) {
  const y = room.yt;
  if (!y) return false;
  const alive = [...room.clients.values()];
  if (alive.some((c) => person(c.id) === y.owner)) return false;
  const now = Date.now();
  y.t = ytPos(y, now); y.at = now;
  const next = room.clients.get(room.host) || alive[0];
  y.owner = person(next.id); y.ownerName = next.name;
  return true;
}

async function onYt(room, client, m) {
  const now = Date.now();
  const me = person(client.id);
  if (m.type === "yt_open") {
    const videoId = String(m.videoId || "");
    if (!YT_ID_RE.test(videoId)) { send(client.ws, { type: "error", reason: "bad_video" }); return; }
    room.yt = { videoId, title: "", playing: false, t: 0, at: now, owner: me, ownerName: client.name };
    const title = await ytTitle(videoId);
    if (room.yt && room.yt.videoId === videoId && rooms.get(client.room) === room) room.yt.title = title;
    if (!room.yt || room.yt.videoId !== videoId) return;
    broadcastYt(room, "yt_open", { from: client.id, name: client.name });
    return;
  }
  const y = room.yt;
  if (!y) return;
  if (m.type === "yt_state") {
    if (me !== y.owner) { send(client.ws, { type: "yt_state", yt: ytView(room), st: now }); return; } // kontrol başkasında: geri sar
    if (typeof m.videoId === "string" && m.videoId !== y.videoId) return; // eski videodan kalan olay
    const playing = !!m.playing;
    let t = Number(m.t);
    if (!Number.isFinite(t)) return;
    const sentAt = Number(m.sentAt);
    if (playing && Number.isFinite(sentAt)) t += Math.min(5000, Math.max(0, now - sentAt)); // yoldaki süre
    y.playing = playing; y.t = Math.min(MAX_POS_MS, Math.max(0, t)); y.at = now;
    broadcast(room, { type: "yt_state", yt: ytView(room), st: now, from: client.id, name: client.name, hb: !!m.hb }, client.id);
    return;
  }
  if (m.type === "yt_owner") {
    if (me !== y.owner) return;
    const to = person(m.to);
    const target = [...room.clients.values()].find((c) => person(c.id) === to);
    if (!target || to === me) return;
    y.t = ytPos(y, now); y.at = now;
    y.owner = to; y.ownerName = target.name;
    broadcastYt(room, "yt_state", { from: client.id, name: client.name, ownerChanged: true });
    return;
  }
  if (m.type === "yt_close") {
    if (me !== y.owner) return;
    room.yt = null;
    broadcast(room, { type: "yt_close", from: client.id, name: client.name, st: now });
  }
}

function leave(client) {
  const room = client.room && rooms.get(client.room);
  if (!room) return;
  if (room.clients.get(client.id) !== client) return; // aynı kimlikle yeniden bağlanmış
  room.clients.delete(client.id);
  if (room.clients.size === 0) { rooms.delete(client.room); return; }
  if (room.host === client.id) room.host = room.clients.keys().next().value;
  broadcast(room, { type: "peer_leave", id: client.id, name: client.name, host: room.host, peers: peerList(room) });
  if (fixOwner(room)) broadcastYt(room, "yt_state", { ownerChanged: true });
}

wss.on("connection", (ws) => {
  const client = { ws, id: null, name: "?", room: null, kind: "app" };
  ws._partyAlive = true;
  ws.on("pong", () => { ws._partyAlive = true; });

  ws.on("message", (data, isBinary) => {
    // Ses çerçevesi (Opus): odadaki diğerlerine, başına gönderen kimliği eklenerek. JSON ayrıştırılmaz.
    if (isBinary) {
      const room = client.room && rooms.get(client.room);
      if (!room || data.length === 0 || data.length > VOICE_MAX) return;
      const sec = Math.floor(Date.now() / 1000);
      if (client.vSec !== sec) { client.vSec = sec; client.vCount = 0; }
      if (++client.vCount > VOICE_PER_SEC) return;
      const id = Buffer.from(client.id, "utf8");
      const out = Buffer.concat([Buffer.from([id.length]), id, data]);
      for (const [cid, c] of room.clients) if (cid !== client.id && c.ws.readyState === 1) c.ws.send(out, { binary: true });
      return;
    }
    let m;
    try { m = JSON.parse(data.toString()); } catch { return; }
    if (!m || typeof m.type !== "string") return;
    const now = Date.now();

    if (m.type === "ping") { send(ws, { type: "pong", c: m.c, s: now }); return; }

    if (m.type === "hello") {
      const code = String(m.room || "").toUpperCase();
      const id = String(m.clientId || "").slice(0, 40);
      if (!ROOM_RE.test(code) || !id) { send(ws, { type: "error", reason: "bad_hello" }); return; }
      let room = rooms.get(code);
      if (!room) {
        if (rooms.size >= MAX_ROOMS) { send(ws, { type: "error", reason: "busy" }); return; }
        room = { clients: new Map(), host: null, yt: null };
        rooms.set(code, room);
      }
      const old = room.clients.get(id);
      if (!old && room.clients.size >= MAX_PER_ROOM) { send(ws, { type: "error", reason: "room_full" }); return; }
      if (client.room) leave(client);
      client.id = id;
      client.name = String(m.name || "?").trim().slice(0, 24) || "?";
      client.kind = m.kind === "web" ? "web" : "app";
      client.room = code;
      room.clients.set(id, client);
      if (old && old.ws !== ws) { old.room = null; try { old.ws.close(4000, "replaced"); } catch {} }
      if (!room.host || !room.clients.has(room.host)) room.host = id;
      send(ws, { type: "joined", room: code, you: id, host: room.host, peers: peerList(room), s: now, yt: ytView(room) });
      if (!old) broadcast(room, { type: "peer_join", id, name: client.name, host: room.host, peers: peerList(room) }, id);
      return;
    }

    // Geri kalan her şey (wt_*, chat, ep): odadaki diğerlerine aynen, gönderen + sunucu zamanıyla
    const room = client.room && rooms.get(client.room);
    if (!room) return;
    if (/^yt_(open|state|owner|close)$/.test(m.type)) { onYt(room, client, m).catch(() => {}); return; }
    if (!/^(wt_[a-z]+|chat|ep|voice)$/.test(m.type)) return;
    m.from = client.id;
    m.name = client.name;
    m.st = now;
    broadcast(room, m, client.id);
  });

  ws.on("close", () => leave(client));
  ws.on("error", () => {});
});

// Ölü bağlantıları temizle
setInterval(() => {
  for (const ws of wss.clients) {
    if (ws._partyAlive === false) { ws.terminate(); continue; }
    ws._partyAlive = false;
    ws.ping();
  }
}, 25_000);

server.listen(PORT, () => console.log(`party relay :${PORT}`));
for (const sig of ["SIGTERM", "SIGINT"]) process.on(sig, () => { wss.close(); server.close(() => process.exit(0)); setTimeout(() => process.exit(0), 2000); });
