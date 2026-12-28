package com.dtp.orderservice;

import com.dtp.orderservice.exception.PlacementException;
import com.dtp.orderservice.service.CancellationStore;
import com.dtp.orderservice.service.MatchBook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties={"spring.flyway.enabled=true","matching.partial-enabled=true",
        "spring.flyway.locations=filesystem:../user-service/src/main/resources/db/migration"})
@Import(PostgresTestConfig.class)
class PartialMatchingTest {
    @Autowired JdbcTemplate db;
    @Autowired MatchBook book;
    @Autowired CancellationStore cancellations;

    private void init(boolean buy) throws Exception {
        db.execute("truncate domain_outbox,users,instruments,wallet_reservations,share_reservations cascade");
        String sql = Files.readString(Path.of("src/test/settlement.sql")).split("insert into match_claims")[0]
                .replace("MATCHED_PENDING_SETTLEMENT","PENDING");
        db.execute(buy ? sql.replace("100,4,1,400","100,10,1,1000").replace("400","1000")
                : sql.replace("90,4,2,null","90,10,2,null").replace("2,2,1,4,'HELD'","2,2,1,10,'HELD'"));
    }

    private void add(int id, boolean buy, int qty) {
        int owner = buy ? 1 : 2;
        int price = buy ? 100 : 95;
        db.update("""
                insert into orders(id,owner_id,account_id,instrument_id,order_side,order_type,status,price,quantity,reserved_amount)
                values(?,?,?,1,?,'LIMIT','PENDING',?,?,?)
                """,id,owner,owner,buy ? "BUY" : "SELL",price,qty,buy ? qty*price : null);
        db.update("""
                insert into order_placements(reference,order_id,owner_id,account_id,instrument_id,order_side,quantity,
                    price,state,request_key,retry_at)
                select gen_random_uuid(),id,owner_id,account_id,1,order_side,quantity,price,'ACCEPTED',id::text,now()
                from orders where id=?
                """,id);
        db.update(buy ? """
                insert into wallet_reservations select reference,1,1,price*quantity,'HELD' from order_placements where order_id=?
                """ : """
                insert into share_reservations(reference,owner_id,account_id,instrument_id,quantity,state)
                    select reference,2,2,1,quantity,'HELD' from order_placements where order_id=?
                """,id);
    }

    private void confirm(MatchBook.Claim c) {
        db.update("""
                insert into trades(execution_id,buy_order_id,sell_order_id,instrument_id,quantity,price,total_amount)
                select execution_id,buy_order_id,sell_order_id,instrument_id,quantity,price,quantity*price
                from match_claims where execution_id=?
                """,c.executionId());
        assertThat(db.queryForObject("select count(*) from domain_outbox where aggregate_id=?",
                Integer.class,c.executionId().toString())).isZero();
        book.confirm(c.executionId());
        book.confirm(c.executionId());
    }

    @ParameterizedTest
    @ValueSource(booleans={true,false})
    void threeExecutionsKeepPriorityAndCapacity(boolean buy) throws Exception {
        init(buy);
        var first = book.claim(1,2);
        assertThat(first.quantity()).isEqualByComparingTo("4");
        assertThat(first.price()).isEqualByComparingTo("90");
        confirm(first);
        add(4,!buy,3);
        add(5,!buy,4);
        add(6,buy,3);
        for (int n : new int[]{4,5}) {
            var pair = new MatchBook.Pair(buy ? 1 : n,buy ? n : 2);
            assertThat(book.next()).contains(pair);
            var claim = book.claim(pair.buy(),pair.sell());
            assertThat(claim.quantity()).isEqualByComparingTo("3");
            assertThat(claim.price()).isEqualByComparingTo(buy ? "100" : "90");
            confirm(claim);
            assertThat(book.claim(pair.buy(),pair.sell())).isEqualTo(claim);
        }
        assertThat(db.queryForObject("""
                select count(*) from domain_outbox o join trades t on t.execution_id::text=o.aggregate_id
                where event_type='TRADE_EXECUTED' and valid_event(event_type,payload)
                    and payload->>'price'=t.price::text and payload->>'quantity'=t.quantity::text
                """,Integer.class)).isEqualTo(3);
        assertThat(db.queryForObject("select sum(quantity) from trades",Integer.class)).isEqualTo(10);
        assertThat(db.queryForObject("select count(distinct execution_id) from trades",Integer.class)).isEqualTo(3);
        assertThat(db.queryForObject("select claimed_quantity from orders where id=?",Integer.class,buy?1:2)).isEqualTo(10);
        assertThatThrownBy(() -> db.update("update orders set claimed_quantity=11 where id=?",buy?1:2))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans={true,false})
    void cancellationFreezesResidualBeforeConfirmation(boolean buy) throws Exception {
        init(buy);
        var c = book.claim(1,2);
        var target = new CancellationStore.Target(buy?1:2,buy?1:2);
        var instruction = cancellations.begin(target);
        assertThat(instruction).isPresent();
        assertThat(cancellations.begin(target)).isEqualTo(instruction);
        cancellations.finish(target);
        assertThat(db.queryForObject("select status from orders where id=?",String.class,target.id())).isEqualTo("CANCELLING");
        confirm(c);
        add(4,!buy,3);
        assertThat(book.next()).isEmpty();
        assertThatThrownBy(() -> book.claim(buy?1:4,buy?4:2)).isInstanceOf(PlacementException.class);
        db.update("""
                insert into residual_releases(reference,order_id,units)
                select reference,order_id,case when order_side='BUY' then refund else residual end from residual_authority
                """);
        cancellations.finish(target);
        assertThat(cancellations.begin(target)).isEmpty();
        assertThat(db.queryForObject("""
                select payload->>'cancelledQuantity' from domain_outbox
                where event_type='ORDER_CANCELLED' and valid_event(event_type,payload)
                """,String.class)).isEqualTo("6.0000");
        assertThat(db.queryForObject("select cancelled_quantity from orders where id=?",Integer.class,target.id())).isEqualTo(6);
    }

