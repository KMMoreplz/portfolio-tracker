package com.mikhail.portfolio.broker;

import com.mikhail.brokersync.credentials.BrokerCredentialVault;
import com.mikhail.brokersync.credentials.BrokerKeyService;
import com.mikhail.brokersync.tinvest.TInvestOperationsConfig;
import com.mikhail.common.broker.BrokerPeer;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.KeyGenerator;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "server.servlet.session.cookie.secure=true", "server.forward-headers-strategy=framework",
        "e1.telegram.workload-key=synthetic-broker-workload-fixture"
})
@AutoConfigureMockMvc
@Testcontainers
class BrokerLifecycleIntegrationTest {
    private static final String ORIGIN = "https://portfolio.fixture.invalid";
    private static final String TOKEN = "synthetic-e52-lifecycle-token";
    private static final String NEW_TOKEN = "synthetic-e52-replacement-token";
    private static final String ACCOUNT = "fixture-account";
    private static final String OTHER = "fixture-changed-account";
    private static final String PATH = "/api/broker-connections";
    @Container static final PostgreSQLContainer<?> PORTFOLIO = new PostgreSQLContainer<>("postgres:17-alpine")
            .withInitScript("tracked-snapshot-roles.sql");
    @Container static final PostgreSQLContainer<?> AUTHORITY = new PostgreSQLContainer<>("postgres:17-alpine");
    @Container static final PostgreSQLContainer<?> BROKER = new PostgreSQLContainer<>("postgres:17-alpine")
            .withInitScript("broker-authority-vault-fixture.sql");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", PORTFOLIO::getJdbcUrl);
        r.add("spring.datasource.username", PORTFOLIO::getUsername);
        r.add("spring.datasource.password", PORTFOLIO::getPassword);
    }
    @TempDir static Path temp;
    @Autowired MockMvc mvc;
    @org.springframework.boot.test.web.server.LocalServerPort int portfolioPort;
    @Autowired org.springframework.web.context.WebApplicationContext context;
    @Autowired org.springframework.transaction.support.TransactionTemplate portfolioTx;
    @Autowired JdbcClient portfolioDb;
    @Autowired com.mikhail.portfolio.ledger.BrokerLedgerService ledger;
    @Autowired com.mikhail.portfolio.service.TelegramLinkService telegram;
    com.mikhail.portfolio.events.BrokerImportInbox receiver;
    static final JsonMapper JSON = JsonMapper.builder().build();

    @BeforeAll static void certificates() throws Exception {
        var keytool = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool");
        Files.writeString(temp.resolve("pass"), "fixture-p12-password");
        for (String id : new String[]{"portfolio", "broker", "deposit", "keys"}) {
            var store = temp.resolve(id + ".p12").toString();
            var p = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", id, "-keyalg", "EC", "-groupname", "secp256r1",
                    "-dname", "CN=" + id, "-ext", "SAN=ip:127.0.0.1", "-validity", "1", "-storetype", "PKCS12", "-keystore", store,
                    "-storepass", "fixture-p12-password", "-noprompt").redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            assertTrue(p.waitFor(10, TimeUnit.SECONDS)); assertEquals(0, p.exitValue());
            p = new ProcessBuilder(keytool.toString(), "-exportcert", "-alias", id, "-keystore", store, "-storepass",
                    "fixture-p12-password", "-file", temp.resolve(id + ".cer").toString()).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            assertTrue(p.waitFor(10, TimeUnit.SECONDS)); assertEquals(0, p.exitValue());
        }
    }

    @Test void ownerDepositsChoosesReconnectsAndRevokesAcrossSeparateServices() throws Exception {
        var authorityDs = ds(AUTHORITY);
        new ResourceDatabasePopulator(new ClassPathResource("broker-authority.sql"),new ClassPathResource("broker-authority-e53.sql")).execute(authorityDs);
        var authorityDb = JdbcClient.create(authorityDs);
        var brokerDs = ds(BROKER);
        org.flywaydb.core.Flyway.configure().dataSource(brokerDs).defaultSchema("broker_sync")
                .locations("classpath:db/broker/migration", "classpath:db/broker/roles").load().migrate();
        var brokerDb = JdbcClient.create(brokerDs);
        var brokerTx=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.support.JdbcTransactionManager(brokerDs));
        var imports=new com.mikhail.brokersync.ImportAcquisition(new com.mikhail.brokersync.ImportStaging(brokerDb,JSON),brokerDb,brokerTx);
        var addresses = new int[]{free(), free(), free()};
        var browserScript = System.getenv("E52_BROWSER_SCRIPT");
        int browserPort = browserScript == null ? 0 : free();
        String origin = browserScript == null ? ORIGIN : base(browserPort);
        var requests = new AtomicInteger();
        var unexpected = new AtomicBoolean();
        var replacement = new AtomicBoolean();
        var denyDiscovery = new AtomicBoolean();
        var denyProbe = new AtomicBoolean();
        var revokeOnProbe = new AtomicBoolean();
        var emptyPortfolio = new AtomicBoolean();
        var wrongPortfolio = new AtomicBoolean();
        var revokeOnPortfolio = new AtomicBoolean();
        var afterPortfolioRequest = new java.util.concurrent.atomic.AtomicReference<Runnable>();
        var portfolioSize = new AtomicInteger(2);
        var largeReplyStatus = new AtomicInteger();
        var source = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        source.createContext("/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                if (!("Bearer " + (replacement.get() ? NEW_TOKEN : TOKEN))
                        .equals(exchange.getRequestHeaders().getFirst("Authorization"))) unexpected.set(true);
                var method = exchange.getRequestURI().getPath();
                String body;
                int code = 200;
                if (method.endsWith("/GetSandboxAccounts")) {
                    if (denyDiscovery.get()) code = 401;
                    body = "{\"accounts\":[{\"id\":\"" + (replacement.get() ? OTHER : ACCOUNT)
                            + "\",\"status\":\"ACCOUNT_STATUS_OPEN\",\"accessLevel\":\"ACCOUNT_ACCESS_LEVEL_READ_ONLY\"}]}";
                } else if (method.endsWith("/GetSandboxOperationsByCursor")) {
                    if (revokeOnProbe.get()) authorityDb.sql("UPDATE broker_authority.connection SET state='REVOKED'").update();
                    if (denyProbe.get()) code = 403;
                    body = "{\"hasNext\":false,\"items\":[]}";
                } else if (method.endsWith("/GetSandboxPortfolio")) {
                    var query = JSON.readTree(exchange.getRequestBody());
                    var expectedAccount = replacement.get() ? OTHER : ACCOUNT;
                    if (!query.path("accountId").asText().equals(expectedAccount) || query.size() != 1) unexpected.set(true);
                    if (revokeOnPortfolio.get()) authorityDb.sql("UPDATE broker_authority.connection SET state='REVOKED'").update();
                    var update = afterPortfolioRequest.getAndSet(null);
                    if (update!=null) update.run();
                    body = "{\"accountId\":\"" + (wrongPortfolio.get() ? "foreign" : expectedAccount) + "\""
                            + (emptyPortfolio.get() ? "}" : """
                            ,"positions":[{"ticker":"E8SBER","figi":"FIXTURE001","instrumentType":"share",
                            "quantity":{"units":"9007199254740993","nano":1}},
                            {"figi":"FIXTURE002","instrumentType":"bond","quantity":{"units":"0","nano":-500000000}}]}
                            """);
                    if (portfolioSize.get() != 2) {
                        var result = JSON.createObjectNode().put("accountId", expectedAccount);
                        var positions = result.putArray("positions");
                        for (int i = 0; i < portfolioSize.get(); i++) {
                            var row = positions.addObject().put("figi", "FIXTURE" + i)
                                    .put("ticker", "L".repeat(60) + "%04d".formatted(i)).put("instrumentType", "share")
                                    .put("name", "Large response fixture");
                            row.putObject("quantity").put("units", "1").put("nano", i);
                            row.putObject("currentPrice").put("currency", "rub").put("units", "100");
                        }
                        body = JSON.writeValueAsString(result);
                    }
                } else if (method.endsWith("/GetSandboxPositions")) {
                    var query = JSON.readTree(exchange.getRequestBody());
                    if (!query.path("accountId").asText().equals(replacement.get() ? OTHER : ACCOUNT)
                            || query.size() != 1) unexpected.set(true);
                    body = """
                            {"money":[{"currency":"rub","units":"10000"}]}
                            """;
                } else if (method.endsWith("/GetInstrumentBy")) {
                    var query = JSON.readTree(exchange.getRequestBody());
                    var id = query.path("id").asText();
                    if (!("FIXTURE001".equals(id) || "FIXTURE002".equals(id))
                            || !"INSTRUMENT_ID_TYPE_FIGI".equals(query.path("idType").asText())) unexpected.set(true);
                    if ("FIXTURE001".equals(id)) {
                        body = """
                                {"instrument":{"figi":"FIXTURE001","ticker":"E8SBER","name":"Сбер E8"}}
                                """;
                    } else { code = 404; body = ""; }
                } else { unexpected.set(true); code = 404; body = ""; }
                byte[] raw = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(code, raw.length);
                exchange.getResponseBody().write(raw);
            }
        });
        source.start();
        var authorityConfig = new String[]{base(addresses[0]), base(addresses[1]), base(addresses[2]) + "/credential-deposit"};
        var tInvest = URI.create("http://127.0.0.1:" + source.getAddress().getPort() + "/rest/");
        var keyBackup = keyStore();
        var keyAddress = new InetSocketAddress("127.0.0.1", free());
        Function<TInvestOperationsConfig.Environment, TInvestOperationsConfig> loopback =
                e -> TInvestOperationsConfig.loopback(e, tInvest, Duration.ofSeconds(2), Duration.ofSeconds(6));
        try (var keyV1 = startKeys(keyAddress, keyBackup, "v1");
             var keyClient = new BrokerPeer(keyV1.uri(), BrokerPeer.tls(temp.resolve("broker.p12"), temp.resolve("pass"), temp.resolve("keys.cer")));
             var portfolio = startPortfolio(authorityDs, authorityConfig);
             var broker = com.mikhail.brokersync.credentials.BrokerCredentialRuntime.start(brokerDb,temp,authorityConfig,origin,
                     BrokerKeyService.client(keyClient),loopback,imports);
             var browser = HttpClient.newBuilder().sslContext(com.mikhail.common.broker.BrokerPeer.tls(
                     temp.resolve("portfolio.p12"), temp.resolve("pass"), temp.resolve("deposit.cer")))
                     .followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY).build()) {
            try {
                var a = login(); var b = login();
                var initial = begin(a, null);
                var id = initial.path("depositId").asText(); var account = initial.path("accountId").asText();
                mvc.perform(get(PATH + "/drafts/" + id).session(b)).andExpect(status().isNotFound());
                assertEquals("AWAITING_DEPOSIT", getState(a, id));
                assertEquals(204, deposit(browser, initial, origin));
                assertEquals(403, deposit(browser, initial, origin));
                assertEquals("STORED", getState(a, id));
                list(a, id, ACCOUNT);
                denyProbe.set(true);
                mvc.perform(post(PATH + "/drafts/" + id + "/choose").session(a).with(csrf().asHeader())
                        .contentType("application/json").content("{\"externalRef\":\"" + ACCOUNT + "\"}"))
                        .andExpect(status().isServiceUnavailable());
                assertEquals(0, portfolioDb.sql("SELECT count(*) FROM ledger_broker_scope").query(Integer.class).single());
                denyProbe.set(false);
                assertEquals("ACTIVE", choose(a, id, ACCOUNT));
                var ledger = ledger(account);
                var snapshot = PATH + "/" + account + "/portfolio";
                int beforeSnapshot = requests.get();
                mvc.perform(get(snapshot)).andExpect(status().isUnauthorized());
                mvc.perform(get(snapshot).session(b)).andExpect(status().isNotFound());
                assertEquals(beforeSnapshot, requests.get());
                var payload = mvc.perform(get(snapshot).session(a)).andExpect(status().isOk())
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Cache-Control", "no-store"))
                        .andReturn().getResponse().getContentAsString();
                var captured = JSON.readTree(payload);
                assertEquals("E8SBER", captured.at("/positions/0/ticker").asText());
                assertEquals("Сбер E8", captured.at("/positions/0/instrumentName").asText());
                assertEquals("10000", captured.path("cashRub").asText());
                assertEquals("9007199254740993.000000001", captured.at("/positions/0/quantity").asText());
                assertEquals("FIXTURE002", captured.at("/positions/1/instrumentId").asText());
                assertEquals("-0.5", captured.at("/positions/1/quantity").asText());
                assertFalse(payload.contains(ACCOUNT));
                assertFalse(payload.contains(TOKEN));
                for (int size : new int[]{80, 320, 3_000}) {
                    portfolioSize.set(size);
                    var result = mvc.perform(get(snapshot).session(a)).andReturn().getResponse();
                    if (size == 3_000) assertEquals(503, result.getStatus(), "A very large reply remains bounded");
                    else if (size == 80) assertEquals(200, result.getStatus(), "Control below the old peer frame limit");
                    else if (result.getStatus() == 200) {
                        assertTrue(result.getContentAsByteArray().length > 65_535, "Cross the old per-field writeUTF limit too");
                        var rows = JSON.readTree(result.getContentAsString()).path("positions");
                        assertEquals(size, rows.size());
                        assertEquals("L".repeat(60) + "0319", rows.get(319).path("ticker").asText());
                        assertEquals("1.000000319", rows.get(319).path("quantity").asText());
                    } else assertEquals(503, result.getStatus());
                    if (size == 320) largeReplyStatus.set(result.getStatus());
                }
                portfolioSize.set(2);
                emptyPortfolio.set(true);
                mvc.perform(get(snapshot).session(a)).andExpect(status().isOk())
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.positions").isEmpty());
                emptyPortfolio.set(false);
                wrongPortfolio.set(true);
                mvc.perform(get(snapshot).session(a)).andExpect(status().isServiceUnavailable());
                wrongPortfolio.set(false);
                assertEquals("v1", keyVersion(brokerDb, id));
                keyV1.close();
                int beforeKeyRecovery = requests.get();
                mvc.perform(post(PATH + "/" + account + "/read-check").session(a).with(csrf().asHeader())).andExpect(status().isServiceUnavailable());
                assertEquals(beforeKeyRecovery, requests.get());
                // Recover key material separately and restart with v2 active, retaining v1 for old rows.
                try (var keyV2 = startKeys(keyAddress, keyBackup, "v2")) {
                mvc.perform(post(PATH + "/" + account + "/rotate-key").session(b).with(csrf().asHeader())).andExpect(status().isNotFound());
                mvc.perform(post(PATH + "/" + account + "/rotate-key").session(a).with(csrf().asHeader())).andExpect(status().isNoContent());
                assertEquals("v2", keyVersion(brokerDb, id));
                mvc.perform(post(PATH + "/" + account + "/read-check").session(b).with(csrf().asHeader())).andExpect(status().isNotFound());
                mvc.perform(post(PATH + "/" + account + "/read-check").session(a).with(csrf().asHeader())).andExpect(status().isNoContent());
                mvc.perform(delete(PATH + "/" + account).session(a).with(csrf().asHeader())).andExpect(status().isNoContent());
                replacement.set(true);
                var next = begin(a, account);
                id = next.path("depositId").asText();
                assertEquals(account, next.path("accountId").asText());
                assertEquals(204, deposit(browser, next, origin, NEW_TOKEN));
                list(a, id, OTHER);
                assertEquals("REVIEW_REQUIRED", choose(a, id, ACCOUNT), "Cannot choose an account absent from discovery");
                denyDiscovery.set(true);
                mvc.perform(post(PATH + "/drafts/" + id + "/choose").session(a).with(csrf().asHeader())
                        .contentType("application/json").content("{\"externalRef\":\"" + OTHER + "\"}"))
                        .andExpect(status().isServiceUnavailable());
                mvc.perform(get(snapshot).session(a)).andExpect(status().isNotFound());
                denyDiscovery.set(false);
                String preview = choose(a, id, OTHER);
                org.junit.jupiter.api.Assertions.assertAll(
                        () -> assertEquals("SNAPSHOT_ONLY", preview, "A verified current account can be viewed without joining its history"),
                        () -> mvc.perform(get(snapshot).session(a)).andExpect(status().isOk()),
                        () -> assertEquals(200, largeReplyStatus.get(), "A valid portfolio above the old 32 KiB frame limit is readable"));
                assertEquals("SNAPSHOT_ONLY", getState(a, id));
                assertEquals("SNAPSHOT_ONLY", choose(a, id, OTHER));
                assertEquals("REVIEW_REQUIRED", choose(a, id, ACCOUNT));
                long owner = authorityDb.sql("SELECT owner_id FROM broker_authority.connection WHERE account_id=:account")
                        .param("account",UUID.fromString(account)).query(Long.class).single();
                long chat = 621;
                String proof = "a".repeat(43);
                var code = telegram.issue(owner);
                telegram.confirm(owner,telegram.propose(code.code(),chat,proof).confirmationCode());
                String grant = telegram.result(chat,proof).orElseThrow().token();
                UUID firstBinding = bindingGeneration(owner);
                var bot = get("/api/telegram/ledger-accounts/"+account+"/broker-portfolio")
                        .header("X-Service-Key","synthetic-broker-workload-fixture")
                        .header("X-Telegram-Chat-Id",chat).header("X-Telegram-Grant",grant);
                mvc.perform(bot).andExpect(status().isNotFound());
                var share = PATH+"/"+account+"/telegram";
                UUID selectedDeposit=UUID.fromString(id);
                mvc.perform(shareChange(share, b, selectedDeposit, firstBinding, true)).andExpect(status().isNotFound());
                mvc.perform(put(share).session(a).contentType("application/json")
                        .content(shareBody(selectedDeposit, firstBinding, true))).andExpect(status().isForbidden());
                mvc.perform(shareChange(share, a, selectedDeposit, firstBinding, true)).andExpect(status().isOk());
                var shared = mvc.perform(bot).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
                assertEquals(captured.path("positions"),JSON.readTree(shared).path("positions"));
                // A re-enable while the RPC was in flight is a different consent.
                afterPortfolioRequest.set(() -> {
                    telegram.changeBrokerSharing(owner,UUID.fromString(account),selectedDeposit,firstBinding,false);
                    telegram.changeBrokerSharing(owner,UUID.fromString(account),selectedDeposit,firstBinding,true);
                });
                mvc.perform(bot).andExpect(status().isNotFound());
                mvc.perform(bot).andExpect(status().isOk());
                mvc.perform(shareChange(share, a, selectedDeposit, firstBinding, false)).andExpect(status().isOk());
                mvc.perform(bot).andExpect(status().isNotFound());
                mvc.perform(get(snapshot).session(b)).andExpect(status().isNotFound());
                mvc.perform(shareChange(share, a, selectedDeposit, firstBinding, true)).andExpect(status().isOk());
                afterPortfolioRequest.set(() -> telegram.revoke(chat,grant));
                mvc.perform(bot).andExpect(status().isUnauthorized());
                mvc.perform(shareChange(share, a, selectedDeposit, firstBinding, true)).andExpect(status().isConflict());
                mvc.perform(shareChange(share, a, selectedDeposit, firstBinding, false)).andExpect(status().isConflict());
                String secondProof="b".repeat(43);
                var secondCode=telegram.issue(owner);
                telegram.confirm(owner,telegram.propose(secondCode.code(),chat,secondProof).confirmationCode());
                var secondGrant=telegram.result(chat,secondProof).orElseThrow().token();
                mvc.perform(get("/api/telegram/ledger-accounts/"+account+"/broker-portfolio")
                        .header("X-Service-Key","synthetic-broker-workload-fixture").header("X-Telegram-Chat-Id",chat)
                        .header("X-Telegram-Grant",secondGrant)).andExpect(status().isNotFound());
                assertAll("stale consent after replacing a chat binding",
                        () -> assertStaleSharing(share, account, a, owner, selectedDeposit, firstBinding, chat, secondGrant),
                        () -> {
                            UUID secondBinding = bindingGeneration(owner);
                            long replacementChat = chat + 1;
                            String thirdProof = "c".repeat(43);
                            var thirdCode = telegram.issue(owner);
                            telegram.confirm(owner, telegram.propose(thirdCode.code(), replacementChat, thirdProof).confirmationCode());
                            String thirdGrant = telegram.result(replacementChat, thirdProof).orElseThrow().token();
                            assertStaleSharing(share, account, a, owner, selectedDeposit, secondBinding, replacementChat, thirdGrant);
                        });
                mvc.perform(post(PATH + "/drafts").session(a).with(csrf().asHeader()).contentType("application/json")
                        .content("{\"environment\":\"PRODUCTION\",\"accountId\":\"" + account + "\"}"))
                        .andExpect(status().isNotFound());
                mvc.perform(post(PATH + "/" + account + "/read-check").session(a).with(csrf().asHeader())).andExpect(status().isNotFound());
                mvc.perform(post(PATH + "/" + account + "/imports").session(a).with(csrf().asHeader()).contentType("application/json")
                        .content("{\"from\":\"2025-01-01T00:00:00Z\",\"to\":\"2025-02-01T00:00:00Z\"}"))
                        .andExpect(status().isOk());
                assertEquals(1, authorityDb.sql("SELECT count(*) FROM broker_authority.import_grant").query(Integer.class).single());
                assertEquals(ledger, ledger(account));
                assertEquals(1, portfolioDb.sql("SELECT count(*) FROM ledger_broker_account_ref").query(Integer.class).single());
                revokeOnPortfolio.set(true);
                mvc.perform(get(snapshot).session(a)).andExpect(status().isServiceUnavailable());
                revokeOnPortfolio.set(false);
                mvc.perform(get(snapshot).session(a)).andExpect(status().isNotFound());
                mvc.perform(get(PATH + "/drafts/" + id).session(a)).andExpect(status().isNotFound());

                var previous = begin(a, account);
                assertEquals(204, deposit(browser, previous, origin, NEW_TOKEN));
                var expired = previous.path("depositId").asText();
                authorityDb.sql("UPDATE broker_authority.connection SET expires_at=now()-interval '1 second' WHERE deposit_id=:id")
                        .param("id", UUID.fromString(expired)).update();
                mvc.perform(post(PATH + "/drafts/" + expired + "/choose").session(a).with(csrf().asHeader())
                        .contentType("application/json").content("{\"externalRef\":\"" + OTHER + "\"}"))
                        .andExpect(status().isNotFound());
                var verified = begin(a, account);
                id = verified.path("depositId").asText();
                assertEquals(204, deposit(browser, verified, origin, NEW_TOKEN));
                assertEquals("SNAPSHOT_ONLY", choose(a, id, OTHER));
                authorityDb.sql("""
                        INSERT INTO broker_authority.continuity_evidence(deposit_id,account_id,generation,external_ref,evidence_ref,expires_at)
                        VALUES (:deposit,:account,4,:ref,:proof,now()+interval '10 minutes')
                        """).param("deposit", UUID.fromString(id)).param("account", UUID.fromString(account)).param("ref", OTHER)
                        .param("proof", UUID.randomUUID()).update();
                assertEquals("ACTIVE", choose(a, id, OTHER));
                assertEquals("ACTIVE", choose(a, id, OTHER));
                assertEquals(ledger, ledger(account));
                revokeOnPortfolio.set(true);
                mvc.perform(get(snapshot).session(a)).andExpect(status().isServiceUnavailable());
                revokeOnPortfolio.set(false);
                // A fixture reset lets the original operations-probe revocation test exercise the same active generation.
                authorityDb.sql("UPDATE broker_authority.connection SET state='ACTIVE' WHERE account_id=:account")
                        .param("account", UUID.fromString(account)).update();
                revokeOnProbe.set(true);
                mvc.perform(post(PATH + "/" + account + "/read-check").session(a).with(csrf().asHeader())).andExpect(status().isServiceUnavailable());
                revokeOnProbe.set(false);
                int before = requests.get();
                mvc.perform(delete(PATH + "/" + account).session(a).with(csrf().asHeader())).andExpect(status().isNoContent());
                mvc.perform(post(PATH + "/" + account + "/read-check").session(a).with(csrf().asHeader())).andExpect(status().isNotFound());
                mvc.perform(get(snapshot).session(a)).andExpect(status().isNotFound());
                assertEquals(before, requests.get());
                assertEquals(ledger, ledger(account));
                assertEquals(1, portfolioDb.sql("SELECT count(*) FROM account_ledger").query(Integer.class).single());
                assertEquals(4, brokerDb.sql("SELECT count(*) FROM broker_sync.credential_envelope").query(Integer.class).single());
                var abandoned = begin(a, account);
                mvc.perform(post("/api/auth/logout").session(a).with(csrf().asHeader())).andExpect(status().isNoContent());
                assertEquals(403, deposit(browser, abandoned, origin));
                assertEquals(4, brokerDb.sql("SELECT count(*) FROM broker_sync.credential_envelope").query(Integer.class).single());
                if (browserScript != null) {
                    replacement.set(false);
                    if ("1".equals(System.getenv("E5_BROWSER_IMPORT"))) {
                        try (var kafka=new org.testcontainers.kafka.KafkaContainer("apache/kafka:4.1.2")) {
                            kafka.start();
                            runBrowserWithKafka(browserScript,browserPort,addresses[2],broker,kafka.getBootstrapServers(),brokerDb,brokerTx,imports);
                        }
                    } else runBrowser(browserScript, browserPort, addresses[2]);
                    assertEquals(2, portfolioDb.sql("SELECT count(*) FROM account_ledger").query(Integer.class).single());
                    assertEquals(5, brokerDb.sql("SELECT count(*) FROM broker_sync.credential_envelope").query(Integer.class).single());
                    assertEquals(1, authorityDb.sql("SELECT count(*) FROM broker_authority.connection WHERE state='REVOKED' AND external_ref IS NOT NULL").query(Integer.class).single());
                }
                assertFalse(unexpected.get());
                }
            } finally {
                beanFactory().destroySingleton("fixtureConnections");
            }
        } finally { source.stop(0); }
    }

    private UUID bindingGeneration(long owner) {
        return portfolioDb.sql("SELECT generation FROM telegram_binding WHERE user_id=:owner")
                .param("owner", owner).query(UUID.class).single();
    }

    private void assertStaleSharing(String share, String account, MockHttpSession session, long owner, UUID selection,
                                    UUID stale, long chat, String grant) throws Exception {
        var current = bindingGeneration(owner);
        assertNotEquals(stale, current);
        var readback = mvc.perform(get(share).session(session)).andExpect(status().isOk()).andReturn().getResponse();
        var state = JSON.readTree(readback.getContentAsString());
        assertEquals(selection.toString(), state.path("selection").asText());
        assertFalse(state.path("enabled").asBoolean());
        var bot = get("/api/telegram/ledger-accounts/" + account + "/broker-portfolio")
                .header("X-Service-Key", "synthetic-broker-workload-fixture")
                .header("X-Telegram-Chat-Id", chat).header("X-Telegram-Grant", grant);
        mvc.perform(bot).andExpect(status().isNotFound());
        int staleEnable = mvc.perform(shareChange(share, session, selection, stale, true)).andReturn().getResponse().getStatus();
        int readAfterStaleEnable = mvc.perform(bot).andReturn().getResponse().getStatus();
        mvc.perform(shareChange(share, session, selection, current, true)).andExpect(status().isOk());
        mvc.perform(bot).andExpect(status().isOk());
        int staleDisable = mvc.perform(shareChange(share, session, selection, stale, false)).andReturn().getResponse().getStatus();
        int readAfterStaleDisable = mvc.perform(bot).andReturn().getResponse().getStatus();
        var missing = put(share).session(session).with(csrf().asHeader()).contentType("application/json")
                .content("{\"enabled\":false,\"selection\":\"" + selection + "\"}");
        int missingVersion = mvc.perform(missing).andReturn().getResponse().getStatus();
        int readAfterMissingVersion = mvc.perform(bot).andReturn().getResponse().getStatus();
        mvc.perform(shareChange(share, session, selection, current, false)).andExpect(status().isOk());
        mvc.perform(bot).andExpect(status().isNotFound());
        assertAll("both writes must use the binding shown to the user",
                () -> assertEquals(409, staleEnable, "stale enable"),
                () -> assertEquals(404, readAfterStaleEnable, "no new approval on the replacement chat"),
                () -> assertEquals(409, staleDisable, "stale disable"),
                () -> assertEquals(200, readAfterStaleDisable, "fresh approval survives a stale disable"),
                () -> assertEquals(400, missingVersion, "binding version is required"),
                () -> assertEquals(200, readAfterMissingVersion, "fresh approval survives a missing version"),
                () -> assertEquals(current.toString(), state.path("bindingVersion").asText(), "GET exposes the displayed binding version"));
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder shareChange(
            String path, MockHttpSession session, UUID selection, UUID binding, boolean enabled) {
        return put(path).session(session).with(csrf().asHeader()).contentType("application/json")
                .content(shareBody(selection, binding, enabled));
    }

    private static String shareBody(UUID selection, UUID binding, boolean enabled) {
        return """
                {"selection":"%s","bindingVersion":"%s","enabled":%s}
                """.formatted(selection, binding, enabled);
    }

    private static Path keyStore() throws Exception {
        var file = temp.resolve("isolated-fixture-key-backup.p12");
        var password = "fixture-p12-password".toCharArray();
        try {
            var store = KeyStore.getInstance("PKCS12"); store.load(null, password);
            var keys = KeyGenerator.getInstance("AES"); keys.init(256);
            for (var alias : new String[]{"sandbox.v1", "sandbox.v2", "production.v1"}) {
                store.setKeyEntry(alias, keys.generateKey(), password, null);
            }
            try (var out = Files.newOutputStream(file)) { store.store(out, password); }
            return file;
        } finally { java.util.Arrays.fill(password, '\0'); }
    }

    private static BrokerPeer.Listener startKeys(InetSocketAddress bind, Path store, String version) throws Exception {
        return BrokerKeyService.listen(bind, temp.resolve("keys.p12"), temp.resolve("pass"), temp.resolve("broker.cer"), store, version, "v1");
    }

    private static String keyVersion(JdbcClient jdbc, String depositId) {
        return jdbc.sql("SELECT key_version FROM broker_sync.credential_envelope WHERE deposit_id=:deposit")
                .param("deposit", UUID.fromString(depositId)).query(String.class).single();
    }

    private void runBrowser(String script, int browserPort, int depositPort) throws Exception {
        var log = temp.resolve("browser-check.log");
        var qa = new ProcessBuilder("python", script, temp.toString(), Integer.toString(portfolioPort),
                Integer.toString(browserPort), Integer.toString(depositPort)).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(qa.waitFor(65, TimeUnit.SECONDS), "Browser check timed out");
            var result = Files.readString(log);
            assertEquals(0, qa.exitValue(), result);
            var evidence = result.lines().filter(line -> line.startsWith("E52_BROWSER_OK ")).findFirst();
            assertTrue(evidence.isPresent(), "Browser check did not emit evidence");
            System.out.println(evidence.orElseThrow());
            result.lines().filter(line -> line.startsWith("E5_BROWSER_IMPORT_OK ")).forEach(System.out::println);
        } finally { if (qa.isAlive()) qa.destroyForcibly(); }
    }

    private AutoCloseable startPortfolio(DriverManagerDataSource ds, String[] endpoints) throws Exception {
        var runtimeRef=new java.util.concurrent.atomic.AtomicReference<BrokerAuthority>();
        receiver=new com.mikhail.portfolio.events.BrokerImportInbox(portfolioDb,JSON,portfolioTx,ledger,runtimeRef::get);
        var runtime = BrokerConnectionRuntime.start(portfolioDb, portfolioTx, ds, temp, endpoints,receiver);
        runtimeRef.set(runtime.authority());
        try {
            beanFactory().registerSingleton("fixtureConnections", runtime.connections());
            return runtime;
        } catch (RuntimeException failed) { runtime.close(); throw failed; }
    }

    private org.springframework.beans.factory.support.DefaultListableBeanFactory beanFactory() {
        return (org.springframework.beans.factory.support.DefaultListableBeanFactory)
                ((org.springframework.context.ConfigurableApplicationContext) context).getBeanFactory();
    }

    private void runBrowserWithKafka(String script,int browserPort,int depositPort,
            com.mikhail.brokersync.credentials.BrokerCredentialRuntime broker,String brokers,JdbcClient brokerDb,
            org.springframework.transaction.support.TransactionTemplate brokerTx,com.mikhail.brokersync.ImportAcquisition imports) throws Exception {
        var topics=java.util.List.of(com.mikhail.common.events.BrokerImportV1.PAGE,com.mikhail.common.events.BrokerImportV1.TERMINAL,
                com.mikhail.common.events.BrokerImportV1.CONFLICT,com.mikhail.common.events.BrokerImportV1.ACK);
        try (var admin=org.apache.kafka.clients.admin.Admin.create(java.util.Map.of("bootstrap.servers",brokers))) {
            admin.createTopics(topics.stream().flatMap(topic -> java.util.stream.Stream.of(topic,topic+".dlq"))
                    .map(topic -> new org.apache.kafka.clients.admin.NewTopic(topic,1,(short)1)).toList()).all().get(15,TimeUnit.SECONDS);
        }
        var conn=new com.mikhail.events.KafkaConnection(brokers,"PLAINTEXT","","",false);
        try (var sender=conn.producer();
             var reader=new com.mikhail.events.KafkaInboxPoller(conn,"e5-browser",topics.subList(0,3),sender,receiver::record);
             var ackReader=new com.mikhail.events.KafkaInboxPoller(conn,"e5-browser-ack",topics.subList(3,4),sender,
                     new com.mikhail.brokersync.ImportAckInbox(brokerDb,brokerTx,JSON)::record);
             var executor=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var relay=com.mikhail.brokersync.ImportKafka.relay(brokerDb,brokerTx,sender,imports,() -> broker);
            var receipts=new com.mikhail.events.PollingRelay(new com.mikhail.events.Outbox(portfolioDb,"portfolio_outbox"),portfolioTx,sender,8);
            var keep=new AtomicBoolean(true);
            var worker=executor.submit(() -> {
                while (keep.get()) { relay.once(); reader.once(); receipts.once(); ackReader.once(); }
            });
            try {
                runBrowser(script,browserPort,depositPort);
                assertEquals(1,portfolioDb.sql("SELECT count(*) FROM broker_import_job WHERE reviewed_through=1").query(Integer.class).single());
            } finally { keep.set(false); worker.get(12,TimeUnit.SECONDS); }
        }
    }

    private MockHttpSession login() throws Exception {
        var email = UUID.randomUUID() + "@fixture.invalid";
        mvc.perform(post("/api/auth/register").with(csrf().asHeader()).contentType("application/json")
                .content("{\"email\":\"" + email + "\",\"password\":\"synthetic-long-password\"}"))
                .andExpect(status().isCreated());
        return (MockHttpSession) mvc.perform(post("/api/auth/login").with(csrf().asHeader()).param("email", email)
                .param("password", "synthetic-long-password")).andExpect(status().isNoContent()).andReturn().getRequest().getSession(false);
    }
    private tools.jackson.databind.JsonNode begin(MockHttpSession s, String account) throws Exception {
        return JSON.readTree(mvc.perform(post(PATH + "/drafts").session(s).with(csrf().asHeader()).contentType("application/json")
                .content("{\"environment\":\"SANDBOX\"" + (account == null ? "" : ",\"accountId\":\"" + account + "\"") + "}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }
    private static int deposit(HttpClient browser, tools.jackson.databind.JsonNode draft, String origin) throws Exception {
        return deposit(browser, draft, origin, TOKEN);
    }
    private static int deposit(HttpClient browser, tools.jackson.databind.JsonNode draft, String origin, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(draft.path("endpoint").asText())).timeout(Duration.ofSeconds(5))
                .header("Origin", origin).header("Authorization", "Bearer " + draft.path("permit").asText())
                .header("X-Deposit-Session", draft.path("proof").asText()).header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofString(token)).build();
        var response = browser.send(request, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(0, response.body().length);
        return response.statusCode();
    }
    private String getState(MockHttpSession session, String id) throws Exception {
        return JSON.readTree(mvc.perform(get(PATH + "/drafts/" + id).session(session)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray()).path("state").asText();
    }
    private void list(MockHttpSession session, String id, String expected) throws Exception {
        var data = mvc.perform(post(PATH + "/drafts/" + id + "/accounts").session(session).with(csrf().asHeader()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        assertEquals(expected, JSON.readTree(data).get(0).asText());
    }
    private String choose(MockHttpSession session, String id, String ref) throws Exception {
        return JSON.readTree(mvc.perform(post(PATH + "/drafts/" + id + "/choose").session(session).with(csrf().asHeader())
                .contentType("application/json").content("{\"externalRef\":\"" + ref + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).path("state").asText();
    }
    private UUID ledger(String account) {
        return portfolioDb.sql("SELECT id FROM account_ledger WHERE account_id=:a").param("a", UUID.fromString(account)).query(UUID.class).single();
    }
    static DriverManagerDataSource ds(PostgreSQLContainer<?> c) { return new DriverManagerDataSource(c.getJdbcUrl(), c.getUsername(), c.getPassword()); }
    static int free() throws Exception { try (var s = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) { return s.getLocalPort(); } }
    static String base(int port) { return "https://127.0.0.1:" + port; }
}
