package com.mikhail.marketdata.cache;

import com.mikhail.common.marketdata.InstrumentIdentity;
import com.mikhail.marketdata.resilience.ExternalSourceUnavailableException;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Неавторитетный кэш только для публичных рыночных снимков. */
@Component
public class MarketCache {
    public enum Region { QUOTE, METADATA, HISTORY, DIVIDEND, NEWS }
    private static final int MAX_CHARS = 256 * 1024;
    private final String prefix;
    private final MarketCacheProperties properties;
    private final RedisSnapshots redis;
    private final ObjectMapper json;
    private final MeterRegistry meters;
    private final ConcurrentHashMap<String, CompletableFuture<Object>> loading = new ConcurrentHashMap<>();
    private final java.util.EnumMap<Region, Semaphore> capacity = new java.util.EnumMap<>(Region.class);

    MarketCache(MarketCacheProperties properties, RedisSnapshots redis, ObjectMapper json, MeterRegistry meters) {
        this.properties = properties;
        this.prefix = "pt:market:v1:" + properties.namespace() + ":";
        this.redis = redis;
        this.json = json;
        this.meters = meters;
        for (Region region : Region.values()) {
            capacity.put(region, new Semaphore(64));
            for (String outcome : new String[]{"hit", "miss", "error", "coalesced", "busy"}) {
                meters.counter("market.cache.requests", "region", region.name(), "outcome", outcome);
            }
        }
    }

    public Duration ttl(Region region) {
        return switch (region) {
            case QUOTE -> properties.quoteTtl();
            case METADATA -> properties.metadataTtl();
            case HISTORY -> properties.historyTtl();
            case DIVIDEND -> properties.dividendTtl();
            case NEWS -> throw new IllegalArgumentException("News TTL belongs to the feed settings");
        };
    }

    /** Для lookup по тикеру stableKey включает подтверждённый инструмент; TTL указателя и payload одинаковый. */
    public <T> T get(Region region, String request, String quoteTicker, Duration ttl, Class<T> type,
                     Predicate<T> valid, Function<T, String> stableKey, Supplier<T> loader) {
        if (!redis.enabled() || ttl.isZero() || ttl.isNegative()) return loader.get();
        String version = quoteTicker == null ? "0" : quoteVersion(quoteTicker);
        String namespace = prefix + region.name() + ":";
        String index = namespace + "i:" + digest(request, version == null ? "unknown" : version);
        String values = namespace + "v:";
        if (version != null) {
            T hit = fromRedis(region, index, values, request, version, type, valid, stableKey);
            if (hit != null) return hit;
        }
        count(region, "miss");
        return singleFlight(region, index, type, () -> {
            // Another writer may have published while this request was waiting to become the leader.
            if (version != null) {
                T hit = fromRedis(region, index, values, request, version, type, valid, stableKey);
                if (hit != null) return hit;
            }
            T result = loader.get();
            if (version != null && result != null && valid.test(result)) {
                try {
                    String body = json.writeValueAsString(result);
                    if (body.length() <= MAX_CHARS) {
                        String payload = values + digest(request, version, stableKey.apply(result));
                        redis.set(payload, body, ttl);
                        redis.set(index, payload, ttl);
                    }
                } catch (RuntimeException failure) {
                    count(region, "error");
                }
            }
            return result;
        });
    }

    public <T> T get(Region region, String stableRequest, Duration ttl, Class<T> type,
                     Predicate<T> valid, Supplier<T> loader) {
        return get(region, stableRequest, null, ttl, type, valid, ignored -> stableRequest, loader);
    }

    /** Публикуется после записи в PostgreSQL. Задержавшийся loader сможет заполнить только старый ключ. */
    public void invalidateQuote(String ticker) {
        if (!redis.enabled()) return;
        try {
            redis.set(generationKey(ticker), UUID.randomUUID().toString(), properties.quoteTtl().plusMinutes(1));
        } catch (RedisSnapshots.Unavailable failure) {
            count(Region.QUOTE, "error");
        }
    }

    public static String listing(String source, InstrumentIdentity identity) {
        return digest(source, identity.externalId(), identity.tradingClass(), identity.kind(),
                identity.isin() == null ? "" : identity.isin());
    }

    public static String digest(String... fields) {
        try {
            var sha = MessageDigest.getInstance("SHA-256");
            for (String field : fields) {
                byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
                sha.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
                sha.update(bytes);
            }
            return HexFormat.of().formatHex(sha.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private String generationKey(String ticker) { return prefix + "generation:" + digest(ticker); }

    private String quoteVersion(String ticker) {
        try {
            String generation = redis.get(generationKey(ticker));
            return generation != null ? generation : redis.initializeGeneration(generationKey(ticker),
                    UUID.randomUUID().toString(), properties.quoteTtl().plusMinutes(1));
        } catch (RedisSnapshots.Unavailable failure) {
            count(Region.QUOTE, "error");
            return null;
        }
    }

    private <T> T fromRedis(Region region, String index, String values, String request, String version,
                            Class<T> type, Predicate<T> valid, Function<T, String> stableKey) {
        try {
            String key = redis.get(index);
            if (key == null) return null;
            if (!key.startsWith(values) || key.length() != values.length() + 64) throw new IllegalArgumentException();
            String body = redis.get(key);
            if (body == null) return null;
            if (body.length() > MAX_CHARS) throw new IllegalArgumentException();
            T decoded = json.readValue(body, type);
            if (decoded != null && valid.test(decoded)) {
                if (!key.equals(values + digest(request, version, stableKey.apply(decoded)))) {
                    throw new IllegalArgumentException("Cache payload does not match request and listing");
                }
                count(region, "hit");
                return decoded;
            }
        } catch (RuntimeException failure) {
            count(region, "error");
        }
        return null;
    }

    private <T> T singleFlight(Region region, String index, Class<T> type, Supplier<T> loader) {
        var active = loading.get(index);
        if (active != null) return follow(region, type, active);
        var slots = capacity.get(region);
        if (!slots.tryAcquire()) {
            count(region, "busy");
            throw unavailable(null);
        }
        var own = new CompletableFuture<Object>();
        var previous = loading.putIfAbsent(index, own);
        if (previous != null) {
            slots.release();
            return follow(region, type, previous);
        }
        try {
            T value = loader.get();
            own.complete(value);
            return value;
        } catch (RuntimeException | Error failure) {
            own.completeExceptionally(failure);
            throw failure;
        } finally {
            loading.remove(index, own);
            slots.release();
        }
    }

    private <T> T follow(Region region, Class<T> type, CompletableFuture<Object> active) {
        count(region, "coalesced");
        try {
            return type.cast(active.get(3, TimeUnit.SECONDS));
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
            if (failure.getCause() instanceof Error error) throw error;
            throw unavailable(failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable(interrupted);
        } catch (TimeoutException timeout) {
            count(region, "busy");
            throw unavailable(timeout);
        }
    }

    private ExternalSourceUnavailableException unavailable(Throwable reason) {
        return new com.mikhail.marketdata.resilience.LocalCacheCapacityException(reason);
    }

    private void count(Region region, String outcome) {
        meters.counter("market.cache.requests", "region", region.name(), "outcome", outcome).increment();
    }
}
