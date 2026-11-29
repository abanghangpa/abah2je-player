package com.tonton.player;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;

import java.net.HttpURLConnection;
import java.net.URL;

/** Is the device itself online? Used so a Wi-Fi drop isn't blamed on the channel. Call off the main thread. */
public final class NetCheck {

    private static final String[] CHECK_URLS = {
            "https://connectivitycheck.gstatic.com/generate_204",
            "http://connectivitycheck.android.com/generate_204",
            "https://www.cloudflare.com/cdn-cgi/trace"};

    private NetCheck() {}

    /** Quick: is any network connected at all? (Safe on the main thread.) */
    @SuppressWarnings("deprecation")
    public static boolean hasNetwork(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkInfo ni = cm != null ? cm.getActiveNetworkInfo() : null;
            return ni != null && ni.isConnected();
        } catch (Exception e) {
            return true; // can't tell; don't block playback
        }
    }

    /** Thorough: connected AND can actually reach the internet (not stuck on a dead router). */
    public static boolean hasInternet(Context ctx) {
        if (!hasNetwork(ctx)) return false;
        for (String u : CHECK_URLS) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(u).openConnection();
                c.setConnectTimeout(5000);
                c.setReadTimeout(5000);
                c.setInstanceFollowRedirects(false);
                c.setUseCaches(false);
                int code = c.getResponseCode();
                if (code == 204 || (code == 200 && u.contains("cloudflare"))) return true;
            } catch (Exception ignored) {
                // try the next one
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return false;
    }
}
