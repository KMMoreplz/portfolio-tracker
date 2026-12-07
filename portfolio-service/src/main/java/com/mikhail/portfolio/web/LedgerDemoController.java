package com.mikhail.portfolio.web;

import com.mikhail.portfolio.error.InvalidCredentialsException;
import com.mikhail.portfolio.ledger.LedgerDemoSeed;
import com.mikhail.portfolio.ledger.ManualLedgerService;
import com.mikhail.portfolio.repository.UserRepository;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import com.mikhail.portfolio.security.SessionUser;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.stream.Collectors;

/** Demo navigation metadata and manual cash read; no legacy reads and no write API here. */
@RestController
@Profile("ledger-demo")
@RequestMapping("/api/ledger-demo")
public class LedgerDemoController {
    private final JdbcClient jdbc;
    private final UserRepository users;
    private final ManualLedgerService manual;

    public LedgerDemoController(JdbcClient jdbc, UserRepository users, ManualLedgerService manual) {
        this.jdbc = jdbc;
        this.users = users;
        this.manual = manual;
    }

    public record Instrument(long id, String ticker) {}
    public record Operation(UUID id, String kind, LocalDate date, String quantity) {}
    public record Account(UUID id, String mode, List<Operation> operations) {}
    public record Catalog(LocalDate asOf, Instrument instrument, List<Account> accounts) {}

    @GetMapping
    @Transactional(readOnly = true)
    public Catalog catalog(@AuthenticationPrincipal SessionUser user) {
        var accounts = jdbc.sql("SELECT id, mode FROM ledger_account WHERE owner_id = :owner ORDER BY mode DESC, id")
                .param("owner", owner(user)).query((row, i) -> {
                    var account = row.getObject("id", UUID.class);
                    return new Account(account, row.getString("mode"), operations(account));
                }).list();
        var instrument = accounts.isEmpty() ? null : jdbc.sql("SELECT id, ticker FROM securities WHERE ticker = :ticker")
                .param("ticker", LedgerDemoSeed.TICKER).query((row, i) -> new Instrument(row.getLong("id"), row.getString("ticker"))).single();
        return new Catalog(LedgerDemoSeed.AS_OF, instrument, accounts);
    }

    private List<Operation> operations(UUID account) {
        return jdbc.sql("""
                SELECT o.id, o.kind, COALESCE(i.trade_date, c.cash_date) AS day,
                       trim_scale(i.quantity)::text AS quantity
                FROM ledger_operation o JOIN account_ledger l ON l.id = o.ledger_id
                    LEFT JOIN ledger_instrument_movement i ON i.operation_id = o.id
                    LEFT JOIN ledger_cash_movement c ON c.operation_id = o.id
                WHERE l.account_id = :account AND o.source = 'MANUAL' AND o.kind IN ('DEPOSIT', 'BUY', 'SELL')
                ORDER BY day, o.id
                """).param("account", account).query((row, i) -> new Operation(row.getObject("id", UUID.class),
                row.getString("kind"), row.getObject("day", LocalDate.class), row.getString("quantity"))).list();
    }

    @GetMapping("/accounts/{account}/cash")
    public Map<String, String> cash(@AuthenticationPrincipal SessionUser user, @PathVariable UUID account) {
        long owner = owner(user);
        if (!jdbc.sql("SELECT EXISTS (SELECT 1 FROM ledger_account WHERE owner_id = :owner AND id = :id AND mode = 'MANUAL')")
                .param("owner", owner).param("id", account).query(Boolean.class).single()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        try {
            return manual.cashTotals(owner, account, LedgerDemoSeed.AS_OF).entrySet().stream()
                    .collect(Collectors.toMap(Map.Entry::getKey, entry -> entry.getValue().stripTrailingZeros().toPlainString()));
        } catch (NoSuchElementException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    private long owner(SessionUser user) {
        var identity = PortfolioPrincipal.ownerIdentity(user);
        return users.findById(identity.userId()).filter(row -> row.getEmail().equals(identity.subject()))
                .orElseThrow(InvalidCredentialsException::new).getId();
    }
}
