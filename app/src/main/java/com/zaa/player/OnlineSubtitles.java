package com.zaa.player;

import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.Tracks;
import androidx.media3.common.text.Cue;
import androidx.media3.ui.SubtitleView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Home Theatre's subtitles from the internet, for films that don't bring their own: English, or else Malay. They're
 * drawn here, over the picture, so they can come while the film plays and be moved in time. Main thread only.
 */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
final class OnlineSubtitles {
    private static final int STEP_MS = 250, MOST_STEPS = 240; // a minute either way
    private static final int TRIES = 3;

    private final PlayerTracks p;
    private SubtitleView view;
    /** The film these are for, and the link they were chosen for. */
    private Channel item, link;
    /** What's on offer, or null until it's known. */
    private List<Subtitles.Sub> all;
    private boolean asking;
    /** Failed or nothing suitable: not asked again by itself. */
    private boolean given;
    private Subtitles.Sub shown;
    private List<Subtitles.Line> lines;
    private boolean picked;
    /** The language last picked by hand, for the next episodes. */
    private String wanted;
    private long laterMs;
    private String drawn = "";
    private int token;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (shown == null) return;
            if (p.player == null || !p.inTheatre() || current() != item) {
                forget();
                return;
            }
            draw(CastController.isCasting() ? "" : Subtitles.at(lines, p.player.getCurrentPosition() - laterMs));
            p.handler.postDelayed(this, 100);
        }
    };

    OnlineSubtitles(PlayerTracks p) {
        this.p = p;
    }

    boolean showing() {
        return shown != null;
    }

    /** "English · online", or null. */
    String label() {
        return shown == null ? null : Subtitles.languageName(shown.lang) + " · online";
    }

    /** Can they be looked for at all? */
    boolean possible() {
        return p.inTheatre() && Subtitles.listUrl(current().url) != null;
    }

    private Channel current() {
        return p.originalOf(p.list.get(p.index));
    }

    // ---------------------------------------------------------------- by itself

    /** The player screen is back: answers on their way when it was left never came. */
    void back() {
        if (asking) token++;
        asking = false;
    }

    /** The film's own tracks are known, or something about captions changed. */
    void check() {
        if (p.player == null || p.list == null || p.index >= p.list.size()) return;
        if (!p.inTheatre() || current() != item) forget();
        if (!possible()) return;
        item = current();
        if (!p.captionsOn) {
            hide();
            return;
        }
        if (link != p.list.get(p.index)) { // another version of the film: another file may suit it better
            link = p.list.get(p.index);
            laterMs = 0;
            if (!picked) {
                hide();
                given = false;
            }
        }
        if (shown != null) { // (also after the player was made again)
            p.handler.removeCallbacks(tick);
            p.handler.post(tick);
            return;
        }
        if (given || asking || !TheatreStore.onlineSubtitles(p) || p.player.getCurrentTracks().isEmpty()) return;
        boolean own = false, english = false;
        for (Tracks.Group g : p.player.getCurrentTracks().getGroups()) {
            if (g.getType() != C.TRACK_TYPE_TEXT) continue;
            for (int i = 0; i < g.length; i++) {
                Format f = g.getTrackFormat(i);
                if (p.manualCaption && g.isTrackSelected(i)) return;
                if (!g.isTrackSupported(i) || onlySigns(f)) continue;
                own = true;
                english |= "en".equals(ownLanguage(f));
            }
        }
        if (english && wanted == null) return;
        final boolean hasOwn = own, hasEnglish = english;
        ask(() -> choose(hasOwn, hasEnglish), false);
    }

    /** Only translates signs and foreign speech: no use for reading along. */
    private static boolean onlySigns(Format f) {
        return (f.selectionFlags & C.SELECTION_FLAG_FORCED) != 0
                || f.label != null && f.label.toLowerCase(java.util.Locale.ROOT).contains("forced");
    }

    private static String ownLanguage(Format f) {
        return f.language == null ? "" : Subtitles.language(f.language.split("-")[0]);
    }

    private void choose(boolean hasOwn, boolean hasEnglish) {
        List<Subtitles.Sub> best = wanted == null ? new ArrayList<>() : ranked(wanted);
        if (best.isEmpty() && !hasEnglish) best = ranked("en");
        if (best.isEmpty() && !hasOwn) best = ranked("ms");
        if (best.isEmpty()) {
            given = true;
            AppLog.i("subtitles", "none online in English or Malay (" + all.size() + " in all)");
        } else {
            load(best, 0, false);
        }
    }

    private List<Subtitles.Sub> ranked(String lang) {
        Channel c = p.list.get(p.index);
        TorrentLink t = TorrentLink.parse(c.url);
        return Subtitles.ranked(all, lang, c.group + " " + (t == null ? c.url : t.fileName));
    }

    // ---------------------------------------------------------------- fetching

    private void ask(final Runnable then, final boolean byHand) {
        if (all != null) {
            then.run();
            return;
        }
        asking = true;
        final int mine = ++token;
        final String url = Subtitles.listUrl(item.url);
        new Thread(() -> {
            List<Subtitles.Sub> got = null;
            String why = "";
            try {
                got = Subtitles.list(url);
            } catch (Exception e) {
                why = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            final List<Subtitles.Sub> found = got;
            final String failure = why;
            p.handler.post(() -> {
                if (mine != token) return;
                asking = false;
                if (p.player == null) return;
                if (found == null) {
                    AppLog.w("subtitles", "no answer: " + AppLog.safe(failure));
                    given = true;
                    if (byHand) toast("Couldn't reach the subtitle service");
                    return;
                }
                all = found;
                then.run();
            });
        }, "subtitles").start();
    }

    /** Shows the first of {@code best}, or the next when its file is no good (unless it was picked). */
    private void load(final List<Subtitles.Sub> best, final int at, final boolean byHand) {
        asking = true;
        final int mine = ++token;
        final Subtitles.Sub s = best.get(at);
        new Thread(() -> {
            List<Subtitles.Line> got = null;
            String why = "";
            try {
                got = Subtitles.load(s);
            } catch (Exception e) {
                why = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            final List<Subtitles.Line> read = got;
            final String failure = why;
            p.handler.post(() -> {
                if (mine != token) return;
                asking = false;
                if (p.player == null) return;
                if (read == null) {
                    AppLog.w("subtitles", "a file didn't work: " + AppLog.safe(failure));
                    if (byHand) toast("That one couldn't be loaded. Pick another.");
                    else if (at + 1 < Math.min(TRIES, best.size())) load(best, at + 1, false);
                    else given = true;
                    return;
                }
                AppLog.i("subtitles", s.lang + " online, " + read.size() + " lines, for " + s.release);
                shown = s;
                lines = read;
                picked = byHand;
                p.manualCaption = false;
                p.applyCaptionPreference(); // the film's own make way
                p.handler.removeCallbacks(tick);
                p.handler.post(tick);
                if (byHand) toast(label());
            });
        }, "subtitles").start();
    }

    // ---------------------------------------------------------------- showing

    private void draw(String text) {
        if (text.equals(drawn)) return;
        drawn = text;
        if (view == null) {
            FrameLayout over = p.playerView.getOverlayFrameLayout();
            if (over == null) return;
            view = new SubtitleView(p);
            over.addView(view, new FrameLayout.LayoutParams(-1, -1));
        }
        view.setUserDefaultStyle();
        view.setUserDefaultTextSize();
        view.setCues(text.isEmpty() ? Collections.<Cue>emptyList()
                : Collections.singletonList(new Cue.Builder().setText(text).build()));
    }

    /** Captions off, or the film's own instead. */
    void hide() {
        token++;
        asking = false;
        p.handler.removeCallbacks(tick);
        draw("");
        boolean was = shown != null;
        shown = null;
        lines = null;
        picked = false;
        if (was) p.applyCaptionPreference();
    }

    /** "Auto" was picked: English or else Malay again. */
    void auto() {
        wanted = null;
        hide();
        given = false;
        check();
    }

    private void forget() {
        hide();
        item = null;
        link = null;
        all = null;
        given = false;
        laterMs = 0;
    }

    // ---------------------------------------------------------------- menus

    void showMenu() {
        if (!possible()) return;
        if (current() != item) forget();
        item = current();
        link = p.list.get(p.index);
        if (all == null) toast("Looking for subtitles…");
        ask(this::pickLanguage, true);
    }

    private void pickLanguage() {
        if (p.isFinishing()) return;
        final List<String> langs = new ArrayList<>();
        for (Subtitles.Sub s : all) if (!langs.contains(s.lang)) langs.add(s.lang);
        if (langs.isEmpty()) {
            toast("There are no subtitles online for this yet");
            return;
        }
        Collections.sort(langs, (a, b) -> {
            int by = Integer.compare(first(a), first(b));
            return by != 0 ? by : Subtitles.languageName(a).compareTo(Subtitles.languageName(b));
        });
        String[] names = new String[langs.size()];
        for (int i = 0; i < names.length; i++) {
            int n = 0;
            for (Subtitles.Sub s : all) if (s.lang.equals(langs.get(i))) n++;
            names[i] = Subtitles.languageName(langs.get(i)) + "  ·  " + n;
        }
        final Channel mine = item;
        new TvDialog(p).setTitle("Online subtitles")
                .setItems(names, (d, i) -> {
                    if (mine == item) pickVersion(langs.get(i));
                })
                .setNegativeButton("Close", null).show();
    }

    private static int first(String lang) {
        return "en".equals(lang) ? 0 : "ms".equals(lang) ? 1 : 2;
    }

    private void pickVersion(final String lang) {
        final List<Subtitles.Sub> subs = ranked(lang);
        String[] names = new String[subs.size()];
        int on = -1;
        for (int i = 0; i < names.length; i++) {
            Subtitles.Sub s = subs.get(i);
            if (s == shown) on = i;
            names[i] = (i + 1) + "  ·  " + (s.release.isEmpty() ? "Unnamed" : s.release) + (s.forDeaf ? "  ·  with sounds" : "");
        }
        final Channel mine = item;
        new TvDialog(p).setTitle(Subtitles.languageName(lang) + " · best match first")
                .setSingleChoiceItems(names, on, (d, i) -> {
                    d.dismiss();
                    if (mine != item || p.player == null) return;
                    wanted = lang;
                    p.captionsOn = true;
                    Store.setCaptionsOn(p, true);
                    laterMs = 0;
                    load(Collections.singletonList(subs.get(i)), 0, true);
                })
                .setNegativeButton("Close", null).show();
    }

    /** At the top of the screen, so the subtitles stay in view while they're moved. */
    void showTiming() {
        if (shown == null) return;
        int pad = (int) (16 * p.getResources().getDisplayMetrics().density);
        final TextView now = new TextView(p);
        now.setTextSize(18);
        now.setGravity(Gravity.CENTER);
        final SeekBar bar = new SeekBar(p);
        bar.setMax(2 * MOST_STEPS);
        bar.setProgress(MOST_STEPS + (int) (laterMs / STEP_MS));
        bar.setKeyProgressIncrement(1);
        final Runnable say = () -> now.setText(laterMs == 0 ? "As in the file" : String.format(java.util.Locale.US,
                "%.2f s %s", Math.abs(laterMs) / 1000f, laterMs > 0 ? "later" : "earlier"));
        say.run();
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int at, boolean fromUser) {
                laterMs = (long) (at - MOST_STEPS) * STEP_MS;
                say.run();
            }

            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        LinearLayout row = new LinearLayout(p);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(step("Earlier", bar, -1));
        row.addView(bar, new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(step("Later", bar, 1));
        LinearLayout box = new LinearLayout(p);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(now);
        box.addView(row);
        android.app.AlertDialog dlg = new TvDialog(p).setTitle("Subtitle timing").setView(box)
                .setPositiveButton("Done", null)
                .setNeutralButton("Reset", (d, w) -> laterMs = 0)
                .create();
        if (dlg.getWindow() != null) {
            dlg.getWindow().setGravity(Gravity.TOP);
            dlg.getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
        dlg.show();
        bar.requestFocus();
    }

    private View step(String name, final SeekBar bar, final int by) {
        Button b = new Button(p, null, android.R.attr.borderlessButtonStyle);
        b.setText(name);
        b.setFocusable(false); // for fingers; the remote's ◀/▶ move the bar itself
        b.setOnClickListener(v -> bar.setProgress(bar.getProgress() + by));
        return b;
    }

    private void toast(String s) {
        Toast.makeText(p, s, Toast.LENGTH_SHORT).show();
    }
}
