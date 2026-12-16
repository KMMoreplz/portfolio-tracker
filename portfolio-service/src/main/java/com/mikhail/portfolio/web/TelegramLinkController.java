package com.mikhail.portfolio.web;

import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.portfolio.analytics.LedgerAnalyticsService;
import com.mikhail.portfolio.analytics.LedgerFinancials;
import com.mikhail.portfolio.analytics.LedgerPayoutCalendar;
import com.mikhail.portfolio.broker.BrokerConnections;
import com.mikhail.portfolio.ledger.LedgerAccountService;
import com.mikhail.portfolio.model.User;
import com.mikhail.portfolio.service.DividendCalendarService;
import com.mikhail.portfolio.service.MetricsService;
import com.mikhail.portfolio.service.PortfolioService;
import com.mikhail.portfolio.service.PortfolioService.OwnerIdentity;
import com.mikhail.portfolio.service.SettingsService;
import com.mikhail.portfolio.service.TelegramLinkService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;

@RestController
@RequestMapping("/api/telegram")
public class TelegramLinkController {
    private static final String CHAT = "X-Telegram-Chat-Id";
    private static final String GRANT = "X-Telegram-Grant";

    private final TelegramLinkService links;
    private final PortfolioService portfolios;
    private final MetricsService metrics;
    private final DividendCalendarService calendar;
    private final SettingsService settings;
    private final LedgerAnalyticsService ledgerAnalytics;
    private final LedgerAccountService ledgerAccounts;
    private final LedgerPayoutCalendar ledgerCalendar;
    private final ObjectProvider<BrokerConnections> brokerConnections;

    public TelegramLinkController(TelegramLinkService links, PortfolioService portfolios,
                                  MetricsService metrics, DividendCalendarService calendar, SettingsService settings,
                                  LedgerAnalyticsService ledgerAnalytics, LedgerAccountService ledgerAccounts,
                                  LedgerPayoutCalendar ledgerCalendar, ObjectProvider<BrokerConnections> brokerConnections) {
        this.links = links;
        this.portfolios = portfolios;
        this.metrics = metrics;
        this.calendar = calendar;
        this.settings = settings;
        this.ledgerAnalytics = ledgerAnalytics;
        this.ledgerAccounts = ledgerAccounts;
        this.ledgerCalendar = ledgerCalendar;
        this.brokerConnections = brokerConnections;
    }

    @PostMapping("/link")
    public ResponseEntity<TelegramLinkService.PendingLink> link(@Valid @RequestBody LinkCodeRequestDto dto) {
        var pending = links.propose(dto.code(), dto.chatId(), dto.proof());
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(pending);
    }

