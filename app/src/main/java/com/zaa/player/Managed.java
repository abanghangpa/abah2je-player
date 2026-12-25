package com.zaa.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import java.util.List;
import java.util.UUID;

/**
 * The built-in, locked default playlist — and the access-code sign-in that gates it.
 *
 * <p>abah2jer still plays only the playlists the user adds; this adds one playlist on top that the app
 * controls and that can't be edited, renamed, deleted, hidden, exported or shared. The user's own
 * "Add playlist" flow is untouched.
 *
 * <p>Three ways to point it at content, in order of precedence:
 * <ol>
 *   <li>{@link #WORKER_BASE} — the Worker, with per-user access codes. The user signs in with a code;
 *       the code is bound to their one device; the Worker returns only that user's lists and signs the
 *       links. This is the "registered users only, no sharing" setup.</li>
 *   <li>{@link #REPO_URL} — every {@code .m3u} in a public GitHub repo (no sign-in). Used for testing.</li>
 *   <li>{@link #WORKER_PLAYLIST_URL} — a single M3U link (no sign-in).</li>
 * </ol>
 * All empty: no built-in playlist (the app behaves as before).
 */
public final class Managed {

    private Managed() {}

    /**
     * The Worker's base address, e.g. "https://abah2je.<your-subdomain>.workers.dev". When set, the
     * built-in playlist is gated by an access code (see sign-in below) and this takes precedence over
     * the two test options. Empty = no sign-in.
     */
    public static final String WORKER_BASE = "https://abah2je.jimi72797.workers.dev";

    /**
     * Other addresses of the same Worker, tried in order when {@link #WORKER_BASE} can't be reached
     * (some Wi-Fi networks block every *.workers.dev address). E.g. a custom domain added to the
     * Worker in Cloudflare (Workers &amp; Pages → abah2je → Settings → Domains &amp; Routes), such as
     * "https://tv.example.com". The Worker builds its /play links from the address it was reached on,
     * so channels then play through the mirror too.
     */
    public static final String[] WORKER_MIRRORS = {};

    /** TEST: every .m3u in this public repo becomes a list (no sign-in). Used only when WORKER_BASE is empty. */
    public static final String REPO_URL = "https://github.com/abanghangpa/X001";

    /** TEST: a single M3U link (no sign-in). Used only when WORKER_BASE and REPO_URL are empty. */
    public static final String WORKER_PLAYLIST_URL = "";

    /** The name shown for the built-in playlist. */
    public static final String NAME = "abah2jer";

    /** -1 off, 0 every time the app opens, otherwise every N hours. */
    public static final int REFRESH_HOURS = 0;

    /** A fixed id so the seeded playlist is recognised and re-seeded if it ever goes missing. */
    public static final String ID = "managed-default";

    private static final String AUTH_PREFS = "abah2jer";
    private static final String KEY_CODE = "code";
    private static final String KEY_DEVICE = "device";

    /** Is this the built-in, locked playlist? */
    public static boolean isManaged(Source s) {
        return s != null && (s.managed || ID.equals(s.id));
    }

    /** Is the built-in playlist present? */
    public static boolean exists(Context c) {
        for (Source s : Store.sources(c)) if (isManaged(s)) return true;
        return false;
    }

    // ---- access-code sign-in --------------------------------------------

    /** The content is gated by an access code (the Worker is configured). */
    public static boolean authMode() {
        return !WORKER_BASE.trim().isEmpty();
    }

    /** The signed-in code, or null. */
    public static String code(Context c) {
        String s = auth(c).getString(KEY_CODE, null);
        return s == null || s.isEmpty() ? null : s;
    }

    public static boolean isSignedIn(Context c) {
        return authMode() && code(c) != null;
    }

    /** A random id for this install, made once and kept, so a code can be bound to one device. */
    public static String deviceId(Context c) {
        SharedPreferences p = auth(c);
        String id = p.getString(KEY_DEVICE, null);
        if (id == null || id.isEmpty()) {
            id = UUID.randomUUID().toString();
            p.edit().putString(KEY_DEVICE, id).apply();
        }
        return id;
    }

