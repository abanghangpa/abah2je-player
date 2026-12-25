package com.zaa.player;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.SectionIndexer;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Main screen: shared state (fields, constants, list adapters) and small helpers.
 * Part of {@link MainActivity}, split into layers to keep each file small: MainBase -> MainLibrary -> MainGroups -> MainOffline -> MainWatching -> MainRowActions -> MainParental -> MainSetupShare -> MainSettings -> MainActivity.
 */
abstract class MainBase extends Activity {

    static final int REQ_SOURCE = 1;
    static final int REQ_IMPORT = 2;
    static final String KEY_FAV = Library.KEY_FAV;
    static final String KEY_ALL = Library.KEY_ALL;
    static final String KEY_RECENT = Library.KEY_RECENT;
    static final String P_PREFIX = Library.P_PREFIX;
    static final String F_PREFIX = Library.F_PREFIX;
    static final String G_PREFIX = Library.G_PREFIX;   // smaller views are filtered instantly

    ListView groupList, channelList;
    EditText search;
    TextView sourceTitle, status;
    ProgressBar progress;
    // phone held upright: one column, groups in a slide-out panel
    TextView groupButton;
    boolean compact;

    final ExecutorService exec = Executors.newSingleThreadExecutor();      // playlist loading
    final ExecutorService modelExec = Executors.newSingleThreadExecutor(); // building the model
    final ExecutorService filterExec = Executors.newSingleThreadExecutor();
    final ExecutorService probeExec = Executors.newFixedThreadPool(4);
    final Handler handler = new Handler(Looper.getMainLooper());
    int loadToken, modelToken, filterToken;
    int loadingCount;
    boolean building;
    final Runnable runFilter = () -> requestFilter(false);

    // ----- data -----
    List<Source> sources = new ArrayList<>();
    final Map<String, Source> sourcesById = new HashMap<>();
    final Map<String, List<Channel>> channelsBySource = new LinkedHashMap<>();
    Library lib = Library.empty();
    Library.View view = new Library.View();

    // ----- sidebar -----
    final List<String> groupKeys = new ArrayList<>();
    String selectedKey = KEY_ALL;
    boolean resumeLastPending;
    // PIN lock: locked groups stay out of everything until the PIN is entered (relocks after 10 min away)
    static boolean unlocked;
    // typing digits in the channel list jumps to that channel number
    final StringBuilder numberTyped = new StringBuilder();
    List<String> recentSnapshot = new ArrayList<>();

    // ----- per-channel state -----
    Set<String> favs;
    int favCount;
    Map<String, Integer> measured = new HashMap<>();
    int statusVersion = -2;
    final ExecutorService eventLane = Executors.newFixedThreadPool(2);
    final ExecutorService normalLane = Executors.newFixedThreadPool(4);

    // ----- background sweep: checks every channel once, keeps "online" results -----
    /** The channel list is on screen. When it isn't (a film or channel is playing), channel checks wait. */
    volatile boolean inFront;
    static final int SWEEP_WORKERS = 6;   // 6 workers -> at most 10 checks/second
    final ExecutorService sweepExec = Executors.newFixedThreadPool(SWEEP_WORKERS + 1);
    final java.util.concurrent.atomic.AtomicBoolean sweeping = new java.util.concurrent.atomic.AtomicBoolean();
    final java.util.concurrent.atomic.AtomicInteger sweptNow = new java.util.concurrent.atomic.AtomicInteger();
    boolean sortAz;
    android.widget.ImageButton sortButton;
    // redesign: bars, chips, Continue watching, header
    android.widget.LinearLayout rail, bottomNav, chipRow, continueRow;
    View chipScroll, continueBox, headerLogo, clock;
    TextView screenChip;
    TextView playLink;
    View playLinkRow;
    /** Channel numbers that don't change with sorting: the playlist's own number, else its position there. */
    Map<Channel, Integer> chNumber = new java.util.IdentityHashMap<>();
    final ExecutorService frameExec = Executors.newSingleThreadExecutor();

    final GroupAdapter groupAdapter = new GroupAdapter();
    final ChannelAdapter channelAdapter = new ChannelAdapter();
    List<Channel> shown = new ArrayList<>();
    List<Channel> lastQueue;
    static final int[] TILE_COLORS = {0xFFE4572E, 0xFF3DA9FC, 0xFFFFC94D, 0xFF4ADE80,
            0xFFF472B6, 0xFFA78BFA, 0xFFFB923C, 0xFF2DD4BF};

