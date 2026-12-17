package com.mikhail.marketdata;

import com.mikhail.common.marketdata.InstrumentIdentity;
import com.mikhail.common.marketdata.Quote;
import com.mikhail.common.marketdata.QuoteObservation;
import com.mikhail.marketdata.repository.PriceQuoteRepository;
import com.mikhail.marketdata.resilience.ResilienceExecutor;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Интеграционные тесты market-data-service: настоящая PostgreSQL в Testcontainers
 * и WireMock вместо внешних API (T-Invest, MOEX ISS, smart-lab, RSS, вебхук).
 */
@ActiveProfiles("test")
@SpringBootTest(properties = {
        "e1.market.operations-key=synthetic-market-ops-fixture",
        "e1.telegram.market-events-key=synthetic-market-events-fixture"
})
@AutoConfigureMockMvc
@Testcontainers
class MarketDataServiceIntegrationTest {

    private static final String FIND_INSTRUMENT_PATH =
            "/tinkoff.public.invest.api.contract.v1.InstrumentsService/FindInstrument";
    private static final String GET_LAST_PRICES_PATH =
            "/tinkoff.public.invest.api.contract.v1.MarketDataService/GetLastPrices";
    private static final String GET_CANDLES_PATH =
            "/tinkoff.public.invest.api.contract.v1.MarketDataService/GetCandles";
    private static final String GET_DIVIDENDS_PATH =
            "/tinkoff.public.invest.api.contract.v1.InstrumentsService/GetDividends";

    @Container
    static PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    static WireMockServer wireMock;

    static {
        wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        wireMock.start();
    }

