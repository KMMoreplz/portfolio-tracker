package com.mikhail.portfolio.ledger;

import com.mikhail.common.domain.Currency;
import com.mikhail.common.domain.Security;
import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.portfolio.analytics.LedgerAnalyticsRepository;
import com.mikhail.portfolio.broker.BrokerConnections;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import com.mikhail.portfolio.marketdata.MarketDataUnavailableException;
import com.mikhail.portfolio.rebalance.RebalanceBrokerImportGuard;
import com.mikhail.portfolio.repository.SecurityRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;

/** Сервис счетов единого журнала, списка/добавления ручных операций и обзора брокерского состояния. */
@Service
public class LedgerAccountService {
    private static final String DECIMAL_PATTERN = "-?(0|[1-9][0-9]{0,19})(\\.[0-9]{1,9})?";

    private final JdbcClient jdbc;
    private final LedgerAnalyticsRepository analytics;
    private final ManualLedgerService manualLedger;
    private final BrokerLedgerService brokerLedger;
    private final LedgerAccountConflictsService conflicts;
    private final SecurityRepository securities;
    private final ObjectProvider<MarketDataClient> marketData;
    private final ObjectProvider<BrokerConnections> brokerConnections;
    private final RebalanceBrokerImportGuard rebalanceGuard;

    public LedgerAccountService(JdbcClient jdbc,
                                LedgerAnalyticsRepository analytics,
                                ManualLedgerService manualLedger,
                                BrokerLedgerService brokerLedger,
                                LedgerAccountConflictsService conflicts,
                                SecurityRepository securities,
                                ObjectProvider<MarketDataClient> marketData,
                                ObjectProvider<BrokerConnections> brokerConnections,
                                RebalanceBrokerImportGuard rebalanceGuard) {
        this.jdbc = jdbc;
        this.analytics = analytics;
        this.manualLedger = manualLedger;
        this.brokerLedger = brokerLedger;
        this.conflicts = conflicts;
        this.securities = securities;
        this.marketData = marketData;
        this.brokerConnections = brokerConnections;
        this.rebalanceGuard = rebalanceGuard;
    }

    public static final class BrokerAccountReadOnlyException extends RuntimeException {
        public BrokerAccountReadOnlyException(String message) {
            super(message);
        }
    }

    public record AccountCreated(UUID accountId, String mode) {}

    public record ImportRunSummary(UUID runId, long generation, String status, String reason,
                                   String sourceStep, int reviewedThrough, int reviewedPending,
                                   int reviewedConflicts) {}

    public record ReconciliationSummary(String status, String reason, int compared, int mismatches,
                                        OffsetDateTime lastSuccess) {}

    public record BrokerSummary(String broker, String environment, String externalAccountRef,
                                String connectionState, ImportRunSummary latestRun,
                                ReconciliationSummary reconciliation, String rebalanceBlockedReason) {}

    public record PositionSummary(long instrumentId, String ticker, String name, String currency,
                                  boolean bond, String status, String quantityStatus,
                                  String quantity, String confirmedQuantity,
                                  String incompletenessReason, UUID openingEventId, LocalDate openingAsOf,
                                  int activeAdjustmentsCount) {}

    public record CashBalanceSummary(String currency, String status, String confirmedTotal, String knownSubtotal) {}

    public record AccountOverview(UUID accountId, String mode, LocalDate firstFactDay, int operationsCount,
                                  int openConflictsCount, BrokerSummary broker,
                                  List<PositionSummary> positions, List<CashBalanceSummary> cash) {}

    public record OperationItem(UUID id, String kind, String source, String status, OffsetDateTime recordedAt,
                                LocalDate effectiveDate, Long instrumentId, String ticker, String instrumentName,
                                String quantity, String unitPrice, String priceCurrency,
                                String cashCurrency, String cashAmount, LocalDate cashDate,
                                String feeCurrency, String feeAmount, String feeTreatment,
                                String taxCurrency, String taxAmount, String taxTreatment,
                                boolean superseded, UUID rootOperationId, UUID latestVersionId,
                                boolean disputed) {}

