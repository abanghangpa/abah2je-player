package com.zaa.player;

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

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import android.widget.Toast;

/** Add or edit a playlist. */
public class SourceActivity extends Activity {

    public static final String EXTRA_ID = "id";
    /** A link pasted into search: a GitHub repo opens as GitHub lists, anything else as a playlist link. */
    public static final String EXTRA_LINK = "link";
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
    private View fileGroup, xtreamGroup, repoGroup;
    private EditText repoUrl;
    private TextView repoStatus;
    /** Lists picked from the repo: {label, rawUrl}. */
    private final List<String[]> pickedParts = new ArrayList<>();
    private List<String[]> foundLists;   // everything found in the repo
    private String foundFor;             // repo link the found lists belong to
    private TextView fileLabel;
    private Spinner refresh;
    private Spinner drmType;
    private EditText drmLicense;
    private static final String[] DRM_TYPES = {"widevine", "playready", "clearkey"};
    private static final String[] DRM_LABELS = {"Widevine", "PlayReady", "ClearKey (licence server)"};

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
        repoGroup = findViewById(R.id.repoGroup);
        repoUrl = findViewById(R.id.repoUrl);
        repoStatus = findViewById(R.id.repoStatus);
        findViewById(R.id.findLists).setOnClickListener(v -> findLists());
        Button delete = findViewById(R.id.delete);
        refresh = findViewById(R.id.refresh);
        ArrayAdapter<String> refreshAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, REFRESH_LABELS);
        refreshAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        refresh.setAdapter(refreshAdapter);
        drmType = findViewById(R.id.drmType);
        drmLicense = findViewById(R.id.drmLicense);
        ArrayAdapter<String> drmAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, DRM_LABELS);
        drmAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        drmType.setAdapter(drmAdapter);


        String id = getIntent().getStringExtra(EXTRA_ID);
        source = id != null ? Store.source(this, id) : null;
        editing = source != null;
        if (!editing) source = new Source();
        for (int i = 0; i < DRM_TYPES.length; i++) if (DRM_TYPES[i].equals(source.drmType)) drmType.setSelection(i);
        drmLicense.setText(source.drmLicenseUrl);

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
                case Source.TYPE_REPO:
                    type.check(R.id.typeRepo);
                    repoUrl.setText(source.repo);
                    pickedParts.addAll(source.parts);
                    updateRepoStatus();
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
        String pasted = editing ? null : getIntent().getStringExtra(EXTRA_LINK);
        if (pasted != null && !pasted.isEmpty()) {
            if (RepoLists.isRepoPage(pasted)) {
                type.check(R.id.typeRepo);
                repoUrl.setText(pasted);
            } else {
                type.check(R.id.typeUrl);
                url.setText(RepoLists.directFileUrl(pasted));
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
        repoGroup.setVisibility(t == R.id.typeRepo ? View.VISIBLE : View.GONE);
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
        String lic = text(drmLicense);
        if (!lic.isEmpty() && !lic.startsWith("https://") && !lic.startsWith("http://")) {
            toast("The DRM licence must be a licence server address (https://…)");
            return;
        }
        source.drmLicenseUrl = lic;
        source.drmType = DRM_TYPES[Math.max(0, drmType.getSelectedItemPosition())];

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
        } else if (t == R.id.typeRepo) {
            if (pickedParts.isEmpty()) {
                toast("Tap Find playlists and pick at least one list");
                return;
            }
            source.type = Source.TYPE_REPO;
            source.repo = text(repoUrl);
            source.parts = new ArrayList<>(pickedParts);
            if (foundLists != null) {
                // remember everything the repo has now, so only lists added later count as new
                source.knownPaths = new ArrayList<>();
                for (String[] f : foundLists) source.knownPaths.add(f[2]);
                source.lastRepoScan = System.currentTimeMillis(); // just scanned
            }
            source.url = "";
            if (source.name.isEmpty()) {
                RepoLists.Ref ref = RepoLists.parse(source.repo);
                source.name = ref != null ? ref.repo : "GitHub lists";
            }
        } else if (t == R.id.typeFile) {
            if (fileUri.isEmpty()) {
                toast("Choose a playlist file first");
                return;
            }
            source.type = Source.TYPE_FILE;
            source.url = fileUri;
        } else {
            if (editing && Source.TYPE_LINKS.equals(source.type)) {
                // Saved links: the box holds the playlist itself (M3U text), not an address
                source.url = url.getText().toString().trim() + "\n";
                if (source.name.isEmpty()) source.name = "Saved links";
                Store.saveSource(this, source);
                Store.cacheFile(this, source.id).delete();
                setResult(RESULT_OK);
                finish();
                return;
            }
            String link = text(url);
            if (link.isEmpty()) {
                toast("Enter the playlist link");
                return;
            }
            if (!editing && YouTube.isYouTubeLinks(link)) {
                Source yt = Store.youTubeSource(this);
                if (yt != null) {
                    // one YouTube folder: add the link(s) to it instead of making another playlist
                    List<String> links = YouTube.links(yt.url);
                    int added = 0;
                    for (String l : YouTube.links(link)) {
                        if (!links.contains(l)) {
                            links.add(l);
                            added++;
                        }
                    }
                    yt.url = android.text.TextUtils.join("\n", links);
                    Store.saveSource(this, yt);
                    Store.cacheFile(this, yt.id).delete();
                    Store.setCurrent(this, yt.id);
                    toast(added > 0 ? "Added to your YouTube playlist" : "That link is already in your YouTube playlist");
                    setResult(RESULT_OK);
                    finish();
                    return;
                }
            }
            if (YouTube.isYouTubeLinks(link)) link = android.text.TextUtils.join("\n", YouTube.links(link));
            else if (!link.contains("://")) link = "http://" + link;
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
            source.name = Source.TYPE_XTREAM.equals(source.type) ? source.username + " (Xtream)"
                    : YouTube.isYouTubeLinks(source.url) ? "YouTube" : "My playlist";
        }
        Store.saveSource(this, source);
        Store.cacheFile(this, source.id).delete();
        Store.setCurrent(this, source.id);
        setResult(RESULT_OK);
        finish();
    }

    // ---------- GitHub repo lists ----------

    private void updateRepoStatus() {
        if (pickedParts.isEmpty()) {
            repoStatus.setText("No lists picked yet");
            return;
        }
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < pickedParts.size() && i < 4; i++) {
            if (i > 0) b.append(", ");
            b.append(pickedParts.get(i)[0]);
        }
        if (pickedParts.size() > 4) b.append(" +").append(pickedParts.size() - 4).append(" more");
        repoStatus.setText(pickedParts.size() + " picked: " + b);
    }

    private void findLists() {
        final String link = text(repoUrl);
        final RepoLists.Ref ref = RepoLists.parse(link);
        if (ref == null) {
            toast("That doesn't look like a GitHub repo link");
            return;
        }
        if (foundLists != null && link.equals(foundFor)) {
            showListPicker();
            return;
        }
        repoStatus.setText("Looking for playlists in " + ref.display() + "…");
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                final List<String[]> found = ChannelLoader.findRepoLists(getApplicationContext(), ref);
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    if (found.isEmpty()) {
                        repoStatus.setText("No .m3u playlists found there");
                        return;
                    }
                    foundLists = found;
                    foundFor = link;
                    updateRepoStatus();
                    showListPicker();
                });
            } catch (final Exception e) {
                final String why = ChannelLoader.repoError(e);
                AppLog.e("repo", ref.display() + ": couldn't read the repo (" + why + ")");
                runOnUiThread(() -> repoStatus.setText("Couldn't read the repo: " + why
                        + (pickedParts.isEmpty() ? "" : ". Your picked lists still work.")));
            }
        });
    }

    private void showListPicker() {
        final String[] labels = new String[foundLists.size()];
        final boolean[] checked = new boolean[foundLists.size()];
        Set<String> already = new HashSet<>();
        for (String[] p : pickedParts) already.add(p[1]);
        for (int i = 0; i < foundLists.size(); i++) {
            labels[i] = foundLists.get(i)[0];
            checked[i] = already.contains(foundLists.get(i)[1]);
        }
        new AlertDialog.Builder(this)
                .setTitle("Pick lists (" + foundLists.size() + " found)")
                .setMultiChoiceItems(labels, checked, (d, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("Done", (d, w) -> {
                    pickedParts.clear();
                    for (int i = 0; i < checked.length; i++) {
                        if (checked[i]) pickedParts.add(foundLists.get(i).clone());
                    }
                    updateRepoStatus();
                })
                .setNeutralButton(allChecked(checked) ? "Select none" : "Select all", (d, w) -> {
                    boolean all = !allChecked(checked);
                    pickedParts.clear();
                    if (all) for (String[] f : foundLists) pickedParts.add(f.clone());
                    updateRepoStatus();
                    showListPicker();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static boolean allChecked(boolean[] c) {
        for (boolean b : c) if (!b) return false;
        return c.length > 0;
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
