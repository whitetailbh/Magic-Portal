"use strict";
let portalSettings = { engine: "builtin", hasApiKey: false }; // from /api/settings
const $ = (s, r = document) => r.querySelector(s);
const $$ = (s, r = document) => [...r.querySelectorAll(s)];
const el = (tag, attrs = {}, ...kids) => {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (k === "class") e.className = v;
    else if (k.startsWith("on")) e.addEventListener(k.slice(2), v);
    else if (k === "html") continue;
    else if (v !== undefined && v !== null && v !== false) e.setAttribute(k, v === true ? "" : v);
  }
  for (const k of kids.flat()) if (k !== null && k !== undefined && k !== false) e.append(k.nodeType ? k : document.createTextNode(String(k)));
  return e;
};
const api = async (path, opts = {}) => {
  const r = await fetch(path, { headers: { "Content-Type": "application/json" }, ...opts });
  const ct = r.headers.get("content-type") || "";
  const body = ct.includes("json") ? await r.json() : await r.text();
  if (!r.ok) throw Object.assign(new Error(body.error || r.statusText), { body });
  return body;
};
function toast(message, level = "info") {
  const t = el("div", { class: "toast " + level }, message);
  $("#toasts").append(t);
  setTimeout(() => t.remove(), 4000);
}

// ------------------------------------------------------------------ tabs
$$(".tab").forEach(b => b.addEventListener("click", () => showTab(b.dataset.tab)));
function showTab(name) {
  $$(".tab").forEach(b => b.classList.toggle("active", b.dataset.tab === name));
  $$(".tabpane").forEach(p => p.classList.toggle("active", p.id === "tab-" + name));
  if (name === "decks") { loadDecks(); if (!$("#metaList").childElementCount) loadMeta(); }
  if (name === "play") loadSetup();
  if (name === "history") loadGames();
}

// ------------------------------------------------------------------ card images (Scryfall, fetched by your browser)
const useImages = () => $("#useImages").checked;
const imgOk = new Map();
// images come from the portal server, which downloads each one from Scryfall once and caches it
const imgUrl = (card, version = "small") =>
  `/img?v=${version}&name=${encodeURIComponent(card.imageName || card.name)}` +
  (card.set ? `&set=${encodeURIComponent(card.set)}` : "") + (card.back ? "&back=1" : "");
function applyImage(div, card) {
  if (!useImages() || !card || !card.name || card.faceDown) return;
  const url = imgUrl(card);
  const set = () => { div.style.backgroundImage = `url("${url}")`; div.classList.add("img"); };
  const known = imgOk.get(url);
  if (known === true) return set();
  if (known === false) return;
  const im = new Image();
  im.onload = () => { imgOk.set(url, true); set(); };
  im.onerror = () => imgOk.set(url, false);
  im.src = url;
}
$("#useImages").addEventListener("change", () => { if (lastState) render(lastState); });

function preview(card) {
  const p = $("#preview");
  if (!card || card.hidden) return;
  p.innerHTML = "";
  const txt = el("div", { class: "txt" },
    el("h4", {}, card.name, card.manaCost ? "  " + card.manaCost : ""),
    el("div", { class: "t" }, card.type || ""),
    el("p", {}, card.text || ""),
    card.power !== undefined ? el("p", {}, `${card.power}/${card.toughness}`) : null);
  if (useImages() && !card.faceDown) {
    const im = el("img", { src: imgUrl(card, "normal"), alt: card.name });
    im.onerror = () => { p.innerHTML = ""; p.append(txt); };
    p.append(im);
  } else p.append(txt);
}

// ------------------------------------------------------------------ decks
let decksCache = [];
async function loadDecks() {
  decksCache = await api("/api/decks");
  const list = $("#deckList");
  list.innerHTML = "";
  if (!decksCache.length) list.append(el("p", { class: "muted" }, "No decks yet — import one on the left."));
  for (const d of decksCache) {
    const legal = Object.entries(d.legal).filter(([, v]) => v).map(([k]) => k);
    list.append(el("div", { class: "deckrow", onclick: e => showDeck(d.name, e.currentTarget) },
      el("span", { class: "nm" }, d.name),
      el("span", { class: "pill" }, d.colors),
      recordPill(d.record),
      el("span", { class: "pill", title: d.commander ? "Commander: " + d.commander : "main + sideboard" }, d.commander ? `Cmdr + ${d.mainCount}` : `${d.mainCount} + ${d.sideCount}`),
      el("span", { class: "pill yes" }, legal.filter(f => f !== "Casual").slice(0, 3).join(", ") || "casual only")));
  }
}
function recordPill(r) {
  if (!r || !r.games) return el("span", { class: "pill", title: "No games played yet" }, "0-0");
  const cls = r.winRate >= 55 ? "yes" : r.winRate <= 45 ? "no" : "";
  return el("span", { class: "pill " + cls, title: `${r.games} games, ${r.winRate}% won` }, `${r.wins}-${r.losses}`);
}
function statsBox(deck) {
  const box = el("div", { class: "knowledge" }, el("p", { class: "muted" }, "Loading record…"));
  api("/api/stats/" + encodeURIComponent(deck)).then(st => {
    box.innerHTML = "";
    if (!st.games) { box.append(el("h4", {}, "Your record"), el("p", { class: "muted" }, "No finished games with this deck yet.")); return; }
    const table = (title, rows) => rows.length ? el("div", {}, el("b", {}, title),
      el("table", {}, ...rows.map(r => el("tr", {}, el("td", {}, r.name || "—"), el("td", {}, `${r.wins}-${r.losses}`), el("td", { class: "muted" }, `${r.winRate}%`))))) : null;
    box.append(...[el("h4", {}, `Your record: ${st.wins}-${st.losses} (${st.winRate}%)`),
      el("div", { class: "form" }, "Last games (newest first): ", ...st.recent.map(x => el("span", { class: "res " + x }, x))),
      el("div", { class: "statgrid" }, ...[table("By difficulty", st.byDifficulty), table("By opponent deck", st.byOpponent), table("By format", st.byFormat)].filter(Boolean))].filter(Boolean));
  });
  return box;
}
async function showDeck(name, row) {
  $$("#deckList .deckrow").forEach(r => r.classList.remove("sel"));
  row && row.classList.add("sel");
  const d = await api("/api/decks/" + encodeURIComponent(name));
  const box = $("#deckDetail");
  box.innerHTML = "";
  box.append(el("h3", {}, d.name),
    el("div", {}, ...Object.entries(d.legal).map(([f, ok]) => el("span", { class: "pill " + (ok ? "yes" : "no"), title: d.problems[f] || "Legal" }, f, " "))),
    el("div", { style: "margin-top:8px" }, el("button", { class: "danger", onclick: async () => {
      if (!confirm(`Delete ${d.name}?`)) return;
      await api("/api/decks/" + encodeURIComponent(d.name), { method: "DELETE" });
      box.innerHTML = ""; loadDecks();
    } }, "Delete deck")),
    statsBox(d.name),
    knowledgeBox(d.name, null),
    deckCards(d));
}
function deckCards(d) {
  const wrap = el("div", { class: "deckcols" });
  for (const [sec, cards] of Object.entries(d.sections)) {
    const total = cards.reduce((a, c) => a + c.count, 0);
    wrap.append(el("div", { class: "sec" }, el("h3", {}, `${sec} (${total})`),
      ...cards.map(c => el("div", { class: "cardline", onmouseenter: () => preview({ name: c.name, set: c.set }) }, `${c.count} ${c.name}`))));
  }
  return wrap;
}