    int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    android.graphics.drawable.GradientDrawable rounded(int color, float radiusDp) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    android.graphics.drawable.GradientDrawable dot(int color) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        g.setColor(color);
        return g;
    }

    static int tierColor(String tier) {
        if (Quality.UHD.equals(tier)) return 0xFF7B4FD6;
        if (Quality.FHD.equals(tier)) return 0xFF2E7D4F;
        if (Quality.HD.equals(tier)) return 0xFF2D6FA3;
        return 0xFF3A424D;
    }

    static int tileColorFor(String name) {
        int h = name == null ? 0 : name.hashCode();
        return TILE_COLORS[Math.abs(h % TILE_COLORS.length)];
    }

    static String initialOf(String name) {
        if (name == null) return "?";
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (Character.isLetterOrDigit(ch)) return String.valueOf(Character.toUpperCase(ch));
        }
        return "?";
    }

    /** Coloured letter tile shown when a channel has no logo (and behind logos that are loading). */
    void bindTile(TextView tile, String name) {
        tile.setText(initialOf(name));
        tile.setTextColor(tileColorFor(name));
        tile.setBackground(rounded(0xFF151A21, 11));
    }

    /** Phone: a star you can tap. TV: shown only for favourites (MENU / long-press toggles it). */
    void bindStar(ImageView star, final Channel c, final int pos) {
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

    // ---------- paste a link into search to play it ----------

    /** A web/stream address or a YouTube link (with or without http://). */
    static boolean looksLikeLink(String text) {
        String t = text == null ? "" : text.trim();
        if (t.isEmpty() || t.contains(" ")) return false;
        String l = t.toLowerCase(Locale.ROOT);
        return l.startsWith("http://") || l.startsWith("https://") || l.startsWith("rtmp://") || l.startsWith("rtsp://")
                || l.startsWith("udp://") || l.startsWith("stremio://") || l.startsWith("youtu.be/") || l.startsWith("youtube.com/")
                || l.startsWith("www.youtube.com/") || l.startsWith("m.youtube.com/");
    }

    /** A GitHub repo page or a playlist file (.m3u, .txt list): added as a playlist, not played as a stream. */
    static boolean isPlaylistPaste(String t) {
        String u = withScheme(t);
        return !YouTube.isYouTube(u) && (RepoLists.isRepoPage(u) || RepoLists.accountOf(u) != null || RepoLists.isPlaylistLink(u)
                || RepoLists.isTextLink(u)
                || WebFolders.isFolderLink(u));
    }

    static String withScheme(String t) {
        String l = t.toLowerCase(Locale.ROOT);
        return l.contains("://") ? t : "https://" + t;
    }

    static String nameOf(Source s) {
        return s.name == null || s.name.isEmpty() ? "playlist" : s.name;
    }

    // =====================================================================================
    // Adapters
    // =====================================================================================

    class GroupAdapter extends BaseAdapter {
        @Override public int getCount() { return groupKeys.size(); }
        @Override public Object getItem(int p) { return groupKeys.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override
        public View getView(int pos, View convertView, ViewGroup parent) {
            View v = convertView != null ? convertView
                    : LayoutInflater.from(MainBase.this).inflate(R.layout.item_group, parent, false);
            String key = groupKeys.get(pos);
            ((TextView) v.findViewById(R.id.text)).setText(groupLabel(key));
            ((TextView) v.findViewById(R.id.count)).setText(String.format(Locale.US, "%,d", groupCount(key)));
            return v;
        }
    }

    static class Holder {
        TextView num, name, quality, sub, tile;
        View dot;
        ImageView logo, star;
    }

    class ChannelAdapter extends BaseAdapter implements SectionIndexer {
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
                v = LayoutInflater.from(MainBase.this).inflate(R.layout.item_channel, parent, false);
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

    // Defined in the layers above; declared here so every layer can call them.
    abstract void updateNavState();
    abstract void selectKey(String key);
    abstract void updateContinueVisibility();
    abstract void rebuildContinue();
    abstract void rebuildNumbers();
    abstract int numberOf(Channel c, int fallbackPos);
    abstract void applyPendingFavourite();
    abstract void hideKeyboard();
    abstract boolean showSubtitles();
    abstract String subtitleOf(Channel c);
    abstract void rebuildGroups();
    /** The Worker turned the saved access code down: explain and offer to sign in again. */
    abstract void showAccessProblem(Managed.Check reason);
    abstract void requestFilter(boolean keepPosition);
    abstract void buildGroupKeys();
    abstract String sourceIdOfKey(String key);
    abstract String groupLabel(String key);
    abstract int groupCount(String key);
    abstract void checkOffline(boolean force);
    abstract void startSweep();
    abstract void prioritiseVisible();
    abstract boolean isFav(Channel c);
    abstract void openChannel(List<Channel> list, int pos);
    abstract void toggleFavourite(int pos);
    abstract void openTheatre(String link);
    abstract void lockRow(String key, String name);
    abstract void setLock(String key, String name, boolean lock);
    abstract void askPin(Runnable onSuccess);
    abstract void showSettings();
    abstract void openSourceEditor(String id);
}
