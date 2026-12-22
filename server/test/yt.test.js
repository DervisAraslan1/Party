// Röle + YouTube ortak izleme: gerçek sunucuyu boş bir portta başlatıp WebSocket istemcileriyle dener.
import { test, before, after } from "node:test";
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import net from "node:net";
import path from "node:path";
import { fileURLToPath } from "node:url";
import WebSocket from "ws";

const dir = path.dirname(fileURLToPath(import.meta.url));
let proc, port;

function freePort() {
  return new Promise((res) => { const s = net.createServer().listen(0, () => { const p = s.address().port; s.close(() => res(p)); }); });
}

before(async () => {
  port = await freePort();
  proc = spawn(process.execPath, [path.join(dir, "..", "main.js")], { env: { ...process.env, PORT: String(port), YT_OEMBED: "0" }, stdio: "pipe" });
  await new Promise((res, rej) => {
    proc.stdout.on("data", (d) => { if (String(d).includes("party relay")) res(); });
    proc.on("exit", (c) => rej(new Error("sunucu kapandı " + c)));
  });
});
after(() => proc.kill());

let n = 0;
/** Bağlanır, hello yollar; gelen mesajları sıraya alır. */
async function join(room, clientId, name, kind) {
  const ws = new WebSocket(`ws://127.0.0.1:${port}/ws`);
  const queue = [], waiters = [];
  ws.on("message", (d) => {
    const m = JSON.parse(d);
    const i = waiters.findIndex((w) => w.pred(m));
    if (i >= 0) waiters.splice(i, 1)[0].res(m); else queue.push(m);
  });
  await new Promise((r) => ws.on("open", r));
  const c = {
    ws,
    send: (o) => ws.send(JSON.stringify(o)),
    next: (type, pred = () => true, ms = 2000) => {
      const f = (m) => m.type === type && pred(m);
      const i = queue.findIndex(f);
      if (i >= 0) return Promise.resolve(queue.splice(i, 1)[0]);
      return new Promise((res, rej) => {
        const w = { pred: f, res };
        waiters.push(w);
        setTimeout(() => { const k = waiters.indexOf(w); if (k >= 0) { waiters.splice(k, 1); rej(new Error("beklenen gelmedi: " + type)); } }, ms);
      });
    },
    none: async (type, ms = 300) => { await new Promise((r) => setTimeout(r, ms)); assert.equal(queue.filter((m) => m.type === type).length, 0, type + " gelmemeliydi"); },
    close: () => ws.close(),
  };
  c.send({ type: "hello", room, clientId, name, kind });
  c.joined = await c.next("joined");
  return c;
}
const room = () => "YT" + String(++n).padStart(4, "0");

test("yt_open herkese gider, geç katılan joined içinde durumu alır", async () => {
  const r = room();
  const aApp = await join(r, "aaa", "Derviş");
  const bApp = await join(r, "bbb", "Elif");
  assert.equal(aApp.joined.yt, null);
  aApp.send({ type: "yt_open", videoId: "dQw4w9WgXcQ" });
  const [x, y] = await Promise.all([aApp.next("yt_open"), bApp.next("yt_open")]);
  assert.equal(x.yt.videoId, "dQw4w9WgXcQ");
  assert.equal(y.yt.owner, "aaa");
  assert.equal(y.yt.ownerName, "Derviş");
  assert.equal(y.yt.playing, false);
  const bWeb = await join(r, "bbb:w", "Elif", "web");
  assert.equal(bWeb.joined.yt.videoId, "dQw4w9WgXcQ");
  assert.ok(bWeb.joined.peers.some((p) => p.id === "bbb:w" && p.kind === "web"));
  for (const c of [aApp, bApp, bWeb]) c.close();
});

test("hatalı video kimliği reddedilir", async () => {
  const a = await join(room(), "aaa", "A");
  a.send({ type: "yt_open", videoId: "<script>" });
  assert.equal((await a.next("error")).reason, "bad_video");
  a.close();
});

