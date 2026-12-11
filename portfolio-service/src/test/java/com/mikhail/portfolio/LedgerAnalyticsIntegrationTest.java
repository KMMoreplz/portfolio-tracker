package com.mikhail.portfolio;

import com.mikhail.portfolio.ledger.ManualLedgerService;
import com.mikhail.portfolio.ledger.ManualLedgerService.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(properties = {"notifications.webhook-url=", "app.market-data.base-url=", "app.events.enabled=false"})
@AutoConfigureMockMvc
class LedgerAnalyticsIntegrationTest {
    @Container static final PostgreSQLContainer<?> db = new PostgreSQLContainer<>("postgres:17-alpine");
    private static final LocalDate DAY = LocalDate.of(2026, 2, 1);
    @Autowired JdbcClient jdbc;
    @Autowired ManualLedgerService ledger;
    @Autowired MockMvc mvc;
    @org.springframework.test.context.bean.override.mockito.MockitoBean com.mikhail.portfolio.marketdata.MarketDataClient market;
    private long owner;
    private long instrument;
    private UUID account;
    private TestBrowserSession browser;

    @DynamicPropertySource
    static void db(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", db::getJdbcUrl);
        registry.add("spring.datasource.username", db::getUsername);
        registry.add("spring.datasource.password", db::getPassword);
    }

    @BeforeEach
    void seed() {
        String email = UUID.randomUUID() + "@fixture.invalid";
        owner = jdbc.sql("INSERT INTO users (email, password_hash) VALUES (:email, 'fixture') RETURNING id")
                .param("email", email).query(Long.class).single();
        browser = TestBrowserSession.seeded(owner, email);
        instrument = jdbc.sql("INSERT INTO securities (ticker, name, currency) VALUES (:t, 'E6 fixture', 'RUB') RETURNING id")
                .param("t", "E6-" + owner).query(Long.class).single();
        account = ledger.openManualAccount(owner).accountId();
    }

    @ParameterizedTest
    @EnumSource(FeeTreatment.class)
    void closedPositionKeepsRealizedResultAndUntiedPayout(FeeTreatment treatment) throws Exception {
        boolean included = treatment == FeeTreatment.INCLUDED_IN_CASH;
        ledger.recordDeposit(owner, account, cash("500", 0));
        ledger.recordPurchase(owner, account, new Purchase(instrument, bd("10"), bd("20"), "RUB", DAY.plusDays(1),
                cash(included ? "-202" : "-200", 1), Optional.of(new Fee(cash("-2", 1), treatment))));
        ledger.recordSale(owner, account, new Sale(instrument, bd("4"), bd("30"), "RUB", DAY.plusDays(2),
                cash(included ? "119" : "120", 2), Optional.of(new Fee(cash("-1", 2), treatment))));
        ledger.recordDividend(owner, account, cash("13", 3));
        ledger.recordSale(owner, account, new Sale(instrument, bd("6"), bd("15"), "RUB", DAY.plusDays(4),
                cash(included ? "89" : "90", 4), Optional.of(new Fee(cash("-1", 4), treatment))));
        // E0.9a EQ: proceeds net of sell fees 208 less capitalized purchase cost 202.
        mvc.perform(get(url()).param("asOf", DAY.plusDays(4).toString()).with(browser))
                .andExpect(status().isOk()).andExpect(jsonPath("$.positions.length()").value(0))
                .andExpect(jsonPath("$.realizedPnl").value("6"))
                .andExpect(jsonPath("$.costBasis").value("0"))
                .andExpect(jsonPath("$.fees.RUB").value("4"))
                .andExpect(jsonPath("$.payoutCredits.RUB").value("13"))
                .andExpect(jsonPath("$.cash.RUB").value("519"));
    }

    @Test
    void netDividendDoesNotInventQuantityAndPreservesNinePlaces() throws Exception {
        ledger.recordDividend(owner, account, cash("6.923456789", 0), Optional.of(
                new DividendTax(cash("-1.20", 0), TaxTreatment.INCLUDED_IN_CASH)));
        mvc.perform(get(url()).param("asOf", DAY.toString()).with(browser))
                .andExpect(status().isOk()).andExpect(jsonPath("$.positions.length()").value(0))
                .andExpect(jsonPath("$.grossPayouts.RUB").value("8.123456789"))
                .andExpect(jsonPath("$.netPayouts.RUB").value("6.923456789"))
                .andExpect(jsonPath("$.taxes.RUB").value("1.2"))
                .andExpect(jsonPath("$.cash.RUB").value("6.923456789"));
    }

