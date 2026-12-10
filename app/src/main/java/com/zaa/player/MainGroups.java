package com.zaa.player;

import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Main screen: the group sidebar (folders, chips, counts), header and channel numbering.
 * Part of {@link MainActivity}, split into layers to keep each file small: MainBase -> MainLibrary -> MainGroups -> MainOffline -> MainWatching -> MainRowActions -> MainParental -> MainSetupShare -> MainSettings -> MainActivity.
 */
abstract class MainGroups extends MainLibrary {
    static final String KEY_OFF = Library.KEY_OFF;
    static final String KEY_ON = Library.KEY_ON;
    static final String KEY_QF = Library.KEY_QF;
    static final String KEY_AZ = Library.KEY_AZ;
    static final String L_PREFIX = Library.L_PREFIX;
    static final String Q_PREFIX = Library.Q_PREFIX;
    static final String INDENT = "      ";
    String expandedSource = "";
    String expandedFolder = "";
    boolean qualityExpanded;
    boolean azExpanded;

    // =====================================================================================
    // Redesign: bottom bar (phone), icon rail (TV), section chips, Continue watching, header
    // =====================================================================================

    static final String[] CHIP_KEYS = {KEY_FAV, KEY_RECENT, KEY_ALL, KEY_ON, KEY_OFF, KEY_AZ, KEY_QF};
    static final String[] CHIP_LABELS = {"Favourites", "Recent", "All", "Online", "Offline", "A–Z", "Quality"};

    void refreshChips() {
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
    void updateHeader() {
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

    void updateScreenChip() {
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

    void rebuildNumbers() {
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

    int numberOf(Channel c, int fallbackPos) {
        Integer n = chNumber.get(c);
        return n != null ? n : fallbackPos + 1;
    }

    /** "☰  Malaysia · News  (12)  ▾" */
    void updateGroupButton() {
        if (groupButton == null) return;
        updateHeader();
        refreshChips();
        updateNavState();
        updateContinueVisibility();
    }

    /** In mixed views, show which playlist/group a channel comes from. */
    boolean showSubtitles() {
        return search.getText().length() > 0 || KEY_ALL.equals(selectedKey) || KEY_FAV.equals(selectedKey)
                || KEY_RECENT.equals(selectedKey) || KEY_OFF.equals(selectedKey) || KEY_ON.equals(selectedKey)
                || KEY_QF.equals(selectedKey)
                || KEY_AZ.equals(selectedKey) || selectedKey.startsWith(Q_PREFIX) || selectedKey.startsWith(L_PREFIX)
                || selectedKey.startsWith(P_PREFIX) || selectedKey.startsWith(F_PREFIX);
    }

    String subtitleOf(Channel c) {
        String g = c.group == null ? "" : c.group;
        if (sources.size() > 1) {
            Source s = sourcesById.get(lib.sourceIdOf.get(c));
            if (s != null && s.name != null && !s.name.isEmpty()) return g.isEmpty() ? s.name : s.name + " · " + g;
        }
        return g;
    }

    // =====================================================================================
    // Building the model (background)
    // =====================================================================================

    /** Rebuilds groups, quality, offline and duplicates in the background, then refreshes the screen. */
    void rebuildGroups() {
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

    // =====================================================================================
    // Sidebar
    // =====================================================================================

    boolean showPlaylistRows() {
        return sources.size() > 1;
    }

    void buildGroupKeys() {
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

    String parentKey(String key) {
        if (key.startsWith(Q_PREFIX)) return KEY_QF;
        if (key.startsWith(L_PREFIX)) return KEY_AZ;
        String p = lib.parentOf.get(key);
        if (p != null && p.startsWith(P_PREFIX) && !showPlaylistRows()) return null;
        return p;
    }

    boolean isFolder(String key) {
        return KEY_QF.equals(key) || KEY_AZ.equals(key) || key.startsWith(F_PREFIX) || key.startsWith(P_PREFIX);
    }

    int depth(String key) {
        if (key.startsWith(Q_PREFIX) || key.startsWith(L_PREFIX)) return 1;
        int d = 0;
        String p = parentKey(key);
        while (p != null) {
            d++;
            p = parentKey(p);
        }
        return d;
    }

    void toggleFolder(String key) {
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

    String sourceIdOfKey(String key) {
        if (key.startsWith(P_PREFIX)) return key.substring(P_PREFIX.length());
        if (key.startsWith(F_PREFIX) || key.startsWith(G_PREFIX)) {
            String rest = key.substring(2);
            int bar = rest.indexOf('|');
            return bar > 0 ? rest.substring(0, bar) : null;
        }
        return null;
    }

    String groupLabel(String key) {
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

    int groupCount(String key) {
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

    void selectGroup(int pos) {
        if (pos < 0 || pos >= groupKeys.size()) return;
        selectedKey = groupKeys.get(pos);
        groupList.setItemChecked(pos, true);
        updateGroupButton();
        requestFilter(false);
    }

    void updateSortButton() {
        sortButton.setActivated(sortAz);
        sortButton.setColorFilter(sortAz ? getResources().getColor(R.color.accent) : 0xFFB4BDC9);
        sortButton.setContentDescription(sortAz ? "Sorted A to Z (tap for playlist order)" : "Sort A to Z");
    }

    boolean jumpToLetter(char letter) {
        if (!sortAz || view.letters.isEmpty()) return false;
        String want = String.valueOf(Character.toUpperCase(letter));
        int idx = view.letters.indexOf(want);
        if (idx < 0) return false;
        channelList.requestFocus();
        channelList.setSelection(view.starts.get(idx));
        return true;
    }
}
