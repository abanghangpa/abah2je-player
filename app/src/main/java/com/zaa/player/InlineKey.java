package com.zaa.player;

import android.util.Base64;

/**
 * A content key written straight into the playlist, e.g.
 * {@code #KODIPROP:inputstream.adaptive.license_key=<hex kid>:<hex key>} or just the key itself,
 * instead of a licence-server address. Such channels play through ClearKey without any network
 * call — see {@link InlineClearKeyCallback}.
 */
public final class InlineKey {

    /** Key id (16 bytes), or null when the playlist only wrote the key. */
    public final byte[] kid;
    /** The content key (16 or 32 bytes). */
    public final byte[] key;

    InlineKey(byte[] kid, byte[] key) {
        this.kid = kid;
        this.key = key;
    }

    /**
     * Reads key material from a licence field ({@code "kid:key"} or {@code "key"}), or returns
     * null when the value is a licence-server address or not parseable as key material.
     * Hex ("0x…", any case) and base64 / base64url spellings are accepted.
     */
    public static InlineKey parse(String license) {
        if (license == null) return null;
        String s = license.trim();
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
        return new InlineKey(id, k);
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
