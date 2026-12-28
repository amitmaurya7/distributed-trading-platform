package com.dtp.orderservice;

import com.dtp.orderservice.client.PlacementClient;
import com.dtp.orderservice.client.ShareClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.http.HttpStatus;
import com.dtp.orderservice.exception.PlacementException;
import com.dtp.orderservice.service.CancellationService;
import com.dtp.orderservice.service.CancellationStore.Release;
import com.dtp.orderservice.service.CancellationStore.ShareRelease;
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
import java.util.concurrent.CountDownLatch;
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
    @Autowired CancellationService cancellations;
    @Autowired PlacementStore store;
    @MockitoBean UserIdentityClient identity;
    @MockitoBean PlacementClient client;
    @MockitoBean ShareClient shares;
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

    @Test
    void matchingDisabledWithoutCredential() throws Exception {
        mvc.perform(get("/internal/v1/matching/next").header("Authorization", "Bearer " + USER))
                .andExpect(status().isUnauthorized());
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
        for (String body : new String[]{BODY.replace("BUY", "SHORT"), BODY.replace("LIMIT", "MARKET"),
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

    private ResultActions cancel(long id) throws Exception {
        return mvc.perform(post(BASE + "/" + id + "/cancel").header("Authorization", "Bearer " + USER));
    }

    private long accepted() throws Exception {
        place().andExpect(status().isCreated());
        return current().orderId();
    }

    @Test
    void cancelThenReplayBothOperations(CapturedOutput logs) throws Exception {
        long id = accepted();
        Placement placement = current();
        String result = cancel(id).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.reference").doesNotExist())
                .andExpect(jsonPath("$.reservedAmount").value(6000))
                .andExpect(jsonPath("$.filledQuantity").value(0))
                .andExpect(jsonPath("$.quantity").value(5))
                .andExpect(jsonPath("$.price").value(1200))
                .andReturn().getResponse().getContentAsString();
        cancel(id).andExpect(status().isOk()).andExpect(content().string(result));
        place().andExpect(status().isOk()).andExpect(content().string(result));
        assertThat(current()).isEqualTo(placement);
        assertThat(db.queryForList("""
                select event_type from domain_outbox where aggregate_id=? and valid_event(event_type,payload)
                order by aggregate_sequence
                """,String.class,Long.toString(id))).containsExactly("ORDER_PLACED","ORDER_CANCELLED");
        verify(client).send(any(), eq(RESERVE));
        verify(client).releaseAccepted(new Release(
                placement.reference(), 7, 1, placement.request().reserve()));
        verifyNoInteractions(shares);
        read("/" + id, USER).andExpect(content().string(result));
        read("/me?status=CANCELLED", USER).andExpect(jsonPath("$.content[*].id",
                org.hamcrest.Matchers.hasItem((int) id)));
        assertThat(logs.getAll()).doesNotContain(USER);
    }

    @Test
    void cancelSecurityAndInput() throws Exception {
        long id = accepted();
        String path = BASE + "/" + id + "/cancel";
        mvc.perform(post(path)).andExpect(status().isUnauthorized());
        for (String token : new String[]{"inactive", "invalid"}) {
            when(identity.verify(token)).thenThrow(new BadCredentialsException("private"));
            mvc.perform(post(path).header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
        }
        mvc.perform(post(path).header("Authorization", "Bearer other")).andExpect(status().isNotFound());
        mvc.perform(post(path).header("Authorization", "Bearer " + USER).contentType("application/json")
                .content("{\"ownerId\":7}")).andExpect(status().isBadRequest());
        cancel(0).andExpect(status().isBadRequest());
        cancel(999999).andExpect(status().isNotFound());
        verify(client, never()).releaseAccepted(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"status='FILLED'", "status='PARTIALLY_FILLED'", "status='REJECTED'",
            "filled_quantity=1", "order_side='SELL'", "order_type='MARKET'", "reserved_amount=5"})
    void ineligible(String mutation) throws Exception {
        long id = accepted();
        db.update("update orders set " + mutation + " where id=?", id);
        cancel(id).andExpect(status().isConflict());
        verify(client, never()).releaseAccepted(any());
        db.update("update orders set status='REJECTED' where id=?", id);
    }

    private void assertCannotMatch(long id) {
        assertThat(db.update("""
                update orders set status='FILLED', filled_quantity=quantity
                where id=? and status='PENDING' and filled_quantity=0
                """, id)).isZero();
    }

    @Test
    void recoveryAndCallerRaceWithoutHoldingTransaction() throws Exception {
        long id = accepted();
        doThrow(new ResourceAccessException("private")).when(client).releaseAccepted(any());
        cancel(id).andExpect(status().isServiceUnavailable()).andExpect(content().string(not(containsString("private"))));
        read("/" + id, USER).andExpect(jsonPath("$.status").value("CANCELLING"));
        assertCannotMatch(id);
        db.update("update orders set cancel_retry_at=now() where id=?", id);
        cancellations.recover();
        assertThat(db.queryForObject("select cancel_retry_at>now() from orders where id=?", Boolean.class, id)).isTrue();
        db.update("update orders set cancel_retry_at=now() where id=?", id);
        var gate = new CyclicBarrier(3);
        var workerAtRelease = new CountDownLatch(1);
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager
                    .isActualTransactionActive()).isFalse();
            workerAtRelease.countDown();
            gate.await(10, SECONDS);
            return null;
        }).when(client).releaseAccepted(any());
        try (var pool = Executors.newFixedThreadPool(3)) {
            var worker = pool.submit(cancellations::recover);
            // SKIP LOCKED can legitimately skip a row held by a caller. Race all three at release.
            assertThat(workerAtRelease.await(10, SECONDS)).isTrue();
            var a = pool.submit(() -> cancel(id));
            var b = pool.submit(() -> cancel(id));
            worker.get(15, SECONDS);
            a.get(15, SECONDS).andExpect(status().isOk());
            b.get(15, SECONDS).andExpect(status().isOk());
        }
        assertCannotMatch(id);
        assertThat(db.queryForObject("select version from orders where id=?", Long.class, id)).isEqualTo(2);
    }

    @Test
    void terminalConflictStopsAutomaticRetryButKeepsIntent() throws Exception {
        long id = accepted();
        doThrow(new PlacementException(HttpStatus.CONFLICT,
                "private")).doNothing().when(client).releaseAccepted(any());
        cancel(id).andExpect(status().isServiceUnavailable());
        assertThat(db.queryForObject("select cancel_retry_at is null from orders where id=?", Boolean.class, id)).isTrue();
        assertCannotMatch(id);
        cancel(id).andExpect(status().isOk());
    }

    @Test
    void failedFinalCommitRemainsRecoverable() throws Exception {
        long id = accepted();
        db.execute("alter table orders add constraint simulate_db_fault check (id<>" + id + " or status<>'CANCELLED')");
        try {
            cancel(id).andExpect(status().isServiceUnavailable()).andExpect(content().string(not(containsString("SQL"))));
            assertCannotMatch(id);
        } finally {
            db.execute("alter table orders drop constraint simulate_db_fault");
        }
        db.update("update orders set cancel_retry_at=now() where id=?", id);
        cancellations.recover();
        read("/" + id, USER).andExpect(jsonPath("$.status").value("CANCELLED"));
    }

    private static final String SELL = BODY.replace("BUY", "SELL");

    private ResultActions sell() throws Exception {
        return place(USER, key, SELL);
    }

    @Test
    void sellCancellationAndPlacementReplayWithoutCash() throws Exception {
        when(shares.send(any(), eq(RESERVE))).thenReturn(HELD);
        String result = sell().andExpect(status().isCreated()).andExpect(jsonPath("$.orderSide").value("SELL"))
                .andExpect(jsonPath("$.reservedAmount").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.filledQuantity").value(0)).andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString();
        Placement accepted = current();
        place(USER, key, SELL.replace(":5,", ":5.0000,")).andExpect(status().isOk()).andExpect(content().string(result));
        place().andExpect(status().isConflict());
        place(USER, key, SELL.replace(":5,", ":4,")).andExpect(status().isConflict());
        read("/" + accepted.orderId(), "other").andExpect(status().isNotFound());
        read("/" + accepted.orderId(), USER).andExpect(content().string(result));
        long id = accepted.orderId();
        mvc.perform(post(BASE + "/" + id + "/cancel").header("Authorization", "Bearer other"))
                .andExpect(status().isNotFound());
        String cancelled = result.replace("PENDING", "CANCELLED")
                .replace("\"remainingQuantity\":5.0000", "\"remainingQuantity\":0.0000")
                .replace("\"cancelledQuantity\":0.0000", "\"cancelledQuantity\":5.0000");
        cancel(id).andExpect(status().isOk()).andExpect(content().string(cancelled));
        cancel(id).andExpect(status().isOk()).andExpect(content().string(cancelled));
        sell().andExpect(status().isOk()).andExpect(content().string(cancelled));
        read("/" + id, USER).andExpect(content().string(cancelled));
        read("/me?status=CANCELLED", USER).andExpect(jsonPath("$.content[*].id",
                org.hamcrest.Matchers.hasItem((int) id)));
        verify(shares).releaseAccepted(new ShareRelease(accepted.reference(), id, 7, 1, 2,
                accepted.request().quantity()));
        due();
        recovery.recover();
        verify(shares).send(any(), eq(RESERVE));
        verify(shares, never()).send(any(), eq(RELEASE));
        verify(client).validateInstrument(2);
        verifyNoMoreInteractions(client);
        assertThat(current()).isEqualTo(accepted);
    }

    @Test
    void sellValidationAndEligibility() throws Exception {
        for (String invalid : new String[]{SELL.replace("LIMIT", "MARKET"), SELL.replace(":5,", ":0,"),
                SELL.replace(":5,", ":-1,"), SELL.replace("1200.0000", "0"), SELL.replace(":5,", ":5.00001,"),
                SELL.replace("1200.0000", "1000000000000000"), SELL.replace("1200.0000", "1.00001")}) {
            place(USER, key, invalid).andExpect(status().isBadRequest());
        }
        place(null, key, SELL).andExpect(status().isUnauthorized());
        when(identity.verify("invalid")).thenThrow(new BadCredentialsException("invalid"));
        place("invalid", key, SELL).andExpect(status().isUnauthorized());
        verifyNoInteractions(shares);
        when(shares.send(any(), any())).thenReturn(NOT_FOUND, REJECTED);
        sell().andExpect(status().isNotFound());
        sell().andExpect(status().isNotFound());
        place(USER, key + "2", SELL).andExpect(status().isConflict());
        verify(shares, times(2)).send(any(), eq(RESERVE));
    }

    @Test
    void competingSellRetriesAndRecoveryKeepOneOrder() throws Exception {
        var barrier = new CyclicBarrier(2);
        doAnswer(call -> { barrier.await(10, SECONDS); return null; }).when(client).validateInstrument(2);
        when(shares.send(any(), any())).thenReturn(HELD);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> sell().andReturn().getResponse());
            var b = pool.submit(() -> sell().andReturn().getResponse());
            var left = a.get(15, SECONDS);
            var right = b.get(15, SECONDS);
            assertThat(java.util.List.of(left.getStatus(), right.getStatus())).containsExactlyInAnyOrder(201, 200);
            assertThat(left.getContentAsString()).isEqualTo(right.getContentAsString());
        }
        verify(shares).send(any(), eq(RESERVE));
        assertThat(current().state()).isEqualTo(Placement.State.ACCEPTED);
    }

    @Test
    void sellRecoveryRacesAndCompensationFencesStaleAcceptance() throws Exception {
        when(shares.send(any(), eq(RESERVE))).thenThrow(new ResourceAccessException("private"));
        sell().andExpect(status().isServiceUnavailable());
        Placement pending = current();
        when(shares.send(any(), eq(RESOLVE))).thenReturn(UNKNOWN);
        due();
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Runnable work = () -> {
                try { gate.await(10, SECONDS); } catch (Exception e) { throw new AssertionError(e); }
                recovery.recover();
            };
            var a = pool.submit(work);
            var b = pool.submit(work);
            a.get(15, SECONDS);
            b.get(15, SECONDS);
        }
        verify(shares).send(pending, RESOLVE);
        db.update("update order_placements set created_at=now()-interval '1 hour' where request_key=?", key);
        when(shares.send(any(), eq(RELEASE))).thenReturn(UNKNOWN, RELEASED);
        due();
        recovery.recover();
        assertThat(store.finish(pending.reference(), Placement.State.ACCEPTED).state()).isEqualTo(Placement.State.RELEASING);
        due();
        recovery.recover();
        sell().andExpect(status().isConflict());
        assertThat(current().orderId()).isNull();
        verify(client, never()).send(any(), any());
    }

    @Test
    void failedSellAcceptanceRetriesAgainstSameHold() throws Exception {
        String request = SELL.replace(":2,", ":889,");
        when(shares.send(any(), any())).thenReturn(HELD);
        place(USER, key, request).andExpect(status().isServiceUnavailable());
        Placement pending = current();
        db.update("insert into instruments(id,symbol,name,instrument_type,status) values (889,'FIXS','Fix','STOCK','ACTIVE')");
        due();
        recovery.recover();
        verify(shares).send(pending, RESOLVE);
        place(USER, key, request).andExpect(status().isOk()).andExpect(jsonPath("$.orderSide").value("SELL"));
    }

    @Test
    void sharePlacementDoesNotCalculateOrRoundCashNotional() throws Exception {
        when(shares.send(any(), eq(RESERVE))).thenReturn(HELD);
        place(USER, key, SELL.replace(":5,", ":0.0001,").replace("1200.0000", "0.0001"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.reservedAmount").doesNotHaveJsonPath());
        place(USER, key + "-large", SELL.replace("1200.0000", "999999999999999.9999"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.orderSide").value("SELL"));
        verify(client, never()).send(any(), any());
    }

    private long pendingSell() throws Exception {
        when(shares.send(any(), eq(RESERVE))).thenReturn(HELD);
        sell().andExpect(status().isCreated());
        return current().orderId();
    }

    @ParameterizedTest
    @ValueSource(strings = {"status='FILLED'", "status='PARTIALLY_FILLED'", "status='REJECTED'",
            "order_type='MARKET'", "filled_quantity=1", "quantity=4", "price=20", "reserved_amount=1"})
    void invalidSellNeverReleases(String mutation) throws Exception {
        long id = pendingSell();
        db.update("update orders set " + mutation + " where id=?", id);
        cancel(id).andExpect(status().isConflict());
        verify(shares, never()).releaseAccepted(any());
        verify(client, never()).releaseAccepted(any());
        db.update("update orders set status='REJECTED' where id=?", id);
    }

    @Test
    void missingPlacementOrLegacyOwnerCannotAuthorize() throws Exception {
        long id = pendingSell();
        db.update("delete from order_placements where order_id=?", id);
        cancel(id).andExpect(status().isConflict());
        db.update("update orders set owner_id=null where id=?", id);
        cancel(id).andExpect(status().isNotFound());
        verify(shares, never()).releaseAccepted(any());
    }

    @Test
    void sellConflictPausesAndDoesNotDiscloseReference(CapturedOutput logs) throws Exception {
        long id = pendingSell();
        String ref = current().reference().toString();
        doThrow(new PlacementException(HttpStatus.CONFLICT, ref)).doNothing().when(shares).releaseAccepted(any());
        cancel(id).andExpect(status().isServiceUnavailable()).andExpect(content().string(not(containsString(ref))));
        assertThat(db.queryForObject("select status='CANCELLING' and cancel_retry_at is null from orders where id=?",
                Boolean.class, id)).isTrue();
        cancellations.recover();
        verify(shares).releaseAccepted(any());
        assertCannotMatch(id);
        cancel(id).andExpect(status().isOk());
        assertThat(logs.getAll()).doesNotContain(USER, ref);
    }

    @Test
    void recoveryRacesCallerAfterSellReleaseTimeout() throws Exception {
        long id = pendingSell();
        Placement original = current();
        var workerReady = new CountDownLatch(1);
        var gate = new CyclicBarrier(2);
        doThrow(new ResourceAccessException("offline")).doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(db.queryForObject("select status from orders where id=?", String.class, id)).isEqualTo("CANCELLING");
            workerReady.countDown();
            gate.await(10, SECONDS);
            return null;
        }).when(shares).releaseAccepted(any());
        cancel(id).andExpect(status().isServiceUnavailable());
        assertCannotMatch(id);
        db.update("update orders set cancel_retry_at=now() where id=?", id);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var worker = pool.submit(cancellations::recover);
            assertThat(workerReady.await(10, SECONDS)).isTrue();
            var caller = pool.submit(() -> cancel(id));
            worker.get(15, SECONDS);
            caller.get(15, SECONDS).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELLED"));
        }
        verify(shares, times(3)).releaseAccepted(new ShareRelease(original.reference(), id, 7, 1, 2,
                original.request().quantity()));
        assertThat(current()).isEqualTo(original);
        assertThat(db.queryForObject("select version from orders where id=?", Long.class, id)).isEqualTo(2);
        assertCannotMatch(id);
    }

    @Test
    void sellFinalWriteFailureResumesFromDurableIntent() throws Exception {
        long id = pendingSell();
        db.execute("alter table orders add constraint fail_sell_final check (id<>" + id + " or status<>'CANCELLED')");
        try {
            cancel(id).andExpect(status().isServiceUnavailable());
            assertCannotMatch(id);
        } finally {
            db.execute("alter table orders drop constraint fail_sell_final");
        }
        db.update("update orders set cancel_retry_at=now() where id=?", id);
        cancellations.recover();
        sell().andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELLED"));
        verify(shares, times(2)).releaseAccepted(any());
    }

    @Test
    void changedPlacementAfterIntentRequiresReview() throws Exception {
        long id = pendingSell();
        doThrow(new ResourceAccessException("offline")).when(shares).releaseAccepted(any());
        cancel(id).andExpect(status().isServiceUnavailable());
        db.update("update order_placements set order_side='BUY' where order_id=?", id);
        db.update("update orders set cancel_retry_at=now() where id=?", id);
        cancellations.recover();
        assertThat(db.queryForObject("select status='CANCELLING' and cancel_retry_at is null from orders where id=?",
                Boolean.class, id)).isTrue();
        cancel(id).andExpect(status().isServiceUnavailable());
        verify(shares).releaseAccepted(any());
        verify(client, never()).releaseAccepted(any());
    }
}
