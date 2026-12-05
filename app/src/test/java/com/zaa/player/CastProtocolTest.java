package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Map;

public class CastProtocolTest {
    private static final String BASE = "http://192.168.1.5:40000/r/abc";

    @Test
    public void base64RoundTrip() {
        for (String s : new String[]{"", "a", "ab", "abc", "https://x.example/live/index.m3u8?token=a+b/c==",
                "data:text/plain;base64,AAEC", "ünïcødé ✓"}) {
            assertEquals(s, CastProtocol.unb64(CastProtocol.b64(s)));
            assertTrue(CastProtocol.b64(s).matches("[A-Za-z0-9_-]*"));
        }
    }

    @Test
    public void relayAddresses() {
        String u = CastProtocol.relayUrl(BASE, "https://cdn.example/live/ch1/index.m3u8?t=1");
        assertTrue(u.startsWith(BASE + "/u/"));
        assertTrue(u.endsWith("/index.m3u8"));
        assertTrue(CastProtocol.relayUrl(BASE, "data:;base64,AAEC").contains("/d/"));
        assertEquals("seg-1.ts", CastProtocol.fileName("http://a/b/seg-1.ts?x=1#y"));
        assertEquals("media", CastProtocol.fileName("http://a/b/"));
    }

    @Test
    public void hlsRewrite() {
        String master = "#EXTM3U\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",URI=\"audio/en.m3u8\"\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=800000\n"
                + "low/index.m3u8\n"
                + "#EXT-X-KEY:METHOD=AES-128,URI=\"https://keys.example/k1\"\n"
                + "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://fairplay\"\n"
                + "/abs/seg1.ts\n";
        String out = CastProtocol.rewriteHls(master, "https://cdn.example/live/master.m3u8", BASE);
        String[] lines = out.split("\n");
        assertEquals("#EXTM3U", lines[0]);
        assertTrue(lines[1].contains("URI=\"" + CastProtocol.relayUrl(BASE, "https://cdn.example/live/audio/en.m3u8") + "\""));
        assertEquals(CastProtocol.relayUrl(BASE, "https://cdn.example/live/low/index.m3u8"), lines[3]);
        assertTrue(lines[4].contains(CastProtocol.relayUrl(BASE, "https://keys.example/k1")));
        assertTrue(lines[5].contains("skd://fairplay"));
        assertEquals(CastProtocol.relayUrl(BASE, "https://cdn.example/abs/seg1.ts"), lines[6]);
    }

    @Test
    public void mpdRewrite() {
        String mpd = "<?xml version=\"1.0\"?><MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"static\"><Period/></MPD>";
        String out = CastProtocol.rewriteMpd(mpd, "https://cdn.example/vod/a/manifest.mpd", BASE);
        assertTrue(out.contains("<BaseURL>" + BASE + "/b/" + CastProtocol.b64("https://cdn.example/vod/a/") + "/</BaseURL>"));
        String withBase = "<MPD><BaseURL>https://other.example/x/</BaseURL><Period/></MPD>";
        String out2 = CastProtocol.rewriteMpd(withBase, "https://cdn.example/m.mpd", BASE);
        assertTrue(out2.contains(BASE + "/b/" + CastProtocol.b64("https://other.example/x/") + "/"));
    }

    @Test
    public void ssdpAndDescription() {
        Map<String, String> h = CastProtocol.parseSsdp("HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\n"
                + "Location: http://192.168.1.20:9197/dmr\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n");
        assertEquals("http://192.168.1.20:9197/dmr", h.get("LOCATION"));
        assertEquals(Arrays.asList("http://a/1", "http://a/2"), CastProtocol.locations(Arrays.asList(
                "LOCATION: http://a/1\r\n", "LOCATION: http://a/1\r\n", "location: http://a/2\r\n")));

        String desc = "<root xmlns=\"urn:schemas-upnp-org:device-1-0\"><device>"
                + "<friendlyName>[TV] Living Room &amp; Co</friendlyName><UDN>uuid:1234</UDN><serviceList>"
                + "<service><serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>"
                + "<controlURL>/rc</controlURL></service>"
                + "<service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>"
                + "<controlURL>/upnp/control/AVTransport1</controlURL></service>"
                + "</serviceList></device></root>";
        CastProtocol.Renderer r = CastProtocol.parseDescription(desc, "http://192.168.1.20:9197/dmr");
        assertNotNull(r);
        assertEquals("[TV] Living Room & Co", r.name);
        assertEquals("http://192.168.1.20:9197/upnp/control/AVTransport1", r.controlUrl);
        assertEquals("uuid:1234", r.udn);
        assertNull(CastProtocol.parseDescription("<root><device><friendlyName>Speaker</friendlyName></device></root>", "http://x/"));
    }

    @Test
    public void upnpTimes() {
        assertEquals("1:02:03", CastProtocol.hms(3_723_000));
        assertEquals("0:00:00", CastProtocol.hms(-5));
        assertEquals(3_723_000, CastProtocol.parseHms("1:02:03"));
        assertEquals(3_723_500, CastProtocol.parseHms("01:02:03.5"));
        assertEquals(-1, CastProtocol.parseHms("NOT_IMPLEMENTED"));
        assertEquals(-1, CastProtocol.parseHms(null));
    }

    @Test
    public void soapAndDidl() {
        String didl = CastProtocol.didl("News & <Live>", "http://p/r/a/u/x/index.m3u8", "application/x-mpegURL", true);
        assertTrue(didl.contains("<dc:title>News &amp; &lt;Live&gt;</dc:title>"));
        String body = CastProtocol.soap("SetAVTransportURI", "CurrentURI", "http://p/x?a=1&b=2", "CurrentURIMetaData", didl);
        assertTrue(body.contains("<CurrentURI>http://p/x?a=1&amp;b=2</CurrentURI>"));
        assertTrue(body.contains("&lt;DIDL-Lite")); // metadata travels escaped
        assertTrue(body.contains("<InstanceID>0</InstanceID>"));
        assertEquals("PLAYING", CastProtocol.soapValue("<s:Envelope><CurrentTransportState>PLAYING</CurrentTransportState></s:Envelope>", "CurrentTransportState"));
        assertEquals("Illegal MIME-type (714)", CastProtocol.soapError("<UPnPError><errorCode>714</errorCode><errorDescription>Illegal MIME-type</errorDescription></UPnPError>"));
        assertNull(CastProtocol.soapError("<ok/>"));
    }
}
