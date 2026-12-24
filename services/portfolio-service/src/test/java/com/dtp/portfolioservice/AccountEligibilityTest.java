package com.dtp.portfolioservice;

import com.dtp.portfolioservice.client.AccountEligibility;
import com.dtp.portfolioservice.entity.Holding;
import com.dtp.portfolioservice.service.ShareReservations.Eligibility;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

class AccountEligibilityTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private final String token = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");

    @Test
    void onlyTrustedOriginsAndBoundedTimeouts() {
        for (String uri : new String[]{"file:///tmp", "https://u@localhost", "https://example.org?q",
                "https://example.org#x", "https://example.org/path", "http://example.org", "ftp://localhost"}) {
            assertThatThrownBy(() -> new AccountEligibility(URI.create(uri), TIMEOUT, TIMEOUT, token))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        var origin = URI.create("https://example.org");
        assertThatThrownBy(() -> new AccountEligibility(origin, Duration.ZERO, TIMEOUT, token))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AccountEligibility(origin, TIMEOUT, Duration.ZERO, token))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AccountEligibility(origin, TIMEOUT, TIMEOUT, "").verify(7, 1))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void verifyRealHttpIdentityAndStatus() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        var result = new AtomicReference<String>();
        var code = new AtomicInteger(200);
        server.createContext("/internal/v1/account-eligibility", exchange -> {
            try (exchange) {
                if (!("Bearer " + token).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                exchange.getRequestBody().readAllBytes();
                var bytes = result.get().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(code.get(), bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var client = new AccountEligibility(origin, TIMEOUT, TIMEOUT, token);
            String good = "{\"ownerId\":7,\"accountId\":1,\"eligibility\":\"ELIGIBLE\"}";
            result.set(good);
            assertThat(client.verify(7, 1)).isEqualTo(Eligibility.ELIGIBLE);
            for (String bad : new String[]{"", good.replace(":7,", ":8,"), good.replace(":1,", ":2,"), good.replace("\"ELIGIBLE\"", "null")}) {
                result.set(bad);
                assertThatThrownBy(() -> client.verify(7, 1)).isInstanceOf(IllegalStateException.class);
            }
            result.set("{}");
            assertThatThrownBy(() -> client.verify(7, 1)).isInstanceOf(org.springframework.web.client.RestClientException.class);
            result.set(good);
            code.set(503);
            assertThatThrownBy(() -> client.verify(7, 1)).isInstanceOf(IllegalStateException.class);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void blockedSharesAreNeverAvailableForRemoval() {
        var holding = new Holding(1L, 2L, BigDecimal.TEN, BigDecimal.ONE);
        assertThat(holding.reserve(BigDecimal.TEN)).isTrue();
        assertThatThrownBy(() -> holding.removeQuantity(BigDecimal.ONE)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> holding.release(new BigDecimal("11"))).isInstanceOf(IllegalStateException.class);
        holding.addQuantity(BigDecimal.TEN, new BigDecimal("3"));
        assertThat(holding.availableQuantity()).isEqualByComparingTo("10");
        assertThat(holding.getAveragePrice()).isEqualByComparingTo("2");
        holding.release(BigDecimal.TEN);
        holding.removeQuantity(BigDecimal.TEN);
        holding.removeQuantity(BigDecimal.TEN);
        assertThat(holding.getQuantity()).isZero();
        assertThat(holding.getAveragePrice()).isZero();
        assertThatThrownBy(() -> holding.reserve(BigDecimal.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> holding.release(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Holding(1L, 2L, null, BigDecimal.ONE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Holding(1L, 2L, BigDecimal.ONE, BigDecimal.ONE.negate()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
