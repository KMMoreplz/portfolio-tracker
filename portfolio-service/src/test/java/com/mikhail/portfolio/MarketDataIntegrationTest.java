package com.mikhail.portfolio;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Дивидендный календарь и история стоимости: portfolio-service ходит в market-data-service
 * за будущими выплатами и дневными закрытиями. Вместо внешнего сервиса — локальный стаб
 * на JDK HttpServer, которым управляют тесты (штатный режим и режим «источник лёг»).
 */
@ActiveProfiles("test")
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class MarketDataIntegrationTest {

    private static final LocalDate TODAY = LocalDate.now(java.time.ZoneId.of("Europe/Moscow"));

    /** Стаб market-data-service: дивиденды и свечи по SBER, для остального — 404. */
    private static final HttpServer STAB;

    /** true — стаб отвечает 500, имитируя упавший market-data-service. */
    private static volatile boolean down;
    private static volatile String currentQuote;
    private static volatile String fx;
    private static volatile boolean skipYesterday;
    private static final AtomicInteger QUOTE_REQUESTS = new AtomicInteger();

    static {
        try {
            STAB = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            STAB.createContext("/", MarketDataIntegrationTest::handle);
            STAB.start();
        } catch (IOException e) {
            throw new IllegalStateException("Не удалось запустить стаб market-data-service", e);
        }
    }

    @Container
    static PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("app.market-data.base-url",
                () -> "http://localhost:" + STAB.getAddress().getPort());
    }

    @AfterAll
    static void stopStab() {
        STAB.stop(0);
    }

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcClient jdbc;

    private MockMvc mockMvc;

    @BeforeEach
    void setUpAuthenticatedMockMvc() throws Exception {
        down = false;
        currentQuote = null;
        fx = null;
        skipYesterday = false;
        QUOTE_REQUESTS.set(0);
        mockMvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        var browser = register();
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .apply(springSecurity())
                .defaultRequest(get("/").with(browser))
                .build();
    }

    @AfterEach
    void restoreStab() {
        down = false;
        jdbc.sql("DELETE FROM price_quotes WHERE source = 't-invest'").update();
        jdbc.sql("UPDATE securities SET isin = NULL WHERE ticker = 'SBER'").update();
    }

    // --- дивидендный календарь ---

    @Test
    void emptyPortfolio_calendarIsEmptyAndAvailable() throws Exception {
        long portfolioId = createPortfolio("Пустой календарь");

        mockMvc.perform(get("/api/portfolios/" + portfolioId + "/dividend-calendar"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.marketDataAvailable").value(true))
                .andExpect(jsonPath("$.items.length()").value(0));
    }

    @Test
    void position_calendarShowsUpcomingPayoutMultipliedByQuantity() throws Exception {
        long portfolioId = createPortfolio("Сбер");
        buy(portfolioId, "SBER", "10", "300");

        // 10 бумаг × 15.50 = 155.00 RUB к выплате через 10 дней
        mockMvc.perform(get("/api/portfolios/" + portfolioId + "/dividend-calendar"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.marketDataAvailable").value(true))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].ticker").value("SBER"))
                .andExpect(jsonPath("$.items[0].amountPerShare").value(15.50))
                .andExpect(jsonPath("$.items[0].currency").value("RUB"))
                .andExpect(jsonPath("$.items[0].payout").value(155.00))
                .andExpect(jsonPath("$.items[0].payoutInBase").value(155.00))
                .andExpect(jsonPath("$.items[0].paymentDate").value(TODAY.plusDays(10).toString()))
                .andExpect(jsonPath("$.items[0].exDate").value(TODAY.plusDays(3).toString()));
    }

    @Test
    void sourceDown_calendarFlaggedUnavailableInsteadOfSilentEmpty() throws Exception {
        long portfolioId = createPortfolio("Источник лёг");
        buy(portfolioId, "SBER", "10", "300");
        down = true;

        mockMvc.perform(get("/api/portfolios/" + portfolioId + "/dividend-calendar"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.marketDataAvailable").value(false))
                .andExpect(jsonPath("$.items.length()").value(0));
    }

    @Test
    void calendar_missingPortfolio_returns404() throws Exception {
        mockMvc.perform(get("/api/portfolios/999999/dividend-calendar"))
                .andExpect(status().isNotFound());
    }

    // --- история стоимости ---

    @Test
    void currentBindingDoesNotProvePreviouslyHeldDays() throws Exception {
        long portfolioId = createPortfolio("Недатированная привязка");
        transaction(portfolioId, "BUY", "10", "300", "RUB", TODAY.minusDays(2));

        mockMvc.perform(get("/api/portfolios/" + portfolioId + "/value-history?days=3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.points[2].totalValue").value(3005.00))
                .andExpect(jsonPath("$.points[0].totalValue").doesNotExist())
                .andExpect(jsonPath("$.points[0].gaps[0].reason").value("PRICE_UNAVAILABLE"));
    }

    @Test
    void firstBuyBindsSuppliedCatalogListingNotSameTickerAlternative() throws Exception {
        long portfolioId = createPortfolio("Выбор листинга");
        catalogListing("uid-other", "TQTF", "RUB");
        long selected = catalogListing("uid-SBER", "TQBR", "RUB");
        exactBuy(portfolioId, selected, TODAY.minusDays(2));

        assertEquals(selected, jdbc.sql("SELECT market_listing_id FROM position WHERE portfolio_id=:p")
                .param("p", portfolioId).query(Long.class).optional().orElse(-1L));
        mockMvc.perform(get("/api/portfolios/" + portfolioId + "/value-history?days=3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.points[0].totalValue").value(3005.00));
    }

    @Test
    void rebindUsesNewListingOnlyFromObservationDay() throws Exception {
        long portfolioId = createPortfolio("Смена листинга");
        long first = catalogListing("uid-SBER", "TQBR", "RUB");
        long second = catalogListing("uid-other", "TQTF", "RUB");
        exactBuy(portfolioId, first, TODAY.minusDays(2));
        long position = jdbc.sql("SELECT id FROM position WHERE portfolio_id=:p")
                .param("p", portfolioId).query(Long.class).single();
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(
                        "/api/portfolios/" + portfolioId + "/positions/" + position)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"quantity":10,"averagePrice":300,"marketListingId":%d}
                                """.formatted(second)))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/portfolios/" + portfolioId + "/value-history?days=3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.points[2].totalValue").value(9100.00))
                .andExpect(jsonPath("$.points[0].totalValue").value(3005.00));
    }

    @Test
    void fullSaleKeepsClosedHistoryAndReopenUsesOnlyNewEvidence() throws Exception {
        long portfolioId = createPortfolio("Повторная покупка");
        long first = catalogListing("uid-SBER", "TQBR", "RUB");
        long second = catalogListing("uid-other", "TQTF", "RUB");
        exactBuy(portfolioId, first, TODAY.minusDays(3));
        transaction(portfolioId, "SELL", "10", "300", "RUB", TODAY.minusDays(2));
        String history = "/api/portfolios/" + portfolioId + "/value-history?days=4";
        mockMvc.perform(get(history)).andExpect(status().isOk())
                .andExpect(jsonPath("$.points[1].totalValue").value(0.00))
                .andExpect(jsonPath("$.points[0].totalValue").value(3005.00));
        exactBuy(portfolioId, second, TODAY.minusDays(1));
        mockMvc.perform(get(history)).andExpect(status().isOk())
                .andExpect(jsonPath("$.points[0].totalValue").value(3005.00))
                .andExpect(jsonPath("$.points[1].totalValue").value(0.00))
                .andExpect(jsonPath("$.points[2].totalValue").value(9100.00));
    }

    private long catalogListing(String external, String board, String currency) {
        return jdbc.sql("""
                INSERT INTO position_market_listing(ticker,venue,source_name,external_id,issue_isin,trading_class,
                        instrument_kind,currency,evidence_ref)
                VALUES ('SBER','MOEX','t-invest',:external,'RU0009029540',:board,'share',:currency,'fixture:catalog/1')
                RETURNING id
                """).param("external", external).param("board", board).param("currency", currency).query(Long.class).single();
    }

    private void exactBuy(long portfolioId, long listingId, LocalDate day) throws Exception {
        mockMvc.perform(post("/api/portfolios/" + portfolioId + "/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"type":"BUY","ticker":"SBER","quantity":"10","price":"300",
                                 "currency":"RUB","executedAt":"%sT00:00:00+03:00","marketListingId":"%d"}
                                """.formatted(day, listingId)))
                .andExpect(status().isCreated());
    }

    @Test
    void valueHistory_pricesFromMarketDataHistory() throws Exception {
        long portfolioId = createPortfolio("График");
        buy(portfolioId, "SBER", "10", "300");

        mockMvc.perform(get("/api/portfolios/" + portfolioId + "/value-history?days=7"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.priceSource").value("market-data"))
                .andExpect(jsonPath("$.points.length()").value(7))
                // за сегодня: 10 × 300.50 (закрытие стаба), вложено 3000.00
                .andExpect(jsonPath("$.points[6].date").value(TODAY.toString()))
                .andExpect(jsonPath("$.points[6].totalValue").value(3005.00))
                .andExpect(jsonPath("$.points[6].invested").value(3000.00))
                // до покупки портфель пуст
                .andExpect(jsonPath("$.points[0].totalValue").value(0.00))
                .andExpect(jsonPath("$.points[0].invested").value(0.00));
    }

    @Test
    void valueHistory_sourceDownDoesNotUseAveragePrice() throws Exception {
        long portfolioId = createPortfolio("График без источника");
        buy(portfolioId, "SBER", "10", "300");
        jdbc.sql("""
                INSERT INTO price_quotes (ticker, price, currency, quoted_at, source)
                VALUES ('SBER', 777, 'RUB', CAST(:day AS date)::timestamp AT TIME ZONE 'UTC', 'in-memory-stub')
                ON CONFLICT DO NOTHING
                """).param("day", TODAY).update();
        down = true;

        mockMvc.perform(get("/api/portfolios/" + portfolioId + "/value-history?days=7"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.priceSource").value("no-market-data"))
                .andExpect(jsonPath("$.points.length()").value(7))
                .andExpect(jsonPath("$.points[6].totalValue").doesNotExist())
                .andExpect(jsonPath("$.points[6].gaps[0].reason").value("PRICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.points[6].invested").value(3000.00));
    }

    @Test
    void distinctFxForPurchaseAndCurrentValuationAndNoCarryAcrossPriceGap() throws Exception {
        long portfolioId = createPortfolio("Даты валютной оценки", "JPY");
        var firstDay = TODAY.minusDays(2);
        exactBuy(portfolioId, catalogListing("uid-SBER", "TQBR", "RUB"), firstDay);
        currentQuote = quote("SBER", "345", "RUB", latestFixtureTime(60), false);
        skipYesterday = true;
        fx = "[" + jpy(firstDay, 50) + "," + jpy(TODAY, 75) + "]";
        String path = "/api/portfolios/" + portfolioId;
        mockMvc.perform(get(path + "/metrics")).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalValue").value(4600.00))
                .andExpect(jsonPath("$.totalCost").value(6000.00))
                .andExpect(jsonPath("$.profit").value(-1400.00))
                .andExpect(jsonPath("$.positions[0].valuationFx.to.nominal").value(100));
        mockMvc.perform(get(path + "/value-history?days=3")).andExpect(status().isOk())
                .andExpect(jsonPath("$.points[0].totalValue").value(6010.00))
                .andExpect(jsonPath("$.points[1].totalValue").doesNotExist())
                .andExpect(jsonPath("$.points[1].gaps[0].reason").value("PRICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.points[2].totalValue").value(4006.67))
                .andExpect(jsonPath("$.points[2].invested").value(6000.00));

        fx = "[" + jpy(TODAY, 75) + "]";
        mockMvc.perform(get(path + "/metrics")).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalValue").value(4600.00))
                .andExpect(jsonPath("$.totalCost").doesNotExist())
                .andExpect(jsonPath("$.profit").doesNotExist());
        mockMvc.perform(get(path + "/value-history?days=3")).andExpect(status().isOk())
                .andExpect(jsonPath("$.points[0].gaps[0].reason").value("VALUATION_FX_UNAVAILABLE"))
                .andExpect(jsonPath("$.points[2].invested").doesNotExist())
                .andExpect(jsonPath("$.points[2].gaps[0].reason").value("CASH_FLOW_FX_UNAVAILABLE"));

        fx = null;
        mockMvc.perform(get(path + "/metrics")).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalValue").doesNotExist())
                .andExpect(jsonPath("$.positions[0].value").value(3450.00))
                .andExpect(jsonPath("$.valuationStatus").value("UNAVAILABLE"));
    }

    @Test
    void costBasisKeepsEachPurchaseRateAfterPartialSale() throws Exception {
        var first = TODAY.minusDays(4);
        var second = TODAY.minusDays(3);
        var sale = TODAY.minusDays(2);
        long portfolioId = createPortfolio("Средневзвешенная историческая база", "JPY");
        transaction(portfolioId, "BUY", "10", "300", "RUB", first);
        transaction(portfolioId, "BUY", "10", "300", "RUB", second);
        transaction(portfolioId, "SELL", "10", "345", "RUB", sale);
        currentQuote = quote("SBER", "345", "RUB", latestFixtureTime(60), false);
        fx = "[" + jpy(first, 50) + "," + jpy(second, 75) + "," + jpy(TODAY, 75) + "]";
        mockMvc.perform(get("/api/portfolios/" + portfolioId + "/metrics")).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalCost").value(5000.00))
                .andExpect(jsonPath("$.totalValue").value(4600.00))
                .andExpect(jsonPath("$.profit").value(-400.00));
    }

    @Test void simultaneousTradesDoNotMakeNativeProfitCertain() throws Exception {
        long portfolio = createPortfolio("Simultaneous");
        transaction(portfolio,"BUY","1","10","RUB",TODAY.minusDays(2));
        transaction(portfolio,"BUY","1","30","RUB",TODAY.minusDays(1));
        transaction(portfolio,"SELL","1","20","RUB",TODAY.minusDays(1));
        currentQuote = quote("SBER","35","RUB",latestFixtureTime(10),false);
        mockMvc.perform(get("/api/portfolios/"+portfolio+"/metrics")).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalValue").value(35)).andExpect(jsonPath("$.totalCost").doesNotExist())
                .andExpect(jsonPath("$.profit").doesNotExist());
    }

    private static String jpy(LocalDate day, int rubles) {
        return """
                {"currency":"JPY","requestedDate":"%s","sourceDate":"%s","source":"cbr","applicability":"CBR_XML_DAILY_DATE_REQ","nominal":100,"rubles":%s}
                """.formatted(day, day, rubles);
    }

    private void transaction(long portfolioId, String type, String quantity, String price, String currency, LocalDate day) throws Exception {
        mockMvc.perform(post("/api/portfolios/" + portfolioId + "/transactions").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"type":"%s","ticker":"SBER","quantity":"%s","price":"%s","currency":"%s",
                                 "executedAt":"%sT12:00:00+03:00"}
                                """.formatted(type, quantity, price, currency, day)))
                .andExpect(status().isCreated());
        bindFixture(portfolioId, "SBER");
    }

    @Test
    void valueHistory_withoutOperations_returnsNoData() throws Exception {
        long portfolioId = createPortfolio("Нет операций");

        mockMvc.perform(get("/api/portfolios/" + portfolioId + "/value-history"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.priceSource").value("no-data"))
                .andExpect(jsonPath("$.points.length()").value(0));
    }

    @Test
    void valueHistory_daysClampedToSourceLimits() throws Exception {
        long portfolioId = createPortfolio("Длинный период");
        buy(portfolioId, "SBER", "10", "300");

        // days больше максимума не ошибка, а ограничение: 365 точек
        mockMvc.perform(get("/api/portfolios/" + portfolioId + "/value-history?days=500"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.points.length()").value(365));
    }

    @Test
    void metricsRefreshesFromMarketEvenWhenAPreviousQuoteWasAudited() throws Exception {
        long portfolioId = createPortfolio("Текущая оценка");
        buy(portfolioId, "SBER", "10", "300");
        jdbc.sql("""
                INSERT INTO price_quotes (ticker, price, currency, quoted_at, source)
                VALUES ('SBER', 777, 'RUB', '2026-02-01T10:00:00Z'::timestamptz, 'in-memory-stub')
                ON CONFLICT DO NOTHING
                """).update();
        var metrics = "/api/portfolios/" + portfolioId + "/metrics";
        currentQuote = quote("SBER", "321.25", "RUB", latestFixtureTime(120), false);
        mockMvc.perform(get(metrics)).andExpect(status().isOk())
                .andExpect(jsonPath("$.positions[0].quantity").value(10))
                .andExpect(jsonPath("$.totalValue").value(3212.50))
                .andExpect(jsonPath("$.totalCost").value(3000.00))
                .andExpect(jsonPath("$.positions[0].priceSource").value("t-invest"));

        String updatedAt = latestFixtureTime(60);
        currentQuote = quote("SBER", "344.10", "RUB", updatedAt, false);
        mockMvc.perform(get(metrics)).andExpect(status().isOk())
                .andExpect(jsonPath("$.positions[0].quantity").value(10))
                .andExpect(jsonPath("$.totalValue").value(3441.00))
                .andExpect(jsonPath("$.totalCost").value(3000.00))
                .andExpect(jsonPath("$.positions[0].priceAsOf").value(updatedAt));

        assertEquals(2, QUOTE_REQUESTS.get());
        assertEquals(List.of("321.25000000", "344.10000000"), jdbc.sql("""
                SELECT price::text FROM price_quotes WHERE ticker = 'SBER' AND source = 't-invest'
                ORDER BY quoted_at
                """).query(String.class).list());
    }

    @Test
    void staleMarketObservationStillValuesPositionWithAnExplicitWarning() throws Exception {
        long portfolioId = createPortfolio("Устаревшая котировка");
        buy(portfolioId, "SBER", "10", "300");
        String quotedAt = java.time.Instant.now().minusSeconds(3600).toString();
        String capturedAt = latestFixtureTime(60);
        currentQuote = quote("SBER", "345.00", "RUB", quotedAt, capturedAt, true, "STALE");
        mockMvc.perform(get("/api/portfolios/" + portfolioId + "/metrics"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalValue").value(3450.00))
                .andExpect(jsonPath("$.valuationStatus").value("STALE"))
                .andExpect(jsonPath("$.positions[0].priceStatus").value("STALE"))
                .andExpect(jsonPath("$.positions[0].priceCapturedAt").value(capturedAt));
    }

    @Test
    void oneMissingQuoteMakesTheTotalUnavailableWithoutHidingKnownPositions() throws Exception {
        long portfolioId = createPortfolio("Неполная оценка");
        buy(portfolioId, "SBER", "10", "300");
        buy(portfolioId, "MISS", "2", "50");
        String quotedAt = java.time.Instant.now().minusSeconds(60).toString();
        currentQuote = quote("SBER", "345.00", "RUB", quotedAt, quotedAt, false, "FRESH");
        mockMvc.perform(get("/api/portfolios/" + portfolioId + "/metrics"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalValue").doesNotExist())
                .andExpect(jsonPath("$.profit").doesNotExist())
                .andExpect(jsonPath("$.totalCost").value(3100.00))
                .andExpect(jsonPath("$.valuationStatus").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.positions[0].ticker").value("SBER"))
                .andExpect(jsonPath("$.positions[0].valueInBase").value(3450.00))
                .andExpect(jsonPath("$.positions[0].weightPercent").doesNotExist())
                .andExpect(jsonPath("$.positions[1].currentPrice").doesNotExist());
    }

    @Test
    void matchingTickerWithoutVerifiedBindingCannotValueAPosition() throws Exception {
        long portfolioId = createPortfolio("Unbound");
        mockMvc.perform(post("/api/portfolios/"+portfolioId+"/positions").contentType(MediaType.APPLICATION_JSON)
                .content("{\"ticker\":\"SBER\",\"quantity\":2,\"averagePrice\":10}"))
                .andExpect(status().isCreated());
        currentQuote = quote("SBER", "321", "RUB", latestFixtureTime(10), false);
        expectUnavailable("/api/portfolios/"+portfolioId+"/metrics");
    }

    @Test
    void knownIsinRejectsSameTickerAndCurrencyOfDifferentIssue() throws Exception {
        long portfolioId = createPortfolio("Совпали тикер и валюта");
        buy(portfolioId, "SBER", "10", "300");
        jdbc.sql("UPDATE securities SET isin = 'RU0009029540' WHERE ticker = 'SBER'").update();
        var marketTime = latestFixtureTime(10);
        currentQuote = withIdentity(rawQuote("SBER", "345.00", "RUB", marketTime, marketTime, false, "FRESH"),
                "US0000000001", "share", null);
        var path = "/api/portfolios/" + portfolioId + "/metrics";
        expectUnavailable(path);
        currentQuote = withIdentity(rawQuote("SBER", "345.00", "RUB", marketTime, marketTime, false, "FRESH"),
                "RU0009029540", "share", null);
        mockMvc.perform(get(path)).andExpect(status().isOk()).andExpect(jsonPath("$.totalValue").value(3450.00));
    }

    @Test
    void undatedBondComponentsAreNotMoney() throws Exception {
        long portfolioId = createPortfolio("Денежная оценка облигации");
        buy(portfolioId, "SBER", "10", "300");
        jdbc.sql("UPDATE securities SET isin = 'RU0009029540' WHERE ticker = 'SBER'").update();
        jdbc.sql("UPDATE position_market_listing SET instrument_kind='bond' WHERE id IN (SELECT market_listing_id FROM position WHERE portfolio_id=:p)")
                .param("p",portfolioId).update();
        var marketTime = latestFixtureTime(5);
        var marketDate = java.time.Instant.parse(marketTime).atZone(java.time.ZoneId.of("Europe/Moscow")).toLocalDate();
        var basis = """
                {"cleanPercent":95.5,"nominal":1000,"accruedInterest":17.25,"marketDate":"%s"}
                """.formatted(marketDate);
        var path = "/api/portfolios/" + portfolioId + "/metrics";
        currentQuote = withIdentity(rawQuote("SBER", "95.5", "RUB", marketTime, marketTime, false, "FRESH"), "RU0009029540", "bond", basis);
        expectUnavailable(path);
        currentQuote = withIdentity(rawQuote("SBER", "972.25", "RUB", marketTime, marketTime, false, "FRESH"), "RU0009029540", "bond", basis);
        expectUnavailable(path);
    }

    private static String withIdentity(String quote, String isin, String kind, String bond) {
        String body = quote.strip();
        return body.substring(0, body.length() - 1) + """
                ,"instrument":{"externalId":"uid-SBER","instrumentUid":"uid-SBER","isin":"%s",
                "tradingClass":"TQBR","kind":"%s"},"bondPrice":%s}
                """.formatted(isin, kind, bond == null ? "null" : bond);
    }

    @Test
    void configuredMarketFailureNeverSwitchesToLocalAuditOrStub() throws Exception {
        long portfolioId = createPortfolio("Источник недоступен");
        buy(portfolioId, "SBER", "10", "300");
        var metrics = "/api/portfolios/" + portfolioId + "/metrics";
        currentQuote = quote("SBER", "351.20", "RUB", latestFixtureTime(120), false);
        mockMvc.perform(get(metrics)).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalValue").value(3512.00));
        down = true;
        expectUnavailable(metrics);
    }

    @Test
    void unusableMarketQuotesDoNotBecomeMarketValuationsOrAuditRows() throws Exception {
        long portfolioId = createPortfolio("Непригодная котировка");
        buy(portfolioId, "SBER", "10", "300");
        var metrics = "/api/portfolios/" + portfolioId + "/metrics";
        String timestamp = latestFixtureTime(120);
        long before = auditRowsAt(timestamp);
        for (String invalid : List.of(
                quote("GAZP", "321.00", "RUB", timestamp, false),
                quote("SBER", "321.00", "USD", timestamp, false),
                quote("SBER", "321.00", "RUB", timestamp, true),
                quote("SBER", "0", "RUB", timestamp, false),
                quote("SBER", "999999999999.999999999", "RUB", timestamp, false),
                quote("SBER", "0.000000001", "RUB", timestamp, false),
                "{\"ticker\":\"SBER\",\"price\":321,\"currency\":\"RUB\",\"source\":\"t-invest\"}")) {
            currentQuote = invalid;
            expectUnavailable(metrics);
        }
        assertEquals(before, auditRowsAt(timestamp));
    }

    private long auditRowsAt(String timestamp) {
        return jdbc.sql("SELECT count(*) FROM price_quotes WHERE quoted_at = CAST(:at AS timestamptz)")
                .param("at", timestamp).query(Long.class).single();
    }

    private void expectUnavailable(String metrics) throws Exception {
        mockMvc.perform(get(metrics)).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalValue").doesNotExist())
                .andExpect(jsonPath("$.positions[0].priceStatus").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.positions[0].priceAsOf").doesNotExist());
    }

    private static String quote(String ticker, String price, String currency, String quotedAt, boolean cached) {
        return withIdentity(rawQuote(ticker, price, currency, quotedAt, quotedAt, cached, "FRESH"),
                "RU0009029540", "share", null);
    }

    private static String quote(String ticker, String price, String currency, String quotedAt,
                                String capturedAt, boolean cached, String freshness) {
        return withIdentity(rawQuote(ticker, price, currency, quotedAt, capturedAt, cached, freshness),
                "RU0009029540", "share", null);
    }

    private static String rawQuote(String ticker, String price, String currency, String quotedAt,
                                   String capturedAt, boolean cached, String freshness) {
        return """
                {"ticker":"%s","price":%s,"currency":"%s","quotedAt":"%s","capturedAt":"%s",
                 "source":"t-invest","cached":%s,"freshness":"%s"}
                """.formatted(ticker, price, currency, quotedAt, capturedAt, cached, freshness);
    }

    private static String latestFixtureTime(long ageSeconds) {
        return java.time.Instant.now().minusSeconds(ageSeconds).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString();
    }

    // --- стаб market-data-service ---

    private static void handle(HttpExchange exchange) throws IOException {
        if (down) {
            respond(exchange, 500, "{\"error\": \"down\"}");
            return;
        }
        String path = exchange.getRequestURI().getPath();
        if (path.equals("/internal/fx")) {
            respond(exchange, fx == null ? 503 : 200, fx == null ? "[]" : fx);
            return;
        }
        if (path.equals("/api/quotes/SBER")) {
            QUOTE_REQUESTS.incrementAndGet();
            String body = currentQuote;
            respond(exchange, body == null ? 404 : 200, body == null ? "{}" : body);
            return;
        }
        if (path.startsWith("/api/dividends/SBER")) {
            respond(exchange, 200, """
                    {"ticker": "SBER", "source": "stab",
                     "upcoming": [{"ticker": "SBER", "exDate": "%s", "paymentDate": "%s",
                                   "amountPerShare": 15.50, "currency": "RUB",
                                   "status": "UPCOMING", "source": "stab"}],
                     "past": []}
                    """.formatted(TODAY.plusDays(3), TODAY.plusDays(10)));
            return;
        }
        if (path.startsWith("/api/quotes/SBER/history")) {
            boolean alternate = exchange.getRequestURI().getQuery().contains("uid-other");
            StringBuilder candles = new StringBuilder("[");
            for (int i = 6; i >= 0; i--) {
                if (skipYesterday && i == 1) continue;
                if (i < 6) {
                    candles.append(',');
                }
                candles.append("""
                        {"date":"%s","close":%s,"valuationPrice":%s,"currency":"RUB","source":"t-invest",
                         "instrument":{"externalId":"%s","isin":"RU0009029540","tradingClass":"%s","kind":"share"}}
                        """.formatted(TODAY.minusDays(i), alternate ? "910" : "300.50", alternate ? "910" : "300.50",
                                alternate ? "uid-other" : "uid-SBER", alternate ? "TQTF" : "TQBR"));
            }
            candles.append(']');
            respond(exchange, 200, candles.toString());
            return;
        }
        respond(exchange, 404, "{\"error\": \"not found\"}");
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    // --- помощники ---

    private long createPortfolio(String name) throws Exception { return createPortfolio(name, "RUB"); }

    private long createPortfolio(String name, String base) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/portfolios")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "%s", "baseCurrency": "%s"}
                                """.formatted(name, base)))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        return body.get("id").asLong();
    }

    private void buy(long portfolioId, String ticker, String quantity, String price) throws Exception {
        mockMvc.perform(post("/api/portfolios/" + portfolioId + "/transactions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"type": "BUY", "ticker": "%s", "quantity": "%s", "price": "%s"}
                                """.formatted(ticker, quantity, price)))
                .andExpect(status().isCreated());
        if ("SBER".equals(ticker)) bindFixture(portfolioId, ticker);
    }

    private void bindFixture(long portfolio, String ticker) {
        jdbc.sql("""
                WITH listed AS (
                    INSERT INTO position_market_listing(ticker,venue,source_name,external_id,issue_isin,trading_class,
                            instrument_kind,currency,evidence_ref)
                    SELECT ticker,'MOEX','t-invest','uid-SBER','RU0009029540','TQBR','share',currency,'fixture:catalog/1'
                    FROM position WHERE portfolio_id=:portfolio AND ticker=:ticker AND market_listing_id IS NULL RETURNING id
                ) UPDATE position SET market_listing_id=listed.id FROM listed WHERE portfolio_id=:portfolio AND ticker=:ticker
                """).param("portfolio",portfolio).param("ticker",ticker).update();
    }

    private TestBrowserSession register() throws Exception {
        return TestBrowserSession.registerAndLogin(mockMvc, "market-" + java.util.UUID.randomUUID() + "@example.invalid");
    }
}
