# abah2jer gatekeeper Worker

A tiny Cloudflare Worker that serves the app's built-in playlist and keeps the real stream address
hidden. The phone only ever sees this Worker's address; the Worker redirects to the real stream at
play time (and, for your own lessons, signs a short-lived link).

```
app ──GET /playlist?app=KEY──▶ Worker ──reads catalog.json──▶ your SEPARATE playlist repo (GitHub)
app ──GET /play/<id>.m3u8────▶ Worker ──302 redirect────────▶ the real stream (direct, or signed)
```

The catalogue lives in its **own repo**, separate from the app, so you manage channels without
touching the app. A channel is either:

- `"url": "https://…"` — a direct stream. The Worker just redirects to it. (The free-to-air test
  channels work this way.)
- `"uid": "…"` — a Cloudflare Stream video UID. The Worker signs a short-lived link and redirects to
  it. (Your own lessons work this way.)

## Try it with the test channels (no Cloudflare Stream needed)

1. **Create a new GitHub repo** for the catalogue, e.g. `X001`. Public is fine for the
   test (no token needed); make it private later for real lessons.
2. Put **`catalog.json`** in it. A ready one with 20 free-to-air channels is in `lessons-repo/catalog.json`
   in this delivery — upload that.
3. In `wrangler.toml`, set `GH_OWNER`, `GH_REPO`, `GH_PATH`, `GH_BRANCH` to that repo.
4. Deploy the Worker and set the app key:

   ```
   cd worker
   npx wrangler secret put APP_KEY     # any long random string; also goes in the app
   npx wrangler deploy
   ```

   (If your catalogue repo is **private**, also run `npx wrangler secret put GH_TOKEN` with a
   read-only GitHub token.)
5. Wrangler prints your Worker URL. Open `https://<it>.workers.dev/playlist?app=YOUR_KEY` in a browser
   — you should see an M3U whose channel links all point back at the Worker. That's the source staying
   hidden.
6. In the app, set `app/src/main/java/com/zaa/player/Managed.java`:

   ```java
   public static final String WORKER_PLAYLIST_URL =
       "https://<it>.workers.dev/playlist?app=YOUR_KEY";
   ```

   Rebuild the APK. The locked **Lessons** playlist now loads through the Worker.

## Switch to your own lessons later

1. Upload your lesson videos to **Cloudflare Stream**, turn on **Require signed URLs**, and copy each
   **UID** into `catalog.json` as `"uid"` (instead of `"url"`).
2. Make a Stream **signing key** (key id + private JWK). In `wrangler.toml` set
   `CF_CUSTOMER_SUBDOMAIN` and `STREAM_KEY_ID`; add the secret `STREAM_KEY_JWK`.
3. Redeploy. Those channels now play through signed, expiring links.

## Notes

- The `app` key stops casual calls, but it sits inside the APK — treat it as a latch. For your own
  lessons, the real protection is the signed, expiring Stream links.
- **Bunny Stream instead of Cloudflare:** see the commented `signStreamUrl` at the bottom of
  `src/worker.js`.
- **Per-student playlists (later):** have the app send a student token instead of the shared key and
  return a different catalogue per student.
