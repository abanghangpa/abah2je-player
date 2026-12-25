package com.zaa.player;

import android.app.AlertDialog;
import android.content.Intent;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Main screen: parental PIN, recovery code, locked rows and screen-time limits.
 * Part of {@link MainActivity}, split into layers to keep each file small: MainBase -> MainLibrary -> MainGroups -> MainOffline -> MainWatching -> MainRowActions -> MainParental -> MainSetupShare -> MainSettings -> MainActivity.
 */
abstract class MainParental extends MainRowActions {

    void lockRow(final String key, final String name) {
        if (Store.pinHash(this) == null) {
            setNewPin(() -> setLock(key, name, true)); // first lock: choose a PIN
        } else {
            setLock(key, name, true);
        }
    }

    void setLock(String key, String name, boolean lock) {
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
    boolean isLockedRow(String key) {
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

    /** Opens Home Theatre (after the PIN when a parent locked it), with an add-on link to set up or null. */
    void openTheatre(final String link) {
        if (!unlocked && Store.locked(this).contains(TheatreStore.LOCK_KEY)) {
            askPin(() -> openTheatre(link));
            return;
        }
        Intent i = new Intent(this, TheatreActivity.class);
        if (link != null) i.putExtra(TheatreActivity.EXTRA_LINK, link);
        startActivity(i);
    }

    /** Holding the Home Theatre button: put it behind the parent PIN. */
    void askLockTheatre() {
        if (Store.locked(this).contains(TheatreStore.LOCK_KEY)) {
            Toast.makeText(this, "Home Theatre is locked. Settings → PIN lock → Locked groups removes the lock.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        new TvDialog(this)
                .setTitle("Home Theatre")
                .setMessage("Ask for the parent PIN before opening Home Theatre?")
                .setPositiveButton("Lock", (d, w) -> lockRow(TheatreStore.LOCK_KEY, "Home Theatre"))
                .setNegativeButton("Cancel", null)
                .show();
    }

    EditText pinField() {
        EditText e = new EditText(this);
        e.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        e.setHint("4-digit PIN");
        e.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(8)});
        return e;
    }

    /** Asks for the PIN; on success everything locked is shown until you're away for 10 minutes. */
    void askPin(final Runnable onSuccess) {
        if (Store.pinHash(this) == null) {
            unlocked = true;
            onSuccess.run();
            return;
        }
        final EditText e = pinField();
        AlertDialog dlg = new TvDialog(this)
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
        Keys.submitOnDone(e, dlg);
        e.requestFocus();
    }

    /** Forgotten PIN: the recovery code lets you choose a new one without losing anything. */
    void forgotPin(final Runnable onSuccess) {
        if (Store.recoveryHash(this) == null) {
            new TvDialog(this)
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
        AlertDialog dlg = new TvDialog(this)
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
        Keys.submitOnDone(code, dlg);
        code.requestFocus();
    }

    /** Shows a fresh recovery code once; only its hash is kept, so it can't be shown again. */
    void showRecoveryCode(final Runnable then) {
        String c = Store.newRecoveryCode(this);
        TextView v = new TextView(this);
        v.setText(c);
        v.setTextSize(34);
        v.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
        v.setTextIsSelectable(!Tv.is(this)); // (on a TV it would keep the remote from the button)
        v.setGravity(android.view.Gravity.CENTER);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        v.setPadding(pad, pad, pad, pad);
        new TvDialog(this)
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

    void setNewPin(final Runnable then) {
        final EditText first = pinField();
        AlertDialog dlg = new TvDialog(this)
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
                    AlertDialog dlg2 = new TvDialog(this)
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
                    Keys.submitOnDone(again, dlg2);
                    again.requestFocus();
                })
                .setNegativeButton("Cancel", null)
                .show();
        Keys.submitOnDone(first, dlg);
        first.requestFocus();
    }

    /** Parent picks the daily watching limit (already past the PIN). */
    void showScreenTimeLimits() {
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
        new TvDialog(this)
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

    void showPinSettings() {
        boolean hasPin = Store.pinHash(this) != null;
        String[] items = hasPin
                ? new String[]{"Lock now", "Change PIN", "Locked groups (" + Store.locked(this).size() + ")…",
                        "Make a new recovery code (for a forgotten PIN)"}
                : new String[]{"Set a PIN (nothing is locked yet)"};
        new TvDialog(this)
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

    void showLockedManager() {
        final List<String> keys = new ArrayList<>(Store.locked(this));
        if (keys.isEmpty()) {
            Toast.makeText(this, "Nothing is locked. " + (Tv.is(this) ? "Hold OK on" : "Long-press")
                            + " a playlist, list or group to lock it.",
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
}
