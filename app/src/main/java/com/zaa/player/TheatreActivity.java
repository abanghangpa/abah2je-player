package com.zaa.player;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.GridView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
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
 * Home Theatre: movies and shows from the viewer's own Stremio add-on (such as AIOStreams), kept apart
 * from the TV channels. The add-on is read by {@link Stremio}; {@link PlayerTheatre} plays what's picked.
 */
public class TheatreActivity extends Activity {
    /** An add-on link to set up straight away (pasted on another screen). */
    static final String EXTRA_LINK = "link";
    private static final int MAX_ITEMS = 2000;

    private EditText search, linkBox;
    private LinearLayout chips;
    private TextView status, setupStatus, saveButton;
    private GridView grid;
    private View setup, browse;

    private final ExecutorService exec = Executors.newFixedThreadPool(3);
    private Stremio.Addon addon;
    /** The selected chip: a catalog, or null for Continue watching / search results. */
    private Stremio.Catalog catalog;
    private String genre, searching;
    private boolean continuing;
    private final List<Object> rows = new ArrayList<>(); // Stremio.Item or TheatreStore.Watched
    private final Set<String> have = new HashSet<>();
    private final Adapter adapter = new Adapter();
    /** Bumped when something else is shown, so late answers are dropped. */
    private int token;
    private boolean loadingMore, noMore;
    /** Items the catalog has sent, for "skip" (some are left out as repeats). */
    private int received;
    /** A show's episodes are being fetched, or a menu is about to open: ignore more presses. */
    private boolean opening;
    private android.content.BroadcastReceiver clockSet;

