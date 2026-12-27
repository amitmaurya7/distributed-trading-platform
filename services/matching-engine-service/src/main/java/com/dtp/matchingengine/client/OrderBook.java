package com.dtp.matchingengine.client;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;

@Component
@ConditionalOnProperty(name="matching.enabled", havingValue="true")
public class OrderBook {
    public record Pair(long buy, long sell) {}
    public record Claim(UUID executionId, long buy, long sell, long instrumentId,
                        BigDecimal quantity, BigDecimal price) {}

    private final RestClient client;

    public OrderBook(@Value("${ORDER_SERVICE_BASE_URL:http://localhost:8084}") URI origin,
                     @Value("${MATCHING_TOKEN:}") String token,
                     @Value("${matching.connect-timeout:1s}") Duration connect,
                     @Value("${matching.read-timeout:3s}") Duration read) {
        if (origin.getHost() == null || origin.getUserInfo() != null || origin.getQuery() != null
                || origin.getFragment() != null || !Set.of("", "/").contains(origin.getPath())
                || !("https".equals(origin.getScheme()) || ("http".equals(origin.getScheme())
                && Set.of("localhost", "127.0.0.1", "[::1]").contains(origin.getHost())))) {
            throw new IllegalArgumentException("Expected a trusted HTTPS or local Order origin");
        }
        if (!token.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Missing or invalid matching credential");
        }
        var http = HttpClient.newBuilder().connectTimeout(connect)
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(http);
        if (!read.isPositive()) throw new IllegalArgumentException("Positive read timeout required");
        factory.setReadTimeout(read);
        client = RestClient.builder().baseUrl(origin.resolve("/internal/v1/matching").toString())
                .requestFactory(factory)
                .defaultStatusHandler(status -> status.is3xxRedirection(), (req, res) -> {
                    throw new IllegalStateException("Unexpected Order redirect");
                }).defaultHeaders(h -> h.setBearerAuth(token)).build();
    }

    public Claim next() {
        Pair pair = client.get().uri("/next").retrieve().body(Pair.class);
        if (pair == null) return null;
        return client.post().uri("/pairs/{buy}/{sell}", pair.buy(), pair.sell()).retrieve().body(Claim.class);
    }

    public Claim recover() {
        return client.post().uri("/recover").retrieve().body(Claim.class);
    }

    public void confirm(UUID id) {
        client.post().uri("/claims/{id}/confirm", id).retrieve().toBodilessEntity();
    }
}
