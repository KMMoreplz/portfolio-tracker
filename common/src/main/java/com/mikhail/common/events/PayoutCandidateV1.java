package com.mikhail.common.events;

import java.util.UUID;

/** Internal routing candidate only; the journal decides economic novelty, the bot rechecks current authority. */
public record PayoutCandidateV1(int schemaVersion, UUID eventId, long ownerId, UUID effectId, String kind, String mode) {
    public static final String TOPIC = "payout-candidate.v1";
    public String key() { return Long.toString(ownerId); }
    public boolean shape() {
        return schemaVersion == 1 && eventId != null && ownerId > 0 && effectId != null
                && ("dividend".equals(kind) || "coupon".equals(kind))
                && ("live".equals(mode) || "bootstrap".equals(mode) || "replay".equals(mode));
    }
}
