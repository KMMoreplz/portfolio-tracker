package com.mikhail.marketdata.tracking;

import com.mikhail.common.marketdata.VerifiedListing;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

/** Optional observer; it does not replace the input of refresh or news. */
@Component
@ConditionalOnProperty(prefix = "market-data.portfolio-shadow", name = "enabled", havingValue = "true")
final class PortfolioTrackingShadowPoller {
    private static final String NAMESPACE = "portfolio-verified-listings-v2";
    private final Clock clock = Clock.systemUTC();
    record Latest(String coverage, List<VerifiedListing> routes) {
        List<String> tickers() { return routes.stream().map(VerifiedListing::ticker).distinct().sorted().toList(); }
    }

    private final PortfolioTrackingStore store;
    private final PortfolioTrackingStore.Key storeKey;
    private final Duration maxAge;
    private volatile boolean lastPollSucceeded;
    private final PortfolioTrackingShadowReader reader;
    private final TrackingKafkaInbox inbox;

    PortfolioTrackingShadowPoller(ObjectMapper json,PortfolioTrackingStore store,TrackingKafkaInbox inbox,String origin,
                                  String key,UUID epoch,String maxAge,String revision) {
        this(json,store,inbox,origin,key,epoch,maxAge,revision,false);
    }

    @org.springframework.beans.factory.annotation.Autowired
    PortfolioTrackingShadowPoller(ObjectMapper json, PortfolioTrackingStore store, TrackingKafkaInbox inbox,
            @Value("${market-data.portfolio-shadow.origin}") String origin,
            @Value("${market-data.portfolio-shadow.read-key}") String key,
            @Value("${market-data.portfolio-shadow.epoch}") UUID epoch,
            @Value("${market-data.portfolio-shadow.max-age}") String maxAge,
            @Value("${market-data.portfolio-shadow.mapping-revision}") String mappingRevision,
            org.springframework.core.env.Environment environment) {
        this(json,store,inbox,origin,key,epoch,maxAge,mappingRevision,
                environment.acceptsProfiles(org.springframework.core.env.Profiles.of("dev & !prod")));
    }

    private PortfolioTrackingShadowPoller(ObjectMapper json,PortfolioTrackingStore store,TrackingKafkaInbox inbox,
                                           String origin,String key,UUID epoch,String maxAge,String mappingRevision,boolean localCompose) {
        if (mappingRevision.isBlank()) throw new IllegalArgumentException("Tracking mapping revision is required");
        this.store = store;
        this.inbox = inbox;
        this.storeKey = new PortfolioTrackingStore.Key(NAMESPACE, epoch, mappingRevision);
        this.maxAge = Duration.parse(maxAge);
        var projection = new PortfolioInstrumentProjection(2, NAMESPACE, epoch, this.maxAge,
                () -> store.load(storeKey).map(PortfolioTrackingStore.Stored::snapshot),
                snapshot -> store.publish(storeKey, snapshot));
        this.reader = new PortfolioTrackingShadowReader(RestClient.builder(), json, URI.create(origin), key, projection, clock, localCompose);
    }

    @Scheduled(fixedDelayString = "${market-data.portfolio-shadow.interval:PT1M}")
    void poll() {
        try {
            lastPollSucceeded = reader.poll();
        } catch (DataAccessException failure) {
            // A failed persistence attempt must not make an older snapshot look freshly confirmed.
            lastPollSucceeded = false;
            org.slf4j.LoggerFactory.getLogger(PortfolioTrackingShadowPoller.class)
                    .warn("Could not reconcile the portfolio tracking projection in market storage");
        }
    }

    void reconcileIfBehind() {
        var required = inbox.required(storeKey.epoch());
        if (required > 0 && store.load(storeKey).map(s -> s.snapshot().throughSeq()).orElse(0L) < required) poll();
    }

    Latest latest() {
        var saved = store.load(storeKey);
        if (saved.isEmpty()) return new Latest("unavailable", List.of());
        var now = clock.instant();
        var confirmed = saved.get().snapshot().confirmedAsOf();
        Long unbound = saved.get().snapshot().unboundCount();
        var fresh = lastPollSucceeded && unbound != null && !confirmed.isAfter(now)
                && saved.get().snapshot().throughSeq() >= inbox.required(storeKey.epoch())
                && Duration.between(confirmed, now).compareTo(maxAge) <= 0;
        return new Latest(fresh ? (unbound > 0 ? "partial-unbound" : "fresh") : "stale", saved.get().routes());
    }
}
