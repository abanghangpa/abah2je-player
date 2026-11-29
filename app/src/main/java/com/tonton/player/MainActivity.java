package com.tonton.player;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.SectionIndexer;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Main screen. Every saved playlist is loaded together: "All channels" shows everything and each
 * playlist is a folder in the left column. All heavy work (grouping, quality, offline, duplicates,
 * search) runs in the background via {@link Library}, so the screen stays smooth with huge lists.
 */
public class MainActivity extends Activity {

    private static final int REQ_SOURCE = 1;
    private static final String KEY_FAV = Library.KEY_FAV;
    private static final String KEY_ALL = Library.KEY_ALL;
    private static final String KEY_OFF = Library.KEY_OFF;
    private static final String KEY_QF = Library.KEY_QF;
    private static final String KEY_RECENT = Library.KEY_RECENT;
    private static final String Q_PREFIX = Library.Q_PREFIX;
    private static final String P_PREFIX = Library.P_PREFIX;
    private static final String F_PREFIX = Library.F_PREFIX;
    private static final String G_PREFIX = Library.G_PREFIX;
    private static final String INDENT = "      ";
    private static final long OFFLINE_RECHECK_MS = 60 * 60 * 1000L;
    private static final int MAX_PROBES_PER_ROUND = 200;
    private static final long CHECK_EVERY_MS = 10 * 60 * 1000L;
    private static final long SEARCH_DELAY_MS = 300;
    private static final int SYNC_FILTER_LIMIT = 3000;   // smaller views are filtered instantly

    private ListView groupList, channelList;
    private EditText search;
    private TextView sourceTitle, status;
    private ProgressBar progress;

    private final ExecutorService exec = Executors.newSingleThreadExecutor();      // playlist loading
    private final ExecutorService modelExec = Executors.newSingleThreadExecutor(); // building the model
    private final ExecutorService filterExec = Executors.newSingleThreadExecutor();
    private final ExecutorService probeExec = Executors.newFixedThreadPool(4);
    private final Handler handler = new Handler(Looper.getMainLooper());
    private int loadToken, modelToken, filterToken;
    private int loadingCount;
    private boolean building;

    private static final Set<String> REFRESHED_THIS_LAUNCH = new HashSet<>();
    private static boolean offlineCheckedThisLaunch;
    private final Runnable periodicCheck = new Runnable() {
        @Override
        public void run() {
            maybeAutoRefresh();
            checkOffline(false);
            handler.postDelayed(this, CHECK_EVERY_MS);
        }
    };
    private final Runnable runFilter = () -> requestFilter(false);

    // ----- data -----
    private List<Source> sources = new ArrayList<>();
    private final Map<String, Source> sourcesById = new HashMap<>();
    private final Map<String, List<Channel>> channelsBySource = new LinkedHashMap<>();
    private final Map<String, String> loadErrors = new HashMap<>();
    private Library lib = Library.empty();
    private Library.View view = new Library.View();

    // ----- sidebar -----
    private final List<String> groupKeys = new ArrayList<>();
    private String selectedKey = KEY_ALL;
    private String expandedSource = "";
    private String expandedFolder = "";
    private boolean qualityExpanded;
    private boolean firstLoadDone;
    private boolean resumeLastPending;
    private List<String> recentSnapshot = new ArrayList<>();

    // ----- per-channel state -----
    private Set<String> favs;
    private int favCount;
    private Map<String, Integer> measured = new HashMap<>();
    private int statusVersion = -2;
    private boolean checkingOffline;

    // ----- background sweep: checks every channel once, keeps "online" results -----
    private static final int SWEEP_WORKERS = 4;
    private static final long SWEEP_MIN_MS_PER_CHECK = 800;   // 4 workers -> at most 5 checks/second
    private final ExecutorService sweepExec = Executors.newFixedThreadPool(SWEEP_WORKERS + 1);
    private final java.util.concurrent.atomic.AtomicBoolean sweeping = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.LinkedBlockingDeque<Channel> sweepQueue = new java.util.concurrent.LinkedBlockingDeque<>();
    private final java.util.concurrent.LinkedBlockingDeque<Channel> sweepPriority = new java.util.concurrent.LinkedBlockingDeque<>();
    private final java.util.concurrent.atomic.AtomicInteger sweptNow = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger sweepWorkersLeft = new java.util.concurrent.atomic.AtomicInteger();
    private long lastSweepRebuild;
    private final java.util.concurrent.atomic.AtomicInteger sweepGen = new java.util.concurrent.atomic.AtomicInteger();
    private boolean sortAz;
    private Button sortButton;

    private final GroupAdapter groupAdapter = new GroupAdapter();
    private final ChannelAdapter channelAdapter = new ChannelAdapter();
    private List<Channel> shown = new ArrayList<>();
    private List<Channel> lastQueue;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        groupList = findViewById(R.id.groups);
        channelList = findViewById(R.id.channels);
        search = findViewById(R.id.search);
        sourceTitle = findViewById(R.id.sourceTitle);
        status = findViewById(R.id.status);
        progress = findViewById(R.id.progress);

        LogoLoader.init(this);
        favs = Store.favourites(this);
        Dedupe.neverMerge = Store.neverMerge(this);
        measured = Store.measuredHeights(this);
        resumeLastPending = savedInstanceState == null && Store.resumeLast(this);
        groupList.setAdapter(groupAdapter);
        channelList.setAdapter(channelAdapter);

