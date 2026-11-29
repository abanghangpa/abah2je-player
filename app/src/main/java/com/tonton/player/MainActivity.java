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
import android.widget.SectionIndexer;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Main screen. Every saved playlist is loaded together:
 * "All channels" shows everything; each playlist is a folder in the left column holding its own
 * groups (and, for GitHub repo playlists, one sub-folder per list).
 */
public class MainActivity extends Activity {

    private static final int REQ_SOURCE = 1;
    private static final String KEY_FAV = "fav";
    private static final String KEY_ALL = "all";
    private static final String KEY_OFF = "off";
    private static final String KEY_QF = "qf";        // the Quality folder
    private static final String Q_PREFIX = "q:";      // q:<tier>
    private static final String P_PREFIX = "p:";      // p:<sourceId>            a playlist
    private static final String F_PREFIX = "f:";      // f:<sourceId>|<folder>   a list inside a repo playlist
    private static final String G_PREFIX = "g:";      // g:<sourceId>|<group>    a group
    private static final String SEP = " · ";          // "Malaysia · News" = folder Malaysia, group News
    private static final String INDENT = "      ";
    private static final long OFFLINE_RECHECK_MS = 60 * 60 * 1000L;
    private static final long CHECK_EVERY_MS = 10 * 60 * 1000L;

    private ListView groupList, channelList;
    private EditText search;
    private TextView sourceTitle, status;
    private ProgressBar progress;

    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private final ExecutorService probeExec = Executors.newFixedThreadPool(4);
    private final Handler handler = new Handler(Looper.getMainLooper());
    private int loadToken;
    private int loadingCount;

    /** Playlists already refreshed since the app was started ("every time the app opens"). */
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

    // ----- data from every playlist -----
    private List<Source> sources = new ArrayList<>();
    private final Map<String, List<Channel>> channelsBySource = new LinkedHashMap<>();
    private final Map<String, String> loadErrors = new HashMap<>();
    private final IdentityHashMap<Channel, Source> srcOf = new IdentityHashMap<>();
    private List<Channel> all = new ArrayList<>();

    // ----- sidebar -----
    private final List<String> groupKeys = new ArrayList<>();
    private final Map<String, List<Channel>> listForKey = new HashMap<>();
    private final Map<String, String> parentOf = new HashMap<>();
    private final Map<String, List<String>> childrenOf = new LinkedHashMap<>();
    private final Map<String, String> labelOf = new HashMap<>();
    private String selectedKey = KEY_ALL;
    private String expandedSource = "";               // p: key of the open playlist
    private String expandedFolder = "";               // f: key of the open list
    private boolean qualityExpanded;
    private boolean firstLoadDone;

    // ----- per-channel info -----
    private Set<String> favs;
    private Map<String, Integer> measured = new HashMap<>();
    private Map<String, Long> offline = new HashMap<>();
    private final Map<String, List<Channel>> byQuality = new LinkedHashMap<>();
    private final IdentityHashMap<Channel, String> nameTier = new IdentityHashMap<>();
    private final IdentityHashMap<Channel, String> tierOf = new IdentityHashMap<>();
    private final Set<Channel> measuredSet = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private final List<Channel> offlineList = new ArrayList<>();
    private final Set<Channel> offlineSet = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean checkingOffline;

    private boolean sortAz;
    private Button sortButton;
    private final Map<Channel, String> sortKeys = ChannelSort.newKeyCache();
    private final List<String> sectionLetters = new ArrayList<>();
    private final List<Integer> sectionStarts = new ArrayList<>();

    private final GroupAdapter groupAdapter = new GroupAdapter();
    private final ChannelAdapter channelAdapter = new ChannelAdapter();
    private List<Channel> shown = new ArrayList<>();
    /** Shown row -> all its copies (same channel from several links/playlists). */
    private final Map<Channel, List<Channel>> copiesOf = Dedupe.newCopiesMap();
    private int uniqueAllCount;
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

        favs = Store.favourites(this);
        Dedupe.neverMerge = Store.neverMerge(this);
        measured = Store.measuredHeights(this);
        offline = Store.offline(this);
        groupList.setAdapter(groupAdapter);
        channelList.setAdapter(channelAdapter);

