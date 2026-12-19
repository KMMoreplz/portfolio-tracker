package com.mikhail.marketdata.provider;

import com.mikhail.common.marketdata.BondCouponSchedule;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MoexBondCouponProviderTest {
    private static final String ISIN = "RU000A1038V6";

    private HttpServer server;
    private MoexBondCouponProvider provider;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final AtomicReference<Reply> handler = new AtomicReference<>(Reply.json(404, "{}"));

    private record Reply(int status, String body) {
        static Reply json(int status, String body) {
            return new Reply(status, body);
        }
    }

    @FunctionalInterface
    private interface Router {
        Reply handle(String query);
    }

    private final AtomicReference<Router> router = new AtomicReference<>(q -> handler.get());

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/iss/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getRawQuery();
            requests.add(path + (query == null ? "" : "?" + query));
            Reply reply = router.get().handle(query == null ? "" : query);
            byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(reply.status(), bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/iss/";
        provider = new MoexBondCouponProvider(RestClient.builder().baseUrl(baseUrl).build());
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void parsesExactCouponAmountNormalizesSurFiltersWindowAndDeduplicatesDuplicates() {
        handler.set(Reply.json(200, """
                {
                  "coupons": {
                    "columns": ["isin", "coupondate", "value", "value_rub", "valueprc", "faceunit"],
                    "data": [
                      ["RU000A1038V6", "2026-12-20", 42.5, 42.5, 8.5, "SUR"],
                      ["RU000A1038V6", "2026-12-20", 42.50, 42.50, 8.5, "RUB"],
                      ["RU000A1038V6", "2027-01-15", 42.5, 42.5, 8.5, "SUR"]
                    ]
                  },
                  "coupons.cursor": {
                    "columns": ["INDEX", "TOTAL", "PAGESIZE"],
                    "data": [[0, 3, 100]]
                  }
                }
                """));

        var result = provider.findCoupons(ISIN, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31));

        assertThat(result.status()).isEqualTo(BondCouponSchedule.STATUS_AVAILABLE);
        assertThat(result.source()).isEqualTo("moex-iss");
        assertThat(result.reason()).isNull();
        assertThat(result.coupons()).containsExactly(
                new BondCouponSchedule.Coupon(ISIN, LocalDate.of(2026, 12, 20), "42.50", "RUB", null));
        assertThat(requests).hasSize(1);
        assertThat(requests.getFirst()).contains("/bondization/RU000A1038V6.json")
                .contains("from=2026-12-01")
                .contains("till=2026-12-31");
    }

    @Test
    void floaterWithNullValueDoesNotSubstituteValueRubOrRate() {
        handler.set(Reply.json(200, """
                {
                  "coupons": {
                    "columns": ["isin", "coupondate", "value", "value_rub", "valueprc", "faceunit"],
                    "data": [
                      ["RU000A1038V6", "2026-12-25", null, 55.0, 11.0, "SUR"]
                    ]
                  },
                  "coupons.cursor": {
                    "columns": ["INDEX", "TOTAL", "PAGESIZE"],
                    "data": [[0, 1, 100]]
                  }
                }
                """));

        var result = provider.findCoupons(ISIN, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31));

        assertThat(result.status()).isEqualTo(BondCouponSchedule.STATUS_PARTIAL);
        assertThat(result.reason()).isEqualTo("unknown_amount");
        assertThat(result.coupons()).containsExactly(
                new BondCouponSchedule.Coupon(ISIN, LocalDate.of(2026, 12, 25), null, "RUB", "unknown_amount"));
    }

    @Test
    void followsCursorAcrossMultiplePagesEvenWhenServerUsesSmallerPageSize() {
        router.set(query -> {
            if (query.contains("start=0")) {
                return Reply.json(200, """
                        {
                          "coupons": {
                            "columns": ["isin", "coupondate", "value", "faceunit"],
                            "data": [["RU000A1038V6", "2026-11-15", 10.0, "SUR"]]
                          },
                          "coupons.cursor": {
                            "columns": ["INDEX", "TOTAL", "PAGESIZE"],
                            "data": [[0, 2, 1]]
                          }
                        }
                        """);
            }
            return Reply.json(200, """
                    {
                      "coupons": {
                        "columns": ["isin", "coupondate", "value", "faceunit"],
                        "data": [["RU000A1038V6", "2026-12-20", 12.345, "CNY"]]
                      },
                      "coupons.cursor": {
                        "columns": ["INDEX", "TOTAL", "PAGESIZE"],
                        "data": [[1, 2, 1]]
                      }
                    }
                    """);
        });

        var result = provider.findCoupons(ISIN, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31));

        assertThat(requests).hasSize(2);
        assertThat(result.status()).isEqualTo(BondCouponSchedule.STATUS_AVAILABLE);
        assertThat(result.coupons()).containsExactly(
                new BondCouponSchedule.Coupon(ISIN, LocalDate.of(2026, 12, 20), "12.345", "CNY", null));
    }

    @Test
    void rejectsMismatchedIsinAndConflictingAmountsOnSameDate() {
        handler.set(Reply.json(200, """
                {
                  "coupons": {
                    "columns": ["isin", "coupondate", "value", "faceunit"],
                    "data": [
                      ["RU000A100001", "2026-12-20", 99.0, "RUB"],
                      ["RU000A1038V6", "2026-12-22", 40.0, "RUB"],
                      ["RU000A1038V6", "2026-12-22", 45.0, "RUB"]
                    ]
                  },
                  "coupons.cursor": {
                    "columns": ["INDEX", "TOTAL", "PAGESIZE"],
                    "data": [[0, 3, 100]]
                  }
                }
                """));

        var result = provider.findCoupons(ISIN, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31));

        assertThat(result.status()).isEqualTo(BondCouponSchedule.STATUS_PARTIAL);
        assertThat(result.coupons()).containsExactly(
                new BondCouponSchedule.Coupon(ISIN, LocalDate.of(2026, 12, 22), null, null, "conflicting_coupon_data"));
    }

    @Test
    void distinguishesNotFoundFromServerUnavailableAndInvalidParameters() {
        handler.set(Reply.json(404, "{}"));
        var missing = provider.findCoupons(ISIN, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31));
        assertThat(missing.status()).isEqualTo(BondCouponSchedule.STATUS_NOT_FOUND);

        handler.set(Reply.json(503, "{}"));
        var down = provider.findCoupons(ISIN, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31));
        assertThat(down.status()).isEqualTo(BondCouponSchedule.STATUS_UNAVAILABLE);
        assertThat(down.reason()).isEqualTo("moex_unavailable");

        assertThatThrownBy(() -> provider.findCoupons("BAD", LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void reviewInvalidCursorCannotConfirmAnEmptySchedule() {
        handler.set(Reply.json(200, """
                {
                  "coupons": {
                    "columns": ["isin", "coupondate", "value", "faceunit"],
                    "data": []
                  },
                  "coupons.cursor": {
                    "columns": ["INDEX", "TOTAL", "PAGESIZE"],
                    "data": [[10, 52, 10]]
                  }
                }
                """));

        var result = provider.findCoupons(ISIN, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31));

        assertThat(result.status()).isEqualTo(BondCouponSchedule.STATUS_UNAVAILABLE);
        assertThat(result.reason()).isEqualTo("invalid_response");
    }

    @Test
    void rejectsNonIntegerOrContradictoryCursorTotalsAndHandlesAbsentCursor() {
        handler.set(Reply.json(200, """
                {
                  "coupons": {
                    "columns": ["isin", "coupondate", "value", "faceunit"],
                    "data": []
                  },
                  "coupons.cursor": {
                    "columns": ["INDEX", "TOTAL", "PAGESIZE"],
                    "data": [[0, 1.5, 100]]
                  }
                }
                """));
        var nonInt = provider.findCoupons(ISIN, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31));
        assertThat(nonInt.status()).isEqualTo(BondCouponSchedule.STATUS_UNAVAILABLE);

        // TOTAL меньше числа уже возвращённых строк.
        handler.set(Reply.json(200, """
                {
                  "coupons": {
                    "columns": ["isin", "coupondate", "value", "faceunit"],
                    "data": [
                      ["RU000A1038V6", "2026-12-20", 40.0, "RUB"],
                      ["RU000A1038V6", "2026-12-21", 41.0, "RUB"]
                    ]
                  },
                  "coupons.cursor": {
                    "columns": ["INDEX", "TOTAL", "PAGESIZE"],
                    "data": [[0, 1, 100]]
                  }
                }
                """));
        var smallerTotal = provider.findCoupons(ISIN, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31));
        assertThat(smallerTotal.status()).isEqualTo(BondCouponSchedule.STATUS_PARTIAL);
        assertThat(smallerTotal.reason()).isEqualTo("schedule_incomplete");

        // TOTAL меняется между страницами.
        router.set(query -> query.contains("start=0")
                ? Reply.json(200, """
                        {
                          "coupons": {
                            "columns": ["isin", "coupondate", "value", "faceunit"],
                            "data": [["RU000A1038V6", "2026-12-10", 40.0, "RUB"]]
                          },
                          "coupons.cursor": {
                            "columns": ["INDEX", "TOTAL", "PAGESIZE"],
                            "data": [[0, 2, 1]]
                          }
                        }
                        """)
                : Reply.json(200, """
                        {
                          "coupons": {
                            "columns": ["isin", "coupondate", "value", "faceunit"],
                            "data": [["RU000A1038V6", "2026-12-20", 42.0, "RUB"]]
                          },
                          "coupons.cursor": {
                            "columns": ["INDEX", "TOTAL", "PAGESIZE"],
                            "data": [[1, 3, 1]]
                          }
                        }
                        """));
        var shiftedTotal = provider.findCoupons(ISIN, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31));
        assertThat(shiftedTotal.status()).isEqualTo(BondCouponSchedule.STATUS_PARTIAL);
        assertThat(shiftedTotal.reason()).isEqualTo("schedule_incomplete");

        // Отсутствующий курсор на короткой странице — законное завершение.
        router.set(q -> Reply.json(200, """
                {
                  "coupons": {
                    "columns": ["isin", "coupondate", "value", "faceunit"],
                    "data": []
                  }
                }
                """));
        var absentCursor = provider.findCoupons(ISIN, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31));
        assertThat(absentCursor.status()).isEqualTo(BondCouponSchedule.STATUS_AVAILABLE);
        assertThat(absentCursor.coupons()).isEmpty();
    }
}
