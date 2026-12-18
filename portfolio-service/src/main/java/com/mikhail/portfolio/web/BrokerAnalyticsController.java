package com.mikhail.portfolio.web;

import com.mikhail.portfolio.analytics.BrokerAnalyticsModel;
import com.mikhail.portfolio.analytics.BrokerAnalyticsService;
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

import java.util.UUID;

/** Аналитика выбранного брокерского источника: только чтение, владелец берётся из сессии. */
@RestController
@RequestMapping("/api/broker-connections")
public class BrokerAnalyticsController {
    private final BrokerAnalyticsService analytics;

    public BrokerAnalyticsController(BrokerAnalyticsService analytics) {
        this.analytics = analytics;
    }

    @GetMapping("/{account}/analytics")
    ResponseEntity<BrokerAnalyticsModel.Analytics> analytics(@AuthenticationPrincipal SessionUser user,
                                                             @PathVariable UUID account,
                                                             @RequestParam(defaultValue = "MONTH") String period) {
        if (period == null || !period.matches("(?i)MONTH|QUARTER|YEAR|ALL")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        BrokerAnalyticsModel.Analytics result;
        try {
            result = analytics.analytics(user.userId(), account, period);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        } catch (RuntimeException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        // Нет выбранного источника, доступ отозван или счёт чужой — данные не отдаются вовсе.
        if ("unavailable".equals(result.status()) && result.reasons().contains("source_unavailable")) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }
}
