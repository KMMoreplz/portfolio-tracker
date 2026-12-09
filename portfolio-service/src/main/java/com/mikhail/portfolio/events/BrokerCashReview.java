package com.mikhail.portfolio.events;

import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.OriginalPayment;
import com.mikhail.common.broker.BrokerAcquisition;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import com.mikhail.portfolio.ledger.BrokerLedgerService;
import com.mikhail.portfolio.ledger.BrokerLedgerService.*;
import com.mikhail.portfolio.ledger.LedgerEffectTime;
import com.mikhail.portfolio.ledger.ManualLedgerService.Cash;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** An independent statement binds a precise amount, booking date and stable movement to this exact observation.
 * Feed id, cursor date, and equal amounts do not constitute statement evidence. Caller holds the account import fence. */
final class BrokerCashReview {
    enum Outcome { APPLIED, PENDING, CONFLICT }
    record Result(Outcome outcome, UUID operation) {
        static Result pending() { return new Result(Outcome.PENDING,null); }
        static Result conflict() { return new Result(Outcome.CONFLICT,null); }
    }
    private record Statement(UUID movement,int revision,String action,LocalDate date,String currency,BigDecimal amount) {}
    private record Revision(int revision,String action,LocalDate date,UUID origin,UUID operation,String currency,BigDecimal amount) {}
    private final JdbcClient jdbc;
    private final BrokerLedgerService ledger;
    BrokerCashReview(JdbcClient jdbc,BrokerLedgerService ledger) { this.jdbc=jdbc; this.ledger=ledger; }

    static Optional<OriginalPayment> payment(JsonNode node) {
        var p=node.path("payment"); var currency=p.path("currency"); var u=p.path("units"); var n=p.path("nano");
        if (!currency.isString() || !currency.asText().matches("[A-Za-z]{3}") || !u.isString()
                || !u.asText().matches("-?(0|[1-9][0-9]{0,18})") || !n.isIntegralNumber() || !n.canConvertToInt()) return Optional.empty();
        try {
            var units=Long.parseLong(u.asText()); int nano=n.intValue();
            if (nano<=-1_000_000_000 || nano>=1_000_000_000 || units!=0 && nano!=0 && Long.signum(units)!=Integer.signum(nano)) return Optional.empty();
            var amount=BigDecimal.valueOf(units).add(BigDecimal.valueOf(nano,9)).stripTrailingZeros();
            return Optional.of(new OriginalPayment(currency.asText().toUpperCase(Locale.ROOT),amount.toPlainString()));
        } catch (NumberFormatException incompatible) { return Optional.empty(); }
    }

