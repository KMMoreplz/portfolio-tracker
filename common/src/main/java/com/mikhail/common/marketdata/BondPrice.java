package com.mikhail.common.marketdata;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;

/** Доказанные компоненты денежной оценки одной облигации; не цена исполнения операции. */
public record BondPrice(BigDecimal cleanPercent, BigDecimal nominal, BigDecimal accruedInterest, LocalDate marketDate) {
    public boolean isValid() {
        return marketDate != null && valid(cleanPercent, false) && valid(nominal, false) && valid(accruedInterest, true);
    }

    public BigDecimal dirtyPrice() {
        return nominal.multiply(cleanPercent).movePointLeft(2).add(accruedInterest).setScale(8, RoundingMode.HALF_UP);
    }

    private static boolean valid(BigDecimal amount, boolean allowZero) {
        return amount != null && (allowZero ? amount.signum() >= 0 : amount.signum() > 0)
                && amount.compareTo(new BigDecimal("999999999999.999999999")) <= 0
                && amount.stripTrailingZeros().scale() <= 9;
    }
}
