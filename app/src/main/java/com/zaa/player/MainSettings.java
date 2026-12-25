package com.zaa.player;

import android.app.AlertDialog;
import android.content.Intent;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.HashSet;
import java.util.Set;

/**
 * Main screen: the Settings page and its pickers (sponsor skip, ad breaks, buffer, quality).
 * Part of {@link MainActivity}, split into layers to keep each file small: MainBase -> MainLibrary -> MainGroups -> MainOffline -> MainWatching -> MainRowActions -> MainParental -> MainSetupShare -> MainSettings -> MainActivity.
 */
abstract class MainSettings extends MainSetupShare {

    // ---------- Settings: full screen, grouped, with switches ----------

    android.app.Dialog settingsDialog;
    android.widget.LinearLayout settingsBody;

    void promptSignIn() {
        promptSignIn(null);
    }

    /** Ask for the access code. {@code onSignedIn} runs after a successful sign-in (may be null). */
    void promptSignIn(final Runnable onSignedIn) {
        final android.widget.LinearLayout body = new android.widget.LinearLayout(this);
        body.setOrientation(android.widget.LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(4), dp(20), 0);
        final EditText box = new EditText(this);
        box.setHint("Access code");
        box.setSingleLine(true);
        // no autocorrect or suggestions changing the code; the keyboard's Done key signs in
        box.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        box.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        body.addView(box);
        final TextView err = new TextView(this);
        err.setTextColor(0xFFFF6B6B);
        err.setTextSize(14);
        err.setVisibility(View.GONE);
        body.addView(err);
        final AlertDialog dlg = new TvDialog(this)
                .setTitle("Sign in to abah2jer")
                .setMessage("Enter the access code you were given. It works on this one device only.")
                .setView(body)
                .setPositiveButton("Sign in", null) // set below, so a wrong code keeps the box open
                .setNegativeButton("Cancel", null)
                .create();
        dlg.setOnShowListener(d -> {
            final android.widget.Button ok = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
            box.setOnEditorActionListener((v, actionId, ev) -> {
                boolean done = actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                        || (ev != null && ev.getKeyCode() == android.view.KeyEvent.KEYCODE_ENTER
                            && ev.getAction() == android.view.KeyEvent.ACTION_DOWN);
                if (!done) return false;
                if (ok.isEnabled()) ok.performClick();
                return true;
            });
            ok.setOnClickListener(v -> {
                final String code = box.getText().toString().trim();
                if (code.isEmpty()) {
                    showSignInError(err, "Enter your access code.");
                    return;
                }
                ok.setEnabled(false);
                ok.setText("Checking…");
                err.setVisibility(View.GONE);
                final android.content.Context app = getApplicationContext();
                new Thread(() -> { // own thread: the playlist loader may be busy
                    final Managed.Check result = Managed.checkCode(app, code);
                    runOnUiThread(() -> {
                        if (isFinishing() || !dlg.isShowing()) return;
                        ok.setEnabled(true);
                        ok.setText("Sign in");
                        switch (result) {
                            case INVALID:
                                showSignInError(err, "That code isn't valid. Check it and try again.");
                                box.selectAll();
                                box.requestFocus();
                                return;
                            case IN_USE:
                                showSignInError(err, "This code is already used on another device. Ask for it to be moved to this one.");
                                return;
                            case UNREACHABLE:
                                showSignInError(err, "Couldn't reach abah2jer. Check your internet connection and try again.");
                                return;
                            default: // OK, or an older Worker that can't check: sign in as before
                                dlg.dismiss();
                                Managed.signIn(this, code);
                                accessProblemShown = false; // a new code gets its own explanation if refused
                                if (onSignedIn != null) onSignedIn.run();
                                reloadEverything();
                                if (settingsDialog != null && settingsDialog.isShowing()) renderSettings();
                                Toast.makeText(this, "Signed in. Loading your lessons…", Toast.LENGTH_SHORT).show();
                        }
                    });
                }, "signin-check").start();
            });
        });
        dlg.show();
    }