    public record CreateOperationCommand(String kind, UUID commandId, LocalDate date, String currency,
                                         String amount, Long instrumentId, String ticker, String instrumentName,
                                         String isin, String quantity, String unitPrice, String priceCurrency,
                                         String feeAmount, String feeCurrency, ManualLedgerService.FeeTreatment feeTreatment,
                                         String taxAmount, String taxCurrency, ManualLedgerService.TaxTreatment taxTreatment,
                                         String provenance) {}

    public record CreatedOperation(UUID operationId, Long instrumentId) {}

    @Transactional
    public AccountCreated openManualAccount(long ownerId) {
        var created = manualLedger.openManualAccount(ownerId);
        return new AccountCreated(created.accountId(), "MANUAL");
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AccountOverview overview(long ownerId, UUID accountId, LocalDate asOf) {
        LocalDate effectiveDay = asOf != null ? asOf : LocalDate.now(MarketCalendar.MOSCOW);
        var scope = analytics.scope(ownerId, accountId);
        LocalDate firstFactDay = jdbc.sql("""
                SELECT min(day) FROM (
                    SELECT min(m.cash_date) AS day
                    FROM ledger_cash_movement m JOIN ledger_operation o ON o.id = m.operation_id WHERE o.ledger_id = :ledger
                    UNION ALL
                    SELECT min(im.trade_date)
                    FROM ledger_instrument_movement im JOIN ledger_operation o ON o.id = im.operation_id WHERE o.ledger_id = :ledger
                    UNION ALL
                    SELECT min(be.effective_date)
                    FROM ledger_bond_event be JOIN ledger_operation o ON o.id = be.operation_id WHERE o.ledger_id = :ledger
                    UNION ALL
                    SELECT min(po.as_of) FROM ledger_position_opening po WHERE po.ledger_id = :ledger
                ) d
                """).param("ledger", scope.ledger()).query(LocalDate.class).optional().orElse(null);

        int opsCount = jdbc.sql("SELECT count(*) FROM ledger_operation WHERE ledger_id = :ledger")
                .param("ledger", scope.ledger()).query(Integer.class).single();
        int openConflictsCount = conflicts.openCount(ownerId, accountId);

        BrokerSummary broker = scope.manual() ? null : loadBrokerSummary(ownerId, accountId, scope);
        List<PositionSummary> positions = loadPositions(ownerId, accountId, scope.ledger(), effectiveDay);
        List<CashBalanceSummary> cash = loadCash(ownerId, accountId, scope, effectiveDay);

        return new AccountOverview(accountId, scope.mode(), firstFactDay, opsCount, openConflictsCount, broker, positions, cash);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<OperationItem> operations(long ownerId, UUID accountId, int limit, UUID operationId) {
        var scope = analytics.scope(ownerId, accountId);
        int boundedLimit = Math.max(1, Math.min(limit, 500));
        return jdbc.sql("""
                SELECT o.id, o.kind, o.source, o.status, o.recorded_at,
                    COALESCE(im.trade_date, be.effective_date, cm.cash_date, fx.debit_date) AS effective_date,
                    s.id AS instrument_id, s.ticker, s.name AS instrument_name,
                    COALESCE(im.quantity, be.quantity_delta)::text AS quantity,
                    im.unit_price::text AS unit_price, im.price_currency,
                    COALESCE(cm.currency, fx.credit_currency) AS cash_currency,
                    COALESCE(cm.amount, fx.credit_amount)::text AS cash_amount,
                    COALESCE(cm.cash_date, fx.credit_date) AS cash_date,
                    f.currency AS fee_currency, f.amount::text AS fee_amount, f.treatment AS fee_treatment,
                    dt.currency AS tax_currency, dt.amount::text AS tax_amount, dt.treatment AS tax_treatment,
                    EXISTS (SELECT 1 FROM ledger_manual_operation_revision rev_prev WHERE rev_prev.previous_id = o.id) AS superseded,
                    COALESCE(rev_curr.root_id, o.id) AS root_operation_id,
                    COALESCE(
                        (SELECT rev_last.id FROM ledger_manual_operation_revision rev_last
                         WHERE rev_last.root_id = COALESCE(rev_curr.root_id, o.id)
                         ORDER BY rev_last.recorded_at DESC, rev_last.id DESC LIMIT 1),
                        COALESCE(rev_curr.root_id, o.id)
                    ) AS latest_version_id,
                    EXISTS (SELECT 1 FROM ledger_broker_decision d
                            WHERE d.operation_id = o.id AND d.conflicting_component IS NOT NULL) AS disputed
                FROM ledger_operation o
                LEFT JOIN ledger_cash_movement cm ON cm.operation_id = o.id
                LEFT JOIN ledger_instrument_movement im ON im.operation_id = o.id
                LEFT JOIN ledger_bond_event be ON be.operation_id = o.id
                LEFT JOIN ledger_payout_instrument pi ON pi.operation_id = o.id
                LEFT JOIN ledger_fx_exchange fx ON fx.operation_id = o.id
                LEFT JOIN securities s ON s.id = COALESCE(im.instrument_id, be.instrument_id, pi.instrument_id)
                LEFT JOIN ledger_fee f ON f.operation_id = o.id
                LEFT JOIN ledger_dividend_tax dt ON dt.operation_id = o.id
                LEFT JOIN ledger_manual_operation_revision rev_curr ON rev_curr.replacement_id = o.id
                WHERE o.ledger_id = :ledger AND (CAST(:operation AS uuid) IS NULL OR o.id = :operation)
                ORDER BY effective_date DESC NULLS LAST, o.recorded_at DESC, o.id DESC
                LIMIT :limit
                """).param("ledger", scope.ledger()).param("limit", boundedLimit).param("operation", operationId)
                .query((rs, i) -> new OperationItem(
                        rs.getObject("id", UUID.class),
                        rs.getString("kind"),
                        rs.getString("source"),
                        rs.getString("status"),
                        rs.getObject("recorded_at", OffsetDateTime.class),
                        rs.getObject("effective_date", LocalDate.class),
                        rs.getObject("instrument_id", Long.class),
                        rs.getString("ticker"),
                        rs.getString("instrument_name"),
                        rs.getString("quantity"),
                        rs.getString("unit_price"),
                        rs.getString("price_currency"),
                        rs.getString("cash_currency"),
                        rs.getString("cash_amount"),
                        rs.getObject("cash_date", LocalDate.class),
                        rs.getString("fee_currency"),
                        rs.getString("fee_amount"),
                        rs.getString("fee_treatment"),
                        rs.getString("tax_currency"),
                        rs.getString("tax_amount"),
                        rs.getString("tax_treatment"),
                        rs.getBoolean("superseded"),
                        rs.getObject("root_operation_id", UUID.class),
                        rs.getObject("latest_version_id", UUID.class),
                        rs.getBoolean("disputed")
                )).list();
    }

    @Transactional
    public CreatedOperation createManualOperation(long ownerId, UUID accountId, CreateOperationCommand cmd) {
        var scope = analytics.scope(ownerId, accountId);
        if (!scope.manual()) {
            throw new BrokerAccountReadOnlyException("Прямое добавление и редактирование операций на брокерском счёте запрещено");
        }
        if (cmd == null || cmd.kind() == null || cmd.kind().isBlank() || cmd.date() == null) {
            throw new IllegalArgumentException("Укажите тип операции и дату");
        }
        String kind = cmd.kind().trim().toUpperCase(Locale.ROOT);
        LocalDate date = cmd.date();
        String currency = normalizeCurrency(cmd.currency());

        return switch (kind) {
            case "DEPOSIT" -> {
                var cash = new ManualLedgerService.Cash(currency, requirePositive(cmd.amount(), "Сумма"), date);
                yield new CreatedOperation(manualLedger.recordDeposit(ownerId, accountId, cash), null);
            }
            case "WITHDRAWAL" -> {
                var cash = new ManualLedgerService.Cash(currency, requireNonZeroOutflow(cmd.amount(), "Сумма"), date);
                yield new CreatedOperation(manualLedger.recordWithdrawal(ownerId, accountId, cash), null);
            }
            case "ACCOUNT_FEE", "TAX_PAYMENT" -> {
                var cash = new ManualLedgerService.Cash(currency, requireNonZeroOutflow(cmd.amount(), "Сумма"), date);
                yield new CreatedOperation(manualLedger.recordStandaloneCash(
                        ownerId, accountId, ManualLedgerService.StandaloneCashKind.valueOf(kind), cash), null);
            }
            case "TAX_REFUND" -> {
                var cash = new ManualLedgerService.Cash(currency, requirePositive(cmd.amount(), "Сумма"), date);
                yield new CreatedOperation(manualLedger.recordStandaloneCash(
                        ownerId, accountId, ManualLedgerService.StandaloneCashKind.TAX_REFUND, cash), null);
            }
            case "DIVIDEND" -> {
                var cash = new ManualLedgerService.Cash(currency, requirePositive(cmd.amount(), "Сумма"), date);
                var tax = optionalTax(cmd, currency, date);
                Long inst = hasInstrumentRef(cmd) ? resolveInstrument(cmd, currency) : null;
                UUID op = inst == null
                        ? manualLedger.recordDividend(ownerId, accountId, cash, tax)
                        : manualLedger.recordDividend(ownerId, accountId, inst, cash, tax);
                yield new CreatedOperation(op, inst);
            }
            case "COUPON" -> {
                long inst = resolveInstrument(cmd, currency);
                var cash = new ManualLedgerService.Cash(currency, requirePositive(cmd.amount(), "Сумма"), date);
                var tax = optionalTax(cmd, currency, date);
                yield new CreatedOperation(manualLedger.recordCoupon(ownerId, accountId, inst, cash, tax), inst);
            }
            case "BUY", "SELL" -> {
                long inst = resolveInstrument(cmd, currency);
                BigDecimal qty = requirePositive(cmd.quantity(), "Количество");
                BigDecimal unitPrice = parseDecimal(cmd.unitPrice(), "Цена", true);
                String priceCurrency = cmd.priceCurrency() != null && !cmd.priceCurrency().isBlank()
                        ? normalizeCurrency(cmd.priceCurrency()) : currency;
                BigDecimal rawCash = cmd.amount() != null && !cmd.amount().isBlank()
                        ? parseDecimal(cmd.amount(), "Денежный итог", false)
                        : qty.multiply(unitPrice);
                if (rawCash.signum() == 0) {
                    throw new IllegalArgumentException("Денежная сумма сделки не может быть нулевой");
                }
                BigDecimal cashAmount = "BUY".equals(kind) ? rawCash.abs().negate() : rawCash.abs();
                var cash = new ManualLedgerService.Cash(currency, cashAmount, date);
                var fee = optionalFee(cmd, currency, date);
                UUID op = "BUY".equals(kind)
                        ? manualLedger.recordPurchase(ownerId, accountId, new ManualLedgerService.Purchase(
                                inst, qty, unitPrice, priceCurrency, date, cash, fee))
                        : manualLedger.recordSale(ownerId, accountId, new ManualLedgerService.Sale(
                                inst, qty, unitPrice, priceCurrency, date, cash, fee));
                yield new CreatedOperation(op, inst);
            }
            case "OPENING" -> {
                long inst = resolveInstrument(cmd, currency);
                BigDecimal qty = parseDecimal(cmd.quantity(), "Количество", true);
                String provenance = (cmd.provenance() == null || cmd.provenance().isBlank())
                        ? "Начальный остаток, подтверждённый владельцем"
                        : cmd.provenance().trim();
                ManualLedgerService.OpeningCost cost = null;
                if (cmd.amount() != null && !cmd.amount().isBlank()) {
                    cost = new ManualLedgerService.OpeningCost(currency, parseDecimal(cmd.amount(), "Себестоимость", true));
                }
                UUID commandId = cmd.commandId() != null ? cmd.commandId() : UUID.randomUUID();
                UUID openingId = manualLedger.recordOpeningPosition(ownerId, accountId, inst,
                        new ManualLedgerService.OpeningPosition(commandId, date, qty, provenance, cost, false, null));
                yield new CreatedOperation(openingId, inst);
            }
            default -> throw new IllegalArgumentException("Неподдерживаемый тип операции: " + kind);
        };
    }

    private BrokerSummary loadBrokerSummary(long ownerId, UUID accountId, LedgerAnalyticsRepository.Scope scope) {
        var meta = jdbc.sql("""
                SELECT s.broker, s.environment, r.external_account_ref
                FROM ledger_broker_scope s
                LEFT JOIN ledger_broker_account_ref r ON r.ledger_id = s.ledger_id
                WHERE s.ledger_id = :ledger
                LIMIT 1
                """).param("ledger", scope.ledger())
                .query((rs, i) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)})
                .optional().orElse(new String[]{"t-invest", null, null});

        String connectionState = Optional.ofNullable(brokerConnections.getIfAvailable())
                .flatMap(bc -> bc.connections(ownerId).stream()
                        .filter(a -> a.accountId().equals(accountId))
                        .map(a -> a.state())
                        .findFirst())
                .orElse(null);

        ImportRunSummary latestRun = jdbc.sql("""
                SELECT j.run_id, ri.generation, COALESCE(r.status, 'pending') AS status,
                    COALESCE(r.reason, j.source_step) AS reason, j.source_step,
                    j.reviewed_through, j.reviewed_pending, j.reviewed_conflicts
                FROM broker_import_job j
                JOIN broker_import_run_identity ri ON ri.run_id = j.run_id
                LEFT JOIN broker_import_run r ON r.run_id = j.run_id
                WHERE j.account_id = :account
                ORDER BY ri.generation DESC, j.created_at DESC
                LIMIT 1
                """).param("account", accountId)
                .query((rs, i) -> new ImportRunSummary(
                        rs.getObject("run_id", UUID.class),
                        rs.getLong("generation"),
                        rs.getString("status"),
                        rs.getString("reason"),
                        rs.getString("source_step"),
                        rs.getInt("reviewed_through"),
                        rs.getInt("reviewed_pending"),
                        rs.getInt("reviewed_conflicts")))
                .optional().orElse(null);

        ReconciliationSummary recon = latestRun == null ? null : jdbc.sql("""
                SELECT status, reason, compared, mismatches, last_success
                FROM broker_import_reconciliation WHERE run_id = :run
                """).param("run", latestRun.runId())
                .query((rs, i) -> new ReconciliationSummary(
                        rs.getString("status"), rs.getString("reason"),
                        rs.getInt("compared"), rs.getInt("mismatches"),
                        rs.getObject("last_success", OffsetDateTime.class)))
                .optional().orElse(null);

        String blockedReason = rebalanceGuard.blockReason(ownerId, accountId, scope).orElse(null);
        return new BrokerSummary(meta[0], meta[1], meta[2], connectionState, latestRun, recon, blockedReason);
    }

