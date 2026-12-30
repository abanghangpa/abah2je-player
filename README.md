# abah2jer

An ad-free IPTV player for Android phones, tablets, Android TV and TV boxes.

abah2jer **does not provide any channels**. It plays the playlists you add yourself: M3U links or files, Xtream Codes logins, or playlists kept in a GitHub repository.

## Features

- **All your playlists in one place.** Every playlist loads together. Browse by Favourites, Recently watched, All, Online, Offline, A–Z, Quality, or by playlist and group.
- **Channel checking.** Channels are checked in the background and marked online, offline or DRM-protected. Offline channels are re-checked less and less often.
- **Player.** Rewind live TV where the stream allows it, switch to another version of a channel (HD, SD or backup), pick audio and captions, match the TV's refresh rate, even out volume, and use picture-in-picture on phones.
- **Made for the remote.** On a TV or TV box: ▲/▼ or CH+/CH− change channel, number keys jump to a channel, OK opens the controls (move between the buttons with the arrows, Back closes them), and holding OK — or the ⋯ button — opens the full menu, so remotes without a Menu key reach everything. Back on the main screen clears a search first and asks for a second press before closing the app. Boxes that don't declare Android TV are still treated as TVs when they have no touchscreen.
- **Keys and headers from playlists.** Reads ClearKey and Widevine licence details and HTTP headers written in M3U tags (`#KODIPROP`, `#EXTVLCOPT`, `#EXTHTTP`, `|Header=` suffixes). Supports `tvg-chno` channel numbers.
- **JSON channel lists.** Add a server's JSON channel list (`.json` or `.json.gz`) as a playlist. abah2jer finds the channels wherever they sit (a list, a map keyed by id, or nested under regions), reads names, logos, groups, numbers, licences and headers, and builds each stream link from a pattern you give, such as `https://host/play/{id}.m3u8` (`{key}` and `{parent}` cover lists keyed by id and by region). Tap **Test** to see how many channels the pattern gives.
- **Home Theatre.** A separate section for movies and shows, played from your own [AIOStreams](https://aiostreams.elfhosted.com) or another Stremio add-on. Set the add-on up on its website, copy its manifest link and paste it into Home Theatre (or into search). Signed-in users can get one preloaded: see `THEATRE_MANIFEST` in [worker/README.md](worker/README.md). Browse posters by catalog and genre, search, pick an episode, and continue where you left off; the next episode starts by itself. A film has its own controls: ◀/▶ move along it (hold to go faster; it jumps once, when you stop or press OK), OK, ▲ or ▼ opens the bar with −10, +30, the episodes, and Subtitles, Sound, Links, Speed and Picture by name. If a link can't start, the next one is tried (separately from how live TV swaps links), and **Links** lists them all with quality and size. Add-ons that only give links (as AIOStreams does by default) are browsed with Stremio's public catalog, Cinemeta. Direct links are tried first. Torrents can play too, without a debrid account, once you turn them on in Home Theatre → ⚙ → Torrents: they're off by default because others can see your IP address and your device shares parts of the film while you watch. They need Android 7+ and an ARM device, use Wi-Fi only unless you allow mobile data, are kept on the storage with the most room (a USB drive or SD card included), and are deleted when you leave it. A film that doesn't fit is fetched in sections, each deleted once watched, so about 0.5 GB free is enough for any size. The best-shared one for its size that suits the device is tried first, a little is loaded ahead before it starts, and one you pick yourself is never swapped for another. The link moves with **Share setup**, so you needn't type it on a TV, and holding the Home Theatre button puts the section behind the parent PIN.
- **Import from Kodi add-ons.** On the Add playlist screen, tap **Import from a Kodi add-on or repo…** and give it an add-on or repository zip, a repo's `addons.xml`, a GitHub repo link, or a Kodi source folder link. abah2jer reads the add-on's files without running any code and takes out the M3U playlists, Xtream logins, JSON channel lists (with the stream link pattern next to them) and direct stream links it finds (base64-hidden links included). Add-ons that only work out their streams inside Kodi at play time can't be imported.
- **Gets past DNS blocking.** When a Wi-Fi network or ISP blocks a playlist or stream server by its name (the name doesn't resolve, or points at 0.0.0.0, a LAN address or a block page), abah2jer looks the server up over DNS over HTTPS (Cloudflare, then Google) and connects anyway. Short links such as `bit.ly/…` or `tinyurl.com/…` work as playlist links too: they are followed to the real playlist. A network that blocks the server's address itself, rather than its name, still blocks it; for the built-in playlist, add a custom domain to the Worker and list it in `Managed.WORKER_MIRRORS`.
- **Local sources.** Links served on the device or the local network — `localhost`, `127.x.x.x`, `[::1]` or a LAN address — are used as they are, without DNS tricks, and are checked and played even when the internet is down. When nothing answers there, the error says the local stream app or server didn't respond, instead of blaming the channel.
- **Family.** A parent PIN with a recovery code locks playlists, lists or groups. A daily screen-time limit (30 minutes to 4 hours) locks the player until a parent enters the PIN.
- **Share setup.** Send playlists, favourites and settings from a phone to a TV box over Wi-Fi. The transfer is encrypted with the code shown on the TV. You can also save the setup as a backup file.

## Install

1. Download the latest `abah2jer-x.y.z.apk` from [Releases](https://github.com/abanghangpa/abah2je-player/releases).
2. Open it on the device. Android asks you to allow installing apps from that source. If Play Protect warns about an unknown app, choose **Install anyway**.
3. Open abah2jer and add a playlist: **Settings → Playlists → Manage playlists → + Add playlist**.

Updates install over the old version and keep your playlists and settings. Requires Android 5.0 or newer.

The app checks for updates through the Worker (`/update`) and downloads them from it (`/apk`, always the latest APK), so it never contacts GitHub itself. The Worker reads this repo's releases on the server; if the repo is made private, add an `APP_GH_TOKEN` secret (a read token for this repo) and run **Actions → Deploy Worker**.

## Building

The app is built by GitHub Actions (`.github/workflows/build.yml`) on every push and pull request. Each build runs:

1. a check that the signing key is abah2jer's (by certificate fingerprint);
2. unit tests (`gradle testReleaseUnitTest`);
3. lint (`gradle lintRelease`), where errors fail the build;
4. a signed release APK, uploaded as a build artifact.

**Publishing a release** happens only when you ask: go to **Actions → Build APK → Run workflow** on `main`. The release is tagged `v1.0.<run number>`.

**Signing** needs two repository secrets:

| Secret | What it is |
| --- | --- |
| `KEYSTORE_BASE64` | The signing keystore, base64-encoded |
| `KEYSTORE_PASSWORD` | Its store and key password (alias `tonton`) |

Keep an offline backup of the keystore. Without it, the app can never be updated again.

**Crash reports** (optional): add a `SENTRY_DSN` secret with the DSN of a Sentry Android project. Release builds then send anonymous crash reports, freezes (ANRs) and playlist / Kodi / repo / YouTube errors, and when a TV remote seems stuck (arrows, OK and Back only), with every link cut down so no login, password or token leaves the phone. Users can turn it off under **Settings → Setup → Send crash reports**. Without the secret the app builds with reporting off and the switch is hidden.

## Code layout

The two big screens are split into layers, one file per area. Each layer extends the one below it, and the last one is the real Activity. Shared fields and helpers live in the base layer. A method that a lower layer calls but a higher layer defines is declared `abstract` in the base.

- **Main screen:** `MainBase` → `MainLibrary` (loading, refresh, filtering) → `MainGroups` (sidebar, chips, numbering) → `MainOffline` (offline checks, sweep) → `MainWatching` (Continue watching, links, favourites) → `MainRowActions` (rename, hide, delete) → `MainParental` (PIN, locks, screen time) → `MainSetupShare` (setup transfer, logs) → `MainSettings` → `MainActivity` (lifecycle, layout, navigation)
- **Player screen:** `PlayerBase` → `PlayerDataMeter` (mobile data, network waits) → `PlayerTheatre` (Home Theatre links, resume, next episode) → `PlayerRecovery` (errors, retries, backup copies) → `PlayerTracks` (quality, audio, captions) → `PlayerScreenTime` → `PlayerYouTube` (YouTube, skips, ad breaks) → `PlayerControls` (controls, info box, casting, menu; `MovieControls` and `Scrub` for a film) → `PlayerEngine` (creating the player, its listeners, starting and switching channels) → `PlayerActivity` (lifecycle, picture-in-picture, keys)

- **Home Theatre:** `TheatreActivity` (the screen), `Stremio` (the add-on client), `TheatreStore` (the add-on link and Continue watching), `Torrents` (the switch and its rules), `TorrentLink`, `TorrentEngine` (libtorrent4j) and `TorrentSource` (feeds the player)

## Tests

Unit tests for the parsing code live in `app/src/test`. They cover playlists, inline keys, Xtream links, GitHub repo links, Kodi add-on import, upstream hints and quality tiers — and, with a real web server on 127.0.0.1, that local (`localhost` / LAN) sources are found, checked and fetched. Run them with:

```
gradle testReleaseUnitTest
```
