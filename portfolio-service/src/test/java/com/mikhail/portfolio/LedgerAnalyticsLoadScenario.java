package com.mikhail.portfolio;

import com.mikhail.common.domain.Currency;
import com.mikhail.common.marketdata.BondPrice;
import com.mikhail.common.marketdata.FxRate;
import com.mikhail.common.marketdata.InstrumentIdentity;
import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.portfolio.ledger.ManualLedgerService;
import com.mikhail.portfolio.ledger.ManualLedgerService.*;
import com.mikhail.portfolio.marketdata.MarketDataCandle;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Opt-in E0.9b API pilot: only synthetic data and a new PostgreSQL container. */
@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(properties = {"notifications.webhook-url=", "app.market-data.base-url=", "app.events.enabled=false"})
@AutoConfigureMockMvc
class LedgerAnalyticsLoadScenario {
    private static final LocalDate FROM = LocalDate.of(2021,1,1);
    private static final LocalDate END = FROM.plusYears(3).minusDays(1);
    private static final BigDecimal PAR = new BigDecimal("1000");
    @Container static final PostgreSQLContainer<?> db = new PostgreSQLContainer<>("postgres:17-alpine");
    @Autowired JdbcClient jdbc;
    @Autowired ManualLedgerService ledger;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @MockitoBean MarketDataClient market;
    private final LongAdder closes = new LongAdder();
    private final LongAdder fxCalls = new LongAdder();
    private final LongAdder points = new LongAdder();

    @DynamicPropertySource
    static void db(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",db::getJdbcUrl);
        registry.add("spring.datasource.username",db::getUsername);
        registry.add("spring.datasource.password",db::getPassword);
    }

    record Fixture(UUID account,TestBrowserSession browser) {}

    @Test
    void threeIndependentJournals() throws Exception {
        jdbc.sql("""
                INSERT INTO securities(ticker,name,currency,isin)
                SELECT 'E6P'||n,'E6 synthetic','RUB','RU'||lpad(n::text,10,'0') FROM generate_series(1,150) n
                """).update();
        var instruments = jdbc.sql("SELECT id FROM securities WHERE ticker LIKE 'E6P%' ORDER BY length(ticker),ticker")
                .query(Long.class).list();
        assertThat(instruments).hasSize(150);
        var fixtures = new ArrayList<Fixture>();
        for (int i = 0; i < 3; i++) fixtures.add(seed(i,instruments));
        when(market.isConfigured()).thenReturn(true);
        when(market.exchangeRates(anySet(),anySet())).thenAnswer(call -> {
            fxCalls.increment();
            Set<LocalDate> days = call.getArgument(0);
            return days.stream().map(d -> new FxRate(Currency.USD,d,d,"cbr",BigDecimal.ONE,new BigDecimal("80"),
                    "CBR_XML_DAILY_DATE_REQ")).toList();
        });
        when(market.issueHistory(anyString(),anyString(),any(LocalDate.class),any(LocalDate.class))).thenAnswer(call -> {
            closes.increment();
            String ticker = call.getArgument(0);
            String isin = call.getArgument(1);
            LocalDate from = call.getArgument(2);
            LocalDate end = call.getArgument(3);
            boolean bond = ticker.equals("E6P150");
            var identity = new InstrumentIdentity(ticker,null,null,isin,"TQBR",bond ? "bond" : "share");
            var result = from.datesUntil(end.plusDays(1)).map(d -> new MarketDataCandle(d,null,null,null,bond ? null : BigDecimal.ONE,
                    null,"RUB","moex-iss",identity,bond ? new BondPrice(new BigDecimal("100"),PAR,BigDecimal.ZERO,d) : null,
                    d.atTime(19,0).atZone(MarketCalendar.MOSCOW).toInstant(),bond ? PAR : BigDecimal.ONE)).toList();
            points.add(result.size());
            return Optional.of(result);
        });
        System.out.printf("E6_LOAD_PROFILE accounts=3 operations=30000 instrumentsPerAccount=100 uniqueInstruments=150 days=%s from=%s through=%s fixtureSeed=e6p-v1%n",
                FROM.datesUntil(END.plusDays(1)).count(),FROM,END);
        history(fixtures.getFirst(),"first");
        for (int i = 0; i < 3; i++) history(fixtures.getFirst(),"repeated-"+i);
        for (int run = 0; run < 3; run++) {
            int repetition = run;
            try (var pool = Executors.newFixedThreadPool(3)) {
                var start = new CountDownLatch(1);
                var calls = fixtures.stream().map(fixture -> pool.submit(() -> {
                    start.await();
                    history(fixture,"concurrent-"+repetition);
                    return true;
                })).toList();
                start.countDown();
                for (var call : calls) assertThat(call.get(90,TimeUnit.SECONDS)).isTrue();
            }
        }
        assertThat(closes.sum()).isEqualTo(3900);
        assertThat(fxCalls.sum()).isEqualTo(39);
        System.out.printf("E6_LOAD_TOTALS fixtureCloseCalls=%s fixtureFxCalls=%s returnedClosePoints=%s liveExternalCalls=0 cache=none%n",
                closes.sum(),fxCalls.sum(),points.sum());
    }

