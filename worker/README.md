# abah2jer gatekeeper Worker — registered users only, 1 device per code

Gives each registered user their own playlist, bound to their one device, with the real stream address hidden and links signed.

## DASH and HLS browser playback

The bundled web player supports both formats:

- DASH (`.mpd`) is played by Shaka Player with ClearKey DRM support.
- HLS (`.m3u8`) prefers hls.js and falls back to native browser HLS (Safari/iOS).
- `#KODIPROP:inputstream.adaptive.license_key` and `license_type=...clearkey` are parsed by the browser. Hex and unpadded Base64URL key material are converted to Shaka's unpadded Base64URL `clearKeys` format.

The web player must be served over HTTPS or localhost for browser EME/ClearKey playback. Upstream CORS and origin restrictions remain controlled by the CDN. A worker `302` CORS header does not grant CORS access to responses from the upstream host.