    private List<PositionSummary> loadPositions(long ownerId, UUID accountId, UUID ledgerId, LocalDate day) {
        var instruments = jdbc.sql("""
                SELECT DISTINCT s.id, s.ticker, s.name, s.currency
                FROM securities s
                WHERE s.id IN (
                    SELECT instrument_id FROM ledger_position_opening WHERE ledger_id = :ledger
                    UNION
                    SELECT im.instrument_id FROM ledger_instrument_movement im
                    JOIN ledger_operation o ON o.id = im.operation_id WHERE o.ledger_id = :ledger
                    UNION
                    SELECT be.instrument_id FROM ledger_bond_event be
                    JOIN ledger_operation o ON o.id = be.operation_id WHERE o.ledger_id = :ledger
                )
                ORDER BY s.ticker, s.id
                """).param("ledger", ledgerId)
                .query((rs, i) -> new InstrumentRow(
                        rs.getLong("id"), rs.getString("ticker"), rs.getString("name"), rs.getString("currency")))
                .list();

        return instruments.stream().map(inst -> {
            var snapshot = manualLedger.positionSnapshot(ownerId, accountId, inst.id(), day);
            var events = manualLedger.positionEvents(ownerId, accountId, inst.id());
            var opening = events.opening();
            boolean bond = opening != null && opening.bond();
            if (!bond) {
                bond = jdbc.sql("""
                        SELECT EXISTS (
                            SELECT 1 FROM ledger_bond_event be JOIN ledger_operation o ON o.id = be.operation_id
                            WHERE o.ledger_id = :ledger AND be.instrument_id = :inst
                        )
                        """).param("ledger", ledgerId).param("inst", inst.id()).query(Boolean.class).single();
            }
            boolean established = snapshot.quantityStatus() == ManualLedgerService.QuantityStatus.ESTABLISHED;
            String qty = snapshot.position() == null ? null : snapshot.position().quantity().stripTrailingZeros().toPlainString();
            int activeAdj = (int) events.adjustments().stream().filter(a -> a.cancellationId() == null).count();
            return new PositionSummary(inst.id(), inst.ticker(), inst.name(), inst.currency(), bond,
                    snapshot.status(), snapshot.quantityStatus().name(),
                    established ? qty : null,
                    established ? null : qty,
                    snapshot.incompletenessReason(),
                    opening != null ? opening.id() : null,
                    opening != null ? opening.asOf() : null,
                    activeAdj);
        }).toList();
    }

