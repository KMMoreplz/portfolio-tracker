package com.mikhail.common.marketdata;

/** Идентификаторы поставщика и торговый режим. FIGI не заменяет UID, ISIN относится к выпуску. */
public record InstrumentIdentity(String externalId, String instrumentUid, String figi, String isin,
                                 String tradingClass, String kind) {
    public boolean isValid() {
        return token(externalId, 80) && token(tradingClass, 32)
                && (instrumentUid == null || token(instrumentUid, 80) && instrumentUid.equals(externalId))
                && (figi == null || token(figi, 32))
                && (isin == null || isin.matches("[A-Z]{2}[A-Z0-9]{9}[0-9]"))
                && ("share".equals(kind) || "etf".equals(kind) || "bond".equals(kind));
    }

    public boolean sameListing(InstrumentIdentity other) {
        return other != null && externalId.equals(other.externalId) && tradingClass.equals(other.tradingClass)
                && kind.equals(other.kind) && java.util.Objects.equals(isin, other.isin);
    }

    public boolean isBond() {
        return "bond".equals(kind);
    }

    private static boolean token(String text, int limit) {
        return text != null && !text.isBlank() && text.length() <= limit && text.matches("[a-zA-Z0-9._-]+");
    }
}