test("kontrol sahibinin tarayıcısı (ID:w) durumu değiştirir, gecikme telafi edilir", async () => {
  const r = room();
  const aApp = await join(r, "aaa", "A");
  const bWeb = await join(r, "bbb:w", "B", "web");
  aApp.send({ type: "yt_open", videoId: "dQw4w9WgXcQ" });
  await bWeb.next("yt_open");
  const aWeb = await join(r, "aaa:w", "A", "web");
  const before = Date.now();
  aWeb.send({ type: "yt_state", videoId: "dQw4w9WgXcQ", playing: true, t: 60_000, sentAt: before - 300 });
  const s = await bWeb.next("yt_state");
  assert.equal(s.yt.playing, true);
  assert.ok(s.yt.t >= 60_250 && s.yt.t <= 61_000, "yoldaki süre eklenmeli: " + s.yt.t);
  await aWeb.none("yt_state");             // gönderene geri dönmez
  aWeb.send({ type: "yt_state", videoId: "dQw4w9WgXcQ", playing: false, t: 90_000 });
  const p = await bWeb.next("yt_state");
  assert.equal(p.yt.playing, false);
  assert.equal(p.yt.t, 90_000);
  for (const c of [aApp, bWeb, aWeb]) c.close();
});

test("kontrol başkasındayken izleyenin olayı uygulanmaz, ona oda durumu döner", async () => {
  const r = room();
  const a = await join(r, "aaa:w", "A", "web");
  const b = await join(r, "bbb:w", "B", "web");
  a.send({ type: "yt_open", videoId: "dQw4w9WgXcQ" });
  await b.next("yt_open");
  b.send({ type: "yt_state", videoId: "dQw4w9WgXcQ", playing: true, t: 500_000 });
  const back = await b.next("yt_state");
  assert.equal(back.yt.playing, false);
  assert.equal(back.yt.t, 0);
  await a.none("yt_state");
  a.close(); b.close();
});

test("kontrol devri ve sahibi ayrılınca kontrolün geçmesi", async () => {
  const r = room();
  const a = await join(r, "aaa:w", "A", "web");
  const b = await join(r, "bbb:w", "B", "web");
  a.send({ type: "yt_open", videoId: "dQw4w9WgXcQ" });
  await b.next("yt_open");
  a.send({ type: "yt_owner", to: "bbb" });
  const s = await b.next("yt_state", (m) => m.ownerChanged);
  assert.equal(s.yt.owner, "bbb");
  assert.equal((await a.next("yt_state", (m) => m.ownerChanged)).yt.owner, "bbb");
  b.send({ type: "yt_state", videoId: "dQw4w9WgXcQ", playing: true, t: 1000 });
  assert.equal((await a.next("yt_state", (m) => !m.ownerChanged)).yt.playing, true);
  b.close();
  const back = await a.next("yt_state", (m) => m.ownerChanged);
  assert.equal(back.yt.owner, "aaa");
  assert.ok(back.yt.t >= 1000, "konum korunmalı");
  a.close();
});

test("eski videodan kalan durum olayı yok sayılır; yt_close", async () => {
  const r = room();
  const a = await join(r, "aaa", "A");
  const b = await join(r, "bbb", "B");
  a.send({ type: "yt_open", videoId: "dQw4w9WgXcQ" });
  await b.next("yt_open");
  a.send({ type: "yt_state", videoId: "aaaaaaaaaaa", playing: true, t: 5 });
  await b.none("yt_state");
  a.send({ type: "yt_close" });
  await b.next("yt_close");
  const c = await join(r, "ccc", "C");
  assert.equal(c.joined.yt, null);
  for (const x of [a, b, c]) x.close();
});

test("/w/KOD izleme sayfası ve sohbet hâlâ çalışıyor", async () => {
  const res = await fetch(`http://127.0.0.1:${port}/w/ab12cd`);
  assert.equal(res.status, 200);
  const html = await res.text();
  assert.ok(html.includes('const CODE = "AB12CD"'));
  assert.equal((await fetch(`http://127.0.0.1:${port}/w/<x>`)).status, 404);
  const r = room();
  const a = await join(r, "aaa", "A");
  const b = await join(r, "bbb:w", "B", "web");
  b.send({ type: "chat", text: "selam" });
  const m = await a.next("chat");
  assert.equal(m.text, "selam");
  assert.equal(m.from, "bbb:w");
  a.close(); b.close();
});
