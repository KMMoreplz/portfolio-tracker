package com.mikhail.common.broker;

import java.util.UUID;

/** Internal wire representation. Never an API DTO or a source of authenticated identity. */
public record BrokerScope(UUID depositId, UUID connectionId, long ownerId, UUID accountId, String environment, long generation) {
    public String[] fields(String... extra) {
        var fields = new String[6 + extra.length];
        fields[0] = depositId.toString(); fields[1] = connectionId.toString(); fields[2] = Long.toString(ownerId);
        fields[3] = accountId.toString(); fields[4] = environment; fields[5] = Long.toString(generation);
        System.arraycopy(extra, 0, fields, 6, extra.length);
        return fields;
    }

    public static BrokerScope parse(String[] fields, int start) {
        return new BrokerScope(UUID.fromString(fields[start]), UUID.fromString(fields[start + 1]),
                Long.parseLong(fields[start + 2]), UUID.fromString(fields[start + 3]), fields[start + 4], Long.parseLong(fields[start + 5]));
    }

    @Override public String toString() { return "BrokerScope"; }
}