    /** TV: how long the highlight rests on a poster before its synopsis is fetched (when the catalog had none). */
    private static final long ABOUT_DELAY_MS = 400;
    private TextView aboutName, aboutFacts, aboutText;
    /** Synopses fetched one by one ("type|id" -> what was found, blank when there's none). */
    private final Map<String, Stremio.Item> abouts = new HashMap<>();
    private final Runnable fetchAbout = this::fetchAbout;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.activity_theatre);
        LogoLoader.init(getApplicationContext());
        search = findViewById(R.id.theatreSearch);
        linkBox = findViewById(R.id.theatreLink);
        chips = findViewById(R.id.theatreChips);
        status = findViewById(R.id.theatreStatus);
        setupStatus = findViewById(R.id.theatreSetupStatus);
        saveButton = findViewById(R.id.theatreSave);
        grid = findViewById(R.id.theatreGrid);
        setup = findViewById(R.id.theatreSetup);
        browse = findViewById(R.id.theatreBrowse);

        aboutName = findViewById(R.id.aboutName);
        aboutFacts = findViewById(R.id.aboutFacts);
        aboutText = findViewById(R.id.aboutText);
        if (Tv.is(this)) { // the synopsis of the poster the remote is on
            findViewById(R.id.theatreAbout).setVisibility(View.VISIBLE);
            // as many whole lines as fit, then "…"
            aboutText.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                final int fit = Math.max(1, (b - t) / aboutText.getLineHeight());
                if (fit != aboutText.getMaxLines()) aboutText.post(() -> aboutText.setMaxLines(fit));
            });
            grid.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
                @Override public void onItemSelected(android.widget.AdapterView<?> p, View v, int pos, long id) { showAbout(); }
                @Override public void onNothingSelected(android.widget.AdapterView<?> p) { showAbout(); }
            });
            adapter.registerDataSetObserver(new android.database.DataSetObserver() {
                @Override public void onChanged() { grid.post(() -> showAbout()); } // other titles in the same places
            });
        }

        findViewById(R.id.theatreBack).setOnClickListener(v -> finish());
        findViewById(R.id.theatreSettings).setOnClickListener(v -> showAddonMenu());
        findViewById(R.id.theatreOpenSetup).setOnClickListener(v -> openSetupPage());
        saveButton.setOnClickListener(v -> tryLink(linkBox.getText().toString()));
        linkBox.setOnEditorActionListener((v, action, ev) -> {
            tryLink(linkBox.getText().toString());
            return true;
        });
        search.setOnEditorActionListener((v, action, ev) -> {
            if (ev != null && ev.getAction() != android.view.KeyEvent.ACTION_DOWN) return true;
            startSearch(search.getText().toString().trim());
            return true;
        });
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((p, v, pos, id) -> open(rows.get(pos)));
        grid.setOnItemLongClickListener((p, v, pos, id) -> {
            if (!(rows.get(pos) instanceof TheatreStore.Watched)) return false;
            askForget((TheatreStore.Watched) rows.get(pos));
            return true;
        });
        grid.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView v, int s) {}

            @Override
            public void onScroll(AbsListView v, int first, int visible, int total) {
                if (total > 0 && first + visible >= total - 12) loadMore();
            }
        });

        String given = getIntent().getStringExtra(EXTRA_LINK);
        clockSet = WrongClock.whenSet(this, this::onClockSet);
        if (given != null) {
            showSetup(true);
            linkBox.setText(given);
            tryLink(given);
        } else {
            startOver();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        opening = false;
        if (Torrents.on(this) && Torrents.refusal(this) == null) {
            final android.content.Context app = getApplicationContext();
            TorrentEngine.warm(() -> Torrents.on(app) ? Torrents.refusal(app) : "off");
        }
        if (addon == null) return;
        // back from the player: the place in what was watched has changed
        if (continuing && TheatreStore.watched(this).isEmpty()) {
            buildChips();
            showFirst();
        } else {
            if (continuing) showContinue();
            buildChips();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        TorrentEngine.cool(); // (a film that's opening keeps it)
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        unregisterReceiver(clockSet);
        exec.shutdownNow();
    }

    @Override
    public void onBackPressed() {
        if (setup.getVisibility() == View.VISIBLE && addon != null) { // changing the add-on: never mind
            showSetup(false);
        } else if (searching != null) {
            search.setText("");
            showFirst();
        } else {
            super.onBackPressed();
        }
    }

    // ---------------------------------------------------------------- the add-on

    private void showSetup(boolean on) {
        setup.setVisibility(on ? View.VISIBLE : View.GONE);
        browse.setVisibility(on ? View.GONE : View.VISIBLE);
        findViewById(R.id.theatreSettings).setVisibility(on ? View.GONE : View.VISIBLE);
        if (on) (Tv.is(this) ? findViewById(R.id.theatreOpenSetup) : linkBox).requestFocus();
    }

    private void openSetupPage() {
        // the add-on's own setup page when there's one to change
        String link = TheatreStore.link(this);
        String page = link != null ? Stremio.baseOf(link) + "/configure" : Stremio.AIOSTREAMS_SETUP;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(page)));
        } catch (Exception e) {
            // (an existing add-on's page address holds its login, so only the public page is shown)
            setupStatus.setText("There's no browser here. On your phone or computer, open:\n" + Stremio.AIOSTREAMS_SETUP);
        }
    }

    /** Checks a pasted link by reading the add-on, and keeps it when it can be used. */
    private void tryLink(String text) {
        final String link = Stremio.manifestLink(text);
        if (link == null) {
            setupStatus.setText("That isn't an add-on link. It ends in /manifest.json");
            return;
        }
        hideKeyboard(linkBox);
        saveButton.setEnabled(false);
        setupStatus.setText("Checking the add-on…");
        exec.execute(() -> {
            Stremio.Addon got = null;
            String problem = null;
            try {
                got = Stremio.load(link);
                if (got.needsSetup) {
                    problem = got.name + " isn't set up yet. Open its setup page, choose your services, save, "
                            + "then copy your own manifest link: this one is the same for everybody.";
                } else if (!got.streams) {
                    problem = got.name + " doesn't give links to play.";
                }
            } catch (Exception e) {
                problem = "Couldn't read the add-on: " + reason(e);
            }
            final Stremio.Addon ok = got;
            final String why = problem;
            ui(() -> {
                saveButton.setEnabled(true);
                setupStatus.setText(why == null ? "" : why);
                if (why != null) return;
                TheatreStore.setLink(this, link);
                linkBox.setText("");
                AppLog.i("theatre", "add-on set: " + ok.name);
                showSetup(false);
                useAddon(ok);
            });
        });
    }

    /** Opens the viewer's own add-on, else the one that comes with their access code, else the setup. */
    private void startOver() {
        if (TheatreStore.link(this) == null && !Managed.isSignedIn(this)) {
            token++;
            showSetup(true);
        } else {
            showSetup(false);
            loadAddon();
        }
    }

    /** The preloaded add-on: asked for each time, so a changed or withdrawn one takes effect. */
    private String preloadedLink() {
        try {
            String link = Managed.theatreManifest(this);
            TheatreStore.setPreloaded(this, link);
            return link;
        } catch (java.io.IOException e) {
            return TheatreStore.preloaded(this); // the Worker can't be reached: the last one still works
        }
    }

    /** The clock was set: what couldn't be loaded with the wrong one is tried again. */
    private void onClockSet() {
        if (WrongClock.behind() || setup.getVisibility() == View.VISIBLE) return;
        if (addon == null) loadAddon();
        else if (catalog != null && rows.isEmpty() && !loadingMore) showCatalog(catalog, genre);
    }

    private void loadAddon() {
        chips.removeAllViews();
        final int mine = ++token;
        status.setText("Loading…");
        final String own = TheatreStore.link(this);
        exec.execute(() -> {
            Stremio.Addon got = null;
            String why = null;
            boolean none = false;
            try {
                String link = own != null ? own : preloadedLink();
                none = link == null;
                if (!none) got = Stremio.load(link);
                if (got != null && (got.needsSetup || !got.streams)) {
                    got = null;
                    why = "it isn't set up to give links";
                }
            } catch (Exception e) {
                why = reason(e);
            }
            final Stremio.Addon ok = got;
            final String problem = why;
            final boolean nothing = none;
            ui(() -> {
                if (mine != token) return;
                if (nothing) {
                    status.setText("");
                    showSetup(true); // no preloaded add-on for this code: set up your own
                } else if (ok == null) {
                    status.setText(WrongClock.behind() ? clockText() : "Couldn't reach the add-on: " + problem);
                    addChip("Try again", false, v -> loadAddon());
                } else {
                    useAddon(ok);
                }
            });
        });
    }

    private void useAddon(Stremio.Addon a) {
        addon = a;
        search.setText("");
        showFirst();
        grid.requestFocus();
    }

    private void showAddonMenu() {
        boolean own = TheatreStore.link(this) != null;
        String torrents = !Torrents.on(this) ? "off" : Torrents.onMobileData(this) ? "on, mobile data too" : "on, Wi-Fi only";
        final boolean find = TheatreStore.onlineSubtitles(this);
        String subtitles = "Find subtitles online: " + (find ? "automatic" : "only when I ask");
        String[] items = own
                ? new String[]{"Torrents: " + torrents, subtitles, "Change the add-on link", "Open the add-on's setup page", "Remove the add-on"}
                : new String[]{"Torrents: " + torrents, subtitles, "Use my own add-on"};
        new TvDialog(this)
                .setTitle(own ? (addon != null ? addon.name : "Add-on") : "Preloaded add-on")
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        Torrents.showMenu(this);
                    } else if (which == 1) {
                        TheatreStore.setOnlineSubtitles(this, !find);
                        toast(!find ? "When a film has none in English, OpenSubtitles is asked for it"
                                : "Subtitles are only looked for from the player's captions menu");
                    } else if (which == 2) {
                        setupStatus.setText("");
                        showSetup(true);
                    } else if (which == 3) {
                        setupStatus.setText("");
                        openSetupPage();
                        if (setupStatus.length() > 0) toast(setupStatus.getText().toString());
                    } else {
                        TheatreStore.setLink(this, null);
                        addon = null;
                        setupStatus.setText("");
                        startOver();
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    // ---------------------------------------------------------------- browsing

    private void buildChips() {
        chips.removeAllViews();
        if (!TheatreStore.watched(this).isEmpty()) {
            addChip("Continue watching", continuing, v -> {
                showContinue();
                buildChips();
            });
        }
        for (final Stremio.Catalog each : addon.catalogs) {
            if (!each.browse) continue;
            addChip(each.name + " · " + typeName(each.type), each == catalog, v -> showCatalog(each, null));
        }
        final Stremio.Catalog c = catalog;
        if (c != null && !c.genres.isEmpty()) { // last, so the catalogs stay side by side
            addChip((genre != null ? genre : c.genreRequired ? c.genres.get(0) : "All genres") + " ▾", false,
                    v -> pickGenre(c));
        }
    }

    private void addChip(String text, boolean on, View.OnClickListener click) {
        float d = getResources().getDisplayMetrics().density;
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(14);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        t.setTextColor(on ? getResources().getColor(R.color.on_accent) : 0xFFFFFFFF);
        t.setBackgroundResource(R.drawable.chip_bg);
        t.setActivated(on);
        t.setGravity(android.view.Gravity.CENTER);
        t.setMinHeight((int) (40 * d));
        t.setPadding((int) (16 * d), 0, (int) (16 * d), 0);
        t.setFocusable(true);
        t.setClickable(true);
        t.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.rightMargin = (int) (8 * d);
        chips.addView(t, lp);
    }

    static String typeName(String type) {
        switch (type) {
            case "movie": return "Movies";
            case "series": return "Shows";
            case "tv": return "TV";
            default: return type.isEmpty() ? "" : type.substring(0, 1).toUpperCase(Locale.ROOT) + type.substring(1);
        }
    }

    private void showFirst() {
        if (!TheatreStore.watched(this).isEmpty()) {
            showContinue();
            buildChips();
            return;
        }
        for (Stremio.Catalog c : addon.catalogs) {
            if (c.browse) {
                showCatalog(c, null);
                return;
            }
        }
        clear();
        buildChips();
        status.setText("Search for a movie or show above.");
    }

    private void clear() {
        token++;
        catalog = null;
        genre = null;
        searching = null;
        continuing = false;
        loadingMore = false;
        noMore = true;
        received = 0;
        rows.clear();
        have.clear();
        adapter.notifyDataSetChanged();
        status.setText("");
    }

    private void showContinue() {
        clear();
        continuing = true;
        rows.addAll(TheatreStore.watched(this));
        adapter.notifyDataSetChanged();
    }

    private void showCatalog(Stremio.Catalog c, String g) {
        clear();
        catalog = c;
        genre = g;
        noMore = false;
        buildChips();
        grid.setSelection(0);
        loadMore();
    }

    private void pickGenre(final Stremio.Catalog c) {
        final List<String> names = new ArrayList<>(c.genres);
        if (!c.genreRequired) names.add(0, "All genres");
        new TvDialog(this)
                .setTitle("Genre")
                .setItems(names.toArray(new String[0]),
                        (d, i) -> showCatalog(c, i == 0 && !c.genreRequired ? null : names.get(i)))
                .setNegativeButton("Close", null)
                .show();
    }

    /** The next page of the open catalog. */
    private void loadMore() {
        final Stremio.Catalog c = catalog;
        if (c == null || loadingMore || noMore || rows.size() >= MAX_ITEMS) return;
        loadingMore = true;
        final int mine = token, skip = received;
        final String g = genre;
        if (skip == 0) status.setText("Loading…");
        exec.execute(() -> {
            List<Stremio.Item> got = null;
            String why = null;
            try {
                got = Stremio.catalog(c, g, null, skip);
            } catch (Exception e) {
                why = reason(e);
            }
            final List<Stremio.Item> page = got;
            final String problem = why;
            ui(() -> {
                if (mine != token) return;
                loadingMore = false;
                if (page == null) {
                    noMore = true; // pick the catalog again to retry
                    status.setText(WrongClock.behind() ? clockText() : "Couldn't load " + (skip == 0 ? "this list: " : "more: ") + problem);
                    return;
                }
                received += page.size();
                int added = add(page);
                if (!c.skip || added == 0) noMore = true;
                status.setText(rows.isEmpty() ? "Nothing here." : "");
            });
        });
    }

    private int add(List<Stremio.Item> items) {
        int n = 0;
        for (Stremio.Item it : items) {
            if (!have.add(it.type + "|" + it.id)) continue;
            rows.add(it);
            n++;
        }
        adapter.notifyDataSetChanged();
        return n;
    }

    private void startSearch(final String q) {
        if (addon == null) return;
        hideKeyboard(search);
        if (q.isEmpty()) {
            if (searching != null) showFirst();
            return;
        }
        clear();
        searching = q;
        buildChips();
        final List<Stremio.Catalog> where = new ArrayList<>();
        for (Stremio.Catalog c : addon.catalogs) if (c.search) where.add(c);
        if (where.isEmpty()) {
            status.setText("This add-on can't be searched.");
            return;
        }
        status.setText("Searching for \"" + q + "\"…");
        grid.requestFocus();
        final int mine = token;
        final int[] left = {where.size()};
        final String[] failure = {null};
        for (final Stremio.Catalog c : where) {
            exec.execute(() -> {
                List<Stremio.Item> got = new ArrayList<>();
                String why = null;
                try {
                    got = Stremio.catalog(c, null, q, 0);
                } catch (Exception e) {
                    why = reason(e);
                }
                final List<Stremio.Item> found = got;
                final String problem = why;
                ui(() -> {
                    if (mine != token) return;
                    left[0]--;
                    if (problem != null) failure[0] = problem;
                    add(found);
                    if (left[0] > 0) return;
                    status.setText(!rows.isEmpty() ? "Results for \"" + q + "\""
                            : failure[0] != null ? "Couldn't search: " + failure[0] : "Nothing found for \"" + q + "\"");
                });
            });
        }
    }

    /** Fills the panel beside the posters for the one the remote is on. */
    private void showAbout() {
        grid.removeCallbacks(fetchAbout);
        int pos = grid.getSelectedItemPosition();
        Object row = pos >= 0 && pos < rows.size() ? rows.get(pos) : null;
        String name = "", type = "", year = "", facts = "", about = "", key = "";
        if (row instanceof TheatreStore.Watched) {
            TheatreStore.Watched w = (TheatreStore.Watched) row;
            name = w.name;
            type = w.type;
            key = w.type + "|" + w.id;
        } else if (row != null) {
            Stremio.Item it = (Stremio.Item) row;
            name = it.name;
            type = it.type;
            year = it.year;
            facts = it.facts;
            about = it.about;
            key = it.type + "|" + it.id;
        }
        Stremio.Item more = abouts.get(key);
        if (about.isEmpty() && more != null) {
            about = more.about;
            if (facts.isEmpty()) facts = more.facts;
            if (year.isEmpty()) year = more.year;
        }
        String line = year.isEmpty() ? (row == null ? "" : typeName(type)) : year;
        if (!facts.isEmpty()) line += (line.isEmpty() ? "" : " · ") + facts;
        aboutName.setText(name);
        aboutFacts.setText(line);
        aboutText.setText(about);
        if (row != null && about.isEmpty() && more == null) grid.postDelayed(fetchAbout, ABOUT_DELAY_MS);
    }

    private void fetchAbout() {
        int pos = grid.getSelectedItemPosition();
        if (addon == null || pos < 0 || pos >= rows.size()) return;
        Object row = rows.get(pos);
        boolean seen = row instanceof TheatreStore.Watched;
        final String type = seen ? ((TheatreStore.Watched) row).type : ((Stremio.Item) row).type;
        final String id = seen ? ((TheatreStore.Watched) row).id : ((Stremio.Item) row).id;
        final Stremio.Addon a = addon;
        exec.execute(() -> {
            Stremio.Item got;
            try {
                got = Stremio.details(a, type, id);
            } catch (Exception e) {
                return; // asked again the next time the highlight is on it
            }
            final Stremio.Item found = got != null ? got : new Stremio.Item(); // blank: nobody knows it
            ui(() -> {
                abouts.put(type + "|" + id, found);
                showAbout();
            });
        });
    }

    private void askForget(final TheatreStore.Watched w) {
        new TvDialog(this)
                .setTitle(w.name)
                .setMessage("Remove from Continue watching?")
                .setPositiveButton("Remove", (d, which) -> {
                    TheatreStore.forget(this, w.type, w.id);
                    if (TheatreStore.watched(this).isEmpty()) {
                        showFirst();
                    } else {
                        showContinue();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---------------------------------------------------------------- playing

    private void open(Object row) {
        if (opening || addon == null) return;
        if (row instanceof TheatreStore.Watched) {
            TheatreStore.Watched w = (TheatreStore.Watched) row;
            Stremio.Item it = new Stremio.Item();
            it.type = w.type;
            it.id = w.id;
            it.name = w.name;
            it.poster = w.poster;
            it.videoId = w.videoId;
            if (w.label.isEmpty()) playSingle(it);
            else loadShow(it, w);
            return;
        }
        Stremio.Item it = (Stremio.Item) row;
        if (!it.mayHaveEpisodes()) {
            playSingle(it);
            return;
        }
        TheatreStore.Watched before = null;
        for (TheatreStore.Watched w : TheatreStore.watched(this)) {
            if (w.id.equals(it.id) && w.type.equals(it.type)) before = w;
        }
        final TheatreStore.Watched last = before;
        if (last == null || last.label.isEmpty()) {
            loadShow(it, null);
            return;
        }
        new TvDialog(this)
                .setTitle(it.name)
                .setItems(new String[]{"▶ Continue " + last.label, "All episodes"},
                        (d, which) -> loadShow(it, which == 0 ? last : null))
                .setNegativeButton("Close", null)
                .show();
    }

    private void playSingle(Stremio.Item it) {
        TheatreStore.Watched w = watchedFor(it, it.videoId, "");
        Map<String, TheatreStore.Watched> queued = new HashMap<>();
        List<Channel> one = new ArrayList<>();
        String title = it.title();
        one.add(row(title, w, typeName(it.type), queued));
        play(one, 0, queued);
    }

    /** Fetches the episodes, then plays the one being continued, or asks which. */
    private void loadShow(final Stremio.Item it, final TheatreStore.Watched from) {
        opening = true;
        toast("Loading episodes…");
        final Stremio.Addon a = addon;
        exec.execute(() -> {
            List<Stremio.Video> got = null;
            String why = null;
            try {
                got = Stremio.episodes(a, it);
            } catch (Exception e) {
                why = reason(e);
            }
            final List<Stremio.Video> all = got;
            final String problem = why;
            ui(() -> {
                opening = false;
                if (all == null) {
                    toast("Couldn't load the episodes: " + problem);
                } else if (all.isEmpty()) {
                    playSingle(it); // not a show after all
                } else {
                    if (from != null) {
                        for (Stremio.Video v : all) {
                            if (v.id.equals(from.videoId)) {
                                playEpisode(it, all, v);
                                return;
                            }
                        }
                    }
                    pickSeason(it, all);
                }
            });
        });
    }

    private void pickSeason(final Stremio.Item it, final List<Stremio.Video> all) {
        final Map<Integer, List<Stremio.Video>> seasons = new LinkedHashMap<>();
        for (Stremio.Video v : all) {
            List<Stremio.Video> l = seasons.get(v.season);
            if (l == null) {
                l = new ArrayList<>();
                seasons.put(v.season, l);
            }
            l.add(v);
        }
        final List<Integer> numbers = new ArrayList<>(seasons.keySet());
        if (numbers.size() == 1) {
            pickEpisode(it, all, all, null);
            return;
        }
        String[] labels = new String[numbers.size()];
        for (int i = 0; i < labels.length; i++) {
            int n = seasons.get(numbers.get(i)).size();
            labels[i] = (numbers.get(i) == 0 ? "Specials" : "Season " + numbers.get(i))
                    + "  ·  " + n + (n == 1 ? " episode" : " episodes");
        }
        new TvDialog(this)
                .setTitle(it.title())
                .setItems(labels, (d, i) -> pickEpisode(it, all, seasons.get(numbers.get(i)), () -> pickSeason(it, all)))
                .setNegativeButton("Close", null)
                .show();
    }

    private void pickEpisode(final Stremio.Item it, final List<Stremio.Video> all, final List<Stremio.Video> season,
                             final Runnable back) {
        String[] labels = new String[season.size()];
        for (int i = 0; i < labels.length; i++) {
            Stremio.Video v = season.get(i);
            labels[i] = v.episode + ".  " + (v.title.isEmpty() ? "Episode " + v.episode : v.title)
                    + (isOut(v) ? "" : "  ·  not out yet");
        }
        new TvDialog(this)
                .setTitle(it.name + (back == null ? "" : season.get(0).season == 0 ? " · Specials"
                        : " · Season " + season.get(0).season))
                .setItems(labels, (d, i) -> playEpisode(it, all, season.get(i)))
                .setNegativeButton(back == null ? "Close" : "Back", back == null ? null : (d, w) -> back.run())
                .show();
    }

    /** Release times are "2008-01-21T05:00:00.000Z": they compare as text. */
    private static boolean isOut(Stremio.Video v) {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US);
        f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        return v.released.compareTo(f.format(new java.util.Date())) <= 0;
    }

    /** The player gets every episode that's out, so ▲/▼ and "next episode" carry on across seasons. */
    private void playEpisode(Stremio.Item it, List<Stremio.Video> all, Stremio.Video pick) {
        Map<String, TheatreStore.Watched> queued = new HashMap<>();
        List<Channel> list = new ArrayList<>();
        int at = 0;
        for (Stremio.Video v : all) {
            if (v != pick && !isOut(v)) continue;
            if (v == pick) at = list.size();
            String name = Stremio.episodeName(it.name, v);
            list.add(row(name, watchedFor(it, v.id, name.substring(it.name.length()).trim()), "Shows", queued));
        }
        play(list, at, queued);
    }

    private TheatreStore.Watched watchedFor(Stremio.Item it, String videoId, String label) {
        TheatreStore.Watched w = new TheatreStore.Watched();
        w.type = it.type;
        w.id = it.id;
        w.name = it.name;
        w.poster = it.poster;
        w.videoId = videoId;
        w.label = label;
        return w;
    }

    private Channel row(String title, TheatreStore.Watched w, String group, Map<String, TheatreStore.Watched> queued) {
        String ref = Stremio.streamRef(addon.base, w.type, w.videoId);
        queued.put(ref, w);
        return new Channel(title, ref, group, w.poster, null, Collections.<String, String>emptyMap());
    }

    private void play(List<Channel> list, int index, Map<String, TheatreStore.Watched> queued) {
        opening = true; // until we're back
        TheatreStore.queued = queued;
        PlaybackQueue.list = list;
        PlaybackQueue.index = index;
        // nothing here belongs to a playlist, so channels with the same name are never mixed in
        PlaybackQueue.numbers = null;
        PlaybackQueue.sourceIdOf = new IdentityHashMap<>();
        PlaybackQueue.sourcesById = new HashMap<>();
        PlaybackQueue.allChannels = new ArrayList<>();
        PlaybackQueue.copiesIndex = new HashMap<>();
        PlaybackQueue.versionsIndex = new HashMap<>();
        startActivity(new Intent(this, PlayerActivity.class));
    }

    // ---------------------------------------------------------------- helpers

    private void ui(final Runnable r) {
        runOnUiThread(() -> {
            if (!isFinishing() && !isDestroyed()) r.run();
        });
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    private static String clockText() {
        return "Waiting for this device's clock (it says " + WrongClock.today() + "). This loads by itself once it's set.";
    }

    private static String reason(Exception e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    private void hideKeyboard(View v) {
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
    }

    private final class Adapter extends BaseAdapter {
        @Override public int getCount() { return rows.size(); }
        @Override public Object getItem(int p) { return rows.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override
        public View getView(int pos, View old, ViewGroup parent) {
            View v = old != null ? old
                    : LayoutInflater.from(TheatreActivity.this).inflate(R.layout.item_poster, parent, false);
            Object row = rows.get(pos);
            String name, sub, poster;
            int progress = -1;
            if (row instanceof TheatreStore.Watched) {
                TheatreStore.Watched w = (TheatreStore.Watched) row;
                name = w.name;
                sub = w.label;
                poster = w.poster;
                if (w.durMs > 0) progress = (int) (1000 * w.posMs / w.durMs);
            } else {
                Stremio.Item it = (Stremio.Item) row;
                name = it.name;
                sub = (it.year.isEmpty() ? "" : it.year + " · ") + typeName(it.type);
                poster = it.poster;
            }
            ((TextView) v.findViewById(R.id.posterName)).setText(name);
            ((TextView) v.findViewById(R.id.posterSub)).setText(sub);
            TextView letter = v.findViewById(R.id.posterLetter);
            letter.setText(name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(Locale.ROOT));
            LogoView image = v.findViewById(R.id.posterImage);
            image.setFallback(letter);
            if (!java.util.Objects.equals(poster, image.getTag()) || image.getDrawable() == null) {
                LogoLoader.load(poster, image);
            }
            ProgressBar bar = v.findViewById(R.id.posterProgress);
            bar.setVisibility(progress >= 0 ? View.VISIBLE : View.GONE);
            if (progress >= 0) bar.setProgress(progress);
            return v;
        }
    }
}
