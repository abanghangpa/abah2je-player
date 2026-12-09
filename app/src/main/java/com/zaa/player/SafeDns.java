package com.zaa.player;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import okhttp3.Dns;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Host lookups that get past DNS blocking.
 *
 * <p>Some Wi-Fi networks and ISPs block a site by lying about its address: the name doesn't resolve,
 * or resolves to 0.0.0.0, a loopback or LAN address, or a block page. Malaysian ISPs also intercept
 * plain DNS sent to 1.1.1.1 and 8.8.8.8, so changing the phone's DNS server doesn't help. DNS over
 * HTTPS (DoH) can't be intercepted that way, so when the normal lookup fails or looks blocked, we
 * ask Cloudflare's and Google's DoH services instead, reached by IP address so no lookup is needed
 * to find them.
 *
 * <p>A host whose connection fails after a normal lookup (e.g. a block page whose certificate
 * doesn't match) is remembered with {@link #avoidSystemDns}, and from then on, until the app
 * restarts, is looked up over DoH first.
 *
 * <p>This only helps against DNS blocking. A network that blocks the server's address itself, or
 * filters by the name sent in the TLS handshake, still blocks it; a mirror address is the fix then.
 */
public final class SafeDns implements Dns {

    private static final String TAG = "SafeDns";

    public static final SafeDns INSTANCE = new SafeDns();

    /** DoH services in the order we try them, reached by IP address. */
    private static final String[] RESOLVERS = {
            "https://1.1.1.1/dns-query?type=A&name=",
            "https://8.8.8.8/resolve?type=A&name=",
            "https://1.0.0.1/dns-query?type=A&name=",
            "https://8.8.4.4/resolve?type=A&name=",
    };

    /** Hosts whose normal lookup led to a failed connection: use DoH for them first. */
    private final Map<String, Boolean> avoid = new ConcurrentHashMap<>();
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    private static final class Cached {
        final List<InetAddress> addrs;
        final long until;

        Cached(List<InetAddress> addrs, long until) {
            this.addrs = addrs;
            this.until = until;
        }
    }

    private volatile OkHttpClient doh;

    private SafeDns() {}

    /** The next lookups of {@code host} go over DoH first. Returns false if it already did. */
    public boolean avoidSystemDns(String host) {
        if (host == null || isIpLiteral(host) || !isPublicName(host)) return false;
        return avoid.put(host.toLowerCase(Locale.ROOT), Boolean.TRUE) == null;
    }

    @Override
    public List<InetAddress> lookup(String host) throws UnknownHostException {
        if (isIpLiteral(host) || !isPublicName(host)) return Dns.SYSTEM.lookup(host);
        String key = host.toLowerCase(Locale.ROOT);
        if (avoid.containsKey(key)) {
            List<InetAddress> viaDoh = doh(key);
            if (!viaDoh.isEmpty()) return viaDoh;
            return Dns.SYSTEM.lookup(host);
        }
        List<InetAddress> system;
        try {
            system = Dns.SYSTEM.lookup(host);
        } catch (UnknownHostException e) {
            List<InetAddress> viaDoh = doh(key);
            if (viaDoh.isEmpty()) throw e;
            avoid.put(key, Boolean.TRUE);
            AppLog.w(TAG, "Lookup of " + host + " failed; using DNS over HTTPS");
            return viaDoh;
        }
        if (!looksBlocked(system)) return system;
        List<InetAddress> viaDoh = doh(key);
        if (viaDoh.isEmpty()) return system; // maybe a real LAN server after all
        avoid.put(key, Boolean.TRUE);
        AppLog.w(TAG, "Lookup of " + host + " looks blocked; using DNS over HTTPS");
        return viaDoh;
    }

    /** {@code host}'s addresses from a DoH service, or an empty list if none answered. */
    private List<InetAddress> doh(String host) {
        Cached c = cache.get(host);
        if (c != null && c.until > System.currentTimeMillis()) return c.addrs;
        for (String resolver : RESOLVERS) {
            Request req = new Request.Builder()
                    .url(resolver + host)
                    .header("Accept", "application/dns-json")
                    .build();
            try (Response r = dohClient().newCall(req).execute()) {
                if (!r.isSuccessful() || r.body() == null) continue;
                Answer a = parseAnswer(r.body().string());
                if (a.ips.isEmpty()) continue;
                List<InetAddress> out = new ArrayList<>();
                for (String ip : a.ips) out.add(InetAddress.getByName(ip)); // IP literal: no lookup
                out = Collections.unmodifiableList(out);
                cache.put(host, new Cached(out, System.currentTimeMillis() + a.ttlSeconds * 1000L));
                return out;
            } catch (Exception ignored) {
                // try the next service
            }
        }
        return Collections.emptyList();
    }

    private OkHttpClient dohClient() {
        OkHttpClient c = doh;
        if (c == null) {
            synchronized (this) {
                if (doh == null) {
                    doh = new OkHttpClient.Builder()
                            .connectTimeout(6, TimeUnit.SECONDS)
                            .readTimeout(6, TimeUnit.SECONDS)
                            .build();
                }
                c = doh;
            }
        }
        return c;
    }

    /** A DoH JSON reply's IPv4 addresses and how long to keep them. */
    static final class Answer {
        final List<String> ips;
        final int ttlSeconds;

        Answer(List<String> ips, int ttlSeconds) {
            this.ips = ips;
            this.ttlSeconds = ttlSeconds;
        }
    }

    /** Reads a Cloudflare/Google DNS JSON reply ({@code {"Status":0,"Answer":[{"type":1,"data":"…","TTL":…}]}}). */
    static Answer parseAnswer(String json) {
        List<String> ips = new ArrayList<>();
        int ttl = 3600;
        try {
            JSONObject o = new JSONObject(json);
            if (o.optInt("Status", 0) != 0) return new Answer(ips, 60);
            JSONArray answers = o.optJSONArray("Answer");
            if (answers != null) {
                for (int i = 0; i < answers.length(); i++) {
                    JSONObject a = answers.optJSONObject(i);
                    if (a == null || a.optInt("type") != 1) continue; // A records; CNAMEs are already followed
                    String ip = a.optString("data", "").trim();
                    if (!isIpv4(ip)) continue;
                    ips.add(ip);
                    ttl = Math.min(ttl, Math.max(60, a.optInt("TTL", 300)));
                }
            }
        } catch (Exception ignored) {
        }
        return new Answer(ips, ips.isEmpty() ? 60 : ttl);
    }

    /** Addresses a block usually hands out: 0.0.0.0, loopback, or a private LAN address. */
    static boolean looksBlocked(List<InetAddress> addrs) {
        if (addrs == null || addrs.isEmpty()) return true;
        for (InetAddress a : addrs) {
            if (!(a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isSiteLocalAddress()
                    || a.isLinkLocalAddress())) {
                return false;
            }
        }
        return true;
    }

    /** A name that public DNS would know: has a dot and isn't a local-only name. */
    static boolean isPublicName(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        if (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        return h.indexOf('.') > 0 && !h.equals("localhost") && !h.endsWith(".local")
                && !h.endsWith(".lan") && !h.endsWith(".home") && !h.endsWith(".home.arpa")
                && !h.endsWith(".internal") && !h.endsWith(".localdomain");
    }

    static boolean isIpLiteral(String host) {
        return host.indexOf(':') >= 0 || isIpv4(host);
    }

    static boolean isIpv4(String s) {
        String[] p = s.split("\\.", -1);
        if (p.length != 4) return false;
        for (String x : p) {
            if (x.isEmpty() || x.length() > 3) return false;
            for (int i = 0; i < x.length(); i++) if (!Character.isDigit(x.charAt(i))) return false;
            if (Integer.parseInt(x) > 255) return false;
        }
        return true;
    }

    /**
     * Retries a request once over DoH when its connection fails after a normal lookup, as happens when
     * the network's DNS points the name at a block page. For OkHttp clients that use {@link #INSTANCE}.
     */
    public static final Interceptor RETRY = chain -> {
        Request req = chain.request();
        try {
            return chain.proceed(req);
        } catch (IOException e) {
            if (chain.call().isCanceled() || !INSTANCE.avoidSystemDns(req.url().host())) throw e;
            AppLog.w(TAG, "Connection to " + req.url().host() + " failed (" + e + "); retrying with DNS over HTTPS");
            return chain.proceed(req);
        }
    };
}
