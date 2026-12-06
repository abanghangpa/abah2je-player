package com.zaa.player;

import android.content.Context;

import java.util.List;

/**
 * The built-in, locked default playlist.
 *
 * <p>abah2jer still plays only the playlists the user adds — this adds one playlist on top that the
 * app controls: it can't be edited, renamed, deleted, hidden, exported or shared. The user's own
 * "Add playlist" flow is untouched.
 *
 * <p>Two ways to point it at your content, in order of precedence:
 * <ol>
 *   <li>{@link #REPO_URL} — a GitHub repo of playlists. The app loads EVERY {@code .m3u} it finds and
 *       auto-adds new ones, so you add lessons/channels by dropping files in the repo, no rebuild.
 *       Best for several lists. The repo must be public (or the app can't read it without a token).</li>
 *   <li>{@link #WORKER_PLAYLIST_URL} — a single M3U link, or your Worker's endpoint (which hides the
 *       real source and signs links). Used only when REPO_URL is empty.</li>
 * </ol>
 * Leave both empty to disable the built-in playlist (the app then behaves as before).
 */
public final class Managed {

    private Managed() {}

    /**
     * A GitHub repo whose {@code .m3u} files become the built-in playlist's lists. New files added to
     * the repo are picked up automatically. Public repos only.
     * e.g. "https://github.com/abanghangpa/X001"
     */
    public static final String REPO_URL = "https://github.com/abanghangpa/X001";

    /**
     * A single M3U link, or the Worker's "/playlist?app=KEY" endpoint. Used only when {@link #REPO_URL}
     * is empty. The Worker keeps the real source hidden and signs short-lived links (see worker/).
     */
    public static final String WORKER_PLAYLIST_URL = "";

    /** The name shown for the built-in playlist. */
    public static final String NAME = "abah2jer";

    /** -1 off, 0 every time the app opens, otherwise every N hours. */
    public static final int REFRESH_HOURS = 0;

    /** A fixed id so the seeded playlist is recognised and re-seeded if it ever goes missing. */
    public static final String ID = "managed-default";

    /** Is this the built-in, locked playlist? */
    public static boolean isManaged(Source s) {
        return s != null && (s.managed || ID.equals(s.id));
    }

    /** Is the built-in playlist present? */
    public static boolean exists(Context c) {
        for (Source s : Store.sources(c)) if (isManaged(s)) return true;
        return false;
    }

    /**
     * Adds the built-in playlist if it isn't there. Called on every launch, so the playlist is
     * permanent: it comes back on the next start even if its data is ever cleared. Does nothing when
     * neither {@link #REPO_URL} nor {@link #WORKER_PLAYLIST_URL} is set.
     */
    public static void seedIfNeeded(Context c) {
        if (exists(c)) return;
        boolean repo = !REPO_URL.trim().isEmpty();
        boolean single = !WORKER_PLAYLIST_URL.trim().isEmpty();
        if (!repo && !single) return;

        Source s = new Source();
        s.id = ID;
        s.managed = true;
        s.name = NAME;
        s.refreshHours = REFRESH_HOURS;
        if (repo) {
            // every .m3u in the repo becomes a list; new ones are added automatically on the next scan
            s.type = Source.TYPE_REPO;
            s.repo = REPO_URL.trim();
            s.autoAddNew = true;
            // parts/knownPaths are filled on the first load (see ChannelLoader.syncWithRepo)
        } else {
            s.type = Source.TYPE_URL;
            s.url = WORKER_PLAYLIST_URL.trim();
        }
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
