package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Random;

import org.junit.Test;

public class StreamSniffTest {

    private static int kind(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        return StreamSniff.kind(b, b.length);
    }

    private static int kind(int... bytes) {
        byte[] b = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) b[i] = (byte) bytes[i];
        return StreamSniff.kind(b, b.length);
    }

    @Test
    public void webPagesAndErrorsAreNotMedia() {
        assertEquals(StreamSniff.HTML, kind("<!DOCTYPE html><html><head><title>Login</title>"));
        assertEquals(StreamSniff.HTML, kind("\n\n  <html lang=\"en\"><body>Access denied</body></html>"));
        assertEquals(StreamSniff.HTML, kind("﻿<head><meta charset=utf-8>"));
        assertEquals(StreamSniff.HTML, kind("<?xml version=\"1.0\"?>\n<html xmlns=\"http://www.w3.org/1999/xhtml\">"));
        assertEquals(StreamSniff.JSON, kind("{\"error\":\"token expired\",\"code\":403}"));
        assertEquals(StreamSniff.JSON, kind("  [ {\"id\": 1} ]"));
        assertEquals(StreamSniff.JSON, kind("{}"));
        assertEquals(StreamSniff.ERROR_XML,
                kind("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<Error><Code>AccessDenied</Code>"));
        assertTrue(StreamSniff.isNotMedia(StreamSniff.HTML));
        assertTrue(StreamSniff.isNotMedia(StreamSniff.JSON));
        assertTrue(StreamSniff.isNotMedia(StreamSniff.ERROR_XML));
    }

    @Test
    public void manifestsAreRecognisedByTheirBytes() {
        assertEquals(StreamSniff.HLS, kind("#EXTM3U\n#EXT-X-VERSION:3\n"));
        assertEquals(StreamSniff.HLS, kind("﻿\r\n#EXTINF:10,\nseg1.ts\n")); // headerless
        assertEquals(StreamSniff.DASH, kind("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<!-- made by packager -->\n<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"dynamic\">"));
        assertEquals(StreamSniff.DASH, kind("<MPD type=\"static\">"));
        assertEquals(StreamSniff.SMOOTH, kind("<?xml version=\"1.0\"?><SmoothStreamingMedia MajorVersion=\"2\">"));
    }

    @Test
    public void mediaContainersAreRecognised() {
        byte[] ts = new byte[376];
        ts[0] = 0x47;
        ts[188] = 0x47;
        assertEquals(StreamSniff.MEDIA, StreamSniff.kind(ts, ts.length));
        assertEquals(StreamSniff.MEDIA, kind(0, 0, 0, 0x18, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'));
        assertEquals(StreamSniff.MEDIA, kind(0, 0, 0, 0x10, 'm', 'o', 'o', 'f'));
        assertEquals(StreamSniff.MEDIA, kind(0x1A, 0x45, 0xDF, 0xA3, 0x9F));
        assertEquals(StreamSniff.MEDIA, kind('O', 'g', 'g', 'S', 0));
        assertEquals(StreamSniff.MEDIA, kind('I', 'D', '3', 4, 0));
        assertEquals(StreamSniff.MEDIA, kind(0xFF, 0xF1, 0x50, 0x80)); // ADTS
    }

    @Test
    public void textThePlayerAsksForIsLeftAlone() {
        assertEquals(StreamSniff.TEXT, kind("WEBVTT\n\n00:00.000 --> 00:01.000\nHello"));
        assertEquals(StreamSniff.TEXT, kind("<?xml version=\"1.0\"?><tt xmlns=\"http://www.w3.org/ns/ttml\">"));
        assertFalse(StreamSniff.isNotMedia(StreamSniff.TEXT));
        assertFalse(StreamSniff.isNotMedia(StreamSniff.UNKNOWN));
        assertFalse(StreamSniff.isNotMedia(StreamSniff.MEDIA));
    }

    @Test
    public void binaryKeysAndEncryptedPiecesAreNeverRefused() {
        // a 16-byte AES key that happens to start with '{' or '<'
        assertFalse(StreamSniff.isNotMedia(kind('{', 0x01, 0x9C, 0x22, 0x00, 0x7F, 0x10, 0x20,
                0x30, 0x40, 0x50, 0x60, 0x70, 0x80, 0x90, 0xA0)));
        assertFalse(StreamSniff.isNotMedia(kind('<', 'h', 't', 'm', 'l', 0x00, 0x02)));
        Random r = new Random(42);
        for (int i = 0; i < 2000; i++) {
            byte[] b = new byte[i % 2 == 0 ? 16 : 512];
            r.nextBytes(b);
            assertFalse(StreamSniff.isNotMedia(StreamSniff.kind(b, b.length)));
        }
    }

    @Test
    public void emptyAndCompressedAnswersAreNamed() {
        assertEquals(StreamSniff.EMPTY, StreamSniff.kind(new byte[0], 0));
        assertTrue(StreamSniff.isNotMedia(StreamSniff.EMPTY));
        assertEquals(StreamSniff.GZIP, kind(0x1F, 0x8B, 0x08, 0x00));
        assertFalse(StreamSniff.isNotMedia(StreamSniff.GZIP)); // unpacked, not refused
        assertEquals("3C 21 44", StreamSniff.hex(new byte[] {'<', '!', 'D', 'O'}, 4, 3));
    }
}
