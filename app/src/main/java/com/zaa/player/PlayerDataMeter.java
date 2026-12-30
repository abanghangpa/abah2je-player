package com.zaa.player;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.view.View;
import android.widget.Toast;

/**
 * Full-screen live player.
 * Phone: swipe up/down = channel, tap = info, double-tap left/right = -10s/+10s, double-tap middle = aspect,
 *        hold = player menu.
 * Remote: ▲/▼ = channel above/below in the list (CH+/CH− = next/previous), OK = info (OK again = pause),
 *         ◀/▶ = the channel's other links (in a movie or catch-up: -10s/+10s), ⏪/⏩ = rewind/forward,
 *         hold OK or MENU = player menu, CC = captions.
 */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)

/**
 * Player screen: mobile-data metering and waiting for the network to come back.
 * Part of {@link PlayerActivity}, split into layers to keep each file small: PlayerBase -> PlayerDataMeter -> PlayerTheatre -> PlayerRecovery -> PlayerTracks -> PlayerScreenTime -> PlayerYouTube -> PlayerControls -> PlayerEngine -> PlayerActivity.
 */
abstract class PlayerDataMeter extends PlayerBase {

    // ----- data meter -----
    static final long HEAVY_BYTES_PER_HOUR = 1_500_000_000L;
    final long[] rateBytes = new long[13];   // samples every 5s -> last 60s
    final long[] rateTimes = new long[13];
    int rateIdx;
    long lastSavedBytes;
    boolean metered;
    final java.util.Set<String> warnedChannels = new java.util.HashSet<>();
    ConnectivityManager.NetworkCallback netCallback;

    // ---------- data meter ----------

    @SuppressWarnings("deprecation")
    boolean isMetered() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            return cm != null && cm.isActiveNetworkMetered();
        } catch (Exception e) {
            return false;
        }
    }

    void sampleMeter() {
        metered = isMetered();
        rateIdx = (rateIdx + 1) % rateBytes.length;
        rateBytes[rateIdx] = bytesTotal.get();
        rateTimes[rateIdx] = WrongClock.ticks();
        saveMobileBytes();
        if (info.getVisibility() == View.VISIBLE) updateInfoText();
        // warn once per channel when it's heavy on mobile data
        long perHour = bytesPerHour();
        Channel c = list.get(index);
        if (metered && perHour > HEAVY_BYTES_PER_HOUR && warnedChannels.add(c.url)) {
            Toast.makeText(this, "⚠ On mobile data: \"" + c.name + "\" uses about " + formatBytes(perHour)
                    + " per hour.\n" + menuHint() + " → Other versions for a lighter copy.", Toast.LENGTH_LONG).show();
        }
    }

    /** Download rate over the last minute, as bytes per hour (0 until there's enough data). */
    long bytesPerHour() {
        int oldest = (rateIdx + 1) % rateBytes.length;
        long t0 = rateTimes[oldest], t1 = rateTimes[rateIdx];
        if (t0 == 0) { // fewer than 13 samples yet: use the first one we have
            for (int i = 0; i < rateTimes.length; i++) {
                int k = (oldest + i) % rateTimes.length;
                if (rateTimes[k] != 0) {
                    oldest = k;
                    t0 = rateTimes[k];
                    break;
                }
            }
        }
        long dt = t1 - t0;
        if (dt < 15_000) return 0;
        long db = rateBytes[rateIdx] - rateBytes[oldest];
        return db * 3_600_000L / dt;
    }

    void saveMobileBytes() {
        long now = bytesTotal.get();
        long delta = now - lastSavedBytes;
        lastSavedBytes = now;
        if (metered) Store.addMobileBytes(this, delta);
    }

    String dataLine() {
        StringBuilder b = new StringBuilder("Data: ").append(formatBytes(bytesTotal.get())).append(" this session");
        long ph = bytesPerHour();
        if (ph > 0) b.append(" · ~").append(formatBytes(ph)).append("/hour");
        if (metered) b.append("\n📶 Mobile data today: ").append(formatBytes(Store.mobileBytesToday(this)));
        return b.toString();
    }

    // =====================================================================================
    // Device connection
    // =====================================================================================

    void registerNetworkCallback() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            netCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    handler.postDelayed(() -> {
                        if (waitingForNetwork) handler.post(networkPoll);
                    }, 1500);
                }
            };
            cm.registerNetworkCallback(new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), netCallback);
        } catch (Exception ignored) {
            netCallback = null;
        }
    }

    void unregisterNetworkCallback() {
        if (netCallback == null) return;
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) cm.unregisterNetworkCallback(netCallback);
        } catch (Exception ignored) {
        }
        netCallback = null;
    }

    /** A secure link can't open yet because this device's clock isn't set. */
    static boolean clockAtFault(String url) {
        return WrongClock.behind() && !url.startsWith("http://");
    }

    void waitForNetwork() {
        boolean clock = WrongClock.behind();
        AppLog.w("network", clock ? "this device's clock isn't set (it says " + WrongClock.today() + "): waiting"
                : "no internet on this device: waiting");
        waitingForNetwork = true;
        netCheckToken++;
        retries = 0;
        showError(clock ? "Waiting for this device's clock (it says " + WrongClock.today() + ")\n\n"
                + "Secure links only open with the right date. Playback starts by itself once it's set, usually "
                + "within a minute or two of being online. If not, set it in the device's Settings → Date & time."
                : "No internet connection on this device\n\n"
                + "The channel isn't the problem. Playback resumes automatically when you're back online.");
        handler.removeCallbacks(networkPoll);
        handler.postDelayed(networkPoll, 3000);
    }

    void resumeAfterNetwork() {
        AppLog.i("network", "internet back: resuming");
        waitingForNetwork = false;
        netCheckToken++;
        retries = 0;
        error.setVisibility(View.GONE);
        startChannel(usingHls);
        showInfo();
    }
}
