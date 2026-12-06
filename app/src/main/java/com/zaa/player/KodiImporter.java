package com.zaa.player;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.widget.EditText;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * "Import from a Kodi add-on": takes an add-on zip, a repository zip, a repo's addons.xml or a Kodi
 * "Install from zip" folder, walks down to the add-on, and hands back the playlist, Xtream login or
 * streams found in it (see {@link KodiImport}). Nothing from the add-on is ever run.
 */
final class KodiImporter {

    /** Where the result goes: the Add playlist screen fills itself in, you check it and tap Save. */
    interface Target {
        void usePlaylist(String name, String url);

        void useXtream(String name, String server, String user, String pass);

        void useStreams(String name, String m3uText);

        /** A JSON channel list plus the link pattern found with it (may be ""). */
        void useJson(String name, String listUrl, String pattern);
    }

    static final int REQ_ZIP = 8;
    private static final int MAX_DOWNLOAD = 32 * 1024 * 1024;
    /** repo zip -> addons.xml -> add-on zip is 3 steps; a repo pointing at another repo adds more. */
    private static final int MAX_HOPS = 6;

    private final Activity act;
    private final Target target;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile boolean cancelled;
    private AlertDialog busy;
    private int hops;

    KodiImporter(Activity act, Target target) {
        this.act = act;
        this.target = target;
    }

