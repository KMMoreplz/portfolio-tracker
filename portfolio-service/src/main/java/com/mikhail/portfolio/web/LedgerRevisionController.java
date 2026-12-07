package com.mikhail.portfolio.web;

import com.mikhail.portfolio.error.InvalidCredentialsException;
import com.mikhail.portfolio.ledger.LedgerReplayService;
import com.mikhail.portfolio.ledger.ManualLedgerService;
import com.mikhail.portfolio.repository.UserRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import com.mikhail.portfolio.security.SessionUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.function.Supplier;

@RestController
@RequestMapping("/api/ledger-accounts/{accountId}/operations/{operationId}/revisions")
public class LedgerRevisionController {
    private final LedgerReplayService replay;
    private final UserRepository users;

    public LedgerRevisionController(LedgerReplayService replay, UserRepository users) {
        this.replay = replay;
        this.users = users;
    }

    public record RevisionRequest(UUID commandId, UUID expectedVersion, LedgerReplayService.Action action, String reason, TradeInput trade) {}
    public record RevisionResult(UUID versionId) {}
    public record TradeInput(JsonNode quantity, JsonNode unitPrice, String priceCurrency, LocalDate tradeDate, CashInput cash, FeeInput fee) {
        LedgerReplayService.Replacement facts() {
            if (cash == null) throw new IllegalArgumentException("Trade cash is required");
            return new LedgerReplayService.Replacement(decimal(quantity), decimal(unitPrice), priceCurrency, tradeDate,
                    cash.fact(), fee == null ? null : fee.fact());
        }
    }

    public record CashInput(String currency, JsonNode amount, LocalDate date) {
        ManualLedgerService.Cash fact() {
            if (date == null) throw new IllegalArgumentException("Cash date is required");
            return new ManualLedgerService.Cash(currency, decimal(amount), date);
        }
    }

    public record FeeInput(CashInput cash, ManualLedgerService.FeeTreatment treatment) {
        ManualLedgerService.Fee fact() {
            if (cash == null || treatment == null) throw new IllegalArgumentException("Fee cash and treatment are required");
            return new ManualLedgerService.Fee(cash.fact(), treatment);
        }
    }

    @GetMapping
    public LedgerReplayService.History history(@AuthenticationPrincipal SessionUser user, @PathVariable UUID accountId,
                                              @PathVariable UUID operationId) {
        return revisionCall(() -> replay.history(owner(user), accountId, operationId));
    }

    @PostMapping
    public RevisionResult revise(@AuthenticationPrincipal SessionUser user, @PathVariable UUID accountId,
                                 @PathVariable UUID operationId, @RequestBody RevisionRequest request) {
        return revisionCall(() -> {
            var ownerId = owner(user);
            if (request.action() == null || (request.action() == LedgerReplayService.Action.REPLACE) != (request.trade() != null)) {
                throw new IllegalArgumentException("Trade facts are required only for REPLACE");
            }
            return new RevisionResult(replay.revise(ownerId, accountId, operationId, request.commandId(),
                    request.expectedVersion(), request.reason(), request.trade() == null ? null : request.trade().facts()));
        });
    }

    private static BigDecimal decimal(JsonNode input) {
        if (input == null || !input.isString() || !input.asString().matches("-?(0|[1-9][0-9]{0,19})(\\.[0-9]{1,9})?")) {
            throw new IllegalArgumentException("An exact decimal string is required");
        }
        return new BigDecimal(input.asString());
    }

    private long owner(SessionUser user) {
        var identity = PortfolioPrincipal.ownerIdentity(user);
        return users.findById(identity.userId()).filter(row -> row.getEmail().equals(identity.subject()))
                .orElseThrow(InvalidCredentialsException::new).getId();
    }

    private static <T> T revisionCall(Supplier<T> action) {
        try {
            return action.get();
        } catch (NoSuchElementException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        } catch (DuplicateKeyException | LedgerReplayService.RevisionConflict ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Operation revision conflicts with current history");
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage());
        }
    }
}
