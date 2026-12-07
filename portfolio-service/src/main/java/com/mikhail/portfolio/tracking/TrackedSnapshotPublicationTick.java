package com.mikhail.portfolio.tracking;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Produces new revisions on the owning side, even when no consumer requests the snapshot. */
@Component
@ConditionalOnProperty(name="app.events.enabled",havingValue="true")
class TrackedSnapshotPublicationTick {
    private final TrackedInstrumentSnapshotService snapshots;
    private final UUID epoch;
    private long unresolved;

    TrackedSnapshotPublicationTick(TrackedInstrumentSnapshotService snapshots,
                                   @Value("${app.market-tracked.epoch:}") String epoch) {
        this.snapshots=snapshots;
        this.epoch=TrackedInstrumentSnapshotController.parseEpoch(epoch);
    }

    @Scheduled(fixedDelayString="${app.events.tracked-snapshot-interval:PT10S}")
    void tick() {
        if (epoch==null) return;
        try {
            snapshots.publishChangedRevision(epoch);
            unresolved=0;
        } catch (TrackedInstrumentSnapshotService.LegacyBindingRequired incomplete) {
            if (unresolved!=incomplete.count) {
                LoggerFactory.getLogger(TrackedSnapshotPublicationTick.class)
                        .warn("Tracked snapshot not advanced: unresolved legacy memberships={}",incomplete.count);
                unresolved=incomplete.count;
            }
        }
    }
}