    void start() {
        new AlertDialog.Builder(act)
                .setTitle("Import from a Kodi add-on")
                .setItems(new String[]{
                        "Choose an add-on or repository .zip on this device",
                        "Paste a link (add-on zip, repository zip, addons.xml, a Kodi source folder, or a GitHub repo)",
                        "What does this do?"}, (d, which) -> {
                    if (which == 0) pickZip();
                    else if (which == 1) askLink();
                    else explain();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void explain() {
        new AlertDialog.Builder(act)
                .setTitle("Kodi add-ons in abah2jer")
                .setMessage("Kodi add-ons are programs that only run inside Kodi, so abah2jer can't install them.\n\n"
                        + "But many TV add-ons just wrap an M3U playlist, an Xtream login or a few direct streams. "
                        + "abah2jer reads the add-on's files (without running anything), finds those, and adds them "
                        + "as a normal playlist.\n\n"
                        + "Give it a repository (zip, addons.xml, a GitHub repo, or the folder link you'd add in Kodi's File manager) "
                        + "and you can pick the add-on inside it.\n\n"
                        + "Add-ons that work out their streams only when you press play in Kodi have nothing "
                        + "fixed to take out, so they can't be imported.")
                .setPositiveButton("OK", (d, w) -> start())
                .show();
    }

    private void pickZip() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try {
            act.startActivityForResult(i, REQ_ZIP);
        } catch (ActivityNotFoundException e) {
            toast("No file picker on this device. Paste a link instead.");
        }
    }

    /** From the activity's onActivityResult. */
    void onZipPicked(Uri uri) {
        hops = 0;
        open(uri.toString(), "Reading the add-on…");
    }

    /** A Kodi link entered somewhere else (e.g. as a playlist link): open it straight away. */
    void openLink(String link) {
        hops = 0;
        open(RepoLists.directFileUrl(link), "Opening the Kodi add-on…");
    }

    /** Does this link look like a Kodi add-on, repository zip or repo index rather than a playlist? */
    static boolean isKodiLink(String link) {
        if (link == null) return false;
        String l = link.trim().toLowerCase(java.util.Locale.ROOT);
        int cut = l.length();
        for (char c : new char[]{'?', '#', '|'}) {
            int i = l.indexOf(c);
            if (i >= 0 && i < cut) cut = i;
        }
        String path = l.substring(0, cut);
        return path.endsWith(".zip") || path.endsWith("/addons.xml") || path.endsWith("/addons.xml.gz")
                || path.endsWith("/addon.xml");
    }

    private void askLink() {
        final EditText box = new EditText(act);
        box.setSingleLine(true);
        box.setHint("https://…/repository.name.zip or github.com/owner/repo");
        int pad = (int) (20 * act.getResources().getDisplayMetrics().density);
        android.widget.FrameLayout wrap = new android.widget.FrameLayout(act);
        wrap.setPadding(pad, pad / 2, pad, 0);
        wrap.addView(box);
        new AlertDialog.Builder(act)
                .setTitle("Kodi add-on or repo link")
                .setView(wrap)
                .setPositiveButton("Open", (d, w) -> {
                    String link = box.getText().toString().trim();
                    if (link.isEmpty()) return;
                    if (!link.contains("://")) link = "http://" + link;
                    hops = 0;
                    open(RepoLists.directFileUrl(link), "Opening the link…");
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---------- the walk ----------

    private void open(final String link, String what) {
        cancelled = false;
        if (++hops > MAX_HOPS) {
            fail("This repository keeps pointing to other repositories. Try the add-on's own zip instead.");
            return;
        }
        final RepoLists.Ref gh = isGitHubRepoPage(link) ? RepoLists.parse(link) : null;
        showBusy(gh != null ? "Looking through " + gh.display() + " on GitHub…" : what);
        worker.execute(() -> {
            if (gh != null) {
                openGitHub(gh);
                return;
            }
            try {
                byte[] bytes = KodiImport.gunzipIfNeeded(download(link));
                if (cancelled) return;
                handle(link, bytes);
            } catch (Exception e) {
                AppLog.e("kodi", link + ": " + e);
                fail("Couldn't open that: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        });
    }

    /** github.com/owner/repo[/tree/…], but not a release download or archive link (those are the zip itself). */
    static boolean isGitHubRepoPage(String link) {
        String l = link.toLowerCase(java.util.Locale.ROOT);
        return RepoLists.isRepoPage(link) && !l.contains("/releases/") && !l.contains("/archive/")
                && !l.endsWith(".zip") && !l.endsWith(".xml") && !l.endsWith(".gz");
    }

    /** A GitHub repo page: list its add-on zips and addons.xml files, since the page itself is just HTML. */
    private void openGitHub(RepoLists.Ref ref) {
        try {
            final List<String[]> picks = KodiImport.githubPicks(ChannelLoader.repoFiles(act.getApplicationContext(), ref));
            AppLog.i("kodi", ref.display() + ": " + picks.size() + " Kodi files on GitHub");
            if (cancelled) return;
            if (picks.isEmpty()) {
                fail("No Kodi add-on zips or addons.xml found in " + ref.display() + ".");
            } else if (picks.size() == 1) {
                final String[] only = picks.get(0);
                ui(() -> open(only[1], "Opening " + KodiImport.fileName(only[0]) + "…"));
            } else {
                ui(() -> pickGitHubFile(ref.display(), picks));
            }
        } catch (Exception e) {
            AppLog.e("kodi", ref.display() + ": " + e);
            fail("Couldn't read that GitHub repo: " + ChannelLoader.repoError(e));
        }
    }

    private void pickGitHubFile(String repo, final List<String[]> picks) {
        String[] labels = new String[picks.size()];
        for (int i = 0; i < labels.length; i++) {
            String path = picks.get(i)[0];
            String file = KodiImport.fileName(path);
            labels[i] = file.toLowerCase(java.util.Locale.ROOT).startsWith("addons.xml")
                    ? "Repository index: " + path : file;
        }
        new AlertDialog.Builder(act)
                .setTitle(repo + ": pick one")
                .setItems(labels, (d, which) -> open(picks.get(which)[1], "Opening " + labels[which] + "…"))
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** A repository add-on: download its index (addons.xml) and offer the add-ons in it. Worker thread. */
    private void followRepo(final KodiImport.Addon repo) throws Exception {
        if (repo.repoInfo.isEmpty()) {
            fail(repo.display() + " doesn't say where its add-on list is.");
            return;
        }
        String index = new String(KodiImport.gunzipIfNeeded(download(repo.repoInfo)), StandardCharsets.UTF_8);
        if (!KodiImport.isAddonsIndex(index)) {
            AppLog.w("kodi", repo.id + ": " + repo.repoInfo + " isn't an add-on list");
            fail(repo.display() + ": its add-on list (" + repo.repoInfo + ") couldn't be read.");
            return;
        }
        final String dataDir = repo.repoDataDir.isEmpty() ? KodiImport.folderOf(repo.repoInfo) : repo.repoDataDir;
        final List<KodiImport.Addon> list = KodiImport.pickable(KodiImport.parseAddonsXml(index));
        AppLog.i("kodi", repo.id + ": repository with " + list.size() + " add-ons to offer");
        ui(() -> pickAddon(repo.display(), list, dataDir));
    }

    private byte[] download(String link) throws Exception {
        try (InputStream in = Http.open(act.getApplicationContext(), link, null)) {
            return Http.readAll(in, MAX_DOWNLOAD);
        }
    }

    /** Runs on the worker thread. */
    private void handle(String link, byte[] bytes) throws Exception {
        if (KodiImport.isZip(bytes)) {
            Map<String, String> files = KodiImport.readZip(new ByteArrayInputStream(bytes));
            KodiImport.Addon addon = KodiImport.mainAddon(files);
            if (addon != null && addon.isRepo()) {
                followRepo(addon);
                return;
            }
            final String name = addon != null ? addon.display() : "Kodi add-on";
            final List<KodiImport.Found> found = KodiImport.scan(files);
            AppLog.i("kodi", (addon != null ? addon.id : link) + ": " + files.size() + " text files, "
                    + found.size() + " sources found");
            ui(() -> showFound(name, found));
            return;
        }
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (KodiImport.isAddonsIndex(text)) {
            List<KodiImport.Addon> list = KodiImport.pickable(KodiImport.parseAddonsXml(text));
            ui(() -> pickAddon("Repository", list, KodiImport.folderOf(link)));
            return;
        }
        // a single add-on's addon.xml on its own (e.g. taken out of a repository zip)
        KodiImport.Addon single = KodiImport.parseAddonXml(text);
        if (single != null) {
            AppLog.i("kodi", single.id + ": addon.xml on its own" + (single.isRepo() ? " (repository)" : ""));
            if (single.isRepo()) {
                followRepo(single);
            } else {
                fail(single.display() + ": this is only the add-on's description file (addon.xml). "
                        + "Choose the add-on's whole .zip so its files can be read.");
            }
            return;
        }
        if (text.trim().startsWith("#EXTM3U")) {
            ui(() -> target.usePlaylist("", link)); // a plain playlist link: just use it
            return;
        }
        List<String> zips = KodiImport.zipLinks(text, link);
        if (!zips.isEmpty()) {
            ui(() -> pickZipLink(zips));
            return;
        }
        fail("That isn't a Kodi add-on, repository or folder of add-on zips.");
    }

    private void pickAddon(String repoName, final List<KodiImport.Addon> list, final String dataDir) {
        if (list.isEmpty()) {
            new AlertDialog.Builder(act).setTitle(repoName)
                    .setMessage("This repository has no video add-ons to look into.")
                    .setPositiveButton("OK", null).show();
            return;
        }
        String[] labels = new String[list.size()];
        for (int i = 0; i < labels.length; i++) {
            KodiImport.Addon a = list.get(i);
            labels[i] = a.display() + (a.version.isEmpty() ? "" : "  ·  " + a.version);
        }
        new AlertDialog.Builder(act)
                .setTitle(repoName + ": pick an add-on")
                .setItems(labels, (d, which) ->
                        open(KodiImport.zipUrl(dataDir, list.get(which)), "Downloading " + list.get(which).display() + "…"))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void pickZipLink(final List<String> zips) {
        String[] labels = new String[zips.size()];
        for (int i = 0; i < labels.length; i++) {
            String z = zips.get(i);
            labels[i] = Uri.decode(z.substring(z.lastIndexOf('/') + 1));
        }
        new AlertDialog.Builder(act)
                .setTitle("Pick a zip (repository.… opens its add-ons)")
                .setItems(labels, (d, which) -> open(zips.get(which), "Downloading " + labels[which] + "…"))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showFound(final String name, final List<KodiImport.Found> found) {
        if (found.isEmpty()) {
            new AlertDialog.Builder(act)
                    .setTitle(name)
                    .setMessage("Nothing abah2jer can use was found in this add-on.\n\n"
                            + "It most likely works out its streams inside Kodi when you press play, "
                            + "so there's no fixed playlist, login or stream link to take out.")
                    .setPositiveButton("OK", null)
                    .show();
            return;
        }
        final List<KodiImport.Found> streams = new ArrayList<>();
        final List<KodiImport.Found> rows = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (KodiImport.Found f : found) {
            if (f.kind == KodiImport.STREAM) {
                streams.add(f);
            } else {
                rows.add(f);
                labels.add(f.kind == KodiImport.XTREAM ? "Xtream login: " + f.label
                        : f.kind == KodiImport.JSON ? "JSON channel list: " + f.label
                                + (f.pattern.isEmpty() ? "" : "\n   links: " + f.pattern)
                        : "Playlist: " + f.label);
            }
        }
        if (!streams.isEmpty()) {
            rows.add(null); // all the streams together
            labels.add(streams.size() == 1 ? "Stream: " + streams.get(0).label
                    : streams.size() + " direct streams (added as one playlist)");
        }
        new AlertDialog.Builder(act)
                .setTitle(name + ": found " + found.size())
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    KodiImport.Found f = rows.get(which);
                    if (f == null) target.useStreams(name, KodiImport.toM3u(streams, name));
                    else if (f.kind == KodiImport.XTREAM) target.useXtream(name, f.server, f.user, f.pass);
                    else if (f.kind == KodiImport.JSON) target.useJson(name, f.url, f.pattern);
                    else target.usePlaylist(rows.size() == 1 ? name : name + " · " + f.label, f.url);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---------- plumbing ----------

    private void showBusy(String what) {
        cancelled = false;
        dismissBusy();
        busy = new AlertDialog.Builder(act)
                .setMessage(what)
                .setCancelable(false)
                .setNegativeButton("Cancel", (d, w) -> cancelled = true)
                .show();
    }

    private void dismissBusy() {
        if (busy != null && busy.isShowing()) {
            try {
                busy.dismiss();
            } catch (Exception ignored) {
                // window already gone
            }
        }
        busy = null;
    }

    private void ui(final Runnable r) {
        act.runOnUiThread(() -> {
            if (act.isFinishing() || cancelled) return;
            dismissBusy();
            r.run();
        });
    }

    private void fail(final String msg) {
        ui(() -> new AlertDialog.Builder(act).setMessage(msg).setPositiveButton("OK", null).show());
    }

    private void toast(String msg) {
        Toast.makeText(act, msg, Toast.LENGTH_LONG).show();
    }
}
