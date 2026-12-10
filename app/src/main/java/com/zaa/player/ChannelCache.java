package com.zaa.player;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Stores a parsed channel list on disk so the app opens instantly next time. */
public final class ChannelCache {

    // v7: extra columns for the same-stream tag (x-stream) and list tag (x-list); older caches are re-fetched
    private static final String HEADER = "#ZAA-CACHE-7";

    private ChannelCache() {}

    public static void write(File file, List<Channel> list) throws IOException {
        File tmp = new File(file.getPath() + ".tmp");
        try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(tmp), StandardCharsets.UTF_8))) {
            w.write(HEADER);
            w.write('\n');
            for (Channel c : list) {
                w.write(clean(c.name)); w.write('\t');
                w.write(clean(c.url)); w.write('\t');
                w.write(clean(c.group)); w.write('\t');
                w.write(clean(c.logo)); w.write('\t');
                w.write(clean(c.tvgId)); w.write('\t');
                w.write(encodeHeaders(c.headers)); w.write('\t');
                w.write(c.drm ? "1" : "0"); w.write('\t');
                w.write(clean(c.drmType)); w.write('\t');
                w.write(clean(c.drmLicense)); w.write('\t');
                w.write(clean(c.hlsKey)); w.write('\t');
                w.write(c.chno > 0 ? String.valueOf(c.chno) : ""); w.write('\t');
                w.write(clean(c.streamId)); w.write('\t');
                w.write(clean(c.listTag));
                w.write('\n');
            }
        }
        if (!tmp.renameTo(file)) {
            file.delete();
            if (!tmp.renameTo(file)) throw new IOException("Could not save channel cache");
        }
    }

    /** Returns null when there is no usable cache (missing, old format or unreadable). */
    public static List<Channel> read(File file) {
        if (!file.exists()) return null;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8), 64 * 1024)) {
            if (!HEADER.equals(r.readLine())) return null;
            List<Channel> out = new ArrayList<>();
            String line;
            while ((line = r.readLine()) != null) {
                String[] f = line.split("\t", -1);
                if (f.length < 6) continue;
                out.add(new Channel(f[0], f[1], f[2], nul(f[3]), nul(f[4]), decodeHeaders(f[5]),
                        f.length > 6 && "1".equals(f[6]),
                        f.length > 7 ? nul(f[7]) : null, f.length > 8 ? nul(f[8]) : null,
                        f.length > 9 ? nul(f[9]) : null));
                if (f.length > 10 && !f[10].isEmpty()) {
                    try {
                        out.get(out.size() - 1).chno = Integer.parseInt(f[10]);
                    } catch (NumberFormatException ignored) {
                    }
                }
                if (f.length > 11 && !f[11].isEmpty()) out.get(out.size() - 1).streamId = f[11];
                if (f.length > 12 && !f[12].isEmpty()) out.get(out.size() - 1).listTag = f[12];
            }
            return out;
        } catch (IOException e) {
            return null;
        }
    }

    private static String encodeHeaders(Map<String, String> h) throws IOException {
        if (h.isEmpty()) return "";
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, String> e : h.entrySet()) {
            if (b.length() > 0) b.append('&');
            b.append(URLEncoder.encode(e.getKey(), "UTF-8")).append('=')
                    .append(URLEncoder.encode(e.getValue(), "UTF-8"));
        }
        return b.toString();
    }

    private static Map<String, String> decodeHeaders(String s) {
        Map<String, String> h = new LinkedHashMap<>();
        if (s.isEmpty()) return h;
        for (String kv : s.split("&")) {
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            try {
                h.put(URLDecoder.decode(kv.substring(0, eq), "UTF-8"),
                        URLDecoder.decode(kv.substring(eq + 1), "UTF-8"));
            } catch (Exception ignored) {
            }
        }
        return h;
    }

    private static String clean(String s) {
        if (s == null) return "";
        return s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    private static String nul(String s) {
        return s.isEmpty() ? null : s;
    }
}
