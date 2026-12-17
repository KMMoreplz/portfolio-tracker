package com.mikhail.portfolio.ledger;

import com.mikhail.portfolio.ledger.BrokerLedgerService.HistoryGap;
import com.mikhail.portfolio.ledger.ManualLedgerPosition.InsufficientHoldings;
import com.mikhail.portfolio.ledger.ManualLedgerPosition.InconsistentHistory;
import com.mikhail.portfolio.ledger.ManualLedgerRepository.BondFact;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Internal entry point for confirmed manual facts; ownerId must come from the trusted caller. */
@Service
public class ManualLedgerService {
    private static final BigDecimal MAX_MAGNITUDE = new BigDecimal("1e20");
    private static final int MAX_SCALE = 9;
    private static final LocalDate MIN_DATE = LocalDate.of(-4712, 1, 1);
    private static final LocalDate MAX_DATE = LocalDate.of(5874897, 12, 31);
    private final ManualLedgerRepository repository;

    private final LedgerHistoryGaps historyGaps;

    public ManualLedgerService(ManualLedgerRepository repository, LedgerHistoryGaps historyGaps) {
        this.repository = repository;
        this.historyGaps = historyGaps;
    }

    public record Account(UUID accountId, UUID ledgerId) {}

    enum Source { MANUAL, BROKER }
    record Target(long ownerId, UUID ledgerId, Source source) {}

    private Target manualTarget(long ownerId, UUID accountId) {
        return new Target(ownerId, ownedLedger(ownerId, accountId), Source.MANUAL);
    }

    /** Documented total basis of the opening holding, inclusive of any capitalized fees; no breakdown is asserted. */
    public record OpeningCost(String currency, BigDecimal amount) {
        public OpeningCost {
            validateCurrency(currency);
            validateNumber(amount);
            if (amount.signum() < 0) throw new IllegalArgumentException("Opening cost must not be negative");
        }
    }

    public record OpeningPosition(UUID commandId, LocalDate asOf, BigDecimal quantity, String provenance,
                                  OpeningCost cost, Boolean bond, Nominal bondNominal) {
        public OpeningPosition {
            bond = Boolean.TRUE.equals(bond);
            if (commandId == null || asOf == null) throw new IllegalArgumentException("Opening needs an ID and a date");
            validateDate(asOf, "Opening needs a date");
            validateNumber(quantity);
            if (quantity.signum() < 0) throw new IllegalArgumentException("Opening quantity must not be negative");
            if (quantity.signum() == 0 && (cost != null || bondNominal != null)) {
                throw new IllegalArgumentException("An empty opening has no holding cost or nominal");
            }
            validatePositionText(provenance);
            if (bond && quantity.stripTrailingZeros().scale() > 0) {
                throw new IllegalArgumentException("Bond opening quantity must be a whole number");
            }
            if (bondNominal != null && (!bond || bondNominal.amount().signum() == 0)) {
                throw new IllegalArgumentException("Opening nominal must be positive and belong to a bond");
            }
        }
    }

    @Transactional
    public UUID recordOpeningPosition(long owner, UUID account, long instrument, OpeningPosition command) {
        UUID ledger = ownedPositionLedger(owner, account);
        requirePositionInstrument(instrument);
        repository.lockTrades(ledger);
        var opening = new ManualLedgerRepository.Opening(command.commandId(), instrument, command.asOf(),
                command.quantity(), command.provenance(), command.cost(), command.bond(), command.bondNominal());
        var previous = repository.opening(ledger, instrument);
        if (previous.isPresent()) {
            if (sameOpening(previous.get(), opening)) return opening.id();
            throw new IllegalArgumentException("Only one opening is allowed per instrument and journal");
        }
        if (repository.hasOrdinaryTrade(ledger, instrument) || !repository.bondEvents(ledger, instrument).isEmpty()) {
            throw new IllegalArgumentException("An opening cannot be added to previously posted trade history");
        }
        repository.insertOpening(ledger, owner, opening);
        return opening.id();
    }

    public record PositionAdjustment(UUID commandId, UUID operationId, BigDecimal expectedQuantity, BigDecimal quantity,
                                     String reason, String provenance) {
        public PositionAdjustment {
            if (commandId == null || operationId == null) throw new IllegalArgumentException("Adjustment needs a command and target");
            validateNumber(expectedQuantity);
            validateNumber(quantity);
            validatePositionText(reason);
            validatePositionText(provenance);
            if (quantity.signum() == 0 || expectedQuantity.signum() != quantity.signum()
                    || expectedQuantity.compareTo(quantity) == 0) {
                throw new IllegalArgumentException("Adjustment must change quantity without changing its direction");
            }
        }
    }

    public record PositionCancellation(UUID commandId, String reason) {
        public PositionCancellation {
            if (commandId == null) throw new IllegalArgumentException("Cancellation needs a command ID");
            validatePositionText(reason);
        }
    }

    public record PositionAdjustmentEvent(UUID id, UUID targetId, String targetKind, BigDecimal basisQuantity,
                                          BigDecimal quantity, String reason, String provenance, long author,
                                          OffsetDateTime recordedAt, UUID cancellationId, String cancellationReason,
                                          OffsetDateTime cancelledAt) {}

    public record OpeningEvidence(UUID id, LocalDate asOf, BigDecimal quantity, String provenance, OpeningCost cost,
                                  boolean bond, Nominal bondNominal) {}
    public record PositionEvents(OpeningEvidence opening, List<PositionAdjustmentEvent> adjustments) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PositionEvents positionEvents(long owner, UUID account, long instrument) {
        UUID ledger = ownedPositionLedger(owner, account);
        requirePositionInstrument(instrument);
        var opening = repository.opening(ledger, instrument).map(o -> new OpeningEvidence(o.id(), o.asOf(), o.quantity(),
                o.provenance(), o.cost(), o.bond(), o.nominal())).orElse(null);
        return new PositionEvents(opening, repository.adjustments(ledger, instrument));
    }

