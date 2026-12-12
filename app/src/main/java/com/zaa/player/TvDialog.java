package com.zaa.player;

import android.app.AlertDialog;
import android.content.Context;
import android.widget.ListView;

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
}