    private List<CashBalanceSummary> loadCash(long ownerId, UUID accountId,
                                              LedgerAnalyticsRepository.Scope scope, LocalDate day) {
        if (!scope.manual()) {
            try {
                var snap = brokerLedger.cashSnapshot(ownerId, accountId, day);
                return snap.currencies().entrySet().stream()
                        .sorted(java.util.Map.Entry.comparingByKey())
                        .map(e -> new CashBalanceSummary(e.getKey(), e.getValue().status().name(),
                                e.getValue().confirmedTotal(), e.getValue().confirmedSubtotal()))
                        .toList();
            } catch (NoSuchElementException ignored) {
                return List.of();
            }
        }
        return jdbc.sql("""
                SELECT m.currency, sum(m.amount) AS total
                FROM ledger_replay_monetary_component m
                JOIN ledger_operation o ON o.id = m.operation_id
                WHERE o.ledger_id = :ledger AND m.cash_effect AND m.cash_date <= :day
                GROUP BY m.currency
                ORDER BY m.currency
                """).param("ledger", scope.ledger()).param("day", day)
                .query((rs, i) -> {
                    String total = rs.getBigDecimal("total").stripTrailingZeros().toPlainString();
                    return new CashBalanceSummary(rs.getString("currency"), "CONFIRMED_FACTS_ONLY", total, total);
                }).list();
    }

