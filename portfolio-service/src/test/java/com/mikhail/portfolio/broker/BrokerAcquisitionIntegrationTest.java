package com.mikhail.portfolio.broker;

import com.mikhail.brokersync.*;
import com.mikhail.brokersync.credentials.BrokerCredentialRuntime;
import com.mikhail.brokersync.credentials.BrokerCredentialVault;
import com.mikhail.brokersync.tinvest.TInvestOperationsConfig;
import com.mikhail.common.broker.BrokerAcquisition;
import com.mikhail.common.broker.BrokerAcquisition.Step;
import com.mikhail.common.events.BrokerImportV1;
import com.mikhail.events.*;
import com.mikhail.portfolio.events.BrokerImportInbox;
import com.sun.net.httpserver.HttpServer;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
@Timeout(90)
class BrokerAcquisitionIntegrationTest {
    private static final String SECRET="e53-fake-credential-scan-marker";
    private static final String CURSOR="  e53-opaque-+/= ?\tя  ";
    private static final String EXT="e53-external-ref-marker";
    private static final String RAW_MARKER="e53-additive-raw-marker";
    private static final String ORIGIN="https://portfolio.fixture.invalid";
    private static final ObjectMapper JSON=JsonMapper.builder().build();
    private static final Instant FROM=Instant.parse("2026-01-02T03:04:05.123456789Z"), TO=FROM.plusSeconds(60);
    private static final BrokerAcquisition.Query QUERY=new BrokerAcquisition.Query(FROM,TO,3,"e53-filter-marker",List.of("REVERSAL"),
            null,false,null,true);
    private static final String EMPTY_END="{ \"hasNext\":false, \"items\":[] }";
    private static final String ITEM="""
            {"id":"same-id","payment":{"currency":"rub","units":"9007199254740993","nano":-7},
             "date":"2026-01-02T03:04:05.000000001Z","commission":null,"parentOperationId":"parent",
             "unknown":{"value":0.0000000000000000000012300,"marker":"%s"}}
            """.formatted(RAW_MARKER).strip();

    @Container static final PostgreSQLContainer<?> PORTFOLIO=new PostgreSQLContainer<>("postgres:17-alpine")
            .withInitScript("tracked-snapshot-roles.sql");
    @Container static final PostgreSQLContainer<?> BROKER=new PostgreSQLContainer<>("postgres:17-alpine")
            .withInitScript("broker-authority-vault-fixture.sql");
    @Container static final PostgreSQLContainer<?> AUTH=new PostgreSQLContainer<>("postgres:17-alpine");
    @Container static final KafkaContainer KAFKA=new KafkaContainer("apache/kafka:4.1.2");
    @TempDir static Path certificates;
    static JdbcClient portfolioAdmin,brokerAdmin,authAdmin;
    static DriverManagerDataSource portfolioDs,brokerDs,authDs;

    @BeforeAll static void setup() throws Exception {
        var portfolio=admin(PORTFOLIO); var broker=admin(BROKER); var auth=admin(AUTH);
        portfolioAdmin=JdbcClient.create(portfolio); brokerAdmin=JdbcClient.create(broker); authAdmin=JdbcClient.create(auth);
        Flyway.configure().dataSource(portfolio).locations("classpath:db/migration","classpath:db/roles").load().migrate();
        Flyway.configure().dataSource(broker).defaultSchema("broker_sync")
                .locations("classpath:db/broker/migration","classpath:db/broker/roles").load().migrate();
        new ResourceDatabasePopulator(new ClassPathResource("broker-authority.sql"),new ClassPathResource("broker-authority-e53.sql")).execute(auth);
        authAdmin.sql("CREATE ROLE authority_runtime NOLOGIN").update();
        authAdmin.sql("GRANT USAGE ON SCHEMA broker_authority TO authority_runtime").update();
        authAdmin.sql("GRANT SELECT, INSERT, UPDATE ON broker_authority.connection TO authority_runtime").update();
        authAdmin.sql("GRANT SELECT, INSERT ON broker_authority.read_grant, broker_authority.import_grant TO authority_runtime").update();
        authAdmin.sql("GRANT SELECT ON broker_authority.continuity_evidence TO authority_runtime").update();
        portfolioDs=runtime(PORTFOLIO,portfolioAdmin,"portfolio_runtime");
        brokerDs=runtime(BROKER,brokerAdmin,"broker_runtime");
        authDs=runtime(AUTH,authAdmin,"authority_runtime");
        try (var admin=Admin.create(Map.of("bootstrap.servers",KAFKA.getBootstrapServers()))) {
            var topics=List.of(BrokerImportV1.PAGE,BrokerImportV1.TERMINAL,BrokerImportV1.CONFLICT,BrokerImportV1.ACK);
            admin.createTopics(topics.stream().flatMap(t -> java.util.stream.Stream.of(t,t+".dlq"))
                    .map(t -> new NewTopic(t,1,(short) 1)).toList()).all().get(15,TimeUnit.SECONDS);
        }
        var keytool=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool");
        Files.writeString(certificates.resolve("pass"),"temporary-e53-fixture-password");
        for (String id : List.of("portfolio","broker","deposit")) {
            var store=certificates.resolve(id+".p12").toString();
            keytool(keytool,"-genkeypair","-alias",id,"-keyalg","EC","-groupname","secp256r1","-dname","CN="+id,
                    "-ext","SAN=ip:127.0.0.1","-validity","1","-storetype","PKCS12","-keystore",store,"-noprompt");
            keytool(keytool,"-exportcert","-alias",id,"-keystore",store,"-file",certificates.resolve(id+".cer").toString());
        }
        brokerAdmin.sql("""
                CREATE FUNCTION broker_sync.e53_fault() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER AS $$
                DECLARE gate BIGINT;
                BEGIN
                    SELECT gate_key INTO gate FROM broker_sync.e53_faults f WHERE f.account=NEW.partition_key AND f.topic=NEW.topic;
                    IF FOUND THEN
                        IF gate IS NULL THEN RAISE EXCEPTION 'synthetic write fault' USING ERRCODE='23514'; END IF;
                        PERFORM pg_advisory_xact_lock(gate);
                    END IF;
                    RETURN NEW;
                END $$
                """).update();
        brokerAdmin.sql("CREATE TABLE broker_sync.e53_faults(account text,topic text,gate_key bigint,PRIMARY KEY(account,topic))").update();
        brokerAdmin.sql("CREATE TRIGGER e53_fault BEFORE INSERT ON broker_sync.outbox FOR EACH ROW EXECUTE FUNCTION broker_sync.e53_fault()").update();
    }

    @Test void reconciliationDistinguishesUnprovedCutExactMatchAndMismatch() throws Exception {
        try (var x=new Fixture(false)) {
            var raw=cashItem("reconcile-fixture",250_000_000,false);
            x.statement(raw,UUID.randomUUID(),1,"BOOK",LocalDate.of(2026,1,2),"12.25");
            x.source.set((body,n) -> Reply.ok(ending(raw)));
            var close=Instant.parse("2026-01-02T20:59:59.999999999Z");
            var query=new BrokerAcquisition.Query(FROM,close,100,null,null,null,false,false,false);
            var initial=x.trustedLedgerImport(query);
            assertEquals("partial",initial.status()); assertEquals("coverage_unproved",initial.reason());
            assertEquals(1,initial.applied());
            x.snapshot(close.minusNanos(1),"12.25",true);
            var wrongTime=x.connections().reconcileImport(x.owner,x.account,x.run);
            assertEquals("cut_unproved",wrongTime.reason()); assertEquals(0,wrongTime.reconciliation().compared());
            x.snapshot(close,"12.250",true);
            var match=x.connections().reconcileImport(x.owner,x.account,x.run);
            assertEquals("success",match.status(),() -> "reason="+match.reason()+", report="+match.reconciliation()); assertEquals(1,match.reconciliation().compared());
            assertNotNull(match.reconciliation().lastSuccess());
            x.snapshot(close,"12.26",true);
            var conflict=x.connections().reconcileImport(x.owner,x.account,x.run);
            assertEquals("partial",conflict.status()); assertEquals("balance_mismatch",conflict.reason());
            assertEquals(1,conflict.reconciliation().mismatches());
            assertEquals(match.reconciliation().lastSuccess(),conflict.reconciliation().lastSuccess());
            assertNull(x.connections().reconcileImport(x.owner+1,x.account,x.run));
            System.out.println("E5_RECONCILE_OK no coverage/unequal cut blocked, exact=success, cent mismatch=conflict");
        }
    }

    @Test void intradaySourceCutDoesNotCertifyAnEndOfDayLedger() throws Exception {
        try (var x=new Fixture(false)) {
            var raw=cashItem("intraday-cut-fixture",250_000_000,false);
            x.statement(raw,UUID.randomUUID(),1,"BOOK",LocalDate.of(2026,1,2),"12.25");
            x.source.set((body,n) -> Reply.ok(ending(raw)));
            var reviewed=x.trustedLedgerImport(QUERY);
            assertEquals(1,reviewed.applied(),"Fixture must have a proven day-level effect");
            x.snapshot(TO,"12.25",true);
            var result=x.connections().reconcileImport(x.owner,x.account,x.run);
            assertEquals("partial",result.status(),"An intraday instant cannot verify a day-level ledger");
            assertEquals("cut_unproved",result.reason());
            assertEquals(0,result.reconciliation().compared());
            assertNull(result.reconciliation().lastSuccess());
        }
    }

