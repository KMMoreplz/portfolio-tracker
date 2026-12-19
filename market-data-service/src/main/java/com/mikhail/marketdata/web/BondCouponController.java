package com.mikhail.marketdata.web;

import com.mikhail.common.marketdata.BondCouponSchedule;
import com.mikhail.marketdata.provider.MoexBondCouponProvider;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

/**
 * Внутренний маршрут расписания купонов облигации по ISIN (не публикуется через frontend nginx).
 */
@RestController
@RequestMapping("/internal/bonds")
public class BondCouponController {
    private final MoexBondCouponProvider provider;

    public BondCouponController(MoexBondCouponProvider provider) {
        this.provider = provider;
    }

    @GetMapping("/{isin}/coupons")
    public ResponseEntity<BondCouponSchedule> coupons(
            @PathVariable String isin,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate till) {
        if (isin == null || !isin.matches("[A-Z]{2}[A-Z0-9]{9}[0-9]")
                || from == null || till == null || from.isAfter(till) || till.isAfter(from.plusDays(366))) {
            throw new IllegalArgumentException("Некорректный ISIN или диапазон дат");
        }
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(provider.findCoupons(isin, from, till));
    }
}