    private long resolveInstrument(CreateOperationCommand cmd, String fallbackCurrency) {
        if (cmd.instrumentId() != null) {
            return jdbc.sql("SELECT id FROM securities WHERE id = :id")
                    .param("id", cmd.instrumentId()).query(Long.class).optional()
                    .orElseThrow(() -> new NoSuchElementException("Инструмент не найден"));
        }
        if (cmd.ticker() == null || cmd.ticker().isBlank()) {
            throw new IllegalArgumentException("Укажите тикер или идентификатор инструмента");
        }
        String ticker = cmd.ticker().trim().toUpperCase(Locale.ROOT);
        if (!ticker.matches("^[A-Z0-9][A-Z0-9._-]{0,31}$")) {
            throw new IllegalArgumentException("Некорректный формат тикера");
        }
        Optional<Security> existing = securities.findByTicker(ticker);
        if (existing.isPresent()) {
            return existing.get().id();
        }
        String isin = (cmd.isin() != null && !cmd.isin().isBlank()) ? cmd.isin().trim().toUpperCase(Locale.ROOT) : null;
        String resolvedName = (cmd.instrumentName() != null && !cmd.instrumentName().isBlank())
                ? cmd.instrumentName().trim() : ticker;
        Currency secCurrency = parseCurrencyEnum(fallbackCurrency);
        MarketDataClient md = marketData.getIfAvailable();
        if (md != null) {
            try {
                var info = md.instrumentInfo(ticker, isin);
                if (info.isPresent()) {
                    resolvedName = info.get().name() != null && !info.get().name().isBlank() ? info.get().name() : resolvedName;
                    if (isin == null) isin = info.get().isin();
                    secCurrency = parseCurrencyEnum(info.get().currency());
                }
            } catch (MarketDataUnavailableException | IllegalStateException ignored) {
                // Allow confirmed manual entry even when market-data lookup is offline.
            }
        }
        securities.upsert(ticker, resolvedName, secCurrency, isin);
        return securities.findByTicker(ticker).orElseThrow().id();
    }

