/**
 * abah2jer gatekeeper Worker — access codes, 1 device per code, auto-merged catalogue
 *   GET /playlist?code=CODE&device=DEV   -> user's M3U = catalog.json (private) + every .m3u in X001 (public)
 *   GET /play/<id>.<ext>?code=CODE&device=DEV -> checks code+device, 302 to the real stream
 *        <ext> matches the real stream (.mpd for DASH, .m3u8 for HLS, .ts / .mp4, or none when
 *        unknown) so players pick the right format. Only the redirect goes through the Worker:
 *        the player fetches the manifest and every segment straight from the origin and decrypts
 *        ClearKey itself.
 * Channel extras are kept from the source playlists and written back out unchanged:
 *   #KODIPROP lines (manifest type, ClearKey licence keys, stream headers…),
 *   #EXTVLCOPT http-user-agent / http-referrer / http-origin, #EXTHTTP, and |Header=… suffixes.
 *   GET /reset?code=CODE&admin=ADMIN_KEY -> clears a code's device binding
 *   GET /debug                           -> temporary health check (no secrets)
 * YouTube links pass straight through to the app; everything else goes through /play (hidden/signed).
 */

import PLAYER_HTML from "./player.html";

const TOKEN_TTL_SECONDS = 6 * 60 * 60;
// Limits for the .m3u files merged in from the public X001 repo (see loadRepoM3uGroups).
const MAX_REPO_M3U_BYTES = 400 * 1024;
const MAX_REPO_M3U_TOTAL_BYTES = 800 * 1024;

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    try {
      if (url.pathname === "/log" && request.method === "POST") return clientLog(request);
      if (request.method !== "GET" && request.method !== "HEAD") return text("Method not allowed", 405);
      if (url.pathname === "/reset") return reset(url, env);
      if (url.pathname === "/playlist") return playlist(url, env);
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
  const bound = await env.BINDINGS.get(key);
  if (!bound) { await env.BINDINGS.put(key, device); log("auth_newdevice", { code }); }
  else if (bound !== device) { log("auth_conflict", { code }); return { error: text("This code is already in use on another device.", 403) }; }
  return { user };
}

async function loadGroups(env) {
  const groups = [];
  try {
    const catalog = await loadJson(env, env.GH_CATALOG_PATH || "catalog.json");
    for (const g of (catalog && catalog.groups) || []) {
      const channels = (g.channels || []).filter((c) => c && c.name && (c.url || c.uid));
      if (channels.length) groups.push({ id: g.id || slug(g.name || "lessons"), name: g.name || "", channels });
    }
  } catch (e) { /* catalog optional */ }
  for (const g of await loadRepoM3uGroups(env)) groups.push(g);
  return groups;
}

