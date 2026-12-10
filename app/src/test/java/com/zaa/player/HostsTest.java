package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class HostsTest {

    // ── loopback: the device itself ──

    @Test
    public void localhostIsLocal() {
        assertTrue(Hosts.isLocal("http://localhost/ch/559148_"));
        assertTrue(Hosts.isLocal("http://localhost:8080/x.m3u8"));
        assertTrue(Hosts.isLocal("http://LOCALHOST/x"));
        assertTrue(Hosts.isLocal("http://sub.localhost/x"));
        assertTrue(Hosts.isLocal("http://127.0.0.1/x"));
        assertTrue(Hosts.isLocal("http://127.5.5.5:9/x"));
        assertTrue(Hosts.isLocal("http://[::1]/x"));
        assertTrue(Hosts.isLocal("http://[::1]:8080/ch/1"));
    }

    // ── LAN: also reachable without internet ──

    @Test
    public void privateLanIsLocal() {
        assertTrue(Hosts.isLocal("http://192.168.1.5/ch/1"));
        assertTrue(Hosts.isLocal("http://10.0.0.2/x"));
        assertTrue(Hosts.isLocal("http://172.16.0.1/x"));
        assertTrue(Hosts.isLocal("http://172.31.255.255/x"));
    }

    @Test
    public void publicHostsAreNotLocal() {
        assertFalse(Hosts.isLocal("https://cdn.example.org/live.m3u8"));
        assertFalse(Hosts.isLocal("http://example.com/x"));
        assertFalse(Hosts.isLocal("http://172.32.0.1/x")); // just outside 172.16/12
        assertFalse(Hosts.isLocal("http://8.8.8.8/x"));
        assertFalse(Hosts.isLocal(""));
        assertFalse(Hosts.isLocal(null));
    }

    // ── host extraction ──

    @Test
    public void hostStripsEverythingButTheName() {
        assertEquals("localhost", Hosts.host("http://localhost/ch/559148_"));
        assertEquals("localhost", Hosts.host("http://user:pass@localhost:8080/p?q#f"));
        assertEquals("127.0.0.1", Hosts.host("http://127.0.0.1"));
        assertEquals("::1", Hosts.host("http://[::1]:80/"));
        assertEquals("", Hosts.host(null));
        assertEquals("", Hosts.host("not a link"));
    }

    @Test
    public void loopbackAndPrivateAreSeparateKinds() {
        assertTrue(Hosts.isLoopback("127.0.0.1"));
        assertFalse(Hosts.isPrivate("127.0.0.1"));
        assertFalse(Hosts.isLoopback("192.168.1.5"));
        assertTrue(Hosts.isPrivate("192.168.1.5"));
    }
}
