package com.mikhail.marketdata.currency;

import com.mikhail.common.domain.Currency;
import com.mikhail.common.marketdata.FxRate;
import com.mikhail.common.marketdata.MarketCalendar;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

@RestController
public class FxController {
    private final CbrExchangeRates rates;

    public FxController(CbrExchangeRates rates) {
        this.rates = rates;
    }

    // Внутренний маршрут: не попадает под публичный прокси /api.
    @PostMapping("/internal/fx")
    public List<FxRate> dailyRates(@RequestBody Request request) {
        LocalDate today = LocalDate.now(MarketCalendar.MOSCOW);
        if (request.dates() == null || request.currencies() == null || request.dates().size() > 366
                || request.dates().stream().anyMatch(date -> date == null || date.isAfter(today)
                        || date.isBefore(LocalDate.of(1998, 1, 1)))
                || request.currencies().stream().anyMatch(java.util.Objects::isNull)) {
            throw new IllegalArgumentException("Некорректные даты или валюты для FX");
        }
        return rates.get(request.dates(), request.currencies());
    }

    public record Request(Set<LocalDate> dates, Set<Currency> currencies) {}
}
