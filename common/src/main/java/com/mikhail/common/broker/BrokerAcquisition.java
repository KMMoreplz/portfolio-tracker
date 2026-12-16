package com.mikhail.common.broker;

import com.mikhail.common.events.BrokerImportV1;
import java.io.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Canonical, internal command. Its encoding contains private account metadata, never a Kafka payload. */
public record BrokerAcquisition(UUID runId, long attempt, BrokerScope scope, String externalRef, Query query, boolean sourceOnly) {
    public static final String MODE = "bootstrap"; // Raw history, never a live economic event.
    private static final String LEDGER_VERSION = "broker-acquisition-v1";
    private static final String SOURCE_VERSION = "broker-acquisition-source-v1";

    public BrokerAcquisition(UUID runId, long attempt, BrokerScope scope, String externalRef, Query query) {
        this(runId, attempt, scope, externalRef, query, false);
    }

    public BrokerAcquisition {
        Objects.requireNonNull(runId);
        Objects.requireNonNull(scope);
        Objects.requireNonNull(query);
        if (attempt < 1 || attempt > BrokerImportV1.MAX_GENERATION || scope.ownerId() < 1 || scope.generation() < 1
                || !("PRODUCTION".equals(scope.environment()) || "SANDBOX".equals(scope.environment()))
                || externalRef == null || externalRef.isBlank() || externalRef.length() > 1024) throw invalid();
    }

    public record Query(Instant from, Instant to, int limit, String instrument, List<String> types, String state,
                        Boolean withoutCommissions, Boolean withoutTrades, Boolean withoutOvernights) {
        public Query {
            if (from == null || to == null || from.isAfter(to) || limit < 3 || limit > BrokerImportV1.MAX_OBSERVATIONS) throw invalid();
            types = types == null ? List.of() : List.copyOf(types);
            if (types.size() > 100 || types.stream().anyMatch(v -> v.isBlank() || v.length() > 128)
                    || !valid(instrument, 512) || !valid(state, 128)) throw invalid();
        }
        private static boolean valid(String value, int size) { return value == null || !value.isBlank() && value.length() <= size; }
        @Override public String toString() { return "BrokerAcquisitionQuery"; }
    }

    public String encode() { return Base64.getEncoder().encodeToString(bytes()); }

    public String digest() {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes())); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("Missing SHA-256"); }
    }

    private byte[] bytes() {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeUTF(sourceOnly ? SOURCE_VERSION : LEDGER_VERSION);
            out.writeUTF(runId.toString()); out.writeLong(attempt);
            for (var field : scope.fields()) out.writeUTF(field);
            out.writeUTF(externalRef);
            out.writeUTF(query.from().toString()); out.writeUTF(query.to().toString()); out.writeInt(query.limit());
            out.writeUTF(Objects.toString(query.instrument(), "")); out.writeUTF(Objects.toString(query.state(), ""));
            out.writeInt(query.types().size());
            for (var type : query.types()) out.writeUTF(type);
            for (var value : new Boolean[]{query.withoutCommissions(), query.withoutTrades(), query.withoutOvernights()}) {
                out.writeByte(value == null ? -1 : value ? 1 : 0);
            }
            // Bound one peer command, not the number of source pages.
            if (buffer.size() > 16_000) throw invalid();
            return buffer.toByteArray();
        } catch (IOException ignored) { throw invalid(); }
    }

    public static BrokerAcquisition decode(String encoded) {
        try {
            if (encoded == null || encoded.length() > 22_000) throw invalid();
            try (var in = new DataInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(encoded)))) {
                var version = in.readUTF();
                if (!LEDGER_VERSION.equals(version) && !SOURCE_VERSION.equals(version)) throw invalid();
                var run = UUID.fromString(in.readUTF()); var attempt = in.readLong();
                var fields = new String[6]; for (int i = 0; i < fields.length; i++) fields[i] = in.readUTF();
                var external = in.readUTF();
                var from = Instant.parse(in.readUTF()); var to = Instant.parse(in.readUTF()); var limit = in.readInt();
                var instrument = in.readUTF(); var state = in.readUTF(); var count = in.readInt();
                if (count < 0 || count > 100) throw invalid();
                var types = new java.util.ArrayList<String>(); for (int i = 0; i < count; i++) types.add(in.readUTF());
                var query = new Query(from, to, limit, optional(instrument), types, optional(state), flag(in), flag(in), flag(in));
                var value = new BrokerAcquisition(run, attempt, BrokerScope.parse(fields, 0), external, query, SOURCE_VERSION.equals(version));
                if (in.read() != -1 || !encoded.equals(value.encode())) throw invalid();
                return value;
            }
        } catch (IOException | RuntimeException ignored) { throw invalid(); }
    }
    private static String optional(String value) { return value.isEmpty() ? null : value; }
    private static Boolean flag(DataInputStream in) throws IOException {
        return switch (in.readByte()) { case -1 -> null; case 0 -> false; case 1 -> true; default -> throw invalid(); };
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid acquisition command"); }
    @Override public String toString() { return "BrokerAcquisition"; }

    public enum Step {
        ADVANCED, COMPLETE, ALREADY_ADVANCED, DENIED, FENCED, CONFLICT, CURSOR_CYCLE, CURSOR_REJECTED,
        INVALID_RESPONSE, SOURCE_HTTP, RETRYABLE_SOURCE, STORAGE_UNCONFIRMED, PEER_UNCONFIRMED, AUTHORITY_UNAVAILABLE
    }
}
