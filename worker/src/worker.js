/**
 * abah2jer gatekeeper Worker — access codes, 1 device per code, auto-merged catalogue
 *   GET /playlist?code=CODE&device=DEV   -> user's M3U = catalog.json (private) + every .m3u in X001 (public)
 *   GET /playlist?...&part=N             -> one part of it; the #EXTM3U line says x-abah2jer-parts="COUNT"
 *   GET /play/<id>.<ext>?code=CODE&device=DEV -> checks code+device, 302 to the real stream.
 *        <id> is the channel itself, sealed (AES-GCM): "s" + its stream address, headers and
 *        group. /play only opens it, so a tap never reads or searches the lists (that ran past the
 *        Worker's CPU limit on big lists: HTTP 503, error 1102). Older 16-character ids still work
 *        through the old lookup.
 *        <ext> matches the real stream (.mpd for DASH, .m3u8 for HLS, .ts / .mp4, or none when
 *        unknown) so players pick the right format. Only the redirect goes through the Worker:
 *        the player fetches the manifest and every segment straight from the origin and decrypts
 *        ClearKey itself.
 *   GET /play/<id>.<ext>?code=…&device=…&web=1 -> for the web player only: 302 to /w/<token>/…,
 *        a relay through this Worker for origins a web page can't read directly (no CORS, or
 *        a User-Agent / Referer / Cookie the browser can't send). The Android app never uses it.
 *        Add &seg=direct to relay only the manifests: segments then load straight from the origin
 *        (far fewer Worker requests; works when only the manifest needs headers or blocks CORS).
 *   GET /w/<token>/<origin path>    -> fetches from the origin sealed in <token> (AES-GCM, expires
 *        with the play token), with that channel's headers; HLS and DASH manifests are rewritten
 *        so every reference (or, with seg=direct, every playlist) comes back through /w/.
 *        Segments stream straight through.
 * Channel extras are kept from the source playlists and written back out unchanged:
 *   #KODIPROP lines (manifest type, ClearKey licence keys, stream headers…),
 *   #EXTVLCOPT http-user-agent / http-referrer / http-origin, #EXTHTTP, and |Header=… suffixes.
 *   GET /signin?code=CODE&device=DEV     -> checks a code at sign-in (and binds it to the device, as
 *        /playlist would) without building the playlist. Always HTTP 200 with JSON:
 *        {"ok":true,"name":…} or {"ok":false,"reason":"invalid"|"in_use"|"missing"|"server"}
 *   GET /theatre?code=CODE&device=DEV    -> Home Theatre's preloaded add-on for a signed-in code:
 *        {"manifest":"https://…/manifest.json"} (THEATRE_MANIFEST secret, else Torrentio, or the user's own "theatre"
 *        in users.json; "theatre": false = none), or {"manifest":""}
 *   GET /reset?code=CODE&admin=ADMIN_KEY -> clears a code's device binding
 *   GET /codes                           -> admin page (asks for ADMIN_PANEL_KEY): every code in
 *        users.json, used or not, first used, last seen; can clear a code's device
 *   POST /codes/data, /codes/reset       -> what that page calls, with the key in X-Admin-Key
 *   GET /update                          -> the app's latest release as JSON (version, name, plain
 *        notes, size, sha256, apk link on this Worker). Read from the app repo's releases here on
 *        the server, so the app never talks to GitHub and the repo can be private (set APP_GH_TOKEN).
 *   GET /apk                             -> the latest release's APK, streamed through this Worker
 *   GET /debug                           -> temporary health check (no secrets)
 * YouTube links pass straight through to the app; everything else goes through /play (hidden/signed).
 */

import PLAYER_HTML from "./player.html";
import CODES_HTML from "./codes.html";

const TOKEN_TTL_SECONDS = 6 * 60 * 60;
// The X001 lists are served in parts so no single request runs past the Worker's CPU limit
// (when it does, Cloudflare answers HTTP 503). A part holds about PART_BYTES of source M3U;
// a list bigger than that is cut into several parts at channel boundaries.
const PART_BYTES = 256 * 1024;
// Apps that don't ask for parts get everything in one reply while it stays this small,
// and only part 0 beyond that (some channels missing beats a 503).
const LEGACY_MAX_BYTES = 800 * 1024;
// How far past a cut point to read to finish the channel that straddles it.
const LOOKAHEAD_BYTES = 64 * 1024;
// How often a code's "last seen" time is refreshed (one KV write per code at most this often).
const SEEN_EVERY_MS = 6 * 60 * 60 * 1000;

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    try {
      if (url.pathname === "/log" && request.method === "POST") return clientLog(request);
      if (url.pathname.startsWith("/w/") && (request.method === "GET" || request.method === "HEAD")) {
        return relay(request, url, env);
      }
      if (url.pathname === "/codes/data" && request.method === "POST") return codesData(request, env);
      if (url.pathname === "/codes/reset" && request.method === "POST") return codesReset(request, env);
      if (request.method !== "GET" && request.method !== "HEAD") return text("Method not allowed", 405);
      if (url.pathname === "/reset") return reset(url, env);
      if (url.pathname === "/codes") {
        return new Response(CODES_HTML, { headers: { "Content-Type": "text/html; charset=utf-8",
          "Cache-Control": "no-store", "X-Robots-Tag": "noindex", "Referrer-Policy": "no-referrer" } });
      }
      if (url.pathname === "/signin") return signin(url, env);
      if (url.pathname === "/theatre") return theatre(url, env);
      if (url.pathname === "/playlist") return playlist(url, env);
      if (url.pathname === "/update") return updateInfo(url, env);
      if (url.pathname === "/apk") return apkDownload(request, env);
      // the extension is only a hint for players: any of these (or none) reaches the same channel
      const m = url.pathname.match(/^\/play\/([A-Za-z0-9_-]+)(?:\.(?:m3u8|mpd|ts|mp4))?$/);
      if (m) return play(m[1], url, env);
      if (url.pathname === "/" || url.pathname === "/app" || url.pathname === "/index.html") {
        return new Response(PLAYER_HTML, { headers: { "Content-Type": "text/html; charset=utf-8" } });
      }
      return text("Not found", 404);
    } catch (e) {
      log("error", { path: url.pathname, msg: String((e && e.message) || e) });
      return text("Error: " + (e && e.message ? e.message : e), 500);
    }
  },
};

function log(event, data) {
  try { console.log(JSON.stringify({ t: new Date().toISOString(), event, ...data })); }
  catch (e) { console.log(event); }
}

async function clientLog(request) {
  let body = {};
  try { body = await request.json(); } catch (e) { /* ignore */ }
  log("client", { ...body });
  return new Response(null, { status: 204 });
}

async function authorize(url, env) {
  const code = (url.searchParams.get("code") || "").trim();
  const device = (url.searchParams.get("device") || "").trim();
  if (!code || !device) { log("auth_missing", {}); return { error: text("Sign in required", 401) }; }
  const users = await loadJson(env, env.GH_USERS_PATH || "users.json");
  const user = (Array.isArray(users) ? users : []).find((u) => u && u.code === code && u.active !== false);
  if (!user) { log("auth_invalid", { code }); return { error: text("Invalid or disabled code", 403) }; }
  if (!env.BINDINGS) return { error: text("Server not configured (no device store)", 500) };
  const key = "bind:" + code;
  const { value: bound, metadata } = await env.BINDINGS.getWithMetadata(key);
  const now = Date.now();
  if (!bound) {
    await env.BINDINGS.put(key, device, { metadata: { first: now, seen: now } });
    log("auth_newdevice", { code });
  } else if (bound !== device) {
    log("auth_conflict", { code });
    return { error: text("This code is already in use on another device.", 403) };
  } else if (!metadata || !(now - (metadata.seen || 0) < SEEN_EVERY_MS)) {
    // "last seen" for /codes, written at most every few hours per code to stay within KV's write limits
    await env.BINDINGS.put(key, device, { metadata: { first: (metadata && metadata.first) || 0, seen: now } });
  }
  return { user };
}

