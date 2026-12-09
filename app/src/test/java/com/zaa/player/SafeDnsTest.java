package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.net.InetAddress;
import java.util.Arrays;

import org.junit.Test;

/** Reading DNS-over-HTTPS replies and spotting blocked lookups. */
public class SafeDnsTest {

    @Test
    public void readsARecordsAndSkipsCnames() {
        SafeDns.Answer a = SafeDns.parseAnswer("{\"Status\":0,\"Answer\":["
                + "{\"name\":\"x.workers.dev.\",\"type\":5,\"TTL\":300,\"data\":\"y.example.\"},"
                + "{\"name\":\"y.example.\",\"type\":1,\"TTL\":120,\"data\":\"104.21.1.2\"},"
                + "{\"name\":\"y.example.\",\"type\":1,\"TTL\":30,\"data\":\"172.67.3.4\"}]}");
        assertEquals(Arrays.asList("104.21.1.2", "172.67.3.4"), a.ips);
        assertEquals(60, a.ttlSeconds); // never kept for less than a minute
    }

    @Test
    public void nxdomainAndJunkGiveNothing() {
        assertTrue(SafeDns.parseAnswer("{\"Status\":3}").ips.isEmpty());
        assertTrue(SafeDns.parseAnswer("<html>blocked</html>").ips.isEmpty());
        assertTrue(SafeDns.parseAnswer("{\"Status\":0,\"Answer\":[{\"type\":1,\"data\":\"not-an-ip\"}]}").ips.isEmpty());
    }

    @Test
    public void blockAddressesSpotted() throws Exception {
        assertTrue(SafeDns.looksBlocked(Arrays.asList(InetAddress.getByName("0.0.0.0"))));
        assertTrue(SafeDns.looksBlocked(Arrays.asList(InetAddress.getByName("127.0.0.1"))));
        assertTrue(SafeDns.looksBlocked(Arrays.asList(InetAddress.getByName("10.0.0.1"))));
        assertFalse(SafeDns.looksBlocked(Arrays.asList(InetAddress.getByName("104.21.1.2"))));
        assertFalse(SafeDns.looksBlocked(Arrays.asList(
                InetAddress.getByName("192.168.1.1"), InetAddress.getByName("104.21.1.2"))));
    }

    @Test
    public void onlyPublicNamesGoToDoh() {
        assertTrue(SafeDns.isPublicName("abah2je.jimi72797.workers.dev"));
        assertTrue(SafeDns.isPublicName("bit.ly"));
        assertFalse(SafeDns.isPublicName("localhost"));
        assertFalse(SafeDns.isPublicName("tvbox"));
        assertFalse(SafeDns.isPublicName("nas.local"));
        assertTrue(SafeDns.isIpLiteral("192.168.1.10"));
        assertTrue(SafeDns.isIpLiteral("::1"));
        assertFalse(SafeDns.isIpLiteral("1.2.3.example"));
        assertFalse(SafeDns.isIpv4("1.2.3.256"));
    }
}