    @PostMapping("/result")
    public ResponseEntity<TelegramLinkService.ActiveLink> result(@Valid @RequestBody Attempt dto) {
        return links.result(dto.chatId(), dto.proof())
                .map(value -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value))
                .orElseGet(() -> ResponseEntity.accepted().cacheControl(CacheControl.noStore()).build());
    }

    @PostMapping("/resume")
    public ResponseEntity<?> resume(@Valid @RequestBody Attempt dto) {
        var state = links.resume(dto.chatId(), dto.proof());
        if (state.isEmpty()) {
            // Only this typed reply signifies a missing attempt; a generic proxy/router 404 does not.
            return ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore())
                    .body(java.util.Map.of("state", "absent"));
        }
        var link = state.orElseThrow();
        var status = link instanceof TelegramLinkService.PendingLink ? HttpStatus.ACCEPTED : HttpStatus.OK;
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(link);
    }

    @PostMapping("/cancel")
    public ResponseEntity<Void> cancel(@Valid @RequestBody Attempt dto) {
        links.cancel(dto.chatId(), dto.proof());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping("/unlink")
    public ResponseEntity<Void> unlink(@RequestHeader(CHAT) long chatId, @RequestHeader(GRANT) String token) {
        links.revoke(chatId, token);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/portfolios")
    public List<PortfolioDto> list(@RequestHeader(CHAT) long chatId, @RequestHeader(GRANT) String token) {
        return portfolios.list(owner(chatId, token)).stream().map(PortfolioDto::from).toList();
    }

    @GetMapping("/portfolios/{id}/metrics")
    public MetricsDto metrics(@RequestHeader(CHAT) long chatId, @RequestHeader(GRANT) String token, @PathVariable long id) {
        return metrics.metrics(owner(chatId, token), id);
    }

    @GetMapping("/portfolios/{id}/dividend-calendar")
    public DividendCalendarDto calendar(@RequestHeader(CHAT) long chatId, @RequestHeader(GRANT) String token,
                                       @PathVariable long id) {
        return calendar.calendar(owner(chatId, token), id);
    }

    @GetMapping("/settings")
    public BotSettings settings(@RequestHeader(CHAT) long chatId, @RequestHeader(GRANT) String token) {
        return new BotSettings(settings.get(links.requireGrant(chatId, token)).priceAlertThreshold());
    }

    @GetMapping("/ledger-accounts")
    public List<TelegramLedgerAccount> ledgerAccounts(@RequestHeader(CHAT) long chatId, @RequestHeader(GRANT) String token) {
        long ownerId = links.requireGrant(chatId, token).getId();
        LocalDate today = LocalDate.now(MarketCalendar.MOSCOW);
        return ledgerAnalytics.accounts(ownerId).stream().map(acc -> {
            var ov = ledgerAccounts.overview(ownerId, acc.accountId(), today);
            var broker = ov.broker();
            return new TelegramLedgerAccount(
                    ov.accountId(),
                    ov.mode(),
                    ov.firstFactDay(),
                    ov.openConflictsCount(),
                    broker == null || broker.latestRun() == null ? null : broker.latestRun().status(),
                    broker == null || broker.reconciliation() == null ? null : broker.reconciliation().status(),
                    "BROKER".equals(ov.mode()) && brokerShared(ownerId, chatId, token, ov.accountId()));
        }).toList();
    }

    private boolean brokerShared(long owner,long chat,String grant,UUID account) {
        try {
            var service=brokerConnections.getIfAvailable();
            UUID selection=service==null ? null : service.sourceSelection(owner,account);
            return selection!=null && links.brokerShareVersion(owner,chat,grant,account,selection)!=null;
        } catch (RuntimeException unavailable) {
            return false; // Broker authority failure must not hide independent manual accounts.
        }
    }

    @GetMapping("/ledger-accounts/{accountId}/summary")
    public LedgerFinancials.Result ledgerSummary(@RequestHeader(CHAT) long chatId, @RequestHeader(GRANT) String token,
                                                 @PathVariable UUID accountId) {
        long ownerId = links.requireGrant(chatId, token).getId();
        return ledgerAnalytics.summary(ownerId, accountId, LocalDate.now(MarketCalendar.MOSCOW));
    }

    @GetMapping("/ledger-accounts/{accountId}/calendar")
    public LedgerPayoutCalendar.Calendar ledgerCalendar(@RequestHeader(CHAT) long chatId, @RequestHeader(GRANT) String token,
                                                        @PathVariable UUID accountId) {
        long ownerId = links.requireGrant(chatId, token).getId();
        return ledgerCalendar.calendar(ownerId, accountId, LocalDate.now(MarketCalendar.MOSCOW));
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Void> notFound() {
        return ResponseEntity.notFound().build();
    }

    private OwnerIdentity owner(long chatId, String token) {
        User user = links.requireGrant(chatId, token);
        return new OwnerIdentity(user.getId(), user.getEmail());
    }

    public record TelegramLedgerAccount(UUID accountId, String mode, LocalDate firstFactDay, int openConflictsCount,
                                        String brokerImportStatus, String brokerReconciliationStatus, boolean brokerShared) {
    }

    public record Attempt(@NotNull @Positive Long chatId,
                          @NotBlank @Pattern(regexp = "[A-Za-z0-9_-]{43}") String proof) {
    }

    public record BotSettings(BigDecimal priceAlertThreshold) {
    }
}
