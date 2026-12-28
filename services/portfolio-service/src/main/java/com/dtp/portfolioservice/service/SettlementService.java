package com.dtp.portfolioservice.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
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
        if ("TRANSFER".equals(step)) {
            if (db.queryForObject("select exists(select from inventory_transfers where execution_id=?)", Boolean.class, id)) return id;
            require(step.equals(terms.get("next_step")));
            transfer(id, terms);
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

    private void transfer(UUID id, Map<String,Object> terms) {
        var reference = terms.get("sell_reference");
        var buyer = (Long) terms.get("buyer_account");
        var seller = (Long) terms.get("seller_account");
        var instrument = terms.get("instrument_id");
        var quantity = (BigDecimal) terms.get("quantity");
        db.queryForObject("select reference from share_reservations where reference=? and state='HELD' for update",
                UUID.class, reference);
        db.update("""
                insert into holdings(account_id,instrument_id) values(?,?)
                on conflict(account_id,instrument_id) do nothing
                """, buyer, instrument);
        require(db.queryForList("""
                select id from holdings where account_id in (?,?) and instrument_id=? order by account_id for update
                """, Long.class, buyer, seller, instrument).size() == 2);
        require(db.update("""
                update holdings set quantity=quantity-?,blocked_quantity=blocked_quantity-?,
                    average_price=case when quantity=? then 0 else average_price end,updated_at=now(),version=version+1
                where account_id=? and instrument_id=? and blocked_quantity>=?
                    and blocked_quantity=(select sum(outstanding) from inventory_backing
                        where account_id=? and instrument_id=? and state='HELD')
                """, quantity, quantity, quantity, seller, instrument, quantity, seller, instrument) == 1);
        var holding = db.queryForMap("select quantity,average_price from holdings where account_id=? and instrument_id=?",
                buyer, instrument);
        var prior = (BigDecimal) holding.get("quantity");
        var cost = prior.multiply((BigDecimal) holding.get("average_price"));
        var total = prior.add(quantity);
        var average = cost.add((BigDecimal) terms.get("total_amount")).divide(total, 4, java.math.RoundingMode.HALF_UP);
        require(db.update("""
                update holdings set quantity=?,average_price=?,updated_at=now(),version=version+1
                where account_id=? and instrument_id=?
                """, total, average, buyer, instrument) == 1);
        db.update("insert into inventory_transfers(execution_id) values(?)", id);
        require(db.update("""
                update share_reservations h set state=case when b.outstanding=0 then 'CONSUMED' else 'HELD' end,
                    updated_at=now() from inventory_backing b where b.reference=h.reference
                    and h.reference=? and h.state='HELD' and b.outstanding>=0
                """, reference) == 1);
    }
}
