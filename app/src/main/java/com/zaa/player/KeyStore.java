package com.zaa.player;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Keys harvested from upstream lists, remembered on disk so stripped playlists keep playing after
 * a restart (pure Java). One line per stream: url \t drmType \t drmLicense \t hlsKey.
 */
public final class KeyStore {

    private KeyStore() {}

    /** Gives channels the keys harvested earlier for their stream. */
    public static void apply(File file, List<Channel> channels) {
        Map<String, String[]> known = read(file);
        if (known.isEmpty()) return;
        for (Channel c : channels) {
            if (c.drmLicense != null && c.hlsKey != null) continue;
            String[] k = known.get(c.url);
            if (k != null) c.adoptKeys(k[0], k[1], k[2]);
        }
    }

    /** Remembers harvested keys for next time. */
    public static void remember(File file, Channel c) {
        if (c.drmLicense == null && c.hlsKey == null) return;
        String line = clean(c.url) + '\t' + clean(c.drmType) + '\t' + clean(c.drmLicense)
                + '\t' + clean(c.hlsKey) + '\n';
        synchronized (KeyStore.class) {
            try (FileOutputStream out = new FileOutputStream(file, true);
                 OutputStreamWriter w = new OutputStreamWriter(out, StandardCharsets.UTF_8)) {
                w.write(line);
            } catch (IOException ignored) {
            }
        }
    }

    /** Last entry per URL wins: a later harvest is fresher than an earlier one. */
    static Map<String, String[]> read(File file) {
        Map<String, String[]> out = new HashMap<>();
        if (file == null || !file.exists()) return out;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] f = line.split("\t", -1);
                if (f.length < 4 || f[0].isEmpty()) continue;
                out.put(f[0], new String[]{
                        f[1].isEmpty() ? null : f[1], f[2].isEmpty() ? null : f[2],
                        f[3].isEmpty() ? null : f[3]});
            }
        } catch (IOException ignored) {
        }
        return out;
    }

    private static String clean(String s) {
        if (s == null) return "";
        return s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }
}
