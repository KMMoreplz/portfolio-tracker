package com.mikhail.marketdata.web.dto;

import com.mikhail.common.marketdata.QuoteFreshness;
import com.mikhail.common.marketdata.QuoteObservation;

import java.math.BigDecimal;
import java.time.Instant;

/** cached описывает путь доставки, freshness — пригодность рыночного наблюдения. */
public record QuoteDto(
        String ticker,
        BigDecimal price,
        String currency,
        Instant quotedAt,
        String source,
        boolean cached,
        Instant capturedAt,
        QuoteFreshness freshness
) {
    public static QuoteDto of(QuoteObservation observation, boolean cached, QuoteFreshness freshness) {
        var quote = observation.quote();
        return new QuoteDto(quote.ticker(), quote.price(), quote.currency(), quote.quotedAt(), quote.source(),
                cached, observation.capturedAt(), freshness);
    }
}