    @Test void reconnectImportsTheSelectedSourceWithoutWritingTheOldJournal() throws Exception {
        try (var x=new Fixture(false)) {
            var oldItem=cashItem("legacy-operation",250_000_000,false);
            x.source.set((body,n) -> Reply.ok(ending(oldItem)));
            x.trustedLedgerImport(QUERY);
            var old=x.run;
            assertEquals("12.25",x.connections().legacyHistory(x.owner,x.account,0,25).items().getFirst().paymentAmount());
            x.requests.clear();
            UUID oldSelection=x.connections().sourceSelection(x.owner,x.account);
            x.reconnectSnapshot("another-source");
            assertNull(x.connections().advanceOwnerImport(x.owner,x.account,old));
            assertNull(x.connections().requestOwnerImport(x.owner,x.account,QUERY,oldSelection));
            assertTrue(x.connections().sourceHistory(x.owner,x.account,0,25).items().isEmpty());
            assertNull(x.connections().sourceHistory(x.owner+1,x.account,0,25));
            var item=cashItem("new-source-operation",500_000_000,false);
            x.source.set((body,n) -> Reply.ok(ending(item)));
            UUID observation=null;
            for (int repeat=0;repeat<2;repeat++) {
                var started=x.connections().requestOwnerImport(x.owner,x.account,QUERY);
                assertNotNull(started,"The current source must be readable without continuity proof");
                x.run=started.runId();
                assertNotEquals(old,x.run);
                x.connections().advanceOwnerImport(x.owner,x.account,x.run);
                x.exchangeKafka(true);
                var done=x.connections().advanceOwnerImport(x.owner,x.account,x.run);
                assertEquals("success",done.status());
                assertNull(done.reason());
                assertEquals("closed",done.stage());
                assertNotNull(done.lastSynchronization());
                var rows=x.connections().sourceHistory(x.owner,x.account,0,25).items();
                assertEquals(1,rows.size());
                if (observation!=null) assertEquals(observation,rows.getFirst().id());
                observation=rows.getFirst().id();
                assertEquals("12.5",rows.getFirst().paymentAmount());
                assertFalse(rows.getFirst().applied());
                assertEquals(0,x.ledgerEffects());
            }
            assertEquals(List.of("another-source","another-source"),x.requests.stream().map(r -> r.path("accountId").asText()).toList());
            x.reconnectSnapshot("another-source");
            assertEquals(observation,x.connections().sourceHistory(x.owner,x.account,0,25).items().getFirst().id());
            x.reconnectSnapshot(EXT);
            assertTrue(x.connections().sourceHistory(x.owner,x.account,0,25).items().isEmpty());
            assertTrue(x.connections().revoke(x.owner,x.account));
            assertNull(x.connections().sourceHistory(x.owner,x.account,0,25));
            assertEquals("12.25",x.connections().legacyHistory(x.owner,x.account,0,25).items().getFirst().paymentAmount());
            assertNull(x.connections().legacyHistory(x.owner+1,x.account,0,25));
        }
    }

