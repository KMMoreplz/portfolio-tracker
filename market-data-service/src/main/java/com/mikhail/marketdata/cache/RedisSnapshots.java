package com.mikhail.marketdata.cache;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SetArgs;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.codec.StringCodec;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

@Component
class RedisSnapshots {
    private static final long RETRY_NANOS = Duration.ofSeconds(2).toNanos();
    private final RedisClient client;
    private final RedisURI uri;
    private final Duration timeout;
    private CompletableFuture<StatefulRedisConnection<String, String>> opening;
    private long retryAt;
    private boolean coolingDown;

    RedisSnapshots(MarketCacheProperties properties) {
        timeout = properties.timeout();
        if (properties.redisUrl().isBlank()) {
            client = null;
            uri = null;
        } else {
            uri = RedisURI.create(properties.redisUrl());
            uri.setTimeout(timeout);
            client = RedisClient.create();
            client.setOptions(ClientOptions.builder().autoReconnect(false)
                    .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                    .socketOptions(SocketOptions.builder().connectTimeout(timeout).build())
                    .timeoutOptions(TimeoutOptions.builder().fixedTimeout(timeout).build()).build());
        }
    }

    boolean enabled() { return client != null; }

    String get(String key) { return execute(cmd -> cmd.get(key).toCompletableFuture()); }

    String initializeGeneration(String key, String candidate, Duration ttl) {
        String installed = execute(cmd -> cmd.set(key, candidate, SetArgs.Builder.nx().px(ttl.toMillis())).toCompletableFuture());
        return installed == null ? get(key) : candidate;
    }

    void set(String key, String value, Duration ttl) {
        execute(cmd -> cmd.set(key, value, SetArgs.Builder.px(ttl.toMillis())).toCompletableFuture());
    }

    private <T> T execute(Function<RedisAsyncCommands<String, String>, CompletableFuture<T>> action) {
        var connection = connection();
        long started = System.nanoTime();
        CompletableFuture<T> request = null;
        try {
            var opened = connection.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            long remaining = timeout.toNanos() - (System.nanoTime() - started);
            if (remaining <= 0) throw new TimeoutException();
            request = action.apply(opened.async());
            return request.get(remaining, TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            if (request != null) request.cancel(false);
            Thread.currentThread().interrupt();
            throw new Unavailable();
        } catch (ExecutionException | TimeoutException | RuntimeException failure) {
            if (request != null) request.cancel(false);
            discard(connection);
            throw new Unavailable();
        }
    }

    private synchronized CompletableFuture<StatefulRedisConnection<String, String>> connection() {
        if (coolingDown && System.nanoTime() - retryAt < 0) throw new Unavailable();
        if (opening == null) {
            try {
                opening = client.connectAsync(StringCodec.UTF8, uri).toCompletableFuture();
                coolingDown = false;
            } catch (RuntimeException failure) {
                coolingDown = true;
                retryAt = System.nanoTime() + RETRY_NANOS;
                throw new Unavailable();
            }
        }
        return opening;
    }

    private synchronized void discard(CompletableFuture<StatefulRedisConnection<String, String>> connection) {
        if (opening != connection) return;
        opening = null;
        retryAt = System.nanoTime() + RETRY_NANOS;
        coolingDown = true;
        connection.thenAccept(StatefulRedisConnection::closeAsync);
    }

    @PreDestroy void shutdown() {
        if (client != null) client.shutdown(Duration.ZERO, Duration.ofSeconds(1));
    }

    static final class Unavailable extends RuntimeException {}
}
