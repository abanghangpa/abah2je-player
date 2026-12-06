package com.zaa.player;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Channels from a JSON channel list plus a link pattern (pure Java, no Android deps).
 *
 * <p>Some servers publish their channels as JSON instead of M3U, with stream links built from a pattern
 * such as {@code https://host/play/{id}.m3u8}. This finds the channel objects wherever they sit in the
 * JSON (a list, a map keyed by channel id, or nested under regions), reads the usual fields (name, logo,
 * group, number, link, licence, headers) and, when a pattern is given, builds each link from it.
 *
 * <p>Pattern placeholders: any field of the channel ({@code {slug}}, {@code {stream.id}} for nested ones),
 * {@code {key}} for the channel's key when the list is a map keyed by id, and {@code {parent}} for the key
 * the list sits under (e.g. the region "us" in {@code {"regions":{"us":{"channels":{…}}}}}).
 */
public final class JsonChannels {

    private JsonChannels() {}

    /** One channel found in the list. */
    public static final class Item {
        public String name = "", url = "", group = "", logo = "", tvgId = "", licence = "", drmType = "";
        public int chno;
        public boolean drm;
        public final Map<String, String> headers = new LinkedHashMap<>();
    }

    /** The channels plus how many had to be left out (no name, no link, or a placeholder with no value). */
    public static final class Result {
        public final List<Item> items = new ArrayList<>();
        public int skipped;
        /** Placeholders that had no value in some channel, to explain a pattern that doesn't fit. */
        public final List<String> missing = new ArrayList<>();
    }

    private static final String[] NAME = {"name", "title", "channel_name", "channelName", "display_name", "displayName", "callsign"};
    private static final String[] LINK = {"url", "stream_url", "streamUrl", "stream", "hls", "m3u8", "mpd", "link", "src", "playback_url", "mjh_master"};
    private static final String[] LOGO = {"logo", "logo_url", "logoUrl", "tvg_logo", "icon", "image", "thumbnail", "thumb"};
    private static final String[] GROUP = {"group", "group_title", "category", "genre", "groups", "categories", "genres", "network"};
    private static final String[] NUMBER = {"chno", "channel_number", "channelNumber", "number", "lcn", "num"};
    private static final String[] TVG = {"tvg_id", "tvgId", "epg_id", "epgId", "guide_id", "xmltv_id"};
    private static final String[] LICENCE = {"license_url", "licence_url", "licenseUrl", "license", "licence", "drm_license", "la_url"};

    /** Reads the JSON text; {@code pattern} may be empty when the channels carry their own links. */
    public static Result parse(String json, String pattern) {
        Object root = new Reader(json).read();
        Result r = new Result();
        walk(root, new ArrayList<>(), new ArrayList<>(), pattern == null ? "" : pattern.trim(), r);
        return r;
    }

    // ---------- finding the channel objects ----------

    @SuppressWarnings("unchecked")
    private static void walk(Object node, List<String> path, List<Object> parents, String pattern, Result r) {
        if (node instanceof Map) {
            Map<String, Object> m = (Map<String, Object>) node;
            if (isChannel(m)) {
                add(m, path, parents, pattern, r);
                return;
            }
            parents.add(m);
            for (Map.Entry<String, Object> e : m.entrySet()) {
                path.add(e.getKey());
                walk(e.getValue(), path, parents, pattern, r);
                path.remove(path.size() - 1);
            }
            parents.remove(parents.size() - 1);
        } else if (node instanceof List) {
            parents.add(node);
            for (Object o : (List<Object>) node) {
                path.add(null); // list items have no key
                walk(o, path, parents, pattern, r);
                path.remove(path.size() - 1);
            }
            parents.remove(parents.size() - 1);
        }
    }

    /** A channel: has a name, and isn't a container of other named things (a region, a category). */
    @SuppressWarnings("unchecked")
    private static boolean isChannel(Map<String, Object> m) {
        if (str(m, NAME).isEmpty()) return false;
        for (Object v : m.values()) {
            if (v instanceof Map && holdsNamed(((Map<String, Object>) v).values())) return false;
            if (v instanceof List && holdsNamed((List<Object>) v)) return false;
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static boolean holdsNamed(Iterable<Object> values) {
        for (Object o : values) if (o instanceof Map && !str((Map<String, Object>) o, NAME).isEmpty()) return true;
        return false;
    }

    @SuppressWarnings("unchecked")
    private static void add(Map<String, Object> m, List<String> path, List<Object> parents, String pattern, Result r) {
        Item it = new Item();
        it.name = str(m, NAME);
        String key = path.isEmpty() ? null : path.get(path.size() - 1);
        String parent = "";
        for (int i = path.size() - 3; i >= 0; i--) {
            if (path.get(i) != null) {
                parent = path.get(i);
                break;
            }
        }
        if (!pattern.isEmpty()) {
            String link = fill(pattern, m, key, parent, r);
            if (link == null) {
                r.skipped++;
                return;
            }
            it.url = link;
        } else {
            it.url = str(m, LINK);
        }
        if (!it.url.contains("://")) {
            r.skipped++;
            return;
        }
        it.logo = str(m, LOGO);
        it.group = str(m, GROUP);
        if (it.group.isEmpty()) {
            // the thing the list sits in: a region's name ("United States"), else its key ("us")
            Object holder = parents.size() >= 2 ? parents.get(parents.size() - 2) : null;
            if (holder instanceof Map) it.group = str((Map<String, Object>) holder, NAME);
            if (it.group.isEmpty() && !parent.isEmpty()) it.group = RepoLists.tidyName(parent);
        }
        it.tvgId = str(m, TVG);
        String n = str(m, NUMBER);
        if (n.matches("\\d{1,6}(\\.0)?")) it.chno = (int) Double.parseDouble(n);
        it.licence = str(m, LICENCE);
        Object drm = m.get("drm");
        if (drm instanceof Map) {
            Map<String, Object> d = (Map<String, Object>) drm;
            if (it.licence.isEmpty()) it.licence = str(d, LICENCE);
            it.drmType = str(d, new String[]{"type", "system", "scheme"});
        } else if (drm instanceof String) {
            it.drmType = (String) drm;
        }
        if (it.drmType.isEmpty()) it.drmType = str(m, new String[]{"drm_type", "license_type", "licence_type"});
        it.drm = !it.licence.isEmpty() || Boolean.TRUE.equals(drm) || !it.drmType.isEmpty();
        if (it.drm && it.drmType.isEmpty()) it.drmType = "widevine";
        Object h = m.get("headers");
        if (h instanceof Map) {
            for (Map.Entry<String, Object> e : ((Map<String, Object>) h).entrySet()) {
                if (e.getValue() instanceof String && !((String) e.getValue()).trim().isEmpty()) it.headers.put(e.getKey(), (String) e.getValue());
            }
        }
        r.items.add(it);
    }

    // ---------- the link pattern ----------

    private static final java.util.Set<String> ID_LIKE = new java.util.HashSet<>(java.util.Arrays.asList(
            "id", "channel_id", "channelid", "cid", "ch_id", "chid", "slug", "channel", "stream_id", "streamid", "code"));

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z0-9_.\\-]+)\\}");

    /** The pattern with every {placeholder} filled in; null when one has no value for this channel. */
    static String fill(String pattern, Map<String, Object> m, String key, String parent, Result r) {
        Matcher x = PLACEHOLDER.matcher(pattern);
        StringBuffer out = new StringBuffer();
        while (x.find()) {
            String name = x.group(1);
            String v;
            if (name.equals("key")) v = key == null ? "" : key;
            else if (name.equals("parent")) v = parent;
            else v = lookup(m, name);
            // an id-like name the channel doesn't have as a field is usually its key in a list keyed by id
            if (v.isEmpty() && key != null && ID_LIKE.contains(name.toLowerCase(java.util.Locale.ROOT))) v = key;
            if (v.isEmpty()) {
                if (!r.missing.contains(name)) r.missing.add(name);
                return null;
            }
            x.appendReplacement(out, Matcher.quoteReplacement(v.replace(" ", "%20")));
        }
        x.appendTail(out);
        return out.toString();
    }

    @SuppressWarnings("unchecked")
    private static String lookup(Map<String, Object> m, String dotted) {
        Object cur = m;
        for (String part : dotted.split("\\.")) {
            if (!(cur instanceof Map)) return "";
            cur = ((Map<String, Object>) cur).get(part);
        }
        return scalar(cur);
    }

    // ---------- small helpers ----------

    /** First of these fields that has a value (a list gives its first item). */
    @SuppressWarnings("unchecked")
    static String str(Map<String, Object> m, String[] keys) {
        for (String k : keys) {
            Object v = m.get(k);
            if (v instanceof List && !((List<Object>) v).isEmpty()) v = ((List<Object>) v).get(0);
            String s = scalar(v);
            if (!s.isEmpty()) return s;
        }
        // field names written differently ("Name", "LOGO")
        for (Map.Entry<String, Object> e : m.entrySet()) {
            for (String k : keys) {
                if (e.getKey().equalsIgnoreCase(k)) {
                    String s = scalar(e.getValue());
                    if (!s.isEmpty()) return s;
                }
            }
        }
        return "";
    }

    private static String scalar(Object v) {
        if (v instanceof String) return ((String) v).trim();
        if (v instanceof Long || v instanceof Integer) return String.valueOf(v);
        if (v instanceof Double) {
            double d = (Double) v;
            return d == Math.rint(d) && Math.abs(d) < 1e15 ? String.valueOf((long) d) : String.valueOf(d);
        }
        return "";
    }

    /** Does this text look like JSON (rather than an M3U or a web page)? */
    public static boolean looksLikeJson(String text) {
        if (text == null) return false;
        String t = text.startsWith("\uFEFF") ? text.substring(1).trim() : text.trim();
        return t.startsWith("{") || t.startsWith("[");
    }

    // ---------- a small JSON reader (keeps the server's channel order) ----------

    static final class Reader {
        private final String s;
        private int i;
        private int depth;

        Reader(String s) {
            this.s = s == null ? "" : s;
            if (this.s.startsWith("\uFEFF")) i = 1;
        }

        Object read() {
            Object v = value();
            ws();
            if (i < s.length()) throw new IllegalArgumentException("Extra text after the JSON at " + i);
            return v;
        }

        private void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }

        private IllegalArgumentException bad(String what) {
            return new IllegalArgumentException("Not valid JSON (" + what + " at character " + i + ")");
        }

        private Object value() {
            ws();
            if (i >= s.length()) throw bad("it ends early");
            char c = s.charAt(i);
            if (c == '{') return object();
            if (c == '[') return array();
            if (c == '"') return string();
            if (s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
            if (s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
            if (s.startsWith("null", i)) { i += 4; return null; }
            return number();
        }

        private Map<String, Object> object() {
            if (++depth > 64) throw bad("nested too deep");
            Map<String, Object> m = new LinkedHashMap<>();
            i++;
            ws();
            if (i < s.length() && s.charAt(i) == '}') { i++; depth--; return m; }
            while (true) {
                ws();
                if (i >= s.length() || s.charAt(i) != '"') throw bad("expected a name");
                String k = string();
                ws();
                if (i >= s.length() || s.charAt(i) != ':') throw bad("expected ':'");
                i++;
                m.put(k, value());
                ws();
                if (i >= s.length()) throw bad("it ends early");
                char c = s.charAt(i++);
                if (c == '}') break;
                if (c != ',') throw bad("expected ',' or '}'");
            }
            depth--;
            return m;
        }

        private List<Object> array() {
            if (++depth > 64) throw bad("nested too deep");
            List<Object> l = new ArrayList<>();
            i++;
            ws();
            if (i < s.length() && s.charAt(i) == ']') { i++; depth--; return l; }
            while (true) {
                l.add(value());
                ws();
                if (i >= s.length()) throw bad("it ends early");
                char c = s.charAt(i++);
                if (c == ']') break;
                if (c != ',') throw bad("expected ',' or ']'");
            }
            depth--;
            return l;
        }

        private String string() {
            StringBuilder b = new StringBuilder();
            i++; // opening quote
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c != '\\') {
                    b.append(c);
                    continue;
                }
                if (i >= s.length()) break;
                char e = s.charAt(i++);
                switch (e) {
                    case 'n': b.append('\n'); break;
                    case 't': b.append('\t'); break;
                    case 'r': b.append('\r'); break;
                    case 'b': b.append('\b'); break;
                    case 'f': b.append('\f'); break;
                    case 'u':
                        if (i + 4 > s.length()) throw bad("broken \\u escape");
                        b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        i += 4;
                        break;
                    default: b.append(e); // \" \\ \/
                }
            }
            throw bad("a text value isn't closed");
        }

        private Object number() {
            int start = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            if (start == i) throw bad("unexpected '" + s.charAt(i) + "'");
            String n = s.substring(start, i);
            try {
                if (n.matches("-?\\d{1,18}")) return Long.parseLong(n);
                return Double.parseDouble(n);
            } catch (NumberFormatException e) {
                throw bad("bad number");
            }
        }
    }

    /** For messages: "{id}" style names that were missing, joined. */
    public static String missingText(Result r) {
        StringBuilder b = new StringBuilder();
        for (String m : r.missing) {
            if (b.length() > 0) b.append(", ");
            b.append('{').append(m).append('}');
        }
        return b.toString();
    }
}