// what the AI has learned about piloting a deck
function knowledgeBox(deck, format) {
  const box = el("div", { class: "knowledge" }, el("p", { class: "muted" }, "Loading what the AI knows about this deck…"));
  const q = `deck=${encodeURIComponent(deck)}` + (format ? `&format=${encodeURIComponent(format)}` : "");
  const draw = k => {
    box.innerHTML = "";
    const tuning = Object.entries(k.tuning || {});
    box.append(...[el("h4", {}, "AI knowledge" + (k.archetype ? ` — ${k.archetype}` : "")),
      el("div", { class: "muted" }, `AI has piloted this deck in ${k.aiGames} game(s), winning ${k.aiWins}` +
        (k.trainingGames ? ` (${k.trainingGames} of them pre-training games against World Championship / Pro Tour decks)` : "") + `. Tuning version ${k.tuningVersion}.` +
        (k.status ? ` Status: ${k.status.startsWith("updated") ? "updated" : k.status}` : "")),
      tuning.length ? el("table", {}, ...tuning.map(([n, v]) => el("tr", {}, el("td", {}, n), el("td", {}, v)))) : el("p", { class: "muted" }, "No deck-specific AI tuning yet (stock Forge settings)."),
      k.rationale && tuning.length ? el("p", { class: "muted" }, k.rationale) : null,
      k.sideboardPlans && k.sideboardPlans.length ? el("details", {}, el("summary", {}, "Learned sideboard plans (best of 3)"),
        el("ul", {}, k.sideboardPlans.map(t => el("li", {}, t)))) : null,
      k.playbook ? el("details", {}, el("summary", {}, "Playbook"), el("div", { class: "coachbody", html: true })) : null,
      el("div", { class: "mbtns", style: "justify-content:flex-start" },
        el("button", { onclick: async (e) => {
          e.target.disabled = true; e.target.textContent = "Studying… (about a minute)";
          await api("/api/learning/study", { method: "POST", body: JSON.stringify({ deck, format }) });
          const poll = setInterval(async () => {
            const k2 = await api("/api/learning?" + q);
            if (k2.status && k2.status !== "studying") { clearInterval(poll); draw(k2); if (k2.status.startsWith("error")) toast(k2.status, "error"); }
          }, 4000);
        } }, k.playbook ? "Re-study this deck" : "Study this deck"))].filter(Boolean));
    const pb = $(".coachbody", box);
    if (pb) pb.innerHTML = markdown(k.playbook);
  };
  api("/api/learning?" + q).then(draw).catch(e => { box.innerHTML = ""; box.append(el("p", { class: "msg err" }, e.message)); });
  return box;
}

// ------------------------------------------------------------------ tournament decks
async function loadMeta(refresh = false) {
  const f = $("#metaFormat").value;
  const list = $("#metaList");
  list.innerHTML = ""; list.append(el("p", { class: "muted" }, "Loading recent events (the first load downloads them)…"));
  const r = await api(`/api/meta/${f}${refresh ? "?refresh=true" : ""}`);
  list.innerHTML = "";
  if (r.error) list.append(el("p", { class: "msg err" }, r.error));
  if (!r.decks.length) { list.append(el("p", { class: "muted" }, "No decks available.")); return; }
  let lastEvent = null;
  for (const m of r.decks) {
    if (m.event !== lastEvent) { list.append(el("h3", {}, m.place === 0 ? m.event : `${m.date} — ${m.event}`)); lastEvent = m.event; }
    list.append(el("div", { class: "deckrow", onclick: e => showMeta(f, m.id, e.currentTarget) },
      el("span", { class: "pill" }, m.place === 0 ? "precon" : m.place < 99 ? "#" + m.place : "—"),
      el("span", { class: "nm" }, m.label), el("span", { class: "pill" }, m.colors || "C")));
  }
}
async function showMeta(format, id, row) {
  $$("#metaList .deckrow").forEach(r => r.classList.remove("sel"));
  row && row.classList.add("sel");
  const d = await api(`/api/meta/${format}/${id}`);
  const box = $("#metaDetail"); box.innerHTML = "";
  box.append(el("h3", {}, d.name), el("div", { class: "muted" }, `${d.event} — ${d.date}`),
    el("div", { class: "mbtns", style: "justify-content:flex-start" },
      el("button", { class: "primary", onclick: async () => { const r = await api(`/api/meta/${format}/${id}/save`, { method: "POST" }); toast(`Saved "${r.saved}" to your decks`); loadDecks(); } }, "Save to my decks")),
    knowledgeBox("meta:" + id, format), deckCards(d));
}
$("#metaFormat").addEventListener("change", () => loadMeta());
$("#metaRefresh").addEventListener("click", () => loadMeta(true));

$("#impBtn").addEventListener("click", async () => {
  const msg = $("#impMsg");
  msg.className = "msg"; msg.textContent = "Importing…";
  try {
    const r = await api("/api/decks/import", { method: "POST", body: JSON.stringify({
      name: $("#impName").value, text: $("#impText").value, url: $("#impUrl").value }) });
    msg.className = "msg good";
    msg.textContent = `Saved "${r.name}" (${r.mainCount} main / ${r.sideCount} side).` +
      (r.unknown && r.unknown.length ? `\nNot recognised: ${r.unknown.join(", ")}` : "");
    loadDecks();
  } catch (e) {
    msg.className = "msg err";
    msg.textContent = e.message + (e.body && e.body.unknown ? "\nNot recognised: " + e.body.unknown.join(", ") : "");
  }
});