async function loadRepoM3uGroups(env) {
  const owner = env.X001_OWNER, repo = env.X001_REPO, branch = env.X001_BRANCH || "main";
  if (!owner || !repo) return [];
  let paths = [];
  try {
    const r = await fetch(`https://api.github.com/repos/${owner}/${repo}/git/trees/${branch}?recursive=1`,
      { headers: { "User-Agent": "abah2jer-worker", Accept: "application/vnd.github+json" }, cf: { cacheTtl: 60, cacheEverything: true } });
    if (!r.ok) return [];
    const tree = await r.json();
    const files = (tree.tree || []).filter((t) => t.type === "blob" && /\.m3u8?$/i.test(t.path));
    // A very large list (e.g. a synced upstream dump) makes /playlist run past the Worker's CPU limit,
    // and Cloudflare then answers HTTP 503 for everyone. Skip oversized files and keep a total budget.
    let total = 0;
    for (const t of files) {
      const size = Number(t.size) || 0;
      if (size > MAX_REPO_M3U_BYTES || total + size > MAX_REPO_M3U_TOTAL_BYTES) {
        log("repo_m3u_skipped", { path: t.path, size });
        continue;
      }
      total += size;
      paths.push(t.path);
    }
  } catch (e) { return []; }
  const byName = new Map();
  for (const path of paths) {
    let body;
    try {
      const r = await fetch(`https://raw.githubusercontent.com/${owner}/${repo}/${branch}/${path}`,
        { headers: { "User-Agent": "abah2jer-worker" }, cf: { cacheTtl: 60, cacheEverything: true } });
      if (!r.ok) continue;
      body = await r.text();
    } catch (e) { continue; }
    const fileName = path.replace(/^.*\//, "").replace(/\.m3u8?$/i, "");
    for (const ch of parseM3u(body, fileName)) {
      const gname = ch.group || fileName;
      if (!byName.has(gname)) byName.set(gname, { id: slug(gname), name: gname, channels: [] });
      byName.get(gname).channels.push(ch);
    }
  }
  return [...byName.values()];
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
  return { name: null, group: null, logo: null, tvgId: null, chno: null, headers: {}, kodiprops: [] };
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

async function playlist(url, env) {
  const auth = await authorize(url, env);
  if (auth.error) return auth.error;
  const groups = await loadGroups(env);
  const allowed = allowedFilter(auth.user);
  const code = encodeURIComponent(url.searchParams.get("code") || "");
  const device = encodeURIComponent(url.searchParams.get("device") || "");
  const base = url.origin;
  const lines = ["#EXTM3U"];
  for (const g of groups) {
    if (allowed && !allowed.has(g.id)) continue;
    for (const ch of g.channels) {
      if (!ch || !ch.name || (!ch.url && !ch.uid)) continue;
      const logo = ch.logo ? ` tvg-logo="${attr(ch.logo)}"` : "";
      const tvgId = ch.tvgId ? ` tvg-id="${attr(ch.tvgId)}"` : "";
      const chno = ch.chno ? ` tvg-chno="${attr(ch.chno)}"` : "";
      lines.push(`#EXTINF:-1${tvgId}${chno} group-title="${attr(g.name || "")}"${logo},${oneLine(ch.name)}`);
      if (ch.url && isYouTube(ch.url)) {
        lines.push(cleanUrl(ch.url));
      } else {
        const info = describe(ch);
        lines.push(...channelTagLines(info));
        const id = await channelId(ch);
        const ext = info.kind ? "." + info.kind : "";
        lines.push(`${base}/play/${encodeURIComponent(id)}${ext}?code=${code}&device=${device}`);
      }
    }
  }
  log("playlist", { code: auth.user.code, name: auth.user.name, channels: lines.filter((l) => !l.startsWith("#")).length });
  return new Response(lines.join("\n") + "\n", {
    headers: { "Content-Type": "application/vnd.apple.mpegurl; charset=utf-8", "Cache-Control": "no-store" },
  });
}

function attr(s) { return String(s).replace(/"/g, "'").replace(/[\r\n]/g, " "); }

async function play(id, url, env) {
  const auth = await authorize(url, env);
  if (auth.error) return auth.error;
  const groups = await loadGroups(env);
  const allowed = allowedFilter(auth.user);
  for (const g of groups) {
    if (allowed && !allowed.has(g.id)) continue;
    for (const ch of g.channels) {
      if (!ch || (!ch.url && !ch.uid) || (ch.url && isYouTube(ch.url))) continue;
      if ((await channelId(ch)) !== id) continue;
      // a plain redirect: the player fetches the manifest and segments from the origin itself,
      // with the headers the playlist gave it, and handles ClearKey on its own
      const info = describe(ch);
      const target = ch.uid ? await signStreamUrl(ch.uid, env) : info.url;
      log("play", { code: auth.user.code, name: ch.name, kind: ch.uid ? "stream" : info.kind || "unknown" });
      return new Response(null, {
        status: 302,
        headers: { Location: target, "Cache-Control": "no-store", "Access-Control-Allow-Origin": "*" },
      });
    }
  }
  log("play_notfound", { id });
  return text("Not found", 404);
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

function slug(s) { return String(s).toLowerCase().replace(/[^a-z0-9]+/g, "-").replace(/^-|-$/g, "") || "group"; }

// Strip IPTV pipe options like "URL|User-Agent=..." / "URL|Referer=..." that break a plain redirect.
function cleanUrl(u) { return String(u || "").split("|")[0].trim(); }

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
