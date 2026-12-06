/**
 * abah2jer gatekeeper Worker
 * --------------------------
 * Gives the app its built-in playlist and keeps the real stream address hidden.
 *
 *   GET /playlist?app=KEY        -> the M3U. Every channel points back at THIS Worker, never at the
 *                                   real stream. The catalogue lives in a separate GitHub repo, so you
 *                                   add a channel by editing one file.
 *   GET /play/<id>.m3u8?app=KEY  -> finds the channel and redirects (302) to the real stream:
 *                                     - a channel with "url"  -> redirect straight to that URL
 *                                       (free-to-air test channels work this way)
 *                                     - a channel with "uid"  -> sign a short-lived Cloudflare Stream
 *                                       link and redirect to it (your own lessons work this way)
 *
 * Either way, the phone only ever holds Worker addresses. The real address appears only in the 302,
 * minted per request, and for "uid" channels it also expires after TOKEN_TTL_SECONDS.
 *
 * Settings & secrets are environment variables (see wrangler.toml and README.md):
 *   APP_KEY                 shared key the app sends as ?app=… (checked here)
 *   GH_OWNER, GH_REPO       the repo holding the catalogue (your separate playlist repo)
 *   GH_PATH                 path to the catalogue, e.g. "catalog.json"
 *   GH_BRANCH               branch, e.g. "main"
 *   GH_TOKEN                (only for a PRIVATE catalogue repo) a GitHub read token. Leave unset for a
 *                           public repo.
 * For "uid" (Cloudflare Stream) channels, also:
 *   CF_CUSTOMER_SUBDOMAIN, STREAM_KEY_ID, STREAM_KEY_JWK
 */

const TOKEN_TTL_SECONDS = 6 * 60 * 60; // signed (uid) links last 6 hours, then die

export default {
  async fetch(request, env) {
    try {
      const url = new URL(request.url);
      if (request.method !== "GET" && request.method !== "HEAD") return text("Method not allowed", 405);
      if (!keyOk(url, env)) return text("Forbidden", 403);

      if (url.pathname === "/playlist") return playlist(url, env);

      const m = url.pathname.match(/^\/play\/([A-Za-z0-9_-]+)\.m3u8$/);
      if (m) return play(m[1], env);

      return text("abah2jer worker is running. Try /playlist?app=YOUR_KEY", 200);
    } catch (e) {
      return text("Error: " + (e && e.message ? e.message : e), 500);
    }
  },
};

// ---- app key check -------------------------------------------------------

function keyOk(url, env) {
  const want = env.APP_KEY || "";
  if (!want) return false; // refuse until a key is configured
  const given = url.searchParams.get("app") || "";
  if (given.length !== want.length) return false;
  let diff = 0;
  for (let i = 0; i < want.length; i++) diff |= given.charCodeAt(i) ^ want.charCodeAt(i);
  return diff === 0;
}

// ---- catalogue -> channels ----------------------------------------------

async function loadChannels(env) {
  const catalog = await loadCatalog(env);
  const groups = Array.isArray(catalog.groups) ? catalog.groups : [];
  const out = [];
  for (const g of groups) {
    const group = (g && g.name) || "";
    const channels = Array.isArray(g && g.channels) ? g.channels : [];
    for (const ch of channels) {
      if (!ch || !ch.name || (!ch.url && !ch.uid)) continue;
      out.push({ ...ch, group });
    }
  }
  return out;
}

/** A stable, opaque id for a channel. A uid is already opaque; a url is hashed so it stays hidden. */
async function channelId(ch) {
  if (ch.uid) return ch.uid;
  return (await sha256hex(ch.url)).slice(0, 16);
}

// ---- /playlist -----------------------------------------------------------

async function playlist(url, env) {
  const channels = await loadChannels(env);
  const key = url.searchParams.get("app") || "";
  const base = url.origin;
  const lines = ["#EXTM3U"];
  for (const ch of channels) {
    const id = await channelId(ch);
    const logo = ch.logo ? ` tvg-logo="${attr(ch.logo)}"` : "";
    lines.push(`#EXTINF:-1 group-title="${attr(ch.group)}"${logo},${ch.name}`);
    if (ch.referrer) lines.push(`#EXTVLCOPT:http-referrer=${ch.referrer}`);
    lines.push(`${base}/play/${encodeURIComponent(id)}.m3u8?app=${encodeURIComponent(key)}`);
  }
  return new Response(lines.join("\n") + "\n", {
    headers: {
      "Content-Type": "application/vnd.apple.mpegurl; charset=utf-8",
      "Cache-Control": "no-store",
    },
  });
}

function attr(s) {
  return String(s).replace(/"/g, "'").replace(/[\r\n]/g, " ");
}

// ---- /play/<id> ----------------------------------------------------------

async function play(id, env) {
  const channels = await loadChannels(env);
  for (const ch of channels) {
    if ((await channelId(ch)) !== id) continue;
    const target = ch.uid ? await signStreamUrl(ch.uid, env) : ch.url;
    return new Response(null, { status: 302, headers: { Location: target, "Cache-Control": "no-store" } });
  }
  return text("Not found", 404);
}

/**
 * CLOUDFLARE STREAM signed URL (used for channels that have a "uid").
 * To use BUNNY instead, see signBunnyUrl() at the bottom of this file.
 */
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

// ---- catalogue from GitHub (public repo: no token; private repo: GH_TOKEN) ------

async function loadCatalog(env) {
  const { GH_OWNER, GH_REPO, GH_PATH, GH_BRANCH, GH_TOKEN } = env;
  if (!GH_OWNER || !GH_REPO || !GH_PATH) throw new Error("GitHub catalogue is not configured");
  const api =
    `https://api.github.com/repos/${GH_OWNER}/${GH_REPO}/contents/${GH_PATH}` +
    `?ref=${encodeURIComponent(GH_BRANCH || "main")}`;
  const headers = { Accept: "application/vnd.github.raw", "User-Agent": "abah2jer-worker" };
  if (GH_TOKEN) headers.Authorization = `Bearer ${GH_TOKEN}`;
  const res = await fetch(api, { headers, cf: { cacheTtl: 60, cacheEverything: true } });
  if (!res.ok) throw new Error("Can't read the catalogue (" + res.status + ")");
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
  const key = await crypto.subtle.importKey("jwk", jwk,
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"]);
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

/* ---------------------------------------------------------------------------
 * BUNNY STREAM alternative for "uid" channels. To use Bunny: rename this to
 * signStreamUrl, set BUNNY_HOSTNAME and BUNNY_TOKEN_KEY, and let each "uid" be the Bunny video GUID.
 *
 * async function signStreamUrl(uid, env) {
 *   const host = env.BUNNY_HOSTNAME, key = env.BUNNY_TOKEN_KEY;
 *   if (!host || !key) throw new Error("Bunny signing is not configured");
 *   const path = `/${uid}/playlist.m3u8`;
 *   const expires = Math.floor(Date.now() / 1000) + TOKEN_TTL_SECONDS;
 *   const token = b64url(new Uint8Array(
 *     await crypto.subtle.digest("SHA-256", new TextEncoder().encode(key + path + expires))));
 *   return `https://${host}${path}?token=${token}&expires=${expires}`;
 * }
 * ------------------------------------------------------------------------- */
