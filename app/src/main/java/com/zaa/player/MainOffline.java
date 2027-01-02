package com.zaa.player;

import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;

/**
 * Main screen: offline checks, the hourly re-check and the background status sweep.
 * Part of {@link MainActivity}, split into layers to keep each file small: MainBase -> MainLibrary -> MainGroups -> MainOffline -> MainWatching -> MainRowActions -> MainParental -> MainSetupShare -> MainSettings -> MainActivity.
 */
abstract class MainOffline extends MainGroups {
    static final int MAX_PROBES_PER_ROUND = 200;
    static boolean offlineCheckedThisLaunch;
    // offline re-checks run in two lanes side by side: live events, and everything else
    static final int MAX_EVENT_PROBES_PER_ROUND = 100;
    final java.util.concurrent.atomic.AtomicBoolean eventLaneBusy = new java.util.concurrent.atomic.AtomicBoolean();
    final java.util.concurrent.atomic.AtomicBoolean normalLaneBusy = new java.util.concurrent.atomic.AtomicBoolean();
    static final long SWEEP_MIN_MS_PER_CHECK = 600;
    final java.util.concurrent.LinkedBlockingDeque<Channel> sweepQueue = new java.util.concurrent.LinkedBlockingDeque<>();
    final java.util.concurrent.LinkedBlockingDeque<Channel> sweepPriority = new java.util.concurrent.LinkedBlockingDeque<>();
    /**
     * Links the sweep already checked while the app is open ("key|link hash"). Channels with the same name in
     * one playlist share a status entry, so without this two working links would keep overwriting each
     * other's result and the sweep would re-check them, and rebuild the list, every few seconds forever.
     */
    final Set<String> sweptLinks =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    final java.util.concurrent.atomic.AtomicInteger sweepRoundStart = new java.util.concurrent.atomic.AtomicInteger();

    static String sweptKey(Channel c) {
        return c.key + "|" + c.url.hashCode();
    }

    /** Still needs its first check, and wasn't already checked since the app opened. */
    boolean wantsSweep(StatusStore st, Channel c) {
        return st.needsSweep(c) && !sweptLinks.contains(sweptKey(c));
    }
    final java.util.concurrent.atomic.AtomicInteger sweepWorkersLeft = new java.util.concurrent.atomic.AtomicInteger();
    long lastSweepRebuild;
    final java.util.concurrent.atomic.AtomicInteger sweepGen = new java.util.concurrent.atomic.AtomicInteger();

    // =====================================================================================
    // Offline re-checks: at most 200 per round, favourites first, saved in one go
    // =====================================================================================

    void checkOffline(boolean force) {
        if (!inFront || lib.offlineList.isEmpty() || loadingCount > 0) return;
        final boolean first = !offlineCheckedThisLaunch;
        offlineCheckedThisLaunch = true;
        if (WrongClock.behind()) return; // every secure link would look offline; checked once the clock is set
        long now = System.currentTimeMillis();
        List<Channel> dueEvents = new ArrayList<>();
        List<Channel> dueNormal = new ArrayList<>();
        for (Channel c : lib.offlineList) {
            boolean event = Rechecks.isEvent(c);
            long[] off = lib.offlineInfo.get(c.key);
            if (off != null) {
                if (Rechecks.isGivenUp(event, off[0], now)
                        || Rechecks.isEnded(event, off[0], (int) off[2], off[3] == 1, now)) continue; // not worth it
                if (!(force || first || Rechecks.isDue(event, off[0], off[1], (int) off[2], off[3] == 1, now))) continue;
            }
            (event ? dueEvents : dueNormal).add(c);
        }
        // two independent lanes: live events never wait behind normal channels
        runRecheckLane(dueEvents, eventLane, eventLaneBusy, MAX_EVENT_PROBES_PER_ROUND);
        runRecheckLane(dueNormal, normalLane, normalLaneBusy, MAX_PROBES_PER_ROUND);
    }

