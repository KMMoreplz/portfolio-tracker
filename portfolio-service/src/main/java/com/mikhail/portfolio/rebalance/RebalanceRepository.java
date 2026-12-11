package com.mikhail.portfolio.rebalance;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * Хранилище целевых правил ребалансировки по счетам владельца.
 */
@Repository
public class RebalanceRepository {

    private final JdbcClient jdbc;

    public RebalanceRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<RebalanceTargetView> findTarget(long ownerId, UUID accountId) {
        return jdbc.sql("""
                SELECT account_id, equity_percent, bond_percent, deviation_threshold_pp, min_amount_rub, updated_at
                FROM rebalance_target
                WHERE owner_id = :owner AND account_id = :account
                """)
                .param("owner", ownerId)
                .param("account", accountId)
                .query((r, i) -> new RebalanceTargetView(
                        r.getObject(1, UUID.class),
                        true,
                        r.getInt(2),
                        r.getInt(3),
                        r.getBigDecimal(4),
                        r.getBigDecimal(5),
                        r.getObject(6, OffsetDateTime.class).toInstant()))
                .optional();
    }

    public RebalanceTargetView upsertTarget(long ownerId, UUID accountId, int equityPercent, int bondPercent,
                                            BigDecimal deviationThresholdPp, BigDecimal minAmountRub) {
        return jdbc.sql("""
                INSERT INTO rebalance_target (
                    account_id, owner_id, equity_percent, bond_percent, deviation_threshold_pp, min_amount_rub, updated_at
                )
                VALUES (:account, :owner, :equity, :bond, :threshold, :minAmount, now())
                ON CONFLICT (account_id) DO UPDATE SET
                    equity_percent = EXCLUDED.equity_percent,
                    bond_percent = EXCLUDED.bond_percent,
                    deviation_threshold_pp = EXCLUDED.deviation_threshold_pp,
                    min_amount_rub = EXCLUDED.min_amount_rub,
                    updated_at = now()
                WHERE rebalance_target.owner_id = EXCLUDED.owner_id
                RETURNING account_id, equity_percent, bond_percent, deviation_threshold_pp, min_amount_rub, updated_at
                """)
                .param("account", accountId)
                .param("owner", ownerId)
                .param("equity", equityPercent)
                .param("bond", bondPercent)
                .param("threshold", deviationThresholdPp)
                .param("minAmount", minAmountRub)
                .query((r, i) -> new RebalanceTargetView(
                        r.getObject(1, UUID.class),
                        true,
                        r.getInt(2),
                        r.getInt(3),
                        r.getBigDecimal(4),
                        r.getBigDecimal(5),
                        r.getObject(6, OffsetDateTime.class).toInstant()))
                .single();
    }
}
