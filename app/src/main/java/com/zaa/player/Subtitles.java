package com.zaa.player;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Subtitles from Stremio's public OpenSubtitles add-on, which needs no account. It's asked by the film's IMDb number
 * only. Here: the requests, which ones suit the version that's playing, and reading the files.
 */
final class Subtitles {
    private static final String ADDON = "https://opensubtitles-v3.strem.io";
    private static final int MAX_LIST = 4 << 20, MAX_FILE = 3 << 20;

    /** One subtitle file on offer. */
    static final class Sub {
        /** Two letters where there are any ("en"), and the release it was made for (may be empty). */
        String lang = "", release = "", url = "", group = "";
        boolean forDeaf;
    }

    /** What to show from {@code start} up to {@code end}, in ms. */
    static final class Line {
        final long start, end;
        final String text;

        Line(long start, long end, String text) {
            this.start = start;
            this.end = end;
            this.text = text;
        }
    }

    private Subtitles() {}

    // ---------------------------------------------------------------- requests

    /** Where to ask for the film or episode {@code ref} (see {@link Stremio#streamRef}); null when it has no IMDb number. */
    static String listUrl(String ref) {
        if (!Stremio.isRef(ref)) return null;
        Matcher m = Pattern.compile("/stream/(movie|series)/(tt\\d+(?:(?:%3A|:)\\d+){0,2})\\.json$").matcher(ref);
        return m.find() ? ADDON + "/subtitles/" + m.group(1) + "/" + m.group(2) + ".json" : null;
    }

    static List<Sub> list(String listUrl) throws IOException {
        try {
            return parseList(new JSONObject(fetch(listUrl, MAX_LIST)));
        } catch (JSONException e) {
            throw new IOException("The subtitle service didn't send a proper answer");
        }
    }

    static List<Line> load(Sub s) throws IOException {
        List<Line> lines = parse(fetch(s.url, MAX_FILE));
        if (lines.isEmpty()) throw new IOException("Not a subtitle file");
        return lines;
    }

