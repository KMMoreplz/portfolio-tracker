package com.mikhail.portfolio.analytics;

import com.mikhail.common.domain.Currency;
import com.mikhail.portfolio.service.ExchangeRateProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

@Service
public class LedgerAnalyticsService {
    private final LedgerAnalyticsRepository repository;
    private final ExchangeRateProvider exchangeRates;

    private final LedgerValuation valuation;

    LedgerAnalyticsService(LedgerAnalyticsRepository repository, ExchangeRateProvider exchangeRates, LedgerValuation valuation) {
        this.repository = repository;
        this.exchangeRates = exchangeRates;
        this.valuation = valuation;
    }

    @Transactional(readOnly = true)
    public List<LedgerAnalyticsRepository.Account> accounts(long owner) { return repository.accounts(owner); }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LedgerFinancials.Result summary(long owner, UUID account, LocalDate day) {
        var facts = repository.facts(owner,account,day);
        var days = List.of(day);
        var fx = rates(facts,days);
        var value = valuation.calculate(facts,days,fx).values().get(day);
        return LedgerFinancials.summarize(facts,day,Currency.RUB,fx,value,firstFact(facts));
    }

    public record Xirr(String status, String reason, String mode, LocalDate from, LocalDate through,
                       String currency, String method, String annualRate, String residual) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Xirr xirr(long owner, UUID account, LocalDate from, LocalDate end, String mode) {
        var facts = repository.facts(owner,account,end);
        if (!facts.scope().manual()) return xirrResult(mode,from,end,"incomplete_history",null);
        boolean inception = "inception".equals(mode);
        var first = firstFact(facts);
        if (inception && (!from.equals(first) || facts.events().stream().anyMatch(e -> "OPENING".equals(e.kind())))) {
            return xirrResult(mode,from,end,"unknown_start",null);
        }
        if (!inception && (first == null || from.isBefore(first))) return xirrResult(mode,from,end,"unconfirmed_start",null);
        if (facts.money().stream().anyMatch(m -> !m.confirmed())) return xirrResult(mode,from,end,"incomplete_history",null);
        var boundaries = inception ? List.of(end) : List.of(from,end);
        var fx = rates(facts,boundaries);
        var values = valuation.calculate(facts,boundaries,fx).values();
        var coefficients = new HashMap<LocalDate,BigDecimal>();
        if (!inception) {
            var start = values.get(from).total();
            if (start == null) return xirrResult(mode,from,end,"unconfirmed_start",null);
            coefficients.put(from,start.negate());
        }
        var terminal = values.get(end).total();
        if (terminal == null) return xirrResult(mode,from,end,"unconfirmed_end",null);
        coefficients.merge(end,terminal,BigDecimal::add);
        for (var m : facts.money()) {
            if (!m.component().equals("CASH") || !(m.kind().equals("DEPOSIT") || m.kind().equals("WITHDRAWAL"))
                    || m.day().isBefore(from) || !inception && m.day().equals(from)) continue;
            var cash = LedgerFinancials.amount(m,Currency.RUB,fx);
            if (cash == null) return xirrResult(mode,from,end,"missing_flow_fx",null);
            coefficients.merge(m.day(),cash.negate(),BigDecimal::add);
        }
        var root = XirrCalculator.solve(from,coefficients);
        return xirrResult(mode,from,end,root.reason(),root);
    }

    public record HistoryPoint(LocalDate date, String value, String reason) {}
    public record History(String currency, String zone, List<HistoryPoint> points,
                          int closeRequests, int positionEventsReplayed, int cashEventsReplayed) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public History history(long owner,UUID account,LocalDate from,LocalDate through) {
        var facts = repository.facts(owner,account,through);
        var days = from.datesUntil(through.plusDays(1)).toList();
        var result = valuation.calculate(facts,days,rates(facts,days));
        var first = firstFact(facts);
        var points = days.stream().map(day -> {
            var value = result.values().get(day);
            if (facts.scope().manual() && (first == null || day.isBefore(first))) return new HistoryPoint(day,null,"before_history");
            return new HistoryPoint(day,LedgerFinancials.decimal(value.total()),value.reason());
        }).toList();
        return new History("RUB","Europe/Moscow",points,result.marketRequests(),result.positionEventsReplayed(),result.cashEventsReplayed());
    }

    private static LocalDate firstFact(LedgerAnalyticsRepository.Facts facts) {
        return java.util.stream.Stream.concat(facts.events().stream().map(LedgerAnalyticsRepository.Event::day),
                        facts.money().stream().filter(LedgerAnalyticsRepository.Money::confirmed).map(LedgerAnalyticsRepository.Money::day))
                .min(LocalDate::compareTo).orElse(null);
    }

    private static Xirr xirrResult(String mode,LocalDate from,LocalDate end,String reason,XirrCalculator.Root root) {
        return new Xirr(reason == null ? "confirmed" : "unavailable",reason,mode,from,end,"RUB","ACT/365F",
                root == null ? null : LedgerFinancials.decimal(root.rate()),root == null ? null : LedgerFinancials.decimal(root.residual()));
    }

    private ExchangeRateProvider.Book rates(LedgerAnalyticsRepository.Facts facts,List<LocalDate> extra) {
        var dates = new HashSet<>(extra);
        var currencies = new HashSet<Currency>();
        if (!extra.isEmpty()) facts.instruments().forEach(i -> {
            var c = Currency.fromCode(i.currency());
            if (c != null && c != Currency.RUB) currencies.add(c);
        });
        facts.money().stream().filter(LedgerAnalyticsRepository.Money::confirmed).forEach(m -> {
            var c = Currency.fromCode(m.currency());
            if (c != null && c != Currency.RUB) { dates.add(m.day()); currencies.add(c); }
        });
        facts.events().forEach(e -> {
            var c = e.openingCurrency() == null ? null : Currency.fromCode(e.openingCurrency());
            if (c != null && c != Currency.RUB) { dates.add(e.day()); currencies.add(c); }
        });
        return exchangeRates.load(dates,currencies,Currency.RUB);
    }
}
