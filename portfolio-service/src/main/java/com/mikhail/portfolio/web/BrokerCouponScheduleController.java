package com.mikhail.portfolio.web;

import com.mikhail.portfolio.analytics.BrokerCouponScheduleService;
import com.mikhail.portfolio.security.SessionUser;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.YearMonth;
import java.util.UUID;

/** Ожидаемые будущие купоны выбранного брокерского счёта: только чтение, владелец из сессии. */
@RestController
@RequestMapping("/api/broker-connections")
public class BrokerCouponScheduleController {
    private final BrokerCouponScheduleService schedule;

    public BrokerCouponScheduleController(BrokerCouponScheduleService schedule) {
        this.schedule = schedule;
    }

    @GetMapping("/{account}/expected-coupons")
    ResponseEntity<BrokerCouponScheduleService.ExpectedCoupons> expectedCoupons(
            @AuthenticationPrincipal SessionUser user,
            @PathVariable UUID account,
            @RequestParam(required = false) String month) {
        YearMonth requested = null;
        if (month != null && !month.isBlank()) {
            if (!month.matches("\\d{4}-(0[1-9]|1[0-2])")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            }
            requested = YearMonth.parse(month);
        }
        BrokerCouponScheduleService.ExpectedCoupons result;
        try {
            result = schedule.expectedCoupons(user.userId(), account, requested);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        } catch (RuntimeException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        if ("unavailable".equals(result.status()) && "source_unavailable".equals(result.reason())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }
}
