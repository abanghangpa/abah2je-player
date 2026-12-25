package com.zaa.player;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Moves your whole setup (playlists, favourites, hidden/locked groups, settings) between devices:
 * as a file, or straight from phone to TV box over the home Wi-Fi.
 */
public final class SetupTransfer {

    public static final int PORT = 8765;

    private SetupTransfer() {}

    // =====================================================================================
    // Export / import
    // =====================================================================================

    public static String export(Context c) throws Exception {
        JSONObject o = new JSONObject();
        o.put("format", "abah2jer-setup");
        o.put("version", 1);
        JSONArray src = new JSONArray();
        // the built-in playlist is never exported or sent to another device; it re-seeds itself there
        for (Source s : Managed.withoutManaged(Store.sources(c))) src.put(s.toJson());
        o.put("sources", src);
        o.put("favourites", new JSONArray(Store.favourites(c)));
        Set<String> hidden = Store.hidden(c);
        o.put("hidden", new JSONArray(hidden));
        JSONObject labels = new JSONObject();
        for (String k : hidden) labels.put(k, Store.hiddenLabel(c, k));
        for (String k : Store.locked(c)) labels.put(k, Store.hiddenLabel(c, k));
        o.put("labels", labels);
        o.put("locked", new JSONArray(Store.locked(c)));
        String pin = Store.pinHash(c);
        if (pin != null) o.put("pinHash", pin);
        String rec = Store.recoveryHash(c);
        if (pin != null && rec != null) o.put("pinRecovery", rec);
        o.put("neverMerge", new JSONArray(Store.neverMerge(c)));
        JSONObject settings = new JSONObject();
        settings.put("qualityCap", Store.qualityCap(c));
        settings.put("bufferMode", Store.bufferMode(c));
        settings.put("matchFrameRate", Store.matchFrameRate(c));
        settings.put("levelVolume", Store.levelVolume(c));
        settings.put("captionsOn", Store.captionsOn(c));
        settings.put("hideDuplicates", Store.hideDuplicates(c));
        settings.put("matchStreams", Store.matchStreams(c));
        settings.put("autoSwitchLinks", Store.autoSwitchLinks(c));
        settings.put("theatreAutoSwitch", TheatreStore.autoSwitch(c));
        settings.put("onlineSubtitles", TheatreStore.onlineSubtitles(c));
        settings.put("sweep", Store.sweepEnabled(c));
        settings.put("sortAz", Store.sortAz(c));
        settings.put("resumeLast", Store.resumeLast(c));
        settings.put("pip", Store.pipEnabled(c));
        settings.put("drmBlock", Store.drmBlock(c));
        settings.put("adBreakMode", Store.adBreakMode(c));
        settings.put("autoSkipIntro", Store.autoSkipIntro(c));
        settings.put("sbCategories", Store.sponsorCategories(c));
        settings.put("ytVotes", Store.ytVotes(c));
        settings.put("ytDeArrow", Store.ytDeArrow(c));
        String lang = Store.audioLanguage(c);
        if (lang != null) settings.put("audioLanguage", lang);
        o.put("settings", settings);
        if (TheatreStore.link(c) != null) o.put("theatre", TheatreStore.link(c));
        return o.toString();
    }

