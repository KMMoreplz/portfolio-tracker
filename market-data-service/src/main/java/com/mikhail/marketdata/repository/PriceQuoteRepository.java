package com.mikhail.marketdata.repository;

import com.mikhail.common.marketdata.BondPrice;
import com.mikhail.common.marketdata.InstrumentIdentity;
import com.mikhail.common.marketdata.Quote;
import com.mikhail.common.marketdata.QuoteCandle;
import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.common.marketdata.QuoteObservation;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.List;

@Repository
public class PriceQuoteRepository {

    private final JdbcClient jdbcClient;

    public PriceQuoteRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public boolean insertObservation(QuoteObservation observation, boolean refresh) {
        Quote quote = observation.quote();
        InstrumentIdentity identity = quote.instrument();
        BondPrice bond = quote.bondPrice();
        return jdbcClient.sql("""
                INSERT INTO market_data.price_quotes (ticker, price, currency, quoted_at, source, captured_at,
                    market_time_verified, refresh_observation, instrument_id, instrument_uid, instrument_figi,
                    instrument_isin, trading_class, instrument_kind,
                    bond_clean_percent, bond_nominal, bond_accrued, bond_market_date)
                VALUES (:ticker, :price, :currency, :quotedAt, :source, :capturedAt, TRUE, :refresh,
                    :id, :uid, :figi, :isin, :board, :kind, :percent, :nominal, :accrued, :bondDate)
                ON CONFLICT (ticker, quoted_at, source, currency, price, refresh_observation, instrument_id,
                    instrument_isin, trading_class, instrument_kind,
                    bond_clean_percent, bond_nominal, bond_accrued, bond_market_date)
                    WHERE market_time_verified AND instrument_id IS NOT NULL DO NOTHING
                """)
                .param("ticker", quote.ticker()).param("price", quote.price()).param("currency", quote.currency())
                .param("quotedAt", timestamp(quote.quotedAt())).param("source", quote.source())
                .param("capturedAt", timestamp(observation.capturedAt())).param("refresh", refresh)
                .param("id", identity.externalId()).param("uid", identity.instrumentUid(), Types.VARCHAR)
                .param("figi", identity.figi(), Types.VARCHAR).param("isin", identity.isin(), Types.VARCHAR)
                .param("board", identity.tradingClass()).param("kind", identity.kind())
                .param("percent", bond == null ? null : bond.cleanPercent(), Types.NUMERIC)
                .param("nominal", bond == null ? null : bond.nominal(), Types.NUMERIC)
                .param("accrued", bond == null ? null : bond.accruedInterest(), Types.NUMERIC)
                .param("bondDate", bond == null ? null : bond.marketDate(), Types.DATE)
                .update() == 1;
    }

    /** Callers have already checked ticker, ISIN, board, kind and currency equality. */
    public boolean hasVerifiedAlias(Quote a, Quote b) {
        var moex = "moex-iss".equals(a.source()) ? a : b;
        var tinvest = moex == a ? b : a;
        if (!"moex-iss".equals(moex.source()) || !"t-invest".equals(tinvest.source())) return false;
        return jdbcClient.sql("""
                SELECT EXISTS (SELECT 1 FROM market_data.verified_listing_alias
                    WHERE tinvest_uid = :uid AND moex_secid = :secid AND board = :board
                        AND isin = :isin AND kind = :kind AND currency = :currency)
                """).param("uid", tinvest.instrument().externalId()).param("secid", moex.instrument().externalId())
                .param("board", moex.instrument().tradingClass()).param("isin", moex.instrument().isin())
                .param("kind", moex.instrument().kind()).param("currency", moex.currency()).query(Boolean.class).single();
    }

    /** Без живой привязки допустим только архив с одним однозначным торговым инструментом. */
    public Optional<QuoteObservation> findLatestObservation(String ticker, Instant oldest, Instant now,
                                                            boolean refreshOnly, String expectedIsin, Quote anchor) {
        return findLatestObservation(ticker, oldest, now, refreshOnly, expectedIsin, anchor, true);
    }

