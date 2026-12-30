package com.zaa.player;

import android.app.AlertDialog;
import android.view.View;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Main screen: loading playlists, refreshing them and filtering the channel list.
 * Part of {@link MainActivity}, split into layers to keep each file small: MainBase -> MainLibrary -> MainGroups -> MainOffline -> MainWatching -> MainRowActions -> MainParental -> MainSetupShare -> MainSettings -> MainActivity.
 */
abstract class MainLibrary extends MainBase {
    static final int SYNC_FILTER_LIMIT = 3000;

    static final Set<String> REFRESHED_THIS_LAUNCH = new HashSet<>();
    final Map<String, String> loadErrors = new HashMap<>();
    /** Failed downloads tried again so far, per playlist (see LoadRetry). */
    final Map<String, Integer> loadRetries = new HashMap<>();
    /** Playlists waiting to be tried again. */
    final Map<String, Runnable> waitingRetries = new HashMap<>();
    boolean firstLoadDone;
    /** The access-code problem dialog has been shown this launch (don't repeat it on every refresh). */
    boolean accessProblemShown;

    void setSources(List<Source> list) {
        sources = list;
        sourcesById.clear();
        for (Source s : list) sourcesById.put(s.id, s);
    }

    // =====================================================================================
    // Loading playlists
    // =====================================================================================

    void showEmpty() {
        channelsBySource.clear();
        rebuildGroups();
        status.setText(Managed.authMode()
                ? "Not signed in. Open Settings → abah2jer to sign in with your access code, or Settings → Playlists to add your own."
                : "No playlist yet. Open Settings → Playlists to add your M3U link, Xtream login or GitHub repo.");
    }

    void loadSources(final List<Source> which, final boolean refresh, final boolean background) {
        final int token = loadToken;
        for (final Source s : which) {
            final boolean hadCache = Store.cacheFile(this, s.id).exists();
            loadingCount++;
            progress.setVisibility(View.VISIBLE);
            if (background) status.setText("Updating " + nameOf(s) + "…");
            else if (refresh || !hadCache) status.setText("Downloading " + nameOf(s) + "…");
            else status.setText("Loading " + nameOf(s) + "…");
            final String verb = background ? "Updating " : refresh || !hadCache ? "Downloading " : "Loading ";
            final boolean showPartial = !hadCache && !background && !channelsBySource.containsKey(s.id);
            final long[] lastShown = {0};
            final ChannelLoader.Listener listener = new ChannelLoader.Listener() {
                @Override
                public void progress(String text) {
                    long now = WrongClock.ticks();
                    if (now - lastShown[0] < 250 && !text.startsWith("0 /")) return; // keep the screen calm
                    lastShown[0] = now;
                    runOnUiThread(() -> {
                        if (isFinishing() || token != loadToken) return;
                        status.setText(verb + nameOf(s) + ": " + text);
                    });
                }

                @Override
                public void partial(List<Channel> soFar) {
                    if (!showPartial) return; // a refresh keeps showing the old channels until it's done
                    runOnUiThread(() -> {
                        if (isFinishing() || token != loadToken || building) return;
                        channelsBySource.put(s.id, soFar);
                        rebuildGroups(); // you can start watching while the rest download
                    });
                }
            };
            exec.execute(() -> {
                List<Channel> list = null;
                Throwable err = null;
                long t0 = WrongClock.ticks();
                try {
                    list = ChannelLoader.load(getApplicationContext(), s, refresh, listener);
                    AppLog.i("playlist", nameOf(s) + ": " + list.size() + " channels "
                            + (refresh || !hadCache ? "downloaded" : "from saved copy") + " in "
                            + (WrongClock.ticks() - t0) + " ms");
                } catch (Throwable e) {
                    err = e;
                    AppLog.e("playlist", nameOf(s) + " couldn't load: " + e.getClass().getSimpleName()
                            + " " + e.getMessage());
                }
                final List<Channel> result = list;
                final Throwable error = err;
                final String notice = ChannelLoader.takeNotice();
                runOnUiThread(() -> {
                    if (isFinishing() || token != loadToken) return;
                    loadingCount = Math.max(0, loadingCount - 1);
                    if (result != null) {
                        if (refresh || !hadCache) REFRESHED_THIS_LAUNCH.add(s.id);
                        loadErrors.remove(s.id);
                        loadRetries.remove(s.id);
                        channelsBySource.put(s.id, result);
                    } else {
                        String msg = WrongClock.blamedFor(error) ? "secure connection refused: check this device's date and time"
                                : error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
                        loadErrors.put(s.id, msg);
                        if (error instanceof Managed.AccessDenied && !accessProblemShown) {
                            accessProblemShown = true;
                            showAccessProblem(((Managed.AccessDenied) error).reason);
                        }
                        if (!background && !channelsBySource.containsKey(s.id)) {
                            channelsBySource.put(s.id, new ArrayList<>());
                        }
                        scheduleRetry(s, refresh, error);
                    }
                    if (notice != null) {
                        Toast.makeText(MainLibrary.this, nameOf(s) + ": " + notice, Toast.LENGTH_LONG).show();
                    } else if (result != null && !hadCache && !background && result.size() <= HUGE_PLAYLIST) {
                        Toast.makeText(MainLibrary.this, String.format(Locale.US, "%s added: %,d channels",
                                nameOf(s), result.size()), Toast.LENGTH_LONG).show();
                    }
                    if (result != null && !hadCache && !background && result.size() > HUGE_PLAYLIST) {
                        adviseHugePlaylist(s, result.size());
                    }
                    rebuildGroups();
                    if (loadingCount == 0) {
                        if (!background) maybeAutoRefresh();
                        checkOffline(refresh);
                    }
                });
            });
        }
    }

