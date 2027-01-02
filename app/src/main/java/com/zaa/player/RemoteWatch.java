package com.zaa.player;

import android.app.Activity;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;

/**
 * TV: notices when the remote seems to do nothing on the main screen, and logs why, so it reaches the crash reports
 * (see {@link CrashReports}): the highlight doesn't move, another app's window is taking the presses, or none arrive.
 * Each kind once per run. Only arrows, OK and Back are looked at, and places are named after the app's own layout.
 */
final class RemoteWatch {

    /** Another window in front for this long isn't a passing message. */
    private static final long TAKEN_AFTER_MS = 8_000;
    /** The remote never reached the screen this long, right after the device started. */
    private static final long SILENT_AFTER_MS = 20_000;
    private static final long JUST_STARTED_MS = 10 * 60_000;

    private static boolean saidStill, saidTaken, saidSilent;

    private final Activity a;
    private final Runnable onStuck;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final RemoteTrail trail = new RemoteTrail();
    private final Runnable checkWindow = this::checkWindow;
    private long shownAt, takenAt;
    private boolean shown;

    RemoteWatch(Activity a, Runnable onStuck) {
        this.a = a;
        this.onStuck = onStuck;
    }

    void resumed() {
        shown = true;
        shownAt = SystemClock.elapsedRealtime();
        watchWindow();
    }

    void windowFocus(boolean has) {
        if (has && takenAt > 0) {
            AppLog.i("remote", "the remote is back after " + (SystemClock.elapsedRealtime() - takenAt) / 1000 + " s");
            takenAt = 0;
        }
        if (shown) watchWindow();
    }

    void paused() {
        shown = false;
        handler.removeCallbacks(checkWindow);
        long up = SystemClock.elapsedRealtime(), here = up - shownAt;
        // (reopening the last channel leaves this screen without a press)
        if (saidSilent || trail.total() > 0 || here < SILENT_AFTER_MS || up > JUST_STARTED_MS
                || Store.resumeLast(a)) return;
        saidSilent = true;
        AppLog.e("remote", "no press reached the main screen in " + here / 1000 + " s" + details());
    }

    /** Every key, before the screen handles it. */
    void key(KeyEvent e) {
        if (e.getAction() != KeyEvent.ACTION_DOWN || e.getRepeatCount() > 0) return;
        char k = nameOf(e.getKeyCode());
        if (k == 0 || !trail.pressed(k, place())) return;
        if (!saidStill) {
            saidStill = true;
            AppLog.e("remote", "presses arrive but the highlight doesn't move" + details());
        }
        if (onStuck != null) onStuck.run(); // try to move the highlight back into the list, not just record it
    }

    private void watchWindow() {
        handler.removeCallbacks(checkWindow);
        if (!a.hasWindowFocus()) handler.postDelayed(checkWindow, TAKEN_AFTER_MS);
    }

    private void checkWindow() {
        if (!shown || a.hasWindowFocus() || takenAt > 0 || ownWindowHasIt()) return;
        takenAt = SystemClock.elapsedRealtime();
        if (saidTaken) return;
        saidTaken = true;
        AppLog.e("remote", "the app's window doesn't get the presses (another window has them, or none)" + details());
    }

    /** One of our own boxes (a menu, a question) is open and gets the presses, as it should. */
    private static boolean ownWindowHasIt() {
        if (Build.VERSION.SDK_INT < 29) return true; // can't tell: say nothing
        for (View v : android.view.inspector.WindowInspector.getGlobalWindowViews()) {
            if (v.hasWindowFocus()) return true;
        }
        return false;
    }

    private String details() {
        return " · device on for " + SystemClock.elapsedRealtime() / 1000 + " s, screen for "
                + (SystemClock.elapsedRealtime() - shownAt) / 1000 + " s"
                + " · window " + (a.hasWindowFocus() ? "ours" : "not ours")
                + (a.getWindow().getDecorView().isInTouchMode() ? ", touch mode" : "")
                + " · highlight " + place()
                + (WrongClock.behind() ? " · clock not set" : "")
                + " · last: " + trail;
    }

    /** "channels#12": the part of the screen that's highlighted, and which row. Never a channel's name. */
    private String place() {
        View f = a.getWindow().getDecorView().findFocus();
        if (f == null) return "nothing";
        String name = f.getClass().getSimpleName();
        if (f.getId() != View.NO_ID) {
            try {
                name = a.getResources().getResourceEntryName(f.getId());
            } catch (Exception ignored) {
            }
        } else if (f.getParent() instanceof ViewGroup) {
            name += "[" + ((ViewGroup) f.getParent()).indexOfChild(f) + "]";
        }
        return f instanceof AdapterView ? name + "#" + ((AdapterView<?>) f).getSelectedItemPosition() : name;
    }

    private static char nameOf(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP: return 'U';
            case KeyEvent.KEYCODE_DPAD_DOWN: return 'D';
            case KeyEvent.KEYCODE_DPAD_LEFT: return 'L';
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 'R';
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER: return 'O';
            case KeyEvent.KEYCODE_BACK: return 'B';
            default: return 0;
        }
    }
}
