# abah2jer gatekeeper Worker — registered users only, 1 device per code

Gives each registered user their own playlist, bound to their one device, with the real stream address hidden and links signed.

## DASH and HLS browser playback

The bundled web player supports both formats:

- DASH (`.mpd`) is played by Shaka Player with ClearKey DRM support.
- HLS (`.m3u8`) prefers hls.js and falls back to native browser HLS (Safari/iOS).
- `#KODIPROP:inputstream.adaptive.license_key` and `license_type=...clearkey` are parsed by the browser. Hex and unpadded Base64URL key material are converted to Shaka's unpadded Base64URL `clearKeys` format.

The web player must be served over HTTPS or localhost for browser EME/ClearKey playback. Upstream CORS and origin restrictions remain controlled by the CDN. A worker `302` CORS header does not grant CORS access to responses from the upstream host.

## Playlist parts

`/playlist` merges `catalog.json` with every `.m3u`/`.m3u8` in X001. Building one reply from a very large list runs past Cloudflare's CPU limit, and Cloudflare then answers HTTP 503. So the playlist is served in parts of about 256 KB of source lists each (`/playlist?code=…&device=…&part=N`). A list bigger than that is cut into several parts at channel boundaries, read with HTTP Range requests. Part 0's first line, `#EXTM3U x-abah2jer-parts="COUNT"`, says how many parts there are. The app and the web player fetch them all and merge them. Each `/play` link names its part, so playing a channel reads only that part.

Apps from before parts don't send `part`. They get everything in one reply while X001 stays under 800 KB, and only part 0 beyond that.
