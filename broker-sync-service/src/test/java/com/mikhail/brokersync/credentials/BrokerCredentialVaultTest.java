package com.mikhail.brokersync.credentials;

import com.mikhail.brokersync.tinvest.TInvestOperationsClient;
import com.mikhail.brokersync.tinvest.TInvestOperationsConfig;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = "spring.flyway.locations=classpath:db/broker/migration,classpath:db/broker/roles")
@Testcontainers
class BrokerCredentialVaultTest {
    private static final String VAULT = "com.mikhail.brokersync.credentials.BrokerCredentialVault";
    private static final String TOKEN = "synthetic-e52-not-a-broker-token";
    private static final String ACCOUNT = "fixture-source-account";
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:17-alpine")
            .withInitScript("broker-runtime-fixture.sql");
    @DynamicPropertySource static void db(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", PG::getJdbcUrl);
        r.add("spring.datasource.username", PG::getUsername);
        r.add("spring.datasource.password", PG::getPassword);
    }

    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;
    private final UUID deposit = UUID.randomUUID();
    private final UUID connection = UUID.randomUUID();
    private final long owner = 42L;
    private final UUID localAccount = UUID.randomUUID();
    private final UUID run = UUID.randomUUID();
    private final Map<String, SecretKeySpec> keys = new HashMap<>();
    private final AtomicInteger unwraps = new AtomicInteger();
    private String active = "fixture-v1";
    private volatile long permittedGeneration = 1;
    private volatile boolean unavailable;
    private volatile boolean revokeOnUnwrap;
    private boolean failWrap;
    private Object vault;

    @BeforeEach void keys() {
        var random = new SecureRandom();
        for (String id : new String[]{"fixture-v1", "fixture-v2"}) {
            var bytes = new byte[32];
            random.nextBytes(bytes);
            keys.put(id, new SecretKeySpec(bytes, "AES"));
            Arrays.fill(bytes, (byte) 0);
        }
    }

