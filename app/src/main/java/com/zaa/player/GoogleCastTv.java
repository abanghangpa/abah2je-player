package com.zaa.player;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import androidx.mediarouter.media.MediaRouteSelector;
import androidx.mediarouter.media.MediaRouter;

import com.google.android.gms.cast.CastMediaControlIntent;
import com.google.android.gms.cast.MediaInfo;
import com.google.android.gms.cast.MediaLoadRequestData;
import com.google.android.gms.cast.MediaMetadata;
import com.google.android.gms.cast.framework.CastContext;
import com.google.android.gms.cast.framework.CastSession;
import com.google.android.gms.cast.framework.SessionManager;
import com.google.android.gms.cast.framework.SessionManagerListener;
import com.google.android.gms.cast.framework.media.RemoteMediaClient;
import com.google.android.gms.common.ConnectionResult;
import com.google.android.gms.common.GoogleApiAvailability;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Chromecast, Google TV and TVs with Chromecast built in, through Google's Cast library and its
 * standard media receiver. Needs Android 6+ and Google Play services on the phone; elsewhere the
 * TV list just shows DLNA TVs. Cast calls happen on the main thread; play/pause/stop wait for
 * them so CastController can treat every kind of TV the same way.
 */
final class GoogleCastTv implements CastController.TvTarget {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private final Context app;
    private final MediaRouter.RouteInfo route;

    private GoogleCastTv(Context app, MediaRouter.RouteInfo route) {
        this.app = app;
        this.route = route;
    }

    /** Is Google Cast usable on this phone? (Main thread.) */
    static boolean available(Context c) {
        if (Build.VERSION.SDK_INT < 23) return false;
        try {
            if (GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(c) != ConnectionResult.SUCCESS) return false;
            return context(c) != null;
        } catch (Throwable e) {
            return false;
        }
    }

    @SuppressWarnings("deprecation") // the synchronous getter is fine on the main thread
    private static CastContext context(Context c) {
        try {
            return CastContext.getSharedInstance(c.getApplicationContext());
        } catch (Throwable e) {
            AppLog.w("cast", "Google Cast unavailable: " + e.getClass().getSimpleName());
            return null;
        }
    }

    private static MediaRouteSelector selector() {
        return new MediaRouteSelector.Builder()
                .addControlCategory(CastMediaControlIntent.categoryForCast(
                        CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID))
                .build();
    }

    /** Lists Cast devices as they're found (main thread) until the returned Runnable is run. */
    static Runnable discover(Context c, CastController.Found found) {
        if (!available(c)) return () -> {};
        final Context app = c.getApplicationContext();
        final MediaRouter router = MediaRouter.getInstance(app);
        final MediaRouteSelector sel = selector();
        final RouteWatch cb = new RouteWatch(app, sel, found);
        router.addCallback(sel, cb, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN);
        for (MediaRouter.RouteInfo r : router.getRoutes()) cb.consider(r);
        return () -> router.removeCallback(cb);
    }

    /** Reports each Cast device once. */
    private static final class RouteWatch extends MediaRouter.Callback {
        private final Context app;
        private final MediaRouteSelector sel;
        private final CastController.Found found;
        private final java.util.Set<String> seen = new java.util.HashSet<>();

        RouteWatch(Context app, MediaRouteSelector sel, CastController.Found found) {
            this.app = app;
            this.sel = sel;
            this.found = found;
        }

        void consider(MediaRouter.RouteInfo r) {
            if (r.isDefault() || !r.isEnabled() || !r.matchesSelector(sel)) return;
            if (seen.add(r.getId())) found.found(new GoogleCastTv(app, r));
        }

        @Override
        public void onRouteAdded(MediaRouter router, MediaRouter.RouteInfo r) {
            consider(r);
        }

        @Override
        public void onRouteChanged(MediaRouter router, MediaRouter.RouteInfo r) {
            consider(r);
        }
    }

    @Override
    public String name() {
        return route.getName();
    }

    @Override
    public String kind() {
        return "Chromecast / Google TV";
    }

    @Override
    public String id() {
        return route.getId();
    }

    /** Runs on the main thread and waits (up to 25 s) for the result. */
    private interface MainJob {
        void run(CountDownLatch done, AtomicReference<String> error);
    }

