package com.dtp.marketdataservice.service;

import com.dtp.marketdataservice.dto.response.MarketQuoteResponse;
import com.dtp.marketdataservice.enums.InstrumentStatus;
import com.dtp.marketdataservice.exception.InstrumentNotFoundException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.math.BigDecimal;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class MarketCacheTest {
    private final CacheSettings settings = new CacheSettings(true, "v1", 5, 300, 200, 100);
    private final RedisStore redis = mock(RedisStore.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final MarketCache cache = new MarketCache(settings, redis, meters);
    private static final String KEY = "dtp:market:v1:quote:symbol:TCS";
    private static final MarketQuoteResponse QUOTE = new MarketQuoteResponse("TCS", new BigDecimal("3200.0000"),
            "AVAILABLE", "SIMULATED", InstrumentStatus.ACTIVE);

    private MarketQuoteResponse read(Supplier<MarketQuoteResponse> loader) {
        return cache.lookup("quote:symbol:TCS", MarketQuoteResponse.class, loader);
    }

    @Test
    void missThenHitPreservesScaleAndDoesNotRefresh() throws Exception {
        doAnswer(call -> {
            String json = call.getArgument(1);
            when(redis.read(KEY)).thenReturn(json);
            return null;
        }).when(redis).write(eq(KEY), anyString(), anyLong());
        assertThat(read(() -> QUOTE)).isEqualTo(QUOTE);
        assertThat(read(() -> fail("unexpected query"))).isEqualTo(QUOTE);
        verify(redis).write(eq(KEY), anyString(), longThat(ms -> ms > 0 && ms <= 5000));
    }

    @Test
    void disabledNeverTouchesRedis() {
        var disabled = new MarketCache(new CacheSettings(false, "v1", 5, 300, 200, 100), redis, meters);
        assertThat(disabled.lookup("quote:symbol:TCS", MarketQuoteResponse.class, () -> QUOTE)).isEqualTo(QUOTE);
        verifyNoInteractions(redis);
    }

    @Test
    void refusedConnectionWithCredentialsDoesNotPreventDatabaseRead() {
        var unavailable = new RedisStore(settings, "127.0.0.1", 1, false, "default", java.util.UUID.randomUUID().toString());
        try {
            var fallback = new MarketCache(settings, unavailable, meters);
            assertThat(fallback.lookup("quote:symbol:TCS", MarketQuoteResponse.class, () -> QUOTE)).isEqualTo(QUOTE);
            assertThat(meters.get("market.cache").tag("outcome", "read_failure").counter().count()).isOne();
        } finally {
            unavailable.close();
        }
    }

    @Test
    void cacheFailuresDoNotHideSqlErrorsOrDiscardSuccess() throws Exception {
        when(redis.read(KEY)).thenThrow(new IllegalStateException()).thenReturn(null);
        var sql = new DataAccessResourceFailureException("unavailable");
        assertThatThrownBy(() -> read(() -> { throw sql; })).isSameAs(sql);
        assertThatThrownBy(() -> read(() -> { throw new InstrumentNotFoundException(); }))
                .isInstanceOf(InstrumentNotFoundException.class);
        verify(redis, never()).write(anyString(), anyString(), anyLong());
        var recovered = new MarketCache(settings, redis, meters);
        doThrow(new IllegalStateException()).when(redis).write(anyString(), anyString(), anyLong());
        assertThat(recovered.lookup("quote:symbol:TCS", MarketQuoteResponse.class, () -> QUOTE)).isSameAs(QUOTE);
        assertThat(meters.get("market.cache").tag("outcome", "write_failure").counter().count()).isOne();
    }

    @Test
    void expiredImmortalAndMalformedValuesReload() throws Exception {
        when(redis.read(KEY)).thenReturn("{\"expires\":1}", "{\"expires\":9223372036854775807}", "bad");
        var queries = new AtomicInteger();
        for (int i = 0; i < 3; i++) {
            read(() -> { queries.incrementAndGet(); return QUOTE; });
        }
        assertThat(queries.get()).isEqualTo(3);
        verify(redis, times(3)).write(eq(KEY), anyString(), anyLong());
    }

    @Test
    void concurrentWaiterGetsSameSqlFailureAndNextRequestCanRetry() throws Exception {
        var failure = new DataAccessResourceFailureException("offline");
        var ready = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var owner = pool.submit(() -> read(() -> {
                ready.countDown();
                try {
                    finish.await();
                } catch (InterruptedException ex) {
                    throw new IllegalStateException(ex);
                }
                throw failure;
            }));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            var waiter = pool.submit(() -> read(() -> fail("duplicate SQL")));
            try {
                org.awaitility.Awaitility.await().until(() ->
                        meters.counter("market.cache", "outcome", "coalesced").count() == 1);
            } finally {
                finish.countDown();
            }
            assertThatThrownBy(owner::get).hasCause(failure);
            assertThatThrownBy(waiter::get).hasCause(failure);
            assertThat(read(() -> QUOTE)).isSameAs(QUOTE);
        }
    }

    @Test
    void boundedFlightsRemainUsableAtSaturation() throws Exception {
        var ready = new CountDownLatch(257);
        var finish = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int i = 0; i < 257; i++) {
                    String key = "instrument:id:" + i;
                    pool.submit(() -> cache.lookup(key, String.class, () -> {
                        ready.countDown();
                        try {
                            finish.await();
                        } catch (InterruptedException ex) {
                            throw new IllegalStateException(ex);
                        }
                        return key;
                    }));
                }
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(read(() -> QUOTE)).isSameAs(QUOTE);
            } finally {
                finish.countDown();
            }
        }
    }
}
