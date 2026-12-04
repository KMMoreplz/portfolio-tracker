package com.mikhail.portfolio.ledger;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/** An empty basis means not applicable for zero holdings, or unknown for a nonzero holding. */
public record ManualLedgerPosition(BigDecimal quantity, Optional<Basis> basis, boolean basisDisputed) {
    ManualLedgerPosition(BigDecimal quantity, Optional<Basis> basis) {
        this(quantity, basis, false);
    }

    static class InconsistentHistory extends IllegalStateException {
        InconsistentHistory(String message) {
            super(message);
        }
    }

    static final class InsufficientHoldings extends InconsistentHistory {
        InsufficientHoldings() {
            super("Trade history has negative holdings");
        }
    }

    /** Independently known basis components. A null value means unknown, not zero. */
    public record Basis(String currency, ExactAmount acquisitionCost, ExactAmount knownCapitalizedPurchaseFee,
                        boolean capitalizedPurchaseFeeComplete, ExactAmount confirmedTotal) {
        public Optional<ExactAmount> capitalizedPurchaseFee() {
            return capitalizedPurchaseFeeComplete ? Optional.of(knownCapitalizedPurchaseFee) : Optional.empty();
        }

        public Optional<ExactAmount> totalCost() {
            return Optional.ofNullable(confirmedTotal);
        }

        private Basis plus(Basis next) {
            var knownFee = knownCapitalizedPurchaseFee == null ? next.knownCapitalizedPurchaseFee
                    : next.knownCapitalizedPurchaseFee == null ? knownCapitalizedPurchaseFee
                    : knownCapitalizedPurchaseFee.plus(next.knownCapitalizedPurchaseFee);
            return new Basis(currency, exactSum(acquisitionCost, next.acquisitionCost), knownFee,
                    capitalizedPurchaseFeeComplete && next.capitalizedPurchaseFeeComplete,
                    exactSum(confirmedTotal, next.confirmedTotal));
        }

        private Basis retain(BigDecimal remaining, BigDecimal before) {
            return new Basis(currency, proportional(acquisitionCost, remaining, before),
                    proportional(knownCapitalizedPurchaseFee, remaining, before), capitalizedPurchaseFeeComplete,
                    proportional(confirmedTotal, remaining, before));
        }

        private Basis ifAnyComponentKnown() {
            return acquisitionCost == null && knownCapitalizedPurchaseFee == null && confirmedTotal == null ? null : this;
        }

        private static ExactAmount exactSum(ExactAmount left, ExactAmount right) {
            return left == null || right == null ? null : left.plus(right);
        }

        private static ExactAmount proportional(ExactAmount value, BigDecimal remaining, BigDecimal before) {
            return value == null ? null : value.retain(remaining, before);
        }
    }

    /** Partial sales can produce a non-terminating decimal; do not round the persisted facts or each sale. */
    public record ExactAmount(BigInteger numerator, BigInteger denominator) {
        public ExactAmount {
            if (denominator.signum() <= 0) {
                throw new IllegalArgumentException("Denominator must be positive");
            }
            var gcd = numerator.gcd(denominator);
            numerator = numerator.divide(gcd);
            denominator = denominator.divide(gcd);
        }

        private static ExactAmount of(BigDecimal value) {
            var normalized = value.stripTrailingZeros();
            if (normalized.scale() < 0) {
                return new ExactAmount(normalized.toBigIntegerExact(), BigInteger.ONE);
            }
            return new ExactAmount(normalized.unscaledValue(), BigInteger.TEN.pow(normalized.scale()));
        }

        private ExactAmount plus(ExactAmount other) {
            return new ExactAmount(numerator.multiply(other.denominator).add(other.numerator.multiply(denominator)),
                    denominator.multiply(other.denominator));
        }

        ExactAmount retain(BigDecimal remaining, BigDecimal before) {
            var ratioNumerator = of(remaining);
            var ratioDenominator = of(before);
            return new ExactAmount(numerator.multiply(ratioNumerator.numerator).multiply(ratioDenominator.denominator),
                    denominator.multiply(ratioNumerator.denominator).multiply(ratioDenominator.numerator));
        }