    @ParameterizedTest
    @ValueSource(booleans={true,false})
    void competingWorkersAllocateOnce(boolean buy) throws Exception {
        init(buy);
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var other = pool.submit(() -> { gate.await(); return book.claim(1,2); });
            gate.await();
            assertThat(book.claim(1,2)).isEqualTo(other.get());
        }
        assertThat(db.queryForObject("select sum(claimed_quantity) from orders",Integer.class)).isEqualTo(8);
    }

    @Test
    void inexactPartialAllocationCannotClaim() throws Exception {
        init(true);
        db.execute("""
                update orders set price=100.0001,reserved_amount=1000.001 where id=1;
                update order_placements set price=100.0001 where order_id=1;
                update wallet_reservations set amount=1000.001 where amount=1000;
                update orders set quantity=0.0001 where id=2;
                update order_placements set quantity=0.0001 where order_id=2;
                update share_reservations set quantity=0.0001 where quantity=4
                """);
        assertThat(book.next()).isEmpty();
        assertThatThrownBy(() -> book.claim(1,2)).isInstanceOf(PlacementException.class);
    }

    @Test
    void retryAfterSerializationFailureAndIgnoreDuplicateInsert() throws Exception {
        init(true);
        db.execute("""
                create or replace function abort_partial() returns trigger language plpgsql as $$
                begin raise exception 'Injected serialization conflict' using errcode='40001'; end $$;
                create trigger stop_partial before update of status on orders for each row execute function abort_partial();
                """);
        try {
            assertThatThrownBy(() -> book.claim(1,2)).isInstanceOf(org.springframework.dao.TransientDataAccessException.class);
            assertThat(db.queryForObject("select sum(claimed_quantity) from orders",Integer.class)).isZero();
            assertThat(db.queryForObject("select count(*) from match_claims",Integer.class)).isZero();
        } finally {
            db.execute("drop trigger stop_partial on orders");
        }
        var claim = book.claim(1,2);
        assertThat(db.update("insert into match_claims select * from match_claims on conflict do nothing")).isZero();
        assertThat(book.claim(1,2)).isEqualTo(claim);
        assertThat(db.queryForObject("select sum(claimed_quantity) from orders",Integer.class)).isEqualTo(8);
    }

    @Test
    void matchAndCancelContendForSameResidual() throws Exception {
        init(true);
        confirm(book.claim(1,2));
        add(4,false,3);
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var other = pool.submit(() -> {
                gate.await();
                return org.assertj.core.api.Assertions.catchThrowable(() -> book.claim(1,4));
            });
            gate.await();
            var instruction = (CancellationStore.Release) cancellations.begin(new CancellationStore.Target(1,1)).orElseThrow();
            var result = other.get();
            if (result != null) assertThat(result).isInstanceOf(PlacementException.class);
            assertThat(instruction.amount()).isEqualByComparingTo(result==null ? "300" : "600");
            assertThat(db.queryForObject("select claimed_quantity from orders where id=1",Integer.class))
                    .isEqualTo(result==null ? 7 : 4);
            assertThat(book.next()).isEmpty();
        }
    }
}
