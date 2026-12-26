package com.zaa.player;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.audiofx.DynamicsProcessing;
import android.os.Build;
import android.provider.Settings;
import android.view.Display;
import android.view.View;
import android.view.WindowManager;
import android.widget.Toast;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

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
 * Player screen: video quality, frame rate, audio tracks, the leveller, captions and resize.
 * Part of {@link PlayerActivity}, split into layers to keep each file small: PlayerBase -> PlayerDataMeter -> PlayerTheatre -> PlayerRecovery -> PlayerTracks -> PlayerScreenTime -> PlayerYouTube -> PlayerControls -> PlayerEngine -> PlayerActivity.
 */
abstract class PlayerTracks extends PlayerRecovery {
    /** Quality chosen in the player for this session (overrides the Settings cap); -1 = use Settings. */
    int sessionMaxHeight = -1;
    boolean manualCaption;
    final OnlineSubtitles online = new OnlineSubtitles(this);
    int originalModeId = -1;
    int audioSessionId = C.AUDIO_SESSION_ID_UNSET;

    // =====================================================================================
    // #1 Match the TV's refresh rate to the stream
    // =====================================================================================

    void onFrameRateMeasured(float fps) {
        measuredFps = fps;
        if (info.getVisibility() == View.VISIBLE) updateInfoText();
        if (!Store.matchFrameRate(this) || Build.VERSION.SDK_INT < 23) return;
        try {
            Display display = getWindowManager().getDefaultDisplay();
            Display.Mode cur = display.getMode();
            Display.Mode[] supported = display.getSupportedModes();
            int[][] modes = new int[supported.length][];
            for (int i = 0; i < supported.length; i++) {
                Display.Mode m = supported[i];
                modes[i] = new int[]{m.getModeId(), m.getPhysicalWidth(), m.getPhysicalHeight(),
                        Math.round(m.getRefreshRate() * 1000)};
            }
            int pick = FrameRate.pickMode(fps, modes, cur.getPhysicalWidth(), cur.getPhysicalHeight(),
                    cur.getRefreshRate());
            if (pick <= 0 || pick == cur.getModeId()) return;
            if (originalModeId == -1) originalModeId = cur.getModeId();
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.preferredDisplayModeId = pick;
            getWindow().setAttributes(lp);
            AppLog.i("display", "frame rate " + fpsText(fps) + " fps: switching TV refresh rate");
            for (Display.Mode m : supported) {
                if (m.getModeId() == pick) {
                    Toast.makeText(this, String.format(Locale.US, "TV set to %.0fHz for smooth %s fps",
                            m.getRefreshRate(), fpsText(fps)), Toast.LENGTH_SHORT).show();
                }
            }
        } catch (Exception ignored) {
            // some boxes refuse mode changes; playback continues normally
        }
    }

    void restoreDisplayMode() {
        if (originalModeId == -1 || Build.VERSION.SDK_INT < 23) return;
        try {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.preferredDisplayModeId = 0; // back to the system default
            getWindow().setAttributes(lp);
        } catch (Exception ignored) {
        }
        originalModeId = -1;
    }

    static String fpsText(float fps) {
        return Math.abs(fps - Math.round(fps)) < 0.01f ? String.valueOf(Math.round(fps))
                : String.format(Locale.US, "%.2f", fps);
    }

    // =====================================================================================
    // #2 Device struggling (dropped frames) -> lower quality
    // =====================================================================================