    private static boolean hasInstrumentRef(CreateOperationCommand cmd) {
        return cmd.instrumentId() != null || (cmd.ticker() != null && !cmd.ticker().isBlank());
    }

    private static Optional<ManualLedgerService.Fee> optionalFee(CreateOperationCommand cmd, String fallbackCurrency, LocalDate date) {
        if (cmd.feeAmount() == null || cmd.feeAmount().isBlank()) return Optional.empty();
        BigDecimal fee = requirePositive(cmd.feeAmount(), "Комиссия");
        String feeCur = (cmd.feeCurrency() != null && !cmd.feeCurrency().isBlank())
                ? normalizeCurrency(cmd.feeCurrency()) : fallbackCurrency;
        var treatment = cmd.feeTreatment() != null ? cmd.feeTreatment() : ManualLedgerService.FeeTreatment.SEPARATE;
        return Optional.of(new ManualLedgerService.Fee(new ManualLedgerService.Cash(feeCur, fee.negate(), date), treatment));
    }

    private static Optional<ManualLedgerService.DividendTax> optionalTax(CreateOperationCommand cmd, String fallbackCurrency, LocalDate date) {
        if (cmd.taxAmount() == null || cmd.taxAmount().isBlank()) return Optional.empty();
        BigDecimal tax = requirePositive(cmd.taxAmount(), "Налог");
        String taxCur = (cmd.taxCurrency() != null && !cmd.taxCurrency().isBlank())
                ? normalizeCurrency(cmd.taxCurrency()) : fallbackCurrency;
        var treatment = cmd.taxTreatment() != null ? cmd.taxTreatment() : ManualLedgerService.TaxTreatment.INCLUDED_IN_CASH;
        return Optional.of(new ManualLedgerService.DividendTax(new ManualLedgerService.Cash(taxCur, tax.negate(), date), treatment));
    }

