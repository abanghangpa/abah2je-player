package com.zaa.player;

import android.content.Context;
import android.net.wifi.WifiManager;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/** A smart TV or media box that takes DLNA (UPnP AVTransport) commands: Samsung, LG, Sony, Hisense… */
final class DlnaTv implements CastController.TvTarget {
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build();
    private static final MediaType XML = MediaType.parse("text/xml; charset=\"utf-8\"");

    private final CastProtocol.Renderer r;

    DlnaTv(CastProtocol.Renderer r) {
        this.r = r;
    }

    @Override
    public String name() {
        return r.name;
    }

    @Override
    public String kind() {
        return "Smart TV (DLNA)";
    }

    @Override
    public String id() {
        return r.udn != null ? r.udn : r.location;
    }

    /**
     * Looks for renderers on the Wi-Fi for about {@code ms}; each new one is reported as found
     * (on this worker thread). Blocking: call off the main thread.
     */
    static void discover(Context c, int ms, CastController.Found found) {
        WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        WifiManager.MulticastLock lock = wm != null ? wm.createMulticastLock("abah2jer:dlna") : null;
        Set<String> seen = new HashSet<>();
        Set<String> seenIds = new HashSet<>();
        try {
            if (lock != null) {
                lock.setReferenceCounted(false);
                lock.acquire();
            }
            try (DatagramSocket sock = new DatagramSocket()) {
                sock.setSoTimeout(400);
                InetAddress group = InetAddress.getByName(CastProtocol.SSDP_ADDRESS);
                long end = System.currentTimeMillis() + ms;
                long nextSearch = 0;
                byte[] buf = new byte[4096];
                while (System.currentTimeMillis() < end) {
                    if (System.currentTimeMillis() >= nextSearch) { // ask a few times: UDP gets lost
                        for (String st : new String[]{"urn:schemas-upnp-org:device:MediaRenderer:1",
                                CastProtocol.AVTRANSPORT}) {
                            byte[] msg = CastProtocol.mSearch(st).getBytes(StandardCharsets.US_ASCII);
                            sock.send(new DatagramPacket(msg, msg.length, group, CastProtocol.SSDP_PORT));
                        }
                        nextSearch = System.currentTimeMillis() + 1500;
                    }
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        sock.receive(p);
                        String reply = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                        String loc = CastProtocol.parseSsdp(reply).get("LOCATION");
                        if (loc == null || !seen.add(loc)) continue;
                        CastProtocol.Renderer r = describe(loc);
                        if (r == null) continue;
                        DlnaTv tv = new DlnaTv(r);
                        if (seenIds.add(tv.id())) found.found(tv);
                    } catch (SocketTimeoutException ignored) {
                    }
                }
            }
        } catch (IOException e) {
            AppLog.w("cast", "DLNA search failed: " + e.getMessage());
        } finally {
            if (lock != null && lock.isHeld()) lock.release();
        }
    }

    private static CastProtocol.Renderer describe(String location) {
        try (Response resp = HTTP.newCall(new Request.Builder().url(location).build()).execute()) {
            if (!resp.isSuccessful() || resp.body() == null) return null;
            return CastProtocol.parseDescription(resp.body().string(), location);
        } catch (Exception e) {
            return null;
        }
    }

    private String call(String action, String... args) throws IOException {
        Request req = new Request.Builder().url(r.controlUrl)
                .header("SOAPACTION", "\"" + CastProtocol.AVTRANSPORT + "#" + action + "\"")
                .post(RequestBody.create(CastProtocol.soap(action, args), XML))
                .build();
        try (Response resp = HTTP.newCall(req).execute()) {
            String body = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) {
                String why = CastProtocol.soapError(body);
                throw new IOException(r.name + " refused " + action + (why != null ? ": " + why : " (HTTP " + resp.code() + ")"));
            }
            return body;
        }
    }

    // All of these block (network): CastController runs them off the main thread.

    @Override
    public void play(CastController.CastMedia m) throws IOException {
        try {
            call("Stop"); // some TVs won't take a new link while playing
        } catch (IOException ignored) {
        }
        call("SetAVTransportURI", "CurrentURI", m.url,
                "CurrentURIMetaData", CastProtocol.didl(m.title, m.url, m.mime, m.live));
        call("Play", "Speed", "1");
    }

    @Override
    public void pause() throws IOException {
        call("Pause");
    }

    @Override
    public void resume() throws IOException {
        call("Play", "Speed", "1");
    }

    @Override
    public void stop() throws IOException {
        call("Stop");
    }

    @Override
    public void seek(long ms) throws IOException {
        call("Seek", "Unit", "REL_TIME", "Target", CastProtocol.hms(ms));
    }

    @Override
    public long[] position() throws IOException {
        String reply = call("GetPositionInfo");
        long pos = CastProtocol.parseHms(CastProtocol.soapValue(reply, "RelTime"));
        long dur = CastProtocol.parseHms(CastProtocol.soapValue(reply, "TrackDuration"));
        return pos < 0 ? null : new long[]{pos, dur > 0 ? dur : -1};
    }

    @Override
    public String state() throws IOException {
        return CastProtocol.soapValue(call("GetTransportInfo"), "CurrentTransportState");
    }
}
