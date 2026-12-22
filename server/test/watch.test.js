import { test } from "node:test";
import assert from "node:assert/strict";
import { makePage } from "./watch-sim.js";
test("izleme sayfası: misafir senkronu, kontrol sahibi bildirimi, link ayrıştırma", () => {
const ytOpen = (at) => ({ videoId: "dQw4w9WgXcQ", title: "Test", playing: false, t: 0, at, owner: "host1", ownerName: "Derviş" });

// --- Misafir
const g = makePage("#u=guest1&n=Elif");
g.open();
assert.equal(g.sent[0].type, "hello"); assert.equal(g.sent[0].clientId, "guest1:w"); assert.equal(g.sent[0].kind, "web");
g.apiReady();
g.recv({ type: "joined", peers: [], yt: null });
assert.equal(g.els.emptyCover.hidden, false);
g.recv({ type: "pong", c: g.now, s: g.now });       // saat farkı 0
g.recv({ type: "yt_open", from: "host1", name: "Derviş", yt: ytOpen(g.now) });
assert.equal(g.els.startCover.hidden, false, "Katıl düğmesi görünmeli");
g.ready();
g.click("startBtn");
// host oynatır: 30. saniye
g.recv({ type: "yt_state", yt: { ...ytOpen(g.now), playing: true, t: 30_000, at: g.now } });
assert.equal(g.player.state, 1, "misafir oynamalı");
assert.ok(Math.abs(g.player.t - 30_000) < 50, "30 sn'ye sarmalı: " + g.player.t);
g.advance(5000);
assert.ok(Math.abs(g.player.t - 35_000) < 50);
// misafirde reklam/takılma: 4 sn geride kalsın → 1-3 sn içinde düzeltir
g.player.t -= 4000;
g.advance(3500);
assert.ok(Math.abs(g.player.t - 38_500) < 1100, "kayma düzeltilmeli: " + g.player.t);
// misafir kendi kendine duraklatır → odaya döner
g.stateEvt(2);
g.advance(2000);
assert.equal(g.player.state, 1, "misafir duraklatması geri alınmalı");
// host duraklatır
g.recv({ type: "yt_state", yt: { ...ytOpen(g.now), playing: false, t: 50_000, at: g.now } });
assert.equal(g.player.state, 2);
assert.ok(Math.abs(g.player.t - 50_000) < 50);
// misafir hiçbir yt_state göndermemeli
assert.equal(g.sent.filter((m) => m.type === "yt_state").length, 0);

// --- Kontrol sahibi (host)
const h = makePage("#u=host1&n=Derviş");
h.open(); h.apiReady();
h.recv({ type: "joined", peers: [], yt: ytOpen(h.now) });
h.ready(); h.click("startBtn");
h.advance(2000);
h.stateEvt(1);                                       // oynat
let st = h.sent.filter((m) => m.type === "yt_state");
assert.equal(st.at(-1).playing, true);
h.advance(6000);
st = h.sent.filter((m) => m.type === "yt_state");
assert.ok(st.some((m) => m.hb), "nabız gönderilmeli");
const before = st.length;
h.player.t += 60_000;                                // sardı (seek olayı yok, döngü yakalar)
h.advance(1100);
st = h.sent.filter((m) => m.type === "yt_state");
assert.ok(st.length > before && Math.abs(st.at(-1).t - h.player.t) < 1200, "sarma bildirilmeli");
h.stateEvt(2);
assert.equal(h.sent.filter((m) => m.type === "yt_state").at(-1).playing, false);
// kontrolü devret
h.recv({ type: "peer_join", id: "guest1:w", name: "Elif", peers: [{ id: "host1:w", name: "Derviş" }, { id: "guest1:w", name: "Elif" }] });
assert.equal(h.els.ownerRow.hidden, false);
h.els.ownerSel.value = "guest1"; h.click("ownerBtn");
assert.deepEqual(h.sent.at(-1), { type: "yt_owner", to: "guest1" });
// link yapıştırma
h.els.linkInput.value = "https://youtu.be/abcdefghijk?si=xyz"; h.click("linkBtn");
assert.deepEqual(h.sent.at(-1), { type: "yt_open", videoId: "abcdefghijk" });
for (const [u, id] of [["https://www.youtube.com/watch?v=abcdefghijk&t=10", "abcdefghijk"], ["https://m.youtube.com/shorts/abcdefghijk", "abcdefghijk"], ["https://example.com/watch?v=abcdefghijk", null]]) {
  h.els.linkInput.value = u; const n = h.sent.length; h.click("linkBtn");
  assert.equal(h.sent.length > n ? h.sent.at(-1).videoId : null, id, u);
}
});
