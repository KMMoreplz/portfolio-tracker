package com.mikhail.marketdata.tracking;

import com.mikhail.marketdata.config.MarketDataProperties;
import com.mikhail.marketdata.repository.PortfolioPositionTickerRepository;
import com.mikhail.marketdata.repository.TrackedTickerRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.TreeSet;

/** One shared choice of tracked instruments for quotes, refresh, and news. */
@Service
public class TrackedUniverseService {
    enum Mode { LEGACY, SHADOW, SNAPSHOT }
    public record Selection(List<String> tickers, String portfolioCoverage) {
        public Selection { tickers = List.copyOf(tickers); }
    }

    private final MarketDataProperties properties;
    private final TrackedTickerRepository manual;
    private final PortfolioPositionTickerRepository legacy;
    private final Optional<PortfolioTrackingShadowPoller> poller;
    private final Mode mode;

    TrackedUniverseService(MarketDataProperties properties, TrackedTickerRepository manual,
            PortfolioPositionTickerRepository legacy, Optional<PortfolioTrackingShadowPoller> poller,
            @Value("${market-data.portfolio-cutover.mode:legacy}") String mode) {
        this.properties = properties;
        this.manual = manual;
        this.legacy = legacy;
        this.poller = poller;
        this.mode = Mode.valueOf(mode.toUpperCase(Locale.ROOT));
        if (this.mode != Mode.LEGACY && poller.isEmpty()) {
            throw new IllegalStateException("Enable the configured portfolio poller before shadow or snapshot mode");
        }
    }

    public Selection select() {
        var all = new TreeSet<String>();
        if (properties.tickers() != null) {
            properties.tickers().stream().map(ticker -> ticker.trim().toUpperCase(Locale.ROOT))
                    .filter(ticker -> !ticker.isEmpty()).forEach(all::add);
        }
        all.addAll(manual.findAll());
        String coverage = null;
        switch (mode) {
            case LEGACY -> all.addAll(legacy.findTickers());
            case SHADOW -> {
                var original = legacy.findExistingTickers();
                all.addAll(original);
                var observed = poller.orElseThrow().latest();
                coverage = "fresh".equals(observed.coverage())
                        ? (new TreeSet<>(original).equals(new TreeSet<>(observed.tickers())) ? "shadow-match" : "shadow-mismatch")
                        : "shadow-" + observed.coverage();
            }
            case SNAPSHOT -> {
                var observed = poller.orElseThrow().latest();
                all.addAll(observed.tickers());
                coverage = observed.coverage();
            }
        }
        return new Selection(List.copyOf(all), coverage);
    }
}
