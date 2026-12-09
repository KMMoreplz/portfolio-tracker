package com.mikhail.brokersync.credentials;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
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
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class TlsCredentialDepositTest {
    private static final String PATH = "/credential-deposit";
    private static final String ORIGIN = "https://portfolio.fixture.invalid";
    private static final String PERMIT = "fixture-deposit-permit-0001";
    private static final String PROOF = "fixture-session-proof-0001";
    private static final String TOKEN = "synthetic-token-tls-e52";
    private static SSLContext serverContext;
    private static SSLContext clientContext;
    private final AtomicInteger reserved = new AtomicInteger();
    private final AtomicInteger stored = new AtomicInteger();
    private final AtomicReference<byte[]> input = new AtomicReference<>();

    @BeforeAll static void fixtureCertificate(@TempDir Path temp) throws Exception {
        var fixture = certificate(temp);
        serverContext = fixture.server();
        clientContext = fixture.client();
    }

    static TlsFixture certificate(Path temp) throws Exception {
        char[] password = "fixture-local-p12".toCharArray();
        var p12 = temp.resolve("deposit.p12");
        var keytool = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool");
        var process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "fixture", "-keyalg", "EC",
                "-groupname", "secp256r1", "-dname", "CN=127.0.0.1", "-ext", "SAN=ip:127.0.0.1", "-validity", "1",
                "-storetype", "PKCS12", "-keystore", p12.toString(), "-storepass", new String(password), "-noprompt")
                .redirectErrorStream(true).start();
        assertTrue(process.waitFor(12, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        var serverKeys = KeyStore.getInstance("PKCS12");
        try (InputStream p = Files.newInputStream(p12)) { serverKeys.load(p, password); }
        var km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        km.init(serverKeys, password);
        Arrays.fill(password, '\0');
        var server = SSLContext.getInstance("TLS");
        server.init(km.getKeyManagers(), null, null);
        var trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("fixture", serverKeys.getCertificate("fixture"));
        var tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tm.init(trust);
        var client = SSLContext.getInstance("TLS");
        client.init(null, tm.getTrustManagers(), null);
        return new TlsFixture(server, client);
    }

    record TlsFixture(SSLContext server, SSLContext client) {}

    @Test void tlsAcceptsExactlyOneAuthorizedDepositAndResponseNeverReturnsSecret() throws Exception {
        serve(true, (client, endpoint) -> {
            var first = request(endpoint, ORIGIN, PERMIT, PROOF, TOKEN);
            assertSafe(204, client.send(first, HttpResponse.BodyHandlers.ofString()));
            assertSafe(403, client.send(first, HttpResponse.BodyHandlers.ofString()));
            assertEquals(1, stored.get());
            assertEquals(2, reserved.get());
            assertArrayEquals(new byte[TOKEN.length()], input.get());
        });
    }

    @Test void wrongOriginOrProofAndQueryNeverDeposit() throws Exception {
        serve(true, (client, endpoint) -> {
            assertSafe(403, client.send(request(endpoint, "https://other.invalid", PERMIT, PROOF, TOKEN), HttpResponse.BodyHandlers.ofString()));
            assertSafe(403, client.send(request(endpoint, ORIGIN, PERMIT, "fixture-invalid-proof", TOKEN), HttpResponse.BodyHandlers.ofString()));
            assertSafe(404, client.send(request(URI.create(endpoint + "?not-a-deposit"), ORIGIN, PERMIT, PROOF, TOKEN), HttpResponse.BodyHandlers.ofString()));
            assertEquals(1, reserved.get());
            assertEquals(0, stored.get());
        });
    }

    @Test void oversizeAndPlainHttpNeverReachTheSecretStore() throws Exception {
        serve(true, (client, endpoint) -> {
            assertSafe(413, client.send(request(endpoint, ORIGIN, PERMIT, PROOF, "x".repeat(5000)), HttpResponse.BodyHandlers.ofString()));
            assertEquals(0, stored.get());
        });
        serve(false, (client, endpoint) -> {
            var forwarded = HttpRequest.newBuilder(endpoint).header("Origin", ORIGIN).header("Content-Type", "application/octet-stream")
                    .header("X-Forwarded-Proto", "https").header("Authorization", "Bearer " + PERMIT)
                    .header("X-Deposit-Session", PROOF).POST(HttpRequest.BodyPublishers.ofString(TOKEN)).build();
            assertSafe(403, client.send(forwarded, HttpResponse.BodyHandlers.ofString()));
            assertEquals(0, reserved.get());
        });
    }

    @Test void preflightAllowsOnlyTheDepositOriginMethodAndHeadersWithoutReserving() throws Exception {
        serve(true, (client, endpoint) -> {
            var allowed = client.send(preflight(endpoint, ORIGIN, "authorization,content-type,x-deposit-session"),
                    HttpResponse.BodyHandlers.ofString());
            assertSafe(204, allowed);
            assertEquals(ORIGIN, allowed.headers().firstValue("Access-Control-Allow-Origin").orElseThrow());
            assertEquals("POST", allowed.headers().firstValue("Access-Control-Allow-Methods").orElseThrow());
            assertEquals("Authorization, Content-Type, X-Deposit-Session", allowed.headers().firstValue("Access-Control-Allow-Headers").orElseThrow());
            assertTrue(allowed.headers().firstValue("Access-Control-Allow-Credentials").isEmpty());
            var denied = client.send(preflight(endpoint, ORIGIN, "authorization,x-extra"), HttpResponse.BodyHandlers.ofString());
            assertSafe(403, denied);
            assertTrue(denied.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
            var wrongOrigin = client.send(preflight(endpoint, "https://different.invalid", "authorization"),
                    HttpResponse.BodyHandlers.ofString());
            assertSafe(403, wrongOrigin);
            assertTrue(wrongOrigin.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
            assertEquals(0, reserved.get());
            assertEquals(0, stored.get());
        });
    }

    private static HttpRequest preflight(URI endpoint, String origin, String headers) {
        return HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(3)).header("Origin", origin)
                .header("Access-Control-Request-Method", "POST").header("Access-Control-Request-Headers", headers)
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build();
    }

    private void serve(boolean tls, Call test) throws Exception {
        HttpHandler handler = handler();
        var address = new InetSocketAddress("127.0.0.1", 0);
        HttpServer server;
        if (tls) {
            var secure = HttpsServer.create(address, 0);
            secure.setHttpsConfigurator(new HttpsConfigurator(serverContext));
            server = secure;
        } else server = HttpServer.create(address, 0);
        server.createContext("/", handler);
        server.start();
        try (var client = HttpClient.newBuilder().sslContext(clientContext).connectTimeout(Duration.ofSeconds(2))
                .proxy(HttpClient.Builder.NO_PROXY).followRedirects(HttpClient.Redirect.NEVER).build()) {
            test.run(client, URI.create((tls ? "https" : "http") + "://127.0.0.1:" + server.getAddress().getPort() + PATH));
        } finally { server.stop(0); }
    }

    private HttpHandler handler() {
        BiFunction<String, String, Consumer<byte[]>> authority = (permit, proof) -> {
            int call = reserved.incrementAndGet();
            if (!PERMIT.equals(permit) || !PROOF.equals(proof) || call > 1) return null;
            return secret -> {
                assertTrue(Arrays.equals(TOKEN.getBytes(StandardCharsets.UTF_8), secret), "Fixture body mismatch");
                input.set(secret);
                stored.incrementAndGet();
            };
        };
        return new TlsCredentialDeposit(URI.create(ORIGIN), authority);
    }

    private static HttpRequest request(URI endpoint, String origin, String permit, String proof, String body) {
        return HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(3)).header("Origin", origin)
                .header("Authorization", "Bearer " + permit).header("X-Deposit-Session", proof)
                .header("Content-Type", "application/octet-stream").POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private static void assertSafe(int code, HttpResponse<String> response) {
        assertEquals(code, response.statusCode());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        assertTrue(response.body().isEmpty());
        assertFalse(response.headers().map().toString().contains(TOKEN));
    }

    private interface Call { void run(HttpClient client, URI endpoint) throws Exception; }
}