    void onHeavyFrameDrops(long when) {
        if (player == null) return;
        dropEvents.add(when);
        while (!dropEvents.isEmpty() && when - dropEvents.get(0) > 60_000) dropEvents.remove(0);
        if (dropEvents.size() < 2) return;
        dropEvents.clear();
        Format f = player.getVideoFormat();
        int curH = f != null ? f.height : 0;
        int lower = 0;
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
            if (g.getType() != C.TRACK_TYPE_VIDEO) continue;
            for (int i = 0; i < g.length; i++) {
                int h = g.getTrackFormat(i).height;
                if (g.isTrackSupported(i) && h > 0 && h < curH && h > lower) lower = h;
            }
        }
        if (lower > 0) {
            AppLog.w("play", "device dropping frames at " + curH + "p: lowering to " + lower + "p");
            player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                    .setMaxVideoSize(Integer.MAX_VALUE, lower).build());
            Toast.makeText(this, "This device is struggling with " + curH + "p, switched to " + lower + "p",
                    Toast.LENGTH_LONG).show();
        } else if (!dropWarned) {
            dropWarned = true;
            Toast.makeText(this, "This channel is heavy for this device (dropping frames)."
                    + " Try another version from the menu.", Toast.LENGTH_LONG).show();
        }
    }

    // =====================================================================================
    // #4 Even out volume between channels
    // =====================================================================================

    void setupLeveller() {
        if (Build.VERSION.SDK_INT < 28 || !Store.levelVolume(this)) return;
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            audioSessionId = am.generateAudioSessionId();
            player.setAudioSessionId(audioSessionId);
            DynamicsProcessing.Config config = new DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2,
                    false, 0, false, 0, false, 0, true).build();
            leveller = new DynamicsProcessing(0, audioSessionId, config);
            // Lift quiet channels, then hold everything under a common ceiling
            leveller.setInputGainAllChannelsTo(6f);
            leveller.setLimiterAllChannelsTo(new DynamicsProcessing.Limiter(
                    true, true, 0, 5f, 250f, 8f, -14f, 4f));
            leveller.setEnabled(true);
        } catch (Exception e) {
            leveller = null; // not supported on this device: plain audio
        }
    }

    // =====================================================================================
    // #5/#6 Audio tracks
    // =====================================================================================

    static String audioLabel(Format f) {
        String lang = f.language != null && !f.language.isEmpty() && !"und".equals(f.language)
                ? new Locale(f.language).getDisplayLanguage(Locale.ENGLISH) : null;
        String name = f.label != null && !f.label.isEmpty() ? f.label : lang != null ? lang : "Audio";
        String mime = f.sampleMimeType == null ? "" : f.sampleMimeType;
        String codec = MimeTypes.AUDIO_AC3.equals(mime) ? "Dolby Digital"
                : MimeTypes.AUDIO_E_AC3.equals(mime) || MimeTypes.AUDIO_E_AC3_JOC.equals(mime) ? "Dolby Digital Plus"
                : MimeTypes.AUDIO_AC4.equals(mime) ? "Dolby AC-4"
                : MimeTypes.AUDIO_DTS.equals(mime) ? "DTS" : null;
        String ch = f.channelCount >= 6 ? "5.1" : f.channelCount == 2 ? "stereo" : f.channelCount == 1 ? "mono" : null;
        StringBuilder b = new StringBuilder(name);
        if (codec != null) b.append(" · ").append(codec);
        if (ch != null) b.append(" · ").append(ch);
        return b.toString();
    }

    void showAudioMenu() {
        if (player == null) return;
        final List<String> labels = new ArrayList<>();
        final List<Runnable> actions = new ArrayList<>();
        int checked = -1;
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
            if (g.getType() != C.TRACK_TYPE_AUDIO) continue;
            for (int i = 0; i < g.length; i++) {
                if (!g.isTrackSupported(i)) continue;
                final Format f = g.getTrackFormat(i);
                final TrackSelectionOverride choice = new TrackSelectionOverride(g.getMediaTrackGroup(), i);
                labels.add(audioLabel(f));
                if (g.isTrackSelected(i)) checked = labels.size() - 1;
                actions.add(() -> {
                    player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                            .setOverrideForType(choice).build());
                    if (f.language != null && !"und".equals(f.language)) {
                        Store.setAudioLanguage(this, f.language); // default for other channels
                        Store.rememberAudio(this, keyOf(originalOf(list.get(index))), f.language);
                    }
                });
            }
        }
        boolean level = Store.levelVolume(this);
        labels.add((level ? "✓ " : "") + "Even out volume between channels");
        actions.add(() -> {
            Store.setLevelVolume(this, !level);
            Toast.makeText(this, "Volume levelling " + (!level ? "on" : "off") + " (from next channel)",
                    Toast.LENGTH_SHORT).show();
        });
        boolean dolby = Store.dolbyPassthrough(this);
        labels.add((dolby ? "✓ " : "") + "Send Dolby to a soundbar / receiver");
        actions.add(() -> {
            Store.setDolbyPassthrough(this, !dolby);
            Toast.makeText(this, !dolby ? "Dolby goes to your soundbar or receiver untouched"
                    : "Dolby is turned into stereo for the TV", Toast.LENGTH_LONG).show();
            restartPlayerForAudio();
        });
        labels.add("About lip-sync & surround sound…");
        actions.add(this::showAudioHelp);

        new TvDialog(this)
                .setTitle(labels.size() > 2 ? "Audio" : "Audio (this channel has one track)")
                .setSingleChoiceItems(labels.toArray(new String[0]), checked, (d, which) -> {
                    d.dismiss();
                    actions.get(which).run();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    /** The sound output is chosen when the player is made: make it again and carry on. */
    void restartPlayerForAudio() {
        if (player == null) return;
        boolean hls = usingHls;
        releasePlayer();
        createPlayer();
        startChannel(hls);
    }

    void showAudioHelp() {
        new TvDialog(this)
                .setTitle("Lip-sync & surround")
                .setMessage("Lip-sync: abah2jer uses the delay that your Bluetooth speaker or headphones report to "
                        + "Android, so sound and picture normally line up by themselves. If they don't, the "
                        + "headset is reporting the wrong delay. Try reconnecting it, or the developer option "
                        + "'Disable Bluetooth A2DP hardware offload'.\n\n"
                        + "Surround: abah2jer plays the stereo track when a channel has one, and turns Dolby "
                        + "into stereo itself, so every TV has sound. With a soundbar or receiver that "
                        + "supports Dolby, turn on 'Send Dolby to a soundbar / receiver' in this menu and set "
                        + "the TV box's audio output to 'Auto' or 'Passthrough'.")
                .setPositiveButton("OK", null)
                .show();
    }

    // =====================================================================================
    // Captions
    // =====================================================================================

    void applyCaptionPreference() {
        if (player == null) return;
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !captionsOn || online.showing())
                .setPreferredTextLanguages("en", "ms")
                .setSelectUndeterminedTextLanguage(true)
                .build());
    }

    static String trackLabel(Format f) {
        String lang = f.language != null && !f.language.isEmpty() && !"und".equals(f.language)
                ? new Locale(f.language).getDisplayLanguage(Locale.ENGLISH) : null;
        String mime = (f.sampleMimeType + " " + f.codecs).toLowerCase(Locale.ROOT);
        boolean cc = mime.contains("608") || mime.contains("708");
        String base = f.label != null && !f.label.isEmpty() ? f.label
                : lang != null ? lang : cc ? "Closed captions" : "Subtitles";
        if (cc && !base.toLowerCase(Locale.ROOT).contains("caption")) base += " (CC)";
        return base;
    }

    String captionLine() {
        if (captionsOn && online.showing()) return "CC: " + online.label();
        String state = null;
        boolean any = false;
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
            if (g.getType() != C.TRACK_TYPE_TEXT) continue;
            for (int i = 0; i < g.length; i++) {
                if (!g.isTrackSupported(i)) continue;
                any = true;
                if (g.isTrackSelected(i)) state = trackLabel(g.getTrackFormat(i));
            }
        }
        if (!any) state = "none in this stream";
        else if (!captionsOn || state == null) state = "off";
        return "CC: " + state;
    }

    void showCaptionMenu() {
        if (player == null) return;
        final List<String> labels = new ArrayList<>();
        final List<Runnable> actions = new ArrayList<>();
        int checked = 0;
        labels.add("Off");
        actions.add(() -> setCaptions(false, null));
        labels.add("Auto (show captions when available)");
        actions.add(() -> setCaptions(true, null));
        if (captionsOn) checked = 1;
        boolean any = false;
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
            if (g.getType() != C.TRACK_TYPE_TEXT) continue;
            for (int i = 0; i < g.length; i++) {
                if (!g.isTrackSupported(i)) continue;
                any = true;
                final TrackSelectionOverride choice = new TrackSelectionOverride(g.getMediaTrackGroup(), i);
                labels.add(trackLabel(g.getTrackFormat(i)));
                actions.add(() -> setCaptions(true, choice));
                if (captionsOn && manualCaption && g.isTrackSelected(i)) checked = labels.size() - 1;
            }
        }
        if (online.showing()) {
            checked = labels.size();
            labels.add(online.label());
            actions.add(() -> { });
        } else if (!any) {
            labels.add(inTheatre() ? "(This version has none of its own)" : "(This channel has no captions)");
            actions.add(() -> { });
        }
        if (online.possible()) {
            labels.add("Online subtitles…");
            actions.add(online::showMenu);
        }
        if (online.showing()) {
            labels.add("Subtitle timing…");
            actions.add(online::showTiming);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            labels.add("📱 Use phone's Live Caption (any channel)…");
            actions.add(this::openLiveCaptionHelp);
        }
        new TvDialog(this)
                .setTitle("Captions")
                .setSingleChoiceItems(labels.toArray(new String[0]), checked, (d, which) -> {
                    d.dismiss();
                    actions.get(which).run();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    void setCaptions(boolean on, TrackSelectionOverride choice) {
        captionsOn = on;
        manualCaption = on && choice != null;
        Store.setCaptionsOn(this, on);
        if (on && choice == null) online.auto();
        else online.hide();
        applyCaptionPreference();
        if (on && choice != null && player != null) {
            player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                    .setOverrideForType(choice).build());
        }
        Toast.makeText(this, on ? "Captions on" : "Captions off", Toast.LENGTH_SHORT).show();
    }

    void openLiveCaptionHelp() {
        new TvDialog(this)
                .setTitle("Phone Live Caption")
                .setMessage("Android can caption any audio on this phone, including channels with no captions.\n\n"
                        + "Quick way: press a volume button, then tap the CC icon under the volume slider.\n\n"
                        + "Or: Settings → Accessibility → Live Caption.\n\n"
                        + "Available on many Android 10+ phones. Mostly English; not on most TV boxes.")
                .setPositiveButton("Open settings", (d, w) -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    } catch (Exception ignored) {
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    // ---------- quality picker ----------

    int effectiveMaxHeight() {
        return sessionMaxHeight >= 0 ? sessionMaxHeight : QualityCap.maxHeight(qualityCap);
    }

    String qualityLabel() {
        Format f = player != null ? player.getVideoFormat() : null;
        String now = f != null && f.height > 0 ? f.height + "p" : "…";
        return sessionMaxHeight < 0 ? QualityCap.NAMES[QualityCap.clamp(qualityCap)] + " · " + now
                : (sessionMaxHeight == Integer.MAX_VALUE ? "Auto · " + now : now);
    }

    /** Lists the qualities this stream really offers and switches to the chosen one. */
    void showQualityMenu() {
        if (player == null || list == null || list.isEmpty()) return;
        // NewPipe videos reload at the chosen height; engine videos switch like any adaptive stream
        final boolean ytVideo = ytNow != null && !ytNow.live && ytNow.engine == null;
        final List<Integer> hs = new ArrayList<>();
        if (ytVideo) {
            hs.addAll(ytNow.heights);
        } else {
            for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
                if (g.getType() != C.TRACK_TYPE_VIDEO) continue;
                for (int i = 0; i < g.length; i++) {
                    int h = g.getTrackFormat(i).height;
                    if (g.isTrackSupported(i) && h > 0 && !hs.contains(h)) hs.add(h);
                }
            }
            Collections.sort(hs, Collections.reverseOrder());
        }
        Format now = player.getVideoFormat();
        final int playing = now != null ? now.height : 0;
        if (hs.size() <= 1) {
            Toast.makeText(this, "This stream has only one quality" + (playing > 0 ? " (" + playing + "p)" : ""),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        String[] items = new String[hs.size() + 1];
        items[0] = "Auto (best your connection can take)" + (sessionMaxHeight == Integer.MAX_VALUE ? "  ✓" : "");
        for (int i = 0; i < hs.size(); i++) {
            int h = hs.get(i);
            items[i + 1] = h + "p" + (h >= 2160 ? " (4K)" : h >= 1080 ? " (Full HD)" : h >= 720 ? " (HD)" : "")
                    + (h == playing ? "  ● playing" : "");
        }
        new TvDialog(this)
                .setTitle("Quality")
                .setItems(items, (d, which) -> {
                    int target = which == 0 ? Integer.MAX_VALUE : hs.get(which - 1);
                    sessionMaxHeight = target;
                    AppLog.i("play", "quality chosen: " + (which == 0 ? "Auto" : target + "p"));
                    if (ytVideo) {
                        // a YouTube video is one fixed stream: load it again at the new quality, same spot
                        pendingSeekMs = Math.max(0, player.getCurrentPosition());
                        playNow(index);
                    } else {
                        applyVideoQuality(target);
                    }
                    Toast.makeText(this, "Quality: " + (which == 0 ? "Auto" : target + "p"), Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Adaptive streams (HLS/DASH, YouTube live): pick that height right away, or let it adapt (Auto). */
    void applyVideoQuality(int height) {
        androidx.media3.common.TrackSelectionParameters.Builder b = player.getTrackSelectionParameters().buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                .setMaxVideoSize(Integer.MAX_VALUE, height);
        if (height != Integer.MAX_VALUE) {
            outer:
            for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
                if (g.getType() != C.TRACK_TYPE_VIDEO) continue;
                for (int i = 0; i < g.length; i++) {
                    if (g.isTrackSupported(i) && g.getTrackFormat(i).height == height) {
                        b.setOverrideForType(new TrackSelectionOverride(g.getMediaTrackGroup(), i));
                        break outer;
                    }
                }
            }
        }
        player.setTrackSelectionParameters(b.build());
    }

    void cycleResize() {
        resizeIdx = (resizeIdx + 1) % RESIZE_MODES.length;
        playerView.setResizeMode(RESIZE_MODES[resizeIdx]);
        Store.rememberResize(this, keyOf(originalOf(list.get(index))), resizeIdx);
        Toast.makeText(this, RESIZE_NAMES[resizeIdx] + (inTheatre() ? " (remembered for this title)" : " (remembered for this channel)"), Toast.LENGTH_SHORT).show();
    }
}
