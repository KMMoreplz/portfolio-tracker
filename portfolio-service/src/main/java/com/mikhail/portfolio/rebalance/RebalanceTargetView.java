package com.mikhail.portfolio.rebalance;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Сохранённое или ещё не настроенное правило целевой аллокации для журнала счёта.
 */
public record RebalanceTargetView(
        UUID accountId,
        boolean configured,
        Integer equityPercent,
        Integer bondPercent,
        BigDecimal deviationThresholdPp,
        BigDecimal minAmountRub,
        Instant updatedAt
) {
    public static final BigDecimal DEFAULT_DEVIATION_THRESHOLD_PP = new BigDecimal("5.00");
    public static final BigDecimal DEFAULT_MIN_AMOUNT_RUB = new BigDecimal("1000.00");

    public static RebalanceTargetView unconfigured(UUID accountId) {
        return new RebalanceTargetView(
                accountId,
                false,
                null,
                null,
                DEFAULT_DEVIATION_THRESHOLD_PP,
                DEFAULT_MIN_AMOUNT_RUB,
                null);
    }
}