// ------------------------------------------------------------------ setup
async function loadSetup() {
  const [formats, decks, settings] = await Promise.all([api("/api/formats"), api("/api/decks"), api("/api/settings")]);
  decksCache = decks;
  $("#learnToggle").checked = settings.learning;
  portalSettings = settings;
  const se = $("#selEngine");
  se.value = settings.engine;
  se.querySelector('option[value="claude"]').disabled = !settings.hasApiKey;
  if (!settings.hasApiKey) { se.value = "builtin"; se.title = "Add an Anthropic API key in the installer to enable the Claude engine."; }
  const sf = $("#selFormat"), sd = $("#selDeck"), so = $("#selOpp");
  const keepF = sf.value || "Modern";
  sf.innerHTML = ""; formats.forEach(f => sf.append(el("option", { value: f, selected: f === keepF }, f)));
  const fill = async () => {
    const f = sf.value;
    const keepD = sd.value, keepO = so.value;
    sd.innerHTML = ""; so.innerHTML = "";
    decks.forEach(d => sd.append(el("option", { value: d.name, selected: d.name === keepD },
      d.name + (d.record && d.record.games ? `  [${d.record.wins}-${d.record.losses}]` : "") + (d.legal[f] ? "" : "  (not legal in " + f + ")"))));
    const meta = await api(`/api/meta/${f}`).catch(() => ({ supported: false, decks: [] }));
    const cmdr = f === "Commander";
    if (meta.supported && meta.decks.length) so.append(el("option", { value: "meta:random", selected: keepO === "meta:random" || !keepO },
      cmdr ? "Commander precon — AI picks one of the official precons" : "Online meta deck — AI picks a recent top-8 list"));
    const pro = meta.pro || [];
    if (pro.length) so.append(el("option", { value: "pro:random", selected: keepO === "pro:random" },
      "Pro deck — AI picks a World Championship / Pro Tour top-8 list"));
    so.append(el("option", { value: "generated", selected: keepO === "generated" }, cmdr ? "AI builds a Commander deck (random commander)" : "AI builds a deck for this format"));
    if (pro.length) {
      const gp = el("optgroup", { label: "World Championship & Pro Tour top 8" });
      pro.forEach(m => gp.append(el("option", { value: "meta:" + m.id, selected: keepO === "meta:" + m.id }, m.name)));
      so.append(gp);
    }
    if (meta.supported && meta.decks.length) {
      const g = el("optgroup", { label: cmdr ? "Official Commander precons" : "Recent tournament decks" });
      meta.decks.forEach(m => g.append(el("option", { value: "meta:" + m.id, selected: keepO === "meta:" + m.id }, m.name)));
      so.append(g);
    }
    const g2 = el("optgroup", { label: "Your decks" });
    decks.forEach(d => g2.append(el("option", { value: "deck:" + d.name, selected: "deck:" + d.name === keepO }, d.name)));
    so.append(g2);
  };
  // Commander: 2-4 players, one deck choice per AI opponent
  const syncPlayers = () => {
    const cmdr = sf.value === "Commander";
    $("#playersLbl").classList.toggle("hidden", !cmdr);
    $("#bestOfLbl").classList.toggle("hidden", cmdr);
    const n = cmdr ? Number($("#selPlayers").value) : 2;
    $("#oppLbl").textContent = n > 2 ? "Opponent 1 deck" : "Opponent deck";
    const box = $("#extraOpps");
    const keep = [...box.querySelectorAll("select")].map(x => x.value);
    box.innerHTML = "";
    for (let i = 2; i < n; i++) {
      const sel = el("select", { class: "extraOpp" });
      sel.innerHTML = so.innerHTML;
      sel.value = keep[i - 2] || so.value;
      box.append(el("label", {}, `Opponent ${i} deck `, sel));
    }
  };
  sf.onchange = async () => { await fill(); syncPlayers(); };
  $("#selPlayers").onchange = syncPlayers;
  await fill(); syncPlayers();
}
$("#selEngine").addEventListener("change", async e => { portalSettings = await api("/api/settings", { method: "POST", body: JSON.stringify({ engine: e.target.value }) }); });
$("#learnToggle").addEventListener("change", e => api("/api/settings", { method: "POST", body: JSON.stringify({ learning: e.target.checked }) }));
$("#startBtn").addEventListener("click", async () => {
  const msg = $("#startMsg");
  msg.className = "msg"; msg.textContent = "Starting…";
  try {
    const r = await api("/api/game/start", { method: "POST", body: JSON.stringify({
      format: $("#selFormat").value, deck: $("#selDeck").value, opponent: $("#selOpp").value, difficulty: $("#selDiff").value,
      bestOf: sf_isCommander() ? 1 : Number($("#selBestOf").value),
      opponents: [$("#selOpp").value, ...[...document.querySelectorAll("#extraOpps select")].map(x => x.value)] }) });
    $("#matchScore")?.remove();
    msg.textContent = (r.bestOf > 1 ? "Best of 3. " : "") + `${r.opponentDeck.includes(" + ") ? "Opponents are playing" : "Opponent is playing"}: ${r.opponentDeck} (${r.difficulty})` +
      (r.aiGamesWithDeck ? ` — the AI has ${r.aiGamesWithDeck} game(s) of experience with it (tuning v${r.tuningVersion}).` : "");
    $("#table").classList.remove("hidden");
    $("#setup").classList.add("hidden");
    $("#gameOverBanner")?.remove();
  } catch (e) { msg.className = "msg err"; msg.textContent = e.message; }
});

// ------------------------------------------------------------------ websocket
let ws, lastState = null, firstConnect = true;
function connect() {
  let firstState = true;
  ws = new WebSocket((location.protocol === "https:" ? "wss://" : "ws://") + location.host + "/ws");
  ws.onmessage = ev => {
    const m = JSON.parse(ev.data);
    if (m.type === "state") {
      lastState = m.state;
      // After a reload (iPhones often reload a tab you switched away from) jump straight back into the running game.
      if (firstState && !m.state.gameOver && $("#table").classList.contains("hidden")) {
        $("#table").classList.remove("hidden"); $("#setup").classList.add("hidden");
        if (firstConnect) showTab("play");
      }
      firstState = false; firstConnect = false;
      render(m.state);
    }
    else if (m.type === "prompt") showPrompt(m);
    else if (m.type === "toast") toast(m.message, m.level);
    else if (m.type === "started") { $("#table").classList.remove("hidden"); $("#setup").classList.add("hidden"); showTab("play"); }
    else if (m.type === "gameOver") gameOver(m.result);
  };
  ws.onclose = () => setTimeout(connect, 1500);
}
const send = obj => ws && ws.readyState === 1 && ws.send(JSON.stringify(obj));
connect();