    private void onMain(MainJob job) throws IOException {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> error = new AtomicReference<>();
        MAIN.post(() -> {
            try {
                job.run(done, error);
            } catch (Throwable t) {
                error.set(t.getClass().getSimpleName() + ": " + t.getMessage());
                done.countDown();
            }
        });
        try {
            if (!done.await(25, TimeUnit.SECONDS)) throw new IOException(name() + " didn't answer");
        } catch (InterruptedException e) {
            throw new IOException("interrupted");
        }
        if (error.get() != null) throw new IOException(error.get());
    }

    private RemoteMediaClient client() {
        CastContext cc = context(app);
        CastSession s = cc == null ? null : cc.getSessionManager().getCurrentCastSession();
        return s != null && s.isConnected() ? s.getRemoteMediaClient() : null;
    }

    @Override
    public void play(CastController.CastMedia m) throws IOException {
        onMain((done, error) -> {
            CastContext cc = context(app);
            if (cc == null) {
                error.set("Google Cast isn't available on this phone");
                done.countDown();
                return;
            }
            final SessionManager sm = cc.getSessionManager();
            final Runnable load = () -> {
                RemoteMediaClient rmc = client();
                if (rmc == null) {
                    error.set("not connected to " + name());
                    done.countDown();
                    return;
                }
                MediaMetadata meta = new MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE);
                meta.putString(MediaMetadata.KEY_TITLE, m.title);
                MediaInfo info = new MediaInfo.Builder(m.url)
                        .setStreamType(m.live ? MediaInfo.STREAM_TYPE_LIVE : MediaInfo.STREAM_TYPE_BUFFERED)
                        .setContentType(m.mime)
                        .setMetadata(meta)
                        .build();
                rmc.load(new MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).build())
                        .setResultCallback(result -> {
                            if (!result.getStatus().isSuccess()) {
                                error.set(name() + " couldn't play it (" + result.getStatus().getStatusCode() + ")");
                            }
                            done.countDown();
                        });
            };
            CastSession current = sm.getCurrentCastSession();
            if (current != null && current.isConnected() && route.isSelected()) {
                load.run();
                return;
            }
            sm.addSessionManagerListener(new SessionManagerListener<CastSession>() {
                private void finish() {
                    sm.removeSessionManagerListener(this, CastSession.class);
                }

                @Override
                public void onSessionStarted(CastSession s, String id) {
                    finish();
                    load.run();
                }

                @Override
                public void onSessionResumed(CastSession s, boolean wasSuspended) {
                    finish();
                    load.run();
                }

                @Override
                public void onSessionStartFailed(CastSession s, int err) {
                    finish();
                    error.set("couldn't connect to " + name() + " (" + err + ")");
                    done.countDown();
                }

                @Override public void onSessionStarting(CastSession s) {}
                @Override public void onSessionEnding(CastSession s) {}
                @Override public void onSessionEnded(CastSession s, int err) {}
                @Override public void onSessionResuming(CastSession s, String id) {}
                @Override public void onSessionResumeFailed(CastSession s, int err) {}
                @Override public void onSessionSuspended(CastSession s, int reason) {}
            }, CastSession.class);
            MediaRouter.getInstance(app).selectRoute(route);
        });
    }

    @Override
    public void pause() throws IOException {
        onMain((done, error) -> {
            RemoteMediaClient c = client();
            if (c != null) c.pause();
            done.countDown();
        });
    }

    @Override
    public void resume() throws IOException {
        onMain((done, error) -> {
            RemoteMediaClient c = client();
            if (c != null) c.play();
            done.countDown();
        });
    }

    @Override
    public void stop() throws IOException {
        onMain((done, error) -> {
            CastContext cc = context(app);
            if (cc != null) cc.getSessionManager().endCurrentSession(true);
            done.countDown();
        });
    }

    @Override
    public void seek(long ms) throws IOException {
        onMain((done, error) -> {
            RemoteMediaClient c = client();
            if (c != null) {
                c.seek(new com.google.android.gms.cast.MediaSeekOptions.Builder().setPosition(ms).build());
            }
            done.countDown();
        });
    }

    @Override
    public long[] position() throws IOException {
        final long[][] out = new long[1][];
        onMain((done, error) -> {
            RemoteMediaClient c = client();
            if (c != null) {
                long dur = c.getStreamDuration();
                out[0] = new long[]{c.getApproximateStreamPosition(), c.isLiveStream() || dur <= 0 ? -1 : dur};
            }
            done.countDown();
        });
        return out[0];
    }

    @Override
    public String state() {
        return null; // the TV shows it; not needed here
    }
}
