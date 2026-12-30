package com.dtp.gateway;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "edge.origins=http://localhost:5173", "edge.max-body=64", "edge.in-flight=2",
        "edge.timeout-ms=1500", "edge.auth-limit=2"})
class GatewayTest {
    private static final String AUTH = "Bearer test.user.jwt";
    private static final String ORIGIN = "http://localhost:5173";
    private static final String ORDERS = "/api/v1/orders";
    private static final AtomicInteger calls = new AtomicInteger();
    private static final CountDownLatch started = new CountDownLatch(2);
    private static final CountDownLatch release = new CountDownLatch(1);
    private static final HttpClient client = HttpClient.newHttpClient();
    private static HttpServer backend;
    private static volatile Headers seen;
    @LocalServerPort int port;

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry props) throws IOException {
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        backend.createContext("/", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                seen = exchange.getRequestHeaders();
                var uri = exchange.getRequestURI();
                if ("disconnect".equals(uri.getQuery())) return;
                if ("wait".equals(uri.getQuery())) {
                    started.countDown();
                    release.await(5, TimeUnit.SECONDS);
                }
                if ("slow".equals(uri.getQuery())) Thread.sleep(2500);
                int code = switch (String.valueOf(uri.getQuery())) {
                    case "foreign" -> 404;
                    case "conflict" -> 409;
                    case "unavailable" -> 503;
                    case "invalid" -> 401;
                    default -> exchange.getRequestMethod().equals("POST") ? 201 : 200;
                };
                byte[] body = exchange.getRequestBody().readAllBytes();
                if (body.length == 0) body = uri.toString().getBytes(StandardCharsets.UTF_8);
                var headers = exchange.getResponseHeaders();
                headers.set("Content-Type", "application/json");
                headers.set("Access-Control-Allow-Origin", "*");
                headers.set("X-Internal", "private");
                headers.set("Set-Cookie", "private");
                exchange.sendResponseHeaders(code, body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        backend.start();
        for (String service : List.of("user", "account", "order", "market", "portfolio")) {
            props.add("edge.targets." + service, () -> "http://127.0.0.1:" + backend.getAddress().getPort());
        }
    }

    @AfterAll
    static void close() {
        release.countDown();
        backend.stop(0);
        client.close();
    }

    HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(7));
    }

    HttpResponse<String> send(HttpRequest.Builder request, int code) throws Exception {
        var result = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(result.statusCode()).as(result.body()).isEqualTo(code);
        return result;
    }

    @Test
    void healthOnly() throws Exception {
        assertThat(send(request("/actuator/health"), 200).body()).contains("UP");
        for (String path : List.of("env", "configprops", "prometheus")) {
            send(request("/actuator/" + path), 404);
        }
    }

    @ParameterizedTest
    @ValueSource(strings={"users/me","accounts/me","accounts/1","accounts/1/transactions","orders/1","orders/me",
            "trades/2","trades/me","portfolio/me","portfolio/me/summary","portfolio/accounts/1",
            "portfolio/accounts/1/summary","portfolio/accounts/1/holdings/2"})
    void reads(String path) throws Exception {
        String target = "/api/v1/" + path + "?page=0&size=1";
        assertThat(send(request(target).header("Authorization", AUTH), 200).body()).isEqualTo(target);
        assertThat(seen.getFirst("Authorization")).isEqualTo(AUTH);
    }

    @Test
    void protectedWrite() throws Exception {
        String body = "{\"price\":0.1234}";
        var result = send(request(ORDERS).headers("Authorization", AUTH, "X-User-ID", "7", "X-Internal", "bad",
                "Cookie", "bad", "X-Forwarded-For", "192.0.2.1", "Forwarded", "host=evil", "Origin", ORIGIN,
                "Idempotency-Key", "order-1", "Content-Type", "application/json", "Accept", "application/json",
                "X-Request-ID", "test-1").POST(HttpRequest.BodyPublishers.ofString(body)), 201);
        assertThat(result.body()).isEqualTo(body);
        assertThat(result.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(result.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
        assertThat(result.headers().firstValue("Referrer-Policy")).contains("no-referrer");
        assertThat(result.headers().firstValue("X-Frame-Options")).contains("DENY");
        assertThat(result.headers().allValues("Access-Control-Allow-Origin")).containsExactly(ORIGIN);
        assertThat(result.headers().firstValue("X-Request-ID")).contains("test-1");
        assertThat(result.headers().firstValue("X-Internal")).isEmpty();
        assertThat(result.headers().firstValue("Set-Cookie")).isEmpty();
        for (String name : List.of("X-User-ID","X-Internal","Cookie","Forwarded","X-Forwarded-For","Origin")) {
            assertThat(seen.getFirst(name)).as(name).isNull();
        }
        assertThat(seen.getFirst("Authorization")).isEqualTo(AUTH);
        assertThat(seen.getFirst("Idempotency-Key")).isEqualTo("order-1");
        assertThat(seen.getFirst("Content-Type")).isEqualTo("application/json");
        assertThat(seen.getFirst("Accept")).isEqualTo("application/json");
        assertThat(seen.getFirst("X-Request-ID")).isEqualTo("test-1");
    }

    @ParameterizedTest
    @ValueSource(strings={"instruments?search=a%20b&page=1","instruments/2","instruments/symbol/AB.C",
            "market/quotes/M%26M", "market/quotes/M&M"})
    void market(String path) throws Exception {
        String target = "/api/v1/" + path;
        if (path.contains("%26")) {
            send(request(target), 404);
            return;
        }
        var result = send(request(target).headers("Authorization", "Bearer ignored", "Cache-Control", "no-cache",
                "X-Request-ID", "unsafe id", "If-None-Match", "abc"), 200);
        assertThat(result.body()).isEqualTo(target);
        assertThat(seen.getFirst("Cache-Control")).isEqualTo("no-cache");
        assertThat(seen.getFirst("If-None-Match")).isEqualTo("abc");
        assertThat(seen.getFirst("Authorization")).isNull();
        assertThat(result.headers().firstValue("X-Request-ID").orElseThrow()).matches("[0-9a-f-]{36}");
    }

    @Test
    void loginRegisterAndThrottle() throws Exception {
        var body = HttpRequest.BodyPublishers.ofString("{}");
        send(request("/api/v1/users/register").POST(body), 201);
        send(request("/api/v1/auth/login").POST(body), 201);
        var denied = send(request("/api/v1/auth/login").header("X-Forwarded-For", "192.0.2.8").POST(body), 429);
        assertThat(denied.headers().firstValue("Retry-After")).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings={"accounts","accounts/4/deposit","accounts/4/withdraw","orders/5/cancel"})
    void writes(String path) throws Exception {
        send(request("/api/v1/" + path).headers("Authorization", AUTH, "Idempotency-Key", "abc")
                .POST(HttpRequest.BodyPublishers.noBody()), 201);
        assertThat(seen.getFirst("Idempotency-Key")).isEqualTo("abc");
    }

    @Test
    void pathsAndMethodsAreClosed() throws Exception {
        int before = calls.get();
        for (String path : List.of("/internal/v1/settlements/1/TRANSFER", "/internal/v1/matching/next",
                "/api/v1/orders/../users/me", "/api/v1/orders/%2e%2e/users/me", "/api/v1/users//me",
                "/api/v1/users/me/", "/api/v1/Users/me", "/api/v1/orders%2fme", "/api/v1/orders;v=1/me",
                "/api/v1/orders/%252Fme", "/api/v1/unknown", "/api/v1/orders/1/cancel", "/actuator",
                "/api/v1/portfolio/accounts/1/holdings", "/api/v1/market/quotes/a%5cb")) {
            send(request(path).header("Authorization", AUTH), 404);
        }
        for (String method : List.of("DELETE","PATCH","POST","PUT","HEAD")) {
            send(request(ORDERS + "/me").method(method, HttpRequest.BodyPublishers.noBody()), 404);
        }
        assertThat(calls.get()).isEqualTo(before);
    }

    @Test
    void rejectsAmbiguousParsedMetadata() {
        var headers = new org.springframework.http.HttpHeaders();
        headers.setContentLength(10);
        assertThat(EdgeFilter.unambiguous(headers)).isTrue();
        headers.add("Transfer-Encoding", "chunked");
        assertThat(EdgeFilter.unambiguous(headers)).isFalse();
        for (String name : List.of("Host", "Transfer-Encoding", "Content-Length")) {
            headers.clear();
            headers.add(name, "first");
            headers.add(name, "second");
            assertThat(EdgeFilter.unambiguous(headers)).isFalse();
        }
    }

    @Test
    void credentialsAndAmbiguity() throws Exception {
        int before = calls.get();
        send(request(ORDERS + "/me").header("X-User-ID","7"), 401);
        send(request(ORDERS + "/me").header("Authorization","Bearer " + "a".repeat(64)), 401);
        for (String key : List.of("Authorization","Idempotency-Key","Content-Type","X-Request-ID")) {
            send(request(ORDERS + "/me").headers(key, AUTH, key, AUTH), 400);
        }
        assertThat(calls.get()).isEqualTo(before);
        send(request(ORDERS + "/me?invalid").header("Authorization", AUTH), 401);
    }

    private HttpRequest.Builder options(String path, String method) {
        return request(path).method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Access-Control-Request-Method", method);
    }

    @Test
    void browserPolicy() throws Exception {
        int before = calls.get();
        var preflight = send(options(ORDERS,"POST").headers("Origin",ORIGIN,
                "Access-Control-Request-Headers","authorization, content-type, idempotency-key"),204);
        assertThat(preflight.headers().allValues("Access-Control-Allow-Origin")).containsExactly(ORIGIN);
        assertThat(preflight.headers().firstValue("Access-Control-Allow-Methods")).contains("POST");
        assertThat(preflight.headers().firstValue("Access-Control-Allow-Credentials")).isEmpty();
        send(options(ORDERS,"POST"),403);
        send(options(ORDERS,"POST").header("Origin","https://other.test"),403);
        send(options(ORDERS,"POST").headers("Origin",ORIGIN,"Origin",ORIGIN),403);
        send(options(ORDERS,"POST").headers("Origin",ORIGIN,"Access-Control-Request-Headers","X-User-ID"),403);
        send(options(ORDERS,"POST").headers("Origin",ORIGIN,"Access-Control-Request-Method","DELETE"),403);
        send(options("/internal/v1/matching/next","GET").header("Origin",ORIGIN),404);
        send(options(ORDERS,"DELETE").header("Origin",ORIGIN),404);
        send(request(ORDERS).header("Origin",ORIGIN).POST(HttpRequest.BodyPublishers.noBody()),401);
        assertThat(calls.get()).isEqualTo(before);
    }

    @Test
    void bodyLimitsIncludeChunkedRequests() throws Exception {
        int before = calls.get();
        var bytes = new byte[65];
        send(request(ORDERS).header("Authorization",AUTH).POST(HttpRequest.BodyPublishers.ofByteArray(bytes)),413);
        send(request(ORDERS).header("Authorization",AUTH).POST(HttpRequest.BodyPublishers
                .ofInputStream(() -> new java.io.ByteArrayInputStream(bytes))),413);
        send(request(ORDERS+"/me").header("Authorization",AUTH).method("GET",HttpRequest.BodyPublishers.ofString("x")),400);
        assertThat(calls.get()).isEqualTo(before);
    }

    @Test
    void upstreamFailuresAndNoReplay() throws Exception {
        send(request(ORDERS+"/1?foreign").header("Authorization",AUTH),404);
        send(request(ORDERS+"/1?unavailable").header("Authorization",AUTH),503);
        int before = calls.get();
        for (var pair : java.util.Map.of("conflict",409,"disconnect",502,"slow",504).entrySet()) {
            send(request(ORDERS+"?"+pair.getKey()).header("Authorization",AUTH)
                    .POST(HttpRequest.BodyPublishers.ofString("{}")),pair.getValue());
        }
        assertThat(calls.get() - before).isEqualTo(3);
    }

    @Test
    void saturationRejectsAndReleasesCapacity() throws Exception {
        var req = request("/api/v1/instruments?wait").build();
        var first = client.sendAsync(req,HttpResponse.BodyHandlers.ofString());
        var second = client.sendAsync(req,HttpResponse.BodyHandlers.ofString());
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            send(request("/api/v1/instruments"),503);
        } finally {
            release.countDown();
        }
        assertThat(first.get().statusCode()).isEqualTo(200);
        assertThat(second.get().statusCode()).isEqualTo(200);
        send(request("/api/v1/instruments"),200);
    }
}
