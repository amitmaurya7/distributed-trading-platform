package com.dtp.marketdataservice.service;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SetArgs;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.codec.StringCodec;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

@Component
@EnableConfigurationProperties(CacheSettings.class)
class RedisStore {
    private final RedisClient client;
    private final RedisURI uri;
    private final int connectMs;
    private CompletableFuture<StatefulRedisConnection<String, String>> connection =
            CompletableFuture.failedFuture(new IllegalStateException("Not connected"));

    RedisStore(CacheSettings settings, @Value("${REDIS_HOST:localhost}") String host,
               @Value("${REDIS_PORT:6379}") int port, @Value("${REDIS_TLS:false}") boolean tls,
               @Value("${REDIS_USERNAME:default}") String username, @Value("${REDIS_PASSWORD:}") String password) {
        connectMs = settings.connectMs();
        var builder = RedisURI.Builder.redis(host, port).withSsl(tls)
                .withTimeout(Duration.ofMillis(settings.operationMs()));
        if (!password.isEmpty()) {
            builder.withAuthentication(username, password.toCharArray());
        }
        uri = builder.build();
        client = RedisClient.create();
        client.setOptions(ClientOptions.builder()
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .requestQueueSize(512)
                .socketOptions(SocketOptions.builder().connectTimeout(Duration.ofMillis(connectMs)).build())
                .build());
    }

    // Share an in-progress handshake. Lettuce reconnects established connections automatically.
    private synchronized CompletableFuture<StatefulRedisConnection<String, String>> connect() {
        if (connection.isCompletedExceptionally()) {
            connection = client.connectAsync(StringCodec.UTF8, uri).toCompletableFuture();
        }
        return connection;
    }

    String read(String key) throws Exception {
        return connect().get(connectMs, TimeUnit.MILLISECONDS).sync().get(key);
    }

    void write(String key, String value, long ttlMs) throws Exception {
        connect().get(connectMs, TimeUnit.MILLISECONDS).sync().set(key, value, SetArgs.Builder.px(ttlMs));
    }

    @PreDestroy
    void close() {
        client.shutdown();
    }
}
