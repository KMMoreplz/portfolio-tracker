package com.mikhail.portfolio.ledger;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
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

    public ManualLedgerService(ManualLedgerRepository repository) {
        this.repository = repository;
    }

    public record Account(UUID accountId, UUID ledgerId) {}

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

    @Transactional
    public Account openManualAccount(long ownerId) {
        var account = new Account(UUID.randomUUID(), UUID.randomUUID());
        repository.insertAccount(ownerId, account);
        return account;
    }

    @Transactional
    public UUID recordDeposit(long ownerId, UUID accountId, Cash cash) {
        UUID ledgerId = ownedLedger(ownerId, accountId);
        if (cash.amount().signum() <= 0) {
            throw new IllegalArgumentException("Deposit must be a cash inflow");
        }
        return recordCashOperation(ownerId, ledgerId, "DEPOSIT", cash);
    }

    @Transactional
    public UUID recordPurchase(long ownerId, UUID accountId, Purchase purchase) {
        UUID ledgerId = ownedLedger(ownerId, accountId);
        purchase.fee().ifPresent(fee -> validateIncludedFee(purchase.cash(), fee));
        UUID operation = recordCashOperation(ownerId, ledgerId, "BUY", purchase.cash());
        repository.insertInstrumentMovement(operation, purchase);
        purchase.fee().ifPresent(fee -> repository.insertFee(operation, fee));
        return operation;
    }

    /** Sum recorded facts by currency, not an assertion about an external account balance. */
    @Transactional(readOnly = true)
    public Map<String, BigDecimal> cashTotals(long ownerId, UUID accountId) {
        return repository.cashTotals(ownedLedger(ownerId, accountId));
    }

    private UUID recordCashOperation(long ownerId, UUID ledgerId, String kind, Cash cash) {
        UUID operation = UUID.randomUUID();
        repository.insertOperation(ownerId, ledgerId, operation, kind);
        repository.insertCashMovement(operation, cash);
        return operation;
    }

    private UUID ownedLedger(long ownerId, UUID accountId) {
        return repository.findLedger(ownerId, accountId)
                .orElseThrow(() -> new NoSuchElementException("Manual account not found"));
    }

    private static void validateIncludedFee(Cash total, Fee fee) {
        Cash component = fee.cash();
        if (fee.treatment() == FeeTreatment.INCLUDED_IN_CASH
                && (!total.currency().equals(component.currency()) || !total.date().equals(component.date())
                || total.amount().compareTo(component.amount()) > 0)) {
            throw new IllegalArgumentException("Included fee must be part of the same cash movement");
        }
    }

    private static void validateDate(LocalDate date, String nullMessage) {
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
