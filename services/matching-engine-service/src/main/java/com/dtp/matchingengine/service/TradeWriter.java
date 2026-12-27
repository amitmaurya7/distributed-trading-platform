package com.dtp.matchingengine.service;

import com.dtp.matchingengine.client.OrderBook.Claim;
import com.dtp.matchingengine.entity.Trade;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

@Service
public class TradeWriter {
    private final JdbcTemplate db;

    public TradeWriter(JdbcTemplate db) {
        this.db = db;
    }

    @Transactional
    public void record(Claim claim) {
        if (claim.executionId() == null) throw new IllegalArgumentException("Missing execution identity");
        var trade = new Trade(claim.buy(), claim.sell(), claim.instrumentId(),
                exact(claim.quantity()), exact(claim.price()));
        // Concurrent copies can hit any of the three unique indexes first. Verify in a fresh READ COMMITTED snapshot.
        int inserted = db.update("""
                insert into trades(execution_id,buy_order_id,sell_order_id,instrument_id,quantity,price,total_amount)
                values(?,?,?,?,?,?,?) on conflict do nothing
                """, claim.executionId(), trade.getBuyOrderId(), trade.getSellOrderId(), trade.getInstrumentId(),
                trade.getQuantity(), trade.getPrice(), exact(trade.getTotalAmount()));
        if (inserted == 0 && !db.queryForObject("""
                select exists(select from trades where execution_id=? and buy_order_id=? and sell_order_id=?
                    and instrument_id=? and quantity=? and price=? and total_amount=?)
                """, Boolean.class, claim.executionId(), trade.getBuyOrderId(), trade.getSellOrderId(),
                trade.getInstrumentId(), trade.getQuantity(), trade.getPrice(), trade.getTotalAmount())) {
            throw new IllegalStateException("Conflicting execution replay");
        }
    }

    static BigDecimal exact(BigDecimal number) {
        var value = number.setScale(4);
        if (value.signum() <= 0 || value.precision() > 19) {
            throw new ArithmeticException("Outside positive NUMERIC(19,4)");
        }
        return value;
    }
}
