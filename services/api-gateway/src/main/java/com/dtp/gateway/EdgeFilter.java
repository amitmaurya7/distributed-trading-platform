package com.dtp.gateway;

import com.dtp.gateway.PublicRoutes.Budget;
import com.dtp.gateway.PublicRoutes.Route;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServerRequest;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
final class EdgeFilter implements WebFilter {
    private static final String ID = "X-Request-ID";
    private static final String KEY = "Idempotency-Key";
    private static final Pattern CORRELATION = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern JWT = Pattern.compile("(?i:Bearer) [A-Za-z0-9_-]+[.][A-Za-z0-9_-]+[.][A-Za-z0-9_-]+");
    private static final List<String> SAFE = List.of("Accept", "Content-Type", "If-None-Match",
            "If-Modified-Since", "If-Match", "If-Unmodified-Since", "Cache-Control", KEY);
    private static final Set<String> RESPONSE = Set.of("content-type", "content-length", "content-encoding",
            "etag", "last-modified", "retry-after", "www-authenticate", "allow", "vary");
    private static final String ALLOWED = String.join(", ", SAFE) + ", Authorization, " + ID;

    private final EdgeSettings settings;
    private final TrafficLimits limits;
    private final MeterRegistry meters;
    private final Semaphore capacity;

    EdgeFilter(EdgeSettings settings, TrafficLimits limits, MeterRegistry meters) {
        this.settings = settings;
        this.limits = limits;
        this.meters = meters;
        capacity = new Semaphore(settings.inFlight());
        meters.gauge("gateway.active", capacity, s -> settings.inFlight() - s.availablePermits());
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var request = exchange.getRequest();
        var headers = request.getHeaders();
        var response = exchange.getResponse();
        String method = request.getMethod().name();
        String path = request.getURI().getRawPath();
        HttpServerRequest nativeRequest = ServerHttpRequestDecorator.getNativeRequest(request);
        String raw = nativeRequest.uri().split("[?]", 2)[0];
        String supplied = headers.getFirst(ID);
        String id = supplied != null && CORRELATION.matcher(supplied).matches() ? supplied : UUID.randomUUID().toString();
        String origin = headers.getFirst("Origin");
        boolean cors = origin != null && settings.origins().contains(origin) && single(headers, "Origin");
        boolean preflight = method.equals("OPTIONS");
        String requested = preflight ? headers.getFirst("Access-Control-Request-Method") : method;
        var route = PublicRoutes.match(String.valueOf(requested), raw);
        String group = route.map(Route::target).orElse("local");
        Timer.Sample sample = Timer.start(meters);
        response.beforeCommit(() -> {
            var out = response.getHeaders();
            out.headerNames().removeIf(name -> !RESPONSE.contains(name.toLowerCase(Locale.ROOT)));
            out.set(ID, id);
            out.set("Cache-Control", "no-store");
            out.set("X-Content-Type-Options", "nosniff");
            out.set("X-Frame-Options", "DENY");
            out.set("Referrer-Policy", "no-referrer");
            out.set("Vary", "Origin, Access-Control-Request-Method, Access-Control-Request-Headers");
            if (cors && route.isPresent()) {
                out.setAccessControlAllowOrigin(origin);
                out.set("Access-Control-Expose-Headers", "X-Request-ID, Retry-After");
                if (preflight && HttpStatus.NO_CONTENT.equals(response.getStatusCode())) {
                    out.set("Access-Control-Allow-Methods", requested);
                    out.set("Access-Control-Allow-Headers", ALLOWED);
                }
            }
            return Mono.empty();
        });
        return Mono.defer(() -> {
            if (!raw.equals(path) || !unambiguous(headers)) return error(exchange, 400);
            if (method.equals("GET") && raw.equals("/actuator/health")) return chain.filter(exchange);
            if (route.isEmpty()) return error(exchange, 404);
            if (origin != null && !cors) return error(exchange, 403);
            if (preflight) {
                if (!cors || !single(headers, "Access-Control-Request-Method")
                        || !headers.getAccessControlRequestHeaders().stream().allMatch(EdgeFilter::allowedHeader)) {
                    return error(exchange, 403);
                }
                response.setStatusCode(HttpStatus.NO_CONTENT);
                return response.setComplete();
            }
            return forward(exchange, chain, route.get(), id);
        }).doFinally(signal -> {
            var status = response.getStatusCode();
            String result = status == null ? "aborted" : (status.value() / 100) + "xx";
            sample.stop(meters.timer("gateway.requests", "group", group, "status", result));
        });
    }

