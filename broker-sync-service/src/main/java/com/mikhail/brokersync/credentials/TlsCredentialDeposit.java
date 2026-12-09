package com.mikhail.brokersync.credentials;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsExchange;

import java.io.IOException;
import java.net.URI;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/** Dedicated TLS boundary; no listener is registered by the default broker-sync application. */
public final class TlsCredentialDeposit implements HttpHandler {
    private static final String PATH = "/credential-deposit";
    private static final String BEARER = "Bearer ";
    private static final int MAX_SECRET_BYTES = 4096;
    private static final Set<String> DEPOSIT_HEADERS = Set.of("authorization", "content-type", "x-deposit-session");
    private final String origin;
    private final BiFunction<String, String, Consumer<byte[]>> reserve;

    /** reserve must atomically validate and reserve at the authority; the returned sink is bound to that reservation. */
    public TlsCredentialDeposit(URI origin, BiFunction<String, String, Consumer<byte[]>> reserve) {
        Objects.requireNonNull(origin);
        if (!"https".equals(origin.getScheme()) || origin.getHost() == null || origin.getUserInfo() != null
                || !origin.getRawPath().isEmpty() || origin.getRawQuery() != null || origin.getRawFragment() != null) {
            throw new IllegalArgumentException("Expected an explicit HTTPS origin");
        }
        this.origin = origin.toASCIIString();
        this.reserve = Objects.requireNonNull(reserve);
    }

    public static TlsCredentialDeposit forVault(URI origin, BiFunction<String, String, BrokerCredentialVault.Scope> reserve,
                                                BrokerCredentialVault vault) {
        Objects.requireNonNull(reserve);
        Objects.requireNonNull(vault);
        return new TlsCredentialDeposit(origin, (permit, proof) -> {
            var scope = reserve.apply(permit, proof);
            return scope == null ? null : token -> vault.deposit(scope, token);
        });
    }

    @Override public void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(deposit(exchange), -1);
        }
    }

    private int deposit(HttpExchange exchange) {
        var target = exchange.getRequestURI();
        if (target.isAbsolute() || target.getRawAuthority() != null || !PATH.equals(target.getRawPath())
                || target.getRawQuery() != null || target.getRawFragment() != null) return 404;
        if (!(exchange instanceof HttpsExchange)) return 403;
        var headers = exchange.getRequestHeaders();
        if (!origin.equals(single(headers, "Origin"))) return 403;
        if ("OPTIONS".equals(exchange.getRequestMethod())) return preflight(exchange, headers);
        if (!"POST".equals(exchange.getRequestMethod())) return 405;
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", origin);
        if (!"application/octet-stream".equalsIgnoreCase(single(headers, "Content-Type"))
                || headers.containsKey("Content-Encoding")) return 415;
        var authorization = single(headers, "Authorization");
        var proof = single(headers, "X-Deposit-Session");
        if (authorization == null || !authorization.startsWith(BEARER) || !opaque(proof)) return 403;
        var permit = authorization.substring(BEARER.length());
        if (!opaque(permit)) return 403;

        var length = single(headers, "Content-Length");
        if (headers.containsKey("Content-Length")) {
            if (length == null || !length.matches("[0-9]+")) return 400;
            try {
                if (Long.parseLong(length) > MAX_SECRET_BYTES) return 413;
            } catch (NumberFormatException overLimit) {
                return 413;
            }
        }
        byte[] buffer = new byte[MAX_SECRET_BYTES + 1];
        byte[] secret = null;
        try {
            var sink = reserve.apply(permit, proof);
            if (sink == null) return 403;
            int size = exchange.getRequestBody().readNBytes(buffer, 0, buffer.length);
            if (size > MAX_SECRET_BYTES) return 413;
            if (size == 0) return 400;
            for (int i = 0; i < size; i++) {
                if (buffer[i] < 33 || buffer[i] > 126) return 400;
            }
            secret = Arrays.copyOf(buffer, size);
            sink.accept(secret);
            return 204;
        } catch (IOException incompleteInput) {
            return 400;
        } catch (RuntimeException unavailable) {
            return 503;
        } finally {
            Arrays.fill(buffer, (byte) 0);
            if (secret != null) Arrays.fill(secret, (byte) 0);
        }
    }

    private int preflight(HttpExchange exchange, Headers headers) {
        var requested = single(headers, "Access-Control-Request-Headers");
        if (!"POST".equals(single(headers, "Access-Control-Request-Method")) || requested == null
                || !Arrays.stream(requested.split(",", -1))
                .allMatch(name -> DEPOSIT_HEADERS.contains(name.strip().toLowerCase(Locale.ROOT)))) return 403;
        var response = exchange.getResponseHeaders();
        response.set("Access-Control-Allow-Origin", origin);
        response.set("Access-Control-Allow-Methods", "POST");
        response.set("Access-Control-Allow-Headers", "Authorization, Content-Type, X-Deposit-Session");
        return 204;
    }

    private static String single(Headers headers, String name) {
        var values = headers.get(name);
        return values != null && values.size() == 1 ? values.getFirst() : null;
    }

    private static boolean opaque(String value) {
        return value != null && value.length() >= 16 && value.length() <= 512
                && value.chars().allMatch(c -> c >= 33 && c <= 126 && c != ',');
    }
}
