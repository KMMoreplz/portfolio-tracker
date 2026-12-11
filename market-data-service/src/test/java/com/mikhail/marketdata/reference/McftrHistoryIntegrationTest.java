package com.mikhail.marketdata.reference;

import com.mikhail.common.marketdata.McftrHistory;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ActiveProfiles("test")
@SpringBootTest(properties = {
        "spring.flyway.locations=classpath:db/migration,classpath:db/roles",
        "spring.datasource.hikari.schema=market_data"
})
@AutoConfigureMockMvc
@Testcontainers
class McftrHistoryIntegrationTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withInitScript("portfolio-cutover-roles.sql");

    @DynamicPropertySource
    static void db(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired MockMvc mockMvc;
    @Autowired JdbcClient jdbc;
    @Autowired McftrHistoryRepository repository;
    @Autowired TransactionTemplate transactions;

    @BeforeEach
    void clearTables() {
        jdbc.sql("DELETE FROM market_data.mcftr_daily_close").update();
        jdbc.sql("DELETE FROM market_data.mcftr_history_coverage").update();
    }

    @Test
    void historyEndpointExistsAndDegradesWhenUncoveredAndSourceDisabled() throws Exception {
        mockMvc.perform(get("/internal/market-reference/mcftr/history")
                        .param("from", "2026-11-02")
                        .param("through", "2026-11-06"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.series").value(McftrHistory.SERIES))
                .andExpect(jsonPath("$.board").value(McftrHistory.BOARD))
                .andExpect(jsonPath("$.currency").value(McftrHistory.CURRENCY))
                .andExpect(jsonPath("$.points").isEmpty());
    }

    @Test
    void fetchesPaginatedHistoryPersistsInPostgresReusesWithoutHttpAndExtendsDelta() throws Exception {
        var calls = new AtomicInteger();
        var queriedRanges = new ArrayList<String>();
        var allSeries = new TreeMap<LocalDate, String>();
        LocalDate start = LocalDate.of(2026, 6, 1);
        for (int i = 0; i < 105; i++) {
            allSeries.put(start.plusDays(i), new BigDecimal("6000").add(new BigDecimal(i).movePointLeft(2)).toPlainString());
        }
        LocalDate tailEnd = start.plusDays(110);
        allSeries.put(tailEnd, "6200.55");

        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/history", exchange -> {
            calls.incrementAndGet();
            Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
            LocalDate from = LocalDate.parse(query.get("from"));
            LocalDate till = LocalDate.parse(query.get("till"));
            int offset = Integer.parseInt(query.get("start"));
            int limit = Integer.parseInt(query.get("limit"));
            queriedRanges.add(from + ".." + till + "@" + offset);
            List<Map.Entry<LocalDate, String>> matching = allSeries.subMap(from, true, till, true).entrySet().stream().toList();
            List<Map.Entry<LocalDate, String>> page = matching.stream().skip(offset).limit(limit).toList();
            var rows = new StringBuilder();
            for (int i = 0; i < page.size(); i++) {
                if (i > 0) rows.append(',');
                var entry = page.get(i);
                rows.append("[\"MCFTR\",\"RTSI\",\"%s\",\"%s\",%s,\"RUB\"]"
                        .formatted(entry.getKey(), entry.getKey(), entry.getValue()));
            }
            byte[] body = ("{\"history\":{\"columns\":[\"SECID\",\"BOARDID\",\"TRADEDATE\",\"TRADE_SESSION_DATE\",\"CLOSE\",\"CURRENCYID\"],"
                    + "\"data\":[" + rows + "]},"
                    + "\"history.cursor\":{\"columns\":[\"INDEX\",\"TOTAL\",\"PAGESIZE\"],\"data\":[["
                    + offset + "," + matching.size() + "," + limit + "]]}}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var service = McftrHistoryService.forLoopbackTest(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/history"),
                    Clock.fixed(Instant.parse("2026-12-11T09:00:00Z"), ZoneOffset.UTC),
                    repository, transactions);

            // 1. Initial 105-day fetch requires 2 ISS pages (100 + 5).
            LocalDate firstEnd = start.plusDays(104);
            var first = service.history(start, firstEnd);
            assertThat(first.available()).isTrue();
            assertThat(first.points()).hasSize(105);
            assertThat(first.points().getFirst()).isEqualTo(new McftrHistory.Point(start, "6000"));
            assertThat(first.points().getLast()).isEqualTo(new McftrHistory.Point(firstEnd, "6001.04"));
            assertThat(calls.get()).isEqualTo(2);

            // 2. Repeated read on sub-interval makes 0 HTTP calls and serves from DB.
            var cached = service.history(start.plusDays(10), start.plusDays(50));
            assertThat(cached.available()).isTrue();
            assertThat(cached.points()).hasSize(41);
            assertThat(calls.get()).isEqualTo(2);

            // 3. Extending range queries only the missing delta [firstEnd+1 .. tailEnd] and merges coverage.
            var extended = service.history(start, tailEnd);
            assertThat(extended.available()).isTrue();
            assertThat(extended.points()).hasSize(106);
            assertThat(extended.points().getLast()).isEqualTo(new McftrHistory.Point(tailEnd, "6200.55"));
            assertThat(calls.get()).isEqualTo(3);
            assertThat(queriedRanges.getLast()).isEqualTo(firstEnd.plusDays(1) + ".." + tailEnd + "@0");

            // Merged into a single contiguous coverage interval.
            assertThat(jdbc.sql("SELECT count(*) FROM market_data.mcftr_history_coverage").query(Integer.class).single())
                    .isEqualTo(1);
            // Also verify endpoint serves persisted range even with source client disabled!
            mockMvc.perform(get("/internal/market-reference/mcftr/history")
                            .param("from", start.toString())
                            .param("through", tailEnd.toString()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.available").value(true))
                    .andExpect(jsonPath("$.points.length()").value(106))
                    .andExpect(jsonPath("$.points[105].close").value("6200.55"));

            // 4. forceRefresh=true re-fetches from ISS rather than reusing cached coverage.
            var refreshed = service.history(start, tailEnd, true);
            assertThat(refreshed.available()).isTrue();
            assertThat(calls.get()).isEqualTo(5);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void failedOrMalformedIssResponseDoesNotExtendCoverage() throws Exception {
        var fail = new AtomicBoolean(true);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/history", exchange -> {
            byte[] body = fail.get()
                    ? "{\"history\":{\"columns\":[\"SECID\",\"BOARDID\",\"TRADEDATE\",\"TRADE_SESSION_DATE\",\"CLOSE\",\"CURRENCYID\"],\"data\":[[\"MCFTR\",\"TQBR\",\"2026-12-01\",\"2026-12-01\",100,\"RUB\"]]}}"
                            .getBytes(StandardCharsets.UTF_8)
                    : "{\"history\":{\"columns\":[\"SECID\",\"BOARDID\",\"TRADEDATE\",\"TRADE_SESSION_DATE\",\"CLOSE\",\"CURRENCYID\"],\"data\":[[\"MCFTR\",\"RTSI\",\"2026-12-01\",\"2026-12-01\",6500.12,\"RUB\"]]},\"history.cursor\":{\"columns\":[\"INDEX\",\"TOTAL\",\"PAGESIZE\"],\"data\":[[0,1,100]]}}"
                            .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var service = McftrHistoryService.forLoopbackTest(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/history"),
                    Clock.fixed(Instant.parse("2026-12-11T09:00:00Z"), ZoneOffset.UTC),
                    repository, transactions);
            var day = LocalDate.of(2026, 12, 1);
            assertThat(service.history(day, day).available()).isFalse();
            assertThat(jdbc.sql("SELECT count(*) FROM market_data.mcftr_history_coverage").query(Integer.class).single()).isZero();
            assertThat(service.history(LocalDate.of(2004, 12, 29), day).available()).isFalse();
            assertThat(service.history(day, LocalDate.of(2026, 12, 11)).available()).isFalse();

            fail.set(false);
            var recovered = service.history(day, day);
            assertThat(recovered.available()).isTrue();
            assertThat(recovered.points()).containsExactly(new McftrHistory.Point(day, "6500.12"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void marketRuntimeRoleHasRequiredPrivilegesForHistoryAndCoverageMerging() {
        transactions.executeWithoutResult(status -> {
            jdbc.sql("SET LOCAL ROLE market_runtime").update();
            assertThat(jdbc.sql("SELECT current_user").query(String.class).single()).isEqualTo("market_runtime");
            var d1 = LocalDate.of(2026, 11, 2);
            var d2 = LocalDate.of(2026, 11, 5);
            repository.saveCoverageAndPoints(d1, LocalDate.of(2026, 11, 3),
                    List.of(new McftrIssSupport.ParsedRow(d1, new BigDecimal("7078.67"))));
            repository.saveCoverageAndPoints(LocalDate.of(2026, 11, 4), d2,
                    List.of(new McftrIssSupport.ParsedRow(d2, new BigDecimal("7078.15"))));
            assertThat(repository.isCovered(d1, d2)).isTrue();
            assertThat(repository.findPoints(d1, d2)).hasSize(2);
        });
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        var map = new java.util.HashMap<String, String>();
        if (rawQuery == null) return map;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) map.put(pair.substring(0, eq), pair.substring(eq + 1));
        }
        return map;
    }
}
