package com.mikhail.marketdata.cache;

import com.mikhail.marketdata.resilience.*;
import com.mikhail.marketdata.config.MarketDataProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CacheCapacityTest {
    @Test void saturatedQuoteLeadersLeaveCapacityForMetadataAndDoNotTripProvider() throws Exception {
        var redis = mock(RedisSnapshots.class);
        when(redis.enabled()).thenReturn(true);
        var ttl = Duration.ofSeconds(1);
        var cache = new MarketCache(new MarketCacheProperties("", "fixture", ttl,ttl,ttl,ttl,ttl), redis,
                new tools.jackson.databind.ObjectMapper(), new SimpleMeterRegistry());
        var entered = new CountDownLatch(64);
        var release = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i=0;i<64;i++) {
                String key = "key"+i;
                pool.submit(() -> cache.get(MarketCache.Region.QUOTE,key,ttl,String.class,v->true,()-> {
                    entered.countDown();
                    try { release.await(); } catch (InterruptedException ex) { throw new RuntimeException(ex); }
                    return key;
                }));
            }
            try {
                assertTrue(entered.await(10,TimeUnit.SECONDS));
                var retry = new MarketDataProperties.Resilience.Retry(2, 1, 2);
                var cb = new MarketDataProperties.Resilience.CircuitBreaker(50, 2, 2, 1000, 1);
                var resilience = new ResilienceExecutor(new MarketDataProperties(null,0,null,null,null,null,
                        new MarketDataProperties.Resilience(retry,cb)));
                var attempts = new AtomicInteger();
                for (int i=0;i<3;i++) assertThrows(ExternalSourceUnavailableException.class, () ->
                        resilience.execute("fixture", () -> { attempts.incrementAndGet();
                            return cache.get(MarketCache.Region.QUOTE,"excess",ttl,String.class,v->true,()->"unexpected"); }));
                assertEquals(3, attempts.get());
                assertEquals(io.github.resilience4j.circuitbreaker.CircuitBreaker.State.CLOSED,
                        resilience.breakerState("fixture").orElseThrow());
                assertEquals("metadata",cache.get(MarketCache.Region.METADATA,"nested",ttl,String.class,v->true,()->"metadata"));
            } finally { release.countDown(); }
        }
    }
}
