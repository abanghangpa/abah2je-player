package com.zaa.player;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.view.KeyEvent;
import android.view.View;
import android.widget.ListView;
import android.widget.ScrollView;

/**
 * An {@link AlertDialog.Builder} whose list menus show a clear highlight on a TV. The dialog theme's
 * own selector is nearly invisible at TV distance, so the remote's position in a menu was hard to see.
 * Use it exactly like AlertDialog.Builder.
 */
class TvDialog extends AlertDialog.Builder {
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
        }
        return d;
    }

    /** Long text: ▲/▼ scroll it, ◀/▶ go to the buttons without scrolling all the way down first, and ▲ comes back. */
    static void scrollWithArrows(ScrollView text, AlertDialog box) {
        text.setFocusable(true);
        text.setOnKeyListener((v, key, event) -> {
            if (key != KeyEvent.KEYCODE_DPAD_LEFT && key != KeyEvent.KEYCODE_DPAD_RIGHT) return false; // it scrolls by itself
            View button = box.getButton(DialogInterface.BUTTON_POSITIVE);
            return event.getAction() == KeyEvent.ACTION_DOWN && button != null && button.requestFocus();
        });
        text.requestFocus();
    }
}
