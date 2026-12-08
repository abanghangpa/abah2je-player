package com.zaa.player;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.json.JSONArray;
import org.json.JSONObject;

import okhttp3.Dns;

/**
 * Looks up the Worker's address over encrypted DNS (DNS-over-HTTPS), so a Wi-Fi network whose DNS
 * blocks or redirects {@code *.workers.dev} can't stop sign-in, the playlist or {@code /play} links.
 *
 * <p>Only the Worker's own host goes this way; every other host (stream origins, GitHub, logos)
 * keeps the phone's normal DNS. The resolvers are reached by IP address (1.1.1.1, 1.0.0.1,
 * 8.8.8.8), so nothing here depends on the network's DNS. If every resolver fails, the last good
 * answer is reused, and after that the phone's own DNS.
 *
 * <p>This beats DNS blocking and DNS redirection. It can't help if a network blocks the Worker by
 * IP address or by inspecting the TLS server name; a custom domain is the fix for that.
 */
public final class WorkerDns implements Dns {

    private static final WorkerDns INSTANCE = new WorkerDns();

    /** JSON DoH endpoints, addressed by IP so they don't need DNS themselves. */
    private static final String[] RESOLVERS = {
            "https://1.1.1.1/dns-query?type=%s&name=%s",
            "https://1.0.0.1/dns-query?type=%s&name=%s",
            "https://8.8.8.8/resolve?type=%s&name=%s",
    };

    private static final int TIMEOUT_MS = 4000;
    private static final long MIN_TTL_MS = 60_000L;
    private static final long MAX_TTL_MS = 30 * 60_000L;

    private static final class Entry {
        final List<InetAddress> addresses;
        final long expires;

        Entry(List<InetAddress> addresses, long expires) {
            this.addresses = addresses;
            this.expires = expires;
        }
    }

    private final Map<String, Entry> cache = new HashMap<>();

    private WorkerDns() {}

    public static WorkerDns get() {
        return INSTANCE;
    }

    /** The Worker's host name in lower case, or "" when the app isn't using a Worker. */
    static String workerHost() {
        try {
            String base = Managed.WORKER_BASE.trim();
            if (base.isEmpty()) return "";
            String h = new URL(base).getHost();
            return h == null ? "" : h.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return "";
        }
    }

    /** Is {@code url} on the Worker's host? */
    static boolean isWorkerUrl(String url) {
        String host = workerHost();
        if (host.isEmpty() || url == null) return false;
        try {
            return host.equals(new URL(url).getHost().toLowerCase(Locale.ROOT));
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public List<InetAddress> lookup(String hostname) throws UnknownHostException {
        String host = hostname == null ? "" : hostname.toLowerCase(Locale.ROOT);
        if (host.isEmpty() || !host.equals(workerHost())) return Dns.SYSTEM.lookup(hostname);

        Entry cached;
        synchronized (cache) {
            cached = cache.get(host);
        }
        long now = System.currentTimeMillis();
        if (cached != null && cached.expires > now) return cached.addresses;

        Entry fresh = resolve(host);
        if (fresh != null) {
            synchronized (cache) {
                cache.put(host, fresh);
            }
            return fresh.addresses;
        }
        if (cached != null) return cached.addresses; // stale beats nothing
        AppLog.w("WorkerDns", "encrypted lookup failed for " + host + ", using the network's DNS");
        return Dns.SYSTEM.lookup(hostname);
    }

    private static Entry resolve(String host) {
        for (String resolver : RESOLVERS) {
            List<InetAddress> out = new ArrayList<>();
            long ttl = MAX_TTL_MS;
            for (String type : new String[]{"A", "AAAA"}) {
                try {
                    long t = query(resolver, type, host, out);
                    if (t > 0) ttl = Math.min(ttl, t);
                } catch (Exception e) {
                    // try the next record type / resolver
                }
            }
            if (!out.isEmpty()) {
                // IPv4 first: many Wi-Fi networks advertise IPv6 that doesn't actually route
                List<InetAddress> v4 = new ArrayList<>(), v6 = new ArrayList<>();
                for (InetAddress a : out) (a.getAddress().length == 4 ? v4 : v6).add(a);
                v4.addAll(v6);
                return new Entry(Collections.unmodifiableList(v4),
                        System.currentTimeMillis() + Math.max(MIN_TTL_MS, ttl));
            }
        }
        return null;
    }

    /** Adds the answers for one record type to {@code out}; returns the smallest TTL in ms, or 0. */
    private static long query(String resolver, String type, String host, List<InetAddress> out) throws IOException {
        String url = String.format(Locale.ROOT, resolver, type, URLEncoder.encode(host, "UTF-8"));
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(TIMEOUT_MS);
            c.setReadTimeout(TIMEOUT_MS);
            c.setRequestProperty("Accept", "application/dns-json");
            if (c.getResponseCode() != 200) return 0;
            String body;
            try (InputStream in = c.getInputStream()) {
                body = readSmall(in);
            }
            JSONObject json = new JSONObject(body);
            if (json.optInt("Status", -1) != 0) return 0;
            JSONArray answers = json.optJSONArray("Answer");
            if (answers == null) return 0;
            int wanted = "A".equals(type) ? 1 : 28;
            long ttl = 0;
            for (int i = 0; i < answers.length(); i++) {
                JSONObject a = answers.optJSONObject(i);
                if (a == null || a.optInt("type") != wanted) continue; // skip CNAMEs
                String ip = a.optString("data", "");
                if (!looksLikeIp(ip)) continue;
                out.add(InetAddress.getByName(ip)); // a literal: no DNS lookup happens here
                long t = a.optLong("TTL", 0) * 1000L;
                if (t > 0) ttl = ttl == 0 ? t : Math.min(ttl, t);
            }
            return ttl;
        } catch (org.json.JSONException e) {
            return 0;
        } finally {
            c.disconnect();
        }
    }

    private static boolean looksLikeIp(String s) {
        return s.matches("\\d{1,3}(\\.\\d{1,3}){3}") || (s.indexOf(':') >= 0 && s.matches("[0-9a-fA-F:.]+"));
    }

    private static String readSmall(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (out.size() + n > 64 * 1024) throw new IOException("DNS answer too large");
            out.write(buf, 0, n);
        }
        return out.toString("UTF-8");
    }
}