        groupList.setOnItemClickListener((p, v, pos, id) -> {
            if (pos < 0 || pos >= groupKeys.size()) return;
            String key = groupKeys.get(pos);
            if (isFolder(key)) {
                toggleFolder(key); // OK / tap on a folder opens or closes it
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
        channelList.setOnItemClickListener((p, v, pos, id) -> play(pos));
        channelList.setOnItemLongClickListener((p, v, pos, id) -> {
            toggleFavourite(pos);
            return true;
        });

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { applyFilter(); }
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
            channelList.setSelection(0);
            Toast.makeText(this, sortAz ? "Sorted A–Z" : "Playlist order", Toast.LENGTH_SHORT).show();
        });

        sources = Store.sources(this);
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
        java.util.Set<String> nm = Store.neverMerge(this);
        boolean mergeChanged = !nm.equals(Dedupe.neverMerge);
        Dedupe.neverMerge = nm;
        boolean returning = lastQueue != null && PlaybackQueue.list == lastQueue && lastQueue == shown;
        int lastIndex = PlaybackQueue.index;
        Map<String, Integer> m = Store.measuredHeights(this);
        Map<String, Long> off = Store.offline(this);
        if (mergeChanged || !m.equals(measured) || !off.keySet().equals(offline.keySet())) {
            measured = m;
            offline = off;
            if (!all.isEmpty()) rebuildGroups();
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
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(periodicCheck);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        exec.shutdownNow();
        probeExec.shutdownNow();
    }

    // =====================================================================================
    // Loading every playlist
    // =====================================================================================

    private void showEmpty() {
        channelsBySource.clear();
        mergeAll();
        rebuildGroups();
        status.setText("No playlist yet. Tap Playlists to add your M3U link, Xtream login or GitHub repo.");
    }

    /**
     * Loads the given playlists one after another (saved copy unless refresh), showing each as
     * soon as it's ready.
     *
     * @param background keep showing everything while updating (auto-refresh)
     */
    private void loadSources(final List<Source> which, final boolean refresh, final boolean background) {
        final int token = loadToken;
        for (final Source s : which) {
            final boolean hadCache = Store.cacheFile(this, s.id).exists();
            loadingCount++;
            progress.setVisibility(View.VISIBLE);
            if (background) status.setText("Updating " + nameOf(s) + "…");
            else if (refresh || !hadCache) status.setText("Downloading " + nameOf(s) + "…");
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
                    if (loadingCount == 0) progress.setVisibility(View.GONE);
                    if (result != null) {
                        if (refresh || !hadCache) REFRESHED_THIS_LAUNCH.add(s.id);
                        loadErrors.remove(s.id);
                        channelsBySource.put(s.id, result);
                    } else {
                        String msg = error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
                        loadErrors.put(s.id, msg);
                        // background update failed: keep showing the saved list
                        if (!background && !channelsBySource.containsKey(s.id)) {
                            channelsBySource.put(s.id, new ArrayList<>());
                        }
                    }
                    if (notice != null) Toast.makeText(MainActivity.this, nameOf(s) + ": " + notice,
                            Toast.LENGTH_LONG).show();
                    onDataChanged();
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
        sources = Store.sources(this);
        channelsBySource.clear();
        loadErrors.clear();
        if (sources.isEmpty()) {
            showEmpty();
            return;
        }
        loadSources(sources, false, false); // edited playlists have no saved copy, so they download
    }

    /** Refresh button: the playlist you're looking at, or everything from "All channels". */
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

    private void mergeAll() {
        all = new ArrayList<>();
        srcOf.clear();
        sortKeys.clear();
        nameTier.clear();
        for (Source s : sources) {
            List<Channel> l = channelsBySource.get(s.id);
            if (l == null) continue;
            for (Channel c : l) {
                all.add(c);
                srcOf.put(c, s);
                String t = Quality.fromName(c.name);
                if (t != null) nameTier.put(c, t);
            }
        }
    }

    private void onDataChanged() {
        int keepPos = channelList.getFirstVisiblePosition();
        mergeAll();
        if (!firstLoadDone && !all.isEmpty()) {
            firstLoadDone = true;
            selectedKey = hasFavourites() ? KEY_FAV : KEY_ALL;
        }
        rebuildGroups();
        updateStatus();
        if (keepPos > 0 && keepPos < shown.size()) channelList.setSelection(keepPos);
    }

    private void updateStatus() {
        if (loadingCount > 0) return;
        StringBuilder b = new StringBuilder();
        int n = sources.size();
        b.append(n).append(n == 1 ? " playlist · " : " playlists · ")
                .append(String.format(Locale.US, "%,d channels", all.size()));
        if (!loadErrors.isEmpty()) {
            List<String> bad = new ArrayList<>();
            for (Source s : sources) if (loadErrors.containsKey(s.id)) bad.add(nameOf(s));
            b.append(" · couldn't load ").append(android.text.TextUtils.join(", ", bad));
            if (bad.size() == 1) b.append(" (").append(loadErrors.values().iterator().next()).append(')');
        } else {
            b.append(" · long-press a channel to favourite");
        }
        status.setText(b.toString());
    }

    // =====================================================================================
    // Sidebar: playlists → lists → groups
    // =====================================================================================

    private String key(Channel c) {
        Source s = srcOf.get(c);
        return Store.channelKey(s != null ? s.id : "", c);
    }

    private void rebuildGroups() {
        listForKey.clear();
        parentOf.clear();
        childrenOf.clear();
        labelOf.clear();
        byQuality.clear();
        tierOf.clear();
        measuredSet.clear();
        offlineList.clear();
        offlineSet.clear();

        for (Channel c : all) {
            String k = key(c);
            if (offline.containsKey(k)) {
                offlineList.add(c);
                offlineSet.add(c);
            }
            Integer h = measured.get(k);
            String tier = h != null ? Quality.fromHeight(h) : nameTier.get(c);
            if (h != null) measuredSet.add(c);
            if (tier != null) {
                tierOf.put(c, tier);
                List<Channel> q = byQuality.get(tier);
                if (q == null) {
                    q = new ArrayList<>();
                    byQuality.put(tier, q);
                }
                q.add(c);
            }
        }

        // Build each playlist's tree: playlist -> (lists ->) groups
        for (Source s : sources) {
            List<Channel> chans = channelsBySource.get(s.id);
            if (chans == null) chans = new ArrayList<>();
            String pKey = P_PREFIX + s.id;
            listForKey.put(pKey, chans);
            labelOf.put(pKey, nameOf(s));
            List<String> top = new ArrayList<>();
            childrenOf.put(pKey, top);

            Map<String, List<Channel>> byGroup = new LinkedHashMap<>();
            for (Channel c : chans) {
                List<Channel> g = byGroup.get(c.group);
                if (g == null) {
                    g = new ArrayList<>();
                    byGroup.put(c.group, g);
                }
                g.add(c);
            }
            List<String> names = new ArrayList<>(byGroup.keySet());
            if (sortAz) {
                java.util.Collections.sort(names, (x, y) -> ChannelSort.sortKey(x).compareTo(ChannelSort.sortKey(y)));
            }
            Set<String> folderNames = new HashSet<>();
            for (String g : names) {
                int i = g.indexOf(SEP);
                if (i > 0) folderNames.add(g.substring(0, i));
            }
            for (String g : names) {
                String gKey = G_PREFIX + s.id + "|" + g;
                listForKey.put(gKey, byGroup.get(g));
                String folder = folderOf(g, folderNames);
                if (folder == null) {
                    top.add(gKey);
                    parentOf.put(gKey, pKey);
                    labelOf.put(gKey, g);
                    continue;
                }
                String fKey = F_PREFIX + s.id + "|" + folder;
                if (!childrenOf.containsKey(fKey)) {
                    childrenOf.put(fKey, new ArrayList<>());
                    listForKey.put(fKey, new ArrayList<>());
                    labelOf.put(fKey, folder);
                    parentOf.put(fKey, pKey);
                    top.add(fKey);
                }
                childrenOf.get(fKey).add(gKey);
                listForKey.get(fKey).addAll(byGroup.get(g));
                parentOf.put(gKey, fKey);
                int i = g.indexOf(SEP);
                labelOf.put(gKey, i > 0 ? g.substring(i + SEP.length()) : "Other");
            }
        }
        uniqueAllCount = Store.hideDuplicates(this)
                ? Dedupe.collapse(all, true, null, null).size() : all.size();
        buildGroupKeys();
        applyFilter();
    }

    private static String folderOf(String group, Set<String> folderNames) {
        int i = group.indexOf(SEP);
        if (i > 0) return group.substring(0, i);
        return folderNames.contains(group) ? group : null; // a list with no groups of its own
    }

    /** With a single playlist there's no playlist row: its groups sit at the top level. */
    private boolean showPlaylistRows() {
        return sources.size() > 1;
    }

    /** Builds the visible rows from the data, honouring which folders are open. */
    private void buildGroupKeys() {
        groupKeys.clear();
        groupKeys.add(KEY_FAV);
        groupKeys.add(KEY_ALL);
        if (!offlineList.isEmpty()) groupKeys.add(KEY_OFF);
        if (!byQuality.isEmpty()) {
            groupKeys.add(KEY_QF);
            if (qualityExpanded) {
                for (String t : Quality.ORDER) if (byQuality.containsKey(t)) groupKeys.add(Q_PREFIX + t);
            }
        }
        for (Source s : sources) {
            String pKey = P_PREFIX + s.id;
            boolean rows = showPlaylistRows();
            if (rows) groupKeys.add(pKey);
            if (rows && !pKey.equals(expandedSource)) continue;
            List<String> top = childrenOf.get(pKey);
            if (top == null) continue;
            for (String k : top) {
                groupKeys.add(k);
                if (k.startsWith(F_PREFIX) && k.equals(expandedFolder)) {
                    List<String> subs = childrenOf.get(k);
                    // a list with a single group needs no sub-rows
                    if (subs != null && subs.size() > 1) groupKeys.addAll(subs);
                }
            }
        }
        // the selected row got hidden (its folder closed): select the nearest visible parent
        String k = selectedKey;
        while (k != null && !groupKeys.contains(k)) k = parentKey(k);
        selectedKey = k != null ? k : KEY_ALL;
        groupAdapter.notifyDataSetChanged();
        groupList.setItemChecked(groupKeys.indexOf(selectedKey), true);
    }

    private String parentKey(String key) {
        if (key.startsWith(Q_PREFIX)) return KEY_QF;
        String p = parentOf.get(key);
        if (p != null && p.startsWith(P_PREFIX) && !showPlaylistRows()) return null;
        return p;
    }

    private boolean isFolder(String key) {
        return KEY_QF.equals(key) || key.startsWith(F_PREFIX) || key.startsWith(P_PREFIX);
    }

    /** Depth for indenting: playlist rows 0, their lists/groups 1, groups inside a list 2. */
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
        applyFilter();
        int pos = groupKeys.indexOf(key);
        groupList.setSelection(pos);
        groupList.setItemChecked(pos, true);
        channelList.setSelection(0);
    }

    /** The playlist a sidebar row belongs to, or null for Favourites/All/Offline/Quality. */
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
        if (KEY_ALL.equals(key)) return "All channels";
        if (KEY_OFF.equals(key)) return "⚠ Offline";
        if (KEY_QF.equals(key)) return (qualityExpanded ? "▾ " : "▸ ") + "▣ Quality";
        if (key.startsWith(Q_PREFIX)) return INDENT + key.substring(Q_PREFIX.length());
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < depth(key); i++) b.append(INDENT);
        if (key.startsWith(P_PREFIX)) b.append(key.equals(expandedSource) ? "▾ " : "▸ ").append("📺 ");
        else if (key.startsWith(F_PREFIX)) b.append(key.equals(expandedFolder) ? "▾ " : "▸ ");
        String label = labelOf.get(key);
        return b.append(label != null ? label : "").toString();
    }

    private int groupCount(String key) {
        if (KEY_FAV.equals(key)) return countFavourites();
        if (KEY_ALL.equals(key)) return uniqueAllCount;
        if (KEY_OFF.equals(key)) return offlineList.size();
        if (KEY_QF.equals(key)) return tierOf.size();
        List<Channel> l = key.startsWith(Q_PREFIX) ? byQuality.get(key.substring(Q_PREFIX.length()))
                : listForKey.get(key);
        return l != null ? l.size() : 0;
    }

    // =====================================================================================
    // Offline re-checks (all playlists)
    // =====================================================================================

    private void checkOffline(boolean force) {
        if (checkingOffline || offlineList.isEmpty() || loadingCount > 0) return;
        final boolean first = !offlineCheckedThisLaunch;
        offlineCheckedThisLaunch = true;
        long now = System.currentTimeMillis();
        final List<Channel> due = new ArrayList<>();
        for (Channel c : offlineList) {
            Long last = offline.get(key(c));
            if (force || first || last == null || now - last >= OFFLINE_RECHECK_MS) due.add(c);
        }
        if (due.isEmpty()) return;
        checkingOffline = true;
        final android.content.Context app = getApplicationContext();
        final java.util.concurrent.atomic.AtomicInteger left = new java.util.concurrent.atomic.AtomicInteger(due.size());
        final java.util.concurrent.atomic.AtomicInteger back = new java.util.concurrent.atomic.AtomicInteger();
        // If this device has no internet, every check would fail: skip and leave the list untouched
        probeExec.execute(() -> {
            if (!NetCheck.hasInternet(app)) {
                runOnUiThread(() -> checkingOffline = false);
                return;
            }
            for (final Channel c : due) {
                final Source s = srcOf.get(c);
                final String k = key(c);
                probeExec.execute(() -> {
                    if (StreamProbe.isOnline(c.url, StreamHeaders.forChannel(c, s != null ? s.userAgent : null))) {
                        Store.markOnline(app, k);
                        back.incrementAndGet();
                    } else {
                        Store.markOffline(app, k); // still down: remember when we checked
                    }
                    if (left.decrementAndGet() == 0) {
                        runOnUiThread(() -> {
                            checkingOffline = false;
                            if (isFinishing()) return;
                            offline = Store.offline(this);
                            if (back.get() > 0) {
                                rebuildGroups();
                                Toast.makeText(this, back.get() + (back.get() == 1 ? " channel is" : " channels are")
                                        + " back online", Toast.LENGTH_SHORT).show();
                            }
                        });
                    }
                });
            }
        });
    }

    // =====================================================================================
    // Filtering
    // =====================================================================================

    private boolean isFav(Channel c) {
        if (favs.contains(key(c))) return true;
        List<Channel> copies = copiesOf.get(c); // a merged row is a favourite if any copy is
        if (copies != null) for (Channel x : copies) if (favs.contains(key(x))) return true;
        return false;
    }

    private boolean hasFavourites() {
        for (Channel c : all) if (isFav(c)) return true;
        return false;
    }

    private int countFavourites() {
        int n = 0;
        for (Channel c : all) if (isFav(c)) n++;
        return n;
    }

    private void selectGroup(int pos) {
        if (pos < 0 || pos >= groupKeys.size()) return;
        selectedKey = groupKeys.get(pos);
        groupList.setItemChecked(pos, true);
        applyFilter();
        channelList.setSelection(0);
    }

    private List<Channel> baseList() {
        if (KEY_ALL.equals(selectedKey)) return all;
        if (KEY_OFF.equals(selectedKey)) return new ArrayList<>(offlineList);
        if (KEY_FAV.equals(selectedKey)) {
            List<Channel> out = new ArrayList<>();
            for (Channel c : all) if (isFav(c)) out.add(c);
            return out;
        }
        if (KEY_QF.equals(selectedKey)) {
            List<Channel> out = new ArrayList<>();
            for (Channel c : all) if (tierOf.containsKey(c)) out.add(c);
            return out;
        }
        List<Channel> l = selectedKey.startsWith(Q_PREFIX)
                ? byQuality.get(selectedKey.substring(Q_PREFIX.length())) : listForKey.get(selectedKey);
        return l != null ? l : new ArrayList<>();
    }

    private void applyFilter() {
        String q = search.getText().toString().trim();
        if (q.isEmpty()) {
            shown = baseList();
        } else {
            // Search looks through every channel of every playlist (name and group)
            String[] words = ChannelSort.queryWords(q);
            List<Channel> out = new ArrayList<>();
            for (Channel c : all) if (ChannelSort.matches(c, words, sortKeys)) out.add(c);
            shown = out;
        }
        // Duplicates: in combined views one row per channel; inside a playlist only identical links merge
        copiesOf.clear();
        boolean combined = !q.isEmpty() || KEY_ALL.equals(selectedKey) || KEY_FAV.equals(selectedKey)
                || KEY_QF.equals(selectedKey) || selectedKey.startsWith(Q_PREFIX);
        if (Store.hideDuplicates(this) && !KEY_OFF.equals(selectedKey)) {
            shown = Dedupe.collapse(shown, combined, offlineSet, copiesOf);
        }
        if (sortAz) {
            shown = ChannelSort.sortAz(shown, sortKeys);
            ChannelSort.buildSections(shown, sortKeys, sectionLetters, sectionStarts);
        } else {
            sectionLetters.clear();
            sectionStarts.clear();
        }
        channelAdapter.notifyDataSetChanged();
        channelList.setFastScrollEnabled(false);
        channelList.setFastScrollEnabled(true);
    }

    // =====================================================================================
    // Actions
    // =====================================================================================

    private void play(int pos) {
        if (pos < 0 || pos >= shown.size()) return;
        PlaybackQueue.list = shown;
        PlaybackQueue.index = pos;
        PlaybackQueue.sourceOf = new IdentityHashMap<>(srcOf);
        PlaybackQueue.allChannels = all;
        lastQueue = shown;
        startActivity(new Intent(this, PlayerActivity.class));
    }

    private void toggleFavourite(int pos) {
        if (pos < 0 || pos >= shown.size()) return;
        Channel c = shown.get(pos);
        boolean now = Store.toggleFavourite(this, key(c));
        favs = Store.favourites(this);
        Toast.makeText(this, (now ? "Added to favourites: " : "Removed from favourites: ") + c.name,
                Toast.LENGTH_SHORT).show();
        if (KEY_FAV.equals(selectedKey) && search.getText().length() == 0) {
            applyFilter();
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

    /** Playlists menu: tap one to edit it, add a new one, or open settings. */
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
                "Undo all \"don't merge\" choices (" + Store.neverMerge(this).size() + ")"};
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
                        default:
                            Store.clearNeverMerge(this);
                            rebuildGroups();
                            break;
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

    // ---------- adapters ----------

    private class GroupAdapter extends BaseAdapter {
        @Override public int getCount() { return groupKeys.size(); }
        @Override public Object getItem(int p) { return groupKeys.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override
        public View getView(int pos, View convertView, ViewGroup parent) {
            TextView tv = (TextView) (convertView != null ? convertView
                    : LayoutInflater.from(MainActivity.this).inflate(R.layout.item_group, parent, false));
            String key = groupKeys.get(pos);
            tv.setText(groupLabel(key) + "  (" + groupCount(key) + ")");
            return tv;
        }
    }

    private static class Holder {
        TextView num, name, star, quality;
        ImageView logo;
    }

    private void updateSortButton() {
        sortButton.setText(sortAz ? "A–Z ✓" : "A–Z");
    }

    /** Letter jump on TV remotes: pressing a letter key jumps to channels starting with it. */
    private boolean jumpToLetter(char letter) {
        if (!sortAz || sectionLetters.isEmpty()) return false;
        String want = String.valueOf(Character.toUpperCase(letter));
        int idx = sectionLetters.indexOf(want);
        if (idx < 0) return false;
        channelList.requestFocus();
        channelList.setSelection(sectionStarts.get(idx));
        return true;
    }

    private class ChannelAdapter extends BaseAdapter implements SectionIndexer {
        @Override
        public Object[] getSections() {
            return sectionLetters.toArray();
        }

        @Override
        public int getPositionForSection(int section) {
            if (sectionStarts.isEmpty()) return 0;
            return sectionStarts.get(Math.max(0, Math.min(section, sectionStarts.size() - 1)));
        }

        @Override
        public int getSectionForPosition(int position) {
            int s = 0;
            for (int i = 0; i < sectionStarts.size(); i++) {
                if (sectionStarts.get(i) <= position) s = i;
                else break;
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
                h.quality = v.findViewById(R.id.quality);
                h.logo = v.findViewById(R.id.logo);
                v.setTag(h);
            } else {
                h = (Holder) v.getTag();
            }
            Channel c = shown.get(pos);
            h.num.setText(String.valueOf(pos + 1));
            List<Channel> copies = copiesOf.get(c);
            if (copies != null) {
                android.text.SpannableString sp = new android.text.SpannableString(c.name + "  ×" + copies.size());
                sp.setSpan(new android.text.style.ForegroundColorSpan(0xFF9AA4B2), c.name.length(), sp.length(), 0);
                h.name.setText(sp);
            } else {
                h.name.setText(c.name);
            }
            h.star.setVisibility(isFav(c) ? View.VISIBLE : View.GONE);
            String tier = tierOf.get(c);
            h.name.setTextColor(offlineSet.contains(c) ? 0xFF8A6A6A : 0xFFFFFFFF);
            if (offlineSet.contains(c)) {
                h.quality.setVisibility(View.VISIBLE);
                h.quality.setText("OFFLINE");
                h.quality.setBackgroundResource(R.drawable.badge_offline);
                h.quality.setTextColor(0xFFFF6B6B);
            } else if (tier == null) {
                h.quality.setVisibility(View.GONE);
            } else {
                // filled badge = measured while watching, outline = guessed from the name
                h.quality.setVisibility(View.VISIBLE);
                h.quality.setText(Quality.badge(tier));
                boolean real = measuredSet.contains(c);
                h.quality.setBackgroundResource(real ? R.drawable.badge_measured : R.drawable.badge_guess);
                h.quality.setTextColor(real ? 0xFF0E1116 : 0xFF9AA4B2);
            }
            LogoLoader.load(c.logo, h.logo);
            return v;
        }
    }
}
