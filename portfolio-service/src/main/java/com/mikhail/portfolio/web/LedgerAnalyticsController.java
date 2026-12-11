package com.mikhail.portfolio.web;

import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.portfolio.analytics.LedgerAnalyticsRepository.Account;
import com.mikhail.portfolio.analytics.LedgerAnalyticsService;
import com.mikhail.portfolio.analytics.LedgerFinancials;
import com.mikhail.portfolio.error.InvalidCredentialsException;
import com.mikhail.portfolio.repository.UserRepository;
import com.mikhail.portfolio.security.SessionUser;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;

@RestController
@RequestMapping("/api/ledger-accounts")
public class LedgerAnalyticsController {
    private final LedgerAnalyticsService analytics;
    private final UserRepository users;
    private final com.mikhail.portfolio.analytics.LedgerPayoutCalendar payoutCalendar;

    public LedgerAnalyticsController(LedgerAnalyticsService analytics, UserRepository users,
                                     com.mikhail.portfolio.analytics.LedgerPayoutCalendar payoutCalendar) {
        this.analytics = analytics;
        this.users = users;
        this.payoutCalendar = payoutCalendar;
    }

    @GetMapping
    public List<Account> accounts(@AuthenticationPrincipal SessionUser user) { return analytics.accounts(owner(user)); }

    @GetMapping("/{accountId}/analytics")
    public ResponseEntity<LedgerFinancials.Result> summary(@AuthenticationPrincipal SessionUser user, @PathVariable UUID accountId,
                                                           @RequestParam(required = false) LocalDate asOf) {
        var today = LocalDate.now(MarketCalendar.MOSCOW);
        if (asOf != null && (asOf.isAfter(today) || asOf.getYear() < 1)) return ResponseEntity.badRequest().build();
        try {
            return ResponseEntity.ok(analytics.summary(owner(user),accountId,asOf == null ? today : asOf));
        } catch (NoSuchElementException ignored) {
            return ResponseEntity.notFound().build();
        }
    }

    @GetMapping("/{accountId}/analytics/xirr")
    public ResponseEntity<LedgerAnalyticsService.Xirr> xirr(@AuthenticationPrincipal SessionUser user, @PathVariable UUID accountId,
            @RequestParam LocalDate from, @RequestParam LocalDate through, @RequestParam(defaultValue = "inception") String mode,
            @RequestParam(defaultValue = "false") boolean forceRefresh) {
        if (from.getYear() < 1 || !from.isBefore(through) || !through.isBefore(LocalDate.now(MarketCalendar.MOSCOW))
                || !("inception".equals(mode) || "confirmed".equals(mode))) return ResponseEntity.badRequest().build();
        try {
            return ResponseEntity.ok(analytics.xirr(owner(user),accountId,from,through,mode,forceRefresh));
        } catch (NoSuchElementException ignored) {
            return ResponseEntity.notFound().build();
        }
    }

    @GetMapping("/{accountId}/analytics/history")
    public ResponseEntity<LedgerAnalyticsService.History> history(@AuthenticationPrincipal SessionUser user, @PathVariable UUID accountId,
            @RequestParam LocalDate from, @RequestParam LocalDate through,
            @RequestParam(defaultValue = "false") boolean forceRefresh) {
        if (from.getYear() < 1 || from.isAfter(through) || !through.isBefore(LocalDate.now(MarketCalendar.MOSCOW))
                || java.time.temporal.ChronoUnit.DAYS.between(from,through) > 3660) return ResponseEntity.badRequest().build();
        try {
            return ResponseEntity.ok(analytics.history(owner(user),accountId,from,through,forceRefresh));
        } catch (NoSuchElementException ignored) {
            return ResponseEntity.notFound().build();
        }
    }

    @PostMapping("/{accountId}/analytics/recheck")
    public ResponseEntity<Void> recheck(@AuthenticationPrincipal SessionUser user, @PathVariable UUID accountId) {
        try {
            analytics.recheckHistory(owner(user), accountId);
            return ResponseEntity.noContent().build();
        } catch (NoSuchElementException ignored) {
            return ResponseEntity.notFound().build();
        }
    }

    @GetMapping("/{accountId}/analytics/calendar")
    public ResponseEntity<com.mikhail.portfolio.analytics.LedgerPayoutCalendar.Calendar> calendar(
            @AuthenticationPrincipal SessionUser user,@PathVariable UUID accountId,@RequestParam(required = false) LocalDate asOf) {
        var today = LocalDate.now(MarketCalendar.MOSCOW);
        if (asOf != null && (asOf.isAfter(today) || asOf.getYear() < 1)) return ResponseEntity.badRequest().build();
        try {
            return ResponseEntity.ok(payoutCalendar.calendar(owner(user),accountId,asOf == null ? today : asOf));
        } catch (NoSuchElementException ignored) {
            return ResponseEntity.notFound().build();
        }
    }

    @GetMapping("/{accountId}/analytics/benchmark")
    public ResponseEntity<LedgerAnalyticsService.Benchmark> benchmark(@AuthenticationPrincipal SessionUser user,@PathVariable UUID accountId,
            @RequestParam LocalDate from,@RequestParam LocalDate through,
            @RequestParam(defaultValue = "false") boolean forceRefresh) {
        if (from.getYear() < 1 || !from.isBefore(through) || !through.isBefore(LocalDate.now(MarketCalendar.MOSCOW))) {
            return ResponseEntity.badRequest().build();
        }
        try {
            return ResponseEntity.ok(analytics.benchmark(owner(user),accountId,from,through,forceRefresh));
        } catch (NoSuchElementException ignored) {
            return ResponseEntity.notFound().build();
        }
    }

    private long owner(SessionUser user) {
        var identity = PortfolioPrincipal.ownerIdentity(user);
        return users.findById(identity.userId()).filter(row -> row.getEmail().equals(identity.subject()))
                .orElseThrow(InvalidCredentialsException::new).getId();
    }
}