$("#btnOk").onclick = () => send({ type: "ok" });
$("#btnCancel").onclick = () => send({ type: "cancel" });
$("#btnAlpha").onclick = () => send({ type: "alphaStrike" });
$("#btnConcede").onclick = () => { if (confirm("Concede this game?")) send({ type: "concede" }); };
$("#btnStops").onclick = () => stopsDialog();
document.addEventListener("keydown", e => {
  if (!$("#modal").classList.contains("hidden") || /INPUT|TEXTAREA|SELECT/.test(document.activeElement.tagName)) return;
  if (e.key === " " || e.key === "Enter") { e.preventDefault(); if (!$("#btnOk").disabled) send({ type: "ok" }); }
  if (e.key === "Escape") { if (!$("#btnCancel").disabled) send({ type: "cancel" }); }
});

function sf_isCommander() { return $("#selFormat").value === "Commander"; }

function gameOver(result) {
  $("#gameOverBanner")?.remove();
  if (result.bestOf > 1) return matchGameOver(result);
  const b = el("div", { class: "banner", id: "gameOverBanner" },
    el("b", {}, `Game over — ${result.winner ? (result.winner.startsWith("Opponents (") ? "you were knocked out" : result.winner + " won") : "draw"} after ${result.turns} turns.`),
    el("button", { class: "primary", onclick: () => { showTab("history"); openGame(result.id); } }, "Review this game"),
    el("button", { onclick: () => { $("#table").classList.add("hidden"); $("#setup").classList.remove("hidden"); b.remove(); } }, "New game"));
  $("#tab-play").prepend(b);
}

function matchGameOver(r) {
  const who = !r.winner || r.winner === "null" ? "a draw" : r.winner === "You" ? "you won" : "your opponent won";
  const [you, them] = String(r.score).split("-").map(Number);
  const head = r.matchOver
    ? `Match over — you ${you > them ? "won" : you < them ? "lost" : "drew"} the match ${r.score}.`
    : `Game ${r.game} — ${who} after ${r.turns} turns. Match score ${r.score} (you first).`;
  const b = el("div", { class: "banner", id: "gameOverBanner" }, el("b", {}, head));
  if (!r.matchOver) {
    b.append(el("button", { class: "primary", onclick: () => { b.remove(); send({ type: "nextGame" }); } }, `Sideboard & play game ${r.game + 1}`),
      el("button", { onclick: () => { showTab("history"); openGame(r.id); } }, "Review this game"),
      el("button", { onclick: () => { if (confirm("End the match here?")) { send({ type: "endMatch" }); $("#table").classList.add("hidden"); $("#setup").classList.remove("hidden"); b.remove(); } } }, "End match"));
  } else {
    (r.games || []).forEach(g => b.append(el("button", { onclick: () => { showTab("history"); openGame(g.id); } }, `Review game ${g.game}`)));
    b.append(el("button", { class: "primary", onclick: () => { $("#table").classList.add("hidden"); $("#setup").classList.remove("hidden"); b.remove(); } }, "New game"));
  }
  $("#tab-play").prepend(b);
}

/** Between games of a match: move cards between your main deck and sideboard, with the coach's suggestion. */
function sideboardPrompt(m, box, btns) {
  const all = {}, orig = m.original || {};
  m.main.forEach(c => all[c.name] = { ...c, main: c.count, total: c.count });
  m.side.forEach(c => { if (all[c.name]) all[c.name].total += c.count; else all[c.name] = { ...c, main: 0, total: c.count }; });
  const size0 = Object.values(orig).reduce((a, b) => a + b, 0) || m.mainSize;
  box.querySelector(".mtitle").textContent = `Sideboarding for game ${m.game} (match score ${m.score})`;
  const a = m.advice;
  if (a) {
    const ins = Object.entries(a.in || {}), outs = Object.entries(a.out || {});
    const adv = el("div", { class: "sbadvice" }, el("b", {}, "Coach: "),
      ins.length ? `bring in ${ins.map(([k, v]) => v + "× " + k).join(", ")}; take out ${outs.map(([k, v]) => v + "× " + k).join(", ")}.` : "no changes recommended — your main deck is already right for this matchup.",
      el("div", { class: "muted" }, `${a.source}. They look like ${a.opponentArchetype}.`));
    if (a.reasons && a.reasons.length && ins.length) adv.append(el("ul", {}, a.reasons.map(r => el("li", {}, r))));
    if (ins.length) adv.append(el("button", { onclick: () => {
      Object.values(all).forEach(c => c.main = Math.min(c.total, orig[c.name] || 0));
      ins.forEach(([k, v]) => { if (all[k]) all[k].main = Math.min(all[k].total, all[k].main + v); });
      outs.forEach(([k, v]) => { if (all[k]) all[k].main = Math.max(0, all[k].main - v); });
      draw();
    } }, "Use this plan"));
    box.append(adv);
  }
  const sizeEl = el("div", { class: "muted" });
  const list = el("div", { class: "sblist" });
  box.append(sizeEl, list);
  const confirmBtn = el("button", { class: "primary" }, "Play with this deck");
  function draw() {
    list.innerHTML = "";
    const rows = Object.values(all).sort((x, y) => (x.land - y.land) || (x.cmc - y.cmc) || x.name.localeCompare(y.name));
    for (const c of rows) {
      const changed = c.main !== (orig[c.name] || 0);
      list.append(el("div", { class: "sbrow" + (changed ? " changed" : "") + (c.main ? "" : " zero") },
        el("button", { onclick: () => { if (c.main > 0) { c.main--; draw(); } } }, "−"),
        el("span", { class: "sbn" }, `${c.main}`),
        el("button", { onclick: () => { if (c.main < c.total) { c.main++; draw(); } } }, "+"),
        el("span", { class: "sbname" }, c.name),
        el("span", { class: "muted" }, ` ${c.type}${c.total - c.main ? " · " + (c.total - c.main) + " in sideboard" : ""}`)));
    }
    const n = rows.reduce((s, c) => s + c.main, 0);
    sizeEl.textContent = `Main deck: ${n} cards (started the match with ${size0}).`;
    confirmBtn.disabled = n < Math.min(size0, 60) && n < 40;
  }
  draw();
  confirmBtn.onclick = () => { const main = {}; Object.values(all).forEach(c => { if (c.main) main[c.name] = c.main; }); answer(m.id, { main }); };
  btns.append(el("button", { onclick: () => { const main = {}; Object.entries(orig).forEach(([k, v]) => main[k] = v); answer(m.id, { main }); } }, "Original deck"), confirmBtn);
}

