/**
 * abah2jer gatekeeper Worker — access-code sign-in, 1 device per code
 * ------------------------------------------------------------------
 *   GET /playlist?code=CODE&device=DEV   -> that user's M3U (only their lists); binds the code to the
 *                                           first device that uses it. Links point back at this Worker.
 *   GET /play/<id>.m3u8?code=CODE&device=DEV -> checks the code + device, then 302-redirects to the real
 *                                           stream (direct "url", or a signed Cloudflare Stream "uid").
 *   GET /reset?code=CODE&admin=ADMIN_KEY -> clears a code's device binding, so the user can move phones.
 *
 * Users live in a PRIVATE repo as users.json; the catalogue as catalog.json. Device bindings live in a
 * Cloudflare KV namespace (bound as BINDINGS). The phone only ever holds Worker addresses.
 *
 * Environment (see wrangler.toml / README.md):
 *   GH_OWNER, GH_REPO, GH_BRANCH         the PRIVATE repo holding users.json + catalog.json
 *   GH_USERS_PATH   (default users.json)
 *   GH_CATALOG_PATH (default catalog.json)
 *   GH_TOKEN                             GitHub read token for that private repo (secret)
 *   ADMIN_KEY                            secret; required to call /reset
 *   CF_CUSTOMER_SUBDOMAIN, STREAM_KEY_ID, STREAM_KEY_JWK   only for "uid" (Cloudflare Stream) channels
 *   BINDINGS                             KV namespace (code -> device id)
 */

const TOKEN_TTL_SECONDS = 6 * 60 * 60;

export default {
  async fetch(request, env) {
    try {
      const url = new URL(request.url);
      if (request.method !== "GET" && request.method !== "HEAD") return text("Method not allowed", 405);

      if (url.pathname === "/reset") return reset(url, env);
      if (url.pathname === "/playlist") return playlist(url, env);
      const m = url.pathname.match(/^\/play\/([A-Za-z0-9_-]+)\.m3u8$/);
      if (m) return play(m[1], url, env);

      return text("abah2jer worker is running.", 200);
    } catch (e) {
      return text("Error: " + (e && e.message ? e.message : e), 500);
    }
  },
};

// ---- auth: code + 1-device binding --------------------------------------

/** Returns { user } when the code is valid and this device owns it, else { error: Response }. */
async function authorize(url, env) {
  const code = (url.searchParams.get("code") || "").trim();
  const device = (url.searchParams.get("device") || "").trim();
  if (!code || !device) return { error: text("Sign in required", 401) };

  const users = await loadJson(env, env.GH_USERS_PATH || "users.json");
  const user = (Array.isArray(users) ? users : []).find((u) => u && u.code === code && u.active !== false);
  if (!user) return { error: text("Invalid or disabled code", 403) };

  if (!env.BINDINGS) return { error: text("Server not configured (no device store)", 500) };
  const key = "bind:" + code;
  const bound = await env.BINDINGS.get(key);
  if (!bound) {
    await env.BINDINGS.put(key, device); // first device claims the code
  } else if (bound !== device) {
    return { error: text("This code is already in use on another device.", 403) };
  }
  return { user };
}

// ---- /playlist -----------------------------------------------------------

async function playlist(url, env) {
  const auth = await authorize(url, env);
  if (auth.error) return auth.error;

  const catalog = await loadJson(env, env.GH_CATALOG_PATH || "catalog.json");
  const groups = Array.isArray(catalog.groups) ? catalog.groups : [];
  const allowAll = !Array.isArray(auth.user.lists) || auth.user.lists.includes("*");
  const allowed = allowAll ? null : new Set(auth.user.lists);

  const code = encodeURIComponent(url.searchParams.get("code") || "");
  const device = encodeURIComponent(url.searchParams.get("device") || "");
  const base = url.origin;
  const lines = ["#EXTM3U"];
  for (const g of groups) {
    if (allowed && !allowed.has(g.id)) continue;
    const channels = Array.isArray(g && g.channels) ? g.channels : [];
    for (const ch of channels) {
      if (!ch || !ch.name || (!ch.url && !ch.uid)) continue;
      const id = await channelId(ch);
      const logo = ch.logo ? ` tvg-logo="${attr(ch.logo)}"` : "";
      lines.push(`#EXTINF:-1 group-title="${attr(g.name || "")}"${logo},${ch.name}`);
      if (ch.referrer) lines.push(`#EXTVLCOPT:http-referrer=${ch.referrer}`);
      lines.push(`${base}/play/${encodeURIComponent(id)}.m3u8?code=${code}&device=${device}`);
    }
  }
  return new Response(lines.join("\n") + "\n", {
    headers: { "Content-Type": "application/vnd.apple.mpegurl; charset=utf-8", "Cache-Control": "no-store" },
  });
}