    @Test void tlsDepositReachesOnlyItsReservedEncryptedRowAndDiscoveryDoesNotGrantARun(@TempDir Path temp) throws Throwable {
        var bound = scope(deposit, connection, owner, localAccount, "PRODUCTION", 1);
        var configuredVault = vault();
        var fixture = TlsCredentialDepositTest.certificate(temp);
        var server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(fixture.server()));
        var broker = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new AtomicInteger();
        var stored = new AtomicBoolean();
        var correctlyAuthorized = new AtomicBoolean();
        var origin = "https://portfolio.fixture.invalid";
        var permit = "synthetic-bound-permit";
        var proof = "synthetic-bound-proof";
        BiFunction<String, String, Object> reserve = (p, s) -> permit.equals(p) && proof.equals(s)
                && stored.compareAndSet(false, true) ? bound : null;
        try {
            var factory = Class.forName("com.mikhail.brokersync.credentials.TlsCredentialDeposit")
                    .getMethod("forVault", URI.class, BiFunction.class, configuredVault.getClass());
            server.createContext("/", (HttpHandler) factory.invoke(null, URI.create(origin), reserve, configuredVault));
        } catch (NoSuchMethodException absent) {
            server.stop(0);
            broker.stop(0);
            throw new AssertionError("E5.2 TLS to vault integration is absent", absent);
        }
        broker.createContext("/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                correctlyAuthorized.set(exchange.getRequestURI().getPath().endsWith(".UsersService/GetAccounts")
                        && ("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization")));
                var response = ("{\"accounts\":[{\"id\":\"" + ACCOUNT
                        + "\",\"status\":\"ACCOUNT_STATUS_OPEN\",\"accessLevel\":\"ACCOUNT_ACCESS_LEVEL_READ_ONLY\"}]}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        broker.start();
        var address = URI.create("http://127.0.0.1:" + broker.getAddress().getPort() + "/rest/");
        try (var client = HttpClient.newBuilder().sslContext(fixture.client()).proxy(HttpClient.Builder.NO_PROXY).build();
             var discovery = loopback(TInvestOperationsConfig.Environment.PRODUCTION, address)) {
            var endpoint = URI.create("https://127.0.0.1:" + server.getAddress().getPort() + "/credential-deposit");
            var post = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(3)).header("Origin", origin)
                    .header("Content-Type", "application/octet-stream").header("Authorization", "Bearer " + permit)
                    .header("X-Deposit-Session", proof).POST(HttpRequest.BodyPublishers.ofString(TOKEN)).build();
            var response = client.send(post, HttpResponse.BodyHandlers.ofString());
            assertEquals(204, response.statusCode());
            assertTrue(response.body().isEmpty());
            assertEquals(403, client.send(post, HttpResponse.BodyHandlers.discarding()).statusCode());
            assertFalse(new String((byte[]) row(deposit).get("ciphertext"), StandardCharsets.UTF_8).contains(TOKEN));

            assertFailure("DENIED", () -> discover(bound, UUID.randomUUID(), discovery));
            assertEquals(0, unwraps.get());
            assertEquals(0, requests.get());
            assertEquals(List.of(ACCOUNT), discover(bound, deposit, discovery));
            assertEquals(1, requests.get());
            assertTrue(correctlyAuthorized.get(), "Unexpected loopback RPC or missing credential");
            assertFailure("DENIED", () -> onRole("readOperations", new Class<?>[]{bound.getClass(), UUID.class,
                            TInvestOperationsClient.class, TInvestOperationsClient.Query.class}, bound, deposit, discovery,
                    new TInvestOperationsClient.Query(ACCOUNT, null, null, null, null)));
            assertEquals(1, requests.get());
        } finally {
            server.stop(0);
            broker.stop(0);
        }
    }

    private Object discover(Object scope, UUID request, TInvestOperationsClient client) throws Throwable {
        return onRole("discoverAccounts", new Class<?>[]{scope.getClass(), UUID.class, TInvestOperationsClient.class}, scope, request, client);
    }

    @Test void sealedRowDoesNotContainPlaintextAndDuplicateDepositCannotOverwriteIt() throws Throwable {
        Object scope = scope(deposit, connection, owner, localAccount, "PRODUCTION", 1);
        assertEquals("STORED", deposit(scope, TOKEN));
        assertEquals("ALREADY_STORED", deposit(scope, "fixture-replacement-not-applied"));
        assertContent(scope, TOKEN);
        var row = row(deposit);
        assertEquals(1L, row.get("revision"));
        assertEquals("fixture-v1", row.get("key_version"));
        assertEquals(12, ((byte[]) row.get("nonce")).length);
        assertFalse(new String((byte[]) row.get("ciphertext"), StandardCharsets.UTF_8).contains(TOKEN));
        assertEquals(40, ((byte[]) row.get("wrapped_dek")).length);
    }

    @Test void credentialEnvelopeUsesThePortfolioOwnerIdType() {
        assertEquals("bigint", jdbc.sql("""
                SELECT data_type FROM information_schema.columns
                WHERE table_schema='broker_sync' AND table_name='credential_envelope' AND column_name='owner_id'
                """).query(String.class).single());
    }

    @Test void onePermitGenerationCannotStoreTwoCredentialsWithDifferentDepositIds() throws Throwable {
        Object scope = scope(deposit, connection, owner, localAccount, "PRODUCTION", 1);
        assertEquals("STORED", deposit(scope, TOKEN));
        Object sameGeneration = scope(UUID.randomUUID(), connection, owner, localAccount, "PRODUCTION", 1);
        assertFailure("DENIED", () -> deposit(sameGeneration, "fixture-replacement-not-applied"));
        assertEquals(1, jdbc.sql("SELECT count(*) FROM broker_sync.credential_envelope WHERE connection_id=:id")
                .param("id", connection).query(Integer.class).single());
        assertContent(scope, TOKEN);
    }

    @Test void changesInOwnerEnvironmentOrRequestedExternalAccountCannotAccessCredentialOrUnwrap() throws Throwable {
        Object scope = scope(deposit, connection, owner, localAccount, "PRODUCTION", 1);
        assertEquals("STORED", deposit(scope, TOKEN));
        for (Object wrong : new Object[]{scope(deposit, connection, owner + 1, localAccount, "PRODUCTION", 1),
                                        scope(deposit, connection, owner, localAccount, "SANDBOX", 1)}) {
            assertFailure("DENIED", () -> use(wrong, ACCOUNT, p -> fail("Unauthorized consumer called")));
        }
        assertFailure("DENIED", () -> use(scope, "other-fixture-account", p -> fail("Wrong account consumer called")));
        assertEquals(0, unwraps.get());
        assertContent(scope, TOKEN);
    }

    @Test void freshAuthorityAfterUnwrapDiscardsAResultWhenGenerationWasRevoked() throws Throwable {
        Object scope = scope(deposit, connection, owner, localAccount, "PRODUCTION", 1);
        assertEquals("STORED", deposit(scope, TOKEN));
        revokeOnUnwrap = true;
        assertFailure("DENIED", () -> use(scope, ACCOUNT, p -> fail("Revoked consumer called")));
        assertEquals(1, unwraps.get());
        assertFailure("DENIED", () -> use(scope, ACCOUNT, p -> fail("Old generation called")));
        assertEquals(1, unwraps.get());
        assertEquals(1L, row(deposit).get("revision"));
    }

    @Test void vaultBackedRunStopsAtRevocationAndRejectsCrossEnvironmentBeforeUnwrap() throws Throwable {
        var scope = scope(deposit, connection, owner, localAccount, "PRODUCTION", 1);
        assertEquals("STORED", deposit(scope, TOKEN));
        var query = new TInvestOperationsClient.Query(ACCOUNT, null, null, null, null);
        var count = new AtomicInteger();
        var correctlyAuthorized = new AtomicBoolean(true);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                if (!("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    correctlyAuthorized.set(false);
                }
                int call = count.incrementAndGet();
                byte[] body = (call == 1 ? "{\"hasNext\":true,\"nextCursor\":\"A\",\"items\":[{\"id\":\"first\"}]}"
                        : "{\"hasNext\":false,\"items\":[]}").getBytes(StandardCharsets.UTF_8);
                permittedGeneration = 2;
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        var address = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/rest/");
        try (var sandbox = loopback(TInvestOperationsConfig.Environment.SANDBOX, address);
             var production = loopback(TInvestOperationsConfig.Environment.PRODUCTION, address)) {
            assertFailure("DENIED", () -> readOperations(scope, sandbox, query));
            assertEquals(0, unwraps.get());
            assertEquals(0, count.get());
            assertFailure("DENIED", () -> readOperations(scope, production, query));
            assertEquals(1, count.get());
            assertTrue(correctlyAuthorized.get(), "Loopback request did not use the test credential");
            assertFailure("DENIED", () -> readOperations(scope, production, query));
            assertEquals(1, count.get());
            assertEquals(1L, row(deposit).get("revision"));
        } finally {
            server.stop(0);
        }
    }

    private static TInvestOperationsClient loopback(TInvestOperationsConfig.Environment environment, URI address) {
        return new TInvestOperationsClient(TInvestOperationsConfig.loopback(environment, address, Duration.ofSeconds(2), Duration.ofSeconds(4)));
    }

    private Object readOperations(Object scope, TInvestOperationsClient client, TInvestOperationsClient.Query query) throws Throwable {
        return onRole("readOperations", new Class<?>[]{scope.getClass(), UUID.class, TInvestOperationsClient.class,
                TInvestOperationsClient.Query.class}, scope, run, client, query);
    }

    @Test void rotatedKeyIsReadByVersionAndStaleOrFailedRotationDoesNotReplaceCurrentRow() throws Throwable {
        Object scope = scope(deposit, connection, owner, localAccount, "PRODUCTION", 1);
        assertEquals("STORED", deposit(scope, TOKEN));
        var before = row(deposit);
        active = "fixture-v2";
        failWrap = true;
        assertFailure("KEY_UNAVAILABLE", () -> rotate(scope, 1));
        assertEquals(1L, row(deposit).get("revision"));
        failWrap = false;
        assertEquals("ROTATED", rotate(scope, 1));
        assertEquals("STALE", rotate(scope, 1));
        keys.remove("fixture-v1");
        assertContent(scope, TOKEN);
        var after = row(deposit);
        assertEquals(2L, after.get("revision"));
        assertEquals("fixture-v2", after.get("key_version"));
        assertArrayEquals((byte[]) before.get("ciphertext"), (byte[]) after.get("ciphertext"));
        assertFalse(Arrays.equals((byte[]) before.get("wrapped_dek"), (byte[]) after.get("wrapped_dek")));
    }

    @Test void twoEligibleConcurrentRotationsCommitOnlyOneRevision() throws Throwable {
        Object scope = scope(deposit, connection, owner, localAccount, "PRODUCTION", 1);
        assertEquals("STORED", deposit(scope, TOKEN));
        active = "fixture-v2";
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> awaitRotate(scope, start));
            var second = pool.submit(() -> awaitRotate(scope, start));
            start.countDown();
            assertEquals(java.util.Set.of("ROTATED", "STALE"),
                    java.util.Set.of(first.get(8, TimeUnit.SECONDS), second.get(8, TimeUnit.SECONDS)));
        }
        assertEquals(2L, row(deposit).get("revision"));
        assertContent(scope, TOKEN);
    }

    @Test void copiedEnvelopeCannotBeUsedForAnotherDepositEvenWithItsOwnAuthorization() throws Throwable {
        Object first = scope(deposit, connection, owner, localAccount, "PRODUCTION", 1);
        assertEquals("STORED", deposit(first, TOKEN));
        UUID otherDeposit = UUID.randomUUID();
        Object other = scope(otherDeposit, UUID.randomUUID(), owner, localAccount, "PRODUCTION", 1);
        assertEquals("STORED", deposit(other, "fixture-other-secret"));
        assertContent(other, "fixture-other-secret");
        jdbc.sql("""
                UPDATE broker_sync.credential_envelope dst SET (nonce, ciphertext, wrapped_dek, key_version) =
                    (src.nonce, src.ciphertext, src.wrapped_dek, src.key_version)
                FROM broker_sync.credential_envelope src WHERE dst.deposit_id=:dst AND src.deposit_id=:src
                """).param("dst", otherDeposit).param("src", deposit).update();
        assertFailure("INVALID_ENVELOPE", () -> use(other, ACCOUNT, p -> fail("Swapped secret was used")));
        assertContent(first, TOKEN);
    }

    @Test void restoredDatabaseRequiresExactKeyAndCurrentIndependentAuthority(@TempDir Path temp) throws Throwable {
        Object scope = scope(deposit, connection, owner, localAccount, "PRODUCTION", 1);
        assertEquals("STORED", deposit(scope, TOKEN));
        String backup = "/tmp/e52-credential-fixture.dump";
        String restored = "e52_restored";
        pg("pg_dump", "-U", PG.getUsername(), "-Fc", "-f", backup, PG.getDatabaseName());
        var keyBackup = temp.resolve("separate-fixture-key-backup.p12");
        fixtureKeyBackup(keyBackup, false);
        active = "fixture-v2";
        assertEquals("ROTATED", rotate(scope, 1));
        pg("createdb", "-U", PG.getUsername(), restored);
        try {
            pg("pg_restore", "-U", PG.getUsername(), "--exit-on-error", "-d", restored, backup);
            var oldJdbc = jdbc;
            var oldTx = tx;
            try {
                assertEquals("fixture-v2", row(deposit).get("key_version"));
                var ds = new DriverManagerDataSource("jdbc:postgresql://" + PG.getHost() + ":"
                        + PG.getMappedPort(5432) + "/" + restored, PG.getUsername(), PG.getPassword());
                jdbc = JdbcClient.create(ds);
                tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
                vault = null;
                assertEquals("fixture-v1", row(deposit).get("key_version"));
                assertNotNull(keys.remove("fixture-v1"));
                assertFailure("KEY_UNAVAILABLE", () -> use(scope, ACCOUNT, p -> fail("Missing key used")));
                fixtureKeyBackup(keyBackup, true);
                assertContent(scope, TOKEN);
                unavailable = true;
                assertFailure("AUTHORITY_UNAVAILABLE", () -> use(scope, ACCOUNT, p -> fail("Unavailable authority passed")));
                unavailable = false;
                permittedGeneration = 2;
                assertFailure("DENIED", () -> use(scope, ACCOUNT, p -> fail("Restored generation passed")));
                assertEquals("fixture-v1", row(deposit).get("key_version"));
            } finally {
                jdbc = oldJdbc;
                tx = oldTx;
                vault = null;
            }
        } finally {
            pg("dropdb", "-U", PG.getUsername(), restored);
        }
    }

    // Test-only backup outside PostgreSQL. Exercises distinct key recovery, not production key custody.
    private void fixtureKeyBackup(Path path, boolean restore) throws Exception {
        char[] password = "synthetic-e52-p12-password".toCharArray();
        try {
            var backup = KeyStore.getInstance("PKCS12");
            if (restore) {
                try (var in = Files.newInputStream(path)) { backup.load(in, password); }
                keys.put("fixture-v1", (SecretKeySpec) backup.getKey("fixture-v1", password));
            } else {
                backup.load(null, password);
                backup.setKeyEntry("fixture-v1", keys.get("fixture-v1"), password, null);
                try (var out = Files.newOutputStream(path)) { backup.store(out, password); }
            }
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    private static void pg(String... command) throws Exception {
        var result = PG.execInContainer(command);
        assertEquals(0, result.getExitCode(), "Fixture step failed: " + command[0]);
    }

    private String awaitRotate(Object scope, CountDownLatch start) throws Exception {
        assertTrue(start.await(5, TimeUnit.SECONDS));
        try { return rotate(scope, 1); }
        catch (Exception failure) { throw failure; }
        catch (Throwable failure) { throw new AssertionError(failure); }
    }

    private Map<String, Object> row(UUID id) {
        return jdbc.sql("SELECT revision,key_version,ciphertext,wrapped_dek,nonce FROM broker_sync.credential_envelope WHERE deposit_id=:id")
                .param("id", id).query().singleRow();
    }

    private void assertContent(Object scope, String expected) throws Throwable {
        var buffer = new byte[1][];
        use(scope, ACCOUNT, p -> {
            assertTrue(Arrays.equals(expected.getBytes(StandardCharsets.UTF_8), p), "Decrypted fixture did not match");
            buffer[0] = p;
        });
        assertNotNull(buffer[0]);
        assertArrayEquals(new byte[buffer[0].length], buffer[0]);
    }

    private void assertFailure(String code, org.junit.jupiter.api.function.Executable action) {
        RuntimeException failure = assertThrows(RuntimeException.class, action);
        assertEquals(code, assertDoesNotThrow(() -> failure.getClass().getMethod("code").invoke(failure)).toString());
        assertFalse(failure.toString().contains(TOKEN));
        assertNull(failure.getCause());
    }

    // Test-only adapter permits missing-capability RED on the same base as E5.1.
    private Class<?> type(String suffix) throws ClassNotFoundException {
        try { return Class.forName(VAULT + suffix); }
        catch (ClassNotFoundException e) { throw new AssertionError("E5.2 vault is absent"); }
    }

    private Object scope(UUID d, UUID c, long o, UUID a, String env, long g) throws Throwable {
        var scope = type("$Scope");
        var environment = type("$Environment");
        return scope.getConstructor(UUID.class, UUID.class, long.class, UUID.class, environment, long.class)
                .newInstance(d, c, o, a, environment.getField(env).get(null), g);
    }

    private Object vault() throws Throwable {
        if (vault != null) return vault;
        var gateType = type("$Authority");
        var keysType = type("$WrappingKeys");
        var gate = Proxy.newProxyInstance(gateType.getClassLoader(), new Class<?>[]{gateType}, (p, method, args) -> {
            if (unavailable) throw new IllegalStateException(TOKEN);
            var scope = args[1];
            return owner == (long) scope.getClass().getMethod("ownerId").invoke(scope)
                    && localAccount.equals(scope.getClass().getMethod("accountId").invoke(scope))
                    && "PRODUCTION".equals(scope.getClass().getMethod("environment").invoke(scope).toString())
                    && (long) scope.getClass().getMethod("generation").invoke(scope) == permittedGeneration
                    && switch (args[0].toString()) {
                        case "READ" -> run.equals(args[2]) && ACCOUNT.equals(args[3]);
                        case "DISCOVER" -> deposit.equals(args[2]) && args[3] == null;
                        default -> true;
                    };
        });
        var wrapping = Proxy.newProxyInstance(keysType.getClassLoader(), new Class<?>[]{keysType}, (p, method, args) -> {
            if (method.getName().equals("activeVersion")) return active;
            var key = keys.get(args[1]);
            if (key == null) throw new IllegalStateException(TOKEN);
            var cipher = Cipher.getInstance("AESWrap");
            if (method.getName().equals("wrap")) {
                if (failWrap) throw new IllegalStateException(TOKEN);
                cipher.init(Cipher.WRAP_MODE, key);
                return cipher.wrap(new SecretKeySpec((byte[]) args[2], "AES"));
            }
            unwraps.incrementAndGet();
            if (revokeOnUnwrap) permittedGeneration = 2;
            cipher.init(Cipher.UNWRAP_MODE, key);
            return cipher.unwrap((byte[]) args[2], "AES", Cipher.SECRET_KEY).getEncoded();
        });
        return vault = type("").getConstructor(JdbcClient.class, gateType, keysType).newInstance(jdbc, gate, wrapping);
    }

    private String deposit(Object scope, String value) throws Throwable {
        var input = value.getBytes(StandardCharsets.UTF_8);
        var result = onRole("deposit", new Class<?>[]{scope.getClass(), byte[].class}, scope, input).toString();
        assertArrayEquals(new byte[input.length], input);
        return result;
    }

    private String rotate(Object scope, long revision) throws Throwable {
        return onRole("rotate", new Class<?>[]{scope.getClass(), long.class}, scope, revision).toString();
    }

    private void use(Object scope, String externalAccount, Consumer<byte[]> use) throws Throwable {
        onRole("useForRead", new Class<?>[]{scope.getClass(), UUID.class, String.class, Consumer.class}, scope, run, externalAccount, use);
    }

    private Object onRole(String operation, Class<?>[] params, Object... args) throws Throwable {
        var instance = vault();
        final java.lang.reflect.Method method;
        try { method = instance.getClass().getDeclaredMethod(operation, params); }
        catch (NoSuchMethodException absent) { throw new AssertionError("E5.2 vault read integration is absent", absent); }
        method.setAccessible(true);
        try {
            return tx.execute(status -> {
                jdbc.sql("SET LOCAL ROLE broker_runtime").update();
                assertEquals("broker_runtime", jdbc.sql("SELECT current_user").query(String.class).single());
                try { return method.invoke(instance, args); }
                catch (InvocationTargetException e) { throw new Reflected(e.getCause()); }
                catch (IllegalAccessException e) { throw new AssertionError(e); }
            });
        } catch (Reflected e) { throw e.getCause(); }
    }

    private static final class Reflected extends RuntimeException {
        Reflected(Throwable cause) { super(cause); }
    }
}