// ------------------------------------------------------------------ rendering
function cardEl(c, st, opts = {}) {
  if (c.hidden) return el("div", { class: "card hiddencard" + (opts.small ? " small" : "") });
  const p = st.prompt;
  const cls = ["card"];
  if (opts.small) cls.push("small");
  if (c.tapped) cls.push("tapped");
  if (c.sick && c.isCreature && opts.battlefield) cls.push("sick");
  if (p.selectable.includes(c.id)) cls.push("selectable");
  if (p.actionable.includes(c.id)) cls.push("actionable");
  if (p.chosen.includes(c.id)) cls.push("chosen");
  if (c.attacking) cls.push("attacking");
  if (c.blocking) cls.push("blocking");
  const fight = c.attacking && st.players && st.players.length > 2 ? (st.combat || []).find(f => f.attackerId === c.id) : null;
  const d = el("div", { class: cls.join(" "), title: c.name, onclick: () => send({ type: "card", id: c.id }), onmouseenter: () => preview(c) },
    el("div", { class: "cn" }, c.name),
    el("div", { class: "cc" }, c.manaCost || ""),
    el("div", { class: "ct" }, c.type || ""),
    c.power !== undefined ? el("div", { class: "pt" }, `${c.power}/${c.toughness}`) : c.loyalty ? el("div", { class: "pt" }, c.loyalty) : null,
    c.damage ? el("div", { class: "dmg" }, c.damage) : null,
    c.counters ? el("div", { class: "ctr" }, Object.entries(c.counters).map(([k, v]) => `${v}×${k}`).join(" ")) : null);
  applyImage(d, c);
  addLongPress(d, c);
  if (fight && fight.defender) d.append(el("div", { class: "atktag" }, "→ " + fight.defender.replace(/\s*\((easy|medium|hard|expert)\)$/, "")));
  return d;
}

// Touch screens have no hover: touch and hold a card to see it large (a normal tap still plays/selects it).
let suppressClick = false;
function addLongPress(div, card) {
  let timer = null, startX = 0, startY = 0;
  div.addEventListener("touchstart", e => {
    const t = e.touches[0]; startX = t.clientX; startY = t.clientY;
    timer = setTimeout(() => { timer = null; suppressClick = true; setTimeout(() => suppressClick = false, 600); showCardLarge(card); }, 450);
  }, { passive: true });
  const cancel = () => { if (timer) { clearTimeout(timer); timer = null; } };
  div.addEventListener("touchmove", e => { const t = e.touches[0]; if (Math.abs(t.clientX - startX) > 10 || Math.abs(t.clientY - startY) > 10) cancel(); }, { passive: true });
  div.addEventListener("touchend", cancel);
  div.addEventListener("contextmenu", e => e.preventDefault());
  div.addEventListener("click", e => { if (suppressClick) { suppressClick = false; e.stopImmediatePropagation(); e.preventDefault(); } }, true);
}
function showCardLarge(card) {
  if (!card || card.hidden) return;
  const opened = Date.now();  // ignore the click the browser may fire when the finger lifts
  const ov = el("div", { class: "modal", style: "z-index:60", onclick: () => { if (Date.now() - opened > 500) ov.remove(); } });
  const box = el("div", { class: "modalbox bigcard" });
  if (useImages() && !card.faceDown) {
    const im = el("img", { src: imgUrl(card, "normal"), alt: card.name });
    im.onerror = () => im.replaceWith(el("div", {}, el("h3", {}, card.name, " ", card.manaCost || ""), el("div", { class: "muted" }, card.type || ""), el("p", {}, card.text || "")));
    box.append(im);
  } else box.append(el("h3", {}, card.name, " ", card.manaCost || ""), el("div", { class: "muted" }, card.type || ""), el("p", { style: "white-space:pre-wrap" }, card.text || ""));
  if (card.power !== undefined) box.append(el("div", {}, `${card.power}/${card.toughness}` + (card.damage ? ` (${card.damage} damage)` : "")));
  box.append(el("div", { class: "muted" }, "Tap anywhere to close"));
  ov.append(box);
  document.body.append(ov);
}

function zoneDialog(title, cards, st) {
  const box = openModal();
  box.append(el("div", { class: "mtitle" }, title),
    el("div", { class: "opts" }, cards.length ? cards.map(c => cardEl(c, st, { small: false })) : el("span", { class: "muted" }, "Empty")),
    el("div", { class: "mbtns" }, el("button", { onclick: closeModal }, "Close")));
}

function playerArea(pl, st) {
  const area = el("div", {});
  const targetable = st.prompt.playerTargets.includes(pl.id);
  const pool = Object.entries(pl.manaPool).map(([k, v]) => `${v}${k}`).join(" ");
  area.append(el("div", { class: "pinfo" },
    el("span", { class: "life", title: "Life — click to target this player", onclick: () => send({ type: "player", id: pl.id }) }, pl.life),
    el("span", { class: "pname" }, pl.name),
    pl.hasPriority ? el("span", { class: "prio" }, "● priority") : null,
    pool ? el("span", { class: "pool" }, "Mana: " + pool) : null,
    el("span", { class: "zones" },
      el("span", {}, `Library ${pl.libraryCount}`),
      pl.isMe ? null : el("span", {}, `Hand ${pl.handCount}`),
      el("span", { class: "zl", onclick: () => zoneDialog(pl.name + " — graveyard", pl.graveyard, st) }, `Graveyard ${pl.graveyard.length}`),
      el("span", { class: "zl", onclick: () => zoneDialog(pl.name + " — exile", pl.exile, st) }, `Exile ${pl.exile.length}`),
      pl.command.length ? el("span", { class: "zl", onclick: () => zoneDialog(pl.name + " — command zone", pl.command, st) }, `Command ${pl.command.length}`) : null,
      pl.poison ? el("span", {}, `Poison ${pl.poison}`) : null),
    ...(pl.commanderDamage || []).map(d => el("span", { class: "cmdrdmg" + (d.damage >= 15 ? " danger" : ""), title: "Commander damage taken (21 from one commander loses the game)" },
      `${d.commander}: ${d.damage}/21`))));
  const bf = pl.battlefield.filter(c => !c.attachedTo);
  const attachments = pl.battlefield.filter(c => c.attachedTo);
  const lands = bf.filter(c => c.isLand && !c.isCreature);
  const others = bf.filter(c => !(c.isLand && !c.isCreature));
  const creatures = others.filter(c => c.isCreature), noncreatures = others.filter(c => !c.isCreature);
  const withAtt = c => {
    const atts = attachments.filter(a => a.attachedTo === c.id);
    if (!atts.length) return cardEl(c, st, { battlefield: true });
    return el("div", { style: "display:flex;gap:2px" }, cardEl(c, st, { battlefield: true }), ...atts.map(a => cardEl(a, st, { small: true, battlefield: true })));
  };
  // orphan attachments (attached to a player or another player's permanent)
  const orphans = attachments.filter(a => !bf.some(c => c.id === a.attachedTo));
  const rows = pl.isMe
    ? [el("div", { class: "row" }, creatures.map(withAtt)), el("div", { class: "row" }, [...noncreatures, ...orphans].map(withAtt)), el("div", { class: "row lands" }, lands.map(withAtt))]
    : [el("div", { class: "row lands" }, lands.map(withAtt)), el("div", { class: "row" }, [...noncreatures, ...orphans].map(withAtt)), el("div", { class: "row" }, creatures.map(withAtt))];
  // Commander: the command zone sits on the table so the commander can be cast from it (tap/click it when it's highlighted)
  if (pl.command.length) {
    const taxOf = c => (pl.commanders || []).find(x => x.id === c.id);
    const row = el("div", { class: "row command" }, el("span", { class: "rowlabel" }, "Command zone"),
      ...pl.command.map(c => {
        const t = taxOf(c);
        return el("div", { class: "cmdcard" }, cardEl(c, st, { small: true }), t ? el("div", { class: "tax" }, t.tax ? `Tax +${t.tax}` : "No tax yet") : null);
      }));
    rows.unshift(row);
  }
  area.append(...rows);
  return { area, targetable };
}

