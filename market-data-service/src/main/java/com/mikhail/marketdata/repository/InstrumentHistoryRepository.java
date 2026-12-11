package com.mikhail.marketdata.repository;

import com.mikhail.common.marketdata.BondPrice;
import com.mikhail.common.marketdata.InstrumentIdentity;
import com.mikhail.common.marketdata.QuoteCandle;
import com.mikhail.common.marketdata.VerifiedListing;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.Types;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Durable PostgreSQL store and coverage tracker for daily instrument historical candles. */
@Repository
public class InstrumentHistoryRepository {
    public record CoverageInterval(LocalDate from, LocalDate through) {}

    private final JdbcClient jdbc;
    private final JdbcTemplate batch;

    public InstrumentHistoryRepository(JdbcClient jdbc, JdbcTemplate batch) {
        this.jdbc = jdbc;
        this.batch = batch;
    }

    public static String listingKey(String ticker, String isin, VerifiedListing route) {
        if (route != null) {
            return "route|" + route.source() + "|" + ticker + "|" + Objects.toString(isin, "")
                    + "|" + route.tradingClass() + "|" + route.externalId() + "|" + route.kind() + "|" + route.currency();
        }
        return "issue|" + ticker + "|" + Objects.toString(isin, "");
    }

    public List<CoverageInterval> missingRanges(String listingKey, LocalDate from, LocalDate through) {
        var covered = jdbc.sql("""
                SELECT covered_from, covered_through
                FROM market_data.instrument_history_coverage
                WHERE listing_key = :key AND covered_through >= :from AND covered_from <= :through
                ORDER BY covered_from
                """).param("key", listingKey).param("from", from).param("through", through)
                .query((r, i) -> new CoverageInterval(r.getObject(1, LocalDate.class), r.getObject(2, LocalDate.class)))
                .list();
        var missing = new ArrayList<CoverageInterval>();
        LocalDate cursor = from;
        for (var interval : covered) {
            if (interval.from().isAfter(cursor)) {
                missing.add(new CoverageInterval(cursor, interval.from().minusDays(1)));
            }
            LocalDate after = interval.through().plusDays(1);
            if (after.isAfter(cursor)) {
                cursor = after;
            }
            if (cursor.isAfter(through)) {
                break;
            }
        }
        if (!cursor.isAfter(through)) {
            missing.add(new CoverageInterval(cursor, through));
        }
        return missing;
    }

