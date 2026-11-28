package com.tonton.player;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.RadioGroup;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

/** Add or edit a playlist. */
public class SourceActivity extends Activity {

    public static final String EXTRA_ID = "id";
    private static final int REQ_FILE = 7;
    private static final int[] REFRESH_VALUES = {-1, 0, 3, 6, 12, 24};
    private static final String[] REFRESH_LABELS = {
            "Off (only when I tap Refresh)", "Every time the app opens",
            "Every 3 hours", "Every 6 hours", "Every 12 hours", "Every 24 hours"};

    private Source source;
    private boolean editing;
    private String fileUri = "";

    private EditText name, url, server, username, password, userAgent;
    private RadioGroup type, format;
    private View fileGroup, xtreamGroup;
    private TextView fileLabel;
    private Spinner refresh;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_source);

        name = findViewById(R.id.name);
        url = findViewById(R.id.url);
        server = findViewById(R.id.server);
        username = findViewById(R.id.username);
        password = findViewById(R.id.password);
        userAgent = findViewById(R.id.userAgent);
        type = findViewById(R.id.type);
        format = findViewById(R.id.format);
        fileGroup = findViewById(R.id.fileGroup);
        xtreamGroup = findViewById(R.id.xtreamGroup);
        fileLabel = findViewById(R.id.fileLabel);
        Button delete = findViewById(R.id.delete);
        refresh = findViewById(R.id.refresh);
        ArrayAdapter<String> refreshAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, REFRESH_LABELS);
        refreshAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        refresh.setAdapter(refreshAdapter);

        String id = getIntent().getStringExtra(EXTRA_ID);
        source = id != null ? Store.source(this, id) : null;
        editing = source != null;
        if (!editing) source = new Source();

        if (editing) {
            ((TextView) findViewById(R.id.title)).setText("Edit playlist");
            delete.setVisibility(View.VISIBLE);
            name.setText(source.name);
            userAgent.setText(source.userAgent);
            switch (source.type) {
                case Source.TYPE_XTREAM:
                    type.check(R.id.typeXtream);
                    server.setText(source.server);
                    username.setText(source.username);
                    password.setText(source.password);
                    format.check("m3u8".equals(source.format) ? R.id.formatHls : R.id.formatTs);
                    break;
                case Source.TYPE_FILE:
                    type.check(R.id.typeFile);
                    fileUri = source.url;
                    fileLabel.setText(Uri.parse(fileUri).getLastPathSegment());
                    break;
                default:
                    type.check(R.id.typeUrl);
                    url.setText(source.url);
            }
        }
        int sel = 3;
        for (int i = 0; i < REFRESH_VALUES.length; i++) if (REFRESH_VALUES[i] == source.refreshHours) sel = i;
        refresh.setSelection(sel);
        updateVisibility();
        type.setOnCheckedChangeListener((g, checked) -> updateVisibility());

        findViewById(R.id.pickFile).setOnClickListener(v -> pickFile());
        findViewById(R.id.save).setOnClickListener(v -> save());
        findViewById(R.id.cancel).setOnClickListener(v -> finish());
        delete.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setMessage("Delete this playlist?")
                .setPositiveButton("Delete", (d, w) -> {
                    Store.deleteSource(this, source.id);
                    setResult(RESULT_OK);
                    finish();
                })
                .setNegativeButton("Cancel", null)
                .show());
    }

    private void updateVisibility() {
        int t = type.getCheckedRadioButtonId();
        url.setVisibility(t == R.id.typeUrl ? View.VISIBLE : View.GONE);
        fileGroup.setVisibility(t == R.id.typeFile ? View.VISIBLE : View.GONE);
        xtreamGroup.setVisibility(t == R.id.typeXtream ? View.VISIBLE : View.GONE);
    }

    private void pickFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try {
            startActivityForResult(i, REQ_FILE);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "No file picker on this device. Use a playlist link instead.",
                    Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_FILE || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {
        }
        fileUri = uri.toString();
        fileLabel.setText(uri.getLastPathSegment());
    }

    private static String text(EditText e) {
        return e.getText().toString().trim();
    }

    private void save() {
        int t = type.getCheckedRadioButtonId();
        source.name = text(name);
        source.userAgent = text(userAgent);
        source.refreshHours = REFRESH_VALUES[Math.max(0, refresh.getSelectedItemPosition())];

        if (t == R.id.typeXtream) {
            if (text(server).isEmpty() || text(username).isEmpty() || text(password).isEmpty()) {
                toast("Enter server, username and password");
                return;
            }
            source.type = Source.TYPE_XTREAM;
            source.server = Xtream.normalizeServer(text(server));
            source.username = text(username);
            source.password = text(password);
            source.format = format.getCheckedRadioButtonId() == R.id.formatHls ? "m3u8" : "ts";
            source.url = "";
        } else if (t == R.id.typeFile) {
            if (fileUri.isEmpty()) {
                toast("Choose a playlist file first");
                return;
            }
            source.type = Source.TYPE_FILE;
            source.url = fileUri;
        } else {
            String link = text(url);
            if (link.isEmpty()) {
                toast("Enter the playlist link");
                return;
            }
            if (!link.contains("://")) link = "http://" + link;
            // An Xtream get.php link loads faster and with proper groups via the Xtream API
            String[] xt = Xtream.fromGetPhpLink(link);
            if (xt != null) {
                source.type = Source.TYPE_XTREAM;
                source.server = xt[0];
                source.username = xt[1];
                source.password = xt[2];
                source.format = link.contains("output=m3u8") || link.contains("output=hls") ? "m3u8" : "ts";
                source.url = "";
            } else {
                source.type = Source.TYPE_URL;
                source.url = link;
            }
        }
        if (source.name.isEmpty()) {
            source.name = Source.TYPE_XTREAM.equals(source.type) ? source.username + " (Xtream)" : "My playlist";
        }
        Store.saveSource(this, source);
        Store.cacheFile(this, source.id).delete();
        Store.setCurrent(this, source.id);
        setResult(RESULT_OK);
        finish();
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
