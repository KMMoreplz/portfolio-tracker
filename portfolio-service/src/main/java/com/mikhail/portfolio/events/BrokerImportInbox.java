package com.mikhail.portfolio.events;

import com.mikhail.common.broker.BrokerAcquisition;
import com.mikhail.portfolio.broker.BrokerAuthority;
import com.mikhail.portfolio.broker.BrokerConnectionRuntime;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import com.mikhail.common.events.BrokerImportV1;
import com.mikhail.events.ImportDigests;
import com.mikhail.events.Inbox;
import com.mikhail.events.KafkaInboxPoller;
import com.mikhail.events.Outbox;
import com.mikhail.portfolio.ledger.BrokerLedgerService;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore;
import java.util.HexFormat;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import com.mikhail.portfolio.ledger.LedgerEffectTime;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.util.Objects;
import java.util.UUID;

@Service
public class BrokerImportInbox {
    private record Authority(UUID run,long generation,String context,String mode,boolean active) {}
    private record Run(String status,String terminal) {}
    private final JdbcClient jdbc;
    private final Inbox inbox;
    private final Outbox outbox;
    private final ObjectMapper json;
    private final ObjectReader parser;
    private final TransactionTemplate tx;
    private final BrokerLedgerService ledger;
    private final BrokerLedgerObservationStore evidenceStore;
    private final java.util.function.Supplier<BrokerAuthority> connectorAuthority;

    public BrokerImportInbox(JdbcClient jdbc,ObjectMapper json,TransactionTemplate tx,BrokerLedgerService ledger) {
        this(jdbc,json,tx,ledger,() -> null);
    }

    @Autowired public BrokerImportInbox(JdbcClient jdbc,ObjectMapper json,TransactionTemplate tx,BrokerLedgerService ledger,
                                        ObjectProvider<BrokerConnectionRuntime> connector) {
        this(jdbc,json,tx,ledger,() -> {
            var runtime=connector.getIfAvailable();
            return runtime==null ? null : runtime.authority();
        });
    }