    Result apply(BrokerAcquisition command,UUID observation,String digest,JsonNode node) {
        long owner=command.scope().ownerId(); UUID account=command.scope().accountId();
        var stmt=jdbc.sql("""
                SELECT movement_id,revision,action,booked_on,currency,amount FROM broker_cash_statement
                WHERE account_id=:account AND evidence_digest=:digest
                """).param("account",account).param("digest",digest).query((r,i) -> new Statement(r.getObject(1,UUID.class),
                        r.getInt(2),r.getString(3),r.getObject(4,LocalDate.class),r.getString(5),r.getBigDecimal(6))).optional();
        if (stmt.isEmpty()) return Result.pending();
        var s=stmt.orElseThrow();
        var sourcePayment=payment(node);
        var kind=switch (node.path("type").asText()) {
            case "OPERATION_TYPE_INPUT" -> CashKind.DEPOSIT;
            case "OPERATION_TYPE_OUTPUT" -> CashKind.WITHDRAWAL;
            default -> null;
        };
        if (kind==null) return Result.pending();
        var state=node.path("state").asText();
        boolean book=s.action().equals("BOOK");
        if (book && !state.equals("OPERATION_STATE_EXECUTED") || !book && !state.equals("OPERATION_STATE_CANCELED")
                || (kind==CashKind.DEPOSIT ? s.amount().signum()<=0 : s.amount().signum()>=0)
                || book && (sourcePayment.isEmpty() || !s.currency().equals(sourcePayment.get().currency())
                                              || s.amount().compareTo(new BigDecimal(sourcePayment.get().amountText()))!=0)) return Result.conflict();
        var same=revision(account,s,false);
        if (same.isPresent()) {
            var existing=same.orElseThrow();
            return compatible(s,existing) ? new Result(Outcome.APPLIED,existing.operation()) : Result.conflict();
        }
        var last=revision(account,s,true).orElse(null);
        if (s.revision()!=(last==null ? 1 : last.revision()+1)) return Result.pending();
        if (!book && (last==null || !last.action().equals("BOOK") || !sameValue(s,last))) return Result.conflict();
        // The stable statement key belongs to broker_cash_revision, not to the source object
        // and must not be injected as an asserted external link on that object.
        var links=List.<com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.ExternalRef>of();
        UUID origin=observation;
        if (book) {
            // Store the independent time assertion as its own evidence; never relabel the cursor timestamp.
            var scope=new BrokerLedgerObservationStore.Scope("T_INVEST",
                    BrokerLedgerObservationStore.Environment.valueOf(command.scope().environment()),command.externalRef());
            String payload="source-sha256="+digest+"\nmovement="+s.movement()+"\nrevision="+s.revision()
                    +"\nbooked="+s.date()+"\namount="+s.amount().toPlainString()+"\ncurrency="+s.currency();
            origin=new BrokerLedgerObservationStore(jdbc).append(owner,account,scope,
                    new BrokerLedgerObservationStore.Input("IndependentCashStatement",command.digest(),"BOOKED",s.date().toString(),
                            "statement-reference/v1",payload.getBytes(StandardCharsets.UTF_8),sourcePayment,Set.of()));
        }
        var evidence=new Evidence(observation,observation,"Independent statement: booking and movement verified",links);
        UUID operation;
        if (book) {
            var cash=new Cash(s.currency(),s.amount(),s.date());
            if (last!=null && last.action().equals("BOOK")) {
                var replacement=new Evidence(UUID.randomUUID(),observation,"Independent statement supersedes the earlier booking",links);
                ledger.cancelConfirmedEffect(owner,account,replacement,last.operation(),Component.CASH,last.origin());
            }
            operation=ledger.confirm(owner,account,evidence,new CashFact(kind,cash),
                    List.of(new Origin(Component.CASH,origin,OriginMode.OBSERVED,"payment",null,null)),
                    Map.of(Component.CASH,LedgerEffectTime.reportDate(LedgerEffectTime.Role.CASH_BOOKING,s.date().toString(),"Independent statement")));
        } else {
            operation=last.operation();
            ledger.cancelConfirmedEffect(owner,account,evidence,operation,Component.CASH,last.origin());
        }
        jdbc.sql("""
                INSERT INTO broker_cash_revision(account_id,movement_id,revision,action,booked_on,evidence_id,operation_id,origin_id,currency,amount)
                VALUES (:account,:movement,:revision,:action,:date,:observation,:operation,:origin,:currency,:amount)
                """).param("account",account).param("movement",s.movement()).param("revision",s.revision()).param("action",s.action())
                .param("date",s.date()).param("observation",observation).param("operation",operation).param("origin",origin).param("currency",s.currency())
                .param("amount",s.amount()).update();
        return new Result(Outcome.APPLIED,operation);
    }

    private Optional<Revision> revision(UUID account,Statement s,boolean last) {
        var stmt=jdbc.sql("""
                SELECT revision,action,booked_on,origin_id,operation_id,currency,amount FROM broker_cash_revision
                WHERE account_id=:account AND movement_id=:movement
                """+(last ? " ORDER BY revision DESC LIMIT 1" : " AND revision=:rev"))
                .param("account",account).param("movement",s.movement());
        if (!last) stmt=stmt.param("rev",s.revision());
        return stmt.query((r,i)->new Revision(r.getInt(1),r.getString(2),r.getObject(3,LocalDate.class),r.getObject(4,UUID.class),
                r.getObject(5,UUID.class),r.getString(6),r.getBigDecimal(7))).optional();
    }
    private static boolean compatible(Statement s,Revision r) { return s.action().equals(r.action()) && sameValue(s,r); }
    private static boolean sameValue(Statement s,Revision r) {
        return s.currency().equals(r.currency()) && s.amount().compareTo(r.amount())==0 && s.date().equals(r.date());
    }
}
