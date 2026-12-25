package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Crash reports never carry logins, passwords or tokens, whatever shape the text comes in. */
public class CrashScrubTest {

    private static void assertClean(String out, String... secrets) {
        for (String s : secrets) assertFalse("leaked '" + s + "' in: " + out, out.contains(s));
    }

    @Test
    public void xtreamLinksInExceptionMessages() {
        String out = CrashScrub.clean("Unable to open http://srv.example:8080/live/myuser/mypass/1234.ts (403)");
        assertClean(out, "myuser", "mypass");
        assertTrue(out, out.contains("srv.example:8080"));
        assertTrue(out, out.endsWith("(403)"));
    }

    @Test
    public void getPhpQueryAndUserInfo() {
        assertClean(CrashScrub.clean("GET http://s:80/get.php?username=me&password=secret&type=m3u_plus failed"),
                "me&", "secret");
        assertClean(CrashScrub.clean("java.io.FileNotFoundException: https://bob:hunter2@host.tv/list.m3u"),
                "bob", "hunter2");
    }

    @Test
    public void secretsWithoutAFullLink() {
        assertClean(CrashScrub.clean("bad response for /live/alice/pw123/55.m3u8"), "alice", "pw123");
        assertClean(CrashScrub.clean("server said token=abcdef123 expired"), "abcdef123");
        assertClean(CrashScrub.clean("carol:pa55@host.example:8000 refused"), "carol", "pa55");
        assertClean(CrashScrub.clean("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload"), "eyJhbGciOiJIUzI1NiJ9");
    }

    @Test
    public void ordinaryTextIsLeftAlone() {
        assertEquals("TV3 HD: ERROR_CODE_IO_BAD_HTTP_STATUS · 404",
                CrashScrub.clean("TV3 HD: ERROR_CODE_IO_BAD_HTTP_STATUS · 404"));
        assertEquals("java.lang.NullPointerException: Attempt to invoke virtual method",
                CrashScrub.clean("java.lang.NullPointerException: Attempt to invoke virtual method"));
        assertEquals("", CrashScrub.clean(""));
        assertNull(CrashScrub.clean(null));
    }
}
