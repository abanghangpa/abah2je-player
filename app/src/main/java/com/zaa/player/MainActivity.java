package com.zaa.player;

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
    private static final int REQ_IMPORT = 2;
    private static final long RELOCK_AFTER_MS = 10 * 60 * 1000L;
    private static final String KEY_FAV = Library.KEY_FAV;
    private static final String KEY_ALL = Library.KEY_ALL;
    private static final String KEY_OFF = Library.KEY_OFF;
    private static final String KEY_ON = Library.KEY_ON;
    private static final String KEY_QF = Library.KEY_QF;
    private static final String KEY_RECENT = Library.KEY_RECENT;
    private static final String KEY_AZ = Library.KEY_AZ;
    private static final String L_PREFIX = Library.L_PREFIX;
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
    // phone held upright: one column, groups in a slide-out panel
    private TextView groupButton;
    private View scrim;
    private android.widget.FrameLayout sideSlot, drawerSlot;
    private boolean compact;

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
    private boolean azExpanded;
    private boolean firstLoadDone;
    private boolean resumeLastPending;
    // PIN lock: locked groups stay out of everything until the PIN is entered (relocks after 10 min away)
    private static boolean unlocked;
    private static long pausedAt;
    private java.net.ServerSocket setupReceiver;
    private AlertDialog receiveDialog;
    // typing digits in the channel list jumps to that channel number
    private final StringBuilder numberTyped = new StringBuilder();
    private final Runnable commitNumber = this::goToTypedNumber;
    private List<String> recentSnapshot = new ArrayList<>();

    // ----- per-channel state -----
    private Set<String> favs;
    private int favCount;
    private Map<String, Integer> measured = new HashMap<>();
    private int statusVersion = -2;
    // offline re-checks run in two lanes side by side: live events, and everything else
    private static final int MAX_EVENT_PROBES_PER_ROUND = 100;
    private final ExecutorService eventLane = Executors.newFixedThreadPool(2);
    private final ExecutorService normalLane = Executors.newFixedThreadPool(4);
    private final java.util.concurrent.atomic.AtomicBoolean eventLaneBusy = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean normalLaneBusy = new java.util.concurrent.atomic.AtomicBoolean();

    // ----- background sweep: checks every channel once, keeps "online" results -----
    private static final int SWEEP_WORKERS = 6;
    private static final long SWEEP_MIN_MS_PER_CHECK = 600;   // 6 workers -> at most 10 checks/second
    private final ExecutorService sweepExec = Executors.newFixedThreadPool(SWEEP_WORKERS + 1);
    private final java.util.concurrent.atomic.AtomicBoolean sweeping = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.LinkedBlockingDeque<Channel> sweepQueue = new java.util.concurrent.LinkedBlockingDeque<>();
    private final java.util.concurrent.LinkedBlockingDeque<Channel> sweepPriority = new java.util.concurrent.LinkedBlockingDeque<>();
    /**
     * Links the sweep already checked while the app is open ("key|link hash"). Channels with the same name in
     * one playlist share a status entry, so without this two working links would keep overwriting each
     * other's result and the sweep would re-check them, and rebuild the list, every few seconds forever.
     */
    private final Set<String> sweptLinks =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    private final java.util.concurrent.atomic.AtomicInteger sweepRoundStart = new java.util.concurrent.atomic.AtomicInteger();

    private static String sweptKey(Channel c) {
        return c.key + "|" + c.url.hashCode();
    }

    /** Still needs its first check, and wasn't already checked since the app opened. */
    private boolean wantsSweep(StatusStore st, Channel c) {
        return st.needsSweep(c) && !sweptLinks.contains(sweptKey(c));
    }
    private final java.util.concurrent.atomic.AtomicInteger sweptNow = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger sweepWorkersLeft = new java.util.concurrent.atomic.AtomicInteger();
    private long lastSweepRebuild;
    private final java.util.concurrent.atomic.AtomicInteger sweepGen = new java.util.concurrent.atomic.AtomicInteger();
    private boolean sortAz;
    private android.widget.ImageButton sortButton;
    // redesign: bars, chips, Continue watching, header
    private android.widget.LinearLayout rail, bottomNav, chipRow, continueRow;
    private View chipScroll, continueBox, headerLogo, clock;
    private TextView screenChip;
    private TextView playLink;
    private View playLinkRow;
    private final Map<String, View[]> navItems = new LinkedHashMap<>();
    /** Channel numbers that don't change with sorting: the playlist's own number, else its position there. */
    private Map<Channel, Integer> chNumber = new java.util.IdentityHashMap<>();
    private final ExecutorService frameExec = Executors.newSingleThreadExecutor();
    private final Runnable refreshContinue = () -> rebuildContinue();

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
        groupButton = findViewById(R.id.groupButton);
        scrim = findViewById(R.id.scrim);
        sideSlot = findViewById(R.id.sideSlot);
        drawerSlot = findViewById(R.id.drawerSlot);
        groupButton.setOnClickListener(v -> openDrawer());
        scrim.setOnClickListener(v -> closeDrawer());
        rail = findViewById(R.id.rail);
        bottomNav = findViewById(R.id.bottomNav);
        chipScroll = findViewById(R.id.chipScroll);
        chipRow = findViewById(R.id.chipRow);
        continueBox = findViewById(R.id.continueBox);
        continueRow = findViewById(R.id.continueRow);
        headerLogo = findViewById(R.id.headerLogo);
        clock = findViewById(R.id.clock);
        screenChip = findViewById(R.id.screenChip);
        playLink = findViewById(R.id.playLink);
        playLinkRow = findViewById(R.id.playLinkRow);
        playLink.setOnClickListener(v -> {
            String t = search.getText().toString().trim();
            if (isPlaylistPaste(t)) addPastedPlaylist(t);
            else playPastedLink(t);
        });
        findViewById(R.id.saveLink).setOnClickListener(v -> saveLinkDialog(search.getText().toString().trim()));
        search.setOnEditorActionListener((v, actionId, ev) -> {
            String t = search.getText().toString().trim();
            if (!looksLikeLink(t)) return false;
            if (isPlaylistPaste(t)) addPastedPlaylist(t);
            else playPastedLink(t);
            return true;
        });
        buildBars();
        applyLayoutMode();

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
            if (isLockedRow(key)) {
                askPin(() -> {
                    selectedKey = key;
                    rebuildGroups();
                });
                return;
            }
            if (isFolder(key)) {
                toggleFolder(key);
            } else {
                selectGroup(pos);
                closeDrawer();
                channelList.requestFocus();
            }
        });
        groupList.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (groupList.hasFocus() && pos < groupKeys.size()
                        && !groupKeys.get(pos).equals(selectedKey) && !isLockedRow(groupKeys.get(pos))) {
                    selectGroup(pos);
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> p) {}
        });
        // swipe a playlist or GitHub list left/right to delete it (other groups: hide)
        SwipeRows.attach(groupList, pos -> pos >= 0 && pos < groupKeys.size() && isUserRow(groupKeys.get(pos)),
                pos -> {
                    if (pos < groupKeys.size()) swipeChoice(groupKeys.get(pos));
                });
        groupList.setOnItemLongClickListener((p, v, pos, id) -> {
            if (pos >= 0 && pos < groupKeys.size()) showRowMenu(groupKeys.get(pos));
            return true;
        });
        channelList.setOnItemClickListener((p, v, pos, id) -> play(pos));
        channelList.setOnItemLongClickListener((p, v, pos, id) -> {
            toggleFavourite(pos);
            return true;
        });
        // swipe a channel left/right: hide it, or delete a link you saved yourself
        SwipeRows.attach(channelList, pos -> pos >= 0 && pos < shown.size(), pos -> {
            if (pos < shown.size()) channelSwipe(shown.get(pos));
        });

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                // wait until typing pauses, then search in the background
                handler.removeCallbacks(runFilter);
                handler.postDelayed(runFilter, SEARCH_DELAY_MS);
                updateContinueVisibility();
                updatePlayLink();
            }
        });

        findViewById(R.id.refresh).setOnClickListener(v -> askRefreshSelected());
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
        final android.content.Context appCtx = getApplicationContext();
        modelExec.execute(() -> Store.cleanupOrphans(appCtx)); // tidy leftovers from older versions
        modelExec.execute(() -> FrameStore.prune(appCtx, Store.recent(appCtx)));
        if (Store.mergeYouTubeSources(this)) AppLog.i("playlist", "YouTube links gathered into one YouTube playlist");
        setSources(Store.sources(this));
        if (sources.isEmpty()) {
            showEmpty();
            if (savedInstanceState == null) openSourceEditor(null);
        } else {
            loadSources(sources, false, false);
        }
        // once a day: is there a newer abah2jer? (a few seconds in, so the list shows first)
        if (savedInstanceState == null) {
            getWindow().getDecorView().postDelayed(() -> {
                if (!isFinishing()) Updater.checkDaily(this);
            }, 4000);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (unlocked && pausedAt > 0 && System.currentTimeMillis() - pausedAt > RELOCK_AFTER_MS) {
            unlocked = false; // away for a while: lock again
            if (!channelsBySource.isEmpty()) rebuildGroups();
        }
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
        updateScreenChip();
        if (LinkSaver.takeChanged()) reloadEverything(); // a link was saved from the player
        // the player saves a still as it closes; pick it up once it's written
        handler.removeCallbacks(refreshContinue);
        handler.postDelayed(refreshContinue, 700);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(periodicCheck);
        stopSweep(); // never competes with the player for bandwidth
        pausedAt = System.currentTimeMillis();
        final android.content.Context app = getApplicationContext();
        modelExec.execute(() -> StatusStore.get(app).save());
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        exec.shutdownNow();
        modelExec.shutdownNow();
        sweepExec.shutdownNow();
        stopReceiver();
        filterExec.shutdownNow();
        frameExec.shutdownNow();
        probeExec.shutdownNow();
        eventLane.shutdownNow();
        normalLane.shutdownNow();
    }

    private void setSources(List<Source> list) {
        sources = list;
        sourcesById.clear();
        for (Source s : list) sourcesById.put(s.id, s);
    }

    // =====================================================================================
    // Phone (upright) vs TV / landscape layout
    // =====================================================================================

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyLayoutMode();
    }

    private void applyLayoutMode() {
        android.content.res.Configuration cfg = getResources().getConfiguration();
        boolean tv = getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK);
        compact = !tv && cfg.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
                && cfg.smallestScreenWidthDp < 600;
        android.view.ViewGroup parent = (android.view.ViewGroup) groupList.getParent();
        android.view.ViewGroup target = compact ? drawerSlot : sideSlot;
        if (parent != target) {
            parent.removeView(groupList);
            target.addView(groupList, new android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT));
        }
        sideSlot.setVisibility(compact ? View.GONE : View.VISIBLE);
        groupButton.setVisibility(View.GONE);
        rail.setVisibility(compact ? View.GONE : View.VISIBLE);
        bottomNav.setVisibility(compact ? View.VISIBLE : View.GONE);
        chipScroll.setVisibility(compact ? View.VISIBLE : View.GONE);
        headerLogo.setVisibility(compact ? View.VISIBLE : View.GONE);
        clock.setVisibility(compact ? View.GONE : View.VISIBLE);
        if (lib != null) rebuildContinue();
        channelAdapter.notifyDataSetChanged();
        if (compact) {
            int w = getResources().getDisplayMetrics().widthPixels;
            int max = (int) (340 * getResources().getDisplayMetrics().density);
            drawerSlot.getLayoutParams().width = Math.min(max, (int) (w * 0.85f));
            drawerSlot.requestLayout();
        } else {
            drawerSlot.setVisibility(View.GONE);
            scrim.setVisibility(View.GONE);
        }
        updateGroupButton();
    }

    // =====================================================================================
    // Redesign: bottom bar (phone), icon rail (TV), section chips, Continue watching, header
    // =====================================================================================

    private static final String[] CHIP_KEYS = {KEY_FAV, KEY_RECENT, KEY_ALL, KEY_ON, KEY_OFF, KEY_AZ, KEY_QF};
    private static final String[] CHIP_LABELS = {"Favourites", "Recent", "All", "Online", "Offline", "A–Z", "Quality"};
    private static final int[] TILE_COLORS = {0xFFE4572E, 0xFF3DA9FC, 0xFFFFC94D, 0xFF4ADE80,
            0xFFF472B6, 0xFFA78BFA, 0xFFFB923C, 0xFF2DD4BF};

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private android.graphics.drawable.GradientDrawable rounded(int color, float radiusDp) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private android.graphics.drawable.GradientDrawable dot(int color) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        g.setColor(color);
        return g;
    }

    private static int tierColor(String tier) {
        if (Quality.UHD.equals(tier)) return 0xFF7B4FD6;
        if (Quality.FHD.equals(tier)) return 0xFF2E7D4F;
        if (Quality.HD.equals(tier)) return 0xFF2D6FA3;
        return 0xFF3A424D;
    }

    private static int tileColorFor(String name) {
        int h = name == null ? 0 : name.hashCode();
        return TILE_COLORS[Math.abs(h % TILE_COLORS.length)];
    }

    private static String initialOf(String name) {
        if (name == null) return "?";
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (Character.isLetterOrDigit(ch)) return String.valueOf(Character.toUpperCase(ch));
        }
        return "?";
    }

    /** Coloured letter tile shown when a channel has no logo (and behind logos that are loading). */
    private void bindTile(TextView tile, String name) {
        tile.setText(initialOf(name));
        tile.setTextColor(tileColorFor(name));
        tile.setBackground(rounded(0xFF151A21, 11));
    }

    /** Phone: a star you can tap. TV: shown only for favourites (MENU / long-press toggles it). */
    private void bindStar(ImageView star, final Channel c, final int pos) {
        boolean fav = isFav(c);
        if (compact) {
            star.setVisibility(View.VISIBLE);
            star.setImageResource(fav ? R.drawable.ic_star_filled : R.drawable.ic_star);
            star.setColorFilter(fav ? getResources().getColor(R.color.star) : 0xFF5B6573);
            star.setContentDescription(fav ? "Remove from favourites" : "Add to favourites");
            star.setOnClickListener(v -> toggleFavourite(pos));
            star.setClickable(true);
        } else {
            star.setOnClickListener(null);
            star.setClickable(false);
            star.setVisibility(fav ? View.VISIBLE : View.GONE);
            star.setImageResource(R.drawable.ic_star_filled);
            star.setColorFilter(getResources().getColor(R.color.star));
        }
    }

    private void buildBars() {
        // phone: bottom bar
        bottomNav.removeAllViews();
        addNavItem("home", R.drawable.ic_home, "Home", () -> selectKey(KEY_ALL));
        addNavItem("fav", R.drawable.ic_star, "Favourites", () -> selectKey(KEY_FAV));
        addNavItem("groups", R.drawable.ic_playlists, "Playlists", this::openDrawer);
        addNavItem("settings", R.drawable.ic_settings, "Settings", this::showSettings);

        // TV / landscape: icon rail
        rail.removeAllViews();
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_launcher_foreground);
        logo.setScaleType(ImageView.ScaleType.CENTER_CROP);
        logo.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(dp(56), dp(56));
        lp.bottomMargin = dp(16);
        rail.addView(logo, lp);
        addRailItem("r_home", R.drawable.ic_home, "Home", () -> selectKey(KEY_ALL));
        addRailItem("r_search", R.drawable.ic_search, "Search", () -> {
            search.requestFocus();
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(search, 0);
        });
        addRailItem("r_fav", R.drawable.ic_star, "Favourites", () -> selectKey(KEY_FAV));
        addRailItem("r_playlists", R.drawable.ic_playlists, "Playlists", this::showPlaylists);
        View spacer = new View(this);
        rail.addView(spacer, new android.widget.LinearLayout.LayoutParams(1, 0, 1f));
        addRailItem("r_settings", R.drawable.ic_settings, "Settings", this::showSettings);
    }

    private void addNavItem(String id, int icon, String label, final Runnable action) {
        android.widget.LinearLayout item = new android.widget.LinearLayout(this);
        item.setOrientation(android.widget.LinearLayout.VERTICAL);
        item.setGravity(android.view.Gravity.CENTER);
        item.setBackgroundResource(R.drawable.rail_button_bg);
        item.setFocusable(true);
        item.setClickable(true);
        item.setContentDescription(label);
        ImageView iv = new ImageView(this);
        iv.setImageResource(icon);
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(11);
        tv.setTypeface(null, android.graphics.Typeface.BOLD);
        tv.setPadding(0, dp(3), 0, 0);
        tv.setGravity(android.view.Gravity.CENTER);
        tv.setSingleLine(true);
        // icon and label both centred in the item (the label used to start at the item's left edge)
        android.widget.LinearLayout.LayoutParams ilp = new android.widget.LinearLayout.LayoutParams(dp(24), dp(24));
        ilp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
        android.widget.LinearLayout.LayoutParams tlp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
        item.addView(iv, ilp);
        item.addView(tv, tlp);
        item.setOnClickListener(v -> action.run());
        bottomNav.addView(item, new android.widget.LinearLayout.LayoutParams(0,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        navItems.put(id, new View[]{iv, tv, item});
    }

    private void addRailItem(String id, int icon, String label, final Runnable action) {
        android.widget.ImageButton b = new android.widget.ImageButton(this);
        b.setImageResource(icon);
        b.setScaleType(ImageView.ScaleType.CENTER);
        b.setBackgroundResource(R.drawable.rail_button_bg);
        b.setContentDescription(label);
        b.setFocusable(true);
        b.setOnClickListener(v -> action.run());
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(dp(52), dp(52));
        lp.bottomMargin = dp(10);
        rail.addView(b, lp);
        navItems.put(id, new View[]{b, null, b});
    }

    /** Highlights Home or Favourites in the bars. */
    private void updateNavState() {
        if (navItems.isEmpty()) return;
        boolean fav = KEY_FAV.equals(selectedKey);
        int on = getResources().getColor(R.color.accent);
        int off = 0xFF8A94A3;
        for (Map.Entry<String, View[]> e : navItems.entrySet()) {
            String id = e.getKey();
            boolean active = ("home".equals(id) || "r_home".equals(id)) ? !fav
                    : ("fav".equals(id) || "r_fav".equals(id)) && fav;
            View[] v = e.getValue();
            ((ImageView) v[0]).setColorFilter(active ? on : (id.startsWith("r_") ? 0xFFB4BDC9 : off));
            if (v[1] != null) ((TextView) v[1]).setTextColor(active ? on : off);
            if (id.startsWith("r_")) v[2].setActivated(active);
        }
    }

    /** Selects a section by key (chips, bars). */
    private void selectKey(String key) {
        closeDrawer();
        int pos = groupKeys.indexOf(key);
        if (pos >= 0) {
            selectGroup(pos);
        } else {
            selectedKey = key;
            updateGroupButton();
            requestFilter(false);
        }
        channelList.setSelection(0);
    }

    private void refreshChips() {
        if (chipRow == null || !compact) return;
        chipRow.removeAllViews();
        for (int i = 0; i < CHIP_KEYS.length; i++) {
            final String key = CHIP_KEYS[i];
            if (!KEY_ALL.equals(key) && !KEY_FAV.equals(key) && !groupKeys.contains(key)) continue;
            TextView chip = new TextView(this);
            chip.setText(CHIP_LABELS[i]);
            chip.setTextSize(14);
            chip.setTypeface(null, android.graphics.Typeface.BOLD);
            chip.setBackgroundResource(R.drawable.chip_bg);
            chip.setPadding(dp(16), dp(9), dp(16), dp(9));
            chip.setFocusable(true);
            chip.setClickable(true);
            boolean active = key.equals(selectedKey)
                    || (KEY_AZ.equals(key) && selectedKey.startsWith(L_PREFIX))
                    || (KEY_QF.equals(key) && selectedKey.startsWith(Q_PREFIX));
            chip.setActivated(active);
            chip.setTextColor(active ? getResources().getColor(R.color.on_accent) : 0xFFE6EAF0);
            chip.setOnClickListener(v -> selectKey(key));
            android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(8);
            chipRow.addView(chip, lp);
        }
    }

    /** Phone: "abah2jer" with a yellow 2. TV: the open section and how many channels it has. */
    private void updateHeader() {
        if (compact) {
            android.text.SpannableString brand = new android.text.SpannableString("abah2jer");
            brand.setSpan(new android.text.style.ForegroundColorSpan(getResources().getColor(R.color.star)), 4, 5, 0);
            sourceTitle.setText(brand);
            sourceTitle.setTextSize(22);
        } else {
            String label = groupLabel(selectedKey).trim();
            if (label.startsWith("▸ ") || label.startsWith("▾ ")) label = label.substring(2);
            String count = String.format(Locale.US, "  %,d channels", groupCount(selectedKey));
            android.text.SpannableString t = new android.text.SpannableString(label + count);
            t.setSpan(new android.text.style.ForegroundColorSpan(0xFF8A94A3), label.length(), t.length(), 0);
            t.setSpan(new android.text.style.RelativeSizeSpan(0.62f), label.length(), t.length(), 0);
            t.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.NORMAL), label.length(), t.length(), 0);
            sourceTitle.setText(t);
            sourceTitle.setTextSize(26);
        }
        updateScreenChip();
    }

    private void updateScreenChip() {
        if (screenChip == null) return;
        if (!ScreenTime.enabled(this)) {
            screenChip.setVisibility(View.GONE);
            return;
        }
        long left = ScreenTime.remainingMs(this);
        String text = left == Long.MAX_VALUE ? "No limit today"
                : left <= 0 ? "Screen time is up"
                : ScreenTime.formatMs(left) + " left";
        screenChip.setText(compact ? text : "Screen time: " + text);
        screenChip.setVisibility(View.VISIBLE);
    }

    private void updateContinueVisibility() {
        if (continueBox == null || lib == null) return;
        boolean show = !lib.recentList.isEmpty() && search.getText().length() == 0
                && !KEY_RECENT.equals(selectedKey) && continueRow.getChildCount() > 0;
        continueBox.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    /** "Continue watching": the last channels you watched, as big tiles. */
    private void rebuildContinue() {
        continueRow.removeAllViews();
        final List<Channel> recent = new ArrayList<>(lib.recentList);
        int n = Math.min(12, recent.size());
        int w = dp(compact ? 140 : 168), h = dp(compact ? 80 : 94);
        for (int i = 0; i < n; i++) {
            final int idx = i;
            Channel c = recent.get(i);
            android.widget.LinearLayout card = new android.widget.LinearLayout(this);
            card.setOrientation(android.widget.LinearLayout.VERTICAL);
            card.setBackgroundResource(R.drawable.card_bg);
            card.setPadding(dp(3), dp(3), dp(3), dp(3));
            card.setFocusable(true);
            card.setClickable(true);
            card.setContentDescription("Continue watching " + c.name);
            android.widget.FrameLayout art = new android.widget.FrameLayout(this);
            art.setBackground(rounded(0xFF151A21, 12));
            TextView letter = new TextView(this);
            letter.setText(initialOf(c.name));
            letter.setTextSize(30);
            letter.setTypeface(null, android.graphics.Typeface.BOLD);
            letter.setTextColor(tileColorFor(c.name));
            letter.setGravity(android.view.Gravity.CENTER);
            art.addView(letter, new android.widget.FrameLayout.LayoutParams(-1, -1));
            LogoView iv = new LogoView(this);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setPadding(dp(16), dp(12), dp(16), dp(12));
            art.addView(iv, new android.widget.FrameLayout.LayoutParams(-1, -1));
            iv.setFallback(letter);
            LogoLoader.load(c.logo, iv);
            // a still saved when you last left this channel covers the logo, with how old it is
            final java.io.File frame = FrameStore.frameFor(this, c.key);
            if (frame != null) {
                final ImageView still = new ImageView(this);
                still.setScaleType(ImageView.ScaleType.CENTER_CROP);
                still.setClipToOutline(true);
                still.setOutlineProvider(new android.view.ViewOutlineProvider() {
                    @Override
                    public void getOutline(View v, android.graphics.Outline o) {
                        o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(12));
                    }
                });
                art.addView(still, new android.widget.FrameLayout.LayoutParams(-1, -1));
                TextView age = new TextView(this);
                age.setText(FrameStore.ageLabel(System.currentTimeMillis() - frame.lastModified()));
                age.setTextSize(10);
                age.setTypeface(null, android.graphics.Typeface.BOLD);
                age.setTextColor(0xFFFFFFFF);
                age.setBackground(rounded(0xCC0E1116, 5));
                age.setPadding(dp(6), dp(2), dp(6), dp(2));
                android.widget.FrameLayout.LayoutParams alp = new android.widget.FrameLayout.LayoutParams(-2, -2,
                        android.view.Gravity.TOP | android.view.Gravity.END);
                alp.setMargins(0, dp(6), dp(6), 0);
                art.addView(age, alp);
                frameExec.execute(() -> {
                    final android.graphics.Bitmap bmp = FrameStore.load(frame);
                    if (bmp != null) handler.post(() -> still.setImageBitmap(bmp));
                });
            }
            String tier = lib.tierOf.get(c);
            if (tier != null) {
                TextView badge = new TextView(this);
                badge.setText(Quality.badge(tier));
                badge.setTextSize(10);
                badge.setTypeface(null, android.graphics.Typeface.BOLD);
                badge.setTextColor(0xFFFFFFFF);
                badge.setBackground(rounded(0xFF0E1116, 5));
                badge.setPadding(dp(6), dp(2), dp(6), dp(2));
                android.widget.FrameLayout.LayoutParams blp = new android.widget.FrameLayout.LayoutParams(-2, -2,
                        android.view.Gravity.BOTTOM | android.view.Gravity.START);
                blp.setMargins(dp(8), 0, 0, dp(8));
                art.addView(badge, blp);
            }
            card.addView(art, new android.widget.LinearLayout.LayoutParams(w, h));
            TextView name = new TextView(this);
            name.setText(c.name);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            name.setTextColor(0xFFFFFFFF);
            name.setTextSize(14);
            name.setTypeface(null, android.graphics.Typeface.BOLD);
            name.setPadding(dp(2), dp(6), dp(2), 0);
            card.addView(name, new android.widget.LinearLayout.LayoutParams(w, -2));
            card.setOnClickListener(v -> openChannel(recent, idx));
            card.setOnLongClickListener(v -> {
                continueMenu(c);
                return true;
            });
            android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(-2, -2);
            lp.rightMargin = dp(10);
            continueRow.addView(card, lp);
        }
        updateContinueVisibility();
    }

    /** Long-press a Continue watching tile: favourite it, or take it (or everything) off the row. */
    private void continueMenu(final Channel c) {
        if (c.key == null) return;
        final boolean fav = favs.contains(c.key);
        String[] items = {fav ? "☆ Remove from favourites" : "★ Add to favourites",
                "✕ Remove from Continue watching", "Clear Continue watching"};
        new AlertDialog.Builder(this)
                .setTitle(c.name)
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        toggleFavouriteChannel(c);
                    } else if (which == 1) {
                        Store.removeRecent(this, c.key);
                        rebuildGroups();
                        Toast.makeText(this, "Removed from Continue watching: " + c.name, Toast.LENGTH_SHORT).show();
                    } else {
                        new AlertDialog.Builder(this)
                                .setMessage("Clear every channel from Continue watching?")
                                .setPositiveButton("Clear", (d2, w2) -> {
                                    Store.clearRecent(this);
                                    rebuildGroups();
                                })
                                .setNegativeButton("Cancel", null)
                                .show();
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void rebuildNumbers() {
        Map<Channel, Integer> m = new java.util.IdentityHashMap<>();
        for (Source s : sources) {
            List<Channel> l = channelsBySource.get(s.id);
            if (l == null) continue;
            for (int i = 0; i < l.size(); i++) {
                Channel c = l.get(i);
                m.put(c, c.chno > 0 ? c.chno : i + 1);
            }
        }
        chNumber = m;
    }

    private int numberOf(Channel c, int fallbackPos) {
        Integer n = chNumber.get(c);
        return n != null ? n : fallbackPos + 1;
    }

    // ---------- paste a link into search to play it ----------

    /** A web/stream address or a YouTube link (with or without http://). */
    static boolean looksLikeLink(String text) {
        String t = text == null ? "" : text.trim();
        if (t.isEmpty() || t.contains(" ")) return false;
        String l = t.toLowerCase(Locale.ROOT);
        return l.startsWith("http://") || l.startsWith("https://") || l.startsWith("rtmp://") || l.startsWith("rtsp://")
                || l.startsWith("udp://") || l.startsWith("youtu.be/") || l.startsWith("youtube.com/")
                || l.startsWith("www.youtube.com/") || l.startsWith("m.youtube.com/");
    }

    private void updatePlayLink() {
        if (playLink == null) return;
        String t = search.getText().toString().trim();
        if (!looksLikeLink(t)) {
            playLinkRow.setVisibility(View.GONE);
            return;
        }
        boolean list = isPlaylistPaste(t);
        playLink.setText(list ? (RepoLists.isRepoPage(withScheme(t)) ? "＋  Add this GitHub repo as a playlist"
                : WebFolders.isFolderLink(withScheme(t)) ? "＋  Find playlists on this site"
                : "＋  Add this as a playlist")
                : YouTube.isYouTube(withScheme(t)) ? "▶  Play this YouTube link" : "▶  Play this link");
        findViewById(R.id.saveLink).setVisibility(list ? View.GONE : View.VISIBLE);
        playLink.setActivated(true);
        playLink.setTextColor(getResources().getColor(R.color.on_accent));
        playLinkRow.setVisibility(View.VISIBLE);
    }

    /** Saves a pasted link to a playlist (YouTube folder or Saved links), optionally as a favourite. */
    private void saveLinkDialog(String text) {
        if (!looksLikeLink(text)) return;
        final String link = withScheme(text);
        final boolean yt = YouTube.isYouTube(link.split("\\|")[0]);
        final EditText nameBox = new EditText(this);
        String host = "Link";
        try {
            String h = android.net.Uri.parse(link.split("\\|")[0]).getHost();
            if (h != null && !h.isEmpty()) host = h;
        } catch (Exception ignored) {
        }
        nameBox.setText(host);
        nameBox.setSelectAllOnFocus(true);
        nameBox.setSingleLine(true);
        nameBox.setHint("Name for this channel");
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("Save this link")
                .setMessage(yt ? "It goes into your YouTube playlist, named after its channel."
                        : "It goes into your Saved links playlist.")
                .setPositiveButton("Save", (d, w) -> doSaveLink(link, yt ? null : nameBox.getText().toString(), false))
                .setNeutralButton("Save + ★ Favourite",
                        (d, w) -> doSaveLink(link, yt ? null : nameBox.getText().toString(), true))
                .setNegativeButton("Cancel", null);
        if (!yt) {
            android.widget.FrameLayout box = new android.widget.FrameLayout(this);
            box.setPadding(dp(20), dp(8), dp(20), 0);
            box.addView(nameBox);
            b.setView(box);
        }
        b.show();
    }

    private void doSaveLink(String link, String name, boolean favourite) {
        String where = LinkSaver.save(this, link, name, favourite);
        LinkSaver.takeChanged(); // reloading here and now
        search.setText("");
        hideKeyboard();
        Toast.makeText(this, "Saved to " + where + (favourite ? " and favourites" : ""), Toast.LENGTH_SHORT).show();
        reloadEverything();
    }

    /** A link saved "with favourite" gets its star once its playlist has loaded and the row has its name. */
    private void applyPendingFavourite() {
        String url = Store.pendingFavourite(this);
        if (url == null) return;
        for (Channel c : lib.all) {
            if (c.key != null && url.equals(c.url)) {
                if (!favs.contains(c.key)) {
                    Store.toggleFavourite(this, c.key);
                    favs = Store.favourites(this);
                    favCount++;
                }
                Store.setPendingFavourite(this, null);
                AppLog.i("link", "favourite added: " + c.name);
                return;
            }
        }
    }

    /** A GitHub repo page or a playlist file: added as a playlist, not played as a stream. */
    private static boolean isPlaylistPaste(String t) {
        String u = withScheme(t);
        return !YouTube.isYouTube(u) && (RepoLists.isRepoPage(u) || RepoLists.isPlaylistLink(u)
                || WebFolders.isFolderLink(u));
    }

    private void addPastedPlaylist(String t) {
        hideKeyboard();
        Intent i = new Intent(this, SourceActivity.class);
        i.putExtra(SourceActivity.EXTRA_LINK, withScheme(t));
        search.setText("");
        startActivityForResult(i, REQ_SOURCE);
    }

    private static String withScheme(String t) {
        String l = t.toLowerCase(Locale.ROOT);
        return l.contains("://") ? t : "https://" + t;
    }

    /** Plays a pasted address once, without adding a playlist. "url|User-Agent=…" headers work too. */
    private void playPastedLink(String text) {
        String t = withScheme(text.trim());
        String name = "Link";
        if (YouTube.isYouTube(t)) {
            name = "YouTube";
        } else {
            try {
                String host = android.net.Uri.parse(t.split("\\|")[0]).getHost();
                if (host != null && !host.isEmpty()) name = host;
            } catch (Exception ignored) {
            }
        }
        List<Channel> one;
        try {
            one = M3uParser.parse(new java.io.StringReader("#EXTM3U\n#EXTINF:-1 group-title=\"Link\"," + name + "\n" + t + "\n"));
        } catch (Exception e) {
            one = new ArrayList<>();
        }
        if (one.isEmpty()) {
            Toast.makeText(this, "That doesn't look like a playable link", Toast.LENGTH_SHORT).show();
            return;
        }
        AppLog.i("link", "playing a pasted link: " + AppLog.safe(t));
        hideKeyboard();
        openChannel(new ArrayList<>(one), 0);
    }

    private void hideKeyboard() {
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(search.getWindowToken(), 0);
    }

    private void openDrawer() {
        if (!compact) return;
        scrim.setVisibility(View.VISIBLE);
        drawerSlot.setVisibility(View.VISIBLE);
        drawerSlot.setTranslationX(-drawerSlot.getLayoutParams().width);
        drawerSlot.animate().translationX(0).setDuration(180).start();
        int pos = groupKeys.indexOf(selectedKey);
        if (pos >= 0) groupList.setSelection(Math.max(0, pos - 2));
        groupList.requestFocus();
    }

    private void closeDrawer() {
        if (!compact || drawerSlot.getVisibility() != View.VISIBLE) return;
        scrim.setVisibility(View.GONE);
        drawerSlot.animate().translationX(-drawerSlot.getWidth()).setDuration(150)
                .withEndAction(() -> drawerSlot.setVisibility(View.GONE)).start();
    }

    @Override
    public void onBackPressed() {
        if (compact && drawerSlot.getVisibility() == View.VISIBLE) {
            closeDrawer();
            return;
        }
        super.onBackPressed();
    }

    /** "☰  Malaysia · News  (12)  ▾" */
    private void updateGroupButton() {
        if (groupButton == null) return;
        updateHeader();
        refreshChips();
        updateNavState();
        updateContinueVisibility();
    }

    /** In mixed views, show which playlist/group a channel comes from. */
    private boolean showSubtitles() {
        return search.getText().length() > 0 || KEY_ALL.equals(selectedKey) || KEY_FAV.equals(selectedKey)
                || KEY_RECENT.equals(selectedKey) || KEY_OFF.equals(selectedKey) || KEY_ON.equals(selectedKey)
                || KEY_QF.equals(selectedKey)
                || KEY_AZ.equals(selectedKey) || selectedKey.startsWith(Q_PREFIX) || selectedKey.startsWith(L_PREFIX)
                || selectedKey.startsWith(P_PREFIX) || selectedKey.startsWith(F_PREFIX);
    }

    private String subtitleOf(Channel c) {
        String g = c.group == null ? "" : c.group;
        if (sources.size() > 1) {
            Source s = sourcesById.get(lib.sourceIdOf.get(c));
            if (s != null && s.name != null && !s.name.isEmpty()) return g.isEmpty() ? s.name : s.name + " · " + g;
        }
        return g;
    }

    // =====================================================================================
    // Loading playlists
    // =====================================================================================

    private void showEmpty() {
        channelsBySource.clear();
        rebuildGroups();
        status.setText("No playlist yet. Open Settings → Playlists to add your M3U link, Xtream login or GitHub repo.");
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
            final String verb = background ? "Updating " : refresh || !hadCache ? "Downloading " : "Loading ";
            final boolean showPartial = !hadCache && !background && !channelsBySource.containsKey(s.id);
            final long[] lastShown = {0};
            final ChannelLoader.Listener listener = new ChannelLoader.Listener() {
                @Override
                public void progress(String text) {
                    long now = System.currentTimeMillis();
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
                long t0 = System.currentTimeMillis();
                try {
                    list = ChannelLoader.load(getApplicationContext(), s, refresh, listener);
                    AppLog.i("playlist", nameOf(s) + ": " + list.size() + " channels "
                            + (refresh || !hadCache ? "downloaded" : "from saved copy") + " in "
                            + (System.currentTimeMillis() - t0) + " ms");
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
                        channelsBySource.put(s.id, result);
                    } else {
                        String msg = error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
                        loadErrors.put(s.id, msg);
                        if (!background && !channelsBySource.containsKey(s.id)) {
                            channelsBySource.put(s.id, new ArrayList<>());
                        }
                    }
                    if (notice != null) {
                        Toast.makeText(MainActivity.this, nameOf(s) + ": " + notice, Toast.LENGTH_LONG).show();
                    } else if (result != null && !hadCache && !background && result.size() <= HUGE_PLAYLIST) {
                        Toast.makeText(MainActivity.this, String.format(Locale.US, "%s added: %,d channels",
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

    private void reloadEverything() {
        final android.content.Context app = getApplicationContext();
        modelExec.execute(() -> Store.cleanupOrphans(app)); // e.g. a deleted playlist's hidden entry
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

    /** Big playlists cost real data to download: on mobile data, ask first. */
    private void askRefreshSelected() {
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
        new AlertDialog.Builder(this)
                .setTitle("Refresh on mobile data?")
                .setMessage(String.format(Locale.US, "This is a large playlist (about %,d MB). Lists that haven't "
                        + "changed are skipped, but the first refresh can still use a lot of data.", Math.max(1, kb / 1024)))
                .setPositiveButton("Refresh", (d, w) -> refreshSelected())
                .setNegativeButton("Wait for Wi-Fi", null)
                .show();
    }

    private static final int BIG_PLAYLIST = 20000;
    private static final int HUGE_PLAYLIST = 50000;

    /** Once, after adding a very large playlist: what it means for slower devices, and what to do. */
    private void adviseHugePlaylist(Source s, int count) {
        android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
        boolean lowRam = am != null && am.isLowRamDevice();
        long maxMb = Runtime.getRuntime().maxMemory() / (1024 * 1024);
        AppLog.i("playlist", String.format(Locale.US, "%s: %,d channels added; app memory limit %d MB%s",
                nameOf(s), count, maxMb, lowRam ? " (low-memory device)" : ""));
        new AlertDialog.Builder(this)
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

    private boolean isBig(Source s) {
        List<Channel> l = channelsBySource.get(s.id);
        return l != null && l.size() > BIG_PLAYLIST;
    }

    private boolean isMeteredNetwork() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    getSystemService(CONNECTIVITY_SERVICE);
            return cm != null && cm.isActiveNetworkMetered();
        } catch (Exception e) {
            return false;
        }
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
        } else if (lib.endedCount > 0 && (lib.checkedCount >= lib.all.size() || !Store.sweepEnabled(this))) {
            b.append(String.format(Locale.US, " · %,d ended live events hidden", lib.endedCount));
        } else if (lib.all.size() > 0 && lib.checkedCount < lib.all.size() && Store.sweepEnabled(this)) {
            int done = Math.min(lib.all.size(), lib.checkedCount + sweptNow.get());
            b.append(String.format(Locale.US, " · %s %,d / %,d links", sweeping.get() ? "checking" : "checked",
                    done, lib.all.size()));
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
        for (Source s : sources) {
            if (s.drmLicenseUrl != null && s.drmLicenseUrl.trim().startsWith("http")) in.licensedSources.add(s.id);
        }
        in.locked = Store.locked(this);
        in.unlocked = unlocked;
        in.recent = Store.recent(this);
        recentSnapshot = new ArrayList<>(in.recent);
        final android.content.Context app = getApplicationContext();
        in.hideDuplicates = Store.hideDuplicates(this);
        in.drmCheck = Store.drmBlock(this); // 🔒 DRM marks follow the "Block DRM-protected channels" switch
        final int token = ++modelToken;
        building = true;
        progress.setVisibility(View.VISIBLE);
        modelExec.execute(() -> {
            StatusStore st = StatusStore.get(app); // loads the status file the first time
            in.offline = st.offline();
            for (Map.Entry<String, StatusStore.Entry> e : st.offlineEntries().entrySet()) {
                StatusStore.Entry v = e.getValue();
                in.offlineInfo.put(e.getKey(), new long[]{v.since, v.time, v.fails, v.wasOnline ? 1 : 0, v.urlHash});
            }
            in.online = st.online();
            in.protectedOnes = st.protectedOnes();
            final int ver = StatusStore.versionIfLoaded();
            long b0 = System.currentTimeMillis();
            final Library built = Library.build(in);
            AppLog.i("library", built.all.size() + " channels ready in " + (System.currentTimeMillis() - b0)
                    + " ms (" + built.offlineList.size() + " offline, " + built.onlineSet.size() + " online, "
                    + built.protectedSet.size() + " DRM, " + built.endedCount + " ended, "
                    + built.hiddenCount + " hidden, " + built.lockedCount + " locked; memory "
                    + (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024 * 1024) + " / "
                    + Runtime.getRuntime().maxMemory() / (1024 * 1024) + " MB)");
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
        if (!lib.onlineList.isEmpty()) groupKeys.add(KEY_ON);
        if (!lib.offlineList.isEmpty()) groupKeys.add(KEY_OFF);
        if (!lib.all.isEmpty()) {
            groupKeys.add(KEY_AZ);
            if (azExpanded) {
                for (String l : Library.LETTERS) if (lib.byLetter.containsKey(l)) groupKeys.add(L_PREFIX + l);
            }
        }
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
        updateGroupButton();
    }

    private String parentKey(String key) {
        if (key.startsWith(Q_PREFIX)) return KEY_QF;
        if (key.startsWith(L_PREFIX)) return KEY_AZ;
        String p = lib.parentOf.get(key);
        if (p != null && p.startsWith(P_PREFIX) && !showPlaylistRows()) return null;
        return p;
    }

    private boolean isFolder(String key) {
        return KEY_QF.equals(key) || KEY_AZ.equals(key) || key.startsWith(F_PREFIX) || key.startsWith(P_PREFIX);
    }

    private int depth(String key) {
        if (key.startsWith(Q_PREFIX) || key.startsWith(L_PREFIX)) return 1;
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
        } else if (KEY_AZ.equals(key)) {
            azExpanded = !azExpanded;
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
        if (KEY_ON.equals(key)) return "✔ Online";
        if (KEY_OFF.equals(key)) return "⚠ Offline";
        if (KEY_QF.equals(key)) return (qualityExpanded ? "▾ " : "▸ ") + "▣ Quality";
        if (KEY_AZ.equals(key)) return (azExpanded ? "▾ " : "▸ ") + "🔤 A–Z";
        if (key.startsWith(L_PREFIX)) return INDENT + key.substring(L_PREFIX.length());
        if (key.startsWith(Q_PREFIX)) return INDENT + key.substring(Q_PREFIX.length());
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < depth(key); i++) b.append(INDENT);
        if (Store.locked(this).contains(key)) b.append(unlocked ? "🔓 " : "🔒 ");
        if (key.startsWith(P_PREFIX)) b.append(key.equals(expandedSource) ? "▾ " : "▸ ").append("📺 ");
        else if (key.startsWith(F_PREFIX)) b.append(key.equals(expandedFolder) ? "▾ " : "▸ ");
        String label = lib.labelOf.get(key);
        return b.append(label != null ? label : "").toString();
    }

    private int groupCount(String key) {
        if (KEY_FAV.equals(key)) return favCount;
        if (KEY_RECENT.equals(key)) return lib.recentList.size();
        if (KEY_ALL.equals(key)) return lib.uniqueAllCount;
        if (KEY_ON.equals(key)) return lib.onlineList.size();
        if (KEY_OFF.equals(key)) return lib.offlineList.size();
        if (KEY_QF.equals(key)) return lib.qualityCount;
        if (KEY_AZ.equals(key) || key.startsWith(L_PREFIX)) return lib.baseListSizeHint(key);
        List<Channel> l = key.startsWith(Q_PREFIX) ? lib.byQuality.get(key.substring(Q_PREFIX.length()))
                : lib.listForKey.get(key);
        return l != null ? l.size() : 0;
    }

    private void selectGroup(int pos) {
        if (pos < 0 || pos >= groupKeys.size()) return;
        selectedKey = groupKeys.get(pos);
        groupList.setItemChecked(pos, true);
        updateGroupButton();
        requestFilter(false);
    }

    // =====================================================================================
    // Offline re-checks: at most 200 per round, favourites first, saved in one go
    // =====================================================================================

    private void checkOffline(boolean force) {
        if (lib.offlineList.isEmpty() || loadingCount > 0) return;
        final boolean first = !offlineCheckedThisLaunch;
        offlineCheckedThisLaunch = true;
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

    private void runRecheckLane(List<Channel> due, final ExecutorService lane,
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
                if (!NetCheck.hasInternet(app)) return; // our internet is down: don't blame channels
                final StatusStore st = StatusStore.get(app);
                final java.util.concurrent.atomic.AtomicInteger backOnline = new java.util.concurrent.atomic.AtomicInteger();
                final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(batch.size());
                for (final Channel c : batch) {
                    final Source s = sourcesById.get(srcIds.get(c));
                    lane.execute(() -> {
                        try {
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
                        + batch.size() + ", back online " + n);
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

    private void startSweep() {
        if (!Store.sweepEnabled(this) || lib.all.isEmpty() || isFinishing()) return;
        if (!sweeping.compareAndSet(false, true)) return;
        final int gen = sweepGen.incrementAndGet(); // older workers notice and stop
        final List<Channel> everything = lib.all;
        final Set<String> favSnapshot = new HashSet<>(favs);
        final Set<String> recentKeys = new HashSet<>(recentSnapshot);
        final android.content.Context app = getApplicationContext();
        sweepQueue.clear();
        sweepExec.execute(() -> {
            StatusStore st = StatusStore.get(app);
            if (!NetCheck.hasInternet(app)) {
                sweeping.set(false);
                return;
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
                if (!wantsSweep(st, c)) continue;
                long start = System.currentTimeMillis();
                Source s = sourcesById.get(lib.sourceIdOf.get(c));
                int r = StreamProbe.check(c.url, StreamHeaders.forChannel(c, s != null ? s.userAgent : null));
                if (r == StreamProbe.PROTECTED && hasLicence(c, s)) r = StreamProbe.ONLINE; // licensed DRM plays
                if (r != StreamProbe.OFFLINE) {
                    fails = 0;
                    st.setResult(c, r); // online, or encrypted (DRM)
                } else {
                    fails++;
                    // a run of failures may mean *our* internet dropped: don't blame the channels
                    if (!NetCheck.hasNetwork(app) || (fails % 10 == 0 && !NetCheck.hasInternet(app))) {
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
                long rest = SWEEP_MIN_MS_PER_CHECK - (System.currentTimeMillis() - start);
                if (rest > 0) Thread.sleep(rest);
            }
        } catch (InterruptedException ignored) {
        } finally {
            if (gen == sweepGen.get() && sweepWorkersLeft.decrementAndGet() == 0) {
                sweeping.set(false);
                int thisRound = sweptNow.get() - sweepRoundStart.get();
                AppLog.i("sweep", "round finished: " + thisRound + " checked, " + sweptNow.get() + " so far");
                st.save();
                if (thisRound > 0) runOnUiThread(() -> {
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

    /** The rows you're looking at get checked before everything else, then the rest of the open group. */
    private void prioritiseVisible() {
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
        PlaybackQueue.numbers = chNumber;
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
        toggleFavouriteChannel(shown.get(pos));
    }

    private void toggleFavouriteChannel(Channel c) {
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

    private void goToTypedNumber() {
        if (numberTyped.length() == 0) return;
        int n;
        try {
            n = Integer.parseInt(numberTyped.toString());
        } catch (NumberFormatException e) {
            n = -1;
        }
        numberTyped.setLength(0);
        int at = -1;
        for (int i = 0; i < shown.size() && n >= 1; i++) {
            Integer num = chNumber.get(shown.get(i));
            if (num != null && num == n) {
                at = i;
                break;
            }
        }
        if (at >= 0) {
            channelList.requestFocus();
            channelList.setSelection(at);
        } else {
            Toast.makeText(this, "No channel " + n + " here", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        boolean digit = keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9;
        boolean numpad = keyCode >= KeyEvent.KEYCODE_NUMPAD_0 && keyCode <= KeyEvent.KEYCODE_NUMPAD_9;
        if ((digit || numpad) && !search.hasFocus()) {
            if (numberTyped.length() >= 5) numberTyped.setLength(0);
            numberTyped.append(digit ? keyCode - KeyEvent.KEYCODE_0 : keyCode - KeyEvent.KEYCODE_NUMPAD_0);
            Toast.makeText(this, "→ " + numberTyped, Toast.LENGTH_SHORT).show();
            handler.removeCallbacks(commitNumber);
            handler.postDelayed(commitNumber, 1200);
            return true;
        }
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

    // ---------- long-press menu: hide / lock ----------

    private void showRowMenu(final String key) {
        if (!(key.startsWith(P_PREFIX) || key.startsWith(F_PREFIX) || key.startsWith(G_PREFIX))) return;
        final String name = lib.labelOf.get(key);
        if (name == null) return;
        final boolean isLocked = Store.locked(this).contains(key);
        final boolean isPlaylist = key.startsWith(P_PREFIX);
        List<String> items = new ArrayList<>();
        final List<Runnable> actions = new ArrayList<>();
        items.add("Hide \"" + name + "\"…");
        actions.add(() -> offerHide(key));
        items.add(isLocked ? "🔓 Remove PIN lock" : "🔒 Lock with PIN");
        actions.add(() -> {
            if (isLocked) askPin(() -> setLock(key, name, false));
            else lockRow(key, name);
        });
        if (isPlaylist) {
            items.add("✎ Rename playlist…");
            actions.add(() -> renamePlaylist(key.substring(P_PREFIX.length())));
        }
        if (canDelete(key)) {
            items.add(isPlaylist ? "🗑 Delete playlist…" : "🗑 Delete this list…");
            actions.add(() -> guardedDelete(key));
        }
        new AlertDialog.Builder(this)
                .setTitle(name)
                .setItems(items.toArray(new String[0]), (d, which) -> actions.get(which).run())
                .setNegativeButton("Close", null)
                .show();
    }

    // ---------- deleting playlists and GitHub lists ----------

    /** Playlist, list and group rows (not Favourites, A–Z, Quality and the like). */
    private boolean isUserRow(String key) {
        return key != null && (key.startsWith(P_PREFIX) || key.startsWith(F_PREFIX) || key.startsWith(G_PREFIX));
    }

    /** A playlist, or one whole list picked from a GitHub repo, can really be deleted. */
    private boolean canDelete(String key) {
        if (key == null) return false;
        return key.startsWith(P_PREFIX) || repoListLabel(key) != null;
    }

    /** For a row that is one whole list of a "GitHub lists" playlist, that list's name; otherwise null. */
    private String repoListLabel(String key) {
        if (key == null || !(key.startsWith(F_PREFIX) || key.startsWith(G_PREFIX))) return null;
        String sid = sourceIdOfKey(key);
        Source s = sid == null ? null : sourcesById.get(sid);
        if (s == null || !Source.TYPE_REPO.equals(s.type)) return null;
        String name = key.substring(2 + sid.length() + 1);
        if (key.startsWith(G_PREFIX) && name.contains(Library.SEP)) return null; // a group inside a list
        // a list, or a folder of one-stream files (shown as one group named after the folder)
        for (String[] p : s.parts) if (partIn(p, name)) return name;
        return null;
    }

    /** After swiping a channel: hide it, favourite it, or (for links you saved) delete it. */
    private void channelSwipe(final Channel c) {
        if (c.key == null) return;
        final String sid = lib.sourceIdOf.get(c);
        final Source s = sid == null ? null : sourcesById.get(sid);
        final boolean deletable = s != null && savedLinkOf(s, c) != null;
        final boolean fav = isFav(c);
        List<String> items = new ArrayList<>();
        final List<Runnable> actions = new ArrayList<>();
        items.add("🙈 Hide this channel (bring back any time in Settings)");
        actions.add(() -> hideChannel(c));
        items.add(fav ? "☆ Remove from favourites" : "★ Add to favourites");
        actions.add(() -> toggleFavouriteChannel(c));
        if (deletable) {
            items.add("✎ Rename");
            actions.add(() -> renameLink(s, c));
            items.add("🗑 Delete this link");
            actions.add(() -> new AlertDialog.Builder(this)
                    .setMessage("Delete \"" + c.name + "\" from " + nameOf(s) + "?")
                    .setPositiveButton("Delete", (d, w) -> deleteSavedLink(s, c))
                    .setNegativeButton("Cancel", null)
                    .show());
        }
        new AlertDialog.Builder(this)
                .setTitle(c.name)
                .setItems(items.toArray(new String[0]), (d, which) -> actions.get(which).run())
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Renames a link you added (YouTube folder or Saved links); favourites follow the new name. */
    private void renameLink(final Source s, final Channel c) {
        final EditText box = new EditText(this);
        box.setSingleLine(true);
        box.setText(c.name);
        box.setSelectAllOnFocus(true);
        new AlertDialog.Builder(this)
                .setTitle("Rename")
                .setView(box)
                .setPositiveButton("Save", (d, w) -> {
                    String name = box.getText().toString().trim();
                    if (name.isEmpty() || name.equals(c.name)) return;
                    if (Source.TYPE_LINKS.equals(s.type)) {
                        String line = savedLinkOf(s, c);
                        String[] lines = s.url.split("\n", -1);
                        for (int i = 1; i < lines.length; i++) {
                            if (lines[i].trim().equals(line) && lines[i - 1].trim().startsWith("#EXTINF")) {
                                String inf = lines[i - 1];
                                int comma = inf.lastIndexOf(',');
                                lines[i - 1] = (comma >= 0 ? inf.substring(0, comma + 1) : inf + ",") + name;
                                break;
                            }
                        }
                        s.url = android.text.TextUtils.join("\n", lines);
                        Store.saveSource(this, s);
                    } else {
                        Store.setYtName(this, c.url, name);
                    }
                    Channel renamed = new Channel(name, c.url, c.group, c.logo, c.tvgId, c.headers, c.drm,
                            c.drmType, c.drmLicense, c.hlsKey);
                    renamed.key = s.id + "|" + name;
                    if (c.key != null && favs.remove(c.key)) { // keep it a favourite
                        favs.add(renamed.key);
                        Store.setFavourites(this, favs);
                    }
                    List<Channel> l = channelsBySource.get(s.id);
                    if (l != null) {
                        final List<Channel> now = new ArrayList<>(l);
                        for (int i = 0; i < now.size(); i++) {
                            if (now.get(i) == c || now.get(i).url.equals(c.url)) now.set(i, renamed);
                        }
                        channelsBySource.put(s.id, now);
                        final File cache = Store.cacheFile(this, s.id);
                        modelExec.execute(() -> {
                            try {
                                ChannelCache.write(cache, now);
                            } catch (java.io.IOException ignored) {
                            }
                        });
                    }
                    rebuildGroups();
                    Toast.makeText(this, "Renamed: " + name, Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void hideChannel(Channel c) {
        String key = Library.H_PREFIX + c.key;
        Set<String> h = Store.hidden(this);
        h.add(key);
        Store.setHidden(this, h);
        Store.setHiddenLabel(this, key, "Channel: " + c.name);
        rebuildGroups();
        Toast.makeText(this, "Hidden: " + c.name + " (Settings → Hidden to bring it back)", Toast.LENGTH_SHORT).show();
    }

    /**
     * The line holding this channel in a playlist you built yourself (saved links, or the YouTube
     * folder's own links), or null when it comes from someone else's online list.
     */
    private static String savedLinkOf(Source s, Channel c) {
        if (Source.TYPE_LINKS.equals(s.type)) {
            for (String line : (s.url == null ? "" : s.url).split("\n")) {
                String t = line.trim();
                if (t.isEmpty() || t.startsWith("#")) continue;
                int bar = t.indexOf('|');
                if ((bar > 0 ? t.substring(0, bar) : t).equals(c.url)) return t;
            }
            return null;
        }
        if (Source.TYPE_URL.equals(s.type) && YouTube.isYouTubeLinks(s.url)) {
            for (String l : YouTube.links(s.url)) if (l.equals(c.url)) return l;
        }
        return null;
    }

    private void deleteSavedLink(Source s, Channel c) {
        String line = savedLinkOf(s, c);
        if (line == null) return;
        if (Source.TYPE_LINKS.equals(s.type)) {
            List<String> out = new ArrayList<>();
            String[] lines = s.url.split("\n");
            for (int i = 0; i < lines.length; i++) {
                String t = lines[i].trim();
                if (t.equals(line)) {
                    // drop its #EXTINF line too
                    if (!out.isEmpty() && out.get(out.size() - 1).trim().startsWith("#EXTINF")) out.remove(out.size() - 1);
                    continue;
                }
                out.add(lines[i]);
            }
            s.url = android.text.TextUtils.join("\n", out);
            if (!s.url.endsWith("\n")) s.url += "\n";
        } else {
            List<String> keep = new ArrayList<>(YouTube.links(s.url));
            keep.remove(line);
            s.url = android.text.TextUtils.join("\n", keep);
        }
        Store.saveSource(this, s);
        List<Channel> l = channelsBySource.get(s.id);
        if (l != null) { // drop it now; the playlist's saved copy is rebuilt next time it loads
            List<Channel> left = new ArrayList<>(l);
            left.remove(c);
            channelsBySource.put(s.id, left);
        }
        Store.cacheFile(this, s.id).delete();
        rebuildGroups();
        Toast.makeText(this, "Deleted: " + c.name, Toast.LENGTH_SHORT).show();
    }

    /** After a swipe: choose Hide (can be undone in Settings) or Delete; rows that can't be deleted just offer Hide. */
    private void swipeChoice(final String key) {
        if (key.startsWith(P_PREFIX) && Managed.isManaged(Store.source(this, key.substring(P_PREFIX.length())))) return;
        if (!canDelete(key)) {
            offerHide(key);
            return;
        }
        String name = lib.labelOf.get(key);
        if (name == null && key.startsWith(P_PREFIX)) {
            Source s = sourcesById.get(key.substring(P_PREFIX.length()));
            name = s != null ? nameOf(s) : "Playlist";
        }
        boolean playlist = key.startsWith(P_PREFIX);
        String[] items = {"🙈 Hide (bring back any time in Settings)",
                playlist ? "🗑 Delete playlist" : "🗑 Delete this list"};
        new AlertDialog.Builder(this)
                .setTitle(name)
                .setItems(items, (d, which) -> {
                    if (which == 0) offerHide(key);
                    else guardedDelete(key);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Deleting something locked needs the PIN, so kids can't remove what a parent locked. */
    private void guardedDelete(final String key) {
        Set<String> l = Store.locked(this);
        boolean locked = false;
        for (String k = key; k != null && !locked; k = lib.parentOf.get(k)) locked = l.contains(k);
        if (locked && Store.pinHash(this) != null) askPin(() -> askDelete(key));
        else askDelete(key);
    }

    private void askDelete(final String key) {
        if (key.startsWith(P_PREFIX)) {
            askDeletePlaylist(key.substring(P_PREFIX.length()));
            return;
        }
        final String label = repoListLabel(key);
        if (label == null) {
            offerHide(key); // a group inside an online list can't be removed from that file
            return;
        }
        final String sid = sourceIdOfKey(key);
        final Source s = Store.source(this, sid);
        if (s == null) return;
        int others = 0;
        for (String[] p : s.parts) if (!partIn(p, label)) others++;
        if (others == 0) { // its only list: that's the whole playlist
            askDeletePlaylist(sid);
            return;
        }
        String pl = s.name.isEmpty() ? "this playlist" : "\"" + s.name + "\"";
        new AlertDialog.Builder(this)
                .setTitle("Delete \"" + label + "\"?")
                .setMessage(String.format(Locale.US, "Removes this list and its %,d channels from %s. It won't be "
                        + "downloaded again, even when the playlist refreshes.\n\nTo add it back: Playlists → edit %s "
                        + "→ Find playlists.", groupCount(key), pl, pl))
                .setPositiveButton("Delete", (d, w) -> deleteRepoList(sid, label))
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Is this picked list the row being deleted (by its name, or the folder its stream files share)? */
    private static boolean partIn(String[] p, String row) {
        return row.equals(p[0])
                || (p.length > 2 && isStreamFolderPart(p) && RepoLists.folderLabel(p[2]).equals(row));
    }

    /** Stream files are .m3u8 in a folder; whole lists usually aren't named after their folder. */
    private static boolean isStreamFolderPart(String[] p) {
        return p[2].toLowerCase(Locale.ROOT).endsWith(".m3u8") && !RepoLists.label(p[2]).equals(RepoLists.folderLabel(p[2]));
    }

    private void deleteRepoList(String sid, String label) {
        Source s = Store.source(this, sid);
        if (s == null) return;
        List<String[]> keep = new ArrayList<>();
        for (String[] p : s.parts) if (!partIn(p, label)) keep.add(p);
        s.parts = keep;
        Store.saveSource(this, s);
        setSources(Store.sources(this));
        final String inside = label + Library.SEP;
        List<Channel> old = channelsBySource.get(sid);
        if (old != null) { // drop its channels now, no need to download the rest again
            final List<Channel> left = new ArrayList<>();
            for (Channel c : old) {
                if (c.group == null || !(c.group.equals(label) || c.group.startsWith(inside))) left.add(c);
            }
            channelsBySource.put(sid, left);
            final File cache = Store.cacheFile(this, sid);
            modelExec.execute(() -> {
                try {
                    ChannelCache.write(cache, left);
                } catch (java.io.IOException ignored) {
                }
            });
        }
        String g = G_PREFIX + sid + "|";
        if (selectedKey != null && (selectedKey.equals(F_PREFIX + sid + "|" + label)
                || selectedKey.equals(g + label) || selectedKey.startsWith(g + inside))) {
            selectedKey = KEY_ALL;
        }
        rebuildGroups();
        Toast.makeText(this, "Deleted: " + label, Toast.LENGTH_SHORT).show();
    }

    private void askDeletePlaylist(final String sid) {
        final Source s = Store.source(this, sid);
        if (s == null || Managed.isManaged(s)) return;
        final String name = s.name.isEmpty() ? "this playlist" : s.name;
        List<Channel> l = channelsBySource.get(sid);
        new AlertDialog.Builder(this)
                .setTitle("Delete playlist \"" + name + "\"?")
                .setMessage((l != null ? String.format(Locale.US, "Its %,d channels", l.size()) : "Its channels")
                        + ", and its favourites, hidden and locked rows, are removed from the app.\n\n"
                        + "You can add it again later with its link.")
                .setPositiveButton("Delete", (d, w) -> {
                    Store.deleteSource(this, sid);
                    if (selectedKey != null && sid.equals(sourceIdOfKey(selectedKey))) selectedKey = KEY_ALL;
                    reloadEverything();
                    Toast.makeText(this, "Deleted: " + name, Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void lockRow(final String key, final String name) {
        if (Store.pinHash(this) == null) {
            setNewPin(() -> setLock(key, name, true)); // first lock: choose a PIN
        } else {
            setLock(key, name, true);
        }
    }

    private void setLock(String key, String name, boolean lock) {
        Set<String> l = Store.locked(this);
        if (lock) l.add(key);
        else l.remove(key);
        Store.setLocked(this, l);
        Store.setHiddenLabel(this, key, name);
        if (lock) unlocked = false; // lock takes effect right away
        if (lock && (key.equals(selectedKey) || isLockedRow(selectedKey))) selectedKey = KEY_ALL;
        rebuildGroups();
        Toast.makeText(this, (lock ? "Locked: " : "Lock removed: ") + name, Toast.LENGTH_SHORT).show();
    }

    /** Is this row (or the playlist/list it sits in) locked and not yet unlocked? */
    private boolean isLockedRow(String key) {
        if (unlocked || key == null) return false;
        Set<String> l = Store.locked(this);
        if (l.isEmpty()) return false;
        String k = key;
        while (k != null) {
            if (l.contains(k)) return true;
            k = lib.parentOf.get(k);
        }
        return false;
    }

    private EditText pinField() {
        EditText e = new EditText(this);
        e.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        e.setHint("4-digit PIN");
        e.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(8)});
        return e;
    }

    /** Asks for the PIN; on success everything locked is shown until you're away for 10 minutes. */
    private void askPin(final Runnable onSuccess) {
        if (Store.pinHash(this) == null) {
            unlocked = true;
            onSuccess.run();
            return;
        }
        final EditText e = pinField();
        new AlertDialog.Builder(this)
                .setTitle("Enter PIN")
                .setView(e)
                .setPositiveButton("Unlock", (d, w) -> {
                    if (Store.checkPin(this, e.getText().toString())) {
                        unlocked = true;
                        onSuccess.run();
                    } else {
                        Toast.makeText(this, "Wrong PIN", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNeutralButton("Forgot PIN?", (d, w) -> forgotPin(onSuccess))
                .setNegativeButton("Cancel", null)
                .show();
        e.requestFocus();
    }

    /** Forgotten PIN: the recovery code lets you choose a new one without losing anything. */
    private void forgotPin(final Runnable onSuccess) {
        if (Store.recoveryHash(this) == null) {
            new AlertDialog.Builder(this)
                    .setTitle("Forgot PIN")
                    .setMessage("This PIN has no recovery code.\n\nThe only way to remove it is Android Settings → "
                            + "Apps → abah2jer → Storage → Clear data. That also deletes your playlists, "
                            + "favourites and settings.")
                    .setPositiveButton("OK", null)
                    .show();
            return;
        }
        final EditText code = new EditText(this);
        code.setSingleLine(true);
        code.setHint("e.g. K7M2-Q9XP");
        code.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        new AlertDialog.Builder(this)
                .setTitle("Enter your recovery code")
                .setMessage("The 8-character code shown when the PIN was set.")
                .setView(code)
                .setPositiveButton("Next", (d, w) -> {
                    if (Store.checkRecovery(this, code.getText().toString())) {
                        AppLog.i("pin", "PIN reset with the recovery code");
                        setNewPin(() -> {
                            unlocked = true;
                            if (onSuccess != null) onSuccess.run();
                        });
                    } else {
                        Toast.makeText(this, "That recovery code isn't right", Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
        code.requestFocus();
    }

    /** Shows a fresh recovery code once; only its hash is kept, so it can't be shown again. */
    private void showRecoveryCode(final Runnable then) {
        String c = Store.newRecoveryCode(this);
        TextView v = new TextView(this);
        v.setText(c);
        v.setTextSize(34);
        v.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
        v.setTextIsSelectable(true);
        v.setGravity(android.view.Gravity.CENTER);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        v.setPadding(pad, pad, pad, pad);
        new AlertDialog.Builder(this)
                .setTitle("Your PIN recovery code")
                .setMessage("Write it down and keep it away from the kids. If you forget the PIN, tap "
                        + "\"Forgot PIN?\" and enter this code to choose a new PIN.\n\n"
                        + "It won't be shown again. Any older code no longer works.")
                .setView(v)
                .setCancelable(false)
                .setPositiveButton("I've written it down", (d, w) -> {
                    if (then != null) then.run();
                })
                .show();
    }

    private void setNewPin(final Runnable then) {
        final EditText first = pinField();
        new AlertDialog.Builder(this)
                .setTitle("Choose a PIN")
                .setMessage("You'll need it to open locked groups and to change the screen time limit.")
                .setView(first)
                .setPositiveButton("Next", (d, w) -> {
                    final String pin = first.getText().toString();
                    if (pin.length() < 4) {
                        Toast.makeText(this, "Use at least 4 digits", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    final EditText again = pinField();
                    new AlertDialog.Builder(this)
                            .setTitle("Enter the PIN again")
                            .setView(again)
                            .setPositiveButton("Save", (d2, w2) -> {
                                if (!pin.equals(again.getText().toString())) {
                                    Toast.makeText(this, "PINs didn't match", Toast.LENGTH_SHORT).show();
                                    return;
                                }
                                String hash = Store.hashPin(pin);
                                if (hash == null) {
                                    Toast.makeText(this, "Couldn't save the PIN on this device", Toast.LENGTH_LONG).show();
                                    return;
                                }
                                Store.setPinHash(this, hash);
                                Toast.makeText(this, "PIN saved", Toast.LENGTH_SHORT).show();
                                showRecoveryCode(then);
                            })
                            .setNegativeButton("Cancel", null)
                            .show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Parent picks the daily watching limit (already past the PIN). */
    private void showScreenTimeLimits() {
        final int current = ScreenTime.limitMinutes(this);
        final int[] choices = ScreenTime.CHOICES;
        String[] items = new String[choices.length];
        int checked = 0;
        for (int i = 0; i < choices.length; i++) {
            items[i] = choices[i] == 0 ? "Off (no limit)" : ScreenTime.label(choices[i]) + " a day";
            if (choices[i] == current) checked = i;
        }
        String used = "Watched today: " + ScreenTime.formatMs(ScreenTime.usedMs(this));
        long left = ScreenTime.remainingMs(this);
        if (current > 0) used += left == Long.MAX_VALUE ? " · no limit for the rest of today"
                : " · left: " + ScreenTime.formatMs(left);
        new AlertDialog.Builder(this)
                .setTitle("Screen time limit · " + used)
                .setSingleChoiceItems(items, checked, (d, which) -> {
                    ScreenTime.setLimitMinutes(this, choices[which]);
                    AppLog.i("screentime", "limit set to " + ScreenTime.label(choices[which]));
                    Toast.makeText(this, choices[which] == 0 ? "Screen time limit off"
                            : "Limit: " + ScreenTime.label(choices[which]) + " of watching a day. "
                            + "When it's used up, the player locks until you enter the PIN.",
                            Toast.LENGTH_LONG).show();
                    d.dismiss();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void showPinSettings() {
        boolean hasPin = Store.pinHash(this) != null;
        String[] items = hasPin
                ? new String[]{"Lock now", "Change PIN", "Locked groups (" + Store.locked(this).size() + ")…",
                        "Make a new recovery code (for a forgotten PIN)"}
                : new String[]{"Set a PIN (nothing is locked yet)"};
        new AlertDialog.Builder(this)
                .setTitle("PIN lock")
                .setItems(items, (d, which) -> {
                    if (!hasPin) {
                        setNewPin(null);
                    } else if (which == 0) {
                        unlocked = false;
                        if (isLockedRow(selectedKey)) selectedKey = KEY_ALL;
                        rebuildGroups();
                        Toast.makeText(this, "Locked", Toast.LENGTH_SHORT).show();
                    } else if (which == 1) {
                        askPin(() -> setNewPin(null));
                    } else if (which == 2) {
                        askPin(this::showLockedManager);
                    } else {
                        askPin(() -> showRecoveryCode(null));
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void showLockedManager() {
        final List<String> keys = new ArrayList<>(Store.locked(this));
        if (keys.isEmpty()) {
            Toast.makeText(this, "Nothing is locked. Long-press a playlist, list or group to lock it.",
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
                .setTitle("Locked (untick to remove the lock)")
                .setMultiChoiceItems(labels, keep, (d, which, checked) -> keep[which] = checked)
                .setPositiveButton("Done", (d, w) -> {
                    Set<String> l = new HashSet<>();
                    for (int i = 0; i < keys.size(); i++) if (keep[i]) l.add(keys.get(i));
                    Store.setLocked(this, l);
                    rebuildGroups();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---------- hiding playlists / lists / groups ----------

    private void offerHide(final String key) {
        if (!(key.startsWith(P_PREFIX) || key.startsWith(F_PREFIX) || key.startsWith(G_PREFIX))) return;
        if (key.startsWith(P_PREFIX) && Managed.isManaged(Store.source(this, key.substring(P_PREFIX.length())))) return;
        String label = lib.labelOf.get(key);
        if (label == null) return;
        final String name = label;
        final int count = groupCount(key);
        new AlertDialog.Builder(this)
                .setTitle("Hide \"" + name + "\"?")
                .setMessage(String.format(Locale.US, "Its %,d channels won't appear anywhere (lists, search, "
                        + "All channels) and won't be checked in the background.\n\n"
                        + "Bring it back any time: Settings → Hidden playlists, lists & groups.", count))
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

    // ---------- share setup between devices ----------

    private void showShareSetup() {
        String[] items = {
                "📤 Send to a TV box on the same Wi-Fi",
                "📥 Receive from a phone (shows a code)",
                "💾 Save / share as a file (backup)",
                "📂 Restore from a file"};
        new AlertDialog.Builder(this)
                .setTitle("Share setup")
                .setItems(items, (d, which) -> {
                    if (which == 0) showSendSetup();
                    else if (which == 1) showReceiveSetup();
                    else if (which == 2) shareSetupFile();
                    else pickSetupFile();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void showSendSetup() {
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        final EditText address = new EditText(this);
        address.setHint("TV address, e.g. 192.168.1.23");
        address.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        final EditText code = new EditText(this);
        code.setHint("Code shown on the TV, e.g. K7M2-Q9XP");
        code.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        box.addView(address);
        box.addView(code);
        new AlertDialog.Builder(this)
                .setTitle("Send setup to TV box")
                .setMessage("On the TV box open Settings → Share setup → Receive, then type what it shows. "
                        + "Your playlist links and logins are included.")
                .setView(box)
                .setPositiveButton("Send", (d, w) -> {
                    final String a = address.getText().toString();
                    final String c = code.getText().toString();
                    final android.content.Context app = getApplicationContext();
                    Toast.makeText(this, "Sending…", Toast.LENGTH_SHORT).show();
                    exec.execute(() -> {
                        String msg;
                        try {
                            SetupTransfer.send(app, a, c);
                            msg = "Setup sent to the TV ✓";
                            AppLog.i("setup", "sent to TV");
                        } catch (Exception e) {
                            msg = "Couldn't send: " + (e.getMessage() != null ? e.getMessage()
                                    : "is the TV on the same Wi-Fi and showing the code?");
                        }
                        final String m = msg;
                        runOnUiThread(() -> Toast.makeText(this, m, Toast.LENGTH_LONG).show());
                    });
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showReceiveSetup() {
        String ip = SetupTransfer.localAddress();
        if (ip == null) {
            Toast.makeText(this, "Connect this device to Wi-Fi or a network cable first", Toast.LENGTH_LONG).show();
            return;
        }
        final String code = SetupTransfer.newCode();
        try {
            stopReceiver();
            setupReceiver = SetupTransfer.receive(code, new SetupTransfer.Received() {
                @Override
                public void onSetup(String json, String from) {
                    runOnUiThread(() -> confirmReceivedSetup(json, from));
                }

                @Override
                public void onGaveUp() {
                    runOnUiThread(() -> {
                        stopReceiver();
                        if (receiveDialog != null && receiveDialog.isShowing()) receiveDialog.dismiss();
                        receiveDialog = null;
                        AppLog.w("setup", "receiving stopped after " + SetupTransfer.MAX_WRONG + " wrong codes");
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle("Stopped receiving")
                                .setMessage(SetupTransfer.MAX_WRONG + " tries used a wrong code, so this TV stopped "
                                        + "listening to be safe. Start Receive again for a new code. If it keeps "
                                        + "happening, someone else on this network may be trying codes.")
                                .setPositiveButton("OK", null)
                                .show();
                    });
                }
            });
        } catch (Exception e) {
            Toast.makeText(this, "Couldn't start receiving: " + e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }
        receiveDialog = new AlertDialog.Builder(this)
                .setTitle("Waiting for your phone…")
                .setMessage("On your phone: Settings → Share setup → Send, and enter\n\n"
                        + "Address:  " + ip + "\nCode:  " + code + "\n\nKeep this screen open until it's received.")
                .setNegativeButton("Stop", (d, w) -> stopReceiver())
                .setOnDismissListener(d -> stopReceiver())
                .show();
    }

    private void stopReceiver() {
        if (setupReceiver != null) {
            try {
                setupReceiver.close();
            } catch (Exception ignored) {
            }
            setupReceiver = null;
        }
    }

    /** A setup arrived with the right code: show what it contains and ask before using it. */
    private void confirmReceivedSetup(final String json, String from) {
        stopReceiver();
        if (receiveDialog != null && receiveDialog.isShowing()) receiveDialog.dismiss();
        receiveDialog = null;
        int playlists = 0, favourites = 0;
        try {
            org.json.JSONObject o = new org.json.JSONObject(json.trim());
            org.json.JSONArray a = o.optJSONArray("sources");
            if (a != null) playlists = a.length();
            org.json.JSONArray f = o.optJSONArray("favourites");
            if (f != null) favourites = f.length();
        } catch (Exception ignored) {
        }
        new AlertDialog.Builder(this)
                .setTitle("Use this setup?")
                .setMessage("Received from " + from + ":\n\n" + playlists + (playlists == 1 ? " playlist" : " playlists")
                        + ", " + favourites + " favourites and settings.\n\nIt's added to what's on this device.")
                .setPositiveButton("Use it", (d, w) -> applyReceivedSetup(json))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void applyReceivedSetup(String json) {
        stopReceiver();
        if (receiveDialog != null && receiveDialog.isShowing()) receiveDialog.dismiss();
        receiveDialog = null;
        try {
            String summary = SetupTransfer.importSetup(this, json);
            AppLog.i("setup", "received: " + summary);
            Dedupe.neverMerge = Store.neverMerge(this);
            sortAz = Store.sortAz(this);
            updateSortButton();
            reloadEverything();
            new AlertDialog.Builder(this).setTitle("Setup received ✓").setMessage(summary)
                    .setPositiveButton("OK", null).show();
        } catch (Exception e) {
            Toast.makeText(this, "Couldn't use that setup: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void shareSetupFile() {
        try {
            File dir = new File(getCacheDir(), "shared");
            dir.mkdirs();
            File f = new File(dir, "abah2jer-setup.json");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                out.write(SetupTransfer.export(this).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(this,
                    getPackageName() + ".files", f);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("application/json");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.putExtra(Intent.EXTRA_SUBJECT, "abah2jer setup");
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, "Save or send setup (contains your playlist logins)"));
        } catch (Exception e) {
            Toast.makeText(this, "Couldn't create the file: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void pickSetupFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try {
            startActivityForResult(i, REQ_IMPORT);
        } catch (Exception e) {
            Toast.makeText(this, "No file picker on this device. Use \"Receive from a phone\" instead.",
                    Toast.LENGTH_LONG).show();
        }
    }

    // ---------- logs ----------

    private void showLogs(final boolean problemsOnly) {
        List<String> lines = AppLog.lines(problemsOnly, 400);
        java.util.Collections.reverse(lines); // newest first
        TextView tv = new TextView(this);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setTextSize(11);
        tv.setTextColor(0xFFDDE3EA);
        tv.setTextIsSelectable(true);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        tv.setPadding(pad, pad, pad, pad);
        tv.setText(lines.isEmpty() ? (problemsOnly ? "No problems recorded." : "Nothing logged yet.")
                : android.text.TextUtils.join("\n", lines));
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle(problemsOnly ? "Logs: problems only (newest first)" : "Logs (newest first)")
                .setView(sv)
                .setPositiveButton("Share", (d, w) -> shareLogs())
                .setNeutralButton(problemsOnly ? "Show all" : "Problems only", (d, w) -> showLogs(!problemsOnly))
                .setNegativeButton("Clear", (d, w) -> new AlertDialog.Builder(this)
                        .setMessage("Clear the log?")
                        .setPositiveButton("Clear", (d2, w2) -> AppLog.clear())
                        .setNegativeButton("Cancel", null).show())
                .show();
    }

    private void shareLogs() {
        try {
            List<String> lines = AppLog.lines(false, 20000);
            File dir = new File(getCacheDir(), "shared");
            dir.mkdirs();
            File f = new File(dir, "abah2jer-log.txt");
            try (java.io.FileWriter w = new java.io.FileWriter(f)) {
                w.write("abah2jer log · " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                        + " · Android " + android.os.Build.VERSION.RELEASE + "\n"
                        + "(links are shortened: no logins, passwords or tokens)\n\n");
                for (String l : lines) w.write(l + "\n");
            }
            android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(this, getPackageName() + ".files", f);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.putExtra(Intent.EXTRA_SUBJECT, "abah2jer log");
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, "Share log"));
        } catch (Exception e) {
            Toast.makeText(this, "Couldn't share the log: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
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
                .setTitle("abah2jer closed unexpectedly last time")
                .setMessage("A crash report was saved. Sharing it helps get the problem fixed.")
                .setPositiveButton("Share report", (d, w) -> {
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("text/plain");
                    send.putExtra(Intent.EXTRA_SUBJECT, "abah2jer crash report");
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
            items[i] = (Managed.isManaged(s) ? "🔒 " : "✎ ") + (s.name.isEmpty() ? "Playlist " + (i + 1) : s.name)
                    + (l != null ? String.format(Locale.US, "  (%,d)", l.size()) : "");
        }
        items[list.size()] = "+ Add playlist";
        items[list.size() + 1] = "⚙ Settings";
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(list.isEmpty() ? "Playlists" : "Playlists (tap to edit, hold to rename, swipe to hide or delete)")
                .setItems(items, (d, which) -> {
                    if (which == list.size()) openSourceEditor(null);
                    else if (which == list.size() + 1) showSettings();
                    else if (Managed.isManaged(list.get(which)))
                        Toast.makeText(this, "This playlist is built in and can't be changed.", Toast.LENGTH_SHORT).show();
                    else openSourceEditor(list.get(which).id);
                })
                .setNegativeButton("Close", null)
                .show();
        // the built-in playlist can't be hidden, deleted or renamed
        SwipeRows.attach(dlg.getListView(),
                pos -> pos >= 0 && pos < list.size() && !Managed.isManaged(list.get(pos)), pos -> {
                    dlg.dismiss();
                    swipeChoice(P_PREFIX + list.get(pos).id);
                });
        dlg.getListView().setOnItemLongClickListener((p, v, pos, id) -> {
            if (pos >= list.size() || Managed.isManaged(list.get(pos))) return false;
            dlg.dismiss();
            renamePlaylist(list.get(pos).id);
            return true;
        });
    }

    /** Asks for a new name for a playlist and saves it. Channels stay loaded; only labels change. */
    private void renamePlaylist(final String sid) {
        final Source s = Store.source(this, sid);
        if (s == null || Managed.isManaged(s)) return;
        final EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(s.name);
        input.setSelectAllOnFocus(true);
        input.setHint("Playlist name");
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(input);
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("Rename playlist")
                .setView(box)
                .setPositiveButton("Save", null)
                .setNegativeButton("Cancel", null)
                .show();
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String newName = input.getText().toString().trim();
            if (newName.isEmpty()) {
                Toast.makeText(this, "Enter a name", Toast.LENGTH_SHORT).show();
                return;
            }
            dlg.dismiss();
            if (newName.equals(s.name)) return;
            s.name = newName;
            Store.saveSource(this, s);
            String key = P_PREFIX + sid;
            if (Store.locked(this).contains(key) || Store.hidden(this).contains(key)) {
                Store.setHiddenLabel(this, key, newName); // keep the Hidden / Locked lists in step
            }
            setSources(Store.sources(this));
            rebuildGroups();
            Toast.makeText(this, "Renamed to " + newName, Toast.LENGTH_SHORT).show();
        });
        input.requestFocus();
        if (dlg.getWindow() != null) {
            dlg.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        }
    }

    // ---------- Settings: full screen, grouped, with switches ----------

    private android.app.Dialog settingsDialog;
    private android.widget.LinearLayout settingsBody;

    private void promptSignIn() {
        final EditText box = new EditText(this);
        box.setHint("Access code");
        box.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle("Sign in to abah2jer")
                .setMessage("Enter the access code you were given. It works on this one device only.")
                .setView(box)
                .setPositiveButton("Sign in", (d, w) -> {
                    String code = box.getText().toString().trim();
                    if (code.isEmpty()) return;
                    Managed.signIn(this, code);
                    reloadEverything();
                    renderSettings();
                    Toast.makeText(this, "Signed in. Loading your lessons…", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showSettings() {
        if (settingsDialog != null && settingsDialog.isShowing()) return;
        settingsDialog = new android.app.Dialog(this, android.R.style.Theme_Material_NoActionBar);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.setBackgroundResource(R.color.bg);
        scroll.setFillViewport(true);
        settingsBody = new android.widget.LinearLayout(this);
        settingsBody.setOrientation(android.widget.LinearLayout.VERTICAL);
        settingsBody.setPadding(dp(16), dp(12), dp(16), dp(24));
        int maxW = dp(720);
        android.widget.FrameLayout centre = new android.widget.FrameLayout(this);
        android.widget.FrameLayout.LayoutParams clp = new android.widget.FrameLayout.LayoutParams(-1, -2,
                android.view.Gravity.CENTER_HORIZONTAL);
        centre.addView(settingsBody, clp);
        scroll.addView(centre);
        settingsBody.post(() -> {
            if (settingsBody.getWidth() > maxW) {
                settingsBody.getLayoutParams().width = maxW;
                settingsBody.requestLayout();
            }
        });
        settingsDialog.setContentView(scroll);
        // values change in the small menus opened from here: refresh when we're back on top
        scroll.getViewTreeObserver().addOnWindowFocusChangeListener(has -> {
            if (has && settingsDialog != null && settingsDialog.isShowing()) renderSettings();
        });
        renderSettings();
        settingsDialog.show();
    }

    private void renderSettings() {
        final android.widget.LinearLayout b = settingsBody;
        b.removeAllViews();

        android.widget.LinearLayout head = new android.widget.LinearLayout(this);
        head.setGravity(android.view.Gravity.CENTER_VERTICAL);
        android.widget.ImageButton back = new android.widget.ImageButton(this);
        back.setImageResource(R.drawable.ic_back);
        back.setBackgroundResource(R.drawable.rail_button_bg);
        back.setContentDescription("Close settings");
        back.setOnClickListener(v -> settingsDialog.dismiss());
        head.addView(back, new android.widget.LinearLayout.LayoutParams(dp(44), dp(44)));
        TextView title = new TextView(this);
        title.setText("Settings");
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(26);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setPadding(dp(8), 0, 0, 0);
        head.addView(title);
        b.addView(head);

        // FAMILY
        android.widget.LinearLayout fam = settingsSection("FAMILY", true);
        settingsRow(fam, R.drawable.ic_timer, "Screen time limit",
                ScreenTime.enabled(this) ? ScreenTime.label(ScreenTime.limitMinutes(this)) + " a day" : "Off", true, () -> {
                    if (Store.pinHash(this) == null) {
                        new AlertDialog.Builder(this)
                                .setTitle("Screen time limit")
                                .setMessage("First choose a parent PIN, so the limit can't be changed or skipped without you.")
                                .setPositiveButton("Choose PIN", (d2, w2) -> setNewPin(this::showScreenTimeLimits))
                                .setNegativeButton("Cancel", null)
                                .show();
                    } else {
                        askPin(this::showScreenTimeLimits);
                    }
                });
        settingsRow(fam, R.drawable.ic_lock, "PIN lock & recovery code", Store.pinHash(this) != null ? "On" : "Off", true,
                this::showPinSettings);

        // PLAYLISTS
        android.widget.LinearLayout pl = settingsSection("PLAYLISTS", false);
        settingsRow(pl, 0, "Manage playlists", String.valueOf(Store.sources(this).size()), false, this::showPlaylists);
        settingsRow(pl, 0, "Hidden playlists, lists & groups", String.valueOf(Store.hidden(this).size()), false,
                this::showHiddenManager);

        // ABAH2JER (access-code sign-in), only when the Worker is configured
        if (Managed.authMode()) {
            android.widget.LinearLayout acc = settingsSection("ABAH2JER", false);
            if (Managed.isSignedIn(this)) {
                settingsRow(acc, 0, "abah2jer sign-in", "Signed in", false, () -> new AlertDialog.Builder(this)
                        .setTitle("Sign out of abah2jer?")
                        .setMessage("The locked playlist is removed from this device until you sign in again with a code.")
                        .setPositiveButton("Sign out", (d, w) -> {
                            Managed.signOut(this);
                            reloadEverything();
                            renderSettings();
                        })
                        .setNegativeButton("Cancel", null)
                        .show());
            } else {
                settingsRow(acc, 0, "Sign in to abah2jer", "Enter your access code", false, this::promptSignIn);
            }
        }

        // PLAYBACK
        android.widget.LinearLayout pb = settingsSection("PLAYBACK", false);
        settingsRow(pb, 0, "Quality", QualityCap.NAMES[Store.qualityCap(this)], false, this::showQualityCaps);
        settingsRow(pb, 0, "Buffer", BufferMode.NAMES[Store.bufferMode(this)], false, this::showBufferModes);
        settingsSwitch(pb, "Match TV refresh rate", "Smooth motion", Store.matchFrameRate(this),
                on -> Store.setMatchFrameRate(this, on));
        settingsSwitch(pb, "Even out volume", "Between channels", Store.levelVolume(this),
                on -> Store.setLevelVolume(this, on));
        settingsSwitch(pb, "Show captions when available", null, Store.captionsOn(this),
                on -> Store.setCaptionsOn(this, on));
        settingsSwitch(pb, "Open the last channel at start", null, Store.resumeLast(this),
                on -> Store.setResumeLast(this, on));
        settingsSwitch(pb, "Picture-in-picture on phone", "Keep watching in a small window", Store.pipEnabled(this),
                on -> Store.setPipEnabled(this, on));
        settingsSwitch(pb, "Block DRM-protected channels", "Off: no 🔒 DRM marks, always try to play",
                Store.drmBlock(this), on -> {
                    Store.setDrmBlock(this, on);
                    rebuildGroups(); // the 🔒 DRM marks come and go with this switch
                });
        settingsRow(pb, 0, "Ad breaks", AD_BREAK_NAMES[Store.adBreakMode(this)], false, this::showAdBreakModes);
        settingsSwitch(pb, "Skip intros automatically", "Once an intro is marked for a show", Store.autoSkipIntro(this),
                on -> Store.setAutoSkipIntro(this, on));

        // YOUTUBE
        android.widget.LinearLayout yt = settingsSection("YOUTUBE", false);
        settingsRow(yt, 0, "SponsorBlock: skip", sponsorSummary(), false, this::showSponsorCategories);
        settingsSwitch(yt, "Show likes & dislikes", "Return YouTube Dislike", Store.ytVotes(this),
                on -> Store.setYtVotes(this, on));
        settingsSwitch(yt, "Better titles", "DeArrow: community titles instead of clickbait", Store.ytDeArrow(this),
                on -> Store.setYtDeArrow(this, on));

        // CHANNELS
        android.widget.LinearLayout ch = settingsSection("CHANNELS", false);
        settingsSwitch(ch, "Merge duplicate channels", "One row per channel in every section, except Offline",
                Store.hideDuplicates(this), on -> {
            Store.setHideDuplicates(this, on);
            rebuildGroups();
        });
        settingsSwitch(ch, "Match near-identical links",
                "Same stream with a different token, referer or http/https counts as one",
                Store.matchStreams(this), on -> {
            Store.setMatchStreams(this, on);
            rebuildGroups();
        });
        settingsSwitch(ch, "Check channels in the background", null, Store.sweepEnabled(this), on -> {
            Store.setSweepEnabled(this, on);
            if (on) startSweep();
            else stopSweep();
        });
        settingsRow(ch, 0, "Re-check all channels", "Forget online results", false, () -> {
            final android.content.Context app = getApplicationContext();
            stopSweep();
            modelExec.execute(() -> {
                StatusStore.get(app).clearOnline();
                StatusStore.get(app).save();
            });
            sweptNow.set(0);
            rebuildGroups(); // the sweep restarts once the list is rebuilt
            Toast.makeText(this, "All channels will be checked again", Toast.LENGTH_SHORT).show();
        });
        settingsRow(ch, 0, "Undo all \"don't merge\" choices", String.valueOf(Store.neverMerge(this).size()), false, () -> {
            Store.clearNeverMerge(this);
            rebuildGroups();
            renderSettings();
        });

        // SETUP
        android.widget.LinearLayout su = settingsSection("SETUP", false);
        settingsRow(su, 0, "Share setup (phone ↔ TV, backup)", "Send / Receive", false, this::showShareSetup);
        settingsRow(su, 0, "Logs", "See / share what happened", false, () -> showLogs(false));
        settingsRow(su, 0, "Check for updates", "Version " + Updater.currentVersion(this), false,
                () -> Updater.check(this, true));
        settingsSwitch(su, "Check for updates automatically", "Once a day, when the app opens",
                Store.autoUpdateCheck(this), on -> Store.setAutoUpdateCheck(this, on));
    }

    /** A section title and its rounded card; returns the card to add rows to. */
    private android.widget.LinearLayout settingsSection(String name, boolean family) {
        TextView t = new TextView(this);
        t.setText(name);
        t.setTextColor(0xFF8A94A3);
        t.setTextSize(12);
        t.setLetterSpacing(0.12f);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        t.setPadding(dp(6), dp(20), 0, dp(6));
        settingsBody.addView(t);
        android.widget.LinearLayout card = new android.widget.LinearLayout(this);
        card.setOrientation(android.widget.LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable bg = rounded(family ? 0xFF1A1508 : 0xFF151A21, 16);
        if (family) bg.setStroke(dp(1), getResources().getColor(R.color.star));
        card.setBackground(bg);
        card.setClipToOutline(true);
        card.setTag(family ? "family" : null);
        settingsBody.addView(card);
        return card;
    }

    private android.widget.LinearLayout settingsRowBase(android.widget.LinearLayout card) {
        if (card.getChildCount() > 0) {
            View div = new View(this);
            div.setBackgroundColor("family".equals(card.getTag()) ? 0xFF3A3018 : 0xFF1E242C);
            card.addView(div, new android.widget.LinearLayout.LayoutParams(-1, 1));
        }
        android.widget.LinearLayout row = new android.widget.LinearLayout(this);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(52));
        row.setPadding(dp(16), dp(8), dp(12), dp(8));
        row.setBackgroundResource(R.drawable.list_selector);
        row.setFocusable(true);
        row.setClickable(true);
        card.addView(row, new android.widget.LinearLayout.LayoutParams(-1, -2));
        return row;
    }

    private TextView settingsLabel(String label, String sub) {
        TextView t = new TextView(this);
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder(label);
        if (sub != null) {
            int st = sb.length();
            sb.append('\n').append(sub);
            sb.setSpan(new android.text.style.ForegroundColorSpan(0xFF9AA4B2), st, sb.length(), 0);
            sb.setSpan(new android.text.style.RelativeSizeSpan(0.85f), st, sb.length(), 0);
        }
        t.setText(sb);
        t.setTextColor(0xFFF2F5F8);
        t.setTextSize(15);
        return t;
    }

    private void settingsRow(android.widget.LinearLayout card, int icon, String label, String value,
                             boolean family, final Runnable action) {
        android.widget.LinearLayout row = settingsRowBase(card);
        if (family) {
            ImageView iv = new ImageView(this);
            iv.setImageResource(icon != 0 ? icon : R.drawable.ic_star);
            iv.setColorFilter(getResources().getColor(R.color.star));
            android.widget.LinearLayout.LayoutParams ilp = new android.widget.LinearLayout.LayoutParams(dp(20), dp(20));
            ilp.rightMargin = dp(12);
            row.addView(iv, ilp);
        }
        TextView t = settingsLabel(label, null);
        if (family) t.setTypeface(null, android.graphics.Typeface.BOLD);
        row.addView(t, new android.widget.LinearLayout.LayoutParams(0, -2, 1f));
        if (value != null) {
            TextView v = new TextView(this);
            v.setText(value);
            v.setTextSize(14);
            v.setTextColor(family ? getResources().getColor(R.color.star) : 0xFF9AA4B2);
            if (family) v.setTypeface(null, android.graphics.Typeface.BOLD);
            v.setPadding(dp(8), 0, 0, 0);
            row.addView(v);
        }
        row.setOnClickListener(v -> action.run());
    }

    private interface OnToggle { void set(boolean on); }

    private void settingsSwitch(android.widget.LinearLayout card, String label, String sub, boolean checked,
                                final OnToggle change) {
        android.widget.LinearLayout row = settingsRowBase(card);
        row.addView(settingsLabel(label, sub), new android.widget.LinearLayout.LayoutParams(0, -2, 1f));
        final android.widget.Switch sw = new android.widget.Switch(this);
        sw.setChecked(checked);
        sw.setFocusable(false);
        sw.setClickable(false); // the whole row toggles it (works with a TV remote too)
        sw.setContentDescription(label);
        row.addView(sw);
        row.setOnClickListener(v -> {
            boolean on = !sw.isChecked();
            sw.setChecked(on);
            change.set(on);
        });
    }

    private String sponsorSummary() {
        String csv = Store.sponsorCategories(this);
        if (csv.isEmpty()) return "Off";
        int n = csv.split(",").length;
        return n == 1 ? YtExtras.categoryName(csv) : n + " kinds";
    }

    private void showSponsorCategories() {
        final String[] ids = YtExtras.CATEGORIES;
        final boolean[] on = new boolean[ids.length];
        java.util.Set<String> current = new java.util.HashSet<>(
                java.util.Arrays.asList(Store.sponsorCategories(this).split(",")));
        for (int i = 0; i < ids.length; i++) on[i] = current.contains(ids[i]);
        new AlertDialog.Builder(this)
                .setTitle("SponsorBlock: skip these in YouTube videos")
                .setMultiChoiceItems(YtExtras.CATEGORY_NAMES, on, (d, which, checked) -> on[which] = checked)
                .setPositiveButton("Save", (d, w) -> {
                    StringBuilder b = new StringBuilder();
                    for (int i = 0; i < ids.length; i++) {
                        if (!on[i]) continue;
                        if (b.length() > 0) b.append(',');
                        b.append(ids[i]);
                    }
                    Store.setSponsorCategories(this, b.toString());
                    Toast.makeText(this, "SponsorBlock: " + sponsorSummary(), Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    static final String[] AD_BREAK_NAMES = {"Leave alone", "Mute", "Mute and dim"};

    private void showAdBreakModes() {
        String[] labels = {
                AD_BREAK_NAMES[0] + "\nPlay breaks as normal",
                AD_BREAK_NAMES[1] + "\nSilence breaks the channel marks",
                AD_BREAK_NAMES[2] + "\nSilence and darken the picture during breaks"};
        new AlertDialog.Builder(this)
                .setTitle("Ad breaks (live channels that mark them)")
                .setSingleChoiceItems(labels, Store.adBreakMode(this), (d, which) -> {
                    Store.setAdBreakMode(this, which);
                    Toast.makeText(this, "Ad breaks: " + AD_BREAK_NAMES[which], Toast.LENGTH_SHORT).show();
                    d.dismiss();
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
        if (requestCode == REQ_IMPORT && resultCode == RESULT_OK && data != null && data.getData() != null) {
            try (java.io.InputStream in = getContentResolver().openInputStream(data.getData())) {
                applyReceivedSetup(new String(Http.readAll(in), java.nio.charset.StandardCharsets.UTF_8));
            } catch (Exception e) {
                Toast.makeText(this, "Couldn't read that file", Toast.LENGTH_LONG).show();
            }
            return;
        }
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
            View v = convertView != null ? convertView
                    : LayoutInflater.from(MainActivity.this).inflate(R.layout.item_group, parent, false);
            String key = groupKeys.get(pos);
            ((TextView) v.findViewById(R.id.text)).setText(groupLabel(key));
            ((TextView) v.findViewById(R.id.count)).setText(String.format(Locale.US, "%,d", groupCount(key)));
            return v;
        }
    }

    private static class Holder {
        TextView num, name, quality, sub, tile;
        View dot;
        ImageView logo, star;
    }

    private void updateSortButton() {
        sortButton.setActivated(sortAz);
        sortButton.setColorFilter(sortAz ? getResources().getColor(R.color.accent) : 0xFFB4BDC9);
        sortButton.setContentDescription(sortAz ? "Sorted A to Z (tap for playlist order)" : "Sort A to Z");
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
                h.sub = v.findViewById(R.id.sub);
                h.quality = v.findViewById(R.id.quality);
                h.logo = v.findViewById(R.id.logo);
                h.tile = v.findViewById(R.id.tile);
                v.setTag(h);
            } else {
                h = (Holder) v.getTag();
            }
            Channel c = shown.get(pos);
            h.num.setText(String.valueOf(numberOf(c, pos)));
            h.num.setVisibility(compact ? View.GONE : View.VISIBLE);
            bindTile(h.tile, c.name);
            List<Channel> copies = view.copies.get(c);
            if (copies != null) {
                android.text.SpannableString sp = new android.text.SpannableString(c.name + "  · " + copies.size() + " links");
                sp.setSpan(new android.text.style.ForegroundColorSpan(getResources().getColor(R.color.accent)),
                        c.name.length(), sp.length(), 0);
                h.name.setText(sp);
            } else {
                h.name.setText(c.name);
            }
            bindStar(h.star, c, pos);
            if (lib.onlineSet.contains(c)) {
                h.dot.setBackground(dot(0xFF4ADE80));
                h.dot.setVisibility(View.VISIBLE);
            } else {
                h.dot.setVisibility(View.INVISIBLE);
            }
            String sub = showSubtitles() ? subtitleOf(c) : "";
            h.sub.setText(sub);
            h.sub.setVisibility(sub.isEmpty() ? View.GONE : View.VISIBLE);
            boolean off = lib.offlineSet.contains(c);
            boolean drm = lib.protectedSet.contains(c);
            String tier = lib.tierOf.get(c);
            h.name.setTextColor(off || drm ? 0xFF8A6A6A : 0xFFFFFFFF);
            if (drm) {
                h.quality.setVisibility(View.VISIBLE);
                h.quality.setText("🔒 DRM");
                h.quality.setBackgroundResource(R.drawable.badge_drm);
                h.quality.setTextColor(0xFFFFB347);
            } else if (off) {
                h.quality.setVisibility(View.VISIBLE);
                h.quality.setText(lib.givenUpSet.contains(c) ? "DEAD" : "OFFLINE");
                h.quality.setBackgroundResource(R.drawable.badge_offline);
                h.quality.setTextColor(0xFFFF6B6B);
            } else if (tier == null) {
                h.quality.setVisibility(View.GONE);
            } else {
                boolean real = lib.measuredSet.contains(c);
                h.quality.setVisibility(View.VISIBLE);
                h.quality.setText(Quality.badge(tier));
                if (real) {
                    h.quality.setBackground(rounded(tierColor(tier), 6));
                    h.quality.setTextColor(0xFFFFFFFF);
                } else {
                    h.quality.setBackgroundResource(R.drawable.badge_guess);
                    h.quality.setTextColor(0xFF9AA4B2);
                }
            }
            ((LogoView) h.logo).setFallback(h.tile);
            LogoLoader.load(c.logo, h.logo);
            return v;
        }
    }
}