    private static String fetch(String url, int max) throws IOException {
        try (java.io.InputStream in = Http.open(null, url, null)) {
            return new String(Http.readAll(in, max), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    static List<Sub> parseList(JSONObject o) {
        List<Sub> out = new ArrayList<>();
        JSONArray a = o.optJSONArray("subtitles");
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject s = a.optJSONObject(i);
            if (s == null) continue;
            Sub x = new Sub();
            x.url = s.optString("url");
            x.lang = language(s.optString("lang"));
            if (!x.url.startsWith("https://") || x.lang.isEmpty()) continue;
            x.release = s.isNull("movieReleaseName") ? "" : s.optString("movieReleaseName").trim();
            String file = s.isNull("subtitleFileName") ? "" : s.optString("subtitleFileName").trim();
            if (x.release.isEmpty()) x.release = file.replaceFirst("(?i)\\.(srt|sub|vtt|ass|ssa|txt)$", "");
            x.group = s.isNull("releaseGroup") ? "" : s.optString("releaseGroup").trim().toLowerCase(Locale.ROOT);
            x.forDeaf = Pattern.compile("(?i)(^|[^a-z])(hi|sdh|cc)([^a-z]|$)").matcher(file).find();
            out.add(x);
        }
        return out;
    }

    // ---------------------------------------------------------------- languages

    private static final String[][] CODES = {{"eng", "en"}, {"may", "ms"}, {"msa", "ms"}, {"zsm", "ms"}, {"ind", "id"},
            {"fre", "fr"}, {"ger", "de"}, {"dut", "nl"}, {"gre", "el"}, {"ell", "el"}, {"chi", "zh"}, {"zho", "zh"},
            {"cze", "cs"}, {"rum", "ro"}, {"per", "fa"}, {"alb", "sq"}, {"arm", "hy"}, {"baq", "eu"}, {"bur", "my"},
            {"geo", "ka"}, {"ice", "is"}, {"mac", "mk"}, {"slo", "sk"}, {"wel", "cy"}, {"scc", "sr"}, {"scr", "hr"}};

    static String language(String code) {
        String c = code == null ? "" : code.trim().toLowerCase(Locale.ROOT);
        for (String[] known : CODES) if (known[0].equals(c)) return known[1];
        return c;
    }

    static String languageName(String lang) {
        switch (lang) {
            case "pob": case "pb": return "Portuguese (Brazil)";
            case "spl": case "ea": return "Spanish (Latin America)";
            case "zht": return "Chinese (traditional)";
            case "zhe": case "ze": return "Chinese and English";
            default:
                String n = new Locale(lang).getDisplayLanguage(Locale.ENGLISH);
                return n.isEmpty() ? lang : n;
        }
    }

    // ---------------------------------------------------------------- which one

    /** Those in {@code lang}, the likeliest to match the version that's playing first. */
    static List<Sub> ranked(List<Sub> all, String lang, String playing) {
        List<Sub> out = new ArrayList<>();
        for (Sub s : all) if (s.lang.equals(lang)) out.add(s);
        final String p = playing.toLowerCase(Locale.ROOT);
        Collections.sort(out, (a, b) -> Integer.compare(score(b, p), score(a, p))); // (keeps the service's order otherwise)
        return out;
    }

    private static final Pattern[] SOURCES = {
            Pattern.compile("blu-?ray|bd-?rip|br-?rip|bd-?remux|\\buhd\\b"),
            Pattern.compile("\\bweb\\b|web-?dl|web-?rip|\\b(amzn|nf|dsnp|hmax|atvp)\\b"),
            Pattern.compile("hdtv|\\bpdtv\\b"), Pattern.compile("dvd"), Pattern.compile("\\b(hd)?(cam|ts|telesync)(rip)?\\b")};
    private static final Pattern[] CUTS = {Pattern.compile("extended"), Pattern.compile("unrated|uncut"),
            Pattern.compile("director'?s"), Pattern.compile("\\bimax\\b")};

    /** A film's versions differ in where they start and what was cut: the same kind of source counts most. */
    private static int score(Sub s, String playing) {
        String r = s.release.toLowerCase(Locale.ROOT);
        int n = 0, a = source(r), b = source(playing);
        if (a >= 0 && b >= 0) n += a == b ? 6 : -3;
        for (Pattern cut : CUTS) if (cut.matcher(r).find() != cut.matcher(playing).find()) n -= 5;
        if (s.group.length() > 1 && Pattern.compile("(^|[^a-z0-9])" + Pattern.quote(s.group) + "([^a-z0-9]|$)").matcher(playing).find()) n += 4;
        for (String height : new String[]{"2160p", "1080p", "720p"}) if (r.contains(height) && playing.contains(height)) n++;
        return s.forDeaf ? n - 1 : n;
    }

    private static int source(String name) {
        for (int i = 0; i < SOURCES.length; i++) if (SOURCES[i].matcher(name).find()) return i;
        return -1;
    }

    // ---------------------------------------------------------------- files

    private static final String TIME = "(?:(\\d{1,3}):)?(\\d{1,2}):(\\d{1,2})[,.](\\d{1,3})";
    private static final Pattern TIMES = Pattern.compile("^\\s*" + TIME + "\\s*-->\\s*" + TIME + ".*$");

    /** Reads SubRip and WebVTT, in order of time. Anything else gives an empty list. */
    static List<Line> parse(String file) {
        List<Line> out = new ArrayList<>();
        long start = -1, end = 0;
        StringBuilder text = new StringBuilder();
        for (String line : (file + "\n\n").split("\r\n|\r|\n", -1)) {
            Matcher m = line.contains("-->") ? TIMES.matcher(line) : null;
            boolean times = m != null && m.matches();
            if (start >= 0 && (times || line.trim().isEmpty())) {
                String t = clean(text.toString());
                if (!t.isEmpty()) out.add(new Line(start, end > start ? end : start + 3000, t));
                start = -1;
            }
            if (times) {
                start = ms(m, 1);
                end = ms(m, 5);
                text.setLength(0);
            } else if (start >= 0) {
                text.append(line).append('\n');
            }
        }
        Collections.sort(out, (a, b) -> Long.compare(a.start, b.start));
        return out;
    }

    private static long ms(Matcher m, int g) {
        long h = m.group(g) == null ? 0 : Long.parseLong(m.group(g));
        String f = (m.group(g + 3) + "00").substring(0, 3);
        return ((h * 60 + Long.parseLong(m.group(g + 1))) * 60 + Long.parseLong(m.group(g + 2))) * 1000 + Long.parseLong(f);
    }

    private static String clean(String s) {
        return s.replaceAll("</?[a-zA-Z][^>\\n]{0,80}>", "").replaceAll("\\{\\\\[^}\\n]*\\}", "")
                .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&").trim();
    }

    /** What's to be read at {@code ms}, or "". */
    static String at(List<Line> lines, long ms) {
        int lo = 0, hi = lines.size();
        while (lo < hi) { // the first that starts after ms
            int mid = (lo + hi) >>> 1;
            if (lines.get(mid).start <= ms) lo = mid + 1;
            else hi = mid;
        }
        StringBuilder b = new StringBuilder();
        for (int i = Math.max(0, lo - 12); i < lo; i++) { // (a few can overlap)
            if (lines.get(i).end <= ms) continue;
            if (b.length() > 0) b.append('\n');
            b.append(lines.get(i).text);
        }
        return b.toString();
    }
}