function attr(s) { return String(s).replace(/"/g, "'").replace(/[\r\n]/g, " "); }

// ---- /play/<id> ----------------------------------------------------------

async function play(id, url, env) {
  const auth = await authorize(url, env);
  if (auth.error) return auth.error;

  const catalog = await loadJson(env, env.GH_CATALOG_PATH || "catalog.json");
  const groups = Array.isArray(catalog.groups) ? catalog.groups : [];
  const allowAll = !Array.isArray(auth.user.lists) || auth.user.lists.includes("*");
  const allowed = allowAll ? null : new Set(auth.user.lists);

  for (const g of groups) {
    if (allowed && !allowed.has(g.id)) continue;
    for (const ch of (g.channels || [])) {
      if (!ch || (!ch.url && !ch.uid)) continue;
      if ((await channelId(ch)) !== id) continue;
      const target = ch.uid ? await signStreamUrl(ch.uid, env) : ch.url;
      return new Response(null, { status: 302, headers: { Location: target, "Cache-Control": "no-store" } });
    }
  }
  return text("Not found", 404);
}

async function channelId(ch) {
  if (ch.uid) return ch.uid;
  return (await sha256hex(ch.url)).slice(0, 16);
}

// ---- /reset (admin: free a code for a new device) ------------------------

async function reset(url, env) {
  if (!env.ADMIN_KEY || (url.searchParams.get("admin") || "") !== env.ADMIN_KEY) return text("Forbidden", 403);
  const code = (url.searchParams.get("code") || "").trim();
  if (!code) return text("Missing code", 400);
  if (env.BINDINGS) await env.BINDINGS.delete("bind:" + code);
  return text("Device binding cleared for " + code, 200);
}

// ---- Cloudflare Stream signing (for "uid" channels) ----------------------

async function signStreamUrl(uid, env) {
  const sub = env.CF_CUSTOMER_SUBDOMAIN, kid = env.STREAM_KEY_ID, jwkJson = env.STREAM_KEY_JWK;
  if (!sub || !kid || !jwkJson) throw new Error("Cloudflare Stream signing is not configured");
  const now = Math.floor(Date.now() / 1000);
  const token = await signJwtRS256(
    { alg: "RS256", kid },
    { sub: uid, kid, exp: now + TOKEN_TTL_SECONDS, nbf: now - 60 },
    JSON.parse(jwkJson)
  );
  return `https://${sub}.cloudflarestream.com/${token}/manifest/video.m3u8`;
}

// ---- private-repo JSON ---------------------------------------------------

async function loadJson(env, path) {
  const { GH_OWNER, GH_REPO, GH_BRANCH, GH_TOKEN } = env;
  if (!GH_OWNER || !GH_REPO || !GH_TOKEN) throw new Error("GitHub is not configured");
  const api = `https://api.github.com/repos/${GH_OWNER}/${GH_REPO}/contents/${path}` +
    `?ref=${encodeURIComponent(GH_BRANCH || "main")}`;
  const res = await fetch(api, {
    headers: { Authorization: `Bearer ${GH_TOKEN}`, Accept: "application/vnd.github.raw", "User-Agent": "abah2jer-worker" },
    cf: { cacheTtl: 30, cacheEverything: true },
  });
  if (!res.ok) throw new Error("Can't read " + path + " (" + res.status + ")");
  return JSON.parse(await res.text());
}

// ---- crypto helpers ------------------------------------------------------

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
