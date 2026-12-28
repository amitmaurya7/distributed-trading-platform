package com.dtp.orderservice.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.UUID;

@Service
public class SettlementService {
    private final JdbcTemplate db;

    public SettlementService(JdbcTemplate db) {
        this.db = db;
    }

    @Transactional
    public UUID apply(UUID id, String step) {
        // Take a fresh READ COMMITTED snapshot after waiting for a competing delivery.
        db.queryForObject("select execution_id from settlements where execution_id=? for update", UUID.class, id);
        var terms = db.queryForMap("""
                select p.* from settlement_progress p join settlements s using(execution_id)
                where execution_id=? and (s.retry_at is not null or p.next_step='DONE')
                """, id);
        if ("FILL".equals(step)) {
            if (db.queryForObject("select exists(select from order_fills where execution_id=?)", Boolean.class, id)) return id;
            require(step.equals(terms.get("next_step")));
            fill(id, terms);
        } else {
            throw new IllegalArgumentException();
        }
        // A receipt with mismatched economics must roll back with its mutation.
        db.queryForObject("select execution_id from settlement_progress where execution_id=?", UUID.class, id);
        return id;
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalStateException("Settlement conflict");
    }

    private void fill(UUID id, Map<String,Object> terms) {
        var buy = terms.get("buy_order_id");
        var sell = terms.get("sell_order_id");
        require(db.queryForList("select id from orders where id in (?,?) order by id for update",
                Long.class, buy, sell).size() == 2);
        require(db.update("""
                update orders set filled_quantity=filled_quantity+c.quantity,version=version+1,updated_at=now(),
                    status=case
                        when status in ('CANCELLING','MATCHING') then status
                        when filled_quantity+c.quantity=orders.quantity then 'FILLED'
                        when filled_quantity+c.quantity<claimed_quantity then status
                        when cancelled_quantity>0 then 'PARTIALLY_FILLED_CANCELLED'
                        else 'PARTIALLY_FILLED' end
                from match_claims c where c.execution_id=? and orders.id in (?,?)
                    and status in ('MATCHED_PENDING_SETTLEMENT','MATCHING','CANCELLING','CANCEL_PENDING_SETTLEMENT')
                    and filled_quantity+c.quantity<=claimed_quantity
                """, id, buy, sell) == 2);
        db.update("insert into order_fills(execution_id) values(?)", id);
    }
}
