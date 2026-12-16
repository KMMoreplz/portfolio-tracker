package com.mikhail.common.broker;

import java.util.List;
import java.util.Objects;

/** A read-only view of broker-reported positions, not a balance derived from ledger entries. */
public record BrokerPortfolio(String receivedAt, List<Position> positions,
                              String sharesRub, String bondsRub, String fundsRub, String totalRub,
                              String cashRub, String cashReceivedAt, boolean partial) {
    public BrokerPortfolio {
        Objects.requireNonNull(receivedAt);
        positions = List.copyOf(positions);
    }

    public BrokerPortfolio(String receivedAt, List<Position> positions) {
        this(receivedAt, positions, null, null, null, null, null, null, true);
    }

    public record Position(String instrumentId, String ticker, String instrumentType, String quantity,
                           String unitPriceRub, String accruedInterestRub, String valueRub) {
        public Position(String instrumentId, String ticker, String instrumentType, String quantity) {
            this(instrumentId, ticker, instrumentType, quantity, null, null, null);
        }

        public Position withTicker(String resolvedTicker) {
            return new Position(instrumentId, resolvedTicker, instrumentType, quantity, unitPriceRub, accruedInterestRub, valueRub);
        }
    }
}
