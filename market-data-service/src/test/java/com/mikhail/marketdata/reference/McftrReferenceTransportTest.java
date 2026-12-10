package com.mikhail.marketdata.reference;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZoneId;

import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class McftrReferenceTransportTest {
    @Test
    void missingOrInvalidRootCannotCreateLiveClient() throws Exception {
        assertNull(McftrReferenceConfiguration.client(false, ""));
        assertNull(McftrReferenceConfiguration.client(true, ""));
        var invalid = java.nio.file.Files.createTempFile(java.nio.file.Path.of("target"), "mcftr-invalid-root-", ".pem");
        try {
            java.nio.file.Files.writeString(invalid, "not a certificate");
            assertNull(McftrReferenceConfiguration.client(true, invalid.toString()));
            var factory = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
            factory.init((java.security.KeyStore) null);
            var manager = (javax.net.ssl.X509TrustManager) factory.getTrustManagers()[0];
            var other = java.util.Arrays.stream(manager.getAcceptedIssuers()).filter(cert -> {
                try {
                    return !"d26d2d0231b7c39f92cc738512ba54103519e4405d68b5bd703e9788ca8ecf31".equals(
                            java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(cert.getEncoded())));
                } catch (Exception failure) { throw new IllegalStateException(failure); }
            }).findFirst().orElseThrow();
            java.nio.file.Files.write(invalid, other.getEncoded());
            assertNull(McftrReferenceConfiguration.client(true, invalid.toString()));
        } finally { java.nio.file.Files.deleteIfExists(invalid); }
    }
    static class MutableClock extends Clock {
        volatile Instant now = Instant.parse("2026-12-09T12:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
        void advance(long seconds) { now = now.plusSeconds(seconds); }
    }

    @Test
    void concurrentCallsAndFailuresAreThrottledAndOversizeIsUnavailable() throws Exception {
        var calls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/history", exchange -> {
            int call = calls.incrementAndGet();
            byte[] body = call == 1 ? new byte[8193] : "{}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(call == 1 ? 200 : 503, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        var clock = new MutableClock();
        var service = McftrReferenceService.forLoopbackTest(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/history"), clock);
        try (var pool = Executors.newFixedThreadPool(12)) {
            var tasks = new ArrayList<java.util.concurrent.Future<McftrReferenceService.Snapshot>>();
            for (int i = 0; i < 12; i++) tasks.add(pool.submit(service::snapshot));
            for (var task : tasks) assertNull(task.get());
            assertEquals(1, calls.get());
            clock.advance(59);
            assertNull(service.snapshot());
            assertEquals(1, calls.get());
            clock.advance(1);
            assertNull(service.snapshot());
            assertEquals(2, calls.get());
            assertNull(service.snapshot());
            assertEquals(2, calls.get());
        } finally { server.stop(0); }
    }
    @Test
    void fetchesOneBoundedPageAndCachesIt() throws Exception {
        var calls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/history", exchange -> {
            calls.incrementAndGet();
            String q = exchange.getRequestURI().getRawQuery();
            byte[] body = ("{\"history\":{\"columns\":[\"SECID\",\"BOARDID\",\"TRADEDATE\",\"TRADE_SESSION_DATE\",\"CLOSE\",\"CURRENCYID\"],"
                    + "\"data\":[[\"MCFTR\",\"RTSI\",\"2026-12-08\",\"2026-12-08\",110,\"RUB\"]]}}").getBytes(StandardCharsets.UTF_8);
            if (q == null || !q.contains("from=2026-11-25") || !q.contains("till=2026-12-08") || !q.contains("limit=5")
                    || !q.contains("start=0") || !q.contains("sort_column=TRADEDATE") || !q.contains("sort_order=desc")) {
                exchange.sendResponseHeaders(400, -1);
            } else {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        try {
            java.lang.reflect.Method factory;
            try {
                factory = McftrReferenceService.class.getDeclaredMethod("forLoopbackTest", URI.class, Clock.class);
            } catch (NoSuchMethodException missing) {
                fail("MCFTR bounded transport is absent");
                return;
            }
            var service = factory.invoke(null, URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/history"),
                            Clock.fixed(Instant.parse("2026-12-09T12:00:00Z"), ZoneOffset.UTC));
            var fetch = service.getClass().getMethod("snapshot");
            var first = fetch.invoke(service);
            assertNotNull(first);
            assertEquals("110", first.getClass().getMethod("close").invoke(first));
            assertEquals(first, fetch.invoke(service));
            assertEquals(1, calls.get());
        } finally {
            server.stop(0);
        }
    }
}
