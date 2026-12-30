package com.zaa.player;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;

/**
 * The last few presses of the remote's arrows, OK and Back, and where the highlight was at each one: enough to
 * tell that the remote does nothing. Pure Java so the rules can be unit-tested. Never what's typed or watched.
 */
final class RemoteTrail {

    /** This many arrow presses in a row, to three sides or more, with the highlight still in the same place. */
    static final int STUCK_AFTER = 6;
    private static final int KEEP = 12;
    private static final String ARROWS = "UDLR";

    private final ArrayDeque<String> last = new ArrayDeque<>();
    private final Set<Character> tried = new HashSet<>();
    private String place;
    private int still;
    private int total;

    /**
     * @param key   U, D, L, R (arrows), O (OK) or B (Back)
     * @param where what was highlighted when it was pressed
     * @return the remote seems stuck: it's pressed again and again and the highlight doesn't move. One side alone
     *         doesn't count, because that's what the end of a list looks like.
     */
    boolean pressed(char key, String where) {
        total++;
        if (last.size() == KEEP) last.removeFirst();
        last.addLast(key + " " + where);
        if (ARROWS.indexOf(key) < 0 || !where.equals(place)) {
            still = 0;
            tried.clear();
        }
        place = where;
        if (ARROWS.indexOf(key) < 0) return false;
        still++;
        tried.add(key);
        return still >= STUCK_AFTER && tried.size() >= 3;
    }

    int total() {
        return total;
    }

    @Override
    public String toString() {
        return last.isEmpty() ? "no presses" : String.join(", ", last);
    }
}
