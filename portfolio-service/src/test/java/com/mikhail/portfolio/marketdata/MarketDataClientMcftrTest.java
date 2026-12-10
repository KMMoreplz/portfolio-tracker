package com.mikhail.portfolio.marketdata;

import com.mikhail.common.marketdata.McftrReference;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class MarketDataClientMcftrTest {

    @Test
    void waitsPastFormerEightSecondLimitWithinFifteenSecondBudget() throws Exception {
        var calls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/market-reference/mcftr", exchange -> {
            int call = calls.incrementAndGet();
            try {
                if (call == 1) {
                    Thread.sleep(9000);
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            byte[] body = ("{\"available\":true,\"close\":\"6566.62\",\"changePercent\":\"1.60\","
                    + "\"date\":\"2026-12-09\",\"source\":\"МосБиржа (ИСС)\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var client = new MarketDataClient(RestClient.builder(), "http://127.0.0.1:" + server.getAddress().getPort());
            var result = client.mcftrReference();
            assertTrue(result.available());
            assertEquals("6566.62", result.close());
            assertEquals("1.60", result.changePercent());
            assertEquals("2026-12-09", result.date());
            assertEquals(McftrReference.SOURCE, result.source());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsUnexpectedSourceOrUpstreamError() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/market-reference/mcftr", exchange -> {
            byte[] body = ("{\"available\":true,\"close\":\"100\",\"changePercent\":null,"
                    + "\"date\":\"2026-12-09\",\"source\":\"synthetic\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var client = new MarketDataClient(RestClient.builder(), "http://127.0.0.1:" + server.getAddress().getPort());
            assertEquals(McftrReference.unavailable(), client.mcftrReference());
            assertEquals(McftrReference.unavailable(), new MarketDataClient(RestClient.builder(), "").mcftrReference());
        } finally {
            server.stop(0);
        }
    }
}