/** Sign-in check for the app: same rules as /playlist (and claims the code for this device), no list. */
async function signin(url, env) {
  const auth = await authorize(url, env);
  let body;
  if (!auth.error) {
    log("signin", { code: auth.user.code, name: auth.user.name });
    body = { ok: true, name: auth.user.name || "" };
  } else {
    const st = auth.error.status;
    const msg = await auth.error.text();
    const reason = st === 401 ? "missing" : st === 403 && /another device/.test(msg) ? "in_use" : st === 403 ? "invalid" : "server";
    body = { ok: false, reason };
  }
  return new Response(JSON.stringify(body), {
    headers: { "Content-Type": "application/json", "Cache-Control": "no-store" },
  });
}

/**
 * Home Theatre's add-on when no THEATRE_MANIFEST secret is set: Torrentio, which is public and needs no
 * account. Most shared first, no 4K, remuxes or cam copies, and up to 5 GB, so TV boxes can hold it.
 */
const DEFAULT_THEATRE = "https://torrentio.strem.fun/sort=seeders%7Cqualityfilter=4k,brremux,hdrall,dolbyvision,threed,scr,cam,unknown%7Csizefilter=5GB/manifest.json";

/**
 * Home Theatre's preloaded add-on. A THEATRE_MANIFEST or per-user link can be a login (it opens the debrid/Usenet account
 * set up in it), so it's a secret here, given only to signed-in codes and never logged.
 */
async function theatre(url, env) {
  const auth = await authorize(url, env);
  if (auth.error) return auth.error;
  const own = auth.user.theatre;
  const manifest = own === false ? "" : String(own || env.THEATRE_MANIFEST || DEFAULT_THEATRE).trim();
  return new Response(JSON.stringify({ manifest }), {
    headers: { "Content-Type": "application/json", "Cache-Control": "no-store" },
  });
}

/**
 * The channel groups to serve. `part` null: everything (one reply). Otherwise only that part:
 * part 0 has catalog.json plus the first X001 slices, later parts only X001 slices.
 */
async function loadGroups(env, plan, part) {
  const groups = [];
  if (part == null || part === 0) {
    try {
      const catalog = await loadJson(env, env.GH_CATALOG_PATH || "catalog.json");
      for (const g of (catalog && catalog.groups) || []) {
        const channels = (g.channels || []).filter((c) => c && c.name && (c.url || c.uid));
        if (channels.length) groups.push({ id: g.id || slug(g.name || "lessons"), name: g.name || "", channels });
      }
    } catch (e) { /* catalog optional */ }
  }
  const slices = part == null ? plan.parts.flat() : plan.parts[part] || [];
  for (const g of await loadRepoM3uGroups(env, slices)) groups.push(g);
  return groups;
}

/**
 * Which X001 lists (and which byte ranges of them) go in which part.
 * { parts: [[{ path, size, start, end }]], total } — `end` exclusive, a cut point not yet
 * moved to a channel boundary (readSlice does that).
 */
async function repoPlan(env) {
  const owner = env.X001_OWNER, repo = env.X001_REPO, branch = env.X001_BRANCH || "main";
  const plan = { parts: [[]], total: 0 };
  if (!owner || !repo) return plan;
  let files = [];
  try {
    const r = await fetch(`https://api.github.com/repos/${owner}/${repo}/git/trees/${branch}?recursive=1`,
      { headers: { "User-Agent": "abah2jer-worker", Accept: "application/vnd.github+json" }, cf: { cacheTtl: 60, cacheEverything: true } });
    if (!r.ok) return plan;
    const tree = await r.json();
    files = (tree.tree || [])
      .filter((t) => t.type === "blob" && /\.m3u8?$/i.test(t.path))
      .map((t) => ({ path: t.path, size: Number(t.size) || 0 }))
      .sort((a, b) => (a.path < b.path ? -1 : a.path > b.path ? 1 : 0));
  } catch (e) { return plan; }
  // X001_ONLY (e.g. "TV.m3u", the arranged library built from every other list): serve just that
  // file, so channels aren't listed twice. When it's missing from the repo, every list is served.
  const only = String(env.X001_ONLY || "").trim();
  if (only) {
    const one = files.filter((f) => f.path === only);
    if (one.length) files = one;
    else log("x001_only_missing", { only });
  }
  const slices = [];
  for (const f of files) {
    plan.total += f.size;
    if (f.size <= PART_BYTES) { slices.push({ path: f.path, size: f.size, start: 0, end: f.size }); continue; }
    for (let at = 0; at < f.size; at += PART_BYTES) {
      slices.push({ path: f.path, size: f.size, start: at, end: Math.min(f.size, at + PART_BYTES) });
    }
  }
  // pack slices into parts of about PART_BYTES each, in order
  let used = 0;
  for (const sl of slices) {
    const len = sl.end - sl.start;
    const cur = plan.parts[plan.parts.length - 1];
    if (cur.length && used + len > PART_BYTES) { plan.parts.push([sl]); used = len; }
    else { cur.push(sl); used += len; }
  }
  return plan;
}

