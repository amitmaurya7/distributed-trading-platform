package com.dtp.marketdataservice;

import com.dtp.marketdataservice.service.InstrumentService;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;

import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Import(PostgresTestConfig.class)
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.flyway.locations=filesystem:../user-service/src/main/resources/db/migration",
        "market.cache.enabled=true", "market.cache.version=v8",
        "market.cache.instrument-seconds=4", "market.cache.quote-seconds=2",
        "market.cache.connect-ms=1000", "market.cache.operation-ms=150"
})
@AutoConfigureMockMvc
@DirtiesContext
class RedisIntegrationTest {
    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.2").withExposedPorts(6379)
            .withCommand("sh", "-c", "while true; do redis-server --save \"\" --pidfile /tmp/test.pid; done");
    private static final String PREFIX = "dtp:market:v8:";
    @Autowired InstrumentService service;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManagerFactory emf;
    @Autowired MeterRegistry meters;
    @Autowired MockMvc mvc;

    @DynamicPropertySource
    static void redis(DynamicPropertyRegistry properties) {
        REDIS.start();
        properties.add("REDIS_HOST", REDIS::getHost);
        properties.add("REDIS_PORT", REDIS::getFirstMappedPort);
        properties.add("REDIS_PASSWORD", () -> "");
    }

    @AfterAll
    static void stop() {
        REDIS.stop();
    }

    private String redis(String... args) throws Exception {
        var command = new java.util.ArrayList<>(java.util.List.of("redis-cli", "--raw"));
        command.addAll(java.util.List.of(args));
        return REDIS.execInContainer(command.toArray(String[]::new)).getStdout().strip();
    }

    private double count(String outcome) {
        return meters.counter("market.cache", "outcome", outcome).count();
    }

    @Test
    @Sql("/simulated-instruments.sql")
    void cacheAndRecovery() throws Exception {
        Statistics stats = emf.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);
        jdbc.update("update instruments set current_price=999999999999999.9999 where symbol='TCS'");
        var detail = service.bySymbol("tcs");
        var id = detail.id();
        assertThat(service.byId(id)).isEqualTo(detail);
        var quote = service.quote("TcS");
        assertThat(quote.price().toPlainString()).isEqualTo("999999999999999.9999");
        stats.clear();
        assertThat(service.quote("TCS")).isEqualTo(quote);
        assertThat(service.bySymbol("TcS")).isEqualTo(detail);
        assertThat(service.byId(id)).isEqualTo(detail);
        assertThat(stats.getPrepareStatementCount()).isZero();
        assertThat(count("hit")).isEqualTo(3);
        String quoteKey = PREFIX + "quote:symbol:TCS";
        String symbolKey = PREFIX + "instrument:symbol:TCS";
        assertThat(Long.parseLong(redis("PTTL", quoteKey))).isBetween(1L, 2000L);
        assertThat(Long.parseLong(redis("PTTL", symbolKey))).isBetween(1L, 4000L);
        assertThat(redis("GET", PREFIX + "instrument:id:" + id)).contains("TCS");
        jdbc.update("update instruments set status='INACTIVE' where symbol='TCS'");
        mvc.perform(get("/api/v1/instruments/" + id).header("Cache-Control", "no-cache"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("INACTIVE"));
        assertThat(stats.getPrepareStatementCount()).isOne();
        await().atMost(Duration.ofSeconds(8)).until(() -> redis("EXISTS", quoteKey, symbolKey).equals("0"));
        assertThat(service.quote("TCS").quoteStatus()).isEqualTo("UNAVAILABLE");
        assertThat(service.bySymbol("TCS").status().name()).isEqualTo("INACTIVE");
        assertThat(service.quote("tcs").price()).isNull();

        redis("SET", PREFIX + "quote:symbol:RELIANCE", redis("GET", quoteKey));
        assertThat(service.quote("reliance").price()).isEqualByComparingTo("1450.1234");
        redis("SET", quoteKey, "{bad");
        assertThat(service.quote("TCS").price()).isNull();
        assertThat(count("decode_failure")).isEqualTo(2);
        redis("DEL", quoteKey);
        stats.clear();
        var start = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = IntStream.range(0, 40).mapToObj(i -> pool.submit(() -> {
                start.await();
                return service.quote("TCS");
            })).toList();
            start.countDown();
            for (var future : futures) {
                assertThat(future.get().quoteStatus()).isEqualTo("UNAVAILABLE");
            }
        }
        assertThat(stats.getPrepareStatementCount()).isOne();
        mvc.perform(get("/api/v1/market/quotes/UNKNOWN")).andExpect(status().isNotFound());
        assertThat(redis("EXISTS", PREFIX + "quote:symbol:UNKNOWN")).isEqualTo("0");
        assertThat(service.quote("INFY").price()).isNull();
        for (int i = 0; i < 10; i++) {
            service.freshById(id);
            service.byId(id);
        }
        measure("postgres", stats, 50, () -> service.freshById(id));
        measure("redis", stats, 50, () -> service.byId(id));
        assertThat(redis("CLIENT", "PAUSE", "3000", "ALL")).isEqualTo("OK");
        measure("timeout", stats, 20, () -> service.byId(id));
        assertThat(count("read_failure")).isGreaterThanOrEqualTo(1);
        assertThat(count("fallback")).isGreaterThanOrEqualTo(22);
        String previous = REDIS.execInContainer("cat", "/tmp/test.pid").getStdout().strip();
        redis("SHUTDOWN", "NOSAVE");
        await().atMost(Duration.ofSeconds(10)).until(() ->
                !REDIS.execInContainer("cat", "/tmp/test.pid").getStdout().strip().equals(previous)
                        && "PONG".equals(redis("PING")));
        double before = count("hit");
        await().atMost(Duration.ofSeconds(20)).until(() -> {
            service.byId(id);
            return count("hit") > before;
        });
        assertThat(service.byId(id).status().name()).isEqualTo("INACTIVE");
    }

    private void measure(String mode, Statistics stats, int n, Runnable read) {
        stats.clear();
        double hits = count("hit");
        long[] samples = new long[n];
        for (int i = 0; i < n; i++) {
            long start = System.nanoTime();
            read.run();
            samples[i] = System.nanoTime() - start;
        }
        Arrays.sort(samples);
        System.out.printf("BENCH %s n=%d median=%.3fms p95=%.3fms SQL=%d hits=%.0f%n", mode, n,
                (samples[n/2-1] + samples[n/2])/2e6, samples[(int)Math.ceil(n*.95)-1]/1e6,
                stats.getPrepareStatementCount(), count("hit") - hits);
    }
}
