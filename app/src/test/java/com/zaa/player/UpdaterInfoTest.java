package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** Reading the Worker's /update reply. */
public class UpdaterInfoTest {
    private static final String REPLY = "{\"version\":\"v1.0.60\",\"name\":\"abah2jer 1.0.60\","
            + "\"notes\":\"- Faster start\",\"size\":1234,\"sha256\":\"ABC\","
            + "\"apk\":\"https://worker.example/apk\"}";

    @Test
    public void newerVersionIsOffered() throws Exception {
        Updater.Release r = Updater.latest(REPLY, "1.0.59");
        assertNotNull(r);
        assertEquals("v1.0.60", r.tag);
        assertEquals("abah2jer 1.0.60", r.name);
        assertEquals("- Faster start", r.notes);
        assertEquals("https://worker.example/apk", r.apkUrl);
        assertEquals(1234, r.size);
        assertEquals("abc", r.sha256);
    }

    @Test
    public void sameOrOlderVersionIsNot() throws Exception {
        assertNull(Updater.latest(REPLY, "1.0.60"));
        assertNull(Updater.latest(REPLY, "1.0.61"));
    }

    @Test
    public void noReleaseOrNoSafeLinkIsNot() throws Exception {
        assertNull(Updater.latest("{\"version\":\"\"}", "1.0.1"));
        assertNull(Updater.latest("{\"version\":\"v2.0.0\",\"apk\":\"http://worker.example/apk\"}", "1.0.1"));
    }

    @Test
    public void nameFallsBackToVersion() throws Exception {
        Updater.Release r = Updater.latest("{\"version\":\"v2.0.0\",\"apk\":\"https://w.example/apk\"}", "1.0.1");
        assertNotNull(r);
        assertEquals("v2.0.0", r.name);
    }
}
