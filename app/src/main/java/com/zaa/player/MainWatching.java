package com.zaa.player;

import android.app.AlertDialog;
import android.content.Intent;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * Main screen: Continue watching, pasted links, favourites and opening channels.
 * Part of {@link MainActivity}, split into layers to keep each file small: MainBase -> MainLibrary -> MainGroups -> MainOffline -> MainWatching -> MainRowActions -> MainParental -> MainSetupShare -> MainSettings -> MainActivity.
 */
abstract class MainWatching extends MainOffline {

    void updateContinueVisibility() {
        if (continueBox == null || lib == null) return;
        boolean show = !lib.recentList.isEmpty() && search.getText().length() == 0
                && !KEY_RECENT.equals(selectedKey) && continueRow.getChildCount() > 0;
        continueBox.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    /** "Continue watching": the last channels you watched, as big tiles. */
    void rebuildContinue() {
        // remote on a tile: stay on the same place in the row after it's rebuilt
        int keepFocus = -1;
        View f = getCurrentFocus();
        if (f != null && f.getParent() == continueRow) keepFocus = continueRow.indexOfChild(f);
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
        if (keepFocus >= 0 && continueRow.getChildCount() > 0) {
            continueRow.getChildAt(Math.min(keepFocus, continueRow.getChildCount() - 1)).requestFocus();
        }
    }

    /** Long-press a Continue watching tile: favourite it, or take it (or everything) off the row. */
    void continueMenu(final Channel c) {
        if (c.key == null) return;
        final boolean fav = favs.contains(c.key);
        String[] items = {fav ? "☆ Remove from favourites" : "★ Add to favourites",
                "✕ Remove from Continue watching", "Clear Continue watching"};
        new TvDialog(this)
                .setTitle(c.name)
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        toggleFavouriteChannel(c);
                    } else if (which == 1) {
                        Store.removeRecent(this, c.key);
                        rebuildGroups();
                        Toast.makeText(this, "Removed from Continue watching: " + c.name, Toast.LENGTH_SHORT).show();
                    } else {
                        new TvDialog(this)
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

    void updatePlayLink() {
        if (playLink == null) return;
        String t = search.getText().toString().trim();
        if (!looksLikeLink(t)) {
            playLinkRow.setVisibility(View.GONE);
            return;
        }
        boolean addon = Stremio.manifestLink(t) != null;
        boolean list = addon || isPlaylistPaste(t);
        playLink.setText(addon ? "＋  Use this add-on in Home Theatre" : RepoLists.isGithubM3u8(withScheme(t)) ? "▶  Play this file (or add it, if it's a channel list)"
                : list ? (RepoLists.isRepoPage(withScheme(t)) ? "＋  Add this GitHub repo as a playlist"
                : RepoLists.accountOf(withScheme(t)) != null ? "＋  Pick a repo from this GitHub account"
                : WebFolders.isFolderLink(withScheme(t)) ? "＋  Find playlists on this site"
                : "＋  Add this as a playlist")
                : YouTube.isYouTube(withScheme(t)) ? "▶  Play this YouTube link" : "▶  Play this link");
        findViewById(R.id.saveLink).setVisibility(list ? View.GONE : View.VISIBLE);
        playLink.setActivated(true);
        playLink.setTextColor(getResources().getColor(R.color.on_accent));
        playLinkRow.setVisibility(View.VISIBLE);
    }

    /** Saves a pasted link to a playlist (YouTube folder or Saved links), optionally as a favourite. */
    void saveLinkDialog(String text) {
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
        AlertDialog.Builder b = new TvDialog(this)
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
        AlertDialog dlg = b.show();
        if (!yt) Keys.submitOnDone(nameBox, dlg);
    }

    void doSaveLink(String link, String name, boolean favourite) {
        String where = LinkSaver.save(this, link, name, favourite);
        LinkSaver.takeChanged(); // reloading here and now
        search.setText("");
        hideKeyboard();
        Toast.makeText(this, "Saved to " + where + (favourite ? " and favourites" : ""), Toast.LENGTH_SHORT).show();
        reloadEverything();
    }

    /** A link saved "with favourite" gets its star once its playlist has loaded and the row has its name. */
    void applyPendingFavourite() {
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

    /** Whatever was pasted into search: an add-on, a stream file, a playlist or a stream. */
    void openPasted(String t) {
        String addon = Stremio.manifestLink(t);
        if (addon != null) {
            hideKeyboard();
            search.setText("");
            openTheatre(addon);
        } else if (RepoLists.isGithubM3u8(withScheme(t))) {
            openPastedM3u8(t);
        } else if (isPlaylistPaste(t)) {
            addPastedPlaylist(t);
        } else {
            playPastedLink(t);
        }
    }

    void addPastedPlaylist(String t) {
        hideKeyboard();
        Intent i = new Intent(this, SourceActivity.class);
        i.putExtra(SourceActivity.EXTRA_LINK, withScheme(t));
        search.setText("");
        startActivityForResult(i, REQ_SOURCE);
    }

    /**
     * A pasted .m3u8 file on GitHub: looked inside first. One stream (e.g. TV3.m3u8) plays straight away,
     * named after the file; a channel list is added as a playlist, as before.
     */
    void openPastedM3u8(String text) {
        final String raw = RepoLists.directFileUrl(withScheme(text.trim()));
        hideKeyboard();
        Toast.makeText(this, "Opening the file…", Toast.LENGTH_SHORT).show();
        probeExec.execute(() -> {
            final Boolean stream = ChannelLoader.isOneStream(raw);
            runOnUiThread(() -> {
                if (isFinishing()) return;
                if (stream == null) {
                    Toast.makeText(this, "Couldn't open that file. Check the link and your connection.",
                            Toast.LENGTH_LONG).show();
                } else if (stream) {
                    search.setText("");
                    playPastedLink(raw, RepoLists.streamNameFromUrl(raw));
                } else {
                    addPastedPlaylist(raw);
                }
            });
        });
    }

    /** Plays a pasted address once, without adding a playlist. "url|User-Agent=…" headers work too. */
    void playPastedLink(String text) {
        playPastedLink(text, null);
    }

    /** As above, with a channel name (null: the link's host). */
    void playPastedLink(String text, String given) {
        String t = withScheme(text.trim());
        String name = "Link";
        if (given != null && !given.isEmpty()) {
            name = given;
        } else if (YouTube.isYouTube(t)) {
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

    // =====================================================================================
    // Actions
    // =====================================================================================

    boolean isFav(Channel c) {
        if (favs.contains(c.key)) return true;
        List<Channel> copies = view.copies.get(c); // a merged row is a favourite if any copy is
        if (copies != null) for (Channel x : copies) if (favs.contains(x.key)) return true;
        return false;
    }

    void play(int pos) {
        if (pos < 0 || pos >= shown.size()) return;
        openChannel(shown, pos);
    }

    void openChannel(List<Channel> list, int pos) {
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

    void toggleFavourite(int pos) {
        if (pos < 0 || pos >= shown.size()) return;
        toggleFavouriteChannel(shown.get(pos));
    }

    void toggleFavouriteChannel(Channel c) {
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

    void goToTypedNumber() {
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
}
