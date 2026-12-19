package com.mikhail.common.marketdata;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * Расписание будущих/периодных купонных выплат по конкретному выпуску облигации (ISIN).
 * Это данные уровня выпуска из рыночного источника, не факт зачисления на счёт владельца.
 */
public record BondCouponSchedule(
        String isin,
        String status,
        String source,
        LocalDate coveredFrom,
        LocalDate coveredThrough,
        List<Coupon> coupons,
        String reason
) {
    public static final String STATUS_AVAILABLE = "available";
    public static final String STATUS_PARTIAL = "partial";
    public static final String STATUS_NOT_FOUND = "not_found";
    public static final String STATUS_UNAVAILABLE = "unavailable";

    public BondCouponSchedule {
        Objects.requireNonNull(status, "status");
        coupons = coupons == null ? List.of() : List.copyOf(coupons);
    }

    public static BondCouponSchedule notFound(String isin, String source, LocalDate from, LocalDate through) {
        return new BondCouponSchedule(isin, STATUS_NOT_FOUND, source, from, through, List.of(), "bond_not_covered");
    }

    public static BondCouponSchedule unavailable(String isin, String source, LocalDate from, LocalDate through, String reason) {
        return new BondCouponSchedule(isin, STATUS_UNAVAILABLE, source, from, through, List.of(), reason);
    }

    /**
     * Одна плановая купонная выплата на одну бумагу в валюте номинала/купона.
     * Неизвестные сумма или валюта остаются {@code null}, никогда не заменяются нулём.
     */
    public record Coupon(String isin, LocalDate couponDate, String amountPerBond, String currency, String reason) {
        public Coupon {
            Objects.requireNonNull(isin, "isin");
            Objects.requireNonNull(couponDate, "couponDate");
        }
    }
}