    public boolean hasCandles(String listingKey) {
        return jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM market_data.instrument_daily_candle WHERE listing_key = :key
                )
                """).param("key", listingKey).query(Boolean.class).single();
    }

    public List<QuoteCandle> findCandles(String listingKey, LocalDate from, LocalDate through) {
        return jdbc.sql("""
                SELECT trade_date, source, ticker, isin, external_id, instrument_uid, figi, trading_class,
                       instrument_kind, currency, open_price, high_price, low_price, close_price, volume,
                       bond_clean_percent, bond_nominal, bond_accrued, bond_market_date, observed_at
                FROM market_data.instrument_daily_candle
                WHERE listing_key = :key AND trade_date BETWEEN :from AND :through
                ORDER BY trade_date
                """).param("key", listingKey).param("from", from).param("through", through)
                .query((rs, i) -> {
                    var identity = new InstrumentIdentity(
                            rs.getString("external_id"),
                            rs.getString("instrument_uid"),
                            rs.getString("figi"),
                            rs.getString("isin"),
                            rs.getString("trading_class"),
                            rs.getString("instrument_kind"));
                    var bondDate = rs.getObject("bond_market_date", LocalDate.class);
                    var bond = bondDate == null ? null : new BondPrice(
                            rs.getBigDecimal("bond_clean_percent"),
                            rs.getBigDecimal("bond_nominal"),
                            rs.getBigDecimal("bond_accrued"),
                            bondDate);
                    var observedAt = rs.getObject("observed_at", OffsetDateTime.class);
                    return new QuoteCandle(
                            rs.getObject("trade_date", LocalDate.class),
                            rs.getBigDecimal("open_price"),
                            rs.getBigDecimal("high_price"),
                            rs.getBigDecimal("low_price"),
                            rs.getBigDecimal("close_price"),
                            rs.getObject("volume", Long.class),
                            rs.getString("currency"),
                            rs.getString("source"),
                            identity,
                            bond,
                            observedAt == null ? null : observedAt.toInstant());
                }).list();
    }

    public void saveCoverageAndCandles(String listingKey, String ticker, LocalDate coveredFrom, LocalDate coveredThrough,
                                       List<QuoteCandle> candles, boolean replaceRange) {
        if (replaceRange) {
            jdbc.sql("""
                    DELETE FROM market_data.instrument_daily_candle
                    WHERE listing_key = :key AND trade_date BETWEEN :from AND :through
                    """).param("key", listingKey).param("from", coveredFrom).param("through", coveredThrough).update();
            var overlapping = jdbc.sql("""
                    SELECT covered_from, covered_through
                    FROM market_data.instrument_history_coverage
                    WHERE listing_key = :key AND covered_through >= :from AND covered_from <= :through
                    """).param("key", listingKey).param("from", coveredFrom).param("through", coveredThrough)
                    .query((r, i) -> new CoverageInterval(r.getObject(1, LocalDate.class), r.getObject(2, LocalDate.class)))
                    .list();
            if (!overlapping.isEmpty()) {
                jdbc.sql("""
                        DELETE FROM market_data.instrument_history_coverage
                        WHERE listing_key = :key AND covered_through >= :from AND covered_from <= :through
                        """).param("key", listingKey).param("from", coveredFrom).param("through", coveredThrough).update();
                for (var interval : overlapping) {
                    if (interval.from().isBefore(coveredFrom)) {
                        jdbc.sql("""
                                INSERT INTO market_data.instrument_history_coverage (listing_key, covered_from, covered_through)
                                VALUES (:key, :from, :through)
                                """).param("key", listingKey).param("from", interval.from())
                                .param("through", coveredFrom.minusDays(1)).update();
                    }
                    if (interval.through().isAfter(coveredThrough)) {
                        jdbc.sql("""
                                INSERT INTO market_data.instrument_history_coverage (listing_key, covered_from, covered_through)
                                VALUES (:key, :from, :through)
                                """).param("key", listingKey).param("from", coveredThrough.plusDays(1))
                                .param("through", interval.through()).update();
                    }
                }
            }
        }
        if (!candles.isEmpty()) {
            batch.batchUpdate("""
                    INSERT INTO market_data.instrument_daily_candle (
                        listing_key, trade_date, source, ticker, isin, external_id, instrument_uid, figi,
                        trading_class, instrument_kind, currency, open_price, high_price, low_price, close_price,
                        volume, bond_clean_percent, bond_nominal, bond_accrued, bond_market_date, observed_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (listing_key, trade_date) DO UPDATE SET
                        source = EXCLUDED.source,
                        ticker = EXCLUDED.ticker,
                        isin = EXCLUDED.isin,
                        external_id = EXCLUDED.external_id,
                        instrument_uid = EXCLUDED.instrument_uid,
                        figi = EXCLUDED.figi,
                        trading_class = EXCLUDED.trading_class,
                        instrument_kind = EXCLUDED.instrument_kind,
                        currency = EXCLUDED.currency,
                        open_price = EXCLUDED.open_price,
                        high_price = EXCLUDED.high_price,
                        low_price = EXCLUDED.low_price,
                        close_price = EXCLUDED.close_price,
                        volume = EXCLUDED.volume,
                        bond_clean_percent = EXCLUDED.bond_clean_percent,
                        bond_nominal = EXCLUDED.bond_nominal,
                        bond_accrued = EXCLUDED.bond_accrued,
                        bond_market_date = EXCLUDED.bond_market_date,
                        observed_at = EXCLUDED.observed_at,
                        fetched_at = now()
                    """, candles, 200, (ps, c) -> {
                var id = c.instrument();
                var bond = c.bondPrice();
                ps.setString(1, listingKey);
                ps.setDate(2, Date.valueOf(c.date()));
                ps.setString(3, c.source());
                ps.setString(4, ticker);
                ps.setObject(5, id.isin(), Types.VARCHAR);
                ps.setString(6, id.externalId());
                ps.setObject(7, id.instrumentUid(), Types.VARCHAR);
                ps.setObject(8, id.figi(), Types.VARCHAR);
                ps.setString(9, id.tradingClass());
                ps.setString(10, id.kind());
                ps.setString(11, c.currency());
                ps.setObject(12, c.open(), Types.NUMERIC);
                ps.setObject(13, c.high(), Types.NUMERIC);
                ps.setObject(14, c.low(), Types.NUMERIC);
                ps.setObject(15, c.close(), Types.NUMERIC);
                ps.setObject(16, c.volume(), Types.BIGINT);
                ps.setObject(17, bond == null ? null : bond.cleanPercent(), Types.NUMERIC);
                ps.setObject(18, bond == null ? null : bond.nominal(), Types.NUMERIC);
                ps.setObject(19, bond == null ? null : bond.accruedInterest(), Types.NUMERIC);
                ps.setObject(20, bond == null ? null : bond.marketDate(), Types.DATE);
                ps.setObject(21, c.observedAt() == null ? null : OffsetDateTime.ofInstant(c.observedAt(), ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE);
            });
        }
        LocalDate touchLeft = coveredFrom.minusDays(1);
        LocalDate touchRight = coveredThrough.plusDays(1);
        var overlapping = jdbc.sql("""
                SELECT covered_from, covered_through
                FROM market_data.instrument_history_coverage
                WHERE listing_key = :key AND covered_through >= :left AND covered_from <= :right
                """).param("key", listingKey).param("left", touchLeft).param("right", touchRight)
                .query((r, i) -> new CoverageInterval(r.getObject(1, LocalDate.class), r.getObject(2, LocalDate.class)))
                .list();
        LocalDate mergedFrom = coveredFrom;
        LocalDate mergedThrough = coveredThrough;
        for (var interval : overlapping) {
            if (interval.from().isBefore(mergedFrom)) mergedFrom = interval.from();
            if (interval.through().isAfter(mergedThrough)) mergedThrough = interval.through();
        }
        if (!overlapping.isEmpty()) {
            jdbc.sql("""
                    DELETE FROM market_data.instrument_history_coverage
                    WHERE listing_key = :key AND covered_through >= :left AND covered_from <= :right
                    """).param("key", listingKey).param("left", touchLeft).param("right", touchRight).update();
        }
        jdbc.sql("""
                INSERT INTO market_data.instrument_history_coverage (listing_key, covered_from, covered_through)
                VALUES (:key, :from, :through)
                """).param("key", listingKey).param("from", mergedFrom).param("through", mergedThrough).update();
    }
}
