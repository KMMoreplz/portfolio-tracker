package com.mikhail.marketdata.resilience;

/** A local admission or wait limit, not a provider failure. */
public final class LocalCacheCapacityException extends ExternalSourceUnavailableException {
    public LocalCacheCapacityException(Throwable cause) { super("market-cache-loader", cause); }
}
