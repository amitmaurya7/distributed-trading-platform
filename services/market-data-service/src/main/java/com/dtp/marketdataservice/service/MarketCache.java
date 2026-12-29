package com.dtp.marketdataservice.service;

import com.dtp.marketdataservice.dto.response.MarketQuoteResponse;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;
import org.springframework.util.ReflectionUtils;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;

@Component
public class MarketCache {
    private record Entry(long expires, String json, String checksum) {}

    private final JsonMapper mapper = new JsonMapper();
    private final CacheSettings settings;
    private final RedisStore redis;
    private final MeterRegistry meters;
    private volatile long retryAfter = System.nanoTime();
    private final LinkedHashMap<String, CompletableFuture<Object>> flights = new LinkedHashMap<>();

    MarketCache(CacheSettings settings, RedisStore redis, MeterRegistry meters) {
        this.settings = settings;
        this.redis = redis;
        this.meters = meters;
    }

    public <T> T lookup(String suffix, Class<T> type, Supplier<T> database) {
        if (!settings.enabled()) {
            return database.get();
        }
        String key = "dtp:market:" + settings.version() + ":" + suffix;
        var mine = new CompletableFuture<Object>();
        CompletableFuture<Object> existing;
        synchronized (flights) {
            existing = flights.putIfAbsent(key, mine);
            // At saturation allow duplicate loads rather than retaining arbitrary request keys.
            if (flights.size() > 256) {
                flights.pollFirstEntry();
            }
        }
        if (existing != null) {
            count("coalesced");
            try {
                return type.cast(existing.join());
            } catch (CompletionException failure) {
                ReflectionUtils.rethrowRuntimeException(failure.getCause());
                throw failure;
            }
        }
        try {
            T result = load(key, type, database);
            mine.complete(result);
            return result;
        } catch (RuntimeException | Error failure) {
            mine.completeExceptionally(failure);
            throw failure;
        } finally {
            synchronized (flights) {
                flights.remove(key, mine);
            }
        }
    }

    private <T> T load(String key, Class<T> type, Supplier<T> database) {
        if (System.nanoTime() - retryAfter < 0) {
            count("fallback");
            return database.get();
        }
        String raw;
        try {
            raw = redis.read(key);
        } catch (Exception failure) {
            retryAfter = System.nanoTime() + Duration.ofSeconds(1).toNanos();
            count("read_failure");
            count("fallback");
            return database.get();
        }
        int seconds = type == MarketQuoteResponse.class ? settings.quoteSeconds() : settings.instrumentSeconds();
        if (raw == null) {
            count("miss");
        } else {
            try {
                Entry entry = mapper.readValue(raw, Entry.class);
                long remaining = entry.expires() - System.currentTimeMillis();
                Assert.isTrue(remaining > 0 && remaining <= seconds * 1000L, "Invalid lifetime");
                Assert.isTrue(checksum(key, entry.expires(), entry.json()).equals(entry.checksum()), "Invalid entry");
                T value = mapper.readValue(entry.json(), type);
                count("hit");
                return value;
            } catch (Exception invalid) {
                count("decode_failure");
                count("fallback");
            }
        }

        long expires = System.currentTimeMillis() + seconds * 1000L;
        T value = database.get();
        try {
            String json = mapper.writeValueAsString(value);
            var entry = new Entry(expires, json, checksum(key, expires, json));
            redis.write(key, mapper.writeValueAsString(entry), expires - System.currentTimeMillis());
        } catch (Exception failure) {
            count("write_failure");
        }
        return value;
    }

    // Detect corruption and swapped values. Redis access still requires a trusted ACL.
    private static String checksum(String key, long expires, String json) throws Exception {
        byte[] bytes = (key + "|" + expires + "|" + json).getBytes(StandardCharsets.UTF_8);
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private void count(String outcome) {
        meters.counter("market.cache", "outcome", outcome).increment();
    }
}
