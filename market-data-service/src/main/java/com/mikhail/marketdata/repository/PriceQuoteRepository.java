package com.mikhail.marketdata.repository;

import com.mikhail.common.marketdata.Quote;
import com.mikhail.common.marketdata.QuoteObservation;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Котировки в схеме {@code market_data} общей базы данных portfolio_db.
 * Таблица append-only: каждое обновление добавляет строку, «последняя» котировка —
 * строка с максимальным quoted_at.
 */
@Repository
public class PriceQuoteRepository {

    private static final String SCHEMA = "market_data.";
    private static final String COLUMNS = "ticker, price, currency, quoted_at, source";

    private static final RowMapper<Quote> ROW_MAPPER = (rs, rowNum) -> new Quote(
            rs.getString("ticker"),
            rs.getBigDecimal("price"),
            rs.getString("currency"),
            rs.getObject("quoted_at", OffsetDateTime.class).toInstant(),
            rs.getString("source"));

    private final JdbcClient jdbcClient;

    public PriceQuoteRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public void insert(Quote quote) {
        insertObservation(new QuoteObservation(quote, Instant.now()), true);
    }

    public boolean insertObservation(QuoteObservation observation, boolean refresh) {
        Quote quote = observation.quote();
        return jdbcClient.sql("""
                INSERT INTO %sprice_quotes (ticker, price, currency, quoted_at, source, captured_at,
                    market_time_verified, refresh_observation)
                VALUES (:ticker, :price, :currency, :quotedAt, :source, :capturedAt, TRUE, :refresh)
                ON CONFLICT (ticker, quoted_at, source, currency, price, refresh_observation)
                    WHERE market_time_verified DO NOTHING
                """.formatted(SCHEMA))
                .param("ticker", quote.ticker())
                .param("price", quote.price())
                .param("currency", quote.currency())
                .param("quotedAt", OffsetDateTime.ofInstant(quote.quotedAt().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC))
                .param("source", quote.source())
                .param("capturedAt", OffsetDateTime.ofInstant(observation.capturedAt().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC))
                .param("refresh", refresh)
                .update() == 1;
    }

    public Optional<QuoteObservation> findLatestObservation(String ticker, Instant oldest, Instant now,
                                                            boolean refreshOnly) {
        return jdbcClient.sql("""
                SELECT %s, captured_at FROM %sprice_quotes
                WHERE ticker = :ticker AND market_time_verified AND price > 0
                    AND quoted_at >= :oldest AND quoted_at <= captured_at AND captured_at <= :now
                    AND (NOT :refreshOnly OR refresh_observation)
                ORDER BY quoted_at DESC, captured_at DESC, id DESC
                LIMIT 1
                """.formatted(COLUMNS, SCHEMA))
                .param("ticker", ticker)
                .param("oldest", OffsetDateTime.ofInstant(oldest, ZoneOffset.UTC))
                .param("now", OffsetDateTime.ofInstant(now.truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC))
                .param("refreshOnly", refreshOnly)
                .query((rs, row) -> new QuoteObservation(ROW_MAPPER.mapRow(rs, row),
                        rs.getObject("captured_at", OffsetDateTime.class).toInstant()))
                .optional();
    }

    public Optional<Quote> findLatest(String ticker) {
        return jdbcClient.sql("""
                SELECT %s FROM %sprice_quotes
                WHERE ticker = :ticker
                ORDER BY quoted_at DESC, captured_at DESC
                LIMIT 1
                """.formatted(COLUMNS, SCHEMA))
                .param("ticker", ticker)
                .query(ROW_MAPPER)
                .optional();
    }

    public List<Quote> findLatest(Collection<String> tickers) {
        if (tickers.isEmpty()) {
            return List.of();
        }
        return jdbcClient.sql("""
                SELECT DISTINCT ON (ticker) %s FROM %sprice_quotes
                WHERE ticker IN (:tickers)
                ORDER BY ticker, quoted_at DESC, captured_at DESC
                """.formatted(COLUMNS, SCHEMA))
                .param("tickers", tickers)
                .query(ROW_MAPPER)
                .list();
    }

    public List<Quote> findHistory(String ticker, Instant from, Instant to) {
        return jdbcClient.sql("""
                SELECT %s FROM %sprice_quotes
                WHERE ticker = :ticker AND quoted_at >= :from AND quoted_at <= :to
                ORDER BY quoted_at
                """.formatted(COLUMNS, SCHEMA))
                .param("ticker", ticker)
                .param("from", OffsetDateTime.ofInstant(from, ZoneOffset.UTC))
                .param("to", OffsetDateTime.ofInstant(to, ZoneOffset.UTC))
                .query(ROW_MAPPER)
                .list();
    }
}
