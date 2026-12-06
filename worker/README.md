# abah2jer gatekeeper Worker — registered users only, 1 device per code

Gives each registered user their own playlist, bound to their one device, with the real stream address
hidden and links signed. Without a valid code, the app shows nothing.

```
app ─GET /playlist?code=CODE&device=DEV─▶ Worker ─reads users.json + catalog.json─▶ PRIVATE repo
                                            │ binds CODE→first DEVICE (Cloudflare KV); refuses other devices
app ─GET /play/<id>.m3u8?code&device────▶ Worker ─302──▶ real stream (direct, or signed Cloudflare Stream)
```

- **Register a user:** add a line to `users.json`. **Cut them off:** `"active": false` or delete the line.
- **1 device per code:** the first phone to use a code claims it; any other phone with that code is refused.
- **Move a user to a new phone:** `GET /reset?code=THEIR-CODE&admin=YOUR_ADMIN_KEY` clears the binding.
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

## Notes

- A code works on one device. Casual sharing fails (the second phone is refused). A rooted phone can
  still spoof the device id or capture a playing stream — but links are short-lived, so this stops
  everyday sharing.
- Codes, the catalogue and the real stream addresses never sit in a public place or on the phone.
- **Bunny Stream instead of Cloudflare:** swap `signStreamUrl` in `src/worker.js` (Bunny signs with a
  token hash) and set Bunny env vars.