    @org.junit.jupiter.api.Timeout(240)
    @Test void sourceHistoryIsCompletePagedAndCalendarUsesMoscowDatesWithoutPosting() throws Exception {
        try (var x=new Fixture(false)) {
            var query=new BrokerAcquisition.Query(Instant.parse("2026-01-01T00:00:00Z"),
                    Instant.parse("2026-12-17T00:00:00Z"),100,null,null,null,false,false,false);
            x.source.set((body,n) -> Reply.ok(syntheticHistoryPage(n%7)));
            long effects=portfolioAdmin.sql("SELECT count(*) FROM ledger_operation").query(Long.class).single();
            for (int repeat=0;repeat<2;repeat++) {
                var started=x.connections().requestOwnerImport(x.owner,x.account,query);
                assertNotNull(started); x.run=started.runId();
                for (int page=0;page<7;page++) x.connections().advanceOwnerImport(x.owner,x.account,x.run);
                x.exchangeKafka(false);
                BrokerConnections.ImportView done=null;
                for (int attempt=0;attempt<40;attempt++) {
                    done=x.connections().advanceOwnerImport(x.owner,x.account,x.run);
                    if (!"running".equals(done.status())) break;
                    Thread.sleep(done.retryable()?1100:20);
                }
                assertNotNull(done); assertEquals("success",done.status(),"run did not close: "+done); assertNull(done.reason());
                assertEquals(604,done.observed()); assertEquals(7,done.received()); assertNotNull(done.lastSynchronization());
                assertEquals(604,x.connections().sourceHistory(x.owner,x.account,0,100).total());
            }
            // Existing rows retain the old transport outcome; the source-only API derives the successful saved scan.
            portfolioAdmin.sql("UPDATE broker_import_run SET status='partial',reason='observations_need_adjudication' WHERE run_id=:run")
                    .param("run",x.run).update();
            assertEquals("success",x.connections().sourceImport(x.owner,x.account).status());
            assertEquals(604,portfolioAdmin.sql("SELECT count(*) FROM broker_source_observation WHERE account_id=:account")
                    .param("account",x.account).query(Integer.class).single(),"Changed transport cursors do not create economic duplicates");

            var first=x.connections().sourceHistory(x.owner,x.account,0,100);
            assertEquals(604,first.total()); assertEquals(526,first.executed()); assertEquals(78,first.canceled());
            assertEquals(100,first.items().size()); assertTrue(first.hasMore());
            var last=x.connections().sourceHistory(x.owner,x.account,600,100);
            assertEquals(4,last.items().size()); assertFalse(last.hasMore());
            var dividends=x.connections().sourceHistory(x.owner,x.account,0,100,
                    new BrokerImportInbox.HistoryFilter(null,null,"OPERATION_TYPE_DIVIDEND",null,null));
            assertEquals(42,dividends.filtered()); assertEquals(604,dividends.total());
            assertEquals(84,x.connections().sourceHistory(x.owner,x.account,0,100,
                    new BrokerImportInbox.HistoryFilter(null,null,null,"DIV",null)).filtered());
            assertEquals(78,x.connections().sourceHistory(x.owner,x.account,0,100,
                    new BrokerImportInbox.HistoryFilter(null,null,null,null,"OPERATION_STATE_CANCELED")).filtered());
            var calendar=x.connections().sourceCalendar(x.owner,x.account,java.time.YearMonth.of(2026,12));
            assertEquals(121,calendar.payments().size()); assertEquals(42,calendar.taxes().size());
            assertTrue(calendar.payments().stream().filter(p -> p.type().equals("OPERATION_TYPE_COUPON"))
                    .allMatch(p -> p.day().equals("2026-12-16")));
            assertTrue(calendar.payments().stream().filter(p -> p.type().equals("OPERATION_TYPE_DIVIDEND"))
                    .allMatch(p -> p.day().equals("2026-12-15")));
            assertCalendarTotal(calendar,"OPERATION_TYPE_DIVIDEND","RUB",new java.math.BigDecimal("10.25").multiply(java.math.BigDecimal.valueOf(42)));
            assertCalendarTotal(calendar,"OPERATION_TYPE_COUPON","RUB",new java.math.BigDecimal("20.50").multiply(java.math.BigDecimal.valueOf(79)));
            assertCalendarTotal(calendar,"OPERATION_TYPE_DIVIDEND_TAX","RUB",new java.math.BigDecimal("-1.33").multiply(java.math.BigDecimal.valueOf(42)));
            assertAllHistoryTaxTotal(calendar,"RUB",new java.math.BigDecimal("-1.33").multiply(java.math.BigDecimal.valueOf(42)));
            assertEquals(1,calendar.allHistoryTaxTotals().size());
            assertEquals(effects,portfolioAdmin.sql("SELECT count(*) FROM ledger_operation").query(Long.class).single());

            var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                    new BrokerConnectionsController(new org.springframework.beans.factory.support.StaticListableBeanFactory(
                            Map.of("connections",x.connections())).getBeanProvider(BrokerConnections.class)))
                    .setCustomArgumentResolvers(new org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver()).build();
            var security=org.springframework.security.core.context.SecurityContextHolder.getContext();
            try {
                security.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        new com.mikhail.portfolio.security.SessionUser(x.owner,"fixture@invalid","unused"),null,List.of()));
                String base="/api/broker-connections/"+x.account+"/history";
                mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(base)
                                .param("offset","600").param("limit","100"))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.total").value(604))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.items.length()").value(4));
                var sameDay = calendar.payments().stream().filter(p -> p.type().equals("OPERATION_TYPE_DIVIDEND"))
                        .limit(2).toList();
                assertEquals(2, sameDay.size());
                assertEquals(sameDay.get(0).ticker(), sameDay.get(1).ticker());
                for (var payout : sameDay) {
                    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(base)
                                    .param("operationId", payout.id().toString()))
                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.filtered").value(1))
                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.items.length()").value(1))
                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.items[0].id").value(payout.id().toString()));
                }
                mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(base).param("calendar","true"))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.month").exists())
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.payments").isArray());
                mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(base).param("month","2026-12"))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.payments.length()").value(121))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.taxes.length()").value(42))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.allHistoryTaxTotals.length()").value(1))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.allHistoryTaxTotals[0].currency").value("RUB"))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.allHistoryTaxTotals[0].amount").value("-55.86"));
                mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(base)
                                .param("type","OPERATION_TYPE_DIVIDEND").param("from","2026-12-15").param("to","2026-12-15"))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.filtered").value(42));
                assertEquals(400,mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(base)
                        .param("month","not-a-month")).andReturn().getResponse().getStatus());
                security.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        new com.mikhail.portfolio.security.SessionUser(x.owner+1,"other@invalid","unused"),null,List.of()));
                assertEquals(404,mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(base)
                        .param("month","2026-12")).andReturn().getResponse().getStatus());
            } finally { org.springframework.security.core.context.SecurityContextHolder.clearContext(); }

            x.source.set((body,n) -> Reply.ok(EMPTY_END));
            var empty=x.connections().requestOwnerImport(x.owner,x.account,query); x.run=empty.runId();
            x.connections().advanceOwnerImport(x.owner,x.account,x.run); x.exchangeKafka(false);
            empty=x.connections().advanceOwnerImport(x.owner,x.account,x.run);
            for (int attempt=0;attempt<40 && "running".equals(empty.status());attempt++) {
                Thread.sleep(empty.retryable()?1100:20);
                empty=x.connections().advanceOwnerImport(x.owner,x.account,x.run);
            }
            assertEquals("success",empty.status()); assertEquals(0,empty.observed());
            assertEquals(604,x.connections().sourceHistory(x.owner,x.account,0,1).total());
        }
    }

    private static void assertCalendarTotal(BrokerImportInbox.SourceCalendar calendar,String type,String currency,
                                            java.math.BigDecimal expected) {
        var actual=calendar.totals().stream().filter(t -> t.type().equals(type) && t.currency().equals(currency))
                .findFirst().orElseThrow();
        assertEquals(0,expected.compareTo(new java.math.BigDecimal(actual.amount())));
    }

    private static void assertAllHistoryTaxTotal(BrokerImportInbox.SourceCalendar calendar,String currency,
                                                 java.math.BigDecimal expected) {
        var actual=calendar.allHistoryTaxTotals().stream()
                .filter(t -> t.type().equals("OPERATION_TYPE_DIVIDEND_TAX") && t.currency().equals(currency))
                .findFirst().orElseThrow();
        assertEquals(0,expected.compareTo(new java.math.BigDecimal(actual.amount())));
    }

    @Test void sourceCalendarSeparatesMonthlyAndAllHistoryDividendTaxesByCurrencyAndSource() throws Exception {
        try (var x=new Fixture(true)) {
            var beforeImport=x.connections().sourceCalendar(x.owner,x.account,java.time.YearMonth.of(2026,12));
            assertNotNull(beforeImport);
            assertNull(beforeImport.lastSynchronization());
            assertTrue(beforeImport.allHistoryTaxTotals().isEmpty());
            assertTrue(beforeImport.totals().isEmpty());

            var query=new BrokerAcquisition.Query(Instant.parse("2026-10-01T00:00:00Z"),
                    Instant.parse("2026-12-31T23:59:59Z"),100,null,null,null,false,false,false);
            var response=JSON.createObjectNode();
            response.put("hasNext",false);
            var items=response.putArray("items");
            addTaxItem(items,"tax-nov-rub-1","c1","2026-11-10T10:00:00Z","OPERATION_STATE_EXECUTED","rub",-12,-500_000_000);
            addTaxItem(items,"tax-nov-usd-1","c1","2026-11-12T10:00:00Z","OPERATION_STATE_EXECUTED","usd",-2,-250_000_000);
            addTaxItem(items,"tax-dec-rub-1","c1","2026-12-05T10:00:00Z","OPERATION_STATE_EXECUTED","rub",-30,-100_000_000);
            // Exact same economic fact with a different cursor must not double-count.
            addTaxItem(items,"tax-dec-rub-1","c2","2026-12-05T10:00:00Z","OPERATION_STATE_EXECUTED","rub",-30,-100_000_000);
            // Canceled tax must not be counted in either monthly or all-history totals.
            addTaxItem(items,"tax-dec-rub-canceled","c1","2026-12-06T10:00:00Z","OPERATION_STATE_CANCELED","rub",-99,0);
            // Dividend in December must not be reduced by tax.
            var div=items.addObject().put("id","div-dec-rub").put("cursor","c1").put("type","OPERATION_TYPE_DIVIDEND")
                    .put("state","OPERATION_STATE_EXECUTED").put("date","2026-12-05T09:00:00Z").put("ticker","DIV");
            div.putObject("payment").put("currency","rub").put("units","100").put("nano",0);
            var payload=JSON.writeValueAsString(response);
            x.source.set((body,n) -> Reply.ok(payload));

            var started=x.connections().requestOwnerImport(x.owner,x.account,query);
            assertNotNull(started); x.run=started.runId();
            x.connections().advanceOwnerImport(x.owner,x.account,x.run);
            x.exchangeKafka(false);
            BrokerConnections.ImportView done=null;
            for (int attempt=0;attempt<40;attempt++) {
                done=x.connections().advanceOwnerImport(x.owner,x.account,x.run);
                if (!"running".equals(done.status())) break;
                Thread.sleep(done.retryable()?1100:20);
            }
            assertNotNull(done); assertEquals("success",done.status());

            // Insert a tax row under another source_ref for the same account; it must not leak.
            var foreignNode=JSON.createObjectNode()
                    .put("id","tax-other-source").put("type","OPERATION_TYPE_DIVIDEND_TAX")
                    .put("state","OPERATION_STATE_EXECUTED").put("date","2026-12-10T10:00:00Z");
            foreignNode.putObject("payment").put("currency","rub").put("units","-500").put("nano",0);
            byte[] foreignSourceBytes=JSON.writeValueAsBytes(foreignNode);
            String foreignDigest=java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(foreignSourceBytes));
            portfolioAdmin.sql("""
                    INSERT INTO broker_source_observation(id,account_id,environment,source_ref,evidence_digest,first_run,payload)
                    VALUES (:id,:account,'SANDBOX','different-source-ref',:digest,:run,:payload)
                    """).param("id",UUID.randomUUID()).param("account",x.account).param("digest",foreignDigest)
                    .param("run",x.run).param("payload",foreignSourceBytes).update();

            // Insert a tax row on another account belonging to the same owner; it must not leak.
            try (var other=new Fixture(true)) {
                var otherNode=JSON.createObjectNode()
                        .put("id","tax-other-account").put("type","OPERATION_TYPE_DIVIDEND_TAX")
                        .put("state","OPERATION_STATE_EXECUTED").put("date","2026-12-10T10:00:00Z");
                otherNode.putObject("payment").put("currency","usd").put("units","-777").put("nano",0);
                byte[] otherAccountBytes=JSON.writeValueAsBytes(otherNode);
                String otherDigest=java.util.HexFormat.of().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256").digest(otherAccountBytes));
                var otherStart=other.connections().requestOwnerImport(other.owner,other.account,query);
                assertNotNull(otherStart);
                portfolioAdmin.sql("""
                        INSERT INTO broker_source_observation(id,account_id,environment,source_ref,evidence_digest,first_run,payload)
                        VALUES (:id,:account,'SANDBOX',:ref,:digest,:run,:payload)
                        """).param("id",UUID.randomUUID()).param("account",other.account).param("ref",EXT)
                        .param("digest",otherDigest).param("run",otherStart.runId()).param("payload",otherAccountBytes).update();

                var dec=x.connections().sourceCalendar(x.owner,x.account,java.time.YearMonth.of(2026,12));
                var nov=x.connections().sourceCalendar(x.owner,x.account,java.time.YearMonth.of(2026,11));
                var oct=x.connections().sourceCalendar(x.owner,x.account,java.time.YearMonth.of(2026,10));

                assertCalendarTotal(dec,"OPERATION_TYPE_DIVIDEND","RUB",new java.math.BigDecimal("100"));
                assertCalendarTotal(dec,"OPERATION_TYPE_DIVIDEND_TAX","RUB",new java.math.BigDecimal("-30.1"));
                assertTrue(dec.totals().stream().noneMatch(t -> "OPERATION_TYPE_DIVIDEND_TAX".equals(t.type()) && "USD".equals(t.currency())));
                assertEquals(2,dec.allHistoryTaxTotals().size());
                assertAllHistoryTaxTotal(dec,"RUB",new java.math.BigDecimal("-42.6"));
                assertAllHistoryTaxTotal(dec,"USD",new java.math.BigDecimal("-2.25"));

                assertCalendarTotal(nov,"OPERATION_TYPE_DIVIDEND_TAX","RUB",new java.math.BigDecimal("-12.5"));
                assertCalendarTotal(nov,"OPERATION_TYPE_DIVIDEND_TAX","USD",new java.math.BigDecimal("-2.25"));
                assertEquals(dec.allHistoryTaxTotals(),nov.allHistoryTaxTotals());

                assertTrue(oct.totals().isEmpty());
                assertEquals(dec.allHistoryTaxTotals(),oct.allHistoryTaxTotals());

                var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                        new BrokerConnectionsController(new org.springframework.beans.factory.support.StaticListableBeanFactory(
                                Map.of("connections",x.connections())).getBeanProvider(BrokerConnections.class)))
                        .setCustomArgumentResolvers(new org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver()).build();
                var security=org.springframework.security.core.context.SecurityContextHolder.getContext();
                try {
                    security.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                            new com.mikhail.portfolio.security.SessionUser(x.owner,"fixture@invalid","unused"),null,List.of()));
                    String base="/api/broker-connections/"+x.account+"/history";
                    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(base)
                                    .param("calendar","true").param("month","2026-10"))
                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.totals.length()").value(0))
                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.allHistoryTaxTotals.length()").value(2))
                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.allHistoryTaxTotals[0].currency").value("RUB"))
                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.allHistoryTaxTotals[0].amount").value("-42.6"))
                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.allHistoryTaxTotals[1].currency").value("USD"))
                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.allHistoryTaxTotals[1].amount").value("-2.25"));
                    security.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                            new com.mikhail.portfolio.security.SessionUser(other.owner,"other@invalid","unused"),null,List.of()));
                    assertEquals(404,mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(base)
                            .param("calendar","true").param("month","2026-12")).andReturn().getResponse().getStatus());
                } finally { org.springframework.security.core.context.SecurityContextHolder.clearContext(); }
            }
        }
    }

    private static void addTaxItem(tools.jackson.databind.node.ArrayNode items,String id,String cursor,String date,
                                   String state,String currency,long units,int nano) {
        var item=items.addObject().put("id",id).put("cursor",cursor).put("type","OPERATION_TYPE_DIVIDEND_TAX")
                .put("state",state).put("date",date).put("ticker","DIV").put("instrumentName","Synthetic dividend share");
        item.putObject("payment").put("currency",currency).put("units",Long.toString(units)).put("nano",nano);
    }

    private static String syntheticHistoryPage(int page) {
        var response=JSON.createObjectNode(); response.put("hasNext",page<6);
        if (page<6) response.put("nextCursor","transport-page-"+(page+1));
        var items=response.putArray("items");
        int from=page*100,to=Math.min(604,from+100);
        for (int i=from;i<to;i++) {
            var item=items.addObject().put("id","economic-operation-"+i).put("cursor","transport-cursor-"+page);
            boolean canceled=i<78;
            item.put("state",canceled ? "OPERATION_STATE_CANCELED" : "OPERATION_STATE_EXECUTED");
            int executed=i-78;
            String type=canceled || executed<0 || executed>=163 ? "OPERATION_TYPE_BUY" : executed<42 ? "OPERATION_TYPE_DIVIDEND"
                    : executed<121 ? "OPERATION_TYPE_COUPON" : "OPERATION_TYPE_DIVIDEND_TAX";
            item.put("type",type);
            String date=switch (type) {
                case "OPERATION_TYPE_DIVIDEND","OPERATION_TYPE_DIVIDEND_TAX" -> "2026-12-15T20:30:00Z";
                case "OPERATION_TYPE_COUPON" -> "2026-12-15T21:30:00Z";
                default -> "2026-01-02T03:04:05Z";
            };
            item.put("date",date);
            if (type.equals("OPERATION_TYPE_BUY")) {
                item.put("ticker","SHARE").put("instrumentName","Synthetic share").put("quantity","1");
                item.putObject("price").put("currency","rub").put("units","100");
            } else {
                item.put("ticker",type.equals("OPERATION_TYPE_COUPON") ? "BOND" : "DIV")
                        .put("instrumentName",type.equals("OPERATION_TYPE_COUPON") ? "Synthetic bond" : "Synthetic dividend share");
            }
            String amount=switch (type) {
                case "OPERATION_TYPE_DIVIDEND" -> "10.25"; case "OPERATION_TYPE_COUPON" -> "20.50";
                case "OPERATION_TYPE_DIVIDEND_TAX" -> "-1.33"; default -> "-100";
            };
            var money=new java.math.BigDecimal(amount);
            var payment=item.putObject("payment").put("currency","rub");
            payment.put("units",Long.toString(money.longValue()));
            payment.put("nano",money.remainder(java.math.BigDecimal.ONE).movePointRight(9).intValue());
        }
        return JSON.writeValueAsString(response);
    }
    @Test void sourceFailureIsNotReportedAsSuccessfulSynchronization() throws Exception {
        try (var x=new Fixture(false)) {
            x.source.set((body,n) -> Reply.ok(page(CURSOR,ITEM)));
            var started=x.connections().requestOwnerImport(x.owner,x.account,QUERY); x.run=started.runId();
            x.connections().advanceOwnerImport(x.owner,x.account,x.run);
            var failed=x.connections().advanceOwnerImport(x.owner,x.account,x.run);
            assertNotEquals("success",failed.status());
            assertEquals("cursor_cycle",failed.reason());
            assertNull(failed.lastSynchronization());
        }
    }

    @Test void ownerCanResumeTheSameRunFromTheHttpContract() throws Exception {
        try (var x=new Fixture()) {
            var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                    new BrokerConnectionsController(new org.springframework.beans.factory.support.StaticListableBeanFactory(
                            Map.of("connections",x.connections())).getBeanProvider(BrokerConnections.class)))
                    .setCustomArgumentResolvers(new org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver()).build();
            String base="/api/broker-connections/"+x.account+"/imports";
            var request=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(base)
                    .contentType("application/json").content("{\"from\":\"2026-01-02T03:04:05Z\",\"to\":\"2026-01-02T03:05:05Z\"}");
            var user=new com.mikhail.portfolio.security.SessionUser(x.owner,"fixture@invalid","unused");
            var security=org.springframework.security.core.context.SecurityContextHolder.getContext();
            security.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(user,null,List.of()));
            try {
                var first=mvc.perform(request).andReturn().getResponse();
                assertEquals(200,first.getStatus(),"Owner import route is not wired");
                String run=JSON.readTree(first.getContentAsString()).path("runId").asText();
                assertFalse(run.isBlank());
                var repeated=mvc.perform(request).andReturn().getResponse();
                assertEquals(run,JSON.readTree(repeated.getContentAsString()).path("runId").asText());
                var tick=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(base+"/"+run+"/advance");
                x.source.set((body,n) -> Reply.ok(n==0 ? page(CURSOR,"") : EMPTY_END));
                assertEquals(200,mvc.perform(tick).andReturn().getResponse().getStatus());
                x.restartBroker();
                assertEquals(200,mvc.perform(tick).andReturn().getResponse().getStatus());
                assertEquals(2,x.hits.get());
                assertEquals(CURSOR,x.requests.get(1).path("cursor").asText());
                x.run=UUID.fromString(run); x.exchangeKafka(false);
                mvc.perform(tick).andReturn(); // one bounded review page per call
                var advanced=mvc.perform(tick).andReturn().getResponse();
                assertEquals(200,advanced.getStatus());
                var view=JSON.readTree(advanced.getContentAsString());
                assertEquals("success",view.path("status").asText());
                assertEquals(2,view.path("fetched").asInt());
                assertEquals(2,view.path("received").asInt());
                assertEquals(0,view.path("applied").asInt());
                assertFalse(advanced.getContentAsString().contains(CURSOR));
                security.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        new com.mikhail.portfolio.security.SessionUser(x.owner+1,"other@invalid","unused"),null,List.of()));
                assertEquals(404,mvc.perform(tick).andReturn().getResponse().getStatus());
                assertEquals(2,x.hits.get());
            } finally { org.springframework.security.core.context.SecurityContextHolder.clearContext(); }
        }
    }

    @Test void ownerCanInspectImportedObservationsWithoutPostingThem() throws Exception {
        try (var x=new Fixture()) {
            var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                    new BrokerConnectionsController(new org.springframework.beans.factory.support.StaticListableBeanFactory(
                            Map.of("connections",x.connections())).getBeanProvider(BrokerConnections.class)))
                    .setCustomArgumentResolvers(new org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver()).build();
            String first=cashItem("private-source-id",250_000_000,false);
            x.source.set((body,n) -> Reply.ok(ending(first+","+ITEM)));
            assertEquals(Step.COMPLETE,x.advance()); x.exchangeKafka(false);
            assertTrue(x.connections().transferImportEvidence(x.owner,x.account,x.run,1));
            assertEquals(2,x.connections().adjudicateImportPage(x.owner,x.account,x.run,1).orElseThrow().pending());
            String path="/api/broker-connections/"+x.account+"/imports/"+x.run+"/observations";
            var get=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path).param("limit","1");
            var security=org.springframework.security.core.context.SecurityContextHolder.getContext();
            try {
                security.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        new com.mikhail.portfolio.security.SessionUser(x.owner,"fixture@invalid","unused"),null,List.of()));
                var response=mvc.perform(get).andReturn().getResponse();
                assertEquals(200,response.getStatus(),"Saved source observations are not accessible to the owner");
                var body=JSON.readTree(response.getContentAsString());
                assertEquals(1,body.path("items").size()); assertTrue(body.path("hasMore").asBoolean());
                var next=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path)
                        .param("offset","1").param("limit","1")).andReturn().getResponse();
                assertEquals(200,next.getStatus());
                var nextBody=JSON.readTree(next.getContentAsString());
                assertEquals(1,nextBody.path("items").size()); assertFalse(nextBody.path("hasMore").asBoolean());
                var rows=List.of(body.path("items").get(0),nextBody.path("items").get(0));
                assertNotEquals(rows.get(0).path("id"),rows.get(1).path("id"));
                var cash=rows.stream().filter(row -> row.path("type").asText().equals("OPERATION_TYPE_INPUT")).findFirst().orElseThrow();
                assertEquals("12.25",cash.path("paymentAmount").asText());
                assertEquals("RUB",cash.path("paymentCurrency").asText());
                assertEquals("OPERATION_STATE_EXECUTED",cash.path("sourceStatus").asText());
                assertFalse(cash.path("applied").asBoolean(true));
                assertFalse((response.getContentAsString()+next.getContentAsString()).contains("private-source-id"));
                assertFalse((response.getContentAsString()+next.getContentAsString()).contains(RAW_MARKER));
                assertEquals("no-store",response.getHeader("Cache-Control"));
                assertEquals(400,mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path)
                        .param("limit","101")).andReturn().getResponse().getStatus());
                security.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        new com.mikhail.portfolio.security.SessionUser(x.owner+1,"other@invalid","unused"),null,List.of()));
                assertEquals(404,mvc.perform(get).andReturn().getResponse().getStatus());
                assertEquals(0,x.ledgerEffects()); assertEquals(1,x.hits.get());
            } finally { org.springframework.security.core.context.SecurityContextHolder.clearContext(); }
        }
    }

    @Test void postingRequiresIndependentBookingAndIdentityProof() throws Exception {
        try (var x=new Fixture()) {
            var day=LocalDate.of(2026,1,6);
            var movement=UUID.randomUUID();
            String first=cashItem("changing-id",250_000_000,false);
            x.source.set((body,n) -> Reply.ok(ending(first)));
            assertEquals(Step.COMPLETE,x.advance()); x.exchangeKafka(false);
            assertTrue(x.connections().transferImportEvidence(x.owner,x.account,x.run,1));
            assertEquals(1,x.connections().adjudicateImportPage(x.owner,x.account,x.run,1).orElseThrow().pending());
            assertEquals(0,x.ledgerEffects(),"Cursor date alone cannot book cash");
            assertFalse(x.connections().adjudicateImportPage(x.owner+1,x.account,x.run,1).isPresent());
            x.statement(first,movement,1,"BOOK",day,"12.25");
            assertEquals(1,x.connections().adjudicateImportPage(x.owner,x.account,x.run,1).orElseThrow().applied());
            assertEquals(1,x.connections().adjudicateImportPage(x.owner,x.account,x.run,1).orElseThrow().applied());
            assertEquals(1,x.ledgerEffects()); assertEquals("12.25",x.cash(day)); assertNull(x.cash(day.minusDays(1)));
            x.flushAppliedAck(); assertEquals(1,x.progress().applied());

            String alias=cashItem("new-external-id",250_000_000,false);
            String independent=cashItem("looks-the-same",250_000_000,false);
            x.statement(alias,movement,1,"BOOK",day,"12.25");
            x.statement(independent,UUID.randomUUID(),1,"BOOK",day,"12.25");
            x.applyHistory(ending(alias+","+independent),2,0);
            assertEquals("24.5",x.cash(day));
            assertEquals(2,x.cashRevisions());

            String altered=cashItem("another-id",500_000_000,false);
            x.statement(altered,movement,2,"BOOK",day.plusDays(1),"12.5");
            x.applyHistory(ending(altered),1,0);
            assertEquals("12.25",x.cash(day)); assertEquals("24.75",x.cash(day.plusDays(1)));
            String canceled=cashItem("cancel-id",500_000_000,true);
            x.statement(canceled,movement,3,"CANCEL",day.plusDays(1),"12.5");
            x.applyHistory(ending(canceled),1,0);
            assertEquals("12.25",x.cash(day.plusDays(1))); assertEquals(4,x.cashRevisions());
            x.applyHistory(EMPTY_END,0,0);
            assertEquals("12.25",x.cash(day.plusDays(1))); assertEquals(4,x.cashRevisions());
            assertEquals(5,portfolioAdmin.sql("SELECT count(*) FROM ledger_broker_observation o JOIN account_ledger l ON l.id=o.ledger_id WHERE l.account_id=:account AND o.payload_format='rest-json'")
                    .param("account",x.account).query(Integer.class).single());
            System.out.println("E5_CASH_OK no proof no posting, duplicate/alias once, equal distinct twice, corrected and cancelled, original observations retained");
        }
    }

    private static String cashItem(String id,int nano,boolean cancelled) {
        return """
                {"id":"%s","type":"OPERATION_TYPE_INPUT","state":"OPERATION_STATE_%s",
                 "payment":{"currency":"rub","units":"12","nano":%d},"date":"2026-01-02T03:04:05Z"}
                """.formatted(id,cancelled ? "CANCELED" : "EXECUTED",nano).strip();
    }
    private static String ending(String items) { return "{\"hasNext\":false,\"items\":[" + items + "]}"; }

    @Test void deliveredPointersResolveToOriginalEvidenceOnlyForTheCurrentOwner() throws Exception {
        try (var x=new Fixture()) {
            String padded=ITEM.replace(RAW_MARKER,RAW_MARKER+"я".repeat(16_000));
            x.source.set((body,n) -> Reply.ok("{\"hasNext\":false,\"items\":["+padded+"]}"));
            assertEquals(Step.COMPLETE,x.advance());
            assertFalse(x.connections().transferImportEvidence(x.owner,x.account,x.run,1),"Cannot transfer before Kafka has delivered the pointer");
            x.exchangeKafka(false);
            assertFalse(x.connections().transferImportEvidence(x.owner+1,x.account,x.run,1));
            assertFalse(x.connections().transferImportEvidence(x.owner,x.account,UUID.randomUUID(),1));
            assertFalse(x.receiver.transferEvidence(x.command(),1,id -> new byte[]{1,2,3}),"A matching pointer does not authorize different bytes");
            assertEquals(0,portfolioAdmin.sql("SELECT count(*) FROM broker_import_evidence WHERE run_id=:run")
                    .param("run",x.run).query(Integer.class).single());
            int unwrapped=x.keys.unwrapped.get();
            assertTrue(x.connections().transferImportEvidence(x.owner,x.account,x.run,1),"The delivered pointer must resolve to original evidence");
            assertTrue(x.connections().transferImportEvidence(x.owner,x.account,x.run,1),"Replay must be harmless");
            var bytes=portfolioAdmin.sql("SELECT payload FROM ledger_broker_observation WHERE id IN (SELECT observation_id FROM broker_import_evidence WHERE run_id=:run)")
                    .param("run",x.run).query(byte[].class).list();
            assertEquals(1,bytes.size());
            assertTrue(Arrays.equals(padded.getBytes(StandardCharsets.UTF_8),bytes.getFirst()),"Peer chunks changed source bytes");
            assertEquals(0,x.ledgerEffects());
            assertEquals(unwrapped,x.keys.unwrapped.get(),"Evidence transfer must not unwrap the brokerage token");
            assertEquals(1,x.hits.get(),"Evidence transfer reads staged bytes, not the source API");
            assertTrue(x.connections().revoke(x.owner,x.account));
            assertFalse(x.connections().transferImportEvidence(x.owner,x.account,x.run,1));
            assertEquals(1,portfolioAdmin.sql("SELECT count(*) FROM broker_import_evidence WHERE run_id=:run")
                    .param("run",x.run).query(Integer.class).single());
        }
        System.out.println("E54_EVIDENCE_OK delivered pointer resolved; multi-chunk exact bytes; replay; revoke; effects=0");
    }

    @Test void resumesTheExactQueryAndDeliversOnlyPointersWithAck() throws Exception {
        try (var x=new Fixture()) {
            String first=page(CURSOR,ITEM+","+ITEM); // same identity and value are still two observations
            String empty=page("e53-second-opaque", "");
            x.source.set((body,n) -> Reply.ok(switch (n) { case 0 -> first; case 1 -> empty; default -> EMPTY_END; }));
            assertEquals(Step.ADVANCED,x.advance());
            assertEquals(1,x.checkpoint()); assertTrue(first.equals(x.raw(1)),"Raw first page bytes differ"); assertEquals(2,x.count("raw_observation"));
            x.restartBroker();
            assertEquals(Step.ADVANCED,x.advance()); assertEquals(Step.COMPLETE,x.advance()); assertEquals(Step.COMPLETE,x.advance());
            assertEquals(3,x.hits.get()); assertTrue(first.equals(x.raw(1)),"Raw first page bytes differ"); assertTrue(empty.equals(x.raw(2)),"Raw empty page bytes differ"); assertTrue(EMPTY_END.equals(x.raw(3)),"Raw terminal page bytes differ");
            assertEquals(3,x.checkpoint()); assertEquals(4,x.outbox());
            x.trace(null,CURSOR,"e53-second-opaque");
            var evidence=brokerAdmin.sql("SELECT raw_evidence FROM broker_sync.raw_observation WHERE run_id=:run")
                    .param("run",x.run).query(String.class).list();
            for (var raw:evidence) {
                assertTrue(ITEM.equals(raw),"E4 evidence must preserve the exact source item, not reserialize it");
                var node=JSON.readTree(raw);
                assertFalse(node.has("price")); assertTrue(node.path("commission").isNull());
                assertEquals("9007199254740993",node.path("payment").path("units").asText());
                assertEquals(-7,node.path("payment").path("nano").asInt());
                assertEquals("2026-01-02T03:04:05.000000001Z",node.path("date").asText());
            }
            assertEquals(0,x.receivedPages());
            x.exchangeKafka(true);
            assertEquals(3,x.receivedPages()); assertEquals(4,x.progress().received()); assertEquals(0,x.progress().applied());
            assertEquals("partial",x.receiver.outcome(x.owner,x.account,x.run).orElseThrow());
            assertEquals(0,x.ledgerEffects());
            System.out.println("E53_CHAIN_OK pages=3 empty=2 raw=2 terminal=1 kafka-replay=1 ack=4 effects=0");
        }
    }

    @Test void pageAndTerminalFailuresRollBackAndUnknownCommitUsesNextCursor() throws Exception {
        try (var x=new Fixture()) {
            x.source.set((body,n) -> body.has("cursor") ? Reply.ok(EMPTY_END) : Reply.ok(page(CURSOR,ITEM)));
            x.fault(BrokerImportV1.PAGE);
            assertEquals(Step.STORAGE_UNCONFIRMED,x.advance());
            assertEquals(0,x.checkpoint()); assertEquals(0,x.outbox()); assertEquals(0,x.count("raw_observation"));
            x.clearFault();
            x.source.set((body,n) -> { if (!body.has("cursor")) x.loseCommit.set(true); return Reply.ok(body.has("cursor") ? EMPTY_END : page(CURSOR,ITEM)); });
            assertEquals(Step.STORAGE_UNCONFIRMED,x.advance());
            assertEquals(1,x.checkpoint()); assertEquals(1,x.outbox());
            x.restartBroker();
            x.fault(BrokerImportV1.TERMINAL);
            assertEquals(Step.STORAGE_UNCONFIRMED,x.advance());
            assertEquals(1,x.checkpoint()); assertEquals(1,x.outbox()); assertFalse(x.progress().sealed());
            assertEquals(1,x.count("import_acquired_page"));
            x.clearFault();
            assertEquals(Step.COMPLETE,x.advance()); assertEquals(2,x.checkpoint()); assertEquals(3,x.outbox());
            x.trace(null,null,CURSOR,CURSOR);
            System.out.println("E53_ATOMIC_OK page-rollback terminal-rollback lost-commit durable-resume");
        }
    }

    @ParameterizedTest @EnumSource(value=Step.class,names={"CURSOR_CYCLE","CURSOR_REJECTED","INVALID_RESPONSE","SOURCE_HTTP"})
    void unsafeContinuationStopsWithoutTerminalAndExplicitReplacementStartsAtBeginning(Step problem) throws Exception {
        try (var x=new Fixture()) {
            x.source.set((body,n) -> switch (n) {
                case 0 -> Reply.ok(page(CURSOR,ITEM));
                case 1 -> Reply.ok(page("e53-second-opaque",""));
                case 2 -> switch (problem) {
                    case CURSOR_CYCLE -> Reply.ok(page(CURSOR,""));
                    case CURSOR_REJECTED -> new Reply(400,"e53-sensitive-error-marker",true);
                    case SOURCE_HTTP -> new Reply(400,"e53-sensitive-error-marker",false);
                    default -> Reply.ok("{\"items\":[]}");
                };
                default -> Reply.ok(EMPTY_END);
            });
            assertEquals(Step.ADVANCED,x.advance()); assertEquals(Step.ADVANCED,x.advance());
            assertEquals(problem,x.advance()); assertEquals(problem,x.advance());
            assertEquals(2,x.checkpoint()); assertEquals(2,x.outbox()); assertFalse(x.progress().sealed());
            var previous=x.run; var previousCommand=x.command();
            x.fault(BrokerImportV1.CONFLICT); // unrelated topic should not affect replacement
            x.newRun();
            assertNotEquals(previous,x.run); assertTrue(x.command().attempt()>previousCommand.attempt());
            assertEquals(previousCommand.scope().generation(),x.command().scope().generation());
            assertEquals(Step.DENIED,x.connections().continueImport(x.owner,x.account,previous));
            assertEquals(Step.COMPLETE,x.advance()); x.trace(null,CURSOR,"e53-second-opaque",null);
            assertFalse(new ImportDeliveryProgress(brokerAdmin).load(previous).orElseThrow().sealed());
            assertEquals(2,brokerAdmin.sql("SELECT count(*) FROM broker_sync.import_acquired_page WHERE run_id=:run")
                    .param("run",previous).query(Integer.class).single());
            assertEquals(2,brokerAdmin.sql("SELECT count(*) FROM broker_sync.outbox WHERE partition_key=:key AND suppressed_at IS NOT NULL")
                    .param("key",x.account.toString()).query(Integer.class).single());
            System.out.println("E53_RESTART_OK "+problem.name());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void authorityDeniesDifferentScopesAndRevocationAfterSourceResponse(boolean sourceOnly) throws Exception {
        try (var x=new Fixture(!sourceOnly)) {
            if (sourceOnly) x.startSnapshotImport();
            var command=x.command(); var scope=command.scope();
            assertNull(x.connections().startImport(x.owner+1,x.account,QUERY));
            assertEquals(Step.DENIED,x.connections().continueImport(x.owner+1,x.account,x.run));
            var variants=List.of(
                    new com.mikhail.common.broker.BrokerScope(scope.depositId(),scope.connectionId(),scope.ownerId(),scope.accountId(),"PRODUCTION",scope.generation()),
                    new com.mikhail.common.broker.BrokerScope(scope.depositId(),scope.connectionId(),scope.ownerId()+1,scope.accountId(),scope.environment(),scope.generation()),
                    new com.mikhail.common.broker.BrokerScope(scope.depositId(),scope.connectionId(),scope.ownerId(),UUID.randomUUID(),scope.environment(),scope.generation()),
                    new com.mikhail.common.broker.BrokerScope(scope.depositId(),scope.connectionId(),scope.ownerId(),scope.accountId(),scope.environment(),scope.generation()+1));
            for (var altered:variants) assertEquals(Step.DENIED,x.dispatch(new BrokerAcquisition(command.runId(),command.attempt(),altered,EXT,QUERY,sourceOnly)));
            assertEquals(Step.DENIED,x.dispatch(new BrokerAcquisition(UUID.randomUUID(),command.attempt(),scope,EXT,QUERY,sourceOnly)));
            assertEquals(Step.DENIED,x.dispatch(new BrokerAcquisition(command.runId(),command.attempt()+1,scope,EXT,QUERY,sourceOnly)));
            assertEquals(Step.DENIED,x.dispatch(new BrokerAcquisition(command.runId(),command.attempt(),scope,EXT,QUERY,!sourceOnly)));
            assertEquals(0,x.hits.get()); assertEquals(0,x.keys.unwrapped.get());
            x.source.set((body,n) -> { if (n==1) x.connections().revoke(x.owner,x.account); return Reply.ok(page(CURSOR,ITEM)); });
            assertEquals(Step.ADVANCED,x.advance());
            assertEquals(Step.DENIED,x.advance()); assertEquals(Step.DENIED,x.advance());
            assertEquals(2,x.hits.get()); assertEquals(1,x.checkpoint()); assertEquals(1,x.outbox());
            assertEquals(1,x.count("raw_observation")); assertFalse(x.progress().sealed());
            x.exchangeKafka(false);
            assertEquals(0,x.receivedPages()); assertEquals(0,x.progress().published()); assertEquals(0,x.progress().received());
            assertEquals(1,brokerAdmin.sql("SELECT count(*) FROM broker_sync.outbox WHERE partition_key=:key AND suppressed_at IS NOT NULL")
                    .param("key",x.account.toString()).query(Integer.class).single());
            System.out.println("E53_SCOPE_OK 7 denied variants no unwrap; late response discarded; committed evidence retained");
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void revocationBetweenSendAndReceiveRejectsWithoutIngestionOrAck(boolean sourceOnly) throws Exception {
        try (var x=new Fixture(!sourceOnly)) {
            if (sourceOnly) x.startSnapshotImport();
            x.source.set((body,n) -> Reply.ok(ending(ITEM)));
            assertEquals(Step.COMPLETE,x.advance());
            var connection=x.kafka();
            try (var sender=connection.producer(); var consumer=connection.consumer("e53-late-"+x.run)) {
                var relay=x.relay(sender);
                while (relay.once()) {};
                assertTrue(x.connections().revoke(x.owner,x.account));
                var partitions=List.of(new org.apache.kafka.common.TopicPartition(BrokerImportV1.PAGE,0),
                        new org.apache.kafka.common.TopicPartition(BrokerImportV1.TERMINAL,0));
                consumer.assign(partitions); consumer.seekToBeginning(partitions);
                int matched=0; long deadline=System.nanoTime()+Duration.ofSeconds(15).toNanos();
                while (matched<2 && System.nanoTime()<deadline) for (var record:consumer.poll(Duration.ofMillis(250))) {
                    if (!record.key().equals(x.account.toString())) continue;
                    x.scanWire(record);
                    assertEquals(KafkaInboxPoller.Disposition.REJECTED,x.receiver.record(record)); matched++;
                }
                assertEquals(2,matched); assertEquals(0,x.receivedPages()); assertEquals(0,x.ledgerEffects());
                assertTrue(x.receiver.outcome(x.owner,x.account,x.run).isEmpty());
                assertEquals(0,x.progress().received()); assertTrue(x.progress().sealed());
            }
            System.out.println("E53_INGRESS_FENCE_OK two already published messages rejected after revoke");
        }
    }

    @Test void concurrentExactReplayDoesNotDuplicateAndDivergentPageDoesNotReplace() throws Exception {
        for (boolean diverges:List.of(false,true)) try (var x=new Fixture()) {
            var pair=new CountDownLatch(2);
            x.source.set((body,n) -> {
                pair.countDown(); await(pair);
                return Reply.ok(page(CURSOR,diverges && n==1 ? "{\"revision\":2}" : ITEM));
            });
            try (var workers=Executors.newVirtualThreadPerTaskExecutor()) {
                var first=workers.submit(x::advance); var second=workers.submit(x::advance);
                assertEquals(Set.of(Step.ADVANCED,diverges ? Step.CONFLICT : Step.ALREADY_ADVANCED),
                        Set.of(first.get(15,TimeUnit.SECONDS),second.get(15,TimeUnit.SECONDS)));
            }
            assertEquals(2,x.hits.get()); assertEquals(1,x.checkpoint()); assertEquals(1,x.count("import_acquired_page"));
            assertEquals(1,x.count("raw_observation")); assertEquals(diverges ? 2 : 1,x.outbox());
            if (diverges) { assertTrue(x.progress().conflict()); assertEquals(Step.CONFLICT,x.advance()); }
            x.exchangeKafka(false);
            assertEquals(1,x.receivedPages());
        }
        System.out.println("E53_REPLAY_OK same bytes one page; divergent bytes one sticky conflict");
    }

    @Test void expiresAuthorityBeforeUnwrapAndFailsClosedWhenItIsUnavailable() throws Exception {
        try (var x=new Fixture()) {
            var command=x.command();
            authAdmin.sql("UPDATE broker_authority.import_grant SET expires_at=clock_timestamp() WHERE run_id=:run")
                    .param("run",x.run).update();
            assertEquals(Step.DENIED,x.dispatch(command));
            assertEquals(0,x.keys.unwrapped.get()); assertEquals(0,x.hits.get());
            x.newRun(); command=x.command();
            try (var caller=new com.mikhail.common.broker.BrokerPeer(URI.create(base(x.brokerPort)),
                    com.mikhail.common.broker.BrokerPeer.tls(certificates.resolve("portfolio.p12"),certificates.resolve("pass"),
                            certificates.resolve("broker.cer")))) {
                x.portfolio.close();
                assertEquals(Step.AUTHORITY_UNAVAILABLE,Step.valueOf(caller.call("import-page",command.encode())[0]));
            }
            assertEquals(0,x.keys.unwrapped.get()); assertEquals(0,x.hits.get());
        }
        System.out.println("E53_AUTHORITY_OK expiry and outage before unwrap");
    }

    @Test void transientSourceFailureUsesSameCheckpointWithoutInventingTerminal() throws Exception {
        try (var x=new Fixture()) {
            x.source.set((body,n) -> switch (n) {
                case 0 -> Reply.ok(page(CURSOR,ITEM));
                case 1 -> new Reply(503,"e53-sensitive-error-marker",false);
                default -> Reply.ok(EMPTY_END);
            });
            assertEquals(Step.ADVANCED,x.advance()); assertEquals(Step.RETRYABLE_SOURCE,x.advance());
            assertEquals(1,x.checkpoint()); assertFalse(x.progress().sealed());
            assertEquals(Step.COMPLETE,x.advance()); x.trace(null,CURSOR,CURSOR);
        }
    }

    @Test void revokeInsideTheWriteWindowRollsBackTheFinalPageAndTerminal() throws Exception {
        try (var x=new Fixture(); var worker=Executors.newVirtualThreadPerTaskExecutor(); var blocker=admin(BROKER).getConnection()) {
            x.source.set((body,n) -> Reply.ok(n==0 ? page(CURSOR,ITEM) : EMPTY_END));
            assertEquals(Step.ADVANCED,x.advance());
            long gate=530003;
            brokerAdmin.sql("INSERT INTO broker_sync.e53_faults VALUES (:account,:topic,:gate)")
                    .param("account",x.account.toString()).param("topic",BrokerImportV1.TERMINAL).param("gate",gate).update();
            blocker.createStatement().execute("SELECT pg_advisory_lock("+gate+")");
            var pending=worker.submit(x::advance);
            try {
                var deadline=System.nanoTime()+Duration.ofSeconds(5).toNanos();
                boolean waiting=false;
                while (!waiting && System.nanoTime()<deadline) {
                    waiting=brokerAdmin.sql("SELECT EXISTS(SELECT FROM pg_locks WHERE locktype='advisory' AND objid=:gate AND NOT granted)")
                            .param("gate",gate).query(Boolean.class).single();
                    if (!waiting) Thread.sleep(25);
                }
                assertTrue(waiting,"The writer must reach the terminal insert before the revoke");
                assertEquals(1,x.checkpoint()); assertEquals(1,x.outbox());
                assertTrue(x.connections().revoke(x.owner,x.account));
            } finally { blocker.createStatement().execute("SELECT pg_advisory_unlock("+gate+")"); }
            assertEquals(Step.DENIED,pending.get(12,TimeUnit.SECONDS));
            assertEquals(1,x.checkpoint()); assertEquals(1,x.outbox()); assertEquals(1,x.count("raw_observation"));
            assertEquals(1,x.count("import_acquired_page")); assertFalse(x.progress().sealed());
            System.out.println("E53_COMMIT_FENCE_OK revoke at terminal insert rolls back every pending change");
        }
    }

    @Test void newAttemptFencesTheWriterThatStillHasASourceRequestInFlight() throws Exception {
        try (var x=new Fixture(); var worker=Executors.newVirtualThreadPerTaskExecutor()) {
            var entered=new CountDownLatch(1); var release=new CountDownLatch(1);
            x.source.set((body,n) -> {
                if (n==1) { entered.countDown(); await(release); }
                return Reply.ok(n<2 ? page("e53-replaced-"+n,ITEM) : EMPTY_END);
            });
            assertEquals(Step.ADVANCED,x.advance());
            var oldRun=x.run;
            var late=worker.submit(() -> x.connections().continueImport(x.owner,x.account,oldRun));
            try {
                await(entered);
                x.newRun();
                assertEquals(Step.COMPLETE,x.advance());
            } finally { release.countDown(); }
            assertEquals(Step.DENIED,late.get(10,TimeUnit.SECONDS));
            assertEquals(1,new ImportDeliveryProgress(brokerAdmin).load(oldRun).orElseThrow().stagedPages());
            assertFalse(new ImportDeliveryProgress(brokerAdmin).load(oldRun).orElseThrow().sealed());
            assertEquals(1,x.checkpoint());
            x.trace(null,"e53-replaced-0",null);
            System.out.println("E53_WRITER_FENCE_OK late previous attempt cannot move either checkpoint");
        }
    }

    @Test void sourceChainOutlivesTheOldWholeReadBudgetWithoutChangingTheQuery() throws Exception {
        try (var x=new Fixture()) {
            int pages=48;
            String[] cursor=new String[pages];
            for (int i=1;i<pages;i++) cursor[i]="e53-load-"+i;
            x.source.set((body,n) -> {
                try { Thread.sleep(190); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); throw new AssertionError(stopped); }
                return Reply.ok(n==pages-1 ? EMPTY_END : page(cursor[n+1],""));
            });
            long started=System.nanoTime();
            for (int i=0;i<pages;i++) assertEquals(i==pages-1 ? Step.COMPLETE : Step.ADVANCED,x.advance());
            assertTrue(System.nanoTime()-started>Duration.ofSeconds(8).toNanos());
            x.trace(cursor);
            assertEquals(pages,x.checkpoint()); assertEquals(pages,x.count("import_acquired_page"));
            assertEquals(pages+1,x.outbox()); assertTrue(x.progress().sealed());
            System.out.println("E53_LONG_OK pages=48 exceeds-old-8s-budget confirmed-terminal=1");
        }
    }

    private static String page(String cursor,String items) {
        return "{ \"hasNext\":true, \"nextCursor\":" + JSON.writeValueAsString(cursor) + ", \"items\":[" + items + "] }";
    }

    private static void keytool(Path executable,String... arguments) throws Exception {
        var cmd=new ArrayList<>(List.of(executable.toString())); cmd.addAll(List.of(arguments));
        cmd.addAll(List.of("-storepass","temporary-e53-fixture-password"));
        var process=new ProcessBuilder(cmd).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(process.waitFor(10,TimeUnit.SECONDS)); assertEquals(0,process.exitValue());
    }

    private static DriverManagerDataSource admin(PostgreSQLContainer<?> pg) {
        return new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
    }
    private static DriverManagerDataSource runtime(PostgreSQLContainer<?> pg,JdbcClient admin,String role) {
        var user="fixture_"+role;
        admin.sql("CREATE ROLE "+user+" LOGIN IN ROLE "+role+" PASSWORD 'e53-db-fixture'").update();
        var url=pg.getJdbcUrl();
        var ds=new DriverManagerDataSource(url+(url.contains("?") ? "&" : "?")+"options=-c%20role%3D"+role,user,"e53-db-fixture");
        assertEquals(role,JdbcClient.create(ds).sql("SELECT current_user").query(String.class).single());
        return ds;
    }
    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(5,TimeUnit.SECONDS)); }
        catch (InterruptedException stopped) { Thread.currentThread().interrupt(); throw new AssertionError(stopped); }
    }
    private static String base(int port) { return "https://127.0.0.1:"+port; }
    private record Reply(int code,String body,boolean rejectedCursor) {
        static Reply ok(String body) { return new Reply(200,body,false); }
    }
    private static final class Keys implements BrokerCredentialVault.WrappingKeys {
        final AtomicInteger unwrapped=new AtomicInteger();
        private final javax.crypto.SecretKey key;
        Keys() throws Exception { key=javax.crypto.KeyGenerator.getInstance("AES").generateKey(); }
        public String activeVersion(BrokerCredentialVault.Environment environment) { return "e53-only"; }
        public byte[] wrap(BrokerCredentialVault.Environment e,String v,byte[] dek) throws Exception {
            var cipher=javax.crypto.Cipher.getInstance("AESWrap"); cipher.init(javax.crypto.Cipher.WRAP_MODE,key);
            return cipher.wrap(new javax.crypto.spec.SecretKeySpec(dek,"AES"));
        }
        public byte[] unwrap(BrokerCredentialVault.Environment e,String v,byte[] dek) throws Exception {
            unwrapped.incrementAndGet();
            var cipher=javax.crypto.Cipher.getInstance("AESWrap"); cipher.init(javax.crypto.Cipher.UNWRAP_MODE,key);
            return cipher.unwrap(dek,"AES",javax.crypto.Cipher.SECRET_KEY).getEncoded();
        }
    }

    private static final class Fixture implements AutoCloseable {
        final long owner;
        final UUID account;
        UUID run;
        final JdbcClient brokerDb=JdbcClient.create(brokerDs), portfolioDb=JdbcClient.create(portfolioDs);
        final TransactionTemplate portfolioTx=new TransactionTemplate(new JdbcTransactionManager(portfolioDs));
        final TransactionTemplate brokerTx;
        final BrokerImportInbox receiver;
        final com.mikhail.portfolio.ledger.BrokerLedgerService ledger=com.mikhail.portfolio.ledger.ImportLedgerFixture.service(portfolioDb,JSON);
        final BrokerConnectionRuntime portfolio;
        BrokerCredentialRuntime broker;
        ImportAcquisition imports;
        final Keys keys=new Keys();
        final AtomicBoolean loseCommit=new AtomicBoolean();
        final AtomicReference<BiFunction<ObjectNode,Integer,Reply>> source=new AtomicReference<>((body,n)->Reply.ok(EMPTY_END));
        final AtomicInteger hits=new AtomicInteger();
        final AtomicBoolean wrongRequest=new AtomicBoolean();
        final List<ObjectNode> requests=new CopyOnWriteArrayList<>();
        final ExecutorService workers=Executors.newVirtualThreadPerTaskExecutor();
        final HttpServer http=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        final int portfolioPort=BrokerLifecycleIntegrationTest.free(),brokerPort=BrokerLifecycleIntegrationTest.free(),
                depositPort=BrokerLifecycleIntegrationTest.free();

        Fixture() throws Exception { this(true); }

        Fixture(boolean seedRun) throws Exception {
            brokerTx=new TransactionTemplate(new JdbcTransactionManager(brokerDs) {
                @Override protected void doCommit(DefaultTransactionStatus status) {
                    super.doCommit(status);
                    if (loseCommit.compareAndSet(true,false)) throw new TransactionSystemException("Synthetic lost commit response");
                }
            });
            http.setExecutor(workers);
            http.createContext("/", exchange -> {
                try (exchange) {
                    if (!Set.of("/rest/tinkoff.public.invest.api.contract.v1.SandboxService/GetSandboxOperationsByCursor",
                            "/rest/tinkoff.public.invest.api.contract.v1.OperationsService/GetOperationsByCursor").contains(exchange.getRequestURI().getPath())
                            || !"POST".equals(exchange.getRequestMethod())
                            || !("Bearer "+SECRET).equals(exchange.getRequestHeaders().getFirst("Authorization"))) wrongRequest.set(true);
                    var body=(ObjectNode)JSON.readTree(exchange.getRequestBody());
                    int n=hits.getAndIncrement(); requests.add(body);
                    var reply=source.get().apply(body,n);
                    if (reply.rejectedCursor()) exchange.getResponseHeaders().set("X-Fixture-Error","cursor-rejected");
                    var bytes=reply.body().getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(reply.code(),bytes.length); exchange.getResponseBody().write(bytes);
                }
            });
            http.start();
            var authorityRef=new AtomicReference<BrokerAuthority>();
            receiver=new BrokerImportInbox(portfolioDb,JSON,portfolioTx, ledger, authorityRef::get);
            portfolio=BrokerConnectionRuntime.start(portfolioDb,portfolioTx,authDs,certificates,
                    new String[]{base(portfolioPort),base(brokerPort),base(depositPort)+"/credential-deposit"},receiver);
            authorityRef.set(portfolio.authority());
            restartBroker();
            owner=portfolioAdmin.sql("INSERT INTO users(email,password_hash) VALUES (:email,'fixture') RETURNING id")
                    .param("email",UUID.randomUUID()+"@fixture.invalid").query(Long.class).single();
            var draft=portfolio.authority().begin(owner,UUID.randomUUID(),"SANDBOX",null);
            account=draft.accountId();
            assertTrue(portfolio.authority().reserve(draft));
            // E5.2's direct TLS deposit is exercised by BrokerLifecycleIntegrationTest. E5.3 starts from an already stored envelope.
            var seededVault=new BrokerCredentialVault(brokerDb,(action,scope,id,ref)->action==BrokerCredentialVault.Action.DEPOSIT
                    && portfolio.authority().permits("DEPOSIT",draft,null,null),keys);
            seededVault.deposit(new BrokerCredentialVault.Scope(draft.depositId(),draft.connectionId(),owner,account,
                    BrokerCredentialVault.Environment.SANDBOX,draft.generation()),SECRET.getBytes(StandardCharsets.UTF_8));
            assertTrue(portfolio.authority().markStored(draft));
            var binding=new BrokerAccountBinding(portfolioDb,portfolioTx);
            assertEquals(BrokerAccountBinding.Result.BOUND,binding.bind(owner,BrokerAccountBinding.Environment.SANDBOX,EXT,account,
                    BrokerAccountBinding.Evidence.FIRST_BINDING));
            assertTrue(portfolio.authority().preflight(draft,EXT));
            assertTrue(portfolio.authority().activate(draft,EXT));
            if (seedRun) newRun();
        }
        void reconnectSnapshot(String ref) {
            assertTrue(connections().revoke(owner,account));
            var draft=portfolio.authority().begin(owner,UUID.randomUUID(),"SANDBOX",account);
            assertTrue(portfolio.authority().reserve(draft));
            var seededVault=new BrokerCredentialVault(brokerDb,(action,scope,id,value)->action==BrokerCredentialVault.Action.DEPOSIT
                    && portfolio.authority().permits("DEPOSIT",draft,null,null),keys);
            seededVault.deposit(new BrokerCredentialVault.Scope(draft.depositId(),draft.connectionId(),owner,account,
                    BrokerCredentialVault.Environment.SANDBOX,draft.generation()),SECRET.getBytes(StandardCharsets.UTF_8));
            assertTrue(portfolio.authority().markStored(draft));
            assertTrue(portfolio.authority().preflight(draft,ref));
            assertTrue(portfolio.authority().allowSnapshot(draft,ref));
        }
        void snapshot(Instant cut,String cash,boolean complete) {
            portfolioAdmin.sql("""
                    INSERT INTO broker_import_snapshot(run_id,report_day,source_cut,received_at,coverage_proved,comparable_cut,cash,positions)
                    VALUES (:run,DATE '2026-01-02',:cut,:received,:complete,true,:cash,'{}')
                    ON CONFLICT(run_id) DO UPDATE SET source_cut=EXCLUDED.source_cut,received_at=EXCLUDED.received_at,
                        coverage_proved=EXCLUDED.coverage_proved,cash=EXCLUDED.cash
                    """).param("run",run).param("cut",cut.toString())
                    .param("received",OffsetDateTime.ofInstant(cut.plusSeconds(1),ZoneOffset.UTC)).param("complete",complete)
                    .param("cash",JSON.writeValueAsString(Map.of("RUB",cash))).update();
        }
        void statement(String raw,UUID movement,int revision,String action,LocalDate day,String amount) {
            portfolioAdmin.sql("""
                    INSERT INTO broker_cash_statement(account_id,evidence_digest,movement_id,revision,action,booked_on,currency,amount)
                    VALUES (:account,:digest,:movement,:revision,:action,:day,'RUB',:amount)
                    """).param("account",account).param("digest",Inbox.hash(raw)).param("movement",movement).param("revision",revision)
                    .param("action",action).param("day",day).param("amount",new java.math.BigDecimal(amount)).update();
        }
        void applyHistory(String raw,int applied,int pending) throws Exception {
            newRun(); source.set((body,n) -> Reply.ok(raw));
            assertEquals(Step.COMPLETE,advance()); exchangeKafka(false);
            assertTrue(connections().transferImportEvidence(owner,account,run,1));
            var result=connections().adjudicateImportPage(owner,account,run,1).orElseThrow();
            assertEquals(applied,result.applied()); assertEquals(pending,result.pending()); assertEquals(0,result.conflicts());
        }
        String cash(LocalDate day) {
            var value=ledger.cashSnapshot(owner,account,day).currencies().get("RUB");
            return value==null ? null : value.confirmedSubtotal();
        }
        int cashRevisions() {
            return portfolioAdmin.sql("SELECT count(*) FROM broker_cash_revision WHERE account_id=:account")
                    .param("account",account).query(Integer.class).single();
        }

        void restartBroker() throws Exception {
            if (broker!=null) broker.close();
            imports=new ImportAcquisition(new ImportStaging(brokerDb,JSON),brokerDb,brokerTx);
            broker=BrokerCredentialRuntime.start(brokerDb,certificates,
                    new String[]{base(portfolioPort),base(brokerPort),base(depositPort)},ORIGIN,keys,
                    env -> TInvestOperationsConfig.loopback(env,URI.create("http://127.0.0.1:"+http.getAddress().getPort()+"/rest/"),
                            Duration.ofSeconds(4),Duration.ofSeconds(6)),imports);
        }
        BrokerConnections connections() { return portfolio.connections(); }
        void startSnapshotImport() {
            reconnectSnapshot(EXT);
            var job=connections().requestOwnerImport(owner,account,QUERY);
            assertNotNull(job);
            run=job.runId();
            assertTrue(command().sourceOnly());
        }
        BrokerConnections.ImportView trustedLedgerImport(BrokerAcquisition.Query query) throws Exception {
            run=connections().startImport(owner,account,query);
            assertNotNull(run);
            assertTrue(receiver.registerOwnerJob(command()));
            assertEquals(Step.COMPLETE,advance());
            receiver.ownerStep(run,"COMPLETE",false);
            exchangeKafka(false);
            assertTrue(connections().transferImportEvidence(owner,account,run,1));
            receiver.ownerReview(run,1,connections().adjudicateImportPage(owner,account,run,1).orElseThrow());
            return connections().reconcileImport(owner,account,run);
        }
        void newRun() { run=connections().startImport(owner,account,QUERY); assertNotNull(run); }
        BrokerAcquisition command() { return portfolio.authority().currentImport(owner,account,run); }
        Step dispatch(BrokerAcquisition command) { return Step.valueOf(portfolio.peer().call("import-page",command.encode())[0]); }
        Step advance() { return connections().continueImport(owner,account,run); }
        int checkpoint() { return progress().stagedPages(); }
        ImportDeliveryProgress.Progress progress() { return new ImportDeliveryProgress(brokerAdmin).load(run).orElseThrow(); }
        int outbox() { return brokerAdmin.sql("SELECT count(*) FROM broker_sync.outbox WHERE partition_key=:key")
                .param("key",account.toString()).query(Integer.class).single(); }
        int count(String table) { return brokerAdmin.sql("SELECT count(*) FROM broker_sync."+table+" WHERE run_id=:run")
                .param("run",run).query(Integer.class).single(); }
        int receivedPages() { return portfolioAdmin.sql("SELECT count(*) FROM broker_import_page WHERE run_id=:run")
                .param("run",run).query(Integer.class).single(); }
        int ledgerEffects() { return portfolioAdmin.sql("SELECT count(*) FROM broker_import_application WHERE run_id=:run")
                .param("run",run).query(Integer.class).single(); }
        String raw(int sequence) {
            return new String(brokerAdmin.sql("SELECT raw_page FROM broker_sync.import_acquired_page WHERE run_id=:run AND sequence=:sequence")
                    .param("run",run).param("sequence",sequence).query(byte[].class).single(),StandardCharsets.UTF_8);
        }
        void fault(String topic) { brokerAdmin.sql("INSERT INTO broker_sync.e53_faults(account,topic) VALUES (:account,:topic)")
                .param("account",account.toString()).param("topic",topic).update(); }
        void clearFault() { brokerAdmin.sql("DELETE FROM broker_sync.e53_faults WHERE account=:account").param("account",account.toString()).update(); }
        void trace(String... cursors) {
            assertFalse(wrongRequest.get()); assertEquals(cursors.length,requests.size());
            for (int i=0;i<cursors.length;i++) {
                var expected=JSON.createObjectNode().put("accountId",EXT).put("from",FROM.toString()).put("to",TO.toString())
                        .put("limit",3).put("instrumentId","e53-filter-marker").put("withoutCommissions",false).put("withoutOvernights",true);
                expected.putArray("operationTypes").add("REVERSAL");
                if (cursors[i]!=null) expected.put("cursor",cursors[i]);
                assertTrue(expected.equals(requests.get(i)),"Fixed source query changed at step "+i);
            }
        }
        KafkaConnection kafka() { return new KafkaConnection(KAFKA.getBootstrapServers(),"PLAINTEXT","","",false); }
        PollingRelay relay(PollingRelay.Sender sender) { return ImportKafka.relay(brokerDb,brokerTx,sender,imports,() -> broker); }
        void exchangeKafka(boolean replay) throws Exception {
            var connection=kafka(); var seen=new AtomicInteger(); var repeats=new AtomicInteger();
            try (var sender=connection.producer();
                 var reader=new KafkaInboxPoller(connection,"e53-rec-"+run,List.of(BrokerImportV1.PAGE,BrokerImportV1.TERMINAL),sender,record -> {
                     if (!account.toString().equals(record.key()) || !run.toString().equals(JSON.readTree(record.value()).path("runId").asText()))
                         return KafkaInboxPoller.Disposition.APPLIED;
                     scanWire(record);
                     var result=receiver.record(record); seen.incrementAndGet();
                     if (record.topic().equals(BrokerImportV1.PAGE) && JSON.readTree(record.value()).path("sequence").asInt()==1) repeats.incrementAndGet();
                     return result;
                 });
                 var acknowledgements=new KafkaInboxPoller(connection,"e53-ack-"+run,List.of(BrokerImportV1.ACK),sender,record -> {
                     if (!account.toString().equals(record.key()) || !run.toString().equals(JSON.readTree(record.value()).path("runId").asText()))
                         return KafkaInboxPoller.Disposition.APPLIED;
                     scanWire(record);
                     return new ImportAckInbox(brokerDb,brokerTx,JSON).record(record);
                 })) {
                if (replay) {
                    var firstSend=relay(event -> {
                        sender.send(event);
                        if (event.key().equals(account.toString()) && event.topic().equals(BrokerImportV1.PAGE)) {
                            throw new IllegalStateException("Fixture failure after Kafka accepted the message");
                        }
                    });
                    var failed=assertThrows(IllegalStateException.class,() -> {
                        while (firstSend.once()) { /* drain predecessors without injecting the fault into another run */ }
                    });
                    assertEquals("Fixture failure after Kafka accepted the message",failed.getMessage());
                }
                var brokerRelay=relay(sender);
                while (brokerRelay.once()) { /* drain committed rows */ }
                int sent=(int)progress().published()-(progress().conflict() ? 1 : 0);
                int expected=sent+(replay ? 1 : 0);
                if (expected==0) {
                    reader.once(); assertEquals(0,seen.get()); return;
                }
                spin(() -> seen.get()>=expected,reader::once,() -> "Kafka input: expected="+expected+", observed="+seen.get());
                if (replay) assertEquals(2,repeats.get());
                var portfolioRelay=new PollingRelay(new Outbox(portfolioDb,"portfolio_outbox"),portfolioTx,sender,8);
                while (portfolioRelay.once()) { /* send receipts */ }
                spin(() -> progress().received()>=sent,acknowledgements::once,
                        () -> "Kafka receipts: expected="+sent+", observed="+progress().received());
                assertEquals(sent,progress().received());
            }
        }
        void flushAppliedAck() throws Exception {
            var connection=kafka();
            try (var sender=connection.producer();
                 var reader=new KafkaInboxPoller(connection,"e5-applied-"+run,List.of(BrokerImportV1.ACK),sender,
                         record -> account.toString().equals(record.key()) ? new ImportAckInbox(brokerDb,brokerTx,JSON).record(record)
                                 : KafkaInboxPoller.Disposition.APPLIED)) {
                var relay=new PollingRelay(new Outbox(portfolioDb,"portfolio_outbox"),portfolioTx,sender,8);
                while (relay.once()) { /* drain committed acknowledgments */ }
                spin(() -> progress().applied()==1,reader::once,() -> "Applied ACK did not reach broker-sync");
            }
        }
        void scanWire(ConsumerRecord<String,String> record) {
            var wire=record.value()+"|"+record.key()+"|"+record.headers();
            for (String marker:List.of(SECRET,"e53-opaque-","e53-second-opaque",RAW_MARKER,EXT,"e53-filter-marker","e53-sensitive-error-marker","Authorization")) {
                assertFalse(wire.contains(marker),"A private marker escaped into Kafka");
            }
        }
        @Override public void close() {
            if (broker!=null) broker.close();
            portfolio.close(); http.stop(0); workers.shutdownNow(); clearFault();
        }
    }
    private static void spin(BooleanSupplier completed,Runnable tick, java.util.function.Supplier<String> details) {
        long deadline=System.nanoTime()+Duration.ofSeconds(15).toNanos();
        while (!completed.getAsBoolean() && System.nanoTime()<deadline) tick.run();
        assertTrue(completed.getAsBoolean(),details);
    }
}
