package com.zaa.player;

import android.content.Context;

import java.util.List;

/**
 * The built-in, locked default playlist.
 *
 * <p>abah2jer still plays only the playlists the user adds — this adds one playlist on top that the
 * app controls: it loads from your own server (a Cloudflare Worker), can't be edited, renamed,
 * deleted, hidden, exported or shared, and its address is never shown anywhere in the app. The user's
 * own "Add playlist" flow is untouched.
 *
 * <p>The Worker never puts the real video address (Cloudflare Stream / Bunny) in the playlist. Each
 * channel points back at the Worker, which signs a short-lived link at play time and redirects to it.
 * So the source is never stored on the phone, and a copied link stops working within minutes.
 *
 * <p><b>To switch this on:</b> set {@link #WORKER_PLAYLIST_URL} to your Worker's playlist address.
 * While it is empty, nothing is seeded and the app behaves exactly as before.
 */
public final class Managed {

    private Managed() {}

    /**
     * The built-in playlist's source: your Worker's playlist endpoint. After you deploy the Worker
     * (see the worker/ folder), paste its address here, e.g.
     * "https://abah2je.<your-subdomain>.workers.dev/playlist?app=YOUR_APP_KEY".
     *
     * The Worker reads the channel list from a separate GitHub repo and hands the app only Worker
     * links; the real stream address never reaches the phone. For the free-to-air test channels the
     * Worker just redirects; for your own lessons it signs a short-lived Cloudflare Stream link.
     *
     * Leave empty to disable the built-in playlist entirely (the app then behaves as before).
     *
     * TEST (current): pointing straight at a public free-to-air list in this repo, so the locked
     * playlist can be tried without any backend. Swap this for the Worker URL when ready.
     */
    public static final String WORKER_PLAYLIST_URL =
            "https://raw.githubusercontent.com/abanghangpa/abah2je-player/main/test/abah2jer-test.m3u";

    /** The name shown for the built-in playlist. */
    public static final String NAME = "Free-to-air (test)";

    /** -1 off, 0 every time the app opens, otherwise every N hours. Catalogue changes appear on refresh. */
    public static final int REFRESH_HOURS = 0;

    /** A fixed id so the seeded playlist is recognised and re-seeded if it ever goes missing. */
    public static final String ID = "managed-default";

    /** Is this the built-in, locked playlist? */
    public static boolean isManaged(Source s) {
        return s != null && (s.managed || ID.equals(s.id));
    }

    /** Is any playlist in the list the built-in one? */
    public static boolean exists(Context c) {
        for (Source s : Store.sources(c)) if (isManaged(s)) return true;
        return false;
    }

    /**
     * Adds the built-in playlist if it isn't there. Called on every launch, so the playlist is
     * permanent: it comes back on the next start even if its data is ever cleared. Does nothing when
     * {@link #WORKER_PLAYLIST_URL} is empty.
     */
    public static void seedIfNeeded(Context c) {
        if (WORKER_PLAYLIST_URL.trim().isEmpty()) return;
        if (exists(c)) return;
        Source s = new Source();
        s.id = ID;
        s.managed = true;
        s.type = Source.TYPE_URL;
        s.url = WORKER_PLAYLIST_URL.trim();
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
