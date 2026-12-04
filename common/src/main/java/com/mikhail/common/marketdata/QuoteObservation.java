package com.mikhail.common.marketdata;

import java.time.Instant;

/** Время сделки/рыночного наблюдения хранится в quote; capturedAt — когда оно получено. */
public record QuoteObservation(Quote quote, Instant capturedAt) {
}
