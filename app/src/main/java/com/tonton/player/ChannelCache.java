package com.tonton.player;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Stores a parsed channel list on disk so the app opens instantly next time. */
public final class ChannelCache {

    private static final String HEADER = "#TONTON-CACHE-1";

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
                w.write(clean(c.userAgent)); w.write('\t');
                w.write(clean(c.referrer));
                w.write('\n');
            }
        }
        if (!tmp.renameTo(file)) {
            file.delete();
            if (!tmp.renameTo(file)) throw new IOException("Could not save channel cache");
        }
    }

    /** Returns null when there is no usable cache. */
    public static List<Channel> read(File file) {
        if (!file.exists()) return null;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8), 64 * 1024)) {
            if (!HEADER.equals(r.readLine())) return null;
            List<Channel> out = new ArrayList<>();
            String line;
            while ((line = r.readLine()) != null) {
                String[] f = line.split("\t", -1);
                if (f.length < 7) continue;
                out.add(new Channel(f[0], f[1], f[2], nul(f[3]), nul(f[4]), nul(f[5]), nul(f[6])));
            }
            return out;
        } catch (IOException e) {
            return null;
        }
    }

    private static String clean(String s) {
        if (s == null) return "";
        return s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    private static String nul(String s) {
        return s.isEmpty() ? null : s;
    }
}
