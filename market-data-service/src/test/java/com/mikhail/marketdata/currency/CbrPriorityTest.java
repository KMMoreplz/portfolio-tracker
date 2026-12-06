package com.mikhail.marketdata.currency;

import com.mikhail.common.domain.Currency;
import com.mikhail.common.marketdata.FxRate;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class CbrPriorityTest {
    @Test
    void boundedReadPreservesNewestValuationAndOldestBasisWhenIntermediateDaysAreSlow() throws Exception {
        var first = LocalDate.of(2026, 1, 1);
        var last = first.plusDays(63);
        var dates = IntStream.rangeClosed(0, 63).mapToObj(first::plusDays).collect(Collectors.toSet());
        var formatter = DateTimeFormatter.ofPattern("dd/MM/uuuu");
        var source = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            source.setExecutor(threads);
            source.createContext("/XML_daily.asp", request -> {
                try (request) {
                    var day = LocalDate.parse(request.getRequestURI().getQuery().substring("date_req=".length()), formatter);
                    if (!Set.of(first, last).contains(day)) {
                        try { Thread.sleep(1100); } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); return; }
                    }
                    byte[] xml = ("<ValCurs Date=\"" + formatter.format(day).replace('/', '.')
                            + "\"><Valute><CharCode>USD</CharCode><Nominal>1</Nominal><Value>90</Value></Valute></ValCurs>")
                            .getBytes(StandardCharsets.UTF_8);
                    request.sendResponseHeaders(200, xml.length);
                    request.getResponseBody().write(xml);
                }
            });
            source.start();
            try {
                var rates = new CbrExchangeRates("http://127.0.0.1:" + source.getAddress().getPort());
                try {
                    assertThat(rates.get(dates, Set.of(Currency.USD))).extracting(FxRate::requestedDate).contains(first, last);
                } finally {
                    rates.stop();
                }
            } finally {
                source.stop(0);
            }
        }
    }
}