    private static String normalizeCurrency(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Валюта обязательна");
        String c = value.trim().toUpperCase(Locale.ROOT);
        if (!c.matches("^[A-Z]{3}$")) throw new IllegalArgumentException("Валюта должна быть в формате ISO-4217 (3 буквы)");
        return c;
    }

    private static Currency parseCurrencyEnum(String value) {
        try {
            return Currency.valueOf(normalizeCurrency(value));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Неподдерживаемая валюта инструмента: " + value);
        }
    }

    private static BigDecimal requirePositive(String text, String label) {
        BigDecimal value = parseDecimal(text, label, false);
        if (value.signum() <= 0) throw new IllegalArgumentException(label + " должен быть положительным числом");
        return value;
    }

    private static BigDecimal requireNonZeroOutflow(String text, String label) {
        BigDecimal value = parseDecimal(text, label, false);
        if (value.signum() == 0) throw new IllegalArgumentException(label + " не может быть нулевым");
        return value.abs().negate();
    }

    private static BigDecimal parseDecimal(String text, String label, boolean allowZero) {
        if (text == null || !text.trim().matches(DECIMAL_PATTERN)) {
            throw new IllegalArgumentException(label + ": требуется корректное десятичное число");
        }
        BigDecimal bd = new BigDecimal(text.trim());
        if (!allowZero && bd.signum() == 0) throw new IllegalArgumentException(label + " не может быть нулевым");
        if (allowZero && bd.signum() < 0) throw new IllegalArgumentException(label + " не может быть отрицательным");
        return bd;
    }

    private record InstrumentRow(long id, String ticker, String name, String currency) {}
}