    @AfterAll
    static void stopWireMock() {
        wireMock.stop();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        String baseUrl = "http://localhost:" + wireMock.port() + "/";
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("t-invest.base-url", () -> baseUrl);
        registry.add("t-invest.token", () -> "test-token");
        registry.add("moex.base-url", () -> baseUrl);
        registry.add("market-data.cbr.base-url", () -> baseUrl);
        registry.add("market-data.smart-lab.base-url", () -> baseUrl);
        registry.add("market-data.news.feeds", () -> baseUrl + "rss.xml");
        registry.add("market-data.news.cache-ttl-seconds", () -> "0");
        registry.add("market-data.events.webhook-url", () -> baseUrl + "webhook");
        registry.add("market-data.tickers", () -> "SBER");
        registry.add("market-data.trading-hours.enforced", () -> "false");
        registry.add("market-data.resilience.retry.max-attempts", () -> "1");
        registry.add("market-data.resilience.retry.wait-duration-ms", () -> "10");
        registry.add("market-data.resilience.circuit-breaker.minimum-number-of-calls", () -> "2");
        registry.add("market-data.resilience.circuit-breaker.failure-rate-threshold-percent", () -> "50");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private PriceQuoteRepository priceQuoteRepository;

    @Autowired
    private ResilienceExecutor resilienceExecutor;

    @BeforeEach
    void resetState() {
        wireMock.resetAll();
        jdbcClient.sql("DELETE FROM market_data.price_quotes").update();
        jdbcClient.sql("DELETE FROM market_data.instrument_daily_candle").update();
        jdbcClient.sql("DELETE FROM market_data.instrument_history_coverage").update();
        resilienceExecutor.reset("t-invest");
        resilienceExecutor.reset("moex-iss");
        resilienceExecutor.reset("smart-lab");
        resilienceExecutor.reset("news-rss");
    }

    @Test
    void aggregateNewsRequiresMarketOperationsKey() throws Exception {
        stubInstrument("SBER");
        wireMock.stubFor(WireMock.get(WireMock.urlEqualTo("/rss.xml")).willReturn(WireMock.okXml(
                "<rss><channel><item><title>SBER synthetic news</title></item></channel></rss>")));
        mockMvc.perform(get("/api/news")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/news").param("tickers", ", ,")
                .header("X-Service-Key", "synthetic-event-fixture")).andExpect(status().isUnauthorized());
    }

    @Test
    void trackedUniverseAndAdministrativeWritesRequireMarketOperationsIdentity() throws Exception {
        mockMvc.perform(get("/api/tickers")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/quotes")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/quotes").param("tickers", ", ,")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/refresh").header("X-Service-Key", "synthetic-event-fixture"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/tickers").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(delete("/api/tickers/LKOH")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/tickers").header("X-Service-Key", "synthetic-market-ops-fixture"))
                .andExpect(status().isOk());
    }

    @Test
    void refresh_savesQuotesFromTInvest_andApiReturnsThem() throws Exception {
        stubInstrument("SBER");
        stubLastPrice("SBER", "300", 500_000_000L, Instant.now());

        mockMvc.perform(post("/api/refresh").header("X-Service-Key", "synthetic-market-ops-fixture"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.refreshed").isArray());

        mockMvc.perform(get("/api/quotes").param("tickers", "SBER"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].ticker").value("SBER"))
                .andExpect(jsonPath("$[0].price").value(300.50))
                .andExpect(jsonPath("$[0].currency").value("RUB"))
                .andExpect(jsonPath("$[0].source").value("t-invest"))
                .andExpect(jsonPath("$[0].cached").value(false));

        Integer saved = jdbcClient.sql("""
                SELECT count(*) FROM market_data.price_quotes
                WHERE ticker = 'SBER' AND source = 't-invest'
                """).query(Integer.class).single();
        assertThat(saved).isPositive();
    }

    @Test
    void history_returnsDailyCandlesFromTInvest() throws Exception {
        stubInstrument("SBER");
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo(GET_CANDLES_PATH)).willReturn(WireMock.aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {"priceCurrency":"rub","candles":[{"isComplete":true,"open":{"units":"296","nano":300000000},
                        "high":{"units":"297","nano":0},
                        "low":{"units":"295","nano":700000000},
                        "close":{"units":"296","nano":700000000},
                        "volume":1001739,
                        "time":"2026-11-01T00:00:00.000Z"},
                        {"isComplete":false,"time":"2026-11-02T00:00:00Z","open":{"units":"999"},
                         "high":{"units":"999"},"low":{"units":"999"},"close":{"units":"999"}}]}
                        """)));

        mockMvc.perform(get("/api/quotes/SBER/history")
                        .param("from", "2026-11-01")
                        .param("to", "2026-11-10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].date").value("2026-11-01"))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].currency").value("RUB"))
                .andExpect(jsonPath("$[0].valuationPrice").value(296.70))
                .andExpect(jsonPath("$[0].open").value(296.30))
                .andExpect(jsonPath("$[0].volume").value(1001739));
    }

    @Test
    void cbrUsesRequestedDayAndDoesNotUseMalformedOrDuplicateRates() throws Exception {
        wireMock.stubFor(WireMock.get(WireMock.urlPathEqualTo("/XML_daily.asp"))
                .withQueryParam("date_req", WireMock.equalTo("08/11/2026"))
                .willReturn(WireMock.okXml("""
                        <ValCurs Date="01.10.2026">
                          <Valute><CharCode>JPY</CharCode><Nominal>100</Nominal><Value>62,50</Value></Valute>
                          <Valute><CharCode>USD</CharCode><Nominal>1</Nominal><Value>80</Value></Valute>
                          <Valute><CharCode>USD</CharCode><Nominal>1</Nominal><Value>81</Value></Valute>
                        </ValCurs>""")));
        wireMock.stubFor(WireMock.get(WireMock.urlPathEqualTo("/XML_daily.asp"))
                .withQueryParam("date_req", WireMock.equalTo("06/11/2026"))
                .willReturn(WireMock.okXml("""
                        <ValCurs Date="not-a-date"><Valute><CharCode>JPY</CharCode>
                          <Nominal>100</Nominal><Value>62,50</Value></Valute></ValCurs>""")));
        mockMvc.perform(post("/internal/fx").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"dates":["2026-11-08","2026-11-06"],"currencies":["JPY","USD"]}
                                """))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].currency").value("JPY"))
                .andExpect(jsonPath("$[0].requestedDate").value("2026-11-08"))
                .andExpect(jsonPath("$[0].sourceDate").value("2026-10-01"))
                .andExpect(jsonPath("$[0].nominal").value(100))
                .andExpect(jsonPath("$[0].rubles").value(62.50));
        mockMvc.perform(post("/internal/fx").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"dates":["2026-11-08"],"currencies":["JPY"]}
                                """))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1));
        wireMock.verify(1, WireMock.getRequestedFor(WireMock.urlPathEqualTo("/XML_daily.asp"))
                .withQueryParam("date_req", WireMock.equalTo("08/11/2026")));
    }

    @Test void dailyRequestNotXmlDateEstablishesFxApplicabilityAcrossWeekend() throws Exception {
        for (String[] row : new String[][]{{"04/12/2020","03.12.2020","77"},{"05/12/2020","04.12.2020","78"},
                {"06/12/2020","04.12.2020","78"}}) {
            wireMock.stubFor(WireMock.get(WireMock.urlPathEqualTo("/XML_daily.asp")).withQueryParam("date_req",WireMock.equalTo(row[0]))
                    .willReturn(WireMock.okXml("<ValCurs Date='"+row[1]+"'><Valute><CharCode>USD</CharCode><Nominal>1</Nominal><Value>"
                            +row[2]+"</Value></Valute></ValCurs>")));
        }
        var response = mockMvc.perform(post("/internal/fx").contentType(MediaType.APPLICATION_JSON)
                .content("{\"dates\":[\"2020-12-04\",\"2020-12-05\",\"2020-12-06\",\"2020-12-07\"],\"currencies\":[\"USD\"]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(3)).andReturn().getResponse().getContentAsString();
        var byDay = new java.util.HashMap<String,Integer>();
        for (var rate : new tools.jackson.databind.ObjectMapper().readTree(response)) {
            assertThat(rate.path("applicability").asText()).isEqualTo("CBR_XML_DAILY_DATE_REQ");
            byDay.put(rate.path("requestedDate").asText(),rate.path("rubles").asInt());
        }
        assertThat(byDay).isEqualTo(java.util.Map.of("2020-12-04",77,"2020-12-05",78,"2020-12-06",78));
    }

    @Test
    void undatedLegacyBondObservationsCannotSupplyHistory() throws Exception {
        var identity = new InstrumentIdentity("uid-bond", "uid-bond", null, "RU0009029540", "TQCB", "bond");
        var day = java.time.LocalDate.of(2026, 11, 6);
        for (int i = 0; i < 2; i++) {
            var date = day.plusDays(i * 2L);
            var time = date.atTime(12, 0).atZone(java.time.ZoneId.of("Europe/Moscow")).toInstant();
            var parts = new com.mikhail.common.marketdata.BondPrice(new BigDecimal("95"),
                    new BigDecimal(i == 0 ? "1000" : "800"), new BigDecimal(i == 0 ? "10" : "1"), date);
            var quote = new Quote("SBER", parts.dirtyPrice(), "RUB", time, "t-invest", identity, parts);
            priceQuoteRepository.insertObservation(new QuoteObservation(quote, time.plusSeconds(5)), false);
        }
        stubCandidate("SBER", "uid-bond", "bond");
        stubCard("BondBy", "uid-bond", "bond", "rub", ",\"nominal\":{\"currency\":\"rub\",\"units\":\"777\"}");
        mockMvc.perform(get("/api/quotes/SBER/history").param("isin", "RU0009029540")
                        .param("from", "2026-11-06").param("to", "2026-11-08"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void archivedListingsAcrossSourcesRequireSameIssueBoardKindAndCurrency() {
        var now = Instant.now();
        var a = new InstrumentIdentity("uid", "uid", null, "RU0009029540", "TQBR", "share");
        var m = new InstrumentIdentity("SBER", null, null, "RU0009029540", "TQBR", "share");
        var first = new Quote("SBER", BigDecimal.TEN, "RUB", now.minusSeconds(30), "t-invest", a, null);
        var newer = new Quote("SBER", BigDecimal.ONE, "RUB", now.minusSeconds(10), "moex-iss", m, null);
        for (var quote : List.of(first,newer)) priceQuoteRepository.insertObservation(new QuoteObservation(quote, now), false);
        assertThat(priceQuoteRepository.findLatestObservation("SBER", now.minusSeconds(100), now, false, null, null))
                .as("equal ISIN and class without independently confirmed venue are not a cross-source alias").isEmpty();
        jdbcClient.sql("""
                INSERT INTO market_data.verified_listing_alias(tinvest_uid,moex_secid,venue,board,isin,kind,currency,evidence_ref)
                VALUES ('uid','SBER','MOEX','TQBR','RU0009029540','share','RUB','fixture:independent-route')
                """).update();
        for (Quote anchor : java.util.Arrays.asList(null, first)) {
            var latest = priceQuoteRepository.findLatestObservation("SBER", now.minusSeconds(100), now, false, null, anchor);
            assertThat(latest.map(x -> x.quote().source())).contains("moex-iss");
        }
        var other = new InstrumentIdentity("SBER", null, null, "RU0009029540", "TQTF", "share");
        priceQuoteRepository.insertObservation(new QuoteObservation(new Quote("SBER", BigDecimal.ONE, "RUB",
                now.minusSeconds(1), "moex-iss", other, null), now), false);
        assertThat(priceQuoteRepository.findLatestObservation("SBER", now.minusSeconds(100), now, false, null, null)).isEmpty();
    }

    @Test
    void externalApiDown_fallsBackToSavedQuotes_andCircuitBreakerOpens() throws Exception {
        seedQuote("uid-SBER", "TQBR", "RU0009029540", "250.10", Instant.now().minusSeconds(10));
        stubAllSourcesWithServerError();

        // первый и второй запрос: ретраи исчерпаны, circuit breaker t-invest открывается
        mockMvc.perform(get("/api/quotes").param("tickers", "SBER"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].price").value(250.10))
                .andExpect(jsonPath("$[0].cached").value(true));
        mockMvc.perform(get("/api/quotes").param("tickers", "SBER"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].cached").value(true));

        assertThat(resilienceExecutor.breakerState("t-invest")).contains(CircuitBreaker.State.OPEN);

        // третий запрос идёт мимо открытого breaker'а — ответ по-прежнему 200 с fallback
        mockMvc.perform(get("/api/quotes").param("tickers", "SBER"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].price").value(250.10))
                .andExpect(jsonPath("$[0].cached").value(true));
    }

    @Test
    void successfulReadSurvivesProviderOutageWithOriginalObservationTime() throws Exception {
        stubInstrument("SBER");
        var tradedAt = Instant.now().minusSeconds(10).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        stubLastPrice("SBER", "329", 0L, tradedAt);
        String capturedAt = tools.jackson.databind.json.JsonMapper.builder().build().readTree(
                mockMvc.perform(get("/api/quotes/SBER"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.price").value(329))
                        .andExpect(jsonPath("$.quotedAt").value(tradedAt.toString()))
                        .andReturn().getResponse().getContentAsString()).path("capturedAt").asText("");
        stubAllSourcesWithServerError();
        mockMvc.perform(get("/api/quotes/SBER"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.price").value(329))
                .andExpect(jsonPath("$.freshness").value("STALE"))
                .andExpect(jsonPath("$.cached").value(true))
                .andExpect(jsonPath("$.capturedAt").value(capturedAt))
                .andExpect(jsonPath("$.quotedAt").value(tradedAt.toString()));
        assertThat(Instant.parse(capturedAt)).isAfter(tradedAt);
    }

    @Test
    void successfulResponseWithOldMarketTimeIsNotFresh() throws Exception {
        stubInstrument("SBER");
        stubLastPrice("SBER", "323", 0L, Instant.now().minusSeconds(3600));
        mockMvc.perform(get("/api/quotes/SBER"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cached").value(false))
                .andExpect(jsonPath("$.freshness").value("STALE"));
    }

    @Test
    void expiredProviderQuoteDoesNotBecomeAvailable() throws Exception {
        stubInstrument("SBER");
        stubLastPrice("SBER", "324", 0L, Instant.now().minusSeconds(8 * 86400));
        mockMvc.perform(get("/api/quotes/SBER"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.freshness").value("UNAVAILABLE"));
    }

    @Test
    void missingProviderTimestampDoesNotUseLocalClockAsMarketTime() throws Exception {
        stubInstrument("SBER");
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo(GET_LAST_PRICES_PATH))
                .willReturn(WireMock.okJson("""
                        {"lastPrices":[{"instrumentUid":"uid-SBER","price":{"units":"324","nano":0}}]}
                        """)));
        wireMock.stubFor(WireMock.get(WireMock.urlPathMatching("/engines/.*"))
                .willReturn(WireMock.okJson("{}")));
        mockMvc.perform(get("/api/quotes/SBER")).andExpect(status().isNotFound());
    }

    @Test
    void moexUsesTheTradeTimeAndCurrencyOfItsOwnBoard() throws Exception {
        stubAllSourcesWithServerError();
        var marketTime = java.time.ZonedDateTime.now(java.time.ZoneId.of("Europe/Moscow"))
                .minusSeconds(10).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        wireMock.stubFor(WireMock.get(WireMock.urlPathEqualTo("/engines/stock/markets/shares/boards/TQBR/securities/SBER/trades.json"))
                .withQueryParam("reversed", WireMock.equalTo("1"))
                .willReturn(WireMock.okJson("""
                        {"trades":{"columns":["SECID","BOARDID","PRICE","TRADETIME","TRADEDATE"],
                        "data":[["SBER","TQBR",318.50,"%s","%s"]]}}
                        """.formatted(marketTime.toLocalTime(), marketTime.toLocalDate()))));
        wireMock.stubFor(WireMock.get(WireMock.urlPathEqualTo("/securities/SBER.json"))
                .willReturn(WireMock.okJson("""
                        {"description":{"columns":["name","value"],"data":[["SECID","SBER"],
                        ["TYPE","common_share"],["ISIN","RU0009029540"]]},
                        "boards":{"columns":["secid","boardid","engine","market","is_primary"],
                        "data":[["SBER","OTHER","stock","shares",0],["SBER","TQBR","stock","shares",1]]}}
                        """)));
        wireMock.stubFor(WireMock.get(WireMock.urlPathEqualTo("/engines/stock/markets/shares/boards/TQBR/securities/SBER.json"))
                .willReturn(WireMock.okJson("""
                        {"securities":{"columns":["SECID","BOARDID","CURRENCYID","LOTSIZE"],
                        "data":[["SBER","OTHER","USD",2],["SBER","TQBR","SUR",10]]}}
                        """)));
        mockMvc.perform(get("/api/quotes/SBER"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.price").value(318.50))
                .andExpect(jsonPath("$.currency").value("RUB"))
                .andExpect(jsonPath("$.source").value("moex-iss"))
                .andExpect(jsonPath("$.quotedAt").value(marketTime.toInstant().toString()));
    }

    @Test
    void exactMoexRouteUsesNonPrimaryBoard() throws Exception {
        stubMoexBoard("OTHER", 10);
        mockMvc.perform(get("/api/quotes/SBER").param("isin","RU0009029540").param("source","moex-iss")
                .param("externalId","SBER").param("tradingClass","OTHER").param("kind","share")
                .param("venue","MOEX").param("currency","RUB")).andExpect(status().isOk())
                .andExpect(jsonPath("$.price").value(123.45)).andExpect(jsonPath("$.instrument.tradingClass").value("OTHER"));
    }

    @Test
    void liveFallbackDoesNotReplaceAnotherSourcesListingWithoutProof() throws Exception {
        stubCandidate("SBER", "uid-SBER", "share");
        stubCard("GetInstrumentBy", "uid-SBER", "share", "rub", "");
        stubLastPrice("SBER", "98", 0, Instant.now().minusSeconds(1500));
        stubMoexBoard("TQBR", 10);
        mockMvc.perform(get("/api/quotes/SBER")).andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("t-invest")).andExpect(jsonPath("$.price").value(98));
    }

    private void stubMoexBoard(String board, long ageSeconds) {
        var time = java.time.ZonedDateTime.now(java.time.ZoneId.of("Europe/Moscow")).minusSeconds(ageSeconds)
                .truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        wireMock.stubFor(WireMock.get(WireMock.urlPathEqualTo("/securities/SBER.json")).willReturn(WireMock.okJson("""
                {"description":{"columns":["name","value"],"data":[["SECID","SBER"],["TYPE","common_share"],["ISIN","RU0009029540"]]},
                 "boards":{"columns":["secid","boardid","engine","market","is_primary"],
                           "data":[["SBER","OTHER","stock","shares",0],["SBER","TQBR","stock","shares",1]]}}
                """)));
        String path = "/engines/stock/markets/shares/boards/" + board + "/securities/SBER";
        wireMock.stubFor(WireMock.get(WireMock.urlPathEqualTo(path+".json")).willReturn(WireMock.okJson("""
                {"securities":{"columns":["SECID","BOARDID","CURRENCYID","LOTSIZE"],"data":[["SBER","%s","RUB",1]]}}
                """.formatted(board))));
        wireMock.stubFor(WireMock.get(WireMock.urlPathEqualTo(path+"/trades.json")).willReturn(WireMock.okJson("""
                {"trades":{"columns":["SECID","BOARDID","PRICE","TRADETIME","TRADEDATE"],"data":[["SBER","%s",123.45,"%s","%s"]]}}
                """.formatted(board, time.toLocalTime(), time.toLocalDate()))));
    }

    @Test
    void similarTickerIsNotAValidInstrument() throws Exception {
        stubCandidate("SBERP", "uid-SBERP", "share");
        stubLastPrice("SBERP", "210", 0, Instant.now().minusSeconds(10));
        mockMvc.perform(get("/api/quotes/SBER")).andExpect(status().isNotFound());
        wireMock.verify(0, postRequestedFor(WireMock.urlEqualTo(GET_LAST_PRICES_PATH)));
    }

    @Test
    void ambiguousTickerDoesNotSelectFirstTradingClass() throws Exception {
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo(FIND_INSTRUMENT_PATH)).willReturn(WireMock.okJson("""
                {"instruments":[{"uid":"uid-SBER","ticker":"SBER","classCode":"TQBR","instrumentType":"share","isin":"RU0009029540"},
                                {"uid":"other-SBER","ticker":"SBER","classCode":"SMAL","instrumentType":"share","isin":"RU0009029540"}]}
                """)));
        stubLastPrice("SBER", "210", 0, Instant.now().minusSeconds(10));
        mockMvc.perform(get("/api/quotes/SBER")).andExpect(status().isNotFound());
        wireMock.verify(0, postRequestedFor(WireMock.urlEqualTo(GET_LAST_PRICES_PATH)));
        stubCard("GetInstrumentBy", "uid-SBER", "share", "rub", "");
        mockMvc.perform(get("/api/quotes/SBER").param("isin","RU0009029540").param("source","t-invest")
                .param("externalId","uid-SBER").param("tradingClass","TQBR").param("kind","share")
                .param("venue","MOEX").param("currency","RUB")).andExpect(status().isOk())
                .andExpect(jsonPath("$.instrument.instrumentUid").value("uid-SBER"));
    }

    @Test
    void resolvedUidSuppliesCurrencyAndTheQuoteMustMatchIt() throws Exception {
        stubCandidate("SBER", "uid-SBER", "share");
        stubCard("GetInstrumentBy", "uid-SBER", "share", "usd", "");
        stubLastPrice("SBER", "98", 0, Instant.now().minusSeconds(10));
        mockMvc.perform(get("/api/quotes/SBER")).andExpect(status().isOk())
                .andExpect(jsonPath("$.currency").value("USD"))
                .andExpect(jsonPath("$.instrument.instrumentUid").value("uid-SBER"))
                .andExpect(jsonPath("$.instrument.figi").value("BBG000FIXTURE"))
                .andExpect(jsonPath("$.instrument.tradingClass").value("TQBR"));
        wireMock.verify(1, postRequestedFor(WireMock.urlEqualTo(INSTRUMENT_PREFIX + "GetInstrumentBy"))
                .withRequestBody(WireMock.matchingJsonPath("$.id", WireMock.equalTo("uid-SBER"))));
    }

    @Test
    void undatedBondCardCannotProveMoneyEvenWhenReadOnTradeDay() throws Exception {
        stubCandidate("SBER", "uid-SBER", "bond");
        stubCard("BondBy", "uid-SBER", "bond", "rub", """
                ,"nominal":{"currency":"rub","units":"1000","nano":0},
                 "aciValue":{"currency":"rub","units":"17","nano":250000000}
                """);
        stubLastPrice("SBER", "95", 500_000_000, Instant.now().minusSeconds(10));
        mockMvc.perform(get("/api/quotes/SBER")).andExpect(status().isNotFound());
        assertThat(jdbcClient.sql("SELECT count(*) FROM market_data.price_quotes").query(Long.class).single()).isZero();
    }

    @Test
    void missingBondAccruedInterestIsNotZero() throws Exception {
        stubCandidate("SBER", "uid-SBER", "bond");
        stubCard("BondBy", "uid-SBER", "bond", "rub", """
                ,"nominal":{"currency":"rub","units":"1000","nano":0}
                """);
        stubLastPrice("SBER", "95", 0, Instant.now().minusSeconds(10));
        mockMvc.perform(get("/api/quotes/SBER")).andExpect(status().isNotFound());
    }

    private static final String INSTRUMENT_PREFIX =
            "/tinkoff.public.invest.api.contract.v1.InstrumentsService/";

    private void stubCandidate(String ticker, String uid, String kind) {
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo(FIND_INSTRUMENT_PATH)).willReturn(WireMock.okJson("""
                {"instruments":[{"uid":"%s","ticker":"%s","classCode":"TQBR","instrumentType":"%s"}]}
                """.formatted(uid, ticker, kind))));
    }

    private void stubCard(String method, String uid, String kind, String currency, String extra) {
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo(INSTRUMENT_PREFIX + method)).willReturn(WireMock.okJson("""
                {"instrument":{"uid":"%s","ticker":"SBER","classCode":"TQBR","instrumentType":"%s",
                "name":"Fixture","lot":10,"currency":"%s","isin":"RU0009029540","figi":"BBG000FIXTURE" %s}}
                """.formatted(uid, kind, currency, extra))));
    }

    @Test
    void archivedSiblingListingDoesNotOverrideResolvedQuoteOrUnqualifiedOutage() throws Exception {
        seedQuote("old-uid", "SECOND", "US0000000001", "999", Instant.now().minusSeconds(5));
        stubInstrument("SBER");
        stubLastPrice("SBER", "321", 0, Instant.now().minusSeconds(60));
        mockMvc.perform(get("/api/quotes/SBER")).andExpect(status().isOk())
                .andExpect(jsonPath("$.price").value(321));
        stubAllSourcesWithServerError();
        mockMvc.perform(get("/api/quotes/SBER")).andExpect(status().isNotFound());
        mockMvc.perform(get("/api/quotes/SBER").param("isin", "RU0009029540")).andExpect(status().isOk())
                .andExpect(jsonPath("$.price").value(321)).andExpect(jsonPath("$.freshness").value("STALE"));
    }

    @Test
    void unrelatedLastPriceIsNotReturnedForResolvedUid() throws Exception {
        stubInstrument("SBER");
        stubLastPrice("SBERP", "321", 0, Instant.now().minusSeconds(10));
        mockMvc.perform(get("/api/quotes/SBER")).andExpect(status().isNotFound());
    }

    @Test
    void oldArchiveWithoutListingIdentityIsNotAValidValuation() throws Exception {
        jdbcClient.sql("""
                INSERT INTO market_data.price_quotes (ticker, price, currency, quoted_at, source, market_time_verified)
                VALUES ('SBER', 500, 'RUB', now() - interval '1 minute', 't-invest', true)
                """).update();
        stubAllSourcesWithServerError();
        mockMvc.perform(get("/api/quotes/SBER")).andExpect(status().isNotFound());
    }

    @Test
    void currentBondCardIsNotAppliedToYesterdayTrade() throws Exception {
        stubCandidate("SBER", "uid-SBER", "bond");
        stubCard("BondBy", "uid-SBER", "bond", "rub", """
                ,"nominal":{"currency":"rub","units":"800"},"aciValue":{"currency":"rub"}
                """);
        stubLastPrice("SBER", "95", 0, Instant.now().minusSeconds(86_400));
        mockMvc.perform(get("/api/quotes/SBER")).andExpect(status().isNotFound());
    }

    @Test
    void unknownTicker_returns404() throws Exception {
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo(FIND_INSTRUMENT_PATH)).willReturn(WireMock.aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"instruments\":[]}")));
        wireMock.stubFor(WireMock.get(WireMock.urlPathMatching("/engines/.*")).willReturn(WireMock.aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"marketdata\":{\"columns\":[],\"data\":[]}}")));
        wireMock.stubFor(WireMock.get(WireMock.urlPathMatching("/securities/.*")).willReturn(WireMock.aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"description\":{\"columns\":[\"name\",\"value\"],\"data\":[]}}")));

        mockMvc.perform(get("/api/quotes/ZZZZZ"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").isNotEmpty());
    }

    @Test
    void dividends_servedFromTInvest() throws Exception {
        stubInstrument("SBER");
        String paymentDate = LocalDate.now(ZoneOffset.UTC).plusDays(25).atStartOfDay(ZoneOffset.UTC).toInstant().toString();
        String lastBuyDate = LocalDate.now(ZoneOffset.UTC).plusDays(20).atStartOfDay(ZoneOffset.UTC).toInstant().toString();
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo(GET_DIVIDENDS_PATH)).willReturn(WireMock.aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {"dividends":[{"declaredDate":"2026-11-01T00:00:00.000Z",
                        "lastBuyDate":"%s","recordDate":"%s","paymentDate":"%s",
                        "dividendNet":{"units":"33","nano":0,"currency":"RUB"},
                        "regularity":"Annual","dividendType":"Regular Cash"}]}
                        """.formatted(lastBuyDate, lastBuyDate, paymentDate))));

        mockMvc.perform(get("/api/dividends/SBER"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ticker").value("SBER"))
                .andExpect(jsonPath("$.source").value("t-invest"))
                .andExpect(jsonPath("$.upcoming.length()").value(1))
                .andExpect(jsonPath("$.upcoming[0].amountPerShare").value(33))
                .andExpect(jsonPath("$.upcoming[0].status").value("UPCOMING"))
                .andExpect(jsonPath("$.upcoming[0].recordDate").value(lastBuyDate.substring(0, 10)))
                .andExpect(jsonPath("$.upcoming[0].cutoff").doesNotExist())
                .andExpect(jsonPath("$.cutoffTimeAvailable").value(false))
                .andExpect(jsonPath("$.cutoffCeilingReason").value("source_lacks_intraday_cutoff"));
    }

    @Test
    void dividends_fallBackToSmartLab_whenTInvestFails() throws Exception {
        stubInstrument("SBER");
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo(GET_DIVIDENDS_PATH)).willReturn(WireMock.aResponse().withStatus(500)));
        stubSmartLabPages();

        mockMvc.perform(get("/api/dividends/SBER"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("smart-lab"))
                .andExpect(jsonPath("$.cutoffTimeAvailable").value(false))
                .andExpect(jsonPath("$.cutoffCeilingReason").value("source_lacks_intraday_cutoff"))
                .andExpect(jsonPath("$.upcoming.length()").value(1))
                .andExpect(jsonPath("$.upcoming[0].amountPerShare").value(33))
                .andExpect(jsonPath("$.upcoming[0].paymentDate").value(
                        LocalDate.now().plusDays(40).toString()))
                .andExpect(jsonPath("$.past.length()").value(1))
                .andExpect(jsonPath("$.past[0].amountPerShare").value(37.64))
                .andExpect(jsonPath("$.past[0].status").value("PAST"));
    }

    @Test
    void news_aggregatedFromRss_filteredByTicker() throws Exception {
        stubInstrument("SBER");
        wireMock.stubFor(WireMock.get(WireMock.urlEqualTo("/rss.xml")).willReturn(WireMock.aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/rss+xml")
                .withBody("""
                        <?xml version="1.0" encoding="UTF-8"?>
                        <rss version="2.0"><channel><title>Тестовая лента</title>
                        <item>
                          <title>SBER: Сбербанк поднял дивидендную доходность</title>
                          <link>https://example.com/news/1</link>
                          <pubDate>Mon, 10 Nov 2026 12:00:00 +0300</pubDate>
                          <description>Акции Сбербанка выросли на 2%</description>
                        </item>
                        <item>
                          <title>Нефтяные фьючерсы подешевели</title>
                          <link>https://example.com/news/2</link>
                          <pubDate>Tue, 11 Nov 2026 09:00:00 +0300</pubDate>
                          <description>Brent опустился ниже $90</description>
                        </item>
                        </channel></rss>
                        """)));

        mockMvc.perform(get("/api/news").param("tickers", "SBER"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].tickers[0]").value("SBER"))
                .andExpect(jsonPath("$[0].title").value(
                        "SBER: Сбербанк поднял дивидендную доходность"))
                .andExpect(jsonPath("$[0].feed").value(wireMock.baseUrl() + "/rss.xml"));
    }

    @Test
    void priceChange_publishedToWebhook() throws Exception {
        seedQuote("uid-SBER", "TQBR", "RU0009029540", "100.00", Instant.now().minusSeconds(60));
        stubInstrument("SBER");
        stubLastPrice("SBER", "200", 0L, Instant.now());

        mockMvc.perform(post("/api/refresh").header("X-Service-Key", "synthetic-market-ops-fixture"))
                .andExpect(status().isAccepted());

        await().atMost(java.time.Duration.ofSeconds(5)).until(() ->
                wireMock.findAll(postRequestedFor(WireMock.urlEqualTo("/webhook"))
                        .withHeader("X-Service-Key", WireMock.equalTo("synthetic-market-events-fixture"))).size() >= 1);

        String body = wireMock.findAll(postRequestedFor(WireMock.urlEqualTo("/webhook"))
                        .withHeader("X-Service-Key", WireMock.equalTo("synthetic-market-events-fixture"))).get(0)
                .getBodyAsString();
        assertThat(body).contains("PRICE_CHANGED").contains("\"ticker\":\"SBER\"");
    }

    @Test
    void trackedTickers_canBeAddedAndRemoved() throws Exception {
        mockMvc.perform(post("/api/tickers").header("X-Service-Key", "synthetic-market-ops-fixture")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tickers\":[\"LKOH\"]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$").value(org.hamcrest.Matchers.hasItem("LKOH")));

        mockMvc.perform(delete("/api/tickers/LKOH").header("X-Service-Key", "synthetic-market-ops-fixture"))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/tickers").header("X-Service-Key", "synthetic-market-ops-fixture"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").value(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.hasItem("LKOH"))));

        mockMvc.perform(get("/api/tickers").header("X-Service-Key", "synthetic-market-events-fixture"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/tickers")
                        .header("X-Service-Key", "synthetic-market-ops-fixture")
                        .header("Authorization", "Bearer unused-fixture-value"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/tickers")
                        .header("X-Service-Key", "synthetic-market-ops-fixture")
                        .header("X-Service-Key", "synthetic-market-ops-fixture"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void news_matchedByInstrumentNameWords_inGenitiveCase() throws Exception {
        // краткое имя MOEX — «Магнит ао», в новости встречаются только «Магнита»
        stubInstrument("MGNT", "Магнит ао");
        wireMock.stubFor(WireMock.get(WireMock.urlEqualTo("/rss.xml")).willReturn(WireMock.aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/rss+xml")
                .withBody("""
                        <?xml version="1.0" encoding="UTF-8"?>
                        <rss version="2.0"><channel><title>Тестовая лента</title>
                        <item>
                          <title>Акции Магнита подорожали после отчёта</title>
                          <link>https://example.com/news/10</link>
                          <pubDate>Mon, 10 Nov 2026 10:00:00 +0300</pubDate>
                        </item>
                        <item>
                          <title>Нефть подешевела на бирже</title>
                          <link>https://example.com/news/11</link>
                          <pubDate>Mon, 10 Nov 2026 11:00:00 +0300</pubDate>
                        </item>
                        </channel></rss>
                        """)));

        mockMvc.perform(get("/api/news").param("tickers", "MGNT"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].tickers[0]").value("MGNT"))
                .andExpect(jsonPath("$[0].title").value("Акции Магнита подорожали после отчёта"));
    }

    @Test
    void instrumentEndpoint_returnsShareAndBondMetadataAndValidatesIsin() throws Exception {
        stubInstrument("SBER7", "Сбербанк");
        mockMvc.perform(get("/api/instruments/SBER7").param("isin", "RU0009029540"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ticker").value("SBER7"))
                .andExpect(jsonPath("$.isin").value("RU0009029540"))
                .andExpect(jsonPath("$.currency").value("RUB"))
                .andExpect(jsonPath("$.lotSize").value(10))
                .andExpect(jsonPath("$.source").value("t-invest"))
                .andExpect(jsonPath("$.identity.kind").value("share"))
                .andExpect(jsonPath("$.identity.tradingClass").value("TQBR"));

        mockMvc.perform(get("/api/instruments/SBER7").param("isin", "RU0009029541"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/instruments/SBER7").param("isin", "bad-isin"))
                .andExpect(status().isBadRequest());

        wireMock.resetAll();
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo(FIND_INSTRUMENT_PATH))
                .willReturn(WireMock.okJson("{\"instruments\":[]}")));
        wireMock.stubFor(WireMock.get(WireMock.urlPathEqualTo("/securities/SU26238RMFS4.json"))
                .willReturn(WireMock.okJson("""
                        {
                          "description": {
                            "columns": ["name", "value"],
                            "data": [
                              ["SECID", "SU26238RMFS4"],
                              ["ISIN", "RU000A1038V6"],
                              ["SHORTNAME", "ОФЗ 26238"],
                              ["TYPE", "ofz_bond"]
                            ]
                          },
                          "boards": {
                            "columns": ["secid", "boardid", "engine", "market", "is_primary"],
                            "data": [
                              ["SU26238RMFS4", "TQOB", "stock", "bonds", "1"]
                            ]
                          }
                        }
                        """)));
        wireMock.stubFor(WireMock.get(WireMock.urlPathEqualTo(
                        "/engines/stock/markets/bonds/boards/TQOB/securities/SU26238RMFS4.json"))
                .willReturn(WireMock.okJson("""
                        {
                          "securities": {
                            "columns": ["SECID", "BOARDID", "CURRENCYID", "LOTSIZE", "FACEUNIT", "FACEVALUE"],
                            "data": [
                              ["SU26238RMFS4", "TQOB", "SUR", 1, "SUR", 1000]
                            ]
                          }
                        }
                        """)));

        mockMvc.perform(get("/api/instruments/SU26238RMFS4").param("isin", "RU000A1038V6"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ticker").value("SU26238RMFS4"))
                .andExpect(jsonPath("$.isin").value("RU000A1038V6"))
                .andExpect(jsonPath("$.currency").value("RUB"))
                .andExpect(jsonPath("$.lotSize").value(1))
                .andExpect(jsonPath("$.source").value("moex-iss"))
                .andExpect(jsonPath("$.identity.kind").value("bond"))
                .andExpect(jsonPath("$.identity.tradingClass").value("TQOB"));
    }

    @Test
    void instrumentEndpoint_rejectsAmbiguityAndSurfacesSourceOutageAs503() throws Exception {
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo(FIND_INSTRUMENT_PATH)).willReturn(WireMock.okJson("""
                {"instruments":[{"uid":"uid-A","ticker":"AMB7","classCode":"TQBR","instrumentType":"share","isin":"RU0009029540"},
                                {"uid":"uid-B","ticker":"AMB7","classCode":"SMAL","instrumentType":"share","isin":"RU0009029540"}]}
                """)));
        mockMvc.perform(get("/api/instruments/AMB7")).andExpect(status().isNotFound());

        stubAllSourcesWithServerError();
        mockMvc.perform(get("/api/instruments/DOWN7")).andExpect(status().isServiceUnavailable());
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

    private void seedQuote(String uid, String tradingClass, String isin, String price, Instant time) {
        var identity = new InstrumentIdentity(uid, uid, null, isin, tradingClass, "share");
        var quote = new Quote("SBER", new BigDecimal(price), "RUB", time, "t-invest", identity, null);
        priceQuoteRepository.insertObservation(new QuoteObservation(quote, Instant.now()), true);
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

    private void stubSmartLabPages() {
        // smart-lab отдаёт даты в формате dd.MM.yyyy
        DateTimeFormatter smartLabDate = DateTimeFormatter.ofPattern("dd.MM.yyyy");
        String upcomingPayment = LocalDate.now().plusDays(40).format(smartLabDate);
        String upcomingEx = LocalDate.now().plusDays(35).format(smartLabDate);
        String upcomingRecord = LocalDate.now().plusDays(37).format(smartLabDate);
        wireMock.stubFor(WireMock.get(WireMock.urlEqualTo("/dividends/")).willReturn(WireMock.aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "text/html")
                .withBody("""
                        <html><body>
                        <table class="simple-little-table financials dividends sort-table">
                        <tr><th>Название</th><th>Тикер</th><th>Период</th><th>Дивиденд</th>
                        <th>Доходность</th><th>СД</th><th>Купить До</th>
                        <th>Реестр</th><th>Выплата</th><th>Цена</th></tr>
                        <tr class="dividend_approved">
                        <td><a href="/q/SBER/dividend/">Сбербанк</a></td>
                        <td>SBER</td><td>2026 год</td><td><strong>33</strong></td>
                        <td><strong>10%%</strong></td><td></td>
                        <td>%s</td><td>%s</td><td>%s</td><td>300,5</td>
                        </tr>
                        </table>
                        </body></html>
                        """.formatted(upcomingEx, upcomingRecord, upcomingPayment))));
        wireMock.stubFor(WireMock.get(WireMock.urlEqualTo("/q/SBER/dividend/")).willReturn(WireMock.aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "text/html")
                .withBody("""
                        <html><body>
                        <table class="simple-little-table financials dividends sort-table">
                        <tr><th>Тикер</th><th>дата T-1</th><th>дата отсечки</th>
                        <th>Период</th><th>дивиденд</th><th>Цена акции</th></tr>
                        <tr><td>SBER</td><td>17.07.2026</td><td>20.07.2026</td>
                        <td>2025 год</td><td><strong>37,64</strong>&#8381;</td><td>277,43</td></tr>
                        <tr><td>SBERP</td><td>17.07.2026</td><td>20.07.2026</td>
                        <td>2025 год</td><td><strong>37,64</strong>&#8381;</td><td>279,81</td></tr>
                        </table>
                        </body></html>
                        """)));
    }
}
