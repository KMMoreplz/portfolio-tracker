package com.mikhail.common.marketdata;

import java.time.LocalDate;
import java.util.List;

/** Bounded historical daily closing levels of MCFTR (gross TR, RTSI, RUB). */
public record McftrHistory(
        boolean available,
        String reason,
        String series,
        String board,
        String currency,
        LocalDate coveredFrom,
        LocalDate coveredThrough,
        List<Point> points
) {
    public static final String SERIES = "MCFTR";
    public static final String BOARD = "RTSI";
    public static final String CURRENCY = "RUB";

    public record Point(LocalDate date, String close) {}

    public static McftrHistory available(LocalDate from, LocalDate through, List<Point> points) {
        return new McftrHistory(true, null, SERIES, BOARD, CURRENCY, from, through, List.copyOf(points));
    }

    public static McftrHistory unavailable(String reason) {
        return new McftrHistory(false, reason, SERIES, BOARD, CURRENCY, null, null, List.of());
    }
}
