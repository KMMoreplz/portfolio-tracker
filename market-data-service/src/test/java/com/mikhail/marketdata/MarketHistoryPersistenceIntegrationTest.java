package com.mikhail.marketdata;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.AfterAll;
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

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ActiveProfiles("test")
@SpringBootTest(properties = {
        "spring.flyway.locations=classpath:db/migration,classpath:db/roles",
        "e1.market.operations-key=synthetic-market-ops-fixture",
        "e1.telegram.market-events-key=synthetic-market-events-fixture"
})
@AutoConfigureMockMvc
@Testcontainers
class MarketHistoryPersistenceIntegrationTest {

    @Container
    static PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withInitScript("portfolio-cutover-roles.sql");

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
        registry.add("market-data.events.webhook-url", () -> baseUrl + "webhook");
        registry.add("market-data.tickers", () -> "SBER");
        registry.add("market-data.trading-hours.enforced", () -> "false");
    }

    @Autowired MockMvc mockMvc;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate transactions;

    @BeforeEach
    void reset() {
        wireMock.resetAll();
        jdbc.sql("DELETE FROM market_data.instrument_daily_candle").update();
        jdbc.sql("DELETE FROM market_data.instrument_history_coverage").update();
    }

    @Test
    void persistsShareCandlesAndFetchesOnlyMissingDeltaUnlessForced() throws Exception {
        stubTInvestShare("SBER", "RU0009029540", "uid-SBER");
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo("/tinkoff.public.invest.api.contract.v1.MarketDataService/GetCandles"))
                .withRequestBody(WireMock.containing("\"from\":\"2026-11-01"))
                .willReturn(WireMock.okJson("""
                        {"priceCurrency":"rub","candles":[
                          {"isComplete":true,"open":{"units":"290"},"high":{"units":"292"},"low":{"units":"289"},"close":{"units":"291"},"volume":100,"time":"2026-11-01T00:00:00Z"},
                          {"isComplete":true,"open":{"units":"291"},"high":{"units":"294"},"low":{"units":"290"},"close":{"units":"293"},"volume":120,"time":"2026-11-02T00:00:00Z"},
                          {"isComplete":true,"open":{"units":"293"},"high":{"units":"295"},"low":{"units":"292"},"close":{"units":"294"},"volume":130,"time":"2026-11-03T00:00:00Z"}
                        ]}""")));
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo("/tinkoff.public.invest.api.contract.v1.MarketDataService/GetCandles"))
                .withRequestBody(WireMock.containing("\"from\":\"2026-11-04"))
                .willReturn(WireMock.okJson("""
                        {"priceCurrency":"rub","candles":[
                          {"isComplete":true,"open":{"units":"294"},"high":{"units":"296"},"low":{"units":"293"},"close":{"units":"295"},"volume":140,"time":"2026-11-05T00:00:00Z"}
                        ]}""")));

        mockMvc.perform(get("/api/quotes/SBER/history").param("isin", "RU0009029540")
                        .param("from", "2026-11-01").param("to", "2026-11-03"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[2].close").value(294));
        wireMock.verify(1, WireMock.postRequestedFor(WireMock.urlEqualTo("/tinkoff.public.invest.api.contract.v1.MarketDataService/GetCandles")));

        // Repeat request uses PostgreSQL without external provider call.
        mockMvc.perform(get("/api/quotes/SBER/history").param("isin", "RU0009029540")
                        .param("from", "2026-11-01").param("to", "2026-11-03"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3));
        wireMock.verify(1, WireMock.postRequestedFor(WireMock.urlEqualTo("/tinkoff.public.invest.api.contract.v1.MarketDataService/GetCandles")));

        // Extending range requests ONLY the missing delta [2026-11-04 .. 2026-11-06].
        mockMvc.perform(get("/api/quotes/SBER/history").param("isin", "RU0009029540")
                        .param("from", "2026-11-01").param("to", "2026-11-06"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(4))
                .andExpect(jsonPath("$[3].date").value("2026-11-05"))
                .andExpect(jsonPath("$[3].close").value(295));
        wireMock.verify(2, WireMock.postRequestedFor(WireMock.urlEqualTo("/tinkoff.public.invest.api.contract.v1.MarketDataService/GetCandles")));

        // Force refresh bypasses DB cache and re-fetches full range.
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo("/tinkoff.public.invest.api.contract.v1.MarketDataService/GetCandles"))
                .willReturn(WireMock.okJson("""
                        {"priceCurrency":"rub","candles":[
                          {"isComplete":true,"open":{"units":"290"},"high":{"units":"292"},"low":{"units":"289"},"close":{"units":"299"},"volume":100,"time":"2026-11-01T00:00:00Z"},
                          {"isComplete":true,"open":{"units":"294"},"high":{"units":"296"},"low":{"units":"293"},"close":{"units":"301"},"volume":140,"time":"2026-11-05T00:00:00Z"}
                        ]}""")));
        mockMvc.perform(get("/api/quotes/SBER/history").param("isin", "RU0009029540")
                        .param("from", "2026-11-01").param("to", "2026-11-06").param("forceRefresh", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].close").value(299))
                .andExpect(jsonPath("$[1].close").value(301));
    }

    @Test
    void moexBondHistoryEvaluatesByNominalPercentAndAciAndPersistsInPostgres() throws Exception {
        wireMock.stubFor(WireMock.post(WireMock.urlPathMatching("/tinkoff\\.public\\.invest\\.api.*"))
                .willReturn(WireMock.notFound()));
        wireMock.stubFor(WireMock.get(WireMock.urlPathEqualTo("/securities/SU26238RMFS4.json"))
                .willReturn(WireMock.okJson("""
                        {"description":{"columns":["name","value"],"data":[
                          ["SECID","SU26238RMFS4"],["SHORTNAME","ОФЗ 26238"],["TYPE","ofz_bond"],["ISIN","RU000A1038V6"]
                        ]},
                         "boards":{"columns":["secid","boardid","engine","market","is_primary"],
                           "data":[["SU26238RMFS4","TQOB","stock","bonds",1]]}}
                        """)));
        wireMock.stubFor(WireMock.get(WireMock.urlPathEqualTo("/engines/stock/markets/bonds/boards/TQOB/securities/SU26238RMFS4.json"))
                .willReturn(WireMock.okJson("""
                        {"securities":{"columns":["SECID","BOARDID","CURRENCYID","LOTSIZE","FACEVALUE","FACEUNIT"],
                          "data":[["SU26238RMFS4","TQOB","SUR",1,1000,"SUR"]]}}
                        """)));
        wireMock.stubFor(WireMock.get(WireMock.urlPathEqualTo("/history/engines/stock/markets/bonds/boards/TQOB/securities/SU26238RMFS4.json"))
                .willReturn(WireMock.okJson("""
                        {"history":{"columns":["SECID","BOARDID","TRADEDATE","CLOSE","FACEVALUE","FACEUNIT","CURRENCYID","ACCINT","VOLUME"],
                          "data":[
                            ["SU26238RMFS4","TQOB","2026-11-02",55.5,1000,"SUR","SUR",12.34,5000],
                            ["SU26238RMFS4","TQOB","2026-11-03",56.0,1000,"SUR","SUR",12.53,6000]
                          ]},
                         "history.cursor":{"columns":["INDEX","TOTAL","PAGESIZE"],"data":[[0,2,100]]}}
                        """)));

        mockMvc.perform(get("/api/quotes/SU26238RMFS4/history").param("isin", "RU000A1038V6")
                        .param("from", "2026-11-02").param("to", "2026-11-03"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].date").value("2026-11-02"))
                .andExpect(jsonPath("$[0].close").doesNotExist())
                .andExpect(jsonPath("$[0].currency").value("RUB"))
                .andExpect(jsonPath("$[0].source").value("moex-iss"))
                .andExpect(jsonPath("$[0].instrument.kind").value("bond"))
                .andExpect(jsonPath("$[0].bondPrice.cleanPercent").value(55.5))
                .andExpect(jsonPath("$[0].bondPrice.nominal").value(1000))
                .andExpect(jsonPath("$[0].bondPrice.accruedInterest").value(12.34))
                .andExpect(jsonPath("$[0].valuationPrice").value(567.34))
                .andExpect(jsonPath("$[1].valuationPrice").value(572.53));
        wireMock.verify(1, WireMock.getRequestedFor(WireMock.urlPathEqualTo("/history/engines/stock/markets/bonds/boards/TQOB/securities/SU26238RMFS4.json")));

        // Second request served directly from PostgreSQL without hitting ISS.
        mockMvc.perform(get("/api/quotes/SU26238RMFS4/history").param("isin", "RU000A1038V6")
                        .param("from", "2026-11-02").param("to", "2026-11-03"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].valuationPrice").value(567.34));
        wireMock.verify(1, WireMock.getRequestedFor(WireMock.urlPathEqualTo("/history/engines/stock/markets/bonds/boards/TQOB/securities/SU26238RMFS4.json")));
    }

    @Test
    void marketRuntimeHasPrivilegesOnInstrumentDailyHistory() {
        transactions.executeWithoutResult(status -> {
            jdbc.sql("SET LOCAL ROLE market_runtime").update();
            assertThat(jdbc.sql("""
                    SELECT has_table_privilege('market_runtime', 'market_data.instrument_daily_candle', 'SELECT,INSERT,UPDATE,DELETE')
                       AND has_table_privilege('market_runtime', 'market_data.instrument_history_coverage', 'SELECT,INSERT,UPDATE,DELETE')
                    """).query(Boolean.class).single()).isTrue();
        });
    }

    private static void stubTInvestShare(String ticker, String isin, String uid) {
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo("/tinkoff.public.invest.api.contract.v1.InstrumentsService/FindInstrument"))
                .willReturn(WireMock.okJson("""
                        {"instruments":[{"ticker":"%s","isin":"%s","uid":"%s","classCode":"TQBR","instrumentType":"share","figi":"BBG1"}]}
                        """.formatted(ticker, isin, uid))));
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo("/tinkoff.public.invest.api.contract.v1.InstrumentsService/GetInstrumentBy"))
                .willReturn(WireMock.okJson("""
                        {"instrument":{"uid":"%s","ticker":"%s","isin":"%s","classCode":"TQBR","instrumentType":"share","figi":"BBG1","currency":"rub","lot":10,"name":"%s"}}
                        """.formatted(uid, ticker, isin, ticker))));
    }
}