        public BigDecimal toDecimal(int scale) {
            return new BigDecimal(numerator).divide(new BigDecimal(denominator), scale, RoundingMode.HALF_EVEN);
        }
    }

    static Basis openingBasis(ManualLedgerRepository.Opening opening) {
        return opening == null || opening.cost() == null ? null : new Basis(opening.cost().currency(), null, null,
                false, ExactAmount.of(opening.cost().amount()));
    }

    static ManualLedgerPosition fromFacts(ManualLedgerRepository.Opening opening, List<ManualLedgerRepository.TradeFact> trades) {
        var position = startingAt(opening);
        LocalDate previousDay = null;
        boolean previousWasPurchase = false;
        for (var trade : trades) {
            if (trade.tradeDate().equals(previousDay) && previousWasPurchase != trade.isPurchase()) {
                throw new InconsistentHistory("Mixed trade sides lack execution order on the same day");
            }
            position = position.apply(trade);
            previousDay = trade.tradeDate();
            previousWasPurchase = trade.isPurchase();
        }
        return position;
    }

    static ManualLedgerPosition startingAt(ManualLedgerRepository.Opening opening) {
        return new ManualLedgerPosition(opening == null ? BigDecimal.ZERO : opening.quantity(), Optional.ofNullable(openingBasis(opening)));
    }

    ManualLedgerPosition apply(ManualLedgerRepository.TradeFact trade) {
        var next = quantity.add(trade.quantity()).stripTrailingZeros();
        if (next.signum() < 0) throw new InsufficientHoldings();
        var value = basis.orElse(null);
        if (trade.adjusted() || next.signum() == 0) {
            // A manual quantity decision cannot establish cost or cash for the changed part.
            value = null;
        } else if (trade.isPurchase()) {
            value = addPurchase(value, quantity, trade);
        } else if (value != null) {
            value = value.retain(next, quantity);
        }
        return new ManualLedgerPosition(next, Optional.ofNullable(value),
                next.signum() != 0 && (basisDisputed || trade.cashDisputed() || trade.feeDisputed()));
    }

    private static Basis addPurchase(Basis basis, BigDecimal alreadyHeld, ManualLedgerRepository.TradeFact trade) {
        var currency = trade.cashCurrency();
        boolean feeComparable = trade.feeAmount() == null || currency.equals(trade.feeCurrency());
        if (!currency.equals(trade.priceCurrency()) || (trade.feeIncluded() && !feeComparable)
                || (alreadyHeld.signum() > 0 && (basis == null || !currency.equals(basis.currency())))) {
            return null;
        }
        // If only the fee is disputed, separate cash remains the acquisition cost; inclusive cash remains the total.
        var cash = trade.cashDisputed() || trade.cashCanceled() ? null : trade.cashAmount().negate();
        // A canceled separately booked fee has no effect; the split of an independently booked inclusive payment is unknown.
        boolean feeComplete = !trade.feeDisputed() && !(trade.cashCanceled() && trade.feeIncluded())
                && (trade.feeCanceled() ? !trade.feeIncluded()
                : feeComparable && (trade.feeAmount() != null || cash != null));
        var fee = !feeComplete ? null : trade.feeAmount() == null || trade.feeCanceled() ? BigDecimal.ZERO : trade.feeAmount().negate();
        var acquisition = cash == null ? null : !trade.feeIncluded() ? cash : fee == null ? null : cash.subtract(fee);
        var total = cash == null ? null : trade.feeIncluded() ? cash : fee == null ? null : cash.add(fee);
        if (acquisition != null && acquisition.signum() < 0) {
            throw new InconsistentHistory("Included fee exceeds purchase cash");
        }
        var purchase = new Basis(currency, exact(acquisition), exact(fee), feeComplete, exact(total));
        return (basis == null ? purchase : basis.plus(purchase)).ifAnyComponentKnown();
    }

    private static ExactAmount exact(BigDecimal amount) {
        return amount == null ? null : ExactAmount.of(amount);
    }
}
