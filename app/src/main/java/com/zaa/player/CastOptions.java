package com.zaa.player;

import android.content.Context;

import com.google.android.gms.cast.CastMediaControlIntent;
import com.google.android.gms.cast.framework.CastOptions.Builder;
import com.google.android.gms.cast.framework.OptionsProvider;
import com.google.android.gms.cast.framework.SessionProvider;
import com.google.android.gms.cast.framework.media.CastMediaOptions;

import java.util.List;

/** Google Cast setup: the standard media receiver, and no Cast notification (abah2jer shows its own). */
public class CastOptions implements OptionsProvider {
    @Override
    public com.google.android.gms.cast.framework.CastOptions getCastOptions(Context context) {
        return new Builder()
                .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
                .setCastMediaOptions(new CastMediaOptions.Builder()
                        .setNotificationOptions(null)
                        .setMediaSessionEnabled(false)
                        .build())
                .setStopReceiverApplicationWhenEndingSession(true)
                .build();
    }

    @Override
    public List<SessionProvider> getAdditionalSessionProviders(Context context) {
        return null;
    }
}