    @Test
    void differentHistoricalRatesDoNotRevaluePurchaseWithSaleRate() throws Exception {
        org.mockito.Mockito.when(market.isConfigured()).thenReturn(true);
        org.mockito.Mockito.when(market.exchangeRates(org.mockito.ArgumentMatchers.anySet(),org.mockito.ArgumentMatchers.anySet()))
                .thenAnswer(call -> ((java.util.Set<LocalDate>)call.getArgument(0)).stream().map(d ->
                        new com.mikhail.common.marketdata.FxRate(com.mikhail.common.domain.Currency.USD,d,d,"cbr",
                                BigDecimal.ONE,bd(d.equals(DAY) ? "80" : "100"),"CBR_XML_DAILY_DATE_REQ")).toList());
        ledger.recordPurchase(owner,account,new Purchase(instrument,bd("1"),bd("10"),"USD",DAY,
                new Cash("USD",bd("-10"),DAY),Optional.empty()));
        ledger.recordSale(owner,account,new Sale(instrument,bd("1"),bd("12"),"USD",DAY.plusDays(1),
                new Cash("USD",bd("12"),DAY.plusDays(1)),Optional.empty()));
        mvc.perform(get(url()).param("asOf",DAY.plusDays(1).toString()).with(browser))
                .andExpect(status().isOk()).andExpect(jsonPath("$.realizedPnl").value("400"))
                .andExpect(jsonPath("$.realizedPriceEffect").value("200"))
                .andExpect(jsonPath("$.realizedFxEffect").value("200"))
                .andExpect(jsonPath("$.priceEffect").value("200"))
                .andExpect(jsonPath("$.fxEffect").value("200"))
                .andExpect(jsonPath("$.cashFxEffect").value("-200"));
    }

    @Test
    void noOtherOwnerCanSeeTheLedger() throws Exception {
        mvc.perform(get(url()).with(TestBrowserSession.seeded(Long.MAX_VALUE,"not-owner@fixture.invalid")))
                .andExpect(status().isUnauthorized());
        var stranger = ledger.openManualAccount(owner).accountId();
        var other = jdbc.sql("INSERT INTO users (email, password_hash) VALUES ('stranger@fixture.invalid', 'fixture') RETURNING id")
                .query(Long.class).single();
        mvc.perform(get("/api/ledger-accounts/" + stranger + "/analytics").with(TestBrowserSession.seeded(other,"stranger@fixture.invalid")))
                .andExpect(status().isNotFound());
    }

