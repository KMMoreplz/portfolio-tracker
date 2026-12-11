package com.mikhail.portfolio.marketdata;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class MarketDataClientInstrumentTest {

    @Test
    void returnsConfirmedInstrumentMetadataAndRejectsSyntheticOrMismatched() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/instruments/SBER", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            byte[] body;
            int status = 200;
            if (query != null && query.contains("isin=RU0009029540")) {
                body = """
                        {"ticker":"SBER","name":"Сбербанк","isin":"RU0009029540","currency":"RUB",
                        "lotSize":10,"source":"t-invest","identity":{
                        "instrumentUid":"uid-sber","externalId":"uid-sber","isin":"RU0009029540",
                        "tradingClass":"TQBR","kind":"share"}}
                        """.getBytes(StandardCharsets.UTF_8);
            } else {
                status = 404;
                body = "{\"message\":\"Не найден\"}".getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/api/instruments/MEM", exchange -> {
            byte[] body = """
                    {"ticker":"MEM","name":"Тест","isin":"RU0009029540","currency":"RUB",
                    "lotSize":1,"source":"in-memory-stub","identity":{
                    "instrumentUid":"uid-mem","externalId":"uid-mem","isin":"RU0009029540",
                    "tradingClass":"TQBR","kind":"share"}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/api/instruments/DOWN", exchange -> {
            byte[] body = "{\"message\":\"unavailable\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(503, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var client = new MarketDataClient(RestClient.builder(), "http://127.0.0.1:" + server.getAddress().getPort());
            var sber = client.instrumentInfo("sber", "RU0009029540");
            assertTrue(sber.isPresent());
            assertEquals(10, sber.get().lotSize());
            assertEquals("RUB", sber.get().currency());
            assertEquals("share", sber.get().identity().kind());

            assertTrue(client.instrumentInfo("SBER", "RU0009029541").isEmpty());
            assertTrue(client.instrumentInfo("SBER", "bad").isEmpty());
            assertTrue(client.instrumentInfo("MEM", "RU0009029540").isEmpty());
            assertThrows(MarketDataUnavailableException.class, () -> client.instrumentInfo("DOWN", null));

            var unconfigured = new MarketDataClient(RestClient.builder(), "");
            assertThrows(MarketDataUnavailableException.class, () -> unconfigured.instrumentInfo("SBER", null));
        } finally {
            server.stop(0);
        }
    }
}