    public Optional<QuoteObservation> findLatestObservation(String ticker, Instant oldest, Instant now,
                                                            boolean refreshOnly, String expectedIsin, Quote anchor,
                                                            boolean allowVerifiedAliases) {
        var identity = anchor == null ? null : anchor.instrument();
        return jdbcClient.sql("""
                WITH eligible AS NOT MATERIALIZED (
                    SELECT p.*, alias.id AS alias_id FROM market_data.price_quotes p
                    LEFT JOIN market_data.verified_listing_alias alias
                      ON :allowAliases AND alias.board = p.trading_class AND alias.isin = p.instrument_isin
                     AND alias.kind = p.instrument_kind AND alias.currency = p.currency
                     AND ((p.source = 't-invest' AND alias.tinvest_uid = p.instrument_id)
                       OR (p.source = 'moex-iss' AND alias.moex_secid = p.instrument_id))
                    WHERE p.ticker = :ticker AND market_time_verified AND instrument_id IS NOT NULL AND price > 0
                        AND quoted_at >= :oldest AND quoted_at <= captured_at AND captured_at <= :now
                        AND (NOT :refreshOnly OR refresh_observation)
                        AND (:expectedIsin IS NULL OR instrument_isin = :expectedIsin)
                        AND instrument_kind <> 'bond'
                        AND (:source IS NULL OR (trading_class = :board AND instrument_kind = :kind AND p.currency = :currency
                            AND instrument_isin IS NOT DISTINCT FROM :anchorIsin
                            AND ((p.source = :source AND instrument_id = :instrumentId)
                              OR (p.source <> :source AND ((:source = 't-invest' AND alias.tinvest_uid = :instrumentId)
                                OR (:source = 'moex-iss' AND alias.moex_secid = :instrumentId))))))
                )
                SELECT q.* FROM eligible q WHERE 1 = (
                    SELECT count(*) FROM (SELECT DISTINCT alias_id,
                        CASE WHEN alias_id IS NULL THEN source END,
                        CASE WHEN alias_id IS NULL THEN instrument_id END,
                        trading_class, instrument_isin, instrument_kind, currency
                    FROM eligible LIMIT 2) identities
                )
                ORDER BY q.quoted_at DESC, q.captured_at DESC, q.id DESC
                LIMIT 1
                """)
                .param("ticker", ticker).param("oldest", timestamp(oldest)).param("now", timestamp(now))
                .param("refreshOnly", refreshOnly).param("expectedIsin", expectedIsin, Types.VARCHAR)
                .param("allowAliases", allowVerifiedAliases)
                .param("source", anchor == null ? null : anchor.source(), Types.VARCHAR)
                .param("instrumentId", identity == null ? null : identity.externalId(), Types.VARCHAR)
                .param("board", identity == null ? null : identity.tradingClass(), Types.VARCHAR)
                .param("anchorIsin", identity == null ? null : identity.isin(), Types.VARCHAR)
                .param("kind", identity == null ? null : identity.kind(), Types.VARCHAR)
                .param("currency", anchor == null ? null : anchor.currency(), Types.VARCHAR)
                .query((rs, row) -> {
                    var found = new InstrumentIdentity(rs.getString("instrument_id"), rs.getString("instrument_uid"),
                            rs.getString("instrument_figi"), rs.getString("instrument_isin"),
                            rs.getString("trading_class"), rs.getString("instrument_kind"));
                    var bond = found.isBond() ? new BondPrice(rs.getBigDecimal("bond_clean_percent"),
                            rs.getBigDecimal("bond_nominal"), rs.getBigDecimal("bond_accrued"),
                            rs.getObject("bond_market_date", LocalDate.class)) : null;
                    var quote = new Quote(rs.getString("ticker"), rs.getBigDecimal("price"), rs.getString("currency"),
                            rs.getObject("quoted_at", OffsetDateTime.class).toInstant(), rs.getString("source"), found, bond);
                    return new QuoteObservation(quote, rs.getObject("captured_at", OffsetDateTime.class).toInstant());
                }).optional();
    }

    /** Датированные облигационные наблюдения, не исторические свечи и не лечение пропущенных дней. */
    public List<QuoteCandle> findBondHistory(String ticker, String isin, LocalDate from, LocalDate to) {
        // No stored row attests the effective date of both money components.
        return List.of();
    }

    private static OffsetDateTime timestamp(Instant instant) {
        return OffsetDateTime.ofInstant(instant.truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }
}