    void runRecheckLane(List<Channel> due, final ExecutorService lane,
                                final java.util.concurrent.atomic.AtomicBoolean busy, int max) {
        if (due.isEmpty() || !busy.compareAndSet(false, true)) return;
        java.util.Collections.sort(due, (a, b) -> Boolean.compare(favs.contains(b.key), favs.contains(a.key)));
        final List<Channel> batch = due.size() > max ? new ArrayList<>(due.subList(0, max)) : due;
        final android.content.Context app = getApplicationContext();
        final Map<Channel, String> srcIds = lib.sourceIdOf;
        final boolean drmCheck = Store.drmBlock(this); // DRM switch off: don't mark channels as DRM
        // the round is coordinated on its own thread; the checks run on the lane's connections
        probeExec.execute(() -> {
            try {
                // local sources (localhost / LAN) are served on the spot: check those even without internet
                List<Channel> work = batch;
                if (!NetCheck.hasInternet(app)) {
                    List<Channel> local = new ArrayList<>();
                    for (Channel c : batch) if (Hosts.isLocal(c.url)) local.add(c);
                    if (local.isEmpty()) return; // our internet is down: don't blame channels
                    work = local;
                }
                final StatusStore st = StatusStore.get(app);
                final java.util.concurrent.atomic.AtomicInteger backOnline = new java.util.concurrent.atomic.AtomicInteger();
                final java.util.concurrent.atomic.AtomicInteger checked = new java.util.concurrent.atomic.AtomicInteger();
                final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(work.size());
                for (final Channel c : work) {
                    final Source s = sourcesById.get(srcIds.get(c));
                    lane.execute(() -> {
                        try {
                            if (!inFront) return; // something is playing: this one stays due for a later round
                            checked.incrementAndGet();
                            int r = StreamProbe.check(c.url, StreamHeaders.forChannel(c, s != null ? s.userAgent : null));
                            if (r == StreamProbe.PROTECTED && (!drmCheck || hasLicence(c, s))) r = StreamProbe.ONLINE;
                            st.setResult(c, r); // offline again just records when we checked
                            if (r == StreamProbe.ONLINE) backOnline.incrementAndGet();
                        } finally {
                            done.countDown();
                        }
                    });
                }
                done.await();
                st.save(); // one save per round
                final int n = backOnline.get();
                AppLog.i("recheck", (lane == eventLane ? "live events" : "channels") + ": checked "
                        + checked.get() + " of " + work.size() + ", back online " + n);
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    rebuildGroups();
                    if (n > 0) {
                        Toast.makeText(this, n + (n == 1 ? " channel is" : " channels are")
                                + " back online", Toast.LENGTH_SHORT).show();
                    }
                });
            } catch (InterruptedException ignored) {
            } finally {
                busy.set(false);
            }
        });
    }

    // =====================================================================================
    // Background sweep: every channel checked once; "online" is kept, offline re-checked hourly
    // =====================================================================================

    void startSweep() {
        // the list can also be rebuilt while the player is open: onResume starts the checks once we're back
        if (!inFront || !Store.sweepEnabled(this) || lib.all.isEmpty() || isFinishing()) return;
        if (WrongClock.behind()) return; // every secure link would look offline; starts once the clock is set
        if (!sweeping.compareAndSet(false, true)) return;
        final int gen = sweepGen.incrementAndGet(); // older workers notice and stop
        final Set<String> favSnapshot = new HashSet<>(favs);
        final Set<String> recentKeys = new HashSet<>(recentSnapshot);
        final android.content.Context app = getApplicationContext();
        sweepQueue.clear();
        sweepExec.execute(() -> {
            StatusStore st = StatusStore.get(app);
            // local sources (localhost / LAN) don't use the internet: sweep those even when it's down
            List<Channel> everything = lib.all;
            if (!NetCheck.hasInternet(app)) {
                List<Channel> local = new ArrayList<>();
                for (Channel c : everything) if (Hosts.isLocal(c.url)) local.add(c);
                if (local.isEmpty()) {
                    sweeping.set(false);
                    return;
                }
                everything = local;
            }
            // favourites first, then what you watched lately, then channels with a quality tag (fills the
            // Quality folder fast), then the rest. Results are kept per link, so a refresh doesn't start over.
            Set<String> queued = new HashSet<>();
            for (Channel c : everything) if (favSnapshot.contains(c.key) && wantsSweep(st, c) && queued.add(sweptKey(c))) sweepQueue.add(c);
            for (Channel c : everything) {
                if (!favSnapshot.contains(c.key) && recentKeys.contains(c.key) && wantsSweep(st, c)
                        && queued.add(sweptKey(c))) sweepQueue.add(c);
            }
            for (Channel c : everything) {
                if (favSnapshot.contains(c.key) || recentKeys.contains(c.key)) continue;
                if (c.nameTier() != null && wantsSweep(st, c) && queued.add(sweptKey(c))) sweepQueue.add(c);
            }
            for (Channel c : everything) {
                if (favSnapshot.contains(c.key) || recentKeys.contains(c.key)) continue;
                if (c.nameTier() == null && wantsSweep(st, c) && queued.add(sweptKey(c))) sweepQueue.add(c);
            }
            if (sweepQueue.isEmpty() && sweepPriority.isEmpty()) {
                sweeping.set(false);
                return;
            }
            sweepRoundStart.set(sweptNow.get());
            sweepWorkersLeft.set(SWEEP_WORKERS);
            for (int i = 0; i < SWEEP_WORKERS; i++) sweepExec.execute(() -> sweepWorker(app, st, gen));
        });
    }

    /** A licence server or key was provided (in the playlist or the playlist settings): it can play. */
    static boolean hasLicence(Channel c, Source s) {
        return c.licenseServer() != null
                || c.inlineKey() != null
                || c.hlsKey != null
                || (s != null && s.drmLicenseUrl != null && s.drmLicenseUrl.trim().startsWith("http"));
    }

    void stopSweep() {
        sweeping.set(false);
        sweepGen.incrementAndGet();
    }

    void sweepWorker(android.content.Context app, StatusStore st, int gen) {
        int fails = 0;
        try {
            while (sweeping.get() && gen == sweepGen.get()) {
                Channel c = sweepPriority.pollFirst();
                if (c == null) c = sweepQueue.pollFirst();
                if (c == null) break; // all done
                if (!wantsSweep(st, c)) continue;
                long start = WrongClock.ticks();
                Source s = sourcesById.get(lib.sourceIdOf.get(c));
                int r = StreamProbe.check(c.url, StreamHeaders.forChannel(c, s != null ? s.userAgent : null));
                if (r == StreamProbe.PROTECTED && hasLicence(c, s)) r = StreamProbe.ONLINE; // licensed DRM plays
                if (r != StreamProbe.OFFLINE) {
                    fails = 0;
                    st.setResult(c, r); // online, or encrypted (DRM)
                } else {
                    fails++;
                    // a run of failures may mean *our* internet dropped: don't blame the channels
                    // (local sources don't use the internet, so their failures are never ours)
                    if (!Hosts.isLocal(c.url)
                            && (!NetCheck.hasNetwork(app) || (fails % 10 == 0 && !NetCheck.hasInternet(app)))) {
                        AppLog.w("sweep", "paused: this device has no internet");
                        sweepQueue.offerFirst(c);
                        sweeping.set(false);
                        break;
                    }
                    st.setOffline(c);
                }
                sweptLinks.add(sweptKey(c));
                int n = sweptNow.incrementAndGet();
                if (n % 100 == 0) st.save();
                if (n % 25 == 0) runOnUiThread(this::onSweepProgress);
                long rest = SWEEP_MIN_MS_PER_CHECK - (WrongClock.ticks() - start);
                if (rest > 0) Thread.sleep(rest);
            }
        } catch (InterruptedException ignored) {
        } finally {
            if (gen == sweepGen.get() && sweepWorkersLeft.decrementAndGet() == 0) {
                sweeping.set(false);
                int thisRound = sweptNow.get() - sweepRoundStart.get();
                AppLog.i("sweep", "round finished: " + thisRound + " checked, " + sweptNow.get() + " so far");
                st.save();
                if (thisRound > 0) runOnUiThread(this::rebuildAfterSweep);
            }
        }
    }

    /** Updates the "checked X of Y" line, and the list itself at most every 30 seconds. */
    /** A sweep round finishing rebuilds the whole list, which restarts the sweep — so rounds can chain back to back.
     * On a slow TV stick each rebuild tears the lists down and the remote's highlight could get stuck on a side
     * button with nowhere to move. Coalesce the rebuilds so at most one runs, and not more than one per window. */
    static final long SWEEP_REBUILD_MS = 20_000;
    private final Runnable sweepRebuild = this::doSweepRebuild;

    void rebuildAfterSweep() {
        if (isFinishing()) return;
        handler.removeCallbacks(sweepRebuild);
        long wait = SWEEP_REBUILD_MS - (WrongClock.ticks() - lastSweepRebuild);
        handler.postDelayed(sweepRebuild, Math.max(0, wait));
    }

    private void doSweepRebuild() {
        if (isFinishing()) return;
        if (building) { // a rebuild is already running: try again shortly, don't pile a second one on top
            handler.postDelayed(sweepRebuild, 2_000);
            return;
        }
        lastSweepRebuild = WrongClock.ticks();
        rebuildGroups();
    }

    void onSweepProgress() {
        if (isFinishing()) return;
        updateStatus();
        long now = WrongClock.ticks();
        if (now - lastSweepRebuild > 30_000 && !building) {
            lastSweepRebuild = now;
            rebuildGroups();
        }
    }

    /** The rows you're looking at get checked before everything else, then the rest of the open group. */
    void prioritiseVisible() {
        if (!sweeping.get() || shown.isEmpty()) return;
        // Right after switching groups the ListView hasn't laid out yet, so its first visible
        // position can still be the old (bigger) list's scroll spot — keep it inside this list.
        int first = Math.min(Math.max(0, channelList.getFirstVisiblePosition()), shown.size() - 1);
        int last = Math.min(shown.size(), first + 40);
        sweepPriority.clear();
        for (int i = first; i < last; i++) sweepPriority.add(shown.get(i));
        // the open group comes next (not for the big All / A–Z views)
        if (shown.size() <= 2000) {
            int extra = 0;
            for (int i = last; i < shown.size() && extra < 300; i++, extra++) sweepPriority.add(shown.get(i));
            for (int i = 0; i < first && extra < 300; i++, extra++) sweepPriority.add(shown.get(i));
        }
    }
}
