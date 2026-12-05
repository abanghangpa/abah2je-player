package com.zaa.player;

import android.net.Uri;

import androidx.media3.datasource.DataSpec;
import androidx.media3.exoplayer.drm.ExoMediaDrm;
import androidx.media3.exoplayer.drm.MediaDrmCallback;
import androidx.media3.exoplayer.drm.MediaDrmCallbackException;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Answers ClearKey key requests from a key written straight into the playlist
 * ({@link Channel#inlineKey()}) — no licence server, no network: the "licence" is simply the
 * keys in the ClearKey JSON format the platform MediaDrm expects.
 */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class) // uses Media3 APIs marked unstable on purpose
final class InlineClearKeyCallback implements MediaDrmCallback {

    private static final Uri INLINE = Uri.parse("inline://clearkey");
    private static final Pattern KIDS_ARRAY = Pattern.compile("\"kids\"\\s*:\\s*\\[([^\\]]*)]");
    private static final Pattern QUOTED = Pattern.compile("\"([A-Za-z0-9_\\-+=/]+)\"");

    private final InlineKey inline;

    InlineClearKeyCallback(InlineKey inline) {
        this.inline = inline;
    }

    @Override
    public byte[] executeKeyRequest(UUID uuid, ExoMediaDrm.KeyRequest request)
            throws MediaDrmCallbackException {
        byte[] data = request.getData();
        // The request lists the key ids the stream needs: {"kids":["<b64url kid>",...],...}
        List<byte[]> kids = parseKids(new String(data, StandardCharsets.UTF_8));
        if (kids.isEmpty() && data.length == 16) kids.add(data); // raw key id request
        if (kids.isEmpty()) kids.addAll(inline.knownKids()); // trust the playlist
        StringBuilder keys = new StringBuilder();
        for (byte[] kid : kids) {
            byte[] key = inline.keyFor(kid);
            if (key == null) continue;
            if (keys.length() > 0) keys.append(',');
            keys.append("{\"kty\":\"oct\",\"kid\":\"").append(InlineKey.b64url(kid))
                    .append("\",\"k\":\"").append(InlineKey.b64url(key)).append("\"}");
        }
        if (keys.length() == 0) {
            throw failure("The playlist's key doesn't match this stream", null);
        }
        return ("{\"keys\":[" + keys + "],\"type\":\"temporary\"}")
                .getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public byte[] executeProvisionRequest(UUID uuid, ExoMediaDrm.ProvisionRequest request)
            throws MediaDrmCallbackException {
        throw failure("ClearKey needs no provisioning", null); // never called in practice
    }

    private static MediaDrmCallbackException failure(String message, Throwable cause) {
        return new MediaDrmCallbackException(new DataSpec(INLINE), INLINE,
                Collections.emptyMap(), 0L, cause != null ? cause : new Exception(message));
    }

    /** Key ids MediaDrm asks for: {@code {"kids":["…"],"type":"temporary"}}. */
    private static List<byte[]> parseKids(String request) {
        List<byte[]> out = new ArrayList<>();
        try {
            org.json.JSONArray arr = new org.json.JSONObject(request).optJSONArray("kids");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    byte[] b = InlineKey.b64urlDecode(arr.optString(i, null));
                    if (b != null && b.length == 16) out.add(b);
                }
                return out;
            }
        } catch (org.json.JSONException ignored) {
            // fall back to the pattern scan below
        }
        Matcher m = KIDS_ARRAY.matcher(request);
        if (m.find()) {
            Matcher q = QUOTED.matcher(m.group(1));
            while (q.find()) {
                byte[] b = InlineKey.b64urlDecode(q.group(1));
                if (b != null && b.length == 16) out.add(b);
            }
        }
        return out;
    }
}
