package com.mikhail.common.marketdata;

/** Несколько одноимённых торговых инструментов без доказанного выбора. */
public class AmbiguousInstrumentException extends RuntimeException {
    public AmbiguousInstrumentException(String ticker) {
        super(ticker);
    }
}
