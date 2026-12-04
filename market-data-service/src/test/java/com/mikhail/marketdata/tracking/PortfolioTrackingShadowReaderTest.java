package com.mikhail.marketdata.tracking;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class PortfolioTrackingShadowReaderTest {
    private static final String PATH = "/internal/market/tracked-instruments";
    private static final String KEY = "pt-market-tracked-synthetic-only-fixture-key-20261204";
    private static final String NS = "portfolio-legacy-securities-v1";
    private static final UUID EPOCH = UUID.fromString("17c1ee97-25c8-41dd-915a-1715357dddf6");
    private static final String EMPTY = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    private static final String A = "4f2f02233fa190d3fdbb39b9435bd59ff90aafaf5c8c27a9a9d27076eb309eba";
    private static final Instant RECEIVED = Instant.parse("2026-12-04T12:00:00Z");
    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicInteger redirects = new AtomicInteger();
    private final AtomicReference<String> sentKey = new AtomicReference<>();
    private final AtomicReference<String> response = new AtomicReference<>();
    private HttpServer server;
    private URI base;
    private PortfolioInstrumentProjection projection;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        server.createContext(PATH, request -> {
            sentKey.set(request.getRequestHeaders().getFirst("X-Service-Key"));
            try (request) {
                int code = status.get();
                if (code == 302) request.getResponseHeaders().set("Location", base.resolve("/redirect").toString());
                request.getResponseHeaders().set("Content-Type", "application/json");
                byte[] body = response.get().getBytes(StandardCharsets.UTF_8);
                request.sendResponseHeaders(code, body.length);
                request.getResponseBody().write(body);
            }
        });
        server.createContext("/redirect", request -> {
            try (request) {
                redirects.incrementAndGet();
                request.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        response.set(page(1, "00000000-0000-0000-0000-000000000001", "[\"id-A\"]", 1, A));
        projection = new PortfolioInstrumentProjection(1, NS, EPOCH, Duration.ofSeconds(30));
    }

    @AfterEach
    void stop() { if (server != null) server.stop(0); }

    @Test
    void pollsWithWorkloadKeyAndPublishesOnlyValidatedSuccessfulResponses() {
        var reader = reader(base);
        assertTrue(reader.poll());
        assertEquals(KEY, sentKey.get());
        var verified = projection.view(RECEIVED);
        assertEquals(List.of("id-A"), verified.lastComplete().orElseThrow().ids());

        String empty = page(2, "00000000-0000-0000-0000-000000000002", "[]", 0, EMPTY);
        status.set(503);
        response.set(empty);
        assertFalse(reader.poll());
        assertEquals(verified, projection.view(RECEIVED));

        status.set(200);
        response.set(empty.replace("\"totalCount\":0,", ""));
        assertFalse(reader.poll());
        response.set(empty.replace("\"complete\":true", "\"complete\":\"true\""));
        assertFalse(reader.poll());
        response.set(empty.replace("\"complete\":true", "\"complete\":true,\"owner\":1"));
        assertFalse(reader.poll());
        assertEquals(verified, projection.view(RECEIVED));

        response.set(empty);
        assertTrue(reader.poll());
        assertTrue(projection.view(RECEIVED).lastComplete().orElseThrow().ids().isEmpty());
    }

    @Test
    void refusesRedirectAndRetainsLastCompleteSet() {
        var reader = reader(base);
        assertTrue(reader.poll());
        var verified = projection.view(RECEIVED);
        status.set(302);
        assertFalse(reader.poll());
        assertEquals(0, redirects.get());
        assertEquals(verified, projection.view(RECEIVED));
    }

    @Test
    void refusesNonLoopbackHttpAndNonOriginUrls() {
        assertThrows(IllegalArgumentException.class, () -> reader(URI.create("http://example.test")));
        assertThrows(IllegalArgumentException.class, () -> reader(URI.create("https://example.test/subpath")));
        assertThrows(IllegalArgumentException.class, () -> reader(URI.create("https://example.test?unexpected=1")));
    }

    @Test
    void springShadowReaderIsOffByDefault() {
        new ApplicationContextRunner().withUserConfiguration(PortfolioTrackingShadowPoller.class)
                .run(ctx -> assertTrue(ctx.getBeansOfType(PortfolioTrackingShadowPoller.class).isEmpty()));
    }

    private PortfolioTrackingShadowReader reader(URI uri) {
        return new PortfolioTrackingShadowReader(RestClient.builder(), JsonMapper.builder().build(), uri, KEY,
                projection, Clock.fixed(RECEIVED, ZoneOffset.UTC));
    }

    private static String page(long seq, String id, String ids, int count, String digest) {
        return """
                {"schemaVersion":1,"namespace":"%s","epoch":"%s","snapshotId":"%s",
                 "throughSeq":%d,"confirmedAsOf":"2026-12-04T11:59:59Z","pageIndex":0,"ids":%s,
                 "totalCount":%d,"setDigest":"%s","complete":true}
                """.formatted(NS, EPOCH, id, seq, ids, count, digest);
    }
}
