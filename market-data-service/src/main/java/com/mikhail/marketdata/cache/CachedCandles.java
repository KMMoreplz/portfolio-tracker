package com.mikhail.marketdata.cache;

import com.mikhail.common.marketdata.InstrumentInfo;
import com.mikhail.common.marketdata.QuoteCandle;
import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.marketdata.cache.MarketCache.Region;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

@Component
public class CachedCandles {
    private final MarketCache cache;

    CachedCandles(MarketCache cache) { this.cache = cache; }

    public List<QuoteCandle> daily(InstrumentInfo info, LocalDate from, LocalDate to, Supplier<List<QuoteCandle>> load) {
        var key = MarketCache.digest(MarketCache.listing(info.source(), info.identity()), "daily",
                from.toString(), to.toString(), info.currency());
        // Внутридневное обновление не затрагивает закрытые свечи. Для запроса с сегодняшней датой — короткий TTL.
        var ttl = to.isBefore(LocalDate.now(MarketCalendar.MOSCOW))
                ? cache.ttl(Region.HISTORY) : cache.ttl(Region.QUOTE);
        var result = cache.get(Region.HISTORY, key, ttl, QuoteCandle[].class,
                array -> array.length > 0 && Arrays.stream(array).allMatch(point -> point != null
                        && point.date() != null && !point.date().isBefore(from) && !point.date().isAfter(to)
                        && point.close() != null && point.close().signum() > 0 && point.bondPrice() == null
                        && info.currency().equals(point.currency()) && info.source().equals(point.source())
                        && info.identity().sameListing(point.instrument())),
                () -> load.get().toArray(QuoteCandle[]::new));
        return List.of(result);
    }
}
