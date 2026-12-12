package com.zaa.player;

import android.app.AlertDialog;
import android.widget.EditText;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Main screen: long-press and swipe actions on rows: rename, hide, delete, playlists.
 * Part of {@link MainActivity}, split into layers to keep each file small: MainBase -> MainLibrary -> MainGroups -> MainOffline -> MainWatching -> MainRowActions -> MainParental -> MainSetupShare -> MainSettings -> MainActivity.
 */
abstract class MainRowActions extends MainWatching {

    // ---------- long-press menu: hide / lock ----------

    void showRowMenu(final String key) {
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
        new TvDialog(this)
                .setTitle(name)
                .setItems(items.toArray(new String[0]), (d, which) -> actions.get(which).run())
                .setNegativeButton("Close", null)
                .show();
    }

    // ---------- deleting playlists and GitHub lists ----------

    /** Playlist, list and group rows (not Favourites, A–Z, Quality and the like). */
    boolean isUserRow(String key) {
        return key != null && (key.startsWith(P_PREFIX) || key.startsWith(F_PREFIX) || key.startsWith(G_PREFIX));
    }

    /** A playlist, or one whole list picked from a GitHub repo, can really be deleted. */
    boolean canDelete(String key) {
        if (key == null) return false;
        return key.startsWith(P_PREFIX) || repoListLabel(key) != null;
    }

