package com.mikhail.common.events;

import java.time.Instant;
import java.util.UUID;

/** A signal to reconcile with the authoritative snapshot, not a membership delta. */
public record TrackedInstrumentsChangedV1(int schemaVersion, UUID eventId, String namespace, UUID epoch,
                                          long throughSeq, UUID correlationId, String mode, Instant confirmedAsOf,
                                          String setDigest) {
    public static final String TOPIC = "tracked-instruments-changed.v1";
    public static final int SCHEMA_VERSION = 1;

    public String partitionKey() {
        return namespace + ":" + epoch;
    }
}
