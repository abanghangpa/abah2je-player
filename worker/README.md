# abah2jer gatekeeper Worker — registered users only, 1 device per code

Gives each registered user their own playlist, bound to their one device, with the real stream address
hidden and links signed. Without a valid code, the app shows nothing.

```
app ─GET /playlist?code=CODE&device=DEV─▶ Worker ─reads users.json + catalog.json─▶ PRIVATE repo
                                            │ binds CODE→first DEVICE (Cloudflare KV); refuses other devices
app ─GET /play/<id>.m3u8?code&device────▶ Worker ─302──▶ real stream (direct, or signed Cloudflare Stream)
app ─GET /update, /apk──────────────────▶ Worker ─reads the latest release─▶ app repo (APP_OWNER/APP_REPO)
```

- **Register a user:** add a line to `users.json`. **Cut them off:** `"active": false` or delete the line.
- **1 device per code:** the first phone to use a code claims it; any other phone with that code is refused.
- **Move a user to a new phone:** "Clear device" on the `/codes` page, or `GET /reset?code=THEIR-CODE&admin=YOUR_ADMIN_KEY`, clears the binding.
- **See which codes are used:** open `/codes` on the Worker and enter the admin key (the `ADMIN_PANEL_KEY` secret). It lists every code in users.json as used or not, with first used and last seen. The key is typed into the page, never put in the address.
- **Preload Home Theatre:** signed-in apps get [Torrentio](https://torrentio.strem.fun) (`DEFAULT_THEATRE` in `src/worker.js`), which needs no account; it plays once the viewer turns torrents on. To use another add-on, add your AIOStreams manifest link as the repo secret `THEATRE_MANIFEST` and run **Actions → Deploy Worker**. Signed-in apps then open Home Theatre ready to use (`GET /theatre?code&device`). The link opens the debrid or Usenet account set up in it, so never put it in this repo or the app. In `users.json`, `"theatre": "https://…/manifest.json"` gives one user their own add-on and `"theatre": false` gives them none.
- **Sign-in check:** `GET /signin?code&device` lets the app tell the user straight away when a code is wrong or already used on another device (it claims the code for that device, like `/playlist`). Apps fall back to the old behaviour until this Worker is deployed.
- **App updates:** `/update` gives the latest version as JSON and `/apk` streams its APK, so the app never contacts GitHub. Set the `APP_GH_TOKEN` secret (read access to the app repo) once that repo is private.
- **Per-user lists:** `"lists": ["*"]` = everything; or list group ids from `catalog.json`.

## One-time setup

1. **Make a PRIVATE repo** (e.g. `abah2je-private`) and put `users.json` and `catalog.json` in it
   (copy `users.example.json` / `catalog.example.json`). This repo is read only by the Worker.
2. Edit `wrangler.toml`: set `GH_OWNER`, `GH_REPO`, `GH_BRANCH` to that private repo.
3. Create the device-binding store and paste its id into `wrangler.toml` (`kv_namespaces` → `id`):
   ```
   cd worker
   npx wrangler kv namespace create BINDINGS
   ```
4. Add the secrets:
   ```
   npx wrangler secret put GH_TOKEN      # GitHub read token for the private repo
   npx wrangler secret put ADMIN_KEY     # a password you pick, for /reset
   npx wrangler secret put PROXY_SECRET  # long random string, seals web-relay links
   # npx wrangler secret put STREAM_KEY_JWK   # only for Cloudflare Stream "uid" lessons
   ```
5. Deploy: `npx wrangler deploy` (or use the GitHub Action: Actions → Deploy Worker → Run workflow,
   after adding `CLOUDFLARE_API_TOKEN`, `CLOUDFLARE_ACCOUNT_ID`, `GH_TOKEN`, `ADMIN_KEY` as repo secrets).

## Point the app at it

In `app/src/main/java/com/zaa/player/Managed.java` set:

```java
public static final String WORKER_BASE = "https://abah2je.<your-subdomain>.workers.dev";
```

Rebuild the APK. Now **Settings → abah2jer → Sign in** asks for a code; once signed in, the locked
**abah2jer** playlist loads that user's lists. Signing out removes it until a code is entered again.

While `WORKER_BASE` is empty, the app ignores all this and uses the free-to-air test repo (`REPO_URL`),
so nothing breaks before you deploy.

## DASH, ClearKey and headers

Each channel's link in the playlist is a short `302` redirect, and its extension matches the real
stream: `/play/<id>.mpd` for DASH, `.m3u8` for HLS, `.ts` / `.mp4`, or no extension when it can't
tell. The player then fetches the manifest and every segment straight from the origin and decrypts
ClearKey itself: for the Android app, no video passes through the Worker.

The `<id>` is the channel itself, sealed with AES-GCM (an `s` followed by its stream address,
headers and group, unreadable without the Worker's secret). So `/play` only checks the code and
device and opens the link: it never downloads or searches the lists, and a tap costs the same however
big `TV.m3u` grows. (Before, each tap re-read and searched the lists, which ran past the Worker's
CPU limit on big lists: HTTP 503, Cloudflare error 1102.) A channel always seals to the same link,
so rows keep their links across refreshes. The secret is `PROXY_SECRET` (or `ADMIN_KEY`, or
`GH_TOKEN`); if you change it, apps need to refresh their playlist. Older 16-character ids still
work through the old lookup.

### Web player relay

A web page can't send a User-Agent, Referer or Cookie, and can only read origins that allow it
(CORS). The web player (`/`) tries three ways, stepping up only when the one before fails, and
remembers per channel which one worked:

1. **Direct**: straight from the origin (no Worker requests). Skipped when the channel carries
   headers.
2. **Manifest relay** (`/play/<id>…&web=1&seg=direct`): the Worker fetches only the manifest (with
   the channel's headers) and rewrites it so segments still load straight from the origin. One
   Worker request per manifest load or live refresh. Works when only the manifest needs headers or
   blocks CORS, which is common.
3. **Full relay** (`/play/<id>…&web=1`): manifests and every segment go through the Worker.

For 2 and 3 the Worker `302`s to `/w/<token>/<origin path>`, fetches from the origin itself with the
channel's headers and streams segments through untouched (ClearKey is still decrypted in the
browser).

- `<token>` is AES-GCM sealed (origin + headers + expiry, 6 h like play links), so the origin stays
  hidden and nobody can point the relay at another site. Set `PROXY_SECRET` to a long random string;
  without it the key comes from `ADMIN_KEY` (changing either ends open relay links).
- In a full relay every segment is a Worker request: a channel with 2-second segments is roughly
  3,600 requests per viewer-hour. The free plan allows 100,000 requests a day; Workers Paid
  ($5/month) includes 10 million a month, then $0.30 per million, with no bandwidth charge. The
  `play` log line's `via` (`relay-manifest` / `relay`) shows which channels use which. The app
  never uses the relay.

Everything the player needs is copied from the source playlists into the user's playlist:
`#KODIPROP` lines (manifest type, ClearKey licence keys, stream headers), `#EXTVLCOPT`
`http-user-agent` / `http-referrer` / `http-origin` / `http-cookie`, `#EXTHTTP`, and
`|User-Agent=…&Referer=…&Origin=…` on the link. A ClearKey key written as JSON becomes `kid:key`
(hex) when it holds one key; several keys stay JSON (abah2jer reads both).

In `catalog.json` a channel can carry the same extras:

```json
{ "name": "Lesson 1", "url": "https://origin.example/lesson1/manifest.mpd",
  "userAgent": "…", "referrer": "https://…/", "origin": "https://…",
  "headers": { "Cookie": "…" },
  "licenseKey": "<kid hex>:<key hex>",
  "kodiprop": ["inputstream.adaptive.manifest_type=dash"] }
```

## Playlist parts

`/playlist` merges `catalog.json` with every `.m3u`/`.m3u8` in X001. Building one reply from a very large list runs past Cloudflare's CPU limit, and Cloudflare then answers HTTP 503. So the playlist is served in parts of about 256 KB of source lists each (`/playlist?code=…&device=…&part=N`). A list bigger than that is cut into several parts at channel boundaries, read with HTTP Range requests. Part 0's first line, `#EXTM3U x-abah2jer-parts="COUNT"`, says how many parts there are. The app and the web player fetch them all and merge them. Each `/play` link names its part, so playing a channel reads only that part.

Every `#EXTINF` line (YouTube links aside) also carries `x-stream="…"`: a short hash of the stream address with what doesn't pick the stream left out (http/https, host letter case, default port, trailing `/`, `|headers`, and token-type query parts such as `token=`, `exp=`, `sig=`). Rows with the same value play the same stream, so the app shows them as one row with a backup link each. Other query parts (`?id=`) stay in, because some servers carry many channels on one path told apart only by them. `streamKey()` in `src/worker.js` and `Dedupe.normalizeUrl` in the app must stay in step. Each row also carries `x-list="…"`, the X001 file it came from (`catalog` for catalog.json). The app treats the very same link in two different files as one stream whatever the names. Inside one file, where a placeholder link can stand for several events, it lets the names decide.

Apps from before parts don't send `part`. They get everything in one reply while X001 stays under 800 KB, and only part 0 beyond that.

## Notes

- A code works on one device. Casual sharing fails (the second phone is refused). A rooted phone can
  still spoof the device id or capture a playing stream — but links are short-lived, so this stops
  everyday sharing.
- Codes, the catalogue and the real stream addresses never sit in a public place or on the phone.
- **Bunny Stream instead of Cloudflare:** swap `signStreamUrl` in `src/worker.js` (Bunny signs with a
  token hash) and set Bunny env vars.
