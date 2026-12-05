package com.zaa.player;

import android.util.Base64;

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

    /** ClearKey JSON licence, as written by Kodi-style playlists. Spaces anywhere are fine. */
    private static InlineKey parseJson(String s) {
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

    private static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) ((Character.digit(s.charAt(2 * i), 16) << 4)
                    | Character.digit(s.charAt(2 * i + 1), 16));
        }
        return b;
    }

    /** Accepts padded/unpadded standard base64 and base64url. */
    static byte[] b64urlDecode(String s) {
        String std = s.replace('-', '+').replace('_', '/');
        StringBuilder padded = new StringBuilder(std);
        while (padded.length() % 4 != 0) padded.append('=');
        try {
            byte[] b = Base64.decode(padded.toString(), Base64.DEFAULT);
            return b.length == 0 ? null : b;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Unpadded base64url, the spelling the ClearKey JSON format uses. */
    static String b64url(byte[] b) {
        return Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }
}