    /** What the Worker said about a code at sign-in. */
    public enum Check { OK, INVALID, IN_USE, UNREACHABLE, UNKNOWN }

    /**
     * Asks the Worker whether {@code code} is valid for this device (trying each of its addresses).
     * Blocking: call off the main thread. {@link Check#UNKNOWN} means the Worker is older than the
     * /signin check (or replied something unexpected): go ahead as before and let the playlist decide.
     */
    public static Check checkCode(Context c, String code) {
        String base = WORKER_BASE.trim();
        if (base.isEmpty()) return Check.UNKNOWN;
        String path = base + "/signin?code=" + Uri.encode(code.trim()) + "&device=" + Uri.encode(deviceId(c));
        boolean reached = false;
        for (int n = 0; ; n++) {
            String url = onMirror(path, n);
            if (url == null) break;
            try {
                return parseCheck(Http.getString(c, url, Http.DEFAULT_UA));
            } catch (Http.HttpError e) {
                reached = true;  // the Worker answered, just not with a check (e.g. 404 before redeploy)
                break;
            } catch (Exception e) {
                // can't reach this address: try the next mirror
            }
        }
        return reached ? Check.UNKNOWN : Check.UNREACHABLE;
    }

    /**
     * Home Theatre's preloaded add-on for the signed-in code, or null when there is none (or the code
     * isn't accepted). Blocking: call off the main thread. Throws when the Worker can't be reached.
     */
    static String theatreManifest(Context c) throws java.io.IOException {
        if (!isSignedIn(c)) return null;
        String path = WORKER_BASE.trim() + "/theatre?code=" + Uri.encode(code(c)) + "&device=" + Uri.encode(deviceId(c));
        java.io.IOException failed = null;
        for (int n = 0; ; n++) {
            String url = onMirror(path, n);
            if (url == null) throw failed;
            try {
                return parseTheatre(Http.getString(c, url, Http.DEFAULT_UA));
            } catch (Http.HttpError e) {
                if (e.code == 401 || e.code == 403 || e.code == 404) return null; // refused, or an older Worker
                failed = e;
            } catch (java.io.IOException e) {
                failed = e;
            }
        }
    }

    /** {"manifest":"https://…/manifest.json"} from /theatre; null when empty. */
    static String parseTheatre(String json) {
        try {
            return Stremio.manifestLink(new org.json.JSONObject(json).optString("manifest", ""));
        } catch (org.json.JSONException e) {
            return null;
        }
    }

    /** {"ok":true,…} or {"ok":false,"reason":"invalid"|"in_use"|…} from /signin. */
    static Check parseCheck(String json) {
        try {
            org.json.JSONObject o = new org.json.JSONObject(json);
            if (o.optBoolean("ok", false)) return Check.OK;
            String r = o.optString("reason", "");
            if ("invalid".equals(r) || "missing".equals(r)) return Check.INVALID;
            if ("in_use".equals(r)) return Check.IN_USE;
        } catch (Exception ignored) {
            // not JSON: an older Worker
        }
        return Check.UNKNOWN;
    }

    /**
     * The Worker turned the saved code down while loading the built-in playlist (HTTP 401/403), and
     * /signin says why. Shown instead of a bare "HTTP 403" and an empty playlist.
     */
    public static final class AccessDenied extends java.io.IOException {
        public final Check reason;

        public AccessDenied(Check reason) {
            super(reason == Check.IN_USE ? "your code is in use on another device" : "your code isn't valid");
            this.reason = reason;
        }
    }

    /** The last access problem seen this launch (null = none), for the Settings row. */
    public static volatile Check lastProblem;

