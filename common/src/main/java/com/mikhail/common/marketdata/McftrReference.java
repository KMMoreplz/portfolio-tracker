package com.mikhail.common.marketdata;

/** A public index observation, not a portfolio benchmark return. */
public record McftrReference(boolean available, String close, String changePercent, String date, String source) {
    public static final String SOURCE = "МосБиржа (ИСС)";
    public static McftrReference unavailable() { return new McftrReference(false, null, null, null, SOURCE); }
}
