package com.dtp.orderservice;

import com.dtp.orderservice.exception.PlacementException;
import com.dtp.orderservice.security.UserIdentityClient;
import com.dtp.orderservice.service.CancellationStore;
import com.dtp.orderservice.service.MatchBook;
import com.dtp.orderservice.service.MatchBook.Pair;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Import(PostgresTestConfig.class)
@SpringBootTest(properties={"spring.flyway.enabled=true", "matching.enabled=true",
        "spring.flyway.locations=filesystem:../user-service/src/main/resources/db/migration"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
class MatchIntegrationTest {
    private static final String TOKEN = UUID.randomUUID().toString().replace("-", "").repeat(2);
    private static final String API = "/internal/v1/matching";
    @DynamicPropertySource
    static void credentials(DynamicPropertyRegistry properties) {
        properties.add("MATCHING_TOKEN", () -> TOKEN);
    }

    @Autowired JdbcTemplate db;
    @Autowired MockMvc mvc;
    @Autowired MatchBook book;
    @Autowired CancellationStore cancellations;
    @MockitoBean UserIdentityClient identity;

    @BeforeEach
    void setup() {
        when(identity.verify("buyer")).thenReturn(1L);
        when(identity.verify("seller")).thenReturn(2L);
        when(identity.verify("other")).thenReturn(3L);
        db.execute("truncate users,instruments,wallet_reservations,share_reservations cascade");
        db.update("""
                insert into users(id,first_name,email,password,status)
                values (1,'A','a@example.org','unused','ACTIVE'),(2,'B','b@example.org','unused','ACTIVE')
                """);
        db.update("""
                insert into accounts(id,user_id,account_number,account_type,status)
                values (1,1,'a','CASH','ACTIVE'),(2,2,'b','CASH','ACTIVE')
                """);
        db.update("insert into instruments(id,symbol,name,instrument_type,status) values(1,'A','A','STOCK','ACTIVE')");
        order(1, "BUY", 11);
        order(2, "SELL", 9);
    }

    private void order(int id, String side, int price) {
        int owner = side.equals("BUY") ? 1 : 2;
        UUID ref = UUID.randomUUID();
        db.update("""
                insert into orders(id,owner_id,account_id,instrument_id,order_type,order_side,quantity,price,
                    reserved_amount,status,created_at) values(?,?,?,1,'LIMIT',?,2,?,?,'PENDING','2026-01-01')
                """, id, owner, owner, side, price, owner == 1 ? price*2 : null);
        db.update("""
                insert into order_placements(reference,owner_id,account_id,request_key,instrument_id,order_side,
                    quantity,price,state,order_id,retry_at) values(?,?,?,?,1,?,2,?,'ACCEPTED',?,now())
                """, ref, owner, owner, "key"+id, side, price, id);
        if (owner == 1) {
            db.update("insert into wallet_reservations values(?,1,1,?,'HELD')", ref, price*2);
        } else {
            db.update("""
                    insert into share_reservations(reference,owner_id,account_id,instrument_id,quantity,state)
                    values(?,2,2,1,2,'HELD')
                    """, ref);
        }
    }

    @Test
    void priorityAndRestingPrice() {
        order(3,"BUY",12);
        order(4,"SELL",8);
        order(5,"SELL",8);
        assertThat(book.next()).contains(new Pair(3,4));
        assertThatThrownBy(() -> book.claim(3,99)).isInstanceOf(PlacementException.class);
        assertThatThrownBy(() -> book.claim(3,5)).isInstanceOf(PlacementException.class);
        assertThatThrownBy(() -> book.claim(1,2)).isInstanceOf(PlacementException.class);
        db.update("update orders set created_at='2025-01-01' where id=5");
        assertThat(book.next()).contains(new Pair(3,5));
        assertThat(book.claim(3,5).price()).isEqualByComparingTo("8");
        assertThat(book.claim(1,4).price()).isEqualByComparingTo("11");
    }

    @ParameterizedTest
    @ValueSource(strings={
            "insert into instruments(id,symbol,name,instrument_type,status) values(2,'B','B','STOCK','ACTIVE'); "
                + "update orders set instrument_id=2 where id=2; update order_placements set instrument_id=2 where order_id=2; "
                + "update share_reservations set instrument_id=2",
            "update instruments set status='INACTIVE'",
            "update instruments set instrument_type='ETF'",
            "update accounts set status='BLOCKED'",
            "update orders set status='CANCELLING' where id=2",
            "update orders set status='CANCELLED' where id=1",
            "update orders set status='REJECTED'",
            "update orders set status='FILLED'",
            "update orders set status='PARTIALLY_FILLED'",
            "delete from order_placements where order_id=2",
            "update orders set owner_id=1,account_id=1; update order_placements set owner_id=1,account_id=1; "
                + "update share_reservations set owner_id=1,account_id=1",
            "update accounts set user_id=2 where id=1",
            "update orders set order_type='MARKET'",
            "update orders set filled_quantity=1",
            "update order_placements set price=10",
            "update wallet_reservations set amount=20",
            "update share_reservations set state='RELEASED'",
            "update orders set price=12 where id=2; update order_placements set price=12 where order_id=2",
            "update orders set quantity=3 where id=2; update order_placements set quantity=3 where order_id=2; update share_reservations set quantity=3",
            "update accounts set user_id=1; update orders set owner_id=1; update order_placements set owner_id=1; update share_reservations set owner_id=1"
    })
    void staleDiscoveryFailsClosed(String mutation) {
        assertThat(book.next()).isPresent();
        db.execute(mutation);
        assertThat(book.next()).isEmpty();
        assertThatThrownBy(() -> book.claim(1,2)).isInstanceOf(PlacementException.class);
        assertThat(db.queryForObject("select count(*) from match_claims", Integer.class)).isZero();
    }

    @Test
    void serviceIdentityAndDurableProof() throws Exception {
        String auth = "Bearer " + TOKEN;
        mvc.perform(get("/api/v1/trades/me")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/trades/me?size=101").header("Authorization","Bearer buyer"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/internal/other").header("Authorization",auth))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.status").value(403));
        mvc.perform(get(API+"/next").header("Authorization","Bearer invalid"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.status").value(401));
        mvc.perform(post(API+"/claims/"+UUID.randomUUID()+"/confirm").header("Authorization",auth))
                .andExpect(status().isNotFound());
        mvc.perform(get(API+"/next")).andExpect(status().isUnauthorized());
        mvc.perform(post(API+"/pairs/1/2").header("Authorization","Bearer buyer")).andExpect(status().isUnauthorized());
        mvc.perform(get(API+"/next").header("Authorization",auth)).andExpect(jsonPath("$.buy").value(1));
        mvc.perform(post(API+"/pairs/1/2").header("Authorization",auth)).andExpect(status().isOk());
        var claim = book.claim(1,2);
        String url = API+"/claims/"+claim.executionId();
        mvc.perform(get(url).header("Authorization",auth)).andExpect(jsonPath("$.price").value(11));
        mvc.perform(post(url+"/confirm").header("Authorization",auth)).andExpect(status().isConflict());
        assertThat(book.recover()).isEmpty();
        db.update("update match_claims set retry_at=now()");
        mvc.perform(post(API+"/recover").header("Authorization",auth))
                .andExpect(jsonPath("$.executionId").value(claim.executionId().toString()));
        String insert = """
                insert into trades(execution_id,buy_order_id,sell_order_id,instrument_id,quantity,price,total_amount)
                values(?,1,2,1,2,?,?) returning id
                """;
        assertThatThrownBy(() -> db.queryForObject(insert,Long.class,claim.executionId(),10,20))
                .isInstanceOf(DataIntegrityViolationException.class);
        long id = db.queryForObject(insert,Long.class,claim.executionId(),11,22);
        db.update("update orders set status='REJECTED' where id=2");
        assertThatThrownBy(() -> book.confirm(claim.executionId())).isInstanceOf(PlacementException.class);
        assertThat(db.queryForObject("select status from orders where id=1",String.class)).isEqualTo("MATCHING");
        db.update("update orders set status='MATCHING' where id=2");
        db.update("update orders set price=10 where id=2");
        assertThatThrownBy(() -> book.confirm(claim.executionId())).isInstanceOf(PlacementException.class);
        db.update("update orders set price=9 where id=2");
        String trade = "/api/v1/trades/"+id;
        mvc.perform(get(trade).header("Authorization","Bearer buyer")).andExpect(status().isNotFound());
        for (int i=0; i<2; i++) {
            mvc.perform(post(url+"/confirm").header("Authorization",auth)).andExpect(status().isOk());
        }
        mvc.perform(get(trade).header("Authorization","Bearer buyer")).andExpect(jsonPath("$.orderId").value(1))
                .andExpect(jsonPath("$.settlementStatus").value("PENDING"))
                .andExpect(jsonPath("$.sellOrderId").doesNotExist()).andExpect(jsonPath("$.totalAmount").value(22));
        mvc.perform(get("/api/v1/trades/me?page=1&size=1").header("Authorization","Bearer buyer"))
                .andExpect(content().json("[]"));
        mvc.perform(get(trade).header("Authorization","Bearer other")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/trades/me").header("Authorization","Bearer seller"))
                .andExpect(jsonPath("$[0].orderId").value(2));
        assertThat(db.queryForObject("""
                select count(*) from orders where status='MATCHED_PENDING_SETTLEMENT'
                and filled_quantity=0 and version=2
                """,Integer.class)).isEqualTo(2);
    }

    @Test
    void concurrentClaimsHaveOneIdentity() throws Exception {
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var future = pool.submit(() -> { gate.await(5,TimeUnit.SECONDS); return book.claim(1,2); });
            gate.await(5,TimeUnit.SECONDS);
            assertThat(book.claim(1,2)).isEqualTo(future.get(10,TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void cancellationAndMatchingAreMutuallyExclusive(int side) throws Exception {
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var cancel = pool.submit(() -> {
                gate.await(5,TimeUnit.SECONDS);
                return catchThrowable(() -> cancellations.begin(new CancellationStore.Target(side,side)));
            });
            gate.await(5,TimeUnit.SECONDS);
            var match = catchThrowable(() -> book.claim(1,2));
            var failure = cancel.get(10,TimeUnit.SECONDS);
            if (match == null) {
                assertThat(failure).isInstanceOf(PlacementException.class);
                assertThat(db.queryForList("select status from orders",String.class)).containsExactly("MATCHING","MATCHING");
            } else {
                assertThat(match).isInstanceOf(PlacementException.class);
                assertThat(failure).isNull();
                assertThat(db.queryForList("select status from orders order by id",String.class))
                        .containsExactlyInAnyOrder("PENDING","CANCELLING");
            }
        }
    }

    @Test
    void equalLimitsAndFifoOnBothSides() {
        order(3, "BUY", 11);
        order(4, "SELL", 9);
        assertThat(book.next()).contains(new Pair(1,2));
        db.update("update orders set created_at='2025-01-01' where id in (3,4)");
        assertThat(book.next()).contains(new Pair(3,4));
        assertThat(book.claim(3,4).price()).isEqualByComparingTo("11");
        db.update("update orders set price=11 where id=2");
        db.update("update order_placements set price=11 where order_id=2");
        assertThat(book.claim(1,2).price()).isEqualByComparingTo("11");
    }

    @Test
    void skipsIncompatibleHigherBid() {
        order(3, "BUY", 20);
        db.update("update orders set quantity=3,reserved_amount=60 where id=3");
        db.update("update order_placements set quantity=3 where order_id=3");
        db.update("update wallet_reservations set amount=60 where amount=40");
        assertThat(book.next()).contains(new Pair(1,2));
        book.claim(1,2);
        assertThat(db.queryForObject("select status from orders where id=3", String.class)).isEqualTo("PENDING");
    }

    @Test
    void compensationCannotReleaseClaimedHolds() {
        var claim = book.claim(1,2);
        for (String table : new String[]{"wallet_reservations","share_reservations"}) {
            assertThatThrownBy(() -> db.update("update "+table+" set state='RELEASED'"))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
        assertThatThrownBy(() -> db.update("""
                insert into trades(buy_order_id,sell_order_id,instrument_id,quantity,price,total_amount)
                values(1,2,1,2,11,22)
                """)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(book.read(claim.executionId())).isEqualTo(claim);
    }

    @Test
    void concurrentRecoveryLeasesOneClaim() throws Exception {
        var claim = book.claim(1,2);
        db.update("update match_claims set retry_at=now()");
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { gate.await(5, TimeUnit.SECONDS); return book.recover(); });
            gate.await(5, TimeUnit.SECONDS);
            var second = book.recover();
            assertThat(java.util.stream.Stream.of(first.get(10, TimeUnit.SECONDS), second)
                    .flatMap(java.util.Optional::stream)).containsExactly(claim);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1,2})
    void cancellationWinsAndRemainsExclusive(int side) {
        var target = new CancellationStore.Target(side, side);
        cancellations.begin(target);
        assertThatThrownBy(() -> book.claim(1,2)).isInstanceOf(PlacementException.class);
        cancellations.finish(target);
        assertThat(book.next()).isEmpty();
        assertThatThrownBy(() -> book.claim(1,2)).isInstanceOf(PlacementException.class);
        assertThat(db.queryForObject("select count(*) from match_claims", Integer.class)).isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {1,2})
    void differentPairsCompeteForOneSide(int shared) throws Exception {
        order(3,shared == 1 ? "SELL" : "BUY",shared == 1 ? 9 : 11);
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var loser = pool.submit(() -> {
                gate.await(5,TimeUnit.SECONDS);
                return catchThrowable(() -> book.claim(shared == 1 ? 1 : 3,shared == 1 ? 3 : 2));
            });
            gate.await(5,TimeUnit.SECONDS);
            var winner = book.claim(1,2);
            assertThat(loser.get(10,TimeUnit.SECONDS)).isInstanceOf(PlacementException.class);
            assertThat(book.claim(1,2)).isEqualTo(winner);
            assertThat(db.queryForObject("select count(*) from match_claims",Integer.class)).isOne();
            assertThat(db.queryForObject("select status from orders where id=3",String.class)).isEqualTo("PENDING");
        }
    }

    @Test
    void failedClaimRollsBackBothOrders() {
        db.execute("alter table orders add constraint interrupt_claim check(id<>2 or status<>'MATCHING')");
        try {
            assertThatThrownBy(() -> book.claim(1,2)).isInstanceOf(DataIntegrityViolationException.class);
            assertThat(db.queryForObject("select count(*) from orders where status='PENDING' and version=0",
                    Integer.class)).isEqualTo(2);
            assertThat(db.queryForObject("select count(*) from match_claims", Integer.class)).isZero();
        } finally {
            db.execute("alter table orders drop constraint interrupt_claim");
        }
    }

    @Test
    void inconsistentClaimPausesWithBothHolds() {
        book.monitor();
        var claim = book.claim(1,2);
        assertThatThrownBy(() -> db.update("update match_claims set price=9"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> db.update("update order_placements set owner_id=9"))
                .isInstanceOf(DataIntegrityViolationException.class);
        db.update("""
                insert into trades(execution_id,buy_order_id,sell_order_id,instrument_id,quantity,price,total_amount)
                values(?,1,2,1,2,11,22)
                """, claim.executionId());
        assertThatThrownBy(() -> db.update("update trades set settlement_status='SETTLED'"))
                .isInstanceOf(DataIntegrityViolationException.class);
        db.update("update orders set price=10 where id=2");
        for (int i=0; i<8; i++) {
            db.update("update match_claims set retry_at=now()");
            assertThat(book.recover()).contains(claim);
            assertThat(db.queryForObject("select extract(epoch from retry_at-now()) from match_claims", Double.class))
                    .isCloseTo((double)Math.min(600,10 << i),within(3.0));
            assertThatThrownBy(() -> book.confirm(claim.executionId())).isInstanceOf(PlacementException.class);
        }
        db.update("update match_claims set retry_at=now()");
        assertThat(book.recover()).isEmpty();
        book.monitor();
        assertThat(db.queryForObject("select count(*) from orders where status='MATCHING'",Integer.class)).isEqualTo(2);
        assertThat(db.queryForObject("select count(*) from held_cash cross join held_inventory", Integer.class)).isOne();
    }
}
