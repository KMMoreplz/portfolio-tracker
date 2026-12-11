package com.mikhail.portfolio.rebalance;

import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.portfolio.error.ApiError;
import com.mikhail.portfolio.error.InvalidCredentialsException;
import com.mikhail.portfolio.repository.UserRepository;
import com.mikhail.portfolio.web.PortfolioPrincipal;
import com.mikhail.portfolio.security.SessionUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.NoSuchElementException;
import java.util.UUID;

/**
 * Настройка целевых правил и расчёт ребалансировки по счёту владельца.
 */
@RestController
@RequestMapping("/api/ledger-accounts/{accountId}/rebalance")
public class RebalanceController {

    private static final BigDecimal MAX_BUDGET_RUB = new BigDecimal("9999999999999999.99");

    private final RebalanceService rebalanceService;
    private final UserRepository users;

    public RebalanceController(RebalanceService rebalanceService, UserRepository users) {
        this.rebalanceService = rebalanceService;
        this.users = users;
    }

    @GetMapping("/target")
    public ResponseEntity<RebalanceTargetView> target(
            @AuthenticationPrincipal SessionUser user,
            @PathVariable UUID accountId) {
        return ResponseEntity.ok(rebalanceService.target(owner(user), accountId));
    }

    @PutMapping("/target")
    public ResponseEntity<RebalanceTargetView> saveTarget(
            @AuthenticationPrincipal SessionUser user,
            @PathVariable UUID accountId,
            @Valid @RequestBody UpdateRebalanceTargetRequest request) {
        return ResponseEntity.ok(rebalanceService.saveTarget(owner(user), accountId, request));
    }

    @GetMapping
    public ResponseEntity<RebalanceEvaluation> evaluate(
            @AuthenticationPrincipal SessionUser user,
            @PathVariable UUID accountId,
            @RequestParam(defaultValue = "CONTRIBUTION") RebalanceMode mode,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) BigDecimal budgetRub,
            @RequestParam(required = false) String ticker,
            @RequestParam(required = false) String isin) {
        LocalDate today = LocalDate.now(MarketCalendar.MOSCOW);
        LocalDate effectiveDate = asOf == null ? today : asOf;
        if (effectiveDate.isAfter(today) || effectiveDate.getYear() < 1) {
            throw new IllegalArgumentException("Дата оценки не может быть в будущем");
        }
        if (budgetRub != null && (budgetRub.signum() < 0
                || budgetRub.stripTrailingZeros().scale() > 2
                || budgetRub.compareTo(MAX_BUDGET_RUB) > 0)) {
            throw new IllegalArgumentException("Бюджет пополнения должен быть >= 0 и содержать не более 2 знаков после запятой");
        }
        String normalizedTicker = null;
        if (ticker != null && !ticker.isBlank()) {
            String candidate = ticker.trim().toUpperCase(java.util.Locale.ROOT);
            if (!candidate.matches("[A-Z0-9._-]{1,32}")) {
                throw new IllegalArgumentException("Некорректный формат тикера");
            }
            normalizedTicker = candidate;
        }
        String normalizedIsin = null;
        if (isin != null && !isin.isBlank()) {
            String candidate = isin.trim().toUpperCase(java.util.Locale.ROOT);
            if (!candidate.matches("[A-Z]{2}[A-Z0-9]{9}[0-9]")) {
                throw new IllegalArgumentException("Некорректный формат ISIN");
            }
            normalizedIsin = candidate;
        }
        return ResponseEntity.ok(rebalanceService.evaluate(
                owner(user), accountId, mode, effectiveDate, budgetRub, normalizedTicker, normalizedIsin));
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Void> notFound() {
        return ResponseEntity.notFound().build();
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiError> badRequest(IllegalArgumentException exception, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(new ApiError(
                OffsetDateTime.now(),
                HttpStatus.BAD_REQUEST.value(),
                HttpStatus.BAD_REQUEST.getReasonPhrase(),
                exception.getMessage(),
                request.getRequestURI(),
                null));
    }

    private long owner(SessionUser user) {
        var identity = PortfolioPrincipal.ownerIdentity(user);
        return users.findById(identity.userId())
                .filter(row -> row.getEmail().equals(identity.subject()))
                .orElseThrow(InvalidCredentialsException::new)
                .getId();
    }
}
