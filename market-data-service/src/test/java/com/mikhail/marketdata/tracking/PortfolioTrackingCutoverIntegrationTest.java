package com.mikhail.marketdata.tracking;

import com.mikhail.common.marketdata.InstrumentIdentity;
import com.mikhail.common.marketdata.Quote;
import com.mikhail.common.marketdata.QuoteFreshness;
import com.mikhail.common.marketdata.QuoteObservation;
import com.mikhail.marketdata.config.MarketDataProperties;
import com.mikhail.marketdata.repository.PortfolioPositionTickerRepository;
import com.mikhail.marketdata.repository.TrackedTickerRepository;
import com.mikhail.marketdata.service.QuoteService;
import com.mikhail.marketdata.web.dto.QuoteDto;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Instant;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ActiveProfiles("test")
@SpringBootTest(properties = {
        "market-data.portfolio-cutover.mode=snapshot",
        "market-data.portfolio-shadow.enabled=true",
        "market-data.portfolio-shadow.epoch=17c1ee97-25c8-41dd-915a-1715357dddf6",
        "market-data.portfolio-shadow.read-key=pt-market-tracked-synthetic-only-fixture-key-20261204",
        "market-data.portfolio-shadow.mapping-revision=fixture-r1",
        "market-data.portfolio-shadow.max-age=PT1M",
        "market-data.portfolio-shadow.interval=P1D",
        "market-data.tickers=CFG",
        "market-data.news.cache-ttl-seconds=0",
        "market-data.trading-hours.enforced=true",
        "e1.market.operations-key=synthetic-market-ops-fixture",
        "spring.flyway.locations=classpath:db/migration,classpath:db/roles",
        "spring.datasource.hikari.schema=market_data"
})
@AutoConfigureMockMvc
@Testcontainers
class PortfolioTrackingCutoverIntegrationTest {
    private static final UUID EPOCH = UUID.fromString("17c1ee97-25c8-41dd-915a-1715357dddf6");
    private static final String NS = "portfolio-verified-listings-v2";
    private static final String KEY = "pt-market-tracked-synthetic-only-fixture-key-20261204";
    private static final String OPS = "synthetic-market-ops-fixture";
    private static final AtomicReference<String> PAGE = new AtomicReference<>();
    private static final HttpServer STUB = stub();
    private static final String ORIGIN = "http://127.0.0.1:" + STUB.getAddress().getPort();

