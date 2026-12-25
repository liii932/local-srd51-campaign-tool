package com.dndtool.service.storage;

/**
 * Work across whole roots, independent of compression, volume cuts or a chosen replay prefix.
 * The root limit already bounds ordinary commands. Only the part of a large command above
 * its own allowance spends the shared reserves. Short commands cannot subsidize later ones.
 */
record CampaignReplayBudget(long inputBytes, long eventBytes, long extraInput, long extraEvents) {
    static final CampaignReplayBudget EMPTY = new CampaignReplayBudget(0, 0, 0, 0);

    // A normal volume fits 256 roots in 1 MiB. Allow for the scene and all its character
    // children together at the same 4:1 ratio as the separate reserves.
    static final long INPUT_PER_ROOT = CampaignVolumes.TARGET_BYTES / CampaignVolumes.ROOTS;
    static final long EVENTS_PER_ROOT = 4 * INPUT_PER_ROOT;
    static final long MAX_EXTRA_INPUT = 64L << 20;
    static final long MAX_EXTRA_EVENTS = 256L << 20;
    static final long MAX_WINDOW = 64L << 20;

    CampaignReplayBudget append(long input, long events) {
        if (input < 1 || events < 0) throw new IllegalArgumentException("Invalid replay measurement");
        long largeInput = Math.addExact(extraInput, Math.max(0, input - INPUT_PER_ROOT));
        long largeEvents = Math.addExact(extraEvents, Math.max(0, events - EVENTS_PER_ROOT));
        requireInput(largeInput);
        CampaignLimit.EXTRA_EVENT_BYTES.require(largeEvents, MAX_EXTRA_EVENTS);
        return new CampaignReplayBudget(Math.addExact(inputBytes, input), Math.addExact(eventBytes, events),
                largeInput, largeEvents);
    }

    // A manifest can prove an impossible minimum before inflation. Actual per-root
    // measurements are mandatory even when the sum of the declarations fits.
    static void requireInput(long extra) {
        CampaignLimit.EXTRA_INPUT_BYTES.require(extra, MAX_EXTRA_INPUT);
    }

    static void requireWindow(long bytes) {
        CampaignLimit.ACTIVE_BYTES.require(bytes, MAX_WINDOW);
    }
}