    @Transactional
    public UUID adjustPosition(long owner, UUID account, long instrument, PositionAdjustment command) {
        UUID ledger = ownedPositionLedger(owner, account);
        requirePositionInstrument(instrument);
        repository.lockTrades(ledger);
        var history = repository.adjustments(ledger, instrument);
        for (var event : history) {
            if (command.commandId().equals(event.id())) {
                if (event.targetId().equals(command.operationId()) && event.basisQuantity().compareTo(command.expectedQuantity()) == 0
                        && event.quantity().compareTo(command.quantity()) == 0 && event.reason().equals(command.reason())
                        && event.provenance().equals(command.provenance())) return event.id();
                throw new IllegalArgumentException("Position adjustment command ID was reused with different content");
            }
        }
        var target = repository.positionFact(ledger, instrument, command.operationId())
                .orElseThrow(() -> new NoSuchElementException("Position fact not found"));
        if (target.conflicted() || target.quantity().compareTo(command.expectedQuantity()) != 0) {
            throw new IllegalArgumentException("Adjustment basis is disputed or does not match the recorded fact");
        }
        if (history.stream().anyMatch(event -> event.targetId().equals(command.operationId()) && event.cancellationId() == null)) {
            throw new IllegalArgumentException("Target already has an active adjustment");
        }
        if (target.bond()) validateBondQuantity(command.quantity().abs());
        repository.insertAdjustment(ledger, instrument, owner, target.component(), command);
        try {
            projectPosition(ledger, instrument, MAX_DATE);
            if (target.bond()) {
                var facts = bondHistory(ledger, instrument);
                for (var fact : facts) {
                    if (fact.settlementDate() != null) projectBond(facts, fact.settlementDate());
                }
            }
        } catch (InconsistentHistory badHistory) {
            throw new IllegalArgumentException("Adjustment would make the position history inconsistent", badHistory);
        }
        return command.commandId();
    }

    @Transactional
    public UUID cancelPositionAdjustment(long owner, UUID account, long instrument, UUID adjustment,
                                         PositionCancellation command) {
        UUID ledger = ownedPositionLedger(owner, account);
        requirePositionInstrument(instrument);
        repository.lockTrades(ledger);
        var event = repository.adjustments(ledger, instrument).stream().filter(a -> a.id().equals(adjustment) && a.author() == owner)
                .findFirst().orElseThrow(() -> new NoSuchElementException("Position adjustment not found"));
        if (event.cancellationId() != null) {
            if (event.cancellationId().equals(command.commandId()) && event.cancellationReason().equals(command.reason())) {
                return event.cancellationId();
            }
            throw new IllegalArgumentException("Position adjustment is already cancelled");
        }
        repository.insertAdjustmentCancellation(adjustment, owner, command);
        return command.commandId();
    }

    private static boolean sameOpening(ManualLedgerRepository.Opening a, ManualLedgerRepository.Opening b) {
        return a.id().equals(b.id()) && a.asOf().equals(b.asOf()) && a.quantity().compareTo(b.quantity()) == 0
                && a.provenance().equals(b.provenance()) && a.bond() == b.bond()
                && (a.cost() == null ? b.cost() == null : b.cost() != null && a.cost().currency().equals(b.cost().currency())
                    && a.cost().amount().compareTo(b.cost().amount()) == 0)
                && (a.nominal() == null ? b.nominal() == null : b.nominal() != null && a.nominal().sameValue(b.nominal()));
    }

    private UUID ownedPositionLedger(long owner, UUID account) {
        return ownedPositionAccount(owner, account).id();
    }

    /** The historical ledger projection remains readable, but browser writes are manual-account only. */
    public boolean brokerPositionAccount(long owner, UUID account) {
        return ownedPositionAccount(owner, account).broker();
    }

    private ManualLedgerRepository.PositionLedger ownedPositionAccount(long owner, UUID account) {
        return repository.findPositionLedger(owner, account)
                .orElseThrow(() -> new NoSuchElementException("Account not found"));
    }

    private void requirePositionInstrument(long instrument) {
        if (instrument <= 0 || !repository.instrumentExists(instrument)) {
            throw new NoSuchElementException("Instrument not found");
        }
    }

    static void validatePositionText(String text) {
        if (text == null || text.isBlank() || text.length() > 1000) {
            throw new IllegalArgumentException("Position evidence needs non-blank text of at most 1000 characters");
        }
    }

    private void rejectPositionConflict(UUID ledger, long instrument) {
        if (repository.hasPositionConflict(ledger, instrument, MAX_DATE)) {
            throw new IllegalStateException("Position is unavailable because its source fact is disputed");
        }
    }

    private void checkOpening(UUID ledger, long instrument, boolean bond, LocalDate day) {
        repository.opening(ledger, instrument).ifPresent(opening -> {
            if (opening.bond() != bond || (day != null && !day.isAfter(opening.asOf()))) {
                throw new IllegalArgumentException("Trade must follow the opening date and match the position type");
            }
        });
    }

    public record Cash(String currency, BigDecimal amount, LocalDate date) {
        public Cash {
            validateCurrency(currency);
            validateNumber(amount);
            if (amount.signum() == 0) {
                throw new IllegalArgumentException("Cash movement must not be zero");
            }
            validateDate(date, "Cash movement requires its own date");
        }
    }

