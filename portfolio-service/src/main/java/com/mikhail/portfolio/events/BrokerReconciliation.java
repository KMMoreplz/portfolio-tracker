package com.mikhail.portfolio.events;

import com.mikhail.common.broker.BrokerAcquisition;
import com.mikhail.portfolio.ledger.BrokerLedgerService;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.UUID;

/** An exact comparison only after delivery, adjudication and independent scope/time/coverage proof. */
public record BrokerReconciliation(String status,String reason,int compared,int mismatches,OffsetDateTime lastSuccess) {
    private record Snapshot(LocalDate day,Instant sourceCut,OffsetDateTime received,boolean covered,boolean aligned,
                            String cash,String positions) {}

    static BrokerReconciliation compare(JdbcClient jdbc,ObjectMapper json,BrokerLedgerService ledger,
                                        BrokerAcquisition command,BrokerImportInbox.OwnerRun job) {
        if (!job.completeScan() || job.reviewPending()>0 || job.conflicts()>0 || job.transportConflict() || job.applied()!=job.observed()) {
            return partial("application_incomplete",0);
        }
        var sample=jdbc.sql("""
                SELECT report_day,source_cut,received_at,coverage_proved,comparable_cut,cash,positions
                FROM broker_import_snapshot WHERE run_id=:run
                """).param("run",job.runId()).query((r,i) -> new Snapshot(r.getObject(1,LocalDate.class),
                        Instant.parse(r.getString(2)),r.getObject(3,OffsetDateTime.class),r.getBoolean(4),r.getBoolean(5),
                        r.getString(6),r.getString(7))).optional().orElse(null);
        if (sample==null || !sample.covered()) return partial("coverage_unproved",0);
        // The local projection includes the entire product day; it cannot represent an intraday cut.
        var close=sample.day().plusDays(1).atStartOfDay(com.mikhail.portfolio.ledger.LedgerEffectTime.REPORT_ZONE)
                .toInstant();
        boolean dayBoundary=sample.sourceCut().equals(close) || sample.sourceCut().equals(close.minusNanos(1));
        if (!sample.aligned() || !dayBoundary || !sample.sourceCut().equals(command.query().to())
                || sample.received().toInstant().isBefore(sample.sourceCut())) {
            return partial("cut_unproved",0);
        }
        long owner=command.scope().ownerId(); UUID account=command.scope().accountId();
        var cash=ledger.cashSnapshot(owner,account,sample.day());
        int checked=0, mismatch=0;
        boolean unknown=false;
        var expectedCash=amounts(json,sample.cash(),"[A-Z]{3}");
        var keys=new HashSet<>(expectedCash.keySet()); keys.addAll(cash.currencies().keySet());
        for (var key:keys) {
            var actual=cash.currencies().get(key);
            if (actual!=null && actual.confirmedTotal()==null) { unknown=true; continue; }
            // The independently proved complete snapshot must include an explicit zero for currencies it compares.
            if (!expectedCash.containsKey(key)) { unknown=true; continue; }
            checked++;
            if (expectedCash.get(key).compareTo(actual==null ? BigDecimal.ZERO : new BigDecimal(actual.confirmedTotal()))!=0) mismatch++;
        }
        var expectedPositions=amounts(json,sample.positions(),"[1-9][0-9]{0,17}");
        var instruments=jdbc.sql("""
                SELECT p.instrument_id FROM ledger_position_fact p JOIN account_ledger l ON l.id=p.ledger_id
                    WHERE l.account_id=:account AND p.effective_date<=:day
                UNION SELECT p.instrument_id FROM ledger_position_opening p JOIN account_ledger l ON l.id=p.ledger_id
                    WHERE l.account_id=:account AND p.as_of<=:day
                """).param("account",account).param("day",sample.day()).query(Long.class).list();
        var ids=new HashSet<String>(expectedPositions.keySet()); instruments.forEach(id -> ids.add(id.toString()));
        for (var id:ids) {
            if (!expectedPositions.containsKey(id)) { unknown=true; continue; }
            var actual=ledger.reconciliationQuantity(owner,account,Long.parseLong(id),sample.day());
            if (actual.isEmpty()) { unknown=true; continue; }
            checked++;
            if (expectedPositions.get(id).compareTo(actual.orElseThrow())!=0) mismatch++;
        }
        if (mismatch>0) return new BrokerReconciliation("conflict","balance_mismatch",checked,mismatch,null);
        if (unknown || checked==0) return partial("balance_unproved",checked);
        return new BrokerReconciliation("success","reconciled",checked,0,null);
    }

    private static Map<String,BigDecimal> amounts(ObjectMapper json,String source,String keyPattern) {
        var result=new HashMap<String,BigDecimal>();
        for (var e:json.readTree(source).properties()) {
            if (!e.getKey().matches(keyPattern) || !e.getValue().isString()
                    || !e.getValue().asText().matches("-?(0|[1-9][0-9]{0,29})([.][0-9]{1,9})?")) {
                throw new IllegalArgumentException("Invalid independent snapshot value");
            }
            result.put(e.getKey(),new BigDecimal(e.getValue().asText()));
        }
        return result;
    }
    private static BrokerReconciliation partial(String reason,int checked) {
        return new BrokerReconciliation("partial",reason,checked,0,null);
    }
}
