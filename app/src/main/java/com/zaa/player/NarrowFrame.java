package com.zaa.player;

import android.content.Context;
import android.widget.FrameLayout;

/** Keeps what's in it no wider than a limit, in the middle, from the first time it's drawn. */
final class NarrowFrame extends FrameLayout {
    private final int max;

    NarrowFrame(Context c, int max) {
        super(c);
        this.max = max;
    }

    @Override
    protected void onMeasure(int width, int height) {
        int side = Math.max(0, (MeasureSpec.getSize(width) - max) / 2);
        if (side != getPaddingLeft()) setPadding(side, 0, side, 0);
        super.onMeasure(width, height);
    }
}
