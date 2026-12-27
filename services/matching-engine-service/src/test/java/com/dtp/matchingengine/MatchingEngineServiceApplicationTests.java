package com.dtp.matchingengine;

import com.dtp.matchingengine.client.OrderBook;
import com.dtp.matchingengine.service.TradeWriter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import(PostgresTestConfig.class)
@SpringBootTest(properties = {"spring.flyway.enabled=true",
        "spring.flyway.locations=filesystem:../user-service/src/main/resources/db/migration"})
class MatchingEngineServiceApplicationTests {
    @Test
    void disabledByDefault(@Autowired org.springframework.context.ApplicationContext context) {
        assertThat(context.getBeansOfType(com.dtp.matchingengine.service.MatchingWorker.class)).isEmpty();
        assertThat(context.getBeansOfType(OrderBook.class)).isEmpty();
    }

    @Test
    void cannotExecuteWithoutDurableClaim(@Autowired TradeWriter writer, @Autowired JdbcTemplate db) {
        var unknown = new OrderBook.Claim(UUID.randomUUID(), 91, 92, 93, BigDecimal.ONE, BigDecimal.TEN);
        assertThatThrownBy(() -> writer.record(unknown)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(db.queryForObject("select count(*) from trades where execution_id=?", Integer.class, unknown.executionId())).isZero();
    }

    @Test
    void concurrentWritersAndConflictingReplay(@Autowired TradeWriter writer, @Autowired JdbcTemplate db)
            throws Exception {
        db.execute("""
                insert into users(first_name,email,password,status)
                    values('Buyer','b@example.org','unused','ACTIVE'),('Seller','s@example.org','unused','ACTIVE');
                insert into accounts(user_id,account_number,account_type,status)
                    values(1,'a','CASH','ACTIVE'),(2,'b','CASH','ACTIVE');
                insert into instruments(symbol,name,instrument_type,status) values('A','A','STOCK','ACTIVE');
                insert into orders(account_id,instrument_id,order_side,order_type,status,price,quantity,owner_id,reserved_amount)
                    values(1,1,'BUY','LIMIT','MATCHING',10,4,1,40),(2,1,'SELL','LIMIT','MATCHING',9,4,2,null);
                insert into order_placements(reference,owner_id,account_id,instrument_id,request_key,quantity,price,
                                             state,order_id,retry_at,order_side)
                    select gen_random_uuid(),owner_id,account_id,1,order_side,quantity,price,'ACCEPTED',id,now(),order_side
                    from orders;
                insert into wallet_reservations select reference,1,1,40,'HELD' from order_placements where order_id=1;
                insert into share_reservations(reference,owner_id,account_id,instrument_id,quantity,state)
                    select reference,2,2,1,4,'HELD' from order_placements where order_id=2;
                """);
        var id = UUID.randomUUID();
        db.update("""
                insert into match_claims(execution_id,buy_order_id,sell_order_id,buy_reference,sell_reference,
                                         instrument_id,quantity,price,retry_at)
                    select ?,1,2,b.reference,s.reference,1,4,10,now() from order_placements b,order_placements s
                    where b.order_id=1 and s.order_id=2
                """, id);
        var claim = new OrderBook.Claim(id,1,2,1,BigDecimal.valueOf(4),BigDecimal.TEN);
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> {
                gate.await(5,TimeUnit.SECONDS);
                writer.record(claim);
                return true;
            });
            gate.await(5,TimeUnit.SECONDS);
            writer.record(claim);
            assertThat(first.get(10,TimeUnit.SECONDS)).isTrue();
        }
        var wrong = new OrderBook.Claim(id,1,2,1,BigDecimal.valueOf(4),BigDecimal.valueOf(9));
        assertThatThrownBy(() -> writer.record(wrong)).isInstanceOf(IllegalStateException.class);
        assertThat(db.queryForList("select total_amount from trades where execution_id=?", BigDecimal.class, id))
                .containsExactly(new BigDecimal("40.0000"));
    }
}