    @Override
    void showAccessProblem(Managed.Check reason) {
        if (isFinishing()) return;
        boolean inUse = reason == Managed.Check.IN_USE;
        new TvDialog(this)
                .setTitle(inUse ? "Code in use on another device" : "Access code not valid")
                .setMessage(inUse
                        ? "Your abah2jer access code is already being used on another phone or TV box, and each "
                          + "code works on one device only.\n\nAsk whoever gave you the code to move it to this "
                          + "device, then reopen the app. Or sign in here with a different code."
                        : "Your abah2jer access code wasn't accepted. It may have been typed wrongly or switched off."
                          + "\n\nSign in again with the exact code you were given (capital letters matter).")
                .setPositiveButton(inUse ? "Use another code" : "Sign in again", (d, w) -> promptSignIn())
                .setNegativeButton("OK", null)
                .show();
        if (settingsDialog != null && settingsDialog.isShowing()) renderSettings();
    }

    private void showSignInError(TextView err, String msg) {
        err.setText(msg);
        err.setVisibility(View.VISIBLE);
    }

    // ---------- Welcome: first launch with nothing set up ----------

    android.app.Dialog welcomeDialog;
    /** The playlist editor was opened from the welcome screen (backing out returns there). */
    boolean editorFromWelcome;

    /**
     * First launch (no playlist, not signed in): sign in with an access code — the main way — or add
     * your own playlist. Shown instead of dropping straight into the playlist editor. Back leaves the app.
     */
    void showWelcome() {
        if (welcomeDialog != null && welcomeDialog.isShowing()) return;
        final android.app.Dialog dlg = new android.app.Dialog(this, android.R.style.Theme_Material_NoActionBar);
        welcomeDialog = dlg;

        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackgroundResource(R.color.bg);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.setFillViewport(true);
        root.addView(scroll, new android.widget.FrameLayout.LayoutParams(-1, -1));

        android.widget.FrameLayout centre = new android.widget.FrameLayout(this);
        scroll.addView(centre, new android.widget.FrameLayout.LayoutParams(-1, -1));

        final android.widget.LinearLayout col = new android.widget.LinearLayout(this);
        col.setOrientation(android.widget.LinearLayout.VERTICAL);
        col.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
        col.setPadding(dp(24), dp(32), dp(24), dp(32));
        centre.addView(col, new android.widget.FrameLayout.LayoutParams(-1, -2, android.view.Gravity.CENTER));
        final int maxW = dp(460);
        col.post(() -> {
            if (col.getWidth() > maxW) {
                col.getLayoutParams().width = maxW;
                col.requestLayout();
            }
        });

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_launcher);
        col.addView(logo, new android.widget.LinearLayout.LayoutParams(dp(72), dp(72)));

        TextView title = new TextView(this);
        title.setText("Welcome to abah2jer");
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(26);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setGravity(android.view.Gravity.CENTER);
        title.setPadding(0, dp(16), 0, dp(6));
        col.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Sign in with the access code you were given to get your channels.");
        sub.setTextColor(getResources().getColor(R.color.text_dim));
        sub.setTextSize(15);
        sub.setGravity(android.view.Gravity.CENTER);
        sub.setPadding(0, 0, 0, dp(28));
        col.addView(sub);

        final TextView signIn = welcomeButton("Sign in", null, true);
        signIn.setOnClickListener(v -> promptSignIn(dlg::dismiss));
        col.addView(signIn, welcomeButtonParams());

        TextView own = welcomeButton("Use my own playlist", "M3U link, Xtream login or GitHub repo", false);
        own.setOnClickListener(v -> {
            dlg.dismiss();
            editorFromWelcome = true;
            openSourceEditor(null);
        });
        android.widget.LinearLayout.LayoutParams olp = welcomeButtonParams();
        olp.topMargin = dp(12);
        col.addView(own, olp);

        TextView theatre = welcomeButton("Home Theatre", "Movies and shows from your AIOStreams or Stremio add-on", false);
        theatre.setOnClickListener(v -> openTheatre(null)); // Back returns to this screen
        android.widget.LinearLayout.LayoutParams tlp = welcomeButtonParams();
        tlp.topMargin = dp(12);
        col.addView(theatre, tlp);