    private static boolean allowedHeader(String header) {
        return List.of(ALLOWED.split(", ")).stream().anyMatch(header::equalsIgnoreCase);
    }

    // Netty may reject or normalize framing before WebFlux. Never forward conflicting metadata.
    static boolean unambiguous(HttpHeaders headers) {
        return single(headers, ID) && single(headers, HttpHeaders.HOST)
                && single(headers, HttpHeaders.CONTENT_LENGTH) && single(headers, HttpHeaders.TRANSFER_ENCODING)
                && (headers.getFirst(HttpHeaders.CONTENT_LENGTH) == null
                    || headers.getFirst(HttpHeaders.TRANSFER_ENCODING) == null);
    }

    private static boolean single(HttpHeaders headers, String name) {
        return headers.getOrEmpty(name).size() <= 1;
    }

    private Mono<Void> forward(ServerWebExchange exchange, WebFilterChain chain, Route route, String id) {
        var request = exchange.getRequest();
        var headers = request.getHeaders();
        if (!single(headers, "Authorization") || !single(headers, KEY) || !single(headers, "Content-Type")) {
            return error(exchange, 400);
        }
        String peer = request.getRemoteAddress().getAddress().getHostAddress();
        String client = limits.client(peer, single(headers, "X-Forwarded-For") ? headers.getFirst("X-Forwarded-For") : null);
        int wait = limits.retrySeconds(route.budget(), client, System.nanoTime());
        if (wait > 0) {
            meters.counter("gateway.limited", "group", route.target()).increment();
            exchange.getResponse().getHeaders().set("Retry-After", Integer.toString(wait));
            return error(exchange, 429);
        }
        var safe = new HttpHeaders();
        SAFE.forEach(name -> safe.addAll(name, headers.getOrEmpty(name)));
        safe.set(ID, id);
        if (route.budget() == Budget.READ || route.budget() == Budget.WRITE) {
            String auth = headers.getFirst("Authorization");
            if (auth == null || !JWT.matcher(auth).matches()) {
                exchange.getResponse().getHeaders().set("WWW-Authenticate", "Bearer");
                return error(exchange, 401);
            }
            safe.set("Authorization", auth);
        }
        if (headers.getContentLength() > settings.maxBody()) return error(exchange, 413);
        if (!capacity.tryAcquire()) return error(exchange, 503);
        exchange.getAttributes().put(PublicRoutes.TARGET, route.target());
        return DataBufferUtils.join(request.getBody(), settings.maxBody())
                .map(EdgeFilter::copy).defaultIfEmpty(new byte[0])
                .flatMap(bytes -> {
                    if (request.getMethod().name().equals("GET") && bytes.length > 0) return error(exchange, 400);
                    safe.setContentLength(bytes.length);
                    var clean = new ServerHttpRequestDecorator(request) {
                        @Override public HttpHeaders getHeaders() { return HttpHeaders.readOnlyHttpHeaders(safe); }
                        @Override public Flux<DataBuffer> getBody() {
                            return Flux.defer(() -> Flux.just(exchange.getResponse().bufferFactory().wrap(bytes)));
                        }
                    };
                    return chain.filter(exchange.mutate().request(clean).build());
                })
                .timeout(Duration.ofMillis(settings.timeoutMs()))
                .onErrorResume(DataBufferLimitException.class, failure -> error(exchange, 413))
                .onErrorResume(failure -> {
                    meters.counter("gateway.failure", "group", route.target(), "outcome",
                            failure instanceof TimeoutException ? "timeout" : "upstream").increment();
                    if (exchange.getResponse().isCommitted()) return Mono.error(failure);
                    return error(exchange, failure instanceof TimeoutException ? 504 : 502);
                })
                .doFinally(signal -> capacity.release());
    }

    private static byte[] copy(DataBuffer buffer) {
        try {
            byte[] bytes = new byte[buffer.readableByteCount()];
            buffer.read(bytes);
            return bytes;
        } finally {
            DataBufferUtils.release(buffer);
        }
    }

    private static Mono<Void> error(ServerWebExchange exchange, int code) {
        var response = exchange.getResponse();
        var status = HttpStatus.valueOf(code);
        response.setStatusCode(status);
        var body = ("{\"status\":" + code + ",\"title\":\"" + status.getReasonPhrase() + "\"}")
                .getBytes(StandardCharsets.UTF_8);
        response.getHeaders().setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        response.getHeaders().setContentLength(body.length);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
    }
}
