package com.zaa.player;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class InlineKeyTest {
    private static final String KID_HEX = "0123456789abcdef0123456789abcdef";
    private static final String KEY_HEX = "fedcba9876543210fedcba9876543210";
    private static final byte[] KID = InlineKey.hex(KID_HEX);
    private static final byte[] KEY = InlineKey.hex(KEY_HEX);

    @Test
    public void hexKidAndKey() {
        InlineKey k = InlineKey.parse(KID_HEX + ":" + KEY_HEX);
        assertNotNull(k);
        assertArrayEquals(KID, k.kid);
        assertArrayEquals(KEY, k.key);
        assertArrayEquals(KEY, k.keyFor(KID));
    }

    @Test
    public void bareBase64UrlKeyAnswersAnyId() {
        InlineKey k = InlineKey.parse(InlineKey.b64url(KEY));
        assertNotNull(k);
        assertNull(k.kid);
        assertArrayEquals(KEY, k.keyFor(new byte[16]));
    }

    @Test
    public void standardClearKeyJsonWithNestedObject() {
        String json = "{ \"keys\": [ { \"kty\": \"oct\", \"k\": \"" + InlineKey.b64url(KEY) + "\", \"kid\": \""
                + InlineKey.b64url(KID) + "\", \"extra\": {\"a\": 1} } ], \"type\": \"temporary\" }";
        InlineKey k = InlineKey.parse(json);
        assertNotNull(k);
        assertArrayEquals(KEY, k.keyFor(KID));
    }

    @Test
    public void severalKeys() {
        byte[] kid2 = new byte[16];
        kid2[0] = 7;
        String json = "{\"keys\":[{\"k\":\"" + InlineKey.b64url(KEY) + "\",\"kid\":\"" + InlineKey.b64url(KID)
                + "\"},{\"k\":\"" + KID_HEX + "\",\"kid\":\"" + InlineKey.b64url(kid2) + "\"}]}";
        InlineKey k = InlineKey.parse(json);
        assertNotNull(k);
        assertEquals(2, k.knownKids().size());
        assertArrayEquals(KID, k.keyFor(kid2));
    }

    @Test
    public void shortMapForm() {
        InlineKey k = InlineKey.parse("{\"" + KID_HEX + "\":\"" + KEY_HEX + "\"}");
        assertNotNull(k);
        assertArrayEquals(KEY, k.keyFor(KID));
    }

    @Test
    public void licenceServerAndJunkAreNotKeys() {
        assertNull(InlineKey.parse("https://licence.example.com/widevine"));
        assertNull(InlineKey.parse("not a key"));
        assertNull(InlineKey.parse(""));
        assertNull(InlineKey.parse(null));
        assertNull(InlineKey.parse("{\"keys\":[]}"));
    }

    @Test
    public void base64RoundTripAndPadding() {
        for (int n = 1; n <= 33; n++) {
            byte[] b = new byte[n];
            for (int i = 0; i < n; i++) b[i] = (byte) (i * 37 + n);
            assertArrayEquals(b, InlineKey.b64urlDecode(InlineKey.b64url(b)));
        }
        assertArrayEquals(new byte[]{'h', 'i'}, InlineKey.b64urlDecode("aGk="));
        assertNull(InlineKey.b64urlDecode("!!!!"));
    }
}