    /** For a row that is one whole list of a "GitHub lists" playlist, that list's name; otherwise null. */
    String repoListLabel(String key) {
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

    /** After swiping a channel (TV: holding OK on it): hide it, favourite it, or (for links you saved) delete it. */
    void channelSwipe(final Channel c) {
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
            actions.add(() -> new TvDialog(this)
                    .setMessage("Delete \"" + c.name + "\" from " + nameOf(s) + "?")
                    .setPositiveButton("Delete", (d, w) -> deleteSavedLink(s, c))
                    .setNegativeButton("Cancel", null)
                    .show());
        }
        new TvDialog(this)
                .setTitle(c.name)
                .setItems(items.toArray(new String[0]), (d, which) -> actions.get(which).run())
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Renames a link you added (YouTube folder or Saved links); favourites follow the new name. */
    void renameLink(final Source s, final Channel c) {
        final EditText box = new EditText(this);
        box.setSingleLine(true);
        box.setText(c.name);
        box.setSelectAllOnFocus(true);
        AlertDialog renameDlg = new TvDialog(this)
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
        Keys.submitOnDone(box, renameDlg);
    }

    void hideChannel(Channel c) {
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
    static String savedLinkOf(Source s, Channel c) {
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

    void deleteSavedLink(Source s, Channel c) {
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
    void swipeChoice(final String key) {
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
        new TvDialog(this)
                .setTitle(name)
                .setItems(items, (d, which) -> {
                    if (which == 0) offerHide(key);
                    else guardedDelete(key);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Deleting something locked needs the PIN, so kids can't remove what a parent locked. */
    void guardedDelete(final String key) {
        Set<String> l = Store.locked(this);
        boolean locked = false;
        for (String k = key; k != null && !locked; k = lib.parentOf.get(k)) locked = l.contains(k);
        if (locked && Store.pinHash(this) != null) askPin(() -> askDelete(key));
        else askDelete(key);
    }

    void askDelete(final String key) {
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
        new TvDialog(this)
                .setTitle("Delete \"" + label + "\"?")
                .setMessage(String.format(Locale.US, "Removes this list and its %,d channels from %s. It won't be "
                        + "downloaded again, even when the playlist refreshes.\n\nTo add it back: Playlists → edit %s "
                        + "→ Find playlists.", groupCount(key), pl, pl))
                .setPositiveButton("Delete", (d, w) -> deleteRepoList(sid, label))
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Is this picked list the row being deleted (by its name, or the folder its stream files share)? */
    static boolean partIn(String[] p, String row) {
        return row.equals(p[0])
                || (p.length > 2 && isStreamFolderPart(p) && RepoLists.folderLabel(p[2]).equals(row));
    }

    /** Stream files are .m3u8 in a folder; whole lists usually aren't named after their folder. */
    static boolean isStreamFolderPart(String[] p) {
        return p[2].toLowerCase(Locale.ROOT).endsWith(".m3u8") && !RepoLists.label(p[2]).equals(RepoLists.folderLabel(p[2]));
    }

    void deleteRepoList(String sid, String label) {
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

    void askDeletePlaylist(final String sid) {
        final Source s = Store.source(this, sid);
        if (s == null || Managed.isManaged(s)) return;
        final String name = s.name.isEmpty() ? "this playlist" : s.name;
        List<Channel> l = channelsBySource.get(sid);
        new TvDialog(this)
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

    // ---------- hiding playlists / lists / groups ----------

    void offerHide(final String key) {
        if (!(key.startsWith(P_PREFIX) || key.startsWith(F_PREFIX) || key.startsWith(G_PREFIX))) return;
        if (key.startsWith(P_PREFIX) && Managed.isManaged(Store.source(this, key.substring(P_PREFIX.length())))) return;
        String label = lib.labelOf.get(key);
        if (label == null) return;
        final String name = label;
        final int count = groupCount(key);
        new TvDialog(this)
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

    void showHiddenManager() {
        final List<String> keys = new ArrayList<>(Store.hidden(this));
        if (keys.isEmpty()) {
            Toast.makeText(this, "Nothing is hidden. " + (Tv.is(this) ? "Hold OK on" : "Long-press")
                            + " a playlist, list or group to hide it.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        final String[] labels = new String[keys.size()];
        final boolean[] keep = new boolean[keys.size()];
        for (int i = 0; i < keys.size(); i++) {
            labels[i] = Store.hiddenLabel(this, keys.get(i));
            keep[i] = true;
        }
        new TvDialog(this)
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

    void showPlaylists() {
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
        final boolean tv = Tv.is(this);
        final AlertDialog dlg = new TvDialog(this)
                .setTitle(list.isEmpty() ? "Playlists"
                        : tv ? "Playlists (OK: edit, rename, hide or delete)"
                        : "Playlists (tap to edit, hold for more, swipe to hide or delete)")
                .setItems(items, (d, which) -> {
                    if (which == list.size()) openSourceEditor(null);
                    else if (which == list.size() + 1) showSettings();
                    else if (Managed.isManaged(list.get(which)))
                        Toast.makeText(this, "This playlist is built in and can't be changed.", Toast.LENGTH_SHORT).show();
                    else if (tv) playlistActions(list.get(which).id); // remote: no swiping, so every choice is in a menu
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
            playlistActions(list.get(pos).id);
            return true;
        });
    }

    /** Everything you can do to one playlist, in a menu a TV remote can reach. */
    void playlistActions(final String sid) {
        final Source s = Store.source(this, sid);
        if (s == null || Managed.isManaged(s)) return;
        final String key = P_PREFIX + sid;
        String[] items = {"✎ Edit link and settings", "Aa Rename", "🙈 Hide (bring back any time in Settings)",
                "🗑 Delete playlist"};
        new TvDialog(this)
                .setTitle(nameOf(s))
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0: openSourceEditor(sid); break;
                        case 1: renamePlaylist(sid); break;
                        case 2: offerHide(key); break;
                        default: guardedDelete(key); break;
                    }
                })
                .setNegativeButton("Back", (d, w) -> showPlaylists())
                .show();
    }

    /** Asks for a new name for a playlist and saves it. Channels stay loaded; only labels change. */
    void renamePlaylist(final String sid) {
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
        final AlertDialog dlg = new TvDialog(this)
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
        Keys.submitOnDone(input, dlg);
        input.requestFocus();
        if (dlg.getWindow() != null) {
            dlg.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        }
    }
}