    @Container static final org.testcontainers.kafka.KafkaContainer KAFKA = new org.testcontainers.kafka.KafkaContainer("apache/kafka:4.1.2");

    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withInitScript("portfolio-cutover-roles.sql");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("market-data.portfolio-shadow.origin", () -> ORIGIN);
        r.add("market-data.news.feeds", () -> ORIGIN + "/rss");
        r.add("moex.base-url", () -> ORIGIN);
        r.add("t-invest.base-url", () -> ORIGIN);
        r.add("t-invest.token", () -> "");
    }

    @AfterAll static void stop() { STUB.stop(0); }

    @Autowired MockMvc http;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired PortfolioTrackingShadowPoller poller;
    @Autowired TrackingKafkaInbox inbox;
    @Autowired TrackedUniverseService trackedUniverse;
    @Autowired ObjectMapper json;
    @Autowired MarketDataProperties marketProperties;
    @Autowired TrackedTickerRepository manual;
    @Autowired PortfolioPositionTickerRepository legacy;
    @MockitoSpyBean QuoteService quoteService;

    @Test
    void bothConsumersSwitchAndKeepLastProvedMembershipWithoutCrossSchemaSql() throws Exception {
        org.mockito.Mockito.doAnswer(call -> call.<List<String>>getArgument(0).stream()
                .map(PortfolioTrackingCutoverIntegrationTest::quote)
                .map(q -> QuoteDto.of(observation(q), false, QuoteFreshness.FRESH)).toList()).when(quoteService).getQuotes(anyList());
        org.mockito.Mockito.doAnswer(call -> Optional.of(observation(quote(call.getArgument(0)))))
                .when(quoteService).fetchLiveQuote(anyString());
        org.mockito.Mockito.doAnswer(call -> Optional.of(observation(quote(call.<com.mikhail.common.marketdata.VerifiedListing>getArgument(0).ticker()))))
                .when(quoteService).fetchVerifiedQuote(org.mockito.ArgumentMatchers.any());
        jdbc.sql("INSERT INTO market_data.tracked_tickers (ticker) VALUES ('MANUAL')").update();
        jdbc.sql("INSERT INTO public.position (ticker) VALUES ('LEGACYONLY')").update();
        jdbc.sql("REVOKE SELECT (ticker) ON public.position FROM market_runtime").update();
        var denied = assertThrows(DataAccessException.class, () -> asRuntime(() ->
                jdbc.sql("SELECT ticker FROM public.position").query(String.class).list()));
        assertEquals("42501", assertInstanceOf(SQLException.class, denied.getMostSpecificCause()).getSQLState());

        asRuntime(() -> universe("unavailable", "CFG", "MANUAL"));
        var before = PAGE.get();
        assertNull(before);
        jdbc.sql("""
                INSERT INTO market_data.portfolio_tracking_mapping
                    (namespace, epoch, mapping_revision, instrument_id, route_ticker, venue, evidence_ref)
                VALUES (:ns, :epoch, 'fixture-r1', '17', 'MAPPED', 'FIXTURE', 'fixture:independent-catalog/17'),
                       (:ns, :epoch, 'fixture-r1', '18', 'MANUAL', 'FIXTURE', 'fixture:independent-catalog/18')
                """).param("ns", NS).param("epoch", EPOCH).update();
        // Old ticker/venue-only aliases do not attest a specific issue or provider listing.
        PAGE.set(page(7, Instant.now().minusSeconds(1), "17", "18"));
        asRuntime(poller::poll);
        assertEquals("unavailable", poller.latest().coverage());
        jdbc.sql("""
                UPDATE market_data.portfolio_tracking_mapping SET source_name='fixture-quote',
                  external_id=route_ticker, issue_isin='RU0009029540', trading_class='F1', instrument_kind='share', currency='RUB'
                """).update();
        PAGE.set(page(7, Instant.now().minusSeconds(1), "17", "18"));
        asRuntime(poller::poll);
        assertEquals("unavailable", poller.latest().coverage(), "bare IDs cannot prove the producer and consumer agree on the listing");
        PAGE.set(page(7, Instant.now().minusSeconds(1), key("17"), key("18")));
        asRuntime(poller::poll);
        asRuntime(() -> universe("fresh", "CFG", "MANUAL", "MAPPED"));
        asRuntime(() -> assertEquals(List.of("CFG", "MANUAL"), trackedUniverse.select().unqualified(),
                "a manual subscription and a qualified listing are separate inputs"));
        asRuntime(() -> {
            http.perform(post("/api/refresh").header("X-Service-Key", OPS)).andExpect(status().isAccepted())
                    .andExpect(header().string("X-Portfolio-Tracking", "fresh"))
                    .andExpect(jsonPath("$.refreshed", containsInAnyOrder("CFG", "MANUAL", "MAPPED")))
                    .andExpect(jsonPath("$.routeResults[?(@.listing.ticker=='MANUAL')].listing.tradingClass", containsInAnyOrder("F1")));
            http.perform(get("/api/news").header("X-Service-Key", OPS)).andExpect(status().isOk())
                    .andExpect(jsonPath("$[?(@.title=='MAPPED bulletin')].listingCandidates[0].tradingClass", containsInAnyOrder("F1")));
            assertEquals(List.of("CFG", "MANUAL", "MAPPED"), jdbc.sql("""
                    SELECT DISTINCT ticker FROM market_data.price_quotes ORDER BY ticker
                    """).query(String.class).list());
            http.perform(get("/api/news").param("tickers", "EXPLICIT")).andExpect(status().isOk())
                    .andExpect(header().doesNotExist("X-Portfolio-Tracking"))
                    .andExpect(jsonPath("$[*].tickers[0]", containsInAnyOrder("EXPLICIT")));
        });

        // The coverage belongs to the stored routes, including when another poller publishes them.
        var peer = new PortfolioTrackingShadowPoller(json, new PortfolioTrackingStore(jdbc, json), inbox,
                ORIGIN, KEY, EPOCH, "PT1M", "fixture-r1");
        PAGE.set(page(7, Instant.now().minusSeconds(1), key("17"), key("18"))
                .replace("\"unboundCount\":0", "\"unboundCount\":2"));
        asRuntime(peer::poll);
        assertEquals("partial-unbound", peer.latest().coverage(), "peer accepted partial snapshot");
        asRuntime(() -> universe("partial-unbound", "CFG", "MANUAL", "MAPPED"));
        PAGE.set(page(7, Instant.now().minusSeconds(1), key("17"), key("18")));
        asRuntime(poller::poll);

        // Deliberate pre-retirement rollback is distinct from an automatic outage fallback.
        jdbc.sql("GRANT SELECT (ticker) ON public.position TO market_runtime").update();
        var shadow = new TrackedUniverseService(marketProperties, manual, legacy, Optional.of(poller), "shadow");
        var rollback = new TrackedUniverseService(marketProperties, manual, legacy, Optional.of(poller), "legacy");
        asRuntime(() -> {
            assertEquals("shadow-mismatch", shadow.select().portfolioCoverage());
            assertEquals(List.of("CFG", "LEGACYONLY", "MANUAL"), rollback.select().tickers());
        });
        jdbc.sql("DELETE FROM public.position").update();
        jdbc.sql("INSERT INTO public.position (ticker) VALUES ('MANUAL'), ('MAPPED')").update();
        asRuntime(() -> assertEquals("shadow-tickers-match", shadow.select().portfolioCoverage()));
        jdbc.sql("REVOKE SELECT (ticker) ON public.position FROM market_runtime").update();

        PAGE.set(page(8, Instant.now().minusSeconds(1), "999"));
        asRuntime(poller::poll);
        asRuntime(() -> universe("stale", "CFG", "MANUAL", "MAPPED"));
        PAGE.set(null);
        var restarted = new PortfolioTrackingShadowPoller(json, new PortfolioTrackingStore(jdbc, json), inbox,
                ORIGIN, KEY, EPOCH, "PT1M", "fixture-r1");
        asRuntime(restarted::poll);
        asRuntime(() -> {
            assertEquals("stale", restarted.latest().coverage());
            assertEquals(List.of("MANUAL", "MAPPED"), restarted.latest().tickers());
        });

        PAGE.set(page(6, Instant.now().minusSeconds(1)));
        asRuntime(restarted::poll);
        asRuntime(() -> assertEquals(List.of("MANUAL", "MAPPED"), restarted.latest().tickers()));
        asRuntime(() -> universe("stale", "CFG", "MANUAL", "MAPPED"));
        PAGE.set(page(8, Instant.now().minusSeconds(1)));
        asRuntime(poller::poll);
        asRuntime(() -> universe("fresh", "CFG", "MANUAL"));

        var eventId = UUID.randomUUID();
        var event = new com.mikhail.common.events.TrackedInstrumentsChangedV1(1,eventId,NS,EPOCH,9,UUID.randomUUID(),
                "live",Instant.now(),"a".repeat(64));
        var entry=new org.apache.kafka.clients.consumer.ConsumerRecord<>(com.mikhail.common.events.TrackedInstrumentsChangedV1.TOPIC,
                0,0L,event.partitionKey(),json.writeValueAsString(event));
        entry.headers().add("event-id",eventId.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var topic=com.mikhail.common.events.TrackedInstrumentsChangedV1.TOPIC;
        var bootstrap=KAFKA.getBootstrapServers();
        try (var admin=org.apache.kafka.clients.admin.Admin.create(java.util.Map.of("bootstrap.servers",bootstrap))) {
            admin.createTopics(List.of(new org.apache.kafka.clients.admin.NewTopic(topic,1,(short) 1)))
                    .all().get(15,java.util.concurrent.TimeUnit.SECONDS);
        }
        var connection=new com.mikhail.events.KafkaConnection(bootstrap,"PLAINTEXT","","",false);
        try (var sender=connection.producer();
             var receiver=new com.mikhail.events.KafkaInboxPoller(connection,"market-integration-fixture",List.of(topic),sender,inbox::record)) {
            sender.send(new com.mikhail.events.Outbox.Event(eventId,topic,event.partitionKey(),9,entry.value()));
            long deadline=System.nanoTime()+Duration.ofSeconds(18).toNanos();
            while (inbox.required(EPOCH)<9 && System.nanoTime()<deadline) receiver.once();
        }
        asRuntime(() -> {
            assertEquals(com.mikhail.events.KafkaInboxPoller.Disposition.APPLIED,inbox.record(entry));
            assertEquals(9,inbox.required(EPOCH));
            universe("stale", "CFG", "MANUAL");
        });
        PAGE.set(page(9, Instant.now().minusMillis(10), key("17")));
        asRuntime(poller::reconcileIfBehind);
        asRuntime(() -> universe("fresh", "CFG", "MANUAL", "MAPPED"));
    }

    private String key(String id) {
        return jdbc.sql("SELECT instrument_id || '@' || encode(sha256(convert_to(jsonb_build_array(route_ticker,venue,source_name,external_id,issue_isin,trading_class,instrument_kind,currency)::text,'UTF8')),'hex') FROM market_data.portfolio_tracking_mapping WHERE instrument_id=:id")
                .param("id",id).query(String.class).single();
    }

    private void universe(String coverage, String... tickers) throws Exception {
        for (String path : List.of("/api/quotes", "/api/news")) {
            http.perform(get(path).header("X-Service-Key", OPS)).andExpect(status().isOk())
                    .andExpect(header().string("X-Portfolio-Tracking", coverage))
                    .andExpect(jsonPath(path.endsWith("news") ? "$[*].tickers[0]" : "$[*].ticker", containsInAnyOrder(tickers)));
        }
    }

    private void asRuntime(ThrowingBlock run) {
        tx.executeWithoutResult(status -> {
            jdbc.sql("SET LOCAL ROLE market_runtime").update();
            assertEquals("market_runtime", jdbc.sql("SELECT current_user").query(String.class).single());
            try {
                run.run();
            } catch (RuntimeException | AssertionError e) {
                throw e;
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
    }

    @FunctionalInterface interface ThrowingBlock { void run() throws Exception; }

    private static QuoteObservation observation(Quote quote) {
        return new QuoteObservation(quote, Instant.now());
    }

    private static Quote quote(String ticker) {
        return new Quote(ticker, BigDecimal.TEN, "RUB", Instant.now(), "fixture-quote", new InstrumentIdentity(ticker, null, null, "RU0009029540", "F1", "share"), null);
    }

    private static String page(long seq, Instant confirmed, String... ids) throws Exception {
        var hash = MessageDigest.getInstance("SHA-256");
        for (var id : ids) {
            byte[] bytes = id.getBytes(StandardCharsets.UTF_8);
            hash.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
            hash.update(bytes);
        }
        return """
                {"schemaVersion":2,"unboundCount":0,"namespace":"%s","epoch":"%s","snapshotId":"%s","throughSeq":%d,
                 "confirmedAsOf":"%s","pageIndex":0,"ids":%s,"totalCount":%d,"setDigest":"%s","complete":true}
                """.formatted(NS, EPOCH, UUID.randomUUID(), seq, confirmed,
                List.of(ids).stream().map(id -> "\"" + id + "\"").collect(java.util.stream.Collectors.joining(",", "[", "]")),
                ids.length, HexFormat.of().formatHex(hash.digest()));
    }

    private static HttpServer stub() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/internal/market/tracked-instruments", request -> {
                try (request) {
                    var page = PAGE.get();
                    if (page == null) { request.sendResponseHeaders(503, -1); return; }
                    if (!KEY.equals(request.getRequestHeaders().getFirst("X-Service-Key"))) {
                        request.sendResponseHeaders(401, -1); return;
                    }
                    byte[] data = page.getBytes(StandardCharsets.UTF_8);
                    request.sendResponseHeaders(200, data.length);
                    request.getResponseBody().write(data);
                }
            });
            server.createContext("/rss", request -> {
                try (request) {
                    String items = List.of("CFG", "MANUAL", "MAPPED", "LEGACYONLY", "EXPLICIT").stream()
                            .map(ticker -> "<item><title>" + ticker + " bulletin</title><link>https://example.test/" + ticker
                                    + "</link><description>RU0009029540 FIXTURE:F1:" + ticker + "</description></item>").collect(java.util.stream.Collectors.joining());
                    byte[] data = ("<rss version=\"2.0\"><channel><title>fixture</title>" + items + "</channel></rss>")
                            .getBytes(StandardCharsets.UTF_8);
                    request.sendResponseHeaders(200, data.length);
                    request.getResponseBody().write(data);
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
