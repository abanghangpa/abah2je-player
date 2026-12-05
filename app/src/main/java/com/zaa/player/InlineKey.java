package com.zaa.player;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Content keys written straight into the playlist, e.g.
 * {@code #KODIPROP:inputstream.adaptive.license_key=<hex kid>:<hex key>} or just the key itself,
 * or the ClearKey JSON form
 * {@code {"keys":[{"kty":"oct","k":"…","kid":"…"}],"type":"temporary"}} (several keys allowed).
 * Such channels play through ClearKey without any licence server — see
 * {@link InlineClearKeyCallback}.
 */
public final class InlineKey {

    private static final Pattern KEY_OBJ = Pattern.compile("\\{([^{}]*)\\}");
    private static final Pattern KID_FIELD = Pattern.compile("\"kid\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern K_FIELD = Pattern.compile("\"k\"\\s*:\\s*\"([^\"]+)\"");

    /** Key ids and keys, in pairs; a null id means the key answers any id. */
    private final byte[][] kids;
    private final byte[][] keys;

    /** First key id, or null when the playlist gave a bare key. */
    public final byte[] kid;
    /** First key. */
    public final byte[] key;

    private InlineKey(byte[][] kids, byte[][] keys) {
        this.kids = kids;
        this.keys = keys;
        this.kid = kids.length > 0 ? kids[0] : null;
        this.key = keys.length > 0 ? keys[0] : null;
    }

    /** The playlist's key for this id; a key written without an id answers any id. */
    public byte[] keyFor(byte[] kid) {
        for (int i = 0; i < keys.length; i++) {
            if (kids[i] == null) return keys[i];
            if (Arrays.equals(kids[i], kid)) return keys[i];
        }
        return null;
    }

    /** Key ids the playlist knows, for requests that don't name one. */
    public List<byte[]> knownKids() {
        List<byte[]> out = new ArrayList<>();
        for (byte[] k : kids) if (k != null) out.add(k);
        return out;
    }

    /**
     * Reads key material from a licence field ({@code "kid:key"}, {@code "key"} or ClearKey
     * JSON), or returns null when the value is a licence-server address or not parseable as key
     * material. Hex ("0x…", any case) and base64 / base64url spellings are accepted.
     */
    public static InlineKey parse(String license) {
        if (license == null) return null;
        String s = license.trim();
        if (s.startsWith("{")) return parseJson(s);
        int bar = s.indexOf('|');
        if (bar >= 0) s = s.substring(0, bar).trim(); // "|headers" belongs to licence servers
        if (s.isEmpty() || s.startsWith("http://") || s.startsWith("https://")) return null;
        String kid = null, key = s;
        int colon = s.indexOf(':');
        if (colon > 0) {
            kid = s.substring(0, colon).trim();
            key = s.substring(colon + 1).trim();
        }
        byte[] k = decode(key, false);
        if (k == null) return null;
        byte[] id = null;
        if (kid != null) {
            id = decode(kid, true);
            if (id == null) return null;
        }
        return new InlineKey(new byte[][]{id}, new byte[][]{k});
    }

    /**
     * ClearKey JSON licence, as written by Kodi-style playlists: the standard
     * {@code {"keys":[{"kid":…,"k":…}]}}, a single {@code {"kid":…,"k":…}}, or the short
     * {@code {"<kid>":"<key>"}} map. Read with a real JSON parser; playlists with broken JSON
     * (single quotes, trailing commas) fall back to a lenient scan.
     */
    private static InlineKey parseJson(String s) {
        List<byte[]> kids = new ArrayList<>(), keys = new ArrayList<>();
        try {
            org.json.JSONObject o = new org.json.JSONObject(s);
            org.json.JSONArray arr = o.optJSONArray("keys");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject e = arr.optJSONObject(i);
                    if (e != null) addPair(kids, keys, e.optString("kid", null), e.optString("k", null));
                }
            } else if (o.has("k")) {
                addPair(kids, keys, o.optString("kid", null), o.optString("k", null));
            } else {
                java.util.Iterator<String> it = o.keys();
                while (it.hasNext()) {
                    String id = it.next();
                    Object v = o.opt(id);
                    if (v instanceof String && decode(id, true) != null) addPair(kids, keys, id, (String) v);
                }
            }
            if (!keys.isEmpty()) return new InlineKey(kids.toArray(new byte[0][]), keys.toArray(new byte[0][]));
        } catch (org.json.JSONException ignored) {
            // not valid JSON: try the lenient scan below
        }
        return parseJsonLenient(s);
    }

    private static void addPair(List<byte[]> kids, List<byte[]> keys, String kid, String key) {
        if (key == null) return;
        byte[] k = decode(key, false);
        if (k == null) return;
        byte[] id = kid == null ? null : decode(kid, true);
        if (kid != null && id == null) return;
        kids.add(id);
        keys.add(k);
    }

    /** Old pattern scan for JSON-ish text that a strict parser rejects. */
    private static InlineKey parseJsonLenient(String s) {
        List<byte[]> kids = new ArrayList<>(), keys = new ArrayList<>();
        Matcher objs = KEY_OBJ.matcher(s);
        while (objs.find()) {
            String body = objs.group(1);
            Matcher km = K_FIELD.matcher(body);
            if (!km.find()) continue;
            byte[] k = decode(km.group(1), false);
            if (k == null) continue;
            byte[] id = null;
            Matcher im = KID_FIELD.matcher(body);
            if (im.find()) id = decode(im.group(1), true);
            kids.add(id);
            keys.add(k);
        }
        return keys.isEmpty() ? null
                : new InlineKey(kids.toArray(new byte[0][]), keys.toArray(new byte[0][]));
    }

    /** Hex or base64/base64url bytes: keys may be 16/32 bytes, key ids must be 16. */
    private static byte[] decode(String s, boolean isKid) {
        String t = s.trim();
        if (t.startsWith("0x") || t.startsWith("0X")) t = t.substring(2);
        byte[] b = null;
        if (t.matches("[0-9a-fA-F]+") && (t.length() == 32 || (!isKid && t.length() == 64))) {
            b = hex(t);
        }
        if (b == null) b = b64urlDecode(t);
        if (b == null) return null;
        if (isKid) return b.length == 16 ? b : null;
        return (b.length == 16 || b.length == 32) ? b : null;
    }

    /** Hex text to bytes (even length, hex digits only; checked by callers). Shared with StreamKeys. */
    static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) ((Character.digit(s.charAt(2 * i), 16) << 4)
                    | Character.digit(s.charAt(2 * i + 1), 16));
        }
        return b;
    }

    private static final String B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

    /**
     * Accepts padded/unpadded standard base64 and base64url (whitespace ignored). Plain Java, so it
     * works the same on the device and in unit tests. Returns null for anything that isn't base64.
     */
    static byte[] b64urlDecode(String s) {
        if (s == null) return null;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int buf = 0, bits = 0;
        boolean padding = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.isWhitespace(ch)) continue;
            if (ch == '=') {
                padding = true;
                continue;
            }
            if (padding) return null; // data after padding
            if (ch == '-') ch = '+';
            else if (ch == '_') ch = '/';
            int v = B64.indexOf(ch);
            if (v < 0) return null;
            buf = (buf << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((buf >> bits) & 0xFF);
            }
        }
        if (bits >= 6) return null; // a lone leftover character can't be valid
        byte[] b = out.toByteArray();
        return b.length == 0 ? null : b;
    }

    /** Unpadded base64url, the spelling the ClearKey JSON format uses. */
    static String b64url(byte[] b) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        for (; i + 2 < b.length; i += 3) {
            int n = ((b[i] & 0xFF) << 16) | ((b[i + 1] & 0xFF) << 8) | (b[i + 2] & 0xFF);
            sb.append(B64.charAt((n >> 18) & 63)).append(B64.charAt((n >> 12) & 63))
                    .append(B64.charAt((n >> 6) & 63)).append(B64.charAt(n & 63));
        }
        if (b.length - i == 1) {
            int n = (b[i] & 0xFF) << 16;
            sb.append(B64.charAt((n >> 18) & 63)).append(B64.charAt((n >> 12) & 63));
        } else if (b.length - i == 2) {
            int n = ((b[i] & 0xFF) << 16) | ((b[i + 1] & 0xFF) << 8);
            sb.append(B64.charAt((n >> 18) & 63)).append(B64.charAt((n >> 12) & 63)).append(B64.charAt((n >> 6) & 63));
        }
        return sb.toString().replace('+', '-').replace('/', '_');
    }
}
