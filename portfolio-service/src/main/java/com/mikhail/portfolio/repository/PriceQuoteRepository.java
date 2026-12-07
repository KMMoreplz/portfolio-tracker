package com.mikhail.portfolio.repository;

import com.mikhail.common.marketdata.Quote;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * Аудит котировок: хранит рыночные цены, по которым считалась оценка портфеля.
 * Ключ (ticker, quoted_at) делает запись идемпотентной при повторных расчётах.
 */
@Repository
public class PriceQuoteRepository {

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

    public void insertIfAbsent(Quote quote) {
        jdbcClient.sql("""
                INSERT INTO price_quotes (ticker, price, currency, quoted_at, source)
                VALUES (:ticker, :price, :currency, :quotedAt, :source)
                ON CONFLICT (ticker, quoted_at) DO NOTHING
                """)
                .param("ticker", quote.ticker())
                .param("price", quote.price())
                .param("currency", quote.currency())
                .param("quotedAt", OffsetDateTime.ofInstant(quote.quotedAt(), ZoneOffset.UTC))
                .param("source", quote.source())
                .update();
    }

    /** A valuation from an old synthetic profile is never promoted to historical market data. */
    public List<Quote> findMarketHistoryByTicker(String ticker) {
        return jdbcClient.sql("""
                SELECT ticker, price, currency, quoted_at, source
                FROM price_quotes
                WHERE ticker = :ticker AND source <> 'in-memory-stub'
                ORDER BY quoted_at ASC
                """)
                .param("ticker", ticker)
                .query(ROW_MAPPER)
                .list();
    }
}
