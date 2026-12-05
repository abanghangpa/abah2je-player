package com.zaa.player;

import android.annotation.SuppressLint;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.AbsListView;
import android.widget.AdapterView;

/**
 * Swipe a list row left or right to act on it (delete). The row follows the finger; past about a
 * third of the width it slides off and the action runs, otherwise it springs back. Up/down
 * scrolling, taps and long-presses work as before.
 */
final class SwipeRows implements View.OnTouchListener {
    interface Allowed { boolean allowed(int position); }
    interface OnSwiped { void swiped(int position); }

    private final AbsListView list;
    private final Allowed allowed;
    private final OnSwiped onSwiped;
    private final int slop;
    private float downX, downY;
    private int pos = AdapterView.INVALID_POSITION;
    private View row;
    private boolean swiping;

    private SwipeRows(AbsListView list, Allowed allowed, OnSwiped onSwiped) {
        this.list = list;
        this.allowed = allowed;
        this.onSwiped = onSwiped;
        this.slop = ViewConfiguration.get(list.getContext()).getScaledTouchSlop();
    }

    @SuppressLint("ClickableViewAccessibility")
    static void attach(AbsListView list, Allowed allowed, OnSwiped onSwiped) {
        list.setOnTouchListener(new SwipeRows(list, allowed, onSwiped));
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouch(View v, MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = e.getX();
                downY = e.getY();
                swiping = false;
                pos = list.pointToPosition((int) downX, (int) downY);
                row = pos != AdapterView.INVALID_POSITION && allowed.allowed(pos)
                        ? list.getChildAt(pos - list.getFirstVisiblePosition()) : null;
                return false;
            case MotionEvent.ACTION_MOVE: {
                if (row == null) return false;
                float dx = e.getX() - downX, dy = e.getY() - downY;
                if (!swiping && Math.abs(dx) > slop * 2 && Math.abs(dx) > Math.abs(dy) * 2) {
                    swiping = true;
                    list.requestDisallowInterceptTouchEvent(true);
                    MotionEvent cancel = MotionEvent.obtain(e);
                    cancel.setAction(MotionEvent.ACTION_CANCEL);
                    list.onTouchEvent(cancel); // no tap, long-press or scroll from this touch
                    cancel.recycle();
                }
                if (!swiping) return false;
                row.setTranslationX(dx);
                row.setAlpha(Math.max(0.25f, 1f - Math.abs(dx) / Math.max(1, list.getWidth())));
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (!swiping || row == null) return false;
                swiping = false;
                final View r = row;
                final int p = pos;
                row = null;
                float dx = e.getX() - downX;
                int w = Math.max(1, list.getWidth());
                if (e.getActionMasked() == MotionEvent.ACTION_UP && Math.abs(dx) > w * 0.33f) {
                    r.animate().translationX(Math.signum(dx) * w).alpha(0f).setDuration(140)
                            .withEndAction(() -> {
                                r.setTranslationX(0);
                                r.setAlpha(1f); // rows are reused; the list redraws if it's deleted
                                onSwiped.swiped(p);
                            }).start();
                } else {
                    r.animate().translationX(0).alpha(1f).setDuration(140).start();
                }
                return true;
            }
            default:
                return false;
        }
    }
}
