package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.Test;

public class ChannelSortTest {

    private static Channel ch(String name, String group) {
        return new Channel(name, "http://example.com/" + name, group, null, null, null);
    }

    // ── sortKey ──

    @Test
    public void sortKeyLowercasesAndStripsLeadingSymbols() {
        assertEquals("ecran", ChannelSort.sortKey("Écran"));
        assertEquals("abc", ChannelSort.sortKey("ABC"));
        assertEquals("wow", ChannelSort.sortKey("!!!Wow"));
        assertEquals("", ChannelSort.sortKey(null));
        assertEquals("", ChannelSort.sortKey("###"));
    }

    @Test
    public void sortKeyKeepsInnerPunctuation() {
        assertEquals("24/7 news", ChannelSort.sortKey("24/7 News"));
    }

    // ── section ──

    @Test
    public void sectionLetters() {
        assertEquals("A", ChannelSort.section("abc"));
        assertEquals("Z", ChannelSort.section("zebra"));
    }

    @Test
    public void sectionHashForNumbersSymbolsAndEmpty() {
        assertEquals("#", ChannelSort.section(""));
        assertEquals("#", ChannelSort.section("24/7"));
        assertEquals("#", ChannelSort.section("-lead"));
    }

    // ── sortAz ──

    @Test
    public void sortAzPutsNumbersAfterLetters() {
        Map<Channel, String> keys = ChannelSort.newKeyCache();
        List<Channel> sorted = ChannelSort.sortAz(
                Arrays.asList(ch("24/7 News", "News"), ch("Zulu", "G"), ch("Alpha", "G")),
                keys);
        assertEquals("Alpha", sorted.get(0).name);
        assertEquals("Zulu", sorted.get(1).name);
        assertEquals("24/7 News", sorted.get(2).name); // "#" section goes last
    }

    @Test
    public void sortAzTieBreaksByNameWhenKeysEqual() {
        Map<Channel, String> keys = ChannelSort.newKeyCache();
        List<Channel> sorted = ChannelSort.sortAz(
                Arrays.asList(ch("abc", "G"), ch("ABC", "G")),
                keys);
        // both sort to key "abc" -> falls back to name order ('A' < 'a')
        assertEquals("ABC", sorted.get(0).name);
        assertEquals("abc", sorted.get(1).name);
    }

    @Test
    public void sortAzDoesNotMutateInput() {
        Map<Channel, String> keys = ChannelSort.newKeyCache();
        List<Channel> in = new ArrayList<>(Arrays.asList(ch("B", "G"), ch("A", "G")));
        ChannelSort.sortAz(in, keys);
        assertEquals("B", in.get(0).name);
    }

    // ── queryWords / matches ──

    @Test
    public void queryWordsSplitsOnSortKey() {
        assertEquals(Arrays.asList("sport", "hd"), Arrays.asList(ChannelSort.queryWords("Sport HD")));
    }

    @Test
    public void matchesRequiresEveryWordInNameOrGroup() {
        Map<Channel, String> keys = ChannelSort.newKeyCache();
        Channel c = ch("Sky Sports HD", "UK Football");
        assertTrue(ChannelSort.matches(c, new String[]{"sport", "hd"}, keys));
        assertTrue(ChannelSort.matches(c, new String[]{"sky", "football"}, keys)); // group counts
        assertFalse(ChannelSort.matches(c, new String[]{"sport", "bbc"}, keys));
        assertTrue(ChannelSort.matches(c, new String[]{"", "sky"}, keys)); // empty words ignored
    }

    // ── buildSections ──

    @Test
    public void buildSectionsRecordsLetterAndFirstIndex() {
        Map<Channel, String> keys = ChannelSort.newKeyCache();
        List<Channel> sorted = ChannelSort.sortAz(
                Arrays.asList(ch("24/7 News", "G"), ch("Alpha", "G"), ch("Beta", "G")),
                keys);
        List<String> letters = new ArrayList<>();
        List<Integer> starts = new ArrayList<>();
        ChannelSort.buildSections(sorted, keys, letters, starts);
        assertEquals(Arrays.asList("A", "B", "#"), letters);
        assertEquals(Arrays.asList(0, 1, 2), starts);
    }

    @Test
    public void buildSectionsClearsPreviousContents() {
        Map<Channel, String> keys = ChannelSort.newKeyCache();
        List<String> letters = new ArrayList<>(Arrays.asList("X"));
        List<Integer> starts = new ArrayList<>(Arrays.asList(9));
        ChannelSort.buildSections(new ArrayList<>(), keys, letters, starts);
        assertTrue(letters.isEmpty());
        assertTrue(starts.isEmpty());
    }
}
