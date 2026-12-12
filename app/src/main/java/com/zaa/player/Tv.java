package com.zaa.player;

import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Configuration;

/**
 * Is this a TV? Android TV declares "leanback", but many cheap TV boxes run plain Android and
 * don't, so a box in TV mode, or one without a touchscreen, counts as a TV too: it's driven by a remote.
 */
final class Tv {
    private static Boolean cached;

    private Tv() {}

    static boolean is(Context ctx) {
        if (cached != null) return cached;
        PackageManager pm = ctx.getPackageManager();
        boolean tv = pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK);
        if (!tv) {
            android.app.UiModeManager ui = (android.app.UiModeManager) ctx.getSystemService(Context.UI_MODE_SERVICE);
            tv = ui != null && ui.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION;
        }
        if (!tv) tv = !pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN);
        cached = tv;
        return tv;
    }
}