    public enum FeeTreatment { SEPARATE, INCLUDED_IN_CASH }

    public record Fee(Cash cash, FeeTreatment treatment) {
        public Fee {
            Objects.requireNonNull(treatment, "Fee treatment is required");
            if (cash.amount().signum() >= 0) {
                throw new IllegalArgumentException("Fee must be a cash outflow");
            }
        }
    }

    /** Both native cash facts are already confirmed on the same account. */
    public record CurrencyExchange(Cash debit, Cash credit, Optional<Fee> fee) {
        public CurrencyExchange {
            Objects.requireNonNull(fee, "Fee presence must be explicit");
            if (debit.amount().signum() >= 0 || credit.amount().signum() <= 0
                    || debit.currency().equals(credit.currency())) {
                throw new IllegalArgumentException("Exchange requires an outflow and inflow in different currencies");
            }
            fee.ifPresent(fact -> validateIncludedFee(fact.cash().currency().equals(debit.currency()) ? debit : credit, fact));
        }
    }

    public enum TaxTreatment { SEPARATE, INCLUDED_IN_CASH }

    /** Confirmed source component; never inferred from a rate or from the credit alone. */
    public record DividendTax(Cash cash, TaxTreatment treatment) {
        public DividendTax {
            Objects.requireNonNull(cash, "Tax amount and date are required");
            Objects.requireNonNull(treatment, "Tax treatment is required");
            if (cash.amount().signum() >= 0) {
                throw new IllegalArgumentException("Dividend tax must be a cash outflow");
            }
        }
    }

    /** Confirmed nominal per unit, not the value of the position or the amount received. */
    public record Nominal(String currency, BigDecimal amount) {
        public Nominal {
            validateCurrency(currency);
            validateNumber(amount);
            if (amount.signum() < 0) {
                throw new IllegalArgumentException("Nominal must not be negative");
            }
        }

        private boolean sameValue(Nominal other) {
            return currency.equals(other.currency()) && amount.compareTo(other.amount()) == 0;
        }
    }

    public record AccruedInterest(Cash cash, FeeTreatment treatment) {
        public AccruedInterest {
            Objects.requireNonNull(cash, "Accrued interest amount and date are required");
            Objects.requireNonNull(treatment, "Accrued interest treatment is required");
        }
    }

    /** The caller confirms the trade, delivery and the cash fact; dates are not inferred. */
    public record BondTrade(boolean purchase, long instrumentId, BigDecimal quantity, Nominal nominal,
                            LocalDate tradeDate, LocalDate settlementDate, Cash cash,
                            Optional<AccruedInterest> accruedInterest, Optional<Fee> fee) {
        public BondTrade {
            if (instrumentId <= 0) {
                throw new IllegalArgumentException("Bond trade requires a positive instrument ID");
            }
            Objects.requireNonNull(nominal, "Bond trade requires a nominal");
            Objects.requireNonNull(cash, "Bond trade requires cash");
            Objects.requireNonNull(accruedInterest, "Accrued interest presence must be explicit");
            Objects.requireNonNull(fee, "Fee presence must be explicit");
            validateBondQuantity(quantity);
            validateBondSettlement(tradeDate, settlementDate);
            if (nominal.amount().signum() == 0 || cash.amount().signum() != (purchase ? -1 : 1)) {
                throw new IllegalArgumentException("Bond trade requires a positive nominal and its own signed cash fact");
            }
            fee.ifPresent(fact -> validateIncludedFee(cash, fact));
            accruedInterest.ifPresent(interest -> {
                Cash fact = interest.cash();
                if (fact.amount().signum() != cash.amount().signum()) {
                    throw new IllegalArgumentException("Accrued interest direction contradicts the trade");
                }
                if (interest.treatment() == FeeTreatment.INCLUDED_IN_CASH) {
                    var includedFee = fee.filter(f -> f.treatment() == FeeTreatment.INCLUDED_IN_CASH)
                            .map(f -> f.cash().amount().abs()).orElse(BigDecimal.ZERO);
                    // A buy fee adds to the debit; a sale fee reduces the net credit.
                    var interestLimit = purchase ? cash.amount().abs().subtract(includedFee)
                            : cash.amount().add(includedFee);
                    if (!fact.currency().equals(cash.currency()) || fact.amount().abs().compareTo(interestLimit) > 0) {
                        throw new IllegalArgumentException("Included accrued interest contradicts the cash total");
                    }
                }
            });
        }
    }

    /** Neither quantity nor nominal asserts a cost basis or recognized profit. */
    public record BondPosition(BigDecimal quantity, BigDecimal settledQuantity, Optional<Nominal> nominal) {}

    public record Purchase(long instrumentId, BigDecimal quantity, BigDecimal unitPrice, String priceCurrency,
                           LocalDate tradeDate, Cash cash, Optional<Fee> fee) {
        public Purchase {
            validateNumber(quantity);
            validateNumber(unitPrice);
            validateCurrency(priceCurrency);
            validateDate(tradeDate, "Purchase requires an execution date");
            Objects.requireNonNull(fee, "Fee presence must be explicit");
            if (instrumentId <= 0 || quantity.signum() <= 0 || unitPrice.signum() < 0 || cash.amount().signum() >= 0) {
                throw new IllegalArgumentException("Invalid signed purchase facts");
            }
        }
    }

