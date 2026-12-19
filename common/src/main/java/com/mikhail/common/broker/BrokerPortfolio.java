package com.mikhail.common.broker;

import java.util.List;
import java.util.Objects;

/** A read-only view of broker-reported positions, not a balance derived from ledger entries. */
public record BrokerPortfolio(String receivedAt, List<Position> positions,
                              String sharesRub, String bondsRub, String fundsRub, String totalRub,
                              String cashRub, String cashReceivedAt, boolean partial, Boolean allocationIncomplete,
                              boolean currencyUnconfirmed) {
    public BrokerPortfolio {
        Objects.requireNonNull(receivedAt);
        positions = List.copyOf(positions);
    }

    public BrokerPortfolio(String receivedAt, List<Position> positions, String sharesRub, String bondsRub,
                           String fundsRub, String totalRub, String cashRub, String cashReceivedAt, boolean partial) {
        this(receivedAt, positions, sharesRub, bondsRub, fundsRub, totalRub, cashRub, cashReceivedAt, partial, null);
    }

    public BrokerPortfolio(String receivedAt, List<Position> positions, String sharesRub, String bondsRub,
                           String fundsRub, String totalRub, String cashRub, String cashReceivedAt, boolean partial,
                           Boolean allocationIncomplete) {
        this(receivedAt, positions, sharesRub, bondsRub, fundsRub, totalRub, cashRub, cashReceivedAt,
                partial, allocationIncomplete, false);
    }

    /** Absent in older peers: use the more conservative snapshot flag. */
    public boolean hasAllocationGap() {
        return allocationIncomplete == null ? partial : allocationIncomplete;
    }

    public BrokerPortfolio(String receivedAt, List<Position> positions) {
        this(receivedAt, positions, null, null, null, null, null, null, true);
    }

    public record Position(String instrumentId, String ticker, String instrumentType, String quantity,
                           String unitPriceRub, String accruedInterestRub, String valueRub, String instrumentName,
                           String isin) {
        public Position(String instrumentId, String ticker, String instrumentType, String quantity,
                        String unitPriceRub, String accruedInterestRub, String valueRub, String instrumentName) {
            this(instrumentId, ticker, instrumentType, quantity, unitPriceRub, accruedInterestRub, valueRub,
                    instrumentName, null);
        }

        public Position(String instrumentId, String ticker, String instrumentType, String quantity,
                        String unitPriceRub, String accruedInterestRub, String valueRub) {
            this(instrumentId, ticker, instrumentType, quantity, unitPriceRub, accruedInterestRub, valueRub, null, null);
        }

        public Position(String instrumentId, String ticker, String instrumentType, String quantity) {
            this(instrumentId, ticker, instrumentType, quantity, null, null, null, null, null);
        }

        public Position withMetadata(String resolvedTicker, String resolvedName) {
            return withMetadata(resolvedTicker, resolvedName, null);
        }

        public Position withMetadata(String resolvedTicker, String resolvedName, String resolvedIsin) {
            return new Position(instrumentId, ticker == null ? resolvedTicker : ticker, instrumentType, quantity,
                    unitPriceRub, accruedInterestRub, valueRub, instrumentName == null ? resolvedName : instrumentName,
                    isin == null ? resolvedIsin : isin);
        }
    }
}
