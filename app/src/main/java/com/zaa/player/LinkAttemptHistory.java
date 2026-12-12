package com.zaa.player;

import java.util.Set;

/** Keeps a manual link change inside the current event's automatic failover round. */
final class LinkAttemptHistory {
    private LinkAttemptHistory() {}

    /**
     * The current link may have played the wrong event, and the selected link is now
     * the active attempt. Both must stay in the tried set when playback is reset.
     */
    static void preserveManualSelection(Set<String> tried, String currentKey, String selectedKey) {
        if (currentKey != null && !currentKey.isEmpty()) tried.add(currentKey);
        if (selectedKey != null && !selectedKey.isEmpty()) tried.add(selectedKey);
    }
}
