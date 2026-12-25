package com.dndtool.service.storage;

/** Stable, bounded-profile failures suitable for the local Host. */
public final class StorageException extends RuntimeException {
    private final String code;
    private final CampaignLimit.Excess excess;

    public StorageException(String code, String message) {
        super(message);
        this.code = code;
        this.excess = null;
    }

    public StorageException(String code, String message, Throwable cause) {
        this(code, message, cause, null);
    }

    StorageException(String code, String message, Throwable cause, CampaignLimit.Excess excess) {
        super(message, cause);
        this.code = code;
        this.excess = excess;
    }

    public String code() { return code; }
    public CampaignLimit.Excess excess() { return excess; }
}
