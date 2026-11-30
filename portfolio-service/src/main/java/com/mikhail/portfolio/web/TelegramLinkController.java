package com.mikhail.portfolio.web;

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
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.List;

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

    public TelegramLinkController(TelegramLinkService links, PortfolioService portfolios,
                                  MetricsService metrics, DividendCalendarService calendar, SettingsService settings) {
        this.links = links;
        this.portfolios = portfolios;
        this.metrics = metrics;
        this.calendar = calendar;
        this.settings = settings;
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

    private OwnerIdentity owner(long chatId, String token) {
        User user = links.requireGrant(chatId, token);
        return new OwnerIdentity(user.getId(), user.getEmail());
    }

    public record Attempt(@NotNull @Positive Long chatId,
                          @NotBlank @Pattern(regexp = "[A-Za-z0-9_-]{43}") String proof) {
    }

    public record BotSettings(BigDecimal priceAlertThreshold) {
    }
}