        groupList.setOnItemClickListener((p, v, pos, id) -> {
            if (pos < 0 || pos >= groupKeys.size()) return;
            String key = groupKeys.get(pos);
            if (isFolder(key)) {
                toggleFolder(key);
            } else {
                selectGroup(pos);
                channelList.requestFocus();
            }
        });
        groupList.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (groupList.hasFocus() && pos < groupKeys.size()
                        && !groupKeys.get(pos).equals(selectedKey)) selectGroup(pos);
            }

            @Override
            public void onNothingSelected(AdapterView<?> p) {}
        });
        groupList.setOnItemLongClickListener((p, v, pos, id) -> {
            if (pos >= 0 && pos < groupKeys.size()) offerHide(groupKeys.get(pos));
            return true;
        });
        channelList.setOnItemClickListener((p, v, pos, id) -> play(pos));
        channelList.setOnItemLongClickListener((p, v, pos, id) -> {
            toggleFavourite(pos);
            return true;
        });

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                // wait until typing pauses, then search in the background
                handler.removeCallbacks(runFilter);
                handler.postDelayed(runFilter, SEARCH_DELAY_MS);
            }
        });

        findViewById(R.id.refresh).setOnClickListener(v -> refreshSelected());
        findViewById(R.id.sources).setOnClickListener(v -> showPlaylists());
        sourceTitle.setOnClickListener(v -> showPlaylists());
        sortAz = Store.sortAz(this);
        sortButton = findViewById(R.id.sort);
        updateSortButton();
        sortButton.setOnClickListener(v -> {
            sortAz = !sortAz;
            Store.setSortAz(this, sortAz);
            updateSortButton();
            rebuildGroups();
            Toast.makeText(this, sortAz ? "Sorted A–Z" : "Playlist order", Toast.LENGTH_SHORT).show();
        });

        showCrashReportIfAny();
        setSources(Store.sources(this));
        if (sources.isEmpty()) {
            showEmpty();
            if (savedInstanceState == null) openSourceEditor(null);
        } else {
            loadSources(sources, false, false);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        favs = Store.favourites(this);
        Set<String> nm = Store.neverMerge(this);
        boolean mergeChanged = !nm.equals(Dedupe.neverMerge);
        Dedupe.neverMerge = nm;
        boolean returning = lastQueue != null && PlaybackQueue.list == lastQueue && lastQueue == shown;
        final int lastIndex = PlaybackQueue.index;
        Map<String, Integer> m = Store.measuredHeights(this);
        boolean statusChanged = StatusStore.versionIfLoaded() != statusVersion;
        boolean recentChanged = !Store.recent(this).equals(recentSnapshot);
        if (mergeChanged || statusChanged || recentChanged || !m.equals(measured)) {
            measured = m;
            if (!channelsBySource.isEmpty()) rebuildGroups();
        } else {
            channelAdapter.notifyDataSetChanged();
            groupAdapter.notifyDataSetChanged();
        }
        if (returning && !shown.isEmpty()) {
            channelList.setSelection(Math.min(lastIndex, shown.size() - 1));
            channelList.requestFocus();
        }
        handler.removeCallbacks(periodicCheck);
        handler.postDelayed(periodicCheck, 1500);
        startSweep();
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(periodicCheck);
        stopSweep(); // never competes with the player for bandwidth
        final android.content.Context app = getApplicationContext();
        modelExec.execute(() -> StatusStore.get(app).save());
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        exec.shutdownNow();
        modelExec.shutdownNow();
        sweepExec.shutdownNow();
        filterExec.shutdownNow();
        probeExec.shutdownNow();
    }

    private void setSources(List<Source> list) {
        sources = list;
        sourcesById.clear();
        for (Source s : list) sourcesById.put(s.id, s);
    }

    // =====================================================================================
    // Loading playlists
    // =====================================================================================

    private void showEmpty() {
        channelsBySource.clear();
        rebuildGroups();
        status.setText("No playlist yet. Tap Playlists to add your M3U link, Xtream login or GitHub repo.");
    }

    private void loadSources(final List<Source> which, final boolean refresh, final boolean background) {
        final int token = loadToken;
        for (final Source s : which) {
            final boolean hadCache = Store.cacheFile(this, s.id).exists();
            loadingCount++;
            progress.setVisibility(View.VISIBLE);
            if (background) status.setText("Updating " + nameOf(s) + "…");
            else if (refresh || !hadCache) status.setText("Downloading " + nameOf(s) + "…");
            else status.setText("Loading " + nameOf(s) + "…");
            exec.execute(() -> {
                List<Channel> list = null;
                Throwable err = null;
                try {
                    list = ChannelLoader.load(getApplicationContext(), s, refresh);
                } catch (Throwable e) {
                    err = e;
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
                        channelsBySource.put(s.id, result);
                    } else {
                        String msg = error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
                        loadErrors.put(s.id, msg);
                        if (!background && !channelsBySource.containsKey(s.id)) {
                            channelsBySource.put(s.id, new ArrayList<>());
                        }
                    }
                    if (notice != null) Toast.makeText(MainActivity.this, nameOf(s) + ": " + notice,
                            Toast.LENGTH_LONG).show();
                    rebuildGroups();
                    if (loadingCount == 0) {
                        if (!background) maybeAutoRefresh();
                        checkOffline(refresh);
                    }
                });
            });
        }
    }

    private void reloadEverything() {
        loadToken++;
        loadingCount = 0;
        setSources(Store.sources(this));
        channelsBySource.clear();
        loadErrors.clear();
        if (sources.isEmpty()) {
            showEmpty();
            return;
        }
        loadSources(sources, false, false);
    }

    private void refreshSelected() {
        if (sources.isEmpty()) return;
        String sid = sourceIdOfKey(selectedKey);
        List<Source> which = new ArrayList<>();
        for (Source s : sources) if (sid == null || s.id.equals(sid)) which.add(s);
        loadSources(which, true, false);
    }

    private void maybeAutoRefresh() {
        if (loadingCount > 0) return;
        List<Source> due = new ArrayList<>();
        for (Source s : sources) {
            if (channelsBySource.containsKey(s.id) && isRefreshDue(s)) due.add(s);
        }
        if (!due.isEmpty()) loadSources(due, true, true);
    }

    private boolean isRefreshDue(Source s) {
        if (s.refreshHours < 0) return false;
        File cache = Store.cacheFile(this, s.id);
        if (!cache.exists()) return false;
        if (s.refreshHours == 0) return !REFRESHED_THIS_LAUNCH.contains(s.id);
        long age = System.currentTimeMillis() - cache.lastModified();
        return age >= s.refreshHours * 3600_000L;
    }

    private static String nameOf(Source s) {
        return s.name == null || s.name.isEmpty() ? "playlist" : s.name;
    }

    private void updateStatus() {
        progress.setVisibility(loadingCount > 0 || building ? View.VISIBLE : View.GONE);
        if (loadingCount > 0) return;
        StringBuilder b = new StringBuilder();
        int n = sources.size();
        b.append(n).append(n == 1 ? " playlist · " : " playlists · ")
                .append(String.format(Locale.US, "%,d channels", lib.uniqueAllCount));
        if (!loadErrors.isEmpty()) {
            List<String> bad = new ArrayList<>();
            for (Source s : sources) if (loadErrors.containsKey(s.id)) bad.add(nameOf(s));
            b.append(" · couldn't load ").append(android.text.TextUtils.join(", ", bad));
            if (bad.size() == 1) b.append(" (").append(loadErrors.values().iterator().next()).append(')');
        } else if (lib.all.size() > 0 && lib.checkedCount < lib.all.size() && Store.sweepEnabled(this)) {
            int done = Math.min(lib.all.size(), lib.checkedCount + sweptNow.get());
            b.append(String.format(Locale.US, " · checked %,d of %,d%s", done, lib.all.size(),
                    sweeping.get() ? "…" : ""));
        } else {
            b.append(" · long-press a channel to favourite");
        }
        status.setText(b.toString());
    }

    // =====================================================================================
    // Building the model (background)
    // =====================================================================================

    /** Rebuilds groups, quality, offline and duplicates in the background, then refreshes the screen. */
    private void rebuildGroups() {
        final Library.Inputs in = new Library.Inputs();
        for (Source s : sources) {
            in.sourceIds.add(s.id);
            in.sourceNames.put(s.id, s.name);
        }
        in.channels.putAll(channelsBySource);
        in.favs = new HashSet<>(favs);
        in.measured = new HashMap<>(measured);
        in.sortAz = sortAz;
        in.hidden = Store.hidden(this);
        in.recent = Store.recent(this);
        recentSnapshot = new ArrayList<>(in.recent);
        final android.content.Context app = getApplicationContext();
        in.hideDuplicates = Store.hideDuplicates(this);
        final int token = ++modelToken;
        building = true;
        progress.setVisibility(View.VISIBLE);
        modelExec.execute(() -> {
            StatusStore st = StatusStore.get(app); // loads the status file the first time
            in.offline = st.offline();
            in.online = st.online();
            final int ver = StatusStore.versionIfLoaded();
            final Library built = Library.build(in);
            runOnUiThread(() -> {
                if (isFinishing() || token != modelToken) return;
                building = false;
                statusVersion = ver;
                applyLibrary(built);
            });
        });
    }

    private void applyLibrary(Library built) {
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
        buildGroupKeys();
        requestFilter(true);
        updateStatus();
        startSweep();
    }

    // =====================================================================================
    // Filtering (instant for small views, background for big ones)
    // =====================================================================================

    private void requestFilter(final boolean keepPosition) {
        handler.removeCallbacks(runFilter);
        final String key = selectedKey;
        final String q = search.getText().toString();
        final boolean az = sortAz;
        final boolean dup = Store.hideDuplicates(this);
        final Library l = lib;
        final int token = ++filterToken;
        final int keepPos = keepPosition ? channelList.getFirstVisiblePosition() : 0;
        int size = q.trim().isEmpty() ? l.baseListSizeHint(key) : l.all.size();
        if (size <= SYNC_FILTER_LIMIT) {
            applyView(l.filter(key, q, az, dup), keepPos);
            return;
        }
        progress.setVisibility(View.VISIBLE);
        filterExec.execute(() -> {
            final Library.View v = l.filter(key, q, az, dup);
            runOnUiThread(() -> {
                if (isFinishing() || token != filterToken) return;
                applyView(v, keepPos);
                updateStatus();
            });
        });
    }

    private void applyView(Library.View v, int keepPos) {
        view = v;
        shown = v.shown;
        channelAdapter.notifyDataSetChanged();
        // ListView caches fast-scroll sections; toggling makes it pick up the new letters
        channelList.setFastScrollEnabled(false);
        channelList.setFastScrollEnabled(true);
        channelList.setSelection(keepPos > 0 && keepPos < shown.size() ? keepPos : 0);
        prioritiseVisible();
    }

    // =====================================================================================
    // Sidebar
    // =====================================================================================

    private boolean showPlaylistRows() {
        return sources.size() > 1;
    }

    private void buildGroupKeys() {
        groupKeys.clear();
        groupKeys.add(KEY_FAV);
        if (!lib.recentList.isEmpty()) groupKeys.add(KEY_RECENT);
        groupKeys.add(KEY_ALL);
        if (!lib.offlineList.isEmpty()) groupKeys.add(KEY_OFF);
        if (!lib.byQuality.isEmpty()) {
            groupKeys.add(KEY_QF);
            if (qualityExpanded) {
                for (String t : Quality.ORDER) if (lib.byQuality.containsKey(t)) groupKeys.add(Q_PREFIX + t);
            }
        }
        for (Source s : sources) {
            String pKey = P_PREFIX + s.id;
            boolean rows = showPlaylistRows();
            if (rows) groupKeys.add(pKey);
            if (rows && !pKey.equals(expandedSource)) continue;
            List<String> top = lib.childrenOf.get(pKey);
            if (top == null) continue;
            for (String k : top) {
                groupKeys.add(k);
                if (k.startsWith(F_PREFIX) && k.equals(expandedFolder)) {
                    List<String> subs = lib.childrenOf.get(k);
                    if (subs != null && subs.size() > 1) groupKeys.addAll(subs);
                }
            }
        }
        String k = selectedKey;
        while (k != null && !groupKeys.contains(k)) k = parentKey(k);
        selectedKey = k != null ? k : KEY_ALL;
        groupAdapter.notifyDataSetChanged();
        groupList.setItemChecked(groupKeys.indexOf(selectedKey), true);
    }

    private String parentKey(String key) {
        if (key.startsWith(Q_PREFIX)) return KEY_QF;
        String p = lib.parentOf.get(key);
        if (p != null && p.startsWith(P_PREFIX) && !showPlaylistRows()) return null;
        return p;
    }

    private boolean isFolder(String key) {
        return KEY_QF.equals(key) || key.startsWith(F_PREFIX) || key.startsWith(P_PREFIX);
    }

    private int depth(String key) {
        if (key.startsWith(Q_PREFIX)) return 1;
        int d = 0;
        String p = parentKey(key);
        while (p != null) {
            d++;
            p = parentKey(p);
        }
        return d;
    }

    private void toggleFolder(String key) {
        if (KEY_QF.equals(key)) {
            qualityExpanded = !qualityExpanded;
        } else if (key.startsWith(P_PREFIX)) {
            expandedSource = key.equals(expandedSource) ? "" : key;
            if (!expandedSource.equals(key)) expandedFolder = "";
        } else {
            expandedFolder = key.equals(expandedFolder) ? "" : key;
        }
        selectedKey = key;
        buildGroupKeys();
        requestFilter(false);
        int pos = groupKeys.indexOf(key);
        groupList.setSelection(pos);
        groupList.setItemChecked(pos, true);
    }

    private String sourceIdOfKey(String key) {
        if (key.startsWith(P_PREFIX)) return key.substring(P_PREFIX.length());
        if (key.startsWith(F_PREFIX) || key.startsWith(G_PREFIX)) {
            String rest = key.substring(2);
            int bar = rest.indexOf('|');
            return bar > 0 ? rest.substring(0, bar) : null;
        }
        return null;
    }

    private String groupLabel(String key) {
        if (KEY_FAV.equals(key)) return "★ Favourites";
        if (KEY_RECENT.equals(key)) return "🕘 Recently watched";
        if (KEY_ALL.equals(key)) return "All channels";
        if (KEY_OFF.equals(key)) return "⚠ Offline";
        if (KEY_QF.equals(key)) return (qualityExpanded ? "▾ " : "▸ ") + "▣ Quality";
        if (key.startsWith(Q_PREFIX)) return INDENT + key.substring(Q_PREFIX.length());
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < depth(key); i++) b.append(INDENT);
        if (key.startsWith(P_PREFIX)) b.append(key.equals(expandedSource) ? "▾ " : "▸ ").append("📺 ");
        else if (key.startsWith(F_PREFIX)) b.append(key.equals(expandedFolder) ? "▾ " : "▸ ");
        String label = lib.labelOf.get(key);
        return b.append(label != null ? label : "").toString();
    }

    private int groupCount(String key) {
        if (KEY_FAV.equals(key)) return favCount;
        if (KEY_RECENT.equals(key)) return lib.recentList.size();
        if (KEY_ALL.equals(key)) return lib.uniqueAllCount;
        if (KEY_OFF.equals(key)) return lib.offlineList.size();
        if (KEY_QF.equals(key)) return lib.qualityCount;
        List<Channel> l = key.startsWith(Q_PREFIX) ? lib.byQuality.get(key.substring(Q_PREFIX.length()))
                : lib.listForKey.get(key);
        return l != null ? l.size() : 0;
    }

    private void selectGroup(int pos) {
        if (pos < 0 || pos >= groupKeys.size()) return;
        selectedKey = groupKeys.get(pos);
        groupList.setItemChecked(pos, true);
        requestFilter(false);
    }

    // =====================================================================================
    // Offline re-checks: at most 200 per round, favourites first, saved in one go
    // =====================================================================================

    private void checkOffline(boolean force) {
        if (checkingOffline || lib.offlineList.isEmpty() || loadingCount > 0) return;
        final boolean first = !offlineCheckedThisLaunch;
        offlineCheckedThisLaunch = true;
        long now = System.currentTimeMillis();
        List<Channel> due = new ArrayList<>();
        for (Channel c : lib.offlineList) {
            Long last = lib.offlineTimes.get(c.key);
            if (force || first || last == null || now - last >= OFFLINE_RECHECK_MS) due.add(c);
        }
        if (due.isEmpty()) return;
        java.util.Collections.sort(due, (a, b) -> Boolean.compare(favs.contains(b.key), favs.contains(a.key)));
        if (due.size() > MAX_PROBES_PER_ROUND) due = new ArrayList<>(due.subList(0, MAX_PROBES_PER_ROUND));
        final List<Channel> batch = due;
        checkingOffline = true;
        final android.content.Context app = getApplicationContext();
        final Map<Channel, String> srcIds = lib.sourceIdOf;
        probeExec.execute(() -> {
            if (!NetCheck.hasInternet(app)) {
                runOnUiThread(() -> checkingOffline = false);
                return;
            }
            final StatusStore st = StatusStore.get(app);
            final java.util.concurrent.atomic.AtomicInteger backOnline = new java.util.concurrent.atomic.AtomicInteger();
            final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(batch.size());
            for (final Channel c : batch) {
                final Source s = sourcesById.get(srcIds.get(c));
                probeExec.execute(() -> {
                    try {
                        if (StreamProbe.isOnline(c.url, StreamHeaders.forChannel(c, s != null ? s.userAgent : null))) {
                            st.setOnline(c);
                            backOnline.incrementAndGet();
                        } else {
                            st.setOffline(c); // still down: remember when we checked
                        }
                    } finally {
                        done.countDown();
                    }
                });
            }
            try {
                done.await();
            } catch (InterruptedException e) {
                return;
            }
            st.save(); // one save for the whole round
            runOnUiThread(() -> {
                checkingOffline = false;
                if (isFinishing()) return;
                rebuildGroups();
                int n = backOnline.get();
                if (n > 0) {
                    Toast.makeText(this, n + (n == 1 ? " channel is" : " channels are")
                            + " back online", Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    // =====================================================================================
    // Background sweep: every channel checked once; "online" is kept, offline re-checked hourly
    // =====================================================================================

    private void startSweep() {
        if (!Store.sweepEnabled(this) || lib.all.isEmpty() || isFinishing()) return;
        if (!sweeping.compareAndSet(false, true)) return;
        final int gen = sweepGen.incrementAndGet(); // older workers notice and stop
        final List<Channel> everything = lib.all;
        final Set<String> favSnapshot = new HashSet<>(favs);
        final android.content.Context app = getApplicationContext();
        sweepQueue.clear();
        sweepExec.execute(() -> {
            StatusStore st = StatusStore.get(app);
            if (!NetCheck.hasInternet(app)) {
                sweeping.set(false);
                return;
            }
            // favourites first, then channels with a quality tag (fills the Quality folder fast), then the rest
            for (Channel c : everything) if (favSnapshot.contains(c.key) && st.needsSweep(c)) sweepQueue.add(c);
            for (Channel c : everything) {
                if (!favSnapshot.contains(c.key) && c.nameTier() != null && st.needsSweep(c)) sweepQueue.add(c);
            }
            for (Channel c : everything) {
                if (!favSnapshot.contains(c.key) && c.nameTier() == null && st.needsSweep(c)) sweepQueue.add(c);
            }
            if (sweepQueue.isEmpty() && sweepPriority.isEmpty()) {
                sweeping.set(false);
                return;
            }
            sweepWorkersLeft.set(SWEEP_WORKERS);
            for (int i = 0; i < SWEEP_WORKERS; i++) sweepExec.execute(() -> sweepWorker(app, st, gen));
        });
    }

    private void stopSweep() {
        sweeping.set(false);
        sweepGen.incrementAndGet();
    }

    private void sweepWorker(android.content.Context app, StatusStore st, int gen) {
        int fails = 0;
        try {
            while (sweeping.get() && gen == sweepGen.get()) {
                Channel c = sweepPriority.pollFirst();
                if (c == null) c = sweepQueue.pollFirst();
                if (c == null) break; // all done
                if (!st.needsSweep(c)) continue;
                long start = System.currentTimeMillis();
                Source s = sourcesById.get(lib.sourceIdOf.get(c));
                boolean ok = StreamProbe.isOnline(c.url, StreamHeaders.forChannel(c, s != null ? s.userAgent : null));
                if (ok) {
                    fails = 0;
                    st.setOnline(c);
                } else {
                    fails++;
                    // a run of failures may mean *our* internet dropped: don't blame the channels
                    if (!NetCheck.hasNetwork(app) || (fails % 10 == 0 && !NetCheck.hasInternet(app))) {
                        sweepQueue.offerFirst(c);
                        sweeping.set(false);
                        break;
                    }
                    st.setOffline(c);
                }
                int n = sweptNow.incrementAndGet();
                if (n % 100 == 0) st.save();
                if (n % 25 == 0) runOnUiThread(this::onSweepProgress);
                long rest = SWEEP_MIN_MS_PER_CHECK - (System.currentTimeMillis() - start);
                if (rest > 0) Thread.sleep(rest);
            }
        } catch (InterruptedException ignored) {
        } finally {
            if (gen == sweepGen.get() && sweepWorkersLeft.decrementAndGet() == 0) {
                sweeping.set(false);
                st.save();
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    lastSweepRebuild = System.currentTimeMillis();
                    rebuildGroups(); // show the final results
                });
            }
        }
    }

    /** Updates the "checked X of Y" line, and the list itself at most every 30 seconds. */
    private void onSweepProgress() {
        if (isFinishing()) return;
        updateStatus();
        long now = System.currentTimeMillis();
        if (now - lastSweepRebuild > 30_000 && !building) {
            lastSweepRebuild = now;
            rebuildGroups();
        }
    }

    /** The rows you're looking at get checked before everything else. */
    private void prioritiseVisible() {
        if (!sweeping.get() || shown.isEmpty()) return;
        int first = Math.max(0, channelList.getFirstVisiblePosition());
        int last = Math.min(shown.size(), first + 40);
        sweepPriority.clear();
        for (int i = first; i < last; i++) sweepPriority.add(shown.get(i));
    }

    // =====================================================================================
    // Actions
    // =====================================================================================

    private boolean isFav(Channel c) {
        if (favs.contains(c.key)) return true;
        List<Channel> copies = view.copies.get(c); // a merged row is a favourite if any copy is
        if (copies != null) for (Channel x : copies) if (favs.contains(x.key)) return true;
        return false;
    }

    private void play(int pos) {
        if (pos < 0 || pos >= shown.size()) return;
        openChannel(shown, pos);
    }

    private void openChannel(List<Channel> list, int pos) {
        PlaybackQueue.list = list;
        PlaybackQueue.index = pos;
        PlaybackQueue.sourceIdOf = lib.sourceIdOf;   // shared, not copied
        PlaybackQueue.sourcesById = new HashMap<>(sourcesById);
        PlaybackQueue.allChannels = lib.all;
        PlaybackQueue.copiesIndex = lib.copiesIndex;
        PlaybackQueue.versionsIndex = lib.versionsIndex;
        lastQueue = list;
        startActivity(new Intent(this, PlayerActivity.class));
    }

    private void toggleFavourite(int pos) {
        if (pos < 0 || pos >= shown.size()) return;
        Channel c = shown.get(pos);
        if (c.key == null) return;
        boolean now = Store.toggleFavourite(this, c.key);
        favs = Store.favourites(this);
        favCount += now ? 1 : -1;
        Toast.makeText(this, (now ? "Added to favourites: " : "Removed from favourites: ") + c.name,
                Toast.LENGTH_SHORT).show();
        if (KEY_FAV.equals(selectedKey) && search.getText().length() == 0) {
            rebuildGroups();
        } else {
            channelAdapter.notifyDataSetChanged();
        }
        groupAdapter.notifyDataSetChanged();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (channelList.hasFocus() && keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z
                && jumpToLetter((char) ('a' + keyCode - KeyEvent.KEYCODE_A))) {
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_MENU && channelList.hasFocus()) {
            toggleFavourite(channelList.getSelectedItemPosition());
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // ---------- hiding playlists / lists / groups ----------

    private void offerHide(final String key) {
        if (!(key.startsWith(P_PREFIX) || key.startsWith(F_PREFIX) || key.startsWith(G_PREFIX))) return;
        String label = lib.labelOf.get(key);
        if (label == null) return;
        final String name = label;
        final int count = groupCount(key);
        new AlertDialog.Builder(this)
                .setTitle("Hide \"" + name + "\"?")
                .setMessage(String.format(Locale.US, "Its %,d channels won't appear anywhere (lists, search, "
                        + "All channels) and won't be checked in the background.\n\n"
                        + "Bring it back any time: Playlists → ⚙ Settings → Hidden.", count))
                .setPositiveButton("Hide", (d, w) -> {
                    Set<String> h = Store.hidden(this);
                    h.add(key);
                    Store.setHidden(this, h);
                    Store.setHiddenLabel(this, key, name);
                    if (key.equals(selectedKey)) selectedKey = KEY_ALL;
                    rebuildGroups();
                    Toast.makeText(this, "Hidden: " + name, Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showHiddenManager() {
        final List<String> keys = new ArrayList<>(Store.hidden(this));
        if (keys.isEmpty()) {
            Toast.makeText(this, "Nothing is hidden. Long-press a playlist, list or group to hide it.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        final String[] labels = new String[keys.size()];
        final boolean[] keep = new boolean[keys.size()];
        for (int i = 0; i < keys.size(); i++) {
            labels[i] = Store.hiddenLabel(this, keys.get(i));
            keep[i] = true;
        }
        new AlertDialog.Builder(this)
                .setTitle("Hidden (untick to show again)")
                .setMultiChoiceItems(labels, keep, (d, which, checked) -> keep[which] = checked)
                .setPositiveButton("Done", (d, w) -> {
                    Set<String> h = new HashSet<>();
                    for (int i = 0; i < keys.size(); i++) if (keep[i]) h.add(keys.get(i));
                    Store.setHidden(this, h);
                    rebuildGroups();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---------- crash report from the last run ----------

    private void showCrashReportIfAny() {
        final File f = new File(getFilesDir(), App.CRASH_FILE);
        if (!f.exists()) return;
        String report;
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            report = new String(Http.readAll(in), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            f.delete();
            return;
        }
        final String text = report;
        new AlertDialog.Builder(this)
                .setTitle("Tonton closed unexpectedly last time")
                .setMessage("A crash report was saved. Sharing it helps get the problem fixed.")
                .setPositiveButton("Share report", (d, w) -> {
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("text/plain");
                    send.putExtra(Intent.EXTRA_SUBJECT, "Tonton Player crash report");
                    send.putExtra(Intent.EXTRA_TEXT, text);
                    try {
                        startActivity(Intent.createChooser(send, "Share crash report"));
                    } catch (Exception ignored) {
                    }
                    f.delete();
                })
                .setNeutralButton("Show", (d, w) -> {
                    new AlertDialog.Builder(this).setTitle("Crash report").setMessage(text)
                            .setPositiveButton("Close", null).show();
                    f.delete();
                })
                .setNegativeButton("Dismiss", (d, w) -> f.delete())
                .show();
    }

    private void showPlaylists() {
        final List<Source> list = Store.sources(this);
        String[] items = new String[list.size() + 2];
        for (int i = 0; i < list.size(); i++) {
            Source s = list.get(i);
            List<Channel> l = channelsBySource.get(s.id);
            items[i] = "✎ " + (s.name.isEmpty() ? "Playlist " + (i + 1) : s.name)
                    + (l != null ? String.format(Locale.US, "  (%,d)", l.size()) : "");
        }
        items[list.size()] = "+ Add playlist";
        items[list.size() + 1] = "⚙ Settings";
        new AlertDialog.Builder(this)
                .setTitle("Playlists (tap to edit)")
                .setItems(items, (d, which) -> {
                    if (which == list.size()) openSourceEditor(null);
                    else if (which == list.size() + 1) showSettings();
                    else openSourceEditor(list.get(which).id);
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void showSettings() {
        final boolean sweep = Store.sweepEnabled(this);
        final boolean resume = Store.resumeLast(this);
        final boolean afr = Store.matchFrameRate(this);
        final boolean level = Store.levelVolume(this);
        final boolean cc = Store.captionsOn(this);
        final boolean dup = Store.hideDuplicates(this);
        String[] items = {
                "Quality: " + QualityCap.NAMES[Store.qualityCap(this)],
                "Buffer: " + BufferMode.NAMES[Store.bufferMode(this)],
                (afr ? "✓ " : "✗ ") + "Match TV refresh rate (smooth motion)",
                (level ? "✓ " : "✗ ") + "Even out volume between channels",
                (cc ? "✓ " : "✗ ") + "Show captions when available",
                (dup ? "✓ " : "✗ ") + "Merge duplicate channels (one row per channel)",
                "Undo all \"don't merge\" choices (" + Store.neverMerge(this).size() + ")",
                (sweep ? "✓ " : "✗ ") + "Check all channels in the background",
                "Re-check all channels (forget saved \"online\" results)",
                "Hidden playlists, lists & groups (" + Store.hidden(this).size() + ")…",
                (resume ? "✓ " : "✗ ") + "Open the last channel when the app starts"};
        new AlertDialog.Builder(this)
                .setTitle("Settings")
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0: showQualityCaps(); return;
                        case 1: showBufferModes(); return;
                        case 2: Store.setMatchFrameRate(this, !afr); break;
                        case 3: Store.setLevelVolume(this, !level); break;
                        case 4: Store.setCaptionsOn(this, !cc); break;
                        case 5:
                            Store.setHideDuplicates(this, !dup);
                            rebuildGroups();
                            break;
                        case 6:
                            Store.clearNeverMerge(this);
                            rebuildGroups();
                            break;
                        case 7:
                            Store.setSweepEnabled(this, !sweep);
                            if (sweep) stopSweep();
                            else startSweep();
                            break;
                        case 9:
                            showHiddenManager();
                            return;
                        case 10:
                            Store.setResumeLast(this, !resume);
                            break;
                        default: {
                            final android.content.Context app = getApplicationContext();
                            stopSweep();
                            modelExec.execute(() -> {
                                StatusStore.get(app).clearOnline();
                                StatusStore.get(app).save();
                            });
                            sweptNow.set(0);
                            rebuildGroups(); // the sweep restarts once the list is rebuilt
                            Toast.makeText(this, "All channels will be checked again", Toast.LENGTH_SHORT).show();
                            break;
                        }
                    }
                    showSettings(); // reopen to show the new value
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void showBufferModes() {
        String[] labels = new String[BufferMode.NAMES.length];
        for (int i = 0; i < labels.length; i++) labels[i] = BufferMode.NAMES[i] + "\n" + BufferMode.DESCRIPTIONS[i];
        new AlertDialog.Builder(this)
                .setTitle("Buffer")
                .setSingleChoiceItems(labels, Store.bufferMode(this), (d, which) -> {
                    Store.setBufferMode(this, which);
                    Toast.makeText(this, "Buffer: " + BufferMode.NAMES[which], Toast.LENGTH_SHORT).show();
                    d.dismiss();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void showQualityCaps() {
        String[] labels = new String[QualityCap.NAMES.length];
        for (int i = 0; i < labels.length; i++) labels[i] = QualityCap.NAMES[i] + "\n" + QualityCap.DESCRIPTIONS[i];
        new AlertDialog.Builder(this)
                .setTitle("Video quality")
                .setSingleChoiceItems(labels, Store.qualityCap(this), (d, which) -> {
                    Store.setQualityCap(this, which);
                    Toast.makeText(this, "Quality: " + QualityCap.NAMES[which], Toast.LENGTH_SHORT).show();
                    d.dismiss();
                })
                .setNegativeButton("Close", null)
                .show();
    }


    private void openSourceEditor(String id) {
        Intent i = new Intent(this, SourceActivity.class);
        if (id != null) i.putExtra(SourceActivity.EXTRA_ID, id);
        startActivityForResult(i, REQ_SOURCE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_SOURCE || resultCode != RESULT_OK) return;
        reloadEverything();
    }

    // =====================================================================================
    // Adapters
    // =====================================================================================

    private class GroupAdapter extends BaseAdapter {
        @Override public int getCount() { return groupKeys.size(); }
        @Override public Object getItem(int p) { return groupKeys.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override
        public View getView(int pos, View convertView, ViewGroup parent) {
            TextView tv = (TextView) (convertView != null ? convertView
                    : LayoutInflater.from(MainActivity.this).inflate(R.layout.item_group, parent, false));
            String key = groupKeys.get(pos);
            tv.setText(groupLabel(key) + "  (" + String.format(Locale.US, "%,d", groupCount(key)) + ")");
            return tv;
        }
    }

    private static class Holder {
        TextView num, name, star, quality, dot;
        ImageView logo;
    }

    private void updateSortButton() {
        sortButton.setText(sortAz ? "A–Z ✓" : "A–Z");
    }

    private boolean jumpToLetter(char letter) {
        if (!sortAz || view.letters.isEmpty()) return false;
        String want = String.valueOf(Character.toUpperCase(letter));
        int idx = view.letters.indexOf(want);
        if (idx < 0) return false;
        channelList.requestFocus();
        channelList.setSelection(view.starts.get(idx));
        return true;
    }

    private class ChannelAdapter extends BaseAdapter implements SectionIndexer {
        @Override
        public Object[] getSections() {
            return view.letters.toArray();
        }

        @Override
        public int getPositionForSection(int section) {
            if (view.starts.isEmpty()) return 0;
            return view.starts.get(Math.max(0, Math.min(section, view.starts.size() - 1)));
        }

        @Override
        public int getSectionForPosition(int position) {
            // binary search: thousands of channels, up to 27 letters
            int lo = 0, hi = view.starts.size() - 1, s = 0;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                if (view.starts.get(mid) <= position) {
                    s = mid;
                    lo = mid + 1;
                } else {
                    hi = mid - 1;
                }
            }
            return s;
        }

        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int p) { return shown.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override
        public View getView(int pos, View convertView, ViewGroup parent) {
            View v = convertView;
            Holder h;
            if (v == null) {
                v = LayoutInflater.from(MainActivity.this).inflate(R.layout.item_channel, parent, false);
                h = new Holder();
                h.num = v.findViewById(R.id.num);
                h.name = v.findViewById(R.id.name);
                h.star = v.findViewById(R.id.star);
                h.dot = v.findViewById(R.id.dot);
                h.quality = v.findViewById(R.id.quality);
                h.logo = v.findViewById(R.id.logo);
                v.setTag(h);
            } else {
                h = (Holder) v.getTag();
            }
            Channel c = shown.get(pos);
            h.num.setText(String.valueOf(pos + 1));
            List<Channel> copies = view.copies.get(c);
            if (copies != null) {
                android.text.SpannableString sp = new android.text.SpannableString(c.name + "  ×" + copies.size());
                sp.setSpan(new android.text.style.ForegroundColorSpan(0xFF9AA4B2), c.name.length(), sp.length(), 0);
                h.name.setText(sp);
            } else {
                h.name.setText(c.name);
            }
            h.star.setVisibility(isFav(c) ? View.VISIBLE : View.GONE);
            h.dot.setVisibility(lib.onlineSet.contains(c) ? View.VISIBLE : View.INVISIBLE);
            boolean off = lib.offlineSet.contains(c);
            String tier = lib.tierOf.get(c);
            h.name.setTextColor(off ? 0xFF8A6A6A : 0xFFFFFFFF);
            if (off) {
                h.quality.setVisibility(View.VISIBLE);
                h.quality.setText("OFFLINE");
                h.quality.setBackgroundResource(R.drawable.badge_offline);
                h.quality.setTextColor(0xFFFF6B6B);
            } else if (tier == null) {
                h.quality.setVisibility(View.GONE);
            } else {
                boolean real = lib.measuredSet.contains(c);
                h.quality.setVisibility(View.VISIBLE);
                h.quality.setText(Quality.badge(tier));
                h.quality.setBackgroundResource(real ? R.drawable.badge_measured : R.drawable.badge_guess);
                h.quality.setTextColor(real ? 0xFF0E1116 : 0xFF9AA4B2);
            }
            LogoLoader.load(c.logo, h.logo);
            return v;
        }
    }
}
