package com.mikhail.portfolio.ledger;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/** An empty basis means not applicable for zero holdings, or unknown for a nonzero holding. */
public record ManualLedgerPosition(BigDecimal quantity, Optional<Basis> basis) {
    /** The known fee part is a subtotal when conversion of a separate fee is unresolved. */
    public record Basis(String currency, ExactAmount acquisitionCost, ExactAmount knownCapitalizedPurchaseFee,
                        boolean capitalizedPurchaseFeeComplete) {
        public Optional<ExactAmount> capitalizedPurchaseFee() {
            return capitalizedPurchaseFeeComplete ? Optional.of(knownCapitalizedPurchaseFee) : Optional.empty();
        }

        public Optional<ExactAmount> totalCost() {
            return capitalizedPurchaseFee().map(acquisitionCost::plus);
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

        private ExactAmount retain(BigDecimal remaining, BigDecimal before) {
            var ratioNumerator = of(remaining);
            var ratioDenominator = of(before);
            return new ExactAmount(numerator.multiply(ratioNumerator.numerator).multiply(ratioDenominator.denominator),
                    denominator.multiply(ratioNumerator.denominator).multiply(ratioDenominator.numerator));
        }

        public BigDecimal toDecimal(int scale) {
            return new BigDecimal(numerator).divide(new BigDecimal(denominator), scale, RoundingMode.HALF_EVEN);
        }
    }

    static ManualLedgerPosition fromTrades(List<ManualLedgerRepository.TradeFact> trades) {
        var quantity = BigDecimal.ZERO;
        Basis basis = null;
        LocalDate previousDay = null;
        boolean previousWasPurchase = false;
        for (var trade : trades) {
            if (trade.tradeDate().equals(previousDay) && previousWasPurchase != trade.isPurchase()) {
                throw new IllegalStateException("Mixed trade sides lack execution order on the same day");
            }
            var nextQuantity = quantity.add(trade.quantity());
            if (nextQuantity.signum() < 0) {
                throw new IllegalStateException("Manual trade history has negative holdings");
            }
            if (trade.isPurchase()) {
                basis = addPurchase(basis, quantity, trade);
            } else if (nextQuantity.signum() == 0) {
                basis = null;
            } else if (basis != null) {
                basis = new Basis(basis.currency(), basis.acquisitionCost().retain(nextQuantity, quantity),
                        basis.knownCapitalizedPurchaseFee().retain(nextQuantity, quantity),
                        basis.capitalizedPurchaseFeeComplete());
            }
            quantity = nextQuantity;
            previousDay = trade.tradeDate();
            previousWasPurchase = trade.isPurchase();
        }
        return new ManualLedgerPosition(quantity, Optional.ofNullable(basis));
    }

    private static Basis addPurchase(Basis basis, BigDecimal alreadyHeld, ManualLedgerRepository.TradeFact trade) {
        var currency = trade.cashCurrency();
        boolean feeComparable = trade.feeAmount() == null || currency.equals(trade.feeCurrency());
        if (!currency.equals(trade.priceCurrency()) || (trade.feeIncluded() && !feeComparable)
                || (alreadyHeld.signum() > 0 && (basis == null || !currency.equals(basis.currency())))) {
            return null;
        }
        var fee = feeComparable && trade.feeAmount() != null ? trade.feeAmount().negate() : BigDecimal.ZERO;
        var netPurchaseCost = trade.cashAmount().negate().subtract(trade.feeIncluded() ? fee : BigDecimal.ZERO);
        if (netPurchaseCost.signum() < 0) {
            throw new IllegalStateException("Included fee exceeds purchase cash");
        }
        var purchaseCost = ExactAmount.of(netPurchaseCost);
        var knownFee = ExactAmount.of(fee);
        if (basis == null) {
            return new Basis(currency, purchaseCost, knownFee, feeComparable);
        }
        return new Basis(currency, basis.acquisitionCost().plus(purchaseCost),
                basis.knownCapitalizedPurchaseFee().plus(knownFee), basis.capitalizedPurchaseFeeComplete() && feeComparable);
    }
}
