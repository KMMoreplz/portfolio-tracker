package com.mikhail.marketdata.reference;

import com.mikhail.common.marketdata.McftrHistory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** Durable PostgreSQL store and coverage tracker for MCFTR daily closes. */
@Repository
class McftrHistoryRepository {
    record CoverageInterval(LocalDate from, LocalDate through) {}

    private final JdbcClient jdbc;
    private final JdbcTemplate batch;

    McftrHistoryRepository(JdbcClient jdbc, JdbcTemplate batch) {
        this.jdbc = jdbc;
        this.batch = batch;
    }

    boolean isCovered(LocalDate from, LocalDate through) {
        return jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM market_data.mcftr_history_coverage
                    WHERE covered_from <= :from AND covered_through >= :through
                )
                """).param("from", from).param("through", through).query(Boolean.class).single();
    }

    List<CoverageInterval> missingRanges(LocalDate from, LocalDate through) {
        var covered = jdbc.sql("""
                SELECT covered_from, covered_through
                FROM market_data.mcftr_history_coverage
                WHERE covered_through >= :from AND covered_from <= :through
                ORDER BY covered_from
                """).param("from", from).param("through", through)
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

    List<McftrHistory.Point> findPoints(LocalDate from, LocalDate through) {
        return jdbc.sql("""
                SELECT trade_date, close_points
                FROM market_data.mcftr_daily_close
                WHERE trade_date BETWEEN :from AND :through
                ORDER BY trade_date
                """).param("from", from).param("through", through)
                .query((r, i) -> new McftrHistory.Point(
                        r.getObject(1, LocalDate.class),
                        r.getBigDecimal(2).stripTrailingZeros().toPlainString()))
                .list();
    }

    void saveCoverageAndPoints(LocalDate coveredFrom, LocalDate coveredThrough, List<McftrIssSupport.ParsedRow> points) {
        if (!points.isEmpty()) {
            batch.batchUpdate("""
                    INSERT INTO market_data.mcftr_daily_close (trade_date, close_points, board_id, currency_id)
                    VALUES (?, ?, 'RTSI', 'RUB')
                    ON CONFLICT (trade_date) DO UPDATE
                    SET close_points = EXCLUDED.close_points, fetched_at = now()
                    """, points, 200, (ps, row) -> {
                ps.setDate(1, Date.valueOf(row.date()));
                ps.setBigDecimal(2, row.close());
            });
        }
        LocalDate touchLeft = coveredFrom.minusDays(1);
        LocalDate touchRight = coveredThrough.plusDays(1);
        var overlapping = jdbc.sql("""
                SELECT covered_from, covered_through
                FROM market_data.mcftr_history_coverage
                WHERE covered_through >= :left AND covered_from <= :right
                """).param("left", touchLeft).param("right", touchRight)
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
                    DELETE FROM market_data.mcftr_history_coverage
                    WHERE covered_through >= :left AND covered_from <= :right
                    """).param("left", touchLeft).param("right", touchRight).update();
        }
        jdbc.sql("""
                INSERT INTO market_data.mcftr_history_coverage (covered_from, covered_through)
                VALUES (:from, :through)
                """).param("from", mergedFrom).param("through", mergedThrough).update();
    }

    void replaceCoverageAndPoints(LocalDate replaceFrom, LocalDate replaceThrough, List<McftrIssSupport.ParsedRow> points) {
        jdbc.sql("""
                DELETE FROM market_data.mcftr_daily_close
                WHERE trade_date BETWEEN :from AND :through
                """).param("from", replaceFrom).param("through", replaceThrough).update();
        var overlapping = jdbc.sql("""
                SELECT covered_from, covered_through
                FROM market_data.mcftr_history_coverage
                WHERE covered_through >= :from AND covered_from <= :through
                """).param("from", replaceFrom).param("through", replaceThrough)
                .query((r, i) -> new CoverageInterval(r.getObject(1, LocalDate.class), r.getObject(2, LocalDate.class)))
                .list();
        if (!overlapping.isEmpty()) {
            jdbc.sql("""
                    DELETE FROM market_data.mcftr_history_coverage
                    WHERE covered_through >= :from AND covered_from <= :through
                    """).param("from", replaceFrom).param("through", replaceThrough).update();
            for (var interval : overlapping) {
                if (interval.from().isBefore(replaceFrom)) {
                    jdbc.sql("INSERT INTO market_data.mcftr_history_coverage (covered_from, covered_through) VALUES (:from, :through)")
                            .param("from", interval.from()).param("through", replaceFrom.minusDays(1)).update();
                }
                if (interval.through().isAfter(replaceThrough)) {
                    jdbc.sql("INSERT INTO market_data.mcftr_history_coverage (covered_from, covered_through) VALUES (:from, :through)")
                            .param("from", replaceThrough.plusDays(1)).param("through", interval.through()).update();
                }
            }
        }
        saveCoverageAndPoints(replaceFrom, replaceThrough, points);
    }
}