    public record Sale(long instrumentId, BigDecimal quantity, BigDecimal unitPrice, String priceCurrency,
                       LocalDate tradeDate, Cash cash, Optional<Fee> fee) {
        public Sale {
            validateNumber(quantity);
            validateNumber(unitPrice);
            validateCurrency(priceCurrency);
            validateDate(tradeDate, "Sale requires an execution date");
            Objects.requireNonNull(fee, "Fee presence must be explicit");
            if (instrumentId <= 0 || quantity.signum() <= 0 || unitPrice.signum() < 0 || cash.amount().signum() <= 0) {
                throw new IllegalArgumentException("Invalid signed sale facts");
            }
        }
    }

    @Transactional
    public Account openManualAccount(long ownerId) {
        var account = new Account(UUID.randomUUID(), UUID.randomUUID());
        repository.insertAccount(ownerId, account);
        return account;
    }

    @Transactional
    public UUID recordDeposit(long ownerId, UUID accountId, Cash cash) {
        return recordDeposit(manualTarget(ownerId, accountId), cash);
    }

    UUID recordDeposit(Target target, Cash cash) {
        if (cash.amount().signum() <= 0) {
            throw new IllegalArgumentException("Deposit must be a cash inflow");
        }
        return recordCashOperation(target, "DEPOSIT", cash);
    }

    /** Records a confirmed account credit, not an announced or estimated payment. */
    @Transactional
    public UUID recordDividend(long ownerId, UUID accountId, Cash cash) {
        return recordDividend(ownerId, accountId, cash, Optional.empty());
    }

    /** Empty tax means no confirmed component was provided, not a confirmed zero tax. */
    @Transactional
    public UUID recordDividend(long ownerId, UUID accountId, Cash cash, Optional<DividendTax> tax) {
        return recordDividend(manualTarget(ownerId, accountId), cash, tax);
    }

    @Transactional
    public UUID recordDividend(long ownerId, UUID accountId, long instrumentId, Cash cash, Optional<DividendTax> tax) {
        return recordPayout(manualTarget(ownerId, accountId), "DIVIDEND", Optional.of(instrumentId), cash, tax);
    }

    /** Records a confirmed bond coupon linked to a specific security. */
    @Transactional
    public UUID recordCoupon(long ownerId, UUID accountId, long instrumentId, Cash cash) {
        return recordCoupon(ownerId, accountId, instrumentId, cash, Optional.empty());
    }

    @Transactional
    public UUID recordCoupon(long ownerId, UUID accountId, long instrumentId, Cash cash, Optional<DividendTax> tax) {
        return recordPayout(manualTarget(ownerId, accountId), "COUPON", Optional.of(instrumentId), cash, tax);
    }

    UUID recordDividend(Target target, Cash cash, Optional<DividendTax> tax) {
        return recordPayout(target, "DIVIDEND", Optional.empty(), cash, tax);
    }

    private UUID recordPayout(Target target, String kind, Optional<Long> instrumentId, Cash cash, Optional<DividendTax> tax) {
        Objects.requireNonNull(tax, "Tax presence must be explicit");
        if (cash.amount().signum() <= 0) {
            throw new IllegalArgumentException(("COUPON".equals(kind) ? "Coupon" : "Dividend") + " must be a cash inflow");
        }
        tax.ifPresent(fact -> {
            if (fact.treatment() == TaxTreatment.INCLUDED_IN_CASH && !cash.currency().equals(fact.cash().currency())) {
                throw new IllegalArgumentException("Included dividend tax must have the currency of the credit");
            }
        });
        UUID operation = recordCashOperation(target, kind, cash);
        instrumentId.ifPresent(id -> repository.insertPayoutInstrument(operation, id));
        tax.ifPresent(fact -> repository.insertDividendTax(operation, fact));
        return operation;
    }

    /** Records an outflow already known to have left this account; does not execute a transfer. */
    @Transactional
    public UUID recordWithdrawal(long ownerId, UUID accountId, Cash cash) {
        return recordWithdrawal(manualTarget(ownerId, accountId), cash);
    }

    UUID recordWithdrawal(Target target, Cash cash) {
        if (cash.amount().signum() >= 0) {
            throw new IllegalArgumentException("Withdrawal must be a cash outflow");
        }
        return recordCashOperation(target, "WITHDRAWAL", cash);
    }

    public enum StandaloneCashKind {
        COUPON(true), ACCOUNT_FEE(false), TAX_PAYMENT(false), TAX_REFUND(true), BOND_PRINCIPAL_CREDIT(true);

        private final boolean inflow;

        StandaloneCashKind(boolean inflow) {
            this.inflow = inflow;
        }
    }

    /** Confirmed money only; does not infer a security, tax attribution or coupon entitlement. */
    @Transactional
    public UUID recordStandaloneCash(long ownerId, UUID accountId, StandaloneCashKind kind, Cash cash) {
        return recordStandaloneCash(manualTarget(ownerId, accountId), kind, cash);
    }

    UUID recordStandaloneCash(Target target, StandaloneCashKind kind, Cash cash) {
        Objects.requireNonNull(kind, "Standalone cash kind is required");
        if ((cash.amount().signum() > 0) != kind.inflow) {
            throw new IllegalArgumentException("Cash movement direction contradicts " + kind);
        }
        return recordCashOperation(target, kind.name(), cash);
    }

    @Transactional
    public UUID recordCurrencyExchange(long ownerId, UUID accountId, CurrencyExchange exchange) {
        return recordCurrencyExchange(manualTarget(ownerId, accountId), exchange);
    }

    UUID recordCurrencyExchange(Target target, CurrencyExchange exchange) {
        UUID operation = UUID.randomUUID();
        repository.insertOperation(target, operation, "FX_EXCHANGE");
        repository.insertCurrencyExchange(operation, exchange);
        exchange.fee().ifPresent(fee -> repository.insertFee(operation, fee));
        return operation;
    }

