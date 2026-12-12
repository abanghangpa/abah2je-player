package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import org.junit.Test;

public class LinkAttemptHistoryTest {

    @Test
    public void manualSelectionKeepsEarlierFailuresAndMarksLeavingAndSelectedLinks() {
        Set<String> tried = new HashSet<>(Arrays.asList("link-1", "link-2", "link-3"));

        LinkAttemptHistory.preserveManualSelection(tried, "link-4", "link-5");

        assertEquals(5, tried.size());
        for (int i = 1; i <= 5; i++) assertTrue(tried.contains("link-" + i));
    }

    @Test
    public void manuallyReSelectingAnAlreadyTriedLinkDoesNotDuplicateIt() {
        Set<String> tried = new HashSet<>(Arrays.asList("link-1", "link-2", "link-3"));

        LinkAttemptHistory.preserveManualSelection(tried, "link-4", "link-2");

        assertEquals(4, tried.size());
        assertTrue(tried.contains("link-2"));
        assertTrue(tried.contains("link-4"));
    }
}