async function loadRepoM3uGroups(env, slices) {
  const owner = env.X001_OWNER, repo = env.X001_REPO, branch = env.X001_BRANCH || "main";
  const byName = new Map();
  for (const sl of slices) {
    let body;
    try {
      body = await readSlice(`https://raw.githubusercontent.com/${owner}/${repo}/${branch}/${sl.path}`, sl);
    } catch (e) { log("repo_m3u_error", { path: sl.path, msg: String((e && e.message) || e) }); continue; }
    if (body == null) continue;
    const fileName = sl.path.replace(/^.*\//, "").replace(/\.m3u8?$/i, "");
    for (const ch of parseM3u(body, fileName)) {
      const gname = ch.group || fileName;
      if (!byName.has(gname)) byName.set(gname, { id: slug(gname), name: gname, channels: [] });
      // which X001 file: the app treats one link in two files as one stream. A row of the arranged
      // library (TV.m3u) names the list it was taken from in x-src, so the app sees the same as before.
      ch.list = ch.src || sl.path;
      delete ch.src;
      byName.get(gname).channels.push(ch);
    }
  }
  return [...byName.values()];
}

/**
 * The text of one slice of a list. A whole file is fetched as is. A slice of a big file is fetched
 * with a Range request and both ends are moved to channel boundaries, so every channel lands in
 * exactly one slice: see channelBoundary.
 */
async function readSlice(fileUrl, sl) {
  const whole = sl.start === 0 && sl.end >= sl.size;
  const headers = { "User-Agent": "abah2jer-worker" };
  const fetchTo = Math.min(sl.size, sl.end + LOOKAHEAD_BYTES);
  if (!whole) headers.Range = `bytes=${sl.start}-${fetchTo - 1}`;
  const r = await fetch(fileUrl, { headers, cf: { cacheTtl: 60, cacheEverything: true } });
  if (!r.ok) return null;
  if (whole) return r.text();
  let buf = new Uint8Array(await r.arrayBuffer());
  let base = sl.start;
  if (r.status !== 206) { // server ignored the range: we have the whole file
    base = 0;
  }
  const from = channelBoundary(buf, base, sl.start, sl.size);
  const to = channelBoundary(buf, base, sl.end, sl.size);
  if (from == null || to == null || to <= from) return "";
  return new TextDecoder().decode(buf.subarray(from - base, to - base));
}

/**
 * Where the channel that a cut at byte `pos` falls in ends: skip the rest of the line holding
 * `pos`, then go past the next stream address (a line that isn't a # tag). Each side of a cut
 * works this out from the same bytes, so the slice before and the slice after agree.
 * `buf` holds the file from byte `base`. Returns an absolute byte offset, or null if `buf`
 * ends first.
 */
function channelBoundary(buf, base, pos, fileSize) {
  if (pos <= 0) return 0;
  if (pos >= fileSize) return fileSize;
  let i = pos - base;
  if (i < 0) return null;
  const n = buf.length;
  const atEnd = base + n >= fileSize;
  while (i < n && buf[i] !== 10) i++; // rest of the current line
  if (i >= n) return atEnd ? fileSize : null;
  i++;
  while (i < n) {
    let j = i;
    while (j < n && buf[j] !== 10) j++;
    let k = i;
    while (k < j && (buf[k] === 32 || buf[k] === 9 || buf[k] === 13)) k++;
    if (k < j && buf[k] !== 35 /* # */) return j < n ? base + j + 1 : atEnd ? fileSize : null;
    i = j + 1;
  }
  return atEnd ? fileSize : null;
}

// =====================================================================================
// Reading source playlists
// =====================================================================================

/**
 * Channels from an M3U playlist, with everything a player needs to open them:
 *   { name, url, group, logo, tvgId, chno, headers: {Header: value}, kodiprops: [[key, value]] }
 * `url` is the bare stream address (|Header=… suffixes moved into `headers`).
 *
 * #KODIPROP / #EXTVLCOPT / #EXTHTTP lines may come before or after #EXTINF: everything up to the
 * stream address belongs to that channel.
 */
function parseM3u(body, defaultGroup) {
  const out = [];
  let cur = newEntry();
  for (const raw of String(body).split(/\r?\n/)) {
    const line = raw.trim();
    if (!line) continue;
    const upper = line.toUpperCase();
    if (upper.startsWith("#EXTINF")) {
      readExtinf(line, cur);
    } else if (upper.startsWith("#KODIPROP:")) {
      const prop = line.slice("#KODIPROP:".length);
      const eq = prop.indexOf("=");
      if (eq > 0) cur.kodiprops.push([prop.slice(0, eq).trim(), prop.slice(eq + 1).trim()]);
    } else if (upper.startsWith("#EXTVLCOPT:")) {
      readVlcOpt(line.slice("#EXTVLCOPT:".length), cur.headers);
    } else if (upper.startsWith("#EXTHTTP:")) {
      try {
        const h = JSON.parse(line.slice("#EXTHTTP:".length));
        for (const [k, v] of Object.entries(h || {})) setHeader(cur.headers, k, v);
      } catch (e) { /* not JSON: ignore */ }
    } else if (!line.startsWith("#")) {
      if (cur.name !== null) {
        const { url, headers } = splitPipeHeaders(line);
        Object.assign(cur.headers, headers); // the link's own |Header= suffix wins
        out.push({
          name: cur.name,
          url,
          group: cur.group || defaultGroup,
          logo: cur.logo || undefined,
          tvgId: cur.tvgId || undefined,
          chno: cur.chno || undefined,
          src: cur.src || undefined,
          headers: cur.headers,
          kodiprops: normalizeKodiProps(cur.kodiprops),
        });
      }
      cur = newEntry(); // the next channel starts clean
    }
  }
  return out;
}

function newEntry() {
  return { name: null, group: null, logo: null, tvgId: null, chno: null, src: null, headers: {}, kodiprops: [] };
}

function readExtinf(line, cur) {
  // the name follows the first comma that's outside quoted attributes
  let inQuote = false, comma = -1;
  for (let i = 0; i < line.length; i++) {
    if (line[i] === '"') inQuote = !inQuote;
    else if (line[i] === "," && !inQuote) { comma = i; break; }
  }
  cur.name = comma >= 0 ? line.slice(comma + 1).trim() : "";
  const head = comma >= 0 ? line.slice(0, comma) : line;
  const attrs = {};
  for (const m of head.matchAll(/([A-Za-z0-9_-]+)="([^"]*)"/g)) attrs[m[1].toLowerCase()] = m[2];
  cur.group = attrs["group-title"] || null;
  cur.logo = attrs["tvg-logo"] || null;
  cur.tvgId = attrs["tvg-id"] || null;
  cur.chno = attrs["tvg-chno"] || null;
  cur.src = attrs["x-src"] || null;
  if (attrs["user-agent"] || attrs["http-user-agent"]) setHeader(cur.headers, "User-Agent", attrs["http-user-agent"] || attrs["user-agent"]);
  if (attrs["http-referrer"] || attrs["http-referer"]) setHeader(cur.headers, "Referer", attrs["http-referrer"] || attrs["http-referer"]);
  if (attrs["http-origin"]) setHeader(cur.headers, "Origin", attrs["http-origin"]);
}

/** #EXTVLCOPT:http-user-agent=… / http-referrer=… / http-origin=… / http-cookie=… */
function readVlcOpt(opt, headers) {
  const eq = opt.indexOf("=");
  if (eq <= 0) return;
  const key = opt.slice(0, eq).trim().toLowerCase();
  const value = opt.slice(eq + 1).trim();
  const name = { "http-user-agent": "User-Agent", "http-referrer": "Referer", "http-referer": "Referer",
    "http-origin": "Origin", "http-cookie": "Cookie" }[key];
  if (name) setHeader(headers, name, value);
}

/** "https://x/a.mpd|User-Agent=Foo&Referer=https%3A%2F%2Fy%2F" -> { url, headers } */
function splitPipeHeaders(line) {
  const bar = line.indexOf("|");
  if (bar < 0) return { url: line.trim(), headers: {} };
  const url = line.slice(0, bar).trim();
  const headers = {};
  for (const part of line.slice(bar + 1).split(/[&|]/)) {
    const eq = part.indexOf("=");
    if (eq <= 0) continue;
    let value = part.slice(eq + 1).trim();
    try { value = decodeURIComponent(value); } catch (e) { /* keep as written */ }
    setHeader(headers, part.slice(0, eq).trim(), value);
  }
  return { url, headers };
}

/** Stores a header under its usual spelling, so "user-agent" and "User-Agent" are one header. */
function setHeader(headers, name, value) {
  if (!name || value == null || String(value).trim() === "") return;
  const lower = String(name).trim().toLowerCase();
  const canonical = { "user-agent": "User-Agent", referer: "Referer", referrer: "Referer",
    origin: "Origin", cookie: "Cookie" }[lower] || String(name).trim();
  for (const k of Object.keys(headers)) if (k.toLowerCase() === canonical.toLowerCase()) delete headers[k];
  headers[canonical] = oneLine(value);
}

// =====================================================================================
// ClearKey licence keys
// =====================================================================================

/** Keeps every #KODIPROP; a ClearKey licence key written as JSON becomes kid:key (hex). */
function normalizeKodiProps(props) {
  const type = (props.find(([k]) => k.toLowerCase().endsWith(".license_type")) || [, ""])[1].toLowerCase();
  return props.map(([k, v]) => {
    if (!k.toLowerCase().endsWith(".license_key")) return [k, oneLine(v)];
    const isClearKey = type.includes("clearkey") || type === "org.w3.clearkey" || v.trim().startsWith("{");
    return [k, isClearKey ? normalizeClearKey(v) : oneLine(v)];
  });
}

/**
 * ClearKey key material as "kid:key" in lower-case hex, the form every ExoPlayer-based client reads.
 * Accepts {"keys":[{"kid":"<b64url>","k":"<b64url>"}]}, {"<kid>":"<key>"} and kid:key (hex or base64).
 * Several keys in JSON stay JSON (one kid:key pair can't hold them; abah2jer reads the JSON form).
 * A licence-server address, or anything not understood, is passed through unchanged.
 */
function normalizeClearKey(value) {
  const v = String(value).trim();
  if (/^https?:\/\//i.test(v)) return oneLine(v);
  let pairs = null;
  if (v.startsWith("{")) {
    try {
      const j = JSON.parse(v);
      if (Array.isArray(j.keys)) pairs = j.keys.map((x) => [x && x.kid, x && x.k]);
      else pairs = Object.entries(j);
    } catch (e) { return oneLine(v); }
  } else {
    const colon = v.indexOf(":");
    if (colon > 0) pairs = [[v.slice(0, colon), v.slice(colon + 1)]];
  }
  if (!pairs || pairs.length === 0) return oneLine(v);
  const hexPairs = pairs.map(([kid, key]) => [toHex(kid), toHex(key)]);
  if (hexPairs.some(([kid, key]) => !kid || !key)) return oneLine(v);
  if (hexPairs.length > 1) return oneLine(v);
  return `${hexPairs[0][0]}:${hexPairs[0][1]}`;
}

/** 16-byte id or key, given as hex (with or without dashes / 0x) or base64 / base64url, as hex. */
function toHex(s) {
  if (typeof s !== "string") return null;
  let t = s.trim().replace(/^0x/i, "");
  const hex = t.replace(/-/g, "");
  if (/^[0-9a-fA-F]{32}$/.test(hex)) return hex.toLowerCase();
  try {
    t = t.replace(/-/g, "+").replace(/_/g, "/");
    while (t.length % 4) t += "=";
    const bin = atob(t);
    if (bin.length !== 16) return null;
    return [...bin].map((c) => c.charCodeAt(0).toString(16).padStart(2, "0")).join("");
  } catch (e) {
    return null;
  }
}

function oneLine(v) { return String(v).replace(/[\r\n]+/g, " ").trim(); }

// =====================================================================================
// What a channel is: format, headers, properties (source playlists and catalog.json alike)
// =====================================================================================

/**
 * Everything needed to publish a channel. catalog.json channels may set, besides url/uid:
 *   "headers": {"User-Agent": "…"}, "userAgent", "referrer", "origin",
 *   "kodiprop": ["inputstream.adaptive.license_type=clearkey", …] and "licenseKey": "kid:key".
 */
function describe(ch) {
  if (ch.uid) return { url: null, kind: "m3u8", headers: {}, kodiprops: [] }; // Cloudflare Stream is HLS
  const { url, headers: pipe } = splitPipeHeaders(String(ch.url || ""));
  const headers = { ...(ch.headers || {}) };
  if (ch.userAgent) setHeader(headers, "User-Agent", ch.userAgent);
  if (ch.referrer) setHeader(headers, "Referer", ch.referrer);
  if (ch.origin) setHeader(headers, "Origin", ch.origin);
  for (const [k, v] of Object.entries(pipe)) setHeader(headers, k, v);
  let kodiprops = Array.isArray(ch.kodiprops) ? ch.kodiprops : [];
  if (Array.isArray(ch.kodiprop)) {
    kodiprops = kodiprops.concat(ch.kodiprop.map((p) => {
      const eq = String(p).indexOf("=");
      return eq > 0 ? [String(p).slice(0, eq).trim(), String(p).slice(eq + 1).trim()] : null;
    }).filter(Boolean));
  }
  if (ch.licenseKey && !kodiprops.some(([k]) => k.toLowerCase().endsWith(".license_key"))) {
    if (!kodiprops.some(([k]) => k.toLowerCase().endsWith(".license_type"))) {
      kodiprops.push(["inputstream.adaptive.license_type", "clearkey"]);
    }
    kodiprops.push(["inputstream.adaptive.license_key", ch.licenseKey]);
  }
  kodiprops = normalizeKodiProps(kodiprops);
  return { url, kind: streamKind(url, kodiprops), headers, kodiprops };
}

/** "mpd", "m3u8", "ts", "mp4" or "" (unknown: no extension, so the player looks at the bytes). */
function streamKind(url, kodiprops) {
  const mt = ((kodiprops || []).find(([k]) => k.toLowerCase().endsWith(".manifest_type")) || [, ""])[1].toLowerCase();
  if (mt === "mpd" || mt === "dash") return "mpd";
  if (mt === "hls") return "m3u8";
  let path = "", query = "";
  try { const u = new URL(url); path = u.pathname.toLowerCase(); query = u.search.toLowerCase(); }
  catch (e) { path = String(url).toLowerCase(); }
  if (path.endsWith(".mpd")) return "mpd";
  if (path.endsWith(".m3u8")) return "m3u8";
  if (path.endsWith(".ts")) return "ts";
  if (path.endsWith(".mp4")) return "mp4";
  if (/[?&](format|output|type)=(mpd|dash)\b/.test(query) || path.includes("/dash/")) return "mpd";
  if (/[?&](format|output|type)=(m3u8|hls)\b/.test(query) || path.includes("/hls/")) return "m3u8";
  return "";
}

/** The #KODIPROP / #EXTVLCOPT / #EXTHTTP lines that go between #EXTINF and the link. */
function channelTagLines(info) {
  const lines = [];
  for (const [k, v] of info.kodiprops) lines.push(`#KODIPROP:${k}=${v}`);
  const rest = {};
  for (const [k, v] of Object.entries(info.headers)) {
    if (k === "User-Agent") lines.push(`#EXTVLCOPT:http-user-agent=${v}`);
    else if (k === "Referer") lines.push(`#EXTVLCOPT:http-referrer=${v}`);
    else if (k === "Origin") lines.push(`#EXTVLCOPT:http-origin=${v}`);
    else rest[k] = v; // Cookie and anything else
  }
  if (Object.keys(rest).length) lines.push(`#EXTHTTP:${JSON.stringify(rest)}`);
  return lines;
}

function allowedFilter(user) {
  if (!user || !Array.isArray(user.lists) || user.lists.includes("*")) return null;
  return new Set(user.lists);
}

function isYouTube(u) {
  return /(^https?:\/\/)?([a-z0-9-]+\.)*(youtube\.com|youtu\.be)\//i.test(u || "");
}

/** ?part=N asked for, or null. */
function partParam(url) {
  const p = url.searchParams.get("part");
  if (p == null || !/^\d{1,4}$/.test(p)) return null;
  return Number(p);
}

async function playlist(url, env) {
  const auth = await authorize(url, env);
  if (auth.error) return auth.error;
  const plan = await repoPlan(env);
  const asked = partParam(url);
  let part = asked;
  if (part == null && plan.total > LEGACY_MAX_BYTES) {
    part = 0; // an app from before parts: give it what fits rather than a 503
    log("playlist_legacy_part0", { total: plan.total, parts: plan.parts.length });
  }
  if (part != null && part >= plan.parts.length) return text("No such part", 404);
  const groups = await loadGroups(env, plan, part);
  const allowed = allowedFilter(auth.user);
  const code = encodeURIComponent(url.searchParams.get("code") || "");
  const device = encodeURIComponent(url.searchParams.get("device") || "");
  const base = url.origin;
  // apps that ask for parts read how many there are from the header line
  const lines = [asked != null ? `#EXTM3U x-abah2jer-parts="${plan.parts.length}"` : "#EXTM3U"];
  const partArg = part != null ? `&part=${part}` : "";
  for (const g of groups) {
    if (allowed && !allowed.has(g.id)) continue;
    for (const ch of g.channels) {
      if (!ch || !ch.name || (!ch.url && !ch.uid)) continue;
      const logo = ch.logo ? ` tvg-logo="${attr(ch.logo)}"` : "";
      const tvgId = ch.tvgId ? ` tvg-id="${attr(ch.tvgId)}"` : "";
      const chno = ch.chno ? ` tvg-chno="${attr(ch.chno)}"` : "";
      if (ch.url && isYouTube(ch.url)) {
        lines.push(`#EXTINF:-1${tvgId}${chno} group-title="${attr(g.name || "")}"${logo},${oneLine(ch.name)}`);
        lines.push(cleanUrl(ch.url));
      } else {
        const info = describe(ch);
        // same stream under another token/referer/http(s): one x-stream value, so the app shows one row
        const stream = (info.url ? ` x-stream="${(await sha256hex(streamKey(info.url))).slice(0, 16)}"` : "")
          + ` x-list="${attr(ch.list || "catalog")}"`;
        lines.push(`#EXTINF:-1${tvgId}${chno}${stream} group-title="${attr(g.name || "")}"${logo},${oneLine(ch.name)}`);
        lines.push(...channelTagLines(info));
        const id = (await sealPlayId(ch, g.id, info, env)) || (await channelId(ch));
        const ext = info.kind ? "." + info.kind : "";
        lines.push(`${base}/play/${encodeURIComponent(id)}${ext}?code=${code}&device=${device}${partArg}`);
      }
    }
  }
  log("playlist", { code: auth.user.code, name: auth.user.name, part, channels: lines.filter((l) => !l.startsWith("#")).length });
  return new Response(lines.join("\n") + "\n", {
    headers: { "Content-Type": "application/vnd.apple.mpegurl; charset=utf-8", "Cache-Control": "no-store" },
  });
}

function attr(s) { return String(s).replace(/"/g, "'").replace(/[\r\n]/g, " "); }

async function play(id, url, env) {
  const auth = await authorize(url, env);
  if (auth.error) return auth.error;
  if (id.startsWith("s")) {
    // a sealed link: everything needed is in it, so no list is read
    const sealed = await openPlayId(id, env);
    if (!sealed) { log("play_badlink", {}); return text("This link is out of date. Refresh the playlist.", 404); }
    const allowed = allowedFilter(auth.user);
    if (allowed && !allowed.has(sealed.g)) return text("Not found", 404);
    const ch = sealed.s ? { uid: sealed.s, name: sealed.n || "" } : { url: sealed.u, headers: sealed.h || {}, name: sealed.n || "" };
    return redirectTo(ch, url, auth, env);
  }
  const plan = await repoPlan(env);
  const allowed = allowedFilter(auth.user);
  // the link names its part; links from before parts are looked up part by part
  const asked = partParam(url);
  const order = asked != null && asked < plan.parts.length
    ? [asked, ...plan.parts.map((_, i) => i).filter((i) => i !== asked)]
    : plan.parts.map((_, i) => i);
  for (const part of order) {
    const found = await findChannel(id, await loadGroups(env, plan, part), allowed, auth, url, env);
    if (found) return found;
  }
  log("play_notfound", { id });
  return text("Not found", 404);
}

async function findChannel(id, groups, allowed, auth, url, env) {
  for (const g of groups) {
    if (allowed && !allowed.has(g.id)) continue;
    for (const ch of g.channels) {
      if (!ch || (!ch.url && !ch.uid) || (ch.url && isYouTube(ch.url))) continue;
      if ((await channelId(ch)) !== id) continue;
      return redirectTo(ch, url, auth, env);
    }
  }
  return null;
}

async function redirectTo(ch, url, auth, env) {
  // a plain redirect: the player fetches the manifest and segments from the origin itself,
  // with the headers the playlist gave it, and handles ClearKey on its own
  const info = describe(ch);
  const target = ch.uid ? await signStreamUrl(ch.uid, env) : info.url;
  if (url.searchParams.get("web") === "1" && !ch.uid) {
    // web player only: relay through /w/ (Cloudflare Stream already allows web pages)
    const t = new URL(target);
    const direct = url.searchParams.get("seg") === "direct" ? 1 : 0;
    const token = await sealToken({ o: t.origin, h: info.headers, e: nowSec() + TOKEN_TTL_SECONDS, d: direct }, env);
    log("play", { code: auth.user.code, name: ch.name, kind: info.kind || "unknown", via: direct ? "relay-manifest" : "relay" });
    return new Response(null, {
      status: 302,
      headers: { Location: `${url.origin}/w/${token}${t.pathname}${t.search}`, "Cache-Control": "no-store" },
    });
  }
  log("play", { code: auth.user.code, name: ch.name, kind: ch.uid ? "stream" : info.kind || "unknown" });
  return new Response(null, {
    status: 302,
    headers: { Location: target, "Cache-Control": "no-store", "Access-Control-Allow-Origin": "*" },
  });
}

// Sealed play links. The same channel always seals to the same id (the IV is an HMAC of the
// contents), so a row keeps its link across playlist refreshes. The keys come from the same
// secret as the web relay, under their own labels; changing that secret means apps must refresh.
let playKeys = null; // { secret, enc, mac } — kept for the life of the isolate

async function playKeysFor(env) {
  const secret = env.PROXY_SECRET || env.ADMIN_KEY || env.GH_TOKEN;
  if (!secret) return null;
  if (playKeys && playKeys.secret === secret) return playKeys;
  const te = new TextEncoder();
  const encRaw = await crypto.subtle.digest("SHA-256", te.encode("abah2jer-play|" + secret));
  const macRaw = await crypto.subtle.digest("SHA-256", te.encode("abah2jer-play-iv|" + secret));
  playKeys = {
    secret,
    enc: await crypto.subtle.importKey("raw", encRaw, "AES-GCM", false, ["encrypt", "decrypt"]),
    mac: await crypto.subtle.importKey("raw", macRaw, { name: "HMAC", hash: "SHA-256" }, false, ["sign"]),
  };
  return playKeys;
}

/** "s" + sealed {u, h, s, g, n}; null when no secret is set (the old hash id is used then). */
async function sealPlayId(ch, groupId, info, env) {
  const keys = await playKeysFor(env);
  if (!keys) return null;
  const p = ch.uid ? { s: ch.uid, g: groupId } : { u: info.url, g: groupId };
  if (!ch.uid && info.headers && Object.keys(info.headers).length) p.h = info.headers;
  if (ch.name) p.n = String(ch.name).slice(0, 80);
  const pt = new TextEncoder().encode(JSON.stringify(p));
  const iv = new Uint8Array(await crypto.subtle.sign("HMAC", keys.mac, pt)).slice(0, 12);
  const ct = new Uint8Array(await crypto.subtle.encrypt({ name: "AES-GCM", iv }, keys.enc, pt));
  const all = new Uint8Array(12 + ct.length);
  all.set(iv, 0);
  all.set(ct, 12);
  return "s" + b64url(all);
}

async function openPlayId(id, env) {
  try {
    const keys = await playKeysFor(env);
    if (!keys) return null;
    let t = id.slice(1).replace(/-/g, "+").replace(/_/g, "/");
    while (t.length % 4) t += "=";
    const all = Uint8Array.from(atob(t), (c) => c.charCodeAt(0));
    if (all.length < 29) return null;
    const pt = await crypto.subtle.decrypt({ name: "AES-GCM", iv: all.slice(0, 12) }, keys.enc, all.slice(12));
    const p = JSON.parse(new TextDecoder().decode(pt));
    if (!p || (typeof p.u !== "string" && typeof p.s !== "string")) return null;
    return p;
  } catch (e) {
    return null;
  }
}

async function channelId(ch) {
  if (ch.uid) return ch.uid;
  return (await sha256hex(ch.url)).slice(0, 16);
}

async function reset(url, env) {
  if (!env.ADMIN_KEY || (url.searchParams.get("admin") || "") !== env.ADMIN_KEY) return text("Forbidden", 403);
  const code = (url.searchParams.get("code") || "").trim();
  if (!code) return text("Missing code", 400);
  if (env.BINDINGS) await env.BINDINGS.delete("bind:" + code);
  return text("Device binding cleared for " + code, 200);
}

/**
 * The /codes page's key, sent in the X-Admin-Key header (never in the address). ADMIN_PANEL_KEY is
 * its own secret, so setting or changing it doesn't touch the key that seals channel links.
 */
function isAdmin(request, env) {
  const given = request.headers.get("X-Admin-Key") || "";
  const keys = [env.ADMIN_PANEL_KEY, env.ADMIN_KEY].filter((k) => k && k.length >= 12);
  return given.length > 0 && keys.some((k) => sameText(given, k));
}

function sameText(a, b) {
  if (a.length !== b.length) return false;
  let d = 0;
  for (let i = 0; i < a.length; i++) d |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return d === 0;
}

const NO_STORE = { "Cache-Control": "no-store", "Content-Type": "application/json; charset=utf-8" };

/**
 * Every code in users.json with whether it has been used (bound to a device), when it was first
 * used and when it was last seen; also bindings for codes no longer in users.json. Codes bound
 * before first/seen were recorded have no first date.
 */
async function codesData(request, env) {
  if (!isAdmin(request, env)) {
    log("admin_denied", {});
    return new Response(JSON.stringify({ error: "Wrong key" }), { status: 403, headers: NO_STORE });
  }
  if (!env.BINDINGS) return new Response(JSON.stringify({ error: "No device store" }), { status: 500, headers: NO_STORE });
  const users = await loadJson(env, env.GH_USERS_PATH || "users.json");
  const binds = new Map();
  let cursor;
  do {
    const page = await env.BINDINGS.list({ prefix: "bind:", cursor });
    for (const k of page.keys) binds.set(k.name.slice(5), k.metadata || {});
    cursor = page.list_complete ? undefined : page.cursor;
  } while (cursor);
  const iso = (t) => (t ? new Date(t).toISOString() : null);
  const rows = [];
  for (const u of Array.isArray(users) ? users : []) {
    if (!u || !u.code) continue;
    const b = binds.get(u.code);
    binds.delete(u.code);
    rows.push({ code: u.code, name: u.name || "", active: u.active !== false, used: !!b,
      first: iso(b && b.first), seen: iso(b && b.seen) });
  }
  for (const [code, b] of binds) {
    rows.push({ code, name: "", missing: true, active: false, used: true, first: iso(b.first), seen: iso(b.seen) });
  }
  return new Response(JSON.stringify({ total: rows.length, used: rows.filter((r) => r.used).length, codes: rows }),
    { headers: NO_STORE });
}

/** Clears a code's device, so its user can sign in on a new one. Body: {"code":"…"}. */
async function codesReset(request, env) {
  if (!isAdmin(request, env)) return new Response(JSON.stringify({ error: "Wrong key" }), { status: 403, headers: NO_STORE });
  let code = "";
  try { code = String((await request.json()).code || "").trim(); } catch (e) { /* bad body */ }
  if (!code) return new Response(JSON.stringify({ error: "Missing code" }), { status: 400, headers: NO_STORE });
  if (env.BINDINGS) await env.BINDINGS.delete("bind:" + code);
  log("admin_reset", { code });
  return new Response(JSON.stringify({ ok: true, code }), { headers: NO_STORE });
}

async function signStreamUrl(uid, env) {
  const sub = env.CF_CUSTOMER_SUBDOMAIN, kid = env.STREAM_KEY_ID, jwkJson = env.STREAM_KEY_JWK;
  if (!sub || !kid || !jwkJson) throw new Error("Cloudflare Stream signing is not configured");
  const now = Math.floor(Date.now() / 1000);
  const token = await signJwtRS256({ alg: "RS256", kid }, { sub: uid, kid, exp: now + TOKEN_TTL_SECONDS, nbf: now - 60 }, JSON.parse(jwkJson));
  return `https://${sub}.cloudflarestream.com/${token}/manifest/video.m3u8`;
}

async function loadJson(env, path) {
  const { GH_OWNER, GH_REPO, GH_BRANCH, GH_TOKEN } = env;
  if (!GH_OWNER || !GH_REPO || !GH_TOKEN) throw new Error("GitHub is not configured");
  const api = `https://api.github.com/repos/${GH_OWNER}/${GH_REPO}/contents/${path}?ref=${encodeURIComponent(GH_BRANCH || "main")}`;
  const res = await fetch(api, {
    headers: { Authorization: `Bearer ${GH_TOKEN}`, Accept: "application/vnd.github.raw", "User-Agent": "abah2jer-worker" },
    cf: { cacheTtl: 30, cacheEverything: true },
  });
  if (!res.ok) throw new Error("Can't read " + path + " (" + res.status + ")");
  return JSON.parse(await res.text());
}

// =====================================================================================
// App updates (/update, /apk): the app's own releases, fetched here so the app never sees GitHub
// =====================================================================================

const UA = "abah2jer-worker";

function appRepo(env) {
  return { owner: env.APP_OWNER || "", repo: env.APP_REPO || "", token: env.APP_GH_TOKEN || env.GH_TOKEN || "" };
}

/**
 * The latest published release with an APK: { tag, name, notes, size, sha256, assetId, assetUrl },
 * or null. With a token it reads the releases API (works for a private repo). Without one, or when
 * the API refuses (shared Cloudflare addresses often use up GitHub's 60-an-hour limit), a public
 * repo is read from its "latest release" redirect instead (no notes then).
 */
async function latestRelease(env) {
  const { owner, repo, token } = appRepo(env);
  if (!owner || !repo) return null;
  const headers = { "User-Agent": UA, Accept: "application/vnd.github+json" };
  if (token) headers.Authorization = `Bearer ${token}`;
  try {
    const r = await fetch(`https://api.github.com/repos/${owner}/${repo}/releases/latest`,
      { headers, cf: { cacheTtl: 300, cacheEverything: true } });
    if (r.status === 404) return null;
    if (r.ok) {
      const o = await r.json();
      if (o.draft || o.prerelease) return null;
      const apks = (o.assets || []).filter((x) => /\.apk$/i.test(x.name || ""));
      // prefer the versioned file; abah2jer.apk is the same APK under a fixed name
      const a = apks.find((x) => x.name !== "abah2jer.apk") || apks[0];
      if (!a) return null;
      const digest = String(a.digest || "");
      return {
        tag: String(o.tag_name || ""), name: String(o.name || o.tag_name || ""),
        notes: cleanNotes(o.body || ""), size: Number(a.size) || 0,
        sha256: digest.startsWith("sha256:") ? digest.slice(7).toLowerCase() : "",
        assetId: a.id, assetUrl: String(a.browser_download_url || ""),
      };
    }
    log("update_api", { status: r.status });
  } catch (e) {
    log("update_api", { msg: String((e && e.message) || e) });
  }
  // fallback for a public repo: github.com/<repo>/releases/latest redirects to .../tag/<tag>
  try {
    const r = await fetch(`https://github.com/${owner}/${repo}/releases/latest`,
      { method: "HEAD", redirect: "manual", headers: { "User-Agent": UA } });
    const m = (r.headers.get("Location") || "").match(/\/releases\/tag\/([^/?#]+)$/);
    if (!m) return null;
    const tag = decodeURIComponent(m[1]);
    const file = `abah2jer-${tag.replace(/^v/i, "")}.apk`;
    return {
      tag, name: tag, notes: "", size: 0, sha256: "", assetId: null,
      assetUrl: `https://github.com/${owner}/${repo}/releases/download/${encodeURIComponent(tag)}/${file}`,
    };
  } catch (e) {
    return null;
  }
}

async function updateInfo(url, env) {
  const rel = await latestRelease(env);
  const body = rel
    ? { version: rel.tag, name: rel.name, notes: rel.notes, size: rel.size, sha256: rel.sha256, apk: `${url.origin}/apk` }
    : { version: "" };
  return new Response(JSON.stringify(body), {
    headers: { "Content-Type": "application/json; charset=utf-8", "Cache-Control": "no-store" },
  });
}

/** Streams the latest APK through this Worker (Range passed on, so downloads can resume). */
async function apkDownload(request, env) {
  const rel = await latestRelease(env);
  if (!rel) return text("No update available", 404);
  const { owner, repo, token } = appRepo(env);
  const range = request.headers.get("Range");
  let target = rel.assetUrl;
  if (token && rel.assetId != null) {
    // private-repo safe: the asset API answers with a short-lived signed link; fetch that without the token
    const r = await fetch(`https://api.github.com/repos/${owner}/${repo}/releases/assets/${rel.assetId}`, {
      redirect: "manual",
      headers: { "User-Agent": UA, Accept: "application/octet-stream", Authorization: `Bearer ${token}` },
    });
    const loc = r.headers.get("Location");
    if (loc) target = loc;
  }
  if (!/^https:\/\//.test(target)) return text("Download unavailable", 502);
  const up = await fetch(target, {
    method: request.method === "HEAD" ? "HEAD" : "GET",
    headers: { "User-Agent": UA, ...(range ? { Range: range } : {}) },
  });
  if (!up.ok) {
    log("apk_fetch", { status: up.status });
    return text("Download unavailable, try again later", 502);
  }
  const h = new Headers({
    "Content-Type": "application/vnd.android.package-archive",
    "Content-Disposition": `attachment; filename="abah2jer-${rel.tag.replace(/^v/i, "").replace(/[^\w.-]/g, "")}.apk"`,
    "Accept-Ranges": "bytes",
    "Cache-Control": "no-store",
  });
  for (const k of ["Content-Length", "Content-Range", "ETag", "Last-Modified"]) {
    const v = up.headers.get(k);
    if (v) h.set(k, v);
  }
  return new Response(request.method === "HEAD" ? null : up.body, { status: up.status, headers: h });
}

/**
 * Release notes cut down to plain lines for the update prompt (same rules as the app's
 * Updater.cleanNotes): no links, @names, PR numbers, server addresses, headings or changelog line.
 */
function cleanNotes(body) {
  const out = [];
  for (const line of String(body || "").split(/\r?\n/)) {
    const trimmed = line.trim();
    // "> " lines: the notice for versions that can't update in the app (see build.yml)
    if (!trimmed || trimmed.startsWith("#") || trimmed.startsWith(">") || trimmed.includes("Full Changelog")) continue;
    const m = line.match(/^\s*[*-]\s+(.*?)(?:\s+by\s+@\S+)?(?:\s+in\s+https?:\/\/\S+)?\s*$/);
    let t = m ? m[1] : trimmed;
    if (t.includes("made their first contribution")) continue;
    t = t.replace(/https?:\/\/\S+|\S+\.workers\.dev\S*|@[\w-]+/g, "")
      .replace(/\s*\([^)]*#\d+[^)]*\)|\s*#\d+/g, "")
      .replace(/\s{2,}/g, " ")
      .replace(/^[\s,;:-]+|[\s,;:-]+$/g, "");
    if (!t) continue;
    out.push((m ? "- " : "") + t);
  }
  return out.join("\n");
}

// =====================================================================================
// Web relay (/w/<token>/…): only for the web player, only after /play has checked code + device
// =====================================================================================

const MEDIA_EXT = /\.(ts|m4s|mp4|m4v|m4a|aac|mp3|ac3|ec3|vtt|webvtt|webm|cmfv|cmfa|cmft|key|bin|jpg|png)$/i;

function nowSec() { return Math.floor(Date.now() / 1000); }

async function relayKey(env) {
  const secret = env.PROXY_SECRET || env.ADMIN_KEY || env.GH_TOKEN;
  if (!secret) throw new Error("Relay is not configured (set PROXY_SECRET)");
  const raw = await crypto.subtle.digest("SHA-256", new TextEncoder().encode("abah2jer-relay|" + secret));
  return crypto.subtle.importKey("raw", raw, "AES-GCM", false, ["encrypt", "decrypt"]);
}

/** {o: origin, h: headers, e: expiry} -> opaque, tamper-proof, URL-safe token (no "/"). */
async function sealToken(payload, env) {
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const ct = new Uint8Array(await crypto.subtle.encrypt({ name: "AES-GCM", iv }, await relayKey(env),
    new TextEncoder().encode(JSON.stringify(payload))));
  const all = new Uint8Array(iv.length + ct.length);
  all.set(iv, 0);
  all.set(ct, iv.length);
  return b64url(all);
}

async function openToken(token, env) {
  try {
    let t = token.replace(/-/g, "+").replace(/_/g, "/");
    while (t.length % 4) t += "=";
    const bin = atob(t);
    const all = Uint8Array.from(bin, (c) => c.charCodeAt(0));
    const pt = await crypto.subtle.decrypt({ name: "AES-GCM", iv: all.slice(0, 12) }, await relayKey(env), all.slice(12));
    const p = JSON.parse(new TextDecoder().decode(pt));
    if (!p || typeof p.o !== "string" || !(p.e > nowSec())) return null;
    return p;
  } catch (e) {
    return null;
  }
}

async function relay(request, url, env) {
  const rest = url.pathname.slice(3); // after "/w/"
  const slash = rest.indexOf("/");
  if (slash <= 0) return text("Not found", 404);
  const tok = await openToken(rest.slice(0, slash), env);
  if (!tok) return text("Link expired. Open the channel again.", 403);
  const target = tok.o + rest.slice(slash) + url.search;

  const headers = { ...(tok.h || {}) };
  const range = request.headers.get("Range");
  if (range) headers.Range = range;
  let res;
  try {
    res = await fetch(target, { method: request.method, headers, redirect: "follow" });
  } catch (e) {
    return text("Origin unreachable", 502);
  }

  const ct = res.headers.get("Content-Type") || "";
  const path = new URL(res.url || target).pathname;
  let kind = /mpegurl/i.test(ct) || /\.m3u8?$/i.test(path) ? "hls" : /dash\+xml/i.test(ct) || /\.mpd$/i.test(path) ? "dash" : "";
  const out = new Headers();
  for (const h of ["Content-Type", "Content-Length", "Content-Range", "Accept-Ranges", "Last-Modified", "ETag", "Cache-Control"]) {
    const v = res.headers.get(h);
    if (v) out.set(h, v);
  }
  out.set("Access-Control-Allow-Origin", "*");

  // origins that label manifests text/plain or send nothing: look at small textual bodies
  let body = null;
  if (!kind && res.ok && request.method === "GET" && !MEDIA_EXT.test(path) && (!ct || /text|xml|json/i.test(ct))) {
    body = await res.text();
    if (body.trimStart().startsWith("#EXTM3U")) kind = "hls";
    else if (/<MPD[\s>]/.test(body)) kind = "dash";
  }
  if (!kind || !res.ok || request.method !== "GET") {
    return new Response(body !== null ? body : res.body, { status: res.status, headers: out });
  }

  if (body === null) body = await res.text();
  const base = res.url || target;
  const proxied = await relayRewriter(url.origin, tok, env);
  let rewritten;
  if (tok.d) {
    // manifest-only: playlists keep coming through /w/, segments / keys / init go to the origin
    rewritten = kind === "hls" ? await rewriteHls(body, base, proxied, true) : directDash(body, base);
  } else {
    rewritten = kind === "hls" ? await rewriteHls(body, base, proxied, false) : await rewriteDash(body, base, target, proxied);
  }
  out.delete("Content-Length");
  out.delete("Content-Range");
  out.delete("ETag");
  out.set("Cache-Control", "no-store");
  if (kind === "dash" && !/dash\+xml/i.test(ct)) out.set("Content-Type", "application/dash+xml");
  if (kind === "hls" && !/mpegurl/i.test(ct)) out.set("Content-Type", "application/vnd.apple.mpegurl");
  return new Response(rewritten, { status: 200, headers: out });
}

/** (absolute URL) -> the same resource through /w/, one token per origin, same headers and expiry. */
async function relayRewriter(selfOrigin, tok, env) {
  const tokens = new Map();
  return async (abs) => {
    let u;
    try { u = new URL(abs); } catch (e) { return abs; }
    if (!/^https?:$/.test(u.protocol)) return abs;
    if (!tokens.has(u.origin)) tokens.set(u.origin, await sealToken({ o: u.origin, h: tok.h, e: tok.e, d: tok.d || 0 }, env));
    return `${selfOrigin}/w/${tokens.get(u.origin)}${u.pathname}${u.search}`;
  };
}

/**
 * Every playlist / segment / key / map URI, made absolute against the real manifest and relayed.
 * segDirect: only playlists are relayed (everything in a master playlist, nothing in a media
 * playlist); segments, keys and init maps point at the origin.
 */
async function rewriteHls(body, base, proxied, segDirect) {
  const lines = body.split(/\r?\n/);
  const isMaster = /#EXT-X-(STREAM-INF|MEDIA):/i.test(body);
  const ref = async (v) => {
    const abs = new URL(v, base).href;
    return segDirect && !isMaster ? abs : proxied(abs);
  };
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i].trim();
    if (!line) continue;
    if (line.startsWith("#")) {
      const m = [...lines[i].matchAll(/URI="([^"]*)"/g)];
      let l = lines[i];
      for (const mm of m) {
        if (/^(data|skd):/i.test(mm[1])) continue;
        l = l.replace(mm[0], `URI="${await ref(mm[1])}"`);
      }
      lines[i] = l;
    } else {
      lines[i] = await ref(line);
    }
  }
  return lines.join("\n");
}

/**
 * DASH: segment templates and BaseURLs stay relative where they are relative, so the player
 * resolves them against /w/…; absolute or root-relative ones are relayed. If the origin
 * redirected the manifest, an MPD-level BaseURL points the relative ones at the real place.
 */
async function rewriteDash(body, base, requested, proxied) {
  const isAbs = (v) => /^https?:\/\//i.test(v) || v.startsWith("/");
  const relayed = async (v) => proxied(new URL(v.replace(/&amp;/g, "&"), base).href.replace(/&/g, "&amp;"));
  let out = body.replace(/<Location>[\s\S]*?<\/Location>/g, ""); // would send the player back to the origin
  const parts = [];
  const re = /(<BaseURL[^>]*>)([^<]*)(<\/BaseURL>)|\b(media|initialization|sourceURL|index)="([^"]*)"/g;
  let last = 0, m;
  while ((m = re.exec(out))) {
    parts.push(out.slice(last, m.index));
    if (m[1]) {
      const v = m[2].trim();
      parts.push(isAbs(v) ? m[1] + (await relayed(v)) + m[3] : m[0]);
    } else {
      parts.push(isAbs(m[5]) ? `${m[4]}="${await relayed(m[5])}"` : m[0]);
    }
    last = re.lastIndex;
  }
  parts.push(out.slice(last));
  out = parts.join("");
  const redirected = new URL(base).href !== new URL(requested).href;
  const topBase = /<MPD[^>]*>\s*<BaseURL/.test(out);
  if (redirected && !topBase) {
    const dir = new URL(".", base).href;
    out = out.replace(/(<MPD[^>]*>)/, `$1<BaseURL>${(await proxied(dir)).replace(/&/g, "&amp;")}</BaseURL>`);
  }
  return out;
}

/**
 * DASH, manifest-only: the player keeps refreshing the manifest through /w/, but every segment
 * reference resolves to the origin: root-relative values become absolute, and an MPD-level
 * BaseURL pointing at the real manifest's folder is set (or made absolute).
 */
function directDash(body, base) {
  const abs = (v) => new URL(v.replace(/&amp;/g, "&"), base).href.replace(/&/g, "&amp;");
  let out = body.replace(/<Location>[\s\S]*?<\/Location>/g, "");
  out = out.replace(/(<BaseURL[^>]*>)([^<]*)(<\/BaseURL>)/g, (m, a, v, b) => (v.trim().startsWith("/") ? a + abs(v.trim()) + b : m));
  out = out.replace(/\b(media|initialization|sourceURL|index)="(\/[^"]*)"/g, (m, k, v) => `${k}="${abs(v)}"`);
  const top = out.match(/<MPD[^>]*>\s*(<BaseURL[^>]*>)([^<]*)(<\/BaseURL>)/);
  if (top) {
    if (!/^https?:\/\//i.test(top[2].trim())) {
      out = out.replace(top[0], top[0].replace(top[1] + top[2] + top[3], top[1] + abs(top[2].trim()) + top[3]));
    }
  } else {
    out = out.replace(/(<MPD[^>]*>)/, `$1<BaseURL>${abs(new URL(".", base).href)}</BaseURL>`);
  }
  return out;
}

function slug(s) { return String(s).toLowerCase().replace(/[^a-z0-9]+/g, "-").replace(/^-|-$/g, "") || "group"; }

// Strip IPTV pipe options like "URL|User-Agent=..." / "URL|Referer=..." that break a plain redirect.
function cleanUrl(u) { return String(u || "").split("|")[0].trim(); }

// Query parts that change per viewer or per hour but not per channel. Anything else (?id=, ?ch=) stays,
// as some servers carry many channels on one path told apart only by the query.
const VOLATILE_PARAM = /^(token|tk|t|e|s|exp|expire|expires|st|sig|signature|hash|hmac|auth|wmsauthsign|hdnts|hdntl|_|ts|time|nonce|validfrom|validto|md5)$/i;

/**
 * The address with what doesn't pick the stream left out: http/https, letter case of the host,
 * default ports, a trailing "/", |headers and token-type query parts. Same value = same stream.
 * Keep in step with Dedupe.normalizeUrl in the app.
 */
function streamKey(u) {
  let url;
  try { url = new URL(cleanUrl(u)); } catch (e) { return cleanUrl(u); }
  const port = url.port && url.port !== "80" && url.port !== "443" ? ":" + url.port : "";
  const keep = [];
  for (const [k, v] of url.searchParams) if (!VOLATILE_PARAM.test(k)) keep.push(k + "=" + v);
  keep.sort();
  const path = url.pathname.replace(/\/+$/, "");
  return url.hostname.toLowerCase() + port + path + (keep.length ? "?" + keep.join("&") : "");
}

async function sha256hex(s) {
  const d = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(s));
  return [...new Uint8Array(d)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

async function signJwtRS256(header, payload, jwk) {
  const enc = (o) => b64url(new TextEncoder().encode(JSON.stringify(o)));
  const data = `${enc(header)}.${enc(payload)}`;
  const key = await crypto.subtle.importKey("jwk", jwk, { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"]);
  const sig = await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, new TextEncoder().encode(data));
  return `${data}.${b64url(new Uint8Array(sig))}`;
}

function b64url(bytes) {
  let s = "";
  for (let i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function text(body, status) {
  return new Response(body, { status: status || 200, headers: { "Content-Type": "text/plain" } });
}
