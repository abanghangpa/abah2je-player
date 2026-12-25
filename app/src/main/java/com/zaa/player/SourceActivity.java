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
    private View fileGroup, xtreamGroup, repoGroup, jsonGroup;
    private EditText jsonUrl, jsonTemplate;
    private TextView jsonStatus;
    private EditText repoUrl;
    private TextView repoStatus;
    /** Lists picked from the repo: {label, rawUrl}. */
    private final List<String[]> pickedParts = new ArrayList<>();
    /** Several lists picked: save each as its own playlist instead of one playlist holding them all. */
    private boolean splitParts;
    private List<String[]> foundLists;   // everything found in the repo
    private String foundFor;             // repo link the found lists belong to
    /** Folders confirmed (by looking inside two files) to hold one stream per file: one row each in the picker. */
    private final Set<String> streamFolders = new HashSet<>();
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
        if (isTvDevice()) addFocusRings(findViewById(android.R.id.content));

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
        jsonGroup = findViewById(R.id.jsonGroup);
        jsonUrl = findViewById(R.id.jsonUrl);
        jsonTemplate = findViewById(R.id.jsonTemplate);
        jsonStatus = findViewById(R.id.jsonStatus);
        findViewById(R.id.jsonTest).setOnClickListener(v -> testJson());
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
        if (Managed.isManaged(source)) { // the built-in playlist can't be edited
            Toast.makeText(this, "This playlist is built in and can't be changed.", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        editing = source != null;
        if (!editing) source = new Source();
        for (int i = 0; i < DRM_TYPES.length; i++) if (DRM_TYPES[i].equals(source.drmType)) drmType.setSelection(i);
        drmLicense.setText(source.drmLicenseUrl);

        if (editing) {
            ((TextView) findViewById(R.id.title)).setText("Edit playlist");
            // remote: Delete at the top, next to the title; touch: at the bottom by Save
            (isTvDevice() ? findViewById(R.id.deleteTop) : delete).setVisibility(View.VISIBLE);
            // remote: start on the name, not on Delete, which now sits first in the top row
            if (isTvDevice()) name.requestFocus();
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
                    ((android.widget.CheckBox) findViewById(R.id.autoAddNew)).setChecked(source.autoAddNew);
                    pickedParts.addAll(source.parts);
                    updateRepoStatus();
                    break;
                case Source.TYPE_JSON:
                    type.check(R.id.typeJson);
                    jsonUrl.setText(source.url);
                    jsonTemplate.setText(source.linkTemplate);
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
            } else if (RepoLists.accountOf(pasted) != null) {
                // a GitHub account: pick one of its repos straight away
                type.check(R.id.typeRepo);
                repoUrl.setText(pasted);
                repoUrl.post(this::findLists);
            } else if (WebFolders.isFolderLink(pasted)) {
                // a site or folder: look through it for playlists straight away
                type.check(R.id.typeRepo);
                repoUrl.setText(pasted);
                repoUrl.post(this::findLists);
            } else {
                type.check(R.id.typeUrl);
                url.setText(RepoLists.directFileUrl(pasted));
            }
        }
        int sel = 3;
        for (int i = 0; i < REFRESH_VALUES.length; i++) if (REFRESH_VALUES[i] == source.refreshHours) sel = i;
        refresh.setSelection(sel);
        updateVisibility();
        type.setOnCheckedChangeListener((g, checked) -> {
            updateVisibility();
            // a new GitHub-lists playlist can be huge: refresh daily unless you choose otherwise
            if (!editing && checked == R.id.typeRepo && REFRESH_VALUES[refresh.getSelectedItemPosition()] == 6) {
                for (int i = 0; i < REFRESH_VALUES.length; i++) if (REFRESH_VALUES[i] == 24) refresh.setSelection(i);
            }
        });

        kodi = new KodiImporter(this, kodiTarget());
        View kodiButton = findViewById(R.id.kodiImport);
        kodiButton.setVisibility(editing ? View.GONE : View.VISIBLE);
        kodiButton.setOnClickListener(v -> kodi.start());

        findViewById(R.id.pickFile).setOnClickListener(v -> pickFile());
        findViewById(R.id.save).setOnClickListener(v -> save());
        findViewById(R.id.cancel).setOnClickListener(v -> finish());
        final Runnable confirmDelete = () -> new TvDialog(this)
                .setMessage("Delete this playlist?")
                .setPositiveButton("Delete", (d, w) -> {
                    Store.deleteSource(this, source.id);
                    setResult(RESULT_OK);
                    finish();
                })
                .setNegativeButton("Cancel", null)
                .show();
        // a playlist a parent locked needs the PIN to delete, as it does from the main screen
        View.OnClickListener askDelete = v -> {
            if (Store.pinHash(this) != null && Store.locked(this).contains(Library.P_PREFIX + source.id)) {
                askPinThen(confirmDelete);
            } else {
                confirmDelete.run();
            }
        };
        delete.setOnClickListener(askDelete);
        findViewById(R.id.deleteTop).setOnClickListener(askDelete);
    }

    private void updateVisibility() {
        int t = type.getCheckedRadioButtonId();
        url.setVisibility(t == R.id.typeUrl ? View.VISIBLE : View.GONE);
        fileGroup.setVisibility(t == R.id.typeFile ? View.VISIBLE : View.GONE);
        xtreamGroup.setVisibility(t == R.id.typeXtream ? View.VISIBLE : View.GONE);
        repoGroup.setVisibility(t == R.id.typeRepo ? View.VISIBLE : View.GONE);
        jsonGroup.setVisibility(t == R.id.typeJson ? View.VISIBLE : View.GONE);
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
        if (requestCode == KodiImporter.REQ_ZIP) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) kodi.onZipPicked(data.getData());
            return;
        }
        if (requestCode != REQ_FILE || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {
        }
        fileUri = uri.toString();
        fileLabel.setText(uri.getLastPathSegment());
    }

    // ---------- Kodi add-on import ----------

    private KodiImporter kodi;

    /** What the Kodi import found fills this screen in; you check it and tap Save. */
    private KodiImporter.Target kodiTarget() {
        return new KodiImporter.Target() {
            @Override
            public void usePlaylist(String n, String link) {
                type.check(R.id.typeUrl);
                url.setText(link);
                if (!n.isEmpty() && text(name).isEmpty()) name.setText(n);
                toast("Playlist link filled in. Check it and tap Save.");
            }

            @Override
            public void useXtream(String n, String srv, String user, String pass) {
                type.check(R.id.typeXtream);
                server.setText(srv);
                username.setText(user);
                password.setText(pass);
                if (text(name).isEmpty()) name.setText(n);
                toast("Xtream login filled in. Check it and tap Save.");
            }

            @Override
            public void useJson(String n, String listUrl, String pattern) {
                type.check(R.id.typeJson);
                jsonUrl.setText(listUrl);
                jsonTemplate.setText(pattern);
                if (text(name).isEmpty()) name.setText(n);
                // check straight away: the pattern's placeholders may need adjusting for this list
                testJson();
                toast("JSON channel list filled in. Check the Test result, adjust the pattern if needed, then Save.");
            }

            @Override
            public void useStreams(String n, String m3u) {
                // kept as a playlist file inside the app, so it loads like any M3U file
                java.io.File dir = new java.io.File(getFilesDir(), "kodi");
                String safe = n.replaceAll("[^A-Za-z0-9 ._-]", "").trim();
                if (safe.isEmpty()) safe = "kodi";
                java.io.File f = new java.io.File(dir, safe + "-" + System.currentTimeMillis() + ".m3u");
                try {
                    if (!dir.isDirectory() && !dir.mkdirs()) throw new java.io.IOException("can't make folder");
                    try (java.io.OutputStream out = new java.io.FileOutputStream(f)) {
                        out.write(m3u.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    }
                } catch (java.io.IOException e) {
                    toast("Couldn't save the streams: " + e.getMessage());
                    return;
                }
                type.check(R.id.typeFile);
                fileUri = Uri.fromFile(f).toString();
                fileLabel.setText(f.getName());
                if (text(name).isEmpty()) name.setText(n);
                toast("Streams ready as a playlist. Tap Save.");
            }
        };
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
            if (splitParts && !editing && pickedParts.size() > 1) {
                saveSeparate();
                return;
            }
            if (RepoLists.accountOf(text(repoUrl)) != null) {
                toast("That's a GitHub account: tap Find playlists and pick one of its repos first");
                return;
            }
            source.type = Source.TYPE_REPO;
            source.repo = text(repoUrl);
            if (RepoLists.parse(source.repo) == null && !source.repo.contains("://")) source.repo = "https://" + source.repo;
            source.autoAddNew = ((android.widget.CheckBox) findViewById(R.id.autoAddNew)).isChecked();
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
                source.name = ref != null ? ref.repo : WebFolders.display(source.repo);
            }
        } else if (t == R.id.typeJson) {
            String link = text(jsonUrl);
            if (link.isEmpty()) {
                toast("Enter the channel list link");
                return;
            }
            if (!link.contains("://")) link = "https://" + link;
            String pattern = text(jsonTemplate);
            if (!pattern.isEmpty() && !pattern.contains("://")) {
                toast("The link pattern must be a full link (https://…)");
                return;
            }
            source.type = Source.TYPE_JSON;
            source.url = link;
            source.linkTemplate = pattern;
            if (source.name.isEmpty()) {
                String host = KodiImport.hostOf(link);
                source.name = host.isEmpty() ? "JSON channels" : host;
            }
        } else if (t == R.id.typeFile) {
            if (fileUri.isEmpty()) {
                toast("Choose a playlist file first");
                return;
            }
            if (!editing && KodiImporter.isKodiLink(Uri.decode(fileUri))) {
                kodi.openLink(fileUri); // a Kodi zip picked as a playlist file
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
            if (!editing && Stremio.manifestLink(link) != null) {
                // an AIOStreams / Stremio add-on isn't a playlist: it goes to Home Theatre
                if (Store.locked(this).contains(TheatreStore.LOCK_KEY) && !MainBase.unlocked) {
                    toast("Home Theatre is locked: open it from the main screen");
                    return;
                }
                startActivity(new Intent(this, TheatreActivity.class)
                        .putExtra(TheatreActivity.EXTRA_LINK, Stremio.manifestLink(link)));
                finish();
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
            if (!editing && KodiImporter.isKodiLink(link)) {
                // a Kodi add-on / repo isn't a playlist: look inside it instead of saving junk channels
                kodi.openLink(link.contains("://") ? link : "http://" + link);
                return;
            }
            if (!editing && !folderChecked && WebFolders.mightBeFolder(link.contains("://") ? link : "https://" + link)) {
                checkFolder(link.contains("://") ? link : "https://" + link);
                return;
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

    // ---------- a web folder typed as a playlist link ----------

    /** The playlist link was checked: it's a real playlist (or couldn't be told), so Save goes ahead. */
    private boolean folderChecked;

    /**
     * A link like "i.mjh.nz" may be a site's folders of playlists rather than one playlist. If it's a web
     * page, switch to picking lists from its folders; otherwise save it as the playlist it is.
     */
    private void checkFolder(final String link) {
        final View saveButton = findViewById(R.id.save);
        saveButton.setEnabled(false);
        toast("Checking the link…");
        Executors.newSingleThreadExecutor().execute(() -> {
            String html = null;
            try {
                html = ChannelLoader.webPage(link);
            } catch (Exception e) {
                AppLog.w("repo", link + ": couldn't check it (" + e.getMessage() + ")");
            }
            final boolean folder = html != null;
            runOnUiThread(() -> {
                if (isFinishing()) return;
                saveButton.setEnabled(true);
                if (folder) {
                    AppLog.i("repo", link + ": a web page, looking through its folders for playlists");
                    type.check(R.id.typeRepo);
                    repoUrl.setText(link);
                    findLists();
                } else {
                    folderChecked = true;
                    save();
                }
            });
        });
    }

    // ---------- JSON channel lists ----------

    /** Reads the list with the pattern and shows how many channels it gives, with an example link. */
    private void testJson() {
        String link = text(jsonUrl);
        if (link.isEmpty()) {
            jsonStatus.setText("Enter the channel list link first");
            return;
        }
        final String url = link.contains("://") ? link : "https://" + link;
        final String pattern = text(jsonTemplate);
        final String ua = text(userAgent);
        jsonStatus.setText("Reading the list…");
        Executors.newSingleThreadExecutor().execute(() -> {
            String msg;
            try {
                JsonChannels.Result r = ChannelLoader.readJson(getApplicationContext(), url, ua, pattern);
                StringBuilder b = new StringBuilder();
                b.append(String.format(java.util.Locale.US, "%,d channels", r.items.size()));
                if (r.skipped > 0) {
                    b.append(String.format(java.util.Locale.US, ", %,d left out", r.skipped));
                    if (!r.missing.isEmpty()) b.append(" (no ").append(JsonChannels.missingText(r)).append(")");
                    else if (pattern.isEmpty()) b.append(" (no link of their own: add a pattern)");
                }
                if (!r.items.isEmpty()) {
                    JsonChannels.Item it = r.items.get(0);
                    b.append("\nFirst: ").append(it.name).append(" → ").append(it.url);
                }
                msg = b.toString();
            } catch (Exception e) {
                msg = "Couldn't read it: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
            final String show = msg;
            runOnUiThread(() -> {
                if (!isFinishing()) jsonStatus.setText(show);
            });
        });
    }

    // ---------- GitHub repo lists ----------

    /** Most separate playlists made from one pick: more than this would bury the playlist menu. */
    static final int MAX_SEPARATE = 100;

    /** Several files picked: one playlist holding them all, or one playlist per file? */
    private void askOneOrSeparate() {
        final int n = pickedParts.size();
        String[] choices = {
                "One playlist  ·  all " + n + " files together",
                n <= MAX_SEPARATE ? n + " separate playlists  ·  one per file"
                        : n + " separate playlists  ·  too many (" + MAX_SEPARATE + " at most)"};
        new TvDialog(this)
                .setTitle("Add " + n + " files as")
                .setItems(choices, (d, which) -> {
                    if (which == 1 && n > MAX_SEPARATE) {
                        toast("Pick " + MAX_SEPARATE + " files or fewer to add them as separate playlists");
                        splitParts = false;
                    } else {
                        splitParts = which == 1;
                    }
                    updateRepoStatus();
                })
                .show(); // closed without choosing: one playlist
    }

    /**
     * Saves each picked file as its own playlist, named after the file (with the name you typed in front,
     * if any). They don't pick up new lists by themselves: that would put every new file in every one.
     */
    private void saveSeparate() {
        String prefix = source.name;
        String repoLink = text(repoUrl);
        if (RepoLists.parse(repoLink) == null && !repoLink.contains("://")) repoLink = "https://" + repoLink;
        List<String> known = new ArrayList<>();
        if (foundLists != null) for (String[] f : foundLists) known.add(f[2]);
        String first = null;
        for (String[] part : pickedParts) {
            Source s = new Source();
            s.type = Source.TYPE_REPO;
            s.repo = repoLink;
            s.parts = new ArrayList<>();
            s.parts.add(part.clone());
            s.autoAddNew = false;
            s.knownPaths = new ArrayList<>(known);
            s.lastRepoScan = foundLists != null ? System.currentTimeMillis() : 0;
            s.userAgent = source.userAgent;
            s.refreshHours = source.refreshHours;
            s.drmType = source.drmType;
            s.drmLicenseUrl = source.drmLicenseUrl;
            String label = part[0] == null || part[0].isEmpty() ? "Playlist" : part[0];
            s.name = prefix.isEmpty() ? label : prefix + " · " + label;
            Store.saveSource(this, s);
            Store.cacheFile(this, s.id).delete();
            if (first == null) first = s.id;
        }
        AppLog.i("repo", "added " + pickedParts.size() + " separate playlists from " + AppLog.safe(repoLink));
        Store.setCurrent(this, first);
        toast(pickedParts.size() + " playlists added");
        setResult(RESULT_OK);
        finish();
    }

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
        repoStatus.setText(pickedParts.size() + " files picked: " + b
                + (splitParts ? "\nSaved as " + pickedParts.size() + " separate playlists" : ""));
    }

    private void findLists() {
        String typed = text(repoUrl);
        if (RepoLists.parse(typed) == null && !typed.isEmpty() && !typed.contains("://")) typed = "https://" + typed;
        final String link = typed;
        final String account = RepoLists.accountOf(link);
        if (account != null) {
            pickAccountRepo(account);
            return;
        }
        if (RepoLists.parse(link) == null && !WebFolders.isWebLink(link)) {
            toast("Enter a GitHub repo or account link, or a web folder link");
            return;
        }
        final String where = ChannelLoader.listsDisplay(link);
        if (foundLists != null && link.equals(foundFor)) {
            showListPicker();
            return;
        }
        repoStatus.setText(RepoLists.parse(link) != null ? "Looking for playlists in " + where + "…"
                : "Looking through " + where + "'s folders for playlists… (can take a minute)");
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                final List<String[]> found = ChannelLoader.findLists(getApplicationContext(), link);
                final boolean cut = ChannelLoader.lastListingCut;
                final Set<String> streams = findStreamFolders(found);
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    if (found.isEmpty()) {
                        repoStatus.setText(RepoLists.parse(link) != null ? "No playlists (.m3u or .txt) found there"
                                : "No playlists or JSON channel lists found in those folders");
                        return;
                    }
                    foundLists = found;
                    foundFor = link;
                    streamFolders.clear();
                    streamFolders.addAll(streams);
                    updateRepoStatus();
                    if (cut) {
                        new TvDialog(this)
                                .setTitle("Part of this repo is missing")
                                .setMessage("This repo has so many files that GitHub only listed some of them, "
                                        + "so some lists may not appear.\n\nTo see everything in one section, "
                                        + "link that folder instead, e.g. github.com/owner/repo/tree/main/FolderName")
                                .setPositiveButton("Continue", (d, w) -> showListPicker())
                                .show();
                    } else {
                        showListPicker();
                    }
                });
            } catch (final Exception e) {
                final String why = ChannelLoader.listsError(link, e);
                AppLog.e("repo", where + ": couldn't read it (" + why + ")");
                runOnUiThread(() -> repoStatus.setText("Couldn't read " + where + ": " + why
                        + (pickedParts.isEmpty() ? "" : ". Your picked lists still work.")));
            }
        });
    }

    /** A GitHub account link: lists its repos to pick one, then looks for that repo's lists. */
    private void pickAccountRepo(final String owner) {
        repoStatus.setText("Looking for " + owner + "'s repos…");
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                final List<String[]> repos = ChannelLoader.accountRepos(getApplicationContext(), owner);
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    if (repos.isEmpty()) {
                        repoStatus.setText(owner + " has no public repos");
                        return;
                    }
                    if (repos.size() == 1) {
                        openAccountRepo(owner, repos.get(0)[0]);
                        return;
                    }
                    repoStatus.setText(repos.size() + " repos in " + owner + ": pick one");
                    CharSequence[] names = new CharSequence[repos.size()];
                    for (int i = 0; i < names.length; i++) {
                        String[] r = repos.get(i);
                        names[i] = r[1].isEmpty() ? r[0] : r[0] + "\n" + (r[1].length() > 80 ? r[1].substring(0, 79) + "…" : r[1]);
                    }
                    new TvDialog(this)
                            .setTitle(owner + "'s repos")
                            .setItems(names, (d, w) -> openAccountRepo(owner, repos.get(w)[0]))
                            .setNegativeButton("Cancel", null)
                            .show();
                });
            } catch (final Exception e) {
                final String why = ChannelLoader.listsError("https://github.com/" + owner, e);
                AppLog.e("repo", owner + ": couldn't list repos (" + why + ")");
                runOnUiThread(() -> repoStatus.setText("Couldn't read " + owner + "'s repos: " + why));
            }
        });
    }

    private void openAccountRepo(String owner, String repo) {
        repoUrl.setText("https://github.com/" + owner + "/" + repo);
        findLists();
    }

    /** Folder part of a list's path ("LiveTV/Malaysia/LiveTV.m3u" -> "LiveTV/Malaysia"), "(top)" at the top. */
    private static String folderOf(String[] f) {
        String path = f.length > 2 ? f[2] : "";
        int i = path.lastIndexOf('/');
        return i > 0 ? path.substring(0, i) : "(top)";
    }

    /** Readable folder names: the last part with its country ("Russia (StreamsTV-RU)"), the full path if that's ambiguous. */
    private static java.util.Map<String, String> folderNames(List<String[]> lists) {
        java.util.Map<String, Integer> lastCount = new java.util.HashMap<>();
        Set<String> folders = new java.util.LinkedHashSet<>();
        for (String[] f : lists) folders.add(folderOf(f));
        for (String folder : folders) {
            String last = folder.substring(folder.lastIndexOf('/') + 1);
            lastCount.put(last, lastCount.containsKey(last) ? lastCount.get(last) + 1 : 1);
        }
        java.util.Map<String, String> out = new java.util.HashMap<>();
        java.util.Map<String, Integer> titleCount = new java.util.HashMap<>();
        for (String folder : folders) {
            String t = "(top)".equals(folder) ? "Top of the repo" : RepoLists.folderTitle(folder, 1);
            out.put(folder, t);
            titleCount.put(t, titleCount.containsKey(t) ? titleCount.get(t) + 1 : 1);
        }
        for (String folder : folders) { // two folders share a name: show one more level
            if (titleCount.get(out.get(folder)) > 1) out.put(folder, RepoLists.folderTitle(folder, 2));
        }
        return out;
    }

    /**
     * Folders that look like one-stream-per-file folders (20+ files, mostly .m3u8) are confirmed by
     * opening two of their files: some repos use .m3u8 for real playlists, which must stay pickable one by one.
     */
    private Set<String> findStreamFolders(List<String[]> found) {
        java.util.LinkedHashMap<String, List<String[]>> byFolder = new java.util.LinkedHashMap<>();
        for (String[] f : found) {
            String folder = folderOf(f);
            if (!byFolder.containsKey(folder)) byFolder.put(folder, new ArrayList<>());
            byFolder.get(folder).add(f);
        }
        Set<String> out = new HashSet<>();
        for (java.util.Map.Entry<String, List<String[]>> e : byFolder.entrySet()) {
            List<String> paths = new ArrayList<>();
            for (String[] f : e.getValue()) paths.add(f.length > 2 ? f[2] : "");
            if (!RepoLists.maybeStreamFolder(paths)) continue;
            List<String[]> files = e.getValue();
            boolean first = ChannelLoader.isStreamFile(files.get(0)[1]);
            boolean other = first && ChannelLoader.isStreamFile(files.get(files.size() / 2)[1]);
            if (first && other) out.add(e.getKey());
            AppLog.i("repo", e.getKey() + ": " + files.size() + " .m3u8 files, "
                    + (first && other ? "one stream each" : "real playlists"));
        }
        return out;
    }

    /** A row in the picker: one list, or a whole folder of one-stream files. */
    private static final class PickRow {
        final String text, search;
        final List<Integer> items = new ArrayList<>();
        boolean folder;

        PickRow(String text, String search) {
            this.text = text;
            this.search = search.toLowerCase(java.util.Locale.ROOT);
        }
    }

    private List<PickRow> pickRows() {
        java.util.Map<String, String> names = folderNames(foundLists);
        java.util.LinkedHashMap<String, List<Integer>> byFolder = new java.util.LinkedHashMap<>();
        for (int i = 0; i < foundLists.size(); i++) {
            String folder = folderOf(foundLists.get(i));
            if (!byFolder.containsKey(folder)) byFolder.put(folder, new ArrayList<>());
            byFolder.get(folder).add(i);
        }
        List<PickRow> streamRows = new ArrayList<>(), listRows = new ArrayList<>();
        for (java.util.Map.Entry<String, List<Integer>> e : byFolder.entrySet()) {
            List<String[]> files = new ArrayList<>();
            for (int i : e.getValue()) files.add(foundLists.get(i));
            String name = names.get(e.getKey());
            if (streamFolders.contains(e.getKey())) {
                PickRow r = new PickRow(String.format(java.util.Locale.US, "%s  ·  %,d streams", name, files.size()),
                        name + " " + e.getKey());
                r.items.addAll(e.getValue());
                r.folder = true;
                streamRows.add(r);
            } else {
                for (int i : e.getValue()) {
                    String[] f = foundLists.get(i);
                    String top = f.length > 2 ? RepoLists.topFolder(f[2]) : "";
                    // the list's name, plus the repo section it's in when that adds something
                    PickRow r = new PickRow(top.isEmpty() || f[0].equals(top) || f[0].contains(top) ? f[0]
                            : f[0] + "  ·  " + top, f[0] + " " + name + " " + e.getKey());
                    r.items.add(i);
                    listRows.add(r);
                }
            }
        }
        java.util.Comparator<PickRow> byText = (a, b) -> a.text.compareToIgnoreCase(b.text);
        java.util.Collections.sort(listRows, byText);
        java.util.Collections.sort(streamRows, byText);
        List<PickRow> all = new ArrayList<>(listRows); // playlists first, then folders of single streams
        all.addAll(streamRows);
        return all;
    }

    /**
     * Picker for repos with thousands of files: a folder of one-stream files is one row, plus a search
     * box, tick/untick everything shown, tick whole folders, and a running count.
     */
    private void showListPicker() {
        final int n = foundLists.size();
        final boolean[] checked = new boolean[n];
        Set<String> already = new HashSet<>();
        for (String[] p : pickedParts) {
            already.add(p[1]);
            if (p.length > 2) already.add(p[2]);
        }
        for (int i = 0; i < n; i++) {
            String[] f = foundLists.get(i);
            checked[i] = already.contains(f[1]) || (f.length > 2 && already.contains(f[2]));
        }
        final List<PickRow> allRows = pickRows();
        final float dp = getResources().getDisplayMetrics().density;
        final android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding((int) (16 * dp), (int) (8 * dp), (int) (16 * dp), 0);

        final EditText search = new EditText(this);
        search.setSingleLine(true);
        search.setHint("Search lists, folders or countries");
        box.addView(search);

        android.widget.LinearLayout row = new android.widget.LinearLayout(this);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        final Button tick = new Button(this), untick = new Button(this), folders = new Button(this);
        tick.setText("Select all");
        untick.setText("Clear all");
        folders.setText("By folder…");
        for (Button b : new Button[]{tick, untick, folders}) {
            b.setAllCaps(false);
            b.setSingleLine(true);
            row.addView(b, new android.widget.LinearLayout.LayoutParams(0,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        }
        box.addView(row);

        final TextView count = new TextView(this);
        count.setPadding(0, (int) (4 * dp), 0, (int) (4 * dp));
        box.addView(count);

        final android.widget.ListView lv = new android.widget.ListView(this);
        lv.setChoiceMode(android.widget.ListView.CHOICE_MODE_MULTIPLE);
        final List<String> texts = new ArrayList<>();
        final List<PickRow> shown = new ArrayList<>();
        final ArrayAdapter<String> adapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_list_item_multiple_choice, texts) {
            @Override
            public View getView(int position, View convertView, android.view.ViewGroup parent) {
                TextView tv = (TextView) super.getView(position, convertView, parent);
                // rows grow to fit two lines instead of cutting text off
                tv.setLayoutParams(new android.widget.AbsListView.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
                tv.setMinHeight((int) (48 * dp));
                tv.setPadding(tv.getPaddingLeft(), (int) (8 * dp), tv.getPaddingRight(), (int) (8 * dp));
                tv.setMaxLines(2);
                tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                return tv;
            }
        };
        lv.setAdapter(adapter);
        // a remote needs to see which row has focus; the dialog theme's own selector is nearly invisible
        lv.setSelector(R.drawable.list_selector);
        lv.setItemsCanFocus(false);
        // some TV remotes send these for OK instead of DPAD_CENTER / ENTER, which ListView handles itself
        lv.setOnKeyListener((v, keyCode, ev) -> {
            if (keyCode != android.view.KeyEvent.KEYCODE_BUTTON_A
                    && keyCode != android.view.KeyEvent.KEYCODE_BUTTON_SELECT) return false;
            if (ev.getAction() == android.view.KeyEvent.ACTION_UP) {
                int pos = lv.getSelectedItemPosition();
                if (pos >= 0 && pos < shown.size()) {
                    lv.performItemClick(lv.getSelectedView(), pos, lv.getItemIdAtPosition(pos));
                }
            }
            return true;
        });
        int h = (int) (getResources().getDisplayMetrics().heightPixels * 0.5f);
        box.addView(lv, new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, h));

        final Runnable updateCount = () -> {
            int picked = 0;
            for (boolean c : checked) if (c) picked++;
            count.setText(String.format(java.util.Locale.US, "%,d of %,d files picked%s%s", picked, n,
                    shown.size() < allRows.size() ? String.format(java.util.Locale.US, " · %,d rows shown", shown.size()) : "",
                    streamFolders.isEmpty() ? "" : "\nHold a \"streams\" row (or hold OK on it) to pick single streams"));
            boolean searching = search.getText().toString().trim().length() > 0;
            tick.setText(searching ? "Select matches" : "Select all");
            untick.setText(searching ? "Clear matches" : "Clear all");
        };
        final Runnable refill = () -> {
            String q = search.getText().toString().trim().toLowerCase(java.util.Locale.ROOT);
            shown.clear();
            texts.clear();
            for (PickRow r : allRows) {
                if (!q.isEmpty() && !r.search.contains(q)) continue;
                shown.add(r);
                texts.add(r.text);
            }
            adapter.notifyDataSetChanged();
            for (int i = 0; i < shown.size(); i++) {
                boolean all = true;
                for (int k : shown.get(i).items) all &= checked[k];
                lv.setItemChecked(i, all);
            }
            updateCount.run();
        };
        lv.setOnItemClickListener((parent, v, pos, id) -> {
            if (pos >= shown.size()) return;
            boolean on = lv.isItemChecked(pos);
            for (int k : shown.get(pos).items) checked[k] = on;
            updateCount.run();
        });
        // hold a stream-folder row to pick single streams from it
        lv.setOnItemLongClickListener((parent, v, pos, id) -> {
            if (pos >= shown.size() || !shown.get(pos).folder) return false;
            pickInFolder(shown.get(pos), checked, refill);
            return true;
        });
        tick.setOnClickListener(v -> {
            for (PickRow r : shown) for (int k : r.items) checked[k] = true;
            refill.run();
        });
        untick.setOnClickListener(v -> {
            for (PickRow r : shown) for (int k : r.items) checked[k] = false;
            refill.run();
        });
        folders.setOnClickListener(v -> pickFolders(checked, refill));
        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {}

            @Override
            public void afterTextChanged(android.text.Editable e) {
                refill.run();
            }
        });
        refill.run();

        final AlertDialog dlg = new TvDialog(this)
                .setTitle(String.format(java.util.Locale.US, "Pick lists (%,d files found)", n))
                .setView(box)
                .setPositiveButton("Done", (d, w) -> {
                    pickedParts.clear();
                    for (int i = 0; i < n; i++) if (checked[i]) pickedParts.add(foundLists.get(i).clone());
                    splitParts = false;
                    updateRepoStatus();
                    if (!editing && pickedParts.size() > 1) {
                        askOneOrSeparate();
                    } else if (pickedParts.size() > 150) {
                        toast(pickedParts.size() + " files picked. The first download can take a few minutes.");
                    }
                })
                .setNegativeButton("Cancel", null)
                .create();
        if (isTvDevice()) {
            // On a TV box the search box took focus and its keyboard covered the list, so rows
            // couldn't be reached with the remote. Start on the list; the keyboard opens only
            // when the search box is chosen.
            search.setFocusableInTouchMode(false);
            search.setOnClickListener(v -> {
                v.setFocusableInTouchMode(true);
                v.requestFocus();
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(v, 0);
            });
            if (dlg.getWindow() != null) {
                dlg.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
            }
            dlg.setOnShowListener(d -> lv.post(() -> {
                lv.requestFocus();
                if (!shown.isEmpty()) lv.setSelection(0);
            }));
        }
        dlg.show();
    }

    /** Asks for the parent PIN, then runs {@code then} if it's right. */
    private void askPinThen(final Runnable then) {
        final EditText pin = new EditText(this);
        pin.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        pin.setHint("4-digit PIN");
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(pin);
        AlertDialog dlg = new TvDialog(this)
                .setTitle("This playlist is locked")
                .setMessage("Enter the parent PIN to delete it.")
                .setView(box)
                .setPositiveButton("OK", (d, w) -> {
                    if (Store.checkPin(this, pin.getText().toString())) then.run();
                    else Toast.makeText(this, "Wrong PIN", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .show();
        Keys.submitOnDone(pin, dlg);
        pin.requestFocus();
    }

    /** TV: a clear blue outline on the remote's position over buttons, choices and drop-downs (Android 6+). */
    private void addFocusRings(View v) {
        if (android.os.Build.VERSION.SDK_INT >= 23
                && (v instanceof Button || v instanceof Spinner)) { // Button covers RadioButton and CheckBox too
            v.setForeground(getDrawable(R.drawable.focus_ring));
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) addFocusRings(g.getChildAt(i));
        }
    }

    /** A TV box or Android TV: driven by a remote, often with no touchscreen. */
    private boolean isTvDevice() {
        return Tv.is(this);
    }

    /** The files of one stream folder, to pick some of them. */
    private void pickInFolder(final PickRow row, final boolean[] checked, final Runnable after) {
        final String[] labels = new String[row.items.size()];
        final boolean[] on = new boolean[row.items.size()];
        for (int j = 0; j < row.items.size(); j++) {
            String[] f = foundLists.get(row.items.get(j));
            labels[j] = f.length > 2 ? RepoLists.streamName(f[2]) : f[0];
            on[j] = checked[row.items.get(j)];
        }
        new TvDialog(this)
                .setTitle(row.text)
                .setMultiChoiceItems(labels, on, (d, which, isChecked) -> on[which] = isChecked)
                .setPositiveButton("Done", (d, w) -> {
                    for (int j = 0; j < on.length; j++) checked[row.items.get(j)] = on[j];
                    after.run();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Tick or untick whole folders (e.g. every country under LiveTV). */
    private void pickFolders(final boolean[] checked, final Runnable after) {
        java.util.Map<String, String> display = folderNames(foundLists);
        final java.util.LinkedHashMap<String, List<Integer>> byFolder = new java.util.LinkedHashMap<>();
        for (int i = 0; i < foundLists.size(); i++) {
            String folder = folderOf(foundLists.get(i));
            if (!byFolder.containsKey(folder)) byFolder.put(folder, new ArrayList<>());
            byFolder.get(folder).add(i);
        }
        final List<String> folderKeys = new ArrayList<>(byFolder.keySet());
        java.util.Collections.sort(folderKeys, (a, b) -> display.get(a).compareToIgnoreCase(display.get(b)));
        final String[] labels = new String[folderKeys.size()];
        final boolean[] all = new boolean[folderKeys.size()];
        final boolean[] was = new boolean[folderKeys.size()];
        for (int k = 0; k < folderKeys.size(); k++) {
            List<Integer> idx = byFolder.get(folderKeys.get(k));
            int picked = 0;
            for (int i : idx) if (checked[i]) picked++;
            labels[k] = display.get(folderKeys.get(k)) + "  (" + picked + " / " + idx.size() + ")";
            all[k] = was[k] = picked == idx.size();
        }
        final AlertDialog dlg = new TvDialog(this)
                .setTitle("Choose folders: each one you tick adds all its files")
                .setMultiChoiceItems(labels, all, (d, which, isChecked) -> all[which] = isChecked)
                .setPositiveButton("Done", (d, w) -> {
                    for (int k = 0; k < folderKeys.size(); k++) {
                        if (all[k] == was[k]) continue; // untouched folders keep their own picks
                        for (int i : byFolder.get(folderKeys.get(k))) checked[i] = all[k];
                    }
                    after.run();
                })
                .setNeutralButton("Select all", null) // set below so it doesn't close the dialog
                .setNegativeButton("Cancel", null)
                .create();
        dlg.setOnShowListener(x -> {
            final Button b = dlg.getButton(AlertDialog.BUTTON_NEUTRAL);
            final Runnable label = () -> {
                boolean every = true;
                for (boolean v : all) every &= v;
                b.setText(every ? "Clear all" : "Select all");
            };
            label.run();
            b.setOnClickListener(v -> {
                boolean every = true;
                for (boolean f : all) every &= f;
                for (int k = 0; k < all.length; k++) {
                    all[k] = !every;
                    dlg.getListView().setItemChecked(k, !every);
                }
                label.run();
            });
            dlg.getListView().setOnItemClickListener((parent, view, pos, id) -> {
                all[pos] = dlg.getListView().isItemChecked(pos);
                label.run();
            });
        });
        dlg.show();
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
