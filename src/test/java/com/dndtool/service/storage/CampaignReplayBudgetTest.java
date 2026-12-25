package com.dndtool.service.storage;

import org.junit.jupiter.api.Test;

import static com.dndtool.service.storage.CampaignReplayBudget.*;
import static org.junit.jupiter.api.Assertions.*;

class CampaignReplayBudgetTest {
    @Test void ordinaryHistoryIsBoundedByTheRootCountAndWorkingVolume() {
        var cost = EMPTY;
        for (int i = 0; i < CampaignVolumes.MAX_ROOTS; i++) cost = cost.append(4096, 16384);
        assertEquals(409_600_000, cost.inputBytes());
        assertEquals(1_638_400_000, cost.eventBytes());
        assertEquals(0, cost.extraInput());
        assertEquals(0, cost.extraEvents());
        requireWindow(64L << 20);
        var exceeded = assertThrows(StorageException.class, () -> requireWindow((64L << 20) + 1));
        assertEquals("REPLAY_CAPACITY", exceeded.code());
        assertEquals(new CampaignLimit.Excess(CampaignLimit.ACTIVE_BYTES, (64L << 20) + 1, 64L << 20), exceeded.excess());
    }

    @Test void spareBytesAreNeitherTransferredBetweenRootsNorSharedAcrossMeasures() {
        var small = EMPTY.append(1, 0);
        var large = small.append(4096 + 11, 16384 + 23).append(2, 0);
        assertEquals(11, large.extraInput());
        assertEquals(23, large.extraEvents());
        assertEquals(0, small.extraInput());
        assertEquals(0, small.extraEvents());
        // Charge several large roots over multiple working windows, keeping a fork at the limit.
        var accumulated = EMPTY;
        for (int i = 0; i < 64; i++) accumulated = accumulated.append(4096 + (1 << 20), 16384 + (4 << 20));
        var limit = accumulated;
        assertEquals(64L << 20, limit.extraInput());
        assertEquals(256L << 20, limit.extraEvents());
        var input = assertThrows(StorageException.class, () -> limit.append(4097, 0));
        var events = assertThrows(StorageException.class, () -> limit.append(1, 16385));
        assertEquals("REPLAY_CAPACITY", input.code());
        assertEquals("REPLAY_CAPACITY", events.code());
        assertEquals(new CampaignLimit.Excess(CampaignLimit.EXTRA_INPUT_BYTES, (64L << 20) + 1, 64L << 20), input.excess());
        assertEquals(new CampaignLimit.Excess(CampaignLimit.EXTRA_EVENT_BYTES, (256L << 20) + 1, 256L << 20), events.excess());
        assertEquals(limit.extraEvents(), limit.append(4096, 16384).extraEvents());
    }
}