    public BrokerImportInbox(JdbcClient jdbc,ObjectMapper json,TransactionTemplate tx,BrokerLedgerService ledger,
                             java.util.function.Supplier<BrokerAuthority> connectorAuthority) {
        this.jdbc=jdbc; this.json=json; this.tx=tx; this.ledger=ledger; this.connectorAuthority=connectorAuthority;
        this.evidenceStore=new BrokerLedgerObservationStore(jdbc);
        this.inbox=new Inbox(jdbc,"broker_import_inbox"); this.outbox=new Outbox(jdbc,"portfolio_outbox");
        this.parser=json.readerFor(BrokerImportV1.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .with(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION);
    }

    /** Local trusted coordinator only. No broker or HTTP payload can grant itself authority. */
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public boolean authorize(long owner,UUID account,UUID run,long generation,String context,String mode) {
        return authorize(owner,account,run,generation,context,mode,false);
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public boolean authorizeAcquisition(BrokerAcquisition command) {
        return authorize(command.scope().ownerId(),command.scope().accountId(),command.runId(),command.attempt(),
                command.digest(),BrokerAcquisition.MODE,true);
    }

    private boolean authorize(long owner,UUID account,UUID run,long generation,String context,String mode,boolean acquisition) {
        if (owner<=0 || account==null || run==null || generation<1 || generation>BrokerImportV1.MAX_GENERATION || !BrokerImportV1.hex(context)
                || mode==null || !java.util.Set.of("bootstrap","live","replay").contains(mode)) throw new IllegalArgumentException("Invalid scope");
        var eligible=jdbc.sql("""
                SELECT EXISTS(SELECT FROM ledger_account a JOIN account_ledger l ON l.account_id=a.id
                    JOIN ledger_broker_scope s ON s.ledger_id=l.id WHERE a.id=:account AND a.owner_id=:owner AND a.mode='BROKER')
                """).param("account",account).param("owner",owner).query(Boolean.class).single();
        if (!eligible) return false;
        // Serialize the generation fence even when a new account has no authority row yet.
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .param("key","portfolio:import-account:"+account).query((r,i) -> true).single();
        var current=jdbc.sql("SELECT generation FROM broker_import_authority WHERE account_id=:account FOR UPDATE")
                .param("account",account).query(Long.class).optional();
        if (current.isPresent() && generation<=current.get()) {
            return acquisition && generation==current.get() && acquisition(run) && jdbc.sql("""
                    SELECT EXISTS(SELECT FROM broker_import_authority WHERE account_id=:account AND run_id=:run
                        AND context_digest=:context AND mode=:mode AND active)
                    """).param("account",account).param("run",run).param("context",context).param("mode",mode)
                    .query(Boolean.class).single();
        }
        // The global unique constraint arbitrates the same run ID across distinct accounts.
        if (jdbc.sql("""
                INSERT INTO broker_import_run_identity(run_id,account_id,generation) VALUES(:run,:account,:gen)
                ON CONFLICT DO NOTHING
                """).param("run",run).param("account",account).param("gen",generation).update()==0) return false;
        int changed=jdbc.sql("""
                INSERT INTO broker_import_authority AS prior (account_id,run_id,generation,context_digest,mode,active)
                VALUES(:account,:run,:gen,:context,:mode,true) ON CONFLICT(account_id) DO UPDATE
                   SET run_id=EXCLUDED.run_id,generation=EXCLUDED.generation,context_digest=EXCLUDED.context_digest,mode=EXCLUDED.mode,active=true
                 WHERE EXCLUDED.generation>prior.generation AND EXCLUDED.run_id<>prior.run_id
                """).param("account",account).param("run",run).param("gen",generation).param("context",context).param("mode",mode).update();
        if (changed!=1) throw new IllegalStateException("Import authority did not advance after reserving identity");
        if (acquisition) jdbc.sql("INSERT INTO broker_acquisition_ingress(run_id) VALUES (:run)").param("run",run).update();
        return true;
    }

    @Transactional
    public boolean revoke(long owner,UUID account,UUID run) {
        return jdbc.sql("""
                UPDATE broker_import_authority AS a SET active=false WHERE a.account_id=:account AND a.run_id=:run AND a.active
                    AND EXISTS (SELECT FROM ledger_account l WHERE l.id=a.account_id AND l.owner_id=:owner)
                """).param("account",account).param("run",run).param("owner",owner).update()==1;
    }

    public KafkaInboxPoller.Disposition record(ConsumerRecord<String,String> entry) {
        var rejected=KafkaInboxPoller.Disposition.REJECTED;
        BrokerImportV1 event;
        try {
            if (entry.value()==null || entry.value().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>BrokerImportV1.MAX_WIRE_BYTES) return rejected;
            event=parser.readValue(entry.value());
            if (event==null || !event.shape(entry.topic()) || !event.key().equals(entry.key())
                    || !event.eventId().equals(KafkaInboxPoller.eventId(entry))) return rejected;
            var digest=BrokerImportV1.PAGE.equals(entry.topic())
                    ? ImportDigests.page(event.contextDigest(),event.sequence(),event.previousDigest(),event.lastPage(),event.observations())
                    : BrokerImportV1.TERMINAL.equals(entry.topic())
                        ? terminalDigest(event)
                        : ImportDigests.conflict(event.contextDigest());
            if (!digest.equals(event.digest())) return rejected;
        } catch (JacksonException | IllegalArgumentException invalid) { return rejected; }
        if (!acquisition(event.runId())) return tx.execute(status -> persist(entry,event,false));
        var live=connectorAuthority.get();
        if (live==null) throw new IllegalStateException("Connector authority is unavailable");
        return live.withinImport(event.accountId(),event.runId(),event.generation(),event.contextDigest(),rejected,
                () -> tx.execute(status -> persist(entry,event,true)));
    }

    public long generationFloor(long owner, UUID account) {
        return jdbc.sql("""
                SELECT coalesce(a.generation,0) FROM ledger_account l LEFT JOIN broker_import_authority a ON a.account_id=l.id
                WHERE l.id=:account AND l.owner_id=:owner AND l.mode='BROKER'
                """).param("account",account).param("owner",owner).query(Long.class).optional().orElse(-1L);
    }

    public boolean registerOwnerJob(BrokerAcquisition command) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (!authorize(command.scope().ownerId(),command.scope().accountId(),command.runId(),command.attempt(),
                    command.digest(),BrokerAcquisition.MODE,true)) return false;
            jdbc.sql("""
                    INSERT INTO broker_import_job(run_id,account_id,source_environment,source_ref)
                    VALUES (:run,:account,:environment,:ref) ON CONFLICT DO NOTHING
                    """).param("run",command.runId()).param("account",command.scope().accountId())
                    .param("environment",command.sourceOnly() ? command.scope().environment() : null)
                    .param("ref",command.sourceOnly() ? command.externalRef() : null).update();
            return true;
        }));
    }

    public record OwnerRun(UUID runId,String sourceStep,int reviewed,int reviewPending,int conflicts,int retries,boolean waiting,
                           long received,long observed,long applied,Integer terminalPages,boolean transportConflict) {
        public boolean completeScan() { return terminalPages!=null && received==terminalPages && reviewed==terminalPages; }
    }

    public Optional<OwnerRun> ownerRun(long owner,UUID account,UUID run) {
        return ownerRun(owner,account,run,null,null,false);
    }

    public Optional<OwnerRun> sourceRun(long owner,UUID account,UUID run,String environment,String ref) {
        return ownerRun(owner,account,run,environment,ref,true);
    }


    private Optional<OwnerRun> ownerRun(long owner,UUID account,UUID run,String environment,String ref,boolean filterSource) {
        return jdbc.sql("""
                SELECT j.run_id,j.source_step,j.reviewed_through,j.reviewed_pending,j.reviewed_conflicts,j.retry_count,j.retry_at>clock_timestamp(),
                       p.received,p.observed,applied.c,CASE WHEN r.terminal_payload IS NULL THEN NULL
                           ELSE (CAST(r.terminal_payload AS jsonb)->>'sequence')::int END,r.status='conflict'
                FROM broker_import_job j JOIN ledger_account a ON a.id=j.account_id
                LEFT JOIN broker_import_run r USING(run_id)
                CROSS JOIN LATERAL (SELECT count(*) received,
                    coalesce(sum(jsonb_array_length(CAST(payload AS jsonb)->'observations')),0) observed
                    FROM broker_import_page p WHERE p.run_id=j.run_id) p
                CROSS JOIN LATERAL (SELECT count(*) c FROM broker_import_application f WHERE f.run_id=j.run_id) applied
                WHERE j.account_id=:account AND a.owner_id=:owner AND (CAST(:run AS uuid) IS NULL OR j.run_id=:run)
                  AND (NOT :filterSource OR (j.source_environment IS NOT DISTINCT FROM :environment
                                            AND j.source_ref IS NOT DISTINCT FROM :ref))
                ORDER BY j.created_at DESC,j.run_id DESC LIMIT 1
                """).param("run",run,java.sql.Types.OTHER).param("account",account).param("owner",owner)
                .param("filterSource",filterSource).param("environment",environment).param("ref",ref)
                .query((row,i) -> new OwnerRun(row.getObject(1,UUID.class),row.getString(2),row.getInt(3),row.getInt(4),row.getInt(5),
                        row.getInt(6),row.getBoolean(7),row.getLong(8),row.getLong(9),row.getLong(10),row.getObject(11,Integer.class),row.getBoolean(12))).optional();
    }

    public Optional<BrokerReconciliation> reconcile(BrokerAcquisition command,OwnerRun job) {
        var live=connectorAuthority.get();
        if (live==null || ledger==null || command.sourceOnly()) return Optional.empty();
        return live.withinImport(command.scope().accountId(),command.runId(),command.attempt(),command.digest(),Optional.empty(),
                () -> {
                    var compareTx=new TransactionTemplate(tx.getTransactionManager());
                    compareTx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
                    return compareTx.execute(st -> {
                        var fence=jdbc.sql("SELECT run_id FROM broker_import_authority WHERE account_id=:account FOR UPDATE")
                                .param("account",command.scope().accountId()).query(UUID.class).optional();
                        if (fence.isEmpty() || !fence.orElseThrow().equals(command.runId())) return Optional.empty();
                        var fresh=ownerRun(command.scope().ownerId(),command.scope().accountId(),job.runId()).orElseThrow();
                        var result=BrokerReconciliation.compare(jdbc,json,ledger,command,fresh);
                        return Optional.of(jdbc.sql("""
                                INSERT INTO broker_import_reconciliation AS prev(run_id,status,reason,compared,mismatches,last_success)
                                VALUES (:run,:status,:reason,:compared,:mismatches,CASE WHEN :status='success' THEN clock_timestamp() END)
                                ON CONFLICT (run_id) DO UPDATE SET status=EXCLUDED.status,reason=EXCLUDED.reason,
                                  compared=EXCLUDED.compared,mismatches=EXCLUDED.mismatches,checked_at=clock_timestamp(),
                                  last_success=coalesce(EXCLUDED.last_success,prev.last_success)
                                RETURNING status,reason,compared,mismatches,last_success
                                """).param("run",job.runId()).param("status",result.status()).param("reason",result.reason())
                                .param("compared",result.compared()).param("mismatches",result.mismatches())
                                .query((r,i) -> new BrokerReconciliation(r.getString(1),r.getString(2),r.getInt(3),r.getInt(4),
                                        r.getObject(5,java.time.OffsetDateTime.class))).single());
                    });
                });
    }

    public Optional<BrokerReconciliation> savedReconciliation(UUID run) {
        return jdbc.sql("SELECT status,reason,compared,mismatches,last_success FROM broker_import_reconciliation WHERE run_id=:run")
                .param("run",run).query((r,i) -> new BrokerReconciliation(r.getString(1),r.getString(2),r.getInt(3),r.getInt(4),
                        r.getObject(5,java.time.OffsetDateTime.class))).optional();
    }

    public record ImportedObservation(UUID id, String type, String sourceStatus, String sourceTime,
                                      String figi, String ticker, String instrumentName,
                                      String quantity, String unitPrice, String priceCurrency,
                                      String paymentAmount, String paymentCurrency, boolean applied) {}

    public record ImportedObservations(List<ImportedObservation> items, boolean hasMore,
                                       long total, long executed, long canceled, long filtered) {
        public ImportedObservations(List<ImportedObservation> items, boolean hasMore) {
            this(items, hasMore, items.size(), 0, 0, items.size());
        }
    }

    public record HistoryFilter(java.time.Instant from, java.time.Instant to,
                                String type, String instrument, String status, UUID operationId) {
        public HistoryFilter(java.time.Instant from, java.time.Instant to, String type, String instrument, String status) {
            this(from, to, type, instrument, status, null);
        }
        public static HistoryFilter all() { return new HistoryFilter(null, null, null, null, null); }
    }

    public record SourceCalendarItem(UUID id, String day, String type, String ticker, String instrumentName,
                                     String amount, String currency, String figi) {}
    public record SourceCalendarTotal(String type, String currency, String amount) {}
    public record SourceCalendar(String month, List<SourceCalendarItem> payments, List<SourceCalendarItem> taxes,
                                 List<SourceCalendarTotal> totals, List<SourceCalendarTotal> allHistoryTaxTotals,
                                 java.time.OffsetDateTime lastSynchronization) {}

    public ImportedObservations legacyHistory(long owner,UUID account,int offset,int limit) {
        var rows=jdbc.sql("""
                SELECT o.id,o.payload,o.original_payment_text,o.original_payment_currency,
                       EXISTS(SELECT FROM broker_import_application f WHERE f.observation_id=o.id) AS applied
                FROM ledger_broker_observation o JOIN account_ledger l ON l.id=o.ledger_id
                JOIN ledger_account a ON a.id=l.account_id
                WHERE a.id=:account AND a.owner_id=:owner AND a.mode='BROKER'
                  AND EXISTS(SELECT FROM broker_import_evidence e WHERE e.observation_id=o.id)
                ORDER BY o.received_at DESC,o.id DESC OFFSET :offset LIMIT :fetch
                """).param("account",account).param("owner",owner).param("offset",offset).param("fetch",limit+1)
                .query((r,i) -> observation(r.getObject("id",UUID.class),json.readTree(r.getBytes("payload")),
                        r.getString("original_payment_text"),r.getString("original_payment_currency"),r.getBoolean("applied"))).list();
        return new ImportedObservations(List.copyOf(rows.subList(0,Math.min(rows.size(),limit))),rows.size()>limit);
    }

    public ImportedObservations sourceHistory(long owner,UUID account,String environment,String ref,int offset,int limit) {
        return sourceHistory(owner,account,environment,ref,offset,limit,HistoryFilter.all());
    }

    public ImportedObservations sourceHistory(long owner,UUID account,String environment,String ref,int offset,int limit,
                                               HistoryFilter filter) {
        var all=readSourceHistory(owner,account,environment,ref);
        long executed=all.stream().filter(row -> "OPERATION_STATE_EXECUTED".equals(row.sourceStatus())).count();
        long canceled=all.stream().filter(row -> "OPERATION_STATE_CANCELED".equals(row.sourceStatus())).count();
        var rows=all.stream().filter(row -> matches(row,filter)).toList();
        int from=Math.min(offset,rows.size());
        int through=Math.min(from+limit,rows.size());
        return new ImportedObservations(List.copyOf(rows.subList(from,through)),through<rows.size(),
                all.size(),executed,canceled,rows.size());
    }

    public SourceCalendar sourceCalendar(long owner,UUID account,String environment,String ref,java.time.YearMonth requested) {
        var all=readSourceHistory(owner,account,environment,ref);
        var zone=com.mikhail.common.marketdata.MarketCalendar.MOSCOW;
        var month=requested;
        if (month==null) {
            month=all.stream().filter(row -> calendarType(row.type()) && "OPERATION_STATE_EXECUTED".equals(row.sourceStatus()))
                    .map(row -> operationInstant(row.sourceTime()))
                    .filter(Objects::nonNull).max(java.util.Comparator.naturalOrder())
                    .map(instant -> java.time.YearMonth.from(instant.atZone(zone)))
                    .orElseGet(() -> java.time.YearMonth.now(zone));
        }
        var payments=new java.util.ArrayList<SourceCalendarItem>();
        var taxes=new java.util.ArrayList<SourceCalendarItem>();
        var totals=new java.util.TreeMap<String,java.math.BigDecimal>();
        var allHistoryTaxes=new java.util.TreeMap<String,java.math.BigDecimal>();
        for (var row:all) {
            if (!calendarType(row.type()) || !"OPERATION_STATE_EXECUTED".equals(row.sourceStatus())) continue;
            if ("OPERATION_TYPE_DIVIDEND_TAX".equals(row.type()) && row.paymentAmount()!=null && row.paymentCurrency()!=null) {
                allHistoryTaxes.merge(row.paymentCurrency(),new java.math.BigDecimal(row.paymentAmount()),java.math.BigDecimal::add);
            }
            var instant=operationInstant(row.sourceTime());
            if (instant==null || !month.equals(java.time.YearMonth.from(instant.atZone(zone)))) continue;
            var item=new SourceCalendarItem(row.id(),instant.atZone(zone).toLocalDate().toString(),row.type(),
                    row.ticker(),row.instrumentName(),row.paymentAmount(),row.paymentCurrency(),row.figi());
            if ("OPERATION_TYPE_DIVIDEND_TAX".equals(row.type())) taxes.add(item); else payments.add(item);
            if (row.paymentAmount()!=null && row.paymentCurrency()!=null) {
                totals.merge(row.type()+"\n"+row.paymentCurrency(),new java.math.BigDecimal(row.paymentAmount()),java.math.BigDecimal::add);
            }
        }
        var totalRows=totals.entrySet().stream().map(entry -> {
            var key=entry.getKey().split("\\n",2);
            return new SourceCalendarTotal(key[0],key[1],entry.getValue().stripTrailingZeros().toPlainString());
        }).toList();
        var allHistoryTaxRows=allHistoryTaxes.entrySet().stream().map(entry ->
                new SourceCalendarTotal("OPERATION_TYPE_DIVIDEND_TAX",entry.getKey(),
                        entry.getValue().stripTrailingZeros().toPlainString())).toList();
        return new SourceCalendar(month.toString(),List.copyOf(payments),List.copyOf(taxes),totalRows,allHistoryTaxRows,
                lastSynchronization(account,environment,ref));
    }

    private static boolean calendarType(String type) {
        return "OPERATION_TYPE_DIVIDEND".equals(type) || "OPERATION_TYPE_COUPON".equals(type)
                || "OPERATION_TYPE_DIVIDEND_TAX".equals(type);
    }

    private record SourceRow(ImportedObservation observation,String identity) {}

    /** Денежная величина источника в его собственной валюте; не рублёвая оценка. */
    public record SourceMoney(String amount,String currency) {}

    /**
     * Полная запись сохранённого наблюдения источника для аналитики: тип, статус, время, количество,
     * цена, денежный эффект и отдельная комиссия. Наружу не отдаётся — только безопасные DTO аналитики.
     */
    public record SourceFact(UUID id,String type,String state,String time,String figi,String ticker,
                             String instrumentName,String instrumentType,String quantity,String quantityExecuted,
                             SourceMoney price,SourceMoney payment,SourceMoney commission) {}

    private record SourceFactRow(SourceFact fact,String identity) {}

    /**
     * Все сохранённые наблюдения выбранного источника без пагинации, с дедупликацией по экономической
     * идентичности (курсор — транспортное состояние, не часть идентичности).
     */
    public List<SourceFact> sourceFacts(long owner,UUID account,String environment,String ref) {
        var rows=jdbc.sql("""
                SELECT o.id,o.payload FROM broker_source_observation o JOIN ledger_account a ON a.id=o.account_id
                WHERE a.id=:account AND a.owner_id=:owner AND a.mode='BROKER' AND o.environment=:environment AND o.source_ref=:ref
                ORDER BY o.id
                """).param("account",account).param("owner",owner).param("environment",environment).param("ref",ref)
                .query((r,i) -> {
                    var source=json.readTree(r.getBytes("payload"));
                    var normalized=(tools.jackson.databind.node.ObjectNode)source.deepCopy();
                    normalized.remove("cursor");
                    return new SourceFactRow(sourceFact(r.getObject("id",UUID.class),source),
                            json.writeValueAsString(normalized));
                }).list();
        var unique=new java.util.LinkedHashMap<String,SourceFact>();
        for (var row:rows) unique.putIfAbsent(row.identity(),row.fact());
        return unique.values().stream().sorted((left,right) -> {
            var a=operationInstant(left.time()); var b=operationInstant(right.time());
            int byTime=a==null ? (b==null ? 0 : 1) : b==null ? -1 : a.compareTo(b);
            return byTime!=0 ? byTime : left.id().compareTo(right.id());
        }).toList();
    }

    private static SourceFact sourceFact(UUID id,tools.jackson.databind.JsonNode source) {
        var price=moneyField(source,"price");
        var payment=moneyField(source,"payment");
        var commission=moneyField(source,"commission");
        return new SourceFact(id,
                summaryField(source,"type","[A-Z0-9_]{1,100}"),
                summaryField(source,"state","[A-Z0-9_]{1,100}"),
                summaryField(source,"date","[0-9TtZz+:.\\-]{1,64}"),
                summaryField(source,"figi","[A-Z0-9]{1,24}"),
                summaryField(source,"ticker","[A-Za-z0-9._+&-]{1,64}"),
                firstText(source,"instrumentName","name"),
                summaryField(source,"instrumentType","[A-Za-z0-9._-]{1,32}"),
                decimalField(source.path("quantity")),
                decimalField(source.path("quantityExecuted")),
                price==null ? null : new SourceMoney(price.amountText(),price.currency()),
                payment==null ? null : new SourceMoney(payment.amountText(),payment.currency()),
                commission==null ? null : new SourceMoney(commission.amountText(),commission.currency()));
    }

    private List<ImportedObservation> readSourceHistory(long owner,UUID account,String environment,String ref) {
        var rows=jdbc.sql("""
                SELECT o.id,o.payload FROM broker_source_observation o JOIN ledger_account a ON a.id=o.account_id
                WHERE a.id=:account AND a.owner_id=:owner AND a.mode='BROKER' AND o.environment=:environment AND o.source_ref=:ref
                ORDER BY o.id
                """).param("account",account).param("owner",owner).param("environment",environment).param("ref",ref)
                .query((r,i) -> {
                    var bytes=r.getBytes("payload");
                    var source=json.readTree(bytes);
                    var payment=BrokerCashReview.payment(source).orElse(null);
                    var row=observation(r.getObject("id",UUID.class),source,payment==null ? null : payment.amountText(),
                            payment==null ? null : payment.currency(),false);
                    // Cursor is transport state, not economic identity. Keep every other source field significant.
                    var normalized=(tools.jackson.databind.node.ObjectNode)source.deepCopy();
                    normalized.remove("cursor");
                    return new SourceRow(row,json.writeValueAsString(normalized));
                }).list();
        var unique=new java.util.LinkedHashMap<String,ImportedObservation>();
        for (var row:rows) unique.putIfAbsent(row.identity(),row.observation());
        return unique.values().stream().sorted((left,right) -> {
            var a=operationInstant(left.sourceTime()); var b=operationInstant(right.sourceTime());
            int byTime=a==null ? (b==null ? 0 : 1) : b==null ? -1 : b.compareTo(a);
            return byTime!=0 ? byTime : right.id().compareTo(left.id());
        }).toList();
    }

    private static boolean matches(ImportedObservation row,HistoryFilter filter) {
        if (filter.operationId()!=null && !filter.operationId().equals(row.id())) return false;
        var instant=operationInstant(row.sourceTime());
        if (filter.from()!=null && (instant==null || instant.isBefore(filter.from()))) return false;
        if (filter.to()!=null && (instant==null || !instant.isBefore(filter.to()))) return false;
        if (filter.type()!=null && !filter.type().equals(row.type())) return false;
        if (filter.status()!=null && !filter.status().equals(row.sourceStatus())) return false;
        if (filter.instrument()!=null) {
            var needle=filter.instrument().toLowerCase(java.util.Locale.ROOT);
            if (java.util.stream.Stream.of(row.ticker(),row.instrumentName(),row.figi()).filter(Objects::nonNull)
                    .noneMatch(value -> value.toLowerCase(java.util.Locale.ROOT).contains(needle))) return false;
        }
        return true;
    }

    private static java.time.Instant operationInstant(String value) {
        if (value==null) return null;
        try { return java.time.OffsetDateTime.parse(value).toInstant(); }
        catch (java.time.format.DateTimeParseException invalid) { return null; }
    }

    public java.time.OffsetDateTime lastSynchronization(UUID account,String environment,String ref) {
        return jdbc.sql("""
                SELECT synchronized_at FROM broker_import_job WHERE account_id=:account AND source_environment=:environment
                  AND source_ref=:ref AND synchronized_at IS NOT NULL ORDER BY synchronized_at DESC LIMIT 1
                """).param("account",account).param("environment",environment).param("ref",ref)
                .query(java.time.OffsetDateTime.class).optional().orElse(null);
    }

    public Optional<ImportedObservations> importedObservations(long owner, UUID account, UUID run, int offset, int limit) {
        var owned = jdbc.sql("""
                SELECT EXISTS(SELECT FROM broker_import_run r JOIN broker_acquisition_ingress k USING(run_id)
                  JOIN ledger_account a ON a.id=r.account_id WHERE r.run_id=:run AND a.id=:account AND a.owner_id=:owner)
                """).param("run",run).param("account",account).param("owner",owner).query(Boolean.class).single();
        if (!owned) return Optional.empty();
        var rows = jdbc.sql("""
                SELECT o.id,o.source_status,o.source_time_text,o.original_payment_text,o.original_payment_currency,o.payload,
                       EXISTS(SELECT FROM broker_import_application f WHERE f.run_id=e.run_id
                                AND f.sequence=e.sequence AND f.observation_id=e.observation_id) AS applied
                FROM broker_import_evidence e JOIN ledger_broker_observation o ON o.id=e.observation_id
                JOIN account_ledger l ON l.id=o.ledger_id JOIN ledger_account a ON a.id=l.account_id
                WHERE e.run_id=:run AND a.id=:account AND a.owner_id=:owner
                ORDER BY e.sequence,e.source_observation_id OFFSET :offset LIMIT :fetch
                """).param("run",run).param("account",account).param("owner",owner).param("offset",offset).param("fetch",limit+1)
                .query((r,i) -> {
                    var source = json.readTree(r.getBytes("payload"));
                    return observation(r.getObject("id",UUID.class),source,r.getString("original_payment_text"),
                            r.getString("original_payment_currency"),r.getBoolean("applied"));
                }).list();
        return Optional.of(new ImportedObservations(List.copyOf(rows.subList(0,Math.min(rows.size(),limit))), rows.size()>limit));
    }

    private static ImportedObservation observation(UUID id,tools.jackson.databind.JsonNode source,String amount,String currency,boolean applied) {
        var price=moneyField(source,"price");
        return new ImportedObservation(id,summaryField(source,"type","[A-Z0-9_]{1,100}"),
                summaryField(source,"state","[A-Z0-9_]{1,100}"),summaryField(source,"date","[0-9TtZz+:.\\-]{1,64}"),
                summaryField(source,"figi","[A-Z0-9]{1,24}"),summaryField(source,"ticker","[A-Za-z0-9._+&-]{1,64}"),
                firstText(source,"instrumentName","name"),decimalField(source.path("quantity")),
                price==null ? null : price.amountText(),price==null ? null : price.currency(),amount,currency,applied);
    }

    private static String firstText(tools.jackson.databind.JsonNode source,String... fields) {
        for (var field:fields) {
            var value=source.path(field);
            if (value.isString() && !value.asText().isBlank() && value.asText().length()<=256 && value.asText().indexOf(0)<0) {
                return value.asText();
            }
        }
        return null;
    }

    private static String decimalField(tools.jackson.databind.JsonNode value) {
        if (value==null || value.isNull()) return null;
        try {
            if (value.isIntegralNumber() || value.isString() && value.asText().matches("-?[0-9]{1,38}")) {
                return new java.math.BigDecimal(value.asText()).toPlainString();
            }
            if (value.isObject()) {
                var money=moneyValue(value);
                return money==null ? null : money.amountText();
            }
        } catch (NumberFormatException invalid) { return null; }
        return null;
    }

    private static com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.OriginalPayment moneyField(
            tools.jackson.databind.JsonNode source,String field) {
        var value=source.path(field);
        return value.isObject() ? moneyValue(value) : null;
    }

    private static com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.OriginalPayment moneyValue(
            tools.jackson.databind.JsonNode value) {
        var wrapped=tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        wrapped.set("payment",value);
        return BrokerCashReview.payment(wrapped).orElse(null);
    }

    private static String summaryField(tools.jackson.databind.JsonNode source,String field,String format) {
        var value=source.path(field);
        return value.isString() && value.asText().matches(format) ? value.asText() : null;
    }

    public void ownerStep(UUID run,String step,boolean retry) {
        jdbc.sql("""
                UPDATE broker_import_job SET source_step=:step,
                    retry_at=CASE WHEN :retry THEN clock_timestamp()+make_interval(secs=> (1 << retry_count)) ELSE '-infinity' END,
                    retry_count=CASE WHEN :retry THEN least(retry_count+1,6) ELSE 0 END WHERE run_id=:run
                """).param("run",run).param("step",step).param("retry",retry).update();
    }

    public void ownerReview(UUID run,int sequence,PageReview result) {
        jdbc.sql("""
                UPDATE broker_import_job SET reviewed_through=:seq,reviewed_pending=reviewed_pending+:pending,
                    reviewed_conflicts=reviewed_conflicts+:conflicts WHERE run_id=:run AND reviewed_through=:seq-1
                """).param("run",run).param("seq",sequence).param("pending",result.pending()).param("conflicts",result.conflicts()).update();
    }

    private boolean acquisition(UUID run) {
        return jdbc.sql("SELECT EXISTS (SELECT FROM broker_acquisition_ingress WHERE run_id=:run)")
                .param("run",run).query(Boolean.class).single();
    }

    private static String terminalDigest(BrokerImportV1 event) {
        return event.chainTip()==null ? ImportDigests.terminal(event.contextDigest(),event.coverageProved(),event.manifest())
                : ImportDigests.terminalChain(event.contextDigest(),event.coverageProved(),event.sequence(),event.chainTip());
    }

    @Transactional(readOnly=true)
    public Optional<String> outcome(long owner,UUID account,UUID run) {
        return jdbc.sql("""
                SELECT CASE WHEN a.active AND a.run_id=r.run_id THEN r.status ELSE 'superseded' END
                FROM broker_import_run r JOIN ledger_account l ON l.id=r.account_id
                JOIN broker_import_authority a ON a.account_id=l.id
                WHERE r.run_id=:run AND l.id=:account AND l.owner_id=:owner
                """).param("run",run).param("account",account).param("owner",owner).query(String.class).optional();
    }

    private KafkaInboxPoller.Disposition persist(ConsumerRecord<String,String> entry,BrokerImportV1 event,boolean guarded) {
        var rejected=KafkaInboxPoller.Disposition.REJECTED;
        var applied=KafkaInboxPoller.Disposition.APPLIED;
        var authority=jdbc.sql("SELECT run_id,generation,context_digest,mode,active FROM broker_import_authority WHERE account_id=:account FOR UPDATE")
                .param("account",event.accountId()).query((r,i) -> new Authority(r.getObject(1,UUID.class),r.getLong(2),r.getString(3),r.getString(4),r.getBoolean(5))).optional();
        if (authority.isEmpty()) return rejected;
        var a=authority.get();
        if (!a.active() || !a.run().equals(event.runId()) || a.generation()!=event.generation()
                || !a.context().equals(event.contextDigest()) || !a.mode().equals(event.mode())) return rejected;
        if (!guarded && acquisition(event.runId())) throw new IllegalStateException("Acquisition registration changed during delivery");
        var seen=inbox.observe(event.eventId(),entry.key(),entry.topic()+"\n"+entry.value());

        jdbc.sql("""
                INSERT INTO broker_import_run(run_id,account_id,generation,status,reason)
                VALUES(:run,:account,:gen,'pending','missing_terminal') ON CONFLICT (run_id) DO NOTHING
                """).param("run",event.runId()).param("account",event.accountId()).param("gen",event.generation()).update();
        var run=jdbc.sql("SELECT status,terminal_payload FROM broker_import_run WHERE run_id=:run").param("run",event.runId())
                .query((r,i) -> new Run(r.getString(1),r.getString(2))).single();
        if (seen==Inbox.Seen.CONFLICT) {
            conflict(event.runId(),entry.value(),"delivery_conflict"); return rejected;
        }
        if (BrokerImportV1.CONFLICT.equals(entry.topic())) {
            if (seen==Inbox.Seen.FIRST) conflict(event.runId(),entry.value(),"sender_conflict");
            return applied;
        }
        boolean isTerminal=BrokerImportV1.TERMINAL.equals(entry.topic());
        String ack;
        if (!isTerminal) {
            if (run.status().equals("conflict")) {
                conflict(event.runId(),entry.value(),"delivery_conflict"); return rejected;
            }
            if (seen==Inbox.Seen.REPEAT) return applied;
            var previous=jdbc.sql("SELECT digest FROM broker_import_page WHERE run_id=:run AND sequence=:seq")
                    .param("run",event.runId()).param("seq",event.sequence()).query(String.class).optional();
            if (previous.isPresent() && !previous.get().equals(event.digest())) {
                conflict(event.runId(),entry.value(),"page_conflict"); return rejected;
            }
            jdbc.sql("INSERT INTO broker_import_page(run_id,sequence,digest,payload) VALUES(:run,:seq,:digest,:payload) ON CONFLICT DO NOTHING")
                    .param("run",event.runId()).param("seq",event.sequence()).param("digest",event.digest()).param("payload",entry.value()).update();
            ack=event.observations().isEmpty()?"received":"partial";
        } else {
            if (entry.value().equals(run.terminal())) {
                // A failed DLQ write must not become a successful offset commit on exact redelivery.
                boolean rejectedBefore=run.status().equals("conflict") && jdbc.sql("""
                        SELECT EXISTS(SELECT FROM broker_import_conflict WHERE run_id=:run AND digest=:digest)
                        """).param("run",event.runId()).param("digest",Inbox.hash(entry.value())).query(Boolean.class).single();
                return rejectedBefore?rejected:applied;
            }
            if (run.terminal()!=null && !decodeSaved(run.terminal()).digest().equals(event.digest())) {
                conflict(event.runId(),entry.value(),"terminal_conflict"); return rejected;
            }
            if (run.terminal()==null) {
                jdbc.sql("UPDATE broker_import_run SET terminal_payload=:payload WHERE run_id=:run")
                        .param("payload",entry.value()).param("run",event.runId()).update();
                if (run.status().equals("conflict")) {
                    appendAck(event,"received"); // Receipt only: do not reopen a conflicted run.
                    return applied;
                }
            } else if (run.status().equals("conflict")) {
                conflict(event.runId(),entry.value(),"delivery_conflict"); return rejected;
            } else if (seen==Inbox.Seen.REPEAT) return applied;
            ack="received";
        }
        var terminal=BrokerImportV1.TERMINAL.equals(entry.topic())?event:(run.terminal()==null?null:decodeSaved(run.terminal()));
        if (!recompute(event.runId(),terminal,BrokerImportV1.PAGE.equals(entry.topic()) ? event : null)) {
            conflict(event.runId(),entry.value(),"page_set_conflict"); return rejected;
        }
        appendAck(event,ack);
        return applied;
    }

    /** Resolve pointers already received in a private, bounded pull; then recheck both fences before the local commit. */
    public boolean transferEvidence(BrokerAcquisition command,int sequence,java.util.function.Function<UUID,byte[]> fetch) {
        var page=deliveredForTransfer(command,sequence);
        if (page.isEmpty()) return false;
        for (var pointer:page.orElseThrow().observations()) {
            if (evidenceStored(command,sequence,pointer)) continue;
            var bytes=fetch.apply(pointer.observationId());
            if (bytes==null || !matchesDigest(bytes,pointer.evidenceDigest())) return false;
            var node=json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION).readTree(bytes);
            if (!node.isObject()) return false;
            var ref=node.path("brokerAccountId");
            if (!ref.isMissingNode() && !ref.isNull() && (!ref.isString()
                    || !ref.asText().isEmpty() && !command.externalRef().equals(ref.asText()))) return false;
            var refs=new java.util.HashSet<BrokerLedgerObservationStore.ExternalRef>();
            for (var field:List.of("id","parentOperationId")) {
                var value=node.path(field);
                if (value.isString() && !value.asText().isBlank() && value.asText().indexOf(0)<0) refs.add(new BrokerLedgerObservationStore.ExternalRef(field,value.asText()));
            }
            var scope=new BrokerLedgerObservationStore.Scope("T_INVEST",
                    BrokerLedgerObservationStore.Environment.valueOf(command.scope().environment()), command.externalRef());
            var input=new BrokerLedgerObservationStore.Input("SANDBOX".equals(scope.environment().name())
                    ? "GetSandboxOperationsByCursor" : "GetOperationsByCursor",command.digest(),
                    sourceText(node,"state"),sourceText(node,"date"),"rest-json",bytes,BrokerCashReview.payment(node),refs);
            var live=connectorAuthority.get();
            if (live==null || !live.withinImport(command.scope().accountId(),command.runId(),command.attempt(),command.digest(),false,
                    () -> tx.execute(st -> storeEvidence(command,sequence,pointer,scope,input)))) return false;
        }
        return true;
    }

    private boolean storeEvidence(BrokerAcquisition command,int sequence,BrokerImportV1.Observation pointer,
                                  BrokerLedgerObservationStore.Scope scope,BrokerLedgerObservationStore.Input input) {
        var current=jdbc.sql("SELECT run_id FROM broker_import_authority WHERE account_id=:account FOR UPDATE")
                .param("account",command.scope().accountId()).query(UUID.class).optional();
        if (current.isEmpty() || !current.orElseThrow().equals(command.runId()) || deliveredForTransfer(command,sequence).stream()
                .noneMatch(page -> page.observations().contains(pointer))) return false;
        if (evidenceStored(command,sequence,pointer)) return true;
        if (command.sourceOnly()) {
            return jdbc.sql("""
                    INSERT INTO broker_source_observation(id,account_id,environment,source_ref,evidence_digest,first_run,payload)
                    SELECT :id,j.account_id,j.source_environment,j.source_ref,:digest,j.run_id,:payload
                    FROM broker_import_job j WHERE j.run_id=:run AND j.account_id=:account
                      AND j.source_environment=:environment AND j.source_ref=:ref
                    ON CONFLICT (account_id,environment,source_ref,evidence_digest) DO NOTHING
                    """).param("id",UUID.randomUUID()).param("account",command.scope().accountId())
                    .param("environment",command.scope().environment()).param("ref",command.externalRef())
                    .param("digest",pointer.evidenceDigest()).param("run",command.runId()).param("payload",input.payload())
                    .update()==1 || evidenceStored(command,sequence,pointer);
        }
        evidenceStore.append(command.scope().ownerId(),command.scope().accountId(),scope,input,pointer.observationId());
        jdbc.sql("""
                INSERT INTO broker_import_evidence(run_id,sequence,source_observation_id,observation_id)
                VALUES(:run,:sequence,:observation,:observation)
                """).param("run",command.runId()).param("sequence",sequence).param("observation",pointer.observationId()).update();
        return true;
    }

    private boolean evidenceStored(BrokerAcquisition command,int sequence,BrokerImportV1.Observation pointer) {
        if (command.sourceOnly()) {
            return jdbc.sql("""
                    SELECT EXISTS(SELECT FROM broker_source_observation WHERE account_id=:account
                        AND environment=:environment AND source_ref=:ref AND evidence_digest=:digest)
                    """).param("account",command.scope().accountId()).param("environment",command.scope().environment())
                    .param("ref",command.externalRef()).param("digest",pointer.evidenceDigest()).query(Boolean.class).single();
        }
        return jdbc.sql("""
                SELECT EXISTS(SELECT FROM broker_import_evidence e JOIN ledger_broker_observation o ON o.id=e.observation_id
                    WHERE e.run_id=:run AND e.sequence=:sequence AND e.source_observation_id=:observation
                      AND encode(sha256(o.payload),'hex')=:digest)
                """).param("run",command.runId()).param("sequence",sequence).param("observation",pointer.observationId())
                .param("digest",pointer.evidenceDigest()).query(Boolean.class).single();
    }

    private Optional<BrokerImportV1> deliveredForTransfer(BrokerAcquisition command,int sequence) {
        return jdbc.sql("""
                SELECT p.payload FROM broker_import_page p JOIN broker_acquisition_ingress k USING(run_id)
                JOIN broker_import_run r USING(run_id) JOIN broker_import_authority a ON a.run_id=r.run_id AND a.account_id=r.account_id
                JOIN ledger_account l ON l.id=r.account_id
                WHERE p.run_id=:run AND p.sequence=:sequence AND r.account_id=:account AND l.owner_id=:owner
                  AND r.status<>'conflict' AND a.active AND a.generation=:attempt AND a.context_digest=:digest
                """).param("run",command.runId()).param("sequence",sequence).param("account",command.scope().accountId())
                .param("owner",command.scope().ownerId()).param("attempt",command.attempt()).param("digest",command.digest())
                .query(String.class).optional().map(this::decodeSaved);
    }

    private static String sourceText(tools.jackson.databind.JsonNode node,String key) {
        var value=node.path(key);
        return value.isString() && value.asText().indexOf(0)<0 ? value.asText() : null;
    }

    private static boolean matchesDigest(byte[] bytes,String digest) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).equals(digest); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("Missing SHA-256"); }
    }

    public record PageReview(int applied,int pending,int conflicts) {
        public boolean complete() { return pending==0 && conflicts==0; }
    }

    /** Independently proved booking/revision. Authority and the local fence protect the transaction, not just the fetch. */
    public Optional<PageReview> adjudicate(BrokerAcquisition command,int sequence) {
        var live=connectorAuthority.get();
        if (live==null || !command.sourceOnly() && ledger==null) return Optional.empty();
        return live.withinImport(command.scope().accountId(),command.runId(),command.attempt(),command.digest(),Optional.empty(),
                () -> tx.execute(st -> adjudicatePage(command,sequence)));
    }

    private Optional<PageReview> adjudicatePage(BrokerAcquisition command,int sequence) {
        UUID account=command.scope().accountId(); UUID run=command.runId();
        var current=jdbc.sql("SELECT run_id FROM broker_import_authority WHERE account_id=:account FOR UPDATE")
                .param("account",account).query(UUID.class).optional();
        if (current.isEmpty() || !current.orElseThrow().equals(run)) return Optional.empty();
        var page=deliveredForTransfer(command,sequence);
        if (page.isEmpty()) return Optional.empty();
        if (command.sourceOnly()) {
            var pointers=page.orElseThrow().observations();
            if (!pointers.stream().allMatch(pointer -> evidenceStored(command,sequence,pointer))) return Optional.empty();
            var result=new PageReview(0,pointers.size(),0);
            ownerReview(run,sequence,result);
            var job=ownerRun(command.scope().ownerId(),account,run).orElseThrow();
            if (job.completeScan() && !job.transportConflict()) {
                jdbc.sql("UPDATE broker_import_job SET synchronized_at=clock_timestamp() WHERE run_id=:run AND synchronized_at IS NULL")
                        .param("run",run).update();
            }
            return Optional.of(result);
        }
        var cash=new BrokerCashReview(jdbc,ledger);
        int applied=0,pending=0,conflicts=0; boolean changed=false;
        for (var pointer:page.orElseThrow().observations()) {
            UUID id=pointer.observationId();
            if (jdbc.sql("SELECT EXISTS(SELECT FROM broker_import_application WHERE run_id=:run AND sequence=:seq AND observation_id=:id)")
                    .param("run",run).param("seq",sequence).param("id",id).query(Boolean.class).single()) { applied++; continue; }
            var source=jdbc.sql("""
                    SELECT o.payload FROM broker_import_evidence e JOIN ledger_broker_observation o ON o.id=e.observation_id
                    JOIN account_ledger l ON l.id=o.ledger_id
                    WHERE e.run_id=:run AND e.sequence=:seq AND e.source_observation_id=:id AND l.account_id=:account
                    """).param("run",run).param("seq",sequence).param("id",id).param("account",account).query(byte[].class).optional();
            if (source.isEmpty()) { pending++; continue; }
            if (!matchesDigest(source.orElseThrow(),pointer.evidenceDigest())) { conflicts++; continue; }
            var result=cash.apply(command,id,pointer.evidenceDigest(),json.readTree(source.orElseThrow()));
            switch (result.outcome()) {
                case PENDING -> pending++;
                case CONFLICT -> conflicts++;
                case APPLIED -> {
                    jdbc.sql("""
                            INSERT INTO broker_import_application(run_id,sequence,observation_id,operation_id) VALUES (:run,:seq,:id,:op)
                            """).param("run",run).param("seq",sequence).param("id",id).param("op",result.operation()).update();
                    applied++; changed=true;
                }
            }
        }
        if (changed && pending==0 && conflicts==0) appendAck(page.orElseThrow(),"applied");
        if (conflicts>0) setStatus(run,"partial","statement_conflict");
        return Optional.of(new PageReview(applied,pending,conflicts));
    }

    /** Local adjudication, after transport. A transported observation never grants posting authority. */
    @Transactional
    public Optional<UUID> confirmDelivered(long owner,UUID account,UUID run,int sequence,BrokerLedgerService.Evidence evidence,
             BrokerLedgerService.Fact fact,List<BrokerLedgerService.Origin> origins,
             Map<BrokerLedgerService.Component,LedgerEffectTime> proof,boolean noveltyProved,boolean subscribed) {
        var authority=jdbc.sql("""
                SELECT a.run_id,a.generation,a.context_digest,a.mode,a.active FROM broker_import_authority a
                JOIN ledger_account l ON l.id=a.account_id WHERE a.account_id=:account AND l.owner_id=:owner FOR UPDATE OF a
                """).param("account",account).param("owner",owner)
                .query((r,i) -> new Authority(r.getObject(1,UUID.class),r.getLong(2),r.getString(3),r.getString(4),r.getBoolean(5))).optional();
        if (authority.isEmpty() || !authority.get().active() || !authority.get().run().equals(run)) return Optional.empty();
        // Check the marker after locking the same E4 authority row as registration.
        // E5.3 observes and transports only; no adjudication/posting route is enabled.
        if (acquisition(run)) return Optional.empty();
        var persisted=jdbc.sql("SELECT status,terminal_payload FROM broker_import_run WHERE run_id=:run")
                .param("run",run).query((r,i)->new Run(r.getString(1),r.getString(2))).optional();
        if (persisted.isEmpty() || persisted.get().status().equals("conflict")) return Optional.empty();
        var page=jdbc.sql("SELECT payload FROM broker_import_page WHERE run_id=:run AND sequence=:seq")
                .param("run",run).param("seq",sequence).query(String.class).optional().map(this::decodeSaved);
        if (page.isEmpty()) return Optional.empty();
        var ids=java.util.stream.Stream.concat(java.util.stream.Stream.of(evidence.observationId()),
                origins.stream().map(BrokerLedgerService.Origin::observationId)).distinct().toList();
        for (var id:ids) {
            var digest=jdbc.sql("""
                    SELECT encode(sha256(o.payload),'hex') FROM ledger_broker_observation o
                    JOIN account_ledger l ON l.id=o.ledger_id WHERE o.id=:id AND l.account_id=:account
                    """).param("id",id).param("account",account).query(String.class).optional();
            if (digest.isEmpty() || page.get().observations().stream()
                    .noneMatch(ref->ref.observationId().equals(id) && ref.evidenceDigest().equals(digest.get()))) return Optional.empty();
        }
        var prior=jdbc.sql("SELECT operation_id FROM broker_import_application WHERE run_id=:run AND sequence=:seq AND observation_id=:id")
                .param("run",run).param("seq",sequence).param("id",evidence.observationId()).query(UUID.class).optional();
        var operation=ledger.confirmWithPayoutPolicy(owner,account,evidence,fact,origins,proof,
                new BrokerLedgerService.NoticeEvidence(authority.get().mode(),noveltyProved,subscribed));
        if (prior.isPresent() && !prior.get().equals(operation)) throw new IllegalStateException("Delivered observation already has an application");
        jdbc.sql("""
                INSERT INTO broker_import_application(run_id,sequence,observation_id,operation_id)
                VALUES(:run,:seq,:id,:op) ON CONFLICT DO NOTHING
                """).param("run",run).param("seq",sequence).param("id",evidence.observationId()).param("op",operation).update();
        if (prior.isEmpty() && jdbc.sql("SELECT count(*) FROM broker_import_application WHERE run_id=:run AND sequence=:seq")
                .param("run",run).param("seq",sequence).query(Integer.class).single()==page.get().observations().size()) {
            appendAck(page.get(),"applied");
        }
        if (persisted.get().terminal()!=null && !recompute(run,decodeSaved(persisted.get().terminal()),page.get())) {
            throw new IllegalStateException("Cannot apply a contradicted terminal");
        }
        return Optional.of(operation);
    }

    private boolean recompute(UUID run,BrokerImportV1 terminal,BrokerImportV1 receivedPage) {
        if (terminal==null) return true;
        if (terminal.chainTip()!=null && receivedPage!=null) {
            // The first terminal checks the whole saved prefix. A new page can only introduce two new links.
            if (!matchesCompactTerminal(receivedPage,terminal)
                    || !matchesNeighbors(run,receivedPage)) return false;
        } else {
            var pages=jdbc.sql("SELECT payload FROM broker_import_page WHERE run_id=:run ORDER BY sequence")
                    .param("run",run).query(String.class).list();
            BrokerImportV1 prior=null;
            for (var wire:pages) {
                var page=decodeSaved(wire);
                int sequence=page.sequence();
                if (terminal.chainTip()!=null) {
                    if (!matchesCompactTerminal(page,terminal) || (prior!=null && prior.sequence()==sequence-1
                            && !prior.digest().equals(page.previousDigest()))) return false;
                } else if (sequence>terminal.sequence() || page.lastPage()!=(sequence==terminal.sequence())
                        || !page.digest().equals(terminal.manifest().get(sequence-1))
                        || !Objects.equals(page.previousDigest(),sequence==1?null:terminal.manifest().get(sequence-2))) return false;
                prior=page;
            }
        }
        long received=jdbc.sql("SELECT count(*) FROM broker_import_page WHERE run_id=:run")
                .param("run",run).query(Long.class).single();
        if (received!=terminal.sequence()) setStatus(run,"pending","missing_pages");
        else {
            long expected=jdbc.sql("""
                    SELECT coalesce(sum(jsonb_array_length(CAST(payload AS jsonb)->'observations')),0)
                    FROM broker_import_page WHERE run_id=:run
                    """).param("run",run).query(Long.class).single();
            long applied=jdbc.sql("SELECT count(*) FROM broker_import_application WHERE run_id=:run")
                    .param("run",run).query(Long.class).single();
            if (applied!=expected) setStatus(run,"partial","observations_need_adjudication");
            else if (!terminal.coverageProved()) setStatus(run,"partial","coverage_unknown");
            else if (expected==0) setStatus(run,"empty","proved_empty_transport_not_reconciled");
            else setStatus(run,"applied","reconciliation_required");
        }
        return true;
    }

    private static boolean matchesCompactTerminal(BrokerImportV1 page,BrokerImportV1 terminal) {
        boolean last=page.sequence()==terminal.sequence();
        return page.sequence()<=terminal.sequence() && page.lastPage()==last && (!last || page.digest().equals(terminal.chainTip()));
    }

    private boolean matchesNeighbors(UUID run,BrokerImportV1 page) {
        long sequence=page.sequence();
        return jdbc.sql("""
                SELECT NOT EXISTS (SELECT FROM broker_import_page
                    WHERE run_id=:run AND ((sequence=:before AND digest IS DISTINCT FROM :previous)
                       OR (sequence=:after AND CAST(payload AS jsonb)->>'previousDigest' IS DISTINCT FROM :digest)))
                """).param("run",run).param("before",sequence-1).param("after",sequence+1)
                .param("previous",page.previousDigest()).param("digest",page.digest()).query(Boolean.class).single();
    }

    private BrokerImportV1 decodeSaved(String payload) { return parser.readValue(payload); }

    private void conflict(UUID run,String payload,String reason) {
        jdbc.sql("INSERT INTO broker_import_conflict(run_id,digest,payload) VALUES(:run,:digest,:payload) ON CONFLICT DO NOTHING")
                .param("run",run).param("digest",Inbox.hash(payload)).param("payload",payload).update();
        jdbc.sql("UPDATE broker_import_run SET status='conflict',reason=:reason WHERE run_id=:run AND status<>'conflict'")
                .param("run",run).param("reason",reason).update();
    }

    private void setStatus(UUID run,String status,String reason) {
        jdbc.sql("UPDATE broker_import_run SET status=:status,reason=:reason WHERE run_id=:run")
                .param("status",status).param("reason",reason).param("run",run).update();
    }

    private void appendAck(BrokerImportV1 source,String status) {
        var ack=new BrokerImportV1.Ack(1,UUID.randomUUID(),source.accountId(),source.runId(),source.generation(),source.eventId(),source.digest(),status);
        long sequence=jdbc.sql("SELECT nextval('broker_import_ack_sequence')").query(Long.class).single();
        outbox.append(new Outbox.Event(ack.eventId(),BrokerImportV1.ACK,source.key(),sequence,json.writeValueAsString(ack)));
    }
}