function render(st) {
  if (!st.players) return;
  const me = st.players.find(p => p.isMe) || st.players[0];
  const opps = st.players.filter(p => p !== me);
  const multi = opps.length > 1;
  const oa = $("#oppArea");
  oa.classList.toggle("multi", multi);
  if (!multi) {
    for (const [box, pl] of [[oa, opps[0]], [$("#meArea"), me]]) {
      box.innerHTML = "";
      if (!pl) continue;
      const { area, targetable } = playerArea(pl, st);
      box.classList.toggle("targetable", targetable);
      box.append(area);
    }
  } else {
    // multiplayer: one box per opponent, side by side (stacked on a phone)
    oa.innerHTML = ""; oa.classList.remove("targetable");
    for (const pl of opps) {
      const { area, targetable } = playerArea(pl, st);
      oa.append(el("div", { class: "oppbox" + (targetable ? " targetable" : "") + (pl.lost ? " lost" : "") }, pl.lost ? el("div", { class: "lostbadge" }, "Out of the game") : null, area));
    }
    const mb = $("#meArea"); mb.innerHTML = "";
    const { area, targetable } = playerArea(me, st);
    mb.classList.toggle("targetable", targetable); mb.append(area);
  }
  const off = st.prompt.offscreen || [];
  $("#tray").classList.toggle("hidden", !off.length);
  if (off.length) {
    const zones = [...new Set(off.map(c => c.zone).filter(Boolean))].join(", ");
    $("#trayTitle").textContent = `Choose from ${zones || "these cards"} — click a card, then the gold button to confirm`;
    const tc = $("#trayCards"); tc.innerHTML = "";
    // identical cards (e.g. 20 Forests) are shown once with a count; clicking picks the next unchosen copy
    const groups = new Map();
    off.forEach(c => { const k = c.name + "|" + (c.tapped ? 1 : 0); if (!groups.has(k)) groups.set(k, []); groups.get(k).push(c); });
    for (const copies of groups.values()) {
      const unchosen = copies.filter(c => !st.prompt.chosen.includes(c.id));
      const shown = unchosen[0] || copies[0];
      const d = cardEl(shown, st);
      if (copies.length > 1) d.append(el("div", { class: "ctr" }, `×${copies.length}` + (copies.length !== unchosen.length ? ` (${copies.length - unchosen.length} chosen)` : "")));
      if (copies.some(c => st.prompt.chosen.includes(c.id))) d.classList.add("chosen");
      tc.append(d);
    }
  }
  const hand = $("#hand"); hand.innerHTML = "";
  me.hand.forEach(c => hand.append(cardEl(c, st)));

  const active = st.players.find(p => p.id === st.activePlayerId);
  $("#phaseBar").innerHTML = "";
  $("#phaseBar").append(el("div", {}, "Turn " + st.turn), el("b", {}, st.phaseName || ""), el("div", {}, active ? (active.isMe ? "Your turn" : active.name + "'s turn") : ""));

  const stack = $("#stack"); stack.innerHTML = "";
  st.stack.forEach(si => stack.append(el("div", {
    class: "stackitem" + (st.prompt.playerTargets.includes(si.id) ? " targetable" : ""),
    onclick: () => send({ type: "stack", id: si.id }), onmouseenter: () => si.card && preview(si.card) }, si.text)));

  $("#promptText").textContent = (st.prompt.text || "").replace(/\(Click on the portrait\.\)/i, "(Tap a player below.)") +
    (st.players.length > 2 && /attack/i.test(st.prompt.text || "") && /declare|select/i.test(st.prompt.text || "") ? "\n(Tap an opponent's life total to choose whom your next attackers go after.)" : "");
  // when the engine wants a player picked (who starts, target player...), offer one button per player:
  // Forge's own text says "click on the portrait", which this layout doesn't have
  const pc = $("#promptPlayers"); pc.innerHTML = "";
  st.players.filter(pl => st.prompt.playerTargets.includes(pl.id)).forEach(pl =>
    pc.append(el("button", { class: "pickplayer", onclick: () => send({ type: "player", id: pl.id }) }, pl.isMe ? "You" : pl.name)));
  const ok = $("#btnOk"), cancel = $("#btnCancel");
  ok.textContent = st.prompt.ok.label || "OK"; ok.disabled = !st.prompt.ok.enabled;
  cancel.textContent = st.prompt.cancel.label || "Cancel"; cancel.disabled = !st.prompt.cancel.enabled;

  const log = $("#log"); log.innerHTML = "";
  st.log.forEach(l => log.append(el("div", {}, l)));
}

// ------------------------------------------------------------------ prompts (blocking questions from the engine)
const promptQueue = [];
let promptOpen = false;
function openModal() { const b = $("#modalBox"); b.innerHTML = ""; $("#modal").classList.remove("hidden"); return b; }
function closeModal() { $("#modal").classList.add("hidden"); $("#modalBox").innerHTML = ""; }
function answer(id, payload) {
  send({ type: "answer", id, ...payload });
  closeModal(); promptOpen = false;
  if (promptQueue.length) showPrompt(promptQueue.shift());
}
function optEl(o, onclick) {
  const card = o.cardId && lastState ? findCardInState(o.cardId) : null;
  const d = el("div", { class: "opt" + (card ? " withcard" : ""), onclick, onmouseenter: () => card && preview(card) });
  if (card) { const c = cardEl(card, lastState, { small: true }); c.onclick = null; d.append(c); }
  d.append(el("div", {}, o.label));
  return d;
}
function findCardInState(id) {
  for (const p of lastState.players) for (const z of ["hand", "battlefield", "graveyard", "exile", "command"]) {
    const c = p[z].find(c => c.id === id); if (c && !c.hidden) return c;
  }
  const si = lastState.stack.find(s => s.card && s.card.id === id);
  return si ? si.card : null;
}