    @Test
    void xirrFollowsAcceptedIrregularWithdrawalExample() throws Exception {
        var start = LocalDate.of(2025,1,1);
        var through = start.plusDays(146);
        ledger.recordDeposit(owner,account,new Cash("RUB",bd("100"),start));
        ledger.recordWithdrawal(owner,account,new Cash("RUB",bd("-20"),start.plusDays(73)));
        ledger.recordDividend(owner,account,new Cash("RUB",bd("3.64"),through));
        for (String mode : java.util.List.of("inception","confirmed")) {
            mvc.perform(get(url()+"/xirr").param("from",start.toString()).param("through",through.toString())
                            .param("mode",mode).with(browser))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("confirmed"))
                    .andExpect(result -> {
                        var json = new tools.jackson.databind.ObjectMapper().readTree(result.getResponse().getContentAsString());
                        org.assertj.core.api.Assertions.assertThat(bd(json.get("annualRate").asString()))
                                .isCloseTo(bd("0.1040808032"),org.assertj.core.data.Offset.offset(bd("0.000000000001")));
                    });
        }
    }

    @Test
    void openingNotEquivalentToInceptionAndMissingValuationHasNoRate() throws Exception {
        ledger.recordOpeningPosition(owner,account,instrument,new OpeningPosition(UUID.randomUUID(),DAY,bd("2"),"fixture",
                new OpeningCost("RUB",bd("100")),false,null));
        for (String mode : java.util.List.of("inception","confirmed")) {
            mvc.perform(get(url()+"/xirr").param("from",DAY.toString()).param("through",DAY.plusDays(1).toString())
                            .param("mode",mode).with(browser))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("unavailable"))
                    .andExpect(jsonPath("$.annualRate").doesNotExist())
                    .andExpect(jsonPath("$.reason").value(mode.equals("inception") ? "unknown_start" : "unconfirmed_start"));
        }
    }

    @Test
    void xirrDoesNotPickBetweenTwoProvedRoots() throws Exception {
        var start = LocalDate.of(2023,1,1);
        var end = start.plusDays(730);
        ledger.recordDeposit(owner,account,new Cash("RUB",bd("100"),start));
        ledger.recordDividend(owner,account,new Cash("RUB",bd("98"),start));
        ledger.recordWithdrawal(owner,account,new Cash("RUB",bd("-230"),start.plusDays(365)));
        mvc.perform(get(url()+"/xirr").param("from",start.toString()).param("through",end.toString()).with(browser))
                .andExpect(status().isOk()).andExpect(jsonPath("$.reason").value("ambiguous_roots"))
                .andExpect(jsonPath("$.annualRate").doesNotExist());
    }

    @Test
    void dailyHistoryShowsMissingCloseAndLateCashDoesNotChangeEarlierDay() throws Exception {
        ledger.recordDeposit(owner,account,cash("100.000000001",0));
        ledger.recordPurchase(owner,account,new Purchase(instrument,bd("1"),bd("20"),"RUB",DAY.plusDays(1),
                cash("-20",1),Optional.empty()));
        ledger.recordSale(owner,account,new Sale(instrument,bd("1"),bd("22"),"RUB",DAY.plusDays(3),
                cash("22",3),Optional.empty()));
        var path = url()+"/history";
        var req = get(path).param("from",DAY.toString()).param("through",DAY.plusDays(3).toString()).with(browser);
        mvc.perform(req).andExpect(status().isOk())
                .andExpect(jsonPath("$.points[0].value").value("100.000000001"))
                .andExpect(jsonPath("$.points[1].reason").value("missing_close"))
                .andExpect(jsonPath("$.points[1].value").doesNotExist())
                .andExpect(jsonPath("$.points[2].value").doesNotExist())
                .andExpect(jsonPath("$.points[3].value").value("102.000000001"));
        ledger.recordDividend(owner,account,cash("5",2));
        mvc.perform(get(path).param("from",DAY.toString()).param("through",DAY.plusDays(3).toString()).with(browser))
                .andExpect(status().isOk()).andExpect(jsonPath("$.points[0].value").value("100.000000001"))
                .andExpect(jsonPath("$.points[3].value").value("107.000000001"));
    }

    @Test
    void paymentCalendarNeverInventsPaymentDateAndShowsLedgerCreditWithoutQuantity() throws Exception {
        ledger.recordPurchase(owner,account,new Purchase(instrument,bd("1"),bd("20"),"RUB",DAY,
                cash("-20",0),Optional.empty()));
        ledger.recordSale(owner,account,new Sale(instrument,bd("1"),bd("22"),"RUB",DAY.plusDays(2),
                cash("22",2),Optional.empty()));
        ledger.recordDividend(owner,account,cash("8.123456789",3));
        var ticker = "E6-" + owner;
        org.mockito.Mockito.when(market.dividends(ticker)).thenReturn(Optional.of(
                new com.mikhail.portfolio.marketdata.MarketDataDividends(ticker,"fixture",java.util.List.of(),java.util.List.of(
                        new com.mikhail.portfolio.marketdata.MarketDataDividend(ticker,DAY,DAY.plusDays(1),DAY.plusDays(2),null,
                                bd("8.123456789"),"RUB",null,null,"PAST","fixture")))));
        mvc.perform(get(url()+"/calendar").param("asOf",DAY.plusDays(4).toString()).with(browser))
                .andExpect(status().isOk()).andExpect(jsonPath("$.facts[0].amount").value("8.123456789"))
                .andExpect(jsonPath("$.facts[0].kind").value("credit"))
                .andExpect(jsonPath("$.facts[0].quantity").doesNotExist())
                .andExpect(jsonPath("$.announcements[0].kind").value("announcement"))
                .andExpect(jsonPath("$.announcements[0].paymentDate").doesNotExist());
    }

    @Test
    void benchmarkAvailabilityCannotErasePortfolioRateOrPretendAnIndexWasObserved() throws Exception {
        var start = LocalDate.of(2025,1,1);
        var end = start.plusDays(365);
        ledger.recordDeposit(owner,account,new Cash("RUB",bd("100"),start));
        ledger.recordDividend(owner,account,new Cash("RUB",bd("10"),end));
        mvc.perform(get(url()+"/benchmark").param("from",start.toString()).param("through",end.toString()).with(browser))
                .andExpect(status().isOk()).andExpect(jsonPath("$.series").value("MCFTR"))
                .andExpect(jsonPath("$.status").value("unavailable"))
                .andExpect(jsonPath("$.reason").value("mcftr_coverage_unproven"))
                .andExpect(jsonPath("$.portfolio.status").value("confirmed"))
                .andExpect(jsonPath("$.indexAnnualRate").doesNotExist());
    }

    @Test
    void e04cSeparatesCleanPurchaseNkdNominalAndActualPrincipal() throws Exception {
        var before = new Nominal("RUB",bd("1000"));
        var after = new Nominal("RUB",bd("666.67"));
        ledger.recordDeposit(owner,account,cash("4000",0));
        ledger.recordBondTrade(owner,account,new BondTrade(true,instrument,bd("3"),before,DAY.plusDays(1),DAY.plusDays(2),
                cash("-2954.535",3),Optional.of(new AccruedInterest(cash("-37.035",3),FeeTreatment.INCLUDED_IN_CASH)),
                Optional.of(new Fee(cash("-1.23",3),FeeTreatment.SEPARATE))));
        mvc.perform(get(url()).param("asOf",DAY.plusDays(3).toString()).with(browser)).andExpect(status().isOk())
                .andExpect(jsonPath("$.positions[0].cleanTradeBasis").value("2917.5"))
                .andExpect(jsonPath("$.accruedInterest.RUB").value("-37.035"))
                .andExpect(jsonPath("$.cash.RUB").value("1044.235"));
        var effect = ledger.recordBondAmortization(owner,account,instrument,DAY.plusDays(5),before,after);
        ledger.recordBondPrincipalCash(owner,account,effect,cash("999.99",6));
        mvc.perform(get(url()).param("asOf",DAY.plusDays(5).toString()).with(browser)).andExpect(status().isOk())
                .andExpect(jsonPath("$.positions[0].quantity").value("3"))
                .andExpect(jsonPath("$.positions[0].nominal").value("666.67"))
                .andExpect(jsonPath("$.principalCredits.RUB").doesNotExist())
                .andExpect(jsonPath("$.realizedPnl").doesNotExist());
        mvc.perform(get(url()).param("asOf",DAY.plusDays(6).toString()).with(browser)).andExpect(status().isOk())
                .andExpect(jsonPath("$.principalCredits.RUB").value("999.99"))
                .andExpect(jsonPath("$.cash.RUB").value("2044.225"))
                .andExpect(jsonPath("$.realizedPnl").value("27.0897291"))
                .andExpect(jsonPath("$.positions[0].cleanTradeBasis").value("1945.009725"))
                .andExpect(jsonPath("$.status").value("confirmed"));
        ledger.recordCoupon(owner,account,instrument,cash("99.99",7));
        mvc.perform(get(url()).param("asOf",DAY.plusDays(7).toString()).with(browser)).andExpect(status().isOk())
                .andExpect(jsonPath("$.payoutCredits.RUB").value("99.99"))
                .andExpect(jsonPath("$.positions[0].paidAccruedInterest").value("0"))
                .andExpect(jsonPath("$.positions[0].costBasis").value("1945.8297291"));
        var redemption = ledger.recordBondRedemption(owner,account,instrument,DAY.plusDays(8),DAY.plusDays(9),after,bd("3"));
        ledger.recordBondPrincipalCash(owner,account,redemption,cash("2000.01",9));
        mvc.perform(get(url()).param("asOf",DAY.plusDays(9).toString()).with(browser)).andExpect(status().isOk())
                .andExpect(jsonPath("$.positions.length()").value(0))
                .andExpect(jsonPath("$.costBasis").value("0"))
                .andExpect(jsonPath("$.realizedPnl").value("81.27"))
                .andExpect(jsonPath("$.priceEffect").value("81.27"))
                .andExpect(jsonPath("$.fxEffect").value("0"));
        mvc.perform(get(url()+"/calendar").param("asOf",DAY.plusDays(6).toString()).with(browser)).andExpect(status().isOk())
                .andExpect(jsonPath("$.facts.length()").value(1))
                .andExpect(jsonPath("$.facts[0].cashType").value("BOND_PRINCIPAL_CREDIT"));
    }

    @Test
    void provedCutoffUsesSettledHoldingsNotTodaysQuantity() throws Exception {
        var isin = "RU000A101FH6";
        jdbc.sql("UPDATE securities SET isin=:isin WHERE id=:id").param("isin",isin).param("id",instrument).update();
        var ticker = "E6-" + owner;
        var nominal = new Nominal("RUB",bd("1000"));
        var cutoff = DAY.plusDays(2);
        var row = new com.mikhail.portfolio.marketdata.MarketDataDividend(ticker,DAY,null,cutoff,null,
                bd("33.333"),"RUB",null,null,"UPCOMING","fixture",new com.mikhail.portfolio.marketdata.MarketDataDividend.RecordCutoff(
                isin,cutoff.atTime(18,0).atOffset(java.time.ZoneOffset.ofHours(3)),"E0.4c cutoff fixture"));
        org.mockito.Mockito.when(market.dividends(ticker)).thenReturn(Optional.of(
                new com.mikhail.portfolio.marketdata.MarketDataDividends(ticker,"fixture",java.util.List.of(row),java.util.List.of())));
        ledger.recordBondTrade(owner,account,new BondTrade(true,instrument,bd("3"),nominal,DAY,DAY.plusDays(1),
                cash("-3000",1),Optional.empty(),Optional.empty()));
        ledger.recordBondTrade(owner,account,new BondTrade(false,instrument,bd("3"),nominal,cutoff,DAY.plusDays(3),
                cash("3000",3),Optional.empty(),Optional.empty()));
        var laterAccount = ledger.openManualAccount(owner).accountId();
        ledger.recordBondTrade(owner,laterAccount,new BondTrade(true,instrument,bd("3"),nominal,cutoff,DAY.plusDays(3),
                cash("-3000",3),Optional.empty(),Optional.empty()));
        mvc.perform(get(url()+"/calendar").param("asOf",DAY.plusDays(4).toString()).with(browser)).andExpect(status().isOk())
                .andExpect(jsonPath("$.announcements[0].kind").value("entitlement"))
                .andExpect(jsonPath("$.announcements[0].entitlementQuantity").value("3"))
                .andExpect(jsonPath("$.announcements[0].paymentDate").doesNotExist());
        mvc.perform(get("/api/ledger-accounts/"+laterAccount+"/analytics/calendar").param("asOf",DAY.plusDays(4).toString()).with(browser))
                .andExpect(status().isOk()).andExpect(jsonPath("$.announcements[0].kind").value("announcement"))
                .andExpect(jsonPath("$.announcements[0].entitlementReason").value("not_held_at_cutoff"));
    }

    @Test
    void valuationDistinguishesDailyCloseAndFxGapsAndDoesNotPriceClosedHolding() throws Exception {
        var isin = "US0378331005";
        var ticker = "E6-" + owner;
        jdbc.sql("UPDATE securities SET isin=:isin,currency='USD' WHERE id=:id").param("isin",isin).param("id",instrument).update();
        org.mockito.Mockito.when(market.isConfigured()).thenReturn(true);
        org.mockito.Mockito.when(market.exchangeRates(org.mockito.ArgumentMatchers.anySet(),org.mockito.ArgumentMatchers.anySet()))
                .thenAnswer(call -> ((java.util.Set<LocalDate>)call.getArgument(0)).stream().filter(d -> !d.equals(DAY.plusDays(1)))
                        .map(d -> new com.mikhail.common.marketdata.FxRate(com.mikhail.common.domain.Currency.USD,d,d,"cbr",
                                BigDecimal.ONE,bd(d.equals(DAY) ? "80" : "90"),"CBR_XML_DAILY_DATE_REQ")).toList());
        var identity = new com.mikhail.common.marketdata.InstrumentIdentity("fixture",null,null,isin,"TQBR","share");
        org.mockito.Mockito.when(market.issueHistory(ticker,isin,DAY,DAY.plusDays(2))).thenReturn(Optional.of(
                java.util.stream.Stream.of(DAY,DAY.plusDays(1)).map(d -> new com.mikhail.portfolio.marketdata.MarketDataCandle(
                        d,null,null,null,bd("11"),null,"USD","moex-iss",identity,null,null,bd("11"))).toList()));
        ledger.recordDeposit(owner,account,new Cash("USD",bd("20"),DAY));
        ledger.recordPurchase(owner,account,new Purchase(instrument,bd("1"),bd("10"),"USD",DAY,new Cash("USD",bd("-10"),DAY),Optional.empty()));
        ledger.recordSale(owner,account,new Sale(instrument,bd("1"),bd("12"),"USD",DAY.plusDays(3),
                new Cash("USD",bd("12"),DAY.plusDays(3)),Optional.empty()));
        mvc.perform(get(url()+"/history").param("from",DAY.toString()).param("through",DAY.plusDays(3).toString()).with(browser))
                .andExpect(status().isOk()).andExpect(jsonPath("$.points[0].value").value("1680"))
                .andExpect(jsonPath("$.points[1].reason").value("missing_fx"))
                .andExpect(jsonPath("$.points[2].reason").value("missing_close"))
                .andExpect(jsonPath("$.points[3].value").value("1980"))
                .andExpect(jsonPath("$.closeRequests").value(1)).andExpect(jsonPath("$.positionEventsReplayed").value(2));
        org.mockito.Mockito.verify(market).issueHistory(ticker,isin,DAY,DAY.plusDays(2));
    }

    @Test
    void fxInsideAccountIsNotExternalAndAnnualLossIsPreserved() throws Exception {
        var start = LocalDate.of(2025,1,1);
        var end = start.plusDays(365);
        org.mockito.Mockito.when(market.isConfigured()).thenReturn(true);
        org.mockito.Mockito.when(market.exchangeRates(org.mockito.ArgumentMatchers.anySet(),org.mockito.ArgumentMatchers.anySet()))
                .thenAnswer(call -> ((java.util.Set<LocalDate>)call.getArgument(0)).stream().map(d ->
                        new com.mikhail.common.marketdata.FxRate(com.mikhail.common.domain.Currency.USD,d,d,"cbr",
                                BigDecimal.ONE,bd("90"),"CBR_XML_DAILY_DATE_REQ")).toList());
        ledger.recordDeposit(owner,account,new Cash("RUB",bd("1000"),start));
        ledger.recordCurrencyExchange(owner,account,new CurrencyExchange(new Cash("RUB",bd("-1000"),start.plusDays(1)),
                new Cash("USD",bd("10"),start.plusDays(1)),Optional.empty()));
        mvc.perform(get(url()+"/xirr").param("from",start.toString()).param("through",end.toString()).with(browser))
                .andExpect(status().isOk()).andExpect(result -> {
                    var data = new tools.jackson.databind.ObjectMapper().readTree(result.getResponse().getContentAsString());
                    org.assertj.core.api.Assertions.assertThat(bd(data.get("annualRate").asString()))
                            .isCloseTo(bd("-0.1"),org.assertj.core.data.Offset.offset(bd("0.000000000001")));
                });
    }

    @Test
    void singleSignDoesNotBecomeZeroReturn() throws Exception {
        var start = LocalDate.of(2025,1,1);
        ledger.recordDividend(owner,account,new Cash("RUB",bd("10"),start));
        mvc.perform(get(url()+"/xirr").param("from",start.toString()).param("through",start.plusDays(365).toString()).with(browser))
                .andExpect(status().isOk()).andExpect(jsonPath("$.reason").value("no_root"))
                .andExpect(jsonPath("$.annualRate").doesNotExist());
    }

    @Test
    void prepaidTradeIsAGapEvenWhenExecutionFallsAfterRequestedWindow() throws Exception {
        ledger.recordDeposit(owner,account,cash("100",0));
        ledger.recordPurchase(owner,account,new Purchase(instrument,bd("1"),bd("20"),"RUB",DAY.plusDays(2),
                cash("-20",1),Optional.empty()));
        mvc.perform(get(url()+"/history").param("from",DAY.toString()).param("through",DAY.plusDays(1).toString()).with(browser))
                .andExpect(status().isOk()).andExpect(jsonPath("$.points[0].value").value("100"))
                .andExpect(jsonPath("$.points[1].reason").value("unvalued_settlement"))
                .andExpect(jsonPath("$.points[1].value").doesNotExist());
    }

    @Test
    void benchmarkComparesPortfolioAndNotionalMcftrWithConfirmedHistory() throws Exception {
        var from = LocalDate.of(2025,12,8);
        var through = LocalDate.of(2025,12,12);
        ledger.recordDeposit(owner,account,new Cash("RUB",bd("100"),from));
        ledger.recordDeposit(owner,account,new Cash("RUB",bd("40"),LocalDate.of(2025,12,10)));
        ledger.recordDividend(owner,account,new Cash("RUB",bd("10"),through));
        org.mockito.Mockito.when(market.mcftrHistory(from,through)).thenReturn(
                com.mikhail.common.marketdata.McftrHistory.available(from,through,java.util.List.of(
                        new com.mikhail.common.marketdata.McftrHistory.Point(from,"1000"),
                        new com.mikhail.common.marketdata.McftrHistory.Point(LocalDate.of(2025,12,9),"1000"),
                        new com.mikhail.common.marketdata.McftrHistory.Point(LocalDate.of(2025,12,10),"1000"),
                        new com.mikhail.common.marketdata.McftrHistory.Point(LocalDate.of(2025,12,11),"1050"),
                        new com.mikhail.common.marketdata.McftrHistory.Point(through,"1050"))));
        mvc.perform(get(url()+"/benchmark").param("from",from.toString()).param("through",through.toString()).with(browser))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("available"))
                .andExpect(jsonPath("$.reason").doesNotExist())
                .andExpect(jsonPath("$.series").value("MCFTR"))
                .andExpect(jsonPath("$.portfolio.status").value("confirmed"))
                .andExpect(jsonPath("$.points.length()").value(5))
                .andExpect(jsonPath("$.points[0].value").value("100"))
                .andExpect(jsonPath("$.points[2].value").value("140"))
                .andExpect(jsonPath("$.points[3].value").value("145"))
                .andExpect(jsonPath("$.points[4].value").value("145"))
                .andExpect(result -> {
                    var json = new tools.jackson.databind.ObjectMapper().readTree(result.getResponse().getContentAsString());
                    var pRate = bd(json.get("portfolio").get("annualRate").asText());
                    var iRate = bd(json.get("indexAnnualRate").asText());
                    var delta = bd(json.get("deltaPercentagePoints").asText());
                    org.assertj.core.api.Assertions.assertThat(delta)
                            .isCloseTo(pRate.subtract(iRate).multiply(bd("100")),org.assertj.core.data.Offset.offset(bd("0.00000001")));
                });
    }

    @Test
    void benchmarkRejectsWeekendBoundaryAndSuggestsConfirmedTradingRange() throws Exception {
        var sat = LocalDate.of(2025,12,6);
        var mon = LocalDate.of(2025,12,8);
        var fri = LocalDate.of(2025,12,12);
        var endSat = LocalDate.of(2025,12,13);
        ledger.recordDeposit(owner,account,new Cash("RUB",bd("100"),LocalDate.of(2025,12,5)));
        ledger.recordDividend(owner,account,new Cash("RUB",bd("5"),fri));
        org.mockito.Mockito.when(market.mcftrHistory(sat,endSat)).thenReturn(
                com.mikhail.common.marketdata.McftrHistory.available(sat,endSat,java.util.List.of(
                        new com.mikhail.common.marketdata.McftrHistory.Point(mon,"1000"),
                        new com.mikhail.common.marketdata.McftrHistory.Point(LocalDate.of(2025,12,9),"1000"),
                        new com.mikhail.common.marketdata.McftrHistory.Point(LocalDate.of(2025,12,10),"1000"),
                        new com.mikhail.common.marketdata.McftrHistory.Point(LocalDate.of(2025,12,11),"1000"),
                        new com.mikhail.common.marketdata.McftrHistory.Point(fri,"1010"))));
        mvc.perform(get(url()+"/benchmark").param("from",sat.toString()).param("through",endSat.toString()).with(browser))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("unavailable"))
                .andExpect(jsonPath("$.reason").value("boundary_not_trading"))
                .andExpect(jsonPath("$.suggestedFrom").value(mon.toString()))
                .andExpect(jsonPath("$.suggestedThrough").value(fri.toString()))
                .andExpect(jsonPath("$.portfolio.status").value("confirmed"))
                .andExpect(jsonPath("$.indexAnnualRate").doesNotExist())
                .andExpect(jsonPath("$.points").doesNotExist());
    }

    @Test
    void historyPersistsSlicesReusesWithoutReplayInvalidatesFromAffectedDateAndSupportsForceRecheck() throws Exception {
        var isin = "RU0009029540";
        var ticker = "E6-" + owner;
        jdbc.sql("UPDATE securities SET isin=:isin WHERE id=:id").param("isin", isin).param("id", instrument).update();
        org.mockito.Mockito.when(market.isConfigured()).thenReturn(true);
        var identity = new com.mikhail.common.marketdata.InstrumentIdentity(ticker, null, null, isin, "TQBR", "share");
        org.mockito.Mockito.when(market.issueHistory(ticker, isin, DAY, DAY.plusDays(2)))
                .thenReturn(Optional.of(java.util.List.of(
                        new com.mikhail.portfolio.marketdata.MarketDataCandle(DAY, null, null, null, bd("10"), null, "RUB", "moex-iss", identity, null, null, bd("10")),
                        new com.mikhail.portfolio.marketdata.MarketDataCandle(DAY.plusDays(1), null, null, null, bd("11"), null, "RUB", "moex-iss", identity, null, null, bd("11")),
                        new com.mikhail.portfolio.marketdata.MarketDataCandle(DAY.plusDays(2), null, null, null, bd("12"), null, "RUB", "moex-iss", identity, null, null, bd("12")))));
        org.mockito.Mockito.when(market.issueHistory(ticker, isin, DAY.plusDays(2), DAY.plusDays(2)))
                .thenReturn(Optional.of(java.util.List.of(
                        new com.mikhail.portfolio.marketdata.MarketDataCandle(DAY.plusDays(2), null, null, null, bd("12"), null, "RUB", "moex-iss", identity, null, null, bd("12")))));
        org.mockito.Mockito.when(market.issueHistory(ticker, isin, DAY, DAY.plusDays(2), true))
                .thenReturn(Optional.of(java.util.List.of(
                        new com.mikhail.portfolio.marketdata.MarketDataCandle(DAY, null, null, null, bd("10"), null, "RUB", "moex-iss", identity, null, null, bd("10")),
                        new com.mikhail.portfolio.marketdata.MarketDataCandle(DAY.plusDays(1), null, null, null, bd("11"), null, "RUB", "moex-iss", identity, null, null, bd("11")),
                        new com.mikhail.portfolio.marketdata.MarketDataCandle(DAY.plusDays(2), null, null, null, bd("15"), null, "RUB", "moex-iss", identity, null, null, bd("15")))));

        ledger.recordDeposit(owner, account, cash("100", 0));
        ledger.recordPurchase(owner, account, new Purchase(instrument, bd("1"), bd("10"), "RUB", DAY, cash("-10", 0), Optional.empty()));
        ledger.recordSale(owner, account, new Sale(instrument, bd("1"), bd("13"), "RUB", DAY.plusDays(3), cash("13", 3), Optional.empty()));

        var path = url() + "/history";
        mvc.perform(get(path).param("from", DAY.toString()).param("through", DAY.plusDays(3).toString()).with(browser))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.closeRequests").value(1))
                .andExpect(jsonPath("$.positionEventsReplayed").value(2))
                .andExpect(jsonPath("$.cashEventsReplayed").value(3))
                .andExpect(jsonPath("$.points[0].value").value("100"))
                .andExpect(jsonPath("$.points[2].value").value("102"))
                .andExpect(jsonPath("$.points[3].value").value("103"));

        // Second request uses saved PostgreSQL slices with 0 market requests and 0 event replay.
        mvc.perform(get(path).param("from", DAY.toString()).param("through", DAY.plusDays(3).toString()).with(browser))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.closeRequests").value(0))
                .andExpect(jsonPath("$.positionEventsReplayed").value(0))
                .andExpect(jsonPath("$.cashEventsReplayed").value(0))
                .andExpect(jsonPath("$.points[2].value").value("102"));
        org.mockito.Mockito.verify(market, org.mockito.Mockito.times(1)).issueHistory(ticker, isin, DAY, DAY.plusDays(2));

        // Retroactive dividend on DAY+2 invalidates ONLY slices >= DAY+2; DAY and DAY+1 stay cached.
        ledger.recordDividend(owner, account, cash("5", 2));
        org.assertj.core.api.Assertions.assertThat(jdbc.sql("""
                SELECT valuation_date FROM ledger_valuation_slice s
                JOIN ledger_account a ON a.id = :account JOIN account_ledger l ON l.account_id = a.id
                WHERE s.ledger_id = l.id ORDER BY valuation_date
                """).param("account", account).query(LocalDate.class).list())
                .containsExactly(DAY, DAY.plusDays(1));

        mvc.perform(get(path).param("from", DAY.toString()).param("through", DAY.plusDays(3).toString()).with(browser))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.closeRequests").value(1))
                .andExpect(jsonPath("$.positionEventsReplayed").value(1))
                .andExpect(jsonPath("$.cashEventsReplayed").value(2))
                .andExpect(jsonPath("$.points[0].value").value("100"))
                .andExpect(jsonPath("$.points[2].value").value("107"))
                .andExpect(jsonPath("$.points[3].value").value("108"));

        // Explicit recheck invalidates slices and forceRefresh=true re-queries market source & MCFTR.
        mvc.perform(post(url() + "/recheck").with(browser)).andExpect(status().isNoContent());
        mvc.perform(get(path).param("from", DAY.toString()).param("through", DAY.plusDays(3).toString())
                        .param("forceRefresh", "true").with(browser))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.closeRequests").value(1))
                .andExpect(jsonPath("$.points[2].value").value("110"));
        org.mockito.Mockito.verify(market).issueHistory(ticker, isin, DAY, DAY.plusDays(2), true);

        org.mockito.Mockito.when(market.mcftrHistory(DAY, DAY.plusDays(3), true))
                .thenReturn(com.mikhail.common.marketdata.McftrHistory.unavailable("mcftr_coverage_unproven"));
        mvc.perform(get(url() + "/benchmark").param("from", DAY.toString()).param("through", DAY.plusDays(3).toString())
                        .param("forceRefresh", "true").with(browser))
                .andExpect(status().isOk());
        org.mockito.Mockito.verify(market).mcftrHistory(DAY, DAY.plusDays(3), true);
    }

    @Test
    void historyValuesBondUsingNominalCleanPercentAndAccruedInterest() throws Exception {
        var isin = "RU000A1038V6";
        var ticker = "E6-" + owner;
        jdbc.sql("UPDATE securities SET isin=:isin WHERE id=:id").param("isin", isin).param("id", instrument).update();
        org.mockito.Mockito.when(market.isConfigured()).thenReturn(true);
        var identity = new com.mikhail.common.marketdata.InstrumentIdentity(ticker, null, null, isin, "TQOB", "bond");
        var d1 = DAY.plusDays(1);
        var bondPrice = new com.mikhail.common.marketdata.BondPrice(bd("98.5"), bd("1000"), bd("15"), d1);
        var candle = new com.mikhail.portfolio.marketdata.MarketDataCandle(
                d1, null, null, null, null, null, "RUB", "moex-iss", identity, bondPrice,
                d1.atTime(19, 0).atZone(com.mikhail.common.marketdata.MarketCalendar.MOSCOW).toInstant(),
                bondPrice.dirtyPrice());
        org.mockito.Mockito.when(market.issueHistory(ticker, isin, DAY, d1))
                .thenReturn(Optional.of(java.util.List.of(candle)));

        ledger.recordDeposit(owner, account, cash("3000", 0));
        ledger.recordBondTrade(owner, account, new BondTrade(true, instrument, bd("2"), new Nominal("RUB", bd("1000")),
                DAY, DAY, cash("-2000", 0), Optional.empty(), Optional.empty()));

        mvc.perform(get(url() + "/history").param("from", DAY.toString()).param("through", d1.toString()).with(browser))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.points[1].value").value("3000")); // cash 1000 + 2 * (1000 * 98.5/100 + 15) = 3000
    }

    @Test
    void paymentCalendarLinksConfirmedDividendToAnnouncementWithoutDoubleCounting() throws Exception {
        var ticker = "E6-" + owner;
        ledger.recordDeposit(owner, account, cash("1000", 0));
        ledger.recordPurchase(owner, account, new Purchase(instrument, bd("2"), bd("100"), "RUB", DAY, cash("-200", 0), Optional.empty()));
        ledger.recordDividend(owner, account, instrument, cash("66.66", 10),
                Optional.of(new DividendTax(cash("-8.67", 10), TaxTreatment.INCLUDED_IN_CASH)));
        var ann = new com.mikhail.portfolio.marketdata.MarketDataDividend(
                ticker, DAY, DAY.plusDays(4), DAY.plusDays(5), DAY.plusDays(9),
                bd("33.33"), "RUB", "Annual", "Regular Cash", "PAST", "t-invest");
        org.mockito.Mockito.when(market.dividends(ticker)).thenReturn(Optional.of(
                new com.mikhail.portfolio.marketdata.MarketDataDividends(
                        ticker, "t-invest", java.util.List.of(), java.util.List.of(ann),
                        false, "source_lacks_intraday_cutoff")));

        mvc.perform(get(url() + "/calendar").param("asOf", DAY.plusDays(15).toString()).with(browser))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cutoffTimeAvailable").value(false))
                .andExpect(jsonPath("$.cutoffCeilingReason").value("source_lacks_intraday_cutoff"))
                .andExpect(jsonPath("$.facts.length()").value(1))
                .andExpect(jsonPath("$.facts[0].amount").value("66.66"))
                .andExpect(jsonPath("$.facts[0].instrumentTicker").value(ticker))
                .andExpect(jsonPath("$.facts[0].matchStatus").value("matched"))
                .andExpect(jsonPath("$.facts[0].matchedRecordDate").value(DAY.plusDays(5).toString()))
                .andExpect(jsonPath("$.announcements.length()").value(1))
                .andExpect(jsonPath("$.announcements[0].kind").value("announcement"))
                .andExpect(jsonPath("$.announcements[0].entitlementReason").value("settled_cutoff_unconfirmed"))
                .andExpect(jsonPath("$.announcements[0].matchStatus").value("credited"))
                .andExpect(jsonPath("$.announcements[0].matchedCashDate").value(DAY.plusDays(10).toString()))
                .andExpect(jsonPath("$.announcements[0].matchedAmount").value("66.66"))
                .andExpect(jsonPath("$.announcements[0].matchedOperationId").isNotEmpty());
    }

    @Test
    void paymentCalendarRefusesAmbiguousAndUnattributedDividendLinking() throws Exception {
        var ticker = "E6-" + owner;
        ledger.recordDeposit(owner, account, cash("1000", 0));
        ledger.recordPurchase(owner, account, new Purchase(instrument, bd("1"), bd("100"), "RUB", DAY, cash("-100", 0), Optional.empty()));
        ledger.recordDividend(owner, account, cash("33.33", 10));
        ledger.recordDividend(owner, account, instrument, cash("44.44", 12), Optional.empty());
        var first = new com.mikhail.portfolio.marketdata.MarketDataDividend(
                ticker, DAY, DAY.plusDays(4), DAY.plusDays(5), DAY.plusDays(9),
                bd("33.33"), "RUB", null, null, "PAST", "t-invest");
        var second = new com.mikhail.portfolio.marketdata.MarketDataDividend(
                ticker, DAY.plusDays(1), DAY.plusDays(6), DAY.plusDays(7), DAY.plusDays(11),
                bd("44.44"), "RUB", null, null, "PAST", "t-invest");
        org.mockito.Mockito.when(market.dividends(ticker)).thenReturn(Optional.of(
                new com.mikhail.portfolio.marketdata.MarketDataDividends(
                        ticker, "t-invest", java.util.List.of(), java.util.List.of(first, second),
                        false, "source_lacks_intraday_cutoff")));

        mvc.perform(get(url() + "/calendar").param("asOf", DAY.plusDays(15).toString()).with(browser))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.facts.length()").value(2))
                .andExpect(jsonPath("$.facts[0].matchStatus").value("unattributed"))
                .andExpect(jsonPath("$.facts[1].matchStatus").value("ambiguous_match"))
                .andExpect(jsonPath("$.announcements[0].matchStatus").value("ambiguous_match"))
                .andExpect(jsonPath("$.announcements[0].matchedOperationId").doesNotExist())
                .andExpect(jsonPath("$.announcements[1].matchStatus").value("ambiguous_match"));
    }

    private String url() { return "/api/ledger-accounts/" + account + "/analytics"; }
    private static Cash cash(String amount, int day) { return new Cash("RUB", bd(amount), DAY.plusDays(day)); }
    private static BigDecimal bd(String value) { return new BigDecimal(value); }
}
