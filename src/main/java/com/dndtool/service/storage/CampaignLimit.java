package com.dndtool.service.storage;

/** First failed measurement. Only these dimensions and counters may be shown to the DM. */
public enum CampaignLimit {
    ROOTS("CAPACITY"),
    FILE_BYTES("SAVE_CAPACITY"),
    FILE_NODES("SAVE_CAPACITY"),
    EXTRA_INPUT_BYTES("REPLAY_CAPACITY"),
    EXTRA_EVENT_BYTES("REPLAY_CAPACITY"),
    ACTIVE_BYTES("REPLAY_CAPACITY");

    public record Excess(CampaignLimit metric, long required, long limit) { }

    private final String code;

    CampaignLimit(String code) { this.code = code; }

    void require(long required, long limit) {
        if (required > limit)
            throw new StorageException(code, "Campaign exceeds " + name(), null, new Excess(this, required, limit));
    }
}
