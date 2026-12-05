package com.zaa.player;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.view.View;
import android.widget.ImageView;

/**
 * A channel logo that hides its letter tile once a picture is showing, and shows it again when there
 * is none (no logo, still loading, or a broken link). So every row has the same dark square: a real
 * logo where there is one, the channel's letter where there isn't.
 */
public class LogoView extends ImageView {
    private View fallback;

    public LogoView(Context c) {
        super(c);
    }

    public LogoView(Context c, AttributeSet a) {
        super(c, a);
    }

    public void setFallback(View v) {
        fallback = v;
        syncFallback();
    }

    @Override
    public void setImageDrawable(Drawable d) {
        super.setImageDrawable(d);
        syncFallback();
    }

    private void syncFallback() {
        if (fallback != null) fallback.setVisibility(getDrawable() == null ? View.VISIBLE : View.INVISIBLE);
    }
}
