package com.mikhail.marketdata;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class McftrReferenceTest {
    private static final LocalDate TODAY = LocalDate.parse("2026-12-09");

    private static byte[] history(String rows) {
        return ("{\"history\":{\"columns\":[\"SECID\",\"BOARDID\",\"TRADEDATE\",\"TRADE_SESSION_DATE\",\"CLOSE\",\"CURRENCYID\"],\"data\":[" + rows + "]}}").getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void retainsSourceDecimalPrecision() {
        var result = com.mikhail.marketdata.reference.McftrReferenceService.parse(history(
                "[\"MCFTR\",\"RTSI\",\"2026-12-08\",\"2026-12-08\",10000000000000000000.01,\"RUB\"]"), TODAY);
        assertEquals("10000000000000000000.01", result.close());
    }

    @Test
    void acceptsOneCloseWithoutInventingPercent() {
        var result = com.mikhail.marketdata.reference.McftrReferenceService.parse(history(
                "[\"MCFTR\",\"RTSI\",\"2026-12-08\",\"2026-12-08\",110,\"RUB\"]"), TODAY);
        assertEquals("110", result.close());
        assertNull(result.changePercent());
    }

    @Test
    void rejectsWrongSeriesDatesAndOversizedResponse() {
        String row = "[\"MCFTR\",\"RTSI\",\"2026-12-08\",\"2026-12-08\",110,\"RUB\"]";
        for (String invalid : new String[]{row.replace("MCFTR", "IMOEX"), row.replace("RTSI", "TQBR"),
                row + "," + row, row.replace("2026-12-08", "2026-12-09"),
                row.replace("RUB", "USD"), row.replace("110", "0"), String.join(",", java.util.Collections.nCopies(6, row)),
                "[\"MCFTR\",\"RTSI\",\"2026-12-08\",\"2026-12-07\",110,\"RUB\"]", ""}) {
            assertThrows(RuntimeException.class, () -> com.mikhail.marketdata.reference.McftrReferenceService.parse(history(invalid), TODAY));
        }
        assertThrows(RuntimeException.class, () -> com.mikhail.marketdata.reference.McftrReferenceService.parse(new byte[8193], TODAY));
    }
    @Test
    void roundsChangeHalfEven() {
        String old = "[\"MCFTR\",\"RTSI\",\"2026-12-07\",\"2026-12-07\",100,\"RUB\"]";
        var down = com.mikhail.marketdata.reference.McftrReferenceService.parse(history(
                "[\"MCFTR\",\"RTSI\",\"2026-12-08\",\"2026-12-08\",100.005,\"RUB\"]," + old), TODAY);
        var up = com.mikhail.marketdata.reference.McftrReferenceService.parse(history(
                "[\"MCFTR\",\"RTSI\",\"2026-12-08\",\"2026-12-08\",100.015,\"RUB\"]," + old), TODAY);
        assertEquals("0.00", down.changePercent());
        assertEquals("0.02", up.changePercent());
    }

    @Test
    void calculatesChangeFromTwoDailyCloses() throws Exception {
        Class<?> service;
        try {
            service = Class.forName("com.mikhail.marketdata.reference.McftrReferenceService");
        } catch (ClassNotFoundException missing) {
            fail("MCFTR reference service is absent");
            return;
        }
        String json = """
                {"history":{"columns":["SECID","BOARDID","TRADEDATE","TRADE_SESSION_DATE","CLOSE","CURRENCYID"],
                "data":[["MCFTR","RTSI","2026-12-08","2026-12-08",110,"RUB"],
                        ["MCFTR","RTSI","2026-12-07","2026-12-07",100,"RUB"]]}}
                """;
        Object result = service.getMethod("parse", byte[].class, LocalDate.class)
                .invoke(null, json.getBytes(StandardCharsets.UTF_8), LocalDate.parse("2026-12-09"));
        assertEquals("110", result.getClass().getMethod("close").invoke(result));
        assertEquals("10.00", result.getClass().getMethod("changePercent").invoke(result));
        assertEquals("2026-12-08", result.getClass().getMethod("date").invoke(result).toString());
    }
}