function showPrompt(m) {
  if (promptOpen) { promptQueue.push(m); return; }
  promptOpen = true;
  const box = openModal();
  if (m.title) box.append(el("div", { class: "muted" }, m.title));
  box.append(el("div", { class: "mtitle" }, m.message || ""));
  const btns = el("div", { class: "mbtns" });

  switch (m.kind) {
    case "sideboard": sideboardPrompt(m, box, btns); break;
    case "message":
    case "reveal": {
      if (m.options) box.append(el("div", { class: "opts" }, m.options.map(o => optEl(o))));
      btns.append(el("button", { class: "primary", onclick: () => answer(m.id, {}) }, "OK"));
      break;
    }
    case "option": {
      if (m.cardId && lastState) { const c = findCardInState(m.cardId); if (c) { preview(c); } }
      m.buttons.forEach((b, i) => btns.append(el("button", { class: i === 0 ? "primary" : "", onclick: () => answer(m.id, { index: i }) }, b)));
      break;
    }
    case "choose": {
      const sel = new Set();
      const single = m.max === 1;
      const opts = el("div", { class: "opts" });
      const confirmBtn = el("button", { class: "primary" }, "Confirm");
      const update = () => { confirmBtn.disabled = sel.size < Math.max(m.min, 0) || sel.size > m.max; confirmBtn.textContent = `Confirm (${sel.size})`; };
      m.options.forEach((o, i) => {
        const d = optEl(o, () => {
          if (single && m.min >= 1) return answer(m.id, { indices: [i] });
          if (sel.has(i)) sel.delete(i); else { if (single) { sel.clear(); $$(".opt", opts).forEach(x => x.classList.remove("sel")); } sel.add(i); }
          d.classList.toggle("sel", sel.has(i)); update();
        });
        opts.append(d);
      });
      box.append(el("div", { class: "muted" }, m.min === m.max ? `Choose ${m.min}` : `Choose ${m.min}–${m.max}`), opts);
      if (!(single && m.min >= 1)) { confirmBtn.onclick = () => answer(m.id, { indices: [...sel] }); btns.append(confirmBtn); update(); }
      if (m.min === 0) btns.prepend(el("button", { onclick: () => answer(m.id, { indices: [] }) }, "None / cancel"));
      break;
    }
    case "number": {
      const inp = el("input", { type: "number", min: m.min, max: m.max, value: m.min });
      box.append(inp);
      btns.append(el("button", { class: "primary", onclick: () => answer(m.id, { value: Number(inp.value) }) }, "OK"));
      break;
    }
    case "input": {
      const inp = el("input", { type: m.numeric ? "number" : "text", value: m.initial || "" });
      box.append(inp);
      btns.append(el("button", { onclick: () => answer(m.id, { value: null }) }, "Cancel"),
        el("button", { class: "primary", onclick: () => answer(m.id, { value: inp.value }) }, "OK"));
      break;
    }
    case "order": {
      const order = m.options.map((_, i) => i);
      const list = el("div", {});
      const draw = () => {
        list.innerHTML = "";
        order.forEach((idx, pos) => list.append(el("div", { class: "dist", style: "grid-template-columns:1fr auto auto;margin:4px 0" },
          optEl(m.options[idx]),
          el("button", { disabled: pos === 0, onclick: () => { [order[pos - 1], order[pos]] = [order[pos], order[pos - 1]]; draw(); } }, "↑"),
          el("button", { disabled: pos === order.length - 1, onclick: () => { [order[pos + 1], order[pos]] = [order[pos], order[pos + 1]]; draw(); } }, "↓"))));
      };
      draw();
      box.append(el("div", { class: "muted" }, "First item = first / top"), list);
      btns.append(el("button", { class: "primary", onclick: () => answer(m.id, { indices: order }) }, "Confirm order"));
      break;
    }
    case "distribute": {
      const inputs = m.options.map((o, i) => el("input", { type: "number", min: 0, value: 0 }));
      // sensible default: lethal damage in order, remainder on the last target
      let left = m.amount;
      m.options.forEach((o, i) => {
        const want = m.lethal && m.lethal[i] != null ? Math.min(left, Math.max(m.lethal[i], 1)) : (i === m.options.length - 1 ? left : 0);
        inputs[i].value = want; left -= want;
      });
      if (left > 0) inputs[inputs.length - 1].value = Number(inputs[inputs.length - 1].value) + left;
      const sumEl = el("div", { class: "muted" });
      const upd = () => { const s = inputs.reduce((a, x) => a + Number(x.value || 0), 0); sumEl.textContent = `Assigned ${s} of ${m.amount}`; return s; };
      inputs.forEach(x => x.oninput = upd);
      box.append(el("div", { class: "dist" }, ...m.options.flatMap((o, i) => [el("div", {}, o.label + (m.lethal && m.lethal[i] != null ? ` (lethal: ${m.lethal[i]})` : "")), inputs[i]])), sumEl);
      upd();
      btns.append(el("button", { class: "primary", onclick: () => {
        if (upd() !== m.amount) return toast(`You must assign exactly ${m.amount}.`, "warn");
        answer(m.id, { amounts: inputs.map(x => Number(x.value || 0)) });
      } }, "Assign"));
      break;
    }
    case "piles": {
      const place = m.options.map(() => "top");
      const topRow = el("div", { class: "pile" }), secRow = el("div", { class: "pile" });
      const draw = () => {
        topRow.innerHTML = ""; secRow.innerHTML = "";
        place.forEach((p, i) => (p === "top" ? topRow : secRow).append(optEl(m.options[i], () => { place[i] = p === "top" ? "second" : "top"; draw(); })));
      };
      draw();
      box.append(el("div", { class: "muted" }, "Click a card to move it between piles. Left-to-right = top-to-bottom."),
        el("h3", {}, "Top"), topRow, el("h3", {}, m.pileName), secRow);
      btns.append(el("button", { class: "primary", onclick: () => answer(m.id, {
        top: place.map((p, i) => p === "top" ? i : -1).filter(i => i >= 0),
        second: place.map((p, i) => p === "second" ? i : -1).filter(i => i >= 0) }) }, "Done"));
      break;
    }
    default:
      box.append(el("pre", {}, JSON.stringify(m, null, 2)));
      btns.append(el("button", { onclick: () => answer(m.id, {}) }, "OK"));
  }
  box.append(btns);
}

// ------------------------------------------------------------------ phase stops
const PHASES = [["UPKEEP", "Upkeep"], ["DRAW", "Draw"], ["MAIN1", "Main 1"], ["COMBAT_BEGIN", "Beginning of combat"],
  ["COMBAT_DECLARE_ATTACKERS", "Declare attackers"], ["COMBAT_DECLARE_BLOCKERS", "Declare blockers"], ["COMBAT_DAMAGE", "Combat damage"],
  ["COMBAT_END", "End of combat"], ["MAIN2", "Main 2"], ["END_OF_TURN", "End step"]];
