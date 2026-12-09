package com.zaa.player;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class UpdaterNotesTest {
    @Test
    public void stripsLinksNamesAndChangelog() {
        String body = "## What's Changed\n"
                + "* List picker: usable with a TV remote by @someone in https://github.com/o/r/pull/48\n"
                + "* Web player relay (from #46, without app DNS) by @someone in https://github.com/o/r/pull/50\n"
                + "* Use https://abc.example.workers.dev for #12 by @x in https://github.com/o/r/pull/51\n"
                + "\n## New Contributors\n"
                + "* @bob made their first contribution in https://github.com/o/r/pull/3\n"
                + "\n\n**Full Changelog**: https://github.com/o/r/compare/v1...v2";
        assertEquals("- List picker: usable with a TV remote\n"
                + "- Web player relay\n"
                + "- Use for", Updater.cleanNotes(body));
    }

    @Test
    public void keepsPlainNotes() {
        assertEquals("- One\n- Two", Updater.cleanNotes("- One\n- Two\n"));
        assertEquals("Faster start, see", Updater.cleanNotes("Faster start, see https://example.com"));
    }
}
