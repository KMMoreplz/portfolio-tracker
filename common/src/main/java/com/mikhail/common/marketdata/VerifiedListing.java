package com.mikhail.common.marketdata;

/** An owner-verified market route. A ticker alone is never evidence of this binding. */
public record VerifiedListing(String ticker, String venue, String source, String externalId, String isin,
                              String tradingClass, String kind, String currency) {
    public boolean matches(String provider, String money, InstrumentIdentity identity) {
        return identity != null && identity.isValid() && source.equals(provider) && currency.equals(money)
                && externalId.equals(identity.externalId()) && isin.equals(identity.isin())
                && tradingClass.equals(identity.tradingClass()) && kind.equals(identity.kind());
    }
}