let stops = JSON.parse(localStorageGet("stops") || "null") || {
  mine: ["MAIN1", "COMBAT_DECLARE_BLOCKERS", "MAIN2"], theirs: ["COMBAT_DECLARE_ATTACKERS", "COMBAT_DECLARE_BLOCKERS", "END_OF_TURN"] };
function localStorageGet(k) { try { return localStorage.getItem(k); } catch { return null; } }
function localStorageSet(k, v) { try { localStorage.setItem(k, v); } catch { } }
function stopsDialog() {
  const box = openModal();
  const grid = el("div", { class: "dist", style: "grid-template-columns:1fr 90px 90px" }, el("b", {}, "Stop at…"), el("b", {}, "My turn"), el("b", {}, "Their turn"));
  const boxes = {};
  for (const [k, label] of PHASES) {
    boxes[k] = [el("input", { type: "checkbox", checked: stops.mine.includes(k) }), el("input", { type: "checkbox", checked: stops.theirs.includes(k) })];
    grid.append(el("div", {}, label), boxes[k][0], boxes[k][1]);
  }
  box.append(el("div", { class: "mtitle" }, "Phase stops"),
    el("p", { class: "muted" }, "You always get priority when something is on the stack. With an empty stack, the game only stops at the checked steps."), grid,
    el("div", { class: "mbtns" }, el("button", { onclick: closeModal }, "Cancel"), el("button", { class: "primary", onclick: () => {
      stops = { mine: PHASES.map(p => p[0]).filter(k => boxes[k][0].checked), theirs: PHASES.map(p => p[0]).filter(k => boxes[k][1].checked) };
      localStorageSet("stops", JSON.stringify(stops)); send({ type: "stops", ...stops }); closeModal();
    } }, "Save")));
}

// ------------------------------------------------------------------ history
async function loadGames() {
  const games = await api("/api/games");
  const list = $("#gameList"); list.innerHTML = "";
  if (!games.length) list.append(el("p", { class: "muted" }, "No finished games yet."));
  games.forEach(g => list.append(el("div", { class: "deckrow", onclick: () => openGame(g.id) },
    el("span", { class: "nm" }, `${g.playerDeck} vs ${g.opponentDeck}`),
    el("span", { class: "pill " + (g.winner === "You" ? "yes" : "no") }, g.winner === "You" ? "Won" : "Lost"),
    el("span", { class: "pill" }, g.difficulty), el("span", { class: "pill" }, `${g.turns} turns`))));
}
async function openGame(id) {
  const g = await api("/api/games/" + encodeURIComponent(id));
  const box = $("#gameDetail"); box.innerHTML = "";
  box.append(el("p", {}, el("b", {}, `${g.playerDeck.name} vs ${g.opponentDeck.name}`), ` — ${g.format}, ${g.difficulty}. Winner: ${g.winner}. ${g.turns} turns.`),
    coachBox(id),
    el("h3", {}, "Your decisions"), el("pre", {}, (g.decisions || []).map(d => `T${d.turn} ${d.phase || ""} — ${d.action}: ${typeof d.detail === "string" ? d.detail : JSON.stringify(d.detail)}`).join("\n")),
    el("h3", {}, "Full game log"), el("pre", {}, (g.log || []).join("\n")));
}

// ------------------------------------------------------------------ coach
function coachBox(id) {
  const box = el("div", { class: "coach" });
  const body = el("div", { class: "coachbody" });
  const btn = el("button", { class: "primary" }, "Coach me on this game");
  // when the built-in coach is the default but an API key is set, offer a one-off deeper Claude review
  const deep = el("button", { class: "hidden" }, "Deeper review with Claude (uses API)");
  if (portalSettings.hasApiKey && portalSettings.engine !== "claude") deep.classList.remove("hidden");
  const run = async (regenerate, engine) => {
    btn.disabled = deep.disabled = true;
    body.innerHTML = ""; body.append(el("p", { class: "muted" }, engine === "claude" || portalSettings.engine === "claude" && portalSettings.hasApiKey
      ? "Claude is reviewing your game… this can take a minute or two." : "Reviewing your game…"));
    try {
      const qs = new URLSearchParams();
      if (regenerate) qs.set("regenerate", "true");
      if (engine) qs.set("engine", engine);
      const r = await api(`/api/games/${encodeURIComponent(id)}/coach${qs.toString() ? "?" + qs : ""}`, { method: "POST" });
      show(r.review);
    } catch (e) { body.innerHTML = ""; body.append(el("p", { class: "msg err" }, e.message)); }
    btn.disabled = deep.disabled = false;
  };
  const show = md => {
    body.innerHTML = markdown(md);
    btn.textContent = "Regenerate review"; btn.onclick = () => run(true);
  };
  btn.onclick = () => run(false);
  deep.onclick = () => run(true, "claude");
  box.append(el("div", { class: "mbtns", style: "justify-content:flex-start" }, btn, deep), body);
  api(`/api/games/${encodeURIComponent(id)}/coach`).then(r => show(r.review)).catch(() => {});
  return box;
}

// small, safe Markdown renderer for coach output (headings, lists, bold/italic, code, paragraphs)
function markdown(md) {
  const esc = s => s.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
  const inline = s => esc(s).replace(/`([^`]+)`/g, "<code>$1</code>").replace(/\*\*([^*]+)\*\*/g, "<b>$1</b>").replace(/(^|[^*])\*([^*]+)\*/g, "$1<i>$2</i>").replace(/_([^_]+)_/g, "<i>$1</i>");
  let html = "", list = null;
  const close = () => { if (list) { html += `</${list}>`; list = null; } };
  for (const line of md.split(/\r?\n/)) {
    let m;
    if ((m = line.match(/^(#{1,4})\s+(.*)/))) { close(); const n = Math.min(4, m[1].length + 1); html += `<h${n}>${inline(m[2])}</h${n}>`; }
    else if ((m = line.match(/^\s*[-*]\s+(.*)/))) { if (list !== "ul") { close(); html += "<ul>"; list = "ul"; } html += `<li>${inline(m[1])}</li>`; }
    else if ((m = line.match(/^\s*\d+[.)]\s+(.*)/))) { if (list !== "ol") { close(); html += "<ol>"; list = "ol"; } html += `<li>${inline(m[1])}</li>`; }
    else if (!line.trim()) close();
    else { close(); html += `<p>${inline(line)}</p>`; }
  }
  close();
  return html;
}

showTab("decks");
