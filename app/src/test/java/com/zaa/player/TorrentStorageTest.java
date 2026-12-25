package com.zaa.player;

import static org.junit.Assert.assertEquals;

import java.io.BufferedReader;
import java.io.File;
import java.io.StringReader;
import java.util.Collections;
import org.junit.Test;

public class TorrentStorageTest {
    private static final String MOUNTS = "/dev/block/dm-5 /data f2fs rw 0 0\n"
            + "/dev/block/dm-9 /mnt/expand/57f8f4bc-abf4-655f-bf67-946fc0f9f25b ext4 rw 0 0\n"
            + "/dev/block/dm-9 /mnt/expand/57f8f4bc-abf4-655f-bf67-946fc0f9f25b ext4 rw 0 0\n"
            + "/dev/fuse /storage/emulated fuse rw 0 0\n";

    @Test
    public void findsAddedStorageTheAppIsNotOn() throws Exception {
        String at = "/mnt/expand/57f8f4bc-abf4-655f-bf67-946fc0f9f25b";
        assertEquals(Collections.singletonList(new File(at)),
                TorrentStorage.addedIn(new BufferedReader(new StringReader(MOUNTS)), "/data/user/0/app"));
        assertEquals(Collections.emptyList(),
                TorrentStorage.addedIn(new BufferedReader(new StringReader(MOUNTS)), at + "/user/0/app"));
    }
}
