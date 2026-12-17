package com.mikhail.telegrambot.support;

import com.mikhail.telegrambot.error.PortfolioServiceUnavailableException;
import com.mikhail.telegrambot.db.ChatBinding;
import java.time.OffsetDateTime;
import com.mikhail.telegrambot.error.TokenExpiredException;
import com.mikhail.telegrambot.portfolio.DividendCalendar;
import com.mikhail.telegrambot.portfolio.DividendItem;
import com.mikhail.telegrambot.portfolio.LinkResult;
import com.mikhail.telegrambot.portfolio.PortfolioClient;
import com.mikhail.telegrambot.portfolio.PortfolioInfo;
import com.mikhail.telegrambot.portfolio.PortfolioMetrics;
import com.mikhail.telegrambot.portfolio.PositionValue;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Тестовая заглушка portfolio-service: настраиваемые ответы и флаги
 * ошибок для проверки устойчивости бота.
 */
public class StubPortfolioClient implements PortfolioClient {

    public LinkResult linkResult;
    public PendingLink challenge;
    public int revocations;
    public boolean linkUnavailable;
    public final List<PortfolioInfo> portfolios = new ArrayList<>();
    public final Map<Long, PortfolioMetrics> metrics = new HashMap<>();
    public final Map<Long, DividendCalendar> calendars = new HashMap<>();
    public final List<LedgerAccountInfo> ledgerAccounts = new ArrayList<>();
    public final Map<java.util.UUID, LedgerAccountView> ledgerSummaries = new HashMap<>();
    public final Map<java.util.UUID, LedgerCalendarView> ledgerCalendars = new HashMap<>();
    public BigDecimal threshold;
    public boolean tokenExpired;
    public boolean unavailable;
    public boolean legacyMetricsForbidden;
    public int legacyMetricCalls;

    /** Удобный помощник: портфель с одной позицией-тикером. */
    public void addPortfolioWithTicker(long portfolioId, String ticker) {
        portfolios.add(new PortfolioInfo(portfolioId, "Портфель " + portfolioId, "RUB"));
        metrics.put(portfolioId, new PortfolioMetrics(portfolioId, "Портфель " + portfolioId, "RUB",
                new BigDecimal("1000"), new BigDecimal("900"), new BigDecimal("100"),
                new BigDecimal("11.11"), BigDecimal.ZERO,
                List.of(new PositionValue(ticker, null, new BigDecimal("1000"), "RUB",
                        new BigDecimal("11.11"), new BigDecimal("100"))), "FRESH"));
    }

    @Override
    public Optional<PendingLink> propose(String code, long chatId, String proof) {
        if (linkUnavailable) {
            throw new PortfolioServiceUnavailableException("portfolio-service недоступен", null);
        }
        return Optional.ofNullable(challenge);
    }

    @Override
    public Optional<LinkResult> result(long chatId, String proof) {
        if (linkUnavailable) throw new PortfolioServiceUnavailableException("portfolio-service недоступен", null);
        return Optional.ofNullable(linkResult);
    }

    @Override
    public Optional<Resume> resume(long chatId, String proof) {
        if (linkUnavailable) throw new PortfolioServiceUnavailableException("portfolio-service недоступен", null);
        return linkResult != null ? Optional.of(linkResult) : Optional.ofNullable(challenge);
    }

    @Override
    public void revoke(ChatBinding binding) {
        check();
        revocations++;
    }

    @Override
    public void cancel(long chatId, String proof) {
        check();
        revocations++;
    }

    @Override
    public List<PortfolioInfo> listPortfolios(ChatBinding binding) {
        check();
        return List.copyOf(portfolios);
    }

    @Override
    public Optional<PortfolioMetrics> metrics(ChatBinding binding, long portfolioId) {
        check();
        legacyMetricCalls++;
        if (legacyMetricsForbidden) throw new PortfolioServiceUnavailableException("legacy unavailable", null);
        return Optional.ofNullable(metrics.get(portfolioId));
    }

    @Override
    public DividendCalendar dividendCalendar(ChatBinding binding, long portfolioId) {
        check();
        return calendars.getOrDefault(portfolioId,
                new DividendCalendar(portfolioId, "RUB", true, List.of()));
    }

    @Override
    public Optional<BigDecimal> priceAlertThreshold(ChatBinding binding) {
        check();
        return Optional.ofNullable(threshold);
    }

    @Override
    public List<LedgerAccountInfo> listLedgerAccounts(ChatBinding binding) {
        check();
        return List.copyOf(ledgerAccounts);
    }

    @Override
    public Optional<LedgerAccountView> ledgerSummary(ChatBinding binding, LedgerAccountInfo account) {
        check();
        return Optional.ofNullable(ledgerSummaries.get(account.accountId()));
    }

    @Override
    public Optional<LedgerCalendarView> ledgerCalendar(ChatBinding binding, java.util.UUID accountId) {
        check();
        return Optional.ofNullable(ledgerCalendars.get(accountId));
    }

    private void check() {
        if (unavailable) {
            throw new PortfolioServiceUnavailableException("portfolio-service недоступен", null);
        }
        if (tokenExpired) {
            throw new TokenExpiredException();
        }
    }

    /** Помощник: дивидендная выплата в календаре портфеля. */
    public void addDividend(long portfolioId, DividendItem item) {
        DividendCalendar existing = calendars.getOrDefault(portfolioId,
                new DividendCalendar(portfolioId, "RUB", true, List.of()));
        List<DividendItem> items = new ArrayList<>(existing.items());
        items.add(item);
        calendars.put(portfolioId, new DividendCalendar(portfolioId, "RUB", true, items));
    }
}
