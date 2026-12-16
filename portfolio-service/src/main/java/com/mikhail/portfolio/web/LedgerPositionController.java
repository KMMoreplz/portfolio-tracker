package com.mikhail.portfolio.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.mikhail.portfolio.error.InvalidCredentialsException;
import com.mikhail.portfolio.ledger.BrokerLedgerService.HistoryGap;
import com.mikhail.portfolio.ledger.ManualLedgerPosition;
import com.mikhail.portfolio.ledger.ManualLedgerService;
import com.mikhail.portfolio.ledger.ManualLedgerService.OpeningPosition;
import com.mikhail.portfolio.repository.UserRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import com.mikhail.portfolio.security.SessionUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.function.Supplier;

@RestController
@RequestMapping("/api/ledger-accounts/{accountId}/positions/{instrument}")
public class LedgerPositionController {
    private final ManualLedgerService positions;
    private final UserRepository users;

    public LedgerPositionController(ManualLedgerService positions, UserRepository users) {
        this.positions = positions;
        this.users = users;
    }

    @PostMapping("/opening")
    public ResponseEntity<PositionEvent> openPosition(@AuthenticationPrincipal SessionUser user, @PathVariable UUID accountId,
                                                       @PathVariable long instrument, @RequestBody OpeningPosition command) {
        return positionCall(() -> ResponseEntity.status(HttpStatus.CREATED)
                .body(new PositionEvent(positions.recordOpeningPosition(writeOwner(user,accountId), accountId, instrument, command))));
    }

    @GetMapping
    public PositionView position(@AuthenticationPrincipal SessionUser user, @PathVariable UUID accountId,
                                 @PathVariable long instrument, @RequestParam LocalDate asOf) {
        return positionCall(() -> {
            var snapshot = positions.positionSnapshot(owner(user), accountId, instrument, asOf);
            var projection = snapshot.position();
            var quantity = projection == null ? null : decimal(projection.quantity());
            var basis = projection == null ? null : projection.basis().map(PositionBasis::from).orElse(null);
            boolean established = snapshot.quantityStatus() == ManualLedgerService.QuantityStatus.ESTABLISHED;
            return new PositionView(snapshot.asOf(), snapshot.status(), snapshot.quantityStatus(),
                    established ? quantity : null, established ? basis : null,
                    established ? null : quantity, established ? null : basis,
                    snapshot.incompletenessReason(), snapshot.incompleteness());
        });
    }

    @PostMapping("/adjustments")
    public ResponseEntity<PositionEvent> adjustPosition(@AuthenticationPrincipal SessionUser user, @PathVariable UUID accountId,
            @PathVariable long instrument, @RequestBody ManualLedgerService.PositionAdjustment command) {
        return positionCall(() -> ResponseEntity.status(HttpStatus.CREATED)
                .body(new PositionEvent(positions.adjustPosition(writeOwner(user,accountId), accountId, instrument, command))));
    }

    @PostMapping("/adjustments/{adjustment}/cancel")
    public ResponseEntity<PositionEvent> cancelPositionAdjustment(@AuthenticationPrincipal SessionUser user, @PathVariable UUID accountId,
            @PathVariable long instrument, @PathVariable UUID adjustment, @RequestBody ManualLedgerService.PositionCancellation command) {
        return positionCall(() -> ResponseEntity.status(HttpStatus.CREATED)
                .body(new PositionEvent(positions.cancelPositionAdjustment(writeOwner(user,accountId), accountId, instrument, adjustment, command))));
    }

    @GetMapping("/events")
    public PositionEvents positionEvents(@AuthenticationPrincipal SessionUser user, @PathVariable UUID accountId,
                                         @PathVariable long instrument) {
        return positionCall(() -> {
            var events = positions.positionEvents(owner(user), accountId, instrument);
            var opening = events.opening();
            return new PositionEvents(opening == null ? null : new OpeningView(opening.id(), opening.asOf(),
                    decimal(opening.quantity()), opening.provenance(), opening.cost() == null ? null
                    : new Money(opening.cost().currency(), decimal(opening.cost().amount())), opening.bond(),
                    opening.bondNominal() == null ? null : new Money(opening.bondNominal().currency(), decimal(opening.bondNominal().amount()))),
                    events.adjustments().stream().map(AdjustmentView::from).toList());
        });
    }

    public record PositionEvent(UUID eventId) {}
    public record PositionView(LocalDate asOf, String status, ManualLedgerService.QuantityStatus quantityStatus,
                               String quantity, PositionBasis basis, String confirmedQuantity, PositionBasis confirmedBasis,
                               @JsonInclude(JsonInclude.Include.NON_NULL) String incompletenessReason,
                               @JsonInclude(JsonInclude.Include.NON_EMPTY) List<HistoryGap> incompleteness) {}
    public record PositionEvents(OpeningView opening, List<AdjustmentView> adjustments) {}
    public record OpeningView(UUID id, LocalDate asOf, String quantity, String provenance, Money cost, boolean bond, Money bondNominal) {}
    public record Money(String currency, String amount) {}
    public record AdjustmentView(UUID id, UUID targetId, String targetKind, String basisQuantity, String quantity,
                                 String reason, String provenance, long author, OffsetDateTime recordedAt,
                                 UUID cancellationId, String cancellationReason, OffsetDateTime cancelledAt) {
        static AdjustmentView from(ManualLedgerService.PositionAdjustmentEvent event) {
            return new AdjustmentView(event.id(), event.targetId(), event.targetKind(), decimal(event.basisQuantity()),
                    decimal(event.quantity()), event.reason(), event.provenance(), event.author(), event.recordedAt(),
                    event.cancellationId(), event.cancellationReason(), event.cancelledAt());
        }
    }

    public record PositionBasis(String currency, ExactValue acquisitionCost, ExactValue knownCapitalizedPurchaseFee,
                                boolean capitalizedPurchaseFeeComplete, ExactValue totalCost) {
        static PositionBasis from(ManualLedgerPosition.Basis basis) {
            return new PositionBasis(basis.currency(), ExactValue.from(basis.acquisitionCost()),
                    ExactValue.from(basis.knownCapitalizedPurchaseFee()), basis.capitalizedPurchaseFeeComplete(),
                    basis.totalCost().map(ExactValue::from).orElse(null));
        }
    }

    public record ExactValue(String numerator, String denominator) {
        static ExactValue from(ManualLedgerPosition.ExactAmount value) {
            return value == null ? null : new ExactValue(value.numerator().toString(), value.denominator().toString());
        }
    }

    private static String decimal(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    private static <T> T positionCall(Supplier<T> action) {
        try {
            return action.get();
        } catch (NoSuchElementException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        } catch (DuplicateKeyException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Position event ID is already in use");
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage());
        }
    }

    private long writeOwner(SessionUser user,UUID account) {
        long owner=owner(user);
        if (positions.brokerPositionAccount(owner,account)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Изменение позиции брокерского счёта недоступно");
        }
        return owner;
    }

    private long owner(SessionUser user) {
        var identity = PortfolioPrincipal.ownerIdentity(user);
        return users.findById(identity.userId()).filter(row -> row.getEmail().equals(identity.subject()))
                .orElseThrow(InvalidCredentialsException::new).getId();
    }
}