    @Transactional
    public UUID recordBondTrade(long ownerId, UUID accountId, BondTrade trade) {
        return recordBondTrade(manualTarget(ownerId, accountId), trade);
    }

    UUID recordBondTrade(Target target, BondTrade trade) {
        UUID ledgerId = target.ledgerId();
        var history = lockBondHistory(ledgerId, trade.instrumentId(), trade.tradeDate());
        var position = projectBond(history, trade.tradeDate());
        if (position.nominal().filter(nominal -> !nominal.sameValue(trade.nominal())).isPresent()) {
            throw new IllegalArgumentException("Trade nominal contradicts confirmed bond history");
        }
        if ((!trade.purchase() && position.quantity().compareTo(trade.quantity()) < 0)
                || history.stream().filter(fact -> fact.settlementDate() != null).anyMatch(fact ->
                    fact.settlementDate().isAfter(trade.settlementDate()) || (fact.settlementDate().equals(trade.settlementDate())
                        && (!trade.purchase() || !fact.kind().equals("BUY"))))) {
            throw new IllegalArgumentException("Trade conflicts with holdings or dated settlement history");
        }
        UUID operation = insertBondEvent(target, trade.instrumentId(),
                trade.purchase() ? "BUY" : "SELL", trade.tradeDate(), trade.settlementDate(),
                trade.purchase() ? trade.quantity() : trade.quantity().negate(), null, trade.nominal());
        repository.insertCashMovement(operation, trade.cash());
        // Included interest on a sale is checked against the net cash plus the already recorded included fee.
        trade.fee().ifPresent(fee -> repository.insertFee(operation, fee));
        trade.accruedInterest().ifPresent(interest -> repository.insertBondAccruedInterest(operation, interest));
        return operation;
    }

    @Transactional
    public UUID recordBondAmortization(long ownerId, UUID accountId, long instrumentId, LocalDate date,
                                       Nominal before, Nominal after) {
        return recordBondAmortization(manualTarget(ownerId, accountId), instrumentId, date, before, after);
    }

    UUID recordBondAmortization(Target target, long instrumentId, LocalDate date,
                                       Nominal before, Nominal after) {
        UUID ledgerId = target.ledgerId();
        var history = lockBondHistory(ledgerId, instrumentId, date);
        confirmedPrincipalPosition(history, date, before);
        if (!before.currency().equals(after.currency()) || after.amount().signum() <= 0
                || after.amount().compareTo(before.amount()) >= 0) {
            throw new IllegalArgumentException("Amortization must reduce, not close, the known nominal");
        }
        return insertBondEvent(target, instrumentId, "AMORTIZATION", date, null, BigDecimal.ZERO, before, after);
    }

    @Transactional
    public UUID recordBondRedemption(long ownerId, UUID accountId, long instrumentId, LocalDate date, LocalDate settlementDate,
                                     Nominal before, BigDecimal confirmedClosedQuantity) {
        return recordBondRedemption(manualTarget(ownerId, accountId), instrumentId, date, settlementDate, before, confirmedClosedQuantity);
    }

    UUID recordBondRedemption(Target target, long instrumentId, LocalDate date, LocalDate settlementDate,
                                     Nominal before, BigDecimal confirmedClosedQuantity) {
        validateBondQuantity(confirmedClosedQuantity);
        validateBondSettlement(date, settlementDate);
        UUID ledgerId = target.ledgerId();
        var history = lockBondHistory(ledgerId, instrumentId, date);
        var position = confirmedPrincipalPosition(history, date, before);
        if (position.quantity().compareTo(confirmedClosedQuantity) != 0) {
            throw new IllegalArgumentException("Full redemption must close exactly the confirmed holding");
        }
        return insertBondEvent(target, instrumentId, "REDEMPTION", date, settlementDate,
                confirmedClosedQuantity.negate(), before, new Nominal(before.currency(), BigDecimal.ZERO));
    }

    @Transactional
    public void recordBondPrincipalCash(long ownerId, UUID accountId, UUID effect, Cash cash) {
        UUID ledgerId = ownedLedger(ownerId, accountId);
        if (cash.amount().signum() <= 0) {
            throw new IllegalArgumentException("Principal payment must be a confirmed inflow");
        }
        requirePrincipalEffect(ledgerId, effect);
        var receipt = recordCashOperation(new Target(ownerId, ledgerId, Source.MANUAL), "BOND_PRINCIPAL_CREDIT", cash);
        linkPrincipalFact(ownerId, effect, receipt);
    }

    /** Attaches an established relation; it never creates another cash movement. */
    @Transactional
    public void linkBondPrincipalCash(long ownerId, UUID accountId, UUID effect, UUID receipt) {
        UUID ledgerId = ownedLedger(ownerId, accountId);
        requirePrincipalEffect(ledgerId, effect);
        if (!repository.hasBondPrincipalReceipt(ledgerId, receipt)) {
            throw new NoSuchElementException("Bond principal receipt not found on the owned account");
        }
        linkPrincipalFact(ownerId, effect, receipt);
    }

    private void requirePrincipalEffect(UUID ledgerId, UUID effect) {
        if (!repository.hasBondPrincipalEffect(ledgerId, effect)) {
            throw new NoSuchElementException("Bond principal effect not found on the owned account");
        }
    }

    private void linkPrincipalFact(long ownerId, UUID effect, UUID receipt) {
        if (!repository.linkBondPrincipalCash(ownerId, effect, receipt)) {
            throw new IllegalArgumentException("Principal payment already recorded; correction requires replay");
        }
    }

