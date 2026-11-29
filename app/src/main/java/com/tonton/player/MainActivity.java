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
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final int REQ_SOURCE = 1;
    private static final String KEY_FAV = "fav";
    private static final String KEY_ALL = "all";
    private static final String KEY_OFF = "off";
    private static final long OFFLINE_RECHECK_MS = 60 * 60 * 1000L; // every hour
    private static final String Q_PREFIX = "q:";
    private static final String G_PREFIX = "g:";
    private static final String F_PREFIX = "f:";      // folder, e.g. one list of a repo playlist
    private static final String KEY_QF = "qf";        // the Quality folder
    private static final String SEP = " · ";          // "Malaysia · News" = folder Malaysia, group News
    private static final String INDENT = "      ";

    private ListView groupList, channelList;
    private EditText search;
    private TextView sourceTitle, status;
    private ProgressBar progress;

    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private Source source;
    private String loadedSourceId;
    private int loadToken;
    private boolean loading;

    /** Playlists already refreshed since the app was started ("every time the app opens"). */
    private static final Set<String> REFRESHED_THIS_LAUNCH = new HashSet<>();
    private static final long CHECK_EVERY_MS = 10 * 60 * 1000L;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable periodicCheck = new Runnable() {
        @Override
        public void run() {
            maybeAutoRefresh();
            checkOffline(false);
            handler.postDelayed(this, CHECK_EVERY_MS);
        }
    };

    private List<Channel> all = new ArrayList<>();
    private final Map<String, List<Channel>> byGroup = new LinkedHashMap<>();
    private final Map<String, List<Channel>> byQuality = new LinkedHashMap<>();
    /** Sidebar entries: KEY_FAV, KEY_ALL, "q:&lt;tier&gt;", "g:&lt;group name&gt;". */
    private final List<String> groupKeys = new ArrayList<>();
    private String selectedKey = KEY_ALL;
    private String expandedFolder = "";               // only one folder open at a time
    private boolean qualityExpanded;
    private final Map<String, List<Channel>> byFolder = new LinkedHashMap<>();
    private final Map<String, List<String>> folderSubs = new LinkedHashMap<>();
    private final List<String> topGroups = new ArrayList<>(); // ordered top-level entries
    private Set<String> favs;
    private Map<String, Integer> measured = new java.util.HashMap<>();
    private final IdentityHashMap<Channel, String> nameTier = new IdentityHashMap<>();
    private final IdentityHashMap<Channel, String> tierOf = new IdentityHashMap<>();
    private Map<String, Long> offline = new java.util.HashMap<>();
    private final List<Channel> offlineList = new ArrayList<>();
    private final Set<Channel> offlineSet = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private final ExecutorService probeExec = Executors.newFixedThreadPool(4);
    private boolean checkingOffline;
    /** Playlists whose offline channels were already checked since the app started. */
    private static final Set<String> OFFLINE_CHECKED_THIS_LAUNCH = new HashSet<>();
    private boolean sortAz;
    private Button sortButton;
    private final Map<Channel, String> sortKeys = ChannelSort.newKeyCache();
    private final List<String> sectionLetters = new ArrayList<>();
    private final List<Integer> sectionStarts = new ArrayList<>();
    private final Set<Channel> measuredSet = java.util.Collections.newSetFromMap(new IdentityHashMap<>());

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

        favs = Store.favourites(this);
        measured = Store.measuredHeights(this);
        offline = Store.offline(this);
        groupList.setAdapter(groupAdapter);
        channelList.setAdapter(channelAdapter);

        groupList.setOnItemClickListener((p, v, pos, id) -> {
            if (pos < 0 || pos >= groupKeys.size()) return;
            String key = groupKeys.get(pos);
            if (key.startsWith(F_PREFIX) || KEY_QF.equals(key)) {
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

        findViewById(R.id.refresh).setOnClickListener(v -> {
            if (source != null) load(true, false);
        });
        findViewById(R.id.sources).setOnClickListener(v -> showPlaylists());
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
        sourceTitle.setOnClickListener(v -> showPlaylists());

        source = Store.current(this);
        if (source == null) {
            showEmpty();
            if (savedInstanceState == null) openSourceEditor(null);
        } else {
            load(false, false);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        favs = Store.favourites(this);
        boolean returning = lastQueue != null && PlaybackQueue.list == lastQueue && lastQueue == shown;
        int lastIndex = PlaybackQueue.index;
        Map<String, Integer> m = Store.measuredHeights(this);
        Map<String, Long> off = Store.offline(this);
        if (!m.equals(measured) || !off.keySet().equals(offline.keySet())) {
            // new resolutions measured / channels failed or recovered while watching: regroup
            measured = m;
            offline = off;
            if (!all.isEmpty()) rebuildGroups();
        } else {
            channelAdapter.notifyDataSetChanged();
            groupAdapter.notifyDataSetChanged();
        }
        // Return to the channel last watched in the player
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

    // ---------- loading ----------

    private void showEmpty() {
        sourceTitle.setText(R.string.app_name);
        all = new ArrayList<>();
        rebuildGroups();
        status.setText("No playlist yet. Tap Playlists to add your M3U link or Xtream login.");
    }

    /**
     * @param refresh    download a fresh copy instead of using the saved one
     * @param background keep showing the current list while updating (auto-refresh)
     */
    private void load(final boolean refresh, final boolean background) {
        final Source s = source;
        final int token = ++loadToken;
        final boolean hadCache = Store.cacheFile(this, s.id).exists();
        loading = true;
        sourceTitle.setText(s.name.isEmpty() ? getString(R.string.app_name) : s.name);
        progress.setVisibility(View.VISIBLE);
        if (background) status.setText("Updating channel list…");
        else status.setText(refresh || !hadCache ? "Downloading playlist…" : "Loading…");
        exec.execute(() -> {
            try {
                final List<Channel> list = ChannelLoader.load(getApplicationContext(), s, refresh);
                runOnUiThread(() -> {
                    if (isFinishing() || token != loadToken) return;
                    loading = false;
                    progress.setVisibility(View.GONE);
                    if (refresh || !hadCache) REFRESHED_THIS_LAUNCH.add(s.id);
                    boolean newSource = !s.id.equals(loadedSourceId);
                    loadedSourceId = s.id;
                    setChannels(list, newSource);
                    String notice = ChannelLoader.takeNotice();
                    if (notice != null) Toast.makeText(MainActivity.this, notice, Toast.LENGTH_LONG).show();
                    if (background) {
                        status.setText(String.format(Locale.US, "Channel list updated · %,d channels", list.size()));
                    } else {
                        maybeAutoRefresh();
                    }
                    checkOffline(refresh);
                });
            } catch (final Throwable e) {
                runOnUiThread(() -> {
                    if (isFinishing() || token != loadToken) return;
                    loading = false;
                    progress.setVisibility(View.GONE);
                    String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    if (background) {
                        // keep the saved list; try again at the next check
                        status.setText("Couldn't update (" + msg + ") · showing saved list");
                        return;
                    }
                    status.setText("Couldn't load playlist: " + msg);
                    if (!s.id.equals(loadedSourceId)) {
                        loadedSourceId = s.id;
                        all = new ArrayList<>();
                        rebuildGroups();
                    }
                });
            }
        });
    }

    /** Downloads a fresh channel list in the background when the playlist's auto-refresh is due. */
    private void maybeAutoRefresh() {
        Source s = source;
        if (s == null || loading || !s.id.equals(loadedSourceId) || all.isEmpty()) return;
        if (isRefreshDue(s)) load(true, true);
    }

    private boolean isRefreshDue(Source s) {
        if (s.refreshHours < 0) return false;
        File cache = Store.cacheFile(this, s.id);
        if (!cache.exists()) return false;
        if (s.refreshHours == 0) return !REFRESHED_THIS_LAUNCH.contains(s.id);
        long age = System.currentTimeMillis() - cache.lastModified();
        return age >= s.refreshHours * 3600_000L;
    }

    private void setChannels(List<Channel> list, boolean newSource) {
        int keepPos = newSource ? 0 : channelList.getFirstVisiblePosition();
        all = list;
        sortKeys.clear();
        nameTier.clear();
        for (Channel c : all) {
            String t = Quality.fromName(c.name);
            if (t != null) nameTier.put(c, t);
        }
        if (newSource) {
            selectedKey = hasFavourites() ? KEY_FAV : KEY_ALL;
            expandedFolder = "";
            qualityExpanded = false;
            search.setText("");
        }
        rebuildGroups();
        status.setText(String.format(Locale.US, "%,d channels · %d groups · long-press a channel to favourite",
                all.size(), byGroup.size()));
        if (newSource) channelList.requestFocus();
        else if (keepPos > 0 && keepPos < shown.size()) channelList.setSelection(keepPos);
    }

    private void rebuildGroups() {
        byGroup.clear();
        byQuality.clear();
        tierOf.clear();
        measuredSet.clear();
        offlineList.clear();
        offlineSet.clear();
        for (Channel c : all) {
            if (source != null && offline.containsKey(Store.channelKey(source.id, c))) {
                offlineList.add(c);
                offlineSet.add(c);
            }
            List<Channel> g = byGroup.get(c.group);
            if (g == null) {
                g = new ArrayList<>();
                byGroup.put(c.group, g);
            }
            g.add(c);

            // A resolution measured while watching beats a guess from the name
            Integer h = source != null ? measured.get(Store.channelKey(source.id, c)) : null;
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
        // Folders: groups named "Folder · Group" (each list of a repo playlist) fold together
        byFolder.clear();
        folderSubs.clear();
        topGroups.clear();
        List<String> groupNamesOrdered = new ArrayList<>(byGroup.keySet());
        if (sortAz) {
            java.util.Collections.sort(groupNamesOrdered,
                    (x, y) -> ChannelSort.sortKey(x).compareTo(ChannelSort.sortKey(y)));
        }
        java.util.Set<String> folderNames = new java.util.HashSet<>();
        for (String g : groupNamesOrdered) {
            int i = g.indexOf(SEP);
            if (i > 0) folderNames.add(g.substring(0, i));
        }
        for (String g : groupNamesOrdered) {
            String folder = folderOf(g, folderNames);
            if (folder == null) {
                topGroups.add(G_PREFIX + g);
                continue;
            }
            if (!folderSubs.containsKey(folder)) {
                folderSubs.put(folder, new ArrayList<>());
                byFolder.put(folder, new ArrayList<>());
                topGroups.add(F_PREFIX + folder);
            }
            folderSubs.get(folder).add(g);
        }
        for (Channel c : all) {
            String folder = folderOf(c.group, folderNames);
            if (folder != null) byFolder.get(folder).add(c);
        }
        buildGroupKeys();
        applyFilter();
    }

    private static String folderOf(String group, java.util.Set<String> folderNames) {
        int i = group.indexOf(SEP);
        if (i > 0) return group.substring(0, i);
        return folderNames.contains(group) ? group : null; // a list with no groups of its own
    }

    /** Builds the visible sidebar rows from the data, honouring which folder is open. */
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
        for (String top : topGroups) {
            groupKeys.add(top);
            if (top.startsWith(F_PREFIX) && top.substring(F_PREFIX.length()).equals(expandedFolder)) {
                List<String> subs = folderSubs.get(expandedFolder);
                // a folder with a single group needs no sub-rows
                if (subs != null && subs.size() > 1) for (String g : subs) groupKeys.add(G_PREFIX + g);
            }
        }
        if (!groupKeys.contains(selectedKey)) {
            String parent = parentFolderKey(selectedKey);
            selectedKey = parent != null && groupKeys.contains(parent) ? parent : KEY_ALL;
        }
        groupAdapter.notifyDataSetChanged();
        groupList.setItemChecked(groupKeys.indexOf(selectedKey), true);
    }

    /** "g:Malaysia · News" -> "f:Malaysia"; "q:HD" -> "qf"; otherwise null. */
    private String parentFolderKey(String key) {
        if (key.startsWith(Q_PREFIX)) return KEY_QF;
        if (!key.startsWith(G_PREFIX)) return null;
        String g = key.substring(G_PREFIX.length());
        for (Map.Entry<String, List<String>> e : folderSubs.entrySet()) {
            if (e.getValue().contains(g)) return F_PREFIX + e.getKey();
        }
        return null;
    }

    private void toggleFolder(String key) {
        if (KEY_QF.equals(key)) {
            qualityExpanded = !qualityExpanded;
        } else {
            String folder = key.substring(F_PREFIX.length());
            expandedFolder = folder.equals(expandedFolder) ? "" : folder;
        }
        selectedKey = key;
        buildGroupKeys();
        applyFilter();
        int pos = groupKeys.indexOf(key);
        groupList.setSelection(pos);
        groupList.setItemChecked(pos, true);
        channelList.setSelection(0);
    }

    private String groupLabel(String key) {
        if (KEY_FAV.equals(key)) return "★ Favourites";
        if (KEY_ALL.equals(key)) return "All channels";
        if (KEY_OFF.equals(key)) return "⚠ Offline";
        if (KEY_QF.equals(key)) return (qualityExpanded ? "▾ " : "▸ ") + "▣ Quality";
        if (key.startsWith(Q_PREFIX)) return INDENT + key.substring(Q_PREFIX.length());
        if (key.startsWith(F_PREFIX)) {
            String f = key.substring(F_PREFIX.length());
            return (f.equals(expandedFolder) ? "▾ " : "▸ ") + f;
        }
        String g = key.substring(G_PREFIX.length());
        if (parentFolderKey(key) != null) {
            int i = g.indexOf(SEP);
            return INDENT + (i > 0 ? g.substring(i + SEP.length()) : "Other");
        }
        return g;
    }

    private int groupCount(String key) {
        if (KEY_FAV.equals(key)) return countFavourites();
        if (KEY_ALL.equals(key)) return all.size();
        if (KEY_OFF.equals(key)) return offlineList.size();
        if (KEY_QF.equals(key)) return tierOf.size();
        if (key.startsWith(F_PREFIX)) {
            List<Channel> f = byFolder.get(key.substring(F_PREFIX.length()));
            return f != null ? f.size() : 0;
        }
        List<Channel> l = key.startsWith(Q_PREFIX)
                ? byQuality.get(key.substring(Q_PREFIX.length()))
                : byGroup.get(key.substring(G_PREFIX.length()));
        return l != null ? l.size() : 0;
    }

    // ---------- offline re-checks ----------

    /**
     * Quietly re-tests channels marked offline (one small request each, nothing is played).
     * Runs when the app opens, after a playlist refresh, and then for each channel once it's
     * been an hour since its last check.
     */
    private void checkOffline(boolean force) {
        final Source s = source;
        if (s == null || checkingOffline || !s.id.equals(loadedSourceId) || offline.isEmpty()) return;
        final boolean firstThisLaunch = OFFLINE_CHECKED_THIS_LAUNCH.add(s.id);
        long now = System.currentTimeMillis();
        final List<Channel> due = new ArrayList<>();
        for (Channel c : offlineList) {
            Long last = offline.get(Store.channelKey(s.id, c));
            if (force || firstThisLaunch || last == null || now - last >= OFFLINE_RECHECK_MS) due.add(c);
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
            probeAll(s, due, app, left, back);
        });
    }

    private void probeAll(final Source s, List<Channel> due, final android.content.Context app,
                          final java.util.concurrent.atomic.AtomicInteger left,
                          final java.util.concurrent.atomic.AtomicInteger back) {
        for (final Channel c : due) {
            probeExec.execute(() -> {
                String key = Store.channelKey(s.id, c);
                if (StreamProbe.isOnline(c.url, StreamHeaders.forChannel(c, s.userAgent))) {
                    Store.markOnline(app, key);
                    back.incrementAndGet();
                } else {
                    Store.markOffline(app, key); // still down: remember when we checked
                }
                if (left.decrementAndGet() == 0) {
                    runOnUiThread(() -> {
                        checkingOffline = false;
                        if (isFinishing()) return;
                        offline = Store.offline(this);
                        if (back.get() > 0 && s.id.equals(loadedSourceId)) {
                            rebuildGroups();
                            Toast.makeText(this, back.get() + (back.get() == 1 ? " channel is" : " channels are")
                                    + " back online", Toast.LENGTH_SHORT).show();
                        }
                    });
                }
            });
        }
    }

    // ---------- filtering ----------

    private boolean isFav(Channel c) {
        return source != null && favs.contains(Store.favKey(source, c));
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
        if (KEY_QF.equals(selectedKey)) {
            List<Channel> out = new ArrayList<>();
            for (Channel c : all) if (tierOf.containsKey(c)) out.add(c);
            return out;
        }
        if (selectedKey.startsWith(F_PREFIX)) {
            List<Channel> f = byFolder.get(selectedKey.substring(F_PREFIX.length()));
            return f != null ? f : new ArrayList<>();
        }
        if (KEY_FAV.equals(selectedKey)) {
            List<Channel> out = new ArrayList<>();
            for (Channel c : all) if (isFav(c)) out.add(c);
            return out;
        }
        List<Channel> g = selectedKey.startsWith(Q_PREFIX)
                ? byQuality.get(selectedKey.substring(Q_PREFIX.length()))
                : byGroup.get(selectedKey.substring(G_PREFIX.length()));
        return g != null ? g : new ArrayList<>();
    }

    private void applyFilter() {
        String q = search.getText().toString().trim();
        if (q.isEmpty()) {
            shown = baseList();
        } else {
            // Search looks through every channel (name and group), not just the open group.
            // All words must match in any order: "sport hd" finds "HD Sports 1".
            String[] words = ChannelSort.queryWords(q);
            List<Channel> out = new ArrayList<>();
            for (Channel c : all) if (ChannelSort.matches(c, words, sortKeys)) out.add(c);
            shown = out;
        }
        if (sortAz) {
            shown = ChannelSort.sortAz(shown, sortKeys);
            ChannelSort.buildSections(shown, sortKeys, sectionLetters, sectionStarts);
        } else {
            sectionLetters.clear();
            sectionStarts.clear();
        }
        channelAdapter.notifyDataSetChanged();
        // ListView caches fast-scroll sections; toggling makes it pick up the new letters
        channelList.setFastScrollEnabled(false);
        channelList.setFastScrollEnabled(true);
    }

    // ---------- actions ----------

    private void play(int pos) {
        if (pos < 0 || pos >= shown.size()) return;
        PlaybackQueue.list = shown;
        PlaybackQueue.index = pos;
        PlaybackQueue.sourceUserAgent = source != null ? source.userAgent : null;
        PlaybackQueue.sourceId = source != null ? source.id : null;
        PlaybackQueue.allChannels = all;
        lastQueue = shown;
        startActivity(new Intent(this, PlayerActivity.class));
    }

    private void toggleFavourite(int pos) {
        if (source == null || pos < 0 || pos >= shown.size()) return;
        Channel c = shown.get(pos);
        boolean now = Store.toggleFavourite(this, Store.favKey(source, c));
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

    private void showPlaylists() {
        final List<Source> list = Store.sources(this);
        String[] items = new String[list.size() + 2];
        for (int i = 0; i < list.size(); i++) {
            Source s = list.get(i);
            String mark = source != null && s.id.equals(source.id) ? "● " : "   ";
            items[i] = mark + (s.name.isEmpty() ? "Playlist " + (i + 1) : s.name);
        }
        items[list.size()] = "+ Add playlist";
        items[list.size() + 1] = "⚙ Settings";
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("Playlists")
                .setItems(items, (d, which) -> {
                    if (which == list.size()) {
                        openSourceEditor(null);
                    } else if (which == list.size() + 1) {
                        showSettings();
                    } else {
                        source = list.get(which);
                        Store.setCurrent(this, source.id);
                        load(false, false);
                    }
                });
        if (source != null) {
            b.setNeutralButton("Edit current", (d, w) -> openSourceEditor(source.id));
        }
        b.setNegativeButton("Close", null).show();
    }

    private void showSettings() {
        final boolean afr = Store.matchFrameRate(this);
        final boolean level = Store.levelVolume(this);
        final boolean cc = Store.captionsOn(this);
        String[] items = {
                "Quality: " + QualityCap.NAMES[Store.qualityCap(this)],
                "Buffer: " + BufferMode.NAMES[Store.bufferMode(this)],
                (afr ? "✓ " : "✗ ") + "Match TV refresh rate (smooth motion)",
                (level ? "✓ " : "✗ ") + "Even out volume between channels",
                (cc ? "✓ " : "✗ ") + "Show captions when available"};
        new AlertDialog.Builder(this)
                .setTitle("Settings")
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0: showQualityCaps(); return;
                        case 1: showBufferModes(); return;
                        case 2: Store.setMatchFrameRate(this, !afr); break;
                        case 3: Store.setLevelVolume(this, !level); break;
                        default: Store.setCaptionsOn(this, !cc); break;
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
        source = Store.current(this);
        loadedSourceId = null;
        if (source == null) showEmpty();
        else load(true, false);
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
            h.name.setText(c.name);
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
