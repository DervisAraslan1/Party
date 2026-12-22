// watch.html betiğini sahte DOM + sahte YouTube oynatıcı + sahte WebSocket ile çalıştırır.
import fs from "node:fs";
import vm from "node:vm";
const html = fs.readFileSync(new URL("../public/watch.html", import.meta.url), "utf8").replaceAll("{{CODE}}", "AB12CD");
const code = /<script>([\s\S]*?)<\/script>/.exec(html)[1];

export function makePage(hashStr) {
  const els = {}, sent = [];
  const el = (id) => els[id] ||= { id, hidden: false, value: "", textContent: "", className: "", style: {}, children: [], classList: { contains: () => false },
    replaceChildren(...c) { this.children = c; }, append(...c) { this.children.push(...c); }, get firstElementChild() { return this.children[0]; }, scrollTop: 0, scrollHeight: 0 };
  const timers = [];
  let now = 1_000_000;
  const sandbox = {
    console, Math, JSON, Number, String, Map, Promise, URL, URLSearchParams,
    location: { hash: hashStr, pathname: "/w/AB12CD", protocol: "https:", host: "x", origin: "https://x" },
    history: { replaceState() {} },
    localStorage: { s: {}, getItem(k) { return this.s[k] ?? null; }, setItem(k, v) { this.s[k] = String(v); } },
    crypto: { randomUUID: () => "rnd-" + Math.random() },
    document: { getElementById: el, createElement: () => el("tmp" + Math.random()), createTextNode: (t) => ({ t }), head: { append() {} } },
    Date: { now: () => now },
    setTimeout: (f, ms) => timers.push({ f, at: now + ms, every: 0 }),
    setInterval: (f, ms) => timers.push({ f, at: now + ms, every: ms }),
    WebSocket: class { constructor() { this.readyState = 1; sandbox.__ws = this; } send(d) { sent.push(JSON.parse(d)); } },
  };
  sandbox.window = sandbox;
  vm.createContext(sandbox);
  vm.runInContext(code, sandbox);
  const player = { t: 0, state: -1, rate: 1, calls: [],
    getPlayerState() { return this.state; }, getCurrentTime() { return this.t / 1000; },
    seekTo(s) { this.calls.push(["seek", s]); this.t = s * 1000; }, playVideo() { this.calls.push(["play"]); this.state = 1; },
    pauseVideo() { this.calls.push(["pause"]); this.state = 2; }, cueVideoById(o) { this.calls.push(["cue", o]); this.t = o.startSeconds * 1000; this.state = 5; },
    loadVideoById(o) { this.calls.push(["load", o]); this.t = o.startSeconds * 1000; this.state = 1; }, stopVideo() {} };
  let events;
  sandbox.YT = { PlayerState: { UNSTARTED: -1, ENDED: 0, PLAYING: 1, PAUSED: 2, BUFFERING: 3, CUED: 5 },
    Player: function (_id, o) { events = o.events; player.t = (o.playerVars.start || 0) * 1000; player.state = 5; return player; } };
  const api = {
    sandbox, sent, player, els,
    open() { sandbox.__ws.onopen(); },
    recv(m) { sandbox.__ws.onmessage({ data: JSON.stringify(m) }); },
    apiReady() { sandbox.onYouTubeIframeAPIReady(); },
    ready() { events.onReady(); },
    stateEvt(s) { player.state = s; events.onStateChange({ data: s }); },
    advance(ms) { // zaman ilerler; oynuyorsa oynatıcı da ilerler
      const end = now + ms;
      while (true) {
        timers.sort((a, b) => a.at - b.at);
        const t = timers[0];
        if (!t || t.at > end) break;
        if (player.state === 1) player.t += t.at - now;
        now = t.at;
        if (t.every) t.at += t.every; else timers.shift();
        t.f();
      }
      if (player.state === 1) player.t += end - now;
      now = end;
    },
    get now() { return now; },
    click(id) { el(id).onclick(); },
  };
  return api;
}
