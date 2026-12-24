package com.dtp.orderservice;

import com.dtp.orderservice.client.PlacementClient;
import com.dtp.orderservice.security.IdentityUnavailableException;
import com.dtp.orderservice.security.UserIdentityClient;
import com.dtp.orderservice.service.Placement;
import com.dtp.orderservice.service.PlacementRecovery;
import com.dtp.orderservice.service.PlacementStore;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.client.ResourceAccessException;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;

import static com.dtp.orderservice.client.PlacementClient.Action.*;
import static com.dtp.orderservice.client.PlacementClient.Result.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Import(PostgresTestConfig.class)
@SpringBootTest(properties = {"spring.flyway.enabled=true", "placement.recovery-delay-ms=3600000",
        "spring.flyway.locations=filesystem:../user-service/src/main/resources/db/migration"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ExtendWith(OutputCaptureExtension.class)
class OrderIntegrationTest {
    private static final String BASE = "/api/v1/orders";
    private static final String BODY = """
            {"accountId":1,"instrumentId":2,"orderType":"LIMIT","orderSide":"BUY","quantity":5,"price":1200.0000}
            """;
    private static final String USER = UUID.randomUUID().toString();
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate db;
    @Autowired PlacementRecovery recovery;
    @Autowired PlacementStore store;
    @MockitoBean UserIdentityClient identity;
    @MockitoBean PlacementClient client;
    private final String key = UUID.randomUUID().toString();

    @BeforeAll
    static void seed(@Autowired JdbcTemplate db) {
        db.update("insert into users(id,first_name,email,password,status) values (7,'Test','o@example.org','unused','ACTIVE')");
        db.update("insert into accounts(id,user_id,account_number,account_type,status) values (1,7,'a','CASH','ACTIVE')");
        db.update("insert into instruments(id,symbol,name,instrument_type,status) values (2,'T','Test','STOCK','ACTIVE')");
    }

    @BeforeEach
    void setup() {
        when(identity.verify(USER)).thenReturn(7L);
        when(identity.verify("other")).thenReturn(8L);
        when(client.send(any(), any())).thenReturn(HELD);
    }

    private ResultActions place(String token, String requestKey, String body) throws Exception {
        var request = post(BASE).contentType("application/json").content(body);
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (requestKey != null) request.header("Idempotency-Key", requestKey);
        return mvc.perform(request);
    }

    private ResultActions place() throws Exception {
        return place(USER, key, BODY);
    }

    private ResultActions read(String path, String token) throws Exception {
        return mvc.perform(get(BASE + path).header("Authorization", "Bearer " + token));
    }

    private Placement current() {
        return store.find(7, key).orElseThrow();
    }

    private void due() {
        db.update("update order_placements set retry_at=now() where request_key=?", key);
    }

    @Test
    void acceptedReplayAndConflict(CapturedOutput logs) throws Exception {
        String body = place().andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.reservedAmount").value(6000)).andExpect(jsonPath("$.filledQuantity").value(0))
                .andExpect(jsonPath("$.orderSide").value("BUY")).andExpect(jsonPath("$.orderType").value("LIMIT"))
                .andExpect(jsonPath("$.ownerId").doesNotExist()).andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain(USER, key, "reference", "version");
        long id = mapper.readTree(body).get("id").asLong();
        place(USER, key, BODY.replace(":5,", ":5.0000,")).andExpect(status().isOk()).andExpect(content().string(body));
        for (String changed : new String[]{BODY.replace(":5,", ":6,"), BODY.replace("1200", "1100"),
                BODY.replace(":1,", ":3,"), BODY.replace(":2,", ":4,")}) {
            place(USER, key, changed).andExpect(status().isConflict());
        }
        read("/" + id, USER).andExpect(content().string(body));
        read("/" + id, "other").andExpect(status().isNotFound());
        read("/999999", USER).andExpect(status().isNotFound());
        due();
        recovery.recover();
        verify(client, times(1)).send(any(), eq(RESERVE));
        verify(client, never()).send(any(), eq(RELEASE));
        assertThat(logs.getAll()).doesNotContain(USER);
    }

    @Test
    void historyIsOwnerScopedAndStable() throws Exception {
        place().andExpect(status().isCreated());
        String second = UUID.randomUUID().toString();
        place(USER, second, BODY).andExpect(status().isCreated());
        Long last = store.find(7, second).orElseThrow().orderId();
        db.update("update orders set created_at=timestamp '2099-01-01' where id in (?,?)", last, current().orderId());
        read("/me?size=1&status=PENDING", USER).andExpect(jsonPath("$.content[0].id").value(last));
        read("/me?size=1&page=1", USER).andExpect(jsonPath("$.content[0].id").value(current().orderId()));
        read("/me?status=FILLED", USER).andExpect(jsonPath("$.content").isEmpty());
        read("/me", "other").andExpect(jsonPath("$.content").isEmpty());
        for (String path : new String[]{"/me?page=-1", "/me?size=101", "/me?status=BAD", "/x", "/0"}) {
            read(path, USER).andExpect(status().isBadRequest());
        }
    }

    @Test
    void authenticationAndActuator() throws Exception {
        when(identity.verify("invalid")).thenThrow(new BadCredentialsException("private"));
        when(identity.verify("offline")).thenThrow(new IdentityUnavailableException());
        place(null, key, BODY).andExpect(status().isUnauthorized());
        read("/me", "invalid").andExpect(status().isUnauthorized()).andExpect(content().string(not(containsString("private"))));
        place("offline", key, BODY).andExpect(status().isServiceUnavailable());
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
        mvc.perform(get("/actuator/env").header("Authorization", "Bearer " + USER)).andExpect(status().isForbidden());
        verifyNoInteractions(client);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "1.00001", "1000000000000000", "1e3", "\"123\"", "null", "true"})
    void rejectsInvalidNumbers(String value) throws Exception {
        place(USER, key, BODY.replace("1200.0000", value)).andExpect(status().isBadRequest());
        place(USER, key, BODY.replace(":5,", ":" + value + ",")).andExpect(status().isBadRequest());
        verifyNoInteractions(client);
    }

    @Test
    void rejectsAmbiguityAndUnsupportedOrdersBeforeCallingServices() throws Exception {
        for (String body : new String[]{BODY.replace("BUY", "SELL"), BODY.replace("LIMIT", "MARKET"),
                BODY.replace(":1,", ":0,"), BODY.replace(":1,", ":1.2,"), BODY.replace(":2,", ":0,"),
                BODY.replace(":1,", ":\"1\","), BODY.replace("}", ",\"userId\":7}"),
                BODY.replace("}", ",\"price\":1}"), BODY.replace("1200.0000", "999999999999999"),
                BODY.replace(":5,", ":0.0001,").replace("1200.0000", "0.0001"), BODY + "{}", "{}"}) {
            place(USER, key, body).andExpect(status().isBadRequest());
        }
        for (String bad : new String[]{null, "bad key", "", "a".repeat(101)}) {
            place(USER, bad, BODY).andExpect(status().isBadRequest());
        }
        verifyNoInteractions(client);
    }

    @Test
    void concurrentDuplicatesUseOneReferenceAndOneOrder() throws Exception {
        var barrier = new CyclicBarrier(2);
        doAnswer(call -> { barrier.await(10, SECONDS); return null; }).when(client).validateStock(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var left = pool.submit(() -> place().andReturn().getResponse());
            var right = pool.submit(() -> place().andReturn().getResponse());
            var a = left.get(15, SECONDS);
            var b = right.get(15, SECONDS);
            assertThat(java.util.List.of(a.getStatus(), b.getStatus())).containsExactlyInAnyOrder(200, 201);
            assertThat(a.getContentAsString()).isEqualTo(b.getContentAsString());
        }
        verify(client, times(1)).send(any(), eq(RESERVE));
        assertThat(current().orderId()).isNotNull();
    }

    @Test
    void durableDenialsAreNotRetried() throws Exception {
        when(client.send(any(), any())).thenReturn(NOT_FOUND, REJECTED);
        place().andExpect(status().isNotFound());
        place().andExpect(status().isNotFound());
        place("other", key, BODY).andExpect(status().isConflict());
        verify(client, times(2)).send(any(), eq(RESERVE));
    }

    @Test
    void timeoutBeforeCommitAndNoRecordedHold() throws Exception {
        when(client.send(any(), any())).thenThrow(new ResourceAccessException("lost")).thenReturn(UNKNOWN, RELEASED);
        place().andExpect(status().isServiceUnavailable());
        place().andExpect(status().isServiceUnavailable());
        due();
        recovery.recover();
        place().andExpect(status().isConflict());
        assertThat(current().orderId()).isNull();
    }

    @Test
    void failedFinalInsertRecoveredUsingSameReference() throws Exception {
        // Valid market response followed by a missing local FK target faults the order commit.
        String request = BODY.replace(":2,", ":888,");
        place(USER, key, request).andExpect(status().isServiceUnavailable())
                .andExpect(content().string(not(containsString("SQL"))));
        Placement pending = current();
        assertThat(pending.state()).isEqualTo(Placement.State.RESERVING);
        db.update("insert into instruments(id,symbol,name,instrument_type,status) values (888,'FIX','Fix','STOCK','ACTIVE')");
        due();
        recovery.recover();
        verify(client).send(eq(pending), eq(RESOLVE));
        place(USER, key, request).andExpect(status().isOk());
        assertThat(current().state()).isEqualTo(Placement.State.ACCEPTED);
    }

    @Test
    void compensationFencesLateAcceptanceAndRetriesRelease() throws Exception {
        when(client.send(any(), any())).thenReturn(UNKNOWN, HELD, UNKNOWN, RELEASED);
        place().andExpect(status().isServiceUnavailable());
        db.update("update order_placements set created_at=now()-interval '1 hour' where request_key=?", key);
        due();
        recovery.recover();
        assertThat(current().state()).isEqualTo(Placement.State.RELEASING);
        place().andExpect(status().isServiceUnavailable());
        assertThat(store.finish(current().reference(), Placement.State.ACCEPTED).orderId()).isNull();
        due();
        recovery.recover();
        due();
        recovery.recover();
        recovery.recover();
        assertThat(current().state()).isEqualTo(Placement.State.RELEASED);
        verify(client, times(3)).send(any(), eq(RELEASE));
    }

    @Test
    void internalFailuresAreRedacted() throws Exception {
        doThrow(new IllegalStateException("private")).when(client).validateStock(2);
        place().andExpect(status().isInternalServerError()).andExpect(content().string(not(containsString("private"))));
    }
}
