package com.mikhail.portfolio.web;

import com.mikhail.portfolio.error.InvalidCredentialsException;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.ExternalRef;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.OriginalPayment;
import com.mikhail.portfolio.ledger.BrokerLedgerObservationStore.Scope;
import com.mikhail.portfolio.ledger.BrokerLedgerService;
import com.mikhail.portfolio.ledger.BrokerLedgerService.CashSnapshot;
import com.mikhail.portfolio.ledger.BrokerLedgerService.OperationEvidence;
import com.mikhail.portfolio.ledger.BrokerLedgerService.Review;
import com.mikhail.portfolio.repository.UserRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import com.mikhail.portfolio.security.SessionUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/ledger-accounts/{accountId}")
public class LedgerEvidenceController {
    private final BrokerLedgerService ledger;
    private final BrokerLedgerObservationStore observations;
    private final UserRepository users;

    public LedgerEvidenceController(BrokerLedgerService ledger, BrokerLedgerObservationStore observations, UserRepository users) {
        this.ledger = ledger;
        this.observations = observations;
        this.users = users;
    }

    @GetMapping("/operations/{id}/evidence")
    public ResponseEntity<OperationEvidence> evidence(@AuthenticationPrincipal SessionUser user, @PathVariable UUID accountId,
                                                       @PathVariable UUID id) {
        return ResponseEntity.of(ledger.operationEvidence(owner(user), accountId, id));
    }

    @GetMapping("/observations/{id}")
    public ResponseEntity<ObservationSummary> observation(@AuthenticationPrincipal SessionUser user, @PathVariable UUID accountId,
                                                          @PathVariable UUID id) {
        return ResponseEntity.of(observations.find(owner(user), accountId, id).map(row -> new ObservationSummary(row.id(),
                row.scope(), row.receivedAt(), row.input().method(), row.input().sourceStatus(), row.input().sourceTimeText(),
                row.input().payment().orElse(null), row.input().refs())));
    }

    @GetMapping("/decisions/{id}")
    public ResponseEntity<Review> decision(@AuthenticationPrincipal SessionUser user, @PathVariable UUID accountId, @PathVariable UUID id) {
        return ResponseEntity.of(ledger.reviewDetails(owner(user), accountId, id));
    }

    @GetMapping("/cash")
    public ResponseEntity<CashSnapshot> cash(@AuthenticationPrincipal SessionUser user, @PathVariable UUID accountId,
                                              @RequestParam LocalDate asOf) {
        try {
            return ResponseEntity.ok(ledger.cashSnapshot(owner(user), accountId, asOf));
        } catch (NoSuchElementException ignored) {
            return ResponseEntity.notFound().build();
        }
    }

    // Raw bytes and request context remain internal. Source decimal and date strings aren't normalised for transport.
    public record ObservationSummary(UUID id, Scope scope, OffsetDateTime receivedAt, String method, String sourceStatus,
                                     String sourceTimeText, OriginalPayment originalPayment, Set<ExternalRef> assertedRefs) {}

    private long owner(SessionUser user) {
        var identity = PortfolioPrincipal.ownerIdentity(user);
        return users.findById(identity.userId()).filter(row -> row.getEmail().equals(identity.subject()))
                .orElseThrow(InvalidCredentialsException::new).getId();
    }
}