    /** Merges a setup into this device. Returns a short summary. */
    public static String importSetup(Context c, String json) throws Exception {
        JSONObject o = new JSONObject(json.trim());
        String fmt = o.optString("format");
        if (!"abah2jer-setup".equals(fmt) && !"zaa-setup".equals(fmt)) throw new Exception("This isn't an abah2jer setup file");

        int added = 0;
        JSONArray src = o.optJSONArray("sources");
        List<Source> existing = Store.sources(c);
        Set<String> ids = new HashSet<>();
        for (Source s : existing) ids.add(s.id);
        if (src != null) {
            for (int i = 0; i < src.length(); i++) {
                Source s = Source.fromJson(src.getJSONObject(i));
                if (Managed.isManaged(s)) continue; // the built-in playlist seeds itself; never import one
                if (!ids.contains(s.id)) added++;
                Store.saveSource(c, s); // same id = updated, new id = added
                Store.cacheFile(c, s.id).delete();
            }
        }
        Set<String> favs = Store.favourites(c);
        addAll(favs, o.optJSONArray("favourites"));
        Store.setFavourites(c, favs);

        Set<String> hidden = Store.hidden(c);
        addAll(hidden, o.optJSONArray("hidden"));
        Store.setHidden(c, hidden);
        Set<String> locked = Store.locked(c);
        addAll(locked, o.optJSONArray("locked"));
        Store.setLocked(c, locked);
        JSONObject labels = o.optJSONObject("labels");
        if (labels != null) {
            JSONArray names = labels.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    String k = names.getString(i);
                    Store.setHiddenLabel(c, k, labels.optString(k, k));
                }
            }
        }
        if (o.has("pinHash") && Store.pinHash(c) == null) {
            Store.setPinHash(c, o.getString("pinHash"));
            Store.setRecoveryHash(c, o.has("pinRecovery") ? o.getString("pinRecovery") : null);
        }
        Set<String> nm = Store.neverMerge(c);
        addAll(nm, o.optJSONArray("neverMerge"));
        for (String n : nm) Store.addNeverMerge(c, n);

        if (TheatreStore.link(c) == null) {
            String theatre = Stremio.manifestLink(o.optString("theatre"));
            if (theatre != null) TheatreStore.setLink(c, theatre);
        }

        JSONObject st = o.optJSONObject("settings");
        if (st != null) {
            if (st.has("qualityCap")) Store.setQualityCap(c, st.getInt("qualityCap"));
            if (st.has("bufferMode")) Store.setBufferMode(c, st.getInt("bufferMode"));
            if (st.has("matchFrameRate")) Store.setMatchFrameRate(c, st.getBoolean("matchFrameRate"));
            if (st.has("levelVolume")) Store.setLevelVolume(c, st.getBoolean("levelVolume"));
            if (st.has("captionsOn")) Store.setCaptionsOn(c, st.getBoolean("captionsOn"));
            if (st.has("hideDuplicates")) Store.setHideDuplicates(c, st.getBoolean("hideDuplicates"));
            if (st.has("matchStreams")) Store.setMatchStreams(c, st.getBoolean("matchStreams"));
            if (st.has("autoSwitchLinks")) Store.setAutoSwitchLinks(c, st.getBoolean("autoSwitchLinks"));
            if (st.has("onlineSubtitles")) TheatreStore.setOnlineSubtitles(c, st.getBoolean("onlineSubtitles"));
            if (st.has("theatreAutoSwitch")) TheatreStore.setAutoSwitch(c, st.getBoolean("theatreAutoSwitch"));
            if (st.has("sweep")) Store.setSweepEnabled(c, st.getBoolean("sweep"));
            if (st.has("sortAz")) Store.setSortAz(c, st.getBoolean("sortAz"));
            if (st.has("resumeLast")) Store.setResumeLast(c, st.getBoolean("resumeLast"));
            if (st.has("pip")) Store.setPipEnabled(c, st.getBoolean("pip"));
            if (st.has("drmBlock")) Store.setDrmBlock(c, st.getBoolean("drmBlock"));
            if (st.has("adBreakMode")) Store.setAdBreakMode(c, st.getInt("adBreakMode"));
            if (st.has("autoSkipIntro")) Store.setAutoSkipIntro(c, st.getBoolean("autoSkipIntro"));
            if (st.has("sbCategories")) Store.setSponsorCategories(c, st.getString("sbCategories"));
            if (st.has("ytVotes")) Store.setYtVotes(c, st.getBoolean("ytVotes"));
            if (st.has("ytDeArrow")) Store.setYtDeArrow(c, st.getBoolean("ytDeArrow"));
            if (st.has("audioLanguage")) Store.setAudioLanguage(c, st.getString("audioLanguage"));
        }
        if (Store.current(c) == null && !Store.sources(c).isEmpty()) {
            Store.setCurrent(c, Store.sources(c).get(0).id);
        }
        int total = src != null ? src.length() : 0;
        return total + " playlist" + (total == 1 ? "" : "s") + " received (" + added + " new), "
                + "favourites, hidden/locked groups and settings applied";
    }

    private static void addAll(Set<String> into, JSONArray a) {
        if (a == null) return;
        for (int i = 0; i < a.length(); i++) into.add(a.optString(i));
    }

    // =====================================================================================
    // Phone -> TV over Wi-Fi
    // =====================================================================================

    /** This device's address on the home network, e.g. 192.168.1.23 (null if not on Wi-Fi/LAN). */
    public static String localAddress() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** 8 characters (no 0/O, 1/I/L), shown as "K7M2-Q9XP": about 850 billion possibilities. */
    public static String newCode() {
        final String abc = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
        SecureRandom rnd = new SecureRandom();
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i == 4) b.append('-');
            b.append(abc.charAt(rnd.nextInt(abc.length())));
        }
        return b.toString();
    }

    static String normaliseCode(String code) {
        return code == null ? "" : code.toUpperCase(java.util.Locale.US).replaceAll("[^A-Z0-9]", "");
    }

    /** Wrong codes before the TV stops listening. */
    public static final int MAX_WRONG = 5;
    private static final String MAGIC = "ABJ1:";
    private static final int ITERATIONS = 120_000;

    private static javax.crypto.SecretKey keyFor(String code, byte[] salt) throws Exception {
        javax.crypto.SecretKeyFactory f = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1");
        byte[] k = f.generateSecret(new javax.crypto.spec.PBEKeySpec(normaliseCode(code).toCharArray(), salt,
                ITERATIONS, 256)).getEncoded();
        return new javax.crypto.spec.SecretKeySpec(k, "AES");
    }

    /** The setup is encrypted with the code, so nothing readable (logins, PIN hashes) crosses the network. */
    static String encrypt(String json, String code) throws Exception {
        SecureRandom rnd = new SecureRandom();
        byte[] salt = new byte[16], iv = new byte[12];
        rnd.nextBytes(salt);
        rnd.nextBytes(iv);
        javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        c.init(javax.crypto.Cipher.ENCRYPT_MODE, keyFor(code, salt), new javax.crypto.spec.GCMParameterSpec(128, iv));
        byte[] ct = c.doFinal(json.getBytes(StandardCharsets.UTF_8));
        byte[] all = new byte[salt.length + iv.length + ct.length];
        System.arraycopy(salt, 0, all, 0, 16);
        System.arraycopy(iv, 0, all, 16, 12);
        System.arraycopy(ct, 0, all, 28, ct.length);
        return MAGIC + android.util.Base64.encodeToString(all, android.util.Base64.NO_WRAP);
    }

    /** Returns the setup, or null when the code is wrong (or it was tampered with). */
    static String decrypt(String payload, String code) {
        try {
            if (payload == null || !payload.startsWith(MAGIC)) return null;
            byte[] all = android.util.Base64.decode(payload.substring(MAGIC.length()).trim(), android.util.Base64.DEFAULT);
            if (all.length < 28 + 16) return null;
            byte[] salt = java.util.Arrays.copyOfRange(all, 0, 16);
            byte[] iv = java.util.Arrays.copyOfRange(all, 16, 28);
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            c.init(javax.crypto.Cipher.DECRYPT_MODE, keyFor(code, salt), new javax.crypto.spec.GCMParameterSpec(128, iv));
            return new String(c.doFinal(all, 28, all.length - 28), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    public interface Received {
        /** A setup arrived with the right code; ask before using it. */
        void onSetup(String json, String from);

        /** Too many wrong codes: the TV stopped listening. */
        void onGaveUp();
    }

    /** Waits for a phone to send its setup. Close the returned socket to stop. */
    public static ServerSocket receive(final String code, final Received callback) throws Exception {
        final ServerSocket server = new ServerSocket(PORT);
        Thread t = new Thread(() -> {
            int wrong = 0;
            while (!server.isClosed()) {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(15000);
                    String body = readRequest(s.getInputStream());
                    OutputStream out = s.getOutputStream();
                    String json = body == null ? null : decrypt(body, code);
                    if (json == null) {
                        wrong++;
                        out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 10\r\nConnection: close\r\n\r\nWrong code"
                                .getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        if (wrong >= MAX_WRONG) {
                            server.close();
                            callback.onGaveUp();
                        }
                        continue;
                    }
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK"
                            .getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    server.close();
                    callback.onSetup(json, s.getInetAddress().getHostAddress());
                } catch (Exception ignored) {
                    // a bad request or the server was closed; keep waiting unless closed
                }
            }
        }, "setup-receiver");
        t.setDaemon(true);
        t.start();
        return server;
    }

    /** Reads a POST /setup request and returns its (encrypted) body, or null for anything else. */
    private static String readRequest(InputStream in) throws Exception {
        // headers end at a blank line; read them byte by byte so the body length (in bytes) is exact
        java.io.ByteArrayOutputStream head = new java.io.ByteArrayOutputStream();
        int b, matched = 0;
        byte[] end = {'\r', '\n', '\r', '\n'};
        while ((b = in.read()) != -1) {
            head.write(b);
            matched = (b == end[matched]) ? matched + 1 : (b == '\r' ? 1 : 0);
            if (matched == 4) break;
            if (head.size() > 16_384) return null;
        }
        String[] lines = head.toString("UTF-8").split("\r\n");
        if (lines.length == 0 || !(lines[0].startsWith("POST /setup ") || lines[0].startsWith("POST /setup?"))) return null;
        int length = 0;
        for (String line : lines) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
                length = Integer.parseInt(line.substring(colon + 1).trim());
            }
        }
        if (length <= 0 || length > 5_000_000) return null;
        byte[] body = new byte[length];
        int got = 0;
        while (got < length) {
            int n = in.read(body, got, length - got);
            if (n < 0) break;
            got += n;
        }
        return new String(body, 0, got, StandardCharsets.UTF_8);
    }

    /** Sends this device's setup to a TV box showing "address + code". */
    public static void send(Context c, String address, String code) throws Exception {
        String a = address.trim();
        if (a.startsWith("http://")) a = a.substring(7);
        if (!a.contains(":")) a = a + ":" + PORT;
        byte[] data = encrypt(export(c), code).getBytes(StandardCharsets.UTF_8);
        HttpURLConnection con = (HttpURLConnection) new URL("http://" + a + "/setup").openConnection();
        con.setConnectTimeout(8000);
        con.setReadTimeout(15000);
        con.setDoOutput(true);
        con.setRequestMethod("POST");
        con.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
        con.setFixedLengthStreamingMode(data.length);
        try (OutputStream out = con.getOutputStream()) {
            out.write(data);
        }
        int status = con.getResponseCode();
        con.disconnect();
        if (status == 403) throw new Exception("Wrong code. Check the code shown on the TV "
                + "(both devices need this version of abah2jer).");
        if (status != 200) throw new Exception("The TV replied " + status);
    }
}
