package com.dtp.portfolioservice;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Import(PostgresTestConfig.class)
@SpringBootTest(properties={"spring.flyway.enabled=true", "inventory.read-timeout=1s",
        "spring.flyway.locations=filesystem:../user-service/src/main/resources/db/migration"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
class PortfolioReadTest {
    private static final String API = "/api/v1/portfolio";
    private static final String ONE = "/accounts/1/holdings/1";
    private static final String AUTH = "Bearer test.user.signature";
    private static final String MACHINE = UUID.randomUUID().toString().replace("-", "").repeat(2);
    private static final String ACCOUNTS = """
            [{"id":1,"status":"ACTIVE","accountType":"CASH"},
             {"id":2,"status":"ACTIVE","accountType":"CASH"},
             {"id":3,"status":"BLOCKED","accountType":"CASH"},
             {"id":4,"status":"ACTIVE","accountType":"MARGIN"}]
            """;
    private static final String QUOTE = """
            {"symbol":"TCS","price":12.5000,"instrumentStatus":"ACTIVE",
             "quoteStatus":"AVAILABLE","priceSource":"SIMULATED"}
            """;
    private static final AtomicInteger calls = new AtomicInteger();
    private static HttpServer server;
    private static volatile long userId;
    private static volatile String accounts;
    private static volatile String quote;
    private static volatile int status;
    private static volatile CountDownLatch entered;
    private static volatile CountDownLatch resume;
    @Autowired JdbcTemplate db;
    @Autowired MockMvc mvc;

    @DynamicPropertySource
    static void setup(DynamicPropertyRegistry registry) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", PortfolioReadTest::respond);
        server.start();
        for (String property : new String[]{"USER_SERVICE_BASE_URL","ACCOUNT_SERVICE_BASE_URL","MARKET_DATA_SERVICE_BASE_URL"}) {
            registry.add(property, () -> "http://127.0.0.1:" + server.getAddress().getPort());
        }
        registry.add("ORDER_SHARE_TOKEN", () -> MACHINE);
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    private static void respond(HttpExchange request) throws IOException {
        try (request) {
            String auth = request.getRequestHeaders().getFirst("Authorization");
            String path = request.getRequestURI().getPath();
            int code = 200;
            String body = "{}";
            if (!"GET".equals(request.getRequestMethod())) {
                code = 405;
            } else if (path.equals("/api/v1/market/quotes/TCS") && auth == null) {
                calls.incrementAndGet();
                entered.countDown();
                try {
                    resume.await(4, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                body = quote;
                code = status;
            } else if (!AUTH.equals(auth)) {
                code = 401;
            } else if (path.equals("/api/v1/users/me")) {
                body = "{\"id\":" + userId + ",\"email\":\"private@example.org\"}";
            } else if (path.equals("/api/v1/accounts/me")) {
                if (accounts == null) code = 503;
                else body = accounts;
            } else {
                code = 404;
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            request.getResponseHeaders().set("Content-Type", "application/json");
            request.sendResponseHeaders(code, bytes.length);
            request.getResponseBody().write(bytes);
        }
    }

    @BeforeEach
    void seed() {
        entered = new CountDownLatch(1);
        resume = new CountDownLatch(0);
        calls.set(0);
        userId = 7;
        accounts = ACCOUNTS;
        quote = QUOTE;
        status = 200;
        db.execute("""
                truncate users,instruments cascade;
                insert into users(id,first_name,email,password,status) values
                    (7,'Test','a@example.org','unused','ACTIVE'),(8,'Other','b@example.org','unused','ACTIVE');
                insert into accounts(id,user_id,account_number,account_type,status) values
                    (1,7,'A','CASH','ACTIVE'),(2,7,'B','CASH','ACTIVE'),(3,7,'C','CASH','BLOCKED'),
                    (4,7,'D','MARGIN','ACTIVE'),(5,8,'E','CASH','ACTIVE');
                insert into instruments(id,symbol,name,instrument_type,status) values
                    (1,'TCS','First','STOCK','ACTIVE'),(2,'OLD','Second','STOCK','INACTIVE');
                insert into holdings(account_id,instrument_id,quantity,blocked_quantity,average_price) values
                    (1,1,2.5,1,10),(2,1,1,1,15),(2,2,0,0,0),(3,1,10,0,20),(4,1,3,0,7),(5,1,88,0,10);
                """);
    }

    private ResultActions read(String path) throws Exception {
        return mvc.perform(get(API + path).header("Authorization", AUTH));
    }

    @Test
    void isolatedCredentialsAndOwnership() throws Exception {
        mvc.perform(get(API + "/me")).andExpect(status().isUnauthorized());
        for (var token : new String[]{"bad", "expired.user.jwt", "forged.user.jwt", MACHINE}) {
            mvc.perform(get(API + "/me").header("Authorization", "Bearer " + token))
                    .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.status").value(401));
        }
        mvc.perform(get(API + "/me").header("Authorization", AUTH, AUTH)).andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/v1/share-reservations/" + UUID.randomUUID() + "/CHECK")
                .header("Authorization", AUTH)).andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/v1/settlements/" + UUID.randomUUID() + "/TRANSFER")
                .header("Authorization", AUTH)).andExpect(status().isUnauthorized());
        mvc.perform(post(API + "/me").header("Authorization", AUTH)).andExpect(status().isForbidden());
        for (String path : new String[]{"/accounts/5?ownerId=8","/accounts/5/summary","/accounts/5/holdings/1",
                "/accounts/99", "/accounts/2/holdings/2"}) {
            read(path).andExpect(status().isNotFound()).andExpect(jsonPath("$.status").value(404));
        }
        read("/accounts/3").andExpect(status().isForbidden());
        read("/accounts/4").andExpect(status().isForbidden());
        for (String path : new String[]{"/accounts/0","/accounts/no","/accounts/1/holdings/-1",
                "/me?page=-1","/me?size=101","/me?size=0","/me?page=10001"}) {
            read(path).andExpect(status().isBadRequest());
        }
        accounts = null;
        read("/me").andExpect(status().isServiceUnavailable());
        accounts = ACCOUNTS.replace("\"id\":1", "\"id\":5");
        read("/me").andExpect(status().isServiceUnavailable());
        assertThat(calls.get()).isZero();
    }

    @Test
    void invalidOwnershipProofFailsClosed() throws Exception {
        userId = 0;
        read("/me").andExpect(status().isServiceUnavailable());
        userId = 7;
        accounts = ACCOUNTS.replace("\"id\":1", "\"id\":0");
        read("/me").andExpect(status().isServiceUnavailable());
        accounts = ACCOUNTS.replace("\"id\":1", "\"id\":2");
        read("/me").andExpect(status().isServiceUnavailable());
        assertThat(calls.get()).isZero();
    }

    @Test
    void pageAndSummaryDeduplicateAndPreserveInventory() throws Exception {
        var before = db.queryForList("select * from holdings order by id");
        read("/me/summary").andExpect(status().isOk())
                .andExpect(jsonPath("$.distinctInstrumentCount").value(1))
                .andExpect(jsonPath("$.positionCount").value(2))
                .andExpect(jsonPath("$.investedCost").value(40))
                .andExpect(jsonPath("$.simulatedMarketValue").value(43.75))
                .andExpect(jsonPath("$.unrealizedPnL").value(3.75))
                .andExpect(jsonPath("$.unrealizedPnLPercentage").value(9.375))
                .andExpect(jsonPath("$.valuationStatus").value("COMPLETE"));
        assertThat(calls.get()).isOne();
        read("/me?size=1&ownerId=8").andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.content[0].accountId").value(1))
                .andExpect(jsonPath("$.content[0].availableQuantity").value(1.5))
                .andExpect(jsonPath("$.content[0].simulatedMarketValue").value(31.25))
                .andExpect(jsonPath("$.content[0].ownerId").doesNotExist());
        read("/me?size=1&page=1").andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.content[0].availableQuantity").value(0))
                .andExpect(jsonPath("$.content[0].unrealizedPnL").value(-2.5));
        read("/accounts/1").andExpect(jsonPath("$.content.length()").value(1));
        assertThat(db.queryForList("select * from holdings order by id")).isEqualTo(before);
        db.update("update holdings set quantity=2,average_price=8 where instrument_id=2");
        read("/accounts/2/summary").andExpect(jsonPath("$.valuationStatus").value("PARTIAL"))
                .andExpect(jsonPath("$.valuedInvestedCost").value(15))
                .andExpect(jsonPath("$.unvaluedInvestedCost").value(16))
                .andExpect(jsonPath("$.simulatedMarketValue").value(nullValue()))
                .andExpect(jsonPath("$.unrealizedPnL").value(nullValue()));
        accounts = "[]";
        read("/me/summary").andExpect(jsonPath("$.positionCount").value(0))
                .andExpect(jsonPath("$.unrealizedPnLPercentage").value(nullValue()));
    }

    @Test
    void malformedUnavailableAndMissingQuotesStayUnpriced() throws Exception {
        for (String invalid : new String[]{"{}", "bad", QUOTE.replace("TCS","OTHER"), QUOTE.replace("ACTIVE","INACTIVE"),
                QUOTE.replace("SIMULATED","LIVE"), QUOTE.replace("AVAILABLE","UNAVAILABLE"),
                QUOTE.replace("12.5000","null"), QUOTE.replace("12.5000","-2"), QUOTE.replace("12.5000","0"),
                QUOTE.replace("12.5000","1e6"), QUOTE.replace("12.5000","1.23456"),
                QUOTE.replace("12.5000","1000000000000000"), QUOTE.replace("12.5000","\"123\"")}) {
            quote = invalid;
            read(ONE).andExpect(status().isOk()).andExpect(jsonPath("$.quoteStatus").value("UNAVAILABLE"))
                    .andExpect(jsonPath("$.currentPrice").value(nullValue()));
        }
        quote = QUOTE;
        for (int code : new int[]{404, 503}) {
            status = code;
            read(ONE).andExpect(jsonPath("$.unrealizedPnL").value(nullValue()));
        }
        status = 200;
        resume = new CountDownLatch(1);
        try {
            read(ONE).andExpect(jsonPath("$.currentPrice").value(nullValue()));
        } finally {
            resume.countDown();
        }
    }

    @Test
    void consistentSnapshotWhileHttpIsBlocked() throws Exception {
        resume = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var future = pool.submit(() -> read(ONE));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(db.queryForObject("""
                        select count(*) from pg_stat_activity where datname=current_database()
                        and state='idle in transaction'
                        """, Integer.class)).isZero();
                db.update("update holdings set quantity=4,blocked_quantity=2 where account_id=1");
            } finally {
                resume.countDown();
            }
            future.get().andExpect(jsonPath("$.totalQuantity").value(2.5))
                    .andExpect(jsonPath("$.availableQuantity").value(1.5));
            read(ONE).andExpect(jsonPath("$.availableQuantity").value(2));
        }
    }

    @Test
    void summaryLimitAndInvalidStoredValuesFailSafely() throws Exception {
        db.update("update holdings set average_price=-1 where account_id=1");
        read(ONE).andExpect(status().isServiceUnavailable());
        db.execute("""
                insert into instruments(id,symbol,name,instrument_type,status)
                    select i,'SYM'||i,'Demo','STOCK','ACTIVE' from generate_series(10,1010) i;
                insert into holdings(account_id,instrument_id,quantity,average_price)
                    select 2,i,1,1 from generate_series(10,1010) i
                """);
        read("/accounts/2/summary").andExpect(status().is(422));
        assertThat(calls.get()).isZero();
    }
}
