package com.dtp.accountservice;

import com.dtp.accountservice.repository.AccountRepository;
import com.dtp.accountservice.service.AccountNumberGenerator;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.flyway.locations=filesystem:../user-service/src/main/resources/db/migration"
})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import(PostgresTestConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class AccountIntegrationTest {

    private static final String BASE = "/api/v1/accounts";
    private static final String CASH = "{\"accountType\":\"CASH\"}";
    private static final String OWNER = UUID.randomUUID().toString();
    private static final String OTHER = UUID.randomUUID().toString();
    private static final AtomicInteger redirects = new AtomicInteger();
    private static HttpServer upstream;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired AccountRepository accounts;
    @MockitoSpyBean AccountNumberGenerator numbers;

    @DynamicPropertySource
    static void userService(DynamicPropertyRegistry registry) throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/api/v1/users/me", AccountIntegrationTest::profile);
        upstream.createContext("/redirected", exchange -> {
            redirects.incrementAndGet();
            reply(exchange, 200, "{\"id\":1}");
        });
        upstream.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        upstream.start();
        registry.add("user-service.base-url", () -> "http://127.0.0.1:" + upstream.getAddress().getPort());
        registry.add("user-service.read-timeout", () -> "500ms");
    }

    @AfterAll
    static void stop() {
        upstream.stop(0);
    }

    @BeforeAll
    static void seedOwners(@Autowired JdbcTemplate jdbc) {
        // Only the disposable container needs synthetic parent rows for the V1 foreign key.
        jdbc.update("""
                INSERT INTO users (id,first_name,email,password,status) VALUES
                (1,'One','one@example.org','unused','ACTIVE'),
                (2,'Two','two@example.org','unused','ACTIVE')
                """);
    }

    private static void profile(HttpExchange exchange) throws IOException {
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        if (!"GET".equals(exchange.getRequestMethod()) || exchange.getRequestURI().getQuery() != null) {
            reply(exchange, 400, "{}");
        } else if (("Bearer " + OWNER).equals(auth)) {
            reply(exchange, 200, "{\"id\":1,\"email\":\"one@example.org\"}");
        } else if (("Bearer " + OTHER).equals(auth)) {
            reply(exchange, 200, "{\"id\":2}");
        } else if ("Bearer redirect".equals(auth)) {
            exchange.getResponseHeaders().set("Location", "/redirected");
            reply(exchange, 302, "{}");
        } else if ("Bearer slow".equals(auth)) {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            reply(exchange, 200, "{\"id\":1}");
        } else if ("Bearer unavailable".equals(auth)) {
            reply(exchange, 500, "private-upstream-error");
        } else if ("Bearer malformed".equals(auth)) {
            reply(exchange, 200, "{");
        } else if ("Bearer invalid-id".equals(auth)) {
            reply(exchange, 200, "{\"id\":\"1\"}");
        } else {
            reply(exchange, "Bearer blocked".equals(auth) ? 403 : 401, "private-upstream-error");
        }
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        try (exchange) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private ResultActions create(String token) throws Exception {
        return mvc.perform(post(BASE + "?userId=2").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(CASH));
    }

    private ResultActions read(String token, String suffix) throws Exception {
        return mvc.perform(get(BASE + "/" + suffix).header("Authorization", "Bearer " + token));
    }

    private JsonNode created() throws Exception {
        return mapper.readTree(create(OWNER).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsByteArray());
    }

    @Test
    void repeatedCreatesAreDistinctAndReadsAreOwnerScoped(CapturedOutput output) throws Exception {
        var first = created();
        var second = created();
        String id = first.get("id").asString();
        assertThat(first.propertyNames()).containsExactlyInAnyOrder("id", "accountNumber", "accountType",
                "status", "availableBalance", "blockedBalance");
        assertThat(first.get("accountNumber").asString()).matches("TRD-[0-9a-f-]{36}");
        assertThat(first.get("accountNumber")).isNotEqualTo(second.get("accountNumber"));
        assertThat(first.get("accountType").asString()).isEqualTo("CASH");
        assertThat(first.get("status").asString()).isEqualTo("ACTIVE");
        assertThat(first.get("availableBalance").decimalValue()).isZero();
        assertThat(first.get("blockedBalance").decimalValue()).isZero();
        read(OWNER, id).andExpect(status().isOk())
                .andExpect(content().json(first.toString(), JsonCompareMode.STRICT));
        read(OTHER, "me?userId=1").andExpect(status().isOk()).andExpect(content().json("[]", JsonCompareMode.STRICT));
        for (String target : List.of(id, "9223372036854775807")) {
            read(OTHER, target).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.detail").value("Account not found."));
        }
        var list = mapper.readTree(read(OWNER, "me").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray());
        var ids = list.values().stream().map(row -> row.get("id").asLong()).toList();
        assertThat(ids).isSorted().contains(first.get("id").asLong(), second.get("id").asLong());
        assertFalse(output.getAll().contains(OWNER));
        assertFalse(output.getAll().contains(OTHER));
    }

    @Test
    void databaseRejectsNumberCollisionWithoutLeavingAnExtraRow() throws Exception {
        var first = created();
        long before = accounts.count();
        doReturn(first.get("accountNumber").asString()).when(numbers).next();
        create(OWNER).andExpect(status().isConflict()).andExpect(jsonPath("$.status").value(409))
                .andExpect(content().string(not(containsString("SQL"))));
        assertThat(accounts.count()).isEqualTo(before);
    }

    @Test
    void concurrentCreatesHaveUniquePersistedNumbers() throws Exception {
        int count = 6;
        long before = accounts.count();
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(count)) {
            var results = IntStream.range(0, count).mapToObj(i -> pool.submit(() -> {
                start.await();
                return created().get("accountNumber").asString();
            })).toList();
            start.countDown();
            var unique = new HashSet<String>();
            for (var result : results) {
                unique.add(result.get(15, TimeUnit.SECONDS));
            }
            assertThat(unique).hasSize(count);
            assertThat(accounts.count()).isEqualTo(before + count);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid", "expired", "inactive", "blocked"})
    void rejectedIdentityCannotReadOrWrite(String token) throws Exception {
        long before = accounts.count();
        create(token).andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer"))
                .andExpect(content().string(not(containsString("private-upstream-error"))));
        read(token, "me").andExpect(status().isUnauthorized());
        assertThat(accounts.count()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"unavailable", "slow", "redirect", "malformed", "invalid-id"})
    void verificationFailuresAreUnavailableAndNeverPersist(String token) throws Exception {
        long before = accounts.count();
        create(token).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(content().string(not(containsString("private-upstream-error"))));
        assertThat(redirects.get()).isZero();
        assertThat(accounts.count()).isEqualTo(before);
    }
}
