package com.zaa.player;

import android.app.AlertDialog;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;

/** Small helpers for typing with a TV remote's on-screen keyboard. */
final class Keys {
    private Keys() {}

    /**
     * The keyboard's Done key (or Enter) presses the dialog's main button, so a PIN or code typed on
     * a TV doesn't also need the remote to find "OK" under the keyboard. Call after the dialog is shown.
     */
    static void submitOnDone(final EditText box, final AlertDialog dlg) {
        // no setSingleLine() here: it would undo a PIN box's dots (set single-line before the input type)
        box.setImeOptions(EditorInfo.IME_ACTION_DONE);
        box.setOnEditorActionListener((v, actionId, ev) -> {
            boolean done = actionId == EditorInfo.IME_ACTION_DONE
                    || (ev != null && ev.getKeyCode() == KeyEvent.KEYCODE_ENTER && ev.getAction() == KeyEvent.ACTION_DOWN);
            if (!done) return false;
            Button ok = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
            if (ok != null && ok.isEnabled()) ok.performClick();
            return true;
        });
    }
}
