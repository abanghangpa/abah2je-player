package com.zaa.player;

import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Main screen. Every saved playlist is loaded together: "All channels" shows everything and each
 * playlist is a folder in the left column. All heavy work (grouping, quality, offline, duplicates,
 * search) runs in the background via {@link Library}, so the screen stays smooth with huge lists.
 */
public class MainActivity extends MainSettings {
    static final long RELOCK_AFTER_MS = 10 * 60 * 1000L;
    static final long OFFLINE_RECHECK_MS = 60 * 60 * 1000L;
    static final long CHECK_EVERY_MS = 10 * 60 * 1000L;
    static final long SEARCH_DELAY_MS = 300;
    View scrim;
    android.widget.FrameLayout sideSlot, drawerSlot;
    final Runnable periodicCheck = new Runnable() {
        @Override
        public void run() {
            maybeAutoRefresh();
            checkOffline(false);
            handler.postDelayed(this, CHECK_EVERY_MS);
        }
    };
    static long pausedAt;
    private android.content.BroadcastReceiver clockSet;
    private final RemoteWatch remoteWatch = new RemoteWatch(this, this::unstickRemote);

    /** The remote looks trapped on a side button: move the highlight into the channel (or group) list so it frees up. */
    void unstickRemote() {
        View target = channelList != null && channelList.getCount() > 0 ? channelList
                : groupList != null && groupList.getCount() > 0 ? groupList : null;
        if (target != null && !target.hasFocus()) target.requestFocus();
    }
    final Runnable commitNumber = this::goToTypedNumber;
    final Map<String, View[]> navItems = new LinkedHashMap<>();
    final Runnable refreshContinue = () -> rebuildContinue();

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
            openPasted(search.getText().toString().trim());
        });
        findViewById(R.id.saveLink).setOnClickListener(v -> saveLinkDialog(search.getText().toString().trim()));
        search.setOnEditorActionListener((v, actionId, ev) -> {
            String t = search.getText().toString().trim();
            if (!looksLikeLink(t)) return false;
            openPasted(t);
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
            // remote: no swiping, so holding OK opens the channel's menu (favourite, hide, rename, delete)
            if (Tv.is(this)) {
                if (pos >= 0 && pos < shown.size()) channelSwipe(shown.get(pos));
            } else {
                toggleFavourite(pos);
            }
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
            if (savedInstanceState == null) {
                // nothing set up yet: sign in (the main way) or add your own playlist
                if (Managed.authMode()) showWelcome();
                else openSourceEditor(null);
            }
        } else {
            loadSources(sources, false, false);
        }
        clockSet = WrongClock.whenSet(this, this::onClockSet);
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
        inFront = true;
        if (Tv.is(this)) remoteWatch.resumed();
        if (unlocked && pausedAt > 0 && android.os.SystemClock.elapsedRealtime() - pausedAt > RELOCK_AFTER_MS) {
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
        inFront = false;
        if (Tv.is(this)) remoteWatch.paused();
        handler.removeCallbacks(periodicCheck);
        stopSweep(); // never competes with the player for bandwidth
        pausedAt = android.os.SystemClock.elapsedRealtime();
        final android.content.Context app = getApplicationContext();
        modelExec.execute(() -> StatusStore.get(app).save());
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        unregisterReceiver(clockSet);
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

    // =====================================================================================
    // Phone (upright) vs TV / landscape layout
    // =====================================================================================

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyLayoutMode();
    }

    void applyLayoutMode() {
        android.content.res.Configuration cfg = getResources().getConfiguration();
        boolean tv = Tv.is(this);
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

    void buildBars() {
        // phone: bottom bar
        bottomNav.removeAllViews();
        addNavItem("home", R.drawable.ic_home, "Home", () -> selectKey(KEY_ALL));
        addNavItem("fav", R.drawable.ic_star, "Favourites", () -> selectKey(KEY_FAV));
        addNavItem("theatre", R.drawable.ic_theatre, "Theatre", () -> openTheatre(null));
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
        addRailItem("r_theatre", R.drawable.ic_theatre, "Home Theatre", () -> openTheatre(null));
        addRailItem("r_playlists", R.drawable.ic_playlists, "Playlists", this::showPlaylists);
        View spacer = new View(this);
        rail.addView(spacer, new android.widget.LinearLayout.LayoutParams(1, 0, 1f));
        addRailItem("r_settings", R.drawable.ic_settings, "Settings", this::showSettings);
        for (String id : new String[]{"theatre", "r_theatre"}) {
            navItems.get(id)[2].setOnLongClickListener(v -> {
                askLockTheatre();
                return true;
            });
        }
    }

    void addNavItem(String id, int icon, String label, final Runnable action) {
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

    void addRailItem(String id, int icon, String label, final Runnable action) {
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
    void updateNavState() {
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
    void selectKey(String key) {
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

    void hideKeyboard() {
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(search.getWindowToken(), 0);
    }

    void openDrawer() {
        if (!compact) return;
        scrim.setVisibility(View.VISIBLE);
        drawerSlot.setVisibility(View.VISIBLE);
        drawerSlot.setTranslationX(-drawerSlot.getLayoutParams().width);
        drawerSlot.animate().translationX(0).setDuration(180).start();
        int pos = groupKeys.indexOf(selectedKey);
        if (pos >= 0) groupList.setSelection(Math.max(0, pos - 2));
        groupList.requestFocus();
    }

    void closeDrawer() {
        if (!compact || drawerSlot.getVisibility() != View.VISIBLE) return;
        scrim.setVisibility(View.GONE);
        drawerSlot.animate().translationX(-drawerSlot.getWidth()).setDuration(150)
                .withEndAction(() -> drawerSlot.setVisibility(View.GONE)).start();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (Tv.is(this)) remoteWatch.windowFocus(hasFocus);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (Tv.is(this)) remoteWatch.key(event);
        return super.dispatchKeyEvent(event);
    }

    long backPressedAt;

    @Override
    public void onBackPressed() {
        if (compact && drawerSlot.getVisibility() == View.VISIBLE) {
            closeDrawer();
            return;
        }
        if (Tv.is(this)) {
            // remote: Back first clears a search, and one stray press doesn't close the app
            if (search.getText().length() > 0) {
                search.setText("");
                hideKeyboard();
                channelList.requestFocus();
                return;
            }
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - backPressedAt > 2500) {
                backPressedAt = now;
                Toast.makeText(this, "Press Back again to exit", Toast.LENGTH_SHORT).show();
                return;
            }
        }
        super.onBackPressed();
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
            int pos = channelList.getSelectedItemPosition();
            if (Tv.is(this)) {
                if (pos >= 0 && pos < shown.size()) channelSwipe(shown.get(pos));
            } else {
                toggleFavourite(pos);
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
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
        if (requestCode != REQ_SOURCE) return;
        boolean fromWelcome = editorFromWelcome;
        editorFromWelcome = false;
        if (resultCode != RESULT_OK) {
            // backed out of "Use my own playlist" with still nothing set up: back to the welcome screen
            if (fromWelcome && Store.sources(this).isEmpty()) showWelcome();
            return;
        }
        reloadEverything();
    }
}
