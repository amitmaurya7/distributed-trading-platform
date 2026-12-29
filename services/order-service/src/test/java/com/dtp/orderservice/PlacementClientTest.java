package com.dtp.orderservice;

import com.dtp.orderservice.client.PlacementClient;
import com.dtp.orderservice.service.CancellationStore.Release;
import com.dtp.orderservice.service.CancellationStore.ShareRelease;
import com.dtp.orderservice.client.ServiceHttp;
import com.dtp.orderservice.client.ShareClient;
import com.dtp.orderservice.dto.request.PlaceOrderRequest;
import com.dtp.orderservice.exception.PlacementException;
import com.dtp.orderservice.security.IdentityUnavailableException;
import com.dtp.orderservice.security.UserIdentityClient;
import com.dtp.orderservice.service.Placement;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.web.client.RestClientException;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static com.dtp.orderservice.client.PlacementClient.Action.RESERVE;
import static org.assertj.core.api.Assertions.*;

class PlacementClientTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private final String token = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
    private final Placement order = new Placement(UUID.randomUUID(), 7,
            new PlaceOrderRequest(1, 2, "LIMIT", "BUY", BigDecimal.ONE, BigDecimal.TEN),
            Placement.State.RESERVING, null);
    private HttpServer server;
    private URI origin;
    private PlacementClient client;
    private volatile String response = "{}";
    private volatile int status = 200;
    private volatile String auth;
    private volatile String cacheControl;
    private final AtomicInteger calls = new AtomicInteger();

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                cacheControl = exchange.getRequestHeaders().getFirst("Cache-Control");
                auth = exchange.getRequestHeaders().getFirst("Authorization");
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.getResponseHeaders().set("Location", "/untrusted");
                byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        client = new PlacementClient(origin, origin, TIMEOUT, TIMEOUT, token);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void activeStockDoesNotNeedQuoteOrCredentials() {
        response = "{\"id\":2,\"status\":\"ACTIVE\",\"instrumentType\":\"STOCK\",\"currentPrice\":null}";
        client.validateStock(2);
        assertThat(cacheControl).isEqualTo("no-cache");
        assertThat(auth).isNull();
        response = "{\"reference\":\"" + order.reference() + "\",\"state\":\"HELD\"}";
        assertThat(client.send(order, RESERVE)).isEqualTo(PlacementClient.Result.HELD);
        assertThat(auth.equals("Bearer " + token)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUSPENDED", "INACTIVE", "ETF"})
    void ineligible(String value) {
        boolean etf = "ETF".equals(value);
        response = "{\"id\":2,\"status\":\"" + (etf ? "ACTIVE" : value)
                + "\",\"instrumentType\":\"" + (etf ? "ETF" : "STOCK") + "\"}";
        assertThatThrownBy(() -> client.validateStock(2)).isInstanceOfSatisfying(PlacementException.class,
                e -> assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    void onlyMarket404MeansMissing() {
        status = 404;
        assertThatThrownBy(() -> client.validateStock(2)).isInstanceOfSatisfying(PlacementException.class,
                e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
        for (int code : new int[]{307, 500, 503}) {
            status = code;
            assertThatThrownBy(() -> client.validateStock(2)).isInstanceOf(PlacementException.class);
            assertThatThrownBy(() -> client.send(order, RESERVE)).isInstanceOf(PlacementException.class);
        }
        assertThat(calls.get()).isEqualTo(7);
    }

    @Test
    void malformedAndMismatchedReceiptsCannotConfirm() {
        for (String body : new String[]{"", "{}", "{\"id\":2}", "{\"id\":2,\"status\":\"ACTIVE\"}"}) {
            response = body;
            assertThatThrownBy(() -> client.validateStock(2)).isInstanceOf(PlacementException.class);
        }
        response = "{\"reference\":\"" + order.reference() + "\",\"state\":\"UNEXPECTED\"}";
        assertThatThrownBy(() -> client.send(order, RESERVE)).isInstanceOf(PlacementException.class);
        for (String body : new String[]{"", "{}", "{\"reference\":\"" + order.reference() + "\"}"}) {
            response = body;
            assertThatThrownBy(() -> client.send(order, RESERVE)).isInstanceOf(PlacementException.class);
        }
        assertThatThrownBy(() -> new PlacementClient(origin, origin, TIMEOUT, TIMEOUT, "").validateStock(2))
                .isInstanceOf(PlacementException.class);
    }

    @Test
    void identityChecksFailClosed() {
        var identity = new UserIdentityClient(origin, TIMEOUT, TIMEOUT);
        response = "{\"id\":7}";
        assertThat(identity.verify("user")).isEqualTo(7);
        assertThat(auth).isEqualTo("Bearer user");
        for (String body : new String[]{"", "{}", "{\"id\":\"7\"}", "{\"id\":0}", "{\"id\":999999999999999999999}", "{"}) {
            response = body;
            assertThatThrownBy(() -> identity.verify("user")).isInstanceOf(IdentityUnavailableException.class);
        }
        status = 503;
        assertThatThrownBy(() -> identity.verify("user")).isInstanceOf(IdentityUnavailableException.class);
        for (int code : new int[]{401, 403}) {
            status = code;
            assertThatThrownBy(() -> identity.verify("user")).isInstanceOf(BadCredentialsException.class);
        }
    }

    @Test
    void rejectUntrustedOriginsAndUnboundedTimeouts() {
        for (String uri : new String[]{"file:///tmp", "http://example.org", "ftp://example.org", "https://u@example.org",
                "https://example.org/?q", "https://example.org/#x", "https://example.org/path"}) {
            assertThatThrownBy(() -> ServiceHttp.client(URI.create(uri), TIMEOUT, TIMEOUT))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> ServiceHttp.client(origin, Duration.ZERO, TIMEOUT)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ServiceHttp.client(origin, TIMEOUT, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThat(ServiceHttp.client(URI.create("https://example.org"), TIMEOUT, TIMEOUT)).isNotNull();
    }

    @Test
    void connectionFailureCannotConfirm() {
        server.stop(0);
        assertThatThrownBy(() -> client.send(order, RESERVE)).isInstanceOf(RestClientException.class);
    }

    @Test
    void requiresExactReleaseProof() {
        var release = new Release(order.reference(), 7, 1, BigDecimal.TEN);
        String proof = "{\"reference\":\"" + order.reference() + "\",\"state\":\"RELEASED\",\"releasedAmount\":10}";
        for (String invalid : new String[]{"", "{}", proof.replace("RELEASED", "HELD"),
                proof.replace("10}", "null}"), proof.replace("10}", "11}")}) {
            response = invalid;
            assertThatThrownBy(() -> client.releaseAccepted(release)).isInstanceOf(PlacementException.class);
        }
        response = proof;
        client.releaseAccepted(release);
        for (int code : new int[]{409, 503}) {
            status = code;
            assertThatThrownBy(() -> client.releaseAccepted(release)).isInstanceOfSatisfying(PlacementException.class,
                    e -> assertThat(e.status().value()).isEqualTo(code));
        }
    }

    @Test
    void shareReceiptMustMatchReferenceAndInventory() {
        var shares = new ShareClient(origin, TIMEOUT, TIMEOUT, token, "");
        assertThatThrownBy(() -> new ShareClient(origin, TIMEOUT, TIMEOUT, token, token))
                .isInstanceOf(IllegalArgumentException.class);
        var sell = new Placement(order.reference(), 7, new PlaceOrderRequest(1, 2, "LIMIT", "SELL",
                BigDecimal.ONE, BigDecimal.TEN), Placement.State.RESERVING, null);
        String proof = "{\"reference\":\"" + sell.reference() + "\",\"state\":\"HELD\","
                + "\"command\":{\"ownerId\":7,\"accountId\":1,\"instrumentId\":2,\"quantity\":1}}";
        response = proof;
        assertThat(shares.send(sell, RESERVE)).isEqualTo(PlacementClient.Result.HELD);
        assertThat(auth.equals("Bearer " + token)).isTrue();
        for (String bad : new String[]{"", "{}", proof.replace("HELD", "INVALID"), proof.replace("\"HELD\"", "null"),
                proof.replace(":7,", ":6,"), proof.replace(":1}", ":2}")}) {
            response = bad;
            assertThatThrownBy(() -> shares.send(sell, RESERVE)).isInstanceOf(PlacementException.class);
        }
        status = 503;
        assertThatThrownBy(() -> shares.send(sell, RESERVE)).isInstanceOf(PlacementException.class);
        assertThatThrownBy(() -> new ShareClient(origin, TIMEOUT, TIMEOUT, "", "").requireCredential())
                .isInstanceOf(PlacementException.class);
    }

    @Test
    void strictSellRequiresPositiveProofBoundToOriginalOrder() {
        var shares = new ShareClient(origin, TIMEOUT, TIMEOUT, token, "");
        var release = new ShareRelease(order.reference(), 15, 7, 1, 2, BigDecimal.ONE);
        String proof = "{\"reference\":\"" + order.reference() + "\",\"state\":\"RELEASED\",\"cancelledOrderId\":15,"
                + "\"command\":{\"ownerId\":7,\"accountId\":1,\"instrumentId\":2,\"quantity\":1}}";
        for (String invalid : new String[]{"", "{}", proof.replace("RELEASED", "HELD"),
                proof.replace("\"cancelledOrderId\":15,", ""), proof.replace(":15,", ":16,"),
                proof.replace(":7,", ":8,"), proof.replace(":1}", ":3}")}) {
            response = invalid;
            assertThatThrownBy(() -> shares.releaseAccepted(release)).isInstanceOf(PlacementException.class);
        }
        response = proof;
        shares.releaseAccepted(release);
        assertThat(auth.equals("Bearer " + token)).isTrue();
        for (int code : new int[]{409, 503}) {
            status = code;
            assertThatThrownBy(() -> shares.releaseAccepted(release)).isInstanceOfSatisfying(PlacementException.class,
                    ex -> assertThat(ex.status().value()).isEqualTo(code));
        }
    }
}