    /**
     * A download that failed for network reasons is tried again after 3 s, 10 s, then 30 s. A playlist with nothing
     * to show yet is then tried every minute, so the screen never stays empty until the app is reopened.
     */
    void scheduleRetry(final Source s, final boolean refresh, Throwable error) {
        int tries = loadRetries.containsKey(s.id) ? loadRetries.get(s.id) + 1 : 1;
        final boolean empty = nothingFrom(s);
        long delay = LoadRetry.worthRetrying(error) ? LoadRetry.delayBefore(tries, empty) : -1;
        if (delay < 0) {
            loadRetries.remove(s.id);
            return;
        }
        loadRetries.put(s.id, tries);
        final boolean steady = tries > LoadRetry.DELAYS_MS.length;
        AppLog.w("playlist", nameOf(s) + ": trying again in " + delay / 1000 + " s"
                + (WrongClock.behind() ? " (this device's clock isn't set: it says " + WrongClock.today() + ")" : ""));
        final int token = loadToken;
        final Runnable again = new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed() || token != loadToken) return;
                if (steady && !inFront) { // no downloads every minute behind the player or another app
                    handler.postDelayed(this, delay);
                    return;
                }
                waitingRetries.remove(s.id);
                loadAgain(s, refresh);
            }
        };
        waitingRetries.put(s.id, again);
        handler.postDelayed(again, delay);
    }

    boolean nothingFrom(Source s) {
        List<Channel> l = channelsBySource.get(s.id);
        return l == null || l.isEmpty();
    }

    private void loadAgain(Source s, boolean refresh) {
        List<Source> one = new ArrayList<>();
        one.add(s);
        loadSources(one, refresh, !nothingFrom(s));
    }

    /** The clock was set: what failed because of it is loaded right away, and the channel checks start. */
    void onClockSet() {
        if (isFinishing() || isDestroyed() || WrongClock.behind()) return;
        for (Source s : new ArrayList<>(sources)) {
            if (!loadErrors.containsKey(s.id)) continue;
            loadRetries.remove(s.id); // a try that's still busy and fails starts again from 3 s
            Runnable waiting = waitingRetries.remove(s.id);
            if (waiting != null) handler.removeCallbacks(waiting);
            else if (loadingCount > 0) continue;
            AppLog.i("playlist", nameOf(s) + ": the clock was set, loading it now");
            loadAgain(s, false);
        }
        LogoLoader.tryFailedAgain();
        channelAdapter.notifyDataSetChanged();
        updateStatus();
        startSweep();
    }

    void reloadEverything() {
        final android.content.Context app = getApplicationContext();
        modelExec.execute(() -> Store.cleanupOrphans(app)); // e.g. a deleted playlist's hidden entry
        loadToken++;
        loadingCount = 0;
        setSources(Store.sources(this));
        channelsBySource.clear();
        loadErrors.clear();
        loadRetries.clear();
        for (Runnable r : waitingRetries.values()) handler.removeCallbacks(r);
        waitingRetries.clear();
        if (sources.isEmpty()) {
            showEmpty();
            return;
        }
        loadSources(sources, false, false);
    }

    /** Big playlists cost real data to download: on mobile data, ask first. */
    void askRefreshSelected() {
        if (sources.isEmpty()) return;
        String sid = sourceIdOfKey(selectedKey);
        long kb = 0;
        int big = 0;
        for (Source s : sources) {
            if (sid != null && !s.id.equals(sid)) continue;
            if (isBig(s)) {
                big++;
                kb += Store.cacheFile(this, s.id).length() / 1024;
            }
        }
        if (big == 0 || !isMeteredNetwork()) {
            refreshSelected();
            return;
        }
        new TvDialog(this)
                .setTitle("Refresh on mobile data?")
                .setMessage(String.format(Locale.US, "This is a large playlist (about %,d MB). Lists that haven't "
                        + "changed are skipped, but the first refresh can still use a lot of data.", Math.max(1, kb / 1024)))
                .setPositiveButton("Refresh", (d, w) -> refreshSelected())
                .setNegativeButton("Wait for Wi-Fi", null)
                .show();
    }

    static final int BIG_PLAYLIST = 20000;
    static final int HUGE_PLAYLIST = 50000;

    /** Once, after adding a very large playlist: what it means for slower devices, and what to do. */
    void adviseHugePlaylist(Source s, int count) {
        android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
        boolean lowRam = am != null && am.isLowRamDevice();
        long maxMb = Runtime.getRuntime().maxMemory() / (1024 * 1024);
        AppLog.i("playlist", String.format(Locale.US, "%s: %,d channels added; app memory limit %d MB%s",
                nameOf(s), count, maxMb, lowRam ? " (low-memory device)" : ""));
        new TvDialog(this)
                .setTitle(String.format(Locale.US, "%s added: %,d channels", nameOf(s), count))
                .setMessage((lowRam ? "This device has little memory, so a playlist this big will likely be slow."
                        : "On TV boxes with 2 GB of memory or less, a playlist this big can make the app slow.")
                        + "\n\nIf it feels slow, untick lists you don't need: Playlists → edit "
                        + nameOf(s) + " → Find playlists."
                        + (Store.hideDuplicates(this) ? "\n\nThe same channel found in several lists is shown once." : "")
                        + "\n\nChecking which channels work runs in the background, starting with your "
                        + "favourites and the group you open.")
                .setPositiveButton("OK", null)
                .show();
    }

    boolean isBig(Source s) {
        List<Channel> l = channelsBySource.get(s.id);
        return l != null && l.size() > BIG_PLAYLIST;
    }

    boolean isMeteredNetwork() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    getSystemService(CONNECTIVITY_SERVICE);
            return cm != null && cm.isActiveNetworkMetered();
        } catch (Exception e) {
            return false;
        }
    }

    void refreshSelected() {
        if (sources.isEmpty()) return;
        String sid = sourceIdOfKey(selectedKey);
        List<Source> which = new ArrayList<>();
        for (Source s : sources) if (sid == null || s.id.equals(sid)) which.add(s);
        loadSources(which, true, false);
    }

    void maybeAutoRefresh() {
        if (loadingCount > 0) return;
        List<Source> due = new ArrayList<>();
        boolean metered = isMeteredNetwork();
        for (Source s : sources) {
            if (!channelsBySource.containsKey(s.id) || !isRefreshDue(s)) continue;
            if (metered && isBig(s)) { // large playlists wait for Wi-Fi to update on their own
                AppLog.i("playlist", nameOf(s) + ": update due, waiting for Wi-Fi (on mobile data)");
                continue;
            }
            due.add(s);
        }
        if (!due.isEmpty()) loadSources(due, true, true);
    }

    boolean isRefreshDue(Source s) {
        if (s.refreshHours < 0) return false;
        File cache = Store.cacheFile(this, s.id);
        if (!cache.exists()) return false;
        if (s.refreshHours == 0) return !REFRESHED_THIS_LAUNCH.contains(s.id);
        long age = System.currentTimeMillis() - cache.lastModified();
        return age >= s.refreshHours * 3600_000L;
    }

    void updateStatus() {
        progress.setVisibility(loadingCount > 0 || building ? View.VISIBLE : View.GONE);
        if (loadingCount > 0) return;
        if (!loadErrors.isEmpty() && WrongClock.behind()) {
            status.setText("Waiting for this device's clock (it says " + WrongClock.today()
                    + "). Channels load by themselves once it's set.");
            return;
        }
        StringBuilder b = new StringBuilder();
        int n = sources.size();
        b.append(n).append(n == 1 ? " playlist · " : " playlists · ")
                .append(String.format(Locale.US, "%,d channels", lib.uniqueAllCount));
        if (!loadErrors.isEmpty()) {
            List<String> bad = new ArrayList<>();
            for (Source s : sources) if (loadErrors.containsKey(s.id)) bad.add(nameOf(s));
            b.append(" · couldn't load ").append(android.text.TextUtils.join(", ", bad));
            if (bad.size() == 1) b.append(" (").append(loadErrors.values().iterator().next()).append(')');
            if (!waitingRetries.isEmpty()) b.append(" · trying again soon");
        } else if (lib.endedCount > 0 && (lib.checkedCount >= lib.all.size() || !Store.sweepEnabled(this))) {
            b.append(String.format(Locale.US, " · %,d ended live events hidden", lib.endedCount));
        } else if (lib.all.size() > 0 && lib.checkedCount < lib.all.size() && Store.sweepEnabled(this)) {
            int done = Math.min(lib.all.size(), lib.checkedCount + sweptNow.get());
            b.append(String.format(Locale.US, " · %s %,d / %,d links", sweeping.get() ? "checking" : "checked",
                    done, lib.all.size()));
        } else {
            b.append(Tv.is(this) ? " · hold OK on a channel for favourite, hide and more"
                    : " · long-press a channel to favourite");
        }
        status.setText(b.toString());
    }

    void applyLibrary(Library built) {
        lib = built;
        favCount = 0;
        for (Channel c : lib.all) if (favs.contains(c.key)) favCount++;
        if (!firstLoadDone && !lib.all.isEmpty()) {
            firstLoadDone = true;
            selectedKey = !lib.recentList.isEmpty() ? KEY_RECENT : favCount > 0 ? KEY_FAV : KEY_ALL;
        }
        if (resumeLastPending && !lib.recentList.isEmpty() && loadingCount == 0) {
            resumeLastPending = false; // reopen the channel you watched last
            openChannel(lib.recentList, 0);
        }
        applyPendingFavourite();
        buildGroupKeys();
        rebuildNumbers();
        rebuildContinue();
        requestFilter(true);
        updateStatus();
        startSweep();
    }

    // =====================================================================================
    // Filtering (instant for small views, background for big ones)
    // =====================================================================================

    void requestFilter(final boolean keepPosition) {
        handler.removeCallbacks(runFilter);
        final String key = selectedKey;
        final String q = search.getText().toString();
        final boolean az = sortAz;
        final boolean dup = Store.hideDuplicates(this);
        final Library l = lib;
        final int token = ++filterToken;
        final int keepPos = keepPosition ? channelList.getFirstVisiblePosition() : 0;
        // remote: the channel the highlight is on stays highlighted when the list is rebuilt
        final Channel keepFocus = keepPosition ? focusedChannel() : null;
        int size = q.trim().isEmpty() ? l.baseListSizeHint(key) : l.all.size();
        if (size <= SYNC_FILTER_LIMIT) {
            applyView(l.filter(key, q, az, dup), keepPos, keepFocus);
            return;
        }
        progress.setVisibility(View.VISIBLE);
        filterExec.execute(() -> {
            final Library.View v = l.filter(key, q, az, dup);
            runOnUiThread(() -> {
                if (isFinishing() || token != filterToken) return;
                applyView(v, keepPos, keepFocus);
                updateStatus();
            });
        });
    }

    /** The channel row the remote is on, if the channel list has focus. */
    Channel focusedChannel() {
        if (!channelList.hasFocus()) return null;
        int sel = channelList.getSelectedItemPosition();
        return sel >= 0 && sel < shown.size() ? shown.get(sel) : null;
    }

    void applyView(Library.View v, int keepPos, Channel keepFocus) {
        view = v;
        shown = v.shown;
        channelAdapter.notifyDataSetChanged();
        // ListView caches fast-scroll sections; toggling makes it pick up the new letters
        channelList.setFastScrollEnabled(false);
        channelList.setFastScrollEnabled(true);
        int at = keepFocus != null ? indexOfChannel(keepFocus) : -1;
        if (at >= 0) channelList.setSelection(at); // the remote stays on the same channel
        else channelList.setSelection(keepPos > 0 && keepPos < shown.size() ? keepPos : 0);
        prioritiseVisible();
        // remote, first time channels appear: start on the list rather than the Home button in the rail
        if (!startFocusDone && !shown.isEmpty() && Tv.is(this)) {
            startFocusDone = true;
            View f = getCurrentFocus();
            boolean inRail = false;
            for (View p = f; p != null; p = p.getParent() instanceof View ? (View) p.getParent() : null) {
                if (p == rail) inRail = true;
            }
            if (f == null || inRail) channelList.requestFocus();
        }
    }

    boolean startFocusDone;

    /** Where a channel is in the list shown now (same object, or same key), or -1. */
    int indexOfChannel(Channel c) {
        for (int i = 0; i < shown.size(); i++) {
            Channel s = shown.get(i);
            if (s == c || (c.key != null && c.key.equals(s.key))) return i;
        }
        return -1;
    }
}
