package com.mikhail.portfolio.perf;

import com.mikhail.portfolio.ledger.ManualLedgerService;
import org.postgresql.PGConnection;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.IntStream;

/** Fixed, local-only confirmed inputs; SQL seeding is outside the measured production write path. */
final class PilotFixture {
    static final int INSTRUMENTS = 100;
    static final int ROUNDS = 100;
    static final int GLOBAL_INSTRUMENTS = 200;
    static final LocalDate FROM = LocalDate.of(2023, 1, 1);
    static final LocalDate TO = FROM.plusYears(3).minusDays(1);

    record Instrument(long id, boolean bond, String currency) {}
    record Event(UUID id, Instrument instrument, LocalDate day, int quantity, int unitPrice, int fee) {
        boolean buy() { return quantity > 0; }
        int cash() { return -quantity * unitPrice; }
        Event multiply(int factor) { return new Event(id, instrument, day, quantity * factor, unitPrice, fee * factor); }
        Event withQuantity(int value) { return new Event(id, instrument, day, value, unitPrice, fee); }
    }
    record Profile(int index, long owner, ManualLedgerService.Account account, List<Instrument> instruments,
                   List<Event> events) {
        Event early() { return events.get(1); }
        Event recent() { return events.get(events.size() - INSTRUMENTS + 2); }
    }
    record Totals(Map<Long, Integer> positions, Map<Long, Integer> costs, Map<String, Integer> cash) {}

    private PilotFixture() {}

    static List<Profile> load(JdbcClient jdbc, JdbcTemplate sql, TransactionTemplate txn, ManualLedgerService ledger) {
        return txn.execute(status -> {
            var instruments = new ArrayList<Instrument>();
            for (int i = 0; i < GLOBAL_INSTRUMENTS; i++) {
                var currency = i % 2 == 0 ? "RUB" : "USD";
                long id = jdbc.sql("INSERT INTO securities (ticker, name, currency) VALUES (:ticker, 'E2.7 fixture', :currency) RETURNING id")
                        .param("ticker", "LP" + i).param("currency", currency).query(Long.class).single();
                instruments.add(new Instrument(id, i % 10 == 9, currency));
            }
            var profiles = IntStream.range(0, 3).mapToObj(index -> {
                long owner = jdbc.sql("INSERT INTO users (email, password_hash) VALUES (:email, 'local fixture') RETURNING id")
                        .param("email", "e27-" + index + "@fixture.invalid").query(Long.class).single();
                var universe = List.copyOf(instruments.subList(index * 50, index * 50 + INSTRUMENTS));
                return new Profile(index, owner, ledger.openManualAccount(owner), universe, events(index, universe));
            }).toList();
            seed(sql, profiles);
            return profiles;
        });
    }

    private static List<Event> events(int index, List<Instrument> universe) {
        var result = new ArrayList<Event>(ROUNDS * INSTRUMENTS);
        for (int round = 0; round < ROUNDS; round++) {
            boolean buy = round % 2 == 0;
            var date = FROM.plusDays(round * 11L);
            for (int i = 0; i < universe.size(); i++) {
                var instrument = universe.get(i);
                boolean closes = (i / 2) % 2 == 0;
                int qty = instrument.bond() ? (buy ? 2 : closes ? -2 : -1) : (buy ? 3 : closes ? -3 : -2);
                int price = instrument.bond() ? (buy ? 98 : 102) : (buy ? 10 : 12);
                int fee = !instrument.bond() && buy ? -3 : 0;
                result.add(new Event(new UUID(index + 1, result.size() + 1), instrument, date, qty, price, fee));
            }
        }
        return List.copyOf(result);
    }

    private static void seed(JdbcTemplate sql, List<Profile> profiles) {
        sql.execute("""
                CREATE TEMP TABLE e27_fixture (id uuid, owner bigint, ledger uuid, instrument bigint, currency text,
                    day date, bond boolean, quantity integer, price integer, cash integer, fee integer) ON COMMIT DROP
                """);
        var csv = new StringBuilder();
        for (var profile : profiles) for (var e : profile.events()) {
            csv.append(e.id()).append(',').append(profile.owner()).append(',').append(profile.account().ledgerId())
                    .append(',').append(e.instrument().id()).append(',').append(e.instrument().currency())
                    .append(',').append(e.day()).append(',').append(e.instrument().bond()).append(',').append(e.quantity())
                    .append(',').append(e.unitPrice()).append(',').append(e.cash()).append(',').append(e.fee()).append('\n');
        }
        sql.execute((ConnectionCallback<Long>) connection -> {
            try {
                return connection.unwrap(PGConnection.class).getCopyAPI()
                        .copyIn("COPY e27_fixture FROM STDIN WITH (FORMAT csv)", new StringReader(csv.toString()));
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        });
        sql.update("""
                INSERT INTO ledger_operation (id, ledger_id, kind, source, status, recorded_by, recorded_at)
                SELECT id, ledger, CASE WHEN bond THEN 'BOND_EVENT' WHEN quantity > 0 THEN 'BUY' ELSE 'SELL' END,
                    'MANUAL', 'CONFIRMED', owner, day::timestamp AT TIME ZONE 'UTC' FROM e27_fixture
                """);
        sql.update("""
                INSERT INTO ledger_bond_event (operation_id, instrument_id, event_kind, effective_date, settlement_date,
                    quantity_delta, nominal_currency, nominal_after)
                SELECT id, instrument, CASE WHEN quantity > 0 THEN 'BUY' ELSE 'SELL' END, day, day + 1, quantity,
                    currency, 100 FROM e27_fixture WHERE bond
                """);
        sql.update("""
                INSERT INTO ledger_cash_movement (operation_id, currency, amount, cash_date)
                SELECT id, currency, cash, day + 1 FROM e27_fixture
                """);
        sql.update("""
                INSERT INTO ledger_instrument_movement (operation_id, instrument_id, quantity, unit_price, price_currency, trade_date)
                SELECT id, instrument, quantity, price, currency, day FROM e27_fixture WHERE NOT bond
                """);
        sql.update("""
                INSERT INTO ledger_fee (operation_id, currency, amount, cash_date, treatment)
                SELECT id, currency, fee, day + 1, 'SEPARATE' FROM e27_fixture WHERE fee <> 0
                """);
    }

    /** Independent control for this fixture: every stock purchase costs exactly 11 per unit incl. fee. */
    static Totals oracle(Profile profile, Map<UUID, Event> changes, LocalDate asOf) {
        var qty = new TreeMap<Long, Integer>();
        var cash = new TreeMap<String, Integer>();
        var costs = new TreeMap<Long, Integer>();
        for (var inst : profile.instruments()) qty.put(inst.id(), 0);
        for (var original : profile.events()) {
            var event = changes.getOrDefault(original.id(), original);
            if (!event.day().isAfter(asOf)) {
                if (qty.merge(event.instrument().id(), event.quantity(), Integer::sum) < 0) {
                    throw new IllegalStateException("Fixture must never oversell: " + event);
                }
            }
            if (event.day().plusDays(1).compareTo(asOf) <= 0) {
                cash.merge(event.instrument().currency(), event.cash() + event.fee(), Integer::sum);
            }
        }
        for (var inst : profile.instruments()) if (!inst.bond() && qty.get(inst.id()) > 0) {
            costs.put(inst.id(), qty.get(inst.id()) * 11);
        }
        return new Totals(Map.copyOf(qty), Map.copyOf(costs), Map.copyOf(cash));
    }
}