        dlg.setContentView(root);
        dlg.setOnCancelListener(d -> finish()); // Back on the welcome screen: leave, as TV apps do
        dlg.setOnDismissListener(d -> {
            if (welcomeDialog == dlg) welcomeDialog = null;
        });
        dlg.show();
        signIn.requestFocus(); // one press of OK on the remote starts sign-in
    }

    private TextView welcomeButton(String label, String hint, boolean primary) {
        TextView b = new TextView(this);
        CharSequence text = label;
        if (hint != null) {
            android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder(label + "\n" + hint);
            int at = label.length() + 1;
            sb.setSpan(new android.text.style.RelativeSizeSpan(0.8f), at, sb.length(), 0);
            sb.setSpan(new android.text.style.ForegroundColorSpan(getResources().getColor(R.color.text_dim)),
                    at, sb.length(), 0);
            text = sb;
        }
        b.setText(text);
        b.setGravity(android.view.Gravity.CENTER);
        b.setTextSize(primary ? 18 : 16);
        b.setTypeface(null, primary ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        b.setTextColor(primary ? getResources().getColor(R.color.on_accent) : 0xFFFFFFFF);
        b.setBackgroundResource(primary ? R.drawable.welcome_primary_bg : R.drawable.group_button_bg);
        b.setPadding(dp(16), dp(primary ? 16 : 12), dp(16), dp(primary ? 16 : 12));
        b.setFocusable(true);
        b.setClickable(true);
        return b;
    }

    private android.widget.LinearLayout.LayoutParams welcomeButtonParams() {
        return new android.widget.LinearLayout.LayoutParams(-1, -2);
    }

    void showSettings() {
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

    /** The settings row the remote is on, by its label; null when none is. */
    String focusedSettingsRow() {
        View f = settingsDialog != null ? settingsDialog.getCurrentFocus() : null;
        return f != null && f.isFocusable() && f.getTag() instanceof String ? (String) f.getTag() : null;
    }

    /** The settings row labelled {@code label} (or the first row, for null). */
    View findSettingsRow(String label) {
        java.util.List<View> rows = new java.util.ArrayList<>();
        collectSettingsRows(settingsBody, rows);
        if (label == null) return rows.isEmpty() ? null : rows.get(0);
        for (View r : rows) if (label.equals(r.getTag())) return r;
        return null;
    }

    private void collectSettingsRows(View v, java.util.List<View> out) {
        if (v.isFocusable() && v.getTag() instanceof String && v != settingsBody) out.add(v);
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectSettingsRows(g.getChildAt(i), out);
        }
    }

    void renderSettings() {
        final android.widget.LinearLayout b = settingsBody;
        // the page is rebuilt when a small menu closes: keep the remote on the same row and the page where it was
        final String keepFocus = focusedSettingsRow();
        final View scroller = (View) b.getParent().getParent();
        final int keepScroll = scroller.getScrollY();
        b.removeAllViews();
        b.post(() -> {
            scroller.scrollTo(0, keepScroll);
            View row = keepFocus != null ? findSettingsRow(keepFocus) : null;
            // remote: when opening (or the row is gone), start on the first setting rather than the close button
            if (row == null && Tv.is(this)) row = findSettingsRow(null);
            if (row != null) row.requestFocus();
        });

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
                        new TvDialog(this)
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
            Managed.Check problem = Managed.lastProblem;
            if (Managed.isSignedIn(this) && problem != null) {
                settingsRow(acc, 0, "abah2jer sign-in",
                        problem == Managed.Check.IN_USE ? "Code in use on another device" : "Code not valid",
                        false, () -> showAccessProblem(problem));
            } else if (Managed.isSignedIn(this)) {
                settingsRow(acc, 0, "abah2jer sign-in", "Signed in", false, () -> new TvDialog(this)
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
        if (!Tv.is(this)) { // phones only: TVs have no small window
            settingsSwitch(pb, "Picture-in-picture on phone", "Keep watching in a small window", Store.pipEnabled(this),
                    on -> Store.setPipEnabled(this, on));
        }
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
        if (CrashReports.available()) {
            settingsSwitch(su, "Send crash reports", "Anonymous, no links or logins", Store.crashReports(this), on -> {
                Store.setCrashReports(this, on);
                CrashReports.apply(getApplication(), on);
            });
        }
        settingsRow(su, 0, "Check for updates", "Version " + Updater.currentVersion(this), false,
                () -> Updater.check(this, true));
        settingsSwitch(su, "Check for updates automatically", "Once a day, when the app opens",
                Store.autoUpdateCheck(this), on -> Store.setAutoUpdateCheck(this, on));
    }

    /** A section title and its rounded card; returns the card to add rows to. */
    android.widget.LinearLayout settingsSection(String name, boolean family) {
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

    android.widget.LinearLayout settingsRowBase(android.widget.LinearLayout card) {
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

    TextView settingsLabel(String label, String sub) {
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

    void settingsRow(android.widget.LinearLayout card, int icon, String label, String value,
                             boolean family, final Runnable action) {
        android.widget.LinearLayout row = settingsRowBase(card);
        row.setTag(label);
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

    interface OnToggle { void set(boolean on); }

    void settingsSwitch(android.widget.LinearLayout card, String label, String sub, boolean checked,
                                final OnToggle change) {
        android.widget.LinearLayout row = settingsRowBase(card);
        row.setTag(label);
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

    String sponsorSummary() {
        String csv = Store.sponsorCategories(this);
        if (csv.isEmpty()) return "Off";
        int n = csv.split(",").length;
        return n == 1 ? YtExtras.categoryName(csv) : n + " kinds";
    }

    void showSponsorCategories() {
        final String[] ids = YtExtras.CATEGORIES;
        final boolean[] on = new boolean[ids.length];
        java.util.Set<String> current = new java.util.HashSet<>(
                java.util.Arrays.asList(Store.sponsorCategories(this).split(",")));
        for (int i = 0; i < ids.length; i++) on[i] = current.contains(ids[i]);
        new TvDialog(this)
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

    void showAdBreakModes() {
        String[] labels = {
                AD_BREAK_NAMES[0] + "\nPlay breaks as normal",
                AD_BREAK_NAMES[1] + "\nSilence breaks the channel marks",
                AD_BREAK_NAMES[2] + "\nSilence and darken the picture during breaks"};
        new TvDialog(this)
                .setTitle("Ad breaks (live channels that mark them)")
                .setSingleChoiceItems(labels, Store.adBreakMode(this), (d, which) -> {
                    Store.setAdBreakMode(this, which);
                    Toast.makeText(this, "Ad breaks: " + AD_BREAK_NAMES[which], Toast.LENGTH_SHORT).show();
                    d.dismiss();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    void showBufferModes() {
        String[] labels = new String[BufferMode.NAMES.length];
        for (int i = 0; i < labels.length; i++) labels[i] = BufferMode.NAMES[i] + "\n" + BufferMode.DESCRIPTIONS[i];
        new TvDialog(this)
                .setTitle("Buffer")
                .setSingleChoiceItems(labels, Store.bufferMode(this), (d, which) -> {
                    Store.setBufferMode(this, which);
                    Toast.makeText(this, "Buffer: " + BufferMode.NAMES[which], Toast.LENGTH_SHORT).show();
                    d.dismiss();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    void showQualityCaps() {
        String[] labels = new String[QualityCap.NAMES.length];
        for (int i = 0; i < labels.length; i++) labels[i] = QualityCap.NAMES[i] + "\n" + QualityCap.DESCRIPTIONS[i];
        new TvDialog(this)
                .setTitle("Video quality")
                .setSingleChoiceItems(labels, Store.qualityCap(this), (d, which) -> {
                    Store.setQualityCap(this, which);
                    Toast.makeText(this, "Quality: " + QualityCap.NAMES[which], Toast.LENGTH_SHORT).show();
                    d.dismiss();
                })
                .setNegativeButton("Close", null)
                .show();
    }


    void openSourceEditor(String id) {
        Intent i = new Intent(this, SourceActivity.class);
        if (id != null) i.putExtra(SourceActivity.EXTRA_ID, id);
        startActivityForResult(i, REQ_SOURCE);
    }
}
