package com.mikhail.portfolio.rebalance;

import com.mikhail.portfolio.analytics.LedgerAnalyticsRepository;
import com.mikhail.portfolio.broker.BrokerConnections;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Проверка готовности брокерского счёта к расчёту ребалансировки:
 * незавершённый или частичный импорт, конфликты и неподтверждённая сверка блокируют расчёт.
 */
@Component
public class RebalanceBrokerImportGuard {

    private static final Set<String> STOPPED_ERROR_STEPS = Set.of(
            "RETRY_BUDGET", "DENIED", "FENCED", "CONFLICT",
            "CURSOR_CYCLE", "CURSOR_REJECTED", "INVALID_RESPONSE", "SOURCE_HTTP");

    private final JdbcClient jdbc;
    private final BrokerConnections brokerConnections;

    public RebalanceBrokerImportGuard(JdbcClient jdbc,
                                      @Autowired(required = false) BrokerConnections brokerConnections) {
        this.jdbc = jdbc;
        this.brokerConnections = brokerConnections;
    }

    public Optional<String> blockReason(long ownerId, UUID accountId, LedgerAnalyticsRepository.Scope scope) {
        if (scope.manual()) {
            return Optional.empty();
        }

        if (brokerConnections != null) {
            var view = brokerConnections.ownerImport(ownerId, accountId, null);
            if (view != null && !"idle".equals(view.status())) {
                if ("running".equals(view.status())) {
                    return Optional.of("broker_import_running");
                }
                if (!"success".equals(view.status())) {
                    return Optional.of("broker_import_partial");
                }
            }
        }

        var jobOpt = jdbc.sql("""
                SELECT j.run_id, j.source_step, j.reviewed_pending, j.reviewed_conflicts,
                       r.status AS run_status, rc.status AS recon_status
                FROM broker_import_job j
                LEFT JOIN broker_import_run r ON r.run_id = j.run_id
                LEFT JOIN broker_import_reconciliation rc ON rc.run_id = j.run_id
                WHERE j.account_id = :account
                ORDER BY j.created_at DESC, j.run_id DESC
                LIMIT 1
                """)
                .param("account", accountId)
                .query((r, i) -> new JobRow(
                        r.getObject(1, UUID.class),
                        r.getString(2),
                        r.getInt(3),
                        r.getInt(4),
                        r.getString(5),
                        r.getString(6)))
                .optional();

        UUID latestRunId;
        if (jobOpt.isPresent()) {
            var job = jobOpt.get();
            latestRunId = job.runId();
            if (STOPPED_ERROR_STEPS.contains(job.sourceStep())) {
                return Optional.of("broker_import_partial");
            }
            if (!"COMPLETE".equals(job.sourceStep())) {
                return Optional.of("broker_import_running");
            }
            if (job.reviewedPending() > 0 || job.reviewedConflicts() > 0) {
                return Optional.of("broker_import_partial");
            }
            if (!("applied".equals(job.runStatus()) || "empty".equals(job.runStatus()))) {
                return Optional.of("broker_import_partial");
            }
            if (!"success".equals(job.reconStatus())) {
                return Optional.of("broker_import_partial");
            }
        } else {
            var runOpt = jdbc.sql("""
                    SELECT r.run_id, r.status, rc.status AS recon_status
                    FROM broker_import_run r
                    LEFT JOIN broker_import_reconciliation rc ON rc.run_id = r.run_id
                    WHERE r.account_id = :account
                    ORDER BY r.generation DESC, r.run_id DESC
                    LIMIT 1
                    """)
                    .param("account", accountId)
                    .query((r, i) -> new RunRow(
                            r.getObject(1, UUID.class),
                            r.getString(2),
                            r.getString(3)))
                    .optional();
            if (runOpt.isEmpty()) {
                return Optional.of("broker_import_partial");
            }
            var run = runOpt.get();
            latestRunId = run.runId();
            if ("pending".equals(run.status())) {
                return Optional.of("broker_import_running");
            }
            if (!("applied".equals(run.status()) || "empty".equals(run.status()))
                    || !"success".equals(run.reconStatus())) {
                return Optional.of("broker_import_partial");
            }
        }

        boolean hasImportConflict = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM broker_import_conflict WHERE run_id = :run)
                """).param("run", latestRunId).query(Boolean.class).single();
        if (hasImportConflict) {
            return Optional.of("broker_import_partial");
        }

        boolean hasUnresolvedDecision = jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM (
                        SELECT DISTINCT ON (d.observation_id) d.status,
                            EXISTS (
                                SELECT 1 FROM ledger_broker_decision r
                                WHERE r.resolves_gap_id = d.id
                            ) AS gap_resolved
                        FROM ledger_broker_decision d
                        WHERE d.ledger_id = :ledger
                        ORDER BY d.observation_id, d.decided_at DESC, d.id DESC
                    ) latest
                    WHERE status IN ('PARTIAL', 'CONFLICT', 'UNSUPPORTED')
                      AND NOT gap_resolved
                )
                """).param("ledger", scope.ledger()).query(Boolean.class).single();
        if (hasUnresolvedDecision) {
            return Optional.of("broker_import_partial");
        }

        return Optional.empty();
    }

    private record JobRow(UUID runId, String sourceStep, int reviewedPending, int reviewedConflicts,
                          String runStatus, String reconStatus) {
    }

    private record RunRow(UUID runId, String status, String reconStatus) {
    }
}
