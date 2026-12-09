package com.mikhail.common.broker;

/** Internal mTLS response size, below the peer's envelope limit even after Base64. */
public final class BrokerEvidenceChunk {
    private BrokerEvidenceChunk() {}
    public static final int BYTES = 12 * 1024;
    // Matches the upper bound of a validated source page, which contains each item.
    public static final int MAX_ITEM_BYTES = 16 * 1024 * 1024;
}
