package com.zaa.player;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** Reading the Worker's /signin reply. */
public class ManagedCheckTest {
    @Test
    public void validCode() {
        assertEquals(Managed.Check.OK, Managed.parseCheck("{\"ok\":true,\"name\":\"Ali\"}"));
    }

    @Test
    public void invalidOrMissingCode() {
        assertEquals(Managed.Check.INVALID, Managed.parseCheck("{\"ok\":false,\"reason\":\"invalid\"}"));
        assertEquals(Managed.Check.INVALID, Managed.parseCheck("{\"ok\":false,\"reason\":\"missing\"}"));
    }

    @Test
    public void codeOnAnotherDevice() {
        assertEquals(Managed.Check.IN_USE, Managed.parseCheck("{\"ok\":false,\"reason\":\"in_use\"}"));
    }

    @Test
    public void olderWorkerOrOddReplyLetsSignInGoAhead() {
        assertEquals(Managed.Check.UNKNOWN, Managed.parseCheck("Not found"));
        assertEquals(Managed.Check.UNKNOWN, Managed.parseCheck("{\"ok\":false,\"reason\":\"server\"}"));
    }

    @Test
    public void refusedCodeSaysWhyInTheStatusLine() {
        assertEquals("your code is in use on another device",
                new Managed.AccessDenied(Managed.Check.IN_USE).getMessage());
        assertEquals("your code isn't valid", new Managed.AccessDenied(Managed.Check.INVALID).getMessage());
        assertEquals(Managed.Check.IN_USE, new Managed.AccessDenied(Managed.Check.IN_USE).reason);
    }
}
