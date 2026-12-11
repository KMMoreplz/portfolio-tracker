package com.mikhail.marketdata;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.mikhail.marketdata.resilience.ResilienceExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ActiveProfiles("test")
@SpringBootTest(properties = {"market-data.cache.quote-ttl=PT2S", "market-data.cache.namespace=fixture",
        "market-data.resilience.retry.max-attempts=1", "market-data.tickers=SBER",
        "market-data.cache.timeout=PT0.5S", "market-data.quote-freshness.fresh-for=PT2M",
        "market-data.news.cache-ttl-seconds=30", "e1.market.operations-key=synthetic-market-ops-fixture"})
@AutoConfigureMockMvc
@Testcontainers
class MarketRedisCacheIntegrationTest {
    private static final String INSTRUMENT_PREFIX = "/tinkoff.public.invest.api.contract.v1.InstrumentsService/";
    private static final String FIND_INSTRUMENT_PATH = INSTRUMENT_PREFIX + "FindInstrument";
    private static final String GET_LAST_PRICES_PATH =
            "/tinkoff.public.invest.api.contract.v1.MarketDataService/GetLastPrices";

    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");
    @Container static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);
    static final WireMockServer wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());

    static { wireMock.start(); }

    @AfterAll static void stopFixture() { wireMock.stop(); }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("market-data.cache.redis-url", () -> "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
        registry.add("t-invest.base-url", wireMock::baseUrl);
        registry.add("t-invest.token", () -> "fixture-token");
        registry.add("moex.base-url", wireMock::baseUrl);
        registry.add("market-data.smart-lab.base-url", wireMock::baseUrl);
        registry.add("market-data.news.feeds", () -> wireMock.baseUrl() + "/rss.xml");
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired MeterRegistry meters;
    @Autowired ResilienceExecutor resilience;

    @BeforeEach
    void clearFixture() throws Exception {
        wireMock.resetAll();
        jdbc.sql("DELETE FROM market_data.price_quotes").update();
        jdbc.sql("DELETE FROM market_data.instrument_daily_candle").update();
        jdbc.sql("DELETE FROM market_data.instrument_history_coverage").update();
        assertThat(REDIS.execInContainer("redis-cli", "FLUSHDB").getStdout()).contains("OK");
        for (String source : new String[]{"t-invest", "moex-iss", "smart-lab", "news-rss"}) resilience.reset(source);
    }

    @Test
    void repeatQuoteIsReadWithoutAnotherProviderCall() throws Exception {
        stubInstrument("SBER");
        stubLastPrice("SBER", "301", 0, Instant.now().minusSeconds(10));
        double hits = count("QUOTE", "hit");
        var first = quoteBody(301);
        assertThat(quoteBody(301)).isEqualTo(first);
        assertThat(count("QUOTE", "hit")).isGreaterThan(hits);
        providerCalls(1);
    }

    @Test
    void ttlRefreshesQuoteAndUsesNewObservationWithoutChangingOldTimestamps() throws Exception {
        stubInstrument("SBER");
        stubLastPrice("SBER", "301", 0, Instant.now().minusSeconds(10));
        String first = quoteBody(301);
        stubLastPrice("SBER", "302", 0, Instant.now().minusSeconds(2));
        assertThat(quoteBody(301)).isEqualTo(first);
        await().atMost(Duration.ofSeconds(5)).until(() -> redisCount("QUOTE") == 0);
        assertThat(quoteBody(302)).isNotEqualTo(first);
        providerCalls(2);
    }

    @Test
    void manualRefreshInvalidatesBothUnqualifiedAndMatchingIsinQueriesAfterSaving() throws Exception {
        stubInstrument("SBER");
        stubLastPrice("SBER", "301", 0, Instant.now().minusSeconds(60));
        quoteBody(301);
        qualified(301);
        mvc.perform(get("/api/quotes/SBER").param("isin", "US0000000001")).andExpect(status().isNotFound());
        providerCalls(2);
        stubLastPrice("SBER", "303", 0, Instant.now().minusSeconds(1));
        mvc.perform(post("/api/refresh").header("X-Service-Key", "synthetic-market-ops-fixture"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.refreshed[0]").value("SBER"));
        assertThat(jdbc.sql("SELECT count(*) FROM market_data.price_quotes WHERE price = 303 AND refresh_observation")
                .query(Long.class).single()).isEqualTo(1);
        String key = "pt:market:v1:fixture:generation:" + com.mikhail.marketdata.cache.MarketCache.digest("SBER");
        assertThat(REDIS.execInContainer("redis-cli", "DEL", key).getStdout().strip()).isEqualTo("1");
        quoteBody(303);
        qualified(303);
    }

    @Test
    void concurrentColdReadsCallProviderOnlyOnce() throws Exception {
        stubInstrument("SBER");
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo(GET_LAST_PRICES_PATH)).willReturn(WireMock.okJson("""
                {"lastPrices":[{"instrumentUid":"uid-SBER","price":{"units":"304"},"time":"%s"}]}
                """.formatted(Instant.now().minusSeconds(10))).withFixedDelay(500)));
        double coalesced = count("QUOTE", "coalesced");
        try (var pool = Executors.newFixedThreadPool(8)) {
            var gate = new CountDownLatch(1);
            var reads = new ArrayList<java.util.concurrent.Future<String>>();
            for (int i = 0; i < 8; i++) reads.add(pool.submit(() -> {
                gate.await();
                return quoteBody(304);
            }));
            gate.countDown();
            String first = reads.getFirst().get(6, TimeUnit.SECONDS);
            for (var read : reads) assertThat(read.get(6, TimeUnit.SECONDS)).isEqualTo(first);
        }
        providerCalls(1);
        assertThat(count("QUOTE", "coalesced")).isGreaterThan(coalesced);
    }

    @Test
    void outageBypassesRedisAndCanonicalFallbackRemainsStale() throws Exception {
        stubInstrument("SBER");
        var marketTime = Instant.now().minusSeconds(30).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        stubLastPrice("SBER", "305", 0, marketTime);
        quoteBody(305);
        var capturedAt = jdbc.sql("SELECT captured_at FROM market_data.price_quotes WHERE price = 305")
                .query(java.time.OffsetDateTime.class).single().toInstant();
        stubAllSourcesWithServerError();
        double errors = count("QUOTE", "error");
        assertThat(REDIS.execInContainer("redis-cli", "CLIENT", "PAUSE", "6000", "ALL").getStdout()).contains("OK");
        long started = System.nanoTime();
        mvc.perform(get("/api/quotes/SBER")).andExpect(status().isOk())
                .andExpect(jsonPath("$.price").value(305)).andExpect(jsonPath("$.quotedAt").value(marketTime.toString()))
                .andExpect(jsonPath("$.capturedAt").value(capturedAt.toString()))
                .andExpect(jsonPath("$.freshness").value("STALE")).andExpect(jsonPath("$.cached").value(true));
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
        assertThat(count("QUOTE", "error")).isGreaterThan(errors);
        assertThat(jdbc.sql("SELECT count(*) FROM market_data.price_quotes").query(Long.class).single()).isEqualTo(1);
        wireMock.resetAll();
        for (String source : new String[]{"t-invest", "moex-iss"}) resilience.reset(source);
        stubInstrument("SBER");
        stubLastPrice("SBER", "306", 0, Instant.now().minusSeconds(1));
        quoteBody(306);
        assertThat(REDIS.execInContainer("redis-cli", "PING").getStdout()).contains("PONG");
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            quoteBody(306);
            assertThat(redisCount("QUOTE")).isPositive();
        });
    }

    @Test
    void staleObservationIsNotPromotedWhenRepeated() throws Exception {
        stubInstrument("SBER");
        stubLastPrice("SBER", "308", 0, Instant.now().minusSeconds(180));
        for (int i = 0; i < 2; i++) {
            mvc.perform(get("/api/quotes/SBER")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.freshness").value("STALE"));
        }
        providerCalls(2);
        assertThat(redisCount("QUOTE")).isZero();
    }

    @Test
    void redisHitDoesNotKeepQuoteFreshPastMarketAge() throws Exception {
        stubInstrument("SBER");
        var marketTime = Instant.now().minusSeconds(117);
        stubLastPrice("SBER", "309", 0, marketTime);
        quoteBody(309);
        var keys = REDIS.execInContainer("redis-cli", "--scan", "--pattern", "pt:market:v1:fixture:QUOTE:*")
                .getStdout().lines().filter(line -> !line.isBlank()).toList();
        assertThat(keys).hasSize(2);
        for (String key : keys) {
            assertThat(REDIS.execInContainer("redis-cli", "PEXPIRE", key, "15000").getStdout().strip()).isEqualTo("1");
        }
        await().atMost(Duration.ofSeconds(5)).until(() -> Instant.now().isAfter(marketTime.plusSeconds(120)));
        mvc.perform(get("/api/quotes/SBER")).andExpect(status().isOk())
                .andExpect(jsonPath("$.price").value(309)).andExpect(jsonPath("$.freshness").value("STALE"));
        providerCalls(2);
    }

    @Test
    void historyHasRangeSpecificKeysAndMetadataIsReused() throws Exception {
        stubInstrument("SBER");
        String candles = "/tinkoff.public.invest.api.contract.v1.MarketDataService/GetCandles";
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo(candles)).willReturn(WireMock.okJson("""
                {"priceCurrency":"rub","candles":[
                  {"isComplete":true,"time":"2026-11-07T00:00:00Z",
                   "open":{"units":"295"},"high":{"units":"300"},"low":{"units":"290"},"close":{"units":"298"}},
                  {"isComplete":true,"time":"2026-11-11T00:00:00Z",
                   "open":{"units":"299"},"high":{"units":"302"},"low":{"units":"298"},"close":{"units":"300"}}
                ]}
                """)));
        for (String to : new String[]{"2026-11-10", "2026-11-10", "2026-11-11"}) {
            mvc.perform(get("/api/quotes/SBER/history").param("from", "2026-11-01").param("to", to))
                    .andExpect(status().isOk()).andExpect(jsonPath("$[0].valuationPrice").value(298));
        }
        wireMock.verify(2, WireMock.postRequestedFor(WireMock.urlEqualTo(candles)));
        wireMock.verify(1, WireMock.postRequestedFor(WireMock.urlEqualTo(FIND_INSTRUMENT_PATH)));
        assertThat(redisCount("HISTORY")).isEqualTo(4);
        assertThat(redisCount("METADATA")).isEqualTo(2);
    }

    @Test
    void dividendAndRssCachesAreSeparateAndNewsFiltersRemainPerRequest() throws Exception {
        stubInstrument("SBER");
        String dividends = INSTRUMENT_PREFIX + "GetDividends";
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo(dividends)).willReturn(WireMock.okJson("""
                {"dividends":[{"paymentDate":"2026-11-07T00:00:00Z","dividendNet":{"units":"33","currency":"RUB"}}]}
                """)));
        wireMock.stubFor(WireMock.get(WireMock.urlEqualTo("/rss.xml")).willReturn(WireMock.okXml("""
                <rss><channel><item><title>SBER price</title><link>https://example.test/1</link></item>
                <item><title>LKOH board</title><link>https://example.test/2</link></item></channel></rss>
                """)));
        for (int i = 0; i < 2; i++) {
            mvc.perform(get("/api/dividends/SBER")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.past[0].amountPerShare").value(33));
        }
        for (String ticker : new String[]{"SBER", "LKOH"}) {
            mvc.perform(get("/api/news").param("tickers", ticker).param("limit", "1"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$[0].tickers[0]").value(ticker));
        }
        wireMock.verify(1, WireMock.postRequestedFor(WireMock.urlEqualTo(dividends)));
        wireMock.verify(1, WireMock.getRequestedFor(WireMock.urlEqualTo("/rss.xml")));
        assertThat(redisCount("DIVIDEND")).isPositive();
        assertThat(redisCount("NEWS")).isPositive();
    }

    @Test
    void repeatedVerifiedRouteUsesCache() throws Exception {
        stubInstrument("SBER");
        stubLastPrice("SBER", "310", 0, Instant.now().minusSeconds(1));
        for (int i = 0; i < 2; i++) {
            mvc.perform(get("/api/quotes/SBER").param("isin", "RU0009029540").param("source", "t-invest")
                            .param("externalId", "uid-SBER").param("tradingClass", "TQBR").param("kind", "share")
                            .param("venue", "MOEX").param("currency", "RUB"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.price").value(310));
        }
        providerCalls(1);
    }

    private String quoteBody(int expected) throws Exception {
        return mvc.perform(get("/api/quotes/SBER")).andExpect(status().isOk())
                .andExpect(jsonPath("$.price").value(expected))
                .andExpect(jsonPath("$.freshness").value("FRESH"))
                .andReturn().getResponse().getContentAsString();
    }

    private void qualified(int expected) throws Exception {
        mvc.perform(get("/api/quotes/SBER").param("isin", "RU0009029540"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.price").value(expected));
    }

    private void providerCalls(int count) {
        wireMock.verify(count, WireMock.postRequestedFor(WireMock.urlEqualTo(GET_LAST_PRICES_PATH)));
    }

    private long redisCount(String region) throws Exception {
        var response = REDIS.execInContainer("redis-cli", "--scan", "--pattern", "pt:market:v1:fixture:" + region + ":*");
        assertThat(response.getExitCode()).isZero();
        return response.getStdout().lines().filter(line -> !line.isBlank()).count();
    }

    private double count(String region, String outcome) {
        return meters.counter("market.cache.requests", "region", region, "outcome", outcome).count();
    }

    private void stubInstrument(String ticker) {
        stubInstrument(ticker, "Сбербанк");
    }

    private void stubInstrument(String ticker, String name) {
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo(FIND_INSTRUMENT_PATH)).willReturn(WireMock.aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {"instruments":[{"uid":"uid-%s","ticker":"%s","name":"%s",
                        "isin":"RU0009029540","lot":10,"classCode":"TQBR",
                        "instrumentType":"share","apiTradeAvailableFlag":true}]}
                        """.formatted(ticker, ticker, name))));
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo(INSTRUMENT_PREFIX + "GetInstrumentBy"))
                .willReturn(WireMock.okJson("""
                        {"instrument":{"uid":"uid-%s","ticker":"%s","name":"%s","isin":"RU0009029540",
                        "figi":"BBG000FIXTURE","classCode":"TQBR","instrumentType":"share","lot":10,"currency":"rub"}}
                        """.formatted(ticker, ticker, name))));
    }

    private void stubLastPrice(String ticker, String units, long nano, Instant time) {
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo(GET_LAST_PRICES_PATH)).willReturn(WireMock.aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {"lastPrices":[{"ticker":"%s","instrumentUid":"uid-%s",
                        "price":{"units":"%s","nano":%d},"time":"%s"}]}
                        """.formatted(ticker, ticker, units, nano, time))));
    }

    private void stubAllSourcesWithServerError() {
        wireMock.stubFor(WireMock.post(WireMock.urlPathMatching("/tinkoff\\.public.*")).willReturn(WireMock.aResponse().withStatus(500)));
        wireMock.stubFor(WireMock.get(WireMock.urlPathMatching("/engines/.*")).willReturn(WireMock.aResponse().withStatus(500)));
        wireMock.stubFor(WireMock.get(WireMock.urlPathMatching("/securities/.*")).willReturn(WireMock.aResponse().withStatus(500)));
    }

}
