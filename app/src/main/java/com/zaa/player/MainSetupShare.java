package com.zaa.player;

import android.app.AlertDialog;
import android.content.Intent;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.List;

/**
 * Main screen: sending/receiving the setup between devices, setup files, logs and crash reports.
 * Part of {@link MainActivity}, split into layers to keep each file small: MainBase -> MainLibrary -> MainGroups -> MainOffline -> MainWatching -> MainRowActions -> MainParental -> MainSetupShare -> MainSettings -> MainActivity.
 */
abstract class MainSetupShare extends MainParental {
    java.net.ServerSocket setupReceiver;
    AlertDialog receiveDialog;

    // ---------- share setup between devices ----------

    void showShareSetup() {
        String[] items = {
                "📤 Send to a TV box on the same Wi-Fi",
                "📥 Receive from a phone (shows a code)",
                "💾 Save / share as a file (backup)",
                "📂 Restore from a file"};
        new TvDialog(this)
                .setTitle("Share setup")
                .setItems(items, (d, which) -> {
                    if (which == 0) showSendSetup();
                    else if (which == 1) showReceiveSetup();
                    else if (which == 2) shareSetupFile();
                    else pickSetupFile();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    void showSendSetup() {
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        final EditText address = new EditText(this);
        address.setHint("TV address, e.g. 192.168.1.23");
        address.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        final EditText code = new EditText(this);
        code.setHint("Code shown on the TV, e.g. K7M2-Q9XP");
        code.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        box.addView(address);
        box.addView(code);
        new TvDialog(this)
                .setTitle("Send setup to TV box")
                .setMessage("On the TV box open Settings → Share setup → Receive, then type what it shows. "
                        + "Your playlist links and logins are included.")
                .setView(box)
                .setPositiveButton("Send", (d, w) -> {
                    final String a = address.getText().toString();
                    final String c = code.getText().toString();
                    final android.content.Context app = getApplicationContext();
                    Toast.makeText(this, "Sending…", Toast.LENGTH_SHORT).show();
                    exec.execute(() -> {
                        String msg;
                        try {
                            SetupTransfer.send(app, a, c);
                            msg = "Setup sent to the TV ✓";
                            AppLog.i("setup", "sent to TV");
                        } catch (Exception e) {
                            msg = "Couldn't send: " + (e.getMessage() != null ? e.getMessage()
                                    : "is the TV on the same Wi-Fi and showing the code?");
                        }
                        final String m = msg;
                        runOnUiThread(() -> Toast.makeText(this, m, Toast.LENGTH_LONG).show());
                    });
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    void showReceiveSetup() {
        String ip = SetupTransfer.localAddress();
        if (ip == null) {
            Toast.makeText(this, "Connect this device to Wi-Fi or a network cable first", Toast.LENGTH_LONG).show();
            return;
        }
        final String code = SetupTransfer.newCode();
        try {
            stopReceiver();
            setupReceiver = SetupTransfer.receive(code, new SetupTransfer.Received() {
                @Override
                public void onSetup(String json, String from) {
                    runOnUiThread(() -> confirmReceivedSetup(json, from));
                }

                @Override
                public void onGaveUp() {
                    runOnUiThread(() -> {
                        stopReceiver();
                        if (receiveDialog != null && receiveDialog.isShowing()) receiveDialog.dismiss();
                        receiveDialog = null;
                        AppLog.w("setup", "receiving stopped after " + SetupTransfer.MAX_WRONG + " wrong codes");
                        new TvDialog(MainSetupShare.this)
                                .setTitle("Stopped receiving")
                                .setMessage(SetupTransfer.MAX_WRONG + " tries used a wrong code, so this TV stopped "
                                        + "listening to be safe. Start Receive again for a new code. If it keeps "
                                        + "happening, someone else on this network may be trying codes.")
                                .setPositiveButton("OK", null)
                                .show();
                    });
                }
            });
        } catch (Exception e) {
            Toast.makeText(this, "Couldn't start receiving: " + e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }
        receiveDialog = new TvDialog(this)
                .setTitle("Waiting for your phone…")
                .setMessage("On your phone: Settings → Share setup → Send, and enter\n\n"
                        + "Address:  " + ip + "\nCode:  " + code + "\n\nKeep this screen open until it's received.")
                .setNegativeButton("Stop", (d, w) -> stopReceiver())
                .setOnDismissListener(d -> stopReceiver())
                .show();
    }

    void stopReceiver() {
        if (setupReceiver != null) {
            try {
                setupReceiver.close();
            } catch (Exception ignored) {
            }
            setupReceiver = null;
        }
    }

    /** A setup arrived with the right code: show what it contains and ask before using it. */
    void confirmReceivedSetup(final String json, String from) {
        stopReceiver();
        if (receiveDialog != null && receiveDialog.isShowing()) receiveDialog.dismiss();
        receiveDialog = null;
        int playlists = 0, favourites = 0;
        try {
            org.json.JSONObject o = new org.json.JSONObject(json.trim());
            org.json.JSONArray a = o.optJSONArray("sources");
            if (a != null) playlists = a.length();
            org.json.JSONArray f = o.optJSONArray("favourites");
            if (f != null) favourites = f.length();
        } catch (Exception ignored) {
        }
        new TvDialog(this)
                .setTitle("Use this setup?")
                .setMessage("Received from " + from + ":\n\n" + playlists + (playlists == 1 ? " playlist" : " playlists")
                        + ", " + favourites + " favourites and settings.\n\nIt's added to what's on this device.")
                .setPositiveButton("Use it", (d, w) -> applyReceivedSetup(json))
                .setNegativeButton("Cancel", null)
                .show();
    }

    void applyReceivedSetup(String json) {
        stopReceiver();
        if (receiveDialog != null && receiveDialog.isShowing()) receiveDialog.dismiss();
        receiveDialog = null;
        try {
            String summary = SetupTransfer.importSetup(this, json);
            AppLog.i("setup", "received: " + summary);
            Dedupe.neverMerge = Store.neverMerge(this);
            sortAz = Store.sortAz(this);
            updateSortButton();
            reloadEverything();
            new TvDialog(this).setTitle("Setup received ✓").setMessage(summary)
                    .setPositiveButton("OK", null).show();
        } catch (Exception e) {
            Toast.makeText(this, "Couldn't use that setup: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    void shareSetupFile() {
        try {
            File dir = new File(getCacheDir(), "shared");
            dir.mkdirs();
            File f = new File(dir, "abah2jer-setup.json");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                out.write(SetupTransfer.export(this).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(this,
                    getPackageName() + ".files", f);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("application/json");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.putExtra(Intent.EXTRA_SUBJECT, "abah2jer setup");
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, "Save or send setup (contains your playlist logins)"));
        } catch (Exception e) {
            Toast.makeText(this, "Couldn't create the file: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    void pickSetupFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try {
            startActivityForResult(i, REQ_IMPORT);
        } catch (Exception e) {
            Toast.makeText(this, "No file picker on this device. Use \"Receive from a phone\" instead.",
                    Toast.LENGTH_LONG).show();
        }
    }

    // ---------- logs ----------

    void showLogs(final boolean problemsOnly) {
        List<String> lines = AppLog.lines(problemsOnly, 400);
        java.util.Collections.reverse(lines); // newest first
        TextView tv = new TextView(this);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setTextSize(11);
        tv.setTextColor(0xFFDDE3EA);
        tv.setTextIsSelectable(!Tv.is(this)); // (selectable text keeps the remote's arrows to itself)
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        tv.setPadding(pad, pad, pad, pad);
        tv.setText(lines.isEmpty() ? (problemsOnly ? "No problems recorded." : "Nothing logged yet.")
                : android.text.TextUtils.join("\n", lines));
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(tv);
        android.app.AlertDialog box = new TvDialog(this)
                .setTitle((problemsOnly ? "Logs: problems only (newest first)" : "Logs (newest first)")
                        + (Tv.is(this) ? "   ▲▼ scroll   ◀▶ buttons" : ""))
                .setView(sv)
                .setPositiveButton("Share", (d, w) -> shareLogs())
                .setNeutralButton(problemsOnly ? "Show all" : "Problems only", (d, w) -> showLogs(!problemsOnly))
                .setNegativeButton("Clear", (d, w) -> new TvDialog(this)
                        .setMessage("Clear the log?")
                        .setPositiveButton("Clear", (d2, w2) -> AppLog.clear())
                        .setNegativeButton("Cancel", null).show())
                .show();
        if (Tv.is(this)) TvDialog.scrollWithArrows(sv, box);
    }

    void shareLogs() {
        try {
            List<String> lines = AppLog.lines(false, 20000);
            File dir = new File(getCacheDir(), "shared");
            dir.mkdirs();
            File f = new File(dir, "abah2jer-log.txt");
            try (java.io.FileWriter w = new java.io.FileWriter(f)) {
                w.write("abah2jer log · " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                        + " · Android " + android.os.Build.VERSION.RELEASE + "\n"
                        + "(links are shortened: no logins, passwords or tokens)\n\n");
                for (String l : lines) w.write(l + "\n");
            }
            android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(this, getPackageName() + ".files", f);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.putExtra(Intent.EXTRA_SUBJECT, "abah2jer log");
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, "Share log"));
        } catch (Exception e) {
            Toast.makeText(this, "Couldn't share the log: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    // ---------- crash report from the last run ----------

    void showCrashReportIfAny() {
        final File f = new File(getFilesDir(), App.CRASH_FILE);
        if (!f.exists()) return;
        String report;
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            report = new String(Http.readAll(in), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            f.delete();
            return;
        }
        final String text = report;
        new TvDialog(this)
                .setTitle("abah2jer closed unexpectedly last time")
                .setMessage("A crash report was saved. Sharing it helps get the problem fixed.")
                .setPositiveButton("Share report", (d, w) -> {
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("text/plain");
                    send.putExtra(Intent.EXTRA_SUBJECT, "abah2jer crash report");
                    send.putExtra(Intent.EXTRA_TEXT, text);
                    try {
                        startActivity(Intent.createChooser(send, "Share crash report"));
                    } catch (Exception ignored) {
                    }
                    f.delete();
                })
                .setNeutralButton("Show", (d, w) -> {
                    new TvDialog(this).setTitle("Crash report").setMessage(text)
                            .setPositiveButton("Close", null).show();
                    f.delete();
                })
                .setNegativeButton("Dismiss", (d, w) -> f.delete())
                .show();
    }
}
