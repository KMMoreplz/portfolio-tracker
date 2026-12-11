package com.mikhail.marketdata.reference;

import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.common.marketdata.McftrHistory;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Fetches, verifies and persists bounded MCFTR historical daily closes in PostgreSQL. */
public class McftrHistoryService {
    static final LocalDate EARLIEST_OFFICIAL = LocalDate.of(2004, 12, 30);
    static final int MAX_DAYS = 3660;
    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES = 45;
    private static final int MAX_PAGE_BYTES = 131_072;

    private final URI endpoint;
    private final Clock clock;
    private final HttpClient client;
    private final McftrHistoryRepository repository;
    private final TransactionTemplate transactions;
    private final Object fetchLock = new Object();

    McftrHistoryService(URI endpoint, Clock clock, HttpClient client,
                        McftrHistoryRepository repository, TransactionTemplate transactions) {
        this.endpoint = endpoint;
        this.clock = clock;
        this.client = client;
        this.repository = repository;
        this.transactions = transactions;
    }

    static McftrHistoryService forLoopbackTest(URI endpoint, Clock clock,
                                             McftrHistoryRepository repository, TransactionTemplate transactions) {
        if (!"http".equals(endpoint.getScheme()) || !"127.0.0.1".equals(endpoint.getHost())) {
            throw new IllegalArgumentException("fixture must be loopback");
        }
        return new McftrHistoryService(endpoint, clock, HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build(),
                repository, transactions);
    }

    public McftrHistory history(LocalDate from, LocalDate through) {
        return history(from, through, false);
    }

    public McftrHistory history(LocalDate from, LocalDate through, boolean forceRefresh) {
        LocalDate today = LocalDate.now(clock.withZone(MarketCalendar.MOSCOW));
        if (from == null || through == null || from.isBefore(EARLIEST_OFFICIAL) || from.isAfter(through)
                || !through.isBefore(today) || ChronoUnit.DAYS.between(from, through) > MAX_DAYS) {
            return McftrHistory.unavailable("mcftr_coverage_unproven");
        }
        if (!forceRefresh && repository.isCovered(from, through)) {
            return McftrHistory.available(from, through, repository.findPoints(from, through));
        }
        synchronized (fetchLock) {
            if (forceRefresh) {
                if (client == null) {
                    return McftrHistory.unavailable("mcftr_coverage_unproven");
                }
                try {
                    List<McftrIssSupport.ParsedRow> loaded = fetchRange(from, through);
                    transactions.executeWithoutResult(status ->
                            repository.replaceCoverageAndPoints(from, through, loaded));
                    return McftrHistory.available(from, through, repository.findPoints(from, through));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return McftrHistory.unavailable("mcftr_coverage_unproven");
                } catch (Exception unavailable) {
                    return McftrHistory.unavailable("mcftr_coverage_unproven");
                }
            }
            var missing = repository.missingRanges(from, through);
            if (!missing.isEmpty() && client == null) {
                return McftrHistory.unavailable("mcftr_coverage_unproven");
            }
            try {
                for (var range : missing) {
                    List<McftrIssSupport.ParsedRow> loaded = fetchRange(range.from(), range.through());
                    transactions.executeWithoutResult(status ->
                            repository.saveCoverageAndPoints(range.from(), range.through(), loaded));
                }
                return McftrHistory.available(from, through, repository.findPoints(from, through));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return McftrHistory.unavailable("mcftr_coverage_unproven");
            } catch (Exception unavailable) {
                return McftrHistory.unavailable("mcftr_coverage_unproven");
            }
        }
    }

    private List<McftrIssSupport.ParsedRow> fetchRange(LocalDate from, LocalDate through) throws Exception {
        var collected = new ArrayList<McftrIssSupport.ParsedRow>();
        LocalDate previousDate = null;
        int start = 0;
        int pages = 0;
        while (true) {
            if (++pages > MAX_PAGES) {
                throw new IllegalStateException("exceeded max ISS history pages");
            }
            URI uri = URI.create(endpoint + "?from=" + from + "&till=" + through
                    + "&sort_column=TRADEDATE&sort_order=asc&limit=" + PAGE_SIZE + "&start=" + start
                    + "&tradingsession=1&iss.meta=off&iss.only=history%2Chistory.cursor"
                    + "&history.columns=SECID%2CBOARDID%2CTRADEDATE%2CCLOSE%2CCURRENCYID%2CTRADE_SESSION_DATE");
            var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(12))
                    .header("Accept", "application/json").GET().build();
            var response = client.send(request, info -> McftrIssSupport.limitedBody(MAX_PAGE_BYTES));
            if (response.statusCode() != 200 || !response.uri().equals(uri)
                    || !response.headers().firstValue("Content-Type").orElse("").startsWith("application/json")) {
                throw new IllegalStateException("unexpected ISS response status/headers");
            }
            JsonNode root = McftrIssSupport.MAPPER.readTree(response.body());
            JsonNode history = root.get("history");
            if (history == null || !history.has("columns") || !history.has("data")) {
                throw new IllegalArgumentException("missing history");
            }
            JsonNode columns = history.get("columns");
            JsonNode rows = history.get("data");
            if (!columns.isArray() || !rows.isArray() || rows.size() > PAGE_SIZE) {
                throw new IllegalArgumentException("invalid history payload");
            }
            Map<String, Integer> index = McftrIssSupport.columnIndex(columns,
                    "SECID", "BOARDID", "TRADEDATE", "TRADE_SESSION_DATE", "CLOSE", "CURRENCYID");
            for (JsonNode row : rows) {
                var parsed = McftrIssSupport.parseRow(row, columns.size(), index, from, through);
                if (previousDate != null && !parsed.date().isAfter(previousDate)) {
                    throw new IllegalArgumentException("non-increasing trade date");
                }
                collected.add(parsed);
                previousDate = parsed.date();
            }
            Integer total = readCursorTotal(root.get("history.cursor"), start);
            start += rows.size();
            if (total != null) {
                if (start > total) {
                    throw new IllegalStateException("ISS row count exceeded cursor total");
                }
                if (start == total) {
                    break;
                }
                if (rows.isEmpty()) {
                    throw new IllegalStateException("empty ISS page before cursor total");
                }
            } else if (rows.size() < PAGE_SIZE) {
                break;
            }
        }
        return collected;
    }

    private static Integer readCursorTotal(JsonNode cursor, int expectedStart) {
        if (cursor == null || cursor.isNull()) {
            return null;
        }
        JsonNode columns = cursor.get("columns");
        JsonNode data = cursor.get("data");
        if (columns == null || data == null || !columns.isArray() || !data.isArray() || data.size() != 1) {
            throw new IllegalArgumentException("invalid history.cursor");
        }
        Map<String, Integer> idx = McftrIssSupport.columnIndex(columns, "INDEX", "TOTAL", "PAGESIZE");
        JsonNode row = data.get(0);
        if (!row.isArray() || row.size() != columns.size()) {
            throw new IllegalArgumentException("invalid history.cursor row");
        }
        int cursorIndex = row.get(idx.get("INDEX")).asInt(-1);
        int total = row.get(idx.get("TOTAL")).asInt(-1);
        int pageSize = row.get(idx.get("PAGESIZE")).asInt(-1);
        if (cursorIndex != expectedStart || total < 0 || pageSize != PAGE_SIZE) {
            throw new IllegalArgumentException("unexpected history.cursor values");
        }
        return total;
    }
}
