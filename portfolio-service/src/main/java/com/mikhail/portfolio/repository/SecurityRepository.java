package com.mikhail.portfolio.repository;

import com.mikhail.common.domain.Currency;
import com.mikhail.common.domain.Security;
import com.mikhail.common.domain.Transaction;
import com.mikhail.common.marketdata.VerifiedListing;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Справочник ценных бумаг: поиск по тикеру/наименованию и upsert из операций. */
@Repository
public class SecurityRepository {

    private static final String COLUMNS = "id, ticker, name, currency, isin, created_at";

    private static final RowMapper<Security> ROW_MAPPER = (rs, rowNum) -> new Security(
            rs.getLong("id"),
            rs.getString("ticker"),
            rs.getString("name"),
            Currency.valueOf(rs.getString("currency")),
            rs.getString("isin"),
            rs.getObject("created_at", OffsetDateTime.class));

    private final JdbcClient jdbcClient;

    public SecurityRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    /**
     * Добавляет бумагу, а при повторе тикера обновляет наименование — но только если
     * новое наименование не является заглушкой-тикером (тогда прежнее не затирается).
     */
    public void upsert(String ticker, String name, Currency currency, String isin) {
        jdbcClient.sql("""
                INSERT INTO securities (ticker, name, currency, isin)
                VALUES (:ticker, :name, :currency, :isin)
                ON CONFLICT (ticker) DO UPDATE
                SET name = CASE WHEN EXCLUDED.name <> EXCLUDED.ticker
                                THEN EXCLUDED.name ELSE securities.name END,
                    isin = COALESCE(EXCLUDED.isin, securities.isin)
                """)
                .param("ticker", ticker)
                .param("name", name)
                .param("currency", currency.name())
                .param("isin", isin)
                .update();
    }

    public Optional<com.mikhail.common.marketdata.VerifiedListing> listing(long portfolioId, String ticker) {
        return jdbcClient.sql("""
                SELECT p.ticker,l.venue,l.source_name,l.external_id,l.issue_isin,l.trading_class,l.instrument_kind,l.currency
                FROM position p JOIN position_market_listing l ON l.id=p.market_listing_id AND l.currency=p.currency AND l.ticker=p.ticker
                WHERE p.portfolio_id=:portfolio AND p.ticker=:ticker
                """).param("portfolio",portfolioId).param("ticker",ticker)
                .query((rs,i) -> new com.mikhail.common.marketdata.VerifiedListing(rs.getString(1),rs.getString(2),
                        rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7),rs.getString(8))).optional();
    }

    public Optional<Long> currentListingId(long portfolioId, String ticker) {
        return jdbcClient.sql("""
                SELECT market_listing_id FROM position
                WHERE portfolio_id=:portfolio AND ticker=:ticker AND market_listing_id IS NOT NULL
                """).param("portfolio", portfolioId).param("ticker", ticker).query(Long.class).optional();
    }

    public void recordTradeListing(long positionId, Transaction trade) {
        int inserted = jdbcClient.sql("""
                INSERT INTO legacy_listing_evidence(portfolio_id,ticker,position_id,trade_id,effective_at,listing)
                SELECT portfolio_id,ticker,position_id,:trade,:effective,listing
                FROM legacy_listing_evidence WHERE position_id=:position AND trade_id IS NULL
                ORDER BY id DESC LIMIT 1
                """).param("trade", trade.id()).param("effective", trade.executedAt()).param("position", positionId).update();
        if (inserted != 1) throw new IllegalStateException("No observed listing for opening purchase");
    }

    public void forgetTradeListing(long tradeId) {
        jdbcClient.sql("DELETE FROM legacy_listing_evidence WHERE trade_id=:trade").param("trade", tradeId).update();
    }

    public List<ListingEvidence> listingEvidence(long portfolioId) {
        return jdbcClient.sql("""
                SELECT ticker, trade_id, effective_at, listing->>'venue' AS venue, listing->>'source_name',
                    listing->>'external_id', listing->>'issue_isin', listing->>'trading_class',
                    listing->>'instrument_kind', listing->>'currency'
                FROM legacy_listing_evidence WHERE portfolio_id=:portfolio ORDER BY effective_at, id
                """).param("portfolio", portfolioId).query((rs, i) -> new ListingEvidence(rs.getString(1),
                        rs.getObject(2, Long.class), rs.getObject(3, OffsetDateTime.class).toInstant(),
                        rs.getString(4) == null ? null : new VerifiedListing(rs.getString(1), rs.getString(4),
                                rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
                                rs.getString(9), rs.getString(10)))).list();
    }

    public record ListingEvidence(String ticker, Long tradeId, Instant effectiveAt, VerifiedListing listing) {}

    public Optional<Security> findByTicker(String ticker) {
        return jdbcClient.sql("SELECT %s FROM securities WHERE ticker = :ticker".formatted(COLUMNS))
                .param("ticker", ticker)
                .query(ROW_MAPPER)
                .optional();
    }

    /** Поиск в справочнике по тикеру или наименованию (для подсказок в интерфейсе). */
    public List<Security> search(String query) {
        String pattern = "%" + query + "%";
        return jdbcClient.sql("""
                SELECT %s FROM securities
                WHERE ticker ILIKE :pattern OR name ILIKE :pattern
                ORDER BY ticker
                LIMIT 50
                """.formatted(COLUMNS))
                .param("pattern", pattern)
                .query(ROW_MAPPER)
                .list();
    }
}