    /**
     * The Worker refused the playlist with {@code e}: if /signin confirms the code is in use elsewhere
     * or not valid, an {@link AccessDenied} saying so; otherwise null (keep the original error).
     * Blocking: call off the main thread.
     */
    static AccessDenied explainRefusal(Context c, Http.HttpError e) {
        if (!authMode() || (e.code != 401 && e.code != 403) || e.limited) return null;
        String code = code(c);
        Check r = code == null ? Check.INVALID : checkCode(c, code);
        if (r != Check.IN_USE && r != Check.INVALID) return null;
        lastProblem = r;
        return new AccessDenied(r);
    }

    /** Save the code and (re)create the built-in playlist pointing at the Worker with code + device. */
    public static void signIn(Context c, String code) {
        auth(c).edit().putString(KEY_CODE, code == null ? "" : code.trim()).apply();
        lastProblem = null;
        seedIfNeeded(c);
        Store.cacheFile(c, ID).delete();
    }

    /** Forget the code and remove the built-in playlist. */
    public static void signOut(Context c) {
        auth(c).edit().remove(KEY_CODE).apply();
        TheatreStore.setPreloaded(c, null);
        lastProblem = null;
        Store.deleteSource(c, ID);
    }

    /**
     * {@code url} moved to the n-th mirror (0 is {@link #WORKER_BASE} itself), or null when there's no
     * such mirror or {@code url} isn't on the Worker.
     */
    static String onMirror(String url, int n) {
        String base = WORKER_BASE.trim();
        if (n == 0) return url;
        if (base.isEmpty() || url == null || !url.startsWith(base) || n > WORKER_MIRRORS.length) return null;
        String mirror = WORKER_MIRRORS[n - 1].trim();
        while (mirror.endsWith("/")) mirror = mirror.substring(0, mirror.length() - 1);
        return mirror.isEmpty() ? null : mirror + url.substring(base.length());
    }

    private static String playlistUrl(Context c) {
        return WORKER_BASE.trim() + "/playlist?code=" + Uri.encode(code(c)) + "&device=" + Uri.encode(deviceId(c));
    }

    private static SharedPreferences auth(Context c) {
        return c.getSharedPreferences(AUTH_PREFS, Context.MODE_PRIVATE);
    }

    // ---- seeding --------------------------------------------------------

    /**
     * Adds (or refreshes) the built-in playlist. Called on every launch, so it's permanent.
     * In auth mode it exists only while signed in, and its URL is rebuilt from the current code + device.
     */
    public static void seedIfNeeded(Context c) {
        if (authMode()) {
            if (!isSignedIn(c)) {           // signed out: no built-in playlist
                if (exists(c)) Store.deleteSource(c, ID);
                return;
            }
            Source s = managedSource(c);
            s.type = Source.TYPE_URL;
            s.url = playlistUrl(c);
            save(c, s);
            return;
        }
        // test modes (no sign-in)
        if (exists(c)) return;
        boolean repo = !REPO_URL.trim().isEmpty();
        boolean single = !WORKER_PLAYLIST_URL.trim().isEmpty();
        if (!repo && !single) return;
        Source s = managedSource(c);
        if (repo) {
            s.type = Source.TYPE_REPO;
            s.repo = REPO_URL.trim();
            s.autoAddNew = true;
        } else {
            s.type = Source.TYPE_URL;
            s.url = WORKER_PLAYLIST_URL.trim();
        }
        save(c, s);
    }

    private static Source managedSource(Context c) {
        for (Source s : Store.sources(c)) if (isManaged(s)) return s;
        Source s = new Source();
        s.id = ID;
        return s;
    }

    private static void save(Context c, Source s) {
        s.managed = true;
        s.name = NAME;
        s.refreshHours = REFRESH_HOURS;
        Store.saveSource(c, s);
        Store.cacheFile(c, s.id).delete();
        if (Store.current(c) == null) Store.setCurrent(c, s.id);
    }

    /** Strips the built-in playlist out of a list, so it's never written to a backup or sent to a TV. */
    public static List<Source> withoutManaged(List<Source> sources) {
        List<Source> out = new java.util.ArrayList<>();
        for (Source s : sources) if (!isManaged(s)) out.add(s);
        return out;
    }
}
