/**
 * abah2jer gatekeeper Worker — access codes, 1 device per code, auto-merged catalogue
 *   GET /playlist?code=CODE&device=DEV   -> user's M3U = catalog.json (private) + every .m3u in X001 (public)
 *   GET /play/<id>.m3u8?code=CODE&device=DEV -> checks code+device, 302 to the real stream
 *   GET /reset?code=CODE&admin=ADMIN_KEY -> clears a code's device binding
 *   GET /debug                           -> temporary health check (no secrets)
 * YouTube links pass straight through to the app; everything else goes through /play (hidden/signed).
 */

import PLAYER_HTML from "./player.html";

const TOKEN_TTL_SECONDS = 6 * 60 * 60;

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    try {
      if (url.pathname === "/log" && request.method === "POST") return clientLog(request);
      if (request.method !== "GET" && request.method !== "HEAD") return text("Method not allowed", 405);
      if (url.pathname === "/reset") return reset(url, env);
      if (url.pathname === "/playlist") return playlist(url, env);
      const m = url.pathname.match(/^\/play\/([A-Za-z0-9_-]+)\.m3u8$/);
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
    paths = (tree.tree || []).filter((t) => t.type === "blob" && /\.m3u8?$/i.test(t.path)).map((t) => t.path);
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

function parseM3u(body, defaultGroup) {
  const out = [];
  let name = null, group = null, logo = null, referrer = null;
  for (const raw of String(body).split(/\r?\n/)) {
    const line = raw.trim();
    if (line.startsWith("#EXTINF")) {
      name = line.replace(/^#EXTINF:[^,]*,/, "").trim();
      const gm = line.match(/group-title="([^"]*)"/i); group = gm ? gm[1] : null;
      const lm = line.match(/tvg-logo="([^"]*)"/i); logo = lm ? lm[1] : null;
      referrer = null;
    } else if (line.toUpperCase().startsWith("#EXTVLCOPT")) {
      const rm = line.match(/http-referrer=(.+)$/i); if (rm) referrer = rm[1].trim();
    } else if (line && !line.startsWith("#")) {
      if (name !== null) out.push({ name, url: cleanUrl(line), group: group || defaultGroup, logo: logo || undefined, referrer: referrer || undefined });
      name = null; group = null; logo = null; referrer = null;
    }
  }
  return out;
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
      lines.push(`#EXTINF:-1 group-title="${attr(g.name || "")}"${logo},${ch.name}`);
      if (ch.url && isYouTube(ch.url)) {
        lines.push(ch.url);
      } else {
        if (ch.referrer) lines.push(`#EXTVLCOPT:http-referrer=${ch.referrer}`);
        const id = await channelId(ch);
        lines.push(`${base}/play/${encodeURIComponent(id)}.m3u8?code=${code}&device=${device}`);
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
      const target = ch.uid ? await signStreamUrl(ch.uid, env) : cleanUrl(ch.url);
      log("play", { code: auth.user.code, name: ch.name, kind: ch.uid ? "stream" : "url" });
      return new Response(null, { status: 302, headers: { Location: target, "Cache-Control": "no-store" } });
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
