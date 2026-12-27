package com.dtp.matchingengine.service;

import com.dtp.matchingengine.client.OrderBook;
import com.dtp.matchingengine.client.OrderBook.Claim;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.UUID;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkerTest {
    private final UUID id = UUID.randomUUID();
    private final String token = id.toString().replace("-", "").repeat(2);

    private OrderBook client(URI origin, String secret) {
        return new OrderBook(origin, secret, Duration.ofSeconds(1), Duration.ofSeconds(3));
    }

    @Test
    void boundedBatchStopsOnEmptyBook() {
        var orders = mock(OrderBook.class);
        var writer = mock(TradeWriter.class);
        when(orders.next()).thenReturn(new Claim(id,1,2,3,BigDecimal.ONE,BigDecimal.TEN));
        new MatchingWorker(orders,writer,2).poll();
        verify(orders, times(2)).next();
        verify(orders).recover();
        verify(orders,times(2)).confirm(id);
    }

    @Test
    void rejectsRedirectAndNonPositiveReadTimeout() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/", e -> {
            try (e) {
                e.getResponseHeaders().set("Location","/redirect");
                e.sendResponseHeaders(302,-1);
            }
        });
        server.start();
        try {
            var origin = URI.create("http://127.0.0.1:"+server.getAddress().getPort());
            assertThatThrownBy(() -> client(origin,token).next()).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> new OrderBook(origin,token,Duration.ofSeconds(1),Duration.ZERO))
                    .isInstanceOf(IllegalArgumentException.class);
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings={"0","-1","1000000000000000","0.00001"})
    void rejectsInvalidAmounts(String number) {
        assertThatThrownBy(() -> TradeWriter.exact(new BigDecimal(number))).isInstanceOf(ArithmeticException.class);
    }

    @Test
    void neverConfirmsFailedCommit() {
        var sameOrder = new Claim(id,1,1,3,BigDecimal.ONE,BigDecimal.TEN);
        assertThatThrownBy(() -> new TradeWriter(mock()).record(sameOrder))
                .isInstanceOf(IllegalStateException.class);
        var incomplete = new Claim(null,1,2,3,BigDecimal.ONE,BigDecimal.TEN);
        assertThatThrownBy(() -> new TradeWriter(mock()).record(incomplete))
                .isInstanceOf(IllegalArgumentException.class);
        var orders = mock(OrderBook.class);
        var writer = mock(TradeWriter.class);
        Claim claim = new Claim(id,1,2,3,BigDecimal.ONE,BigDecimal.TEN);
        when(orders.recover()).thenReturn(claim);
        doThrow(new IllegalStateException()).doNothing().when(writer).record(claim);
        var worker = new MatchingWorker(orders,writer,1);
        worker.poll();
        verify(orders,never()).confirm(any());
        worker.poll();
        var sequence = inOrder(writer,orders);
        sequence.verify(writer,times(2)).record(claim);
        sequence.verify(orders).confirm(id);
    }

    @Test
    void disallowsInsecureOriginAndMissingCredential() {
        for (String origin : new String[]{"http://example.org","https://user@example.org",
                "https://host/path","https://host#frag","https://host?q","file:/path","ftp://example.org"}) {
            assertThatThrownBy(() -> client(URI.create(origin),token))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> client(URI.create("https://example.org"),""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void contractUsesBearerAndExactTerms() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var confirmed = new AtomicBoolean();
        server.createContext("/internal/v1/matching/", e -> {
            try (e) {
                if (!("Bearer "+token).equals(e.getRequestHeaders().getFirst("Authorization"))) {
                    e.sendResponseHeaders(401,-1);
                    return;
                }
                String path = e.getRequestURI().getPath();
                if (confirmed.get() || path.endsWith("/recover")) {
                    e.sendResponseHeaders(204,-1);
                    return;
                }
                if (path.endsWith("/claims/"+id+"/confirm")) {
                    confirmed.set(true);
                    e.sendResponseHeaders(200,-1);
                    return;
                }
                String json = path.endsWith("/next") ? "{\"buy\":1,\"sell\":2}" : """
                        {"executionId":"%s","buy":1,"sell":2,"instrumentId":3,"quantity":2,"price":12.50}
                        """.formatted(id);
                e.getResponseHeaders().set("Content-Type","application/json");
                e.sendResponseHeaders(200,json.length());
                e.getResponseBody().write(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        });
        server.start();
        try {
            var orders = client(URI.create("http://127.0.0.1:"+server.getAddress().getPort()), token);
            var db = mock(JdbcTemplate.class);
            when(db.update(anyString(), any(Object[].class))).thenReturn(1);
            new MatchingWorker(orders,new TradeWriter(db),1).poll();
            verify(db).update(contains("insert into trades"),eq(id),eq(1L),eq(2L),eq(3L),
                    eq(new BigDecimal("2.0000")),eq(new BigDecimal("12.5000")),eq(new BigDecimal("25.0000")));
            assertThat(confirmed).isTrue();
            assertThat(orders.next()).isNull();
        } finally {
            server.stop(0);
        }
    }
}