    private Fixture seed(int index,List<Long> all) {
        var email = "e6-load-"+index+"@fixture.invalid";
        var owner = jdbc.sql("INSERT INTO users(email,password_hash) VALUES (:email,'fixture') RETURNING id")
                .param("email",email).query(Long.class).single();
        var account = ledger.openManualAccount(owner);
        jdbc.sql("""
                WITH input AS MATERIALIZED (SELECT gen_random_uuid() id,n FROM generate_series(0,9798) n), ops AS (
                    INSERT INTO ledger_operation(id,ledger_id,kind,source,status,recorded_by)
                    SELECT id,:ledger,'DEPOSIT','MANUAL','CONFIRMED',:owner FROM input RETURNING id
                )
                INSERT INTO ledger_cash_movement(operation_id,currency,amount,cash_date)
                SELECT ops.id,'RUB',1,CAST(:day AS date) + (input.n % 1095) FROM ops JOIN input USING(id)
                """).param("ledger",account.ledgerId()).param("owner",owner).param("day",FROM).update();
        ledger.recordDeposit(owner,account.accountId(),new Cash("USD",BigDecimal.ONE,FROM));
        var start = FROM.plusDays(1);
        var finish = END.minusDays(1);
        for (var id : all.subList(index*25,index*25+99)) {
            ledger.recordPurchase(owner,account.accountId(),new Purchase(id,BigDecimal.ONE,BigDecimal.ONE,"RUB",start,
                    new Cash("RUB",BigDecimal.ONE.negate(),start),Optional.empty()));
            ledger.recordSale(owner,account.accountId(),new Sale(id,BigDecimal.ONE,BigDecimal.ONE,"RUB",finish,
                    new Cash("RUB",BigDecimal.ONE,finish),Optional.empty()));
        }
        var n = new Nominal("RUB",PAR);
        ledger.recordBondTrade(owner,account.accountId(),new BondTrade(true,all.getLast(),BigDecimal.ONE,n,start,start,
                new Cash("RUB",PAR.negate(),start),Optional.empty(),Optional.empty()));
        ledger.recordBondTrade(owner,account.accountId(),new BondTrade(false,all.getLast(),BigDecimal.ONE,n,finish,finish,
                new Cash("RUB",PAR,finish),Optional.empty(),Optional.empty()));
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_operation WHERE ledger_id=:id").param("id",account.ledgerId())
                .query(Long.class).single()).isEqualTo(10000);
        return new Fixture(account.accountId(),TestBrowserSession.seeded(owner,email));
    }

    private void history(Fixture fixture,String scenario) throws Exception {
        long mark = System.nanoTime();
        var response = mvc.perform(get("/api/ledger-accounts/"+fixture.account()+"/analytics/history")
                        .param("from",FROM.toString()).param("through",END.toString()).with(fixture.browser()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        long elapsed = System.nanoTime()-mark;
        var result = json.readTree(response);
        var days = result.get("points");
        assertThat(days.size()).isEqualTo(1095);
        assertThat(days.get(1).get("value").asString()).isEqualTo("98");
        assertThat(days.get(days.size()-1).get("value").asString()).isEqualTo("9879");
        assertThat(result.get("closeRequests").asInt()).isEqualTo(300);
        assertThat(result.get("positionEventsReplayed").asInt()).isEqualTo(200);
        assertThat(result.get("cashEventsReplayed").asInt()).isEqualTo(10000);
        System.out.printf(java.util.Locale.ROOT,"E6_LOAD_SAMPLE mode=%s ms=%.3f bytes=%s closeCalls=300 positionReplay=200 cashReplay=10000%n",
                scenario,elapsed/1e6,response.length);
    }
}
