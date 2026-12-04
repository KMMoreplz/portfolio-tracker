package com.mikhail.portfolio.ledger;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;

@Service
public class LedgerReplayService {
    private final ManualLedgerRepository ledger;
    private final LedgerReplayRepository replay;

    public LedgerReplayService(ManualLedgerRepository ledger, LedgerReplayRepository replay) {
        this.ledger = ledger;
        this.replay = replay;
    }

    public enum Action { CANCEL, REPLACE }
    public record Replacement(BigDecimal quantity, BigDecimal unitPrice, String priceCurrency, LocalDate tradeDate,
                              ManualLedgerService.Cash cash, ManualLedgerService.Fee fee) {
        public Replacement {
            if (tradeDate == null || cash == null) throw new IllegalArgumentException("Execution and cash dates are required");
        }
    }
    public record Version(UUID versionId, UUID previousVersionId, UUID replacementFactId, Action action, String reason,
                          long recordedBy, OffsetDateTime recordedAt) {}
    public record History(UUID originalVersionId, List<Version> revisions) {}
    public static final class RevisionConflict extends RuntimeException {
        RevisionConflict(String reason) { super(reason); }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public History history(long owner, UUID account, UUID root) {
        var journal = ownedManualJournal(owner, account);
        requireTrade(journal, root);
        var versions = new ArrayList<Version>();
        var previous = root;
        for (var revision : replay.revisions(journal, root)) {
            versions.add(new Version(revision.id(), previous, revision.replacement(),
                    revision.replacement() == null ? Action.CANCEL : Action.REPLACE,
                    revision.reason(), revision.author(), revision.recordedAt()));
            previous = revision.id();
        }
        return new History(root, List.copyOf(versions));
    }

    @Transactional
    public UUID revise(long owner, UUID account, UUID root, UUID command, UUID expected, String reason, Replacement replacement) {
        if (command == null || expected == null) throw new IllegalArgumentException("Command and expected version are required");
        ManualLedgerService.validatePositionText(reason);
        var journal = ownedManualJournal(owner, account);
        ledger.lockTrades(journal);
        var trade = requireTrade(journal, root);
        var chain = replay.revisions(journal, root);
        var previousVersion = root;
        for (var revision : chain) {
            if (revision.id().equals(command)) {
                if (previousVersion.equals(expected) && revision.reason().equals(reason)
                        && replay.sameReplacement(revision.replacement(), replacement)) return command;
                throw new RevisionConflict("Command already denotes another revision");
            }
            previousVersion = revision.id();
        }
        var current = chain.isEmpty() ? root : chain.getLast().replacement();
        if (current == null || !expected.equals(previousVersion) || command.equals(root)) {
            throw new RevisionConflict("Expected version is not current");
        }
        if (replay.adjusted(journal, current)) throw new RevisionConflict("Resolve the position adjustment before revising this manual operation");
        var replacementId = replacement == null ? null : postReplacement(owner, journal, trade, replacement);
        replay.append(journal, root, current, replacementId, command, owner, reason);
        validateHistory(journal, trade.instrument());
        return command;
    }

    private UUID postReplacement(long owner, UUID journal, LedgerReplayRepository.Trade trade, Replacement replacement) {
        var cash = replacement.cash();
        var fee = Optional.ofNullable(replacement.fee());
        boolean purchase = trade.kind().equals("BUY");
        if (purchase) {
            new ManualLedgerService.Purchase(trade.instrument(), replacement.quantity(), replacement.unitPrice(),
                    replacement.priceCurrency(), replacement.tradeDate(), cash, fee);
        } else {
            new ManualLedgerService.Sale(trade.instrument(), replacement.quantity(), replacement.unitPrice(),
                    replacement.priceCurrency(), replacement.tradeDate(), cash, fee);
        }
        fee.ifPresent(f -> ManualLedgerService.validateIncludedFee(cash, f));
        ledger.opening(journal, trade.instrument()).ifPresent(opening -> {
            if (opening.bond() || !replacement.tradeDate().isAfter(opening.asOf())) {
                throw new IllegalArgumentException("Trade must follow the opening date and match the position type");
            }
        });
        var id = UUID.randomUUID();
        ledger.insertOperation(new ManualLedgerService.Target(owner, journal, ManualLedgerService.Source.MANUAL), id, trade.kind());
        ledger.insertCashMovement(id, cash);
        ledger.insertInstrumentMovement(id, trade.instrument(), purchase ? replacement.quantity() : replacement.quantity().negate(),
                replacement.unitPrice(), replacement.priceCurrency(), replacement.tradeDate());
        fee.ifPresent(f -> ledger.insertFee(id, f));
        return id;
    }

    private void validateHistory(UUID journal, long instrument) {
        try {
            ManualLedgerPosition.fromFacts(ledger.effectiveOpening(journal, instrument).orElse(null), ledger.trades(journal, instrument));
        } catch (ManualLedgerPosition.InconsistentHistory inconsistent) {
            throw new RevisionConflict(inconsistent.getMessage());
        }
    }

    private LedgerReplayRepository.Trade requireTrade(UUID journal, UUID root) {
        return replay.original(journal, root).orElseThrow(() -> new NoSuchElementException("Manual trade not found"));
    }

    private UUID ownedManualJournal(long owner, UUID account) {
        return ledger.findLedger(owner, account).orElseThrow(() -> new NoSuchElementException("Manual journal not found"));
    }
}