    // Opening and movements are read separately and can be committed together.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public BondPosition bondPosition(long ownerId, UUID accountId, long instrumentId, LocalDate asOf) {
        validateDate(asOf, "Bond position needs an as-of date");
        UUID ledgerId = ownedLedger(ownerId, accountId);
        if (repository.hasOrdinaryTrade(ledgerId, instrumentId)
                || repository.opening(ledgerId, instrumentId).filter(o -> !o.bond()).isPresent()) {
            throw new IllegalStateException("Ordinary history cannot prove a bond position");
        }
        if (repository.hasPositionConflict(ledgerId, instrumentId, asOf)) {
            throw new IllegalStateException("Bond position is unavailable because its source fact is disputed");
        }
        return projectBond(bondHistory(ledgerId, instrumentId), asOf);
    }

    private UUID insertBondEvent(Target target, long instrument, String kind, LocalDate date, LocalDate settlement,
                                 BigDecimal quantity, Nominal before, Nominal after) {
        UUID operation = UUID.randomUUID();
        repository.insertOperation(target, operation, "BOND_EVENT");
        repository.insertBondEvent(operation, instrument, new BondFact(kind, date, settlement, quantity, before, after));
        return operation;
    }

    private List<BondFact> bondHistory(UUID ledger, long instrument) {
        var facts = repository.bondEvents(ledger, instrument);
        return repository.effectiveOpening(ledger, instrument).filter(ManualLedgerRepository.Opening::bond).map(opening -> {
            var history = new ArrayList<BondFact>(facts.size() + 1);
            history.add(new BondFact("OPENING", opening.asOf(), opening.asOf(), opening.quantity(), null, opening.nominal()));
            history.addAll(facts);
            return List.copyOf(history);
        }).orElse(facts);
    }

    private List<BondFact> lockBondHistory(UUID ledgerId, long instrument, LocalDate date) {
        validateDate(date, "Bond effect needs its own date");
        repository.lockTrades(ledgerId);
        if (repository.hasOrdinaryTrade(ledgerId, instrument)) {
            throw new IllegalArgumentException("Bond and ordinary trades cannot share an instrument history");
        }
        rejectPositionConflict(ledgerId, instrument);
        checkOpening(ledgerId, instrument, true, date);
        var history = bondHistory(ledgerId, instrument);
        if (history.stream().anyMatch(fact -> !fact.date().isBefore(date))) {
            throw new IllegalArgumentException("Unordered or same-day bond effects require replay");
        }
        return history;
    }

    private static BondPosition confirmedPrincipalPosition(List<BondFact> facts, LocalDate date, Nominal before) {
        var position = projectBond(facts, date);
        if (position.quantity().signum() <= 0 || position.nominal().filter(before::sameValue).isEmpty()
                || facts.stream().map(BondFact::settlementDate).filter(Objects::nonNull).anyMatch(d -> !d.isBefore(date))) {
            throw new IllegalArgumentException("Principal effect requires a confirmed holding, nominal and dated deliveries");
        }
        return position;
    }

    private static BondPosition projectBond(List<BondFact> facts, LocalDate asOf) {
        var quantity = BigDecimal.ZERO;
        var settled = BigDecimal.ZERO;
        Nominal nominal = null;
        LocalDate previous = null;
        for (var fact : facts) {
            if (fact.date().isAfter(asOf)) {
                break;
            }
            boolean conflictingNominal = fact.nominalBefore() != null
                    ? nominal == null || !nominal.sameValue(fact.nominalBefore())
                    : nominal != null && !nominal.sameValue(fact.nominal());
            if (fact.date().equals(previous) || conflictingNominal) {
                throw new InconsistentHistory("Bond facts conflict in date or nominal");
            }
            quantity = quantity.add(fact.quantity());
            if (fact.settlementDate() != null && !fact.settlementDate().isAfter(asOf)) {
                settled = settled.add(fact.quantity());
            }
            if (quantity.signum() < 0 || settled.signum() < 0
                    || (fact.kind().equals("REDEMPTION") && quantity.signum() != 0)) {
                throw new InconsistentHistory("Bond facts conflict with the recorded holding");
            }
            // A full sale ends the holding, not the issue. Zero after redemption is a terminal fact.
            nominal = fact.kind().equals("SELL") && quantity.signum() == 0 ? null : fact.nominal();
            previous = fact.date();
        }
        return new BondPosition(quantity, settled, Optional.ofNullable(nominal));
    }

    private static void validateBondQuantity(BigDecimal quantity) {
        validateNumber(quantity);
        if (quantity.signum() <= 0) {
            throw new IllegalArgumentException("Bond quantity must be positive");
        }
    }

    private static void validateBondSettlement(LocalDate effect, LocalDate settlement) {
        validateDate(effect, "Bond effect needs its own date");
        validateDate(settlement, "Bond delivery needs its own date");
        if (settlement.isBefore(effect)) {
            throw new IllegalArgumentException("Bond delivery cannot precede the economic effect");
        }
    }

    @Transactional
    public UUID recordPurchase(long ownerId, UUID accountId, Purchase purchase) {
        return recordPurchase(manualTarget(ownerId, accountId), purchase);
    }

    UUID recordPurchase(Target target, Purchase purchase) {
        return recordPurchase(target, purchase, true);
    }

    UUID recordPurchase(Target target, Purchase purchase, boolean executionDayProved) {
        UUID ledgerId = target.ledgerId();
        purchase.fee().ifPresent(fee -> validateIncludedFee(purchase.cash(), fee));
        repository.lockTrades(ledgerId);
        rejectBondHistory(ledgerId, purchase.instrumentId());
        checkOpening(ledgerId, purchase.instrumentId(), false, executionDayProved ? purchase.tradeDate() : null);
        if (target.source() == Source.MANUAL) {
            rejectPositionConflict(ledgerId, purchase.instrumentId());
            if (repository.hasSaleOnOrAfter(ledgerId, purchase.instrumentId(), purchase.tradeDate())) {
                throw new IllegalArgumentException("Purchase on or before a recorded sale requires a separate replay");
            }
        }
        UUID operation = recordCashOperation(target, "BUY", purchase.cash());
        repository.insertInstrumentMovement(operation, purchase.instrumentId(), purchase.quantity(), purchase.unitPrice(),
                purchase.priceCurrency(), purchase.tradeDate());
        purchase.fee().ifPresent(fee -> repository.insertFee(operation, fee));
        return operation;
    }

    @Transactional
    public UUID recordSale(long ownerId, UUID accountId, Sale sale) {
        return recordSale(manualTarget(ownerId, accountId), sale);
    }

    UUID recordSale(Target target, Sale sale) {
        return recordSale(target, sale, true);
    }

    UUID recordSale(Target target, Sale sale, boolean executionDayProved) {
        UUID ledgerId = target.ledgerId();
        sale.fee().ifPresent(fee -> validateIncludedFee(sale.cash(), fee));
        repository.lockTrades(ledgerId);
        rejectBondHistory(ledgerId, sale.instrumentId());
        checkOpening(ledgerId, sale.instrumentId(), false, executionDayProved ? sale.tradeDate() : null);
        if (target.source() == Source.MANUAL) {
            rejectPositionConflict(ledgerId, sale.instrumentId());
            var trades = repository.trades(ledgerId, sale.instrumentId());
            if (trades.stream().anyMatch(trade -> trade.tradeDate().isAfter(sale.tradeDate())
                    || (trade.isPurchase() && trade.tradeDate().equals(sale.tradeDate())))) {
                throw new IllegalArgumentException("Sale conflicts with date-only trade order; replay is not supported");
            }
            if (ManualLedgerPosition.fromFacts(repository.effectiveOpening(ledgerId, sale.instrumentId()).orElse(null), trades)
                    .quantity().compareTo(sale.quantity()) < 0) {
                throw new IllegalArgumentException("Sale exceeds recorded holdings");
            }
        }
        UUID operation = recordCashOperation(target, "SELL", sale.cash());
        repository.insertInstrumentMovement(operation, sale.instrumentId(), sale.quantity().negate(), sale.unitPrice(),
                sale.priceCurrency(), sale.tradeDate());
        sale.fee().ifPresent(fee -> repository.insertFee(operation, fee));
        return operation;
    }

    private void rejectBondHistory(UUID ledgerId, long instrumentId) {
        if (!repository.bondEvents(ledgerId, instrumentId).isEmpty()) {
            throw new IllegalArgumentException("Ordinary trade cannot use an instrument with a bond history");
        }
    }

    /** Projects booked facts only. Use positionSnapshot for coverage-aware reads of a broker account. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ManualLedgerPosition position(long ownerId, UUID accountId, long instrumentId) {
        var ledger = ownedPositionLedger(ownerId, accountId);
        rejectPositionConflict(ledger, instrumentId);
        if (repository.hasUndatedTrade(ledger, instrumentId)) throw new InconsistentHistory("Execution day is not established");
        var result = replayPosition(ledger, instrumentId, MAX_DATE);
        if (result.position() == null) throw new InconsistentHistory("Execution order is not established");
        return result.position();
    }

    public enum QuantityStatus { ESTABLISHED, PARTIAL_HISTORY, BEFORE_OPENING, CONFLICT }

    public record PositionSnapshot(LocalDate asOf, String status, QuantityStatus quantityStatus,
                                   ManualLedgerPosition position, String incompletenessReason, List<HistoryGap> incompleteness) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PositionSnapshot positionSnapshot(long owner, UUID account, long instrument, LocalDate asOf) {
        validateDate(asOf, "Position snapshot needs a date");
        var scope = ownedPositionAccount(owner, account);
        var ledger = scope.id();
        requirePositionInstrument(instrument);
        var opening = repository.opening(ledger, instrument);
        if (opening.filter(o -> asOf.isBefore(o.asOf())).isPresent()) {
            return new PositionSnapshot(asOf, "BEFORE_OPENING", QuantityStatus.BEFORE_OPENING, null, null, List.of());
        }
        // The independently established opening on its own day does not depend on unresolved movements.
        var gaps = scope.broker() && opening.filter(o -> asOf.equals(o.asOf())).isEmpty()
                ? historyGaps.position(ledger, instrument, asOf) : List.<HistoryGap>of();
        if (repository.hasPositionConflict(ledger, instrument, asOf)) {
            return new PositionSnapshot(asOf, "CONFLICT", QuantityStatus.CONFLICT, null, null, gaps);
        }
        boolean undated = repository.hasUndatedTrade(ledger, instrument);
        // A binding proves ownership, not coverage. An opening establishes this instrument only on its own day.
        var completeness = undated || (scope.broker() && opening.filter(o -> asOf.equals(o.asOf())).isEmpty())
                ? QuantityStatus.PARTIAL_HISTORY : QuantityStatus.ESTABLISHED;
        if (completeness == QuantityStatus.PARTIAL_HISTORY && opening.isEmpty()
                && !repository.hasPositionFacts(ledger, instrument, asOf)) {
            return new PositionSnapshot(asOf, undated ? "DATE_PARTIAL" : "PARTIAL_HISTORY", completeness, null, null, gaps);
        }
        try {
            var replay = replayPosition(ledger, instrument, asOf);
            var projection = replay.position();
            if (undated) {
                // Known movements still give a subtotal; an unplaced trade may change all retained cost.
                return new PositionSnapshot(asOf, "DATE_PARTIAL", completeness,
                        new ManualLedgerPosition(projection.quantity(), Optional.empty(), projection.basisDisputed()), null, gaps);
            }
            if (replay.orderPartial()) {
                return new PositionSnapshot(asOf, "ORDER_PARTIAL", QuantityStatus.PARTIAL_HISTORY, projection, null, gaps);
            }
            var status = projection.basisDisputed() ? "BASIS_CONFLICT"
                    : repository.hasActivePositionAdjustment(ledger, instrument, asOf) ? "MANUAL_ADJUSTMENT"
                    : completeness == QuantityStatus.PARTIAL_HISTORY ? "PARTIAL_HISTORY" : "CONFIRMED_FACTS_ONLY";
            return new PositionSnapshot(asOf, status, completeness, projection, null, gaps);
        } catch (InconsistentHistory inconsistentHistory) {
            // A dated sale unsupported by the dated subset may be covered by an execution with an unresolved day.
            if (undated) return new PositionSnapshot(asOf, "DATE_PARTIAL", completeness, null, null, gaps);
            if (inconsistentHistory instanceof InsufficientHoldings && scope.broker()
                    && completeness == QuantityStatus.PARTIAL_HISTORY) {
                // A failed prefix of the known facts does not prove a negative broker holding.
                return new PositionSnapshot(asOf, "PARTIAL_HISTORY", completeness, null, "INSUFFICIENT_HOLDING_HISTORY", gaps);
            }
            // Withdrawal of a manual assertion must not manufacture a quantity for now-inconsistent history.
            return new PositionSnapshot(asOf, "CONFLICT", QuantityStatus.CONFLICT, null, null, gaps);
        }
    }

    private ManualLedgerPosition projectPosition(UUID ledger, long instrument, LocalDate asOf) {
        var result = replayPosition(ledger, instrument, asOf);
        if (result.position() == null || result.orderPartial()) throw new InconsistentHistory("Execution order is not established");
        return result.position();
    }

    private LedgerTradeReplay.Result replayPosition(UUID ledger, long instrument, LocalDate asOf) {
        var bond = bondHistory(ledger, instrument);
        var opening = repository.effectiveOpening(ledger, instrument).filter(o -> !o.asOf().isAfter(asOf)).orElse(null);
        if (!bond.isEmpty()) {
            if (repository.hasOrdinaryTrade(ledger, instrument)) {
                throw new InconsistentHistory("Bond and ordinary histories conflict");
            }
            var quantity = projectBond(bond, asOf).quantity();
            var basis = bond.stream().noneMatch(f -> !f.kind().equals("OPENING") && !f.date().isAfter(asOf))
                    ? ManualLedgerPosition.openingBasis(opening) : null;
            return new LedgerTradeReplay.Result(new ManualLedgerPosition(quantity, Optional.ofNullable(basis)), false);
        }
        var trades = repository.trades(ledger, instrument).stream().filter(t -> !t.tradeDate().isAfter(asOf)).toList();
        return LedgerTradeReplay.project(opening, trades);
    }

    /** Sum recorded facts by currency, not an assertion about an external account balance. */
    @Transactional(readOnly = true)
    public Map<String, BigDecimal> cashTotals(long ownerId, UUID accountId) {
        return repository.cashTotals(ownedLedger(ownerId, accountId), MAX_DATE);
    }

    @Transactional(readOnly = true)
    public Map<String, BigDecimal> cashTotals(long ownerId, UUID accountId, LocalDate asOf) {
        validateDate(asOf, "Cash totals need an as-of date");
        return repository.cashTotals(ownedLedger(ownerId, accountId), asOf);
    }

    private UUID recordCashOperation(Target target, String kind, Cash cash) {
        UUID operation = UUID.randomUUID();
        repository.insertOperation(target, operation, kind);
        repository.insertCashMovement(operation, cash);
        return operation;
    }

    private UUID ownedLedger(long ownerId, UUID accountId) {
        return repository.findLedger(ownerId, accountId)
                .orElseThrow(() -> new NoSuchElementException("Manual account not found"));
    }

    // An included fee describes the same booked cash movement; its currency and cash date must match.
    // Included tax and accrued interest may instead carry a separately evidenced analytical date.
    static void validateIncludedFee(Cash total, Fee fee) {
        Cash component = fee.cash();
        if (fee.treatment() == FeeTreatment.INCLUDED_IN_CASH
                && (!total.currency().equals(component.currency()) || !total.date().equals(component.date())
                || (total.amount().signum() < 0 && total.amount().compareTo(component.amount()) > 0))) {
            throw new IllegalArgumentException("Included fee must be part of the same cash movement");
        }
    }

    static void validateDate(LocalDate date, String nullMessage) {
        Objects.requireNonNull(date, nullMessage);
        // pgjdbc maps the Java extrema to infinity, not a calendar date.
        if (date.isBefore(MIN_DATE) || date.isAfter(MAX_DATE)) {
            throw new IllegalArgumentException("Date is outside the finite manual ledger range");
        }
    }

    private static void validateCurrency(String currency) {
        if (currency == null || !currency.matches("[A-Z]{3}")) {
            throw new IllegalArgumentException("Cash or price currency must be a three-letter code");
        }
    }

    private static void validateNumber(BigDecimal value) {
        if (value == null || value.scale() > MAX_SCALE || value.abs().compareTo(MAX_MAGNITUDE) >= 0) {
            throw new IllegalArgumentException("Exact input exceeds the manual ledger numeric bounds");
        }
    }
}
