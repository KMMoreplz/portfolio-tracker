package com.mikhail.portfolio.web;

import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.portfolio.error.ApiError;
import com.mikhail.portfolio.error.InvalidCredentialsException;
import com.mikhail.portfolio.ledger.LedgerAccountConflictsService;
import com.mikhail.portfolio.ledger.LedgerAccountConflictsService.ConflictAlreadyResolvedException;
import com.mikhail.portfolio.ledger.LedgerAccountConflictsService.ConflictsView;
import com.mikhail.portfolio.ledger.LedgerAccountConflictsService.ResolveCommand;
import com.mikhail.portfolio.ledger.LedgerAccountConflictsService.ResolveResult;
import com.mikhail.portfolio.ledger.LedgerAccountService;
import com.mikhail.portfolio.ledger.LedgerAccountService.AccountCreated;
import com.mikhail.portfolio.ledger.LedgerAccountService.AccountOverview;
import com.mikhail.portfolio.ledger.LedgerAccountService.BrokerAccountReadOnlyException;
import com.mikhail.portfolio.ledger.LedgerAccountService.CreateOperationCommand;
import com.mikhail.portfolio.ledger.LedgerAccountService.CreatedOperation;
import com.mikhail.portfolio.ledger.LedgerAccountService.OperationItem;
import com.mikhail.portfolio.repository.UserRepository;
import com.mikhail.portfolio.security.SessionUser;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.UUID;

/** HTTP-контракт владельца для счетов единого журнала, ручных операций и разрешения конфликтов. */
@RestController
@RequestMapping("/api/ledger-accounts")
public class LedgerAccountController {
    private final LedgerAccountService accounts;
    private final LedgerAccountConflictsService conflicts;
    private final UserRepository users;

    public LedgerAccountController(LedgerAccountService accounts,
                                   LedgerAccountConflictsService conflicts,
                                   UserRepository users) {
        this.accounts = accounts;
        this.conflicts = conflicts;
        this.users = users;
    }

    public record CreateAccountRequest(String mode) {}

    @PostMapping
    public ResponseEntity<AccountCreated> createManualAccount(
            @AuthenticationPrincipal SessionUser user,
            @RequestBody(required = false) CreateAccountRequest request) {
        if (request != null && request.mode() != null && !request.mode().isBlank()
                && !"MANUAL".equals(request.mode().trim().toUpperCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Брокерский счёт создаётся только через подключение брокера");
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(accounts.openManualAccount(owner(user)));
    }

    @GetMapping("/{accountId}")
    public ResponseEntity<AccountOverview> overview(
            @AuthenticationPrincipal SessionUser user,
            @PathVariable UUID accountId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {
        LocalDate today = LocalDate.now(MarketCalendar.MOSCOW);
        if (asOf != null && (asOf.isAfter(today) || asOf.getYear() < 1)) {
            throw new IllegalArgumentException("Дата оценки не может быть в будущем");
        }
        return ResponseEntity.ok(accounts.overview(owner(user), accountId, asOf));
    }

    @GetMapping("/{accountId}/operations")
    public ResponseEntity<List<OperationItem>> operations(
            @AuthenticationPrincipal SessionUser user,
            @PathVariable UUID accountId,
            @RequestParam(defaultValue = "200") int limit,
            @RequestParam(required = false) UUID operationId) {
        return ResponseEntity.ok(accounts.operations(owner(user), accountId, limit, operationId));
    }

    @PostMapping("/{accountId}/operations")
    public ResponseEntity<CreatedOperation> createOperation(
            @AuthenticationPrincipal SessionUser user,
            @PathVariable UUID accountId,
            @RequestBody CreateOperationCommand command) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(accounts.createManualOperation(owner(user), accountId, command));
    }

    @GetMapping("/{accountId}/conflicts")
    public ResponseEntity<ConflictsView> listConflicts(
            @AuthenticationPrincipal SessionUser user,
            @PathVariable UUID accountId) {
        return ResponseEntity.ok(conflicts.list(owner(user), accountId));
    }

    @PostMapping("/{accountId}/conflicts/{decisionId}/resolve")
    public ResponseEntity<ResolveResult> resolveConflict(
            @AuthenticationPrincipal SessionUser user,
            @PathVariable UUID accountId,
            @PathVariable UUID decisionId,
            @RequestBody(required = false) ResolveCommand command) {
        return ResponseEntity.ok(conflicts.resolve(owner(user), accountId, decisionId, command));
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Void> notFound() {
        return ResponseEntity.notFound().build();
    }

    @ExceptionHandler(BrokerAccountReadOnlyException.class)
    public ResponseEntity<ApiError> forbidden(BrokerAccountReadOnlyException ex, HttpServletRequest request) {
        return apiError(HttpStatus.FORBIDDEN, ex.getMessage(), request);
    }

    @ExceptionHandler({ConflictAlreadyResolvedException.class, DuplicateKeyException.class, IllegalStateException.class})
    public ResponseEntity<ApiError> conflict(RuntimeException ex, HttpServletRequest request) {
        String message = ex instanceof DuplicateKeyException ? "Операция или разрешение конфликтует с историей счёта" : ex.getMessage();
        return apiError(HttpStatus.CONFLICT, message, request);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiError> badRequest(IllegalArgumentException ex, HttpServletRequest request) {
        return apiError(HttpStatus.BAD_REQUEST, ex.getMessage(), request);
    }

    private static ResponseEntity<ApiError> apiError(HttpStatus status, String message, HttpServletRequest request) {
        return ResponseEntity.status(status).body(new ApiError(
                OffsetDateTime.now(),
                status.value(),
                status.getReasonPhrase(),
                message,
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
