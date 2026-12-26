package com.zaa.player;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.view.KeyEvent;
import android.widget.Button;
import android.widget.ListView;
import android.widget.ScrollView;

/**
 * An {@link AlertDialog.Builder} whose list menus and buttons show a clear highlight on a TV. The dialog theme's
 * own selector is nearly invisible at TV distance, so the remote's position in a menu was hard to see.
 * Use it exactly like AlertDialog.Builder.
 */
class TvDialog extends AlertDialog.Builder {
    private static final int[] BUTTONS = {DialogInterface.BUTTON_POSITIVE, DialogInterface.BUTTON_NEGATIVE,
            DialogInterface.BUTTON_NEUTRAL};
    private final Context ctx;

    TvDialog(Context ctx) {
        super(ctx);
        this.ctx = ctx;
    }

    @Override
    public AlertDialog create() {
        AlertDialog d = super.create();
        if (Tv.is(ctx)) {
            d.create(); // builds the dialog's views now, so its list can be reached before it's shown
            ListView lv = d.getListView();
            if (lv != null) lv.setSelector(R.drawable.list_selector);
            for (int which : BUTTONS) {
                Button b = d.getButton(which);
                if (b == null) continue;
                int l = b.getPaddingLeft(), t = b.getPaddingTop(), r = b.getPaddingRight(), m = b.getPaddingBottom();
                b.setBackgroundResource(R.drawable.dialog_button_bg);
                b.setPadding(l, t, r, m);
                b.setTextColor(0xFFFFFFFF);
            }
        }
        return d;
    }

    /** Long text: ▲/▼ always scroll it and ◀/▶ always go from button to button, so neither has to be found first. */
    static void scrollWithArrows(ScrollView text, AlertDialog box) {
        text.setFocusable(false);
        for (int which : BUTTONS) {
            Button b = box.getButton(which);
            if (b == null) continue;
            b.setOnKeyListener((v, key, event) -> {
                if (key != KeyEvent.KEYCODE_DPAD_UP && key != KeyEvent.KEYCODE_DPAD_DOWN) return false;
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    text.smoothScrollBy(0, (key == KeyEvent.KEYCODE_DPAD_UP ? -1 : 1) * text.getHeight() / 2);
                }
                return true;
            });
        }
        Button first = box.getButton(DialogInterface.BUTTON_NEUTRAL);
        if (first == null) first = box.getButton(DialogInterface.BUTTON_POSITIVE);
        if (first != null) first.requestFocus();
    }
}
