package com.mikhail.marketdata.cache;

import com.mikhail.common.marketdata.InstrumentInfo;
import com.mikhail.marketdata.cache.MarketCache.Region;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.function.Supplier;

@Component
public class CachedInstruments {
    private final MarketCache cache;

    CachedInstruments(MarketCache cache) { this.cache = cache; }

    public Optional<InstrumentInfo> find(String source, String ticker, String isin, Supplier<Optional<InstrumentInfo>> loader) {
        return find(source, ticker, isin, null, loader);
    }

    public Optional<InstrumentInfo> find(String source, String ticker, String isin, String board,
                                         Supplier<Optional<InstrumentInfo>> loader) {
        var result = cache.get(Region.METADATA,
                MarketCache.digest(source, ticker, isin == null ? "" : isin, board == null ? "" : board), null,
                cache.ttl(Region.METADATA), InstrumentInfo.class,
                info -> ticker.equals(info.ticker()) && source.equals(info.source()) && info.identity() != null
                        && info.identity().isValid() && (isin == null || isin.equals(info.identity().isin()))
                        && (board == null || board.equals(info.identity().tradingClass())),
                info -> MarketCache.listing(source, info.identity()), () -> loader.get().orElse(null));
        return Optional.ofNullable(result);
    }
}
